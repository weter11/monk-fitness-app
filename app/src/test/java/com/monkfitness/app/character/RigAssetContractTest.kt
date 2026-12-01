package com.monkfitness.app.character

import com.monkfitness.app.animation.Joint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The rig contract of `humanoid_v2` — the baseline the shipped athletic skin is a reskin of — measured
 * on the asset in the tree: every required bone present, TRS nodes only, finite inverse binds that
 * invert their rest world, at most four influences, one skinned renderable, and the triangle budget.
 */
class RigAssetContractTest {

    private fun rig(): GltfRig = rig("humanoid_v2.glb")

    private fun rig(name: String): GltfRig {
        val file = File("src/main/assets/characters/$name")
        assertTrue("generated asset missing: ${file.absolutePath}", file.exists())
        return GltfRig.parse(file.readBytes())
    }

    @Test
    fun everyShippedBodyPassesTheContract() {
        // The athletic skins are the ones the app draws; v2 is the baseline they were reskinned from.
        for (name in listOf("humanoid_v2.glb", "humanoid_athletic.glb", "humanoid_female_athletic.glb")) {
            val report = RigAssetValidator.audit(rig(name))
            assertTrue("$name: ${report.summary()}", report.ok)
        }
    }

    @Test
    fun everyShippedBodyCarriesTheFiveTargetsInOrder() {
        for (name in listOf("humanoid_athletic.glb", "humanoid_female_athletic.glb")) {
            val r = rig(name)
            assertEquals(
                "$name targets",
                listOf("ShoulderWidth", "ChestVolume", "WaistWidth", "LimbThickness", "HeadScale"),
                r.morphTargetNames
            )
        }
    }

    @Test
    fun theAppearanceAssetsBindTheBodyPalette() {
        // A hair mesh on a second skeleton deforms silently into garbage; the asset must name ours.
        val body = BoneMap.byJoint.values.toSet() + BoneMap.VISUAL_ONLY.toSet()
        for (name in listOf("appearance_athletic.glb", "appearance_female_athletic.glb")) {
            val asset = AppearanceAsset.read(File("src/main/assets/characters/$name").readBytes())
            assertEquals("$name joints", body, asset.jointNames.toSet())
            assertTrue("$name parts", asset.parts.isNotEmpty())
        }
    }

    @Test
    fun theAssetPassesEveryContractCheck() {
        val report = RigAssetValidator.audit(rig())
        assertTrue("rig contract failures: ${report.summary()}", report.ok)
    }

    @Test
    fun allTwentyThreeMappedBonesAreSkinJoints() {
        val report = RigAssetValidator.audit(rig())
        assertEquals("mapped bones present: ${report.mappedBones}", BoneMap.byJoint.size, report.mappedBones.size)
        assertTrue("missing mapped bones: ${report.missingBones}", report.missingBones.isEmpty())
    }

    @Test
    fun theElevenVisualOnlyJointsAreReportedNotFailed() {
        val report = RigAssetValidator.audit(rig())
        assertEquals("23 mapped + 11 visual-only skin joints", 34, report.jointCount)
        assertEquals(BoneMap.VISUAL_ONLY.toSet(), report.visualOnly.toSet())
        assertTrue("a visual-only joint must never be a failure", report.ok)
    }

    @Test
    fun theSkinIsFourInfluencesAtMostAndOneRenderable() {
        val report = RigAssetValidator.audit(rig())
        assertTrue("influences per vertex ${report.maxInfluencesPerVertex}", report.maxInfluencesPerVertex in 1..4)
        assertEquals(1, report.skinnedRenderables)
        assertTrue("finite inverse binds", report.nonFiniteInverseBinds.isEmpty())
        assertTrue("TRS nodes only, no raw matrix: ${report.matrixNodes}", report.matrixNodes.isEmpty())
        assertTrue("no duplicate node names", report.duplicateNames.isEmpty())
    }

    @Test
    fun theMorphTargetsKeepTheirNamesAndOrder() {
        val rig = rig()
        assertEquals(5, rig.morphTargetCount)
        assertEquals(
            listOf("ShoulderWidth", "ChestVolume", "WaistWidth", "LimbThickness", "HeadScale"),
            rig.morphTargetNames
        )
    }

    @Test
    fun theRigCarriesTheScapulaPairTheEngineDrives() {
        val rig = rig()
        val resolved = MonkJointResolver.resolve(rig)
        assertEquals("every mapped joint resolves onto the rig", BoneMap.byJoint.keys, resolved.keys)
        assertTrue(Joint.SCAPULA_A in resolved && Joint.SCAPULA_P in resolved)
    }
}
