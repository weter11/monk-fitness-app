package com.monkfitness.app.character

import com.monkfitness.app.animation.Joint
import com.monkfitness.app.animation.SkeletonDefinition
import com.monkfitness.app.animation.SkeletonPose
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Position-driven retarget: a bone's world rotation is the correction that turns its parent-carried
 * bind direction onto the published segment, so only positions and the asset basis decide the frame.
 */
class PoseRetargeter(
    private val rig: GltfRig,
    private val boneByJoint: Map<Joint, Int>,
    private val basis: Quat,
    private val definition: SkeletonDefinition = SkeletonDefinition.DEFAULT_ADULT,
    private val biomechanics: BiomechanicsSolver? = null,
    /**
     * Abduction of the arms in the asset's mesh bind, degrees from straight down. Defaults to the
     * definition's bind abduction (no correction); an arms-down mesh states 0.
     */
    meshArmAbductionDegrees: Float = definition.armAbductionDegrees
) {
    /**
     * Secondary motion for the rig's spring chains, or null when it declares none. Installed by the
     * session after a load and driven from [boneMatrices], one branch per frame when absent.
     */
    var springs: SpringBoneSolver? = null

    /**
     * Capsule source for the springs when no biomechanics pass is running.
     *
     * A session with the muscle layer hidden never builds a [BiomechanicsSolver], and the garment
     * would then swing through the thighs: this is the preset's own capsule set, written from the
     * frame that was just walked.
     */
    var springCapsules: SpringCapsules? = null

    private val noCapsules = FloatArray(0)

    private val jointByNode: Map<Int, Joint> =
        boneByJoint.entries.associate { (joint, node) -> node to joint }
    private val restWorldRotations: Array<Quat> = rig.restWorldRotations()
    private val restWorldPositions: Array<FloatArray> = rig.restWorldTranslations()
    private val bindPose = X1Bind.bindJoints(definition)
    private val segments: Map<Joint, Pair<Joint, Joint>> = boneSegments()
    private val bindDirections: Map<Joint, FloatArray> = bindDirections()
    private val pelvisNode: Int? = boneByJoint[Joint.PELVIS]
    private val restPelvisY: Float = bindPose.getValue(Joint.PELVIS).y

    // Skinning correction per skin joint, or null when mesh and node binds agree. A mesh that
    // binds arms-down under A-pose nodes is the node bind rigidly rotated about the shoulder
    // pivot, so each arm-chain bone's bind offset first rotates from the mesh stance onto the
    // node stance and shifts by the distance between the two bind pivots; the walked rotation
    // (tuned to the node bind) then aims it down the published segment.
    private val bindCorrections: Array<FloatArray>? = armBindCorrections(meshArmAbductionDegrees)

    private fun armBindCorrections(meshArmAbductionDegrees: Float): Array<FloatArray>? {
        val deltaDegrees = definition.armAbductionDegrees - meshArmAbductionDegrees
        if (abs(deltaDegrees) < 1e-4f) return null
        val corrected = Array(rig.jointNodes.size) { Mat4.identity() }
        val skinIndexByNode = HashMap<Int, Int>()
        rig.jointNodes.forEachIndexed { skinIndex, node -> skinIndexByNode[node] = skinIndex }
        val unitScale = floatArrayOf(1f, 1f, 1f)
        val origin = FloatArray(3)
        for ((side, sign) in listOf(Joint.SHOULDER_A to 1f, Joint.SHOULDER_P to -1f)) {
            val root = boneByJoint[side] ?: continue
            val rootPos = restWorldPositions[root]
            val quat = Quat.fromAxisAngle(
                0f, 0f, sign,
                Math.toRadians(deltaDegrees.toDouble()).toFloat()
            )
            val inverseQuat = quat.conjugate()
            val stack = ArrayDeque(listOf(root))
            while (stack.isNotEmpty()) {
                val node = stack.removeLast()
                skinIndexByNode[node]?.let { skinIndex ->
                    val offset = floatArrayOf(
                        restWorldPositions[node][0] - rootPos[0],
                        restWorldPositions[node][1] - rootPos[1],
                        restWorldPositions[node][2] - rootPos[2]
                    )
                    // The same pivot in the mesh bind: the node offset rotated back about the
                    // shoulder, so the correction carries a vertex from mesh offset to the
                    // offset the walked rotation expects.
                    val meshOffset = rotate(inverseQuat, offset)
                    val pivotShift = rotate(
                        quat,
                        floatArrayOf(
                            offset[0] - meshOffset[0],
                            offset[1] - meshOffset[1],
                            offset[2] - meshOffset[2]
                        )
                    )
                    val correction = Mat4.compose(origin, quat, unitScale)
                    correction[12] = pivotShift[0]
                    correction[13] = pivotShift[1]
                    correction[14] = pivotShift[2]
                    corrected[skinIndex] = correction
                }
                rig.nodes[node].children.forEach { stack.addLast(it) }
            }
        }
        return corrected
    }

    // Reused across frames: the render path calls this once per frame and never re-enters it.
    /** Per-node world rotation of the frame last walked, `[x, y, z, w]` per node. */
    internal val worldRotations = FloatArray(rig.nodes.size * 4).also { q ->
        for (i in 0 until rig.nodes.size) q[i * 4 + 3] = 1f
    }

    /** Per-node world position of the frame last walked, in the asset's own metres. */
    internal val worldPositions = Array(rig.nodes.size) { FloatArray(3) }

    val mappedJointCount: Int get() = boneByJoint.size
    val unmappedJointCount: Int get() = Joint.entries.size - boneByJoint.size

    /** Bone matrices in skin order, ready for `RenderableManager.setBonesAsMatrices`. */
    fun boneMatrices(
        pose: SkeletonPose,
        unitsPerMetre: Float,
        meshWorld: FloatArray = Mat4.identity(),
        out: FloatArray? = null
    ): FloatArray {
        require(unitsPerMetre > 0f) { "unitsPerMetre must be positive, was $unitsPerMetre" }
        // Rest offsets already live in asset units; only the published root displacement crosses from
        // engine units, and it is divided by the scale the rig was generated at.
        val jointCount = rig.jointNodes.size
        val result = out ?: FloatArray(jointCount * 16)
        require(result.size >= jointCount * 16) { "out must hold ${jointCount * 16} floats" }

        val root = pelvisNode ?: rig.sceneRoots.firstOrNull()
        if (root != null) walk(root, Quat.IDENTITY, FloatArray(3), pose, unitsPerMetre)
        // Range limits, self-collision and floor contact run on the walked frame, before the palette
        // is assembled, so the skin is drawn from the corrected skeleton rather than the raw aim.
        biomechanics?.solve(worldRotations, worldPositions)
        // Secondary motion runs on the frame the body was just drawn in, so a chain is pushed out of
        // the capsules the pose actually produced rather than out of the bind stance.
        springs?.advance(
            System.nanoTime(), worldRotations, worldPositions,
            biomechanics?.springCapsuleSegments
                ?: springCapsules?.write(worldRotations, worldPositions)
                ?: noCapsules
        )

        val inverseMesh = Mat4.inverse(meshWorld)
        val unitScale = floatArrayOf(1f, 1f, 1f)
        for (k in 0 until jointCount) {
            val node = rig.jointNodes[k]
            val jointWorld = Mat4.compose(worldPositions[node], worldRotations, node * 4, unitScale)
            // The correction sits between the walked world and the inverse bind, so it rotates
            // only the bind offset: joint positions above already follow the published segment.
            val corrected = if (bindCorrections == null) jointWorld
                else Mat4.multiply(jointWorld, bindCorrections[k])
            val skinned = Mat4.multiply(corrected, rig.inverseBinds[k])
            val bone = Mat4.multiply(inverseMesh, skinned)
            bone.copyInto(result, k * 16)
        }
        return result
    }

    private fun walk(
        index: Int,
        parentRotation: Quat,
        parentPosition: FloatArray,
        pose: SkeletonPose,
        unitsPerMetre: Float
    ) {
        val node = rig.nodes[index]
        val joint = jointByNode[index]
        val position = worldPositions[index]
        val world: Quat

        if (joint == Joint.PELVIS) {
            val rotation = pose.getJointRotation(joint)
            val rootDelta = Quat.fromAxisAngle(
                rotation.axis.x, rotation.axis.y, rotation.axis.z, rotation.angle
            )
            world = basis.conjugate() * rootDelta * basis * restWorldRotations[index]
            position[0] = restWorldPositions[index][0]
            position[1] = restWorldPositions[index][1]
            position[2] = restWorldPositions[index][2]
            val pelvis = pose.getJoint(joint)
            val delta = rotate(
                basis.conjugate(),
                floatArrayOf(pelvis.x, pelvis.y - restPelvisY, pelvis.z)
            )
            position[0] += delta[0] / unitsPerMetre
            position[1] += delta[1] / unitsPerMetre
            position[2] += delta[2] / unitsPerMetre
        } else {
            val parent = node.parent
            val offset = if (parent >= 0) {
                floatArrayOf(
                    restWorldPositions[index][0] - restWorldPositions[parent][0],
                    restWorldPositions[index][1] - restWorldPositions[parent][1],
                    restWorldPositions[index][2] - restWorldPositions[parent][2]
                )
            } else {
                restWorldPositions[index].copyOf()
            }
            val rotated = rotate(parentRotation, offset)
            position[0] = parentPosition[0] + rotated[0]
            position[1] = parentPosition[1] + rotated[1]
            position[2] = parentPosition[2] + rotated[2]

            val segment = if (joint != null) segments[joint] else null
            world = if (joint == null || segment == null) {
                parentRotation
            } else {
                val bindDirection = bindDirections.getValue(joint)
                if (length(bindDirection) < 1e-6f) {
                    // A coincident child has no direction of its own; it rides the parent's frame.
                    parentRotation
                } else {
                    val transported = rotate(basis, rotate(parentRotation, bindDirection))
                    val from = pose.getJoint(segment.first)
                    val to = pose.getJoint(segment.second)
                    val published = normalize(
                        floatArrayOf(to.x - from.x, to.y - from.y, to.z - from.z)
                    )
                    val correction = if (published == null) {
                        Quat.IDENTITY
                    } else {
                        shortestRotation(transported, published)
                    }
                    basis.conjugate() * correction * basis * parentRotation
                }
            }
        }

        worldRotations[index * 4] = world.x
        worldRotations[index * 4 + 1] = world.y
        worldRotations[index * 4 + 2] = world.z
        worldRotations[index * 4 + 3] = world.w
        node.children.forEach { child -> walk(child, world, position, pose, unitsPerMetre) }
    }

    private fun boneSegments(): Map<Joint, Pair<Joint, Joint>> = buildMap {
        put(Joint.LUMBAR, Joint.LUMBAR to Joint.CHEST)
        put(Joint.CHEST, Joint.CHEST to Joint.NECK_END)
        put(Joint.NECK_END, Joint.NECK_END to Joint.HEAD_POS)
        // The head has no published successor, so it shares its parent's segment and stays rigid.
        put(Joint.HEAD_POS, Joint.NECK_END to Joint.HEAD_POS)

        for (side in SIDES) {
            put(side.clavicle, side.clavicle to side.scapula)
            put(side.scapula, side.scapula to side.shoulder)
            put(side.shoulder, side.shoulder to side.elbow)
            put(side.elbow, side.elbow to side.hand)
            // The hand's segment ends at the fingertips rather than at a rig node: the engine has no
            // bone there, but the direction is published and it orients the wrist.
            put(side.hand, side.hand to side.fingertips)
        }

        for (leg in LEGS) {
            put(leg.hip, leg.hip to leg.knee)
            put(leg.knee, leg.knee to leg.ankle)
            put(leg.ankle, leg.ankle to leg.toe)
            put(leg.toe, leg.ankle to leg.toe)
        }
    }

    private fun bindDirections(): Map<Joint, FloatArray> = buildMap {
        segments.forEach { (bone, segment) ->
            val from = bindPose.getValue(segment.first)
            val to = bindPose.getValue(segment.second)
            val direction = rotate(
                basis.conjugate(),
                floatArrayOf(to.x - from.x, to.y - from.y, to.z - from.z)
            )
            put(bone, normalize(direction) ?: FloatArray(3))
        }
    }

    /** The shorter of the two rotations taking [from] onto [to], with a fixed tie-break for antipodes. */
    private fun shortestRotation(from: FloatArray, to: FloatArray): Quat {
        val a = normalize(from) ?: return Quat.IDENTITY
        val b = normalize(to) ?: return Quat.IDENTITY
        val dot = (a[0] * b[0] + a[1] * b[1] + a[2] * b[2]).coerceIn(-1f, 1f)
        if (dot > 1f - 1e-6f) return Quat.IDENTITY
        if (dot < -1f + 1e-6f) {
            // Half turn about the axis least aligned with `a`, so a straight segment does not get an
            // arbitrary roll from numerical noise.
            val ax = abs(a[0])
            val ay = abs(a[1])
            val az = abs(a[2])
            val axis = when {
                ax <= ay && ax <= az -> normalize(cross(a, floatArrayOf(1f, 0f, 0f)))
                ay <= az -> normalize(cross(a, floatArrayOf(0f, 1f, 0f)))
                else -> normalize(cross(a, floatArrayOf(0f, 0f, 1f)))
            } ?: return Quat.IDENTITY
            return Quat(axis[0], axis[1], axis[2], 0f)
        }
        val axis = cross(a, b)
        return Quat(axis[0], axis[1], axis[2], 1f + dot).normalized()
    }

    private fun rotate(q: Quat, v: FloatArray): FloatArray {
        val m = q.toMatrix3()
        return floatArrayOf(
            m[0] * v[0] + m[3] * v[1] + m[6] * v[2],
            m[1] * v[0] + m[4] * v[1] + m[7] * v[2],
            m[2] * v[0] + m[5] * v[1] + m[8] * v[2]
        )
    }

    private fun normalize(v: FloatArray): FloatArray? {
        val length = length(v)
        if (length < 1e-6f) return null
        return floatArrayOf(v[0] / length, v[1] / length, v[2] / length)
    }

    private fun length(v: FloatArray): Float = sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2])

    private fun cross(a: FloatArray, b: FloatArray): FloatArray = floatArrayOf(
        a[1] * b[2] - a[2] * b[1],
        a[2] * b[0] - a[0] * b[2],
        a[0] * b[1] - a[1] * b[0]
    )

    private class ArmJoints(
        val clavicle: Joint,
        val scapula: Joint,
        val shoulder: Joint,
        val elbow: Joint,
        val hand: Joint,
        val fingertips: Joint
    )

    private class LegJoints(val hip: Joint, val knee: Joint, val ankle: Joint, val toe: Joint)

    private companion object {
        val SIDES = listOf(
            ArmJoints(Joint.CLAVICLE_A, Joint.SCAPULA_A, Joint.SHOULDER_A, Joint.ELBOW_A, Joint.HAND_A, Joint.FINGERTIPS_A),
            ArmJoints(Joint.CLAVICLE_P, Joint.SCAPULA_P, Joint.SHOULDER_P, Joint.ELBOW_P, Joint.HAND_P, Joint.FINGERTIPS_P)
        )

        val LEGS = listOf(
            LegJoints(Joint.HIP_F, Joint.KNEE_F, Joint.ANKLE_F, Joint.TOE_F),
            LegJoints(Joint.HIP_B, Joint.KNEE_B, Joint.ANKLE_B, Joint.TOE_B)
        )
    }
}
