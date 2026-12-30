/*
 * Copyright (c) 2023 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.provider.archive

import android.system.OsConstants
import java8.nio.file.FileSystemException
import java8.nio.file.Path
import me.zhanghai.android.files.provider.common.DelegateInputStream
import me.zhanghai.android.libarchive.ArchiveException
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException

fun ArchiveException.isPasswordError(): Boolean {
    val msg = message ?: return false
    return msg == ArchivePasswordRequiredException.INCORRECT_PASSWORD_REASON ||
        msg == "Passphrase required for this entry" ||
        msg.contains("passphrase", ignoreCase = true) ||
        msg.contains("incorrect password", ignoreCase = true)
}

fun ArchiveException.isUnsupportedEncryption(): Boolean {
    val msg = message ?: return false
    return msg == "The archive header is encrypted, but currently not supported" ||
        msg.contains("Reading encrypted data is not currently supported", ignoreCase = true) ||
        msg.contains("Encryption is not supported", ignoreCase = true) ||
        msg.contains("Encrypted file is unsupported", ignoreCase = true) ||
        msg.contains("header is encrypted", ignoreCase = true)
}

fun ArchiveException.toFileSystemOrInterruptedIOException(file: Path): IOException =
    when {
        // See also ReadArchive.toArchiveException .
        code == OsConstants.EINTR -> InterruptedIOException(message)
        // See also libarchive/archive_read_support_format_zip.c .
        isPasswordError() -> ArchivePasswordRequiredException(
            file,
            if (message?.contains("incorrect", ignoreCase = true) == true) {
                ArchivePasswordRequiredException.INCORRECT_PASSWORD_REASON
            } else {
                message
            }
        )
        // See also libarchive/archive_read_support_format_7zip.c .
        message == "The archive header is encrypted, but currently not supported" ->
            ArchiveHeaderEncryptedException(file.toString(), message)
        else -> FileSystemException(file.toString(), null, message)
    }.apply { initCause(this@toFileSystemOrInterruptedIOException) }

class ArchiveExceptionInputStream(
    inputStream: InputStream,
    private val file: Path
) : DelegateInputStream(inputStream) {
    @Throws(IOException::class)
    override fun read(): Int =
        try {
            super.read()
        } catch (e: ArchiveException) {
            throw e.toFileSystemOrInterruptedIOException(file)
        }

    @Throws(IOException::class)
    override fun read(b: ByteArray): Int =
        try {
            super.read(b)
        } catch (e: ArchiveException) {
            throw e.toFileSystemOrInterruptedIOException(file)
        }

    @Throws(IOException::class)
    override fun read(b: ByteArray, off: Int, len: Int): Int =
        try {
            super.read(b, off, len)
        } catch (e: ArchiveException) {
            throw e.toFileSystemOrInterruptedIOException(file)
        }

    @Throws(IOException::class)
    override fun skip(n: Long): Long = try {
        super.skip(n)
    } catch (e: ArchiveException) {
        throw e.toFileSystemOrInterruptedIOException(file)
    }

    @Throws(IOException::class)
    override fun available(): Int =
        try {
            super.available()
        } catch (e: ArchiveException) {
            throw e.toFileSystemOrInterruptedIOException(file)
        }

    @Throws(IOException::class)
    override fun close() {
        try {
            super.close()
        } catch (e: ArchiveException) {
            throw e.toFileSystemOrInterruptedIOException(file)
        }
    }

    @Throws(IOException::class)
    override fun reset() {
        try {
            super.reset()
        } catch (e: ArchiveException) {
            throw e.toFileSystemOrInterruptedIOException(file)
        }
    }
}
