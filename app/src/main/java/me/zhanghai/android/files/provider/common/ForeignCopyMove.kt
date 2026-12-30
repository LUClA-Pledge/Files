/*
 * Copyright (c) 2019 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.provider.common

import java8.nio.file.AccessDeniedException
import java8.nio.file.AtomicMoveNotSupportedException
import java8.nio.file.CopyOption
import java8.nio.file.DirectoryNotEmptyException
import java8.nio.file.FileAlreadyExistsException
import java8.nio.file.LinkOption
import java8.nio.file.NoSuchFileException
import java8.nio.file.OpenOption
import java8.nio.file.Path
import java8.nio.file.StandardCopyOption
import java8.nio.file.StandardOpenOption
import java8.nio.file.attribute.BasicFileAttributeView
import java8.nio.file.attribute.BasicFileAttributes
import java8.nio.file.attribute.FileTime
import me.zhanghai.android.files.provider.clouddrive.CloudDriveFileSystemProvider
import me.zhanghai.android.files.provider.gdrive.GoogleDriveFileSystemProvider
import me.zhanghai.android.files.provider.s3.S3FileSystemProvider
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.UUID
import kotlin.math.min

private const val PART_SUFFIX = ".vfiles.part"
private const val RESUMABLE_THRESHOLD_BYTES = 1024L * 1024L // 1 MB
private const val MAX_CONSECUTIVE_FAILURES = 4
private const val MAX_TOTAL_RETRIES = 20
private const val CHANNEL_BUFFER_SIZE = 256 * 1024

internal interface AbortableOutputStream {
    fun abort()
}

internal interface DeferredProgressOutputStream {
    fun setUploadProgressListener(intervalMillis: Long, listener: ((Long) -> Unit)?)
}

internal object ForeignCopyMove {
    @Throws(IOException::class)
    fun copy(source: Path, target: Path, vararg options: CopyOption) {
        val copyOptions = options.toCopyOptions()
        if (copyOptions.atomicMove) {
            throw UnsupportedOperationException(StandardCopyOption.ATOMIC_MOVE.toString())
        }
        val linkOptions = if (copyOptions.noFollowLinks) {
            arrayOf(LinkOption.NOFOLLOW_LINKS)
        } else {
            emptyArray()
        }
        val sourceAttributes = source.readAttributes(BasicFileAttributes::class.java, *linkOptions)
        if (!(sourceAttributes.isRegularFile || sourceAttributes.isDirectory
                || sourceAttributes.isSymbolicLink)) {
            throw IOException("Cannot copy special file to foreign provider")
        }
        if (!copyOptions.replaceExisting && target.exists(LinkOption.NOFOLLOW_LINKS)) {
            throw FileAlreadyExistsException(source.toString(), target.toString(), null)
        }
        when {
            sourceAttributes.isRegularFile -> {
                val sourceSize = sourceAttributes.size()
                val targetScheme = target.fileSystem.provider().scheme
                val shouldTryResumable = sourceSize >= RESUMABLE_THRESHOLD_BYTES &&
                    !source.fileSystem.provider().scheme.equals("archive", ignoreCase = true) &&
                    !targetScheme.equals("ftp", ignoreCase = true) &&
                    !isAtomicRemoteOverwriteScheme(targetScheme)
                val resumableCompleted = if (shouldTryResumable) {
                    tryCopyRegularFileResumable(source, target, sourceAttributes, copyOptions)
                } else {
                    false
                }
                if (!resumableCompleted) {
                    copyRegularFileStreamingWithRetry(source, target, copyOptions)
                }
            }
            sourceAttributes.isDirectory -> {
                if (copyOptions.replaceExisting) {
                    target.deleteIfExists()
                }
                target.createDirectory()
                copyOptions.progressListener?.invoke(sourceAttributes.size())
            }
            sourceAttributes.isSymbolicLink -> {
                val sourceTarget = source.readSymbolicLink()
                try {
                    // Might throw UnsupportedOperationException, so we cannot delete beforehand.
                    target.createSymbolicLink(sourceTarget)
                } catch (e: FileAlreadyExistsException) {
                    if (!copyOptions.replaceExisting) {
                        throw e
                    }
                    target.deleteIfExists()
                    target.createSymbolicLink(sourceTarget)
                }
                copyOptions.progressListener?.invoke(sourceAttributes.size())
            }
            else -> throw AssertionError()
        }
        // We don't take error when copying attribute fatal, so errors will only be logged from
        // now on.
        val targetAttributeView = target.getFileAttributeView(BasicFileAttributeView::class.java)!!
        val lastModifiedTime = sourceAttributes.lastModifiedTime()
            .takeIf { it != FileTime::class.EPOCH }
        val lastAccessTime = if (copyOptions.copyAttributes) {
            sourceAttributes.lastAccessTime().takeIf { it != FileTime::class.EPOCH }
        } else {
            null
        }
        val creationTime = if (copyOptions.copyAttributes) {
            sourceAttributes.creationTime().takeIf { it != FileTime::class.EPOCH }
        } else {
            null
        }
        try {
            targetAttributeView.setTimes(lastModifiedTime, lastAccessTime, creationTime)
        } catch (e: IOException) {
            e.printStackTrace()
        } catch (e: UnsupportedOperationException) {
            e.printStackTrace()
        }
    }

    internal fun buildSourceFingerprint(source: Path, attrs: BasicFileAttributes, targetName: String = ""): String? {
        val lastModified = attrs.lastModifiedTime().takeIf { it != FileTime::class.EPOCH }
        val fileKey = attrs.fileKey()
        if (lastModified == null && fileKey == null) return null
        val raw = "$source|$targetName|${attrs.size()}|${lastModified?.toInstant()?.toEpochMilli() ?: -1L}|${fileKey ?: ""}"
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        return digest.take(8).joinToString("") { "%02x".format(it) }
    }

    internal fun tempSiblingName(tag: String): String =
        ".vfiles_${tag}_${UUID.randomUUID().toString().replace("-", "").substring(0, 12)}"

    internal fun partFileName(fingerprint: String): String = ".vfiles_${fingerprint}.part"

    /**
     * Attempts resumable transfer via `.vfiles_<fingerprint>.part` + SeekableByteChannel
     * on both ends (works across Local, SD/USB, SMB, SFTP, and WebDAV-as-source). Returns `false`
     * if either provider does not support seekable channels so the caller can transparently fall
     * back to streaming copy.
     */
    @Throws(IOException::class)
    private fun tryCopyRegularFileResumable(
        source: Path,
        target: Path,
        sourceAttributes: BasicFileAttributes,
        copyOptions: CopyOptions
    ): Boolean {
        val sourceSize = sourceAttributes.size()
        val targetParent = target.parent ?: return false
        val targetName = target.fileName?.toString() ?: return false
        if (copyOptions.replaceExisting) {
            val existingAttrs = try {
                target.readAttributes(BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            } catch (_: NoSuchFileException) {
                null
            }
            if (existingAttrs != null && existingAttrs.isDirectory) {
                target.delete()
            }
        }
        val fingerprint = buildSourceFingerprint(source, sourceAttributes, targetName)
        val canResumeExisting = fingerprint != null
        val partPath = targetParent.resolve(
            if (fingerprint != null) partFileName(fingerprint) else tempSiblingName("part")
        )
        if (fingerprint != null) {
            runCatching { targetParent.resolve("$targetName$PART_SUFFIX").deleteIfExists() }
        }
        val sourceOpenOptions: Array<OpenOption> = if (copyOptions.noFollowLinks) {
            arrayOf<OpenOption>(LinkOption.NOFOLLOW_LINKS, StandardOpenOption.READ)
        } else {
            arrayOf<OpenOption>(StandardOpenOption.READ)
        }

        var consecutiveFailures = 0
        var totalRetries = 0
        var reportedProgress = 0L
        while (true) {
            val attemptStartProgress = reportedProgress
            val existingPartSize = if (!canResumeExisting) {
                0L
            } else {
                try {
                    if (partPath.exists(LinkOption.NOFOLLOW_LINKS)) {
                        val attrs = partPath.readAttributes(
                            BasicFileAttributes::class.java,
                            LinkOption.NOFOLLOW_LINKS
                        )
                        if (attrs.isRegularFile && attrs.size() in 1 until sourceSize) {
                            attrs.size()
                        } else {
                            partPath.deleteIfExists()
                            0L
                        }
                    } else {
                        0L
                    }
                } catch (_: IOException) {
                    0L
                }
            }

            val sourceChannel = try {
                source.newByteChannel(*sourceOpenOptions)
            } catch (_: UnsupportedOperationException) {
                if (!canResumeExisting) runCatching { partPath.deleteIfExists() }
                return false
            } catch (e: IOException) {
                if (totalRetries == 0 && e.cause is UnsupportedOperationException) {
                    runCatching { partPath.deleteIfExists() }
                    return false
                }
                if (!canResumeExisting) runCatching { partPath.deleteIfExists() }
                throw e
            }

            try {
                val targetChannel = try {
                    if (existingPartSize > 0L) {
                        partPath.newByteChannel(
                            StandardOpenOption.WRITE,
                            StandardOpenOption.CREATE
                        )
                    } else {
                        partPath.newByteChannel(
                            StandardOpenOption.WRITE,
                            StandardOpenOption.CREATE,
                            StandardOpenOption.TRUNCATE_EXISTING
                        )
                    }
                } catch (_: UnsupportedOperationException) {
                    runCatching { partPath.deleteIfExists() }
                    return false
                } catch (e: IOException) {
                    if (totalRetries == 0 && e.cause is UnsupportedOperationException) {
                        runCatching { partPath.deleteIfExists() }
                        return false
                    }
                    if (!canResumeExisting) runCatching { partPath.deleteIfExists() }
                    throw e
                }

                try {
                    if (existingPartSize > 0L) {
                        sourceChannel.position(existingPartSize)
                        targetChannel.position(existingPartSize)
                        if (existingPartSize > reportedProgress) {
                            val delta = existingPartSize - reportedProgress
                            copyOptions.progressListener?.invoke(delta)
                            reportedProgress = existingPartSize
                        }
                    }
                    val byteBuffer = ByteBuffer.allocate(CHANNEL_BUFFER_SIZE)
                    var lastProgressMillis = System.currentTimeMillis()
                    var pendingProgress = 0L
                    while (true) {
                        if (Thread.interrupted()) {
                            throw InterruptedIOException()
                        }
                        byteBuffer.clear()
                        val read = sourceChannel.read(byteBuffer)
                        if (read == -1) {
                            break
                        }
                        byteBuffer.flip()
                        while (byteBuffer.hasRemaining()) {
                            targetChannel.write(byteBuffer)
                        }
                        pendingProgress += read.toLong()
                        reportedProgress += read.toLong()
                        val now = System.currentTimeMillis()
                        if (copyOptions.progressListener != null &&
                            now >= lastProgressMillis + copyOptions.progressIntervalMillis
                        ) {
                            copyOptions.progressListener.invoke(pendingProgress)
                            lastProgressMillis = now
                            pendingProgress = 0L
                        }
                    }
                    if (pendingProgress > 0L) {
                        copyOptions.progressListener?.invoke(pendingProgress)
                    }
                    targetChannel.close()
                } finally {
                    runCatching { targetChannel.close() }
                }
            } catch (_: UnsupportedOperationException) {
                runCatching { partPath.deleteIfExists() }
                return false
            } catch (e: InterruptedIOException) {
                if (!canResumeExisting) {
                    runCatching { partPath.deleteIfExists() }
                }
                throw e
            } catch (e: IOException) {
                if (e.cause is UnsupportedOperationException) {
                    runCatching { partPath.deleteIfExists() }
                    return false
                }
                if (reportedProgress > attemptStartProgress) {
                    consecutiveFailures = 0
                }
                consecutiveFailures++
                totalRetries++
                if (!isRetryableTransferException(e) ||
                    consecutiveFailures >= MAX_CONSECUTIVE_FAILURES ||
                    totalRetries >= MAX_TOTAL_RETRIES
                ) {
                    if (!canResumeExisting) {
                        runCatching { partPath.deleteIfExists() }
                    }
                    throw e
                }
                sleepBackoff(consecutiveFailures)
                continue
            } finally {
                runCatching { sourceChannel.close() }
            }

            // All bytes transferred into .part file; safely commit to final destination name
            // without deleting an existing file prior to commit. If the existing target is a
            // directory, delete it directly so non-empty directories preserve DirectoryNotEmptyException.
            try {
                commitStagedPath(
                    staged = partPath,
                    target = target,
                    targetParent = targetParent,
                    replaceExisting = copyOptions.replaceExisting
                )
            } catch (e: Throwable) {
                if (!canResumeExisting) {
                    runCatching { partPath.deleteIfExists() }
                }
                throw e
            }
            return true
        }
    }

    internal fun isAtomicRemoteOverwriteScheme(scheme: String): Boolean =
        scheme.equals(CloudDriveFileSystemProvider.SCHEME, ignoreCase = true) ||
            scheme.equals(S3FileSystemProvider.SCHEME, ignoreCase = true) ||
            scheme.equals(GoogleDriveFileSystemProvider.SCHEME, ignoreCase = true)

    @Throws(IOException::class)
    private fun moveSibling(from: Path, to: Path) {
        try {
            from.moveTo(to, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            from.moveTo(to)
        } catch (_: UnsupportedOperationException) {
            from.moveTo(to)
        }
    }

    @Throws(IOException::class)
    internal fun commitStagedPath(
        staged: Path,
        target: Path,
        targetParent: Path,
        replaceExisting: Boolean
    ) {
        val existingAttrs = if (replaceExisting) {
            try {
                target.readAttributes(BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            } catch (_: NoSuchFileException) {
                null
            }
        } else {
            null
        }
        if (existingAttrs == null) {
            moveSibling(staged, target)
            return
        }
        if (existingAttrs.isDirectory) {
            target.delete()
            moveSibling(staged, target)
            return
        }
        val backup = targetParent.resolve(tempSiblingName("bak"))
        moveSibling(target, backup)
        try {
            moveSibling(staged, target)
        } catch (commitError: Throwable) {
            try {
                moveSibling(backup, target)
            } catch (restoreError: Throwable) {
                commitError.addSuppressed(restoreError)
            }
            throw commitError
        }
        runCatching { backup.deleteIfExists() }
    }

    @Throws(IOException::class)
    private fun copyRegularFileStreamingWithRetry(
        source: Path,
        target: Path,
        copyOptions: CopyOptions
    ) {
        val openOptions = if (copyOptions.noFollowLinks) {
            arrayOf(LinkOption.NOFOLLOW_LINKS)
        } else {
            emptyArray()
        }
        val targetScheme = target.fileSystem.provider().scheme
        val isAtomicRemoteOverwrite = isAtomicRemoteOverwriteScheme(targetScheme)
        val targetParent = target.parent
        val targetName = target.fileName?.toString()
        val existingTargetAttrs = if (copyOptions.replaceExisting && !isAtomicRemoteOverwrite) {
            try {
                target.readAttributes(BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            } catch (_: NoSuchFileException) {
                null
            }
        } else {
            null
        }
        if (existingTargetAttrs != null && existingTargetAttrs.isDirectory) {
            // Fail fast with DirectoryNotEmptyException if target is a non-empty directory.
            target.delete()
        }
        // CloudDrive/S3/GoogleDrive already handle overwrite safely inside their upload streams;
        // for other providers, stage into a sibling temp file when replacing an existing file
        // so failures never lose the previous file.
        val shouldStageForReplace = copyOptions.replaceExisting &&
            targetParent != null &&
            targetName != null &&
            !isAtomicRemoteOverwrite &&
            existingTargetAttrs != null &&
            !existingTargetAttrs.isDirectory
        var attempt = 0
        var reportedProgress = 0L
        var stagedToCommit: Path? = null
        while (true) {
            val writeTarget = if (shouldStageForReplace) {
                targetParent.resolve(tempSiblingName("tmp"))
            } else {
                if (!isAtomicRemoteOverwrite && (copyOptions.replaceExisting || attempt > 0)) {
                    target.deleteIfExists()
                }
                target
            }
            val outputOpenOptions = if (isAtomicRemoteOverwrite && copyOptions.replaceExisting) {
                arrayOf<OpenOption>(
                    StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING,
                    StandardOpenOption.WRITE
                )
            } else {
                arrayOf<OpenOption>(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
            }
            var attemptCopied = 0L
            val attemptProgressListener: ((Long) -> Unit)? = copyOptions.progressListener?.let { listener ->
                { delta ->
                    attemptCopied += delta
                    if (attemptCopied > reportedProgress) {
                        val advance = attemptCopied - reportedProgress
                        reportedProgress = attemptCopied
                        listener(advance)
                    }
                }
            }
            try {
                source.newInputStream(*openOptions).use { inputStream ->
                    val outputStream = writeTarget.newOutputStream(*outputOpenOptions)
                    var successful = false
                    try {
                        val copyProgressListener = if (outputStream is DeferredProgressOutputStream) {
                            outputStream.setUploadProgressListener(
                                copyOptions.progressIntervalMillis,
                                attemptProgressListener
                            )
                            null
                        } else {
                            attemptProgressListener
                        }
                        inputStream.copyTo(
                            outputStream, copyOptions.progressIntervalMillis,
                            copyProgressListener
                        )
                        outputStream.close()
                        successful = true
                    } finally {
                        if (!successful) {
                            (outputStream as? AbortableOutputStream)?.abort()
                            runCatching { outputStream.close() }
                            try {
                                writeTarget.deleteIfExists()
                            } catch (e: IOException) {
                                e.printStackTrace()
                            } catch (e: UnsupportedOperationException) {
                                e.printStackTrace()
                            }
                        }
                    }
                }
                if (shouldStageForReplace) {
                    stagedToCommit = writeTarget
                }
                break
            } catch (e: InterruptedIOException) {
                throw e
            } catch (e: IOException) {
                if (!isRetryableTransferException(e) || attempt >= MAX_CONSECUTIVE_FAILURES) {
                    throw e
                }
                attempt++
                sleepBackoff(attempt)
            }
        }
        if (stagedToCommit != null && targetParent != null) {
            try {
                commitStagedPath(
                    staged = stagedToCommit,
                    target = target,
                    targetParent = targetParent,
                    replaceExisting = true
                )
            } catch (e: Throwable) {
                runCatching { stagedToCommit.deleteIfExists() }
                throw e
            }
        }
    }

    private fun isRetryableTransferException(e: IOException): Boolean =
        e !is AccessDeniedException &&
            e !is AtomicMoveNotSupportedException &&
            e !is DirectoryNotEmptyException &&
            e !is FileAlreadyExistsException &&
            e !is NoSuchFileException &&
            e !is ReadOnlyFileSystemException &&
            e !is InvalidFileNameException

    @Throws(InterruptedIOException::class)
    private fun sleepBackoff(attempt: Int) {
        val delayMs = min(10_000L, 2000L * (1L shl (attempt - 1)))
        try {
            Thread.sleep(delayMs)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw InterruptedIOException().apply { initCause(e) }
        }
    }

    @Throws(IOException::class)
    fun move(source: Path, target: Path, vararg options: CopyOption) {
        val copyOptions = options.toCopyOptions()
        if (copyOptions.atomicMove) {
            throw AtomicMoveNotSupportedException(
                source.toString(), target.toString(),
                "Cannot move file atomically to foreign provider"
            )
        }
        val optionsForCopy = if (copyOptions.copyAttributes && copyOptions.noFollowLinks) {
            options
        } else {
            CopyOptions(
                copyOptions.replaceExisting, true, false, true, copyOptions.progressIntervalMillis,
                copyOptions.progressListener
            ).toArray()
        }
        copy(source, target, *optionsForCopy)
        try {
            source.delete()
        } catch (e: IOException) {
            if (e !is NoSuchFileException) {
                try {
                    target.delete()
                } catch (e2: IOException) {
                    e.addSuppressed(e2)
                }
            }
            throw e
        }
    }
}
