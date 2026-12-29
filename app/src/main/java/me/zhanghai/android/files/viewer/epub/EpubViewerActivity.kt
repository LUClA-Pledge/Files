/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.viewer.epub

import android.net.Uri
import android.util.Xml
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
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import java8.nio.file.Path
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.zhanghai.android.files.R
import me.zhanghai.android.files.app.AppActivity
import me.zhanghai.android.files.file.MimeType
import me.zhanghai.android.files.file.guessFromPath
import me.zhanghai.android.files.theme.LocalAppColors
import me.zhanghai.android.files.ui.ActionButton
import me.zhanghai.android.files.ui.AppTopAppBar
import me.zhanghai.android.files.ui.MenuItem
import me.zhanghai.android.files.ui.OverflowMenu
import me.zhanghai.android.files.ui.queryDisplayName
import me.zhanghai.android.files.util.extraPath
import me.zhanghai.android.files.viewer.common.ReadingProgressStore
import me.zhanghai.android.files.viewer.common.ReadingSystemBarsEffect
import me.zhanghai.android.files.viewer.common.ViewerInput
import me.zhanghai.android.files.viewer.common.attachReadingWebViewInteraction
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayInputStream
import java.net.URI
import java.nio.charset.StandardCharsets
import java.util.zip.ZipFile

/**
 * Lightweight zero-dependency EPUB e-book reader supporting spine navigation, chapter picker,
 * embedded stylesheets/images streamed directly from the EPUB archive, and adjustable font size.
 */
class EpubViewerActivity : AppActivity() {
    @Composable
    override fun Content() {
        val path = intent.extraPath
        val uri = intent.data
        if (path == null && uri == null) {
            LaunchedEffect(Unit) { finish() }
            return
        }
        EpubViewerScreen(path = path, uri = uri)
    }
}

private data class EpubChapter(
    val title: String,
    val entryPath: String
)

private interface OpenedBook : AutoCloseable {
    val bookTitle: String
    val chapters: List<EpubChapter>
    fun readChapterHtml(index: Int): String
    fun interceptResource(reqUrl: Uri): WebResourceResponse?
}

private class OpenedEpub(
    override val bookTitle: String,
    override val chapters: List<EpubChapter>,
    val zip: ZipFile,
    val handle: ViewerInput.LocalFileHandle
) : OpenedBook {
    override fun readChapterHtml(index: Int): String {
        val entryPath = chapters[index].entryPath
        return zip.getEntry(entryPath)?.let { entry ->
            zip.getInputStream(entry).use { String(it.readBytes(), StandardCharsets.UTF_8) }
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

@Composable
private fun EpubViewerScreen(path: Path?, uri: Uri?) {
    val context = LocalContext.current
    val isDark = LocalAppColors.current.isDark
    val bgHex = "#%06X".format(0xFFFFFF and MaterialTheme.colorScheme.surface.toArgb())
    val fgHex = "#%06X".format(0xFFFFFF and MaterialTheme.colorScheme.onSurface.toArgb())
    val accentHex = "#%06X".format(0xFFFFFF and MaterialTheme.colorScheme.primary.toArgb())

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
    var textZoomPercent by rememberSaveable(path, uri) {
        mutableIntStateOf(initialProgress?.textZoomPercent ?: 105)
    }
    var scrollFraction by rememberSaveable(path, uri) {
        mutableFloatStateOf(initialProgress?.scrollFraction ?: 0f)
    }
    var pendingRestoreChapter by rememberSaveable(path, uri) {
        mutableIntStateOf(if (initialProgress != null) initialProgress.chapterIndex else -1)
    }
    var pendingRestoreScroll by rememberSaveable(path, uri) {
        mutableFloatStateOf(initialProgress?.scrollFraction ?: 0f)
    }
    var isTocShown by remember { mutableStateOf(false) }
    var isBarsVisible by rememberSaveable { mutableStateOf(true) }
    var isImmersive by rememberSaveable { mutableStateOf(false) }

    val hideSystemBars = isImmersive && !isBarsVisible
    ReadingSystemBarsEffect(hideSystemBars = hideSystemBars)

    BackHandler(enabled = hideSystemBars) {
        isBarsVisible = true
    }

    LaunchedEffect(chapterIndex) {
        isBarsVisible = true
        if (chapterIndex != pendingRestoreChapter) {
            scrollFraction = 0f
        }
    }

    val latestChapter by rememberUpdatedState(chapterIndex)
    val latestScrollFraction by rememberUpdatedState(scrollFraction)
    val latestTextZoom by rememberUpdatedState(textZoomPercent)
    LaunchedEffect(loadState, chapterIndex, textZoomPercent) {
        if (loadState is EpubLoadState.Ready) {
            ReadingProgressStore.saveEpubProgress(
                context, path, uri, chapterIndex, scrollFraction, textZoomPercent
            )
        }
    }
    DisposableEffect(path, uri) {
        onDispose {
            ReadingProgressStore.saveEpubProgress(
                context, path, uri, latestChapter, latestScrollFraction, latestTextZoom
            )
        }
    }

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
            EpubLoadState.Error(t.message ?: t.toString())
        }
    }

    DisposableEffect(loadState) {
        val ready = loadState as? EpubLoadState.Ready
        onDispose { ready?.epub?.close() }
    }

    val ready = loadState as? EpubLoadState.Ready
    val epub = ready?.epub
    val safeIndex = if (epub != null && epub.chapters.isNotEmpty()) {
        chapterIndex.coerceIn(epub.chapters.indices)
    } else {
        0
    }
    val currentChapter = epub?.chapters?.getOrNull(safeIndex)
    val subtitle = if (epub != null && epub.chapters.isNotEmpty()) {
        "${safeIndex + 1} / ${epub.chapters.size} · ${currentChapter?.title.orEmpty()}"
    } else {
        null
    }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            Box(
                modifier = Modifier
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
                                modifier = Modifier.align(Alignment.Center)
                            )
                        } else {
                            val chapter = book.chapters[safeIndex]
                            var chapterHtml by remember(chapter.entryPath, isDark) {
                                mutableStateOf<String?>(null)
                            }
                            LaunchedEffect(chapter.entryPath, isDark) {
                                chapterHtml = withContext(Dispatchers.IO) {
                                    val raw = book.readChapterHtml(safeIndex)
                                    injectThemeStyle(raw, bgHex, fgHex, accentHex)
                                }
                            }

                            val htmlToLoad = chapterHtml
                            if (htmlToLoad == null) {
                                CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
                            } else {
                                val baseUrl = "https://epub.vfiles/${chapter.entryPath}"
                                AndroidView(
                                    factory = { ctx ->
                                        WebView(ctx).apply {
                                            settings.apply {
                                                allowFileAccess = false
                                                allowContentAccess = false
                                                blockNetworkLoads = true
                                                javaScriptEnabled = false
                                                builtInZoomControls = false
                                                setSupportZoom(false)
                                                displayZoomControls = false
                                                textZoom = textZoomPercent
                                            }
                                            attachReadingWebViewInteraction(
                                                webView = this,
                                                onScrollFractionChange = { fraction ->
                                                    scrollFraction = fraction
                                                },
                                                onBarsVisibilityChange = { visible ->
                                                    isBarsVisible = visible
                                                },
                                                onToggleBars = {
                                                    isBarsVisible = !isBarsVisible
                                                },
                                                onTextZoomChange = { newZoom ->
                                                    textZoomPercent = newZoom
                                                }
                                            )
                                            webViewClient = object : WebViewClient() {
                                                override fun onPageFinished(
                                                    view: WebView?,
                                                    url: String?
                                                ) {
                                                    super.onPageFinished(view, url)
                                                    val targetView = view ?: return
                                                    if (pendingRestoreChapter == safeIndex &&
                                                        pendingRestoreScroll > 0f
                                                    ) {
                                                        val targetFraction = pendingRestoreScroll
                                                        pendingRestoreChapter = -1
                                                        targetView.postDelayed({
                                                            val contentHeightPx = (
                                                                targetView.contentHeight *
                                                                    targetView.resources.displayMetrics.density
                                                                ).toInt()
                                                            val maxScroll =
                                                                (contentHeightPx - targetView.height)
                                                                    .coerceAtLeast(0)
                                                            if (maxScroll > 0) {
                                                                targetView.scrollTo(
                                                                    0,
                                                                    (maxScroll * targetFraction).toInt()
                                                                )
                                                            }
                                                        }, 120L)
                                                    }
                                                }

                                                override fun shouldInterceptRequest(
                                                    view: WebView?,
                                                    request: WebResourceRequest?
                                                ): WebResourceResponse? {
                                                    val reqUrl = request?.url ?: return null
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
                                                        val idx = book.chapters.indexOfFirst {
                                                            it.entryPath == targetPath
                                                        }
                                                        if (idx >= 0) {
                                                            chapterIndex = idx
                                                        }
                                                    }
                                                    return true
                                                }
                                            }
                                        }
                                    },
                                    update = { webView ->
                                        webView.settings.textZoom = textZoomPercent
                                        val tagKey = "$baseUrl|$isDark"
                                        if (webView.tag != tagKey) {
                                            webView.tag = tagKey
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

            AnimatedVisibility(
                visible = isBarsVisible,
                modifier = Modifier.align(Alignment.TopCenter),
                enter = fadeIn() + slideInVertically { -it },
                exit = fadeOut() + slideOutVertically { -it }
            ) {
                Surface(
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.96f),
                    shadowElevation = 2.dp
                ) {
                    AppTopAppBar(
                        title = epub?.bookTitle?.ifBlank { fileName } ?: fileName.ifEmpty {
                            stringResource(R.string.epub_viewer_title)
                        },
                        subtitle = subtitle,
                        actions = {
                            if (epub != null && epub.chapters.isNotEmpty()) {
                                ActionButton(
                                    R.drawable.menu_icon_control_normal_24dp,
                                    stringResource(R.string.epub_viewer_chapters)
                                ) { isTocShown = true }
                                OverflowMenu { dismiss ->
                                    MenuItem(null, stringResource(R.string.viewer_font_larger)) {
                                        dismiss()
                                        textZoomPercent = (textZoomPercent + 15).coerceAtMost(200)
                                    }
                                    MenuItem(null, stringResource(R.string.viewer_font_smaller)) {
                                        dismiss()
                                        textZoomPercent = (textZoomPercent - 15).coerceAtLeast(70)
                                    }
                                    MenuItem(
                                        null,
                                        stringResource(
                                            if (isImmersive) {
                                                R.string.text_reader_exit_immersive
                                            } else {
                                                R.string.text_reader_enter_immersive
                                            }
                                        )
                                    ) {
                                        dismiss()
                                        if (!isImmersive) {
                                            isImmersive = true
                                            isBarsVisible = false
                                        } else {
                                            isImmersive = false
                                            isBarsVisible = true
                                        }
                                    }
                                }
                            }
                        }
                    )
                }
            }

            if (epub != null && epub.chapters.isNotEmpty()) {
                AnimatedVisibility(
                    visible = isBarsVisible,
                    modifier = Modifier.align(Alignment.BottomCenter),
                    enter = fadeIn() + slideInVertically { it },
                    exit = fadeOut() + slideOutVertically { it }
                ) {
                    Surface(
                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.96f),
                        shadowElevation = 3.dp
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .windowInsetsPadding(WindowInsets.navigationBars)
                        ) {
                            HorizontalDivider()
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 4.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                TextButton(
                                    onClick = { chapterIndex = (safeIndex - 1).coerceAtLeast(0) },
                                    enabled = safeIndex > 0
                                ) { Text(stringResource(R.string.viewer_previous_chapter)) }
                                Text(
                                    text = "${safeIndex + 1} / ${epub.chapters.size}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                TextButton(
                                    onClick = {
                                        chapterIndex = (safeIndex + 1).coerceAtMost(epub.chapters.lastIndex)
                                    },
                                    enabled = safeIndex < epub.chapters.lastIndex
                                ) { Text(stringResource(R.string.viewer_next_chapter)) }
                            }
                        }
                    }
                }
            }
        }
    }

    if (isTocShown && epub != null) {
        AlertDialog(
            onDismissRequest = { isTocShown = false },
            title = { Text(stringResource(R.string.epub_viewer_chapters)) },
            text = {
                LazyColumn {
                    itemsIndexed(epub.chapters) { index, ch ->
                        val selected = index == safeIndex
                        Text(
                            text = ch.title,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (selected) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    chapterIndex = index
                                    isTocShown = false
                                }
                                .padding(vertical = 10.dp, horizontal = 4.dp)
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { isTocShown = false }) {
                    Text(stringResource(android.R.string.cancel))
                }
            }
        )
    }
}

private fun injectThemeStyle(rawHtml: String, bgHex: String, fgHex: String, accentHex: String): String {
    val css = """
        <style>
        html, body { background: $bgHex !important; color: $fgHex !important;
                     line-height: 1.7; padding: 76px 16px 76px 16px; margin: 0; word-wrap: break-word; }
        a { color: $accentHex !important; }
        img, svg { max-width: 100% !important; height: auto !important; }
        </style>
    """.trimIndent()
    val headEnd = rawHtml.indexOf("</head>", ignoreCase = true)
    return if (headEnd >= 0) {
        rawHtml.substring(0, headEnd) + css + rawHtml.substring(headEnd)
    } else {
        "<!DOCTYPE html><html><head><meta charset=\"utf-8\"/>$css</head><body>$rawHtml</body></html>"
    }
}

private object EpubParser {
    fun open(handle: ViewerInput.LocalFileHandle): OpenedEpub {
        val zip = ZipFile(handle.file)
        try {
            val opfPath = findOpfPath(zip)
            val opfDir = opfPath.substringBeforeLast('/', "")
            val manifest = LinkedHashMap<String, String>()
            val spineIds = ArrayList<String>()
            var bookTitle = ""

            zip.getEntry(opfPath)?.let { opfEntry ->
                zip.getInputStream(opfEntry).use { stream ->
                    val parser = Xml.newPullParser()
                    parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
                    parser.setInput(stream, "UTF-8")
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
                                    if (id != null && href != null) {
                                        manifest[id] = resolveZipPath(opfDir, href)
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
                }
            }

            val chapters = spineIds.mapIndexedNotNull { index, idref ->
                val entryPath = manifest[idref] ?: return@mapIndexedNotNull null
                if (zip.getEntry(entryPath) == null) return@mapIndexedNotNull null
                val fallbackName = entryPath.substringAfterLast('/').substringBeforeLast('.')
                    .ifBlank { "Chapter ${index + 1}" }
                EpubChapter(title = fallbackName, entryPath = entryPath)
            }
            return OpenedEpub(bookTitle = bookTitle, chapters = chapters, zip = zip, handle = handle)
        } catch (t: Throwable) {
            runCatching { zip.close() }
            handle.close()
            throw t
        }
    }

    private fun findOpfPath(zip: ZipFile): String {
        zip.getEntry("META-INF/container.xml")?.let { containerEntry ->
            zip.getInputStream(containerEntry).use { stream ->
                val parser = Xml.newPullParser()
                parser.setInput(stream, "UTF-8")
                var event = parser.eventType
                while (event != XmlPullParser.END_DOCUMENT) {
                    if (event == XmlPullParser.START_TAG && parser.name.endsWith("rootfile")) {
                        parser.getAttributeValue(null, "full-path")?.let { return it }
                    }
                    event = parser.next()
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

    private fun resolveZipPath(baseDir: String, href: String): String {
        val cleanHref = href.substringBefore('#')
        val joined = if (baseDir.isEmpty()) cleanHref else "$baseDir/$cleanHref"
        return runCatching {
            URI.create("https://epub.vfiles/$joined").normalize().path.removePrefix("/")
        }.getOrDefault(joined)
    }
}
