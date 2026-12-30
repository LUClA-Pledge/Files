/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.storage

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.zhanghai.android.files.R
import me.zhanghai.android.files.app.applicationScope
import me.zhanghai.android.files.file.asFileSize
import me.zhanghai.android.files.provider.clouddrive.CloudDriveClient
import me.zhanghai.android.files.provider.gdrive.GoogleDriveClient
import me.zhanghai.android.files.provider.sftp.SftpPath
import me.zhanghai.android.files.provider.sftp.client.Client as SftpClient
import me.zhanghai.android.files.provider.sftp.createSftpRootPath
import me.zhanghai.android.files.provider.smb.SmbPath
import me.zhanghai.android.files.provider.smb.client.Client as SmbClient
import me.zhanghai.android.files.provider.smb.createSmbRootPath
import me.zhanghai.android.files.provider.webdav.WebDavPath
import me.zhanghai.android.files.provider.webdav.client.Client as WebDavClient
import me.zhanghai.android.files.provider.webdav.createWebDavRootPath
import me.zhanghai.android.files.settings.Settings
import java.util.concurrent.ConcurrentHashMap

enum class RemoteStorageQuotaDisplayMode {
    SEPARATE_LINES,
    MERGED
}

enum class RemoteStorageQuotaIndicatorStyle {
    LINEAR_BAR,
    RING,
    SEGMENTED_BLOCKS,
    CAPSULE_WAVE,
    SPEEDOMETER_ARC
}

data class RemoteStorageDiskQuota(
    val path: String?,
    val totalBytes: Long?,
    val freeBytes: Long?,
    val usedBytes: Long?
) {
    val usedRatio: Float?
        get() = computeUsedRatio(totalBytes, freeBytes, usedBytes)
}

data class RemoteStorageQuota(
    val totalBytes: Long?,
    val freeBytes: Long?,
    val usedBytes: Long?,
    val disks: List<RemoteStorageDiskQuota> = emptyList(),
    val fetchedAtMillis: Long = System.currentTimeMillis()
) {
    val usedRatio: Float?
        get() = computeUsedRatio(totalBytes, freeBytes, usedBytes)
}

private fun computeUsedRatio(totalBytes: Long?, freeBytes: Long?, usedBytes: Long?): Float? {
    val total = totalBytes?.takeIf { it > 0L } ?: return null
    val used = when {
        usedBytes != null && usedBytes >= 0L -> usedBytes
        freeBytes != null && freeBytes >= 0L -> (total - freeBytes).coerceAtLeast(0L)
        else -> return null
    }
    return (used.toDouble() / total.toDouble()).toFloat().coerceIn(0f, 1f)
}

enum class RemoteStorageQuotaSupport {
    SUPPORTED,
    SMB_REQUIRES_SHARE,
    UNSUPPORTED
}

data class RemoteStorageQuotaCandidate(
    val path: String,
    val detail: String?,
    val totalBytes: Long,
    val freeBytes: Long
)

/**
 * Asynchronous, non-blocking remote storage capacity manager with short per-storage timeouts,
 * in-flight deduplication, and in-memory caching so offline servers never block the sidebar.
 */
object RemoteStorageQuotaManager {
    private const val SUCCESS_TTL_MILLIS = 3L * 60L * 1000L
    private const val FAILURE_BACKOFF_MILLIS = 30L * 1000L
    private const val QUERY_TIMEOUT_MILLIS = 10_000L
    private const val DISCOVERY_TIMEOUT_MILLIS = 15_000L

    private val _quotasFlow = MutableStateFlow<Map<Long, RemoteStorageQuota>>(emptyMap())
    val quotasFlow: StateFlow<Map<Long, RemoteStorageQuota>> = _quotasFlow.asStateFlow()

    private val _refreshingIdsFlow = MutableStateFlow<Set<Long>>(emptySet())
    val refreshingIdsFlow: StateFlow<Set<Long>> = _refreshingIdsFlow.asStateFlow()

    private val lastFailureMillis = ConcurrentHashMap<Long, Long>()
    private val inFlightIds = ConcurrentHashMap.newKeySet<Long>()

    fun isRemoteStorage(storage: Storage): Boolean =
        storage !is DeviceStorage && storage.linuxPath == null

    fun parseCustomPaths(
        entries: Set<String> = Settings.REMOTE_STORAGE_QUOTA_PATHS.value
    ): Map<Long, List<String>> {
        if (entries.isEmpty()) return emptyMap()
        val result = HashMap<Long, List<String>>(entries.size)
        for (entry in entries) {
            val separatorIndex = entry.indexOf('=')
            if (separatorIndex <= 0) continue
            val id = entry.substring(0, separatorIndex).toLongOrNull() ?: continue
            val rawPaths = entry.substring(separatorIndex + 1)
            val parsed = rawPaths.split('\n')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct()
            if (parsed.isNotEmpty()) {
                result[id] = parsed
            }
        }
        return result
    }

    fun getCustomPaths(
        storageId: Long,
        entries: Set<String> = Settings.REMOTE_STORAGE_QUOTA_PATHS.value
    ): List<String> = parseCustomPaths(entries)[storageId].orEmpty()

    fun setCustomPaths(storageId: Long, paths: List<String>) {
        val prefix = "$storageId="
        val cleaned = paths
            .map { it.replace("\r", "").replace("\n", "").trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        val updated = Settings.REMOTE_STORAGE_QUOTA_PATHS.value
            .filterNot { it.startsWith(prefix) }
            .toMutableSet()
        if (cleaned.isNotEmpty()) {
            updated += "$prefix${cleaned.joinToString("\n")}"
        }
        if (updated != Settings.REMOTE_STORAGE_QUOTA_PATHS.value) {
            Settings.REMOTE_STORAGE_QUOTA_PATHS.putValue(updated)
        }
        lastFailureMillis.remove(storageId)
        _quotasFlow.update { it - storageId }
    }

    fun supportsCustomPath(storage: Storage): Boolean =
        storage is SftpServer || storage is SmbServer || storage is WebDavServer

    fun supportsCandidateDiscovery(storage: Storage): Boolean =
        storage is SftpServer || storage is SmbServer

    fun supportStatus(
        storage: Storage,
        customPaths: Map<Long, List<String>> = parseCustomPaths()
    ): RemoteStorageQuotaSupport = when (storage) {
        is GoogleDriveStorage -> RemoteStorageQuotaSupport.SUPPORTED
        is CloudDriveStorage -> RemoteStorageQuotaSupport.SUPPORTED
        is SmbServer -> {
            val hasConfiguredShare = storage.relativePath.trim('/').isNotEmpty()
            val hasCustomShare = customPaths[storage.id]?.any {
                it.trim('/', '\\').isNotEmpty()
            } == true
            if (hasConfiguredShare || hasCustomShare) {
                RemoteStorageQuotaSupport.SUPPORTED
            } else {
                RemoteStorageQuotaSupport.SMB_REQUIRES_SHARE
            }
        }
        is WebDavServer -> RemoteStorageQuotaSupport.SUPPORTED
        is SftpServer -> RemoteStorageQuotaSupport.SUPPORTED
        else -> RemoteStorageQuotaSupport.UNSUPPORTED
    }

    fun isEnabledFor(
        storage: Storage,
        masterEnabled: Boolean = Settings.REMOTE_STORAGE_QUOTA_ENABLED.value,
        disabledIds: Set<String> = Settings.REMOTE_STORAGE_QUOTA_DISABLED_IDS.value,
        customPaths: Map<Long, List<String>> = parseCustomPaths()
    ): Boolean =
        masterEnabled &&
            supportStatus(storage, customPaths) == RemoteStorageQuotaSupport.SUPPORTED &&
            storage.id.toString() !in disabledIds

    fun setStorageEnabled(storageId: Long, enabled: Boolean) {
        val idStr = storageId.toString()
        val current = Settings.REMOTE_STORAGE_QUOTA_DISABLED_IDS.value.toMutableSet()
        val changed = if (enabled) current.remove(idStr) else current.add(idStr)
        if (changed) {
            Settings.REMOTE_STORAGE_QUOTA_DISABLED_IDS.putValue(current)
        }
    }

    fun invalidateAndRefresh(storage: Storage) {
        lastFailureMillis.remove(storage.id)
        _quotasFlow.update { it - storage.id }
        refreshEnabledStorages(listOf(storage), force = true)
    }

    fun refreshEnabledStorages(storages: List<Storage>, force: Boolean = false) {
        val masterEnabled = Settings.REMOTE_STORAGE_QUOTA_ENABLED.value
        if (!masterEnabled) return
        val disabledIds = Settings.REMOTE_STORAGE_QUOTA_DISABLED_IDS.value
        val customPaths = parseCustomPaths(Settings.REMOTE_STORAGE_QUOTA_PATHS.value)
        val now = System.currentTimeMillis()
        for (storage in storages) {
            if (!isEnabledFor(storage, masterEnabled, disabledIds, customPaths)) continue
            if (!force) {
                val cached = _quotasFlow.value[storage.id]
                if (cached != null && now - cached.fetchedAtMillis < SUCCESS_TTL_MILLIS) {
                    continue
                }
                val lastFail = lastFailureMillis[storage.id]
                if (lastFail != null && now - lastFail < FAILURE_BACKOFF_MILLIS) {
                    continue
                }
            }
            if (!inFlightIds.add(storage.id)) continue
            _refreshingIdsFlow.update { it + storage.id }
            val storageCustomPaths = customPaths[storage.id].orEmpty()
            applicationScope.launch {
                try {
                    val result = withTimeoutOrNull(QUERY_TIMEOUT_MILLIS) {
                        withContext(Dispatchers.IO) {
                            runCatching { queryQuota(storage, storageCustomPaths) }.getOrNull()
                        }
                    }
                    if (result != null) {
                        lastFailureMillis.remove(storage.id)
                        _quotasFlow.update { it + (storage.id to result) }
                    } else {
                        lastFailureMillis[storage.id] = System.currentTimeMillis()
                    }
                } finally {
                    inFlightIds.remove(storage.id)
                    _refreshingIdsFlow.update { it - storage.id }
                }
            }
        }
    }

    suspend fun discoverQuotaCandidates(storage: Storage): List<RemoteStorageQuotaCandidate> =
        withTimeoutOrNull(DISCOVERY_TIMEOUT_MILLIS) {
            withContext(Dispatchers.IO) {
                when (storage) {
                    is SftpServer -> {
                        val sftpPath = storage.path as? SftpPath ?: return@withContext emptyList()
                        SftpClient.listMountPoints(sftpPath).map { info ->
                            RemoteStorageQuotaCandidate(
                                path = info.path,
                                detail = info.fsType,
                                totalBytes = info.totalBytes,
                                freeBytes = info.freeBytes
                            )
                        }
                    }
                    is SmbServer -> {
                        SmbClient.listShareSpaces(storage.authority).map { (shareName, total, free) ->
                            RemoteStorageQuotaCandidate(
                                path = shareName,
                                detail = null,
                                totalBytes = total,
                                freeBytes = free
                            )
                        }
                    }
                    else -> emptyList()
                }
            }
        } ?: throw IllegalStateException("Discovery timed out")

    fun formatSubtitle(context: Context, quota: RemoteStorageQuota): String? =
        formatSpaceText(context, quota.totalBytes, quota.freeBytes, quota.usedBytes)

    fun formatSubtitle(context: Context, disk: RemoteStorageDiskQuota): String? =
        formatSpaceText(context, disk.totalBytes, disk.freeBytes, disk.usedBytes)

    private fun formatSpaceText(
        context: Context,
        total: Long?,
        free: Long?,
        used: Long?
    ): String? {
        if (total != null && total > 0L && free != null && free >= 0L) {
            val freeString = free.asFileSize().formatHumanReadable(context)
            val totalString = total.asFileSize().formatHumanReadable(context)
            return context.getString(
                R.string.navigation_storage_subtitle_format,
                freeString,
                totalString
            )
        }
        if (used != null && used >= 0L) {
            val usedString = used.asFileSize().formatHumanReadable(context)
            return context.getString(R.string.navigation_storage_used_only_format, usedString)
        }
        return null
    }

    private fun queryQuota(storage: Storage, customPaths: List<String>): RemoteStorageQuota? {
        if (customPaths.size <= 1) {
            val single = querySinglePath(storage, customPaths.firstOrNull()) ?: return null
            return RemoteStorageQuota(
                totalBytes = single.totalBytes,
                freeBytes = single.freeBytes,
                usedBytes = single.usedBytes,
                disks = listOf(single)
            )
        }
        val disks = customPaths.mapNotNull { path ->
            runCatching { querySinglePath(storage, path) }.getOrNull()
        }
        if (disks.isEmpty()) return null
        val totalBytes = if (disks.all { it.totalBytes != null }) {
            disks.sumOf { it.totalBytes!! }
        } else {
            null
        }
        val freeBytes = if (disks.all { it.freeBytes != null }) {
            disks.sumOf { it.freeBytes!! }
        } else {
            null
        }
        val usedBytes = if (disks.all { it.usedBytes != null }) {
            disks.sumOf { it.usedBytes!! }
        } else if (totalBytes != null && freeBytes != null) {
            (totalBytes - freeBytes).coerceAtLeast(0L)
        } else {
            null
        }
        return RemoteStorageQuota(
            totalBytes = totalBytes,
            freeBytes = freeBytes,
            usedBytes = usedBytes,
            disks = disks
        )
    }

    private fun querySinglePath(storage: Storage, customPath: String?): RemoteStorageDiskQuota? =
        when (storage) {
            is GoogleDriveStorage -> {
                val info = GoogleDriveClient.fetchStorageQuota(storage.authority) ?: return null
                val limit = info.limitBytes
                val usage = info.usageBytes
                val free = if (limit != null && usage != null) {
                    (limit - usage).coerceAtLeast(0L)
                } else {
                    null
                }
                RemoteStorageDiskQuota(
                    path = null,
                    totalBytes = limit,
                    freeBytes = free,
                    usedBytes = usage
                )
            }
            is CloudDriveStorage -> {
                val info = CloudDriveClient.fetchStorageQuota(storage.authority) ?: return null
                val total = info.totalBytes
                val used = info.usedBytes
                val free = if (total != null && used != null) {
                    (total - used).coerceAtLeast(0L)
                } else {
                    null
                }
                RemoteStorageDiskQuota(
                    path = null,
                    totalBytes = total,
                    freeBytes = free,
                    usedBytes = used
                )
            }
            is SmbServer -> {
                val normalizedCustom = customPath?.trim()?.trimStart('/', '\\')?.replace('\\', '/')
                    ?.takeIf { it.isNotEmpty() }
                val smbPath = if (normalizedCustom != null) {
                    storage.authority.createSmbRootPath().resolve(normalizedCustom) as? SmbPath
                } else {
                    storage.path as? SmbPath
                } ?: return null
                val (total, free) = SmbClient.getShareSpace(smbPath) ?: return null
                RemoteStorageDiskQuota(
                    path = normalizedCustom ?: storage.relativePath.trim('/').takeIf { it.isNotEmpty() },
                    totalBytes = total,
                    freeBytes = free,
                    usedBytes = (total - free).coerceAtLeast(0L)
                )
            }
            is WebDavServer -> {
                val normalizedCustom = customPath?.trim()?.trimStart('/')?.takeIf { it.isNotEmpty() }
                val davPath = if (normalizedCustom != null) {
                    storage.authority.createWebDavRootPath().resolve(normalizedCustom) as? WebDavPath
                } else {
                    storage.path as? WebDavPath
                } ?: return null
                val (available, used) = WebDavClient.getQuota(davPath) ?: return null
                val total = if (available != null && used != null) available + used else null
                RemoteStorageDiskQuota(
                    path = normalizedCustom ?: storage.relativePath.trim('/').takeIf { it.isNotEmpty() },
                    totalBytes = total,
                    freeBytes = available,
                    usedBytes = used
                )
            }
            is SftpServer -> {
                val trimmedCustom = customPath?.trim()?.takeIf { it.isNotEmpty() }
                val sftpPath = if (trimmedCustom != null) {
                    storage.authority.createSftpRootPath().resolve(trimmedCustom) as? SftpPath
                } else {
                    storage.path as? SftpPath
                } ?: return null
                val (total, free) = SftpClient.statVfs(sftpPath) ?: return null
                RemoteStorageDiskQuota(
                    path = trimmedCustom ?: sftpPath.remotePath.ifEmpty { "/" },
                    totalBytes = total,
                    freeBytes = free,
                    usedBytes = (total - free).coerceAtLeast(0L)
                )
            }
            else -> null
        }
}
