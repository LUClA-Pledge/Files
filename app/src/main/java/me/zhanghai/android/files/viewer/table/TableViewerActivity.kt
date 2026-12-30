package me.zhanghai.android.files.viewer.table

import android.net.Uri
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
import me.zhanghai.android.files.viewer.common.DocumentParseSupport
import me.zhanghai.android.files.viewer.common.LegacyXlsReader
import me.zhanghai.android.files.viewer.common.ParsedTableSheet
import me.zhanghai.android.files.viewer.common.ViewerInput
import me.zhanghai.android.files.viewer.text.detectCharset
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.InputStreamReader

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

private typealias TableSheet = ParsedTableSheet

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
                    withContext(Dispatchers.IO) { DocumentParseSupport.readXlsxSheets(handle.file) }
                }
                isXls -> ViewerInput.materializeToFile(context, path, uri, "xls").use { handle ->
                    withContext(Dispatchers.IO) {
                        LegacyXlsReader.readSheets(handle.file).map { s ->
                            TableSheet(s.name, s.rows, s.columnCount)
                        }
                    }
                }
                isOds -> ViewerInput.materializeToFile(context, path, uri, "ods").use { handle ->
                    withContext(Dispatchers.IO) { DocumentParseSupport.readOdsSheets(handle.file) }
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
        val (rows, maxCols) = DocumentParseSupport.parseDelimitedRows(
            text = text,
            delimiter = delimiter,
            maxRows = MAX_ROWS
        )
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
