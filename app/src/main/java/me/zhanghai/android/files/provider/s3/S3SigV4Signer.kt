/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.provider.s3

import okhttp3.Request
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Pure JDK AWS Signature Version 4 request signer compatible with AWS S3, Backblaze B2,
 * Cloudflare R2, Aliyun OSS, Tencent COS, MinIO, and other S3-compatible services.
 */
internal object S3SigV4Signer {
    const val EMPTY_PAYLOAD_HASH =
        "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"

    private val AMZ_DATE_FORMAT = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'", Locale.US)
    private val DATE_STAMP_FORMAT = DateTimeFormatter.ofPattern("yyyyMMdd", Locale.US)

    fun sha256Hex(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(bytes, offset, length)
        return digest.digest().toHexLower()
    }

    fun sign(
        builder: Request.Builder,
        method: String,
        hostHeader: String,
        encodedCanonicalPath: String,
        queryParams: List<Pair<String, String>>,
        extraHeaders: Map<String, String>,
        payloadHash: String,
        region: String,
        auth: S3Authentication
    ): Request {
        val now = ZonedDateTime.now(ZoneOffset.UTC)
        val amzDate = AMZ_DATE_FORMAT.format(now)
        val dateStamp = DATE_STAMP_FORMAT.format(now)
        val normalizedRegion = region.trim().ifEmpty { "us-east-1" }

        val headersToSign = sortedMapOf<String, String>(String.CASE_INSENSITIVE_ORDER)
        headersToSign["host"] = hostHeader
        headersToSign["x-amz-content-sha256"] = payloadHash
        headersToSign["x-amz-date"] = amzDate
        for ((k, v) in extraHeaders) {
            headersToSign[k.lowercase(Locale.US)] = v.trim()
        }

        val canonicalHeaders = buildString {
            for ((k, v) in headersToSign) {
                append(k.lowercase(Locale.US))
                append(':')
                append(v.replace(Regex("\\s+"), " ").trim())
                append('\n')
            }
        }
        val signedHeaders = headersToSign.keys.joinToString(";") { it.lowercase(Locale.US) }

        val canonicalQuery = queryParams
            .map { (k, v) -> uriEncode(k) to uriEncode(v) }
            .sortedWith(compareBy<Pair<String, String>> { it.first }.thenBy { it.second })
            .joinToString("&") { (k, v) -> "$k=$v" }

        val canonicalRequest = listOf(
            method.uppercase(Locale.US),
            encodedCanonicalPath,
            canonicalQuery,
            canonicalHeaders,
            signedHeaders,
            payloadHash
        ).joinToString("\n")

        val credentialScope = "$dateStamp/$normalizedRegion/s3/aws4_request"
        val stringToSign = listOf(
            "AWS4-HMAC-SHA256",
            amzDate,
            credentialScope,
            sha256Hex(canonicalRequest.toByteArray(StandardCharsets.UTF_8))
        ).joinToString("\n")

        val signingKey = deriveSigningKey(auth.secretAccessKey, dateStamp, normalizedRegion, "s3")
        val signature = hmacSha256(signingKey, stringToSign).toHexLower()

        val authorization = "AWS4-HMAC-SHA256 " +
            "Credential=${auth.accessKeyId}/$credentialScope, " +
            "SignedHeaders=$signedHeaders, " +
            "Signature=$signature"

        builder.header("Host", hostHeader)
        builder.header("x-amz-date", amzDate)
        builder.header("x-amz-content-sha256", payloadHash)
        for ((k, v) in extraHeaders) {
            builder.header(k, v)
        }
        builder.header("Authorization", authorization)
        return builder.build()
    }

    fun uriEncodePath(path: String): String {
        if (path.isEmpty()) return "/"
        val normalized = if (path.startsWith("/")) path else "/$path"
        return normalized.split("/").joinToString("/") { segment -> uriEncode(segment) }
    }

    fun uriEncode(value: String): String {
        if (value.isEmpty()) return ""
        return URLEncoder.encode(value, "UTF-8")
            .replace("+", "%20")
            .replace("*", "%2A")
            .replace("%7E", "~")
    }

    private fun deriveSigningKey(
        secretKey: String,
        dateStamp: String,
        region: String,
        service: String
    ): ByteArray {
        val kSecret = ("AWS4$secretKey").toByteArray(StandardCharsets.UTF_8)
        val kDate = hmacSha256(kSecret, dateStamp)
        val kRegion = hmacSha256(kDate, region)
        val kService = hmacSha256(kRegion, service)
        return hmacSha256(kService, "aws4_request")
    }

    private fun hmacSha256(key: ByteArray, data: String): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data.toByteArray(StandardCharsets.UTF_8))
    }

    private fun ByteArray.toHexLower(): String {
        val hex = CharArray(size * 2)
        val chars = "0123456789abcdef"
        for (i in indices) {
            val v = this[i].toInt() and 0xFF
            hex[i * 2] = chars[v ushr 4]
            hex[i * 2 + 1] = chars[v and 0x0F]
        }
        return String(hex)
    }
}
