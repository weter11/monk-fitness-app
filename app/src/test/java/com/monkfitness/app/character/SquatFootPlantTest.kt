package com.monkfitness.app.character

import com.monkfitness.app.animation.AnimationRegistry
import com.monkfitness.app.animation.Joint
import com.monkfitness.app.animation.PoseContext
import com.monkfitness.app.animation.Side
import com.monkfitness.app.animation.SkeletonDefinition
import com.monkfitness.app.animation.SkeletonPipeline
import com.monkfitness.app.animation.SkeletonPose
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * A squat's feet are the fixed end of a closed chain. The pelvis may only descend as far as the legs
 * can still fold, and the reach correction may only lift an ankle, never swing it outwards: the old
 * radial projection answered a too-deep pelvis by sliding both ankles down and apart, which is what
 * read as the feet skating at the bottom of the rep.
 */
class SquatFootPlantTest {

    private val definition = SkeletonDefinition.MONK
    private val unitsPerMetre = X1Bind.unitsPerMetre(definition)

    /** A millimetre in engine units: the drift budget, expressed the way the pose authors space. */
    private val millimetre = unitsPerMetre / 1000f

    @Test
    fun theAirSquatKeepsBothAnklesWhereItPlantedThem() {
        val builder = AnimationRegistry.get("squat_standard")!!
        val pipeline = SkeletonPipeline(definition)
        val environment = builder.metadata.environment
        val supported = builder.metadata.support.supportPoints
        fun frame(progress: Float): SkeletonPose = pipeline.produceFrame(
            builder.build(PoseContext(progress, Side.RIGHT, definition, 0.0166f, 2500f)),
            environment, supported
        ).pose

        // The engine's cold-start fixed point: only warmed frames carry the settled pelvis.
        repeat(WARM_UP) { frame(0.3f) }

        val plantedZ = floatArrayOf(0f, 0f)
        val plantedX = floatArrayOf(0f, 0f)
        val plantedToeX = floatArrayOf(0f, 0f)
        val plantedToeZ = floatArrayOf(0f, 0f)
        var drift = 0f
        var driftX = 0f
        var toeDrift = 0f
        var lowest = Float.MAX_VALUE
        var phases = 0
        for (step in 0..STEPS) {
            val progress = step.toFloat() / STEPS
            val pose = frame(progress)
            val ankles = listOf(Joint.ANKLE_F, Joint.ANKLE_B)
            val toes = listOf(Joint.TOE_F, Joint.TOE_B)
            for ((side, joint) in ankles.withIndex()) {
                val ankle = pose.getJoint(joint)
                if (progress == 0f) {
                    plantedZ[side] = ankle.z
                    plantedX[side] = ankle.x
                }
                drift = maxOf(drift, abs(ankle.z - plantedZ[side]))
                driftX = maxOf(driftX, abs(ankle.x - plantedX[side]))
                lowest = minOf(lowest, ankle.y)
            }
            for ((side, joint) in toes.withIndex()) {
                val toe = pose.getJoint(joint)
                if (progress == 0f) {
                    plantedToeX[side] = toe.x
                    plantedToeZ[side] = toe.z
                }
                toeDrift = maxOf(
                    toeDrift,
                    abs(toe.x - plantedToeX[side]),
                    abs(toe.z - plantedToeZ[side])
                )
            }
            phases++
        }
        assertTrue(
            "the ankles slid ${drift / millimetre} mm laterally over $phases phases; a planted foot is fixed",
            drift <= 2f * millimetre
        )
        assertTrue(
            "the ankles slid ${driftX / millimetre} mm front-to-back over $phases phases; a planted foot is fixed",
            driftX <= 2f * millimetre
        )
        assertTrue(
            "the soles yawed ${toeDrift / millimetre} mm on the floor over $phases phases; " +
                "knee tracking must not pivot a planted foot",
            toeDrift <= 2f * millimetre
        )
        assertTrue(
            "an ankle reached ${lowest} but the floor plant is ${ANKLE_HEIGHT}: the foot went through it",
            lowest >= ANKLE_HEIGHT - 1e-3f
        )
    }

    @Test
    fun theDescentStopsAtTheFoldedLegsReachInsteadOfDraggingTheFeet() {
        val builder = AnimationRegistry.get("squat_standard")!!
        val pipeline = SkeletonPipeline(definition)
        val environment = builder.metadata.environment
        val supported = builder.metadata.support.supportPoints
        fun frame(progress: Float): SkeletonPose = pipeline.produceFrame(
            builder.build(PoseContext(progress, Side.RIGHT, definition, 0.0166f, 2500f)),
            environment, supported
        ).pose
        repeat(WARM_UP) { frame(0.3f) }

        val bottom = frame(1f)
        val hip = bottom.getJoint(Joint.HIP_F)
        val ankle = bottom.getJoint(Joint.ANKLE_F)
        val reach = kotlin.math.sqrt(
            (hip.x - ankle.x) * (hip.x - ankle.x) +
                (hip.y - ankle.y) * (hip.y - ankle.y) +
                (hip.z - ankle.z) * (hip.z - ankle.z)
        )
        val folded = com.monkfitness.app.animation.SkeletonMath.minReach(
            definition.thighLength, definition.shinLength, definition.legIKConstraint
        )
        assertTrue(
            "the bottom of the squat folds the leg to $reach, under the chain's $folded minimum: the " +
                "pelvis was allowed past the point the leg can hold a planted foot",
            reach >= folded - 1e-2f
        )
    }

    private companion object {
        const val STEPS = 20
        const val WARM_UP = 11

        /** The ankle pivot height every grounded variant authors: the floor plus the foot. */
        const val ANKLE_HEIGHT = 25f
    }
}
