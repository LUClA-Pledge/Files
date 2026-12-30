/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.provider.clouddrive

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.time.Instant

internal object QuarkUcCookieUtil {
    fun normalizeCookie(raw: String): String {
        var cleaned = raw.trim()
        if (cleaned.startsWith("Cookie:", ignoreCase = true)) {
            cleaned = cleaned.substring(7).trim()
        }
        if (cleaned.length >= 2 &&
            ((cleaned.startsWith("\"") && cleaned.endsWith("\"")) ||
                (cleaned.startsWith("'") && cleaned.endsWith("'")))
        ) {
            cleaned = cleaned.substring(1, cleaned.length - 1).trim()
        }
        return cleaned
            .replace("\r\n", "; ")
            .replace("\n", "; ")
            .replace("\r", "; ")
            .split(';')
            .map { it.trim() }
            .filter { it.contains('=') }
            .joinToString("; ")
    }

    fun mergeCookieStrings(vararg cookies: String): String {
        val map = LinkedHashMap<String, String>()
        for (raw in cookies) {
            val normalized = normalizeCookie(raw)
            if (normalized.isEmpty()) continue
            for (part in normalized.split(';')) {
                val eq = part.indexOf('=')
                if (eq > 0) {
                    val name = part.substring(0, eq).trim()
                    val value = part.substring(eq + 1).trim()
                    if (name.isNotEmpty() && value.isNotEmpty()) {
                        map[name] = value
                    }
                }
            }
        }
        return map.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    fun isValidCookie(cookie: String?): Boolean =
        !cookie.isNullOrBlank() && cookie.contains("__pus=")

    fun hasFullSession(cookie: String?): Boolean =
        !cookie.isNullOrBlank() && cookie.contains("__pus=") && cookie.contains("__puus=")

    fun withoutPuus(cookie: String): String =
        cookie.split(';')
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("__puus=") }
            .joinToString("; ")

    fun mergeFromSetCookies(original: String, setCookies: List<String>): String {
        if (setCookies.isEmpty()) return original
        val map = LinkedHashMap<String, String>()
        for (part in original.split(';')) {
            val trimmed = part.trim()
            val eq = trimmed.indexOf('=')
            if (eq > 0) {
                map[trimmed.substring(0, eq).trim()] = trimmed.substring(eq + 1).trim()
            }
        }
        for (header in setCookies) {
            val firstSegment = header.substringBefore(';').trim()
            val eq = firstSegment.indexOf('=')
            if (eq > 0) {
                val name = firstSegment.substring(0, eq).trim()
                val value = firstSegment.substring(eq + 1).trim()
                if (name.isNotEmpty()) {
                    if (value.isEmpty()) map.remove(name) else map[name] = value
                }
            }
        }
        return map.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }
}

internal class QuarkUcBackend(
    override val driveType: CloudDriveType,
    private val httpClient: OkHttpClient,
    private val onCookieUpdated: (CloudDriveAuthority, CloudCredentials, String) -> Unit
) : CloudDriveBackend {

    private data class Config(
        val apiBase: String,
        val product: String,
        val origin: String,
        val referer: String,
        val accountInfoUrl: String,
        val webUa: String,
        val apiUa: String,
        val downloadUrl: String,
        val label: String
    )

    private val http1Client: OkHttpClient by lazy {
        httpClient.newBuilder()
            .protocols(listOf(Protocol.HTTP_1_1))
            .build()
    }

    private val config: Config = when (driveType) {
        CloudDriveType.QUARK -> Config(
            apiBase = "https://drive-pc.quark.cn",
            product = "ucpro",
            origin = "https://pan.quark.cn",
            referer = "https://pan.quark.cn/",
            accountInfoUrl = "https://pan.quark.cn/account/info",
            webUa = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/130.0.0.0 Safari/537.36 QuarkPC/6.0.8.649",
            apiUa = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "quark-cloud-drive/2.5.20 Chrome/100.0.4896.160 Electron/18.3.5.12-a038f7b798 " +
                "Safari/537.36 Channel/pckk_other_ch",
            downloadUrl = "https://drive-pc.quark.cn/1/clouddrive/file/download?pr=ucpro&fr=pc&sys=win32&ve=3.23.2",
            label = "Quark"
        )
        CloudDriveType.UC -> Config(
            apiBase = "https://pc-api.uc.cn",
            product = "UCBrowser",
            origin = "https://drive.uc.cn",
            referer = "https://drive.uc.cn/",
            accountInfoUrl = "https://drive.uc.cn/account/info",
            webUa = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/120.0.0.0 Safari/537.36",
            apiUa = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "uc-cloud-drive/1.6.1 Chrome/100.0.4896.160 Electron/18.3.5.16-b62cf9c50d " +
                "Safari/537.36 Channel/ucpan_other_ch",
            downloadUrl = "https://pc-api.uc.cn/1/clouddrive/file/download?pr=UCBrowser&fr=pc&sys=win32&ve=1.6.1",
            label = "UC"
        )
        else -> throw IllegalArgumentException("Unsupported driveType for QuarkUcBackend: $driveType")
    }

    private fun apiUrl(path: String): String =
        "${config.apiBase}/1/clouddrive/$path?pr=${config.product}&fr=pc"

    override fun verifyAccount(credentials: CloudCredentials): Pair<CloudAccountInfo, CloudCredentials> {
        var cookie = QuarkUcCookieUtil.normalizeCookie(credentials.token)
        if (cookie.isBlank()) {
            throw IOException("${config.label} cookie is empty")
        }
        if (!QuarkUcCookieUtil.hasFullSession(cookie)) {
            cookie = refreshSession(cookie) ?: cookie
        }
        val req = Request.Builder()
            .url(config.accountInfoUrl)
            .header("Cookie", cookie)
            .header("User-Agent", config.webUa)
            .header("Referer", config.referer)
            .get()
            .build()
        val (mergedCookie, json) = httpClient.newCall(req).execute().use { resp ->
            val merged = QuarkUcCookieUtil.mergeFromSetCookies(cookie, resp.headers("Set-Cookie"))
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IOException("${config.label} account check failed (${resp.code})")
            }
            merged to JSONObject(body)
        }
        val data = json.optJSONObject("data")
        val nickname = data?.optString("nickname").orEmpty().ifBlank {
            data?.optString("mobilekps").orEmpty()
        }
        val uid = data?.optString("uid").orEmpty().ifBlank {
            data?.optString("open_id").orEmpty()
        }
        val finalCookie = if (!QuarkUcCookieUtil.hasFullSession(mergedCookie)) {
            refreshSession(mergedCookie) ?: mergedCookie
        } else {
            mergedCookie
        }
        if (nickname.isBlank() && uid.isBlank()) {
            // Fallback: verify with root directory listing
            val testCreds = credentials.copy(token = finalCookie)
            listDirectory(CloudDriveAuthority(driveType, "verify"), testCreds, driveType.rootId)
            val fallbackId = Integer.toHexString(finalCookie.hashCode())
            return CloudAccountInfo("${config.label}-$fallbackId", fallbackId) to testCreds
        }
        val accountId = uid.ifBlank { nickname }
        val display = nickname.ifBlank { accountId }
        return CloudAccountInfo(display, accountId) to credentials.copy(token = finalCookie)
    }

    override fun fetchQuota(authority: CloudDriveAuthority, credentials: CloudCredentials): CloudQuotaInfo? {
        val url = "${config.apiBase}/1/clouddrive/member?pr=${config.product}&fr=pc&fetch_subscribe=true&_ch=home"
        val json = executeJson(authority, credentials, "GET", url)
        val data = json.optJSONObject("data") ?: return null
        val total = data.optLong("total_capacity", -1L).takeIf { it > 0L }
        val used = data.optLong("use_capacity", -1L).takeIf { it >= 0L }
        if (total == null && used == null) return null
        return CloudQuotaInfo(totalBytes = total, usedBytes = used)
    }

    override fun listDirectory(
        authority: CloudDriveAuthority,
        credentials: CloudCredentials,
        parentId: String
    ): List<CloudNode> {
        val result = mutableListOf<CloudNode>()
        var page = 1
        while (page <= 100) {
            val url = buildString {
                append(apiUrl("file/sort"))
                if (driveType == CloudDriveType.QUARK) {
                    append("&uc_param_str=")
                }
                append("&pdir_fid=").append(URLEncoder.encode(parentId, "UTF-8"))
                append("&_page=").append(page)
                append("&_size=100")
                append("&_fetch_total=1")
                append("&_fetch_sub_dirs=0")
                append("&_sort=file_type%3Aasc%2Cupdated_at%3Adesc")
                if (driveType == CloudDriveType.QUARK) {
                    append("&fetch_all_file=1")
                    append("&fetch_risk_file_name=1")
                }
            }
            val json = executeJson(authority, credentials, "GET", url)
            val list = json.optJSONObject("data")?.optJSONArray("list") ?: break
            for (i in 0 until list.length()) {
                val item = list.optJSONObject(i) ?: continue
                val fid = item.optString("fid")
                if (fid.isBlank()) continue
                val name = item.optString("file_name").ifEmpty { item.optString("fname") }
                val updatedAt = item.optLong("updated_at", 0L)
                val modified = when {
                    updatedAt > 10_000_000_000L -> Instant.ofEpochMilli(updatedAt)
                    updatedAt > 0L -> Instant.ofEpochSecond(updatedAt)
                    else -> Instant.EPOCH
                }
                val isDir = item.optBoolean("dir", false)
                result += CloudNode(
                    id = fid,
                    name = name,
                    isDirectory = isDir,
                    size = item.optLong("size", 0L),
                    lastModified = modified,
                    parentId = item.optString("pdir_fid", parentId).ifEmpty { parentId },
                    contentMd5 = if (isDir) null else normalizeMd5(item.optString("md5"))
                )
            }
            if (list.length() < 100) break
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
            .put("pdir_fid", parentId)
            .put("file_name", name)
            .put("dir_path", "")
            .put("dir_init_lock", false)
            .toString()
        val json = executeJson(authority, credentials, "POST", apiUrl("file"), body)
        val fid = json.optJSONObject("data")?.optString("fid").orEmpty()
        if (fid.isBlank()) throw IOException("${config.label} create directory missing fid")
        return CloudNode(
            id = fid,
            name = name,
            isDirectory = true,
            size = 0L,
            lastModified = Instant.now(),
            parentId = parentId
        )
    }

    override fun delete(authority: CloudDriveAuthority, credentials: CloudCredentials, node: CloudNode) {
        val body = JSONObject()
            .put("action_type", 2)
            .put("filelist", JSONArray().put(node.id))
            .put("exclude_fids", JSONArray())
            .toString()
        val json = executeJson(authority, credentials, "POST", "${apiUrl("file/delete")}&uc_param_str=", body)
        val taskId = json.optJSONObject("data")?.optString("task_id").orEmpty()
        if (taskId.isNotBlank()) {
            pollTask(authority, credentials, taskId)
        }
    }

    override fun rename(
        authority: CloudDriveAuthority,
        credentials: CloudCredentials,
        node: CloudNode,
        newName: String
    ) {
        val body = JSONObject()
            .put("fid", node.id)
            .put("file_name", newName)
            .toString()
        executeJson(authority, credentials, "POST", "${apiUrl("file/rename")}&uc_param_str=", body)
    }

    override fun move(
        authority: CloudDriveAuthority,
        credentials: CloudCredentials,
        node: CloudNode,
        targetParentId: String
    ) {
        val body = JSONObject()
            .put("action_type", 1)
            .put("to_pdir_fid", targetParentId)
            .put("filelist", JSONArray().put(node.id))
            .put("exclude_fids", JSONArray())
            .toString()
        val json = executeJson(authority, credentials, "POST", "${apiUrl("file/move")}&uc_param_str=", body)
        val taskId = json.optJSONObject("data")?.optString("task_id").orEmpty()
        if (taskId.isNotBlank()) {
            pollTask(authority, credentials, taskId)
        }
    }

    override fun getDownloadSpec(
        authority: CloudDriveAuthority,
        credentials: CloudCredentials,
        node: CloudNode
    ): CloudDownloadSpec {
        val body = JSONObject().put("fids", JSONArray().put(node.id)).toString()
        val (json, latestCookie) = executeJsonWithCookie(
            authority,
            credentials,
            "POST",
            config.downloadUrl,
            body
        )
        val arr = json.optJSONArray("data")
            ?: throw IOException("${config.label} download link missing data")
        val item = arr.optJSONObject(0)
            ?: throw IOException("${config.label} download link empty")
        val url = item.optString("download_url").takeIf { it.isNotBlank() }
            ?: throw IOException("${config.label} download_url is blank")
        val size = item.optLong("size", node.size).takeIf { it > 0L } ?: node.size
        return CloudDownloadSpec(
            url = url,
            headers = mapOf(
                "Cookie" to latestCookie,
                "User-Agent" to config.apiUa,
                "Referer" to config.referer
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
        val fileSize = localFile.length()
        if (fileSize <= 0L) {
            throw IOException("${config.label} does not support uploading empty (0-byte) files")
        }
        val now = System.currentTimeMillis()
        val preBody = JSONObject()
            .put("ccp_hash_update", true)
            .put("dir_name", "")
            .put("file_name", fileName)
            .put("format_type", mimeType)
            .put("pdir_fid", parentId)
            .put("size", fileSize)
            .put("l_created_at", now)
            .put("l_updated_at", now)
            .put("same_path_reuse", false)
            .toString()
        val preJson = executeJson(authority, credentials, "POST", apiUrl("file/upload/pre"), preBody)
        val pre = preJson.optJSONObject("data")
            ?: throw IOException("${config.label} upload/pre missing data")
        val taskId = pre.optString("task_id").takeIf { it.isNotBlank() }
            ?: throw IOException("${config.label} upload/pre missing task_id")

        val hashBody = JSONObject()
            .put("md5", CloudDriveUploadHelpers.md5Hex(localFile))
            .put("sha1", CloudDriveUploadHelpers.sha1Hex(localFile))
            .put("task_id", taskId)
            .toString()
        val hashJson = executeJson(authority, credentials, "POST", apiUrl("file/update/hash"), hashBody)
        if (hashJson.optJSONObject("data")?.optBoolean("finish") == true) {
            return
        }

        val bucket = pre.optString("bucket")
        val objectKey = pre.optString("obj_key")
        val uploadId = pre.optString("upload_id")
        val uploadHost = runCatching { URI(pre.optString("upload_url")).host }.getOrNull().orEmpty()
        if (bucket.isBlank() || objectKey.isBlank() || uploadId.isBlank() || uploadHost.isBlank()) {
            throw IOException("${config.label} upload/pre missing OSS upload credentials")
        }
        val bucketHost = if (uploadHost.startsWith("$bucket.")) uploadHost else "$bucket.$uploadHost"
        val address = "https://$bucketHost/${CloudDriveUploadHelpers.encodeObjectPath(objectKey)}"
        val partSize = pre.optJSONObject("metadata")
            ?.optLong("part_size", DEFAULT_OSS_PART_SIZE)
            ?.takeIf { it > 0L }
            ?: DEFAULT_OSS_PART_SIZE

        fun authorizeOss(authMeta: String): String {
            val authBody = JSONObject()
                .put("auth_info", pre.opt("auth_info"))
                .put("auth_meta", authMeta)
                .put("task_id", taskId)
                .toString()
            val authJson = executeJson(authority, credentials, "POST", apiUrl("file/upload/auth"), authBody)
            return authJson.optJSONObject("data")?.optString("auth_key")
                ?.takeIf { it.isNotBlank() }
                ?: throw IOException("${config.label} upload/auth missing auth_key")
        }

        val partCount = maxOf(1L, (fileSize + partSize - 1L) / partSize)
        val etags = ArrayList<String>(partCount.toInt())
        val partMediaType = mimeType.toMediaTypeOrNull() ?: "application/octet-stream".toMediaType()
        val effectiveContentType = partMediaType.toString()
        val backoffMs = longArrayOf(500L, 1500L)
        for (index in 0 until partCount) {
            val partNum = index + 1
            val start = index * partSize
            val len = minOf(partSize, fileSize - start)
            val attemptTracker = CloudDriveUploadHelpers.newPartProgressTracker(onProgress)
            var partEtag: String? = null
            var lastError: IOException? = null
            for (attempt in 0..2) {
                val date = CloudDriveUploadHelpers.httpDateRfc1123()
                val authMeta = "PUT\n\n$effectiveContentType\n$date\n" +
                    "x-oss-date:$date\nx-oss-user-agent:$OSS_AGENT\n" +
                    "/$bucket/$objectKey?partNumber=$partNum&uploadId=$uploadId"
                val authKey = authorizeOss(authMeta)
                val putReq = Request.Builder()
                    .url("$address?partNumber=$partNum&uploadId=$uploadId")
                    .header("Authorization", authKey)
                    .header("Content-Type", effectiveContentType)
                    .header("Referer", config.referer)
                    .header("User-Agent", config.apiUa)
                    .header("x-oss-date", date)
                    .header("x-oss-user-agent", OSS_AGENT)
                    .put(
                        CloudDriveUploadHelpers.fileSliceRequestBody(
                            localFile, start, len, partMediaType, attemptTracker()
                        )
                    )
                    .build()
                try {
                    http1Client.newCall(putReq).execute().use { resp ->
                        if (resp.isSuccessful) {
                            partEtag = resp.header("ETag")?.takeIf { it.isNotBlank() }
                                ?: throw IOException("${config.label} OSS part $partNum missing ETag")
                            return@use
                        }
                        val err = IOException("${config.label} OSS part $partNum failed (${resp.code})")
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
                        throw IOException("${config.label} OSS upload interrupted", ie)
                    }
                }
            }
            etags.add(partEtag ?: throw (lastError ?: IOException("${config.label} OSS part $partNum failed")))
        }

        val xml = CloudDriveUploadHelpers.completeMultipartXml(etags)
        val xmlBytes = xml.toByteArray(StandardCharsets.UTF_8)
        val contentMd5 = CloudDriveUploadHelpers.md5Base64(xmlBytes)
        val callbackRaw = pre.opt("callback")?.toString()
            ?: throw IOException("${config.label} upload/pre missing callback")
        val callbackB64 = CloudDriveUploadHelpers.base64Encode(callbackRaw.toByteArray(StandardCharsets.UTF_8))
        val completeDate = CloudDriveUploadHelpers.httpDateRfc1123()
        val completeMeta = "POST\n$contentMd5\napplication/xml\n$completeDate\n" +
            "x-oss-callback:$callbackB64\nx-oss-date:$completeDate\nx-oss-user-agent:$OSS_AGENT\n" +
            "/$bucket/$objectKey?uploadId=$uploadId"
        val completeAuth = authorizeOss(completeMeta)
        val mergeReq = Request.Builder()
            .url("$address?uploadId=$uploadId")
            .header("Authorization", completeAuth)
            .header("Content-MD5", contentMd5)
            .header("Referer", config.referer)
            .header("User-Agent", config.apiUa)
            .header("x-oss-callback", callbackB64)
            .header("x-oss-date", completeDate)
            .header("x-oss-user-agent", OSS_AGENT)
            .post(xmlBytes.toRequestBody("application/xml".toMediaType()))
            .build()
        http1Client.newCall(mergeReq).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful || CloudDriveUploadHelpers.hasXmlError(body)) {
                throw IOException("${config.label} OSS merge failed (${resp.code})")
            }
        }

        val finishBody = JSONObject()
            .put("obj_key", objectKey)
            .put("task_id", taskId)
            .toString()
        executeJson(authority, credentials, "POST", apiUrl("file/upload/finish"), finishBody)
    }

    private fun pollTask(authority: CloudDriveAuthority, credentials: CloudCredentials, taskId: String) {
        val url = "${apiUrl("task")}&task_id=${URLEncoder.encode(taskId, "UTF-8")}&retry_index=0"
        repeat(20) {
            val json = runCatching { executeJson(authority, credentials, "GET", url) }.getOrNull()
            val data = json?.optJSONObject("data")
            if (data != null) {
                val finished = data.optLong("finished_at", 0L) > 0L ||
                    data.optInt("status", 0) == 2 ||
                    data.optInt("task_status", 0) == 2
                if (finished) return
            }
            Thread.sleep(500L)
        }
    }

    private fun refreshSession(cookie: String): String? {
        val req = Request.Builder()
            .url(apiUrl("config"))
            .header("Cookie", QuarkUcCookieUtil.withoutPuus(cookie))
            .header("User-Agent", config.webUa)
            .header("Referer", config.referer)
            .get()
            .build()
        return runCatching {
            httpClient.newCall(req).execute().use { resp ->
                val merged = QuarkUcCookieUtil.mergeFromSetCookies(cookie, resp.headers("Set-Cookie"))
                merged.takeIf { it != cookie }
            }
        }.getOrNull()
    }

    private fun executeJson(
        authority: CloudDriveAuthority,
        credentials: CloudCredentials,
        method: String,
        url: String,
        jsonBody: String? = null
    ): JSONObject = executeJsonWithCookie(authority, credentials, method, url, jsonBody).first

    private fun executeJsonWithCookie(
        authority: CloudDriveAuthority,
        credentials: CloudCredentials,
        method: String,
        url: String,
        jsonBody: String? = null
    ): Pair<JSONObject, String> {
        var currentCookie = QuarkUcCookieUtil.normalizeCookie(credentials.token)
        for (attempt in 0..1) {
            val req = Request.Builder()
                .url(url)
                .header("Cookie", currentCookie)
                .header("User-Agent", config.apiUa)
                .header("Origin", config.origin)
                .header("Referer", config.referer)
                .apply {
                    if (method == "GET") {
                        get()
                    } else {
                        val body = (jsonBody ?: "{}").toRequestBody("application/json; charset=UTF-8".toMediaType())
                        method(method, body)
                    }
                }
                .build()
            val (code, setCookies, bodyStr) = httpClient.newCall(req).execute().use { resp ->
                Triple(resp.code, resp.headers("Set-Cookie"), resp.body?.string().orEmpty())
            }
            val merged = QuarkUcCookieUtil.mergeFromSetCookies(currentCookie, setCookies)
            if (merged != currentCookie) {
                currentCookie = merged
                onCookieUpdated(authority, credentials, merged)
            }
            if (code == 401 && attempt == 0) {
                val refreshed = refreshSession(currentCookie)
                if (refreshed != null) {
                    currentCookie = refreshed
                    onCookieUpdated(authority, credentials, refreshed)
                    continue
                }
            }
            val json = runCatching { JSONObject(bodyStr) }.getOrElse {
                throw IOException("${config.label} HTTP $code: non-JSON response")
            }
            val status = json.optInt("status", 0)
            val errCode = json.optInt("code", 0)
            val statusOk = !json.has("status") || status in 200..299
            if (code in 200..299 && statusOk && errCode == 0) {
                return json to currentCookie
            }
            if ((code == 401 || status == 401 || errCode == 31001) && attempt == 0) {
                val refreshed = refreshSession(currentCookie)
                if (refreshed != null) {
                    currentCookie = refreshed
                    onCookieUpdated(authority, credentials, refreshed)
                    continue
                }
            }
            val msg = json.optString("message").ifBlank { "${config.label} error $errCode" }
            throw IOException(msg)
        }
        throw IOException("${config.label} request failed after retry")
    }

    private companion object {
        const val DEFAULT_OSS_PART_SIZE = 8L * 1024L * 1024L
        const val OSS_AGENT = "aliyun-sdk-js/6.6.1 Chrome 98.0.4758.80 on Windows 10 64-bit"
    }
}
