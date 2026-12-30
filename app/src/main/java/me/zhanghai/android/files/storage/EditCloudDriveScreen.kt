/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.storage

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.parcelize.Parcelize
import me.zhanghai.android.files.R
import me.zhanghai.android.files.app.Destination
import me.zhanghai.android.files.app.LocalNavigator
import me.zhanghai.android.files.provider.clouddrive.CloudCredentials
import me.zhanghai.android.files.provider.clouddrive.CloudDriveAuthority
import me.zhanghai.android.files.provider.clouddrive.CloudDriveClient
import me.zhanghai.android.files.provider.clouddrive.CloudDriveType
import me.zhanghai.android.files.provider.clouddrive.LanzouBackend
import me.zhanghai.android.files.provider.clouddrive.QuarkUcCookieUtil
import me.zhanghai.android.files.provider.clouddrive.TianyiBackend
import me.zhanghai.android.files.ui.AppScaffold
import me.zhanghai.android.files.ui.FormTextField
import me.zhanghai.android.files.ui.rememberFormFieldState
import me.zhanghai.android.files.util.takeIfNotEmpty

@Parcelize
data class EditCloudDriveDestination(
    val driveType: CloudDriveType,
    val storage: CloudDriveStorage? = null
) : Destination {
    @Composable
    override fun Content() {
        val navigator = LocalNavigator.current
        EditCloudDriveScreen(
            driveType = driveType,
            storage = storage,
            onFinish = navigator::goBack,
            onCancel = navigator::goBack
        )
    }
}

private enum class AuthMode {
    WEB_LOGIN,
    PASSWORD_LOGIN,
    IMPORT_TOKEN
}

@Composable
private fun EditCloudDriveScreen(
    driveType: CloudDriveType,
    storage: CloudDriveStorage?,
    onFinish: () -> Unit,
    onCancel: () -> Unit
) {
    val coroutineScope = rememberCoroutineScope()
    val nameField = rememberFormFieldState(storage?.customName.orEmpty())

    val modes = remember(driveType) {
        when (driveType) {
            CloudDriveType.QUARK, CloudDriveType.UC, CloudDriveType.ALIYUN,
            CloudDriveType.LANZOU, CloudDriveType.TIANYI ->
                listOf(AuthMode.WEB_LOGIN, AuthMode.IMPORT_TOKEN)
            CloudDriveType.PAN123 -> listOf(AuthMode.PASSWORD_LOGIN, AuthMode.WEB_LOGIN, AuthMode.IMPORT_TOKEN)
            CloudDriveType.GUANGYA -> listOf(AuthMode.WEB_LOGIN, AuthMode.PASSWORD_LOGIN, AuthMode.IMPORT_TOKEN)
        }
    }
    var selectedModeIndex by rememberSaveable {
        mutableIntStateOf(if (storage != null) modes.indexOf(AuthMode.IMPORT_TOKEN).coerceAtLeast(0) else 0)
    }
    val activeMode = modes.getOrElse(selectedModeIndex) { modes.first() }

    var accountInput by rememberSaveable { mutableStateOf("") }
    var passwordInput by rememberSaveable { mutableStateOf("") }
    var tokenInput by rememberSaveable { mutableStateOf(storage?.token.orEmpty()) }
    var refreshTokenInput by rememberSaveable { mutableStateOf(storage?.refreshToken.orEmpty()) }
    var deviceIdState by rememberSaveable { mutableStateOf(storage?.deviceId.orEmpty()) }
    var deviceSignState by rememberSaveable { mutableStateOf(storage?.deviceSign.orEmpty()) }

    var isBusy by rememberSaveable { mutableStateOf(false) }
    var errorMessage by rememberSaveable { mutableStateOf<String?>(null) }
    var showWebLoginDialog by rememberSaveable { mutableStateOf(false) }

    fun verifyAndSave(creds: CloudCredentials) {
        coroutineScope.launch {
            isBusy = true
            errorMessage = null
            try {
                val (accountInfo, updatedCreds) = withContext(Dispatchers.IO) {
                    CloudDriveClient.verifyAccount(driveType, creds)
                }
                val key = storage?.authority?.accountKey?.takeIf { it.isNotBlank() }
                    ?: accountInfo.displayName.ifBlank { accountInfo.accountId }
                val authority = CloudDriveAuthority(driveType, key)
                CloudDriveStorageAuthenticator.updateCredentials(authority, updatedCreds)
                val saved = CloudDriveStorage(
                    id = storage?.id,
                    customName = nameField.text.takeIfNotEmpty(),
                    authority = authority,
                    token = updatedCreds.token,
                    refreshToken = updatedCreds.refreshToken,
                    deviceId = updatedCreds.deviceId,
                    deviceSign = updatedCreds.deviceSign
                )
                Storages.addOrReplace(saved)
                CloudDriveClient.invalidateCache(authority)
                RemoteStorageQuotaManager.invalidateAndRefresh(saved)
                onFinish()
            } catch (e: Exception) {
                errorMessage = e.message ?: e.toString()
            } finally {
                isBusy = false
            }
        }
    }

    fun submitPasswordLogin() {
        coroutineScope.launch {
            isBusy = true
            errorMessage = null
            try {
                val creds = withContext(Dispatchers.IO) {
                    when (driveType) {
                        CloudDriveType.PAN123 -> CloudDriveClient.loginPan123(accountInput, passwordInput)
                        CloudDriveType.GUANGYA -> CloudDriveClient.loginGuangYa(accountInput, passwordInput)
                        else -> error("Password login unsupported for $driveType")
                    }
                }
                tokenInput = creds.token
                refreshTokenInput = creds.refreshToken
                deviceIdState = creds.deviceId
                deviceSignState = creds.deviceSign
                val (accountInfo, updatedCreds) = withContext(Dispatchers.IO) {
                    CloudDriveClient.verifyAccount(driveType, creds)
                }
                val key = storage?.authority?.accountKey?.takeIf { it.isNotBlank() }
                    ?: accountInfo.displayName.ifBlank { accountInfo.accountId }
                val authority = CloudDriveAuthority(driveType, key)
                CloudDriveStorageAuthenticator.updateCredentials(authority, updatedCreds)
                val saved = CloudDriveStorage(
                    id = storage?.id,
                    customName = nameField.text.takeIfNotEmpty(),
                    authority = authority,
                    token = updatedCreds.token,
                    refreshToken = updatedCreds.refreshToken,
                    deviceId = updatedCreds.deviceId,
                    deviceSign = updatedCreds.deviceSign
                )
                Storages.addOrReplace(saved)
                CloudDriveClient.invalidateCache(authority)
                RemoteStorageQuotaManager.invalidateAndRefresh(saved)
                onFinish()
            } catch (e: Exception) {
                errorMessage = e.message ?: e.toString()
                isBusy = false
            }
        }
    }

    val titleRes = when (driveType) {
        CloudDriveType.QUARK -> if (storage != null) R.string.storage_edit_quark_drive_title_edit else R.string.storage_edit_quark_drive_title_add
        CloudDriveType.UC -> if (storage != null) R.string.storage_edit_uc_drive_title_edit else R.string.storage_edit_uc_drive_title_add
        CloudDriveType.PAN123 -> if (storage != null) R.string.storage_edit_pan123_drive_title_edit else R.string.storage_edit_pan123_drive_title_add
        CloudDriveType.GUANGYA -> if (storage != null) R.string.storage_edit_guangya_drive_title_edit else R.string.storage_edit_guangya_drive_title_add
        CloudDriveType.ALIYUN -> if (storage != null) R.string.storage_edit_aliyun_drive_title_edit else R.string.storage_edit_aliyun_drive_title_add
        CloudDriveType.LANZOU -> if (storage != null) R.string.storage_edit_lanzou_drive_title_edit else R.string.storage_edit_lanzou_drive_title_add
        CloudDriveType.TIANYI -> if (storage != null) R.string.storage_edit_tianyi_drive_title_edit else R.string.storage_edit_tianyi_drive_title_add
    }
    val defaultNameRes = when (driveType) {
        CloudDriveType.QUARK -> R.string.storage_quark_drive_default_name
        CloudDriveType.UC -> R.string.storage_uc_drive_default_name
        CloudDriveType.PAN123 -> R.string.storage_pan123_drive_default_name
        CloudDriveType.GUANGYA -> R.string.storage_guangya_drive_default_name
        CloudDriveType.ALIYUN -> R.string.storage_aliyun_drive_default_name
        CloudDriveType.LANZOU -> R.string.storage_lanzou_drive_default_name
        CloudDriveType.TIANYI -> R.string.storage_tianyi_drive_default_name
    }

    AppScaffold(title = stringResource(titleRes)) { contentPadding ->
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
                    placeholder = stringResource(defaultNameRes)
                )

                if (storage != null) {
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
                                text = stringResource(R.string.storage_cloud_drive_account_label),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                text = storage.authority.accountKey,
                                style = MaterialTheme.typography.bodyLarge
                            )
                        }
                    }
                }

                PrimaryTabRow(selectedTabIndex = selectedModeIndex) {
                    modes.forEachIndexed { index, mode ->
                        val labelRes = when (mode) {
                            AuthMode.WEB_LOGIN -> R.string.storage_cloud_drive_tab_web_login
                            AuthMode.PASSWORD_LOGIN -> R.string.storage_cloud_drive_tab_password_login
                            AuthMode.IMPORT_TOKEN -> R.string.storage_cloud_drive_tab_import_token
                        }
                        Tab(
                            selected = selectedModeIndex == index,
                            onClick = {
                                selectedModeIndex = index
                                errorMessage = null
                            },
                            text = { Text(stringResource(labelRes)) }
                        )
                    }
                }

                when (activeMode) {
                    AuthMode.WEB_LOGIN -> {
                        Text(
                            text = stringResource(R.string.storage_cloud_drive_web_login_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Button(
                            onClick = { showWebLoginDialog = true },
                            enabled = !isBusy,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(stringResource(R.string.storage_cloud_drive_open_web_login))
                        }
                    }

                    AuthMode.PASSWORD_LOGIN -> {
                        OutlinedTextField(
                            value = accountInput,
                            onValueChange = { accountInput = it },
                            label = { Text(stringResource(R.string.storage_cloud_drive_account_input)) },
                            singleLine = true,
                            enabled = !isBusy,
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = passwordInput,
                            onValueChange = { passwordInput = it },
                            label = { Text(stringResource(R.string.storage_cloud_drive_password_input)) },
                            singleLine = true,
                            enabled = !isBusy,
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            modifier = Modifier.fillMaxWidth()
                        )
                        Button(
                            onClick = ::submitPasswordLogin,
                            enabled = !isBusy && accountInput.isNotBlank() && passwordInput.isNotEmpty(),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(stringResource(R.string.storage_cloud_drive_sign_in_and_save))
                        }
                    }

                    AuthMode.IMPORT_TOKEN -> {
                        val tokenLabelRes = when (driveType) {
                            CloudDriveType.QUARK, CloudDriveType.UC,
                            CloudDriveType.LANZOU, CloudDriveType.TIANYI ->
                                R.string.storage_cloud_drive_cookie_label
                            CloudDriveType.PAN123, CloudDriveType.GUANGYA,
                            CloudDriveType.ALIYUN ->
                                R.string.storage_cloud_drive_token_label
                        }
                        val tokenHintRes = when (driveType) {
                            CloudDriveType.QUARK, CloudDriveType.UC -> R.string.storage_cloud_drive_cookie_hint
                            CloudDriveType.PAN123 -> R.string.storage_cloud_drive_pan123_token_hint
                            CloudDriveType.GUANGYA -> R.string.storage_cloud_drive_guangya_token_hint
                            CloudDriveType.ALIYUN -> R.string.storage_cloud_drive_aliyun_token_hint
                            CloudDriveType.LANZOU -> R.string.storage_cloud_drive_lanzou_cookie_hint
                            CloudDriveType.TIANYI -> R.string.storage_cloud_drive_tianyi_cookie_hint
                        }
                        OutlinedTextField(
                            value = tokenInput,
                            onValueChange = { tokenInput = it },
                            label = { Text(stringResource(tokenLabelRes)) },
                            placeholder = { Text(stringResource(tokenHintRes)) },
                            minLines = 3,
                            maxLines = 6,
                            enabled = !isBusy,
                            modifier = Modifier.fillMaxWidth()
                        )
                        if (driveType == CloudDriveType.GUANGYA || driveType == CloudDriveType.ALIYUN) {
                            OutlinedTextField(
                                value = refreshTokenInput,
                                onValueChange = { refreshTokenInput = it },
                                label = { Text(stringResource(R.string.storage_cloud_drive_refresh_token_label)) },
                                singleLine = true,
                                enabled = !isBusy,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                        Button(
                            onClick = {
                                verifyAndSave(
                                    CloudCredentials(
                                        token = tokenInput.trim(),
                                        refreshToken = refreshTokenInput.trim(),
                                        deviceId = deviceIdState,
                                        deviceSign = deviceSignState
                                    )
                                )
                            },
                            enabled = !isBusy && tokenInput.isNotBlank(),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(stringResource(R.string.storage_cloud_drive_verify_and_save))
                        }
                    }
                }

                if (isBusy) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 8.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        CircularProgressIndicator()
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
            }

            Row(modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)) {
                if (storage != null) {
                    TextButton(
                        onClick = {
                            Storages.remove(storage)
                            onFinish()
                        },
                        enabled = !isBusy
                    ) {
                        Text(stringResource(R.string.remove))
                    }
                }
                Spacer(modifier = Modifier.weight(1f))
                TextButton(onClick = onCancel, enabled = !isBusy) {
                    Text(stringResource(android.R.string.cancel))
                }
                if (storage != null && activeMode != AuthMode.IMPORT_TOKEN) {
                    TextButton(
                        onClick = {
                            val updated = CloudDriveStorage(
                                id = storage.id,
                                customName = nameField.text.takeIfNotEmpty(),
                                authority = storage.authority,
                                token = tokenInput.ifBlank { storage.token },
                                refreshToken = refreshTokenInput.ifBlank { storage.refreshToken },
                                deviceId = deviceIdState.ifBlank { storage.deviceId },
                                deviceSign = deviceSignState.ifBlank { storage.deviceSign }
                            )
                            Storages.addOrReplace(updated)
                            RemoteStorageQuotaManager.invalidateAndRefresh(updated)
                            onFinish()
                        },
                        enabled = !isBusy
                    ) {
                        Text(stringResource(R.string.save))
                    }
                }
            }
        }
    }

    if (showWebLoginDialog) {
        CloudDriveWebLoginDialog(
            driveType = driveType,
            onDismiss = { showWebLoginDialog = false },
            onCredentialsCaptured = { capturedCreds ->
                showWebLoginDialog = false
                tokenInput = capturedCreds.token
                if (capturedCreds.refreshToken.isNotBlank()) {
                    refreshTokenInput = capturedCreds.refreshToken
                }
                if (capturedCreds.deviceId.isNotBlank()) {
                    deviceIdState = capturedCreds.deviceId
                }
                if (capturedCreds.deviceSign.isNotBlank()) {
                    deviceSignState = capturedCreds.deviceSign
                }
                verifyAndSave(
                    CloudCredentials(
                        token = capturedCreds.token,
                        refreshToken = capturedCreds.refreshToken.ifBlank { refreshTokenInput },
                        deviceId = capturedCreds.deviceId.ifBlank { deviceIdState },
                        deviceSign = capturedCreds.deviceSign.ifBlank { deviceSignState }
                    )
                )
            }
        )
    }
}

private class CloudAuthJsBridge(
    private val onGuangYaCaptured: (
        accessToken: String,
        refreshToken: String,
        deviceId: String,
        deviceSign: String
    ) -> Unit
) {
    @JavascriptInterface
    fun onGuangYaAuth(
        accessToken: String?,
        refreshToken: String?,
        deviceId: String?,
        deviceSign: String?
    ) {
        val token = accessToken?.trim().orEmpty()
        if (token.isBlank()) return
        onGuangYaCaptured(
            token,
            refreshToken?.trim().orEmpty(),
            decodeUrlParam(deviceId),
            decodeUrlParam(deviceSign)
        )
    }

    private fun decodeUrlParam(raw: String?): String {
        val value = raw?.trim().orEmpty()
        if (value.isBlank()) return ""
        return runCatching { URLDecoder.decode(value, "UTF-8") }.getOrDefault(value)
    }
}

private const val GUANGYA_HOOK_JS = """
(function() {
  if (window.__filesGyHookInstalled) return;
  window.__filesGyHookInstalled = true;
  var capturedDeviceId = '';
  var capturedDeviceSign = '';

  function recordHeaders(headers) {
    if (!headers) return;
    try {
      if (typeof headers.forEach === 'function') {
        headers.forEach(function(v, k) {
          var lk = String(k || '').toLowerCase();
          if (lk === 'x-device-id' && v) capturedDeviceId = String(v);
          if (lk === 'x-device-sign' && v) capturedDeviceSign = String(v);
        });
      } else if (typeof headers === 'object') {
        for (var k in headers) {
          var lk = String(k || '').toLowerCase();
          if (lk === 'x-device-id' && headers[k]) capturedDeviceId = String(headers[k]);
          if (lk === 'x-device-sign' && headers[k]) capturedDeviceSign = String(headers[k]);
        }
      }
    } catch (e) {}
  }

  function tryNotifyFromJson(obj) {
    if (!obj || typeof obj !== 'object') return;
    var data = (obj.data && typeof obj.data === 'object') ? obj.data : obj;
    var access = data.access_token || data.accessToken || obj.access_token || obj.accessToken || '';
    var refresh = data.refresh_token || data.refreshToken || obj.refresh_token || obj.refreshToken || '';
    if (access && window.__filesCloudBridge && window.__filesCloudBridge.onGuangYaAuth) {
      window.__filesCloudBridge.onGuangYaAuth(
        String(access),
        refresh ? String(refresh) : '',
        capturedDeviceId,
        capturedDeviceSign
      );
    }
  }

  if (window.fetch) {
    var origFetch = window.fetch;
    window.fetch = function(input, init) {
      try {
        if (init && init.headers) recordHeaders(init.headers);
        if (input && input.headers) recordHeaders(input.headers);
      } catch (e) {}
      return origFetch.apply(this, arguments).then(function(resp) {
        try {
          var url = (typeof input === 'string') ? input : (input && input.url) || '';
          if (url.indexOf('guangyapan.com') !== -1 && (url.indexOf('/auth/') !== -1 || url.indexOf('signin') !== -1 || url.indexOf('token') !== -1)) {
            resp.clone().text().then(function(txt) {
              try { tryNotifyFromJson(JSON.parse(txt)); } catch (e) {}
            });
          }
        } catch (e) {}
        return resp;
      });
    };
  }

  var origOpen = XMLHttpRequest.prototype.open;
  var origSetHeader = XMLHttpRequest.prototype.setRequestHeader;
  var origSend = XMLHttpRequest.prototype.send;
  XMLHttpRequest.prototype.open = function(method, url) {
    this.__gyUrl = url ? String(url) : '';
    return origOpen.apply(this, arguments);
  };
  XMLHttpRequest.prototype.setRequestHeader = function(k, v) {
    var lk = String(k || '').toLowerCase();
    if (lk === 'x-device-id' && v) capturedDeviceId = String(v);
    if (lk === 'x-device-sign' && v) capturedDeviceSign = String(v);
    return origSetHeader.apply(this, arguments);
  };
  XMLHttpRequest.prototype.send = function() {
    this.addEventListener('load', function() {
      try {
        var url = this.__gyUrl || '';
        if (url.indexOf('guangyapan.com') !== -1 && (url.indexOf('/auth/') !== -1 || url.indexOf('signin') !== -1 || url.indexOf('token') !== -1)) {
          tryNotifyFromJson(JSON.parse(this.responseText || '{}'));
        }
      } catch (e) {}
    });
    return origSend.apply(this, arguments);
  };
})();
"""

private const val GUANGYA_STORAGE_SCAN_JS = """
(function() {
  try {
    var foundAccess = '';
    var foundRefresh = '';
    var foundDid = '';
    var foundSign = '';
    function scanObj(obj) {
      if (!obj || typeof obj !== 'object') return;
      if (!foundAccess) foundAccess = obj.access_token || obj.accessToken || '';
      if (!foundRefresh) foundRefresh = obj.refresh_token || obj.refreshToken || '';
      if (!foundDid) foundDid = obj.deviceId || obj.device_id || obj.did || '';
      if (!foundSign) foundSign = obj.deviceSign || obj.device_sign || '';
      for (var k in obj) {
        if (Object.prototype.hasOwnProperty.call(obj, k)) {
          var v = obj[k];
          if (v && typeof v === 'object') scanObj(v);
        }
      }
    }
    var stores = [window.localStorage, window.sessionStorage];
    for (var s = 0; s < stores.length; s++) {
      var st = stores[s];
      if (!st) continue;
      for (var i = 0; i < st.length; i++) {
        var key = st.key(i);
        var val = st.getItem(key) || '';
        if (!val) continue;
        var lk = String(key).toLowerCase();
        if (lk === 'access_token' || lk === 'accesstoken') foundAccess = foundAccess || val;
        if (lk === 'refresh_token' || lk === 'refreshtoken') foundRefresh = foundRefresh || val;
        if (val.charAt(0) === '{' || val.charAt(0) === '[') {
          try { scanObj(JSON.parse(val)); } catch (e) {}
        }
      }
    }
    if (!foundAccess) return '';
    return JSON.stringify({
      access_token: String(foundAccess),
      refresh_token: foundRefresh ? String(foundRefresh) : '',
      device_id: foundDid ? String(foundDid) : '',
      device_sign: foundSign ? String(foundSign) : ''
    });
  } catch (e) { return ''; }
})()
"""

@SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
@Composable
private fun CloudDriveWebLoginDialog(
    driveType: CloudDriveType,
    onDismiss: () -> Unit,
    onCredentialsCaptured: (CloudCredentials) -> Unit
) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var delivered by remember { mutableStateOf(false) }

    val loginUrl = when (driveType) {
        CloudDriveType.QUARK -> "https://pan.quark.cn/?fr=pc&platform=pc"
        CloudDriveType.UC -> "https://drive.uc.cn/"
        CloudDriveType.PAN123 -> "https://yun.123pan.cn/"
        CloudDriveType.GUANGYA -> "https://www.guangyapan.com/"
        CloudDriveType.ALIYUN -> "https://www.alipan.com/drive/home"
        CloudDriveType.LANZOU -> "https://pc.woozooo.com/account.php?action=login"
        CloudDriveType.TIANYI ->
            "https://cloud.189.cn/api/portal/loginUrl.action?redirectURL=https%3A%2F%2Fcloud.189.cn%2Fweb%2Fredirect.html"
    }
    val cookieDomains = when (driveType) {
        CloudDriveType.QUARK -> listOf("https://pan.quark.cn", "https://drive-pc.quark.cn")
        CloudDriveType.UC -> listOf("https://drive.uc.cn", "https://pc-api.uc.cn")
        CloudDriveType.LANZOU -> listOf("https://pc.woozooo.com", "https://up.woozooo.com")
        CloudDriveType.TIANYI -> listOf("https://cloud.189.cn", "https://api.cloud.189.cn")
        else -> listOf(loginUrl)
    }
    val desktopUa = when (driveType) {
        CloudDriveType.UC ->
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
        else ->
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36"
    }

    fun deliverOnce(creds: CloudCredentials) {
        if (delivered || creds.token.isBlank()) return
        delivered = true
        onCredentialsCaptured(creds)
    }

    fun tryExtract(manual: Boolean) {
        if (delivered) return
        val wv = webViewRef ?: return
        when (driveType) {
            CloudDriveType.PAN123 -> {
                wv.evaluateJavascript(
                    "(function(){try{return localStorage.getItem('authorToken')||'';}catch(e){return '';}})()"
                ) { raw ->
                    val cleaned = raw?.trim()?.trim('"')?.takeIf { it.isNotBlank() && it != "null" }
                    if (cleaned != null) {
                        deliverOnce(CloudCredentials(token = cleaned))
                    }
                }
            }
            CloudDriveType.GUANGYA -> {
                wv.evaluateJavascript(GUANGYA_HOOK_JS, null)
                wv.evaluateJavascript(GUANGYA_STORAGE_SCAN_JS) { raw ->
                    val unquoted = raw?.trim()?.let {
                        if (it.startsWith("\"") && it.endsWith("\"") && it.length >= 2) {
                            runCatching { JSONObject("{\"v\":$it}").getString("v") }.getOrDefault("")
                        } else {
                            it
                        }
                    }.orEmpty()
                    if (unquoted.startsWith("{")) {
                        runCatching {
                            val obj = JSONObject(unquoted)
                            val access = obj.optString("access_token")
                            val refresh = obj.optString("refresh_token")
                            val did = obj.optString("device_id")
                            val sign = obj.optString("device_sign")
                            if (access.isNotBlank() && (manual || refresh.isNotBlank())) {
                                deliverOnce(
                                    CloudCredentials(
                                        token = access,
                                        refreshToken = refresh,
                                        deviceId = did,
                                        deviceSign = sign
                                    )
                                )
                            }
                        }
                    }
                }
            }
            CloudDriveType.ALIYUN -> {
                wv.evaluateJavascript(
                    "(function(){try{return localStorage.getItem('token')||'';}catch(e){return '';}})()"
                ) { raw ->
                    val unquoted = raw?.trim()?.let {
                        if (it.startsWith("\"") && it.endsWith("\"") && it.length >= 2) {
                            runCatching { JSONObject("{\"v\":$it}").getString("v") }.getOrDefault("")
                        } else {
                            it
                        }
                    }.orEmpty()
                    if (unquoted.startsWith("{")) {
                        runCatching {
                            val obj = JSONObject(unquoted)
                            val access = obj.optString("access_token")
                            val refresh = obj.optString("refresh_token")
                            val did = obj.optString("device_id")
                            if (access.isNotBlank() || (manual && refresh.isNotBlank())) {
                                deliverOnce(
                                    CloudCredentials(
                                        token = access.ifBlank { refresh },
                                        refreshToken = refresh,
                                        deviceId = did
                                    )
                                )
                            }
                        }
                    }
                }
            }
            CloudDriveType.LANZOU -> {
                val cm = CookieManager.getInstance()
                cm.flush()
                val mergedCookie = QuarkUcCookieUtil.mergeCookieStrings(
                    *cookieDomains.map { cm.getCookie(it).orEmpty() }.toTypedArray()
                )
                if (LanzouBackend.isValidCookie(mergedCookie)) {
                    deliverOnce(CloudCredentials(token = mergedCookie))
                }
            }
            CloudDriveType.TIANYI -> {
                val cm = CookieManager.getInstance()
                cm.flush()
                val mergedCookie = QuarkUcCookieUtil.mergeCookieStrings(
                    *cookieDomains.map { cm.getCookie(it).orEmpty() }.toTypedArray()
                )
                if (TianyiBackend.isValidCookie(mergedCookie)) {
                    deliverOnce(CloudCredentials(token = mergedCookie))
                }
            }
            else -> {
                val cm = CookieManager.getInstance()
                cm.flush()
                val mergedCookie = QuarkUcCookieUtil.mergeCookieStrings(
                    *cookieDomains.map { cm.getCookie(it).orEmpty() }.toTypedArray()
                )
                val ready = if (manual) {
                    QuarkUcCookieUtil.isValidCookie(mergedCookie)
                } else {
                    QuarkUcCookieUtil.hasFullSession(mergedCookie)
                }
                if (ready) {
                    deliverOnce(CloudCredentials(token = mergedCookie))
                }
            }
        }
    }

    DisposableEffect(Unit) {
        val job = coroutineScope.launch {
            while (!delivered) {
                delay(1500L)
                tryExtract(manual = false)
            }
        }
        onDispose {
            job.cancel()
            webViewRef?.stopLoading()
            webViewRef?.destroy()
            webViewRef = null
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text(stringResource(R.string.storage_cloud_drive_web_login_title)) },
                    navigationIcon = {
                        TextButton(onClick = onDismiss) {
                            Text(stringResource(android.R.string.cancel))
                        }
                    },
                    actions = {
                        TextButton(onClick = { tryExtract(manual = true) }) {
                            Text(stringResource(R.string.storage_cloud_drive_extract_session))
                        }
                    }
                )
            }
        ) { innerPadding ->
            AndroidView(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
                factory = {
                    WebView(context).apply {
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.useWideViewPort = true
                        settings.loadWithOverviewMode = true
                        settings.builtInZoomControls = true
                        settings.displayZoomControls = false
                        settings.userAgentString = desktopUa
                        CookieManager.getInstance().setAcceptCookie(true)
                        CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                        if (driveType == CloudDriveType.GUANGYA) {
                            addJavascriptInterface(
                                CloudAuthJsBridge { access, refresh, did, sign ->
                                    post {
                                        deliverOnce(
                                            CloudCredentials(
                                                token = access,
                                                refreshToken = refresh,
                                                deviceId = did,
                                                deviceSign = sign
                                            )
                                        )
                                    }
                                },
                                "__filesCloudBridge"
                            )
                        }
                        webViewClient = object : WebViewClient() {
                            override fun shouldInterceptRequest(
                                view: WebView?,
                                request: WebResourceRequest?
                            ): WebResourceResponse? {
                                if (driveType == CloudDriveType.GUANGYA && request != null &&
                                    request.isForMainFrame &&
                                    request.method.equals("GET", ignoreCase = true)
                                ) {
                                    val urlStr = request.url?.toString().orEmpty()
                                    if (urlStr.startsWith("https://www.guangyapan.com") &&
                                        !urlStr.contains("/static/")
                                    ) {
                                        interceptGuangYaMainDocument(urlStr, desktopUa)?.let {
                                            return it
                                        }
                                    }
                                }
                                return super.shouldInterceptRequest(view, request)
                            }

                            override fun shouldOverrideUrlLoading(
                                view: WebView?,
                                request: WebResourceRequest?
                            ): Boolean {
                                val scheme = request?.url?.scheme.orEmpty()
                                return scheme != "http" && scheme != "https"
                            }

                            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                                super.onPageStarted(view, url, favicon)
                                if (driveType == CloudDriveType.GUANGYA) {
                                    view?.evaluateJavascript(GUANGYA_HOOK_JS, null)
                                }
                            }

                            override fun onPageFinished(view: WebView?, url: String?) {
                                super.onPageFinished(view, url)
                                if (driveType == CloudDriveType.GUANGYA) {
                                    view?.evaluateJavascript(GUANGYA_HOOK_JS, null)
                                }
                                tryExtract(manual = false)
                            }
                        }
                        loadUrl(loginUrl)
                        webViewRef = this
                    }
                }
            )
        }
    }
}

private val VIEWPORT_META_REGEX = Regex(
    """<meta\b[^>]*name=["']viewport["'][^>]*>""",
    setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
)

private val HEAD_OPEN_REGEX = Regex("""<head\b[^>]*>""", RegexOption.IGNORE_CASE)

private const val DESKTOP_SPOOF_SCRIPT = """
(function() {
  try {
    Object.defineProperty(navigator, 'platform', { get: function() { return 'Win32'; }, configurable: true });
    Object.defineProperty(navigator, 'maxTouchPoints', { get: function() { return 0; }, configurable: true });
    Object.defineProperty(navigator, 'userAgentData', {
      get: function() {
        return {
          brands: [
            { brand: 'Chromium', version: '131' },
            { brand: 'Google Chrome', version: '131' },
            { brand: 'Not_A Brand', version: '24' }
          ],
          mobile: false,
          platform: 'Windows',
          getHighEntropyValues: function() {
            return Promise.resolve({ platform: 'Windows', mobile: false });
          }
        };
      },
      configurable: true
    });
  } catch (e) {}
})();
"""

private fun interceptGuangYaMainDocument(url: String, desktopUa: String): WebResourceResponse? =
    runCatching {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 10_000
            readTimeout = 10_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", desktopUa)
            setRequestProperty("Sec-CH-UA-Mobile", "?0")
            setRequestProperty("Sec-CH-UA-Platform", "\"Windows\"")
            CookieManager.getInstance().getCookie(url)?.takeIf { it.isNotBlank() }?.let {
                setRequestProperty("Cookie", it)
            }
        }
        val contentType = conn.contentType.orEmpty()
        if (conn.responseCode !in 200..299 || !contentType.contains("text/html", ignoreCase = true)) {
            conn.disconnect()
            return null
        }
        val html = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        conn.disconnect()
        val pcViewport =
            """<meta name="viewport" content="width=1280, initial-scale=0.32, maximum-scale=3.0, user-scalable=yes">"""
        var patched = if (VIEWPORT_META_REGEX.containsMatchIn(html)) {
            VIEWPORT_META_REGEX.replace(html, pcViewport)
        } else {
            html
        }
        val injectedScript = "<script>$DESKTOP_SPOOF_SCRIPT\n$GUANGYA_HOOK_JS</script>"
        val headMatch = HEAD_OPEN_REGEX.find(patched)
        patched = if (headMatch != null) {
            buildString(patched.length + injectedScript.length) {
                append(patched, 0, headMatch.range.last + 1)
                append(injectedScript)
                append(patched, headMatch.range.last + 1, patched.length)
            }
        } else {
            "$injectedScript$patched"
        }
        WebResourceResponse(
            "text/html",
            "UTF-8",
            ByteArrayInputStream(patched.toByteArray(Charsets.UTF_8))
        )
    }.getOrNull()
