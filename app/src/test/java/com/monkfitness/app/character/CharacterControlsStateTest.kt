package com.monkfitness.app.character

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The control strip's visibility, which is the whole point of the screen it was added for.
 *
 * A collapsed-by-default strip is what left a device build showing a bare grey figure with nothing on
 * screen to dress it, so "open on first show" is behaviour a test has to hold rather than a layout
 * decision someone can reverse quietly.
 */
class CharacterControlsStateTest {

    @Test
    fun theStripIsOpenUntilTheUserClosesIt() {
        val state = CharacterControlsState()

        assertTrue("the viewport's controls start in reach", state.expanded)
        assertFalse("one tap folds the strip away", state.toggle())
        assertFalse(state.expanded)
        assertTrue("and the same tap brings it back", state.toggle())
    }

    @Test
    fun oneViewportsChoiceDoesNotCloseAnotherViewportsStrip() {
        val active = CharacterControlsState()
        val preview = CharacterControlsState()

        active.toggle()

        assertFalse(active.expanded)
        assertTrue("a second viewport opens with its own strip in reach", preview.expanded)
    }

    @Test
    fun enteringFullscreenOpensTheStripAndLeavingItKeepsTheUsersChoice() {
        val card = CharacterControlsState(expanded = false)
        card.onFullscreenChange(false)
        assertFalse("a strip the user folded on the card stays folded", card.expanded)

        card.toggle()
        assertTrue("the user may open the folded card strip", card.expanded)

        card.onFullscreenChange(true)
        assertTrue("fullscreen has the height, so entering it opens the strip", card.expanded)

        card.onFullscreenChange(false)
        assertTrue("leaving fullscreen must not fold a strip the user opened", card.expanded)
    }

    @Test
    fun aStripFoldedInTheOverlayStaysFoldedOnTheCard() {
        val card = CharacterControlsState(expanded = false)
        card.onFullscreenChange(true)
        card.toggle()
        assertFalse("the user may fold the strip in the overlay", card.expanded)

        card.onFullscreenChange(false)
        assertFalse("leaving fullscreen must not re-open a strip the user folded", card.expanded)

        card.onFullscreenChange(true)
        assertTrue("a second entry still opens it", card.expanded)
    }
}
