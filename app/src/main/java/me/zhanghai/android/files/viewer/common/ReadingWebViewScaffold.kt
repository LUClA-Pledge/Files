package me.zhanghai.android.files.viewer.common

import android.graphics.BitmapFactory
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import me.zhanghai.android.files.R
import me.zhanghai.android.files.app.clipboardManager
import me.zhanghai.android.files.ui.AppTopAppBar
import me.zhanghai.android.files.ui.MenuItem
import me.zhanghai.android.files.ui.OverflowMenu
import me.zhanghai.android.files.util.copyText
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.net.URLEncoder
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

internal enum class ReadingZoomMode { TEXT_REFLOW, VIEWPORT }

/**
 * Thread-safe ZIP container backing [ZipAssetWebViewClient] for streamed embedded images without
 * Base64 HTML bloat. Must be closed when the hosting viewer leaves composition or switches files.
 */
internal class ZipAssetStore(private val fileHandle: ViewerInput.LocalFileHandle) : Closeable {
    private val lock = Any()
    private val zip = ZipFile(fileHandle.file)
    private var closed = false

    val zipFile: ZipFile get() = zip

    fun buildImageTag(baseUrl: String, rawEntryPath: String): String? {
        val entryPath = normalizeEntryPath(rawEntryPath) ?: return null
        val mime = guessImageMime(entryPath) ?: return null
        synchronized(lock) {
            if (closed) return null
            val entry = zip.getEntry(entryPath) ?: return null
            if (entry.isDirectory || entry.size > MAX_IMAGE_ENTRY_BYTES) return null
            val encodedPath = entryPath.split('/').joinToString("/") { URLEncoder.encode(it, "UTF-8").replace("+", "%20") }
            val src = "${baseUrl.trimEnd('/')}/$encodedPath"
            if (mime != "image/svg+xml") {
                val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                runCatching { zip.getInputStream(entry).use { BitmapFactory.decodeStream(it, null, opts) } }
                if (opts.outWidth > 0 && opts.outHeight > 0) {
                    return "<img src=\"$src\" width=\"${opts.outWidth}\" height=\"${opts.outHeight}\"/>"
                }
            }
            return "<img src=\"$src\"/>"
        }
    }

    fun openImageResponse(rawPath: String?): WebResourceResponse? {
        val entryPath = normalizeEntryPath(rawPath) ?: return null
        val mime = guessImageMime(entryPath) ?: return null
        val bytes = synchronized(lock) {
            if (closed) return null
            val entry = zip.getEntry(entryPath) ?: return null
            if (entry.isDirectory || entry.size > MAX_IMAGE_ENTRY_BYTES) return null
            readEntryBoundedLocked(entry, MAX_IMAGE_ENTRY_BYTES.toInt())
        } ?: return null
        return WebResourceResponse(mime, null, ByteArrayInputStream(bytes))
    }

    private fun readEntryBoundedLocked(entry: ZipEntry, maxBytes: Int): ByteArray? =
        zip.getInputStream(entry).use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            var total = 0
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                total += read
                if (total > maxBytes) return null
                out.write(buf, 0, read)
            }
            out.toByteArray()
        }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            runCatching { zip.close() }
            runCatching { fileHandle.close() }
        }
    }

    companion object {
        private const val MAX_IMAGE_ENTRY_BYTES = 8L * 1024L * 1024L

        private fun normalizeEntryPath(raw: String?): String? {
            val cleaned = raw?.trimStart('/')?.removePrefix("./")?.takeIf { it.isNotEmpty() } ?: return null
            return cleaned.takeUnless { it.split('/').any { seg -> seg.isEmpty() || seg == "." || seg == ".." } }
        }

        private fun guessImageMime(path: String): String? = when (path.substringAfterLast('.', "").lowercase()) {
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "svg" -> "image/svg+xml"
            else -> null
        }
    }
}

internal class ZipAssetWebViewClient(
    private val virtualHost: String,
    @Volatile var assetStore: ZipAssetStore? = null
) : WebViewClient() {
    override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
        val url = request?.url ?: return null
        if (url.host.equals(virtualHost, ignoreCase = true)) {
            return assetStore?.openImageResponse(url.path)
                ?: WebResourceResponse("text/plain", "UTF-8", 404, "Not Found", emptyMap(), ByteArrayInputStream(ByteArray(0)))
        }
        val scheme = url.scheme?.lowercase()
        if (scheme == "http" || scheme == "https") {
            return WebResourceResponse("text/plain", "UTF-8", ByteArrayInputStream(ByteArray(0)))
        }
        return null
    }
}

@Composable
internal fun ReadingWebViewScaffold(
    title: String,
    subtitle: String? = null,
    baseUrl: String,
    virtualHost: String,
    html: String?,
    contentVersion: Int,
    errorMessage: String?,
    zoomMode: ReadingZoomMode,
    assetStore: ZipAssetStore? = null,
    onWebViewChanged: ((WebView?) -> Unit)? = null,
    extraActions: @Composable () -> Unit = {}
) {
    val context = LocalContext.current
    var isTopBarVisible by rememberSaveable { mutableStateOf(true) }
    var isImmersive by rememberSaveable { mutableStateOf(false) }
    var textZoomPercent by rememberSaveable { mutableIntStateOf(ReadingProgressStore.getWebDocTextZoom(context)) }

    val hideSystemBars = isImmersive && !isTopBarVisible
    ReadingSystemBarsEffect(hideSystemBars = hideSystemBars)
    BackHandler(enabled = hideSystemBars) { isTopBarVisible = true }

    val webClient = remember(virtualHost) { ZipAssetWebViewClient(virtualHost) }
    webClient.assetStore = assetStore

    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Box(modifier = Modifier.fillMaxSize()) {
            Box(
                modifier = Modifier.fillMaxSize().then(
                    if (hideSystemBars) Modifier
                    else Modifier.windowInsetsPadding(WindowInsets.statusBars).windowInsetsPadding(WindowInsets.navigationBars)
                )
            ) {
                when {
                    errorMessage != null -> Text(
                        text = errorMessage,
                        modifier = Modifier.align(Alignment.Center).padding(24.dp),
                        color = MaterialTheme.colorScheme.error
                    )
                    html == null -> CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
                    else -> AndroidView(
                        factory = { ctx ->
                            WebView(ctx).apply {
                                settings.apply {
                                    val isViewport = zoomMode == ReadingZoomMode.VIEWPORT
                                    builtInZoomControls = isViewport
                                    setSupportZoom(isViewport)
                                    displayZoomControls = false
                                    allowFileAccess = false
                                    allowContentAccess = false
                                    blockNetworkLoads = true
                                    javaScriptEnabled = false
                                    if (!isViewport) textZoom = textZoomPercent
                                }
                                attachReadingWebViewInteraction(
                                    webView = this,
                                    onBarsVisibilityChange = { isTopBarVisible = it },
                                    onToggleBars = { isTopBarVisible = !isTopBarVisible },
                                    onTextZoomChange = if (zoomMode == ReadingZoomMode.TEXT_REFLOW) {
                                        { newZoom ->
                                            textZoomPercent = newZoom
                                            ReadingProgressStore.setWebDocTextZoom(context, newZoom)
                                        }
                                    } else null
                                )
                                webViewClient = webClient
                                onWebViewChanged?.invoke(this)
                            }
                        },
                        update = { webView ->
                            onWebViewChanged?.invoke(webView)
                            if (zoomMode == ReadingZoomMode.TEXT_REFLOW) webView.settings.textZoom = textZoomPercent
                            if (webView.tag != contentVersion) {
                                webView.tag = contentVersion
                                webView.loadDataWithBaseURL(baseUrl, html, "text/html", "UTF-8", null)
                            }
                        },
                        onRelease = { webView ->
                            onWebViewChanged?.invoke(null)
                            webView.stopLoading()
                            webView.loadUrl("about:blank")
                            webView.destroy()
                        },
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }

            AnimatedVisibility(
                visible = isTopBarVisible,
                modifier = Modifier.align(Alignment.TopCenter),
                enter = fadeIn() + slideInVertically { -it },
                exit = fadeOut() + slideOutVertically { -it }
            ) {
                Surface(color = MaterialTheme.colorScheme.surface.copy(alpha = 0.96f), shadowElevation = 2.dp) {
                    AppTopAppBar(
                        title = title,
                        subtitle = subtitle,
                        actions = {
                            extraActions()
                            OverflowMenu { dismiss ->
                                if (zoomMode == ReadingZoomMode.TEXT_REFLOW) {
                                    MenuItem(null, stringResource(R.string.viewer_font_larger)) {
                                        dismiss()
                                        textZoomPercent = (textZoomPercent + 15).coerceAtMost(220)
                                        ReadingProgressStore.setWebDocTextZoom(context, textZoomPercent)
                                    }
                                    MenuItem(null, stringResource(R.string.viewer_font_smaller)) {
                                        dismiss()
                                        textZoomPercent = (textZoomPercent - 15).coerceAtLeast(70)
                                        ReadingProgressStore.setWebDocTextZoom(context, textZoomPercent)
                                    }
                                }
                                MenuItem(
                                    null,
                                    stringResource(
                                        if (isImmersive) R.string.text_reader_exit_immersive
                                        else R.string.text_reader_enter_immersive
                                    )
                                ) {
                                    dismiss()
                                    isImmersive = !isImmersive
                                    isTopBarVisible = !isImmersive
                                }
                            }
                        }
                    )
                }
            }
        }
    }
}

@Composable
internal fun CellContentDialog(
    text: String,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    AlertDialog(
        onDismissRequest = onDismiss,
        text = { Text(text) },
        confirmButton = {
            TextButton(
                onClick = {
                    clipboardManager.copyText(text, context)
                    onDismiss()
                }
            ) { Text(stringResource(R.string.copy)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(android.R.string.ok))
            }
        }
    )
}
