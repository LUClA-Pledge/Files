package me.zhanghai.android.files.provider.clouddrive

import me.zhanghai.android.files.provider.common.BoundedTtlCache
import me.zhanghai.android.files.provider.common.RangeReadOnlyByteChannel
import me.zhanghai.android.files.provider.common.RangeStreamResponse
import okhttp3.OkHttpClient
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.ByteArrayInputStream
import java.io.File
import java.math.BigInteger
import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Base64

@RunWith(RobolectricTestRunner::class)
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

    @Test
    fun lanzouUsesHtml5UpEndpoint() {
        assertEquals("https://pc.woozooo.com/html5up.php", LanzouBackend.UPLOAD_URL)
    }

    @Test
    fun tianyiOpenSigningAndPercentDecodeAndSliceMd5() {
        val params = linkedMapOf(
            "familyId" to "123",
            "Timestamp" to "1700000000000",
            "AccessToken" to "tok"
        )
        val expectedRaw = "AccessToken=tok&Timestamp=1700000000000&familyId=123"
        val expectedMd5 = MessageDigest.getInstance("MD5")
            .digest(expectedRaw.toByteArray(StandardCharsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        assertEquals(expectedMd5, TianyiBackend.signOpenParamsMd5(params))

        assertEquals(
            "Authorization=OSS ak:sig+1/2=&x-oss-date=Tue, 29 Dec",
            TianyiBackend.percentDecode("Authorization=OSS%20ak%3Asig%2B1%2F2%3D&x-oss-date=Tue%2C%2029%20Dec")
        )
        assertEquals("a+b+c", TianyiBackend.percentDecode("a+b%2Bc"))

        val temp = File.createTempFile("tianyi_slice_test_", ".bin")
        try {
            temp.writeBytes("abcdefghij".toByteArray(StandardCharsets.UTF_8))
            val fullMd5 = CloudDriveUploadHelpers.md5Hex(temp)
            assertEquals(fullMd5, TianyiBackend.computeSliceMd5(temp, 16L, fullMd5))

            val partHashes = listOf("abcd", "efgh", "ij").map { chunk ->
                MessageDigest.getInstance("MD5")
                    .digest(chunk.toByteArray(StandardCharsets.UTF_8))
                    .joinToString("") { "%02X".format(it) }
            }
            val expectedSliceMd5 = MessageDigest.getInstance("MD5")
                .digest(partHashes.joinToString("\n").toByteArray(StandardCharsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
            assertEquals(expectedSliceMd5, TianyiBackend.computeSliceMd5(temp, 4L, fullMd5))
        } finally {
            temp.delete()
        }
    }

    @Test
    fun guangYaTimestampExtraction() {
        val secJson = JSONObject().put("utime", 1735548000L)
        assertEquals(Instant.ofEpochSecond(1735548000L), GuangYaBackend.extractModifiedInstant(secJson))

        val millisJson = JSONObject().put("utime", 1735548000123L)
        assertEquals(Instant.ofEpochMilli(1735548000123L), GuangYaBackend.extractModifiedInstant(millisJson))

        val zeroUpdateJson = JSONObject()
            .put("updateTime", 0)
            .put("createTime", "2026-12-30 16:40:00")
        val expectedLocal = LocalDateTime.parse(
            "2026-12-30 16:40:00",
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
        ).atZone(ZoneId.systemDefault()).toInstant()
        assertEquals(expectedLocal, GuangYaBackend.extractModifiedInstant(zeroUpdateJson))

        val offsetJson = JSONObject().put("updatedAt", "2026-12-30T16:40:00+08:00")
        assertEquals(Instant.parse("2026-12-30T08:40:00Z"), GuangYaBackend.extractModifiedInstant(offsetJson))
    }

    @Test
    fun lanzouExtractUidAndVei() {
        val html = """
            url:'/doupload.php?uid=4133097',
            data:{ 'vei':'B1UHVFBWVQgFB1JWAFo=' }
        """.trimIndent()
        val (uid, vei) = LanzouBackend.extractUidAndVei(html)
        assertEquals("4133097", uid)
        assertEquals("B1UHVFBWVQgFB1JWAFo=", vei)
    }

    @Test
    fun aliyunProofCodeCalculation() {
        val temp = File.createTempFile("aliyun_proof_test_", ".bin")
        try {
            temp.writeBytes(ByteArray(0))
            assertEquals("", AliyunDriveBackend.computeProofCode(temp, "tok"))

            val content = "0123456789abcdefghijklmnopqrstuvwxyz".toByteArray(StandardCharsets.UTF_8)
            temp.writeBytes(content)
            val token = "Bearer test_access_token_123"
            val clean = "test_access_token_123"
            val md5Hex = MessageDigest.getInstance("MD5")
                .digest(clean.toByteArray(StandardCharsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
            val offset = BigInteger(md5Hex.substring(0, 16), 16)
                .mod(BigInteger.valueOf(content.size.toLong()))
                .toInt()
            val expectedSlice = content.copyOfRange(offset, minOf(offset + 8, content.size))
            val expectedProof = Base64.getEncoder().encodeToString(expectedSlice)
            assertEquals(expectedProof, AliyunDriveBackend.computeProofCode(temp, token))
        } finally {
            temp.delete()
        }
    }

    @Test
    fun lanzouAcwScV2AndTimeParsing() {
        val acw = LanzouBackend.acwScV2("0123456789abcdef0123456789abcdef01234567")
        assertEquals(40, acw.length)
        assertTrue(acw.matches(Regex("[0-9a-f]{40}")))
        assertEquals(acw, LanzouBackend.acwScV2("0123456789abcdef0123456789abcdef01234567"))

        val now = Instant.parse("2026-12-30T10:00:00Z")
        assertEquals(now.minusSeconds(300), LanzouBackend.parseLanzouTime("5 分钟前", now))
        assertTrue(LanzouBackend.parseLanzouTime("2026-12-30").isAfter(Instant.EPOCH))
        assertTrue(LanzouBackend.parseLanzouTime("昨天 12:30").isAfter(Instant.EPOCH))
    }

    @Test
    fun tianyiQuotaIncludesFamilyCapacity() {
        val both = JSONObject()
            .put("cloudCapacityInfo", JSONObject().put("totalSize", 1000L).put("usedSize", 200L))
            .put("familyCapacityInfo", JSONObject().put("totalSize", 5000L).put("usedSize", 800L))
        val quotaBoth = TianyiBackend.parseQuotaJson(both)
        assertNotNull(quotaBoth)
        assertEquals(6000L, quotaBoth!!.totalBytes)
        assertEquals(1000L, quotaBoth.usedBytes)

        val personalOnly = JSONObject()
            .put("cloudCapacityInfo", JSONObject().put("totalSize", 1000L).put("usedSize", 200L))
        val quotaPersonal = TianyiBackend.parseQuotaJson(personalOnly)
        assertNotNull(quotaPersonal)
        assertEquals(1000L, quotaPersonal!!.totalBytes)
        assertEquals(200L, quotaPersonal.usedBytes)

        assertNull(TianyiBackend.parseQuotaJson(JSONObject()))
    }

    @Test
    fun pan123TimestampParsing() {
        assertEquals(Instant.parse("2026-12-30T08:40:00Z"), Pan123Backend.parseTime("2026-12-30T16:40:00+08:00"))
        assertEquals(Instant.parse("2026-12-30T08:40:00Z"), Pan123Backend.parseTime("2026-12-30T08:40:00Z"))
        assertEquals(Instant.EPOCH, Pan123Backend.parseTime(""))
    }

    @Test
    fun boundedTtlCacheEvictsAndRemovesByPrefix() {
        val cache = BoundedTtlCache<String, Int>(ttlMillis = 60_000L, maxEntries = 2)
        cache.put("a|/1", 1)
        cache.put("a|/2", 2)
        assertEquals(1, cache.get("a|/1")) // touch a|/1 so a|/2 becomes LRU
        cache.put("b|/3", 3)
        assertNull(cache.get("a|/2"))
        assertEquals(1, cache.get("a|/1"))
        assertEquals(3, cache.get("b|/3"))

        cache.removeIfKey { it.startsWith("a|") }
        assertNull(cache.get("a|/1"))
        assertEquals(3, cache.get("b|/3"))
    }

    @Test
    fun rangeReadOnlyByteChannelCapsFull200Responses() {
        val fullPayload = ByteArray(2 * 1024 * 1024) { (it % 251).toByte() }
        val channel = RangeReadOnlyByteChannel(fullPayload.size.toLong()) { _ ->
            // Simulate an upstream CDN ignoring Range and returning HTTP 200 full content.
            RangeStreamResponse(ByteArrayInputStream(fullPayload), isPartialContent = false)
        }
        channel.use { ch ->
            ch.position(1024L)
            val dst = ByteBuffer.allocate(4096)
            val read = ch.read(dst)
            assertEquals(4096, read)
            assertArrayEquals(
                fullPayload.copyOfRange(1024, 1024 + 4096),
                dst.array()
            )
        }
    }
}
