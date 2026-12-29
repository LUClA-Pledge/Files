/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.viewer.document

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
import androidx.compose.foundation.layout.Box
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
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
import me.zhanghai.android.files.viewer.common.LegacyDocReader
import me.zhanghai.android.files.viewer.common.ReadingProgressStore
import me.zhanghai.android.files.viewer.common.ReadingSystemBarsEffect
import me.zhanghai.android.files.viewer.common.ViewerInput
import me.zhanghai.android.files.viewer.common.attachReadingWebViewInteraction
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayInputStream
import java.util.zip.ZipFile

/**
 * Lightweight zero-dependency reader for Word (.docx) OOXML documents, rendering headings,
 * formatted paragraphs, tables and embedded images into a clean responsive WebView.
 */
class DocxViewerActivity : AppActivity() {
    @Composable
    override fun Content() {
        val path = intent.extraPath
        val uri = intent.data
        if (path == null && uri == null) {
            LaunchedEffect(Unit) { finish() }
            return
        }
        DocxViewerScreen(path = path, uri = uri, mimeType = intent.type.orEmpty())
    }
}

private enum class RichDocumentKind(val ext: String, val mime: String) {
    DOCX("docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document"),
    DOC("doc", "application/msword"),
    ODT("odt", "application/vnd.oasis.opendocument.text"),
    RTF("rtf", "text/rtf")
}

@Composable
private fun DocxViewerScreen(path: Path?, uri: Uri?, mimeType: String) {
    val context = LocalContext.current
    val isDark = LocalAppColors.current.isDark
    val bgHex = "#%06X".format(0xFFFFFF and MaterialTheme.colorScheme.surface.toArgb())
    val fgHex = "#%06X".format(0xFFFFFF and MaterialTheme.colorScheme.onSurface.toArgb())
    val borderHex = if (isDark) "#3C4043" else "#DADCE0"
    val headerBgHex = if (isDark) "#2B2D30" else "#F4F5F7"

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

    val kind = remember(title, mimeType) {
        val lower = title.lowercase()
        when {
            mimeType == "application/msword" || lower.endsWith(".doc") -> RichDocumentKind.DOC
            mimeType.contains("opendocument.text") || lower.endsWith(".odt") -> RichDocumentKind.ODT
            mimeType.contains("rtf") || lower.endsWith(".rtf") -> RichDocumentKind.RTF
            else -> RichDocumentKind.DOCX
        }
    }

    var html by remember(path, uri, isDark) { mutableStateOf<String?>(null) }
    var errorMessage by remember(path, uri) { mutableStateOf<String?>(null) }
    var isTopBarVisible by rememberSaveable { mutableStateOf(true) }
    var isImmersive by rememberSaveable { mutableStateOf(false) }
    var textZoomPercent by rememberSaveable {
        mutableIntStateOf(ReadingProgressStore.getWebDocTextZoom(context))
    }

    val hideSystemBars = isImmersive && !isTopBarVisible
    ReadingSystemBarsEffect(hideSystemBars = hideSystemBars)

    BackHandler(enabled = hideSystemBars) {
        isTopBarVisible = true
    }

    LaunchedEffect(path, uri, isDark, kind) {
        html = null
        errorMessage = null
        try {
            html = when (kind) {
                RichDocumentKind.DOCX -> ViewerInput.materializeToFile(context, path, uri, "docx").use { handle ->
                    withContext(Dispatchers.IO) {
                        DocxHtmlConverter.convert(handle.file, bgHex, fgHex, borderHex, headerBgHex)
                    }
                }
                RichDocumentKind.DOC -> ViewerInput.materializeToFile(context, path, uri, "doc").use { handle ->
                    withContext(Dispatchers.IO) {
                        LegacyDocReader.convertToHtml(handle.file, bgHex, fgHex, borderHex, headerBgHex)
                    }
                }
                RichDocumentKind.ODT -> ViewerInput.materializeToFile(context, path, uri, "odt").use { handle ->
                    withContext(Dispatchers.IO) {
                        OdtHtmlConverter.convert(handle.file, bgHex, fgHex, borderHex, headerBgHex)
                    }
                }
                RichDocumentKind.RTF -> {
                    val (bytes, _) = ViewerInput.readBytesLimited(context, path, uri, 6 * 1024 * 1024)
                    withContext(Dispatchers.Default) {
                        RtfHtmlConverter.convert(bytes, bgHex, fgHex, borderHex, headerBgHex)
                    }
                }
            }
        } catch (t: Throwable) {
            t.printStackTrace()
            errorMessage = t.message ?: t.toString()
        }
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
                    html == null -> CircularProgressIndicator(
                        modifier = Modifier.align(Alignment.Center)
                    )
                    else -> {
                        val docHtml = html!!
                        AndroidView(
                            factory = { ctx ->
                                WebView(ctx).apply {
                                    settings.apply {
                                        builtInZoomControls = false
                                        setSupportZoom(false)
                                        displayZoomControls = false
                                        allowFileAccess = false
                                        allowContentAccess = false
                                        blockNetworkLoads = true
                                        javaScriptEnabled = false
                                        textZoom = textZoomPercent
                                    }
                                    attachReadingWebViewInteraction(
                                        webView = this,
                                        onBarsVisibilityChange = { visible ->
                                            isTopBarVisible = visible
                                        },
                                        onToggleBars = {
                                            isTopBarVisible = !isTopBarVisible
                                        },
                                        onTextZoomChange = { newZoom ->
                                            textZoomPercent = newZoom
                                            ReadingProgressStore.setWebDocTextZoom(context, newZoom)
                                        }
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
                                }
                            },
                            update = { webView ->
                                webView.settings.textZoom = textZoomPercent
                                if (webView.tag != docHtml) {
                                    webView.tag = docHtml
                                    webView.loadDataWithBaseURL(
                                        "https://docx.vfiles/",
                                        docHtml,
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
                        title = title.ifEmpty { stringResource(R.string.docx_viewer_title) },
                        actions = {
                            val openUri = path?.fileProviderUri ?: uri
                            if (openUri != null) {
                                ActionButton(
                                    R.drawable.open_with_icon_control_normal_24dp,
                                    stringResource(R.string.file_item_action_open_with)
                                ) {
                                    val viewIntent = openUri.createViewIntent(MimeType(kind.mime)).withChooser()
                                    context.startActivitySafe(viewIntent)
                                }
                            }
                            OverflowMenu { dismiss ->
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
}

private object DocxHtmlConverter {
    private const val MAX_INLINE_IMAGE_BYTES = 2 * 1024 * 1024

    fun convert(
        file: java.io.File,
        bgHex: String,
        fgHex: String,
        borderHex: String,
        headerBgHex: String
    ): String {
        ZipFile(file).use { zip ->
            val rels = readRelationships(zip)
            val docEntry = zip.getEntry("word/document.xml")
                ?: error("Missing word/document.xml")
            val body = StringBuilder()
            zip.getInputStream(docEntry).use { stream ->
                val parser = Xml.newPullParser()
                parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
                parser.setInput(stream, "UTF-8")

                var event = parser.eventType
                var inParagraph = false
                var paragraphStyle: String? = null
                val paragraphHtml = StringBuilder()
                var inRun = false
                var runBold = false
                var runItalic = false
                var runUnderline = false
                var inText = false
                val runText = StringBuilder()

                fun flushRun() {
                    if (runText.isNotEmpty()) {
                        var fragment = escapeHtml(runText.toString())
                        if (runBold) fragment = "<strong>$fragment</strong>"
                        if (runItalic) fragment = "<em>$fragment</em>"
                        if (runUnderline) fragment = "<u>$fragment</u>"
                        paragraphHtml.append(fragment)
                        runText.setLength(0)
                    }
                }

                while (event != XmlPullParser.END_DOCUMENT) {
                    val localName = parser.name?.substringAfter(':')
                    when (event) {
                        XmlPullParser.START_TAG -> when (localName) {
                            "tbl" -> body.append("<table>")
                            "tr" -> body.append("<tr>")
                            "tc" -> body.append("<td>")
                            "p" -> {
                                inParagraph = true
                                paragraphStyle = null
                                paragraphHtml.setLength(0)
                            }
                            "pStyle" -> if (inParagraph) {
                                paragraphStyle = attrValue(parser, "val")
                            }
                            "r" -> {
                                inRun = true
                                runBold = false
                                runItalic = false
                                runUnderline = false
                                runText.setLength(0)
                            }
                            "b" -> if (inRun && attrValue(parser, "val") != "0" && attrValue(parser, "val") != "false") {
                                runBold = true
                            }
                            "i" -> if (inRun && attrValue(parser, "val") != "0" && attrValue(parser, "val") != "false") {
                                runItalic = true
                            }
                            "u" -> if (inRun && attrValue(parser, "val") != "none") {
                                runUnderline = true
                            }
                            "t" -> if (inRun) inText = true
                            "tab" -> if (inRun) runText.append("    ")
                            "br" -> if (inRun) {
                                flushRun()
                                paragraphHtml.append("<br/>")
                            }
                            "blip" -> if (inParagraph) {
                                val embedId = attrValue(parser, "embed")
                                val target = embedId?.let { rels[it] }
                                if (target != null) {
                                    embedImageTag(zip, target)?.let { paragraphHtml.append(it) }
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
                                val content = paragraphHtml.toString()
                                val tag = headingTag(paragraphStyle)
                                if (content.isNotBlank()) {
                                    body.append("<$tag>").append(content).append("</$tag>\n")
                                }
                                inParagraph = false
                            }
                            "tc" -> body.append("</td>")
                            "tr" -> body.append("</tr>\n")
                            "tbl" -> body.append("</table>\n")
                        }
                    }
                    event = parser.next()
                }
            }

            return """
                <!DOCTYPE html>
                <html>
                <head>
                <meta charset="utf-8"/>
                <meta name="viewport" content="width=device-width, initial-scale=1.0"/>
                <style>
                body { background: $bgHex; color: $fgHex; font-family: -apple-system, Roboto, sans-serif;
                       line-height: 1.65; padding: 76px 16px 32px 16px; margin: 0; font-size: 15px; word-wrap: break-word; }
                h1, h2, h3, h4 { margin: 1.1em 0 0.45em; line-height: 1.3; }
                p { margin: 0.5em 0; }
                table { border-collapse: collapse; width: 100%; margin: 12px 0; display: block; overflow-x: auto; }
                td, th { border: 1px solid $borderHex; padding: 6px 8px; vertical-align: top; }
                tr:first-child td { background: $headerBgHex; }
                img { max-width: 100%; height: auto; display: block; margin: 8px 0; border-radius: 4px; }
                </style>
                </head>
                <body>$body</body>
                </html>
            """.trimIndent()
        }
    }

    private fun readRelationships(zip: ZipFile): Map<String, String> {
        val rels = HashMap<String, String>()
        val entry = zip.getEntry("word/_rels/document.xml.rels") ?: return rels
        zip.getInputStream(entry).use { stream ->
            val parser = Xml.newPullParser()
            parser.setInput(stream, "UTF-8")
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG && parser.name == "Relationship") {
                    val id = parser.getAttributeValue(null, "Id")
                    val target = parser.getAttributeValue(null, "Target")
                    if (id != null && target != null) {
                        rels[id] = if (target.startsWith("/")) {
                            target.removePrefix("/")
                        } else {
                            "word/${target.removePrefix("word/")}"
                        }
                    }
                }
                event = parser.next()
            }
        }
        return rels
    }

    private fun embedImageTag(zip: ZipFile, entryPath: String): String? {
        val entry = zip.getEntry(entryPath) ?: return null
        if (entry.size > MAX_INLINE_IMAGE_BYTES) return null
        val mime = when (entryPath.substringAfterLast('.', "").lowercase()) {
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            else -> return null
        }
        val bytes = zip.getInputStream(entry).use { it.readBytes() }
        if (bytes.size > MAX_INLINE_IMAGE_BYTES) return null
        val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
        return "<img src=\"data:$mime;base64,$b64\"/>"
    }

    private fun headingTag(style: String?): String {
        val s = style?.lowercase().orEmpty()
        return when {
            s.contains("title") || s.contains("heading1") || s == "1" -> "h1"
            s.contains("heading2") || s == "2" -> "h2"
            s.contains("heading3") || s == "3" -> "h3"
            s.contains("heading4") || s == "4" -> "h4"
            else -> "p"
        }
    }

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

private object OdtHtmlConverter {
    private const val MAX_INLINE_IMAGE_BYTES = 2 * 1024 * 1024

    fun convert(
        file: java.io.File,
        bgHex: String,
        fgHex: String,
        borderHex: String,
        headerBgHex: String
    ): String {
        ZipFile(file).use { zip ->
            val contentEntry = zip.getEntry("content.xml") ?: error("Missing content.xml")
            val body = StringBuilder()
            zip.getInputStream(contentEntry).use { stream ->
                val parser = Xml.newPullParser()
                parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
                parser.setInput(stream, "UTF-8")
                var event = parser.eventType
                var inParagraph = false
                var headingLevel = 0
                var inListItem = false
                var inTable = false
                val paraHtml = StringBuilder()

                while (event != XmlPullParser.END_DOCUMENT) {
                    val localName = parser.name?.substringAfter(':')
                    when (event) {
                        XmlPullParser.START_TAG -> when (localName) {
                            "table" -> {
                                inTable = true
                                body.append("<table>")
                            }
                            "table-row" -> if (inTable) body.append("<tr>")
                            "table-cell" -> if (inTable) body.append("<td>")
                            "list" -> body.append("<ul>")
                            "list-item" -> {
                                inListItem = true
                                body.append("<li>")
                            }
                            "h" -> {
                                inParagraph = true
                                headingLevel = attrValue(parser, "outline-level")?.toIntOrNull()?.coerceIn(1, 4) ?: 2
                                paraHtml.setLength(0)
                            }
                            "p" -> {
                                inParagraph = true
                                headingLevel = 0
                                paraHtml.setLength(0)
                            }
                            "line-break" -> if (inParagraph) paraHtml.append("<br/>")
                            "tab" -> if (inParagraph) paraHtml.append("    ")
                            "image" -> {
                                val href = attrValue(parser, "href")?.removePrefix("./")
                                if (href != null) {
                                    embedImageTag(zip, href)?.let {
                                        if (inParagraph) paraHtml.append(it) else body.append(it)
                                    }
                                }
                            }
                        }
                        XmlPullParser.TEXT -> if (inParagraph) {
                            paraHtml.append(escapeHtml(parser.text))
                        }
                        XmlPullParser.END_TAG -> when (localName) {
                            "h", "p" -> if (inParagraph) {
                                val content = paraHtml.toString()
                                if (content.isNotBlank()) {
                                    when {
                                        headingLevel > 0 -> body.append("<h$headingLevel>").append(content).append("</h$headingLevel>\n")
                                        inTable || inListItem -> body.append(content)
                                        else -> body.append("<p>").append(content).append("</p>\n")
                                    }
                                }
                                inParagraph = false
                                headingLevel = 0
                            }
                            "list-item" -> if (inListItem) {
                                body.append("</li>")
                                inListItem = false
                            }
                            "list" -> body.append("</ul>\n")
                            "table-cell" -> if (inTable) body.append("</td>")
                            "table-row" -> if (inTable) body.append("</tr>\n")
                            "table" -> if (inTable) {
                                body.append("</table>\n")
                                inTable = false
                            }
                        }
                    }
                    event = parser.next()
                }
            }
            return wrapDocHtml(body.toString(), bgHex, fgHex, borderHex, headerBgHex)
        }
    }

    private fun embedImageTag(zip: ZipFile, entryPath: String): String? {
        val entry = zip.getEntry(entryPath) ?: return null
        if (entry.size > MAX_INLINE_IMAGE_BYTES) return null
        val mime = when (entryPath.substringAfterLast('.', "").lowercase()) {
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            else -> return null
        }
        val bytes = zip.getInputStream(entry).use { it.readBytes() }
        if (bytes.size > MAX_INLINE_IMAGE_BYTES) return null
        val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
        return "<img src=\"data:$mime;base64,$b64\"/>"
    }

    private fun attrValue(parser: XmlPullParser, localAttr: String): String? {
        for (i in 0 until parser.attributeCount) {
            val name = parser.getAttributeName(i)
            if (name == localAttr || name.endsWith(":$localAttr")) {
                return parser.getAttributeValue(i)
            }
        }
        return null
    }
}

/**
 * Pure-Kotlin RTF parser supporting Unicode (\uN), multibyte ANSI codepages (including GB18030/CP936
 * for Chinese RTF files), basic formatting (\b, \i, \ul), and skipping non-visible metadata groups.
 */
private object RtfHtmlConverter {
    private val SKIP_DESTINATIONS = setOf(
        "fonttbl", "colortbl", "stylesheet", "info", "pict", "object",
        "header", "footer", "headerl", "headerr", "headerf", "footerl", "footerr", "footerf",
        "listtable", "listoverridetable", "revtbl", "rsidtbl", "generator", "themedata",
        "colorschememapping", "datastore", "xmlnstbl", "latentstyles", "mmathPr"
    )

    private data class GroupState(
        var uc: Int = 1,
        var skip: Boolean = false,
        var bold: Boolean = false,
        var italic: Boolean = false,
        var underline: Boolean = false
    )

    fun convert(
        bytes: ByteArray,
        bgHex: String,
        fgHex: String,
        borderHex: String,
        headerBgHex: String
    ): String {
        val src = String(bytes, Charsets.ISO_8859_1)
        val stack = ArrayDeque<GroupState>()
        var state = GroupState()
        var charset = java.nio.charset.Charset.forName("windows-1252")
        val hexBuf = java.io.ByteArrayOutputStream()
        val out = StringBuilder(bytes.size)
        val para = StringBuilder()

        fun flushHex() {
            if (hexBuf.size() > 0) {
                val decoded = String(hexBuf.toByteArray(), charset)
                appendStyled(para, decoded, state)
                hexBuf.reset()
            }
        }

        fun flushParagraph() {
            flushHex()
            val text = para.toString()
            if (text.isNotBlank()) {
                out.append("<p>").append(text).append("</p>\n")
            }
            para.setLength(0)
        }

        var i = 0
        val n = src.length
        while (i < n) {
            val ch = src[i]
            when (ch) {
                '{' -> {
                    flushHex()
                    stack.addLast(state.copy())
                    i++
                }
                '}' -> {
                    flushHex()
                    state = if (stack.isNotEmpty()) stack.removeLast() else GroupState()
                    i++
                }
                '\r', '\n' -> i++
                '\\' -> {
                    if (i + 1 >= n) break
                    val next = src[i + 1]
                    if (next == '\'') {
                        // Hex escape \'xx (collect consecutive bytes for multi-byte CJK encodings)
                        if (i + 3 < n) {
                            val hex = src.substring(i + 2, i + 4).toIntOrNull(16)
                            if (hex != null && !state.skip) {
                                hexBuf.write(hex)
                            }
                            i += 4
                        } else {
                            i += 2
                        }
                    } else if (next == '\\' || next == '{' || next == '}') {
                        flushHex()
                        if (!state.skip) appendStyled(para, next.toString(), state)
                        i += 2
                    } else if (next == '*') {
                        flushHex()
                        state.skip = true
                        i += 2
                    } else if (next == '~') {
                        flushHex()
                        if (!state.skip) para.append("&nbsp;")
                        i += 2
                    } else if (next == '_' || next == '-') {
                        flushHex()
                        if (!state.skip) para.append("-")
                        i += 2
                    } else if (next == '\r' || next == '\n') {
                        if (!state.skip) flushParagraph()
                        i += 2
                    } else if (next.isLetter()) {
                        flushHex()
                        var j = i + 1
                        while (j < n && src[j].isLetter()) j++
                        val word = src.substring(i + 1, j)
                        var sign = 1
                        var numStart = j
                        if (j < n && src[j] == '-') {
                            sign = -1
                            j++
                            numStart = j
                        }
                        while (j < n && src[j].isDigit()) j++
                        val param = if (j > numStart) src.substring(numStart, j).toIntOrNull()?.times(sign) else null
                        if (j < n && src[j] == ' ') j++
                        i = j

                        if (word == "ansicpg" && param != null) {
                            charset = resolveCodepage(param)
                        } else if (word in SKIP_DESTINATIONS) {
                            state.skip = true
                        } else if (!state.skip) {
                            when (word) {
                                "uc" -> if (param != null && param >= 0) state.uc = param
                                "u" -> if (param != null) {
                                    val code = if (param < 0) param + 65536 else param
                                    appendStyled(para, code.toChar().toString(), state)
                                    // Skip uc fallback characters (either \'xx or single char)
                                    var skipCount = state.uc
                                    while (skipCount > 0 && i < n) {
                                        if (src[i] == '\\' && i + 3 < n && src[i + 1] == '\'') {
                                            i += 4
                                        } else if (src[i] == '{' || src[i] == '}') {
                                            break
                                        } else {
                                            i++
                                        }
                                        skipCount--
                                    }
                                }
                                "par" -> flushParagraph()
                                "line" -> para.append("<br/>")
                                "tab" -> para.append("    ")
                                "b" -> state.bold = (param ?: 1) != 0
                                "i" -> state.italic = (param ?: 1) != 0
                                "ul" -> state.underline = (param ?: 1) != 0
                                "ulnone" -> state.underline = false
                                "plain" -> {
                                    state.bold = false
                                    state.italic = false
                                    state.underline = false
                                }
                            }
                        }
                    } else {
                        i += 2
                    }
                }
                else -> {
                    flushHex()
                    if (!state.skip) appendStyled(para, ch.toString(), state)
                    i++
                }
            }
        }
        flushParagraph()
        return wrapDocHtml(out.toString(), bgHex, fgHex, borderHex, headerBgHex)
    }

    private fun appendStyled(target: StringBuilder, text: String, state: GroupState) {
        var frag = escapeHtml(text)
        if (state.bold) frag = "<strong>$frag</strong>"
        if (state.italic) frag = "<em>$frag</em>"
        if (state.underline) frag = "<u>$frag</u>"
        target.append(frag)
    }

    private fun resolveCodepage(cpg: Int): java.nio.charset.Charset {
        val name = when (cpg) {
            936 -> "GB18030"
            950 -> "Big5"
            932 -> "Shift_JIS"
            949 -> "EUC-KR"
            65001 -> "UTF-8"
            else -> "windows-$cpg"
        }
        return runCatching { java.nio.charset.Charset.forName(name) }
            .getOrElse { Charsets.UTF_8 }
    }
}

private fun escapeHtml(text: String): String =
    text.replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")

private fun wrapDocHtml(
    body: String,
    bgHex: String,
    fgHex: String,
    borderHex: String,
    headerBgHex: String
): String = """
    <!DOCTYPE html>
    <html>
    <head>
    <meta charset="utf-8"/>
    <meta name="viewport" content="width=device-width, initial-scale=1.0"/>
    <style>
    body { background: $bgHex; color: $fgHex; font-family: -apple-system, Roboto, sans-serif;
           line-height: 1.65; padding: 76px 16px 32px 16px; margin: 0; font-size: 15px; word-wrap: break-word; }
    h1, h2, h3, h4 { margin: 1.1em 0 0.45em; line-height: 1.3; }
    p { margin: 0.5em 0; }
    ul { padding-left: 22px; }
    table { border-collapse: collapse; width: 100%; margin: 12px 0; display: block; overflow-x: auto; }
    td, th { border: 1px solid $borderHex; padding: 6px 8px; vertical-align: top; }
    tr:first-child td { background: $headerBgHex; }
    img { max-width: 100%; height: auto; display: block; margin: 8px 0; border-radius: 4px; }
    </style>
    </head>
    <body>$body</body>
    </html>
""".trimIndent()
