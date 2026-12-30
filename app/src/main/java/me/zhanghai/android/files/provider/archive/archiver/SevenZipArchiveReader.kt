package me.zhanghai.android.files.provider.archive.archiver

import java8.nio.channels.SeekableByteChannel
import java8.nio.file.Path
import java8.nio.file.attribute.FileTime
import me.zhanghai.android.files.app.application
import me.zhanghai.android.files.provider.archive.ArchivePasswordRequiredException
import me.zhanghai.android.files.provider.common.PosixFileMode
import me.zhanghai.android.files.provider.common.PosixFileType
import me.zhanghai.android.files.provider.common.newByteChannel
import me.zhanghai.android.files.provider.common.newInputStream
import net.sf.sevenzipjbinding.ExtractAskMode
import net.sf.sevenzipjbinding.ExtractOperationResult
import net.sf.sevenzipjbinding.IArchiveExtractCallback
import net.sf.sevenzipjbinding.IArchiveOpenCallback
import net.sf.sevenzipjbinding.ICryptoGetTextPassword
import net.sf.sevenzipjbinding.IInArchive
import net.sf.sevenzipjbinding.IInStream
import net.sf.sevenzipjbinding.ISequentialOutStream
import net.sf.sevenzipjbinding.PropID
import net.sf.sevenzipjbinding.SevenZip
import net.sf.sevenzipjbinding.SevenZipException
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.util.Date
import java.util.UUID

internal object SevenZipArchiveReader {
    @Throws(IOException::class)
    fun readEntries(file: Path, passwords: List<String>): List<ReadArchive.Entry> {
        val password = passwords.lastOrNull()
        val (inStream, closeable) = openInStream(file)
        val callback = OpenCallback(password)
        var inArchive: IInArchive? = null
        try {
            inArchive = try {
                SevenZip.openInArchive(null, inStream, callback)
            } catch (e: SevenZipException) {
                if (callback.passwordRequested || isLikelyPasswordException(e)) {
                    throw newPasswordException(file, passwords).apply { initCause(e) }
                }
                throw IOException(e.message ?: "Failed to open archive", e)
            }
            val count = inArchive.numberOfItems
            if (count < 0) {
                throw IOException("Invalid archive entry count: $count")
            }
            if (count > ArchiveReader.MAX_ARCHIVE_ENTRIES) {
                throw IOException("Archive contains too many entries ($count > ${ArchiveReader.MAX_ARCHIVE_ENTRIES})")
            }
            var totalPathChars = 0L
            return buildList(count) {
                for (index in 0 until count) {
                    val rawPath = inArchive.getStringProperty(index, PropID.PATH)?.trimStart('/')
                        ?.takeIf { it.isNotEmpty() } ?: continue
                    totalPathChars += rawPath.length
                    ArchiveReader.validateArchiveEntryLimits(size + 1, rawPath.length, totalPathChars)
                    val isFolder = (inArchive.getProperty(index, PropID.IS_FOLDER) as? Boolean) == true
                    val isEncrypted = (inArchive.getProperty(index, PropID.ENCRYPTED) as? Boolean) == true
                    val size = (inArchive.getProperty(index, PropID.SIZE) as? Number)?.toLong() ?: 0L
                    val mtime = (inArchive.getProperty(index, PropID.LAST_MODIFICATION_TIME) as? Date)
                        ?.let { FileTime.from(it.toInstant()) }
                    val ctime = (inArchive.getProperty(index, PropID.CREATION_TIME) as? Date)
                        ?.let { FileTime.from(it.toInstant()) }
                    val atime = (inArchive.getProperty(index, PropID.LAST_ACCESS_TIME) as? Date)
                        ?.let { FileTime.from(it.toInstant()) }
                    val symLink = inArchive.getStringProperty(index, PropID.SYM_LINK)
                        ?.takeIf { it.isNotEmpty() }
                    val posixAttr = (inArchive.getProperty(index, PropID.POSIX_ATTRIB) as? Number)?.toInt()
                    val type = when {
                        symLink != null -> PosixFileType.SYMBOLIC_LINK
                        isFolder -> PosixFileType.DIRECTORY
                        posixAttr != null -> PosixFileType.fromMode(posixAttr)
                        else -> PosixFileType.REGULAR_FILE
                    }
                    val mode = when {
                        posixAttr != null -> PosixFileMode.fromInt(posixAttr)
                        isFolder -> PosixFileMode.DIRECTORY_DEFAULT
                        else -> PosixFileMode.FILE_DEFAULT
                    }
                    this += ReadArchive.Entry(
                        name = rawPath,
                        isEncrypted = isEncrypted,
                        lastModifiedTime = mtime,
                        lastAccessTime = atime,
                        creationTime = ctime,
                        type = type,
                        size = size,
                        owner = null,
                        group = null,
                        mode = mode,
                        symbolicLinkTarget = symLink
                    )
                }
            }
        } finally {
            runCatching { inArchive?.close() }
            runCatching { closeable.close() }
        }
    }

    @Throws(IOException::class)
    fun newInputStream(
        file: Path,
        passwords: List<String>,
        entry: ReadArchive.Entry
    ): InputStream? {
        val password = passwords.lastOrNull()
        val (inStream, closeable) = openInStream(file)
        val openCallback = OpenCallback(password)
        var inArchive: IInArchive? = null
        val extractDir = File(application.cacheDir, "archive_extract").apply { mkdirs() }
        val tempFile = File(extractDir, "${UUID.randomUUID()}.tmp")
        var keepTempFile = false
        try {
            inArchive = try {
                SevenZip.openInArchive(null, inStream, openCallback)
            } catch (e: SevenZipException) {
                if (openCallback.passwordRequested || isLikelyPasswordException(e)) {
                    throw newPasswordException(file, passwords).apply { initCause(e) }
                }
                throw IOException(e.message ?: "Failed to open archive", e)
            }
            val count = inArchive.numberOfItems
            var targetIndex = -1
            for (index in 0 until count) {
                val rawPath = inArchive.getStringProperty(index, PropID.PATH)?.trimStart('/')
                if (rawPath == entry.name) {
                    targetIndex = index
                    break
                }
            }
            if (targetIndex < 0) {
                return null
            }

            val maxExtractBytes = computeSafeExtractLimit(extractDir)
            if (maxExtractBytes <= 0L) {
                throw IOException("Insufficient cache space to extract archive entry")
            }
            val extractCallback = SingleFileExtractCallback(tempFile, password, maxExtractBytes)
            try {
                inArchive.extract(intArrayOf(targetIndex), false, extractCallback)
            } catch (e: SevenZipException) {
                if (extractCallback.sizeLimitExceeded) {
                    throw IOException(
                        "Archive entry exceeds safe extraction size limit ($maxExtractBytes bytes)",
                        e
                    )
                }
                if (extractCallback.passwordRequested || entry.isEncrypted || isLikelyPasswordException(e)) {
                    throw newPasswordException(file, passwords).apply { initCause(e) }
                }
                throw IOException(e.message ?: "Failed to extract entry", e)
            } finally {
                extractCallback.closeOutStream()
            }

            if (extractCallback.sizeLimitExceeded) {
                throw IOException(
                    "Archive entry exceeds safe extraction size limit ($maxExtractBytes bytes)"
                )
            }
            val result = extractCallback.operationResult
            if (result != ExtractOperationResult.OK) {
                if (result == ExtractOperationResult.WRONG_PASSWORD ||
                    ((result == ExtractOperationResult.DATAERROR || result == ExtractOperationResult.CRCERROR) &&
                        (entry.isEncrypted || extractCallback.passwordRequested))
                ) {
                    throw newPasswordException(file, passwords)
                }
                throw IOException("Archive extract failed: $result")
            }

            val stream = DeletingFileInputStream(tempFile)
            keepTempFile = true
            return stream
        } finally {
            runCatching { inArchive?.close() }
            runCatching { closeable.close() }
            if (!keepTempFile) {
                tempFile.delete()
            }
        }
    }

    private fun newPasswordException(
        file: Path,
        passwords: List<String>
    ): ArchivePasswordRequiredException =
        ArchivePasswordRequiredException(
            file,
            if (passwords.isEmpty()) {
                "Passphrase required for this entry"
            } else {
                ArchivePasswordRequiredException.INCORRECT_PASSWORD_REASON
            }
        )

    private fun isLikelyPasswordException(e: Throwable): Boolean {
        var cur: Throwable? = e
        while (cur != null) {
            val msg = cur.message.orEmpty()
            if (msg.contains("password", ignoreCase = true) ||
                msg.contains("passphrase", ignoreCase = true) ||
                msg.contains("encrypted", ignoreCase = true) ||
                msg.contains("wrong password", ignoreCase = true) ||
                msg.contains("can not open encrypted", ignoreCase = true)
            ) {
                return true
            }
            cur = cur.cause
        }
        return false
    }

    @Throws(IOException::class)
    private fun openInStream(file: Path): Pair<IInStream, Closeable> {
        val channel = try {
            file.newByteChannel()
        } catch (e: Exception) {
            null
        }
        if (channel != null) {
            return SeekableByteChannelInStream(channel) to channel
        }
        val cacheDir = File(application.cacheDir, "archive_stage").apply { mkdirs() }
        val maxStageBytes = computeSafeExtractLimit(cacheDir)
        if (maxStageBytes <= 0L) {
            throw IOException("Insufficient cache space to stage archive")
        }
        val tempFile = File(cacheDir, "${UUID.randomUUID()}.arc")
        var ok = false
        try {
            file.newInputStream().use { input ->
                FileOutputStream(tempFile).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var copied = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        copied += read
                        if (copied > maxStageBytes) {
                            throw IOException("Archive exceeds safe staging size limit ($maxStageBytes bytes)")
                        }
                        output.write(buffer, 0, read)
                    }
                }
            }
            val raf = java.io.RandomAccessFile(tempFile, "r")
            val inStream = net.sf.sevenzipjbinding.impl.RandomAccessFileInStream(raf)
            ok = true
            return inStream to Closeable {
                runCatching { inStream.close() }
                runCatching { raf.close() }
                tempFile.delete()
            }
        } finally {
            if (!ok) {
                tempFile.delete()
            }
        }
    }

    private class OpenCallback(
        private val password: String?
    ) : IArchiveOpenCallback, ICryptoGetTextPassword {
        var passwordRequested = false
            private set

        override fun setTotal(files: Long?, bytes: Long?) {}
        override fun setCompleted(files: Long?, bytes: Long?) {}

        override fun cryptoGetTextPassword(): String {
            passwordRequested = true
            return password ?: throw SevenZipException("Passphrase required for this entry")
        }
    }

    internal fun computeSafeExtractLimitForUsableSpace(usableBytes: Long): Long {
        if (usableBytes <= DISK_HEADROOM_BYTES) return 0L
        return (usableBytes - DISK_HEADROOM_BYTES).coerceAtMost(MAX_EXTRACT_BYTES)
    }

    private fun computeSafeExtractLimit(dir: File): Long {
        val usable = runCatching { dir.usableSpace }.getOrDefault(0L)
        return computeSafeExtractLimitForUsableSpace(usable)
    }

    internal const val MAX_EXTRACT_BYTES = 4L * 1024 * 1024 * 1024
    internal const val DISK_HEADROOM_BYTES = 64L * 1024 * 1024

    private class SingleFileExtractCallback(
        private val outputFile: File,
        private val password: String?,
        private val maxExtractBytes: Long
    ) : IArchiveExtractCallback, ICryptoGetTextPassword {
        var passwordRequested = false
            private set
        var sizeLimitExceeded = false
            private set
        var operationResult: ExtractOperationResult? = null
            private set
        private var outStream: FileOutputStream? = null
        private var writtenBytes = 0L

        override fun getStream(index: Int, extractAskMode: ExtractAskMode): ISequentialOutStream? {
            if (extractAskMode != ExtractAskMode.EXTRACT) {
                return null
            }
            closeOutStream()
            writtenBytes = 0L
            val fos = FileOutputStream(outputFile)
            outStream = fos
            return ISequentialOutStream { data ->
                writtenBytes += data.size
                if (writtenBytes > maxExtractBytes) {
                    sizeLimitExceeded = true
                    throw SevenZipException("Extracted entry exceeds safe size limit")
                }
                fos.write(data)
                data.size
            }
        }

        override fun prepareOperation(extractAskMode: ExtractAskMode) {}

        override fun setOperationResult(extractOperationResult: ExtractOperationResult) {
            operationResult = extractOperationResult
            closeOutStream()
        }

        override fun setTotal(total: Long) {}
        override fun setCompleted(completeValue: Long) {}

        override fun cryptoGetTextPassword(): String {
            passwordRequested = true
            return password ?: throw SevenZipException("Passphrase required for this entry")
        }

        fun closeOutStream() {
            runCatching { outStream?.close() }
            outStream = null
        }
    }

    private class SeekableByteChannelInStream(
        private val channel: SeekableByteChannel
    ) : IInStream {
        override fun seek(offset: Long, seekOrigin: Int): Long {
            val newPos = when (seekOrigin) {
                IInStream.SEEK_SET -> offset
                IInStream.SEEK_CUR -> channel.position() + offset
                IInStream.SEEK_END -> channel.size() + offset
                else -> throw SevenZipException("Unknown seek origin: $seekOrigin")
            }
            channel.position(newPos)
            return newPos
        }

        override fun read(data: ByteArray): Int {
            val buffer = ByteBuffer.wrap(data)
            val read = channel.read(buffer)
            return if (read == -1) 0 else read
        }

        override fun close() {
            channel.close()
        }
    }

    private class DeletingFileInputStream(
        private val file: File
    ) : FilterInputStream(FileInputStream(file)) {
        override fun close() {
            try {
                super.close()
            } finally {
                file.delete()
            }
        }
    }
}
