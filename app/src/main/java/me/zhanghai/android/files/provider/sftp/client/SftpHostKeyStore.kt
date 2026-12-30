package me.zhanghai.android.files.provider.sftp.client

import me.zhanghai.android.files.app.application
import net.schmizz.sshj.common.Buffer
import net.schmizz.sshj.common.KeyType
import net.schmizz.sshj.transport.verification.HostKeyVerifier
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.security.PublicKey
import java.util.Base64
import java.util.Locale
import java.util.Properties

class SftpHostKeyChangedException(
    val host: String,
    val port: Int,
    val expectedFingerprint: String,
    val actualFingerprint: String
) : IOException(
    "SFTP host key changed for $host:$port! " +
        "Expected: $expectedFingerprint, Received: $actualFingerprint. " +
        "Possible MITM attack. If the server was reinstalled, reset the trusted host key in SFTP server settings."
)

class SftpHostKeyStore(
    private val storeFileProvider: () -> File
) {
    private val lock = Any()

    @Volatile
    private var cachedProperties: Properties? = null

    val verifier: HostKeyVerifier = object : HostKeyVerifier {
        override fun verify(hostname: String, port: Int, key: PublicKey): Boolean {
            val algorithm = resolveAlgorithm(key)
            val fingerprint = computeSha256Fingerprint(key)
            return verifyOrTrust(hostname, port, algorithm, fingerprint)
        }

        override fun findExistingAlgorithms(hostname: String, port: Int): List<String> {
            val record = getTrustedRecord(hostname, port) ?: return emptyList()
            val algorithm = record.substringBefore(' ').takeIf { it.isNotEmpty() } ?: return emptyList()
            return listOf(algorithm)
        }
    }

    internal fun verifyOrTrust(
        hostname: String,
        port: Int,
        algorithm: String,
        fingerprint: String
    ): Boolean {
        val hostId = hostKeyId(hostname, port)
        val entry = "$algorithm $fingerprint"
        synchronized(lock) {
            val props = loadLocked()
            val existing = props.getProperty(hostId)
            if (existing == null) {
                props.setProperty(hostId, entry)
                saveLocked(props)
                return true
            }
            val existingFingerprint = existing.substringAfter(' ', existing)
            if (existing == entry || existingFingerprint == fingerprint) {
                if (existing != entry) {
                    props.setProperty(hostId, entry)
                    saveLocked(props)
                }
                return true
            }
            throw SftpHostKeyChangedException(
                host = hostname,
                port = port,
                expectedFingerprint = existing,
                actualFingerprint = entry
            )
        }
    }

    fun getTrustedRecord(hostname: String, port: Int): String? {
        val hostId = hostKeyId(hostname, port)
        synchronized(lock) {
            return loadLocked().getProperty(hostId)
        }
    }

    fun clearHostKey(hostname: String, port: Int): Boolean {
        val hostId = hostKeyId(hostname, port)
        synchronized(lock) {
            val props = loadLocked()
            val removed = props.remove(hostId) != null
            if (removed) {
                saveLocked(props)
            }
            return removed
        }
    }

    private fun loadLocked(): Properties {
        cachedProperties?.let { return it }
        val props = Properties()
        val file = storeFileProvider()
        if (file.isFile) {
            runCatching {
                file.inputStream().use { props.load(it) }
            }
        }
        cachedProperties = props
        return props
    }

    private fun saveLocked(props: Properties) {
        val file = storeFileProvider()
        runCatching {
            file.parentFile?.mkdirs()
            val tempFile = File(file.parentFile, "${file.name}.tmp")
            tempFile.outputStream().use { out ->
                props.store(out, "Trusted SFTP host keys (TOFU)")
            }
            if (!tempFile.renameTo(file)) {
                tempFile.copyTo(file, overwrite = true)
                tempFile.delete()
            }
        }
    }

    companion object {
        val default: SftpHostKeyStore = SftpHostKeyStore {
            File(application.filesDir, "sftp_known_hosts.properties")
        }

        internal fun hostKeyId(hostname: String, port: Int): String =
            "${hostname.trim().lowercase(Locale.ROOT)}:$port"

        internal fun resolveAlgorithm(key: PublicKey): String =
            runCatching { KeyType.fromKey(key).toString() }.getOrNull()
                ?.takeIf { it.isNotBlank() && it != "unknown" }
                ?: key.algorithm

        internal fun computeSha256Fingerprint(key: PublicKey): String {
            val wireBytes = runCatching {
                Buffer.PlainBuffer().putPublicKey(key).compactData
            }.getOrElse { key.encoded }
            val digest = MessageDigest.getInstance("SHA-256").digest(wireBytes)
            val encoded = Base64.getEncoder().withoutPadding().encodeToString(digest)
            return "SHA256:$encoded"
        }
    }
}
