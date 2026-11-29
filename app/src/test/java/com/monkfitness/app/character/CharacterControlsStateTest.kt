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
}
