package com.monkfitness.app.character

/**
 * The identity of every body a viewport has loaded, and the one guarantee a swap needs: a rig is
 * retired exactly once.
 *
 * Freeing a Filament asset twice is not an exception, it is a native crash, and the second gender
 * toggle in a row is exactly where a double free used to happen — the outgoing rig's teardown ran
 * again for a session the new rig already owned. Bodies are now kept for the session's life, so more
 * than one id is live at a time; [retire] still answers `false` for an id that was never issued or was
 * already retired, so the teardown path can be written as "retire, and if that was refused there is
 * nothing to free" instead of trusting a `destroyed` flag that three call sites can reach.
 */
class RigGenerations {

    private var next = 1
    private val live = LinkedHashSet<Int>(4)
    private val retired = ArrayList<Int>(8)

    /** Starts a new generation and keeps it live until [retire] frees it. */
    fun begin(): Int {
        val issued = next
        next++
        live += issued
        return issued
    }

    /** The newest generation, or [NONE] before the first body. */
    val current: Int get() = live.lastOrNull() ?: NONE

    val hasLive: Boolean get() = live.isNotEmpty()

    /** Every body that has been loaded and not freed yet, oldest first. */
    val liveIds: List<Int> get() = live.toList()

    /**
     * Marks [rig] freed. True for an id that is still live; a stale id, an id that was never issued
     * and a repeat of one already retired all answer `false` and change nothing.
     */
    fun retire(rig: Int): Boolean {
        if (!live.remove(rig)) return false
        retired += rig
        return true
    }

    /** Every generation retired so far, oldest first; a test reads this as the double-free ledger. */
    val retiredIds: List<Int> get() = retired

    companion object {
        const val NONE = 0
    }
}
