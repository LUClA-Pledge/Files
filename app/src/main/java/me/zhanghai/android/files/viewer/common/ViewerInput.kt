/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.viewer.common

import android.content.Context
import android.net.Uri
import java8.nio.file.Path
import java8.nio.file.attribute.BasicFileAttributes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.zhanghai.android.files.filelist.toUserFriendlyString
import me.zhanghai.android.files.provider.common.ContentDigestAttributes
import me.zhanghai.android.files.provider.common.newInputStream
import me.zhanghai.android.files.provider.common.readAttributes
import me.zhanghai.android.files.provider.linux.isLinuxPath
import me.zhanghai.android.files.settings.Settings
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID

/**
 * Unified input helper for built-in viewers across local storage, SMB/SFTP/FTP/WebDAV/S3/Drive
 * network shares, archives, and external content:// URIs.
 *
 * Non-local files are cached on disk using content-addressed deduplication (SHA-256 + MD5) backed
 * by a lightweight JSON index (`viewer_cache/index.json`) and a user-configurable LRU size limit
 * ([Settings.VIEWER_CACHE_MAX_MB]). Identical files—whether reopened from the same path, matched
 * via server-supplied MD5/ETag (Google Drive, S3, WebDAV), or found to share the same content hash
 * after download—reuse a single cached copy on disk.
 */
object ViewerInput {
    private const val CACHE_DIR_NAME = "viewer_cache"
    private const val OPEN_CACHE_DIR_NAME = "open_cache"
    private const val INDEX_FILE_NAME = "index.json"
    private const val OPEN_CACHE_META_FILE_NAME = ".open_cache_meta.json"
    private const val CACHED_PREFIX = "vc_"
    private const val TEMP_PREFIX = "vt_"
    private const val COPY_BUFFER_SIZE = 64 * 1024
    private const val STALE_TEMP_MILLIS = 6L * 60L * 60L * 1000L
    private const val BYTES_PER_MIB = 1024L * 1024L
    private const val MAX_FINGERPRINTS_PER_ENTRY = 24

    private val cacheLock = Any()

    class LocalFileHandle(
        val file: File,
        private val deleteOnClose: Boolean
    ) : Closeable {
        override fun close() {
            if (deleteOnClose) {
                runCatching { file.delete() }
            }
        }
    }

    data class CachedFileEntry(
        val file: File,
        val displayName: String,
        val sourcePath: String?,
        val size: Long,
        val lastAccessedAt: Long,
        val isOpenCache: Boolean,
        val sourceCount: Int,
        val sha256Prefix: String?
    )

    private data class IndexEntry(
        val fileName: String,
        val sha256: String,
        val md5: String,
        val size: Long,
        var displayName: String,
        var sourcePath: String,
        val cachedAt: Long,
        var lastAccessedAt: Long,
        val fingerprints: MutableList<String>
    )

    private data class RemoteDescriptor(
        val expectedSize: Long,
        val displayName: String,
        val sourcePath: String,
        val md5: String?,
        val etagKey: String?,
        val metaKey: String,
        val legacyCacheFileName: String?
    ) {
        fun allFingerprints(): List<String> = buildList {
            add(metaKey)
            if (etagKey != null) add(etagKey)
            if (md5 != null && expectedSize >= 0L) add("md5:$md5|$expectedSize")
        }
    }

    private fun viewerCacheDir(context: Context): File =
        File(context.cacheDir, CACHE_DIR_NAME).apply { mkdirs() }

    private fun legacyOpenCacheDirs(context: Context): List<File> = buildList {
        add(File(context.cacheDir, OPEN_CACHE_DIR_NAME))
        context.externalCacheDir?.let { add(File(it, OPEN_CACHE_DIR_NAME)) }
    }

    fun maxCacheBytes(): Long =
        Settings.VIEWER_CACHE_MAX_MB.value.coerceAtLeast(0).toLong() * BYTES_PER_MIB

    @Throws(IOException::class)
    fun openInputStream(context: Context, path: Path?, uri: Uri?): InputStream {
        if (path != null) {
            return path.newInputStream()
        }
        if (uri != null) {
            return context.contentResolver.openInputStream(uri)
                ?: throw FileNotFoundException(uri.toString())
        }
        throw FileNotFoundException("Neither path nor uri provided")
    }

    suspend fun readBytesLimited(
        context: Context,
        path: Path?,
        uri: Uri?,
        maxBytes: Int = 8 * 1024 * 1024
    ): Pair<ByteArray, Boolean> = withContext(Dispatchers.IO) {
        // Reuse persistent disk cache for non-local files that fit within both limits.
        if (path != null && !path.isLinuxPath && maxCacheBytes() > 0L) {
            val attrs = runCatching { path.readAttributes(BasicFileAttributes::class.java) }.getOrNull()
            val expectedSize = attrs?.size() ?: -1L
            if (expectedSize in 0L..maxBytes.toLong() && expectedSize <= maxCacheBytes()) {
                val ext = path.fileName?.toString()?.substringAfterLast('.', "")?.lowercase().orEmpty()
                return@withContext materializeToFile(context, path, uri, ext.ifEmpty { null }).use { handle ->
                    readFileBytesLimited(handle.file, maxBytes)
                }
            }
        }
        openInputStream(context, path, uri).use { input ->
            readStreamBytesLimited(input, maxBytes)
        }
    }

    private fun readFileBytesLimited(file: File, maxBytes: Int): Pair<ByteArray, Boolean> =
        FileInputStream(file).use { input -> readStreamBytesLimited(input, maxBytes) }

    private fun readStreamBytesLimited(input: InputStream, maxBytes: Int): Pair<ByteArray, Boolean> {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(COPY_BUFFER_SIZE)
        var total = 0
        var truncated = false
        while (true) {
            val remaining = maxBytes - total
            if (remaining <= 0) {
                if (input.read() != -1) {
                    truncated = true
                }
                break
            }
            val read = input.read(buffer, 0, minOf(buffer.size, remaining))
            if (read == -1) {
                break
            }
            output.write(buffer, 0, read)
            total += read
        }
        return output.toByteArray() to truncated
    }

    /**
     * Returns a direct local [File] when available and readable; otherwise resolves from or
     * populates the content-deduplicated LRU disk cache (or a delete-on-close temp file when
     * caching is disabled or the file exceeds the configured cache cap).
     */
    suspend fun materializeToFile(
        context: Context,
        path: Path?,
        uri: Uri?,
        extensionHint: String? = null
    ): LocalFileHandle = withContext(Dispatchers.IO) {
        if (path != null && path.isLinuxPath) {
            val localFile = runCatching { path.toFile() }.getOrNull()
            if (localFile != null && localFile.isFile && localFile.canRead()) {
                return@withContext LocalFileHandle(localFile, deleteOnClose = false)
            }
        }
        val cacheDir = viewerCacheDir(context)
        cleanupStaleTemps(cacheDir)
        val effectiveExt = extensionHint
            ?: path?.fileName?.toString()?.substringAfterLast('.', "")?.takeIf { it.isNotEmpty() }
        val suffix = sanitizeSuffix(effectiveExt)
        val limitBytes = maxCacheBytes()

        val descriptor = if (path != null && limitBytes > 0L) {
            buildRemoteDescriptor(path, suffix)
        } else {
            null
        }

        // Fast path: check deduplicated index (by server MD5, server ETag, or URI+size+mtime)
        // and fall back to legacy filename check for pre-index cached files.
        if (descriptor != null) {
            synchronized(cacheLock) {
                val index = loadIndexLocked(cacheDir)
                val hit = findMatchingIndexEntryLocked(cacheDir, index, descriptor)
                if (hit != null) {
                    val cachedFile = File(cacheDir, hit.fileName)
                    val now = System.currentTimeMillis()
                    hit.lastAccessedAt = now
                    hit.displayName = descriptor.displayName
                    hit.sourcePath = descriptor.sourcePath
                    addFingerprints(hit, descriptor.allFingerprints())
                    cachedFile.setLastModified(now)
                    saveIndexLocked(cacheDir, index)
                    return@withContext LocalFileHandle(cachedFile, deleteOnClose = false)
                }
                val legacyFile = descriptor.legacyCacheFileName?.let { File(cacheDir, it) }
                if (legacyFile != null && legacyFile.isFile &&
                    (descriptor.expectedSize < 0L || legacyFile.length() == descriptor.expectedSize)
                ) {
                    legacyFile.setLastModified(System.currentTimeMillis())
                    return@withContext LocalFileHandle(legacyFile, deleteOnClose = false)
                }
            }
        }

        val canPersist = descriptor != null &&
            (descriptor.expectedSize <= 0L || descriptor.expectedSize <= limitBytes)
        val tempFile = File(cacheDir, "$TEMP_PREFIX${UUID.randomUUID()}$suffix")
        val sha256Digest = if (canPersist) MessageDigest.getInstance("SHA-256") else null
        val md5Digest = if (canPersist) MessageDigest.getInstance("MD5") else null
        var writtenBytes = 0L
        try {
            openInputStream(context, path, uri).use { input ->
                FileOutputStream(tempFile).use { output ->
                    val buffer = ByteArray(COPY_BUFFER_SIZE)
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) {
                            break
                        }
                        output.write(buffer, 0, read)
                        sha256Digest?.update(buffer, 0, read)
                        md5Digest?.update(buffer, 0, read)
                        writtenBytes += read
                    }
                }
            }
        } catch (t: Throwable) {
            runCatching { tempFile.delete() }
            throw t
        }

        if (!canPersist || descriptor == null || writtenBytes > limitBytes) {
            return@withContext LocalFileHandle(tempFile, deleteOnClose = true)
        }

        val contentSha256 = toHex(sha256Digest!!.digest())
        val contentMd5 = toHex(md5Digest!!.digest())
        val targetFileName = "$CACHED_PREFIX${contentSha256.take(32)}$suffix"

        val promoted = synchronized(cacheLock) {
            val index = loadIndexLocked(cacheDir)
            val now = System.currentTimeMillis()
            // Deduplicate by exact content SHA-256 + byte length so identical files never occupy
            // two slots on disk even when opened from different servers or folders.
            val existingSameContent = index.firstOrNull { entry ->
                entry.sha256 == contentSha256 &&
                    entry.size == writtenBytes &&
                    File(cacheDir, entry.fileName).let { it.isFile && it.length() == writtenBytes }
            }
            if (existingSameContent != null) {
                runCatching { tempFile.delete() }
                val existingFile = File(cacheDir, existingSameContent.fileName)
                existingSameContent.lastAccessedAt = now
                existingSameContent.displayName = descriptor.displayName
                existingSameContent.sourcePath = descriptor.sourcePath
                addFingerprints(existingSameContent, descriptor.allFingerprints())
                existingFile.setLastModified(now)
                enforceLimitLocked(cacheDir, index, limitBytes, keepFile = existingFile)
                saveIndexLocked(cacheDir, index)
                existingFile
            } else {
                val targetFile = File(cacheDir, targetFileName)
                val finalFile = if (targetFile.isFile && targetFile.length() == writtenBytes) {
                    runCatching { tempFile.delete() }
                    targetFile
                } else if (tempFile.renameTo(targetFile)) {
                    targetFile
                } else {
                    null
                }
                if (finalFile != null) {
                    finalFile.setLastModified(now)
                    index.removeAll { it.fileName == finalFile.name }
                    val newEntry = IndexEntry(
                        fileName = finalFile.name,
                        sha256 = contentSha256,
                        md5 = contentMd5,
                        size = writtenBytes,
                        displayName = descriptor.displayName,
                        sourcePath = descriptor.sourcePath,
                        cachedAt = now,
                        lastAccessedAt = now,
                        fingerprints = descriptor.allFingerprints().toMutableList()
                    )
                    index += newEntry
                    enforceLimitLocked(cacheDir, index, limitBytes, keepFile = finalFile)
                    saveIndexLocked(cacheDir, index)
                }
                finalFile
            }
        }
        if (promoted != null) {
            LocalFileHandle(promoted, deleteOnClose = false)
        } else {
            LocalFileHandle(tempFile, deleteOnClose = true)
        }
    }

    /**
     * Synchronous lookup for background [me.zhanghai.android.files.filejob.FileJob] external-open
     * flows: returns an already-cached local [File] (either in `open_cache` or `viewer_cache`)
     * when the remote [path] matches by MD5, ETag, or `(URI, size, mtime)`, avoiding a redundant
     * network transfer.
     */
    fun findReusableCacheFileBlocking(
        context: Context,
        path: Path,
        openCacheTargetFile: File
    ): File? {
        if (path.isLinuxPath) return null
        val ext = path.fileName?.toString()?.substringAfterLast('.', "")?.takeIf { it.isNotEmpty() }
        val suffix = sanitizeSuffix(ext)
        val descriptor = buildRemoteDescriptor(path, suffix) ?: return null
        synchronized(cacheLock) {
            // 1. Check if open_cache target itself already holds the exact same remote version.
            val openCacheDir = openCacheTargetFile.parentFile
            if (openCacheDir != null && openCacheTargetFile.isFile &&
                (descriptor.expectedSize < 0L || openCacheTargetFile.length() == descriptor.expectedSize)
            ) {
                val meta = loadOpenCacheMetaLocked(openCacheDir)
                val savedObj = meta.optJSONObject(openCacheTargetFile.name)
                if (savedObj != null) {
                    val savedFps = savedObj.optJSONArray("fingerprints")
                    val candidateFps = descriptor.allFingerprints().toSet()
                    val matched = savedFps != null && (0 until savedFps.length()).any {
                        savedFps.optString(it) in candidateFps
                    }
                    if (matched) {
                        val now = System.currentTimeMillis()
                        openCacheTargetFile.setLastModified(now)
                        savedObj.put("lastAccessedAt", now)
                        saveOpenCacheMetaLocked(openCacheDir, meta)
                        return openCacheTargetFile
                    }
                }
            }
            // 2. Check viewer_cache deduplicated index (matches by MD5, ETag, or URI+size+mtime).
            val cacheDir = viewerCacheDir(context)
            val index = loadIndexLocked(cacheDir)
            val hit = findMatchingIndexEntryLocked(cacheDir, index, descriptor)
            if (hit != null) {
                val cachedFile = File(cacheDir, hit.fileName)
                val now = System.currentTimeMillis()
                hit.lastAccessedAt = now
                addFingerprints(hit, descriptor.allFingerprints())
                cachedFile.setLastModified(now)
                saveIndexLocked(cacheDir, index)
                return cachedFile
            }
            return null
        }
    }

    /**
     * Records metadata for a file materialized into `open_cache` so subsequent external-app opens
     * of the same unchanged remote file can skip re-downloading and so the cache manager can show
     * its origin path.
     */
    fun recordOpenCacheEntryBlocking(sourcePath: Path, openCacheTargetFile: File) {
        if (sourcePath.isLinuxPath || !openCacheTargetFile.isFile) return
        val openCacheDir = openCacheTargetFile.parentFile ?: return
        val ext = sourcePath.fileName?.toString()?.substringAfterLast('.', "")
            ?.takeIf { it.isNotEmpty() }
        val descriptor = buildRemoteDescriptor(sourcePath, sanitizeSuffix(ext)) ?: return
        synchronized(cacheLock) {
            val meta = loadOpenCacheMetaLocked(openCacheDir)
            val now = System.currentTimeMillis()
            val fpArray = JSONArray()
            for (fp in descriptor.allFingerprints()) {
                fpArray.put(fp)
            }
            val entry = JSONObject()
                .put("displayName", descriptor.displayName)
                .put("sourcePath", descriptor.sourcePath)
                .put("size", openCacheTargetFile.length())
                .put("lastAccessedAt", now)
                .put("fingerprints", fpArray)
            meta.put(openCacheTargetFile.name, entry)
            saveOpenCacheMetaLocked(openCacheDir, meta)
        }
    }

    suspend fun openLocalOrCopyStream(
        context: Context,
        path: Path?,
        uri: Uri?
    ): InputStream = withContext(Dispatchers.IO) {
        if (path != null && path.isLinuxPath) {
            val localFile = runCatching { path.toFile() }.getOrNull()
            if (localFile != null && localFile.isFile && localFile.canRead()) {
                return@withContext FileInputStream(localFile)
            }
        }
        openInputStream(context, path, uri)
    }

    suspend fun getCacheUsageBytes(context: Context): Long = withContext(Dispatchers.IO) {
        synchronized(cacheLock) {
            var total = directorySizeExcludingMeta(viewerCacheDir(context))
            for (dir in legacyOpenCacheDirs(context)) {
                total += directorySizeExcludingMeta(dir)
            }
            total
        }
    }

    suspend fun listCachedFiles(context: Context): List<CachedFileEntry> = withContext(Dispatchers.IO) {
        synchronized(cacheLock) {
            val result = mutableListOf<CachedFileEntry>()
            val cacheDir = viewerCacheDir(context)
            val index = loadIndexLocked(cacheDir)
            val indexByName = index.associateBy { it.fileName }
            val seenPaths = mutableSetOf<String>()

            cacheDir.listFiles()?.forEach { file ->
                if (!file.isFile || file.name == INDEX_FILE_NAME || file.name.startsWith(TEMP_PREFIX)) {
                    return@forEach
                }
                if (!seenPaths.add(file.absolutePath)) return@forEach
                val meta = indexByName[file.name]
                val metaSourceCount = meta?.fingerprints?.count { it.startsWith("meta:") }
                    ?.coerceAtLeast(1) ?: 1
                result += CachedFileEntry(
                    file = file,
                    displayName = meta?.displayName?.takeIf { it.isNotBlank() } ?: file.name,
                    sourcePath = meta?.sourcePath?.takeIf { it.isNotBlank() },
                    size = file.length(),
                    lastAccessedAt = meta?.lastAccessedAt ?: file.lastModified(),
                    isOpenCache = false,
                    sourceCount = metaSourceCount,
                    sha256Prefix = meta?.sha256?.take(8)
                )
            }

            for (dir in legacyOpenCacheDirs(context)) {
                if (!dir.exists()) continue
                val openMeta = loadOpenCacheMetaLocked(dir)
                dir.listFiles()?.forEach { file ->
                    if (!file.isFile || file.name == OPEN_CACHE_META_FILE_NAME) return@forEach
                    if (!seenPaths.add(file.absolutePath)) return@forEach
                    val obj = openMeta.optJSONObject(file.name)
                    result += CachedFileEntry(
                        file = file,
                        displayName = obj?.optString("displayName").orEmpty().ifBlank { file.name },
                        sourcePath = obj?.optString("sourcePath").orEmpty().ifBlank { null },
                        size = file.length(),
                        lastAccessedAt = obj?.optLong("lastAccessedAt", 0L)
                            ?.takeIf { it > 0L } ?: file.lastModified(),
                        isOpenCache = true,
                        sourceCount = 1,
                        sha256Prefix = null
                    )
                }
            }

            result.sortedByDescending { it.lastAccessedAt }
        }
    }

    suspend fun deleteCachedFile(context: Context, file: File): Long = withContext(Dispatchers.IO) {
        synchronized(cacheLock) {
            val len = if (file.isFile) file.length() else 0L
            val deleted = !file.exists() || runCatching { file.delete() }.getOrDefault(false)
            val cacheDir = viewerCacheDir(context)
            if (file.parentFile?.absolutePath == cacheDir.absolutePath) {
                val index = loadIndexLocked(cacheDir)
                if (index.removeAll { it.fileName == file.name }) {
                    saveIndexLocked(cacheDir, index)
                }
            } else {
                val parent = file.parentFile
                if (parent != null && parent.name == OPEN_CACHE_DIR_NAME) {
                    val meta = loadOpenCacheMetaLocked(parent)
                    if (meta.has(file.name)) {
                        meta.remove(file.name)
                        saveOpenCacheMetaLocked(parent, meta)
                    }
                }
            }
            if (deleted) len else 0L
        }
    }

    suspend fun trimCacheToLimit(context: Context) = withContext(Dispatchers.IO) {
        synchronized(cacheLock) {
            val cacheDir = viewerCacheDir(context)
            cleanupStaleTemps(cacheDir)
            val index = loadIndexLocked(cacheDir)
            enforceLimitLocked(cacheDir, index, maxCacheBytes(), keepFile = null)
            saveIndexLocked(cacheDir, index)
        }
    }

    suspend fun clearCache(context: Context): Long = withContext(Dispatchers.IO) {
        synchronized(cacheLock) {
            var freed = 0L
            freed += deleteDirectoryContents(viewerCacheDir(context))
            for (dir in legacyOpenCacheDirs(context)) {
                freed += deleteDirectoryContents(dir)
            }
            freed
        }
    }

    private fun buildRemoteDescriptor(path: Path, suffix: String): RemoteDescriptor? {
        val attrs = runCatching { path.readAttributes(BasicFileAttributes::class.java) }.getOrNull()
            ?: return null
        val uri = path.toUri()
        val expectedSize = attrs.size()
        val mtimeMillis = attrs.lastModifiedTime().toMillis()
        val digestAttrs = attrs as? ContentDigestAttributes
        val md5 = digestAttrs?.contentMd5?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        val etag = digestAttrs?.contentETag?.trim()?.takeIf { it.isNotEmpty() }
        val authorityKey = "${uri.scheme.orEmpty()}://${uri.authority.orEmpty()}"
        val etagKey = if (etag != null) "etag:$authorityKey|$etag|$expectedSize" else null
        val metaKey = "meta:$uri|$expectedSize|$mtimeMillis"
        val legacyFingerprint = "$uri|$expectedSize|$mtimeMillis"
        val legacyFileName = "$CACHED_PREFIX${sha256Prefix(legacyFingerprint)}$suffix"
        val displayName = path.fileName?.toString()?.takeIf { it.isNotBlank() }
            ?: uri.path?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
            ?: "file$suffix"
        val sourcePath = runCatching { path.toUserFriendlyString() }.getOrElse { uri.toString() }
        return RemoteDescriptor(
            expectedSize = expectedSize,
            displayName = displayName,
            sourcePath = sourcePath,
            md5 = md5,
            etagKey = etagKey,
            metaKey = metaKey,
            legacyCacheFileName = legacyFileName
        )
    }

    private fun findMatchingIndexEntryLocked(
        cacheDir: File,
        index: MutableList<IndexEntry>,
        descriptor: RemoteDescriptor
    ): IndexEntry? {
        // Prune stale entries whose physical file disappeared.
        val iterator = index.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            val file = File(cacheDir, entry.fileName)
            if (!file.isFile || file.length() != entry.size) {
                iterator.remove()
            }
        }
        // 1. Prefer true server content MD5 match (works even across different paths/storages!).
        if (descriptor.md5 != null && descriptor.expectedSize >= 0L) {
            index.firstOrNull {
                it.md5.equals(descriptor.md5, ignoreCase = true) &&
                    it.size == descriptor.expectedSize
            }?.let { return it }
        }
        // 2. Match server ETag on the same authority + same size.
        if (descriptor.etagKey != null) {
            index.firstOrNull {
                descriptor.etagKey in it.fingerprints &&
                    (descriptor.expectedSize < 0L || it.size == descriptor.expectedSize)
            }?.let { return it }
        }
        // 3. Match exact URI + size + mtime.
        return index.firstOrNull {
            descriptor.metaKey in it.fingerprints &&
                (descriptor.expectedSize < 0L || it.size == descriptor.expectedSize)
        }
    }

    private fun addFingerprints(entry: IndexEntry, candidates: List<String>) {
        for (fp in candidates) {
            if (fp !in entry.fingerprints) {
                entry.fingerprints.add(0, fp)
            }
        }
        while (entry.fingerprints.size > MAX_FINGERPRINTS_PER_ENTRY) {
            entry.fingerprints.removeAt(entry.fingerprints.lastIndex)
        }
    }

    private fun loadIndexLocked(cacheDir: File): MutableList<IndexEntry> {
        val indexFile = File(cacheDir, INDEX_FILE_NAME)
        if (!indexFile.isFile) return mutableListOf()
        return runCatching {
            val array = JSONArray(indexFile.readText(Charsets.UTF_8))
            val entries = mutableListOf<IndexEntry>()
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val fileName = obj.optString("fileName", "")
                if (fileName.isBlank()) continue
                val fps = mutableListOf<String>()
                val fpArr = obj.optJSONArray("fingerprints")
                if (fpArr != null) {
                    for (j in 0 until fpArr.length()) {
                        val fp = fpArr.optString(j, "")
                        if (fp.isNotBlank()) fps += fp
                    }
                }
                entries += IndexEntry(
                    fileName = fileName,
                    sha256 = obj.optString("sha256", ""),
                    md5 = obj.optString("md5", ""),
                    size = obj.optLong("size", 0L),
                    displayName = obj.optString("displayName", fileName),
                    sourcePath = obj.optString("sourcePath", ""),
                    cachedAt = obj.optLong("cachedAt", 0L),
                    lastAccessedAt = obj.optLong("lastAccessedAt", 0L),
                    fingerprints = fps
                )
            }
            entries
        }.getOrElse { mutableListOf() }
    }

    private fun saveIndexLocked(cacheDir: File, entries: List<IndexEntry>) {
        val indexFile = File(cacheDir, INDEX_FILE_NAME)
        val tmpFile = File(cacheDir, "$INDEX_FILE_NAME.tmp")
        runCatching {
            val array = JSONArray()
            for (entry in entries) {
                val fpArr = JSONArray()
                for (fp in entry.fingerprints) {
                    fpArr.put(fp)
                }
                array.put(
                    JSONObject()
                        .put("fileName", entry.fileName)
                        .put("sha256", entry.sha256)
                        .put("md5", entry.md5)
                        .put("size", entry.size)
                        .put("displayName", entry.displayName)
                        .put("sourcePath", entry.sourcePath)
                        .put("cachedAt", entry.cachedAt)
                        .put("lastAccessedAt", entry.lastAccessedAt)
                        .put("fingerprints", fpArr)
                )
            }
            tmpFile.writeText(array.toString(), Charsets.UTF_8)
            if (!tmpFile.renameTo(indexFile)) {
                indexFile.writeText(array.toString(), Charsets.UTF_8)
                runCatching { tmpFile.delete() }
            }
        }
    }

    private fun loadOpenCacheMetaLocked(openCacheDir: File): JSONObject {
        val metaFile = File(openCacheDir, OPEN_CACHE_META_FILE_NAME)
        if (!metaFile.isFile) return JSONObject()
        return runCatching { JSONObject(metaFile.readText(Charsets.UTF_8)) }
            .getOrElse { JSONObject() }
    }

    private fun saveOpenCacheMetaLocked(openCacheDir: File, meta: JSONObject) {
        val metaFile = File(openCacheDir, OPEN_CACHE_META_FILE_NAME)
        runCatching { metaFile.writeText(meta.toString(), Charsets.UTF_8) }
    }

    private fun enforceLimitLocked(
        cacheDir: File,
        index: MutableList<IndexEntry>,
        maxBytes: Long,
        keepFile: File?
    ) {
        val files = cacheDir.listFiles()?.filter { it.isFile && it.name.startsWith(CACHED_PREFIX) }
            .orEmpty()
        var total = files.sumOf { it.length() }
        if (total <= maxBytes) {
            return
        }
        val accessByName = index.associate { it.fileName to it.lastAccessedAt }
        val sortedOldestFirst = files.sortedBy { accessByName[it.name] ?: it.lastModified() }
        for (file in sortedOldestFirst) {
            if (total <= maxBytes) break
            if (keepFile != null && file.absolutePath == keepFile.absolutePath) continue
            val len = file.length()
            if (runCatching { file.delete() }.getOrDefault(false)) {
                total -= len
                index.removeAll { it.fileName == file.name }
            }
        }
    }

    private fun cleanupStaleTemps(cacheDir: File) {
        val cutoff = System.currentTimeMillis() - STALE_TEMP_MILLIS
        cacheDir.listFiles()?.forEach { file ->
            if (file.isFile &&
                file.name != INDEX_FILE_NAME &&
                !file.name.startsWith(CACHED_PREFIX) &&
                file.lastModified() < cutoff
            ) {
                runCatching { file.delete() }
            }
        }
    }

    private fun directorySizeExcludingMeta(dir: File): Long {
        if (!dir.exists()) return 0L
        var sum = 0L
        dir.listFiles()?.forEach { child ->
            if (child.isFile && (child.name == INDEX_FILE_NAME || child.name == OPEN_CACHE_META_FILE_NAME)) {
                return@forEach
            }
            sum += if (child.isDirectory) directorySizeExcludingMeta(child) else child.length()
        }
        return sum
    }

    private fun deleteDirectoryContents(dir: File): Long {
        if (!dir.exists()) return 0L
        var freed = 0L
        dir.listFiles()?.forEach { child ->
            if (child.isDirectory) {
                freed += deleteDirectoryContents(child)
                runCatching { child.delete() }
            } else {
                val isMeta = child.name == INDEX_FILE_NAME || child.name == OPEN_CACHE_META_FILE_NAME
                val len = if (isMeta) 0L else child.length()
                if (runCatching { child.delete() }.getOrDefault(false)) {
                    freed += len
                }
            }
        }
        return freed
    }

    private fun sanitizeSuffix(extensionHint: String?): String {
        val cleaned = extensionHint
            ?.trim()
            ?.trimStart('.')
            ?.filter { it.isLetterOrDigit() }
            ?.take(12)
            .orEmpty()
        return if (cleaned.isNotEmpty()) ".$cleaned" else ""
    }

    private fun sha256Prefix(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return toHex(digest).take(32)
    }

    private fun toHex(bytes: ByteArray): String {
        val hex = StringBuilder(bytes.size * 2)
        for (byte in bytes) {
            val b = byte.toInt() and 0xFF
            hex.append(HEX_CHARS[b ushr 4])
            hex.append(HEX_CHARS[b and 0x0F])
        }
        return hex.toString()
    }

    private val HEX_CHARS = "0123456789abcdef".toCharArray()
}
