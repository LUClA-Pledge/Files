package me.zhanghai.android.files.viewer.web

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.net.Uri
import android.webkit.MimeTypeMap
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import java8.nio.file.Files
import java8.nio.file.LinkOption
import java8.nio.file.Path
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.zhanghai.android.files.R
import me.zhanghai.android.files.app.AppActivity
import me.zhanghai.android.files.provider.common.newInputStream
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.files.theme.LocalAppColors
import me.zhanghai.android.files.ui.ActionButton
import me.zhanghai.android.files.ui.AppTopAppBar
import me.zhanghai.android.files.ui.MenuItem
import me.zhanghai.android.files.ui.OverflowMenu
import me.zhanghai.android.files.ui.queryDisplayName
import me.zhanghai.android.files.util.createIntent
import me.zhanghai.android.files.util.extraPath
import me.zhanghai.android.files.util.startActivitySafe
import me.zhanghai.android.files.viewer.common.DocumentParseSupport
import me.zhanghai.android.files.viewer.common.ReadingProgressStore
import me.zhanghai.android.files.viewer.common.ReadingSystemBarsEffect
import me.zhanghai.android.files.viewer.common.ViewerInput
import me.zhanghai.android.files.viewer.common.attachReadingWebViewInteraction
import me.zhanghai.android.files.viewer.text.TextEditorActivity
import me.zhanghai.android.files.viewer.text.detectCharset
import java.io.ByteArrayInputStream

/**
 * Sandboxed Markdown & HTML rich viewer with dark-theme styling, optional JS toggle, and
 * one-tap switching to the built-in text editor.
 */
class WebViewerActivity : AppActivity() {
    @Composable
    override fun Content() {
        val path = intent.extraPath
        val uri = intent.data
        if (path == null && uri == null) {
            LaunchedEffect(Unit) { finish() }
            return
        }
        val mimeType = intent.type.orEmpty()
        WebViewerScreen(path = path, uri = uri, mimeType = mimeType)
    }
}

private enum class WebDocMode {
    HTML,
    MARKDOWN,
    EML,
    MHTML,
    IPYNB,
    OFD,
    XMIND;

    val isReadingDoc: Boolean
        get() = this != HTML
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun WebViewerScreen(path: Path?, uri: Uri?, mimeType: String) {
    val context = LocalContext.current
    val activity = LocalActivity.current
    val configuration = LocalConfiguration.current
    val isLandscape = configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
    val isDark = LocalAppColors.current.isDark
    val bgHex = "#%06X".format(0xFFFFFF and MaterialTheme.colorScheme.surface.toArgb())
    val fgHex = "#%06X".format(0xFFFFFF and MaterialTheme.colorScheme.onSurface.toArgb())
    val mutedHex = "#%06X".format(0xFFFFFF and MaterialTheme.colorScheme.onSurfaceVariant.toArgb())
    val accentHex = "#%06X".format(0xFFFFFF and MaterialTheme.colorScheme.primary.toArgb())
    val codeBgHex = if (isDark) "#2B2D30" else "#F4F5F7"
    val borderHex = if (isDark) "#3C4043" else "#DADCE0"

    val title by produceState(
        path?.fileName?.toString() ?: uri?.lastPathSegment.orEmpty(),
        context,
        path,
        uri
    ) {
        if (path == null && uri != null) {
            context.queryDisplayName(uri)?.let { value = it }
        }
    }

    val mode = remember(title, mimeType) {
        val lower = title.lowercase()
        when {
            mimeType == "application/ofd" || mimeType == "application/vnd.ofd" ||
                lower.endsWith(".ofd") -> WebDocMode.OFD
            mimeType == "application/vnd.xmind.workbook" || lower.endsWith(".xmind") -> WebDocMode.XMIND
            mimeType == "message/rfc822" || lower.endsWith(".eml") -> WebDocMode.EML
            mimeType == "multipart/related" || mimeType == "application/x-mimearchive" ||
                lower.endsWith(".mht") || lower.endsWith(".mhtml") -> WebDocMode.MHTML
            mimeType == "application/x-ipynb+json" || lower.endsWith(".ipynb") -> WebDocMode.IPYNB
            mimeType.contains("markdown") || lower.endsWith(".md") ||
                lower.endsWith(".markdown") || lower.endsWith(".mkd") -> WebDocMode.MARKDOWN
            else -> WebDocMode.HTML
        }
    }
    val isReadingDoc = mode.isReadingDoc

    // Local HTML pages (including WebGL/Three.js, interactive charts and single-file apps)
    // commonly rely on JS modules and external CDNs, so keep both enabled by default for local
    // files (sibling access is already guarded against symlink escape and restricted to static
    // web assets). External content:// HTML and reading docs stay script-free and offline by
    // default until explicitly enabled.
    val isLocalFile = path != null
    var enableJs by rememberSaveable(isReadingDoc, isLocalFile) {
        mutableStateOf(!isReadingDoc && isLocalFile)
    }
    var allowNetwork by rememberSaveable(isReadingDoc, isLocalFile) {
        mutableStateOf(!isReadingDoc && isLocalFile)
    }
    var isFullscreen by rememberSaveable(isReadingDoc) {
        mutableStateOf(!isReadingDoc && Settings.HTML_VIEWER_FULLSCREEN.value)
    }
    var isReadingTopBarVisible by rememberSaveable(isReadingDoc) { mutableStateOf(true) }
    var isReadingImmersive by rememberSaveable(isReadingDoc) { mutableStateOf(false) }
    var textZoomPercent by rememberSaveable(isReadingDoc) {
        mutableIntStateOf(ReadingProgressStore.getWebDocTextZoom(context))
    }
    var loadProgress by remember { mutableIntStateOf(100) }
    var htmlContent by remember(path, uri, isDark) { mutableStateOf<String?>(null) }
    var contentVersion by remember { mutableIntStateOf(0) }
    var reloadToken by remember(path, uri) { mutableIntStateOf(0) }
    var lastFileSignature by remember(path) { mutableStateOf<Pair<Long, Long>?>(null) }
    var errorMessage by remember(path, uri) { mutableStateOf<String?>(null) }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        if (path != null) {
            val sig = runCatching {
                Files.getLastModifiedTime(path, LinkOption.NOFOLLOW_LINKS).toMillis() to
                    Files.size(path)
            }.getOrNull()
            if (sig != null) {
                if (lastFileSignature != null && lastFileSignature != sig) {
                    reloadToken++
                }
                lastFileSignature = sig
            }
        }
    }

    val hideSystemBars = if (isReadingDoc) {
        isReadingImmersive && !isReadingTopBarVisible
    } else {
        isFullscreen
    }
    ReadingSystemBarsEffect(hideSystemBars = hideSystemBars)

    BackHandler(enabled = if (isReadingDoc) isReadingImmersive && !isReadingTopBarVisible else isFullscreen) {
        if (isReadingDoc) {
            isReadingTopBarVisible = true
        } else {
            isFullscreen = false
        }
    }

    LaunchedEffect(path, uri, isDark, mode, reloadToken) {
        htmlContent = null
        errorMessage = null
        try {
            htmlContent = when (mode) {
                WebDocMode.OFD -> ViewerInput.materializeToFile(context, path, uri, "ofd").use { handle ->
                    withContext(Dispatchers.IO) {
                        OfdHtmlConverter.convert(handle.file, bgHex, fgHex, mutedHex, borderHex)
                    }
                }
                WebDocMode.XMIND -> ViewerInput.materializeToFile(context, path, uri, "xmind").use { handle ->
                    withContext(Dispatchers.IO) {
                        XmindHtmlConverter.convert(handle.file, bgHex, fgHex, mutedHex, accentHex, borderHex)
                    }
                }
                else -> {
                    val (bytes, _) = ViewerInput.readBytesLimited(context, path, uri, maxBytes = 10 * 1024 * 1024)
                    val palette = WebThemePalette(bgHex, fgHex, mutedHex, accentHex, codeBgHex, borderHex)
                    withContext(Dispatchers.Default) {
                        when (mode) {
                            WebDocMode.MARKDOWN -> {
                                val rawText = String(bytes, bytes.detectCharset())
                                MarkdownRenderer.toHtmlDocument(
                                    markdown = rawText,
                                    bgHex = bgHex,
                                    fgHex = fgHex,
                                    mutedHex = mutedHex,
                                    accentHex = accentHex,
                                    codeBgHex = codeBgHex,
                                    borderHex = borderHex
                                )
                            }
                            WebDocMode.EML -> EmlRenderer.toHtmlDocument(bytes, palette)
                            WebDocMode.MHTML -> MhtmlRenderer.toHtmlDocument(bytes, palette)
                            WebDocMode.IPYNB -> IpynbRenderer.toHtmlDocument(String(bytes, bytes.detectCharset()), palette)
                            WebDocMode.HTML -> String(bytes, bytes.detectCharset())
                            WebDocMode.OFD, WebDocMode.XMIND -> ""
                        }
                    }
                }
            }
            contentVersion++
        } catch (t: Throwable) {
            t.printStackTrace()
            errorMessage = t.message ?: t.toString()
        }
    }

    val barTitle = title.ifEmpty {
        stringResource(
            when (mode) {
                WebDocMode.MARKDOWN -> R.string.markdown_viewer_title
                WebDocMode.EML -> R.string.eml_viewer_title
                WebDocMode.MHTML -> R.string.mhtml_viewer_title
                WebDocMode.IPYNB -> R.string.ipynb_viewer_title
                WebDocMode.OFD, WebDocMode.XMIND, WebDocMode.HTML -> R.string.html_viewer_title
            }
        )
    }

    val topBarContent: @Composable () -> Unit = {
        AppTopAppBar(
            title = barTitle,
            actions = {
                if (!isReadingDoc) {
                    ActionButton(
                        R.drawable.fullscreen_icon_white_24dp,
                        stringResource(R.string.web_viewer_enter_fullscreen)
                    ) {
                        isFullscreen = true
                    }
                    ActionButton(
                        R.drawable.screen_rotation_icon_white_24dp,
                        stringResource(R.string.viewer_toggle_orientation)
                    ) {
                        activity?.requestedOrientation = if (isLandscape) {
                            ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                        } else {
                            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                        }
                    }
                }
                if (path != null) {
                    ActionButton(
                        R.drawable.edit_icon,
                        stringResource(R.string.viewer_edit_source)
                    ) {
                        val editIntent = TextEditorActivity::class.createIntent().apply {
                            extraPath = path
                            putExtra(TextEditorActivity.EXTRA_START_IN_EDIT_MODE, true)
                        }
                        context.startActivitySafe(editIntent)
                    }
                }
                OverflowMenu { dismiss ->
                    if (isReadingDoc) {
                        if (mode != WebDocMode.MHTML) {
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
                            iconRes = null,
                            title = stringResource(
                                if (isReadingImmersive) {
                                    R.string.text_reader_exit_immersive
                                } else {
                                    R.string.text_reader_enter_immersive
                                }
                            )
                        ) {
                            dismiss()
                            if (!isReadingImmersive) {
                                isReadingImmersive = true
                                isReadingTopBarVisible = false
                            } else {
                                isReadingImmersive = false
                                isReadingTopBarVisible = true
                            }
                        }
                    } else {
                        MenuItem(
                            iconRes = null,
                            title = stringResource(
                                if (enableJs) {
                                    R.string.web_viewer_disable_js
                                } else {
                                    R.string.web_viewer_enable_js
                                }
                            )
                        ) {
                            dismiss()
                            enableJs = !enableJs
                        }
                    }
                    MenuItem(
                        iconRes = null,
                        title = stringResource(
                            if (allowNetwork) {
                                R.string.web_viewer_block_network
                            } else {
                                R.string.web_viewer_allow_network
                            }
                        )
                    ) {
                        dismiss()
                        allowNetwork = !allowNetwork
                    }
                }
            }
        )
    }

    val webBody: @Composable (Modifier) -> Unit = { bodyModifier ->
        Box(modifier = bodyModifier) {
            when {
                errorMessage != null -> Text(
                    text = errorMessage!!,
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(24.dp),
                    color = MaterialTheme.colorScheme.error
                )
                htmlContent == null -> CircularProgressIndicator(
                    modifier = Modifier.align(Alignment.Center)
                )
                else -> {
                    val rendered = htmlContent!!
                    val effectiveJs = !isReadingDoc && enableJs
                    val effectiveNetwork = allowNetwork
                    val parentDir = remember(path) { path?.parent }
                    val viewerClient = remember(context, parentDir) {
                        LocalAwareWebViewClient(context, parentDir)
                    }
                    AndroidView(
                        factory = { ctx ->
                            WebView(ctx).apply {
                                val useReflowZoom = isReadingDoc && mode != WebDocMode.MHTML
                                settings.apply {
                                    builtInZoomControls = !useReflowZoom
                                    setSupportZoom(!useReflowZoom)
                                    displayZoomControls = false
                                    loadWithOverviewMode = true
                                    useWideViewPort = !isReadingDoc || mode == WebDocMode.MHTML
                                    allowFileAccess = false
                                    allowContentAccess = false
                                    domStorageEnabled = !isReadingDoc
                                    mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                                    mediaPlaybackRequiresUserGesture = false
                                    blockNetworkLoads = !effectiveNetwork
                                    javaScriptEnabled = effectiveJs
                                    if (useReflowZoom) {
                                        textZoom = textZoomPercent
                                    }
                                }
                                webViewClient = viewerClient
                                webChromeClient = object : WebChromeClient() {
                                    override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                        loadProgress = newProgress
                                    }
                                }
                                if (isReadingDoc) {
                                    attachReadingWebViewInteraction(
                                        webView = this,
                                        onBarsVisibilityChange = { visible ->
                                            isReadingTopBarVisible = visible
                                        },
                                        onToggleBars = {
                                            isReadingTopBarVisible = !isReadingTopBarVisible
                                        },
                                        onTextZoomChange = if (useReflowZoom) {
                                            { newZoom ->
                                                textZoomPercent = newZoom
                                                ReadingProgressStore.setWebDocTextZoom(context, newZoom)
                                            }
                                        } else {
                                            null
                                        }
                                    )
                                }
                            }
                        },
                        update = { webView ->
                            viewerClient.allowNetwork = effectiveNetwork
                            webView.settings.javaScriptEnabled = effectiveJs
                            webView.settings.blockNetworkLoads = !effectiveNetwork
                            webView.settings.domStorageEnabled = !isReadingDoc
                            if (isReadingDoc && mode != WebDocMode.MHTML) {
                                webView.settings.textZoom = textZoomPercent
                            }
                            val tagKey = Triple(contentVersion, effectiveJs, effectiveNetwork)
                            if (webView.tag != tagKey) {
                                webView.tag = tagKey
                                loadProgress = 0
                                webView.loadDataWithBaseURL(
                                    LOCAL_BASE_URL,
                                    rendered,
                                    "text/html",
                                    "UTF-8",
                                    null
                                )
                            }
                        },
                        onRelease = { webView ->
                            webView.stopLoading()
                            webView.loadUrl("about:blank")
                            webView.destroy()
                        },
                        modifier = Modifier.fillMaxSize()
                    )
                    if (loadProgress in 1..99) {
                        LinearProgressIndicator(
                            progress = { loadProgress / 100f },
                            modifier = Modifier
                                .fillMaxWidth()
                                .align(Alignment.TopCenter)
                        )
                    }
                }
            }
        }
    }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background
    ) {
        if (isReadingDoc) {
            Box(modifier = Modifier.fillMaxSize()) {
                webBody(
                    Modifier
                        .fillMaxSize()
                        .then(
                            if (hideSystemBars) {
                                Modifier
                            } else {
                                Modifier
                                    .windowInsetsPadding(WindowInsets.statusBars)
                                    .windowInsetsPadding(WindowInsets.navigationBars)
                            }
                        )
                )
                AnimatedVisibility(
                    visible = isReadingTopBarVisible,
                    modifier = Modifier.align(Alignment.TopCenter),
                    enter = fadeIn() + slideInVertically { -it },
                    exit = fadeOut() + slideOutVertically { -it }
                ) {
                    Surface(
                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.96f),
                        shadowElevation = 2.dp
                    ) {
                        topBarContent()
                    }
                }
            }
        } else {
            Column(modifier = Modifier.fillMaxSize()) {
                AnimatedVisibility(
                    visible = !isFullscreen,
                    enter = fadeIn() + expandVertically(),
                    exit = fadeOut() + shrinkVertically()
                ) {
                    topBarContent()
                }
                webBody(
                    Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .then(
                            if (isFullscreen) {
                                Modifier
                            } else {
                                Modifier.windowInsetsPadding(WindowInsets.navigationBars)
                            }
                        )
                )
            }
        }
    }
}

private const val LOCAL_HOST = "local.vfiles"
private const val LOCAL_BASE_URL = "https://$LOCAL_HOST/"

internal fun resolveSafeSiblingPath(baseDir: Path, rawPath: String?): Path? {
    val cleanPath = rawPath?.trimStart('/').orEmpty()
    if (cleanPath.isEmpty() || cleanPath.contains('\\') || cleanPath.any { it.code < 0x20 }) {
        return null
    }
    val segments = cleanPath.split('/').filter { it.isNotEmpty() }
    if (segments.isEmpty() || segments.any { it == "." || it == ".." }) {
        return null
    }
    return runCatching {
        var candidate = baseDir
        for (segment in segments) {
            candidate = candidate.resolve(segment)
            if (Files.isSymbolicLink(candidate)) {
                return null
            }
        }
        if (!Files.isRegularFile(candidate, LinkOption.NOFOLLOW_LINKS)) {
            return null
        }
        val realBase = runCatching { baseDir.toRealPath() }.getOrNull()
        val realCandidate = runCatching { candidate.toRealPath() }.getOrNull()
        if (realBase != null && realCandidate != null && !realCandidate.startsWith(realBase)) {
            return null
        }
        candidate
    }.getOrNull()
}

private class LocalAwareWebViewClient(
    private val context: Context,
    private val parentDir: Path?
) : WebViewClient() {
    @Volatile
    var allowNetwork: Boolean = false

    override fun shouldInterceptRequest(
        view: WebView?,
        request: WebResourceRequest?
    ): WebResourceResponse? {
        val url = request?.url ?: return null
        val scheme = url.scheme?.lowercase()
        if (url.host.equals(LOCAL_HOST, ignoreCase = true)) {
            return resolveSiblingAsset(url.path) ?: WebResourceResponse(
                "text/plain",
                "UTF-8",
                404,
                "Not Found",
                emptyMap(),
                ByteArrayInputStream(ByteArray(0))
            )
        }
        if ((scheme == "http" || scheme == "https") && !allowNetwork) {
            return WebResourceResponse(
                "text/plain",
                "UTF-8",
                403,
                "Blocked",
                emptyMap(),
                ByteArrayInputStream(ByteArray(0))
            )
        }
        return null
    }

    override fun shouldOverrideUrlLoading(
        view: WebView?,
        request: WebResourceRequest?
    ): Boolean {
        val targetUri = request?.url ?: return true
        val scheme = targetUri.scheme?.lowercase()
        if (scheme == "http" || scheme == "https" || scheme == "mailto") {
            context.startActivitySafe(Intent(Intent.ACTION_VIEW, targetUri))
            return true
        }
        return true
    }

    private fun resolveSiblingAsset(rawPath: String?): WebResourceResponse? {
        val baseDir = parentDir ?: return null
        val candidate = resolveSafeSiblingPath(baseDir, rawPath) ?: return null
        val fileName = candidate.fileName?.toString() ?: return null
        return runCatching {
            val mimeType = guessWebMimeType(fileName) ?: return null
            val encoding = if (mimeType.startsWith("text/") || mimeType == "application/javascript" ||
                mimeType == "application/json" || mimeType == "image/svg+xml"
            ) "UTF-8" else null
            WebResourceResponse(
                mimeType,
                encoding,
                200,
                "OK",
                emptyMap(),
                candidate.newInputStream(LinkOption.NOFOLLOW_LINKS)
            )
        }.getOrNull()
    }

    private fun guessWebMimeType(fileName: String): String? {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        return when (ext) {
            "js", "mjs", "cjs" -> "application/javascript"
            "css" -> "text/css"
            "html", "htm" -> "text/html"
            "json", "map" -> "application/json"
            "svg" -> "image/svg+xml"
            "wasm" -> "application/wasm"
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "webp" -> "image/webp"
            "avif" -> "image/avif"
            "gif" -> "image/gif"
            "ico" -> "image/x-icon"
            "bmp" -> "image/bmp"
            "mp3" -> "audio/mpeg"
            "m4a", "aac" -> "audio/mp4"
            "ogg" -> "audio/ogg"
            "wav" -> "audio/wav"
            "mp4" -> "video/mp4"
            "webm" -> "video/webm"
            "woff2" -> "font/woff2"
            "woff" -> "font/woff"
            "ttf" -> "font/ttf"
            "otf" -> "font/otf"
            "glsl", "vert", "frag", "obj", "mtl", "gltf", "glb", "fbx", "stl", "hdr", "exr", "bin" ->
                "application/octet-stream"
            else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
                ?.takeIf { it.startsWith("image/") || it.startsWith("audio/") || it.startsWith("video/") || it.startsWith("font/") }
        }
    }
}

/**
 * Pure-Kotlin CommonMark-style renderer supporting headings, fenced code blocks, tables, lists,
 * checkboxes, blockquotes, links, images, bold/italic/strike/inline code.
 */
internal object MarkdownRenderer {
    private val HR_REGEX = Regex("^([-*_]\\s*){3,}$")
    private val HEADING_REGEX = Regex("^(#{1,6})\\s+(.*)$")
    private val TABLE_SEP_REGEX = Regex("^\\|?\\s*:?-+:?\\s*(\\|\\s*:?-+:?\\s*)+\\|?$")
    private val UL_REGEX = Regex("^[-*+]\\s+(.*)$")
    private val OL_REGEX = Regex("^\\d+\\.\\s+(.*)$")
    private val OL_CHECK_REGEX = Regex("^\\d+\\.\\s+.*")
    private val INLINE_CODE_REGEX = Regex("`([^`]+)`")
    private val BOLD_STAR_REGEX = Regex("\\*\\*([^*]+)\\*\\*")
    private val BOLD_UNDER_REGEX = Regex("__([^_]+)__")
    private val STRIKE_REGEX = Regex("~~([^~]+)~~")
    private val ITALIC_REGEX = Regex("\\*([^*]+)\\*")
    private val LINK_REGEX = Regex("\\[([^\\]]+)]\\(([^)]+)\\)")

    fun toHtmlDocument(
        markdown: String,
        bgHex: String,
        fgHex: String,
        mutedHex: String,
        accentHex: String,
        codeBgHex: String,
        borderHex: String
    ): String {
        val body = renderBody(markdown)
        return """
            <!DOCTYPE html>
            <html>
            <head>
            <meta charset="utf-8"/>
            <meta name="viewport" content="width=device-width, initial-scale=1.0"/>
            <style>
            body { background: $bgHex; color: $fgHex; font-family: -apple-system, Roboto, sans-serif;
                   line-height: 1.65; padding: 76px 16px 32px 16px; margin: 0; word-wrap: break-word; font-size: 15px; }
            h1, h2, h3, h4, h5, h6 { margin-top: 1.2em; margin-bottom: 0.5em; line-height: 1.3; }
            h1, h2 { border-bottom: 1px solid $borderHex; padding-bottom: 0.25em; }
            a { color: $accentHex; text-decoration: none; }
            code { background: $codeBgHex; padding: 2px 5px; border-radius: 4px; font-family: monospace; font-size: 0.9em; }
            pre { background: $codeBgHex; padding: 12px; border-radius: 6px; overflow-x: auto; }
            pre code { background: none; padding: 0; }
            blockquote { margin: 0.8em 0; padding: 4px 12px; border-left: 4px solid $accentHex; color: $mutedHex; }
            table { border-collapse: collapse; width: 100%; margin: 12px 0; display: block; overflow-x: auto; }
            th, td { border: 1px solid $borderHex; padding: 6px 10px; text-align: left; }
            th { background: $codeBgHex; }
            hr { border: none; border-top: 1px solid $borderHex; margin: 16px 0; }
            ul, ol { padding-left: 22px; }
            img { max-width: 100%; height: auto; border-radius: 4px; }
            </style>
            </head>
            <body>$body</body>
            </html>
        """.trimIndent()
    }

    internal fun renderBody(markdown: String): String {
        val lines = markdown.replace("\r\n", "\n").split('\n')
        val out = StringBuilder(markdown.length * 2)
        var i = 0
        var inUl = false
        var inOl = false

        fun closeLists() {
            if (inUl) { out.append("</ul>\n"); inUl = false }
            if (inOl) { out.append("</ol>\n"); inOl = false }
        }

        while (i < lines.size) {
            val line = lines[i]
            val trimmed = line.trim()

            // Fenced code block
            if (trimmed.startsWith("```") || trimmed.startsWith("~~~")) {
                closeLists()
                val fence = trimmed.take(3)
                out.append("<pre><code>")
                i++
                while (i < lines.size && !lines[i].trim().startsWith(fence)) {
                    out.append(escapeHtml(lines[i])).append('\n')
                    i++
                }
                out.append("</code></pre>\n")
                i++
                continue
            }

            if (trimmed.isEmpty()) {
                closeLists()
                i++
                continue
            }

            // Horizontal rule
            if (trimmed.matches(HR_REGEX)) {
                closeLists()
                out.append("<hr/>\n")
                i++
                continue
            }

            // Heading
            val headingMatch = HEADING_REGEX.find(trimmed)
            if (headingMatch != null) {
                closeLists()
                val level = headingMatch.groupValues[1].length
                out.append("<h$level>").append(renderInline(headingMatch.groupValues[2])).append("</h$level>\n")
                i++
                continue
            }

            // Table (header | separator | rows)
            if (trimmed.contains('|') && i + 1 < lines.size &&
                lines[i + 1].trim().matches(TABLE_SEP_REGEX)
            ) {
                closeLists()
                out.append("<table><thead><tr>")
                splitTableRow(trimmed).forEach { cell ->
                    out.append("<th>").append(renderInline(cell)).append("</th>")
                }
                out.append("</tr></thead><tbody>\n")
                i += 2
                while (i < lines.size && lines[i].contains('|') && lines[i].trim().isNotEmpty()) {
                    out.append("<tr>")
                    splitTableRow(lines[i].trim()).forEach { cell ->
                        out.append("<td>").append(renderInline(cell)).append("</td>")
                    }
                    out.append("</tr>\n")
                    i++
                }
                out.append("</tbody></table>\n")
                continue
            }

            // Blockquote
            if (trimmed.startsWith(">")) {
                closeLists()
                out.append("<blockquote>")
                while (i < lines.size && lines[i].trim().startsWith(">")) {
                    out.append(renderInline(lines[i].trim().removePrefix(">").trim())).append("<br/>")
                    i++
                }
                out.append("</blockquote>\n")
                continue
            }

            // Unordered list / Task list
            val ulMatch = UL_REGEX.find(trimmed)
            if (ulMatch != null) {
                if (inOl) { out.append("</ol>\n"); inOl = false }
                if (!inUl) { out.append("<ul>\n"); inUl = true }
                val itemText = ulMatch.groupValues[1]
                val formatted = when {
                    itemText.startsWith("[x] ", ignoreCase = true) ->
                        "<input type=\"checkbox\" checked disabled/> " + renderInline(itemText.drop(4))
                    itemText.startsWith("[ ] ") ->
                        "<input type=\"checkbox\" disabled/> " + renderInline(itemText.drop(4))
                    else -> renderInline(itemText)
                }
                out.append("<li>").append(formatted).append("</li>\n")
                i++
                continue
            }

            // Ordered list
            val olMatch = OL_REGEX.find(trimmed)
            if (olMatch != null) {
                if (inUl) { out.append("</ul>\n"); inUl = false }
                if (!inOl) { out.append("<ol>\n"); inOl = true }
                out.append("<li>").append(renderInline(olMatch.groupValues[1])).append("</li>\n")
                i++
                continue
            }

            // Paragraph
            closeLists()
            out.append("<p>").append(renderInline(line))
            i++
            while (i < lines.size) {
                val next = lines[i].trim()
                if (next.isEmpty() || next.startsWith("#") || next.startsWith("```") ||
                    next.startsWith(">") || next.startsWith("- ") || next.startsWith("* ") ||
                    next.matches(OL_CHECK_REGEX)
                ) {
                    break
                }
                out.append("<br/>").append(renderInline(lines[i]))
                i++
            }
            out.append("</p>\n")
        }
        closeLists()
        return out.toString()
    }

    private fun splitTableRow(row: String): List<String> =
        row.removePrefix("|").removeSuffix("|").split('|').map { it.trim() }

    private fun renderInline(raw: String): String {
        var s = escapeHtml(raw)
        s = s.replace(INLINE_CODE_REGEX) { "<code>${it.groupValues[1]}</code>" }
        s = s.replace(BOLD_STAR_REGEX) { "<strong>${it.groupValues[1]}</strong>" }
        s = s.replace(BOLD_UNDER_REGEX) { "<strong>${it.groupValues[1]}</strong>" }
        s = s.replace(STRIKE_REGEX) { "<del>${it.groupValues[1]}</del>" }
        s = s.replace(ITALIC_REGEX) { "<em>${it.groupValues[1]}</em>" }
        s = s.replace(LINK_REGEX) { match ->
            val label = match.groupValues[1]
            val href = match.groupValues[2].trim()
            if (href.startsWith("http://") || href.startsWith("https://") || href.startsWith("mailto:")) {
                "<a href=\"$href\">$label</a>"
            } else {
                label
            }
        }
        return s
    }

    private fun escapeHtml(text: String): String = DocumentParseSupport.escapeHtml(text)
}
