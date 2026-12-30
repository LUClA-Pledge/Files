package me.zhanghai.android.files.provider.s3

import android.os.Parcel
import android.os.Parcelable
import java8.nio.file.Path
import me.zhanghai.android.files.provider.common.AbstractRemoteFileSystem
import me.zhanghai.android.files.provider.common.AbstractRemotePath
import me.zhanghai.android.files.provider.common.ByteString
import me.zhanghai.android.files.provider.common.UriAuthority
import me.zhanghai.android.files.util.readParcelable

class S3FileSystem(
    provider: S3FileSystemProvider,
    authority: S3Authority
) : AbstractRemoteFileSystem<S3Authority, S3Path, S3FileSystem>(
    provider,
    authority,
    setOf("basic", S3FileSystemProvider.SCHEME)
) {
    override val rootDirectory: S3Path = S3Path(this, SEPARATOR_BYTE_STRING)

    override fun createRootPath(path: ByteString): S3Path = S3Path(this, path)

    companion object {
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

class S3Path : AbstractRemotePath<S3Authority, S3Path, S3FileSystem> {
    override val remoteFileSystem: S3FileSystem

    constructor(fileSystem: S3FileSystem, path: ByteString) : super(path) {
        this.remoteFileSystem = fileSystem
    }

    private constructor(
        fileSystem: S3FileSystem,
        absolute: Boolean,
        segments: List<ByteString>
    ) : super(absolute, segments) {
        this.remoteFileSystem = fileSystem
    }

    private constructor(source: Parcel) : super(source) {
        this.remoteFileSystem = source.readParcelable()!!
    }

    override fun createPath(path: ByteString): S3Path = S3Path(remoteFileSystem, path)

    override fun createPath(absolute: Boolean, segments: List<ByteString>): S3Path =
        S3Path(remoteFileSystem, absolute, segments)

    override val uriScheme: String
        get() = S3FileSystemProvider.SCHEME

    override val uriAuthority: UriAuthority
        get() = authority.toUriAuthority()

    companion object {
        @JvmField
        val CREATOR = object : Parcelable.Creator<S3Path> {
            override fun createFromParcel(source: Parcel): S3Path = S3Path(source)
            override fun newArray(size: Int): Array<S3Path?> = arrayOfNulls(size)
        }
    }
}

fun S3Authority.createS3RootPath(): Path =
    S3FileSystemProvider.getOrNewFileSystem(this).rootDirectory
