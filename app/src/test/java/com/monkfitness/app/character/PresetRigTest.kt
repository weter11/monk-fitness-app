package com.monkfitness.app.character

import com.monkfitness.app.animation.PoseContext
import com.monkfitness.app.animation.PoseMetadata
import com.monkfitness.app.animation.PivotType
import com.monkfitness.app.animation.EnvironmentDefinition
import com.monkfitness.app.animation.Side
import com.monkfitness.app.animation.SkeletonPipeline
import com.monkfitness.app.animation.SkeletonPose
import com.monkfitness.app.animation.SupportDefinition
import com.monkfitness.app.poses.StandingPreviewPose
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

/**
 * Every preset is a reskin of `humanoid_v2`, never a second rig: each body carries the same 34 frozen
 * joints first, then the same articulated digit joints, with the same rest transforms and inverse
 * binds, and differs only in the surface the skin draws. A preset that re-authored a bone would retarget differently under all 66 exercise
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
            assertEquals("${preset.id} joint count", preset.jointCount, report.jointCount)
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
            assertEquals(
                "${preset.id} must start with the frozen joint list the retargeter drives",
                baseNames,
                names.take(baseNames.size)
            )
            // Every preset shares the 52 rig joints exactly; a preset with cloth appends bones of its
            // own after them, which the muscle palette's 34-joint prefix and the wardrobe never see.
            assertEquals(
                "${preset.id} appends past the shared rig",
                rig(CharacterPreset.MALE_ATHLETIC.bodyAssetPath).jointNodes
                    .map { rig(CharacterPreset.MALE_ATHLETIC.bodyAssetPath).nodes[it].name },
                names.take(CharacterPreset.BASE_JOINTS)
            )
            assertEquals(
                "${preset.id} declares the cloth bones it owns",
                preset.appendedBones,
                names.size - CharacterPreset.BASE_JOINTS
            )
        }
    }

    @Test
    fun everyPresetKeepsItsRestWorldTransformAndInverseBind() {
        val base = baseline
        val baseWorld = base.restWorldTransforms()
        for (preset in CharacterPreset.entries) {
            val body = rig(preset.bodyAssetPath)
            val world = body.restWorldTransforms()
            // A preset that authors a bone its surface was built around may move it; everything the
            // asset does not author must still be the baseline's byte for byte.
            val moved = movedPivots(preset)
            val carriedNames = if (moved.isEmpty()) emptySet() else carried(body, moved)
            if (moved.isNotEmpty()) {
                // An exemption that hides nothing is a stale claim: each authored bone must differ.
                val names = body.jointNodes.map { body.nodes[it].name }
                for (name in moved) {
                    val index = names.indexOf(name)
                    assertTrue("${preset.id} authors $name, but the bone is missing", index >= 0)
                    val actual = world[body.jointNodes[index]]
                    val expected = baseWorld[base.jointNodes[index]]
                    assertTrue(
                        "${preset.id} $name is exempt from the shared rig but did not move",
                        (0 until 16).any { abs(expected[it] - actual[it]) > 1e-4f }
                    )
                }
            }
            // The baseline predates the articulated digits, so only the shared prefix is comparable.
            for (index in 0 until minOf(base.jointNodes.size, body.jointNodes.size)) {
                val name = body.nodes[body.jointNodes[index]].name
                if (name in moved || name in carriedNames) continue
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

    /**
     * Bones the monk's asset authors rather than inherits, within the shared 34-bone prefix: the
     * neck/head chain its own bind moves (the pivot is at the skull's base, not the brow) and each
     * arm's chain from the elbow down, which hangs in MPFB's own A-pose instead of straight down.
     * Everything else in the prefix stays the baseline's byte for byte, and each name here must
     * actually differ. The digits past the prefix are appended and the baseline has no row to
     * compare them with.
     */
    private val MONK_AUTHORED = setOf(
        "Neck", "Head", "HeadTop_End",
        "LeftForeArm", "LeftHand", "LeftHandThumb", "LeftHandIndex", "LeftHandMiddle",
        "LeftHandRing", "LeftHandPinky",
        "RightForeArm", "RightHand", "RightHandThumb", "RightHandIndex", "RightHandMiddle",
        "RightHandRing", "RightHandPinky"
    )

    /**
     * The regenerated athletic asset mirrors the right-hand digits onto its own −x side. HEAD's
     * baseline pre-dates that fix and still authors both hands at the same +x offsets, so these five
     * are the joints the corrected preset no longer shares with the baseline. Each must actually
     * differ (asserted above) so a stale exemption cannot hide a missing fix.
     *
     * The athletic bodies also hang the arm chain in the 41.1247° A-pose bind (matching their
     * appearances) rather than the baseline's straight-down bind, so the elbow and hand of each arm
     * are authored too; the digits hang off them.
     */
    private val MALE_ATHLETIC_AUTHORED = setOf(
        "LeftForeArm", "LeftHand", "RightForeArm", "RightHand",
        "RightHandThumb", "RightHandIndex", "RightHandMiddle", "RightHandRing", "RightHandPinky"
    )

    /**
     * The female asset authors the humeral head itself — that is the one joint that makes her read as
     * her own frame rather than a narrow male — and the elbow, hand and digits hang off it, so they
     * carry its offset without stating one of their own.
     */
    private val FEMALE_AUTHORED = setOf("LeftArm", "RightArm")

    private fun movedPivots(preset: CharacterPreset): Set<String> = when (preset) {
        CharacterPreset.MONK -> MONK_AUTHORED
        CharacterPreset.MALE_ATHLETIC -> MALE_ATHLETIC_AUTHORED
        CharacterPreset.FEMALE_ATHLETIC -> FEMALE_AUTHORED
    }

    /** A joint whose nearest authored ancestor moved with it: it states no offset of its own. */
    private fun carried(body: GltfRig, authored: Set<String>): Set<String> {
        val out = HashSet<String>()
        for (index in body.jointNodes) {
            var parent = body.nodes[index].parent
            while (parent >= 0) {
                if (body.nodes[parent].name in authored) {
                    out += body.nodes[index].name
                    break
                }
                parent = body.nodes[parent].parent
            }
        }
        return out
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
    fun theTwoSkinsAreDifferentBodiesOnTheSameSkeleton() {
        // A reskin used to mean "same tubes, different radii", so this compared triangle counts and
        // silhouette bounds. The Stage 3 bodies are anatomical surfaces fitted to the frozen rig, so
        // both quantities are free: what still has to hold is that each is a distinct body, inside
        // the triangle budget, and that they share one skeleton (asserted above).
        val athletic = rig(CharacterPreset.MALE_ATHLETIC.bodyAssetPath)
        val female = rig(CharacterPreset.FEMALE_ATHLETIC.bodyAssetPath)

        for ((id, body) in listOf("male" to athletic, "female" to female)) {
            assertTrue(
                "$id triangles ${body.triangleCount} outside the contract band",
                body.triangleCount in RigAssetValidator.MIN_TRIANGLES..RigAssetValidator.MAX_TRIANGLES
            )
        }

        // Topology is free now, so compare shape, not vertex indices: two bodies off one base mesh
        // and one skeleton still differ measurably, and neither may be a copy of the other.
        assertTrue(
            "the two skins are the same bytes: one is a copy, not its own body",
            !bytes(CharacterPreset.MALE_ATHLETIC.bodyAssetPath)
                .contentEquals(bytes(CharacterPreset.FEMALE_ATHLETIC.bodyAssetPath))
        )
        val maleVerts = positions(CharacterPreset.MALE_ATHLETIC.bodyAssetPath)
        val femaleVerts = positions(CharacterPreset.FEMALE_ATHLETIC.bodyAssetPath)
        val maleHeight = maleVerts.maxOf { it[1] }
        val femaleHeight = femaleVerts.maxOf { it[1] }
        assertTrue(
            "heights ${maleHeight} and ${femaleHeight} are within 5 mm: the presets do not differ",
            abs(maleHeight - femaleHeight) > 0.005f
        )
    }

    private fun positions(path: String): List<FloatArray> {
        val buffer = ByteBuffer.wrap(bytes(path)).order(ByteOrder.LITTLE_ENDIAN)
        buffer.int
        buffer.int
        buffer.int
        var root: JSONObject? = null
        var bin = ByteBuffer.allocate(0).order(ByteOrder.LITTLE_ENDIAN)
        while (buffer.remaining() >= 8) {
            val length = buffer.int
            val type = buffer.int
            val chunk = ByteArray(length)
            buffer.get(chunk)
            when (type) {
                0x4E4F534A -> root = JSONObject(String(chunk, Charsets.UTF_8))
                0x004E4942 -> bin = ByteBuffer.wrap(chunk).order(ByteOrder.LITTLE_ENDIAN)
            }
        }
        val json = requireNotNull(root) { "no JSON chunk in $path" }
        val primitive = json.getJSONArray("meshes").getJSONObject(0)
            .getJSONArray("primitives").getJSONObject(0)
        val accessor = json.getJSONArray("accessors")
            .getJSONObject(primitive.getJSONObject("attributes").getInt("POSITION"))
        val view = json.getJSONArray("bufferViews").getJSONObject(accessor.getInt("bufferView"))
        val start = view.optInt("byteOffset", 0) + accessor.optInt("byteOffset", 0)
        return (0 until accessor.getInt("count")).map {
            val at = start + it * 12
            floatArrayOf(bin.getFloat(at), bin.getFloat(at + 4), bin.getFloat(at + 8))
        }
    }

    /**
     * The paused stand, retargeted exactly as the session does: through the pipeline and a
     * [PoseRetargeter] carrying the preset's [BiomechanicsSolver]. The asset's left is +x, so a
     * symmetric stand has the left elbow/hand mirrored in x against the right, with y and z equal.
     * A capsule push or range clamp that only fires on one side shears that arm off the bind and
     * tears the garment against the chest, which is the asymmetric stand the customizer showed.
     */
    @Test
    fun standingPreviewRetargetsSymmetricallyWithBiomechanicsAttached() {
        for (preset in CharacterPreset.entries) {
            val rig = rig(preset.bodyAssetPath)
            val def = preset.bindDefinition
            val units = X1Bind.unitsPerMetre(def)
            val builder = StandingPreviewPose()
            val pipeline = SkeletonPipeline(def)
            val metadata = PoseMetadata(
                environment = EnvironmentDefinition(),
                support = SupportDefinition(PivotType.FEET, emptySet())
            )
            val source = object : CharacterPoseSource {
                override fun pose(): SkeletonPose = builder.build(
                    PoseContext(progress = 0f, side = Side.RIGHT, definition = def)
                )
            }
            val producer = CharacterFrameProducer(pipeline, metadata, source, def)
            repeat(2) { producer.next() }
            val stand = producer.standingFrame()
            val solver = BiomechanicsSolver(
                rig, RomProfile.forPreset(preset), BodyCapsuleSet.forPreset(preset), floorY = 0f
            )
            val retargeter = PoseRetargeter(
                rig, MonkJointResolver.resolve(rig), BoneMap.basis, def, biomechanics = solver
            )
            retargeter.boneMatrices(stand, units)
            for ((left, right) in listOf("LeftForeArm" to "RightForeArm", "LeftHand" to "RightHand")) {
                val l = retargeter.worldPositions[rig.nodeByName(left)!!]
                val r = retargeter.worldPositions[rig.nodeByName(right)!!]
                assertTrue(
                    "$preset $left x=${l[0]} vs $right x=${r[0]} are not mirrored",
                    abs(l[0] + r[0]) < 0.002f
                )
                assertTrue(
                    "$preset $left y=${l[1]} vs $right y=${r[1]} differ",
                    abs(l[1] - r[1]) < 0.002f
                )
                assertTrue(
                    "$preset $left z=${l[2]} vs $right z=${r[2]} differ",
                    abs(l[2] - r[2]) < 0.002f
                )
            }
        }
    }

    private fun targetName(slot: Int): String = when (slot) {
        Morphology.SHOULDER_WIDTH -> "ShoulderWidth"
        Morphology.CHEST_VOLUME -> "ChestVolume"
        Morphology.WAIST_WIDTH -> "WaistWidth"
        Morphology.LIMB_THICKNESS -> "LimbThickness"
        else -> "HeadScale"
    }
}
