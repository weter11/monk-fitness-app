package com.monkfitness.app.character

import com.monkfitness.app.anatomy.AnatomyDefinition
import com.monkfitness.app.anatomy.AnatomyDefinitionLoader
import com.monkfitness.app.anatomy.AnatomyFrame
import com.monkfitness.app.anatomy.AnatomySolver
import com.monkfitness.app.anatomy.MuscleLayer
import com.monkfitness.app.animation.Joint
import com.monkfitness.app.animation.SkeletonPose
import com.monkfitness.app.animation.Vector3
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs

/**
 * A helper's bind is only meaningful against the stance its mesh was clamped in.
 *
 * The manifest is one file for every preset, authored in the arms-down athletic stance, so a body
 * that binds its arms elsewhere (the monk's 41-degree A-pose) used to solve 50 of its 208 superficial
 * helpers to frames the mesh was never built at — up to 446 mm off, drawn as muscle outside the skin.
 * These tests hold the rebind to that: at every preset's OWN rest stance the helper palette must be
 * the identity, which is what leaves the vertices where the exporter put them.
 */
class MuscleHelperBindTest {

    private val definition: AnatomyDefinition = AnatomyDefinitionLoader.load(File(ANATOMY).readText())
    private val atlas = HelperBindSet.read(File(MANIFEST).readText())

    @Test
    fun everyPresetCarriesItsHelpersUndeformedAtItsOwnRestStance() {
        var checked = 0
        for (preset in CharacterPreset.entries) {
            val skeleton = preset.bindDefinition
            val unitsPerMetre = X1Bind.unitsPerMetre(skeleton)
            val solver = AnatomySolver(definition, skeleton, unitsPerMetre.toDouble(), bindPose(skeleton), lanes = 1)
            val rest = AnatomyFrame.of(definition).also { solver.solve(bindPose(skeleton), it) }
            for (layer in MuscleLayer.entries) {
                val authored = atlas.partition(layer)
                val binds = authored.reboundTo(rest, rest.heads, unitsPerMetre)
                val rig = GltfRig.parse(
                    File("src/main/assets/" + preset.muscleAssetPath(layer)).readBytes()
                )
                val skinner = MuscleLayerSkinner(rig, binds, rest.heads, unitsPerMetre, rest.pointCapacity)
                val body = FloatArray(binds.skinJoints * 16)
                val palette = FloatArray(skinner.paletteCount * 16)
                skinner.write(rest, body, palette)

                var worst = 0f
                var worstAt = ""
                var displaced = 0
                for (helper in 0 until binds.helperCount) {
                    val offset = binds.paletteIndex(helper) * 16
                    var delta = 0f
                    for (entry in 0 until 16) {
                        val identity = if (entry % 5 == 0) 1f else 0f
                        delta = maxOf(delta, abs(palette[offset + entry] - identity))
                    }
                    if (delta > IDENTITY_TOLERANCE) displaced++
                    if (delta > worst) {
                        worst = delta
                        worstAt = "${binds.binds[helper].head} station ${binds.binds[helper].station}"
                    }
                }
                checked += binds.helperCount
                assertEquals(
                    "${preset.id} ${layer}: helpers left at the manifest's stance instead of the body's — " +
                        "worst $worst at $worstAt",
                    0, displaced
                )
                assertTrue(
                    "${preset.id} ${layer}: a rest palette within $IDENTITY_TOLERANCE, was $worst at $worstAt",
                    worst < IDENTITY_TOLERANCE
                )
            }
        }
        // Anti-vacuity: the sweep measured the atlas' whole helper population, not an empty partition.
        assertEquals(atlas.helperCount * CharacterPreset.entries.size, checked)
    }

    @Test
    fun theAuthoredStanceStillDeformsTheMonkSoTheGateIsDiscriminating() {
        val skeleton = CharacterPreset.MONK.bindDefinition
        val unitsPerMetre = X1Bind.unitsPerMetre(skeleton)
        val solver = AnatomySolver(definition, skeleton, unitsPerMetre.toDouble(), bindPose(skeleton), lanes = 1)
        val rest = AnatomyFrame.of(definition).also { solver.solve(bindPose(skeleton), it) }
        val binds = atlas.partition(MuscleLayer.SUPERFICIAL)
        val rig = GltfRig.parse(
            File("src/main/assets/" + CharacterPreset.MONK.muscleAssetPath(MuscleLayer.SUPERFICIAL)).readBytes()
        )
        val skinner = MuscleLayerSkinner(rig, binds, rest.heads, unitsPerMetre, rest.pointCapacity)
        val palette = FloatArray(skinner.paletteCount * 16)
        skinner.write(rest, FloatArray(binds.skinJoints * 16), palette)

        var displaced = 0
        var worst = 0f
        for (helper in 0 until binds.helperCount) {
            val offset = binds.paletteIndex(helper) * 16
            var delta = 0f
            for (entry in 0 until 16) {
                delta = maxOf(delta, abs(palette[offset + entry] - if (entry % 5 == 0) 1f else 0f))
            }
            if (delta > IDENTITY_TOLERANCE) displaced++
            worst = maxOf(worst, delta)
        }
        assertTrue("the unrebound manifest must visibly fail the same measurement ($worst)", displaced > 0)
    }

    private fun bindPose(skeleton: com.monkfitness.app.animation.SkeletonDefinition): SkeletonPose {
        val joints = Array(Joint.entries.size) { Vector3() }
        for ((joint, position) in X1Bind.bindJoints(skeleton)) joints[joint.index].set(position)
        return SkeletonPose(joints = joints)
    }

    private companion object {
        const val ANATOMY = "src/main/assets/anatomy/anatomy_v1.json"
        const val MANIFEST = "src/main/assets/anatomy/helpers_v1.json"
        const val IDENTITY_TOLERANCE = 1e-5f
    }
}
