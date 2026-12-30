/*
 * Copyright (c) 2019 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.provider.common

import java8.nio.file.AccessDeniedException
import java8.nio.file.AtomicMoveNotSupportedException
import java8.nio.file.CopyOption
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
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.ByteBuffer
import java.security.MessageDigest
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
                val shouldTryResumable = sourceSize >= RESUMABLE_THRESHOLD_BYTES &&
                    !source.fileSystem.provider().scheme.equals("archive", ignoreCase = true) &&
                    !target.fileSystem.provider().scheme.equals("clouddrive", ignoreCase = true)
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

    internal fun buildSourceFingerprint(source: Path, attrs: BasicFileAttributes): String? {
        val lastModified = attrs.lastModifiedTime().takeIf { it != FileTime::class.EPOCH }
        val fileKey = attrs.fileKey()
        if (lastModified == null && fileKey == null) {
            return null
        }
        val raw = buildString {
            append(source.toString())
            append('|')
            append(attrs.size())
            append('|')
            append(lastModified?.toInstant()?.toEpochMilli() ?: -1L)
            append('|')
            append(fileKey?.toString().orEmpty())
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        return buildString(12) {
            for (i in 0 until 6) {
                val b = digest[i].toInt() and 0xFF
                append(HEX_CHARS[b ushr 4])
                append(HEX_CHARS[b and 0x0F])
            }
        }
    }

    /**
     * Attempts resumable transfer via `<name>.<fingerprint>.vfiles.part` + SeekableByteChannel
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
        val fingerprint = buildSourceFingerprint(source, sourceAttributes)
        val canResumeExisting = fingerprint != null
        val partPath = if (fingerprint != null) {
            targetParent.resolve("$targetName.$fingerprint$PART_SUFFIX")
        } else {
            targetParent.resolve(SafeReplaceHelper.uniqueSiblingName(targetName, "part"))
        }
        // Clean up any legacy unversioned part file so stale prefixes are never reused.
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

            if (existingPartSize > reportedProgress) {
                val delta = existingPartSize - reportedProgress
                copyOptions.progressListener?.invoke(delta)
                reportedProgress = existingPartSize
            }

            val sourceChannel = try {
                source.newByteChannel(*sourceOpenOptions)
            } catch (_: UnsupportedOperationException) {
                return false
            } catch (e: IOException) {
                if (totalRetries == 0 && e.cause is UnsupportedOperationException) {
                    runCatching { partPath.deleteIfExists() }
                    return false
                }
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
                    throw e
                }

                try {
                    if (existingPartSize > 0L) {
                        sourceChannel.position(existingPartSize)
                        targetChannel.position(existingPartSize)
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
                // Keep .part file so user can resume later instead of losing already-transferred data.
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
                    // Keep .part file for future manual resume unless it's empty.
                    throw e
                }
                sleepBackoff(consecutiveFailures)
                continue
            } finally {
                runCatching { sourceChannel.close() }
            }

            // All bytes transferred into .part file; safely commit to final destination name
            // without deleting the existing target prior to commit.
            val targetExists = copyOptions.replaceExisting &&
                target.exists(LinkOption.NOFOLLOW_LINKS)
            SafeReplaceHelper.commitStagedFile(
                staged = partPath,
                target = target,
                targetExists = targetExists,
                makeBackupPath = { existing ->
                    targetParent.resolve(
                        SafeReplaceHelper.uniqueSiblingName(
                            existing.fileName?.toString().orEmpty(),
                            "bak"
                        )
                    )
                },
                rename = { from, to -> from.moveTo(to) },
                delete = { path -> path.deleteIfExists() },
                atomicRename = { from, to ->
                    try {
                        from.moveTo(to, StandardCopyOption.REPLACE_EXISTING)
                        true
                    } catch (_: IOException) {
                        false
                    }
                }
            )
            return true
        }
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
        val isAtomicRemoteOverwrite = targetScheme.equals("clouddrive", ignoreCase = true) ||
            targetScheme.equals("s3", ignoreCase = true) ||
            targetScheme.equals("googledrive", ignoreCase = true)
        val targetParent = target.parent
        val targetName = target.fileName?.toString()
        // CloudDrive/S3/GoogleDrive already handle overwrite safely inside their upload streams;
        // for other providers, stage into a sibling temp file when replacing an existing target
        // so failures never lose the previous file.
        val shouldStageForReplace = copyOptions.replaceExisting &&
            targetParent != null &&
            targetName != null &&
            !isAtomicRemoteOverwrite &&
            target.exists(LinkOption.NOFOLLOW_LINKS)
        var attempt = 0
        var reportedProgress = 0L
        while (true) {
            val writeTarget = if (shouldStageForReplace) {
                targetParent.resolve(SafeReplaceHelper.uniqueSiblingName(targetName, "tmp"))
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
                        successful = true
                    } finally {
                        if (!successful) {
                            (outputStream as? AbortableOutputStream)?.abort()
                        }
                        try {
                            outputStream.close()
                        } finally {
                            if (!successful) {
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
                }
                if (shouldStageForReplace) {
                    try {
                        SafeReplaceHelper.commitStagedFile(
                            staged = writeTarget,
                            target = target,
                            targetExists = target.exists(LinkOption.NOFOLLOW_LINKS),
                            makeBackupPath = { existing ->
                                targetParent.resolve(
                                    SafeReplaceHelper.uniqueSiblingName(
                                        existing.fileName?.toString().orEmpty(),
                                        "bak"
                                    )
                                )
                            },
                            rename = { from, to -> from.moveTo(to) },
                            delete = { path -> path.deleteIfExists() },
                            atomicRename = { from, to ->
                                try {
                                    from.moveTo(to, StandardCopyOption.REPLACE_EXISTING)
                                    true
                                } catch (_: IOException) {
                                    false
                                }
                            }
                        )
                    } catch (e: Throwable) {
                        runCatching { writeTarget.deleteIfExists() }
                        throw e
                    }
                }
                return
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
    }

    private val HEX_CHARS = "0123456789abcdef".toCharArray()

    private fun isRetryableTransferException(e: IOException): Boolean =
        e !is AccessDeniedException &&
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
