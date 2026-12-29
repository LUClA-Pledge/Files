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
import me.zhanghai.android.files.provider.gdrive.GoogleDriveAuthenticator
import me.zhanghai.android.files.provider.gdrive.GoogleDriveAuthority
import me.zhanghai.android.files.provider.gdrive.createGoogleDriveRootPath
import me.zhanghai.android.files.settings.Settings
import java.util.concurrent.ConcurrentHashMap
import kotlin.random.Random

@Parcelize
class GoogleDriveStorage(
    override val id: Long,
    override val customName: String?,
    val authority: GoogleDriveAuthority,
    val accessToken: String
) : Storage() {
    constructor(
        id: Long?,
        customName: String?,
        authority: GoogleDriveAuthority,
        accessToken: String
    ) : this(id ?: Random.nextLong(), customName, authority, accessToken)

    override val iconRes: Int
        @DrawableRes
        get() = R.drawable.cloud_icon_white_24dp

    override fun getDefaultName(context: Context): String =
        context.getString(R.string.storage_google_drive_default_name)

    override val description: String
        get() = authority.accountEmail.ifEmpty { "Google Drive" }

    override val path: Path
        get() = authority.createGoogleDriveRootPath()

    override fun createEditDestination(): Destination = EditGoogleDriveDestination(this)
}

object GoogleDriveStorageAuthenticator : GoogleDriveAuthenticator {
    private val runtimeTokens = ConcurrentHashMap<GoogleDriveAuthority, String>()

    override fun getAccessToken(authority: GoogleDriveAuthority): String? {
        runtimeTokens[authority]?.let { return it }
        val storage = Settings.STORAGES.value.find {
            it is GoogleDriveStorage && it.authority == authority
        } as GoogleDriveStorage?
        return storage?.accessToken?.takeIf { it.isNotBlank() }
    }

    override fun updateAccessToken(authority: GoogleDriveAuthority, newToken: String) {
        runtimeTokens[authority] = newToken
        val existing = Settings.STORAGES.value.find {
            it is GoogleDriveStorage && it.authority == authority
        } as GoogleDriveStorage? ?: return
        Storages.replace(
            GoogleDriveStorage(existing.id, existing.customName, existing.authority, newToken)
        )
    }
}
