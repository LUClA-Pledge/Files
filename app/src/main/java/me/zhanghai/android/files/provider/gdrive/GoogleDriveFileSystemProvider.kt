/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.provider.gdrive

import java8.nio.channels.FileChannel
import java8.nio.channels.SeekableByteChannel
import java8.nio.file.AccessMode
import java8.nio.file.CopyOption
import java8.nio.file.DirectoryStream
import java8.nio.file.FileAlreadyExistsException
import java8.nio.file.FileStore
import java8.nio.file.FileSystem
import java8.nio.file.FileSystemAlreadyExistsException
import java8.nio.file.FileSystemNotFoundException
import java8.nio.file.LinkOption
import java8.nio.file.NoSuchFileException
import java8.nio.file.OpenOption
import java8.nio.file.Path
import java8.nio.file.ProviderMismatchException
import java8.nio.file.StandardOpenOption
import java8.nio.file.attribute.BasicFileAttributes
import java8.nio.file.attribute.FileAttribute
import java8.nio.file.attribute.FileAttributeView
import java8.nio.file.spi.FileSystemProvider
import me.zhanghai.android.files.provider.common.ByteString
import me.zhanghai.android.files.provider.common.ForeignCopyMove
import me.zhanghai.android.files.provider.common.PathListDirectoryStream
import me.zhanghai.android.files.provider.common.PathObservable
import me.zhanghai.android.files.provider.common.PathObservableProvider
import me.zhanghai.android.files.provider.common.Searchable
import me.zhanghai.android.files.provider.common.WalkFileTreeSearchable
import me.zhanghai.android.files.provider.common.WatchServicePathObservable
import me.zhanghai.android.files.provider.common.decodedPathByteString
import me.zhanghai.android.files.provider.common.toByteString
import me.zhanghai.android.files.provider.common.toCopyOptions
import me.zhanghai.android.files.provider.common.toOpenOptions
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.URI

object GoogleDriveFileSystemProvider : FileSystemProvider(), PathObservableProvider, Searchable {
    const val SCHEME = "gdrive"
    private val HIDDEN_PREFIX = ".".toByteString()

    private val fileSystems = mutableMapOf<GoogleDriveAuthority, GoogleDriveFileSystem>()
    private val lock = Any()

    override fun getScheme(): String = SCHEME

    override fun newFileSystem(uri: URI, env: Map<String, *>): FileSystem {
        require(uri.scheme.equals(SCHEME, ignoreCase = true)) { "Invalid scheme: ${uri.scheme}" }
        val authority = GoogleDriveAuthority(uri.host.orEmpty())
        synchronized(lock) {
            if (fileSystems[authority] != null) {
                throw FileSystemAlreadyExistsException(authority.toString())
            }
            return newFileSystemLocked(authority)
        }
    }

    internal fun getOrNewFileSystem(authority: GoogleDriveAuthority): GoogleDriveFileSystem =
        synchronized(lock) { fileSystems[authority] ?: newFileSystemLocked(authority) }

    private fun newFileSystemLocked(authority: GoogleDriveAuthority): GoogleDriveFileSystem {
        val fs = GoogleDriveFileSystem(this, authority)
        fileSystems[authority] = fs
        return fs
    }

    override fun getFileSystem(uri: URI): FileSystem {
        require(uri.scheme.equals(SCHEME, ignoreCase = true)) { "Invalid scheme: ${uri.scheme}" }
        val authority = GoogleDriveAuthority(uri.host.orEmpty())
        return synchronized(lock) { fileSystems[authority] }
            ?: throw FileSystemNotFoundException(authority.toString())
    }

    internal fun removeFileSystem(fileSystem: GoogleDriveFileSystem) {
        synchronized(lock) { fileSystems.remove(fileSystem.authority) }
    }

    override fun getPath(uri: URI): Path {
        require(uri.scheme.equals(SCHEME, ignoreCase = true)) { "Invalid scheme: ${uri.scheme}" }
        val authority = GoogleDriveAuthority(uri.host.orEmpty())
        val path = uri.decodedPathByteString ?: ByteString.fromString("/")
        return getOrNewFileSystem(authority).getPath(path)
    }

    @Throws(IOException::class)
    override fun newInputStream(file: Path, vararg options: OpenOption): InputStream {
        file as? GoogleDrivePath ?: throw ProviderMismatchException(file.toString())
        val openOptions = options.toOpenOptions()
        if (openOptions.write || openOptions.append) {
            throw UnsupportedOperationException("Write not supported on newInputStream")
        }
        return GoogleDriveClient.openInputStream(file.authority, file.toString())
    }

    @Throws(IOException::class)
    override fun newOutputStream(file: Path, vararg options: OpenOption): OutputStream {
        file as? GoogleDrivePath ?: throw ProviderMismatchException(file.toString())
        val opts = options.toMutableSet()
        if (opts.isEmpty()) {
            opts += StandardOpenOption.CREATE
            opts += StandardOpenOption.TRUNCATE_EXISTING
        }
        opts += StandardOpenOption.WRITE
        val openOptions = opts.toOpenOptions()
        if (openOptions.createNew) {
            val exists = try {
                GoogleDriveClient.resolveNode(file.authority, file.toString())
                true
            } catch (_: NoSuchFileException) {
                false
            }
            if (exists) throw FileAlreadyExistsException(file.toString())
        }
        return GoogleDriveClient.openOutputStream(file.authority, file.toString())
    }

    override fun newFileChannel(
        file: Path,
        options: Set<OpenOption>,
        vararg attributes: FileAttribute<*>
    ): FileChannel = throw UnsupportedOperationException()

    @Throws(IOException::class)
    override fun newByteChannel(
        file: Path,
        options: Set<OpenOption>,
        vararg attributes: FileAttribute<*>
    ): SeekableByteChannel {
        file as? GoogleDrivePath ?: throw ProviderMismatchException(file.toString())
        val openOptions = options.toOpenOptions()
        if (openOptions.write || openOptions.append) {
            throw UnsupportedOperationException("Writable SeekableByteChannel not supported on Google Drive")
        }
        return GoogleDriveClient.openReadOnlyByteChannel(file.authority, file.toString())
    }

    @Throws(IOException::class)
    override fun newDirectoryStream(
        directory: Path,
        filter: DirectoryStream.Filter<in Path>
    ): DirectoryStream<Path> {
        directory as? GoogleDrivePath ?: throw ProviderMismatchException(directory.toString())
        val nodes = GoogleDriveClient.listDirectory(directory.authority, directory.toString())
        val paths: List<Path> = nodes.map { node -> directory.resolve(node.name) }
        return PathListDirectoryStream(paths, filter)
    }

    @Throws(IOException::class)
    override fun createDirectory(directory: Path, vararg attributes: FileAttribute<*>) {
        directory as? GoogleDrivePath ?: throw ProviderMismatchException(directory.toString())
        GoogleDriveClient.createDirectory(directory.authority, directory.toString())
    }

    @Throws(IOException::class)
    override fun delete(path: Path) {
        path as? GoogleDrivePath ?: throw ProviderMismatchException(path.toString())
        GoogleDriveClient.delete(path.authority, path.toString())
    }

    @Throws(IOException::class)
    override fun copy(source: Path, target: Path, vararg options: CopyOption) {
        source as? GoogleDrivePath ?: throw ProviderMismatchException(source.toString())
        target as? GoogleDrivePath ?: throw ProviderMismatchException(target.toString())
        val copyOptions = options.toCopyOptions()
        if (source == target) return
        if (source.authority == target.authority) {
            if (!copyOptions.replaceExisting) {
                val exists = try {
                    GoogleDriveClient.resolveNode(target.authority, target.toString())
                    true
                } catch (_: NoSuchFileException) {
                    false
                }
                if (exists) throw FileAlreadyExistsException(source.toString(), target.toString(), null)
            }
            GoogleDriveClient.copySameAccount(source.authority, source.toString(), target.toString())
            copyOptions.progressListener?.invoke(0L)
        } else {
            ForeignCopyMove.copy(source, target, *options)
        }
    }

    @Throws(IOException::class)
    override fun move(source: Path, target: Path, vararg options: CopyOption) {
        source as? GoogleDrivePath ?: throw ProviderMismatchException(source.toString())
        target as? GoogleDrivePath ?: throw ProviderMismatchException(target.toString())
        val copyOptions = options.toCopyOptions()
        if (source == target) return
        if (source.authority == target.authority) {
            if (!copyOptions.replaceExisting) {
                val exists = try {
                    GoogleDriveClient.resolveNode(target.authority, target.toString())
                    true
                } catch (_: NoSuchFileException) {
                    false
                }
                if (exists) throw FileAlreadyExistsException(source.toString(), target.toString(), null)
            }
            GoogleDriveClient.moveSameAccount(source.authority, source.toString(), target.toString())
            copyOptions.progressListener?.invoke(0L)
        } else {
            ForeignCopyMove.move(source, target, *options)
        }
    }

    override fun isSameFile(path: Path, path2: Path): Boolean {
        path as? GoogleDrivePath ?: throw ProviderMismatchException(path.toString())
        return path == path2
    }

    override fun isHidden(path: Path): Boolean {
        path as? GoogleDrivePath ?: throw ProviderMismatchException(path.toString())
        return path.fileNameByteString?.startsWith(HIDDEN_PREFIX) == true
    }

    override fun getFileStore(path: Path): FileStore = throw UnsupportedOperationException()

    @Throws(IOException::class)
    override fun checkAccess(path: Path, vararg modes: AccessMode) {
        path as? GoogleDrivePath ?: throw ProviderMismatchException(path.toString())
        GoogleDriveClient.resolveNode(path.authority, path.toString())
    }

    override fun <V : FileAttributeView> getFileAttributeView(
        path: Path,
        type: Class<V>,
        vararg options: LinkOption
    ): V? {
        if (!type.isAssignableFrom(GoogleDriveFileAttributeView::class.java)) return null
        path as? GoogleDrivePath ?: throw ProviderMismatchException(path.toString())
        @Suppress("UNCHECKED_CAST")
        return GoogleDriveFileAttributeView(path) as V
    }

    @Throws(IOException::class)
    override fun <A : BasicFileAttributes> readAttributes(
        path: Path,
        type: Class<A>,
        vararg options: LinkOption
    ): A {
        if (!type.isAssignableFrom(BasicFileAttributes::class.java)) {
            throw UnsupportedOperationException(type.toString())
        }
        path as? GoogleDrivePath ?: throw ProviderMismatchException(path.toString())
        @Suppress("UNCHECKED_CAST")
        return GoogleDriveFileAttributeView(path).readAttributes() as A
    }

    override fun readAttributes(
        path: Path,
        attributes: String,
        vararg options: LinkOption
    ): Map<String, Any> = throw UnsupportedOperationException()

    override fun setAttribute(
        path: Path,
        attribute: String,
        value: Any,
        vararg options: LinkOption
    ) = throw UnsupportedOperationException()

    @Throws(IOException::class)
    override fun observe(path: Path, intervalMillis: Long): PathObservable {
        path as? GoogleDrivePath ?: throw ProviderMismatchException(path.toString())
        return WatchServicePathObservable(path, intervalMillis)
    }

    @Throws(IOException::class)
    override fun search(
        directory: Path,
        query: String,
        intervalMillis: Long,
        listener: (List<Path>) -> Unit
    ) {
        directory as? GoogleDrivePath ?: throw ProviderMismatchException(directory.toString())
        WalkFileTreeSearchable.search(directory, query, intervalMillis, listener)
    }
}
