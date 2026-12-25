package com.ethran.notable.data.db

/**
 * The points of a stroke, with one array per field. As in the stored form, an optional field such as
 * the pressure is there for all points or for none. Nothing may write into the arrays: a moved stroke
 * shares most of them.
 *
 * Read it like any list. Loops over many points, such as drawing, read the arrays instead, because
 * each [get] makes objects.
 */
class StrokePoints(
    val xs: FloatArray,
    val ys: FloatArray,
    val pressures: FloatArray?,
    val tiltXs: ByteArray?,
    val tiltYs: ByteArray?,
    val dts: ShortArray?, // unsigned, up to 65535
) : AbstractList<StrokePoint>() {

    override val size: Int get() = xs.size

    override fun get(index: Int) = StrokePoint(
        x = xs[index],
        y = ys[index],
        pressure = pressures?.get(index),
        tiltX = tiltXs?.get(index)?.toInt(),
        tiltY = tiltYs?.get(index)?.toInt(),
        dt = dts?.get(index)?.toUShort(),
    )

    fun movedBy(dx: Float, dy: Float) = StrokePoints(
        xs = FloatArray(size) { xs[it] + dx },
        ys = FloatArray(size) { ys[it] + dy },
        pressures, tiltXs, tiltYs, dts,
    )

    /** With every pressure divided by [max] and kept within [0, 1]. */
    fun withPressureDividedBy(max: Float) = StrokePoints(
        xs, ys,
        pressures = pressures?.let { raw -> FloatArray(size) { (raw[it] / max).coerceIn(0f, 1f) } },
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
