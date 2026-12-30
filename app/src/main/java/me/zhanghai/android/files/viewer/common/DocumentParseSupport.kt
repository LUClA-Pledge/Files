package me.zhanghai.android.files.viewer.common

import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.charset.Charset
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

internal data class ParsedTableSheet(
    val name: String,
    val rows: List<List<String>>,
    val columnCount: Int
)

/**
 * Single-source zero-dependency streaming parsers and XML/HTML helpers shared by viewers and
 * thumbnail renderers with early-stop limits.
 */
internal object DocumentParseSupport {
    private val WHITESPACE_REGEX = Regex("\\s+")

    fun escapeHtml(text: String): String = text
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")

    fun newXmlPullParser(
        input: InputStream,
        encoding: String? = "UTF-8",
        processNamespaces: Boolean = false
    ): XmlPullParser = Xml.newPullParser().apply {
        setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, processNamespaces)
        setInput(input, encoding)
    }

    fun XmlPullParser.localNameCompat(): String? = name?.substringAfter(':')

    fun XmlPullParser.attrValue(localAttr: String): String? {
        for (i in 0 until attributeCount) {
            val attrName = getAttributeName(i)
            if (attrName == localAttr || attrName.endsWith(":$localAttr")) {
                return getAttributeValue(i)
            }
        }
        return null
    }

    fun normalizeZipPath(baseDir: String, target: String): String {
        val cleanBase = baseDir.trim('/')
        val joined = when {
            target.startsWith("/") -> target.removePrefix("/")
            cleanBase.isEmpty() -> target
            target.startsWith("$cleanBase/") -> target
            else -> "$cleanBase/$target"
        }
        val stack = ArrayDeque<String>()
        for (segment in joined.split('/')) {
            when (segment) {
                "", "." -> {}
                ".." -> if (stack.isNotEmpty()) stack.removeLast()
                else -> stack.addLast(segment)
            }
        }
        return stack.joinToString("/")
    }

    fun readZipRelationships(zip: ZipFile, relsPath: String, baseDir: String): Map<String, String> {
        val rels = HashMap<String, String>()
        val entry = zip.getEntry(relsPath) ?: return rels
        zip.getInputStream(entry).use { stream ->
            val parser = newXmlPullParser(stream)
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG && parser.localNameCompat() == "Relationship") {
                    val id = parser.attrValue("Id")
                    val target = parser.attrValue("Target")
                    if (id != null && target != null &&
                        !parser.attrValue("TargetMode").equals("External", ignoreCase = true)
                    ) {
                        rels[id] = normalizeZipPath(baseDir, target)
                    }
                }
                event = parser.next()
            }
        }
        return rels
    }

    fun findFirstMatchingEntry(zip: ZipFile, prefix: String, suffix: String): ZipEntry? {
        var best: ZipEntry? = null
        val entries = zip.entries()
        while (entries.hasMoreElements()) {
            val entry = entries.nextElement()
            if (!entry.isDirectory && entry.name.startsWith(prefix) && entry.name.endsWith(suffix)) {
                if (best == null || entry.name < best.name) best = entry
            }
        }
        return best
    }

    fun extractOoxmlParagraphTexts(
        zip: ZipFile,
        entryPath: String,
        maxLines: Int = Int.MAX_VALUE,
        skipDigitsOnly: Boolean = false
    ): List<String> = extractXmlBlockTexts(zip, entryPath, setOf("p"), "t", maxLines, skipDigitsOnly)

    fun extractOdfParagraphTexts(zip: ZipFile, maxLines: Int = Int.MAX_VALUE): List<String> =
        extractXmlBlockTexts(zip, "content.xml", setOf("p", "h"), null, maxLines, false)

    private fun extractXmlBlockTexts(
        zip: ZipFile,
        entryPath: String,
        blockTags: Set<String>,
        textTag: String?,
        maxLines: Int,
        skipDigitsOnly: Boolean
    ): List<String> {
        val entry = zip.getEntry(entryPath) ?: return emptyList()
        val lines = ArrayList<String>()
        zip.getInputStream(entry).use { stream ->
            val parser = newXmlPullParser(stream)
            var event = parser.eventType
            var inBlock = false
            var inText = false
            val sb = StringBuilder()
            while (event != XmlPullParser.END_DOCUMENT && lines.size < maxLines) {
                val localName = parser.localNameCompat()
                when (event) {
                    XmlPullParser.START_TAG -> when {
                        localName in blockTags -> { inBlock = true; sb.setLength(0) }
                        textTag != null && localName == textTag && inBlock -> inText = true
                    }
                    XmlPullParser.TEXT -> if (inBlock && (textTag == null || inText)) sb.append(parser.text)
                    XmlPullParser.END_TAG -> when {
                        textTag != null && localName == textTag -> inText = false
                        localName in blockTags && inBlock -> {
                            inBlock = false
                            val line = sb.toString().replace(WHITESPACE_REGEX, " ").trim()
                            if (line.isNotEmpty() && (!skipDigitsOnly || !line.all { it.isDigit() })) {
                                lines += line
                            }
                        }
                    }
                }
                event = parser.next()
            }
        }
        return lines
    }

    fun parseDelimitedRows(
        text: String,
        delimiter: Char,
        maxRows: Int = Int.MAX_VALUE,
        maxCols: Int = Int.MAX_VALUE,
        skipBlankRows: Boolean = false
    ): Pair<List<List<String>>, Int> {
        val rows = ArrayList<List<String>>()
        var maxColumnCount = 0
        val row = ArrayList<String>()
        val cell = StringBuilder()
        var inQuotes = false
        var i = 0
        val n = text.length

        fun finishRow() {
            if (row.size < maxCols) row += cell.toString().trim()
            cell.setLength(0)
            if (!skipBlankRows || row.any { it.isNotEmpty() }) {
                if (row.size > maxColumnCount) maxColumnCount = row.size
                rows += ArrayList(row)
            }
            row.clear()
        }

        while (i < n && rows.size < maxRows) {
            val ch = text[i]
            when {
                ch == '"' -> if (inQuotes && i + 1 < n && text[i + 1] == '"') {
                    if (row.size < maxCols) cell.append('"')
                    i++
                } else {
                    inQuotes = !inQuotes
                }
                ch == delimiter && !inQuotes -> {
                    if (row.size < maxCols) row += cell.toString().trim()
                    cell.setLength(0)
                }
                ch == '\r' && !inQuotes -> {
                    if (i + 1 < n && text[i + 1] == '\n') i++
                    finishRow()
                }
                ch == '\n' && !inQuotes -> finishRow()
                else -> if (row.size < maxCols) cell.append(ch)
            }
            i++
        }
        if (rows.size < maxRows && (cell.isNotEmpty() || row.isNotEmpty())) finishRow()
        return rows to maxColumnCount
    }

    fun readXlsxSheets(
        file: File,
        maxRowsPerSheet: Int = 5_000,
        maxCols: Int = 100,
        firstSheetOnly: Boolean = false
    ): List<ParsedTableSheet> {
        ZipFile(file).use { zip ->
            if (firstSheetOnly) {
                val entry = zip.getEntry("xl/worksheets/sheet1.xml")
                    ?: findFirstMatchingEntry(zip, "xl/worksheets/sheet", ".xml")
                    ?: return emptyList()
                val needed = HashSet<Int>()
                val raw = parseXlsxSheetRaw(
                    zip, entry, maxRowsPerSheet, maxCols,
                    skipEmptyRows = true, compactColumns = true, neededSharedIndices = needed
                )
                if (raw.isEmpty()) return emptyList()
                val shared = if (needed.isNotEmpty()) readSharedStrings(zip, needed) else emptyMap()
                return listOf(resolveXlsxRows("Sheet1", raw, shared))
            }
            val shared = readSharedStrings(zip, neededIndices = null)
            return readXlsxSheetCatalog(zip).map { (name, entryPath) ->
                val entry = zip.getEntry(entryPath) ?: return@map ParsedTableSheet(name, emptyList(), 0)
                val raw = parseXlsxSheetRaw(
                    zip, entry, maxRowsPerSheet, maxCols,
                    skipEmptyRows = false, compactColumns = false, neededSharedIndices = null
                )
                resolveXlsxRows(name, raw, shared)
            }
        }
    }

    private fun readSharedStrings(zip: ZipFile, neededIndices: Set<Int>?): Map<Int, String> {
        val entry = zip.getEntry("xl/sharedStrings.xml") ?: return emptyMap()
        val result = HashMap<Int, String>(neededIndices?.size ?: 128)
        val maxNeeded = neededIndices?.maxOrNull() ?: Int.MAX_VALUE
        zip.getInputStream(entry).use { input ->
            val parser = newXmlPullParser(input, encoding = null)
            var event = parser.eventType
            var index = 0
            var inSi = false
            var inT = false
            val sb = StringBuilder()
            while (event != XmlPullParser.END_DOCUMENT) {
                val localName = parser.localNameCompat()
                when (event) {
                    XmlPullParser.START_TAG -> when (localName) {
                        "si" -> { inSi = true; sb.setLength(0) }
                        "t" -> if (inSi && (neededIndices == null || index in neededIndices)) inT = true
                    }
                    XmlPullParser.TEXT -> if (inT) sb.append(parser.text)
                    XmlPullParser.END_TAG -> when (localName) {
                        "t" -> inT = false
                        "si" -> {
                            if (neededIndices == null || index in neededIndices) {
                                result[index] = sb.toString()
                                if (neededIndices != null && result.size >= neededIndices.size) break
                            }
                            index++
                            inSi = false
                            if (index > maxNeeded) break
                        }
                    }
                }
                event = parser.next()
            }
        }
        return result
    }

    private fun readXlsxSheetCatalog(zip: ZipFile): List<Pair<String, String>> {
        val rels = readZipRelationships(zip, "xl/_rels/workbook.xml.rels", "xl")
        val sheets = ArrayList<Pair<String, String>>()
        zip.getEntry("xl/workbook.xml")?.let { wbEntry ->
            zip.getInputStream(wbEntry).use { stream ->
                val parser = newXmlPullParser(stream)
                var event = parser.eventType
                var idx = 1
                while (event != XmlPullParser.END_DOCUMENT) {
                    if (event == XmlPullParser.START_TAG && parser.localNameCompat() == "sheet") {
                        val name = parser.attrValue("name") ?: "Sheet$idx"
                        val target = parser.attrValue("id")?.let { rels[it] } ?: "xl/worksheets/sheet$idx.xml"
                        sheets += name to target
                        idx++
                    }
                    event = parser.next()
                }
            }
        }
        if (sheets.isEmpty()) {
            zip.getEntry("xl/worksheets/sheet1.xml")?.let { sheets += "Sheet1" to it.name }
        }
        return sheets
    }

    private fun parseXlsxSheetRaw(
        zip: ZipFile,
        entry: ZipEntry,
        maxRows: Int,
        maxCols: Int,
        skipEmptyRows: Boolean,
        compactColumns: Boolean,
        neededSharedIndices: MutableSet<Int>?
    ): List<List<Pair<String?, String>>> {
        val rows = ArrayList<List<Pair<String?, String>>>()
        zip.getInputStream(entry).use { stream ->
            val parser = newXmlPullParser(stream, encoding = null)
            var event = parser.eventType
            var currentRow: MutableList<Pair<String?, String>>? = null
            var cellType: String? = null
            var cellColIndex = 0
            var inValue = false
            var inInlineT = false
            val valueBuilder = StringBuilder()

            while (event != XmlPullParser.END_DOCUMENT && rows.size < maxRows) {
                val localName = parser.localNameCompat()
                when (event) {
                    XmlPullParser.START_TAG -> when (localName) {
                        "row" -> currentRow = ArrayList()
                        "c" -> {
                            cellType = parser.attrValue("t")
                            cellColIndex = if (compactColumns) {
                                currentRow?.size ?: 0
                            } else {
                                parser.attrValue("r")?.let(::columnIndexFromRef) ?: (currentRow?.size ?: 0)
                            }
                            valueBuilder.setLength(0)
                        }
                        "v" -> inValue = true
                        "t" -> if (cellType == "inlineStr") inInlineT = true
                    }
                    XmlPullParser.TEXT -> if (inValue || inInlineT) valueBuilder.append(parser.text)
                    XmlPullParser.END_TAG -> when (localName) {
                        "v" -> inValue = false
                        "t" -> inInlineT = false
                        "c" -> {
                            val row = currentRow
                            if (row != null && cellColIndex in 0 until maxCols) {
                                val raw = valueBuilder.toString().trim()
                                if (!compactColumns || raw.isNotEmpty()) {
                                    while (row.size <= cellColIndex) row += (null to "")
                                    if (cellType == "s" && neededSharedIndices != null) {
                                        raw.toIntOrNull()?.let { neededSharedIndices += it }
                                    }
                                    row[cellColIndex] = cellType to raw
                                }
                            }
                            cellType = null
                        }
                        "row" -> {
                            val row = currentRow
                            if (row != null && (!skipEmptyRows || row.any { it.second.isNotEmpty() })) {
                                rows += row
                            }
                            currentRow = null
                        }
                    }
                }
                event = parser.next()
            }
        }
        return rows
    }

    private fun resolveXlsxRows(
        name: String,
        rawRows: List<List<Pair<String?, String>>>,
        sharedStrings: Map<Int, String>
    ): ParsedTableSheet {
        var maxCols = 0
        val resolved = rawRows.map { row ->
            if (row.size > maxCols) maxCols = row.size
            row.map { (type, raw) ->
                when (type) {
                    "s" -> raw.toIntOrNull()?.let { sharedStrings[it] }.orEmpty()
                    "b" -> if (raw == "1") "TRUE" else "FALSE"
                    else -> raw
                }
            }
        }
        return ParsedTableSheet(name = name, rows = resolved, columnCount = maxCols)
    }

    private fun columnIndexFromRef(ref: String): Int {
        var col = 0
        for (ch in ref) {
            when (ch) {
                in 'A'..'Z' -> col = col * 26 + (ch - 'A' + 1)
                in 'a'..'z' -> col = col * 26 + (ch - 'a' + 1)
                else -> break
            }
        }
        return (col - 1).coerceAtLeast(0)
    }

    fun readOdsSheets(
        file: File,
        maxRowsPerSheet: Int = 3_000,
        maxCols: Int = 100,
        firstSheetOnly: Boolean = false
    ): List<ParsedTableSheet> {
        ZipFile(file).use { zip ->
            val contentEntry = zip.getEntry("content.xml") ?: error("Missing content.xml")
            val sheets = ArrayList<ParsedTableSheet>()
            zip.getInputStream(contentEntry).use { stream ->
                val parser = newXmlPullParser(stream)
                var event = parser.eventType
                var sheetName = ""
                var rows: MutableList<List<String>>? = null
                var maxColCount = 0
                var currentRow: MutableList<String>? = null
                var rowRepeat = 1
                var cellRepeat = 1
                var inCell = false
                var inParagraph = false
                val cellText = StringBuilder()

                while (event != XmlPullParser.END_DOCUMENT) {
                    val localName = parser.localNameCompat()
                    when (event) {
                        XmlPullParser.START_TAG -> when (localName) {
                            "table" -> {
                                sheetName = parser.attrValue("name").orEmpty().ifBlank { "Sheet ${sheets.size + 1}" }
                                rows = ArrayList()
                                maxColCount = 0
                            }
                            "table-row" -> if (rows != null && rows.size < maxRowsPerSheet) {
                                currentRow = ArrayList()
                                rowRepeat = parser.attrValue("number-rows-repeated")?.toIntOrNull()?.coerceIn(1, 50) ?: 1
                            }
                            "table-cell", "covered-table-cell" -> if (currentRow != null) {
                                inCell = true
                                cellRepeat = parser.attrValue("number-columns-repeated")?.toIntOrNull()?.coerceAtLeast(1) ?: 1
                                cellText.setLength(0)
                            }
                            "p" -> if (inCell) {
                                if (cellText.isNotEmpty()) cellText.append('\n')
                                inParagraph = true
                            }
                        }
                        XmlPullParser.TEXT -> if (inParagraph) cellText.append(parser.text)
                        XmlPullParser.END_TAG -> when (localName) {
                            "p" -> inParagraph = false
                            "table-cell", "covered-table-cell" -> if (inCell) {
                                val row = currentRow
                                if (row != null && row.size < maxCols) {
                                    val text = cellText.toString().trim()
                                    val count = if (text.isEmpty() && cellRepeat > 20) 1
                                    else cellRepeat.coerceAtMost(maxCols - row.size)
                                    repeat(count) { row += text }
                                }
                                inCell = false
                            }
                            "table-row" -> {
                                val row = currentRow
                                val sheetRows = rows
                                if (row != null && sheetRows != null) {
                                    while (row.isNotEmpty() && row.last().isEmpty()) row.removeAt(row.lastIndex)
                                    if (row.isNotEmpty()) {
                                        if (row.size > maxColCount) maxColCount = row.size
                                        repeat(rowRepeat.coerceAtMost(maxRowsPerSheet - sheetRows.size)) {
                                            sheetRows += row.toList()
                                        }
                                        if (firstSheetOnly && sheetRows.size >= maxRowsPerSheet) {
                                            sheets += ParsedTableSheet(sheetName, sheetRows, maxColCount)
                                            return sheets
                                        }
                                    }
                                }
                                currentRow = null
                            }
                            "table" -> {
                                rows?.let {
                                    sheets += ParsedTableSheet(sheetName, it, maxColCount)
                                    if (firstSheetOnly) return sheets
                                }
                                rows = null
                            }
                        }
                    }
                    event = parser.next()
                }
            }
            return sheets.ifEmpty { listOf(ParsedTableSheet("Sheet 1", emptyList(), 0)) }
        }
    }

    private val RTF_SKIP_DESTINATIONS = setOf(
        "fonttbl", "colortbl", "stylesheet", "info", "pict", "object",
        "header", "footer", "headerl", "headerr", "headerf", "footerl", "footerr", "footerf",
        "listtable", "listoverridetable", "revtbl", "rsidtbl", "generator", "themedata",
        "colorschememapping", "datastore", "xmlnstbl", "latentstyles", "mmathPr"
    )

    private data class RtfGroupState(
        var uc: Int = 1,
        var skip: Boolean = false,
        var bold: Boolean = false,
        var italic: Boolean = false,
        var underline: Boolean = false
    )

    fun parseRtf(bytes: ByteArray, asHtml: Boolean, maxPlainChars: Int = Int.MAX_VALUE): String {
        val src = String(bytes, Charsets.ISO_8859_1)
        val stack = ArrayDeque<RtfGroupState>()
        var state = RtfGroupState()
        var charset = Charset.forName("windows-1252")
        val hexBuf = ByteArrayOutputStream()
        val out = StringBuilder(minOf(bytes.size, maxPlainChars))
        val para = StringBuilder()

        fun appendStyled(text: String) {
            if (!asHtml) { para.append(text); return }
            var frag = escapeHtml(text)
            if (state.bold) frag = "<strong>$frag</strong>"
            if (state.italic) frag = "<em>$frag</em>"
            if (state.underline) frag = "<u>$frag</u>"
            para.append(frag)
        }

        fun flushHex() {
            if (hexBuf.size() > 0) {
                appendStyled(String(hexBuf.toByteArray(), charset))
                hexBuf.reset()
            }
        }

        fun flushParagraph() {
            flushHex()
            val text = para.toString()
            if (text.isNotBlank()) {
                if (asHtml) out.append("<p>").append(text).append("</p>\n")
                else out.append(text.trim()).append('\n')
            }
            para.setLength(0)
        }

        var i = 0
        val n = src.length
        while (i < n && (asHtml || out.length + para.length < maxPlainChars)) {
            when (val ch = src[i]) {
                '{' -> { flushHex(); stack.addLast(state.copy()); i++ }
                '}' -> { flushHex(); state = stack.removeLastOrNull() ?: RtfGroupState(); i++ }
                '\r', '\n' -> i++
                '\\' -> {
                    if (i + 1 >= n) break
                    when (val next = src[i + 1]) {
                        '\'' -> {
                            if (i + 3 < n) {
                                val hex = src.substring(i + 2, i + 4).toIntOrNull(16)
                                if (hex != null && !state.skip) hexBuf.write(hex)
                                i += 4
                            } else i += 2
                        }
                        '\\', '{', '}' -> { flushHex(); if (!state.skip) appendStyled(next.toString()); i += 2 }
                        '*' -> { flushHex(); state.skip = true; i += 2 }
                        '~' -> { flushHex(); if (!state.skip) para.append(if (asHtml) "&nbsp;" else " "); i += 2 }
                        '_', '-' -> { flushHex(); if (!state.skip) para.append("-"); i += 2 }
                        '\r', '\n' -> { if (!state.skip) flushParagraph(); i += 2 }
                        else -> if (next.isLetter()) {
                            flushHex()
                            var j = i + 1
                            while (j < n && src[j].isLetter()) j++
                            val word = src.substring(i + 1, j)
                            val sign = if (j < n && src[j] == '-') { j++; -1 } else 1
                            val numStart = j
                            while (j < n && src[j].isDigit()) j++
                            val param = if (j > numStart) src.substring(numStart, j).toIntOrNull()?.times(sign) else null
                            if (j < n && src[j] == ' ') j++
                            i = j

                            if (word == "ansicpg" && param != null) {
                                charset = resolveRtfCodepage(param)
                            } else if (word in RTF_SKIP_DESTINATIONS) {
                                state.skip = true
                            } else if (!state.skip) {
                                when (word) {
                                    "uc" -> if (param != null && param >= 0) state.uc = param
                                    "u" -> if (param != null) {
                                        val code = if (param < 0) param + 65536 else param
                                        appendStyled(code.toChar().toString())
                                        var skipCount = state.uc
                                        while (skipCount > 0 && i < n) {
                                            when {
                                                src[i] == '\\' && i + 3 < n && src[i + 1] == '\'' -> i += 4
                                                src[i] == '{' || src[i] == '}' -> break
                                                else -> i++
                                            }
                                            skipCount--
                                        }
                                    }
                                    "par" -> flushParagraph()
                                    "line" -> para.append(if (asHtml) "<br/>" else "\n")
                                    "tab" -> para.append(if (asHtml) "    " else " ")
                                    "b" -> state.bold = (param ?: 1) != 0
                                    "i" -> state.italic = (param ?: 1) != 0
                                    "ul" -> state.underline = (param ?: 1) != 0
                                    "ulnone" -> state.underline = false
                                    "plain" -> { state.bold = false; state.italic = false; state.underline = false }
                                }
                            }
                        } else i += 2
                    }
                }
                else -> { flushHex(); if (!state.skip) appendStyled(ch.toString()); i++ }
            }
        }
        flushParagraph()
        return out.toString()
    }

    private fun resolveRtfCodepage(cpg: Int): Charset {
        val name = when (cpg) {
            936 -> "GB18030"
            950 -> "Big5"
            932 -> "Shift_JIS"
            949 -> "EUC-KR"
            65001 -> "UTF-8"
            else -> "windows-$cpg"
        }
        return runCatching { Charset.forName(name) }.getOrElse { Charsets.UTF_8 }
    }
}
