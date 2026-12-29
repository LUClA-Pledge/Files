/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.filelist

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java8.nio.file.Path
import kotlinx.coroutines.launch
import me.zhanghai.android.files.R
import me.zhanghai.android.files.category.FileCategory
import me.zhanghai.android.files.category.FileCategoryLibraries
import me.zhanghai.android.files.navigation.NavigationRootMap
import me.zhanghai.android.files.settings.Settings

/**
 * Chrome-style minimalist rounded-square tab counter button in the top app bar.
 * Hidden when only 1 tab is open, and slides in smoothly when 2 or more tabs exist.
 */
@Composable
fun ChromeTabCounterButton(
    tabCount: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    AnimatedVisibility(
        visible = tabCount >= 2,
        modifier = modifier,
        enter = fadeIn(tween(180)) +
            expandHorizontally(tween(200), expandFrom = Alignment.CenterHorizontally) +
            scaleIn(tween(200), initialScale = 0.8f),
        exit = fadeOut(tween(150)) +
            shrinkHorizontally(tween(180), shrinkTowards = Alignment.CenterHorizontally) +
            scaleOut(tween(150), targetScale = 0.8f)
    ) {
        val label = if (tabCount > 99) ":D" else tabCount.toString()
        val contentColor = LocalContentColor.current
        IconButton(onClick = onClick) {
            Box(
                modifier = Modifier
                    .size(20.dp)
                    .border(
                        width = 1.8.dp,
                        color = contentColor,
                        shape = RoundedCornerShape(5.dp)
                    ),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = label,
                    color = contentColor,
                    fontSize = if (tabCount >= 10) 10.sp else 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    lineHeight = 11.sp,
                    maxLines = 1
                )
            }
        }
    }
}

@Composable
fun FileListTabsBottomSheet(
    tabs: List<FileListTab>,
    activeTabId: Long,
    onSelectTab: (Long) -> Unit,
    onCloseTab: (Long) -> Unit,
    onCloseOtherTabs: () -> Unit,
    onNewTab: () -> Unit,
    onOpenPathInNewTab: (Path) -> Unit,
    onOpenCategoryInNewTab: (FileCategory) -> Unit,
    onDismissRequest: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val coroutineScope = rememberCoroutineScope()
    val dismiss: () -> Unit = {
        coroutineScope.launch { sheetState.hide() }.invokeOnCompletion { onDismissRequest() }
    }
    val context = LocalContext.current
    val navigationRoots by NavigationRootMap.flow.collectAsState()
    val storages by Settings.STORAGES.flow.collectAsState()
    val quickStorages = remember(storages) {
        storages.filter { it.isVisible && it.path != null }
    }
    val isDark = MaterialTheme.colorScheme.surface.luminance() < 0.5f

    ModalBottomSheet(
        onDismissRequest = onDismissRequest,
        sheetState = sheetState
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 20.dp)
        ) {
            // Header row
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 20.dp, end = 16.dp, bottom = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.file_list_tabs_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = stringResource(R.string.file_list_tabs_count_format, tabs.size),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (tabs.size > 1) {
                    TextButton(
                        onClick = {
                            onCloseOtherTabs()
                            dismiss()
                        }
                    ) {
                        Text(stringResource(R.string.file_list_tabs_close_others))
                    }
                }
                FilledTonalButton(
                    onClick = {
                        dismiss()
                        onNewTab()
                    },
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)
                ) {
                    Icon(
                        painter = painterResource(R.drawable.add_icon_white_24dp),
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = stringResource(R.string.file_list_tabs_new),
                        style = MaterialTheme.typography.labelLarge
                    )
                }
            }

            // Open tabs list
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 340.dp),
                contentPadding = PaddingValues(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(tabs, key = { it.id }) { tab ->
                    val isActive = tab.id == activeTabId
                    val (title, subtitle, iconRes, iconTint) = when (val content = tab.content) {
                        is FileListTabContent.Category -> {
                            val cat = content.category
                            val tint = if (isActive) {
                                MaterialTheme.colorScheme.onSecondaryContainer
                            } else {
                                cat.iconColor.getColor(isDark)
                            }
                            val count = FileCategoryLibraries[cat].flow.collectAsState().value?.size
                            val catSubtitle = if (count != null) {
                                stringResource(R.string.category_item_count, count)
                            } else {
                                stringResource(R.string.loading)
                            }
                            Quadruple(
                                stringResource(cat.titleRes),
                                catSubtitle,
                                cat.iconRes,
                                tint
                            )
                        }
                        is FileListTabContent.Directory -> {
                            val path = content.trail.currentPath
                            val root = navigationRoots[path]
                            val tabTitle = root?.getName(context) ?: path.name
                            val friendlyPath = path.toUserFriendlyString()
                            val storageIcon = storages
                                .firstOrNull { s ->
                                    val sp = s.path ?: return@firstOrNull false
                                    sp.fileSystem == path.fileSystem && path.startsWith(sp)
                                }
                                ?.iconRes
                                ?: R.drawable.directory_icon_white_24dp
                            Quadruple(
                                tabTitle,
                                friendlyPath,
                                storageIcon,
                                if (isActive) {
                                    MaterialTheme.colorScheme.onSecondaryContainer
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                }
                            )
                        }
                    }

                    val containerColor = if (isActive) {
                        MaterialTheme.colorScheme.secondaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerHigh
                    }
                    val contentColor = if (isActive) {
                        MaterialTheme.colorScheme.onSecondaryContainer
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    }

                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .clickable {
                                dismiss()
                                onSelectTab(tab.id)
                            },
                        shape = RoundedCornerShape(16.dp),
                        color = containerColor,
                        contentColor = contentColor,
                        border = if (isActive) {
                            null
                        } else {
                            BorderStroke(
                                0.5.dp,
                                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                            )
                        }
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 12.dp, end = 6.dp, top = 10.dp, bottom = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(36.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(
                                        if (isActive) {
                                            MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)
                                        } else {
                                            MaterialTheme.colorScheme.surfaceContainerHighest
                                        }
                                    ),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    painter = painterResource(iconRes),
                                    contentDescription = null,
                                    modifier = Modifier.size(20.dp),
                                    tint = iconTint
                                )
                            }
                            Spacer(modifier = Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Text(
                                        text = title,
                                        modifier = Modifier.weight(1f, fill = false),
                                        style = MaterialTheme.typography.bodyLarge,
                                        fontWeight = if (isActive) FontWeight.SemiBold else FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    if (isActive) {
                                        Text(
                                            text = stringResource(R.string.file_list_tabs_current_badge),
                                            modifier = Modifier
                                                .clip(CircleShape)
                                                .background(MaterialTheme.colorScheme.primary)
                                                .padding(horizontal = 6.dp, vertical = 1.dp),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onPrimary
                                        )
                                    }
                                }
                                Text(
                                    text = subtitle,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = contentColor.copy(alpha = 0.72f),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            if (tabs.size > 1) {
                                IconButton(
                                    onClick = { onCloseTab(tab.id) },
                                    modifier = Modifier.size(36.dp)
                                ) {
                                    Icon(
                                        painter = painterResource(R.drawable.close_icon_white_24dp),
                                        contentDescription = stringResource(R.string.close),
                                        modifier = Modifier.size(18.dp),
                                        tint = contentColor.copy(alpha = 0.75f)
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Quick-open chips row
            Spacer(modifier = Modifier.height(14.dp))
            HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
            Spacer(modifier = Modifier.height(10.dp))
            Text(
                text = stringResource(R.string.file_list_tabs_quick_open_title),
                modifier = Modifier.padding(horizontal = 20.dp),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                val activeDirPath = (tabs.firstOrNull { it.id == activeTabId }?.content
                    as? FileListTabContent.Directory)?.trail?.currentPath
                if (activeDirPath != null) {
                    QuickTabChip(
                        label = "+ ${stringResource(R.string.file_list_tabs_duplicate_current)}",
                        onClick = {
                            dismiss()
                            onOpenPathInNewTab(activeDirPath)
                        }
                    )
                }
                for (storage in quickStorages) {
                    val path = storage.path ?: continue
                    val name = remember(storage, context) { storage.getName(context) }
                    QuickTabChip(
                        label = "+ $name",
                        onClick = {
                            dismiss()
                            onOpenPathInNewTab(path)
                        }
                    )
                }
                QuickTabChip(
                    label = "+ ${stringResource(FileCategory.RECENT.titleRes)}",
                    onClick = {
                        dismiss()
                        onOpenCategoryInNewTab(FileCategory.RECENT)
                    }
                )
            }
        }
    }
}

@Composable
private fun QuickTabChip(label: String, onClick: () -> Unit) {
    Surface(
        modifier = Modifier
            .clip(CircleShape)
            .clickable(onClick = onClick),
        shape = CircleShape,
        color = Color.Transparent,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Text(
            text = label,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1
        )
    }
}

private data class Quadruple<A, B, C, D>(
    val first: A,
    val second: B,
    val third: C,
    val fourth: D
)
