package com.monkfitness.app.character

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The contraction channel's contract, measured rather than asserted by name: a weight is a bounded,
 * monotone function of one solved joint angle, and a bulge can close the export's clearance but never
 * cross it.
 */
class MuscleContractionTest {

    private val channels = ContractionChannel.entries

    private fun angles(vararg perChannel: Float): FloatArray {
        val out = FloatArray(channels.size * MuscleContraction.SIDE_COUNT)
        for (index in out.indices) out[index] = perChannel[index % perChannel.size]
        return out
    }

    @Test
    fun everyWeightStaysInsideTheUnitIntervalForAnyAngle() {
        val contraction = MuscleContraction()
        val sweep = floatArrayOf(
            Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY,
            -720f, -180f, -1f, 0f, 1f, 12f, 60f, 120f, 180f, 360f, 720f
        )
        for (degrees in sweep) {
            contraction.update(angles(degrees))
            for (channel in channels) {
                for (side in 0 until MuscleContraction.SIDE_COUNT) {
                    val weight = contraction.weight(channel, side)
                    assertTrue("$channel/$side weight $weight at $degrees", weight.isFinite())
                    assertTrue("$channel/$side weight $weight at $degrees", weight in 0f..1f)
                }
            }
        }
    }

    @Test
    fun fullExtensionIsZeroAndPeakFlexionReachesTheChannelGain() {
        val contraction = MuscleContraction()
        for (channel in channels) {
            val atRest = MuscleContraction.smoothstep(MuscleContraction.travel(channel, channel.restDegrees))
            val atPeak = MuscleContraction.smoothstep(
                MuscleContraction.travel(channel, channel.restDegrees + channel.spanDegrees)
            )
            assertEquals("$channel at rest", 0f, atRest, 0f)
            assertEquals("$channel at peak", 1f, atPeak, 0f)
            // Before the joint leaves extension there is nothing to engage.
            val below = MuscleContraction.smoothstep(
                MuscleContraction.travel(channel, channel.restDegrees - channel.spanDegrees)
            )
            assertEquals("$channel below rest", 0f, below, 0f)
        }
        contraction.update(angles(channels.first().restDegrees + channels.first().spanDegrees))
        assertEquals(channels.first().gain, contraction.weight(channels.first(), 0), 1e-6f)
    }

    @Test
    fun weightNeverFallsAsFlexionGrows() {
        val contraction = MuscleContraction()
        val previous = FloatArray(channels.size) { -1f }
        val span = channels.maxOf { it.restDegrees + it.spanDegrees } + 20f
        var steps = 0
        var degrees = 0f
        while (degrees <= span) {
            contraction.update(angles(degrees))
            for (channel in channels) {
                val weight = contraction.weight(channel, 0)
                assertTrue("$channel fell at $degrees", weight >= previous[channel.ordinal] - 1e-6f)
                previous[channel.ordinal] = weight
            }
            steps++
            degrees += 5f
        }
        assertTrue("the sweep ran", steps > 10)
        // Every channel reached its own gain by the top of the sweep.
        for (channel in channels) {
            assertEquals("$channel at the top", channel.gain, previous[channel.ordinal], 1e-6f)
        }
    }

    @Test
    fun eachChannelIsMonotoneOnItsOwnAngle() {
        for (channel in channels) {
            var previous = -1f
            var degrees = channel.restDegrees - 10f
            val end = channel.restDegrees + channel.spanDegrees + 10f
            while (degrees <= end) {
                val weight = MuscleContraction.smoothstep(MuscleContraction.travel(channel, degrees))
                assertTrue("$channel fell at $degrees", weight >= previous - 1e-6f)
                previous = weight
                degrees += 1f
            }
            // The eased fraction saturates at one past the span; the channel's gain is applied on top.
            assertEquals("$channel saturates", 1f, previous, 1e-6f)
        }
    }

    @Test
    fun anAntagonistEngagesLessThanItsAgonist() {
        assertTrue(ContractionChannel.ELBOW_CO.gain < ContractionChannel.ELBOW.gain)
        val contraction = MuscleContraction()
        contraction.update(angles(120f))
        assertTrue(contraction.weight(ContractionChannel.ELBOW_CO, 0) < contraction.weight(ContractionChannel.ELBOW, 0))
    }

    @Test
    fun anUnnamedBoneContributesNothingRatherThanANaNVertex() {
        val contraction = MuscleContraction()
        val unknown = FloatArray(channels.size * MuscleContraction.SIDE_COUNT) { Float.NaN }
        assertEquals(0, contraction.update(unknown))
        for (index in contraction.weights.indices) {
            assertEquals(0f, contraction.weights[index], 0f)
        }
    }

    @Test
    fun aHeldAngleRewritesNothing() {
        val contraction = MuscleContraction()
        assertTrue(contraction.update(angles(60f)) > 0)
        assertEquals(0, contraction.update(angles(60f)))
        // ...and the weight the held frame carries is the function's own value, not a lagging copy.
        for (channel in channels) {
            assertEquals(
                channel.gain * MuscleContraction.smoothstep(MuscleContraction.travel(channel, 60f)),
                contraction.weight(channel, 0),
                1e-6f
            )
        }
    }

    @Test
    fun theBulgeNeverExceedsTheClearanceTheExportLeft() {
        val clearance = MuscleContraction.EXPORT_INSET_METRES
        val values = floatArrayOf(-5f, 0f, 0.25f, 0.5f, 1f, 2f, Float.NaN, Float.POSITIVE_INFINITY)
        for (weight in values) {
            for (bellyness in values) {
                val bulge = MuscleContraction.bulgeMetres(weight, bellyness, clearance)
                assertTrue("bulge $bulge at $weight/$bellyness", bulge.isFinite())
                assertTrue("bulge $bulge at $weight/$bellyness", bulge in 0f..clearance)
            }
        }
        // The tendon ends are ivory, so they stay where the export put them.
        assertEquals(0f, MuscleContraction.bulgeMetres(1f, 0f, clearance), 0f)
        assertEquals(clearance, MuscleContraction.bulgeMetres(1f, 1f, clearance), 1e-9f)
    }

    @Test
    fun aSectionIsRebuiltFromTheAuthoredVerticesAndRestoredByWeightZero() {
        // Two sections of four vertices, laid out back to back, with a normal per vertex pointing +X.
        val layout = MuscleSectionLayout.ofSizes(listOf(4 to 6, 4 to 6))
        val bind = FloatArray(8 * 3) { index -> index.toFloat() }
        val normals = FloatArray(8 * 3) { index -> if (index % 3 == 0) 1f else 0f }
        val bellyness = FloatArray(8) { if (it < 4) 1f else 0f }
        val geometry = MuscleSectionGeometry(bind, normals, bellyness, layout.slices)

        assertTrue(geometry.setWeight(0, 1f))
        val push = MuscleContraction.EXPORT_INSET_METRES
        for (vertex in 0 until 4) {
            assertEquals(bind[vertex * 3] + push, geometry.positions[vertex * 3], 1e-7f)
            assertEquals(bind[vertex * 3 + 1], geometry.positions[vertex * 3 + 1], 1e-7f)
        }
        // The tendon section carries bellyness 0, so it does not move at all.
        assertTrue(geometry.setWeight(1, 1f))
        for (index in 12 until 24) {
            assertEquals(bind[index], geometry.positions[index], 0f)
        }
        // Clearing a weight restores the export's own vertices, bit for bit.
        assertTrue(geometry.setWeight(0, 0f))
        for (index in 0 until 12) {
            assertEquals(bind[index], geometry.positions[index], 0f)
        }
        // A repeat of the weight already applied is not a rewrite.
        geometry.setWeight(0, 1f)
        assertFalse(geometry.setWeight(0, 1f))
    }

    @Test
    fun aWeightThatCannotBeFiniteLeavesTheVerticesWhereTheExportPutThem() {
        val layout = MuscleSectionLayout.ofSizes(listOf(4 to 6))
        val bind = FloatArray(12) { it * 0.5f }
        val normals = FloatArray(12) { index -> if (index % 3 == 2) 1f else 0f }
        val bellyness = FloatArray(4) { 1f }
        val geometry = MuscleSectionGeometry(bind, normals, bellyness, layout.slices)
        // A live weight, then a weight that is no number at all: the section returns to the export.
        assertTrue(geometry.setWeight(0, 1f))
        assertTrue(geometry.setWeight(0, Float.NaN))
        for (index in bind.indices) {
            assertTrue("vertex $index is finite", geometry.positions[index].isFinite())
            assertEquals(bind[index], geometry.positions[index], 1e-9f)
        }
    }

    @Test
    fun eachMuscleTheAtlasCarriesHasAChannelAndEachSectionKeyResolves() {
        val atlas = com.monkfitness.app.anatomy.AnatomyDefinitionLoader.load(
            java.io.File("src/main/assets/anatomy/anatomy_v1.json").readText()
        )
        var mapped = 0
        for (muscle in atlas.muscles) {
            val channel = MuscleContractionMap.channelOf(muscle.id)
            if (channel == null) continue
            mapped++
            for (side in listOf("A", "P")) {
                assertTrue(
                    "${muscle.id}_$side resolves",
                    MuscleContractionMap.sectionIndexOf("${muscle.id}_$side") >= 0
                )
            }
        }
        assertTrue("the atlas maps $mapped muscles", mapped >= 30)
        assertEquals(-1, MuscleContractionMap.sectionIndexOf("not_a_muscle_A"))
        assertEquals(-1, MuscleContractionMap.sectionIndexOf("biceps_brachii"))
    }
}
