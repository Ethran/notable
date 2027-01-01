package com.ethran.notable.data.db

/**
 * The points of a stroke, with one array per field. As in the stored form, an optional field such as
 * the pressure is there for all points or for none.
 *
 * It keeps the arrays it is given, and a moved stroke shares most of them. So nothing may write into
 * them afterwards.
 *
 * Read it like any list. Loops over many points, such as drawing, use [x], [y] and the like instead,
 * because each [get] makes objects.
 */
class StrokePoints(
    private val xs: FloatArray,
    private val ys: FloatArray,
    private val pressures: FloatArray?,
    private val tiltXs: ByteArray?,
    private val tiltYs: ByteArray?,
    private val dts: ShortArray?, // unsigned, up to 65535
) : AbstractList<StrokePoint>() {

    init {
        requireOnePerPoint(ys.size)
        if (pressures != null) requireOnePerPoint(pressures.size)
        if (tiltXs != null) requireOnePerPoint(tiltXs.size)
        if (tiltYs != null) requireOnePerPoint(tiltYs.size)
        if (dts != null) requireOnePerPoint(dts.size)
    }

    private fun requireOnePerPoint(length: Int) =
        require(length == size) { "Arrays of different lengths: $size and $length" }

    override val size: Int get() = xs.size

    override fun get(index: Int) = StrokePoint(
        x = xs[index],
        y = ys[index],
        pressure = pressures?.get(index),
        tiltX = tiltXs?.get(index)?.toInt(),
        tiltY = tiltYs?.get(index)?.toInt(),
        dt = dts?.get(index)?.toUShort(),
    )

    fun x(i: Int): Float = xs[i]
    fun y(i: Int): Float = ys[i]

    // For drawing, which needs a value also when the stroke has none. [get] gives null then.
    fun pressureOrOne(i: Int): Float = if (pressures != null) pressures[i] else 1f
    fun tiltXOrZero(i: Int): Int = if (tiltXs != null) tiltXs[i].toInt() else 0
    fun tiltYOrZero(i: Int): Int = if (tiltYs != null) tiltYs[i].toInt() else 0
    fun dtOrZero(i: Int): Int = if (dts != null) dts[i].toUShort().toInt() else 0

    // TODO: keep in the stroke where it starts, and the points relative to that. A move will then
    //  change only the stroke.
    fun movedBy(dx: Float, dy: Float) = StrokePoints(
        xs = FloatArray(size) { xs[it] + dx },
        ys = FloatArray(size) { ys[it] + dy },
        pressures, tiltXs, tiltYs, dts,
    )

    /** Scaled by [factor] about ([anchorX], [anchorY]), sharing pressure, tilt and timing arrays. */
    fun scaledAbout(anchorX: Float, anchorY: Float, factor: Float) = StrokePoints(
        xs = FloatArray(size) { anchorX + (xs[it] - anchorX) * factor },
        ys = FloatArray(size) { anchorY + (ys[it] - anchorY) * factor },
        pressures, tiltXs, tiltYs, dts,
    )

    /** With every pressure divided by [maxPressure] and kept within [0, 1]. */
    fun withNormalizedPressure(maxPressure: Float) = StrokePoints(
        xs, ys,
        pressures = pressures?.let { raw -> FloatArray(size) { (raw[it] / maxPressure).coerceIn(0f, 1f) } },
        tiltXs, tiltYs, dts,
    )
}

/** These points as a stroke keeps them. Throws if some of them have a value that others lack. */
fun List<StrokePoint>.toStrokePoints(): StrokePoints {
    if (this is StrokePoints) return this
    return StrokePoints(
        xs = FloatArray(size) { this[it].x },
        ys = FloatArray(size) { this[it].y },
        pressures = if (allHave("pressure") { it.pressure }) FloatArray(size) { this[it].pressure!! } else null,
        tiltXs = if (allHave("tiltX") { it.tiltX }) ByteArray(size) { this[it].tiltX!!.toByte() } else null,
        tiltYs = if (allHave("tiltY") { it.tiltY }) ByteArray(size) { this[it].tiltY!!.toByte() } else null,
        dts = if (allHave("dt") { it.dt }) ShortArray(size) { this[it].dt!!.toShort() } else null,
    )
}

/** Whether the points have the [value]: true for all, false for none. Throws if only some have it. */
private inline fun List<StrokePoint>.allHave(name: String, value: (StrokePoint) -> Any?): Boolean {
    val having = count { value(it) != null }
    require(having == 0 || having == size) { "Only $having of $size points have a $name" }
    return having > 0
}
