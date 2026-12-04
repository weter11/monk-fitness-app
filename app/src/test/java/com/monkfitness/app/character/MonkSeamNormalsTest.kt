package com.monkfitness.app.character

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.sqrt

/**
 * The body's shading is welded across the chart boundaries the unwrap cut. A seam copy that keeps its
 * own chart's normal draws a hard crease over a continuous surface, which is what put a line across
 * the chest and hard edges at the neck. The triangles must also be real and wound with the side the
 * normals call out.
 */
class MonkSeamNormalsTest {

    private val body = MonkBodyFixture.read(BODY)

    @Test
    fun coincidentSeamVerticesCarryOneSmoothNormal() {
        val welded = IntArray(body.vertexCount)
        val groups = HashMap<Long, Int>()
        var pairs = 0
        var over15 = 0
        var over30 = 0
        var worst = 0f
        for (vertex in 0 until body.vertexCount) {
            val key = keyOf(body.bindPositions, vertex)
            val group = groups.getOrPut(key) { vertex }
            welded[vertex] = group
        }
        for (vertex in 0 until body.vertexCount) {
            val other = welded[vertex]
            if (other == vertex) continue
            pairs++
            val delta = degreesBetween(body.bindNormals, vertex * 3, other * 3)
            if (delta > worst) worst = delta
            if (delta > 15f) over15++
            if (delta > 30f) over30++
        }
        println(
            "AUDIT monk seam normals: copies=$pairs over15=$over15 over30=$over30 " +
                "worst=${"%.3f".format(worst)}deg"
        )
        assertTrue("anti-vacuity: the chart splits must leave coincident copies ($pairs)", pairs > 5_000)
        assertEquals("seam copies over 15 degrees", 0, over15)
        assertEquals("seam copies over 30 degrees", 0, over30)
    }

    @Test
    fun noTriangleEnclosesNoArea() {
        var zeroArea = 0
        var smallest = Float.MAX_VALUE
        for (triangle in 0 until body.triangleCount) {
            val area = areaOf(triangle)
            if (area < smallest) smallest = area
            if (area <= 1e-12f) zeroArea++
        }
        println("AUDIT monk zero-area triangles: $zeroArea, smallest ${smallest * 1e6} mm^2")
        assertEquals("zero-area triangles", 0, zeroArea)
        assertTrue("anti-vacuity: the body must carry its triangles", body.triangleCount > 30_000)
    }

    /**
     * Winding is judged against the corner normals individually: at a fold where two sheets meet two
     * averaged normals disagree, a triangle still has to agree with the sheet it belongs to.
     */
    @Test
    fun everyTriangleIsWoundWithTheNormalsItCarries() {
        var reversed = 0
        var worst = 0f
        for (triangle in 0 until body.triangleCount) {
            val normal = geometricNormal(triangle)
            var best = -2f
            for (corner in 0 until 3) {
                val vertex = indexAt(triangle, corner)
                val dot = normal[0] * body.bindNormals[vertex * 3] +
                    normal[1] * body.bindNormals[vertex * 3 + 1] +
                    normal[2] * body.bindNormals[vertex * 3 + 2]
                if (dot > best) best = dot
            }
            if (best < 0f) reversed++
            if (best < worst) worst = best
        }
        println("AUDIT monk reversed triangles: $reversed, worst corner agreement ${"%.3f".format(worst)}")
        assertEquals("triangles wound against every corner normal", 0, reversed)
    }

    private fun indicesOf(triangle: Int): Triple<Int, Int, Int> =
        Triple(indexAt(triangle, 0), indexAt(triangle, 1), indexAt(triangle, 2))

    private fun indexAt(triangle: Int, corner: Int): Int = body.indices[triangle * 3 + corner]

    private fun areaOf(triangle: Int): Float {
        val normal = geometricNormal(triangle, unnormalised = true)
        return 0.5f * sqrt(normal[0] * normal[0] + normal[1] * normal[1] + normal[2] * normal[2])
    }

    private fun geometricNormal(triangle: Int, unnormalised: Boolean = false): FloatArray {
        val (a, b, c) = indicesOf(triangle)
        val e1x = body.bindPositions[b * 3] - body.bindPositions[a * 3]
        val e1y = body.bindPositions[b * 3 + 1] - body.bindPositions[a * 3 + 1]
        val e1z = body.bindPositions[b * 3 + 2] - body.bindPositions[a * 3 + 2]
        val e2x = body.bindPositions[c * 3] - body.bindPositions[a * 3]
        val e2y = body.bindPositions[c * 3 + 1] - body.bindPositions[a * 3 + 1]
        val e2z = body.bindPositions[c * 3 + 2] - body.bindPositions[a * 3 + 2]
        val nx = e1y * e2z - e1z * e2y
        val ny = e1z * e2x - e1x * e2z
        val nz = e1x * e2y - e1y * e2x
        if (unnormalised) return floatArrayOf(nx, ny, nz)
        val length = sqrt(nx * nx + ny * ny + nz * nz)
        return if (length > 1e-12f) floatArrayOf(nx / length, ny / length, nz / length)
        else floatArrayOf(0f, 0f, 0f)
    }

    private fun degreesBetween(normals: FloatArray, a: Int, b: Int): Float {
        val dot = (normals[a] * normals[b] +
            normals[a + 1] * normals[b + 1] +
            normals[a + 2] * normals[b + 2]).coerceIn(-1f, 1f)
        return Math.toDegrees(acos(dot).toDouble()).toFloat()
    }

    private fun keyOf(positions: FloatArray, vertex: Int): Long {
        val quantum = 1e-5f
        val x = Math.round(positions[vertex * 3] / quantum).toLong() and 0x1FFFFF
        val y = Math.round(positions[vertex * 3 + 1] / quantum).toLong() and 0x1FFFFF
        val z = Math.round(positions[vertex * 3 + 2] / quantum).toLong() and 0x1FFFFF
        return (x shl 42) or (y shl 21) or z
    }

    private companion object {
        const val BODY = "src/main/assets/characters/humanoid_monk.glb"
    }
}
