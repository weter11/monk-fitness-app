package com.monkfitness.app.character

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** Column-major 4x4, the layout Filament's bone-matrix arrays and glTF accessors use. */
object Mat4 {
    fun identity(): FloatArray = floatArrayOf(
        1f, 0f, 0f, 0f,
        0f, 1f, 0f, 0f,
        0f, 0f, 1f, 0f,
        0f, 0f, 0f, 1f
    )

    fun multiply(a: FloatArray, b: FloatArray): FloatArray {
        val out = FloatArray(16)
        for (col in 0 until 4) {
            for (row in 0 until 4) {
                var sum = 0f
                for (k in 0 until 4) sum += a[k * 4 + row] * b[col * 4 + k]
                out[col * 4 + row] = sum
            }
        }
        return out
    }

    /** Translation * rotation * scale, the glTF node definition. */
    fun compose(t: FloatArray, q: Quat, s: FloatArray): FloatArray {
        val r = q.toMatrix3()
        return floatArrayOf(
            r[0] * s[0], r[1] * s[0], r[2] * s[0], 0f,
            r[3] * s[1], r[4] * s[1], r[5] * s[1], 0f,
            r[6] * s[2], r[7] * s[2], r[8] * s[2], 0f,
            t[0], t[1], t[2], 1f
        )
    }

    /** [compose] over a `[x, y, z, w]` block at [qi], so the per-frame palette allocates no quaternion. */
    fun compose(t: FloatArray, q: FloatArray, qi: Int, s: FloatArray): FloatArray {
        val x = q[qi]; val y = q[qi + 1]; val z = q[qi + 2]; val w = q[qi + 3]
        val xx = x * x; val yy = y * y; val zz = z * z
        val xy = x * y; val xz = x * z; val yz = y * z
        val wx = w * x; val wy = w * y; val wz = w * z
        val m0 = 1f - 2f * (yy + zz); val m1 = 2f * (xy + wz); val m2 = 2f * (xz - wy)
        val m3 = 2f * (xy - wz); val m4 = 1f - 2f * (xx + zz); val m5 = 2f * (yz + wx)
        val m6 = 2f * (xz + wy); val m7 = 2f * (yz - wx); val m8 = 1f - 2f * (xx + yy)
        return floatArrayOf(
            m0 * s[0], m1 * s[0], m2 * s[0], 0f,
            m3 * s[1], m4 * s[1], m5 * s[1], 0f,
            m6 * s[2], m7 * s[2], m8 * s[2], 0f,
            t[0], t[1], t[2], 1f
        )
    }

    fun translation(x: Float, y: Float, z: Float): FloatArray {
        val m = identity()
        m[12] = x; m[13] = y; m[14] = z
        return m
    }

    /** Inverse of a general affine matrix; returns identity for a singular input rather than NaN. */
    fun inverse(m: FloatArray): FloatArray {
        val inv = FloatArray(16)
        inv[0] = m[5] * m[10] * m[15] - m[5] * m[11] * m[14] - m[9] * m[6] * m[15] +
            m[9] * m[7] * m[14] + m[13] * m[6] * m[11] - m[13] * m[7] * m[10]
        inv[4] = -m[4] * m[10] * m[15] + m[4] * m[11] * m[14] + m[8] * m[6] * m[15] -
            m[8] * m[7] * m[14] - m[12] * m[6] * m[11] + m[12] * m[7] * m[10]
        inv[8] = m[4] * m[9] * m[15] - m[4] * m[11] * m[13] - m[8] * m[5] * m[15] +
            m[8] * m[7] * m[13] + m[12] * m[5] * m[11] - m[12] * m[7] * m[9]
        inv[12] = -m[4] * m[9] * m[14] + m[4] * m[10] * m[13] + m[8] * m[5] * m[14] -
            m[8] * m[6] * m[13] - m[12] * m[5] * m[10] + m[12] * m[6] * m[9]
        inv[1] = -m[1] * m[10] * m[15] + m[1] * m[11] * m[14] + m[9] * m[2] * m[15] -
            m[9] * m[3] * m[14] - m[13] * m[2] * m[11] + m[13] * m[3] * m[10]
        inv[5] = m[0] * m[10] * m[15] - m[0] * m[11] * m[14] - m[8] * m[2] * m[15] +
            m[8] * m[3] * m[14] + m[12] * m[2] * m[11] - m[12] * m[3] * m[10]
        inv[9] = -m[0] * m[9] * m[15] + m[0] * m[11] * m[13] + m[8] * m[1] * m[15] -
            m[8] * m[3] * m[13] - m[12] * m[1] * m[11] + m[12] * m[3] * m[9]
        inv[13] = m[0] * m[9] * m[14] - m[0] * m[10] * m[13] - m[8] * m[1] * m[14] +
            m[8] * m[2] * m[13] + m[12] * m[1] * m[10] - m[12] * m[2] * m[9]
        inv[2] = m[1] * m[6] * m[15] - m[1] * m[7] * m[14] - m[5] * m[2] * m[15] +
            m[5] * m[3] * m[14] + m[13] * m[2] * m[7] - m[13] * m[3] * m[6]
        inv[6] = -m[0] * m[6] * m[15] + m[0] * m[7] * m[14] + m[4] * m[2] * m[15] -
            m[4] * m[3] * m[14] - m[12] * m[2] * m[7] + m[12] * m[3] * m[6]
        inv[10] = m[0] * m[5] * m[15] - m[0] * m[7] * m[13] - m[4] * m[1] * m[15] +
            m[4] * m[3] * m[13] + m[12] * m[1] * m[7] - m[12] * m[3] * m[5]
        inv[14] = -m[0] * m[5] * m[14] + m[0] * m[6] * m[13] + m[4] * m[1] * m[14] -
            m[4] * m[2] * m[13] - m[12] * m[1] * m[6] + m[12] * m[2] * m[5]
        inv[3] = -m[1] * m[6] * m[11] + m[1] * m[7] * m[10] + m[5] * m[2] * m[11] -
            m[5] * m[3] * m[10] - m[9] * m[2] * m[7] + m[9] * m[3] * m[6]
        inv[7] = m[0] * m[6] * m[11] - m[0] * m[7] * m[10] - m[4] * m[2] * m[11] +
            m[4] * m[3] * m[10] + m[8] * m[2] * m[7] - m[8] * m[3] * m[6]
        inv[11] = -m[0] * m[5] * m[11] + m[0] * m[7] * m[9] + m[4] * m[1] * m[11] -
            m[4] * m[3] * m[9] - m[8] * m[1] * m[7] + m[8] * m[3] * m[5]
        inv[15] = m[0] * m[5] * m[10] - m[0] * m[6] * m[9] - m[4] * m[1] * m[10] +
            m[4] * m[2] * m[9] + m[8] * m[1] * m[6] - m[8] * m[2] * m[5]

        var det = m[0] * inv[0] + m[1] * inv[4] + m[2] * inv[8] + m[3] * inv[12]
        if (abs(det) < 1e-12f) return identity()
        det = 1f / det
        for (i in 0 until 16) inv[i] *= det
        return inv
    }

    fun transformPoint(m: FloatArray, x: Float, y: Float, z: Float): FloatArray = floatArrayOf(
        m[0] * x + m[4] * y + m[8] * z + m[12],
        m[1] * x + m[5] * y + m[9] * z + m[13],
        m[2] * x + m[6] * y + m[10] * z + m[14]
    )

    fun approximatelyIdentity(m: FloatArray, tolerance: Float = 1e-3f): Boolean {
        val id = identity()
        for (i in 0 until 16) if (abs(m[i] - id[i]) > tolerance) return false
        return true
    }
}

/** Quaternion in glTF order (x, y, z, w). */
data class Quat(val x: Float, val y: Float, val z: Float, val w: Float) {

    fun normalized(): Quat {
        val n = sqrt(x * x + y * y + z * z + w * w)
        if (n < 1e-8f) return IDENTITY
        return Quat(x / n, y / n, z / n, w / n)
    }

    fun conjugate(): Quat = Quat(-x, -y, -z, w)

    operator fun times(o: Quat): Quat = Quat(
        w * o.x + x * o.w + y * o.z - z * o.y,
        w * o.y - x * o.z + y * o.w + z * o.x,
        w * o.z + x * o.y - y * o.x + z * o.w,
        w * o.w - x * o.x - y * o.y - z * o.z
    )

    /** Axis-angle in radians, the engine's `JointRotation` representation. */
    fun toMatrix3(): FloatArray {
        val xx = x * x; val yy = y * y; val zz = z * z
        val xy = x * y; val xz = x * z; val yz = y * z
        val wx = w * x; val wy = w * y; val wz = w * z
        return floatArrayOf(
            1f - 2f * (yy + zz), 2f * (xy + wz), 2f * (xz - wy),
            2f * (xy - wz), 1f - 2f * (xx + zz), 2f * (yz + wx),
            2f * (xz + wy), 2f * (yz - wx), 1f - 2f * (xx + yy)
        )
    }

    companion object {
        val IDENTITY = Quat(0f, 0f, 0f, 1f)

        fun fromAxisAngle(ax: Float, ay: Float, az: Float, angleRadians: Float): Quat {
            val len = sqrt(ax * ax + ay * ay + az * az)
            if (len < 1e-8f || abs(angleRadians) < 1e-8f) return IDENTITY
            val half = angleRadians * 0.5f
            val s = sin(half) / len
            return Quat(ax * s, ay * s, az * s, cos(half)).normalized()
        }

        fun fromArray(a: FloatArray, offset: Int = 0): Quat =
            Quat(a[offset], a[offset + 1], a[offset + 2], a[offset + 3]).normalized()
    }
}
