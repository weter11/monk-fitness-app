package com.monkfitness.app.poses

import com.monkfitness.app.animation.*

class AirSquatPose : BaseSquatPose() {

    override val squatH = 65f
    override val pelvisXEnd = -25f
    override val leanAngleEnd = 0.45f

    /** Straight arms swing forward to horizontal at the bottom: the natural squat counterbalance. */
    override val armLeanEnd = 1.0f

    /**
     * Tunic clearance, opted in for THIS variant rather than defaulted for the family: the robe's
     * skirt is widest at hand height, and a vertical hang leaves 1 133 of the monk's 4 462 hand
     * vertices inside the cloth (8° leaves 286; 11° is the first rung that clears it, 12.8 mm).
     */
    override val standingAbductionDegrees = BaseSquatPose.STANDING_ABDUCTION_DEGREES

    /**
     * Sagittal poles, opted in here: with a lateral knee pole the folded chain pushes the knee past
     * the ankle, and with a lateral elbow pole the arm reads as a shrug. Sibling squats keep the
     * family defaults so their pinned geometry does not move with this one.
     */
    override val legPoleF = Vector3(1f, 0f, -0.08f)
    override val legPoleB = Vector3(1f, 0f, 0.08f)
    override val armPoleA = Vector3(0f, -1f, -0.15f)
    override val armPoleP = Vector3(0f, -1f, 0.15f)

    /** The feet keep their stance line instead of yawing with the abducted shank. */
    override fun articulateExtras(def: SkeletonDefinition, progress: Float, leanAngle: Float, footLift: Float) {
        declareToeOut()
    }

/**
 * The standing-phase ankle is a locked-out leg (`210.288` against the engine's `0.98` extension cap →
 * `205.800`), so the target is projected onto its own chain's annulus — the family's
 * reachable-by-construction convention. The arms need no projection: the base authors them from the
 * shoulder at the chain's own extension band, so they are reachable by construction.
 */
    override fun fillLegTargets(
        def: SkeletonDefinition, pelvisY: Float, pelvisX: Float, leanAngle: Float, progress: Float,
        outF: Vector3, outB: Vector3
    ) {
        super.fillLegTargets(def, pelvisY, pelvisX, leanAngle, progress, outF, outB)
        projectLegTargetsToReach(def, outF, outB)
    }

    override fun fillArmTargets(
        def: SkeletonDefinition, pelvisY: Float, pelvisX: Float, leanAngle: Float, progress: Float,
        outA: Vector3, outP: Vector3
    ) {
        super.fillArmTargets(def, pelvisY, pelvisX, leanAngle, progress, outA, outP)
        projectArmTargetsToReach(def, outA, outP)
    }

    override val metadata = PoseMetadata(
        // Level with the upper torso: at 0.22 rad the hero looked down onto the crown from 1.62 m.
        camera = CameraDefinition(defaultYaw = 1.19f, defaultPitch = 0f, defaultZoom = 1.2f),
        durationSeconds = 2.5f, loopMode = LoopMode.LOOP,
        motionCurve = MotionCurve.EASE_IN_OUT,
        exerciseFamily = "squats",
        environment = EnvironmentDefinition(ground = GroundDefinition(visible = true, level = 0f)),
        support = SupportDefinition(
            pivot = PivotType.FEET,
            contacts = setOf(
                SupportContact(SupportPoint.LEFT_FOOT),
                SupportContact(SupportPoint.RIGHT_FOOT)
            )
        )
    )
}
