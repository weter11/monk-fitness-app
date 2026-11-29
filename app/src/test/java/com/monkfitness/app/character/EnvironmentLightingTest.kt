package com.monkfitness.app.character

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * The ambient term and the lens: what the PBR pass reads when no light source is in view.
 *
 * The ambient is integrated from each location's own sky rather than tuned per room, so the
 * assertions are about the integrator's behaviour — a uniform sky projects its own radiance, a sky
 * brighter above than below tilts the first band upward — and about the three presets being far
 * enough apart to be different rooms rather than three copies of one.
 */
class EnvironmentLightingTest {

    private fun sky(
        horizon: Float,
        zenith: Float,
        ground: Float,
        lux: Float = 20_000f
    ) = EnvironmentSky(horizon, horizon, horizon, zenith, zenith, zenith, ground, ground, ground, lux)

    @Test
    fun aUniformSkyProjectsItsOwnRadianceIntoTheConstantBand() {
        val harmonics = EnvironmentLighting.harmonics(sky(horizon = 1f, zenith = 1f, ground = 1f))

        assertEquals(
            "a unit-radiance sky must integrate back to unit mean radiance",
            1.0, EnvironmentLighting.meanLuminance(harmonics).toDouble(), 0.01
        )
        // The projection is orthogonal: a uniform sky has no directional content at all.
        for (coefficient in 1 until EnvironmentLighting.COEFFICIENTS) {
            assertTrue(
                "coefficient $coefficient was ${harmonics[coefficient * 3]} for a uniform sky",
                abs(harmonics[coefficient * 3]) < 0.02f
            )
        }
    }

    @Test
    fun aSkyBrighterAboveThanBelowTiltsTheUpwardBandTheRightWay() {
        val overhead = EnvironmentLighting.harmonics(sky(horizon = 0.5f, zenith = 1f, ground = 0f))
        val underground = EnvironmentLighting.harmonics(sky(horizon = 0.5f, zenith = 0f, ground = 1f))

        assertTrue(
            "a sky lit from above must have a positive y band, was ${overhead[3]}",
            overhead[3] > 0f
        )
        assertTrue(
            "a sky lit from below must have a negative y band, was ${underground[3]}",
            underground[3] < 0f
        )
        assertEquals(
            "the two skies are mirror images, so their y bands must cancel",
            0.0, (overhead[3] + underground[3]).toDouble(), 1e-3
        )
    }

    @Test
    fun everyLocationPublishesFiniteHarmonicsThatIntegratedFromItsOwnSky() {
        for (environment in CharacterEnvironment.entries) {
            val harmonics = EnvironmentLighting.harmonics(environment)
            assertEquals("${environment.id} bands", EnvironmentLighting.COEFFICIENTS * 3, harmonics.size)
            for (value in harmonics) {
                assertTrue("${environment.id} harmonic $value is not finite", value.isFinite())
            }
            // The mean radiance must land inside the range its own sky spans, over every channel.
            val brightest = maxOf(
                environment.sky.horizonRed, environment.sky.zenithRed, environment.sky.groundRed,
                environment.sky.horizonGreen, environment.sky.zenithGreen, environment.sky.groundGreen,
                environment.sky.horizonBlue, environment.sky.zenithBlue, environment.sky.groundBlue
            )
            val mean = EnvironmentLighting.meanLuminance(harmonics)
            assertTrue(
                "${environment.id} mean radiance $mean is outside its own sky's 0..$brightest",
                mean > 0f && mean <= brightest + 1e-3f
            )
            assertTrue(
                "${environment.id} harmonics are not reproducible",
                harmonics.contentEquals(EnvironmentLighting.harmonics(environment))
            )
        }
    }

    @Test
    fun theOutdoorLocationIsTheBrightestAmbientAndTheEnclosedLoftTheDimmest() {
        fun illuminance(environment: CharacterEnvironment): Float =
            EnvironmentLighting.meanLuminance(EnvironmentLighting.harmonics(environment)) * environment.sky.lux

        val terrace = illuminance(CharacterEnvironment.OUTDOOR_TERRACE)
        val studio = illuminance(CharacterEnvironment.STUDIO)
        val loft = illuminance(CharacterEnvironment.TRAINING_LOFT)

        assertTrue(
            "the terrace's ambient ($terrace lx) must beat the loft's ($loft lx): they are the same value",
            terrace > loft * 1.5f
        )
        assertTrue("the terrace must be the brightest location, was $terrace lx", terrace > studio)
        assertTrue("the loft must be the dimmest location, was $loft lx", loft < studio)
    }

    @Test
    fun everyLocationLightsTheSideTheCameraStandsOn() {
        // The camera stands in front of the figure (+X) and the key direction is where photons travel,
        // so the key is useful exactly when its X component points back at the lens.
        for (environment in CharacterEnvironment.entries) {
            val direction = environment.key
            val length = sqrt(
                direction.directionX * direction.directionX +
                    direction.directionY * direction.directionY +
                    direction.directionZ * direction.directionZ
            )
            val front = -direction.directionX / length
            assertTrue(
                "${environment.id}'s key leaves the camera-facing side at cos $front",
                front >= 0.35f
            )
            assertTrue(
                "${environment.id}'s key is not above the figure: ${direction.directionY}",
                direction.directionY < -0.4f
            )
            // A rim that travelled the same way as the key would be a second key, not an edge light.
            assertTrue(
                "${environment.id}'s rim must come from behind the figure",
                environment.rim.directionX > 0.4f
            )
        }
    }

    @Test
    fun everyLocationIsShotWithALensThatMatchesItsKey() {
        val byKey = CharacterEnvironment.entries.sortedBy { it.key.intensity }
        var previous = Float.NEGATIVE_INFINITY
        for (environment in byKey) {
            assertTrue(
                "${environment.id}'s lens (EV ${environment.exposure.ev100}) does not match its " +
                    "${environment.key.intensity} lx key",
                environment.exposure.ev100 >= previous
            )
            previous = environment.exposure.ev100
            // Sunny-16 territory: a 60–95 klux key needs a small aperture and a short shutter, and a
            // lens outside this band either crushes the room or blows the highlights.
            assertTrue(
                "${environment.id}'s exposure value ${environment.exposure.ev100} is outside the " +
                    "daylight band",
                environment.exposure.ev100 in 12f..17f
            )
        }
    }

    @Test
    fun aBodyUnderEachLocationsOwnLuxLandsInTheMidtones() {
        // The exposure formula Filament uses: exposure = 1 / (1.2 * 2^EV). A flat surface facing the
        // key reads `albedo * keyLux / π` of luminance, and afterwards that product must sit in the
        // middle of the range rather than at either clamp.
        val albedo = 0.45f
        for (environment in CharacterEnvironment.entries) {
            val cos = 0.5f
            val luminance = albedo * environment.key.intensity * cos / Math.PI.toFloat()
            val exposure = 1f / (1.2f * Math.pow(2.0, environment.exposure.ev100.toDouble()).toFloat())
            val linear = luminance * exposure
            assertTrue(
                "${environment.id} renders a mid-grey body at $linear (want 0.1..0.6)",
                linear in 0.1f..0.6f
            )
        }
    }

    @Test
    fun theAmbientAloneCannotFloodTheRoom() {
        // Ambient is a fill, never the key: above the key's own illuminance the room would have no
        // shading at all, and the athlete would read as a flat cut-out.
        for (environment in CharacterEnvironment.entries) {
            val ambient = EnvironmentLighting.meanLuminance(EnvironmentLighting.harmonics(environment)) *
                environment.sky.lux
            assertTrue(
                "${environment.id}'s ambient ($ambient lx) is not below its key (${environment.key.intensity} lx)",
                ambient < environment.key.intensity
            )
        }
    }
}
