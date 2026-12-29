/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.navigation

import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.gestures.scrollBy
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
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import java8.nio.file.Path
import me.zhanghai.android.files.R
import me.zhanghai.android.files.app.Destination
import me.zhanghai.android.files.app.LocalNavigator
import me.zhanghai.android.files.category.FileCategory
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.files.storage.RemoteStorageDiskQuota
import me.zhanghai.android.files.storage.RemoteStorageQuota
import me.zhanghai.android.files.storage.RemoteStorageQuotaBadgeIndicator
import me.zhanghai.android.files.storage.RemoteStorageQuotaBarIndicator
import me.zhanghai.android.files.storage.RemoteStorageQuotaDisplayMode
import me.zhanghai.android.files.storage.RemoteStorageQuotaIndicatorStyle
import me.zhanghai.android.files.storage.RemoteStorageQuotaManager
import me.zhanghai.android.files.storage.isTrailingBadge
import me.zhanghai.android.files.storage.quotaAccentColor
import me.zhanghai.android.files.theme.LocalAppColors
import me.zhanghai.android.files.ui.MenuItem
import me.zhanghai.android.files.ui.RoundedDropdownMenu
import me.zhanghai.android.files.util.showToast
import me.zhanghai.android.files.util.startActivitySafe

/**
 * The bookmarks, standard folders, storages and app menu of the file list. [subtitleKey] changes
 * whenever the free space shown for storages may have changed, so that it's read again. Each new
 * [focusCheckedItemRequest] above 0 moves the D-pad focus to the item of the current folder, or the
 * first item, like when the drawer opens. While it isn't [isShown] on a D-pad, it's kept scrolled
 * to where focusing that item would scroll it, so that it opens there without scrolling. On a
 * touch screen, it opens where it was left, at the top at first. While [isReadOnly], like for a
 * preview, its items can't be clicked or focused.
 */
// For LocalBringIntoViewSpec.
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun NavigationDrawerContent(
    currentPath: Path,
    onNavigateTo: (Path) -> Unit,
    onNavigateToRoot: (Path) -> Unit,
    onCloseDrawer: () -> Unit,
    subtitleKey: Any?,
    focusCheckedItemRequest: Int,
    isShown: Boolean,
    modifier: Modifier = Modifier,
    listState: LazyListState = rememberLazyListState(),
    contentPadding: PaddingValues = PaddingValues(),
    isReadOnly: Boolean = false,
    currentCategory: FileCategory? = null,
    onOpenCategory: ((FileCategory) -> Unit)? = null,
    onOpenPathInNewTab: ((Path) -> Unit)? = null,
    onOpenCategoryInNewTab: ((FileCategory) -> Unit)? = null
) {
    val context = LocalContext.current
    val navigator = LocalNavigator.current
    val items by NavigationItemList.flow.collectAsState()
    val storages by Settings.STORAGES.flow.collectAsState()
    val remoteQuotaEnabled by Settings.REMOTE_STORAGE_QUOTA_ENABLED.flow.collectAsState()
    val remoteQuotaDisabledIds by Settings.REMOTE_STORAGE_QUOTA_DISABLED_IDS.flow.collectAsState()
    val remoteQuotaPaths by Settings.REMOTE_STORAGE_QUOTA_PATHS.flow.collectAsState()
    val remoteQuotaDisplayMode by Settings.REMOTE_STORAGE_QUOTA_DISPLAY_MODE.flow.collectAsState()
    val remoteQuotaIndicatorEnabled by Settings.REMOTE_STORAGE_QUOTA_INDICATOR_ENABLED.flow
        .collectAsState()
    val remoteQuotaIndicatorStyle by Settings.REMOTE_STORAGE_QUOTA_INDICATOR_STYLE.flow
        .collectAsState()
    val remoteQuotas by RemoteStorageQuotaManager.quotasFlow.collectAsState()
    LaunchedEffect(
        isShown,
        isReadOnly,
        remoteQuotaEnabled,
        remoteQuotaDisabledIds,
        remoteQuotaPaths,
        storages,
        subtitleKey
    ) {
        if (isShown && !isReadOnly && remoteQuotaEnabled) {
            RemoteStorageQuotaManager.refreshEnabledStorages(storages)
        }
    }
    val currentOnNavigateTo by rememberUpdatedState(onNavigateTo)
    val currentOnNavigateToRoot by rememberUpdatedState(onNavigateToRoot)
    val currentOnCloseDrawer by rememberUpdatedState(onCloseDrawer)
    val currentOnOpenCategory by rememberUpdatedState(onOpenCategory)
    val currentOnOpenPathInNewTab by rememberUpdatedState(onOpenPathInNewTab)
    val currentOnOpenCategoryInNewTab by rememberUpdatedState(onOpenCategoryInNewTab)
    val currentPathState = rememberUpdatedState(currentPath)
    val supportsNewTabMenu = onOpenPathInNewTab != null
    // Kept from a folder to the next one, so that only the items checked or unchecked recompose.
    val listener = remember(context, navigator) {
        object : NavigationItem.Listener {
            override val currentPath: Path
                get() = currentPathState.value

            override fun navigateTo(path: Path) {
                currentOnNavigateTo(path)
            }

            override fun navigateToRoot(path: Path) {
                currentOnNavigateToRoot(path)
            }

            override fun openCategory(category: FileCategory) {
                currentOnOpenCategory?.invoke(category)
            }

            override fun openPathInNewTab(path: Path) {
                currentOnOpenPathInNewTab?.invoke(path)
            }

            override fun openCategoryInNewTab(category: FileCategory) {
                currentOnOpenCategoryInNewTab?.invoke(category)
            }

            override fun launchIntent(intent: Intent) {
                context.startActivitySafe(intent)
            }

            override fun navigate(destination: Destination) {
                navigator.navigate(destination)
            }

            override fun showToast(textRes: Int) {
                context.showToast(textRes, Toast.LENGTH_LONG)
            }

            override fun closeNavigationDrawer() {
                currentOnCloseDrawer()
            }
        }
    }
    // The item of the deepest folder containing the current one, or the active top-level category.
    val checkedIndex = if (currentCategory != null) {
        items.indices.firstOrNull { items[it]?.checkedCategory == currentCategory }
    } else {
        items.indices
            .filter { index ->
                val checkedPath = items[index]?.checkedPath
                checkedPath != null && checkedPath.fileSystem == currentPath.fileSystem &&
                    currentPath.startsWith(checkedPath)
            }
            .maxByOrNull { items[it]!!.checkedPath!!.nameCount }
    }
    val focusedIndex = checkedIndex ?: items.indexOfFirst { it != null && !it.isHeader }
    val checkedItemFocusRequester = remember { FocusRequester() }
    val bringIntoViewSpec = LocalBringIntoViewSpec.current
    val isKeyboardMode = LocalInputModeManager.current.inputMode == InputMode.Keyboard
    var hasBeenShown by remember { mutableStateOf(false) }
    LaunchedEffect(isShown, focusedIndex, bringIntoViewSpec, isKeyboardMode) {
        if (isShown) {
            hasBeenShown = true
            return@LaunchedEffect
        }
        if (focusedIndex == -1) {
            return@LaunchedEffect
        }
        if (!isKeyboardMode) {
            // Undoes the scroll for a D-pad of the first frames, still in keyboard mode at startup.
            if (!hasBeenShown) {
                listState.scrollToItem(0)
            }
            return@LaunchedEffect
        }
        listState.scrollToItem(focusedIndex)
        // Then where focusing the item scrolls it to, like a third down the screen on a TV.
        val layoutInfo = listState.layoutInfo
        val item = layoutInfo.visibleItemsInfo.find { it.index == focusedIndex }
            ?: return@LaunchedEffect
        listState.scrollBy(
            bringIntoViewSpec.calculateScrollDistance(
                (item.offset - layoutInfo.viewportStartOffset).toFloat(),
                item.size.toFloat(),
                layoutInfo.viewportSize.height.toFloat()
            )
        )
    }
    LaunchedEffect(focusCheckedItemRequest) {
        if (focusCheckedItemRequest == 0 || focusedIndex == -1) {
            return@LaunchedEffect
        }
        // The drawer is usually already scrolled to it, but not when the items changed since.
        if (listState.layoutInfo.visibleItemsInfo.none { it.index == focusedIndex }) {
            listState.scrollToItem(focusedIndex)
        }
        // Lets the item be composed if it was scrolled into view.
        withFrameNanos {}
        checkedItemFocusRequester.requestFocus()
    }
    LazyColumn(
        // Focuses the item focused before again, like when coming back to the drawer.
        modifier = modifier.focusRestorer(),
        state = listState,
        contentPadding = PaddingValues(
            top = contentPadding.calculateTopPadding() + 8.dp,
            bottom = contentPadding.calculateBottomPadding() + 8.dp
        )
    ) {
        itemsIndexed(
            items,
            key = { index, item -> item?.id ?: "divider$index" },
            contentType = { _, item -> if (item != null) "item" else "divider" }
        ) { index, item ->
            if (item == null) {
                HorizontalDivider(modifier = Modifier.padding(horizontal = 28.dp, vertical = 8.dp))
            } else {
                NavigationItemRow(
                    item = item,
                    isChecked = index == checkedIndex,
                    listener = listener,
                    subtitleKey = subtitleKey,
                    remoteQuota = if (remoteQuotaEnabled) {
                        item.remoteStorageId
                            ?.takeIf { it.toString() !in remoteQuotaDisabledIds }
                            ?.let { remoteQuotas[it] }
                    } else {
                        null
                    },
                    remoteQuotaDisplayMode = remoteQuotaDisplayMode,
                    remoteQuotaIndicatorEnabled = remoteQuotaIndicatorEnabled,
                    remoteQuotaIndicatorStyle = remoteQuotaIndicatorStyle,
                    isReadOnly = isReadOnly,
                    supportsNewTabMenu = supportsNewTabMenu,
                    modifier = if (index == focusedIndex) {
                        Modifier.focusRequester(checkedItemFocusRequester)
                    } else {
                        Modifier
                    }
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun NavigationItemRow(
    item: NavigationItem,
    isChecked: Boolean,
    listener: NavigationItem.Listener,
    subtitleKey: Any?,
    remoteQuota: RemoteStorageQuota?,
    remoteQuotaDisplayMode: RemoteStorageQuotaDisplayMode,
    remoteQuotaIndicatorEnabled: Boolean,
    remoteQuotaIndicatorStyle: RemoteStorageQuotaIndicatorStyle,
    isReadOnly: Boolean,
    supportsNewTabMenu: Boolean,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val title = remember(item, context) { item.getTitle(context) }
    // Reads the free space for local storages, or formats the asynchronously fetched remote quota.
    val localSubtitle = remember(item, context, subtitleKey) { item.getSubtitle(context) }
    val showSeparateDisks = localSubtitle == null &&
        remoteQuota != null &&
        remoteQuotaDisplayMode == RemoteStorageQuotaDisplayMode.SEPARATE_LINES &&
        remoteQuota.disks.size > 1
    val subtitle = localSubtitle ?: if (!showSeparateDisks) {
        remember(remoteQuota, context) {
            remoteQuota?.let { RemoteStorageQuotaManager.formatSubtitle(context, it) }
        }
    } else {
        null
    }
    var isContextMenuShown by remember(item.id) { mutableStateOf(false) }
    val newTabTarget = item.newTabTarget
    val colorScheme = MaterialTheme.colorScheme
    val isDark = colorScheme.surface.luminance() < 0.5f
    val contentColor = when {
        isChecked -> colorScheme.onSecondaryContainer
        item.isHeader -> colorScheme.onSurfaceVariant
        else -> colorScheme.onSurface
    }
    val iconTint = when {
        isChecked -> colorScheme.onSecondaryContainer
        item.iconColor != null -> item.iconColor!!.getColor(isDark)
        else -> colorScheme.onSurfaceVariant
    }
    val secondaryTextColor = if (isChecked) contentColor else colorScheme.onSurfaceVariant
    val defaultIndicatorColor = if (isChecked) contentColor else colorScheme.primary
    val trackColor = secondaryTextColor.copy(alpha = 0.22f)
    val pillShape = RoundedCornerShape(26.dp)
    // Hybrid M3 drawer: floating full-pill soft container selection + colored category icons.
    Box(modifier = modifier.fillMaxWidth()) {
        Surface(
            modifier = Modifier
                .padding(horizontal = 12.dp, vertical = 1.dp)
                .fillMaxWidth()
                .heightIn(min = 52.dp)
                .clip(pillShape)
                .then(
                    if (item.isHeader || isReadOnly) {
                        Modifier
                    } else {
                        Modifier.combinedClickable(
                            onClick = { item.onClick(listener) },
                            onLongClick = {
                                if (supportsNewTabMenu && newTabTarget != null) {
                                    isContextMenuShown = true
                                } else {
                                    item.onLongClick(listener)
                                }
                            }
                        )
                    }
                ),
            shape = pillShape,
            color = if (isChecked) colorScheme.secondaryContainer else Color.Transparent,
            contentColor = contentColor
        ) {
            Row(
                modifier = Modifier.padding(
                    // Nested rows, like the partitions of a drive, are indented.
                    start = if (item.isIndented) 36.dp else 16.dp,
                    end = 16.dp,
                    top = 8.dp,
                    bottom = 8.dp
                ),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    painter = painterResource(item.iconRes),
                    contentDescription = null,
                    modifier = Modifier.size(24.dp),
                    tint = iconTint
                )
                Spacer(modifier = Modifier.width(16.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = title,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        fontWeight = if (isChecked) FontWeight.SemiBold else FontWeight.Medium,
                        style = MaterialTheme.typography.labelLarge
                    )
                    val separateDisks = if (showSeparateDisks) remoteQuota?.disks else null
                    if (separateDisks != null) {
                        Spacer(modifier = Modifier.height(2.dp))
                        separateDisks.forEachIndexed { diskIndex, disk ->
                            if (diskIndex > 0) {
                                Spacer(modifier = Modifier.height(3.dp))
                            }
                            SeparateDiskQuotaLine(
                                disk = disk,
                                indicatorEnabled = remoteQuotaIndicatorEnabled,
                                indicatorStyle = remoteQuotaIndicatorStyle,
                                defaultIndicatorColor = defaultIndicatorColor,
                                errorColor = colorScheme.error,
                                trackColor = trackColor,
                                textColor = secondaryTextColor
                            )
                        }
                    } else if (subtitle != null) {
                        CompositionLocalProvider(LocalContentColor provides secondaryTextColor) {
                            Text(
                                text = subtitle,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                        val ratio = remoteQuota?.usedRatio
                        if (remoteQuotaIndicatorEnabled &&
                            ratio != null &&
                            !remoteQuotaIndicatorStyle.isTrailingBadge()
                        ) {
                            Spacer(modifier = Modifier.height(4.dp))
                            RemoteStorageQuotaBarIndicator(
                                usedRatio = ratio,
                                style = remoteQuotaIndicatorStyle,
                                accentColor = quotaAccentColor(
                                    ratio,
                                    defaultIndicatorColor,
                                    colorScheme.error
                                ),
                                trackColor = trackColor,
                                textColor = secondaryTextColor
                            )
                        }
                    }
                }
                val singleRatio = if (!showSeparateDisks) remoteQuota?.usedRatio else null
                if (remoteQuotaIndicatorEnabled &&
                    singleRatio != null &&
                    remoteQuotaIndicatorStyle.isTrailingBadge()
                ) {
                    Spacer(modifier = Modifier.width(8.dp))
                    RemoteStorageQuotaBadgeIndicator(
                        usedRatio = singleRatio,
                        style = remoteQuotaIndicatorStyle,
                        accentColor = quotaAccentColor(
                            singleRatio,
                            defaultIndicatorColor,
                            colorScheme.error
                        ),
                        trackColor = trackColor,
                        textColor = secondaryTextColor,
                        size = 36.dp
                    )
                }
            }
        }
        if (isContextMenuShown && newTabTarget != null) {
            RoundedDropdownMenu(
                expanded = true,
                onDismissRequest = { isContextMenuShown = false },
                offset = DpOffset(56.dp, 0.dp)
            ) {
                MenuItem(
                    iconRes = R.drawable.add_icon_white_24dp,
                    title = stringResource(R.string.file_list_tabs_open_in_new_tab)
                ) {
                    isContextMenuShown = false
                    when (newTabTarget) {
                        is NavigationNewTabTarget.Directory ->
                            listener.openPathInNewTab(newTabTarget.path)
                        is NavigationNewTabTarget.Category ->
                            listener.openCategoryInNewTab(newTabTarget.category)
                    }
                    listener.closeNavigationDrawer()
                }
                if (item.hasEditAction) {
                    MenuItem(
                        iconRes = R.drawable.edit_pencil_icon_white_24dp,
                        title = stringResource(R.string.edit)
                    ) {
                        isContextMenuShown = false
                        item.onLongClick(listener)
                    }
                }
                if (item.hasRemoveAction) {
                    MenuItem(
                        iconRes = R.drawable.delete_icon_control_normal_24dp,
                        title = stringResource(R.string.file_list_action_remove_bookmark)
                    ) {
                        isContextMenuShown = false
                        item.onRemove(listener)
                    }
                }
            }
        }
    }
}

/** The width of the drawer, as long as the screen is wide enough. */
val NAVIGATION_DRAWER_WIDTH = 320.dp

@Composable
private fun SeparateDiskQuotaLine(
    disk: RemoteStorageDiskQuota,
    indicatorEnabled: Boolean,
    indicatorStyle: RemoteStorageQuotaIndicatorStyle,
    defaultIndicatorColor: Color,
    errorColor: Color,
    trackColor: Color,
    textColor: Color
) {
    val context = LocalContext.current
    val spaceText = remember(disk, context) {
        RemoteStorageQuotaManager.formatSubtitle(context, disk)
    } ?: return
    val lineText = if (!disk.path.isNullOrBlank()) {
        "${disk.path}: $spaceText"
    } else {
        spaceText
    }
    val ratio = disk.usedRatio
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = lineText,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                color = textColor,
                style = MaterialTheme.typography.bodySmall
            )
            if (indicatorEnabled && ratio != null && !indicatorStyle.isTrailingBadge()) {
                Spacer(modifier = Modifier.height(3.dp))
                RemoteStorageQuotaBarIndicator(
                    usedRatio = ratio,
                    style = indicatorStyle,
                    accentColor = quotaAccentColor(ratio, defaultIndicatorColor, errorColor),
                    trackColor = trackColor,
                    textColor = textColor
                )
            }
        }
        if (indicatorEnabled && ratio != null && indicatorStyle.isTrailingBadge()) {
            Spacer(modifier = Modifier.width(6.dp))
            RemoteStorageQuotaBadgeIndicator(
                usedRatio = ratio,
                style = indicatorStyle,
                accentColor = quotaAccentColor(ratio, defaultIndicatorColor, errorColor),
                trackColor = trackColor,
                textColor = textColor,
                size = 28.dp
            )
        }
    }
}
