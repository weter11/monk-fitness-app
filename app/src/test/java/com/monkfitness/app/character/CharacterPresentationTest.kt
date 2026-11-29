package com.monkfitness.app.character

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The one decision that puts the 3D character on screen instead of the 2D renderer.
 *
 * The first case deliberately reads the build's own flag rather than a literal: it is the assertion
 * that the shipped configuration mounts [com.monkfitness.app.character.CharacterStage] on the active
 * exercise view, so a default that quietly goes back to the procedural rig fails here instead of on
 * a device.
 */
class CharacterPresentationTest {

    @Test
    fun theActiveViewDrawsTheCharacterWithTheShippedBuild() {
        assertTrue(
            "the shipped build must mount the 3D character on the active exercise view",
            CharacterFeature.presentsLiveCharacter(liveCharacter = true, unavailable = false)
        )
    }

    @Test
    fun anOptOutBuildKeepsTheTwoDRenderer() {
        assertFalse(
            CharacterFeature.presentsLiveCharacter(
                liveCharacter = true,
                unavailable = false,
                enabled = false
            )
        )
    }

    @Test
    fun aListOrThumbnailNeverClaimsTheSlot() {
        assertFalse(
            CharacterFeature.presentsLiveCharacter(
                liveCharacter = false,
                unavailable = false,
                enabled = true
            )
        )
    }

    @Test
    fun aFailedLoadFallsBackInsteadOfBlankingTheViewport() {
        assertFalse(
            CharacterFeature.presentsLiveCharacter(
                liveCharacter = true,
                unavailable = true,
                enabled = true
            )
        )
    }
}
