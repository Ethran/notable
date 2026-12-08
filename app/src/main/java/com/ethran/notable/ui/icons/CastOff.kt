package com.ethran.notable.ui.icons

import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.VectorPath
import androidx.compose.ui.graphics.vector.path
import compose.icons.FeatherIcons
import compose.icons.feathericons.Cast

/** [FeatherIcons.Cast] crossed out. Not in Feather: it has no `cast-off`. */
val FeatherIcons.CastOff: ImageVector
    get() = castOff

private val castOff by lazy { crossedOut(FeatherIcons.Cast, "CastOff") }

/**
 * A Feather [icon] with the slash of Feather's `-off` icons (`wifi-off`), drawn in the icon's own
 * stroke. Feather icons are flat lists of paths, so only paths are copied.
 */
private fun crossedOut(icon: ImageVector, name: String): ImageVector {
    val paths = icon.root.filterIsInstance<VectorPath>()
    val style = paths.first()
    return ImageVector.Builder(
        name = name,
        defaultWidth = icon.defaultWidth,
        defaultHeight = icon.defaultHeight,
        viewportWidth = icon.viewportWidth,
        viewportHeight = icon.viewportHeight,
    ).apply {
        paths.forEach {
            addPath(
                pathData = it.pathData,
                pathFillType = it.pathFillType,
                name = it.name,
                fill = it.fill,
                fillAlpha = it.fillAlpha,
                stroke = it.stroke,
                strokeAlpha = it.strokeAlpha,
                strokeLineWidth = it.strokeLineWidth,
                strokeLineCap = it.strokeLineCap,
                strokeLineJoin = it.strokeLineJoin,
                strokeLineMiter = it.strokeLineMiter,
            )
        }
        path(
            stroke = style.stroke,
            strokeLineWidth = style.strokeLineWidth,
            strokeLineCap = style.strokeLineCap,
            strokeLineJoin = style.strokeLineJoin,
        ) {
            moveTo(1f, 1f)
            lineTo(icon.viewportWidth - 1f, icon.viewportHeight - 1f)
        }
    }.build()
}
