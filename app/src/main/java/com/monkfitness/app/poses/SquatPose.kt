package com.monkfitness.app.poses

import com.monkfitness.app.animation.*

class SquatPose : BaseSquatPose() {

    override val squatH = 55f // 40f + 15f ankle height
    override val pelvisXEnd = 0f
    override val leanAngleEnd = 0.40f
    override val armLeanEnd = 1.0f

    /** Tunic clearance and sagittal poles, opted in here: see [AirSquatPose] for the measurements. */
    override val standingAbductionDegrees = BaseSquatPose.STANDING_ABDUCTION_DEGREES
    override val legPoleF = Vector3(1f, 0f, -0.08f)
    override val legPoleB = Vector3(1f, 0f, 0.08f)
    override val armPoleA = Vector3(0f, -1f, -0.15f)
    override val armPoleP = Vector3(0f, -1f, 0.15f)

    /** The feet keep their stance line instead of yawing with the abducted shank. */
    override fun articulateExtras(def: SkeletonDefinition, progress: Float, leanAngle: Float, footLift: Float) {
        declareToeOut()
    }

    /**
     * The family-default ankle target falls outside its own chain's annulus at this variant's
     * parameters: the standing-phase leg is locked out (`210.288` against the `0.98` cap →
     * `205.800`) and the shallow bottom folds it under the chain's floor. The solver relocated the
     * realized end-effector along the authored ray (`4.488 … 24.056`), so the published geometry was
     * the projection, not the authoring. Project each target onto its own annulus (family
     * convention); the arms are authored inside their band by the base and need no projection.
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
        camera = CameraDefinition(
            defaultYaw = 1.19f,
            defaultPitch = 0.22f,
            defaultZoom = 1.2f
        ),
        durationSeconds = 3.0f,
        loopMode = LoopMode.LOOP,
        motionCurve = MotionCurve.SLOW_DOWN_FAST_UP,
        exerciseFamily = "squats",
        support = SupportDefinition(
            pivot = PivotType.FEET,
            contacts = setOf(
                SupportContact(SupportPoint.LEFT_FOOT),
                SupportContact(SupportPoint.RIGHT_FOOT)
            )
        )
    )
}
