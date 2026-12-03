package com.monkfitness.app.character

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The terrace backdrop is painted, not built: six deterministic cubemap faces with a stone rail at
 * the horizon, mountains behind it and a warm sky above. These gates read the pixels the stage
 * uploads, so an empty or flat panorama fails instead of becoming the grey void it replaces.
 */
class ShaolinTerracePanoramaTest {

    private val size = 128
    private val panorama = ShaolinTerracePanorama.build(size)

    private fun pixel(face: Int, x: Int, y: Int): FloatArray {
        val at = (y * size + x) * 4
        return panorama.faces[face].copyOfRange(at, at + 4)
    }

    @Test
    fun theTerraceHasASkyAboveAndStoneAtTheHorizon() {
        // +Y face centre looks straight up; the balustrade is authored in a frame dropped 0.13 rad
        // below the true horizon, which at 128 px per 90-degree face is ~19 rows under the +Z centre.
        // Scan that band rather than pinning one row: the cubemap is painted top-down, and a one-row
        // assertion is a test of the row convention, not of the rail.
        val zenith = pixel(2, size / 2, size / 2)
        val horizon = (size / 2 - 8..size / 2 + 28)
            .map { pixel(4, size / 2, it) }
            .filter { it[0] in 0.15f..0.75f }
            .maxByOrNull { it[0] - it[2] }
        assertNotNull("the terrace must paint a mid-tone stone rail near the horizon", horizon)
        val rail = horizon!!
        println("terrace zenith=${zenith.take(3)} horizon=${rail.take(3)}")

        assertTrue("the zenith must be blue sky, not the clear colour", zenith[2] > zenith[0] + 0.10f)
        assertTrue("the horizon rail must be warm stone", rail[0] > rail[2])
        assertTrue("the rail must be a mid-tone, not black or white", rail[0] in 0.15f..0.75f)
        assertTrue("the rail and the sky must contrast", kotlin.math.abs(zenith[2] - rail[2]) > 0.10f)
    }

    @Test
    fun everyFaceIsFiniteAndFullyOpaque() {
        for ((face, pixels) in panorama.faces.withIndex()) {
            for (index in pixels.indices step 4) {
                val red = pixels[index]
                val green = pixels[index + 1]
                val blue = pixels[index + 2]
                val alpha = pixels[index + 3]
                assertTrue("face $face texel ${index / 4} is not finite", red.isFinite() && green.isFinite() && blue.isFinite())
                assertTrue("face $face texel ${index / 4} is negative", red >= 0f && green >= 0f && blue >= 0f)
                assertEquals("face $face texel ${index / 4} is transparent", 1f, alpha, 0f)
            }
        }
    }

    @Test
    fun thePanoramaIsDeterministic() {
        val again = ShaolinTerracePanorama.build(size)
        for (face in panorama.faces.indices) {
            assertTrue("face $face changed between builds", panorama.faces[face].contentEquals(again.faces[face]))
        }
    }

    @Test
    fun theUploadUsesEightBitSrgbRows() {
        assertEquals("black", 0, ShaolinTerracePanorama.srgbByte(0f).toInt() and 0xFF)
        assertEquals("mid grey", 188, ShaolinTerracePanorama.srgbByte(0.5f).toInt() and 0xFF)
        assertEquals("white", 255, ShaolinTerracePanorama.srgbByte(1f).toInt() and 0xFF)
        assertEquals("over-range clips to white", 255, ShaolinTerracePanorama.srgbByte(3f).toInt() and 0xFF)
        val bytes = panorama.srgbBytes()
        assertEquals("one cubemap face per face", 6, bytes.size)
        for (face in bytes) assertEquals("RGBA rows", size * size * 4, face.size)
        // The zenith is a blue sky, so the +Y face centre's blue byte exceeds its red byte.
        val centre = (size / 2 * size + size / 2) * 4
        val zenith = panorama.faces[2]
        val zenithAt = (size / 2 * size + size / 2) * 4
        assertTrue(zenith[zenithAt + 2] > zenith[zenithAt])
        assertEquals(ShaolinTerracePanorama.srgbByte(zenith[zenithAt]).toInt() and 0xFF, bytes[2][centre].toInt() and 0xFF)
    }

    @Test
    fun onlyTheTerraceAsksForTheShaolinPanorama() {
        assertEquals(ShaolinTerracePanorama.ID, CharacterEnvironment.OUTDOOR_TERRACE.panorama)
        assertNotNull(ShaolinTerracePanorama.forId(CharacterEnvironment.OUTDOOR_TERRACE.panorama))
        assertNull(ShaolinTerracePanorama.forId(CharacterEnvironment.STUDIO.panorama))
        assertNull(ShaolinTerracePanorama.forId("not_a_place"))
        assertNull("an interior never gets a cubemap", CharacterEnvironment.TRAINING_LOFT.panorama)
    }
}
