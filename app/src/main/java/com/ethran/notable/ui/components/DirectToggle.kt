package com.ethran.notable.ui.components

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.ethran.notable.data.datastore.AppSettings
import com.ethran.notable.receiver.DirectGroup

/**
 * Turns receiving over Wi-Fi Direct on and off. [toggle] asks for Nearby devices first when it is
 * missing; [askPermission] asks again. [denied]: the last time it was asked, the user refused.
 */
class DirectToggle(
    val denied: Boolean,
    val toggle: (Boolean) -> Unit,
    val askPermission: () -> Unit,
)

/**
 * A [DirectToggle] for [settings]. [onPermissionGranted] runs on a grant while it is already on,
 * [onDenied] on every refusal.
 */
@Composable
fun rememberDirectToggle(
    settings: AppSettings,
    onSettingsChange: ((AppSettings) -> AppSettings) -> Unit,
    onPermissionGranted: () -> Unit = {},
    onDenied: () -> Unit = {},
): DirectToggle {
    val context = LocalContext.current
    var denied by remember { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        denied = !granted
        if (!granted) onDenied()
        if (granted && settings.receivePdfs) {
            if (settings.receiveOverDirect) onPermissionGranted()
            else onSettingsChange { it.copy(receiveOverDirect = true) }
        }
    }
    val askPermission = { launcher.launch(DirectGroup.PERMISSION) }
    return DirectToggle(
        denied = denied,
        toggle = { on ->
            if (on && !DirectGroup.isPermitted(context)) askPermission()
            else {
                denied = false
                onSettingsChange { it.copy(receiveOverDirect = on) }
            }
        },
        askPermission = askPermission,
    )
}
