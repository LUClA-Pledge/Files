/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.ui

import android.content.Context
import android.view.WindowManager
import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import me.zhanghai.android.files.R

private val MENU_SHAPE = RoundedCornerShape(16.dp)
private const val MENU_BACKGROUND_DIM = 0.24f

/** A menu over its anchor, with rounded corners and subtle background dimming behind it. */
@Composable
fun RoundedDropdownMenu(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    offset: DpOffset = DpOffset(0.dp, 0.dp),
    content: @Composable ColumnScope.() -> Unit
) {
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismissRequest,
        offset = offset,
        shape = MENU_SHAPE
    ) {
        val view = LocalView.current
        SideEffect {
            val root = view.rootView
            val params = root.layoutParams as? WindowManager.LayoutParams
            if (params != null &&
                ((params.flags and WindowManager.LayoutParams.FLAG_DIM_BEHIND) == 0 ||
                    params.dimAmount != MENU_BACKGROUND_DIM)
            ) {
                params.flags = params.flags or WindowManager.LayoutParams.FLAG_DIM_BEHIND
                params.dimAmount = MENU_BACKGROUND_DIM
                val wm = root.context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
                runCatching { wm?.updateViewLayout(root, params) }
            }
        }
        content()
    }
}

/** An item of a menu, with its icon if any and an optional trailing icon. */
@Composable
fun MenuItem(
    @DrawableRes iconRes: Int?,
    title: String,
    enabled: Boolean = true,
    trailingContent: (@Composable () -> Unit)? = null,
    onClick: () -> Unit
) {
    DropdownMenuItem(
        text = { Text(title) },
        onClick = onClick,
        leadingIcon = iconRes?.let {
            { Icon(painter = painterResource(it), contentDescription = null) }
        },
        trailingIcon = trailingContent,
        enabled = enabled
    )
}

/** A line between the groups of items of a menu. */
@Composable
fun MenuDivider() {
    HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
}

/**
 * An overflow button in an app bar, opening a menu whose content gets a function closing it. Each
 * of [showRequests] opens it too, like the menu key of a remote.
 */
@Composable
fun OverflowMenu(
    showRequests: Flow<Unit> = emptyFlow(),
    content: @Composable ColumnScope.(dismiss: () -> Unit) -> Unit
) {
    var isMenuShown by remember { mutableStateOf(false) }
    LaunchedEffect(showRequests) { showRequests.collect { isMenuShown = true } }
    Box {
        IconButton(onClick = { isMenuShown = true }) {
            Icon(
                painter = painterResource(R.drawable.more_vertical_icon_white_24dp),
                contentDescription = stringResource(R.string.more_options)
            )
        }
        RoundedDropdownMenu(expanded = isMenuShown, onDismissRequest = { isMenuShown = false }) {
            content { isMenuShown = false }
        }
    }
}

/** Calls [onMenuKey] for the menu key, like the one of a remote opening more options. */
fun Modifier.onMenuKey(onMenuKey: () -> Unit): Modifier =
    onKeyEvent {
        val isMenuKey = it.type == KeyEventType.KeyDown && it.key == Key.Menu
        if (isMenuKey) {
            onMenuKey()
        }
        isMenuKey
    }

/**
 * Holding the key of a click repeats it, and a clickable only handles the first press, so the
 * others would move the focus into it, to the first button it holds.
 */
fun Modifier.ignoreClickKeyRepeat(): Modifier =
    onKeyEvent {
        it.type == KeyEventType.KeyDown && it.nativeKeyEvent.repeatCount > 0 &&
            (it.key == Key.DirectionCenter || it.key == Key.Enter || it.key == Key.NumPadEnter)
    }
