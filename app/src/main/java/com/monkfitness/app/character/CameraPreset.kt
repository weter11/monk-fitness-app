package com.monkfitness.app.character

import com.monkfitness.app.animation.CameraDefinition

/**
 * A viewing angle the user can ask for, as a rotation about the subject away from the exercise's own
 * authored viewpoint.
 *
 * The authored camera is the shot the exercise was designed to be read from, so [AUTO] is the default
 * and every other preset is an offset from it rather than an absolute azimuth: a preset then works on
 * a squat and a floor press alike, where a fixed world azimuth would show one of them from behind.
 * The offset is applied where the camera basis is built, never as a transform on the stage, so a
 * preset change is a re-frame and not a scene mutation.
 */
enum class CameraPreset(val id: String, val yawOffsetDegrees: Float) {
    AUTO("auto", 0f),
    LEFT("left", -45f),
    RIGHT("right", 45f),
    SIDE("side", 90f),
    BACK("back", 180f);

    /** The authored azimuth this preset shows the exercise from, in radians. */
    fun yawRadians(authored: Float): Float = authored + Math.toRadians(yawOffsetDegrees.toDouble()).toFloat()

    companion object {
        val DEFAULT: CameraPreset = AUTO

        /** The authored yaw a pose declares, falling back to the runtime's own 3/4 view when unset. */
        fun authoredYaw(definition: CameraDefinition): Float {
            val unset = definition.defaultYaw == 0f && definition.defaultPitch == 0f
            return if (unset) CameraDefinition.DEFAULT.defaultYaw else definition.defaultYaw
        }
    }
}
