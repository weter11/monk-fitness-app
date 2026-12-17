package com.monkfitness.app.character

import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * High-altitude daylight sky for the outdoor terrace: bright alpine haze at the horizon, clear
 * daylight blue above, and three crisp, snow-capped Himalayan ranges painted into the cubemap.
 * The ranges are evaluated as functions of world direction, so the 360-degree skyline wraps across
 * the six cube faces without a seam and needs no extra mesh in the scene.
 */
internal class ShaolinTerracePanorama private constructor(
    val size: Int,
    /** Six cubemap faces (+X, -X, +Y, -Y, +Z, -Z), each RGBA8 sRGB, rows top to bottom. */
    val faces: Array<ByteArray>
) {
    fun srgbBytes(): Array<ByteArray> = faces

    companion object {
        const val ID = "shaolin_terrace"

        /** Per-face edge. Kept at 1024 so the ridge lines stay crisp on a phone screen. */
        const val FACE_SIZE = 1024
        const val FACE_COUNT = 6

        fun forId(id: String): ShaolinTerracePanorama? =
            if (id == ID) build() else null

        fun build(size: Int = FACE_SIZE): ShaolinTerracePanorama {
            val faces = Array(FACE_COUNT) { face -> ByteArray(size * size * 4) }
            val profiles = RidgeProfiles()
            val texel = 2f / size
            for (face in 0 until FACE_COUNT) {
                val out = faces[face]
                var index = 0
                for (y in 0 until size) {
                    val v = (y + 0.5f) / size * 2f - 1f
                    for (x in 0 until size) {
                        val u = (x + 0.5f) / size * 2f - 1f
                        val dx: Float
                        val dy: Float
                        val dz: Float
                        when (face) {
                            0 -> { dx = 1f; dy = -v; dz = -u }   // +X
                            1 -> { dx = -1f; dy = -v; dz = u }   // -X
                            2 -> { dx = u; dy = 1f; dz = v }     // +Y
                            3 -> { dx = u; dy = -1f; dz = -v }   // -Y
                            4 -> { dx = u; dy = -v; dz = 1f }    // +Z
                            else -> { dx = -u; dy = -v; dz = -1f } // -Z
                        }
                        val inverse = 1f / sqrt(dx * dx + dy * dy + dz * dz)
                        val nx = dx * inverse
                        val ny = dy * inverse
                        val nz = dz * inverse

                        // Bright alpine haze at the horizon lifting through a light sky blue into
                        // clear high-altitude daylight blue.
                        val clear = smoothstep(0f, 0.16f, ny)
                        val high = smoothstep(0.26f, 0.88f, ny)
                        var r = lerp(lerp(HORIZON_R, MID_R, clear), ZENITH_R, high)
                        var g = lerp(lerp(HORIZON_G, MID_G, clear), ZENITH_G, high)
                        var b = lerp(lerp(HORIZON_B, MID_B, clear), ZENITH_B, high)

                        // Below the horizon: soft atmospheric haze fading into a muted valley tone so
                        // looking down never exposes black or a hard seam.
                        val under = smoothstep(0f, 0.30f, -ny)
                        r = lerp(r, HAZE_R, under)
                        g = lerp(g, HAZE_G, under)
                        b = lerp(b, HAZE_B, under)

                        // Distant sun: broad warm bloom plus a tight core, matched to the key light so
                        // the bright side of the sky agrees with where shadows fall.
                        val dot = nx * SUN_X + ny * SUN_Y + nz * SUN_Z
                        if (dot > 0f) {
                            val d8 = dot * dot; val d4 = d8 * d8; val d8b = d4 * d4
                            val d16 = d8b * d8b
                            val d32 = d16 * d16
                            val d64 = d32 * d32
                            val glow = d8b * 0.16f + d64 * 0.75f
                            r += glow * 1.00f
                            g += glow * 0.86f
                            b += glow * 0.62f
                        }

                        // Layered ranges: only pixels in the mountain band pay for the lookup, and
                        // the profile table is precomputed per azimuth bucket.
                        if (ny > 0f && ny < MAX_RIDGE_NY) {
                            val azimuth = atan2(nz, nx)
                            val bucket = (azimuth + PI.toFloat()) * (BUCKETS / TAU)
                            var i0 = bucket.toInt()
                            val frac = bucket - i0
                            if (i0 < 0) i0 = 0
                            i0 = i0 and BUCKET_MASK
                            val i1 = (i0 + 1) and BUCKET_MASK

                            // Approximate angular height of one texel for analytic edge coverage.
                            val dominant = maxOf(kotlin.math.abs(nx), kotlin.math.abs(ny), kotlin.math.abs(nz))
                            val pixelAngle = (texel * sqrt(1f - ny * ny) / dominant.coerceAtLeast(0.35f)).coerceAtLeast(0.0004f)

                            // High snow peaks (farthest, brightest).
                            val peak = lerp(profiles.peakHeight[i0], profiles.peakHeight[i1], frac)
                            val peakCover = edgeCoverage(peak, ny, pixelAngle)
                            if (peakCover > 0f) {
                                val lit = lerp(profiles.peakLit[i0], profiles.peakLit[i1], frac)
                                val tone = lerp(profiles.peakTone[i0], profiles.peakTone[i1], frac)
                                val snowShift = lerp(profiles.peakSnow[i0], profiles.peakSnow[i1], frac)
                                val snowLine = 0.118f + 0.032f * snowShift
                                val snow = smoothstep(snowLine - 0.024f, snowLine + 0.026f, ny + 0.012f * tone)
                                val rockR = lerp(0.10f, 0.46f, lit) * (0.82f + 0.32f * tone)
                                val rockG = lerp(0.15f, 0.50f, lit) * (0.82f + 0.32f * tone)
                                val rockB = lerp(0.26f, 0.56f, lit) * (0.82f + 0.32f * tone)
                                val snowR = lerp(0.36f, 1.00f, lit)
                                val snowG = lerp(0.47f, 0.98f, lit)
                                val snowB = lerp(0.67f, 0.94f, lit)
                                var lr = lerp(rockR, snowR, snow)
                                var lg = lerp(rockG, snowG, snow)
                                var lb = lerp(rockB, snowB, snow)
                                val mist = 0.12f * (1f - smoothstep(0.06f, 0.16f, ny))
                                lr = lerp(lr, MIST_R, mist)
                                lg = lerp(lg, MIST_G, mist)
                                lb = lerp(lb, MIST_B, mist)
                                r = lerp(r, lr, peakCover)
                                g = lerp(g, lg, peakCover)
                                b = lerp(b, lb, peakCover)
                            }

                            // Mid rocky ridges with light snow and a cool mist skirt.
                            val mid = lerp(profiles.midHeight[i0], profiles.midHeight[i1], frac)
                            val midCover = edgeCoverage(mid, ny, pixelAngle)
                            if (midCover > 0f) {
                                val lit = lerp(profiles.midLit[i0], profiles.midLit[i1], frac)
                                val tone = lerp(profiles.midTone[i0], profiles.midTone[i1], frac)
                                val snowDust = smoothstep(0.095f, 0.125f, ny) * 0.55f * tone
                                val rockR = lerp(0.085f, 0.32f, lit) * (0.80f + 0.36f * tone)
                                val rockG = lerp(0.13f, 0.38f, lit) * (0.80f + 0.36f * tone)
                                val rockB = lerp(0.20f, 0.46f, lit) * (0.80f + 0.36f * tone)
                                val snowR = lerp(0.38f, 0.90f, lit)
                                val snowG = lerp(0.49f, 0.92f, lit)
                                val snowB = lerp(0.66f, 0.94f, lit)
                                var lr = lerp(rockR, snowR, snowDust)
                                var lg = lerp(rockG, snowG, snowDust)
                                var lb = lerp(rockB, snowB, snowDust)
                                val mist = 0.38f * (1f - smoothstep(0.055f, 0.115f, ny))
                                lr = lerp(lr, MIST_R, mist)
                                lg = lerp(lg, MIST_G, mist)
                                lb = lerp(lb, MIST_B, mist)
                                r = lerp(r, lr, midCover)
                                g = lerp(g, lg, midCover)
                                b = lerp(b, lb, midCover)
                            }

                            // Dark slate foothills in front, melting into the haze at their base.
                            val hill = lerp(profiles.hillHeight[i0], profiles.hillHeight[i1], frac)
                            val hillCover = edgeCoverage(hill, ny, pixelAngle)
                            if (hillCover > 0f) {
                                val lit = lerp(profiles.hillLit[i0], profiles.hillLit[i1], frac)
                                val tone = lerp(profiles.hillTone[i0], profiles.hillTone[i1], frac)
                                var lr = lerp(0.075f, 0.165f, lit) * (0.84f + 0.30f * tone)
                                var lg = lerp(0.110f, 0.220f, lit) * (0.84f + 0.30f * tone)
                                var lb = lerp(0.155f, 0.275f, lit) * (0.84f + 0.30f * tone)
                                val mist = 0.46f * (1f - smoothstep(0.030f, 0.065f, ny))
                                lr = lerp(lr, MIST_R, mist)
                                lg = lerp(lg, MIST_G, mist)
                                lb = lerp(lb, MIST_B, mist)
                                r = lerp(r, lr, hillCover)
                                g = lerp(g, lg, hillCover)
                                b = lerp(b, lb, hillCover)
                            }
                        }

                        out[index++] = srgbByte(r)
                        out[index++] = srgbByte(g)
                        out[index++] = srgbByte(b)
                        out[index++] = 255.toByte()
                    }
                }
            }
            return ShaolinTerracePanorama(size, faces)
        }

        /**
         * Precomputed per-azimuth silhouettes and facet shading for the three ranges. Sampling the
         * table with linear interpolation keeps the ridge lines smooth while the per-pixel cost is
         * a couple of lookups; all azimuth harmonics are integer, so bucket 4095 wraps back to 0.
         */
        private class RidgeProfiles {
            val peakHeight = FloatArray(BUCKETS)
            val midHeight = FloatArray(BUCKETS)
            val hillHeight = FloatArray(BUCKETS)
            val peakLit = FloatArray(BUCKETS)
            val midLit = FloatArray(BUCKETS)
            val hillLit = FloatArray(BUCKETS)
            val peakTone = FloatArray(BUCKETS)
            val midTone = FloatArray(BUCKETS)
            val hillTone = FloatArray(BUCKETS)
            val peakSnow = FloatArray(BUCKETS)

            init {
                for (index in 0 until BUCKETS) {
                    val a = index * TAU / BUCKETS

                    // Foothills: low rolling slate ridge, always above the horizon.
                    val roll = 0.5f + 0.5f * (0.60f * sin(3f * a + 0.7f) + 0.28f * sin(7f * a - 1.3f) + 0.12f * sin(11f * a + 2.1f))
                    hillHeight[index] = 0.022f + 0.018f * roll.coerceIn(0f, 1f)

                    // Mid ridges: rounded rock shoulders with sharp notches.
                    val shoulder = 0.55f * (1f - kotlin.math.abs(sin(4f * a + 0.9f))) +
                        0.30f * (1f - kotlin.math.abs(sin(9f * a - 0.4f))) +
                        0.15f * (1f - kotlin.math.abs(sin(17f * a + 1.2f)))
                    val shoulderEnvelope = 0.55f + 0.45f * (0.5f + 0.5f * sin(2f * a + 2.3f))
                    midHeight[index] = 0.052f + 0.060f * shoulder * shoulderEnvelope

                    // High peaks: jagged snow-capped summits.
                    val jag = 0.45f * (1f - kotlin.math.abs(sin(5f * a + 0.35f))) +
                        0.28f * (1f - kotlin.math.abs(sin(11f * a - 1.1f))) +
                        0.17f * (1f - kotlin.math.abs(sin(19f * a + 2.4f))) +
                        0.10f * (1f - kotlin.math.abs(sin(29f * a + 0.8f)))
                    val peakEnvelope = 0.60f + 0.40f * (0.5f + 0.5f * sin(2f * a + 1.4f))
                    peakHeight[index] = 0.085f + 0.195f * (0.30f + 0.70f * jag) * peakEnvelope

                    // Facet shading: the rock faces the viewer, tilted by a lateral noise so the
                    // key light carves sunlit and shadowed faces rather than a flat cut-out.
                    val cx = cos(a)
                    val cz = sin(a)
                    val latPeak = 0.62f * sin(23f * a + 0.5f) + 0.34f * sin(41f * a - 1.7f) + 0.18f * sin(67f * a + 2.2f)
                    val latMid = 0.58f * sin(19f * a - 0.8f) + 0.32f * sin(37f * a + 1.9f) + 0.16f * sin(59f * a - 0.3f)
                    val latHill = 0.50f * sin(13f * a + 1.1f) + 0.28f * sin(31f * a - 1.4f)

                    peakLit[index] = faceLight(cx, cz, latPeak, 0.55f, 0.85f)
                    midLit[index] = faceLight(cx, cz, latMid, 0.62f, 0.82f)
                    hillLit[index] = faceLight(cx, cz, latHill, 0.70f, 0.78f)

                    peakTone[index] = 0.5f + 0.5f * sin(47f * a + 0.9f) * sin(29f * a - 0.6f)
                    midTone[index] = 0.5f + 0.5f * sin(43f * a - 1.2f) * sin(31f * a + 0.4f)
                    hillTone[index] = 0.5f + 0.5f * sin(27f * a + 0.2f) * sin(17f * a + 1.6f)
                    peakSnow[index] = 0.5f + 0.5f * sin(37f * a + 2.0f) * sin(13f * a - 0.9f)
                }
            }
        }

        /**
         * Facet lighting for a mountain face at azimuth (cx, cz): the face points back at the
         * viewer (`-radial`), leans upward and tilts sideways with [lateral], dotted with the key
         * light so the sun-facing side of the range matches where the terrace shadows fall.
         */
        private fun faceLight(cx: Float, cz: Float, lateral: Float, radial: Float, lift: Float): Float {
            val nx = -cx * radial + (-cz) * lateral
            val nz = -cz * radial + cx * lateral
            val ny = lift
            val len = sqrt(nx * nx + ny * ny + nz * nz)
            val dot = (nx * SUN_X + ny * SUN_Y + nz * SUN_Z) / len
            return smoothstep(-0.18f, 0.68f, dot)
        }

        /** Analytic box-filter coverage of a ridge silhouette edge, in elevation units. */
        private fun edgeCoverage(ridge: Float, elevation: Float, pixelAngle: Float): Float =
            ((ridge - elevation) / pixelAngle + 0.5f).coerceIn(0f, 1f)

        fun srgbByte(value: Float): Byte {
            val clamped = value.coerceIn(0f, 1f)
            val encoded =
                if (clamped <= 0.0031308f) clamped * 12.92f
                else 1.055f * Math.pow(clamped.toDouble(), 1.0 / 2.4).toFloat() - 0.055f
            return (encoded * 255f + 0.5f).toInt().coerceIn(0, 255).toByte()
        }

        private fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
            val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
            return t * t * (3f - 2f * t)
        }

        private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t

        // Linear-light colours: bright pale alpine haze at the horizon, clear daylight blue above,
        // deeper at the zenith. Cool values avoid warm highlights that tone-map into brown mud.
        private const val HORIZON_R = 0.94f
        private const val HORIZON_G = 0.97f
        private const val HORIZON_B = 1.00f
        private const val MID_R = 0.17f
        private const val MID_G = 0.47f
        private const val MID_B = 1.00f
        private const val ZENITH_R = 0.04f
        private const val ZENITH_G = 0.14f
        private const val ZENITH_B = 0.62f
        private const val HAZE_R = 0.42f
        private const val HAZE_G = 0.46f
        private const val HAZE_B = 0.48f
        private const val MIST_R = 0.70f
        private const val MIST_G = 0.82f
        private const val MIST_B = 0.96f

        private const val MAX_RIDGE_NY = 0.30f
        private const val BUCKETS = 4096
        private const val BUCKET_MASK = BUCKETS - 1
        private const val TAU = 2f * PI.toFloat()

        // Opposite the key light's travel direction (-0.38, -0.74, 0.56), normalised.
        private const val SUN_X = 0.38f
        private const val SUN_Y = 0.74f
        private const val SUN_Z = -0.56f
    }
}
