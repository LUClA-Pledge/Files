package me.zhanghai.android.files.viewer.epub

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import me.zhanghai.android.files.R
import me.zhanghai.android.files.viewer.common.ReadingProgressStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

internal enum class EpubBottomPanel {
    NONE,
    APPEARANCE,
    TYPOGRAPHY
}

internal data class EpubSearchHit(
    val chapterIndex: Int,
    val chapterTitle: String,
    val snippet: String
)

@Composable
internal fun EpubReaderHeaderBar(
    chapterTitle: String,
    textColor: Color,
    includeStatusBarInset: Boolean,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .then(if (includeStatusBarInset) Modifier.windowInsetsPadding(WindowInsets.statusBars) else Modifier)
            .padding(horizontal = 16.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = chapterTitle,
            color = textColor.copy(alpha = 0.62f),
            fontSize = 11.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
internal fun EpubReaderFooterBar(
    pageLabel: String,
    overallPercent: Int,
    textColor: Color,
    includeNavBarInset: Boolean,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var batteryPercent by remember { mutableIntStateOf(readBatteryPercent(context)) }
    var timeText by remember { mutableStateOf(formatNowTime()) }

    DisposableEffect(context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
                val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
                if (level >= 0 && scale > 0) {
                    batteryPercent = ((level * 100f) / scale).roundToInt().coerceIn(0, 100)
                }
            }
        }
        runCatching { context.registerReceiver(receiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) }
        onDispose { runCatching { context.unregisterReceiver(receiver) } }
    }

    LaunchedEffect(Unit) {
        while (true) {
            timeText = formatNowTime()
            delay(30_000L)
        }
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .then(if (includeNavBarInset) Modifier.windowInsetsPadding(WindowInsets.navigationBars) else Modifier)
            .padding(horizontal = 16.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = "$timeText  ·  ${batteryPercent}%",
            color = textColor.copy(alpha = 0.62f),
            fontSize = 11.sp
        )
        Text(
            text = "$pageLabel  ·  $overallPercent%",
            color = textColor.copy(alpha = 0.62f),
            fontSize = 11.sp
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun EpubReaderBottomControls(
    chapterIndex: Int,
    chapterCount: Int,
    chapterTitle: String,
    activePanel: EpubBottomPanel,
    config: EpubReaderConfig,
    onSelectChapter: (Int) -> Unit,
    onTogglePanel: (EpubBottomPanel) -> Unit,
    onOpenToc: () -> Unit,
    onOpenBookmarks: () -> Unit,
    onOpenSearch: () -> Unit,
    onUpdateConfig: (EpubReaderConfig) -> Unit,
    onPickCustomFont: () -> Unit,
    onResetCustomFont: () -> Unit
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.98f),
        shadowElevation = 6.dp,
        shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.navigationBars)
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            when (activePanel) {
                EpubBottomPanel.APPEARANCE -> {
                    AppearanceSubPanel(
                        config = config,
                        onUpdateConfig = onUpdateConfig
                    )
                    HorizontalDivider()
                }
                EpubBottomPanel.TYPOGRAPHY -> {
                    TypographySubPanel(
                        config = config,
                        onUpdateConfig = onUpdateConfig,
                        onPickCustomFont = onPickCustomFont,
                        onResetCustomFont = onResetCustomFont
                    )
                    HorizontalDivider()
                }
                EpubBottomPanel.NONE -> {
                    // Chapter progress slider row
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        TextButton(
                            onClick = { onSelectChapter((chapterIndex - 1).coerceAtLeast(0)) },
                            enabled = chapterIndex > 0
                        ) {
                            Text(stringResource(R.string.viewer_previous_chapter), fontSize = 12.sp)
                        }
                        if (chapterCount > 1) {
                            Slider(
                                value = chapterIndex.toFloat(),
                                onValueChange = { onSelectChapter(it.roundToInt().coerceIn(0, chapterCount - 1)) },
                                valueRange = 0f..(chapterCount - 1).toFloat(),
                                modifier = Modifier.weight(1f)
                            )
                        } else {
                            Text(
                                text = chapterTitle,
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                        }
                        TextButton(
                            onClick = { onSelectChapter((chapterIndex + 1).coerceAtMost(chapterCount - 1)) },
                            enabled = chapterIndex < chapterCount - 1
                        ) {
                            Text(stringResource(R.string.viewer_next_chapter), fontSize = 12.sp)
                        }
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically
            ) {
                BottomActionLabel(
                    text = stringResource(R.string.epub_viewer_chapters),
                    selected = false,
                    onClick = onOpenToc
                )
                BottomActionLabel(
                    text = stringResource(R.string.epub_reader_bookmarks),
                    selected = false,
                    onClick = onOpenBookmarks
                )
                BottomActionLabel(
                    text = stringResource(R.string.epub_reader_search),
                    selected = false,
                    onClick = onOpenSearch
                )
                BottomActionLabel(
                    text = stringResource(R.string.epub_reader_appearance),
                    selected = activePanel == EpubBottomPanel.APPEARANCE,
                    onClick = {
                        onTogglePanel(
                            if (activePanel == EpubBottomPanel.APPEARANCE) EpubBottomPanel.NONE
                            else EpubBottomPanel.APPEARANCE
                        )
                    }
                )
                BottomActionLabel(
                    text = stringResource(R.string.epub_reader_typography),
                    selected = activePanel == EpubBottomPanel.TYPOGRAPHY,
                    onClick = {
                        onTogglePanel(
                            if (activePanel == EpubBottomPanel.TYPOGRAPHY) EpubBottomPanel.NONE
                            else EpubBottomPanel.TYPOGRAPHY
                        )
                    }
                )
            }
        }
    }
}

@Composable
private fun BottomActionLabel(
    text: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(12.dp),
        color = if (selected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium,
            color = if (selected) {
                MaterialTheme.colorScheme.onSecondaryContainer
            } else {
                MaterialTheme.colorScheme.onSurface
            },
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AppearanceSubPanel(
    config: EpubReaderConfig,
    onUpdateConfig: (EpubReaderConfig) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        // Brightness control
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = stringResource(R.string.epub_reader_brightness),
                style = MaterialTheme.typography.labelMedium
            )
            Slider(
                value = if (config.brightnessOverride < 0f) 0.5f else config.brightnessOverride,
                onValueChange = { onUpdateConfig(config.copy(brightnessOverride = it.coerceIn(0.05f, 1f))) },
                valueRange = 0.05f..1f,
                modifier = Modifier.weight(1f)
            )
            FilterChip(
                selected = config.brightnessOverride < 0f,
                onClick = {
                    val next = if (config.brightnessOverride < 0f) 0.5f else -1f
                    onUpdateConfig(config.copy(brightnessOverride = next))
                },
                label = { Text(stringResource(R.string.epub_reader_brightness_follow_system), fontSize = 11.sp) }
            )
        }

        // Theme swatches
        val themes = listOf(
            EpubThemePreset.SYSTEM to R.string.epub_reader_theme_system,
            EpubThemePreset.PAPER_WHITE to R.string.epub_reader_theme_white,
            EpubThemePreset.WARM_SEPIA to R.string.epub_reader_theme_sepia,
            EpubThemePreset.PARCHMENT to R.string.epub_reader_theme_parchment,
            EpubThemePreset.EYE_GREEN to R.string.epub_reader_theme_green,
            EpubThemePreset.NIGHT_GRAY to R.string.epub_reader_theme_night,
            EpubThemePreset.AMOLED_BLACK to R.string.epub_reader_theme_amoled
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            for ((preset, labelRes) in themes) {
                val selected = config.themePreset == preset
                val swatchColor = preset.bgHex?.let { Color(android.graphics.Color.parseColor(it)) }
                    ?: MaterialTheme.colorScheme.surface
                val borderColor = if (selected) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.outlineVariant
                }
                Surface(
                    onClick = { onUpdateConfig(config.copy(themePreset = preset)) },
                    shape = RoundedCornerShape(10.dp),
                    color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerLow
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(16.dp)
                                .clip(CircleShape)
                                .background(swatchColor)
                                .border(1.5.dp, borderColor, CircleShape)
                        )
                        Text(
                            text = stringResource(labelRes),
                            style = MaterialTheme.typography.labelSmall
                        )
                    }
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = stringResource(R.string.epub_reader_keep_screen_on),
                style = MaterialTheme.typography.bodyMedium
            )
            Switch(
                checked = config.keepScreenOn,
                onCheckedChange = { onUpdateConfig(config.copy(keepScreenOn = it)) }
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TypographySubPanel(
    config: EpubReaderConfig,
    onUpdateConfig: (EpubReaderConfig) -> Unit,
    onPickCustomFont: () -> Unit,
    onResetCustomFont: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 320.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // Page turning mode
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = stringResource(R.string.epub_reader_page_mode),
                style = MaterialTheme.typography.labelMedium
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                val modes = listOf(
                    EpubPageMode.SLIDE to R.string.epub_reader_page_mode_slide,
                    EpubPageMode.COVER to R.string.epub_reader_page_mode_cover,
                    EpubPageMode.SCROLL to R.string.epub_reader_page_mode_scroll
                )
                for ((mode, labelRes) in modes) {
                    FilterChip(
                        selected = config.pageMode == mode,
                        onClick = { onUpdateConfig(config.copy(pageMode = mode)) },
                        label = { Text(stringResource(labelRes), fontSize = 12.sp) }
                    )
                }
            }
        }

        // Font size
        SliderRow(
            label = "${stringResource(R.string.epub_reader_font_size)} (${config.fontSizePercent}%)",
            value = config.fontSizePercent.toFloat(),
            range = 70f..220f,
            onValueChange = { onUpdateConfig(config.copy(fontSizePercent = it.roundToInt())) }
        )

        // Line spacing
        SliderRow(
            label = "${stringResource(R.string.epub_reader_line_height)} (${"%.2f".format(config.lineHeight)})",
            value = config.lineHeight,
            range = 1.25f..2.4f,
            onValueChange = { onUpdateConfig(config.copy(lineHeight = (it * 20f).roundToInt() / 20f)) }
        )

        // Paragraph spacing
        SliderRow(
            label = "${stringResource(R.string.epub_reader_para_spacing)} (${"%.1f".format(config.paragraphSpacingEm)}em)",
            value = config.paragraphSpacingEm,
            range = 0.2f..1.4f,
            onValueChange = { onUpdateConfig(config.copy(paragraphSpacingEm = (it * 10f).roundToInt() / 10f)) }
        )

        // Margins
        SliderRow(
            label = "${stringResource(R.string.epub_reader_margin)} (${config.horizontalMarginDp}dp)",
            value = config.horizontalMarginDp.toFloat(),
            range = 8f..36f,
            onValueChange = { onUpdateConfig(config.copy(horizontalMarginDp = it.roundToInt())) }
        )

        // Font weight
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = stringResource(R.string.epub_reader_font_weight),
                style = MaterialTheme.typography.labelMedium
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (w in listOf(300, 400, 500, 600)) {
                    FilterChip(
                        selected = config.fontWeight == w,
                        onClick = { onUpdateConfig(config.copy(fontWeight = w)) },
                        label = { Text("$w", fontSize = 11.sp) }
                    )
                }
            }
        }

        // Custom font import
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.epub_reader_custom_font),
                    style = MaterialTheme.typography.labelMedium
                )
                Text(
                    text = config.customFontName ?: stringResource(R.string.epub_reader_custom_font_default),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            OutlinedButton(onClick = onPickCustomFont) {
                Text(stringResource(R.string.epub_reader_custom_font_pick), fontSize = 12.sp)
            }
            if (config.customFontName != null) {
                TextButton(onClick = onResetCustomFont) {
                    Text(stringResource(R.string.epub_reader_custom_font_reset), fontSize = 12.sp)
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = stringResource(R.string.epub_reader_volume_paging),
                style = MaterialTheme.typography.bodyMedium
            )
            Switch(
                checked = config.volumeKeyPaging,
                onCheckedChange = { onUpdateConfig(config.copy(volumeKeyPaging = it)) }
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = stringResource(R.string.epub_reader_header_footer),
                style = MaterialTheme.typography.bodyMedium
            )
            Switch(
                checked = config.showHeaderFooter,
                onCheckedChange = { onUpdateConfig(config.copy(showHeaderFooter = it)) }
            )
        }
    }
}

@Composable
private fun SliderRow(
    label: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    onValueChange: (Float) -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(text = label, style = MaterialTheme.typography.labelMedium)
        Slider(
            value = value.coerceIn(range.start, range.endInclusive),
            onValueChange = onValueChange,
            valueRange = range,
            modifier = Modifier.fillMaxWidth()
        )
    }
}

@Composable
internal fun EpubTocDialog(
    chapters: List<String>,
    currentIndex: Int,
    onSelect: (Int) -> Unit,
    onDismiss: () -> Unit
) {
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = currentIndex.coerceAtLeast(0))
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("${stringResource(R.string.epub_viewer_chapters)} (${chapters.size})") },
        text = {
            LazyColumn(
                state = listState,
                modifier = Modifier.heightIn(max = 420.dp)
            ) {
                itemsIndexed(chapters) { index, title ->
                    val selected = index == currentIndex
                    Text(
                        text = title,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (selected) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurface
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                onSelect(index)
                                onDismiss()
                            }
                            .padding(vertical = 10.dp, horizontal = 4.dp)
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.close))
            }
        }
    )
}

@Composable
internal fun EpubBookmarksDialog(
    bookmarks: List<ReadingProgressStore.EpubBookmark>,
    onAddCurrent: () -> Unit,
    onSelect: (ReadingProgressStore.EpubBookmark) -> Unit,
    onDelete: (ReadingProgressStore.EpubBookmark) -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.epub_reader_bookmarks)) },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = onAddCurrent,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(stringResource(R.string.epub_reader_bookmark_add))
                }
                if (bookmarks.isEmpty()) {
                    Text(
                        text = stringResource(R.string.epub_reader_bookmarks_empty),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 12.dp)
                    )
                } else {
                    LazyColumn(modifier = Modifier.heightIn(max = 320.dp)) {
                        itemsIndexed(bookmarks) { _, bm ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        onSelect(bm)
                                        onDismiss()
                                    }
                                    .padding(vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = bm.chapterTitle.ifBlank { "Chapter ${bm.chapterIndex + 1}" },
                                        style = MaterialTheme.typography.bodyMedium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = "${(bm.fraction * 100f).roundToInt()}%",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                TextButton(onClick = { onDelete(bm) }) {
                                    Text(stringResource(R.string.delete), fontSize = 12.sp)
                                }
                            }
                            HorizontalDivider()
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.close))
            }
        }
    )
}

@Composable
internal fun EpubSearchDialog(
    query: String,
    isSearching: Boolean,
    hits: List<EpubSearchHit>,
    onQueryChange: (String) -> Unit,
    onSelectHit: (EpubSearchHit) -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.epub_reader_search)) },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = query,
                    onValueChange = onQueryChange,
                    singleLine = true,
                    placeholder = { Text(stringResource(R.string.epub_reader_search_hint)) },
                    modifier = Modifier.fillMaxWidth()
                )
                when {
                    isSearching -> Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.padding(vertical = 8.dp)
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                        Text(stringResource(R.string.search), style = MaterialTheme.typography.bodySmall)
                    }
                    query.isNotBlank() && hits.isEmpty() -> Text(
                        text = stringResource(R.string.epub_reader_search_no_results),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    hits.isNotEmpty() -> LazyColumn(modifier = Modifier.heightIn(max = 320.dp)) {
                        itemsIndexed(hits) { _, hit ->
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        onSelectHit(hit)
                                        onDismiss()
                                    }
                                    .padding(vertical = 8.dp)
                            ) {
                                Text(
                                    text = hit.chapterTitle,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.primary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Spacer(modifier = Modifier.height(2.dp))
                                Text(
                                    text = hit.snippet,
                                    style = MaterialTheme.typography.bodySmall,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            HorizontalDivider()
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.close))
            }
        }
    )
}

private fun readBatteryPercent(context: Context): Int {
    val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
    val cap = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
    return if (cap in 0..100) cap else 100
}

private fun formatNowTime(): String =
    SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
