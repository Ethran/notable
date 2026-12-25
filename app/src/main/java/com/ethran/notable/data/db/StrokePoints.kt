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
        val lengths = listOfNotNull(ys.size, pressures?.size, tiltXs?.size, tiltYs?.size, dts?.size)
        require(lengths.all { it == size }) { "Arrays of different lengths: $size and $lengths" }
    }

    override val size: Int get() = xs.size

    override fun get(index: Int) = StrokePoint(
        x = xs[index],
        y = ys[index],
        pressure = pressures?.get(index),
        tiltX = tiltXs?.get(index)?.toInt(),
        tiltY = tiltYs?.get(index)?.toInt(),
        dt = dts?.get(index)?.toUShort(),
    )

    // Without the field, the pressure is 1 and the tilt and the time are 0.
    fun x(i: Int): Float = xs[i]
    fun y(i: Int): Float = ys[i]
    fun pressure(i: Int): Float = if (pressures != null) pressures[i] else 1f
    fun tiltX(i: Int): Int = if (tiltXs != null) tiltXs[i].toInt() else 0
    fun tiltY(i: Int): Int = if (tiltYs != null) tiltYs[i].toInt() else 0
    fun dt(i: Int): Int = if (dts != null) dts[i].toUShort().toInt() else 0

    // TODO: keep in the stroke where it starts, and the points relative to that. A move will then
    //  change only the stroke.
    fun movedBy(dx: Float, dy: Float) = StrokePoints(
        xs = FloatArray(size) { xs[it] + dx },
        ys = FloatArray(size) { ys[it] + dy },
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
        pressures = valuesOf("pressure") { it.pressure }?.toFloatArray(),
        tiltXs = valuesOf("tiltX") { it.tiltX?.toByte() }?.toByteArray(),
        tiltYs = valuesOf("tiltY") { it.tiltY?.toByte() }?.toByteArray(),
        dts = valuesOf("dt") { it.dt?.toShort() }?.toShortArray(),
    )
}

/** The [value] of every point, or null if no point has it. */
private fun <T : Any> List<StrokePoint>.valuesOf(name: String, value: (StrokePoint) -> T?): List<T>? {
    val values = mapNotNull(value)
    require(values.isEmpty() || values.size == size) { "Only ${values.size} of $size points have a $name" }
    return values.ifEmpty { null }
}
