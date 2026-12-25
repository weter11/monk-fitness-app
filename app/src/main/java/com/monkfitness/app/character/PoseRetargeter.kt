package com.monkfitness.app.character

import com.monkfitness.app.animation.Joint
import com.monkfitness.app.animation.JointRotation
import com.monkfitness.app.animation.SkeletonDefinition
import com.monkfitness.app.animation.SkeletonPose
import com.monkfitness.app.animation.TwistBoneDefinition
import com.monkfitness.app.animation.TwistBoneSpec
import com.monkfitness.app.animation.Vector3
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** Share of the coupled clavicle lift applied to the arm pivot target. */
private const val SHOULDER_TARGET_SHARE = 0.2f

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
    private val chestNode: Int? = boneByJoint[Joint.CHEST]
    private val restPelvisY: Float = bindPose.getValue(Joint.PELVIS).y

    // Stage 2.2/2.3 frame scratch: clavicle lift/protraction per side and twist-bone local rotations.
    private val twistSpecs = TwistBoneDefinition.DEFAULT
    private val twistBoneByNode: Map<Int, Int> = buildMap {
        rig.nodes.forEachIndexed { nodeIndex, node ->
            val spec = TwistBoneDefinition.match(node.name) ?: return@forEachIndexed
            val specIndex = twistSpecs.indexOfFirst { it.name == spec.name }
            if (specIndex >= 0) put(nodeIndex, specIndex)
        }
    }
    private val twistAngles = FloatArray(twistSpecs.size)
    private val forearmPrimaryTwist = FloatArray(2)
    private val handLocalTwist = FloatArray(2)
    private var twistCouplingActive = false
    private val clavicleLocal = Array(SIDES.size) { Quat.IDENTITY }
    private val shoulderAimTargets = Array(SIDES.size) { FloatArray(3) }
    private val hasShoulderAimTarget = BooleanArray(SIDES.size)
    private val bindTorsoAxes: Array<FloatArray> by lazy { torsoAxesFromJoints { joint -> bindPose.getValue(joint) } }
    private val bindArmLocal: Array<FloatArray> = Array(SIDES.size) { sideIndex ->
        val side = SIDES[sideIndex]
        val a = bindPose.getValue(side.shoulder)
        val b = bindPose.getValue(side.elbow)
        val arm = normalize(floatArrayOf(b.x - a.x, b.y - a.y, b.z - a.z))!!
        localize(arm, bindTorsoAxes)
    }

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
        if (root != null) {
            prepareCoupling(pose)
            walk(root, Quat.IDENTITY, FloatArray(3), pose, unitsPerMetre)
        }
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

    private fun torsoAxesFromJoints(joint: (Joint) -> Vector3): Array<FloatArray> {
        val pelvis = joint(Joint.PELVIS); val chest = joint(Joint.CHEST)
        val leftArm = joint(Joint.SHOULDER_A); val rightArm = joint(Joint.SHOULDER_P)
        val up = normalize(floatArrayOf(chest.x - pelvis.x, chest.y - pelvis.y, chest.z - pelvis.z))!!
        val leftRaw = normalize(floatArrayOf(leftArm.x - rightArm.x, leftArm.y - rightArm.y, leftArm.z - rightArm.z))!!
        val dotUp = leftRaw[0] * up[0] + leftRaw[1] * up[1] + leftRaw[2] * up[2]
        val left = normalize(floatArrayOf(leftRaw[0] - up[0] * dotUp, leftRaw[1] - up[1] * dotUp, leftRaw[2] - up[2] * dotUp))!!
        val forward = normalize(floatArrayOf(
            left[1] * up[2] - left[2] * up[1],
            left[2] * up[0] - left[0] * up[2],
            left[0] * up[1] - left[1] * up[0]
        ))!!
        return arrayOf(left, up, forward)
    }

    private fun localize(v: FloatArray, axes: Array<FloatArray>): FloatArray = floatArrayOf(
        v[0] * axes[0][0] + v[1] * axes[0][1] + v[2] * axes[0][2],
        v[0] * axes[1][0] + v[1] * axes[1][1] + v[2] * axes[1][2],
        v[0] * axes[2][0] + v[1] * axes[2][1] + v[2] * axes[2][2]
    )

    private fun torsoLocal(arm: FloatArray, pose: SkeletonPose, bindAxes: Array<FloatArray>, bindArm: FloatArray): FloatArray {
        val axes = torsoAxesFromJoints { joint -> pose.getJoint(joint) }
        return localize(arm, axes)
    }

    /**
     * Stage 2.2/2.3 coupling for one frame: scapulohumeral rhythm from humeral elevation and
     * swing-twist shares from the pose's authored shoulder/wrist local rotations.
     */
    private fun prepareCoupling(pose: SkeletonPose) {
        twistAngles.fill(0f)
        forearmPrimaryTwist.fill(0f)
        handLocalTwist.fill(0f)
        twistCouplingActive = false
        hasShoulderAimTarget.fill(false)
        for (i in clavicleLocal.indices) clavicleLocal[i] = Quat.IDENTITY
        // The calibration bind stance keeps its zero residual: scapulohumeral coupling is for posed
        // reaches, not for the rest A-pose the inverse binds were measured against.
        if (isBindStance(pose)) return
        twistCouplingActive = true

        val chestRotation = quatOf(pose.getJointRotation(Joint.CHEST))
        val toRad = (PI / 180.0).toFloat()

        for ((sideIndex, side) in SIDES.withIndex()) {
            val shoulder = pose.getJoint(side.shoulder)
            val elbow = pose.getJoint(side.elbow)
            val arm = normalize(
                floatArrayOf(elbow.x - shoulder.x, elbow.y - shoulder.y, elbow.z - shoulder.z)
            ) ?: continue
            // Elevation is measured in the torso frame against the bind arm stance. Both the
            // frame and the arm rotate together under a rigid engine motion, so a rigidly moved
            // rig stays exactly neutral; StandingPreview also sits on the bind stance.
            val armLocal = torsoLocal(arm, pose, bindTorsoAxes, bindArmLocal[sideIndex])
            val cosine = (
                armLocal[0] * bindArmLocal[sideIndex][0] +
                    armLocal[1] * bindArmLocal[sideIndex][1] +
                    armLocal[2] * bindArmLocal[sideIndex][2]
            ).coerceIn(-1f, 1f)
            val elevationDegrees = acos(cosine) * (180.0 / PI).toFloat()
            // Humeral abduction from straight down in the torso frame separates the two halves of
            // the coupling: below 25° the arm is hanging and the clavicle depresses; above the
            // A-pose shelf only real elevation feeds the existing 2:1 lift.
            val humeralAbductionDegrees =
                acos((-armLocal[1]).coerceIn(-1f, 1f)) * (180.0 / PI).toFloat()
            // Only a rig bound on an A-pose shelf can depress below it; the shared default
            // adult definition binds arms at 0° and must stay a pure rigid transport.
            val hasShelf = definition.armAbductionDegrees > 25f
            val depressionT = (
                (TwistBoneDefinition.SCAPULOHUMERAL_DEPRESSION_START_DEGREES - humeralAbductionDegrees) /
                    (TwistBoneDefinition.SCAPULOHUMERAL_DEPRESSION_START_DEGREES -
                        TwistBoneDefinition.SCAPULOHUMERAL_DEPRESSION_FULL_DEGREES)
                ).coerceIn(0f, 1f)
            val depression = if (hasShelf && humeralAbductionDegrees <
                TwistBoneDefinition.SCAPULOHUMERAL_DEPRESSION_START_DEGREES
            ) {
                TwistBoneDefinition.MAX_DEPRESSION_DEGREES *
                    depressionT * depressionT * (3f - 2f * depressionT)
            } else 0f
            val aboveShelf = humeralAbductionDegrees > definition.armAbductionDegrees + 1f
            val excess = elevationDegrees - TwistBoneDefinition.SCAPULOHUMERAL_START_DEGREES
            val liftDegrees = if (aboveShelf && excess > 0f) {
                val rampT = (excess / TwistBoneDefinition.SCAPULOHUMERAL_RAMP_DEGREES).coerceIn(0f, 1f)
                val ramp = rampT * rampT * (3f - 2f * rampT)
                excess * TwistBoneDefinition.SCAPULOHUMERAL_ADDITIONAL_SHARE * ramp
            } else 0f
            if (liftDegrees <= 0f && depression <= 0f) continue
            val forwardness = max(0f, armLocal[2])
            val protractionDegrees = if (liftDegrees > 0f) min(
                TwistBoneDefinition.MAX_PROTRACTION_DEGREES,
                liftDegrees * TwistBoneDefinition.PROTRACTION_SHARE * forwardness
            ) else 0f
            val signedElevation = liftDegrees - depression
            val sign = if (sideIndex == 0) 1f else -1f
            val elevation = Quat.fromAxisAngle(0f, 0f, 1f, sign * signedElevation * toRad)
            val protraction = Quat.fromAxisAngle(0f, 1f, 0f, -sign * protractionDegrees * toRad)
            val local = (protraction * elevation).normalized()
            clavicleLocal[sideIndex] = local

            // The published shoulder vector is what the pose authored (it may already carry some
            // girdle motion); rotate its extra scapulothoracic share in the chest frame. The arm
            // pivot takes a conservative fraction of the clavicle's lift so the armpit skin seam
            // stretches within the squat-deformation budget while the girdle still elevates.
            val aimElevation = Quat.fromAxisAngle(0f, 0f, 1f, sign * signedElevation * SHOULDER_TARGET_SHARE * toRad)
            val aimProtraction = Quat.fromAxisAngle(0f, 1f, 0f, -sign * protractionDegrees * SHOULDER_TARGET_SHARE * toRad)
            val aimLocal = (aimProtraction * aimElevation).normalized()
            val engineLocal = basis * aimLocal * basis.conjugate()
            val delta = chestRotation * engineLocal * chestRotation.conjugate()
            val pivot = pose.getJoint(side.clavicle)
            val shoulderVector = floatArrayOf(
                shoulder.x - pivot.x,
                shoulder.y - pivot.y,
                shoulder.z - pivot.z
            )
            val rotated = rotate(delta, shoulderVector)
            shoulderAimTargets[sideIndex][0] = pivot.x + rotated[0]
            shoulderAimTargets[sideIndex][1] = pivot.y + rotated[1]
            shoulderAimTargets[sideIndex][2] = pivot.z + rotated[2]
            hasShoulderAimTarget[sideIndex] = true
        }

        for ((i, spec) in twistSpecs.withIndex()) {
            val axis = bindDirections[spec.axisJoint] ?: continue
            if (length(axis) < 1e-6f) continue
            val child = quatOf(pose.getJointRotation(spec.drivenJoint))
            val parent = quatOf(pose.getJointRotation(spec.parentJoint))
            val localEngine = parent.conjugate() * child
            val localAsset = basis.conjugate() * localEngine * basis
            val d = localAsset.x * axis[0] + localAsset.y * axis[1] + localAsset.z * axis[2]
            val raw = 2f * atan2(d, localAsset.w)
            val wrapped = atan2(sin(raw), cos(raw))
            val wrist = spec.axisJoint == Joint.ELBOW_A || spec.axisJoint == Joint.ELBOW_P
            if (wrist) {
                val side = if (spec.axisJoint == Joint.ELBOW_A) 0 else 1
                // Wrist flexion/deviation is not pronation; below a few degrees its Euler
                // composition leaks a small axial component that should not twist the forearm.
                val pronation = if (abs(wrapped) < (8.0 * PI / 180.0).toFloat()) 0f else wrapped
                // The wrist twist is shared: the forearm bone carries the proximal share, the
                // twist helper adds the rest so the helper reaches WRIST_TWIST_SHARE in world; the
                // hand follows the same world twist to keep the wrist cross-section coherent.
                val forearmAmount = pronation * TwistBoneDefinition.FOREARM_PROXIMAL_SHARE
                forearmPrimaryTwist[side] = forearmAmount
                handLocalTwist[side] = pronation * (TwistBoneDefinition.WRIST_TWIST_SHARE - TwistBoneDefinition.FOREARM_PROXIMAL_SHARE)
                twistAngles[i] = handLocalTwist[side]
            } else {
                twistAngles[i] = wrapped * spec.share
            }
        }
    }

    /**
     * Signed twist of [world] about the rest bone [axis]: the minimal swing carrying [axis] onto
     * the bone's current direction is removed first, so what remains is purely axial.
     */
    private fun bodyTwist(world: Quat, axis: FloatArray): Float {
        val current = rotate(world, axis)
        val dot = (axis[0] * current[0] + axis[1] * current[1] + axis[2] * current[2])
            .coerceIn(-1f, 1f)
        val cx = axis[1] * current[2] - axis[2] * current[1]
        val cy = axis[2] * current[0] - axis[0] * current[2]
        val cz = axis[0] * current[1] - axis[1] * current[0]
        val sLen = sqrt(cx * cx + cy * cy + cz * cz)
        if (sLen < 1e-6f) {
            // Parallel or antiparallel: for an antiparallel swing the axis is ambiguous, so fall
            // back to the axial component about the rest axis rather than divide by zero.
            return signedAxial(world, axis)
        }
        val swing = Quat.fromAxisAngle(cx / sLen, cy / sLen, cz / sLen, atan2(sLen, dot))
        return signedAxial(swing.conjugate() * world, axis)
    }

    /** Signed axial component of [rotation] about the unit rest [axis], wrapped to (-180, 180]. */
    private fun signedAxial(rotation: Quat, axis: FloatArray): Float {
        val d = rotation.x * axis[0] + rotation.y * axis[1] + rotation.z * axis[2]
        val raw = 2f * atan2(d, rotation.w)
        return atan2(sin(raw), cos(raw))
    }

    private fun isBindStance(pose: SkeletonPose): Boolean {
        for (joint in listOf(Joint.ELBOW_A, Joint.HAND_A, Joint.ELBOW_P, Joint.HAND_P)) {
            val p = pose.getJoint(joint)
            val b = bindPose.getValue(joint)
            val dx = p.x - b.x
            val dy = p.y - b.y
            val dz = p.z - b.z
            if (dx * dx + dy * dy + dz * dz > 1e-8f) return false
        }
        return true
    }

    private fun sideForGirdle(joint: Joint?): Int = when (joint) {
        Joint.CLAVICLE_A, Joint.SCAPULA_A -> 0
        Joint.CLAVICLE_P, Joint.SCAPULA_P -> 1
        else -> -1
    }

    private fun quatOf(r: JointRotation): Quat =
        Quat.fromAxisAngle(r.axis.x, r.axis.y, r.axis.z, r.angle)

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
        var world: Quat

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
            val twistIndex = twistBoneByNode[index]
            val girdleSide = sideForGirdle(joint)
            world = when {
                girdleSide >= 0 && joint != SIDES[girdleSide].scapula ->
                    // Clavicle carries the coupled scapulothoracic rotation itself.
                    parentRotation * clavicleLocal[girdleSide]
                twistIndex != null -> {
                    val spec = twistSpecs[twistIndex]
                    val axis = bindDirections.getValue(spec.axisJoint)
                    val extra = if (twistCouplingActive) {
                        val wrist = spec.axisJoint == Joint.ELBOW_A || spec.axisJoint == Joint.ELBOW_P
                        val side = when (spec.axisJoint) {
                            Joint.ELBOW_A -> 0
                            Joint.ELBOW_P -> 1
                            else -> -1
                        }
                        // Position-driven poses publish no limb roll in their joint rotations, so
                        // the authored local twist is zero while the aimed primary still carries a
                        // world roll of its own about the rest bone axis. The helper takes its share
                        // of that roll; the wrist share the authored pose already put on the forearm
                        // is subtracted so authored pronation is not counted twice.
                        val parentNode = rig.nodes[index].parent
                        val parentRest = if (chestNode != null) {
                            // Chest rest-local frame cancels whole-body rigid rotation; bind axis shares this frame.
                            val chestWorld = Quat(
                                worldRotations[chestNode * 4],
                                worldRotations[chestNode * 4 + 1],
                                worldRotations[chestNode * 4 + 2],
                                worldRotations[chestNode * 4 + 3]
                            )
                            chestWorld.conjugate() * parentRotation
                        } else if (parentNode >= 0) {
                            restWorldRotations[parentNode].conjugate() * parentRotation
                        } else {
                            parentRotation
                        }
                        val accounted = if (side >= 0) forearmPrimaryTwist[side] else 0f
                        val roll = bodyTwist(parentRest, axis) - accounted
                        val localShare = if (wrist) {
                            TwistBoneDefinition.WRIST_TWIST_SHARE -
                                TwistBoneDefinition.FOREARM_PROXIMAL_SHARE
                        } else {
                            spec.share
                        }
                        // The aim-constrained transport leaves the neutral stand's forearm rolled
                        // ~2.4 deg (the hand sits ahead of the elbow); ramping above that floor
                        // keeps the neutral stance at rest without the hard deadband's jump.
                        val floor = (2.5 * PI / 180.0).toFloat()
                        val span = (5.5 * PI / 180.0).toFloat()
                        val rampT = ((abs(roll) - floor) / span).coerceIn(0f, 1f)
                        val ramp = rampT * rampT * (3f - 2f * rampT)
                        localShare * roll * ramp
                    } else {
                        0f
                    }
                    parentRotation * Quat.fromAxisAngle(
                        axis[0], axis[1], axis[2], twistAngles[twistIndex] + extra
                    )
                }
                joint == null || segment == null -> parentRotation
                else -> {
                    val bindDirection = bindDirections.getValue(joint)
                    if (length(bindDirection) < 1e-6f) {
                        // A coincident child has no direction of its own; it rides the parent's frame.
                        parentRotation
                    } else {
                        val transported = rotate(basis, rotate(parentRotation, bindDirection))
                        val from = pose.getJoint(segment.first)
                        val target = if (girdleSide >= 0 && hasShoulderAimTarget[girdleSide]) {
                            shoulderAimTargets[girdleSide]
                        } else {
                            val to = pose.getJoint(segment.second)
                            floatArrayOf(to.x, to.y, to.z)
                        }
                        val published = normalize(
                            floatArrayOf(
                                target[0] - from.x,
                                target[1] - from.y,
                                target[2] - from.z
                            )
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
            // (clavicle/wrist twist branches above keep the same recursion frame below.)
            val forearmSide = when (joint) {
                Joint.ELBOW_A -> 0
                Joint.ELBOW_P -> 1
                else -> -1
            }
            if (forearmSide >= 0 && forearmPrimaryTwist[forearmSide] != 0f) {
                val axis = bindDirections.getValue(joint!!)
                world = (world * Quat.fromAxisAngle(
                    axis[0], axis[1], axis[2], forearmPrimaryTwist[forearmSide]
                )).normalized()
            }
            val handSide = when (joint) {
                Joint.HAND_A -> 0
                Joint.HAND_P -> 1
                else -> -1
            }
            if (handSide >= 0 && handLocalTwist[handSide] != 0f) {
                val axis = bindDirections.getValue(joint!!)
                world = (world * Quat.fromAxisAngle(
                    axis[0], axis[1], axis[2], handLocalTwist[handSide]
                )).normalized()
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
