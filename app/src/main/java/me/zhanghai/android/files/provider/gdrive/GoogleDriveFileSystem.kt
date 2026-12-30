package me.zhanghai.android.files.provider.gdrive

import android.os.Parcel
import android.os.Parcelable
import java8.nio.file.Path
import me.zhanghai.android.files.provider.common.AbstractRemoteFileSystem
import me.zhanghai.android.files.provider.common.AbstractRemotePath
import me.zhanghai.android.files.provider.common.ByteString
import me.zhanghai.android.files.provider.common.UriAuthority
import me.zhanghai.android.files.util.readParcelable

class GoogleDriveFileSystem(
    provider: GoogleDriveFileSystemProvider,
    authority: GoogleDriveAuthority
) : AbstractRemoteFileSystem<GoogleDriveAuthority, GoogleDrivePath, GoogleDriveFileSystem>(
    provider,
    authority,
    setOf("basic", GoogleDriveFileSystemProvider.SCHEME)
) {
    override val rootDirectory: GoogleDrivePath = GoogleDrivePath(this, SEPARATOR_BYTE_STRING)

    override fun createRootPath(path: ByteString): GoogleDrivePath = GoogleDrivePath(this, path)

    companion object {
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

class GoogleDrivePath :
    AbstractRemotePath<GoogleDriveAuthority, GoogleDrivePath, GoogleDriveFileSystem> {
    override val remoteFileSystem: GoogleDriveFileSystem

    constructor(fileSystem: GoogleDriveFileSystem, path: ByteString) : super(path) {
        this.remoteFileSystem = fileSystem
    }

    private constructor(
        fileSystem: GoogleDriveFileSystem,
        absolute: Boolean,
        segments: List<ByteString>
    ) : super(absolute, segments) {
        this.remoteFileSystem = fileSystem
    }

    private constructor(source: Parcel) : super(source) {
        this.remoteFileSystem = source.readParcelable()!!
    }

    override fun createPath(path: ByteString): GoogleDrivePath =
        GoogleDrivePath(remoteFileSystem, path)

    override fun createPath(absolute: Boolean, segments: List<ByteString>): GoogleDrivePath =
        GoogleDrivePath(remoteFileSystem, absolute, segments)

    override val uriScheme: String
        get() = GoogleDriveFileSystemProvider.SCHEME

    override val uriAuthority: UriAuthority
        get() = authority.toUriAuthority()

    companion object {
        @JvmField
        val CREATOR = object : Parcelable.Creator<GoogleDrivePath> {
            override fun createFromParcel(source: Parcel): GoogleDrivePath = GoogleDrivePath(source)
            override fun newArray(size: Int): Array<GoogleDrivePath?> = arrayOfNulls(size)
        }
    }
}

fun GoogleDriveAuthority.createGoogleDriveRootPath(): Path =
    GoogleDriveFileSystemProvider.getOrNewFileSystem(this).rootDirectory
