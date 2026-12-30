package me.zhanghai.android.files.storage

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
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
import me.zhanghai.android.files.provider.common.RemoteHttpClients
import me.zhanghai.android.files.ui.AppScaffold
import me.zhanghai.android.files.ui.FormTextField
import me.zhanghai.android.files.ui.rememberFormFieldState
import me.zhanghai.android.files.util.takeIfNotEmpty
import okhttp3.Request
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.net.URI
import java.net.URLDecoder
import java.util.concurrent.atomic.AtomicReference

@Parcelize
data class EditCloudDriveDestination(
    val driveType: CloudDriveType,
    val storage: CloudDriveStorage? = null
) : Destination {
    @Composable
    override fun Content() {
        val navigator = LocalNavigator.current
        EditCloudDriveScreen(driveType, storage, navigator::goBack, navigator::goBack)
    }
}

private enum class AuthMode(@StringRes val labelRes: Int) {
    WEB_LOGIN(R.string.storage_cloud_drive_tab_web_login),
    PASSWORD_LOGIN(R.string.storage_cloud_drive_tab_password_login),
    IMPORT_TOKEN(R.string.storage_cloud_drive_tab_import_token)
}

private data class CloudDriveUiSpec(
    val modes: List<AuthMode>,
    @StringRes val addTitleRes: Int,
    @StringRes val editTitleRes: Int,
    @StringRes val defaultNameRes: Int,
    @StringRes val tokenLabelRes: Int,
    @StringRes val tokenHintRes: Int,
    val loginUrl: String,
    val cookieDomains: List<String> = listOf(loginUrl),
    val supportsRefreshToken: Boolean = false,
    val desktopUa: String = DEFAULT_DESKTOP_UA
)

private const val DEFAULT_DESKTOP_UA =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36"
private const val UC_DESKTOP_UA =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
private val WEB_AND_IMPORT = listOf(AuthMode.WEB_LOGIN, AuthMode.IMPORT_TOKEN)

private fun CloudDriveType.uiSpec(): CloudDriveUiSpec = when (this) {
    CloudDriveType.QUARK -> CloudDriveUiSpec(
        WEB_AND_IMPORT, R.string.storage_edit_quark_drive_title_add, R.string.storage_edit_quark_drive_title_edit,
        R.string.storage_quark_drive_default_name, R.string.storage_cloud_drive_cookie_label, R.string.storage_cloud_drive_cookie_hint,
        "https://pan.quark.cn/?fr=pc&platform=pc", listOf("https://pan.quark.cn", "https://drive-pc.quark.cn")
    )
    CloudDriveType.UC -> CloudDriveUiSpec(
        WEB_AND_IMPORT, R.string.storage_edit_uc_drive_title_add, R.string.storage_edit_uc_drive_title_edit,
        R.string.storage_uc_drive_default_name, R.string.storage_cloud_drive_cookie_label, R.string.storage_cloud_drive_cookie_hint,
        "https://drive.uc.cn/", listOf("https://drive.uc.cn", "https://pc-api.uc.cn"), desktopUa = UC_DESKTOP_UA
    )
    CloudDriveType.PAN123 -> CloudDriveUiSpec(
        listOf(AuthMode.PASSWORD_LOGIN, AuthMode.WEB_LOGIN, AuthMode.IMPORT_TOKEN),
        R.string.storage_edit_pan123_drive_title_add, R.string.storage_edit_pan123_drive_title_edit,
        R.string.storage_pan123_drive_default_name, R.string.storage_cloud_drive_token_label, R.string.storage_cloud_drive_pan123_token_hint,
        "https://yun.123pan.cn/"
    )
    CloudDriveType.GUANGYA -> CloudDriveUiSpec(
        listOf(AuthMode.WEB_LOGIN, AuthMode.PASSWORD_LOGIN, AuthMode.IMPORT_TOKEN),
        R.string.storage_edit_guangya_drive_title_add, R.string.storage_edit_guangya_drive_title_edit,
        R.string.storage_guangya_drive_default_name, R.string.storage_cloud_drive_token_label, R.string.storage_cloud_drive_guangya_token_hint,
        "https://www.guangyapan.com/", supportsRefreshToken = true
    )
    CloudDriveType.ALIYUN -> CloudDriveUiSpec(
        WEB_AND_IMPORT, R.string.storage_edit_aliyun_drive_title_add, R.string.storage_edit_aliyun_drive_title_edit,
        R.string.storage_aliyun_drive_default_name, R.string.storage_cloud_drive_token_label, R.string.storage_cloud_drive_aliyun_token_hint,
        "https://www.alipan.com/drive/home", supportsRefreshToken = true
    )
    CloudDriveType.LANZOU -> CloudDriveUiSpec(
        WEB_AND_IMPORT, R.string.storage_edit_lanzou_drive_title_add, R.string.storage_edit_lanzou_drive_title_edit,
        R.string.storage_lanzou_drive_default_name, R.string.storage_cloud_drive_cookie_label, R.string.storage_cloud_drive_lanzou_cookie_hint,
        "https://pc.woozooo.com/account.php?action=login", listOf("https://pc.woozooo.com", "https://up.woozooo.com")
    )
    CloudDriveType.TIANYI -> CloudDriveUiSpec(
        WEB_AND_IMPORT, R.string.storage_edit_tianyi_drive_title_add, R.string.storage_edit_tianyi_drive_title_edit,
        R.string.storage_tianyi_drive_default_name, R.string.storage_cloud_drive_cookie_label, R.string.storage_cloud_drive_tianyi_cookie_hint,
        "https://cloud.189.cn/api/portal/loginUrl.action?redirectURL=https%3A%2F%2Fcloud.189.cn%2Fweb%2Fredirect.html",
        listOf("https://cloud.189.cn", "https://api.cloud.189.cn", "https://open.e.189.cn", "https://e.189.cn")
    )
}

@Composable
private fun EditCloudDriveScreen(
    driveType: CloudDriveType,
    storage: CloudDriveStorage?,
    onFinish: () -> Unit,
    onCancel: () -> Unit
) {
    val coroutineScope = rememberCoroutineScope()
    val spec = remember(driveType) { driveType.uiSpec() }
    val nameField = rememberFormFieldState(storage?.customName.orEmpty())
    var selectedModeIndex by rememberSaveable {
        mutableIntStateOf(if (storage != null) spec.modes.indexOf(AuthMode.IMPORT_TOKEN).coerceAtLeast(0) else 0)
    }
    val activeMode = spec.modes.getOrElse(selectedModeIndex) { spec.modes.first() }

    var accountInput by rememberSaveable { mutableStateOf("") }
    var passwordInput by rememberSaveable { mutableStateOf("") }
    var tokenInput by rememberSaveable { mutableStateOf(storage?.token.orEmpty()) }
    var refreshTokenInput by rememberSaveable { mutableStateOf(storage?.refreshToken.orEmpty()) }
    var deviceIdState by rememberSaveable { mutableStateOf(storage?.deviceId.orEmpty()) }
    var deviceSignState by rememberSaveable { mutableStateOf(storage?.deviceSign.orEmpty()) }
    var isBusy by rememberSaveable { mutableStateOf(false) }
    var errorMessage by rememberSaveable { mutableStateOf<String?>(null) }
    var showWebLoginDialog by rememberSaveable { mutableStateOf(false) }

    suspend fun verifyAndPersist(creds: CloudCredentials) {
        val (accountInfo, updatedCreds) = withContext(Dispatchers.IO) {
            CloudDriveClient.verifyAccount(driveType, creds)
        }
        val key = storage?.authority?.accountKey?.takeIf { it.isNotBlank() }
            ?: accountInfo.displayName.ifBlank { accountInfo.accountId }
        val authority = CloudDriveAuthority(driveType, key)
        CloudDriveStorageAuthenticator.updateCredentials(authority, updatedCreds)
        val saved = CloudDriveStorage(
            storage?.id, nameField.text.takeIfNotEmpty(), authority,
            updatedCreds.token, updatedCreds.refreshToken, updatedCreds.deviceId, updatedCreds.deviceSign
        )
        Storages.addOrReplace(saved)
        CloudDriveClient.invalidateCache(authority)
        RemoteStorageQuotaManager.invalidateAndRefresh(saved)
        onFinish()
    }

    fun runBusy(block: suspend () -> Unit) = coroutineScope.launch {
        isBusy = true
        errorMessage = null
        try { block() } catch (e: Exception) { errorMessage = e.message ?: e.toString() } finally { isBusy = false }
    }

    AppScaffold(title = stringResource(if (storage != null) spec.editTitleRes else spec.addTitleRes)) { contentPadding ->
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
                    placeholder = stringResource(spec.defaultNameRes)
                )

                if (storage != null) {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                text = stringResource(R.string.storage_cloud_drive_account_label),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(text = storage.authority.accountKey, style = MaterialTheme.typography.bodyLarge)
                        }
                    }
                }

                PrimaryTabRow(selectedTabIndex = selectedModeIndex) {
                    spec.modes.forEachIndexed { index, mode ->
                        Tab(
                            selected = selectedModeIndex == index,
                            onClick = { selectedModeIndex = index; errorMessage = null },
                            text = { Text(stringResource(mode.labelRes)) }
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
                        ) { Text(stringResource(R.string.storage_cloud_drive_open_web_login)) }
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
                            onClick = {
                                runBusy {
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
                                    verifyAndPersist(creds)
                                }
                            },
                            enabled = !isBusy && accountInput.isNotBlank() && passwordInput.isNotEmpty(),
                            modifier = Modifier.fillMaxWidth()
                        ) { Text(stringResource(R.string.storage_cloud_drive_sign_in_and_save)) }
                    }

                    AuthMode.IMPORT_TOKEN -> {
                        OutlinedTextField(
                            value = tokenInput,
                            onValueChange = { tokenInput = it },
                            label = { Text(stringResource(spec.tokenLabelRes)) },
                            placeholder = { Text(stringResource(spec.tokenHintRes)) },
                            minLines = 3,
                            maxLines = 6,
                            enabled = !isBusy,
                            modifier = Modifier.fillMaxWidth()
                        )
                        if (spec.supportsRefreshToken) {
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
                                runBusy {
                                    verifyAndPersist(
                                        CloudCredentials(tokenInput.trim(), refreshTokenInput.trim(), deviceIdState, deviceSignState)
                                    )
                                }
                            },
                            enabled = !isBusy && tokenInput.isNotBlank(),
                            modifier = Modifier.fillMaxWidth()
                        ) { Text(stringResource(R.string.storage_cloud_drive_verify_and_save)) }
                    }
                }

                if (isBusy) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) { CircularProgressIndicator() }
                }

                errorMessage?.let { msg ->
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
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
                    TextButton(onClick = { Storages.remove(storage); onFinish() }, enabled = !isBusy) {
                        Text(stringResource(R.string.remove))
                    }
                }
                Spacer(modifier = Modifier.weight(1f))
                TextButton(onClick = onCancel, enabled = !isBusy) { Text(stringResource(android.R.string.cancel)) }
                if (storage != null && activeMode != AuthMode.IMPORT_TOKEN) {
                    TextButton(
                        onClick = {
                            val updated = CloudDriveStorage(
                                storage.id, nameField.text.takeIfNotEmpty(), storage.authority,
                                tokenInput.ifBlank { storage.token },
                                refreshTokenInput.ifBlank { storage.refreshToken },
                                deviceIdState.ifBlank { storage.deviceId },
                                deviceSignState.ifBlank { storage.deviceSign }
                            )
                            Storages.addOrReplace(updated)
                            RemoteStorageQuotaManager.invalidateAndRefresh(updated)
                            onFinish()
                        },
                        enabled = !isBusy
                    ) { Text(stringResource(R.string.save)) }
                }
            }
        }
    }

    if (showWebLoginDialog) {
        CloudDriveWebLoginDialog(
            driveType = driveType,
            spec = spec,
            previousToken = tokenInput.ifBlank { storage?.token.orEmpty() },
            onDismiss = { showWebLoginDialog = false },
            onCredentialsCaptured = { captured ->
                showWebLoginDialog = false
                tokenInput = captured.token
                if (captured.refreshToken.isNotBlank()) refreshTokenInput = captured.refreshToken
                if (captured.deviceId.isNotBlank()) deviceIdState = captured.deviceId
                if (captured.deviceSign.isNotBlank()) deviceSignState = captured.deviceSign
                runBusy {
                    verifyAndPersist(
                        CloudCredentials(
                            captured.token,
                            captured.refreshToken.ifBlank { refreshTokenInput },
                            captured.deviceId.ifBlank { deviceIdState },
                            captured.deviceSign.ifBlank { deviceSignState }
                        )
                    )
                }
            }
        )
    }
}

private class CloudAuthJsBridge(
    private val isAllowedOrigin: () -> Boolean,
    private val onGuangYaCaptured: (String, String, String, String) -> Unit
) {
    @JavascriptInterface
    fun onGuangYaAuth(accessToken: String?, refreshToken: String?, deviceId: String?, deviceSign: String?) {
        if (!isAllowedOrigin()) return
        val token = accessToken?.trim().orEmpty()
        if (token.isBlank()) return
        onGuangYaCaptured(token, refreshToken?.trim().orEmpty(), decodeParam(deviceId), decodeParam(deviceSign))
    }

    private fun decodeParam(raw: String?): String =
        raw?.trim()?.takeIf { it.isNotEmpty() }?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }.orEmpty()
}

private fun unquoteJsString(raw: String?): String {
    val t = raw?.trim().orEmpty()
    return if (t.startsWith("\"") && t.endsWith("\"") && t.length >= 2) {
        runCatching { JSONObject("{\"v\":$t}").getString("v") }.getOrDefault("")
    } else t
}

private fun isGuangYaHost(url: String?): Boolean {
    val host = runCatching { URI(url.orEmpty()).host.orEmpty().lowercase() }.getOrDefault("")
    return host == "guangyapan.com" || host.endsWith(".guangyapan.com")
}

private const val GUANGYA_HOOK_JS =
    "(function(){if(window.__filesGyHookInstalled)return;window.__filesGyHookInstalled=true;var d='',s='';" +
    "function rec(h){if(!h)return;try{if(typeof h.forEach==='function'){h.forEach(function(v,k){var l=String(k||'').toLowerCase();if(l==='x-device-id'&&v)d=String(v);if(l==='x-device-sign'&&v)s=String(v);});}else if(typeof h==='object'){for(var k in h){var l=String(k||'').toLowerCase();if(l==='x-device-id'&&h[k])d=String(h[k]);if(l==='x-device-sign'&&h[k])s=String(h[k]);}}}catch(e){}}" +
    "function notify(o){if(!o||typeof o!=='object')return;var x=(o.data&&typeof o.data==='object')?o.data:o;var a=x.access_token||x.accessToken||o.access_token||o.accessToken||'';var r=x.refresh_token||x.refreshToken||o.refresh_token||o.refreshToken||'';if(a&&window.__filesCloudBridge&&window.__filesCloudBridge.onGuangYaAuth){window.__filesCloudBridge.onGuangYaAuth(String(a),r?String(r):'',d,s);}}" +
    "function isAuth(u){return u.indexOf('guangyapan.com')!==-1&&(u.indexOf('/auth/')!==-1||u.indexOf('signin')!==-1||u.indexOf('token')!==-1);}" +
    "if(window.fetch){var of=window.fetch;window.fetch=function(i,n){try{if(n&&n.headers)rec(n.headers);if(i&&i.headers)rec(i.headers);}catch(e){}return of.apply(this,arguments).then(function(r){try{var u=(typeof i==='string')?i:(i&&i.url)||'';if(isAuth(u))r.clone().text().then(function(t){try{notify(JSON.parse(t));}catch(e){}});}catch(e){}return r;});};}" +
    "var oo=XMLHttpRequest.prototype.open,oh=XMLHttpRequest.prototype.setRequestHeader,os=XMLHttpRequest.prototype.send;" +
    "XMLHttpRequest.prototype.open=function(m,u){this.__gyUrl=u?String(u):'';return oo.apply(this,arguments);};" +
    "XMLHttpRequest.prototype.setRequestHeader=function(k,v){var l=String(k||'').toLowerCase();if(l==='x-device-id'&&v)d=String(v);if(l==='x-device-sign'&&v)s=String(v);return oh.apply(this,arguments);};" +
    "XMLHttpRequest.prototype.send=function(){this.addEventListener('load',function(){try{if(isAuth(this.__gyUrl||''))notify(JSON.parse(this.responseText||'{}'));}catch(e){}});return os.apply(this,arguments);};})();"

private const val GUANGYA_STORAGE_SCAN_JS =
    "(function(){try{var a='',r='',d='',g='';function scan(o){if(!o||typeof o!=='object')return;a=a||o.access_token||o.accessToken||'';r=r||o.refresh_token||o.refreshToken||'';d=d||o.deviceId||o.device_id||o.did||'';g=g||o.deviceSign||o.device_sign||'';for(var k in o){if(Object.prototype.hasOwnProperty.call(o,k)&&o[k]&&typeof o[k]==='object')scan(o[k]);}}" +
    "var st=[window.localStorage,window.sessionStorage];for(var s=0;s<st.length;s++){var t=st[s];if(!t)continue;for(var i=0;i<t.length;i++){var k=t.key(i),v=t.getItem(k)||'';if(!v)continue;var l=String(k).toLowerCase();if(l==='access_token'||l==='accesstoken')a=a||v;if(l==='refresh_token'||l==='refreshtoken')r=r||v;if(v[0]==='{'||v[0]==='['){try{scan(JSON.parse(v));}catch(e){}}}}" +
    "return a?JSON.stringify({access_token:String(a),refresh_token:r?String(r):'',device_id:d?String(d):'',device_sign:g?String(g):''}):'';}catch(e){return '';}})()"

private const val DESKTOP_SPOOF_SCRIPT =
    "(function(){try{Object.defineProperty(navigator,'platform',{get:function(){return 'Win32';},configurable:true});Object.defineProperty(navigator,'maxTouchPoints',{get:function(){return 0;},configurable:true});Object.defineProperty(navigator,'userAgentData',{get:function(){return{brands:[{brand:'Chromium',version:'131'},{brand:'Google Chrome',version:'131'},{brand:'Not_A Brand',version:'24'}],mobile:false,platform:'Windows',getHighEntropyValues:function(){return Promise.resolve({platform:'Windows',mobile:false});}};},configurable:true});}catch(e){}})();"

private fun extractCookieValue(cookie: String, name: String): String =
    cookie.split(';').firstNotNullOfOrNull { part ->
        val idx = part.indexOf('=')
        if (idx > 0 && part.substring(0, idx).trim().equals(name, ignoreCase = true)) {
            part.substring(idx + 1).trim()
        } else {
            null
        }
    }.orEmpty()

private fun clearWebCookiesForDomains(domains: List<String>, extraKeys: List<String>) {
    val cm = CookieManager.getInstance()
    for (domain in domains) {
        val existingKeys = cm.getCookie(domain).orEmpty()
            .split(';')
            .mapNotNull { it.substringBefore('=').trim().takeIf { k -> k.isNotEmpty() } }
        val host = runCatching { URI(domain).host.orEmpty() }.getOrDefault("")
        val parentDomain = host.split('.').takeIf { it.size >= 2 }
            ?.takeLast(2)?.joinToString(".")?.let { ".$it" }.orEmpty()
        for (key in (existingKeys + extraKeys).distinct()) {
            cm.setCookie(domain, "$key=; Max-Age=0; path=/")
            if (parentDomain.isNotEmpty()) {
                cm.setCookie(domain, "$key=; Max-Age=0; path=/; domain=$parentDomain")
            }
        }
    }
    cm.flush()
}

@SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
@Composable
private fun CloudDriveWebLoginDialog(
    driveType: CloudDriveType,
    spec: CloudDriveUiSpec,
    previousToken: String,
    onDismiss: () -> Unit,
    onCredentialsCaptured: (CloudCredentials) -> Unit
) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var delivered by remember { mutableStateOf(false) }
    val lastLoadedUrl = remember(spec.loginUrl) { AtomicReference(spec.loginUrl) }
    val previousTianyiUserCookie = remember(previousToken) {
        extractCookieValue(previousToken, "COOKIE_LOGIN_USER")
    }

    fun isStaleAutoCapture(capturedToken: String): Boolean {
        if (previousToken.isBlank()) return false
        if (capturedToken.trim() == previousToken.trim()) return true
        if (driveType == CloudDriveType.TIANYI && previousTianyiUserCookie.isNotEmpty()) {
            return extractCookieValue(capturedToken, "COOKIE_LOGIN_USER") == previousTianyiUserCookie
        }
        return false
    }

    fun deliverOnce(creds: CloudCredentials, manual: Boolean = false) {
        if (delivered || creds.token.isBlank()) return
        if (!manual && isStaleAutoCapture(creds.token)) return
        delivered = true
        onCredentialsCaptured(creds)
    }

    fun tryExtract(manual: Boolean, flushCookies: Boolean = manual) {
        if (delivered) return
        val wv = webViewRef ?: return
        when (driveType) {
            CloudDriveType.PAN123 -> wv.evaluateJavascript(
                "(function(){try{return localStorage.getItem('authorToken')||'';}catch(e){return '';}})()"
            ) { raw ->
                unquoteJsString(raw).takeIf { it.isNotBlank() && it != "null" }
                    ?.let { deliverOnce(CloudCredentials(it), manual) }
            }
            CloudDriveType.GUANGYA, CloudDriveType.ALIYUN -> {
                if (driveType == CloudDriveType.GUANGYA) {
                    if (!isGuangYaHost(lastLoadedUrl.get())) return
                    wv.evaluateJavascript(GUANGYA_HOOK_JS, null)
                }
                val js = if (driveType == CloudDriveType.GUANGYA) GUANGYA_STORAGE_SCAN_JS
                else "(function(){try{return localStorage.getItem('token')||'';}catch(e){return '';}})()"
                wv.evaluateJavascript(js) { raw ->
                    val jsonStr = unquoteJsString(raw)
                    if (!jsonStr.startsWith("{")) return@evaluateJavascript
                    runCatching {
                        val obj = JSONObject(jsonStr)
                        val access = obj.optString("access_token")
                        val refresh = obj.optString("refresh_token")
                        val ready = if (driveType == CloudDriveType.GUANGYA) {
                            access.isNotBlank() && (manual || refresh.isNotBlank())
                        } else {
                            access.isNotBlank() || (manual && refresh.isNotBlank())
                        }
                        if (ready) {
                            deliverOnce(
                                CloudCredentials(
                                    token = access.ifBlank { refresh },
                                    refreshToken = refresh,
                                    deviceId = obj.optString("device_id"),
                                    deviceSign = obj.optString("device_sign")
                                ),
                                manual = manual
                            )
                        }
                    }
                }
            }
            CloudDriveType.LANZOU, CloudDriveType.TIANYI, CloudDriveType.QUARK, CloudDriveType.UC -> {
                val cm = CookieManager.getInstance()
                if (flushCookies) cm.flush()
                val cookie = QuarkUcCookieUtil.mergeCookieStrings(
                    *spec.cookieDomains.map { cm.getCookie(it).orEmpty() }.toTypedArray()
                )
                val ready = when (driveType) {
                    CloudDriveType.LANZOU -> LanzouBackend.isValidCookie(cookie)
                    CloudDriveType.TIANYI -> TianyiBackend.isValidCookie(cookie)
                    else -> if (manual) QuarkUcCookieUtil.isValidCookie(cookie) else QuarkUcCookieUtil.hasFullSession(cookie)
                }
                if (ready) deliverOnce(CloudCredentials(token = cookie), manual)
            }
        }
    }

    DisposableEffect(Unit) {
        val job = coroutineScope.launch {
            while (!delivered) {
                delay(2500L)
                tryExtract(manual = false, flushCookies = false)
            }
        }
        onDispose {
            job.cancel()
            webViewRef?.stopLoading()
            webViewRef?.destroy()
            webViewRef = null
        }
    }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text(stringResource(R.string.storage_cloud_drive_web_login_title)) },
                    navigationIcon = { TextButton(onClick = onDismiss) { Text(stringResource(android.R.string.cancel)) } },
                    actions = {
                        TextButton(onClick = { tryExtract(manual = true, flushCookies = true) }) {
                            Text(stringResource(R.string.storage_cloud_drive_extract_session))
                        }
                    }
                )
            }
        ) { innerPadding ->
            AndroidView(
                modifier = Modifier.fillMaxSize().padding(innerPadding),
                factory = {
                    WebView(context).apply {
                        settings.apply {
                            javaScriptEnabled = true
                            domStorageEnabled = true
                            useWideViewPort = true
                            loadWithOverviewMode = true
                            builtInZoomControls = true
                            displayZoomControls = false
                            userAgentString = spec.desktopUa
                        }
                        CookieManager.getInstance().setAcceptCookie(true)
                        CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                        // Clear stale cookies for this drive's domains before loading the login page
                        // so expired sessions (e.g. Tianyi COOKIE_LOGIN_USER) are not instantly re-captured.
                        val extraKeys = when (driveType) {
                            CloudDriveType.TIANYI -> listOf("COOKIE_LOGIN_USER", "SESSION_KEY", "SSON", "JSESSIONID")
                            CloudDriveType.LANZOU -> listOf("phpdisk_info", "ylogin")
                            else -> emptyList()
                        }
                        clearWebCookiesForDomains(spec.cookieDomains, extraKeys)
                        clearCache(true)
                        if (driveType == CloudDriveType.GUANGYA) {
                            addJavascriptInterface(
                                CloudAuthJsBridge({ isGuangYaHost(lastLoadedUrl.get()) }) { a, r, d, s ->
                                    post { deliverOnce(CloudCredentials(a, r, d, s)) }
                                },
                                "__filesCloudBridge"
                            )
                        }
                        webViewClient = object : WebViewClient() {
                            override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                                if (driveType == CloudDriveType.GUANGYA && request != null &&
                                    request.isForMainFrame && request.method.equals("GET", ignoreCase = true)
                                ) {
                                    val urlStr = request.url?.toString().orEmpty()
                                    if (urlStr.startsWith("https://www.guangyapan.com") && !urlStr.contains("/static/")) {
                                        interceptGuangYaMainDocument(urlStr, spec.desktopUa)?.let { return it }
                                    }
                                }
                                return super.shouldInterceptRequest(view, request)
                            }

                            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                                val scheme = request?.url?.scheme.orEmpty()
                                return scheme != "http" && scheme != "https"
                            }

                            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                                super.onPageStarted(view, url, favicon)
                                if (!url.isNullOrBlank()) lastLoadedUrl.set(url)
                                if (driveType == CloudDriveType.GUANGYA && isGuangYaHost(url)) {
                                    view?.evaluateJavascript(GUANGYA_HOOK_JS, null)
                                }
                            }

                            override fun onPageFinished(view: WebView?, url: String?) {
                                super.onPageFinished(view, url)
                                if (!url.isNullOrBlank()) lastLoadedUrl.set(url)
                                if (driveType == CloudDriveType.GUANGYA && isGuangYaHost(url)) {
                                    view?.evaluateJavascript(GUANGYA_HOOK_JS, null)
                                }
                                tryExtract(manual = false, flushCookies = true)
                            }
                        }
                        loadUrl(spec.loginUrl)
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

private fun interceptGuangYaMainDocument(url: String, desktopUa: String): WebResourceResponse? = runCatching {
    val reqBuilder = Request.Builder()
        .url(url)
        .header("User-Agent", desktopUa)
        .header("Sec-CH-UA-Mobile", "?0")
        .header("Sec-CH-UA-Platform", "\"Windows\"")
    CookieManager.getInstance().getCookie(url)?.takeIf { it.isNotBlank() }?.let { reqBuilder.header("Cookie", it) }
    val html = RemoteHttpClients.shared.newCall(reqBuilder.get().build()).execute().use { resp ->
        if (!resp.isSuccessful || !resp.header("Content-Type").orEmpty().contains("text/html", ignoreCase = true)) return null
        resp.body.string()
    }
    val pcViewport = """<meta name="viewport" content="width=1280, initial-scale=0.32, maximum-scale=3.0, user-scalable=yes">"""
    var patched = if (VIEWPORT_META_REGEX.containsMatchIn(html)) VIEWPORT_META_REGEX.replace(html, pcViewport) else html
    val injectedScript = "<script>$DESKTOP_SPOOF_SCRIPT\n$GUANGYA_HOOK_JS</script>"
    val headMatch = HEAD_OPEN_REGEX.find(patched)
    patched = if (headMatch != null) {
        buildString(patched.length + injectedScript.length) {
            append(patched, 0, headMatch.range.last + 1)
            append(injectedScript)
            append(patched, headMatch.range.last + 1, patched.length)
        }
    } else "$injectedScript$patched"
    WebResourceResponse("text/html", "UTF-8", ByteArrayInputStream(patched.toByteArray(Charsets.UTF_8)))
}.getOrNull()
