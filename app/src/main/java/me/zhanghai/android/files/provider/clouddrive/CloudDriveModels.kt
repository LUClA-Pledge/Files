/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.provider.clouddrive

import android.os.Parcelable
import kotlinx.parcelize.Parcelize
import me.zhanghai.android.files.provider.common.UriAuthority
import java.io.File
import java.io.IOException
import java.net.URI
import java.time.Instant

enum class CloudDriveType(val schemeTag: String, val rootId: String) {
    QUARK("quark", "0"),
    UC("uc", "0"),
    PAN123("pan123", "0"),
    GUANGYA("guangya", ""),
    ALIYUN("aliyun", "root"),
    LANZOU("lanzou", "-1"),
    TIANYI("tianyi", "root")
}

@Parcelize
data class CloudDriveAuthority(
    val driveType: CloudDriveType,
    val accountKey: String
) : Parcelable {
    fun toUriAuthority(): UriAuthority =
        UriAuthority(accountKey.ifEmpty { null }, driveType.schemeTag, null)

    override fun toString(): String = "${driveType.schemeTag}:$accountKey"

    companion object {
        fun fromUri(uri: URI): CloudDriveAuthority {
            val host = uri.host.orEmpty()
            val exactType = CloudDriveType.entries.firstOrNull {
                it.schemeTag.equals(host, ignoreCase = true)
            }
            if (exactType != null) {
                return CloudDriveAuthority(exactType, uri.userInfo.orEmpty())
            }
            return fromUriHost(host)
        }

        fun fromUriHost(host: String): CloudDriveAuthority {
            val dotIndex = host.indexOf('.')
            require(dotIndex > 0) { "Invalid cloud drive authority host: $host" }
            val tag = host.substring(0, dotIndex)
            val key = host.substring(dotIndex + 1)
            val type = CloudDriveType.entries.firstOrNull {
                it.schemeTag.equals(tag, ignoreCase = true)
            } ?: throw IllegalArgumentException("Unknown cloud drive type: $tag")
            return CloudDriveAuthority(type, key)
        }
    }
}

data class CloudCredentials(
    val token: String,
    val refreshToken: String = "",
    val deviceId: String = "",
    val deviceSign: String = ""
)

interface CloudDriveAuthenticator {
    fun getCredentials(authority: CloudDriveAuthority): CloudCredentials?
    fun updateCredentials(authority: CloudDriveAuthority, credentials: CloudCredentials)
}

data class CloudNode(
    val id: String,
    val name: String,
    val isDirectory: Boolean,
    val size: Long,
    val lastModified: Instant,
    val parentId: String?,
    val extraMeta: String = "",
    val contentMd5: String? = null
)

private val MD5_HEX_REGEX = Regex("^[0-9a-f]{32}$")

internal fun normalizeMd5(raw: String?): String? {
    val cleaned = raw?.trim()?.trim('"')?.lowercase() ?: return null
    return cleaned.takeIf { MD5_HEX_REGEX.matches(it) }
}

data class CloudDownloadSpec(
    val url: String,
    val headers: Map<String, String>,
    val size: Long
)

data class CloudQuotaInfo(
    val totalBytes: Long?,
    val usedBytes: Long?
)

data class CloudAccountInfo(
    val displayName: String,
    val accountId: String
)

internal interface CloudDriveBackend {
    val driveType: CloudDriveType

    @Throws(IOException::class)
    fun verifyAccount(credentials: CloudCredentials): Pair<CloudAccountInfo, CloudCredentials>

    @Throws(IOException::class)
    fun fetchQuota(authority: CloudDriveAuthority, credentials: CloudCredentials): CloudQuotaInfo?

    @Throws(IOException::class)
    fun listDirectory(
        authority: CloudDriveAuthority,
        credentials: CloudCredentials,
        parentId: String
    ): List<CloudNode>

    @Throws(IOException::class)
    fun createDirectory(
        authority: CloudDriveAuthority,
        credentials: CloudCredentials,
        parentId: String,
        name: String
    ): CloudNode

    @Throws(IOException::class)
    fun delete(authority: CloudDriveAuthority, credentials: CloudCredentials, node: CloudNode)

    @Throws(IOException::class)
    fun rename(
        authority: CloudDriveAuthority,
        credentials: CloudCredentials,
        node: CloudNode,
        newName: String
    )

    @Throws(IOException::class)
    fun move(
        authority: CloudDriveAuthority,
        credentials: CloudCredentials,
        node: CloudNode,
        targetParentId: String
    )

    @Throws(IOException::class)
    fun getDownloadSpec(
        authority: CloudDriveAuthority,
        credentials: CloudCredentials,
        node: CloudNode
    ): CloudDownloadSpec

    @Throws(IOException::class)
    fun uploadFile(
        authority: CloudDriveAuthority,
        credentials: CloudCredentials,
        parentId: String,
        fileName: String,
        localFile: File,
        mimeType: String,
        onProgress: ((Long) -> Unit)? = null
    )
}
