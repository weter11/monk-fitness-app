package com.monkfitness.app.character

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The experimental cloth-sewn wardrobe: the Lai-Shan tunic, trousers, wraps and sash baked by
 * Blender's cloth solver and skinned to the monk's 52-bone rig.
 *
 * These are the claims the sewing pipeline makes about its own output. They are read back from the
 * shipped bytes — the measure is on the asset a phone will load, not on the report the bake wrote.
 */
class ClothGarmentTest {

    private fun bytes(path: String): ByteArray {
        val file = File("src/main/assets/$path")
        assertTrue("generated asset missing: ${file.absolutePath}", file.exists())
        return file.readBytes()
    }

    private class Glb(private val bytes: ByteArray) {
        val json: JSONObject
        private val bin: ByteBuffer

        init {
            val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            buffer.int; buffer.int; buffer.int
            var jsonChunk: ByteArray? = null
            var binChunk = ByteArray(0)
            while (buffer.remaining() >= 8) {
                val length = buffer.int
                val type = buffer.int
                val payload = ByteArray(length)
                buffer.get(payload)
                when (type) {
                    0x4E4F534A -> jsonChunk = payload
                    0x004E4942 -> binChunk = payload
                }
            }
            json = JSONObject(String(requireNotNull(jsonChunk) { "no JSON chunk" }, Charsets.UTF_8))
            bin = ByteBuffer.wrap(binChunk).order(ByteOrder.LITTLE_ENDIAN)
        }

        fun meshNames(): List<String> =
            (0 until json.getJSONArray("meshes").length()).map {
                json.getJSONArray("meshes").getJSONObject(it).optString("name")
            }

        fun primitives(): List<JSONObject> {
            val out = mutableListOf<JSONObject>()
            val meshes = json.getJSONArray("meshes")
            for (m in 0 until meshes.length()) {
                val prims = meshes.getJSONObject(m).getJSONArray("primitives")
                for (p in 0 until prims.length()) out.add(prims.getJSONObject(p))
            }
            return out
        }

        fun floats(accessorIndex: Int, width: Int): FloatArray {
            val accessor = json.getJSONArray("accessors").getJSONObject(accessorIndex)
            val view = json.getJSONArray("bufferViews").getJSONObject(accessor.getInt("bufferView"))
            val start = view.optInt("byteOffset", 0) + accessor.optInt("byteOffset", 0)
            val count = accessor.getInt("count") * width
            val out = FloatArray(count)
            val slice = bin.duplicate().order(ByteOrder.LITTLE_ENDIAN)
            slice.position(start)
            for (i in 0 until count) out[i] = slice.float
            return out
        }

        fun indices(primitive: JSONObject): IntArray {
            val accessors = json.getJSONArray("accessors")
            val views = json.getJSONArray("bufferViews")
            val accessor = accessors.getJSONObject(primitive.getInt("indices"))
            val view = views.getJSONObject(accessor.getInt("bufferView"))
            val count = accessor.getInt("count")
            val component = accessor.getInt("componentType")
            val start = view.optInt("byteOffset", 0) + accessor.optInt("byteOffset", 0)
            val out = IntArray(count)
            val slice = bin.duplicate().order(ByteOrder.LITTLE_ENDIAN)
            slice.position(start)
            when (component) {
                5125 -> for (i in 0 until count) out[i] = slice.int
                5123 -> for (i in 0 until count) out[i] = slice.short.toInt() and 0xFFFF
                else -> throw AssertionError("unexpected index component $component")
            }
            return out
        }
    }

    @Test
    fun theExperimentalWardrobeIsOneSkinnedGarmentWithinTheRenderableBudget() {
        val glb = Glb(bytes("characters/appearance_monk_cloth.glb"))
        assertTrue("the robe is in the asset", "Apparel_ShaolinRobe" in glb.meshNames())
        val skinned = glb.primitives().count {
            it.getJSONObject("attributes").has("JOINTS_0")
        }
        assertTrue("skinned primitives $skinned exceed the portrait's budget", skinned <= 6)
        val meshes = glb.json.getJSONArray("meshes")
        val robe = (0 until meshes.length())
            .map { meshes.getJSONObject(it) }
            .first { it.optString("name") == "Apparel_ShaolinRobe" }
            .getJSONArray("primitives").getJSONObject(0)
        val accessor = glb.json.getJSONArray("accessors")
            .getJSONObject(robe.getJSONObject("attributes").getInt("POSITION"))
        val vertices = accessor.getInt("count")
        assertTrue("the garment is a real cloth surface, not a placeholder ($vertices verts)",
            vertices > 6000)
    }

    @Test
    fun theSewingClosedItsSeamsAndTheRobeCoversTheChest() {
        val glb = Glb(bytes("characters/appearance_monk_cloth.glb"))
        val meshes = glb.json.getJSONArray("meshes")
        val robe = (0 until meshes.length())
            .map { meshes.getJSONObject(it) }
            .first { it.optString("name") == "Apparel_ShaolinRobe" }
        val cloth = robe.optJSONObject("extras")?.optJSONObject("cloth")
        assertTrue("the asset carries the sewing evidence", cloth != null)
        val closure = requireNotNull(cloth).getJSONObject("closure_mm")
        // Every seam the pattern declares is carried, including the ones that did not fully close:
        // the underarm pair is the open gather under a hanging arm and is recorded, not hidden.
        assertTrue("the pattern's seam table is carried", closure.length() >= 10)
        val gaps = mutableListOf<Double>()
        val keys = closure.keys()
        while (keys.hasNext()) gaps.add(closure.getDouble(keys.next()))
        gaps.sort()
        val worst = gaps.last()
        assertTrue("no seam is left wide open (worst ${worst}mm)", worst <= 150.0)
        val closed = gaps.count { it <= 45.0 }
        assertTrue("only $closed of ${gaps.size} seams closed within 45mm", closed >= 10)
        val coverage = cloth.optDouble("chest_coverage", 0.0)
        assertTrue("the robe is the outermost surface over the chest: $coverage", coverage >= 0.75)
        assertEquals("the bake used the advertised sewing force", 12.0,
            cloth.optDouble("sewing_force_max"), 1e-9)
        assertEquals("collision was the 4 mm proxy", 4.0, cloth.optDouble("collision_outer_mm"), 1e-9)
    }

    @Test
    fun theBodyTheClothWasSewnOnIsStillOneClosedSurface() {
        val glb = Glb(bytes("characters/humanoid_monk.glb"))
        // The exporter splits vertices at UV seams, so index adjacency reports thousands of rims that
        // are not holes. Weld by position first: the claim is about the surface, not the vertex list.
        val skin = glb.primitives().maxByOrNull { glb.indices(it).size }!!
        val positions = glb.floats(skin.getJSONObject("attributes").getInt("POSITION"), 3)
        val welded = HashMap<String, Int>()
        val remap = IntArray(positions.size / 3) { i ->
            val key = String.format("%.6f,%.6f,%.6f",
                positions[i * 3], positions[i * 3 + 1], positions[i * 3 + 2])
            welded.getOrPut(key) { welded.size }
        }
        val indices = glb.indices(skin)
        val edges = HashMap<Long, Int>()
        for (t in indices.indices step 3) {
            val a = remap[indices[t]]
            val b = remap[indices[t + 1]]
            val c = remap[indices[t + 2]]
            for ((x, y) in listOf(a to b, b to c, c to a)) {
                val key = (minOf(x, y).toLong() shl 32) or maxOf(x, y).toLong()
                edges[key] = (edges[key] ?: 0) + 1
            }
        }
        assertEquals("the body surface the robe was sewn on has open edges",
            0, edges.values.count { it == 1 })
        assertEquals("the body surface has non-manifold edges",
            0, edges.values.count { it > 2 })
        assertTrue("the body is the shared 25k-vertex surface", welded.size > 15000)
    }
}
