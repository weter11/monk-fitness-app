package com.monkfitness.app.character

import kotlin.math.sqrt

/**
 * Segment geometry for the capsule pass, over flat float arrays.
 *
 * Capsules are stored contiguously as `[ax, ay, az, bx, by, bz]` per capsule so the pass indexes
 * one array instead of allocating a vector per query.
 */
internal object CapsuleGeometry {

    const val STRIDE = 6

    /**
     * Closest points between segments `p1..q1` and `p2..q2` (Ericson's clamped formulation).
     *
     * Writes the parameters into `st[0]` and `st[1]` and returns the distance between the two
     * closest points. A degenerate (zero-length) segment is treated as a point, and the
     * parallel case picks the first segment's endpoint rather than dividing by a vanishing
     * denominator — the closed-form `1/denom` form returns NaN there.
     */
    fun closest(
        segments: FloatArray,
        a: Int,
        b: Int,
        st: FloatArray
    ): Float {
        val p1x = segments[a]; val p1y = segments[a + 1]; val p1z = segments[a + 2]
        val q1x = segments[a + 3]; val q1y = segments[a + 4]; val q1z = segments[a + 5]
        val p2x = segments[b]; val p2y = segments[b + 1]; val p2z = segments[b + 2]
        val q2x = segments[b + 3]; val q2y = segments[b + 4]; val q2z = segments[b + 5]

        val d1x = q1x - p1x; val d1y = q1y - p1y; val d1z = q1z - p1z
        val d2x = q2x - p2x; val d2y = q2y - p2y; val d2z = q2z - p2z
        val rx = p1x - p2x; val ry = p1y - p2y; val rz = p1z - p2z

        val aLen = d1x * d1x + d1y * d1y + d1z * d1z
        val eLen = d2x * d2x + d2y * d2y + d2z * d2z
        val f = d2x * rx + d2y * ry + d2z * rz

        var s: Float
        var t: Float
        if (aLen <= 1e-12f && eLen <= 1e-12f) {
            s = 0f; t = 0f
        } else if (aLen <= 1e-12f) {
            s = 0f
            t = (f / eLen).coerceIn(0f, 1f)
        } else {
            val c = d1x * rx + d1y * ry + d1z * rz
            if (eLen <= 1e-12f) {
                t = 0f
                s = (-c / aLen).coerceIn(0f, 1f)
            } else {
                val bb = d1x * d2x + d1y * d2y + d1z * d2z
                val denom = aLen * eLen - bb * bb
                s = if (denom > 1e-12f) ((bb * f - c * eLen) / denom).coerceIn(0f, 1f) else 0f
                t = (bb * s + f) / eLen
                if (t < 0f) {
                    t = 0f
                    s = (-c / aLen).coerceIn(0f, 1f)
                } else if (t > 1f) {
                    t = 1f
                    s = ((bb - c) / aLen).coerceIn(0f, 1f)
                }
            }
        }
        st[0] = s; st[1] = t

        val c1x = p1x + d1x * s; val c1y = p1y + d1y * s; val c1z = p1z + d1z * s
        val c2x = p2x + d2x * t; val c2y = p2y + d2y * t; val c2z = p2z + d2z * t
        val dx = c1x - c2x; val dy = c1y - c2y; val dz = c1z - c2z
        return sqrt(dx * dx + dy * dy + dz * dz)
    }
}
