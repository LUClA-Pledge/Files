/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.category

import android.content.Context
import android.content.pm.ApplicationInfo
import android.media.MediaMetadataRetriever
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Size
import androidx.core.graphics.drawable.toDrawable
import coil3.ImageLoader
import coil3.asImage
import coil3.decode.DataSource
import coil3.decode.ImageSource
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.fetch.ImageFetchResult
import coil3.fetch.SourceFetchResult
import coil3.key.Keyer
import coil3.request.Options
import coil3.size.pxOrElse
import java8.nio.file.Path
import me.zhanghai.android.appiconloader.AppIconLoader
import me.zhanghai.android.files.R
import me.zhanghai.android.files.coil.AppIconFetcher
import me.zhanghai.android.files.coil.DocumentAndBundleThumbnailHelper
import me.zhanghai.android.files.coil.PdfPageFetcher
import me.zhanghai.android.files.coil.VideoFrameFetcher
import me.zhanghai.android.files.compat.use
import me.zhanghai.android.files.file.isApk
import me.zhanghai.android.files.file.isImage
import me.zhanghai.android.files.file.isMedia
import me.zhanghai.android.files.file.isPdf
import me.zhanghai.android.files.file.isVideo
import me.zhanghai.android.files.provider.linux.isLinuxPath
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.files.util.getDimensionPixelSize
import me.zhanghai.android.files.util.getPackageArchiveInfoCompat
import me.zhanghai.android.files.util.isGetPackageArchiveInfoCompatible
import me.zhanghai.android.files.util.isMediaMetadataRetrieverCompatible
import me.zhanghai.android.files.util.runWithCancellationSignal
import me.zhanghai.android.files.util.setDataSource as appSetDataSource
import okio.buffer
import okio.source
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.util.Locale

val CategoryFileItem.extension: String
    get() = displayName.substringAfterLast('.', "").lowercase(Locale.ROOT)

val CategoryFileItem.isAppPackageIcon: Boolean
    get() = mimeType.isApk || isSplitBundle ||
        DocumentAndBundleThumbnailHelper.isSplitApkBundle(extension)

val CategoryFileItem.supportsCategoryThumbnail: Boolean
    get() = when {
        mimeType.isApk && path.isGetPackageArchiveInfoCompatible -> true
        isSplitBundle || DocumentAndBundleThumbnailHelper.isSplitApkBundle(extension) -> true
        mimeType.isImage -> true
        mimeType.isMedia && path.isMediaMetadataRetrieverCompatible -> true
        mimeType.isPdf && path.isLinuxPath ->
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.P ||
                Settings.SHOW_PDF_THUMBNAIL_PRE_28.value
        DocumentAndBundleThumbnailHelper.supportsDocumentPreview(mimeType, extension) -> true
        else -> false
    }

class CategoryThumbnailKeyer : Keyer<CategoryFileItem> {
    override fun key(data: CategoryFileItem, options: Options): String =
        "category_thumb:${data.rawPath}:${data.lastModifiedMillis}:${data.size}"
}

class CategoryThumbnailFetcher(
    private val item: CategoryFileItem,
    private val options: Options,
    private val imageLoader: ImageLoader,
    private val context: Context,
    private val appIconFetcherFactory: AppIconFetcher.Factory<Path>,
    private val splitApkIconLoader: AppIconLoader,
    private val videoFrameFetcherFactory: VideoFrameFetcher.Factory<Path>,
    private val pdfPageFetcherFactory: PdfPageFetcher.Factory<Path>
) : Fetcher {
    override suspend fun fetch(): FetchResult? {
        val file = File(item.rawPath)
        if (!file.isFile || !file.canRead()) return null

        val mimeType = item.mimeType
        val ext = item.extension
        val targetWidth = options.size.width.pxOrElse { DEFAULT_THUMB_SIZE_PX }
        val targetHeight = options.size.height.pxOrElse { DEFAULT_THUMB_SIZE_PX }
        val targetSize = maxOf(targetWidth, targetHeight).coerceIn(96, 512)

        // 1. Standard APK
        if (mimeType.isApk && item.path.isGetPackageArchiveInfoCompatible) {
            return runCatching {
                appIconFetcherFactory.create(item.path, options, imageLoader).fetch()
            }.getOrNull()
        }

        // 2. Split APK bundles (.xapk / .apks / .apkm and verified suffixed variants)
        if (item.isSplitBundle || DocumentAndBundleThumbnailHelper.isSplitApkBundle(ext)) {
            val bitmap = DocumentAndBundleThumbnailHelper.extractSplitApkIcon(
                file = file,
                context = context,
                appIconLoader = splitApkIconLoader,
                targetSizePx = targetSize
            ) ?: return null
            return ImageFetchResult(
                image = bitmap.toDrawable(context.resources).asImage(),
                isSampled = false,
                dataSource = DataSource.DISK
            )
        }

        // 3. Images (prefer MediaStore cached thumbnail on Android 10+ for raster images)
        if (mimeType.isImage) {
            val isVectorOrAnimated = ext == "svg" || ext == "gif" ||
                mimeType.value == "image/svg+xml" || mimeType.value == "image/gif"
            if (!isVectorOrAnimated && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                item.mediaStoreUri?.let { uri ->
                    val thumbnail = runWithCancellationSignal { signal ->
                        runCatching {
                            context.contentResolver.loadThumbnail(
                                uri,
                                Size(targetWidth.coerceAtMost(512), targetHeight.coerceAtMost(512)),
                                signal
                            )
                        }.getOrNull()
                    }
                    if (thumbnail != null) {
                        return ImageFetchResult(
                            image = thumbnail.toDrawable(context.resources).asImage(),
                            isSampled = true,
                            dataSource = DataSource.DISK
                        )
                    }
                }
            }
            return SourceFetchResult(
                source = ImageSource(FileInputStream(file).source().buffer(), options.fileSystem),
                mimeType = mimeType.value,
                dataSource = DataSource.DISK
            )
        }

        // 4. Video & Audio
        if (mimeType.isMedia) {
            if (mimeType.isVideo && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                item.mediaStoreUri?.let { uri ->
                    val thumbnail = runWithCancellationSignal { signal ->
                        runCatching {
                            context.contentResolver.loadThumbnail(
                                uri,
                                Size(targetWidth.coerceAtMost(512), targetHeight.coerceAtMost(512)),
                                signal
                            )
                        }.getOrNull()
                    }
                    if (thumbnail != null) {
                        return ImageFetchResult(
                            image = thumbnail.toDrawable(context.resources).asImage(),
                            isSampled = true,
                            dataSource = DataSource.DISK
                        )
                    }
                }
            }
            if (item.path.isMediaMetadataRetrieverCompatible) {
                val embeddedPicture = runCatching {
                    MediaMetadataRetriever().use { retriever ->
                        retriever.appSetDataSource(item.path)
                        retriever.embeddedPicture
                    }
                }.getOrNull()
                if (embeddedPicture != null) {
                    return SourceFetchResult(
                        source = ImageSource(
                            embeddedPicture.inputStream().source().buffer(),
                            options.fileSystem
                        ),
                        mimeType = null,
                        dataSource = DataSource.DISK
                    )
                }
                if (mimeType.isVideo) {
                    return runCatching {
                        videoFrameFetcherFactory.create(item.path, options, imageLoader).fetch()
                    }.getOrNull()
                }
            }
            return null
        }

        // 5. PDF first page
        if (mimeType.isPdf && item.path.isLinuxPath &&
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P ||
                Settings.SHOW_PDF_THUMBNAIL_PRE_28.value)
        ) {
            return runCatching {
                pdfPageFetcherFactory.create(item.path, options, imageLoader).fetch()
            }.getOrNull()
        }

        // 6. Documents (Office/ODF/EPUB embedded thumbnails + canvas miniature cards)
        if (DocumentAndBundleThumbnailHelper.supportsDocumentPreview(mimeType, ext)) {
            val bitmap = DocumentAndBundleThumbnailHelper.loadDocumentThumbnail(
                file = file,
                mimeType = mimeType,
                extension = ext,
                targetSizePx = targetSize
            ) ?: return null
            return ImageFetchResult(
                image = bitmap.toDrawable(context.resources).asImage(),
                isSampled = true,
                dataSource = DataSource.DISK
            )
        }

        return null
    }

    class Factory(private val context: Context) : Fetcher.Factory<CategoryFileItem> {
        private val iconSize = context.getDimensionPixelSize(R.dimen.large_icon_size)

        private val appIconFetcherFactory = object : AppIconFetcher.Factory<Path>(
            iconSize, context
        ) {
            override fun getApplicationInfo(data: Path): Pair<ApplicationInfo, Closeable?> {
                val (packageInfo, closeable) =
                    context.packageManager.getPackageArchiveInfoCompat(data, 0)
                val applicationInfo = packageInfo?.applicationInfo
                if (applicationInfo == null) {
                    closeable?.close()
                    throw IOException("ApplicationInfo is null")
                }
                return applicationInfo to closeable
            }
        }

        private val splitApkIconLoader = AppIconLoader(iconSize, false, context)

        private val videoFrameFetcherFactory = object : VideoFrameFetcher.Factory<Path>() {
            override fun MediaMetadataRetriever.setDataSource(data: Path) {
                appSetDataSource(data)
            }
        }

        private val pdfPageFetcherFactory = object : PdfPageFetcher.Factory<Path>() {
            override fun openParcelFileDescriptor(data: Path): ParcelFileDescriptor =
                ParcelFileDescriptor.open(data.toFile(), ParcelFileDescriptor.MODE_READ_ONLY)
        }

        override fun create(
            data: CategoryFileItem,
            options: Options,
            imageLoader: ImageLoader
        ): Fetcher = CategoryThumbnailFetcher(
            item = data,
            options = options,
            imageLoader = imageLoader,
            context = context,
            appIconFetcherFactory = appIconFetcherFactory,
            splitApkIconLoader = splitApkIconLoader,
            videoFrameFetcherFactory = videoFrameFetcherFactory,
            pdfPageFetcherFactory = pdfPageFetcherFactory
        )
    }

    companion object {
        private const val DEFAULT_THUMB_SIZE_PX = 192
    }
}
