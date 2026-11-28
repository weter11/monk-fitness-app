package com.monkfitness.app.character

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

/**
 * Every preset is a reskin of `humanoid_v2`, never a second rig: each body carries the same 34 joints,
 * in the same order, with the same rest transforms and inverse binds, and differs only in the surface
 * the skin draws. A preset that re-authored a bone would retarget differently under all 66 exercise
 * animations, and the failure would look like a broken pose rather than a broken asset.
 */
class PresetRigTest {

    private fun bytes(path: String): ByteArray {
        val file = File("src/main/assets/$path")
        assertTrue("generated asset missing: ${file.absolutePath}", file.exists())
        return file.readBytes()
    }

    private fun rig(path: String): GltfRig = GltfRig.parse(bytes(path))

    private val baseline: GltfRig get() = rig(CharacterFeature.BASELINE_ASSET_PATH)

    @Test
    fun everyPresetPassesTheRigContractAndItsOwnAssetIsDrawn() {
        for (preset in CharacterPreset.entries) {
            val body = rig(preset.bodyAssetPath)
            val report = RigAssetValidator.audit(body)
            assertTrue("${preset.id} rig contract failures: ${report.summary()}", report.ok)
            assertEquals("${preset.id} joint count", 34, report.jointCount)
            assertEquals("${preset.id} visual-only bones", BoneMap.VISUAL_ONLY.toSet(), report.visualOnly.toSet())
            assertTrue(
                "${preset.id} must not be the baseline under a new name",
                !bytes(preset.bodyAssetPath).contentEquals(bytes(CharacterFeature.BASELINE_ASSET_PATH))
            )
        }
    }

    @Test
    fun everyPresetBindsTheBaselineJointsInTheSameOrder() {
        val base = baseline
        val baseNames = base.jointNodes.map { base.nodes[it].name }
        assertEquals("the frozen joint list is the contract the retargeter drives", 34, baseNames.size)

        for (preset in CharacterPreset.entries) {
            val body = rig(preset.bodyAssetPath)
            val names = body.jointNodes.map { body.nodes[it].name }
            assertEquals("${preset.id} joint order", baseNames, names)
        }
    }

    @Test
    fun everyPresetKeepsItsRestWorldTransformAndInverseBind() {
        val base = baseline
        val baseWorld = base.restWorldTransforms()
        for (preset in CharacterPreset.entries) {
            val body = rig(preset.bodyAssetPath)
            val world = body.restWorldTransforms()
            for (index in body.jointNodes.indices) {
                val name = body.nodes[body.jointNodes[index]].name
                val expected = baseWorld[base.jointNodes[index]]
                val actual = world[body.jointNodes[index]]
                for (entry in 0 until 16) {
                    assertEquals(
                        "${preset.id} $name rest transform entry $entry moved",
                        expected[entry],
                        actual[entry],
                        1e-6f
                    )
                }
                for (entry in 0 until 16) {
                    assertEquals(
                        "${preset.id} $name inverse bind entry $entry moved",
                        base.inverseBinds[index][entry],
                        body.inverseBinds[index][entry],
                        1e-6f
                    )
                }
            }
        }
    }

    @Test
    fun everyPresetResolvesEveryMappedJoint() {
        for (preset in CharacterPreset.entries) {
            val resolved = MonkJointResolver.resolve(rig(preset.bodyAssetPath))
            assertEquals("${preset.id} resolved joints", BoneMap.byJoint.keys, resolved.keys)
            assertEquals(BoneMap.byJoint.size, resolved.size)
        }
    }

    @Test
    fun everyPresetDeclaresTheMorphTargetsTheMorphologyWrites() {
        // The weights are addressed by slot, so a preset that renamed or reordered a target would take
        // a body-fat fraction into the shoulder band without anything failing to compile.
        val expected = List(Morphology.TARGETS) { targetName(it) }
        for (preset in CharacterPreset.entries) {
            val body = rig(preset.bodyAssetPath)
            assertEquals("${preset.id} morph target count", Morphology.TARGETS, body.morphTargetCount)
            assertEquals("${preset.id} morph target names", expected, body.morphTargetNames)
        }
    }

    @Test
    fun theFemaleSkinIsTheAthleticTopologyAtFemaleProportions() {
        val athletic = rig(CharacterPreset.MALE_ATHLETIC.bodyAssetPath)
        val female = rig(CharacterPreset.FEMALE_ATHLETIC.bodyAssetPath)

        assertEquals("the topology is shared, so the triangle budget is identical", athletic.triangleCount, female.triangleCount)

        val athleticBounds = positionBounds(CharacterPreset.MALE_ATHLETIC.bodyAssetPath)
        val femaleBounds = positionBounds(CharacterPreset.FEMALE_ATHLETIC.bodyAssetPath)

        // Lateral is the shoulder line, Z the front-to-back depth: the female narrower across the
        // girdle and shallower through the chest, on the same skeleton and therefore the same height.
        assertTrue(
            "female lateral bound ${femaleBounds[3]} m is not clear of the athletic ${athleticBounds[3]} m",
            athleticBounds[3] - femaleBounds[3] > 0.005f
        )
        val athleticDepth = athleticBounds[5] - athleticBounds[2]
        val femaleDepth = femaleBounds[5] - femaleBounds[2]
        assertTrue(
            "female depth ${femaleDepth} m is not shallower than the athletic ${athleticDepth} m",
            athleticDepth - femaleDepth > 0.001f
        )
        assertEquals("the crown is a joint, so both presets end at the same height", athleticBounds[4], femaleBounds[4], 1e-5f)
    }

    /**
     * X-ray is one ubershader instance swapped onto the body's primitive, and it is refused unless the
     * body carries exactly the attributes its own instance declares and the opaque material it was
     * cloned from writes depth. Both are properties of the asset, so both are checked per preset.
     */
    @Test
    fun everyPresetCarriesTheSurfaceTheXrayInstanceCanBeSwappedOnto() {
        for (preset in CharacterPreset.entries) {
            val root = document(preset.bodyAssetPath)
            val primitive = root.getJSONArray("meshes").getJSONObject(0)
                .getJSONArray("primitives").getJSONObject(0)
            val attributes = primitive.getJSONObject("attributes").keys().asSequence().toSet()
            assertEquals(
                "${preset.id} skin attributes",
                setOf("POSITION", "NORMAL", "TEXCOORD_0", "JOINTS_0", "WEIGHTS_0"),
                attributes
            )

            val material = root.getJSONArray("materials").getJSONObject(primitive.getInt("material"))
            assertEquals("${preset.id} body material", "Skin", material.getString("name"))
            assertTrue(
                "${preset.id} body must ship opaque: the translucent pass is a runtime instance",
                !material.has("alphaMode") || material.getString("alphaMode") == "OPAQUE"
            )
            assertTrue(
                "${preset.id} body must not be double sided, or the X-ray pass draws its interior",
                !material.optBoolean("doubleSided", false)
            )
        }
    }

    private fun targetName(slot: Int): String = when (slot) {
        Morphology.SHOULDER_WIDTH -> "ShoulderWidth"
        Morphology.CHEST_VOLUME -> "ChestVolume"
        Morphology.WAIST_WIDTH -> "WaistWidth"
        Morphology.LIMB_THICKNESS -> "LimbThickness"
        else -> "HeadScale"
    }

    /** The GLB's JSON chunk, which carries every material and accessor fact these gates read. */
    private fun document(path: String): JSONObject {
        val buffer = ByteBuffer.wrap(bytes(path)).order(ByteOrder.LITTLE_ENDIAN)
        buffer.position(12)
        val jsonLength = buffer.int
        buffer.int
        val jsonBytes = ByteArray(jsonLength)
        buffer.get(jsonBytes)
        return JSONObject(String(jsonBytes, Charsets.UTF_8))
    }

    /** `[minX, minY, minZ, maxX, maxY, maxZ]` from the body primitive's POSITION accessor. */
    private fun positionBounds(path: String): FloatArray {
        val root = document(path)
        val primitive = root.getJSONArray("meshes").getJSONObject(0).getJSONArray("primitives").getJSONObject(0)
        val accessorIndex = primitive.getJSONObject("attributes").getInt("POSITION")
        val accessor = root.getJSONArray("accessors").getJSONObject(accessorIndex)

        val bounds = FloatArray(6)
        val min = accessor.getJSONArray("min")
        val max = accessor.getJSONArray("max")
        for (axis in 0 until 3) {
            bounds[axis] = min.getDouble(axis).toFloat()
            bounds[axis + 3] = max.getDouble(axis).toFloat()
        }
        return bounds
    }
}
