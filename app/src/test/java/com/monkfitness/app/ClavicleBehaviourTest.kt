package com.monkfitness.app

import com.monkfitness.app.animation.*
import com.monkfitness.app.poses.BaseSquatPose
import org.junit.Assert.*
import org.junit.Test

/**
 * The clavicle was a dead node: CHEST -> CLAVICLE -> SCAPULA -> SHOULDER existed but no code ever
 * rotated the clavicle, so all girdle motion was carried by the scapula. This test proves the clavicle
 * now has a real, driven degree of freedom:
 *  1. [SkeletonMath.buildClavicularRotation] produces a genuine (non-identity) rotation for non-zero
 *     activation and is a no-op at zero activation.
 *  2. Applying a clavicular elevation to the clavicle node actually moves the shoulder (glenoid)
 *     through FK — i.e. the node is no longer a rigid pass-through.
 */
class ClavicleBehaviourTest {

    private val def = SkeletonDefinition.DEFAULT_ADULT
    private val zero = Vector3(0f, 0f, 0f)
    private val identity = JointRotation()

    @Test
    fun testBuildClavicularRotationProducesRealRotation() {
        val rot = JointRotation()
        SkeletonMath.buildClavicularRotation(1f, 0f, 0f, -1f, rot)
        assertTrue("non-zero clavicular activation must produce a real rotation", rot.angle > 1e-3f)
    }

    @Test
    fun testBuildClavicularRotationIsNoOpAtZeroActivation() {
        val rot = JointRotation()
        SkeletonMath.buildClavicularRotation(0f, 0f, 0f, -1f, rot)
        assertEquals("zero clavicular activation must be identity", 0f, rot.angle, 1e-5f)
    }

    @Test
    fun testClavicleElevationRaisesShoulderViaFK() {
        val nodes = SkeletonFactory.createStandardSkeleton()
        // Give the shoulder a realistic offset from the clavicle (through the scapula) so a
        // clavicular rotation actually displaces it via FK.
        nodes.chest.localPosition.set(0f, def.torsoLength, 0f)
        nodes.shoulderA.localPosition.set(0f, 0f, -def.shoulderWidth)

        // Neutral-clavicle baseline.
        nodes.roots.forEach { it.updateWorldTransforms(zero, identity) }
        val shoulderNeutralY = nodes.shoulderA.worldPosition.y

        // Drive a clavicular elevation and re-run FK.
        SkeletonMath.buildClavicularRotation(1f, 0f, 0f, -1f, nodes.clavicleA.localRotation)
        nodes.roots.forEach { it.updateWorldTransforms(zero, identity) }
        val shoulderElevatedY = nodes.shoulderA.worldPosition.y

        val dy = shoulderElevatedY - shoulderNeutralY
        assertTrue("clavicular elevation must raise the shoulder (glenoid) via FK", dy > 1f)
    }

    @Test
    fun testSquatClavicleDepressionLowersBothShoulders() {
        val nodes = SkeletonFactory.createStandardSkeleton()
        nodes.chest.localPosition.set(0f, def.torsoLength, 0f)
        nodes.shoulderA.localPosition.set(0f, 0f, -def.shoulderWidth)
        nodes.shoulderP.localPosition.set(0f, 0f, def.shoulderWidth)
        nodes.roots.forEach { it.updateWorldTransforms(zero, identity) }
        val neutralA = nodes.shoulderA.worldPosition.y
        val neutralP = nodes.shoulderP.worldPosition.y

        // The squat asks for a depression; the sign must take both glenoids away from the neck.
        // Elevation is an intensity (30 degrees per unit), so the degrees are converted, not passed
        // straight through -- the pose does the same.
        val depression = -BaseSquatPose.CLAVICLE_DEPRESSION_DEGREES * (Math.PI.toFloat() / 180f) /
            SkeletonMath.CLAVICLE_ELEVATION_TO_RAD
        SkeletonMath.buildClavicularRotation(depression, 0f, 0f, -1f, nodes.clavicleA.localRotation)
        SkeletonMath.buildClavicularRotation(depression, 0f, 0f, 1f, nodes.clavicleP.localRotation)
        nodes.roots.forEach { it.updateWorldTransforms(zero, identity) }

        val dropA = nodes.shoulderA.worldPosition.y - neutralA
        val dropP = nodes.shoulderP.worldPosition.y - neutralP
        assertTrue("left squat clavicle must lower the glenoid, got dy=$dropA", dropA < -1f)
        assertTrue("right squat clavicle must lower the glenoid, got dy=$dropP", dropP < -1f)
    }

    @Test
    fun testClavicleElevationIsSymmetricAcrossGirdles() {
        val nodes = SkeletonFactory.createStandardSkeleton()
        nodes.chest.localPosition.set(0f, def.torsoLength, 0f)
        nodes.shoulderA.localPosition.set(0f, 0f, -def.shoulderWidth)
        nodes.shoulderP.localPosition.set(0f, 0f, def.shoulderWidth)

        SkeletonMath.buildClavicularRotation(1f, 0f, 0f, -1f, nodes.clavicleA.localRotation)
        SkeletonMath.buildClavicularRotation(1f, 0f, 0f, 1f, nodes.clavicleP.localRotation)
        nodes.roots.forEach { it.updateWorldTransforms(zero, identity) }

        val dyA = nodes.shoulderA.worldPosition.y - def.torsoLength
        val dyP = nodes.shoulderP.worldPosition.y - def.torsoLength
        assertTrue("left clavicle elevation must raise the left shoulder, got dyA=$dyA", dyA > 1f)
        assertTrue("right clavicle elevation must raise the right shoulder, got dyP=$dyP", dyP > 1f)
    }
}
