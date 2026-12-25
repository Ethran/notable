package com.ethran.notable.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.ethran.notable.data.datastore.AppSettings
import com.ethran.notable.ui.dialogs.ShowSimpleConfirmationDialog

@Composable
fun DebugSettings(
    settings: AppSettings,
    onSettingsChange: ((AppSettings) -> AppSettings) -> Unit,
    goToWelcome: () -> Unit,
    goToSystemInfo: () -> Unit,
    onDowngradeDatabase: () -> Unit = {},
) {
    var confirmDowngrade by remember { mutableStateOf(false) }
    if (confirmDowngrade) {
        ShowSimpleConfirmationDialog(
            title = "Downgrade the database to version 38?",
            message = "For going back to an app version from before sheet layouts. Every sheet " +
                "becomes one page per sheet, and the app closes. Install the older version before " +
                "opening it again: this one would migrate the database up again.",
            onConfirm = {
                confirmDowngrade = false
                onDowngradeDatabase()
            },
            onCancel = { confirmDowngrade = false },
            confirmButtonText = "Downgrade",
        )
    }
    Column {
        SettingToggleRow(
            label = "Show welcome screen",
            value = settings.showWelcome,
            onToggle = { isChecked ->
                onSettingsChange { s -> s.copy(showWelcome = isChecked) }
            }
        )
        SettingToggleRow(
            label = "Show System Information",
            value = false,
            onToggle = {
                goToSystemInfo()
            }
        )
        SettingToggleRow(
            label = "Debug Mode (show changed area)",
            value = settings.debugMode,
            onToggle = { isChecked ->
                onSettingsChange { s -> s.copy(debugMode = isChecked) }
            }
        )
        SettingToggleRow(
            label = "Use openGL rendering for eraser.",
            value = settings.openGLRendering,
            onToggle = { isChecked ->
                onSettingsChange { s -> s.copy(openGLRendering = isChecked) }
            }
        )
        SettingToggleRow(
            label = "Use MuPdf as a renderer for pdfs.",
            value = settings.muPdfRendering,
            onToggle = { isChecked ->
                onSettingsChange { s -> s.copy(muPdfRendering = isChecked) }
            }
        )
        SettingToggleRow(
            label = "Allow destructive migrations",
            value = settings.destructiveMigrations,
            onToggle = { isChecked ->
                onSettingsChange { s -> s.copy(destructiveMigrations = isChecked) }
            }
        )
        EInkButton(onClick = { confirmDowngrade = true }, modifier = Modifier.padding(vertical = 8.dp)) {
            Text("Downgrade database to version 38")
        }
        MemorySettings()
        CrashLogsSettings()
    }
}
