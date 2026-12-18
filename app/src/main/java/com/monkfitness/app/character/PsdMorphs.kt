package com.monkfitness.app.character

import com.monkfitness.app.animation.Joint
import com.monkfitness.app.animation.PoseMetadata
import com.monkfitness.app.animation.SkeletonPose
import kotlin.math.PI
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.min

/**
 * Per-frame corrective and active muscular PSD morph weights.
 *
 * All weights are computed from the solved pose's real joint angles (elbow, knee, hip, humeral
 * adduction) and the exercise family's loading profile, so the body's corrective targets fire from
 * the actual motion rather than from an animation playback flag. Every offset is in `0..1`; the
 * muscle and joint targets are written to the pose slots only and never touch the five shape slots
 * owned by [Morphology].
 */
object PsdMorphs {

    /** Maximum radial compensation baked into the elbow and knee targets (130° LBS loss). */
    private const val JOINT_K_MAX = 1.36f
    private const val JOINT_MAX_FLEX_DEGREES = 130f
    /** Elbow target is authored for the 100-degree plateau; 1/cos(50°) - 1. */
    private const val ELBOW_K_MAX = 0.5563f
    private const val ELBOW_MAX_FLEX_DEGREES = 100f
    private const val LOWERED_START_DEGREES = 25f
    private const val LOWERED_FULL_DEGREES = 12f

    private data class Load(val arm: Float, val leg: Float, val core: Float)

    private val NO_LOAD = Load(0f, 0f, 0f)

    private fun loadFor(family: String): Load = when (family) {
        "push-up" -> Load(arm = 1.0f, leg = 0.45f, core = 1.0f)
        "vertical_pull" -> Load(arm = 1.0f, leg = 0.40f, core = 0.85f)
        "bar_support" -> Load(arm = 0.9f, leg = 0.35f, core = 0.85f)
        "squats" -> Load(arm = 0.35f, leg = 1.0f, core = 0.95f)
        "lunges" -> Load(arm = 0.35f, leg = 0.95f, core = 0.9f)
        "step_ups" -> Load(arm = 0.35f, leg = 0.9f, core = 0.85f)
        "wall_sit" -> Load(arm = 0.25f, leg = 0.9f, core = 0.8f)
        "horse_stance" -> Load(arm = 0.4f, leg = 0.85f, core = 0.85f)
        "plank" -> Load(arm = 0.75f, leg = 0.45f, core = 1.0f)
        "jumping_jacks" -> Load(arm = 0.35f, leg = 0.55f, core = 0.5f)
        "posture" -> Load(arm = 0.5f, leg = 0.0f, core = 0.5f)
        else -> NO_LOAD
    }

    /**
     * Writes the pose-driven target slots into [out] without touching shape slots `0..4`.
     * [progress] is the authored cycle fraction (0 = locked-out start, 0.5 = mid-rep bottom).
     */
    fun writeWeights(
        out: FloatArray,
        count: Int,
        pose: SkeletonPose,
        metadata: PoseMetadata,
        progress: Float
    ): Int {
        val written = min(min(count, out.size), Morphology.TARGETS)
        if (written <= Morphology.ARM_LOWERED) return written
        for (slot in Morphology.ARM_LOWERED until written) out[slot] = 0f

        val joints = pose.joints
        val shoulders = listOf(Joint.SHOULDER_A, Joint.SHOULDER_P)
        val elbows = listOf(Joint.ELBOW_A, Joint.ELBOW_P)
        val wrists = listOf(Joint.WRIST_A, Joint.WRIST_P)
        val hips = listOf(Joint.HIP_F, Joint.HIP_B)
        val knees = listOf(Joint.KNEE_F, Joint.KNEE_B)
        val ankles = listOf(Joint.ANKLE_F, Joint.ANKLE_B)

        // ---- arm_lowered: humeral adduction below the A-pose shelf, averaged both sides
        val torsoDown = direction(joints[Joint.CHEST.index], joints[Joint.PELVIS.index])
        var lowered = 0f
        for (i in 0 until 2) {
            val arm = direction(joints[shoulders[i].index], joints[elbows[i].index])
            val abduction = angleDegrees(arm, torsoDown)
            lowered += 1f - smoothstep(LOWERED_FULL_DEGREES, LOWERED_START_DEGREES, abduction)
        }
        val armLowered = (lowered / 2f).coerceIn(0f, 1f)

        // ---- elbow flexion + knee/hip flexion from real joint geometry
        var elbowFlexDeg = 0f
        for (i in 0 until 2) {
            val interior = interiorAngleDegrees(
                joints[shoulders[i].index], joints[elbows[i].index], joints[wrists[i].index]
            )
            elbowFlexDeg = maxOf(elbowFlexDeg, 180f - interior)
        }
        var kneeFlexDeg = 0f
        var hipFlexDeg = 0f
        val torsoUp = direction(joints[Joint.PELVIS.index], joints[Joint.CHEST.index])
        for (i in 0 until 2) {
            val kneeInterior = interiorAngleDegrees(
                joints[hips[i].index], joints[knees[i].index], joints[ankles[i].index]
            )
            kneeFlexDeg = maxOf(kneeFlexDeg, 180f - kneeInterior)
            val thigh = direction(joints[hips[i].index], joints[knees[i].index])
            val hip = 180f - angleDegrees(thigh, torsoUp)
            hipFlexDeg = maxOf(hipFlexDeg, hip)
        }

        val elbowAct = jointCompensation(elbowFlexDeg, ELBOW_K_MAX, ELBOW_MAX_FLEX_DEGREES)
        val kneeAct = jointCompensation(kneeFlexDeg)
        // Hip crease is deliberately shallower than the knee target; it shares the same weight so
        // the authored amplitude is normalised to a 110° hip fold.
        val hipAct = (hipFlexDeg / 110f).coerceIn(0f, 1f) * 0.85f
        val kneeHipAct = maxOf(kneeAct, hipAct)

        // ---- active muscular targets from family load + joint angles
        val load = loadFor(metadata.exerciseFamily)
        val bicepsBell = smoothstep(25f, 100f, elbowFlexDeg)
        val tricepsBell = 1f - smoothstep(8f, 45f, elbowFlexDeg)
        val armAct = load.arm * maxOf(bicepsBell, tricepsBell).coerceIn(0f, 1f)

        val quadsBell = smoothstep(20f, 100f, kneeFlexDeg)
        val gluteLockout = 1f - smoothstep(8f, 35f, kneeFlexDeg)
        // Isometric leg work in a plank / push-up is a mild quadriceps hold even at near-straight knees.
        val legAct = load.leg * maxOf(quadsBell, gluteLockout * 0.85f, 0.25f).coerceIn(0f, 1f)

        val coreBrace = 0.62f + 0.38f * smoothstep(20f, 90f, hipFlexDeg)
        val absAct = load.core * coreBrace.coerceIn(0f, 1f)

        // Phase gating keeps the active muscle weights smooth at the lockout/bottom pauses: the
        // family load is constant through the rep, and phase only trims a few percent at the turns.
        val phase = progress.coerceIn(0f, 1f)
        val phasePulse = if (metadata.exerciseFamily.isEmpty()) 0f else
            0.92f + 0.08f * kotlin.math.sin((phase * PI).toFloat())

        write(out, written, Morphology.ARM_LOWERED, armLowered)
        write(out, written, Morphology.JOINT_ELBOW_FLEX, elbowAct)
        write(out, written, Morphology.JOINT_KNEE_HIP_FLEX, kneeHipAct)
        write(out, written, Morphology.MUSCLE_BICEPS_TRICEPS, (armAct * phasePulse).coerceIn(0f, 1f))
        write(out, written, Morphology.MUSCLE_QUADS_CALVES_GLUTES, (legAct * phasePulse).coerceIn(0f, 1f))
        write(out, written, Morphology.MUSCLE_ABS_CORE, (absAct * phasePulse).coerceIn(0f, 1f))
        return written
    }

    private fun write(out: FloatArray, count: Int, slot: Int, value: Float) {
        if (slot < count) out[slot] = value.coerceIn(0f, 1f)
    }

    /**
     * LBS cross-section loss at a two-bone joint is `cos(theta/2)` at a 50/50 weight; the target's
     * radial delta is authored at [JOINT_K_MAX], so the weight is the fraction of that maximum
     * needed to restore rest thickness at the current flexion angle.
     */
    private fun jointCompensation(
        flexDegrees: Float,
        kMax: Float = JOINT_K_MAX,
        maxFlexDegrees: Float = JOINT_MAX_FLEX_DEGREES
    ): Float {
        if (flexDegrees <= 1f) return 0f
        val clamped = min(flexDegrees, maxFlexDegrees)
        val needed = 1f / cos((clamped * 0.5f) * (PI.toFloat() / 180f)) - 1f
        return (needed / kMax).coerceIn(0f, 1f)
    }

    private fun direction(a: com.monkfitness.app.animation.Vector3, b: com.monkfitness.app.animation.Vector3):
        com.monkfitness.app.animation.Vector3 {
        val x = b.x - a.x
        val y = b.y - a.y
        val z = b.z - a.z
        val len = kotlin.math.sqrt(x * x + y * y + z * z)
        return if (len < 1e-6f) com.monkfitness.app.animation.Vector3(0f, -1f, 0f)
        else com.monkfitness.app.animation.Vector3(x / len, y / len, z / len)
    }

    private fun angleDegrees(a: com.monkfitness.app.animation.Vector3, b: com.monkfitness.app.animation.Vector3): Float {
        val dot = (a.x * b.x + a.y * b.y + a.z * b.z).coerceIn(-1f, 1f)
        return acos(dot) * (180f / PI.toFloat())
    }

    private fun interiorAngleDegrees(
        a: com.monkfitness.app.animation.Vector3,
        at: com.monkfitness.app.animation.Vector3,
        b: com.monkfitness.app.animation.Vector3
    ): Float = angleDegrees(direction(at, a), direction(at, b))

    private fun smoothstep(e0: Float, e1: Float, x: Float): Float {
        if (e0 == e1) return if (x <= e0) 0f else 1f
        val t = ((x - e0) / (e1 - e0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }
}
