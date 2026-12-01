package com.monkfitness.app.character

import com.monkfitness.app.anatomy.MuscleLayer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The driver's skinned-renderable ceiling, measured over the whole wardrobe and every location.
 *
 * The number is a hardware constraint rather than a preference — past it the Adreno 735's render pass
 * faults — so the sweep is over the combinations a user can reach, not over the constants: a new
 * haircut, garment or muscle partition that pushed a frame over the ceiling has to fail here rather
 * than on the handset.
 */
class SceneBudgetTest {

    private val presets = CharacterPreset.entries
    private val locations = CharacterEnvironment.entries

    @Test
    fun noReachableCombinationExceedsTheDriversCeiling() {
        for (preset in presets) {
            val partitions = musclePartitions(preset)
            for (location in locations) {
                for (hair in HairStyle.entries) {
                    for (garment in ApparelSet.entries) {
                        val look = Appearance(hairStyle = hair, apparel = garment)
                        for (mode in SkinMode.entries) {
                            val live = SceneBudget.active(partitions, look, mode)
                            val ceiling = SceneBudget.ceiling(mode)
                            assertTrue(
                                "${preset.id}/${location.id}/${hair.id}/${garment.id}/${mode} drew $live skinned renderables, ceiling $ceiling",
                                live <= ceiling
                            )
                        }
                    }
                }
            }
        }
    }

    @Test
    fun theXrayPassRemovesTheGarmentAndNothingElse() {
        for (hair in HairStyle.entries) {
            for (garment in ApparelSet.entries) {
                val look = Appearance(hairStyle = hair, apparel = garment)
                val normal = SceneBudget.active(2, look, SkinMode.OPAQUE)
                val xray = SceneBudget.active(2, look, SkinMode.XRAY)
                val worn = apparelDraw(garment, SkinMode.OPAQUE) == ApparelDraw.OPAQUE
                assertEquals(
                    "${hair.id}/${garment.id}: the x-ray pass must drop the garment and nothing else",
                    if (worn) 1 else 0,
                    normal - xray
                )
            }
        }
    }

    @Test
    fun theLocationDoesNotChangeTheSkinnedCount() {
        // The room is rigid geometry and ships out of the scene; a location that started adding skinned
        // parts would be the change this asserts against.
        val look = AppearanceDefaults.forPreset(CharacterPreset.DEFAULT)
        val partitionCounts = presets.map { musclePartitions(it) }
        val counts = locations.map { location ->
            location to partitionCounts.map { SceneBudget.active(it, look, SkinMode.OPAQUE) }
        }
        for ((location, perPreset) in counts) {
            assertEquals(
                "${location.id} changed the skinned count across presets: ${counts.map { it.first.id to it.second }}",
                perPreset, partitionCounts.map { SceneBudget.active(it, look, SkinMode.OPAQUE) }
            )
        }
    }

    @Test
    fun aBareLookStillCountsTheBodyAndTheEyes() {
        // A wardrobe with nothing worn must not read zero: the body and the eyes are always drawn, and a
        // count that forgot them would make every ceiling assertion above pass trivially.
        val bare = SceneBudget.active(2, Appearance(), SkinMode.OPAQUE)
        assertEquals(SceneBudget.BODY + 2 + SceneBudget.EYES, bare)
        assertEquals(bare, SceneBudget.active(2, Appearance(), SkinMode.XRAY))
    }

    /** Every partition a preset ships, whether or not the layer is currently shown. */
    private fun musclePartitions(preset: CharacterPreset): Int =
        MuscleLayer.entries.count { preset.muscleAssetPath(it).isNotBlank() }
}
