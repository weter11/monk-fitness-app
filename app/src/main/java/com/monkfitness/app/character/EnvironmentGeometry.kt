package com.monkfitness.app.character

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** Which material a generated part draws with: a lit surface, or a full-bright glow. */
enum class EnvironmentSurface { LIT, GLOW }

/**
 * One generated part: its own vertex/index streams and the surface response it draws with.
 *
 * The layout is the one an unlit or lit glTF ubershader asks for — position, two UV sets and a
 * colour — so a part can be bound without a texture. `colors` is four bytes per vertex (RGBA, linear
 * space) and is where a part's albedo, its baked distance haze and its tile variation live: this stage
 * ships no textures at all.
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
    val indices: IntArray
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
            EnvironmentInterior("deck", 7f, 7f, radial = false, floorY = 0f, ceilingY = 40f)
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

    // ---- Terrace: plank deck, stone curb, noise terrain and a gradient sky dome ----

    private fun terrace(environment: CharacterEnvironment): EnvironmentMesh {
        val half = 7f
        val parts = ArrayList<EnvironmentPart>(4)
        parts += terraceDeck(half)
        parts += terraceCurb(half, width = 0.6f)
        parts += terraceHills(environment, innerRadius = 7.4f, outerRadius = 34f)
        parts += terraceSky(environment, radius = 45f)
        return EnvironmentMesh(environment, parts)
    }

    private fun terraceDeck(half: Float): EnvironmentPart {
        val planks = 78
        val dz = 2 * half / planks
        val segments = 7
        val builder = MeshBuilder()
        for (plank in 0 until planks) {
            val z0 = -half + plank * dz
            val z1 = z0 + dz
            // Per-plank tone is the deck's grain: deterministic, so a rebuild is byte-identical.
            val tone = 0.40f * (0.82f + 0.30f * hash(plank, 7))
            val colour = floatArrayOf(tone, tone * 0.74f, tone * 0.52f)
            for (segment in 0 until segments) {
                val x0 = -half + 2 * half * segment / segments
                val x1 = -half + 2 * half * (segment + 1) / segments
                builder.quad(
                    EnvVertex(x0, 0f, z0, 0f, 1f, 0f, colour[0], colour[1], colour[2], x0, z0),
                    EnvVertex(x1, 0f, z0, 0f, 1f, 0f, colour[0], colour[1], colour[2], x1, z0),
                    EnvVertex(x1, 0f, z1, 0f, 1f, 0f, colour[0], colour[1], colour[2], x1, z1),
                    EnvVertex(x0, 0f, z1, 0f, 1f, 0f, colour[0], colour[1], colour[2], x0, z1)
                )
            }
        }
        return builder.part("Deck", EnvironmentSurface.LIT, roughness = 0.66f)
    }

    /** A stone curb around the deck: top, inner face and outer face, tiled without overlap. */
    private fun terraceCurb(half: Float, width: Float): EnvironmentPart {
        val outer = half + width
        val top = 0.12f
        val bottom = -0.45f
        val shade = 0.30f
        val warm = 0.34f
        val builder = MeshBuilder()
        fun topFace(x0: Float, z0: Float, x1: Float, z1: Float) {
            builder.quad(
                EnvVertex(x0, top, z0, 0f, 1f, 0f, warm, shade, shade * 0.92f, 0f, 0f),
                EnvVertex(x1, top, z0, 0f, 1f, 0f, warm, shade, shade * 0.92f, 1f, 0f),
                EnvVertex(x1, top, z1, 0f, 1f, 0f, warm, shade, shade * 0.92f, 1f, 1f),
                EnvVertex(x0, top, z1, 0f, 1f, 0f, warm, shade, shade * 0.92f, 0f, 1f)
            )
        }
        topFace(-half, -outer, half, -half)
        topFace(-half, half, half, outer)
        topFace(-outer, -half, -half, half)
        topFace(half, -half, outer, half)
        topFace(-outer, -outer, -half, -half)
        topFace(half, -outer, outer, -half)
        topFace(-outer, half, -half, outer)
        topFace(half, half, outer, outer)
        fun face(
            x0: Float, z0: Float, x1: Float, z1: Float,
            nx: Float, nz: Float, y0: Float, y1: Float
        ) {
            builder.quad(
                EnvVertex(x0, y0, z0, nx, 0f, nz, shade, shade, shade, 0f, y0),
                EnvVertex(x1, y0, z1, nx, 0f, nz, shade, shade, shade, 1f, y0),
                EnvVertex(x1, y1, z1, nx, 0f, nz, shade, shade, shade, 1f, y1),
                EnvVertex(x0, y1, z0, nx, 0f, nz, shade, shade, shade, 0f, y1)
            )
        }
        // Inner faces look at the deck; outer faces look away from it. The deck's own edge is closed by
        // the inner face, so there is no second fascia to z-fight it.
        face(-half, -half, half, -half, 0f, 1f, bottom, top)
        face(half, half, -half, half, 0f, -1f, bottom, top)
        face(-half, half, -half, -half, 1f, 0f, bottom, top)
        face(half, -half, half, half, -1f, 0f, bottom, top)
        face(-outer, -outer, outer, -outer, 0f, -1f, bottom, top)
        face(outer, outer, -outer, outer, 0f, 1f, bottom, top)
        face(-outer, outer, -outer, -outer, -1f, 0f, bottom, top)
        face(outer, -outer, outer, outer, 1f, 0f, bottom, top)
        return builder.part("Curb", EnvironmentSurface.LIT, roughness = 0.80f)
    }

    /**
     * Rolling terrain as a polar mesh: it dips below the deck at its shore and rises outwards, so the
     * deck edge meets ground rather than a hole, and the hills can never rise between the camera
     * (inside the deck) and the figure.
     */
    private fun terraceHills(environment: CharacterEnvironment, innerRadius: Float, outerRadius: Float): EnvironmentPart {
        val segments = 96
        val rings = 12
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
        val shore = smoothstep(7.4f, 10f, radius)
        val t = ((radius - 7.4f) / (34f - 7.4f)).coerceIn(0f, 1f)
        val rolling = (fractalNoise(x * 0.035f, z * 0.035f) - 0.5f) * (1.5f + 4.5f * t)
        return -0.35f * (1f - shore) + shore * (t * t * 4.2f + rolling)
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

    fun part(name: String, surface: EnvironmentSurface, roughness: Float): EnvironmentPart = EnvironmentPart(
        name = name,
        surface = surface,
        roughness = roughness,
        metallic = 0f,
        positions = positions.toArray(),
        normals = normals.toArray(),
        uv0 = uvs.toArray(),
        colors = colors.toArray(),
        indices = indices.toArray()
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
