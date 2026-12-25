package com.monkfitness.app.character

import com.monkfitness.app.animation.Joint
import com.monkfitness.app.animation.JointRotation
import com.monkfitness.app.animation.PoseContext
import com.monkfitness.app.animation.PoseMetadata
import com.monkfitness.app.animation.PivotType
import com.monkfitness.app.animation.EnvironmentDefinition
import com.monkfitness.app.animation.Side
import com.monkfitness.app.animation.SkeletonPipeline
import com.monkfitness.app.animation.SkeletonPose
import com.monkfitness.app.animation.SupportDefinition
import com.monkfitness.app.animation.TwistBoneDefinition
import com.monkfitness.app.animation.Vector3
import com.monkfitness.app.poses.StandingPreviewPose
import com.monkfitness.app.poses.AirSquatPose
import com.monkfitness.app.poses.StandardPullUpPose
import com.monkfitness.app.poses.StandardPushUpPose
import com.monkfitness.app.poses.DeepSquatHoldPose
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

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
            val athletic = rig(CharacterPreset.MALE_ATHLETIC.bodyAssetPath)
            val athleticNames = athletic.jointNodes.map { athletic.nodes[it].name }
            assertEquals(
                "the shared rig is untouched and in order",
                athleticNames.take(CharacterPreset.BASE_JOINTS),
                names.take(CharacterPreset.BASE_JOINTS)
            )
            assertEquals(
                "the twist helpers follow the shared rig",
                BoneMap.TWIST_BONES,
                names.subList(CharacterPreset.BASE_JOINTS, CharacterPreset.BASE_JOINTS + preset.twistBones)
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

    /**
     * Retargeting must rotate bones, never stretch them: a length delta here is a runtime stretch,
     * distinct from long bones authored into the asset or the bind definition.
     */
    @Test
    fun standingPreviewRetargetingPreservesArmBoneLengths() {
        fun dist(a: FloatArray, b: FloatArray): Float {
            val dx = a[0] - b[0]; val dy = a[1] - b[1]; val dz = a[2] - b[2]
            return sqrt(dx * dx + dy * dy + dz * dz)
        }

        for (preset in listOf(CharacterPreset.FEMALE_ATHLETIC, CharacterPreset.MALE_ATHLETIC)) {
            val rig = rig(preset.bodyAssetPath)
            val def = preset.bindDefinition
            val units = X1Bind.unitsPerMetre(def)
            val rest = rig.restWorldTranslations()
            fun restPos(name: String): FloatArray = rest[rig.nodeByName(name)!!]

            // Engine-space stand, snapshotted in metres before the producer reuses the builder.
            val builder = StandingPreviewPose()
            val authored = builder.build(
                PoseContext(progress = 0f, side = Side.RIGHT, definition = def)
            )
            fun engine(joint: Joint): FloatArray {
                val p = authored.getJoint(joint)
                return floatArrayOf(p.x / units, p.y / units, p.z / units)
            }
            val hipY = engine(Joint.HIP_F)[1]
            val midThighY = (engine(Joint.HIP_F)[1] + engine(Joint.KNEE_F)[1]) * 0.5f
            val armJoints = listOf(
                listOf(Joint.SHOULDER_A, Joint.ELBOW_A, Joint.HAND_A, Joint.WRIST_A, Joint.CLAVICLE_A),
                listOf(Joint.SHOULDER_P, Joint.ELBOW_P, Joint.HAND_P, Joint.WRIST_P, Joint.CLAVICLE_P)
            )
            for ((index, joints) in armJoints.withIndex()) {
                val label = if (index == 0) "L" else "R"
                val s = engine(joints[0]); val e = engine(joints[1])
                val h = engine(joints[2]); val w = engine(joints[3])
                val toS = floatArrayOf(s[0] - e[0], s[1] - e[1], s[2] - e[2])
                val toH = floatArrayOf(h[0] - e[0], h[1] - e[1], h[2] - e[2])
                val ls = dist(s, e); val lh = dist(e, h)
                val cosAngle = ((toS[0] * toH[0] + toS[1] * toH[1] + toS[2] * toH[2]) / (ls * lh))
                    .coerceIn(-1f, 1f)
                val flexion = 180f - Math.toDegrees(acos(cosAngle.toDouble())).toFloat()
                println(
                    "ARM-DIAG $preset $label engine upperArmMm=${ls * 1000f} forearmMm=${lh * 1000f} " +
                        "shoulderY=${s[1]} clavicleY=${engine(joints[4])[1]} elbowFlexionDeg=$flexion " +
                        "wristMinusHipMm=${(w[1] - hipY) * 1000f} wristMinusMidThighMm=${(w[1] - midThighY) * 1000f}"
                )
            }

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
            fun retargeted(name: String): FloatArray = retargeter.worldPositions[rig.nodeByName(name)!!]
            for (side in listOf("Left", "Right")) {
                val upperRaw = dist(restPos("${side}Arm"), restPos("${side}ForeArm"))
                val foreRaw = dist(restPos("${side}ForeArm"), restPos("${side}Hand"))
                val upperRetargeted = dist(retargeted("${side}Arm"), retargeted("${side}ForeArm"))
                val foreRetargeted = dist(retargeted("${side}ForeArm"), retargeted("${side}Hand"))
                println(
                    "ARM-DIAG $preset $side rawUpperMm=${upperRaw * 1000f} retargetedUpperMm=${upperRetargeted * 1000f} " +
                        "deltaUpperMm=${(upperRetargeted - upperRaw) * 1000f} rawForearmMm=${foreRaw * 1000f} " +
                        "retargetedForearmMm=${foreRetargeted * 1000f} deltaForearmMm=${(foreRetargeted - foreRaw) * 1000f} " +
                        "retargetedShoulderY=${retargeted("${side}Arm")[1]} retargetedWristY=${retargeted("${side}Hand")[1]} " +
                        "retargetedHipY=${retargeted("${side}UpLeg")[1]}"
                )
                assertEquals("$preset $side upper-arm length changed under retargeting", upperRaw, upperRetargeted, 0.0001f)
                assertEquals("$preset $side forearm length changed under retargeting", foreRaw, foreRetargeted, 0.0001f)
            }
        }
    }

    /**
     * The squat's counterbalance raise, retargeted: elbows and wrists must stay forward of the chest
     * and on their own side of the sagittal midline at every phase. A sign/axis slip in the retarget
     * (or a backwards shoulder pitch) puts the upper arms behind the back and the forearms through
     * the ribcage in an X-cross on device, which this reads off the retargeted world positions:
     * asset +z is forward, asset +x is the left side (BoneMap.basis).
     */
    @Test
    fun squatArmRaiseKeepsWristsForwardAndUncrossed() {
        for (preset in listOf(CharacterPreset.FEMALE_ATHLETIC, CharacterPreset.MALE_ATHLETIC)) {
            val rig = rig(preset.bodyAssetPath)
            val def = preset.bindDefinition
            val units = X1Bind.unitsPerMetre(def)
            for (progress in floatArrayOf(0f, 0.25f, 0.5f, 0.75f, 1f)) {
                val builder = AirSquatPose()
                val pipeline = SkeletonPipeline(def)
                val source = object : CharacterPoseSource {
                    override fun pose(): SkeletonPose = builder.build(
                        PoseContext(progress = progress, side = Side.RIGHT, definition = def)
                    )
                }
                val producer = CharacterFrameProducer(pipeline, builder.metadata, source, def)
                repeat(2) { producer.next() }
                val frame = producer.next()
                val solver = BiomechanicsSolver(
                    rig, RomProfile.forPreset(preset), BodyCapsuleSet.forPreset(preset), floorY = 0f
                )
                val retargeter = PoseRetargeter(
                    rig, MonkJointResolver.resolve(rig), BoneMap.basis, def, biomechanics = solver
                )
                retargeter.boneMatrices(frame, units)
                fun p(name: String): FloatArray = retargeter.worldPositions[rig.nodeByName(name)!!]
                val chest = p("Chest")
                val lElbow = p("LeftForeArm"); val lWrist = p("LeftHand")
                val rElbow = p("RightForeArm"); val rWrist = p("RightHand")
                println(
                    "SQUAT-DIAG $preset p=$progress chestZ=${chest[2]} " +
                        "L elbow=(${lElbow[0]},${lElbow[1]},${lElbow[2]}) wrist=(${lWrist[0]},${lWrist[1]},${lWrist[2]}) " +
                        "R elbow=(${rElbow[0]},${rElbow[1]},${rElbow[2]}) wrist=(${rWrist[0]},${rWrist[1]},${rWrist[2]})"
                )
                // Never behind the torso: at the hang (p=0) the wrist is beside the thigh at chest
                // depth; once the raise starts it must be strictly forward of the chest plane.
                val forwardFloor = if (progress == 0f) chest[2] - 0.005f else chest[2]
                assertTrue("$preset p=$progress left wrist behind chest: L=${lWrist[2]} chest=${chest[2]}", lWrist[2] > forwardFloor)
                assertTrue("$preset p=$progress right wrist behind chest: R=${rWrist[2]} chest=${chest[2]}", rWrist[2] > forwardFloor)
                assertTrue("$preset p=$progress left elbow behind chest: L=${lElbow[2]} chest=${chest[2]}", lElbow[2] > forwardFloor)
                assertTrue("$preset p=$progress right elbow behind chest: R=${rElbow[2]} chest=${chest[2]}", rElbow[2] > forwardFloor)
                // Never across the midline: asset +x is the left side.
                assertTrue("$preset p=$progress left wrist crossed midline x=${lWrist[0]}", lWrist[0] > 0f)
                assertTrue("$preset p=$progress right wrist crossed midline x=${rWrist[0]}", rWrist[0] < 0f)
                assertTrue("$preset p=$progress left elbow crossed midline x=${lElbow[0]}", lElbow[0] > 0f)
                assertTrue("$preset p=$progress right elbow crossed midline x=${rElbow[0]}", rElbow[0] < 0f)
            }
        }
    }

    /**
     * The squat counterbalance swing, measured on the skin rather than the joints: a preset whose
     * mesh bind disagrees with its node bind passes every joint-position check while the drawn arm
     * twists off the published segment, so the centroids here are LBS-skinned mesh vertices
     * weighted to the forearm and hand. Reach, height and lateral clearance are normalized by the
     * preset's own arm length and read against the monk's at the same phase.
     */
    @Test
    fun squatArmSwingMatchesMonkInSkinnedMesh() {
        data class Reading(val reach: Float, val height: Float, val elbowReach: Float, val lateral: Float)

        fun dist(a: FloatArray, b: FloatArray): Float {
            val dx = a[0] - b[0]; val dy = a[1] - b[1]; val dz = a[2] - b[2]
            return sqrt(dx * dx + dy * dy + dz * dz)
        }

        val readings = HashMap<Pair<CharacterPreset, Float>, Reading>()
        for (preset in CharacterPreset.entries) {
            val rig = rig(preset.bodyAssetPath)
            val def = preset.bindDefinition
            val units = X1Bind.unitsPerMetre(def)
            val rest = rig.restWorldTranslations()
            fun restPos(name: String): FloatArray = rest[rig.nodeByName(name)!!]
            val armLen = listOf("Left", "Right").map { side ->
                dist(restPos("${side}Arm"), restPos("${side}ForeArm")) +
                    dist(restPos("${side}ForeArm"), restPos("${side}Hand"))
            }
            for (progress in floatArrayOf(0f, 0.5f, 1f)) {
                val builder = AirSquatPose()
                val pipeline = SkeletonPipeline(def)
                val source = object : CharacterPoseSource {
                    override fun pose(): SkeletonPose = builder.build(
                        PoseContext(progress = progress, side = Side.RIGHT, definition = def)
                    )
                }
                val producer = CharacterFrameProducer(pipeline, builder.metadata, source, def)
                repeat(2) { producer.next() }
                val frame = producer.next()
                val solver = BiomechanicsSolver(
                    rig, RomProfile.forPreset(preset), BodyCapsuleSet.forPreset(preset), floorY = 0f
                )
                val retargeter = PoseRetargeter(
                    rig, MonkJointResolver.resolve(rig), BoneMap.basis, def, biomechanics = solver,
                    meshArmAbductionDegrees = preset.meshArmAbductionDegrees
                )
                val palette = retargeter.boneMatrices(frame, units)
                val centroids = skinnedCentroids(preset.bodyAssetPath, rig, palette)
                val sides = listOf("Left" to 0, "Right" to 1)
                var reach = 0f; var height = 0f; var elbowReach = 0f; var lateral = 0f
                for ((side, i) in sides) {
                    val len = armLen[i]
                    val shoulder = retargeter.worldPositions[rig.nodeByName("${side}Arm")!!]
                    val elbow = centroids.getValue("${side}ForeArm")
                    val hand = centroids.getValue("${side}Hand")
                    val outward = if (side == "Left") 1f else -1f
                    reach += (hand[2] - shoulder[2]) / len
                    height += (hand[1] - shoulder[1]) / len
                    elbowReach += (elbow[2] - shoulder[2]) / len
                    lateral += outward * (hand[0] - shoulder[0]) / len
                }
                val reading = Reading(reach / 2f, height / 2f, elbowReach / 2f, lateral / 2f)
                readings[preset to progress] = reading
                println(
                    "PARITY-DIAG ${preset.id} p=$progress reach=${reading.reach} height=${reading.height} " +
                        "elbowReach=${reading.elbowReach} lateral=${reading.lateral}"
                )
            }
        }
        for (progress in floatArrayOf(0f, 0.5f, 1f)) {
            val monk = readings.getValue(CharacterPreset.MONK to progress)
            for (preset in listOf(CharacterPreset.FEMALE_ATHLETIC, CharacterPreset.MALE_ATHLETIC)) {
                val r = readings.getValue(preset to progress)
                assertTrue(
                    "${preset.id} p=$progress skinned reach ${r.reach} vs monk ${monk.reach}",
                    abs(r.reach - monk.reach) <= 0.06f
                )
                assertTrue(
                    "${preset.id} p=$progress skinned height ${r.height} vs monk ${monk.height}",
                    abs(r.height - monk.height) <= 0.06f
                )
                assertTrue(
                    "${preset.id} p=$progress skinned elbow reach ${r.elbowReach} vs monk ${monk.elbowReach}",
                    abs(r.elbowReach - monk.elbowReach) <= 0.06f
                )
                assertTrue(
                    "${preset.id} p=$progress skinned lateral ${r.lateral} vs monk ${monk.lateral}",
                    abs(r.lateral - monk.lateral) <= 0.06f
                )
            }
        }
    }

    /** LBS-skinned vertex centroids per dominant bone, in rig joint order. */
    private fun skinnedCentroids(path: String, rig: GltfRig, palette: FloatArray): Map<String, FloatArray> {
        val buffer = ByteBuffer.wrap(bytes(path)).order(ByteOrder.LITTLE_ENDIAN)
        buffer.int; buffer.int; buffer.int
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
        val names = rig.jointNodes.map { rig.nodes[it].name }
        val sums = HashMap<String, FloatArray>()
        val weightSums = HashMap<String, Float>()

        fun accessor(index: Int): List<FloatArray> {
            val a = json.getJSONArray("accessors").getJSONObject(index)
            val view = json.getJSONArray("bufferViews").getJSONObject(a.getInt("bufferView"))
            val start = view.optInt("byteOffset", 0) + a.optInt("byteOffset", 0)
            val components = when (a.getString("type")) {
                "VEC3" -> 3
                "VEC4" -> 4
                else -> 1
            }
            val elemSize = when (a.getInt("componentType")) {
                5126 -> 4
                5123 -> 2
                else -> 1
            }
            val stride = view.optInt("byteStride", components * elemSize)
            return (0 until a.getInt("count")).map { v ->
                val at = start + v * stride
                FloatArray(components) { c ->
                    val normalized = a.optBoolean("normalized", false)
                    when (a.getInt("componentType")) {
                        5126 -> bin.getFloat(at + c * 4)
                        5123 -> {
                            val v = (bin.getShort(at + c * 2).toInt() and 0xFFFF).toFloat()
                            if (normalized) v / 65535f else v
                        }
                        else -> {
                            val v = (bin.get(at + c).toInt() and 0xFF).toFloat()
                            if (normalized) v / 255f else v
                        }
                    }
                }
            }
        }

        fun transform(joint: Int, p: FloatArray): FloatArray {
            val o = joint * 16
            return floatArrayOf(
                palette[o] * p[0] + palette[o + 4] * p[1] + palette[o + 8] * p[2] + palette[o + 12],
                palette[o + 1] * p[0] + palette[o + 5] * p[1] + palette[o + 9] * p[2] + palette[o + 13],
                palette[o + 2] * p[0] + palette[o + 6] * p[1] + palette[o + 10] * p[2] + palette[o + 14]
            )
        }

        val meshes = json.getJSONArray("meshes")
        for (m in 0 until meshes.length()) {
            val prims = meshes.getJSONObject(m).getJSONArray("primitives")
            for (pr in 0 until prims.length()) {
                val prim = prims.getJSONObject(pr)
                val attrs = prim.getJSONObject("attributes")
                if (!attrs.has("JOINTS_0")) continue
                val pos = accessor(attrs.getInt("POSITION"))
                val joints0 = accessor(attrs.getInt("JOINTS_0"))
                val weights0 = accessor(attrs.getInt("WEIGHTS_0"))
                val joints1 = if (attrs.has("JOINTS_1")) accessor(attrs.getInt("JOINTS_1")) else null
                val weights1 = if (attrs.has("WEIGHTS_1")) accessor(attrs.getInt("WEIGHTS_1")) else null
                for (v in pos.indices) {
                    val skinned = floatArrayOf(0f, 0f, 0f)
                    for (set in 0 until if (joints1 == null) 1 else 2) {
                        val js = if (set == 0) joints0[v] else joints1!![v]
                        val ws = if (set == 0) weights0[v] else weights1!![v]
                        for (k in 0 until 4) {
                            if (ws[k] <= 0f) continue
                            val joint = js[k].toInt()
                            val t = transform(joint, pos[v])
                            skinned[0] += ws[k] * t[0]; skinned[1] += ws[k] * t[1]; skinned[2] += ws[k] * t[2]
                        }
                    }
                    // Soft per-bone attribution: transferring a weight to a twist helper that
                    // shares its parent's frame must not move the limb centroid.
                    for (set in 0 until if (joints1 == null) 1 else 2) {
                        val js = if (set == 0) joints0[v] else joints1!![v]
                        val ws = if (set == 0) weights0[v] else weights1!![v]
                        for (k in 0 until 4) {
                            val w = ws[k]
                            if (w <= 0f) continue
                            val raw = names[js[k].toInt()]
                            val name = when (raw) {
                                "LeftUpperArmTwist" -> "LeftArm"
                                "RightUpperArmTwist" -> "RightArm"
                                "LeftForeArmTwist" -> "LeftForeArm"
                                "RightForeArmTwist" -> "RightForeArm"
                                else -> raw
                            }
                            val sum = sums.getOrPut(name) { FloatArray(3) }
                            sum[0] += w * skinned[0]; sum[1] += w * skinned[1]; sum[2] += w * skinned[2]
                            weightSums[name] = (weightSums[name] ?: 0f) + w
                        }
                    }
                }
            }
        }
        return sums.mapValues { (name, sum) ->
            val total = weightSums.getValue(name)
            floatArrayOf(sum[0] / total, sum[1] / total, sum[2] / total)
        }
    }

    /**
     * Skin must not poke through cloth through flexion. A body vertex the garment covers in the
     * bind (within a bind-distance band, on a bone the garment follows, clear of the cloth
     * boundary) must still have cloth outside it at standing and at squat depth: the nearest
     * cloth point sitting behind the skin along its normal is the hole the eye sees.
     */
    @Test
    fun garmentDoesNotSinkIntoSkinAcrossPoses() {
        val compressionBones = setOf(
            "Hips", "Spine", "Chest", "Neck", "LeftShoulder", "RightShoulder",
            "LeftScapula", "RightScapula", "LeftUpLeg", "RightUpLeg",
            "LeftLeg", "RightLeg", "LeftFoot", "RightFoot"
        )

        fun frameFor(
            preset: CharacterPreset, rig: GltfRig,
            builder: com.monkfitness.app.animation.PoseBuilder, progress: Float
        ): FloatArray {
            val def = preset.bindDefinition
            val units = X1Bind.unitsPerMetre(def)
            val pipeline = SkeletonPipeline(def)
            val source = object : CharacterPoseSource {
                override fun pose(): SkeletonPose = builder.build(
                    PoseContext(progress = progress, side = Side.RIGHT, definition = def)
                )
            }
            val producer = CharacterFrameProducer(pipeline, builder.metadata, source, def)
            repeat(2) { producer.next() }
            val frame = producer.next()
            val solver = BiomechanicsSolver(
                rig, RomProfile.forPreset(preset), BodyCapsuleSet.forPreset(preset), floorY = 0f
            )
            val retargeter = PoseRetargeter(
                rig, MonkJointResolver.resolve(rig), BoneMap.basis, def, biomechanics = solver,
                meshArmAbductionDegrees = preset.meshArmAbductionDegrees
            )
            return retargeter.boneMatrices(frame, units)
        }

        val failures = ArrayList<String>()
        for (preset in CharacterPreset.entries) {
            val rig = rig(preset.bodyAssetPath)
            val bodyNames = rig.jointNodes.map { rig.nodes[it].name }
            val paletteIndexByName = bodyNames.withIndex().associate { (i, n) -> n to i }
            val body = readSkinnedPrim(preset.bodyAssetPath, "HumanoidBody")
            val garmentName = if (preset == CharacterPreset.MONK) "Apparel_ShaolinRobe"
                else "Apparel_CompressionSet"
            val appearanceRig = rig(preset.appearanceAssetPath)
            val garmentNames = appearanceRig.jointNodes.map { appearanceRig.nodes[it].name }
            val garment = readSkinnedPrim(preset.appearanceAssetPath, garmentName)
            val remap = IntArray(garmentNames.size) { paletteIndexByName.getValue(garmentNames[it]) }

            fun dominantBodyJoint(v: Int): String {
                var best = 0; var bestW = -1f
                for (k in 0 until 4) {
                    val w = body.weights[v * 4 + k]
                    if (w > bestW) { bestW = w; best = body.joints[v * 4 + k].toInt() }
                }
                return bodyNames[best]
            }

            // Covered in the bind: a bone the garment follows, within a bind-distance band.
            val covered: BooleanArray
            val maskDistance = if (preset == CharacterPreset.MONK) 0.025f else 0.012f
            run {
                val bindGrid = TriGrid(garment.positions, garment.faces)
                // Garment boundary segments (edges in a single face): coverage is only asserted
                // well inside the cloth, because a rim slides over the skin by millimetres as
                // limbs move and a vert beside the rim is legitimately bare half its cycle.
                val edgeCount = HashMap<Long, Int>()
                var fi = 0
                while (fi < garment.faces.size) {
                    for (e in 0 until 3) {
                        val a = garment.faces[fi + e]; val b = garment.faces[fi + (e + 1) % 3]
                        val lo = minOf(a, b); val hi = maxOf(a, b)
                        val key = lo.toLong() shl 32 or hi.toLong()
                        edgeCount[key] = (edgeCount[key] ?: 0) + 1
                    }
                    fi += 3
                }
                val boundarySegs = ArrayList<Pair<Int, Int>>()
                for ((key, count) in edgeCount) {
                    if (count == 1) {
                        boundarySegs += (key shr 32).toInt() to key.toInt()
                    }
                }
                fun boundaryDistance(px: Float, py: Float, pz: Float): Float {
                    var best = Float.MAX_VALUE
                    for ((a, b) in boundarySegs) {
                        val ax = garment.positions[a * 3]; val ay = garment.positions[a * 3 + 1]; val az = garment.positions[a * 3 + 2]
                        val bx = garment.positions[b * 3]; val by = garment.positions[b * 3 + 1]; val bz = garment.positions[b * 3 + 2]
                        val abx = bx - ax; val aby = by - ay; val abz = bz - az
                        val len2 = abx * abx + aby * aby + abz * abz
                        val t = if (len2 > 0f) {
                            (((px - ax) * abx + (py - ay) * aby + (pz - az) * abz) / len2).coerceIn(0f, 1f)
                        } else 0f
                        val dx = px - (ax + abx * t); val dy = py - (ay + aby * t); val dz = pz - (az + abz * t)
                        val d = sqrt(dx * dx + dy * dy + dz * dz)
                        if (d < best) best = d
                    }
                    return best
                }
                val verts = body.positions.size / 3
                covered = BooleanArray(verts)
                for (v in 0 until verts) {
                    val joint = dominantBodyJoint(v)
                    val follows = if (preset == CharacterPreset.MONK) {
                        // The collar is a loose band: at deep torso pitch it slides centimetres
                        // against the neck by design, so neck-dominant skin is only asserted
                        // covered where the tunic is sewn to follow (torso, sleeves, legs).
                        "Finger" !in joint && "Thumb" !in joint && joint != "Head" && joint != "Neck" &&
                            joint != "LeftHand" && joint != "RightHand"
                    } else {
                        joint in compressionBones
                    }
                    if (!follows) continue
                    val bx = body.positions[v * 3]; val by = body.positions[v * 3 + 1]; val bz = body.positions[v * 3 + 2]
                    if (bindGrid.nearestDistance(bx, by, bz) > maskDistance) continue
                    // Covered means wrapped, not merely near: cloth ahead of the skin along its
                    // normal in the bind (neckline and armhole rims fail this and stay out).
                    val (aheadBind, _) = bindGrid.rayRange(
                        bx, by, bz, body.normals[v * 3], body.normals[v * 3 + 1], body.normals[v * 3 + 2]
                    )
                    if (aheadBind > maskDistance + 0.002f) continue
                    val hx = bx + body.normals[v * 3] * aheadBind
                    val hy = by + body.normals[v * 3 + 1] * aheadBind
                    val hz = bz + body.normals[v * 3 + 2] * aheadBind
                    val erosion = if (preset == CharacterPreset.MONK) 0.025f else 0.006f
                    covered[v] = boundaryDistance(hx, hy, hz) >= erosion
                }
            }

            val poses = listOf(
                Triple("standing", StandingPreviewPose() as com.monkfitness.app.animation.PoseBuilder, 0f),
                Triple("squat50", AirSquatPose() as com.monkfitness.app.animation.PoseBuilder, 0.5f),
                Triple("squat100", AirSquatPose() as com.monkfitness.app.animation.PoseBuilder, 1f)
            )
            for ((poseName, builder, progress) in poses) {
                val palette = frameFor(preset, rig, builder, progress)
                val bodySkinned = skinAll(body, palette, IntArray(bodyNames.size) { it })
                val bodyNormals = skinNormals(body, palette, IntArray(bodyNames.size) { it })
                val garmentSkinned = skinAll(garment, palette, remap)
                val grid = TriGrid(garmentSkinned, garment.faces)
                // A loose robe drapes decimetres off the body; a compression set must stay
                // close.  The ray reach only needs to cover each garment's own drape.
                val reach = if (preset == CharacterPreset.MONK) 0.15f else 0.04f
                var pokes = 0
                var worstDepth = 0f
                var worstJoint = ""
                for (v in bodySkinned.indices step 3) {
                    val vi = v / 3
                    if (!covered[vi]) continue
                    // A poke needs both witnesses: no cloth ahead along the skin normal within
                    // reach (the ray), and the nearest cloth point actually behind the skin
                    // along that normal (the local test). Either alone fires on legitimate
                    // cloth: loose panels hang beside limbs (local), and rims exit the ray at
                    // crease corners (raycast) without the skin leaving the cloth.
                    val (ahead, behind) = grid.rayRange(
                        bodySkinned[v], bodySkinned[v + 1], bodySkinned[v + 2],
                        bodyNormals[v], bodyNormals[v + 1], bodyNormals[v + 2]
                    )
                    if (!(behind > -1.0e30f && behind < -0.0015f && ahead > reach)) continue
                    val cp = grid.nearestPoint(bodySkinned[v], bodySkinned[v + 1], bodySkinned[v + 2])
                        ?: continue
                    val ddx = cp[0] - bodySkinned[v]
                    val ddy = cp[1] - bodySkinned[v + 1]
                    val ddz = cp[2] - bodySkinned[v + 2]
                    if (ddx * ddx + ddy * ddy + ddz * ddz > 0.0004f) continue
                    val behindDepth = -(
                        ddx * bodyNormals[v] + ddy * bodyNormals[v + 1] + ddz * bodyNormals[v + 2]
                        )
                    if (behindDepth > 0.0015f) {
                        pokes++
                        if (behindDepth > worstDepth) {
                            worstDepth = behindDepth
                            worstJoint = dominantBodyJoint(vi)
                        }
                    }
                }
                if (pokes > 0) {
                    failures += "${preset.id}/$poseName $pokes pokes worst ${(worstDepth * 1000f)}mm at $worstJoint"
                }
            }
        }
        assertTrue("skin poked through garment: ${failures.joinToString("; ")}", failures.isEmpty())
    }

    /**
     * Decimated sawtooth rims fail bounded turn/edge-length checks; the centre-crotch bridge box is
     * excluded because the documented bridge is intentionally tight.
     */
    @Test
    fun femaleCompressionGarmentHemsAreNotSawtooth() {
        val garment = readSkinnedPrim(
            CharacterPreset.FEMALE_ATHLETIC.appearanceAssetPath, "Apparel_CompressionSet"
        )
        val pos = garment.positions
        fun vx(v: Int) = pos[v * 3]
        fun vy(v: Int) = pos[v * 3 + 1]
        fun vz(v: Int) = pos[v * 3 + 2]

        val edgeCount = HashMap<Long, Int>()
        var fi = 0
        while (fi < garment.faces.size) {
            for (e in 0 until 3) {
                val a = garment.faces[fi + e]
                val b = garment.faces[fi + (e + 1) % 3]
                val lo = minOf(a, b)
                val hi = maxOf(a, b)
                val key = lo.toLong() shl 32 or hi.toLong()
                edgeCount[key] = (edgeCount[key] ?: 0) + 1
            }
            fi += 3
        }
        val boundaryVerts = HashMap<Int, Int>()
        val boundaryEdges = ArrayList<Pair<Int, Int>>()
        for ((key, count) in edgeCount) {
            if (count != 1) continue
            val a = (key shr 32).toInt()
            val b = key.toInt()
            boundaryEdges += a to b
            boundaryVerts.getOrPut(a) { boundaryVerts.size }
            boundaryVerts.getOrPut(b) { boundaryVerts.size }
        }
        val bIds = boundaryVerts.keys.toIntArray()
        val parent = IntArray(bIds.size) { it }
        fun find(x: Int): Int {
            var r = x
            while (parent[r] != r) r = parent[r]
            var c = x
            while (parent[c] != c) {
                val n = parent[c]
                parent[c] = r
                c = n
            }
            return r
        }
        val tol2 = 0.0005f * 0.0005f
        for (i in bIds.indices) {
            val vi = bIds[i]
            for (j in i + 1 until bIds.size) {
                val vj = bIds[j]
                val dx = vx(vi) - vx(vj)
                val dy = vy(vi) - vy(vj)
                val dz = vz(vi) - vz(vj)
                if (dx * dx + dy * dy + dz * dz < tol2) {
                    val ra = find(i)
                    val rb = find(j)
                    if (ra != rb) parent[ra] = rb
                }
            }
        }
        val rootToCanon = HashMap<Int, Int>()
        val canonOfRaw = IntArray(pos.size / 3) { -1 }
        for (i in bIds.indices) {
            val c = rootToCanon.getOrPut(find(i)) { rootToCanon.size }
            canonOfRaw[bIds[i]] = c
        }
        val nCanon = rootToCanon.size
        val cx = FloatArray(nCanon)
        val cy = FloatArray(nCanon)
        val cz = FloatArray(nCanon)
        val cnt = IntArray(nCanon)
        for (i in bIds.indices) {
            val c = canonOfRaw[bIds[i]]
            val v = bIds[i]
            cx[c] += vx(v)
            cy[c] += vy(v)
            cz[c] += vz(v)
            cnt[c]++
        }
        for (c in 0 until nCanon) {
            cx[c] /= cnt[c]
            cy[c] /= cnt[c]
            cz[c] /= cnt[c]
        }

        val canonEdgeCount = HashMap<Long, Int>()
        for ((a, b) in boundaryEdges) {
            val ca = canonOfRaw[a]
            val cb = canonOfRaw[b]
            if (ca == cb) continue
            val lo = minOf(ca, cb)
            val hi = maxOf(ca, cb)
            val key = lo.toLong() shl 32 or hi.toLong()
            canonEdgeCount[key] = (canonEdgeCount[key] ?: 0) + 1
        }
        val adj = HashMap<Int, ArrayList<Int>>()
        val hemEdges = ArrayList<Pair<Int, Int>>()
        for ((key, count) in canonEdgeCount) {
            if (count != 1) continue
            val a = (key shr 32).toInt()
            val b = key.toInt()
            hemEdges += a to b
            adj.getOrPut(a) { ArrayList() } += b
            adj.getOrPut(b) { ArrayList() } += a
        }
        fun inCrotch(c: Int): Boolean =
            abs(cx[c]) <= 0.02f && cy[c] in 0.83f..0.87f && cz[c] in -0.035f..-0.010f

        var maxEdge = 0f
        var hemEdgeCount = 0
        for ((a, b) in hemEdges) {
            if (inCrotch(a) || inCrotch(b)) continue
            val dx = cx[a] - cx[b]
            val dy = cy[a] - cy[b]
            val dz = cz[a] - cz[b]
            val len = sqrt(dx * dx + dy * dy + dz * dz)
            if (len > maxEdge) maxEdge = len
            hemEdgeCount++
        }
        val turns = ArrayList<Float>()
        for (v in adj.keys) {
            if (inCrotch(v)) continue
            val nb = adj[v]!!.filter { !inCrotch(it) }
            if (nb.size != 2) continue
            val a = nb[0]
            val b = nb[1]
            val ax = cx[v] - cx[a]
            val ay = cy[v] - cy[a]
            val az = cz[v] - cz[a]
            val bx = cx[b] - cx[v]
            val by = cy[b] - cy[v]
            val bz = cz[b] - cz[v]
            val la = sqrt(ax * ax + ay * ay + az * az)
            val lb = sqrt(bx * bx + by * by + bz * bz)
            if (la < 1e-6f || lb < 1e-6f) continue
            val c = ((ax * bx + ay * by + az * bz) / (la * lb)).coerceIn(-1f, 1f)
            turns += Math.toDegrees(acos(c).toDouble()).toFloat()
        }
        turns.sort()
        assertTrue("female hem turns missing: ${turns.size} < 250", turns.size >= 250)
        fun pct(p: Int) = turns[(turns.size - 1) * p / 100]
        val p90 = pct(90)
        val p95 = pct(95)
        val sharp = turns.count { it > 90f }.toFloat() / turns.size
        assertTrue("hem p90 turn ${p90}deg > 75", p90 <= 75f)
        assertTrue("hem p95 turn ${p95}deg > 100", p95 <= 100f)
        assertTrue("hem sharp-turn fraction $sharp > 8%", sharp <= 0.08f)
        assertTrue("hem edge max ${maxEdge * 1000f}mm > 60mm", maxEdge <= 0.060f)
        assertTrue("hem edges too few: $hemEdgeCount", hemEdgeCount >= 250)
    }

    /**
     * Stage 2.2: above 30 degrees of humeral elevation the clavicle carries a third of the extra
     * elevation, so overhead reaches shrug naturally; standing keeps the clavicle neutral.
     */
    @Test
    fun scapulohumeralRhythmElevatesClavicleOnReach() {
        for (preset in CharacterPreset.entries) {
            val rig = rig(preset.bodyAssetPath)
            val def = preset.bindDefinition
            val units = X1Bind.unitsPerMetre(def)
            val solver = BiomechanicsSolver(
                rig, RomProfile.forPreset(preset), BodyCapsuleSet.forPreset(preset), floorY = 0f
            )
            val retargeter = PoseRetargeter(
                rig, MonkJointResolver.resolve(rig), BoneMap.basis, def,
                biomechanics = solver, meshArmAbductionDegrees = preset.meshArmAbductionDegrees
            )
            fun frame(builder: com.monkfitness.app.animation.PoseBuilder, progress: Float): SkeletonPose {
                val pipeline = SkeletonPipeline(def)
                val source = object : CharacterPoseSource {
                    override fun pose(): SkeletonPose = builder.build(
                        PoseContext(progress = progress, side = Side.RIGHT, definition = def)
                    )
                }
                val producer = CharacterFrameProducer(pipeline, builder.metadata, source, def)
                repeat(2) { producer.next() }
                return producer.next()
            }
            fun clavicleSignedDegrees(name: String): Float {
                val chest = rig.nodeByName("Chest")!!
                val clav = rig.nodeByName(name)!!
                val c = quatAt(retargeter.worldRotations, chest)
                val l = quatAt(retargeter.worldRotations, clav)
                val local = c.conjugate() * l
                val sideSign = if (name.startsWith("Left")) 1.0 else -1.0
                return (Math.toDegrees(2.0 * atan2(local.z.toDouble(), local.w.toDouble())) * sideSign).toFloat()
            }

            val stand = StandingPreviewPose()
            retargeter.boneMatrices(frame(stand, 0f), units)
            val standLeft = clavicleSignedDegrees("LeftShoulder")
            val standRight = clavicleSignedDegrees("RightShoulder")
            // Stage 2.4: lowered arms depress the clavicle to the 6-degree shelf floor.
            assertTrue("$preset standing left clavicle depression $standLeft deg not in [-7, -5]", standLeft in -7f..-5f)
            assertTrue("$preset standing right clavicle depression $standRight deg not in [-7, -5]", standRight in -7f..-5f)
            assertTrue("$preset standing clavicles asymmetric ($standLeft vs $standRight)", abs(standLeft - standRight) < 0.75f)

            val rises = mutableListOf<Pair<String, Float>>()
            for ((label, builder, progress) in listOf(
                Triple("airSquat", AirSquatPose() as com.monkfitness.app.animation.PoseBuilder, 1f),
                Triple("pullUp", StandardPullUpPose() as com.monkfitness.app.animation.PoseBuilder, 0.5f)
            )) {
                retargeter.boneMatrices(frame(builder, progress), units)
                val left = clavicleSignedDegrees("LeftShoulder")
                val right = clavicleSignedDegrees("RightShoulder")
                rises += "$label-L" to left
                rises += "$label-R" to right
                assertTrue("$preset $label left clavicle did not lift ($left deg)", left > 2f)
                assertTrue("$preset $label right clavicle did not lift ($right deg)", right > 2f)
                assertTrue("$preset $label clavicles asymmetric ($left vs $right)", abs(left - right) < 0.75f)
            }
            println("SCAP-DIAG $preset stand=$standLeft/$standRight rises=$rises")
        }
    }

    /**
     * Stage 2.3: 90 degrees of wrist pronation and 60 degrees of shoulder axial twist must be
     * carried by the twist helpers, keeping the forearm/wrist cross-section from pinching.
     */
    @Test
    fun twistBonesPreventCandyWrapperCollapseOnPronation() {
        for (preset in CharacterPreset.entries) {
            val rig = rig(preset.bodyAssetPath)
            val def = preset.bindDefinition
            val units = X1Bind.unitsPerMetre(def)
            val builder = StandingPreviewPose()
            val pipeline = SkeletonPipeline(def)
            val source = object : CharacterPoseSource {
                override fun pose(): SkeletonPose = builder.build(
                    PoseContext(progress = 0f, side = Side.RIGHT, definition = def)
                )
            }
            val producer = CharacterFrameProducer(pipeline, builder.metadata, source, def)
            repeat(2) { producer.next() }
            val basePose = SkeletonPose().also { it.copyFrom(producer.next()) }
            val retargeter = PoseRetargeter(
                rig, MonkJointResolver.resolve(rig), BoneMap.basis, def,
                meshArmAbductionDegrees = preset.meshArmAbductionDegrees
            )
            val prim = readSkinnedPrim(preset.bodyAssetPath, "HumanoidBody")
            val remap = IntArray(rig.jointNodes.size) { it }

            val basePalette = retargeter.boneMatrices(basePose, units)
            val baseDeformed = skinAll(prim, basePalette, remap)
            val elbowBase = IntArray(2) { rig.nodeByName(if (it == 0) "LeftForeArm" else "RightForeArm")!! }
                .map { retargeter.worldPositions[it].copyOf() }
            val wristBase = IntArray(2) { rig.nodeByName(if (it == 0) "LeftHand" else "RightHand")!! }
                .map { retargeter.worldPositions[it].copyOf() }
            val baseBoneQuats = listOf("LeftArm", "LeftUpperArmTwist", "LeftForeArm", "LeftForeArmTwist", "LeftHand")
                .associateWith { quatAt(retargeter.worldRotations, rig.nodeByName(it)!!) }

            val bind = X1Bind.bindJoints(def)
            fun dir(from: Joint, to: Joint): Vector3 {
                val a = bind.getValue(from); val b = bind.getValue(to)
                val x = b.x - a.x; val y = b.y - a.y; val z = b.z - a.z
                val len = sqrt(x * x + y * y + z * z)
                return Vector3(x / len, y / len, z / len)
            }
            val shoulderAxis = dir(Joint.SHOULDER_A, Joint.ELBOW_A)
            val wristAxis = dir(Joint.ELBOW_A, Joint.HAND_A)
            val twisted = SkeletonPose().also { it.copyFrom(basePose) }
            applyAxialTwist(twisted, Joint.SHOULDER_A, Joint.SCAPULA_A, shoulderAxis, 60f)
            applyAxialTwist(twisted, Joint.SHOULDER_P, Joint.SCAPULA_P, shoulderAxis, 60f)
            applyAxialTwist(twisted, Joint.HAND_A, Joint.ELBOW_A, wristAxis, 90f)
            applyAxialTwist(twisted, Joint.HAND_P, Joint.ELBOW_P, wristAxis, 90f)

            val twistPalette = retargeter.boneMatrices(twisted, units)
            val twistDeformed = skinAll(prim, twistPalette, remap)

            // Kinematics: the forearm helper carries 70% of the 90-degree wrist twist in world,
            // and the upper-arm helper carries 35% of the 60-degree shoulder twist.
            val forearmAxisAsset = assetAxis(rig, "LeftForeArm", "LeftHand")
            val upperAxisAsset = assetAxis(rig, "LeftArm", "LeftForeArm")
            val foreQuat = quatAt(retargeter.worldRotations, rig.nodeByName("LeftForeArmTwist")!!)
            val handQuat = quatAt(retargeter.worldRotations, rig.nodeByName("LeftHand")!!)
            val upperQuat = quatAt(retargeter.worldRotations, rig.nodeByName("LeftUpperArmTwist")!!)
            val armPrimaryQuat = quatAt(retargeter.worldRotations, rig.nodeByName("LeftArm")!!)
            val armPrimaryDeg = axialAngleDegrees(
                baseBoneQuats.getValue("LeftArm").conjugate() * armPrimaryQuat, upperAxisAsset
            )
            val forearmPrimaryQuat = quatAt(retargeter.worldRotations, rig.nodeByName("LeftForeArm")!!)
            val forearmPrimaryDelta = baseBoneQuats.getValue("LeftForeArm").conjugate() * forearmPrimaryQuat
            val forearmPrimaryDeg = axialAngleDegrees(forearmPrimaryDelta, forearmAxisAsset)
            val foreDelta = baseBoneQuats.getValue("LeftForeArmTwist").conjugate() * foreQuat
            val handDelta = baseBoneQuats.getValue("LeftHand").conjugate() * handQuat
            val upperDelta = baseBoneQuats.getValue("LeftUpperArmTwist").conjugate() * upperQuat
            // Measure twist angle about each bone's longitudinal axis directly from the deltas.
            val foreDeg = axialAngleDegrees(foreDelta, forearmAxisAsset)
            val handDeg = axialAngleDegrees(handDelta, forearmAxisAsset)
            val upperDeg = axialAngleDegrees(upperDelta, upperAxisAsset)
            val expectedUpper = TwistBoneDefinition.SHOULDER_TWIST_SHARE * 60f

            // LBS radius loss on the forearm/wrist cross-section, measured in the forearm's own
            // rest frame so mesh-stance bind corrections cannot tilt the reference axis.
            val rest = rig.restWorldTranslations()
            var worstLoss = 0f
            var worstInfo = ""
            var samples = 0
            val names = rig.jointNodes.map { rig.nodes[it].name }
            fun boneIndex(name: String) = names.indexOf(name)
            for (side in 0 until 2) {
                val prefix = if (side == 0) "Left" else "Right"
                val fore = boneIndex("${prefix}ForeArm")
                val twist = boneIndex("${prefix}ForeArmTwist")
                val hand = boneIndex("${prefix}Hand")
                val upperArmBone = boneIndex("${prefix}Arm")
                val handJoints = names.indices.filter { names[it].startsWith("${prefix}Hand") }.toSet()
                var elbow = rest[rig.nodeByName("${prefix}ForeArm")!!].copyOf()
                var wrist = rest[rig.nodeByName("${prefix}Hand")!!].copyOf()
                val shoulderRest = rest[rig.nodeByName("${prefix}Arm")!!]
                val deltaDeg = 41.1247f - preset.meshArmAbductionDegrees
                if (abs(deltaDeg) > 1e-4f) {
                    val ang = Math.toRadians(-(if (side == 0) 1.0 else -1.0) * deltaDeg)
                    val c = kotlin.math.cos(ang).toFloat(); val s2 = kotlin.math.sin(ang).toFloat()
                    fun toMesh(p: FloatArray): FloatArray {
                        val vx = p[0] - shoulderRest[0]; val vy = p[1] - shoulderRest[1]; val vz = p[2] - shoulderRest[2]
                        return floatArrayOf(shoulderRest[0] + vx * c - vy * s2, shoulderRest[1] + vx * s2 + vy * c, shoulderRest[2] + vz)
                    }
                    elbow = toMesh(elbow); wrist = toMesh(wrist)
                }
                val axis = FloatArray(3) { wrist[it] - elbow[it] }
                val len = sqrt(axis[0] * axis[0] + axis[1] * axis[1] + axis[2] * axis[2])
                for (c in 0 until 3) axis[c] /= len
                val m = fore * 16
                fun applyMat(px: Float, py: Float, pz: Float): FloatArray = floatArrayOf(
                    basePalette[m] * px + basePalette[m + 4] * py + basePalette[m + 8] * pz + basePalette[m + 12],
                    basePalette[m + 1] * px + basePalette[m + 5] * py + basePalette[m + 9] * pz + basePalette[m + 13],
                    basePalette[m + 2] * px + basePalette[m + 6] * py + basePalette[m + 10] * pz + basePalette[m + 14]
                )
                val axisNowRaw = applyMat(axis[0], axis[1], axis[2]).let {
                    floatArrayOf(it[0] - basePalette[m + 12], it[1] - basePalette[m + 13], it[2] - basePalette[m + 14])
                }
                val axisNowLen = sqrt(axisNowRaw[0] * axisNowRaw[0] + axisNowRaw[1] * axisNowRaw[1] + axisNowRaw[2] * axisNowRaw[2])
                val axisNow = FloatArray(3) { axisNowRaw[it] / axisNowLen }
                val originNow = applyMat(elbow[0], elbow[1], elbow[2])
                for (v in 0 until prim.positions.size / 3) {
                    var armWeight = 0f
                    var upperWeight = 0f
                    for (k in 0 until 4) {
                        val j = prim.joints[v * 4 + k].toInt()
                        val w = prim.weights[v * 4 + k]
                        if (j == fore || j == twist || j in handJoints) armWeight += w
                        if (j == upperArmBone) upperWeight += w
                    }
                    if (armWeight < 0.85f || upperWeight > 0.001f) continue
                    val px = prim.positions[v * 3] - elbow[0]
                    val py = prim.positions[v * 3 + 1] - elbow[1]
                    val pz = prim.positions[v * 3 + 2] - elbow[2]
                    val tRest = (px * axis[0] + py * axis[1] + pz * axis[2])
                    if (tRest / len !in 0.75f..1.05f) continue
                    val r0vx = px - axis[0] * tRest
                    val r0vy = py - axis[1] * tRest
                    val r0vz = pz - axis[2] * tRest
                    val r0 = sqrt(r0vx * r0vx + r0vy * r0vy + r0vz * r0vz)
                    if (r0 < 1e-4f) continue
                    val p0 = floatArrayOf(baseDeformed[v * 3], baseDeformed[v * 3 + 1], baseDeformed[v * 3 + 2])
                    val p1 = floatArrayOf(twistDeformed[v * 3], twistDeformed[v * 3 + 1], twistDeformed[v * 3 + 2])
                    fun radial(p: FloatArray): Float {
                        val vx = p[0] - originNow[0]; val vy = p[1] - originNow[1]; val vz = p[2] - originNow[2]
                        val axial = vx * axisNow[0] + vy * axisNow[1] + vz * axisNow[2]
                        val rx = vx - axisNow[0] * axial; val ry = vy - axisNow[1] * axial; val rz = vz - axisNow[2] * axial
                        return sqrt(rx * rx + ry * ry + rz * rz)
                    }
                    val rBase = radial(p0); val rTwist = radial(p1)
                    val loss = (rBase - rTwist) / rBase
                    if (loss > worstLoss) {
                        worstLoss = loss
                        val ws = (0 until 4).map { k ->
                            "${names[prim.joints[v * 4 + k].toInt()]}:${"%.2f".format(prim.weights[v * 4 + k])}"
                        }
                        worstInfo = "side=$side v=$v t=${"%.2f".format(tRest / len)} r0=${"%.4f".format(r0)} rBase=${"%.4f".format(rBase)} rTwist=${"%.4f".format(rTwist)} w=$ws"
                    }
                    samples++
                }
            }
            fun fullDeg(q: Quat): Float = Math.toDegrees(2.0 * kotlin.math.acos(abs(q.w).coerceAtMost(1f).toDouble())).toFloat()
            println(
                "TWIST-DIAG $preset arm=${armPrimaryDeg}/${fullDeg(baseBoneQuats.getValue("LeftArm").conjugate() * armPrimaryQuat)} " +
                    "forePrimary=${forearmPrimaryDeg}/${fullDeg(forearmPrimaryDelta)} " +
                    "fore=${foreDeg}/${fullDeg(foreDelta)} hand=${handDeg}/${fullDeg(handDelta)} " +
                    "upper=${upperDeg}/${fullDeg(upperDelta)} " +
                    "worstLoss=${"%.2f".format(worstLoss * 100)}% samples=$samples $worstInfo"
            )
            assertTrue("$preset forearm twist world $foreDeg deg", abs(foreDeg - 0.70f * 90f) < 3f)
            assertTrue("$preset hand follows forearm twist $handDeg deg", abs(handDeg - 0.70f * 90f) < 3f)
            assertTrue("$preset upper twist $upperDeg deg vs $expectedUpper", abs(upperDeg - expectedUpper) < 2.5f)
            assertTrue("$preset cross-section samples too few: $samples", samples > 20)
            assertTrue(
                "$preset candy-wrapper radius loss ${"%.2f".format(worstLoss * 100)}% (samples=$samples)",
                worstLoss < 0.05f
            )
        }
    }

    /**
     * Stage 2.4: the paused stand hangs the arms at 11°, the bidirectional shoulder coupling
     * depresses the clavicles ~6°, the arm_lowered corrective target rounds the trapezius/deltoid
     * and the monk robe cap slopes instead of flaring, and the female compression top keeps >=4mm
     * normal clearance over chest, underbust and straps with zero poke triangles.
     */
    @Test
    fun loweredArmsDoNotProduceShruggedShouldersOrRobeFlaring() {
        for (preset in CharacterPreset.entries) {
            val rig = rig(preset.bodyAssetPath)
            val def = preset.bindDefinition
            val units = X1Bind.unitsPerMetre(def)
            val solver = BiomechanicsSolver(
                rig, RomProfile.forPreset(preset), BodyCapsuleSet.forPreset(preset), floorY = 0f
            )
            val retargeter = PoseRetargeter(
                rig, MonkJointResolver.resolve(rig), BoneMap.basis, def,
                biomechanics = solver, meshArmAbductionDegrees = preset.meshArmAbductionDegrees
            )
            val builder = StandingPreviewPose()
            val pipeline = SkeletonPipeline(def)
            val source = object : CharacterPoseSource {
                override fun pose(): SkeletonPose = builder.build(
                    PoseContext(progress = 0f, side = Side.RIGHT, definition = def)
                )
            }
            val producer = CharacterFrameProducer(pipeline, builder.metadata, source, def)
            repeat(2) { producer.next() }
            val frame = producer.next()
            val palette = retargeter.boneMatrices(frame, units)
            val body = readSkinnedPrim(preset.bodyAssetPath, "HumanoidBody")
            val bodyNames = rig.jointNodes.map { rig.nodes[it].name }
            val bodyRemap = IntArray(bodyNames.size) { it }
            val weights = FloatArray(Morphology.TARGETS)
            PsdMorphs.writeWeights(weights, weights.size, frame, builder.metadata, 0f)
            assertTrue(
                "$preset lowered stand arm_lowered=${weights[Morphology.ARM_LOWERED]} (<0.75)",
                weights[Morphology.ARM_LOWERED] > 0.75f
            )
            assertTrue("$preset arm_lowered target missing", morphSlot(body, "arm_lowered") >= 0)
            val bodyMorphed = morphedPositions(body, weights)
            val bodySkinned = skinAll(body, palette, bodyRemap, bodyMorphed)
            val bodySkinnedRest = skinAll(body, palette, bodyRemap)

            val shoulderX = when (preset) {
                CharacterPreset.FEMALE_ATHLETIC -> 0.165f
                CharacterPreset.MALE_ATHLETIC, CharacterPreset.MONK -> 0.186f
            }
            fun topOf(source: FloatArray, xlo: Float, xhi: Float): Float {
                var best = -Float.MAX_VALUE
                val verts = body.positions.size / 3
                for (v in 0 until verts) {
                    val x = kotlin.math.abs(body.positions[v * 3])
                    if (x < xlo || x >= xhi) continue
                    if (body.positions[v * 3 + 1] < 1.20f) continue
                    if (source[v * 3 + 1] > best) best = source[v * 3 + 1]
                }
                return best
            }
            val innerBind = topOf(bodyMorphed, 0.09f, 0.12f)
            val outerBind = topOf(bodyMorphed, shoulderX - 0.02f, shoulderX + 0.05f)
            assertTrue(
                "$preset trapezius/deltoid contour still shelves: inner=$innerBind outer=$outerBind",
                outerBind <= innerBind - 0.004f
            )
            val innerSk = topOf(bodySkinned, 0.09f, 0.12f)
            val outerSk = topOf(bodySkinned, shoulderX - 0.02f, shoulderX + 0.05f)
            assertTrue(
                "$preset standing shoulder profile still shelves: inner=$innerSk outer=$outerSk",
                outerSk <= innerSk - 0.002f
            )
            val noMorphInner = topOf(bodySkinnedRest, 0.09f, 0.12f)
            val noMorphOuter = topOf(bodySkinnedRest, shoulderX - 0.02f, shoulderX + 0.05f)
            assertTrue(
                "arm_lowered did not lower the shoulder profile: skinned outer $noMorphOuter -> $outerSk",
                outerSk <= noMorphOuter - 0.001f
            )

            // Collar-to-deltoid slope: a shrug is a secondary crest at the trapezius (x = 0.10..0.14);
            // keeping the head out of the bins stops the jaw from becoming a fake crest and the crown
            // height below is what proves the neck is not compressed into the shoulders.
            val headJoint = bodyNames.indexOf("Head")
            val verts = body.positions.size / 3
            val headWeight = FloatArray(verts)
            if (headJoint >= 0) {
                for (v in 0 until verts) {
                    var w = 0f
                    for (k in 0 until 4) {
                        if (body.joints[v * 4 + k].toInt() == headJoint) w += body.weights[v * 4 + k]
                    }
                    headWeight[v] = w
                }
            }
            val crestBins = floatArrayOf(0.04f, 0.06f, 0.10f, 0.14f, 0.18f, 0.22f)
            fun crest(source: FloatArray, bin: Float): Float {
                var best = -Float.MAX_VALUE
                for (v in 0 until verts) {
                    if (headWeight[v] >= 0.3f) continue
                    if (kotlin.math.abs(kotlin.math.abs(body.positions[v * 3]) - bin) >= 0.012f) continue
                    if (body.positions[v * 3 + 1] < 1.20f) continue
                    if (source[v * 3 + 1] > best) best = source[v * 3 + 1]
                }
                return best
            }
            val crests = crestBins.map { crest(bodyMorphed, it) }
            val crown = (0 until verts).maxOf { bodyMorphed[it * 3 + 1] }
            val crestText = crestBins.indices.joinToString(" ") { "x=${crestBins[it]}:${"%.4f".format(crests[it])}" }
            for (i in 0 until crests.size - 1) {
                assertTrue(
                    "$preset shoulder crest is not a downward slope from the neck: $crestText",
                    crests[i + 1] <= crests[i] + 0.004f
                )
            }
            assertTrue(
                "$preset crown ${"%.4f".format(crown)} only ${"%.3f".format(crown - crests.max())} m above the shoulder crest: $crestText",
                crown - crests.max() >= 0.19f
            )
            println(
                "LOWERED-DIAG $preset armLowered=${"%.2f".format(weights[Morphology.ARM_LOWERED])} " +
                    "bindInner/Outer=${"%.4f".format(innerBind)}/${"%.4f".format(outerBind)} " +
                    "skinnedInner/Outer=${"%.4f".format(innerSk)}/${"%.4f".format(outerSk)} " +
                    "crown=${"%.4f".format(crown)} crests=[$crestText]"
            )

            if (preset == CharacterPreset.MONK) {
                val robe = readSkinnedPrim(preset.appearanceAssetPath, "Apparel_ShaolinRobe")
                val robeRig = rig(preset.appearanceAssetPath)
                val garmentNames = robeRig.jointNodes.map { robeRig.nodes[it].name }
                val paletteIndexByName = bodyNames.withIndex().associate { (i, n) -> n to i }
                val remap = IntArray(garmentNames.size) { paletteIndexByName.getValue(garmentNames[it]) }
                val robeWeights = FloatArray(Morphology.TARGETS)
                PsdMorphs.writeWeights(robeWeights, robeWeights.size, frame, builder.metadata, 0f)
                val robeMorphed = morphedPositions(robe, robeWeights)
                val robeSkinned = skinAll(robe, palette, remap, robeMorphed)
                fun robeTop(source: FloatArray, xlo: Float, xhi: Float): Float {
                    var best = -Float.MAX_VALUE
                    val verts = robe.positions.size / 3
                    for (v in 0 until verts) {
                        val x = kotlin.math.abs(robe.positions[v * 3])
                        if (x < xlo || x >= xhi) continue
                        if (robe.positions[v * 3 + 1] < 1.20f) continue
                        if (source[v * 3 + 1] > best) best = source[v * 3 + 1]
                    }
                    return best
                }
                val robeInner = robeTop(robeMorphed, 0.09f, 0.12f)
                val robeOuter = robeTop(robeMorphed, shoulderX - 0.02f, shoulderX + 0.05f)
                assertTrue(
                    "monk robe shoulder cap still flares: inner=$robeInner outer=$robeOuter",
                    robeOuter <= robeInner - 0.005f
                )
                val robeInnerSk = robeTop(robeSkinned, 0.09f, 0.12f)
                val robeOuterSk = robeTop(robeSkinned, shoulderX - 0.02f, shoulderX + 0.05f)
                assertTrue(
                    "monk robe shoulder cap still flares in the stand: inner=$robeInnerSk outer=$robeOuterSk",
                    robeOuterSk <= robeInnerSk - 0.003f
                )
                println(
                    "ROBE-DIAG inner/outer bind=${"%.4f".format(robeInner)}/${"%.4f".format(robeOuter)} " +
                        "skinned=${"%.4f".format(robeInnerSk)}/${"%.4f".format(robeOuterSk)}"
                )
            }

            if (preset == CharacterPreset.FEMALE_ATHLETIC) {
                val garment = readSkinnedPrim(preset.appearanceAssetPath, "Apparel_CompressionSet")
                val garmentRig = rig(preset.appearanceAssetPath)
                val garmentNames = garmentRig.jointNodes.map { garmentRig.nodes[it].name }
                val paletteIndexByName = bodyNames.withIndex().associate { (i, n) -> n to i }
                val remap = IntArray(garmentNames.size) { paletteIndexByName.getValue(garmentNames[it]) }
                val garmentWeights = FloatArray(Morphology.TARGETS)
                PsdMorphs.writeWeights(garmentWeights, garmentWeights.size, frame, builder.metadata, 0f)
                val garmentSkinned = skinAll(garment, palette, remap, morphedPositions(garment, garmentWeights))
                val bodyNormals = skinNormals(body, palette, bodyRemap)
                val grid = TriGrid(garmentSkinned, garment.faces)
                val bindGrid = TriGrid(garment.positions, garment.faces)
                var minClearance = Float.MAX_VALUE
                var underMin = Float.MAX_VALUE
                var chestMin = Float.MAX_VALUE
                var strapMin = Float.MAX_VALUE
                var samples = 0
                var pokes = 0
                val verts = body.positions.size / 3
                val torsoOwned = bodyNames.withIndex().filter { (_, n) ->
                    n in setOf("Hips", "Spine", "Chest", "Neck", "LeftShoulder", "RightShoulder",
                        "LeftScapula", "RightScapula", "LeftUpLeg", "RightUpLeg")
                }.map { it.index }.toIntArray()
                for (v in 0 until verts) {
                    var torsoWeight = 0f
                    for (q in 0 until 4) {
                        val joint = body.joints[v * 4 + q].toInt()
                        if (joint in torsoOwned.toList()) torsoWeight += body.weights[v * 4 + q]
                    }
                    if (torsoWeight < 0.5f) continue
                    if (body.positions[v * 3 + 1] > 1.33f && torsoWeight < 0.5f) continue
                    val bx = body.positions[v * 3]; val by = body.positions[v * 3 + 1]; val bz = body.positions[v * 3 + 2]
                    if (by < 1.15f || by > 1.45f) continue
                    if (kotlin.math.abs(bx) > 0.16f) continue
                    if (body.normals[v * 3 + 2] < -0.12f) continue
                    val bindAhead = bindGrid.rayRange(bx, by, bz, body.normals[v * 3], body.normals[v * 3 + 1], body.normals[v * 3 + 2]).first
                    if (bindAhead > 0.032f || bindAhead < 0.0005f) continue
                    val px = bodySkinned[v * 3]; val py = bodySkinned[v * 3 + 1]; val pz = bodySkinned[v * 3 + 2]
                    val nx = bodyNormals[v * 3]; val ny = bodyNormals[v * 3 + 1]; val nz = bodyNormals[v * 3 + 2]
                    val (ahead, behind) = grid.rayRange(px, py, pz, nx, ny, nz)
                    if (behind > -1.0e30f && behind < -0.0015f && ahead > 0.04f) {
                        val cp = grid.nearestPoint(px, py, pz) ?: continue
                        val ddx = cp[0] - px; val ddy = cp[1] - py; val ddz = cp[2] - pz
                        if (ddx * ddx + ddy * ddy + ddz * ddz > 0.0004f) continue
                        val depth = -(ddx * nx + ddy * ny + ddz * nz)
                        if (depth > 0.0015f) {
                            pokes++
                            println("BRA-POKE-AT bind=(${"%.3f".format(bx)},${"%.3f".format(by)},${"%.3f".format(bz)}) behind=${"%.2f".format(depth * 1000)}mm")
                        }
                        continue
                    }
                    if (ahead > 0.04f) continue
                    samples++
                    minClearance = minOf(minClearance, ahead)
                    when {
                        by < 1.22f -> underMin = minOf(underMin, ahead)
                        by < 1.36f -> chestMin = minOf(chestMin, ahead)
                        else -> strapMin = minOf(strapMin, ahead)
                    }
                }
                println(
                    "BRA-DIAG samples=$samples min=${"%.2f".format(minClearance * 1000)}mm " +
                        "under=${"%.2f".format(underMin * 1000)} chest=${"%.2f".format(chestMin * 1000)} " +
                        "strap=${"%.2f".format(strapMin * 1000)} pokes=$pokes"
                )
                assertTrue("female chest/strap clearance samples too few: $samples", samples >= 40)
                assertTrue(
                    "female underbust clearance ${"%.2f".format(underMin * 1000)}mm < 4.0mm",
                    underMin >= 0.004f
                )
                assertTrue(
                    "female chest clearance ${"%.2f".format(chestMin * 1000)}mm < 4.0mm",
                    chestMin >= 0.004f
                )
                assertTrue(
                    "female strap clearance ${"%.2f".format(strapMin * 1000)}mm < 4.0mm",
                    strapMin >= 0.004f
                )
                assertTrue(
                    "female chest/strap min clearance ${"%.2f".format(minClearance * 1000)}mm < 4.0mm",
                    minClearance >= 0.004f
                )
                assertTrue("female chest/strap poke-through count $pokes", pokes == 0)
            }
        }
    }

    /**
     * Stage 2.4: joint-flexion and active muscular PSD targets activate from real joint angles and
     * the exercise load; elbow/knee thickness stays within 5% of rest at 90°+ flexion and peak
     * muscular morphs never push the body through the compression set or shorts.
     */
    @Test
    fun psdMorphTargetsPreserveJointVolumeAndActivateMuscles() {
        val requiredTargets = listOf(
            "arm_lowered", "joint_elbow_flex", "joint_knee_hip_flex",
            "muscle_biceps_triceps", "muscle_quads_calves_glutes", "muscle_abs_core"
        )
        for (preset in CharacterPreset.entries) {
            val rig = rig(preset.bodyAssetPath)
            val def = preset.bindDefinition
            val units = X1Bind.unitsPerMetre(def)
            val solver = BiomechanicsSolver(
                rig, RomProfile.forPreset(preset), BodyCapsuleSet.forPreset(preset), floorY = 0f
            )
            val retargeter = PoseRetargeter(
                rig, MonkJointResolver.resolve(rig), BoneMap.basis, def,
                biomechanics = solver, meshArmAbductionDegrees = preset.meshArmAbductionDegrees
            )
            val body = readSkinnedPrim(preset.bodyAssetPath, "HumanoidBody")
            val bodyNames = rig.jointNodes.map { rig.nodes[it].name }
            val bodyRemap = IntArray(bodyNames.size) { it }
            val garmentName = if (preset == CharacterPreset.MONK) "Apparel_ShaolinRobe"
                else "Apparel_CompressionSet"
            val garment = readSkinnedPrim(preset.appearanceAssetPath, garmentName)
            for (name in requiredTargets) {
                assertTrue("$preset body missing morph target $name", morphSlot(body, name) >= 0)
                assertTrue("$preset garment missing morph target $name", morphSlot(garment, name) >= 0)
            }

            fun frameAndPalette(builder: com.monkfitness.app.animation.PoseBuilder, progress: Float):
                Pair<SkeletonPose, FloatArray> {
                val pipeline = SkeletonPipeline(def)
                val source = object : CharacterPoseSource {
                    override fun pose(): SkeletonPose = builder.build(
                        PoseContext(progress = progress, side = Side.RIGHT, definition = def)
                    )
                    override fun progress(): Float = progress
                }
                val producer = CharacterFrameProducer(pipeline, builder.metadata, source, def)
                repeat(2) { producer.next() }
                val frame = producer.next()
                return frame to retargeter.boneMatrices(frame, units)
            }

            val pushUp = StandardPushUpPose()
            val pullUp = StandardPullUpPose()
            val airSquat = AirSquatPose()
            val (pushFrame, pushPalette) = frameAndPalette(pushUp, 0.5f)
            val (pullFrame, _) = frameAndPalette(pullUp, 0.5f)
            val (squatFrame, squatPalette) = frameAndPalette(airSquat, 0.5f)

            fun poseWeights(frame: SkeletonPose, builder: com.monkfitness.app.animation.PoseBuilder,
                            progress: Float): FloatArray {
                val out = FloatArray(Morphology.TARGETS)
                PsdMorphs.writeWeights(out, out.size, frame, builder.metadata, progress)
                return out
            }
            val pushWeights = poseWeights(pushFrame, pushUp, 0.5f)
            val pullWeights = poseWeights(pullFrame, pullUp, 0.5f)
            val squatWeights = poseWeights(squatFrame, airSquat, 0.5f)

            for ((label, w) in listOf("pushUp" to pushWeights, "pullUp" to pullWeights, "airSquat" to squatWeights)) {
                assertTrue(
                    "$preset $label muscle_biceps_triceps=${w[Morphology.MUSCLE_BICEPS_TRICEPS]} not active",
                    w[Morphology.MUSCLE_BICEPS_TRICEPS] > 0.05f
                )
                assertTrue(
                    "$preset $label muscle_quads_calves_glutes=${w[Morphology.MUSCLE_QUADS_CALVES_GLUTES]} not active",
                    w[Morphology.MUSCLE_QUADS_CALVES_GLUTES] > 0.05f
                )
                assertTrue(
                    "$preset $label muscle_abs_core=${w[Morphology.MUSCLE_ABS_CORE]} not active",
                    w[Morphology.MUSCLE_ABS_CORE] > 0.05f
                )
            }
            assertTrue(
                "$preset pushUp elbow joint target not active: ${pushWeights[Morphology.JOINT_ELBOW_FLEX]}",
                pushWeights[Morphology.JOINT_ELBOW_FLEX] > 0.15f
            )
            assertTrue(
                "$preset airSquat knee/hip joint target not active: ${squatWeights[Morphology.JOINT_KNEE_HIP_FLEX]}",
                squatWeights[Morphology.JOINT_KNEE_HIP_FLEX] > 0.15f
            )

            // Ring thickness: mean distance of the tube ring around the joint from its centroid,
            // rest (bind) vs posed with the joint target active. Uniform radial LBS loss would
            // fail this; the bend-plane PSD target restores the cross-section.
            val shoulderX = when (preset) {
                CharacterPreset.FEMALE_ATHLETIC -> 0.165f
                CharacterPreset.MALE_ATHLETIC, CharacterPreset.MONK -> 0.186f
            }
            val upperLen = when (preset) {
                CharacterPreset.FEMALE_ATHLETIC -> 0.2749f
                CharacterPreset.MALE_ATHLETIC -> 0.2911f
                CharacterPreset.MONK -> 0.3234f
            }
            val armRad = Math.toRadians(if (preset == CharacterPreset.MONK) 41.1247 else 0.0)
            val armAxis = floatArrayOf(sin(armRad).toFloat(), -cos(armRad).toFloat(), 0f)
            val elbowCenter = floatArrayOf(
                shoulderX + armAxis[0] * upperLen, 1.4351f + armAxis[1] * upperLen, 0f
            )
            val kneeCenter = floatArrayOf(0.0889f, 0.4972f, 0f)
            fun ringRadius(source: FloatArray, center: FloatArray, axis: FloatArray,
                           radialMax: Float, minX: Float = -10f): Pair<Float, Int> {
                val idx = ArrayList<Int>()
                val verts = body.positions.size / 3
                for (v in 0 until verts) {
                    if (body.positions[v * 3] < minX) continue
                    val px = body.positions[v * 3] - center[0]
                    val py = body.positions[v * 3 + 1] - center[1]
                    val pz = body.positions[v * 3 + 2] - center[2]
                    val s = px * axis[0] + py * axis[1] + pz * axis[2]
                    if (kotlin.math.abs(s) > 0.018f) continue
                    val rx = px - axis[0] * s; val ry = py - axis[1] * s; val rz = pz - axis[2] * s
                    val r = sqrt(rx * rx + ry * ry + rz * rz)
                    if (r < 0.015f || r > radialMax) continue
                    idx += v
                }
                var cx = 0f; var cy = 0f; var cz = 0f
                for (v in idx) { cx += source[v * 3]; cy += source[v * 3 + 1]; cz += source[v * 3 + 2] }
                val n = idx.size.coerceAtLeast(1)
                cx /= n; cy /= n; cz /= n
                var sum = 0f
                for (v in idx) {
                    val dx = source[v * 3] - cx; val dy = source[v * 3 + 1] - cy; val dz = source[v * 3 + 2] - cz
                    sum += sqrt(dx * dx + dy * dy + dz * dz)
                }
                return (sum / n) to idx.size
            }
            val down = floatArrayOf(0f, -1f, 0f)
            val pushSkinned = skinAll(body, pushPalette, bodyRemap, morphedPositions(body, pushWeights))
            val (elbowRest, elbowN) = ringRadius(body.positions, elbowCenter, armAxis, 0.062f, shoulderX - 0.04f)
            val (elbowPosed, _) = ringRadius(pushSkinned, elbowCenter, armAxis, 0.062f, shoulderX - 0.04f)
            val elbowRatio = elbowPosed / elbowRest
            println("ELBOW-DIAG $preset rest=${"%.4f".format(elbowRest)} posed=${"%.4f".format(elbowPosed)} n=$elbowN ratio=${"%.3f".format(elbowRatio)}")
            assertTrue("$preset elbow ring too few verts: $elbowN", elbowN >= 12)
            assertTrue(
                "$preset elbow thickness at 90°+ flex is ${"%.1f".format(elbowRatio * 100)}% of rest",
                elbowRatio in 0.95f..1.05f
            )
            val squatSkinned = skinAll(body, squatPalette, bodyRemap, morphedPositions(body, squatWeights))
            val (kneeRest, kneeN) = ringRadius(body.positions, kneeCenter, down, 0.11f, 0f)
            val (kneePosed, _) = ringRadius(squatSkinned, kneeCenter, down, 0.11f, 0f)
            val kneeRatio = kneePosed / kneeRest
            println("KNEE-DIAG $preset rest=${"%.4f".format(kneeRest)} posed=${"%.4f".format(kneePosed)} n=$kneeN ratio=${"%.3f".format(kneeRatio)}")
            assertTrue("$preset knee ring too few verts: $kneeN", kneeN >= 15)
            assertTrue(
                "$preset knee thickness at 90°+ flex is ${"%.1f".format(kneeRatio * 100)}% of rest",
                kneeRatio in 0.95f..1.05f
            )
            println(
                "PSD-DIAG $preset pushBiceps=${"%.2f".format(pushWeights[Morphology.MUSCLE_BICEPS_TRICEPS])} " +
                    "pushElbowW=${"%.2f".format(pushWeights[Morphology.JOINT_ELBOW_FLEX])} " +
                    "squatLeg=${"%.2f".format(squatWeights[Morphology.MUSCLE_QUADS_CALVES_GLUTES])} " +
                    "squatAbs=${"%.2f".format(squatWeights[Morphology.MUSCLE_ABS_CORE])} " +
                    "squatKneeW=${"%.2f".format(squatWeights[Morphology.JOINT_KNEE_HIP_FLEX])} " +
                    "elbowRatio=${"%.3f".format(elbowRatio)}($elbowN) kneeRatio=${"%.3f".format(kneeRatio)}($kneeN)"
            )

            // Peak muscular morphs on body and garment together: no garment poke-through.
            val garmentRig = rig(preset.appearanceAssetPath)
            val garmentNames = garmentRig.jointNodes.map { garmentRig.nodes[it].name }
            val paletteIndexByName = bodyNames.withIndex().associate { (i, n) -> n to i }
            val remap = IntArray(garmentNames.size) { paletteIndexByName.getValue(garmentNames[it]) }
            fun peakWeights(winner: FloatArray): FloatArray {
                val out = winner.copyOf()
                for (slot in listOf(
                    Morphology.MUSCLE_BICEPS_TRICEPS,
                    Morphology.MUSCLE_QUADS_CALVES_GLUTES,
                    Morphology.MUSCLE_ABS_CORE
                )) out[slot] = 1f
                return out
            }
            val peakCases: List<Triple<String, FloatArray, FloatArray>> = listOf(
                Triple("pushUp", pushPalette, peakWeights(pushWeights)),
                Triple("airSquat", squatPalette, peakWeights(squatWeights))
            )
            for ((poseName, pPalette, peak) in peakCases) {
                val bodySk = skinAll(body, pPalette, bodyRemap, morphedPositions(body, peak))
                val bodyNrm = skinNormals(body, pPalette, bodyRemap)
                val gSk = skinAll(garment, pPalette, remap, morphedPositions(garment, peak))
                val grid = TriGrid(gSk, garment.faces)
                val bindGrid = TriGrid(garment.positions, garment.faces)
                val isMonk = preset == CharacterPreset.MONK
                val reach = if (isMonk) 0.15f else 0.04f
                val maskDist = if (isMonk) 0.025f else 0.012f
                val boundarySegs = ArrayList<Pair<Int, Int>>()
                run {
                    val edgeCount = HashMap<Long, Int>()
                    var fi = 0
                    while (fi < garment.faces.size) {
                        for (e in 0 until 3) {
                            val a = garment.faces[fi + e]; val b = garment.faces[fi + (e + 1) % 3]
                            val lo = minOf(a, b); val hi = maxOf(a, b)
                            val key = lo.toLong() shl 32 or hi.toLong()
                            edgeCount[key] = (edgeCount[key] ?: 0) + 1
                        }
                        fi += 3
                    }
                    for ((key, count) in edgeCount) if (count == 1) {
                        boundarySegs += (key shr 32).toInt() to key.toInt()
                    }
                }
                fun boundaryDistance(px: Float, py: Float, pz: Float): Float {
                    var best = Float.MAX_VALUE
                    for ((a, b) in boundarySegs) {
                        val ax = garment.positions[a * 3]; val ay = garment.positions[a * 3 + 1]; val az = garment.positions[a * 3 + 2]
                        val bx = garment.positions[b * 3]; val by = garment.positions[b * 3 + 1]; val bz = garment.positions[b * 3 + 2]
                        val abx = bx - ax; val aby = by - ay; val abz = bz - az
                        val len2 = abx * abx + aby * aby + abz * abz
                        val t = if (len2 > 0f) (((px - ax) * abx + (py - ay) * aby + (pz - az) * abz) / len2).coerceIn(0f, 1f) else 0f
                        val dx = px - (ax + abx * t); val dy = py - (ay + aby * t); val dz = pz - (az + abz * t)
                        val d = sqrt(dx * dx + dy * dy + dz * dz)
                        if (d < best) best = d
                    }
                    return best
                }
                val rimMargin = if (isMonk) 0.025f else 0.006f
                var pokes = 0
                var worst = 0f
                val verts = body.positions.size / 3
                for (v in 0 until verts) {
                    val bx = body.positions[v * 3]; val by = body.positions[v * 3 + 1]; val bz = body.positions[v * 3 + 2]
                    if (bindGrid.nearestDistance(bx, by, bz) > maskDist) continue
                    if (boundaryDistance(bx, by, bz) < rimMargin) continue
                    // Bind coverage along the body normal; rims excluded by a 6mm (compression) margin.
                    val (aheadBind, _) = bindGrid.rayRange(
                        bx, by, bz, body.normals[v * 3], body.normals[v * 3 + 1], body.normals[v * 3 + 2]
                    )
                    if (aheadBind > maskDist + 0.002f) continue
                    // Covered means wrapped, not merely near: the hit point on the cloth must sit
                    // inside the garment boundary, matching the garment-sink gate's rim erosion.
                    val hx = bx + body.normals[v * 3] * aheadBind
                    val hy = by + body.normals[v * 3 + 1] * aheadBind
                    val hz = bz + body.normals[v * 3 + 2] * aheadBind
                    if (boundaryDistance(hx, hy, hz) < rimMargin) continue
                    if (grid.nearestDistance(
                            bodySk[v * 3], bodySk[v * 3 + 1], bodySk[v * 3 + 2]
                        ) > reach) continue
                    val (ahead, behind) = grid.rayRange(
                        bodySk[v * 3], bodySk[v * 3 + 1], bodySk[v * 3 + 2],
                        bodyNrm[v * 3], bodyNrm[v * 3 + 1], bodyNrm[v * 3 + 2]
                    )
                    if (!(behind > -1.0e30f && behind < -0.0015f && ahead > reach)) continue
                    val cp = grid.nearestPoint(bodySk[v * 3], bodySk[v * 3 + 1], bodySk[v * 3 + 2]) ?: continue
                    val ddx = cp[0] - bodySk[v * 3]; val ddy = cp[1] - bodySk[v * 3 + 1]; val ddz = cp[2] - bodySk[v * 3 + 2]
                    if (ddx * ddx + ddy * ddy + ddz * ddz > 0.0004f) continue
                    val depth = -(ddx * bodyNrm[v * 3] + ddy * bodyNrm[v * 3 + 1] + ddz * bodyNrm[v * 3 + 2])
                    if (depth > 0.0015f) { pokes++; worst = maxOf(worst, depth) }
                }
                println("PEAK-POKE-DIAG $preset $poseName pokes=$pokes worst=${"%.2f".format(worst * 1000)}mm")
                assertTrue("$preset $poseName peak muscular morphs poke garment: $pokes pokes worst ${"%.2f".format(worst * 1000)}mm",
                    pokes == 0)
            }
        }
    }

    /**
     * Arm NORMALs must be the welded arm geometry's own. Only arm/forearm/hand/finger vertices
     * (arm_chain > 0.5) are measured: an arm rescale that moves POSITION without recomputing
     * NORMAL leaves the forearm shaded as the old shape, and a stale normal fails here.
     */
    @Test
    fun armNormalsMatchWeldedGeometry() {
        for (preset in listOf(CharacterPreset.MALE_ATHLETIC, CharacterPreset.FEMALE_ATHLETIC)) {
            val rig = rig(preset.bodyAssetPath)
            val names = rig.jointNodes.map { rig.nodes[it].name }
            val armJoints = names.indices.filter { i ->
                val n = names[i]
                n.startsWith("LeftArm") || n.startsWith("RightArm") ||
                    n.startsWith("LeftForeArm") || n.startsWith("RightForeArm") ||
                    n.startsWith("LeftHand") || n.startsWith("RightHand") ||
                    listOf("Thumb", "Index", "Middle", "Ring", "Pinky").any { it in n }
            }.toSet()
            val body = readSkinnedPrim(preset.bodyAssetPath, "HumanoidBody")
            val verts = body.positions.size / 3
            val arm = BooleanArray(verts)
            for (v in 0 until verts) {
                var w = 0f
                for (k in 0 until 4) if (body.joints[v * 4 + k].toInt() in armJoints) w += body.weights[v * 4 + k]
                arm[v] = w > 0.5f
            }
            data class WeldKey(val x: Long, val y: Long, val z: Long)
            fun keyOf(v: Int) = WeldKey(
                Math.round(body.positions[v * 3] * 1e5),
                Math.round(body.positions[v * 3 + 1] * 1e5),
                Math.round(body.positions[v * 3 + 2] * 1e5)
            )
            val acc = HashMap<WeldKey, DoubleArray>()
            for (f in body.faces.indices step 3) {
                val va = body.faces[f]; val vb = body.faces[f + 1]; val vc = body.faces[f + 2]
                val ux = (body.positions[vb * 3] - body.positions[va * 3]).toDouble()
                val uy = (body.positions[vb * 3 + 1] - body.positions[va * 3 + 1]).toDouble()
                val uz = (body.positions[vb * 3 + 2] - body.positions[va * 3 + 2]).toDouble()
                val vx = (body.positions[vc * 3] - body.positions[va * 3]).toDouble()
                val vy = (body.positions[vc * 3 + 1] - body.positions[va * 3 + 1]).toDouble()
                val vz = (body.positions[vc * 3 + 2] - body.positions[va * 3 + 2]).toDouble()
                val nx = uy * vz - uz * vy
                val ny = uz * vx - ux * vz
                val nz = ux * vy - uy * vx
                for (vi in intArrayOf(va, vb, vc)) {
                    val sum = acc.getOrPut(keyOf(vi)) { DoubleArray(3) }
                    sum[0] += nx; sum[1] += ny; sum[2] += nz
                }
            }
            var with = 0
            var against = 0
            for (v in 0 until verts) {
                if (!arm[v]) continue
                val sum = acc.getValue(keyOf(v))
                val len = sqrt(sum[0] * sum[0] + sum[1] * sum[1] + sum[2] * sum[2])
                if (len <= 1e-12) continue
                val dot = sum[0] / len * body.normals[v * 3] + sum[1] / len * body.normals[v * 3 + 1] +
                    sum[2] / len * body.normals[v * 3 + 2]
                if (dot >= 0.0) with++ else against++
            }
            val sign = if (against > with) -1.0 else 1.0
            val angles = ArrayList<Double>()
            var sumDeg = 0.0
            var inverted = 0
            for (v in 0 until verts) {
                if (!arm[v]) continue
                val sum = acc.getValue(keyOf(v))
                val len = sqrt(sum[0] * sum[0] + sum[1] * sum[1] + sum[2] * sum[2])
                if (len <= 1e-12) continue
                val dot = sign * (sum[0] / len * body.normals[v * 3] + sum[1] / len * body.normals[v * 3 + 1] +
                    sum[2] / len * body.normals[v * 3 + 2])
                val deg = Math.toDegrees(acos(dot.coerceIn(-1.0, 1.0)))
                angles.add(deg)
                sumDeg += deg
                if (deg > 90.0) inverted++
            }
            angles.sort()
            val mean = sumDeg / angles.size
            val p95 = angles[(angles.size * 95 / 100).coerceAtMost(angles.size - 1)]
            println("ARM-NORMALS $preset armVerts=${angles.size} mean=${"%.2f".format(mean)} " +
                "p95=${"%.2f".format(p95)} inverted=$inverted")
            assertTrue("$preset arm normal mean ${"%.2f".format(mean)} deg >= 2.0 deg", mean < 2.0)
            assertTrue("$preset arm normal p95 ${"%.2f".format(p95)} deg >= 15.0 deg", p95 < 15.0)
            assertEquals("$preset inverted arm normals", 0, inverted)
        }
    }

    /**
     * The shorts copy the body's own morph deltas 1:1 (no 1.35x nearest-vertex overshoot) and
     * keep skin out through the deep-squat hold on the glutes and lower back.
     */
    @Test
    fun shortsHave1To1MorphParityAndClearGlutesInDeepSquat() {
        val compressionBones = setOf(
            "Hips", "Spine", "Chest", "Neck", "LeftShoulder", "RightShoulder",
            "LeftScapula", "RightScapula", "LeftUpLeg", "RightUpLeg",
            "LeftLeg", "RightLeg", "LeftFoot", "RightFoot"
        )
        for (preset in listOf(CharacterPreset.MALE_ATHLETIC, CharacterPreset.FEMALE_ATHLETIC)) {
            val rig = rig(preset.bodyAssetPath)
            val def = preset.bindDefinition
            val units = X1Bind.unitsPerMetre(def)
            val bodyNames = rig.jointNodes.map { rig.nodes[it].name }
            val body = readSkinnedPrim(preset.bodyAssetPath, "HumanoidBody")
            val shorts = readSkinnedPrim(preset.appearanceAssetPath, "Apparel_CompressionSet")

            // 1:1 parity: no shared target may push the shorts further than the body does.
            for (name in listOf("joint_knee_hip_flex", "muscle_quads_calves_glutes", "muscle_abs_core")) {
                val bSlot = morphSlot(body, name)
                val gSlot = morphSlot(shorts, name)
                assertTrue("$preset body missing $name", bSlot >= 0)
                assertTrue("$preset shorts missing $name", gSlot >= 0)
                val bd = body.targets[bSlot]
                val gd = shorts.targets[gSlot]
                var bMax = 0f
                for (v in 0 until body.positions.size / 3) {
                    val m = sqrt(bd[v * 3] * bd[v * 3] + bd[v * 3 + 1] * bd[v * 3 + 1] + bd[v * 3 + 2] * bd[v * 3 + 2])
                    if (m > bMax) bMax = m
                }
                var gMax = 0f
                for (v in 0 until shorts.positions.size / 3) {
                    if (shorts.positions[v * 3 + 1] >= 1.10f) continue
                    val m = sqrt(gd[v * 3] * gd[v * 3] + gd[v * 3 + 1] * gd[v * 3 + 1] + gd[v * 3 + 2] * gd[v * 3 + 2])
                    if (m > gMax) gMax = m
                }
                var bGlute = 0f
                for (v in 0 until body.positions.size / 3) {
                    val y = body.positions[v * 3 + 1]; val z = body.positions[v * 3 + 2]
                    if (y < 0.84f || y > 1.06f || z >= 0f) continue
                    val m = sqrt(bd[v * 3] * bd[v * 3] + bd[v * 3 + 1] * bd[v * 3 + 1] + bd[v * 3 + 2] * bd[v * 3 + 2])
                    if (m > bGlute) bGlute = m
                }
                var gGlute = 0f
                for (v in 0 until shorts.positions.size / 3) {
                    val y = shorts.positions[v * 3 + 1]; val z = shorts.positions[v * 3 + 2]
                    if (y < 0.84f || y > 1.06f || z >= 0f) continue
                    val m = sqrt(gd[v * 3] * gd[v * 3] + gd[v * 3 + 1] * gd[v * 3 + 1] + gd[v * 3 + 2] * gd[v * 3 + 2])
                    if (m > gGlute) gGlute = m
                }
                val ratio = gMax / bMax.coerceAtLeast(1e-9f)
                val gluteRatio = gGlute / bGlute.coerceAtLeast(1e-9f)
                println("SHORTS-PARITY $preset $name bodyMax=${"%.2f".format(bMax * 1000)} " +
                    "shortsMax=${"%.2f".format(gMax * 1000)} ratio=${"%.2f".format(ratio)} " +
                    "gluteRatio=${"%.2f".format(gluteRatio)}")
                assertTrue("$preset $name shorts overshoot body (ratio $ratio): 1.35x copy still shipping",
                    ratio <= 1.05f)
                if (bGlute > 1e-5f) assertTrue("$preset $name glute ratio $gluteRatio outside 0.9..1.05",
                    gluteRatio in 0.9f..1.05f)
            }

            // Shorts rows only: the female top (y >= 1.10) is a separate panel.
            val sv = shorts.positions.size / 3
            val isShorts = BooleanArray(sv) { shorts.positions[it * 3 + 1] < 1.10f }
            val sfList = ArrayList<Int>()
            var fi = 0
            while (fi < shorts.faces.size) {
                if (isShorts[shorts.faces[fi]] && isShorts[shorts.faces[fi + 1]] && isShorts[shorts.faces[fi + 2]]) {
                    sfList.add(shorts.faces[fi]); sfList.add(shorts.faces[fi + 1]); sfList.add(shorts.faces[fi + 2])
                }
                fi += 3
            }
            val shortsFaces = sfList.toIntArray()
            val edgeUse = HashMap<Long, Int>()
            fi = 0
            while (fi < shortsFaces.size) {
                for (e in 0 until 3) {
                    val a = shortsFaces[fi + e]; val b = shortsFaces[fi + (e + 1) % 3]
                    val key = (minOf(a, b).toLong() shl 32) or maxOf(a, b).toLong()
                    edgeUse[key] = (edgeUse[key] ?: 0) + 1
                }
                fi += 3
            }
            val rim = ArrayList<FloatArray>()
            for ((key, count) in edgeUse) if (count == 1) {
                val a = (key shr 32).toInt(); val b = key.toInt()
                rim.add(floatArrayOf(
                    shorts.positions[a * 3], shorts.positions[a * 3 + 1], shorts.positions[a * 3 + 2],
                    shorts.positions[b * 3], shorts.positions[b * 3 + 1], shorts.positions[b * 3 + 2]
                ))
            }
            fun rimDistance(x: Float, y: Float, z: Float): Float {
                var best = Float.MAX_VALUE
                for (s in rim) {
                    val ux = s[3] - s[0]; val uy = s[4] - s[1]; val uz = s[5] - s[2]
                    val len2 = ux * ux + uy * uy + uz * uz
                    val t = if (len2 <= 1e-12f) 0f else
                        (((x - s[0]) * ux + (y - s[1]) * uy + (z - s[2]) * uz) / len2).coerceIn(0f, 1f)
                    val dx = x - (s[0] + ux * t); val dy = y - (s[1] + uy * t); val dz = z - (s[2] + uz * t)
                    val d = sqrt(dx * dx + dy * dy + dz * dz)
                    if (d < best) best = d
                }
                return best
            }
            fun dominantJoint(v: Int): String {
                var best = 0; var bestW = -1f
                for (k in 0 until 4) {
                    val w = body.weights[v * 4 + k]
                    if (w > bestW) { bestW = w; best = body.joints[v * 4 + k].toInt() }
                }
                return bodyNames[best]
            }
            val bindGrid = TriGrid(shorts.positions, shortsFaces)
            val covered = BooleanArray(body.positions.size / 3)
            for (v in covered.indices) {
                if (dominantJoint(v) !in compressionBones) continue
                val bx = body.positions[v * 3]; val by = body.positions[v * 3 + 1]; val bz = body.positions[v * 3 + 2]
                if (bindGrid.nearestDistance(bx, by, bz) > 0.012f) continue
                val (ahead, _) = bindGrid.rayRange(
                    bx, by, bz, body.normals[v * 3], body.normals[v * 3 + 1], body.normals[v * 3 + 2]
                )
                if (ahead <= 0f || ahead > 0.025f) continue
                val cx = bx + body.normals[v * 3] * ahead
                val cy = by + body.normals[v * 3 + 1] * ahead
                val cz = bz + body.normals[v * 3 + 2] * ahead
                covered[v] = rimDistance(cx, cy, cz) >= 0.006f
            }

            // Frames: bind (identity) and the deep-squat hold with the body's PSD morph weights.
            val pipeline = SkeletonPipeline(def)
            val builder = DeepSquatHoldPose()
            val source = object : CharacterPoseSource {
                override fun pose(): SkeletonPose = builder.build(
                    PoseContext(progress = 1f, side = Side.RIGHT, definition = def)
                )
            }
            val producer = CharacterFrameProducer(pipeline, builder.metadata, source, def)
            repeat(2) { producer.next() }
            val frame = producer.next()
            val solver = BiomechanicsSolver(
                rig, RomProfile.forPreset(preset), BodyCapsuleSet.forPreset(preset), floorY = 0f
            )
            val retargeter = PoseRetargeter(
                rig, MonkJointResolver.resolve(rig), BoneMap.basis, def, biomechanics = solver,
                meshArmAbductionDegrees = preset.meshArmAbductionDegrees
            )
            val deepPalette = retargeter.boneMatrices(frame, units)
            val deepWeights = FloatArray(Morphology.TARGETS)
            PsdMorphs.writeWeights(deepWeights, deepWeights.size, frame, builder.metadata, 1f)
            val identity = FloatArray(rig.jointNodes.size * 16)
            for (j in 0 until rig.jointNodes.size) {
                identity[j * 16] = 1f; identity[j * 16 + 5] = 1f; identity[j * 16 + 10] = 1f; identity[j * 16 + 15] = 1f
            }
            val bodyRemap = IntArray(bodyNames.size) { it }
            val appearanceRig = rig(preset.appearanceAssetPath)
            val garmentNames = appearanceRig.jointNodes.map { appearanceRig.nodes[it].name }
            val paletteIndexByName = bodyNames.withIndex().associate { (i, n) -> n to i }
            val remap = IntArray(garmentNames.size) { paletteIndexByName.getValue(garmentNames[it]) }

            val poses = listOf(
                Triple("bind", identity, FloatArray(Morphology.TARGETS)),
                Triple("deepSquat", deepPalette, deepWeights)
            )
            for ((poseName, palette, weights) in poses) {
                val bodySk = skinAll(body, palette, bodyRemap, morphedPositions(body, weights))
                val bodyNrm = skinNormals(body, palette, bodyRemap)
                val shortsSk = skinAll(shorts, palette, remap, morphedPositions(shorts, weights))
                val grid = TriGrid(shortsSk, shortsFaces)
                var pokes = 0
                var worst = 0f
                for (v in 0 until body.positions.size / 3) {
                    if (!covered[v]) continue
                    val (ahead, behind) = grid.rayRange(
                        bodySk[v * 3], bodySk[v * 3 + 1], bodySk[v * 3 + 2],
                        bodyNrm[v * 3], bodyNrm[v * 3 + 1], bodyNrm[v * 3 + 2]
                    )
                    if (!(behind > -1.0e30f && behind < -0.0015f && ahead > 0.04f)) continue
                    val cp = grid.nearestPoint(bodySk[v * 3], bodySk[v * 3 + 1], bodySk[v * 3 + 2]) ?: continue
                    val ddx = cp[0] - bodySk[v * 3]; val ddy = cp[1] - bodySk[v * 3 + 1]; val ddz = cp[2] - bodySk[v * 3 + 2]
                    if (ddx * ddx + ddy * ddy + ddz * ddz > 0.0004f) continue
                    val depth = -(ddx * bodyNrm[v * 3] + ddy * bodyNrm[v * 3 + 1] + ddz * bodyNrm[v * 3 + 2])
                    if (depth > 0.0015f) { pokes++; worst = maxOf(worst, depth) }
                }
                println("SHORTS-CLEAR $preset $poseName covered=${covered.count { it }} pokes=$pokes " +
                    "worst=${"%.2f".format(worst * 1000)}mm")
                assertEquals("$preset shorts $poseName skin poke-through: $pokes pokes worst " +
                    "${"%.2f".format(worst * 1000)}mm", 0, pokes)
            }
        }
    }

    private fun quatAt(array: FloatArray, node: Int): Quat =
        Quat(array[node * 4], array[node * 4 + 1], array[node * 4 + 2], array[node * 4 + 3])

    private fun assetAxis(rig: GltfRig, from: String, to: String): FloatArray {
        val rest = rig.restWorldTranslations()
        val a = rest[rig.nodeByName(from)!!]
        val b = rest[rig.nodeByName(to)!!]
        val out = floatArrayOf(b[0] - a[0], b[1] - a[1], b[2] - a[2])
        val len = sqrt(out[0] * out[0] + out[1] * out[1] + out[2] * out[2])
        for (i in 0..2) out[i] /= len
        return out
    }

    private fun axialAngleDegrees(delta: Quat, axis: FloatArray): Float {
        val d = delta.x * axis[0] + delta.y * axis[1] + delta.z * axis[2]
        return Math.toDegrees((2.0 * kotlin.math.atan2(d, delta.w)).toDouble()).toFloat()
    }

    private fun applyAxialTwist(
        pose: SkeletonPose, child: Joint, parent: Joint, axis: Vector3, degrees: Float
    ) {
        val parentQ = quatOfRotation(pose.getJointRotation(parent))
        val childQ = quatOfRotation(pose.getJointRotation(child))
        val local = parentQ.conjugate() * childQ
        val twist = Quat.fromAxisAngle(axis.x, axis.y, axis.z, Math.toRadians(degrees.toDouble()).toFloat())
        val world = (parentQ * (twist * local)).normalized()
        val x = world.x; val y = world.y; val z = world.z; val w = world.w
        val angle = 2f * kotlin.math.acos(w.coerceIn(-1f, 1f))
        val s = sqrt(1f - w * w)
        val v = if (s < 1e-5f) Vector3(axis.x, axis.y, axis.z) else Vector3(x / s, y / s, z / s)
        pose.setJointRotation(child, JointRotation(v, angle))
    }

    private fun quatOfRotation(r: JointRotation): Quat = Quat.fromAxisAngle(r.axis.x, r.axis.y, r.axis.z, r.angle)

    private class SkinnedPrim(
        val positions: FloatArray, val normals: FloatArray,
        val joints: FloatArray, val weights: FloatArray, val faces: IntArray,
        val targetNames: List<String> = emptyList(),
        val targets: List<FloatArray> = emptyList()
    )

    private fun readSkinnedPrim(path: String, meshName: String): SkinnedPrim {
        val buffer = ByteBuffer.wrap(bytes(path)).order(ByteOrder.LITTLE_ENDIAN)
        buffer.int; buffer.int; buffer.int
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

        fun accessor(index: Int): FloatArray {
            val a = json.getJSONArray("accessors").getJSONObject(index)
            val view = json.getJSONArray("bufferViews").getJSONObject(a.getInt("bufferView"))
            val start = view.optInt("byteOffset", 0) + a.optInt("byteOffset", 0)
            val components = when (a.getString("type")) {
                "VEC2" -> 2
                "VEC3" -> 3
                "VEC4" -> 4
                else -> 1
            }
            val elemSize = when (a.getInt("componentType")) {
                5126 -> 4
                5123 -> 2
                5125 -> 4
                else -> 1
            }
            val stride = view.optInt("byteStride", components * elemSize)
            val out = FloatArray(a.getInt("count") * components)
            for (v in 0 until a.getInt("count")) {
                val at = start + v * stride
                for (c in 0 until components) {
                    val normalized = a.optBoolean("normalized", false)
                    out[v * components + c] = when (a.getInt("componentType")) {
                        5126 -> bin.getFloat(at + c * 4)
                        5123 -> {
                            val x = (bin.getShort(at + c * 2).toInt() and 0xFFFF).toFloat()
                            if (normalized) x / 65535f else x
                        }
                        5125 -> {
                            val x = bin.getInt(at + c * 4).toFloat()
                            if (normalized) x / 4294967295f else x
                        }
                        else -> {
                            val x = (bin.get(at + c).toInt() and 0xFF).toFloat()
                            if (normalized) x / 255f else x
                        }
                    }
                }
            }
            return out
        }

        val meshes = json.getJSONArray("meshes")
        var mesh: JSONObject? = null
        for (m in 0 until meshes.length()) {
            if (meshes.getJSONObject(m).optString("name") == meshName) mesh = meshes.getJSONObject(m)
        }
        val prim = requireNotNull(mesh) { "mesh $meshName missing in $path" }
            .getJSONArray("primitives").getJSONObject(0)
        val attrs = prim.getJSONObject("attributes")
        val indices = accessor(prim.getInt("indices"))
        val namesArray = requireNotNull(mesh).optJSONObject("extras")?.optJSONArray("targetNames")
        val targetNames = if (namesArray == null) emptyList()
            else List(namesArray.length()) { namesArray.optString(it) }
        val targetArray = prim.optJSONArray("targets")
        val targets = if (targetArray == null) emptyList()
            else List(targetArray.length()) { slot ->
                accessor(targetArray.getJSONObject(slot).getInt("POSITION"))
            }
        return SkinnedPrim(
            accessor(attrs.getInt("POSITION")),
            accessor(attrs.getInt("NORMAL")),
            accessor(attrs.getInt("JOINTS_0")),
            accessor(attrs.getInt("WEIGHTS_0")),
            IntArray(indices.size) { indices[it].toInt() },
            targetNames,
            targets
        )
    }

    /** Bind positions with the given morph weights folded in (float slots in asset order). */
    private fun morphedPositions(prim: SkinnedPrim, weights: FloatArray): FloatArray {
        val out = prim.positions.copyOf()
        for (slot in prim.targets.indices) {
            val w = weights.getOrElse(slot) { 0f }
            if (w == 0f) continue
            val delta = prim.targets[slot]
            for (i in out.indices) out[i] += w * delta[i]
        }
        return out
    }

    private fun morphSlot(prim: SkinnedPrim, name: String): Int = prim.targetNames.indexOf(name)

    private fun skinAll(
        prim: SkinnedPrim, palette: FloatArray, remap: IntArray,
        source: FloatArray = prim.positions
    ): FloatArray {
        val pos = source
        val out = FloatArray(pos.size)
        for (v in 0 until pos.size / 3) {
            var x = 0f; var y = 0f; var z = 0f
            for (k in 0 until 4) {
                val w = prim.weights[v * 4 + k]
                if (w <= 0f) continue
                val o = remap[prim.joints[v * 4 + k].toInt()] * 16
                val px = pos[v * 3]; val py = pos[v * 3 + 1]; val pz = pos[v * 3 + 2]
                x += w * (palette[o] * px + palette[o + 4] * py + palette[o + 8] * pz + palette[o + 12])
                y += w * (palette[o + 1] * px + palette[o + 5] * py + palette[o + 9] * pz + palette[o + 13])
                z += w * (palette[o + 2] * px + palette[o + 6] * py + palette[o + 10] * pz + palette[o + 14])
            }
            out[v * 3] = x; out[v * 3 + 1] = y; out[v * 3 + 2] = z
        }
        return out
    }

    private fun skinNormals(prim: SkinnedPrim, palette: FloatArray, remap: IntArray): FloatArray {
        val src = prim.normals
        val out = FloatArray(src.size)
        // A normal must transform by the inverse-transpose of the blended 3x3 matrix
        // (its cofactor), not by the matrix itself: at a deep hip fold the blended matrix
        // is far from orthogonal and the naive rotation mispoints the poke ray.
        for (v in 0 until src.size / 3) {
            var m00 = 0f; var m10 = 0f; var m20 = 0f
            var m01 = 0f; var m11 = 0f; var m21 = 0f
            var m02 = 0f; var m12 = 0f; var m22 = 0f
            for (k in 0 until 4) {
                val w = prim.weights[v * 4 + k]
                if (w <= 0f) continue
                val o = remap[prim.joints[v * 4 + k].toInt()] * 16
                m00 += w * palette[o]; m10 += w * palette[o + 1]; m20 += w * palette[o + 2]
                m01 += w * palette[o + 4]; m11 += w * palette[o + 5]; m21 += w * palette[o + 6]
                m02 += w * palette[o + 8]; m12 += w * palette[o + 9]; m22 += w * palette[o + 10]
            }
            val nx = src[v * 3]; val ny = src[v * 3 + 1]; val nz = src[v * 3 + 2]
            val c00 = m11 * m22 - m12 * m21
            val c01 = m12 * m20 - m10 * m22
            val c02 = m10 * m21 - m11 * m20
            val c10 = m02 * m21 - m01 * m22
            val c11 = m00 * m22 - m02 * m20
            val c12 = m01 * m20 - m00 * m21
            val c20 = m01 * m12 - m02 * m11
            val c21 = m02 * m10 - m00 * m12
            val c22 = m00 * m11 - m01 * m10
            var x = c00 * nx + c01 * ny + c02 * nz
            var y = c10 * nx + c11 * ny + c12 * nz
            var z = c20 * nx + c21 * ny + c22 * nz
            val len = sqrt(x * x + y * y + z * z)
            if (len > 1e-12f) { x /= len; y /= len; z /= len }
            out[v * 3] = x; out[v * 3 + 1] = y; out[v * 3 + 2] = z
        }
        return out
    }

    /**
     * Uniform-grid triangle index over a skinned garment: AABB-bucketed triangles for nearest
     * distance, and raycasts along a direction gathering only the cells the ray passes near.
     */
    private class TriGrid(private val pos: FloatArray, private val faces: IntArray) {
        private val cell = 0.02f
        private val buckets = HashMap<Long, MutableList<Int>>()
        private val stamp = IntArray(faces.size / 3)
        private var queryMark = 0

        init {
            var t = 0
            while (t < faces.size) {
                val a = faces[t] * 3; val b = faces[t + 1] * 3; val c = faces[t + 2] * 3
                val minX = minOf(pos[a], pos[b], pos[c]); val maxX = maxOf(pos[a], pos[b], pos[c])
                val minY = minOf(pos[a + 1], pos[b + 1], pos[c + 1])
                val maxY = maxOf(pos[a + 1], pos[b + 1], pos[c + 1])
                val minZ = minOf(pos[a + 2], pos[b + 2], pos[c + 2])
                val maxZ = maxOf(pos[a + 2], pos[b + 2], pos[c + 2])
                for (cx in floorDiv(minX / cell)..floorDiv(maxX / cell)) {
                    for (cy in floorDiv(minY / cell)..floorDiv(maxY / cell)) {
                        for (cz in floorDiv(minZ / cell)..floorDiv(maxZ / cell)) {
                            buckets.getOrPut(key(cx, cy, cz)) { mutableListOf() }.add(t / 3)
                        }
                    }
                }
                t += 3
            }
        }

        private fun floorDiv(v: Float): Int = kotlin.math.floor(v).toInt()

        private fun key(cx: Int, cy: Int, cz: Int): Long =
            ((cx + 512).toLong() shl 42) or ((cy + 512).toLong() shl 21) or (cz + 512).toLong()

        fun nearestDistance(px: Float, py: Float, pz: Float): Float {
            val bx = floorDiv(px / cell); val by = floorDiv(py / cell); val bz = floorDiv(pz / cell)
            var best = Float.MAX_VALUE
            queryMark++
            for (dx in -2..2) for (dy in -2..2) for (dz in -2..2) {
                val cellTris = buckets[key(bx + dx, by + dy, bz + dz)] ?: continue
                for (tri in cellTris) {
                    if (stamp[tri] == queryMark) continue
                    stamp[tri] = queryMark
                    val a = faces[tri * 3] * 3; val b = faces[tri * 3 + 1] * 3; val c = faces[tri * 3 + 2] * 3
                    val cp = closestOnTriangle(
                        px, py, pz,
                        pos[a], pos[a + 1], pos[a + 2],
                        pos[b], pos[b + 1], pos[b + 2],
                        pos[c], pos[c + 1], pos[c + 2]
                    )
                    val ddx = px - cp[0]; val ddy = py - cp[1]; val ddz = pz - cp[2]
                    val d2 = ddx * ddx + ddy * ddy + ddz * ddz
                    if (d2 < best) best = d2
                }
            }
            return if (best == Float.MAX_VALUE) Float.MAX_VALUE else sqrt(best)
        }

        fun nearestPoint(px: Float, py: Float, pz: Float): FloatArray? {
            val bx = floorDiv(px / cell); val by = floorDiv(py / cell); val bz = floorDiv(pz / cell)
            var best = Float.MAX_VALUE
            var bestPt: FloatArray? = null
            queryMark++
            for (dx in -2..2) for (dy in -2..2) for (dz in -2..2) {
                val cellTris = buckets[key(bx + dx, by + dy, bz + dz)] ?: continue
                for (tri in cellTris) {
                    if (stamp[tri] == queryMark) continue
                    stamp[tri] = queryMark
                    val a = faces[tri * 3] * 3; val b = faces[tri * 3 + 1] * 3; val c = faces[tri * 3 + 2] * 3
                    val cp = closestOnTriangle(
                        px, py, pz,
                        pos[a], pos[a + 1], pos[a + 2],
                        pos[b], pos[b + 1], pos[b + 2],
                        pos[c], pos[c + 1], pos[c + 2]
                    )
                    val ddx = px - cp[0]; val ddy = py - cp[1]; val ddz = pz - cp[2]
                    val d2 = ddx * ddx + ddy * ddy + ddz * ddz
                    if (d2 < best) { best = d2; bestPt = cp }
                }
            }
            return bestPt
        }

        /** (nearest cloth ahead of the point along the direction, nearest behind it), metres. */
        var lastBehindTri = -1

        fun rayRange(px: Float, py: Float, pz: Float, dx: Float, dy: Float, dz: Float): Pair<Float, Float> {
            var ahead = Float.MAX_VALUE
            var behind = -Float.MAX_VALUE
            lastBehindTri = -1
            queryMark++
            var step = -15
            while (step <= 15) {
                val t = step * 0.01f
                val bx = floorDiv((px + dx * t) / cell)
                val by = floorDiv((py + dy * t) / cell)
                val bz = floorDiv((pz + dz * t) / cell)
                for (gx in bx - 1..bx + 1) for (gy in by - 1..by + 1) for (gz in bz - 1..bz + 1) {
                    val cellTris = buckets[key(gx, gy, gz)] ?: continue
                    for (tri in cellTris) {
                        if (stamp[tri] == queryMark) continue
                        stamp[tri] = queryMark
                        val a = faces[tri * 3] * 3; val b = faces[tri * 3 + 1] * 3; val c = faces[tri * 3 + 2] * 3
                        val hit = rayTriangle(
                            px, py, pz, dx, dy, dz,
                            pos[a], pos[a + 1], pos[a + 2],
                            pos[b], pos[b + 1], pos[b + 2],
                            pos[c], pos[c + 1], pos[c + 2]
                        )
                        if (!hit.isNaN()) {
                            if (hit > 0.0005f && hit < ahead) ahead = hit
                            if (hit < -0.0005f && hit > behind) { behind = hit; lastBehindTri = tri }
                        }
                    }
                }
                step++
            }
            return ahead to behind
        }

        private fun rayTriangle(
            px: Float, py: Float, pz: Float, dx: Float, dy: Float, dz: Float,
            ax: Float, ay: Float, az: Float,
            bx: Float, by: Float, bz: Float,
            cx: Float, cy: Float, cz: Float
        ): Float {
            val e1x = bx - ax; val e1y = by - ay; val e1z = bz - az
            val e2x = cx - ax; val e2y = cy - ay; val e2z = cz - az
            val hvx = dy * e2z - dz * e2y
            val hvy = dz * e2x - dx * e2z
            val hvz = dx * e2y - dy * e2x
            val det = e1x * hvx + e1y * hvy + e1z * hvz
            if (abs(det) < 1e-12f) return Float.NaN
            val invDet = 1f / det
            val sx = px - ax; val sy = py - ay; val sz = pz - az
            val u = (sx * hvx + sy * hvy + sz * hvz) * invDet
            if (u < -1e-6f || u > 1f + 1e-6f) return Float.NaN
            val qx = sy * e1z - sz * e1y
            val qy = sz * e1x - sx * e1z
            val qz = sx * e1y - sy * e1x
            val v = (dx * qx + dy * qy + dz * qz) * invDet
            if (v < -1e-6f || u + v > 1f + 1e-6f) return Float.NaN
            return (e2x * qx + e2y * qy + e2z * qz) * invDet
        }

        private fun closestOnTriangle(
            px: Float, py: Float, pz: Float,
            ax: Float, ay: Float, az: Float,
            bx: Float, by: Float, bz: Float,
            cx: Float, cy: Float, cz: Float
        ): FloatArray {
            val abx = bx - ax; val aby = by - ay; val abz = bz - az
            val acx = cx - ax; val acy = cy - ay; val acz = cz - az
            val apx = px - ax; val apy = py - ay; val apz = pz - az
            val d1 = abx * apx + aby * apy + abz * apz
            val d2 = acx * apx + acy * apy + acz * apz
            if (d1 <= 0f && d2 <= 0f) return floatArrayOf(ax, ay, az)
            val bpx = px - bx; val bpy = py - by; val bpz = pz - bz
            val d3 = abx * bpx + aby * bpy + abz * bpz
            val d4 = acx * bpx + acy * bpy + acz * bpz
            if (d3 >= 0f && d4 <= d3) return floatArrayOf(bx, by, bz)
            val vc = d1 * d4 - d3 * d2
            if (vc <= 0f && d1 >= 0f && d3 <= 0f) {
                val v = d1 / (d1 - d3)
                return floatArrayOf(ax + v * abx, ay + v * aby, az + v * abz)
            }
            val cpx = px - cx; val cpy = py - cy; val cpz = pz - cz
            val d5 = abx * cpx + aby * cpy + abz * cpz
            val d6 = acx * cpx + acy * cpy + acz * cpz
            if (d6 >= 0f && d5 <= d6) return floatArrayOf(cx, cy, cz)
            val vb = d5 * d2 - d1 * d6
            if (vb <= 0f && d2 >= 0f && d6 <= 0f) {
                val w = d2 / (d2 - d6)
                return floatArrayOf(ax + w * acx, ay + w * acy, az + w * acz)
            }
            val va = d3 * d6 - d5 * d4
            if (va <= 0f && (d4 - d2) >= 0f && (d5 - d3) >= 0f) {
                val w = (d4 - d2) / ((d4 - d2) + (d5 - d3))
                return floatArrayOf(bx + w * (cx - bx), by + w * (cy - by), bz + w * (cz - bz))
            }
            val denom = 1f / (va + vb + vc)
            val v = vb * denom
            val w = vc * denom
            return floatArrayOf(ax + abx * v + acx * w, ay + aby * v + acz * w, az + abz * v + acz * w)
        }
    }

    private fun targetName(slot: Int): String = when (slot) {
        Morphology.SHOULDER_WIDTH -> "ShoulderWidth"
        Morphology.CHEST_VOLUME -> "ChestVolume"
        Morphology.WAIST_WIDTH -> "WaistWidth"
        Morphology.LIMB_THICKNESS -> "LimbThickness"
        Morphology.HEAD_SCALE -> "HeadScale"
        Morphology.ARM_LOWERED -> "arm_lowered"
        Morphology.JOINT_ELBOW_FLEX -> "joint_elbow_flex"
        Morphology.JOINT_KNEE_HIP_FLEX -> "joint_knee_hip_flex"
        Morphology.MUSCLE_BICEPS_TRICEPS -> "muscle_biceps_triceps"
        Morphology.MUSCLE_QUADS_CALVES_GLUTES -> "muscle_quads_calves_glutes"
        else -> "muscle_abs_core"
    }
}
