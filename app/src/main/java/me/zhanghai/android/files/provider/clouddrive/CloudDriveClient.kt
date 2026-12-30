package me.zhanghai.android.files.provider.clouddrive

import android.util.Log
import java8.nio.channels.SeekableByteChannel
import java8.nio.file.FileSystemException
import java8.nio.file.NoSuchFileException
import me.zhanghai.android.files.app.application
import me.zhanghai.android.files.provider.common.AbortableOutputStream
import me.zhanghai.android.files.provider.common.BoundedTtlCache
import me.zhanghai.android.files.provider.common.DeferredProgressOutputStream
import me.zhanghai.android.files.provider.common.RangeReadOnlyByteChannel
import me.zhanghai.android.files.provider.common.RangeStreamResponse
import me.zhanghai.android.files.provider.common.RemoteHttpClients
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.time.Instant
import java.util.UUID

internal object CloudDriveClient {
    private const val TAG = "CloudDriveClient"
    private const val NODE_CACHE_TTL_MILLIS = 20_000L
    private const val DOWNLOAD_SPEC_TTL_MILLIS = 120_000L
    private const val UPLOAD_TEMP_DIR = "clouddrive_upload"

    @Volatile
    var authenticator: CloudDriveAuthenticator? = null

    private val httpClient get() = RemoteHttpClients.shared

    private val quarkBackend by lazy {
        QuarkUcBackend(CloudDriveType.QUARK, httpClient) { auth, creds, newCookie ->
            authenticator?.updateCredentials(auth, creds.copy(token = newCookie))
        }
    }

    private val ucBackend by lazy {
        QuarkUcBackend(CloudDriveType.UC, httpClient) { auth, creds, newCookie ->
            authenticator?.updateCredentials(auth, creds.copy(token = newCookie))
        }
    }

    private val pan123Backend by lazy { Pan123Backend(httpClient) }

    private val guangYaBackend by lazy {
        GuangYaBackend(httpClient) { auth, newCreds ->
            authenticator?.updateCredentials(auth, newCreds)
        }
    }

    private val aliyunBackend by lazy {
        AliyunDriveBackend(httpClient) { auth, newCreds ->
            authenticator?.updateCredentials(auth, newCreds)
        }
    }

    private val lanzouBackend by lazy { LanzouBackend(httpClient) }

    private val tianyiBackend by lazy { TianyiBackend(httpClient) }

    private fun backendFor(driveType: CloudDriveType): CloudDriveBackend = when (driveType) {
        CloudDriveType.QUARK -> quarkBackend
        CloudDriveType.UC -> ucBackend
        CloudDriveType.PAN123 -> pan123Backend
        CloudDriveType.GUANGYA -> guangYaBackend
        CloudDriveType.ALIYUN -> aliyunBackend
        CloudDriveType.LANZOU -> lanzouBackend
        CloudDriveType.TIANYI -> tianyiBackend
    }

    private val nodeCache = BoundedTtlCache<String, CloudNode>(NODE_CACHE_TTL_MILLIS)
    private val downloadSpecCache =
        BoundedTtlCache<String, CloudDownloadSpec>(DOWNLOAD_SPEC_TTL_MILLIS, maxEntries = 512)

    private fun cacheKey(authority: CloudDriveAuthority, normalizedPath: String): String =
        "$authority|$normalizedPath"

    private fun normalizePath(path: String): String {
        val trimmed = path.trim('/')
        return if (trimmed.isEmpty()) "/" else "/$trimmed"
    }

    private fun putCache(authority: CloudDriveAuthority, path: String, node: CloudNode) {
        nodeCache.put(cacheKey(authority, normalizePath(path)), node)
    }

    private fun getCached(authority: CloudDriveAuthority, path: String): CloudNode? =
        nodeCache.get(cacheKey(authority, normalizePath(path)))

    fun invalidateCache(authority: CloudDriveAuthority) {
        val prefix = "$authority|"
        nodeCache.removeIfKey { it.startsWith(prefix) }
        downloadSpecCache.removeIfKey { it.startsWith(prefix) }
    }

    /** Removes leftover staging files from interrupted/crashed uploads on app startup. */
    fun cleanupOrphanUploadTemps() {
        runCatching {
            val dir = File(application.cacheDir, UPLOAD_TEMP_DIR)
            if (!dir.isDirectory) return
            dir.listFiles()?.forEach { file ->
                if (file.isFile && file.name.endsWith(".tmp")) {
                    file.delete()
                }
            }
        }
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

    /**
     * Safely replaces an existing target node by staging a temporary rename before executing
     * [action]. If [action] fails, the original node is restored so user data is never lost.
     */
    private fun <T> executeWithSafeReplace(
        authority: CloudDriveAuthority,
        existingNode: CloudNode?,
        action: (CloudDriveBackend, CloudCredentials) -> T
    ): T {
        val creds = requireCredentials(authority)
        val backend = backendFor(authority.driveType)
        var stagedBackupNode: CloudNode? = null
        if (existingNode != null) {
            val backupName = "vfiles_bak_${UUID.randomUUID().toString().take(8)}_${existingNode.name}"
            val renamed = runCatching {
                backend.rename(authority, creds, existingNode, backupName)
                existingNode.copy(name = backupName)
            }.getOrNull()
            stagedBackupNode = renamed
        }
        try {
            val result = action(backend, creds)
            if (stagedBackupNode != null) {
                runCatching { backend.delete(authority, creds, stagedBackupNode) }
                    .onFailure { Log.w(TAG, "Failed to remove backup node ${stagedBackupNode.name}", it) }
            } else if (existingNode != null) {
                // Backend did not allow staging rename; only delete old node after new write succeeded.
                runCatching { backend.delete(authority, creds, existingNode) }
                    .onFailure { Log.w(TAG, "Failed to remove replaced node ${existingNode.name}", it) }
            }
            return result
        } catch (e: Exception) {
            if (stagedBackupNode != null && existingNode != null) {
                runCatching { backend.rename(authority, creds, stagedBackupNode, existingNode.name) }
                    .onFailure { Log.w(TAG, "Failed to restore backup node ${existingNode.name}", it) }
            }
            throw e
        }
    }

    @Throws(IOException::class)
    fun moveSameAccount(authority: CloudDriveAuthority, sourcePath: String, targetPath: String) {
        val srcNorm = normalizePath(sourcePath)
        val targetNorm = normalizePath(targetPath)
        val srcNode = resolveNode(authority, srcNorm)
        val targetParentPath = targetNorm.substringBeforeLast('/', "").ifEmpty { "/" }
        val targetName = targetNorm.substringAfterLast('/')
        val targetParent = resolveNode(authority, targetParentPath)
        val existing = runCatching { resolveNode(authority, targetNorm) }.getOrNull()
            ?.takeIf { it.id != srcNode.id }

        executeWithSafeReplace(authority, existing) { backend, creds ->
            val sameParent = (srcNode.parentId ?: authority.driveType.rootId) == targetParent.id
            if (!sameParent) {
                backend.move(authority, creds, srcNode, targetParent.id)
            }
            if (srcNode.name != targetName) {
                backend.rename(authority, creds, srcNode, targetName)
            }
        }
        invalidateCache(authority)
    }

    @Throws(IOException::class)
    fun openInputStream(
        authority: CloudDriveAuthority,
        path: String,
        rangeHeader: String? = null
    ): InputStream = openRangeStream(authority, path, rangeHeader).stream

    @Throws(IOException::class)
    private fun openRangeStream(
        authority: CloudDriveAuthority,
        path: String,
        rangeHeader: String?
    ): RangeStreamResponse {
        val norm = normalizePath(path)
        val node = resolveNode(authority, norm)
        if (node.isDirectory) {
            throw FileSystemException(norm, null, "Is a directory")
        }
        val specKey = cacheKey(authority, norm)
        for (attempt in 0..1) {
            val spec = getOrFetchDownloadSpec(authority, specKey, node, forceRefresh = attempt > 0)
            val headerCandidates = buildList(1 + spec.fallbackHeaders.size) {
                add(spec.headers)
                addAll(spec.fallbackHeaders)
            }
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
                    val stream = object : InputStream() {
                        private val delegate = body.byteStream()
                        override fun read(): Int = delegate.read()
                        override fun read(b: ByteArray, off: Int, len: Int): Int = delegate.read(b, off, len)
                        override fun close() {
                            delegate.close()
                            resp.close()
                        }
                    }
                    return RangeStreamResponse(stream, isPartialContent = resp.code == 206)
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

    @Throws(IOException::class)
    fun openReadOnlyByteChannel(authority: CloudDriveAuthority, path: String): SeekableByteChannel {
        val node = resolveNode(authority, path)
        if (node.isDirectory) throw FileSystemException(path, null, "Is a directory")
        return RangeReadOnlyByteChannel(node.size) { range ->
            openRangeStream(authority, path, range)
        }
    }

    @Throws(IOException::class)
    fun openOutputStream(authority: CloudDriveAuthority, path: String): OutputStream {
        val norm = normalizePath(path)
        val parentPath = norm.substringBeforeLast('/', "").ifEmpty { "/" }
        val fileName = norm.substringAfterLast('/')
        if (fileName.isEmpty()) throw FileSystemException(norm, null, "Invalid file name")

        val parentNode = resolveNode(authority, parentPath)
        val existingNode = runCatching { resolveNode(authority, norm) }.getOrNull()
        val uploadDir = File(application.cacheDir, UPLOAD_TEMP_DIR).apply { mkdirs() }
        val tempFile = File(uploadDir, "${UUID.randomUUID()}.tmp")
        return CloudStagingUploadOutputStream(
            authority = authority,
            parentId = parentNode.id,
            existingNode = existingNode,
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
            downloadSpecCache.get(specKey)?.let { return it }
        }
        val creds = requireCredentials(authority)
        val spec = backendFor(authority.driveType).getDownloadSpec(authority, creds, node)
        downloadSpecCache.put(specKey, spec)
        return spec
    }

    private class CloudStagingUploadOutputStream(
        private val authority: CloudDriveAuthority,
        private val parentId: String,
        private val existingNode: CloudNode?,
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
                executeWithSafeReplace(authority, existingNode) { backend, creds ->
                    backend.uploadFile(
                        authority = authority,
                        credentials = creds,
                        parentId = parentId,
                        fileName = fileName,
                        localFile = tempFile,
                        mimeType = mimeType,
                        onProgress = uploadProgress
                    )
                }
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
}
