package com.ethran.notable.editor.canvas

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.os.SystemClock
import androidx.annotation.MainThread
import androidx.core.graphics.toRectF
import androidx.core.graphics.withClip
import com.ethran.notable.data.datastore.GlobalAppSettings
import com.ethran.notable.data.model.SimplePointF
import com.ethran.notable.editor.EditorViewModel
import com.ethran.notable.editor.PageView
import com.ethran.notable.editor.drawing.selectPaint
import com.ethran.notable.editor.state.Mode
import com.ethran.notable.editor.utils.pointsToPath
import com.ethran.notable.utils.checkMainThread
import com.onyx.android.sdk.api.device.epd.EpdController
import com.onyx.android.sdk.api.device.epd.UpdateMode
import io.shipbook.shipbooksdk.ShipBook

/**
 * The only code that locks and posts the canvas surface. Only [RawDrawingController] calls it; the
 * controller alone decides what is written and when.
 */
class SurfaceWriter(
    private val drawCanvas: DrawCanvas,
    private val page: PageView,
    private val viewModel: EditorViewModel,
) {
    private val log = ShipBook.getLogger("DrawCanvas")
    private val debugPostPaint = Paint().apply {
        color = Color.BLUE
        style = Paint.Style.STROKE
        strokeWidth = 4f
    }

    /**
     * Locks the surface over [dirtyRect] (screen coordinates; null: all of it), draws [bitmap]
     * (null: the page, with the page-cut line in Select mode) there, and posts it. With [rough]
     * areas, the picture has no greys there ([drawRough]), and it is forced through to the panel
     * while raw drawing still owns the screen. Returns whether the requested content was drawn and
     * posted (false when the lock, the draw or the post failed).
     */
    @MainThread
    fun write(dirtyRect: Rect?, bitmap: Bitmap?, rough: List<ScreenArea>): Boolean {
        checkMainThread("SurfaceWriter.write")
        val zone = dirtyRect ?: Rect(0, 0, page.viewWidth, page.viewHeight)
        val start = SystemClock.uptimeMillis()
        val canvas = lock(zone) ?: return false
        val force = rough.isNotEmpty()
        if (force) {
            // enablePost(0)+enablePost(1) forces the bitmap through to the EPD even while the
            // screen is frozen (a bare unlockCanvasAndPost is swallowed).
            EpdController.enablePost(0)
            EpdController.enablePost(1)
        }
        val drawn = draw(canvas, zone, bitmap, rough)
        val posted = post(canvas) // a locked canvas is always released, drawn or not
        // Shows the post in black and white. A mode set before it would lose against the firmware's.
        if (force) EpdController.repaintEveryThing(UpdateMode.DU)
        val submitted = drawn && posted
        log.d(
            "write: page=${page.currentPageId}, rect=$zone, bitmap=${bitmap?.hashCode()}, " +
                "force=$force, submitted=$submitted, took ${SystemClock.uptimeMillis() - start} ms"
        )
        return submitted
    }

    /**
     * What [write] of the page shows now. The cut line is on the surface only. A page that has loaded
     * is posted once more even if it looks the same: the pen comes on after that post.
     */
    fun pagePicture() = PagePicture(
        page.currentShowing,
        Triple(page.screenKey, viewModel.selectionState.firstPageCut, page.isReadOnly),
    )

    /** Locks the surface over [zone]; null, logged, if it cannot be locked. */
    private fun lock(zone: Rect): Canvas? {
        val canvas = try {
            drawCanvas.holder.lockCanvas(zone)
        } catch (e: RuntimeException) {
            log.e("FAILED to lock canvas: rect=$zone", e)
            return null
        }
        if (canvas == null) log.e(
            "FAILED to lock canvas (surface invalid/destroyed or locked by another thread). " +
                "page=${page.currentPageId}, rect=$zone, " +
                "surfaceValid=${drawCanvas.holder.surface?.isValid}"
        )
        return canvas
    }

    /**
     * Draws [bitmap] over [zone] (null: the page, without greys in the [rough] areas, and with the
     * page-cut line); false if it threw.
     */
    private fun draw(canvas: Canvas, zone: Rect, bitmap: Bitmap?, rough: List<ScreenArea>): Boolean =
        try {
            if (bitmap != null) canvas.drawBitmap(bitmap, zone, zone, null)
            else {
                page.drawScreen(canvas, zone)
                if (rough.isNotEmpty()) drawRough(canvas, page.windowedBitmap, rough)
                drawPageCut(canvas)
            }
            // Debug mode: outline what this post covers, on the surface only (the page bitmap
            // stays clean), so the outline lasts until that area is posted again.
            if (GlobalAppSettings.current.debugMode) canvas.drawRect(zone, debugPostPaint)
            true
        } catch (e: RuntimeException) {
            log.w("Surface released or invalid during draw", e)
            false
        }

    /** Unlocks [canvas] and posts it; false if the surface was released meanwhile. */
    private fun post(canvas: Canvas): Boolean =
        try {
            drawCanvas.holder.unlockCanvasAndPost(canvas)
            true
        } catch (e: IllegalStateException) {
            log.w("Surface released during unlock", e)
            false
        }

    /** In Select mode, the selection's page-cut line, in screen coordinates. */
    private fun drawPageCut(canvas: Canvas) {
        if (viewModel.toolbarState.value.mode != Mode.Select) return
        val cutPoints = viewModel.selectionState.firstPageCut ?: return
        log.i("render cut")
        val cutPage = viewModel.selectionState.cutPageId?.let { page.shownPages[it] } ?: return
        val [scroll, zoom] = cutPage.viewport
        val path = pointsToPath(cutPoints.map { SimplePointF((it.x - scroll.x) * zoom, (it.y - scroll.y) * zoom) })
        canvas.drawPath(path, selectPaint)
    }
}

/**
 * Draws [source] over [areas] with red, green and blue each at full strength or not at all. The panel
 * draws only what changes: a grey shown in black and white would keep that, also in the next picture,
 * where it is the same grey.
 */
internal fun drawRough(canvas: Canvas, source: Bitmap, areas: List<ScreenArea>) {
    val changed = Path()
    for (area in areas) changed.addRect(area.toRect().toRectF(), Path.Direction.CW)
    canvas.withClip(changed) { drawBitmap(source, 0f, 0f, pureColours) }
}

/** The grey of a page's lines turns black: for a moment they are darker, not gone. */
private const val DARK_UP_TO = 136f

private val pureColours = Paint().apply {
    colorFilter = ColorMatrixColorFilter(
        floatArrayOf(
            255f, 0f, 0f, 0f, -255f * DARK_UP_TO,
            0f, 255f, 0f, 0f, -255f * DARK_UP_TO,
            0f, 0f, 255f, 0f, -255f * DARK_UP_TO,
            0f, 0f, 0f, 1f, 0f,
        )
    )
}

fun Rect.toScreenArea() = ScreenArea(left, top, right, bottom)

fun ScreenArea.toRect() = Rect(left, top, right, bottom)
