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

    /**
     * Fraction of the level-gaze counter-rotation still applied at the bottom of the rep:
     * 1.0 holds the neck world-vertical (the old hyperextended chin-up), 0.0 aligns it fully with
     * the thoracic spine. The squat family drops to a small residual; held stretches that merely
     * share this kinematics (the ankle drill) keep 1.0 so their pinned silhouette is unchanged.
     */
    protected open val gazeLevelWeightBottom: Float = GAZE_LEVEL_WEIGHT_BOTTOM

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
    private fun placeTorso(def: SkeletonDefinition, pelvisY: Float, pelvisX: Float, leanAngle: Float, progress: Float) {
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
        declareLevelGaze(progress)
    }

    /**
     * A gaze whose cervical spine stays aligned with the thoracic spine while the trunk leans.
     *
     * The finalizer resolves the neck and head offsets by re-propagating them through the CHEST's
     * world rotation, so a declared chest-local direction `d` becomes `rotAround(d, chestRot)` in
     * world space. The old code declared `toLocalDirection(axisY, chestRot)` — the chest-local
     * direction that maps back to world-up — which made the neck-to-head link vertical at EVERY
     * phase. Against a 26 degree forward hip hinge that is 26 degrees of cervical hyperextension:
     * the neck cranes backward and the chin tilts sharply up (the on-device defect at p=0.5..1.0).
     *
     * Declaring plain `axisY` (the chest's own up) instead makes the neck follow the thoracic lean,
     * a neutral cervical spine. We blend the counter-rotation angle down as the rep descends: at
     * p=0 the chest is upright (angle ~0), so both directions coincide and this is bit-identical to
     * the old standing pose; by p=1 only a small residual counter-rotation keeps the gaze a few
     * degrees above the sternum — natural, neither craned up nor tucked into the chest.
     */
    private fun declareLevelGaze(progress: Float) {
        val rot = chest!!.worldRotation
        val t = progress.coerceIn(0f, 1f)
        val eased = t * t * (3f - 2f * t)
        val levelWeight = SkeletonMath.lerp(1f, gazeLevelWeightBottom, eased)
        SkeletonMath.rotAround(axisY, rot.axis, -rot.angle * levelWeight, tempV1)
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
        // An idle arm hangs a few degrees outboard of the shoulder, not straight down through the
        // hip flare: the tunic skirt is widest at the sides, so a vertical arm buries the hand in
        // the cloth. The abduction fades out as the counterbalance swing takes over. Clearance is
        // opt-in ([standingAbductionDegrees]) and zero for the family by default, because it is a
        // wardrobe constraint rather than a biomechanic one: a pose that is not drawn in a garment
        // keeps the plain vertical hang.
        val stand = ((1f - progress / armAbductionFadeProgress).coerceIn(0f, 1f))
        val eased = stand * stand * (3f - 2f * stand)
        val abduction = standingAbductionDegrees * (PI.toFloat() / 180f) * eased
        val abductCos = cos(abduction)
        val abductSin = sin(abduction)
        val forward = sin(flexion) * abductCos * reach
        val drop = -cos(flexion) * abductCos * reach
        val a = shoulderA!!.worldPosition
        outA.set(a.x + forward, a.y + drop, a.z - abductSin * reach)
        val b = shoulderP!!.worldPosition
        outP.set(b.x + forward, b.y + drop, b.z + abductSin * reach)
    }

    /** Optional extra articulation (e.g. jump plantar-flexion / wrist flick). No-op by default. */
    protected open fun articulateExtras(def: SkeletonDefinition, progress: Float, leanAngle: Float, footLift: Float) {}

    /**
     * Declares the planted-foot toe-out from inside a variant's [articulateExtras].
     *
     * A planted foot does not yaw as the knee tracks out; with no declared heading the finalizer
     * derives the toe direction from the abducted shank, which pivots the sole on the floor (~9 cm
     * of toe travel across the air squat). Root-relative +X is the room's forward.
     *
     * Offered to variants rather than applied by [build]: a heading set by the base after
     * `articulateExtras` replaced whatever the pose had just declared, which silently re-pointed the
     * feet of horse stance (wider toe-out), wall sit, leg swings, ankle mobility and calf stretch
     * (all straight ahead). The pose's own declaration is the last word.
     */
    protected fun declareToeOut(degrees: Float = TOE_OUT_DEGREES) {
        val rad = degrees * (PI.toFloat() / 180f)
        setHeading(Extremity.FOOT_F, Vector3(cos(rad), 0f, -sin(rad)))
        setHeading(Extremity.FOOT_B, Vector3(cos(rad), 0f, sin(rad)))
    }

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

    /**
     * Knee poles for the planted leg, as this family has always shipped them: forward, with a token
     * lateral bias.
     *
     * A variant that wants the knee to track over the toe line overrides these with the sagittal
     * pair `(1, 0, ∓0.08)` — the folded chain's slack (~100 mm at the bottom of the air squat) then
     * becomes a knee that stays over the foot instead of passing the ankle. It is a per-variant
     * authoring decision, not a family default: sibling poses (ankle mobility, calf stretch, wall
     * sit, horse stance, sumo, leg swings) pin geometry of their own, and must not move because one
     * squat refined its pole.
     */
    protected open val legPoleF: Vector3 = Vector3(1f, 0f, -0.2f)
    protected open val legPoleB: Vector3 = Vector3(1f, 0f, 0.2f)

    /**
     * Degrees the idle arm hangs outboard of its shoulder while the rep is still standing, eased to
     * zero over [armAbductionFadeProgress]. Zero (the family default) leaves the hanging arm target
     * exactly where it was before the clearance was authored; the 11° tunic clearance is opted into
     * by the variants that are drawn in that garment and were measured against it.
     */
    protected open val standingAbductionDegrees: Float = 0f

    /** Squat progress at which [standingAbductionDegrees] has fully eased into the swing plane. */
    protected open val armAbductionFadeProgress: Float = ARM_ABDUCTION_FADE_PROGRESS

    /**
     * Elbow poles for the swing. A lateral pole is not neutral — the chain's 0.98 cap leaves the
     * elbow ~58 mm off the chord, so a lateral pole turns that slack into a visible bow (upper arm
     * out, forearm back in). A variant may instead author the sagittal pole `(-1, -0.2, ∓0.15)`,
     * which spends the same slack on a soft elbow; these are the family defaults so that a sibling
     * pose's pinned geometry does not follow.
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
        placeTorso(def, pelvisY, pelvisX, leanAngle, context.progress)

        fillLegTargets(def, pelvisY, pelvisX, leanAngle, context.progress, legTargetF, legTargetB)
        // A planted foot is a closed-chain constraint: the descent stops where the leg can still reach
        // it. Past that point the solver honors the target by relocating the ankle onto the chain's
        // boundary — lifting it off the floor and swinging it outwards — which is the feet skating
        // apart at the bottom of the squat. The pelvis is the half that gives.
        val planted = plantedPelvisHeight(def, pelvisX)
        if (planted > pelvisY) {
            pelvisY = planted
            placeTorso(def, pelvisY, pelvisX, leanAngle, context.progress)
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

        /**
         * Idle-arm abduction at the standing phase, before the counterbalance swing takes over.
         * Opt-in ([BaseSquatPose.standingAbductionDegrees]) and applied by the variants drawn in
         * the garment, not a family-wide default.
         *
         * Clearance, not aesthetics, sets this floor: the robe's sleeve/hem is widest at hand height,
         * so lowering the hang below this angle buries the hand in the cloth. Measured on the monk's
         * 4,462 hand vertices against the Tunic surface — 5 degrees: 1,133 inside; 8 degrees: 286
         * inside; 11 degrees: 0 inside, 12.8 mm clear. The bow is fixed by the sagittal elbow pole,
         * not by keeping the arm out.
         */
        const val STANDING_ABDUCTION_DEGREES = 11f

        /** Progress over which the idle abduction eases back to the swing plane. */
        const val ARM_ABDUCTION_FADE_PROGRESS = 0.30f

        /** Fixed toe-out line for the planted feet; the sole must not yaw with the knee. */
        const val TOE_OUT_DEGREES = 8f

        /** The gaze target's stand-off along the (chest-local) horizon direction. */
        const val GAZE_TARGET_DISTANCE = 100f

        /**
         * Fraction of the level-gaze counter-rotation still applied at the bottom of the rep. 1.0
         * would hold the neck world-vertical (the old hyperextended chin-up); 0.0 aligns it fully
         * with the thoracic spine. A small residual keeps the gaze a few degrees above the sternum.
         */
        const val GAZE_LEVEL_WEIGHT_BOTTOM = 0.18f
    }
}
