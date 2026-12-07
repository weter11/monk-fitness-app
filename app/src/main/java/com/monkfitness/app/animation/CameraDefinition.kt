package com.monkfitness.app.animation

data class CameraDefinition(
    val defaultYaw: Float = 1.19f,
    // A level eye line: at 0.22 rad the camera sat 1.62 m up and looked down onto the crown, which
    // read as a hunch even when the spine was upright. The framer aims at the pose envelope's centre,
    // so a zero pitch keeps the eye at that height and the look direction horizontal.
    val defaultPitch: Float = 0f,
    val defaultZoom: Float = 1.3f,
    val minYaw: Float = -1.5708f, // -90 degrees
    val maxYaw: Float = 1.5708f,  // +90 degrees
    val minZoom: Float = 0.5f,
    val maxZoom: Float = 3.0f,
    val allowRotation: Boolean = true,
    val allowZoom: Boolean = true
) {
    companion object {
        val DEFAULT = CameraDefinition()
    }
}
