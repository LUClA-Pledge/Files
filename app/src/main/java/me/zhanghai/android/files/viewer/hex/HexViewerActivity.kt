/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.viewer.hex

import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java8.nio.file.Path
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.zhanghai.android.files.R
import me.zhanghai.android.files.app.AppActivity
import me.zhanghai.android.files.file.asFileSize
import me.zhanghai.android.files.ui.ActionButton
import me.zhanghai.android.files.ui.AppScaffold
import me.zhanghai.android.files.ui.TextFieldDialog
import me.zhanghai.android.files.ui.queryDisplayName
import me.zhanghai.android.files.util.extraPath
import me.zhanghai.android.files.util.showToast
import me.zhanghai.android.files.viewer.common.ViewerInput
import java.io.RandomAccessFile
import kotlin.math.min

private const val BYTES_PER_ROW = 16
private const val PAGE_BYTES = 64 * 1024 // 64 KB per page (4096 rows)

/**
 * Windowed Hex + ASCII binary viewer capable of opening arbitrarily large files without OOM.
 */
class HexViewerActivity : AppActivity() {
    @Composable
    override fun Content() {
        val path = intent.extraPath
        val uri = intent.data
        if (path == null && uri == null) {
            LaunchedEffect(Unit) { finish() }
            return
        }
        HexViewerScreen(path = path, uri = uri)
    }
}

private data class HexRow(
    val offset: Long,
    val hexPart: String,
    val asciiPart: String
)

private sealed interface HexLoadState {
    data object Loading : HexLoadState
    data class Error(val message: String) : HexLoadState
    data class Ready(
        val handle: ViewerInput.LocalFileHandle,
        val fileLength: Long
    ) : HexLoadState
}

@Composable
private fun HexViewerScreen(path: Path?, uri: Uri?) {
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

    var loadState by remember(path, uri) { mutableStateOf<HexLoadState>(HexLoadState.Loading) }
    var pageOffset by remember(path, uri) { mutableLongStateOf(0L) }
    var rows by remember(path, uri) { mutableStateOf<List<HexRow>>(emptyList()) }
    var isJumpDialogShown by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    val horizontalScrollState = rememberScrollState()
    val coroutineScope = rememberCoroutineScope()

    LaunchedEffect(path, uri) {
        loadState = HexLoadState.Loading
        loadState = try {
            val handle = ViewerInput.materializeToFile(context, path, uri, "bin")
            HexLoadState.Ready(handle, handle.file.length())
        } catch (t: Throwable) {
            t.printStackTrace()
            HexLoadState.Error(t.message ?: t.toString())
        }
    }

    DisposableEffect(loadState) {
        val ready = loadState as? HexLoadState.Ready
        onDispose { ready?.handle?.close() }
    }

    LaunchedEffect(loadState, pageOffset) {
        val ready = loadState as? HexLoadState.Ready ?: return@LaunchedEffect
        rows = withContext(Dispatchers.IO) {
            readHexPage(ready.handle.file, pageOffset, ready.fileLength)
        }
        listState.scrollToItem(0)
    }

    val ready = loadState as? HexLoadState.Ready
    val totalSize = ready?.fileLength ?: 0L
    val subtitle = if (ready != null) {
        val sizeText = totalSize.asFileSize().formatHumanReadable(context)
        val endOffset = min(pageOffset + PAGE_BYTES, totalSize)
        "$sizeText · 0x${pageOffset.toString(16).uppercase()} - 0x${endOffset.toString(16).uppercase()}"
    } else {
        null
    }

    AppScaffold(
        title = title.ifEmpty { stringResource(R.string.hex_viewer_title) },
        subtitle = subtitle,
        actions = {
            if (ready != null) {
                ActionButton(
                    R.drawable.navigate_to_icon_control_normal_24dp,
                    stringResource(R.string.hex_viewer_jump_offset)
                ) { isJumpDialogShown = true }
            }
        }
    ) { contentPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(contentPadding)
        ) {
            when (val state = loadState) {
                HexLoadState.Loading -> CircularProgressIndicator(
                    modifier = Modifier.align(Alignment.Center)
                )
                is HexLoadState.Error -> Text(
                    text = state.message,
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(24.dp),
                    color = MaterialTheme.colorScheme.error
                )
                is HexLoadState.Ready -> {
                    Column(modifier = Modifier.fillMaxSize()) {
                        Surface(color = MaterialTheme.colorScheme.surfaceContainerLow) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(horizontalScrollState)
                                    .padding(horizontal = 12.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "OFFSET    00 01 02 03 04 05 06 07  08 09 0A 0B 0C 0D 0E 0F   ASCII",
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 11.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        HorizontalDivider()
                        LazyColumn(
                            state = listState,
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                .horizontalScroll(horizontalScrollState)
                        ) {
                            items(rows, key = { it.offset }) { row ->
                                Row(
                                    modifier = Modifier
                                        .padding(horizontal = 12.dp, vertical = 2.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = "%08X".format(row.offset),
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 12.sp,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                    Spacer(modifier = Modifier.width(10.dp))
                                    Text(
                                        text = row.hexPart,
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 12.sp,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                    Spacer(modifier = Modifier.width(12.dp))
                                    Text(
                                        text = row.asciiPart,
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 12.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier
                                            .background(MaterialTheme.colorScheme.surfaceContainerLow)
                                            .padding(horizontal = 4.dp)
                                    )
                                }
                            }
                        }
                        if (state.fileLength > PAGE_BYTES) {
                            HorizontalDivider()
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 4.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                TextButton(
                                    onClick = { pageOffset = (pageOffset - PAGE_BYTES).coerceAtLeast(0L) },
                                    enabled = pageOffset > 0L
                                ) { Text(stringResource(R.string.viewer_previous_page)) }
                                val currentPage = (pageOffset / PAGE_BYTES) + 1
                                val totalPages = ((state.fileLength - 1) / PAGE_BYTES) + 1
                                Text(
                                    text = "$currentPage / $totalPages",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                TextButton(
                                    onClick = {
                                        val next = pageOffset + PAGE_BYTES
                                        if (next < state.fileLength) {
                                            pageOffset = next
                                        }
                                    },
                                    enabled = pageOffset + PAGE_BYTES < state.fileLength
                                ) { Text(stringResource(R.string.viewer_next_page)) }
                            }
                        }
                    }
                }
            }
        }
    }

    if (isJumpDialogShown && ready != null) {
        TextFieldDialog(
            title = stringResource(R.string.hex_viewer_jump_offset),
            initialText = pageOffset.toString(16).uppercase(),
            keyboardType = KeyboardType.Ascii,
            validate = { input ->
                val cleaned = input.trim().removePrefix("0x").removePrefix("0X")
                val parsed = cleaned.toLongOrNull(16)
                when {
                    parsed == null || parsed < 0L -> context.getString(R.string.hex_viewer_invalid_offset)
                    parsed >= ready.fileLength && ready.fileLength > 0L ->
                        context.getString(R.string.hex_viewer_invalid_offset)
                    else -> null
                }
            },
            onConfirm = { input ->
                val cleaned = input.trim().removePrefix("0x").removePrefix("0X")
                val target = cleaned.toLongOrNull(16)
                if (target != null) {
                    val alignedPage = (target / PAGE_BYTES) * PAGE_BYTES
                    val rowInPage = ((target - alignedPage) / BYTES_PER_ROW).toInt()
                    pageOffset = alignedPage
                    coroutineScope.launch { listState.scrollToItem(rowInPage) }
                } else {
                    context.showToast(R.string.hex_viewer_invalid_offset)
                }
            },
            onDismissRequest = { isJumpDialogShown = false }
        )
    }
}

private fun readHexPage(file: java.io.File, offset: Long, fileLength: Long): List<HexRow> {
    if (fileLength <= 0L || offset >= fileLength) {
        return emptyList()
    }
    val toRead = min(PAGE_BYTES.toLong(), fileLength - offset).toInt()
    val buffer = ByteArray(toRead)
    RandomAccessFile(file, "r").use { raf ->
        raf.seek(offset)
        var readTotal = 0
        while (readTotal < toRead) {
            val n = raf.read(buffer, readTotal, toRead - readTotal)
            if (n == -1) break
            readTotal += n
        }
        val rows = ArrayList<HexRow>((readTotal + BYTES_PER_ROW - 1) / BYTES_PER_ROW)
        var pos = 0
        val hexBuilder = StringBuilder(BYTES_PER_ROW * 3 + 2)
        val asciiBuilder = StringBuilder(BYTES_PER_ROW)
        while (pos < readTotal) {
            hexBuilder.setLength(0)
            asciiBuilder.setLength(0)
            val rowEnd = min(pos + BYTES_PER_ROW, readTotal)
            for (i in 0 until BYTES_PER_ROW) {
                if (i == 8) hexBuilder.append(' ')
                if (pos + i < rowEnd) {
                    val b = buffer[pos + i].toInt() and 0xFF
                    hexBuilder.append(HEX_CHARS[b ushr 4]).append(HEX_CHARS[b and 0x0F]).append(' ')
                    asciiBuilder.append(if (b in 0x20..0x7E) b.toChar() else '.')
                } else {
                    hexBuilder.append("   ")
                    asciiBuilder.append(' ')
                }
            }
            rows += HexRow(
                offset = offset + pos,
                hexPart = hexBuilder.toString().trimEnd(),
                asciiPart = asciiBuilder.toString()
            )
            pos += BYTES_PER_ROW
        }
        return rows
    }
}

private val HEX_CHARS = "0123456789ABCDEF".toCharArray()
