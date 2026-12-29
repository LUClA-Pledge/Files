/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.viewer.database

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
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
import me.zhanghai.android.files.viewer.common.ViewerInput

private const val PAGE_SIZE = 200

/**
 * Read-only SQLite database browser showing tables/views, row counts, DDL schemas, and
 * paginated table data.
 */
class DatabaseViewerActivity : AppActivity() {
    @Composable
    override fun Content() {
        val path = intent.extraPath
        val uri = intent.data
        if (path == null && uri == null) {
            LaunchedEffect(Unit) { finish() }
            return
        }
        DatabaseViewerScreen(path = path, uri = uri)
    }
}

private data class DbTableInfo(
    val name: String,
    val type: String,
    val sql: String,
    val rowCount: Long
)

private data class DbPageData(
    val columns: List<String>,
    val rows: List<List<String>>
)

private class OpenedDatabase(
    val db: SQLiteDatabase,
    val tables: List<DbTableInfo>,
    val handle: ViewerInput.LocalFileHandle
) : AutoCloseable {
    override fun close() {
        runCatching { db.close() }
        handle.close()
    }
}

private sealed interface DbLoadState {
    data object Loading : DbLoadState
    data class Error(val message: String) : DbLoadState
    data class Ready(val database: OpenedDatabase) : DbLoadState
}

@Composable
private fun DatabaseViewerScreen(path: Path?, uri: Uri?) {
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

    var loadState by remember(path, uri) { mutableStateOf<DbLoadState>(DbLoadState.Loading) }
    var selectedTable by remember(path, uri) { mutableStateOf<DbTableInfo?>(null) }
    var pageIndex by remember(selectedTable) { mutableIntStateOf(0) }
    var pageData by remember(selectedTable, pageIndex) { mutableStateOf<DbPageData?>(null) }
    var schemaToShow by remember { mutableStateOf<DbTableInfo?>(null) }
    var inspectedCell by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(path, uri) {
        loadState = DbLoadState.Loading
        loadState = try {
            val handle = ViewerInput.materializeToFile(context, path, uri, "db")
            val opened = withContext(Dispatchers.IO) { openReadOnlyDatabase(handle) }
            DbLoadState.Ready(opened)
        } catch (t: Throwable) {
            t.printStackTrace()
            DbLoadState.Error(t.message ?: t.toString())
        }
    }

    DisposableEffect(loadState) {
        val ready = loadState as? DbLoadState.Ready
        onDispose { ready?.database?.close() }
    }

    val ready = loadState as? DbLoadState.Ready
    LaunchedEffect(ready, selectedTable, pageIndex) {
        val db = ready?.database?.db
        val table = selectedTable
        if (db == null || table == null) {
            pageData = null
            return@LaunchedEffect
        }
        pageData = withContext(Dispatchers.IO) {
            queryTablePage(db, table.name, pageIndex * PAGE_SIZE, PAGE_SIZE)
        }
    }

    AppScaffold(
        title = selectedTable?.name ?: title.ifEmpty { stringResource(R.string.database_viewer_title) },
        subtitle = selectedTable?.let { "${it.rowCount} rows" } ?: ready?.let {
            "${it.database.tables.size} tables"
        },
        actions = {
            val table = selectedTable
            if (table != null) {
                ActionButton(
                    R.drawable.information_icon_control_normal_24dp,
                    stringResource(R.string.database_viewer_schema)
                ) { schemaToShow = table }
                ActionButton(
                    R.drawable.arrow_back_icon_white_24dp,
                    stringResource(R.string.database_viewer_tables)
                ) { selectedTable = null }
            }
        }
    ) { contentPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(contentPadding)
        ) {
            when (val state = loadState) {
                DbLoadState.Loading -> CircularProgressIndicator(
                    modifier = Modifier.align(Alignment.Center)
                )
                is DbLoadState.Error -> Text(
                    text = state.message,
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(24.dp),
                    color = MaterialTheme.colorScheme.error
                )
                is DbLoadState.Ready -> {
                    val table = selectedTable
                    if (table == null) {
                        LazyColumn(modifier = Modifier.fillMaxSize()) {
                            items(state.database.tables, key = { it.name }) { item ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { selectedTable = item }
                                        .padding(horizontal = 16.dp, vertical = 14.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = item.name,
                                            style = MaterialTheme.typography.bodyLarge,
                                            fontWeight = FontWeight.Medium
                                        )
                                        Text(
                                            text = "${item.type} · ${item.rowCount} rows",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    TextButton(onClick = { schemaToShow = item }) {
                                        Text(stringResource(R.string.database_viewer_schema))
                                    }
                                }
                                HorizontalDivider()
                            }
                        }
                    } else {
                        val data = pageData
                        if (data == null) {
                            CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
                        } else {
                            val hScroll = rememberScrollState()
                            val borderColor = MaterialTheme.colorScheme.outlineVariant
                            Column(modifier = Modifier.fillMaxSize()) {
                                Surface(color = MaterialTheme.colorScheme.surfaceContainerLow) {
                                    Row(modifier = Modifier.horizontalScroll(hScroll)) {
                                        for (col in data.columns) {
                                            Box(
                                                modifier = Modifier
                                                    .width(140.dp)
                                                    .border(0.5.dp, borderColor)
                                                    .padding(horizontal = 8.dp, vertical = 8.dp)
                                            ) {
                                                Text(
                                                    text = col,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                    fontWeight = FontWeight.SemiBold,
                                                    style = MaterialTheme.typography.bodySmall
                                                )
                                            }
                                        }
                                    }
                                }
                                HorizontalDivider()
                                LazyColumn(modifier = Modifier.weight(1f)) {
                                    itemsIndexed(data.rows) { idx, row ->
                                        val rowBg = if (idx % 2 == 1) {
                                            MaterialTheme.colorScheme.surfaceContainerLowest
                                        } else {
                                            MaterialTheme.colorScheme.surface
                                        }
                                        Row(
                                            modifier = Modifier
                                                .horizontalScroll(hScroll)
                                                .background(rowBg)
                                        ) {
                                            for (value in row) {
                                                Box(
                                                    modifier = Modifier
                                                        .width(140.dp)
                                                        .border(0.5.dp, borderColor)
                                                        .clickable { inspectedCell = value }
                                                        .padding(horizontal = 8.dp, vertical = 6.dp)
                                                ) {
                                                    Text(
                                                        text = value,
                                                        maxLines = 2,
                                                        overflow = TextOverflow.Ellipsis,
                                                        style = MaterialTheme.typography.bodySmall,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                                if (table.rowCount > PAGE_SIZE) {
                                    HorizontalDivider()
                                    val totalPages = ((table.rowCount - 1) / PAGE_SIZE).toInt() + 1
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 12.dp, vertical = 4.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        TextButton(
                                            onClick = { pageIndex = (pageIndex - 1).coerceAtLeast(0) },
                                            enabled = pageIndex > 0
                                        ) { Text(stringResource(R.string.viewer_previous_page)) }
                                        Text(
                                            text = "${pageIndex + 1} / $totalPages",
                                            style = MaterialTheme.typography.bodySmall
                                        )
                                        TextButton(
                                            onClick = {
                                                if (pageIndex + 1 < totalPages) pageIndex++
                                            },
                                            enabled = pageIndex + 1 < totalPages
                                        ) { Text(stringResource(R.string.viewer_next_page)) }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    schemaToShow?.let { info ->
        AlertDialog(
            onDismissRequest = { schemaToShow = null },
            title = { Text(info.name) },
            text = {
                Text(
                    text = info.sql.ifBlank { "(No SQL)" },
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.bodySmall
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        clipboardManager.copyText(info.sql, context)
                        schemaToShow = null
                    }
                ) { Text(stringResource(R.string.copy)) }
            },
            dismissButton = {
                TextButton(onClick = { schemaToShow = null }) {
                    Text(stringResource(android.R.string.ok))
                }
            }
        )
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

private fun openReadOnlyDatabase(handle: ViewerInput.LocalFileHandle): OpenedDatabase {
    val db = SQLiteDatabase.openDatabase(
        handle.file.absolutePath,
        null,
        SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS
    )
    try {
        val tables = ArrayList<DbTableInfo>()
        db.rawQuery(
            "SELECT name, type, sql FROM sqlite_master WHERE type IN ('table', 'view') ORDER BY name",
            null
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val name = cursor.getString(0) ?: continue
                val type = cursor.getString(1) ?: "table"
                val sql = cursor.getString(2).orEmpty()
                val escaped = name.replace("\"", "\"\"")
                val count = runCatching {
                    db.rawQuery("SELECT COUNT(*) FROM \"$escaped\"", null).use { c ->
                        if (c.moveToFirst()) c.getLong(0) else 0L
                    }
                }.getOrDefault(0L)
                tables += DbTableInfo(name, type, sql, count)
            }
        }
        return OpenedDatabase(db, tables, handle)
    } catch (t: Throwable) {
        runCatching { db.close() }
        handle.close()
        throw t
    }
}

private fun queryTablePage(
    db: SQLiteDatabase,
    tableName: String,
    offset: Int,
    limit: Int
): DbPageData {
    val escaped = tableName.replace("\"", "\"\"")
    db.rawQuery("SELECT * FROM \"$escaped\" LIMIT $limit OFFSET $offset", null).use { cursor ->
        val columns = cursor.columnNames.toList()
        val rows = ArrayList<List<String>>()
        while (cursor.moveToNext()) {
            val row = ArrayList<String>(columns.size)
            for (i in columns.indices) {
                row += when (cursor.getType(i)) {
                    Cursor.FIELD_TYPE_NULL -> "NULL"
                    Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(i).toString()
                    Cursor.FIELD_TYPE_FLOAT -> cursor.getDouble(i).toString()
                    Cursor.FIELD_TYPE_STRING -> cursor.getString(i).orEmpty()
                    Cursor.FIELD_TYPE_BLOB -> "<BLOB ${cursor.getBlob(i)?.size ?: 0} B>"
                    else -> ""
                }
            }
            rows += row
        }
        return DbPageData(columns, rows)
    }
}
