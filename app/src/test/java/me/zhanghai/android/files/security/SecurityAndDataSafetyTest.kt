package me.zhanghai.android.files.security

import java8.nio.channels.SeekableByteChannel
import java8.nio.file.AccessMode
import java8.nio.file.CopyOption
import java8.nio.file.DirectoryStream
import java8.nio.file.FileStore
import java8.nio.file.FileSystem
import java8.nio.file.LinkOption
import java8.nio.file.NoSuchFileException
import java8.nio.file.OpenOption
import java8.nio.file.Path
import java8.nio.file.Paths
import java8.nio.file.PathMatcher
import java8.nio.file.WatchEvent
import java8.nio.file.WatchKey
import java8.nio.file.WatchService
import java8.nio.file.attribute.BasicFileAttributes
import java8.nio.file.attribute.FileAttribute
import java8.nio.file.attribute.FileAttributeView
import java8.nio.file.attribute.FileTime
import java8.nio.file.attribute.UserPrincipalLookupService
import java8.nio.file.spi.FileSystemProvider
import me.zhanghai.android.files.app.CrashReporter
import me.zhanghai.android.files.filelist.toLinuxRelativePathString
import me.zhanghai.android.files.filelist.toRelativePathString
import me.zhanghai.android.files.filelist.toUserFriendlyString
import me.zhanghai.android.files.provider.archive.archiver.ArchiveReader
import me.zhanghai.android.files.provider.archive.archiver.SevenZipArchiveReader
import me.zhanghai.android.files.provider.clouddrive.CloudDriveFileSystemProvider
import me.zhanghai.android.files.provider.clouddrive.TianyiBackend
import me.zhanghai.android.files.provider.common.ForeignCopyMove
import me.zhanghai.android.files.provider.gdrive.GoogleDriveFileSystemProvider
import me.zhanghai.android.files.provider.s3.S3FileSystemProvider
import me.zhanghai.android.files.provider.sftp.client.Authority as SftpAuthority
import me.zhanghai.android.files.provider.sftp.client.Client as SftpClient
import me.zhanghai.android.files.provider.sftp.client.ClientException
import me.zhanghai.android.files.provider.sftp.client.FileByteChannel as SftpFileByteChannel
import me.zhanghai.android.files.provider.sftp.client.PasswordAuthentication
import me.zhanghai.android.files.provider.sftp.client.SftpHostKeyChangedException
import me.zhanghai.android.files.provider.sftp.client.SftpHostKeyStore
import me.zhanghai.android.files.provider.sftp.createSftpRootPath
import me.zhanghai.android.files.test.AppProviderRule
import me.zhanghai.android.files.viewer.web.resolveSafeSiblingPath
import net.schmizz.sshj.sftp.RemoteFile
import net.schmizz.sshj.sftp.SFTPException
import net.schmizz.sshj.transport.TransportException
import net.schmizz.sshj.userauth.UserAuthException
import net.schmizz.sshj.userauth.method.AuthKeyboardInteractive
import net.schmizz.sshj.userauth.method.AuthPassword
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.net.URI
import java.nio.ByteBuffer
import java.security.KeyPairGenerator
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
class SecurityAndDataSafetyTest {
    @get:Rule
    val appProviderRule = AppProviderRule()

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun inMemoryHostKeyStore(backing: MutableMap<String, String> = mutableMapOf()): SftpHostKeyStore =
        SftpHostKeyStore(
            getEntry = { backing[it] },
            putEntry = { k, v -> backing[k] = v },
            removeEntry = { backing.remove(it) != null }
        )

    @Test
    fun sftpHostKeyStoreTrustsFirstUseAndBlocksChangedKey() {
        val backing = mutableMapOf<String, String>()
        val store = inMemoryHostKeyStore(backing)

        assertTrue(store.verifyOrTrust("nas.example.com", 22, "ssh-ed25519", "SHA256:AAAA1111"))
        assertEquals(
            "ssh-ed25519 SHA256:AAAA1111",
            store.getTrustedRecord("NAS.EXAMPLE.COM", 22)
        )

        val reloaded = inMemoryHostKeyStore(backing)
        assertTrue(reloaded.verifyOrTrust("nas.example.com", 22, "ssh-ed25519", "SHA256:AAAA1111"))

        try {
            reloaded.verifyOrTrust("nas.example.com", 22, "ssh-ed25519", "SHA256:EVIL9999")
            fail("Expected SftpHostKeyChangedException")
        } catch (e: SftpHostKeyChangedException) {
            assertTrue(e.message.orEmpty().contains("SHA256:AAAA1111"))
            assertTrue(e.message.orEmpty().contains("SHA256:EVIL9999"))
        }

        assertTrue(reloaded.clearHostKey("nas.example.com", 22))
        assertNull(reloaded.getTrustedRecord("nas.example.com", 22))
        assertTrue(reloaded.verifyOrTrust("nas.example.com", 22, "ssh-ed25519", "SHA256:NEW2222"))
    }

    private class RecordingRemoteFile : RemoteFile(null, "", ByteArray(0)) {
        lateinit var written: MutableList<Pair<Long, ByteArray>>

        override fun write(fileOffset: Long, data: ByteArray, off: Int, len: Int) {
            assertTrue("Chunk exceeds 32 KiB: $len", len <= 32 * 1024)
            written += fileOffset to data.copyOfRange(off, off + len)
        }

        override fun close() {}
    }

    @Test
    fun sftpFileByteChannelWritesDirectAndHeapByteBuffersInChunks() {
        val unsafeField = sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe")
            .apply { isAccessible = true }
        val unsafe = unsafeField.get(null) as sun.misc.Unsafe
        val written = mutableListOf<Pair<Long, ByteArray>>()
        val remoteFile = (unsafe.allocateInstance(RecordingRemoteFile::class.java) as RecordingRemoteFile)
            .apply { this.written = written }
        val payload = ByteArray(70_000) { (it % 251).toByte() }
        val directBuffer = ByteBuffer.allocateDirect(payload.size).apply {
            put(payload)
            flip()
        }
        assertFalse(directBuffer.hasArray())

        val heapPayload = byteArrayOf(1, 2, 3, 4, 5)
        val slicedHeap = ByteBuffer.wrap(byteArrayOf(9, 9) + heapPayload).apply {
            position(2)
        }.slice()

        SftpFileByteChannel(remoteFile, isAppend = false).use { channel ->
            assertEquals(payload.size, channel.write(directBuffer))
            assertEquals(payload.size, directBuffer.position())
            assertEquals(heapPayload.size, channel.write(slicedHeap))
            assertEquals(heapPayload.size, slicedHeap.position())
            assertEquals((payload.size + heapPayload.size).toLong(), channel.position())
        }

        val expected = payload + heapPayload
        var expectedOffset = 0L
        val actual = ByteArray(expected.size)
        for ((offset, chunk) in written) {
            assertEquals(expectedOffset, offset)
            chunk.copyInto(actual, destinationOffset = offset.toInt())
            expectedOffset += chunk.size
        }
        assertEquals(expected.size.toLong(), expectedOffset)
        assertTrue(expected.contentEquals(actual))
    }

    @Test
    fun sftpCancellationDoesNotMarkConnectionBrokenOrKillChannel() {
        with(SftpClient) {
            assertFalse(SFTPException(InterruptedException("cancelled")).isConnectionBroken())
            assertFalse(InterruptedIOException("cancelled").isConnectionBroken())
            assertTrue(SocketTimeoutException("read timed out").isConnectionBroken())
            assertTrue(TransportException("broken").isConnectionBroken())
        }

        val unsafeField = sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe")
            .apply { isAccessible = true }
        val unsafe = unsafeField.get(null) as sun.misc.Unsafe
        val remoteFile = unsafe.allocateInstance(InterruptingRemoteFile::class.java) as InterruptingRemoteFile
        var brokenCalls = 0
        var closedCalls = 0
        val channel = SftpFileByteChannel(
            file = remoteFile,
            isAppend = false,
            onConnectionBroken = { brokenCalls++ },
            onClosed = { closedCalls++ }
        )
        try {
            channel.write(ByteBuffer.wrap(byteArrayOf(1, 2, 3)))
            fail("Expected ClosedByInterruptException")
        } catch (_: java.nio.channels.ClosedByInterruptException) {
            // Expected
        }
        assertEquals(0, brokenCalls)
        assertEquals(1, closedCalls)
    }

    private class InterruptingRemoteFile : RemoteFile(null, "", ByteArray(0)) {
        override fun write(fileOffset: Long, data: ByteArray, off: Int, len: Int) {
            throw InterruptedIOException("cancelled")
        }

        override fun close() {}
    }

    @Test
    fun copyPathFormatsAbsoluteAndRelativeForLocalAndSftp() {
        val volumes = listOf("/storage/emulated/0", "/storage/1234-5678")
        assertEquals(
            "Download/a.txt",
            Paths.get("/storage/emulated/0/Download/a.txt").toLinuxRelativePathString(volumes)
        )
        assertEquals(
            "Movies/b.mp4",
            Paths.get("/storage/1234-5678/Movies/b.mp4").toLinuxRelativePathString(volumes)
        )
        assertEquals(
            "/",
            Paths.get("/storage/emulated/0").toLinuxRelativePathString(volumes)
        )
        assertEquals(
            "storage/emulated/00/a.txt",
            Paths.get("/storage/emulated/00/a.txt").toLinuxRelativePathString(volumes)
        )

        val sftpPath = SftpAuthority("1.2.3.4", 22, "root")
            .createSftpRootPath()
            .resolve("home/docs/a.txt")
        assertEquals("sftp://root@1.2.3.4/home/docs/a.txt", sftpPath.toUserFriendlyString())
        assertEquals("/home/docs/a.txt", sftpPath.toRelativePathString())
    }

    @Test
    fun sftpHostKeyStoreWorksWithRealRsaPublicKeys() {
        val store = inMemoryHostKeyStore()
        val keyGen = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }
        val key1 = keyGen.generateKeyPair().public
        val key2 = keyGen.generateKeyPair().public

        assertTrue(store.verifier.verify("[fe80::1]", 22, key1))
        assertEquals(listOf("ssh-rsa"), store.verifier.findExistingAlgorithms("fe80::1", 22))
        assertTrue(store.verifier.verify("fe80::1", 22, key1))

        try {
            store.verifier.verify("[fe80::1]", 22, key2)
            fail("Expected SftpHostKeyChangedException for changed RSA key")
        } catch (_: SftpHostKeyChangedException) {
            // Expected
        }
    }

    @Test
    fun sftpConnectRetryPolicyAndPasswordAuthMethods() {
        var attempts = 0
        val result = SftpClient.connectWithRetry(maxAttempts = 4, backoffMillis = { 0L }) { attempt ->
            attempts = attempt
            when (attempt) {
                1 -> throw SocketTimeoutException("connect timed out")
                2 -> throw TransportException("kex timeout")
                else -> "connected"
            }
        }
        assertEquals("connected", result)
        assertEquals(3, attempts)

        var authAttempts = 0
        try {
            SftpClient.connectWithRetry(maxAttempts = 4, backoffMillis = { 0L }) {
                authAttempts++
                throw UserAuthException("Exhausted available authentication methods")
            }
            fail("Expected ClientException")
        } catch (_: ClientException) {
            assertEquals(1, authAttempts)
        }

        var hostKeyAttempts = 0
        val hostKeyErr = SftpHostKeyChangedException("1.2.3.4", 22, "SHA256:OLD", "SHA256:NEW")
        try {
            SftpClient.connectWithRetry(maxAttempts = 4, backoffMillis = { 0L }) {
                hostKeyAttempts++
                throw TransportException(hostKeyErr)
            }
            fail("Expected ClientException")
        } catch (e: ClientException) {
            assertEquals(1, hostKeyAttempts)
            assertEquals(hostKeyErr, e.cause)
        }

        var interruptAttempts = 0
        try {
            SftpClient.connectWithRetry(maxAttempts = 4, backoffMillis = { 0L }) {
                interruptAttempts++
                throw InterruptedIOException("cancelled")
            }
            fail("Expected ClientException")
        } catch (_: ClientException) {
            assertEquals(1, interruptAttempts)
        }

        val methods = PasswordAuthentication("secret").toAuthMethods()
        assertTrue(methods.any { it is AuthPassword })
        assertTrue(methods.any { it is AuthKeyboardInteractive })
    }

    @Test
    fun foreignCopyMoveTempNamesAreShortAsciiAndTianyiParsesBeijingTime() {
        val tmp = ForeignCopyMove.tempSiblingName("tmp")
        val part = ForeignCopyMove.partFileName("0123456789abcdef")
        assertTrue(tmp.length <= 32)
        assertTrue(part.length <= 32)

        val tianyi = TianyiBackend(OkHttpClient())
        assertEquals(Instant.parse("2026-12-30T13:00:00Z"), tianyi.parseTime("2026-12-30 21:00:00"))
        assertEquals(Instant.parse("2026-12-30T13:00:00Z"), tianyi.parseTime("2026-12-30T21:00:00+0800"))
        assertEquals(Instant.parse("2026-12-30T13:00:00Z"), tianyi.parseTime("2026-12-30T13:00:00Z"))
    }

    @Test
    fun foreignCopyMoveAtomicRemoteSchemesMatchProviderConstants() {
        assertTrue(ForeignCopyMove.isAtomicRemoteOverwriteScheme(CloudDriveFileSystemProvider.SCHEME))
        assertTrue(ForeignCopyMove.isAtomicRemoteOverwriteScheme(S3FileSystemProvider.SCHEME))
        assertTrue(ForeignCopyMove.isAtomicRemoteOverwriteScheme(GoogleDriveFileSystemProvider.SCHEME))
        assertFalse(ForeignCopyMove.isAtomicRemoteOverwriteScheme("file"))
        assertFalse(ForeignCopyMove.isAtomicRemoteOverwriteScheme("smb"))
        assertFalse(ForeignCopyMove.isAtomicRemoteOverwriteScheme("sftp"))
    }

    @Test
    fun sevenZipExtractLimitRespectsLowAndZeroDiskSpace() {
        assertEquals(0L, SevenZipArchiveReader.computeSafeExtractLimitForUsableSpace(0L))
        assertEquals(0L, SevenZipArchiveReader.computeSafeExtractLimitForUsableSpace(-1L))
        assertEquals(
            0L,
            SevenZipArchiveReader.computeSafeExtractLimitForUsableSpace(50L * 1024 * 1024)
        )
        assertEquals(
            0L,
            SevenZipArchiveReader.computeSafeExtractLimitForUsableSpace(SevenZipArchiveReader.DISK_HEADROOM_BYTES)
        )
        assertEquals(
            36L * 1024 * 1024,
            SevenZipArchiveReader.computeSafeExtractLimitForUsableSpace(100L * 1024 * 1024)
        )
        assertEquals(
            SevenZipArchiveReader.MAX_EXTRACT_BYTES,
            SevenZipArchiveReader.computeSafeExtractLimitForUsableSpace(100L * 1024 * 1024 * 1024)
        )
    }

    @Test
    fun foreignCopyMoveFingerprintChangesWithSourceMetadataAndRejectsUnknownVersion() {
        val source = Paths.get("/tmp/video.mp4")
        val attrsV1 = fakeBasicAttributes(size = 2_000_000L, mtimeMs = 1_700_000_000_000L, key = "inode-1")
        val attrsV2 = fakeBasicAttributes(size = 2_000_000L, mtimeMs = 1_700_000_005_000L, key = "inode-1")
        val attrsNoVersion = fakeBasicAttributes(size = 2_000_000L, mtimeMs = 0L, key = null)

        val fp1 = ForeignCopyMove.buildSourceFingerprint(source, attrsV1)
        val fp2 = ForeignCopyMove.buildSourceFingerprint(source, attrsV2)
        val fpUnknown = ForeignCopyMove.buildSourceFingerprint(source, attrsNoVersion)

        assertNotNull(fp1)
        assertNotNull(fp2)
        assertNotEquals(fp1, fp2)
        assertNull("Without mtime or fileKey, resume fingerprint must be null", fpUnknown)
    }

    @Test
    fun webViewerRejectsTraversalAndSymlinkEscape() {
        val fs = InMemoryPathFs(
            regularFiles = setOf("/site/app.js", "/site/sub/style.css", "/etc/secret.json"),
            symlinks = mapOf(
                "/site/leak.json" to "/etc/secret.json",
                "/site/linkdir" to "/etc"
            )
        )
        val basePath = fs.path("/site")

        assertEquals("/site/app.js", resolveSafeSiblingPath(basePath, "/app.js")?.toString())
        assertEquals("/site/sub/style.css", resolveSafeSiblingPath(basePath, "/sub/style.css")?.toString())
        assertNull(resolveSafeSiblingPath(basePath, "/../etc/secret.json"))
        assertNull(resolveSafeSiblingPath(basePath, "/..\\etc\\secret.json"))
        assertNull(resolveSafeSiblingPath(basePath, ""))
        assertNull(
            "Direct symlink escaping base directory must be blocked",
            resolveSafeSiblingPath(basePath, "/leak.json")
        )
        assertNull(
            "Symlink intermediate directory must be blocked",
            resolveSafeSiblingPath(basePath, "/linkdir/secret.json")
        )
    }

    @Test
    fun archiveEntryLimitsEnforceBounds() {
        ArchiveReader.validateArchiveEntryLimits(100, 64, 6_400L)

        try {
            ArchiveReader.validateArchiveEntryLimits(ArchiveReader.MAX_ARCHIVE_ENTRIES + 1, 10, 100L)
            fail("Expected entry count limit failure")
        } catch (_: IOException) {
            // Expected
        }

        try {
            ArchiveReader.validateArchiveEntryLimits(1, ArchiveReader.MAX_ENTRY_PATH_LENGTH + 1, 5000L)
            fail("Expected entry path length limit failure")
        } catch (_: IOException) {
            // Expected
        }

        try {
            ArchiveReader.validateArchiveEntryLimits(100, 100, ArchiveReader.MAX_TOTAL_PATH_CHARS + 1)
            fail("Expected metadata size limit failure")
        } catch (_: IOException) {
            // Expected
        }
    }

    @Test
    fun crashReporterRedactsUrlCredentialsAndSensitiveParams() {
        val sample = """
            Failed request to https://alice:supersecret@dav.example.com/files?X-Amz-Signature=deadbeef&api_key=k12345&token=tok999
            Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.payload.sig
            Cookie: pref=dark; BDUSS=secret_bduss; STOKEN=secret_stoken; auth_token=secret_auth
            Body: {"access_token": "json_access_123", "refresh_token": "json_refresh_456", "password": "json_pwd_789"}
        """.trimIndent()

        val redacted = CrashReporter.redactSecrets(sample)
        assertTrue(!redacted.contains("supersecret"))
        assertTrue(!redacted.contains("deadbeef"))
        assertTrue(!redacted.contains("k12345"))
        assertTrue(!redacted.contains("tok999"))
        assertTrue(!redacted.contains("eyJhbGciOiJIUzI1NiJ9"))
        assertTrue(!redacted.contains("secret_bduss"))
        assertTrue(!redacted.contains("secret_stoken"))
        assertTrue(!redacted.contains("secret_auth"))
        assertTrue(!redacted.contains("json_access_123"))
        assertTrue(!redacted.contains("json_refresh_456"))
        assertTrue(!redacted.contains("json_pwd_789"))
        assertTrue(redacted.contains("[REDACTED]"))
    }

    private fun fakeBasicAttributes(
        size: Long,
        mtimeMs: Long,
        key: Any?,
        isRegular: Boolean = true,
        isDir: Boolean = false,
        isLink: Boolean = false
    ): BasicFileAttributes = object : BasicFileAttributes {
        override fun lastModifiedTime(): FileTime = FileTime.from(Instant.ofEpochMilli(mtimeMs))
        override fun lastAccessTime(): FileTime = FileTime.from(Instant.EPOCH)
        override fun creationTime(): FileTime = FileTime.from(Instant.EPOCH)
        override fun isRegularFile(): Boolean = isRegular
        override fun isDirectory(): Boolean = isDir
        override fun isSymbolicLink(): Boolean = isLink
        override fun isOther(): Boolean = false
        override fun size(): Long = size
        override fun fileKey(): Any? = key
    }

    private inner class InMemoryPathFs(
        private val regularFiles: Set<String>,
        private val symlinks: Map<String, String>
    ) : FileSystem() {
        private val providerImpl = object : FileSystemProvider() {
            override fun getScheme(): String = "mem"
            override fun newFileSystem(uri: URI, env: MutableMap<String, *>): FileSystem = this@InMemoryPathFs
            override fun getFileSystem(uri: URI): FileSystem = this@InMemoryPathFs
            override fun getPath(uri: URI): Path = path(uri.path)
            override fun newByteChannel(p: Path, o: MutableSet<out OpenOption>, vararg a: FileAttribute<*>): SeekableByteChannel =
                throw UnsupportedOperationException()
            override fun newDirectoryStream(dir: Path, filter: DirectoryStream.Filter<in Path>): DirectoryStream<Path> =
                throw UnsupportedOperationException()
            override fun createDirectory(dir: Path, vararg attrs: FileAttribute<*>) =
                throw UnsupportedOperationException()
            override fun delete(path: Path) = throw UnsupportedOperationException()
            override fun copy(source: Path, target: Path, vararg options: CopyOption) =
                throw UnsupportedOperationException()
            override fun move(source: Path, target: Path, vararg options: CopyOption) =
                throw UnsupportedOperationException()
            override fun isSameFile(path: Path, path2: Path): Boolean = path.toString() == path2.toString()
            override fun isHidden(path: Path): Boolean = false
            override fun getFileStore(path: Path): FileStore = throw UnsupportedOperationException()
            override fun checkAccess(path: Path, vararg modes: AccessMode) {}
            override fun <V : FileAttributeView?> getFileAttributeView(
                path: Path,
                type: Class<V>,
                vararg options: LinkOption
            ): V? = null

            @Suppress("UNCHECKED_CAST")
            override fun <A : BasicFileAttributes> readAttributes(
                path: Path,
                type: Class<A>,
                vararg options: LinkOption
            ): A {
                val p = path.toString()
                val noFollow = LinkOption.NOFOLLOW_LINKS in options
                if (p in symlinks) {
                    if (noFollow) {
                        return fakeBasicAttributes(0, 1, p, isRegular = false, isLink = true) as A
                    }
                    val target = symlinks.getValue(p)
                    return fakeBasicAttributes(
                        size = 10,
                        mtimeMs = 1,
                        key = target,
                        isRegular = target in regularFiles,
                        isDir = target !in regularFiles
                    ) as A
                }
                if (p in regularFiles) {
                    return fakeBasicAttributes(10, 1, p, isRegular = true) as A
                }
                if (regularFiles.any { it.startsWith("$p/") } || symlinks.keys.any { it.startsWith("$p/") }) {
                    return fakeBasicAttributes(0, 1, p, isRegular = false, isDir = true) as A
                }
                throw NoSuchFileException(p)
            }

            override fun readAttributes(path: Path, attributes: String, vararg options: LinkOption): MutableMap<String, Any> =
                mutableMapOf()
            override fun setAttribute(path: Path, attribute: String, value: Any, vararg options: LinkOption) {}
        }

        fun path(raw: String): Path = MemPath(raw.trimEnd('/').ifEmpty { "/" })

        override fun provider(): FileSystemProvider = providerImpl
        override fun close() {}
        override fun isOpen(): Boolean = true
        override fun isReadOnly(): Boolean = true
        override fun getSeparator(): String = "/"
        override fun getRootDirectories(): MutableIterable<Path> = mutableListOf(path("/"))
        override fun getFileStores(): MutableIterable<FileStore> = mutableListOf()
        override fun supportedFileAttributeViews(): MutableSet<String> = mutableSetOf("basic")
        override fun getPath(first: String, vararg more: String): Path =
            path((listOf(first) + more).joinToString("/"))
        override fun getPathMatcher(syntaxAndPattern: String): PathMatcher = throw UnsupportedOperationException()
        override fun getUserPrincipalLookupService(): UserPrincipalLookupService = throw UnsupportedOperationException()
        override fun newWatchService(): WatchService = throw UnsupportedOperationException()

        private inner class MemPath(private val value: String) : Path {
            override fun getFileSystem(): FileSystem = this@InMemoryPathFs
            override fun isAbsolute(): Boolean = value.startsWith("/")
            override fun getRoot(): Path = path("/")
            override fun getFileName(): Path? =
                value.substringAfterLast('/', "").takeIf { it.isNotEmpty() }?.let { MemPath(it) }
            override fun getParent(): Path? =
                value.substringBeforeLast('/', "").takeIf { it.isNotEmpty() }?.let { MemPath(it) }
            override fun getNameCount(): Int = value.split('/').count { it.isNotEmpty() }
            override fun getName(index: Int): Path = MemPath(value.split('/').filter { it.isNotEmpty() }[index])
            override fun subpath(beginIndex: Int, endIndex: Int): Path =
                MemPath(value.split('/').filter { it.isNotEmpty() }.subList(beginIndex, endIndex).joinToString("/"))
            override fun startsWith(other: Path): Boolean =
                value == other.toString() || value.startsWith("${other.toString().trimEnd('/')}/")
            override fun startsWith(other: String): Boolean = startsWith(path(other))
            override fun endsWith(other: Path): Boolean = value.endsWith(other.toString())
            override fun endsWith(other: String): Boolean = value.endsWith(other)
            override fun normalize(): Path = this
            override fun resolve(other: Path): Path = resolve(other.toString())
            override fun resolve(other: String): Path =
                if (other.startsWith("/")) path(other) else path("$value/$other")
            override fun resolveSibling(other: Path): Path = throw UnsupportedOperationException()
            override fun resolveSibling(other: String): Path = throw UnsupportedOperationException()
            override fun relativize(other: Path): Path = throw UnsupportedOperationException()
            override fun toUri(): URI = URI.create("mem://$value")
            override fun toAbsolutePath(): Path = this
            override fun toRealPath(vararg options: LinkOption): Path = path(symlinks[value] ?: value)
            override fun toFile(): File = File(value)
            override fun register(watcher: WatchService, events: Array<out WatchEvent.Kind<*>>, vararg modifiers: WatchEvent.Modifier): WatchKey =
                throw UnsupportedOperationException()
            override fun register(watcher: WatchService, vararg events: WatchEvent.Kind<*>): WatchKey =
                throw UnsupportedOperationException()
            override fun iterator(): MutableIterator<Path> = mutableListOf<Path>().iterator()
            override fun compareTo(other: Path): Int = value.compareTo(other.toString())
            override fun toString(): String = value
            override fun equals(other: Any?): Boolean = other is MemPath && value == other.value
            override fun hashCode(): Int = value.hashCode()
        }
    }
}
