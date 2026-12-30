/*
 * Copyright (c) 2022 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.provider.ftp.client

import java8.nio.file.Path as Java8Path
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.time.chrono.IsoChronology
import java.time.format.DateTimeFormatter
import java.util.Collections
import java.util.Locale
import java.util.WeakHashMap
import java.util.concurrent.TimeUnit
import java8.nio.channels.SeekableByteChannel
import me.zhanghai.android.files.provider.common.DelegateInputStream
import me.zhanghai.android.files.provider.common.DelegateOutputStream
import me.zhanghai.android.files.provider.common.LocalWatchService
import me.zhanghai.android.files.provider.common.NotifyEntryModifiedOutputStream
import me.zhanghai.android.files.provider.common.NotifyEntryModifiedSeekableByteChannel
import org.apache.commons.net.ftp.FTPClient
import org.apache.commons.net.ftp.FTPClientConfig
import org.apache.commons.net.ftp.FTPCmd
import org.apache.commons.net.ftp.FTPFile
import org.apache.commons.net.ftp.FTPReply
import org.apache.commons.net.ftp.FTPSClient

object Client {
    private val TIMESTAMP_FORMATTER =
        DateTimeFormatter.ofPattern("yyyyMMddHHmmss", Locale.ROOT)
            .withChronology(IsoChronology.INSTANCE)
            .withZone(ZoneOffset.UTC)

    @Volatile
    lateinit var authenticator: Authenticator

    private data class PooledClient(
        val client: FTPClient,
        val releasedAtNanos: Long
    )

    private val clientPool = mutableMapOf<Authority, MutableList<PooledClient>>()

    private val directoryFilesCache = Collections.synchronizedMap(WeakHashMap<Path, FTPFile>())

    @Throws(IOException::class)
    private fun acquireClient(authority: Authority): FTPClient {
        while (true) {
            val client = acquireClientUnchecked(authority) ?: break
            if (!client.isConnected) {
                disconnectSafe(client)
                continue
            }
            val isAlive = try {
                client.sendNoOp()
            } catch (e: IOException) {
                e.printStackTrace()
                false
            }
            if (!isAlive) {
                closeClient(client)
                continue
            }
            return client
        }
        return createClient(authority)
    }

    private fun acquireClientUnchecked(authority: Authority): FTPClient? {
        val now = System.nanoTime()
        val expired = mutableListOf<FTPClient>()
        val selected = synchronized(clientPool) {
            evictExpiredLocked(now, expired)
            val pooledClients = clientPool[authority] ?: return@synchronized null
            val entry = pooledClients.removeLastOrNull()
            if (pooledClients.isEmpty()) {
                clientPool -= authority
            }
            entry?.client
        }
        expired.forEach(::closeClient)
        return selected
    }

    @Throws(IOException::class)
    private fun createClient(authority: Authority): FTPClient {
        val password = authenticator.getPassword(authority)
            ?: throw IOException("No password found for $authority")
        return authority.protocol.createClient().apply {
            configure(FTPClientConfig(""))
            connectTimeout = CONNECT_TIMEOUT_MILLIS
            defaultTimeout = IO_TIMEOUT_MILLIS
            setDataTimeout(Duration.ofMillis(IO_TIMEOUT_MILLIS.toLong()))
            controlKeepAliveTimeout = KEEP_ALIVE_INTERVAL_SECONDS
            controlKeepAliveReplyTimeout = KEEP_ALIVE_REPLY_TIMEOUT_MILLIS
            // This has to be set before connect().
            controlEncoding = authority.encoding
            listHiddenFiles = true
            connect(authority.host, authority.port)
            soTimeout = IO_TIMEOUT_MILLIS
            try {
                if (!FTPReply.isPositiveCompletion(replyCode)) {
                    throwNegativeReplyCodeException()
                }
                if (!login(authority.username, password)) {
                    throwNegativeReplyCodeException()
                }
            } catch (t: Throwable) {
                disconnect()
                throw t
            }
            // This has to be called after connect() despite being entirely local.
            if (authority.mode == Mode.PASSIVE) {
                enterLocalPassiveMode()
            }
            try {
                if (this is FTPSClient) {
                    // @see https://datatracker.ietf.org/doc/html/rfc4217#section-9
                    execPBSZ(0)
                    execPROT("P")
                }
                if (!setFileType(FTPClient.BINARY_FILE_TYPE)) {
                    throwNegativeReplyCodeException()
                }
            } catch (t: Throwable) {
                closeClient(this)
                throw t
            }
        }
    }

    private fun releaseClient(authority: Authority, client: FTPClient) {
        if (!client.isConnected) {
            disconnectSafe(client)
            return
        }
        val now = System.nanoTime()
        val evicted = mutableListOf<FTPClient>()
        synchronized(clientPool) {
            evictExpiredLocked(now, evicted)
            val pooledClients = clientPool.getOrPut(authority) { mutableListOf() }
            while (pooledClients.size >= MAX_IDLE_CLIENTS_PER_HOST) {
                evicted += pooledClients.removeAt(0).client
            }
            pooledClients += PooledClient(client, now)
        }
        evicted.forEach(::closeClient)
    }

    private fun evictExpiredLocked(nowNanos: Long, expired: MutableList<FTPClient>) {
        val iterator = clientPool.entries.iterator()
        while (iterator.hasNext()) {
            val list = iterator.next().value
            val listIter = list.iterator()
            while (listIter.hasNext()) {
                val entry = listIter.next()
                if (nowNanos - entry.releasedAtNanos > IDLE_TIMEOUT_NANOS) {
                    expired += entry.client
                    listIter.remove()
                }
            }
            if (list.isEmpty()) {
                iterator.remove()
            }
        }
    }

    private fun disconnectSafe(client: FTPClient) {
        try {
            client.disconnect()
        } catch (e: IOException) {
            e.printStackTrace()
        }
    }

    private fun closeClient(client: FTPClient) {
        try {
            client.logout()
        } catch (e: IOException) {
            e.printStackTrace()
        }
        disconnectSafe(client)
    }

    private inline fun <R> useClient(authority: Authority, block: (FTPClient) -> R): R {
        val client = acquireClient(authority)
        var keepAlive = false
        try {
            val result = block(client)
            keepAlive = true
            return result
        } catch (e: NegativeReplyCodeException) {
            // Protocol-level negative reply leaves the control channel synchronized.
            keepAlive = true
            throw e
        } finally {
            if (keepAlive) {
                releaseClient(authority, client)
            } else {
                closeClient(client)
            }
        }
    }

    @Throws(IOException::class)
    fun createDirectory(path: Path) {
        useClient(path.authority) { client ->
            if (!client.makeDirectory(path.remotePath)) {
                client.throwNegativeReplyCodeException()
            }
        }
        LocalWatchService.onEntryCreated(path as Java8Path)
    }

    @Throws(IOException::class)
    fun createFile(path: Path) {
        storeFile(path).close()
        LocalWatchService.onEntryCreated(path as Java8Path)
    }

    @Throws(IOException::class)
    fun delete(path: Path) {
        val file = listFile(path, true)
        delete(path, file.isDirectory)
    }

    @Throws(IOException::class)
    fun delete(path: Path, isDirectory: Boolean) {
        if (isDirectory) {
            deleteDirectory(path)
        } else {
            deleteFile(path)
        }
    }

    @Throws(IOException::class)
    fun deleteFile(path: Path) {
        useClient(path.authority) { client ->
            if (!client.deleteFile(path.remotePath)) {
                client.throwNegativeReplyCodeException()
            }
        }
        directoryFilesCache -= path
        LocalWatchService.onEntryDeleted(path as Java8Path)
    }

    @Throws(IOException::class)
    fun deleteDirectory(path: Path) {
        useClient(path.authority) { client ->
            if (!client.removeDirectory(path.remotePath)) {
                client.throwNegativeReplyCodeException()
            }
        }
        directoryFilesCache -= path
        LocalWatchService.onEntryDeleted(path as Java8Path)
    }

    @Throws(IOException::class)
    fun renameFile(source: Path, target: Path) {
        if (source.authority != target.authority) {
            throw IOException("Paths aren't on the same authority")
        }
        useClient(source.authority) { client ->
            if (!client.rename(source.remotePath, target.remotePath)) {
                client.throwNegativeReplyCodeException()
            }
        }
        directoryFilesCache -= source
        directoryFilesCache -= target
        LocalWatchService.onEntryDeleted(source as Java8Path)
        LocalWatchService.onEntryCreated(target as Java8Path)
    }

    @Throws(IOException::class)
    fun retrieveFile(path: Path): InputStream {
        val authority = path.authority
        val client = acquireClient(authority)
        val inputStream = try {
            client.retrieveFileStream(path.remotePath) ?: client.throwNegativeReplyCodeException()
        } catch (e: NegativeReplyCodeException) {
            releaseClient(authority, client)
            throw e
        } catch (t: Throwable) {
            closeClient(client)
            throw t
        }
        return CompletePendingCommandInputStream(inputStream, authority, client)
    }

    @Throws(IOException::class)
    fun listDirectory(path: Path): List<Path> {
        useClient(path.authority) { client ->
            val files = client.mlistDirCompat(path.remotePath)
                ?: client.throwNegativeReplyCodeException()
            return files.mapNotNull { file ->
                if (file.name == "." || file.name == "..") {
                    return@mapNotNull null
                }
                path.resolve(file.name).also { directoryFilesCache[it] = file }
            }
        }
    }

    @Throws(IOException::class)
    fun listFileOrNull(path: Path, noFollowLinks: Boolean): FTPFile? =
        try {
            listFile(path, noFollowLinks)
        } catch (e: NegativeReplyCodeException) {
            null
        }

    @Throws(IOException::class)
    fun listFile(path: Path, noFollowLinks: Boolean): FTPFile {
        val file = listFileNoFollowLinks(path, noFollowLinks)
        if (!file.isSymbolicLink || noFollowLinks) {
            return file
        }
        val targetString = file.link ?: throw IOException("FTPFile.getLink() returned null: $file")
        val target = path.resolve(targetString)
        return listFileNoFollowLinks(target, false)
    }

    @Throws(IOException::class)
    private fun listFileNoFollowLinks(path: Path, preserveCacheForSymbolicLink: Boolean): FTPFile {
        synchronized(directoryFilesCache) {
            directoryFilesCache[path]?.let {
                if (!(it.isSymbolicLink && preserveCacheForSymbolicLink)) {
                    directoryFilesCache -= path
                }
                return it
            }
        }
        useClient(path.authority) { client ->
            return client.mlistFileCompat(path.remotePath)
                ?: client.throwNegativeReplyCodeException()
        }
    }

    @Throws(IOException::class)
    fun openByteChannel(path: Path, isAppend: Boolean): SeekableByteChannel {
        val authority = path.authority
        val client = acquireClient(authority)
        val hasRest = try {
            client.hasFeature(FTPCmd.REST)
        } catch (t: Throwable) {
            closeClient(client)
            throw t
        }
        if (!hasRest) {
            releaseClient(authority, client)
            throw IOException("Missing feature ${FTPCmd.REST.command}")
        }
        return try {
            NotifyEntryModifiedSeekableByteChannel(
                FileByteChannel(
                    client, { releaseClient(authority, client) }, path.remotePath, isAppend
                ), path as Java8Path
            )
        } catch (t: Throwable) {
            closeClient(client)
            throw t
        }
    }

    @Throws(IOException::class)
    fun setLastModifiedTime(path: Path, lastModifiedTime: Instant) {
        val lastModifiedTimeString = TIMESTAMP_FORMATTER.format(lastModifiedTime)
        useClient(path.authority) { client ->
            if (!client.setModificationTimeCompat(path.remotePath, lastModifiedTimeString)) {
                client.throwNegativeReplyCodeException()
            }
        }
        LocalWatchService.onEntryModified(path as Java8Path)
    }

    @Throws(IOException::class)
    fun storeFile(path: Path): OutputStream {
        val authority = path.authority
        val client = acquireClient(authority)
        val outputStream = try {
            client.storeFileStream(path.remotePath) ?: client.throwNegativeReplyCodeException()
        } catch (e: NegativeReplyCodeException) {
            releaseClient(authority, client)
            throw e
        } catch (t: Throwable) {
            closeClient(client)
            throw t
        }
        return NotifyEntryModifiedOutputStream(
            CompletePendingCommandOutputStream(outputStream, authority, client), path as Java8Path
        )
    }

    interface Path {
        val authority: Authority
        val remotePath: String
        fun resolve(other: String): Path
    }

    private class CompletePendingCommandInputStream(
        inputStream: InputStream,
        private val authority: Authority,
        private val client: FTPClient
    ) : DelegateInputStream(inputStream) {
        private var closed = false

        @Throws(IOException::class)
        override fun close() {
            synchronized(this) {
                if (closed) return
                closed = true
            }
            var keepAlive = false
            try {
                super.close()
                if (!client.completePendingCommand()) {
                    // We may close the input stream before the file is fully read (may happen when
                    // decoding images) and it will result in an error reported here, but that's
                    // totally fine.
                    client.createNegativeReplyCodeException().printStackTrace()
                } else {
                    keepAlive = true
                }
            } finally {
                if (keepAlive) {
                    releaseClient(authority, client)
                } else {
                    closeClient(client)
                }
            }
        }
    }

    private class CompletePendingCommandOutputStream(
        outputStream: OutputStream,
        private val authority: Authority,
        private val client: FTPClient
    ) : DelegateOutputStream(outputStream) {
        private var closed = false

        @Throws(IOException::class)
        override fun close() {
            synchronized(this) {
                if (closed) return
                closed = true
            }
            var keepAlive = false
            try {
                super.close()
                if (!client.completePendingCommand()) {
                    client.throwNegativeReplyCodeException()
                }
                keepAlive = true
            } finally {
                if (keepAlive) {
                    releaseClient(authority, client)
                } else {
                    closeClient(client)
                }
            }
        }
    }

    private const val CONNECT_TIMEOUT_MILLIS = 20_000
    private const val IO_TIMEOUT_MILLIS = 60_000
    private const val KEEP_ALIVE_INTERVAL_SECONDS = 30L
    private const val KEEP_ALIVE_REPLY_TIMEOUT_MILLIS = 10_000
    private const val MAX_IDLE_CLIENTS_PER_HOST = 4
    private val IDLE_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(90)
}
