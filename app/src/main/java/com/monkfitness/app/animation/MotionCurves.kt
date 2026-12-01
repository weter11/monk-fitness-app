package com.monkfitness.app.animation

import kotlin.math.*

enum class MotionCurve {
    LINEAR,
    EASE_IN,
    EASE_OUT,
    EASE_IN_OUT,
    SINE,
    FAST_DOWN_SLOW_UP,
    SLOW_DOWN_FAST_UP,

    /**
     * Quintic ease: zero velocity AND zero acceleration at both ends, so a rep leaves and returns to
     * its rest shape without the jerk a quadratic ease still has at the endpoints.
     */
    SMOOTHER
}

object MotionCurves {
    fun transform(curve: MotionCurve, t: Float): Float {
        val clamped = t.coerceIn(0f, 1f)
        return when (curve) {
            MotionCurve.LINEAR -> clamped
            MotionCurve.EASE_IN -> clamped * clamped
            MotionCurve.EASE_OUT -> clamped * (2f - clamped)
            MotionCurve.EASE_IN_OUT -> clamped * clamped * (3f - 2f * clamped)
            MotionCurve.SINE -> sin(clamped * (Math.PI.toFloat() / 2f))
            MotionCurve.FAST_DOWN_SLOW_UP -> clamped * clamped * clamped
            MotionCurve.SLOW_DOWN_FAST_UP -> 1f - (1f - clamped) * (1f - clamped) * (1f - clamped)
            MotionCurve.SMOOTHER -> clamped * clamped * clamped * (clamped * (clamped * 6f - 15f) + 10f)
        }
    }

    /** Where the concentric phase ends and the peak hold begins, as a fraction of the rep. */
    const val CONCENTRIC_END = 0.42f

    /** Where the peak hold ends and the eccentric phase begins. */
    const val HOLD_END = 0.52f

    /**
     * One rep's tempo: concentric (the lift), a short peak hold, then a longer eccentric (the return).
     *
     * The phases are what make a rep read as a rep rather than as a sine wave — the load is lifted,
     * held at the top, and lowered under control. Both phase boundaries land on a curve with zero
     * velocity and zero acceleration, so the transitions are C2 despite the piecewise construction.
     */
    fun repProgress(curve: MotionCurve, t: Float): Float {
        val clamped = t.coerceIn(0f, 1f)
        return when {
            clamped < CONCENTRIC_END ->
                transform(curve, clamped / CONCENTRIC_END)
            clamped < HOLD_END -> 1f
            else -> 1f - transform(curve, (clamped - HOLD_END) / (1f - HOLD_END))
        }
    }

    /** The default tempo: the C2 curve, since a rep is the one place a jerk is visible. */
    fun repProgress(t: Float): Float = repProgress(MotionCurve.SMOOTHER, t)
}
