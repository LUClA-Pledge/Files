/*
 * Copyright (c) 2019 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.storage

import android.os.Build
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.parcelize.Parcelize
import me.zhanghai.android.files.R
import me.zhanghai.android.files.app.Destination
import me.zhanghai.android.files.app.LocalNavigator
import me.zhanghai.android.files.file.asExternalStorageUri
import me.zhanghai.android.files.provider.clouddrive.CloudDriveType
import me.zhanghai.android.files.provider.document.resolver.ExternalStorageProviderHacks

@Parcelize
data object AddStorageDestination : Destination {
    override val isDialog: Boolean
        get() = true

    @Composable
    override fun Content() {
        val navigator = LocalNavigator.current
        AddStorageDialog(onAdd = navigator::replace, onDismissRequest = navigator::goBack)
    }
}

private val BASE_STORAGE_TYPES = listOfNotNull(
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        R.string.storage_add_storage_android_data to AddExternalStorageShortcutDestination(
            R.string.storage_add_storage_android_data,
            ExternalStorageProviderHacks.DOCUMENT_URI_ANDROID_DATA.asExternalStorageUri()
        )
    } else null,
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        R.string.storage_add_storage_android_obb to AddExternalStorageShortcutDestination(
            R.string.storage_add_storage_android_obb,
            ExternalStorageProviderHacks.DOCUMENT_URI_ANDROID_OBB.asExternalStorageUri()
        )
    } else null,
    R.string.storage_add_storage_document_tree to AddDocumentTreeDestination,
    R.string.storage_add_storage_ftp_server to EditFtpServerDestination(),
    R.string.storage_add_storage_sftp_server to EditSftpServerDestination(),
    R.string.storage_add_storage_smb_server to AddLanSmbServerDestination,
    R.string.storage_add_storage_webdav_server to EditWebDavServerDestination(),
    R.string.storage_add_storage_s3_server to EditS3ServerDestination()
)

private val CLOUD_DRIVE_STORAGE_TYPES = listOf(
    R.string.storage_add_storage_google_drive to EditGoogleDriveDestination(),
    R.string.storage_add_storage_quark_drive to EditCloudDriveDestination(CloudDriveType.QUARK),
    R.string.storage_add_storage_pan123_drive to EditCloudDriveDestination(CloudDriveType.PAN123),
    R.string.storage_add_storage_uc_drive to EditCloudDriveDestination(CloudDriveType.UC),
    R.string.storage_add_storage_guangya_drive to EditCloudDriveDestination(CloudDriveType.GUANGYA),
    R.string.storage_add_storage_aliyun_drive to EditCloudDriveDestination(CloudDriveType.ALIYUN),
    R.string.storage_add_storage_lanzou_drive to EditCloudDriveDestination(CloudDriveType.LANZOU),
    R.string.storage_add_storage_tianyi_drive to EditCloudDriveDestination(CloudDriveType.TIANYI)
)

@Composable
private fun AddStorageDialog(onAdd: (Destination) -> Unit, onDismissRequest: () -> Unit) {
    var cloudDrivesExpanded by rememberSaveable { mutableStateOf(false) }
    val arrowRotation by animateFloatAsState(if (cloudDrivesExpanded) 90f else 0f)
    AlertDialog(
        onDismissRequest = onDismissRequest,
        confirmButton = {},
        title = { Text(stringResource(R.string.storage_add_storage_title)) },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                for ((titleRes, destination) in BASE_STORAGE_TYPES) {
                    Text(
                        text = stringResource(titleRes),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onAdd(destination) }
                            .padding(vertical = 12.dp),
                        style = MaterialTheme.typography.bodyLarge
                    )
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { cloudDrivesExpanded = !cloudDrivesExpanded }
                        .padding(vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = stringResource(R.string.storage_add_storage_cloud_drives),
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodyLarge
                    )
                    Icon(
                        painter = painterResource(R.drawable.arrow_end_icon_white_24dp),
                        contentDescription = null,
                        modifier = Modifier.rotate(arrowRotation)
                    )
                }
                AnimatedVisibility(visible = cloudDrivesExpanded) {
                    Column {
                        for ((titleRes, destination) in CLOUD_DRIVE_STORAGE_TYPES) {
                            Text(
                                text = stringResource(titleRes),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { onAdd(destination) }
                                    .padding(start = 16.dp, top = 12.dp, bottom = 12.dp),
                                style = MaterialTheme.typography.bodyLarge
                            )
                        }
                    }
                }
            }
        }
    )
}
