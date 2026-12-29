/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.provider.s3

import android.os.Parcel
import android.os.Parcelable
import java8.nio.file.FileStore
import java8.nio.file.FileSystem
import java8.nio.file.LinkOption
import java8.nio.file.Path
import java8.nio.file.PathMatcher
import java8.nio.file.ProviderMismatchException
import java8.nio.file.WatchEvent
import java8.nio.file.WatchKey
import java8.nio.file.WatchService
import java8.nio.file.attribute.BasicFileAttributeView
import java8.nio.file.attribute.FileTime
import java8.nio.file.attribute.UserPrincipalLookupService
import java8.nio.file.spi.FileSystemProvider
import kotlinx.parcelize.Parcelize
import kotlinx.parcelize.WriteWith
import me.zhanghai.android.files.provider.common.AbstractBasicFileAttributes
import me.zhanghai.android.files.provider.common.BasicFileType
import me.zhanghai.android.files.provider.common.ByteString
import me.zhanghai.android.files.provider.common.ByteStringBuilder
import me.zhanghai.android.files.provider.common.ByteStringListPath
import me.zhanghai.android.files.provider.common.ByteStringListPathCreator
import me.zhanghai.android.files.provider.common.ContentDigestAttributes
import me.zhanghai.android.files.provider.common.FileTimeParceler
import me.zhanghai.android.files.provider.common.LocalWatchService
import me.zhanghai.android.files.provider.common.UriAuthority
import me.zhanghai.android.files.provider.common.toByteString
import me.zhanghai.android.files.util.readParcelable
import java.io.File
import java.io.IOException

internal class S3FileSystem(
    private val provider: S3FileSystemProvider,
    val authority: S3Authority
) : FileSystem(), ByteStringListPathCreator, Parcelable {
    val rootDirectory = S3Path(this, SEPARATOR_BYTE_STRING)

    private val lock = Any()
    private var isOpen = true

    val defaultDirectory: S3Path
        get() = rootDirectory

    override fun provider(): FileSystemProvider = provider

    override fun close() {
        synchronized(lock) {
            if (!isOpen) return
            provider.removeFileSystem(this)
            isOpen = false
        }
    }

    override fun isOpen(): Boolean = synchronized(lock) { isOpen }
    override fun isReadOnly(): Boolean = false
    override fun getSeparator(): String = SEPARATOR_STRING
    override fun getRootDirectories(): Iterable<Path> = listOf(rootDirectory)
    override fun getFileStores(): Iterable<FileStore> = throw UnsupportedOperationException()
    override fun supportedFileAttributeViews(): Set<String> = S3FileAttributeView.SUPPORTED_NAMES

    override fun getPath(first: String, vararg more: String): S3Path {
        val path = ByteStringBuilder(first.toByteString())
            .apply { more.forEach { append(SEPARATOR).append(it.toByteString()) } }
            .toByteString()
        return S3Path(this, path)
    }

    override fun getPath(first: ByteString, vararg more: ByteString): S3Path {
        val path = ByteStringBuilder(first)
            .apply { more.forEach { append(SEPARATOR).append(it) } }
            .toByteString()
        return S3Path(this, path)
    }

    override fun getPathMatcher(syntaxAndPattern: String): PathMatcher =
        throw UnsupportedOperationException()

    override fun getUserPrincipalLookupService(): UserPrincipalLookupService =
        throw UnsupportedOperationException()

    @Throws(IOException::class)
    override fun newWatchService(): WatchService = LocalWatchService()

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false
        other as S3FileSystem
        return authority == other.authority
    }

    override fun hashCode(): Int = authority.hashCode()
    override fun describeContents(): Int = 0

    override fun writeToParcel(dest: Parcel, flags: Int) {
        dest.writeParcelable(authority, flags)
    }

    companion object {
        const val SEPARATOR = '/'.code.toByte()
        private val SEPARATOR_BYTE_STRING = SEPARATOR.toByteString()
        private const val SEPARATOR_STRING = "/"

        @JvmField
        val CREATOR = object : Parcelable.Creator<S3FileSystem> {
            override fun createFromParcel(source: Parcel): S3FileSystem {
                val authority = source.readParcelable<S3Authority>()!!
                return S3FileSystemProvider.getOrNewFileSystem(authority)
            }

            override fun newArray(size: Int): Array<S3FileSystem?> = arrayOfNulls(size)
        }
    }
}

internal class S3Path : ByteStringListPath<S3Path> {
    private val fileSystem: S3FileSystem

    constructor(fileSystem: S3FileSystem, path: ByteString) : super(S3FileSystem.SEPARATOR, path) {
        this.fileSystem = fileSystem
    }

    private constructor(
        fileSystem: S3FileSystem,
        absolute: Boolean,
        segments: List<ByteString>
    ) : super(S3FileSystem.SEPARATOR, absolute, segments) {
        this.fileSystem = fileSystem
    }

    val authority: S3Authority
        get() = fileSystem.authority

    override fun isPathAbsolute(path: ByteString): Boolean =
        path.isNotEmpty() && path[0] == S3FileSystem.SEPARATOR

    override fun createPath(path: ByteString): S3Path = S3Path(fileSystem, path)

    override fun createPath(absolute: Boolean, segments: List<ByteString>): S3Path =
        S3Path(fileSystem, absolute, segments)

    override val uriScheme: String
        get() = S3FileSystemProvider.SCHEME

    override val uriAuthority: UriAuthority
        get() = fileSystem.authority.toUriAuthority()

    override val defaultDirectory: S3Path
        get() = fileSystem.defaultDirectory

    override fun getFileSystem(): FileSystem = fileSystem
    override fun getRoot(): S3Path? = if (isAbsolute) fileSystem.rootDirectory else null

    @Throws(IOException::class)
    override fun toRealPath(vararg options: LinkOption): S3Path = this

    override fun toFile(): File = throw UnsupportedOperationException()

    @Throws(IOException::class)
    override fun register(
        watcher: WatchService,
        events: Array<WatchEvent.Kind<*>>,
        vararg modifiers: WatchEvent.Modifier
    ): WatchKey {
        if (watcher !is LocalWatchService) {
            throw ProviderMismatchException(watcher.toString())
        }
        return watcher.register(this, events, *modifiers)
    }

    private constructor(source: Parcel) : super(source) {
        fileSystem = source.readParcelable()!!
    }

    override fun writeToParcel(dest: Parcel, flags: Int) {
        super.writeToParcel(dest, flags)
        dest.writeParcelable(fileSystem, flags)
    }

    companion object {
        @JvmField
        val CREATOR = object : Parcelable.Creator<S3Path> {
            override fun createFromParcel(source: Parcel): S3Path = S3Path(source)
            override fun newArray(size: Int): Array<S3Path?> = arrayOfNulls(size)
        }
    }
}

@Parcelize
internal data class S3FileAttributes(
    override val lastModifiedTime: @WriteWith<FileTimeParceler> FileTime,
    override val lastAccessTime: @WriteWith<FileTimeParceler> FileTime,
    override val creationTime: @WriteWith<FileTimeParceler> FileTime,
    override val type: BasicFileType,
    override val size: Long,
    override val fileKey: Parcelable,
    override val contentETag: String? = null
) : AbstractBasicFileAttributes(), ContentDigestAttributes {
    override val contentMd5: String?
        get() = contentETag?.takeIf {
            it.length == 32 && it.all { c -> c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F' }
        }?.lowercase()

    companion object {
        fun from(entry: S3ObjectEntry, path: S3Path): S3FileAttributes {
            val time = FileTime.from(entry.lastModified)
            return S3FileAttributes(
                lastModifiedTime = time,
                lastAccessTime = time,
                creationTime = time,
                type = if (entry.isDirectory) BasicFileType.DIRECTORY else BasicFileType.REGULAR_FILE,
                size = entry.size,
                fileKey = path,
                contentETag = entry.etag
            )
        }
    }
}

internal class S3FileAttributeView(private val path: S3Path) : BasicFileAttributeView {
    override fun name(): String = NAME

    @Throws(IOException::class)
    override fun readAttributes(): S3FileAttributes {
        val entry = S3Client.stat(path.authority, path.toString())
        return S3FileAttributes.from(entry, path)
    }

    override fun setTimes(
        lastModifiedTime: FileTime?,
        lastAccessTime: FileTime?,
        createTime: FileTime?
    ) {
        // S3 objects have immutable server-assigned LastModified timestamps.
    }

    companion object {
        private const val NAME = S3FileSystemProvider.SCHEME
        val SUPPORTED_NAMES = setOf("basic", NAME)
    }
}

fun S3Authority.createS3RootPath(): Path =
    S3FileSystemProvider.getOrNewFileSystem(this).rootDirectory
