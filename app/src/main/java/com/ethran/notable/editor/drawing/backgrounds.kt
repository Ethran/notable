package com.ethran.notable.editor.drawing

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.core.graphics.withClip
import androidx.core.graphics.withTranslation
import com.ethran.notable.SCREEN_HEIGHT
import com.ethran.notable.SCREEN_WIDTH
import com.ethran.notable.data.datastore.GlobalAppSettings
import com.ethran.notable.data.model.BackgroundType
import com.ethran.notable.data.model.SheetSize
import com.ethran.notable.editor.utils.scaleRect
import com.ethran.notable.screenShortSide
import com.onyx.android.sdk.extension.copy
import io.shipbook.shipbooksdk.ShipBook
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

private val log = ShipBook.getLogger("BackgroundsLog")

const val padding = 0
const val lineHeight = 80
const val dotSize = 6f
const val hexVerticalCount = 26


// Default paint for lines, dots, etc
private val defaultPaint = Paint().apply {
    this.color = Color.GRAY
    this.strokeWidth = 1f
}

// The strips beside a sheet: white, dotted in grey on a grid fixed to the screen, so separately
// drawn parts line up. One tile, repeated by the shader.
private const val STRIP_DOT_SPACING = 18
private val stripPaint = Paint().apply {
    val tile = Bitmap.createBitmap(STRIP_DOT_SPACING, STRIP_DOT_SPACING, Bitmap.Config.ARGB_8888)
    Canvas(tile).apply {
        drawColor(Color.WHITE)
        val centre = STRIP_DOT_SPACING / 2f
        drawCircle(centre, centre, 1.25f, Paint().apply { color = Color.rgb(120, 120, 120) })
    }
    shader = BitmapShader(tile, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
}

// For drawing Hexagons
private val defaultPaintStroke = defaultPaint.copy().apply { this.style = Paint.Style.STROKE }
/** The colour of the margin line, and of the line along a sheet's edges. */
internal const val MARGIN_COLOR = Color.MAGENTA
private val marginPaint = Paint().apply {
    this.color = MARGIN_COLOR
    this.strokeWidth = 2f
}
private val sheetEdgePaint = marginPaint.copy().apply { style = Paint.Style.STROKE }
private val paginationLinePaint = Paint().apply {
    color = Color.RED
    strokeWidth = 4f
    pathEffect = DashPathEffect(floatArrayOf(10f, 5f), 0f)
}
private val pageLabelPaint = Paint().apply {
    color = Color.BLACK
    textSize = 24f
    isAntiAlias = true
}

fun drawLinedBg(canvas: Canvas, scroll: Offset, scale: Float) {
    val height = (canvas.height / scale).toInt()
    val width = (canvas.width / scale).toInt()

    // white bg
    canvas.drawColor(Color.WHITE)


    val offset = IntOffset(lineHeight, lineHeight) - IntOffset(
        scroll.x.toInt() % lineHeight, scroll.y.toInt() % lineHeight
    )

    for (y in 0..height step lineHeight) {
        canvas.drawLine(
            padding.toFloat(),
            y.toFloat() + offset.y,
            (width - padding).toFloat(),
            y.toFloat() + offset.y,
            defaultPaint
        )
    }
}

fun drawDottedBg(canvas: Canvas, scroll: Offset, scale: Float) {
    val height = (canvas.height / scale).toInt()
    val width = (canvas.width / scale).toInt()
    // white bg
    canvas.drawColor(Color.WHITE)


    // dots
    val offset = IntOffset(lineHeight, lineHeight) - IntOffset(
        scroll.x.toInt() % lineHeight, scroll.y.toInt() % lineHeight
    )

    for (y in 0..height step lineHeight) {
        for (x in padding..width - padding step lineHeight) {
            canvas.drawOval(
                x.toFloat() + offset.x - dotSize / 2,
                y.toFloat() + offset.y - dotSize / 2,
                x.toFloat() + offset.x + dotSize / 2,
                y.toFloat() + offset.y + dotSize / 2,
                defaultPaint
            )
        }
    }

}

fun drawSquaredBg(canvas: Canvas, scroll: Offset, scale: Float) {
    val height = (canvas.height / scale).toInt()
    val width = (canvas.width / scale).toInt()

    // white bg
    canvas.drawColor(Color.WHITE)

    // paint

    val offset = IntOffset(lineHeight, lineHeight) - IntOffset(
        scroll.x.toInt() % lineHeight, scroll.y.toInt() % lineHeight
    )

    for (y in 0..height step lineHeight) {
        canvas.drawLine(
            padding.toFloat(),
            y.toFloat() + offset.y,
            (width - padding).toFloat(),
            y.toFloat() + offset.y,
            defaultPaint
        )
    }

    for (x in padding..width - padding step lineHeight) {
        canvas.drawLine(
            x.toFloat() + offset.x,
            padding.toFloat(),
            x.toFloat() + offset.x,
            height.toFloat(),
            defaultPaint
        )
    }
}

fun drawHexedBg(canvas: Canvas, scroll: Offset, scale: Float) {
    val height = (canvas.height / scale)
    val width = (canvas.width / scale)

    // background
    canvas.drawColor(Color.WHITE)


    // https://www.redblobgames.com/grids/hexagons/#spacing
    val r = max(width, height) / (hexVerticalCount * 1.5f) * scale
    val hexHeight = r * 2
    val hexWidth = r * sqrt(3f)

    val rows = (height / hexVerticalCount).toInt()
    val cols = (width / hexWidth).toInt() + 1

    for (row in 0..rows) {
        val offsetX = if (row % 2 == 0) 0f else hexWidth / 2
        for (col in 0..cols) {
            val x = col * hexWidth + offsetX - scroll.x.mod(hexWidth) - hexWidth
            val y = row * hexHeight * 0.75f - scroll.y.mod(hexHeight * 1.5f)
            drawHexagon(canvas, x, y, r)
        }
    }
}

fun drawHexagon(canvas: Canvas, centerX: Float, centerY: Float, r: Float) {
    val path = Path()
    for (i in 0..5) {
        val angle = Math.toRadians((30 + 60 * i).toDouble())
        val x = (centerX + r * cos(angle)).toFloat()
        val y = (centerY + r * sin(angle)).toFloat()
        if (i == 0) {
            path.moveTo(x, y)
        } else {
            path.lineTo(x, y)
        }
    }
    path.close()
    canvas.drawPath(path, defaultPaintStroke)
}


fun drawTitleBox(canvas: Canvas) {

    // Draw label-like area in center
    val paint = Paint().apply {
        color = Color.WHITE
        style = Paint.Style.FILL
        isAntiAlias = true
    }

    val borderPaint = Paint().apply {
        color = Color.DKGRAY
        style = Paint.Style.STROKE
        strokeWidth = 4f
        isAntiAlias = true
    }

    // This might not be actual width in some situations
    // investigate it, in case of problems
    val canvasHeight = max(SCREEN_WIDTH, SCREEN_HEIGHT)
    val canvasWidth = min(SCREEN_WIDTH, SCREEN_HEIGHT)

    // Dimensions for the label box
    val labelWidth = canvasWidth * 0.8f
    val labelHeight = canvasHeight * 0.25f
    val left = (canvasWidth - labelWidth) / 2
    val top = (canvasHeight - labelHeight) / 2
    val right = left + labelWidth
    val bottom = top + labelHeight

    val rectF = RectF(left, top, right, bottom)
    val cornerRadius = 64f

    canvas.drawRoundRect(rectF, cornerRadius, cornerRadius, paint)
    canvas.drawRoundRect(rectF, cornerRadius, cornerRadius, borderPaint)
}


// Backgrounds are rendered oversampled (see loadBackgroundBitmap's resolutionModifier) and drawn
// downscaled onto the screen canvas. Bilinear filtering + dithering makes that downscale crisp
// instead of aliased, and the dither maps grey edges cleanly onto e-ink. Costs no extra memory.
private val bgBitmapPaint = Paint().apply {
    isFilterBitmap = true
    isAntiAlias = true
    isDither = true
}

/** Draws [imageBitmap] scaled to [width] page pixels wide, from the page's left edge. */
fun drawBitmapToCanvas(
    canvas: Canvas, imageBitmap: Bitmap, width: Int, scroll: Offset, scale: Float, repeat: Boolean
) {
    canvas.drawColor(Color.WHITE)
    // One tile's height on the page; at least a pixel, so the tiles advance even for an image
    // thinner than that.
    val period = (imageBitmap.height * width.toFloat() / imageBitmap.width).coerceAtLeast(1f)
    val viewBottom = canvas.height / scale
    // Tile k covers [k * period, (k + 1) * period) on the page. Its edges are rounded only after
    // the scroll is taken off, so a strip drawn later meets the tiles already on the screen.
    // Tiles start at the page's top, which is below the view's when a sheet is centred down it.
    var k = floor(scroll.y / period).toInt().coerceAtLeast(0)
    // Unless repeated, only the first tile, while the view's top is above its bottom.
    val lastTile = if (repeat) Int.MAX_VALUE else 0
    val dstRect = Rect(-scroll.x.toInt(), 0, width - scroll.x.toInt(), 0)
    while (k <= lastTile) {
        dstRect.top = (k * period - scroll.y).roundToInt()
        if (dstRect.top >= viewBottom) break
        dstRect.bottom = ((k + 1) * period - scroll.y).roundToInt()
        canvas.drawBitmap(imageBitmap, null, dstRect, bgBitmapPaint)
        k++
    }
    // TODO: Should we also repeat horizontally?
}

/** How wide a background image is drawn on a page with [sheet], in page pixels. */
fun backgroundWidth(sheet: SheetSize?): Int = sheet?.width ?: screenShortSide

// Sharper is not worth the memory.
private const val MAX_BACKGROUND_SCALE = 2f

/**
 * How many pixels wide to render the background of a page with [sheet], drawn at [scale]: at least
 * one, as the renderers fail on none, and a failed render is cached.
 */
fun backgroundRenderWidth(sheet: SheetSize?, scale: Float): Int =
    (backgroundWidth(sheet) * scale.coerceAtMost(MAX_BACKGROUND_SCALE)).roundToInt().coerceAtLeast(1)

/**
 * The page's template or background image, as an export or a preview shows it. The canvas is
 * scaled by [scale], so its own width and height are in screen pixels. An image is as wide as the
 * page's [sheet], or on an infinite page as the screen's short side.
 */
fun drawTemplate(
    canvas: Canvas,
    backgroundType: BackgroundType,
    background: String,
    sheet: SheetSize?,
    scroll: Offset = Offset.Zero,
    resourceBitmap: Bitmap?,
    scale: Float = 1f,
    repeat: Boolean = false,    // for repeating image
) {
    when (backgroundType) {
        // draw native background for it we don't need a resource
        is BackgroundType.Native -> {
            when (background) {
                "blank" -> canvas.drawColor(Color.WHITE)
                "dotted" -> drawDottedBg(canvas, scroll, scale)
                "lined" -> drawLinedBg(canvas, scroll, scale)
                "squared" -> drawSquaredBg(canvas, scroll, scale)
                "hexed" -> drawHexedBg(canvas, scroll, scale)
                else -> {
                    // Reaching the Native branch with an unknown value usually means the *type*
                    // detection misclassified a non-native background (e.g. a .pdf) as Native, not
                    // that the string is merely unknown — surface the type so it's obvious.
                    throw IllegalArgumentException(
                        "Unknown native background '$background' (type=$backgroundType)"
                    )
                }
            }
        }

        else -> {
            if (resourceBitmap != null) {
                drawBitmapToCanvas(canvas, resourceBitmap, backgroundWidth(sheet), scroll, scale, repeat)
                if (backgroundType is BackgroundType.CoverImage) {
                    drawTitleBox(canvas)
                }
            } else {
                log.i("No resource provided to draw, maybe out of pages in pdf?")
                canvas.drawColor(Color.WHITE)
            }
        }
    }
}

/**
 * The background as the editor shows it: [drawTemplate], then what only the editor draws. A page
 * without a [sheet] gets the margin and, if enabled, the breaks of a paginated PDF export.
 */
fun drawBg(
    canvas: Canvas,
    backgroundType: BackgroundType,
    background: String,
    sheet: SheetSize?,
    scroll: Offset = Offset.Zero,
    resourceBitmap: Bitmap?,
    scale: Float = 1f,
    repeat: Boolean = false,    // for repeating image
    clipRect: Rect? = null,     // before the scaling
) {
    log.v("Loading the background")
    clipRect?.let {
        canvas.save()
        canvas.clipRect(scaleRect(it, scale))
    }
    drawTemplate(canvas, backgroundType, background, sheet, scroll, resourceBitmap, scale, repeat)
    if (sheet == null) {
        drawMargin(canvas, scroll, scale)
        if (GlobalAppSettings.current.visualizePdfPagination) {
            // The pages of a paginated export: A4, as wide as the screen's short side.
            val width = min(SCREEN_HEIGHT, SCREEN_WIDTH).toFloat()
            drawPageBreaks(canvas, scroll, scale, width, width * 297f / 210f)
        }
    }
    if (clipRect != null) {
        canvas.restore()
    }
}

/** The strips beside, above and below a sheet lying at [sheet] in a view [viewWidth] x [viewHeight]; some may be empty. */
fun stripsAround(sheet: IntRect, viewWidth: Int, viewHeight: Int): List<Rect> = listOf(
    Rect(0, 0, sheet.left, viewHeight),
    Rect(sheet.right, 0, viewWidth, viewHeight),
    Rect(sheet.left, 0, sheet.right, sheet.top),
    Rect(sheet.left, sheet.bottom, sheet.right, viewHeight),
)

/**
 * The view around a sheet lying at [sheet] in a view [viewWidth] x [viewHeight], in [area] (screen
 * pixels, on an unscaled [canvas]): dotted strips beside, above and below it, with a line along its
 * edges. Not page drawing: no page content shows there.
 */
fun drawStrips(canvas: Canvas, area: Rect, sheet: IntRect, viewWidth: Int, viewHeight: Int) {
    for (strip in stripsAround(sheet, viewWidth, viewHeight)) {
        if (strip.intersect(area)) canvas.drawRect(strip, stripPaint)
    }
    // The edges that border a strip, within the area only: beside the sheet the strip may hold ink,
    // which a redraw of another area must leave alone. Each is a line two pixels wide on the
    // strip's side, so drawing the page over the sheet leaves it whole: centred on left - 1 it
    // covers left - 2 and left - 1; right is exclusive, so centred on right + 1 it covers right and
    // right + 1. The same for top and bottom.
    canvas.withClip(area) {
        val top = max(area.top, sheet.top).toFloat()
        val bottom = min(area.bottom, sheet.bottom).toFloat()
        if (top < bottom) {
            if (sheet.left > 0) drawLine(sheet.left - 1f, top, sheet.left - 1f, bottom, marginPaint)
            if (sheet.right < viewWidth) drawLine(sheet.right + 1f, top, sheet.right + 1f, bottom, marginPaint)
        }
        val left = max(area.left, sheet.left).toFloat()
        val right = min(area.right, sheet.right).toFloat()
        if (left < right) {
            if (sheet.top > 0) drawLine(left, sheet.top - 1f, right, sheet.top - 1f, marginPaint)
            if (sheet.bottom < viewHeight) drawLine(left, sheet.bottom + 1f, right, sheet.bottom + 1f, marginPaint)
        }
    }
}

/** How far outside its sheet a page's edge is drawn, in screen pixels. */
internal const val SHEET_EDGE = 2

/** A line around [sheet] (screen pixels, on an unscaled [canvas]), just outside it. */
internal fun drawSheetEdge(canvas: Canvas, sheet: Rect) {
    // Two pixels wide, centred on a pixel outside: it covers the two pixels next to the sheet.
    canvas.drawRect(sheet.left - 1f, sheet.top - 1f, sheet.right + 1f, sheet.bottom + 1f, sheetEdgePaint)
}

/**
 * The dotted desk under a notebook's pages in [area] (screen pixels, on an unscaled [canvas]). Its
 * dots move with [origin], a point on the screen that moves with the pages.
 */
internal fun drawDesk(canvas: Canvas, area: Rect, origin: IntOffset) {
    val dx = origin.x.mod(STRIP_DOT_SPACING).toFloat()
    val dy = origin.y.mod(STRIP_DOT_SPACING).toFloat()
    canvas.withTranslation(dx, dy) {
        drawRect(area.left - dx, area.top - dy, area.right - dx, area.bottom - dy, stripPaint)
    }
}

// TODO: make sure it respects horizontal scroll
fun drawMargin(canvas: Canvas, scroll: Offset, scale: Float) {
    // in landscape orientation add margin to indicate what will be visible in vertical orientation.
    if (SCREEN_WIDTH > SCREEN_HEIGHT || scale < 1.0f || scroll.x > 1) {
        val margin = min(SCREEN_HEIGHT, SCREEN_WIDTH) - scroll.x
        // Draw vertical line with x= SCREEN_HEIGHT
        canvas.drawLine(
            margin, padding.toFloat(), margin, (SCREEN_HEIGHT / scale - padding), marginPaint
        )
    }
}

/** A labelled line every [pageHeight] page pixels down, [pageWidth] long from the page's left edge. */
private fun drawPageBreaks(
    canvas: Canvas,
    scroll: Offset,
    scale: Float,
    pageWidth: Float,
    pageHeight: Float,
) {
    if (pageHeight <= 0f) return
    // The first break below the top of the view, counted from 1.
    var pageNum = floor(scroll.y / pageHeight).toInt() + 1
    var yPos = pageNum * pageHeight - scroll.y
    while (yPos < canvas.height / scale) {
        canvas.drawLine(-scroll.x, yPos, pageWidth - scroll.x, yPos, paginationLinePaint)
        canvas.drawText("Subpage ${pageNum + 1}", 20f - scroll.x, yPos + 30f, pageLabelPaint)
        yPos += pageHeight
        pageNum++
    }
}
