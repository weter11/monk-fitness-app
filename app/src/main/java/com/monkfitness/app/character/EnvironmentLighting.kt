package com.monkfitness.app.character

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log2
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The lens a location is shot with. Filament's exposure is physical — aperture, shutter and ISO
 * become an EV that turns scene luminance into a pixel — so a room lit in lux needs a lens to match
 * it, and a mismatch is a frame that is uniformly too dark however bright the lights are.
 */
class EnvironmentExposure(
    val aperture: Float,
    /** Seconds: a 1/125 s shutter is `0.008f`. */
    val shutterSpeed: Float,
    val sensitivity: Float
) {

    init {
        require(aperture > 0f) { "an exposure needs a positive aperture, was $aperture" }
        require(shutterSpeed > 0f) { "an exposure needs a positive shutter speed, was $shutterSpeed" }
        require(sensitivity > 0f) { "an exposure needs a positive sensitivity, was $sensitivity" }
    }

    /** ISO-100 exposure value; a lower number is a brighter frame for the same scene. */
    val ev100: Float get() = log2(aperture * aperture / shutterSpeed) - log2(sensitivity / 100f)
}

/**
 * The sky a location's ambient term integrates: linear radiance at the horizon, at the zenith and
 * below the horizon, plus the illuminance in lux the whole term is scaled by.
 *
 * Radiance is dimensionless `[0, 1]` in the frame's own linear space — the same numbers the sky dome
 * is drawn with — so the ambient and the backdrop are two readings of one sky rather than two
 * independent guesses.
 */
class EnvironmentSky(
    val horizonRed: Float,
    val horizonGreen: Float,
    val horizonBlue: Float,
    val zenithRed: Float,
    val zenithGreen: Float,
    val zenithBlue: Float,
    val groundRed: Float,
    val groundGreen: Float,
    val groundBlue: Float,
    /** The ambient illuminance the harmonics are scaled by, in lux. */
    val lux: Float
) {

    init {
        require(lux > 0f) { "a sky needs a positive illuminance, was $lux" }
    }
}

/**
 * The ambient term as spherical harmonics, integrated from an environment's own sky.
 *
 * The sky is a two-lobe gradient — horizon to zenith above the horizon, horizon to ground below —
 * sampled on a fixed Fibonacci sphere and projected onto three bands. The result is radiance SH in
 * linear space, which is what `IndirectLight.Builder.irradiance` takes beside an intensity in lux,
 * so the ambient reads as the room's own bounce instead of a constant picked to look right.
 */
object EnvironmentLighting {

    const val BANDS = 3
    const val COEFFICIENTS = 9
    private const val SAMPLE_COUNT = 512

    /** Nine triples in `iblSH` order: constant, y, z, x, xy, yz, zz, zx, xx−yy. */
    fun harmonics(environment: CharacterEnvironment): FloatArray = harmonics(environment.sky)

    fun harmonics(sky: EnvironmentSky): FloatArray {
        val sh = FloatArray(COEFFICIENTS * 3)
        val basis = DoubleArray(COEFFICIENTS)
        val radiance = FloatArray(3)
        val golden = PI * (3.0 - sqrt(5.0))
        val weight = 4.0 * PI / SAMPLE_COUNT
        var index = 0
        while (index < SAMPLE_COUNT) {
            val y = 1.0 - 2.0 * (index + 0.5) / SAMPLE_COUNT
            val radius = sqrt(maxOf(0.0, 1.0 - y * y))
            val phi = golden * index
            val x = cos(phi) * radius
            val z = sin(phi) * radius
            basis[0] = 0.282095
            basis[1] = 0.488603 * y
            basis[2] = 0.488603 * z
            basis[3] = 0.488603 * x
            basis[4] = 1.092548 * x * y
            basis[5] = 1.092548 * y * z
            basis[6] = 0.315392 * (3.0 * z * z - 1.0)
            basis[7] = 1.092548 * x * z
            basis[8] = 0.546274 * (x * x - y * y)
            radianceInto(sky, y.toFloat(), radiance)
            var band = 0
            while (band < COEFFICIENTS) {
                val scaled = basis[band] * weight
                sh[band * 3] += (radiance[0] * scaled).toFloat()
                sh[band * 3 + 1] += (radiance[1] * scaled).toFloat()
                sh[band * 3 + 2] += (radiance[2] * scaled).toFloat()
                band++
            }
            index++
        }
        return sh
    }

    /** The sky's radiance straight up from the horizon in elevation [y] (`+1` zenith, `-1` nadir). */
    fun radianceAt(sky: EnvironmentSky, y: Float): FloatArray = FloatArray(3).also { radianceInto(sky, y, it) }

    /** Allocation-free form for the integrator's hot loop. */
    fun radianceInto(sky: EnvironmentSky, y: Float, out: FloatArray) {
        // Only the elevation matters: the gradient is rotationally symmetric about +Y, and the
        // horizon value carries the location's colour temperature, so the harmonics differ between a
        // warm loft and a cool terrace without a per-location table of coefficients.
        val t: Float
        val targetRed: Float
        val targetGreen: Float
        val targetBlue: Float
        if (y >= 0f) {
            t = smoothstep(0f, 1f, y)
            targetRed = sky.zenithRed
            targetGreen = sky.zenithGreen
            targetBlue = sky.zenithBlue
        } else {
            t = smoothstep(0f, -1f, y)
            targetRed = sky.groundRed
            targetGreen = sky.groundGreen
            targetBlue = sky.groundBlue
        }
        out[0] = sky.horizonRed + (targetRed - sky.horizonRed) * t
        out[1] = sky.horizonGreen + (targetGreen - sky.horizonGreen) * t
        out[2] = sky.horizonBlue + (targetBlue - sky.horizonBlue) * t
    }

    /** The sky's luminance averaged over the whole sphere, recovered from the constant band. */
    fun meanLuminance(sh: FloatArray): Float {
        val red = sh[0] / DC
        val green = sh[1] / DC
        val blue = sh[2] / DC
        return 0.2126f * red + 0.7152f * green + 0.0722f * blue
    }

    /** `0.282095 × 4π`: a unit-radiance sky's constant band, so dividing by it undoes the projection. */
    private const val DC = 0.282095f * 12.566371f

    private fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
        val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }
}
