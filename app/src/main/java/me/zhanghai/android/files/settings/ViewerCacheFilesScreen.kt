/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.settings

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java8.nio.file.Paths
import kotlinx.coroutines.launch
import kotlinx.parcelize.Parcelize
import me.zhanghai.android.files.R
import me.zhanghai.android.files.app.Destination
import me.zhanghai.android.files.file.MimeType
import me.zhanghai.android.files.file.asFileSize
import me.zhanghai.android.files.file.fileProviderUri
import me.zhanghai.android.files.file.guessFromPath
import me.zhanghai.android.files.file.iconRes
import me.zhanghai.android.files.filelist.resolveBuiltInViewerClass
import me.zhanghai.android.files.ui.ActionButton
import me.zhanghai.android.files.ui.AppScaffold
import me.zhanghai.android.files.util.createViewIntent
import me.zhanghai.android.files.util.extraPath
import me.zhanghai.android.files.util.showToast
import me.zhanghai.android.files.util.startActivitySafe
import me.zhanghai.android.files.viewer.common.ViewerInput
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Parcelize
data object ViewerCacheFilesDestination : Destination {
    @Composable
    override fun Content() {
        ViewerCacheFilesScreen()
    }
}

@Composable
private fun ViewerCacheFilesScreen() {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    var entries by remember { mutableStateOf<List<ViewerInput.CachedFileEntry>?>(null) }
    var isConfirmClearShown by remember { mutableStateOf(false) }

    suspend fun reload() {
        entries = ViewerInput.listCachedFiles(context)
    }

    LaunchedEffect(Unit) {
        reload()
    }

    val list = entries
    val totalBytes = remember(list) { list?.sumOf { it.size } ?: 0L }

    AppScaffold(
        title = stringResource(R.string.settings_viewer_cache_files_title),
        actions = {
            if (!list.isNullOrEmpty()) {
                ActionButton(
                    iconRes = R.drawable.delete_icon_control_normal_24dp,
                    contentDescription = stringResource(R.string.settings_viewer_cache_clear)
                ) {
                    isConfirmClearShown = true
                }
            }
        }
    ) { contentPadding ->
        when {
            list == null -> {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(contentPadding),
                    contentAlignment = Alignment.Center
                ) {
                    CircularProgressIndicator()
                }
            }
            list.isEmpty() -> {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(contentPadding),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = stringResource(R.string.settings_viewer_cache_files_empty),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            else -> {
                val timeFormatter = remember {
                    SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
                }
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(
                        top = contentPadding.calculateTopPadding(),
                        bottom = contentPadding.calculateBottomPadding() + 16.dp
                    )
                ) {
                    item(key = "summary") {
                        val sizeText = remember(totalBytes, context) {
                            totalBytes.asFileSize().formatHumanReadable(context)
                        }
                        Text(
                            text = stringResource(
                                R.string.settings_viewer_cache_files_summary_format,
                                list.size,
                                sizeText
                            ),
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary
                        )
                        HorizontalDivider()
                    }
                    items(list, key = { it.file.absolutePath }) { entry ->
                        CachedFileRow(
                            entry = entry,
                            timeFormatter = timeFormatter,
                            onOpen = { openCachedFile(context, entry) },
                            onDelete = {
                                coroutineScope.launch {
                                    ViewerInput.deleteCachedFile(context, entry.file)
                                    reload()
                                    context.showToast(R.string.settings_viewer_cache_delete_file_success)
                                }
                            }
                        )
                    }
                }
            }
        }
    }

    if (isConfirmClearShown) {
        val totalText = totalBytes.asFileSize().formatHumanReadable(context)
        AlertDialog(
            onDismissRequest = { isConfirmClearShown = false },
            title = { Text(stringResource(R.string.settings_viewer_cache_clear)) },
            text = {
                Text(
                    stringResource(
                        R.string.settings_viewer_cache_files_summary_format,
                        list?.size ?: 0,
                        totalText
                    )
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        isConfirmClearShown = false
                        coroutineScope.launch {
                            val freed = ViewerInput.clearCache(context)
                            reload()
                            context.showToast(
                                context.getString(
                                    R.string.settings_viewer_cache_cleared_format,
                                    freed.asFileSize().formatHumanReadable(context)
                                )
                            )
                        }
                    }
                ) { Text(stringResource(android.R.string.ok)) }
            },
            dismissButton = {
                TextButton(onClick = { isConfirmClearShown = false }) {
                    Text(stringResource(android.R.string.cancel))
                }
            }
        )
    }
}

@Composable
private fun CachedFileRow(
    entry: ViewerInput.CachedFileEntry,
    timeFormatter: SimpleDateFormat,
    onOpen: () -> Unit,
    onDelete: () -> Unit
) {
    val context = LocalContext.current
    val mimeType = remember(entry.displayName) { MimeType.guessFromPath(entry.displayName) }
    val sizeText = remember(entry.size, context) {
        entry.size.asFileSize().formatHumanReadable(context)
    }
    val timeText = remember(entry.lastAccessedAt) {
        if (entry.lastAccessedAt > 0L) timeFormatter.format(Date(entry.lastAccessedAt)) else ""
    }
    val typeLabel = stringResource(
        if (entry.isOpenCache) {
            R.string.settings_viewer_cache_source_open_cache
        } else {
            R.string.settings_viewer_cache_source_viewer_cache
        }
    )

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpen)
            .padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            painter = painterResource(mimeType.iconRes),
            contentDescription = null,
            modifier = Modifier.size(28.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.width(16.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = entry.displayName,
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = buildString {
                    append(sizeText)
                    if (timeText.isNotEmpty()) {
                        append(" · ")
                        append(timeText)
                    }
                    append(" · ")
                    append(typeLabel)
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (!entry.sourcePath.isNullOrBlank()) {
                Text(
                    text = entry.sourcePath,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (entry.sourceCount > 1) {
                Spacer(modifier = Modifier.height(4.dp))
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer
                ) {
                    Text(
                        text = stringResource(
                            R.string.settings_viewer_cache_dedup_count_format,
                            entry.sourceCount
                        ),
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer
                    )
                }
            }
        }
        IconButton(onClick = onDelete) {
            Icon(
                painter = painterResource(R.drawable.delete_icon_control_normal_24dp),
                contentDescription = stringResource(R.string.delete),
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

private fun openCachedFile(context: Context, entry: ViewerInput.CachedFileEntry) {
    if (!entry.file.isFile) return
    val localPath = Paths.get(entry.file.path)
    val mimeType = MimeType.guessFromPath(entry.displayName)
    val builtInClass = resolveBuiltInViewerClass(mimeType)
    val intent = localPath.fileProviderUri.createViewIntent(mimeType).apply {
        extraPath = localPath
        if (builtInClass != null) {
            setClass(context, builtInClass)
        }
    }
    context.startActivitySafe(intent)
}
