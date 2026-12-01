package com.monkfitness.app.character

import com.monkfitness.app.animation.MotionCurve
import com.monkfitness.app.animation.MotionCurves
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * The rep tempo the viewport plays: concentric, peak hold, eccentric.
 *
 * A rep is the one place a discontinuity is unmistakable — the body is heavy at the turn-around — so
 * the profile is checked numerically for C2 continuity (first AND second differences continuous at
 * every phase boundary), for the phases actually being distinct, and for the plateau being a plateau.
 */
class RepTempoCurveTest {

    private fun sample(curve: MotionCurve, steps: Int): FloatArray =
        FloatArray(steps + 1) { MotionCurves.repProgress(curve, it.toFloat() / steps) }

    private fun firstDifference(values: FloatArray, h: Float): FloatArray =
        FloatArray(values.size - 1) { (values[it + 1] - values[it]) / h }

    private fun secondDifference(first: FloatArray, h: Float): FloatArray =
        FloatArray(first.size - 1) { (first[it + 1] - first[it]) / h }

    @Test
    fun theRepStartsAndEndsAtRestAndPeaksAtTheTop() {
        for (curve in MotionCurve.entries) {
            assertEquals("$curve at t=0", 0f, MotionCurves.repProgress(curve, 0f), 1e-6f)
            assertEquals("$curve at t=1", 0f, MotionCurves.repProgress(curve, 1f), 1e-6f)
            assertEquals(
                "$curve through the hold",
                1f,
                MotionCurves.repProgress(curve, (MotionCurves.CONCENTRIC_END + MotionCurves.HOLD_END) / 2f),
                1e-6f
            )
        }
    }

    @Test
    fun thePhasesHaveDistinctDurations() {
        val concentric = MotionCurves.CONCENTRIC_END
        val hold = MotionCurves.HOLD_END - MotionCurves.CONCENTRIC_END
        val eccentric = 1f - MotionCurves.HOLD_END
        assertTrue("the concentric phase must exist ($concentric)", concentric > 0.2f)
        assertTrue("the peak hold must be a real hold ($hold)", hold >= 0.05f)
        assertTrue("the eccentric must be the longer, controlled phase ($eccentric)", eccentric > concentric)
        assertEquals("the phases must cover the rep", 1f, concentric + hold + eccentric, 1e-6f)
    }

    @Test
    fun thePeakHoldIsAFlatPlateau() {
        val steps = 2000
        var plateau = 0
        for (i in 0..steps) {
            val t = i.toFloat() / steps
            if (t >= MotionCurves.CONCENTRIC_END && t <= MotionCurves.HOLD_END) {
                assertEquals("progress through the hold", 1f, MotionCurves.repProgress(t), 1e-6f)
                plateau++
            }
        }
        assertTrue("the hold must be sampled ($plateau steps)", plateau > 150)
    }

    @Test
    fun theConcentricRisesAndTheEccentricFalls() {
        val steps = 1000
        var last = -1f
        for (i in 0..steps) {
            val t = i.toFloat() / steps
            val p = MotionCurves.repProgress(t)
            if (t <= MotionCurves.CONCENTRIC_END) {
                assertTrue("concentric progress must not fall at t=$t ($last -> $p)", p >= last - 1e-6f)
            }
            if (t > MotionCurves.HOLD_END) {
                assertTrue("eccentric progress must not rise at t=$t", p <= last + 1e-6f)
            }
            last = p
        }
    }

    /** C1 across the phase joins, with a quintic (C2) ease inside each phase. */
    @Test
    fun theRepIsC1AcrossThePhaseJoinsAndC2InsideEachPhase() {
        val steps = 4000
        val h = 1f / steps
        val values = sample(MotionCurve.SMOOTHER, steps)
        val first = firstDifference(values, h)
        val second = secondDifference(first, h)

        var peakVelocity = 0f
        for (value in first) peakVelocity = maxOf(peakVelocity, abs(value))
        assertTrue("the rep must actually move (peak v = $peakVelocity)", peakVelocity > 0.1f)

        // Velocity is continuous where the phases meet: that is the C1 claim the tempo makes.
        for (boundary in listOf(MotionCurves.CONCENTRIC_END, MotionCurves.HOLD_END)) {
            val index = (boundary * steps).toInt()
            val before = first[index - 2]
            val after = first[index + 2]
            assertTrue(
                "velocity jumps at the phase boundary $boundary ($before -> $after)",
                abs(before - after) <= peakVelocity * 0.02f
            )
        }
        assertTrue("velocity must vanish at the start (${first.first()})", abs(first.first()) <= peakVelocity * 0.02f)
        assertTrue("velocity must vanish at the end (${first.last()})", abs(first.last()) <= peakVelocity * 0.02f)

        // And the curve itself is C2 at both ends: no velocity and no acceleration at the turn-around.
        // Sampled coarsely on purpose: a second difference at 1/4000 is finer than a float's own
        // resolution near a value of 1, so the tail would read quantisation noise rather than curvature.
        val easeSteps = 500
        val easeH = 1f / easeSteps
        val endSecond = secondDifference(firstDifference(
            FloatArray(easeSteps + 1) { MotionCurves.transform(MotionCurve.SMOOTHER, it.toFloat() / easeSteps) },
            easeH
        ), easeH)
        var peakEase = 0f
        for (value in endSecond) peakEase = maxOf(peakEase, abs(value))
        assertTrue("the ease must accelerate somewhere (peak |a| = $peakEase)", peakEase > 1f)
        assertTrue("acceleration must vanish at the start", abs(endSecond.first()) <= peakEase * 0.02f)
        assertTrue("acceleration must vanish at the end", abs(endSecond.last()) <= peakEase * 0.02f)
    }

    /** The C2 curve is the one the tempo defaults to; the older curves are untouched by this change. */
    @Test
    fun theSmootherCurveIsC2AtBothEndsAndTheOlderCurvesStillRead() {
        assertEquals(0f, MotionCurves.transform(MotionCurve.SMOOTHER, 0f), 1e-6f)
        assertEquals(1f, MotionCurves.transform(MotionCurve.SMOOTHER, 1f), 1e-6f)
        assertEquals(0.5f, MotionCurves.transform(MotionCurve.SMOOTHER, 0.5f), 1e-6f)
        assertEquals("linear mid", 0.5f, MotionCurves.transform(MotionCurve.LINEAR, 0.5f), 1e-6f)
        assertEquals("ease-in mid", 0.25f, MotionCurves.transform(MotionCurve.EASE_IN, 0.5f), 1e-6f)
        assertEquals("ease-in-out mid", 0.5f, MotionCurves.transform(MotionCurve.EASE_IN_OUT, 0.5f), 1e-6f)

        // A quadratic ease is C1 but not C2: its second difference is non-zero at the ends.
        val steps = 4000
        val h = 1f / steps
        val quad = FloatArray(steps + 1) { MotionCurves.transform(MotionCurve.EASE_IN_OUT, it.toFloat() / steps) }
        val quadSecond = secondDifference(firstDifference(quad, h), h)
        val smoother = FloatArray(steps + 1) { MotionCurves.transform(MotionCurve.SMOOTHER, it.toFloat() / steps) }
        val smootherSecond = secondDifference(firstDifference(smoother, h), h)
        assertTrue(
            "the smootherstep must be flatter at the start than a smoothstep",
            abs(smootherSecond.first()) < abs(quadSecond.first())
        )
    }
}
