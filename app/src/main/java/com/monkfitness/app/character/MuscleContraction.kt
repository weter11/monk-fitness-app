package com.monkfitness.app.character

import kotlin.math.abs

/**
 * A joint-driven contraction channel: the bone whose angle engages it, the angle that counts as
 * fully extended, and the excursion that reaches peak concentric flexion.
 *
 * The channels are joint vocabulary on purpose. Which muscle a joint moves is authored above
 * `character/`, so nothing here names a muscle: a section is handed a weight and a belly profile,
 * and the renderer never learns what it is drawing.
 *
 * A `_CO` channel is the antagonist of the pair. It is driven by the same angle but carries a smaller
 * [gain], because an antagonist is not the working muscle — it co-contracts as the agonist does the
 * work, which is what an EMG of a graded flexion shows and what keeps a bent limb looking bent rather
 * than pumped on both sides.
 */
internal enum class ContractionChannel(
    /** Rig bone, without the `Left`/`Right` prefix. */
    val bone: String,
    /** The angle the bind stance sits at, below which the group is fully extended. */
    val restDegrees: Float,
    /** Excursion past [restDegrees] that reaches peak concentric flexion. */
    val spanDegrees: Float,
    val gain: Float
) {
    ELBOW("ForeArm", 12f, 110f, 1f),
    ELBOW_CO("ForeArm", 12f, 110f, 0.45f),
    SHOULDER("Arm", 8f, 85f, 0.9f),
    SHOULDER_CO("Arm", 8f, 85f, 0.5f),
    HIP("UpLeg", 5f, 75f, 1f),
    HIP_CO("UpLeg", 5f, 75f, 0.6f),
    KNEE("Leg", 5f, 80f, 1f),
    KNEE_CO("Leg", 5f, 80f, 0.6f),
    CORE("Spine", 3f, 30f, 0.8f)
}

/**
 * This frame's contraction weights, one per channel per side.
 *
 * Every weight is a smooth, monotone function of one measured joint angle, so a pose that flexes
 * further always engages at least as much: 0.0 at full extension, 1.0 (times the channel's gain) at
 * peak concentric flexion, and nothing outside `[0, 1]` for any input, including NaN and infinities
 * — an unnamed bone answers `NaN`, and a `NaN` weight would reach a vertex.
 */
internal class MuscleContraction(
    sides: Int = SIDE_COUNT,
    private val clearanceMetres: Float = EXPORT_INSET_METRES
) {

    private val sideCount = sides

    /** `[channel * sides + side]`, read by the stage and printed by the diagnostics. */
    val weights = FloatArray(ContractionChannel.entries.size * sideCount)

    fun weight(channel: ContractionChannel, side: Int): Float =
        weights[channel.ordinal * sideCount + side]

    /** True when at least one section moves; a steady frame reports 0 and uploads nothing. */
    val active: Boolean get() = activeChannels > 0

    var activeChannels: Int = 0
        private set

    /**
     * Rewrites every weight from the solved frame's angles (`[channel * sides + side]`, degrees) and
     * returns how many moved by more than [CHANGE_TOLERANCE].
     */
    fun update(angles: FloatArray): Int {
        var changed = 0
        var active = 0
        for (channel in ContractionChannel.entries) {
            val g = channel.gain
            for (side in 0 until sideCount) {
                val index = channel.ordinal * sideCount + side
                val next = g * smoothstep(travel(channel, angles[index]))
                val previous = weights[index]
                // The weight is always the exact function of the angle: the tolerance decides only
                // whether the move is worth a vertex rewrite, never whether it is stored, or a slow
                // sweep would leave the belly permanently a step behind its joint.
                weights[index] = next
                if (abs(next - previous) > CHANGE_TOLERANCE) changed++
                if (weights[index] > CHANGE_TOLERANCE) active++
            }
        }
        activeChannels = active
        return changed
    }

    /**
     * How far a section of the belly is pushed out at [weight], in metres.
     *
     * Bounded by the clearance the export left between a section and the skin it was clamped to: the
     * bulge can close that gap but can never cross it, which is what makes "no poke-through in any
     * pose" a property of the arithmetic rather than of the pose. The tendon ends carry
     * `bellyness ≈ 0`, so they stay put and the gradient the export baked keeps reading as one belly.
     */
    fun bulgeMetres(weight: Float, bellyness: Float): Float =
        bulgeMetres(weight, bellyness, clearanceMetres)

    companion object {

        const val SIDE_COUNT: Int = 2

        /** What the muscle export leaves between a section and the skin: the bulge's ceiling. */
        const val EXPORT_INSET_METRES: Float = 0.0015f

        /** A weight has to move by more than this to be worth a vertex rewrite. */
        const val CHANGE_TOLERANCE: Float = 1e-3f

        /**
         * How far a vertex is pushed out at [weight], in metres.
         *
         * Bounded by `clearanceMetres`, the gap the export left between a section and the skin it was
         * clamped to: the bulge can close that gap but never cross it, which is what makes "no
         * poke-through in any pose" a property of the arithmetic rather than of the pose. The tendon
         * ends carry `bellyness ≈ 0`, so they stay put and the baked gradient keeps reading as one
         * belly rather than a balloon.
         */
        fun bulgeMetres(
            weight: Float,
            bellyness: Float,
            clearanceMetres: Float = EXPORT_INSET_METRES
        ): Float {
            if (!weight.isFinite() || !bellyness.isFinite() || !clearanceMetres.isFinite()) return 0f
            return weight.coerceIn(0f, 1f) * bellyness.coerceIn(0f, 1f) * clearanceMetres.coerceAtLeast(0f)
        }

        /** Fraction of the way from full extension to peak flexion, clamped and eased. */
        fun travel(channel: ContractionChannel, degrees: Float): Float {
            if (!degrees.isFinite()) return 0f
            return (degrees - channel.restDegrees) / channel.spanDegrees
        }

        /** The classic 3t² − 2t³ ease: monotone, C¹ at both ends, and exactly 0 and 1 at 0 and 1. */
        fun smoothstep(t: Float): Float {
            if (!t.isFinite()) return 0f
            val x = t.coerceIn(0f, 1f)
            return x * x * (3f - 2f * x)
        }
    }
}

/**
 * The merged muscle positions and the per-vertex direction their bulge travels along.
 *
 * A section's slice is rewritten in place from the bind bytes plus the current weight, so clearing a
 * weight restores the export's own vertices rather than accumulating a second displacement on top of
 * the first.
 */
internal class MuscleSectionGeometry(
    private val bind: FloatArray,
    private val normals: FloatArray,
    private val bellyness: FloatArray,
    private val slices: List<MuscleSectionSlice>,
    private val clearanceMetres: Float = MuscleContraction.EXPORT_INSET_METRES
) {

    /** The positions the vertex buffer carries, three floats per vertex. */
    val positions: FloatArray = bind.copyOf()

    private val applied = FloatArray(slices.size)

    fun weight(section: Int): Float = applied[section]

    /** Rewrites one section for [weight]; false when the slice already carried it. */
    fun setWeight(section: Int, weight: Float): Boolean {
        val next = if (weight.isFinite()) weight.coerceIn(0f, 1f) else 0f
        if (abs(next - applied[section]) <= MuscleContraction.CHANGE_TOLERANCE) return false
        applied[section] = next
        val slice = slices[section]
        val start = slice.vertexOffset
        val end = start + slice.vertexCount
        for (vertex in start until end) {
            val push = MuscleContraction.bulgeMetres(next, bellyness[vertex], clearanceMetres)
            for (axis in 0 until 3) {
                val index = vertex * 3 + axis
                positions[index] = bind[index] + normals[index] * push
            }
        }
        return true
    }
}
