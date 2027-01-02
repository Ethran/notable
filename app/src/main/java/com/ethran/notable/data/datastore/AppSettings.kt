package com.ethran.notable.data.datastore

import androidx.annotation.VisibleForTesting
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import com.ethran.notable.data.model.FitMode
import com.ethran.notable.data.model.PageFormat
import com.ethran.notable.editor.ui.toolbar.model.ToolbarLayout
import com.ethran.notable.editor.ui.toolbar.model.ToolbarPen
import com.ethran.notable.navigation.LinkFormat
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable


// Define the target page size (A4 in points: 595 x 842)
const val A4_WIDTH = 595
const val A4_HEIGHT = 842
const val BUTTON_SIZE = 37


object GlobalAppSettings {
    private val _current = mutableStateOf(AppSettings(version = 1))
    val current: AppSettings
        get() = _current.value

    // Updates made before the stored value is published; replayed on top of it. Null once loaded.
    private var pending: MutableList<(AppSettings) -> AppSettings>? = mutableListOf()

    private val _loaded = mutableStateOf(false)

    /** Whether [current] holds the saved settings yet; until then it holds the defaults. */
    val loaded: Boolean
        get() = _loaded.value

    /**
     * Atomically applies [transform] to the latest settings; any thread, but not inside a Compose
     * snapshot. Memory only: app code changes settings through `KvProxy.updateAppSettings`, which
     * also saves.
     */
    @Synchronized
    fun updateInMemory(transform: (AppSettings) -> AppSettings) {
        pending?.add(transform)
        // Own snapshot: writing from a background thread can race the recomposer.
        Snapshot.withMutableSnapshot {
            _current.value = transform(_current.value)
        }
    }

    /** Starts a test from default settings, as if they were [loaded] or not yet. */
    @VisibleForTesting
    @Synchronized
    internal fun resetForTest(loaded: Boolean = true) {
        pending = if (loaded) null else mutableListOf()
        Snapshot.withMutableSnapshot {
            _current.value = AppSettings(version = 1)
            _loaded.value = loaded
        }
    }

    /** Publishes [stored] with the updates recorded so far applied on top. */
    @Synchronized
    fun publishLoaded(stored: AppSettings) {
        val replay = pending.orEmpty()
        pending = null
        Snapshot.withMutableSnapshot {
            _current.value = replay.fold(stored) { settings, transform -> transform(settings) }
            _loaded.value = true
        }
    }
}

@Serializable
data class AppSettings(
    // General
    val version: Int,
    val monitorBgFiles: Boolean = false,
    val defaultNativeTemplate: String = "blank",
    val defaultPageFormat: PageFormat = PageFormat.INFINITE,
    /** How a page with a sheet opens on this device, held upright and sideways. */
    val fitPortrait: FitMode = FitMode.REAL,
    val fitLandscape: FitMode = FitMode.REAL,
    /** Whether the pen writes, and the page shows, beside a page's sheet too, not only on it. */
    val writeBesideSheet: Boolean = false,
    /** Experimental: whether a notebook whose pages all have a sheet shows as one vertical strip, to read only so far. */
    val verticalNotebooks: Boolean = false,
    val quickNavPages: List<String> = listOf(),
    val scribbleToEraseEnabled: Boolean = false,
    val toolbarPosition: Position = Position.Top,
    val scrollIndicatorStyle: ScrollIndicatorStyle = ScrollIndicatorStyle.Handle,
    /** Whether a pinch zooms (live). Off, two fingers only pan. Named for its earlier meaning. */
    val continuousZoom: Boolean = false,
    val continuousStrokeSlider: Boolean = false,
    val paginatePdf: Boolean = true,
    val visualizePdfPagination: Boolean = false,
    // null → ToolbarLayout.DEFAULT. Sanitize with ToolbarLayout.validated() when reading:
    // persisted layouts may predate elements or omit the mandatory MENU entry.
    val toolbarLayout: ToolbarLayout? = null,
    // User-created pen instances; layouts reference them as "PEN:<id>". The preset is the
    // single source of truth for a pen's color/size — StrokeMenu edits write back here.
    val toolbarPens: List<ToolbarPen> = ToolbarPen.DEFAULT_PENS,
    val uiScale: Float = 1.0f, // Scale factor for the entire UI

    // Gestures
    val doubleTapAction: GestureAction = GestureAction.Undo,
    val twoFingerTapAction: GestureAction = GestureAction.ChangeTool,
    val swipeLeftAction: GestureAction = GestureAction.NextPage,
    val swipeRightAction: GestureAction = GestureAction.PreviousPage,
    // Fired by *three*-finger swipes (two fingers are pan/zoom); the field
    // names are kept for persisted-settings compatibility.
    val twoFingerSwipeLeftAction: GestureAction = GestureAction.ToggleZen,
    val twoFingerSwipeRightAction: GestureAction = GestureAction.ToggleZen,
    val holdAction: GestureAction = GestureAction.Select,
    val enableQuickNav: Boolean = true,
    // Onyx only: broadcast onyx.action.INTERCEPT_GESTURE while the app is resumed so
    // SystemUI's three-finger screenshot cannot steal our multi-finger gestures. The
    // same SystemUI pipeline serves the side/bottom edge navigation swipes, so those
    // stop working inside the app while this is on — hence opt-in.
    val blockSystemGestures: Boolean = false,
    val linkFormat: LinkFormat = LinkFormat.Markdown,
    val receivePdfs: Boolean = false,
    // Experimental, Android 13+: also receive over Notable's own Wi-Fi Direct network.
    val receiveOverDirect: Boolean = false,
    val reopenLastNoteOnLaunch: Boolean = false,
    val lastOpenedPageId: String? = null,

    // Debug
    val showWelcome: Boolean = true,
    // [system information -- does not have a setting]
    val debugMode: Boolean = false,
    /** A BOOX writes with the pen of other devices ([com.ethran.notable.editor.canvas.AndroidPen]), to test it. */
    val androidPenOnBoox: Boolean = false,
    val muPdfRendering: Boolean = true,
    val destructiveMigrations: Boolean = false,

    ) {
    enum class GestureAction {
        None, Undo, Redo, PreviousPage, NextPage, ChangeTool, ToggleZen, Select
    }

    enum class Position {
        Top, Bottom, // Left,Right,
    }

    /** How the scroll indicators look and are dragged while the view moves. */
    enum class ScrollIndicatorStyle {
        /** A short strip set in from the edge; a finger drags or taps it. */
        Strip,
        /** A small handle beside a thin edge bar; only a finger drags it. */
        Handle,
        /** Only the thin edge bars while the toolbar is open; nothing to drag. */
        @SerialName("None")
        Passive,
    }

    /** This device's fit for sheets in a [landscape] or an upright view. */
    fun fitFor(landscape: Boolean): FitMode = if (landscape) fitLandscape else fitPortrait

    /** These settings with [mode] as the fit for a [landscape] or an upright view. */
    fun withFit(landscape: Boolean, mode: FitMode): AppSettings =
        if (landscape) copy(fitLandscape = mode) else copy(fitPortrait = mode)
}
