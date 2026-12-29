/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.viewer.table

import android.net.Uri
import android.util.Xml
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SecondaryScrollableTabRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java8.nio.file.Path
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.zhanghai.android.files.R
import me.zhanghai.android.files.app.AppActivity
import me.zhanghai.android.files.app.clipboardManager
import me.zhanghai.android.files.ui.ActionButton
import me.zhanghai.android.files.ui.AppScaffold
import me.zhanghai.android.files.ui.queryDisplayName
import me.zhanghai.android.files.util.copyText
import me.zhanghai.android.files.util.extraPath
import me.zhanghai.android.files.viewer.common.LegacyXlsReader
import me.zhanghai.android.files.viewer.common.ViewerInput
import me.zhanghai.android.files.viewer.text.detectCharset
import org.xmlpull.v1.XmlPullParser
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.zip.ZipFile

/**
 * Built-in spreadsheet viewer supporting CSV, TSV, and multi-sheet Excel (.xlsx) files with
 * zero heavy third-party dependencies.
 */
class TableViewerActivity : AppActivity() {
    @Composable
    override fun Content() {
        val path = intent.extraPath
        val uri = intent.data
        if (path == null && uri == null) {
            LaunchedEffect(Unit) { finish() }
            return
        }
        TableViewerScreen(path = path, uri = uri, mimeType = intent.type.orEmpty())
    }
}

private data class TableSheet(
    val name: String,
    val rows: List<List<String>>,
    val columnCount: Int
)

private sealed interface TableLoadState {
    data object Loading : TableLoadState
    data class Error(val message: String) : TableLoadState
    data class Ready(val sheets: List<TableSheet>) : TableLoadState
}

@Composable
private fun TableViewerScreen(path: Path?, uri: Uri?, mimeType: String) {
    val context = LocalContext.current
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

    val isXlsx = remember(title, mimeType) {
        mimeType.contains("spreadsheetml") || title.lowercase().endsWith(".xlsx")
    }
    val isXls = remember(title, mimeType) {
        mimeType == "application/vnd.ms-excel" || title.lowercase().endsWith(".xls")
    }
    val isOds = remember(title, mimeType) {
        mimeType.contains("opendocument.spreadsheet") || title.lowercase().endsWith(".ods")
    }

    var loadState by remember(path, uri) { mutableStateOf<TableLoadState>(TableLoadState.Loading) }
    var selectedSheetIndex by remember(path, uri) { mutableIntStateOf(0) }
    var isSearchVisible by remember { mutableStateOf(false) }
    var searchQuery by remember { mutableStateOf("") }
    var inspectedCell by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(path, uri, isXlsx, isXls, isOds) {
        loadState = TableLoadState.Loading
        loadState = try {
            val sheets = when {
                isXlsx -> ViewerInput.materializeToFile(context, path, uri, "xlsx").use { handle ->
                    withContext(Dispatchers.IO) { XlsxReader.read(handle.file) }
                }
                isXls -> ViewerInput.materializeToFile(context, path, uri, "xls").use { handle ->
                    withContext(Dispatchers.IO) {
                        LegacyXlsReader.readSheets(handle.file).map { s ->
                            TableSheet(s.name, s.rows, s.columnCount)
                        }
                    }
                }
                isOds -> ViewerInput.materializeToFile(context, path, uri, "ods").use { handle ->
                    withContext(Dispatchers.IO) { OdsReader.read(handle.file) }
                }
                else -> {
                    val (bytes, _) = ViewerInput.readBytesLimited(context, path, uri, 8 * 1024 * 1024)
                    withContext(Dispatchers.Default) {
                        val charset = bytes.detectCharset()
                        val forceTab = title.lowercase().endsWith(".tsv") || mimeType.contains("tab-separated")
                        listOf(CsvReader.read(bytes, charset, forceTab))
                    }
                }
            }
            TableLoadState.Ready(sheets)
        } catch (t: Throwable) {
            t.printStackTrace()
            TableLoadState.Error(t.message ?: t.toString())
        }
    }

    val ready = loadState as? TableLoadState.Ready
    val activeSheet = ready?.sheets?.getOrNull(selectedSheetIndex)
    val subtitle = activeSheet?.let { "${it.rows.size} × ${it.columnCount}" }

    AppScaffold(
        title = title.ifEmpty { stringResource(R.string.table_viewer_title) },
        subtitle = subtitle,
        actions = {
            if (ready != null) {
                ActionButton(
                    R.drawable.search_icon_control_normal_24dp,
                    stringResource(R.string.search)
                ) {
                    isSearchVisible = !isSearchVisible
                    if (!isSearchVisible) searchQuery = ""
                }
            }
        }
    ) { contentPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(contentPadding)
        ) {
            when (val state = loadState) {
                TableLoadState.Loading -> CircularProgressIndicator(
                    modifier = Modifier.align(Alignment.Center)
                )
                is TableLoadState.Error -> Text(
                    text = state.message,
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(24.dp),
                    color = MaterialTheme.colorScheme.error
                )
                is TableLoadState.Ready -> {
                    if (state.sheets.isEmpty()) {
                        Text(
                            text = stringResource(R.string.empty),
                            modifier = Modifier.align(Alignment.Center)
                        )
                    } else {
                        val sheet = state.sheets[selectedSheetIndex.coerceIn(state.sheets.indices)]
                        val filteredRows = remember(sheet, searchQuery) {
                            if (searchQuery.isBlank()) {
                                sheet.rows
                            } else {
                                val header = sheet.rows.firstOrNull()
                                val body = sheet.rows.drop(1).filter { row ->
                                    row.any { it.contains(searchQuery, ignoreCase = true) }
                                }
                                if (header != null) listOf(header) + body else body
                            }
                        }
                        val horizontalScroll = rememberScrollState()
                        val borderColor = MaterialTheme.colorScheme.outlineVariant

                        Column(modifier = Modifier.fillMaxSize()) {
                            if (isSearchVisible) {
                                OutlinedTextField(
                                    value = searchQuery,
                                    onValueChange = { searchQuery = it },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 12.dp, vertical = 6.dp),
                                    placeholder = { Text(stringResource(R.string.search)) },
                                    singleLine = true
                                )
                            }
                            if (state.sheets.size > 1) {
                                SecondaryScrollableTabRow(
                                    selectedTabIndex = selectedSheetIndex,
                                    edgePadding = 8.dp
                                ) {
                                    state.sheets.forEachIndexed { index, tabSheet ->
                                        Tab(
                                            selected = index == selectedSheetIndex,
                                            onClick = { selectedSheetIndex = index },
                                            text = { Text(tabSheet.name, maxLines = 1) }
                                        )
                                    }
                                }
                            }
                            // Frozen header row
                            val headerRow = filteredRows.firstOrNull()
                            if (headerRow != null) {
                                Surface(color = MaterialTheme.colorScheme.surfaceContainerLow) {
                                    Row(modifier = Modifier.horizontalScroll(horizontalScroll)) {
                                        TableCell(
                                            text = "#",
                                            widthDp = 48,
                                            isHeader = true,
                                            borderColor = borderColor,
                                            onClick = null
                                        )
                                        for (col in 0 until sheet.columnCount) {
                                            val value = headerRow.getOrElse(col) { "" }
                                            TableCell(
                                                text = value,
                                                widthDp = 140,
                                                isHeader = true,
                                                borderColor = borderColor,
                                                onClick = { inspectedCell = value }
                                            )
                                        }
                                    }
                                }
                                HorizontalDivider()
                            }
                            // Data rows
                            LazyColumn(modifier = Modifier.weight(1f)) {
                                itemsIndexed(filteredRows.drop(1)) { rowIndex, row ->
                                    val rowBg = if (rowIndex % 2 == 1) {
                                        MaterialTheme.colorScheme.surfaceContainerLowest
                                    } else {
                                        MaterialTheme.colorScheme.surface
                                    }
                                    Row(
                                        modifier = Modifier
                                            .horizontalScroll(horizontalScroll)
                                            .background(rowBg)
                                    ) {
                                        TableCell(
                                            text = (rowIndex + 1).toString(),
                                            widthDp = 48,
                                            isHeader = false,
                                            borderColor = borderColor,
                                            onClick = null
                                        )
                                        for (col in 0 until sheet.columnCount) {
                                            val value = row.getOrElse(col) { "" }
                                            TableCell(
                                                text = value,
                                                widthDp = 140,
                                                isHeader = false,
                                                borderColor = borderColor,
                                                onClick = { if (value.isNotEmpty()) inspectedCell = value }
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    inspectedCell?.let { cellText ->
        AlertDialog(
            onDismissRequest = { inspectedCell = null },
            text = { Text(cellText) },
            confirmButton = {
                TextButton(
                    onClick = {
                        clipboardManager.copyText(cellText, context)
                        inspectedCell = null
                    }
                ) { Text(stringResource(R.string.copy)) }
            },
            dismissButton = {
                TextButton(onClick = { inspectedCell = null }) {
                    Text(stringResource(android.R.string.ok))
                }
            }
        )
    }
}

@Composable
private fun TableCell(
    text: String,
    widthDp: Int,
    isHeader: Boolean,
    borderColor: androidx.compose.ui.graphics.Color,
    onClick: (() -> Unit)?
) {
    Box(
        modifier = Modifier
            .width(widthDp.dp)
            .border(0.5.dp, borderColor)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = 8.dp, vertical = 6.dp)
    ) {
        Text(
            text = text,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            fontWeight = if (isHeader) FontWeight.SemiBold else FontWeight.Normal,
            style = MaterialTheme.typography.bodySmall,
            color = if (isHeader) {
                MaterialTheme.colorScheme.onSurface
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            }
        )
    }
}

private object CsvReader {
    private const val MAX_ROWS = 10_000

    fun read(bytes: ByteArray, charset: java.nio.charset.Charset, forceTab: Boolean): TableSheet {
        val text = BufferedReader(InputStreamReader(ByteArrayInputStream(bytes), charset)).readText()
            .removePrefix("\uFEFF")
        val delimiter = if (forceTab) '\t' else detectDelimiter(text)
        val rows = ArrayList<List<String>>()
        var currentRow = ArrayList<String>()
        val cell = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < text.length && rows.size < MAX_ROWS) {
            val ch = text[i]
            if (inQuotes) {
                if (ch == '"') {
                    if (i + 1 < text.length && text[i + 1] == '"') {
                        cell.append('"')
                        i += 2
                        continue
                    } else {
                        inQuotes = false
                    }
                } else {
                    cell.append(ch)
                }
            } else {
                when (ch) {
                    '"' -> inQuotes = true
                    delimiter -> {
                        currentRow += cell.toString()
                        cell.setLength(0)
                    }
                    '\r' -> {
                        if (i + 1 < text.length && text[i + 1] == '\n') i++
                        currentRow += cell.toString()
                        cell.setLength(0)
                        rows += currentRow
                        currentRow = ArrayList()
                    }
                    '\n' -> {
                        currentRow += cell.toString()
                        cell.setLength(0)
                        rows += currentRow
                        currentRow = ArrayList()
                    }
                    else -> cell.append(ch)
                }
            }
            i++
        }
        if (cell.isNotEmpty() || currentRow.isNotEmpty()) {
            currentRow += cell.toString()
            rows += currentRow
        }
        val maxCols = rows.maxOfOrNull { it.size } ?: 0
        return TableSheet(name = "Sheet", rows = rows, columnCount = maxCols)
    }

    private fun detectDelimiter(text: String): Char {
        val firstLine = text.lineSequence().firstOrNull().orEmpty()
        val counts = mapOf(
            ',' to firstLine.count { it == ',' },
            '\t' to firstLine.count { it == '\t' },
            ';' to firstLine.count { it == ';' }
        )
        return counts.maxByOrNull { it.value }?.takeIf { it.value > 0 }?.key ?: ','
    }
}

/**
 * Zero-dependency streaming OOXML (.xlsx) workbook reader using Android's XmlPullParser.
 */
private object XlsxReader {
    private const val MAX_ROWS_PER_SHEET = 5_000
    private const val MAX_COLS = 100

    fun read(file: java.io.File): List<TableSheet> {
        ZipFile(file).use { zip ->
            val sharedStrings = readSharedStrings(zip)
            val sheetEntries = readSheetCatalog(zip)
            return sheetEntries.map { (name, entryPath) ->
                readSheet(zip, name, entryPath, sharedStrings)
            }
        }
    }

    private fun readSharedStrings(zip: ZipFile): List<String> {
        val entry = zip.getEntry("xl/sharedStrings.xml") ?: return emptyList()
        val result = ArrayList<String>()
        zip.getInputStream(entry).use { stream ->
            val parser = Xml.newPullParser()
            parser.setInput(stream, "UTF-8")
            var event = parser.eventType
            var inSi = false
            var inT = false
            val sb = StringBuilder()
            while (event != XmlPullParser.END_DOCUMENT) {
                when (event) {
                    XmlPullParser.START_TAG -> when (parser.name) {
                        "si" -> { inSi = true; sb.setLength(0) }
                        "t" -> if (inSi) inT = true
                    }
                    XmlPullParser.TEXT -> if (inSi && inT) sb.append(parser.text)
                    XmlPullParser.END_TAG -> when (parser.name) {
                        "t" -> inT = false
                        "si" -> { inSi = false; result += sb.toString() }
                    }
                }
                event = parser.next()
            }
        }
        return result
    }

    private fun readSheetCatalog(zip: ZipFile): List<Pair<String, String>> {
        val rels = HashMap<String, String>()
        zip.getEntry("xl/_rels/workbook.xml.rels")?.let { relsEntry ->
            zip.getInputStream(relsEntry).use { stream ->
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
                                "xl/${target.removePrefix("xl/")}"
                            }
                        }
                    }
                    event = parser.next()
                }
            }
        }
        val sheets = ArrayList<Pair<String, String>>()
        zip.getEntry("xl/workbook.xml")?.let { wbEntry ->
            zip.getInputStream(wbEntry).use { stream ->
                val parser = Xml.newPullParser()
                parser.setInput(stream, "UTF-8")
                var event = parser.eventType
                var idx = 1
                while (event != XmlPullParser.END_DOCUMENT) {
                    if (event == XmlPullParser.START_TAG && parser.name == "sheet") {
                        val name = parser.getAttributeValue(null, "name") ?: "Sheet$idx"
                        val rId = (0 until parser.attributeCount)
                            .firstOrNull { parser.getAttributeName(it).endsWith("id") }
                            ?.let { parser.getAttributeValue(it) }
                        val target = rId?.let { rels[it] } ?: "xl/worksheets/sheet$idx.xml"
                        sheets += name to target
                        idx++
                    }
                    event = parser.next()
                }
            }
        }
        if (sheets.isEmpty()) {
            val fallback = zip.getEntry("xl/worksheets/sheet1.xml")
            if (fallback != null) {
                sheets += "Sheet1" to fallback.name
            }
        }
        return sheets
    }

    private fun readSheet(
        zip: ZipFile,
        name: String,
        entryPath: String,
        sharedStrings: List<String>
    ): TableSheet {
        val entry = zip.getEntry(entryPath) ?: return TableSheet(name, emptyList(), 0)
        val rows = ArrayList<List<String>>()
        var maxCols = 0
        zip.getInputStream(entry).use { stream ->
            val parser = Xml.newPullParser()
            parser.setInput(stream, "UTF-8")
            var event = parser.eventType
            var currentRow: MutableList<String>? = null
            var cellType: String? = null
            var cellColIndex = 0
            var inValue = false
            var inInlineT = false
            val valueBuilder = StringBuilder()

            while (event != XmlPullParser.END_DOCUMENT && rows.size < MAX_ROWS_PER_SHEET) {
                when (event) {
                    XmlPullParser.START_TAG -> when (parser.name) {
                        "row" -> currentRow = ArrayList()
                        "c" -> {
                            cellType = parser.getAttributeValue(null, "t")
                            val ref = parser.getAttributeValue(null, "r")
                            cellColIndex = ref?.let(::columnIndexFromRef) ?: (currentRow?.size ?: 0)
                            valueBuilder.setLength(0)
                        }
                        "v" -> inValue = true
                        "t" -> if (cellType == "inlineStr") inInlineT = true
                    }
                    XmlPullParser.TEXT -> {
                        if (inValue || inInlineT) {
                            valueBuilder.append(parser.text)
                        }
                    }
                    XmlPullParser.END_TAG -> when (parser.name) {
                        "v" -> inValue = false
                        "t" -> inInlineT = false
                        "c" -> {
                            val row = currentRow
                            if (row != null && cellColIndex in 0 until MAX_COLS) {
                                while (row.size <= cellColIndex) {
                                    row += ""
                                }
                                val raw = valueBuilder.toString()
                                val decoded = when (cellType) {
                                    "s" -> raw.toIntOrNull()?.let { sharedStrings.getOrNull(it) }.orEmpty()
                                    "b" -> if (raw == "1") "TRUE" else "FALSE"
                                    else -> raw
                                }
                                row[cellColIndex] = decoded
                            }
                        }
                        "row" -> {
                            val row = currentRow
                            if (row != null) {
                                if (row.size > maxCols) maxCols = row.size
                                rows += row
                            }
                            currentRow = null
                        }
                    }
                }
                event = parser.next()
            }
        }
        return TableSheet(name = name, rows = rows, columnCount = maxCols)
    }

    private fun columnIndexFromRef(ref: String): Int {
        var col = 0
        for (ch in ref) {
            if (ch in 'A'..'Z') {
                col = col * 26 + (ch - 'A' + 1)
            } else if (ch in 'a'..'z') {
                col = col * 26 + (ch - 'a' + 1)
            } else {
                break
            }
        }
        return (col - 1).coerceAtLeast(0)
    }
}

private object OdsReader {
    private const val MAX_ROWS_PER_SHEET = 3000
    private const val MAX_COLS = 100

    fun read(file: java.io.File): List<TableSheet> {
        ZipFile(file).use { zip ->
            val contentEntry = zip.getEntry("content.xml") ?: error("Missing content.xml")
            val sheets = ArrayList<TableSheet>()
            zip.getInputStream(contentEntry).use { stream ->
                val parser = Xml.newPullParser()
                parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
                parser.setInput(stream, "UTF-8")

                var event = parser.eventType
                var sheetName = ""
                var rows: MutableList<List<String>>? = null
                var maxCols = 0
                var currentRow: MutableList<String>? = null
                var rowRepeat = 1
                var cellRepeat = 1
                var inCell = false
                var inParagraph = false
                val cellText = StringBuilder()

                while (event != XmlPullParser.END_DOCUMENT) {
                    val localName = parser.name?.substringAfter(':')
                    when (event) {
                        XmlPullParser.START_TAG -> when (localName) {
                            "table" -> {
                                sheetName = attrValue(parser, "name").orEmpty().ifBlank { "Sheet ${sheets.size + 1}" }
                                rows = ArrayList()
                                maxCols = 0
                            }
                            "table-row" -> if (rows != null && rows.size < MAX_ROWS_PER_SHEET) {
                                currentRow = ArrayList()
                                rowRepeat = attrValue(parser, "number-rows-repeated")?.toIntOrNull()?.coerceIn(1, 50) ?: 1
                            }
                            "table-cell", "covered-table-cell" -> if (currentRow != null) {
                                inCell = true
                                cellRepeat = attrValue(parser, "number-columns-repeated")?.toIntOrNull()?.coerceAtLeast(1) ?: 1
                                cellText.setLength(0)
                            }
                            "p" -> if (inCell) {
                                if (cellText.isNotEmpty()) cellText.append('\n')
                                inParagraph = true
                            }
                        }
                        XmlPullParser.TEXT -> if (inParagraph) {
                            cellText.append(parser.text)
                        }
                        XmlPullParser.END_TAG -> when (localName) {
                            "p" -> inParagraph = false
                            "table-cell", "covered-table-cell" -> if (inCell) {
                                val row = currentRow
                                if (row != null && row.size < MAX_COLS) {
                                    val text = cellText.toString().trim()
                                    // Avoid expanding huge trailing empty repeated columns in LibreOffice sheets.
                                    val count = if (text.isEmpty() && cellRepeat > 20) 1 else cellRepeat.coerceAtMost(MAX_COLS - row.size)
                                    repeat(count) { row += text }
                                }
                                inCell = false
                            }
                            "table-row" -> {
                                val row = currentRow
                                val sheetRows = rows
                                if (row != null && sheetRows != null) {
                                    while (row.isNotEmpty() && row.last().isEmpty()) {
                                        row.removeAt(row.lastIndex)
                                    }
                                    if (row.isNotEmpty()) {
                                        if (row.size > maxCols) maxCols = row.size
                                        val repeat = rowRepeat.coerceAtMost(MAX_ROWS_PER_SHEET - sheetRows.size)
                                        repeat(repeat) { sheetRows += row.toList() }
                                    }
                                }
                                currentRow = null
                            }
                            "table" -> {
                                val sheetRows = rows
                                if (sheetRows != null) {
                                    sheets += TableSheet(sheetName, sheetRows, maxCols)
                                }
                                rows = null
                            }
                        }
                    }
                    event = parser.next()
                }
            }
            return sheets.ifEmpty { listOf(TableSheet("Sheet 1", emptyList(), 0)) }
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
}
