package com.monkfitness.app.character

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The location guard: a tap writes the lights and one set of parts, and a frame that asks for the
 * location already drawn writes nothing at all. That is the whole cost model of the backdrop — the
 * chips fire on every tap and a rebuilt session re-applies the location it already has.
 */
class EnvironmentSwitchTest {

    /** Records what reached the stage; [accepts] models a location whose geometry refused to build. */
    private class Recorder(private val accepts: (CharacterEnvironment) -> Boolean = { true }) : EnvironmentTarget {
        val applied = ArrayList<CharacterEnvironment>()
        var attempts = 0
            private set

        override fun apply(environment: CharacterEnvironment): Boolean {
            attempts++
            if (!accepts(environment)) return false
            applied += environment
            return true
        }
    }

    @Test
    fun theFirstApplyOfTheDefaultWritesNothing() {
        val recorder = Recorder()
        val switch = EnvironmentSwitch(recorder)

        assertFalse("the session starts in the default location", switch.apply(CharacterEnvironment.DEFAULT))

        assertEquals(0, recorder.attempts)
        assertEquals(0, switch.transitions)
        assertEquals(0, switch.writes)
    }

    @Test
    fun aSteadyFrameWritesNothing() {
        val recorder = Recorder()
        val switch = EnvironmentSwitch(recorder)

        assertTrue(switch.apply(CharacterEnvironment.OUTDOOR_TERRACE))
        repeat(120) {
            assertFalse("frame $it re-applied the location it already drew", switch.apply(CharacterEnvironment.OUTDOOR_TERRACE))
        }

        assertEquals("one transition for 120 frames", 1, switch.transitions)
        assertEquals("one write for 120 frames", 1, switch.writes)
        assertEquals(listOf(CharacterEnvironment.OUTDOOR_TERRACE), recorder.applied)
    }

    @Test
    fun eachChipIsOneTransitionAndTheFramesBetweenCostNothing() {
        val recorder = Recorder()
        val switch = EnvironmentSwitch(recorder, CharacterEnvironment.STUDIO)

        assertTrue(switch.apply(CharacterEnvironment.TRAINING_LOFT))
        repeat(30) { switch.apply(CharacterEnvironment.TRAINING_LOFT) }
        assertTrue(switch.apply(CharacterEnvironment.OUTDOOR_TERRACE))
        repeat(30) { switch.apply(CharacterEnvironment.OUTDOOR_TERRACE) }

        assertEquals(2, switch.transitions)
        assertEquals(2, switch.writes)
        assertEquals(
            listOf(CharacterEnvironment.TRAINING_LOFT, CharacterEnvironment.OUTDOOR_TERRACE),
            recorder.applied
        )
    }

    @Test
    fun aRefusedLocationIsAskedForOnceAndCostsNoWrite() {
        val recorder = Recorder(accepts = { it == CharacterEnvironment.DEFAULT })
        val switch = EnvironmentSwitch(recorder)

        assertFalse(switch.apply(CharacterEnvironment.OUTDOOR_TERRACE))
        repeat(120) { switch.apply(CharacterEnvironment.OUTDOOR_TERRACE) }

        assertEquals("a refused location must not be retried every frame", 1, recorder.attempts)
        assertEquals("the transition still happened", 1, switch.transitions)
        assertEquals(0, switch.writes)
        assertTrue("the refusal is named for the readout", switch.refused.contains("terrace"))
    }

    @Test
    fun theFirstLocationIsAnEnclosedRoomAndNotTheClearColour() {
        // A backdrop the eye cannot locate is the same as no backdrop: the default has to put a
        // ceiling over the figure, because a body against the renderer's clear colour reads as grey.
        val mesh = EnvironmentGeometry.build(CharacterEnvironment.DEFAULT)
        val lid = mesh.parts.firstOrNull { part ->
            part.minY >= 4f && (0 until part.normals.size step 3).all { part.normals[it + 1] < 0f }
        }
        assertTrue(
            "the default location has no ceiling: ${mesh.parts.map { it.name }}",
            lid != null
        )
        assertTrue(
            "the default location's ceiling is above the corridor the figure moves in",
            lid!!.minY > 2.4f
        )
    }
}
