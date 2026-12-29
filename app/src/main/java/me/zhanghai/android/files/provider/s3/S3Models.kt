/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.provider.s3

import android.os.Parcelable
import kotlinx.parcelize.Parcelize
import me.zhanghai.android.files.provider.common.UriAuthority
import java.time.Instant

@Parcelize
data class S3Authority(
    val endpoint: String,
    val region: String,
    val bucket: String,
    val useHttps: Boolean = true,
    val pathStyle: Boolean = true
) : Parcelable {
    val normalizedEndpoint: String
        get() = endpoint.trim()
            .removePrefix("https://")
            .removePrefix("http://")
            .trimEnd('/')

    val host: String
        get() = normalizedEndpoint.substringBefore(':')

    val port: Int
        get() = normalizedEndpoint.substringAfter(':', "").toIntOrNull()
            ?: if (useHttps) 443 else 80

    val scheme: String
        get() = if (useHttps) "https" else "http"

    fun toUriAuthority(): UriAuthority {
        val userInfo = listOf(
            bucket,
            region,
            if (useHttps) "1" else "0",
            if (pathStyle) "1" else "0"
        ).joinToString(":")
        val defaultPort = if (useHttps) 443 else 80
        return UriAuthority(userInfo, host, if (port != defaultPort) port else null)
    }

    override fun toString(): String = "$bucket@$normalizedEndpoint"

    companion object {
        fun fromUri(host: String, port: Int, userInfo: String?): S3Authority {
            val parts = userInfo.orEmpty().split(':')
            val bucket = parts.getOrNull(0).orEmpty()
            val region = parts.getOrNull(1).orEmpty().ifEmpty { "us-east-1" }
            val useHttps = parts.getOrNull(2) != "0"
            val pathStyle = parts.getOrNull(3) != "0"
            val defaultPort = if (useHttps) 443 else 80
            val endpoint = if (port != -1 && port != defaultPort) "$host:$port" else host
            return S3Authority(endpoint, region, bucket, useHttps, pathStyle)
        }
    }
}

@Parcelize
data class S3Authentication(
    val accessKeyId: String,
    val secretAccessKey: String
) : Parcelable

interface S3Authenticator {
    fun getAuthentication(authority: S3Authority): S3Authentication?
}

data class S3ObjectEntry(
    val key: String,
    val name: String,
    val isDirectory: Boolean,
    val size: Long,
    val lastModified: Instant,
    val etag: String? = null
)
