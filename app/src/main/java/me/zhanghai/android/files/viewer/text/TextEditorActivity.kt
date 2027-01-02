/*
 * Copyright (c) 2019 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.viewer.text

import android.os.Bundle
import android.util.LruCache
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import java8.nio.file.Path
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.zhanghai.android.files.R
import me.zhanghai.android.files.app.AppActivity
import me.zhanghai.android.files.theme.LocalAppColors
import me.zhanghai.android.files.ui.ActionButton
import me.zhanghai.android.files.ui.AppScaffold
import me.zhanghai.android.files.ui.AppTopAppBar
import me.zhanghai.android.files.ui.FastScroller
import me.zhanghai.android.files.ui.MenuItem
import me.zhanghai.android.files.ui.OverflowMenu
import me.zhanghai.android.files.ui.SingleChoiceDialog
import me.zhanghai.android.files.ui.asFastScrollable
import me.zhanghai.android.files.ui.rememberTextFieldKeyboard
import me.zhanghai.android.files.util.ActionState
import me.zhanghai.android.files.util.DataState
import me.zhanghai.android.files.util.createIntent
import me.zhanghai.android.files.util.extraPath
import me.zhanghai.android.files.util.isReady
import me.zhanghai.android.files.util.showToast
import me.zhanghai.android.files.util.startActivitySafe
import me.zhanghai.android.files.viewer.common.ReadingSystemBarsEffect
import me.zhanghai.android.files.viewer.hex.HexViewerActivity
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import kotlin.math.roundToInt

class TextEditorActivity : AppActivity() {
    private lateinit var file: Path

    override fun onCreate(savedInstanceState: Bundle?) {
        val file = intent.extraPath
        if (file == null) {
            super.onCreate(savedInstanceState)
            finish()
            return
        }
        this.file = file
        super.onCreate(savedInstanceState)
    }

    @Composable
    override fun Content() {
        val startInEditMode = intent.getBooleanExtra(EXTRA_START_IN_EDIT_MODE, false)
        TextEditorScreen(
            viewModel = viewModel { TextEditorViewModel(file) },
            startInEditMode = startInEditMode,
            onFinish = { finish() }
        )
    }

    companion object {
        const val EXTRA_START_IN_EDIT_MODE =
            "me.zhanghai.android.files.viewer.text.extra.START_IN_EDIT_MODE"
    }
}

@Composable
private fun TextEditorScreen(
    viewModel: TextEditorViewModel,
    startInEditMode: Boolean = false,
    onFinish: () -> Unit
) {
    val context = LocalContext.current
    val activity = LocalActivity.current
    val view = LocalView.current
    val coroutineScope = rememberCoroutineScope()

    val file by viewModel.file.collectAsStateWithLifecycle()
    val documentState by viewModel.documentState.collectAsStateWithLifecycle()
    val isEditMode by viewModel.isEditMode.collectAsStateWithLifecycle()
    val isTextChanged by viewModel.isTextChanged.collectAsStateWithLifecycle()
    val encoding by viewModel.encoding.collectAsStateWithLifecycle()
    val writeFileState by viewModel.writeFileState.collectAsStateWithLifecycle()

    val fileName = file.fileName.toString()
    val fileExtension = remember(fileName) { fileName.substringAfterLast('.', "") }
    val supportsSyntaxHighlight = remember(fileExtension) {
        SyntaxHighlighter.isHighlightableExtension(fileExtension)
    }

    var isHighlightEnabled by rememberSaveable(fileName) { mutableStateOf(supportsSyntaxHighlight) }
    var useMonospace by rememberSaveable(fileName) { mutableStateOf(supportsSyntaxHighlight) }
    var fontSizeSp by rememberSaveable { mutableFloatStateOf(TextReadingPrefs.getFontSizeSp(context)) }
    var isImmersive by rememberSaveable { mutableStateOf(false) }
    var isTopBarVisible by rememberSaveable { mutableStateOf(true) }

    var isSearchVisible by rememberSaveable { mutableStateOf(false) }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var searchHits by remember { mutableStateOf<List<TextSearchHit>>(emptyList()) }
    var activeHitIndex by remember { mutableIntStateOf(0) }
    var isSearching by remember { mutableStateOf(false) }

    var isCloseDialogShown by rememberSaveable { mutableStateOf(false) }
    var isReloadDialogShown by rememberSaveable { mutableStateOf(false) }
    var isEncodingDialogShown by rememberSaveable { mutableStateOf(false) }
    var isChaptersDialogShown by rememberSaveable { mutableStateOf(false) }
    var isJumpProgressDialogShown by rememberSaveable { mutableStateOf(false) }

    // Manage optional immersive system bars in read mode.
    val hideSystemBars = isImmersive && !isEditMode && !isTopBarVisible
    ReadingSystemBarsEffect(hideSystemBars = hideSystemBars)

    BackHandler(enabled = !isEditMode && isImmersive && !isTopBarVisible) {
        isTopBarVisible = true
    }

    LaunchedEffect(writeFileState) {
        when (writeFileState) {
            is ActionState.Success -> {
                context.showToast(R.string.text_editor_save_success)
                viewModel.finishWritingFile()
            }
            is ActionState.Error -> viewModel.finishWritingFile()
            else -> {}
        }
    }

    BackHandler(enabled = isEditMode) {
        if (isTextChanged) {
            isCloseDialogShown = true
        } else if (startInEditMode) {
            onFinish()
        } else {
            viewModel.exitEditMode()
        }
    }

    val document = (documentState as? DataState.Success)?.data
    var hasAutoEnteredEditMode by rememberSaveable(file, startInEditMode) { mutableStateOf(false) }
    LaunchedEffect(document, startInEditMode) {
        if (startInEditMode && !hasAutoEnteredEditMode && document != null) {
            hasAutoEnteredEditMode = true
            if (document.isEditable) {
                viewModel.enterEditMode { ok ->
                    if (!ok) context.showToast(R.string.text_editor_file_too_large)
                }
            } else {
                context.showToast(R.string.text_editor_file_too_large)
            }
        }
    }
    val initialPos = remember(file) { TextReadingPrefs.getReadingPosition(context, file) }
    val listState = rememberLazyListState(
        initialFirstVisibleItemIndex = initialPos.first,
        initialFirstVisibleItemScrollOffset = initialPos.second
    )

    // Restore clamped scroll position once the document is indexed.
    var restoredForDoc by remember { mutableStateOf<IndexedTextDocument?>(null) }
    LaunchedEffect(document) {
        if (document != null && restoredForDoc !== document) {
            restoredForDoc = document
            val (savedIdx, savedOff) = TextReadingPrefs.getReadingPosition(context, file)
            if (savedIdx in 0 until document.chunkCount) {
                listState.scrollToItem(savedIdx, savedOff)
            }
        }
    }

    // Persist reading position automatically while browsing.
    @OptIn(kotlinx.coroutines.FlowPreview::class)
    LaunchedEffect(listState, document, isEditMode) {
        if (document == null || isEditMode) return@LaunchedEffect
        snapshotFlow { listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset }
            .debounce(400)
            .collect { (idx, off) ->
                TextReadingPrefs.saveReadingPosition(context, file, idx, off)
            }
    }

    // Auto-hide top bar on scroll down; reveal on scroll up or reaching top (Read Mode only).
    LaunchedEffect(listState, isEditMode, isSearchVisible) {
        if (isEditMode || isSearchVisible) {
            isTopBarVisible = true
            return@LaunchedEffect
        }
        var prevIndex = listState.firstVisibleItemIndex
        var prevOffset = listState.firstVisibleItemScrollOffset
        snapshotFlow { listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset }
            .collect { (idx, off) ->
                val down = idx > prevIndex || (idx == prevIndex && off - prevOffset > 28)
                val up = idx < prevIndex || (idx == prevIndex && prevOffset - off > 28)
                when {
                    idx == 0 && off < 24 -> isTopBarVisible = true
                    down -> isTopBarVisible = false
                    up -> isTopBarVisible = true
                }
                prevIndex = idx
                prevOffset = off
            }
    }

    // Debounced streaming full-file search.
    LaunchedEffect(document, searchQuery, isSearchVisible) {
        if (!isSearchVisible || document == null || searchQuery.isBlank()) {
            searchHits = emptyList()
            activeHitIndex = 0
            isSearching = false
            return@LaunchedEffect
        }
        delay(220)
        isSearching = true
        val hits = document.search(searchQuery)
        searchHits = hits
        activeHitIndex = 0
        isSearching = false
        if (hits.isNotEmpty()) {
            listState.scrollToItem(hits[0].chunkIndex)
        }
    }

    val titleText = stringResource(
        if (isTextChanged) R.string.text_editor_title_changed_format else R.string.text_editor_title_format,
        fileName
    )

    if (isEditMode) {
        // Edit mode keeps a persistent top bar with Save and Back-to-Read actions.
        AppScaffold(
            title = titleText,
            actions = {
                IconButton(
                    onClick = {
                        viewModel.writeFile(file, viewModel.textFieldState.text.toString(), context)
                    },
                    enabled = writeFileState.isReady
                ) {
                    Icon(
                        painter = painterResource(R.drawable.save_icon_white_24dp),
                        contentDescription = stringResource(R.string.save)
                    )
                }
                OverflowMenu { dismiss ->
                    MenuItem(null, stringResource(R.string.text_reader_switch_to_read)) {
                        dismiss()
                        if (isTextChanged) {
                            isCloseDialogShown = true
                        } else {
                            viewModel.exitEditMode()
                        }
                    }
                    if (fileExtension.equals("json", ignoreCase = true)) {
                        MenuItem(null, stringResource(R.string.text_editor_format_json)) {
                            dismiss()
                            val formatted = SyntaxHighlighter.tryFormatJson(
                                viewModel.textFieldState.text.toString()
                            )
                            if (formatted != null) {
                                viewModel.textFieldState.edit { replace(0, length, formatted) }
                                viewModel.isTextChanged.value = true
                            } else {
                                context.showToast(R.string.text_editor_format_json_error)
                            }
                        }
                    }
                    MenuItem(
                        null,
                        stringResource(
                            if (useMonospace) R.string.text_editor_font_default
                            else R.string.text_editor_font_monospace
                        )
                    ) {
                        dismiss()
                        useMonospace = !useMonospace
                    }
                }
            }
        ) { contentPadding ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(contentPadding)
                    .imePadding()
            ) {
                TextEditorTextField(viewModel, useMonospace, fontSizeSp)
            }
        }
    } else {
        // Default fast virtualized Read Mode with auto-hiding top bar & tap-to-toggle.
        var topBarHeightPx by remember { mutableIntStateOf(0) }
        val topBarHeightDp = with(LocalDensity.current) { topBarHeightPx.toDp() }
        val progressPercent by remember(document, listState) {
            derivedStateOf {
                val total = (document?.chunkCount ?: 1).coerceAtLeast(1)
                if (total <= 1) 100
                else ((listState.firstVisibleItemIndex.toFloat() / (total - 1)) * 100f)
                    .roundToInt()
                    .coerceIn(0, 100)
            }
        }

        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.background
        ) {
            Box(modifier = Modifier.fillMaxSize()) {
                when (documentState) {
                    is DataState.Loading -> {
                        Box(
                            modifier = Modifier.fillMaxSize(),
                            contentAlignment = Alignment.Center
                        ) {
                            CircularProgressIndicator()
                        }
                    }
                    is DataState.Error -> {
                        TextEditorError(
                            throwable = (documentState as DataState.Error).throwable,
                            onOpenAsHex = {
                                context.startActivitySafe(
                                    HexViewerActivity::class.createIntent().apply { extraPath = file }
                                )
                            }
                        )
                    }
                    is DataState.Success -> {
                        val doc = document!!
                        VirtualizedTextReader(
                            document = doc,
                            listState = listState,
                            extension = fileExtension,
                            highlightEnabled = isHighlightEnabled && supportsSyntaxHighlight,
                            searchQuery = if (isSearchVisible) searchQuery else "",
                            useMonospace = useMonospace,
                            fontSizeSp = fontSizeSp,
                            onFontSizeChange = { newSize, persist ->
                                fontSizeSp = newSize
                                if (persist) {
                                    TextReadingPrefs.setFontSizeSp(context, newSize)
                                }
                            },
                            topPadding = if (isSearchVisible) topBarHeightDp else topBarHeightDp,
                            onTapContent = {
                                if (!isSearchVisible) {
                                    isTopBarVisible = !isTopBarVisible
                                }
                            }
                        )
                    }
                }

                // Subtle bottom-right reading progress pill (tap to jump anywhere in file).
                AnimatedVisibility(
                    visible = document != null && (isTopBarVisible || listState.isScrollInProgress),
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .windowInsetsPadding(WindowInsets.navigationBars)
                        .padding(16.dp),
                    enter = fadeIn(),
                    exit = fadeOut()
                ) {
                    Surface(
                        onClick = { isJumpProgressDialogShown = true },
                        shape = RoundedCornerShape(20.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.92f),
                        shadowElevation = 2.dp
                    ) {
                        Text(
                            text = "$progressPercent%",
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }

                // Auto-hiding top app bar + optional inline search bar.
                AnimatedVisibility(
                    visible = isTopBarVisible || isSearchVisible,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .onSizeChanged { topBarHeightPx = it.height },
                    enter = fadeIn() + slideInVertically { -it },
                    exit = fadeOut() + slideOutVertically { -it }
                ) {
                    Surface(
                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.96f),
                        shadowElevation = 2.dp
                    ) {
                        Column {
                            AppTopAppBar(
                                title = titleText,
                                actions = {
                                    ActionButton(
                                        R.drawable.search_icon_control_normal_24dp,
                                        stringResource(R.string.search)
                                    ) {
                                        isSearchVisible = !isSearchVisible
                                        if (!isSearchVisible) searchQuery = ""
                                    }
                                    if (document != null && document.chapters.isNotEmpty()) {
                                        ActionButton(
                                            R.drawable.toc_icon_white_24dp,
                                            stringResource(R.string.text_reader_chapters)
                                        ) {
                                            isChaptersDialogShown = true
                                        }
                                    }
                                    if (document?.isEditable == true) {
                                        ActionButton(
                                            R.drawable.edit_pencil_icon_white_24dp,
                                            stringResource(R.string.text_editor_switch_to_edit)
                                        ) {
                                            viewModel.enterEditMode { ok ->
                                                if (!ok) context.showToast(R.string.text_editor_file_too_large)
                                            }
                                        }
                                    }
                                    OverflowMenu { dismiss ->
                                        MenuItem(null, stringResource(R.string.viewer_font_larger)) {
                                            dismiss()
                                            fontSizeSp = (fontSizeSp + 2f).coerceAtMost(36f)
                                            TextReadingPrefs.setFontSizeSp(context, fontSizeSp)
                                        }
                                        MenuItem(null, stringResource(R.string.viewer_font_smaller)) {
                                            dismiss()
                                            fontSizeSp = (fontSizeSp - 2f).coerceAtLeast(10f)
                                            TextReadingPrefs.setFontSizeSp(context, fontSizeSp)
                                        }
                                        if (document != null && document.chunkCount > 1) {
                                            MenuItem(null, stringResource(R.string.text_reader_jump_progress)) {
                                                dismiss()
                                                isJumpProgressDialogShown = true
                                            }
                                        }
                                        if (supportsSyntaxHighlight) {
                                            MenuItem(
                                                null,
                                                stringResource(
                                                    if (isHighlightEnabled) R.string.text_reader_disable_highlight
                                                    else R.string.text_editor_switch_to_highlight
                                                )
                                            ) {
                                                dismiss()
                                                isHighlightEnabled = !isHighlightEnabled
                                            }
                                        }
                                        MenuItem(
                                            null,
                                            stringResource(
                                                if (useMonospace) R.string.text_editor_font_default
                                                else R.string.text_editor_font_monospace
                                            )
                                        ) {
                                            dismiss()
                                            useMonospace = !useMonospace
                                        }
                                        MenuItem(
                                            null,
                                            stringResource(
                                                if (isImmersive) R.string.text_reader_exit_immersive
                                                else R.string.text_reader_enter_immersive
                                            )
                                        ) {
                                            dismiss()
                                            if (!isImmersive) {
                                                isImmersive = true
                                                isTopBarVisible = false
                                            } else {
                                                isImmersive = false
                                                isTopBarVisible = true
                                            }
                                        }
                                        MenuItem(null, stringResource(R.string.text_editor_encoding)) {
                                            dismiss()
                                            isEncodingDialogShown = true
                                        }
                                        MenuItem(null, stringResource(R.string.viewer_open_as_hex)) {
                                            dismiss()
                                            context.startActivitySafe(
                                                HexViewerActivity::class.createIntent().apply {
                                                    extraPath = file
                                                }
                                            )
                                        }
                                        MenuItem(
                                            R.drawable.refresh_icon_control_normal_24dp,
                                            stringResource(R.string.reload)
                                        ) {
                                            dismiss()
                                            viewModel.reload()
                                        }
                                    }
                                }
                            )
                            if (isSearchVisible) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 12.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    OutlinedTextField(
                                        value = searchQuery,
                                        onValueChange = { searchQuery = it },
                                        modifier = Modifier.weight(1f),
                                        placeholder = { Text(stringResource(R.string.search)) },
                                        singleLine = true
                                    )
                                    if (isSearching) {
                                        CircularProgressIndicator(
                                            modifier = Modifier
                                                .padding(horizontal = 8.dp)
                                                .size(20.dp),
                                            strokeWidth = 2.dp
                                        )
                                    } else if (searchHits.isNotEmpty()) {
                                        Text(
                                            text = "${activeHitIndex + 1}/${searchHits.size}",
                                            style = MaterialTheme.typography.labelMedium,
                                            modifier = Modifier.padding(horizontal = 4.dp)
                                        )
                                        TextButton(onClick = {
                                            val prev = (activeHitIndex - 1 + searchHits.size) % searchHits.size
                                            activeHitIndex = prev
                                            coroutineScope.launch {
                                                listState.scrollToItem(searchHits[prev].chunkIndex)
                                            }
                                        }) { Text("↑") }
                                        TextButton(onClick = {
                                            val next = (activeHitIndex + 1) % searchHits.size
                                            activeHitIndex = next
                                            coroutineScope.launch {
                                                listState.scrollToItem(searchHits[next].chunkIndex)
                                            }
                                        }) { Text("↓") }
                                    }
                                }
                            }
                            HorizontalDivider()
                        }
                    }
                }
            }
        }
    }

    if (isCloseDialogShown) {
        KeepEditingDialog(
            text = stringResource(R.string.text_editor_close_message),
            otherActionText = stringResource(R.string.discard),
            onOtherAction = {
                viewModel.isTextChanged.value = false
                if (isEditMode && !startInEditMode) {
                    viewModel.exitEditMode()
                } else {
                    onFinish()
                }
            },
            onDismissRequest = { isCloseDialogShown = false }
        )
    }
    if (isReloadDialogShown) {
        KeepEditingDialog(
            text = stringResource(R.string.text_editor_reload_message),
            otherActionText = stringResource(R.string.reload),
            onOtherAction = {
                viewModel.isTextChanged.value = false
                viewModel.reload()
            },
            onDismissRequest = { isReloadDialogShown = false }
        )
    }
    if (isEncodingDialogShown) {
        val charsets = remember {
            val preferredNames = listOf("UTF-8", "GB18030", "GBK", "Big5", "UTF-16LE", "UTF-16BE", "Shift_JIS", "ISO-8859-1")
            val preferred = preferredNames.mapNotNull { name ->
                runCatching { Charset.forName(name) }.getOrNull()
            }
            val rest = Charset.availableCharsets().values.filter { it !in preferred }
            preferred + rest
        }
        SingleChoiceDialog(
            title = stringResource(R.string.text_editor_encoding),
            entries = charsets,
            entryLabel = { it.displayName() },
            selectedEntry = encoding,
            onEntrySelected = {
                isEncodingDialogShown = false
                viewModel.selectEncoding(it)
            },
            onDismissRequest = { isEncodingDialogShown = false }
        )
    }
    if (isChaptersDialogShown && document != null) {
        AlertDialog(
            onDismissRequest = { isChaptersDialogShown = false },
            title = {
                Text("${stringResource(R.string.text_reader_chapters)} (${document.chapters.size})")
            },
            text = {
                LazyColumn(modifier = Modifier.heightIn(max = 420.dp)) {
                    itemsIndexed(document.chapters) { _, chapter ->
                        Text(
                            text = chapter.title,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    isChaptersDialogShown = false
                                    coroutineScope.launch {
                                        listState.scrollToItem(chapter.chunkIndex)
                                    }
                                }
                                .padding(vertical = 10.dp, horizontal = 4.dp)
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { isChaptersDialogShown = false }) {
                    Text(stringResource(R.string.close))
                }
            }
        )
    }
    if (isJumpProgressDialogShown && document != null) {
        var sliderVal by remember {
            mutableFloatStateOf(
                if (document.chunkCount <= 1) 0f
                else listState.firstVisibleItemIndex.toFloat() / (document.chunkCount - 1)
            )
        }
        AlertDialog(
            onDismissRequest = { isJumpProgressDialogShown = false },
            title = { Text(stringResource(R.string.text_reader_jump_progress)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "${(sliderVal * 100f).roundToInt()}%",
                        style = MaterialTheme.typography.titleMedium
                    )
                    Slider(value = sliderVal, onValueChange = { sliderVal = it })
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    isJumpProgressDialogShown = false
                    val target = (sliderVal * (document.chunkCount - 1)).roundToInt()
                        .coerceIn(0, document.chunkCount - 1)
                    coroutineScope.launch { listState.scrollToItem(target) }
                }) {
                    Text(stringResource(android.R.string.ok))
                }
            },
            dismissButton = {
                TextButton(onClick = { isJumpProgressDialogShown = false }) {
                    Text(stringResource(android.R.string.cancel))
                }
            }
        )
    }
}

@Composable
private fun VirtualizedTextReader(
    document: IndexedTextDocument,
    listState: androidx.compose.foundation.lazy.LazyListState,
    extension: String,
    highlightEnabled: Boolean,
    searchQuery: String,
    useMonospace: Boolean,
    fontSizeSp: Float,
    onFontSizeChange: (Float, Boolean) -> Unit,
    topPadding: androidx.compose.ui.unit.Dp,
    onTapContent: () -> Unit
) {
    val isDark = LocalAppColors.current.isDark
    val highlightCache = remember(document, extension, isDark, searchQuery, highlightEnabled) {
        LruCache<Int, AnnotatedString>(24)
    }
    val textStyle = MaterialTheme.typography.bodyMedium.copy(
        fontFamily = if (useMonospace) FontFamily.Monospace else FontFamily.Default,
        fontSize = fontSizeSp.sp,
        lineHeight = (fontSizeSp * 1.55f).sp,
        color = LocalContentColor.current
    )
    var currentFontSize by remember { mutableFloatStateOf(fontSizeSp) }
    currentFontSize = fontSizeSp

    Box(
        modifier = Modifier
            .fillMaxSize()
            .pointerInput(onTapContent) {
                detectTapGestures(onTap = { onTapContent() })
            }
            .pointerInput(Unit) {
                awaitEachGesture {
                    var didZoom = false
                    while (true) {
                        val event = awaitPointerEvent()
                        val pressedCount = event.changes.count { it.pressed }
                        if (pressedCount >= 2) {
                            val zoom = event.calculateZoom()
                            if (zoom != 1f) {
                                didZoom = true
                                val updated = (currentFontSize * zoom).coerceIn(10f, 36f)
                                currentFontSize = updated
                                onFontSizeChange(updated, false)
                            }
                            event.changes.forEach { it.consume() }
                        } else if (pressedCount == 0) {
                            if (didZoom) {
                                onFontSizeChange(currentFontSize, true)
                            }
                            break
                        }
                    }
                }
            }
    ) {
        SelectionContainer {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(
                    start = 16.dp,
                    end = 16.dp,
                    top = topPadding + 12.dp,
                    bottom = 64.dp
                )
            ) {
                items(count = document.chunkCount, key = { it }) { index ->
                    val annotated by produceState<AnnotatedString?>(
                        initialValue = highlightCache.get(index)
                            ?: document.getCachedChunk(index)?.let { raw ->
                                if (!highlightEnabled && searchQuery.isEmpty()) AnnotatedString(raw) else null
                            },
                        key1 = document,
                        key2 = index,
                        key3 = Triple(highlightEnabled, searchQuery, isDark)
                    ) {
                        val cached = highlightCache.get(index)
                        if (cached != null) {
                            value = cached
                            return@produceState
                        }
                        val computed = withContext(Dispatchers.Default) {
                            val raw = document.readChunk(index)
                            if (highlightEnabled || searchQuery.isNotEmpty()) {
                                SyntaxHighlighter.highlight(
                                    text = raw,
                                    extension = if (highlightEnabled) extension else "",
                                    isDark = isDark,
                                    searchQuery = searchQuery
                                )
                            } else {
                                AnnotatedString(raw)
                            }
                        }
                        highlightCache.put(index, computed)
                        value = computed
                    }
                    val rendered = annotated
                    if (rendered != null) {
                        Text(
                            text = rendered,
                            style = textStyle,
                            modifier = Modifier.fillMaxWidth()
                        )
                    } else {
                        Spacer(modifier = Modifier.heightIn(min = 120.dp))
                    }
                }
            }
        }
        FastScroller(
            scrollable = listState.asFastScrollable(),
            modifier = Modifier
                .align(Alignment.TopEnd)
                .windowInsetsPadding(WindowInsets.statusBars)
                .padding(top = topPadding)
        )
    }
}

@Composable
private fun TextEditorTextField(
    viewModel: TextEditorViewModel,
    useMonospace: Boolean,
    fontSizeSp: Float
) {
    val scrollState = rememberScrollState()
    Box(modifier = Modifier.fillMaxSize()) {
        val keyboard = rememberTextFieldKeyboard()
        BasicTextField(
            state = viewModel.textFieldState,
            modifier = Modifier
                .fillMaxSize()
                .then(keyboard.modifier),
            inputTransformation = InputTransformation { viewModel.isTextChanged.value = true },
            keyboardOptions = keyboard.keyboardOptions,
            textStyle = MaterialTheme.typography.bodyMedium.copy(
                fontFamily = if (useMonospace) FontFamily.Monospace else FontFamily.Default,
                fontSize = fontSizeSp.sp,
                lineHeight = (fontSizeSp * 1.45f).sp,
                color = LocalContentColor.current
            ),
            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
            scrollState = scrollState,
            decorator = { innerTextField ->
                Box(modifier = Modifier.padding(16.dp)) { innerTextField() }
            }
        )
        FastScroller(
            scrollable = scrollState.asFastScrollable(),
            modifier = Modifier.align(Alignment.TopEnd)
        )
    }
}

@Composable
private fun TextEditorError(throwable: Throwable?, onOpenAsHex: () -> Unit) {
    LaunchedEffect(throwable) { throwable?.printStackTrace() }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(bottom = 32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(
            painter = painterResource(R.drawable.error_icon_white_240dp),
            contentDescription = null,
            modifier = Modifier.size(160.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = throwable?.localizedMessage ?: stringResource(R.string.media_viewer_error),
            modifier = Modifier.padding(16.dp),
            textAlign = TextAlign.Center,
            style = MaterialTheme.typography.bodyLarge
        )
        TextButton(onClick = onOpenAsHex) {
            Text(stringResource(R.string.viewer_open_as_hex))
        }
    }
}

@Composable
private fun KeepEditingDialog(
    text: String,
    otherActionText: String,
    onOtherAction: () -> Unit,
    onDismissRequest: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismissRequest,
        confirmButton = {
            TextButton(onClick = onDismissRequest) { Text(stringResource(R.string.keep_editing)) }
        },
        dismissButton = {
            TextButton(
                onClick = {
                    onDismissRequest()
                    onOtherAction()
                }
            ) { Text(otherActionText) }
        },
        text = { Text(text) }
    )
}
