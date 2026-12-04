package com.ethran.notable.ui.components

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.PersistableBundle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.ethran.notable.R
import com.ethran.notable.data.datastore.AppSettings
import com.ethran.notable.receiver.DirectCredentials
import com.ethran.notable.receiver.DirectGroup
import com.ethran.notable.receiver.DirectState
import com.ethran.notable.receiver.PdfReceiver

/** What the settings show about the Wi-Fi Direct network. */
data class DirectSettingsState(
    val state: DirectState = DirectState.Off,
    val credentials: DirectCredentials? = null,
    /** The addresses the receiver listens on. */
    val listeningOn: Set<String> = emptySet(),
)

/** The switch for the PDF receiver and, while it is on, its token and how to reach it. */
@Composable
fun PdfReceiverSettings(
    settings: AppSettings,
    onSettingsChange: ((AppSettings) -> AppSettings) -> Unit,
    token: String?,
    onNewToken: () -> Unit,
    direct: DirectSettingsState = DirectSettingsState(),
    onNewDirectPassword: () -> Unit = {},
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
    DirectSettings(settings, onSettingsChange, token, direct, onNewDirectPassword)
    SettingsDivider()
}

/** The experimental Wi-Fi Direct switch and, while it is on, the network and how to join it. */
@Composable
private fun DirectSettings(
    settings: AppSettings,
    onSettingsChange: ((AppSettings) -> AppSettings) -> Unit,
    token: String?,
    direct: DirectSettingsState,
    onNewPassword: () -> Unit,
) {
    if (!DirectGroup.isSupported) {
        Text(
            text = stringResource(R.string.direct_needs_android_13),
            style = MaterialTheme.typography.body2,
            color = MaterialTheme.colors.onSurface,
            modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp)
        )
        return
    }
    val context = LocalContext.current
    var denied by remember { mutableStateOf(false) }
    val askPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        denied = !granted
        if (granted) onSettingsChange { s -> s.copy(receiveOverDirect = true) }
    }
    SettingToggleRow(
        label = stringResource(R.string.receive_over_direct),
        value = settings.receiveOverDirect,
        onToggle = { on ->
            val allowed = ContextCompat.checkSelfPermission(context, DirectGroup.PERMISSION) ==
                    PackageManager.PERMISSION_GRANTED
            if (on && !allowed) askPermission.launch(DirectGroup.PERMISSION)
            else {
                denied = false
                onSettingsChange { s -> s.copy(receiveOverDirect = on) }
            }
        })
    if (denied) Text(
        text = stringResource(R.string.direct_needs_permission),
        style = MaterialTheme.typography.body2,
        color = MaterialTheme.colors.onSurface,
        modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp)
    )
    if (!settings.receiveOverDirect) return

    val state = direct.state
    val name = direct.credentials?.name.orEmpty()
    // Hidden until asked for: the password lets anyone who sees it join.
    var shown by remember { mutableStateOf(false) }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            text = when (state) {
                DirectState.Off, DirectState.Starting -> stringResource(R.string.direct_starting)
                DirectState.NeedsPermission -> stringResource(R.string.direct_needs_permission)
                DirectState.WifiOff -> stringResource(R.string.direct_wifi_off)
                is DirectState.Up ->
                    if (state.address in direct.listeningOn) stringResource(R.string.direct_up, name, state.address)
                    else stringResource(R.string.direct_network_up, name)
                is DirectState.Failed -> state.reason
            },
            style = MaterialTheme.typography.body2,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colors.onSurface
        )
        Text(
            text = stringResource(R.string.direct_how),
            style = MaterialTheme.typography.body2,
            color = MaterialTheme.colors.onSurface
        )
        Text(
            text = stringResource(R.string.direct_trust),
            style = MaterialTheme.typography.body2,
            color = MaterialTheme.colors.onSurface
        )
        if (!shown) {
            EInkButton(onClick = { shown = true }) { Text(stringResource(R.string.show_network_details)) }
        } else {
            val address = (state as? DirectState.Up)?.address ?: DEFAULT_DIRECT_ADDRESS
            val commands = directCommands(direct.credentials, token ?: "…", address)
            Text(
                text = withBold(commands, direct.credentials?.passphrase),
                fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.body2,
                color = MaterialTheme.colors.onSurface,
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, MaterialTheme.colors.onSurface)
                    .padding(8.dp)
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                EInkButton(onClick = { copySecret(context, "Notable Wi-Fi Direct commands", commands) }) {
                    Text(stringResource(R.string.copy_commands))
                }
                EInkButton(onClick = onNewPassword) { Text(stringResource(R.string.new_network_password)) }
            }
        }
    }
}

/**
 * Copies [text], which holds the token or the Wi-Fi password, marked sensitive: Android 13+ then
 * hides it in the clipboard preview and keyboards don't keep it in their history.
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

// What Android gives the group owner; the status shows the live one once the network is up.
private const val DEFAULT_DIRECT_ADDRESS = "192.168.49.1"

/** What to run on a Linux computer to join the network and push `paper.pdf`. */
private fun directCommands(credentials: DirectCredentials?, token: String, address: String): String {
    // Not runnable until the network has a name and password.
    if (credentials == null) return "…"
    val port = PdfReceiver.PORT
    val d = '$'
    // Inputs checked first; then an existing notable-direct profile is updated in place, or one is
    // made. Nothing is deleted, and each step runs only if the one before worked.
    return """
        : "${d}{IFACE:?set IFACE=<your second Wi-Fi interface>}" && ip link show "${d}IFACE" >/dev/null && \
        S=(802-11-wireless.ssid ${credentials.name} wifi-sec.key-mgmt wpa-psk \
          wifi-sec.psk ${credentials.passphrase} ipv4.never-default yes ipv6.method disabled \
          connection.zone block connection.permissions "user:${d}USER") && \
        { nmcli con modify notable-direct connection.interface-name "${d}IFACE" "${d}{S[@]}" 2>/dev/null || \
          nmcli con add type wifi ifname "${d}IFACE" con-name notable-direct "${d}{S[@]}"; } && \
        nmcli con up notable-direct && \
        curl -q --noproxy '*' --interface "if!${d}IFACE" -T paper.pdf -H "Expect:" \
          -H "Authorization: Bearer $token" \
          "http://$address:$port/pdf?name=paper.pdf"
    """.trimIndent()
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
