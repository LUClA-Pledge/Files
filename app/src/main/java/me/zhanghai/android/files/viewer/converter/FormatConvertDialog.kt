package me.zhanghai.android.files.viewer.converter

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java8.nio.file.Path
import kotlinx.coroutines.launch
import me.zhanghai.android.files.R
import me.zhanghai.android.files.file.FileItem
import me.zhanghai.android.files.util.showToast
import java.nio.charset.Charset

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun FormatConvertDialog(
    files: List<FileItem>,
    outputDir: Path,
    onSuccess: () -> Unit,
    onDismissRequest: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val isMergeMode = files.size >= 2
    val primaryFile = files.firstOrNull() ?: return
    val primaryName = primaryFile.path.fileName?.toString().orEmpty()
    val baseName = remember(primaryName, isMergeMode) {
        if (isMergeMode) {
            primaryName.substringBeforeLast('.').ifBlank { "MergedBook" }
        } else {
            primaryName.substringBeforeLast('.').ifBlank { "converted" }
        }
    }
    val availableTargets = remember(primaryName, isMergeMode) {
        if (isMergeMode) listOf(TargetFormat.EPUB) else FormatConverter.supportedTargetsFor(primaryName)
    }
    if (availableTargets.isEmpty()) {
        LaunchedEffect(Unit) { onDismissRequest() }
        return
    }

    var targetFormat by remember { mutableStateOf(availableTargets.first()) }
    var outputFileName by remember { mutableStateOf(baseName) }
    var bookTitle by remember { mutableStateOf(baseName) }
    var author by remember { mutableStateOf("") }
    var selectedCharsetIndex by remember { mutableStateOf(0) }
    var splitPreset by remember { mutableStateOf(SplitPreset.AUTO) }
    var customRegex by remember { mutableStateOf("") }
    var collapseBlankLines by remember { mutableStateOf(true) }

    val showTxtOptions = !isMergeMode && FormatConverter.isTxtSource(primaryName) && targetFormat == TargetFormat.EPUB
    val showEpubMeta = targetFormat == TargetFormat.EPUB

    var previewLoading by remember { mutableStateOf(false) }
    var previewDetectedCharset by remember { mutableStateOf<Charset?>(null) }
    var previewPlan by remember { mutableStateOf<SplitPlan?>(null) }
    var previewError by remember { mutableStateOf<String?>(null) }

    var isConverting by remember { mutableStateOf(false) }
    var progress by remember { mutableFloatStateOf(0f) }
    var errorMessage by remember { mutableStateOf<String?>(null) }

    val overrideCharset = EncodingDetector.COMMON_CHARSETS.getOrNull(selectedCharsetIndex)?.second

    LaunchedEffect(showTxtOptions, overrideCharset, splitPreset, customRegex) {
        if (!showTxtOptions) return@LaunchedEffect
        if (splitPreset == SplitPreset.CUSTOM_REGEX && customRegex.isBlank()) {
            previewPlan = null
            previewError = null
            return@LaunchedEffect
        }
        previewLoading = true
        previewError = null
        try {
            val (detected, plan) = FormatConverter.previewTxtSplit(
                context = context,
                sourcePath = primaryFile.path,
                overrideCharset = overrideCharset,
                preset = splitPreset,
                customRegex = customRegex.takeIf { it.isNotBlank() }
            )
            previewDetectedCharset = detected
            previewPlan = plan
        } catch (t: Throwable) {
            previewError = t.message ?: t.toString()
            previewPlan = null
        } finally {
            previewLoading = false
        }
    }

    AlertDialog(
        onDismissRequest = { if (!isConverting) onDismissRequest() },
        title = {
            Text(
                stringResource(
                    if (isMergeMode) R.string.format_convert_merge_title
                    else R.string.format_convert_title
                )
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 460.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (isMergeMode) {
                    Text(
                        text = stringResource(R.string.format_convert_merge_count_format, files.size),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                if (availableTargets.size > 1) {
                    Text(
                        text = stringResource(R.string.format_convert_target_format),
                        style = MaterialTheme.typography.labelLarge
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for (fmt in availableTargets) {
                            FilterChip(
                                selected = targetFormat == fmt,
                                onClick = { targetFormat = fmt },
                                enabled = !isConverting,
                                label = { Text(fmt.label) }
                            )
                        }
                    }
                }

                OutlinedTextField(
                    value = outputFileName,
                    onValueChange = { outputFileName = it },
                    enabled = !isConverting,
                    singleLine = true,
                    label = { Text(stringResource(R.string.format_convert_output_name)) },
                    suffix = { Text(".${targetFormat.extension}") },
                    modifier = Modifier.fillMaxWidth()
                )

                if (showEpubMeta) {
                    OutlinedTextField(
                        value = bookTitle,
                        onValueChange = { bookTitle = it },
                        enabled = !isConverting,
                        singleLine = true,
                        label = { Text(stringResource(R.string.format_convert_book_title)) },
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = author,
                        onValueChange = { author = it },
                        enabled = !isConverting,
                        singleLine = true,
                        label = { Text(stringResource(R.string.format_convert_author_optional)) },
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                if (showTxtOptions) {
                    Text(
                        text = stringResource(R.string.format_convert_encoding),
                        style = MaterialTheme.typography.labelLarge
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        EncodingDetector.COMMON_CHARSETS.forEachIndexed { idx, (label, _) ->
                            val chipText = if (idx == 0 && previewDetectedCharset != null) {
                                "${stringResource(R.string.format_convert_encoding_auto)} (${previewDetectedCharset!!.name()})"
                            } else if (idx == 0) {
                                stringResource(R.string.format_convert_encoding_auto)
                            } else {
                                label
                            }
                            FilterChip(
                                selected = selectedCharsetIndex == idx,
                                onClick = { selectedCharsetIndex = idx },
                                enabled = !isConverting,
                                label = { Text(chipText) }
                            )
                        }
                    }

                    Text(
                        text = stringResource(R.string.format_convert_split_rule),
                        style = MaterialTheme.typography.labelLarge
                    )
                    val presetItems = listOf(
                        SplitPreset.AUTO to R.string.format_convert_preset_auto,
                        SplitPreset.STANDARD_ONLY to R.string.format_convert_preset_standard,
                        SplitPreset.INCLUDE_NUMERIC to R.string.format_convert_preset_numeric,
                        SplitPreset.NONE to R.string.format_convert_preset_none,
                        SplitPreset.CUSTOM_REGEX to R.string.format_convert_preset_custom
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        for ((preset, labelRes) in presetItems) {
                            FilterChip(
                                selected = splitPreset == preset,
                                onClick = { splitPreset = preset },
                                enabled = !isConverting,
                                label = { Text(stringResource(labelRes)) }
                            )
                        }
                    }

                    if (splitPreset == SplitPreset.CUSTOM_REGEX) {
                        OutlinedTextField(
                            value = customRegex,
                            onValueChange = { customRegex = it },
                            enabled = !isConverting,
                            singleLine = true,
                            label = { Text(stringResource(R.string.format_convert_custom_regex_hint)) },
                            modifier = Modifier.fillMaxWidth()
                        )
                    }

                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            when {
                                previewLoading -> Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.padding(2.dp))
                                    Text(
                                        text = stringResource(R.string.format_convert_previewing),
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                }
                                previewError != null -> Text(
                                    text = previewError!!,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error
                                )
                                previewPlan != null -> {
                                    val plan = previewPlan!!
                                    Text(
                                        text = stringResource(
                                            R.string.format_convert_preview_count_format,
                                            plan.chapters.size
                                        ),
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                    val head = plan.chapters.take(4)
                                    val tail = if (plan.chapters.size > 6) plan.chapters.takeLast(2) else emptyList()
                                    for (ch in head) {
                                        Text(
                                            text = "• ${ch.title}",
                                            style = MaterialTheme.typography.bodySmall,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    if (tail.isNotEmpty()) {
                                        Text(
                                            text = "  …",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                        for (ch in tail) {
                                            Text(
                                                text = "• ${ch.title}",
                                                style = MaterialTheme.typography.bodySmall,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Checkbox(
                            checked = collapseBlankLines,
                            onCheckedChange = { collapseBlankLines = it },
                            enabled = !isConverting
                        )
                        Text(
                            text = stringResource(R.string.format_convert_collapse_blanks),
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                }

                if (isConverting) {
                    HorizontalDivider()
                    LinearProgressIndicator(
                        progress = { progress.coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text(
                        text = stringResource(R.string.format_convert_in_progress),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                if (errorMessage != null) {
                    Text(
                        text = errorMessage!!,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !isConverting && outputFileName.isNotBlank(),
                onClick = {
                    isConverting = true
                    errorMessage = null
                    progress = 0.05f
                    scope.launch {
                        try {
                            val opts = ConvertOptions(
                                targetFormat = targetFormat,
                                outputFileName = outputFileName.trim(),
                                bookTitle = bookTitle.trim().ifBlank { outputFileName.trim() },
                                author = author.trim(),
                                overrideCharset = overrideCharset,
                                splitPreset = splitPreset,
                                customRegex = customRegex.takeIf { it.isNotBlank() },
                                collapseBlankLines = collapseBlankLines
                            )
                            val result = if (isMergeMode) {
                                FormatConverter.mergeFilesToEpub(
                                    context = context,
                                    sourcePaths = files.map { it.path },
                                    outputDir = outputDir,
                                    options = opts,
                                    onProgress = { progress = it }
                                )
                            } else {
                                FormatConverter.convertSingle(
                                    context = context,
                                    sourcePath = primaryFile.path,
                                    outputDir = outputDir,
                                    options = opts,
                                    onProgress = { progress = it }
                                )
                            }
                            context.showToast(
                                context.getString(
                                    R.string.format_convert_success_format,
                                    result.outputPath.fileName.toString(),
                                    result.chapterCount
                                )
                            )
                            onSuccess()
                            onDismissRequest()
                        } catch (t: Throwable) {
                            t.printStackTrace()
                            errorMessage = t.message ?: t.toString()
                            isConverting = false
                        }
                    }
                }
            ) {
                Text(stringResource(R.string.format_convert_start))
            }
        },
        dismissButton = {
            TextButton(
                enabled = !isConverting,
                onClick = onDismissRequest
            ) {
                Text(stringResource(android.R.string.cancel))
            }
        }
    )
}
