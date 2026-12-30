package me.zhanghai.android.files.provider.clouddrive

import android.os.Parcel
import android.os.Parcelable
import java8.nio.file.Path
import me.zhanghai.android.files.provider.common.AbstractRemoteFileSystem
import me.zhanghai.android.files.provider.common.AbstractRemotePath
import me.zhanghai.android.files.provider.common.ByteString
import me.zhanghai.android.files.provider.common.UriAuthority
import me.zhanghai.android.files.util.readParcelable

class CloudDriveFileSystem(
    provider: CloudDriveFileSystemProvider,
    authority: CloudDriveAuthority
) : AbstractRemoteFileSystem<CloudDriveAuthority, CloudDrivePath, CloudDriveFileSystem>(
    provider,
    authority,
    setOf("basic", CloudDriveFileSystemProvider.SCHEME)
) {
    override val rootDirectory: CloudDrivePath = CloudDrivePath(this, SEPARATOR_BYTE_STRING)

    override fun createRootPath(path: ByteString): CloudDrivePath = CloudDrivePath(this, path)

    companion object {
        @JvmField
        val CREATOR = object : Parcelable.Creator<CloudDriveFileSystem> {
            override fun createFromParcel(source: Parcel): CloudDriveFileSystem {
                val authority = source.readParcelable<CloudDriveAuthority>()!!
                return CloudDriveFileSystemProvider.getOrNewFileSystem(authority)
            }

            override fun newArray(size: Int): Array<CloudDriveFileSystem?> = arrayOfNulls(size)
        }
    }
}

class CloudDrivePath : AbstractRemotePath<CloudDriveAuthority, CloudDrivePath, CloudDriveFileSystem> {
    override val remoteFileSystem: CloudDriveFileSystem

    constructor(fileSystem: CloudDriveFileSystem, path: ByteString) : super(path) {
        this.remoteFileSystem = fileSystem
    }

    private constructor(
        fileSystem: CloudDriveFileSystem,
        absolute: Boolean,
        segments: List<ByteString>
    ) : super(absolute, segments) {
        this.remoteFileSystem = fileSystem
    }

    private constructor(source: Parcel) : super(source) {
        this.remoteFileSystem = source.readParcelable()!!
    }

    override fun createPath(path: ByteString): CloudDrivePath = CloudDrivePath(remoteFileSystem, path)

    override fun createPath(absolute: Boolean, segments: List<ByteString>): CloudDrivePath =
        CloudDrivePath(remoteFileSystem, absolute, segments)

    override val uriScheme: String
        get() = CloudDriveFileSystemProvider.SCHEME

    override val uriAuthority: UriAuthority
        get() = authority.toUriAuthority()

    companion object {
        @JvmField
        val CREATOR = object : Parcelable.Creator<CloudDrivePath> {
            override fun createFromParcel(source: Parcel): CloudDrivePath = CloudDrivePath(source)
            override fun newArray(size: Int): Array<CloudDrivePath?> = arrayOfNulls(size)
        }
    }
}

fun CloudDriveAuthority.createCloudDriveRootPath(): Path =
    CloudDriveFileSystemProvider.getOrNewFileSystem(this).rootDirectory
