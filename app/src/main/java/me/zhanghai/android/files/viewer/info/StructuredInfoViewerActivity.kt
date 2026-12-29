/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.viewer.info

import android.net.Uri
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java8.nio.file.Path
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.zhanghai.android.files.R
import me.zhanghai.android.files.app.AppActivity
import me.zhanghai.android.files.app.clipboardManager
import me.zhanghai.android.files.file.asFileSize
import me.zhanghai.android.files.ui.ActionButton
import me.zhanghai.android.files.ui.AppScaffold
import me.zhanghai.android.files.ui.queryDisplayName
import me.zhanghai.android.files.util.copyText
import me.zhanghai.android.files.util.createIntent
import me.zhanghai.android.files.util.extraPath
import me.zhanghai.android.files.util.startActivitySafe
import me.zhanghai.android.files.viewer.common.ViewerInput
import me.zhanghai.android.files.viewer.text.TextEditorActivity
import me.zhanghai.android.files.viewer.text.detectCharset
import me.zhanghai.android.files.viewer.web.MimeParser
import java.io.ByteArrayInputStream
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Clean tap-to-copy Material 3 viewer for structured utility files:
 * BitTorrent (.torrent), vCard (.vcf), iCalendar (.ics), and X.509 certificates (.pem/.crt/.cer/.der).
 */
class StructuredInfoViewerActivity : AppActivity() {
    @Composable
    override fun Content() {
        val path = intent.extraPath
        val uri = intent.data
        if (path == null && uri == null) {
            LaunchedEffect(Unit) { finish() }
            return
        }
        StructuredInfoScreen(path = path, uri = uri, mimeType = intent.type.orEmpty())
    }
}

private enum class InfoFileKind(val isTextBased: Boolean) {
    TORRENT(false),
    VCARD(true),
    ICALENDAR(true),
    CERTIFICATE(true)
}

private data class InfoField(
    val label: String,
    val value: String,
    val monospace: Boolean = false,
    val isWarning: Boolean = false
)

private data class InfoSection(
    val title: String,
    val fields: List<InfoField>,
    val primaryActionLabel: String? = null,
    val primaryActionCopyValue: String? = null
)

@Composable
private fun StructuredInfoScreen(path: Path?, uri: Uri?, mimeType: String) {
    val context = LocalContext.current
    val title by produceState(
        path?.fileName?.toString() ?: uri?.lastPathSegment.orEmpty(),
        context,
        path,
        uri
    ) {
        if (path == null && uri != null) {
            context.queryDisplayName(uri)?.let { value = it }
        }
    }

    val kind = remember(title, mimeType) {
        val lower = title.lowercase()
        when {
            mimeType.contains("bittorrent") || lower.endsWith(".torrent") -> InfoFileKind.TORRENT
            mimeType.contains("vcard") || lower.endsWith(".vcf") -> InfoFileKind.VCARD
            mimeType.contains("calendar") || lower.endsWith(".ics") -> InfoFileKind.ICALENDAR
            else -> InfoFileKind.CERTIFICATE
        }
    }

    var sections by remember(path, uri, kind) { mutableStateOf<List<InfoSection>?>(null) }
    var errorMessage by remember(path, uri) { mutableStateOf<String?>(null) }

    LaunchedEffect(path, uri, kind) {
        sections = null
        errorMessage = null
        try {
            val (bytes, _) = ViewerInput.readBytesLimited(context, path, uri, 8 * 1024 * 1024)
            sections = withContext(Dispatchers.Default) {
                when (kind) {
                    InfoFileKind.TORRENT -> TorrentParser.parse(bytes) { size ->
                        size.asFileSize().formatHumanReadable(context)
                    }
                    InfoFileKind.VCARD -> VCardParser.parse(bytes)
                    InfoFileKind.ICALENDAR -> ICalendarParser.parse(bytes)
                    InfoFileKind.CERTIFICATE -> CertificateParser.parse(bytes)
                }
            }
        } catch (t: Throwable) {
            t.printStackTrace()
            errorMessage = t.message ?: t.toString()
        }
    }

    val fallbackTitleRes = when (kind) {
        InfoFileKind.TORRENT -> R.string.torrent_viewer_title
        InfoFileKind.VCARD -> R.string.vcard_viewer_title
        InfoFileKind.ICALENDAR -> R.string.icalendar_viewer_title
        InfoFileKind.CERTIFICATE -> R.string.certificate_viewer_title
    }

    AppScaffold(
        title = title.ifEmpty { stringResource(fallbackTitleRes) },
        actions = {
            if (path != null && kind.isTextBased) {
                ActionButton(
                    R.drawable.edit_icon,
                    stringResource(R.string.viewer_edit_source)
                ) {
                    val editIntent = TextEditorActivity::class.createIntent().apply {
                        extraPath = path
                    }
                    context.startActivitySafe(editIntent)
                }
            }
        }
    ) { contentPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(contentPadding)
        ) {
            when {
                errorMessage != null -> Text(
                    text = errorMessage!!,
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(24.dp),
                    color = MaterialTheme.colorScheme.error
                )
                sections == null -> CircularProgressIndicator(
                    modifier = Modifier.align(Alignment.Center)
                )
                sections!!.isEmpty() -> Text(
                    text = stringResource(R.string.empty),
                    modifier = Modifier.align(Alignment.Center)
                )
                else -> LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    items(sections!!) { section ->
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            tonalElevation = 1.dp,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(modifier = Modifier.padding(14.dp)) {
                                Text(
                                    text = section.title,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                Spacer(modifier = Modifier.height(8.dp))
                                section.fields.forEachIndexed { idx, field ->
                                    if (idx > 0) {
                                        HorizontalDivider(
                                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)
                                        )
                                    }
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(8.dp))
                                            .clickable { clipboardManager.copyText(field.value, context) }
                                            .padding(vertical = 8.dp, horizontal = 4.dp)
                                    ) {
                                        Text(
                                            text = field.label,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                        Spacer(modifier = Modifier.height(2.dp))
                                        Text(
                                            text = field.value,
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontFamily = if (field.monospace) FontFamily.Monospace else FontFamily.Default,
                                            color = if (field.isWarning) {
                                                MaterialTheme.colorScheme.error
                                            } else {
                                                MaterialTheme.colorScheme.onSurface
                                            }
                                        )
                                    }
                                }
                                if (section.primaryActionLabel != null && section.primaryActionCopyValue != null) {
                                    Spacer(modifier = Modifier.height(8.dp))
                                    Row(modifier = Modifier.fillMaxWidth()) {
                                        FilledTonalButton(
                                            onClick = {
                                                clipboardManager.copyText(section.primaryActionCopyValue, context)
                                            },
                                            modifier = Modifier.fillMaxWidth()
                                        ) {
                                            Text(section.primaryActionLabel)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private object TorrentParser {
    private sealed interface BValue {
        data class BInt(val value: Long) : BValue
        data class BBytes(val bytes: ByteArray) : BValue {
            fun asUtf8(): String = String(bytes, StandardCharsets.UTF_8)
        }
        data class BList(val items: List<BValue>) : BValue
        data class BDict(val entries: Map<String, BValue>, val rawStart: Int, val rawEnd: Int) : BValue
    }

    fun parse(bytes: ByteArray, formatSize: (Long) -> String): List<InfoSection> {
        val decoder = Decoder(bytes)
        val root = decoder.decode() as? BValue.BDict ?: error("Invalid torrent file")
        val info = root.entries["info"] as? BValue.BDict ?: error("Missing info dictionary")

        val infoRaw = bytes.copyOfRange(info.rawStart, info.rawEnd)
        val infoHash = MessageDigest.getInstance("SHA-1").digest(infoRaw)
            .joinToString("") { "%02x".format(it) }

        val name = (info.entries["name.utf-8"] as? BValue.BBytes)?.asUtf8()
            ?: (info.entries["name"] as? BValue.BBytes)?.asUtf8()
            ?: "Unknown"

        val files = ArrayList<Pair<String, Long>>()
        val multiFiles = info.entries["files"] as? BValue.BList
        if (multiFiles != null) {
            for (item in multiFiles.items) {
                val dict = item as? BValue.BDict ?: continue
                val length = (dict.entries["length"] as? BValue.BInt)?.value ?: 0L
                val pathList = (dict.entries["path.utf-8"] as? BValue.BList)
                    ?: (dict.entries["path"] as? BValue.BList)
                    ?: continue
                val relPath = pathList.items.mapNotNull { (it as? BValue.BBytes)?.asUtf8() }
                    .joinToString("/")
                files += relPath to length
            }
        } else {
            val length = (info.entries["length"] as? BValue.BInt)?.value ?: 0L
            files += name to length
        }
        val totalSize = files.sumOf { it.second }
        val pieceLength = (info.entries["piece length"] as? BValue.BInt)?.value ?: 0L
        val isPrivate = (info.entries["private"] as? BValue.BInt)?.value == 1L

        val trackers = LinkedHashSet<String>()
        (root.entries["announce"] as? BValue.BBytes)?.asUtf8()?.takeIf { it.isNotBlank() }?.let { trackers += it }
        (root.entries["announce-list"] as? BValue.BList)?.items?.forEach { tier ->
            (tier as? BValue.BList)?.items?.forEach { url ->
                (url as? BValue.BBytes)?.asUtf8()?.takeIf { it.isNotBlank() }?.let { trackers += it }
            }
        }

        val magnet = buildString {
            append("magnet:?xt=urn:btih:").append(infoHash)
            append("&dn=").append(URLEncoder.encode(name, "UTF-8"))
            trackers.take(6).forEach { tr ->
                append("&tr=").append(URLEncoder.encode(tr, "UTF-8"))
            }
        }

        val overviewFields = ArrayList<InfoField>()
        overviewFields += InfoField("名称 / Name", name)
        overviewFields += InfoField("总大小 / Total Size", "${formatSize(totalSize)} (${files.size} 个文件)")
        overviewFields += InfoField("InfoHash (SHA-1)", infoHash, monospace = true)
        if (pieceLength > 0L) {
            overviewFields += InfoField("分块大小 / Piece Length", formatSize(pieceLength))
        }
        if (isPrivate) {
            overviewFields += InfoField("类型 / Type", "Private Torrent (PT)")
        }
        (root.entries["creation date"] as? BValue.BInt)?.value?.takeIf { it > 0 }?.let { ts ->
            overviewFields += InfoField("创建时间 / Created", formatEpochMillis(ts * 1000L))
        }
        (root.entries["created by"] as? BValue.BBytes)?.asUtf8()?.takeIf { it.isNotBlank() }?.let {
            overviewFields += InfoField("制作工具 / Created By", it)
        }
        (root.entries["comment.utf-8"] as? BValue.BBytes)?.asUtf8()?.takeIf { it.isNotBlank() }
            ?: (root.entries["comment"] as? BValue.BBytes)?.asUtf8()?.takeIf { it.isNotBlank() }
                ?.let { overviewFields += InfoField("备注 / Comment", it) }

        val sections = ArrayList<InfoSection>()
        sections += InfoSection(
            title = "种子信息 · BitTorrent",
            fields = overviewFields,
            primaryActionLabel = "复制磁力链接 (Magnet)",
            primaryActionCopyValue = magnet
        )

        if (trackers.isNotEmpty()) {
            sections += InfoSection(
                title = "Tracker (${trackers.size})",
                fields = trackers.mapIndexed { idx, url -> InfoField("#${idx + 1}", url, monospace = true) }
            )
        }

        val maxShownFiles = 200
        val fileFields = files.take(maxShownFiles).map { (relPath, len) ->
            InfoField(formatSize(len), relPath)
        }.toMutableList()
        if (files.size > maxShownFiles) {
            fileFields += InfoField("...", "还有 ${files.size - maxShownFiles} 个文件未展开")
        }
        sections += InfoSection(
            title = "文件列表 (${files.size})",
            fields = fileFields
        )
        return sections
    }

    private class Decoder(private val data: ByteArray) {
        private var pos = 0

        fun decode(): BValue {
            if (pos >= data.size) error("Unexpected EOF in bencode")
            return when (data[pos].toInt().toChar()) {
                'i' -> decodeInt()
                'l' -> decodeList()
                'd' -> decodeDict()
                in '0'..'9' -> decodeBytes()
                else -> error("Invalid bencode token at $pos")
            }
        }

        private fun decodeInt(): BValue.BInt {
            pos++ // skip 'i'
            val end = indexOf('e'.code.toByte())
            val num = String(data, pos, end - pos, Charsets.US_ASCII).toLong()
            pos = end + 1
            return BValue.BInt(num)
        }

        private fun decodeBytes(): BValue.BBytes {
            val colon = indexOf(':'.code.toByte())
            val len = String(data, pos, colon - pos, Charsets.US_ASCII).toInt()
            pos = colon + 1
            if (len < 0 || pos + len > data.size) error("Invalid byte string length")
            val slice = data.copyOfRange(pos, pos + len)
            pos += len
            return BValue.BBytes(slice)
        }

        private fun decodeList(): BValue.BList {
            pos++ // skip 'l'
            val list = ArrayList<BValue>()
            while (pos < data.size && data[pos] != 'e'.code.toByte()) {
                list += decode()
            }
            pos++ // skip 'e'
            return BValue.BList(list)
        }

        private fun decodeDict(): BValue.BDict {
            val start = pos
            pos++ // skip 'd'
            val map = LinkedHashMap<String, BValue>()
            while (pos < data.size && data[pos] != 'e'.code.toByte()) {
                val key = (decode() as? BValue.BBytes)?.asUtf8() ?: error("Dict key must be string")
                val value = decode()
                map[key] = value
            }
            pos++ // skip 'e'
            return BValue.BDict(map, start, pos)
        }

        private fun indexOf(target: Byte): Int {
            var i = pos
            while (i < data.size) {
                if (data[i] == target) return i
                i++
            }
            error("Malformed bencode stream")
        }
    }
}

private object VCardParser {
    fun parse(bytes: ByteArray): List<InfoSection> {
        val text = unfoldLines(String(bytes, bytes.detectCharset()))
        val sections = ArrayList<InfoSection>()
        var fields: MutableList<InfoField>? = null
        var displayName = ""

        for (line in text.split('\n')) {
            val trimmed = line.trim()
            if (trimmed.equals("BEGIN:VCARD", ignoreCase = true)) {
                fields = ArrayList()
                displayName = ""
                continue
            }
            if (trimmed.equals("END:VCARD", ignoreCase = true)) {
                val current = fields
                if (current != null && current.isNotEmpty()) {
                    val title = displayName.ifBlank { "联系人 #${sections.size + 1}" }
                    sections += InfoSection(title = title, fields = current)
                }
                fields = null
                continue
            }
            val current = fields ?: continue
            val colon = trimmed.indexOf(':')
            if (colon <= 0) continue
            val propPart = trimmed.substring(0, colon)
            val rawValue = trimmed.substring(colon + 1)
            val propSegments = propPart.split(';')
            val propName = propSegments.first().substringAfterLast('.').uppercase()
            val params = propSegments.drop(1).joinToString(";")
            val isQp = params.contains("QUOTED-PRINTABLE", ignoreCase = true)
            val value = if (isQp) {
                String(MimeParser.decodeQuotedPrintable(rawValue), StandardCharsets.UTF_8)
            } else {
                rawValue.replace("\\n", "\n").replace("\\,", ",").replace("\\;", ";")
            }.trim()
            if (value.isEmpty()) continue

            when (propName) {
                "FN" -> {
                    displayName = value
                    current += InfoField("姓名 / Name", value)
                }
                "N" -> {
                    val formatted = value.split(';').filter { it.isNotBlank() }.joinToString(" ")
                    if (displayName.isEmpty()) displayName = formatted
                    if (formatted.isNotEmpty() && current.none { it.label.startsWith("姓名") }) {
                        current += InfoField("姓名 / Name", formatted)
                    }
                }
                "TEL" -> current += InfoField("电话 / Phone", value, monospace = true)
                "EMAIL" -> current += InfoField("邮箱 / Email", value)
                "ORG" -> current += InfoField("组织 / Organization", value.replace(';', ' ').trim())
                "TITLE" -> current += InfoField("职位 / Title", value)
                "ADR" -> current += InfoField("地址 / Address", value.split(';').filter { it.isNotBlank() }.joinToString(", "))
                "URL" -> current += InfoField("网址 / URL", value)
                "BDAY" -> current += InfoField("生日 / Birthday", value)
                "NOTE" -> current += InfoField("备注 / Note", value)
            }
        }
        return sections
    }
}

private object ICalendarParser {
    fun parse(bytes: ByteArray): List<InfoSection> {
        val text = unfoldLines(String(bytes, bytes.detectCharset()))
        val sections = ArrayList<InfoSection>()
        var fields: MutableList<InfoField>? = null
        var blockKind = ""
        var summary = ""

        for (line in text.split('\n')) {
            val trimmed = line.trim()
            if (trimmed.equals("BEGIN:VEVENT", ignoreCase = true) ||
                trimmed.equals("BEGIN:VTODO", ignoreCase = true)
            ) {
                blockKind = trimmed.substringAfter(':').uppercase()
                fields = ArrayList()
                summary = ""
                continue
            }
            if (trimmed.equals("END:VEVENT", ignoreCase = true) ||
                trimmed.equals("END:VTODO", ignoreCase = true)
            ) {
                val current = fields
                if (current != null && current.isNotEmpty()) {
                    val prefix = if (blockKind == "VTODO") "待办" else "日程"
                    val title = summary.ifBlank { "$prefix #${sections.size + 1}" }
                    sections += InfoSection(title = title, fields = current)
                }
                fields = null
                continue
            }
            val current = fields ?: continue
            val colon = trimmed.indexOf(':')
            if (colon <= 0) continue
            val propName = trimmed.substring(0, colon).substringBefore(';').uppercase()
            val value = trimmed.substring(colon + 1)
                .replace("\\n", "\n")
                .replace("\\,", ",")
                .replace("\\;", ";")
                .trim()
            if (value.isEmpty()) continue

            when (propName) {
                "SUMMARY" -> {
                    summary = value
                    current += InfoField("标题 / Summary", value)
                }
                "DTSTART" -> current += InfoField("开始时间 / Start", formatIcsDate(value))
                "DTEND" -> current += InfoField("结束时间 / End", formatIcsDate(value))
                "DUE" -> current += InfoField("截止时间 / Due", formatIcsDate(value))
                "LOCATION" -> current += InfoField("地点 / Location", value)
                "ORGANIZER" -> current += InfoField("组织者 / Organizer", value.removePrefix("mailto:"))
                "STATUS" -> current += InfoField("状态 / Status", value)
                "RRULE" -> current += InfoField("重复规则 / Repeat", value, monospace = true)
                "DESCRIPTION" -> current += InfoField("详情 / Description", value)
            }
        }
        return sections
    }

    private fun formatIcsDate(raw: String): String {
        val clean = raw.trim()
        val formats = listOf(
            "yyyyMMdd'T'HHmmss'Z'" to TimeZone.getTimeZone("UTC"),
            "yyyyMMdd'T'HHmmss" to TimeZone.getDefault(),
            "yyyyMMdd" to TimeZone.getDefault()
        )
        for ((pattern, tz) in formats) {
            val parsed = runCatching {
                SimpleDateFormat(pattern, Locale.US).apply { timeZone = tz }.parse(clean)
            }.getOrNull()
            if (parsed != null) {
                val outPattern = if (pattern == "yyyyMMdd") "yyyy-MM-dd" else "yyyy-MM-dd HH:mm"
                return SimpleDateFormat(outPattern, Locale.getDefault()).format(parsed)
            }
        }
        return clean
    }
}

private object CertificateParser {
    fun parse(bytes: ByteArray): List<InfoSection> {
        val factory = CertificateFactory.getInstance("X.509")
        val certs = factory.generateCertificates(ByteArrayInputStream(bytes))
            .filterIsInstance<X509Certificate>()
        if (certs.isEmpty()) error("No X.509 certificate found")

        val now = Date()
        return certs.mapIndexed { idx, cert ->
            val fields = ArrayList<InfoField>()
            val expired = now.after(cert.notAfter)
            val notYetValid = now.before(cert.notBefore)
            fields += InfoField("主体 / Subject", cert.subjectX500Principal.name)
            fields += InfoField("颁发者 / Issuer", cert.issuerX500Principal.name)
            fields += InfoField(
                "生效时间 / Valid From",
                formatEpochMillis(cert.notBefore.time),
                isWarning = notYetValid
            )
            fields += InfoField(
                "过期时间 / Valid Until",
                formatEpochMillis(cert.notAfter.time) + if (expired) " (已过期)" else "",
                isWarning = expired
            )
            fields += InfoField("序列号 / Serial", cert.serialNumber.toString(16).uppercase(), monospace = true)
            fields += InfoField("公钥算法 / Public Key", cert.publicKey.algorithm)
            fields += InfoField("签名算法 / Signature", cert.sigAlgName)

            val sans = runCatching { cert.subjectAlternativeNames }.getOrNull()
                ?.mapNotNull { entry -> entry.getOrNull(1)?.toString() }
                .orEmpty()
            if (sans.isNotEmpty()) {
                fields += InfoField("备用名称 / SAN", sans.joinToString("\n"), monospace = true)
            }

            val encoded = cert.encoded
            val sha256 = digestHex(encoded, "SHA-256")
            val sha1 = digestHex(encoded, "SHA-1")
            fields += InfoField("SHA-256 指纹", sha256, monospace = true)
            fields += InfoField("SHA-1 指纹", sha1, monospace = true)

            val header = if (certs.size > 1) "X.509 证书 #${idx + 1}" else "X.509 证书"
            InfoSection(title = header, fields = fields)
        }
    }

    private fun digestHex(data: ByteArray, alg: String): String =
        MessageDigest.getInstance(alg).digest(data)
            .joinToString(":") { "%02X".format(it) }
}

private fun unfoldLines(text: String): String =
    text.replace("\r\n", "\n")
        .replace(Regex("\n[ \t]"), "")
        .replace("=\n", "")

private fun formatEpochMillis(millis: Long): String =
    SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(millis))
