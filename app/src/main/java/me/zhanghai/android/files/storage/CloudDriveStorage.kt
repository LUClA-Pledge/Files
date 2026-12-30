package me.zhanghai.android.files.storage

import android.content.Context
import androidx.annotation.DrawableRes
import java8.nio.file.Path
import kotlinx.parcelize.Parcelize
import me.zhanghai.android.files.R
import me.zhanghai.android.files.app.Destination
import me.zhanghai.android.files.provider.clouddrive.CloudCredentials
import me.zhanghai.android.files.provider.clouddrive.CloudDriveAuthenticator
import me.zhanghai.android.files.provider.clouddrive.CloudDriveAuthority
import me.zhanghai.android.files.provider.clouddrive.CloudDriveType
import me.zhanghai.android.files.provider.clouddrive.createCloudDriveRootPath
import me.zhanghai.android.files.settings.Settings
import java.util.concurrent.ConcurrentHashMap
import kotlin.random.Random

@Parcelize
class CloudDriveStorage(
    override val id: Long,
    override val customName: String?,
    val authority: CloudDriveAuthority,
    val token: String,
    val refreshToken: String = "",
    val deviceId: String = "",
    val deviceSign: String = ""
) : Storage() {
    constructor(
        id: Long?,
        customName: String?,
        authority: CloudDriveAuthority,
        token: String,
        refreshToken: String = "",
        deviceId: String = "",
        deviceSign: String = ""
    ) : this(
        id ?: Random.nextLong(),
        customName,
        authority,
        token,
        refreshToken,
        deviceId,
        deviceSign
    )

    override val iconRes: Int
        @DrawableRes
        get() = R.drawable.cloud_icon_white_24dp

    override fun getDefaultName(context: Context): String = when (authority.driveType) {
        CloudDriveType.QUARK -> context.getString(R.string.storage_quark_drive_default_name)
        CloudDriveType.UC -> context.getString(R.string.storage_uc_drive_default_name)
        CloudDriveType.PAN123 -> context.getString(R.string.storage_pan123_drive_default_name)
        CloudDriveType.GUANGYA -> context.getString(R.string.storage_guangya_drive_default_name)
        CloudDriveType.ALIYUN -> context.getString(R.string.storage_aliyun_drive_default_name)
        CloudDriveType.LANZOU -> context.getString(R.string.storage_lanzou_drive_default_name)
        CloudDriveType.TIANYI -> context.getString(R.string.storage_tianyi_drive_default_name)
    }

    override val description: String
        get() = authority.accountKey.ifEmpty { authority.driveType.schemeTag }

    override val path: Path
        get() = authority.createCloudDriveRootPath()

    override fun createEditDestination(): Destination =
        EditCloudDriveDestination(authority.driveType, this)
}

object CloudDriveStorageAuthenticator : CloudDriveAuthenticator {
    private val runtimeCredentials = ConcurrentHashMap<CloudDriveAuthority, CloudCredentials>()

    override fun getCredentials(authority: CloudDriveAuthority): CloudCredentials? {
        runtimeCredentials[authority]?.let { return it }
        val storage = Settings.STORAGES.value.find {
            it is CloudDriveStorage && it.authority == authority
        } as CloudDriveStorage? ?: return null
        if (storage.token.isBlank()) return null
        return CloudCredentials(
            token = storage.token,
            refreshToken = storage.refreshToken,
            deviceId = storage.deviceId,
            deviceSign = storage.deviceSign
        )
    }

    fun removeCredentials(authority: CloudDriveAuthority) {
        runtimeCredentials.remove(authority)
    }

    override fun updateCredentials(authority: CloudDriveAuthority, credentials: CloudCredentials) {
        runtimeCredentials[authority] = credentials
        val existing = Settings.STORAGES.value.find {
            it is CloudDriveStorage && it.authority == authority
        } as CloudDriveStorage? ?: return
        Storages.replace(
            CloudDriveStorage(
                id = existing.id,
                customName = existing.customName,
                authority = existing.authority,
                token = credentials.token,
                refreshToken = credentials.refreshToken,
                deviceId = credentials.deviceId,
                deviceSign = credentials.deviceSign
            )
        )
    }
}
