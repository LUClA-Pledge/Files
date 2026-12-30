package me.zhanghai.android.files.provider.sftp.client

import android.content.Context
import me.zhanghai.android.files.app.application
import net.schmizz.sshj.common.Buffer
import net.schmizz.sshj.common.KeyType
import net.schmizz.sshj.transport.verification.HostKeyVerifier
import java.io.IOException
import java.security.MessageDigest
import java.security.PublicKey
import java.util.Base64
import java.util.Locale

class SftpHostKeyChangedException(
    val host: String,
    val port: Int,
    val expectedFingerprint: String,
    val actualFingerprint: String
) : IOException(
    "SFTP host key changed for $host:$port! Expected: $expectedFingerprint, Received: $actualFingerprint. " +
        "Reset the trusted host key in SFTP server settings if the server was reinstalled."
)

class SftpHostKeyStore(
    private val getEntry: (String) -> String?,
    private val putEntry: (String, String) -> Unit,
    private val removeEntry: (String) -> Boolean
) {
    val verifier: HostKeyVerifier = object : HostKeyVerifier {
        override fun verify(hostname: String, port: Int, key: PublicKey): Boolean =
            verifyOrTrust(hostname, port, resolveAlgorithm(key), computeSha256Fingerprint(key))

        override fun findExistingAlgorithms(hostname: String, port: Int): List<String> =
            getTrustedRecord(hostname, port)?.substringBefore(' ')?.takeIf { it.isNotEmpty() }
                ?.let(::listOf).orEmpty()
    }

    @Synchronized
    internal fun verifyOrTrust(hostname: String, port: Int, algorithm: String, fingerprint: String): Boolean {
        val hostId = hostKeyId(hostname, port)
        val entry = "$algorithm $fingerprint"
        val existing = getEntry(hostId)
        if (existing == null) {
            putEntry(hostId, entry)
            return true
        }
        if (existing == entry || existing.substringAfter(' ', existing) == fingerprint) {
            if (existing != entry) putEntry(hostId, entry)
            return true
        }
        throw SftpHostKeyChangedException(hostname, port, existing, entry)
    }

    @Synchronized
    fun getTrustedRecord(hostname: String, port: Int): String? = getEntry(hostKeyId(hostname, port))

    @Synchronized
    fun clearHostKey(hostname: String, port: Int): Boolean = removeEntry(hostKeyId(hostname, port))

    companion object {
        private val prefs by lazy {
            application.getSharedPreferences("sftp_known_hosts", Context.MODE_PRIVATE)
        }

        val default: SftpHostKeyStore = SftpHostKeyStore(
            getEntry = { prefs.getString(it, null) },
            putEntry = { k, v -> prefs.edit().putString(k, v).apply() },
            removeEntry = { k ->
                val existed = prefs.contains(k)
                if (existed) prefs.edit().remove(k).apply()
                existed
            }
        )

        internal fun hostKeyId(hostname: String, port: Int): String {
            val h = hostname.trim().lowercase(Locale.ROOT)
            return "${if (h.contains(':') && !h.startsWith('[')) "[$h]" else h}:$port"
        }

        internal fun resolveAlgorithm(key: PublicKey): String =
            runCatching { KeyType.fromKey(key).toString() }.getOrNull()
                ?.takeIf { it.isNotBlank() && it != "unknown" } ?: key.algorithm

        internal fun computeSha256Fingerprint(key: PublicKey): String {
            val wireBytes = runCatching { Buffer.PlainBuffer().putPublicKey(key).compactData }.getOrElse { key.encoded }
            val digest = MessageDigest.getInstance("SHA-256").digest(wireBytes)
            return "SHA256:${Base64.getEncoder().withoutPadding().encodeToString(digest)}"
        }
    }
}
