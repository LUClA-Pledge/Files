/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.viewer.font

import android.graphics.Typeface
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java8.nio.file.Path
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.zhanghai.android.files.R
import me.zhanghai.android.files.app.AppActivity
import me.zhanghai.android.files.ui.AppScaffold
import me.zhanghai.android.files.ui.queryDisplayName
import me.zhanghai.android.files.util.extraPath
import me.zhanghai.android.files.viewer.common.ViewerInput
import kotlin.math.roundToInt

/**
 * Built-in TrueType / OpenType (.ttf / .otf / .ttc) font previewer with live custom sample input
 * and multi-size waterfall specimens.
 */
class FontViewerActivity : AppActivity() {
    @Composable
    override fun Content() {
        val path = intent.extraPath
        val uri = intent.data
        if (path == null && uri == null) {
            LaunchedEffect(Unit) { finish() }
            return
        }
        FontViewerScreen(path = path, uri = uri)
    }
}

private sealed interface FontLoadState {
    data object Loading : FontLoadState
    data class Error(val message: String) : FontLoadState
    data class Ready(
        val fontFamily: FontFamily,
        val handle: ViewerInput.LocalFileHandle
    ) : FontLoadState
}

@Composable
private fun FontViewerScreen(path: Path?, uri: Uri?) {
    val context = LocalContext.current
    val title by produceState(
        path?.fileName?.toString() ?: uri?.lastPathSegment.orEmpty(),
        context,
        path,
        uri
    ) {
        if (path == null && uri != null) {
            context.queryDisplayName(uri)?.let { value = it }
        }
    }

    var loadState by remember(path, uri) { mutableStateOf<FontLoadState>(FontLoadState.Loading) }
    var sampleText by remember {
        mutableStateOf("The quick brown fox jumps over the lazy dog.\n落霞与孤鹜齐飞，秋水共长天一色。\n0123456789 !@#\$%^&*() []{}")
    }
    var fontSizeSp by remember { mutableFloatStateOf(22f) }

    LaunchedEffect(path, uri) {
        loadState = FontLoadState.Loading
        loadState = try {
            val ext = title.substringAfterLast('.', "ttf")
            val handle = ViewerInput.materializeToFile(context, path, uri, ext)
            val typeface = withContext(Dispatchers.IO) { Typeface.createFromFile(handle.file) }
            FontLoadState.Ready(FontFamily(typeface), handle)
        } catch (t: Throwable) {
            t.printStackTrace()
            FontLoadState.Error(t.message ?: t.toString())
        }
    }

    DisposableEffect(loadState) {
        val ready = loadState as? FontLoadState.Ready
        onDispose { ready?.handle?.close() }
    }

    AppScaffold(
        title = title.ifEmpty { stringResource(R.string.font_viewer_title) }
    ) { contentPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(contentPadding)
        ) {
            when (val state = loadState) {
                FontLoadState.Loading -> CircularProgressIndicator(
                    modifier = Modifier.align(Alignment.Center)
                )
                is FontLoadState.Error -> Text(
                    text = state.message,
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(24.dp),
                    color = MaterialTheme.colorScheme.error
                )
                is FontLoadState.Ready -> {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        OutlinedTextField(
                            value = sampleText,
                            onValueChange = { sampleText = it },
                            label = { Text(stringResource(R.string.font_viewer_sample_label)) },
                            modifier = Modifier.fillMaxWidth()
                        )
                        Text(
                            text = "${fontSizeSp.roundToInt()} sp",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Slider(
                            value = fontSizeSp,
                            onValueChange = { fontSizeSp = it },
                            valueRange = 12f..48f
                        )
                        Text(
                            text = sampleText,
                            fontFamily = state.fontFamily,
                            fontSize = fontSizeSp.sp,
                            lineHeight = (fontSizeSp * 1.4f).sp
                        )
                        HorizontalDivider()
                        for (size in listOf(14, 18, 24, 32)) {
                            Text(
                                text = "$size sp",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                text = "AaBbCcDdEeFfGg 0123456789 质感文件预览",
                                fontFamily = state.fontFamily,
                                fontSize = size.sp,
                                lineHeight = (size * 1.35f).sp
                            )
                        }
                    }
                }
            }
        }
    }
}
