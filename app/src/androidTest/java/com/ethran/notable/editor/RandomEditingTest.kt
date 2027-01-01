package com.ethran.notable.editor

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ethran.notable.data.model.SheetSize
import com.ethran.notable.testing.A4_SHEET
import com.ethran.notable.testing.A6_SHEET
import com.ethran.notable.testing.EDITOR_ACTIONS
import com.ethran.notable.testing.RandomEditing
import com.ethran.notable.testing.SLIDE_SHEET
import com.ethran.notable.testing.TestNotebook
import com.ethran.notable.testing.failWithFewest
import com.ethran.notable.testing.inNotebook
import com.ethran.notable.testing.loadSlowly
import com.ethran.notable.testing.randomTurns
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.random.Random

/**
 * All that can be done in the editor ([EDITOR_ACTIONS]), at random, on single pages and on strips of pages. What is checked
 * are the rules in [RandomEditing]. One after another, a failure comes with the fewest actions that lead to it. All at once,
 * the same seed gives the same actions, but not their timing.
 */
@RunWith(AndroidJUnit4::class)
class RandomEditingTest {
    @Test(timeout = 300_000)
    fun onSinglePages_oneAfterAnother() = oneAfterAnother(isStrip = false)

    @Test(timeout = 300_000)
    fun onAStrip_oneAfterAnother() = oneAfterAnother(isStrip = true)

    @Test(timeout = 180_000)
    fun onSinglePages_allAtOnce() = allAtOnce(isStrip = false)

    @Test(timeout = 180_000)
    fun onAStrip_allAtOnce() = allAtOnce(isStrip = true)

    @Test(timeout = 180_000)
    fun onAStrip_allAtOnce_whilePagesComeAndGo() = allAtOnce(isStrip = true, pagesChange = true)

    private fun oneAfterAnother(isStrip: Boolean) {
        for (seed in 0 until 3) failWithFewest(randomTurns(seed, count = 30)) { turns ->
            inkedNotebook(seed, isStrip) { RandomEditing(this, turns).oneAfterAnother() }
        }
    }

    private fun allAtOnce(isStrip: Boolean, pagesChange: Boolean = false) {
        for (seed in 0 until 4) inkedNotebook(seed, isStrip) {
            loadSlowly(upTo = 250)
            RandomEditing(this, randomTurns(seed, count = 60, pagesChange)).allAtOnce(pauses = Random(seed), pagesChange)
        }
    }

    private fun inkedNotebook(seed: Int, isStrip: Boolean, test: suspend TestNotebook.() -> Unit) {
        val sheets = if (isStrip) when (seed % 3) {
            0 -> List(6) { A4_SHEET }
            1 -> List(6) { listOf(SLIDE_SHEET, SheetSize(620, 900), A4_SHEET)[it % 3] }
            else -> List(8) { SheetSize(900, 400) }
        } else List(4) { listOf(null, A6_SHEET, A4_SHEET)[seed % 3] }
        inNotebook(sheets, isStrip = isStrip, settings = { it.copy(writeBesideSheet = seed % 2 == 0) }) {
            storeStrokes()
            storePhotos()
            open("p1")
            test()
        }
    }
}
