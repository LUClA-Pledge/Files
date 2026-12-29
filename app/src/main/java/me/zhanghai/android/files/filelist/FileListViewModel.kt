/*
 * Copyright (c) 2018 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.filelist

import android.content.Context
import android.os.Parcelable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java8.nio.file.DirectoryIteratorException
import java8.nio.file.NoSuchFileException
import java8.nio.file.Path
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull
import me.zhanghai.android.files.category.FileCategory
import me.zhanghai.android.files.file.FileItem
import me.zhanghai.android.files.file.loadFileItem
import me.zhanghai.android.files.filelist.FileSortOptions.By
import me.zhanghai.android.files.filelist.FileSortOptions.Order
import me.zhanghai.android.files.navigation.NavigationRoot
import me.zhanghai.android.files.navigation.NavigationRootMap
import me.zhanghai.android.files.provider.archive.archiveRefresh
import me.zhanghai.android.files.provider.archive.isArchivePath
import me.zhanghai.android.files.provider.common.newDirectoryStream
import me.zhanghai.android.files.provider.common.search
import me.zhanghai.android.files.settings.PathSettings
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.files.util.Failure
import me.zhanghai.android.files.util.Loading
import me.zhanghai.android.files.util.Stateful
import me.zhanghai.android.files.util.StatefulLoader
import me.zhanghai.android.files.util.Success
import me.zhanghai.android.files.util.findCauseByClass
import java.io.IOException

// TODO: Use SavedStateHandle to save state.
// The getters read the state they derive from rather than the flows derived from it, so that they
// are up to date right after a change.
@OptIn(ExperimentalCoroutinesApi::class)
class FileListViewModel : ViewModel() {
    private val trail = MutableStateFlow<TrailData?>(null)
    val hasTrail: Boolean
        get() = trail.value != null
    val pendingState: Parcelable?
        get() = trail.value!!.pendingState

    private var nextTabId = 1L

    private val _tabsFlow = MutableStateFlow<List<FileListTab>>(emptyList())
    val tabsFlow: StateFlow<List<FileListTab>>
        get() = _tabsFlow
    val tabs: List<FileListTab>
        get() = _tabsFlow.value

    private val _activeTabIdFlow = MutableStateFlow(0L)
    val activeTabIdFlow: StateFlow<Long>
        get() = _activeTabIdFlow
    val activeTabId: Long
        get() = _activeTabIdFlow.value

    private val _activeCategoryFlow = MutableStateFlow<FileCategory?>(null)
    val activeCategoryFlow: StateFlow<FileCategory?>
        get() = _activeCategoryFlow
    val activeCategory: FileCategory?
        get() = _activeCategoryFlow.value

    private val _pendingRemotePathFlow = MutableStateFlow<Path?>(null)
    val pendingRemotePathFlow: StateFlow<Path?>
        get() = _pendingRemotePathFlow
    val pendingRemotePath: Path?
        get() = _pendingRemotePathFlow.value

    private val _remotePreloadErrors = MutableSharedFlow<Throwable>(extraBufferCapacity = 1)
    val remotePreloadErrors: SharedFlow<Throwable>
        get() = _remotePreloadErrors

    private var pendingNavigationJob: Job? = null

    fun cancelPendingRemoteNavigation() {
        pendingNavigationJob?.cancel()
        pendingNavigationJob = null
        _pendingRemotePathFlow.value = null
    }

    private fun saveActiveDirectoryScroll(scrollIndex: Int, scrollOffset: Int) {
        val currentId = _activeTabIdFlow.value
        val currentList = _tabsFlow.value
        val index = currentList.indexOfFirst { it.id == currentId }
        if (index < 0) return
        val content = currentList[index].content as? FileListTabContent.Directory ?: return
        val updated = currentList.toMutableList()
        updated[index] = currentList[index].copy(
            content = content.copy(scrollIndex = scrollIndex, scrollOffset = scrollOffset)
        )
        _tabsFlow.value = updated
    }

    private fun updateActiveTabContent(content: FileListTabContent, openInNewTab: Boolean) {
        if (openInNewTab || _tabsFlow.value.isEmpty()) {
            val newTab = FileListTab(nextTabId++, content)
            _tabsFlow.value = _tabsFlow.value + newTab
            _activeTabIdFlow.value = newTab.id
        } else {
            val currentId = _activeTabIdFlow.value
            val currentList = _tabsFlow.value
            val index = currentList.indexOfFirst { it.id == currentId }
            if (index >= 0) {
                val updated = currentList.toMutableList()
                updated[index] = currentList[index].copy(content = content)
                _tabsFlow.value = updated
            } else {
                val newTab = FileListTab(nextTabId++, content)
                _tabsFlow.value = currentList + newTab
                _activeTabIdFlow.value = newTab.id
            }
        }
    }

    fun openCategory(category: FileCategory) {
        cancelPendingRemoteNavigation()
        clearSelectedFiles()
        _activeCategoryFlow.value = category
        updateActiveTabContent(FileListTabContent.Category(category), openInNewTab = false)
    }

    /**
     * Opens [category] in a new tab, or switches to the existing tab if this category is already
     * open (deduplicated). Returns `true` if a new tab was created, `false` if an existing tab was
     * reused.
     */
    fun openCategoryInNewTab(
        category: FileCategory,
        currentScrollIndex: Int,
        currentScrollOffset: Int
    ): Boolean {
        saveActiveDirectoryScroll(currentScrollIndex, currentScrollOffset)
        cancelPendingRemoteNavigation()
        clearSelectedFiles()
        val existing = _tabsFlow.value.firstOrNull {
            (it.content as? FileListTabContent.Category)?.category == category
        }
        if (existing != null) {
            _activeTabIdFlow.value = existing.id
            _activeCategoryFlow.value = category
            return false
        }
        _activeCategoryFlow.value = category
        updateActiveTabContent(FileListTabContent.Category(category), openInNewTab = true)
        return true
    }

    fun openPathInNewTab(path: Path, currentScrollIndex: Int, currentScrollOffset: Int) {
        saveActiveDirectoryScroll(currentScrollIndex, currentScrollOffset)
        clearSelectedFiles()
        setTrail(TrailData.of(path), openInNewTab = true)
    }

    fun switchTab(tabId: Long, currentScrollIndex: Int, currentScrollOffset: Int) {
        if (tabId == _activeTabIdFlow.value) return
        val target = _tabsFlow.value.firstOrNull { it.id == tabId } ?: return
        saveActiveDirectoryScroll(currentScrollIndex, currentScrollOffset)
        cancelPendingRemoteNavigation()
        clearSelectedFiles()
        _activeTabIdFlow.value = tabId
        when (val content = target.content) {
            is FileListTabContent.Category -> {
                _activeCategoryFlow.value = content.category
            }
            is FileListTabContent.Directory -> {
                _activeCategoryFlow.value = null
                val restoredTrail = content.trail.withPendingState(
                    FileListScrollState(content.scrollIndex, content.scrollOffset)
                )
                val cachedItems = if (restoredTrail.currentPath.isRemotePath &&
                    Settings.REMOTE_DIRECTORY_CACHE_ENABLED.value
                ) {
                    RemoteDirectoryCache.get(restoredTrail.currentPath)
                } else {
                    null
                }
                commitTrail(
                    trailData = restoredTrail,
                    cachedItems = cachedItems,
                    openInNewTab = false,
                    syncTabContent = false
                )
            }
        }
    }

    fun closeTab(tabId: Long, currentScrollIndex: Int, currentScrollOffset: Int) {
        val currentList = _tabsFlow.value
        if (currentList.size <= 1) return
        val index = currentList.indexOfFirst { it.id == tabId }
        if (index < 0) return
        val isClosingActive = tabId == _activeTabIdFlow.value
        val remaining = currentList.toMutableList().apply { removeAt(index) }
        _tabsFlow.value = remaining
        if (isClosingActive) {
            val fallback = remaining[(index - 1).coerceAtLeast(0)]
            cancelPendingRemoteNavigation()
            clearSelectedFiles()
            _activeTabIdFlow.value = fallback.id
            when (val content = fallback.content) {
                is FileListTabContent.Category -> {
                    _activeCategoryFlow.value = content.category
                }
                is FileListTabContent.Directory -> {
                    _activeCategoryFlow.value = null
                    val restoredTrail = content.trail.withPendingState(
                        FileListScrollState(content.scrollIndex, content.scrollOffset)
                    )
                    val cachedItems = if (restoredTrail.currentPath.isRemotePath &&
                        Settings.REMOTE_DIRECTORY_CACHE_ENABLED.value
                    ) {
                        RemoteDirectoryCache.get(restoredTrail.currentPath)
                    } else {
                        null
                    }
                    commitTrail(
                        trailData = restoredTrail,
                        cachedItems = cachedItems,
                        openInNewTab = false,
                        syncTabContent = false
                    )
                }
            }
        } else {
            saveActiveDirectoryScroll(currentScrollIndex, currentScrollOffset)
        }
    }

    fun closeOtherTabs() {
        val active = _tabsFlow.value.firstOrNull { it.id == _activeTabIdFlow.value } ?: return
        _tabsFlow.value = listOf(active)
    }

    private fun setTrail(trailData: TrailData, openInNewTab: Boolean = false) {
        cancelPendingRemoteNavigation()
        val targetPath = trailData.currentPath
        val hasCurrentTrail = trail.value != null
        val isSamePath = !openInNewTab &&
            _activeCategoryFlow.value == null &&
            trail.value?.currentPath == targetPath
        val cachedItems = if (targetPath.isRemotePath &&
            Settings.REMOTE_DIRECTORY_CACHE_ENABLED.value &&
            !searchState.isSearching
        ) {
            RemoteDirectoryCache.get(targetPath)
        } else {
            null
        }
        val timeoutMillis = Settings.REMOTE_DIRECTORY_OPEN_MODE.value.preloadTimeoutMillis(
            Settings.REMOTE_DIRECTORY_PRELOAD_CUSTOM_MS.value
        )
        val shouldPreload = hasCurrentTrail &&
            !isSamePath &&
            targetPath.isRemotePath &&
            !searchState.isSearching &&
            cachedItems == null &&
            (timeoutMillis == null || timeoutMillis > 0L)

        if (shouldPreload) {
            preloadAndSetTrail(trailData, timeoutMillis, openInNewTab)
        } else {
            commitTrail(trailData, cachedItems = cachedItems, openInNewTab = openInNewTab)
        }
    }

    private fun commitTrail(
        trailData: TrailData,
        preloadedItems: List<FileItem>? = null,
        cachedItems: List<FileItem>? = null,
        inFlightDeferred: Deferred<List<FileItem>>? = null,
        openInNewTab: Boolean = false,
        syncTabContent: Boolean = true
    ) {
        val path = trailData.currentPath
        _activeCategoryFlow.value = null
        if (syncTabContent) {
            updateActiveTabContent(FileListTabContent.Directory(trailData), openInNewTab)
        }
        if (trail.value?.currentPath != path) {
            _pathSettings.value = PathSettingsHolder(path)
        }
        trail.value = trailData
        // Each new trail lists its directory again, even if it's the same one.
        loadFileList(
            preloadedItems = preloadedItems,
            cachedItems = cachedItems,
            inFlightDeferred = inFlightDeferred
        )
    }

    private fun preloadAndSetTrail(
        trailData: TrailData,
        timeoutMillis: Long?,
        openInNewTab: Boolean
    ) {
        val targetPath = trailData.currentPath
        _pendingRemotePathFlow.value = targetPath
        pendingNavigationJob = viewModelScope.launch {
            val deferred = viewModelScope.async(Dispatchers.IO) {
                runInterruptible { targetPath.loadDirectoryFileItems() }
            }
            var handedOff = false
            try {
                val outcome: Result<List<FileItem>>? = if (timeoutMillis == null) {
                    try {
                        Result.success(deferred.await())
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Result.failure(e)
                    }
                } else {
                    withTimeoutOrNull(timeoutMillis) {
                        try {
                            Result.success(deferred.await())
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Result.failure(e)
                        }
                    }
                }

                _pendingRemotePathFlow.value = null
                pendingNavigationJob = null

                when {
                    outcome == null -> {
                        // Timed out: navigate into target folder while reusing the in-flight load.
                        handedOff = true
                        commitTrail(
                            trailData,
                            inFlightDeferred = deferred,
                            openInNewTab = openInNewTab
                        )
                    }
                    outcome.isSuccess -> {
                        val items = outcome.getOrThrow()
                        if (Settings.REMOTE_DIRECTORY_CACHE_ENABLED.value) {
                            RemoteDirectoryCache.put(targetPath, items)
                        }
                        commitTrail(
                            trailData,
                            preloadedItems = items,
                            openInNewTab = openInNewTab
                        )
                    }
                    else -> {
                        outcome.exceptionOrNull()?.let { _remotePreloadErrors.tryEmit(it) }
                    }
                }
            } finally {
                if (!handedOff) {
                    deferred.cancel()
                    if (_pendingRemotePathFlow.value == targetPath) {
                        _pendingRemotePathFlow.value = null
                    }
                }
            }
        }
    }

    fun navigateTo(lastState: Parcelable, path: Path) =
        setTrail(trail.value?.navigateTo(lastState, path) ?: TrailData.of(path))

    fun resetTo(path: Path) = setTrail(TrailData.of(path))

    fun navigateUp(): Boolean {
        val trailData = trail.value?.navigateUp() ?: return false
        setTrail(trailData)
        return true
    }

    val currentPathFlow: StateFlow<Path?> =
        trail.map { it?.currentPath }.stateIn(viewModelScope, SharingStarted.Eagerly, null)
    val currentPath: Path
        get() = trail.value!!.currentPath

    private val _searchStateFlow = MutableStateFlow(SearchState(false, ""))
    val searchStateFlow: StateFlow<SearchState>
        get() = _searchStateFlow
    val searchState: SearchState
        get() = _searchStateFlow.value

    fun search(query: String) {
        cancelPendingRemoteNavigation()
        val searchState = searchState
        if (searchState.isSearching && searchState.query == query) {
            return
        }
        _searchStateFlow.value = SearchState(true, query)
        loadFileList()
    }

    fun stopSearching() {
        cancelPendingRemoteNavigation()
        if (!searchState.isSearching) {
            return
        }
        _searchStateFlow.value = SearchState(false, "")
        loadFileList()
    }

    private val _fileListFlow = MutableStateFlow<Stateful<List<FileItem>>>(Loading(null))
    val fileListFlow: StateFlow<Stateful<List<FileItem>>>
        get() = _fileListFlow
    val fileListStateful: Stateful<List<FileItem>>
        get() = _fileListFlow.value

    private var fileListJob: Job? = null

    // The loader of the directory shown when not searching, which can load it again.
    private var directoryLoader: StatefulLoader<List<FileItem>>? = null

    // Cancelling the previous loading right away ensures that its files are never shown for the
    // new path or search, even while it's still blocked on I/O.
    private fun loadFileList(
        preloadedItems: List<FileItem>? = null,
        cachedItems: List<FileItem>? = null,
        inFlightDeferred: Deferred<List<FileItem>>? = null
    ) {
        fileListJob?.cancel()
        directoryLoader = null
        val path = currentPath
        val searchState = searchState
        if (searchState.isSearching) {
            inFlightDeferred?.cancel()
            _fileListFlow.value = Loading(emptyList())
            fileListJob = viewModelScope.launch { searchFiles(path, searchState.query) }
        } else {
            _fileListFlow.value = when {
                preloadedItems != null -> Success(preloadedItems)
                cachedItems != null -> Loading(cachedItems)
                else -> Loading(null)
            }
            fileListJob = viewModelScope.launch {
                listFiles(path, preloadedItems, cachedItems, inFlightDeferred)
            }
        }
    }

    fun reload() {
        cancelPendingRemoteNavigation()
        val path = currentPath
        if (path.isRemotePath) {
            RemoteDirectoryCache.remove(path)
        }
        if (path.isArchivePath) {
            path.archiveRefresh()
        }
        val directoryLoader = directoryLoader
        if (directoryLoader != null) {
            directoryLoader.load()
        } else {
            loadFileList()
        }
    }

    // Lists the files of the directory, and again whenever it changes while they are shown.
    private suspend fun listFiles(
        path: Path,
        preloadedItems: List<FileItem>? = null,
        cachedItems: List<FileItem>? = null,
        inFlightDeferred: Deferred<List<FileItem>>? = null
    ): Unit = coroutineScope {
        val loader = StatefulLoader(this) {
            path.loadDirectoryFileItems().also { items ->
                if (path.isRemotePath && Settings.REMOTE_DIRECTORY_CACHE_ENABLED.value) {
                    RemoteDirectoryCache.put(path, items)
                }
            }
        }
        when {
            preloadedItems != null -> {
                directoryLoader = loader
                loader.setValue(preloadedItems)
                launch { loader.flow.collect { _fileListFlow.value = it } }
            }
            cachedItems != null -> {
                directoryLoader = loader
                loader.setValue(cachedItems)
                loader.load()
                launch { loader.flow.collect { _fileListFlow.value = it } }
            }
            inFlightDeferred != null -> {
                launch {
                    val items = try {
                        inFlightDeferred.await()
                    } catch (e: CancellationException) {
                        inFlightDeferred.cancel()
                        throw e
                    } catch (e: Exception) {
                        _fileListFlow.value = Failure(null, e)
                        return@launch
                    }
                    if (path.isRemotePath && Settings.REMOTE_DIRECTORY_CACHE_ENABLED.value) {
                        RemoteDirectoryCache.put(path, items)
                    }
                    directoryLoader = loader
                    loader.setValue(items)
                    loader.flow.collect { _fileListFlow.value = it }
                }
            }
            else -> {
                directoryLoader = loader
                launch { loader.flow.collect { _fileListFlow.value = it } }
                loader.load()
            }
        }
        path.loadOnChanges(_fileListFlow.subscriptionCount) {
            directoryLoader?.load()
        }
    }

    private fun Path.loadDirectoryFileItems(): List<FileItem> =
        newDirectoryStream().use { directoryStream ->
            val fileList = mutableListOf<FileItem>()
            for (path in directoryStream) {
                try {
                    fileList.add(path.loadFileItem())
                } catch (e: DirectoryIteratorException) {
                    // TODO: Ignoring such a file can be misleading and we need to support files
                    //  without information.
                    e.printStackTrace()
                } catch (e: IOException) {
                    e.printStackTrace()
                }
            }
            fileList
        }

    // Searches the files under the directory, showing the ones found as they are.
    private suspend fun searchFiles(path: Path, query: String) {
        val job = currentCoroutineContext().job
        val fileList = mutableListOf<FileItem>()
        _fileListFlow.value = try {
            runInterruptible(Dispatchers.IO) {
                path.search(query, SEARCH_INTERVAL_MILLIS) { paths: List<Path> ->
                    for (path in paths) {
                        val fileItem = try {
                            path.loadFileItem()
                        } catch (e: IOException) {
                            e.printStackTrace()
                            // TODO: Support file without information.
                            continue
                        }
                        fileList.add(fileItem)
                    }
                    // A cancelled search may still find files before it's interrupted.
                    if (job.isActive) {
                        _fileListFlow.value = Loading(fileList.toList())
                    }
                }
            }
            Success(fileList)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Failure(_fileListFlow.value.value, e)
        }
    }

    val searchViewExpandedFlow = MutableStateFlow(false)
    var isSearchViewExpanded: Boolean
        get() = searchViewExpandedFlow.value
        set(value) {
            searchViewExpandedFlow.value = value
        }

    var searchViewQuery = ""

    val breadcrumbFlow: StateFlow<BreadcrumbData?> =
        combine(
            trail.filterNotNull(), NavigationRootMap.flow,
            Settings.BREADCRUMB_KEEP_VISITED_SUBDIRECTORIES.flow, ::createBreadcrumbData
        )
            .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    // The settings of the current path, held here since the shared preferences only keep weak
    // references to the settings listening to them.
    private class PathSettingsHolder(path: Path) {
        val viewType = PathSettings.getFileListViewType(path)
        val sortOptions = PathSettings.getFileListSortOptions(path)
    }

    private val _pathSettings = MutableStateFlow<PathSettingsHolder?>(null)

    val viewTypeFlow: StateFlow<FileViewType> = _pathSettings.filterNotNull()
        .flatMapLatest { pathSettings ->
            combine(pathSettings.viewType.flow, Settings.FILE_LIST_VIEW_TYPE.flow) {
                pathViewType, viewType -> pathViewType ?: viewType
            }
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, Settings.FILE_LIST_VIEW_TYPE.value)
    var viewType: FileViewType
        get() = _pathSettings.value?.viewType?.value ?: Settings.FILE_LIST_VIEW_TYPE.value
        set(value) {
            val pathViewType = _pathSettings.value!!.viewType
            if (pathViewType.value != null) {
                pathViewType.putValue(value)
            } else {
                Settings.FILE_LIST_VIEW_TYPE.putValue(value)
            }
        }

    val sortOptionsFlow: StateFlow<FileSortOptions> = _pathSettings.filterNotNull()
        .flatMapLatest { pathSettings ->
            combine(pathSettings.sortOptions.flow, Settings.FILE_LIST_SORT_OPTIONS.flow) {
                pathSortOptions, sortOptions -> pathSortOptions ?: sortOptions
            }
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, Settings.FILE_LIST_SORT_OPTIONS.value)
    private val sortOptions: FileSortOptions
        get() = _pathSettings.value?.sortOptions?.value ?: Settings.FILE_LIST_SORT_OPTIONS.value

    fun setSortBy(by: By) = setSortOptions(sortOptions.copy(by = by))

    fun setSortOrder(order: Order) = setSortOptions(sortOptions.copy(order = order))

    fun setSortDirectoriesFirst(isDirectoriesFirst: Boolean) =
        setSortOptions(sortOptions.copy(isDirectoriesFirst = isDirectoriesFirst))

    private fun setSortOptions(sortOptions: FileSortOptions) {
        val pathSortOptions = _pathSettings.value!!.sortOptions
        if (pathSortOptions.value != null) {
            pathSortOptions.putValue(sortOptions)
        } else {
            Settings.FILE_LIST_SORT_OPTIONS.putValue(sortOptions)
        }
    }

    val viewSortPathSpecificFlow: StateFlow<Boolean> = _pathSettings.filterNotNull()
        .flatMapLatest { pathSettings ->
            combine(pathSettings.viewType.flow, pathSettings.sortOptions.flow) {
                pathViewType, pathSortOptions -> pathViewType != null || pathSortOptions != null
            }
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)
    var isViewSortPathSpecific: Boolean
        get() = _pathSettings.value?.let {
            it.viewType.value != null || it.sortOptions.value != null
        } ?: false
        set(value) {
            val pathSettings = _pathSettings.value!!
            if (value) {
                if (pathSettings.viewType.value == null) {
                    pathSettings.viewType.putValue(Settings.FILE_LIST_VIEW_TYPE.value)
                }
                if (pathSettings.sortOptions.value == null) {
                    pathSettings.sortOptions.putValue(Settings.FILE_LIST_SORT_OPTIONS.value)
                }
            } else {
                if (pathSettings.viewType.value != null) {
                    pathSettings.viewType.putValue(null)
                }
                if (pathSettings.sortOptions.value != null) {
                    pathSettings.sortOptions.putValue(null)
                }
            }
        }

    /**
     * The files as shown: without hidden files unless they are shown, and sorted unless they are
     * search results, which stay in the order they are found.
     */
    val displayedFileListFlow: StateFlow<List<FileItem>?> = combine(
        _fileListFlow,
        sortOptionsFlow,
        Settings.FILE_LIST_SHOW_HIDDEN_FILES.flow,
        Settings.FILE_LIST_HIDE_SYSTEM_FOLDERS.flow,
        _searchStateFlow
    ) { fileList, sortOptions, isShowingHiddenFiles, isHidingSystemFolders, searchState ->
        getDisplayedFiles(
            fileList, sortOptions, isShowingHiddenFiles, isHidingSystemFolders, searchState
        )
    }
        // Only while collected, so that the file list is collected only while it's shown.
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(), null)
    val displayedFiles: List<FileItem>
        get() = getDisplayedFiles(
            fileListStateful,
            sortOptions,
            Settings.FILE_LIST_SHOW_HIDDEN_FILES.value,
            Settings.FILE_LIST_HIDE_SYSTEM_FOLDERS.value,
            searchState
        ).orEmpty()

    private fun getDisplayedFiles(
        fileList: Stateful<List<FileItem>>,
        sortOptions: FileSortOptions,
        isShowingHiddenFiles: Boolean,
        isHidingSystemFolders: Boolean,
        searchState: SearchState
    ): List<FileItem>? {
        // What was listed before isn't there anymore either.
        if ((fileList as? Failure)?.throwable?.findCauseByClass<NoSuchFileException>() != null) {
            return null
        }
        var files = fileList.value ?: return null
        if (!isShowingHiddenFiles) {
            files = files.filterNot { it.isHidden }
        }
        if (isHidingSystemFolders && !searchState.isSearching && isExternalStorageRoot()) {
            files = files.filterNot { isSystemOrClutterFolder(it) }
        }
        if (!searchState.isSearching) {
            files = files.sortedWith(sortOptions.createComparator())
        }
        return files
    }

    private fun isExternalStorageRoot(): Boolean {
        val current = trail.value?.currentPath ?: return false
        val rootPath = android.os.Environment.getExternalStorageDirectory().path.trimEnd('/')
        val currentStr = current.toString().trimEnd('/')
        return currentStr == rootPath || currentStr == "/sdcard"
    }

    private fun isSystemOrClutterFolder(item: FileItem): Boolean {
        if (!item.attributes.isDirectory) return false
        val name = item.name
        if (name.startsWith(".")) return true
        val lower = name.lowercase()
        if (lower in SYSTEM_CLUTTER_FOLDER_NAMES) return true
        if (lower.startsWith("com.") || lower.startsWith("org.") || lower.startsWith("cn.")) {
            return true
        }
        if (NEGATIVE_ID_FOLDER_REGEX.matches(name)) return true
        return false
    }

    private val _pickOptionsFlow = MutableStateFlow<PickOptions?>(null)
    val pickOptionsFlow: StateFlow<PickOptions?>
        get() = _pickOptionsFlow
    var pickOptions: PickOptions?
        get() = _pickOptionsFlow.value
        set(value) {
            _pickOptionsFlow.value = value
        }

    private val _selectedFilesFlow = MutableStateFlow(fileItemSetOf())
    val selectedFilesFlow: StateFlow<FileItemSet>
        get() = _selectedFilesFlow
    val selectedFiles: FileItemSet
        get() = _selectedFilesFlow.value

    fun selectFile(file: FileItem, selected: Boolean) {
        selectFiles(fileItemSetOf(file), selected)
    }

    fun selectFiles(files: FileItemSet, selected: Boolean) {
        val newSelectedFiles = FileItemSet().apply { addAll(selectedFiles) }
        var changed = false
        for (file in files) {
            changed = changed or if (selected) {
                newSelectedFiles.add(file)
            } else {
                newSelectedFiles.remove(file)
            }
        }
        if (changed) {
            _selectedFilesFlow.value = newSelectedFiles
        }
    }

    fun clearSelectedFiles() {
        if (selectedFiles.isEmpty()) {
            return
        }
        _selectedFilesFlow.value = fileItemSetOf()
    }

    val pasteStateFlow: StateFlow<PasteState>
        get() = _pasteStateFlow
    val pasteState: PasteState
        get() = _pasteStateFlow.value

    fun addToPasteState(copy: Boolean, files: FileItemSet) {
        val pasteState = pasteState
        val newFiles = FileItemSet()
        if (pasteState.copy == copy) {
            newFiles.addAll(pasteState.files)
        }
        val changed = newFiles.addAll(files) ||
            (pasteState.copy != copy && pasteState.files.isNotEmpty())
        if (changed) {
            _pasteStateFlow.value = PasteState(copy, newFiles)
        }
    }

    fun clearPasteState() {
        val pasteState = pasteState
        if (pasteState.files.isEmpty()) {
            return
        }
        _pasteStateFlow.value = PasteState(pasteState.copy, fileItemSetOf())
    }

    var isStorageAccessRequested = false

    companion object {
        private const val SEARCH_INTERVAL_MILLIS = 500L

        // Shared by all the windows, like the clipboard.
        private val _pasteStateFlow = MutableStateFlow(PasteState())
    }
}

// The trail shown under the navigation root it's in, like a storage, rather than from the root of
// the file system.
private fun createBreadcrumbData(
    trailData: TrailData,
    navigationRootMap: Map<Path, NavigationRoot>,
    keepVisitedSubdirectories: Boolean
): BreadcrumbData {
    val paths = mutableListOf<Path>()
    val nameProducers = mutableListOf<(Context) -> String>()
    var selectedIndex = trailData.currentIndex
    val trail = if (keepVisitedSubdirectories) {
        trailData.trail
    } else {
        trailData.trail.subList(0, trailData.currentIndex + 1)
    }
    for (path in trail) {
        val navigationRoot = navigationRootMap[path]
        val itemCount = nameProducers.size
        if (navigationRoot != null && selectedIndex >= itemCount) {
            selectedIndex -= itemCount
            paths.clear()
            paths.add(navigationRoot.path)
            nameProducers.clear()
            nameProducers.add { navigationRoot.getName(it) }
        } else {
            paths.add(path)
            nameProducers.add { path.name }
        }
    }
    return BreadcrumbData(paths, nameProducers, selectedIndex)
}

private val SYSTEM_CLUTTER_FOLDER_NAMES = setOf(
    "android", "miui", "coloros", "heytap", "vivo", "oppo", "huawei", "honor",
    "samsung", "lost.dir", "system volume information", "alivcdata", "apminsight",
    "bnsdksimpledemo", "backups", "tencent", "ramdump", "autonavi", "amap",
    "baidu", "did", "mipush", "tbs", "migu", "push"
)

private val NEGATIVE_ID_FOLDER_REGEX = Regex("^-?\\d{6,}$")
