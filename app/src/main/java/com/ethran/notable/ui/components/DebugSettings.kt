package com.ethran.notable.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import com.ethran.notable.data.datastore.AppSettings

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
        SettingToggleRow(
            label = "E-ink: undo, erase and page turns in two pictures (off: as in version 3)",
            value = settings.twoPictures,
            onToggle = { isChecked ->
                onSettingsChange { s -> s.copy(twoPictures = isChecked) }
            }
        )
        SettingToggleRow(
            label = "E-ink: the app decides when to refresh (off: BOOX does, from the next start on)",
            value = settings.ownRefreshes,
            onToggle = { isChecked ->
                onSettingsChange { s -> s.copy(ownRefreshes = isChecked) }
            }
        )
        SettingToggleRow(
            label = "E-ink: one flash after scrolling (off: ghosts fade out)",
            value = settings.flashAfterScroll,
            onToggle = { isChecked ->
                onSettingsChange { s -> s.copy(flashAfterScroll = isChecked) }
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
        MemorySettings()
        CrashLogsSettings()
    }
}
