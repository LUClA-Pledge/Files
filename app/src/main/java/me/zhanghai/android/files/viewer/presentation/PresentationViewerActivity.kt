/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.viewer.presentation

import android.net.Uri
import android.util.Base64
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
import androidx.compose.foundation.layout.Box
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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import java8.nio.file.Path
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.zhanghai.android.files.R
import me.zhanghai.android.files.app.AppActivity
import me.zhanghai.android.files.file.MimeType
import me.zhanghai.android.files.file.fileProviderUri
import me.zhanghai.android.files.theme.LocalAppColors
import me.zhanghai.android.files.ui.ActionButton
import me.zhanghai.android.files.ui.AppTopAppBar
import me.zhanghai.android.files.ui.MenuItem
import me.zhanghai.android.files.ui.OverflowMenu
import me.zhanghai.android.files.ui.queryDisplayName
import me.zhanghai.android.files.util.createViewIntent
import me.zhanghai.android.files.util.extraPath
import me.zhanghai.android.files.util.startActivitySafe
import me.zhanghai.android.files.util.withChooser
import me.zhanghai.android.files.viewer.common.LegacyPptReader
import me.zhanghai.android.files.viewer.common.ReadingSystemBarsEffect
import me.zhanghai.android.files.viewer.common.ViewerInput
import me.zhanghai.android.files.viewer.common.attachReadingWebViewInteraction
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayInputStream
import java.io.File
import java.net.URI
import java.util.zip.ZipFile

/**
 * Lightweight zero-dependency presentation viewer for PowerPoint (.pptx) and OpenDocument (.odp)
 * decks, rendering slide titles, text/bullet points, tables, embedded images, and speaker notes
 * into clean themed cards with quick slide navigation and scroll-to-hide chrome.
 */
class PresentationViewerActivity : AppActivity() {
    @Composable
    override fun Content() {
        val path = intent.extraPath
        val uri = intent.data
        if (path == null && uri == null) {
            LaunchedEffect(Unit) { finish() }
            return
        }
        PresentationViewerScreen(path = path, uri = uri, mimeType = intent.type.orEmpty())
    }
}

private data class SlideSummary(
    val number: Int,
    val title: String
)

private data class RenderedDeck(
    val html: String,
    val slides: List<SlideSummary>
)

@Composable
private fun PresentationViewerScreen(path: Path?, uri: Uri?, mimeType: String) {
    val context = LocalContext.current
    val isDark = LocalAppColors.current.isDark
    val bgHex = "#%06X".format(0xFFFFFF and MaterialTheme.colorScheme.background.toArgb())
    val cardBgHex = "#%06X".format(0xFFFFFF and MaterialTheme.colorScheme.surface.toArgb())
    val fgHex = "#%06X".format(0xFFFFFF and MaterialTheme.colorScheme.onSurface.toArgb())
    val mutedHex = "#%06X".format(0xFFFFFF and MaterialTheme.colorScheme.onSurfaceVariant.toArgb())
    val accentHex = "#%06X".format(0xFFFFFF and MaterialTheme.colorScheme.primary.toArgb())
    val borderHex = if (isDark) "#3C4043" else "#DADCE0"
    val noteBgHex = if (isDark) "#2B2D30" else "#F4F5F7"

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

    val isOdp = remember(title, mimeType) {
        mimeType.contains("opendocument.presentation") || title.lowercase().endsWith(".odp")
    }
    val isPpt = remember(title, mimeType) {
        mimeType == "application/vnd.ms-powerpoint" || title.lowercase().endsWith(".ppt")
    }

    var deck by remember(path, uri, isDark) { mutableStateOf<RenderedDeck?>(null) }
    var errorMessage by remember(path, uri) { mutableStateOf<String?>(null) }
    var isTopBarVisible by rememberSaveable { mutableStateOf(true) }
    var isImmersive by rememberSaveable { mutableStateOf(false) }
    var isJumpDialogShown by remember { mutableStateOf(false) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }

    val hideSystemBars = isImmersive && !isTopBarVisible
    ReadingSystemBarsEffect(hideSystemBars = hideSystemBars)

    BackHandler(enabled = hideSystemBars) {
        isTopBarVisible = true
    }

    LaunchedEffect(path, uri, isDark, isOdp, isPpt) {
        deck = null
        errorMessage = null
        try {
            val ext = when {
                isOdp -> "odp"
                isPpt -> "ppt"
                else -> "pptx"
            }
            deck = ViewerInput.materializeToFile(context, path, uri, ext).use { handle ->
                withContext(Dispatchers.IO) {
                    val palette = SlidePalette(bgHex, cardBgHex, fgHex, mutedHex, accentHex, borderHex, noteBgHex)
                    when {
                        isOdp -> PresentationHtmlConverter.convertOdp(handle.file, palette)
                        isPpt -> PresentationHtmlConverter.convertPpt(handle.file, palette)
                        else -> PresentationHtmlConverter.convertPptx(handle.file, palette)
                    }
                }
            }
        } catch (t: Throwable) {
            t.printStackTrace()
            errorMessage = t.message ?: t.toString()
        }
    }

    val slideCount = deck?.slides?.size ?: 0
    val subtitle = if (slideCount > 0) {
        stringResource(R.string.presentation_viewer_slide_count_format, slideCount)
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
                when {
                    errorMessage != null -> Text(
                        text = errorMessage!!,
                        modifier = Modifier
                            .align(Alignment.Center)
                            .padding(24.dp),
                        color = MaterialTheme.colorScheme.error
                    )
                    deck == null -> CircularProgressIndicator(
                        modifier = Modifier.align(Alignment.Center)
                    )
                    else -> {
                        val renderedHtml = deck!!.html
                        AndroidView(
                            factory = { ctx ->
                                WebView(ctx).apply {
                                    settings.apply {
                                        builtInZoomControls = true
                                        displayZoomControls = false
                                        allowFileAccess = false
                                        allowContentAccess = false
                                        blockNetworkLoads = true
                                        javaScriptEnabled = false
                                    }
                                    attachReadingWebViewInteraction(
                                        webView = this,
                                        onBarsVisibilityChange = { visible ->
                                            isTopBarVisible = visible
                                        },
                                        onToggleBars = {
                                            isTopBarVisible = !isTopBarVisible
                                        },
                                        onTextZoomChange = null
                                    )
                                    webViewClient = object : WebViewClient() {
                                        override fun shouldInterceptRequest(
                                            view: WebView?,
                                            request: WebResourceRequest?
                                        ): WebResourceResponse? {
                                            val scheme = request?.url?.scheme?.lowercase()
                                            if (scheme == "http" || scheme == "https") {
                                                return WebResourceResponse(
                                                    "text/plain",
                                                    "UTF-8",
                                                    ByteArrayInputStream(ByteArray(0))
                                                )
                                            }
                                            return null
                                        }
                                    }
                                    webViewRef = this
                                }
                            },
                            update = { webView ->
                                webViewRef = webView
                                if (webView.tag != renderedHtml) {
                                    webView.tag = renderedHtml
                                    webView.loadDataWithBaseURL(
                                        "https://slides.vfiles/",
                                        renderedHtml,
                                        "text/html",
                                        "UTF-8",
                                        null
                                    )
                                }
                            },
                            onRelease = { webView ->
                                if (webViewRef == webView) {
                                    webViewRef = null
                                }
                                webView.stopLoading()
                                webView.loadUrl("about:blank")
                                webView.destroy()
                            },
                            modifier = Modifier.fillMaxSize()
                        )
                    }
                }
            }

            AnimatedVisibility(
                visible = isTopBarVisible,
                modifier = Modifier.align(Alignment.TopCenter),
                enter = fadeIn() + slideInVertically { -it },
                exit = fadeOut() + slideOutVertically { -it }
            ) {
                Surface(
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.96f),
                    shadowElevation = 2.dp
                ) {
                    AppTopAppBar(
                        title = title.ifEmpty { stringResource(R.string.presentation_viewer_title) },
                        subtitle = subtitle,
                        actions = {
                            if (slideCount > 1) {
                                ActionButton(
                                    R.drawable.menu_icon_control_normal_24dp,
                                    stringResource(R.string.presentation_viewer_slides)
                                ) { isJumpDialogShown = true }
                            }
                            val openUri = path?.fileProviderUri ?: uri
                            if (openUri != null) {
                                ActionButton(
                                    R.drawable.open_with_icon_control_normal_24dp,
                                    stringResource(R.string.file_item_action_open_with)
                                ) {
                                    val openMime = if (isOdp) {
                                        MimeType("application/vnd.oasis.opendocument.presentation")
                                    } else {
                                        MimeType("application/vnd.openxmlformats-officedocument.presentationml.presentation")
                                    }
                                    context.startActivitySafe(openUri.createViewIntent(openMime).withChooser())
                                }
                            }
                            OverflowMenu { dismiss ->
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
                                        isTopBarVisible = false
                                    } else {
                                        isImmersive = false
                                        isTopBarVisible = true
                                    }
                                }
                            }
                        }
                    )
                }
            }
        }
    }

    val currentDeck = deck
    if (isJumpDialogShown && currentDeck != null) {
        AlertDialog(
            onDismissRequest = { isJumpDialogShown = false },
            title = { Text(stringResource(R.string.presentation_viewer_slides)) },
            text = {
                LazyColumn {
                    itemsIndexed(currentDeck.slides) { _, slide ->
                        Text(
                            text = "${slide.number}. ${slide.title}",
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    isJumpDialogShown = false
                                    webViewRef?.loadUrl("https://slides.vfiles/#slide-${slide.number}")
                                }
                                .padding(vertical = 10.dp, horizontal = 4.dp)
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { isJumpDialogShown = false }) {
                    Text(stringResource(android.R.string.cancel))
                }
            }
        )
    }
}

private data class SlidePalette(
    val bgHex: String,
    val cardBgHex: String,
    val fgHex: String,
    val mutedHex: String,
    val accentHex: String,
    val borderHex: String,
    val noteBgHex: String
)

private object PresentationHtmlConverter {
    private const val MAX_INLINE_IMAGE_BYTES = 2 * 1024 * 1024
    private const val MAX_SLIDES = 250

    fun convertPpt(file: File, palette: SlidePalette): RenderedDeck {
        val rawSlides = LegacyPptReader.extractSlides(file).take(MAX_SLIDES)
        val slides = ArrayList<SlideSummary>(rawSlides.size)
        val body = StringBuilder()
        for (slide in rawSlides) {
            slides += SlideSummary(slide.number, slide.title)
            val slideHtml = StringBuilder()
            slideHtml.append("<h2>").append(escapeHtml(slide.title)).append("</h2>")
            for (p in slide.paragraphs) {
                slideHtml.append("<p>").append(escapeHtml(p)).append("</p>")
            }
            appendSlideCard(body, slide.number, slideHtml.toString(), "")
        }
        return RenderedDeck(wrapDocument(body.toString(), palette), slides)
    }

    fun convertPptx(file: File, palette: SlidePalette): RenderedDeck {
        ZipFile(file).use { zip ->
            val slidePaths = resolvePptxSlidePaths(zip).take(MAX_SLIDES)
            val slides = ArrayList<SlideSummary>()
            val body = StringBuilder()

            slidePaths.forEachIndexed { idx, slidePath ->
                val slideNo = idx + 1
                val relsPath = slidePath.substringBeforeLast('/', "ppt/slides") +
                    "/_rels/" + slidePath.substringAfterLast('/') + ".rels"
                val rels = readRelationships(zip, relsPath, slidePath.substringBeforeLast('/', "ppt/slides"))
                val parsed = parsePptxSlide(zip, slidePath, rels)
                val notesTarget = rels.values.firstOrNull { it.contains("notesSlides/", ignoreCase = true) }
                val notesText = notesTarget?.let { parsePptxNotes(zip, it) }.orEmpty()

                val label = parsed.title.ifBlank { "Slide $slideNo" }
                slides += SlideSummary(slideNo, label)
                appendSlideCard(body, slideNo, parsed.html, notesText)
            }

            if (slides.isEmpty()) {
                body.append("<div class=\"empty\">No slides found</div>")
            }
            return RenderedDeck(wrapDocument(body.toString(), palette), slides)
        }
    }

    fun convertOdp(file: File, palette: SlidePalette): RenderedDeck {
        ZipFile(file).use { zip ->
            val contentEntry = zip.getEntry("content.xml") ?: error("Missing content.xml")
            val slides = ArrayList<SlideSummary>()
            val body = StringBuilder()

            zip.getInputStream(contentEntry).use { stream ->
                val parser = Xml.newPullParser()
                parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
                parser.setInput(stream, "UTF-8")

                var event = parser.eventType
                var inPage = false
                var inNotes = false
                var inTable = false
                var inParagraph = false
                var inListItem = false
                var slideNo = 0
                var slideTitle = ""
                val slideHtml = StringBuilder()
                val notesHtml = StringBuilder()
                val paraText = StringBuilder()

                while (event != XmlPullParser.END_DOCUMENT && slides.size < MAX_SLIDES) {
                    val localName = parser.name?.substringAfter(':')
                    when (event) {
                        XmlPullParser.START_TAG -> when (localName) {
                            "page" -> {
                                inPage = true
                                inNotes = false
                                slideNo++
                                slideTitle = attrValue(parser, "name").orEmpty()
                                slideHtml.setLength(0)
                                notesHtml.setLength(0)
                            }
                            "notes" -> if (inPage) inNotes = true
                            "table" -> if (inPage && !inNotes) {
                                inTable = true
                                slideHtml.append("<table>")
                            }
                            "table-row" -> if (inTable) slideHtml.append("<tr>")
                            "table-cell" -> if (inTable) slideHtml.append("<td>")
                            "list" -> if (inPage && !inNotes) slideHtml.append("<ul>")
                            "list-item" -> if (inPage && !inNotes) {
                                inListItem = true
                                slideHtml.append("<li>")
                            }
                            "p", "h" -> if (inPage) {
                                inParagraph = true
                                paraText.setLength(0)
                            }
                            "line-break" -> if (inParagraph) paraText.append("\n")
                            "tab" -> if (inParagraph) paraText.append("    ")
                            "image" -> if (inPage && !inNotes) {
                                val href = attrValue(parser, "href")?.removePrefix("./")
                                if (href != null) {
                                    embedImageTag(zip, href)?.let { slideHtml.append(it) }
                                }
                            }
                        }
                        XmlPullParser.TEXT -> if (inParagraph) {
                            paraText.append(parser.text)
                        }
                        XmlPullParser.END_TAG -> when (localName) {
                            "p", "h" -> if (inParagraph) {
                                val text = paraText.toString().trim()
                                if (text.isNotEmpty()) {
                                    if (inNotes) {
                                        notesHtml.append(escapeHtml(text)).append("<br/>")
                                    } else {
                                        if (slideTitle.isBlank() || slideTitle.startsWith("page", ignoreCase = true)) {
                                            slideTitle = text.take(80)
                                        }
                                        val escaped = escapeHtml(text).replace("\n", "<br/>")
                                        when {
                                            inTable || inListItem -> slideHtml.append(escaped)
                                            slideHtml.isEmpty() -> slideHtml.append("<h2>").append(escaped).append("</h2>")
                                            else -> slideHtml.append("<p>").append(escaped).append("</p>")
                                        }
                                    }
                                }
                                inParagraph = false
                            }
                            "list-item" -> if (inListItem) {
                                slideHtml.append("</li>")
                                inListItem = false
                            }
                            "list" -> if (inPage && !inNotes) slideHtml.append("</ul>")
                            "table-cell" -> if (inTable) slideHtml.append("</td>")
                            "table-row" -> if (inTable) slideHtml.append("</tr>")
                            "table" -> if (inTable) {
                                slideHtml.append("</table>")
                                inTable = false
                            }
                            "notes" -> inNotes = false
                            "page" -> if (inPage) {
                                val label = slideTitle.ifBlank { "Slide $slideNo" }
                                slides += SlideSummary(slideNo, label)
                                appendSlideCard(body, slideNo, slideHtml.toString(), notesHtml.toString())
                                inPage = false
                            }
                        }
                    }
                    event = parser.next()
                }
            }

            if (slides.isEmpty()) {
                body.append("<div class=\"empty\">No slides found</div>")
            }
            return RenderedDeck(wrapDocument(body.toString(), palette), slides)
        }
    }

    private fun resolvePptxSlidePaths(zip: ZipFile): List<String> {
        val presentationRels = readRelationships(zip, "ppt/_rels/presentation.xml.rels", "ppt")
        val ordered = ArrayList<String>()
        val presEntry = zip.getEntry("ppt/presentation.xml")
        if (presEntry != null) {
            zip.getInputStream(presEntry).use { stream ->
                val parser = Xml.newPullParser()
                parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
                parser.setInput(stream, "UTF-8")
                var event = parser.eventType
                while (event != XmlPullParser.END_DOCUMENT) {
                    if (event == XmlPullParser.START_TAG && parser.name?.substringAfter(':') == "sldId") {
                        val relId = attrValue(parser, "id")
                        val target = relId?.let { presentationRels[it] }
                        if (target != null && zip.getEntry(target) != null) {
                            ordered += target
                        }
                    }
                    event = parser.next()
                }
            }
        }
        if (ordered.isNotEmpty()) return ordered

        val fallback = ArrayList<String>()
        val entries = zip.entries()
        val regex = Regex("^ppt/slides/slide(\\d+)\\.xml$", RegexOption.IGNORE_CASE)
        while (entries.hasMoreElements()) {
            val name = entries.nextElement().name
            if (regex.matches(name)) fallback += name
        }
        return fallback.sortedBy { regex.find(it)?.groupValues?.get(1)?.toIntOrNull() ?: Int.MAX_VALUE }
    }

    private data class ParsedSlide(val title: String, val html: String)

    private fun parsePptxSlide(
        zip: ZipFile,
        slidePath: String,
        rels: Map<String, String>
    ): ParsedSlide {
        val entry = zip.getEntry(slidePath) ?: return ParsedSlide("", "")
        val html = StringBuilder()
        var firstTitle = ""

        zip.getInputStream(entry).use { stream ->
            val parser = Xml.newPullParser()
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
            parser.setInput(stream, "UTF-8")

            var event = parser.eventType
            var inShape = false
            var isTitleShape = false
            var inTable = false
            var inParagraph = false
            var paraIsBullet = false
            var paraIndentLevel = 0
            val paraHtml = StringBuilder()
            var inRun = false
            var runBold = false
            var runItalic = false
            var inText = false
            val runText = StringBuilder()

            fun flushRun() {
                if (runText.isNotEmpty()) {
                    var frag = escapeHtml(runText.toString())
                    if (runBold) frag = "<strong>$frag</strong>"
                    if (runItalic) frag = "<em>$frag</em>"
                    paraHtml.append(frag)
                    runText.setLength(0)
                }
            }

            while (event != XmlPullParser.END_DOCUMENT) {
                val localName = parser.name?.substringAfter(':')
                when (event) {
                    XmlPullParser.START_TAG -> when (localName) {
                        "sp" -> {
                            inShape = true
                            isTitleShape = false
                        }
                        "ph" -> if (inShape) {
                            val type = attrValue(parser, "type")?.lowercase().orEmpty()
                            if (type == "title" || type == "ctrtitle" || type == "subtitle") {
                                isTitleShape = true
                            }
                        }
                        "tbl" -> {
                            inTable = true
                            html.append("<table>")
                        }
                        "tr" -> if (inTable) html.append("<tr>")
                        "tc" -> if (inTable) html.append("<td>")
                        "p" -> {
                            inParagraph = true
                            paraIsBullet = false
                            paraIndentLevel = 0
                            paraHtml.setLength(0)
                        }
                        "pPr" -> if (inParagraph) {
                            paraIndentLevel = attrValue(parser, "lvl")?.toIntOrNull()?.coerceIn(0, 4) ?: 0
                            if (paraIndentLevel > 0) paraIsBullet = true
                        }
                        "buChar", "buAutoNum" -> if (inParagraph) {
                            paraIsBullet = true
                        }
                        "buNone" -> if (inParagraph) {
                            paraIsBullet = false
                        }
                        "r" -> {
                            inRun = true
                            runBold = false
                            runItalic = false
                            runText.setLength(0)
                        }
                        "rPr" -> if (inRun) {
                            val b = attrValue(parser, "b")
                            if (b == "1" || b.equals("true", ignoreCase = true)) runBold = true
                            val i = attrValue(parser, "i")
                            if (i == "1" || i.equals("true", ignoreCase = true)) runItalic = true
                        }
                        "t" -> if (inRun) inText = true
                        "br" -> if (inParagraph) {
                            flushRun()
                            paraHtml.append("<br/>")
                        }
                        "blip" -> {
                            val embedId = attrValue(parser, "embed")
                            val target = embedId?.let { rels[it] }
                            if (target != null) {
                                embedImageTag(zip, target)?.let { html.append(it) }
                            }
                        }
                    }
                    XmlPullParser.TEXT -> if (inText) {
                        runText.append(parser.text)
                    }
                    XmlPullParser.END_TAG -> when (localName) {
                        "t" -> inText = false
                        "r" -> {
                            flushRun()
                            inRun = false
                        }
                        "p" -> {
                            val content = paraHtml.toString().trim()
                            if (content.isNotEmpty()) {
                                val plainText = content.replace(Regex("<[^>]+>"), "").trim()
                                if (firstTitle.isEmpty() && (isTitleShape || !inTable)) {
                                    firstTitle = plainText.take(80)
                                }
                                when {
                                    inTable -> html.append("<div>").append(content).append("</div>")
                                    isTitleShape -> html.append("<h2>").append(content).append("</h2>")
                                    paraIsBullet -> {
                                        val pad = 16 + paraIndentLevel * 14
                                        html.append("<p class=\"bullet\" style=\"padding-left:${pad}px\">• ")
                                            .append(content)
                                            .append("</p>")
                                    }
                                    else -> html.append("<p>").append(content).append("</p>")
                                }
                            }
                            inParagraph = false
                        }
                        "tc" -> if (inTable) html.append("</td>")
                        "tr" -> if (inTable) html.append("</tr>")
                        "tbl" -> if (inTable) {
                            html.append("</table>")
                            inTable = false
                        }
                        "sp" -> {
                            inShape = false
                            isTitleShape = false
                        }
                    }
                }
                event = parser.next()
            }
        }
        return ParsedSlide(firstTitle, html.toString())
    }

    private fun parsePptxNotes(zip: ZipFile, notesPath: String): String {
        val entry = zip.getEntry(notesPath) ?: return ""
        val lines = ArrayList<String>()
        zip.getInputStream(entry).use { stream ->
            val parser = Xml.newPullParser()
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
            parser.setInput(stream, "UTF-8")
            var event = parser.eventType
            var inParagraph = false
            var inText = false
            val para = StringBuilder()
            while (event != XmlPullParser.END_DOCUMENT) {
                val localName = parser.name?.substringAfter(':')
                when (event) {
                    XmlPullParser.START_TAG -> when (localName) {
                        "p" -> {
                            inParagraph = true
                            para.setLength(0)
                        }
                        "t" -> if (inParagraph) inText = true
                    }
                    XmlPullParser.TEXT -> if (inText) para.append(parser.text)
                    XmlPullParser.END_TAG -> when (localName) {
                        "t" -> inText = false
                        "p" -> {
                            val text = para.toString().trim()
                            // Skip standalone slide-number placeholders in notes.
                            if (text.isNotEmpty() && !text.all { it.isDigit() }) {
                                lines += escapeHtml(text)
                            }
                            inParagraph = false
                        }
                    }
                }
                event = parser.next()
            }
        }
        return lines.joinToString("<br/>")
    }

    private fun readRelationships(
        zip: ZipFile,
        relsPath: String,
        baseDir: String
    ): Map<String, String> {
        val rels = HashMap<String, String>()
        val entry = zip.getEntry(relsPath) ?: return rels
        zip.getInputStream(entry).use { stream ->
            val parser = Xml.newPullParser()
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
            parser.setInput(stream, "UTF-8")
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG && parser.name?.substringAfter(':') == "Relationship") {
                    val id = attrValue(parser, "Id")
                    val target = attrValue(parser, "Target")
                    val targetMode = attrValue(parser, "TargetMode")
                    if (id != null && target != null && !targetMode.equals("External", ignoreCase = true)) {
                        rels[id] = normalizeZipPath(baseDir, target)
                    }
                }
                event = parser.next()
            }
        }
        return rels
    }

    private fun normalizeZipPath(baseDir: String, target: String): String {
        val joined = if (target.startsWith("/")) {
            target.removePrefix("/")
        } else if (baseDir.isEmpty()) {
            target
        } else {
            "$baseDir/$target"
        }
        return runCatching {
            URI.create("https://slides.vfiles/$joined").normalize().path.removePrefix("/")
        }.getOrDefault(joined)
    }

    private fun embedImageTag(zip: ZipFile, entryPath: String): String? {
        val entry = zip.getEntry(entryPath) ?: return null
        if (entry.size > MAX_INLINE_IMAGE_BYTES) return null
        val mime = when (entryPath.substringAfterLast('.', "").lowercase()) {
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "svg" -> "image/svg+xml"
            else -> return null
        }
        val bytes = zip.getInputStream(entry).use { it.readBytes() }
        if (bytes.size > MAX_INLINE_IMAGE_BYTES) return null
        val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
        return "<img src=\"data:$mime;base64,$b64\"/>"
    }

    private fun appendSlideCard(out: StringBuilder, slideNo: Int, slideHtml: String, notesHtml: String) {
        out.append("<section class=\"slide\" id=\"slide-").append(slideNo).append("\">")
        out.append("<div class=\"slide-badge\">").append(slideNo).append("</div>")
        out.append("<div class=\"slide-body\">")
        if (slideHtml.isBlank()) {
            out.append("<p class=\"muted\">(Empty slide)</p>")
        } else {
            out.append(slideHtml)
        }
        out.append("</div>")
        if (notesHtml.isNotBlank()) {
            out.append("<div class=\"notes\">").append(notesHtml).append("</div>")
        }
        out.append("</section>\n")
    }

    private fun wrapDocument(body: String, p: SlidePalette): String = """
        <!DOCTYPE html>
        <html>
        <head>
        <meta charset="utf-8"/>
        <meta name="viewport" content="width=device-width, initial-scale=1.0"/>
        <style>
        * { box-sizing: border-box; }
        body { background: ${p.bgHex}; color: ${p.fgHex}; font-family: -apple-system, Roboto, sans-serif;
               padding: 76px 12px 32px 12px; margin: 0; line-height: 1.55; font-size: 15px; word-wrap: break-word; }
        .slide { background: ${p.cardBgHex}; border: 1px solid ${p.borderHex}; border-radius: 12px;
                 margin-bottom: 14px; overflow: hidden; box-shadow: 0 1px 3px rgba(0,0,0,0.06); }
        .slide-badge { font-size: 12px; font-weight: 600; color: ${p.accentHex};
                       padding: 8px 14px 4px 14px; letter-spacing: 0.4px; }
        .slide-body { padding: 4px 14px 14px 14px; }
        .slide-body h2 { margin: 4px 0 10px 0; font-size: 18px; line-height: 1.35; }
        .slide-body p { margin: 5px 0; }
        .slide-body p.bullet { text-indent: -10px; }
        .slide-body img { max-width: 100%; height: auto; display: block; margin: 10px auto; border-radius: 6px; }
        .slide-body table { border-collapse: collapse; width: 100%; margin: 10px 0; display: block; overflow-x: auto; font-size: 13.5px; }
        .slide-body td, .slide-body th { border: 1px solid ${p.borderHex}; padding: 6px 8px; vertical-align: top; }
        .slide-body tr:first-child td { background: ${p.noteBgHex}; font-weight: 600; }
        .notes { background: ${p.noteBgHex}; color: ${p.mutedHex}; border-top: 1px solid ${p.borderHex};
                 padding: 10px 14px; font-size: 13px; line-height: 1.5; }
        .muted, .empty { color: ${p.mutedHex}; text-align: center; padding: 20px 8px; }
        </style>
        </head>
        <body>$body</body>
        </html>
    """.trimIndent()

    private fun attrValue(parser: XmlPullParser, localAttr: String): String? {
        for (i in 0 until parser.attributeCount) {
            val name = parser.getAttributeName(i)
            if (name == localAttr || name.endsWith(":$localAttr")) {
                return parser.getAttributeValue(i)
            }
        }
        return null
    }

    private fun escapeHtml(text: String): String =
        text.replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
}
