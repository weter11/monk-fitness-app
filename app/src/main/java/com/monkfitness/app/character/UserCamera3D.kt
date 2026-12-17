package com.monkfitness.app.character

import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan
import kotlin.math.PI

/**
 * The user's own adjustments on top of the canonical framing: an orbit around the figure, a dolly
 * zoom and a pan of the aim point. Identity is the preset view exactly, bit for bit, so "reset"
 * simply returns this value and the canonical camera comes back untouched.
 *
 * The state is deliberately unit-free where it can be: yaw and pitch are radians, zoom is a
 * distance multiplier, pan is whole viewport heights measured at the aim plane. That keeps the
 * gesture maths testable without a Compose or Filament frame.
 */
data class UserCamera3D(
    val yawRadians: Float = 0f,
    val pitchRadians: Float = 0f,
    val zoom: Float = 1f,
    val panRight: Float = 0f,
    val panUp: Float = 0f
) {

    val isIdentity: Boolean
        get() = yawRadians == 0f && pitchRadians == 0f && zoom == 1f &&
            panRight == 0f && panUp == 0f

    /** Drops every user adjustment and returns the canonical preset view. */
    fun reset(): UserCamera3D = IDENTITY

    /** Pinch by [factor] (`> 1` zooms in): the eye moves closer to the aim point. */
    fun zoomedBy(factor: Float): UserCamera3D {
        if (!factor.isFinite() || factor <= 0f) return this
        return copy(zoom = (zoom / factor).coerceIn(MIN_ZOOM_SCALE, MAX_ZOOM_SCALE))
    }

    /** One-finger drag: horizontal turns around the figure, vertical tilts the lens. */
    fun orbitedByPixels(deltaX: Float, deltaY: Float, viewportHeight: Int): UserCamera3D {
        if (!deltaX.isFinite() || !deltaY.isFinite()) return this
        val height = viewportHeight.coerceAtLeast(1).toFloat()
        val radiansPerPixel = ORBIT_RADIANS_PER_HEIGHT / height
        return copy(
            yawRadians = wrapAngle(yawRadians + deltaX * radiansPerPixel),
            pitchRadians = (pitchRadians - deltaY * radiansPerPixel)
                .coerceIn(-MAX_PITCH_RADIANS, MAX_PITCH_RADIANS)
        )
    }

    /** Two-finger drag: shifts the aim point over the figure in the screen plane. */
    fun pannedByPixels(deltaX: Float, deltaY: Float, viewportHeight: Int): UserCamera3D {
        if (!deltaX.isFinite() || !deltaY.isFinite()) return this
        val height = viewportHeight.coerceAtLeast(1).toFloat()
        return copy(
            panRight = (panRight - deltaX / height).coerceIn(-MAX_PAN_FRACTION, MAX_PAN_FRACTION),
            panUp = (panUp + deltaY / height).coerceIn(-MAX_PAN_FRACTION, MAX_PAN_FRACTION)
        )
    }

    /** The effective eye-to-target distance for a canonical distance and this zoom. */
    fun distanceFor(canonicalDistance: Float): Float =
        (canonicalDistance * zoom).coerceIn(MIN_DISTANCE_METRES, MAX_DISTANCE_METRES)

    /** Interpolates toward [target]; used by the reset animation and its tests. */
    fun towards(target: UserCamera3D, fraction: Float): UserCamera3D {
        val t = fraction.coerceIn(0f, 1f)
        val yawDelta = wrapAngle(target.yawRadians - yawRadians)
        return UserCamera3D(
            yawRadians = wrapAngle(yawRadians + yawDelta * t),
            pitchRadians = pitchRadians + (target.pitchRadians - pitchRadians) * t,
            zoom = zoom + (target.zoom - zoom) * t,
            panRight = panRight + (target.panRight - panRight) * t,
            panUp = panUp + (target.panUp - panUp) * t
        )
    }

    /**
     * Applies orbit, zoom and pan to [canonical]. Identity returns the canonical view unchanged,
     * which is what makes a reset exact rather than an approximation.
     */
    fun applyTo(canonical: CameraView3D): CameraView3D {
        if (isIdentity) return canonical
        val dx = canonical.eyeX - canonical.targetX
        val dy = canonical.eyeY - canonical.targetY
        val dz = canonical.eyeZ - canonical.targetZ
        val canonicalDistance = sqrt(dx * dx + dy * dy + dz * dz)
        if (!canonicalDistance.isFinite() || canonicalDistance <= 1e-4f) return canonical

        val toEyeX = dx / canonicalDistance
        val toEyeY = dy / canonicalDistance
        val toEyeZ = dz / canonicalDistance
        val azimuth = atan2(toEyeX, toEyeZ)
        val elevation = asin(toEyeY.coerceIn(-1f, 1f))
        val nextAzimuth = azimuth + yawRadians
        val nextElevation = (elevation + pitchRadians).coerceIn(-MAX_ELEVATION_RADIANS, MAX_ELEVATION_RADIANS)
        val cosElevation = cos(nextElevation)
        // Direction from target to eye, in asset space (+Y is up).
        val dirX = cosElevation * sin(nextAzimuth)
        val dirY = sin(nextElevation)
        val dirZ = cosElevation * cos(nextAzimuth)

        // Screen-up for this view: world up with its forward component removed, so the horizon
        // stays level at every orbit angle and never rolls.
        val forwardX = -dirX
        val forwardY = -dirY
        val forwardZ = -dirZ
        val forwardDotUp = -dirY
        var upX = -forwardX * forwardDotUp
        var upY = 1f - forwardY * forwardDotUp
        var upZ = -forwardZ * forwardDotUp
        val upLength = sqrt(upX * upX + upY * upY + upZ * upZ)
        if (upLength > 1e-5f) {
            upX /= upLength
            upY /= upLength
            upZ /= upLength
        } else {
            upX = 0f
            upY = 1f
            upZ = 0f
        }
        // Screen-right = forward x up.
        var rightX = forwardY * upZ - forwardZ * upY
        var rightY = forwardZ * upX - forwardX * upZ
        var rightZ = forwardX * upY - forwardY * upX
        val rightLength = sqrt(rightX * rightX + rightY * rightY + rightZ * rightZ)
        if (rightLength > 1e-5f) {
            rightX /= rightLength
            rightY /= rightLength
            rightZ /= rightLength
        }

        val distance = distanceFor(canonicalDistance)
        val tanHalfFov = tan(Math.toRadians(canonical.fovVerticalDegrees / 2.0)).toFloat()
        val visibleHeight = 2f * distance * tanHalfFov
        val targetX = canonical.targetX +
            rightX * panRight * visibleHeight + upX * panUp * visibleHeight
        val targetY = canonical.targetY +
            rightY * panRight * visibleHeight + upY * panUp * visibleHeight
        val targetZ = canonical.targetZ +
            rightZ * panRight * visibleHeight + upZ * panUp * visibleHeight

        val eyeX = targetX + dirX * distance
        // `dir` points from the aim point towards the eye. Tilting down must never push the eye
        // through the deck plane: the generated floor is single-sided, so a view from underneath
        // would look straight through it into the sky box. A small clearance keeps the orbit above
        // the ground at every tilt.
        val eyeY = maxOf(targetY + dirY * distance, MIN_EYE_HEIGHT_METRES)
        val eyeZ = targetZ + dirZ * distance

        return CameraView3D(
            eyeX = eyeX,
            eyeY = eyeY,
            eyeZ = eyeZ,
            targetX = targetX,
            targetY = targetY,
            targetZ = targetZ,
            upX = upX,
            upY = upY,
            upZ = upZ,
            fovVerticalDegrees = canonical.fovVerticalDegrees
        )
    }

    companion object {
        /** Distance bounds shared by every preset; the near plane is 5 cm so 45 cm is safe. */
        const val MIN_DISTANCE_METRES = 0.45f
        const val MAX_DISTANCE_METRES = 8f

        /** Zoom is a multiplier on the preset's solved distance. */
        const val MIN_ZOOM_SCALE = 0.25f
        const val MAX_ZOOM_SCALE = 3.5f

        /** Tilt is clamped short of the poles so the up vector never has to flip. */
        const val MAX_ELEVATION_RADIANS = 1.25f
        const val MAX_PITCH_RADIANS = 1.25f

        /** Pan is bounded to one viewport height in each direction at the aim plane. */
        const val MAX_PAN_FRACTION = 1f

        /** Lowest the orbit may place the eye, so a downward tilt never dips under the floor. */
        const val MIN_EYE_HEIGHT_METRES = 0.15f

        /** A full-height drag turns about 320 degrees. */
        const val ORBIT_RADIANS_PER_HEIGHT = 5.6f

        val IDENTITY = UserCamera3D()

        private fun wrapAngle(angle: Float): Float {
            if (!angle.isFinite()) return 0f
            var wrapped = angle % (2f * PI.toFloat())
            if (wrapped > PI.toFloat()) wrapped -= 2f * PI.toFloat()
            if (wrapped <= -PI.toFloat()) wrapped += 2f * PI.toFloat()
            return wrapped
        }
    }
}
