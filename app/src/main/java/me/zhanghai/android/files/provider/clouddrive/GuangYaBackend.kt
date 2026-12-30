/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.provider.clouddrive

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.URLEncoder
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.ThreadLocalRandom

internal class GuangYaBackend(
    private val httpClient: OkHttpClient,
    private val onCredentialsUpdated: (CloudDriveAuthority, CloudCredentials) -> Unit
) : CloudDriveBackend {
    override val driveType: CloudDriveType = CloudDriveType.GUANGYA

    @Throws(IOException::class)
    fun signIn(username: String, password: String): CloudCredentials {
        val deviceId = newDeviceId()
        val deviceSign = newDeviceSign(deviceId)
        val normalized = normalizeAccount(username)
        val meta = when {
            normalized.startsWith("+") -> JSONObject().put("phone_number", normalized)
            normalized.contains("@") -> JSONObject().put("email", normalized)
            else -> JSONObject().put("username", normalized)
        }
        var captchaToken = initCaptcha(deviceId, deviceSign, meta, "POST:/v1/auth/signin")
        repeat(3) { attempt ->
            val body = JSONObject()
                .put("client_id", CLIENT_ID)
                .put("username", normalized)
                .put("password", password)
                .toString()
            val currentCaptcha = captchaToken
            val req = accountRequest(SIGNIN_URL, body, deviceId, deviceSign)
                .apply { if (!currentCaptcha.isNullOrBlank()) header("X-Captcha-Token", currentCaptcha) }
                .build()
            val json = executeRawJson(req)
            val code = json.optString("code")
            val error = json.optString("error")
            if (code == "captcha_required" || error == "captcha_required" ||
                code == "captcha_invalid" || error == "captcha_invalid"
            ) {
                if (attempt >= 2) throw IOException("GuangYa login captcha verification failed")
                captchaToken = initCaptcha(deviceId, deviceSign, meta, "POST:/v1/auth/signin")
                return@repeat
            }
            if (!isSuccess(json)) {
                val msg = firstNonBlank(
                    json.optString("msg"),
                    json.optString("message"),
                    json.optString("error_description")
                ).ifBlank { "GuangYa login failed ($code/$error)" }
                throw IOException(msg)
            }
            val data = json.optJSONObject("data") ?: json
            val accessToken = data.optString("access_token")
            val refreshToken = data.optString("refresh_token")
            if (accessToken.isBlank()) throw IOException("GuangYa login missing access_token")
            return CloudCredentials(
                token = accessToken,
                refreshToken = refreshToken,
                deviceId = deviceId,
                deviceSign = deviceSign
            )
        }
        throw IOException("GuangYa login failed")
    }

    override fun verifyAccount(credentials: CloudCredentials): Pair<CloudAccountInfo, CloudCredentials> {
        val cleanToken = Pan123Backend.normalizeBearerToken(credentials.token)
        if (cleanToken.isBlank()) throw IOException("GuangYa token is empty")
        val deviceId = credentials.deviceId.ifBlank { newDeviceId() }
        val deviceSign = credentials.deviceSign.ifBlank { newDeviceSign(deviceId) }
        val updated = credentials.copy(token = cleanToken, deviceId = deviceId, deviceSign = deviceSign)

        val userInfo = runCatching {
            val req = accountRequest(USER_ME_URL, null, deviceId, deviceSign, cleanToken).build()
            val json = executeRawJson(req)
            if (isSuccess(json)) {
                val node = json.optJSONObject("data") ?: json
                val user = node.optJSONObject("user") ?: node
                val uid = firstNonBlank(user.optString("user_id"), user.optString("id"), user.optString("uid"))
                val name = firstNonBlank(
                    user.optString("nick_name"),
                    user.optString("nickname"),
                    user.optString("name"),
                    user.optString("phone_number")
                )
                if (uid.isNotBlank() || name.isNotBlank()) {
                    CloudAccountInfo(name.ifBlank { uid }, uid.ifBlank { name })
                } else {
                    null
                }
            } else {
                null
            }
        }.getOrNull()

        if (userInfo != null) {
            return userInfo to updated
        }

        // Imported token without matching deviceSign may fail /user/me; validate against business API
        listDirectory(CloudDriveAuthority(driveType, "verify"), updated, driveType.rootId)
        val fallbackId = Integer.toHexString(cleanToken.hashCode())
        return CloudAccountInfo("GuangYa-$fallbackId", fallbackId) to updated
    }

    override fun fetchQuota(authority: CloudDriveAuthority, credentials: CloudCredentials): CloudQuotaInfo? {
        val json = executeBusiness(authority, credentials, GET_ASSETS_URL, "{}")
        val data = dataOf(json) ?: return null
        val candidates = listOfNotNull(
            data,
            data.optJSONObject("space"),
            data.optJSONObject("asset"),
            data.optJSONObject("assets"),
            data.optJSONObject("capacity")
        )
        fun extractLong(keys: List<String>, minValue: Long): Long? {
            for (obj in candidates) {
                for (key in keys) {
                    val strVal = obj.optString(key).toLongOrNull()
                    if (strVal != null && strVal >= minValue) return strVal
                    if (obj.has(key)) {
                        val numVal = obj.optLong(key, -1L)
                        if (numVal >= minValue) return numVal
                    }
                }
            }
            return null
        }
        val total = extractLong(listOf("totalSpaceSize", "total", "totalSpace", "total_size"), 1L)
        val used = extractLong(listOf("usedSpaceSize", "used", "usedSpace", "used_size"), 0L)
            ?: if (total != null) 0L else null
        if (total == null && used == null) return null
        return CloudQuotaInfo(totalBytes = total, usedBytes = used)
    }

    override fun listDirectory(
        authority: CloudDriveAuthority,
        credentials: CloudCredentials,
        parentId: String
    ): List<CloudNode> {
        val result = mutableListOf<CloudNode>()
        val seen = HashSet<String>()
        var page = 0
        while (page < 1000) {
            val body = JSONObject()
                .put("parentId", parentId)
                .put("pageSize", PAGE_SIZE)
                .put("orderBy", 0)
                .put("sortType", 0)
                .put("page", page)
                .toString()
            val json = executeBusiness(authority, credentials, FILE_LIST_URL, body)
            val data = dataOf(json) ?: break
            val arr = data.optJSONArray("list")
                ?: data.optJSONArray("items")
                ?: data.optJSONArray("files")
                ?: data.optJSONArray("records")
                ?: data.optJSONArray("content")
                ?: break
            if (arr.length() == 0) break
            var added = 0
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val fid = firstNonBlank(
                    item.optString("fileId"),
                    item.optString("file_id"),
                    item.optString("id"),
                    item.optString("resId")
                )
                if (fid.isBlank() || !seen.add(fid)) continue
                added++
                val name = firstNonBlank(
                    item.optString("fileName"),
                    item.optString("name"),
                    item.optString("filename"),
                    item.optString("dirName"),
                    item.optString("title")
                )
                val size = firstNonBlank(
                    item.optString("fileSize"),
                    item.optString("size"),
                    item.optString("file_size")
                ).toLongOrNull() ?: 0L
                val resType = item.optString("resType")
                val isDir = when (resType) {
                    "2" -> true
                    "1" -> false
                    else -> item.optBoolean("isDir") || item.optBoolean("dir") ||
                        item.optBoolean("isFolder") || item.optString("dirName").isNotBlank()
                }
                val modified = extractModifiedInstant(item)
                val md5Raw = firstNonBlank(
                    item.optString("md5"),
                    item.optString("fileMd5"),
                    item.optString("file_md5")
                )
                result += CloudNode(
                    id = fid,
                    name = name,
                    isDirectory = isDir,
                    size = size,
                    lastModified = modified,
                    parentId = parentId,
                    contentMd5 = if (isDir) null else normalizeMd5(md5Raw)
                )
            }
            if (added == 0) break
            val total = data.optString("total").toLongOrNull() ?: data.optLong("total", 0L)
            if (total > 0L && result.size >= total) break
            if (total <= 0L && arr.length() < PAGE_SIZE) break
            page++
        }
        return result
    }

    override fun createDirectory(
        authority: CloudDriveAuthority,
        credentials: CloudCredentials,
        parentId: String,
        name: String
    ): CloudNode {
        val body = JSONObject()
            .put("parentId", parentId)
            .put("dirName", name)
            .put("failIfNameExist", true)
            .toString()
        val json = executeBusiness(authority, credentials, CREATE_DIR_URL, body)
        val data = dataOf(json) ?: throw IOException("GuangYa create_dir missing data")
        val id = firstNonBlank(data.optString("fileId"), data.optString("id"))
        if (id.isBlank()) throw IOException("GuangYa create_dir missing fileId")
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
        val body = JSONObject().put("fileIds", JSONArray().put(node.id)).toString()
        val json = executeBusiness(authority, credentials, DELETE_FILE_URL, body)
        val taskId = dataOf(json)?.optString("taskId").orEmpty()
        if (taskId.isNotBlank()) waitTask(authority, credentials, taskId)
    }

    override fun rename(
        authority: CloudDriveAuthority,
        credentials: CloudCredentials,
        node: CloudNode,
        newName: String
    ) {
        val body = JSONObject()
            .put("fileId", node.id)
            .put("newName", newName)
            .toString()
        val json = executeBusiness(authority, credentials, RENAME_URL, body)
        val taskId = dataOf(json)?.optString("taskId").orEmpty()
        if (taskId.isNotBlank()) waitTask(authority, credentials, taskId)
    }

    override fun move(
        authority: CloudDriveAuthority,
        credentials: CloudCredentials,
        node: CloudNode,
        targetParentId: String
    ) {
        val body = JSONObject()
            .put("fileIds", JSONArray().put(node.id))
            .put("parentId", targetParentId)
            .toString()
        val json = executeBusiness(authority, credentials, MOVE_FILE_URL, body)
        val taskId = dataOf(json)?.optString("taskId").orEmpty()
        if (taskId.isNotBlank()) waitTask(authority, credentials, taskId)
    }

    override fun getDownloadSpec(
        authority: CloudDriveAuthority,
        credentials: CloudCredentials,
        node: CloudNode
    ): CloudDownloadSpec {
        val body = JSONObject().put("fileId", node.id).toString()
        val json = executeBusiness(authority, credentials, RES_DOWNLOAD_URL, body)
        val data = dataOf(json) ?: throw IOException("GuangYa download missing data")
        val url = firstNonBlank(
            data.optString("signedURL"),
            data.optString("signedUrl"),
            data.optString("downloadUrl"),
            data.optString("download_url"),
            data.optString("url"),
            data.optString("cdnUrl")
        )
        if (url.isBlank()) throw IOException("GuangYa download URL is blank")
        val size = data.optString("size").toLongOrNull() ?: node.size
        return CloudDownloadSpec(
            url = url,
            headers = mapOf(
                "Referer" to DOWNLOAD_REFERER,
                "User-Agent" to WEB_UA
            ),
            size = size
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
        val md5 = CloudDriveUploadHelpers.md5Hex(localFile)
        val body = JSONObject()
            .put("capacity", 2)
            .put("name", fileName)
            .put("parentId", parentId)
            .put("res", JSONObject().put("fileSize", localFile.length()).put("md5", md5))
            .toString()
        val json = executeBusiness(
            authority = authority,
            credentials = credentials,
            url = UPLOAD_TOKEN_URL,
            body = body,
            extraAllowedCodes = setOf("156")
        )
        val code = json.optString("code")
        val data = dataOf(json) ?: throw IOException("GuangYa upload token missing data")
        val taskId = data.optString("taskId").takeIf { it.isNotBlank() }
            ?: throw IOException("GuangYa upload missing taskId")

        if (code != "156") {
            fun field(key: String): String = data.optString(key).ifBlank {
                data.optJSONObject("creds")?.optString(key).orEmpty()
            }
            CloudDriveUploadHelpers.uploadOssMultipart(
                httpClient = httpClient,
                endpoint = data.optString("fullEndPoint").ifBlank { data.optString("endPoint") },
                bucket = data.optString("bucketName"),
                objectKey = data.optString("objectPath"),
                accessKey = field("accessKeyID").ifBlank { field("accessKeyId") },
                secretKey = field("secretAccessKey"),
                securityToken = field("sessionToken"),
                localFile = localFile,
                onProgress = onProgress
            )
        }

        val taskBody = JSONObject().put("taskId", taskId).toString()
        repeat(180) {
            val status = executeBusiness(
                authority = authority,
                credentials = credentials,
                url = UPLOAD_TASK_INFO_URL,
                body = taskBody,
                extraAllowedCodes = UPLOAD_PENDING_CODES
            )
            val fileId = dataOf(status)?.optString("fileId").orEmpty()
            if (fileId.isNotBlank()) return
            Thread.sleep(1000L)
        }
        throw IOException("GuangYa upload verification timed out")
    }

    private fun waitTask(authority: CloudDriveAuthority, credentials: CloudCredentials, taskId: String) {
        Thread.sleep(750L)
        val body = JSONObject().put("taskId", taskId).toString()
        repeat(80) {
            val json = executeBusiness(authority, credentials, TASK_STATUS_URL, body)
            val data = dataOf(json)
            if (data != null) {
                val status = data.optInt("status", 0)
                val detail = data.optJSONObject("detail")
                val detailCode = detail?.optInt("code", 0) ?: 0
                if (status == 2 && detailCode == 0) return
                if (status == 3 || (status == 2 && detailCode != 0)) {
                    val msg = detail?.optString("msg").orEmpty().ifBlank { "GuangYa task failed" }
                    throw IOException(msg)
                }
            }
            Thread.sleep(750L)
        }
        throw IOException("GuangYa task timed out")
    }

    private fun initCaptcha(
        deviceId: String,
        deviceSign: String,
        meta: JSONObject,
        action: String
    ): String? {
        val body = JSONObject()
            .put("client_id", CLIENT_ID)
            .put("action", action)
            .put("meta", meta)
            .toString()
        val req = accountRequest(CAPTCHA_INIT_URL, body, deviceId, deviceSign).build()
        val json = executeRawJson(req)
        val data = json.optJSONObject("data") ?: json
        return data.optString("captcha_token").takeIf { it.isNotBlank() }
    }

    private fun refreshAccessToken(credentials: CloudCredentials): CloudCredentials? {
        if (credentials.refreshToken.isBlank()) return null
        val deviceId = credentials.deviceId.ifBlank { newDeviceId() }
        val deviceSign = credentials.deviceSign.ifBlank { newDeviceSign(deviceId) }
        val body = JSONObject()
            .put("client_id", CLIENT_ID)
            .put("grant_type", "refresh_token")
            .put("refresh_token", credentials.refreshToken)
            .toString()
        val req = accountRequest(AUTH_TOKEN_URL, body, deviceId, deviceSign)
            .header("X-Action", "401")
            .build()
        return runCatching {
            val json = executeRawJson(req)
            if (!isSuccess(json)) return null
            val data = json.optJSONObject("data") ?: json
            val newAccess = data.optString("access_token").takeIf { it.isNotBlank() } ?: return null
            val newRefresh = data.optString("refresh_token").ifBlank { credentials.refreshToken }
            credentials.copy(
                token = newAccess,
                refreshToken = newRefresh,
                deviceId = deviceId,
                deviceSign = deviceSign
            )
        }.getOrNull()
    }

    private fun executeBusiness(
        authority: CloudDriveAuthority,
        credentials: CloudCredentials,
        url: String,
        body: String,
        extraAllowedCodes: Set<String> = emptySet()
    ): JSONObject {
        var activeCreds = credentials
        for (attempt in 0..1) {
            val did = activeCreds.deviceId.ifBlank { DEFAULT_DEVICE_ID }
            val req = Request.Builder()
                .url(url)
                .header("Accept", "application/json, text/plain, */*")
                .header("Content-Type", "application/json")
                .header("User-Agent", WEB_UA)
                .header("Origin", WEB_SITE)
                .header("Referer", DOWNLOAD_REFERER)
                .header("dt", "4")
                .header("traceparent", newTraceparent())
                .header("did", did)
                .header("Authorization", "Bearer ${Pan123Backend.normalizeBearerToken(activeCreds.token)}")
                .post(body.toRequestBody(JSON_MEDIA_TYPE))
                .build()
            val (httpCode, text) = httpClient.newCall(req).execute().use { resp ->
                resp.code to resp.body?.string().orEmpty()
            }
            if ((httpCode == 401 || text.contains("unauthorized", ignoreCase = true)) && attempt == 0) {
                val refreshed = refreshAccessToken(activeCreds)
                if (refreshed != null) {
                    activeCreds = refreshed
                    onCredentialsUpdated(authority, refreshed)
                    continue
                }
            }
            if (text.isBlank()) throw IOException("GuangYa HTTP $httpCode: empty response")
            val json = JSONObject(text)
            val code = json.optString("code")
            if (isSuccess(json) || code in extraAllowedCodes) {
                return json
            }
            val msg = firstNonBlank(json.optString("msg"), json.optString("message"))
                .ifBlank { "GuangYa error (code=$code)" }
            throw IOException(msg)
        }
        throw IOException("GuangYa request failed")
    }

    private fun accountRequest(
        url: String,
        body: String?,
        deviceId: String,
        deviceSign: String,
        token: String? = null
    ): Request.Builder {
        val headerDeviceId = deviceIdFromSign(deviceSign, deviceId)
        val builder = Request.Builder()
            .url(url)
            .header("X-Client-Id", CLIENT_ID)
            .header("X-Client-Version", "0.0.1")
            .header("X-Device-Id", URLEncoder.encode(headerDeviceId, "UTF-8"))
            .header("X-Device-Model", "chrome%2F131.0.0.0")
            .header("X-Device-Name", "PC-Chrome")
            .header("X-Device-Sign", URLEncoder.encode(deviceSign, "UTF-8"))
            .header("X-Os-Version", "Win32")
            .header("X-Platform-Version", "1")
            .header("X-Protocol-Version", "301")
            .header("X-Sdk-Version", "9.1.3")
            .header("Accept", "application/json, text/plain, */*")
            .header("Origin", WEB_SITE)
            .header("Referer", DOWNLOAD_REFERER)
            .header("Accept-Language", "zh-CN")
            .header("User-Agent", WEB_UA)
        if (!token.isNullOrBlank()) {
            builder.header("Authorization", "Bearer $token")
        }
        return if (body == null) {
            builder.get()
        } else {
            builder.post(body.toRequestBody(JSON_MEDIA_TYPE))
        }
    }

    private fun executeRawJson(req: Request): JSONObject {
        httpClient.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (body.isBlank()) throw IOException("GuangYa HTTP ${resp.code}: empty response")
            return JSONObject(body)
        }
    }

    private fun isSuccess(json: JSONObject): Boolean {
        if (!json.optBoolean("success", true)) return false
        if (json.optString("error").isNotBlank()) return false
        val code = json.optString("code")
        return code.isBlank() || code == "0"
    }

    private fun dataOf(json: JSONObject): JSONObject? =
        json.optJSONObject("data") ?: json.takeIf { it.length() > 0 }

    private fun firstNonBlank(vararg values: String): String =
        values.firstOrNull { it.isNotBlank() }?.trim().orEmpty()

    companion object {
        private const val CLIENT_ID = "aMe-8VSlkrbQXpUR"
        private const val API_BASE = "https://api.guangyapan.com"
        private const val ACCOUNT_BASE = "https://account.guangyapan.com"
        private const val WEB_SITE = "https://www.guangyapan.com"
        private const val DOWNLOAD_REFERER = "$WEB_SITE/"
        private const val WEB_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        private const val AUTH_TOKEN_URL = "$ACCOUNT_BASE/v1/auth/token"
        private const val USER_ME_URL = "$ACCOUNT_BASE/v1/user/me"
        private const val CAPTCHA_INIT_URL = "$ACCOUNT_BASE/v1/shield/captcha/init"
        private const val SIGNIN_URL = "$ACCOUNT_BASE/v1/auth/signin"

        private const val GET_ASSETS_URL = "$API_BASE/assets/v1/get_assets"
        private const val FILE_LIST_URL = "$API_BASE/userres/v1/file/get_file_list"
        private const val CREATE_DIR_URL = "$API_BASE/userres/v1/file/create_dir"
        private const val RENAME_URL = "$API_BASE/userres/v1/file/rename"
        private const val MOVE_FILE_URL = "$API_BASE/userres/v1/file/move_file"
        private const val DELETE_FILE_URL = "$API_BASE/userres/v1/file/delete_file"
        private const val RES_DOWNLOAD_URL = "$API_BASE/userres/v1/get_res_download_url"
        private const val UPLOAD_TOKEN_URL = "$API_BASE/nd.bizuserres.s/v1/get_res_center_token"
        private const val UPLOAD_TASK_INFO_URL = "$API_BASE/nd.bizuserres.s/v1/file/get_info_by_task_id"
        private const val TASK_STATUS_URL = "$API_BASE/userres/v1/get_task_status"

        private const val PAGE_SIZE = 100
        private const val DEFAULT_DEVICE_ID = "0123456789abcdef0123456789abcdef"
        private val UPLOAD_PENDING_CODES = setOf("145", "146", "147", "155", "163")
        private val JSON_MEDIA_TYPE = "application/json; charset=UTF-8".toMediaType()
        private val SPACE_DATE_TIME_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
        private val TIME_FIELD_KEYS = listOf(
            "utime",
            "updateTime",
            "updatedAt",
            "updateAt",
            "updated_at",
            "update_time",
            "modifyTime",
            "modifiedTime",
            "mtime",
            "ctime",
            "createTime",
            "createdAt",
            "createAt",
            "created_at",
            "create_time"
        )

        internal fun extractModifiedInstant(item: JSONObject): Instant {
            val candidates = listOfNotNull(
                item,
                item.optJSONObject("res"),
                item.optJSONObject("fileInfo")
            )
            for (obj in candidates) {
                for (key in TIME_FIELD_KEYS) {
                    if (obj.isNull(key)) continue
                    val raw = obj.opt(key)?.toString()?.trim().orEmpty()
                    val parsed = parseInstantOrNull(raw)
                    if (parsed != null && parsed.isAfter(Instant.EPOCH)) {
                        return parsed
                    }
                }
            }
            return Instant.EPOCH
        }

        internal fun parseInstantOrNull(raw: String): Instant? {
            val s = raw.trim()
            if (s.isBlank() || s.equals("null", ignoreCase = true)) return null
            val num = s.toLongOrNull() ?: s.toDoubleOrNull()?.toLong()
            if (num != null) {
                if (num <= 0L) return null
                return if (num > 10_000_000_000L) {
                    Instant.ofEpochMilli(num)
                } else {
                    Instant.ofEpochSecond(num)
                }
            }
            return runCatching { Instant.parse(s) }.getOrNull()
                ?: runCatching { OffsetDateTime.parse(s).toInstant() }.getOrNull()
                ?: runCatching {
                    LocalDateTime.parse(s, SPACE_DATE_TIME_FORMATTER)
                        .atZone(ZoneId.systemDefault())
                        .toInstant()
                }.getOrNull()
                ?: runCatching {
                    LocalDateTime.parse(s)
                        .atZone(ZoneId.systemDefault())
                        .toInstant()
                }.getOrNull()
        }

        fun newDeviceId(): String {
            val rnd = ThreadLocalRandom.current()
            return buildString(32) {
                repeat(32) { append("0123456789abcdef"[rnd.nextInt(16)]) }
            }
        }

        fun newDeviceSign(deviceId: String): String {
            val rnd = ThreadLocalRandom.current()
            val tail = buildString(32) {
                repeat(32) { append("0123456789abcdef"[rnd.nextInt(16)]) }
            }
            return "wdi10.$deviceId$tail"
        }

        private fun deviceIdFromSign(deviceSign: String, fallback: String): String {
            val idx = deviceSign.indexOf('.')
            if (idx < 0) return fallback
            val rest = deviceSign.substring(idx + 1)
            return if (rest.length >= 32) rest.substring(0, 32) else fallback
        }

        private fun newTraceparent(): String {
            val rnd = ThreadLocalRandom.current()
            fun hex(n: Int) = buildString(n) { repeat(n) { append("0123456789abcdef"[rnd.nextInt(16)]) } }
            return "00-${hex(32)}-${hex(16)}-01"
        }

        fun normalizeAccount(raw: String): String {
            val s = raw.trim()
            if (s.isEmpty()) return s
            val digits = s.filter { it.isDigit() }
            return when {
                s.startsWith("+86") -> "+86 " + digits.removePrefix("86")
                s.length == 11 && s.all { it.isDigit() } -> "+86 $s"
                else -> s
            }
        }
    }
}
