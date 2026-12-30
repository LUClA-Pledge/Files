/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.provider.clouddrive

import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.spec.X509EncodedKeySpec
import java.time.Instant
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.Locale
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

internal class TianyiBackend(
    private val httpClient: OkHttpClient
) : CloudDriveBackend {
    override val driveType: CloudDriveType = CloudDriveType.TIANYI

    private sealed class SpaceRef {
        data class Personal(val nodeId: String) : SpaceRef()
        data class Family(val familyId: String, val nodeId: String) : SpaceRef()
    }

    private data class UploadSession(
        val sessionKey: String,
        val sessionSecret: String
    )

    override fun verifyAccount(credentials: CloudCredentials): Pair<CloudAccountInfo, CloudCredentials> {
        val cookie = normalizeCookie(credentials.token)
        if (cookie.isBlank()) throw IOException("Tianyi Cloud Cookie is empty")
        val updated = credentials.copy(token = cookie)
        val json = getJson(USER_BRIEF_URL, updated)
        val resCode = json.optInt("res_code", 0)
        if (resCode != 0 && !json.has("nickname") && !json.has("sessionKey")) {
            throw IOException(json.optString("res_message").ifBlank { "Tianyi Cookie invalid or expired" })
        }
        val uid = json.optString("sessionKey").ifBlank {
            json.optString("userAccount").ifBlank {
                Integer.toHexString(cookie.hashCode())
            }
        }
        val nickname = json.optString("nickname").ifBlank {
            json.optString("userAccount").ifBlank { "Tianyi-$uid" }
        }
        return CloudAccountInfo(nickname, uid) to updated
    }

    override fun fetchQuota(authority: CloudDriveAuthority, credentials: CloudCredentials): CloudQuotaInfo? {
        val json = getJson(USER_SIZE_INFO_URL, credentials)
        val cloudCap = json.optJSONObject("cloudCapacityInfo") ?: return null
        val total = cloudCap.optLong("totalSize", -1L).takeIf { it > 0L }
        val used = cloudCap.optLong("usedSize", -1L).takeIf { it >= 0L }
        if (total == null && used == null) return null
        return CloudQuotaInfo(totalBytes = total, usedBytes = used)
    }

    override fun listDirectory(
        authority: CloudDriveAuthority,
        credentials: CloudCredentials,
        parentId: String
    ): List<CloudNode> {
        if (parentId == driveType.rootId) {
            val result = mutableListOf(
                CloudNode(
                    id = "p:-11",
                    name = "个人云",
                    isDirectory = true,
                    size = 0L,
                    lastModified = Instant.EPOCH,
                    parentId = parentId
                )
            )
            val families = runCatching {
                getJson(FAMILY_LIST_URL, credentials).optJSONArray("familyInfoResp")
            }.getOrNull()
            if (families != null) {
                for (i in 0 until families.length()) {
                    val f = families.optJSONObject(i) ?: continue
                    val fid = f.opt("familyId")?.toString()?.takeIf { it.isNotBlank() && it != "null" } ?: continue
                    val remark = f.optString("remarkName").ifBlank { fid }
                    result += CloudNode(
                        id = "f:$fid:",
                        name = "家庭云 - $remark",
                        isDirectory = true,
                        size = 0L,
                        lastModified = Instant.EPOCH,
                        parentId = parentId
                    )
                }
            }
            return result
        }

        val ref = decodeSpaceRef(parentId)
        val result = mutableListOf<CloudNode>()
        var page = 1
        while (page <= 200) {
            val url = when (ref) {
                is SpaceRef.Personal ->
                    "$PERSONAL_LIST_URL?pageSize=100&pageNum=$page&mediaType=0&folderId=${enc(ref.nodeId)}&iconOption=5&orderBy=lastOpTime&descending=true&noCache=${System.currentTimeMillis()}"
                is SpaceRef.Family ->
                    "$FAMILY_LIST_URL_ITEMS?familyId=${enc(ref.familyId)}&folderId=${enc(ref.nodeId)}&pageNum=$page&pageSize=100&iconOption=5&orderBy=lastOpTime&descending=true&noCache=${System.currentTimeMillis()}"
            }
            val json = getJson(url, credentials)
            val fileListAO = json.optJSONObject("fileListAO") ?: break
            val folders = fileListAO.optJSONArray("folderList") ?: JSONArray()
            val files = fileListAO.optJSONArray("fileList") ?: JSONArray()

            for (i in 0 until folders.length()) {
                val item = folders.optJSONObject(i) ?: continue
                val id = item.opt("id")?.toString().orEmpty()
                val name = item.optString("name")
                if (id.isBlank() || name.isBlank()) continue
                val encodedId = when (ref) {
                    is SpaceRef.Personal -> "p:$id"
                    is SpaceRef.Family -> "f:${ref.familyId}:$id"
                }
                result += CloudNode(
                    id = encodedId,
                    name = name,
                    isDirectory = true,
                    size = 0L,
                    lastModified = parseTime(item.optString("lastOpTime").ifBlank { item.optString("createDate") }),
                    parentId = parentId
                )
            }
            for (i in 0 until files.length()) {
                val item = files.optJSONObject(i) ?: continue
                val id = item.opt("id")?.toString().orEmpty()
                val name = item.optString("name")
                if (id.isBlank() || name.isBlank()) continue
                val encodedId = when (ref) {
                    is SpaceRef.Personal -> "p:$id"
                    is SpaceRef.Family -> "f:${ref.familyId}:$id"
                }
                result += CloudNode(
                    id = encodedId,
                    name = name,
                    isDirectory = false,
                    size = item.optLong("size", 0L),
                    lastModified = parseTime(item.optString("lastOpTime").ifBlank { item.optString("createDate") }),
                    parentId = parentId,
                    contentMd5 = normalizeMd5(item.optString("md5"))
                )
            }

            val total = fileListAO.optInt("count", 0)
            if (folders.length() + files.length() == 0 || result.size >= total) break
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
        if (parentId == driveType.rootId) {
            throw IOException("Cannot create folder at Tianyi root; enter 个人云 or 家庭云 first")
        }
        val ref = decodeSpaceRef(parentId)
        val json = when (ref) {
            is SpaceRef.Personal -> postForm(
                PERSONAL_CREATE_FOLDER_URL,
                credentials,
                mapOf("parentFolderId" to ref.nodeId, "folderName" to name)
            )
            is SpaceRef.Family -> postForm(
                FAMILY_CREATE_FOLDER_URL,
                credentials,
                mapOf(
                    "familyId" to ref.familyId,
                    "parentFolderId" to ref.nodeId,
                    "folderName" to name
                )
            )
        }
        val newId = json.opt("id")?.toString()?.takeIf { it.isNotBlank() && it != "null" }
            ?: throw IOException(json.optString("res_message").ifBlank { "Tianyi create folder failed" })
        val encodedId = when (ref) {
            is SpaceRef.Personal -> "p:$newId"
            is SpaceRef.Family -> "f:${ref.familyId}:$newId"
        }
        return CloudNode(
            id = encodedId,
            name = name,
            isDirectory = true,
            size = 0L,
            lastModified = Instant.now(),
            parentId = parentId
        )
    }

    override fun delete(authority: CloudDriveAuthority, credentials: CloudCredentials, node: CloudNode) {
        if (node.parentId == driveType.rootId) {
            throw IOException("Cannot delete virtual space root")
        }
        val ref = decodeSpaceRef(node.id)
        val (rawId, familyId) = when (ref) {
            is SpaceRef.Personal -> ref.nodeId to null
            is SpaceRef.Family -> ref.nodeId to ref.familyId
        }
        val taskInfos = JSONArray().put(
            JSONObject()
                .put("fileId", rawId)
                .put("fileName", node.name)
                .put("isFolder", if (node.isDirectory) 1 else 0)
        ).toString()
        val params = mutableMapOf(
            "type" to "DELETE",
            "taskInfos" to taskInfos,
            "targetFolderId" to ""
        )
        if (familyId != null) params["familyId"] = familyId
        val json = postForm(CREATE_BATCH_TASK_URL, credentials, params)
        val taskId = json.optString("taskId").takeIf { it.isNotBlank() }
            ?: throw IOException(json.optString("res_message").ifBlank { "Tianyi delete failed" })
        waitBatchTask(credentials, "DELETE", taskId)
    }

    override fun rename(
        authority: CloudDriveAuthority,
        credentials: CloudCredentials,
        node: CloudNode,
        newName: String
    ) {
        if (node.parentId == driveType.rootId) {
            throw IOException("Cannot rename virtual space root")
        }
        val ref = decodeSpaceRef(node.id)
        val json = when (ref) {
            is SpaceRef.Personal -> if (node.isDirectory) {
                postForm(
                    PERSONAL_RENAME_FOLDER_URL,
                    credentials,
                    mapOf("folderId" to ref.nodeId, "destFolderName" to newName)
                )
            } else {
                postForm(
                    PERSONAL_RENAME_FILE_URL,
                    credentials,
                    mapOf("fileId" to ref.nodeId, "destFileName" to newName)
                )
            }
            is SpaceRef.Family -> if (node.isDirectory) {
                postForm(
                    FAMILY_RENAME_FOLDER_URL,
                    credentials,
                    mapOf("familyId" to ref.familyId, "folderId" to ref.nodeId, "destFolderName" to newName)
                )
            } else {
                postForm(
                    FAMILY_RENAME_FILE_URL,
                    credentials,
                    mapOf("familyId" to ref.familyId, "fileId" to ref.nodeId, "destFileName" to newName)
                )
            }
        }
        if (json.optInt("res_code", 0) != 0) {
            throw IOException(json.optString("res_message").ifBlank { "Tianyi rename failed" })
        }
    }

    override fun move(
        authority: CloudDriveAuthority,
        credentials: CloudCredentials,
        node: CloudNode,
        targetParentId: String
    ) {
        if (node.parentId == driveType.rootId || targetParentId == driveType.rootId) {
            throw IOException("Cannot move across Tianyi root")
        }
        val src = decodeSpaceRef(node.id)
        val dst = decodeSpaceRef(targetParentId)
        val (srcId, targetId, familyId) = when {
            src is SpaceRef.Personal && dst is SpaceRef.Personal ->
                Triple(src.nodeId, dst.nodeId, null)
            src is SpaceRef.Family && dst is SpaceRef.Family && src.familyId == dst.familyId ->
                Triple(src.nodeId, dst.nodeId, src.familyId)
            else ->
                throw IOException("Tianyi does not support server-side move between Personal and Family spaces")
        }
        val taskInfos = JSONArray().put(
            JSONObject()
                .put("fileId", srcId)
                .put("fileName", node.name)
                .put("isFolder", if (node.isDirectory) 1 else 0)
        ).toString()
        val params = mutableMapOf(
            "type" to "MOVE",
            "taskInfos" to taskInfos,
            "targetFolderId" to targetId
        )
        if (familyId != null) params["familyId"] = familyId
        val json = postForm(CREATE_BATCH_TASK_URL, credentials, params)
        val taskId = json.optString("taskId").takeIf { it.isNotBlank() }
            ?: throw IOException(json.optString("res_message").ifBlank { "Tianyi move failed" })
        waitBatchTask(credentials, "MOVE", taskId)
    }

    override fun getDownloadSpec(
        authority: CloudDriveAuthority,
        credentials: CloudCredentials,
        node: CloudNode
    ): CloudDownloadSpec {
        val ref = decodeSpaceRef(node.id)
        val url = when (ref) {
            is SpaceRef.Personal -> "$PERSONAL_DOWNLOAD_URL?fileId=${enc(ref.nodeId)}"
            is SpaceRef.Family -> "$FAMILY_DOWNLOAD_URL?familyId=${enc(ref.familyId)}&fileId=${enc(ref.nodeId)}"
        }
        val json = getJson(url, credentials)
        val rawUrl = json.optString("fileDownloadUrl").takeIf { it.isNotBlank() }
            ?: throw IOException(json.optString("res_message").ifBlank { "Tianyi download url missing" })
        return CloudDownloadSpec(
            url = rawUrl,
            headers = mapOf(
                "User-Agent" to WEB_UA,
                "Referer" to WEB_REFERER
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
        if (parentId == driveType.rootId) {
            throw IOException("Cannot upload directly to Tianyi root; enter 个人云 or 家庭云 first")
        }
        val ref = decodeSpaceRef(parentId)
        val prefix = when (ref) {
            is SpaceRef.Personal -> "/person"
            is SpaceRef.Family -> "/family"
        }
        val session = fetchUploadSession(credentials)
        val (pubKeyPem, pkId) = fetchRsaKey(credentials)
        val aesKey = UUID.randomUUID().toString().replace("-", "").substring(0, 16)

        val fileSize = localFile.length()
        val sliceSize = 10L * 1024L * 1024L
        val fileMd5 = CloudDriveUploadHelpers.md5Hex(localFile).uppercase(Locale.US)
        val sliceMd5 = firstSliceMd5Hex(localFile, sliceSize).uppercase(Locale.US)

        val initParams = linkedMapOf(
            "parentFolderId" to when (ref) {
                is SpaceRef.Personal -> ref.nodeId
                is SpaceRef.Family -> ref.nodeId
            },
            "fileName" to enc(fileName),
            "fileSize" to fileSize.toString(),
            "sliceSize" to sliceSize.toString(),
            "fileMd5" to fileMd5,
            "sliceMd5" to sliceMd5,
            "lazyCheck" to "1",
            "extend" to "{\"opScene\":\"1\",\"relativepath\":\"\",\"rootfolderid\":\"\"}"
        ).apply {
            if (ref is SpaceRef.Family) {
                put("familyId", ref.familyId)
            }
        }

        val initJson = callUploadApi(
            path = "$prefix/initMultiUpload",
            params = initParams,
            session = session,
            aesKey = aesKey,
            pubKeyPem = pubKeyPem,
            pkId = pkId
        )
        val data = initJson.optJSONObject("data") ?: initJson
        val uploadFileId = data.optString("uploadFileId").takeIf { it.isNotBlank() }
            ?: throw IOException("Tianyi initMultiUpload missing uploadFileId")
        val fileDataExists = data.optInt("fileDataExists", 0) == 1

        if (!fileDataExists && fileSize > 0L) {
            val partCount = maxOf(1, ((fileSize + sliceSize - 1L) / sliceSize).toInt())
            val partInfos = buildList {
                for (i in 0 until partCount) {
                    val start = i.toLong() * sliceSize
                    val len = minOf(sliceSize, fileSize - start)
                    val md5B64 = sliceMd5Base64(localFile, start, len)
                    add("${i + 1}-$md5B64")
                }
            }.joinToString(",")

            val urlsJson = callUploadApi(
                path = "$prefix/getMultiUploadUrls",
                params = mapOf(
                    "partInfo" to partInfos,
                    "uploadFileId" to uploadFileId
                ),
                session = session,
                aesKey = aesKey,
                pubKeyPem = pubKeyPem,
                pkId = pkId
            )
            val uploadUrls = urlsJson.optJSONObject("uploadUrls")
                ?: throw IOException("Tianyi getMultiUploadUrls missing uploadUrls")

            for (i in 0 until partCount) {
                val partNum = i + 1
                val partObj = uploadUrls.optJSONObject("partNumber_$partNum")
                    ?: throw IOException("Tianyi missing upload URL for part $partNum")
                val reqUrl = partObj.optString("requestURL")
                val reqHeaders = partObj.optString("requestHeader")
                val start = i.toLong() * sliceSize
                val len = minOf(sliceSize, fileSize - start)
                val putReq = Request.Builder()
                    .url(reqUrl)
                    .apply {
                        for (line in reqHeaders.split('&')) {
                            val idx = line.indexOf('=')
                            if (idx > 0) {
                                header(line.substring(0, idx), line.substring(idx + 1))
                            }
                        }
                    }
                    .put(CloudDriveUploadHelpers.fileSliceRequestBody(localFile, start, len, null))
                    .build()
                httpClient.newCall(putReq).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        throw IOException("Tianyi upload part $partNum failed (${resp.code})")
                    }
                }
            }
        }

        callUploadApi(
            path = "$prefix/commitMultiUploadFile",
            params = mapOf(
                "uploadFileId" to uploadFileId,
                "fileMd5" to fileMd5,
                "sliceMd5" to sliceMd5,
                "lazyCheck" to "1",
                "opertype" to "3"
            ),
            session = session,
            aesKey = aesKey,
            pubKeyPem = pubKeyPem,
            pkId = pkId
        )
    }

    private fun waitBatchTask(credentials: CloudCredentials, type: String, taskId: String) {
        repeat(60) {
            Thread.sleep(600L)
            val json = postForm(
                CHECK_BATCH_TASK_URL,
                credentials,
                mapOf("type" to type, "taskId" to taskId)
            )
            when (json.optInt("taskStatus", 0)) {
                4 -> return
                2, -1 -> throw IOException(json.optString("res_message").ifBlank { "Tianyi batch task failed" })
            }
        }
        throw IOException("Tianyi batch task timed out")
    }

    private fun fetchUploadSession(credentials: CloudCredentials): UploadSession {
        val json = getJson(USER_BRIEF_URL, credentials)
        val sk = json.optString("sessionKey")
        val ss = json.optString("sessionSecret")
        if (sk.isBlank() || ss.isBlank()) {
            throw IOException("Tianyi upload sessionKey/sessionSecret missing")
        }
        return UploadSession(sk, ss)
    }

    private fun fetchRsaKey(credentials: CloudCredentials): Pair<String, String> {
        val json = getJson(GENERATE_RSA_KEY_URL, credentials)
        val pubKey = json.optString("pubKey")
        val pkId = json.optString("pkId")
        if (pubKey.isBlank() || pkId.isBlank()) {
            throw IOException("Tianyi RSA public key missing")
        }
        return pubKey to pkId
    }

    private fun callUploadApi(
        path: String,
        params: Map<String, String>,
        session: UploadSession,
        aesKey: String,
        pubKeyPem: String,
        pkId: String
    ): JSONObject {
        val query = params.entries.joinToString("&") { "${it.key}=${it.value}" }
        val encryptedParams = aesEcbEncryptHex(query, aesKey)
        val requestDate = HTTP_DATE_FORMATTER.format(ZonedDateTime.now(ZoneOffset.UTC))
        val encryptionText = rsaEncryptBase64(aesKey, pubKeyPem)
        val stringToSign = "SessionKey=${session.sessionKey}&Operate=GET&RequestURI=$path&Date=$requestDate&params=$encryptedParams"
        val signature = hmacSha1Hex(stringToSign, session.sessionSecret)

        val req = Request.Builder()
            .url("$UPLOAD_BASE$path?params=$encryptedParams")
            .header("Accept", "application/json;charset=UTF-8")
            .header("SessionKey", session.sessionKey)
            .header("Signature", signature)
            .header("X-Request-Date", requestDate)
            .header("X-Request-ID", UUID.randomUUID().toString())
            .header("EncryptionText", encryptionText)
            .header("PkId", pkId)
            .header("User-Agent", WEB_UA)
            .get()
            .build()
        httpClient.newCall(req).execute().use { resp ->
            val text = resp.body.string()
            if (!resp.isSuccessful || text.isBlank()) {
                throw IOException("Tianyi upload API $path HTTP ${resp.code}")
            }
            val json = JSONObject(text)
            val code = json.optString("code")
            if (code.isNotBlank() && code != "SUCCESS" && code != "0") {
                throw IOException(json.optString("msg").ifBlank { "Tianyi upload error: $code" })
            }
            return json
        }
    }

    private fun aesEcbEncryptHex(plain: String, aesKey: String): String {
        val cipher = Cipher.getInstance("AES/ECB/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(aesKey.toByteArray(StandardCharsets.UTF_8), "AES"))
        val encrypted = cipher.doFinal(plain.toByteArray(StandardCharsets.UTF_8))
        return encrypted.joinToString("") { "%02X".format(it) }
    }

    private fun rsaEncryptBase64(plain: String, pubKeyRaw: String): String {
        val clean = pubKeyRaw
            .replace("-----BEGIN PUBLIC KEY-----", "")
            .replace("-----END PUBLIC KEY-----", "")
            .replace("\\s".toRegex(), "")
        val decoded = Base64.getDecoder().decode(clean)
        val key = KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(decoded))
        val cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        return Base64.getEncoder().encodeToString(cipher.doFinal(plain.toByteArray(StandardCharsets.UTF_8)))
    }

    private fun hmacSha1Hex(data: String, secret: String): String {
        val mac = Mac.getInstance("HmacSHA1")
        mac.init(SecretKeySpec(secret.toByteArray(StandardCharsets.UTF_8), "HmacSHA1"))
        return mac.doFinal(data.toByteArray(StandardCharsets.UTF_8))
            .joinToString("") { "%02X".format(it) }
    }

    private fun firstSliceMd5Hex(file: File, sliceSize: Long): String {
        val md = MessageDigest.getInstance("MD5")
        val len = minOf(file.length(), sliceSize)
        RandomAccessFile(file, "r").use { raf ->
            val buf = ByteArray(64 * 1024)
            var remaining = len
            while (remaining > 0L) {
                val read = raf.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                if (read <= 0) break
                md.update(buf, 0, read)
                remaining -= read
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun sliceMd5Base64(file: File, start: Long, length: Long): String {
        val md = MessageDigest.getInstance("MD5")
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(start)
            val buf = ByteArray(64 * 1024)
            var remaining = length
            while (remaining > 0L) {
                val read = raf.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                if (read <= 0) break
                md.update(buf, 0, read)
                remaining -= read
            }
        }
        return Base64.getEncoder().encodeToString(md.digest())
    }

    private fun getJson(url: String, credentials: CloudCredentials): JSONObject {
        val req = Request.Builder()
            .url(url)
            .header("Cookie", normalizeCookie(credentials.token))
            .header("Accept", "application/json;charset=UTF-8")
            .header("User-Agent", WEB_UA)
            .header("Referer", WEB_REFERER)
            .get()
            .build()
        httpClient.newCall(req).execute().use { resp ->
            val text = resp.body.string()
            if (!resp.isSuccessful || text.isBlank()) {
                throw IOException("Tianyi HTTP ${resp.code}")
            }
            return JSONObject(text)
        }
    }

    private fun postForm(url: String, credentials: CloudCredentials, params: Map<String, String>): JSONObject {
        val form = FormBody.Builder().apply {
            for ((k, v) in params) add(k, v)
        }.build()
        val req = Request.Builder()
            .url(url)
            .header("Cookie", normalizeCookie(credentials.token))
            .header("Accept", "application/json;charset=UTF-8")
            .header("Origin", WEB_BASE)
            .header("Referer", WEB_REFERER)
            .header("User-Agent", WEB_UA)
            .post(form)
            .build()
        httpClient.newCall(req).execute().use { resp ->
            val text = resp.body.string()
            if (!resp.isSuccessful || text.isBlank()) {
                throw IOException("Tianyi HTTP ${resp.code}")
            }
            return JSONObject(text)
        }
    }

    private fun decodeSpaceRef(encoded: String): SpaceRef {
        return when {
            encoded.startsWith("p:") -> SpaceRef.Personal(encoded.substring(2))
            encoded.startsWith("f:") -> {
                val rest = encoded.substring(2)
                val idx = rest.indexOf(':')
                require(idx > 0) { "Invalid Tianyi family ref: $encoded" }
                SpaceRef.Family(rest.substring(0, idx), rest.substring(idx + 1))
            }
            else -> SpaceRef.Personal(encoded)
        }
    }

    private fun normalizeCookie(raw: String): String = raw.trim().removePrefix("Cookie:").trim()

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    private fun parseTime(raw: String): Instant {
        if (raw.isBlank()) return Instant.EPOCH
        return runCatching {
            Instant.parse(raw.replace(' ', 'T') + if (raw.endsWith("Z")) "" else "Z")
        }.getOrDefault(Instant.EPOCH)
    }

    companion object {
        private const val WEB_BASE = "https://cloud.189.cn"
        private const val WEB_REFERER = "$WEB_BASE/web/main/"
        private const val UPLOAD_BASE = "https://upload.cloud.189.cn"
        private const val WEB_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        private const val USER_BRIEF_URL = "$WEB_BASE/api/portal/v2/getUserBriefInfo.action"
        private const val USER_SIZE_INFO_URL = "$WEB_BASE/api/portal/getUserSizeInfo.action"
        private const val GENERATE_RSA_KEY_URL = "$WEB_BASE/api/security/generateRsaKey.action"
        private const val FAMILY_LIST_URL = "$WEB_BASE/api/open/family/manage/getFamilyList.action"

        private const val PERSONAL_LIST_URL = "$WEB_BASE/api/open/file/listFiles.action"
        private const val FAMILY_LIST_URL_ITEMS = "$WEB_BASE/api/open/family/file/listFiles.action"
        private const val PERSONAL_CREATE_FOLDER_URL = "$WEB_BASE/api/open/file/createFolder.action"
        private const val FAMILY_CREATE_FOLDER_URL = "$WEB_BASE/api/open/family/file/createFolder.action"
        private const val PERSONAL_RENAME_FILE_URL = "$WEB_BASE/api/open/file/renameFile.action"
        private const val PERSONAL_RENAME_FOLDER_URL = "$WEB_BASE/api/open/file/renameFolder.action"
        private const val FAMILY_RENAME_FILE_URL = "$WEB_BASE/api/open/family/file/renameFile.action"
        private const val FAMILY_RENAME_FOLDER_URL = "$WEB_BASE/api/open/family/file/renameFolder.action"
        private const val PERSONAL_DOWNLOAD_URL = "$WEB_BASE/api/open/file/getFileDownloadUrl.action"
        private const val FAMILY_DOWNLOAD_URL = "$WEB_BASE/api/open/family/file/getFileDownloadUrl.action"
        private const val CREATE_BATCH_TASK_URL = "$WEB_BASE/api/open/batch/createBatchTask.action"
        private const val CHECK_BATCH_TASK_URL = "$WEB_BASE/api/open/batch/checkBatchTask.action"

        private val HTTP_DATE_FORMATTER = DateTimeFormatter.ofPattern(
            "EEE, dd MMM yyyy HH:mm:ss 'GMT'",
            Locale.US
        ).withZone(ZoneOffset.UTC)

        fun isValidCookie(cookie: String): Boolean = cookie.contains("COOKIE_LOGIN_USER=")
    }
}
