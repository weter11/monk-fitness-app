package com.monkfitness.app.character

import com.monkfitness.app.animation.Joint
import com.monkfitness.app.animation.SkeletonPipeline
import com.monkfitness.app.animation.Vector3
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.asin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The standing frame of the squat family, as the avatar draws it: the trunk stacked over the pelvis
 * and the eyes on the horizon. The mesh carries its own thoracic volume, so a pose that is even a
 * few degrees extended reads as a barrel chest and a lifted chin; this gate keeps the standing end
 * of the spine at zero and measures the gaze on the Head bone rather than on the neck link.
 */
class StandingPostureTest {

    private val rig = RetargetFixtures.assetRig()
    private val bones = RetargetFixtures.boneByJoint(rig)

    private fun assertStanding(builderId: String) {
        val pose = RetargetFixtures.publishedPose(builderId, 0f)
        val pelvis = pose.getJoint(Joint.PELVIS)
        val chest = pose.getJoint(Joint.CHEST)
        val neck = pose.getJoint(Joint.NECK_END)
        val head = pose.getJoint(Joint.HEAD_POS)

        fun tilt(from: Vector3, to: Vector3) =
            Math.toDegrees(atan2((to.x - from.x).toDouble(), (to.y - from.y).toDouble())).toFloat()

        // Degrees of backward pitch in the published trunk: the pelvis-to-chest and chest-to-neck
        // segments are the rig's whole spine, and both are vertical in a neutral stand.
        assertEquals("$builderId pelvis->chest stands vertical", 0f, tilt(pelvis, chest), 1f)
        assertEquals("$builderId chest->neck stands vertical", 0f, tilt(chest, neck), 1f)
        assertEquals("$builderId neck->head stands vertical", 0f, tilt(neck, head), 1f)

        // The gaze is the Head bone's own forward axis, not the neck link: the link can be vertical
        // while a pitched chest carries the face upward with it.
        val retargeter = RetargetFixtures.retargeter(rig)
        val matrices = retargeter.boneMatrices(pose, RetargetFixtures.unitsPerMetre)
        val matrix = RetargetFixtures.boneMatrix(matrices, rig, Joint.HEAD_POS, bones)
        val forward = RetargetFixtures.direction(matrix, Vector3(0f, 0f, 1f))
        val elevation = Math.toDegrees(asin(forward.y.toDouble())).toFloat()
        assertTrue("$builderId gaze elevation $elevation deg is not horizontal", abs(elevation) < 2f)
    }

    private fun gazeElevation(builderId: String, progress: Float): Float {
        val pose = RetargetFixtures.publishedPose(builderId, progress)
        val retargeter = RetargetFixtures.retargeter(rig)
        val matrices = retargeter.boneMatrices(pose, RetargetFixtures.unitsPerMetre)
        val matrix = RetargetFixtures.boneMatrix(matrices, rig, Joint.HEAD_POS, bones)
        val forward = RetargetFixtures.direction(matrix, Vector3(0f, 0f, 1f))
        return Math.toDegrees(asin(forward.y.toDouble())).toFloat()
    }

    /** Degrees of forward lean of the pelvis->chest segment at a given rep phase. */
    private fun trunkTilt(builderId: String, progress: Float): Float {
        val pose = RetargetFixtures.publishedPose(builderId, progress)
        val pelvis = pose.getJoint(Joint.PELVIS)
        val chest = pose.getJoint(Joint.CHEST)
        return Math.toDegrees(atan2((chest.x - pelvis.x).toDouble(), (chest.y - pelvis.y).toDouble())).toFloat()
    }

    /** Degrees the neck->head link is off vertical (always a positive magnitude). */
    private fun neckTilt(builderId: String, progress: Float): Float {
        val pose = RetargetFixtures.publishedPose(builderId, progress)
        val neck = pose.getJoint(Joint.NECK_END)
        val head = pose.getJoint(Joint.HEAD_POS)
        return Math.toDegrees(atan2((head.x - neck.x).toDouble(), (head.y - neck.y).toDouble())).toFloat()
    }

    @Test
    fun theStandingSquatLooksStraightAhead() {
        assertStanding("squat_standard")
        assertStanding("squat_sumo")
        assertStanding("cossack_squat")
    }

    /**
     * During descent the old level-gaze held the neck-to-head link world-vertical at every phase, so
     * a forward-leaning thorax craned the cervical spine backward and pitched the chin sharply up.
     * Guard both deep-squat phases: the neck must follow the trunk (small cervical extension) and the
     * gaze must not crane upward. p = 0 itself is covered (and remains bit-identical) above.
     */
    @Test
    fun theSquatKeepsANeutralCervicalSpineAndNaturalGaze() {
        for (builderId in listOf("squat_standard", "squat_sumo", "cossack_squat")) {
            for (progress in floatArrayOf(0.5f, 1f)) {
                val trunk = trunkTilt(builderId, progress)
                val neck = neckTilt(builderId, progress)
                val extension = abs(neck - trunk)
                assertTrue(
                    "$builderId p=$progress craned the neck $extension degrees off the thoracic spine " +
                        "(neck $neck, trunk $trunk): the cervical spine must stay neutral",
                    extension <= 12f
                )
                val elevation = gazeElevation(builderId, progress)
                assertTrue(
                    "$builderId p=$progress gaze elevation $elevation deg cranes the chin upward: " +
                        "the gaze must stay natural (level or slightly down during descent)",
                    elevation <= 5f
                )
                assertTrue(
                    "$builderId p=$progress gaze elevation $elevation deg buries the chin in the chest",
                    elevation >= -40f
                )
            }
        }
    }
}
