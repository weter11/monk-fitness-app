package com.monkfitness.app.character

/** Where an [CharacterEnvironment] lands: the generated geometry's scene membership and the lights. */
internal interface EnvironmentTarget {
    fun apply(environment: CharacterEnvironment): Boolean
}

/**
 * Hands an environment to the stage only when it differs from the one already drawn.
 *
 * The overlay's chips fire on every tap and a rebuilt session re-applies the location it already has,
 * so the guard is the whole cost model: one transition writes the lights and moves one set of parts
 * into the scene, and every frame after it writes nothing at all. A stage that could not build the
 * geometry is adopted anyway — the answer will not change, and re-asking every frame would turn a
 * static refusal into a per-frame cost — and is reported through [refused].
 */
internal class EnvironmentSwitch(
    private val target: EnvironmentTarget,
    /** The location already drawn when the switch is built; a rebuilt session passes its own. */
    initial: CharacterEnvironment = CharacterEnvironment.DEFAULT
) {

    var environment: CharacterEnvironment = initial
        private set

    /** Applies that changed at least one thing; a steady frame leaves it still. */
    var transitions: Int = 0
        private set

    /** Applies whose target actually wrote; a refused environment counts no write. */
    var writes: Int = 0
        private set

    /** The environments the target refused, by id, so the readout can name them. */
    var refused: List<String> = emptyList()
        private set

    fun apply(next: CharacterEnvironment): Boolean {
        if (next == environment) return false
        val wrote = target.apply(next)
        environment = next
        transitions++
        if (wrote) {
            writes++
        } else {
            refused = refused + next.id
        }
        return wrote
    }
}
