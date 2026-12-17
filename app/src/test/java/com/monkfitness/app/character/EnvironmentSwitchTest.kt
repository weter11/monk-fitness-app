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

        // The default is already drawn, so the steady-frame case needs a location the session is not in.
        assertTrue(switch.apply(CharacterEnvironment.STUDIO))
        repeat(120) {
            assertFalse("frame $it re-applied the location it already drew", switch.apply(CharacterEnvironment.STUDIO))
        }

        assertEquals("one transition for 120 frames", 1, switch.transitions)
        assertEquals("one write for 120 frames", 1, switch.writes)
        assertEquals(listOf(CharacterEnvironment.STUDIO), recorder.applied)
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

        assertFalse(switch.apply(CharacterEnvironment.STUDIO))
        repeat(120) { switch.apply(CharacterEnvironment.STUDIO) }

        assertEquals("a refused location must not be retried every frame", 1, recorder.attempts)
        assertEquals("the transition still happened", 1, switch.transitions)
        assertEquals(0, switch.writes)
        assertTrue("the refusal is named for the readout", switch.refused.contains("studio"))
    }

    @Test
    fun theFirstLocationIsTheMonasteryTerraceAndNotTheClearColour() {
        // A backdrop the eye cannot locate is the same as no backdrop. The default is the terrace:
        // a painted skybox behind generated hills, so the first frame is a place, not grey — and it
        // draws no ceiling, because an outdoor deck has none.
        val environment = CharacterEnvironment.DEFAULT
        assertEquals("terrace", environment.id)
        assertEquals(ShaolinTerracePanorama.ID, environment.panorama)

        val mesh = EnvironmentGeometry.build(environment)
        val names = mesh.parts.map { it.name }
        assertTrue("the default location has no hills: $names", names.contains("Hills"))
        assertTrue("the default location has no parapet: $names", names.contains("Parapet"))
        assertTrue("the default location has no deck: $names", names.contains("Deck"))
        // The sky is the cubemap skybox now, not a generated dome.
        assertFalse("an outdoor terrace must not draw an in-scene sky shell: $names", names.contains("Sky"))
        assertFalse("an outdoor terrace must not draw a ceiling: $names", names.contains("Ceiling"))
    }
}
