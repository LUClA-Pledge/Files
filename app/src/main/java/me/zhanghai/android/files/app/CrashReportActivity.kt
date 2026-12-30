package me.zhanghai.android.files.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import me.zhanghai.android.files.R
import java.io.File

/**
 * Isolated crash report viewer running in the `:crash` process so it never depends on main-process
 * initialization or state and cannot crash-loop.
 */
class CrashReportActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val reportPath = intent.getStringExtra(EXTRA_REPORT_PATH).orEmpty()
        val fromCrash = intent.getBooleanExtra(EXTRA_FROM_CRASH, false)
        if (reportPath.isNotEmpty()) {
            CrashReporter.clearPendingCrashMarker(this, reportPath)
        }
        val reportFile = reportPath.takeIf { it.isNotEmpty() }?.let(::File)
        val reportText = runCatching {
            reportFile?.takeIf { it.isFile }?.readText(Charsets.UTF_8)
        }.getOrNull().orEmpty().ifBlank { getString(R.string.crash_report_empty) }
        val fileName = reportFile?.name.orEmpty()

        setContent {
            MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                CrashReportScreen(
                    fileName = fileName,
                    reportText = reportText,
                    fromCrash = fromCrash,
                    onCopy = {
                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        cm?.setPrimaryClip(ClipData.newPlainText("Crash Report", reportText))
                        Toast.makeText(this, R.string.crash_report_copied, Toast.LENGTH_SHORT).show()
                    },
                    onShare = {
                        val shareIntent = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_SUBJECT, fileName.ifBlank { "Crash Report" })
                            putExtra(Intent.EXTRA_TEXT, reportText)
                        }
                        runCatching {
                            startActivity(Intent.createChooser(shareIntent, getString(R.string.crash_report_share)))
                        }
                    },
                    onPrimaryExit = {
                        if (fromCrash) {
                            packageManager.getLaunchIntentForPackage(packageName)?.let { launch ->
                                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                                startActivity(launch)
                            }
                        }
                        finish()
                    }
                )
            }
        }
    }

    companion object {
        private const val EXTRA_REPORT_PATH = "report_path"
        private const val EXTRA_FROM_CRASH = "from_crash"

        fun createIntent(context: Context, reportPath: String, fromCrash: Boolean): Intent =
            Intent(context, CrashReportActivity::class.java)
                .putExtra(EXTRA_REPORT_PATH, reportPath)
                .putExtra(EXTRA_FROM_CRASH, fromCrash)
    }
}

@Composable
private fun CrashReportScreen(
    fileName: String,
    reportText: String,
    fromCrash: Boolean,
    onCopy: () -> Unit,
    onShare: () -> Unit,
    onPrimaryExit: () -> Unit
) {
    val summary = remember(reportText) { CrashReporter.extractSummary(reportText) }
    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        stringResource(
                            if (fromCrash) R.string.crash_report_title_crashed else R.string.crash_report_title
                        )
                    )
                }
            )
        },
        bottomBar = {
            Surface(tonalElevation = 3.dp) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(onClick = onCopy, modifier = Modifier.weight(1f)) {
                        Text(stringResource(R.string.crash_report_copy))
                    }
                    OutlinedButton(onClick = onShare, modifier = Modifier.weight(1f)) {
                        Text(stringResource(R.string.crash_report_share))
                    }
                    Button(onClick = onPrimaryExit, modifier = Modifier.weight(1f)) {
                        Text(
                            stringResource(
                                if (fromCrash) R.string.crash_report_restart else android.R.string.ok
                            )
                        )
                    }
                }
            }
        }
    ) { contentPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(contentPadding)
                .padding(horizontal = 16.dp)
        ) {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Text(
                        text = summary,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onErrorContainer
                    )
                    if (fileName.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = fileName,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.8f)
                        )
                    }
                }
            }
            Spacer(modifier = Modifier.height(12.dp))
            Surface(
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(bottom = 12.dp)
            ) {
                SelectionContainer {
                    Text(
                        text = reportText,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.5.sp,
                        lineHeight = 16.sp,
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .horizontalScroll(rememberScrollState())
                            .padding(12.dp)
                    )
                }
            }
        }
    }
}
