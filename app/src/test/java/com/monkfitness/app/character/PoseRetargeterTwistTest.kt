package com.monkfitness.app.character

import com.monkfitness.app.animation.Joint
import com.monkfitness.app.animation.JointRotation
import com.monkfitness.app.animation.PoseContext
import com.monkfitness.app.animation.Side
import com.monkfitness.app.animation.SkeletonPipeline
import com.monkfitness.app.animation.SkeletonPose
import com.monkfitness.app.animation.TwistBoneDefinition
import com.monkfitness.app.animation.TwistBoneSpec
import com.monkfitness.app.animation.Vector3
import com.monkfitness.app.poses.PoseRegistry
import com.monkfitness.app.poses.StandingPreviewPose
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Stage 2 twist-helper coupling: bind neutrality, smooth body-twist tracking on the squat, and
 * authored pronation / humeral twist share.
 */
class PoseRetargeterTwistTest {
    private inner class RigFixture(val preset: CharacterPreset) {
        val rig = GltfRig.parse(File("src/main/assets/${preset.bodyAssetPath}").readBytes())
        val def = preset.bindDefinition
        val units = X1Bind.unitsPerMetre(def)
        val pipeline = SkeletonPipeline(def)
        val ret = PoseRetargeter(
            rig, MonkJointResolver.resolve(rig), BoneMap.basis, def,
            meshArmAbductionDegrees = preset.meshArmAbductionDegrees
        )
        val bindPose = X1Bind.bindJoints(def)
        val basis = BoneMap.basis
        val specs: List<TwistBoneSpec> = TwistBoneDefinition.DEFAULT
        val squat = PoseRegistry.getPoseConfig("squat_standard")!!
        val humerusAxis = arrayOf(
            bindAxis(Joint.SHOULDER_A, Joint.ELBOW_A),
            bindAxis(Joint.SHOULDER_P, Joint.ELBOW_P)
        )
        val foreAxis = arrayOf(
            bindAxis(Joint.ELBOW_A, Joint.HAND_A),
            bindAxis(Joint.ELBOW_P, Joint.HAND_P)
        )
        val specAxis: Array<FloatArray> = specs.map { spec ->
            when (spec.axisJoint) {
                Joint.ELBOW_A -> foreAxis[0]
                Joint.ELBOW_P -> foreAxis[1]
                Joint.SHOULDER_A -> humerusAxis[0]
                else -> humerusAxis[1]
            }
        }.toTypedArray()
        val helperNodes = specs.map { rig.nodeByName(it.name)!! }
        val helperParentNodes = specs.map { rig.nodeByName(it.parentName)!! }
        val armNodes = intArrayOf(rig.nodeByName("LeftArm")!!, rig.nodeByName("RightArm")!!)
        val foreNodes = intArrayOf(rig.nodeByName("LeftForeArm")!!, rig.nodeByName("RightForeArm")!!)
        val handNodes = intArrayOf(rig.nodeByName("LeftHand")!!, rig.nodeByName("RightHand")!!)
        val chestNode = rig.nodeByName("Chest")!!
        val standPose: SkeletonPose = pipeline.produceFrame(
            StandingPreviewPose(), PoseContext(progress = 0f, side = Side.RIGHT, definition = def)
        ).pose

        private fun engineDir(from: Joint, to: Joint): FloatArray {
            val a = bindPose.getValue(from)
            val b = bindPose.getValue(to)
            return normalize(floatArrayOf(b.x - a.x, b.y - a.y, b.z - a.z))
        }

        private fun bindAxis(from: Joint, to: Joint): FloatArray =
            rotate(basis.conjugate(), engineDir(from, to))

        fun engineAxis(from: Joint, to: Joint): Vector3 {
            val d = engineDir(from, to)
            return Vector3(d[0], d[1], d[2])
        }

        val engineWristAxis: Array<Vector3> = arrayOf(
            engineAxis(Joint.ELBOW_A, Joint.HAND_A), engineAxis(Joint.ELBOW_P, Joint.HAND_P)
        )
        val engineShoulderAxis: Array<Vector3> = arrayOf(
            engineAxis(Joint.SHOULDER_A, Joint.ELBOW_A), engineAxis(Joint.SHOULDER_P, Joint.ELBOW_P)
        )

        fun bindApose(): SkeletonPose {
            val pose = SkeletonPose().also { it.copyFrom(standPose) }
            val identity = JointRotation(Vector3(0f, 0f, 1f), 0f)
            bindPose.forEach { (joint, p) ->
                pose.setJoint(joint, Vector3(p.x, p.y, p.z))
                pose.setJointRotation(joint, identity)
            }
            return pose
        }

        fun squatPose(p: Float): SkeletonPose =
            pipeline.produceFrame(squat.builder, PoseContext(progress = p, side = Side.RIGHT, definition = def)).pose

        fun sample(pose: SkeletonPose) {
            ret.boneMatrices(pose, units)
        }

        fun helperLocalDeg(): FloatArray = FloatArray(4) { i ->
            val parent = quatAt(ret.worldRotations, helperParentNodes[i])
            val helper = quatAt(ret.worldRotations, helperNodes[i])
            twistDeg(parent.conjugate() * helper, specAxis[i])
        }

        private fun torsoRelative(node: Int): Quat =
            quatAt(ret.worldRotations, chestNode).conjugate() * quatAt(ret.worldRotations, node)

        fun armBodyTwistDeg(side: Int): Float = bodyTwistDeg(torsoRelative(armNodes[side]), humerusAxis[side])
        fun foreBodyTwistDeg(side: Int): Float = bodyTwistDeg(torsoRelative(foreNodes[side]), foreAxis[side])

        /** Replicates PoseRetargeter's axial projection of the authored local rotation (no extra). */
        fun authoredWrappedDeg(specIndex: Int, pose: SkeletonPose): Float {
            val spec = specs[specIndex]
            val axis = specAxis[specIndex]
            val child = quatOf(pose.getJointRotation(spec.drivenJoint))
            val parent = quatOf(pose.getJointRotation(spec.parentJoint))
            val localAsset = basis.conjugate() * (parent.conjugate() * child) * basis
            val d = localAsset.x * axis[0] + localAsset.y * axis[1] + localAsset.z * axis[2]
            val raw = 2f * atan2(d, localAsset.w)
            val wrapped = atan2(sin(raw), cos(raw))
            return Math.toDegrees(wrapped.toDouble()).toFloat()
        }
    }

    private fun quatAt(a: FloatArray, node: Int) =
        Quat(a[node * 4], a[node * 4 + 1], a[node * 4 + 2], a[node * 4 + 3])

    private fun quatOf(r: JointRotation): Quat = Quat.fromAxisAngle(r.axis.x, r.axis.y, r.axis.z, r.angle)

    private fun normalize(v: FloatArray): FloatArray {
        val l = sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2])
        return floatArrayOf(v[0] / l, v[1] / l, v[2] / l)
    }

    private fun rotate(q: Quat, v: FloatArray): FloatArray {
        val m = q.toMatrix3()
        return floatArrayOf(
            m[0] * v[0] + m[3] * v[1] + m[6] * v[2],
            m[1] * v[0] + m[4] * v[1] + m[7] * v[2],
            m[2] * v[0] + m[5] * v[1] + m[8] * v[2]
        )
    }

    /** Signed axial angle of a rotation quaternion about an axis, in degrees. */
    private fun twistDeg(local: Quat, axis: FloatArray): Float {
        var w = local.w
        var x = local.x
        var y = local.y
        var z = local.z
        if (w < 0f) { w = -w; x = -x; y = -y; z = -z }
        val d = x * axis[0] + y * axis[1] + z * axis[2]
        return Math.toDegrees(2.0 * atan2(d.toDouble(), w.toDouble())).toFloat()
    }

    /** Swing-removed body twist of a world rotation about its rest axis, in degrees. */
    private fun bodyTwistDeg(world: Quat, axis: FloatArray): Float {
        val cur = rotate(world, axis)
        val dot = (axis[0] * cur[0] + axis[1] * cur[1] + axis[2] * cur[2]).coerceIn(-1f, 1f)
        val cx = axis[1] * cur[2] - axis[2] * cur[1]
        val cy = axis[2] * cur[0] - axis[0] * cur[2]
        val cz = axis[0] * cur[1] - axis[1] * cur[0]
        val sLen = sqrt(cx * cx + cy * cy + cz * cz)
        if (sLen < 1e-6f) return twistDeg(world, axis)
        val swing = Quat.fromAxisAngle(cx / sLen, cy / sLen, cz / sLen, atan2(sLen, dot))
        return twistDeg(swing.conjugate() * world, axis)
    }

    private fun deg(v: Float): Float = (v * PI / 180.0).toFloat()

    private fun applyAxialTwist(
        pose: SkeletonPose, child: Joint, parent: Joint, axis: Vector3, degrees: Float
    ) {
        val parentQ = quatOf(pose.getJointRotation(parent))
        val childQ = quatOf(pose.getJointRotation(child))
        val local = parentQ.conjugate() * childQ
        val twist = Quat.fromAxisAngle(axis.x, axis.y, axis.z, deg(degrees))
        val world = (parentQ * (twist * local)).normalized()
        val w = world.w
        val angle = 2f * acos(w.coerceIn(-1f, 1f))
        val s = sqrt(maxOf(0f, 1f - w * w))
        val v = if (s < 1e-5f) Vector3(axis.x, axis.y, axis.z) else Vector3(world.x / s, world.y / s, world.z / s)
        pose.setJointRotation(child, JointRotation(v, angle))
    }

    @Test
    fun neutralStanceKeepsAllFourTwistHelpersAtBind() {
        for (preset in listOf(CharacterPreset.MALE_ATHLETIC, CharacterPreset.FEMALE_ATHLETIC)) {
            val f = RigFixture(preset)
            f.sample(f.standPose)
            val locals = f.helperLocalDeg()
            val maxAbs = locals.maxOf { abs(it) }
            println(
                "TWIST-POLISH NEUTRAL preset=${preset.name} locals=${locals.joinToString(",") { String.format("%.4f", it) }} " +
                    "maxAbs=${String.format("%.4f", maxAbs)}"
            )
            assertTrue("$preset neutral stand helper ${locals.toList()} max $maxAbs", maxAbs < 0.01f)
        }
    }

    @Test
    fun bindAposeHoldsAllFourTwistHelpersAtExactZero() {
        for (preset in listOf(CharacterPreset.MALE_ATHLETIC, CharacterPreset.FEMALE_ATHLETIC)) {
            val f = RigFixture(preset)
            val pose = f.bindApose()
            f.sample(pose)
            val locals = f.helperLocalDeg()
            val maxAbs = locals.maxOf { abs(it) }
            println(
                "TWIST-POLISH BIND preset=${preset.name} locals=${locals.joinToString(",") { String.format("%.4f", it) }} " +
                    "maxAbs=${String.format("%.4f", maxAbs)}"
            )
            assertTrue("$preset bind helper ${locals.toList()} max $maxAbs", maxAbs < 0.01f)
        }
    }

    @Test
    fun squatTwistSweepTracksBodyTwistSmoothly() {
        val upperShare = TwistBoneDefinition.SHOULDER_TWIST_SHARE
        val foreShare = TwistBoneDefinition.WRIST_TWIST_SHARE - TwistBoneDefinition.FOREARM_PROXIMAL_SHARE
        val samples = 201
        for (preset in listOf(CharacterPreset.MALE_ATHLETIC, CharacterPreset.FEMALE_ATHLETIC)) {
            val f = RigFixture(preset)
            val helpers = Array(samples) { FloatArray(4) }
            val phiArm = Array(samples) { FloatArray(2) }
            val phiFore = Array(samples) { FloatArray(2) }
            var maxAsym = 0f
            var maxStep = 0f
            var maxStepAt = ""
            var overshootWorst = -1f
            var peakFore = 0f
            var peakForeAt = 0f
            var minPhiArm = 0f
            var maxPhiArm = 0f
            var minPhiFore = 0f
            var maxPhiFore = 0f
            for (k in 0 until samples) {
                val p = k * 0.005f
                val pose = f.squatPose(p)
                f.sample(pose)
                val local = f.helperLocalDeg()
                helpers[k] = local
                for (side in 0..1) {
                    phiArm[k][side] = f.armBodyTwistDeg(side)
                    phiFore[k][side] = f.foreBodyTwistDeg(side)
                }
                maxAsym = maxOf(maxAsym, abs(local[0] + local[1]), abs(local[2] + local[3]))
                if (k > 0) {
                    for (i in 0 until 4) {
                        val d = abs(local[i] - helpers[k - 1][i])
                        if (d > maxStep) {
                            maxStep = d
                            maxStepAt = "helper=$i p=${String.format("%.3f", p)}"
                        }
                    }
                }
                if (p == 0f) {
                    val maxAbs = local.maxOf { abs(it) }
                    assertTrue("$preset p=0 helper ${local.toList()} max $maxAbs", maxAbs < 0.01f)
                }
                for (i in 0 until 4) {
                    val side = i % 2
                    val twist = if (i < 2) phiArm[k][side] else phiFore[k][side]
                    val share = if (i < 2) upperShare else foreShare
                    if (abs(twist) > 0.2f) {
                        val excess = abs(local[i]) - (share * abs(twist) + 0.05f)
                        if (excess > overshootWorst) overshootWorst = excess
                        assertTrue(
                            "$preset p=$p helper=$i local=${local[i]} twist=$twist share=$share overshoots",
                            abs(local[i]) <= share * abs(twist) + 0.05f
                        )
                        assertTrue(
                            "$preset p=$p helper=$i local=${local[i]} twist=$twist sign inverted",
                            local[i] * twist >= -0.05f
                        )
                    }
                }
                for (side in 0..1) {
                    minPhiArm = minOf(minPhiArm, phiArm[k][side]); maxPhiArm = maxOf(maxPhiArm, phiArm[k][side])
                    minPhiFore = minOf(minPhiFore, phiFore[k][side]); maxPhiFore = maxOf(maxPhiFore, phiFore[k][side])
                }
                for (i in 2..3) {
                    if (abs(local[i]) > peakFore) { peakFore = abs(local[i]); peakForeAt = p }
                }
                if (k in listOf(0, 8, 100, 150, 200)) {
                    println(
                        "TWIST-POLISH SQUAT preset=${preset.name} p=${String.format("%.2f", p)} " +
                            "phiArmL=${String.format("%.3f", phiArm[k][0])} phiForeL=${String.format("%.3f", phiFore[k][0])} " +
                            "UP_L=${String.format("%.3f", local[0])} UP_R=${String.format("%.3f", local[1])} " +
                            "FA_L=${String.format("%.3f", local[2])} FA_R=${String.format("%.3f", local[3])}"
                    )
                }
            }
            assertTrue("$preset mirror asymmetry $maxAsym", maxAsym < 0.05f)
            assertTrue("$preset max step $maxStep at $maxStepAt", maxStep < 2.0f)
            assertTrue("$preset p=1 upper helper ${helpers[samples - 1][0]}", abs(helpers[samples - 1][0]) < 0.05f)
            assertTrue("$preset p=1 upper helper R ${helpers[samples - 1][1]}", abs(helpers[samples - 1][1]) < 0.05f)
            assertTrue("$preset forearm peak $peakFore", peakFore > 2.0f)
            println(
                "TWIST-POLISH SQUAT-SUMMARY preset=${preset.name} p1UpperL=${String.format("%.3f", helpers[samples - 1][0])} " +
                    "p1UpperR=${String.format("%.3f", helpers[samples - 1][1])} " +
                    "p1ForeL=${String.format("%.3f", helpers[samples - 1][2])} p1ForeR=${String.format("%.3f", helpers[samples - 1][3])} " +
                    "peakFore=${String.format("%.3f", peakFore)}@p=${String.format("%.3f", peakForeAt)} " +
                    "maxAsym=${String.format("%.4f", maxAsym)} maxStep=${String.format("%.3f", maxStep)}@$maxStepAt " +
                    "overshootExcess=${String.format("%.4f", overshootWorst)} " +
                    "phiArm=[${String.format("%.3f", minPhiArm)},${String.format("%.3f", maxPhiArm)}] " +
                    "phiFore=[${String.format("%.3f", minPhiFore)},${String.format("%.3f", maxPhiFore)}]"
            )
        }
    }

    private class SweepSample(
        val angle: Float, val helperLocal: Float, val helperWorld: Float,
        val foreWorld: Float, val handWorld: Float
    )

    @Test
    fun forearmPronationSweepTracksAuthoredPrimaryShare() {
        val foreLocalShare = TwistBoneDefinition.WRIST_TWIST_SHARE - TwistBoneDefinition.FOREARM_PROXIMAL_SHARE
        val foreWorldShare = TwistBoneDefinition.WRIST_TWIST_SHARE
        for (preset in listOf(CharacterPreset.MALE_ATHLETIC, CharacterPreset.FEMALE_ATHLETIC)) {
            val f = RigFixture(preset)
            f.sample(f.standPose)
            val baseHelper = quatAt(f.ret.worldRotations, f.helperNodes[2])
            val baseFore = quatAt(f.ret.worldRotations, f.foreNodes[0])
            val baseHand = quatAt(f.ret.worldRotations, f.handNodes[0])
            val wristAxis = f.engineWristAxis[0]
            val samples = mutableListOf<SweepSample>()
            var maxLocalErr = 0f
            var maxWorldErr = 0f
            var maxForeErr = 0f
            var maxHandErr = 0f
            var maxStepNormalLocal = 0f
            var maxStepNormalWorld = 0f
            var maxCrossLocal = 0f
            var maxCrossWorld = 0f
            var prev: SweepSample? = null
            for (a in -90..90 step 5) {
                val angle = a.toFloat()
                val pose = copyOfPose(f.standPose)
                applyAxialTwist(pose, Joint.HAND_A, Joint.ELBOW_A, wristAxis, angle)
                f.sample(pose)
                val parent = quatAt(f.ret.worldRotations, f.helperParentNodes[2])
                val helper = quatAt(f.ret.worldRotations, f.helperNodes[2])
                val fore = quatAt(f.ret.worldRotations, f.foreNodes[0])
                val hand = quatAt(f.ret.worldRotations, f.handNodes[0])
                val local = twistDeg(parent.conjugate() * helper, f.foreAxis[0])
                val helperWorld = twistDeg(baseHelper.conjugate() * helper, f.foreAxis[0])
                val foreWorld = twistDeg(baseFore.conjugate() * fore, f.foreAxis[0])
                val handWorld = twistDeg(baseHand.conjugate() * hand, f.foreAxis[0])
                val s = SweepSample(angle, local, helperWorld, foreWorld, handWorld)
                samples += s
                if (abs(angle) >= 10f) {
                    val expectedLocal = foreLocalShare * angle
                    val expectedWorld = foreWorldShare * angle
                    maxLocalErr = maxOf(maxLocalErr, abs(local - expectedLocal))
                    maxWorldErr = maxOf(maxWorldErr, abs(helperWorld - expectedWorld))
                    maxForeErr = maxOf(maxForeErr, abs(foreWorld - expectedLocal))
                    maxHandErr = maxOf(maxHandErr, abs(handWorld - expectedWorld))
                    assertTrue(
                        "$preset pronation=$angle helperLocal=$local expected=$expectedLocal",
                        abs(local - expectedLocal) < 0.25f
                    )
                    assertTrue(
                        "$preset pronation=$angle helperWorld=$helperWorld expected=$expectedWorld",
                        abs(helperWorld - expectedWorld) < 0.5f
                    )
                    assertTrue(
                        "$preset pronation=$angle handWorld=$handWorld expected=$expectedWorld",
                        abs(handWorld - expectedWorld) < 0.5f
                    )
                    assertTrue(
                        "$preset pronation=$angle foreWorld=$foreWorld expected=$expectedLocal",
                        abs(foreWorld - expectedLocal) < 0.5f
                    )
                    assertTrue("$preset pronation=$angle sign flip local=$local", local * angle > 0f)
                    assertTrue("$preset pronation=$angle sign flip world=$helperWorld", helperWorld * angle > 0f)
                } else {
                    assertTrue("$preset gated pronation=$angle local=$local", abs(local) < 0.01f)
                    assertTrue("$preset gated pronation=$angle helperWorld=$helperWorld", abs(helperWorld) < 0.01f)
                    assertTrue("$preset gated pronation=$angle foreWorld=$foreWorld", abs(foreWorld) < 0.01f)
                    assertTrue("$preset gated pronation=$angle handWorld=$handWorld", abs(handWorld) < 0.01f)
                }
                val p = prev
                if (p != null) {
                    val dLocal = abs(local - p.helperLocal)
                    val dWorld = abs(helperWorld - p.helperWorld)
                    val bothOutsideGate = abs(p.angle) >= 10f && abs(angle) >= 10f && p.angle * angle > 0f
                    if (bothOutsideGate) {
                        maxStepNormalLocal = maxOf(maxStepNormalLocal, dLocal)
                        maxStepNormalWorld = maxOf(maxStepNormalWorld, dWorld)
                    } else if (abs(p.angle) == 10f || abs(angle) == 10f) {
                        if (abs(dLocal) > 0.5f || abs(dWorld) > 0.5f) {
                            maxCrossLocal = maxOf(maxCrossLocal, dLocal)
                            maxCrossWorld = maxOf(maxCrossWorld, dWorld)
                        }
                    }
                }
                prev = s
            }
            assertTrue("$preset pronation step local $maxStepNormalLocal", abs(maxStepNormalLocal - 5f * foreLocalShare) < 0.1f)
            assertTrue("$preset pronation step world $maxStepNormalWorld", abs(maxStepNormalWorld - 5f * foreWorldShare) < 0.2f)
            val s90 = samples.last { it.angle == 90f }
            println(
                "TWIST-POLISH PRONATION preset=${preset.name} at90 helperLocal=${String.format("%.3f", s90.helperLocal)} " +
                    "helperWorld=${String.format("%.3f", s90.helperWorld)} foreWorld=${String.format("%.3f", s90.foreWorld)} " +
                    "handWorld=${String.format("%.3f", s90.handWorld)} " +
                    "maxLocalErr=${String.format("%.4f", maxLocalErr)} maxWorldErr=${String.format("%.4f", maxWorldErr)} " +
                    "maxForeErr=${String.format("%.4f", maxForeErr)} maxHandErr=${String.format("%.4f", maxHandErr)} " +
                    "stepLocal=${String.format("%.3f", maxStepNormalLocal)} stepWorld=${String.format("%.3f", maxStepNormalWorld)} " +
                    "gateCrossLocal=${String.format("%.3f", maxCrossLocal)} gateCrossWorld=${String.format("%.3f", maxCrossWorld)}"
            )
        }
    }

    @Test
    fun humeralTwistSweepTracksAuthoredPrimaryShare() {
        val share = TwistBoneDefinition.SHOULDER_TWIST_SHARE
        for (preset in listOf(CharacterPreset.MALE_ATHLETIC, CharacterPreset.FEMALE_ATHLETIC)) {
            val f = RigFixture(preset)
            f.sample(f.standPose)
            val baseHelpers = intArrayOf(0, 1).map { quatAt(f.ret.worldRotations, f.helperNodes[it]) }
            val shoulderAxisEngine = f.engineShoulderAxis
            var maxLocalErr = 0f
            var maxWorldErr = 0f
            var maxWrappedErr = 0f
            var maxStepLocal = 0f
            var maxStepWorld = 0f
            var maxRoll = 0f
            var prevLocal = FloatArray(2)
            var prevWorld = FloatArray(2)
            var hasPrev = false
            for (a in -60..60 step 5) {
                val angle = a.toFloat()
                val pose = copyOfPose(f.standPose)
                applyAxialTwist(pose, Joint.SHOULDER_A, Joint.SCAPULA_A, shoulderAxisEngine[0], angle)
                applyAxialTwist(pose, Joint.SHOULDER_P, Joint.SCAPULA_P, shoulderAxisEngine[1], angle)
                f.sample(pose)
                val locals = f.helperLocalDeg()
                val world = FloatArray(2) { i ->
                    val helper = quatAt(f.ret.worldRotations, f.helperNodes[i])
                    twistDeg(baseHelpers[i].conjugate() * helper, f.humerusAxis[i])
                }
                maxRoll = maxOf(maxRoll, abs(f.armBodyTwistDeg(0)), abs(f.armBodyTwistDeg(1)))
                for (side in 0..1) {
                    val wrapped = f.authoredWrappedDeg(side, pose)
                    maxWrappedErr = maxOf(maxWrappedErr, abs(wrapped - angle))
                    val expected = share * angle
                    maxLocalErr = maxOf(maxLocalErr, abs(locals[side] - expected))
                    maxWorldErr = maxOf(maxWorldErr, abs(world[side] - expected))
                    assertTrue(
                        "$preset humeral=$angle side=$side local=${locals[side]} expected=$expected wrapped=$wrapped",
                        abs(locals[side] - expected) < 0.5f
                    )
                    assertTrue(
                        "$preset humeral=$angle side=$side world=${world[side]} expected=$expected",
                        abs(world[side] - expected) < 0.5f
                    )
                    assertTrue(
                        "$preset humeral=$angle side=$side wrapped=$wrapped authored mismatch",
                        abs(locals[side] - share * wrapped) < 0.1f
                    )
                    if (a != 0) {
                        assertTrue("$preset humeral=$angle side=$side sign flip", locals[side] * angle > 0f)
                    } else {
                        assertTrue("$preset humeral=0 side=$side local=${locals[side]}", abs(locals[side]) < 0.01f)
                    }
                    if (hasPrev) {
                        maxStepLocal = maxOf(maxStepLocal, abs(locals[side] - prevLocal[side]))
                        maxStepWorld = maxOf(maxStepWorld, abs(world[side] - prevWorld[side]))
                    }
                }
                prevLocal = locals; prevWorld = world; hasPrev = true
                if (a == 0 || a == 60) {
                    println(
                        "TWIST-POLISH HUMERAL preset=${preset.name} angle=$a " +
                            "UP_L=${String.format("%.3f", locals[0])} UP_R=${String.format("%.3f", locals[1])} " +
                            "UPw_L=${String.format("%.3f", world[0])} UPw_R=${String.format("%.3f", world[1])} " +
                            "wrappedL=${String.format("%.3f", f.authoredWrappedDeg(0, pose))}"
                    )
                }
            }
            assertTrue("$preset humeral step local $maxStepLocal", abs(maxStepLocal - 5f * share) < 0.15f)
            assertTrue("$preset humeral step world $maxStepWorld", abs(maxStepWorld - 5f * share) < 0.15f)
            assertTrue("$preset humeral roll stayed zero $maxRoll", maxRoll < 0.01f)
            println(
                "TWIST-POLISH HUMERAL-SUMMARY preset=${preset.name} maxLocalErr=${String.format("%.4f", maxLocalErr)} " +
                    "maxWorldErr=${String.format("%.4f", maxWorldErr)} maxWrappedErr=${String.format("%.4f", maxWrappedErr)} " +
                    "stepLocal=${String.format("%.3f", maxStepLocal)} stepWorld=${String.format("%.3f", maxStepWorld)} " +
                    "maxRoll=${String.format("%.4f", maxRoll)}"
            )
        }
    }
}

private fun copyOfPose(src: SkeletonPose): SkeletonPose =
    SkeletonPose().also { it.copyFrom(src) }
