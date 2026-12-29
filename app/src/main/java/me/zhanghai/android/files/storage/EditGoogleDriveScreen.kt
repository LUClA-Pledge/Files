/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.storage

import android.app.Activity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.parcelize.Parcelize
import me.zhanghai.android.files.BuildConfig
import me.zhanghai.android.files.R
import me.zhanghai.android.files.app.Destination
import me.zhanghai.android.files.app.LocalNavigator
import me.zhanghai.android.files.provider.gdrive.GoogleDriveAuth
import me.zhanghai.android.files.provider.gdrive.GoogleDriveAuthResult
import me.zhanghai.android.files.provider.gdrive.GoogleDriveAuthority
import me.zhanghai.android.files.provider.gdrive.GoogleDriveClient
import me.zhanghai.android.files.ui.AppScaffold
import me.zhanghai.android.files.ui.FormTextField
import me.zhanghai.android.files.ui.rememberFormFieldState
import me.zhanghai.android.files.util.showToast
import me.zhanghai.android.files.util.takeIfNotEmpty

@Parcelize
data class EditGoogleDriveDestination(val storage: GoogleDriveStorage? = null) : Destination {
    @Composable
    override fun Content() {
        val navigator = LocalNavigator.current
        EditGoogleDriveScreen(
            storage = storage,
            onFinish = navigator::goBack,
            onCancel = navigator::goBack
        )
    }
}

@Composable
private fun EditGoogleDriveScreen(
    storage: GoogleDriveStorage?,
    onFinish: () -> Unit,
    onCancel: () -> Unit
) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()

    val nameField = rememberFormFieldState(storage?.customName.orEmpty())
    var accountEmail by rememberSaveable { mutableStateOf(storage?.authority?.accountEmail.orEmpty()) }
    var accessToken by rememberSaveable { mutableStateOf(storage?.accessToken.orEmpty()) }
    var isAuthorizing by rememberSaveable { mutableStateOf(false) }
    var errorMessage by rememberSaveable { mutableStateOf<String?>(null) }

    fun finalizeWithToken(token: String) {
        coroutineScope.launch {
            isAuthorizing = true
            errorMessage = null
            try {
                val info = withContext(Dispatchers.IO) {
                    GoogleDriveClient.fetchAccountInfo(token)
                }
                val resolvedEmail = info.emailAddress.ifBlank {
                    accountEmail.ifBlank { "google-drive" }
                }
                accountEmail = resolvedEmail
                accessToken = token
                val authority = GoogleDriveAuthority(resolvedEmail)
                GoogleDriveStorageAuthenticator.updateAccessToken(authority, token)
                val saved = GoogleDriveStorage(
                    id = storage?.id,
                    customName = nameField.text.takeIfNotEmpty(),
                    authority = authority,
                    accessToken = token
                )
                Storages.addOrReplace(saved)
                onFinish()
            } catch (e: Exception) {
                errorMessage = e.message ?: e.toString()
            } finally {
                isAuthorizing = false
            }
        }
    }

    val authLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            try {
                val token = GoogleDriveAuth.extractAccessToken(context, result.data)
                finalizeWithToken(token)
            } catch (e: Exception) {
                isAuthorizing = false
                errorMessage = e.message ?: e.toString()
            }
        } else {
            isAuthorizing = false
            context.showToast(R.string.storage_google_drive_auth_cancelled)
        }
    }

    fun startAuthorization() {
        coroutineScope.launch {
            isAuthorizing = true
            errorMessage = null
            try {
                when (val outcome = GoogleDriveAuth.authorize(context)) {
                    is GoogleDriveAuthResult.Authorized -> finalizeWithToken(outcome.accessToken)
                    is GoogleDriveAuthResult.NeedsResolution -> {
                        val req = IntentSenderRequest.Builder(outcome.pendingIntent).build()
                        authLauncher.launch(req)
                    }
                }
            } catch (e: Exception) {
                isAuthorizing = false
                errorMessage = e.message ?: e.toString()
            }
        }
    }

    AppScaffold(
        title = stringResource(
            if (storage != null) R.string.storage_edit_google_drive_title_edit
            else R.string.storage_edit_google_drive_title_add
        )
    ) { contentPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(contentPadding)
                .consumeWindowInsets(contentPadding)
                .imePadding()
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                FormTextField(
                    field = nameField,
                    label = stringResource(R.string.storage_edit_webdav_server_name),
                    placeholder = stringResource(R.string.storage_google_drive_default_name)
                )

                if (accountEmail.isNotBlank()) {
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceContainerLow
                        ),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.storage_google_drive_account_label),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                text = accountEmail,
                                style = MaterialTheme.typography.bodyLarge
                            )
                        }
                    }
                }

                if (isAuthorizing) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 8.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        CircularProgressIndicator()
                    }
                } else {
                    if (storage == null) {
                        Button(
                            onClick = ::startAuthorization,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(stringResource(R.string.storage_google_drive_sign_in))
                        }
                    } else {
                        OutlinedButton(
                            onClick = ::startAuthorization,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(stringResource(R.string.storage_google_drive_reauthorize))
                        }
                    }
                }

                errorMessage?.let { msg ->
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer
                        ),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = msg,
                            modifier = Modifier.padding(12.dp),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer
                        )
                    }
                }

                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = stringResource(
                        R.string.storage_google_drive_setup_hint,
                        BuildConfig.APPLICATION_ID
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Row(modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)) {
                if (storage != null) {
                    TextButton(
                        onClick = {
                            Storages.remove(storage)
                            onFinish()
                        },
                        enabled = !isAuthorizing
                    ) {
                        Text(stringResource(R.string.remove))
                    }
                }
                Spacer(modifier = Modifier.weight(1f))
                TextButton(onClick = onCancel) {
                    Text(stringResource(android.R.string.cancel))
                }
                if (storage != null) {
                    TextButton(
                        onClick = {
                            val updated = GoogleDriveStorage(
                                id = storage.id,
                                customName = nameField.text.takeIfNotEmpty(),
                                authority = storage.authority,
                                accessToken = accessToken
                            )
                            Storages.addOrReplace(updated)
                            onFinish()
                        },
                        enabled = !isAuthorizing
                    ) {
                        Text(stringResource(R.string.save))
                    }
                }
            }
        }
    }
}
