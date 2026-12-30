/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.provider.clouddrive

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.Calendar
import java.util.TimeZone
import java.util.concurrent.ThreadLocalRandom

internal class Pan123Backend(
    private val httpClient: OkHttpClient
) : CloudDriveBackend {
    override val driveType: CloudDriveType = CloudDriveType.PAN123

    private val http1Client: OkHttpClient by lazy {
        httpClient.newBuilder()
            .protocols(listOf(Protocol.HTTP_1_1))
            .build()
    }

    fun makeSign(path: String, ts: Long = System.currentTimeMillis() / 1000L): Pair<String, String> {
        val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            timeInMillis = (ts + SIGN_OFFSET_SECONDS) * 1000L
        }
        val minute = String.format(
            java.util.Locale.US,
            "%04d%02d%02d%02d%02d",
            cal.get(Calendar.YEAR),
            cal.get(Calendar.MONTH) + 1,
            cal.get(Calendar.DAY_OF_MONTH),
            cal.get(Calendar.HOUR_OF_DAY),
            cal.get(Calendar.MINUTE)
        )
        val substituted = buildString(minute.length) {
            for (ch in minute) {
                append(SIGN_TABLE[ch - '0'])
            }
        }
        val authKey = CloudDriveUploadHelpers.crc32Hex(substituted)
        val random = ThreadLocalRandom.current().nextInt(0, 10_000_000)
        val authValue = "$ts-$random-${CloudDriveUploadHelpers.crc32Hex("$ts|$random|$path|web|3|$authKey")}"
        return authKey to authValue
    }

    @Throws(IOException::class)
    fun passwordLogin(account: String, password: String, loginUuid: String = newLoginUuid()): String {
        val passport = account.trim()
        if (passport.isEmpty() || password.isEmpty()) {
            throw IOException("Account and password must not be empty")
        }
        val body = JSONObject()
            .put("passport", passport)
            .put("password", password)
            .put("remember", false)
            .toString()
        val req = Request.Builder()
            .url(SIGN_IN_URL)
            .header("platform", PLATFORM_WEB)
            .header("app-version", APP_VERSION_SIGN_IN)
            .header("loginuuid", loginUuid)
            .header("Origin", SIGN_IN_ORIGIN)
            .header("Referer", SIGN_IN_REFERER)
            .header("User-Agent", WEB_UA)
            .post(body.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        return httpClient.newCall(req).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            val json = runCatching { JSONObject(text) }.getOrNull()
                ?: throw IOException("123 Pan login HTTP ${resp.code}")
            val code = json.optInt("code", -1)
            val token = json.optJSONObject("data")?.optString("token").orEmpty()
            if (resp.isSuccessful && code == 200 && token.isNotBlank()) {
                token
            } else {
                val msg = json.optString("message").ifBlank { "123 Pan login failed (code=$code)" }
                throw IOException(msg)
            }
        }
    }

    override fun verifyAccount(credentials: CloudCredentials): Pair<CloudAccountInfo, CloudCredentials> {
        val uuid = credentials.deviceId.ifBlank { newLoginUuid() }
        val updatedCreds = credentials.copy(
            token = normalizeBearerToken(credentials.token),
            deviceId = uuid
        )
        val json = getAuth(USER_INFO_URL, "/b/api/user/info", updatedCreds)
        val data = json.optJSONObject("data")
            ?: throw IOException("123 Pan user/info missing data")
        val nickname = data.optString("Nickname").ifBlank { data.optString("nickname") }
        val uid = data.optString("UID").ifBlank { data.optString("Uid") }
        val accountId = uid.ifBlank { nickname }.ifBlank { "pan123" }
        val display = nickname.ifBlank { accountId }
        return CloudAccountInfo(display, accountId) to updatedCreds
    }

    override fun fetchQuota(authority: CloudDriveAuthority, credentials: CloudCredentials): CloudQuotaInfo? {
        val json = getAuth(USER_INFO_URL, "/b/api/user/info", credentials)
        val data = json.optJSONObject("data") ?: return null
        val used = data.optLong("SpaceUsed", -1L).takeIf { it >= 0L }
        val perm = data.optLong("SpacePermanent", 0L).coerceAtLeast(0L)
        val temp = data.optLong("SpaceTemp", 0L).coerceAtLeast(0L)
        val total = (perm + temp).takeIf { it > 0L }
        if (total == null && used == null) return null
        return CloudQuotaInfo(totalBytes = total, usedBytes = used)
    }

    override fun listDirectory(
        authority: CloudDriveAuthority,
        credentials: CloudCredentials,
        parentId: String
    ): List<CloudNode> {
        val all = mutableListOf<CloudNode>()
        var next = "0"
        repeat(200) {
            val url = buildString {
                append(FILE_LIST_URL)
                append("?driveId=0&limit=100&next=").append(URLEncoder.encode(next, "UTF-8"))
                append("&orderBy=file_id&orderDirection=desc&parentFileId=")
                append(URLEncoder.encode(parentId, "UTF-8"))
                append("&trashed=false&SearchData=&Page=1&OnlyLookAbnormalFile=0")
                append("&event=homeListFile&operateType=4&inDirectSpace=false")
            }
            val json = getAuth(url, "/b/api/file/list/new", credentials)
            val data = json.optJSONObject("data") ?: return all
            val arr = data.optJSONArray("InfoList") ?: return all
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val fid = item.optString("FileId")
                if (fid.isBlank()) continue
                val isDir = item.optInt("Type", 0) == 1
                val updatedStr = item.optString("UpdateAt", "")
                val modified = parseTime(updatedStr)
                val etag = item.optString("Etag")
                val meta = "${item.optString("S3KeyFlag")}|$etag|${item.optString("StorageNode")}"
                all += CloudNode(
                    id = fid,
                    name = item.optString("FileName"),
                    isDirectory = isDir,
                    size = item.optLong("Size", 0L),
                    lastModified = modified,
                    parentId = item.optString("ParentFileId", parentId).ifEmpty { parentId },
                    extraMeta = meta,
                    contentMd5 = if (isDir) null else normalizeMd5(etag)
                )
            }
            val cursor = data.optString("Next", "-1")
            if (cursor.isBlank() || cursor == "-1") return all
            next = cursor
        }
        return all
    }

    override fun createDirectory(
        authority: CloudDriveAuthority,
        credentials: CloudCredentials,
        parentId: String,
        name: String
    ): CloudNode {
        val body = JSONObject()
            .put("driveId", 0)
            .put("parentFileId", parentId.toLongOrNull() ?: 0L)
            .put("fileName", name)
            .put("size", 0)
            .put("type", 1)
            .put("etag", "")
            .put("duplicate", 1)
            .put("NotReuse", true)
            .put("RequestSource", JSONObject.NULL)
            .toString()
        val json = postAuth(FILE_UPLOAD_REQUEST_URL, "/b/api/file/upload_request", body, credentials)
        val data = json.optJSONObject("data")
            ?: throw IOException("123 Pan create directory missing data")
        val id = data.optJSONObject("Info")?.optString("FileId").orEmpty()
            .ifBlank { data.optString("FileId") }
            .ifBlank { data.optString("fileId") }
        if (id.isBlank() || id == "0") {
            throw IOException("123 Pan create directory missing FileId")
        }
        return CloudNode(
            id = id,
            name = name,
            isDirectory = true,
            size = 0L,
            lastModified = Instant.now(),
            parentId = parentId
        )
    }

    override fun delete(authority: CloudDriveAuthority, credentials: CloudCredentials, node: CloudNode) {
        val (s3KeyFlag, etag, storageNode) = decodeMeta(node.extraMeta)
        val infoObj = JSONObject()
            .put("FileId", node.id.toLongOrNull() ?: 0L)
            .put("FileName", node.name)
            .put("ParentFileId", node.parentId?.toLongOrNull() ?: 0L)
            .put("Size", node.size)
            .put("Type", if (node.isDirectory) 1 else 0)
            .put("Etag", etag)
            .put("S3KeyFlag", s3KeyFlag)
            .put("StorageNode", storageNode)
        val body = JSONObject()
            .put("driveId", 0)
            .put("event", "intoRecycle")
            .put("fileTrashInfoList", JSONArray().put(infoObj))
            .toString()
        postAuth(FILE_TRASH_URL, "/b/api/file/trash", body, credentials)
    }

    override fun rename(
        authority: CloudDriveAuthority,
        credentials: CloudCredentials,
        node: CloudNode,
        newName: String
    ) {
        val body = JSONObject()
            .put("driveId", 0)
            .put("fileId", node.id.toLongOrNull() ?: 0L)
            .put("fileName", newName)
            .toString()
        postAuth(FILE_RENAME_URL, "/b/api/file/rename", body, credentials)
    }

    override fun move(
        authority: CloudDriveAuthority,
        credentials: CloudCredentials,
        node: CloudNode,
        targetParentId: String
    ) {
        val list = JSONArray().put(JSONObject().put("FileId", node.id.toLongOrNull() ?: 0L))
        val body = JSONObject()
            .put("fileIdList", list)
            .put("parentFileId", targetParentId.toLongOrNull() ?: 0L)
            .toString()
        postAuth(FILE_MOD_PID_URL, "/b/api/file/mod_pid", body, credentials)
    }

    override fun getDownloadSpec(
        authority: CloudDriveAuthority,
        credentials: CloudCredentials,
        node: CloudNode
    ): CloudDownloadSpec {
        val (s3KeyFlag, etag, _) = decodeMeta(node.extraMeta)
        val body = JSONObject()
            .put("driveId", 0)
            .put("etag", etag)
            .put("fileId", node.id.toLongOrNull() ?: 0L)
            .put("s3keyFlag", s3KeyFlag)
            .put("type", 0)
            .put("fileName", node.name)
            .put("size", node.size)
            .toString()
        // Note: personal download_info endpoint has NO /b/ prefix!
        val json = postAuth(FILE_DOWNLOAD_INFO_URL, "/api/file/download_info", body, credentials)
        val raw = json.optJSONObject("data")?.optString("DownloadUrl").orEmpty()
        if (raw.isBlank()) throw IOException("123 Pan download_info missing DownloadUrl")
        val decoded = decodeDownloadUrl(raw) ?: raw
        val finalUrl = followRedirectUrl(decoded)
        return CloudDownloadSpec(
            url = finalUrl,
            headers = mapOf(
                "Referer" to DOWNLOAD_REFERER,
                "User-Agent" to WEB_UA
            ),
            size = node.size
        )
    }

    override fun uploadFile(
        authority: CloudDriveAuthority,
        credentials: CloudCredentials,
        parentId: String,
        fileName: String,
        localFile: File,
        mimeType: String,
        onProgress: ((Long) -> Unit)?
    ) {
        val fileSize = localFile.length()
        val etag = CloudDriveUploadHelpers.md5Hex(localFile)
        val preBody = JSONObject()
            .put("driveId", 0)
            .put("duplicate", 1)
            .put("etag", etag)
            .put("fileName", fileName)
            .put("parentFileId", parentId.toLongOrNull() ?: 0L)
            .put("size", fileSize)
            .put("type", 0)
            .toString()
        val pre = postAuth(FILE_UPLOAD_REQUEST_URL, "/b/api/file/upload_request", preBody, credentials)
        val data = pre.optJSONObject("data")
            ?: throw IOException("123 Pan upload_request missing data")
        val fileId = data.optJSONObject("Info")?.optString("FileId").orEmpty()
            .ifBlank { data.optString("FileId") }
            .ifBlank { data.optString("fileId") }
        if (fileId.isBlank() || fileId == "0") {
            throw IOException("123 Pan upload_request missing FileId")
        }
        if (data.optBoolean("Reuse")) {
            return
        }
        val bucket = data.optString("Bucket")
        val key = data.optString("Key")
        val uploadId = data.optString("UploadId")
        val accessKey = data.optString("AccessKeyId")
        val secretKey = data.optString("SecretAccessKey")
        if (key.isBlank()) throw IOException("123 Pan upload_request missing Key")

        if (uploadId.isBlank() && accessKey.isNotBlank() && secretKey.isNotBlank()) {
            CloudDriveUploadHelpers.uploadS3MultipartFallback(
                httpClient = httpClient,
                endpoint = data.optString("EndPoint"),
                bucket = bucket,
                objectKey = key,
                accessKey = accessKey,
                secretKey = secretKey,
                securityToken = data.optString("SessionToken"),
                region = "123pan",
                localFile = localFile,
                onProgress = onProgress
            )
            postAuth(
                FILE_UPLOAD_COMPLETE_URL,
                "/b/api/file/upload_complete",
                JSONObject().put("fileId", fileId.toLongOrNull() ?: 0L).toString(),
                credentials
            )
            return
        }
        if (uploadId.isBlank()) {
            throw IOException("123 Pan upload_request missing UploadId")
        }

        val common = JSONObject()
            .put("StorageNode", data.opt("StorageNode") ?: JSONObject.NULL)
            .put("bucket", bucket)
            .put("key", key)
            .put("uploadId", uploadId)
        val chunkSize = 16L * 1024L * 1024L
        val count = maxOf(1L, (fileSize + chunkSize - 1L) / chunkSize)
        val single = count == 1L
        val octetStream = "application/octet-stream".toMediaType()
        for (index in 0 until count) {
            val partNum = (index + 1).toInt()
            val partReqBody = JSONObject(common.toString())
                .put("partNumberStart", partNum)
                .put("partNumberEnd", partNum + 1)
                .toString()
            val authResp = postAuth(
                if (single) FILE_S3_UPLOAD_AUTH_URL else FILE_S3_REPARE_PARTS_URL,
                if (single) "/b/api/file/s3_upload_object/auth" else "/b/api/file/s3_repare_upload_parts_batch",
                partReqBody,
                credentials
            )
            val presignedUrl = authResp.optJSONObject("data")
                ?.optJSONObject("presignedUrls")
                ?.optString(partNum.toString())
                .orEmpty()
            if (presignedUrl.isBlank()) {
                throw IOException("123 Pan missing presigned URL for part $partNum")
            }
            val start = index * chunkSize
            val len = minOf(chunkSize, fileSize - start)
            val backoffMs = longArrayOf(500L, 1500L)
            val attemptTracker = CloudDriveUploadHelpers.newPartProgressTracker(onProgress)
            var lastError: IOException? = null
            var uploaded = false
            for (attempt in 0..2) {
                val putReq = Request.Builder()
                    .url(presignedUrl)
                    .put(
                        CloudDriveUploadHelpers.fileSliceRequestBody(
                            localFile, start, len, octetStream, attemptTracker()
                        )
                    )
                    .build()
                try {
                    http1Client.newCall(putReq).execute().use { resp ->
                        if (resp.isSuccessful) {
                            uploaded = true
                            return@use
                        }
                        val err = IOException("123 Pan upload part $partNum failed (${resp.code})")
                        if (resp.code in 400..499 && resp.code != 408 && resp.code != 429) {
                            throw err
                        }
                        lastError = err
                    }
                } catch (e: IOException) {
                    lastError = e
                }
                if (uploaded) break
                if (attempt < backoffMs.size) {
                    try {
                        Thread.sleep(backoffMs[attempt])
                    } catch (ie: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw IOException("123 Pan upload interrupted", ie)
                    }
                }
            }
            if (!uploaded) {
                throw (lastError ?: IOException("123 Pan upload part $partNum failed"))
            }
        }

        val completeBody = JSONObject(common.toString())
            .put("fileId", fileId.toLongOrNull() ?: 0L)
            .put("fileSize", fileSize)
            .put("isMultipart", count > 1L)
            .toString()
        postAuth(FILE_UPLOAD_COMPLETE_V2_URL, "/b/api/file/upload_complete/v2", completeBody, credentials)
    }

    fun decodeDownloadUrl(downloadUrl: String): String? {
        val trimmed = downloadUrl.trim()
        if (!trimmed.contains("://")) {
            return runCatching {
                String(Base64.getDecoder().decode(trimmed), StandardCharsets.UTF_8)
                    .takeIf { it.startsWith("http", ignoreCase = true) }
            }.getOrNull()
        }
        val idx = trimmed.indexOf("params=")
        if (idx < 0) return null
        val params = trimmed.substring(idx + "params=".length).substringBefore("&")
        return runCatching {
            val normalized = params.replace('-', '+').replace('_', '/')
            val padded = when (normalized.length % 4) {
                2 -> "$normalized=="
                3 -> "$normalized="
                else -> normalized
            }
            String(Base64.getDecoder().decode(padded), StandardCharsets.UTF_8)
        }.getOrNull()
    }

    private fun followRedirectUrl(initialUrl: String): String {
        var current = initialUrl
        repeat(5) {
            val next = probeJsonRedirect(current) ?: return current
            current = next
        }
        return current
    }

    private fun probeJsonRedirect(url: String): String? = runCatching {
        val req = Request.Builder()
            .url(url)
            .header("Referer", DOWNLOAD_REFERER)
            .header("User-Agent", DART_UA)
            .get()
            .build()
        httpClient.newCall(req).execute().use { resp ->
            val len = resp.header("Content-Length")?.toLongOrNull() ?: -1L
            if (len in 0..8192) {
                val body = resp.body?.string().orEmpty()
                if (body.trimStart().startsWith("{")) {
                    JSONObject(body).optJSONObject("data")
                        ?.optString("redirect_url")
                        ?.takeIf { it.isNotBlank() }
                } else {
                    null
                }
            } else {
                null
            }
        }
    }.getOrNull()

    private fun decodeMeta(extraMeta: String): Triple<String, String, String> {
        val parts = extraMeta.split('|')
        return Triple(
            parts.getOrElse(0) { "" },
            parts.getOrElse(1) { "" },
            parts.getOrElse(2) { "" }
        )
    }

    private fun getAuth(url: String, path: String, credentials: CloudCredentials): JSONObject {
        val (ak, av) = makeSign(path)
        val token = normalizeBearerToken(credentials.token)
        val uuid = credentials.deviceId.ifBlank { DEFAULT_LOGIN_UUID }
        val req = Request.Builder()
            .url(url)
            .header("platform", PLATFORM_WEB)
            .header("app-version", APP_VERSION_WEB)
            .header("authorization", "Bearer $token")
            .header("loginuuid", uuid)
            .header("auth-key", ak)
            .header("auth-value", av)
            .header("User-Agent", WEB_UA)
            .header("Accept", "application/json, text/plain, */*")
            .get()
            .build()
        return executeAndCheck(req)
    }

    private fun postAuth(
        url: String,
        path: String,
        body: String,
        credentials: CloudCredentials
    ): JSONObject {
        val (ak, av) = makeSign(path)
        val token = normalizeBearerToken(credentials.token)
        val uuid = credentials.deviceId.ifBlank { DEFAULT_LOGIN_UUID }
        val req = Request.Builder()
            .url(url)
            .header("platform", PLATFORM_WEB)
            .header("app-version", APP_VERSION_WEB)
            .header("authorization", "Bearer $token")
            .header("loginuuid", uuid)
            .header("auth-key", ak)
            .header("auth-value", av)
            .header("User-Agent", WEB_UA)
            .post(body.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        return executeAndCheck(req)
    }

    private fun executeAndCheck(req: Request): JSONObject {
        httpClient.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (body.isBlank()) {
                throw IOException("123 Pan HTTP ${resp.code}: empty response")
            }
            val json = JSONObject(body)
            val code = json.optInt("code", -1)
            if (code != 0) {
                val msg = json.optString("message").ifBlank { "123 Pan error" }
                throw IOException("$msg (code=$code)")
            }
            return json
        }
    }

    companion object {
        private const val API_BASE = "https://yun.123pan.cn"
        private const val SIGN_IN_URL = "https://user.123pan.cn/api/user/sign_in"
        private const val SIGN_IN_ORIGIN = "https://user.123pan.cn"
        private const val SIGN_IN_REFERER = "https://user.123pan.cn/"
        private const val USER_INFO_URL = "$API_BASE/b/api/user/info"
        private const val FILE_LIST_URL = "$API_BASE/b/api/file/list/new"
        private const val FILE_DOWNLOAD_INFO_URL = "$API_BASE/api/file/download_info"
        private const val FILE_TRASH_URL = "$API_BASE/b/api/file/trash"
        private const val FILE_RENAME_URL = "$API_BASE/b/api/file/rename"
        private const val FILE_MOD_PID_URL = "$API_BASE/b/api/file/mod_pid"
        private const val FILE_UPLOAD_REQUEST_URL = "$API_BASE/b/api/file/upload_request"
        private const val FILE_S3_UPLOAD_AUTH_URL = "$API_BASE/b/api/file/s3_upload_object/auth"
        private const val FILE_S3_REPARE_PARTS_URL = "$API_BASE/b/api/file/s3_repare_upload_parts_batch"
        private const val FILE_UPLOAD_COMPLETE_URL = "$API_BASE/b/api/file/upload_complete"
        private const val FILE_UPLOAD_COMPLETE_V2_URL = "$API_BASE/b/api/file/upload_complete/v2"

        private const val PLATFORM_WEB = "web"
        private const val APP_VERSION_WEB = "3"
        private const val APP_VERSION_SIGN_IN = "132"
        private const val SIGN_TABLE = "adefghlmyijnopkqrstubcvwsz"
        private const val SIGN_OFFSET_SECONDS = 57600L
        private const val DOWNLOAD_REFERER = "https://yun.123pan.cn/"
        private const val WEB_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/127.0.0.0 Safari/537.36"
        private const val DART_UA = "Dart/3.12 (dart:io)"
        private const val DEFAULT_LOGIN_UUID = "0123456789abcdef0123456789abcdef"
        private val JSON_MEDIA_TYPE = "application/json; charset=UTF-8".toMediaType()
        private val SPACE_DATE_TIME_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

        internal fun parseTime(raw: String): Instant {
            val s = raw.trim()
            if (s.isEmpty()) return Instant.EPOCH
            return runCatching { OffsetDateTime.parse(s).toInstant() }.getOrNull()
                ?: runCatching { Instant.parse(s) }.getOrNull()
                ?: runCatching {
                    LocalDateTime.parse(s, SPACE_DATE_TIME_FORMATTER)
                        .atZone(ZoneId.systemDefault())
                        .toInstant()
                }.getOrNull()
                ?: Instant.EPOCH
        }

        fun newLoginUuid(): String {
            val rnd = ThreadLocalRandom.current()
            return buildString(32) {
                repeat(32) { append("0123456789abcdef"[rnd.nextInt(16)]) }
            }
        }

        fun normalizeBearerToken(raw: String): String {
            var trimmed = raw.trim()
            if (trimmed.length >= 2 &&
                ((trimmed.startsWith("\"") && trimmed.endsWith("\"")) ||
                    (trimmed.startsWith("'") && trimmed.endsWith("'")))
            ) {
                trimmed = trimmed.substring(1, trimmed.length - 1).trim()
            }
            if (trimmed.startsWith("Bearer ", ignoreCase = true)) {
                trimmed = trimmed.substring(7).trim()
            }
            return trimmed
        }
    }
}
