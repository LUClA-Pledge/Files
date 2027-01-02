package me.zhanghai.android.files.viewer.converter

import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Entities
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.jsoup.select.NodeTraversor
import org.jsoup.select.NodeVisitor
import org.xml.sax.InputSource
import java.io.StringReader
import java.nio.charset.StandardCharsets
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Normalizes arbitrary HTML/MOBI/Markdown fragments into strict EPUB-compliant XHTML 1.1
 * using Jsoup with XML syntax and XHTML entity escaping, verified by a standard XML parser.
 * Falls back to safe escaped plain-text paragraphs if validation ever fails.
 */
object XhtmlSanitizer {

    private val INVALID_XML_CONTROL_REGEX = Regex("[\\u0000-\\u0008\\u000B\\u000C\\u000E-\\u001F\\uFFFE\\uFFFF]")
    private val MOBI_PAGEBREAK_REGEX = Regex("""<mbp:pagebreak\b[^>]*/?>""", RegexOption.IGNORE_CASE)
    private val NAMESPACED_TAG_REGEX = Regex("""<(/?)[A-Za-z_][\w.-]*:([A-Za-z_][\w.-]*)([^>]*)>""")

    fun sanitizeBodyToXhtmlDocument(
        title: String,
        rawHtmlBody: String,
        cssHref: String = "style.css",
        imageSrcMapper: ((String) -> String?)? = null
    ): String {
        val cleanedInput = rawHtmlBody
            .replace(INVALID_XML_CONTROL_REGEX, "")
            .replace(MOBI_PAGEBREAK_REGEX, "<hr/>")

        val doc = Jsoup.parseBodyFragment(cleanedInput)
        doc.outputSettings()
            .syntax(Document.OutputSettings.Syntax.xml)
            .escapeMode(Entities.EscapeMode.xhtml)
            .charset(StandardCharsets.UTF_8)
            .prettyPrint(false)

        // Strip unsafe or unsupported embedded tags.
        doc.select("script, iframe, object, embed, form, input, button, video, audio").remove()

        // Strip namespaced attributes and event handlers (e.g. onclick, xmlns:mbp).
        for (el in doc.allElements) {
            val toRemove = ArrayList<String>()
            for (attr in el.attributes()) {
                val key = attr.key.lowercase()
                if (key.startsWith("on") || key.contains(':')) {
                    toRemove += attr.key
                }
            }
            for (key in toRemove) {
                el.removeAttr(key)
            }
        }

        // Map image sources (including MOBI recindex / ebook.local/img/N or Markdown local assets).
        if (imageSrcMapper != null) {
            for (img in doc.select("img")) {
                val rawSrc = img.attr("src").ifBlank {
                    img.attr("recindex").takeIf { it.isNotBlank() }?.let { "recindex:$it" }.orEmpty()
                }
                img.removeAttr("recindex")
                if (rawSrc.isNotBlank()) {
                    val mapped = imageSrcMapper(rawSrc)
                    if (mapped != null) {
                        img.attr("src", mapped)
                    } else {
                        img.remove()
                    }
                } else {
                    img.remove()
                }
            }
        }

        // Serialize body and strip any surviving undeclared namespace prefixes on tags (e.g. <mbp:...>).
        var xhtmlBody = doc.body().html()
        xhtmlBody = NAMESPACED_TAG_REGEX.replace(xhtmlBody) { m ->
            val slash = m.groupValues[1]
            val local = m.groupValues[2].lowercase()
            if (local == "pagebreak") {
                if (slash.isEmpty()) "<hr/>" else ""
            } else {
                "<${slash}span>"
            }
        }
        // Replace non-breaking space entity if any crept in.
        xhtmlBody = xhtmlBody.replace("&nbsp;", "&#160;")

        val candidate = buildXhtmlShell(title, xhtmlBody, cssHref)
        return if (isWellFormedXml(candidate)) {
            candidate
        } else {
            // Guaranteed safe fallback: extract plain text paragraphs and escape strictly.
            val fallbackText = doc.body().text()
            val paragraphs = fallbackText.split('\n')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .joinToString("\n") { "<p>${escapeXml(it)}</p>" }
            buildXhtmlShell(title, "<h1>${escapeXml(title)}</h1>\n$paragraphs", cssHref)
        }
    }

    fun buildPlainTextChapterXhtml(
        title: String,
        lines: Sequence<String>,
        collapseBlankLines: Boolean = true,
        cssHref: String = "style.css"
    ): String {
        val sb = StringBuilder(4096)
        sb.append("<h1>").append(escapeXml(stripControlChars(title))).append("</h1>\n")
        var previousBlank = false
        for (rawLine in lines) {
            val cleaned = stripControlChars(rawLine).trim()
            if (cleaned.isEmpty()) {
                if (!collapseBlankLines && !previousBlank) {
                    sb.append("<p>&#160;</p>\n")
                }
                previousBlank = true
                continue
            }
            previousBlank = false
            sb.append("<p>").append(escapeXml(cleaned)).append("</p>\n")
        }
        return buildXhtmlShell(title, sb.toString(), cssHref)
    }

    fun buildXhtmlShell(title: String, bodyHtml: String, cssHref: String = "style.css"): String {
        val safeTitle = escapeXml(stripControlChars(title))
        return """<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE html>
<html xmlns="http://www.w3.org/1999/xhtml" xml:lang="zh-CN">
<head>
<meta charset="utf-8"/>
<title>$safeTitle</title>
<link rel="stylesheet" type="text/css" href="$cssHref"/>
</head>
<body>
$bodyHtml
</body>
</html>"""
    }

    fun isWellFormedXml(xml: String): Boolean = try {
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            isValidating = false
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
            runCatching { setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false) }
        }
        factory.newDocumentBuilder().parse(InputSource(StringReader(xml)))
        true
    } catch (_: Throwable) {
        false
    }

    fun stripControlChars(text: String): String =
        text.replace(INVALID_XML_CONTROL_REGEX, "")

    fun escapeXml(text: String): String = buildString(text.length + 16) {
        for (ch in text) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&apos;")
                else -> append(ch)
            }
        }
    }

    private val BLOCK_TAGS = setOf(
        "p", "div", "h1", "h2", "h3", "h4", "h5", "h6",
        "li", "tr", "blockquote", "pre", "section", "article", "header", "footer", "hr"
    )

    fun htmlToPlainText(html: String): String {
        val doc = Jsoup.parse(html)
        doc.select("script, style, noscript").remove()
        val body = doc.body()
        val sb = StringBuilder(html.length.coerceAtMost(65536))
        var preDepth = 0
        var cellIndexInRow = 0
        NodeTraversor.traverse(
            object : NodeVisitor {
                override fun head(node: Node, depth: Int) {
                    when (node) {
                        is TextNode -> {
                            val text = node.wholeText
                            if (preDepth > 0) {
                                sb.append(text)
                            } else {
                                var collapsed = text.replace(Regex("[\\t\\r\\n]+"), " ")
                                val atLineOrCellStart = sb.isEmpty() || sb.last() == '\n' || sb.last() == '\t'
                                if (atLineOrCellStart) {
                                    collapsed = collapsed.trimStart(' ')
                                }
                                if (collapsed.isNotBlank() || (collapsed.isNotEmpty() && !atLineOrCellStart && sb.last() != ' ')) {
                                    sb.append(collapsed)
                                }
                            }
                        }
                        else -> {
                            val name = node.nodeName().lowercase()
                            if (name == "pre") {
                                preDepth++
                            }
                            if (name == "tr") {
                                cellIndexInRow = 0
                            }
                            if (name == "td" || name == "th") {
                                if (cellIndexInRow > 0) {
                                    sb.append('\t')
                                }
                                cellIndexInRow++
                            } else if (name == "br") {
                                sb.append('\n')
                            } else if (name in BLOCK_TAGS && sb.isNotEmpty() && sb.last() != '\n') {
                                sb.append('\n')
                            }
                        }
                    }
                }

                override fun tail(node: Node, depth: Int) {
                    val name = node.nodeName().lowercase()
                    if (name == "pre") {
                        preDepth = (preDepth - 1).coerceAtLeast(0)
                    }
                    if (name in BLOCK_TAGS && sb.isNotEmpty() && sb.last() != '\n') {
                        sb.append('\n')
                    }
                }
            },
            body
        )
        // Preserve leading indentation in code blocks and leading/trailing tabs in sparse tables;
        // only trim trailing regular spaces on non-pre lines and leading/trailing blank newlines.
        return sb.toString()
            .replace(Regex("\n{3,}"), "\n\n")
            .trim('\n', '\r')
    }
}
