/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.gallery

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.annotation.WorkerThread
import androidx.core.database.getStringOrNull
import java8.nio.file.Files
import java8.nio.file.Paths
import java8.nio.file.attribute.BasicFileAttributes
import me.zhanghai.android.files.file.MimeType
import me.zhanghai.android.files.file.asMimeTypeOrNull
import me.zhanghai.android.files.file.fileProviderUri
import me.zhanghai.android.files.file.guessFromPath
import me.zhanghai.android.files.file.isImage
import me.zhanghai.android.files.file.isVideo
import me.zhanghai.android.files.provider.root.RootStrategy
import me.zhanghai.android.files.provider.root.isRunningAsRoot
import me.zhanghai.android.files.settings.Settings
import java.io.File

/** The photos and videos indexed by the media store, on all the volumes. */
object MediaStoreGallery {
    val imagesUri: Uri
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        } else {
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        }

    val videosUri: Uri
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        } else {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        }

    private val APP_MEDIA_ALBUMS = listOf(
        "Telegram Video" to listOf(
            "Android/data/org.telegram.messenger/files/Telegram/Telegram Video",
            "Android/data/org.telegram.messenger.web/files/Telegram/Telegram Video",
            "Android/data/org.thunderdog.challegram/files/videos",
            "Telegram/Telegram Video"
        ),
        "Telegram Images" to listOf(
            "Android/data/org.telegram.messenger/files/Telegram/Telegram Images",
            "Android/data/org.telegram.messenger.web/files/Telegram/Telegram Images",
            "Telegram/Telegram Images"
        ),
        "QQ" to listOf(
            "Android/data/com.tencent.mobileqq/Tencent/QQfile_recv",
            "Android/data/com.tencent.tim/Tencent/TIMfile_recv"
        ),
        "WeChat" to listOf("Android/data/com.tencent.mm/MicroMsg/Download"),
        "WhatsApp Video" to listOf("Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Video"),
        "WhatsApp Images" to listOf("Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Images")
    )

    /** All the photos and videos, newest first, plus unindexed app albums (albums tab only). */
    @WorkerThread
    fun loadState(context: Context): GalleryState {
        val media = loadMedia(context)
        val indexedPaths = HashSet<String>(media.size).apply { media.forEach { add(it.data) } }
        return GalleryState(media = media, extraAlbums = loadAppAlbums(indexedPaths))
    }

    /** All the photos and videos, newest first. */
    @WorkerThread
    fun loadMedia(context: Context): List<GalleryMedia> =
        (query(context, isVideo = false) + query(context, isVideo = true))
            .sortedByDescending { it.dateTaken }

    private fun loadAppAlbums(indexedPaths: MutableSet<String>): List<GalleryAlbum> {
        val root = Environment.getExternalStorageDirectory().path.trimEnd('/')
        val canUseRoot = isRunningAsRoot || Settings.ROOT_STRATEGY.value != RootStrategy.NEVER
        return APP_MEDIA_ALBUMS.mapIndexedNotNull { index, (albumName, relDirs) ->
            val albumId = -1000L - index
            val items = mutableListOf<GalleryMedia>()
            fun collect(rawPath: String, name: String, size: Long, modified: Long) {
                if (size <= 0L || name.startsWith(".") || !indexedPaths.add(rawPath)) return
                val mime = MimeType.guessFromPath(rawPath)
                if (!mime.isVideo && !mime.isImage) return
                val path = Paths.get(rawPath)
                items += GalleryMedia(
                    id = -1L - (rawPath.hashCode().toLong() and 0x7FFFFFFFL),
                    uri = path.fileProviderUri,
                    data = rawPath,
                    displayName = name,
                    mimeType = mime,
                    isVideo = mime.isVideo,
                    dateTaken = modified,
                    dateModified = modified,
                    durationMillis = 0L,
                    width = 0,
                    height = 0,
                    size = size,
                    albumId = albumId,
                    albumName = albumName
                )
            }
            for (rel in relDirs) {
                val dir = File(root, rel)
                val direct = dir.listFiles()
                if (direct != null) {
                    direct.forEach { if (it.isFile) collect(it.absolutePath, it.name, it.length(), it.lastModified()) }
                } else if (canUseRoot) {
                    runCatching {
                        Files.newDirectoryStream(Paths.get(dir.absolutePath)).use { stream ->
                            for (child in stream) {
                                val name = child.fileName?.toString() ?: continue
                                val attrs = runCatching { Files.readAttributes(child, BasicFileAttributes::class.java) }.getOrNull()
                                if (attrs?.isRegularFile == true) {
                                    collect(child.toString(), name, attrs.size(), attrs.lastModifiedTime().toMillis())
                                }
                            }
                        }
                    }
                }
            }
            items.takeIf { it.isNotEmpty() }?.let {
                GalleryAlbum(albumId, albumName, it.sortedByDescending { m -> m.dateTaken })
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun query(context: Context, isVideo: Boolean): List<GalleryMedia> {
        val contentUri = if (isVideo) videosUri else imagesUri
        val projection = buildList {
            add(MediaStore.MediaColumns._ID)
            // The path is needed to share, open and show the files like the rest of the app.
            add(MediaStore.MediaColumns.DATA)
            add(MediaStore.MediaColumns.DISPLAY_NAME)
            add(MediaStore.MediaColumns.MIME_TYPE)
            add(MediaStore.Images.ImageColumns.DATE_TAKEN)
            add(MediaStore.MediaColumns.DATE_MODIFIED)
            add(MediaStore.MediaColumns.WIDTH)
            add(MediaStore.MediaColumns.HEIGHT)
            add(MediaStore.MediaColumns.SIZE)
            add(MediaStore.Images.ImageColumns.BUCKET_ID)
            add(MediaStore.Images.ImageColumns.BUCKET_DISPLAY_NAME)
            if (isVideo) {
                add(MediaStore.Video.VideoColumns.DURATION)
            }
        }.toTypedArray()
        val cursor = context.contentResolver.query(
            contentUri, projection, null, null,
            "${MediaStore.Images.ImageColumns.DATE_TAKEN} DESC"
        ) ?: return emptyList()
        return cursor.use {
            val idColumn = it.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
            val dataColumn = it.getColumnIndexOrThrow(MediaStore.MediaColumns.DATA)
            val displayNameColumn = it.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
            val mimeTypeColumn = it.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE)
            val dateTakenColumn =
                it.getColumnIndexOrThrow(MediaStore.Images.ImageColumns.DATE_TAKEN)
            val dateModifiedColumn =
                it.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_MODIFIED)
            val widthColumn = it.getColumnIndexOrThrow(MediaStore.MediaColumns.WIDTH)
            val heightColumn = it.getColumnIndexOrThrow(MediaStore.MediaColumns.HEIGHT)
            val sizeColumn = it.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
            val albumIdColumn = it.getColumnIndexOrThrow(MediaStore.Images.ImageColumns.BUCKET_ID)
            val albumNameColumn =
                it.getColumnIndexOrThrow(MediaStore.Images.ImageColumns.BUCKET_DISPLAY_NAME)
            val durationColumn = if (isVideo) {
                it.getColumnIndexOrThrow(MediaStore.Video.VideoColumns.DURATION)
            } else {
                -1
            }
            val defaultMimeType = if (isVideo) MimeType.VIDEO_ANY else MimeType.IMAGE_ANY
            buildList(it.count) {
                while (it.moveToNext()) {
                    val data = it.getStringOrNull(dataColumn) ?: continue
                    val id = it.getLong(idColumn)
                    // Seconds, unlike the date taken.
                    val dateModified = it.getLong(dateModifiedColumn) * 1000
                    add(
                        GalleryMedia(
                            id = id,
                            uri = ContentUris.withAppendedId(contentUri, id),
                            data = data,
                            displayName = it.getStringOrNull(displayNameColumn)
                                ?: data.substringAfterLast('/'),
                            mimeType = it.getStringOrNull(mimeTypeColumn)?.asMimeTypeOrNull()
                                ?: defaultMimeType,
                            isVideo = isVideo,
                            dateTaken = it.getLong(dateTakenColumn).takeIf { it > 0 }
                                ?: dateModified,
                            dateModified = dateModified,
                            durationMillis = if (durationColumn != -1) {
                                it.getLong(durationColumn)
                            } else {
                                0
                            },
                            width = it.getInt(widthColumn),
                            height = it.getInt(heightColumn),
                            size = it.getLong(sizeColumn),
                            albumId = it.getLong(albumIdColumn),
                            albumName = it.getStringOrNull(albumNameColumn)
                        )
                    )
                }
            }
        }
    }
}
