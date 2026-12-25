package com.monkfitness.app.animation

/** Skeleton body proportions and anatomical metadata. */
interface SkeletonDefinition {
    val torsoLength: Float
    val neckLength: Float

    /**
     * Distance from the neck pivot to the head's pivot. Defaults to [neckLength] so a definition
     * that does not state one binds exactly where it always did.
     */
    val headOffset: Float get() = neckLength

    /**
     * Abduction of the arms in the bind stance, about the forward axis. Zero is arms-down, which is
     * the stance every body asset but the monk was generated in; the monk binds in MPFB's own A-pose
     * so its armpit surface keeps the slack the mesh was modelled with.
     */
    val armAbductionDegrees: Float get() = 0f

    val thighLength: Float
    val shinLength: Float
    val footLength: Float
    val foot: FootDefinition
    val upperArmLength: Float
    val forearmLength: Float
    val hand: HandDefinition
    val shoulderWidth: Float
    val hipWidth: Float
    val defaultCamera: CameraDefinition

    val armIKConstraint: IKConstraint
    val legIKConstraint: IKConstraint

    // Angular joint-limit vocabulary: shared and general, never per-exercise magic numbers, and
    // carried by the definition so the solver and validator read a single source of truth.
    val armAngularLimits: AngularJointLimits
        get() = armIKConstraint.angularLimits
    val legAngularLimits: AngularJointLimits
        get() = legIKConstraint.angularLimits

    // Hip (acetabular ball-and-socket) range of motion: named, shared human-range caps, the single
    // source of truth for over-range-hip detection (validator + optional clamp).
    val hipRomLimits: HipRomLimits
        get() = HipRomLimits.DEFAULT

    // The definition's anatomical forward axis: the default axis of spine intent comes from the
    // skeleton's own anatomical axes, never from a call-site constant. Deliberately abstract, with
    // no inherited fallback, so every definition must state its own forward.
    val anatomicalForward: Vector3

    /**
     * Swing-twist helper bones carried by the skinned rig after its 52 shared joints.
     *
     * They are part of the skeleton contract, not asset trivia: the retargeter routes shoulder and
     * wrist axial twist onto these bones, and the mesh weights follow the same linear profiles.
     */
    val twistBones: List<TwistBoneSpec> get() = TwistBoneDefinition.DEFAULT

    companion object {
        val DEFAULT_ADULT: SkeletonDefinition = HumanSkeletonDefinition()

        /**
         * The monk's rig pivots in engine units (`0.95 / 235` m each): the neck sits at the mesh's
         * neck junction (1.5199 m) and the head at the skull's base (1.5308 m), with HeadTop_End
         * 0.2002 m above the head's pivot. V1 raised both 72.766 mm (18 units) with the shared
         * marker_map; the 10.9 mm head-to-neck gap is unchanged.
         */
        val MONK: SkeletonDefinition = HumanSkeletonDefinition(
            neckLength = 20.9668379f,
            headOffset = 2.6963158f,
            armAbductionDegrees = 41.1247f
        )

        /**
         * The female frame's humeral head sits 21 mm inboard of the male's: a female deltoid pinned to
         * the male joint measures 446 mm across, 128 mm wider than her own shoulder markers. Her body
         * asset is generated against `export_glb.SHOULDER_METRES`, so this is the same number, and the
         * muscle paths are solved on it. Her asset binds in the same 41.1247° A-pose as the male
         * athletic body (and her appearance), so the bind definition must state it or every pose
         * authored from this definition adducts 41° away from the mesh's rest pose.
         */
        val FEMALE: SkeletonDefinition = HumanSkeletonDefinition(
            shoulderWidth = 40.81579f,
            armAbductionDegrees = 41.1247f,
            // 68/56 units = 274.9/226.4 mm: a lowered arm puts the wrist at 0.934 m, at hip level.
            upperArmLength = 68f,
            forearmLength = 56f
        )

        /**
         * The male athletic frame: like the female asset, `humanoid_athletic.glb` (and its
         * appearance) bind the arms in the 41.1247° A-pose, so the default adult definition used by
         * the male preset states it explicitly. Poses stay on the shared definition; only the bind
         * stance travels with the preset.
         */
        val MALE_ATHLETIC: SkeletonDefinition = HumanSkeletonDefinition(
            armAbductionDegrees = 41.1247f,
            // 72/60 units = 291.1/242.6 mm, the male athletic arm; the monk keeps the shared 80/66.
            upperArmLength = 72f,
            forearmLength = 60f
        )
    }
}

/**
 * One swing-twist helper bone: [name] in the GLB palette, parented to [parentName], whose local
 * axial rotation is [share] of the twist component of [drivenJoint] about [axisJoint]'s bind axis.
 */
data class TwistBoneSpec(
    val name: String,
    val parentName: String,
    val drivenJoint: Joint,
    val parentJoint: Joint,
    val axisJoint: Joint,
    val share: Float
)

/**
 * Stage 2.2/2.3 biomechanical coupling shared by every preset.
 *
 * The constants are deliberately one source of truth: the asset post-processor writes the same
 * skinning gradient, the retargeter drives the same bones with the same shares, and the tests pin
 * the behaviour without re-declaring the numbers.
 */
object TwistBoneDefinition {
    const val SHOULDER_TWIST_SHARE = 0.35f

    /** Share of wrist axial twist carried at the wrist by the forearm/twist chain (world twist). */
    const val WRIST_TWIST_SHARE = 0.70f

    /**
     * Wrist twist carried proximally by the forearm bone itself, before the twist helper adds the
     * rest: the helper and the forearm differ by [WRIST_TWIST_SHARE] - this, keeping the worst
     * LBS cross-section blend under 5% at 90 degrees while total wrist twist still reaches 70%.
     */
    const val FOREARM_PROXIMAL_SHARE = 0.35f

    /** Forearm twist weight runs from 0% at the elbow to this fraction at the wrist. */
    const val FOREARM_WRIST_WEIGHT = 0.70f

    /** Upper-arm twist weight peaks at this fraction near the deltoid and is zero at the elbow. */
    const val UPPER_ARM_DELTOID_WEIGHT = 0.35f

    /** Scapulohumeral rhythm starts once humeral elevation passes this many degrees. */
    const val SCAPULOHUMERAL_START_DEGREES = 30f
    /**
     * Bidirectional shoulder coupling (Phase 2.4): when the humerus adducts below the A-pose shelf
     * the clavicle depresses, reaching [MAX_DEPRESSION_DEGREES] below the shelf once the arm is
     * within [SCAPULOHUMERAL_DEPRESSION_FULL_DEGREES] of the torso line. The upward 2:1 elevation
     * above [SCAPULOHUMERAL_START_DEGREES] stays untouched.
     */
    const val SCAPULOHUMERAL_DEPRESSION_START_DEGREES = 25f
    const val SCAPULOHUMERAL_DEPRESSION_FULL_DEGREES = 12f
    const val MAX_DEPRESSION_DEGREES = 6f

    /** Of additional elevation past the start, scapulothoracic takes one third (2:1 with glenohumeral). */
    const val SCAPULOHUMERAL_ADDITIONAL_SHARE = 1f / 3f

    /** Smooth onset over this many degrees past the start so the clavicle never pops. */
    const val SCAPULOHUMERAL_RAMP_DEGREES = 15f

    /** Subtle scapular protraction as a fraction of the scapulothoracic lift. */
    const val PROTRACTION_SHARE = 0.12f

    /** Protraction cap, degrees, so forward reach never rolls the shoulder into the straps. */
    const val MAX_PROTRACTION_DEGREES = 8f

    val DEFAULT: List<TwistBoneSpec> = listOf(
        TwistBoneSpec("LeftUpperArmTwist", "LeftArm", Joint.SHOULDER_A, Joint.SCAPULA_A, Joint.SHOULDER_A, SHOULDER_TWIST_SHARE),
        TwistBoneSpec("RightUpperArmTwist", "RightArm", Joint.SHOULDER_P, Joint.SCAPULA_P, Joint.SHOULDER_P, SHOULDER_TWIST_SHARE),
        TwistBoneSpec("LeftForeArmTwist", "LeftForeArm", Joint.HAND_A, Joint.ELBOW_A, Joint.ELBOW_A, WRIST_TWIST_SHARE),
        TwistBoneSpec("RightForeArmTwist", "RightForeArm", Joint.HAND_P, Joint.ELBOW_P, Joint.ELBOW_P, WRIST_TWIST_SHARE)
    )

    fun byName(exact: String): TwistBoneSpec? = DEFAULT.firstOrNull { it.name == exact }

    /** Matches the shipped camel-case names and common twist-bone spellings after normalisation. */
    fun match(boneName: String?): TwistBoneSpec? {
        val n = boneName?.lowercase()?.filter { it.isLetterOrDigit() } ?: return null
        if (!n.contains("twist")) return null
        val sideLeft = n.contains("left") || n.startsWith("l")
        val sideRight = n.contains("right") || n.startsWith("r")
        val forearm = n.contains("forearm") || n.contains("lowerarm") || n.contains("wrist")
        val upper = n.contains("upperarm") || (!forearm && (n.contains("arm") || n.contains("shoulder")))
        if (!forearm && !upper) return null
        val side = if (forearm) {
            when {
                sideLeft && !sideRight -> 2
                sideRight && !sideLeft -> 3
                else -> return null
            }
        } else {
            when {
                sideLeft && !sideRight -> 0
                sideRight && !sideLeft -> 1
                else -> return null
            }
        }
        return DEFAULT[side]
    }
}

/** Default implementation for the Monk Fitness human model. */
data class HumanSkeletonDefinition(
    override val torsoLength: Float = 120f,
    override val neckLength: Float = 18f,
    override val headOffset: Float = neckLength,
    override val armAbductionDegrees: Float = 0f,
    override val thighLength: Float = 112f,
    override val shinLength: Float = 98f,
    override val footLength: Float = 35f,
    override val foot: FootDefinition = FootDefinition(footLength),
    override val upperArmLength: Float = 80f,
    override val forearmLength: Float = 66f,
    override val hand: HandDefinition = HandDefinition(),
    override val shoulderWidth: Float = 46f,
    override val hipWidth: Float = 22f,
    override val defaultCamera: CameraDefinition = CameraDefinition.DEFAULT,

    override val armIKConstraint: IKConstraint = IKConstraint.ArmConstraint,
    override val legIKConstraint: IKConstraint = IKConstraint.LegConstraint,
    override val hipRomLimits: HipRomLimits = HipRomLimits.DEFAULT
) : SkeletonDefinition {
    // +Z keeps the historical call-site default, so axis-less spine authoring is bit-exact. A
    // class-body property, not a constructor parameter: adding one would silently widen
    // equals/hashCode/copy.
    override val anatomicalForward: Vector3 = Vector3(0f, 0f, 1f)
}
