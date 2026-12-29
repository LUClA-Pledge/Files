/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.viewer.web

import android.util.Xml
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.io.InputStream
import java.util.Base64
import java.util.zip.ZipFile

/**
 * Zero-dependency lightweight OFD (Open Fixed-layout Document) to HTML/SVG converter.
 * Renders page PhysicalBox, PathObject lines/shapes, ImageObject bitmaps, and TextObject
 * glyphs at exact millimeter coordinates for invoices and official documents.
 */
internal object OfdHtmlConverter {

    fun convert(
        file: File,
        bgHex: String,
        fgHex: String,
        mutedHex: String,
        borderHex: String
    ): String {
        ZipFile(file).use { zip ->
            val ofdXml = readZipEntry(zip, "OFD.xml")
                ?: throw IllegalStateException("OFD.xml not found")
            val docRootPath = parseDocRoot(ofdXml).ifBlank { "Doc_0/Document.xml" }
            val docDir = parentDir(docRootPath)
            val docXml = readZipEntry(zip, docRootPath)
                ?: throw IllegalStateException("$docRootPath not found")
            val docInfo = parseDocumentXml(docXml, docDir)

            val mediaMap = LinkedHashMap<String, String>()
            for (resRel in docInfo.resPaths) {
                val resPath = resolvePath(docDir, resRel)
                val resDir = parentDir(resPath)
                readZipEntry(zip, resPath)?.let { resBytes ->
                    parseMultiMediaRes(resBytes, resDir, mediaMap)
                }
            }

            val templates = LinkedHashMap<String, InputStream>()
            val templateBytesMap = LinkedHashMap<String, ByteArray>()
            for ((tplId, tplRel) in docInfo.templatePages) {
                val tplPath = resolvePath(docDir, tplRel)
                readZipEntry(zip, tplPath)?.let { templateBytesMap[tplId] = it }
            }

            val pagesHtml = StringBuilder()
            val pageCount = docInfo.pagePaths.size
            for ((idx, pageRel) in docInfo.pagePaths.withIndex()) {
                val pagePath = resolvePath(docDir, pageRel)
                val pageBytes = readZipEntry(zip, pagePath) ?: continue
                val pageContent = parsePageXml(pageBytes)
                val box = pageContent.physicalBox ?: docInfo.defaultBox
                val svgBody = StringBuilder()

                for (tplId in pageContent.templateIds) {
                    templateBytesMap[tplId]?.let { tplBytes ->
                        val tplParsed = parsePageXml(tplBytes)
                        svgBody.append(renderLayersToSvg(zip, tplParsed, mediaMap))
                    }
                }
                svgBody.append(renderLayersToSvg(zip, pageContent, mediaMap))

                pagesHtml.append(
                    """
                    <div class="page-label">Page ${idx + 1} / $pageCount</div>
                    <div class="ofd-page">
                      <svg xmlns="http://www.w3.org/2000/svg"
                           viewBox="${box.x} ${box.y} ${box.w} ${box.h}"
                           width="100%"
                           preserveAspectRatio="xMidYMin meet">
                        <rect x="${box.x}" y="${box.y}" width="${box.w}" height="${box.h}" fill="#FFFFFF"/>
                        $svgBody
                      </svg>
                    </div>
                    """.trimIndent()
                )
            }

            if (pagesHtml.isEmpty()) {
                pagesHtml.append("<p style=\"color:$mutedHex\">Empty OFD document.</p>")
            }

            return """
                <!DOCTYPE html>
                <html>
                <head>
                  <meta charset="utf-8"/>
                  <meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=5.0"/>
                  <style>
                    body { margin:0; padding:12px; background:$bgHex; color:$fgHex; font-family:sans-serif; }
                    .page-label { font-size:12px; color:$mutedHex; margin:12px 4px 4px; }
                    .ofd-page { background:#FFFFFF; border:1px solid $borderHex; border-radius:6px; overflow:hidden; box-shadow:0 2px 6px rgba(0,0,0,0.08); }
                    svg { display:block; }
                  </style>
                </head>
                <body>$pagesHtml</body>
                </html>
            """.trimIndent()
        }
    }

    private data class Box(val x: Float, val y: Float, val w: Float, val h: Float)

    private data class DocumentInfo(
        val defaultBox: Box,
        val resPaths: List<String>,
        val templatePages: Map<String, String>,
        val pagePaths: List<String>
    )

    private sealed interface OfdObject {
        val boundary: Box
        val ctm: FloatArray?
    }

    private data class TextRun(
        val x: Float,
        val y: Float,
        val deltaX: List<Float>,
        val text: String
    )

    private data class OfdText(
        override val boundary: Box,
        override val ctm: FloatArray?,
        val fontSize: Float,
        val fillColor: String,
        val runs: List<TextRun>
    ) : OfdObject

    private data class OfdPath(
        override val boundary: Box,
        override val ctm: FloatArray?,
        val strokeColor: String?,
        val fillColor: String?,
        val lineWidth: Float,
        val data: String
    ) : OfdObject

    private data class OfdImage(
        override val boundary: Box,
        override val ctm: FloatArray?,
        val resourceId: String
    ) : OfdObject

    private data class PageContent(
        val physicalBox: Box?,
        val templateIds: List<String>,
        val objects: List<OfdObject>
    )

    private fun parseDocRoot(ofdBytes: ByteArray): String {
        val parser = newParser(ofdBytes)
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG && localName(parser) == "DocRoot") {
                return parser.nextText().trim()
            }
            event = parser.next()
        }
        return ""
    }

    private fun parseDocumentXml(docBytes: ByteArray, docDir: String): DocumentInfo {
        val parser = newParser(docBytes)
        var defaultBox = Box(0f, 0f, 210f, 297f)
        val resPaths = mutableListOf<String>()
        val templates = LinkedHashMap<String, String>()
        val pages = mutableListOf<String>()

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG) {
                when (localName(parser)) {
                    "PhysicalBox" -> parseBox(parser.nextText())?.let { defaultBox = it }
                    "PublicRes", "DocumentRes" -> {
                        val rel = parser.nextText().trim()
                        if (rel.isNotEmpty()) resPaths += rel
                    }
                    "TemplatePage" -> {
                        val id = parser.getAttributeValue(null, "ID").orEmpty()
                        val loc = parser.getAttributeValue(null, "BaseLoc").orEmpty()
                        if (id.isNotEmpty() && loc.isNotEmpty()) templates[id] = loc
                    }
                    "Page" -> {
                        val loc = parser.getAttributeValue(null, "BaseLoc").orEmpty()
                        if (loc.isNotEmpty()) pages += loc
                    }
                }
            }
            event = parser.next()
        }
        return DocumentInfo(defaultBox, resPaths, templates, pages)
    }

    private fun parseMultiMediaRes(
        resBytes: ByteArray,
        resDir: String,
        out: MutableMap<String, String>
    ) {
        val parser = newParser(resBytes)
        var baseLocPrefix = ""
        var currentId = ""
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG) {
                when (localName(parser)) {
                    "Res" -> baseLocPrefix = parser.getAttributeValue(null, "BaseLoc").orEmpty()
                    "MultiMedia" -> currentId = parser.getAttributeValue(null, "ID").orEmpty()
                    "MediaFile" -> if (currentId.isNotEmpty()) {
                        val fileRel = parser.nextText().trim()
                        val joined = if (baseLocPrefix.isNotEmpty()) "$baseLocPrefix/$fileRel" else fileRel
                        out[currentId] = resolvePath(resDir, joined)
                    }
                }
            } else if (event == XmlPullParser.END_TAG && localName(parser) == "MultiMedia") {
                currentId = ""
            }
            event = parser.next()
        }
    }

    private fun parsePageXml(pageBytes: ByteArray): PageContent {
        val parser = newParser(pageBytes)
        var physicalBox: Box? = null
        val templateIds = mutableListOf<String>()
        val objects = mutableListOf<OfdObject>()

        var currentObjKind = ""
        var currentBoundary = Box(0f, 0f, 0f, 0f)
        var currentCtm: FloatArray? = null
        var currentSize = 3.5f
        var currentFill: String? = null
        var currentStroke: String? = null
        var currentLineWidth = 0.35f
        var currentAbbrev = ""
        var currentResId = ""
        var currentRuns = mutableListOf<TextRun>()

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG) {
                when (localName(parser)) {
                    "PhysicalBox" -> parseBox(parser.nextText())?.let { physicalBox = it }
                    "Template" -> parser.getAttributeValue(null, "TemplateID")?.takeIf { it.isNotEmpty() }
                        ?.let { templateIds += it }
                    "TextObject" -> {
                        currentObjKind = "Text"
                        currentBoundary = parseBox(parser.getAttributeValue(null, "Boundary")) ?: Box(0f, 0f, 0f, 0f)
                        currentCtm = parseCtm(parser.getAttributeValue(null, "CTM"))
                        currentSize = parser.getAttributeValue(null, "Size")?.toFloatOrNull() ?: 3.5f
                        currentFill = "#111111"
                        currentRuns = mutableListOf()
                    }
                    "PathObject" -> {
                        currentObjKind = "Path"
                        currentBoundary = parseBox(parser.getAttributeValue(null, "Boundary")) ?: Box(0f, 0f, 0f, 0f)
                        currentCtm = parseCtm(parser.getAttributeValue(null, "CTM"))
                        currentStroke = if (parser.getAttributeValue(null, "Stroke") == "false") null else "#111111"
                        currentFill = if (parser.getAttributeValue(null, "Fill") == "true") "#111111" else null
                        currentLineWidth = parser.getAttributeValue(null, "LineWidth")?.toFloatOrNull() ?: 0.35f
                        currentAbbrev = ""
                    }
                    "ImageObject" -> {
                        currentObjKind = "Image"
                        currentBoundary = parseBox(parser.getAttributeValue(null, "Boundary")) ?: Box(0f, 0f, 0f, 0f)
                        currentCtm = parseCtm(parser.getAttributeValue(null, "CTM"))
                        currentResId = parser.getAttributeValue(null, "ResourceID").orEmpty()
                    }
                    "FillColor" -> parseOfdColor(parser.getAttributeValue(null, "Value"))?.let { currentFill = it }
                    "StrokeColor" -> parseOfdColor(parser.getAttributeValue(null, "Value"))?.let { currentStroke = it }
                    "AbbreviatedData" -> currentAbbrev = parser.nextText().trim()
                    "TextCode" -> if (currentObjKind == "Text") {
                        val x = parser.getAttributeValue(null, "X")?.toFloatOrNull() ?: 0f
                        val y = parser.getAttributeValue(null, "Y")?.toFloatOrNull() ?: 0f
                        val dx = parseDeltaList(parser.getAttributeValue(null, "DeltaX"))
                        val txt = parser.nextText()
                        currentRuns += TextRun(x, y, dx, txt)
                    }
                }
            } else if (event == XmlPullParser.END_TAG) {
                when (localName(parser)) {
                    "TextObject" -> if (currentObjKind == "Text") {
                        objects += OfdText(currentBoundary, currentCtm, currentSize, currentFill ?: "#111111", currentRuns)
                        currentObjKind = ""
                    }
                    "PathObject" -> if (currentObjKind == "Path") {
                        if (currentAbbrev.isNotEmpty()) {
                            objects += OfdPath(
                                currentBoundary,
                                currentCtm,
                                currentStroke,
                                currentFill,
                                currentLineWidth,
                                abbrevToSvgPath(currentAbbrev)
                            )
                        }
                        currentObjKind = ""
                    }
                    "ImageObject" -> if (currentObjKind == "Image") {
                        if (currentResId.isNotEmpty()) {
                            objects += OfdImage(currentBoundary, currentCtm, currentResId)
                        }
                        currentObjKind = ""
                    }
                }
            }
            event = parser.next()
        }
        return PageContent(physicalBox, templateIds, objects)
    }

    private fun renderLayersToSvg(
        zip: ZipFile,
        page: PageContent,
        mediaMap: Map<String, String>
    ): String {
        val sb = StringBuilder()
        for (obj in page.objects) {
            val tx = obj.boundary.x
            val ty = obj.boundary.y
            val transform = if (obj.ctm != null) {
                val m = obj.ctm!!
                "translate($tx $ty) matrix(${m[0]} ${m[1]} ${m[2]} ${m[3]} ${m[4]} ${m[5]})"
            } else {
                "translate($tx $ty)"
            }
            when (obj) {
                is OfdPath -> {
                    val strokeAttr = obj.strokeColor ?: "none"
                    val fillAttr = obj.fillColor ?: "none"
                    sb.append(
                        "<path transform=\"$transform\" d=\"${escAttr(obj.data)}\" " +
                            "stroke=\"$strokeAttr\" stroke-width=\"${obj.lineWidth}\" fill=\"$fillAttr\"/>"
                    )
                }
                is OfdImage -> {
                    val path = mediaMap[obj.resourceId] ?: continue
                    val bytes = readZipEntry(zip, path) ?: continue
                    val mime = guessImageMime(path)
                    val b64 = Base64.getEncoder().encodeToString(bytes)
                    val w = if (obj.ctm != null) 1f else obj.boundary.w
                    val h = if (obj.ctm != null) 1f else obj.boundary.h
                    sb.append(
                        "<image transform=\"$transform\" width=\"$w\" height=\"$h\" " +
                            "preserveAspectRatio=\"none\" href=\"data:$mime;base64,$b64\"/>"
                    )
                }
                is OfdText -> {
                    sb.append("<g transform=\"$transform\" fill=\"${obj.fillColor}\" font-size=\"${obj.fontSize}\">")
                    for (run in obj.runs) {
                        if (run.deltaX.isNotEmpty() && run.text.length > 1) {
                            var cx = run.x
                            for (i in run.text.indices) {
                                val ch = escHtml(run.text[i].toString())
                                sb.append("<text x=\"$cx\" y=\"${run.y}\">$ch</text>")
                                val step = if (i < run.deltaX.size) run.deltaX[i] else obj.fontSize * 0.5f
                                cx += step
                            }
                        } else {
                            sb.append("<text x=\"${run.x}\" y=\"${run.y}\">${escHtml(run.text)}</text>")
                        }
                    }
                    sb.append("</g>")
                }
            }
        }
        return sb.toString()
    }

    private fun abbrevToSvgPath(abbrev: String): String {
        val tokens = abbrev.trim().split(Regex("\\s+"))
        val sb = StringBuilder()
        var i = 0
        while (i < tokens.size) {
            when (tokens[i]) {
                "S", "M" -> {
                    if (i + 2 < tokens.size) {
                        sb.append("M${tokens[i + 1]} ${tokens[i + 2]} ")
                        i += 3
                    } else i++
                }
                "L" -> {
                    if (i + 2 < tokens.size) {
                        sb.append("L${tokens[i + 1]} ${tokens[i + 2]} ")
                        i += 3
                    } else i++
                }
                "Q" -> {
                    if (i + 4 < tokens.size) {
                        sb.append("Q${tokens[i + 1]} ${tokens[i + 2]} ${tokens[i + 3]} ${tokens[i + 4]} ")
                        i += 5
                    } else i++
                }
                "B" -> {
                    if (i + 6 < tokens.size) {
                        sb.append(
                            "C${tokens[i + 1]} ${tokens[i + 2]} ${tokens[i + 3]} ${tokens[i + 4]} " +
                                "${tokens[i + 5]} ${tokens[i + 6]} "
                        )
                        i += 7
                    } else i++
                }
                "C" -> {
                    sb.append("Z ")
                    i++
                }
                else -> i++
            }
        }
        return sb.toString().trim()
    }

    private fun parseDeltaList(raw: String?): List<Float> {
        if (raw.isNullOrBlank()) return emptyList()
        val tokens = raw.trim().split(Regex("\\s+"))
        val out = mutableListOf<Float>()
        var i = 0
        while (i < tokens.size) {
            if (tokens[i] == "g" && i + 2 < tokens.size) {
                val count = tokens[i + 1].toIntOrNull() ?: 0
                val v = tokens[i + 2].toFloatOrNull() ?: 0f
                repeat(count.coerceAtMost(500)) { out += v }
                i += 3
            } else {
                tokens[i].toFloatOrNull()?.let { out += it }
                i++
            }
        }
        return out
    }

    private fun parseBox(raw: String?): Box? {
        val parts = raw?.trim()?.split(Regex("\\s+")) ?: return null
        if (parts.size < 4) return null
        val x = parts[0].toFloatOrNull() ?: return null
        val y = parts[1].toFloatOrNull() ?: return null
        val w = parts[2].toFloatOrNull() ?: return null
        val h = parts[3].toFloatOrNull() ?: return null
        return Box(x, y, w, h)
    }

    private fun parseCtm(raw: String?): FloatArray? {
        val parts = raw?.trim()?.split(Regex("\\s+")) ?: return null
        if (parts.size < 6) return null
        return FloatArray(6) { parts[it].toFloatOrNull() ?: 0f }
    }

    private fun parseOfdColor(raw: String?): String? {
        val parts = raw?.trim()?.split(Regex("\\s+")) ?: return null
        if (parts.size < 3) return null
        val r = parts[0].toIntOrNull()?.coerceIn(0, 255) ?: return null
        val g = parts[1].toIntOrNull()?.coerceIn(0, 255) ?: return null
        val b = parts[2].toIntOrNull()?.coerceIn(0, 255) ?: return null
        return "#%02X%02X%02X".format(r, g, b)
    }

    private fun guessImageMime(path: String): String = when (path.substringAfterLast('.').lowercase()) {
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "gif" -> "image/gif"
        "webp" -> "image/webp"
        else -> "image/png"
    }

    private fun newParser(bytes: ByteArray): XmlPullParser =
        Xml.newPullParser().apply {
            setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
            setInput(bytes.inputStream(), "UTF-8")
        }

    private fun localName(parser: XmlPullParser): String =
        parser.name?.substringAfter(':') ?: ""

    private fun parentDir(path: String): String {
        val idx = path.lastIndexOf('/')
        return if (idx >= 0) path.substring(0, idx) else ""
    }

    private fun resolvePath(baseDir: String, rel: String): String {
        val clean = rel.trimStart('/')
        return if (baseDir.isEmpty() || clean.startsWith("$baseDir/")) clean else "$baseDir/$clean"
    }

    private fun readZipEntry(zip: ZipFile, path: String): ByteArray? {
        val clean = path.trimStart('/')
        val entry = zip.getEntry(clean) ?: return null
        return zip.getInputStream(entry).use { it.readBytes() }
    }
}

/**
 * Zero-dependency XMind (.xmind) mind-map to collapsible HTML outline converter.
 * Supports both XMind Zen/2020+ (`content.json`) and XMind 8 (`content.xml`).
 */
internal object XmindHtmlConverter {

    fun convert(
        file: File,
        bgHex: String,
        fgHex: String,
        mutedHex: String,
        accentHex: String,
        borderHex: String
    ): String {
        ZipFile(file).use { zip ->
            val thumbHtml = zip.getEntry("Thumbnails/thumbnail.png")?.let { entry ->
                val b64 = Base64.getEncoder().encodeToString(
                    zip.getInputStream(entry).use { it.readBytes() }
                )
                """
                <details style="margin-bottom:16px;">
                  <summary style="cursor:pointer;color:$accentHex;font-weight:600;">Preview Image</summary>
                  <img src="data:image/png;base64,$b64" style="max-width:100%;margin-top:8px;border-radius:8px;border:1px solid $borderHex;"/>
                </details>
                """.trimIndent()
            }.orEmpty()

            val bodyHtml = zip.getEntry("content.json")?.let { entry ->
                val jsonText = zip.getInputStream(entry).bufferedReader(Charsets.UTF_8).readText()
                renderJsonSheets(jsonText, mutedHex, borderHex)
            } ?: zip.getEntry("content.xml")?.let { entry ->
                val xmlBytes = zip.getInputStream(entry).use { it.readBytes() }
                renderXmlWorkbook(xmlBytes, mutedHex, borderHex)
            } ?: "<p style=\"color:$mutedHex\">Unsupported or empty XMind workbook.</p>"

            return """
                <!DOCTYPE html>
                <html>
                <head>
                  <meta charset="utf-8"/>
                  <meta name="viewport" content="width=device-width, initial-scale=1.0"/>
                  <style>
                    body { margin:0; padding:16px; background:$bgHex; color:$fgHex; font-family:sans-serif; line-height:1.5; }
                    h2 { margin:16px 0 8px; font-size:18px; color:$accentHex; border-bottom:1px solid $borderHex; padding-bottom:4px; }
                    details { margin:4px 0 4px 14px; }
                    summary { cursor:pointer; font-weight:500; }
                    .leaf { margin:4px 0 4px 28px; }
                    .note { font-size:13px; color:$mutedHex; margin:2px 0 6px 18px; white-space:pre-wrap; }
                    .badge { display:inline-block; font-size:11px; padding:1px 6px; border-radius:4px; border:1px solid $borderHex; color:$mutedHex; margin-left:6px; }
                  </style>
                </head>
                <body>
                  $thumbHtml
                  $bodyHtml
                </body>
                </html>
            """.trimIndent()
        }
    }

    private fun renderJsonSheets(jsonText: String, mutedHex: String, borderHex: String): String {
        val sheets = JSONArray(jsonText)
        val sb = StringBuilder()
        for (i in 0 until sheets.length()) {
            val sheet = sheets.optJSONObject(i) ?: continue
            val sheetTitle = sheet.optString("title").ifBlank { "Sheet ${i + 1}" }
            sb.append("<h2>${escHtml(sheetTitle)}</h2>")
            sheet.optJSONObject("rootTopic")?.let { root ->
                sb.append(renderJsonTopic(root, 0))
            }
        }
        return sb.toString()
    }

    private fun renderJsonTopic(topic: JSONObject, depth: Int): String {
        val title = topic.optString("title").ifBlank { "(Untitled)" }
        val note = topic.optJSONObject("notes")?.optJSONObject("plain")?.optString("content").orEmpty()
        val labels = topic.optJSONArray("labels")
        val labelBadges = buildString {
            if (labels != null) {
                for (i in 0 until labels.length()) {
                    append("<span class=\"badge\">${escHtml(labels.optString(i))}</span>")
                }
            }
        }
        val childrenObj = topic.optJSONObject("children")
        val attached = childrenObj?.optJSONArray("attached")
        val detached = childrenObj?.optJSONArray("detached")
        val hasChildren = (attached != null && attached.length() > 0) ||
            (detached != null && detached.length() > 0)

        val sb = StringBuilder()
        if (hasChildren) {
            val openAttr = if (depth < 2) " open" else ""
            sb.append("<details$openAttr><summary>${escHtml(title)}$labelBadges</summary>")
            if (note.isNotBlank()) sb.append("<div class=\"note\">${escHtml(note)}</div>")
            if (attached != null) {
                for (i in 0 until attached.length()) {
                    attached.optJSONObject(i)?.let { sb.append(renderJsonTopic(it, depth + 1)) }
                }
            }
            if (detached != null) {
                for (i in 0 until detached.length()) {
                    detached.optJSONObject(i)?.let { sb.append(renderJsonTopic(it, depth + 1)) }
                }
            }
            sb.append("</details>")
        } else {
            sb.append("<div class=\"leaf\">• ${escHtml(title)}$labelBadges</div>")
            if (note.isNotBlank()) sb.append("<div class=\"note\">${escHtml(note)}</div>")
        }
        return sb.toString()
    }

    private fun renderXmlWorkbook(xmlBytes: ByteArray, mutedHex: String, borderHex: String): String {
        val parser = Xml.newPullParser().apply {
            setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
            setInput(xmlBytes.inputStream(), "UTF-8")
        }
        val sb = StringBuilder()
        var depth = 0
        var inTitle = false
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    val name = parser.name?.substringAfter(':') ?: ""
                    when (name) {
                        "topic" -> depth++
                        "title" -> inTitle = true
                    }
                }
                XmlPullParser.TEXT -> if (inTitle) {
                    val text = parser.text?.trim().orEmpty()
                    if (text.isNotEmpty()) {
                        val indent = ((depth - 1).coerceAtLeast(0)) * 16
                        val tag = if (depth <= 1) "h2" else "div"
                        sb.append("<$tag style=\"margin-left:${indent}px;\">${escHtml(text)}</$tag>")
                    }
                }
                XmlPullParser.END_TAG -> {
                    val name = parser.name?.substringAfter(':') ?: ""
                    when (name) {
                        "title" -> inTitle = false
                        "topic" -> depth = (depth - 1).coerceAtLeast(0)
                    }
                }
            }
            event = parser.next()
        }
        return sb.toString()
    }
}

private fun escHtml(s: String): String = s
    .replace("&", "&amp;")
    .replace("<", "&lt;")
    .replace(">", "&gt;")
    .replace("\"", "&quot;")

private fun escAttr(s: String): String = escHtml(s)
