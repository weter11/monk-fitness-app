package com.monkfitness.app.poses

import com.monkfitness.app.animation.*
import kotlin.math.*

/**
 * BaseSquatPose — the Squat family's single realized geometry pipeline: hierarchy, posture intent,
 * pelvis placement, chest/gaze, pelvis-build, shoulders, world transforms and the WRIST<-HAND copy.
 * Variants override only their distinctive geometry through the open hooks below (computePelvis /
 * fillLegTargets / fillArmTargets / articulateExtras) and the pole/parameter fields, which keeps the
 * family consistent and removes the per-variant build() duplication that previously drifted.
 */
abstract class BaseSquatPose : BasePose() {

    abstract val squatH: Float
    abstract val pelvisXEnd: Float
    abstract val leanAngleEnd: Float

    /**
     * Counterbalance swing held at the bottom of the rep, as a fraction of a 90 degree forward
     * raise: `0` keeps the arms hanging at the sides through the whole rep, `1` swings them forward
     * to shoulder height. Authored as an angle so the raise comes from the shoulder rather than
     * from a world reach in front of the chest.
     */
    abstract val armLeanEnd: Float

    protected open fun computePelvis(progress: Float, def: SkeletonDefinition): Triple<Float, Float, Float> {
        val standH = def.shinLength + def.thighLength + 25f
        val t = progress // linear descent preserves the visual curve (no double-easing)
        return Triple(
            SkeletonMath.lerp(standH, squatH, t),
            SkeletonMath.lerp(0f, pelvisXEnd, t),
            SkeletonMath.lerp(0f, leanAngleEnd, t)
        )
    }

    /** The pelvis, trunk and girdle of one height: the half of the pose the legs are solved against. */
    private fun placeTorso(def: SkeletonDefinition, pelvisY: Float, pelvisX: Float, leanAngle: Float) {
        pelvis!!.localPosition.set(pelvisX, pelvisY, 0f)
        declarePelvisTilt(pelvis!!, jointsBuffer, axisZ, -leanAngle)
        declareJointIntent(Joint.PELVIS, JointRotation(axisZ, -leanAngle))
        chest!!.localPosition.set(0f, def.torsoLength, 0f)
        // Neutral, depressed girdle. A relaxed squat hangs the shoulders off the trapezius instead of
        // hiked toward the ears, so the clavicle is authored below its bind line on both sides and
        // carries the shoulder joint with it. Elevation is an intensity (a fixed number of degrees
        // per unit), not an angle, so the degrees are converted rather than passed straight through.
        val depression = -CLAVICLE_DEPRESSION_DEGREES * (PI.toFloat() / 180f) /
            SkeletonMath.CLAVICLE_ELEVATION_TO_RAD
        buildClavicularRotation(clavicleA!!, depression, 0f, 0f, -1f)
        buildClavicularRotation(clavicleP!!, depression, 0f, 0f, 1f)
        buildPelvis(pelvis!!, hipF!!, hipB!!, def.hipWidth)
        shoulderA!!.localPosition.set(0f, 0f, -def.shoulderWidth)
        shoulderP!!.localPosition.set(0f, 0f, def.shoulderWidth)
        roots!!.forEach { it.updateWorldTransforms(zeroVector, identityRotation) }
        declareLevelGaze()
    }

    /**
     * A gaze that stays level with the horizon while the trunk leans.
     *
     * The finalizer resolves the neck and head offsets by re-propagating them through the CHEST's
     * world rotation, so a declared world-up target is read as a chest-local up: with a 26 degree
     * forward hip hinge the head is then carried down with the sternum, which is the chin-tuck this
     * pose must not have. Declaring the chest's own inverse-up instead makes the published
     * neck-to-head link vertical at every phase, so the eyes stay on the horizon through the rep.
     */
    private fun declareLevelGaze() {
        SkeletonMath.toLocalDirection(axisY, chest!!.worldRotation, tempV1)
        val neckWorld = neck!!.worldPosition
        tempV2.set(
            neckWorld.x + tempV1.x * GAZE_TARGET_DISTANCE,
            neckWorld.y + tempV1.y * GAZE_TARGET_DISTANCE,
            neckWorld.z + tempV1.z * GAZE_TARGET_DISTANCE
        )
        SkeletonPose.IntentBuilder(jointsBuffer).headTarget(tempV2.copy())
    }

    /**
     * The lowest pelvis the authored foot plants allow: each hip must stay at least the leg chain's
     * minimum reach from the ankle it is trying to plant, and the hip sits straight above the pelvis
     * (the hip offsets are lateral), so the constraint is solved for the pelvis's own height.
     */
    private fun plantedPelvisHeight(def: SkeletonDefinition, pelvisX: Float): Float {
        val near = SkeletonMath.minReach(def.thighLength, def.shinLength, def.legIKConstraint)
        var lowest = -Float.MAX_VALUE
        for (side in 0..1) {
            val target = if (side == 0) legTargetF else legTargetB
            val hipZ = if (side == 0) -def.hipWidth else def.hipWidth
            val dx = target.x - pelvisX
            val dz = target.z - hipZ
            val horizontal = sqrt(dx * dx + dz * dz)
            val drop = if (near > horizontal) sqrt(near * near - horizontal * horizontal) else 0f
            lowest = max(lowest, target.y + drop)
        }
        return lowest
    }

    protected open fun fillLegTargets(
        def: SkeletonDefinition, pelvisY: Float, pelvisX: Float, leanAngle: Float, progress: Float,
        outF: Vector3, outB: Vector3
    ) {
        outF.set(0f, 25f, -def.hipWidth * 1.5f)
        outB.set(0f, 25f, def.hipWidth * 1.5f)
    }

    /**
     * The counterbalance a bodyweight squat needs, authored as a direction from the shoulder so the
     * arms follow the trunk as it leans: at the top the hands hang at the shoulder's own lateral
     * line (0 degrees of flexion, palms in toward the thighs); by the bottom they have swung
     * forward to horizontal. Both ends hold the chain at its extension band, so the elbow stays
     * straight instead of folding — the chain's 0.98 extension cap, not a locked-out 1.0, is what
     * makes its straightest reading 156.9 degrees.
     */
    protected open fun fillArmTargets(
        def: SkeletonDefinition, pelvisY: Float, pelvisX: Float, leanAngle: Float, progress: Float,
        outA: Vector3, outP: Vector3
    ) {
        val flexion = armLeanEnd * (PI.toFloat() / 2f) * progress
        val reach = SkeletonMath.maxReach(
            def.upperArmLength, def.forearmLength, def.armIKConstraint
        ) * (1f - REACH_MARGIN)
        val forward = sin(flexion) * reach
        val drop = -cos(flexion) * reach
        val a = shoulderA!!.worldPosition
        outA.set(a.x + forward, a.y + drop, a.z)
        val b = shoulderP!!.worldPosition
        outP.set(b.x + forward, b.y + drop, b.z)
    }

    /** Optional extra articulation (e.g. jump plantar-flexion / wrist flick). No-op by default. */
    protected open fun articulateExtras(def: SkeletonDefinition, progress: Float, leanAngle: Float, footLift: Float) {}

    /**
     * Reach-band authoring for the family's planted feet.
     *
     * The default hooks author the ankle in the FLOOR frame, and at the standing phase that target is
     * a locked-out leg (`210.288` against the engine's `0.98` extension cap → `205.800`). A leg
     * target is a FOOT PLANT, so it is corrected vertically only: the chain's own answer to an
     * out-of-band target is to slide the end-effector along the ray, which for a planted foot means
     * dragging it across the floor (measured `1.72 u` of lateral skate at the bottom of the air
     * squat). Keeping `x`/`z` and moving the ankle in `y` alone preserves the contact. Pose-side
     * only: `maxIkClampAmount` stays live for any genuinely out-of-band target.
     */
    protected fun projectLegTargetsToReach(def: SkeletonDefinition, outF: Vector3, outB: Vector3) {
        projectOntoReachBand(hipF!!.worldPosition, outF, def.thighLength, def.shinLength, def.legIKConstraint)
        projectOntoReachBand(hipB!!.worldPosition, outB, def.thighLength, def.shinLength, def.legIKConstraint)
    }

    /**
     * Raises a target the chain is too short to reach; it never lowers one. A target closer than the
     * folded chain's minimum reach is the PELVIS's constraint, answered by [plantedPelvisHeight] —
     * pushing the ankle down to satisfy it is exactly the floor penetration this guards against.
     */
    private fun projectOntoReachBand(
        root: Vector3, target: Vector3, upper: Float, lower: Float, constraint: IKConstraint
    ) {
        val far = SkeletonMath.maxReach(upper, lower, constraint) * (1f - REACH_MARGIN)
        val dx = target.x - root.x
        val dz = target.z - root.z
        val horizontal = sqrt(dx * dx + dz * dz)
        if (far <= horizontal) return
        val deepest = sqrt(far * far - horizontal * horizontal)
        val drop = root.y - target.y
        if (drop > deepest) target.y = root.y - deepest
    }

    protected fun projectArmTargetsToReach(def: SkeletonDefinition, outA: Vector3, outP: Vector3) {
        SkeletonMath.clampTargetToReach(
            shoulderA!!.worldPosition, outA, def.upperArmLength, def.forearmLength, def.armIKConstraint,
            outA, REACH_MARGIN
        )
        SkeletonMath.clampTargetToReach(
            shoulderP!!.worldPosition, outP, def.upperArmLength, def.forearmLength, def.armIKConstraint,
            outP, REACH_MARGIN
        )
    }

    protected open val legPoleF: Vector3 = Vector3(1f, 0f, -0.2f)
    protected open val legPoleB: Vector3 = Vector3(1f, 0f, 0.2f)

    /**
     * Elbow poles for the swing: mostly lateral (the elbow rides outboard of the shoulder-to-hand
     * line) with enough downward bias to stay well-defined when the arm hangs straight down, where a
     * purely vertical pole would be parallel to the chain and leave the bend plane to the fallback.
     */
    protected open val armPoleA: Vector3 = Vector3(0f, -0.35f, -1f)
    protected open val armPoleP: Vector3 = Vector3(0f, -0.35f, 1f)

    protected var roots: List<SkeletonNode>? = null
    protected var pelvis: SkeletonNode? = null; protected var chest: SkeletonNode? = null; protected var neck: SkeletonNode? = null; protected var head: SkeletonNode? = null
    protected var clavicleA: SkeletonNode? = null; protected var clavicleP: SkeletonNode? = null
    protected var shoulderA: SkeletonNode? = null; protected var elbowA: SkeletonNode? = null; protected var handA: SkeletonNode? = null; protected var palmA: SkeletonNode? = null; protected var knucklesA: SkeletonNode? = null; protected var fingertipsA: SkeletonNode? = null
    protected var shoulderP: SkeletonNode? = null; protected var elbowP: SkeletonNode? = null; protected var handP: SkeletonNode? = null; protected var palmP: SkeletonNode? = null; protected var knucklesP: SkeletonNode? = null; protected var fingertipsP: SkeletonNode? = null
    protected var hipF: SkeletonNode? = null; protected var kneeF: SkeletonNode? = null; protected var ankleF: SkeletonNode? = null; protected var heelF: SkeletonNode? = null; protected var toeF: SkeletonNode? = null
    protected var hipB: SkeletonNode? = null; protected var kneeB: SkeletonNode? = null; protected var ankleB: SkeletonNode? = null; protected var heelB: SkeletonNode? = null; protected var toeB: SkeletonNode? = null

    protected val legFBuffer = SkeletonMath.IKResult()
    protected val legBBuffer = SkeletonMath.IKResult()
    protected val armABuffer = SkeletonMath.IKResult()
    protected val armPBuffer = SkeletonMath.IKResult()

    protected val legTargetF = Vector3()
    protected val legTargetB = Vector3()
    protected val armTargetA = Vector3()
    protected val armTargetP = Vector3()

    protected fun ensureHierarchy(def: SkeletonDefinition) {
        if (roots != null) return
        val nodes = SkeletonFactory.createStandardSkeleton()
        roots = nodes.roots
        pelvis = nodes.pelvis
        chest = nodes.chest
        neck = nodes.neck
        head = nodes.head
        shoulderA = nodes.shoulderA
        elbowA = nodes.elbowA
        handA = nodes.handA
        palmA = nodes.palmA
        knucklesA = nodes.knucklesA
        fingertipsA = nodes.fingertipsA
        shoulderP = nodes.shoulderP
        elbowP = nodes.elbowP
        handP = nodes.handP
        palmP = nodes.palmP
        knucklesP = nodes.knucklesP
        fingertipsP = nodes.fingertipsP
        clavicleA = nodes.clavicleA
        clavicleP = nodes.clavicleP
        hipF = nodes.hipF
        kneeF = nodes.kneeF
        ankleF = nodes.ankleF
        heelF = nodes.heelF
        toeF = nodes.toeF
        hipB = nodes.hipB
        kneeB = nodes.kneeB
        ankleB = nodes.ankleB
        heelB = nodes.heelB
        toeB = nodes.toeB
    }

    override fun onBuild(context: PoseContext): SkeletonPose {
        val def = context.definition
        ensureHierarchy(def)
        // Every production pose declares its posture intent. This pose authors a
        // shape-driven root, so it opts into CUSTOM (the solver leaves the authored root untouched).
        declarePosture(jointsBuffer, PostureIntent.Kind.CUSTOM)

        val authored = computePelvis(context.progress, def)
        val pelvisX = authored.second
        val leanAngle = authored.third
        var pelvisY = authored.first
        placeTorso(def, pelvisY, pelvisX, leanAngle)

        fillLegTargets(def, pelvisY, pelvisX, leanAngle, context.progress, legTargetF, legTargetB)
        // A planted foot is a closed-chain constraint: the descent stops where the leg can still reach
        // it. Past that point the solver honors the target by relocating the ankle onto the chain's
        // boundary — lifting it off the floor and swinging it outwards — which is the feet skating
        // apart at the bottom of the squat. The pelvis is the half that gives.
        val planted = plantedPelvisHeight(def, pelvisX)
        if (planted > pelvisY) {
            pelvisY = planted
            placeTorso(def, pelvisY, pelvisX, leanAngle)
            fillLegTargets(def, pelvisY, pelvisX, leanAngle, context.progress, legTargetF, legTargetB)
        }
        val footLift = legTargetF.y - 25f // captured for articulateExtras (0 for grounded variants)

        bakeIkLimb(hipF!!.worldPosition, legTargetF, def.thighLength, def.shinLength, legPoleF, def.legIKConstraint, pelvis!!.worldRotation, kneeF!!, ankleF!!, legFBuffer)
        bakeIkLimb(hipB!!.worldPosition, legTargetB, def.thighLength, def.shinLength, legPoleB, def.legIKConstraint, pelvis!!.worldRotation, kneeB!!, ankleB!!, legBBuffer)

        // The engine now derives foot orientation (removed ankle tilt counter-rotation + manual heel/toe).

        fillArmTargets(def, pelvisY, pelvisX, leanAngle, context.progress, armTargetA, armTargetP)

        bakeIkLimb(shoulderA!!.worldPosition, armTargetA, def.upperArmLength, def.forearmLength, armPoleA, def.armIKConstraint, chest!!.worldRotation, elbowA!!, handA!!, armABuffer)
        bakeIkLimb(shoulderP!!.worldPosition, armTargetP, def.upperArmLength, def.forearmLength, armPoleP, def.armIKConstraint, chest!!.worldRotation, elbowP!!, handP!!, armPBuffer)

        // The engine now derives hand orientation (removed wrist tilt counter-rotation + 6/6/10 offsets).

        articulateExtras(def, context.progress, leanAngle, max(0f, footLift))

        SkeletonPose.fromHierarchy(roots!!, jointsBuffer)
        jointsBuffer.getJoint(Joint.WRIST_A).set(jointsBuffer.getJoint(Joint.HAND_A)); jointsBuffer.getJoint(Joint.WRIST_P).set(jointsBuffer.getJoint(Joint.HAND_P))
        return jointsBuffer
    }

    companion object {
        /**
         * The projection margin — a hundredth of a percent of the chain's span.
         *
         * The target is placed just INSIDE its annulus, not on the boundary: the carrier stores
         * coordinates at ~`3e-5` resolution at these radii, so a boundary-exact target re-fires a
         * float-noise relocation (`3e-6` outside the bound; stamp `8e-6`), while this margin makes
         * "inside the band" hold by construction (stamp exactly `0`). The published cost is bounded by
         * the margin itself (`0.004` u at the arm's `minReach`, `0.021` u at the leg's `maxReach`). The
         * helper's canonical `0.02` is NOT used: it would lift the standing-phase ankle a further `4.12` u
         * and pull the counterbalance hand `0.80` u in — geometry the reach defect does not require.
         */
        const val REACH_MARGIN = 1e-4f

        /**
         * How far the clavicles sit below their bind line, in degrees.
         *
         * A squat's girdle is depressed and retracted, not hiked: dropping the glenoid a few degrees
         * keeps the trapezius off the jaw and gives the neck its own visible clearance. Small
         * deliberately — a depression that large would read as a shoulders-back brace.
         */
        const val CLAVICLE_DEPRESSION_DEGREES = 5f

        /** The gaze target's stand-off along the (chest-local) horizon direction. */
        const val GAZE_TARGET_DISTANCE = 100f
    }
}
