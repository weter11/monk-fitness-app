package com.monkfitness.app.character

import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The monk's body surface in the bytes the asset ships, with the two questions a containment gate
 * needs: the triangles it draws when a palette deforms it, and how far a direction stays inside
 * before the first run of surfaces ends.
 *
 * The skin is a single surface whose chart splits duplicate vertices; the ring query treats surfaces
 * less than [PART_OVERLAP_METRES] apart as one wall, which is how a muscle that crosses an overlapping
 * limb shell is still judged against the outside of the body rather than an inner wall.
 */
internal class MonkBodyFixture private constructor(
    val bindPositions: FloatArray,
    val bindNormals: FloatArray,
    private val joints: IntArray,
    private val weights: FloatArray,
    val indices: IntArray
) {

    val vertexCount: Int get() = bindPositions.size / 3

    /** The skin slot's joint index, for a gate that has to name the bone a vertex belongs to. */
    fun jointOf(vertex: Int, slot: Int): Int = joints[vertex * 4 + slot]

    /** The skin slot's weight, for the same reason. */
    fun weightOf(vertex: Int, slot: Int): Float = weights[vertex * 4 + slot]
    val triangleCount: Int get() = indices.size / 3

    /** The bind surface carried by a skinning palette: four weighted matrices per vertex. */
    fun deformed(palette: FloatArray): FloatArray {
        val out = FloatArray(bindPositions.size)
        for (vertex in 0 until vertexCount) {
            val x = bindPositions[vertex * 3]
            val y = bindPositions[vertex * 3 + 1]
            val z = bindPositions[vertex * 3 + 2]
            var ox = 0f
            var oy = 0f
            var oz = 0f
            for (slot in 0 until 4) {
                val weight = weights[vertex * 4 + slot]
                if (weight == 0f) continue
                val m = joints[vertex * 4 + slot] * 16
                ox += weight * (palette[m] * x + palette[m + 4] * y + palette[m + 8] * z + palette[m + 12])
                oy += weight * (palette[m + 1] * x + palette[m + 5] * y + palette[m + 9] * z + palette[m + 13])
                oz += weight * (palette[m + 2] * x + palette[m + 6] * y + palette[m + 10] * z + palette[m + 14])
            }
            out[vertex * 3] = ox
            out[vertex * 3 + 1] = oy
            out[vertex * 3 + 2] = oz
        }
        return out
    }

    /** A ray field over [positions]; rebuild it for each deformed state. */
    fun field(positions: FloatArray): SurfaceField = SurfaceField(positions, indices)

    internal class SurfaceField(private val positions: FloatArray, private val indices: IntArray) {

        private val cells = HashMap<Long, IntArray>()

        init {
            val buckets = HashMap<Long, ArrayList<Int>>()
            for (triangle in 0 until indices.size / 3) {
                val base = triangle * 3
                var minX = Float.MAX_VALUE; var maxX = -Float.MAX_VALUE
                var minY = Float.MAX_VALUE; var maxY = -Float.MAX_VALUE
                var minZ = Float.MAX_VALUE; var maxZ = -Float.MAX_VALUE
                for (corner in 0 until 3) {
                    val v = indices[base + corner] * 3
                    val x = positions[v]; val y = positions[v + 1]; val z = positions[v + 2]
                    if (x < minX) minX = x; if (x > maxX) maxX = x
                    if (y < minY) minY = y; if (y > maxY) maxY = y
                    if (z < minZ) minZ = z; if (z > maxZ) maxZ = z
                }
                for (cx in cellOf(minX)..cellOf(maxX)) {
                    for (cy in cellOf(minY)..cellOf(maxY)) {
                        for (cz in cellOf(minZ)..cellOf(maxZ)) {
                            buckets.getOrPut(key(cx, cy, cz)) { ArrayList(16) } += triangle
                        }
                    }
                }
            }
            for ((cell, entries) in buckets) cells[cell] = entries.toIntArray()
        }

        /** Every crossing of the segment, nearest first, with runs of adjacent surfaces collapsed. */
        fun crossings(from: FloatArray, to: FloatArray): FloatArray {
            val dx = to[0] - from[0]
            val dy = to[1] - from[1]
            val dz = to[2] - from[2]
            val length = kotlin.math.sqrt(dx * dx + dy * dy + dz * dz)
            if (!(length > 0f)) return FloatArray(0)
            val hits = ArrayList<Float>(8)
            for (cx in cellOf(minOf(from[0], to[0]))..cellOf(maxOf(from[0], to[0]))) {
                for (cy in cellOf(minOf(from[1], to[1]))..cellOf(maxOf(from[1], to[1]))) {
                    for (cz in cellOf(minOf(from[2], to[2]))..cellOf(maxOf(from[2], to[2]))) {
                        val bucket = cells[key(cx, cy, cz)] ?: continue
                        for (entry in bucket.indices) {
                            val t = hit(from, to, bucket[entry] * 3)
                            if (t >= 0f) hits += t * length
                        }
                    }
                }
            }
            if (hits.isEmpty()) return FloatArray(0)
            hits.sort()
            val distinct = ArrayList<Float>(hits.size)
            for (value in hits) {
                if (distinct.isEmpty() || value - distinct[distinct.size - 1] > 1e-5f) distinct += value
            }
            return distinct.toFloatArray()
        }

        /** The far side of the first run of walls along [direction], or [limit] when none stands. */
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
            return minOf(end, limit)
        }

        private fun hit(from: FloatArray, to: FloatArray, base: Int): Float {
            val ax = positions[indices[base] * 3]
            val ay = positions[indices[base] * 3 + 1]
            val az = positions[indices[base] * 3 + 2]
            val e1x = positions[indices[base + 1] * 3] - ax
            val e1y = positions[indices[base + 1] * 3 + 1] - ay
            val e1z = positions[indices[base + 1] * 3 + 2] - az
            val e2x = positions[indices[base + 2] * 3] - ax
            val e2y = positions[indices[base + 2] * 3 + 1] - ay
            val e2z = positions[indices[base + 2] * 3 + 2] - az
            val dx = to[0] - from[0]
            val dy = to[1] - from[1]
            val dz = to[2] - from[2]
            val hx = dy * e2z - dz * e2y
            val hy = dz * e2x - dx * e2z
            val hz = dx * e2y - dy * e2x
            val det = e1x * hx + e1y * hy + e1z * hz
            if (kotlin.math.abs(det) < 1e-14f) return -1f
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

        private fun cellOf(value: Float): Int = Math.floor((value / CELL).toDouble()).toInt()

        private fun key(x: Int, y: Int, z: Int): Long =
            (x.toLong() and 0x1FFFFF) shl 42 or
                ((y.toLong() and 0x1FFFFF) shl 21) or (z.toLong() and 0x1FFFFF)
    }

    companion object {
        private const val MAGIC = 0x46546C67
        private const val CHUNK_JSON = 0x4E4F534A
        private const val CHUNK_BIN = 0x004E4942
        private const val FLOAT = 5126
        private const val UNSIGNED_BYTE = 5121
        private const val UNSIGNED_SHORT = 5123
        private const val UNSIGNED_INT = 5125
        private const val MODE_TRIANGLES = 4
        private const val CELL = 0.05f

        /** Surfaces closer together than this are one body wall, not two. */
        const val PART_OVERLAP_METRES = 0.03f

        fun read(path: String): MonkBodyFixture = read(File(path).readBytes())

        fun read(bytes: ByteArray): MonkBodyFixture {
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

            class Accessor(val base: Int, val count: Int, val stride: Int, val type: Int, val components: Int)

            fun accessor(index: Int): Accessor {
                val entry = accessors.getJSONObject(index)
                val view = views.getJSONObject(entry.getInt("bufferView"))
                val components = when (entry.getString("type")) {
                    "SCALAR" -> 1
                    "VEC2" -> 2
                    "VEC3" -> 3
                    "VEC4" -> 4
                    else -> throw IllegalArgumentException("accessor $index has type ${entry.getString("type")}")
                }
                val type = entry.getInt("componentType")
                val width = when (type) {
                    UNSIGNED_BYTE -> 1
                    UNSIGNED_SHORT -> 2
                    FLOAT, UNSIGNED_INT -> 4
                    else -> throw IllegalArgumentException("accessor $index has component type $type")
                }
                return Accessor(
                    view.optInt("byteOffset", 0) + entry.optInt("byteOffset", 0),
                    entry.getInt("count"),
                    view.optInt("byteStride", components * width),
                    type,
                    components
                )
            }

            fun floats(index: Int): FloatArray {
                val a = accessor(index)
                require(a.type == FLOAT) { "accessor $index is not float" }
                return FloatArray(a.count * a.components) { entry ->
                    bin.getFloat(a.base + (entry / a.components) * a.stride + (entry % a.components) * 4)
                }
            }

            fun unsigned(index: Int): IntArray {
                val a = accessor(index)
                val width = when (a.type) {
                    UNSIGNED_BYTE -> 1
                    UNSIGNED_SHORT -> 2
                    UNSIGNED_INT -> 4
                    else -> throw IllegalArgumentException("accessor $index is not unsigned")
                }
                val out = IntArray(a.count * a.components)
                for (entry in out.indices) {
                    val at = a.base + (entry / a.components) * a.stride + (entry % a.components) * width
                    out[entry] = when (width) {
                        1 -> bin.get(at).toInt() and 0xFF
                        2 -> bin.getShort(at).toInt() and 0xFFFF
                        else -> bin.getInt(at)
                    }
                }
                return out
            }

            val meshes = json.getJSONArray("meshes")
            var body: JSONObject? = null
            for (index in 0 until meshes.length()) {
                val mesh = meshes.getJSONObject(index)
                if (mesh.optString("name") == "HumanoidBody") body = mesh
            }
            val mesh = body ?: throw IllegalArgumentException("the rig carries no HumanoidBody mesh")
            val primitive = mesh.getJSONArray("primitives").getJSONObject(0)
            require(primitive.optInt("mode", MODE_TRIANGLES) == MODE_TRIANGLES) { "the body is not triangles" }
            val attributes = primitive.getJSONObject("attributes")
            val positions = floats(attributes.getInt("POSITION"))
            val normals = floats(attributes.getInt("NORMAL"))
            val joints = unsigned(attributes.getInt("JOINTS_0"))
            val weights = floats(attributes.getInt("WEIGHTS_0"))
            val indices = unsigned(primitive.getInt("indices"))
            require(indices.size % 3 == 0) { "the body indices are not whole triangles" }
            return MonkBodyFixture(positions, normals, joints, weights, indices)
        }
    }
}
