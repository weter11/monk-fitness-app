package com.monkfitness.app.poses

import com.monkfitness.app.animation.*

class AirSquatPose : BaseSquatPose() {

    override val squatH = 65f
    override val pelvisXEnd = -25f
    override val leanAngleEnd = 0.45f

    /** Straight arms swing forward to horizontal at the bottom: the natural squat counterbalance. */
    override val armLeanEnd = 1.0f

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
        camera = CameraDefinition(defaultYaw = 1.19f, defaultPitch = 0.22f, defaultZoom = 1.2f),
        durationSeconds = 2.5f, loopMode = LoopMode.LOOP,
        motionCurve = MotionCurve.EASE_IN_OUT,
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
