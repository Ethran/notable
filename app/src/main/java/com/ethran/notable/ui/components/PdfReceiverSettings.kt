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
import com.ethran.notable.receiver.DEFAULT_DIRECT_ADDRESS
import com.ethran.notable.receiver.DirectFailure
import com.ethran.notable.receiver.DirectGroup
import com.ethran.notable.receiver.DirectState
import com.ethran.notable.receiver.directPushCommands
import com.ethran.notable.receiver.usbPushCommands
import com.ethran.notable.ui.viewmodels.ReceiverUiState

data class ReceiverSettingsCallbacks(
    val onNewToken: () -> Unit = {},
    val onNewDirectPassword: () -> Unit = {},
)

/** The switch for the PDF receiver and, while it is on, how to reach it over USB and Wi-Fi Direct. */
@Composable
fun PdfReceiverSettings(
    settings: AppSettings,
    onSettingsChange: ((AppSettings) -> AppSettings) -> Unit,
    receiver: ReceiverUiState,
    callbacks: ReceiverSettingsCallbacks,
) {
    Column {
        UsbSettings(settings, onSettingsChange, receiver.token, callbacks.onNewToken)
        if (!settings.receivePdfs) return@Column
        DirectSettings(settings, onSettingsChange, receiver, callbacks.onNewDirectPassword)
        SettingsDivider()
    }
}

/** The receiver's switch and, while it is on, its token and how to reach it over USB. */
@Composable
private fun UsbSettings(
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
            text = withBold(usbPushCommands(token ?: "…"), token),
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
            EInkButton(onClick = { token?.let { copy("Notable push commands", usbPushCommands(it)) } }) {
                Text(stringResource(R.string.copy_commands))
            }
            EInkButton(onClick = onNewToken) { Text(stringResource(R.string.new_token)) }
        }
    }
}

/** The experimental Wi-Fi Direct switch and, while it is on, the network and how to join it. */
@Composable
private fun DirectSettings(
    settings: AppSettings,
    onSettingsChange: ((AppSettings) -> AppSettings) -> Unit,
    receiver: ReceiverUiState,
    onNewPassword: () -> Unit,
) {
    Column {
        if (!DirectGroup.isSupported) {
            Text(
                text = stringResource(R.string.direct_needs_android_13),
                style = MaterialTheme.typography.body2,
                color = MaterialTheme.colors.onSurface,
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp)
            )
            return@Column
        }
        DirectSwitch(settings, onSettingsChange)
        if (settings.receiveOverDirect) DirectNetwork(receiver, onNewPassword)
    }
}

/** The Wi-Fi Direct switch, which asks for the permission it needs first. */
@Composable
private fun DirectSwitch(settings: AppSettings, onSettingsChange: ((AppSettings) -> AppSettings) -> Unit) {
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
}

/** Our network's state, and its name, password and commands, shown when asked for. */
@Composable
private fun DirectNetwork(receiver: ReceiverUiState, onNewPassword: () -> Unit) {
    val context = LocalContext.current
    val state = receiver.direct
    val credentials = receiver.directCredentials
    val name = credentials?.name.orEmpty()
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
                is DirectState.Up -> stringResource(R.string.direct_network_up, name)
                is DirectState.Receiving -> stringResource(R.string.direct_up, name, state.address)
                is DirectState.Failed -> failureText(state.failure)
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
            val address = when (state) {
                is DirectState.Up -> state.address
                is DirectState.Receiving -> state.address
                else -> DEFAULT_DIRECT_ADDRESS
            }
            val token = receiver.token
            val commands = directPushCommands(credentials, token ?: "…", address)
            Text(
                text = withBold(commands, credentials?.passphrase),
                fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.body2,
                color = MaterialTheme.colors.onSurface,
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, MaterialTheme.colors.onSurface)
                    .padding(8.dp)
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                // Not before the token and the network are loaded: the commands would hold "…".
                EInkButton(onClick = {
                    if (token != null && credentials != null) copySecret(context, "Notable Wi-Fi Direct commands", commands)
                }) {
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

/** Why Wi-Fi Direct doesn't work, in the user's language. */
@Composable
private fun failureText(failure: DirectFailure): String = when (failure) {
    DirectFailure.NoDirect -> stringResource(R.string.direct_failed_no_direct)
    DirectFailure.ForeignGroup -> stringResource(R.string.direct_failed_foreign_group)
    is DirectFailure.CannotStart -> stringResource(R.string.direct_failed_start, failure.error.name.lowercase())
    DirectFailure.CannotListen -> stringResource(R.string.direct_failed_listen)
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
