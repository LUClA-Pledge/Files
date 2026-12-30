package me.zhanghai.android.files.app

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Process
import me.zhanghai.android.files.BuildConfig
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.system.exitProcess

object CrashReporter {
    private const val DIR_NAME = "crash_reports"
    private const val PENDING_MARKER_FILE = ".pending"
    private const val MAX_REPORTS = 20

    private val SENSITIVE_HEADER_REGEX = Regex(
        """(?i)\b(cookie|set-cookie|authorization|x-device-sign|x-amz-security-token)\s*[:=]\s*[^\r\n;,]+"""
    )
    private val SENSITIVE_PARAM_REGEX = Regex(
        """(?i)\b(access_token|refresh_token|authorToken|token|password|passwd|pwd|secretAccessKey|secret|api_?key|sig|signature|auth|session|sid|credential|x-amz-signature|x-amz-credential)\s*[:=]\s*["']?[^"'\s&,;\r\n]+"""
    )
    private val BEARER_REGEX = Regex("""(?i)\bBearer\s+[A-Za-z0-9._\-+/=]+""")
    private val URL_CREDENTIALS_REGEX = Regex("""([a-zA-Z][a-zA-Z0-9+.-]*://)([^/\s:@]+):([^/\s@]+)@""")

    @Volatile
    private var installed = false

    fun install(context: Context) {
        if (installed) return
        installed = true
        val appContext = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            var launchedViewer = false
            try {
                val reportFile = writeReport(appContext, thread, throwable, isFatal = true)
                File(reportsDir(appContext), PENDING_MARKER_FILE)
                    .writeText(reportFile.absolutePath, Charsets.UTF_8)
                val intent = CrashReportActivity.createIntent(
                    context = appContext,
                    reportPath = reportFile.absolutePath,
                    fromCrash = true
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                appContext.startActivity(intent)
                launchedViewer = true
            } catch (_: Throwable) {
                // Never throw inside uncaught exception handler.
            }
            if (launchedViewer) {
                Process.killProcess(Process.myPid())
                exitProcess(10)
            } else if (previous != null) {
                previous.uncaughtException(thread, throwable)
            } else {
                Process.killProcess(Process.myPid())
                exitProcess(10)
            }
        }
    }

    fun recordNonFatal(context: Context, tag: String, throwable: Throwable) {
        runCatching {
            writeReport(context.applicationContext, Thread.currentThread(), throwable, isFatal = false, tag = tag)
        }
    }

    fun consumePendingCrashFile(context: Context): File? {
        val marker = File(reportsDir(context), PENDING_MARKER_FILE)
        if (!marker.isFile) return null
        val path = runCatching { marker.readText(Charsets.UTF_8).trim() }.getOrNull().orEmpty()
        runCatching { marker.delete() }
        if (path.isEmpty()) return null
        return File(path).takeIf { it.isFile && it.length() > 0L }
    }

    fun clearPendingCrashMarker(context: Context, reportPath: String) {
        val marker = File(reportsDir(context), PENDING_MARKER_FILE)
        if (!marker.isFile) return
        val pending = runCatching { marker.readText(Charsets.UTF_8).trim() }.getOrNull()
        if (pending == reportPath) {
            runCatching { marker.delete() }
        }
    }

    fun reportsDir(context: Context): File = File(context.filesDir, DIR_NAME).apply { mkdirs() }

    fun listReports(context: Context): List<File> =
        reportsDir(context)
            .listFiles { file -> file.isFile && file.name.endsWith(".txt") }
            ?.sortedByDescending { it.lastModified() }
            .orEmpty()

    fun clearReports(context: Context) {
        reportsDir(context).listFiles()?.forEach { runCatching { it.delete() } }
        context.getExternalFilesDir(DIR_NAME)?.listFiles()?.forEach { runCatching { it.delete() } }
    }

    fun extractSummary(reportText: String): String {
        val lines = reportText.lineSequence()
        val exceptionLine = lines.firstOrNull { it.startsWith("Exception: ") }
            ?.removePrefix("Exception: ")
            ?.trim()
        if (!exceptionLine.isNullOrBlank()) return exceptionLine
        return lines.firstOrNull { it.isNotBlank() }?.trim().orEmpty()
    }

    fun extractSummaryFromFile(file: File): String = runCatching {
        file.bufferedReader(Charsets.UTF_8).use { reader ->
            var firstNonBlank = ""
            repeat(20) {
                val line = reader.readLine() ?: return@use firstNonBlank
                if (line.startsWith("Exception: ")) {
                    val value = line.removePrefix("Exception: ").trim()
                    if (value.isNotEmpty()) return@use value
                }
                if (firstNonBlank.isEmpty() && line.isNotBlank()) {
                    firstNonBlank = line.trim()
                }
            }
            firstNonBlank
        }
    }.getOrDefault(file.name).ifEmpty { file.name }

    private fun writeReport(
        context: Context,
        thread: Thread,
        throwable: Throwable,
        isFatal: Boolean,
        tag: String? = null
    ): File {
        val now = Date()
        val fileStamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(now)
        val displayTime = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS Z", Locale.US).format(now)
        val prefix = if (isFatal) "crash" else "error"
        val fileName = "${prefix}_${fileStamp}.txt"

        val sw = StringWriter()
        throwable.printStackTrace(PrintWriter(sw))
        val rootCause = generateSequence(throwable) { it.cause }.last()
        val exceptionSummary = "${rootCause.javaClass.name}: ${rootCause.message.orEmpty()}"

        val rawReport = buildString {
            appendLine("=== Files Crash Report ===")
            appendLine("Time: $displayTime")
            appendLine("Type: ${if (isFatal) "Fatal Uncaught Exception" else "Non-Fatal ($tag)"}")
            appendLine("App: ${BuildConfig.APPLICATION_ID} v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
            appendLine("Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.SUPPORTED_ABIS.joinToString()})")
            appendLine("Thread: ${thread.name} (id=${thread.id})")
            appendLine("Exception: $exceptionSummary")
            appendLine()
            appendLine("--- Stack Trace ---")
            append(sw.toString())
        }
        val report = redactSecrets(rawReport)

        val dir = reportsDir(context)
        val file = File(dir, fileName)
        file.writeText(report, Charsets.UTF_8)
        trimOldReports(dir)

        // Best-effort mirror to external app-specific directory for easy retrieval if app cannot open.
        runCatching {
            val extDir = context.getExternalFilesDir(DIR_NAME)
            if (extDir != null) {
                extDir.mkdirs()
                File(extDir, fileName).writeText(report, Charsets.UTF_8)
                trimOldReports(extDir)
            }
        }
        return file
    }

    private fun trimOldReports(dir: File) {
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".txt") }
            ?.sortedByDescending { it.lastModified() }
            ?: return
        if (files.size > MAX_REPORTS) {
            files.drop(MAX_REPORTS).forEach { runCatching { it.delete() } }
        }
    }

    internal fun redactSecrets(text: String): String = text
        .replace(URL_CREDENTIALS_REGEX, "$1[REDACTED]:[REDACTED]@")
        .replace(BEARER_REGEX, "Bearer [REDACTED]")
        .replace(SENSITIVE_HEADER_REGEX) { "${it.groupValues[1]}=[REDACTED]" }
        .replace(SENSITIVE_PARAM_REGEX) { "${it.groupValues[1]}=[REDACTED]" }
}
