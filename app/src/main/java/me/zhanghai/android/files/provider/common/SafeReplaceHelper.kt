package me.zhanghai.android.files.provider.common

import java.io.IOException
import java.util.UUID

internal object SafeReplaceHelper {
    fun uniqueSiblingName(originalName: String, tag: String): String {
        val token = UUID.randomUUID().toString().replace("-", "").substring(0, 8)
        val safeOriginal = originalName.ifBlank { "file" }
        return "vfiles_${tag}_${token}_$safeOriginal"
    }

    /**
     * Commits a fully written [staged] file onto [target] without losing the previous [target]
     * if commit fails. If [atomicRename] succeeds, no backup dance is needed; otherwise the
     * existing [target] is renamed to a backup first and restored on failure.
     */
    @Throws(IOException::class)
    fun <T> commitStagedFile(
        staged: T,
        target: T,
        targetExists: Boolean,
        makeBackupPath: (T) -> T,
        rename: (T, T) -> Unit,
        delete: (T) -> Unit,
        atomicRename: ((T, T) -> Boolean)? = null
    ) {
        if (!targetExists) {
            rename(staged, target)
            return
        }
        if (atomicRename != null && atomicRename(staged, target)) {
            return
        }
        val backup = makeBackupPath(target)
        rename(target, backup)
        try {
            rename(staged, target)
        } catch (commitError: Throwable) {
            try {
                rename(backup, target)
            } catch (restoreError: Throwable) {
                commitError.addSuppressed(restoreError)
            }
            throw commitError
        }
        runCatching { delete(backup) }
    }

    /**
     * Executes [operation] that creates/places [target], preserving an existing [target] by
     * moving it to a sibling backup first and restoring it if [operation] fails.
     */
    @Throws(IOException::class)
    fun <T> replaceExistingTargetSafely(
        target: T,
        targetExists: Boolean,
        makeBackupPath: (T) -> T,
        rename: (T, T) -> Unit,
        delete: (T) -> Unit,
        operation: () -> Unit
    ) {
        if (!targetExists) {
            operation()
            return
        }
        val backup = makeBackupPath(target)
        rename(target, backup)
        try {
            operation()
        } catch (opError: Throwable) {
            runCatching { delete(target) }
            try {
                rename(backup, target)
            } catch (restoreError: Throwable) {
                opError.addSuppressed(restoreError)
            }
            throw opError
        }
        runCatching { delete(backup) }
    }
}
