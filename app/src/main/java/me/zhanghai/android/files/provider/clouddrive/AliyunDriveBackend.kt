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
import org.bouncycastle.asn1.sec.SECNamedCurves
import org.bouncycastle.crypto.params.ECDomainParameters
import org.bouncycastle.crypto.params.ECPrivateKeyParameters
import org.bouncycastle.crypto.signers.ECDSASigner
import org.bouncycastle.crypto.signers.HMacDSAKCalculator
import org.bouncycastle.crypto.digests.SHA256Digest
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.math.BigInteger
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Instant
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

internal class AliyunDriveBackend(
    private val httpClient: OkHttpClient,
    private val onCredentialsUpdated: (CloudDriveAuthority, CloudCredentials) -> Unit
) : CloudDriveBackend {
    override val driveType: CloudDriveType = CloudDriveType.ALIYUN

    private data class DriveIds(
        val backupDriveId: String,
        val resourceDriveId: String?
    )

    private data class SessionCrypto(
        val deviceId: String,
        val privateKeyHex: String,
        val signatureHex: String
    )

    private val driveIdsCache = ConcurrentHashMap<String, DriveIds>()
    private val sessionCache = ConcurrentHashMap<String, SessionCrypto>()
    private val http1Client: OkHttpClient by lazy {
        httpClient.newBuilder()
            .protocols(listOf(Protocol.HTTP_1_1))
            .build()
    }

    override fun verifyAccount(credentials: CloudCredentials): Pair<CloudAccountInfo, CloudCredentials> {
        var active = normalizeCredentials(credentials)
        if (active.token.isBlank() && active.refreshToken.isBlank()) {
            throw IOException("Aliyun Drive token / refresh_token is empty")
        }
        if (active.token.isBlank() || active.token == active.refreshToken) {
            active = refreshToken(active)
                ?: throw IOException("Aliyun Drive refresh_token failed")
        }
        val deviceId = active.deviceId.ifBlank { UUID.randomUUID().toString().replace("-", "") }
        active = active.copy(deviceId = deviceId)

        var json = postUserGet(active)
        if (isTokenError(json) && active.refreshToken.isNotBlank()) {
            val refreshed = refreshToken(active)
                ?: throw IOException("Aliyun Drive token expired and refresh failed")
            active = refreshed
            json = postUserGet(active)
        }
        val userId = json.optString("user_id").takeIf { it.isNotBlank() }
            ?: throw IOException(json.optString("message").ifBlank { "Aliyun Drive account verify failed" })
        val name = json.optString("nick_name").ifBlank {
            json.optString("user_name").ifBlank { userId }
        }
        val backupId = json.optString("default_drive_id").ifBlank {
            json.optString("backup_drive_id")
        }
        val resourceId = json.optString("resource_drive_id").takeIf {
            it.isNotBlank() && it != backupId
        }
        if (backupId.isNotBlank()) {
            driveIdsCache[userId] = DriveIds(backupId, resourceId)
        }
        return CloudAccountInfo(name, userId) to active
    }

    override fun fetchQuota(authority: CloudDriveAuthority, credentials: CloudCredentials): CloudQuotaInfo? {
        val json = executeApi(authority, credentials, PERSONAL_INFO_URL, "{}")
        val space = json.optJSONObject("personal_space_info") ?: return null
        val total = space.optLong("total_size", -1L).takeIf { it > 0L }
        val used = space.optLong("used_size", -1L).takeIf { it >= 0L }
        if (total == null && used == null) return null
        return CloudQuotaInfo(totalBytes = total, usedBytes = used)
    }

    override fun listDirectory(
        authority: CloudDriveAuthority,
        credentials: CloudCredentials,
        parentId: String
    ): List<CloudNode> {
        if (parentId == driveType.rootId) {
            val drives = getOrFetchDriveIds(authority, credentials)
            val list = mutableListOf<CloudNode>()
            if (drives.backupDriveId.isNotBlank()) {
                list += CloudNode(
                    id = encodeNodeId(drives.backupDriveId, "root"),
                    name = "备份盘",
                    isDirectory = true,
                    size = 0L,
                    lastModified = Instant.EPOCH,
                    parentId = parentId
                )
            }
            val resId = drives.resourceDriveId
            if (!resId.isNullOrBlank()) {
                list += CloudNode(
                    id = encodeNodeId(resId, "root"),
                    name = "资源库",
                    isDirectory = true,
                    size = 0L,
                    lastModified = Instant.EPOCH,
                    parentId = parentId
                )
            }
            return list
        }

        val (driveId, folderId) = decodeNodeId(parentId)
        val result = mutableListOf<CloudNode>()
        var marker = ""
        repeat(200) {
            val body = JSONObject()
                .put("drive_id", driveId)
                .put("parent_file_id", folderId)
                .put("limit", 100)
                .put("all", false)
                .put("url_expire_sec", 1600)
                .put("fields", "*")
                .put("order_by", "name")
                .put("order_direction", "ASC")
                .apply {
                    if (marker.isNotBlank()) put("marker", marker)
                }
                .toString()
            val json = executeApi(authority, credentials, FILE_LIST_URL, body)
            val items = json.optJSONArray("items") ?: JSONArray()
            for (i in 0 until items.length()) {
                val item = items.optJSONObject(i) ?: continue
                val fileId = item.optString("file_id")
                val name = item.optString("name")
                if (fileId.isBlank() || name.isBlank()) continue
                val isDir = item.optString("type") == "folder"
                val size = if (isDir) 0L else item.optLong("size", 0L)
                val updated = parseInstant(item.optString("updated_at").ifBlank { item.optString("created_at") })
                val hash = item.optString("content_hash").takeIf { it.isNotBlank() }
                result += CloudNode(
                    id = encodeNodeId(driveId, fileId),
                    name = name,
                    isDirectory = isDir,
                    size = size,
                    lastModified = updated,
                    parentId = parentId,
                    extraMeta = hash.orEmpty()
                )
            }
            val nextMarker = json.optString("next_marker")
            if (nextMarker.isBlank() || items.length() == 0) return result
            marker = nextMarker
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
            throw IOException("Cannot create folder directly at Aliyun Drive root; enter 备份盘 or 资源库 first")
        }
        val (driveId, parentFileId) = decodeNodeId(parentId)
        val body = JSONObject()
            .put("drive_id", driveId)
            .put("parent_file_id", parentFileId)
            .put("name", name)
            .put("type", "folder")
            .put("check_name_mode", "refuse")
            .toString()
        val json = executeApi(authority, credentials, CREATE_FILE_URL, body)
        val fileId = json.optString("file_id").takeIf { it.isNotBlank() }
            ?: throw IOException(json.optString("message").ifBlank { "Aliyun create folder failed" })
        return CloudNode(
            id = encodeNodeId(driveId, fileId),
            name = name,
            isDirectory = true,
            size = 0L,
            lastModified = Instant.now(),
            parentId = parentId
        )
    }

    override fun delete(authority: CloudDriveAuthority, credentials: CloudCredentials, node: CloudNode) {
        if (node.parentId == driveType.rootId || node.id.endsWith(":root")) {
            throw IOException("Cannot delete virtual drive root")
        }
        val (driveId, fileId) = decodeNodeId(node.id)
        val body = JSONObject()
            .put("drive_id", driveId)
            .put("file_id", fileId)
            .toString()
        executeApi(authority, credentials, TRASH_FILE_URL, body)
    }

    override fun rename(
        authority: CloudDriveAuthority,
        credentials: CloudCredentials,
        node: CloudNode,
        newName: String
    ) {
        if (node.parentId == driveType.rootId || node.id.endsWith(":root")) {
            throw IOException("Cannot rename virtual drive root")
        }
        val (driveId, fileId) = decodeNodeId(node.id)
        val body = JSONObject()
            .put("drive_id", driveId)
            .put("file_id", fileId)
            .put("name", newName)
            .put("check_name_mode", "refuse")
            .toString()
        executeApi(authority, credentials, UPDATE_FILE_URL, body)
    }

    override fun move(
        authority: CloudDriveAuthority,
        credentials: CloudCredentials,
        node: CloudNode,
        targetParentId: String
    ) {
        if (targetParentId == driveType.rootId || node.parentId == driveType.rootId) {
            throw IOException("Cannot move across Aliyun virtual root directly")
        }
        val (srcDriveId, fileId) = decodeNodeId(node.id)
        val (dstDriveId, targetFolderId) = decodeNodeId(targetParentId)
        if (srcDriveId != dstDriveId) {
            throw IOException("Aliyun Drive does not support server-side move between 备份盘 and 资源库")
        }
        val body = JSONObject()
            .put("drive_id", srcDriveId)
            .put("file_id", fileId)
            .put("to_parent_file_id", targetFolderId)
            .put("auto_rename", true)
            .toString()
        executeApi(authority, credentials, MOVE_FILE_URL, body)
    }

    override fun getDownloadSpec(
        authority: CloudDriveAuthority,
        credentials: CloudCredentials,
        node: CloudNode
    ): CloudDownloadSpec {
        val (driveId, fileId) = decodeNodeId(node.id)
        val body = JSONObject()
            .put("drive_id", driveId)
            .put("file_id", fileId)
            .put("expire_sec", 14400)
            .toString()
        val json = executeApi(authority, credentials, GET_DOWNLOAD_URL, body)
        val url = json.optString("url").takeIf { it.isNotBlank() }
            ?: throw IOException(json.optString("message").ifBlank { "Aliyun download url missing" })
        val size = json.optLong("size", node.size).takeIf { it > 0L } ?: node.size
        return CloudDownloadSpec(
            url = url,
            headers = mapOf(
                "Referer" to WEB_REFERER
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
        if (parentId == driveType.rootId) {
            throw IOException("Cannot upload directly to Aliyun Drive root; enter 备份盘 or 资源库 first")
        }
        val (driveId, parentFileId) = decodeNodeId(parentId)
        val fileSize = localFile.length()
        val partSize = 10L * 1024L * 1024L
        val partCount = maxOf(1, ((fileSize + partSize - 1L) / partSize).toInt())
        val partInfoList = JSONArray().apply {
            for (i in 1..partCount) {
                put(JSONObject().put("part_number", i))
            }
        }

        var createJson: JSONObject = if (fileSize > 0L) {
            val preHashHex = preHashSha1Hex(localFile)
            val preRes = executeApiWithBody(
                authority = authority,
                credentials = credentials,
                url = CREATE_FILE_URL,
                extraAllowedCodes = setOf("PreHashMatched")
            ) {
                JSONObject()
                    .put("drive_id", driveId)
                    .put("parent_file_id", parentFileId)
                    .put("name", fileName)
                    .put("type", "file")
                    .put("check_name_mode", "auto_rename")
                    .put("size", fileSize)
                    .put("part_info_list", partInfoList)
                    .put("pre_hash", preHashHex)
                    .toString()
            }
            if (preRes.optString("code") == "PreHashMatched") {
                val sha1Hex = CloudDriveUploadHelpers.sha1Hex(localFile)
                runCatching {
                    executeApiWithBody(
                        authority = authority,
                        credentials = credentials,
                        url = CREATE_FILE_URL
                    ) { activeCreds ->
                        JSONObject()
                            .put("drive_id", driveId)
                            .put("parent_file_id", parentFileId)
                            .put("name", fileName)
                            .put("type", "file")
                            .put("check_name_mode", "auto_rename")
                            .put("size", fileSize)
                            .put("part_info_list", partInfoList)
                            .put("content_hash", sha1Hex)
                            .put("content_hash_name", "sha1")
                            .put("proof_code", computeProofCode(localFile, activeCreds.token))
                            .put("proof_version", "v1")
                            .toString()
                    }
                }.getOrElse {
                    executeApiWithBody(authority, credentials, CREATE_FILE_URL) {
                        JSONObject()
                            .put("drive_id", driveId)
                            .put("parent_file_id", parentFileId)
                            .put("name", fileName)
                            .put("type", "file")
                            .put("check_name_mode", "auto_rename")
                            .put("size", fileSize)
                            .put("part_info_list", partInfoList)
                            .put("content_hash_name", "none")
                            .put("proof_version", "v1")
                            .toString()
                    }
                }
            } else {
                preRes
            }
        } else {
            executeApiWithBody(authority, credentials, CREATE_FILE_URL) {
                JSONObject()
                    .put("drive_id", driveId)
                    .put("parent_file_id", parentFileId)
                    .put("name", fileName)
                    .put("type", "file")
                    .put("check_name_mode", "auto_rename")
                    .put("size", fileSize)
                    .put("part_info_list", partInfoList)
                    .put("content_hash_name", "none")
                    .put("proof_version", "v1")
                    .toString()
            }
        }

        if (createJson.optBoolean("rapid_upload")) {
            return
        }
        val fileId = createJson.optString("file_id").takeIf { it.isNotBlank() }
            ?: throw IOException("Aliyun upload create missing file_id")
        val uploadId = createJson.optString("upload_id")
        val parts = createJson.optJSONArray("part_info_list") ?: JSONArray()

        if (fileSize > 0L) {
            for (i in 0 until parts.length()) {
                val partObj = parts.optJSONObject(i) ?: continue
                val partNum = partObj.optInt("part_number", i + 1)
                val uploadUrl = partObj.optString("upload_url")
                if (uploadUrl.isBlank()) continue
                val start = (partNum - 1).toLong() * partSize
                val len = minOf(partSize, fileSize - start)
                if (len <= 0L) continue
                uploadPartWithRetry(uploadUrl, partNum, localFile, start, len, onProgress)
            }
        }

        val completeBody = JSONObject()
            .put("drive_id", driveId)
            .put("file_id", fileId)
            .put("upload_id", uploadId)
            .toString()
        executeApi(authority, credentials, COMPLETE_FILE_URL, completeBody)
    }

    private fun uploadPartWithRetry(
        uploadUrl: String,
        partNum: Int,
        localFile: File,
        start: Long,
        len: Long,
        onProgress: ((Long) -> Unit)?
    ) {
        val backoffMs = longArrayOf(500L, 1500L)
        val attemptTracker = CloudDriveUploadHelpers.newPartProgressTracker(onProgress)
        var lastError: IOException? = null
        for (attempt in 0..2) {
            val req = Request.Builder()
                .url(uploadUrl)
                .header("User-Agent", WEB_UA)
                .put(CloudDriveUploadHelpers.fileSliceRequestBody(localFile, start, len, null, attemptTracker()))
                .build()
            try {
                http1Client.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) return
                    val err = IOException("Aliyun upload part $partNum failed (${resp.code})")
                    if (resp.code in 400..499 && resp.code != 408 && resp.code != 429) {
                        throw err
                    }
                    lastError = err
                }
            } catch (e: IOException) {
                lastError = e
            }
            if (attempt < backoffMs.size) {
                try {
                    Thread.sleep(backoffMs[attempt])
                } catch (ie: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw IOException("Aliyun upload interrupted", ie)
                }
            }
        }
        throw lastError ?: IOException("Aliyun upload part $partNum failed")
    }

    private fun getOrFetchDriveIds(
        authority: CloudDriveAuthority,
        credentials: CloudCredentials
    ): DriveIds {
        val json = executeApi(authority, credentials, USER_GET_URL, "{}")
        val userId = json.optString("user_id")
        val backupId = json.optString("default_drive_id").ifBlank {
            json.optString("backup_drive_id")
        }
        val resourceId = json.optString("resource_drive_id").takeIf {
            it.isNotBlank() && it != backupId
        }
        val drives = DriveIds(backupId, resourceId)
        if (userId.isNotBlank()) {
            driveIdsCache[userId] = drives
        }
        return drives
    }

    private fun postUserGet(credentials: CloudCredentials): JSONObject {
        val req = buildApiRequest(USER_GET_URL, "{}", credentials, null).build()
        return httpClient.newCall(req).execute().use { resp ->
            val text = resp.body.string()
            if (text.isBlank()) JSONObject() else JSONObject(text)
        }
    }

    private fun executeApi(
        authority: CloudDriveAuthority,
        credentials: CloudCredentials,
        url: String,
        body: String
    ): JSONObject = executeApiWithBody(authority, credentials, url) { body }

    private fun executeApiWithBody(
        authority: CloudDriveAuthority,
        credentials: CloudCredentials,
        url: String,
        extraAllowedCodes: Set<String> = emptySet(),
        bodyProvider: (CloudCredentials) -> String
    ): JSONObject {
        var active = normalizeCredentials(credentials)
        var useHttp1 = false
        for (attempt in 0..2) {
            val session = ensureSession(authority, active)
            val body = bodyProvider(active)
            val req = buildApiRequest(url, body, active, session).build()
            val client = if (useHttp1) http1Client else httpClient
            val (code, text) = try {
                client.newCall(req).execute().use { resp ->
                    resp.code to resp.body.string()
                }
            } catch (e: IOException) {
                if (attempt < 2) {
                    useHttp1 = true
                    continue
                }
                throw e
            }
            val json = if (text.isNotBlank() && text.trimStart().startsWith("{")) {
                JSONObject(text)
            } else {
                JSONObject()
            }
            val errCode = json.optString("code")
            if (errCode.isNotBlank() && errCode in extraAllowedCodes) {
                return json
            }
            if ((code == 401 || isTokenError(json)) && attempt == 0 && active.refreshToken.isNotBlank()) {
                val refreshed = refreshToken(active)
                if (refreshed != null) {
                    active = refreshed
                    onCredentialsUpdated(authority, refreshed)
                    continue
                }
            }
            if ((errCode == "DeviceSessionSignatureInvalid" || errCode == "UserDeviceOffline" ||
                    errCode == "InvalidParameter.Signature") && attempt <= 1
            ) {
                sessionCache.remove(active.deviceId)
                createDeviceSession(active)?.let { newSession ->
                    sessionCache[active.deviceId] = newSession
                    continue
                }
            }
            if (code !in 200..299 || errCode.isNotBlank()) {
                val msg = json.optString("message").ifBlank {
                    "Aliyun Drive HTTP $code ($errCode)"
                }
                throw IOException(msg)
            }
            return json
        }
        throw IOException("Aliyun Drive request failed")
    }

    private fun buildApiRequest(
        url: String,
        body: String,
        credentials: CloudCredentials,
        session: SessionCrypto?
    ): Request.Builder {
        val deviceId = credentials.deviceId.ifBlank { DEFAULT_DEVICE_ID }
        val builder = Request.Builder()
            .url(url)
            .header("Accept", "application/json, text/plain, */*")
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer ${Pan123Backend.normalizeBearerToken(credentials.token)}")
            .header("Origin", WEB_ORIGIN)
            .header("Referer", WEB_REFERER)
            .header("User-Agent", WEB_UA)
            .header("x-canary", CANARY)
            .header("x-device-id", deviceId)
            .header("x-request-id", UUID.randomUUID().toString())
        if (session != null) {
            builder.header("x-signature", session.signatureHex)
        }
        return builder.post(body.toRequestBody(JSON_MEDIA_TYPE))
    }

    private fun ensureSession(
        authority: CloudDriveAuthority,
        credentials: CloudCredentials
    ): SessionCrypto? {
        val did = credentials.deviceId.ifBlank { return null }
        sessionCache[did]?.let { return it }
        val created = createDeviceSession(credentials) ?: return null
        sessionCache[did] = created
        return created
    }

    private fun createDeviceSession(credentials: CloudCredentials): SessionCrypto? {
        val did = credentials.deviceId.ifBlank { return null }
        val userId = runCatching { postUserGet(credentials).optString("user_id") }.getOrDefault("")
        if (userId.isBlank()) return null
        return runCatching {
            val privSeed = MessageDigest.getInstance("SHA-256")
                .digest(userId.toByteArray(StandardCharsets.UTF_8))
            val privKeyInt = BigInteger(1, privSeed).mod(SECP256K1_N.subtract(BigInteger.ONE)).add(BigInteger.ONE)
            val pubPoint = SECP256K1_G.multiply(privKeyInt).normalize()
            val pubUncompressed = pubPoint.getEncoded(false)
            val pubHex = pubUncompressed.joinToString("") { "%02x".format(it) }

            val msg = "$WEB_APP_ID:$did:$userId:0"
            val hash = MessageDigest.getInstance("SHA-256").digest(msg.toByteArray())
            val signer = ECDSASigner(HMacDSAKCalculator(SHA256Digest()))
            signer.init(true, ECPrivateKeyParameters(privKeyInt, SECP256K1_DOMAIN))
            val sig = signer.generateSignature(hash)
            val halfN = SECP256K1_N.shiftRight(1)
            val normalizedS = if (sig[1] > halfN) SECP256K1_N.subtract(sig[1]) else sig[1]
            val rBytes = toFixed32(sig[0])
            val sBytes = toFixed32(normalizedS)
            val sigHex = (rBytes + sBytes).joinToString("") { "%02x".format(it) } + "01"

            val body = JSONObject()
                .put("deviceName", "samsung")
                .put("modelName", "SM-G9810")
                .put("nonce", 0)
                .put("pubKey", "04$pubHex".removePrefix("0404"))
                .apply {
                    if (credentials.refreshToken.isNotBlank()) {
                        put("refreshToken", credentials.refreshToken)
                    }
                }
                .toString()
            val req = Request.Builder()
                .url(CREATE_SESSION_URL)
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer ${Pan123Backend.normalizeBearerToken(credentials.token)}")
                .header("Origin", WEB_ORIGIN)
                .header("Referer", WEB_REFERER)
                .header("User-Agent", WEB_UA)
                .header("x-canary", CANARY)
                .header("x-device-id", did)
                .header("x-signature", sigHex)
                .post(body.toRequestBody(JSON_MEDIA_TYPE))
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    SessionCrypto(
                        deviceId = did,
                        privateKeyHex = privKeyInt.toString(16),
                        signatureHex = sigHex
                    )
                } else {
                    null
                }
            }
        }.getOrNull()
    }

    private fun refreshToken(credentials: CloudCredentials): CloudCredentials? {
        if (credentials.refreshToken.isBlank()) return null
        val body = JSONObject()
            .put("grant_type", "refresh_token")
            .put("refresh_token", credentials.refreshToken)
            .toString()
        val req = Request.Builder()
            .url(AUTH_REFRESH_URL)
            .header("Content-Type", "application/json")
            .header("Origin", WEB_ORIGIN)
            .header("Referer", WEB_REFERER)
            .header("User-Agent", WEB_UA)
            .post(body.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        return runCatching {
            httpClient.newCall(req).execute().use { resp ->
                val text = resp.body.string()
                if (!resp.isSuccessful || text.isBlank()) return null
                val json = JSONObject(text)
                val access = json.optString("access_token").takeIf { it.isNotBlank() } ?: return null
                val refresh = json.optString("refresh_token").ifBlank { credentials.refreshToken }
                val did = json.optString("device_id").ifBlank { credentials.deviceId }
                credentials.copy(token = access, refreshToken = refresh, deviceId = did)
            }
        }.getOrNull()
    }

    private fun normalizeCredentials(credentials: CloudCredentials): CloudCredentials {
        val rawToken = credentials.token.trim()
        if (rawToken.startsWith("{")) {
            runCatching {
                val obj = JSONObject(rawToken)
                val access = obj.optString("access_token").ifBlank { credentials.token }
                val refresh = obj.optString("refresh_token").ifBlank { credentials.refreshToken }
                val did = obj.optString("device_id").ifBlank { credentials.deviceId }
                return credentials.copy(token = access, refreshToken = refresh, deviceId = did)
            }
        }
        val clean = Pan123Backend.normalizeBearerToken(rawToken)
        // If user pasted a 32-char refresh_token into token box with empty refreshToken
        if (clean.length in 24..64 && !clean.contains('.') && credentials.refreshToken.isBlank()) {
            return credentials.copy(token = clean, refreshToken = clean)
        }
        return credentials.copy(token = clean)
    }

    private fun isTokenError(json: JSONObject): Boolean {
        val code = json.optString("code")
        return code == "AccessTokenInvalid" || code == "AccessTokenExpired" || code == "TokenExpired"
    }

    private fun encodeNodeId(driveId: String, fileId: String): String = "$driveId:$fileId"

    private fun decodeNodeId(encoded: String): Pair<String, String> {
        val idx = encoded.indexOf(':')
        require(idx > 0) { "Invalid Aliyun node id: $encoded" }
        return encoded.substring(0, idx) to encoded.substring(idx + 1)
    }

    private fun parseInstant(raw: String): Instant {
        if (raw.isBlank()) return Instant.EPOCH
        return runCatching { Instant.parse(raw) }.getOrDefault(Instant.EPOCH)
    }

    private fun toFixed32(value: BigInteger): ByteArray {
        val raw = value.toByteArray()
        return when {
            raw.size == 32 -> raw
            raw.size > 32 -> raw.copyOfRange(raw.size - 32, raw.size)
            else -> ByteArray(32).also { System.arraycopy(raw, 0, it, 32 - raw.size, raw.size) }
        }
    }

    companion object {
        private const val WEB_APP_ID = "5dde4e1bdf9e4966b387ba58f4b3fdc3"
        private const val WEB_ORIGIN = "https://www.alipan.com"
        private const val WEB_REFERER = "https://www.alipan.com/"
        private const val WEB_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private const val CANARY = "client=Android,app=adrive,version=v4.1.0"
        private const val DEFAULT_DEVICE_ID = "0123456789abcdef0123456789abcdef"

        private const val AUTH_REFRESH_URL = "https://auth.alipan.com/v2/account/token"
        private const val USER_GET_URL = "https://user.alipan.com/v2/user/get"
        private const val CREATE_SESSION_URL = "https://api.alipan.com/users/v1/users/device/create_session"
        private const val PERSONAL_INFO_URL = "https://api.alipan.com/v2/databox/get_personal_info"
        private const val FILE_LIST_URL = "https://api.alipan.com/adrive/v3/file/list"
        private const val CREATE_FILE_URL = "https://api.alipan.com/adrive/v2/file/createWithFolders"
        private const val UPDATE_FILE_URL = "https://api.alipan.com/v3/file/update"
        private const val MOVE_FILE_URL = "https://api.alipan.com/v2/file/move"
        private const val TRASH_FILE_URL = "https://api.alipan.com/v2/recyclebin/trash"
        private const val GET_DOWNLOAD_URL = "https://api.alipan.com/v2/file/get_download_url"
        private const val COMPLETE_FILE_URL = "https://api.alipan.com/v2/file/complete"

        private val JSON_MEDIA_TYPE = "application/json; charset=UTF-8".toMediaType()
        private val SECP256K1_PARAMS = SECNamedCurves.getByName("secp256k1")
        private val SECP256K1_DOMAIN = ECDomainParameters(
            SECP256K1_PARAMS.curve,
            SECP256K1_PARAMS.g,
            SECP256K1_PARAMS.n,
            SECP256K1_PARAMS.h
        )
        private val SECP256K1_G = SECP256K1_PARAMS.g
        private val SECP256K1_N = SECP256K1_PARAMS.n

        internal fun preHashSha1Hex(localFile: File): String {
            val len = minOf(1024L, localFile.length()).toInt()
            if (len <= 0) return ""
            val buf = ByteArray(len)
            RandomAccessFile(localFile, "r").use { raf ->
                raf.readFully(buf)
            }
            return MessageDigest.getInstance("SHA-1")
                .digest(buf)
                .joinToString("") { "%02x".format(it) }
        }

        internal fun computeProofCode(localFile: File, accessToken: String): String {
            val fileSize = localFile.length()
            if (fileSize <= 0L) return ""
            val cleanToken = Pan123Backend.normalizeBearerToken(accessToken)
            val md5Hex = MessageDigest.getInstance("MD5")
                .digest(cleanToken.toByteArray(StandardCharsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
            val offset = BigInteger(md5Hex.substring(0, 16), 16)
                .mod(BigInteger.valueOf(fileSize))
                .toLong()
            val len = minOf(8L, fileSize - offset).toInt()
            if (len <= 0) return ""
            val buf = ByteArray(len)
            RandomAccessFile(localFile, "r").use { raf ->
                raf.seek(offset)
                raf.readFully(buf)
            }
            return Base64.getEncoder().encodeToString(buf)
        }
    }
}
