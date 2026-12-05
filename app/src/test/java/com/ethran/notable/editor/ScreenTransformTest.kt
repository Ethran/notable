package com.ethran.notable.editor

import androidx.compose.ui.geometry.Offset
import org.junit.Assert.assertEquals
import org.junit.Test

class ScreenTransformTest {

    /** Where [viewport] draws the page point [page]. */
    private fun onScreen(viewport: PageViewport, page: Offset) = (page - viewport.scroll) * viewport.zoom

    private fun assertNear(expected: Offset, actual: Offset) {
        assertEquals("x", expected.x, actual.x, 0.01f)
        assertEquals("y", expected.y, actual.y, 0.01f)
    }

    /** Two fingers panning and pinching: the page point between them stays between them. */
    @Test
    fun aPanAndPinch_keepThePointBetweenTheFingers() {
        var viewport = PageViewport(Offset(100f, 300f), 0.8f)
        var fingers = Offset(400f, 500f)
        val underFingers = viewport.scroll + fingers / viewport.zoom
        for ((pan, factor) in listOf(Offset(30f, -10f) to 1.2f, Offset(-5f, 40f) to 1.1f, Offset(12f, 0f) to 0.9f)) {
            fingers += pan
            viewport = applyScreenTransform(viewport, ScreenTransform(pan, factor, fingers))
        }
        assertEquals(0.8f * 1.2f * 1.1f * 0.9f, viewport.zoom, 0.0001f)
        assertNear(fingers, onScreen(viewport, underFingers))
    }

    /** At the zoom limit the zoom stops, and the point at the pivot stays there; zooming back starts from the limit. */
    @Test
    fun aZoomPastTheLimit_stopsThere_andZoomingBackStartsFromIt() {
        val fingers = Offset(300f, 200f)
        val start = PageViewport(Offset.Zero, MAX_ZOOM * 0.9f)
        val underFingers = start.scroll + fingers / start.zoom

        val atLimit = applyScreenTransform(start, ScreenTransform(scaleFactor = 1.25f, zoomPivotPx = fingers))
        assertEquals(MAX_ZOOM, atLimit.zoom)
        assertNear(fingers, onScreen(atLimit, underFingers))
        val back = applyScreenTransform(atLimit, ScreenTransform(scaleFactor = 0.8f, zoomPivotPx = fingers))
        assertEquals(MAX_ZOOM * 0.8f, back.zoom, 0.0001f)
    }

    @Test
    fun aZoomNearTheFitOr100Percent_snapsToIt_andOneFurtherOff_staysPut() {
        assertEquals(0.75f, snappedZoom(0.73f, fitZoom = 0.75f))
        assertEquals(1f, snappedZoom(1.03f, fitZoom = 0.75f))
        assertEquals(0.8f, snappedZoom(0.8f, fitZoom = 0.75f))
        assertEquals(2f, snappedZoom(2f, fitZoom = 1f))
    }
}
