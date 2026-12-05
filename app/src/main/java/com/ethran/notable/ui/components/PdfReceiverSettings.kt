package com.ethran.notable.ui.components

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.PersistableBundle
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.ethran.notable.R
import com.ethran.notable.data.datastore.AppSettings
import com.ethran.notable.receiver.PdfReceiver

/** The switch for the PDF receiver and, while it is on, its token and how to reach it. */
@Composable
fun PdfReceiverSettings(
    settings: AppSettings,
    onSettingsChange: ((AppSettings) -> AppSettings) -> Unit,
    token: String?,
    onNewToken: () -> Unit,
) {
    SettingToggleRow(
        label = stringResource(R.string.receive_pdfs),
        value = settings.receivePdfs,
        onToggle = { isChecked -> onSettingsChange { s -> s.copy(receivePdfs = isChecked) } })
    if (!settings.receivePdfs) return

    val context = LocalContext.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            text = stringResource(R.string.receive_pdfs_how),
            style = MaterialTheme.typography.body2,
            color = MaterialTheme.colors.onSurface
        )
        // Framed in black, with the token bold: contrast reads on e-ink, gray and color don't.
        Text(
            text = withBold(pushCommands(token ?: "…"), token),
            fontFamily = FontFamily.Monospace,
            style = MaterialTheme.typography.body2,
            color = MaterialTheme.colors.onSurface,
            modifier = Modifier
                .fillMaxWidth()
                .border(1.dp, MaterialTheme.colors.onSurface)
                .padding(8.dp)
        )
        Text(
            text = stringResource(R.string.receive_pdfs_after),
            style = MaterialTheme.typography.body2,
            color = MaterialTheme.colors.onSurface
        )
        fun copy(label: String, text: String) = copySecret(context, label, text)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            EInkButton(onClick = { token?.let { copy("Notable token", it) } }) {
                Text(stringResource(R.string.copy_token))
            }
            EInkButton(onClick = { token?.let { copy("Notable push commands", pushCommands(it)) } }) {
                Text(stringResource(R.string.copy_commands))
            }
            EInkButton(onClick = onNewToken) { Text(stringResource(R.string.new_token)) }
        }
    }
    SettingsDivider()
}

/**
 * Copies [text], which holds the token, marked sensitive: Android 13+ then hides it in the
 * clipboard preview, and keyboards don't keep it in their history.
 */
private fun copySecret(context: Context, label: String, text: String) {
    val clip = ClipData.newPlainText(label, text).apply {
        // ClipDescription.EXTRA_IS_SENSITIVE (API 33); the same key is honored on older versions.
        description.extras = PersistableBundle().apply {
            putBoolean("android.content.extra.IS_SENSITIVE", true)
        }
    }
    context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(clip)
}

/** [text] with [bold] (if any) in bold wherever it occurs. */
private fun withBold(text: String, bold: String?): AnnotatedString = buildAnnotatedString {
    append(text)
    if (bold.isNullOrEmpty()) return@buildAnnotatedString
    var at = text.indexOf(bold)
    while (at >= 0) {
        addStyle(SpanStyle(fontWeight = FontWeight.Bold), at, at + bold.length)
        at = text.indexOf(bold, at + bold.length)
    }
}

/** What to run on the computer to push `paper.pdf`, with [token] filled in. */
private fun pushCommands(token: String): String {
    val port = PdfReceiver.PORT
    return """
        adb forward tcp:$port tcp:$port && \
        curl -q --noproxy '*' -T paper.pdf -H "Expect:" \
          -H "Authorization: Bearer $token" \
          "http://localhost:$port/pdf?name=paper.pdf"
    """.trimIndent()
}
