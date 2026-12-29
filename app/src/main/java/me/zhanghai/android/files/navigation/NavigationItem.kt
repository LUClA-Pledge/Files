/*
 * Copyright (c) 2018 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.navigation

import android.content.Context
import android.content.Intent
import androidx.annotation.DrawableRes
import java8.nio.file.Path
import me.zhanghai.android.files.app.Destination
import me.zhanghai.android.files.category.FileCategory

sealed interface NavigationNewTabTarget {
    data class Directory(val path: Path) : NavigationNewTabTarget
    data class Category(val category: FileCategory) : NavigationNewTabTarget
}

abstract class NavigationItem {
    abstract val id: Long

    @get:DrawableRes
    abstract val iconRes: Int

    // The icon is tinted like the title when there's no color for it.
    open val iconColor: NavigationIconColor? = null

    abstract fun getTitle(context: Context): String

    open fun getSubtitle(context: Context): String? = null

    // Non-null for remote storages whose capacity is fetched asynchronously via
    // RemoteStorageQuotaManager instead of synchronously via Linux statvfs.
    open val remoteStorageId: Long? = null

    // Whether to indent this row, to show it's nested under a group (e.g. one of several partitions
    // of the same removable drive).
    open val isIndented: Boolean = false

    // Whether this is a non-interactive section header (e.g. the parent row of a removable drive
    // whose partitions are listed beneath it). Such rows aren't clickable or focusable.
    open val isHeader: Boolean = false

    // The folder this item opens, which it's checked in, as well as in its subfolders when no other
    // item opens them.
    open val checkedPath: Path? = null

    // The top-level category this item opens, when active inside the shared drawer host.
    open val checkedCategory: FileCategory? = null

    // Target to open when the user chooses "Open in new tab" from the long-press action sheet.
    open val newTabTarget: NavigationNewTabTarget? = null

    // Whether long-press also has an edit/manage action alongside "Open in new tab".
    open val hasEditAction: Boolean = false

    // Whether long-press offers a quick remove action (e.g. removing a bookmark directly).
    open val hasRemoveAction: Boolean = false

    abstract fun onClick(listener: Listener)

    open fun onLongClick(listener: Listener): Boolean = false

    open fun onRemove(listener: Listener) {}

    interface Listener {
        val currentPath: Path
        fun navigateTo(path: Path)
        fun navigateToRoot(path: Path)
        fun openCategory(category: FileCategory) {}
        fun openPathInNewTab(path: Path) {}
        fun openCategoryInNewTab(category: FileCategory) {}
        fun launchIntent(intent: Intent)
        fun navigate(destination: Destination)
        fun showToast(textRes: Int)
        fun closeNavigationDrawer()
    }
}
