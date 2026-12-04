package com.monkfitness.app.character

/**
 * One joint's physiological range, measured the way a goniometer measures it: the angle between the
 * bone and the bone it hangs from, optionally restricted to a single plane.
 *
 * A hinge keeps the bone in its flexion plane, folds one way only and never past [maxAngleDegrees];
 * a ball joint is a cone of the same magnitude in every direction. Expressing the limit on the joint
 * *angle* rather than on quaternion components is what makes the bounds readable: the retarget aims
 * each bone independently, so a bone's roll about its own axis is arbitrary and any component-wise
 * reading of a parent-relative rotation mixes flexion with that arbitrary roll.
 */
class JointRom(
    val maxAngleDegrees: Float,
    val hinge: Boolean = false,
    /** Which axis of the parent's frame the hinge folds about. */
    val hingeAxis: Axis = Axis.X,
    /** How far a hinge may leave its plane. Real knees and elbows have millimetres of play, not degrees. */
    val planeSlackDegrees: Float = 0f
) {
    enum class Axis { X, Y, Z }
}

/**
 * The 34-bone rig's ranges, keyed by rig bone name, plus the bone each joint is measured against.
 *
 * The reference is not the rig's parent: the clavicle is zero-length and the scapula's bone is the
 * lateral link that carries the glenoid, so measuring the humerus against the scapula reports the
 * girdle's own excursion as shoulder rotation (measured up to 172 degrees on this rig). Measuring it
 * against the thorax is both the anatomical reference and the frame-stable one.
 */
class RomProfile(
    val limits: Map<String, JointRom>,
    val reference: Map<String, String>
) {
    fun limit(bone: String): JointRom? = limits[bone]
    fun referenceOf(bone: String): String? = reference[bone]

    companion object {

        fun forPreset(preset: CharacterPreset): RomProfile =
            if (preset == CharacterPreset.FEMALE_ATHLETIC) FEMALE else MALE

        private val REFERENCE: Map<String, String> = mapOf(
            "Spine" to "Hips", "Chest" to "Spine", "Neck" to "Chest", "Head" to "Neck",
            "LeftShoulder" to "Chest", "LeftScapula" to "Chest", "LeftArm" to "Chest",
            "LeftForeArm" to "LeftArm", "LeftHand" to "LeftForeArm",
            "RightShoulder" to "Chest", "RightScapula" to "Chest", "RightArm" to "Chest",
            "RightForeArm" to "RightArm", "RightHand" to "RightForeArm",
            "LeftUpLeg" to "Hips", "LeftLeg" to "LeftUpLeg", "LeftFoot" to "LeftLeg",
            "LeftToeBase" to "LeftFoot",
            "RightUpLeg" to "Hips", "RightLeg" to "RightUpLeg", "RightFoot" to "RightLeg",
            "RightToeBase" to "RightFoot"
        )

        private fun profile(hip: Float, shoulder: Float) = RomProfile(
            mapOf(
                "Hips" to JointRom(35f),
                "Spine" to JointRom(45f),
                "Chest" to JointRom(40f),
                "Neck" to JointRom(45f),
                "Head" to JointRom(30f),
                "HeadTop_End" to JointRom(0f),
                "LeftShoulder" to JointRom(40f),
                "RightShoulder" to JointRom(40f),
                "LeftScapula" to JointRom(60f),
                "RightScapula" to JointRom(60f),
                "LeftArm" to JointRom(shoulder),
                "RightArm" to JointRom(shoulder),
                "LeftForeArm" to JointRom(ELBOW_FLEXION, hinge = true, planeSlackDegrees = 3f),
                "RightForeArm" to JointRom(ELBOW_FLEXION, hinge = true, planeSlackDegrees = 3f),
                "LeftHand" to JointRom(90f),
                "RightHand" to JointRom(90f),
                "LeftUpLeg" to JointRom(hip),
                "RightUpLeg" to JointRom(hip),
                "LeftLeg" to JointRom(KNEE_FLEXION, hinge = true, planeSlackDegrees = 3f),
                "RightLeg" to JointRom(KNEE_FLEXION, hinge = true, planeSlackDegrees = 3f),
                "LeftFoot" to JointRom(50f, hinge = true, planeSlackDegrees = 12f),
                "RightFoot" to JointRom(50f, hinge = true, planeSlackDegrees = 12f),
                // A toe is a leaf, so its bone is the link it hangs from and the measured angle is
                // its deviation from the foot's long axis: neutral reads 0, and 60 degrees is
                // dorsiflexion past neutral rather than a 90-degree rest offset.
                "LeftToeBase" to JointRom(60f, hinge = true, planeSlackDegrees = 5f),
                "RightToeBase" to JointRom(60f, hinge = true, planeSlackDegrees = 5f),
                "LeftHandThumb" to JointRom(0f), "LeftHandIndex" to JointRom(0f),
                "LeftHandMiddle" to JointRom(0f), "LeftHandRing" to JointRom(0f),
                "LeftHandPinky" to JointRom(0f),
                "RightHandThumb" to JointRom(0f), "RightHandIndex" to JointRom(0f),
                "RightHandMiddle" to JointRom(0f), "RightHandRing" to JointRom(0f),
                "RightHandPinky" to JointRom(0f),
                // The distal digit joints have no engine joint and no reference bone: a 0-degree row
                // names them (so coverage can tell "undeclared" from "unmapped") without clamping a
                // grip pose the spring pass writes into them.
                "LeftHandThumb2" to JointRom(0f),
                "LeftHandIndex2" to JointRom(0f), "LeftHandIndex3" to JointRom(0f),
                "LeftHandMiddle2" to JointRom(0f), "LeftHandMiddle3" to JointRom(0f),
                "LeftHandRing2" to JointRom(0f), "LeftHandRing3" to JointRom(0f),
                "LeftHandPinky2" to JointRom(0f), "LeftHandPinky3" to JointRom(0f),
                "RightHandThumb2" to JointRom(0f),
                "RightHandIndex2" to JointRom(0f), "RightHandIndex3" to JointRom(0f),
                "RightHandMiddle2" to JointRom(0f), "RightHandMiddle3" to JointRom(0f),
                "RightHandRing2" to JointRom(0f), "RightHandRing3" to JointRom(0f),
                "RightHandPinky2" to JointRom(0f), "RightHandPinky3" to JointRom(0f)
            ),
            REFERENCE
        )

        /** Knee and elbow flexion: the range a healthy adult reaches with the heel or hand at the shoulder. */
        const val KNEE_FLEXION = 150f
        const val ELBOW_FLEXION = 150f

        val MALE: RomProfile = profile(hip = 120f, shoulder = 175f)
        val FEMALE: RomProfile = profile(hip = 125f, shoulder = 180f)

        const val DEG_TO_RAD: Float = 0.017453292f
        const val RAD_TO_DEG: Float = 57.29578f
    }
}
