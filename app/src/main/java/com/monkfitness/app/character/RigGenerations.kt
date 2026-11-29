package com.monkfitness.app.character

/**
 * The identity of every body a viewport has loaded, and the one guarantee a swap needs: a rig is
 * retired exactly once.
 *
 * Freeing a Filament asset twice is not an exception, it is a native crash, and the second gender
 * toggle in a row is exactly where a double free used to happen — the outgoing rig's teardown ran
 * again for a session the new rig already owned. The generation id is what makes that impossible:
 * [retire] answers `false` for anything that is not the live rig, so the teardown path can be written
 * as "retire, and if that was refused there is nothing to free" instead of trusting a `destroyed`
 * flag that three call sites can reach.
 */
class RigGenerations {

    private var next = 1
    private var live = NONE
    private val retired = ArrayList<Int>(8)

    /** Starts a new generation and makes it the live one. */
    fun begin(): Int {
        live = next
        next++
        return live
    }

    val current: Int get() = live

    val hasLive: Boolean get() = live != NONE

    /**
     * Marks [rig] freed. True for the live rig only; a stale id, an id that was never issued and a
     * repeat of one already retired all answer `false` and change nothing.
     */
    fun retire(rig: Int): Boolean {
        if (rig == NONE || rig != live) return false
        live = NONE
        retired += rig
        return true
    }

    /** Every generation retired so far, oldest first; a test reads this as the double-free ledger. */
    val retiredIds: List<Int> get() = retired

    companion object {
        const val NONE = 0
    }
}
