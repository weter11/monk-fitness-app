package com.monkfitness.app.character

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Quaternion arithmetic over flat `[x, y, z, w]` blocks.
 *
 * The biomechanics pass runs inside the render loop, where a per-node `Quat` would allocate on every
 * frame; every function here writes into a caller-owned block instead.
 */
internal object RigQuatMath {

    fun identity(q: FloatArray, o: Int) {
        q[o] = 0f; q[o + 1] = 0f; q[o + 2] = 0f; q[o + 3] = 1f
    }

    fun copy(dst: FloatArray, d: Int, src: FloatArray, s: Int) {
        dst[d] = src[s]; dst[d + 1] = src[s + 1]; dst[d + 2] = src[s + 2]; dst[d + 3] = src[s + 3]
    }

    fun multiply(out: FloatArray, o: Int, a: FloatArray, ai: Int, b: FloatArray, bi: Int) {
        val ax = a[ai]; val ay = a[ai + 1]; val az = a[ai + 2]; val aw = a[ai + 3]
        val bx = b[bi]; val by = b[bi + 1]; val bz = b[bi + 2]; val bw = b[bi + 3]
        out[o] = aw * bx + ax * bw + ay * bz - az * by
        out[o + 1] = aw * by - ax * bz + ay * bw + az * bx
        out[o + 2] = aw * bz + ax * by - ay * bx + az * bw
        out[o + 3] = aw * bw - ax * bx - ay * by - az * bz
    }

    fun conjugate(out: FloatArray, o: Int, a: FloatArray, ai: Int) {
        out[o] = -a[ai]; out[o + 1] = -a[ai + 1]; out[o + 2] = -a[ai + 2]; out[o + 3] = a[ai + 3]
    }

    /** Normalizes in place; a degenerate block becomes the identity rather than a `NaN` quaternion. */
    fun normalize(q: FloatArray, o: Int) {
        val n = sqrt(q[o] * q[o] + q[o + 1] * q[o + 1] + q[o + 2] * q[o + 2] + q[o + 3] * q[o + 3])
        if (!(n > 1e-8f) || n.isInfinite()) {
            identity(q, o)
            return
        }
        q[o] /= n; q[o + 1] /= n; q[o + 2] /= n; q[o + 3] /= n
    }

    fun fromAxisAngle(out: FloatArray, o: Int, ax: Float, ay: Float, az: Float, angle: Float) {
        val len = sqrt(ax * ax + ay * ay + az * az)
        if (len < 1e-8f || abs(angle) < 1e-8f || !angle.isFinite()) {
            identity(out, o)
            return
        }
        val half = angle * 0.5f
        val s = sin(half) / len
        out[o] = ax * s; out[o + 1] = ay * s; out[o + 2] = az * s; out[o + 3] = cos(half)
        normalize(out, o)
    }

    /** Rotates `(vx, vy, vz)` by `q`, writing the result into `out[o..o+2]`. */
    fun rotateVector(out: FloatArray, o: Int, q: FloatArray, qi: Int, vx: Float, vy: Float, vz: Float) {
        val x = q[qi]; val y = q[qi + 1]; val z = q[qi + 2]; val w = q[qi + 3]
        // t = 2 * (q.xyz × v); v' = v + w * t + q.xyz × t
        val tx = 2f * (y * vz - z * vy)
        val ty = 2f * (z * vx - x * vz)
        val tz = 2f * (x * vy - y * vx)
        out[o] = vx + w * tx + (y * tz - z * ty)
        out[o + 1] = vy + w * ty + (z * tx - x * tz)
        out[o + 2] = vz + w * tz + (x * ty - y * tx)
    }

    /**
     * Rotation vector (`axis * angle`, radians) of [q]: the exponential-map form, which is the
     * singularity-free representation a bounded clamp needs. Always the shortest turn.
     */
    fun rotationVector(out: FloatArray, o: Int, q: FloatArray, qi: Int): Float {
        var w = q[qi + 3]
        var x = q[qi]
        var y = q[qi + 1]
        var z = q[qi + 2]
        if (w < 0f) { w = -w; x = -x; y = -y; z = -z }
        val s = sqrt(x * x + y * y + z * z)
        if (s < 1e-7f) {
            out[o] = 0f; out[o + 1] = 0f; out[o + 2] = 0f
            return 0f
        }
        val angle = 2f * atan2(s, w)
        val k = angle / s
        out[o] = x * k; out[o + 1] = y * k; out[o + 2] = z * k
        return angle
    }

    fun fromRotationVector(out: FloatArray, o: Int, rx: Float, ry: Float, rz: Float) {
        val angle = sqrt(rx * rx + ry * ry + rz * rz)
        if (angle < 1e-7f || !angle.isFinite()) {
            identity(out, o)
            return
        }
        val s = sin(angle * 0.5f) / angle
        out[o] = rx * s; out[o + 1] = ry * s; out[o + 2] = rz * s; out[o + 3] = cos(angle * 0.5f)
        normalize(out, o)
    }

    fun dot(a: FloatArray, ai: Int, b: FloatArray, bi: Int): Float =
        a[ai] * b[bi] + a[ai + 1] * b[bi + 1] + a[ai + 2] * b[bi + 2] + a[ai + 3] * b[bi + 3]

    /** True when every component is finite and the block is unit length within [tolerance]. */
    fun isUnit(q: FloatArray, o: Int, tolerance: Float = 1e-4f): Boolean {
        if (!q[o].isFinite() || !q[o + 1].isFinite() || !q[o + 2].isFinite() || !q[o + 3].isFinite()) return false
        val n = q[o] * q[o] + q[o + 1] * q[o + 1] + q[o + 2] * q[o + 2] + q[o + 3] * q[o + 3]
        return abs(n - 1f) <= tolerance
    }
}
