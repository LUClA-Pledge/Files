/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.fileproperties

import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.rememberViewModelStoreOwner
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import me.zhanghai.android.files.R
import me.zhanghai.android.files.app.clipboardManager
import me.zhanghai.android.files.util.Failure
import me.zhanghai.android.files.util.Loading
import me.zhanghai.android.files.util.Stateful
import me.zhanghai.android.files.util.Success
import me.zhanghai.android.files.util.copyText
import me.zhanghai.android.files.util.isTelevision
import me.zhanghai.android.files.util.showToast

/**
 * Gives [content] its own view models, cleared when it leaves the composition, like those of a
 * dialog fragment.
 */
@Composable
fun ViewModelStoreScope(content: @Composable () -> Unit) {
    CompositionLocalProvider(
        LocalViewModelStoreOwner provides rememberViewModelStoreOwner(),
        content = content
    )
}

// The requests to refresh the tab shown, from a button of the dialog on a TV, where pulling the tab
// needs touch.
val LocalFilePropertiesRefreshRequests = staticCompositionLocalOf<Flow<Unit>> { emptyFlow() }

private enum class TabState {
    LOADING,
    ERROR,
    CONTENT
}

/**
 * The content of a tab, shown once there's a value, which can then be refreshed by pulling, or with
 * [LocalFilePropertiesRefreshRequests] on a TV. An error is shown in place of the content, or as a
 * toast once there's a value.
 */
@Composable
fun <T : Any> FilePropertiesTab(
    stateful: Stateful<T>,
    onRefresh: () -> Unit,
    content: @Composable ColumnScope.(T) -> Unit
) {
    val context = LocalContext.current
    val isTelevision = remember(context) { context.isTelevision }
    val refreshRequests = LocalFilePropertiesRefreshRequests.current
    val currentOnRefresh by rememberUpdatedState(onRefresh)
    LaunchedEffect(refreshRequests) { refreshRequests.collect { currentOnRefresh() } }
    LaunchedEffect(stateful) {
        if (stateful is Failure) {
            stateful.throwable.printStackTrace()
            if (stateful.value != null) {
                context.showToast(stateful.throwable.toString())
            }
        }
    }
    AnimatedContent(
        targetState = stateful,
        modifier = Modifier.fillMaxSize(),
        transitionSpec = { fadeIn() togetherWith fadeOut() },
        contentKey = {
            when {
                it.value != null -> TabState.CONTENT
                it is Failure -> TabState.ERROR
                else -> TabState.LOADING
            }
        },
        label = "FilePropertiesTab"
    ) { targetStateful ->
        val value = targetStateful.value
        if (value != null) {
            val isRefreshing = targetStateful is Loading
            val tabContent = @Composable {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 24.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) { content(value) }
            }
            if (isTelevision) {
                Box(modifier = Modifier.fillMaxSize()) {
                    tabContent()
                    if (isRefreshing) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                }
            } else {
                PullToRefreshBox(
                    isRefreshing = isRefreshing,
                    onRefresh = onRefresh,
                    modifier = Modifier.fillMaxSize()
                ) {
                    tabContent()
                }
            }
        } else {
            StateBox(Modifier.fillMaxSize().padding(horizontal = 24.dp)) {
                if (targetStateful is Failure) {
                    ErrorText(targetStateful.throwable)
                } else {
                    CircularProgressIndicator()
                }
            }
        }
    }
}

/** A list loaded in the background, with its loading, error and empty states. */
@Composable
fun <T : Any> StatefulList(
    stateful: Stateful<List<T>>,
    key: (T) -> Any,
    modifier: Modifier = Modifier,
    state: LazyListState = rememberLazyListState(),
    item: @Composable (T) -> Unit
) {
    when (stateful) {
        is Loading -> StateBox(modifier) { CircularProgressIndicator() }
        is Failure -> StateBox(modifier) { ErrorText(stateful.throwable) }
        is Success ->
            if (stateful.value.isEmpty()) {
                StateBox(modifier) {
                    Text(
                        text = stringResource(R.string.empty),
                        style = MaterialTheme.typography.bodyLarge
                    )
                }
            } else {
                LazyColumn(modifier = modifier, state = state) {
                    items(stateful.value, key = key) { item(it) }
                }
            }
    }
}

@Composable
private fun StateBox(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 64.dp),
        contentAlignment = Alignment.Center
    ) { content() }
}

@Composable
private fun ErrorText(throwable: Throwable) {
    Text(
        text = throwable.toString(),
        textAlign = TextAlign.Center,
        style = MaterialTheme.typography.bodyLarge
    )
}

/**
 * A clean, borderless property info row. Read-only items use a transparent tap-to-copy row so
 * users can copy any value with a single tap without visual clutter; editable items (with
 * [onClick]) use a subtle tonal container with a trailing dropdown cue.
 */
@Composable
fun FilePropertiesItem(
    @StringRes labelRes: Int,
    text: String,
    onClick: (() -> Unit)? = null
) {
    FilePropertiesItemContent(labelRes = labelRes, text = text, isMonospace = false, onClick = onClick)
}

@Composable
fun FilePropertiesMonospaceItem(@StringRes labelRes: Int, text: String) {
    FilePropertiesItemContent(labelRes = labelRes, text = text, isMonospace = true, onClick = null)
}

@Composable
private fun FilePropertiesItemContent(
    @StringRes labelRes: Int,
    text: String,
    isMonospace: Boolean,
    onClick: (() -> Unit)?
) {
    val context = LocalContext.current
    val label = stringResource(labelRes)
    val shape = RoundedCornerShape(12.dp)
    if (onClick == null) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .clip(shape)
                .clickable { clipboardManager.copyText(text, context) },
            shape = shape,
            color = Color.Transparent
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = text,
                    style = if (isMonospace) {
                        MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace)
                    } else {
                        MaterialTheme.typography.bodyLarge
                    },
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
        }
        return
    }
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .clickable(onClick = onClick),
        shape = shape,
        color = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = text,
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
            Icon(
                painter = painterResource(R.drawable.expand_more_icon_white_24dp),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
