package com.monkfitness.app.ui.screens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The exercise screen's fullscreen mode: one stage, two layouts, and a back gesture that closes the
 * overlay rather than the screen.
 *
 * A Compose UI test cannot run on this host — the module has no Robolectric and no instrumentation
 * source set, and the suite is a plain JVM one — so the assertions are made on the rules the
 * composable is built from ([HeroFullscreen]) plus a source contract on the one thing a unit test
 * cannot observe: that the two layouts share a single `movableContentOf` slot, because a second slot
 * is a second stage and a rebuilt one is the black frame the mode exists to avoid.
 */
class HeroFullscreenTest {

    @Test
    fun theStageIsDrawnByExactlyOneLayout() {
        assertEquals(HeroStageLayout.CARD, HeroFullscreen.layoutOf(isFullscreen = false))
        assertEquals(HeroStageLayout.OVERLAY, HeroFullscreen.layoutOf(isFullscreen = true))
        assertTrue(
            "the two states must not resolve to the same layout: one stage may not be composed twice",
            HeroFullscreen.layoutOf(false) != HeroFullscreen.layoutOf(true)
        )
    }

    @Test
    fun backClosesTheOverlayAndLeavesTheScreenAlone() {
        // false -> true -> false, exactly as the button and the back gesture drive it.
        var isFullscreen = false
        assertFalse("back on the card belongs to the screen under it", HeroFullscreen.consumesBack(isFullscreen))

        isFullscreen = true
        assertEquals(HeroStageLayout.OVERLAY, HeroFullscreen.layoutOf(isFullscreen))
        assertTrue("back in the overlay belongs to the overlay", HeroFullscreen.consumesBack(isFullscreen))
        // The BackHandler's body: the overlay closes, the screen is still composed underneath.
        if (HeroFullscreen.consumesBack(isFullscreen)) isFullscreen = false
        assertEquals(HeroStageLayout.CARD, HeroFullscreen.layoutOf(isFullscreen))

        // …and back again with the button, which toggles rather than exits.
        isFullscreen = !isFullscreen
        assertEquals(HeroStageLayout.OVERLAY, HeroFullscreen.layoutOf(isFullscreen))
        isFullscreen = !isFullscreen
        assertEquals(HeroStageLayout.CARD, HeroFullscreen.layoutOf(isFullscreen))
    }

    @Test
    fun theFullControlBarBelongsToTheFullscreenLayout() {
        assertFalse("the card shows one pill, not the whole bar", HeroFullscreen.showsFullBar(false))
        assertTrue("the overlay has the height for every control", HeroFullscreen.showsFullBar(true))
    }

    @Test
    fun theScreenKeepsOneMovableStageAndOneBackHandler() {
        val screen = File("src/main/java/com/monkfitness/app/ui/screens/ExerciseScreen.kt")
        assertTrue("ExerciseScreen must be at the module root's path: ${screen.absolutePath}", screen.isFile)
        val text = screen.readText()

        assertEquals(
            "the stage must be one movable slot: a second movableContentOf is a second stage",
            1, Regex("movableContentOf<").findAll(text).count()
        )
        assertEquals(
            "both layouts must invoke the same slot value",
            2, Regex("heroStage\\(exercise, ").findAll(text).count()
        )
        assertEquals(
            "the overlay must be dismissible with system back, and the card must not be",
            1, Regex("BackHandler\\(").findAll(text).count()
        )
        assertTrue(
            "the fullscreen state must survive a configuration change",
            text.contains("var isFullscreen by rememberSaveable { mutableStateOf(false) }")
        )
        assertTrue(
            "the two layouts must be mutually exclusive",
            text.contains("HeroFullscreen.layoutOf(isFullscreen) == HeroStageLayout.OVERLAY")
        )
    }

    @Test
    fun aRefusedStageLeavesTheTwoDMotionRatherThanABlankSlot() {
        val text = File("src/main/java/com/monkfitness/app/ui/screens/ExerciseScreen.kt").readText()

        assertTrue(
            "the stage's own failure has to reach the screen: without `onUnavailable` the hero slot " +
                "keeps the empty surface the claim could not fill",
            Regex("onUnavailable\\s*=\\s*\\{\\s*characterUnavailable\\.value\\s*=\\s*true\\s*\\}")
                .containsMatchIn(text)
        )
        assertTrue(
            "the slot must be chosen by the same rule that gates the live stage",
            text.contains("stage = if (presentsCharacter)")
        )
        assertTrue(
            "the card must hand its slot back to ExerciseHeroMedia's own 2D branch when the stage is gone",
            text.contains("liveCharacter = presentsCharacter")
        )
        assertEquals(
            "the overlay draws the 2D motion itself, because it has no ExerciseHeroMedia to fall back through",
            1, Regex("ExerciseMotionFallback\\(").findAll(text).count()
        )
    }
}
