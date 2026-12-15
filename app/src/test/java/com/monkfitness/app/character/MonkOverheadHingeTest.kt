package com.monkfitness.app.character

import com.monkfitness.app.animation.PoseContext
import com.monkfitness.app.animation.Side
import com.monkfitness.app.animation.SkeletonDefinition
import com.monkfitness.app.animation.SkeletonPipeline
import com.monkfitness.app.animation.SkeletonPose
import com.monkfitness.app.poses.PoseRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * The overhead arms of a jumping jack are aimed at points fixed in the chest frame, so their elbow
 * bend plane is nowhere near the bind's lateral plane. The hinge allowance has to carry that swing;
 * a fixed allowance rolled each forearm 84 degrees and pushed the hands from 587 mm to 1207 mm apart.
 */
class MonkOverheadHingeTest {

    private val preset = CharacterPreset.MONK

    @Test
    fun overheadJackKeepsTheHandsWhereThePosePutThem() {
        val rig = GltfRig.parse(File("src/main/assets/${preset.bodyAssetPath}").readBytes())
        val solver = BiomechanicsSolver(
            rig, RomProfile.forPreset(preset), BodyCapsuleSet.forPreset(preset), floorY = 0f
        )
        val raw = retarget(rig, null)
        val solved = retarget(rig, solver)
        val jack = frame(rig, raw, solved, "jumping_jack_standard", 0.35f)

        val left = rig.nodeByName("LeftHand")!!
        val right = rig.nodeByName("RightHand")!!
        val rawHands = separation(raw.worldPositions, left, right)
        val solvedHands = separation(solved.worldPositions, left, right)

        val plane = solver.hingePlaneDeviationDegrees(
            "LeftForeArm", raw.worldRotations, raw.worldPositions
        )
        val slack = solver.hingePlaneSlackDegrees("LeftForeArm", raw.worldRotations, raw.worldPositions)
        println(
            "AUDIT jack@${jack.progress}: raw hands=${"%.1f".format(rawHands * 1000)}mm " +
                "solved hands=${"%.1f".format(solvedHands * 1000)}mm " +
                "elbow plane=${"%.2f".format(plane)}deg slack=${"%.2f".format(slack)}deg " +
                "romCorrections=${solver.report.romCorrections}"
        )

        assertTrue(
            "anti-vacuity: the pose's own elbow plane must be far from the bind plane (${plane} deg)",
            plane > 75f && plane < 90f
        )
        assertTrue("the raised arm must be inside the hinge allowance it publishes", plane <= slack)
        assertEquals("no elbow may be re-aimed at the top of a jack", 0, solver.report.romCorrections)
        // Scapulohumeral coupling intentionally lifts the shoulder target on a reach, so the
        // authored hand separation now carries that extra girdle motion too.
        assertTrue(
            "the authored hand separation must be the monk's own (${rawHands * 1000} mm)",
            rawHands in 0.48f..0.62f
        )
        assertTrue(
            "the solved hands must stay within 15% of the authored ${"%.1f".format(rawHands * 1000)} mm, " +
                "was ${"%.1f".format(solvedHands * 1000)} mm",
            abs(solvedHands - rawHands) <= rawHands * 0.15f
        )
    }

    @Test
    fun diamondPushUpStaysCollisionFree() {
        val rig = GltfRig.parse(File("src/main/assets/${preset.bodyAssetPath}").readBytes())
        val solver = BiomechanicsSolver(
            rig, RomProfile.forPreset(preset), BodyCapsuleSet.forPreset(preset), floorY = 0f
        )
        val raw = retarget(rig, null)
        val solved = retarget(rig, solver)
        val diamond = frame(rig, raw, solved, "pushup_diamond", 0.79f)
        val depth = solver.deepestPenetration(solved.worldRotations, solved.worldPositions)
        val pair = solver.deepestPenetrationPair(solved.worldRotations, solved.worldPositions)
        println(
            "AUDIT diamond@${diamond.progress}: capsule penetration=${"%.3f".format(depth * 1000)}mm ($pair)"
        )
        assertTrue("the diamond push-up must not overlap a capsule pair ($pair)", depth <= 0.0005f)
    }

    private class Frame(val progress: Float)

    private fun retarget(rig: GltfRig, solver: BiomechanicsSolver?): PoseRetargeter =
        PoseRetargeter(rig, MonkJointResolver.resolve(rig), BoneMap.basis, preset.bindDefinition, solver)

    /** Warms the pose up exactly as the renderer does, then retargets the frame both ways. */
    private fun frame(
        rig: GltfRig,
        raw: PoseRetargeter,
        solved: PoseRetargeter,
        id: String,
        progress: Float
    ): Frame {
        val config = PoseRegistry.getPoseConfig(id) ?: error("the corpus must carry $id")
        val builder = config.builder
        val pipeline = SkeletonPipeline(SkeletonDefinition.DEFAULT_ADULT)
        fun context(value: Float) = PoseContext(
            value, Side.RIGHT, SkeletonDefinition.DEFAULT_ADULT, 0.0166f, 2500f
        )
        repeat(11) {
            pipeline.produceFrame(builder.build(context(0.3f)), builder.metadata.environment, builder.metadata.support.supportPoints)
        }
        val produced = pipeline.produceFrame(
            builder.build(context(progress)), builder.metadata.environment, builder.metadata.support.supportPoints
        ).pose
        val pose = SkeletonPose().apply { copyFrom(produced) }
        val unitsPerMetre = X1Bind.unitsPerMetre(SkeletonDefinition.DEFAULT_ADULT)
        raw.boneMatrices(pose, unitsPerMetre)
        solved.boneMatrices(pose, unitsPerMetre)
        return Frame(progress)
    }

    private fun separation(positions: Array<FloatArray>, a: Int, b: Int): Float {
        val dx = positions[a][0] - positions[b][0]
        val dy = positions[a][1] - positions[b][1]
        val dz = positions[a][2] - positions[b][2]
        return sqrt(dx * dx + dy * dy + dz * dz)
    }
}
