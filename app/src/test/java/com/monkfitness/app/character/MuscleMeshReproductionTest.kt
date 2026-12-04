package com.monkfitness.app.character

import com.monkfitness.app.anatomy.AnatomyDefinitionLoader
import com.monkfitness.app.anatomy.MuscleLayer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The checked-in muscle assets are the builder's own output, so CI regenerates both from the atlas,
 * the manifest and the rig and requires them back byte for byte. A stale asset — an export that was
 * not re-run after the atlas or a radius moved — fails here instead of shipping geometry no gate in
 * this repository has measured.
 */
class MuscleMeshReproductionTest {

    @Test
    fun everyShippedMuscleAssetIsWhatTheBuilderWritesToday() {
        val definition = AnatomyDefinitionLoader.load(File(MuscleExportFixture.ANATOMY).readText())
        val atlas = HelperBindSet.read(File(MuscleExportFixture.MANIFEST).readText())

        // One export per distinct asset pair: a preset that reuses another's muscle files did not
        // write them, so the bytes are reproduced once from the body that did.
        val exporters = CharacterPreset.entries.distinctBy { preset ->
            preset.muscleAssetPath(MuscleLayer.SUPERFICIAL) to preset.muscleAssetPath(MuscleLayer.DEEP)
        }
        for (preset in exporters) {
            val rig = File(MuscleExportFixture.bodyPath(preset))
            assertTrue("generated rig missing: ${rig.absolutePath}", rig.isFile)
            val input = MuscleMeshBuild.Input.of(definition, atlas, rig.readBytes(), preset.bindDefinition)
            for (layer in MuscleExportFixture.LAYERS) {
                val built = MuscleMeshBuild.build(input, layer)
                val shipped = File(MuscleExportFixture.assetPath(layer, preset)).readBytes()
                assertEquals(
                    "${preset.id} $layer asset is ${shipped.size} bytes, the builder writes ${built.size}: " +
                        "re-run :tools:anatomy-export:exportMuscles",
                    built.size,
                    shipped.size
                )
                var firstDifference = -1
                for (index in built.indices) {
                    if (built[index] != shipped[index]) {
                        firstDifference = index
                        break
                    }
                }
                assertEquals(
                    "${preset.id} $layer asset does not match the builder from byte $firstDifference",
                    -1,
                    firstDifference
                )
            }
        }
    }

    /** The asset a layer is drawn from is the one the builder writes for it, never the other layer's. */
    @Test
    fun eachLayerIsBuiltIntoItsOwnFile() {
        val input = MuscleMeshBuild.Input.of(
            AnatomyDefinitionLoader.load(File(MuscleExportFixture.ANATOMY).readText()),
            HelperBindSet.read(File(MuscleExportFixture.MANIFEST).readText()),
            File(MuscleExportFixture.bodyPath()).readBytes()
        )
        val superficial = MuscleMeshBuild.build(input, MuscleLayer.SUPERFICIAL)
        val deep = MuscleMeshBuild.build(input, MuscleLayer.DEEP)
        assertTrue("the two partitions must not write the same bytes", !superficial.contentEquals(deep))
    }
}
