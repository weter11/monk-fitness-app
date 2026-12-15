package com.monkfitness.app.poses

import com.monkfitness.app.animation.CameraDefinition
import com.monkfitness.app.animation.Joint
import com.monkfitness.app.animation.PoseBuilder
import com.monkfitness.app.animation.PoseContext
import com.monkfitness.app.animation.PoseMetadata
import com.monkfitness.app.animation.PostureIntent
import com.monkfitness.app.animation.SkeletonFactory
import com.monkfitness.app.animation.SkeletonPose
import com.monkfitness.app.animation.SkeletonPose.IntentBuilder
import com.monkfitness.app.animation.Vector3
import java.lang.Math.toRadians
import kotlin.math.cos
import kotlin.math.sin

/**
 * The frame the customizer shows while the exercise is paused: the rig's own plumb stand.
 *
 * A paused exercise cannot supply it. The squat family plants the ankle at the chain's 0.98
 * extension cap, and 2% off full extension bends the knee ~23 degrees — that is the flexed-knee,
 * hips-back stance the paused preview was showing, not a fault in the exercise's own motion. This
 * pose authors the bind directly: ankles under the knees, knees under the hips, every axial joint on
 * the midline, head level. Pausing to look at the body or the garment therefore shows the body, and
 * playing resumes the exercise. Ankle mobility and the calf stretch keep their own poses and tests.
 */
class StandingPreviewPose : PoseBuilder {

    override val metadata = PoseMetadata(camera = CameraDefinition.DEFAULT)

    private val nodes = SkeletonFactory.createStandardSkeleton()
    private val buffer = SkeletonPose()

    override fun build(context: PoseContext): SkeletonPose {
        val def = context.definition
        IntentBuilder(buffer).reset()
        // CUSTOM, deliberately: this pose authors the full local chain itself (the bind stance the
        // body asset is skinned in), so the ConstraintSolver must not re-settle it. A STANDING
        // intent runs the solver's root/arm settling over the authored frame and shears the arms
        // off bind (one side re-posed, the other left authored), which also tears the garment
        // against the body. Contact-less + CUSTOM is the pipeline's documented pass-through.
        IntentBuilder(buffer).posture(PostureIntent.Kind.CUSTOM)
        val n = nodes

        // Pelvis at the engine's rest height, the same constant every exercise pose authors
        // (BaseSquatPose's standH): at zero the solver's ground pass lifts the retargeted body
        // by the full leg length, while the framer samples this pose unlifted and aims ~0.9 m
        // below the rendered figure, cropping the head out of the paused preview.
        val restHeight = def.shinLength + def.thighLength + 25f
        n.pelvis.localPosition.set(0f, restHeight, 0f)
        n.lumbar.localPosition.set(0f, 0f, 0f)
        n.chest.localPosition.set(0f, def.torsoLength, 0f)
        n.neck.localPosition.set(0f, def.neckLength, 0f)
        n.head.localPosition.set(0f, def.headOffset, 0f)

        for (front in listOf(true, false)) {
            val lateral = if (front) -1f else 1f
            val hip = if (front) n.hipF else n.hipB
            val knee = if (front) n.kneeF else n.kneeB
            val ankle = if (front) n.ankleF else n.ankleB
            val heel = if (front) n.heelF else n.heelB
            val toe = if (front) n.toeF else n.toeB
            hip.localPosition.set(0f, 0f, lateral * def.hipWidth)
            knee.localPosition.set(0f, -def.thighLength, 0f)
            ankle.localPosition.set(0f, -def.shinLength, 0f)
            heel.localPosition.set(-def.foot.footLength * def.foot.heelRatio, 0f, 0f)
            toe.localPosition.set(def.foot.footLength * def.foot.toeRatio, 0f, 0f)
        }

        val abduction = toRadians(STANDING_ABDUCTION_DEGREES.toDouble())
        val cosA = cos(abduction).toFloat()
        val sinA = sin(abduction).toFloat()
        // Physiological carrying angle: the forearm leaves the upper-arm line 9 degrees forward,
        // the elbow's rest angle, symmetric on both sides so the stand stays plumb.
        val flexion = toRadians(9.0)
        val cosF = cos(flexion).toFloat()
        val sinF = sin(flexion).toFloat()
        for (left in listOf(true, false)) {
            val lateral = if (left) -1f else 1f
            val clavicle = if (left) n.clavicleA else n.clavicleP
            val scapula = if (left) n.scapulaA else n.scapulaP
            val shoulder = if (left) n.shoulderA else n.shoulderP
            val elbow = if (left) n.elbowA else n.elbowP
            val hand = if (left) n.handA else n.handP
            val palm = if (left) n.palmA else n.palmP
            val knuckles = if (left) n.knucklesA else n.knucklesP
            val fingertips = if (left) n.fingertipsA else n.fingertipsP
            clavicle.localPosition.set(0f, 0f, 0f)
            scapula.localPosition.set(0f, 0f, 0f)
            shoulder.localPosition.set(0f, 0f, lateral * def.shoulderWidth)
            elbow.localPosition.set(0f, -def.upperArmLength * cosA, lateral * def.upperArmLength * sinA)
            // Forearm direction: the abduction line rotated forward (+X) by the carrying angle.
            val fx = sinF
            val fy = -cosA * cosF
            val fz = lateral * sinA * cosF
            hand.localPosition.set(fx * def.forearmLength, fy * def.forearmLength, fz * def.forearmLength)
            palm.localPosition.set(fx * def.hand.palmLength * 0.5f, fy * def.hand.palmLength * 0.5f,
                fz * def.hand.palmLength * 0.5f)
            knuckles.localPosition.set(fx * def.hand.palmLength * 0.5f, fy * def.hand.palmLength * 0.5f,
                fz * def.hand.palmLength * 0.5f)
            fingertips.localPosition.set(fx * def.hand.fingerLength, fy * def.hand.fingerLength,
                fz * def.hand.fingerLength)
        }

        n.roots.forEach { it.updateWorldTransforms(Vector3(0f, 0f, 0f), com.monkfitness.app.animation.JointRotation()) }
        SkeletonPose.fromHierarchy(n.roots, buffer)
        buffer.getJoint(Joint.WRIST_A).set(buffer.getJoint(Joint.HAND_A))
        buffer.getJoint(Joint.WRIST_P).set(buffer.getJoint(Joint.HAND_P))
        return buffer
    }

    companion object {
        /**
         * Humeral abduction of the paused stand: arms hang 11° off the torso line, matching the
         * squat family's standing phase. This is below the ~25° adduction threshold where the
         * retargeter depresses the clavicle, so the preview shows believable sloped shoulders.
         * The 41.1247° bind definitions stay untouched.
         */
        const val STANDING_ABDUCTION_DEGREES = 11.0
    }
}
