/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.filelist

import android.content.Context
import android.os.Environment
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java8.nio.file.FileAlreadyExistsException
import java8.nio.file.Files
import java8.nio.file.Path
import java8.nio.file.Paths
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.zhanghai.android.files.R
import me.zhanghai.android.files.compat.getDescriptionCompat
import me.zhanghai.android.files.compat.isPrimaryCompat
import me.zhanghai.android.files.compat.pathCompat
import me.zhanghai.android.files.navigation.SidebarEntries
import me.zhanghai.android.files.navigation.SidebarEntry
import me.zhanghai.android.files.provider.common.createDirectory
import me.zhanghai.android.files.provider.common.newDirectoryStream
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.files.storage.StorageVolumeList
import me.zhanghai.android.files.ui.rememberTextFieldKeyboard
import me.zhanghai.android.files.util.asFileNameOrNull
import me.zhanghai.android.files.util.isMounted
import me.zhanghai.android.files.util.supportsExternalStorageManager

private data class StorageTargetRoot(
    val key: String,
    val title: String,
    val subtitle: String,
    val iconRes: Int,
    val path: Path
)

/**
 * Quick cross-storage directory picker dialog that lists all mounted local, removable, network
 * (SMB/SFTP/FTP/WebDAV) storages and bookmarks, allowing drill-down navigation and one-tap
 * copy/move without leaving the current folder.
 */
@Composable
fun TransferToStorageDialog(
    isCopy: Boolean,
    onConfirmTarget: (Path) -> Unit,
    onDismissRequest: () -> Unit
) {
    val context = LocalContext.current
    val sidebarEntries by SidebarEntries.flow.collectAsState()
    val storages = remember(sidebarEntries) {
        sidebarEntries.mapNotNull { entry ->
            (entry as? SidebarEntry.StorageEntry)?.takeIf { it.isShown }?.storage
        }
    }
    val bookmarks by Settings.BOOKMARK_DIRECTORIES.flow.collectAsState()
    val volumes = remember {
        if (Environment::class.supportsExternalStorageManager()) {
            StorageVolumeList.value.filter { !it.isPrimaryCompat && it.isMounted }
        } else {
            emptyList()
        }
    }
    val roots = remember(storages, bookmarks, volumes, context) {
        buildTargetRoots(context, storages, bookmarks, volumes)
    }

    var currentRoot by remember { mutableStateOf<StorageTargetRoot?>(null) }
    var currentDir by remember { mutableStateOf<Path?>(null) }
    var subdirectories by remember { mutableStateOf<List<Path>>(emptyList()) }
    var isLoading by remember { mutableStateOf(false) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var showCreateFolderDialog by remember { mutableStateOf(false) }

    LaunchedEffect(currentDir) {
        val dir = currentDir
        if (dir == null) {
            subdirectories = emptyList()
            loadError = null
            isLoading = false
            return@LaunchedEffect
        }
        isLoading = true
        loadError = null
        try {
            subdirectories = withContext(Dispatchers.IO) {
                dir.newDirectoryStream().use { stream ->
                    stream.filter { entry ->
                        runCatching { Files.isDirectory(entry) }.getOrDefault(false)
                    }.sortedBy { it.fileName?.toString()?.lowercase().orEmpty() }
                }
            }
        } catch (t: Throwable) {
            t.printStackTrace()
            loadError = t.message ?: t.toString()
            subdirectories = emptyList()
        } finally {
            isLoading = false
        }
    }

    val titleRes = if (isCopy) {
        R.string.file_transfer_copy_to_title
    } else {
        R.string.file_transfer_move_to_title
    }
    val confirmRes = if (isCopy) {
        R.string.file_transfer_copy_here
    } else {
        R.string.file_transfer_move_here
    }

    AlertDialog(
        onDismissRequest = onDismissRequest,
        title = {
            Column {
                Text(stringResource(titleRes))
                currentDir?.let { dir ->
                    Text(
                        text = dir.toUserFriendlyString(),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        },
        text = {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 180.dp, max = 380.dp)
            ) {
                val activeDir = currentDir
                when {
                    activeDir == null -> {
                        LazyColumn(modifier = Modifier.fillMaxWidth()) {
                            items(roots, key = { it.key }) { root ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable {
                                            currentRoot = root
                                            currentDir = root.path
                                        }
                                        .padding(vertical = 10.dp, horizontal = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(
                                        painter = painterResource(root.iconRes),
                                        contentDescription = null,
                                        modifier = Modifier.size(24.dp),
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    Spacer(modifier = Modifier.width(12.dp))
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = root.title,
                                            style = MaterialTheme.typography.bodyLarge,
                                            fontWeight = FontWeight.Medium,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = root.subtitle,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                                HorizontalDivider()
                            }
                        }
                    }
                    isLoading -> CircularProgressIndicator(
                        modifier = Modifier.align(Alignment.Center)
                    )
                    loadError != null -> Column(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .padding(12.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = loadError!!,
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall
                        )
                        TextButton(onClick = {
                            currentDir = null
                            currentRoot = null
                        }) {
                            Text(stringResource(R.string.file_transfer_all_storages))
                        }
                    }
                    else -> {
                        Column(modifier = Modifier.fillMaxWidth()) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(
                                    modifier = Modifier
                                        .weight(1f)
                                        .clip(RoundedCornerShape(8.dp))
                                        .clickable {
                                            val rootPath = currentRoot?.path
                                            val parent = activeDir.parent
                                            if (parent == null || activeDir == rootPath) {
                                                currentDir = null
                                                currentRoot = null
                                            } else {
                                                currentDir = parent
                                            }
                                        }
                                        .padding(vertical = 10.dp, horizontal = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(
                                        painter = painterResource(R.drawable.arrow_back_icon_white_24dp),
                                        contentDescription = null,
                                        modifier = Modifier.size(20.dp),
                                        tint = MaterialTheme.colorScheme.primary
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(
                                        text = if (activeDir == currentRoot?.path) {
                                            stringResource(R.string.file_transfer_all_storages)
                                        } else {
                                            ".."
                                        },
                                        color = MaterialTheme.colorScheme.primary,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                Spacer(modifier = Modifier.width(4.dp))
                                Row(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(8.dp))
                                        .clickable { showCreateFolderDialog = true }
                                        .padding(vertical = 10.dp, horizontal = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(
                                        painter = painterResource(R.drawable.add_icon_white_24dp),
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp),
                                        tint = MaterialTheme.colorScheme.primary
                                    )
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text(
                                        text = stringResource(R.string.file_create_directory_title),
                                        color = MaterialTheme.colorScheme.primary,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1
                                    )
                                }
                            }
                            HorizontalDivider()
                            LazyColumn(modifier = Modifier.fillMaxWidth()) {
                                if (subdirectories.isEmpty()) {
                                    item(key = "__empty__") {
                                        Text(
                                            text = stringResource(R.string.file_transfer_no_subfolders),
                                            modifier = Modifier.padding(vertical = 20.dp, horizontal = 4.dp),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                } else {
                                    items(subdirectories, key = { it.toString() }) { folder ->
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clickable { currentDir = folder }
                                                .padding(vertical = 10.dp, horizontal = 4.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Icon(
                                                painter = painterResource(R.drawable.file_directory_icon),
                                                contentDescription = null,
                                                modifier = Modifier.size(22.dp),
                                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                            Spacer(modifier = Modifier.width(12.dp))
                                            Text(
                                                text = folder.fileName?.toString().orEmpty(),
                                                style = MaterialTheme.typography.bodyMedium,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                        HorizontalDivider()
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val destination = currentDir ?: return@TextButton
                    onDismissRequest()
                    onConfirmTarget(destination)
                },
                enabled = currentDir != null && !isLoading
            ) {
                Text(stringResource(confirmRes))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismissRequest) {
                Text(stringResource(android.R.string.cancel))
            }
        }
    )

    val parentForCreate = currentDir
    if (showCreateFolderDialog && parentForCreate != null) {
        val existingNames = remember(subdirectories) {
            subdirectories.mapNotNull { it.fileName?.toString() }.toSet()
        }
        CreateTargetFolderDialog(
            parentDir = parentForCreate,
            existingFolderNames = existingNames,
            onCreated = { newDir ->
                showCreateFolderDialog = false
                currentDir = newDir
            },
            onDismissRequest = { showCreateFolderDialog = false }
        )
    }
}

@Composable
private fun CreateTargetFolderDialog(
    parentDir: Path,
    existingFolderNames: Set<String>,
    onCreated: (Path) -> Unit,
    onDismissRequest: () -> Unit
) {
    val state = rememberTextFieldState()
    var error by remember { mutableStateOf<String?>(null) }
    var isCreating by remember { mutableStateOf(false) }
    val coroutineScope = rememberCoroutineScope()
    val focusRequester = remember { FocusRequester() }
    val emptyError = stringResource(R.string.file_name_error_empty)
    val invalidError = stringResource(R.string.file_name_error_invalid)
    val existsError = stringResource(R.string.file_name_error_already_exists)

    LaunchedEffect(state) {
        snapshotFlow { state.text }.drop(1).collect { error = null }
    }
    LaunchedEffect(focusRequester) {
        focusRequester.requestFocus()
    }

    val confirm = {
        if (!isCreating) {
            val name = state.text.trim().toString()
            when {
                name.isEmpty() -> error = emptyError
                name.asFileNameOrNull() == null -> error = invalidError
                name in existingFolderNames -> error = existsError
                else -> {
                    isCreating = true
                    error = null
                    coroutineScope.launch {
                        try {
                            val newDir = withContext(Dispatchers.IO) {
                                val target = parentDir.resolve(name)
                                target.createDirectory()
                                target
                            }
                            isCreating = false
                            onCreated(newDir)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: FileAlreadyExistsException) {
                            error = existsError
                            isCreating = false
                        } catch (t: Throwable) {
                            t.printStackTrace()
                            error = t.localizedMessage ?: t.message ?: t.toString()
                            isCreating = false
                        }
                    }
                }
            }
        }
    }

    AlertDialog(
        onDismissRequest = {
            if (!isCreating) {
                onDismissRequest()
            }
        },
        title = { Text(stringResource(R.string.file_create_directory_title)) },
        text = {
            val keyboard = rememberTextFieldKeyboard(
                KeyboardOptions(keyboardType = KeyboardType.Text, imeAction = ImeAction.Done)
            )
            OutlinedTextField(
                state = state,
                modifier = Modifier
                    .fillMaxWidth()
                    .then(keyboard.modifier)
                    .focusRequester(focusRequester),
                enabled = !isCreating,
                supportingText = error?.let { { Text(it) } },
                isError = error != null,
                keyboardOptions = keyboard.keyboardOptions,
                onKeyboardAction = { confirm() },
                lineLimits = TextFieldLineLimits.SingleLine
            )
        },
        confirmButton = {
            TextButton(
                onClick = confirm,
                enabled = !isCreating
            ) {
                if (isCreating) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp
                    )
                } else {
                    Text(stringResource(android.R.string.ok))
                }
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismissRequest,
                enabled = !isCreating
            ) {
                Text(stringResource(android.R.string.cancel))
            }
        }
    )
}

private fun Path.toTargetRootKey(): String =
    runCatching { toUri().toString() }.getOrElse { "${fileSystem}:$this" }

private fun buildTargetRoots(
    context: Context,
    storages: List<me.zhanghai.android.files.storage.Storage>,
    bookmarks: List<me.zhanghai.android.files.navigation.BookmarkDirectory>,
    volumes: List<android.os.storage.StorageVolume>
): List<StorageTargetRoot> {
    val result = ArrayList<StorageTargetRoot>()
    val seen = HashSet<String>()
    for (storage in storages) {
        if (!storage.isVisible) continue
        val path = storage.path ?: continue
        val key = path.toTargetRootKey()
        if (seen.add(key)) {
            result += StorageTargetRoot(
                key = key,
                title = storage.getName(context),
                subtitle = path.toUserFriendlyString(),
                iconRes = storage.iconRes,
                path = path
            )
        }
    }
    for (volume in volumes) {
        val path = Paths.get(volume.pathCompat)
        val key = path.toTargetRootKey()
        if (seen.add(key)) {
            result += StorageTargetRoot(
                key = key,
                title = volume.getDescriptionCompat(context),
                subtitle = path.toUserFriendlyString(),
                iconRes = R.drawable.sd_card_icon_white_24dp,
                path = path
            )
        }
    }
    for (bookmark in bookmarks) {
        val key = bookmark.path.toTargetRootKey()
        if (seen.add(key)) {
            result += StorageTargetRoot(
                key = key,
                title = bookmark.name,
                subtitle = bookmark.path.toUserFriendlyString(),
                iconRes = R.drawable.bookmark_icon_control_normal_24dp,
                path = bookmark.path
            )
        }
    }
    return result
}
