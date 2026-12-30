package me.zhanghai.android.files.provider.clouddrive

import java8.nio.channels.SeekableByteChannel
import java8.nio.file.Path
import java8.nio.file.ProviderMismatchException
import me.zhanghai.android.files.provider.common.AbstractRemoteFileSystemProvider
import me.zhanghai.android.files.provider.common.RemoteFileAttributes
import java.io.InputStream
import java.io.OutputStream
import java.net.URI

object CloudDriveFileSystemProvider :
    AbstractRemoteFileSystemProvider<CloudDriveAuthority, CloudDrivePath, CloudDriveFileSystem>(
        "clouddrive"
    ) {
    const val SCHEME = "clouddrive"

    override fun parseAuthority(uri: URI): CloudDriveAuthority = CloudDriveAuthority.fromUri(uri)

    override fun createFileSystem(authority: CloudDriveAuthority): CloudDriveFileSystem =
        CloudDriveFileSystem(this, authority)

    override fun castPath(path: Path): CloudDrivePath =
        path as? CloudDrivePath ?: throw ProviderMismatchException(path.toString())

    override fun openRemoteInputStream(path: CloudDrivePath): InputStream =
        CloudDriveClient.openInputStream(path.authority, path.toString())

    override fun openRemoteOutputStream(path: CloudDrivePath): OutputStream =
        CloudDriveClient.openOutputStream(path.authority, path.toString())

    override fun openRemoteByteChannel(path: CloudDrivePath): SeekableByteChannel =
        CloudDriveClient.openReadOnlyByteChannel(path.authority, path.toString())

    override fun listRemoteChildNames(directory: CloudDrivePath): List<String> =
        CloudDriveClient.listDirectory(directory.authority, directory.toString()).map { it.name }

    override fun createRemoteDirectory(directory: CloudDrivePath) {
        CloudDriveClient.createDirectory(directory.authority, directory.toString())
    }

    override fun deleteRemote(path: CloudDrivePath) {
        CloudDriveClient.delete(path.authority, path.toString())
    }

    override fun readRemoteAttributes(path: CloudDrivePath): RemoteFileAttributes {
        val node = CloudDriveClient.resolveNode(path.authority, path.toString())
        return RemoteFileAttributes.of(
            isDirectory = node.isDirectory,
            size = node.size,
            lastModified = node.lastModified,
            fileKey = path,
            contentMd5 = node.contentMd5
        )
    }

    override fun moveSameAuthority(source: CloudDrivePath, target: CloudDrivePath): Boolean {
        CloudDriveClient.moveSameAccount(source.authority, source.toString(), target.toString())
        return true
    }
}
