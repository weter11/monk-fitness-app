package com.monkfitness.app.character

import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** One triangle range of a part, drawn under the named material of the appearance asset. */
internal class AppearancePrimitive(val material: String, val indices: IntArray)

/**
 * One part of the appearance asset — the eyes, a haircut or the garment — in the packed arrays a
 * Filament vertex buffer and morph target buffer are filled from without a second conversion.
 */
internal class AppearancePart(
    val name: String,
    val positions: FloatArray,
    val normals: FloatArray,
    val uvs: FloatArray,
    /** Four normalized bytes per vertex, or null when the part carries no authored colour. */
    val colours: ByteArray?,
    val joints: IntArray,
    val weights: FloatArray,
    val primitives: List<AppearancePrimitive>,
    /** Per-target position deltas, `vertexCount * 3` floats each, in the body's own target order. */
    val targets: List<FloatArray>,
    val bounds: FloatArray
) {
    val vertexCount: Int get() = positions.size / 3
    val triangleCount: Int get() = primitives.sumOf { it.indices.size } / 3
}

/** The image each of a material's texture slots reads, in image indices; -1 when the slot is a factor. */
internal class MaterialTextureIndices(
    val baseColor: Int = -1,
    val normal: Int = -1,
    val metallicRoughness: Int = -1
) {
    val any: Boolean get() = baseColor >= 0 || normal >= 0 || metallicRoughness >= 0
}

/** The named glTF factors of one material, read back so the runtime draws what the GLB authored. */
internal class MaterialFactors(
    val metallic: Float,
    val roughness: Float,
    val baseColor: FloatArray?,
    val sheenColor: FloatArray?,
    val sheenRoughness: Float?
)

/**
 * The appearance GLB read without gltfio: its skin's joint names and every part's primitives.
 *
 * The joint names are read out so the session can refuse an asset skinned to a different skeleton
 * before a single vertex reaches the GPU: hair and cloth ride the body's own 34-joint palette, and an
 * asset from another rig would deform silently into garbage rather than fail.
 */
internal class AppearanceAsset private constructor(
    val jointNames: List<String>,
    val parts: List<AppearancePart>,
    /** The asset's own PNG maps, by image index: the linen weave and the iris. */
    val images: List<ByteArray>,
    /** Which image each material's slots read, or -1 for a slot the asset leaves as a factor. */
    val textures: Map<String, MaterialTextureIndices>,
    /** The authored PBR/sheen factors by material name; the stage reads these instead of hardcoding. */
    val materialFactors: Map<String, MaterialFactors>
) {

    fun part(name: String?): AppearancePart? = parts.firstOrNull { it.name == name }

    companion object {
        private const val MAGIC = 0x46546C67
        private const val CHUNK_JSON = 0x4E4F534A
        private const val CHUNK_BIN = 0x004E4942
        private const val FLOAT = 5126
        private const val UNSIGNED_BYTE = 5121
        private const val UNSIGNED_SHORT = 5123
        private const val UNSIGNED_INT = 5125
        private const val MODE_TRIANGLES = 4

        fun read(bytes: ByteArray): AppearanceAsset {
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
            val json = root ?: throw IllegalArgumentException("the appearance GLB carries no JSON chunk")
            val accessors = json.getJSONArray("accessors")
            val views = json.getJSONArray("bufferViews")
            val nodes = json.getJSONArray("nodes")
            val nodeNames = (0 until nodes.length()).map { nodes.getJSONObject(it).optString("name", "node$it") }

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
                val width = when (entry.getInt("componentType")) {
                    FLOAT -> 4
                    UNSIGNED_BYTE -> 1
                    UNSIGNED_SHORT -> 2
                    UNSIGNED_INT -> 4
                    else -> throw IllegalArgumentException(
                        "accessor $index has component type ${entry.getInt("componentType")}"
                    )
                }
                return Accessor(
                    base = view.optInt("byteOffset", 0) + entry.optInt("byteOffset", 0),
                    count = entry.getInt("count"),
                    stride = view.optInt("byteStride", components * width),
                    componentType = entry.getInt("componentType"),
                    components = components,
                    normalized = entry.optBoolean("normalized", false)
                )
            }

            fun floats(index: Int): FloatArray {
                val a = accessor(index)
                require(a.componentType == FLOAT) { "accessor $index is not float" }
                return FloatArray(a.count * a.components) { entry ->
                    bin.getFloat(a.base + (entry / a.components) * a.stride + (entry % a.components) * 4)
                }
            }

            fun unsigned(index: Int): IntArray {
                val a = accessor(index)
                require(
                    a.componentType == UNSIGNED_SHORT || a.componentType == UNSIGNED_INT ||
                        a.componentType == UNSIGNED_BYTE
                ) { "accessor $index is not an unsigned integer" }
                val width = when (a.componentType) {
                    UNSIGNED_BYTE -> 1
                    UNSIGNED_SHORT -> 2
                    else -> 4
                }
                return IntArray(a.count * a.components) { entry ->
                    val at = a.base + (entry / a.components) * a.stride + (entry % a.components) * width
                    when (width) {
                        1 -> bin.get(at).toInt() and 0xFF
                        2 -> bin.getShort(at).toInt() and 0xFFFF
                        else -> bin.getInt(at)
                    }
                }
            }

            fun colourBytes(index: Int, vertexCount: Int): ByteArray {
                val a = accessor(index)
                require(a.componentType == UNSIGNED_BYTE && a.components == 4) {
                    "accessor $index is not a normalized ubyte4 colour"
                }
                require(a.normalized) { "accessor $index carries no normalized flag" }
                return ByteArray(vertexCount * 4) { entry ->
                    bin.get(a.base + (entry / 4) * a.stride + entry % 4)
                }
            }

            val skin = json.getJSONArray("skins").getJSONObject(0)
            val jointNodes = skin.getJSONArray("joints")
            require(jointNodes.length() > 0) { "the appearance GLB binds no joints" }
            val jointNames = (0 until jointNodes.length()).map { nodeNames[jointNodes.getInt(it)] }

            val materials = json.optJSONArray("materials")
            fun materialName(index: Int): String =
                materials?.optJSONObject(index)?.optString("name")?.ifEmpty { "material$index" } ?: "material$index"

            val meshes = json.getJSONArray("meshes")
            val parts = ArrayList<AppearancePart>(meshes.length())
            for (index in 0 until meshes.length()) {
                val mesh = meshes.getJSONObject(index)
                val name = mesh.optString("name").ifEmpty { "part$index" }
                val primitives = mesh.getJSONArray("primitives")
                require(primitives.length() >= 1) { "$name carries no primitive" }
                val first = primitives.getJSONObject(0)
                val attributes = first.getJSONObject("attributes")
                for (required in listOf("POSITION", "NORMAL", "TEXCOORD_0", "JOINTS_0", "WEIGHTS_0")) {
                    require(attributes.has(required)) { "$name carries no $required" }
                }
                val positions = floats(attributes.getInt("POSITION"))
                val vertexCount = positions.size / 3
                require(vertexCount > 0) { "$name has no vertex" }

                val ranges = ArrayList<AppearancePrimitive>(primitives.length())
                for (p in 0 until primitives.length()) {
                    val primitive = primitives.getJSONObject(p)
                    require(primitive.optInt("mode", MODE_TRIANGLES) == MODE_TRIANGLES) {
                        "$name primitive $p is not triangles"
                    }
                    val hat = primitive.getJSONObject("attributes").getInt("POSITION")
                    require(hat == attributes.getInt("POSITION")) {
                        "$name primitive $p carries its own vertices, not the part's"
                    }
                    val indices = unsigned(primitive.getInt("indices"))
                    require(indices.size % 3 == 0) { "$name primitive $p is not whole triangles" }
                    for (triangle in indices) {
                        require(triangle in 0 until vertexCount) { "$name indexes vertex $triangle of $vertexCount" }
                    }
                    require(indices.isNotEmpty()) { "$name primitive $p carries no triangle" }
                    ranges += AppearancePrimitive(
                        material = materialName(primitive.optInt("material", 0)),
                        indices = indices
                    )
                }

                val declared = primitives.getJSONObject(0).optJSONArray("targets")
                val targetCount = declared?.length() ?: 0
                val targets = ArrayList<FloatArray>(targetCount)
                for (t in 0 until targetCount) {
                    targets += floats(declared!!.getJSONObject(t).getInt("POSITION"))
                }
                require(targets.all { it.size == vertexCount * 3 }) { "$name morph deltas do not match its vertices" }

                val joints = unsigned(attributes.getInt("JOINTS_0"))
                val weights = floats(attributes.getInt("WEIGHTS_0"))
                val normals = floats(attributes.getInt("NORMAL"))
                val uvs = floats(attributes.getInt("TEXCOORD_0"))
                require(normals.size == positions.size) { "$name normals do not match its vertices" }
                require(uvs.size == vertexCount * 2) { "$name uv0 does not match its vertices" }
                require(joints.size == vertexCount * 4) { "$name joints do not match its vertices" }
                require(weights.size == vertexCount * 4) { "$name weights do not match its vertices" }
                for (joint in joints) {
                    require(joint in jointNames.indices) { "$name names joint $joint of ${jointNames.size}" }
                }
                for (vertex in 0 until vertexCount) {
                    var sum = 0f
                    for (slot in 0 until 4) sum += weights[vertex * 4 + slot]
                    require(kotlin.math.abs(sum - 1f) <= 1e-4f) { "$name vertex $vertex weights sum to $sum" }
                }
                val colours = if (attributes.has("COLOR_0")) {
                    colourBytes(attributes.getInt("COLOR_0"), vertexCount)
                } else {
                    null
                }

                val bounds = FloatArray(6)
                for (component in 0 until 3) {
                    var min = Float.MAX_VALUE
                    var max = -Float.MAX_VALUE
                    for (vertex in 0 until vertexCount) {
                        val value = positions[vertex * 3 + component]
                        if (value < min) min = value
                        if (value > max) max = value
                    }
                    bounds[component] = min
                    bounds[component + 3] = max
                }

                parts += AppearancePart(
                    name = name,
                    positions = positions,
                    normals = normals,
                    uvs = uvs,
                    colours = colours,
                    joints = joints,
                    weights = weights,
                    primitives = ranges,
                    targets = targets,
                    bounds = bounds
                )
            }
            require(parts.isNotEmpty()) { "the appearance GLB carries no part" }

            val imageBytes = ArrayList<ByteArray>(json.optJSONArray("images")?.length() ?: 0)
            val declaredImages = json.optJSONArray("images")
            if (declaredImages != null) {
                for (index in 0 until declaredImages.length()) {
                    val view = views.getJSONObject(declaredImages.getJSONObject(index).getInt("bufferView"))
                    val start = view.optInt("byteOffset", 0)
                    val length = view.getInt("byteLength")
                    imageBytes += ByteArray(length) { entry -> bin.get(start + entry) }
                }
            }
            val textureIndexToImage = IntArray(json.optJSONArray("textures")?.length() ?: 0) { -1 }
            json.optJSONArray("textures")?.let { declared ->
                for (index in 0 until declared.length()) {
                    textureIndexToImage[index] = declared.getJSONObject(index).optInt("source", -1)
                }
            }
            fun imageOf(textureIndex: Int): Int =
                if (textureIndex in textureIndexToImage.indices) textureIndexToImage[textureIndex] else -1

            val textureSlots = HashMap<String, MaterialTextureIndices>(4)
            val materialFactors = HashMap<String, MaterialFactors>(4)
            for (index in 0 until (materials?.length() ?: 0)) {
                val material = materials!!.getJSONObject(index)
                val pbr = material.optJSONObject("pbrMetallicRoughness")
                val name = materialName(index)
                textureSlots[name] = MaterialTextureIndices(
                    baseColor = imageOf(pbr?.optJSONObject("baseColorTexture")?.optInt("index", -1) ?: -1),
                    normal = imageOf(material.optJSONObject("normalTexture")?.optInt("index", -1) ?: -1),
                    metallicRoughness = imageOf(
                        pbr?.optJSONObject("metallicRoughnessTexture")?.optInt("index", -1) ?: -1
                    )
                )
                val sheen = material.optJSONObject("extensions")?.optJSONObject("KHR_materials_sheen")
                materialFactors[name] = MaterialFactors(
                    metallic = pbr?.optDouble("metallicFactor", 0.0)?.toFloat() ?: 0f,
                    roughness = pbr?.optDouble("roughnessFactor", 1.0)?.toFloat() ?: 1f,
                    baseColor = pbr?.optJSONArray("baseColorFactor")?.let { array ->
                        FloatArray(array.length()) { array.optDouble(it, 1.0).toFloat() }
                    },
                    sheenColor = sheen?.optJSONArray("sheenColorFactor")?.let { array ->
                        FloatArray(array.length()) { array.optDouble(it, 0.0).toFloat() }
                    },
                    sheenRoughness = sheen?.optDouble("sheenRoughnessFactor", Double.NaN)
                        ?.takeUnless { it.isNaN() }?.toFloat()
                )
            }
            return AppearanceAsset(jointNames, parts, imageBytes, textureSlots, materialFactors)
        }
    }

    private class Accessor(
        val base: Int,
        val count: Int,
        val stride: Int,
        val componentType: Int,
        val components: Int,
        val normalized: Boolean
    )
}
