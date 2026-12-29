/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.filelist

import android.os.SystemClock
import java8.nio.file.Path
import me.zhanghai.android.files.file.FileItem

enum class RemoteDirectoryOpenMode {
    IMMEDIATE,
    WAIT_300MS,
    WAIT_UNTIL_LOADED,
    CUSTOM;

    /**
     * Returns the maximum preload wait in milliseconds before navigating into the target folder:
     * - `0L`: navigate immediately (native MD2 behavior)
     * - `> 0L`: preload for up to this duration, then navigate while keeping the same request
     * - `null`: wait until the directory finishes loading (or fails / is cancelled)
     */
    fun preloadTimeoutMillis(customMs: Int): Long? = when (this) {
        IMMEDIATE -> 0L
        WAIT_300MS -> 300L
        WAIT_UNTIL_LOADED -> null
        CUSTOM -> customMs.coerceIn(MIN_CUSTOM_PRELOAD_MS, MAX_CUSTOM_PRELOAD_MS).toLong()
    }

    companion object {
        const val MIN_CUSTOM_PRELOAD_MS = 50
        const val MAX_CUSTOM_PRELOAD_MS = 10_000
    }
}

/**
 * In-memory LRU cache for recently visited remote directories (stale-while-revalidate).
 * Reopening a cached remote directory displays its cached items immediately while refreshing
 * silently in the background; pull-to-refresh always bypasses the cache.
 */
object RemoteDirectoryCache {
    private const val MAX_ENTRIES = 32
    private const val TTL_MILLIS = 5 * 60 * 1000L

    private data class Entry(
        val items: List<FileItem>,
        val cachedAtElapsedMillis: Long
    )

    private val lock = Any()
    private val cache = object : LinkedHashMap<Path, Entry>(MAX_ENTRIES, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Path, Entry>?): Boolean =
            size > MAX_ENTRIES
    }

    fun get(path: Path): List<FileItem>? = synchronized(lock) {
        val entry = cache[path] ?: return null
        if (SystemClock.elapsedRealtime() - entry.cachedAtElapsedMillis > TTL_MILLIS) {
            cache.remove(path)
            return null
        }
        entry.items
    }

    fun put(path: Path, items: List<FileItem>) {
        synchronized(lock) {
            cache[path] = Entry(items, SystemClock.elapsedRealtime())
        }
    }

    fun remove(path: Path) {
        synchronized(lock) {
            cache.remove(path)
        }
    }

    fun clear() {
        synchronized(lock) {
            cache.clear()
        }
    }
}
