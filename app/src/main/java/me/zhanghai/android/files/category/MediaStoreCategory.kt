package me.zhanghai.android.files.category

import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import androidx.annotation.WorkerThread
import androidx.core.database.getStringOrNull
import java8.nio.file.Files
import java8.nio.file.Path
import java8.nio.file.Paths
import java8.nio.file.attribute.BasicFileAttributes
import me.zhanghai.android.files.app.application
import me.zhanghai.android.files.coil.DocumentAndBundleThumbnailHelper
import me.zhanghai.android.files.file.MimeType
import me.zhanghai.android.files.file.asMimeTypeOrNull
import me.zhanghai.android.files.file.guessFromPath
import me.zhanghai.android.files.file.isApk
import me.zhanghai.android.files.provider.root.RootStrategy
import me.zhanghai.android.files.provider.root.isRunningAsRoot
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.files.util.MediaStoreLibrary
import java.io.File
import java.io.FileInputStream
import java.util.Locale
import java.util.zip.ZipFile

data class CategoryFileItem(
    val path: Path,
    val rawPath: String,
    val displayName: String,
    val parentDisplayPath: String,
    val size: Long,
    val lastModifiedMillis: Long,
    val mimeType: MimeType,
    val mediaStoreUri: Uri? = null,
    val isSplitBundle: Boolean = false
)

/**
 * Per-category cached MediaStore libraries (same pattern as Gallery), so reopening any category
 * is instantaneous and updates automatically when MediaStore changes.
 */
object FileCategoryLibraries {
    private fun create(category: FileCategory, docSub: DocumentSubCategory = DocumentSubCategory.ALL) =
        object : MediaStoreLibrary<List<CategoryFileItem>>(
            uris = { listOf(MediaStoreCategory.filesUri) },
            load = { MediaStoreCategory.load(application, category, docSub) },
            onAccessDenied = { emptyList() }
        ) {}

    private val libraries = FileCategory.entries.associateWith { create(it) }
    private val documentLibraries = DocumentSubCategory.entries.associateWith { create(FileCategory.DOCUMENTS, it) }

    operator fun get(category: FileCategory) = libraries.getValue(category)
    fun documents(subCategory: DocumentSubCategory) = documentLibraries.getValue(subCategory)
}

/**
 * Fast SQL-filtered MediaStore queries for global file categories, with a lightweight filesystem
 * supplement for documents so files in .nomedia folders or not yet indexed by MediaStore (such as
 * freshly downloaded PDFs) are never missed.
 */
object MediaStoreCategory {
    private const val RECENT_LIMIT = 300
    private const val CATEGORY_LIMIT = 2000
    private const val DOCUMENT_LIMIT = 10000
    private const val MAX_FALLBACK_SCAN_DEPTH = 10
    private const val MAX_FALLBACK_SCAN_DIRS = 3000

    private val APK_EXTENSIONS = listOf("apk", "apks", "xapk", "apkm")

    private val APK_VARIANT_NAME_REGEX = Regex(
        """^.+\.(apk|apks|xapk|apkm)(?:\.[^./\\]+|[0-9_]+|-[0-9]+|\s*[\(\[（【][^/\\]*[\)\]）】])+$""",
        RegexOption.IGNORE_CASE
    )

    private val EXCLUDED_APK_VARIANT_SUFFIXES = setOf(
        "idsig", "sig", "sha1", "sha256", "sha512", "md5", "crc",
        "sf", "rsa", "dsa", "ec", "asc", "json", "xml", "info", "meta",
        "log", "cfg", "ini", "properties", "html", "htm"
    )

    private enum class ApkVariantKind {
        APK,
        BUNDLE
    }

    private fun classifyApkVariant(displayName: String): ApkVariantKind? {
        val lastExt = displayName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        if (lastExt in EXCLUDED_APK_VARIANT_SUFFIXES) return null
        val match = APK_VARIANT_NAME_REGEX.matchEntire(displayName) ?: return null
        return if (match.groupValues[1].equals("apk", ignoreCase = true)) {
            ApkVariantKind.APK
        } else {
            ApkVariantKind.BUNDLE
        }
    }

    private fun isValidApkVariantFile(rawPath: String, isBundle: Boolean): Boolean {
        val file = File(rawPath)
        if (!file.isFile || !file.canRead() || file.length() <= 4L) return false
        return runCatching {
            val header = ByteArray(4)
            val read = FileInputStream(file).use { it.read(header) }
            if (
                read != 4 ||
                header[0] != 0x50.toByte() ||
                header[1] != 0x4B.toByte() ||
                header[2] != 0x03.toByte() ||
                header[3] != 0x04.toByte()
            ) {
                return@runCatching false
            }
            ZipFile(file).use { zip ->
                if (isBundle) {
                    val entries = zip.entries()
                    while (entries.hasMoreElements()) {
                        val entry = entries.nextElement()
                        if (!entry.isDirectory && entry.name.endsWith(".apk", ignoreCase = true)) {
                            return@use true
                        }
                    }
                    false
                } else {
                    zip.getEntry("AndroidManifest.xml") != null
                }
            }
        }.getOrDefault(false)
    }

    private val ARCHIVE_EXTENSIONS = listOf(
        "zip", "7z", "rar", "tar", "gz", "tgz", "bz2", "xz", "zst", "cbz", "cbr", "cab", "iso"
    )

    private val APP_RECEIVED_SUBDIRS = listOf(
        "Android/data/com.tencent.mobileqq/Tencent/QQfile_recv",
        "Android/data/com.tencent.tim/Tencent/TIMfile_recv",
        "Android/data/com.tencent.mm/MicroMsg/Download"
    )

    private fun matchApkFile(displayName: String, rawPath: String, verifyVariantContent: Boolean): Pair<MimeType, Boolean>? {
        val ext = displayName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        if (ext == "apk") return MimeType.APK to false
        if (DocumentAndBundleThumbnailHelper.isSplitApkBundle(ext)) {
            return MimeType.guessFromPath(rawPath) to true
        }
        val variantKind = classifyApkVariant(displayName) ?: return null
        val isBundle = variantKind == ApkVariantKind.BUNDLE
        if (verifyVariantContent && !isValidApkVariantFile(rawPath, isBundle)) return null
        return (if (isBundle) MimeType.guessFromPath(rawPath) else MimeType.APK) to isBundle
    }

    val filesUri: Uri
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL)
        } else {
            MediaStore.Files.getContentUri("external")
        }

    @Suppress("DEPRECATION")
    @WorkerThread
    fun load(
        context: Context,
        category: FileCategory,
        documentSubCategory: DocumentSubCategory = DocumentSubCategory.ALL
    ): List<CategoryFileItem> {
        val uri = filesUri
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.Files.FileColumns.MEDIA_TYPE,
            MediaStore.MediaColumns.DATA,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_MODIFIED
        )
        val baseFilter = "${MediaStore.MediaColumns.SIZE} > 0 " +
            "AND ${MediaStore.MediaColumns.DATA} NOT LIKE '%/.%' " +
            "AND ${MediaStore.MediaColumns.DATA} NOT LIKE '%/Android/data/%' " +
            "AND ${MediaStore.MediaColumns.DATA} NOT LIKE '%/Android/obb/%'"

        val (selection, limit) = when (category) {
            FileCategory.RECENT -> baseFilter to RECENT_LIMIT
            FileCategory.DOCUMENTS -> {
                val conditions = buildList {
                    for (ext in documentSubCategory.extensions) {
                        add("${MediaStore.MediaColumns.DATA} LIKE '%.$ext'")
                    }
                    for (mime in documentSubCategory.mimeTypes) {
                        add("${MediaStore.MediaColumns.MIME_TYPE} = '$mime'")
                    }
                }
                val extSql = conditions.joinToString(" OR ")
                "$baseFilter AND ($extSql)" to DOCUMENT_LIMIT
            }
            FileCategory.APKS -> {
                val extSql = APK_EXTENSIONS.joinToString(" OR ") {
                    "${MediaStore.MediaColumns.DATA} LIKE '%.$it'"
                }
                val variantSql = "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE '%.apk%' " +
                    "OR ${MediaStore.MediaColumns.DISPLAY_NAME} LIKE '%.xapk%'"
                "$baseFilter AND ($extSql OR $variantSql OR ${MediaStore.MediaColumns.MIME_TYPE} = 'application/vnd.android.package-archive')" to CATEGORY_LIMIT
            }
            FileCategory.ARCHIVES -> {
                val extSql = ARCHIVE_EXTENSIONS.joinToString(" OR ") {
                    "${MediaStore.MediaColumns.DATA} LIKE '%.$it'"
                }
                "$baseFilter AND ($extSql)" to CATEGORY_LIMIT
            }
        }

        val cursor = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val queryArgs = Bundle().apply {
                    putString(ContentResolver.QUERY_ARG_SQL_SELECTION, selection)
                    putStringArray(
                        ContentResolver.QUERY_ARG_SORT_COLUMNS,
                        arrayOf(MediaStore.MediaColumns.DATE_MODIFIED)
                    )
                    putInt(
                        ContentResolver.QUERY_ARG_SORT_DIRECTION,
                        ContentResolver.QUERY_SORT_DIRECTION_DESCENDING
                    )
                    putInt(ContentResolver.QUERY_ARG_LIMIT, limit)
                }
                try {
                    context.contentResolver.query(uri, projection, queryArgs, null)
                } catch (_: Exception) {
                    context.contentResolver.query(
                        uri,
                        projection,
                        selection,
                        null,
                        "${MediaStore.MediaColumns.DATE_MODIFIED} DESC"
                    )
                }
            } else {
                context.contentResolver.query(
                    uri,
                    projection,
                    selection,
                    null,
                    "${MediaStore.MediaColumns.DATE_MODIFIED} DESC"
                )
            }
        } catch (_: SecurityException) {
            null
        }

        val primaryRoot = Environment.getExternalStorageDirectory().path.trimEnd('/')
        val primaryRootPrefix = "$primaryRoot/"

        val seen = HashSet<String>(64)
        val results = ArrayList<CategoryFileItem>(64)
        fun formatParent(rawPath: String): String {
            val parent = rawPath.substringBeforeLast('/', "")
            return when {
                parent.isEmpty() || parent == primaryRoot -> "/"
                parent.startsWith(primaryRootPrefix) -> parent.removePrefix(primaryRootPrefix)
                else -> parent
            }
        }

        cursor?.use {
            val idCol = it.getColumnIndex(MediaStore.MediaColumns._ID)
            val mediaTypeCol = it.getColumnIndex(MediaStore.Files.FileColumns.MEDIA_TYPE)
            val dataCol = it.getColumnIndexOrThrow(MediaStore.MediaColumns.DATA)
            val nameCol = it.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
            val mimeCol = it.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE)
            val sizeCol = it.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
            val dateCol = it.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_MODIFIED)

            while (it.moveToNext()) {
                val rawPath = it.getStringOrNull(dataCol) ?: continue
                if (!seen.add(rawPath)) continue

                val displayName = it.getStringOrNull(nameCol)?.takeIf { s -> s.isNotBlank() }
                    ?: rawPath.substringAfterLast('/')
                val rawMime = it.getStringOrNull(mimeCol)
                val guessedMimeType = rawMime?.asMimeTypeOrNull()
                    ?.takeIf { m -> m != MimeType.GENERIC && m != MimeType.ANY }
                    ?: MimeType.guessFromPath(rawPath)
                var mimeType = guessedMimeType
                var isSplitBundle = false
                if (category == FileCategory.APKS) {
                    val matched = if (guessedMimeType.isApk) {
                        MimeType.APK to false
                    } else {
                        matchApkFile(displayName, rawPath, verifyVariantContent = true) ?: continue
                    }
                    mimeType = matched.first
                    isSplitBundle = matched.second
                }

                val mediaStoreUri = if (idCol >= 0 && mediaTypeCol >= 0) {
                    val id = it.getLong(idCol)
                    when (it.getInt(mediaTypeCol)) {
                        MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE ->
                            ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
                        MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO ->
                            ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id)
                        else -> null
                    }
                } else {
                    null
                }

                results += CategoryFileItem(
                    path = Paths.get(rawPath),
                    rawPath = rawPath,
                    displayName = displayName,
                    parentDisplayPath = formatParent(rawPath),
                    size = it.getLong(sizeCol),
                    lastModifiedMillis = it.getLong(dateCol) * 1000L,
                    mimeType = mimeType,
                    mediaStoreUri = mediaStoreUri,
                    isSplitBundle = isSplitBundle
                )
                if (results.size >= limit) break
            }
        }

        if ((category == FileCategory.DOCUMENTS || category == FileCategory.APKS) && results.size < limit) {
            if (supplementFromFilesystem(primaryRoot, category, documentSubCategory, seen, results, limit, ::formatParent)) {
                results.sortByDescending { it.lastModifiedMillis }
            }
        }

        return results
    }

    private fun supplementFromFilesystem(
        primaryRoot: String,
        category: FileCategory,
        documentSubCategory: DocumentSubCategory,
        seen: MutableSet<String>,
        results: MutableList<CategoryFileItem>,
        limit: Int,
        formatParent: (String) -> String
    ): Boolean {
        val docExts = if (category == FileCategory.DOCUMENTS) documentSubCategory.extensionSet else emptySet()
        fun match(name: String, rawPath: String, verifyVariant: Boolean): Pair<MimeType, Boolean>? =
            if (category == FileCategory.DOCUMENTS) {
                if (name.substringAfterLast('.', "").lowercase(Locale.ROOT) in docExts) {
                    MimeType.guessFromPath(rawPath) to false
                } else null
            } else {
                matchApkFile(name, rawPath, verifyVariant)
            }

        var addedAny = false
        fun addItem(rawPath: String, name: String, size: Long, modifiedMillis: Long, matched: Pair<MimeType, Boolean>) {
            if (size <= 0L || !seen.add(rawPath)) return
            results += CategoryFileItem(
                path = Paths.get(rawPath),
                rawPath = rawPath,
                displayName = name,
                parentDisplayPath = formatParent(rawPath),
                size = size,
                lastModifiedMillis = modifiedMillis,
                mimeType = matched.first,
                isSplitBundle = matched.second
            )
            addedAny = true
        }

        val rootDir = File(primaryRoot)
        if (rootDir.isDirectory && rootDir.canRead()) {
            val queue = ArrayDeque<Pair<File, Int>>().apply { addLast(rootDir to 0) }
            var scannedDirs = 0
            while (queue.isNotEmpty() && scannedDirs < MAX_FALLBACK_SCAN_DIRS && results.size < limit) {
                val (dir, depth) = queue.removeFirst()
                scannedDirs++
                for (child in dir.listFiles() ?: continue) {
                    val name = child.name
                    if (name.startsWith(".")) continue
                    if (child.isDirectory) {
                        if (depth < MAX_FALLBACK_SCAN_DEPTH &&
                            !(depth == 0 && name.equals("Android", ignoreCase = true)) &&
                            runCatching { child.canonicalPath == child.absolutePath }.getOrDefault(false)
                        ) {
                            queue.addLast(child to (depth + 1))
                        }
                    } else if (child.isFile) {
                        val rawPath = child.absolutePath
                        val matched = match(name, rawPath, true) ?: continue
                        addItem(rawPath, name, child.length(), child.lastModified(), matched)
                        if (results.size >= limit) break
                    }
                }
            }
        }

        val canUseRoot = isRunningAsRoot || Settings.ROOT_STRATEGY.value != RootStrategy.NEVER
        for (rel in APP_RECEIVED_SUBDIRS) {
            if (results.size >= limit) break
            val dirFile = File(primaryRoot, rel)
            val directChildren = dirFile.listFiles()
            if (directChildren != null) {
                for (child in directChildren) {
                    if (!child.isFile || child.name.startsWith(".")) continue
                    val rawPath = child.absolutePath
                    val matched = match(child.name, rawPath, true) ?: continue
                    addItem(rawPath, child.name, child.length(), child.lastModified(), matched)
                    if (results.size >= limit) break
                }
            } else if (canUseRoot) {
                runCatching {
                    Files.newDirectoryStream(Paths.get(dirFile.absolutePath)).use { stream ->
                        for (childPath in stream) {
                            if (results.size >= limit) break
                            val name = childPath.fileName?.toString()?.takeUnless { it.startsWith(".") } ?: continue
                            val rawPath = childPath.toString()
                            val matched = match(name, rawPath, false) ?: continue
                            val attrs = runCatching { Files.readAttributes(childPath, BasicFileAttributes::class.java) }.getOrNull()
                            if (attrs?.isRegularFile == true) {
                                addItem(rawPath, name, attrs.size(), attrs.lastModifiedTime().toMillis(), matched)
                            }
                        }
                    }
                }
            }
        }
        return addedAny
    }
}
