package com.monkfitness.app.character

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * A procedural Shaolin terrace panorama: a stone balustrade on the horizon, layered mountain peaks
 * behind it and a golden-hour sky, painted into the six faces of an OpenGL-order cubemap.
 *
 * It is geometry-free by design. The Adreno render pass on this handset faults as soon as an
 * app-generated static renderable shares the scene with the skinned body, so a backdrop made of
 * triangles is not an option. A `Scene.skybox` is a single texture the renderer samples behind every
 * object and costs zero renderables, which is why the terrace is painted here instead of built.
 *
 * Directions are Filament's: `+Y` up, `+Z` towards the camera's default look, and the cubemap faces
 * in `+X, -X, +Y, -Y, +Z, -Z` order. Every texel is a linear-radiance RGB triple, alpha 1.
 */
internal class ShaolinTerracePanorama(
    val size: Int,
    /** Six `size * size * 4` linear RGBA faces, in cubemap face order. */
    val faces: Array<FloatArray>
) {

    init {
        require(size > 0) { "a panorama needs a face size" }
        require(faces.size == FACE_COUNT) { "a cubemap has ${FACE_COUNT} faces, this has ${faces.size}" }
        for (face in faces) {
            require(face.size == size * size * 4) { "face is ${face.size} floats for $size² RGBA" }
        }
    }

    /**
     * The six faces as 8-bit sRGB RGBA rows. A skybox is sampled on every driver this app targets, and
     * an LDR cubemap is the least surprising upload path: no float filterability, no half encoding.
     * RGBA rather than RGB because `SRGB8_ALPHA8` is the format the garment maps already upload with.
     */
    fun srgbBytes(): Array<ByteArray> = Array(FACE_COUNT) { index ->
        val source = faces[index]
        val out = ByteArray(source.size)
        var at = 0
        while (at < source.size) {
            out[at] = srgbByte(source[at])
            out[at + 1] = srgbByte(source[at + 1])
            out[at + 2] = srgbByte(source[at + 2])
            out[at + 3] = 0xFF.toByte()
            at += 4
        }
        out
    }

    companion object {
        const val ID = "shaolin_terrace"
        private const val FACE_COUNT = 6
        private const val FACE_SIZE = 512
        /**
         * Radians the terrace frame is shifted from the true horizon. The card's camera looks down
         * 0.22 rad at the figure, so the true horizon lands in the upper fifth of the frame; the rail
         * is authored just under it, where the ground the figure stands on meets the valley.
         */
        private const val HORIZON_DROP = -0.10f

        /** The panorama an environment id names, or null when that location draws its own sky. */
        fun forId(id: String?): ShaolinTerracePanorama? =
            if (id == ID) build(FACE_SIZE) else null

        /** Two calls return identical faces: the backdrop is authored, never sampled from a clock. */
        fun build(size: Int = FACE_SIZE): ShaolinTerracePanorama {
            val faces = Array(FACE_COUNT) { face -> FloatArray(size * size * 4) }
            val half = size / 2f
            for (face in 0 until FACE_COUNT) {
                val pixels = faces[face]
                var at = 0
                for (y in 0 until size) {
                    // Image row 0 is the top of a face, and the OpenGL face mapping below takes `v`
                    // as the vertical of the face itself — so v runs from -1 at row 0 to +1 at the
                    // last row. Flipping it here painted the panorama upside down: the green valley
                    // filled the top of the card and the warm sky sat under the figure's feet.
                    val v = (y + 0.5f) / half - 1f
                    for (x in 0 until size) {
                        val u = (x + 0.5f) / half - 1f
                        val direction = direction(face, u, v)
                        val colour = sample(direction)
                        pixels[at++] = colour[0]
                        pixels[at++] = colour[1]
                        pixels[at++] = colour[2]
                        pixels[at++] = 1f
                    }
                }
            }
            return ShaolinTerracePanorama(size, faces)
        }

        /** The OpenGL cube-face mapping: `v` grows downward, `u` to the right of each face. */
        private fun direction(face: Int, u: Float, v: Float): FloatArray {
            val x: Float
            val y: Float
            val z: Float
            when (face) {
                0 -> { x = 1f; y = -v; z = -u }
                1 -> { x = -1f; y = -v; z = u }
                2 -> { x = u; y = 1f; z = v }
                3 -> { x = u; y = -1f; z = -v }
                4 -> { x = u; y = -v; z = 1f }
                else -> { x = -u; y = -v; z = -1f }
            }
            val length = sqrt(x * x + y * y + z * z)
            return floatArrayOf(x / length, y / length, z / length)
        }

        private fun sample(direction: FloatArray): FloatArray {
            val dx = direction[0]
            val dy = direction[1]
            val dz = direction[2]
            // The card's camera looks down at a standing figure by the pose's own pitch (~0.22 rad),
            // so the geometric horizon lands in the top fifth of the frame. Painting the terrace at
            // true elevation 0 put the balustrade and its posts at that top edge as stretched
            // stripes. The scenery is authored in a frame dropped by HORIZON_DROP, which puts the
            // rail just above the figure's shoulders where the camera actually looks.
            val elevation = asin(dy.coerceIn(-1f, 1f)) - HORIZON_DROP
            val azimuth = atan2(dz, dx)
            val ridge = ridgeElevation(azimuth)

            var red: Float
            var green: Float
            var blue: Float

            if (elevation >= ridge) {
                // Golden hour: warm at the horizon, cool blue overhead, with the sun low in the east.
                val t = smoothstep(0.0f, 0.85f, elevation)
                red = lerp(1.02f, 0.20f, t)
                green = lerp(0.70f, 0.34f, t)
                blue = lerp(0.40f, 0.62f, t)
                val sun = max(0f, dx * SUN_X + dy * SUN_Y + dz * SUN_Z)
                val glow = sun.pow(12) * 0.18f + sun.pow(220) * 3.2f
                red += glow
                green += glow * 0.72f
                blue += glow * 0.42f
                // A thin band of haze just above the peaks keeps the ridge from cutting the sky.
                val haze = 1f - smoothstep(ridge, ridge + 0.12f, elevation)
                red = lerp(red, 0.86f, haze * 0.14f)
                green = lerp(green, 0.64f, haze * 0.12f)
                blue = lerp(blue, 0.45f, haze * 0.08f)
            } else {
                // Rock and snow: the ridge is the silhouette, so its colour follows the same field.
                val below = ((ridge - elevation) / max(ridge, 1e-3f)).coerceIn(0f, 1f)
                val rock = 0.085f + 0.055f * valueNoise(azimuth * 7.0f, elevation * 40.0f)
                val snow = smoothstep(0.46f, 0.84f, 1f - below + 0.10f * ridgeNoise(azimuth))
                red = lerp(rock * 1.04f, 0.80f, snow)
                green = lerp(rock, 0.83f, snow)
                blue = lerp(rock * 0.98f, 0.88f, snow)
                // Distance haze: the base of the range melts into the same horizon the sky starts from.
                val haze = (1f - below).pow(1.6f) * 0.82f
                red = lerp(red, 0.98f, haze)
                green = lerp(green, 0.70f, haze)
                blue = lerp(blue, 0.44f, haze)
            }

            // The card's camera is aimed at a figure, so most of what a player sees is *below* the
            // geometric horizon. Paint that band as the terrace's own backdrop — a hazy valley, a
            // mountain range, then golden-hour haze behind the balustrade — so the card reads as a
            // monastery terrace even when the true horizon is above its top border.
            if (elevation < 0f) {
                val t = smoothstep(-0.40f, 0f, elevation)
                val goldR = lerp(0.98f, 1.05f, t)
                val goldG = lerp(0.56f, 0.66f, t)
                val goldB = lerp(0.26f, 0.34f, t)
                // Below the horizon the card sees the range itself; the gold sky starts at the true
                // horizon above. A ridge line at 1.20 keeps the whole lower band mountain, never the
                // flat gold haze that read as a beige wall through the balusters.
                val ridgeLine = 1.20f
                val rock = 1f - smoothstep(ridgeLine - 0.04f, ridgeLine + 0.04f, t)
                val peak = 0.10f + 0.07f * valueNoise(azimuth * 9f, elevation * 30f)
                val snow = smoothstep(0.42f, 0.90f, t) * 0.55f
                red = lerp(goldR, peak * 1.02f + snow * 0.72f, rock)
                green = lerp(goldG, peak * 1.06f + snow * 0.74f, rock)
                blue = lerp(goldB, peak * 1.16f + snow * 0.80f, rock)
                val mist = 0.24f + 0.04f * valueNoise(azimuth * 5.0f, 3.1f)
                val bottom = 1f - smoothstep(0.0f, 0.18f, t)
                red = lerp(red, mist * 0.94f, bottom)
                green = lerp(green, mist, bottom)
                blue = lerp(blue, mist * 0.92f, bottom)
            }

            // The terrace balustrade: a low stone wall at the horizon with posts, deep enough in
            // elevation that a card camera aimed at a standing figure still puts it behind the body.
            // Open balustrade, not a parapet: a thin bottom/top rail and vertical posts, so the
            // mountain-and-gold band painted below the horizon shows through the gaps.
            val rail = band(elevation, -0.042f, -0.034f, 0.003f)
            val topRail = band(elevation, 0.010f, 0.020f, 0.004f)
            val post = if (postAt(azimuth)) band(elevation, -0.040f, 0.020f, 0.004f) else 0f
            val stone = rail + topRail + post
            if (stone > 0f) {
                val grain = valueNoise(azimuth * 30.0f, elevation * 160.0f) * 0.06f
                // Dark recesses between the posts read as balusters instead of a flat parapet.
                val shade = if (postAt(azimuth)) 1f else 0.55f
                val warm = (0.30f + grain) * shade
                val mix = stone.coerceIn(0f, 1f)
                red = lerp(red, warm * 1.08f, mix)
                green = lerp(green, warm * 0.94f, mix)
                blue = lerp(blue, warm * 0.80f, mix)
            }

            return floatArrayOf(
                red.coerceIn(0f, 6f),
                green.coerceIn(0f, 6f),
                blue.coerceIn(0f, 6f)
            )
        }

        /** The distant skyline, radians above the horizon, as a wrapped sum of ridges. */
        private fun ridgeElevation(azimuth: Float): Float {
            // Halved against the first cut: a 45-degree lens sees only ~20 degrees above the figure,
            // so a 20-degree massif pushed the golden sky off the top of the frame.
            // A low range: the card's lens sees ~20 degrees above the figure, so peaks taller than
            // that are the whole background and the golden sky never enters the frame.
            val base = 0.060f +
                0.032f * (0.5f + 0.5f * sin(3f * azimuth + 1.2f)) +
                0.024f * (0.5f + 0.5f * sin(7f * azimuth - 0.4f)) +
                0.014f * (0.5f + 0.5f * sin(13f * azimuth + 2.1f))
            // One dominant massif so the silhouette reads as a place rather than a sine wave.
            val peak = 0.070f * expBell(wrapRadians(azimuth - 0.85f), 0.30f)
            return base + peak + 0.008f * (ridgeNoise(azimuth) - 0.5f)
        }

        private fun ridgeNoise(azimuth: Float): Float =
            valueNoise(cos(azimuth) * 2.7f + 5.4f, sin(azimuth) * 2.7f - 3.1f)

        private fun postAt(azimuth: Float): Boolean {
            val phase = (azimuth + PI.toFloat()) / (2f * PI.toFloat()) * POSTS
            return phase - floor(phase) < POST_FRACTION
        }

        private fun expBell(x: Float, width: Float): Float {
            val t = x / width
            return kotlin.math.exp(-t * t)
        }

        private fun wrapRadians(value: Float): Float {
            var v = value
            while (v > PI) v -= (2 * PI).toFloat()
            while (v < -PI) v += (2 * PI).toFloat()
            return v
        }

        private fun band(value: Float, low: Float, high: Float, feather: Float): Float =
            smoothstep(low - feather, low + feather, value) *
                (1f - smoothstep(high - feather, high + feather, value))

        private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t

        private fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
            val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
            return t * t * (3f - 2f * t)
        }

        /** Lattice hash: identical on every run, so the skybox bytes are reproducible. */
        private fun hash(x: Int, z: Int): Float {
            var h = x * 374761393 + z * 668265263
            h = (h xor (h shr 13)) * 1274126177
            h = h xor (h shr 16)
            return (h and 0x7fffffff) / 2147483647f
        }

        private fun valueNoise(x: Float, z: Float): Float {
            val x0 = floor(x).toInt()
            val z0 = floor(z).toInt()
            val fx = x - x0
            val fz = z - z0
            val u = fx * fx * (3f - 2f * fx)
            val v = fz * fz * (3f - 2f * fz)
            val a = hash(x0, z0)
            val b = hash(x0 + 1, z0)
            val c = hash(x0, z0 + 1)
            val d = hash(x0 + 1, z0 + 1)
            return lerp(lerp(a, b, u), lerp(c, d, u), v)
        }

        /** Linear radiance to one 8-bit sRGB channel, clamped to the LDR range. */
        internal fun srgbByte(value: Float): Byte {
            val c = value.coerceIn(0f, 1f)
            val s = if (c <= 0.0031308f) c * 12.92f else 1.055f * c.pow(1f / 2.4f) - 0.055f
            return (s * 255f + 0.5f).toInt().coerceIn(0, 255).toByte()
        }

        /** The sun's direction: low in the east, in front of the figure's default view. */
        private const val SUN_X = 0.50f
        private const val SUN_Y = 0.20f
        private const val SUN_Z = 0.84f
        private const val POSTS = 64f
        private const val POST_FRACTION = 0.34f
    }
}
