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

    companion object {
        val DEFAULT_ADULT: SkeletonDefinition = HumanSkeletonDefinition()

        /**
         * The monk's rig pivots in engine units (`0.95 / 235` m each): the neck sits at the mesh's
         * neck junction (1.4471 m) and the head at the skull's base (1.4580 m), with the crown
         * 0.2002 m above the head's pivot.
         */
        val MONK: SkeletonDefinition = HumanSkeletonDefinition(
            neckLength = 2.9668379f,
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
            shoulderWidth = 38.775f,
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
