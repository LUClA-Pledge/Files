package me.zhanghai.android.files.viewer.document

import android.net.Uri
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import java8.nio.file.Path
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.zhanghai.android.files.R
import me.zhanghai.android.files.app.AppActivity
import me.zhanghai.android.files.file.MimeType
import me.zhanghai.android.files.file.fileProviderUri
import me.zhanghai.android.files.theme.LocalAppColors
import me.zhanghai.android.files.ui.ActionButton
import me.zhanghai.android.files.ui.queryDisplayName
import me.zhanghai.android.files.util.createViewIntent
import me.zhanghai.android.files.util.extraPath
import me.zhanghai.android.files.util.startActivitySafe
import me.zhanghai.android.files.util.withChooser
import me.zhanghai.android.files.viewer.common.DocumentParseSupport
import me.zhanghai.android.files.viewer.common.DocumentParseSupport.attrValue
import me.zhanghai.android.files.viewer.common.DocumentParseSupport.localNameCompat
import me.zhanghai.android.files.viewer.common.LegacyDocReader
import me.zhanghai.android.files.viewer.common.ReadingWebViewScaffold
import me.zhanghai.android.files.viewer.common.ReadingZoomMode
import me.zhanghai.android.files.viewer.common.ViewerInput
import me.zhanghai.android.files.viewer.common.ZipAssetStore
import org.xmlpull.v1.XmlPullParser

private const val DOCX_VIRTUAL_HOST = "docx.vfiles"
private const val DOCX_BASE_URL = "https://$DOCX_VIRTUAL_HOST/"

/**
 * Lightweight zero-dependency reader for Word (.docx/.doc), OpenDocument (.odt), and RTF
 * documents, rendering formatted paragraphs, tables, and streamed embedded images in WebView.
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
    var contentVersion by remember { mutableIntStateOf(0) }
    var assetStore by remember { mutableStateOf<ZipAssetStore?>(null) }
    var errorMessage by remember(path, uri) { mutableStateOf<String?>(null) }

    DisposableEffect(Unit) {
        onDispose {
            assetStore?.close()
            assetStore = null
        }
    }

    LaunchedEffect(path, uri, isDark, kind) {
        html = null
        errorMessage = null
        assetStore?.close()
        assetStore = null
        try {
            when (kind) {
                RichDocumentKind.DOCX, RichDocumentKind.ODT -> {
                    val handle = ViewerInput.materializeToFile(context, path, uri, kind.ext)
                    val store = try {
                        withContext(Dispatchers.IO) { ZipAssetStore(handle) }
                    } catch (t: Throwable) {
                        handle.close()
                        throw t
                    }
                    try {
                        val rendered = withContext(Dispatchers.IO) {
                            if (kind == RichDocumentKind.DOCX) {
                                DocxHtmlConverter.convert(store, bgHex, fgHex, borderHex, headerBgHex)
                            } else {
                                OdtHtmlConverter.convert(store, bgHex, fgHex, borderHex, headerBgHex)
                            }
                        }
                        assetStore = store
                        html = rendered
                        contentVersion++
                    } catch (t: Throwable) {
                        store.close()
                        throw t
                    }
                }
                RichDocumentKind.DOC -> {
                    html = ViewerInput.materializeToFile(context, path, uri, "doc").use { handle ->
                        withContext(Dispatchers.IO) {
                            LegacyDocReader.convertToHtml(handle.file, bgHex, fgHex, borderHex, headerBgHex)
                        }
                    }
                    contentVersion++
                }
                RichDocumentKind.RTF -> {
                    val (bytes, _) = ViewerInput.readBytesLimited(context, path, uri, 6 * 1024 * 1024)
                    html = withContext(Dispatchers.Default) {
                        val body = DocumentParseSupport.parseRtf(bytes, asHtml = true)
                        wrapDocHtml(body, bgHex, fgHex, borderHex, headerBgHex)
                    }
                    contentVersion++
                }
            }
        } catch (t: Throwable) {
            t.printStackTrace()
            errorMessage = t.message ?: t.toString()
        }
    }

    ReadingWebViewScaffold(
        title = title.ifEmpty { stringResource(R.string.docx_viewer_title) },
        baseUrl = DOCX_BASE_URL,
        virtualHost = DOCX_VIRTUAL_HOST,
        html = html,
        contentVersion = contentVersion,
        errorMessage = errorMessage,
        zoomMode = ReadingZoomMode.TEXT_REFLOW,
        assetStore = assetStore,
        extraActions = {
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
        }
    )
}

private object DocxHtmlConverter {
    fun convert(
        store: ZipAssetStore,
        bgHex: String,
        fgHex: String,
        borderHex: String,
        headerBgHex: String
    ): String {
        val zip = store.zipFile
        val rels = DocumentParseSupport.readZipRelationships(zip, "word/_rels/document.xml.rels", "word")
        val docEntry = zip.getEntry("word/document.xml") ?: error("Missing word/document.xml")
        val body = StringBuilder()
        zip.getInputStream(docEntry).use { stream ->
            val parser = DocumentParseSupport.newXmlPullParser(stream)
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
                    var fragment = DocumentParseSupport.escapeHtml(runText.toString())
                    if (runBold) fragment = "<strong>$fragment</strong>"
                    if (runItalic) fragment = "<em>$fragment</em>"
                    if (runUnderline) fragment = "<u>$fragment</u>"
                    paragraphHtml.append(fragment)
                    runText.setLength(0)
                }
            }

            while (event != XmlPullParser.END_DOCUMENT) {
                val localName = parser.localNameCompat()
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
                            paragraphStyle = parser.attrValue("val")
                        }
                        "r" -> {
                            inRun = true
                            runBold = false
                            runItalic = false
                            runUnderline = false
                            runText.setLength(0)
                        }
                        "b" -> if (inRun && parser.attrValue("val") != "0" && parser.attrValue("val") != "false") {
                            runBold = true
                        }
                        "i" -> if (inRun && parser.attrValue("val") != "0" && parser.attrValue("val") != "false") {
                            runItalic = true
                        }
                        "u" -> if (inRun && parser.attrValue("val") != "none") {
                            runUnderline = true
                        }
                        "t" -> if (inRun) inText = true
                        "tab" -> if (inRun) runText.append("    ")
                        "br" -> if (inRun) {
                            flushRun()
                            paragraphHtml.append("<br/>")
                        }
                        "blip" -> if (inParagraph) {
                            val target = parser.attrValue("embed")?.let { rels[it] }
                            if (target != null) {
                                store.buildImageTag(DOCX_BASE_URL, target)?.let { paragraphHtml.append(it) }
                            }
                        }
                    }
                    XmlPullParser.TEXT -> if (inText) runText.append(parser.text)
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
        return wrapDocHtml(body.toString(), bgHex, fgHex, borderHex, headerBgHex)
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
}

private object OdtHtmlConverter {
    fun convert(
        store: ZipAssetStore,
        bgHex: String,
        fgHex: String,
        borderHex: String,
        headerBgHex: String
    ): String {
        val zip = store.zipFile
        val contentEntry = zip.getEntry("content.xml") ?: error("Missing content.xml")
        val body = StringBuilder()
        zip.getInputStream(contentEntry).use { stream ->
            val parser = DocumentParseSupport.newXmlPullParser(stream)
            var event = parser.eventType
            var inParagraph = false
            var headingLevel = 0
            var inListItem = false
            var inTable = false
            val paraHtml = StringBuilder()

            while (event != XmlPullParser.END_DOCUMENT) {
                val localName = parser.localNameCompat()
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
                            headingLevel = parser.attrValue("outline-level")?.toIntOrNull()?.coerceIn(1, 4) ?: 2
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
                            val href = parser.attrValue("href")?.removePrefix("./")
                            if (href != null) {
                                store.buildImageTag(DOCX_BASE_URL, href)?.let {
                                    if (inParagraph) paraHtml.append(it) else body.append(it)
                                }
                            }
                        }
                    }
                    XmlPullParser.TEXT -> if (inParagraph) {
                        paraHtml.append(DocumentParseSupport.escapeHtml(parser.text))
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
