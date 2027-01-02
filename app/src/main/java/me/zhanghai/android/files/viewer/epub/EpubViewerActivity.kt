package me.zhanghai.android.files.viewer.epub

import android.annotation.SuppressLint
import android.net.Uri
import android.util.Xml
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import java8.nio.file.Path
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.zhanghai.android.files.R
import me.zhanghai.android.files.app.AppActivity
import me.zhanghai.android.files.file.MimeType
import me.zhanghai.android.files.file.guessFromPath
import me.zhanghai.android.files.theme.LocalAppColors
import me.zhanghai.android.files.ui.AppTopAppBar
import me.zhanghai.android.files.ui.queryDisplayName
import me.zhanghai.android.files.util.extraPath
import me.zhanghai.android.files.util.showToast
import me.zhanghai.android.files.viewer.common.DocumentParseSupport
import me.zhanghai.android.files.viewer.common.ReadingProgressStore
import me.zhanghai.android.files.viewer.common.ReadingSystemBarsEffect
import me.zhanghai.android.files.viewer.common.ViewerInput
import me.zhanghai.android.files.viewer.common.attachReadingWebViewInteraction
import org.jsoup.Jsoup
import org.jsoup.parser.Parser
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.StringReader
import java.net.URLDecoder
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Traditional MD3 e-book reader supporting EPUB / MOBI / AZW3 / AZW with real NCX/NAV TOC,
 * slide/cover horizontal pagination and vertical scroll modes, three-zone tap & volume-key paging,
 * independent themes, typography controls, custom local fonts, header/footer status, bookmarks,
 * and full-book search.
 */
class EpubViewerActivity : AppActivity() {

    internal var onVolumeKeyPage: ((Int) -> Boolean)? = null

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            val delta = when (event.keyCode) {
                KeyEvent.KEYCODE_VOLUME_UP -> -1
                KeyEvent.KEYCODE_VOLUME_DOWN -> 1
                else -> 0
            }
            if (delta != 0 && onVolumeKeyPage?.invoke(delta) == true) {
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    @Composable
    override fun Content() {
        val path = intent.extraPath
        val uri = intent.data
        if (path == null && uri == null) {
            LaunchedEffect(Unit) { finish() }
            return
        }
        EpubViewerScreen(
            path = path,
            uri = uri,
            registerVolumeHandler = { handler -> onVolumeKeyPage = handler }
        )
    }
}

private const val CUSTOM_FONT_FILE_NAME = "epub_custom_font.ttf"
private const val CUSTOM_FONT_VIRTUAL_PATH = "__custom_font__.ttf"

internal data class EpubChapter(
    val title: String,
    val entryPath: String
)

internal interface OpenedBook : AutoCloseable {
    val bookTitle: String
    val chapters: List<EpubChapter>
    fun readChapterHtml(index: Int): String
    fun interceptResource(reqUrl: Uri): WebResourceResponse?
}

internal class EpubDrmProtectedException : Exception()

internal class OpenedEpub(
    override val bookTitle: String,
    override val chapters: List<EpubChapter>,
    val zip: ZipFile,
    val handle: ViewerInput.LocalFileHandle
) : OpenedBook {
    override fun readChapterHtml(index: Int): String {
        val entryPath = chapters[index].entryPath
        return zip.getEntry(entryPath)?.let { entry ->
            synchronized(zip) {
                zip.getInputStream(entry).use { EpubParser.decodeHtmlBytes(it.readBytes()) }
            }
        }.orEmpty()
    }

    override fun interceptResource(reqUrl: Uri): WebResourceResponse? {
        if (reqUrl.host != "epub.vfiles") return null
        val entryName = reqUrl.path?.removePrefix("/") ?: return null
        val zipEntry = zip.getEntry(entryName)
            ?: return WebResourceResponse("text/plain", "UTF-8", ByteArrayInputStream(ByteArray(0)))
        val bytes = runCatching {
            synchronized(zip) {
                zip.getInputStream(zipEntry).use { it.readBytes() }
            }
        }.getOrNull() ?: return null
        val mime = MimeType.guessFromPath(entryName).value
        return WebResourceResponse(mime, "UTF-8", ByteArrayInputStream(bytes))
    }

    override fun close() {
        runCatching { zip.close() }
        handle.close()
    }
}

private class MobiOpenedBookAdapter(
    private val mobi: OpenedMobiBook
) : OpenedBook {
    override val bookTitle: String
        get() = mobi.bookTitle
    override val chapters: List<EpubChapter> = mobi.chapters.mapIndexed { idx, ch ->
        EpubChapter(title = ch.title, entryPath = "mobi/$idx")
    }

    override fun readChapterHtml(index: Int): String =
        mobi.chapters.getOrNull(index)?.html.orEmpty()

    override fun interceptResource(reqUrl: Uri): WebResourceResponse? {
        if (reqUrl.host != "ebook.local") return null
        val seg = reqUrl.path?.removePrefix("/img/")?.toIntOrNull() ?: return null
        val (mime, bytes) = mobi.images[seg] ?: return null
        return WebResourceResponse(mime, null, ByteArrayInputStream(bytes))
    }

    override fun close() {
        mobi.close()
    }
}

private sealed interface EpubLoadState {
    data object Loading : EpubLoadState
    data class Error(val message: String) : EpubLoadState
    data class Ready(val epub: OpenedBook) : EpubLoadState
}

@SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
@Composable
private fun EpubViewerScreen(
    path: Path?,
    uri: Uri?,
    registerVolumeHandler: (((Int) -> Boolean)?) -> Unit
) {
    val context = LocalContext.current
    val activity = LocalActivity.current
    val scope = rememberCoroutineScope()
    val systemIsDark = LocalAppColors.current.isDark
    val systemBgHex = "#%06X".format(0xFFFFFF and MaterialTheme.colorScheme.surface.toArgb())
    val systemFgHex = "#%06X".format(0xFFFFFF and MaterialTheme.colorScheme.onSurface.toArgb())
    val systemAccentHex = "#%06X".format(0xFFFFFF and MaterialTheme.colorScheme.primary.toArgb())

    var config by remember { mutableStateOf(EpubReaderPrefs.load(context)) }
    val updateConfig: (EpubReaderConfig) -> Unit = { updated ->
        config = updated
        EpubReaderPrefs.save(context, updated)
    }

    val bgHex = config.themePreset.bgHex ?: systemBgHex
    val fgHex = config.themePreset.fgHex ?: systemFgHex
    val accentHex = config.themePreset.accentHex ?: systemAccentHex
    val readerBgColor = remember(bgHex) { Color(android.graphics.Color.parseColor(bgHex)) }
    val readerFgColor = remember(fgHex) { Color(android.graphics.Color.parseColor(fgHex)) }

    val fileName by produceState(
        path?.fileName?.toString() ?: uri?.lastPathSegment.orEmpty(),
        context,
        path,
        uri
    ) {
        if (path == null && uri != null) {
            context.queryDisplayName(uri)?.let { value = it }
        }
    }

    val initialProgress = remember(context, path, uri) {
        ReadingProgressStore.getEpubProgress(context, path, uri)
    }
    var loadState by remember(path, uri) { mutableStateOf<EpubLoadState>(EpubLoadState.Loading) }
    var chapterIndex by rememberSaveable(path, uri) {
        mutableIntStateOf(initialProgress?.chapterIndex ?: 0)
    }
    var chapterFraction by rememberSaveable(path, uri) {
        mutableFloatStateOf(initialProgress?.scrollFraction ?: 0f)
    }
    var currentPageInChapter by remember { mutableIntStateOf(0) }
    var totalPagesInChapter by remember { mutableIntStateOf(1) }
    var pendingTargetFraction by remember { mutableStateOf<Float?>(initialProgress?.scrollFraction) }
    var pendingStartAtLastPage by remember { mutableStateOf(false) }

    var isBarsVisible by rememberSaveable { mutableStateOf(false) }
    var activePanel by remember { mutableStateOf(EpubBottomPanel.NONE) }
    var isTocShown by remember { mutableStateOf(false) }
    var isBookmarksShown by remember { mutableStateOf(false) }
    var isSearchShown by remember { mutableStateOf(false) }

    var bookmarks by remember(path, uri) {
        mutableStateOf(ReadingProgressStore.getEpubBookmarks(context, path, uri))
    }
    var searchQuery by remember { mutableStateOf("") }
    var searchHits by remember { mutableStateOf<List<EpubSearchHit>>(emptyList()) }
    var isSearching by remember { mutableStateOf(false) }

    var activeWebView by remember { mutableStateOf<WebView?>(null) }
    var dragOffsetPx by remember { mutableFloatStateOf(0f) }

    val customFontFile = remember(context) { File(context.cacheDir, CUSTOM_FONT_FILE_NAME) }
    val fontPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { fontUri ->
        if (fontUri != null) {
            scope.launch(Dispatchers.IO) {
                val ok = runCatching {
                    context.contentResolver.openInputStream(fontUri)?.use { input ->
                        customFontFile.outputStream().use { output -> input.copyTo(output) }
                    } != null
                }.getOrDefault(false)
                if (ok) {
                    val fontName = context.queryDisplayName(fontUri) ?: fontUri.lastPathSegment ?: "CustomFont"
                    withContext(Dispatchers.Main) {
                        updateConfig(config.copy(customFontName = fontName))
                    }
                }
            }
        }
    }

    // Apply brightness override & keepScreenOn cleanly and restore on dispose.
    DisposableEffect(activity, config.brightnessOverride, config.keepScreenOn) {
        val window = activity?.window
        val originalBrightness = window?.attributes?.screenBrightness
            ?: WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        if (window != null) {
            val lp = window.attributes
            lp.screenBrightness = if (config.brightnessOverride < 0f) {
                WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            } else {
                config.brightnessOverride.coerceIn(0.05f, 1f)
            }
            window.attributes = lp
            if (config.keepScreenOn) {
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            } else {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
        onDispose {
            if (window != null) {
                val lp = window.attributes
                lp.screenBrightness = originalBrightness
                window.attributes = lp
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
    }

    val hideSystemBars = !isBarsVisible
    ReadingSystemBarsEffect(hideSystemBars = hideSystemBars)

    BackHandler(enabled = activePanel != EpubBottomPanel.NONE || isBarsVisible) {
        if (activePanel != EpubBottomPanel.NONE) {
            activePanel = EpubBottomPanel.NONE
        } else {
            isBarsVisible = false
        }
    }

    val ready = loadState as? EpubLoadState.Ready
    val epub = ready?.epub
    val safeIndex = if (epub != null && epub.chapters.isNotEmpty()) {
        chapterIndex.coerceIn(epub.chapters.indices)
    } else {
        0
    }
    val currentChapter = epub?.chapters?.getOrNull(safeIndex)

    val jumpToChapter: (Int, Float?, Boolean) -> Unit = { targetIdx, targetFrac, startAtLast ->
        if (epub != null && epub.chapters.isNotEmpty()) {
            val clamped = targetIdx.coerceIn(epub.chapters.indices)
            if (clamped == safeIndex) {
                // Same-chapter jump: WebView won't reload because renderSignature is unchanged,
                // so scroll/paginate directly in place without wiping totalPagesInChapter.
                val resolvedFrac = targetFrac?.coerceIn(0f, 1f) ?: if (startAtLast) 1f else 0f
                pendingStartAtLastPage = false
                pendingTargetFraction = null
                chapterFraction = resolvedFrac
                val wv = activeWebView
                if (wv != null) {
                    if (config.pageMode == EpubPageMode.SCROLL) {
                        val contentHeightPx = (wv.contentHeight * wv.resources.displayMetrics.density).toInt()
                        val maxScroll = (contentHeightPx - wv.height).coerceAtLeast(0)
                        wv.scrollTo(0, (maxScroll * resolvedFrac).roundToInt())
                    } else {
                        val safeTotal = totalPagesInChapter.coerceAtLeast(1)
                        val targetPage = ((safeTotal - 1) * resolvedFrac).roundToInt().coerceIn(0, safeTotal - 1)
                        currentPageInChapter = targetPage
                        wv.evaluateJavascript("window.__vfilesGoPage($targetPage);", null)
                    }
                }
            } else {
                pendingStartAtLastPage = startAtLast
                pendingTargetFraction = targetFrac
                chapterFraction = targetFrac ?: if (startAtLast) 1f else 0f
                currentPageInChapter = 0
                totalPagesInChapter = 1
                chapterIndex = clamped
            }
        }
    }

    val turnPage: (Int) -> Unit = { delta ->
        val wv = activeWebView
        if (epub != null && epub.chapters.isNotEmpty() && wv != null) {
            if (config.pageMode == EpubPageMode.SCROLL) {
                val step = (wv.height * 0.85f).roundToInt().coerceAtLeast(100)
                if (delta > 0) {
                    if (!wv.canScrollVertically(1) && safeIndex < epub.chapters.lastIndex) {
                        jumpToChapter(safeIndex + 1, 0f, false)
                    } else {
                        wv.scrollBy(0, step)
                    }
                } else {
                    if (!wv.canScrollVertically(-1) && safeIndex > 0) {
                        jumpToChapter(safeIndex - 1, 1f, false)
                    } else {
                        wv.scrollBy(0, -step)
                    }
                }
            } else {
                val target = currentPageInChapter + delta
                when {
                    target in 0 until totalPagesInChapter -> {
                        currentPageInChapter = target
                        chapterFraction = if (totalPagesInChapter <= 1) 0f else {
                            target.toFloat() / (totalPagesInChapter - 1).toFloat()
                        }
                        wv.evaluateJavascript("window.__vfilesGoPage($target);", null)
                    }
                    target >= totalPagesInChapter && safeIndex < epub.chapters.lastIndex -> {
                        jumpToChapter(safeIndex + 1, 0f, false)
                    }
                    target < 0 && safeIndex > 0 -> {
                        jumpToChapter(safeIndex - 1, null, true)
                    }
                }
            }
        }
    }

    val latestTurnPage by rememberUpdatedState(turnPage)
    val latestVolumeEnabled by rememberUpdatedState(
        config.volumeKeyPaging && !isTocShown && !isBookmarksShown && !isSearchShown
    )
    DisposableEffect(Unit) {
        registerVolumeHandler { delta ->
            if (!latestVolumeEnabled) return@registerVolumeHandler false
            latestTurnPage(delta)
            true
        }
        onDispose { registerVolumeHandler(null) }
    }

    // Persist reading progress only when the book actually loaded with valid chapters.
    val isBookReady = (loadState as? EpubLoadState.Ready)?.epub?.chapters?.isNotEmpty() == true
    val latestIsReady by rememberUpdatedState(isBookReady)
    val latestChapter by rememberUpdatedState(safeIndex)
    val latestFraction by rememberUpdatedState(chapterFraction)
    val latestFontSize by rememberUpdatedState(config.fontSizePercent)
    LaunchedEffect(isBookReady, safeIndex, currentPageInChapter, config.fontSizePercent) {
        if (isBookReady) {
            ReadingProgressStore.saveEpubProgress(
                context, path, uri, safeIndex, chapterFraction, config.fontSizePercent
            )
        }
    }
    DisposableEffect(path, uri) {
        onDispose {
            if (latestIsReady) {
                ReadingProgressStore.saveEpubProgress(
                    context, path, uri, latestChapter, latestFraction, latestFontSize
                )
            }
        }
    }

    // Open book
    LaunchedEffect(path, uri, fileName) {
        loadState = EpubLoadState.Loading
        loadState = try {
            val lower = fileName.lowercase()
            val isMobi = lower.endsWith(".mobi") || lower.endsWith(".azw3") || lower.endsWith(".azw")
            val handle = ViewerInput.materializeToFile(context, path, uri, if (isMobi) "mobi" else "epub")
            val opened: OpenedBook = withContext(Dispatchers.IO) {
                if (isMobi) MobiOpenedBookAdapter(MobiAzw3Reader.open(handle)) else EpubParser.open(handle)
            }
            EpubLoadState.Ready(opened)
        } catch (t: Throwable) {
            t.printStackTrace()
            val message = if (t is EpubDrmProtectedException) {
                context.getString(R.string.epub_viewer_drm_encrypted)
            } else {
                t.message ?: t.toString()
            }
            EpubLoadState.Error(message)
        }
    }

    DisposableEffect(loadState) {
        val readyState = loadState as? EpubLoadState.Ready
        onDispose { readyState?.epub?.close() }
    }

    // Full-book debounced search
    LaunchedEffect(epub, searchQuery, isSearchShown) {
        if (!isSearchShown || epub == null || searchQuery.isBlank()) {
            searchHits = emptyList()
            isSearching = false
            return@LaunchedEffect
        }
        delay(250L)
        isSearching = true
        val q = searchQuery.trim()
        val found = withContext(Dispatchers.IO) {
            val out = ArrayList<EpubSearchHit>()
            for (idx in epub.chapters.indices) {
                if (out.size >= 80) break
                val rawHtml = epub.readChapterHtml(idx)
                val plain = Jsoup.parse(rawHtml).text()
                val pos = plain.indexOf(q, ignoreCase = true)
                if (pos >= 0) {
                    val start = (pos - 24).coerceAtLeast(0)
                    val end = (pos + q.length + 48).coerceAtMost(plain.length)
                    val snippet = (if (start > 0) "…" else "") +
                        plain.substring(start, end) +
                        (if (end < plain.length) "…" else "")
                    out += EpubSearchHit(idx, epub.chapters[idx].title, snippet)
                }
            }
            out
        }
        searchHits = found
        isSearching = false
    }

    val overallPercent = if (epub != null && epub.chapters.isNotEmpty()) {
        (((safeIndex + chapterFraction.coerceIn(0f, 1f)) / epub.chapters.size.toFloat()) * 100f)
            .roundToInt()
            .coerceIn(0, 100)
    } else {
        0
    }
    val pageLabel = if (config.pageMode == EpubPageMode.SCROLL) {
        "${(chapterFraction * 100f).roundToInt()}%"
    } else {
        "${currentPageInChapter + 1} / ${totalPagesInChapter.coerceAtLeast(1)}"
    }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = readerBgColor
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(readerBgColor)
            ) {
                if (config.showHeaderFooter && currentChapter != null) {
                    EpubReaderHeaderBar(
                        chapterTitle = currentChapter.title,
                        textColor = readerFgColor,
                        includeStatusBarInset = !hideSystemBars
                    )
                }

                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxSize()
                        .then(
                            if (!config.showHeaderFooter && !hideSystemBars) {
                                Modifier
                                    .windowInsetsPadding(WindowInsets.statusBars)
                                    .windowInsetsPadding(WindowInsets.navigationBars)
                            } else {
                                Modifier
                            }
                        )
                ) {
                    when (val state = loadState) {
                        EpubLoadState.Loading -> CircularProgressIndicator(
                            modifier = Modifier.align(Alignment.Center)
                        )
                        is EpubLoadState.Error -> Text(
                            text = state.message,
                            modifier = Modifier
                                .align(Alignment.Center)
                                .padding(24.dp),
                            color = MaterialTheme.colorScheme.error
                        )
                        is EpubLoadState.Ready -> {
                            val book = state.epub
                            if (book.chapters.isEmpty()) {
                                Text(
                                    text = stringResource(R.string.empty),
                                    modifier = Modifier.align(Alignment.Center),
                                    color = readerFgColor
                                )
                            } else {
                                val chapter = book.chapters[safeIndex]
                                val hasCustomFont = config.customFontName != null && customFontFile.exists()
                                val renderSignature = remember(
                                    chapter.entryPath,
                                    bgHex,
                                    fgHex,
                                    accentHex,
                                    config.pageMode,
                                    config.fontSizePercent,
                                    config.lineHeight,
                                    config.paragraphSpacingEm,
                                    config.horizontalMarginDp,
                                    config.fontWeight,
                                    config.customFontName,
                                    systemIsDark
                                ) {
                                    "${chapter.entryPath}|$bgHex|$fgHex|$accentHex|${config.pageMode}|" +
                                        "${config.fontSizePercent}|${config.lineHeight}|${config.paragraphSpacingEm}|" +
                                        "${config.horizontalMarginDp}|${config.fontWeight}|${config.customFontName}|$systemIsDark"
                                }

                                // Preserve in-chapter reading fraction when typography/mode changes on the same chapter.
                                var lastChapterPath by remember { mutableStateOf(chapter.entryPath) }
                                LaunchedEffect(renderSignature) {
                                    if (lastChapterPath == chapter.entryPath && pendingTargetFraction == null && !pendingStartAtLastPage) {
                                        pendingTargetFraction = chapterFraction
                                    }
                                    lastChapterPath = chapter.entryPath
                                }

                                var chapterHtml by remember(renderSignature) { mutableStateOf<String?>(null) }
                                LaunchedEffect(renderSignature) {
                                    chapterHtml = withContext(Dispatchers.IO) {
                                        val raw = book.readChapterHtml(safeIndex)
                                        buildReaderChapterHtml(
                                            rawHtml = raw,
                                            bgHex = bgHex,
                                            fgHex = fgHex,
                                            accentHex = accentHex,
                                            config = config,
                                            hasCustomFont = hasCustomFont
                                        )
                                    }
                                }

                                val htmlToLoad = chapterHtml
                                if (htmlToLoad == null) {
                                    CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
                                } else {
                                    val baseUrl = "https://epub.vfiles/${chapter.entryPath}"
                                    val latestPageMode by rememberUpdatedState(config.pageMode)
                                    val latestToggleBars by rememberUpdatedState({
                                        if (activePanel != EpubBottomPanel.NONE) {
                                            activePanel = EpubBottomPanel.NONE
                                        } else {
                                            isBarsVisible = !isBarsVisible
                                        }
                                    })

                                    AndroidView(
                                        factory = { ctx ->
                                            val touchSlop = ViewConfiguration.get(ctx).scaledTouchSlop
                                            val chapterOverscrollThreshold = (ctx.resources.displayMetrics.density * 68f)
                                            WebView(ctx).apply {
                                                activeWebView = this
                                                setBackgroundColor(android.graphics.Color.parseColor(bgHex))
                                                isHorizontalScrollBarEnabled = false
                                                settings.apply {
                                                    allowFileAccess = false
                                                    allowContentAccess = false
                                                    blockNetworkLoads = true
                                                    javaScriptEnabled = true
                                                    builtInZoomControls = false
                                                    setSupportZoom(false)
                                                    displayZoomControls = false
                                                    textZoom = 100
                                                }

                                                addJavascriptInterface(
                                                    object {
                                                        @JavascriptInterface
                                                        fun onPaginationReady(total: Int, current: Int) {
                                                            post {
                                                                val safeTotal = total.coerceAtLeast(1)
                                                                totalPagesInChapter = safeTotal
                                                                val target = when {
                                                                    pendingStartAtLastPage -> {
                                                                        pendingStartAtLastPage = false
                                                                        pendingTargetFraction = null
                                                                        safeTotal - 1
                                                                    }
                                                                    pendingTargetFraction != null -> {
                                                                        val f = pendingTargetFraction!!.coerceIn(0f, 1f)
                                                                        pendingTargetFraction = null
                                                                        ((safeTotal - 1) * f).roundToInt().coerceIn(0, safeTotal - 1)
                                                                    }
                                                                    else -> current.coerceIn(0, safeTotal - 1)
                                                                }
                                                                currentPageInChapter = target
                                                                chapterFraction = if (safeTotal <= 1) 0f else {
                                                                    target.toFloat() / (safeTotal - 1).toFloat()
                                                                }
                                                                evaluateJavascript("window.__vfilesGoPage($target);", null)
                                                            }
                                                        }
                                                    },
                                                    "ReaderBridge"
                                                )

                                                // Touch handler supporting both paginated mode (3-zone tap + slide/cover drag)
                                                // and scroll mode (tap center to toggle menu + pull at top/bottom to switch chapter).
                                                val tapDetector = GestureDetector(
                                                    ctx,
                                                    object : GestureDetector.SimpleOnGestureListener() {
                                                        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                                                            val hitType = hitTestResult.type
                                                            val isInteractive = hitType == WebView.HitTestResult.SRC_ANCHOR_TYPE ||
                                                                hitType == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE
                                                            if (isInteractive) return false
                                                            val w = width.coerceAtLeast(1).toFloat()
                                                            val ratio = e.x / w
                                                            if (latestPageMode == EpubPageMode.SCROLL) {
                                                                latestToggleBars()
                                                            } else {
                                                                when {
                                                                    ratio < 0.30f -> latestTurnPage(-1)
                                                                    ratio > 0.70f -> latestTurnPage(1)
                                                                    else -> latestToggleBars()
                                                                }
                                                            }
                                                            return false
                                                        }
                                                    }
                                                )

                                                var downX = 0f
                                                var downY = 0f
                                                var isDraggingHorizontal = false
                                                var scrollEdgePullY = 0f
                                                var scrollStartedAtBottom = false
                                                var scrollStartedAtTop = false

                                                setOnTouchListener { view, event ->
                                                    tapDetector.onTouchEvent(event)
                                                    if (latestPageMode == EpubPageMode.SCROLL) {
                                                        when (event.actionMasked) {
                                                            MotionEvent.ACTION_DOWN -> {
                                                                downY = event.y
                                                                scrollEdgePullY = 0f
                                                                scrollStartedAtBottom = !view.canScrollVertically(1)
                                                                scrollStartedAtTop = !view.canScrollVertically(-1)
                                                            }
                                                            MotionEvent.ACTION_MOVE -> {
                                                                val dy = event.y - downY
                                                                if (scrollStartedAtBottom && !view.canScrollVertically(1) && dy < 0f) {
                                                                    scrollEdgePullY = dy
                                                                } else if (scrollStartedAtTop && !view.canScrollVertically(-1) && dy > 0f) {
                                                                    scrollEdgePullY = dy
                                                                } else {
                                                                    scrollEdgePullY = 0f
                                                                }
                                                            }
                                                            MotionEvent.ACTION_UP -> {
                                                                val pull = scrollEdgePullY
                                                                scrollEdgePullY = 0f
                                                                if (pull < -chapterOverscrollThreshold) {
                                                                    latestTurnPage(1)
                                                                } else if (pull > chapterOverscrollThreshold) {
                                                                    latestTurnPage(-1)
                                                                }
                                                            }
                                                            MotionEvent.ACTION_CANCEL -> {
                                                                scrollEdgePullY = 0f
                                                            }
                                                        }
                                                        return@setOnTouchListener false
                                                    }
                                                    when (event.actionMasked) {
                                                        MotionEvent.ACTION_DOWN -> {
                                                            downX = event.x
                                                            downY = event.y
                                                            isDraggingHorizontal = false
                                                            dragOffsetPx = 0f
                                                            view.translationX = 0f
                                                        }
                                                        MotionEvent.ACTION_MOVE -> {
                                                            val dx = event.x - downX
                                                            val dy = event.y - downY
                                                            if (!isDraggingHorizontal && abs(dx) > touchSlop && abs(dx) > abs(dy) * 1.15f) {
                                                                isDraggingHorizontal = true
                                                            }
                                                            if (isDraggingHorizontal) {
                                                                val clamped = dx.coerceIn(-view.width * 0.75f, view.width * 0.75f)
                                                                dragOffsetPx = clamped
                                                                view.translationX = clamped
                                                                return@setOnTouchListener true
                                                            }
                                                        }
                                                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                                                            if (isDraggingHorizontal) {
                                                                val dx = dragOffsetPx
                                                                val threshold = view.width * 0.14f
                                                                dragOffsetPx = 0f
                                                                view.translationX = 0f
                                                                isDraggingHorizontal = false
                                                                if (dx < -threshold) {
                                                                    latestTurnPage(1)
                                                                } else if (dx > threshold) {
                                                                    latestTurnPage(-1)
                                                                }
                                                                return@setOnTouchListener true
                                                            }
                                                            dragOffsetPx = 0f
                                                            view.translationX = 0f
                                                        }
                                                    }
                                                    // Prevent WebView from performing native horizontal scroll while paginated.
                                                    event.actionMasked == MotionEvent.ACTION_MOVE
                                                }

                                                setOnScrollChangeListener { _, _, scrollY, _, _ ->
                                                    if (latestPageMode == EpubPageMode.SCROLL) {
                                                        val contentHeightPx = (contentHeight * resources.displayMetrics.density).toInt()
                                                        val maxScroll = (contentHeightPx - height).coerceAtLeast(0)
                                                        chapterFraction = if (maxScroll > 0) {
                                                            (scrollY.toFloat() / maxScroll.toFloat()).coerceIn(0f, 1f)
                                                        } else {
                                                            0f
                                                        }
                                                    }
                                                }

                                                webViewClient = object : WebViewClient() {
                                                    override fun onPageFinished(view: WebView?, url: String?) {
                                                        super.onPageFinished(view, url)
                                                        val targetView = view ?: return
                                                        if (latestPageMode == EpubPageMode.SCROLL) {
                                                            val targetFrac = pendingTargetFraction
                                                            val startAtEnd = pendingStartAtLastPage
                                                            if (targetFrac != null || startAtEnd) {
                                                                pendingTargetFraction = null
                                                                pendingStartAtLastPage = false
                                                                val frac = if (startAtEnd) 1f else (targetFrac ?: 0f)
                                                                targetView.postDelayed({
                                                                    val contentHeightPx = (
                                                                        targetView.contentHeight *
                                                                            targetView.resources.displayMetrics.density
                                                                        ).toInt()
                                                                    val maxScroll = (contentHeightPx - targetView.height).coerceAtLeast(0)
                                                                    if (maxScroll > 0) {
                                                                        targetView.scrollTo(0, (maxScroll * frac).toInt())
                                                                    }
                                                                }, 100L)
                                                            }
                                                        } else {
                                                            targetView.postDelayed({
                                                                targetView.evaluateJavascript("window.__vfilesRepaginate && window.__vfilesRepaginate();", null)
                                                            }, 80L)
                                                        }
                                                    }

                                                    override fun shouldInterceptRequest(
                                                        view: WebView?,
                                                        request: WebResourceRequest?
                                                    ): WebResourceResponse? {
                                                        val reqUrl = request?.url ?: return null
                                                        if (reqUrl.host == "epub.vfiles" &&
                                                            reqUrl.path?.removePrefix("/") == CUSTOM_FONT_VIRTUAL_PATH &&
                                                            customFontFile.exists()
                                                        ) {
                                                            return runCatching {
                                                                WebResourceResponse(
                                                                    "font/ttf",
                                                                    null,
                                                                    FileInputStream(customFontFile)
                                                                )
                                                            }.getOrNull()
                                                        }
                                                        return book.interceptResource(reqUrl) ?: WebResourceResponse(
                                                            "text/plain",
                                                            "UTF-8",
                                                            ByteArrayInputStream(ByteArray(0))
                                                        )
                                                    }

                                                    override fun shouldOverrideUrlLoading(
                                                        view: WebView?,
                                                        request: WebResourceRequest?
                                                    ): Boolean {
                                                        val reqUrl = request?.url ?: return true
                                                        if (reqUrl.host == "epub.vfiles") {
                                                            val targetPath = reqUrl.path?.removePrefix("/")
                                                            val idx = book.chapters.indexOfFirst { it.entryPath == targetPath }
                                                            if (idx >= 0) {
                                                                jumpToChapter(idx, 0f, false)
                                                            }
                                                        }
                                                        return true
                                                    }
                                                }
                                            }
                                        },
                                        update = { webView ->
                                            activeWebView = webView
                                            webView.setBackgroundColor(android.graphics.Color.parseColor(bgHex))
                                            webView.settings.textZoom = 100
                                            if (webView.tag != renderSignature) {
                                                webView.tag = renderSignature
                                                webView.loadDataWithBaseURL(
                                                    baseUrl,
                                                    htmlToLoad,
                                                    "text/html",
                                                    "UTF-8",
                                                    null
                                                )
                                            }
                                        },
                                        onRelease = { webView ->
                                            if (activeWebView === webView) activeWebView = null
                                            webView.stopLoading()
                                            webView.loadUrl("about:blank")
                                            webView.destroy()
                                        },
                                        modifier = Modifier.fillMaxSize()
                                    )
                                }
                            }
                        }
                    }
                }

                if (config.showHeaderFooter && currentChapter != null) {
                    EpubReaderFooterBar(
                        pageLabel = pageLabel,
                        overallPercent = overallPercent,
                        textColor = readerFgColor,
                        includeNavBarInset = !hideSystemBars
                    )
                }
            }

            // Top bar overlay
            AnimatedVisibility(
                visible = isBarsVisible,
                modifier = Modifier.align(Alignment.TopCenter),
                enter = fadeIn() + slideInVertically { -it },
                exit = fadeOut() + slideOutVertically { -it }
            ) {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.98f),
                    shadowElevation = 4.dp
                ) {
                    AppTopAppBar(
                        title = epub?.bookTitle?.ifBlank { fileName } ?: fileName.ifEmpty {
                            stringResource(R.string.epub_viewer_title)
                        },
                        subtitle = currentChapter?.title
                    )
                }
            }

            // MD3 Bottom control deck
            if (epub != null && epub.chapters.isNotEmpty()) {
                AnimatedVisibility(
                    visible = isBarsVisible,
                    modifier = Modifier.align(Alignment.BottomCenter),
                    enter = fadeIn() + slideInVertically { it },
                    exit = fadeOut() + slideOutVertically { it }
                ) {
                    EpubReaderBottomControls(
                        chapterIndex = safeIndex,
                        chapterCount = epub.chapters.size,
                        chapterTitle = currentChapter?.title.orEmpty(),
                        activePanel = activePanel,
                        config = config,
                        onSelectChapter = { idx -> jumpToChapter(idx, 0f, false) },
                        onTogglePanel = { activePanel = it },
                        onOpenToc = { isTocShown = true },
                        onOpenBookmarks = { isBookmarksShown = true },
                        onOpenSearch = { isSearchShown = true },
                        onUpdateConfig = updateConfig,
                        onPickCustomFont = {
                            fontPickerLauncher.launch(arrayOf("font/ttf", "font/otf", "application/x-font-ttf", "application/octet-stream", "*/*"))
                        },
                        onResetCustomFont = {
                            runCatching { customFontFile.delete() }
                            updateConfig(config.copy(customFontName = null))
                        }
                    )
                }
            }
        }
    }

    if (isTocShown && epub != null) {
        EpubTocDialog(
            chapters = epub.chapters.map { it.title },
            currentIndex = safeIndex,
            onSelect = { idx ->
                jumpToChapter(idx, 0f, false)
                isBarsVisible = false
                activePanel = EpubBottomPanel.NONE
            },
            onDismiss = { isTocShown = false }
        )
    }

    if (isBookmarksShown && epub != null) {
        EpubBookmarksDialog(
            bookmarks = bookmarks,
            onAddCurrent = {
                val bm = ReadingProgressStore.EpubBookmark(
                    chapterIndex = safeIndex,
                    chapterTitle = currentChapter?.title.orEmpty(),
                    fraction = chapterFraction,
                    createdAt = System.currentTimeMillis()
                )
                val updated = listOf(bm) + bookmarks
                bookmarks = updated
                ReadingProgressStore.saveEpubBookmarks(context, path, uri, updated)
                context.showToast(R.string.epub_reader_bookmark_added)
            },
            onSelect = { bm ->
                jumpToChapter(bm.chapterIndex, bm.fraction, false)
                isBarsVisible = false
                activePanel = EpubBottomPanel.NONE
            },
            onDelete = { bm ->
                val updated = bookmarks.filterNot { it.createdAt == bm.createdAt && it.chapterIndex == bm.chapterIndex }
                bookmarks = updated
                ReadingProgressStore.saveEpubBookmarks(context, path, uri, updated)
            },
            onDismiss = { isBookmarksShown = false }
        )
    }

    if (isSearchShown && epub != null) {
        EpubSearchDialog(
            query = searchQuery,
            isSearching = isSearching,
            hits = searchHits,
            onQueryChange = { searchQuery = it },
            onSelectHit = { hit ->
                jumpToChapter(hit.chapterIndex, 0f, false)
                isBarsVisible = false
                activePanel = EpubBottomPanel.NONE
            },
            onDismiss = { isSearchShown = false }
        )
    }
}

private fun buildReaderChapterHtml(
    rawHtml: String,
    bgHex: String,
    fgHex: String,
    accentHex: String,
    config: EpubReaderConfig,
    hasCustomFont: Boolean
): String {
    val isPaginated = config.pageMode != EpubPageMode.SCROLL
    val fontFaceCss = if (hasCustomFont) {
        """
        @font-face {
            font-family: 'VFilesCustomFont';
            src: url('https://epub.vfiles/$CUSTOM_FONT_VIRTUAL_PATH');
        }
        """.trimIndent()
    } else {
        ""
    }
    val fontFamilyRule = if (hasCustomFont) {
        "font-family: 'VFilesCustomFont', -apple-system, Roboto, serif !important;"
    } else {
        "font-family: -apple-system, Roboto, sans-serif;"
    }
    val marginPx = config.horizontalMarginDp
    val paraEm = "%.2f".format(config.paragraphSpacingEm)
    val lineH = "%.2f".format(config.lineHeight)
    val fontSizePx = (16f * (config.fontSizePercent / 100f)).coerceIn(11f, 36f)
    val fontSizeStr = "%.1f".format(fontSizePx)

    val layoutCss = if (isPaginated) {
        """
        html {
            margin: 0 !important;
            padding: 0 !important;
            height: 100% !important;
            overflow-x: auto !important;
            overflow-y: hidden !important;
            background: $bgHex !important;
            scrollbar-width: none !important;
        }
        html::-webkit-scrollbar, body::-webkit-scrollbar {
            display: none !important;
            width: 0 !important;
            height: 0 !important;
        }
        body {
            margin: 0 !important;
            padding: 12px ${marginPx}px 12px ${marginPx}px !important;
            height: 100vh !important;
            box-sizing: border-box !important;
            background: $bgHex !important;
            color: $fgHex !important;
            $fontFamilyRule
            font-size: ${fontSizeStr}px !important;
            font-weight: ${config.fontWeight} !important;
            line-height: $lineH !important;
            column-width: calc(100vw - ${marginPx * 2}px) !important;
            column-gap: ${marginPx * 2}px !important;
            column-fill: auto !important;
            word-wrap: break-word !important;
            overflow-wrap: break-word !important;
        }
        """.trimIndent()
    } else {
        """
        html, body {
            background: $bgHex !important;
            color: $fgHex !important;
            $fontFamilyRule
            font-size: ${fontSizeStr}px !important;
            font-weight: ${config.fontWeight} !important;
            line-height: $lineH !important;
            padding: 16px ${marginPx}px 56px ${marginPx}px !important;
            margin: 0 !important;
            word-wrap: break-word;
        }
        """.trimIndent()
    }

    val commonCss = """
        <style>
        $fontFaceCss
        $layoutCss
        body, body * {
            color: $fgHex !important;
            background-color: transparent !important;
            border-color: ${fgHex}44 !important;
        }
        p, div, span, li, blockquote, dd, dt, td, th {
            font-size: inherit !important;
            line-height: $lineH !important;
        }
        p { margin-top: ${paraEm}em !important; margin-bottom: ${paraEm}em !important; }
        a, a * { color: $accentHex !important; }
        img, svg { max-width: 100% !important; max-height: 80vh !important; height: auto !important; break-inside: avoid; }
        h1, h2, h3 { break-after: avoid; }
        </style>
    """.trimIndent()

    val paginationScript = if (isPaginated) {
        """
        <script>
        (function() {
            var currentPage = 0;
            var totalPages = 1;
            var stride = window.innerWidth || 1;
            window.__vfilesRepaginate = function() {
                var w = Math.max(1, window.innerWidth);
                var h = Math.max(1, window.innerHeight);
                var margin = $marginPx;
                stride = w;
                document.body.style.height = h + 'px';
                document.body.style.columnWidth = Math.max(100, w - margin * 2) + 'px';
                document.body.style.columnGap = (margin * 2) + 'px';
                var scrollW = Math.max(w, document.documentElement.scrollWidth, document.body.scrollWidth);
                totalPages = Math.max(1, Math.ceil((scrollW - 2) / stride));
                if (currentPage >= totalPages) currentPage = totalPages - 1;
                document.documentElement.scrollLeft = currentPage * stride;
                window.scrollTo(currentPage * stride, 0);
                if (window.ReaderBridge && window.ReaderBridge.onPaginationReady) {
                    window.ReaderBridge.onPaginationReady(totalPages, currentPage);
                }
            };
            window.__vfilesGoPage = function(p) {
                currentPage = Math.max(0, Math.min(totalPages - 1, p));
                document.documentElement.scrollLeft = currentPage * stride;
                window.scrollTo(currentPage * stride, 0);
            };
            window.addEventListener('load', function() { setTimeout(window.__vfilesRepaginate, 30); });
            window.addEventListener('resize', function() { setTimeout(window.__vfilesRepaginate, 30); });
        })();
        </script>
        """.trimIndent()
    } else {
        ""
    }

    val viewportMeta = if (rawHtml.contains("name=\"viewport\"", ignoreCase = true) ||
        rawHtml.contains("name='viewport'", ignoreCase = true)
    ) {
        ""
    } else {
        """<meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no"/>"""
    }
    val headEnd = rawHtml.indexOf("</head>", ignoreCase = true)
    val withStyle = if (headEnd >= 0) {
        rawHtml.substring(0, headEnd) + viewportMeta + commonCss + rawHtml.substring(headEnd)
    } else {
        "<!DOCTYPE html><html><head><meta charset=\"utf-8\"/>$viewportMeta$commonCss</head><body>$rawHtml</body></html>"
    }
    if (paginationScript.isEmpty()) return withStyle
    val bodyEnd = withStyle.lastIndexOf("</body>", ignoreCase = true)
    return if (bodyEnd >= 0) {
        withStyle.substring(0, bodyEnd) + paginationScript + withStyle.substring(bodyEnd)
    } else {
        withStyle + paginationScript
    }
}

internal object EpubParser {
    private val XML_ENCODING_REGEX =
        Regex("""<\?xml[^>]*encoding\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    private val HTML_META_CHARSET_REGEX =
        Regex("""<meta\b[^>]*charset\s*=\s*["']?\s*([A-Za-z0-9._-]+)""", RegexOption.IGNORE_CASE)
    private val BARE_AMP_REGEX =
        Regex("""&(?!(?:amp|lt|gt|quot|apos|#\d+|#x[0-9a-fA-F]+);)""")
    private val ATTR_REGEX =
        Regex("""([A-Za-z_:][\w:.-]*)\s*=\s*(?:"([^"]*)"|'([^']*)')""")
    private val ROOTFILE_TAG_REGEX =
        Regex("""<(?:\w+:)?rootfile\b([^>]*)/?>""", RegexOption.IGNORE_CASE)
    private val TITLE_TAG_REGEX =
        Regex("""<(?:\w+:)?title\b[^>]*>(.*?)</(?:\w+:)?title>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val ITEM_TAG_REGEX =
        Regex("""<(?:\w+:)?item\b([^>]*)/?>""", RegexOption.IGNORE_CASE)
    private val ITEMREF_TAG_REGEX =
        Regex("""<(?:\w+:)?itemref\b([^>]*)/?>""", RegexOption.IGNORE_CASE)
    private val ENCRYPTED_DATA_REGEX =
        Regex("""<(?:\w+:)?EncryptedData\b[^>]*>(.*?)</(?:\w+:)?EncryptedData>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val ENC_METHOD_ALGO_REGEX =
        Regex("""<(?:\w+:)?EncryptionMethod\b[^>]*\bAlgorithm\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    private val CIPHER_REF_URI_REGEX =
        Regex("""<(?:\w+:)?CipherReference\b[^>]*\bURI\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    private val MARKUP_HINT_REGEX =
        Regex("""<(?:html|head|body|\?xml|!doctype|p|div|h1|h2|title|section|article|package)\b""", RegexOption.IGNORE_CASE)

    fun open(handle: ViewerInput.LocalFileHandle): OpenedEpub {
        val zip = ZipFile(handle.file)
        try {
            if (hasContentDrm(zip)) {
                throw EpubDrmProtectedException()
            }
            val opfPath = findOpfPath(zip)
            val opfDir = opfPath.substringBeforeLast('/', "")
            val manifestHrefs = LinkedHashMap<String, String>()
            val spineIds = ArrayList<String>()
            var bookTitle = ""
            var navHref: String? = null
            var ncxHref: String? = null

            zip.getEntry(opfPath)?.let { opfEntry ->
                val opfBytes = zip.getInputStream(opfEntry).use { it.readBytes() }
                if (looksLikeEncryptedBinary(opfBytes)) {
                    throw EpubDrmProtectedException()
                }
                val opfXml = sanitizeXml(decodeXmlBytes(opfBytes))
                val parsed = runCatching {
                    parseOpfWithPullParser(opfXml, manifestHrefs, spineIds)
                }
                if (parsed.isSuccess) {
                    val info = parsed.getOrThrow()
                    bookTitle = info.title
                    navHref = info.navHref
                    ncxHref = info.ncxHref
                }
                if (parsed.isFailure || manifestHrefs.isEmpty() || spineIds.isEmpty()) {
                    val regexInfo = parseOpfWithRegex(opfXml, manifestHrefs, spineIds)
                    if (bookTitle.isBlank()) bookTitle = regexInfo.title
                    if (navHref == null) navHref = regexInfo.navHref
                    if (ncxHref == null) ncxHref = regexInfo.ncxHref
                }
            }

            // Parse real TOC titles from EPUB3 nav.xhtml and/or EPUB2 toc.ncx.
            val tocTitles = LinkedHashMap<String, String>()
            ncxHref?.let { href ->
                resolveChapterEntryPath(zip, opfDir, href)?.let { ncxPath ->
                    parseNcxToc(zip, ncxPath, tocTitles)
                }
            }
            navHref?.let { href ->
                resolveChapterEntryPath(zip, opfDir, href)?.let { navPath ->
                    parseNavToc(zip, navPath, tocTitles)
                }
            }

            var chapters = spineIds.mapIndexedNotNull { index, idref ->
                val href = manifestHrefs[idref] ?: return@mapIndexedNotNull null
                val entryPath = resolveChapterEntryPath(zip, opfDir, href)
                    ?: return@mapIndexedNotNull null
                val realTitle = tocTitles[entryPath]
                    ?: entryPath.substringAfterLast('/').substringBeforeLast('.')
                        .ifBlank { "Chapter ${index + 1}" }
                EpubChapter(title = realTitle, entryPath = entryPath)
            }

            if (chapters.isEmpty()) {
                val fallbackEntries = ArrayList<String>()
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    if (!entry.isDirectory && (
                            entry.name.endsWith(".xhtml", ignoreCase = true) ||
                                entry.name.endsWith(".html", ignoreCase = true) ||
                                entry.name.endsWith(".htm", ignoreCase = true)
                            )
                    ) {
                        fallbackEntries += entry.name
                    }
                }
                fallbackEntries.sort()
                chapters = fallbackEntries.mapIndexed { index, entryPath ->
                    val realTitle = tocTitles[entryPath]
                        ?: entryPath.substringAfterLast('/').substringBeforeLast('.')
                            .ifBlank { "Chapter ${index + 1}" }
                    EpubChapter(title = realTitle, entryPath = entryPath)
                }
            }
            val firstEntry = chapters.firstOrNull()?.entryPath?.let { zip.getEntry(it) }
            if (firstEntry != null) {
                val firstBytes = zip.getInputStream(firstEntry).use { it.readBytes() }
                if (looksLikeEncryptedBinary(firstBytes)) {
                    throw EpubDrmProtectedException()
                }
            }
            return OpenedEpub(bookTitle = bookTitle, chapters = chapters, zip = zip, handle = handle)
        } catch (t: Throwable) {
            runCatching { zip.close() }
            handle.close()
            throw t
        }
    }

    private data class OpfInfo(
        val title: String,
        val navHref: String?,
        val ncxHref: String?
    )

    private fun parseNavToc(zip: ZipFile, navPath: String, outTitles: MutableMap<String, String>) {
        val entry = zip.getEntry(navPath) ?: return
        val navDir = navPath.substringBeforeLast('/', "")
        runCatching {
            val html = zip.getInputStream(entry).use { decodeHtmlBytes(it.readBytes()) }
            val doc = Jsoup.parse(html)
            val links = doc.select("nav[epub|type=toc] a[href], nav#toc a[href], nav a[href]")
            for (a in links) {
                val href = a.attr("href").trim()
                val label = a.text().trim()
                if (href.isNotEmpty() && label.isNotEmpty()) {
                    val resolved = resolveChapterEntryPath(zip, navDir, href)
                    if (resolved != null && !outTitles.containsKey(resolved)) {
                        outTitles[resolved] = label
                    }
                }
            }
        }
    }

    private fun parseNcxToc(zip: ZipFile, ncxPath: String, outTitles: MutableMap<String, String>) {
        val entry = zip.getEntry(ncxPath) ?: return
        val ncxDir = ncxPath.substringBeforeLast('/', "")
        runCatching {
            val xml = sanitizeXml(readXmlText(zip, entry))
            val doc = Jsoup.parse(xml, "", Parser.xmlParser())
            for (np in doc.select("navPoint")) {
                val label = np.selectFirst("navLabel > text")?.text()?.trim().orEmpty()
                val src = np.selectFirst("content")?.attr("src")?.trim().orEmpty()
                if (label.isNotEmpty() && src.isNotEmpty()) {
                    val resolved = resolveChapterEntryPath(zip, ncxDir, src)
                    if (resolved != null && !outTitles.containsKey(resolved)) {
                        outTitles[resolved] = label
                    }
                }
            }
        }
    }

    private fun parseOpfWithPullParser(
        opfXml: String,
        manifestHrefs: MutableMap<String, String>,
        spineIds: MutableList<String>
    ): OpfInfo {
        var bookTitle = ""
        var navHref: String? = null
        var ncxHref: String? = null
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        parser.setInput(StringReader(opfXml))
        var event = parser.eventType
        var inTitle = false
        while (event != XmlPullParser.END_DOCUMENT) {
            val name = parser.name?.substringAfter(':')
            when (event) {
                XmlPullParser.START_TAG -> when (name) {
                    "title" -> inTitle = true
                    "item" -> {
                        val id = parser.getAttributeValue(null, "id")
                        val href = parser.getAttributeValue(null, "href")
                        val mediaType = parser.getAttributeValue(null, "media-type").orEmpty()
                        val props = parser.getAttributeValue(null, "properties").orEmpty()
                        if (id != null && href != null) {
                            manifestHrefs[id] = href
                            if (props.split(' ').any { it.equals("nav", ignoreCase = true) }) {
                                navHref = href
                            }
                            if (mediaType.equals("application/x-dtbncx+xml", ignoreCase = true) ||
                                href.endsWith(".ncx", ignoreCase = true)
                            ) {
                                ncxHref = href
                            }
                        }
                    }
                    "itemref" -> {
                        parser.getAttributeValue(null, "idref")?.let { spineIds += it }
                    }
                }
                XmlPullParser.TEXT -> if (inTitle && bookTitle.isBlank()) {
                    bookTitle = parser.text.trim()
                }
                XmlPullParser.END_TAG -> if (name == "title") inTitle = false
            }
            event = parser.next()
        }
        return OpfInfo(bookTitle, navHref, ncxHref)
    }

    private fun parseOpfWithRegex(
        opfXml: String,
        manifestHrefs: MutableMap<String, String>,
        spineIds: MutableList<String>
    ): OpfInfo {
        val title = TITLE_TAG_REGEX.find(opfXml)?.groupValues?.getOrNull(1)
            ?.replace(Regex("<[^>]+>"), "")
            ?.trim()
            .orEmpty()
        var navHref: String? = null
        var ncxHref: String? = null
        for (match in ITEM_TAG_REGEX.findAll(opfXml)) {
            val attrs = parseAttributes(match.groupValues[1])
            val id = attrs["id"]
            val href = attrs["href"]
            val mediaType = attrs["media-type"].orEmpty()
            val props = attrs["properties"].orEmpty()
            if (!id.isNullOrEmpty() && !href.isNullOrEmpty()) {
                if (!manifestHrefs.containsKey(id)) manifestHrefs[id] = href
                if (navHref == null && props.split(' ').any { it.equals("nav", ignoreCase = true) }) {
                    navHref = href
                }
                if (ncxHref == null && (mediaType.equals("application/x-dtbncx+xml", ignoreCase = true) ||
                        href.endsWith(".ncx", ignoreCase = true))
                ) {
                    ncxHref = href
                }
            }
        }
        if (spineIds.isEmpty()) {
            for (match in ITEMREF_TAG_REGEX.findAll(opfXml)) {
                val attrs = parseAttributes(match.groupValues[1])
                val idref = attrs["idref"]
                if (!idref.isNullOrEmpty()) {
                    spineIds += idref
                }
            }
        }
        return OpfInfo(title, navHref, ncxHref)
    }

    private fun findOpfPath(zip: ZipFile): String {
        zip.getEntry("META-INF/container.xml")?.let { containerEntry ->
            val containerXml = sanitizeXml(readXmlText(zip, containerEntry))
            val pullPath = runCatching {
                val parser = Xml.newPullParser()
                parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
                parser.setInput(StringReader(containerXml))
                var event = parser.eventType
                while (event != XmlPullParser.END_DOCUMENT) {
                    if (event == XmlPullParser.START_TAG && parser.name?.endsWith("rootfile") == true) {
                        val fullPath = parser.getAttributeValue(null, "full-path")
                        if (!fullPath.isNullOrBlank()) return@runCatching fullPath
                    }
                    event = parser.next()
                }
                null
            }.getOrNull()
            if (!pullPath.isNullOrBlank()) {
                return pullPath
            }
            for (match in ROOTFILE_TAG_REGEX.findAll(containerXml)) {
                val attrs = parseAttributes(match.groupValues[1])
                val fullPath = attrs["full-path"]
                if (!fullPath.isNullOrBlank()) {
                    return fullPath
                }
            }
        }
        val entries = zip.entries()
        while (entries.hasMoreElements()) {
            val name = entries.nextElement().name
            if (name.endsWith(".opf", ignoreCase = true)) {
                return name
            }
        }
        error("No OPF manifest found in EPUB")
    }

    private fun hasContentDrm(zip: ZipFile): Boolean {
        val encEntry = zip.getEntry("META-INF/encryption.xml") ?: return false
        val xml = runCatching {
            zip.getInputStream(encEntry).use { decodeXmlBytes(it.readBytes()) }
        }.getOrNull() ?: return false
        val blocks = ENCRYPTED_DATA_REGEX.findAll(xml).toList()
        if (blocks.isEmpty()) {
            return xml.contains("EncryptedData", ignoreCase = true)
        }
        for (block in blocks) {
            val body = block.groupValues[1]
            val algo = ENC_METHOD_ALGO_REGEX.find(body)?.groupValues?.getOrNull(1).orEmpty()
            val uri = CIPHER_REF_URI_REGEX.find(body)?.groupValues?.getOrNull(1).orEmpty()
            val isFontObfuscation = algo.contains("idpf.org/2008/embedding", ignoreCase = true) ||
                algo.contains("ns.adobe.com/pdf/enc#RC", ignoreCase = true)
            if (isFontObfuscation) continue
            val lowerUri = uri.lowercase()
            val isFontFile = lowerUri.endsWith(".ttf") || lowerUri.endsWith(".otf") ||
                lowerUri.endsWith(".woff") || lowerUri.endsWith(".woff2") || lowerUri.endsWith(".eot")
            val isCoreContent = lowerUri.endsWith(".opf") || lowerUri.endsWith(".xhtml") ||
                lowerUri.endsWith(".html") || lowerUri.endsWith(".htm") || lowerUri.endsWith(".ncx")
            if (isCoreContent || !isFontFile) {
                return true
            }
        }
        return false
    }

    private fun looksLikeEncryptedBinary(bytes: ByteArray): Boolean {
        if (bytes.size < 32) return false
        val sampleLen = minOf(bytes.size, 4096)
        val hasUtf16Bom = (bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) ||
            (bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte())
        val sampleText = if (hasUtf16Bom) {
            val charset = if (bytes[0] == 0xFE.toByte()) StandardCharsets.UTF_16BE else StandardCharsets.UTF_16LE
            String(bytes, 2, sampleLen - 2, charset)
        } else {
            String(bytes, 0, sampleLen, StandardCharsets.ISO_8859_1)
        }
        if (MARKUP_HINT_REGEX.containsMatchIn(sampleText)) {
            return false
        }
        var controlCount = 0
        for (i in 0 until sampleLen) {
            val b = bytes[i].toInt() and 0xFF
            val isInvalidControl = (b in 0x00..0x08) || b == 0x0B || b == 0x0C || (b in 0x0E..0x1F)
            if (isInvalidControl) {
                controlCount++
            }
        }
        return controlCount * 20 > sampleLen
    }

    fun decodeHtmlBytes(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        detectBomCharset(bytes)?.let { (charset, offset) ->
            return String(bytes, offset, bytes.size - offset, charset)
        }
        val head = String(bytes, 0, minOf(bytes.size, 1024), StandardCharsets.ISO_8859_1)
        val declaredName = XML_ENCODING_REGEX.find(head)?.groupValues?.getOrNull(1)?.trim()
            ?: HTML_META_CHARSET_REGEX.find(head)?.groupValues?.getOrNull(1)?.trim()
        declaredName?.let { name ->
            runCatching { Charset.forName(name) }.getOrNull()?.let { declared ->
                return String(bytes, declared)
            }
        }
        if (isValidUtf8(bytes)) {
            return String(bytes, StandardCharsets.UTF_8)
        }
        val gb18030 = runCatching { Charset.forName("GB18030") }.getOrNull()
        if (gb18030 != null) {
            return String(bytes, gb18030)
        }
        return String(bytes, StandardCharsets.UTF_8)
    }

    private fun detectBomCharset(bytes: ByteArray): Pair<Charset, Int>? = when {
        bytes.size >= 3 &&
            bytes[0] == 0xEF.toByte() &&
            bytes[1] == 0xBB.toByte() &&
            bytes[2] == 0xBF.toByte() -> StandardCharsets.UTF_8 to 3
        bytes.size >= 2 &&
            bytes[0] == 0xFE.toByte() &&
            bytes[1] == 0xFF.toByte() -> StandardCharsets.UTF_16BE to 2
        bytes.size >= 2 &&
            bytes[0] == 0xFF.toByte() &&
            bytes[1] == 0xFE.toByte() -> StandardCharsets.UTF_16LE to 2
        else -> null
    }

    private fun isValidUtf8(bytes: ByteArray): Boolean = try {
        StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
        true
    } catch (_: Exception) {
        false
    }

    private fun readXmlText(zip: ZipFile, entry: ZipEntry): String =
        decodeXmlBytes(zip.getInputStream(entry).use { it.readBytes() })

    private fun decodeXmlBytes(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        val (charset, offset) = detectBomCharset(bytes) ?: run {
            val head = String(bytes, 0, minOf(bytes.size, 256), StandardCharsets.ISO_8859_1)
            val enc = XML_ENCODING_REGEX.find(head)?.groupValues?.getOrNull(1)?.trim()
            val detected = enc?.let { runCatching { Charset.forName(it) }.getOrNull() }
                ?: StandardCharsets.UTF_8
            detected to 0
        }
        val decoded = String(bytes, offset, bytes.size - offset, charset)
        val filtered = StringBuilder(decoded.length)
        for (ch in decoded) {
            val code = ch.code
            val valid = code == 0x09 || code == 0x0A || code == 0x0D || code >= 0x20
            if (valid) {
                filtered.append(ch)
            }
        }
        return filtered.toString()
    }

    private fun sanitizeXml(raw: String): String =
        raw.replace("&nbsp;", "&#160;")
            .replace(BARE_AMP_REGEX, "&amp;")

    private fun parseAttributes(tagBody: String): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        for (match in ATTR_REGEX.findAll(tagBody)) {
            val key = match.groupValues[1].lowercase()
            val value = match.groupValues[2].ifEmpty { match.groupValues[3] }
            result[key] = value
        }
        return result
    }

    private fun resolveChapterEntryPath(zip: ZipFile, baseDir: String, href: String): String? {
        val cleanHref = href.substringBefore('#')
        val candidates = linkedSetOf<String>()
        candidates += resolveZipPath(baseDir, cleanHref)
        val rawJoined = if (baseDir.isEmpty()) cleanHref else "$baseDir/$cleanHref"
        candidates += rawJoined
        runCatching { URLDecoder.decode(rawJoined, "UTF-8") }.getOrNull()?.let { decoded ->
            candidates += decoded
            candidates += resolveZipPath(baseDir, URLDecoder.decode(cleanHref, "UTF-8"))
        }
        return candidates.firstOrNull { zip.getEntry(it) != null }
    }

    private fun resolveZipPath(baseDir: String, href: String): String =
        DocumentParseSupport.normalizeZipPath(baseDir, href.substringBefore('#'))
}
