package com.monkfitness.app.character

import com.monkfitness.app.animation.AnimationRegistry
import com.monkfitness.app.animation.PoseContext
import com.monkfitness.app.animation.Side
import com.monkfitness.app.animation.SkeletonDefinition
import com.monkfitness.app.animation.SkeletonPipeline
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * A push-up is done on planted palms, and a palm on the floor is a wrist held near its end range —
 * never past it.
 *
 * The prone push-up used to author its trunk's 90-degree frame roll on the CHEST while the pelvis
 * stayed upright. The range pass read that lumbopelvic angle as 45 degrees of spinal flexion over the
 * cap, corrected it on every frame, and dragged the planted hands 0.41 m off the floor doing it; the
 * hand finished the clamp at 115-166 degrees of wrist extension, far past anything a wrist does. With
 * the trunk's frame on the pelvis and the head's gaze in the chest's frame, both joints keep their
 * range and the contacts do not move.
 */
class PushUpWristRomTest {

    private val definition = SkeletonDefinition.MONK
    private val unitsPerMetre = X1Bind.unitsPerMetre(definition)
    private val rom = RomProfile.forPreset(CharacterPreset.MONK)
    private val rig = GltfRig.parse(
        File("src/main/assets/" + CharacterPreset.MONK.bodyAssetPath).readBytes()
    )

    @Test
    fun plantedPushUpsCarryNoRangeExcessOnEitherWrist() {
        var frames = 0
        for (id in listOf("pushup_standard", "pushup_diamond")) {
            val builder = AnimationRegistry.get(id)!!
            val solver = BiomechanicsSolver(rig, rom, BodyCapsuleSet.forPreset(CharacterPreset.MONK), floorY = 0f)
            val retargeter = PoseRetargeter(
                rig, MonkJointResolver.resolve(rig), BoneMap.basis, definition, solver
            )
            val pipeline = SkeletonPipeline(definition)
            val environment = builder.metadata.environment
            val supported = builder.metadata.support.supportPoints
            fun frame(progress: Float) = pipeline.produceFrame(
                builder.build(PoseContext(progress, Side.RIGHT, definition, 0.0166f, 2500f)),
                environment, supported
            ).pose
            repeat(WARM_UP) { frame(0.3f) }

            for (step in 0..STEPS) {
                val progress = step.toFloat() / STEPS
                val pose = frame(progress)
                retargeter.boneMatrices(pose, unitsPerMetre)
                frames++
                assertEquals(
                    "$id at $progress: a planted push-up is inside every range; the worst it reports " +
                        "is ${solver.report.worstRomExcessDegrees} degrees",
                    0f, solver.report.worstRomExcessDegrees, EXCESS_TOLERANCE
                )
                for (wrist in listOf("LeftHand", "RightHand")) {
                    val angle = solver.jointAngleDegrees(wrist, retargeter.worldRotations, retargeter.worldPositions)
                    val limit = rom.limit(wrist)!!.maxAngleDegrees
                    assertTrue(
                        "$id at $progress: $wrist is drawn at $angle degrees against its $limit cap",
                        angle <= limit + EXCESS_TOLERANCE
                    )
                }
            }
        }
        assertTrue("anti-vacuity: the sweep covered both push-ups on every phase (measured $frames)", frames >= 22)
    }

    private companion object {
        const val STEPS = 10
        const val WARM_UP = 11
        const val EXCESS_TOLERANCE = 1e-3f
    }
}
