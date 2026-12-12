package com.monkfitness.app.character

import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * The skin's own triangles in the rig's asset space, with the one question the muscle layer asks of
 * them: how far from a ring's centre line does the body still extend?
 *
 * The body is a stack of overlapping tube shells, so a ray cast outward from inside it crosses an
 * interior wall before it reaches the skin — a chest muscle sees the arm's inner wall, a thigh
 * muscle the far side of its own shell. The bound that matters is therefore the far side of the
 * first run of crossings: consecutive surfaces closer together than the parts overlap are one
 * surface, and the first gap is where the body ends. Winding and watertightness never enter, which
 * is what makes the answer usable on a mesh assembled from parts.
 */
class MuscleSkinSurface private constructor(
    private val corners: FloatArray,
    val triangleCount: Int
) {

    private val cells = HashMap<Long, IntArray>()

    init {
        val buckets = HashMap<Long, ArrayList<Int>>()
        for (triangle in 0 until triangleCount) {
            val base = triangle * 9
            var minY = Float.MAX_VALUE
            var maxY = -Float.MAX_VALUE
            var minZ = Float.MAX_VALUE
            var maxZ = -Float.MAX_VALUE
            for (corner in 0 until 3) {
                val y = corners[base + corner * 3 + 1]
                val z = corners[base + corner * 3 + 2]
                if (y < minY) minY = y
                if (y > maxY) maxY = y
                if (z < minZ) minZ = z
                if (z > maxZ) maxZ = z
            }
            // A triangle is filed in every cell its projected box touches, so a query that looks one
            // cell out cannot miss a surface standing in it.
            for (cy in cellOf(minY)..cellOf(maxY)) {
                for (cz in cellOf(minZ)..cellOf(maxZ)) {
                    buckets.getOrPut(key(cy, cz)) { ArrayList(8) } += triangle
                }
            }
        }
        for ((bucket, entries) in buckets) cells[bucket] = entries.toIntArray()
    }

    /**
     * How far along [direction] the body still extends from [centre], in metres, or [limit] when no
     * surface stands in the way. A ring vertex beyond this has left the skin.
     */
    fun reach(centre: FloatArray, direction: FloatArray, limit: Float): Float {
        val to = floatArrayOf(
            centre[0] + direction[0] * limit,
            centre[1] + direction[1] * limit,
            centre[2] + direction[2] * limit
        )
        val hits = crossings(centre, to)
        if (hits.isEmpty()) return limit
        var end = hits[0]
        for (index in 1 until hits.size) {
            if (hits[index] - end > PART_OVERLAP_METRES) break
            end = hits[index]
        }
        return min(end, limit)
    }

    /** True when the skin stands between [from] and [to]. */
    fun crosses(from: FloatArray, to: FloatArray): Boolean = crossings(from, to).isNotEmpty()

    /** Every surface crossing between [from] and [to], as distances from [from], nearest first. */
    fun crossings(from: FloatArray, to: FloatArray): FloatArray {
        val dx = to[0] - from[0]
        val dy = to[1] - from[1]
        val dz = to[2] - from[2]
        val length = sqrt(dx * dx + dy * dy + dz * dz)
        if (!(length > 0f)) return FloatArray(0)
        val out = ArrayList<Float>(4)
        val minY = min(from[1], to[1])
        val maxY = max(from[1], to[1])
        val minZ = min(from[2], to[2])
        val maxZ = max(from[2], to[2])
        for (cy in cellOf(minY)..cellOf(maxY)) {
            for (cz in cellOf(minZ)..cellOf(maxZ)) {
                val bucket = cells[key(cy, cz)] ?: continue
                for (index in bucket.indices) {
                    val t = hit(from, to, bucket[index] * 9)
                    if (t >= 0f) out += t * length
                }
            }
        }
        if (out.isEmpty()) return FloatArray(0)
        out.sort()
        // Two triangles of one wall meet along an edge, and a ray through it would read as two
        // surfaces a hair apart.
        val distinct = ArrayList<Float>(out.size)
        for (value in out) {
            if (distinct.isEmpty() || value - distinct[distinct.size - 1] > 1e-5f) distinct += value
        }
        return distinct.toFloatArray()
    }

    /** Möller–Trumbore over a segment: the fraction of the segment at the crossing, or -1. */
    private fun hit(from: FloatArray, to: FloatArray, base: Int): Float {
        val ax = corners[base]
        val ay = corners[base + 1]
        val az = corners[base + 2]
        val e1x = corners[base + 3] - ax
        val e1y = corners[base + 4] - ay
        val e1z = corners[base + 5] - az
        val e2x = corners[base + 6] - ax
        val e2y = corners[base + 7] - ay
        val e2z = corners[base + 8] - az
        val dx = to[0] - from[0]
        val dy = to[1] - from[1]
        val dz = to[2] - from[2]

        val hx = dy * e2z - dz * e2y
        val hy = dz * e2x - dx * e2z
        val hz = dx * e2y - dy * e2x
        val det = e1x * hx + e1y * hy + e1z * hz
        if (abs(det) < 1e-14f) return -1f
        val inverse = 1f / det
        val sx = from[0] - ax
        val sy = from[1] - ay
        val sz = from[2] - az
        val u = (sx * hx + sy * hy + sz * hz) * inverse
        if (u < -1e-5f || u > 1.00001f) return -1f
        val qx = sy * e1z - sz * e1y
        val qy = sz * e1x - sx * e1z
        val qz = sx * e1y - sy * e1x
        val v = (dx * qx + dy * qy + dz * qz) * inverse
        if (v < -1e-5f || u + v > 1.00001f) return -1f
        val t = (e2x * qx + e2y * qy + e2z * qz) * inverse
        return if (t < 0f || t > 1f) -1f else t
    }

    companion object {
        /** Cell size of the projection grid the segment queries are bucketed on. */
        private const val CELL = 0.02f

        /** Surfaces closer together than the parts' own overlap belong to one body wall. */
        private const val PART_OVERLAP_METRES = 0.03f

        /**
         * Clearance a muscle vertex keeps from the skin, so the layer never touches the surface.
         *
         * 3 mm, not the 1.5 mm that just clears the bind: the body and the layer are skinned with
         * different palettes, and at the bottom of a squat they close by the better part of a
         * millimetre. The clearance is what keeps that difference from becoming a poke-through.
         */
        const val SKIN_MARGIN_METRES = 0.003f

        private fun cellOf(value: Float): Int = Math.floor((value / CELL).toDouble()).toInt()

        private fun key(cy: Int, cz: Int): Long = (cy.toLong() shl 32) xor (cz.toLong() and 0xFFFFFFFFL)

        /**
         * Reads the skinned primitives of a rig — the body, not the ground plane — into metre-scale
         * triangles. Positions are the bind pose the muscle layer is authored against.
         */
        fun read(bytes: ByteArray): MuscleSkinSurface {
            val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            require(buffer.int == MAGIC) { "not a GLB (bad magic)" }
            buffer.int
            buffer.int
            var root: JSONObject? = null
            var bin = ByteBuffer.allocate(0).order(ByteOrder.LITTLE_ENDIAN)
            while (buffer.remaining() >= 8) {
                val length = buffer.int
                val type = buffer.int
                val chunk = ByteArray(length)
                buffer.get(chunk)
                when (type) {
                    CHUNK_JSON -> root = JSONObject(String(chunk, Charsets.UTF_8))
                    CHUNK_BIN -> bin = ByteBuffer.wrap(chunk).order(ByteOrder.LITTLE_ENDIAN)
                }
            }
            val json = root ?: throw IllegalArgumentException("the GLB carries no JSON chunk")
            val accessors = json.getJSONArray("accessors")
            val views = json.getJSONArray("bufferViews")
            fun reader(index: Int, componentTypes: IntArray): Triple<Int, Triple<Int, Int, Int>, Int> {
                val entry = accessors.getJSONObject(index)
                val view = views.getJSONObject(entry.getInt("bufferView"))
                val componentType = entry.getInt("componentType")
                require(componentType in componentTypes) {
                    "accessor $index has component type $componentType"
                }
                val width = if (componentType == FLOAT) 4 else 2
                val components = when (entry.getString("type")) {
                    "SCALAR" -> 1
                    "VEC3" -> 3
                    "VEC4" -> 4
                    else -> throw IllegalArgumentException("accessor $index has type ${entry.getString("type")}")
                }
                val base = view.optInt("byteOffset", 0) + entry.optInt("byteOffset", 0)
                val stride = view.optInt("byteStride", components * width)
                return Triple(entry.getInt("count"), Triple(base, stride, components), componentType)
            }

            val out = ArrayList<Float>(64 * 1024)
            val meshes = json.getJSONArray("meshes")
            for (mesh in 0 until meshes.length()) {
                val primitives = meshes.getJSONObject(mesh).getJSONArray("primitives")
                for (entry in 0 until primitives.length()) {
                    val primitive = primitives.getJSONObject(entry)
                    val attributes = primitive.getJSONObject("attributes")
                    if (!attributes.has("JOINTS_0") || !primitive.has("indices")) continue
                    val (count, position, _) = reader(attributes.getInt("POSITION"), intArrayOf(FLOAT))
                    val (base, stride, components) = position
                    require(components == 3) { "POSITION must be VEC3" }
                    val positions = FloatArray(count * 3) { slot ->
                        bin.getFloat(base + (slot / 3) * stride + (slot % 3) * 4)
                    }
                    val (indexCount, indices, indexType) =
                        reader(primitive.getInt("indices"), intArrayOf(UNSIGNED_SHORT, UNSIGNED_INT))
                    val (indexBase, indexStride, indexComponents) = indices
                    require(indexComponents == 1) { "indices must be SCALAR" }
                    var triangle = 0
                    while (triangle + 2 < indexCount) {
                        for (corner in 0 until 3) {
                            val at = indexBase + (triangle + corner) * indexStride
                            val vertex = if (indexType == UNSIGNED_SHORT) {
                                bin.getShort(at).toInt() and 0xFFFF
                            } else {
                                bin.getInt(at)
                            }
                            require(vertex in 0 until count) { "index $vertex of $count" }
                            out += positions[vertex * 3]
                            out += positions[vertex * 3 + 1]
                            out += positions[vertex * 3 + 2]
                        }
                        triangle += 3
                    }
                }
            }
            require(out.isNotEmpty()) { "the rig carries no skinned triangle to read" }
            return MuscleSkinSurface(out.toFloatArray(), out.size / 9)
        }

        private const val MAGIC = 0x46546C67
        private const val CHUNK_JSON = 0x4E4F534A
        private const val CHUNK_BIN = 0x004E4942
        private const val FLOAT = 5126
        private const val UNSIGNED_SHORT = 5123
        private const val UNSIGNED_INT = 5125
    }
}
