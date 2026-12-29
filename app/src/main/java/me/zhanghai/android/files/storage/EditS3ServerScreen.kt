/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.storage

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.AssistChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.parcelize.Parcelize
import me.zhanghai.android.files.R
import me.zhanghai.android.files.app.Destination
import me.zhanghai.android.files.app.LocalNavigator
import me.zhanghai.android.files.provider.s3.S3Authentication
import me.zhanghai.android.files.provider.s3.S3Authority
import me.zhanghai.android.files.provider.s3.S3Client
import me.zhanghai.android.files.ui.FormErrors
import me.zhanghai.android.files.ui.FormPasswordField
import me.zhanghai.android.files.ui.FormTextField
import me.zhanghai.android.files.ui.rememberFormFieldState
import me.zhanghai.android.files.util.ActionState
import me.zhanghai.android.files.util.isFinished
import me.zhanghai.android.files.util.isReady
import me.zhanghai.android.files.util.takeIfNotEmpty

@Parcelize
data class EditS3ServerDestination(val server: S3Server? = null) : Destination {
    @Composable
    override fun Content() {
        val navigator = LocalNavigator.current
        EditS3ServerScreen(
            server = server,
            onFinish = navigator::goBack,
            onCancel = navigator::goBack
        )
    }
}

class EditS3ServerViewModel : ViewModel() {
    private val _connectState = MutableStateFlow<ActionState<S3Server, Unit>>(ActionState.Ready())
    val connectState = _connectState.asStateFlow()

    fun connect(server: S3Server) {
        viewModelScope.launch {
            check(_connectState.value.isReady)
            _connectState.value = ActionState.Running(server)
            _connectState.value = try {
                runInterruptible(Dispatchers.IO) {
                    S3ServerAuthenticator.addTransientServer(server)
                    try {
                        S3Client.testConnection(server.authority, server.authentication)
                    } finally {
                        S3ServerAuthenticator.removeTransientServer(server)
                    }
                }
                ActionState.Success(server, Unit)
            } catch (e: Exception) {
                ActionState.Error(server, e)
            }
        }
    }

    fun finishConnecting() {
        viewModelScope.launch {
            check(_connectState.value.isFinished)
            _connectState.value = ActionState.Ready()
        }
    }
}

private data class S3Preset(
    val labelRes: Int,
    val endpoint: String,
    val region: String,
    val useHttps: Boolean,
    val pathStyle: Boolean,
    val defaultName: String
)

private val S3_PRESETS = listOf(
    S3Preset(
        R.string.storage_s3_preset_b2,
        "s3.us-west-004.backblazeb2.com", "us-west-004", useHttps = true, pathStyle = true,
        defaultName = "Backblaze B2"
    ),
    S3Preset(
        R.string.storage_s3_preset_r2,
        "<account_id>.r2.cloudflarestorage.com", "auto", useHttps = true, pathStyle = true,
        defaultName = "Cloudflare R2"
    ),
    S3Preset(
        R.string.storage_s3_preset_oss,
        "oss-cn-hangzhou.aliyuncs.com", "oss-cn-hangzhou", useHttps = true, pathStyle = false,
        defaultName = "阿里云 OSS"
    ),
    S3Preset(
        R.string.storage_s3_preset_cos,
        "cos.ap-guangzhou.myqcloud.com", "ap-guangzhou", useHttps = true, pathStyle = false,
        defaultName = "腾讯云 COS"
    ),
    S3Preset(
        R.string.storage_s3_preset_aws,
        "s3.us-east-1.amazonaws.com", "us-east-1", useHttps = true, pathStyle = false,
        defaultName = "AWS S3"
    ),
    S3Preset(
        R.string.storage_s3_preset_minio,
        "192.168.1.100:9000", "us-east-1", useHttps = false, pathStyle = true,
        defaultName = "MinIO"
    )
)

@Composable
private fun EditS3ServerScreen(
    server: S3Server?,
    onFinish: () -> Unit,
    onCancel: () -> Unit
) {
    val viewModel = viewModel { EditS3ServerViewModel() }
    val connectState by viewModel.connectState.collectAsStateWithLifecycle()

    val endpointField = rememberFormFieldState(server?.authority?.endpoint.orEmpty())
    val regionField = rememberFormFieldState(server?.authority?.region ?: "us-east-1")
    val bucketField = rememberFormFieldState(server?.authority?.bucket.orEmpty())
    val accessKeyField = rememberFormFieldState(server?.authentication?.accessKeyId.orEmpty())
    val secretKeyField = rememberFormFieldState(server?.authentication?.secretAccessKey.orEmpty())
    val pathField = rememberFormFieldState(server?.relativePath.orEmpty())
    val nameField = rememberFormFieldState(server?.customName.orEmpty())
    var useHttps by rememberSaveable { mutableStateOf(server?.authority?.useHttps ?: true) }
    var pathStyle by rememberSaveable { mutableStateOf(server?.authority?.pathStyle ?: true) }

    fun getServerOrSetErrors(): S3Server? {
        val errors = FormErrors()
        val endpoint = endpointField.text.trim()
            .removePrefix("https://")
            .removePrefix("http://")
            .trimEnd('/')
        if (endpoint.isEmpty()) {
            errors.set(endpointField, R.string.storage_edit_s3_endpoint_error_empty)
        }
        val region = regionField.text.trim().ifEmpty { "us-east-1" }
        val bucket = bucketField.text.trim()
        if (bucket.isEmpty()) {
            errors.set(bucketField, R.string.storage_edit_s3_bucket_error_empty)
        }
        val accessKey = accessKeyField.text.trim()
        if (accessKey.isEmpty()) {
            errors.set(accessKeyField, R.string.storage_edit_s3_access_key_error_empty)
        }
        val secretKey = secretKeyField.text.trim()
        if (secretKey.isEmpty()) {
            errors.set(secretKeyField, R.string.storage_edit_s3_secret_key_error_empty)
        }
        if (!errors.check()) return null

        val authority = S3Authority(
            endpoint = endpoint,
            region = region,
            bucket = bucket,
            useHttps = useHttps,
            pathStyle = pathStyle
        )
        return S3Server(
            id = server?.id,
            customName = nameField.text.takeIfNotEmpty(),
            authority = authority,
            authentication = S3Authentication(accessKey, secretKey),
            relativePath = pathField.text.trim().trim('/')
        )
    }

    EditServerScreen(
        title = stringResource(
            if (server != null) R.string.storage_edit_s3_title_edit
            else R.string.storage_edit_s3_title_add
        ),
        server = server,
        addText = stringResource(R.string.storage_edit_webdav_server_add),
        connectAndAddText = stringResource(R.string.storage_edit_webdav_server_connect_and_add),
        connectState = connectState,
        onConnect = viewModel::connect,
        onFinishConnecting = viewModel::finishConnecting,
        getServerOrSetErrors = ::getServerOrSetErrors,
        onFinish = onFinish,
        onCancel = onCancel
    ) {
        if (server == null) {
            Text(
                text = stringResource(R.string.storage_presets_label),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                for (preset in S3_PRESETS) {
                    AssistChip(
                        onClick = {
                            endpointField.textFieldState.setTextAndPlaceCursorAtEnd(preset.endpoint)
                            regionField.textFieldState.setTextAndPlaceCursorAtEnd(preset.region)
                            useHttps = preset.useHttps
                            pathStyle = preset.pathStyle
                            nameField.textFieldState.setTextAndPlaceCursorAtEnd(preset.defaultName)
                        },
                        label = { Text(stringResource(preset.labelRes)) }
                    )
                }
            }
        }
        FormTextField(
            field = endpointField,
            label = stringResource(R.string.storage_edit_s3_endpoint),
            placeholder = "s3.us-west-004.backblazeb2.com",
            keyboardType = KeyboardType.Uri
        )
        FormTextField(
            field = regionField,
            label = stringResource(R.string.storage_edit_s3_region),
            placeholder = "us-west-004"
        )
        FormTextField(
            field = bucketField,
            label = stringResource(R.string.storage_edit_s3_bucket)
        )
        FormTextField(
            field = accessKeyField,
            label = stringResource(R.string.storage_edit_s3_access_key)
        )
        FormPasswordField(
            field = secretKeyField,
            label = stringResource(R.string.storage_edit_s3_secret_key)
        )
        FormTextField(
            field = pathField,
            label = stringResource(R.string.storage_edit_webdav_server_path),
            placeholder = stringResource(R.string.storage_edit_webdav_server_path_placeholder),
            keyboardType = KeyboardType.Uri
        )
        FormTextField(
            field = nameField,
            label = stringResource(R.string.storage_edit_webdav_server_name),
            placeholder = bucketField.text.takeIfNotEmpty()
                ?: stringResource(R.string.storage_edit_s3_title_add)
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = stringResource(R.string.storage_edit_s3_use_https),
                style = MaterialTheme.typography.bodyLarge
            )
            Switch(checked = useHttps, onCheckedChange = { useHttps = it })
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = stringResource(R.string.storage_edit_s3_path_style),
                style = MaterialTheme.typography.bodyLarge
            )
            Switch(checked = pathStyle, onCheckedChange = { pathStyle = it })
        }
    }
}
