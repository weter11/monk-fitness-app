package com.monkfitness.app.character

/** The only GPU operation a highlight performs; geometry, skinning and renderable state are absent by design. */
internal interface MuscleHighlightTarget {

    /** Tints or restores [section] at [level]; false when the stream already carried it. */
    fun setHighlight(section: Int, level: MuscleHighlightLevel): Boolean
}

/**
 * The stage's highlight decision, independent of Filament and testable on the JVM: it moves only the
 * sections whose role changed and reports how many writes that took, so a steady frame writes nothing.
 *
 * A role is state per section rather than a list of picks, because the two roles are exclusive: moving
 * a section from mover to synergist is one write, and clearing a plan restores exactly what it tinted.
 */
internal class MuscleHighlightSelection(
    private val sectionCount: Int,
    private val target: MuscleHighlightTarget
) {

    private val levels = IntArray(sectionCount)

    init {
        require(sectionCount >= 0) { "a selection of $sectionCount sections cannot be negative" }
    }

    /** Sections carrying a role; the readout's `highlighted n`. */
    var highlighted: Int = 0
        private set

    fun levelOf(section: Int): MuscleHighlightLevel {
        require(section in levels.indices) { "section $section outside $sectionCount" }
        return MuscleHighlightLevel.entries[levels[section]]
    }

    /**
     * Applies [plan] over the roles already held and returns the number of sections whose tint moved.
     * Sections the previous plan lit and this one does not go back to their authored colours.
     */
    fun apply(plan: MuscleHighlightPlan): Int {
        var writes = 0
        for (section in levels.indices) {
            if (levels[section] == MuscleHighlightLevel.NONE.ordinal) continue
            if (plan.roleOf(section) != MuscleHighlightLevel.NONE) continue
            if (move(section, MuscleHighlightLevel.NONE)) writes++
        }
        for (section in plan.primary) {
            require(section in levels.indices) { "a primary section $section outside $sectionCount" }
            if (move(section, MuscleHighlightLevel.PRIMARY)) writes++
        }
        for (section in plan.secondary) {
            require(section in levels.indices) { "a secondary section $section outside $sectionCount" }
            if (move(section, MuscleHighlightLevel.SECONDARY)) writes++
        }
        return writes
    }

    private fun move(section: Int, level: MuscleHighlightLevel): Boolean {
        if (levels[section] == level.ordinal) return false
        if (!target.setHighlight(section, level)) return false
        val wasLit = levels[section] != MuscleHighlightLevel.NONE.ordinal
        levels[section] = level.ordinal
        val isLit = level != MuscleHighlightLevel.NONE
        if (wasLit != isLit) highlighted += if (isLit) 1 else -1
        return true
    }
}
