/*
 * Copyright (c) 2020 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.filelist

import java8.nio.file.Path
import me.zhanghai.android.files.compat.pathCompat
import me.zhanghai.android.files.file.MimeType
import me.zhanghai.android.files.file.isSupportedArchive
import me.zhanghai.android.files.provider.archive.archiveFile
import me.zhanghai.android.files.provider.archive.isArchivePath
import me.zhanghai.android.files.provider.document.isDocumentPath
import me.zhanghai.android.files.provider.document.resolver.DocumentResolver
import me.zhanghai.android.files.provider.linux.isLinuxPath
import me.zhanghai.android.files.storage.StorageVolumeList

val Path.name: String
    get() = fileName?.toString() ?: if (isArchivePath) archiveFile.fileName.toString() else "/"

fun Path.toUserFriendlyString(): String = if (isLinuxPath) toFile().path else toUri().toString()

fun Path.toRelativePathString(): String =
    if (isLinuxPath) {
        toLinuxRelativePathString(StorageVolumeList.value.map { it.pathCompat })
    } else {
        toString()
    }

internal fun Path.toLinuxRelativePathString(storageVolumePaths: Iterable<String>): String {
    val fullPath = toString()
    val matchedRoot = storageVolumePaths
        .asSequence()
        .map { it.trimEnd('/') }
        .filter { it.isNotEmpty() && (fullPath == it || fullPath.startsWith("$it/")) }
        .maxByOrNull { it.length }
    if (matchedRoot != null) {
        return if (fullPath == matchedRoot) "/" else fullPath.substring(matchedRoot.length + 1)
    }
    return fullPath.removePrefix("/").ifEmpty { "/" }
}

fun Path.isArchiveFile(mimeType: MimeType): Boolean = !isArchivePath && mimeType.isSupportedArchive

val Path.isLocalPath: Boolean
    get() =
        isLinuxPath || (isDocumentPath && DocumentResolver.isLocal(this as DocumentResolver.Path))

val Path.isRemotePath: Boolean
    get() = !isLocalPath
