/*
 * Copyright (c) 2018 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.settings

import android.icu.text.ListFormatter
import android.os.Build
import android.text.TextUtils
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.zhanghai.android.files.R
import kotlinx.parcelize.Parcelize
import me.zhanghai.android.files.app.AppActivity
import me.zhanghai.android.files.app.CrashReportActivity
import me.zhanghai.android.files.app.CrashReporter
import me.zhanghai.android.files.app.Destination
import me.zhanghai.android.files.app.LocalNavigator
import me.zhanghai.android.files.file.asFileSize
import me.zhanghai.android.files.filejob.FileJobService
import me.zhanghai.android.files.filelist.OpenApkDefaultAction
import me.zhanghai.android.files.filelist.RemoteDirectoryCache
import me.zhanghai.android.files.filelist.RemoteDirectoryOpenMode
import me.zhanghai.android.files.navigation.SidebarEntries
import me.zhanghai.android.files.provider.root.RootStrategy
import me.zhanghai.android.files.storage.RemoteStorageQuotaManager
import me.zhanghai.android.files.storage.RemoteStorageQuotaSupport
import me.zhanghai.android.files.theme.NeutralAppBar
import me.zhanghai.android.files.theme.custom.LauncherIconPreferences
import me.zhanghai.android.files.theme.custom.ThemeColorPreference
import me.zhanghai.android.files.theme.night.NightMode
import me.zhanghai.android.files.ui.AppScaffold
import me.zhanghai.android.files.ui.BottomSheetListPreference
import me.zhanghai.android.files.ui.DialogListPreference
import me.zhanghai.android.files.ui.Preference
import me.zhanghai.android.files.ui.PreferenceCategory
import me.zhanghai.android.files.ui.SwitchPreference
import me.zhanghai.android.files.util.showToast
import me.zhanghai.android.files.viewer.common.ViewerInput
import java.nio.charset.Charset
import java.util.Locale
import kotlin.math.roundToInt

/** The settings opened from another app, like from the app info of the system settings. */
class SettingsActivity : AppActivity() {
    @Composable
    override fun Content() {
        SettingsDestination.Content()
    }
}

@Parcelize
data object SettingsDestination : Destination {
    @Composable
    override fun Content() {
        SettingsScreen()
    }
}

@Composable
private fun SettingsScreen() {
    val navigator = LocalNavigator.current
    AppScaffold(title = stringResource(R.string.settings_title)) { contentPadding ->
        Column(
            modifier = Modifier
                .verticalScroll(rememberScrollState())
                .padding(contentPadding)
        ) {
            Preference(
                title = stringResource(R.string.settings_category_appearance_title),
                icon = painterResource(R.drawable.dark_mode_icon_white_24dp),
                summary = stringResource(R.string.settings_category_appearance_summary),
                onClick = { navigator.navigate(AppearanceSettingsDestination) }
            )
            Preference(
                title = stringResource(R.string.settings_category_browsing_title),
                icon = painterResource(R.drawable.home_icon_white_24dp),
                summary = stringResource(R.string.settings_category_browsing_summary),
                onClick = { navigator.navigate(BrowsingSettingsDestination) }
            )
            Preference(
                title = stringResource(R.string.settings_category_viewers_title),
                icon = painterResource(R.drawable.video_icon_white_24dp),
                summary = stringResource(R.string.settings_category_viewers_summary),
                onClick = { navigator.navigate(ViewersSettingsDestination) }
            )
            Preference(
                title = stringResource(R.string.settings_category_remote_title),
                icon = painterResource(R.drawable.cloud_icon_white_24dp),
                summary = stringResource(R.string.settings_category_remote_summary),
                onClick = { navigator.navigate(RemoteSettingsDestination) }
            )
            Preference(
                title = stringResource(R.string.settings_category_advanced_title),
                icon = painterResource(R.drawable.tune_icon_control_normal_24dp),
                summary = stringResource(R.string.settings_category_advanced_summary),
                onClick = { navigator.navigate(AdvancedSettingsDestination) }
            )
            Preference(
                title = stringResource(R.string.settings_backup_title),
                icon = painterResource(R.drawable.save_icon_white_24dp),
                summary = stringResource(R.string.settings_category_backup_summary),
                onClick = { navigator.navigate(BackupSettingsDestination) }
            )
        }
    }
}

@Composable
private fun SettingsSubScreen(
    titleRes: Int,
    content: @Composable () -> Unit
) {
    AppScaffold(title = stringResource(titleRes)) { contentPadding ->
        Column(
            modifier = Modifier
                .verticalScroll(rememberScrollState())
                .padding(contentPadding)
        ) {
            content()
        }
    }
}

@Parcelize
private data object AppearanceSettingsDestination : Destination {
    @Composable
    override fun Content() {
        SettingsSubScreen(R.string.settings_category_appearance_title) {
            LocalePreference()
            ThemeColorPreference()
            LauncherIconPreferences()
            NightModePreference()
            SettingSwitchPreference(
                Settings.BLACK_NIGHT_MODE, stringResource(R.string.settings_black_night_mode),
                icon = painterResource(R.drawable.dark_mode_icon_white_24dp)
            )
            NeutralAppBarPreference()
            SettingSwitchPreference(
                Settings.EDGE_TO_EDGE, stringResource(R.string.settings_edge_to_edge_title),
                stringResource(R.string.settings_edge_to_edge_summary),
                icon = painterResource(R.drawable.fullscreen_icon_white_24dp)
            )
            SettingSwitchPreference(
                Settings.FILE_LIST_ANIMATION,
                stringResource(R.string.settings_file_list_animation_title),
                icon = painterResource(R.drawable.animation_icon_white_24dp)
            )
        }
    }
}

@Parcelize
private data object BrowsingSettingsDestination : Destination {
    @Composable
    override fun Content() {
        SettingsSubScreen(R.string.settings_category_browsing_title) {
            PathPreference(
                Settings.FILE_LIST_DEFAULT_DIRECTORY,
                stringResource(R.string.settings_default_directory_title),
                icon = painterResource(R.drawable.home_icon_white_24dp)
            )
            SidebarPreference()
            BookmarkDirectoriesPreference()
            FileNameEllipsizePreference()
            SettingSwitchPreference(
                Settings.BREADCRUMB_KEEP_VISITED_SUBDIRECTORIES,
                stringResource(R.string.settings_breadcrumb_keep_visited_subdirectories_title),
                stringResource(R.string.settings_breadcrumb_keep_visited_subdirectories_summary),
                icon = painterResource(R.drawable.subdirectory_icon_white_24dp)
            )
            SettingSwitchPreference(
                Settings.DOUBLE_BACK_TO_EXIT,
                stringResource(R.string.settings_double_back_to_exit_title),
                icon = painterResource(R.drawable.arrow_back_icon_white_24dp)
            )
        }
    }
}

@Parcelize
private data object ViewersSettingsDestination : Destination {
    @Composable
    override fun Content() {
        SettingsSubScreen(R.string.settings_category_viewers_title) {
            DefaultAppsPreference()
            OpenApkDefaultActionPreference()
            SettingSwitchPreference(
                Settings.VIDEO_AUTO_PLAY,
                stringResource(R.string.settings_video_auto_play_title),
                stringResource(R.string.settings_video_auto_play_summary),
                icon = painterResource(R.drawable.video_icon_white_24dp)
            )
            SettingSwitchPreference(
                Settings.HTML_VIEWER_FULLSCREEN,
                stringResource(R.string.settings_html_viewer_fullscreen_title),
                stringResource(R.string.settings_html_viewer_fullscreen_summary),
                icon = painterResource(R.drawable.fullscreen_icon_white_24dp)
            )
            SettingSwitchPreference(
                Settings.IMAGE_PAGER_DEPTH_TRANSITION,
                stringResource(R.string.settings_image_pager_depth_transition_title),
                stringResource(R.string.settings_image_pager_depth_transition_summary),
                icon = painterResource(R.drawable.file_image_icon)
            )
            ViewerCachePreference()
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
                SettingSwitchPreference(
                    Settings.SHOW_PDF_THUMBNAIL_PRE_28,
                    stringResource(R.string.settings_show_pdf_thumbnail_pre_28_title),
                    stringResource(R.string.settings_show_pdf_thumbnail_pre_28_summary),
                    icon = painterResource(R.drawable.document_icon_white_24dp)
                )
            }
        }
    }
}

@Parcelize
private data object RemoteSettingsDestination : Destination {
    @Composable
    override fun Content() {
        SettingsSubScreen(R.string.settings_category_remote_title) {
            RemoteStorageQuotaPreference()
            RemoteDirectoryOpenModePreference()
            RemoteDirectoryCachePreference()
            SettingSwitchPreference(
                Settings.READ_REMOTE_FILES_FOR_THUMBNAIL,
                stringResource(R.string.settings_read_remote_files_for_thumbnail_title),
                icon = painterResource(R.drawable.image_icon_white_24dp)
            )
        }
    }
}

@Parcelize
private data object AdvancedSettingsDestination : Destination {
    @Composable
    override fun Content() {
        SettingsSubScreen(R.string.settings_category_advanced_title) {
            RootStrategyPreference()
            SystemFilePickerPreference()
            ArchiveFileNameEncodingPreference()
            CrashReportsPreference()
        }
    }
}

@Composable
private fun CrashReportsPreference() {
    val context = LocalContext.current
    val navigator = LocalNavigator.current
    var reportCount by remember { mutableStateOf(0) }
    LaunchedEffect(Unit) {
        reportCount = withContext(Dispatchers.IO) { CrashReporter.listReports(context).size }
    }
    Preference(
        title = stringResource(R.string.settings_crash_reports_title),
        icon = painterResource(R.drawable.document_icon_white_24dp),
        summary = if (reportCount == 0) {
            stringResource(R.string.settings_crash_reports_summary_empty)
        } else {
            stringResource(R.string.settings_crash_reports_summary_count_format, reportCount)
        },
        onClick = { navigator.navigate(CrashReportsDestination) }
    )
}

@Parcelize
private data object CrashReportsDestination : Destination {
    @Composable
    override fun Content() {
        CrashReportsScreen()
    }
}

@Composable
private fun CrashReportsScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var reports by remember { mutableStateOf<List<Pair<java.io.File, String>>>(emptyList()) }
    LaunchedEffect(Unit) {
        reports = withContext(Dispatchers.IO) {
            CrashReporter.listReports(context).map { file ->
                file to CrashReporter.extractSummaryFromFile(file)
            }
        }
    }
    AppScaffold(
        title = stringResource(R.string.settings_crash_reports_title),
        actions = {
            if (reports.isNotEmpty()) {
                TextButton(
                    onClick = {
                        scope.launch {
                            withContext(Dispatchers.IO) { CrashReporter.clearReports(context) }
                            reports = emptyList()
                            context.showToast(R.string.settings_crash_reports_cleared)
                        }
                    }
                ) {
                    Text(stringResource(R.string.settings_crash_reports_clear))
                }
            }
        }
    ) { contentPadding ->
        Column(
            modifier = Modifier
                .verticalScroll(rememberScrollState())
                .padding(contentPadding)
        ) {
            if (reports.isEmpty()) {
                Text(
                    text = stringResource(R.string.settings_crash_reports_summary_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(24.dp)
                )
            } else {
                for ((file, summary) in reports) {
                    Preference(
                        title = file.name,
                        summary = summary,
                        onClick = {
                            context.startActivity(
                                CrashReportActivity.createIntent(
                                    context = context,
                                    reportPath = file.absolutePath,
                                    fromCrash = false
                                )
                            )
                        }
                    )
                }
            }
        }
    }
}

@Parcelize
private data object BackupSettingsDestination : Destination {
    @Composable
    override fun Content() {
        SettingsSubScreen(R.string.settings_backup_title) {
            SettingsBackupPreferences()
        }
    }
}

@Composable
private fun NightModePreference() {
    val nightMode by Settings.NIGHT_MODE.flow.collectAsState()
    val entries = stringArrayResource(R.array.settings_night_mode_entries)
    BottomSheetListPreference(
        title = stringResource(R.string.settings_night_mode_title),
        icon = painterResource(R.drawable.night_mode_icon_white_24dp),
        entries = NightMode.entries,
        entryLabel = { entries[it.ordinal] },
        value = nightMode,
        onValueChange = { Settings.NIGHT_MODE.putValue(it) }
    )
}

@Composable
private fun NeutralAppBarPreference() {
    val neutralAppBar by Settings.NEUTRAL_APP_BAR.flow.collectAsState()
    val entries = stringArrayResource(R.array.settings_neutral_app_bar_entries)
    BottomSheetListPreference(
        title = stringResource(R.string.settings_neutral_app_bar_title),
        icon = painterResource(R.drawable.app_bar_icon_white_24dp),
        entries = NeutralAppBar.entries,
        entryLabel = { entries[it.ordinal] },
        value = neutralAppBar,
        onValueChange = { Settings.NEUTRAL_APP_BAR.putValue(it) }
    )
}

// TextUtils.TruncateAt also has a hidden value at runtime, which isn't offered.
private val FILE_NAME_ELLIPSIZE_ENTRIES = listOf(
    TextUtils.TruncateAt.START, TextUtils.TruncateAt.MIDDLE, TextUtils.TruncateAt.END,
    TextUtils.TruncateAt.MARQUEE
)

@Composable
private fun FileNameEllipsizePreference() {
    val ellipsize by Settings.FILE_NAME_ELLIPSIZE.flow.collectAsState()
    val entries = stringArrayResource(R.array.settings_file_name_ellipsize_entries)
    BottomSheetListPreference(
        title = stringResource(R.string.settings_file_name_ellipsize_title),
        icon = painterResource(R.drawable.more_horizontal_icon_white_24dp),
        entries = FILE_NAME_ELLIPSIZE_ENTRIES,
        entryLabel = { entries[it.ordinal] },
        value = ellipsize,
        onValueChange = { Settings.FILE_NAME_ELLIPSIZE.putValue(it) }
    )
}

@Composable
private fun SidebarPreference() {
    val context = LocalContext.current
    val navigator = LocalNavigator.current
    val sidebarEntries by SidebarEntries.flow.collectAsState()
    val names = remember(sidebarEntries, context) {
        sidebarEntries.filter { it.isShown }.map { it.getName(context) }
    }
    Preference(
        title = stringResource(R.string.settings_sidebar_title),
        icon = painterResource(R.drawable.sidebar_icon_white_24dp),
        summary = names.formatListOr(stringResource(R.string.settings_sidebar_summary_empty)),
        summaryMaxLines = 2,
        onClick = { navigator.navigate(SidebarDestination) }
    )
}

@Composable
private fun BookmarkDirectoriesPreference() {
    val navigator = LocalNavigator.current
    val bookmarkDirectories by Settings.BOOKMARK_DIRECTORIES.flow.collectAsState()
    Preference(
        title = stringResource(R.string.settings_bookmark_directories_title),
        icon = painterResource(R.drawable.bookmark_icon_white_24dp),
        summary = bookmarkDirectories.map { it.name }.formatListOr(
            stringResource(R.string.settings_bookmark_directories_summary_empty)
        ),
        onClick = { navigator.navigate(BookmarkDirectoryListDestination) }
    )
}

internal fun List<String>.formatListOr(emptySummary: String): String =
    if (isNotEmpty()) ListFormatter.getInstance().format(this) else emptySummary

@Composable
private fun DefaultAppsPreference() {
    val navigator = LocalNavigator.current
    Preference(
        title = stringResource(R.string.settings_default_apps_title),
        icon = painterResource(R.drawable.apps_icon_white_24dp),
        summary = stringResource(R.string.settings_default_apps_summary),
        onClick = { navigator.navigate(DefaultAppsDestination) }
    )
}

@Composable
private fun RootStrategyPreference() {
    val rootStrategy by Settings.ROOT_STRATEGY.flow.collectAsState()
    val entries = stringArrayResource(R.array.settings_root_strategy_entries)
    var isSheetShown by rememberSaveable { mutableStateOf(false) }
    var runningJobCountToConfirm by rememberSaveable { mutableStateOf<Int?>(null) }
    BottomSheetListPreference(
        title = stringResource(R.string.settings_root_strategy_title),
        icon = painterResource(R.drawable.security_icon_white_24dp),
        entries = RootStrategy.entries,
        entryLabel = { entries[it.ordinal] },
        value = rootStrategy,
        onValueChange = { Settings.ROOT_STRATEGY.putValue(it) },
        isSheetShown = isSheetShown,
        onSheetShownChange = {
            // Changing it with file operations running may make them fail.
            val jobCount = FileJobService.runningJobCount
            if (it && jobCount != 0) {
                runningJobCountToConfirm = jobCount
            } else {
                isSheetShown = it
            }
        }
    )
    val jobCount = runningJobCountToConfirm
    if (jobCount != null) {
        val dismiss = { runningJobCountToConfirm = null }
        AlertDialog(
            onDismissRequest = dismiss,
            confirmButton = {
                TextButton(
                    onClick = {
                        dismiss()
                        isSheetShown = true
                    }
                ) { Text(stringResource(android.R.string.ok)) }
            },
            dismissButton = {
                TextButton(onClick = dismiss) { Text(stringResource(R.string.maybe_later)) }
            },
            text = {
                Text(
                    pluralStringResource(
                        R.plurals.settings_root_strategy_message_format, jobCount, jobCount
                    )
                )
            }
        )
    }
}

@Composable
private fun ArchiveFileNameEncodingPreference() {
    val encoding by Settings.ARCHIVE_FILE_NAME_ENCODING.flow.collectAsState()
    val charsets = remember { Charset.availableCharsets() }
    DialogListPreference(
        title = stringResource(R.string.settings_archive_file_name_encoding_title),
        icon = painterResource(R.drawable.archive_icon_control_normal_24dp),
        entries = charsets.keys.toList(),
        entryLabel = { charsets[it]?.displayName() ?: it },
        value = encoding,
        onValueChange = { Settings.ARCHIVE_FILE_NAME_ENCODING.putValue(it) }
    )
}

@Composable
private fun OpenApkDefaultActionPreference() {
    val action by Settings.OPEN_APK_DEFAULT_ACTION.flow.collectAsState()
    val entries = stringArrayResource(R.array.settings_open_apk_default_action_entries)
    BottomSheetListPreference(
        title = stringResource(R.string.settings_open_apk_default_action_title),
        icon = painterResource(R.drawable.install_unknown_apps_icon_white_24dp),
        entries = OpenApkDefaultAction.entries,
        entryLabel = { entries[it.ordinal] },
        value = action,
        onValueChange = { Settings.OPEN_APK_DEFAULT_ACTION.putValue(it) }
    )
}

private enum class CacheSizeUnit(val label: String) {
    MB("MB"),
    GB("GB")
}

private const val MAX_VIEWER_CACHE_MB = 512 * 1024 // 512 GB

private fun formatCacheLimit(maxMb: Int): String =
    if (maxMb >= 1024) {
        val gb = maxMb / 1024.0
        val formatted = if (maxMb % 1024 == 0) {
            (maxMb / 1024).toString()
        } else {
            String.format(Locale.US, "%.2f", gb).trimEnd('0').trimEnd('.')
        }
        "$formatted GB"
    } else {
        "$maxMb MB"
    }

@Composable
private fun ViewerCachePreference() {
    val context = LocalContext.current
    val navigator = LocalNavigator.current
    val coroutineScope = rememberCoroutineScope()
    val maxMb by Settings.VIEWER_CACHE_MAX_MB.flow.collectAsState()
    var usageBytes by remember { mutableLongStateOf(0L) }
    var isDialogShown by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        usageBytes = ViewerInput.getCacheUsageBytes(context)
    }

    val usedText = remember(usageBytes, context) {
        usageBytes.asFileSize().formatHumanReadable(context)
    }
    val summary = if (maxMb <= 0) {
        stringResource(R.string.settings_viewer_cache_summary_disabled_format, usedText)
    } else {
        stringResource(
            R.string.settings_viewer_cache_summary_format,
            usedText,
            formatCacheLimit(maxMb)
        )
    }

    Preference(
        title = stringResource(R.string.settings_viewer_cache_title),
        icon = painterResource(R.drawable.sd_card_icon_white_24dp),
        summary = summary,
        onClick = {
            coroutineScope.launch { usageBytes = ViewerInput.getCacheUsageBytes(context) }
            isDialogShown = true
        }
    )

    if (isDialogShown) {
        var unit by remember(isDialogShown) {
            mutableStateOf(if (maxMb >= 1024) CacheSizeUnit.GB else CacheSizeUnit.MB)
        }
        var inputText by remember(isDialogShown) {
            mutableStateOf(
                if (maxMb >= 1024) {
                    if (maxMb % 1024 == 0) {
                        (maxMb / 1024).toString()
                    } else {
                        String.format(Locale.US, "%.2f", maxMb / 1024.0)
                            .trimEnd('0')
                            .trimEnd('.')
                    }
                } else {
                    maxMb.toString()
                }
            )
        }
        var isError by remember(isDialogShown) { mutableStateOf(false) }

        fun parseToMb(text: String, currentUnit: CacheSizeUnit): Int? {
            val number = text.trim().toDoubleOrNull() ?: return null
            if (!number.isFinite() || number < 0.0) return null
            val mbDouble = when (currentUnit) {
                CacheSizeUnit.MB -> number
                CacheSizeUnit.GB -> number * 1024.0
            }
            if (mbDouble > MAX_VIEWER_CACHE_MB) return null
            return mbDouble.roundToInt()
        }

        val parsedMb = parseToMb(inputText, unit)

        AlertDialog(
            onDismissRequest = { isDialogShown = false },
            title = { Text(stringResource(R.string.settings_viewer_cache_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        text = stringResource(R.string.settings_viewer_cache_dialog_hint),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedTextField(
                        value = inputText,
                        onValueChange = {
                            inputText = it
                            isError = false
                        },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text(stringResource(R.string.settings_viewer_cache_limit_label)) },
                        suffix = { Text(unit.label) },
                        isError = isError,
                        supportingText = {
                            if (isError) {
                                Text(stringResource(R.string.settings_viewer_cache_limit_error))
                            } else if (parsedMb != null && parsedMb > 0) {
                                Text(
                                    text = if (unit == CacheSizeUnit.GB) {
                                        "= $parsedMb MB"
                                    } else if (parsedMb >= 1024) {
                                        "= ${formatCacheLimit(parsedMb)}"
                                    } else {
                                        usedText
                                    }
                                )
                            }
                        },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        singleLine = true
                    )
                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                        CacheSizeUnit.entries.forEachIndexed { index, candidate ->
                            SegmentedButton(
                                selected = unit == candidate,
                                onClick = {
                                    if (unit != candidate) {
                                        val currentValue = inputText.trim().toDoubleOrNull()
                                        if (currentValue != null && currentValue >= 0.0) {
                                            val converted = if (candidate == CacheSizeUnit.GB) {
                                                currentValue / 1024.0
                                            } else {
                                                currentValue * 1024.0
                                            }
                                            inputText = if (converted == converted.toLong().toDouble()) {
                                                converted.toLong().toString()
                                            } else {
                                                String.format(Locale.US, "%.2f", converted)
                                                    .trimEnd('0')
                                                    .trimEnd('.')
                                            }
                                        }
                                        unit = candidate
                                        isError = false
                                    }
                                },
                                shape = SegmentedButtonDefaults.itemShape(
                                    index = index,
                                    count = CacheSizeUnit.entries.size
                                )
                            ) {
                                Text(candidate.label)
                            }
                        }
                    }
                    OutlinedButton(
                        onClick = {
                            isDialogShown = false
                            navigator.navigate(ViewerCacheFilesDestination)
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(stringResource(R.string.settings_viewer_cache_manage_files))
                    }
                    Row(modifier = Modifier.fillMaxWidth()) {
                        OutlinedButton(
                            onClick = {
                                coroutineScope.launch {
                                    val freed = ViewerInput.clearCache(context)
                                    usageBytes = ViewerInput.getCacheUsageBytes(context)
                                    context.showToast(
                                        context.getString(
                                            R.string.settings_viewer_cache_cleared_format,
                                            freed.asFileSize().formatHumanReadable(context)
                                        )
                                    )
                                }
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                "${stringResource(R.string.settings_viewer_cache_clear)} ($usedText)"
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val mb = parseToMb(inputText, unit)
                        if (mb == null) {
                            isError = true
                            return@TextButton
                        }
                        Settings.VIEWER_CACHE_MAX_MB.putValue(mb)
                        isDialogShown = false
                        coroutineScope.launch {
                            ViewerInput.trimCacheToLimit(context)
                            usageBytes = ViewerInput.getCacheUsageBytes(context)
                        }
                    }
                ) { Text(stringResource(android.R.string.ok)) }
            },
            dismissButton = {
                TextButton(onClick = { isDialogShown = false }) {
                    Text(stringResource(android.R.string.cancel))
                }
            }
        )
    }
}

@Composable
private fun RemoteStorageQuotaPreference() {
    val navigator = LocalNavigator.current
    val masterEnabled by Settings.REMOTE_STORAGE_QUOTA_ENABLED.flow.collectAsState()
    val disabledIds by Settings.REMOTE_STORAGE_QUOTA_DISABLED_IDS.flow.collectAsState()
    val customPathEntries by Settings.REMOTE_STORAGE_QUOTA_PATHS.flow.collectAsState()
    val customPaths = remember(customPathEntries) {
        RemoteStorageQuotaManager.parseCustomPaths(customPathEntries)
    }
    val storages by Settings.STORAGES.flow.collectAsState()
    val remoteStorages = remember(storages) {
        storages.filter { RemoteStorageQuotaManager.isRemoteStorage(it) }
    }
    val supportedRemoteStorages = remember(remoteStorages, customPaths) {
        remoteStorages.filter {
            RemoteStorageQuotaManager.supportStatus(it, customPaths) ==
                RemoteStorageQuotaSupport.SUPPORTED
        }
    }
    val enabledCount = remember(supportedRemoteStorages, disabledIds) {
        supportedRemoteStorages.count { it.id.toString() !in disabledIds }
    }
    val summary = when {
        !masterEnabled -> stringResource(R.string.settings_remote_storage_quota_summary_disabled)
        remoteStorages.isEmpty() ->
            stringResource(R.string.settings_remote_storage_quota_summary_none)
        else -> stringResource(
            R.string.settings_remote_storage_quota_summary_enabled_format,
            enabledCount,
            remoteStorages.size
        )
    }
    Preference(
        title = stringResource(R.string.settings_remote_storage_quota_title),
        icon = painterResource(R.drawable.internal_storage_icon_white_24dp),
        summary = summary,
        onClick = { navigator.navigate(RemoteStorageQuotaDestination) }
    )
}

@Composable
private fun RemoteDirectoryCachePreference() {
    val enabled by Settings.REMOTE_DIRECTORY_CACHE_ENABLED.flow.collectAsState()
    SwitchPreference(
        title = stringResource(R.string.settings_remote_directory_cache_title),
        checked = enabled,
        onCheckedChange = { checked ->
            Settings.REMOTE_DIRECTORY_CACHE_ENABLED.putValue(checked)
            if (!checked) {
                RemoteDirectoryCache.clear()
            }
        },
        summary = stringResource(R.string.settings_remote_directory_cache_summary),
        icon = painterResource(R.drawable.refresh_icon_control_normal_24dp)
    )
}

private val REMOTE_PRELOAD_PRESET_MS = listOf(150, 500, 800, 1500)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RemoteDirectoryOpenModePreference() {
    val savedMode by Settings.REMOTE_DIRECTORY_OPEN_MODE.flow.collectAsState()
    val savedCustomMs by Settings.REMOTE_DIRECTORY_PRELOAD_CUSTOM_MS.flow.collectAsState()
    var isDialogShown by rememberSaveable { mutableStateOf(false) }

    val summary = when (savedMode) {
        RemoteDirectoryOpenMode.IMMEDIATE ->
            stringResource(R.string.settings_remote_directory_open_mode_immediate)
        RemoteDirectoryOpenMode.WAIT_300MS ->
            stringResource(R.string.settings_remote_directory_open_mode_wait_300ms)
        RemoteDirectoryOpenMode.WAIT_UNTIL_LOADED ->
            stringResource(R.string.settings_remote_directory_open_mode_wait_until_loaded)
        RemoteDirectoryOpenMode.CUSTOM ->
            stringResource(
                R.string.settings_remote_directory_open_mode_custom_summary_format,
                savedCustomMs.coerceIn(
                    RemoteDirectoryOpenMode.MIN_CUSTOM_PRELOAD_MS,
                    RemoteDirectoryOpenMode.MAX_CUSTOM_PRELOAD_MS
                )
            )
    }

    Preference(
        title = stringResource(R.string.settings_remote_directory_open_mode_title),
        icon = painterResource(R.drawable.cloud_icon_white_24dp),
        summary = summary,
        onClick = { isDialogShown = true }
    )

    if (isDialogShown) {
        var selectedMode by remember(isDialogShown) { mutableStateOf(savedMode) }
        // Pure String state so clearing the field stays empty and never snaps back to "0".
        var customInputText by remember(isDialogShown) {
            mutableStateOf(
                savedCustomMs.coerceIn(
                    RemoteDirectoryOpenMode.MIN_CUSTOM_PRELOAD_MS,
                    RemoteDirectoryOpenMode.MAX_CUSTOM_PRELOAD_MS
                ).toString()
            )
        }
        var isCustomError by remember(isDialogShown) { mutableStateOf(false) }

        val minMs = RemoteDirectoryOpenMode.MIN_CUSTOM_PRELOAD_MS
        val maxMs = RemoteDirectoryOpenMode.MAX_CUSTOM_PRELOAD_MS
        val parsedCustomMs = customInputText.toIntOrNull()

        val modeOptions = listOf(
            Triple(
                RemoteDirectoryOpenMode.IMMEDIATE,
                R.string.settings_remote_directory_open_mode_immediate,
                R.string.settings_remote_directory_open_mode_immediate_desc
            ),
            Triple(
                RemoteDirectoryOpenMode.WAIT_300MS,
                R.string.settings_remote_directory_open_mode_wait_300ms,
                R.string.settings_remote_directory_open_mode_wait_300ms_desc
            ),
            Triple(
                RemoteDirectoryOpenMode.WAIT_UNTIL_LOADED,
                R.string.settings_remote_directory_open_mode_wait_until_loaded,
                R.string.settings_remote_directory_open_mode_wait_until_loaded_desc
            ),
            Triple(
                RemoteDirectoryOpenMode.CUSTOM,
                R.string.settings_remote_directory_open_mode_custom,
                R.string.settings_remote_directory_open_mode_custom_desc
            )
        )

        AlertDialog(
            onDismissRequest = { isDialogShown = false },
            title = { Text(stringResource(R.string.settings_remote_directory_open_mode_title)) },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    for ((mode, titleRes, descRes) in modeOptions) {
                        val isSelected = selectedMode == mode
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .clickable {
                                    selectedMode = mode
                                    isCustomError = false
                                }
                                .padding(horizontal = 4.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(
                                selected = isSelected,
                                onClick = null
                            )
                            Spacer(modifier = Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = stringResource(titleRes),
                                    style = MaterialTheme.typography.bodyLarge
                                )
                                Text(
                                    text = stringResource(descRes),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }

                    AnimatedVisibility(visible = selectedMode == RemoteDirectoryOpenMode.CUSTOM) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedTextField(
                                value = customInputText,
                                onValueChange = { raw ->
                                    customInputText = raw.filter(Char::isDigit).take(5)
                                    isCustomError = false
                                },
                                modifier = Modifier.fillMaxWidth(),
                                label = {
                                    Text(
                                        stringResource(
                                            R.string.settings_remote_directory_preload_custom_label
                                        )
                                    )
                                },
                                suffix = { Text("ms") },
                                isError = isCustomError,
                                supportingText = {
                                    val hintText = when {
                                        isCustomError -> stringResource(
                                            R.string.settings_remote_directory_preload_custom_error_format,
                                            minMs,
                                            maxMs
                                        )
                                        parsedCustomMs != null && parsedCustomMs >= 1000 -> {
                                            val seconds = String.format(
                                                Locale.US,
                                                "%.2f",
                                                parsedCustomMs / 1000.0
                                            ).trimEnd('0').trimEnd('.')
                                            stringResource(
                                                R.string.settings_remote_directory_preload_custom_seconds_hint_format,
                                                seconds,
                                                minMs,
                                                maxMs
                                            )
                                        }
                                        else -> stringResource(
                                            R.string.settings_remote_directory_preload_custom_hint_format,
                                            minMs,
                                            maxMs
                                        )
                                    }
                                    Text(hintText)
                                },
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                singleLine = true
                            )
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                for (preset in REMOTE_PRELOAD_PRESET_MS) {
                                    FilterChip(
                                        selected = parsedCustomMs == preset,
                                        onClick = {
                                            customInputText = preset.toString()
                                            isCustomError = false
                                        },
                                        label = { Text("${preset}ms") }
                                    )
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        if (selectedMode == RemoteDirectoryOpenMode.CUSTOM) {
                            val customMs = parsedCustomMs
                            if (customMs == null || customMs !in minMs..maxMs) {
                                isCustomError = true
                                return@TextButton
                            }
                            Settings.REMOTE_DIRECTORY_PRELOAD_CUSTOM_MS.putValue(customMs)
                        }
                        Settings.REMOTE_DIRECTORY_OPEN_MODE.putValue(selectedMode)
                        isDialogShown = false
                    }
                ) { Text(stringResource(android.R.string.ok)) }
            },
            dismissButton = {
                TextButton(onClick = { isDialogShown = false }) {
                    Text(stringResource(android.R.string.cancel))
                }
            }
        )
    }
}
