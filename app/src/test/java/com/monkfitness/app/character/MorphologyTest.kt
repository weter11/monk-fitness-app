package com.monkfitness.app.character

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The morphology is the only thing that moves the body between presets, so its contract is narrow:
 * every weight stays inside `0..1`, every control only ever grows the surface, and each control
 * reaches the region its name says it does.
 */
class MorphologyTest {

    private fun weights(morphology: Morphology): FloatArray =
        FloatArray(Morphology.TARGETS).also { morphology.writeWeights(it) }

    @Test
    fun neutralWritesTheAuthoredBuild() {
        assertArrayEquals(FloatArray(Morphology.TARGETS), weights(Morphology.NEUTRAL), 0f)
    }

    @Test
    fun noSettingLeavesTheZeroToOneBand() {
        val steps = listOf(0f, 0.1f, 0.35f, 0.5f, 0.75f, 1f)
        for (mass in steps) for (fat in steps) for (build in steps) {
            val out = weights(Morphology(mass, fat, build))
            for ((slot, weight) in out.withIndex()) {
                assertTrue(
                    "mass=$mass fat=$fat build=$build wrote $weight into slot $slot",
                    weight in 0f..1f
                )
            }
        }
    }

    @Test
    fun noControlEverShrinksTheBody() {
        // Enclosure rests on this: the muscle layer is sculpted against the zero-weight skin, so a
        // control that pulled a weight below the neutral one would pull muscle through it.
        val base = weights(Morphology.NEUTRAL)
        val steps = listOf(0.1f, 0.4f, 1f)
        for (slot in base.indices) {
            for (step in steps) {
                for (setting in listOf(
                    Morphology(muscleMass = step),
                    Morphology(bodyFat = step),
                    Morphology(build = step)
                )) {
                    val raised = weights(setting)[slot]
                    assertTrue("$setting lowered slot $slot to $raised", raised >= base[slot])
                }
            }
        }
    }

    @Test
    fun eachControlReachesTheRegionItsNameNames() {
        val mass = weights(Morphology(muscleMass = 1f))
        assertTrue("muscle mass must widen the shoulder band", mass[Morphology.SHOULDER_WIDTH] > 0f)
        assertTrue("muscle mass must thicken the limbs", mass[Morphology.LIMB_THICKNESS] > 0f)
        assertEquals("muscle mass is not fat", 0f, mass[Morphology.WAIST_WIDTH], 0f)

        val fat = weights(Morphology(bodyFat = 1f))
        assertTrue("body fat must widen the waist", fat[Morphology.WAIST_WIDTH] > 0f)
        assertEquals("body fat does not move the shoulder band", 0f, fat[Morphology.SHOULDER_WIDTH], 0f)
        assertEquals("body fat does not scale the head", 0f, fat[Morphology.HEAD_SCALE], 0f)

        val build = weights(Morphology(build = 1f))
        for (slot in 0 until Morphology.HEAD_SCALE) {
            assertTrue("a build scale grows every region, slot $slot read ${build[slot]}", build[slot] > 0f)
        }
        assertTrue("a build scale grows the head too", build[Morphology.HEAD_SCALE] > 0f)
    }

    @Test
    fun aShorterBufferTakesThePrefixAndKeepsTheTail() {
        val out = FloatArray(Morphology.TARGETS + 2) { -1f }
        val written = Morphology(bodyFat = 1f).writeWeights(out, 3)
        assertEquals("an asset with three targets accepts three weights", 3, written)
        assertEquals("the tail is never written", -1f, out[3], 0f)
        assertTrue("the waist weight landed", out[Morphology.WAIST_WIDTH] > 0f)
    }

    @Test
    fun theCacheTokenSeparatesSettingsAndRepeats() {
        val first = Morphology(muscleMass = 0.4f, bodyFat = 0.2f, build = 0.6f)
        val same = Morphology(muscleMass = 0.4f, bodyFat = 0.2f, build = 0.6f)
        assertEquals(first.id, same.id)
        assertEquals(first, same)
        assertEquals(first.hashCode(), same.hashCode())

        assertNotEquals(first.id, Morphology(muscleMass = 0.5f, bodyFat = 0.2f, build = 0.6f).id)
        assertNotEquals(first.id, Morphology(muscleMass = 0.4f, bodyFat = 0.3f, build = 0.6f).id)
        assertNotEquals(first.id, Morphology(muscleMass = 0.4f, bodyFat = 0.2f, build = 0.7f).id)
    }

    @Test
    fun aSteadySettingWritesOnceAndAFrameAfterItWritesNothing() {
        val writes = ArrayList<Morphology>()
        val switch = MorphologySwitch { next ->
            writes += next
            true
        }

        assertTrue("the first setting reaches the body", switch.apply(Morphology(bodyFat = 0.5f)))
        assertEquals(1, writes.size)

        repeat(30) { assertTrue("a repeat must not write", !switch.apply(Morphology(bodyFat = 0.5f))) }
        assertEquals("a steady setting is one upload, whatever the frame count", 1, writes.size)
        assertEquals(1, switch.transitions)

        assertTrue(switch.apply(Morphology(bodyFat = 0.6f)))
        assertEquals(2, writes.size)
        assertEquals(Morphology(bodyFat = 0.6f), switch.current)
    }

    @Test
    fun theAuthoredBuildIsNeverUploadedBecauseTheAssetAlreadyShipsIt() {
        var writes = 0
        val switch = MorphologySwitch {
            writes++
            true
        }
        assertTrue("zero weights are the asset's own declared weights", !switch.apply(Morphology.NEUTRAL))
        assertEquals(0, writes)
        assertEquals(0, switch.transitions)
    }

    @Test
    fun aRefusedSettingIsRetriedRatherThanRemembered() {
        var allowed = false
        var writes = 0
        val switch = MorphologySwitch {
            writes++
            allowed
        }
        assertTrue("a refused setting did not take", !switch.apply(Morphology(build = 1f)))
        assertEquals(0, switch.transitions)
        assertEquals(Morphology.NEUTRAL, switch.current)

        allowed = true
        assertTrue("the same setting is retried, not skipped", switch.apply(Morphology(build = 1f)))
        assertEquals(2, writes)
        assertEquals(1, switch.transitions)
    }

    @Test
    fun aControlOutsideTheBandIsRefusedRatherThanClamped() {
        assertThrows(IllegalArgumentException::class.java) { Morphology(muscleMass = -0.1f) }
        assertThrows(IllegalArgumentException::class.java) { Morphology(bodyFat = 1.1f) }
        assertThrows(IllegalArgumentException::class.java) { Morphology(build = Float.NaN) }
    }
}
