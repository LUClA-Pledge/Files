/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.storage

import android.content.Context
import androidx.annotation.DrawableRes
import java8.nio.file.Path
import kotlinx.parcelize.Parcelize
import me.zhanghai.android.files.R
import me.zhanghai.android.files.app.Destination
import me.zhanghai.android.files.provider.s3.S3Authentication
import me.zhanghai.android.files.provider.s3.S3Authority
import me.zhanghai.android.files.provider.s3.S3Authenticator
import me.zhanghai.android.files.provider.s3.createS3RootPath
import me.zhanghai.android.files.settings.Settings
import kotlin.random.Random

@Parcelize
class S3Server(
    override val id: Long,
    override val customName: String?,
    val authority: S3Authority,
    val authentication: S3Authentication,
    val relativePath: String
) : Storage() {
    constructor(
        id: Long?,
        customName: String?,
        authority: S3Authority,
        authentication: S3Authentication,
        relativePath: String
    ) : this(id ?: Random.nextLong(), customName, authority, authentication, relativePath)

    override val iconRes: Int
        @DrawableRes
        get() = R.drawable.cloud_icon_white_24dp

    override fun getDefaultName(context: Context): String =
        if (relativePath.isNotEmpty()) "${authority.bucket}/$relativePath" else authority.bucket

    override val description: String
        get() = authority.toString()

    override val path: Path
        get() = if (relativePath.isNotEmpty()) {
            authority.createS3RootPath().resolve(relativePath.trim('/'))
        } else {
            authority.createS3RootPath()
        }

    override fun createEditDestination(): Destination = EditS3ServerDestination(this)
}

object S3ServerAuthenticator : S3Authenticator {
    private val transientServers = mutableSetOf<S3Server>()

    override fun getAuthentication(authority: S3Authority): S3Authentication? {
        val server = synchronized(transientServers) {
            transientServers.find { it.authority == authority }
        } ?: Settings.STORAGES.value.find {
            it is S3Server && it.authority == authority
        } as S3Server?
        return server?.authentication
    }

    fun addTransientServer(server: S3Server) {
        synchronized(transientServers) { transientServers += server }
    }

    fun removeTransientServer(server: S3Server) {
        synchronized(transientServers) { transientServers -= server }
    }
}
