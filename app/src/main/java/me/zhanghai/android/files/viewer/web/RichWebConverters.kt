/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.viewer.web

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets

internal data class WebThemePalette(
    val bgHex: String,
    val fgHex: String,
    val mutedHex: String,
    val accentHex: String,
    val codeBgHex: String,
    val borderHex: String
)

/**
 * Pure-Kotlin MIME email (.eml) parser supporting RFC 2047 encoded headers, nested multipart
 * structures, Base64 / Quoted-Printable decoding, cid: inline images, and attachment listings.
 */
internal object EmlRenderer {
    fun toHtmlDocument(bytes: ByteArray, p: WebThemePalette): String {
        val raw = String(bytes, Charsets.ISO_8859_1)
        val root = MimeParser.parseEntity(raw)
        val subject = MimeParser.decodeHeaderValue(root.header("subject").orEmpty()).ifBlank { "(No subject)" }
        val from = MimeParser.decodeHeaderValue(root.header("from").orEmpty())
        val to = MimeParser.decodeHeaderValue(root.header("to").orEmpty())
        val cc = MimeParser.decodeHeaderValue(root.header("cc").orEmpty())
        val date = root.header("date").orEmpty()

        val htmlParts = ArrayList<String>()
        val textParts = ArrayList<String>()
        val inlineCids = HashMap<String, String>()
        val attachments = ArrayList<String>()

        fun collect(entity: MimeEntity) {
            val contentType = entity.mediaType
            val disposition = entity.header("content-disposition").orEmpty().lowercase()
            val filename = MimeParser.extractFilename(entity)
            val cid = entity.header("content-id")?.trim()?.removePrefix("<")?.removeSuffix(">")

            if (contentType.startsWith("multipart/")) {
                entity.children.forEach(::collect)
                return
            }
            val decodedBytes = entity.decodeBodyBytes()
            if (cid != null && contentType.startsWith("image/") && decodedBytes.size <= 2 * 1024 * 1024) {
                val b64 = Base64.encodeToString(decodedBytes, Base64.NO_WRAP)
                inlineCids[cid] = "data:$contentType;base64,$b64"
            }
            if (disposition.startsWith("attachment") || (filename != null && !contentType.startsWith("text/"))) {
                val label = filename ?: contentType
                attachments += "$label (${formatBytesShort(decodedBytes.size)})"
                return
            }
            when (contentType) {
                "text/html" -> htmlParts += String(decodedBytes, entity.charset)
                "text/plain" -> textParts += String(decodedBytes, entity.charset)
            }
        }
        collect(root)

        var bodyContent = if (htmlParts.isNotEmpty()) {
            htmlParts.joinToString("<hr/>")
        } else if (textParts.isNotEmpty()) {
            "<pre class=\"plain\">${escapeHtml(textParts.joinToString("\n\n"))}</pre>"
        } else {
            "<p class=\"muted\">(Empty message body)</p>"
        }

        for ((cid, dataUri) in inlineCids) {
            bodyContent = bodyContent.replace("cid:$cid", dataUri, ignoreCase = true)
        }

        val metaRows = StringBuilder()
        if (from.isNotEmpty()) metaRows.append("<div><span>From</span>").append(escapeHtml(from)).append("</div>")
        if (to.isNotEmpty()) metaRows.append("<div><span>To</span>").append(escapeHtml(to)).append("</div>")
        if (cc.isNotEmpty()) metaRows.append("<div><span>Cc</span>").append(escapeHtml(cc)).append("</div>")
        if (date.isNotEmpty()) metaRows.append("<div><span>Date</span>").append(escapeHtml(date)).append("</div>")
        if (attachments.isNotEmpty()) {
            metaRows.append("<div><span>Attachments</span>")
                .append(attachments.joinToString(" · ") { escapeHtml(it) })
                .append("</div>")
        }

        return """
            <!DOCTYPE html>
            <html>
            <head>
            <meta charset="utf-8"/>
            <meta name="viewport" content="width=device-width, initial-scale=1.0"/>
            <style>
            body { background: ${p.bgHex}; color: ${p.fgHex}; font-family: -apple-system, Roboto, sans-serif;
                   line-height: 1.6; padding: 76px 14px 32px 14px; margin: 0; font-size: 15px; word-wrap: break-word; }
            .mail-header { background: ${p.codeBgHex}; border: 1px solid ${p.borderHex}; border-radius: 10px;
                           padding: 12px 14px; margin-bottom: 16px; }
            .mail-subject { font-size: 18px; font-weight: 600; margin: 0 0 8px 0; line-height: 1.35; }
            .mail-meta { font-size: 13px; color: ${p.mutedHex}; display: flex; flex-direction: column; gap: 4px; }
            .mail-meta span { display: inline-block; min-width: 78px; font-weight: 600; color: ${p.fgHex}; }
            .mail-body img { max-width: 100%; height: auto; }
            pre.plain { white-space: pre-wrap; font-family: inherit; margin: 0; }
            a { color: ${p.accentHex}; }
            .muted { color: ${p.mutedHex}; }
            </style>
            </head>
            <body>
            <div class="mail-header">
              <div class="mail-subject">${escapeHtml(subject)}</div>
              <div class="mail-meta">$metaRows</div>
            </div>
            <div class="mail-body">$bodyContent</div>
            </body>
            </html>
        """.trimIndent()
    }
}

/**
 * Pure-Kotlin MHTML (.mht / .mhtml) web-archive renderer that extracts the root HTML part and
 * inlines bundled Content-Location / Content-ID resources as data URIs for offline viewing.
 */
internal object MhtmlRenderer {
    fun toHtmlDocument(bytes: ByteArray, p: WebThemePalette): String {
        val raw = String(bytes, Charsets.ISO_8859_1)
        val root = MimeParser.parseEntity(raw)
        var mainHtml: String? = null
        val resources = LinkedHashMap<String, String>()

        fun collect(entity: MimeEntity) {
            val mediaType = entity.mediaType
            if (mediaType.startsWith("multipart/")) {
                entity.children.forEach(::collect)
                return
            }
            val decoded = entity.decodeBodyBytes()
            if (mainHtml == null && (mediaType == "text/html" || mediaType == "application/xhtml+xml")) {
                mainHtml = String(decoded, entity.charset)
                return
            }
            if (decoded.size <= 2 * 1024 * 1024) {
                val b64 = Base64.encodeToString(decoded, Base64.NO_WRAP)
                val dataUri = "data:$mediaType;base64,$b64"
                entity.header("content-location")?.trim()?.takeIf { it.isNotEmpty() }?.let { loc ->
                    resources[loc] = dataUri
                }
                entity.header("content-id")?.trim()?.removePrefix("<")?.removeSuffix(">")
                    ?.takeIf { it.isNotEmpty() }?.let { cid ->
                        resources["cid:$cid"] = dataUri
                    }
            }
        }
        collect(root)

        var html = mainHtml ?: return """
            <!DOCTYPE html><html><head><meta charset="utf-8"/></head>
            <body style="background:${p.bgHex};color:${p.fgHex};padding:76px 16px;font-family:sans-serif;">
            <p>No HTML document found in this MHTML archive.</p></body></html>
        """.trimIndent()

        for ((key, dataUri) in resources) {
            html = html.replace(key, dataUri)
        }
        val topSpaceCss = "<style>html,body{scroll-padding-top:72px;}body{padding-top:72px !important;}</style>"
        val headEnd = html.indexOf("</head>", ignoreCase = true)
        return if (headEnd >= 0) {
            html.substring(0, headEnd) + topSpaceCss + html.substring(headEnd)
        } else {
            topSpaceCss + html
        }
    }
}

/**
 * Pure-Kotlin Jupyter Notebook (.ipynb) renderer displaying Markdown cells, code cells with
 * execution counts, text/stream outputs, error tracebacks, and inline Base64 plots (PNG/JPEG/SVG).
 */
internal object IpynbRenderer {
    fun toHtmlDocument(jsonText: String, p: WebThemePalette): String {
        val root = JSONObject(jsonText)
        val cells = root.optJSONArray("cells") ?: JSONArray()
        val kernelName = root.optJSONObject("metadata")
            ?.optJSONObject("kernelspec")
            ?.optString("display_name")
            .orEmpty()

        val body = StringBuilder()
        if (kernelName.isNotEmpty()) {
            body.append("<div class=\"kernel-badge\">").append(escapeHtml(kernelName)).append("</div>\n")
        }

        for (i in 0 until cells.length()) {
            val cell = cells.optJSONObject(i) ?: continue
            val cellType = cell.optString("cell_type")
            val source = joinJsonLines(cell.opt("source"))
            when (cellType) {
                "markdown" -> {
                    body.append("<div class=\"cell md-cell\">")
                    body.append(MarkdownRenderer.renderBody(source))
                    body.append("</div>\n")
                }
                "raw" -> {
                    body.append("<div class=\"cell code-cell\"><pre class=\"code-src\">")
                    body.append(escapeHtml(source))
                    body.append("</pre></div>\n")
                }
                "code" -> {
                    val execCount = if (cell.isNull("execution_count")) " " else cell.opt("execution_count").toString()
                    body.append("<div class=\"cell code-cell\">")
                    body.append("<div class=\"prompt\">In [").append(escapeHtml(execCount)).append("]:</div>")
                    body.append("<pre class=\"code-src\"><code>").append(escapeHtml(source)).append("</code></pre>")
                    val outputs = cell.optJSONArray("outputs")
                    if (outputs != null && outputs.length() > 0) {
                        val outHtml = renderOutputs(outputs)
                        if (outHtml.isNotBlank()) {
                            body.append("<div class=\"outputs\">").append(outHtml).append("</div>")
                        }
                    }
                    body.append("</div>\n")
                }
            }
        }

        return """
            <!DOCTYPE html>
            <html>
            <head>
            <meta charset="utf-8"/>
            <meta name="viewport" content="width=device-width, initial-scale=1.0"/>
            <style>
            * { box-sizing: border-box; }
            body { background: ${p.bgHex}; color: ${p.fgHex}; font-family: -apple-system, Roboto, sans-serif;
                   line-height: 1.6; padding: 76px 12px 32px 12px; margin: 0; font-size: 14.5px; word-wrap: break-word; }
            .kernel-badge { display: inline-block; font-size: 12px; color: ${p.accentHex};
                            background: ${p.codeBgHex}; border: 1px solid ${p.borderHex};
                            padding: 3px 10px; border-radius: 12px; margin-bottom: 12px; }
            .cell { margin-bottom: 14px; }
            .md-cell { padding: 2px 4px; }
            .code-cell { border: 1px solid ${p.borderHex}; border-radius: 10px; overflow: hidden; }
            .prompt { font-family: monospace; font-size: 12px; color: ${p.accentHex};
                      background: ${p.codeBgHex}; padding: 6px 12px 2px 12px; }
            pre.code-src { background: ${p.codeBgHex}; margin: 0; padding: 8px 12px 12px 12px;
                           overflow-x: auto; font-family: monospace; font-size: 13px; line-height: 1.5; }
            .outputs { border-top: 1px solid ${p.borderHex}; padding: 10px 12px; background: ${p.bgHex}; }
            pre.out-text { margin: 4px 0; white-space: pre-wrap; font-family: monospace; font-size: 12.5px; }
            pre.out-err { margin: 4px 0; white-space: pre-wrap; font-family: monospace; font-size: 12.5px; color: #D93025; }
            .outputs img { max-width: 100%; height: auto; display: block; margin: 8px 0; border-radius: 4px; }
            table { border-collapse: collapse; width: 100%; margin: 8px 0; display: block; overflow-x: auto; }
            th, td { border: 1px solid ${p.borderHex}; padding: 5px 8px; text-align: left; }
            th { background: ${p.codeBgHex}; }
            code { background: ${p.codeBgHex}; padding: 2px 4px; border-radius: 4px; font-family: monospace; font-size: 0.9em; }
            pre code { background: none; padding: 0; }
            a { color: ${p.accentHex}; text-decoration: none; }
            </style>
            </head>
            <body>$body</body>
            </html>
        """.trimIndent()
    }

    private fun renderOutputs(outputs: JSONArray): String {
        val sb = StringBuilder()
        for (i in 0 until outputs.length()) {
            val out = outputs.optJSONObject(i) ?: continue
            when (out.optString("output_type")) {
                "stream" -> {
                    val text = joinJsonLines(out.opt("text"))
                    val cls = if (out.optString("name") == "stderr") "out-err" else "out-text"
                    sb.append("<pre class=\"$cls\">").append(escapeHtml(text)).append("</pre>")
                }
                "error" -> {
                    val tb = out.optJSONArray("traceback")
                    val raw = if (tb != null) {
                        (0 until tb.length()).joinToString("\n") { stripAnsi(tb.optString(it)) }
                    } else {
                        "${out.optString("ename")}: ${out.optString("evalue")}"
                    }
                    sb.append("<pre class=\"out-err\">").append(escapeHtml(raw)).append("</pre>")
                }
                "display_data", "execute_result" -> {
                    val data = out.optJSONObject("data") ?: continue
                    val png = joinJsonLines(data.opt("image/png")).replace("\n", "")
                    val jpg = joinJsonLines(data.opt("image/jpeg")).replace("\n", "")
                    val svg = joinJsonLines(data.opt("image/svg+xml"))
                    val html = joinJsonLines(data.opt("text/html"))
                    val plain = joinJsonLines(data.opt("text/plain"))
                    when {
                        png.isNotBlank() -> sb.append("<img src=\"data:image/png;base64,$png\"/>")
                        jpg.isNotBlank() -> sb.append("<img src=\"data:image/jpeg;base64,$jpg\"/>")
                        svg.isNotBlank() -> sb.append("<div>").append(svg).append("</div>")
                        html.isNotBlank() -> sb.append("<div>").append(html).append("</div>")
                        plain.isNotBlank() -> sb.append("<pre class=\"out-text\">").append(escapeHtml(plain)).append("</pre>")
                    }
                }
            }
        }
        return sb.toString()
    }

    private fun joinJsonLines(value: Any?): String = when (value) {
        is JSONArray -> buildString {
            for (i in 0 until value.length()) append(value.optString(i))
        }
        is String -> value
        else -> ""
    }

    private fun stripAnsi(text: String): String =
        text.replace(Regex("\u001B\\[[;\\d]*m"), "")
}

internal data class MimeEntity(
    val headers: Map<String, String>,
    val rawBody: String,
    val children: List<MimeEntity>
) {
    fun header(name: String): String? = headers[name.lowercase()]

    val mediaType: String
        get() = header("content-type")?.substringBefore(';')?.trim()?.lowercase()
            ?.takeIf { it.isNotEmpty() } ?: "text/plain"

    val charset: Charset
        get() {
            val ct = header("content-type").orEmpty()
            val match = Regex("charset\\s*=\\s*\"?([^;\"\\s]+)\"?", RegexOption.IGNORE_CASE).find(ct)
            val name = match?.groupValues?.get(1)?.trim() ?: return StandardCharsets.UTF_8
            return runCatching { Charset.forName(name) }.getOrElse { StandardCharsets.UTF_8 }
        }

    fun decodeBodyBytes(): ByteArray {
        val encoding = header("content-transfer-encoding")?.trim()?.lowercase().orEmpty()
        return when (encoding) {
            "base64" -> runCatching {
                Base64.decode(rawBody.replace(Regex("\\s+"), ""), Base64.DEFAULT)
            }.getOrElse { rawBody.toByteArray(Charsets.ISO_8859_1) }
            "quoted-printable" -> MimeParser.decodeQuotedPrintable(rawBody)
            else -> rawBody.toByteArray(Charsets.ISO_8859_1)
        }
    }
}

internal object MimeParser {
    fun parseEntity(raw: String): MimeEntity {
        val normalized = raw.replace("\r\n", "\n")
        val splitIdx = normalized.indexOf("\n\n")
        val headerBlock = if (splitIdx >= 0) normalized.substring(0, splitIdx) else normalized
        val bodyBlock = if (splitIdx >= 0) normalized.substring(splitIdx + 2) else ""

        val headers = LinkedHashMap<String, String>()
        var lastKey: String? = null
        for (line in headerBlock.split('\n')) {
            if ((line.startsWith(" ") || line.startsWith("\t")) && lastKey != null) {
                headers[lastKey] = headers[lastKey].orEmpty() + " " + line.trim()
            } else {
                val colon = line.indexOf(':')
                if (colon > 0) {
                    val key = line.substring(0, colon).trim().lowercase()
                    val value = line.substring(colon + 1).trim()
                    headers[key] = value
                    lastKey = key
                }
            }
        }

        val contentType = headers["content-type"].orEmpty()
        val children = if (contentType.lowercase().startsWith("multipart/")) {
            val boundary = extractParam(contentType, "boundary")
            if (!boundary.isNullOrEmpty()) {
                splitMultipart(bodyBlock, boundary).map(::parseEntity)
            } else {
                emptyList()
            }
        } else {
            emptyList()
        }
        return MimeEntity(headers, bodyBlock, children)
    }

    private fun splitMultipart(body: String, boundary: String): List<String> {
        val delimiter = "--$boundary"
        val endDelimiter = "--$boundary--"
        val parts = ArrayList<String>()
        var current: StringBuilder? = null
        for (line in body.split('\n')) {
            val trimmed = line.trimEnd()
            if (trimmed == endDelimiter) {
                current?.let { parts += it.toString().trimStart('\n') }
                break
            }
            if (trimmed == delimiter) {
                current?.let { parts += it.toString().trimStart('\n') }
                current = StringBuilder()
            } else {
                current?.append(line)?.append('\n')
            }
        }
        return parts
    }

    fun extractFilename(entity: MimeEntity): String? {
        val disp = entity.header("content-disposition").orEmpty()
        val ct = entity.header("content-type").orEmpty()
        val raw = extractParam(disp, "filename") ?: extractParam(ct, "name") ?: return null
        return decodeHeaderValue(raw).takeIf { it.isNotBlank() }
    }

    private fun extractParam(header: String, paramName: String): String? {
        val regex = Regex("$paramName\\s*=\\s*(?:\"([^\"]*)\"|([^;\\s]+))", RegexOption.IGNORE_CASE)
        val match = regex.find(header) ?: return null
        return match.groupValues[1].ifEmpty { match.groupValues[2] }
    }

    fun decodeHeaderValue(value: String): String {
        val regex = Regex("=\\?([^?]+)\\?([bBqQ])\\?([^?]*)\\?=")
        return regex.replace(value) { match ->
            val csName = match.groupValues[1]
            val enc = match.groupValues[2].uppercase()
            val payload = match.groupValues[3]
            val charset = runCatching { Charset.forName(csName) }.getOrElse { StandardCharsets.UTF_8 }
            val bytes = when (enc) {
                "B" -> runCatching { Base64.decode(payload, Base64.DEFAULT) }.getOrElse { payload.toByteArray() }
                "Q" -> decodeQuotedPrintable(payload.replace('_', ' '))
                else -> payload.toByteArray()
            }
            String(bytes, charset)
        }
    }

    fun decodeQuotedPrintable(input: String): ByteArray {
        val out = ByteArrayOutputStream(input.length)
        var i = 0
        val n = input.length
        while (i < n) {
            val ch = input[i]
            if (ch == '=') {
                if (i + 1 < n && input[i + 1] == '\n') {
                    i += 2
                } else if (i + 2 < n && input[i + 1] == '\r' && input[i + 2] == '\n') {
                    i += 3
                } else if (i + 2 < n) {
                    val hex = input.substring(i + 1, i + 3).toIntOrNull(16)
                    if (hex != null) {
                        out.write(hex)
                        i += 3
                    } else {
                        out.write(ch.code)
                        i++
                    }
                } else {
                    out.write(ch.code)
                    i++
                }
            } else {
                out.write(ch.code and 0xFF)
                i++
            }
        }
        return out.toByteArray()
    }
}

private fun formatBytesShort(bytes: Int): String = when {
    bytes >= 1024 * 1024 -> String.format("%.1f MB", bytes / (1024.0 * 1024.0))
    bytes >= 1024 -> String.format("%.1f KB", bytes / 1024.0)
    else -> "$bytes B"
}

private fun escapeHtml(text: String): String =
    text.replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
