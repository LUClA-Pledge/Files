/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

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
import java8.nio.file.Path
import java8.nio.file.Paths
import me.zhanghai.android.files.app.application
import me.zhanghai.android.files.coil.DocumentAndBundleThumbnailHelper
import me.zhanghai.android.files.file.MimeType
import me.zhanghai.android.files.file.asMimeTypeOrNull
import me.zhanghai.android.files.file.guessFromPath
import me.zhanghai.android.files.file.isApk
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
    private val libraries: Map<FileCategory, MediaStoreLibrary<List<CategoryFileItem>>> =
        FileCategory.entries.associateWith { category ->
            object : MediaStoreLibrary<List<CategoryFileItem>>(
                uris = { listOf(MediaStoreCategory.filesUri) },
                load = { MediaStoreCategory.load(application, category) },
                onAccessDenied = { emptyList() }
            ) {}
        }

    operator fun get(category: FileCategory): MediaStoreLibrary<List<CategoryFileItem>> =
        libraries.getValue(category)
}

/**
 * Fast SQL-filtered MediaStore queries for global file categories (no per-row File.exists()
 * disk stat calls, so even 1 TB devices with hundreds of thousands of files open in tens of ms).
 */
object MediaStoreCategory {
    private const val RECENT_LIMIT = 300
    private const val CATEGORY_LIMIT = 2000

    private val DOCUMENT_EXTENSIONS = listOf(
        "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx",
        "txt", "md", "markdown", "csv", "tsv", "epub", "rtf",
        "odt", "ods", "odp", "json", "xml", "yaml", "yml", "log"
    )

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

    val filesUri: Uri
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL)
        } else {
            MediaStore.Files.getContentUri("external")
        }

    @Suppress("DEPRECATION")
    @WorkerThread
    fun load(context: Context, category: FileCategory): List<CategoryFileItem> {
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
                val extSql = DOCUMENT_EXTENSIONS.joinToString(" OR ") {
                    "${MediaStore.MediaColumns.DATA} LIKE '%.$it'"
                }
                "$baseFilter AND ($extSql)" to CATEGORY_LIMIT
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

        val cursor = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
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
        } ?: return emptyList()

        val primaryRoot = Environment.getExternalStorageDirectory().path.trimEnd('/')
        val primaryRootPrefix = "$primaryRoot/"

        return cursor.use {
            val idCol = it.getColumnIndex(MediaStore.MediaColumns._ID)
            val mediaTypeCol = it.getColumnIndex(MediaStore.Files.FileColumns.MEDIA_TYPE)
            val dataCol = it.getColumnIndexOrThrow(MediaStore.MediaColumns.DATA)
            val nameCol = it.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
            val mimeCol = it.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE)
            val sizeCol = it.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
            val dateCol = it.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_MODIFIED)

            val seen = HashSet<String>(minOf(it.count.coerceAtLeast(16), limit))
            val results = ArrayList<CategoryFileItem>(minOf(it.count.coerceAtLeast(16), limit))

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
                    val ext = displayName.substringAfterLast('.', "").lowercase(Locale.ROOT)
                    val isStandardApk = ext == "apk" || guessedMimeType.isApk
                    val isStandardBundle = DocumentAndBundleThumbnailHelper.isSplitApkBundle(ext)
                    if (isStandardApk) {
                        mimeType = MimeType.APK
                    } else if (isStandardBundle) {
                        isSplitBundle = true
                    } else {
                        val variantKind = classifyApkVariant(displayName) ?: continue
                        val variantIsBundle = variantKind == ApkVariantKind.BUNDLE
                        if (!isValidApkVariantFile(rawPath, variantIsBundle)) continue
                        if (variantIsBundle) {
                            isSplitBundle = true
                        } else {
                            mimeType = MimeType.APK
                        }
                    }
                }

                val mediaStoreUri = if (idCol >= 0 && mediaTypeCol >= 0) {
                    val id = it.getLong(idCol)
                    when (it.getInt(mediaTypeCol)) {
                        MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE ->
                            ContentUris.withAppendedId(
                                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                                id
                            )
                        MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO ->
                            ContentUris.withAppendedId(
                                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                                id
                            )
                        else -> null
                    }
                } else {
                    null
                }

                val parentPath = rawPath.substringBeforeLast('/', "")
                val friendlyParent = when {
                    parentPath.isEmpty() || parentPath == primaryRoot -> "/"
                    parentPath.startsWith(primaryRootPrefix) ->
                        parentPath.removePrefix(primaryRootPrefix)
                    else -> parentPath
                }
                val size = it.getLong(sizeCol)
                val modifiedMillis = it.getLong(dateCol) * 1000L

                results += CategoryFileItem(
                    path = Paths.get(rawPath),
                    rawPath = rawPath,
                    displayName = displayName,
                    parentDisplayPath = friendlyParent,
                    size = size,
                    lastModifiedMillis = modifiedMillis,
                    mimeType = mimeType,
                    mediaStoreUri = mediaStoreUri,
                    isSplitBundle = isSplitBundle
                )
                if (results.size >= limit) break
            }
            results
        }
    }
}
