/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.category

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import me.zhanghai.android.files.R
import me.zhanghai.android.files.navigation.NavigationIconColor

enum class FileCategory(
    val key: String,
    @param:StringRes val titleRes: Int,
    @param:StringRes val shortTitleRes: Int,
    @param:DrawableRes val iconRes: Int,
    val iconColor: NavigationIconColor
) {
    RECENT(
        key = "category:recent",
        titleRes = R.string.navigation_category_recent,
        shortTitleRes = R.string.navigation_category_recent_short,
        iconRes = R.drawable.recent_icon_white_24dp,
        iconColor = NavigationIconColor.BLUE
    ),
    DOCUMENTS(
        key = "category:documents",
        titleRes = R.string.navigation_category_documents,
        shortTitleRes = R.string.navigation_category_documents_short,
        iconRes = R.drawable.document_icon_white_24dp,
        iconColor = NavigationIconColor.TEAL
    ),
    APKS(
        key = "category:apks",
        titleRes = R.string.navigation_category_apks,
        shortTitleRes = R.string.navigation_category_apks_short,
        iconRes = R.drawable.apps_icon_white_24dp,
        iconColor = NavigationIconColor.PURPLE
    ),
    ARCHIVES(
        key = "category:archives",
        titleRes = R.string.navigation_category_archives,
        shortTitleRes = R.string.navigation_category_archives_short,
        iconRes = R.drawable.archive_icon_control_normal_24dp,
        iconColor = NavigationIconColor.ORANGE
    );

    companion object {
        fun fromKey(key: String): FileCategory? = entries.firstOrNull { it.key == key }
    }
}
