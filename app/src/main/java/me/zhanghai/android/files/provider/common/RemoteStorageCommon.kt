package me.zhanghai.android.files.provider.common

import android.os.Parcel
import android.os.Parcelable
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
import java8.nio.file.PathMatcher
import java8.nio.file.ProviderMismatchException
import java8.nio.file.StandardOpenOption
import java8.nio.file.WatchEvent
import java8.nio.file.WatchKey
import java8.nio.file.WatchService
import java8.nio.file.attribute.BasicFileAttributeView
import java8.nio.file.attribute.BasicFileAttributes
import java8.nio.file.attribute.FileAttribute
import java8.nio.file.attribute.FileAttributeView
import java8.nio.file.attribute.FileTime
import java8.nio.file.attribute.UserPrincipalLookupService
import java8.nio.file.spi.FileSystemProvider
import kotlinx.parcelize.Parcelize
import kotlinx.parcelize.WriteWith
import me.zhanghai.android.files.app.okHttpClient
import okhttp3.OkHttpClient
import okhttp3.Protocol
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import java.nio.ByteBuffer
import java.time.Instant
import java.util.concurrent.TimeUnit

internal object RemoteHttpClients {
    val shared: OkHttpClient by lazy {
        okHttpClient.newBuilder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(120, TimeUnit.SECONDS)
            .build()
    }

    val http1: OkHttpClient by lazy {
        shared.newBuilder().protocols(listOf(Protocol.HTTP_1_1)).build()
    }
}

internal class BoundedTtlCache<K : Any, V : Any>(
    private val ttlMillis: Long,
    private val maxEntries: Int = 2048
) {
    private data class Entry<V>(val value: V, val cachedAt: Long)

    private val map = object : LinkedHashMap<K, Entry<V>>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, Entry<V>>?): Boolean =
            size > maxEntries
    }

    @Synchronized
    fun get(key: K): V? {
        val entry = map[key] ?: return null
        if (System.currentTimeMillis() - entry.cachedAt > ttlMillis) {
            map.remove(key)
            return null
        }
        return entry.value
    }

    @Synchronized
    fun put(key: K, value: V) { map[key] = Entry(value, System.currentTimeMillis()) }

    @Synchronized
    fun remove(key: K) { map.remove(key) }

    @Synchronized
    fun removeIfKey(predicate: (K) -> Boolean) {
        val it = map.keys.iterator()
        while (it.hasNext()) if (predicate(it.next())) it.remove()
    }

    @Synchronized
    fun clear() { map.clear() }
}

internal data class RangeStreamResponse(val stream: InputStream, val isPartialContent: Boolean)

/**
 * Bounded read-only seekable channel over HTTP Range requests. Strictly caps reads to the
 * requested window even when an upstream server ignores Range and returns HTTP 200 full content.
 */
internal class RangeReadOnlyByteChannel(
    private val totalSize: Long,
    private val openRange: (rangeHeader: String) -> RangeStreamResponse
) : SeekableByteChannel {
    private var pos = 0L
    private var open = true
    private var cacheStart = -1L
    private var cacheBytes = ByteArray(0)

    override fun isOpen(): Boolean = open
    override fun close() { open = false; cacheBytes = ByteArray(0) }
    override fun write(src: ByteBuffer): Int = throw UnsupportedOperationException()
    override fun position(): Long = pos
    override fun position(newPosition: Long): SeekableByteChannel { require(newPosition >= 0L); pos = newPosition; return this }
    override fun size(): Long = totalSize
    override fun truncate(size: Long): SeekableByteChannel = throw UnsupportedOperationException()

    override fun read(dst: ByteBuffer): Int {
        if (!open) throw IOException("Channel closed")
        if (pos >= totalSize) return -1
        val want = minOf(dst.remaining().toLong(), totalSize - pos).toInt()
        if (want <= 0) return 0

        if (cacheStart < 0L || pos < cacheStart || pos >= cacheStart + cacheBytes.size) {
            val fetchSize = minOf(maxOf(want.toLong(), READ_AHEAD_SIZE), totalSize - pos).toInt()
            val response = openRange("bytes=$pos-${pos + fetchSize - 1L}")
            val fetched = response.stream.use { input ->
                if (pos > 0L && !response.isPartialContent) {
                    if (pos > MAX_SKIP_WITHOUT_RANGE_BYTES) {
                        throw IOException("Server ignored Range header for seek offset $pos")
                    }
                    skipFully(input, pos)
                }
                readAtMost(input, fetchSize)
            }
            if (fetched.isEmpty()) return -1
            cacheStart = pos
            cacheBytes = fetched
        }

        val offsetInCache = (pos - cacheStart).toInt()
        val toCopy = minOf(want, cacheBytes.size - offsetInCache)
        if (toCopy <= 0) return -1
        dst.put(cacheBytes, offsetInCache, toCopy)
        pos += toCopy
        return toCopy
    }

    private companion object {
        const val READ_AHEAD_SIZE = 512L * 1024L
        const val MAX_SKIP_WITHOUT_RANGE_BYTES = 16L * 1024L * 1024L
        const val COPY_BUFFER_SIZE = 32 * 1024

        fun skipFully(input: InputStream, bytesToSkip: Long) {
            var remaining = bytesToSkip
            val discard = ByteArray(COPY_BUFFER_SIZE)
            while (remaining > 0L) {
                val n = input.read(discard, 0, minOf(discard.size.toLong(), remaining).toInt())
                if (n <= 0) throw IOException("Unexpected EOF while skipping to offset $bytesToSkip")
                remaining -= n
            }
        }

        fun readAtMost(input: InputStream, maxBytes: Int): ByteArray {
            val out = ByteArrayOutputStream(minOf(maxBytes, COPY_BUFFER_SIZE))
            val buf = ByteArray(minOf(maxBytes, COPY_BUFFER_SIZE))
            var remaining = maxBytes
            while (remaining > 0) {
                val n = input.read(buf, 0, minOf(buf.size, remaining))
                if (n <= 0) break
                out.write(buf, 0, n)
                remaining -= n
            }
            return out.toByteArray()
        }
    }
}

@Parcelize
data class RemoteFileAttributes(
    override val lastModifiedTime: @WriteWith<FileTimeParceler> FileTime,
    override val lastAccessTime: @WriteWith<FileTimeParceler> FileTime,
    override val creationTime: @WriteWith<FileTimeParceler> FileTime,
    override val type: BasicFileType,
    override val size: Long,
    override val fileKey: Parcelable,
    override val contentMd5: String? = null,
    override val contentETag: String? = null
) : AbstractBasicFileAttributes(), ContentDigestAttributes {
    companion object {
        fun of(
            isDirectory: Boolean,
            size: Long,
            lastModified: Instant,
            fileKey: Parcelable,
            contentMd5: String? = null,
            contentETag: String? = null
        ): RemoteFileAttributes {
            val time = FileTime.from(lastModified)
            val resolvedMd5 = contentMd5 ?: contentETag?.takeIf {
                it.length == 32 && it.all { c -> c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F' }
            }?.lowercase()
            return RemoteFileAttributes(
                time, time, time,
                if (isDirectory) BasicFileType.DIRECTORY else BasicFileType.REGULAR_FILE,
                size, fileKey, resolvedMd5, contentETag
            )
        }
    }
}

internal class RemoteFileAttributeView(
    private val viewName: String,
    private val reader: () -> RemoteFileAttributes
) : BasicFileAttributeView {
    override fun name(): String = viewName
    @Throws(IOException::class)
    override fun readAttributes(): RemoteFileAttributes = reader()
    override fun setTimes(lastModifiedTime: FileTime?, lastAccessTime: FileTime?, createTime: FileTime?) {}
}

abstract class AbstractRemoteFileSystem<
    A : Parcelable,
    P : AbstractRemotePath<A, P, FS>,
    FS : AbstractRemoteFileSystem<A, P, FS>
>(
    private val remoteProvider: AbstractRemoteFileSystemProvider<A, P, FS>,
    val authority: A,
    private val supportedViewNames: Set<String>
) : FileSystem(), ByteStringListPathCreator, Parcelable {
    abstract val rootDirectory: P
    private val lock = Any()
    private var isOpen = true

    val defaultDirectory: P get() = rootDirectory
    protected abstract fun createRootPath(path: ByteString): P
    override fun provider(): FileSystemProvider = remoteProvider

    @Suppress("UNCHECKED_CAST")
    override fun close() {
        synchronized(lock) {
            if (!isOpen) return
            remoteProvider.removeFileSystem(this as FS)
            isOpen = false
        }
    }

    override fun isOpen(): Boolean = synchronized(lock) { isOpen }
    override fun isReadOnly(): Boolean = false
    override fun getSeparator(): String = SEPARATOR_STRING
    override fun getRootDirectories(): Iterable<Path> = listOf(rootDirectory)
    override fun getFileStores(): Iterable<FileStore> = throw UnsupportedOperationException()
    override fun supportedFileAttributeViews(): Set<String> = supportedViewNames
    override fun getPathMatcher(syntaxAndPattern: String): PathMatcher = throw UnsupportedOperationException()
    override fun getUserPrincipalLookupService(): UserPrincipalLookupService = throw UnsupportedOperationException()
    @Throws(IOException::class)
    override fun newWatchService(): WatchService = LocalWatchService()

    override fun getPath(first: String, vararg more: String): P =
        createRootPath(ByteStringBuilder(first.toByteString()).apply { more.forEach { append(SEPARATOR).append(it.toByteString()) } }.toByteString())

    override fun getPath(first: ByteString, vararg more: ByteString): P =
        createRootPath(ByteStringBuilder(first).apply { more.forEach { append(SEPARATOR).append(it) } }.toByteString())

    override fun equals(other: Any?): Boolean =
        this === other || (other != null && javaClass == other.javaClass && authority == (other as AbstractRemoteFileSystem<*, *, *>).authority)

    override fun hashCode(): Int = authority.hashCode()
    override fun describeContents(): Int = 0
    override fun writeToParcel(dest: Parcel, flags: Int) { dest.writeParcelable(authority, flags) }

    companion object {
        const val SEPARATOR: Byte = '/'.code.toByte()
        val SEPARATOR_BYTE_STRING: ByteString = SEPARATOR.toByteString()
        const val SEPARATOR_STRING = "/"
    }
}

abstract class AbstractRemotePath<
    A : Parcelable,
    P : AbstractRemotePath<A, P, FS>,
    FS : AbstractRemoteFileSystem<A, P, FS>
> : ByteStringListPath<P> {
    protected abstract val remoteFileSystem: FS

    protected constructor(path: ByteString) : super(AbstractRemoteFileSystem.SEPARATOR, path)

    protected constructor(absolute: Boolean, segments: List<ByteString>) :
        super(AbstractRemoteFileSystem.SEPARATOR, absolute, segments)

    protected constructor(source: Parcel) : super(source)

    val authority: A get() = remoteFileSystem.authority
    override fun isPathAbsolute(path: ByteString): Boolean = path.isNotEmpty() && path[0] == AbstractRemoteFileSystem.SEPARATOR
    override val defaultDirectory: P get() = remoteFileSystem.defaultDirectory
    override fun getFileSystem(): FileSystem = remoteFileSystem
    override fun getRoot(): P? = if (isAbsolute) remoteFileSystem.rootDirectory else null
    @Suppress("UNCHECKED_CAST")
    @Throws(IOException::class)
    override fun toRealPath(vararg options: LinkOption): P = this as P
    override fun toFile(): File = throw UnsupportedOperationException()

    @Throws(IOException::class)
    override fun register(
        watcher: WatchService,
        events: Array<WatchEvent.Kind<*>>,
        vararg modifiers: WatchEvent.Modifier
    ): WatchKey {
        if (watcher !is LocalWatchService) throw ProviderMismatchException(watcher.toString())
        return watcher.register(this, events, *modifiers)
    }

    override fun writeToParcel(dest: Parcel, flags: Int) {
        super.writeToParcel(dest, flags)
        dest.writeParcelable(remoteFileSystem, flags)
    }
}

abstract class AbstractRemoteFileSystemProvider<
    A : Parcelable,
    P : AbstractRemotePath<A, P, FS>,
    FS : AbstractRemoteFileSystem<A, P, FS>
>(private val schemeName: String) : FileSystemProvider(), PathObservableProvider, Searchable {
    private val fileSystems = mutableMapOf<A, FS>()
    private val lock = Any()

    protected abstract fun parseAuthority(uri: URI): A
    protected abstract fun createFileSystem(authority: A): FS
    protected abstract fun castPath(path: Path): P
    @Throws(IOException::class) protected abstract fun openRemoteInputStream(path: P): InputStream
    @Throws(IOException::class) protected abstract fun openRemoteOutputStream(path: P): OutputStream
    @Throws(IOException::class) protected abstract fun openRemoteByteChannel(path: P): SeekableByteChannel
    @Throws(IOException::class) protected abstract fun listRemoteChildNames(directory: P): List<String>
    @Throws(IOException::class) protected abstract fun createRemoteDirectory(directory: P)
    @Throws(IOException::class) protected abstract fun deleteRemote(path: P)
    @Throws(IOException::class) protected abstract fun readRemoteAttributes(path: P): RemoteFileAttributes
    @Throws(IOException::class) protected open fun copySameAuthority(source: P, target: P): Boolean = false
    @Throws(IOException::class) protected open fun moveSameAuthority(source: P, target: P): Boolean = false

    @Throws(IOException::class)
    protected open fun checkRemoteExists(path: P): Boolean =
        try { readRemoteAttributes(path); true } catch (_: NoSuchFileException) { false }

    override fun getScheme(): String = schemeName

    private fun requireAuthority(uri: URI): A {
        require(uri.scheme.equals(schemeName, ignoreCase = true)) { "Invalid scheme: ${uri.scheme}" }
        return parseAuthority(uri)
    }

    override fun newFileSystem(uri: URI, env: Map<String, *>): FileSystem {
        val authority = requireAuthority(uri)
        synchronized(lock) {
            if (fileSystems[authority] != null) throw FileSystemAlreadyExistsException(authority.toString())
            return createFileSystem(authority).also { fileSystems[authority] = it }
        }
    }

    internal fun getOrNewFileSystem(authority: A): FS = synchronized(lock) {
        fileSystems[authority] ?: createFileSystem(authority).also { fileSystems[authority] = it }
    }

    override fun getFileSystem(uri: URI): FileSystem =
        synchronized(lock) { fileSystems[requireAuthority(uri)] } ?: throw FileSystemNotFoundException(uri.toString())

    internal fun removeFileSystem(fileSystem: FS) { synchronized(lock) { fileSystems.remove(fileSystem.authority) } }

    override fun getPath(uri: URI): Path =
        getOrNewFileSystem(requireAuthority(uri)).getPath(uri.decodedPathByteString ?: ByteString.fromString("/"))

    @Throws(IOException::class)
    override fun newInputStream(file: Path, vararg options: OpenOption): InputStream {
        val remoteFile = castPath(file)
        val openOptions = options.toOpenOptions()
        if (openOptions.write || openOptions.append) throw UnsupportedOperationException("Write not supported on newInputStream")
        return openRemoteInputStream(remoteFile)
    }

    @Throws(IOException::class)
    override fun newOutputStream(file: Path, vararg options: OpenOption): OutputStream {
        val remoteFile = castPath(file)
        val opts = options.toMutableSet().apply {
            if (isEmpty()) { add(StandardOpenOption.CREATE); add(StandardOpenOption.TRUNCATE_EXISTING) }
            add(StandardOpenOption.WRITE)
        }
        if (opts.toOpenOptions().createNew && checkRemoteExists(remoteFile)) throw FileAlreadyExistsException(file.toString())
        return openRemoteOutputStream(remoteFile)
    }

    override fun newFileChannel(file: Path, options: Set<OpenOption>, vararg attributes: FileAttribute<*>): FileChannel =
        throw UnsupportedOperationException()

    @Throws(IOException::class)
    override fun newByteChannel(file: Path, options: Set<OpenOption>, vararg attributes: FileAttribute<*>): SeekableByteChannel {
        val remoteFile = castPath(file)
        val openOptions = options.toOpenOptions()
        if (openOptions.write || openOptions.append) throw UnsupportedOperationException("Writable SeekableByteChannel not supported on $schemeName")
        return openRemoteByteChannel(remoteFile)
    }

    @Throws(IOException::class)
    override fun newDirectoryStream(directory: Path, filter: DirectoryStream.Filter<in Path>): DirectoryStream<Path> {
        val remoteDir = castPath(directory)
        return PathListDirectoryStream(listRemoteChildNames(remoteDir).map { remoteDir.resolve(it) }, filter)
    }

    @Throws(IOException::class)
    override fun createDirectory(directory: Path, vararg attributes: FileAttribute<*>) = createRemoteDirectory(castPath(directory))

    @Throws(IOException::class)
    override fun delete(path: Path) = deleteRemote(castPath(path))

    @Throws(IOException::class)
    override fun copy(source: Path, target: Path, vararg options: CopyOption) =
        transfer(source, target, options, isMove = false)

    @Throws(IOException::class)
    override fun move(source: Path, target: Path, vararg options: CopyOption) =
        transfer(source, target, options, isMove = true)

    private fun transfer(source: Path, target: Path, options: Array<out CopyOption>, isMove: Boolean) {
        val remoteSource = castPath(source)
        val remoteTarget = castPath(target)
        if (remoteSource == remoteTarget) return
        val copyOptions = options.toCopyOptions()
        if (remoteSource.authority == remoteTarget.authority) {
            if (!copyOptions.replaceExisting && checkRemoteExists(remoteTarget)) {
                throw FileAlreadyExistsException(source.toString(), target.toString(), null)
            }
            val handled = if (isMove) moveSameAuthority(remoteSource, remoteTarget) else copySameAuthority(remoteSource, remoteTarget)
            if (handled) {
                copyOptions.progressListener?.invoke(0L)
                return
            }
        }
        if (isMove) ForeignCopyMove.move(source, target, *options) else ForeignCopyMove.copy(source, target, *options)
    }

    override fun isSameFile(path: Path, path2: Path): Boolean { castPath(path); return path == path2 }
    override fun isHidden(path: Path): Boolean = castPath(path).fileNameByteString?.startsWith(HIDDEN_PREFIX) == true
    override fun getFileStore(path: Path): FileStore = throw UnsupportedOperationException()
    @Throws(IOException::class)
    override fun checkAccess(path: Path, vararg modes: AccessMode) { readRemoteAttributes(castPath(path)) }

    override fun <V : FileAttributeView> getFileAttributeView(path: Path, type: Class<V>, vararg options: LinkOption): V? {
        if (!type.isAssignableFrom(RemoteFileAttributeView::class.java)) return null
        val remotePath = castPath(path)
        @Suppress("UNCHECKED_CAST")
        return RemoteFileAttributeView(schemeName) { readRemoteAttributes(remotePath) } as V
    }

    @Throws(IOException::class)
    override fun <A : BasicFileAttributes> readAttributes(path: Path, type: Class<A>, vararg options: LinkOption): A {
        if (!type.isAssignableFrom(RemoteFileAttributes::class.java)) throw UnsupportedOperationException(type.toString())
        @Suppress("UNCHECKED_CAST")
        return readRemoteAttributes(castPath(path)) as A
    }

    override fun readAttributes(path: Path, attributes: String, vararg options: LinkOption): Map<String, Any> =
        throw UnsupportedOperationException()
    override fun setAttribute(path: Path, attribute: String, value: Any, vararg options: LinkOption) =
        throw UnsupportedOperationException()

    @Throws(IOException::class)
    override fun observe(path: Path, intervalMillis: Long): PathObservable =
        WatchServicePathObservable(castPath(path), intervalMillis)

    @Throws(IOException::class)
    override fun search(directory: Path, query: String, intervalMillis: Long, listener: (List<Path>) -> Unit) =
        WalkFileTreeSearchable.search(castPath(directory), query, intervalMillis, listener)

    private companion object {
        val HIDDEN_PREFIX = ".".toByteString()
    }
}
