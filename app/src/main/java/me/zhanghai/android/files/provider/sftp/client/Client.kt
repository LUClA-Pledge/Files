/*
 * Copyright (c) 2021 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.provider.sftp.client

import java8.nio.channels.SeekableByteChannel
import me.zhanghai.android.files.provider.common.LocalWatchService
import me.zhanghai.android.files.util.closeSafe
import net.schmizz.keepalive.KeepAliveProvider
import net.schmizz.keepalive.KeepAliveRunner
import net.schmizz.sshj.DefaultConfig
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.sftp.FileAttributes
import net.schmizz.sshj.sftp.FileMode
import net.schmizz.sshj.sftp.OpenMode
import net.schmizz.sshj.sftp.PacketType
import net.schmizz.sshj.sftp.RemoteFile
import net.schmizz.sshj.sftp.Response
import net.schmizz.sshj.sftp.SFTPClient
import net.schmizz.sshj.sftp.SFTPException
import net.schmizz.sshj.transport.TransportException
import net.schmizz.sshj.userauth.UserAuthException
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InterruptedIOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.nio.channels.ClosedByInterruptException
import java.util.Collections
import java.util.EnumSet
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java8.nio.file.Path as Java8Path

object Client {
    @Volatile
    lateinit var authenticator: Authenticator

    private class ManagedClient(
        val sshClient: SSHClient,
        val sftpClient: SFTPClient
    ) : Closeable {
        private val activeChannels = AtomicInteger(0)
        private val retired = AtomicBoolean(false)

        val isConnected: Boolean
            get() = sshClient.isConnected && sftpClient.sftpEngine.subsystem.isOpen

        val isUsable: Boolean
            get() = !retired.get() && isConnected

        fun acquireChannel() {
            activeChannels.incrementAndGet()
        }

        fun releaseChannel() {
            if (activeChannels.decrementAndGet() == 0 && retired.get()) {
                closeSafe()
            }
        }

        fun retire(forceClose: Boolean = false) {
            retired.set(true)
            if (forceClose || activeChannels.get() == 0 || !isConnected) {
                closeSafe()
            }
        }

        override fun close() {
            sftpClient.closeSafe()
            sshClient.closeSafe()
        }
    }

    private val clients = ConcurrentHashMap<Authority, ManagedClient>()
    private val authorityLocks = ConcurrentHashMap<Authority, Any>()

    private val directoryFileAttributesCache =
        Collections.synchronizedMap(WeakHashMap<Path, FileAttributes>())

    @Throws(ClientException::class)
    fun access(path: Path, flags: Set<OpenMode>) {
        val (file, managed) = openWithManaged(path, flags, FileAttributes.EMPTY)
        try {
            file.close()
        } catch (e: IOException) {
            if (e.isConnectionBroken()) invalidateClient(path.authority, managed)
            throw ClientException(e)
        }
    }

    internal fun IOException.isConnectionBroken(): Boolean {
        if (isCancellationOrInterrupt()) return false
        return this !is SFTPException ||
            statusCode == Response.StatusCode.UNKNOWN ||
            generateSequence<Throwable>(this) { it.cause }.any {
                it is TimeoutException || it is SocketTimeoutException || it is TransportException
            }
    }

    internal fun Throwable.isCancellationOrInterrupt(): Boolean =
        Thread.currentThread().isInterrupted || generateSequence(this) { it.cause }.any { cause ->
            cause is InterruptedException ||
                (cause is InterruptedIOException && cause !is SocketTimeoutException) ||
                cause is ClosedByInterruptException
        }

    internal fun Throwable.findHostKeyChanged(): SftpHostKeyChangedException? =
        generateSequence(this) { it.cause }
            .firstOrNull { it is SftpHostKeyChangedException } as? SftpHostKeyChangedException

    internal fun Throwable.isRetryableConnectFailure(): Boolean {
        if (isCancellationOrInterrupt() || findHostKeyChanged() != null) return false
        if (this is UserAuthException) {
            return generateSequence<Throwable>(this) { it.cause }.any {
                it is SocketTimeoutException || it is TimeoutException || it is TransportException
            }
        }
        return this is IOException
    }

    @Throws(ClientException::class)
    private inline fun <T> withClient(
        authority: Authority,
        retryOnStaleConnection: Boolean,
        maxConnectAttempts: Int = MAX_CONNECT_ATTEMPTS,
        block: (ManagedClient) -> T
    ): T {
        var retried = false
        while (true) {
            val (managed, reused) = getClient(authority, maxConnectAttempts)
            try {
                return block(managed)
            } catch (e: IOException) {
                val broken = e.isConnectionBroken()
                if (broken) invalidateClient(authority, managed)
                if (broken && retryOnStaleConnection && reused && !retried && !e.isCancellationOrInterrupt()) {
                    retried = true
                    continue
                }
                throw ClientException(e)
            }
        }
    }

    @Throws(ClientException::class)
    fun lstat(path: Path): FileAttributes {
        synchronized(directoryFileAttributesCache) {
            directoryFileAttributesCache[path]?.let {
                return it.also { directoryFileAttributesCache -= path }
            }
        }
        return withClient(path.authority, retryOnStaleConnection = true) { it.sftpClient.lstat(path.remotePath) }
    }

    @Throws(ClientException::class)
    fun mkdir(path: Path, attributes: FileAttributes) {
        withClient(path.authority, retryOnStaleConnection = false) {
            it.sftpClient.sftpEngine.makeDir(path.remotePath, attributes)
        }
        LocalWatchService.onEntryCreated(path as Java8Path)
    }

    @Throws(ClientException::class)
    private fun openWithManaged(
        path: Path,
        flags: Set<OpenMode>,
        attributes: FileAttributes
    ): Pair<RemoteFile, ManagedClient> =
        withClient(path.authority, retryOnStaleConnection = flags.all { it == OpenMode.READ }) {
            it.sftpClient.open(path.remotePath, flags, attributes) to it
        }

    @Throws(ClientException::class)
    fun openByteChannel(
        path: Path,
        flags: Set<OpenMode>,
        attributes: FileAttributes
    ): SeekableByteChannel {
        val (file, managed) = openWithManaged(path, flags, attributes)
        val isWritable = flags.contains(OpenMode.WRITE) || flags.contains(OpenMode.APPEND)
        if (isWritable && flags.contains(OpenMode.CREAT)) {
            LocalWatchService.onEntryCreated(path as Java8Path)
        }
        managed.acquireChannel()
        return FileByteChannel(
            file = file,
            isAppend = flags.contains(OpenMode.APPEND),
            onConnectionBroken = { invalidateClient(path.authority, managed) },
            onClosed = {
                managed.releaseChannel()
                if (isWritable) {
                    LocalWatchService.onEntryModified(path as Java8Path)
                }
            }
        )
    }

    @Throws(ClientException::class)
    fun readlink(path: Path): String =
        withClient(path.authority, retryOnStaleConnection = true) { it.sftpClient.readlink(path.remotePath) }

    @Throws(ClientException::class)
    fun realpath(path: Path): Path =
        path.resolve(
            withClient(path.authority, retryOnStaleConnection = true) { it.sftpClient.canonicalize(path.remotePath) }
        )

    @Throws(ClientException::class)
    fun remove(path: Path) {
        val attributes = lstat(path)
        if (attributes.type == FileMode.Type.DIRECTORY) rmdir(path) else unlink(path)
    }

    // Note that unlike POSIX rename(), this won't overwrite an existing file.
    @Throws(ClientException::class)
    fun rename(path: Path, newPath: Path) {
        if (newPath.authority != path.authority) {
            throw ClientException(
                SFTPException(Response.StatusCode.FAILURE, "Paths aren't on the same authority")
            )
        }
        withClient(path.authority, retryOnStaleConnection = false) {
            it.sftpClient.rename(path.remotePath, newPath.remotePath)
        }
        directoryFileAttributesCache -= path
        directoryFileAttributesCache -= newPath
        LocalWatchService.onEntryDeleted(path as Java8Path)
        LocalWatchService.onEntryCreated(newPath as Java8Path)
    }

    @Throws(ClientException::class)
    fun rmdir(path: Path) {
        withClient(path.authority, retryOnStaleConnection = false) { it.sftpClient.rmdir(path.remotePath) }
        directoryFileAttributesCache -= path
        LocalWatchService.onEntryDeleted(path as Java8Path)
    }

    @Throws(ClientException::class)
    fun scandir(path: Path): List<Path> {
        val files = withClient(path.authority, retryOnStaleConnection = true) { it.sftpClient.ls(path.remotePath) }
        return files.map { file ->
            // The attributes here are from lstat().
            // https://github.com/openssh/openssh-portable/blob/71241fc05db4bbb11bb29340b44b92e2575373d8/sftp-server.c#L1110
            path.resolve(file.name).also { directoryFileAttributesCache[it] = file.attributes }
        }
    }

    @Throws(ClientException::class)
    fun setstat(path: Path, attributes: FileAttributes) {
        withClient(path.authority, retryOnStaleConnection = false) {
            it.sftpClient.setattr(path.remotePath, attributes)
        }
        directoryFileAttributesCache -= path
        LocalWatchService.onEntryModified(path as Java8Path)
    }

    @Throws(ClientException::class)
    fun stat(path: Path): FileAttributes {
        synchronized(directoryFileAttributesCache) {
            directoryFileAttributesCache[path]?.let {
                if (it.type != FileMode.Type.SYMLINK) {
                    return it.also { directoryFileAttributesCache -= path }
                }
            }
        }
        return withClient(path.authority, retryOnStaleConnection = true) { it.sftpClient.stat(path.remotePath) }
    }

    @Throws(ClientException::class)
    fun symlink(link: Path, target: String) {
        withClient(link.authority, retryOnStaleConnection = false) {
            it.sftpClient.symlink(link.remotePath, target)
        }
        LocalWatchService.onEntryCreated(link as Java8Path)
    }

    @Throws(ClientException::class)
    fun unlink(path: Path) {
        withClient(path.authority, retryOnStaleConnection = false) { it.sftpClient.rm(path.remotePath) }
        directoryFileAttributesCache -= path
        LocalWatchService.onEntryDeleted(path as Java8Path)
    }

    data class MountPointInfo(
        val path: String,
        val fsType: String?,
        val totalBytes: Long,
        val freeBytes: Long
    )

    @Throws(ClientException::class)
    fun statVfs(path: Path): Pair<Long, Long>? =
        withClient(path.authority, retryOnStaleConnection = true, maxConnectAttempts = 1) { managed ->
            val client = managed.sftpClient
            if (!client.sftpEngine.supportsServerExtension("statvfs", "openssh.com")) null
            else statVfsLocked(client, path.remotePath.ifEmpty { "/" })
        }

    @Throws(ClientException::class)
    fun listMountPoints(path: Path): List<MountPointInfo> =
        withClient(path.authority, retryOnStaleConnection = true) { managed ->
            val client = managed.sftpClient
            if (!client.sftpEngine.supportsServerExtension("statvfs", "openssh.com")) {
                return@withClient emptyList()
            }
            val mountEntries = readProcMounts(client)
            val candidates = linkedMapOf<String, String?>()
            candidates["/"] = mountEntries["/"]
            val configuredPath = path.remotePath
            if (configuredPath.startsWith("/")) {
                candidates.putIfAbsent(configuredPath, mountEntries[configuredPath])
            }
            for ((mountPoint, fsType) in mountEntries) {
                if (candidates.size >= MAX_MOUNT_CANDIDATES) break
                candidates.putIfAbsent(mountPoint, fsType)
            }
            val results = mutableListOf<MountPointInfo>()
            for ((mountPoint, fsType) in candidates) {
                val space = runCatching { statVfsLocked(client, mountPoint) }.getOrNull() ?: continue
                results += MountPointInfo(
                    path = mountPoint,
                    fsType = fsType,
                    totalBytes = space.first,
                    freeBytes = space.second
                )
            }
            results.sortedWith(
                compareByDescending<MountPointInfo> { it.path == "/" }
                    .thenByDescending { it.totalBytes }
                    .thenBy { it.path }
            )
        }

    @Throws(IOException::class)
    private fun statVfsLocked(client: SFTPClient, remotePath: String): Pair<Long, Long>? {
        val engine = client.sftpEngine
        val request = engine.newExtendedRequest("statvfs@openssh.com")
            .putString(remotePath.ifEmpty { "/" })
        val response = try {
            engine.request(request).retrieve(8L, TimeUnit.SECONDS)
        } catch (e: SFTPException) {
            if (generateSequence<Throwable>(e) { it.cause }.any { it is TimeoutException } &&
                engine.subsystem.isOpen) {
                return null
            }
            throw e
        }
        if (response.type != PacketType.EXTENDED_REPLY) {
            return null
        }
        val blockSize = response.readUInt64()
        val fragmentSize = response.readUInt64()
        val blocks = response.readUInt64()
        val blocksFree = response.readUInt64()
        val blocksAvailable = response.readUInt64()
        val unitSize = if (fragmentSize > 0L) fragmentSize else blockSize
        if (unitSize <= 0L || blocks <= 0L) return null
        val total = blocks * unitSize
        val effectiveAvailBlocks = when {
            blocksAvailable > 0L -> blocksAvailable.coerceAtMost(blocks)
            blocksFree > 0L -> blocksFree.coerceAtMost(blocks)
            else -> 0L
        }
        val free = (effectiveAvailBlocks * unitSize).coerceAtLeast(0L)
        return if (total <= 0L) null else total to free
    }

    private fun readProcMounts(client: SFTPClient): Map<String, String> {
        val content = try {
            client.open("/proc/mounts", EnumSet.of(OpenMode.READ)).use { remoteFile ->
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                var offset = 0L
                while (offset < MAX_PROC_MOUNTS_BYTES) {
                    val read = remoteFile.read(offset, buffer, 0, buffer.size)
                    if (read <= 0) break
                    out.write(buffer, 0, read)
                    offset += read
                }
                out.toString(Charsets.UTF_8.name())
            }
        } catch (_: IOException) {
            return emptyMap()
        }
        val byDevice = linkedMapOf<String, MutableList<Pair<String, String>>>()
        val nonDevice = linkedMapOf<String, String>()
        for (line in content.lineSequence()) {
            val parts = line.trim().split(' ')
            if (parts.size < 3) continue
            val device = parts[0]
            val mountPoint = unescapeMountPath(parts[1])
            val fsType = parts[2]
            if (!mountPoint.startsWith("/")) continue
            if (fsType in IGNORED_FS_TYPES) continue
            if (isIgnoredMountPrefix(mountPoint)) continue
            if (device.startsWith("/dev/")) {
                byDevice.getOrPut(device) { mutableListOf() } += mountPoint to fsType
            } else {
                nonDevice.putIfAbsent(mountPoint, fsType)
            }
        }
        val result = linkedMapOf<String, String>()
        for ((_, entries) in byDevice) {
            val chosen = entries.firstOrNull { it.first == "/" }
                ?: entries.minByOrNull { it.first.length }
                ?: continue
            result[chosen.first] = chosen.second
        }
        for ((mountPoint, fsType) in nonDevice) {
            result.putIfAbsent(mountPoint, fsType)
        }
        return result
    }

    private fun isIgnoredMountPrefix(mountPoint: String): Boolean =
        IGNORED_MOUNT_PREFIXES.any { prefix ->
            mountPoint == prefix || mountPoint.startsWith("$prefix/")
        }

    private fun unescapeMountPath(raw: String): String =
        OCTAL_ESCAPE_REGEX.replace(raw) { match ->
            match.groupValues[1].toInt(8).toChar().toString()
        }

    private const val MAX_PROC_MOUNTS_BYTES = 256 * 1024L
    private const val MAX_MOUNT_CANDIDATES = 24
    private val OCTAL_ESCAPE_REGEX = Regex("\\\\([0-7]{3})")
    private val IGNORED_FS_TYPES = setOf(
        "proc", "sysfs", "devtmpfs", "devpts", "tmpfs", "cgroup", "cgroup2", "pstore", "bpf",
        "tracefs", "debugfs", "securityfs", "configfs", "fusectl", "mqueue", "hugetlbfs",
        "autofs", "rpc_pipefs", "nsfs", "ramfs", "squashfs", "overlay", "efivarfs",
        "binfmt_misc", "selinuxfs", "devfs", "sockfs", "pipefs", "anon_inodefs", "systemd-1"
    )
    private val IGNORED_MOUNT_PREFIXES = listOf(
        "/proc", "/sys", "/dev", "/run", "/boot", "/snap",
        "/var/lib/docker", "/var/lib/containerd", "/var/snap"
    )

    fun invalidateHost(host: String, port: Int) {
        val targetId = SftpHostKeyStore.hostKeyId(host, port)
        for (authority in clients.keys.toList()) {
            if (SftpHostKeyStore.hostKeyId(authority.host, authority.port) == targetId) {
                invalidateClient(authority, forceClose = true)
            }
        }
    }

    private fun invalidateClient(
        authority: Authority,
        expected: ManagedClient? = null,
        forceClose: Boolean = false
    ) {
        val removed = if (expected != null) {
            if (clients.remove(authority, expected)) expected else null
        } else {
            clients.remove(authority)
        }
        removed?.retire(forceClose = forceClose)
    }

    @Throws(ClientException::class)
    private fun getClient(
        authority: Authority,
        maxConnectAttempts: Int = MAX_CONNECT_ATTEMPTS
    ): Pair<ManagedClient, Boolean> {
        clients[authority]?.takeIf { it.isUsable }?.let { return it to true }
        synchronized(authorityLocks.computeIfAbsent(authority) { Any() }) {
            clients[authority]?.let { existing ->
                if (existing.isUsable) return existing to true
                clients.remove(authority, existing)
                existing.retire()
            }
            val authentication = authenticator.getAuthentication(authority)
                ?: throw ClientException("No authentication found for $authority")
            val managed = connectWithRetry(maxAttempts = maxConnectAttempts) { attempt ->
                val addresses = runCatching { InetAddress.getAllByName(authority.host) }.getOrNull()
                    ?.sortedBy { it !is Inet4Address }
                val target = addresses?.takeIf { it.isNotEmpty() }?.let { it[(attempt - 1) % it.size] }
                connectOnce(authority, authentication, target)
            }
            clients[authority] = managed
            return managed to false
        }
    }

    @Throws(ClientException::class)
    internal fun <T> connectWithRetry(
        maxAttempts: Int,
        backoffMillis: (attempt: Int) -> Long = { CONNECT_RETRY_BACKOFF_BASE_MILLIS * it },
        sleepFn: (Long) -> Unit = { Thread.sleep(it) },
        attemptConnect: (attempt: Int) -> T
    ): T {
        val totalAttempts = maxAttempts.coerceAtLeast(1)
        var lastError: Throwable? = null
        for (attempt in 1..totalAttempts) {
            if (Thread.currentThread().isInterrupted) {
                throw ClientException(InterruptedIOException("SFTP connection interrupted"))
            }
            try {
                return attemptConnect(attempt)
            } catch (e: Throwable) {
                if (e is Error) throw e
                e.findHostKeyChanged()?.let { throw ClientException(it) }
                lastError = e
                if (attempt >= totalAttempts || !e.isRetryableConnectFailure()) throw ClientException(e)
                val delayMs = backoffMillis(attempt)
                if (delayMs > 0L) {
                    try {
                        sleepFn(delayMs)
                    } catch (interrupted: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw ClientException(
                            InterruptedIOException("SFTP reconnect interrupted").apply { initCause(interrupted) }
                        )
                    }
                }
            }
        }
        throw ClientException(lastError ?: IOException("Failed to connect SFTP"))
    }

    @Throws(IOException::class)
    private fun connectOnce(
        authority: Authority,
        authentication: Authentication,
        targetAddress: InetAddress?
    ): ManagedClient {
        val config = DefaultConfig().apply {
            timeoutMs = IO_TIMEOUT_MILLIS
            keepAliveProvider = KeepAliveProvider.KEEP_ALIVE
        }
        val sshClient = object : SSHClient(config) {
            override fun makeInetSocketAddress(hostname: String, port: Int): InetSocketAddress =
                targetAddress?.let { InetSocketAddress(it, port) } ?: super.makeInetSocketAddress(hostname, port)
        }.apply {
            addHostKeyVerifier(SftpHostKeyStore.default.verifier)
            connectTimeout = CONNECT_TIMEOUT_MILLIS
            timeout = IO_TIMEOUT_MILLIS
            // Must be configured BEFORE connect() so SSHClient.onConnect() starts the KeepAlive thread.
            connection.keepAlive.apply {
                keepAliveInterval = KEEP_ALIVE_INTERVAL_SECONDS
                if (this is KeepAliveRunner) maxAliveCount = KEEP_ALIVE_MAX_COUNT
            }
        }
        return try {
            sshClient.connect(authority.host, authority.port)
            sshClient.auth(authority.username, authentication.toAuthMethods())
            val sftpClient = sshClient.newSFTPClient()
            sftpClient.sftpEngine.timeoutMs = IO_TIMEOUT_MILLIS
            ManagedClient(sshClient, sftpClient)
        } catch (e: IOException) {
            sshClient.closeSafe()
            throw e
        } catch (e: RuntimeException) {
            sshClient.closeSafe()
            throw e
        }
    }

    private const val CONNECT_TIMEOUT_MILLIS = 15_000
    private const val IO_TIMEOUT_MILLIS = 60_000
    private const val KEEP_ALIVE_INTERVAL_SECONDS = 20
    private const val KEEP_ALIVE_MAX_COUNT = 3
    private const val MAX_CONNECT_ATTEMPTS = 4
    private const val CONNECT_RETRY_BACKOFF_BASE_MILLIS = 1_000L

    interface Path {
        val authority: Authority
        val remotePath: String
        fun resolve(other: String): Path
    }
}
