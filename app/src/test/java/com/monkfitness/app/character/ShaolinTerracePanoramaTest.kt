package com.monkfitness.app.character

import kotlin.math.abs
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShaolinTerracePanoramaTest {

    @Test
    fun everyFaceIsCrispAndTheHorizonIsSmoothAllTheWayRound() {
        val panorama = ShaolinTerracePanorama.forId(ShaolinTerracePanorama.ID)
        assertNotNull(panorama)
        panorama!!
        assertEquals(1024, panorama.size)
        assertEquals(6, panorama.faces.size)
        for (face in panorama.faces) {
            assertEquals(panorama.size * panorama.size * 4, face.size)
        }
        // A ring just above the horizon: with a clean sky gradient the colour barely changes with
        // azimuth. Painted pillars/roof bands used to show up as large swings around this ring.
        val ring = (0 until 36).map { step ->
            val angle = step / 36.0 * Math.PI * 2
            val luminance = luminance(panorama, cos = kotlin.math.cos(angle).toFloat(), sin = kotlin.math.sin(angle).toFloat(), elevation = 0.12f)
            luminance
        }
        val spread = ring.max() - ring.min()
        // Luminance is on the 0..255 byte scale; a clean sky with only the sun glow varying around
        // the ring stays within a couple of levels.
        assertTrue("horizon ring swings by $spread around the compass", spread < 6f)
    }

    @Test
    fun theSkyIsWarmAtTheHorizonAndBlueAtTheZenith() {
        val panorama = ShaolinTerracePanorama.build(size = 256)
        val horizon = rgb(panorama, 0f, 0.02f, 1f)
        val zenith = rgb(panorama, 0f, 1f, 0f)
        val below = rgb(panorama, 0f, -0.9f, 0f)

        assertTrue("horizon should be warm: $horizon", horizon[0] > horizon[2] + 20)
        assertTrue("horizon should be bright: $horizon", horizon[0] > 180)
        assertTrue("zenith should be blue: $zenith", zenith[2] > zenith[0] + 40)
        assertTrue("below the horizon should be muted haze, not black: $below", below[0] in 80..200 && below[2] in 80..200)
    }

    @Test
    fun theSunGlowSitsWhereTheKeyLightComesFrom() {
        val panorama = ShaolinTerracePanorama.build(size = 256)
        val sunward = rgb(panorama, 0.38f, 0.68f, -0.62f)
        val away = rgb(panorama, -0.38f, 0.68f, 0.62f)
        assertTrue("sunward sky should be brighter: $sunward vs $away", lum(sunward) > lum(away) + 20)
    }

    @Test
    fun otherRoomsDoNotGetATerracePanorama() {
        assertNull(ShaolinTerracePanorama.forId("studio"))
        assertNull(ShaolinTerracePanorama.forId("loft"))
        assertNull(ShaolinTerracePanorama.forId("himalayas"))
    }

    private fun luminance(panorama: ShaolinTerracePanorama, cos: Float, sin: Float, elevation: Float): Float {
        val horizontal = sqrt(1f - elevation * elevation)
        val rgb = rgb(panorama, cos * horizontal, elevation, sin * horizontal)
        return lum(rgb)
    }

    private fun lum(rgb: IntArray): Float = 0.2126f * rgb[0] + 0.7152f * rgb[1] + 0.0722f * rgb[2]

    private fun rgb(panorama: ShaolinTerracePanorama, dx: Float, dy: Float, dz: Float): IntArray {
        val length = sqrt(dx * dx + dy * dy + dz * dz)
        val x = dx / length
        val y = dy / length
        val z = dz / length
        val ax = abs(x)
        val ay = abs(y)
        val az = abs(z)
        val face: Int
        val u: Float
        val v: Float
        when {
            ax >= ay && ax >= az -> if (x > 0) {
                face = 0; u = -z / ax; v = -y / ax
            } else {
                face = 1; u = z / ax; v = -y / ax
            }
            ay >= ax && ay >= az -> if (y > 0) {
                face = 2; u = x / ay; v = z / ay
            } else {
                face = 3; u = x / ay; v = -z / ay
            }
            else -> if (z > 0) {
                face = 4; u = x / az; v = -y / az
            } else {
                face = 5; u = -x / az; v = -y / az
            }
        }
        val size = panorama.size
        val px = ((u + 1f) * 0.5f * size).toInt().coerceIn(0, size - 1)
        val py = ((v + 1f) * 0.5f * size).toInt().coerceIn(0, size - 1)
        val index = (py * size + px) * 4
        val faceBytes = panorama.faces[face]
        return intArrayOf(
            faceBytes[index].toInt() and 0xFF,
            faceBytes[index + 1].toInt() and 0xFF,
            faceBytes[index + 2].toInt() and 0xFF
        )
    }
}
