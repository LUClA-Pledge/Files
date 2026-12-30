/*
 * Copyright (c) 2024 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.provider.webdav

import at.bitfire.dav4jvm.exception.DavException
import java8.nio.file.FileAlreadyExistsException
import java8.nio.file.NoSuchFileException
import java8.nio.file.StandardCopyOption
import me.zhanghai.android.files.provider.common.CopyOptions
import me.zhanghai.android.files.provider.common.SafeReplaceHelper
import me.zhanghai.android.files.provider.common.copyTo
import me.zhanghai.android.files.provider.webdav.client.Client
import me.zhanghai.android.files.provider.webdav.client.isDirectory
import me.zhanghai.android.files.provider.webdav.client.isSymbolicLink
import me.zhanghai.android.files.provider.webdav.client.lastModifiedTime
import me.zhanghai.android.files.provider.webdav.client.size
import java.io.IOException

internal object WebDavCopyMove {
    @Throws(IOException::class)
    fun copy(source: WebDavPath, target: WebDavPath, copyOptions: CopyOptions) {
        if (copyOptions.atomicMove) {
            throw UnsupportedOperationException(StandardCopyOption.ATOMIC_MOVE.toString())
        }
        val sourceResponse = try {
            Client.findProperties(source, copyOptions.noFollowLinks)
        } catch (e: DavException) {
            throw e.toFileSystemException(source.toString())
        }
        val targetFile = try {
            Client.findPropertiesOrNull(target, true)
        } catch (e: DavException) {
            throw e.toFileSystemException(target.toString())
        }
        val sourceSize = sourceResponse.size
        if (targetFile != null) {
            if (source == target) {
                copyOptions.progressListener?.invoke(sourceSize)
                return
            }
            if (!copyOptions.replaceExisting) {
                throw FileAlreadyExistsException(source.toString(), target.toString(), null)
            }
        }
        val targetParent = target.parent
        val targetName = target.fileName?.toString()
        val makeBackupPath: (WebDavPath) -> WebDavPath = { existing ->
            (existing.parent ?: target).resolve(
                SafeReplaceHelper.uniqueSiblingName(existing.fileName?.toString().orEmpty(), "bak")
            )
        }
        when {
            sourceResponse.isDirectory -> {
                SafeReplaceHelper.replaceExistingTargetSafely(
                    target = target,
                    targetExists = targetFile != null,
                    makeBackupPath = makeBackupPath,
                    rename = { from, to ->
                        try {
                            Client.move(from, to)
                        } catch (e: DavException) {
                            throw e.toFileSystemException(from.toString(), to.toString())
                        }
                    },
                    delete = { path ->
                        try {
                            Client.delete(path)
                        } catch (e: DavException) {
                            throw e.toFileSystemException(path.toString())
                        }
                    }
                ) {
                    try {
                        Client.makeCollection(target)
                    } catch (e: DavException) {
                        throw e.toFileSystemException(target.toString())
                    }
                }
                copyOptions.progressListener?.invoke(sourceSize)
            }
            sourceResponse.isSymbolicLink ->
                throw UnsupportedOperationException("Cannot copy symbolic links")
            else -> {
                // Prefer zero-traffic server-side COPY when both paths belong to the same server.
                if (source.authority == target.authority) {
                    val copiedOnServer = try {
                        Client.copy(source, target, copyOptions.replaceExisting)
                        true
                    } catch (_: DavException) {
                        false
                    }
                    if (copiedOnServer) {
                        copyOptions.progressListener?.invoke(sourceSize)
                        return
                    }
                }
                val stagedTarget = if (targetFile != null && targetParent != null && targetName != null) {
                    targetParent.resolve(SafeReplaceHelper.uniqueSiblingName(targetName, "tmp"))
                } else {
                    target
                }
                val sourceInputStream = try {
                    Client.get(source)
                } catch (e: DavException) {
                    throw e.toFileSystemException(source.toString())
                }
                try {
                    val targetOutputStream = try {
                        Client.put(stagedTarget)
                    } catch (e: DavException) {
                        throw e.toFileSystemException(stagedTarget.toString())
                    }
                    var successful = false
                    try {
                        sourceInputStream.copyTo(
                            targetOutputStream, copyOptions.progressIntervalMillis,
                            copyOptions.progressListener
                        )
                        successful = true
                    } finally {
                        try {
                            targetOutputStream.close()
                        } catch (e: DavException) {
                            throw e.toFileSystemException(stagedTarget.toString())
                        } finally {
                            if (!successful) {
                                try {
                                    Client.delete(stagedTarget)
                                } catch (e: DavException) {
                                    e.printStackTrace()
                                }
                            }
                        }
                    }
                } finally {
                    try {
                        sourceInputStream.close()
                    } catch (e: DavException) {
                        throw e.toFileSystemException(source.toString())
                    }
                }
                if (stagedTarget != target) {
                    try {
                        SafeReplaceHelper.commitStagedFile(
                            staged = stagedTarget,
                            target = target,
                            targetExists = targetFile != null,
                            makeBackupPath = makeBackupPath,
                            rename = { from, to ->
                                try {
                                    Client.move(from, to)
                                } catch (e: DavException) {
                                    throw e.toFileSystemException(from.toString(), to.toString())
                                }
                            },
                            delete = { path ->
                                try {
                                    Client.delete(path)
                                } catch (e: DavException) {
                                    throw e.toFileSystemException(path.toString())
                                }
                            }
                        )
                    } catch (e: Throwable) {
                        runCatching { Client.delete(stagedTarget) }
                        throw e
                    }
                }
            }
        }
        // We don't take error when copying attribute fatal, so errors will only be logged from now
        // on.
        if (!sourceResponse.isSymbolicLink) {
            val lastModifiedTime = sourceResponse.lastModifiedTime
            if (lastModifiedTime != null) {
                try {
                    Client.setLastModifiedTime(target, lastModifiedTime)
                } catch (e: DavException) {
                    e.printStackTrace()
                }
            }
        }
    }

    @Throws(IOException::class)
    fun move(source: WebDavPath, target: WebDavPath, copyOptions: CopyOptions) {
        val sourceResponse = try {
            Client.findProperties(source, copyOptions.noFollowLinks)
        } catch (e: DavException) {
            throw e.toFileSystemException(source.toString())
        }
        val targetResponse = try {
            Client.findPropertiesOrNull(target, true)
        } catch (e: DavException) {
            throw e.toFileSystemException(target.toString())
        }
        val sourceSize = sourceResponse.size
        if (targetResponse != null) {
            if (source == target) {
                copyOptions.progressListener?.invoke(sourceSize)
                return
            }
            if (!copyOptions.replaceExisting) {
                throw FileAlreadyExistsException(source.toString(), target.toString(), null)
            }
        }
        var renameSuccessful = false
        try {
            SafeReplaceHelper.replaceExistingTargetSafely(
                target = target,
                targetExists = targetResponse != null,
                makeBackupPath = { existing ->
                    (existing.parent ?: target).resolve(
                        SafeReplaceHelper.uniqueSiblingName(existing.fileName?.toString().orEmpty(), "bak")
                    )
                },
                rename = { from, to ->
                    try {
                        Client.move(from, to)
                    } catch (e: DavException) {
                        throw e.toFileSystemException(from.toString(), to.toString())
                    }
                },
                delete = { path ->
                    try {
                        Client.delete(path)
                    } catch (e: DavException) {
                        throw e.toFileSystemException(path.toString())
                    }
                }
            ) {
                Client.move(source, target)
            }
            renameSuccessful = true
        } catch (e: DavException) {
            if (copyOptions.atomicMove) {
                throw e.toFileSystemException(source.toString(), target.toString())
            }
            // Ignored.
        } catch (e: IOException) {
            if (copyOptions.atomicMove) {
                throw e
            }
            // Ignored.
        }
        if (renameSuccessful) {
            copyOptions.progressListener?.invoke(sourceSize)
            return
        }
        if (copyOptions.atomicMove) {
            throw AssertionError()
        }
        var copyOptions = copyOptions
        if (!copyOptions.copyAttributes || !copyOptions.noFollowLinks) {
            copyOptions = CopyOptions(
                copyOptions.replaceExisting, true, false, true, copyOptions.progressIntervalMillis,
                copyOptions.progressListener
            )
        }
        copy(source, target, copyOptions)
        try {
            Client.delete(source)
        } catch (e: DavException) {
            if (e.toFileSystemException(source.toString()) !is NoSuchFileException) {
                try {
                    Client.delete(target)
                } catch (e2: DavException) {
                    e.addSuppressed(e2.toFileSystemException(target.toString()))
                }
            }
            throw e.toFileSystemException(source.toString())
        }
    }
}
