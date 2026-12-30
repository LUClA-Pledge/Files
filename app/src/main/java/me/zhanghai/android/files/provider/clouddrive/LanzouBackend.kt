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
import okhttp3.RequestBody.Companion.asRequestBody
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.time.Instant
import java.util.Locale

internal class LanzouBackend(
    private val httpClient: OkHttpClient
) : CloudDriveBackend {
    override val driveType: CloudDriveType = CloudDriveType.LANZOU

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
        val result = mutableListOf<CloudNode>()
        val seenIds = HashSet<String>()

        // Folders
        val folderJson = postDoupload(
            credentials,
            mapOf("task" to "47", "folder_id" to parentId)
        )
        val folders = folderJson.optJSONArray("text")
        if (folders != null) {
            for (i in 0 until folders.length()) {
                val item = folders.optJSONObject(i) ?: continue
                val id = item.optString("fol_id")
                val name = item.optString("name")
                if (id.isBlank() || name.isBlank() || !seenIds.add("d:$id")) continue
                result += CloudNode(
                    id = "d:$id",
                    name = name,
                    isDirectory = true,
                    size = 0L,
                    lastModified = Instant.EPOCH,
                    parentId = parentId
                )
            }
        }

        // Files (paginated)
        var page = 1
        while (page <= 200) {
            val fileJson = postDoupload(
                credentials,
                mapOf("task" to "5", "folder_id" to parentId, "pg" to page.toString())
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
                    lastModified = Instant.EPOCH,
                    parentId = parentId
                )
            }
            if (added == 0 || files.length() < 18) break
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
        val domain = info.optString("is_newd").ifBlank { "https://www.lanzoui.com" }.trimEnd('/')
        val shareId = info.optString("f_id").takeIf { it.isNotBlank() }
            ?: throw IOException("Lanzou share f_id missing")
        val sharePwd = info.optString("pwd")
        val shareUrl = "$domain/$shareId"

        val shareHtml = getPage(shareUrl, WEB_BASE)
        val iframeSrc = Regex("""<iframe[^>]+src=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
            .find(shareHtml)?.groupValues?.get(1)
        val (ajaxReferer, ajaxPageHtml) = if (!iframeSrc.isNullOrBlank()) {
            val fullIframe = if (iframeSrc.startsWith("http")) iframeSrc else "$domain/${iframeSrc.trimStart('/')}"
            fullIframe to getPage(fullIframe, shareUrl)
        } else {
            shareUrl to shareHtml
        }

        val cleanedHtml = stripHtmlComments(ajaxPageHtml)
        val ajaxPath = Regex("""url\s*:\s*['"]([^'"]*ajaxm\.php[^'"]*)['"]""")
            .find(cleanedHtml)?.groupValues?.get(1) ?: "/ajaxm.php"
        val ajaxUrl = if (ajaxPath.startsWith("http")) ajaxPath else "$domain/${ajaxPath.trimStart('/')}"

        val vars = extractJsVars(cleanedHtml)
        val action = extractFieldValue(cleanedHtml, "action", vars).ifBlank { "downprocess" }
        val sign = extractFieldValue(cleanedHtml, "sign", vars)
            .ifBlank { extractFieldValue(cleanedHtml, "signs", vars) }
        val websign = extractFieldValue(cleanedHtml, "websign", vars)
        val websignkey = extractFieldValue(cleanedHtml, "websignkey", vars)
        val ves = extractFieldValue(cleanedHtml, "ves", vars).ifBlank { "1" }
        val kd = extractFieldValue(cleanedHtml, "kd", vars).ifBlank { "0" }

        val form = FormBody.Builder()
            .add("action", action)
            .add("sign", sign)
            .apply {
                if (sharePwd.isNotBlank()) add("p", sharePwd)
                if (websign.isNotBlank()) add("websign", websign)
                if (websignkey.isNotBlank()) add("websignkey", websignkey)
                add("ves", ves)
                add("kd", kd)
            }
            .build()
        val ajaxReq = Request.Builder()
            .url(ajaxUrl)
            .header("User-Agent", WEB_UA)
            .header("Referer", ajaxReferer)
            .header("Origin", domain)
            .header("X-Requested-With", "XMLHttpRequest")
            .post(form)
            .build()
        val ajaxJson = httpClient.newCall(ajaxReq).execute().use { resp ->
            val text = resp.body.string()
            if (text.isBlank()) throw IOException("Lanzou ajaxm empty response")
            JSONObject(text)
        }
        if (ajaxJson.optInt("zt") != 1) {
            throw IOException(ajaxJson.optString("inf").ifBlank { "Lanzou download resolve failed" })
        }
        val dom = ajaxJson.optString("dom").trimEnd('/')
        val partUrl = ajaxJson.optString("url").trimStart('/')
        val intermediateUrl = if (partUrl.startsWith("http")) partUrl else "$dom/file/$partUrl"
        val directUrl = resolveDirectDownloadUrl(intermediateUrl, ajaxReferer)

        return CloudDownloadSpec(
            url = directUrl,
            headers = mapOf(
                "User-Agent" to WEB_UA,
                "Accept-Language" to "zh-CN,zh;q=0.9",
                "Referer" to ajaxReferer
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
        mimeType: String
    ) {
        val len = localFile.length()
        if (len <= 0L) {
            throw IOException("Lanzou does not support uploading empty (0-byte) files")
        }
        if (len > 100L * 1024L * 1024L) {
            throw IOException("Lanzou free account max file size is 100 MB")
        }
        val rawParentId = stripPrefix(parentId)
        val cookie = normalizeCookie(credentials.token)
        val mediaType = mimeType.toMediaTypeOrNull() ?: "application/octet-stream".toMediaTypeOrNull()
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("task", "1")
            .addFormDataPart("vie", "2")
            .addFormDataPart("ve", "2")
            .addFormDataPart("id", "WU_FILE_0")
            .addFormDataPart("name", fileName)
            .addFormDataPart("size", len.toString())
            .addFormDataPart("folder_id_bb_n", rawParentId)
            .addFormDataPart("upload_file", fileName, localFile.asRequestBody(mediaType))
            .build()
        val req = Request.Builder()
            .url(UPLOAD_URL)
            .header("Cookie", cookie)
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
            val json = JSONObject(text)
            if (json.optInt("zt") != 1) {
                throw IOException(json.optString("info").ifBlank { "Lanzou upload rejected" })
            }
        }
    }

    private fun postDoupload(credentials: CloudCredentials, params: Map<String, String>): JSONObject {
        val cookie = normalizeCookie(credentials.token)
        val form = FormBody.Builder().apply {
            for ((k, v) in params) add(k, v)
        }.build()
        val req = Request.Builder()
            .url(DOUPLOAD_URL)
            .header("Cookie", cookie)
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
            return JSONObject(text)
        }
    }

    private fun getPage(url: String, referer: String): String {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", WEB_UA)
            .header("Referer", referer)
            .header("Accept-Language", "zh-CN,zh;q=0.9")
            .get()
            .build()
        httpClient.newCall(req).execute().use { resp ->
            return resp.body.string()
        }
    }

    private fun resolveDirectDownloadUrl(url: String, referer: String): String {
        val noRedirectClient = httpClient.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", WEB_UA)
            .header("Accept-Language", "zh-CN,zh;q=0.9")
            .header("Referer", referer)
            .get()
            .build()
        noRedirectClient.newCall(req).execute().use { resp ->
            val loc = resp.header("Location")
            if (!loc.isNullOrBlank()) return loc
        }
        return url
    }

    private fun stripHtmlComments(html: String): String =
        html.replace(Regex("""<!--[\s\S]*?-->"""), "")
            .replace(Regex("""//[^\n]*"""), "")

    private fun extractJsVars(html: String): Map<String, String> {
        val map = HashMap<String, String>()
        val varRegex = Regex("""(?:var|let|const)\s+([a-zA-Z0-9_]+)\s*=\s*['"]([^'"]*)['"]""")
        for (m in varRegex.findAll(html)) {
            map[m.groupValues[1]] = m.groupValues[2]
        }
        return map
    }

    private fun extractFieldValue(html: String, key: String, vars: Map<String, String>): String {
        val literal = Regex("""['"]?$key['"]?\s*:\s*['"]([^'"]*)['"]""")
            .find(html)?.groupValues?.get(1)
        if (!literal.isNullOrBlank()) return literal
        val varName = Regex("""['"]?$key['"]?\s*:\s*([a-zA-Z0-9_]+)""")
            .find(html)?.groupValues?.get(1)
        return if (varName != null) vars[varName].orEmpty() else ""
    }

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
        private const val DOUPLOAD_URL = "$WEB_BASE/doupload.php"
        internal const val UPLOAD_URL = "$WEB_BASE/html5up.php"
        private const val WEB_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        fun isValidCookie(cookie: String): Boolean {
            val c = cookie.trim()
            return c.contains("phpdisk_info=") && c.contains("ylogin=")
        }
    }
}
