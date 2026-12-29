/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.provider.gdrive

import java8.nio.channels.SeekableByteChannel
import java8.nio.file.FileSystemException
import java8.nio.file.NoSuchFileException
import me.zhanghai.android.files.app.application
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Lightweight Google Drive REST API v3 client using OkHttp + org.json.
 * Supports path-to-ID caching, streaming download/range seek, resumable chunked uploads,
 * and zero-traffic server-side move and copy.
 */
internal object GoogleDriveClient {
    private const val API_BASE = "https://www.googleapis.com/drive/v3"
    private const val UPLOAD_BASE = "https://www.googleapis.com/upload/drive/v3"
    // Must be a multiple of 256 KiB per Google Drive Resumable Upload spec.
    private const val UPLOAD_CHUNK_SIZE = 4 * 1024 * 1024
    private const val CACHE_TTL_MILLIS = 20_000L

    @Volatile
    var authenticator: GoogleDriveAuthenticator? = null

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(120, TimeUnit.SECONDS)
        .build()

    private data class CachedNode(val node: DriveNode, val cachedAt: Long)

    private val nodeCache = ConcurrentHashMap<String, CachedNode>()

    private fun cacheKey(authority: GoogleDriveAuthority, normalizedPath: String): String =
        "${authority.accountEmail}|$normalizedPath"

    private fun normalizePath(path: String): String {
        val trimmed = path.trim('/')
        return if (trimmed.isEmpty()) "/" else "/$trimmed"
    }

    private fun putCache(authority: GoogleDriveAuthority, path: String, node: DriveNode) {
        nodeCache[cacheKey(authority, normalizePath(path))] =
            CachedNode(node, System.currentTimeMillis())
    }

    private fun getCached(authority: GoogleDriveAuthority, path: String): DriveNode? {
        val key = cacheKey(authority, normalizePath(path))
        val entry = nodeCache[key] ?: return null
        if (System.currentTimeMillis() - entry.cachedAt > CACHE_TTL_MILLIS) {
            nodeCache.remove(key)
            return null
        }
        return entry.node
    }

    fun invalidateCache(authority: GoogleDriveAuthority) {
        val prefix = "${authority.accountEmail}|"
        nodeCache.keys.removeIf { it.startsWith(prefix) }
    }

    data class AccountInfo(val displayName: String, val emailAddress: String)

    data class StorageQuotaInfo(
        val limitBytes: Long?,
        val usageBytes: Long?
    )

    @Throws(IOException::class)
    fun fetchStorageQuota(authority: GoogleDriveAuthority): StorageQuotaInfo? {
        val url = "$API_BASE/about?fields=${enc("storageQuota(limit,usage)")}"
        val json = executeText(authority, "GET", url)
        val quota = JSONObject(json).optJSONObject("storageQuota") ?: return null
        val limit = quota.optString("limit", "").toLongOrNull()?.takeIf { it > 0L }
        val usage = quota.optString("usage", "").toLongOrNull()?.takeIf { it >= 0L }
        if (limit == null && usage == null) return null
        return StorageQuotaInfo(limitBytes = limit, usageBytes = usage)
    }

    @Throws(IOException::class)
    fun fetchAccountInfo(accessToken: String): AccountInfo {
        val url = "$API_BASE/about?fields=${enc("user(displayName,emailAddress)")}"
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $accessToken")
            .get()
            .build()
        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IOException(parseError(resp.code, resp.body?.string()))
            }
            val user = JSONObject(resp.body?.string().orEmpty()).optJSONObject("user") ?: JSONObject()
            return AccountInfo(
                displayName = user.optString("displayName", ""),
                emailAddress = user.optString("emailAddress", "")
            )
        }
    }

    @Throws(IOException::class)
    fun resolveNode(authority: GoogleDriveAuthority, path: String): DriveNode {
        val norm = normalizePath(path)
        if (norm == "/") {
            return DriveNode(
                id = DriveNode.ROOT_ID,
                name = "",
                mimeType = DriveNode.FOLDER_MIME_TYPE,
                size = 0L,
                lastModified = Instant.EPOCH,
                parentId = null
            )
        }
        getCached(authority, norm)?.let { return it }

        val segments = norm.trim('/').split('/')
        var parentId = DriveNode.ROOT_ID
        var builtPath = ""
        var current: DriveNode? = null

        for (segment in segments) {
            builtPath = "$builtPath/$segment"
            val cached = getCached(authority, builtPath)
            if (cached != null) {
                current = cached
                parentId = cached.id
                continue
            }
            val found = findChildByName(authority, parentId, segment)
                ?: throw NoSuchFileException(norm)
            putCache(authority, builtPath, found)
            current = found
            parentId = found.id
        }
        return current ?: throw NoSuchFileException(norm)
    }

    @Throws(IOException::class)
    fun listDirectory(authority: GoogleDriveAuthority, dirPath: String): List<DriveNode> {
        val normDir = normalizePath(dirPath)
        val dirNode = resolveNode(authority, normDir)
        if (!dirNode.isDirectory) {
            throw FileSystemException(normDir, null, "Not a directory")
        }
        val query = "'${escapeQuery(dirNode.id)}' in parents and trashed = false"
        val items = mutableListOf<DriveNode>()
        var pageToken: String? = null

        do {
            val params = buildList {
                add("q=${enc(query)}")
                add("pageSize=200")
                add("supportsAllDrives=true")
                add("includeItemsFromAllDrives=true")
                add("fields=${enc("nextPageToken,files(id,name,mimeType,size,modifiedTime,parents,md5Checksum)")}")
                if (!pageToken.isNullOrBlank()) add("pageToken=${enc(pageToken)}")
            }.joinToString("&")
            val json = executeText(authority, "GET", "$API_BASE/files?$params")
            val obj = JSONObject(json)
            val arr = obj.optJSONArray("files") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i)?.let { parseNode(it, dirNode.id) } ?: continue
                items += item
                val childPath = if (normDir == "/") "/${item.name}" else "$normDir/${item.name}"
                putCache(authority, childPath, item)
            }
            pageToken = obj.optString("nextPageToken", "").takeIf { it.isNotBlank() }
        } while (pageToken != null)

        return items
    }

    @Throws(IOException::class)
    fun openInputStream(
        authority: GoogleDriveAuthority,
        path: String,
        rangeHeader: String? = null
    ): InputStream {
        val node = resolveNode(authority, path)
        if (node.isDirectory) {
            throw FileSystemException(path, null, "Is a directory")
        }
        val exportMime = googleWorkspaceExportMime(node.mimeType)
        val url = if (exportMime != null) {
            "$API_BASE/files/${enc(node.id)}/export?mimeType=${enc(exportMime)}"
        } else {
            "$API_BASE/files/${enc(node.id)}?alt=media&supportsAllDrives=true"
        }
        val response = executeAuthorized(authority) { token ->
            Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $token")
                .apply {
                    if (rangeHeader != null && exportMime == null) {
                        header("Range", rangeHeader)
                    }
                }
                .get()
                .build()
        }
        if (!response.isSuccessful) {
            val err = response.body?.string()
            response.close()
            throw toIoException(path, response.code, err)
        }
        val body = response.body ?: run {
            response.close()
            throw IOException("Empty response body for $path")
        }
        return object : InputStream() {
            private val delegate = body.byteStream()
            override fun read(): Int = delegate.read()
            override fun read(b: ByteArray, off: Int, len: Int): Int = delegate.read(b, off, len)
            override fun close() {
                delegate.close()
                response.close()
            }
        }
    }

    @Throws(IOException::class)
    fun openReadOnlyByteChannel(authority: GoogleDriveAuthority, path: String): SeekableByteChannel {
        val node = resolveNode(authority, path)
        if (node.isDirectory) throw FileSystemException(path, null, "Is a directory")
        return DriveReadOnlyByteChannel(authority, path, node.size)
    }

    @Throws(IOException::class)
    fun openOutputStream(authority: GoogleDriveAuthority, path: String): OutputStream {
        val norm = normalizePath(path)
        val parentPath = norm.substringBeforeLast('/', "").ifEmpty { "/" }
        val fileName = norm.substringAfterLast('/')
        if (fileName.isEmpty()) throw FileSystemException(norm, null, "Invalid file name")

        val parentNode = resolveNode(authority, parentPath)
        val existingNode = runCatching { resolveNode(authority, norm) }.getOrNull()
        val sessionUri = startResumableUploadSession(authority, existingNode?.id, parentNode.id, fileName)
        return DriveResumableOutputStream(authority, sessionUri)
    }

    @Throws(IOException::class)
    fun createDirectory(authority: GoogleDriveAuthority, path: String) {
        val norm = normalizePath(path)
        val parentPath = norm.substringBeforeLast('/', "").ifEmpty { "/" }
        val folderName = norm.substringAfterLast('/')
        val parentNode = resolveNode(authority, parentPath)
        val metadata = JSONObject().apply {
            put("name", folderName)
            put("mimeType", DriveNode.FOLDER_MIME_TYPE)
            put("parents", JSONArray().put(parentNode.id))
        }.toString()
        executeText(
            authority,
            "POST",
            "$API_BASE/files?supportsAllDrives=true&fields=${enc("id,name,mimeType,modifiedTime,parents")}",
            jsonBody = metadata
        )
        invalidateCache(authority)
    }

    @Throws(IOException::class)
    fun delete(authority: GoogleDriveAuthority, path: String) {
        val node = resolveNode(authority, path)
        if (node.id == DriveNode.ROOT_ID) throw IOException("Cannot delete Google Drive root")
        val response = executeAuthorized(authority) { token ->
            Request.Builder()
                .url("$API_BASE/files/${enc(node.id)}?supportsAllDrives=true")
                .header("Authorization", "Bearer $token")
                .delete()
                .build()
        }
        response.use { resp ->
            if (resp.isSuccessful || resp.code == 404) {
                invalidateCache(authority)
                return
            }
            if (resp.code == 403) {
                // Fallback to moving into Drive Trash when permanent delete is disallowed.
                val body = JSONObject().put("trashed", true).toString()
                executeText(
                    authority,
                    "PATCH",
                    "$API_BASE/files/${enc(node.id)}?supportsAllDrives=true",
                    jsonBody = body
                )
                invalidateCache(authority)
                return
            }
            throw toIoException(path, resp.code, resp.body?.string())
        }
    }

    @Throws(IOException::class)
    fun moveSameAccount(authority: GoogleDriveAuthority, sourcePath: String, targetPath: String) {
        val srcNode = resolveNode(authority, sourcePath)
        val targetNorm = normalizePath(targetPath)
        val targetParentPath = targetNorm.substringBeforeLast('/', "").ifEmpty { "/" }
        val targetName = targetNorm.substringAfterLast('/')
        val targetParent = resolveNode(authority, targetParentPath)

        // Delete existing target if replacing
        runCatching { resolveNode(authority, targetNorm) }.getOrNull()?.let { existing ->
            if (existing.id != srcNode.id) delete(authority, targetNorm)
        }

        val params = buildList {
            add("supportsAllDrives=true")
            if (srcNode.parentId != targetParent.id) {
                add("addParents=${enc(targetParent.id)}")
                if (!srcNode.parentId.isNullOrEmpty()) {
                    add("removeParents=${enc(srcNode.parentId)}")
                }
            }
        }.joinToString("&")
        val body = JSONObject().put("name", targetName).toString()
        executeText(authority, "PATCH", "$API_BASE/files/${enc(srcNode.id)}?$params", jsonBody = body)
        invalidateCache(authority)
    }

    @Throws(IOException::class)
    fun copySameAccount(authority: GoogleDriveAuthority, sourcePath: String, targetPath: String) {
        val srcNode = resolveNode(authority, sourcePath)
        val targetNorm = normalizePath(targetPath)
        val targetParentPath = targetNorm.substringBeforeLast('/', "").ifEmpty { "/" }
        val targetName = targetNorm.substringAfterLast('/')
        val targetParent = resolveNode(authority, targetParentPath)

        if (!srcNode.isDirectory) {
            val body = JSONObject().apply {
                put("name", targetName)
                put("parents", JSONArray().put(targetParent.id))
            }.toString()
            executeText(
                authority,
                "POST",
                "$API_BASE/files/${enc(srcNode.id)}/copy?supportsAllDrives=true",
                jsonBody = body
            )
        } else {
            createDirectory(authority, targetNorm)
            val children = listDirectory(authority, sourcePath)
            val srcNorm = normalizePath(sourcePath)
            for (child in children) {
                val childSrc = if (srcNorm == "/") "/${child.name}" else "$srcNorm/${child.name}"
                val childDst = "$targetNorm/${child.name}"
                copySameAccount(authority, childSrc, childDst)
            }
        }
        invalidateCache(authority)
    }

    private fun startResumableUploadSession(
        authority: GoogleDriveAuthority,
        existingFileId: String?,
        parentId: String,
        fileName: String
    ): String {
        val (method, url, metadata) = if (existingFileId != null) {
            Triple(
                "PATCH",
                "$UPLOAD_BASE/files/${enc(existingFileId)}?uploadType=resumable&supportsAllDrives=true",
                JSONObject().put("name", fileName).toString()
            )
        } else {
            Triple(
                "POST",
                "$UPLOAD_BASE/files?uploadType=resumable&supportsAllDrives=true",
                JSONObject().apply {
                    put("name", fileName)
                    put("parents", JSONArray().put(parentId))
                }.toString()
            )
        }
        val response = executeAuthorized(authority) { token ->
            val body = metadata.toRequestBody("application/json; charset=UTF-8".toMediaType())
            Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $token")
                .header("X-Upload-Content-Type", "application/octet-stream")
                .method(method, body)
                .build()
        }
        response.use { resp ->
            if (!resp.isSuccessful) {
                throw toIoException(fileName, resp.code, resp.body?.string())
            }
            return resp.header("Location")
                ?: throw IOException("Google Drive resumable upload missing Location header")
        }
    }

    private fun findChildByName(
        authority: GoogleDriveAuthority,
        parentId: String,
        name: String
    ): DriveNode? {
        val query = "'${escapeQuery(parentId)}' in parents and trashed = false " +
            "and name = '${escapeQuery(name)}'"
        val params = listOf(
            "q=${enc(query)}",
            "pageSize=1",
            "supportsAllDrives=true",
            "includeItemsFromAllDrives=true",
            "fields=${enc("files(id,name,mimeType,size,modifiedTime,parents,md5Checksum)")}"
        ).joinToString("&")
        val json = executeText(authority, "GET", "$API_BASE/files?$params")
        val files = JSONObject(json).optJSONArray("files") ?: return null
        if (files.length() == 0) return null
        return files.optJSONObject(0)?.let { parseNode(it, parentId) }
    }

    private fun parseNode(obj: JSONObject, fallbackParentId: String?): DriveNode {
        val parents = obj.optJSONArray("parents")
        val parentId = if (parents != null && parents.length() > 0) {
            parents.optString(0, fallbackParentId.orEmpty()).ifEmpty { fallbackParentId }
        } else {
            fallbackParentId
        }
        val modified = obj.optString("modifiedTime", "").let {
            runCatching { Instant.parse(it) }.getOrDefault(Instant.EPOCH)
        }
        return DriveNode(
            id = obj.optString("id", ""),
            name = obj.optString("name", ""),
            mimeType = obj.optString("mimeType", "application/octet-stream"),
            size = obj.optString("size", "0").toLongOrNull() ?: 0L,
            lastModified = modified,
            parentId = parentId,
            md5Checksum = obj.optString("md5Checksum", "").takeIf { it.isNotBlank() }?.lowercase()
        )
    }

    private fun googleWorkspaceExportMime(mimeType: String): String? = when (mimeType) {
        "application/vnd.google-apps.document" ->
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
        "application/vnd.google-apps.spreadsheet" ->
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
        "application/vnd.google-apps.presentation" -> "application/pdf"
        "application/vnd.google-apps.drawing" -> "image/png"
        else -> null
    }

    private fun executeText(
        authority: GoogleDriveAuthority,
        method: String,
        url: String,
        jsonBody: String? = null
    ): String {
        val response = executeAuthorized(authority) { token ->
            val builder = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer $token")
            val body = jsonBody?.toRequestBody("application/json; charset=UTF-8".toMediaType())
            when (method) {
                "GET" -> builder.get()
                "DELETE" -> builder.delete()
                else -> builder.method(method, body ?: ByteArray(0).toRequestBody(null))
            }.build()
        }
        response.use { resp ->
            if (!resp.isSuccessful) {
                throw toIoException(url, resp.code, resp.body?.string())
            }
            return resp.body?.string().orEmpty()
        }
    }

    private fun executeAuthorized(
        authority: GoogleDriveAuthority,
        buildRequest: (token: String) -> Request
    ): Response {
        var token = authenticator?.getAccessToken(authority)
            ?: GoogleDriveAuth.refreshAccessTokenBlocking(application)?.also {
                authenticator?.updateAccessToken(authority, it)
            }
            ?: throw IOException("Google Drive not authorized for ${authority.accountEmail}")

        val firstResp = httpClient.newCall(buildRequest(token)).execute()
        if (firstResp.code != 401) return firstResp

        firstResp.close()
        val refreshed = GoogleDriveAuth.refreshAccessTokenBlocking(application)
            ?: throw IOException("Google Drive authorization expired; please re-authorize in storage settings")
        authenticator?.updateAccessToken(authority, refreshed)
        token = refreshed
        return httpClient.newCall(buildRequest(token)).execute()
    }

    private fun parseError(code: Int, body: String?): String {
        val msg = runCatching {
            JSONObject(body.orEmpty()).optJSONObject("error")?.optString("message", "").orEmpty()
        }.getOrDefault("")
        return if (msg.isNotBlank()) "Google Drive ($code): $msg" else "Google Drive HTTP $code"
    }

    private fun toIoException(path: String, code: Int, body: String?): IOException =
        when (code) {
            404 -> NoSuchFileException(path)
            else -> FileSystemException(path, null, parseError(code, body))
        }

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")

    private fun escapeQuery(value: String): String =
        value.replace("\\", "\\\\").replace("'", "\\'")

    /**
     * Streams arbitrary-size uploads to Google Drive in 4 MiB resumable chunks without buffering
     * the whole file in memory.
     */
    private class DriveResumableOutputStream(
        private val authority: GoogleDriveAuthority,
        private val sessionUri: String
    ) : OutputStream() {
        private val buffer = ByteArrayOutputStream(64 * 1024)
        private var uploadedBytes = 0L
        private var closed = false

        override fun write(b: Int) {
            buffer.write(b)
            if (buffer.size() >= UPLOAD_CHUNK_SIZE) {
                flushIntermediateChunk()
            }
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            var offset = off
            var remaining = len
            while (remaining > 0) {
                val space = UPLOAD_CHUNK_SIZE - buffer.size()
                val toCopy = minOf(space, remaining)
                buffer.write(b, offset, toCopy)
                offset += toCopy
                remaining -= toCopy
                if (buffer.size() >= UPLOAD_CHUNK_SIZE) {
                    flushIntermediateChunk()
                }
            }
        }

        private fun flushIntermediateChunk() {
            val chunk = buffer.toByteArray()
            buffer.reset()
            val start = uploadedBytes
            val end = start + chunk.size - 1
            val req = Request.Builder()
                .url(sessionUri)
                .header("Content-Range", "bytes $start-$end/*")
                .put(chunk.toRequestBody("application/octet-stream".toMediaType()))
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (resp.code != 308 && !resp.isSuccessful) {
                    throw IOException(parseError(resp.code, resp.body?.string()))
                }
            }
            uploadedBytes += chunk.size
        }

        override fun close() {
            if (closed) return
            closed = true
            val finalBytes = buffer.toByteArray()
            buffer.reset()
            val totalSize = uploadedBytes + finalBytes.size
            val reqBuilder = Request.Builder()
                .url(sessionUri)
                .put(finalBytes.toRequestBody("application/octet-stream".toMediaType()))
            if (totalSize == 0L) {
                reqBuilder.header("Content-Range", "bytes */0")
            } else {
                val start = uploadedBytes
                val end = totalSize - 1
                reqBuilder.header("Content-Range", "bytes $start-$end/$totalSize")
            }
            httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw IOException(parseError(resp.code, resp.body?.string()))
                }
            }
            invalidateCache(authority)
        }
    }

    private class DriveReadOnlyByteChannel(
        private val authority: GoogleDriveAuthority,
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
            if (cacheStart < 0 || pos < cacheStart || pos >= cacheEnd) {
                val fetchSize = minOf(maxOf(want.toLong(), READ_AHEAD_SIZE), totalSize - pos)
                val end = pos + fetchSize - 1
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
            require(newPosition >= 0)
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
