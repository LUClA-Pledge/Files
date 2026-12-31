package me.zhanghai.android.files.category

import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import java8.nio.file.Files
import java8.nio.file.Path
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.parcelize.Parcelize
import me.zhanghai.android.files.R
import me.zhanghai.android.files.app.Destination
import me.zhanghai.android.files.app.LocalNavigator
import me.zhanghai.android.files.file.MimeType
import me.zhanghai.android.files.file.asFileSize
import me.zhanghai.android.files.file.fileProviderUri
import me.zhanghai.android.files.file.iconRes
import me.zhanghai.android.files.file.isApk
import me.zhanghai.android.files.file.isVideo
import me.zhanghai.android.files.file.loadFileItem
import me.zhanghai.android.files.filejob.FileJobService
import me.zhanghai.android.files.filelist.ChromeTabCounterButton
import me.zhanghai.android.files.filelist.FileListActivity
import me.zhanghai.android.files.filelist.FileSortOptions
import me.zhanghai.android.files.filelist.FileViewType
import me.zhanghai.android.files.filelist.GridColumnSelectorRow
import me.zhanghai.android.files.filelist.LocalFileListNavigationBridge
import me.zhanghai.android.files.filelist.NaturalNameComparator
import me.zhanghai.android.files.filelist.TransferToStorageDialog
import me.zhanghai.android.files.filelist.isListable
import me.zhanghai.android.files.filelist.semanticTypeRank
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.files.ui.AppScaffold
import me.zhanghai.android.files.ui.MenuDivider
import me.zhanghai.android.files.ui.MenuItem
import me.zhanghai.android.files.ui.NavigateUpButton
import me.zhanghai.android.files.ui.RoundedDropdownMenu
import me.zhanghai.android.files.util.createInstallPackageIntent
import me.zhanghai.android.files.util.createSendStreamIntent
import me.zhanghai.android.files.util.createViewIntent
import me.zhanghai.android.files.util.showToast
import me.zhanghai.android.files.util.startActivitySafe
import me.zhanghai.android.files.util.withChooser
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Parcelize
data class FileCategoryDestination(val category: FileCategory) : Destination {
    @Composable
    override fun Content() {
        FileCategoryScreen(category = category, embedded = false)
    }
}

/**
 * Top-level embedded category view sharing the main navigation drawer, Chrome-style tab counter,
 * and quick-switch category chips directly inside [FileListScreen].
 */
@Composable
fun EmbeddedFileCategoryScreen(
    category: FileCategory,
    onSelectCategory: (FileCategory) -> Unit,
    onNavigationIconClick: () -> Unit,
    tabCount: Int,
    onOpenTabSwitcher: () -> Unit,
    onNewTab: () -> Unit,
    isPreloadingRemote: Boolean
) {
    FileCategoryScreen(
        category = category,
        embedded = true,
        onSelectCategory = onSelectCategory,
        onNavigationIconClick = onNavigationIconClick,
        tabCount = tabCount,
        onOpenTabSwitcher = onOpenTabSwitcher,
        onNewTab = onNewTab,
        isPreloadingRemote = isPreloadingRemote
    )
}

private object CategorySortPrefs {
    private const val PREF_NAME = "category_sort_prefs"

    fun load(context: android.content.Context): Triple<FileSortOptions.By, FileSortOptions.Order, FileViewType> {
        val prefs = context.getSharedPreferences(PREF_NAME, android.content.Context.MODE_PRIVATE)
        val byOrdinal = prefs.getInt("by", FileSortOptions.By.LAST_MODIFIED.ordinal)
        val orderOrdinal = prefs.getInt("order", FileSortOptions.Order.DESCENDING.ordinal)
        val viewOrdinal = prefs.getInt("view_type", FileViewType.LIST.ordinal)
        val by = FileSortOptions.By.entries.getOrElse(byOrdinal) { FileSortOptions.By.LAST_MODIFIED }
        val order = FileSortOptions.Order.entries.getOrElse(orderOrdinal) { FileSortOptions.Order.DESCENDING }
        val viewType = FileViewType.entries.getOrElse(viewOrdinal) { FileViewType.LIST }
        return Triple(by, order, viewType)
    }

    fun save(
        context: android.content.Context,
        by: FileSortOptions.By,
        order: FileSortOptions.Order,
        viewType: FileViewType
    ) {
        context.getSharedPreferences(PREF_NAME, android.content.Context.MODE_PRIVATE)
            .edit()
            .putInt("by", by.ordinal)
            .putInt("order", order.ordinal)
            .putInt("view_type", viewType.ordinal)
            .apply()
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FileCategoryScreen(
    category: FileCategory,
    embedded: Boolean,
    onSelectCategory: ((FileCategory) -> Unit)? = null,
    onNavigationIconClick: (() -> Unit)? = null,
    tabCount: Int = 1,
    onOpenTabSwitcher: (() -> Unit)? = null,
    onNewTab: (() -> Unit)? = null,
    isPreloadingRemote: Boolean = false
) {
    val context = LocalContext.current
    val navigator = LocalNavigator.current
    val bridge = LocalFileListNavigationBridge.current
    val coroutineScope = rememberCoroutineScope()

    var documentSubCategory by rememberSaveable { mutableStateOf(DocumentSubCategory.ALL) }
    var categoryPanelExpanded by rememberSaveable { mutableStateOf(false) }

    val library = remember(category, documentSubCategory) {
        if (category == FileCategory.DOCUMENTS) {
            FileCategoryLibraries.documents(documentSubCategory)
        } else {
            FileCategoryLibraries[category]
        }
    }
    val items by library.flow.collectAsStateWithLifecycle()
    var showSearch by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    val savedSort = remember(context) { CategorySortPrefs.load(context) }
    var sortBy by rememberSaveable { mutableStateOf(savedSort.first) }
    var sortOrder by rememberSaveable { mutableStateOf(savedSort.second) }
    var viewType by rememberSaveable { mutableStateOf(savedSort.third) }
    val gridColumns by Settings.FILE_LIST_GRID_COLUMNS.flow.collectAsState()
    var sortMenuExpanded by remember { mutableStateOf(false) }
    var overflowMenuExpanded by remember { mutableStateOf(false) }
    var transferTarget by remember { mutableStateOf<Pair<CategoryFileItem, Boolean>?>(null) }
    var deleteTarget by remember { mutableStateOf<CategoryFileItem?>(null) }

    val canExpandPanel = (embedded && onSelectCategory != null) || category == FileCategory.DOCUMENTS
    BackHandler(enabled = categoryPanelExpanded) {
        categoryPanelExpanded = false
    }

    val displayed = remember(items, query, sortBy, sortOrder) {
        val base = items.orEmpty().let { list ->
            val trimmed = query.trim()
            if (trimmed.isEmpty()) {
                list
            } else {
                list.filter {
                    it.displayName.contains(trimmed, ignoreCase = true) ||
                        it.parentDisplayPath.contains(trimmed, ignoreCase = true)
                }
            }
        }
        val nameAsc = Comparator<CategoryFileItem> { a, b ->
            NaturalNameComparator.compare(a.displayName, b.displayName)
        }
        val comparator: Comparator<CategoryFileItem> = when (sortBy) {
            FileSortOptions.By.NAME ->
                if (sortOrder == FileSortOptions.Order.ASCENDING) nameAsc else nameAsc.reversed()
            FileSortOptions.By.TYPE -> {
                val c = Comparator<CategoryFileItem> { a, b ->
                    val extA = a.displayName.substringAfterLast('.', "")
                    val extB = b.displayName.substringAfterLast('.', "")
                    val rank = semanticTypeRank(a.mimeType, extA).compareTo(semanticTypeRank(b.mimeType, extB))
                    if (rank != 0) rank else extA.compareTo(extB, ignoreCase = true)
                }
                (if (sortOrder == FileSortOptions.Order.ASCENDING) c else c.reversed()).then(nameAsc)
            }
            FileSortOptions.By.SIZE -> {
                val c = compareBy<CategoryFileItem> { it.size }
                (if (sortOrder == FileSortOptions.Order.ASCENDING) c else c.reversed()).then(nameAsc)
            }
            FileSortOptions.By.LAST_MODIFIED -> {
                val c = compareBy<CategoryFileItem> { it.lastModifiedMillis }
                (if (sortOrder == FileSortOptions.Order.ASCENDING) c else c.reversed()).then(nameAsc)
            }
        }
        base.sortedWith(comparator)
    }

    fun locateFolder(item: CategoryFileItem) {
        val parent = item.path.parent ?: return
        if (bridge != null) {
            bridge.navigateToAndLocate(parent, item.path)
            if (!embedded) {
                navigator.goBack()
            }
        } else {
            context.startActivitySafe(
                FileListActivity.createViewIntent(parent, locatePath = item.path)
            )
        }
    }

    fun openItem(item: CategoryFileItem) {
        coroutineScope.launch {
            val loadedItem = withContext(Dispatchers.IO) {
                runCatching { item.path.loadFileItem() }.getOrNull()
            }
            val fileItem = if (loadedItem != null && item.mimeType.isApk && !loadedItem.mimeType.isApk) {
                loadedItem.copy(mimeType = MimeType.APK)
            } else {
                loadedItem
            }
            if (fileItem != null && bridge != null) {
                bridge.openFile(fileItem)
                if (!embedded && fileItem.isListable && !fileItem.mimeType.isApk) {
                    navigator.goBack()
                }
            } else if (item.mimeType.isApk) {
                context.startActivitySafe(item.path.fileProviderUri.createInstallPackageIntent())
            } else {
                val intent = item.path.fileProviderUri.createViewIntent(item.mimeType)
                    .addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                context.startActivitySafe(intent.withChooser())
            }
        }
    }

    val baseTitle = stringResource(category.titleRes)
    val title = if (category == FileCategory.DOCUMENTS && documentSubCategory != DocumentSubCategory.ALL) {
        "$baseTitle · ${stringResource(documentSubCategory.titleRes)}"
    } else {
        baseTitle
    }
    val subtitle = items?.let {
        stringResource(R.string.category_item_count, displayed.size)
    }
    val arrowRotation by animateFloatAsState(
        targetValue = if (categoryPanelExpanded) 180f else 0f,
        label = "category_panel_arrow_rotation"
    )

    AppScaffold(
        title = title,
        subtitle = subtitle,
        titleContent = if (canExpandPanel) {
            {
                Column(
                    modifier = Modifier
                        .offset(x = (-8).dp)
                        .clip(RoundedCornerShape(10.dp))
                        .clickable { categoryPanelExpanded = !categoryPanelExpanded }
                        .padding(horizontal = 8.dp, vertical = 2.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(text = title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Spacer(modifier = Modifier.width(2.dp))
                        Icon(
                            painter = painterResource(R.drawable.expand_more_icon_white_24dp),
                            contentDescription = null,
                            modifier = Modifier
                                .size(20.dp)
                                .graphicsLayer { rotationZ = arrowRotation }
                        )
                    }
                    if (subtitle != null) {
                        Text(
                            text = subtitle,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                }
            }
        } else {
            null
        },
        navigationIcon = {
            if (embedded && onNavigationIconClick != null) {
                IconButton(onClick = {
                    categoryPanelExpanded = false
                    onNavigationIconClick()
                }) {
                    Icon(
                        painter = painterResource(R.drawable.menu_icon_control_normal_24dp),
                        contentDescription = stringResource(R.string.open_navigation_drawer)
                    )
                }
            } else {
                NavigateUpButton()
            }
        },
        actions = {
            IconButton(onClick = {
                categoryPanelExpanded = false
                showSearch = !showSearch
                if (!showSearch) query = ""
            }) {
                Icon(
                    painter = painterResource(R.drawable.search_icon_control_normal_24dp),
                    contentDescription = stringResource(R.string.search)
                )
            }
            Box {
                IconButton(onClick = {
                    categoryPanelExpanded = false
                    sortMenuExpanded = true
                }) {
                    Icon(
                        painter = painterResource(R.drawable.sort_icon_control_normal_24dp),
                        contentDescription = stringResource(R.string.category_sort_date)
                    )
                }
                RoundedDropdownMenu(
                    expanded = sortMenuExpanded,
                    onDismissRequest = { sortMenuExpanded = false }
                ) {
                    MenuItem(
                        iconRes = R.drawable.view_list_icon_control_normal_24dp,
                        title = stringResource(R.string.file_list_action_view_list),
                        trailingContent = {
                            RadioButton(selected = viewType == FileViewType.LIST, onClick = null)
                        }
                    ) {
                        viewType = FileViewType.LIST
                        CategorySortPrefs.save(context, sortBy, sortOrder, viewType)
                        sortMenuExpanded = false
                    }
                    MenuItem(
                        iconRes = R.drawable.view_grid_icon_control_normal_24dp,
                        title = stringResource(R.string.file_list_action_view_grid),
                        trailingContent = {
                            RadioButton(selected = viewType == FileViewType.GRID, onClick = null)
                        }
                    ) {
                        viewType = FileViewType.GRID
                        CategorySortPrefs.save(context, sortBy, sortOrder, viewType)
                        sortMenuExpanded = false
                    }
                    if (viewType == FileViewType.GRID) {
                        GridColumnSelectorRow(
                            selectedColumns = gridColumns,
                            onSelect = { columns ->
                                Settings.FILE_LIST_GRID_COLUMNS.putValue(columns)
                                sortMenuExpanded = false
                            }
                        )
                    }
                    MenuDivider()
                    val sortItems = listOf(
                        Triple(
                            FileSortOptions.By.NAME,
                            R.drawable.sort_by_name_icon_control_normal_24dp,
                            R.string.file_list_action_sort_by_name
                        ),
                        Triple(
                            FileSortOptions.By.TYPE,
                            R.drawable.sort_by_type_icon_control_normal_24dp,
                            R.string.file_list_action_sort_by_type
                        ),
                        Triple(
                            FileSortOptions.By.SIZE,
                            R.drawable.sort_by_size_icon_control_normal_24dp,
                            R.string.file_list_action_sort_by_size
                        ),
                        Triple(
                            FileSortOptions.By.LAST_MODIFIED,
                            R.drawable.sort_by_date_icon_control_normal_24dp,
                            R.string.file_list_action_sort_by_last_modified
                        )
                    )
                    for ((by, iconRes, titleRes) in sortItems) {
                        MenuItem(
                            iconRes = iconRes,
                            title = stringResource(titleRes),
                            trailingContent = {
                                RadioButton(selected = sortBy == by, onClick = null)
                            }
                        ) {
                            sortBy = by
                            CategorySortPrefs.save(context, sortBy, sortOrder, viewType)
                            sortMenuExpanded = false
                        }
                    }
                    MenuDivider()
                    MenuItem(
                        iconRes = R.drawable.sort_order_icon_control_normal_24dp,
                        title = stringResource(R.string.file_list_action_sort_order_ascending),
                        trailingContent = {
                            Checkbox(
                                checked = sortOrder == FileSortOptions.Order.ASCENDING,
                                onCheckedChange = null
                            )
                        }
                    ) {
                        sortOrder = if (sortOrder == FileSortOptions.Order.ASCENDING) {
                            FileSortOptions.Order.DESCENDING
                        } else {
                            FileSortOptions.Order.ASCENDING
                        }
                        CategorySortPrefs.save(context, sortBy, sortOrder, viewType)
                        sortMenuExpanded = false
                    }
                }
            }
            if (embedded && onOpenTabSwitcher != null) {
                ChromeTabCounterButton(
                    tabCount = tabCount,
                    onClick = {
                        categoryPanelExpanded = false
                        onOpenTabSwitcher()
                    }
                )
            }
            if (embedded && onNewTab != null) {
                Box {
                    IconButton(onClick = {
                        categoryPanelExpanded = false
                        overflowMenuExpanded = true
                    }) {
                        Icon(
                            painter = painterResource(R.drawable.more_vertical_icon_white_24dp),
                            contentDescription = stringResource(R.string.more_options)
                        )
                    }
                    RoundedDropdownMenu(
                        expanded = overflowMenuExpanded,
                        onDismissRequest = { overflowMenuExpanded = false }
                    ) {
                        MenuItem(
                            iconRes = R.drawable.refresh_icon_control_normal_24dp,
                            title = stringResource(R.string.refresh)
                        ) {
                            overflowMenuExpanded = false
                            library.reload()
                        }
                        MenuItem(
                            iconRes = R.drawable.add_icon_white_24dp,
                            title = stringResource(R.string.file_list_tabs_new)
                        ) {
                            overflowMenuExpanded = false
                            onNewTab()
                        }
                        MenuItem(
                            iconRes = R.drawable.new_window_icon_control_normal_24dp,
                            title = stringResource(R.string.file_list_action_new_task)
                        ) {
                            overflowMenuExpanded = false
                            val intent = FileListActivity.createViewIntent(
                                Settings.FILE_LIST_DEFAULT_DIRECTORY.value
                            ).addFlags(
                                Intent.FLAG_ACTIVITY_NEW_DOCUMENT or Intent.FLAG_ACTIVITY_MULTIPLE_TASK
                            )
                            context.startActivitySafe(intent)
                        }
                    }
                }
            }
        }
    ) { contentPadding ->
        Box(modifier = Modifier.fillMaxSize().padding(contentPadding)) {
            Column(modifier = Modifier.fillMaxSize()) {
                if (isPreloadingRemote) {
                    LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(2.dp)
                    )
                }
                if (showSearch) {
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        placeholder = { Text(stringResource(R.string.category_search_hint)) },
                        singleLine = true
                    )
                }
                when {
                    items == null -> {
                        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator()
                        }
                    }
                    displayed.isEmpty() -> {
                        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Text(
                                text = stringResource(R.string.empty),
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    else -> {
                        val dateFormat = remember {
                            SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
                        }
                        val openWithAction: (CategoryFileItem) -> Unit = { item ->
                            val intent = item.path.fileProviderUri
                                .createViewIntent(item.mimeType)
                                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                .withChooser()
                            context.startActivitySafe(intent)
                        }
                        val shareAction: (CategoryFileItem) -> Unit = { item ->
                            val intent = item.path.fileProviderUri
                                .createSendStreamIntent(item.mimeType)
                                .withChooser()
                            context.startActivitySafe(intent)
                        }
                        if (viewType == FileViewType.GRID) {
                            BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                                val columnCount = if (gridColumns in 2..4) {
                                    gridColumns
                                } else {
                                    (maxWidth / 160.dp).toInt().coerceAtLeast(2)
                                }
                                LazyVerticalGrid(
                                    columns = GridCells.Fixed(columnCount),
                                    modifier = Modifier.fillMaxSize(),
                                    contentPadding = PaddingValues(8.dp),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    gridItems(displayed, key = { it.rawPath }) { item ->
                                        CategoryFileGridCard(
                                            item = item,
                                            onClick = { openItem(item) },
                                            onLocate = { locateFolder(item) },
                                            onOpenWith = { openWithAction(item) },
                                            onCopyToStorage = { transferTarget = item to true },
                                            onMoveToStorage = { transferTarget = item to false },
                                            onShare = { shareAction(item) },
                                            onDelete = { deleteTarget = item }
                                        )
                                    }
                                }
                            }
                        } else {
                            LazyColumn(modifier = Modifier.fillMaxSize()) {
                                items(displayed, key = { it.rawPath }) { item ->
                                    CategoryFileRow(
                                        item = item,
                                        dateFormat = dateFormat,
                                        onClick = { openItem(item) },
                                        onLocate = { locateFolder(item) },
                                        onOpenWith = { openWithAction(item) },
                                        onCopyToStorage = { transferTarget = item to true },
                                        onMoveToStorage = { transferTarget = item to false },
                                        onShare = { shareAction(item) },
                                        onDelete = { deleteTarget = item }
                                    )
                                }
                            }
                        }
                    }
                }
            }

            AnimatedVisibility(visible = categoryPanelExpanded && canExpandPanel, enter = fadeIn(), exit = fadeOut()) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.36f))
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null
                        ) { categoryPanelExpanded = false }
                )
            }

            AnimatedVisibility(
                visible = categoryPanelExpanded && canExpandPanel,
                enter = expandVertically(expandFrom = Alignment.Top) + fadeIn(),
                exit = shrinkVertically(shrinkTowards = Alignment.Top) + fadeOut()
            ) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(bottomStart = 20.dp, bottomEnd = 20.dp),
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    tonalElevation = 3.dp,
                    shadowElevation = 6.dp
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        if (embedded && onSelectCategory != null) {
                            Surface(
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(12.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.7f)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(4.dp),
                                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    for (entry in FileCategory.entries) {
                                        val isSelected = entry == category
                                        Box(
                                            modifier = Modifier
                                                .weight(1f)
                                                .clip(RoundedCornerShape(9.dp))
                                                .background(if (isSelected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent)
                                                .clickable {
                                                    if (!isSelected) onSelectCategory(entry)
                                                    if (entry != FileCategory.DOCUMENTS) categoryPanelExpanded = false
                                                }
                                                .padding(vertical = 8.dp),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Text(
                                                text = stringResource(entry.shortTitleRes),
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                style = MaterialTheme.typography.labelLarge,
                                                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                                                color = if (isSelected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        if (category == FileCategory.DOCUMENTS) {
                            if (embedded && onSelectCategory != null) {
                                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
                            }
                            FlowRow(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                for (sub in DocumentSubCategory.entries) {
                                    val isSelected = sub == documentSubCategory
                                    Surface(
                                        modifier = Modifier.clip(RoundedCornerShape(10.dp)).clickable { documentSubCategory = sub },
                                        shape = RoundedCornerShape(10.dp),
                                        color = if (isSelected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh
                                    ) {
                                        Text(
                                            text = stringResource(sub.titleRes),
                                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                                            style = MaterialTheme.typography.labelLarge,
                                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                                            color = if (isSelected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant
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

    transferTarget?.let { (item, isCopy) ->
        TransferToStorageDialog(
            isCopy = isCopy,
            onConfirmTarget = { targetDir: Path ->
                if (isCopy) {
                    FileJobService.copy(listOf(item.path), targetDir, context)
                } else {
                    FileJobService.move(listOf(item.path), targetDir, context)
                }
                transferTarget = null
            },
            onDismissRequest = { transferTarget = null }
        )
    }

    deleteTarget?.let { item ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text(stringResource(R.string.delete)) },
            text = { Text(item.displayName) },
            confirmButton = {
                TextButton(onClick = {
                    val target = item
                    deleteTarget = null
                    coroutineScope.launch {
                        val deleted = withContext(Dispatchers.IO) {
                            runCatching { Files.deleteIfExists(target.path) }.getOrDefault(false)
                        }
                        if (deleted) {
                            library.reload()
                        } else {
                            context.showToast(R.string.error)
                        }
                    }
                }) {
                    Text(stringResource(R.string.delete))
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteTarget = null }) {
                    Text(stringResource(android.R.string.cancel))
                }
            }
        )
    }
}

@Composable
private fun CategoryFileRow(
    item: CategoryFileItem,
    dateFormat: SimpleDateFormat,
    onClick: () -> Unit,
    onLocate: () -> Unit,
    onOpenWith: () -> Unit,
    onCopyToStorage: () -> Unit,
    onMoveToStorage: () -> Unit,
    onShare: () -> Unit,
    onDelete: () -> Unit
) {
    val context = LocalContext.current
    val sizeText = remember(item.size, context) { item.size.asFileSize().formatHumanReadable(context) }
    val dateText = remember(item.lastModifiedMillis) { dateFormat.format(Date(item.lastModifiedMillis)) }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(start = 16.dp, end = 4.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        CategoryFileThumbnail(item = item)
        Spacer(modifier = Modifier.width(14.dp))
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = item.displayName,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodyLarge
            )
            Text(
                text = "$sizeText · $dateText",
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = item.parentDisplayPath,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary
            )
        }
        CategoryFileMenu(
            onLocate = onLocate,
            onOpenWith = onOpenWith,
            onCopyToStorage = onCopyToStorage,
            onMoveToStorage = onMoveToStorage,
            onShare = onShare,
            onDelete = onDelete
        )
    }
}

@Composable
private fun CategoryFileGridCard(
    item: CategoryFileItem,
    onClick: () -> Unit,
    onLocate: () -> Unit,
    onOpenWith: () -> Unit,
    onCopyToStorage: () -> Unit,
    onMoveToStorage: () -> Unit,
    onShare: () -> Unit,
    onDelete: () -> Unit
) {
    val context = LocalContext.current
    val sizeText = remember(item.size, context) { item.size.asFileSize().formatHumanReadable(context) }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(12.dp),
        tonalElevation = 1.dp,
        border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
    ) {
        Column(modifier = Modifier.padding(8.dp)) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(1.15f),
                contentAlignment = Alignment.Center
            ) {
                CategoryFileThumbnail(item = item, boxSize = 96.dp, fillMax = true)
            }
            Spacer(modifier = Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = item.displayName,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text(
                        text = sizeText,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                CategoryFileMenu(
                    onLocate = onLocate,
                    onOpenWith = onOpenWith,
                    onCopyToStorage = onCopyToStorage,
                    onMoveToStorage = onMoveToStorage,
                    onShare = onShare,
                    onDelete = onDelete,
                    compact = true
                )
            }
        }
    }
}

@Composable
private fun CategoryFileMenu(
    onLocate: () -> Unit,
    onOpenWith: () -> Unit,
    onCopyToStorage: () -> Unit,
    onMoveToStorage: () -> Unit,
    onShare: () -> Unit,
    onDelete: () -> Unit,
    compact: Boolean = false
) {
    var menuExpanded by remember { mutableStateOf(false) }
    Box {
        IconButton(
            onClick = { menuExpanded = true },
            modifier = if (compact) Modifier.size(28.dp) else Modifier
        ) {
            Icon(
                painter = painterResource(R.drawable.more_vertical_icon_white_24dp),
                contentDescription = stringResource(R.string.more_options),
                modifier = if (compact) Modifier.size(18.dp) else Modifier
            )
        }
        RoundedDropdownMenu(
            expanded = menuExpanded,
            onDismissRequest = { menuExpanded = false }
        ) {
            MenuItem(null, stringResource(R.string.category_locate_folder)) {
                menuExpanded = false
                onLocate()
            }
            MenuItem(null, stringResource(R.string.file_item_action_open_with)) {
                menuExpanded = false
                onOpenWith()
            }
            MenuDivider()
            MenuItem(null, stringResource(R.string.file_transfer_copy_to_title)) {
                menuExpanded = false
                onCopyToStorage()
            }
            MenuItem(null, stringResource(R.string.file_transfer_move_to_title)) {
                menuExpanded = false
                onMoveToStorage()
            }
            MenuItem(null, stringResource(R.string.share)) {
                menuExpanded = false
                onShare()
            }
            MenuDivider()
            MenuItem(null, stringResource(R.string.delete)) {
                menuExpanded = false
                onDelete()
            }
        }
    }
}

private val CATEGORY_THUMBNAIL_SHAPE = RoundedCornerShape(8.dp)

@Composable
private fun CategoryFileThumbnail(
    item: CategoryFileItem,
    boxSize: Dp = 44.dp,
    fillMax: Boolean = false
) {
    val supportsThumbnail = remember(item.rawPath, item.mimeType, item.isSplitBundle) {
        item.supportsCategoryThumbnail
    }
    var isThumbnailLoaded by remember(item.rawPath, item.lastModifiedMillis, item.size) {
        mutableStateOf(false)
    }
    val isAppIcon = remember(item.rawPath, item.mimeType, item.isSplitBundle) {
        item.isAppPackageIcon
    }

    Box(
        modifier = if (fillMax) Modifier.fillMaxSize() else Modifier.size(boxSize),
        contentAlignment = Alignment.Center
    ) {
        if (!isThumbnailLoaded) {
            Icon(
                painter = painterResource(item.mimeType.iconRes),
                contentDescription = null,
                modifier = Modifier.size(36.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (supportsThumbnail) {
            val imageModifier = if (isAppIcon) {
                Modifier.size(42.dp)
            } else {
                Modifier
                    .fillMaxSize()
                    .clip(CATEGORY_THUMBNAIL_SHAPE)
                    .then(
                        if (isThumbnailLoaded) {
                            Modifier.border(
                                width = 0.5.dp,
                                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                                shape = CATEGORY_THUMBNAIL_SHAPE
                            )
                        } else {
                            Modifier
                        }
                    )
            }
            AsyncImage(
                model = item,
                contentDescription = null,
                modifier = imageModifier,
                contentScale = if (isAppIcon) ContentScale.Fit else ContentScale.Crop,
                onSuccess = { isThumbnailLoaded = true },
                onError = { isThumbnailLoaded = false }
            )
            if (isThumbnailLoaded && item.mimeType.isVideo) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(3.dp)
                        .size(16.dp)
                        .background(Color.Black.copy(alpha = 0.62f), CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        painter = painterResource(R.drawable.play_icon_white_24dp),
                        contentDescription = null,
                        modifier = Modifier.size(11.dp),
                        tint = Color.White
                    )
                }
            }
        }
    }
}
