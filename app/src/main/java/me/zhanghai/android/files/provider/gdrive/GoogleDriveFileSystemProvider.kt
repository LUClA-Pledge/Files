package me.zhanghai.android.files.provider.gdrive

import java8.nio.channels.SeekableByteChannel
import java8.nio.file.Path
import java8.nio.file.ProviderMismatchException
import me.zhanghai.android.files.provider.common.AbstractRemoteFileSystemProvider
import me.zhanghai.android.files.provider.common.RemoteFileAttributes
import java.io.InputStream
import java.io.OutputStream
import java.net.URI

object GoogleDriveFileSystemProvider :
    AbstractRemoteFileSystemProvider<GoogleDriveAuthority, GoogleDrivePath, GoogleDriveFileSystem>(
        "gdrive"
    ) {
    const val SCHEME = "gdrive"

    override fun parseAuthority(uri: URI): GoogleDriveAuthority =
        GoogleDriveAuthority(uri.host.orEmpty())

    override fun createFileSystem(authority: GoogleDriveAuthority): GoogleDriveFileSystem =
        GoogleDriveFileSystem(this, authority)

    override fun castPath(path: Path): GoogleDrivePath =
        path as? GoogleDrivePath ?: throw ProviderMismatchException(path.toString())

    override fun openRemoteInputStream(path: GoogleDrivePath): InputStream =
        GoogleDriveClient.openInputStream(path.authority, path.toString())

    override fun openRemoteOutputStream(path: GoogleDrivePath): OutputStream =
        GoogleDriveClient.openOutputStream(path.authority, path.toString())

    override fun openRemoteByteChannel(path: GoogleDrivePath): SeekableByteChannel =
        GoogleDriveClient.openReadOnlyByteChannel(path.authority, path.toString())

    override fun listRemoteChildNames(directory: GoogleDrivePath): List<String> =
        GoogleDriveClient.listDirectory(directory.authority, directory.toString()).map { it.name }

    override fun createRemoteDirectory(directory: GoogleDrivePath) {
        GoogleDriveClient.createDirectory(directory.authority, directory.toString())
    }

    override fun deleteRemote(path: GoogleDrivePath) {
        GoogleDriveClient.delete(path.authority, path.toString())
    }

    override fun readRemoteAttributes(path: GoogleDrivePath): RemoteFileAttributes {
        val node = GoogleDriveClient.resolveNode(path.authority, path.toString())
        return RemoteFileAttributes.of(
            isDirectory = node.isDirectory,
            size = node.size,
            lastModified = node.lastModified,
            fileKey = path,
            contentMd5 = node.md5Checksum
        )
    }

    override fun copySameAuthority(source: GoogleDrivePath, target: GoogleDrivePath): Boolean {
        GoogleDriveClient.copySameAccount(source.authority, source.toString(), target.toString())
        return true
    }

    override fun moveSameAuthority(source: GoogleDrivePath, target: GoogleDrivePath): Boolean {
        GoogleDriveClient.moveSameAccount(source.authority, source.toString(), target.toString())
        return true
    }
}
