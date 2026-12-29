/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.provider.gdrive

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

internal class GoogleDriveFileSystem(
    private val provider: GoogleDriveFileSystemProvider,
    val authority: GoogleDriveAuthority
) : FileSystem(), ByteStringListPathCreator, Parcelable {
    val rootDirectory = GoogleDrivePath(this, SEPARATOR_BYTE_STRING)

    private val lock = Any()
    private var isOpen = true

    val defaultDirectory: GoogleDrivePath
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
    override fun supportedFileAttributeViews(): Set<String> =
        GoogleDriveFileAttributeView.SUPPORTED_NAMES

    override fun getPath(first: String, vararg more: String): GoogleDrivePath {
        val path = ByteStringBuilder(first.toByteString())
            .apply { more.forEach { append(SEPARATOR).append(it.toByteString()) } }
            .toByteString()
        return GoogleDrivePath(this, path)
    }

    override fun getPath(first: ByteString, vararg more: ByteString): GoogleDrivePath {
        val path = ByteStringBuilder(first)
            .apply { more.forEach { append(SEPARATOR).append(it) } }
            .toByteString()
        return GoogleDrivePath(this, path)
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
        other as GoogleDriveFileSystem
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
        val CREATOR = object : Parcelable.Creator<GoogleDriveFileSystem> {
            override fun createFromParcel(source: Parcel): GoogleDriveFileSystem {
                val authority = source.readParcelable<GoogleDriveAuthority>()!!
                return GoogleDriveFileSystemProvider.getOrNewFileSystem(authority)
            }

            override fun newArray(size: Int): Array<GoogleDriveFileSystem?> = arrayOfNulls(size)
        }
    }
}

internal class GoogleDrivePath : ByteStringListPath<GoogleDrivePath> {
    private val fileSystem: GoogleDriveFileSystem

    constructor(
        fileSystem: GoogleDriveFileSystem,
        path: ByteString
    ) : super(GoogleDriveFileSystem.SEPARATOR, path) {
        this.fileSystem = fileSystem
    }

    private constructor(
        fileSystem: GoogleDriveFileSystem,
        absolute: Boolean,
        segments: List<ByteString>
    ) : super(GoogleDriveFileSystem.SEPARATOR, absolute, segments) {
        this.fileSystem = fileSystem
    }

    val authority: GoogleDriveAuthority
        get() = fileSystem.authority

    override fun isPathAbsolute(path: ByteString): Boolean =
        path.isNotEmpty() && path[0] == GoogleDriveFileSystem.SEPARATOR

    override fun createPath(path: ByteString): GoogleDrivePath = GoogleDrivePath(fileSystem, path)

    override fun createPath(absolute: Boolean, segments: List<ByteString>): GoogleDrivePath =
        GoogleDrivePath(fileSystem, absolute, segments)

    override val uriScheme: String
        get() = GoogleDriveFileSystemProvider.SCHEME

    override val uriAuthority: UriAuthority
        get() = fileSystem.authority.toUriAuthority()

    override val defaultDirectory: GoogleDrivePath
        get() = fileSystem.defaultDirectory

    override fun getFileSystem(): FileSystem = fileSystem
    override fun getRoot(): GoogleDrivePath? = if (isAbsolute) fileSystem.rootDirectory else null

    @Throws(IOException::class)
    override fun toRealPath(vararg options: LinkOption): GoogleDrivePath = this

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
        val CREATOR = object : Parcelable.Creator<GoogleDrivePath> {
            override fun createFromParcel(source: Parcel): GoogleDrivePath = GoogleDrivePath(source)
            override fun newArray(size: Int): Array<GoogleDrivePath?> = arrayOfNulls(size)
        }
    }
}

@Parcelize
internal data class GoogleDriveFileAttributes(
    override val lastModifiedTime: @WriteWith<FileTimeParceler> FileTime,
    override val lastAccessTime: @WriteWith<FileTimeParceler> FileTime,
    override val creationTime: @WriteWith<FileTimeParceler> FileTime,
    override val type: BasicFileType,
    override val size: Long,
    override val fileKey: Parcelable,
    override val contentMd5: String? = null
) : AbstractBasicFileAttributes(), ContentDigestAttributes {
    companion object {
        fun from(node: DriveNode, path: GoogleDrivePath): GoogleDriveFileAttributes {
            val time = FileTime.from(node.lastModified)
            return GoogleDriveFileAttributes(
                lastModifiedTime = time,
                lastAccessTime = time,
                creationTime = time,
                type = if (node.isDirectory) BasicFileType.DIRECTORY else BasicFileType.REGULAR_FILE,
                size = node.size,
                fileKey = path,
                contentMd5 = node.md5Checksum
            )
        }
    }
}

internal class GoogleDriveFileAttributeView(
    private val path: GoogleDrivePath
) : BasicFileAttributeView {
    override fun name(): String = NAME

    @Throws(IOException::class)
    override fun readAttributes(): GoogleDriveFileAttributes {
        val node = GoogleDriveClient.resolveNode(path.authority, path.toString())
        return GoogleDriveFileAttributes.from(node, path)
    }

    override fun setTimes(
        lastModifiedTime: FileTime?,
        lastAccessTime: FileTime?,
        createTime: FileTime?
    ) {
        // Ignore silent timestamp sync requests during cross-storage copy.
    }

    companion object {
        private const val NAME = GoogleDriveFileSystemProvider.SCHEME
        val SUPPORTED_NAMES = setOf("basic", NAME)
    }
}

fun GoogleDriveAuthority.createGoogleDriveRootPath(): Path =
    GoogleDriveFileSystemProvider.getOrNewFileSystem(this).rootDirectory
