/*
 * Copyright (c) 2020 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.provider.common

import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

private const val PIPELINE_BUFFER_SIZE = 128 * 1024
private const val PIPELINE_QUEUE_CAPACITY = 6

private class PipelineChunk(
    val buffer: ByteArray,
    var length: Int = 0
)

private val EOF_CHUNK = PipelineChunk(ByteArray(0), -1)

// Double-buffered asynchronous producer-consumer stream copy so cross-storage network reads and
// writes overlap instead of blocking each other on every 8 KB chunk.
@Throws(IOException::class)
fun InputStream.copyTo(
    outputStream: OutputStream,
    intervalMillis: Long,
    listener: ((Long) -> Unit)?
) {
    val filledQueue = ArrayBlockingQueue<PipelineChunk>(PIPELINE_QUEUE_CAPACITY + 1)
    val freeQueue = ArrayBlockingQueue<PipelineChunk>(PIPELINE_QUEUE_CAPACITY)
    repeat(PIPELINE_QUEUE_CAPACITY) {
        freeQueue.put(PipelineChunk(ByteArray(PIPELINE_BUFFER_SIZE)))
    }
    val readerError = AtomicReference<Throwable?>(null)
    val cancelled = AtomicBoolean(false)

    val readerThread = Thread({
        try {
            while (!cancelled.get()) {
                val chunk = freeQueue.take()
                if (cancelled.get()) {
                    break
                }
                val readSize = read(chunk.buffer)
                if (readSize == -1) {
                    filledQueue.put(EOF_CHUNK)
                    return@Thread
                }
                chunk.length = readSize
                filledQueue.put(chunk)
            }
        } catch (t: Throwable) {
            if (!cancelled.get()) {
                readerError.compareAndSet(null, t)
            }
            filledQueue.offer(EOF_CHUNK)
        }
    }, "VFiles-CopyReader")
    readerThread.isDaemon = true
    readerThread.start()

    var lastProgressMillis = System.currentTimeMillis()
    var copiedSize = 0L
    try {
        while (true) {
            throwIfInterrupted()
            val chunk = try {
                filledQueue.take()
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw InterruptedIOException().apply { initCause(e) }
            }
            if (chunk === EOF_CHUNK) {
                readerError.get()?.let { err ->
                    when (err) {
                        is IOException -> throw err
                        is Error -> throw err
                        else -> throw IOException(err)
                    }
                }
                break
            }
            val length = chunk.length
            outputStream.write(chunk.buffer, 0, length)
            freeQueue.put(chunk)
            copiedSize += length.toLong()
            throwIfInterrupted()
            val currentTimeMillis = System.currentTimeMillis()
            if (listener != null && currentTimeMillis >= lastProgressMillis + intervalMillis) {
                listener(copiedSize)
                lastProgressMillis = currentTimeMillis
                copiedSize = 0
            }
        }
        if (copiedSize > 0L) {
            listener?.invoke(copiedSize)
        }
    } catch (t: Throwable) {
        cancelled.set(true)
        readerThread.interrupt()
        // Unblock reader if it's waiting on freeQueue/filledQueue.
        filledQueue.clear()
        freeQueue.offer(PipelineChunk(ByteArray(0)))
        throw t
    } finally {
        cancelled.set(true)
        try {
            readerThread.join(2000)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }
}

@Throws(IOException::class)
fun InputStream.readFully(buffer: ByteArray, offset: Int, length: Int): Int {
    var totalReadSize = 0
    while (totalReadSize < length) {
        val readSize = read(buffer, offset + totalReadSize, length - totalReadSize)
        if (readSize == -1) {
            break
        }
        totalReadSize += readSize
    }
    return totalReadSize
}

@Throws(InterruptedIOException::class)
private fun throwIfInterrupted() {
    if (Thread.interrupted()) {
        throw InterruptedIOException()
    }
}
