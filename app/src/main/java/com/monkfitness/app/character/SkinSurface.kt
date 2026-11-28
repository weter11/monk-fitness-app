package com.monkfitness.app.character

import com.monkfitness.app.anatomy.MuscleLayer

/**
 * How the body's own surface is drawn. [OPAQUE] is the shipped look; [XRAY] lets the muscle layer
 * read through the skin, so a section under the sternum is still visible.
 */
enum class SkinMode(val translucent: Boolean) { OPAQUE(false), XRAY(true) }

/**
 * The mode a selection asks for: any muscle layer that draws turns the body translucent, and a
 * selection that draws nothing restores the opaque body. The predicate is read from the selection
 * alone so the render path never decides it per frame.
 */
fun MuscleSelection.skinMode(): SkinMode {
    if (!showsAnyLayer) return SkinMode.OPAQUE
    return if (MuscleLayer.SUPERFICIAL in layers || MuscleLayer.DEEP in layers) SkinMode.XRAY else SkinMode.OPAQUE
}

/**
 * The single operation a mode change performs; absent by design from a frame that does not change it.
 * A target returns false when it cannot draw [mode] — a body whose blend permutation was refused.
 */
internal interface SkinSurfaceTarget {
    fun apply(mode: SkinMode): Boolean
}

/**
 * Hands [SkinMode] to the surface only when it differs from the one already applied.
 *
 * The render loop calls [apply] every frame, so the guard is what keeps a steady frame free of
 * material writes: a toggle costs one transition, and the frames after it cost none. A mode the
 * surface refuses is asked for once and then never again.
 */
internal class SkinSurfaceSwitch(private val target: SkinSurfaceTarget) {

    var mode: SkinMode = SkinMode.OPAQUE
        private set

    /** Transitions applied so far, so a run can prove the steady frame wrote nothing. */
    var transitions: Int = 0
        private set

    private var refused: SkinMode? = null

    /** Returns true when this call changed the surface. */
    fun apply(next: SkinMode): Boolean {
        if (next == mode || next == refused) return false
        if (!target.apply(next)) {
            refused = next
            return false
        }
        mode = next
        transitions++
        return true
    }
}
