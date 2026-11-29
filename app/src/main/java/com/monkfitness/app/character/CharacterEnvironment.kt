package com.monkfitness.app.character

/**
 * One directional light of an environment: colour, lux and the direction the light **travels**.
 *
 * The direction is the vector handed to Filament's `LightManager`, which points the way the photons
 * move — a key travelling `-X` stands in front of a character facing `+X`, not behind it. Directions
 * are not normalized here: the light's sign is what a reader checks, never its length.
 */
class EnvironmentLight(
    val red: Float,
    val green: Float,
    val blue: Float,
    val intensity: Float,
    val directionX: Float,
    val directionY: Float,
    val directionZ: Float
)

/** The sky term: the harmonic irradiance a PBR surface reads without any light source in view. */
class EnvironmentAmbient(
    val red: Float,
    val green: Float,
    val blue: Float,
    val intensity: Float
)

/**
 * A selectable training location: the lights that key the body, the ambient the PBR pass reads, the
 * backdrop colour the renderer clears to, and the sky its generated geometry draws.
 *
 * An environment owns no asset. Its geometry is generated from these numbers and its mood *is* these
 * numbers, so a location change is a handful of light writes and a scene membership change — never a
 * load, and never a per-frame cost. The three presets are deliberately far apart: a neutral studio
 * leaves the body's own silhouette as the only contrast, a loft is warm and enclosed, a terrace is
 * low warm sun against a cool sky, so switching visibly moves the specular lobe on skin and hair.
 */
enum class CharacterEnvironment(
    val id: String,
    val key: EnvironmentLight,
    val fill: EnvironmentLight,
    val rim: EnvironmentLight,
    val ambient: EnvironmentAmbient,
    /** The horizon the sky fades to and the colour a view clears to beyond the geometry. */
    val horizonRed: Float,
    val horizonGreen: Float,
    val horizonBlue: Float,
    /** The top of the generated sky dome; unused by an enclosed location. */
    val zenithRed: Float,
    val zenithGreen: Float,
    val zenithBlue: Float
) {

    /** Clean neutral cyc: high-key, low contrast, so nothing competes with an X-ray inspection. */
    STUDIO(
        "studio",
        key = EnvironmentLight(1.0f, 0.97f, 0.93f, 90_000f, -0.30f, -1.0f, -0.18f),
        fill = EnvironmentLight(0.86f, 0.91f, 1.0f, 35_000f, 0.45f, -0.55f, -0.35f),
        rim = EnvironmentLight(1.0f, 1.0f, 1.0f, 45_000f, 0.85f, -0.30f, 0.25f),
        ambient = EnvironmentAmbient(0.055f, 0.058f, 0.062f, 34_000f),
        horizonRed = 0.32f, horizonGreen = 0.33f, horizonBlue = 0.35f,
        zenithRed = 0.30f, zenithGreen = 0.31f, zenithBlue = 0.33f
    ),

    /** An enclosed training loft: warm skylight from above, cool fill off a side wall. */
    TRAINING_LOFT(
        "loft",
        key = EnvironmentLight(1.0f, 0.94f, 0.85f, 85_000f, -0.15f, -1.0f, -0.10f),
        fill = EnvironmentLight(0.78f, 0.86f, 1.0f, 30_000f, 0.60f, -0.35f, -0.35f),
        rim = EnvironmentLight(1.0f, 0.90f, 0.78f, 35_000f, 0.85f, -0.25f, 0.35f),
        ambient = EnvironmentAmbient(0.060f, 0.055f, 0.050f, 26_000f),
        horizonRed = 0.10f, horizonGreen = 0.11f, horizonBlue = 0.13f,
        zenithRed = 0.13f, zenithGreen = 0.135f, zenithBlue = 0.15f
    ),

    /** An outdoor deck: low warm sun, blue sky bounce, and a rim that separates the body from hills. */
    OUTDOOR_TERRACE(
        "terrace",
        key = EnvironmentLight(1.0f, 0.88f, 0.72f, 140_000f, -0.75f, -0.42f, -0.25f),
        fill = EnvironmentLight(0.72f, 0.82f, 1.0f, 40_000f, 0.25f, -0.70f, 0.30f),
        rim = EnvironmentLight(1.0f, 0.92f, 0.80f, 30_000f, 0.90f, -0.20f, -0.30f),
        ambient = EnvironmentAmbient(0.100f, 0.120f, 0.150f, 42_000f),
        horizonRed = 0.70f, horizonGreen = 0.77f, horizonBlue = 0.85f,
        zenithRed = 0.28f, zenithGreen = 0.42f, zenithBlue = 0.68f
    );

    /** The label the debug chips draw: the id, like a haircut or a garment set. */
    override fun toString(): String = id

    companion object {
        /**
         * The location a session starts in. Enclosed, so the first frame shows a floor, walls and a
         * warm key on the figure instead of a body floating in the clear colour.
         */
        val DEFAULT: CharacterEnvironment = TRAINING_LOFT

        fun of(id: String): CharacterEnvironment? = entries.firstOrNull { it.id == id }
    }
}
