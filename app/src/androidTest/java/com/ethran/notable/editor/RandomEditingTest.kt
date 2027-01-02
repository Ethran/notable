package com.ethran.notable.editor

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ethran.notable.testing.A5_SHEET
import com.ethran.notable.testing.A6_SHEET
import com.ethran.notable.testing.EDITOR_ACTIONS
import com.ethran.notable.testing.RandomEditing
import com.ethran.notable.testing.TestNotebook
import com.ethran.notable.testing.failWithFewest
import com.ethran.notable.testing.inNotebook
import com.ethran.notable.testing.loadSlowly
import com.ethran.notable.testing.randomTurns
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.random.Random

/**
 * All that can be done in the editor ([EDITOR_ACTIONS]), at random. What is checked are the rules in [RandomEditing]. One
 * after another, a failure comes with the fewest actions that lead to it. All at once, the same seed gives the same
 * actions, but not their timing.
 */
@RunWith(AndroidJUnit4::class)
class RandomEditingTest {
    @Test(timeout = 300_000)
    fun oneAfterAnother() {
        for (seed in 0 until 3) failWithFewest(randomTurns(seed, count = 30)) { turns ->
            onPages(seed) { RandomEditing(this, turns).oneAfterAnother() }
        }
    }

    @Test(timeout = 180_000)
    fun allAtOnce() {
        for (seed in 0 until 6) onPages(seed) {
            loadSlowly(upTo = 150)
            RandomEditing(this, randomTurns(seed, count = 60)).allAtOnce(pauses = Random(seed))
        }
    }

    /** Without paper, and on paper smaller and larger than the view. */
    private fun onPages(seed: Int, test: suspend TestNotebook.() -> Unit) = inNotebook(
        sheets = List(4) { listOf(null, A6_SHEET, A5_SHEET)[seed % 3] },
        settings = { it.copy(writeBesideSheet = seed % 2 == 0) }, test = test,
    )
}
