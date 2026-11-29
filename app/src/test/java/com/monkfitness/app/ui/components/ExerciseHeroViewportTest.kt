package com.monkfitness.app.ui.components

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The hero card's height: the full width it is given, 4:3 where that ratio fits, and a floor and a
 * ceiling that move the height alone.
 *
 * The defect this pins is a modifier-ordering one. `aspectRatio(4f / 3f)` before
 * `heightIn(320.dp, 380.dp)` leaves both bounds inert — a 411 dp phone gives the card a 363 dp content
 * width, so it measured `363 x 272 dp` and the body stayed at the size the bounds existed to fix. The
 * obvious repair, moving `heightIn` first, trades the bug for a narrower card: a 4:3 box 380 dp tall is
 * 507 dp wide, so a tablet would draw a card down the middle of the row. Bounds that only ever move the
 * height are the rule that holds both.
 */
class ExerciseHeroViewportTest {

    /** 411 dp wide minus the screen's 24 dp side padding: the phone this was audited on. */
    private val phoneContentWidth = 363.dp

    @Test
    fun aPhoneCardStopsAtTheFloorAndKeepsItsWidth() {
        assertEquals(
            "a 363 dp column must draw a 320 dp hero, not the 272 dp 4:3 of it",
            320f, exerciseHeroHeight(phoneContentWidth).value, 0.01f
        )
        assertTrue(
            "the floor is only meaningful below 4:3 of the width — 363 dp is 272 dp of height",
            phoneContentWidth * 0.75f < 320.dp
        )
    }

    @Test
    fun aWideContainerStopsAtTheCeiling() {
        // 800 dp wide minus the same 48 dp of padding.
        assertEquals(
            "a 752 dp column must draw a 380 dp hero, not the 564 dp 4:3 of it",
            380f, exerciseHeroHeight(752.dp).value, 0.01f
        )
        assertTrue("752 dp is 564 dp of height, so the ceiling is what decides it", 752.dp * 0.75f > 380.dp)
    }

    @Test
    fun insideTheBandTheCardIsFourByThree() {
        // 480 dp is the width where 4:3 lands between both bounds: 360 dp, decided by neither.
        assertEquals(360f, exerciseHeroHeight(480.dp).value, 0.01f)
    }

    @Test
    fun everyWidthLandsInsideTheBand() {
        val widths = listOf(120, 200, 320, 363, 411, 427, 480, 600, 752, 1024, 1600)
        for (width in widths) {
            val height = exerciseHeroHeight(width.dp)
            assertTrue(
                "$width dp wide produced $height, outside 320..380 dp",
                height >= 320.dp && height <= 380.dp
            )
        }
    }

    @Test
    fun theHeightGrowsWithTheWidthUntilTheCeilingAndNeverFalls() {
        var previous = 0.dp
        for (width in 0..1200 step 40) {
            val height = exerciseHeroHeight(width.dp)
            assertTrue("a wider container must not draw a shorter hero ($width dp -> $height)", height >= previous)
            previous = height
        }
        assertEquals("the sweep must end on the ceiling", 380.dp, previous)
    }
}
