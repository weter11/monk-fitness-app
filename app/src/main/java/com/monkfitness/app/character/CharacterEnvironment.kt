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

/**
 * A selectable training location: the lights that key the body, the sky its ambient is integrated
 * from, the lens it is shot with, the backdrop colour the renderer clears to and the sky its
 * generated geometry draws.
 *
 * An environment owns no asset. Its geometry is generated from these numbers and its mood *is* these
 * numbers, so a location change is a handful of light writes, one indirect-light rebind, one lens and
 * a scene membership change — never a load, and never a per-frame cost. The three presets are
 * deliberately far apart: a neutral high-key studio leaves the body's own silhouette as the contrast,
 * a loft is warm and enclosed behind a bright window, a terrace is low warm sun against a cool sky.
 *
 * The key of every preset travels toward `-X` at a shallow angle: the camera stands in front of the
 * figure, so a key pointing straight down leaves the side the viewer sees lit by its grazing tail
 * alone, which is a correctly exposed frame of a nearly black body.
 */
enum class CharacterEnvironment(
    val id: String,
    val key: EnvironmentLight,
    val fill: EnvironmentLight,
    val rim: EnvironmentLight,
    val sky: EnvironmentSky,
    val exposure: EnvironmentExposure,
    /**
     * The part of this location that is drawn on its own, or null for a location that draws nothing.
     *
     * Only the floor, never the walls: the deck is the one place where a shadow on the ground is what
     * makes a jump read as landing, and it is also the one room whose floor is a single part.
     */
    val floorPart: String? = null,
    /**
     * A procedural panorama bound to `Scene.skybox`, or null for an enclosed location. A skybox is a
     * texture behind the scene, not a renderable, so it cannot cross the driver's static-part limit.
     */
    val panorama: String? = null
) {

    /** Clean neutral cyc: high-key and soft, so nothing in the room competes with an X-ray inspection. */
    STUDIO(
        "studio",
        key = EnvironmentLight(1.00f, 0.97f, 0.94f, 94_000f, -0.58f, -0.70f, 0.42f),
        fill = EnvironmentLight(0.86f, 0.92f, 1.00f, 46_000f, -0.28f, -0.42f, -0.86f),
        rim = EnvironmentLight(1.00f, 1.00f, 1.00f, 54_000f, 0.82f, -0.30f, 0.25f),
        sky = EnvironmentSky(
            horizonRed = 0.60f, horizonGreen = 0.61f, horizonBlue = 0.63f,
            zenithRed = 0.50f, zenithGreen = 0.51f, zenithBlue = 0.53f,
            groundRed = 0.30f, groundGreen = 0.30f, groundBlue = 0.31f,
            lux = 28_000f
        ),
        exposure = EnvironmentExposure(aperture = 13f, shutterSpeed = 1f / 160f, sensitivity = 100f)
    ),

    /** An enclosed training loft: warm skylight, cool fill off a side wall, a window behind the mat. */
    TRAINING_LOFT(
        "loft",
        key = EnvironmentLight(1.00f, 0.93f, 0.84f, 66_000f, -0.62f, -0.72f, 0.32f),
        fill = EnvironmentLight(0.80f, 0.87f, 1.00f, 26_000f, -0.22f, -0.38f, -0.90f),
        rim = EnvironmentLight(1.00f, 0.90f, 0.78f, 32_000f, 0.84f, -0.26f, 0.30f),
        sky = EnvironmentSky(
            horizonRed = 0.42f, horizonGreen = 0.39f, horizonBlue = 0.35f,
            zenithRed = 0.50f, zenithGreen = 0.46f, zenithBlue = 0.42f,
            groundRed = 0.20f, groundGreen = 0.17f, groundBlue = 0.15f,
            lux = 16_000f
        ),
        exposure = EnvironmentExposure(aperture = 13f, shutterSpeed = 1f / 125f, sensitivity = 100f)
    ),

    /** An outdoor deck: low warm sun, blue sky bounce, and a rim that separates the body from hills. */
    OUTDOOR_TERRACE(
        "terrace",
        key = EnvironmentLight(1.00f, 0.87f, 0.72f, 128_000f, -0.38f, -0.74f, 0.56f),
        // Filament evaluates one directional light (the dominant one) unless the engine is created
        // with enableMultipleDirectionalLights, which Android's Engine.create does not expose. The
        // key is the only directional light the stage creates for the terrace; the cool fill is the
        // sky IBL. These two remain as part of the lighting model and its invariants.
        fill = EnvironmentLight(0.72f, 0.82f, 1.00f, 7_000f, -0.30f, -0.34f, -0.89f),
        rim = EnvironmentLight(1.00f, 0.92f, 0.82f, 9_000f, 0.78f, -0.18f, -0.32f),
        sky = EnvironmentSky(
            horizonRed = 0.58f, horizonGreen = 0.66f, horizonBlue = 0.77f,
            zenithRed = 0.32f, zenithGreen = 0.47f, zenithBlue = 0.75f,
            groundRed = 0.26f, groundGreen = 0.28f, groundBlue = 0.22f,
            lux = 30_000f
        ),
        exposure = EnvironmentExposure(aperture = 16f, shutterSpeed = 1f / 200f, sensitivity = 100f),
        floorPart = "Deck",
        panorama = ShaolinTerracePanorama.ID
    ),

    /**
     * A rock shelf above the cloud line: hard sun from a high left, a cold bounce off snow, and a
     * horizon that is brighter than the zenith because the air below is what scatters.
     */
    HIMALAYAN_RIDGE(
        "himalayas",
        key = EnvironmentLight(1.00f, 0.985f, 0.96f, 108_000f, -0.36f, -0.88f, 0.31f),
        fill = EnvironmentLight(0.70f, 0.83f, 1.00f, 34_000f, -0.22f, -0.30f, -0.92f),
        rim = EnvironmentLight(0.90f, 0.95f, 1.00f, 38_000f, 0.82f, -0.24f, 0.36f),
        sky = EnvironmentSky(
            horizonRed = 0.68f, horizonGreen = 0.75f, horizonBlue = 0.84f,
            zenithRed = 0.26f, zenithGreen = 0.42f, zenithBlue = 0.74f,
            groundRed = 0.30f, groundGreen = 0.31f, groundBlue = 0.33f,
            lux = 22_000f
        ),
        exposure = EnvironmentExposure(aperture = 16f, shutterSpeed = 1f / 200f, sensitivity = 100f)
    );

    /** Whether this location leaves its floor under the figure. */
    val drawsFloor: Boolean get() = floorPart != null

    /** The horizon the sky fades to and the colour a view clears to beyond the geometry. */
    val horizonRed: Float get() = sky.horizonRed
    val horizonGreen: Float get() = sky.horizonGreen
    val horizonBlue: Float get() = sky.horizonBlue

    /** The top of the generated sky dome; unused by an enclosed location. */
    val zenithRed: Float get() = sky.zenithRed
    val zenithGreen: Float get() = sky.zenithGreen
    val zenithBlue: Float get() = sky.zenithBlue

    /** The label the debug chips draw: the id, like a haircut or a garment set. */
    override fun toString(): String = id

    companion object {
        /**
         * The location a session starts in: the Shaolin terrace, whose panorama is the monastery the
         * preset belongs to. The room's own floor stays behind `RoomProbe` — the painted skybox costs
         * no renderable, which is the only backdrop this driver can hold beside the body.
         */
        val DEFAULT: CharacterEnvironment = OUTDOOR_TERRACE

        fun of(id: String): CharacterEnvironment? = entries.firstOrNull { it.id == id }
    }
}
