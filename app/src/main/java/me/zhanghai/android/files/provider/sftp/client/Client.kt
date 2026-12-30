/*
 * Copyright (c) 2021 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.provider.sftp.client

import java8.nio.channels.SeekableByteChannel
import me.zhanghai.android.files.provider.common.LocalWatchService
import me.zhanghai.android.files.provider.common.NotifyEntryModifiedSeekableByteChannel
import me.zhanghai.android.files.util.closeSafe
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
import java.io.IOException
import java.util.Collections
import java.util.EnumSet
import java.util.WeakHashMap
import java.util.concurrent.TimeUnit
import java8.nio.file.Path as Java8Path

object Client {
    @Volatile
    lateinit var authenticator: Authenticator

    private val clients = mutableMapOf<Authority, SFTPClient>()

    private val directoryFileAttributesCache =
        Collections.synchronizedMap(WeakHashMap<Path, FileAttributes>())

    @Throws(ClientException::class)
    fun access(path: Path, flags: Set<OpenMode>) {
        val file = open(path, flags, FileAttributes.EMPTY)
        try {
            file.close()
        } catch (e: IOException) {
            throw ClientException(e)
        }
    }

    private fun IOException.isConnectionBroken(): Boolean =
        this !is SFTPException || statusCode == Response.StatusCode.UNKNOWN

    @Throws(ClientException::class)
    fun lstat(path: Path): FileAttributes {
        val client = getClient(path.authority)
        synchronized(directoryFileAttributesCache) {
            directoryFileAttributesCache[path]?.let {
                return it.also { directoryFileAttributesCache -= path }
            }
        }
        return try {
            client.lstat(path.remotePath)
        } catch (e: IOException) {
            if (e.isConnectionBroken()) {
                invalidateClient(path.authority)
            }
            throw ClientException(e)
        }
    }

    @Throws(ClientException::class)
    fun mkdir(path: Path, attributes: FileAttributes) {
        val client = getClient(path.authority)
        try {
            client.sftpEngine.makeDir(path.remotePath, attributes)
        } catch (e: IOException) {
            if (e.isConnectionBroken()) {
                invalidateClient(path.authority)
            }
            throw ClientException(e)
        }
        LocalWatchService.onEntryCreated(path as Java8Path)
    }

    @Throws(ClientException::class)
    private fun open(path: Path, flags: Set<OpenMode>, attributes: FileAttributes): RemoteFile {
        val client = getClient(path.authority)
        return try {
            client.open(path.remotePath, flags, attributes)
        } catch (e: IOException) {
            if (e.isConnectionBroken()) {
                invalidateClient(path.authority)
            }
            throw ClientException(e)
        }
    }

    @Throws(ClientException::class)
    fun openByteChannel(
        path: Path,
        flags: Set<OpenMode>,
        attributes: FileAttributes
    ): SeekableByteChannel {
        val file = open(path, flags, attributes)
        return NotifyEntryModifiedSeekableByteChannel(
            FileByteChannel(file, flags.contains(OpenMode.APPEND)) {
                invalidateClient(path.authority)
            },
            path as Java8Path
        )
    }

    @Throws(ClientException::class)
    fun readlink(path: Path): String {
        val client = getClient(path.authority)
        return try {
            client.readlink(path.remotePath)
        } catch (e: IOException) {
            throw ClientException(e)
        }
    }

    @Throws(ClientException::class)
    fun realpath(path: Path): Path {
        val client = getClient(path.authority)
        val realPath = try {
            client.canonicalize(path.remotePath)
        } catch (e: IOException) {
            throw ClientException(e)
        }
        return path.resolve(realPath)
    }

    @Throws(ClientException::class)
    fun remove(path: Path) {
        val attributes = lstat(path)
        val isDirectory = attributes.type == FileMode.Type.DIRECTORY
        if (isDirectory) {
            rmdir(path)
        } else {
            unlink(path)
        }
    }

    // Note that unlike POSIX rename(), this won't overwrite an existing file.
    @Throws(ClientException::class)
    fun rename(path: Path, newPath: Path) {
        if (newPath.authority != path.authority) {
            throw ClientException(
                SFTPException(Response.StatusCode.FAILURE, "Paths aren't on the same authority")
            )
        }
        val client = getClient(path.authority)
        try {
            client.rename(path.remotePath, newPath.remotePath)
        } catch (e: IOException) {
            if (e.isConnectionBroken()) {
                invalidateClient(path.authority)
            }
            throw ClientException(e)
        }
        directoryFileAttributesCache -= path
        directoryFileAttributesCache -= newPath
        LocalWatchService.onEntryDeleted(path as Java8Path)
        LocalWatchService.onEntryCreated(newPath as Java8Path)
    }

    @Throws(ClientException::class)
    fun rmdir(path: Path) {
        val client = getClient(path.authority)
        try {
            client.rmdir(path.remotePath)
        } catch (e: IOException) {
            if (e.isConnectionBroken()) {
                invalidateClient(path.authority)
            }
            throw ClientException(e)
        }
        directoryFileAttributesCache -= path
        LocalWatchService.onEntryDeleted(path as Java8Path)
    }

    @Throws(ClientException::class)
    fun scandir(path: Path): List<Path> {
        val client = getClient(path.authority)
        val files = try {
            client.ls(path.remotePath)
        } catch (e: IOException) {
            throw ClientException(e)
        }
        return files.map { file ->
            // The attributes here are from lstat().
            // https://github.com/openssh/openssh-portable/blob/71241fc05db4bbb11bb29340b44b92e2575373d8/sftp-server.c#L1110
            path.resolve(file.name).also { directoryFileAttributesCache[it] = file.attributes }
        }
    }

    @Throws(ClientException::class)
    fun setstat(path: Path, attributes: FileAttributes) {
        val client = getClient(path.authority)
        try {
            client.setattr(path.remotePath, attributes)
        } catch (e: IOException) {
            throw ClientException(e)
        }
        directoryFileAttributesCache -= path
        LocalWatchService.onEntryModified(path as Java8Path)
    }

    @Throws(ClientException::class)
    fun stat(path: Path): FileAttributes {
        val client = getClient(path.authority)
        synchronized(directoryFileAttributesCache) {
            directoryFileAttributesCache[path]?.let {
                if (it.type != FileMode.Type.SYMLINK) {
                    return it.also { directoryFileAttributesCache -= path }
                }
            }
        }
        return try {
            client.stat(path.remotePath)
        } catch (e: IOException) {
            if (e.isConnectionBroken()) {
                invalidateClient(path.authority)
            }
            throw ClientException(e)
        }
    }

    @Throws(ClientException::class)
    fun symlink(link: Path, target: String) {
        val client = getClient(link.authority)
        try {
            client.symlink(link.remotePath, target)
        } catch (e: IOException) {
            throw ClientException(e)
        }
        LocalWatchService.onEntryCreated(link as Java8Path)
    }

    @Throws(ClientException::class)
    fun unlink(path: Path) {
        val client = getClient(path.authority)
        try {
            client.rm(path.remotePath)
        } catch (e: IOException) {
            if (e.isConnectionBroken()) {
                invalidateClient(path.authority)
            }
            throw ClientException(e)
        }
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
    fun statVfs(path: Path): Pair<Long, Long>? {
        val client = getClient(path.authority)
        if (!client.sftpEngine.supportsServerExtension("statvfs", "openssh.com")) {
            return null
        }
        return statVfs(client, path.remotePath.ifEmpty { "/" })
    }

    @Throws(ClientException::class)
    fun listMountPoints(path: Path): List<MountPointInfo> {
        val client = getClient(path.authority)
        if (!client.sftpEngine.supportsServerExtension("statvfs", "openssh.com")) {
            return emptyList()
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
            val space = runCatching { statVfs(client, mountPoint) }.getOrNull() ?: continue
            results += MountPointInfo(
                path = mountPoint,
                fsType = fsType,
                totalBytes = space.first,
                freeBytes = space.second
            )
        }
        return results.sortedWith(
            compareByDescending<MountPointInfo> { it.path == "/" }
                .thenByDescending { it.totalBytes }
                .thenBy { it.path }
        )
    }

    @Throws(ClientException::class)
    private fun statVfs(client: SFTPClient, remotePath: String): Pair<Long, Long>? {
        val engine = client.sftpEngine
        return try {
            val request = engine.newExtendedRequest("statvfs@openssh.com")
                .putString(remotePath.ifEmpty { "/" })
            val response = engine.request(request).retrieve(8L, TimeUnit.SECONDS)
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
            if (total <= 0L) null else total to free
        } catch (e: IOException) {
            throw ClientException(e)
        }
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
        synchronized(clients) {
            val iterator = clients.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                if (SftpHostKeyStore.hostKeyId(entry.key.host, entry.key.port) == targetId) {
                    entry.value.closeSafe()
                    iterator.remove()
                }
            }
        }
    }

    private fun invalidateClient(authority: Authority) {
        synchronized(clients) {
            clients.remove(authority)?.closeSafe()
        }
    }

    @Throws(ClientException::class)
    private fun getClient(authority: Authority): SFTPClient {
        synchronized(clients) {
            var client = clients[authority]
            if (client != null) {
                if (client.sftpEngine.subsystem.isOpen) {
                    return client
                } else {
                    client.closeSafe()
                    clients -= authority
                }
            }
            val authentication = authenticator.getAuthentication(authority)
                ?: throw ClientException("No authentication found for $authority")
            val sshClient = SSHClient().apply {
                addHostKeyVerifier(SftpHostKeyStore.default.verifier)
                connectTimeout = CONNECT_TIMEOUT_MILLIS
                timeout = IO_TIMEOUT_MILLIS
            }
            try {
                sshClient.connect(authority.host, authority.port)
            } catch (e: IOException) {
                sshClient.closeSafe()
                val hostKeyChanged = generateSequence<Throwable>(e) { it.cause }
                    .firstOrNull { it is SftpHostKeyChangedException }
                throw ClientException(hostKeyChanged ?: e)
            }
            try {
                sshClient.auth(authority.username, authentication.toAuthMethod())
            } catch (e: UserAuthException) {
                sshClient.closeSafe()
                throw ClientException(e)
            } catch (e: TransportException) {
                sshClient.closeSafe()
                throw ClientException(e)
            }
            sshClient.connection.keepAlive.keepAliveInterval = KEEP_ALIVE_INTERVAL_SECONDS
            client = sshClient.newSFTPClient()
            clients[authority] = client
            return client
        }
    }

    private const val CONNECT_TIMEOUT_MILLIS = 20_000
    private const val IO_TIMEOUT_MILLIS = 60_000
    private const val KEEP_ALIVE_INTERVAL_SECONDS = 30

    interface Path {
        val authority: Authority
        val remotePath: String
        fun resolve(other: String): Path
    }
}
