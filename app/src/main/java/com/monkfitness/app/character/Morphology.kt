package com.monkfitness.app.character

/**
 * The parametric body controls: three `0..1` fractions of the skin's own authored morph amplitudes,
 * with zero being the preset's authored build.
 *
 * No control pulls the surface inward. That is what keeps the muscle layer — sculpted against the
 * zero-weight skin — inside the body at every setting, and what makes a change a single weight
 * upload rather than a rebuild.
 */
class Morphology(
    val muscleMass: Float = 0f,
    val bodyFat: Float = 0f,
    val build: Float = 0f
) {

    init {
        require(muscleMass in 0f..1f) { "muscleMass $muscleMass outside 0..1" }
        require(bodyFat in 0f..1f) { "bodyFat $bodyFat outside 0..1" }
        require(build in 0f..1f) { "build $build outside 0..1" }
    }

    /** A stable token for a cache key, distinct for every distinct setting. */
    val id: String = "${token(muscleMass)}-${token(bodyFat)}-${token(build)}"

    /**
     * Writes the weight of each of the asset's targets into [out], in the asset's own order.
     * Shape controls occupy the first five slots; the pose-driven slots (arm_lowered and the
     * PSD flexion/muscle targets) are zero here and filled per frame by [PsdMorphs].
     * Returns how many slots were written; a caller with fewer targets gets the prefix.
     */
    fun writeWeights(out: FloatArray, count: Int = out.size): Int {
        val written = minOf(count, out.size, TARGETS)
        for (slot in 0 until written) out[slot] = weightOf(slot)
        return written
    }

    private fun weightOf(slot: Int): Float = when (slot) {
        SHOULDER_WIDTH -> clamp(muscleMass * MASS_SHARE + build * BUILD_SHARE)
        CHEST_VOLUME -> clamp((muscleMass + bodyFat) * 0.5f + build * BUILD_SHARE)
        WAIST_WIDTH -> clamp(bodyFat + build * 0.5f)
        LIMB_THICKNESS -> clamp(muscleMass * 0.6f + bodyFat * 0.2f + build * 0.5f)
        HEAD_SCALE -> clamp(build * 0.25f)
        else -> 0f
    }

    override fun equals(other: Any?): Boolean =
        other is Morphology && other.muscleMass == muscleMass && other.bodyFat == bodyFat &&
            other.build == build

    override fun hashCode(): Int =
        (muscleMass.hashCode() * 31 + bodyFat.hashCode()) * 31 + build.hashCode()

    override fun toString(): String = "Morphology(mass=$muscleMass, fat=$bodyFat, build=$build)"

    companion object {
        /** The asset's morph targets, in the order the generator emits them. */
        const val TARGETS = 11
        const val SHOULDER_WIDTH = 0
        const val CHEST_VOLUME = 1
        const val WAIST_WIDTH = 2
        const val LIMB_THICKNESS = 3
        const val HEAD_SCALE = 4
        const val ARM_LOWERED = 5
        const val JOINT_ELBOW_FLEX = 6
        const val JOINT_KNEE_HIP_FLEX = 7
        const val MUSCLE_BICEPS_TRICEPS = 8
        const val MUSCLE_QUADS_CALVES_GLUTES = 9
        const val MUSCLE_ABS_CORE = 10

        /** Zero on every control: the build the preset's assets were authored and exported against. */
        val NEUTRAL = Morphology()

        private const val MASS_SHARE = 0.6f
        private const val BUILD_SHARE = 0.5f

        private fun clamp(value: Float): Float = if (value < 0f) 0f else if (value > 1f) 1f else value

        private fun token(value: Float): String = (value * 100f + 0.5f).toInt().toString()
    }
}

/**
 * Hands a [Morphology] to the body only when it differs from the one already applied.
 *
 * The overlay's sliders fire per drag event and a session that is rebuilt re-applies the current
 * setting, so the guard is what keeps a repeated setting from uploading weights again: a change costs
 * one transition, and every frame after it costs none. A target that refuses does not advance, so the
 * same setting is retried rather than silently remembered as applied.
 */
internal class MorphologySwitch(private val target: (Morphology) -> Boolean) {

    var current: Morphology = Morphology.NEUTRAL
        private set

    /** Transitions applied so far, so a run can prove a steady setting wrote nothing. */
    var transitions: Int = 0
        private set

    /** Returns true when this call changed the body. */
    fun apply(next: Morphology): Boolean {
        if (next == current) return false
        if (!target(next)) return false
        current = next
        transitions++
        return true
    }
}

