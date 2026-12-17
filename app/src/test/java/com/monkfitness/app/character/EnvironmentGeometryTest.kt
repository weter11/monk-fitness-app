package com.monkfitness.app.character

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * The generated locations' geometry contract: valid buffers, unit normals, triangles that face the
 * way their normals claim, a walkable surface exactly at `y = 0`, no geometry inside the volume the
 * body sweeps, and deterministic output.
 *
 * These are measured on the streams the GPU is handed, not on the constants that built them: a
 * tessellator that skips a part, inverts a wall or floats the floor fails here even though every
 * dimension it was given is still correct.
 */
class EnvironmentGeometryTest {

    private val built = CharacterEnvironment.entries.associateWith { EnvironmentGeometry.build(it) }

    /** The walkable surface's part name: a deck outdoors, a floor indoors. */
    private fun floorPart(environment: CharacterEnvironment): String =
        if (environment == CharacterEnvironment.OUTDOOR_TERRACE) "Deck" else "Floor"

    /** The horizontal box the body sweeps, grown by the framer's own body envelope, above the floor. */
    private val envelopeHalfX = 1.0f
    private val envelopeHalfZ = 1.5f
    private val envelopeTop = 2.4f

    @Test
    fun everyLocationBuildsBuffersItsIndicesCanAddress() {
        for ((environment, mesh) in built) {
            assertTrue("${environment.id} generated no geometry", mesh.parts.isNotEmpty())
            for (part in mesh.parts) {
                assertTrue("${environment.id}/${part.name} has no triangles", part.triangleCount > 0)
                assertEquals(
                    "${environment.id}/${part.name} colour stream is not RGBA",
                    part.vertexCount * 4, part.colors.size
                )
                assertEquals(
                    "${environment.id}/${part.name} UV stream is not one pair per vertex",
                    part.vertexCount * 2, part.uv0.size
                )
                for (index in part.indices) {
                    assertTrue(
                        "${environment.id}/${part.name} indexes $index of ${part.vertexCount}",
                        index in 0 until part.vertexCount
                    )
                }
            }
        }
    }

    @Test
    fun everyNormalIsUnitLength() {
        for ((environment, mesh) in built) {
            for (part in mesh.parts) {
                var index = 0
                while (index < part.normals.size) {
                    val x = part.normals[index]
                    val y = part.normals[index + 1]
                    val z = part.normals[index + 2]
                    val length = sqrt(x * x + y * y + z * z)
                    assertTrue(
                        "${environment.id}/${part.name} vertex ${index / 3} has a normal of length $length",
                        abs(length - 1f) < 1e-4f
                    )
                    index += 3
                }
            }
        }
    }

    @Test
    fun everyTriangleFacesTheWayItsVertexNormalsPoint() {
        for ((environment, mesh) in built) {
            for (part in mesh.parts) {
                var triangle = 0
                while (triangle < part.indices.size) {
                    val ia = part.indices[triangle] * 3
                    val ib = part.indices[triangle + 1] * 3
                    val ic = part.indices[triangle + 2] * 3
                    val abx = part.positions[ib] - part.positions[ia]
                    val aby = part.positions[ib + 1] - part.positions[ia + 1]
                    val abz = part.positions[ib + 2] - part.positions[ia + 2]
                    val acx = part.positions[ic] - part.positions[ia]
                    val acy = part.positions[ic + 1] - part.positions[ia + 1]
                    val acz = part.positions[ic + 2] - part.positions[ia + 2]
                    val cx = aby * acz - abz * acy
                    val cy = abz * acx - abx * acz
                    val cz = abx * acy - aby * acx
                    val area = 0.5f * sqrt(cx * cx + cy * cy + cz * cz)
                    assertTrue(
                        "${environment.id}/${part.name} triangle ${triangle / 3} is degenerate ($area m²)",
                        area > 1e-7f
                    )
                    val nx = (part.normals[ia] + part.normals[ib] + part.normals[ic]) / 3f
                    val ny = (part.normals[ia + 1] + part.normals[ib + 1] + part.normals[ic + 1]) / 3f
                    val nz = (part.normals[ia + 2] + part.normals[ib + 2] + part.normals[ic + 2]) / 3f
                    val facing = cx * nx + cy * ny + cz * nz
                    assertTrue(
                        "${environment.id}/${part.name} triangle ${triangle / 3} faces away from its normals",
                        facing > 0f
                    )
                    triangle += 3
                }
            }
        }
    }

    /**
     * The floor is the plane the corpus is authored against, so it is exactly zero — not "close" and
     * not a slab whose top happens to be near it. The ground also has to cover the spot the figure
     * stands on, or the character would be posed over a hole.
     */
    @Test
    fun theWalkableSurfaceIsExactlyAtFloorLevelAndUnderTheFigure() {
        for ((environment, mesh) in built) {
            val name = floorPart(environment)
            val floor = mesh.parts.firstOrNull { it.name == name }
                ?: error("${environment.id} has no $name")
            assertEquals(
                "${environment.id}'s floor is not at y = 0",
                0f, floor.minY, 0f
            )
            assertEquals(
                "${environment.id}'s floor is not flat",
                0f, floor.maxY, 0f
            )
            assertTrue("${environment.id}'s floor does not reach past the figure in x", floor.minX < -1f && floor.maxX > 1f)
            assertTrue("${environment.id}'s floor does not reach past the figure in z", floor.minZ < -1.5f && floor.maxZ > 1.5f)
            val interior = EnvironmentGeometry.interior(environment)
            assertEquals("${environment.id}'s interior floor moved off zero", 0f, interior.floorY, 0f)
            assertTrue(
                "${environment.id}'s floor is not inside its own walls",
                interior.wallDistance(floor.maxX * 0.5f, floor.maxZ * 0.5f) > 0f
            )
        }
    }

    /** Walls, curbs, hills and panels all live outside the volume the body sweeps through. */
    @Test
    fun noLocationRaisesGeometryIntoTheMovementEnvelope() {
        for ((environment, mesh) in built) {
            for (part in mesh.parts) {
                var index = 0
                while (index < part.positions.size) {
                    val x = part.positions[index]
                    val y = part.positions[index + 1]
                    val z = part.positions[index + 2]
                    val inside = abs(x) <= envelopeHalfX && abs(z) <= envelopeHalfZ &&
                        y > FLOOR_CLEARANCE && y <= envelopeTop
                    assertTrue(
                        "${environment.id}/${part.name} puts a vertex at ($x, $y, $z) inside the body's sweep",
                        !inside
                    )
                    index += 3
                }
            }
        }
    }

    @Test
    fun theGeometryIsDeterministic() {
        for (environment in CharacterEnvironment.entries) {
            val first = EnvironmentGeometry.build(environment)
            val second = EnvironmentGeometry.build(environment)
            assertEquals("${environment.id} parts", first.parts.map { it.name }, second.parts.map { it.name })
            for ((index, part) in first.parts.withIndex()) {
                val other = second.parts[index]
                assertTrue("${environment.id}/${part.name} positions moved", part.positions.contentEquals(other.positions))
                assertTrue("${environment.id}/${part.name} normals moved", part.normals.contentEquals(other.normals))
                assertTrue("${environment.id}/${part.name} colours moved", part.colors.contentEquals(other.colors))
                assertTrue("${environment.id}/${part.name} indices moved", part.indices.contentEquals(other.indices))
            }
        }
    }

    /** The loft's tiles and mat are one plane in two parts; they must meet, not overlap. */
    @Test
    fun theLoftMatReplacesItsTilesExactly() {
        val mesh = built.getValue(CharacterEnvironment.TRAINING_LOFT)
        val floor = mesh.parts.first { it.name == "Floor" }
        val mat = mesh.parts.first { it.name == "Mat" }
        assertTrue("the mat is not a rougher surface than the tiles", mat.roughness > floor.roughness + 0.2f)
        val interior = EnvironmentGeometry.interior(CharacterEnvironment.TRAINING_LOFT)
        val room = (2 * interior.halfX) * (2 * interior.halfZ)
        val covered = area(floor) + area(mat)
        assertEquals("the tiles and the mat do not tile the whole room", room, covered, room * 0.005f)
        assertEquals("the mat is not 3 m across", 3f, mat.maxX - mat.minX, 1e-3f)
        assertEquals("the mat is not 2 m deep", 2f, mat.maxZ - mat.minZ, 1e-3f)
        // The floor's own area excludes the mat's footprint, so the two never occupy the same cell.
        assertTrue("the tiles still cover the mat", area(floor) < room - 5f)
    }

    /** The terrace's far hills take the horizon's colour: that baked fade is its atmospheric haze. */
    @Test
    fun theTerraceHillsFadeIntoTheHorizon() {
        val mesh = built.getValue(CharacterEnvironment.OUTDOOR_TERRACE)
        val hills = mesh.parts.first { it.name == "Hills" }
        val environment = CharacterEnvironment.OUTDOOR_TERRACE
        var far = 0
        var near = 0
        var farRed = 0.0
        var farGreen = 0.0
        var farBlue = 0.0
        var nearRed = 0.0
        var nearGreen = 0.0
        var nearBlue = 0.0
        var index = 0
        while (index < hills.positions.size) {
            val x = hills.positions[index]
            val z = hills.positions[index + 2]
            val radius = sqrt(x * x + z * z)
            val red = (hills.colors[index / 3 * 4].toInt() and 0xFF) / 255.0
            val green = (hills.colors[index / 3 * 4 + 1].toInt() and 0xFF) / 255.0
            val blue = (hills.colors[index / 3 * 4 + 2].toInt() and 0xFF) / 255.0
            if (radius > 33f) {
                far++
                farRed += red
                farGreen += green
                farBlue += blue
            } else if (radius < 12f) {
                near++
                nearRed += red
                nearGreen += green
                nearBlue += blue
            }
            index += 3
        }
        assertTrue("the terrain has no far hills to haze", far > 0 && near > 0)
        val farColour = doubleArrayOf(farRed / far, farGreen / far, farBlue / far)
        val nearColour = doubleArrayOf(nearRed / near, nearGreen / near, nearBlue / near)
        assertEquals("far hills do not reach the horizon red", environment.horizonRed.toDouble(), farColour[0], 0.07)
        assertEquals("far hills do not reach the horizon green", environment.horizonGreen.toDouble(), farColour[1], 0.07)
        assertEquals("far hills do not reach the horizon blue", environment.horizonBlue.toDouble(), farColour[2], 0.07)
        assertTrue(
            "the haze does not separate the far hills from the near ones",
            farColour[2] - nearColour[2] > 0.2
        )
    }

    /** The terrace is real geometry all the way to the horizon: deck, parapet and a skirt of hills. */
    @Test
    fun theTerraceBuildsItsDeckParapetAndGroundSkirt() {
        val mesh = built.getValue(CharacterEnvironment.OUTDOOR_TERRACE)
        assertTrue("the terrace still carries a painted sky dome", mesh.parts.none { it.name == "Sky" })
        val deck = mesh.parts.first { it.name == "Deck" }
        assertEquals(EnvironmentTextureSet.TERRACE_TILE, deck.textureSet)
        val parapet = mesh.parts.first { it.name == "Parapet" }
        assertEquals(EnvironmentTextureSet.TERRACE_STONE, parapet.textureSet)
        val hills = mesh.parts.first { it.name == "Hills" }
        var outer = 0f
        var inner = Float.MAX_VALUE
        var highest = -Float.MAX_VALUE
        var index = 0
        while (index < hills.positions.size) {
            val x = hills.positions[index]
            val y = hills.positions[index + 1]
            val z = hills.positions[index + 2]
            val radius = sqrt(x * x + z * z)
            outer = maxOf(outer, radius)
            inner = minOf(inner, radius)
            highest = maxOf(highest, y)
            index += 3
        }
        assertTrue("the ground skirt stops at ${outer} m and leaves a void", outer > 60f)
        assertTrue("the ground skirt starts at ${inner} m, leaving a gap under the deck edge", inner < 10.6f)
        // The skyline lives in the panorama now: the hill skirt must stay under the 1.27 m parapet
        // cap from deck height, otherwise its untextured far slopes read as a ribbon across the sky.
        assertTrue("the skirt rises to ${highest} m and pokes over the parapet", highest < 1.15f)
        assertTrue("the terrace costs ${mesh.triangleCount} triangles", mesh.triangleCount < 5_000)
        // The parapet stays below head height and outside the deck's inner clear area.
        for (part in mesh.parts) {
            if (part.name == "Deck" || part.name == "Hills") continue
            assertTrue("${part.name} rises to ${part.maxY} m", part.maxY < 1.4f)
        }
    }

    /** The planter planting is layered foliage growing from recessed soil, not a flat green box. */
    @Test
    fun theTerracePlantersHoldSoilAndLayeredBushes() {
        val mesh = built.getValue(CharacterEnvironment.OUTDOOR_TERRACE)
        val planters = mesh.parts.first { it.name == "Planters" }
        val soil = mesh.parts.first { it.name == "Soil" }
        assertTrue("the flat green hedge block is still in the scene", mesh.parts.none { it.name == "Hedges" })
        assertEquals(EnvironmentTextureSet.TERRACE_STONE, planters.textureSet)

        // Soil is a dark bed: recessed slightly under the 0.68 m stone rim and inside its footprint.
        assertTrue("the soil bed sits at ${soil.maxY} m, not recessed below the rim", soil.maxY in 0.64f..0.676f)
        assertTrue("the soil bed is not inside the planter rim", soil.maxX < -7.5f && soil.minX > -9.0f)
        assertTrue("the soil bed is not recessed inside the planter footprint", soil.maxX - soil.minX in 1.10f..1.20f)
        var soilAlbedo = 0.0
        var index = 0
        while (index < soil.colors.size) {
            soilAlbedo += (soil.colors[index].toInt() and 0xFF) + (soil.colors[index + 1].toInt() and 0xFF) +
                (soil.colors[index + 2].toInt() and 0xFF)
            index += 4
        }
        soilAlbedo /= (soil.colors.size / 4) * 3 * 255.0
        assertTrue("the soil bed is not dark: average albedo $soilAlbedo", soilAlbedo < 0.22)

        // Bushes carry the foliage PBR set and enough faceted geometry to read as clumps.
        val bushes = mesh.parts.first { it.name == "Bushes" }
        assertEquals(EnvironmentTextureSet.TERRACE_FOLIAGE, bushes.textureSet)
        assertTrue("the bushes are matte: roughness ${bushes.roughness}", bushes.roughness in 0.78f..0.92f)
        assertTrue("the bushes only have ${bushes.triangleCount} triangles; they are still blocks", bushes.triangleCount > 600)
        assertTrue("the bushes span ${bushes.maxY - bushes.minY} m vertically", bushes.maxY > 0.85f)

        // Shaded interior core and sunlit outer tips: vertex colour must vary, with dark and bright greens.
        var minGreen = 1f
        var maxGreen = 0f
        index = 0
        while (index < bushes.colors.size) {
            val green = (bushes.colors[index + 1].toInt() and 0xFF) / 255f
            minGreen = minOf(minGreen, green)
            maxGreen = maxOf(maxGreen, green)
            index += 4
        }
        assertTrue("bush greens do not vary: ${minGreen}..$maxGreen", minGreen < 0.35f && maxGreen > 0.75f)
    }

    @Test
    fun everyLocationStaysInsideTheCameraFarPlane() {
        for ((environment, mesh) in built) {
            for (part in mesh.parts) {
                var index = 0
                while (index < part.positions.size) {
                    val x = part.positions[index]
                    val y = part.positions[index + 1]
                    val z = part.positions[index + 2]
                    val distance = sqrt(x * x + y * y + z * z)
                    assertTrue(
                        "${environment.id}/${part.name} has a vertex ${distance} m out, past the 100 m far plane",
                        distance < 90f
                    )
                    index += 3
                }
            }
        }
    }

    /**
     * Every location has to be cheap enough to build and to hold.
     *
     * The per-location ceiling is the one that matters for the frame: only one location is ever in the
     * scene. The aggregate is the resident set — all of them are generated and uploaded at load — so it
     * bounds memory rather than frame cost, and it grows with the number of locations.
     */
    @Test
    fun everyLocationFitsAStaticGeometryBudget() {
        val triangles = built.values.sumOf { it.triangleCount }
        val vertices = built.values.sumOf { it.vertexCount }
        assertTrue("$triangles triangles is past the resident backdrop budget", triangles < 20_000)
        assertTrue("$vertices vertices is past the resident backdrop budget", vertices < 30_000)
        for ((environment, mesh) in built) {
            assertTrue(
                "${environment.id} alone costs ${mesh.triangleCount} triangles",
                mesh.triangleCount < 15_000
            )
        }
    }

    private fun area(part: EnvironmentPart): Float {
        var sum = 0f
        var triangle = 0
        while (triangle < part.indices.size) {
            val ia = part.indices[triangle] * 3
            val ib = part.indices[triangle + 1] * 3
            val ic = part.indices[triangle + 2] * 3
            val abx = part.positions[ib] - part.positions[ia]
            val aby = part.positions[ib + 1] - part.positions[ia + 1]
            val abz = part.positions[ib + 2] - part.positions[ia + 2]
            val acx = part.positions[ic] - part.positions[ia]
            val acy = part.positions[ic + 1] - part.positions[ia + 1]
            val acz = part.positions[ic + 2] - part.positions[ia + 2]
            val cx = aby * acz - abz * acy
            val cy = abz * acx - abx * acz
            val cz = abx * acy - aby * acx
            sum += 0.5f * sqrt(cx * cx + cy * cy + cz * cz)
            triangle += 3
        }
        return sum
    }

    private companion object {
        const val FLOOR_CLEARANCE = 0.02f
    }
}
