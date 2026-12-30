/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.provider.clouddrive

import me.zhanghai.android.files.provider.s3.S3Authentication
import me.zhanghai.android.files.provider.s3.S3SigV4Signer
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.URI
import java.net.URLConnection
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.Locale
import java.util.zip.CRC32
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

internal object CloudDriveUploadHelpers {
    private val HTTP_DATE_FORMATTER = DateTimeFormatter.ofPattern(
        "EEE, dd MMM yyyy HH:mm:ss 'GMT'",
        Locale.US
    ).withZone(ZoneOffset.UTC)

    private val XML_ERROR_REGEX = Regex("<(?:[\\w-]+:)?Error(?:\\s|>)")

    fun md5Hex(file: File): String = digestFileHex(file, "MD5")

    fun sha1Hex(file: File): String = digestFileHex(file, "SHA-1")

    fun md5Base64(bytes: ByteArray): String =
        Base64.getEncoder().encodeToString(MessageDigest.getInstance("MD5").digest(bytes))

    fun base64Encode(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    fun crc32Hex(input: String): String {
        val crc = CRC32()
        crc.update(input.toByteArray(StandardCharsets.UTF_8))
        return java.lang.Long.toHexString(crc.value and 0xFFFFFFFFL)
    }

    fun httpDateRfc1123(): String = HTTP_DATE_FORMATTER.format(ZonedDateTime.now(ZoneOffset.UTC))

    fun guessMimeType(fileName: String): String =
        URLConnection.guessContentTypeFromName(fileName) ?: "application/octet-stream"

    fun encodeObjectPath(objectKey: String): String =
        objectKey.split('/').joinToString("/") { segment ->
            URLEncoder.encode(segment, "UTF-8").replace("+", "%20")
        }

    fun ossV1Authorization(
        accessKey: String,
        secretKey: String,
        method: String,
        contentType: String,
        date: String,
        canonicalResource: String,
        securityToken: String = ""
    ): String {
        val tokenPart = if (securityToken.isBlank()) "" else "x-oss-security-token:$securityToken\n"
        val toSign = "$method\n\n$contentType\n$date\n$tokenPart$canonicalResource"
        val mac = Mac.getInstance("HmacSHA1").apply {
            init(SecretKeySpec(secretKey.toByteArray(StandardCharsets.UTF_8), "HmacSHA1"))
        }
        val signature = Base64.getEncoder().encodeToString(
            mac.doFinal(toSign.toByteArray(StandardCharsets.UTF_8))
        )
        return "OSS $accessKey:$signature"
    }

    fun completeMultipartXml(etags: List<String>): String = buildString {
        append("<CompleteMultipartUpload>")
        etags.forEachIndexed { index, etag ->
            append("<Part><PartNumber>").append(index + 1).append("</PartNumber><ETag>")
            append(xmlEscape(etag)).append("</ETag></Part>")
        }
        append("</CompleteMultipartUpload>")
    }

    fun hasXmlError(body: String): Boolean = XML_ERROR_REGEX.containsMatchIn(body)

    fun xmlTagValue(body: String, tag: String): String {
        val match = Regex("<$tag>([\\s\\S]*?)</$tag>").find(body)?.groupValues?.get(1) ?: ""
        return match
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace("&amp;", "&")
    }

    fun fileSliceRequestBody(
        file: File,
        start: Long,
        length: Long,
        contentType: MediaType?,
        onBytesWritten: ((Long) -> Unit)? = null
    ): RequestBody = object : RequestBody() {
        private var maxReported = 0L

        override fun contentType(): MediaType? = contentType
        override fun contentLength(): Long = length
        override fun writeTo(sink: BufferedSink) {
            RandomAccessFile(file, "r").use { raf ->
                raf.seek(start)
                val buffer = ByteArray(64 * 1024)
                var remaining = length
                var writtenThisCall = 0L
                while (remaining > 0L) {
                    val toRead = minOf(buffer.size.toLong(), remaining).toInt()
                    val read = raf.read(buffer, 0, toRead)
                    if (read <= 0) break
                    sink.write(buffer, 0, read)
                    remaining -= read
                    writtenThisCall += read
                    if (onBytesWritten != null && writtenThisCall > maxReported) {
                        val delta = writtenThisCall - maxReported
                        maxReported = writtenThisCall
                        onBytesWritten(delta)
                    }
                }
            }
        }
    }

    /** Creates a monotonic per-part progress wrapper that deduplicates bytes across retries. */
    fun newPartProgressTracker(onProgress: ((Long) -> Unit)?): (() -> ((Long) -> Unit)?) {
        if (onProgress == null) return { null }
        var partReported = 0L
        return {
            var attemptWritten = 0L
            { delta ->
                attemptWritten += delta
                if (attemptWritten > partReported) {
                    val advance = attemptWritten - partReported
                    partReported = attemptWritten
                    onProgress(advance)
                }
            }
        }
    }

    @Throws(IOException::class)
    fun uploadOssMultipart(
        httpClient: OkHttpClient,
        endpoint: String,
        bucket: String,
        objectKey: String,
        accessKey: String,
        secretKey: String,
        securityToken: String,
        localFile: File,
        partSize: Long = 8L * 1024L * 1024L,
        onProgress: ((Long) -> Unit)? = null
    ) {
        val host = parseEndpointHost(endpoint)
        val bucketHost = if (host.startsWith("$bucket.")) host else "$bucket.$host"
        val address = "https://$bucketHost/${encodeObjectPath(objectKey)}"
        val client = httpClient.newBuilder()
            .protocols(listOf(Protocol.HTTP_1_1))
            .build()

        // Step 1: InitiateMultipartUpload
        val initDate = httpDateRfc1123()
        val initAuth = ossV1Authorization(
            accessKey = accessKey,
            secretKey = secretKey,
            method = "POST",
            contentType = "",
            date = initDate,
            canonicalResource = "/$bucket/$objectKey?uploads",
            securityToken = securityToken
        )
        val initReq = Request.Builder()
            .url("$address?uploads")
            .header("Date", initDate)
            .header("Authorization", initAuth)
            .apply { if (securityToken.isNotBlank()) header("x-oss-security-token", securityToken) }
            .post(ByteArray(0).toRequestBody(null))
            .build()
        val uploadId = client.newCall(initReq).execute().use { resp ->
            val body = resp.body.string()
            if (!resp.isSuccessful || hasXmlError(body)) {
                throw IOException("OSS init multipart failed (${resp.code}): ${xmlTagValue(body, "Message")}")
            }
            xmlTagValue(body, "UploadId").takeIf { it.isNotBlank() }
                ?: throw IOException("OSS init multipart missing UploadId")
        }

        // Step 2: Upload parts
        val totalSize = localFile.length()
        val count = maxOf(1L, (totalSize + partSize - 1L) / partSize)
        val etags = ArrayList<String>(count.toInt())
        val octetStream = "application/octet-stream".toMediaType()
        val backoffMs = longArrayOf(500L, 1500L)
        for (index in 0 until count) {
            val partNum = index + 1
            val start = index * partSize
            val len = minOf(partSize, totalSize - start)
            val attemptTracker = newPartProgressTracker(onProgress)
            var partEtag: String? = null
            var lastError: IOException? = null
            for (attempt in 0..2) {
                val partDate = httpDateRfc1123()
                val partAuth = ossV1Authorization(
                    accessKey = accessKey,
                    secretKey = secretKey,
                    method = "PUT",
                    contentType = "application/octet-stream",
                    date = partDate,
                    canonicalResource = "/$bucket/$objectKey?partNumber=$partNum&uploadId=$uploadId",
                    securityToken = securityToken
                )
                val partReq = Request.Builder()
                    .url("$address?partNumber=$partNum&uploadId=$uploadId")
                    .header("Date", partDate)
                    .header("Authorization", partAuth)
                    .apply { if (securityToken.isNotBlank()) header("x-oss-security-token", securityToken) }
                    .put(fileSliceRequestBody(localFile, start, len, octetStream, attemptTracker()))
                    .build()
                try {
                    client.newCall(partReq).execute().use { resp ->
                        if (resp.isSuccessful) {
                            partEtag = resp.header("ETag")?.takeIf { it.isNotBlank() }
                                ?: throw IOException("OSS upload part $partNum missing ETag")
                            return@use
                        }
                        val body = resp.body.string()
                        val err = IOException("OSS upload part $partNum failed (${resp.code}): $body")
                        if (resp.code in 400..499 && resp.code != 408 && resp.code != 429) {
                            throw err
                        }
                        lastError = err
                    }
                } catch (e: IOException) {
                    lastError = e
                }
                if (partEtag != null) break
                if (attempt < backoffMs.size) {
                    try {
                        Thread.sleep(backoffMs[attempt])
                    } catch (ie: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw IOException("OSS upload interrupted", ie)
                    }
                }
            }
            etags.add(partEtag ?: throw (lastError ?: IOException("OSS upload part $partNum failed")))
        }

        // Step 3: CompleteMultipartUpload
        val xml = completeMultipartXml(etags)
        val completeDate = httpDateRfc1123()
        val completeAuth = ossV1Authorization(
            accessKey = accessKey,
            secretKey = secretKey,
            method = "POST",
            contentType = "application/xml",
            date = completeDate,
            canonicalResource = "/$bucket/$objectKey?uploadId=$uploadId",
            securityToken = securityToken
        )
        val completeReq = Request.Builder()
            .url("$address?uploadId=$uploadId")
            .header("Date", completeDate)
            .header("Authorization", completeAuth)
            .apply { if (securityToken.isNotBlank()) header("x-oss-security-token", securityToken) }
            .post(xml.toRequestBody("application/xml".toMediaType()))
            .build()
        client.newCall(completeReq).execute().use { resp ->
            val body = resp.body.string()
            if (!resp.isSuccessful || hasXmlError(body)) {
                throw IOException("OSS complete multipart failed (${resp.code}): ${xmlTagValue(body, "Message")}")
            }
        }
    }

    @Throws(IOException::class)
    fun uploadS3MultipartFallback(
        httpClient: OkHttpClient,
        endpoint: String,
        bucket: String,
        objectKey: String,
        accessKey: String,
        secretKey: String,
        securityToken: String,
        region: String,
        localFile: File,
        partSize: Long = 16L * 1024L * 1024L,
        onProgress: ((Long) -> Unit)? = null
    ) {
        val rawEndpoint = if (endpoint.startsWith("http://") || endpoint.startsWith("https://")) {
            endpoint.trimEnd('/')
        } else {
            "https://${endpoint.trimEnd('/')}"
        }
        val uri = URI(rawEndpoint)
        val hostHeader = if (uri.port > 0) "${uri.host}:${uri.port}" else uri.host
        val canonicalPath = "/$bucket/${encodeObjectPath(objectKey)}"
        val baseUrl = "$rawEndpoint$canonicalPath"
        val auth = S3Authentication(accessKey, secretKey)
        val tokenHeaders = if (securityToken.isNotBlank()) {
            mapOf("x-amz-security-token" to securityToken)
        } else {
            emptyMap()
        }

        // Step 1: Initiate
        val initReq = S3SigV4Signer.sign(
            builder = Request.Builder()
                .url("$baseUrl?uploads")
                .post(ByteArray(0).toRequestBody(null)),
            method = "POST",
            hostHeader = hostHeader,
            encodedCanonicalPath = canonicalPath,
            queryParams = listOf("uploads" to ""),
            extraHeaders = tokenHeaders,
            payloadHash = S3SigV4Signer.EMPTY_PAYLOAD_HASH,
            region = region,
            auth = auth
        )
        val uploadId = httpClient.newCall(initReq).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful || hasXmlError(body)) {
                throw IOException("S3 init multipart failed (${resp.code}): $body")
            }
            xmlTagValue(body, "UploadId").takeIf { it.isNotBlank() }
                ?: throw IOException("S3 init multipart missing UploadId")
        }

        // Step 2: Upload parts
        val totalSize = localFile.length()
        val count = maxOf(1L, (totalSize + partSize - 1L) / partSize)
        val etags = ArrayList<String>(count.toInt())
        val octetStream = "application/octet-stream".toMediaType()
        for (index in 0 until count) {
            val partNum = index + 1
            val start = index * partSize
            val len = minOf(partSize, totalSize - start)
            val partBytes = RandomAccessFile(localFile, "r").use { raf ->
                raf.seek(start)
                val buf = ByteArray(len.toInt())
                raf.readFully(buf)
                buf
            }
            val payloadHash = S3SigV4Signer.sha256Hex(partBytes)
            val partReq = S3SigV4Signer.sign(
                builder = Request.Builder()
                    .url("$baseUrl?partNumber=$partNum&uploadId=${URLEncoder.encode(uploadId, "UTF-8")}")
                    .put(partBytes.toRequestBody(octetStream)),
                method = "PUT",
                hostHeader = hostHeader,
                encodedCanonicalPath = canonicalPath,
                queryParams = listOf("partNumber" to partNum.toString(), "uploadId" to uploadId),
                extraHeaders = tokenHeaders,
                payloadHash = payloadHash,
                region = region,
                auth = auth
            )
            val etag = httpClient.newCall(partReq).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw IOException("S3 upload part $partNum failed (${resp.code}): ${resp.body?.string()}")
                }
                resp.header("ETag")?.takeIf { it.isNotBlank() }
                    ?: throw IOException("S3 upload part $partNum missing ETag")
            }
            etags.add(etag)
            onProgress?.invoke(len)
        }

        // Step 3: Complete
        val xmlBytes = completeMultipartXml(etags).toByteArray(StandardCharsets.UTF_8)
        val completeReq = S3SigV4Signer.sign(
            builder = Request.Builder()
                .url("$baseUrl?uploadId=${URLEncoder.encode(uploadId, "UTF-8")}")
                .post(xmlBytes.toRequestBody("application/xml".toMediaType())),
            method = "POST",
            hostHeader = hostHeader,
            encodedCanonicalPath = canonicalPath,
            queryParams = listOf("uploadId" to uploadId),
            extraHeaders = tokenHeaders,
            payloadHash = S3SigV4Signer.sha256Hex(xmlBytes),
            region = region,
            auth = auth
        )
        httpClient.newCall(completeReq).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful || hasXmlError(body)) {
                throw IOException("S3 complete multipart failed (${resp.code}): $body")
            }
        }
    }

    private fun parseEndpointHost(endpoint: String): String {
        val trimmed = endpoint.trim()
        val withScheme = if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            trimmed
        } else {
            "https://$trimmed"
        }
        return URI(withScheme).host
            ?: throw IOException("Invalid OSS endpoint: $endpoint")
    }

    private fun digestFileHex(file: File, algorithm: String): String {
        val digest = MessageDigest.getInstance(algorithm)
        val buffer = ByteArray(64 * 1024)
        file.inputStream().use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun xmlEscape(value: String): String = value
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&apos;")
}
