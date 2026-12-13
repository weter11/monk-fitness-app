package com.monkfitness.app.character

import com.monkfitness.app.animation.Joint
import com.monkfitness.app.animation.PoseContext
import com.monkfitness.app.animation.PoseMetadata
import com.monkfitness.app.animation.PivotType
import com.monkfitness.app.animation.EnvironmentDefinition
import com.monkfitness.app.animation.Side
import com.monkfitness.app.animation.SkeletonPipeline
import com.monkfitness.app.animation.SkeletonPose
import com.monkfitness.app.animation.SupportDefinition
import com.monkfitness.app.poses.StandingPreviewPose
import com.monkfitness.app.poses.AirSquatPose
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.acos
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
        val counts = HashMap<String, Int>()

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
                    var bestJoint = -1; var bestWeight = 0f
                    for (set in 0 until if (joints1 == null) 1 else 2) {
                        val js = if (set == 0) joints0[v] else joints1!![v]
                        val ws = if (set == 0) weights0[v] else weights1!![v]
                        for (k in 0 until 4) {
                            if (ws[k] <= 0f) continue
                            val joint = js[k].toInt()
                            val t = transform(joint, pos[v])
                            skinned[0] += ws[k] * t[0]; skinned[1] += ws[k] * t[1]; skinned[2] += ws[k] * t[2]
                            if (ws[k] > bestWeight) { bestWeight = ws[k]; bestJoint = joint }
                        }
                    }
                    if (bestJoint >= 0 && bestWeight > 0.5f) {
                        val name = names[bestJoint]
                        val sum = sums.getOrPut(name) { FloatArray(3) }
                        sum[0] += skinned[0]; sum[1] += skinned[1]; sum[2] += skinned[2]
                        counts[name] = (counts[name] ?: 0) + 1
                    }
                }
            }
        }
        return sums.mapValues { (name, sum) ->
            val n = counts.getValue(name).toFloat()
            floatArrayOf(sum[0] / n, sum[1] / n, sum[2] / n)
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
