/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.provider.clouddrive

import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

internal class LanzouBackend(
    private val httpClient: OkHttpClient
) : CloudDriveBackend {
    override val driveType: CloudDriveType = CloudDriveType.LANZOU

    private data class LoginParams(
        val uid: String,
        val vei: String,
        val effectiveCookie: String
    )

    private val loginParamsCache = ConcurrentHashMap<String, LoginParams>()
    private val hostCookies = ConcurrentHashMap<String, ConcurrentHashMap<String, String>>()

    override fun verifyAccount(credentials: CloudCredentials): Pair<CloudAccountInfo, CloudCredentials> {
        val cookie = normalizeCookie(credentials.token)
        if (cookie.isBlank()) throw IOException("Lanzou Cookie is empty")
        val updated = credentials.copy(token = cookie)
        val resp = postDoupload(updated, mapOf("task" to "47", "folder_id" to "-1"))
        val zt = resp.optInt("zt", -1)
        if (zt != 1 && zt != 2) {
            throw IOException(resp.optString("info").ifBlank { "Lanzou Cookie invalid or expired (zt=$zt)" })
        }
        val uid = extractCookieValue(cookie, "ylogin").ifBlank {
            Integer.toHexString(cookie.hashCode())
        }
        val displayName = "Lanzou-$uid"
        return CloudAccountInfo(displayName, uid) to updated
    }

    override fun fetchQuota(authority: CloudDriveAuthority, credentials: CloudCredentials): CloudQuotaInfo? =
        null

    override fun listDirectory(
        authority: CloudDriveAuthority,
        credentials: CloudCredentials,
        parentId: String
    ): List<CloudNode> {
        val rawParentId = stripPrefix(parentId)
        val result = mutableListOf<CloudNode>()
        val seenIds = HashSet<String>()

        // Folders
        val folderJson = postDoupload(
            credentials,
            mapOf("task" to "47", "folder_id" to rawParentId)
        )
        val folders = folderJson.optJSONArray("text")
        if (folders != null) {
            for (i in 0 until folders.length()) {
                val item = folders.optJSONObject(i) ?: continue
                val id = item.optString("fol_id").ifBlank { item.optString("id") }
                val name = item.optString("name").ifBlank { item.optString("name_all") }
                if (id.isBlank() || name.isBlank() || !seenIds.add("d:$id")) continue
                result += CloudNode(
                    id = "d:$id",
                    name = name,
                    isDirectory = true,
                    size = 0L,
                    lastModified = parseLanzouTime(item.optString("time")),
                    parentId = parentId
                )
            }
        }

        // Files (paginated)
        var page = 1
        while (page <= 500) {
            val fileJson = postDoupload(
                credentials,
                mapOf("task" to "5", "folder_id" to rawParentId, "pg" to page.toString())
            )
            val files = fileJson.optJSONArray("text") ?: break
            if (files.length() == 0) break
            var added = 0
            for (i in 0 until files.length()) {
                val item = files.optJSONObject(i) ?: continue
                val id = item.optString("id")
                val name = item.optString("name_all").ifBlank { item.optString("name") }
                if (id.isBlank() || name.isBlank() || !seenIds.add("f:$id")) continue
                added++
                val size = parseHumanSize(item.optString("size"))
                result += CloudNode(
                    id = "f:$id",
                    name = name,
                    isDirectory = false,
                    size = size,
                    lastModified = parseLanzouTime(item.optString("time")),
                    parentId = parentId
                )
            }
            if (added == 0) break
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
        val rawParentId = stripPrefix(parentId)
        val json = postDoupload(
            credentials,
            mapOf(
                "task" to "2",
                "parent_id" to rawParentId,
                "folder_name" to name,
                "folder_description" to ""
            )
        )
        if (json.optInt("zt") != 1) {
            throw IOException(json.optString("info").ifBlank { "Lanzou create folder failed" })
        }
        val newId = json.optString("text").ifBlank {
            listDirectory(authority, credentials, rawParentId)
                .firstOrNull { it.isDirectory && it.name == name }
                ?.let { stripPrefix(it.id) }
                ?: throw IOException("Lanzou create folder missing id")
        }
        return CloudNode(
            id = "d:$newId",
            name = name,
            isDirectory = true,
            size = 0L,
            lastModified = Instant.now(),
            parentId = rawParentId
        )
    }

    override fun delete(authority: CloudDriveAuthority, credentials: CloudCredentials, node: CloudNode) {
        val rawId = stripPrefix(node.id)
        if (node.isDirectory) {
            val children = listDirectory(authority, credentials, rawId)
            for (child in children) {
                delete(authority, credentials, child)
            }
            val json = postDoupload(credentials, mapOf("task" to "3", "folder_id" to rawId))
            if (json.optInt("zt") != 1) {
                throw IOException(json.optString("info").ifBlank { "Lanzou delete folder failed" })
            }
        } else {
            val json = postDoupload(credentials, mapOf("task" to "6", "file_id" to rawId))
            if (json.optInt("zt") != 1) {
                throw IOException(json.optString("info").ifBlank { "Lanzou delete file failed" })
            }
        }
    }

    override fun rename(
        authority: CloudDriveAuthority,
        credentials: CloudCredentials,
        node: CloudNode,
        newName: String
    ) {
        val rawId = stripPrefix(node.id)
        val json = if (node.isDirectory) {
            postDoupload(
                credentials,
                mapOf(
                    "task" to "4",
                    "folder_id" to rawId,
                    "folder_name" to newName,
                    "folder_description" to ""
                )
            )
        } else {
            postDoupload(
                credentials,
                mapOf(
                    "task" to "46",
                    "file_id" to rawId,
                    "file_name" to newName,
                    "type" to "2"
                )
            )
        }
        if (json.optInt("zt") != 1) {
            throw IOException(json.optString("info").ifBlank { "Lanzou rename failed" })
        }
    }

    override fun move(
        authority: CloudDriveAuthority,
        credentials: CloudCredentials,
        node: CloudNode,
        targetParentId: String
    ) {
        if (node.isDirectory) {
            throw IOException("Lanzou does not support moving folders directly")
        }
        val rawId = stripPrefix(node.id)
        val rawTarget = stripPrefix(targetParentId)
        val json = postDoupload(
            credentials,
            mapOf("task" to "20", "file_id" to rawId, "folder_id" to rawTarget)
        )
        if (json.optInt("zt") != 1) {
            throw IOException(json.optString("info").ifBlank { "Lanzou move file failed" })
        }
    }

    override fun getDownloadSpec(
        authority: CloudDriveAuthority,
        credentials: CloudCredentials,
        node: CloudNode
    ): CloudDownloadSpec {
        val rawId = stripPrefix(node.id)
        val shareJson = postDoupload(credentials, mapOf("task" to "22", "file_id" to rawId))
        val info = shareJson.optJSONObject("info")
            ?: throw IOException("Lanzou share info missing")
        val domainRaw = info.optString("is_newd").trim()
        val domainBase = when {
            domainRaw.isBlank() -> "https://pan.lanzoui.com"
            domainRaw.contains("://") -> domainRaw
            else -> "https://$domainRaw"
        }.trimEnd('/')
        val shareId = info.optString("f_id").takeIf { it.isNotBlank() }
            ?: throw IOException("Lanzou share f_id missing")
        val sharePwd = info.optString("pwd")
        val shareUrl = if (shareId.contains("://")) shareId else "$domainBase/${shareId.trimStart('/')}"

        val (finalShareUrl, shareHtml) = getPageWithUrl(shareUrl, WEB_BASE)
        val effectiveOrigin = runCatching {
            val u = URI(finalShareUrl)
            "${u.scheme}://${u.host}"
        }.getOrDefault(domainBase)
        val iframeSrc = Regex("""<iframe[^>]+src=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
            .find(shareHtml)?.groupValues?.get(1)?.let { absolutizeUrl(effectiveOrigin, it) }
        val (ajaxReferer, ajaxPageHtml) = if (!iframeSrc.isNullOrBlank()) {
            val iframeHost = hostOf(iframeSrc)
            val shareHost = hostOf(finalShareUrl)
            if (iframeHost.isNotBlank() && !iframeHost.equals(shareHost, ignoreCase = true)) {
                throw IOException("Lanzou download iframe host mismatch: $iframeHost")
            }
            val (finalIframeUrl, iframeHtml) = getPageWithUrl(iframeSrc, finalShareUrl)
            finalIframeUrl to iframeHtml
        } else {
            finalShareUrl to shareHtml
        }

        val cleanedHtml = stripHtmlComments(ajaxPageHtml)
        val fileId = Regex("""(?:ajaxm|ajaxfile)\.php\?file=(\d+)""").find(cleanedHtml)?.groupValues?.get(1)
            ?: Regex("""file=(\d+)""").find(cleanedHtml)?.groupValues?.get(1)
            ?: shareId
        val passwordRequired = shareHtml.contains("请输入密码") ||
            shareHtml.contains("id=\"pwbox\"") ||
            shareHtml.contains("input_password") ||
            ajaxPageHtml.contains("function down_p(")
        val withPwd = passwordRequired && sharePwd.isNotBlank()
        val ajaxUrl = resolveAjaxUrl(cleanedHtml, effectiveOrigin, fileId, withPwd)

        val downData = dataObjects(cleanedHtml).lastOrNull {
            it["action"] == "downprocess" && !it["sign"].isNullOrBlank()
        }
        val sign = downData?.get("sign")
            ?: jsVar(cleanedHtml, "wp_sign")
            ?: jsVar(cleanedHtml, "sign")
            ?: inputValue(cleanedHtml, "sign")
            ?: throw IOException("Lanzou download sign missing")

        val formBuilder = FormBody.Builder()
            .add("action", "downprocess")
            .add("sign", sign)
        if (withPwd) {
            formBuilder.add("p", sharePwd)
            formBuilder.add("kd", "1")
        } else {
            val ajaxData = jsVar(cleanedHtml, "ajaxdata") ?: downData?.get("signs") ?: ""
            val key = downData?.get("websignkey")?.takeIf { it.isNotBlank() }
                ?: ajaxData.ifBlank { jsVar(cleanedHtml, "websignkey") ?: inputValue(cleanedHtml, "websignkey") ?: "" }
            if (ajaxData.isNotBlank()) formBuilder.add("signs", ajaxData)
            if (key.isNotBlank()) formBuilder.add("websignkey", key)
            val websign = downData?.get("websign") ?: jsVar(cleanedHtml, "websign") ?: ""
            if (websign.isNotBlank()) formBuilder.add("websign", websign)
            formBuilder.add("kd", "1")
            formBuilder.add("ves", "1")
        }
        val ajaxJson = postAjaxForm(ajaxUrl, formBuilder.build(), ajaxReferer, effectiveOrigin)
        if (ajaxJson.optInt("zt") != 1) {
            throw IOException(ajaxJson.optString("inf").ifBlank { "Lanzou download resolve failed" })
        }
        val dom = ajaxJson.optString("dom").trimEnd('/')
        val partUrl = ajaxJson.optString("url").trimStart('/')
        val domOrigin = runCatching { URI(dom) }.getOrNull()
        val intermediateUrl = if (partUrl.startsWith("http")) {
            partUrl
        } else if (domOrigin != null) {
            "${domOrigin.scheme}://${domOrigin.host}/file/$partUrl"
        } else {
            "$dom/file/$partUrl"
        }
        val (directUrl, downloadCookie) = resolveDirectDownloadUrl(intermediateUrl, effectiveOrigin)

        val headers = LinkedHashMap<String, String>().apply {
            put("User-Agent", WEB_UA)
            put("Accept-Language", "zh-CN,zh;q=0.9")
            put("Referer", ajaxReferer)
            if (downloadCookie.isNotBlank()) {
                put("Cookie", downloadCookie)
            }
        }
        return CloudDownloadSpec(
            url = directUrl,
            headers = headers,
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
        val len = localFile.length()
        if (len > 100L * 1024L * 1024L) {
            throw IOException("Lanzou free account max file size is 100 MB")
        }
        val rawParentId = stripPrefix(parentId)
        val cookie = normalizeCookie(credentials.token)
        val mediaType = mimeType.toMediaTypeOrNull() ?: "application/octet-stream".toMediaTypeOrNull()
        val attemptTracker = CloudDriveUploadHelpers.newPartProgressTracker(onProgress)
        for (attempt in 0..1) {
            val lp = fetchLoginParams(cookie, forceRefresh = attempt > 0)
            val body = MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("task", "1")
                .addFormDataPart("vie", "2")
                .addFormDataPart("ve", "2")
                .addFormDataPart("id", "WU_FILE_0")
                .addFormDataPart("name", fileName)
                .addFormDataPart("size", len.toString())
                .addFormDataPart("folder_id_bb_n", rawParentId)
                .addFormDataPart(
                    "upload_file",
                    fileName,
                    CloudDriveUploadHelpers.fileSliceRequestBody(localFile, 0L, len, mediaType, attemptTracker())
                )
                .build()
            val reqUrl = buildEndpointUrl(UPLOAD_URL, lp)
            val req = Request.Builder()
                .url(reqUrl)
                .header("Cookie", mergedCookie(reqUrl, lp.effectiveCookie))
                .header("User-Agent", WEB_UA)
                .header("Origin", WEB_BASE)
                .header("Referer", "$WEB_BASE/mydisk.php")
                .post(body)
                .build()
            httpClient.newCall(req).execute().use { resp ->
                val text = resp.body.string()
                if (!resp.isSuccessful || text.isBlank()) {
                    throw IOException("Lanzou upload HTTP ${resp.code}")
                }
                val challenge = lanzouChallengeCookie(text)
                if (challenge != null && attempt == 0) {
                    setHostCookie(hostOf(reqUrl), "acw_sc__v2", challenge)
                    continue
                }
                if (text.trimStart().startsWith("<")) {
                    throw IOException("Lanzou returned verification page before upload")
                }
                val json = JSONObject(text)
                val zt = json.optInt("zt", -1)
                if (zt == 9 && attempt == 0) {
                    continue
                }
                if (zt != 1) {
                    val info = json.optString("info").replace(Regex("<[^>]*>"), "").trim()
                    throw IOException(info.ifBlank { "Lanzou upload rejected (zt=$zt)" })
                }
                return
            }
        }
    }

    private fun postDoupload(credentials: CloudCredentials, params: Map<String, String>): JSONObject {
        val cookie = normalizeCookie(credentials.token)
        val form = FormBody.Builder().apply {
            for ((k, v) in params) add(k, v)
        }.build()
        for (attempt in 0..2) {
            val lp = fetchLoginParams(cookie, forceRefresh = attempt > 0)
            val reqUrl = buildEndpointUrl(DOUPLOAD_URL, lp)
            val req = Request.Builder()
                .url(reqUrl)
                .header("Cookie", mergedCookie(reqUrl, lp.effectiveCookie))
                .header("User-Agent", WEB_UA)
                .header("Origin", WEB_BASE)
                .header("Referer", "$WEB_BASE/mydisk.php")
                .header("X-Requested-With", "XMLHttpRequest")
                .post(form)
                .build()
            httpClient.newCall(req).execute().use { resp ->
                val text = resp.body.string()
                if (!resp.isSuccessful || text.isBlank()) {
                    throw IOException("Lanzou HTTP ${resp.code}")
                }
                val challenge = lanzouChallengeCookie(text)
                if (challenge != null && attempt < 2) {
                    setHostCookie(hostOf(reqUrl), "acw_sc__v2", challenge)
                    continue
                }
                val json = JSONObject(text)
                if (json.optInt("zt", -1) == 9 && attempt < 2) {
                    continue
                }
                return json
            }
        }
        throw IOException("Lanzou session expired")
    }

    private fun fetchLoginParams(rawCookie: String, forceRefresh: Boolean = false): LoginParams {
        if (!forceRefresh) {
            loginParamsCache[rawCookie]?.let { return it }
        }
        repeat(2) {
            val req = Request.Builder()
                .url(MYDISK_FILES_URL)
                .header("Cookie", mergedCookie(MYDISK_FILES_URL, rawCookie))
                .header("User-Agent", WEB_UA)
                .header("Referer", "$WEB_BASE/mydisk.php")
                .header("Origin", WEB_BASE)
                .get()
                .build()
            val lp = httpClient.newCall(req).execute().use { resp ->
                val setCookies = resp.headers("Set-Cookie")
                val effectiveCookie = mergeCookies(rawCookie, setCookies)
                val html = resp.body.string()
                val challenge = lanzouChallengeCookie(html)
                if (challenge != null) {
                    setHostCookie(hostOf(MYDISK_FILES_URL), "acw_sc__v2", challenge)
                    return@use null
                }
                val (extractedUid, vei) = extractUidAndVei(html)
                val uid = extractedUid.ifBlank { extractCookieValue(effectiveCookie, "ylogin") }
                LoginParams(uid = uid, vei = vei, effectiveCookie = effectiveCookie)
            }
            if (lp != null) {
                if (lp.uid.isNotBlank() && lp.vei.isNotBlank()) {
                    loginParamsCache[rawCookie] = lp
                }
                return lp
            }
        }
        throw IOException("Lanzou login verification challenge failed")
    }

    private fun buildEndpointUrl(baseUrl: String, params: LoginParams): String {
        if (params.uid.isBlank() || params.vei.isBlank()) return baseUrl
        val uidEnc = URLEncoder.encode(params.uid, "UTF-8")
        val veiEnc = URLEncoder.encode(params.vei, "UTF-8")
        return "$baseUrl?uid=$uidEnc&vei=$veiEnc"
    }

    private fun mergeCookies(baseCookie: String, setCookies: List<String>): String {
        if (setCookies.isEmpty()) return baseCookie
        val map = LinkedHashMap<String, String>()
        for (part in baseCookie.split(';')) {
            val eq = part.indexOf('=')
            if (eq > 0) {
                val k = part.substring(0, eq).trim()
                val v = part.substring(eq + 1).trim()
                if (k.isNotEmpty()) map[k] = v
            }
        }
        for (header in setCookies) {
            val first = header.substringBefore(';').trim()
            val eq = first.indexOf('=')
            if (eq > 0) {
                val k = first.substring(0, eq).trim()
                val v = first.substring(eq + 1).trim()
                if (k.isNotEmpty()) map[k] = v
            }
        }
        return map.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    private fun getPageWithUrl(url: String, referer: String): Pair<String, String> {
        repeat(2) {
            val host = hostOf(url)
            val cookie = mergedCookie(url, null)
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", WEB_UA)
                .header("Referer", referer)
                .header("Accept-Language", "zh-CN,zh;q=0.9")
                .apply { if (cookie.isNotBlank()) header("Cookie", cookie) }
                .get()
                .build()
            httpClient.newCall(req).execute().use { resp ->
                val finalUrl = resp.request.url.toString()
                val body = resp.body.string()
                val challenge = lanzouChallengeCookie(body)
                if (challenge != null) {
                    setHostCookie(hostOf(finalUrl).ifBlank { host }, "acw_sc__v2", challenge)
                    return@use
                }
                return finalUrl to body
            }
        }
        return url to ""
    }

    private fun postAjaxForm(url: String, form: FormBody, referer: String, origin: String): JSONObject {
        val cookie = mergedCookie(url, null)
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", WEB_UA)
            .header("Referer", referer)
            .header("Origin", origin)
            .header("X-Requested-With", "XMLHttpRequest")
            .apply { if (cookie.isNotBlank()) header("Cookie", cookie) }
            .post(form)
            .build()
        httpClient.newCall(req).execute().use { resp ->
            val text = resp.body.string()
            if (text.isBlank()) throw IOException("Lanzou ajaxm empty response")
            return runCatching { JSONObject(text) }.getOrElse {
                throw IOException("Lanzou ajaxm returned non-JSON response")
            }
        }
    }

    private fun resolveAjaxUrl(html: String, origin: String, fileId: String, withPwd: Boolean): String {
        val fromScript = Regex(
            """['"]?url['"]?\s*:\s*['"]((?:\./)?[^'"]*ajax(?:m|file)\.php\?file=\d+[^'"]*)['"]"""
        ).find(html)?.groupValues?.get(1)
        val candidate = fromScript?.takeIf { it.isNotBlank() }?.let { absolutizeUrl(origin, it) }
            ?: Regex("""['"]?url['"]?\s*:\s*['"]([^'"]*ajax(?:m|file)\.php[^'"]*)['"]""")
                .find(html)?.groupValues?.get(1)?.let { absolutizeUrl(origin, it) }
            ?: jsVar(html, "domain1")?.takeIf { it.contains("/ajax") }
            ?: jsVar(html, "domain2")?.takeIf { it.contains("/ajax") }
            ?: Regex("""https?://[^'"\s]+/(?:ajaxm|ajaxfile)\.php\?file=\d+""").find(html)?.value
        if (!candidate.isNullOrBlank()) return candidate
        return if (withPwd) "$origin/ajaxfile.php?file=$fileId" else "$origin/ajaxm.php?file=$fileId"
    }

    private fun absolutizeUrl(base: String, target: String): String {
        if (target.startsWith("http://") || target.startsWith("https://")) return target
        val uri = runCatching { URI(base) }.getOrNull() ?: return target
        val root = "${uri.scheme}://${uri.host}"
        return when {
            target.startsWith("//") -> "${uri.scheme}:$target"
            target.startsWith("/") -> root + target
            target.startsWith("?") -> root + uri.path.orEmpty() + target
            else -> runCatching { URI("$root/").resolve(target).toString() }.getOrDefault("$root/$target")
        }
    }

    private fun resolveDirectDownloadUrl(jumpUrl: String, referer: String): Pair<String, String> {
        val noRedirectClient = httpClient.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
        setHostCookie(hostOf(jumpUrl), "down_ip", "1")
        val confirmedHosts = HashSet<String>()
        val challenges = HashSet<String>()
        val visited = HashSet<String>()
        var currentUrl = jumpUrl
        repeat(8) {
            val uri = runCatching { URI(currentUrl) }.getOrNull() ?: return currentUrl to mergedCookie(currentUrl, null)
            val host = uri.host ?: return currentUrl to mergedCookie(currentUrl, null)
            if (!visited.add(currentUrl)) return currentUrl to mergedCookie(currentUrl, null)
            val cookie = mergedCookie(currentUrl, null)
            val req = Request.Builder()
                .url(currentUrl)
                .header("User-Agent", WEB_UA)
                .header("Accept-Language", "zh-CN,zh;q=0.9")
                .header("Referer", referer)
                .apply { if (cookie.isNotBlank()) header("Cookie", cookie) }
                .head()
                .build()
            noRedirectClient.newCall(req).execute().use { resp ->
                when (resp.code) {
                    in 300..399 -> {
                        val loc = resp.header("Location") ?: return currentUrl to mergedCookie(currentUrl, null)
                        currentUrl = absolutizeUrl("${uri.scheme}://${uri.host}", loc)
                    }
                    200, 206 -> {
                        val contentType = resp.header("Content-Type").orEmpty()
                        if (contentType.contains("text/html", ignoreCase = true)) {
                            val (_, body) = getPageWithUrl(currentUrl, referer)
                            val challenge = lanzouChallengeCookie(body)
                            if (challenge != null && challenges.add(host)) {
                                setHostCookie(host, "acw_sc__v2", challenge)
                                visited.remove(currentUrl)
                                return@use
                            }
                            if (body.contains("验证并下载") && confirmedHosts.add(host)) {
                                val verified = submitVerify(currentUrl, body)
                                if (verified != null) {
                                    currentUrl = absolutizeUrl(currentUrl, verified)
                                    return@use
                                }
                            }
                        }
                        return currentUrl to mergedCookie(currentUrl, null)
                    }
                    else -> return currentUrl to mergedCookie(currentUrl, null)
                }
            }
        }
        return currentUrl to mergedCookie(currentUrl, null)
    }

    private fun submitVerify(nodeUrl: String, html: String): String? {
        val uri = runCatching { URI(nodeUrl) }.getOrNull() ?: return null
        val dataMatch = Regex("""data\s*:\s*\{([^{}]*(?:\{[^{}]*\}[^{}]*)*)\}""", RegexOption.DOT_MATCHES_ALL)
            .findAll(html)
            .map { it.groupValues[1] }
            .firstOrNull { it.contains("'file'") || it.contains("\"file\"") }
        val file = dataMatch?.let { Regex("""['"]?file['"]?\s*:\s*['"]([^'"]+)['"]""").find(it)?.groupValues?.get(1) }
            ?: Regex("""name=["']file["'][^>]*value=["']([^"']+)["']""").find(html)?.groupValues?.get(1)
            ?: return null
        val sign = dataMatch?.let { Regex("""['"]?sign['"]?\s*:\s*['"]([^'"]+)['"]""").find(it)?.groupValues?.get(1) }
            ?: jsVar(html, "sign")
            ?: inputValue(html, "sign")
            ?: return null
        Thread.sleep(2000L)
        val ajaxUrl = runCatching { uri.resolve("ajax.php").toString() }
            .getOrDefault("${uri.scheme}://${uri.host}/ajax.php")
        val form = FormBody.Builder()
            .add("file", file)
            .add("el", "2")
            .add("sign", sign)
            .build()
        val json = runCatching {
            postAjaxForm(ajaxUrl, form, nodeUrl, "${uri.scheme}://${uri.host}")
        }.getOrNull() ?: return null
        val zt = json.optInt("zt", 0)
        val url = json.optString("url")
        if (zt != 1 || url.isBlank() || url == "?SignError") return null
        return url
    }

    private fun hostOf(url: String): String =
        runCatching { URI(url).host }.getOrNull().orEmpty()

    private fun setHostCookie(host: String, name: String, value: String) {
        if (host.isBlank()) return
        hostCookies.getOrPut(host) { ConcurrentHashMap() }[name] = value
    }

    private fun mergedCookie(url: String, extraCookie: String?): String {
        val host = hostOf(url)
        val map = LinkedHashMap<String, String>()
        if (!extraCookie.isNullOrBlank()) {
            for (part in extraCookie.split(';')) {
                val eq = part.indexOf('=')
                if (eq > 0) {
                    val k = part.substring(0, eq).trim()
                    val v = part.substring(eq + 1).trim()
                    if (k.isNotEmpty()) map[k] = v
                }
            }
        }
        hostCookies[host]?.forEach { (k, v) -> map[k] = v }
        return map.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    private fun stripHtmlComments(html: String): String =
        html.replace(Regex("""<!--[\s\S]*?-->"""), "")
            .replace(Regex("""(?m)^\s*//[^\n]*"""), "")

    private fun jsVar(html: String, name: String): String? =
        Regex("""(?:(?:var|let|const)\s+)?(?<![A-Za-z0-9_${'$'}])$name\s*=\s*['"]([^'"]*)['"]""")
            .findAll(html)
            .map { it.groupValues[1] }
            .lastOrNull { it.isNotEmpty() }

    private fun dataObjects(html: String): List<Map<String, String>> =
        Regex("""\bdata\s*:\s*\{([^{}]*)\}""", RegexOption.DOT_MATCHES_ALL)
            .findAll(html)
            .map { jsProperties(it.groupValues[1], html) }
            .toList()

    private fun jsProperties(source: String, page: String): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        Regex(
            """(?:['"]([A-Za-z_][\w]*)['"]|([A-Za-z_][\w]*))\s*:\s*('(?:\\.|[^'\\])*'|"(?:\\.|[^"\\])*"|[A-Za-z_][\w]*|\d+)"""
        ).findAll(source).forEach { match ->
            val key = match.groupValues[1].ifBlank { match.groupValues[2] }
            val raw = match.groupValues[3]
            val value = when {
                raw.startsWith("'") || raw.startsWith("\"") -> raw.substring(1, raw.length - 1)
                raw.all { it.isDigit() } -> raw
                else -> jsVar(page, raw) ?: return@forEach
            }
            result[key] = value
        }
        return result
    }

    private fun inputValue(html: String, name: String): String? =
        Regex("""<input[^>]*name=["']$name["'][^>]*value=["']([^"']*)["']""").find(html)?.groupValues?.get(1)
            ?: Regex("""<input[^>]*value=["']([^"']*)["'][^>]*name=["']$name["']""").find(html)?.groupValues?.get(1)

    private fun parseHumanSize(raw: String): Long {
        val s = raw.trim().uppercase(Locale.US)
        if (s.isEmpty()) return 0L
        val match = Regex("""([0-9]+(?:\.[0-9]+)?)\s*([KMGT]?B?)""").find(s) ?: return 0L
        val num = match.groupValues[1].toDoubleOrNull() ?: return 0L
        val unit = match.groupValues[2]
        val factor = when {
            unit.startsWith("K") -> 1024.0
            unit.startsWith("M") -> 1024.0 * 1024.0
            unit.startsWith("G") -> 1024.0 * 1024.0 * 1024.0
            unit.startsWith("T") -> 1024.0 * 1024.0 * 1024.0 * 1024.0
            else -> 1.0
        }
        return (num * factor).toLong()
    }

    private fun stripPrefix(id: String): String =
        if (id.startsWith("d:") || id.startsWith("f:")) id.substring(2) else id

    private fun normalizeCookie(raw: String): String =
        raw.trim().removePrefix("Cookie:").trim()

    private fun extractCookieValue(cookie: String, key: String): String {
        for (part in cookie.split(';')) {
            val eq = part.indexOf('=')
            if (eq > 0 && part.substring(0, eq).trim() == key) {
                return part.substring(eq + 1).trim()
            }
        }
        return ""
    }

    companion object {
        private const val WEB_BASE = "https://pc.woozooo.com"
        private const val MYDISK_FILES_URL = "$WEB_BASE/mydisk.php?item=files&action=index"
        private const val DOUPLOAD_URL = "$WEB_BASE/doupload.php"
        internal const val UPLOAD_URL = "$WEB_BASE/html5up.php"
        private const val WEB_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        internal fun extractUidAndVei(html: String): Pair<String, String> {
            val uid = Regex("""uid['"]?\s*[=:]\s*['"]?(\d{1,20})""").find(html)?.groupValues?.get(1).orEmpty()
            val vei = Regex("""vei['"]?\s*[=:]\s*['"]?([A-Za-z0-9_\-+/=]{1,256})""").find(html)?.groupValues?.get(1).orEmpty()
            return uid to vei
        }

        internal fun lanzouChallengeCookie(html: String): String? {
            val arg1 = Regex("""\barg1\s*=\s*'([0-9A-Fa-f]{40})'""").find(html)?.groupValues?.getOrNull(1)
                ?: return null
            return acwScV2(arg1)
        }

        internal fun acwScV2(arg1: String): String {
            val pos = intArrayOf(
                15, 35, 29, 24, 33, 16, 1, 38, 10, 9, 19, 31, 40, 27, 22, 23, 25, 13, 6, 11,
                39, 18, 20, 8, 14, 21, 32, 26, 2, 30, 7, 4, 17, 5, 3, 28, 34, 37, 12, 36
            )
            val mask = "3000176000856006061501533003690027800375"
            val q = CharArray(pos.size)
            for (x in arg1.indices) {
                for (z in pos.indices) {
                    if (pos[z] == x + 1) q[z] = arg1[x]
                }
            }
            val u = String(q)
            return buildString {
                var i = 0
                while (i + 2 <= u.length && i + 2 <= mask.length) {
                    val a = u.substring(i, i + 2).toInt(16)
                    val b = mask.substring(i, i + 2).toInt(16)
                    append("%02x".format(a xor b))
                    i += 2
                }
            }
        }

        internal fun parseLanzouTime(raw: String, now: Instant = Instant.now()): Instant {
            val s = raw.trim()
            if (s.isEmpty()) return Instant.EPOCH
            val zone = ZoneId.systemDefault()
            runCatching {
                return LocalDateTime.parse(s, DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))
                    .atZone(zone).toInstant()
            }
            runCatching {
                return LocalDateTime.parse(s, DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))
                    .atZone(zone).toInstant()
            }
            runCatching {
                return LocalDate.parse(s, DateTimeFormatter.ofPattern("yyyy-MM-dd"))
                    .atStartOfDay(zone).toInstant()
            }
            Regex("""^(\d+)\s*秒前$""").find(s)?.let { m ->
                return now.minusSeconds(m.groupValues[1].toLongOrNull() ?: 0L)
            }
            Regex("""^(\d+)\s*分钟前$""").find(s)?.let { m ->
                return now.minus(m.groupValues[1].toLongOrNull() ?: 0L, ChronoUnit.MINUTES)
            }
            Regex("""^(\d+)\s*小时前$""").find(s)?.let { m ->
                return now.minus(m.groupValues[1].toLongOrNull() ?: 0L, ChronoUnit.HOURS)
            }
            Regex("""^(\d+)\s*天前$""").find(s)?.let { m ->
                return now.minus(m.groupValues[1].toLongOrNull() ?: 0L, ChronoUnit.DAYS)
            }
            Regex("""^(昨天|前天)\s+(\d{1,2}):(\d{2})$""").find(s)?.let { m ->
                val daysAgo = if (m.groupValues[1] == "昨天") 1L else 2L
                val hour = m.groupValues[2].toIntOrNull() ?: 0
                val min = m.groupValues[3].toIntOrNull() ?: 0
                return LocalDate.now(zone).minusDays(daysAgo)
                    .atTime(hour, min)
                    .atZone(zone)
                    .toInstant()
            }
            return Instant.EPOCH
        }

        fun isValidCookie(cookie: String): Boolean {
            val c = cookie.trim()
            return c.contains("phpdisk_info=") && c.contains("ylogin=")
        }
    }
}
