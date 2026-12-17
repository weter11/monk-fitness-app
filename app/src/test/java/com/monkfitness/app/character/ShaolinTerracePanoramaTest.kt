package com.monkfitness.app.character

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShaolinTerracePanoramaTest {

    @Test
    fun everyFaceIsCrispAndTheMountainHorizonWrapsAllTheWayRound() {
        val panorama = ShaolinTerracePanorama.forId(ShaolinTerracePanorama.ID)
        assertNotNull(panorama)
        panorama!!
        assertEquals(1024, panorama.size)
        assertEquals(6, panorama.faces.size)
        for (face in panorama.faces) {
            assertEquals(panorama.size * panorama.size * 4, face.size)
        }
        // Close to the horizon every compass direction must be mountain, never open sky: the
        // foothills wrap all the way round and stay cool/slate rather than blue.
        var bandSpread = 0f
        var bandMin = Float.MAX_VALUE
        var bandMax = -Float.MAX_VALUE
        for (step in 0 until 36) {
            val angle = step / 36.0 * Math.PI * 2
            val dx = cos(angle).toFloat()
            val dz = sin(angle).toFloat()
            val foothills = rgb(panorama, dx, 0.02f, dz)
            assertTrue(
                "open blue sky shows through the ranges at azimuth $step: ${foothills.toList()}",
                foothills[2] - foothills[0] < 60
            )
            val ridge = lum(rgb(panorama, dx, 0.06f, dz))
            bandSpread = maxOf(bandSpread, abs(ridge - lum(rgb(panorama, dx, 0.10f, dz))))
            bandMin = minOf(bandMin, ridge)
            bandMax = maxOf(bandMax, ridge)
        }
        // Layered peaks and mist make the ridge band vary strongly around the compass.
        assertTrue("the horizon band is flat at $bandMin..$bandMax", bandMax - bandMin > 18f)
        assertTrue("the ridges do not vary vertically (spread $bandSpread)", bandSpread > 8f)
    }

    @Test
    fun theSkyAboveThePeaksIsBrightAlpineHazeAndClearBlue() {
        val panorama = ShaolinTerracePanorama.build(size = 256)
        // Above the highest summit (~16 degrees) and opposite the sun.
        val abovePeaks = rgb(panorama, -0.53f, 0.34f, 0.78f)
        val zenith = rgb(panorama, 0f, 1f, 0f)
        val below = rgb(panorama, 0f, -0.9f, 0f)

        assertTrue("the sky above the peaks is not bright alpine haze: ${abovePeaks.toList()}", lum(abovePeaks) > 150f)
        assertTrue("the sky near the horizon is muddy instead of cool: ${abovePeaks.toList()}", abovePeaks[2] > abovePeaks[0] + 40)
        assertTrue("the sky near the horizon is browner than it is bright: ${abovePeaks.toList()}", abovePeaks[1] > abovePeaks[0])
        assertTrue("zenith should be clear blue: ${zenith.toList()}", zenith[2] > zenith[0] + 40)
        assertTrue(
            "the sky did not deepen from horizon (${lum(abovePeaks)}) to zenith (${lum(zenith)})",
            lum(zenith) < lum(abovePeaks)
        )
        // No dark smeared band anywhere on the vertical climb from the peaks to the zenith.
        var previous = lum(abovePeaks)
        for (elevation in listOf(0.40f, 0.50f, 0.62f, 0.78f, 0.92f)) {
            val horizontal = sqrt(1f - elevation * elevation)
            val sample = rgb(panorama, -0.53f * horizontal, elevation, 0.78f * horizontal)
            val l = lum(sample)
            assertTrue("dark band on the climb at elevation $elevation: ${sample.toList()}", l > 90f)
            assertTrue("the sky is not blue at elevation $elevation: ${sample.toList()}", sample[2] > sample[0] + 30)
            previous = l
        }
        assertTrue("below the horizon should be muted haze, not black: ${below.toList()}", below[0] in 80..200 && below[2] in 80..200)
    }

    @Test
    fun faceSeamsAreInvisible() {
        val panorama = ShaolinTerracePanorama.build(size = 256)
        // Pairs of directions either side of the four vertical cube edges, in the mountain band.
        val seams = listOf(
            Triple(1f, 0.10f, 1f) to Triple(1f, 0.10f, 0.995f),
            Triple(-1f, 0.10f, 1f) to Triple(-1f, 0.10f, 0.995f),
            Triple(1f, 0.10f, -1f) to Triple(1f, 0.10f, -0.995f),
            Triple(-1f, 0.10f, -1f) to Triple(-1f, 0.10f, -0.995f),
            Triple(0.995f, 0.10f, 1f) to Triple(1f, 0.10f, 1f)
        )
        for ((a, b) in seams) {
            val ca = rgb(panorama, a.first, a.second, a.third)
            val cb = rgb(panorama, b.first, b.second, b.third)
            val delta = maxOf(abs(ca[0] - cb[0]), abs(ca[1] - cb[1]), abs(ca[2] - cb[2]))
            assertTrue("cube seam jumps by $delta levels: ${ca.toList()} vs ${cb.toList()}", delta <= 28)
        }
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
