/*
 * Copyright (c) 2021 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.provider.sftp.client

import me.zhanghai.android.files.provider.common.AbstractFileByteChannel
import me.zhanghai.android.files.provider.common.EMPTY
import me.zhanghai.android.files.provider.common.asFuture
import me.zhanghai.android.files.provider.common.map
import me.zhanghai.android.files.util.closeSafe
import me.zhanghai.android.files.util.findCauseByClass
import net.schmizz.sshj.sftp.PacketType
import net.schmizz.sshj.sftp.RemoteFile
import net.schmizz.sshj.sftp.RemoteFileAccessor
import net.schmizz.sshj.sftp.Response
import net.schmizz.sshj.sftp.SFTPException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.channels.AsynchronousCloseException
import java.nio.channels.ClosedByInterruptException
import java.util.concurrent.ExecutionException
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

class FileByteChannel(
    private val file: RemoteFile,
    isAppend: Boolean,
    private val onConnectionBroken: () -> Unit = {},
    private val onClosed: () -> Unit = {}
) : AbstractFileByteChannel(isAppend) {
    override fun onReadAsync(position: Long, size: Int, timeoutMillis: Long): Future<ByteBuffer> =
        try {
            RemoteFileAccessor.asyncRead(file, position, size)
        } catch (e: IOException) {
            throw e.maybeToSpecificException()
        }
            .asFuture()
            .withDefaultTimeout(timeoutMillis)
            .map(
                { response ->
                    val dataLength: Int
                    when (response.type) {
                        PacketType.STATUS -> {
                            response.ensureStatusIs(Response.StatusCode.EOF)
                            return@map ByteBuffer::class.EMPTY
                        }
                        PacketType.DATA -> {
                            dataLength = response.readUInt32AsInt()
                        }
                        else -> throw SFTPException("Unexpected packet type ${response.type}")
                    }
                    if (dataLength == 0) {
                        return@map ByteBuffer::class.EMPTY
                    }
                    val length = dataLength.coerceAtMost(size)
                    ByteBuffer.wrap(response.array(), response.rpos(), length)
                }, { e ->
                    ((e as? ExecutionException)?.cause as? IOException)?.maybeToSpecificException()
                        ?.let { ExecutionException(it) } ?: e
                }
            )

    @Throws(IOException::class)
    override fun onWrite(position: Long, source: ByteBuffer) {
        // Split writes into 32 KiB chunks so SSH_FXP_WRITE packets never exceed OpenSSH's
        // 256 KiB max packet limit.
        var currentPosition = position
        try {
            if (source.hasArray()) {
                val array = source.array()
                val arrayOffset = source.arrayOffset()
                while (source.hasRemaining()) {
                    val chunkSize = source.remaining().coerceAtMost(MAX_WRITE_CHUNK_SIZE)
                    file.write(
                        currentPosition, array, arrayOffset + source.position(), chunkSize
                    )
                    source.position(source.position() + chunkSize)
                    currentPosition += chunkSize
                }
            } else {
                val buffer = ByteArray(source.remaining().coerceAtMost(MAX_WRITE_CHUNK_SIZE))
                while (source.hasRemaining()) {
                    val chunkSize = source.remaining().coerceAtMost(buffer.size)
                    source.get(buffer, 0, chunkSize)
                    file.write(currentPosition, buffer, 0, chunkSize)
                    currentPosition += chunkSize
                }
            }
        } catch (e: IOException) {
            throw e.maybeToSpecificException()
        }
    }

    @Throws(IOException::class)
    override fun onTruncate(size: Long) {
        try {
            file.setLength(size)
        } catch (e: IOException) {
            throw e.maybeToSpecificException()
        }
    }

    @Throws(IOException::class)
    override fun onSize(): Long =
        try{
            file.length()
        } catch (e: IOException) {
            throw e.maybeToSpecificException()
        }

    private fun IOException.maybeToSpecificException(): IOException =
        when {
            this is SFTPException && statusCode == Response.StatusCode.INVALID_HANDLE -> {
                setClosed()
                AsynchronousCloseException().apply { initCause(this@maybeToSpecificException) }
            }
            Thread.currentThread().isInterrupted ||
                this is ClosedByInterruptException ||
                (this is InterruptedIOException && this !is SocketTimeoutException) ||
                findCauseByClass<InterruptedException>() != null -> {
                closeSafe()
                if (this is ClosedByInterruptException) {
                    this
                } else {
                    ClosedByInterruptException().apply { initCause(this@maybeToSpecificException) }
                }
            }
            this !is SFTPException || statusCode == Response.StatusCode.UNKNOWN -> {
                onConnectionBroken()
                this
            }
            else -> this
        }

    companion object {
        private const val MAX_WRITE_CHUNK_SIZE = 32 * 1024
    }

    @Throws(IOException::class)
    override fun onClose() {
        try {
            file.close()
        } catch (e: SFTPException) {
            // NO_SUCH_FILE is returned when canceling an in-progress copy to SFTP server.
            if (e.statusCode != Response.StatusCode.NO_SUCH_FILE) {
                throw e.maybeToSpecificException()
            }
        } catch (e: IOException) {
            throw e.maybeToSpecificException()
        } finally {
            onClosed()
        }
    }

    private fun <T> Future<T>.withDefaultTimeout(timeoutMillis: Long): Future<T> =
        if (timeoutMillis <= 0L) this else object : Future<T> by this {
            override fun get(): T = try {
                get(timeoutMillis, TimeUnit.MILLISECONDS)
            } catch (e: TimeoutException) {
                throw ExecutionException(SocketTimeoutException("SFTP read timed out").apply { initCause(e) })
            }
        }
}
