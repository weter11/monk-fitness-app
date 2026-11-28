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
 * `humanoid_athletic` is a reskin of `humanoid_v2`, never a second rig: the two assets must carry the
 * same 34 joints, in the same order, with the same rest transforms and inverse binds, and differ only
 * in the surface the skin draws.
 */
class AthleticRigTest {

    private fun bytes(path: String): ByteArray {
        val file = File("src/main/assets/$path")
        assertTrue("generated asset missing: ${file.absolutePath}", file.exists())
        return file.readBytes()
    }

    private fun rig(path: String): GltfRig = GltfRig.parse(bytes(path))

    private val baseline: GltfRig get() = rig(CharacterFeature.BASELINE_ASSET_PATH)
    private val athletic: GltfRig get() = rig(CharacterFeature.ASSET_PATH)

    @Test
    fun theAthleticSkinPassesEveryContractCheck() {
        val report = RigAssetValidator.audit(athletic)
        assertTrue("rig contract failures: ${report.summary()}", report.ok)
        assertEquals(34, report.jointCount)
        assertEquals(BoneMap.VISUAL_ONLY.toSet(), report.visualOnly.toSet())
    }

    @Test
    fun bothAssetsBindTheSameJointsInTheSameOrder() {
        val base = baseline
        val reskin = athletic
        val baseNames = base.jointNodes.map { base.nodes[it].name }
        val reskinNames = reskin.jointNodes.map { reskin.nodes[it].name }

        assertEquals("the frozen joint list is the contract the retargeter drives", baseNames, reskinNames)
        assertEquals(34, reskinNames.size)
    }

    @Test
    fun everyJointKeepsItsRestWorldTransform() {
        val base = baseline
        val reskin = athletic
        val baseWorld = base.restWorldTransforms()
        val reskinWorld = reskin.restWorldTransforms()

        for (index in reskin.jointNodes.indices) {
            val name = reskin.nodes[reskin.jointNodes[index]].name
            val expected = baseWorld[base.jointNodes[index]]
            val actual = reskinWorld[reskin.jointNodes[index]]
            for (entry in 0 until 16) {
                assertEquals("$name rest transform entry $entry moved", expected[entry], actual[entry], 1e-6f)
            }
        }
    }

    @Test
    fun everyJointKeepsItsInverseBind() {
        val base = baseline.inverseBinds
        val reskin = athletic.inverseBinds

        assertEquals(base.size, reskin.size)
        for (joint in reskin.indices) {
            for (entry in 0 until 16) {
                assertEquals(
                    "joint $joint inverse bind entry $entry moved",
                    base[joint][entry],
                    reskin[joint][entry],
                    1e-6f
                )
            }
        }
    }

    @Test
    fun theEngineStillResolvesEveryMappedJointOntoTheReskin() {
        val resolved = MonkJointResolver.resolve(athletic)
        assertEquals(BoneMap.byJoint.keys, resolved.keys)
        assertEquals(BoneMap.byJoint.size, resolved.size)
    }

    @Test
    fun theSurfaceIsAthleticRatherThanTheBaseline() {
        val base = baseline
        val reskin = athletic
        assertEquals("the topology is shared, so the triangle budget is identical", base.triangleCount, reskin.triangleCount)
        assertEquals(5, reskin.morphTargetCount)
        assertEquals(base.morphTargetNames, reskin.morphTargetNames)

        val baseBounds = positionBounds(CharacterFeature.BASELINE_ASSET_PATH)
        val reskinBounds = positionBounds(CharacterFeature.ASSET_PATH)
        // Asset X is the lateral axis and Z the front-to-back one: the athletic skin is wider across
        // the arms and deeper through the chest, so both outer bounds move by centimetres.
        assertTrue(
            "lateral bound moved ${reskinBounds[3] - baseBounds[3]} m",
            abs(reskinBounds[3] - baseBounds[3]) > 0.005f
        )
        assertTrue(
            "depth bound moved ${reskinBounds[5] - baseBounds[5]} m",
            abs(reskinBounds[5] - baseBounds[5]) > 0.005f
        )
        assertTrue(
            "the reskin must not be the baseline with a new name",
            bytes(CharacterFeature.ASSET_PATH).contentEquals(bytes(CharacterFeature.BASELINE_ASSET_PATH)).not()
        )
    }

    /** `[minX, minY, minZ, maxX, maxY, maxZ]` from the body primitive's POSITION accessor. */
    private fun positionBounds(path: String): FloatArray {
        val raw = bytes(path)
        val buffer = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        buffer.position(12)
        val jsonLength = buffer.int
        buffer.int
        val jsonBytes = ByteArray(jsonLength)
        buffer.get(jsonBytes)
        val document = JSONObject(String(jsonBytes, Charsets.UTF_8))
        val primitive = document.getJSONArray("meshes").getJSONObject(0).getJSONArray("primitives").getJSONObject(0)
        val accessorIndex = primitive.getJSONObject("attributes").getInt("POSITION")
        val accessor = document.getJSONArray("accessors").getJSONObject(accessorIndex)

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
