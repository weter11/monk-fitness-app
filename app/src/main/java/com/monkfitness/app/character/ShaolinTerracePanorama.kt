package com.monkfitness.app.character

/**
 * Clean daylight sky for the outdoor terrace: a smooth warm-horizon-to-blue-zenith gradient with a
 * soft sun glow and haze under the horizon. No painted architecture — the terrace itself is real
 * geometry now, so anything baked into the sky would slide across it when the camera orbits.
 */
internal class ShaolinTerracePanorama private constructor(
    val size: Int,
    /** Six cubemap faces (+X, -X, +Y, -Y, +Z, -Z), each RGBA8 sRGB, rows top to bottom. */
    val faces: Array<ByteArray>
) {
    fun srgbBytes(): Array<ByteArray> = faces

    companion object {
        const val ID = "shaolin_terrace"

        /** Per-face edge. Kept at 1024 so the horizon band stays smooth on a phone screen. */
        const val FACE_SIZE = 1024
        const val FACE_COUNT = 6

        fun forId(id: String): ShaolinTerracePanorama? =
            if (id == ID) build() else null

        fun build(size: Int = FACE_SIZE): ShaolinTerracePanorama {
            val faces = Array(FACE_COUNT) { face -> ByteArray(size * size * 4) }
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
                        val inverse = 1f / kotlin.math.sqrt(dx * dx + dy * dy + dz * dz)
                        val nx = dx * inverse
                        val ny = dy * inverse
                        val nz = dz * inverse

                        // Horizon haze -> clear sky blue -> deeper zenith.
                        val horizon = smoothstep(0f, 0.11f, ny)
                        val high = smoothstep(0.20f, 0.85f, ny)
                        var r = lerp(lerp(HORIZON_R, MID_R, horizon), ZENITH_R, high)
                        var g = lerp(lerp(HORIZON_G, MID_G, horizon), ZENITH_G, high)
                        var b = lerp(lerp(HORIZON_B, MID_B, horizon), ZENITH_B, high)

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

                        out[index++] = srgbByte(r)
                        out[index++] = srgbByte(g)
                        out[index++] = srgbByte(b)
                        out[index++] = 255.toByte()
                    }
                }
            }
            return ShaolinTerracePanorama(size, faces)
        }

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

        // Linear-light colours: a warm pale horizon, clear daylight blue above, deeper at the zenith.
        private const val HORIZON_R = 1.00f
        private const val HORIZON_G = 0.74f
        private const val HORIZON_B = 0.46f
        private const val MID_R = 0.14f
        private const val MID_G = 0.42f
        private const val MID_B = 1.00f
        private const val ZENITH_R = 0.02f
        private const val ZENITH_G = 0.11f
        private const val ZENITH_B = 0.58f
        private const val HAZE_R = 0.42f
        private const val HAZE_G = 0.46f
        private const val HAZE_B = 0.48f

        // Opposite the key light's travel direction (-0.38, -0.74, 0.56), normalised.
        private const val SUN_X = 0.38f
        private const val SUN_Y = 0.74f
        private const val SUN_Z = -0.56f
    }
}
