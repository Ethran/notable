package com.ethran.notable.data.datastore

import com.ethran.notable.editor.ui.toolbar.model.ToolbarLayout
import com.ethran.notable.editor.ui.toolbar.model.ToolbarPen
import com.ethran.notable.editor.utils.Pen
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AppSettingsToolbarLayoutTest {

    // Same configuration as KvProxy's Json instance.
    private val json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
    }

    @Test
    fun `settings persisted before the field decode with a null layout and default pens`() {
        val decoded = json.decodeFromString(AppSettings.serializer(), """{"version":1}""")
        assertNull(decoded.toolbarLayout)
        assertEquals(ToolbarPen.DEFAULT_PENS, decoded.toolbarPens)
    }

    @Test
    fun `default Fountain button draws rounded ink at width five`() {
        val fountain = ToolbarPen.DEFAULT_PENS.single { it.id == "fountain" }
        assertEquals(Pen.FOUNTAIN_ROUNDED, fountain.pen)
        assertEquals(5f, fountain.size, 0f)
    }

    @Test
    fun `upgrading legacy Fountain presets preserves toolbar placement and settings`() {
        val legacy = ToolbarPen("custom", Pen.FOUNTAIN, 0xFFFF0000.toInt(), 7f,
            sizeOptions = listOf(5f, 7f, 8f))
        val ballpoint = ToolbarPen.DEFAULT_PENS.first()
        val settings = AppSettings(
            version = 1,
            toolbarLayout = ToolbarLayout(listOf(legacy.layoutEntry), listOf("MENU")),
            toolbarPens = listOf(ballpoint, legacy),
        )
        val persisted = json.decodeFromString(
            AppSettings.serializer(),
            json.encodeToString(AppSettings.serializer(), settings),
        )
        val previous = GlobalAppSettings.current
        try {
            GlobalAppSettings.update(persisted)
            val current = GlobalAppSettings.current
            assertEquals(
                settings.copy(toolbarPens = listOf(ballpoint, legacy.copy(pen = Pen.FOUNTAIN_ROUNDED))),
                current,
            )
            GlobalAppSettings.update(current)
            assertEquals(current, GlobalAppSettings.current)
        } finally {
            GlobalAppSettings.update(previous)
        }
    }

    @Test
    fun `toolbarPens round-trip through AppSettings serialization`() {
        val settings = AppSettings(
            version = 1,
            toolbarPens = ToolbarPen.DEFAULT_PENS + ToolbarPen(
                id = "a1b2c3d4",
                pen = com.ethran.notable.editor.utils.Pen.FOUNTAIN,
                color = android.graphics.Color.MAGENTA,
                size = 7f,
            ),
        )
        val decoded = json.decodeFromString(
            AppSettings.serializer(),
            json.encodeToString(AppSettings.serializer(), settings),
        )
        assertEquals(settings.toolbarPens, decoded.toolbarPens)
    }

    @Test
    fun `toolbarLayout round-trips through AppSettings serialization`() {
        val settings = AppSettings(
            version = 1,
            toolbarLayout = ToolbarLayout(
                scrollable = listOf("PEN:ball", "DIVIDER", "ERASER"),
                pinned = listOf("UNDO", "MENU"),
            ),
        )
        val decoded = json.decodeFromString(
            AppSettings.serializer(),
            json.encodeToString(AppSettings.serializer(), settings),
        )
        assertEquals(settings.toolbarLayout, decoded.toolbarLayout)
    }
}
