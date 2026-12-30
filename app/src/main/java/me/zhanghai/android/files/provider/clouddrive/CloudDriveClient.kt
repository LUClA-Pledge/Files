/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.provider.clouddrive

import java8.nio.channels.SeekableByteChannel
import java8.nio.file.FileSystemException
import java8.nio.file.NoSuchFileException
import me.zhanghai.android.files.app.application
import me.zhanghai.android.files.provider.common.AbortableOutputStream
import me.zhanghai.android.files.provider.common.DeferredProgressOutputStream
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

internal object CloudDriveClient {
    private const val NODE_CACHE_TTL_MILLIS = 20_000L
    private const val DOWNLOAD_SPEC_TTL_MILLIS = 120_000L

    @Volatile
    var authenticator: CloudDriveAuthenticator? = null

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(120, TimeUnit.SECONDS)
        .build()

    private val quarkBackend = QuarkUcBackend(CloudDriveType.QUARK, httpClient) { auth, creds, newCookie ->
        authenticator?.updateCredentials(auth, creds.copy(token = newCookie))
    }

    private val ucBackend = QuarkUcBackend(CloudDriveType.UC, httpClient) { auth, creds, newCookie ->
        authenticator?.updateCredentials(auth, creds.copy(token = newCookie))
    }

    private val pan123Backend = Pan123Backend(httpClient)

    private val guangYaBackend = GuangYaBackend(httpClient) { auth, newCreds ->
        authenticator?.updateCredentials(auth, newCreds)
    }

    private val aliyunBackend = AliyunDriveBackend(httpClient) { auth, newCreds ->
        authenticator?.updateCredentials(auth, newCreds)
    }

    private val lanzouBackend = LanzouBackend(httpClient)

    private val tianyiBackend = TianyiBackend(httpClient)

    private fun backendFor(driveType: CloudDriveType): CloudDriveBackend = when (driveType) {
        CloudDriveType.QUARK -> quarkBackend
        CloudDriveType.UC -> ucBackend
        CloudDriveType.PAN123 -> pan123Backend
        CloudDriveType.GUANGYA -> guangYaBackend
        CloudDriveType.ALIYUN -> aliyunBackend
        CloudDriveType.LANZOU -> lanzouBackend
        CloudDriveType.TIANYI -> tianyiBackend
    }

    private data class CachedNode(val node: CloudNode, val cachedAt: Long)
    private data class CachedDownloadSpec(val spec: CloudDownloadSpec, val cachedAt: Long)

    private val nodeCache = ConcurrentHashMap<String, CachedNode>()
    private val downloadSpecCache = ConcurrentHashMap<String, CachedDownloadSpec>()

    private fun cacheKey(authority: CloudDriveAuthority, normalizedPath: String): String =
        "${authority}|$normalizedPath"

    private fun normalizePath(path: String): String {
        val trimmed = path.trim('/')
        return if (trimmed.isEmpty()) "/" else "/$trimmed"
    }

    private fun putCache(authority: CloudDriveAuthority, path: String, node: CloudNode) {
        nodeCache[cacheKey(authority, normalizePath(path))] =
            CachedNode(node, System.currentTimeMillis())
    }

    private fun getCached(authority: CloudDriveAuthority, path: String): CloudNode? {
        val key = cacheKey(authority, normalizePath(path))
        val entry = nodeCache[key] ?: return null
        if (System.currentTimeMillis() - entry.cachedAt > NODE_CACHE_TTL_MILLIS) {
            nodeCache.remove(key)
            return null
        }
        return entry.node
    }

    fun invalidateCache(authority: CloudDriveAuthority) {
        val prefix = "$authority|"
        nodeCache.keys.removeIf { it.startsWith(prefix) }
        downloadSpecCache.keys.removeIf { it.startsWith(prefix) }
    }

    private fun requireCredentials(authority: CloudDriveAuthority): CloudCredentials =
        authenticator?.getCredentials(authority)
            ?: throw IOException("Cloud drive not authorized for $authority")

    @Throws(IOException::class)
    fun verifyAccount(
        driveType: CloudDriveType,
        credentials: CloudCredentials
    ): Pair<CloudAccountInfo, CloudCredentials> =
        backendFor(driveType).verifyAccount(credentials)

    @Throws(IOException::class)
    fun loginPan123(account: String, password: String): CloudCredentials {
        val uuid = Pan123Backend.newLoginUuid()
        val token = pan123Backend.passwordLogin(account, password, uuid)
        return CloudCredentials(token = token, deviceId = uuid)
    }

    @Throws(IOException::class)
    fun loginGuangYa(username: String, password: String): CloudCredentials =
        guangYaBackend.signIn(username, password)

    @Throws(IOException::class)
    fun fetchStorageQuota(authority: CloudDriveAuthority): CloudQuotaInfo? {
        val creds = requireCredentials(authority)
        return backendFor(authority.driveType).fetchQuota(authority, creds)
    }

    @Throws(IOException::class)
    fun resolveNode(authority: CloudDriveAuthority, path: String): CloudNode {
        val norm = normalizePath(path)
        if (norm == "/") {
            return CloudNode(
                id = authority.driveType.rootId,
                name = "",
                isDirectory = true,
                size = 0L,
                lastModified = Instant.EPOCH,
                parentId = null
            )
        }
        getCached(authority, norm)?.let { return it }

        val backend = backendFor(authority.driveType)
        val creds = requireCredentials(authority)
        val segments = norm.trim('/').split('/')
        var parentId = authority.driveType.rootId
        var builtPath = ""
        var current: CloudNode? = null

        for (segment in segments) {
            builtPath = "$builtPath/$segment"
            val cached = getCached(authority, builtPath)
            if (cached != null) {
                current = cached
                parentId = cached.id
                continue
            }
            val children = backend.listDirectory(authority, creds, parentId)
            val parentPath = builtPath.substringBeforeLast('/', "").ifEmpty { "/" }
            for (child in children) {
                val childPath = if (parentPath == "/") "/${child.name}" else "$parentPath/${child.name}"
                putCache(authority, childPath, child)
            }
            val found = children.firstOrNull { it.name == segment }
                ?: throw NoSuchFileException(norm)
            current = found
            parentId = found.id
        }
        return current ?: throw NoSuchFileException(norm)
    }

    @Throws(IOException::class)
    fun listDirectory(authority: CloudDriveAuthority, dirPath: String): List<CloudNode> {
        val normDir = normalizePath(dirPath)
        val dirNode = resolveNode(authority, normDir)
        if (!dirNode.isDirectory) {
            throw FileSystemException(normDir, null, "Not a directory")
        }
        val creds = requireCredentials(authority)
        val items = backendFor(authority.driveType).listDirectory(authority, creds, dirNode.id)
        for (item in items) {
            val childPath = if (normDir == "/") "/${item.name}" else "$normDir/${item.name}"
            putCache(authority, childPath, item)
        }
        return items
    }

    @Throws(IOException::class)
    fun createDirectory(authority: CloudDriveAuthority, path: String) {
        val norm = normalizePath(path)
        val parentPath = norm.substringBeforeLast('/', "").ifEmpty { "/" }
        val folderName = norm.substringAfterLast('/')
        if (folderName.isEmpty()) throw FileSystemException(norm, null, "Invalid directory name")
        val parentNode = resolveNode(authority, parentPath)
        val creds = requireCredentials(authority)
        backendFor(authority.driveType).createDirectory(authority, creds, parentNode.id, folderName)
        invalidateCache(authority)
    }

    @Throws(IOException::class)
    fun delete(authority: CloudDriveAuthority, path: String) {
        val norm = normalizePath(path)
        if (norm == "/") throw IOException("Cannot delete cloud drive root")
        val node = resolveNode(authority, norm)
        val creds = requireCredentials(authority)
        backendFor(authority.driveType).delete(authority, creds, node)
        invalidateCache(authority)
    }

    @Throws(IOException::class)
    fun moveSameAccount(authority: CloudDriveAuthority, sourcePath: String, targetPath: String) {
        val srcNorm = normalizePath(sourcePath)
        val targetNorm = normalizePath(targetPath)
        val srcNode = resolveNode(authority, srcNorm)
        val targetParentPath = targetNorm.substringBeforeLast('/', "").ifEmpty { "/" }
        val targetName = targetNorm.substringAfterLast('/')
        val targetParent = resolveNode(authority, targetParentPath)

        // Delete existing target if replacing
        runCatching { resolveNode(authority, targetNorm) }.getOrNull()?.let { existing ->
            if (existing.id != srcNode.id) {
                delete(authority, targetNorm)
            }
        }

        val creds = requireCredentials(authority)
        val backend = backendFor(authority.driveType)
        val sameParent = (srcNode.parentId ?: authority.driveType.rootId) == targetParent.id
        if (!sameParent) {
            backend.move(authority, creds, srcNode, targetParent.id)
        }
        if (srcNode.name != targetName) {
            backend.rename(authority, creds, srcNode, targetName)
        }
        invalidateCache(authority)
    }

    @Throws(IOException::class)
    fun openInputStream(
        authority: CloudDriveAuthority,
        path: String,
        rangeHeader: String? = null
    ): InputStream {
        val norm = normalizePath(path)
        val node = resolveNode(authority, norm)
        if (node.isDirectory) {
            throw FileSystemException(norm, null, "Is a directory")
        }
        val specKey = cacheKey(authority, norm)
        for (attempt in 0..1) {
            val spec = getOrFetchDownloadSpec(authority, specKey, node, forceRefresh = attempt > 0)
            val headerCandidates = buildDownloadHeaderCandidates(spec.headers)
            var lastCode = 0
            var lastErrBody = ""
            for (headers in headerCandidates) {
                val req = Request.Builder()
                    .url(spec.url)
                    .apply {
                        for ((k, v) in headers) {
                            header(k, v)
                        }
                        if (rangeHeader != null) {
                            header("Range", rangeHeader)
                        }
                    }
                    .get()
                    .build()
                val resp = httpClient.newCall(req).execute()
                if (resp.isSuccessful) {
                    val body = resp.body
                    return object : InputStream() {
                        private val delegate = body.byteStream()
                        override fun read(): Int = delegate.read()
                        override fun read(b: ByteArray, off: Int, len: Int): Int = delegate.read(b, off, len)
                        override fun close() {
                            delegate.close()
                            resp.close()
                        }
                    }
                }
                lastCode = resp.code
                lastErrBody = resp.body.string()
                resp.close()
                if (!(lastCode == 403 && lastErrBody.contains("SignatureDoesNotMatch"))) {
                    break
                }
            }
            if ((lastCode == 401 || lastCode == 403 || lastCode == 412) && attempt == 0) {
                downloadSpecCache.remove(specKey)
                continue
            }
            throw FileSystemException(norm, null, "Download failed HTTP $lastCode: ${lastErrBody.take(200)}")
        }
        throw IOException("Failed to open stream for $norm")
    }

    private fun buildDownloadHeaderCandidates(baseHeaders: Map<String, String>): List<Map<String, String>> {
        val candidates = ArrayList<Map<String, String>>(4)
        candidates += baseHeaders
        val currentReferer = baseHeaders.entries.firstOrNull { it.key.equals("Referer", ignoreCase = true) }?.value
        if (currentReferer != null) {
            val fallbacks = listOf(
                "https://www.aliyundrive.com/",
                "https://www.alipan.com/",
                "https://alipan.com/"
            )
            for (ref in fallbacks) {
                if (!ref.equals(currentReferer, ignoreCase = true)) {
                    candidates += LinkedHashMap(baseHeaders).apply {
                        keys.removeAll { it.equals("Referer", ignoreCase = true) }
                        put("Referer", ref)
                    }
                }
            }
            candidates += LinkedHashMap(baseHeaders).apply {
                keys.removeAll { it.equals("Referer", ignoreCase = true) }
            }
        }
        return candidates
    }

    @Throws(IOException::class)
    fun openReadOnlyByteChannel(authority: CloudDriveAuthority, path: String): SeekableByteChannel {
        val node = resolveNode(authority, path)
        if (node.isDirectory) throw FileSystemException(path, null, "Is a directory")
        return CloudReadOnlyByteChannel(authority, path, node.size)
    }

    @Throws(IOException::class)
    fun openOutputStream(authority: CloudDriveAuthority, path: String): OutputStream {
        val norm = normalizePath(path)
        val parentPath = norm.substringBeforeLast('/', "").ifEmpty { "/" }
        val fileName = norm.substringAfterLast('/')
        if (fileName.isEmpty()) throw FileSystemException(norm, null, "Invalid file name")

        val parentNode = resolveNode(authority, parentPath)
        val existingNode = runCatching { resolveNode(authority, norm) }.getOrNull()
        val uploadDir = File(application.cacheDir, "clouddrive_upload").apply { mkdirs() }
        val tempFile = File(uploadDir, "${UUID.randomUUID()}.tmp")
        return CloudStagingUploadOutputStream(
            authority = authority,
            parentId = parentNode.id,
            existingTargetPath = existingNode?.let { norm },
            fileName = fileName,
            tempFile = tempFile
        )
    }

    private fun getOrFetchDownloadSpec(
        authority: CloudDriveAuthority,
        specKey: String,
        node: CloudNode,
        forceRefresh: Boolean
    ): CloudDownloadSpec {
        if (!forceRefresh) {
            val cached = downloadSpecCache[specKey]
            if (cached != null && System.currentTimeMillis() - cached.cachedAt < DOWNLOAD_SPEC_TTL_MILLIS) {
                return cached.spec
            }
        }
        val creds = requireCredentials(authority)
        val spec = backendFor(authority.driveType).getDownloadSpec(authority, creds, node)
        downloadSpecCache[specKey] = CachedDownloadSpec(spec, System.currentTimeMillis())
        return spec
    }

    private class CloudStagingUploadOutputStream(
        private val authority: CloudDriveAuthority,
        private val parentId: String,
        private val existingTargetPath: String?,
        private val fileName: String,
        private val tempFile: File
    ) : OutputStream(), AbortableOutputStream, DeferredProgressOutputStream {
        private val fileOut = FileOutputStream(tempFile)
        private var closed = false
        @Volatile
        private var aborted = false
        private var progressIntervalMillis = 200L
        private var progressListener: ((Long) -> Unit)? = null

        override fun abort() {
            aborted = true
        }

        override fun setUploadProgressListener(intervalMillis: Long, listener: ((Long) -> Unit)?) {
            progressIntervalMillis = intervalMillis
            progressListener = listener
        }

        override fun write(b: Int) {
            fileOut.write(b)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            fileOut.write(b, off, len)
        }

        override fun flush() {
            fileOut.flush()
        }

        override fun close() {
            if (closed) return
            closed = true
            try {
                fileOut.close()
                if (aborted) return
                existingTargetPath?.let { targetPath ->
                    runCatching { delete(authority, targetPath) }
                }
                val creds = requireCredentials(authority)
                val mimeType = CloudDriveUploadHelpers.guessMimeType(fileName)
                val listener = progressListener
                var totalReported = 0L
                var pending = 0L
                var lastEmitMs = System.currentTimeMillis()
                val uploadProgress: ((Long) -> Unit)? = listener?.let { cb ->
                    { delta ->
                        if (delta > 0L) {
                            totalReported += delta
                            pending += delta
                            val now = System.currentTimeMillis()
                            if (now - lastEmitMs >= progressIntervalMillis) {
                                cb(pending)
                                pending = 0L
                                lastEmitMs = now
                            }
                        }
                    }
                }
                backendFor(authority.driveType).uploadFile(
                    authority = authority,
                    credentials = creds,
                    parentId = parentId,
                    fileName = fileName,
                    localFile = tempFile,
                    mimeType = mimeType,
                    onProgress = uploadProgress
                )
                if (listener != null) {
                    if (pending > 0L) {
                        listener(pending)
                    }
                    val remaining = tempFile.length() - totalReported
                    if (remaining > 0L) {
                        listener(remaining)
                    }
                }
                invalidateCache(authority)
            } finally {
                tempFile.delete()
            }
        }
    }

    private class CloudReadOnlyByteChannel(
        private val authority: CloudDriveAuthority,
        private val path: String,
        private val totalSize: Long
    ) : SeekableByteChannel {
        private var pos = 0L
        private var open = true
        private var cacheStart = -1L
        private var cacheBytes = ByteArray(0)

        override fun isOpen(): Boolean = open

        override fun close() {
            open = false
            cacheBytes = ByteArray(0)
        }

        override fun read(dst: ByteBuffer): Int {
            if (!open) throw IOException("Channel closed")
            if (pos >= totalSize) return -1
            val want = minOf(dst.remaining().toLong(), totalSize - pos).toInt()
            if (want <= 0) return 0

            val cacheEnd = cacheStart + cacheBytes.size
            if (cacheStart < 0L || pos < cacheStart || pos >= cacheEnd) {
                val fetchSize = minOf(maxOf(want.toLong(), READ_AHEAD_SIZE), totalSize - pos)
                val end = pos + fetchSize - 1L
                val fetched = openInputStream(authority, path, "bytes=$pos-$end").use { it.readBytes() }
                if (fetched.isEmpty()) return -1
                cacheStart = pos
                cacheBytes = fetched
            }

            val offsetInCache = (pos - cacheStart).toInt()
            val available = cacheBytes.size - offsetInCache
            val toCopy = minOf(want, available)
            if (toCopy <= 0) return -1
            dst.put(cacheBytes, offsetInCache, toCopy)
            pos += toCopy
            return toCopy
        }

        override fun write(src: ByteBuffer): Int = throw UnsupportedOperationException()
        override fun position(): Long = pos
        override fun position(newPosition: Long): SeekableByteChannel {
            require(newPosition >= 0L)
            pos = newPosition
            return this
        }

        override fun size(): Long = totalSize
        override fun truncate(size: Long): SeekableByteChannel = throw UnsupportedOperationException()

        private companion object {
            const val READ_AHEAD_SIZE = 512L * 1024L
        }
    }
}
