package me.zhanghai.android.files.viewer.epub

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Typeface
import android.net.Uri
import android.util.LruCache
import android.util.Xml
import android.view.KeyEvent
import android.view.WindowManager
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
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.runtime.mutableStateMapOf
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java8.nio.file.Path
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.zhanghai.android.files.R
import me.zhanghai.android.files.app.AppActivity
import me.zhanghai.android.files.ui.AppTopAppBar
import me.zhanghai.android.files.ui.queryDisplayName
import me.zhanghai.android.files.util.extraPath
import me.zhanghai.android.files.util.showToast
import me.zhanghai.android.files.viewer.common.DocumentParseSupport
import me.zhanghai.android.files.viewer.common.ReadingProgressStore
import me.zhanghai.android.files.viewer.common.ReadingSystemBarsEffect
import me.zhanghai.android.files.viewer.common.ViewerInput
import org.jsoup.Jsoup
import org.jsoup.parser.Parser
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.io.StringReader
import java.net.URLDecoder
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import kotlin.math.roundToInt

/**
 * Native Compose Canvas e-book reader modeled after legado-with-MD3's reader architecture:
 * StaticLayout pagination + 3-page sliding window + SLIDE / COVER / seamless SCROLL modes +
 * real EPUB NCX/NAV TOC + MD3 controls, bookmarks, full-book search, brightness & custom fonts.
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

internal data class EpubChapter(
    val title: String,
    val entryPath: String
)

internal interface OpenedBook : AutoCloseable {
    val bookTitle: String
    val chapters: List<EpubChapter>
    fun readChapterHtml(index: Int): String
    fun resolveImagePath(chapterIndex: Int, rawSrc: String): String?
    fun readImageBytes(resolvedPath: String): ByteArray?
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

    override fun resolveImagePath(chapterIndex: Int, rawSrc: String): String? {
        val chapterPath = chapters.getOrNull(chapterIndex)?.entryPath ?: return null
        val baseDir = chapterPath.substringBeforeLast('/', "")
        return EpubParser.resolveChapterEntryPath(zip, baseDir, rawSrc)
    }

    override fun readImageBytes(resolvedPath: String): ByteArray? = runCatching {
        synchronized(zip) {
            val entry = zip.getEntry(resolvedPath) ?: return@runCatching null
            zip.getInputStream(entry).use { it.readBytes() }
        }
    }.getOrNull()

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

    override fun resolveImagePath(chapterIndex: Int, rawSrc: String): String? {
        val idx = when {
            rawSrc.startsWith("https://ebook.local/img/") ->
                rawSrc.removePrefix("https://ebook.local/img/").toIntOrNull()
            else -> rawSrc.toIntOrNull()
        } ?: return null
        return if (mobi.images.containsKey(idx)) "mobi_img_$idx" else null
    }

    override fun readImageBytes(resolvedPath: String): ByteArray? {
        val idx = resolvedPath.removePrefix("mobi_img_").toIntOrNull() ?: return null
        return mobi.images[idx]?.second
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

@Composable
private fun EpubViewerScreen(
    path: Path?,
    uri: Uri?,
    registerVolumeHandler: (((Int) -> Boolean)?) -> Unit
) {
    val context = LocalContext.current
    val activity = LocalActivity.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()

    val systemBgColor = MaterialTheme.colorScheme.surface
    val systemFgColor = MaterialTheme.colorScheme.onSurface

    var config by remember { mutableStateOf(EpubReaderPrefs.load(context)) }
    val updateConfig: (EpubReaderConfig) -> Unit = { updated ->
        config = updated
        EpubReaderPrefs.save(context, updated)
    }

    val readerBgColor = remember(config.themePreset, systemBgColor) {
        config.themePreset.bgHex?.let { Color(android.graphics.Color.parseColor(it)) } ?: systemBgColor
    }
    val readerFgColor = remember(config.themePreset, systemFgColor) {
        config.themePreset.fgHex?.let { Color(android.graphics.Color.parseColor(it)) } ?: systemFgColor
    }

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
    var pageIndex by rememberSaveable(path, uri) { mutableIntStateOf(0) }
    var chapterFraction by rememberSaveable(path, uri) {
        mutableFloatStateOf(initialProgress?.scrollFraction ?: 0f)
    }
    var pendingRestoreFraction by remember { mutableStateOf<Float?>(initialProgress?.scrollFraction) }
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

    val externalTurns = remember { MutableSharedFlow<ReaderTurnDirection>(extraBufferCapacity = 4) }

    val customFontFile = remember(context) { File(context.cacheDir, CUSTOM_FONT_FILE_NAME) }
    val customTypeface = remember(config.customFontName) {
        if (config.customFontName != null && customFontFile.exists()) {
            runCatching { Typeface.createFromFile(customFontFile) }.getOrNull()
        } else {
            null
        }
    }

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

    val latestVolumeEnabled by rememberUpdatedState(
        config.volumeKeyPaging && !isTocShown && !isBookmarksShown && !isSearchShown
    )
    DisposableEffect(Unit) {
        registerVolumeHandler { delta ->
            if (!latestVolumeEnabled) return@registerVolumeHandler false
            val dir = if (delta > 0) ReaderTurnDirection.NEXT else ReaderTurnDirection.PREVIOUS
            externalTurns.tryEmit(dir)
            true
        }
        onDispose { registerVolumeHandler(null) }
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

    val epub = (loadState as? EpubLoadState.Ready)?.epub
    val safeChapterIndex = if (epub != null && epub.chapters.isNotEmpty()) {
        chapterIndex.coerceIn(epub.chapters.indices)
    } else {
        0
    }
    val currentChapter = epub?.chapters?.getOrNull(safeChapterIndex)

    // Persist reading progress ONLY when book actually loaded with valid chapters.
    val isBookReady = epub != null && epub.chapters.isNotEmpty()
    val latestIsReady by rememberUpdatedState(isBookReady)
    val latestChapter by rememberUpdatedState(safeChapterIndex)
    val latestFraction by rememberUpdatedState(chapterFraction)
    val latestFontSp by rememberUpdatedState(config.fontSizeSp)
    LaunchedEffect(isBookReady, safeChapterIndex, pageIndex, config.fontSizeSp) {
        if (isBookReady) {
            ReadingProgressStore.saveEpubProgress(
                context, path, uri, safeChapterIndex, chapterFraction, config.fontSizeSp
            )
        }
    }
    DisposableEffect(path, uri) {
        onDispose {
            if (latestIsReady) {
                ReadingProgressStore.saveEpubProgress(
                    context, path, uri, latestChapter, latestFraction, latestFontSp
                )
            }
        }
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

    // Bitmap LRU cache for embedded illustrations
    val bitmapCache = remember(epub) {
        object : LruCache<String, Bitmap>(16 * 1024) {
            override fun sizeOf(key: String, value: Bitmap): Int = (value.byteCount / 1024).coerceAtLeast(1)
        }
    }
    val loadBitmap: (String) -> Bitmap? = remember(epub, bitmapCache) {
        { resolvedPath ->
            bitmapCache.get(resolvedPath) ?: epub?.readImageBytes(resolvedPath)?.let { bytes ->
                runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size) }.getOrNull()
                    ?.also { bitmapCache.put(resolvedPath, it) }
            }
        }
    }

    // Paints matched between StaticLayout pagination and Canvas drawing
    val textSizePx = with(density) { config.fontSizeSp.sp.toPx() }
    val fgArgb = readerFgColor.toArgb()
    val bodyPaint = remember(textSizePx, fgArgb, config.fontWeight, customTypeface) {
        EpubNativePaginator.buildTextPaint(textSizePx, fgArgb, config.fontWeight, customTypeface, isTitle = false)
    }
    val titlePaint = remember(textSizePx, fgArgb, config.fontWeight, customTypeface) {
        EpubNativePaginator.buildTextPaint(textSizePx, fgArgb, config.fontWeight, customTypeface, isTitle = true)
    }

    val horizontalMarginPx = with(density) { config.horizontalMarginDp.dp.toPx() }
    val paragraphSpacingPx = with(density) { config.paragraphSpacingDp.dp.toPx() }
    val verticalPaddingPx = with(density) { 12.dp.toPx() }
    val chapterEndPaddingPx = with(density) { 28.dp.toPx() }

    val layoutKey = remember(
        epub,
        config.fontSizeSp,
        config.lineHeight,
        config.paragraphSpacingDp,
        config.horizontalMarginDp,
        config.fontWeight,
        config.customFontName
    ) {
        "${epub.hashCode()}|${config.fontSizeSp}|${config.lineHeight}|${config.paragraphSpacingDp}|" +
            "${config.horizontalMarginDp}|${config.fontWeight}|${config.customFontName}"
    }

    // Cache of paginated chapters for the current viewport & typography key.
    val paginatedChapters = remember(layoutKey) { mutableStateMapOf<Int, List<ReaderPage>>() }
    var lastViewportSize by remember { mutableStateOf(0 to 0) }

    val jumpToChapter: (Int, Float?, Boolean) -> Unit = { targetIdx, targetFrac, startAtLast ->
        if (epub != null && epub.chapters.isNotEmpty()) {
            val clamped = targetIdx.coerceIn(epub.chapters.indices)
            val resolvedFrac = targetFrac?.coerceIn(0f, 1f) ?: if (startAtLast) 1f else 0f
            val cached = paginatedChapters[clamped]
            chapterIndex = clamped
            chapterFraction = resolvedFrac
            if (cached != null && cached.isNotEmpty()) {
                pendingRestoreFraction = null
                pendingStartAtLastPage = false
                pageIndex = if (startAtLast) {
                    cached.lastIndex
                } else {
                    ((cached.lastIndex) * resolvedFrac).roundToInt().coerceIn(0, cached.lastIndex)
                }
            } else {
                pendingRestoreFraction = targetFrac
                pendingStartAtLastPage = startAtLast
                pageIndex = 0
            }
        }
    }

    val currentPages = paginatedChapters[safeChapterIndex]
    val safePageIndex = if (currentPages != null && currentPages.isNotEmpty()) {
        pageIndex.coerceIn(currentPages.indices)
    } else {
        0
    }
    val totalPagesInChapter = currentPages?.size ?: 1
    val overallPercent = if (epub != null && epub.chapters.isNotEmpty()) {
        (((safeChapterIndex + chapterFraction.coerceIn(0f, 1f)) / epub.chapters.size.toFloat()) * 100f)
            .roundToInt()
            .coerceIn(0, 100)
    } else {
        0
    }
    val pageLabel = "${safePageIndex + 1} / $totalPagesInChapter"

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

                BoxWithConstraints(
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
                    val vpW = constraints.maxWidth
                    val vpH = constraints.maxHeight

                    // Invalidate cached pages if viewport dimensions changed (e.g. rotation / header toggle).
                    if (vpW > 0 && vpH > 0 && (vpW to vpH) != lastViewportSize) {
                        lastViewportSize = vpW to vpH
                        paginatedChapters.clear()
                        pendingRestoreFraction = chapterFraction
                    }

                    // Background pagination for current chapter + neighbors (prev, next) for zero-lag turns.
                    LaunchedEffect(epub, safeChapterIndex, layoutKey, vpW, vpH) {
                        if (epub == null || epub.chapters.isEmpty() || vpW <= 0 || vpH <= 0) return@LaunchedEffect
                        val targets = listOf(safeChapterIndex, safeChapterIndex + 1, safeChapterIndex - 1)
                            .filter { it in epub.chapters.indices && !paginatedChapters.containsKey(it) }
                        for (idx in targets) {
                            val pages = withContext(Dispatchers.Default) {
                                val html = epub.readChapterHtml(idx)
                                val title = epub.chapters[idx].title
                                val blocks = EpubNativePaginator.extractBlocks(
                                    rawHtml = html,
                                    chapterTitle = title,
                                    resolveImagePath = { raw -> epub.resolveImagePath(idx, raw) },
                                    measureImageSize = { resolved ->
                                        epub.readImageBytes(resolved)?.let { bytes ->
                                            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                                            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                                            if (opts.outWidth > 0 && opts.outHeight > 0) {
                                                opts.outWidth to opts.outHeight
                                            } else null
                                        }
                                    }
                                )
                                EpubNativePaginator.paginateChapter(
                                    chapterIndex = idx,
                                    chapterTitle = title,
                                    blocks = blocks,
                                    viewportWidthPx = vpW,
                                    viewportHeightPx = vpH,
                                    paddingHorizontalPx = horizontalMarginPx,
                                    paddingTopPx = verticalPaddingPx,
                                    paddingBottomPx = verticalPaddingPx,
                                    bodyPaint = bodyPaint,
                                    titlePaint = titlePaint,
                                    lineHeightMultiplier = config.lineHeight,
                                    paragraphSpacingPx = paragraphSpacingPx,
                                    chapterEndPaddingPx = chapterEndPaddingPx
                                )
                            }
                            paginatedChapters[idx] = pages
                            // Keep cache bounded to nearby chapters.
                            if (paginatedChapters.size > 8) {
                                val farthest = paginatedChapters.keys.maxByOrNull { kotlin.math.abs(it - safeChapterIndex) }
                                if (farthest != null && farthest != safeChapterIndex) {
                                    paginatedChapters.remove(farthest)
                                }
                            }
                            if (idx == safeChapterIndex && pages.isNotEmpty()) {
                                when {
                                    pendingStartAtLastPage -> {
                                        pendingStartAtLastPage = false
                                        pendingRestoreFraction = null
                                        pageIndex = pages.lastIndex
                                        chapterFraction = 1f
                                    }
                                    pendingRestoreFraction != null -> {
                                        val f = pendingRestoreFraction!!.coerceIn(0f, 1f)
                                        pendingRestoreFraction = null
                                        val targetP = ((pages.lastIndex) * f).roundToInt().coerceIn(0, pages.lastIndex)
                                        pageIndex = targetP
                                        chapterFraction = if (pages.size <= 1) 0f else targetP.toFloat() / pages.lastIndex.toFloat()
                                    }
                                }
                            }
                        }
                    }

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
                            val curList = paginatedChapters[safeChapterIndex]
                            if (book.chapters.isEmpty()) {
                                Text(
                                    text = stringResource(R.string.empty),
                                    modifier = Modifier.align(Alignment.Center),
                                    color = readerFgColor
                                )
                            } else if (curList.isNullOrEmpty()) {
                                CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
                            } else {
                                fun buildWindow(chIdx: Int, pIdx: Int): ReaderPageWindow? {
                                    val list = paginatedChapters[chIdx] ?: return null
                                    if (list.isEmpty()) return null
                                    val sp = pIdx.coerceIn(list.indices)
                                    val cur = list[sp]
                                    val prev = if (sp > 0) {
                                        list[sp - 1]
                                    } else {
                                        paginatedChapters[chIdx - 1]?.lastOrNull()
                                    }
                                    val next = if (sp + 1 < list.size) {
                                        list[sp + 1]
                                    } else {
                                        paginatedChapters[chIdx + 1]?.firstOrNull()
                                    }
                                    val nextPlus = when {
                                        sp + 2 < list.size -> list[sp + 2]
                                        sp + 1 < list.size -> paginatedChapters[chIdx + 1]?.firstOrNull()
                                        else -> paginatedChapters[chIdx + 1]?.getOrNull(1)
                                    }
                                    return ReaderPageWindow(previous = prev, current = cur, next = next, nextPlus = nextPlus)
                                }

                                val window = buildWindow(safeChapterIndex, safePageIndex)
                                if (window != null) {
                                    EpubReaderCanvasSurface(
                                        window = window,
                                        pageMode = config.pageMode,
                                        backgroundColor = readerBgColor,
                                        bodyPaint = bodyPaint,
                                        titlePaint = titlePaint,
                                        loadBitmap = loadBitmap,
                                        onStepPrevious = {
                                            val prevPage = window.previous
                                            if (prevPage != null) {
                                                chapterIndex = prevPage.id.chapterIndex
                                                pageIndex = prevPage.id.pageIndex
                                                chapterFraction = if (prevPage.totalPagesInChapter <= 1) 0f else {
                                                    prevPage.id.pageIndex.toFloat() / (prevPage.totalPagesInChapter - 1).toFloat()
                                                }
                                                buildWindow(prevPage.id.chapterIndex, prevPage.id.pageIndex)
                                            } else if (safeChapterIndex > 0) {
                                                jumpToChapter(safeChapterIndex - 1, null, true)
                                                null
                                            } else null
                                        },
                                        onStepNext = {
                                            val nextPage = window.next
                                            if (nextPage != null) {
                                                chapterIndex = nextPage.id.chapterIndex
                                                pageIndex = nextPage.id.pageIndex
                                                chapterFraction = if (nextPage.totalPagesInChapter <= 1) 0f else {
                                                    nextPage.id.pageIndex.toFloat() / (nextPage.totalPagesInChapter - 1).toFloat()
                                                }
                                                buildWindow(nextPage.id.chapterIndex, nextPage.id.pageIndex)
                                            } else if (safeChapterIndex < book.chapters.lastIndex) {
                                                jumpToChapter(safeChapterIndex + 1, 0f, false)
                                                null
                                            } else null
                                        },
                                        onToggleMenu = {
                                            if (activePanel != EpubBottomPanel.NONE) {
                                                activePanel = EpubBottomPanel.NONE
                                            } else {
                                                isBarsVisible = !isBarsVisible
                                            }
                                        },
                                        externalTurns = externalTurns,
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
                        chapterIndex = safeChapterIndex,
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
            currentIndex = safeChapterIndex,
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
                    chapterIndex = safeChapterIndex,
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

    internal fun resolveChapterEntryPath(zip: ZipFile, baseDir: String, href: String): String? {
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
