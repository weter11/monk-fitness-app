package com.monkfitness.app.character

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** Which material a generated part draws with: a lit surface, or a full-bright glow. */
enum class EnvironmentSurface { LIT, GLOW }

/** Seamless PBR texture sets shipped for parts that need real surface detail instead of flat colour. */
enum class EnvironmentTextureSet {
    /** Warm laid stone tiles, four by four per repeat, with recessed mortar and bevelled edges. */
    TERRACE_TILE,
    /** Warm lime-plaster blocks for the terrace parapet and planters. */
    TERRACE_STONE,
    /** Dense procedural leaf clumps for the terrace planter bushes. */
    TERRACE_FOLIAGE
}

/**
 * One generated part: its own vertex/index streams and the surface response it draws with.
 *
 * The layout is the one an unlit or lit glTF ubershader asks for — position, two UV sets and a
 * colour — so a part can be bound without a texture. `colors` is four bytes per vertex (RGBA, linear
 * space) and is where a part's albedo, its baked distance haze and its tile variation live. A part
 * that names a [textureSet] instead gets albedo/roughness/normal maps in its queue, sampled through
 * `uv0`, with the vertex colour left white.
 */
class EnvironmentPart(
    val name: String,
    val surface: EnvironmentSurface,
    val roughness: Float,
    val metallic: Float,
    val positions: FloatArray,
    val normals: FloatArray,
    val uv0: FloatArray,
    val colors: ByteArray,
    val indices: IntArray,
    val textureSet: EnvironmentTextureSet? = null
) {

    init {
        require(positions.isNotEmpty()) { "$name has no vertices" }
        require(positions.size % 3 == 0) { "$name's positions are not xyz triples" }
        require(normals.size == positions.size) { "$name has ${normals.size} normal floats for ${positions.size} position floats" }
        require(uv0.size == vertexCount * 2) { "$name has ${uv0.size} UV floats for $vertexCount vertices" }
        require(colors.size == vertexCount * 4) { "$name has ${colors.size} colour bytes for $vertexCount vertices" }
        require(indices.isNotEmpty() && indices.size % 3 == 0) { "$name's index list is not triangles" }
        for (index in indices) require(index in 0 until vertexCount) { "$name indexes $index of $vertexCount" }
    }

    val vertexCount: Int get() = positions.size / 3

    val triangleCount: Int get() = indices.size / 3

    val minX: Float get() = coordinate(0, lowest = true)
    val maxX: Float get() = coordinate(0, lowest = false)
    val minY: Float get() = coordinate(1, lowest = true)
    val maxY: Float get() = coordinate(1, lowest = false)
    val minZ: Float get() = coordinate(2, lowest = true)
    val maxZ: Float get() = coordinate(2, lowest = false)

    private fun coordinate(axis: Int, lowest: Boolean): Float {
        var value = if (lowest) Float.MAX_VALUE else -Float.MAX_VALUE
        var index = axis
        while (index < positions.size) {
            value = if (lowest) min(value, positions[index]) else max(value, positions[index])
            index += 3
        }
        return value
    }
}

/** Everything one environment draws, generated in one deterministic pass. */
class EnvironmentMesh(val environment: CharacterEnvironment, val parts: List<EnvironmentPart>) {

    init {
        require(parts.isNotEmpty()) { "${environment.id} generated no geometry" }
    }

    val vertexCount: Int = parts.sumOf { it.vertexCount }

    val triangleCount: Int = parts.sumOf { it.triangleCount }
}

/**
 * The volume an environment leaves for the character: the floor plane, the ceiling, and the distance
 * from a horizontal point to the nearest wall.
 *
 * This is the same number the generator places its walls with and the clearance test measures the
 * corpus against, so "the room is big enough" is one predicate rather than two copies of a constant.
 */
class EnvironmentInterior(
    val label: String,
    /** Enclosing radius for a circular room, or the X half extent of a rectangular one. */
    val halfX: Float,
    /** Z half extent; ignored when [radial]. */
    val halfZ: Float,
    val radial: Boolean,
    val floorY: Float,
    val ceilingY: Float
) {

    /** Metres from `(x, z)` to the nearest enclosing surface; negative outside the room. */
    fun wallDistance(x: Float, z: Float): Float =
        if (radial) halfX - sqrt(x * x + z * z) else min(halfX - abs(x), halfZ - abs(z))
}

/**
 * The environments' geometry, generated from constants and deterministic noise: no GLB, no texture,
 * no skinned renderable.
 *
 * Two conventions hold everywhere, and the tests read them: **the walkable surface is exactly
 * `y = 0`**, and every triangle's winding agrees with the vertex normals it was built with. Distances
 * are metres in the asset space the character is drawn in (`+X` forward, `+Z` lateral), so a wall's
 * position is a length a reader can check against the rig's own.
 */
object EnvironmentGeometry {

    /** The body envelope the camera framer grows joints by; geometry keeps this clear as well. */
    const val BODY_ENVELOPE_METRES = 0.12f

    private const val TAU = 6.2831855f
    private const val HALF_PI = 1.5707964f

    fun interior(environment: CharacterEnvironment): EnvironmentInterior = when (environment) {
        CharacterEnvironment.STUDIO -> EnvironmentInterior("cove", 10f, 10f, radial = true, floorY = 0f, ceilingY = 6f)
        CharacterEnvironment.TRAINING_LOFT ->
            EnvironmentInterior("loft", 7.5f, 7.5f, radial = false, floorY = 0f, ceilingY = 4.5f)
        CharacterEnvironment.OUTDOOR_TERRACE ->
            EnvironmentInterior("deck", 9.3f, 9.3f, radial = false, floorY = 0f, ceilingY = 40f)
        CharacterEnvironment.HIMALAYAN_RIDGE ->
            EnvironmentInterior("ridge", 8f, 8f, radial = true, floorY = 0f, ceilingY = 40f)
    }

    /** Generates [environment] from scratch; two calls return byte-identical streams. */
    fun build(environment: CharacterEnvironment): EnvironmentMesh = when (environment) {
        CharacterEnvironment.STUDIO -> studio(environment)
        CharacterEnvironment.TRAINING_LOFT -> loft(environment)
        CharacterEnvironment.OUTDOOR_TERRACE -> terrace(environment)
        CharacterEnvironment.HIMALAYAN_RIDGE -> himalayas(environment)
    }

    // ---- Studio: a seamless neutral cyc, so nothing in the frame competes with the anatomy ----

    private fun studio(environment: CharacterEnvironment): EnvironmentMesh {
        val parts = ArrayList<EnvironmentPart>(3)
        parts += studioFloor()
        parts += studioCove()
        parts += studioCeiling()
        return EnvironmentMesh(environment, parts)
    }

    /**
     * A disc rather than a square: the cove is a cylinder, and a square floor would wedge its corners
     * through the wall. The centre is a fan, the rest concentric rings, so the vignette is smooth.
     */
    private fun studioFloor(): EnvironmentPart = disc(
        name = "Floor", radius = 10f, rings = 10, segments = 64, y = 0f, normalY = 1f,
        shadeNear = 0.44f, shadeFar = 0.29f, roughness = 0.55f
    )

    /** The cove's lid: without it the top of the cylinder is a hole onto the clear colour. */
    private fun studioCeiling(): EnvironmentPart = disc(
        name = "Ceiling", radius = 10f, rings = 6, segments = 48, y = 6f, normalY = -1f,
        shadeNear = 0.40f, shadeFar = 0.34f, roughness = 0.95f
    )

    private fun disc(
        name: String,
        radius: Float,
        rings: Int,
        segments: Int,
        y: Float,
        normalY: Float,
        shadeNear: Float,
        shadeFar: Float,
        roughness: Float
    ): EnvironmentPart {
        val builder = MeshBuilder()
        fun vertex(r: Float, angle: Float): EnvVertex {
            val shade = lerp(shadeNear, shadeFar, smoothstep(0.5f, radius, r))
            return EnvVertex(
                cos(angle) * r, y, sin(angle) * r,
                0f, normalY, 0f,
                shade * 0.99f, shade, shade * 1.01f,
                r, angle
            )
        }
        val centre = vertex(0f, 0f)
        for (segment in 0 until segments) {
            val a0 = TAU * segment / segments
            val a1 = TAU * (segment + 1) / segments
            builder.triangle(centre, vertex(radius / rings, a0), vertex(radius / rings, a1))
        }
        for (ring in 1 until rings) {
            val inner = radius * ring / rings
            val outer = radius * (ring + 1) / rings
            for (segment in 0 until segments) {
                val a0 = TAU * segment / segments
                val a1 = TAU * (segment + 1) / segments
                builder.quad(
                    vertex(inner, a0), vertex(inner, a1),
                    vertex(outer, a1), vertex(outer, a0)
                )
            }
        }
        return builder.part(name, EnvironmentSurface.LIT, roughness)
    }

    /** The cove: a cylinder seen from inside, bright at the floor and dimmer towards the top. */
    private fun studioCove(): EnvironmentPart {
        val radius = 10f
        val height = 6f
        val segments = 48
        val rows = 3
        val builder = MeshBuilder()
        for (row in 0 until rows) {
            val y0 = height * row / rows
            val y1 = height * (row + 1) / rows
            for (segment in 0 until segments) {
                val a0 = TAU * segment / segments
                val a1 = TAU * (segment + 1) / segments
                builder.quad(
                    coveVertex(radius, a0, y0), coveVertex(radius, a1, y0),
                    coveVertex(radius, a1, y1), coveVertex(radius, a0, y1)
                )
            }
        }
        return builder.part("Cove", EnvironmentSurface.LIT, roughness = 0.88f)
    }

    private fun coveVertex(radius: Float, angle: Float, y: Float): EnvVertex {
        val x = cos(angle) * radius
        val z = sin(angle) * radius
        val shade = lerp(0.62f, 0.40f, smoothstep(0f, 6f, y))
        return EnvVertex(x, y, z, -cos(angle), 0f, -sin(angle), shade * 0.99f, shade, shade * 1.01f, angle * radius, y)
    }

    // ---- Loft: floor tiles, a rubber mat cut out of them, walls, baseboards and glow panels ----

    private fun loft(environment: CharacterEnvironment): EnvironmentMesh {
        val half = 7.5f
        val height = 4.5f
        val parts = ArrayList<EnvironmentPart>(10)
        parts += loftFloor(half)
        parts += loftMat(half)
        parts += loftWalls(half, height)
        parts += loftBaseboards(half)
        parts += loftCeiling(half, height)
        parts += loftSkylight()
        parts += loftSoftbox(z = -3.6f, name = "SoftboxBack")
        parts += loftSoftbox(z = 3.6f, name = "SoftboxFront")
        parts += loftWindow(half)
        return EnvironmentMesh(environment, parts)
    }

    /**
     * The tile field, cut on the mat's own edges and with the mat's cells left out: two coplanar parts
     * that meet exactly, so the mat's denser surface cannot z-fight the tiles it replaces.
     */
    private fun loftFloor(half: Float): EnvironmentPart {
        val step = 0.5f
        val xs = axisLines(-half, half, step, floatArrayOf(MAT_HALF_X))
        val zs = axisLines(-half, half, step, floatArrayOf(MAT_HALF_Z))
        val builder = MeshBuilder()
        for (i in 0 until xs.size - 1) {
            for (j in 0 until zs.size - 1) {
                if (insideMat(xs[i], xs[i + 1], zs[j], zs[j + 1])) continue
                val tone = if (((xs[i] / step).toInt() + (zs[j] / step).toInt()) and 1 == 0) 0.34f else 0.235f
                val shade = tone + 0.020f * (hash(xs[i].toInt(), zs[j].toInt()) - 0.5f)
                floorCell(builder, xs[i], xs[i + 1], zs[j], zs[j + 1], shade)
            }
        }
        return builder.part("Floor", EnvironmentSurface.LIT, roughness = 0.58f)
    }

    /** The workout mat: the same plane, a darker and much rougher rubber surface. */
    private fun loftMat(half: Float): EnvironmentPart {
        val xs = axisLines(-half, half, 0.5f, floatArrayOf(MAT_HALF_X)).filter { abs(it) <= MAT_HALF_X }
        val zs = axisLines(-half, half, 0.5f, floatArrayOf(MAT_HALF_Z)).filter { abs(it) <= MAT_HALF_Z }
        val builder = MeshBuilder()
        for (i in 0 until xs.size - 1) {
            for (j in 0 until zs.size - 1) {
                val shade = 0.115f + 0.010f * (hash(xs[i].toInt(), zs[j].toInt()) - 0.5f)
                floorCell(builder, xs[i], xs[i + 1], zs[j], zs[j + 1], shade, redScale = 1.48f, blueScale = 0.80f)
            }
        }
        return builder.part("Mat", EnvironmentSurface.LIT, roughness = 0.95f)
    }

    private fun insideMat(x0: Float, x1: Float, z0: Float, z1: Float): Boolean =
        x0 >= -MAT_HALF_X && x1 <= MAT_HALF_X && z0 >= -MAT_HALF_Z && z1 <= MAT_HALF_Z

    private fun floorCell(
        builder: MeshBuilder,
        x0: Float,
        x1: Float,
        z0: Float,
        z1: Float,
        shade: Float,
        redScale: Float = 0.99f,
        blueScale: Float = 1.01f
    ) {
        val colour = FloatArray(3) { 0f }
        colour[0] = shade * redScale
        colour[1] = shade
        colour[2] = shade * blueScale
        builder.quad(
            planVertex(x0, z0, colour), planVertex(x1, z0, colour),
            planVertex(x1, z1, colour), planVertex(x0, z1, colour)
        )
    }

    private fun planVertex(x: Float, z: Float, colour: FloatArray): EnvVertex =
        EnvVertex(x, 0f, z, 0f, 1f, 0f, colour[0], colour[1], colour[2], x, z)

    private fun loftWalls(half: Float, height: Float): EnvironmentPart {
        val builder = MeshBuilder()
        val bottom = FloatArray(3) { 0.46f }
        val top = FloatArray(3) { 0.33f }
        fun wall(a: EnvVertex, b: EnvVertex, c: EnvVertex, d: EnvVertex) = builder.quad(a, b, c, d)
        // Each wall is one quad with a vertical gradient; the room is enclosed on all four sides so a
        // camera standing up to 6 m out still sees a wall behind the figure, never the void.
        wall(
            EnvVertex(-half, 0f, -half, 0f, 0f, 1f, bottom[0], bottom[1], bottom[2], 0f, 0f),
            EnvVertex(half, 0f, -half, 0f, 0f, 1f, bottom[0], bottom[1], bottom[2], 2 * half, 0f),
            EnvVertex(half, height, -half, 0f, 0f, 1f, top[0], top[1], top[2], 2 * half, height),
            EnvVertex(-half, height, -half, 0f, 0f, 1f, top[0], top[1], top[2], 0f, height)
        )
        wall(
            EnvVertex(half, 0f, half, 0f, 0f, -1f, bottom[0], bottom[1], bottom[2], 0f, 0f),
            EnvVertex(-half, 0f, half, 0f, 0f, -1f, bottom[0], bottom[1], bottom[2], 2 * half, 0f),
            EnvVertex(-half, height, half, 0f, 0f, -1f, top[0], top[1], top[2], 2 * half, height),
            EnvVertex(half, height, half, 0f, 0f, -1f, top[0], top[1], top[2], 0f, height)
        )
        wall(
            EnvVertex(-half, 0f, half, 1f, 0f, 0f, bottom[0], bottom[1], bottom[2], 0f, 0f),
            EnvVertex(-half, 0f, -half, 1f, 0f, 0f, bottom[0], bottom[1], bottom[2], 2 * half, 0f),
            EnvVertex(-half, height, -half, 1f, 0f, 0f, top[0], top[1], top[2], 2 * half, height),
            EnvVertex(-half, height, half, 1f, 0f, 0f, top[0], top[1], top[2], 0f, height)
        )
        wall(
            EnvVertex(half, 0f, -half, -1f, 0f, 0f, bottom[0], bottom[1], bottom[2], 0f, 0f),
            EnvVertex(half, 0f, half, -1f, 0f, 0f, bottom[0], bottom[1], bottom[2], 2 * half, 0f),
            EnvVertex(half, height, half, -1f, 0f, 0f, top[0], top[1], top[2], 2 * half, height),
            EnvVertex(half, height, -half, -1f, 0f, 0f, top[0], top[1], top[2], 0f, height)
        )
        return builder.part("Walls", EnvironmentSurface.LIT, roughness = 0.90f)
    }

    /** A baseboard stands 3 cm proud of each wall, so it can never be coplanar with it. */
    private fun loftBaseboards(half: Float): EnvironmentPart {
        val height = 0.15f
        val depth = 0.03f
        val builder = MeshBuilder()
        val colour = 0.16f
        fun panel(x0: Float, z0: Float, x1: Float, z1: Float, nx: Float, nz: Float) {
            // Front face plus the shelf on top; the side walls' boards meet in the corners.
            builder.quad(
                EnvVertex(x0, 0f, z0, nx, 0f, nz, colour, colour, colour * 1.05f, 0f, 0f),
                EnvVertex(x1, 0f, z1, nx, 0f, nz, colour, colour, colour * 1.05f, 1f, 0f),
                EnvVertex(x1, height, z1, nx, 0f, nz, colour, colour, colour * 1.05f, 1f, height),
                EnvVertex(x0, height, z0, nx, 0f, nz, colour, colour, colour * 1.05f, 0f, height)
            )
            builder.quad(
                EnvVertex(x0, height, z0, 0f, 1f, 0f, colour, colour, colour, 0f, 0f),
                EnvVertex(x1, height, z1, 0f, 1f, 0f, colour, colour, colour, 1f, 0f),
                EnvVertex(x1 - nx * depth, height, z1 - nz * depth, 0f, 1f, 0f, colour, colour, colour, 1f, depth),
                EnvVertex(x0 - nx * depth, height, z0 - nz * depth, 0f, 1f, 0f, colour, colour, colour, 0f, depth)
            )
        }
        panel(-half, -half + depth, half, -half + depth, 0f, 1f)
        panel(half, half - depth, -half, half - depth, 0f, -1f)
        panel(-half + depth, half, -half + depth, -half, 1f, 0f)
        panel(half - depth, -half, half - depth, half, -1f, 0f)
        return builder.part("Baseboards", EnvironmentSurface.LIT, roughness = 0.50f)
    }

    private fun loftCeiling(half: Float, height: Float): EnvironmentPart {
        val builder = MeshBuilder()
        val shade = 0.30f
        builder.quad(
            EnvVertex(-half, height, -half, 0f, -1f, 0f, shade, shade, shade * 1.03f, 0f, 0f),
            EnvVertex(half, height, -half, 0f, -1f, 0f, shade, shade, shade * 1.03f, 1f, 0f),
            EnvVertex(half, height, half, 0f, -1f, 0f, shade, shade, shade * 1.03f, 1f, 1f),
            EnvVertex(-half, height, half, 0f, -1f, 0f, shade, shade, shade * 1.03f, 0f, 1f)
        )
        return builder.part("Ceiling", EnvironmentSurface.LIT, roughness = 0.95f)
    }

    /** The skylight strip: unlit, so it reads as a light source rather than a lit ceiling panel. */
    private fun loftSkylight(): EnvironmentPart {
        val builder = MeshBuilder()
        val y = 4.45f
        builder.quad(
            EnvVertex(-3.5f, y, -0.7f, 0f, -1f, 0f, 1f, 0.985f, 0.955f, 0f, 0f),
            EnvVertex(3.5f, y, -0.7f, 0f, -1f, 0f, 1f, 0.985f, 0.955f, 1f, 0f),
            EnvVertex(3.5f, y, 0.7f, 0f, -1f, 0f, 1f, 0.985f, 0.955f, 1f, 1f),
            EnvVertex(-3.5f, y, 0.7f, 0f, -1f, 0f, 1f, 0.985f, 0.955f, 0f, 1f)
        )
        return builder.part("Skylight", EnvironmentSurface.GLOW, roughness = 1f)
    }

    private fun loftSoftbox(z: Float, name: String): EnvironmentPart {
        val builder = MeshBuilder()
        val y = 3.3f
        builder.quad(
            EnvVertex(-1.1f, y, z - 0.55f, 0f, -1f, 0f, 1f, 0.955f, 0.885f, 0f, 0f),
            EnvVertex(1.1f, y, z - 0.55f, 0f, -1f, 0f, 1f, 0.955f, 0.885f, 1f, 0f),
            EnvVertex(1.1f, y, z + 0.55f, 0f, -1f, 0f, 1f, 0.955f, 0.885f, 1f, 1f),
            EnvVertex(-1.1f, y, z + 0.55f, 0f, -1f, 0f, 1f, 0.955f, 0.885f, 0f, 1f)
        )
        return builder.part(name, EnvironmentSurface.GLOW, roughness = 1f)
    }

    /**
     * The window on the wall the camera looks toward, with its mullions and sill.
     *
     * It is unlit, so it reads as daylight whatever the room is doing, and it is the one high-contrast
     * edge behind the figure: a lit plaster wall at this distance is a single flat value, and a body
     * in front of it has no silhouette to separate from.
     */
    private fun loftWindow(half: Float): List<EnvironmentPart> {
        val paneX = -half + 0.02f
        val y0 = 1.05f
        val y1 = 3.35f
        val z0 = -2.8f
        val z1 = 2.8f
        val pane = MeshBuilder()
        // Warm at the floor, cool at the head: the pane is a gradient, not one full-bright rectangle.
        pane.quad(
            EnvVertex(paneX, y0, z0, 1f, 0f, 0f, 1.05f, 1.00f, 0.92f, 0f, 0f),
            EnvVertex(paneX, y0, z1, 1f, 0f, 0f, 1.05f, 1.00f, 0.92f, 1f, 0f),
            EnvVertex(paneX, y1, z1, 1f, 0f, 0f, 0.90f, 0.94f, 1.00f, 1f, 1f),
            EnvVertex(paneX, y1, z0, 1f, 0f, 0f, 0.90f, 0.94f, 1.00f, 0f, 1f)
        )
        val frame = MeshBuilder()
        val barX = paneX + 0.03f
        val bar = floatArrayOf(0.18f, 0.17f, 0.16f)
        fun vertical(z: Float) {
            frame.quad(
                EnvVertex(barX, y0, z - 0.04f, 1f, 0f, 0f, bar[0], bar[1], bar[2], 0f, y0),
                EnvVertex(barX, y0, z + 0.04f, 1f, 0f, 0f, bar[0], bar[1], bar[2], 1f, y0),
                EnvVertex(barX, y1, z + 0.04f, 1f, 0f, 0f, bar[0], bar[1], bar[2], 1f, y1),
                EnvVertex(barX, y1, z - 0.04f, 1f, 0f, 0f, bar[0], bar[1], bar[2], 0f, y1)
            )
        }
        vertical(z0 + 0.04f)
        vertical(-0.94f)
        vertical(0.94f)
        vertical(z1 - 0.04f)
        frame.quad(
            EnvVertex(barX, 2.2f - 0.04f, z0, 1f, 0f, 0f, bar[0], bar[1], bar[2], 0f, 0f),
            EnvVertex(barX, 2.2f - 0.04f, z1, 1f, 0f, 0f, bar[0], bar[1], bar[2], 1f, 0f),
            EnvVertex(barX, 2.2f + 0.04f, z1, 1f, 0f, 0f, bar[0], bar[1], bar[2], 1f, 1f),
            EnvVertex(barX, 2.2f + 0.04f, z0, 1f, 0f, 0f, bar[0], bar[1], bar[2], 0f, 1f)
        )
        return listOf(
            pane.part("Window", EnvironmentSurface.GLOW, roughness = 1f),
            frame.part("WindowFrame", EnvironmentSurface.LIT, roughness = 0.45f)
        )
    }

    // ---- Terrace: tiled stone deck, plaster parapet, planters, distant hills, skybox sky ----

    private fun terrace(environment: CharacterEnvironment): EnvironmentMesh {
        val half = 10f
        val parts = ArrayList<EnvironmentPart>(6)
        parts += terraceDeck(half)
        parts += terraceParapet(half)
        parts += terracePlanters(half)
        parts += terraceSoil(half)
        parts += terraceBushes(half)
        parts += terraceHills(environment, innerRadius = half - 0.1f, outerRadius = 82f)
        return EnvironmentMesh(environment, parts)
    }

    /** Tiled stone deck: one textured plane, subdivided so lit shading and shadow cues stay smooth. */
    private fun terraceDeck(half: Float): EnvironmentPart {
        val segments = 8
        val tileMetres = 2.4f
        val builder = MeshBuilder()
        for (ix in 0 until segments) {
            val x0 = -half + 2 * half * ix / segments
            val x1 = -half + 2 * half * (ix + 1) / segments
            for (iz in 0 until segments) {
                val z0 = -half + 2 * half * iz / segments
                val z1 = -half + 2 * half * (iz + 1) / segments
                builder.quad(
                    EnvVertex(x0, 0f, z0, 0f, 1f, 0f, 1f, 1f, 1f, x0 / tileMetres, z0 / tileMetres),
                    EnvVertex(x1, 0f, z0, 0f, 1f, 0f, 1f, 1f, 1f, x1 / tileMetres, z0 / tileMetres),
                    EnvVertex(x1, 0f, z1, 0f, 1f, 0f, 1f, 1f, 1f, x1 / tileMetres, z1 / tileMetres),
                    EnvVertex(x0, 0f, z1, 0f, 1f, 0f, 1f, 1f, 1f, x0 / tileMetres, z1 / tileMetres)
                )
            }
        }
        return builder.part(
            "Deck", EnvironmentSurface.LIT, roughness = 0.62f,
            textureSet = EnvironmentTextureSet.TERRACE_TILE
        )
    }

    /**
     * Low plaster parapet around the deck with a stone cap and posts at the corners and thirds. It
     * sits at the deck's edge instead of framing the camera, so every canonical and full-orbit view
     * stays inside the deck while the perimeter still reads as an outdoor rooftop terrace.
     */
    private fun terraceParapet(half: Float): EnvironmentPart {
        val inner = half - 0.60f
        val outer = half - 0.15f
        val bottom = -0.55f
        val top = 0.90f
        val builder = MeshBuilder()
        val plaster = 1.6f

        fun verticalFace(x0: Float, z0: Float, x1: Float, z1: Float, nx: Float, nz: Float, y0: Float, y1: Float) {
            val length = sqrt((x1 - x0) * (x1 - x0) + (z1 - z0) * (z1 - z0)) / plaster
            builder.quad(
                EnvVertex(x0, y0, z0, nx, 0f, nz, 1f, 1f, 1f, 0f, y0 / plaster),
                EnvVertex(x1, y0, z1, nx, 0f, nz, 1f, 1f, 1f, length, y0 / plaster),
                EnvVertex(x1, y1, z1, nx, 0f, nz, 1f, 1f, 1f, length, y1 / plaster),
                EnvVertex(x0, y1, z0, nx, 0f, nz, 1f, 1f, 1f, 0f, y1 / plaster)
            )
        }

        fun topFace(x0: Float, z0: Float, x1: Float, z1: Float, y: Float) {
            builder.quad(
                EnvVertex(x0, y, z0, 0f, 1f, 0f, 1f, 1f, 1f, x0 / plaster, z0 / plaster),
                EnvVertex(x1, y, z0, 0f, 1f, 0f, 1f, 1f, 1f, x1 / plaster, z0 / plaster),
                EnvVertex(x1, y, z1, 0f, 1f, 0f, 1f, 1f, 1f, x1 / plaster, z1 / plaster),
                EnvVertex(x0, y, z1, 0f, 1f, 0f, 1f, 1f, 1f, x0 / plaster, z1 / plaster)
            )
        }

        // Back (-Z), front (+Z), left (-X) and right (+X) wall strips, each with an inward and an
        // outward face so the parapet is closed from both inside and outside the terrace.
        verticalFace(-outer, -outer, outer, -outer, 0f, -1f, bottom, top)
        verticalFace(-outer, -inner, outer, -inner, 0f, 1f, bottom, top)
        verticalFace(-outer, outer, outer, outer, 0f, 1f, bottom, top)
        verticalFace(-outer, inner, outer, inner, 0f, -1f, bottom, top)
        verticalFace(-outer, -inner, -outer, inner, -1f, 0f, bottom, top)
        verticalFace(-inner, -inner, -inner, inner, 1f, 0f, bottom, top)
        verticalFace(outer, -inner, outer, inner, 1f, 0f, bottom, top)
        verticalFace(inner, -inner, inner, inner, -1f, 0f, bottom, top)

        // Stone cap: four strips with no overlap so their top faces never z-fight at the corners.
        val capInner = inner - 0.06f
        val capOuter = outer + 0.06f
        val capTop = top + 0.11f
        verticalFace(-capOuter, -capOuter, capOuter, -capOuter, 0f, -1f, top, capTop)
        verticalFace(-capOuter, -capInner, capOuter, -capInner, 0f, 1f, top, capTop)
        verticalFace(-capOuter, capOuter, capOuter, capOuter, 0f, 1f, top, capTop)
        verticalFace(-capOuter, capInner, capOuter, capInner, 0f, -1f, top, capTop)
        verticalFace(-capOuter, -capInner, -capOuter, capInner, -1f, 0f, top, capTop)
        verticalFace(-capInner, -capInner, -capInner, capInner, 1f, 0f, top, capTop)
        verticalFace(capOuter, -capInner, capOuter, capInner, 1f, 0f, top, capTop)
        verticalFace(capInner, -capInner, capInner, capInner, -1f, 0f, top, capTop)
        topFace(-capOuter, -capOuter, capOuter, -capInner, capTop)
        topFace(-capOuter, capInner, capOuter, capOuter, capTop)
        topFace(-capOuter, -capInner, -capInner, capInner, capTop)
        topFace(capInner, -capInner, capOuter, capInner, capTop)

        // Posts: four corners plus three along each side, and a cap block on each.
        val mid = (inner + outer) * 0.5f
        val postHalf = 0.27f
        val postTop = 1.16f
        val postCapTop = 1.27f
        fun post(cx: Float, cz: Float) {
            terraceStoneBox(builder, cx - postHalf, cz - postHalf, cx + postHalf, cz + postHalf, top - 0.30f, postTop)
            terraceStoneBox(builder, cx - postHalf - 0.05f, cz - postHalf - 0.05f, cx + postHalf + 0.05f, cz + postHalf + 0.05f, postTop, postCapTop)
        }
        for (x in floatArrayOf(-mid, -6.3f, 0f, 6.3f, mid)) {
            post(x, -mid)
            post(x, mid)
        }
        for (z in floatArrayOf(-6.3f, 0f, 6.3f)) {
            post(-mid, z)
            post(mid, z)
        }
        return builder.part(
            "Parapet", EnvironmentSurface.LIT, roughness = 0.82f,
            textureSet = EnvironmentTextureSet.TERRACE_STONE
        )
    }

    /**
     * Corner stone planters built as a hollow rim instead of a solid block, so the soil bed can sit
     * recessed a few centimetres inside the stone and the bushes grow out of it.
     */
    private fun terracePlanters(half: Float): EnvironmentPart {
        val builder = MeshBuilder()
        val halfSize = 0.72f
        val capHalf = 0.80f
        val rimInner = 0.58f
        for (z in floatArrayOf(-half + 1.75f, half - 1.75f)) {
            val x = -half + 1.75f
            terraceStoneBox(builder, x - halfSize, z - halfSize, x + halfSize, z + halfSize, 0f, 0.56f)
            stoneRim(builder, x, z, rimInner, capHalf, 0.56f, 0.68f)
        }
        return builder.part(
            "Planters", EnvironmentSurface.LIT, roughness = 0.85f,
            textureSet = EnvironmentTextureSet.TERRACE_STONE
        )
    }

    /** Four outer faces, a stone rim top and four inward-facing walls around the planter opening. */
    private fun stoneRim(
        builder: MeshBuilder,
        cx: Float,
        cz: Float,
        inner: Float,
        outer: Float,
        y0: Float,
        y1: Float
    ) {
        val plaster = 1.6f
        fun v(px: Float, py: Float, pz: Float, nx: Float, ny: Float, nz: Float, u: Float, w: Float) =
            EnvVertex(px, py, pz, nx, ny, nz, 1f, 1f, 1f, u, w)
        val x0 = cx - outer; val x1 = cx + outer
        val z0 = cz - outer; val z1 = cz + outer
        val ix0 = cx - inner; val ix1 = cx + inner
        val iz0 = cz - inner; val iz1 = cz + inner
        val w = (x1 - x0) / plaster
        val d = (z1 - z0) / plaster
        val low = y0 / plaster
        val high = y1 / plaster
        val rimInZ = (cz - inner) / plaster
        val rimOutZ = (cz + inner) / plaster
        builder.quad(v(x0, y0, z0, 0f, 0f, -1f, 0f, low), v(x1, y0, z0, 0f, 0f, -1f, w, low), v(x1, y1, z0, 0f, 0f, -1f, w, high), v(x0, y1, z0, 0f, 0f, -1f, 0f, high))
        builder.quad(v(x0, y0, z1, 0f, 0f, 1f, 0f, low), v(x1, y0, z1, 0f, 0f, 1f, w, low), v(x1, y1, z1, 0f, 0f, 1f, w, high), v(x0, y1, z1, 0f, 0f, 1f, 0f, high))
        builder.quad(v(x0, y0, z0, -1f, 0f, 0f, 0f, low), v(x0, y0, z1, -1f, 0f, 0f, d, low), v(x0, y1, z1, -1f, 0f, 0f, d, high), v(x0, y1, z0, -1f, 0f, 0f, 0f, high))
        builder.quad(v(x1, y0, z0, 1f, 0f, 0f, 0f, low), v(x1, y0, z1, 1f, 0f, 0f, d, low), v(x1, y1, z1, 1f, 0f, 0f, d, high), v(x1, y1, z0, 1f, 0f, 0f, 0f, high))
        // Rim top: four strips around the recessed opening.
        builder.quad(v(x0, y1, z0, 0f, 1f, 0f, x0 / plaster, z0 / plaster), v(x1, y1, z0, 0f, 1f, 0f, x1 / plaster, z0 / plaster), v(x1, y1, iz0, 0f, 1f, 0f, x1 / plaster, iz0 / plaster), v(x0, y1, iz0, 0f, 1f, 0f, x0 / plaster, iz0 / plaster))
        builder.quad(v(x0, y1, iz1, 0f, 1f, 0f, x0 / plaster, iz1 / plaster), v(x1, y1, iz1, 0f, 1f, 0f, x1 / plaster, iz1 / plaster), v(x1, y1, z1, 0f, 1f, 0f, x1 / plaster, z1 / plaster), v(x0, y1, z1, 0f, 1f, 0f, x0 / plaster, z1 / plaster))
        builder.quad(v(x0, y1, iz0, 0f, 1f, 0f, x0 / plaster, iz0 / plaster), v(ix0, y1, iz0, 0f, 1f, 0f, ix0 / plaster, iz0 / plaster), v(ix0, y1, iz1, 0f, 1f, 0f, ix0 / plaster, iz1 / plaster), v(x0, y1, iz1, 0f, 1f, 0f, x0 / plaster, iz1 / plaster))
        builder.quad(v(ix1, y1, iz0, 0f, 1f, 0f, ix1 / plaster, iz0 / plaster), v(x1, y1, iz0, 0f, 1f, 0f, x1 / plaster, iz0 / plaster), v(x1, y1, iz1, 0f, 1f, 0f, x1 / plaster, iz1 / plaster), v(ix1, y1, iz1, 0f, 1f, 0f, ix1 / plaster, iz1 / plaster))
        // Inner walls face the soil bed.
        builder.quad(v(ix0, y0, iz0, 0f, 0f, 1f, rimOutZ, low), v(ix1, y0, iz0, 0f, 0f, 1f, rimOutZ, low), v(ix1, y1, iz0, 0f, 0f, 1f, rimOutZ, high), v(ix0, y1, iz0, 0f, 0f, 1f, rimOutZ, high))
        builder.quad(v(ix0, y0, iz1, 0f, 0f, -1f, rimInZ, low), v(ix1, y0, iz1, 0f, 0f, -1f, rimInZ, low), v(ix1, y1, iz1, 0f, 0f, -1f, rimInZ, high), v(ix0, y1, iz1, 0f, 0f, -1f, rimInZ, high))
        builder.quad(v(ix0, y0, iz0, 1f, 0f, 0f, rimInZ, low), v(ix0, y0, iz1, 1f, 0f, 0f, rimOutZ, low), v(ix0, y1, iz1, 1f, 0f, 0f, rimOutZ, high), v(ix0, y1, iz0, 1f, 0f, 0f, rimInZ, high))
        builder.quad(v(ix1, y0, iz0, -1f, 0f, 0f, rimInZ, low), v(ix1, y0, iz1, -1f, 0f, 0f, rimOutZ, low), v(ix1, y1, iz1, -1f, 0f, 0f, rimOutZ, high), v(ix1, y1, iz0, -1f, 0f, 0f, rimInZ, high))
    }

    /** Dark soil bed recessed inside each planter rim, just below the stone top. */
    private fun terraceSoil(half: Float): EnvironmentPart {
        val builder = MeshBuilder()
        val inner = 0.58f
        val soilTop = 0.666f
        val cells = 2
        for (z in floatArrayOf(-half + 1.75f, half - 1.75f)) {
            val x = -half + 1.75f
            for (ix in 0 until cells) {
                val x0 = x - inner + 2 * inner * ix / cells
                val x1 = x - inner + 2 * inner * (ix + 1) / cells
                for (iz in 0 until cells) {
                    val z0 = z - inner + 2 * inner * iz / cells
                    val z1 = z - inner + 2 * inner * (iz + 1) / cells
                    fun soil(px: Float, pz: Float): EnvVertex {
                        val n = fractalNoise(px * 9f + 4f, pz * 9f - 7f)
                        return EnvVertex(
                            px, soilTop, pz, 0f, 1f, 0f,
                            0.105f + n * 0.045f, 0.070f + n * 0.030f, 0.040f + n * 0.018f,
                            px * 1.4f, pz * 1.4f
                        )
                    }
                    builder.quad(soil(x0, z0), soil(x1, z0), soil(x1, z1), soil(x0, z1))
                }
            }
        }
        return builder.part("Soil", EnvironmentSurface.LIT, roughness = 0.95f)
    }

    /**
     * Bushy planter planting: overlapping faceted ellipsoid leaf-clumps instead of a flat green
     * block, shaded dark at the interior and olive/sage at the sunlit tips. The deterministic
     * cluster layout keeps the mesh lightweight and identical on every build.
     */
    private fun terraceBushes(half: Float): EnvironmentPart {
        val builder = MeshBuilder()
        val baseY = 0.60f
        val clusters = 7
        for (z in floatArrayOf(-half + 1.75f, half - 1.75f)) {
            val x = -half + 1.75f
            for (index in 0 until clusters) {
                val seed = index * 1.618f + z * 0.37f
                val angle = index * TAU / (clusters - 1) + 0.4f
                // Clusters stay inside the 0.58 m soil opening and are spaced so dark soil shows
                // between the clumps and in a ring inside the stone rim.
                val ring = if (index == 0) 0f else 0.235f + 0.020f * pseudoNoise(seed, 3f)
                val ox = cos(angle) * ring
                val oz = sin(angle) * ring
                val rx = if (index == 0) 0.19f else 0.100f + 0.030f * pseudoNoise(seed, 7f)
                val rz = if (index == 0) 0.18f else 0.095f + 0.030f * pseudoNoise(seed, 11f)
                val ry = if (index == 0) 0.30f else 0.20f + 0.12f * pseudoNoise(seed, 13f)
                bushMound(builder, x + ox, baseY, z + oz, rx, ry, rz, seed)
            }
        }
        // Matte foliage: the 0.78-0.92 roughness lives in the map, scaled by this factor.
        return builder.part(
            "Bushes", EnvironmentSurface.LIT, roughness = 0.90f,
            textureSet = EnvironmentTextureSet.TERRACE_FOLIAGE
        )
    }

    /**
     * One faceted leaf mound: a flattened, slightly irregular ellipsoid sunk into the soil. Each
     * triangle is flat-shaded from its own face normal so the clump reads as sculpted foliage.
     */
    private fun bushMound(
        builder: MeshBuilder,
        cx: Float,
        baseY: Float,
        cz: Float,
        rx: Float,
        ry: Float,
        rz: Float,
        seed: Float
    ) {
        val rings = 4
        val segments = 8
        val centerY = baseY + ry * 0.62f
        val topY = baseY + ry * 1.62f
        val sunLength = sqrt(SUN_TERRACE_X * SUN_TERRACE_X + SUN_TERRACE_Y * SUN_TERRACE_Y + SUN_TERRACE_Z * SUN_TERRACE_Z)
        val sx = SUN_TERRACE_X / sunLength
        val sy = SUN_TERRACE_Y / sunLength
        val sz = SUN_TERRACE_Z / sunLength
        // Ring vertices: polar angle from +Y down, with deterministic radial wobble.
        val grid = Array(rings + 1) { r ->
            Array(segments) { s ->
                val phi = if (r == 0) {
                    0.16f
                } else if (r == rings) {
                    PI.toFloat() - 0.34f
                } else {
                    0.16f + (PI.toFloat() - 0.50f) * r / rings
                }
                val theta = TAU * s / segments + 0.35f * r
                val wobble = 0.86f + 0.28f * pseudoNoise(seed + r * 3.1f, s * 1.7f)
                val sinPhi = sin(phi)
                val px = cx + cos(theta) * sinPhi * rx * wobble
                val py = centerY + cos(phi) * ry * wobble
                val pz = cz + sin(theta) * sinPhi * rz * wobble
                floatArrayOf(px, py, pz)
            }
        }
        val top = floatArrayOf(cx + 0.02f * rx, topY, cz - 0.02f * rz)
        val bottom = floatArrayOf(cx - 0.02f * rx, baseY - 0.04f, cz + 0.02f * rz)

        fun emitTri(a: FloatArray, b: FloatArray, c: FloatArray) {
            val abx = b[0] - a[0]; val aby = b[1] - a[1]; val abz = b[2] - a[2]
            val acx = c[0] - a[0]; val acy = c[1] - a[1]; val acz = c[2] - a[2]
            var nx = aby * acz - abz * acy
            var ny = abz * acx - abx * acz
            var nz = abx * acy - aby * acx
            val len = sqrt(nx * nx + ny * ny + nz * nz)
            if (len < 1e-6f) return
            nx /= len; ny /= len; nz /= len
            // Face normals on a closed blob point outward; the winding of a generated triangle is
            // fixed by MeshBuilder, so orient the shading normal away from the mound centre.
            val mx = (a[0] + b[0] + c[0]) / 3f - cx
            val my = (a[1] + b[1] + c[1]) / 3f - centerY
            val mz = (a[2] + b[2] + c[2]) / 3f - cz
            if (nx * mx + ny * my + nz * mz < 0f) { nx = -nx; ny = -ny; nz = -nz }
            fun vertex(p: FloatArray): EnvVertex {
                val h01 = ((p[1] - baseY) / (ry * 1.62f)).coerceIn(0f, 1f)
                val lit = (nx * sx + ny * sy + nz * sz).coerceIn(0f, 1f)
                val tone = fractalNoise(p[0] * 5.3f + seed, p[2] * 5.1f - p[1] * 3.7f)
                val interior = smoothstep(0f, 0.55f, h01)
                var r = lerp(0.16f, 0.42f, interior)
                var g = lerp(0.22f, 0.50f, interior)
                var b = lerp(0.14f, 0.30f, interior)
                val tip = smoothstep(0.30f, 0.90f, lit) * smoothstep(0.40f, 0.98f, h01)
                r = lerp(r, 0.93f, tip)
                g = lerp(g, 0.95f, tip)
                b = lerp(b, 0.74f, tip)
                val shade = (0.82f + 0.18f * lit) * (0.90f + 0.20f * tone)
                return EnvVertex(
                    p[0], p[1], p[2], nx, ny, nz,
                    (r * shade).coerceIn(0f, 1f), (g * shade).coerceIn(0f, 1f), (b * shade).coerceIn(0f, 1f),
                    (p[0] + p[2] * 0.65f) * 1.7f, (p[1] * 1.4f + p[0] * 0.45f)
                )
            }
            builder.triangle(vertex(a), vertex(b), vertex(c))
        }

        for (s in 0 until segments) {
            val s1 = (s + 1) % segments
            emitTri(top, grid[0][s], grid[0][s1])
            for (r in 0 until rings) {
                val q0 = grid[r][s]
                val q1 = grid[r][s1]
                val q2 = grid[r + 1][s1]
                val q3 = grid[r + 1][s]
                if ((s + r) % 2 == 0) {
                    emitTri(q0, q1, q2)
                    emitTri(q0, q2, q3)
                } else {
                    emitTri(q0, q1, q3)
                    emitTri(q1, q2, q3)
                }
            }
            emitTri(bottom, grid[rings][s1], grid[rings][s])
        }
    }

    private fun pseudoNoise(a: Float, b: Float): Float {
        val v = sin(a * 12.9898f + b * 78.233f) * 43758.5453f
        return v - floor(v)
    }

    /** A textured stone box without a floor: sides and top, every face laid out in metres. */
    private fun terraceStoneBox(
        builder: MeshBuilder,
        x0: Float,
        z0: Float,
        x1: Float,
        z1: Float,
        y0: Float,
        y1: Float
    ) {
        val plaster = 1.6f
        fun v(px: Float, py: Float, pz: Float, nx: Float, ny: Float, nz: Float, u: Float, w: Float) =
            EnvVertex(px, py, pz, nx, ny, nz, 1f, 1f, 1f, u, w)
        val width = (x1 - x0) / plaster
        val depth = (z1 - z0) / plaster
        val low = y0 / plaster
        val high = y1 / plaster
        builder.quad(v(x0, y0, z0, 0f, 0f, -1f, 0f, low), v(x1, y0, z0, 0f, 0f, -1f, width, low), v(x1, y1, z0, 0f, 0f, -1f, width, high), v(x0, y1, z0, 0f, 0f, -1f, 0f, high))
        builder.quad(v(x0, y0, z1, 0f, 0f, 1f, 0f, low), v(x1, y0, z1, 0f, 0f, 1f, width, low), v(x1, y1, z1, 0f, 0f, 1f, width, high), v(x0, y1, z1, 0f, 0f, 1f, 0f, high))
        builder.quad(v(x0, y0, z0, -1f, 0f, 0f, 0f, low), v(x0, y0, z1, -1f, 0f, 0f, depth, low), v(x0, y1, z1, -1f, 0f, 0f, depth, high), v(x0, y1, z0, -1f, 0f, 0f, 0f, high))
        builder.quad(v(x1, y0, z0, 1f, 0f, 0f, 0f, low), v(x1, y0, z1, 1f, 0f, 0f, depth, low), v(x1, y1, z1, 1f, 0f, 0f, depth, high), v(x1, y1, z0, 1f, 0f, 0f, 0f, high))
        builder.quad(v(x0, y1, z0, 0f, 1f, 0f, x0 / plaster, z0 / plaster), v(x1, y1, z0, 0f, 1f, 0f, x1 / plaster, z0 / plaster), v(x1, y1, z1, 0f, 1f, 0f, x1 / plaster, z1 / plaster), v(x0, y1, z1, 0f, 1f, 0f, x0 / plaster, z1 / plaster))
    }

    /**
     * Rolling terrain as a polar mesh: it dips below the deck at its shore and rises outwards, so the
     * deck edge meets ground rather than a hole, and the hills can never rise between the camera
     * (inside the deck) and the figure.
     */
    private fun terraceHills(environment: CharacterEnvironment, innerRadius: Float, outerRadius: Float): EnvironmentPart {
        val segments = 64
        val rings = 8
        val builder = MeshBuilder()
        for (ring in 0 until rings) {
            val r0 = innerRadius + (outerRadius - innerRadius) * ring / rings
            val r1 = innerRadius + (outerRadius - innerRadius) * (ring + 1) / rings
            for (segment in 0 until segments) {
                val a0 = TAU * segment / segments
                val a1 = TAU * (segment + 1) / segments
                builder.quad(
                    hillVertex(environment, r0, a0), hillVertex(environment, r0, a1),
                    hillVertex(environment, r1, a1), hillVertex(environment, r1, a0)
                )
            }
        }
        return builder.part("Hills", EnvironmentSurface.LIT, roughness = 0.90f)
    }

    // ---- Himalayan ridge: a stone shelf, a parapet of blocks, sharp peaks and a cold sky ----

    /**
     * A rock shelf rather than a deck: the same plane at `y = 0`, but the surface's relief is tone
     * from the height field's own noise, never height — the corpus is posed on the plane, so a slab
     * with a top face at `y = 0.01` would put every foot inside the floor.
     */
    private fun himalayas(environment: CharacterEnvironment): EnvironmentMesh {
        // Eight metres, not the deck's seven: the eye stands up to 6.6 m out on a square room's
        // diagonal, so a circular shelf at seven would put the camera past its own edge.
        val half = 8f
        val parts = ArrayList<EnvironmentPart>(4)
        parts += ridgeShelf(half)
        parts += ridgeParapet(half)
        parts += ridgePeaks(environment, innerRadius = 8.5f, outerRadius = 40f)
        parts += terraceSky(environment, radius = 48f)
        return EnvironmentMesh(environment, parts)
    }

    private fun ridgeShelf(half: Float): EnvironmentPart {
        val step = 0.7f
        val cells = (2 * half / step).toInt()
        val builder = MeshBuilder()
        for (i in 0 until cells) {
            val x0 = -half + i * step
            val x1 = x0 + step
            for (j in 0 until cells) {
                val z0 = -half + j * step
                val z1 = z0 + step
                // Clipped to the shelf's own circle: the parapet stands on that edge, so a square
                // corner poking past it would be a slab floating over the drop.
                val cx = x0 + step * 0.5f
                val cz = z0 + step * 0.5f
                if (sqrt(cx * cx + cz * cz) > half) continue
                val stone = fractalNoise(x0 * 0.7f, z0 * 0.7f)
                val tone = 0.28f + stone * 0.085f
                val red = tone * 1.03f
                val green = tone
                val blue = tone * 0.96f
                builder.quad(
                    EnvVertex(x0, 0f, z0, 0f, 1f, 0f, red, green, blue, x0, z0),
                    EnvVertex(x1, 0f, z0, 0f, 1f, 0f, red, green, blue, x1, z0),
                    EnvVertex(x1, 0f, z1, 0f, 1f, 0f, red, green, blue, x1, z1),
                    EnvVertex(x0, 0f, z1, 0f, 1f, 0f, red, green, blue, x0, z1)
                )
            }
        }
        return builder.part("Floor", EnvironmentSurface.LIT, roughness = 0.84f)
    }

    /**
     * The parapet: a ring of rubble-stone blocks at the shelf's edge, closing the drop. It is drawn as
     * one band — inner face, top, outer face — from the same angles at both heights, so neighbouring
     * blocks meet exactly and no seam shows the sky through.
     */
    private fun ridgeParapet(half: Float): EnvironmentPart {
        val segments = 48
        val inner = half
        val outer = half + 0.55f
        val top = 0.55f
        val bottom = -0.9f
        val builder = MeshBuilder()
        fun block(a0: Float, a1: Float) {
            val stone = fractalNoise(a0 * 3f, 11f)
            val shade = 0.30f + stone * 0.075f
            val topShade = shade * 1.12f
            // Inner face looks at the shelf, the top looks up, the outer face looks away from it.
            val ix0 = cos(a0) * inner
            val iz0 = sin(a0) * inner
            val ix1 = cos(a1) * inner
            val iz1 = sin(a1) * inner
            builder.quad(
                EnvVertex(ix0, bottom, iz0, -cos(a0), 0f, -sin(a0), shade, shade, shade, 0f, bottom),
                EnvVertex(ix1, bottom, iz1, -cos(a1), 0f, -sin(a1), shade, shade, shade, 1f, bottom),
                EnvVertex(ix1, top, iz1, -cos(a1), 0f, -sin(a1), topShade, topShade, topShade, 1f, top),
                EnvVertex(ix0, top, iz0, -cos(a0), 0f, -sin(a0), topShade, topShade, topShade, 0f, top)
            )
            builder.quad(
                EnvVertex(ix0, top, iz0, 0f, 1f, 0f, topShade, topShade, topShade, 0f, 0f),
                EnvVertex(ix1, top, iz1, 0f, 1f, 0f, topShade, topShade, topShade, 1f, 0f),
                EnvVertex(cos(a1) * outer, top, sin(a1) * outer, 0f, 1f, 0f, topShade, topShade, topShade, 1f, 1f),
                EnvVertex(cos(a0) * outer, top, sin(a0) * outer, 0f, 1f, 0f, topShade, topShade, topShade, 0f, 1f)
            )
            builder.quad(
                EnvVertex(cos(a0) * outer, bottom, sin(a0) * outer, cos(a0), 0f, sin(a0), shade, shade, shade, 0f, bottom),
                EnvVertex(cos(a1) * outer, bottom, sin(a1) * outer, cos(a1), 0f, sin(a1), shade, shade, shade, 1f, bottom),
                EnvVertex(cos(a1) * outer, top, sin(a1) * outer, cos(a1), 0f, sin(a1), shade, shade, shade, 1f, top),
                EnvVertex(cos(a0) * outer, top, sin(a0) * outer, cos(a0), 0f, sin(a0), shade, shade, shade, 0f, top)
            )
        }
        for (segment in 0 until segments) {
            block(TAU * segment / segments, TAU * (segment + 1) / segments)
        }
        return builder.part("Parapet", EnvironmentSurface.LIT, roughness = 0.78f)
    }

    /**
     * The ridge itself: a polar height field whose peaks rise faster than the terrace's rolling hills,
     * so the silhouette reads as rock rather than dunes. Snow is the same field's upper band, and the
     * haze blends both into the horizon the sky dome starts from.
     */
    private fun ridgePeaks(environment: CharacterEnvironment, innerRadius: Float, outerRadius: Float): EnvironmentPart {
        val segments = 72
        val rings = 8
        val builder = MeshBuilder()
        for (ring in 0 until rings) {
            val r0 = innerRadius + (outerRadius - innerRadius) * ring / rings
            val r1 = innerRadius + (outerRadius - innerRadius) * (ring + 1) / rings
            for (segment in 0 until segments) {
                val a0 = TAU * segment / segments
                val a1 = TAU * (segment + 1) / segments
                builder.quad(
                    peakVertex(environment, r0, a0), peakVertex(environment, r0, a1),
                    peakVertex(environment, r1, a1), peakVertex(environment, r1, a0)
                )
            }
        }
        return builder.part("Peaks", EnvironmentSurface.LIT, roughness = 0.88f)
    }

    private fun peakVertex(environment: CharacterEnvironment, radius: Float, angle: Float): EnvVertex {
        val x = cos(angle) * radius
        val z = sin(angle) * radius
        val y = ridgeHeight(x, z)
        val e = 0.4f
        val dx = (ridgeHeight(x + e, z) - ridgeHeight(x - e, z)) / (2 * e)
        val dz = (ridgeHeight(x, z + e) - ridgeHeight(x, z - e)) / (2 * e)
        val length = sqrt(dx * dx + 1f + dz * dz)
        val rock = fractalNoise(x * 0.055f, z * 0.055f)
        // Snow above the tree line, bare rock below it: one field, so the band follows the silhouette.
        val snow = smoothstep(2.6f, 4.4f, y + (rock - 0.5f) * 1.2f)
        val stone = 0.115f + rock * 0.075f
        val baseR = lerp(stone * 1.04f, 0.94f, snow)
        val baseG = lerp(stone, 0.96f, snow)
        val baseB = lerp(stone * 0.98f, 1.00f, snow)
        val haze = smoothstep(11f, 38f, radius) * 0.96f
        return EnvVertex(
            x, y, z,
            -dx / length, 1f / length, -dz / length,
            lerp(baseR, environment.horizonRed, haze),
            lerp(baseG, environment.horizonGreen, haze),
            lerp(baseB, environment.horizonBlue, haze),
            x, z
        )
    }

    /**
     * Rock, not dunes: a ramp that starts beyond the parapet and steepens with radius, with ridged
     * noise on top for the crests. The near field stays below the shelf, so nothing rises between the
     * camera — which stands up to 6 m out — and the figure.
     */
    private fun ridgeHeight(x: Float, z: Float): Float {
        val radius = sqrt(x * x + z * z)
        val shore = smoothstep(9f, 14f, radius)
        val t = ((radius - 9f) / (38f - 9f)).coerceIn(0f, 1f)
        val ridged = 1f - abs(2f * fractalNoise(x * 0.045f, z * 0.045f) - 1f)
        val crest = (ridged - 0.45f) * (0.35f + 7.0f * t * t)
        return -0.9f * (1f - shore) + shore * (t * t * t * 18f + crest)
    }

    private fun hillVertex(environment: CharacterEnvironment, radius: Float, angle: Float): EnvVertex {
        val x = cos(angle) * radius
        val z = sin(angle) * radius
        val y = terrainHeight(x, z)
        // Finite differences of the same height field, so the shading follows the silhouette.
        val e = 0.4f
        val dx = (terrainHeight(x + e, z) - terrainHeight(x - e, z)) / (2 * e)
        val dz = (terrainHeight(x, z + e) - terrainHeight(x, z - e)) / (2 * e)
        val length = sqrt(dx * dx + 1f + dz * dz)
        val grass = fractalNoise(x * 0.045f, z * 0.045f)
        val base = floatArrayOf(0.160f + grass * 0.100f, 0.210f + grass * 0.110f, 0.120f + grass * 0.060f)
        val haze = smoothstep(10f, OUTER_HAZE, radius) * 0.97f
        return EnvVertex(
            x, y, z,
            -dx / length, 1f / length, -dz / length,
            lerp(base[0], environment.horizonRed, haze),
            lerp(base[1], environment.horizonGreen, haze),
            lerp(base[2], environment.horizonBlue, haze),
            x, z
        )
    }

    private fun terrainHeight(x: Float, z: Float): Float {
        val radius = sqrt(x * x + z * z)
        // The skirt tucks under the deck's outer edge and falls away, then rolls into low haze-covered
        // hills: orbiting or tilting past the parapet always lands on ground, never on empty sky.
        val shore = smoothstep(9.9f, 12.5f, radius)
        val t = ((radius - 9.9f) / (82f - 9.9f)).coerceIn(0f, 1f)
        val rolling = (fractalNoise(x * 0.035f, z * 0.035f) - 0.5f) * (0.22f + 0.58f * t)
        // Low, haze-softened hills: the skyline lives in the panorama now, so the skirt stays well
        // below the parapet cap and never draws a silhouette ribbon across the sky.
        val ridge = smoothstep(0.30f, 1f, t) * (0.08f + 0.32f * fractalNoise(x * 0.018f + 3f, z * 0.018f - 2f))
        return -0.55f * (1f - shore) + shore * (t * t * 0.30f + rolling + ridge)
    }

    /**
     * An inward-facing full sphere, so no gap shows under the horizon at any pitch. The poles are
     * triangle fans rather than quads: a ring of quads at a pole collapses two corners onto the same
     * point and emits a zero-area triangle, which no winding test can tell from a broken face.
     */
    private fun terraceSky(environment: CharacterEnvironment, radius: Float): EnvironmentPart {
        val segments = 48
        val rings = 24
        val builder = MeshBuilder()
        val south = skyVertex(environment, radius, 0f, -HALF_PI)
        val north = skyVertex(environment, radius, 0f, HALF_PI)
        for (segment in 0 until segments) {
            val a0 = TAU * segment / segments
            val a1 = TAU * (segment + 1) / segments
            builder.triangle(south, skyVertex(environment, radius, a0, ringElevation(1, rings)), skyVertex(environment, radius, a1, ringElevation(1, rings)))
            builder.triangle(north, skyVertex(environment, radius, a1, ringElevation(rings - 1, rings)), skyVertex(environment, radius, a0, ringElevation(rings - 1, rings)))
            for (ring in 1 until rings - 1) {
                val p0 = ringElevation(ring, rings)
                val p1 = ringElevation(ring + 1, rings)
                builder.quad(
                    skyVertex(environment, radius, a0, p0),
                    skyVertex(environment, radius, a1, p0),
                    skyVertex(environment, radius, a1, p1),
                    skyVertex(environment, radius, a0, p1)
                )
            }
        }
        return builder.part("Sky", EnvironmentSurface.GLOW, roughness = 1f)
    }

    private fun ringElevation(ring: Int, rings: Int): Float = -HALF_PI + Math.PI.toFloat() * ring / rings

    private fun skyVertex(environment: CharacterEnvironment, radius: Float, angle: Float, elevation: Float): EnvVertex {
        val cp = cos(elevation)
        val x = cos(angle) * cp * radius
        val z = sin(angle) * cp * radius
        val y = sin(elevation) * radius
        val height = y / radius
        val horizon = floatArrayOf(environment.horizonRed, environment.horizonGreen, environment.horizonBlue)
        val zenith = floatArrayOf(environment.zenithRed, environment.zenithGreen, environment.zenithBlue)
        val tint = smoothstep(0.02f, 0.85f, height)
        val below = smoothstep(0f, -0.25f, height) * 0.18f
        return EnvVertex(
            x, y, z,
            -x / radius, -y / radius, -z / radius,
            lerp(lerp(horizon[0], zenith[0], tint) * (1 - below), horizon[0] * 0.82f, below),
            lerp(lerp(horizon[1], zenith[1], tint) * (1 - below), horizon[1] * 0.82f, below),
            lerp(lerp(horizon[2], zenith[2], tint) * (1 - below), horizon[2] * 0.82f, below),
            angle / TAU, (height + 1f) * 0.5f
        )
    }

    // ---- shared helpers ----

    private const val MAT_HALF_X = 1.5f
    private const val MAT_HALF_Z = 1f

    /** The radius the terrain's haze reaches the sky's horizon colour at. */
    private const val OUTER_HAZE = 34f

    // Opposite the terrace key light's travel direction (-0.38, -0.74, 0.56): leaves face this way
    // from the sun, matching the panorama ridges and the deck shadows.
    private const val SUN_TERRACE_X = 0.38f
    private const val SUN_TERRACE_Y = 0.74f
    private const val SUN_TERRACE_Z = -0.56f

    /** Grid lines from [min] to [max] at [step], with every cut inserted so a region can end exactly. */
    private fun axisLines(min: Float, max: Float, step: Float, cuts: FloatArray): FloatArray {
        val values = ArrayList<Float>((((max - min) / step).toInt() + cuts.size + 2))
        values += min
        for (cut in cuts) if (cut > min && cut < max) values += cut
        var value = min + step
        while (value < max - 1e-4f) {
            values += value
            value += step
        }
        values += max
        values.sort()
        val distinct = FloatArray(values.size)
        var size = 0
        for (entry in values) {
            if (size == 0 || abs(entry - distinct[size - 1]) > 1e-4f) {
                distinct[size++] = entry
            }
        }
        return distinct.copyOf(size)
    }

    private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t

    private fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
        val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    /** Lattice hash: the deck's grain and the hills' shape come from here, never from a clock. */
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

    private fun fractalNoise(x: Float, z: Float): Float =
        0.62f * valueNoise(x, z) +
            0.28f * valueNoise(x * 2.03f + 11.7f, z * 2.03f - 5.3f) +
            0.10f * valueNoise(x * 4.10f - 3.1f, z * 4.10f + 7.7f)
}

/** One generated vertex, before it is flattened into the part's streams. */
private class EnvVertex(
    val x: Float,
    val y: Float,
    val z: Float,
    val nx: Float,
    val ny: Float,
    val nz: Float,
    val red: Float,
    val green: Float,
    val blue: Float,
    val u: Float,
    val v: Float
)

/**
 * Accumulates one part's streams. A quad is oriented by its own normal rather than by the order the
 * caller happened to list its corners, so a wall or a plank can never be emitted inside-out.
 */
private class MeshBuilder {

    private val positions = FloatList()
    private val normals = FloatList()
    private val uvs = FloatList()
    private val colors = ByteList()
    private val indices = IntList()

    fun quad(a: EnvVertex, b: EnvVertex, c: EnvVertex, d: EnvVertex) {
        if (agreesWithNormal(a, b, c, a)) {
            emit(a)
            emit(b)
            emit(c)
            emit(d)
            val base = positions.size / 3 - 4
            indices.add(base)
            indices.add(base + 1)
            indices.add(base + 2)
            indices.add(base)
            indices.add(base + 2)
            indices.add(base + 3)
        } else {
            emit(a)
            emit(d)
            emit(c)
            emit(b)
            val base = positions.size / 3 - 4
            indices.add(base)
            indices.add(base + 1)
            indices.add(base + 2)
            indices.add(base)
            indices.add(base + 2)
            indices.add(base + 3)
        }
    }

    fun triangle(a: EnvVertex, b: EnvVertex, c: EnvVertex) {
        val ordered = if (agreesWithNormal(a, b, c, a)) listOf(a, b, c) else listOf(a, c, b)
        for (vertex in ordered) emit(vertex)
        val base = positions.size / 3 - 3
        indices.add(base)
        indices.add(base + 1)
        indices.add(base + 2)
    }

    private fun agreesWithNormal(a: EnvVertex, b: EnvVertex, c: EnvVertex, reference: EnvVertex): Boolean {
        val abx = b.x - a.x
        val aby = b.y - a.y
        val abz = b.z - a.z
        val acx = c.x - a.x
        val acy = c.y - a.y
        val acz = c.z - a.z
        val cx = aby * acz - abz * acy
        val cy = abz * acx - abx * acz
        val cz = abx * acy - aby * acx
        val dot = cx * reference.nx + cy * reference.ny + cz * reference.nz
        // A degenerate triangle has no side; it is emitted as the caller built it.
        return dot >= 0f
    }

    private fun emit(vertex: EnvVertex) {
        positions.add(vertex.x)
        positions.add(vertex.y)
        positions.add(vertex.z)
        normals.add(vertex.nx)
        normals.add(vertex.ny)
        normals.add(vertex.nz)
        uvs.add(vertex.u)
        uvs.add(vertex.v)
        colors.add(byte(vertex.red))
        colors.add(byte(vertex.green))
        colors.add(byte(vertex.blue))
        colors.add(255.toByte())
    }

    fun part(
        name: String,
        surface: EnvironmentSurface,
        roughness: Float,
        textureSet: EnvironmentTextureSet? = null
    ): EnvironmentPart = EnvironmentPart(
        name = name,
        surface = surface,
        roughness = roughness,
        metallic = 0f,
        positions = positions.toArray(),
        normals = normals.toArray(),
        uv0 = uvs.toArray(),
        colors = colors.toArray(),
        indices = indices.toArray(),
        textureSet = textureSet
    )

    private fun byte(value: Float): Byte = (value.coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte()
}

private class FloatList {
    private var data = FloatArray(256)
    var size = 0
        private set

    fun add(value: Float) {
        if (size == data.size) data = data.copyOf(size * 2)
        data[size++] = value
    }

    fun toArray(): FloatArray = data.copyOf(size)
}

private class IntList {
    private var data = IntArray(256)
    private var size = 0

    fun add(value: Int) {
        if (size == data.size) data = data.copyOf(size * 2)
        data[size++] = value
    }

    fun toArray(): IntArray = data.copyOf(size)
}

private class ByteList {
    private var data = ByteArray(1024)
    private var size = 0

    fun add(value: Byte) {
        if (size == data.size) data = data.copyOf(size * 2)
        data[size++] = value
    }

    fun toArray(): ByteArray = data.copyOf(size)
}
