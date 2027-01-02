package com.ethran.notable.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import com.ethran.notable.data.datastore.AppSettings
import com.ethran.notable.editor.utils.DeviceCompat

@Composable
fun DebugSettings(
    settings: AppSettings,
    onSettingsChange: ((AppSettings) -> AppSettings) -> Unit,
    goToWelcome: () -> Unit,
    goToSystemInfo: () -> Unit
) {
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
        if (DeviceCompat.isOnyxDevice) {
            SettingToggleRow(
                label = "Use the Android pen instead of the Onyx pen (slower). Reopen the page to apply.",
                value = settings.androidPenOnBoox,
                onToggle = { isChecked ->
                    onSettingsChange { s -> s.copy(androidPenOnBoox = isChecked) }
                }
            )
        }
        SettingToggleRow(
            label = "Write with a finger (not with the Onyx pen)",
            value = settings.fingerWrites,
            onToggle = { isChecked ->
                onSettingsChange { s -> s.copy(fingerWrites = isChecked) }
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
        MemorySettings()
        CrashLogsSettings()
    }
}
