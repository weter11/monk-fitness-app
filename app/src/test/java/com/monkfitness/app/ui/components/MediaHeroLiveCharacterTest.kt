package com.monkfitness.app.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The hero's live-character slot: the workout session and the posture routine draw the same 3D stage
 * the exercise screen does, and a stage that refuses falls back to the 2D motion instead of leaving
 * the box it could not fill empty.
 *
 * A Compose UI test cannot run on this host — no Robolectric, no instrumentation source set — so what
 * is asserted is the shape the composable is built from: one slot, one controller that is decided by
 * [com.monkfitness.app.character.CharacterFeature.presentsLiveCharacter], a latch on the refusal, and
 * exactly one stage composition per screen.
 */
class MediaHeroLiveCharacterTest {

    private fun source(path: String): String {
        val file = File("src/main/java/com/monkfitness/app/ui/components/$path")
        assertTrue("$path must be at the module root's path: ${file.absolutePath}", file.isFile)
        return file.readText()
    }

    private fun screen(path: String): String {
        val file = File("src/main/java/com/monkfitness/app/ui/screens/$path")
        assertTrue("$path must be at the module root's path: ${file.absolutePath}", file.isFile)
        return file.readText()
    }

    /**
     * One top-level function's body, closed by brace depth. A contract on a single composable must not be
     * satisfiable by the same text in a neighbour's body.
     */
    private fun functionBody(text: String, name: String): String {
        val start = text.indexOf("fun $name(")
        assertTrue("$name must still be declared", start >= 0)
        val open = text.indexOf('{', start)
        var depth = 0
        for (index in open until text.length) {
            when (text[index]) {
                '{' -> depth += 1
                '}' -> {
                    depth -= 1
                    if (depth == 0) return text.substring(open, index + 1)
                }
            }
        }
        throw AssertionError("$name must close its body")
    }

    @Test
    fun theHeroTakesAStageSlotAndAFallbackThatCannotBlankIt() {
        val text = source("MediaHero.kt")

        assertTrue(
            "the hero needs a stage slot to draw a caller-owned live viewport",
            text.contains("stage: (@Composable (Modifier) -> Unit)? = null")
        )
        assertTrue(
            "the hero needs the same live-character flag the exercise screen's hero takes",
            text.contains("liveCharacter: Boolean = false")
        )
        assertTrue(
            "the fallback must be reported to the caller so a screen can react to it",
            text.contains("onUnavailable: (String) -> Unit = {}")
        )
        assertTrue(
            "the live branch must be decided by the shared rule, not by a second copy of it",
            text.contains("CharacterFeature.presentsLiveCharacter(liveCharacter, characterUnavailable)")
        )
        assertEquals(
            "the hero must compose exactly one live stage",
            1, Regex("CharacterStage\\(").findAll(text).count()
        )
        assertTrue(
            "a refusal must be latched, or a new composition retries an engine that already refused",
            text.contains("rememberSaveable(exercise?.id) { mutableStateOf(false) }")
        )
        assertTrue(
            "the stage slot must replace the 2D body rather than sit beside it",
            text.contains("presentsCharacter && stage != null -> stage(Modifier.fillMaxSize())")
        )
    }

    @Test
    fun theWorkoutAndPostureHeroesEachComposeOneStageAndTakeTheFullscreenRules() {
        for (path in listOf("ProgramSessionScreen.kt", "PostureSessionScreen.kt")) {
            val text = screen(path)

            assertEquals(
                "$path must compose the stage through one movable slot: a second slot is a second stage",
                1, Regex("movableContentOf<").findAll(text).count()
            )
            assertTrue("$path must route the hero through the shared rule", text.contains("presentsLiveCharacter("))
            assertTrue("$path must hand the hero its stage", text.contains("stage = if ("))
            assertTrue("$path must pass the live flag where the stage is not the card's", text.contains("liveCharacter = "))
            assertTrue(
                "$path must let system back close the overlay",
                text.contains("BackHandler(enabled = HeroFullscreen.consumesBack(")
            )
            assertTrue(
                "$path must draw the full-bleed stage only while the overlay is open",
                text.contains("HeroFullscreen.showsFullBar(")
            )
            assertEquals(
                "$path must not compose a second stage beside the movable one",
                1, Regex("CharacterStage\\(").findAll(text).count()
            )
        }
    }

    @Test
    fun theLiveHeroKeepsOneFullscreenEntryAndDropsTheCornerExpandButton() {
        val text = source("MediaHero.kt")

        assertFalse(
            "a top-start corner button is a second fullscreen entry beside the stage's own toggle",
            text.contains("Alignment.TopStart")
        )
        assertFalse(
            "the hero must not draw a fullscreen icon itself: the stage's toggle is the one entry point",
            text.contains("ic_fullscreen")
        )
        assertFalse(
            "the branch that drew the corner button is what duplicated the toggle",
            text.contains("expandByButton")
        )
        assertTrue(
            "the card's tap-expand must stand down whenever the 3D stage owns the surface",
            text.contains("if (onExpand != null && !presentsCharacter) {")
        )
    }

    @Test
    fun theExpandedDemoNeverClaimsTheStageTheCardBehindItOwns() {
        val body = functionBody(screen("ProgramSessionScreen.kt"), "ExpandedDemo")

        assertTrue(
            "the dialog's demo must be the 2D motion, or its claim is refused while the card's stage runs",
            body.contains("liveCharacter = false")
        )
        assertFalse(
            "a second live claim in the dialog is exactly the collision this test exists to catch",
            body.contains("liveCharacter = true")
        )
        assertFalse("the dialog must not compose a stage of its own", body.contains("CharacterStage("))
    }

    @Test
    fun theFocusHeroIsTheActiveExerciseAndNothingElse() {
        val text = screen("ProgramSessionScreen.kt")

        assertTrue(
            "the focus hero must be the exercise being performed, not the next or the last one",
            text.contains("val heroDemo = current?.let { exercise -> exerciseOf(exercise.exerciseId) }")
        )
        assertTrue(
            "the hero must give up its stage while the overlay owns it, so no card retries the claim",
            text.contains("stage = if (fullscreen) null else stage")
        )
    }
}
