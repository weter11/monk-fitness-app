package com.monkfitness.app.character

/**
 * How a role lights a section. A level is a vertex-colour write, so every role is a tint on the same
 * two renderables rather than a third draw.
 */
enum class MuscleHighlightLevel(val red: Float, val green: Float, val blue: Float) {

    /** The section draws its authored belly-to-tendon blend: not lit by anything. */
    NONE(0f, 0f, 0f),

    /** The exercise's mover: the warm amber a manual pick has always carried. */
    PRIMARY(0.95f, 0.62f, 0.10f),

    /** Its stabiliser or synergist, in a cooler tint so the two roles read apart on one mesh. */
    SECONDARY(0.20f, 0.62f, 0.85f)
}

/**
 * The sections one exercise lights, addressed by the partition's own section index.
 *
 * Section indices are the renderer's addressing, so no muscle identity crosses into this package: the
 * layer that knows which exercise trains what resolves it above the renderer and hands over indices.
 */
class MuscleHighlightPlan(
    primary: IntArray,
    secondary: IntArray
) {

    /** The movers, ascending. */
    val primary: IntArray = primary.toSet().sorted().toIntArray()

    /** The stabilisers and synergists, ascending; never a section [primary] already carries. */
    val secondary: IntArray = secondary.toSet().sorted().toIntArray()

    init {
        require(this.primary.all { it >= 0 } && this.secondary.all { it >= 0 }) {
            "a highlighted section is an index: ${this.primary.toList()} / ${this.secondary.toList()}"
        }
        val shared = this.secondary.filter { this.primary.binarySearch(it) >= 0 }
        require(shared.isEmpty()) { "sections ${shared.toList()} cannot be a mover and its own synergist" }
    }

    val size: Int get() = primary.size + secondary.size

    val isEmpty: Boolean get() = size == 0

    /** The role [section] carries, or [MuscleHighlightLevel.NONE] when this exercise does not light it. */
    fun roleOf(section: Int): MuscleHighlightLevel = when {
        primary.binarySearch(section) >= 0 -> MuscleHighlightLevel.PRIMARY
        secondary.binarySearch(section) >= 0 -> MuscleHighlightLevel.SECONDARY
        else -> MuscleHighlightLevel.NONE
    }

    override fun equals(other: Any?): Boolean = other is MuscleHighlightPlan &&
        primary.contentEquals(other.primary) &&
        secondary.contentEquals(other.secondary)

    override fun hashCode(): Int = 31 * primary.contentHashCode() + secondary.contentHashCode()

    override fun toString(): String = "MuscleHighlightPlan(primary=${primary.toList()}, secondary=${secondary.toList()})"

    companion object {

        /** Nothing is lit: the layer draws its authored colours. */
        val NONE = MuscleHighlightPlan(IntArray(0), IntArray(0))

        /** The one section a manual pick lights. */
        fun single(section: Int): MuscleHighlightPlan = MuscleHighlightPlan(intArrayOf(section), IntArray(0))
    }
}

/** Which role source lights the sections: the exercise's own muscles, or the user's pick. */
enum class MuscleHighlightMode {

    /** The active exercise's movers and synergists, resolved from its metadata. */
    EXERCISE,

    /** Inspection: the one section the user last tapped, and nothing else. */
    MANUAL
}
