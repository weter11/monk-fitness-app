package com.monkfitness.app.character

import com.monkfitness.app.animation.Joint
import com.monkfitness.app.animation.JointRotation
import com.monkfitness.app.animation.SkeletonPose
import com.monkfitness.app.animation.TwistBoneDefinition
import com.monkfitness.app.animation.Vector3
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.sqrt

/**
 * The only rows that can see the basis: a rigid engine motion must move every bone as one rigid
 * transform, and the two pinned transport cases must reproduce the declared correction.
 */
class PoseRetargeterBasisTest {

    private val rig = RetargetFixtures.assetRig()
    private val boneByJoint = RetargetFixtures.boneByJoint(rig)

    @Test
    fun aRigidEngineMotionMovesEveryBoneAsOneRigidTransform() {
        val rotation = RetargetFixtures.axisAngle(Vector3(1f, 0f, 0f), 90f)
        val translation = Vector3(100f, 0f, 0f)
        val pivot = RetargetFixtures.bind.getValue(Joint.PELVIS)
        val pose = RetargetFixtures.rigidPose(rotation, translation, pivot)
        val expected = RetargetFixtures.expectedRigidAsset(rig, rotation, translation)

        val matrices = RetargetFixtures.retargeter(rig).boneMatrices(pose, RetargetFixtures.unitsPerMetre)
        var worst = 0f
        for (index in 0 until matrices.size / 16) {
            worst = maxOf(
                worst,
                RetargetFixtures.worstMatrixDelta(
                    matrices.copyOfRange(index * 16, index * 16 + 16),
                    expected
                )
            )
        }
        assertTrue("every bone must equal the one rigid asset transform (worst $worst)", worst < 2e-4f)

        val identityBasis = PoseRetargeter(rig, boneByJoint, Quat.IDENTITY, RetargetFixtures.definition)
            .boneMatrices(pose, RetargetFixtures.unitsPerMetre)
        var worstIdentity = 0f
        for (index in 0 until identityBasis.size / 16) {
            worstIdentity = maxOf(
                worstIdentity,
                RetargetFixtures.worstMatrixDelta(
                    identityBasis.copyOfRange(index * 16, index * 16 + 16),
                    expected
                )
            )
        }
        assertTrue("dropping the basis must change the frame (worst $worstIdentity)", worstIdentity > 1e-2f)
    }

    @Test
    fun aTransportedBindDirectionNeedsNoCorrection() {
        val parent = RetargetFixtures.axisAngle(Vector3(0f, 0f, 1f), 90f)
        val rig = chain()
        val pose = poseFor(rig, parent, published = Vector3(0f, 1f, 0f))
        val matrices = RetargetFixtures.retargeter(rig).boneMatrices(pose, RetargetFixtures.unitsPerMetre)

        val scapula = RetargetFixtures.boneMatrix(matrices, rig, Joint.SCAPULA_A, BONES)
        val world = RetargetFixtures.worldRotation(scapula)
        val correction = BoneMap.basis * world * parent.conjugate() * BoneMap.basis.conjugate()

        assertEquals("the transported direction already equals the published one", 0f, RetargetFixtures.angleDegrees(correction), 1e-2f)
        val direction = RetargetFixtures.direction(scapula)
        assertEquals("the frame must land on the published direction", 0f, RetargetFixtures.angleBetween(direction, Vector3(0f, 1f, 0f)), 1e-2f)
    }

    @Test
    fun aNonCommutingParentSwingReproducesTheDeclaredCorrection() {
        val parent = RetargetFixtures.axisAngle(Vector3(0f, 0f, 1f), 45f)
        val rig = chain()
        val published = normalize(Vector3(0.3f, 0.9f, 0.3f))
        val pose = poseFor(rig, parent, published)
        val matrices = RetargetFixtures.retargeter(rig).boneMatrices(pose, RetargetFixtures.unitsPerMetre)

        val scapula = RetargetFixtures.boneMatrix(matrices, rig, Joint.SCAPULA_A, BONES)
        val world = RetargetFixtures.worldRotation(scapula)
        val correction = BoneMap.basis * world * parent.conjugate() * BoneMap.basis.conjugate()

        assertEquals("declared correction angle", 64.7606f, RetargetFixtures.angleDegrees(correction), 0.02f)
        val axis = RetargetFixtures.axisOf(correction)
        val expectedAxis = normalize(Vector3(0.94280904f, -0.23570226f, -0.23570226f))
        assertEquals("declared correction axis", 1f, axis.x * expectedAxis.x + axis.y * expectedAxis.y + axis.z * expectedAxis.z, 1e-3f)

        val targetAsset = rotate(BoneMap.basis.conjugate(), published)
        val assetCorrection = BoneMap.basis.conjugate() * correction * BoneMap.basis
        val untransportedEngine = shortest(Vector3(0f, 0f, -1f), published)
        val untransported = BoneMap.basis.conjugate() * untransportedEngine * BoneMap.basis
        val bindDirection = Vector3(1f, 0f, 0f)

        assertEquals("correct composition", 0f, miss(assetCorrection * parent, bindDirection, targetAsset), 1e-2f)
        assertEquals("reversed order P·D", 3.4211f, miss(parent * assetCorrection, bindDirection, targetAsset), 0.01f)
        assertEquals("untransported correction, reversed order", 42.7997f, miss(parent * untransported, bindDirection, targetAsset), 0.02f)
        assertEquals("untransported correction, composed D·P", 45f, miss(untransported * parent, bindDirection, targetAsset), 0.02f)
        assertEquals("dropped conjugation", 86.3181f, miss(correction * parent, bindDirection, targetAsset), 0.02f)
    }

    @Test
    fun aRigidWholeBodyRotationLeavesTwistHelpersUnchanged() {
        val preset = CharacterPreset.MALE_ATHLETIC
        val athleticRig = GltfRig.parse(File("src/main/assets/${preset.bodyAssetPath}").readBytes())
        val definition = preset.bindDefinition
        val units = X1Bind.unitsPerMetre(definition)
        val retargeter = PoseRetargeter(
            athleticRig, MonkJointResolver.resolve(athleticRig), BoneMap.basis, definition,
            meshArmAbductionDegrees = preset.meshArmAbductionDegrees
        )
        val specs = TwistBoneDefinition.DEFAULT
        val helperNodes = specs.map { athleticRig.nodeByName(it.name)!! }
        val parentNodes = specs.map { athleticRig.nodeByName(it.parentName)!! }
        val basePose = RetargetFixtures.publishedPose("squat_standard", 0.5f, definition)
        retargeter.boneMatrices(basePose, units)
        val baseLocals = helperLocals(retargeter, parentNodes, helperNodes)
        val maxBase = baseLocals.maxOf { RetargetFixtures.angleDegrees(it) }
        assertTrue("base squat must exercise twist helpers (max $maxBase)", maxBase > 0.5f)

        val rotations = listOf(
            "pitch 90" to RetargetFixtures.axisAngle(Vector3(0f, 0f, 1f), 90f),
            "yaw 90" to RetargetFixtures.axisAngle(Vector3(0f, 1f, 0f), 90f),
            "yaw 180" to RetargetFixtures.axisAngle(Vector3(0f, 1f, 0f), 180f)
        )
        val pivot = RetargetFixtures.bind.getValue(Joint.PELVIS)
        for ((label, rotation) in rotations) {
            val moved = rigidTransform(basePose, rotation, pivot)
            retargeter.boneMatrices(moved, units)
            val locals = helperLocals(retargeter, parentNodes, helperNodes)
            for (i in specs.indices) {
                val delta = (baseLocals[i].conjugate() * locals[i]).normalized()
                val degrees = RetargetFixtures.angleDegrees(delta)
                assertTrue("$label moved ${specs[i].name} by $degrees deg", degrees < 0.05f)
            }
        }
    }

    private fun helperLocals(
        retargeter: PoseRetargeter,
        parentNodes: List<Int>,
        helperNodes: List<Int>
    ): List<Quat> = parentNodes.indices.map { i ->
        quatAt(retargeter.worldRotations, parentNodes[i]).conjugate() *
            quatAt(retargeter.worldRotations, helperNodes[i])
    }

    private fun quatAt(array: FloatArray, node: Int): Quat =
        Quat(array[node * 4], array[node * 4 + 1], array[node * 4 + 2], array[node * 4 + 3])

    private fun rigidTransform(pose: SkeletonPose, rotation: Quat, pivot: Vector3): SkeletonPose {
        val result = SkeletonPose().also { it.copyFrom(pose) }
        for (joint in Joint.entries) {
            val position = pose.getJoint(joint)
            val relative = Vector3(position.x - pivot.x, position.y - pivot.y, position.z - pivot.z)
            val rotated = RetargetFixtures.rotate(rotation, relative)
            result.setJoint(joint, Vector3(rotated.x + pivot.x, rotated.y + pivot.y, rotated.z + pivot.z))
            val old = pose.getJointRotation(joint)
            val oldQuat = Quat.fromAxisAngle(old.axis.x, old.axis.y, old.axis.z, old.angle)
            result.setJointRotation(joint, jointRotation(rotation * oldQuat))
        }
        return result
    }

    private fun jointRotation(q: Quat): JointRotation {
        var w = q.w
        var x = q.x
        var y = q.y
        var z = q.z
        if (w < 0f) { w = -w; x = -x; y = -y; z = -z }
        val normalized = Quat(x, y, z, w).normalized()
        val angle = 2f * acos(normalized.w.coerceIn(-1f, 1f))
        val s = sqrt((1f - normalized.w * normalized.w).coerceAtLeast(0f))
        val axis = if (s < 1e-5f) Vector3(1f, 0f, 0f)
            else Vector3(normalized.x / s, normalized.y / s, normalized.z / s)
        return JointRotation(axis, angle)
    }

    private fun chain(): GltfRig = RetargetFixtures.chainRig(
        names = listOf("Hips", "Chest", "Neck", "LeftShoulder", "LeftScapula"),
        parents = listOf(-1, 0, 1, 1, 3),
        translations = listOf(
            Vector3(0f, 0.95f, 0f),
            Vector3(0f, 0.56f, 0f),
            Vector3(0f, 0.06f, 0f),
            Vector3(0f, 0f, 0f),
            Vector3(0.1f, 0f, 0f)
        )
    )

    private fun poseFor(rig: GltfRig, parentAsset: Quat, published: Vector3): com.monkfitness.app.animation.SkeletonPose {
        val chest = RetargetFixtures.bind.getValue(Joint.CHEST)
        val neckDirection = rotate(BoneMap.basis, rotate(parentAsset, Vector3(0f, 1f, 0f)))
        val scapula = chest
        val shoulder = Vector3(
            scapula.x + published.x * 46f,
            scapula.y + published.y * 46f,
            scapula.z + published.z * 46f
        )
        return RetargetFixtures.pose(
            mapOf(
                Joint.CHEST to chest,
                Joint.NECK_END to Vector3(chest.x + neckDirection.x * 120f, chest.y + neckDirection.y * 120f, chest.z + neckDirection.z * 120f),
                Joint.CLAVICLE_A to scapula,
                Joint.SCAPULA_A to scapula,
                Joint.SHOULDER_A to shoulder
            )
        )
    }

    private fun miss(rotation: Quat, direction: Vector3, target: Vector3): Float =
        RetargetFixtures.angleBetween(RetargetFixtures.rotate(rotation, direction), target)

    private fun shortest(from: Vector3, to: Vector3): Quat {
        val a = normalize(from)
        val b = normalize(to)
        val dot = (a.x * b.x + a.y * b.y + a.z * b.z).coerceIn(-1f, 1f)
        if (dot > 1f - 1e-6f) return Quat.IDENTITY
        val axis = cross(a, b)
        return Quat(axis.x, axis.y, axis.z, 1f + dot).normalized()
    }

    private fun normalize(v: Vector3): Vector3 {
        val length = sqrt(v.x * v.x + v.y * v.y + v.z * v.z)
        return Vector3(v.x / length, v.y / length, v.z / length)
    }

    private fun cross(a: Vector3, b: Vector3): Vector3 = Vector3(
        a.y * b.z - a.z * b.y,
        a.z * b.x - a.x * b.z,
        a.x * b.y - a.y * b.x
    )

    private fun rotate(q: Quat, v: Vector3): Vector3 = RetargetFixtures.rotate(q, v)

    private companion object {
        val BONES = mapOf(
            Joint.PELVIS to 0,
            Joint.CHEST to 1,
            Joint.NECK_END to 2,
            Joint.CLAVICLE_A to 3,
            Joint.SCAPULA_A to 4
        )
    }
}
