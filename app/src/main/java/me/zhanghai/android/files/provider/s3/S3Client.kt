/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.provider.s3

import android.util.Xml
import java8.nio.channels.SeekableByteChannel
import java8.nio.file.FileSystemException
import java8.nio.file.NoSuchFileException
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.StringReader
import java.net.URLDecoder
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

internal object S3Client {
    @Volatile
    var authenticator: S3Authenticator? = null

    private const val MULTIPART_CHUNK_SIZE = 8 * 1024 * 1024 // 8 MiB (above B2/S3 5 MiB minimum)
    private const val CACHE_TTL_MILLIS = 15_000L

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(120, TimeUnit.SECONDS)
        .build()

    private data class CachedEntry(val entry: S3ObjectEntry, val cachedAtMillis: Long)

    private val statCache = ConcurrentHashMap<String, CachedEntry>()

    private fun cacheKey(authority: S3Authority, objectKey: String): String =
        "${authority.normalizedEndpoint}|${authority.bucket}|$objectKey"

    private fun putCache(authority: S3Authority, entry: S3ObjectEntry) {
        statCache[cacheKey(authority, entry.key.trimEnd('/'))] =
            CachedEntry(entry, System.currentTimeMillis())
    }

    private fun getCached(authority: S3Authority, objectKey: String): S3ObjectEntry? {
        val item = statCache[cacheKey(authority, objectKey.trimEnd('/'))] ?: return null
        if (System.currentTimeMillis() - item.cachedAtMillis > CACHE_TTL_MILLIS) {
            statCache.remove(cacheKey(authority, objectKey.trimEnd('/')))
            return null
        }
        return item.entry
    }

    fun invalidateCache(authority: S3Authority) {
        val prefix = "${authority.normalizedEndpoint}|${authority.bucket}|"
        statCache.keys.removeIf { it.startsWith(prefix) }
    }

    private fun requireAuth(authority: S3Authority): S3Authentication =
        authenticator?.getAuthentication(authority)
            ?: throw IOException("Missing S3 credentials for $authority")

    private fun buildEndpointAndPath(
        authority: S3Authority,
        objectKey: String
    ): Pair<String, String> {
        val cleanKey = objectKey.trimStart('/')
        return if (authority.pathStyle) {
            val rawPath = if (cleanKey.isEmpty()) "/${authority.bucket}" else "/${authority.bucket}/$cleanKey"
            authority.normalizedEndpoint to S3SigV4Signer.uriEncodePath(rawPath)
        } else {
            val host = "${authority.bucket}.${authority.normalizedEndpoint}"
            val rawPath = if (cleanKey.isEmpty()) "/" else "/$cleanKey"
            host to S3SigV4Signer.uriEncodePath(rawPath)
        }
    }

    private fun buildUrl(
        authority: S3Authority,
        hostHeader: String,
        encodedPath: String,
        queryParams: List<Pair<String, String>>
    ): String {
        val query = if (queryParams.isEmpty()) {
            ""
        } else {
            "?" + queryParams.joinToString("&") { (k, v) ->
                if (v.isEmpty()) S3SigV4Signer.uriEncode(k)
                else "${S3SigV4Signer.uriEncode(k)}=${S3SigV4Signer.uriEncode(v)}"
            }
        }
        return "${authority.scheme}://$hostHeader$encodedPath$query"
    }

    @Throws(IOException::class)
    fun testConnection(authority: S3Authority, auth: S3Authentication) {
        val (host, encodedPath) = buildEndpointAndPath(authority, "")
        val query = listOf("list-type" to "2", "max-keys" to "1")
        val url = buildUrl(authority, host, encodedPath, query)
        val request = S3SigV4Signer.sign(
            Request.Builder().url(url).get(),
            "GET", host, encodedPath, query, emptyMap(),
            S3SigV4Signer.EMPTY_PAYLOAD_HASH, authority.region, auth
        )
        httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                val body = response.body?.string().orEmpty().take(300)
                throw IOException("S3 connection failed (${response.code}): $body")
            }
        }
    }

    @Throws(IOException::class)
    fun listDirectory(authority: S3Authority, dirPath: String): List<S3ObjectEntry> {
        val auth = requireAuth(authority)
        val cleanDir = dirPath.trim('/')
        val prefix = if (cleanDir.isEmpty()) "" else "$cleanDir/"
        val entriesByName = LinkedHashMap<String, S3ObjectEntry>()
        var continuationToken: String? = null

        do {
            val query = mutableListOf(
                "delimiter" to "/",
                "encoding-type" to "url",
                "list-type" to "2",
                "max-keys" to "1000"
            )
            if (prefix.isNotEmpty()) query += "prefix" to prefix
            if (!continuationToken.isNullOrEmpty()) query += "continuation-token" to continuationToken

            val (host, encodedPath) = buildEndpointAndPath(authority, "")
            val url = buildUrl(authority, host, encodedPath, query)
            val request = S3SigV4Signer.sign(
                Request.Builder().url(url).get(),
                "GET", host, encodedPath, query, emptyMap(),
                S3SigV4Signer.EMPTY_PAYLOAD_HASH, authority.region, auth
            )
            val xml = httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw toIoException(dirPath, response.code, response.body?.string())
                }
                response.body?.string().orEmpty()
            }
            val parsed = parseListObjectsV2(xml, prefix)
            for (entry in parsed.entries) {
                if (entry.name.isEmpty()) continue
                val existing = entriesByName[entry.name]
                if (existing == null || entry.isDirectory) {
                    entriesByName[entry.name] = entry
                    putCache(authority, entry)
                }
            }
            continuationToken = parsed.nextContinuationToken
        } while (!continuationToken.isNullOrEmpty())

        return entriesByName.values.toList()
    }

    @Throws(IOException::class)
    fun stat(authority: S3Authority, path: String): S3ObjectEntry {
        val clean = path.trim('/')
        if (clean.isEmpty()) {
            return S3ObjectEntry("", "", isDirectory = true, size = 0L, lastModified = Instant.EPOCH)
        }
        getCached(authority, clean)?.let { return it }

        val auth = requireAuth(authority)
        // First try HEAD as an object file.
        val (host, encodedPath) = buildEndpointAndPath(authority, clean)
        val url = buildUrl(authority, host, encodedPath, emptyList())
        val headReq = S3SigV4Signer.sign(
            Request.Builder().url(url).head(),
            "HEAD", host, encodedPath, emptyList(), emptyMap(),
            S3SigV4Signer.EMPTY_PAYLOAD_HASH, authority.region, auth
        )
        httpClient.newCall(headReq).execute().use { response ->
            if (response.isSuccessful) {
                val size = response.header("Content-Length")?.toLongOrNull() ?: 0L
                val lastMod = parseHttpDate(response.header("Last-Modified"))
                val etag = response.header("ETag")?.trim()?.trim('"')?.takeIf { it.isNotEmpty() }
                val entry = S3ObjectEntry(
                    key = clean,
                    name = clean.substringAfterLast('/'),
                    isDirectory = false,
                    size = size,
                    lastModified = lastMod,
                    etag = etag
                )
                putCache(authority, entry)
                return entry
            }
            if (response.code != 404) {
                throw toIoException(path, response.code, null)
            }
        }

        // Check if it is a directory prefix (either marker object `clean/` or children under it).
        val query = listOf("list-type" to "2", "max-keys" to "1", "prefix" to "$clean/")
        val (listHost, listPath) = buildEndpointAndPath(authority, "")
        val listUrl = buildUrl(authority, listHost, listPath, query)
        val listReq = S3SigV4Signer.sign(
            Request.Builder().url(listUrl).get(),
            "GET", listHost, listPath, query, emptyMap(),
            S3SigV4Signer.EMPTY_PAYLOAD_HASH, authority.region, auth
        )
        val xml = httpClient.newCall(listReq).execute().use { response ->
            if (!response.isSuccessful) {
                throw toIoException(path, response.code, response.body?.string())
            }
            response.body?.string().orEmpty()
        }
        if (xml.contains("<Key>") || xml.contains("<CommonPrefixes>")) {
            val entry = S3ObjectEntry(
                key = "$clean/",
                name = clean.substringAfterLast('/'),
                isDirectory = true,
                size = 0L,
                lastModified = Instant.EPOCH
            )
            putCache(authority, entry)
            return entry
        }
        throw NoSuchFileException(path)
    }

    @Throws(IOException::class)
    fun openInputStream(authority: S3Authority, path: String, rangeHeader: String? = null): InputStream {
        val clean = path.trim('/')
        val auth = requireAuth(authority)
        val (host, encodedPath) = buildEndpointAndPath(authority, clean)
        val url = buildUrl(authority, host, encodedPath, emptyList())
        val extra = if (rangeHeader != null) mapOf("range" to rangeHeader) else emptyMap()
        val request = S3SigV4Signer.sign(
            Request.Builder().url(url).get(),
            "GET", host, encodedPath, emptyList(), extra,
            S3SigV4Signer.EMPTY_PAYLOAD_HASH, authority.region, auth
        )
        val response = httpClient.newCall(request).execute()
        if (!response.isSuccessful) {
            val msg = response.body?.string()
            response.close()
            throw toIoException(path, response.code, msg)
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
    fun openReadOnlyByteChannel(authority: S3Authority, path: String): SeekableByteChannel {
        val info = stat(authority, path)
        return S3ReadOnlyByteChannel(authority, path, info.size)
    }

    @Throws(IOException::class)
    fun openOutputStream(authority: S3Authority, path: String): OutputStream {
        val clean = path.trim('/')
        val auth = requireAuth(authority)
        return S3MultipartOutputStream(authority, auth, clean)
    }

    @Throws(IOException::class)
    fun createDirectory(authority: S3Authority, path: String) {
        val clean = path.trim('/')
        if (clean.isEmpty()) return
        val auth = requireAuth(authority)
        val key = "$clean/"
        val (host, encodedPath) = buildEndpointAndPath(authority, key)
        val url = buildUrl(authority, host, encodedPath, emptyList())
        val req = S3SigV4Signer.sign(
            Request.Builder().url(url).put(ByteArray(0).toRequestBody(null)),
            "PUT", host, encodedPath, emptyList(), emptyMap(),
            S3SigV4Signer.EMPTY_PAYLOAD_HASH, authority.region, auth
        )
        httpClient.newCall(req).execute().use { response ->
            if (!response.isSuccessful) {
                throw toIoException(path, response.code, response.body?.string())
            }
        }
        invalidateCache(authority)
    }

    @Throws(IOException::class)
    fun delete(authority: S3Authority, path: String) {
        val clean = path.trim('/')
        if (clean.isEmpty()) throw IOException("Cannot delete bucket root")
        val entry = stat(authority, clean)
        if (!entry.isDirectory) {
            deleteSingleObject(authority, clean)
        } else {
            val allKeys = listAllKeysRecursive(authority, "$clean/")
            for (k in allKeys) {
                deleteSingleObject(authority, k)
            }
            // Also try deleting directory marker if it wasn't returned.
            runCatching { deleteSingleObject(authority, "$clean/") }
        }
        invalidateCache(authority)
    }

    @Throws(IOException::class)
    fun copySameBucket(authority: S3Authority, sourcePath: String, targetPath: String) {
        val srcClean = sourcePath.trim('/')
        val dstClean = targetPath.trim('/')
        val entry = stat(authority, srcClean)
        if (!entry.isDirectory) {
            copySingleObject(authority, srcClean, dstClean)
        } else {
            createDirectory(authority, dstClean)
            val allKeys = listAllKeysRecursive(authority, "$srcClean/")
            val srcPrefix = "$srcClean/"
            for (key in allKeys) {
                if (key == srcPrefix) continue
                val rel = key.removePrefix(srcPrefix)
                copySingleObject(authority, key, "$dstClean/$rel")
            }
        }
        invalidateCache(authority)
    }

    @Throws(IOException::class)
    fun moveSameBucket(authority: S3Authority, sourcePath: String, targetPath: String) {
        copySameBucket(authority, sourcePath, targetPath)
        delete(authority, sourcePath)
    }

    private fun copySingleObject(authority: S3Authority, sourceKey: String, targetKey: String) {
        val auth = requireAuth(authority)
        val (host, encodedPath) = buildEndpointAndPath(authority, targetKey)
        val url = buildUrl(authority, host, encodedPath, emptyList())
        val copySource = S3SigV4Signer.uriEncodePath("/${authority.bucket}/$sourceKey")
        val req = S3SigV4Signer.sign(
            Request.Builder().url(url).put(ByteArray(0).toRequestBody(null)),
            "PUT", host, encodedPath, emptyList(),
            mapOf("x-amz-copy-source" to copySource),
            S3SigV4Signer.EMPTY_PAYLOAD_HASH, authority.region, auth
        )
        httpClient.newCall(req).execute().use { response ->
            if (!response.isSuccessful) {
                throw toIoException(targetKey, response.code, response.body?.string())
            }
        }
    }

    private fun deleteSingleObject(authority: S3Authority, key: String) {
        val auth = requireAuth(authority)
        val (host, encodedPath) = buildEndpointAndPath(authority, key)
        val url = buildUrl(authority, host, encodedPath, emptyList())
        val req = S3SigV4Signer.sign(
            Request.Builder().url(url).delete(),
            "DELETE", host, encodedPath, emptyList(), emptyMap(),
            S3SigV4Signer.EMPTY_PAYLOAD_HASH, authority.region, auth
        )
        httpClient.newCall(req).execute().use { response ->
            if (!response.isSuccessful && response.code != 404) {
                throw toIoException(key, response.code, response.body?.string())
            }
        }
    }

    private fun listAllKeysRecursive(authority: S3Authority, prefix: String): List<String> {
        val auth = requireAuth(authority)
        val keys = mutableListOf<String>()
        var continuationToken: String? = null
        do {
            val query = mutableListOf(
                "encoding-type" to "url",
                "list-type" to "2",
                "max-keys" to "1000",
                "prefix" to prefix
            )
            if (!continuationToken.isNullOrEmpty()) query += "continuation-token" to continuationToken
            val (host, encodedPath) = buildEndpointAndPath(authority, "")
            val url = buildUrl(authority, host, encodedPath, query)
            val req = S3SigV4Signer.sign(
                Request.Builder().url(url).get(),
                "GET", host, encodedPath, query, emptyMap(),
                S3SigV4Signer.EMPTY_PAYLOAD_HASH, authority.region, auth
            )
            val xml = httpClient.newCall(req).execute().use { response ->
                if (!response.isSuccessful) {
                    throw toIoException(prefix, response.code, response.body?.string())
                }
                response.body?.string().orEmpty()
            }
            val parsed = parseListObjectsV2(xml, "")
            keys += parsed.entries.map { it.key }
            continuationToken = parsed.nextContinuationToken
        } while (!continuationToken.isNullOrEmpty())
        return keys
    }

    private data class ListPageResult(
        val entries: List<S3ObjectEntry>,
        val nextContinuationToken: String?
    )

    private fun parseListObjectsV2(xml: String, strippedPrefix: String): ListPageResult {
        val entries = mutableListOf<S3ObjectEntry>()
        var nextToken: String? = null
        var isUrlEncoded = false

        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        parser.setInput(StringReader(xml))

        var inContents = false
        var inCommonPrefixes = false
        var currentKey: String? = null
        var currentSize = 0L
        var currentLastMod: Instant = Instant.EPOCH
        var currentETag: String? = null
        var currentTag: String? = null

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    currentTag = parser.name
                    when (currentTag) {
                        "Contents" -> {
                            inContents = true
                            currentKey = null
                            currentSize = 0L
                            currentLastMod = Instant.EPOCH
                            currentETag = null
                        }
                        "CommonPrefixes" -> {
                            inCommonPrefixes = true
                            currentKey = null
                        }
                    }
                }
                XmlPullParser.TEXT -> {
                    val text = parser.text ?: ""
                    when {
                        currentTag == "EncodingType" && text.equals("url", ignoreCase = true) ->
                            isUrlEncoded = true
                        currentTag == "NextContinuationToken" && text.isNotBlank() ->
                            nextToken = text.trim()
                        inContents -> when (currentTag) {
                            "Key" -> currentKey = decodeKey(text, isUrlEncoded)
                            "Size" -> currentSize = text.trim().toLongOrNull() ?: 0L
                            "LastModified" -> currentLastMod = parseIsoInstant(text.trim())
                            "ETag" -> currentETag = text.trim().trim('"').takeIf { it.isNotEmpty() }
                        }
                        inCommonPrefixes && currentTag == "Prefix" -> {
                            currentKey = decodeKey(text, isUrlEncoded)
                        }
                    }
                }
                XmlPullParser.END_TAG -> {
                    when (parser.name) {
                        "Contents" -> {
                            val key = currentKey
                            if (key != null && key != strippedPrefix) {
                                val relative = key.removePrefix(strippedPrefix)
                                val isDir = relative.endsWith("/")
                                val cleanName = relative.trimEnd('/')
                                if (cleanName.isNotEmpty() && !cleanName.contains('/')) {
                                    entries += S3ObjectEntry(
                                        key = key,
                                        name = cleanName,
                                        isDirectory = isDir,
                                        size = if (isDir) 0L else currentSize,
                                        lastModified = currentLastMod,
                                        etag = if (isDir) null else currentETag
                                    )
                                } else if (strippedPrefix.isEmpty() && key.isNotEmpty()) {
                                    entries += S3ObjectEntry(
                                        key = key,
                                        name = key.trimEnd('/').substringAfterLast('/'),
                                        isDirectory = isDir,
                                        size = if (isDir) 0L else currentSize,
                                        lastModified = currentLastMod,
                                        etag = if (isDir) null else currentETag
                                    )
                                }
                            }
                            inContents = false
                        }
                        "CommonPrefixes" -> {
                            val prefix = currentKey
                            if (prefix != null && prefix != strippedPrefix) {
                                val cleanName = prefix.removePrefix(strippedPrefix).trimEnd('/')
                                if (cleanName.isNotEmpty()) {
                                    entries += S3ObjectEntry(
                                        key = prefix,
                                        name = cleanName,
                                        isDirectory = true,
                                        size = 0L,
                                        lastModified = Instant.EPOCH
                                    )
                                }
                            }
                            inCommonPrefixes = false
                        }
                    }
                    currentTag = null
                }
            }
            event = parser.next()
        }
        return ListPageResult(entries, nextToken)
    }

    private fun decodeKey(raw: String, isUrlEncoded: Boolean): String =
        if (isUrlEncoded) {
            runCatching { URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw)
        } else {
            raw
        }

    private fun parseIsoInstant(value: String): Instant =
        runCatching { Instant.parse(value) }.getOrDefault(Instant.EPOCH)

    private fun parseHttpDate(value: String?): Instant =
        if (value.isNullOrBlank()) {
            Instant.EPOCH
        } else {
            runCatching { ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant() }
                .getOrDefault(Instant.EPOCH)
        }

    private fun toIoException(path: String, code: Int, body: String?): IOException =
        when (code) {
            404 -> NoSuchFileException(path)
            else -> FileSystemException(path, null, "S3 HTTP $code: ${body.orEmpty().take(240)}")
        }

    /**
     * Buffers up to 8 MiB and performs a single PUT for small files, or automatically switches
     * to S3 Multipart Upload for files larger than 8 MiB (compatible with Backblaze B2 & AWS S3).
     */
    private class S3MultipartOutputStream(
        private val authority: S3Authority,
        private val auth: S3Authentication,
        private val key: String
    ) : OutputStream() {
        private val buffer = ByteArrayOutputStream(64 * 1024)
        private var uploadId: String? = null
        private val uploadedParts = mutableListOf<Pair<Int, String>>()
        private var closed = false
        private var failed = false

        override fun write(b: Int) {
            buffer.write(b)
            if (buffer.size() >= MULTIPART_CHUNK_SIZE) {
                flushMultipartChunk()
            }
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            var offset = off
            var remaining = len
            while (remaining > 0) {
                val space = MULTIPART_CHUNK_SIZE - buffer.size()
                val toCopy = minOf(space, remaining)
                buffer.write(b, offset, toCopy)
                offset += toCopy
                remaining -= toCopy
                if (buffer.size() >= MULTIPART_CHUNK_SIZE) {
                    flushMultipartChunk()
                }
            }
        }

        private fun flushMultipartChunk() {
            try {
                val id = uploadId ?: initiateMultipartUpload().also { uploadId = it }
                val bytes = buffer.toByteArray()
                buffer.reset()
                val partNumber = uploadedParts.size + 1
                val etag = uploadPart(id, partNumber, bytes)
                uploadedParts += partNumber to etag
            } catch (e: IOException) {
                failed = true
                abortMultipartQuietly()
                throw e
            }
        }

        override fun close() {
            if (closed) return
            closed = true
            if (failed) return
            try {
                val id = uploadId
                val remaining = buffer.toByteArray()
                buffer.reset()
                if (id == null) {
                    putSingleObject(remaining)
                } else {
                    if (remaining.isNotEmpty() || uploadedParts.isEmpty()) {
                        val partNumber = uploadedParts.size + 1
                        val etag = uploadPart(id, partNumber, remaining)
                        uploadedParts += partNumber to etag
                    }
                    completeMultipartUpload(id)
                }
                invalidateCache(authority)
            } catch (e: IOException) {
                abortMultipartQuietly()
                throw e
            }
        }

        private fun putSingleObject(bytes: ByteArray) {
            val (host, encodedPath) = buildEndpointAndPath(authority, key)
            val url = buildUrl(authority, host, encodedPath, emptyList())
            val hash = if (bytes.isEmpty()) S3SigV4Signer.EMPTY_PAYLOAD_HASH else S3SigV4Signer.sha256Hex(bytes)
            val req = S3SigV4Signer.sign(
                Request.Builder().url(url).put(bytes.toRequestBody("application/octet-stream".toMediaType())),
                "PUT", host, encodedPath, emptyList(), emptyMap(),
                hash, authority.region, auth
            )
            httpClient.newCall(req).execute().use { response ->
                if (!response.isSuccessful) {
                    throw toIoException(key, response.code, response.body?.string())
                }
            }
        }

        private fun initiateMultipartUpload(): String {
            val (host, encodedPath) = buildEndpointAndPath(authority, key)
            val query = listOf("uploads" to "")
            val url = buildUrl(authority, host, encodedPath, query)
            val req = S3SigV4Signer.sign(
                Request.Builder().url(url).post(ByteArray(0).toRequestBody(null)),
                "POST", host, encodedPath, query, emptyMap(),
                S3SigV4Signer.EMPTY_PAYLOAD_HASH, authority.region, auth
            )
            val xml = httpClient.newCall(req).execute().use { response ->
                if (!response.isSuccessful) {
                    throw toIoException(key, response.code, response.body?.string())
                }
                response.body?.string().orEmpty()
            }
            val start = xml.indexOf("<UploadId>")
            val end = xml.indexOf("</UploadId>")
            if (start == -1 || end == -1) {
                throw IOException("Failed to parse S3 UploadId from response")
            }
            return xml.substring(start + "<UploadId>".length, end).trim()
        }

        private fun uploadPart(uploadId: String, partNumber: Int, bytes: ByteArray): String {
            val (host, encodedPath) = buildEndpointAndPath(authority, key)
            val query = listOf("partNumber" to partNumber.toString(), "uploadId" to uploadId)
            val url = buildUrl(authority, host, encodedPath, query)
            val hash = S3SigV4Signer.sha256Hex(bytes)
            val req = S3SigV4Signer.sign(
                Request.Builder().url(url).put(bytes.toRequestBody("application/octet-stream".toMediaType())),
                "PUT", host, encodedPath, query, emptyMap(),
                hash, authority.region, auth
            )
            return httpClient.newCall(req).execute().use { response ->
                if (!response.isSuccessful) {
                    throw toIoException(key, response.code, response.body?.string())
                }
                response.header("ETag") ?: throw IOException("Missing ETag for uploaded part $partNumber")
            }
        }

        private fun completeMultipartUpload(uploadId: String) {
            val (host, encodedPath) = buildEndpointAndPath(authority, key)
            val query = listOf("uploadId" to uploadId)
            val url = buildUrl(authority, host, encodedPath, query)
            val bodyXml = buildString {
                append("<CompleteMultipartUpload>")
                for ((partNum, etag) in uploadedParts) {
                    append("<Part><PartNumber>")
                    append(partNum)
                    append("</PartNumber><ETag>")
                    append(etag)
                    append("</ETag></Part>")
                }
                append("</CompleteMultipartUpload>")
            }
            val bytes = bodyXml.toByteArray(StandardCharsets.UTF_8)
            val hash = S3SigV4Signer.sha256Hex(bytes)
            val req = S3SigV4Signer.sign(
                Request.Builder().url(url).post(bytes.toRequestBody("application/xml".toMediaType())),
                "POST", host, encodedPath, query, emptyMap(),
                hash, authority.region, auth
            )
            httpClient.newCall(req).execute().use { response ->
                if (!response.isSuccessful) {
                    throw toIoException(key, response.code, response.body?.string())
                }
            }
        }

        private fun abortMultipartQuietly() {
            val id = uploadId ?: return
            uploadId = null
            runCatching {
                val (host, encodedPath) = buildEndpointAndPath(authority, key)
                val query = listOf("uploadId" to id)
                val url = buildUrl(authority, host, encodedPath, query)
                val req = S3SigV4Signer.sign(
                    Request.Builder().url(url).delete(),
                    "DELETE", host, encodedPath, query, emptyMap(),
                    S3SigV4Signer.EMPTY_PAYLOAD_HASH, authority.region, auth
                )
                httpClient.newCall(req).execute().close()
            }
        }
    }

    /**
     * Read-only seekable channel over HTTP Range requests with a 512 KiB read-ahead buffer so
     * FUSE/FileProvider small reads (4-64 KiB) do not trigger hundreds of serial HTTP requests.
     */
    private class S3ReadOnlyByteChannel(
        private val authority: S3Authority,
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
