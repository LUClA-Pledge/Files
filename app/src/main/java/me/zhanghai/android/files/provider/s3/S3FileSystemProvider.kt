package me.zhanghai.android.files.provider.s3

import java8.nio.channels.SeekableByteChannel
import java8.nio.file.Path
import java8.nio.file.ProviderMismatchException
import me.zhanghai.android.files.provider.common.AbstractRemoteFileSystemProvider
import me.zhanghai.android.files.provider.common.RemoteFileAttributes
import java.io.InputStream
import java.io.OutputStream
import java.net.URI

object S3FileSystemProvider :
    AbstractRemoteFileSystemProvider<S3Authority, S3Path, S3FileSystem>("s3") {
    const val SCHEME = "s3"

    override fun parseAuthority(uri: URI): S3Authority =
        S3Authority.fromUri(uri.host, uri.port, uri.userInfo)

    override fun createFileSystem(authority: S3Authority): S3FileSystem =
        S3FileSystem(this, authority)

    override fun castPath(path: Path): S3Path =
        path as? S3Path ?: throw ProviderMismatchException(path.toString())

    override fun openRemoteInputStream(path: S3Path): InputStream =
        S3Client.openInputStream(path.authority, path.toString())

    override fun openRemoteOutputStream(path: S3Path): OutputStream =
        S3Client.openOutputStream(path.authority, path.toString())

    override fun openRemoteByteChannel(path: S3Path): SeekableByteChannel =
        S3Client.openReadOnlyByteChannel(path.authority, path.toString())

    override fun listRemoteChildNames(directory: S3Path): List<String> =
        S3Client.listDirectory(directory.authority, directory.toString()).map { it.name }

    override fun createRemoteDirectory(directory: S3Path) {
        S3Client.createDirectory(directory.authority, directory.toString())
    }

    override fun deleteRemote(path: S3Path) {
        S3Client.delete(path.authority, path.toString())
    }

    override fun readRemoteAttributes(path: S3Path): RemoteFileAttributes {
        val entry = S3Client.stat(path.authority, path.toString())
        return RemoteFileAttributes.of(
            isDirectory = entry.isDirectory,
            size = entry.size,
            lastModified = entry.lastModified,
            fileKey = path,
            contentETag = entry.etag
        )
    }

    override fun copySameAuthority(source: S3Path, target: S3Path): Boolean {
        S3Client.copySameBucket(source.authority, source.toString(), target.toString())
        return true
    }

    override fun moveSameAuthority(source: S3Path, target: S3Path): Boolean {
        S3Client.moveSameBucket(source.authority, source.toString(), target.toString())
        return true
    }
}
