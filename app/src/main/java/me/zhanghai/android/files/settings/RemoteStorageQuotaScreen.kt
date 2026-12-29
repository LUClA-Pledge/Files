/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.InputChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import kotlinx.parcelize.Parcelize
import me.zhanghai.android.files.R
import me.zhanghai.android.files.app.Destination
import me.zhanghai.android.files.storage.RemoteStorageQuota
import me.zhanghai.android.files.storage.RemoteStorageQuotaBadgeIndicator
import me.zhanghai.android.files.storage.RemoteStorageQuotaBarIndicator
import me.zhanghai.android.files.storage.RemoteStorageQuotaCandidate
import me.zhanghai.android.files.storage.RemoteStorageQuotaDisplayMode
import me.zhanghai.android.files.storage.RemoteStorageQuotaIndicatorStyle
import me.zhanghai.android.files.storage.RemoteStorageQuotaManager
import me.zhanghai.android.files.storage.RemoteStorageQuotaSupport
import me.zhanghai.android.files.storage.SftpServer
import me.zhanghai.android.files.storage.SmbServer
import me.zhanghai.android.files.storage.Storage
import me.zhanghai.android.files.storage.WebDavServer
import me.zhanghai.android.files.storage.isTrailingBadge
import me.zhanghai.android.files.ui.ActionButton
import me.zhanghai.android.files.ui.AppScaffold
import me.zhanghai.android.files.ui.PreferenceCategory
import me.zhanghai.android.files.ui.SwitchPreference

@Parcelize
data object RemoteStorageQuotaDestination : Destination {
    @Composable
    override fun Content() {
        RemoteStorageQuotaScreen()
    }
}

@Composable
private fun RemoteStorageQuotaScreen() {
    val context = LocalContext.current
    val masterEnabled by Settings.REMOTE_STORAGE_QUOTA_ENABLED.flow.collectAsState()
    val disabledIds by Settings.REMOTE_STORAGE_QUOTA_DISABLED_IDS.flow.collectAsState()
    val customPathEntries by Settings.REMOTE_STORAGE_QUOTA_PATHS.flow.collectAsState()
    val displayMode by Settings.REMOTE_STORAGE_QUOTA_DISPLAY_MODE.flow.collectAsState()
    val indicatorEnabled by Settings.REMOTE_STORAGE_QUOTA_INDICATOR_ENABLED.flow.collectAsState()
    val indicatorStyle by Settings.REMOTE_STORAGE_QUOTA_INDICATOR_STYLE.flow.collectAsState()
    val customPaths = remember(customPathEntries) {
        RemoteStorageQuotaManager.parseCustomPaths(customPathEntries)
    }
    val storages by Settings.STORAGES.flow.collectAsState()
    val quotas by RemoteStorageQuotaManager.quotasFlow.collectAsState()
    val refreshingIds by RemoteStorageQuotaManager.refreshingIdsFlow.collectAsState()
    var editingStorage by remember { mutableStateOf<Storage?>(null) }

    val remoteStorages = remember(storages) {
        storages.filter { RemoteStorageQuotaManager.isRemoteStorage(it) }
    }

    LaunchedEffect(masterEnabled, disabledIds, customPaths, remoteStorages) {
        if (masterEnabled && remoteStorages.isNotEmpty()) {
            RemoteStorageQuotaManager.refreshEnabledStorages(remoteStorages)
        }
    }

    AppScaffold(
        title = stringResource(R.string.settings_remote_storage_quota_title),
        actions = {
            if (masterEnabled && remoteStorages.isNotEmpty()) {
                ActionButton(
                    iconRes = R.drawable.refresh_icon_control_normal_24dp,
                    contentDescription = stringResource(R.string.settings_remote_storage_quota_refresh)
                ) {
                    RemoteStorageQuotaManager.refreshEnabledStorages(remoteStorages, force = true)
                }
            }
        }
    ) { contentPadding ->
        Box(modifier = Modifier.fillMaxSize()) {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(
                    top = contentPadding.calculateTopPadding(),
                    bottom = contentPadding.calculateBottomPadding() + 16.dp
                )
            ) {
                item(key = "master_switch") {
                    SwitchPreference(
                        title = stringResource(R.string.settings_remote_storage_quota_master_title),
                        checked = masterEnabled,
                        onCheckedChange = { checked ->
                            Settings.REMOTE_STORAGE_QUOTA_ENABLED.putValue(checked)
                            if (checked) {
                                RemoteStorageQuotaManager.refreshEnabledStorages(remoteStorages)
                            }
                        },
                        summary = stringResource(R.string.settings_remote_storage_quota_master_summary),
                        icon = painterResource(R.drawable.cloud_icon_white_24dp)
                    )
                    HorizontalDivider()
                }
                item(key = "appearance_section") {
                    PreferenceCategory(
                        stringResource(R.string.settings_remote_storage_quota_appearance_title)
                    )
                    MultiDiskLayoutSelector(
                        displayMode = displayMode,
                        enabled = masterEnabled,
                        onSelect = { Settings.REMOTE_STORAGE_QUOTA_DISPLAY_MODE.putValue(it) }
                    )
                    SwitchPreference(
                        title = stringResource(
                            R.string.settings_remote_storage_quota_indicator_enabled_title
                        ),
                        checked = indicatorEnabled,
                        onCheckedChange = {
                            Settings.REMOTE_STORAGE_QUOTA_INDICATOR_ENABLED.putValue(it)
                        },
                        summary = stringResource(
                            R.string.settings_remote_storage_quota_indicator_enabled_summary
                        ),
                        enabled = masterEnabled
                    )
                    if (indicatorEnabled) {
                        IndicatorStyleSelector(
                            selectedStyle = indicatorStyle,
                            enabled = masterEnabled,
                            onSelect = {
                                Settings.REMOTE_STORAGE_QUOTA_INDICATOR_STYLE.putValue(it)
                            }
                        )
                    }
                    HorizontalDivider()
                }
                item(key = "individual_header") {
                    PreferenceCategory(
                        stringResource(R.string.settings_remote_storage_quota_individual_title)
                    )
                }
                if (remoteStorages.isEmpty()) {
                    item(key = "empty") {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 24.dp, vertical = 32.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = stringResource(R.string.settings_remote_storage_quota_empty),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                } else {
                    items(remoteStorages, key = { it.id }) { storage ->
                        val support = remember(storage, customPaths) {
                            RemoteStorageQuotaManager.supportStatus(storage, customPaths)
                        }
                        val supportsCustomPath = remember(storage) {
                            RemoteStorageQuotaManager.supportsCustomPath(storage)
                        }
                        val storagePaths = customPaths[storage.id].orEmpty()
                        val isSupported = support == RemoteStorageQuotaSupport.SUPPORTED
                        val isStorageEnabled = isSupported && storage.id.toString() !in disabledIds
                        val isSwitchInteractive = masterEnabled && isSupported
                        val isRowClickable =
                            masterEnabled && (supportsCustomPath || isSupported)
                        val quotaText = if (masterEnabled && isStorageEnabled) {
                            quotas[storage.id]?.let { quota ->
                                if (displayMode == RemoteStorageQuotaDisplayMode.SEPARATE_LINES &&
                                    quota.disks.size > 1
                                ) {
                                    quota.disks.mapNotNull { disk ->
                                        val space = RemoteStorageQuotaManager.formatSubtitle(
                                            context,
                                            disk
                                        ) ?: return@mapNotNull null
                                        if (!disk.path.isNullOrBlank()) {
                                            "${disk.path}: $space"
                                        } else {
                                            space
                                        }
                                    }.joinToString(" | ")
                                } else {
                                    RemoteStorageQuotaManager.formatSubtitle(context, quota)
                                }
                            }
                        } else {
                            null
                        }
                        val pathTag = when {
                            storagePaths.size == 1 -> stringResource(
                                R.string.settings_remote_storage_quota_path_tag_format,
                                storagePaths.first()
                            )
                            storagePaths.size > 1 -> stringResource(
                                R.string.settings_remote_storage_quota_paths_count_format,
                                storagePaths.size
                            )
                            else -> null
                        }
                        val subtitle = when {
                            support == RemoteStorageQuotaSupport.SMB_REQUIRES_SHARE ->
                                stringResource(R.string.settings_remote_storage_quota_smb_tap_to_pick)
                            support == RemoteStorageQuotaSupport.UNSUPPORTED ->
                                stringResource(R.string.settings_remote_storage_quota_unsupported)
                            else -> listOfNotNull(
                                storage.description,
                                pathTag,
                                quotaText
                            ).joinToString(" · ")
                        }
                        RemoteStorageQuotaRow(
                            storage = storage,
                            subtitle = subtitle,
                            checked = isStorageEnabled,
                            rowEnabled = isRowClickable,
                            switchEnabled = isSwitchInteractive,
                            onRowClick = {
                                if (supportsCustomPath) {
                                    editingStorage = storage
                                } else {
                                    val newChecked = !isStorageEnabled
                                    RemoteStorageQuotaManager.setStorageEnabled(
                                        storage.id,
                                        newChecked
                                    )
                                    if (newChecked && masterEnabled) {
                                        RemoteStorageQuotaManager.refreshEnabledStorages(
                                            listOf(storage)
                                        )
                                    }
                                }
                            },
                            onCheckedChange = { checked ->
                                RemoteStorageQuotaManager.setStorageEnabled(storage.id, checked)
                                if (checked && masterEnabled) {
                                    RemoteStorageQuotaManager.refreshEnabledStorages(listOf(storage))
                                }
                            }
                        )
                    }
                }
            }
            if (refreshingIds.isNotEmpty()) {
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = contentPadding.calculateTopPadding())
                        .align(Alignment.TopCenter)
                )
            }
            editingStorage?.let { targetStorage ->
                QuotaPathDialog(
                    storage = targetStorage,
                    currentCustomPaths = customPaths[targetStorage.id].orEmpty(),
                    onDismiss = { editingStorage = null },
                    onSave = { newPaths ->
                        RemoteStorageQuotaManager.setCustomPaths(targetStorage.id, newPaths)
                        if (masterEnabled) {
                            RemoteStorageQuotaManager.refreshEnabledStorages(
                                listOf(targetStorage),
                                force = true
                            )
                        }
                        editingStorage = null
                    }
                )
            }
        }
    }
}

@Composable
private fun MultiDiskLayoutSelector(
    displayMode: RemoteStorageQuotaDisplayMode,
    enabled: Boolean,
    onSelect: (RemoteStorageQuotaDisplayMode) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .alpha(if (enabled) 1f else 0.52f)
            .padding(horizontal = 16.dp, vertical = 8.dp)
    ) {
        Text(
            text = stringResource(R.string.settings_remote_storage_quota_display_mode_title),
            style = MaterialTheme.typography.bodyLarge
        )
        Spacer(modifier = Modifier.height(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(
                selected = displayMode == RemoteStorageQuotaDisplayMode.SEPARATE_LINES,
                onClick = { onSelect(RemoteStorageQuotaDisplayMode.SEPARATE_LINES) },
                enabled = enabled,
                label = {
                    Text(
                        stringResource(
                            R.string.settings_remote_storage_quota_display_mode_separate
                        )
                    )
                }
            )
            FilterChip(
                selected = displayMode == RemoteStorageQuotaDisplayMode.MERGED,
                onClick = { onSelect(RemoteStorageQuotaDisplayMode.MERGED) },
                enabled = enabled,
                label = {
                    Text(
                        stringResource(
                            R.string.settings_remote_storage_quota_display_mode_merged
                        )
                    )
                }
            )
        }
    }
}

@Composable
private fun IndicatorStyleSelector(
    selectedStyle: RemoteStorageQuotaIndicatorStyle,
    enabled: Boolean,
    onSelect: (RemoteStorageQuotaIndicatorStyle) -> Unit
) {
    val colorScheme = MaterialTheme.colorScheme
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .alpha(if (enabled) 1f else 0.52f)
            .padding(top = 4.dp, bottom = 12.dp)
    ) {
        Text(
            text = stringResource(R.string.settings_remote_storage_quota_indicator_style_title),
            style = MaterialTheme.typography.bodyMedium,
            color = colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 16.dp)
        )
        Spacer(modifier = Modifier.height(8.dp))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            for (style in RemoteStorageQuotaIndicatorStyle.entries) {
                val isSelected = style == selectedStyle
                val labelRes = when (style) {
                    RemoteStorageQuotaIndicatorStyle.LINEAR_BAR ->
                        R.string.settings_remote_storage_quota_style_linear
                    RemoteStorageQuotaIndicatorStyle.RING ->
                        R.string.settings_remote_storage_quota_style_ring
                    RemoteStorageQuotaIndicatorStyle.SEGMENTED_BLOCKS ->
                        R.string.settings_remote_storage_quota_style_blocks
                    RemoteStorageQuotaIndicatorStyle.CAPSULE_WAVE ->
                        R.string.settings_remote_storage_quota_style_capsule
                    RemoteStorageQuotaIndicatorStyle.SPEEDOMETER_ARC ->
                        R.string.settings_remote_storage_quota_style_speedometer
                }
                Surface(
                    modifier = Modifier
                        .width(104.dp)
                        .then(
                            if (enabled) {
                                Modifier.clickable { onSelect(style) }
                            } else {
                                Modifier
                            }
                        ),
                    shape = RoundedCornerShape(12.dp),
                    color = if (isSelected) {
                        colorScheme.secondaryContainer
                    } else {
                        colorScheme.surfaceContainerLow
                    },
                    border = BorderStroke(
                        width = if (isSelected) 1.5.dp else 1.dp,
                        color = if (isSelected) colorScheme.primary else colorScheme.outlineVariant
                    )
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 10.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(36.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            val accent = if (isSelected) {
                                colorScheme.primary
                            } else {
                                colorScheme.onSurfaceVariant
                            }
                            val track = colorScheme.onSurfaceVariant.copy(alpha = 0.22f)
                            if (style.isTrailingBadge()) {
                                RemoteStorageQuotaBadgeIndicator(
                                    usedRatio = 0.68f,
                                    style = style,
                                    accentColor = accent,
                                    trackColor = track,
                                    textColor = colorScheme.onSurface,
                                    size = 34.dp
                                )
                            } else {
                                RemoteStorageQuotaBarIndicator(
                                    usedRatio = 0.68f,
                                    style = style,
                                    accentColor = accent,
                                    trackColor = track,
                                    textColor = colorScheme.onSurface
                                )
                            }
                        }
                        Text(
                            text = stringResource(labelRes),
                            style = MaterialTheme.typography.labelSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun QuotaPathDialog(
    storage: Storage,
    currentCustomPaths: List<String>,
    onDismiss: () -> Unit,
    onSave: (List<String>) -> Unit
) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    var pathInput by remember(storage.id) { mutableStateOf("") }
    var selectedPaths by remember(storage.id, currentCustomPaths) {
        mutableStateOf(currentCustomPaths)
    }
    var isScanning by remember(storage.id) { mutableStateOf(false) }
    var scanError by remember(storage.id) { mutableStateOf(false) }
    var candidates by remember(storage.id) {
        mutableStateOf<List<RemoteStorageQuotaCandidate>?>(null)
    }
    val placeholderRes = when (storage) {
        is SftpServer -> R.string.settings_remote_storage_quota_path_placeholder_sftp
        is SmbServer -> R.string.settings_remote_storage_quota_path_placeholder_smb
        is WebDavServer -> R.string.settings_remote_storage_quota_path_placeholder_webdav
        else -> null
    }
    val supportsDiscovery = remember(storage) {
        RemoteStorageQuotaManager.supportsCandidateDiscovery(storage)
    }
    val scanLabelRes = if (storage is SmbServer) {
        R.string.settings_remote_storage_quota_scan_smb
    } else {
        R.string.settings_remote_storage_quota_scan_sftp
    }

    fun addManualPath() {
        val trimmed = pathInput.trim()
        if (trimmed.isNotEmpty()) {
            if (trimmed !in selectedPaths) {
                selectedPaths = selectedPaths + trimmed
            }
            pathInput = ""
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.settings_remote_storage_quota_path_dialog_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = stringResource(R.string.settings_remote_storage_quota_path_dialog_summary),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedTextField(
                    value = pathInput,
                    onValueChange = { pathInput = it },
                    label = { Text(stringResource(R.string.settings_remote_storage_quota_path_label)) },
                    placeholder = placeholderRes?.let { { Text(stringResource(it)) } },
                    trailingIcon = {
                        if (pathInput.isNotBlank()) {
                            TextButton(onClick = ::addManualPath) {
                                Text(stringResource(R.string.settings_remote_storage_quota_path_add))
                            }
                        }
                    },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                if (selectedPaths.isNotEmpty()) {
                    Text(
                        text = stringResource(
                            R.string.settings_remote_storage_quota_selected_paths_label
                        ),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        for (path in selectedPaths) {
                            InputChip(
                                selected = true,
                                onClick = { selectedPaths = selectedPaths - path },
                                label = {
                                    Text(
                                        text = "$path ×",
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            )
                        }
                    }
                }
                if (supportsDiscovery) {
                    OutlinedButton(
                        onClick = {
                            if (isScanning) return@OutlinedButton
                            isScanning = true
                            scanError = false
                            coroutineScope.launch {
                                val result = runCatching {
                                    RemoteStorageQuotaManager.discoverQuotaCandidates(storage)
                                }
                                isScanning = false
                                result.onSuccess {
                                    candidates = it
                                }.onFailure {
                                    scanError = true
                                }
                            }
                        },
                        enabled = !isScanning,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        if (isScanning) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(stringResource(R.string.settings_remote_storage_quota_scanning))
                        } else {
                            Text(stringResource(scanLabelRes))
                        }
                    }
                    when {
                        scanError -> {
                            Text(
                                text = stringResource(R.string.settings_remote_storage_quota_scan_failed),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                        candidates?.isEmpty() == true -> {
                            Text(
                                text = stringResource(R.string.settings_remote_storage_quota_scan_empty),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        !candidates.isNullOrEmpty() -> {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 220.dp)
                                    .verticalScroll(rememberScrollState())
                            ) {
                                candidates!!.forEachIndexed { index, candidate ->
                                    if (index > 0) {
                                        HorizontalDivider()
                                    }
                                    val isChecked = candidate.path in selectedPaths
                                    val quotaSummary = remember(candidate, context) {
                                        RemoteStorageQuotaManager.formatSubtitle(
                                            context,
                                            RemoteStorageQuota(
                                                totalBytes = candidate.totalBytes,
                                                freeBytes = candidate.freeBytes,
                                                usedBytes = (candidate.totalBytes - candidate.freeBytes)
                                                    .coerceAtLeast(0L)
                                            )
                                        )
                                    }
                                    val detailText = listOfNotNull(
                                        candidate.detail,
                                        quotaSummary
                                    ).joinToString(" · ")
                                    val toggleSelection = {
                                        selectedPaths = if (isChecked) {
                                            selectedPaths - candidate.path
                                        } else {
                                            selectedPaths + candidate.path
                                        }
                                    }
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable(onClick = toggleSelection)
                                            .padding(vertical = 6.dp, horizontal = 2.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Checkbox(
                                            checked = isChecked,
                                            onCheckedChange = { toggleSelection() }
                                        )
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = candidate.path,
                                                style = MaterialTheme.typography.bodyMedium,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            if (detailText.isNotEmpty()) {
                                                Spacer(modifier = Modifier.height(2.dp))
                                                Text(
                                                    text = detailText,
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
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
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (currentCustomPaths.isNotEmpty()) {
                    TextButton(onClick = { onSave(emptyList()) }) {
                        Text(stringResource(R.string.settings_remote_storage_quota_reset))
                    }
                }
                TextButton(
                    onClick = {
                        val pending = pathInput.trim()
                        val finalPaths = if (pending.isNotEmpty() && pending !in selectedPaths) {
                            selectedPaths + pending
                        } else {
                            selectedPaths
                        }
                        onSave(finalPaths)
                    }
                ) {
                    Text(stringResource(android.R.string.ok))
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(android.R.string.cancel))
            }
        }
    )
}

@Composable
private fun RemoteStorageQuotaRow(
    storage: Storage,
    subtitle: String,
    checked: Boolean,
    rowEnabled: Boolean,
    switchEnabled: Boolean,
    onRowClick: () -> Unit,
    onCheckedChange: (Boolean) -> Unit
) {
    val context = LocalContext.current
    val name = remember(storage, context) { storage.getName(context) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(
                if (rowEnabled) {
                    Modifier.clickable(onClick = onRowClick)
                } else {
                    Modifier
                }
            )
            .alpha(if (rowEnabled) 1f else 0.52f)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            painter = painterResource(storage.iconRes),
            contentDescription = null,
            modifier = Modifier.size(24.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.width(16.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = name,
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (subtitle.isNotBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        Spacer(modifier = Modifier.width(12.dp))
        Switch(
            checked = checked,
            onCheckedChange = if (switchEnabled) onCheckedChange else null,
            enabled = switchEnabled
        )
    }
}
