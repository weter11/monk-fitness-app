package com.monkfitness.app.character

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.math.sqrt

/** The pointer-to-ray step: a tap has to become the ray the camera actually looks along. */
class PickRayTest {

    private val eye = floatArrayOf(0f, 1f, 0f)
    private val target = floatArrayOf(0f, 1f, -2f)
    private val up = floatArrayOf(0f, 1f, 0f)

    private fun ray(fov: Float = 90f, width: Int = 100, height: Int = 100, x: Float = 50f, y: Float = 50f) =
        PickRay.through(
            eyeX = eye[0], eyeY = eye[1], eyeZ = eye[2],
            forwardX = target[0] - eye[0],
            forwardY = target[1] - eye[1],
            forwardZ = target[2] - eye[2],
            upX = up[0], upY = up[1], upZ = up[2],
            fovVerticalDegrees = fov, width = width, height = height, pixelX = x, pixelY = y
        )

    @Test
    fun theCentrePixelLooksStraightDownTheCamera() {
        val centre = ray()!!
        assertEquals("the ray starts at the eye", 0f, centre.originX, 1e-6f)
        assertEquals(1f, centre.originY, 1e-6f)
        assertEquals(0f, centre.originZ, 1e-6f)
        assertEquals("the centre pixel is the forward axis", 0f, centre.directionX, 1e-6f)
        assertEquals(0f, centre.directionY, 1e-6f)
        assertEquals(-1f, centre.directionZ, 1e-6f)
    }

    @Test
    fun theEdgePixelsSpreadByTheLensAngleAndTheAspect() {
        // A square viewport and a 90° lens put the right edge at 45° from the forward axis.
        val right = ray(fov = 90f, x = 100f)!!
        assertEquals(sqrt(0.5f), right.directionX, 1e-5f)
        assertEquals(-sqrt(0.5f), right.directionZ, 1e-5f)

        val top = ray(fov = 90f, y = 0f)!!
        assertEquals(sqrt(0.5f), top.directionY, 1e-5f)
        assertEquals(-sqrt(0.5f), top.directionZ, 1e-5f)

        // A wider viewport stretches the horizontal spread by the aspect and leaves the vertical alone.
        val wide = ray(fov = 90f, width = 200, height = 100, x = 200f, y = 50f)!!
        val expectedX = (2f / sqrt(5f))
        assertEquals(expectedX, wide.directionX, 1e-5f)
        assertEquals(0f, wide.directionY, 1e-6f)
    }

    @Test
    fun aDegenerateViewportOrBasisHasNoRay() {
        assertNull("a zero-sized viewport has no pixel to pick", ray(width = 0))
        assertNull("a zero-height viewport has no pixel to pick", ray(height = 0))
        assertNull(
            "an up axis parallel to the forward has no right axis",
            PickRay.through(
                eyeX = 0f, eyeY = 0f, eyeZ = 0f,
                forwardX = 0f, forwardY = 1f, forwardZ = 0f,
                upX = 0f, upY = 1f, upZ = 0f,
                fovVerticalDegrees = 45f, width = 10, height = 10, pixelX = 5f, pixelY = 5f
            )
        )
    }
}
