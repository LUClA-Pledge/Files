/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.provider.clouddrive

import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.URI
import java.nio.charset.StandardCharsets
import java.util.Base64

class CloudDriveProtocolTest {
    @Test
    fun authorityRoundTrip() {
        val keys = listOf(
            "user123",
            "中文用户_123",
            "138****1234",
            "+8613800138000",
            "user.name@example.com",
            "a b%20c",
            "default",
            ""
        )
        for (type in CloudDriveType.entries) {
            for (key in keys) {
                val authority = CloudDriveAuthority(type, key)
                val encodedAuthority = authority.toUriAuthority().encode()
                val uri = URI.create("clouddrive://$encodedAuthority/test.txt")
                val parsed = CloudDriveAuthority.fromUri(uri)
                assertEquals(authority, parsed)
            }
            // Legacy host format compatibility (clouddrive://<schemeTag>.<accountKey>/...)
            val legacyParsed = CloudDriveAuthority.fromUri(
                URI.create("clouddrive://${type.schemeTag}.user123/test.txt")
            )
            assertEquals(CloudDriveAuthority(type, "user123"), legacyParsed)
        }
    }

    @Test
    fun quarkUcCookieMergeAndStrip() {
        val original = "__pus=abc123; __puus=old_token; other=val"
        val merged = QuarkUcCookieUtil.mergeFromSetCookies(
            original,
            listOf(
                "__puus=new_token; Path=/; HttpOnly",
                "extra=hello; Secure"
            )
        )
        assertTrue(merged.contains("__pus=abc123"))
        assertTrue(merged.contains("__puus=new_token"))
        assertTrue(merged.contains("extra=hello"))
        assertFalse(merged.contains("old_token"))

        val stripped = QuarkUcCookieUtil.withoutPuus(merged)
        assertTrue(stripped.contains("__pus=abc123"))
        assertFalse(stripped.contains("__puus="))
    }

    @Test
    fun pan123SignAndDecodeDownloadUrl() {
        val backend = Pan123Backend(OkHttpClient())
        val (authKey, authValue) = backend.makeSign("/b/api/file/list/new", 1700000000L)
        assertTrue(authKey.matches(Regex("[0-9a-f]+")))
        assertTrue(authValue.matches(Regex("1700000000-\\d+-[0-9a-f]+")))

        val targetUrl = "https://cdn.example.com/file.bin?token=123"
        val rawB64 = Base64.getEncoder().encodeToString(targetUrl.toByteArray(StandardCharsets.UTF_8))
        assertEquals(targetUrl, backend.decodeDownloadUrl(rawB64))

        val urlSafeB64 = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(targetUrl.toByteArray(StandardCharsets.UTF_8))
        assertEquals(
            targetUrl,
            backend.decodeDownloadUrl("https://yun.123pan.cn/download-v2?params=$urlSafeB64&foo=bar")
        )
        assertNull(backend.decodeDownloadUrl("https://cdn.example.com/direct.bin"))
    }

    @Test
    fun uploadHelpersAndSigning() {
        val auth = CloudDriveUploadHelpers.ossV1Authorization(
            accessKey = "ak_test",
            secretKey = "sk_test",
            method = "PUT",
            contentType = "application/octet-stream",
            date = "Tue, 29 Dec 2026 09:00:00 GMT",
            canonicalResource = "/my-bucket/dir/file.bin?partNumber=1&uploadId=u1",
            securityToken = "sts_tok"
        )
        assertTrue(auth.startsWith("OSS ak_test:"))

        val xml = CloudDriveUploadHelpers.completeMultipartXml(listOf("\"etag1\"", "\"etag2\""))
        assertTrue(xml.contains("<PartNumber>1</PartNumber>"))
        assertTrue(xml.contains("<ETag>&quot;etag1&quot;</ETag>"))
        assertFalse(CloudDriveUploadHelpers.hasXmlError(xml))
        assertTrue(CloudDriveUploadHelpers.hasXmlError("<Error><Code>AccessDenied</Code></Error>"))
        assertEquals("u123", CloudDriveUploadHelpers.xmlTagValue("<UploadId>u123</UploadId>", "UploadId"))

        val temp = File.createTempFile("clouddrive_test_", ".bin")
        try {
            temp.writeBytes("hello".toByteArray(StandardCharsets.UTF_8))
            assertEquals("5d41402abc4b2a76b9719d911017c592", CloudDriveUploadHelpers.md5Hex(temp))
            assertEquals("aaf4c61ddcc5e8a2dabede0f3b482cd9aea9434d", CloudDriveUploadHelpers.sha1Hex(temp))
        } finally {
            temp.delete()
        }
        assertNotNull(CloudDriveUploadHelpers.httpDateRfc1123())
    }
}
