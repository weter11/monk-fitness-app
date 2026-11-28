package com.monkfitness.app.character

import kotlin.math.sqrt
import kotlin.math.tan

/**
 * A ray in the space the camera framing and the section geometry share: the rig's asset metres.
 * Built once per tap, never per frame.
 */
class PickRay(
    val originX: Float,
    val originY: Float,
    val originZ: Float,
    val directionX: Float,
    val directionY: Float,
    val directionZ: Float
) {

    companion object {

        /**
         * The ray under a pointer pixel. [forward] and [up] must be the camera's own axes and the lens
         * its vertical angle: a basis that does not match the projection puts the ray beside the pixel
         * it was asked for, which reads as a pick that lands on the wrong muscle.
         */
        fun through(
            eyeX: Float, eyeY: Float, eyeZ: Float,
            forwardX: Float, forwardY: Float, forwardZ: Float,
            upX: Float, upY: Float, upZ: Float,
            fovVerticalDegrees: Float,
            width: Int, height: Int,
            pixelX: Float, pixelY: Float
        ): PickRay? {
            if (width <= 0 || height <= 0) return null
            val fx = normalize(forwardX, forwardY, forwardZ) ?: return null
            val rx = normalize(forwardY * upZ - forwardZ * upY, forwardZ * upX - forwardX * upZ, forwardX * upY - forwardY * upX)
                ?: return null
            // The camera's own up is the given up made square to the forward and right axes.
            val ux = rx[1] * fx[2] - rx[2] * fx[1]
            val uy = rx[2] * fx[0] - rx[0] * fx[2]
            val uz = rx[0] * fx[1] - rx[1] * fx[0]
            val tanHalf = tan(Math.toRadians(fovVerticalDegrees.toDouble()) / 2.0).toFloat()
            val aspect = width.toFloat() / height.toFloat()
            val ndcX = 2f * pixelX / width - 1f
            val ndcY = 1f - 2f * pixelY / height
            val sx = ndcX * tanHalf * aspect
            val sy = ndcY * tanHalf
            val dx = fx[0] + rx[0] * sx + ux * sy
            val dy = fx[1] + rx[1] * sx + uy * sy
            val dz = fx[2] + rx[2] * sx + uz * sy
            val dir = normalize(dx, dy, dz) ?: return null
            return PickRay(eyeX, eyeY, eyeZ, dir[0], dir[1], dir[2])
        }

        /** Unit length, or null for a degenerate direction that no ray can follow. */
        private fun normalize(x: Float, y: Float, z: Float): FloatArray? {
            val length = sqrt((x * x + y * y + z * z).toDouble()).toFloat()
            if (!(length > 1e-6f) || !length.isFinite()) return null
            return floatArrayOf(x / length, y / length, z / length)
        }
    }
}

/** One section a ray met: which one, and how far along the ray. */
class SectionHit(val section: Int, val distance: Float)
