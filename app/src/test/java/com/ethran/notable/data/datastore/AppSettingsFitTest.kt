package com.ethran.notable.data.datastore

import com.ethran.notable.data.model.FitMode
import org.junit.Assert.assertEquals
import org.junit.Test

class AppSettingsFitTest {

    @Test
    fun `a fit is kept per orientation, setting one leaves the other`() {
        val settings = AppSettings(version = 1)
        val landscapeFitted = settings.withFit(landscape = true, mode = FitMode.FIT_TO_WIDTH)
        assertEquals(FitMode.FIT_TO_WIDTH, landscapeFitted.fitFor(landscape = true))
        assertEquals(FitMode.REAL, landscapeFitted.fitFor(landscape = false))

        val bothFitted = landscapeFitted.withFit(landscape = false, mode = FitMode.FIT_TO_WIDTH)
        assertEquals(FitMode.FIT_TO_WIDTH, bothFitted.fitFor(landscape = false))
        assertEquals(FitMode.FIT_TO_WIDTH, bothFitted.fitFor(landscape = true))
    }
}
