package com.monkfitness.app.character

import com.monkfitness.app.animation.Joint
import com.monkfitness.app.animation.PoseContext
import com.monkfitness.app.animation.Side
import com.monkfitness.app.animation.SkeletonDefinition
import com.monkfitness.app.animation.SkeletonPipeline
import com.monkfitness.app.animation.SkeletonPose
import com.monkfitness.app.animation.Vector3
import com.monkfitness.app.poses.PoseRegistry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The monk's neck and head pivots, measured on the shipped asset: the bind, the aim of the upper-body
 * chain, the head's nod lever and the right hand's mirror. The mesh itself is unchanged — only the
 * joints that were sitting inside the skull moved onto the mesh's own junctions.
 */
class MonkRigPivotsTest {

    private val preset = CharacterPreset.MONK
    private val definition: SkeletonDefinition = preset.bindDefinition
    private val unitsPerMetre = X1Bind.unitsPerMetre(definition)

    private fun bytes(path: String): ByteArray {
        val file = File("src/main/assets/$path")
        assertTrue("generated asset missing: ${file.absolutePath}", file.isFile)
        return file.readBytes()
    }

    private val rig: GltfRig by lazy { GltfRig.parse(bytes(preset.bodyAssetPath)) }
    private val boneByJoint: Map<Joint, Int> by lazy { MonkJointResolver.resolve(rig) }
    private val world by lazy { rig.restWorldTranslations() }
    private val bind: Map<Joint, Vector3> by lazy { X1Bind.bindJoints(definition) }

    private fun node(name: String): Int =
        requireNotNull(rig.nodeByName(name)) { "the monk rig has no bone $name" }

    private fun rest(name: String): FloatArray = world[node(name)]

    /** The lift V1 applied to the monk's head and neck: the mesh landmarks moved with it. */
    private val v1HeadLift = 0.072766f

    // ------------------------------------------------------------------ the bind on the asset

    /**
     * A1 for this preset: every mapped bone head is the engine joint it is bound to. The upper-body
     * chain is the part that moved, so a bind left on the old neck length fails here by 73 mm.
     */
    @Test
    fun everyMappedBoneHeadCoincidesWithTheMonkBind() {
        val measured = BoneMap.byJoint.mapValues { (_, bone) ->
            val p = rest(bone)
            X1Bind.toEngine(Vector3(p[0], p[1], p[2]), unitsPerMetre)
        }
        val worst = measured.maxByOrNull { (joint, engine) ->
            val expected = bind.getValue(joint)
            magnitude(engine, expected)
        }!!
        val residual = magnitude(worst.value, bind.getValue(worst.key))
        assertEquals("the bind covers every mapped joint", BoneMap.byJoint.size, measured.size)
        assertTrue(
            "A1: worst ${worst.key} at ${residual * 1000f / unitsPerMetre} mm",
            residual <= X1Bind.engineUnits(X1Bind.TAU_BIND_MM, unitsPerMetre)
        )
        // The change this preset makes, stated in the asset's own metres where a drift would show up.
        val neck = X1Bind.toAsset(bind.getValue(Joint.NECK_END))
        val head = X1Bind.toAsset(bind.getValue(Joint.HEAD_POS))
        val chest = X1Bind.toAsset(bind.getValue(Joint.CHEST))
        assertEquals("the neck pivot sits on the mesh's neck junction", 0.0848f, neck.y - chest.y, 1e-4f)
        assertEquals("the head pivot sits at the skull's base", 0.0109f, head.y - neck.y, 1e-4f)
    }

    // ------------------------------------------------------------------ aim of the upper body

    /**
     * The 13 upper-body bones the head/neck and hand changes can aim: the five axial joints, then
     * each side's scapula, arm, forearm and hand. A bone is aimed when its own rotation carries its
     * bind direction onto the published segment, so the drawn segment is the pose's segment.
     */
    @Test
    fun everyUpperBodyBoneIsAimedAtItsPublishedSegment() {
        val bones = listOf(
            Joint.PELVIS, Joint.LUMBAR, Joint.CHEST, Joint.NECK_END, Joint.HEAD_POS,
            Joint.SCAPULA_A, Joint.SHOULDER_A, Joint.ELBOW_A, Joint.HAND_A,
            Joint.SCAPULA_P, Joint.SHOULDER_P, Joint.ELBOW_P, Joint.HAND_P
        )
        val segments = boneSegments()
        val pose = noddedPose()
        val retargeter = PoseRetargeter(rig, boneByJoint, BoneMap.basis, definition)
        val matrices = retargeter.boneMatrices(pose, unitsPerMetre)
        var worstJoint = Joint.PELVIS
        var worstDegrees = 0f
        var worstScapula = 0f
        assertEquals("13 mapped bones are aimed", 13, bones.size)
        for (joint in bones) {
            val aimed = aimedDirection(joint, matrices, segments)
            val published = publishedDirection(pose, segments, joint)
            val degrees = angleDegrees(aimed, published)
            if (joint == Joint.SCAPULA_A || joint == Joint.SCAPULA_P) {
                // Stage 2.2 couples the scapula to the extra horizontal reach; its aim now points
                // at the elevated shoulder target rather than the raw published segment.
                worstScapula = maxOf(worstScapula, degrees)
                continue
            }
            if (degrees > worstDegrees) {
                worstDegrees = degrees
                worstJoint = joint
            }
        }
        assertTrue("worst aim $worstJoint at $worstDegrees deg", worstDegrees < 0.05f)
        assertTrue("scapula coupling aim $worstScapula deg", worstScapula < 15f)
        println(
            "monk aim: ${bones.size} bones, worst $worstJoint at ${"%.4f".format(worstDegrees)} deg, " +
                "coupled scapula ${"%.2f".format(worstScapula)} deg"
        )
    }

    private class Segment(val first: Joint, val second: Joint)

    /** The same engine segments `PoseRetargeter` aims, including its root stance for the pelvis. */
    private fun boneSegments(): Map<Joint, Segment> = buildMap {
        put(Joint.PELVIS, Segment(Joint.PELVIS, Joint.LUMBAR))
        put(Joint.LUMBAR, Segment(Joint.LUMBAR, Joint.CHEST))
        put(Joint.CHEST, Segment(Joint.CHEST, Joint.NECK_END))
        put(Joint.NECK_END, Segment(Joint.NECK_END, Joint.HEAD_POS))
        put(Joint.HEAD_POS, Segment(Joint.NECK_END, Joint.HEAD_POS))
        for (side in listOf(
            listOf(Joint.CLAVICLE_A, Joint.SCAPULA_A, Joint.SHOULDER_A, Joint.ELBOW_A, Joint.HAND_A, Joint.FINGERTIPS_A),
            listOf(Joint.CLAVICLE_P, Joint.SCAPULA_P, Joint.SHOULDER_P, Joint.ELBOW_P, Joint.HAND_P, Joint.FINGERTIPS_P)
        )) {
            put(side[1], Segment(side[1], side[2]))
            put(side[2], Segment(side[2], side[3]))
            put(side[3], Segment(side[3], side[4]))
            put(side[4], Segment(side[4], side[5]))
        }
    }

    /**
     * The bone's own rotation applied to its bind direction. The skinning matrix is
     * `jointWorld · inverseBind` and every inverse bind is a translation, so its 3x3 block is the
     * world rotation the renderer skins with. The pelvis has no incoming segment, so its stance axis
     * is up.
     */
    private fun aimedDirection(joint: Joint, matrices: FloatArray, segments: Map<Joint, Segment>): Vector3 {
        val node = boneByJoint.getValue(joint)
        val index = rig.jointNodes.indexOf(node)
        check(index >= 0) { "$joint is not a skin joint" }
        val m = index * 16
        val r = floatArrayOf(
            matrices[m], matrices[m + 1], matrices[m + 2],
            matrices[m + 4], matrices[m + 5], matrices[m + 6],
            matrices[m + 8], matrices[m + 9], matrices[m + 10]
        )
        val segment = segments.getValue(joint)
        val direction = if (joint == Joint.PELVIS) {
            floatArrayOf(0f, 1f, 0f)
        } else {
            val from = bind.getValue(segment.first)
            val to = bind.getValue(segment.second)
            X1Bind.toAssetDirection(Vector3(to.x - from.x, to.y - from.y, to.z - from.z))
                .let { floatArrayOf(it.x, it.y, it.z) }
        }
        val out = Vector3(
            r[0] * direction[0] + r[3] * direction[1] + r[6] * direction[2],
            r[1] * direction[0] + r[4] * direction[1] + r[7] * direction[2],
            r[2] * direction[0] + r[5] * direction[1] + r[8] * direction[2]
        )
        return normalize(out)
    }

    private fun publishedDirection(pose: SkeletonPose, segments: Map<Joint, Segment>, joint: Joint): Vector3 {
        if (joint == Joint.PELVIS) return Vector3(0f, 1f, 0f)
        val segment = segments.getValue(joint)
        val from = pose.getJoint(segment.first)
        val to = pose.getJoint(segment.second)
        return normalize(X1Bind.toAssetDirection(Vector3(to.x - from.x, to.y - from.y, to.z - from.z)))
    }

    private fun normalize(v: Vector3): Vector3 {
        val length = sqrt(v.x * v.x + v.y * v.y + v.z * v.z)
        require(length > 1e-6f) { "zero-length direction" }
        return Vector3(v.x / length, v.y / length, v.z / length)
    }

    private fun angleDegrees(a: Vector3, b: Vector3): Float {
        // atan2(|a x b|, a.b) is well conditioned at 0, where acos(dot) floors at 0.02 deg in float.
        val cx = a.y * b.z - a.z * b.y
        val cy = a.z * b.x - a.x * b.z
        val cz = a.x * b.y - a.y * b.x
        val cross = sqrt(cx * cx + cy * cy + cz * cz)
        val dot = a.x * b.x + a.y * b.y + a.z * b.z
        return Math.toDegrees(kotlin.math.atan2(cross, dot).toDouble()).toFloat()
    }

    /** The conv bind, with the head chain carried 20 degrees forward about the neck pivot. */
    private fun noddedPose(degrees: Float = 20f): SkeletonPose {
        val pose = SkeletonPose().apply { bind.forEach { (joint, p) -> setJoint(joint, p) } }
        val pivot = bind.getValue(Joint.NECK_END)
        val theta = Math.toRadians(-degrees.toDouble())
        val c = cos(theta).toFloat()
        val s = sin(theta).toFloat()
        for (joint in listOf(Joint.NECK_END, Joint.HEAD_POS)) {
            val p = bind.getValue(joint)
            val dx = p.x - pivot.x
            val dy = p.y - pivot.y
            pose.setJoint(joint, Vector3(pivot.x + dx * c - dy * s, pivot.y + dx * s + dy * c, p.z))
        }
        // A forward reach on both arms, so the arm chain is aimed too rather than resting on its bind.
        for (side in listOf(Triple(Joint.SHOULDER_A, Joint.ELBOW_A, Joint.HAND_A), Triple(Joint.SHOULDER_P, Joint.ELBOW_P, Joint.HAND_P))) {
            val shoulder = bind.getValue(side.first)
            val t = Math.toRadians(40.0)
            val cc = cos(t).toFloat()
            val ss = sin(t).toFloat()
            for (joint in listOf(side.first, side.second, side.third)) {
                val p = bind.getValue(joint)
                val dx = p.x - shoulder.x
                val dy = p.y - shoulder.y
                pose.setJoint(joint, Vector3(shoulder.x + dx * cc - dy * ss, shoulder.y + dx * ss + dy * cc, p.z))
            }
        }
        return pose
    }

    // ------------------------------------------------------------------ the nod lever

    /**
     * A 20 degree nod must swing the crown (70 mm) far more than the chin (the old rig did the
     * opposite: 27 mm crown against 58 mm chin, because the head bone was 73 mm long and the pivot sat
     * at brow height).
     */
    @Test
    fun aTwentyDegreeNodSwingsTheCrownNotTheChin() {
        val positions = bodyPositions()
        val pivotY = rest("Head")[1]
        val crown = positions.maxByOrNull { it[1] }!!
        val chin = chinVertex(positions)
        val jaw = jawUnderside(positions)
        val crownTravel = travel(crown, pivotY)
        val chinTravel = travel(chin, pivotY)
        val jawTravel = travel(jaw, pivotY)
        assertTrue(
            "crown ${crownTravel} mm, chin ${chinTravel} mm at y=${chin[1]}, jaw ${jawTravel} mm at y=${jaw[1]}",
            crownTravel in 60f..80f
        )
        assertTrue("the y=1.499 midline point must travel far less than the crown: ${chinTravel} mm", chinTravel < 35f)
        assertTrue("the chin's own surface should travel about 45 mm: ${jawTravel} mm", jawTravel in 36f..52f)
        assertTrue("the crown must out-travel the chin", crownTravel > jawTravel && jawTravel > chinTravel)
        println(
            "monk nod 20 deg about Head y=$pivotY: crown ${"%.1f".format(crownTravel)} mm, " +
                "chin(y=${"%.4f".format(chin[1])}) ${"%.1f".format(chinTravel)} mm, " +
                "jaw(y=${"%.4f".format(jaw[1])}) ${"%.1f".format(jawTravel)} mm"
        )
    }

    private fun chinVertex(positions: List<FloatArray>): FloatArray =
        positions.filter { abs(it[0]) < 0.02f && abs(it[1] - (1.426f + v1HeadLift)) < 0.025f && it[2] > 0.05f }
            .minByOrNull { abs(it[1] - (1.426f + v1HeadLift)) }!!

    private fun jawUnderside(positions: List<FloatArray>): FloatArray =
        positions.filter {
            abs(it[0]) < 0.02f && it[1] > 1.375f + v1HeadLift && it[1] < 1.44f + v1HeadLift && it[2] > 0.05f
        }.minByOrNull { it[1] }!!

    /** Chord length of the point's displacement under a 20 degree pitch about the lateral axis. */
    private fun travel(point: FloatArray, pivotY: Float): Float {
        val theta = Math.toRadians(20.0)
        val c = cos(theta).toFloat()
        val s = sin(theta).toFloat()
        val y = point[1] - pivotY
        val z = point[2]
        val dy = y * c - z * s - y
        val dz = y * s + z * c - z
        return sqrt(dy * dy + dz * dz) * 1000f
    }

    // ------------------------------------------------------------------ the right hand

    /**
     * The right hand's five proximal bones are the left's mirrored in x. The old table copied the
     * left offsets verbatim, so every right digit pointed 14 degrees across the palm instead of out.
     */
    @Test
    fun theRightHandsProximalBonesMirrorTheLefts() {
        val pairs = listOf("Thumb", "Index", "Middle", "Ring", "Pinky")
        var worst = 0f
        for (bone in pairs) {
            val left = direction("LeftHand", "LeftHand$bone")
            val right = direction("RightHand", "RightHand$bone")
            val mirrored = Vector3(-right.x, right.y, right.z)
            worst = maxOf(worst, angleDegrees(left, mirrored))
        }
        assertTrue("worst mirrored digit $worst deg", worst < 0.05f)
        println("monk hand mirror: 5 proximal pairs, worst ${"%.4f".format(worst)} deg")
    }

    private fun direction(parent: String, child: String): Vector3 {
        val a = rest(parent)
        val b = rest(child)
        return normalize(Vector3(b[0] - a[0], b[1] - a[1], b[2] - a[2]))
    }

    // ------------------------------------------------------------------ the range measurement

    /**
     * The rest-pose range gate: a joint that reads 90 degrees at the bind is measuring the wrong
     * vector. Every joint the profile references must be measured, read zero with no pose applied,
     * and leave the pass nothing to clamp.
     */
    @Test
    fun everyReferencedJointIsMeasuredAndReadsZeroAtTheRestPose() {
        val solver = solver()
        val rotations = restRotations()
        val positions = rig.restWorldTranslations()
        solver.solve(rotations, positions)
        val angles = reportRange("rest", solver, rotations, positions)
        val rom = RomProfile.forPreset(preset)
        val referenced = rom.limits.keys.count { rom.referenceOf(it) != null }
        assertEquals("every joint the profile references must be measured", referenced, angles.size)
        val worst = angles.maxByOrNull { it.value }!!
        assertTrue("worst rest deflection ${worst.key} at ${worst.value} deg", worst.value < REST_TOLERANCE_DEG)
        assertEquals(
            "a pose with no deflection must need no correction, ${rom.limits.size} limits read",
            0, solver.report.romCorrections
        )
    }

    /**
     * The same reading at the bottom of the air squat: the measurement has to track the pose, and the
     * pass has to reach it without clamping anything.
     */
    @Test
    fun theAirSquatBottomIsMeasuredWithoutCorrection() {
        val solver = solver()
        val (rotations, positions) = squatBottom()
        solver.solve(rotations, positions)
        val angles = reportRange("air squat bottom", solver, rotations, positions)
        assertEquals("the squat bottom must need no correction", 0, solver.report.romCorrections)
        val rom = RomProfile.forPreset(preset)
        for ((bone, angle) in angles) {
            val limit = rom.limit(bone)?.maxAngleDegrees ?: continue
            assertTrue(
                "$bone reads ${"%.1f".format(angle)} at the squat bottom, past its $limit degree range",
                angle <= limit + RANGE_TOLERANCE_DEG
            )
        }
        assertTrue(
            "a squat bottom folds the knee past the half-squat angle, read ${"%.1f".format(angles.getValue("LeftLeg"))} deg",
            angles.getValue("LeftLeg") > 90f
        )
        assertTrue(
            "a squat bottom closes the hip, read ${"%.1f".format(angles.getValue("LeftUpLeg"))} deg",
            angles.getValue("LeftUpLeg") > 60f
        )
    }

    private fun solver(): BiomechanicsSolver =
        BiomechanicsSolver(rig, RomProfile.forPreset(preset), BodyCapsuleSet.forPreset(preset), floorY = 0f)

    private fun restRotations(): FloatArray = FloatArray(rig.nodes.size * 4).also { a ->
        a[3] = 1f
        rig.restWorldRotations().forEachIndexed { i, q ->
            a[i * 4] = q.x
            a[i * 4 + 1] = q.y
            a[i * 4 + 2] = q.z
            a[i * 4 + 3] = q.w
        }
    }

    /** The air squat's last frame, walked on the preset's own bind and solved the way the session does. */
    private fun squatBottom(): Pair<FloatArray, Array<FloatArray>> {
        val config = requireNotNull(PoseRegistry.getPoseConfig("squat_standard")) {
            "the corpus must carry the air squat"
        }
        val builder = config.builder
        val pipeline = SkeletonPipeline(definition)
        val environment = builder.metadata.environment
        val supported = builder.metadata.support.supportPoints
        fun frame(progress: Float) = pipeline.produceFrame(
            builder.build(PoseContext(progress, Side.RIGHT, definition, 0.0166f, 2500f)),
            environment,
            supported
        )
        repeat(11) { frame(0.3f) }
        val pose = SkeletonPose().apply { copyFrom(frame(1f).pose) }
        val retargeter = PoseRetargeter(rig, boneByJoint, BoneMap.basis, definition, solver())
        retargeter.boneMatrices(pose, unitsPerMetre)
        return retargeter.worldRotations.copyOf() to
            Array(retargeter.worldPositions.size) { retargeter.worldPositions[it].copyOf() }
    }

    /** Prints one frame's whole range table and answers it, so the reading is the evidence. */
    private fun reportRange(
        label: String,
        solver: BiomechanicsSolver,
        rotations: FloatArray,
        positions: Array<FloatArray>
    ): Map<String, Float> {
        val rom = RomProfile.forPreset(preset)
        val angles = LinkedHashMap<String, Float>()
        var unmeasured = 0
        for ((bone, limit) in rom.limits) {
            if (rom.referenceOf(bone) == null) continue
            val angle = solver.jointAngleDegrees(bone, rotations, positions)
            if (angle.isNaN()) {
                unmeasured++
                println("monk $label: $bone is not measurable, limit ${limit.maxAngleDegrees}")
            } else {
                angles[bone] = angle
            }
        }
        println(
            "monk $label: joints=${angles.size} unmeasured=$unmeasured romCorrections=${solver.report.romCorrections} " +
                "worstExcess=${"%.2f".format(solver.report.worstRomExcessDegrees)} " +
                "maxAngle=${"%.1f".format(solver.report.maxJointAngleDegrees)}"
        )
        println("monk $label angles: " + angles.entries.joinToString(", ") { "${it.key}=${"%.1f".format(it.value)}" })
        return angles
    }

    // ------------------------------------------------------------------ the skinning contract

    /** The skin's own contract: one joint slot per bone, four influences, weights that sum to one. */
    @Test
    fun theSkinningContractHolds() {
        val glb = Glb(bytes(preset.bodyAssetPath))
        val body = glb.bodyPrimitive()
        val attributes = body.getJSONObject("attributes")
        val joints = glb.accessor(attributes.getInt("JOINTS_0"))
        val weights = glb.accessor(attributes.getInt("WEIGHTS_0"))
        val positions = glb.accessor(attributes.getInt("POSITION"))
        val indices = glb.accessor(body.getInt("indices")).map { it[0].toInt() }

        var maxInfluences = 0
        var worstWeightError = 0f
        assertTrue("every joint slot names one of the skin's joints", joints.all { row -> row.all { it.toInt() < rig.jointNodes.size } })
        for (w in weights) {
            maxInfluences = maxOf(maxInfluences, w.count { it > 1e-5f })
            val sum = w.sum()
            worstWeightError = maxOf(worstWeightError, abs(sum - 1f))
        }
        assertEquals("the skin carries the 52-bone rig plus the monk's own appended bones", CharacterPreset.BASE_JOINTS + preset.appendedBones, rig.jointNodes.size)
        assertTrue("influences per vertex $maxInfluences", maxInfluences <= 4)
        assertTrue("weights must sum to 1, worst ${worstWeightError}", worstWeightError < 1e-4f)

        // Weight gradient over 2-5 mm edges: the field has to hand over between bones without a step,
        // so the gate is the largest single-edge change the surface may carry.
        var edges = 0
        var over = 0
        var worstGradient = 0f
        for (t in indices.indices step 3) {
            for ((a, b) in listOf(indices[t] to indices[t + 1], indices[t + 1] to indices[t + 2], indices[t + 2] to indices[t])) {
                val pa = positions[a]
                val pb = positions[b]
                val length = sqrt(sq(pa[0] - pb[0]) + sq(pa[1] - pb[1]) + sq(pa[2] - pb[2]))
                if (length < 0.002f || length > 0.005f) continue
                edges++
                var gradient = 0f
                for (k in 0 until 4) gradient += abs(weights[a][k] - weights[b][k])
                gradient *= 0.5f
                if (gradient > 0.35f) over++
                worstGradient = maxOf(worstGradient, gradient)
            }
        }
        println(
            "monk skin: maxInfluences=$maxInfluences weightError=$worstWeightError " +
                "gradient share-over-0.35=${overShare(edges, over)} edges=$edges over=$over " +
                "worst=" + "%.2f".format(worstGradient)
        )
        assertTrue("the gradient must be finite", worstGradient.isFinite())
        assertEquals("every 2-5 mm edge must change by at most 0.35 in weight", 0, over)
        assertTrue(
            "the worst edge changes by %.3f, past the 0.35 gate".format(worstGradient),
            worstGradient <= WEIGHT_GRADIENT_GATE
        )
    }

    private fun overShare(edges: Int, over: Int): String =
        if (edges == 0) "n/a" else "%.4f".format(over.toFloat() / edges)

    private companion object {
        /** A bind-pose reading is 0; anything a goniometer would call detectable fails the gate. */
        const val REST_TOLERANCE_DEG = 0.05f

        /** The same allowance the corpus range gate gives a clamped joint, in degrees. */
        const val RANGE_TOLERANCE_DEG = 0.5f

        /** Halved L1 weight change one edge may carry before the skin tears along it. */
        const val WEIGHT_GRADIENT_GATE = 0.35f
    }

    private fun sq(v: Float): Float = v * v

    private fun magnitude(a: Vector3, b: Vector3): Float {
        val dx = a.x - b.x
        val dy = a.y - b.y
        val dz = a.z - b.z
        return sqrt(dx * dx + dy * dy + dz * dz)
    }

    // ------------------------------------------------------------------ GLB reading

    private fun bodyPositions(): List<FloatArray> {
        val glb = Glb(bytes(preset.bodyAssetPath))
        return glb.accessor(glb.bodyPrimitive().getJSONObject("attributes").getInt("POSITION"))
    }

    private class Glb(bytes: ByteArray) {
        val json: JSONObject
        val bin: ByteBuffer

        init {
            val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            buffer.int
            buffer.int
            buffer.int
            var root: JSONObject? = null
            var chunk = ByteBuffer.allocate(0).order(ByteOrder.LITTLE_ENDIAN)
            while (buffer.remaining() >= 8) {
                val length = buffer.int
                val type = buffer.int
                val data = ByteArray(length)
                buffer.get(data)
                when (type) {
                    0x4E4F534A -> root = JSONObject(String(data, Charsets.UTF_8))
                    0x004E4942 -> chunk = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
                }
            }
            json = requireNotNull(root) { "no JSON chunk" }
            bin = chunk
        }

        /** The body primitive, not the ground quad: `JOINTS_0` is what the skin carries. */
        fun bodyPrimitive(): JSONObject {
            val primitives = json.getJSONArray("meshes").getJSONObject(0).getJSONArray("primitives")
            for (i in 0 until primitives.length()) {
                val primitive = primitives.getJSONObject(i)
                if (primitive.getJSONObject("attributes").has("JOINTS_0")) return primitive
            }
            error("no skinned primitive")
        }

        fun accessor(index: Int): List<FloatArray> {
            val accessor = json.getJSONArray("accessors").getJSONObject(index)
            val view = json.getJSONArray("bufferViews").getJSONObject(accessor.getInt("bufferView"))
            val components = when (accessor.getString("type")) {
                "SCALAR" -> 1
                "VEC2" -> 2
                "VEC3" -> 3
                "VEC4" -> 4
                else -> error(accessor.getString("type"))
            }
            val componentType = accessor.getInt("componentType")
            val size = when (componentType) {
                5120, 5121 -> 1
                5122, 5123 -> 2
                5125, 5126 -> 4
                else -> error("component $componentType")
            }
            val stride = if (view.has("byteStride")) view.getInt("byteStride") else size * components
            val start = view.optInt("byteOffset", 0) + accessor.optInt("byteOffset", 0)
            return (0 until accessor.getInt("count")).map { vertex ->
                FloatArray(components) { k ->
                    val at = start + vertex * stride + k * size
                    when (componentType) {
                        5121 -> (bin.get(at).toInt() and 0xFF).toFloat()
                        5123 -> (bin.getShort(at).toInt() and 0xFFFF).toFloat()
                        5125 -> bin.getInt(at).toLong().toFloat()
                        5126 -> bin.getFloat(at)
                        else -> error("component $componentType")
                    }
                }
            }
        }
    }
}
