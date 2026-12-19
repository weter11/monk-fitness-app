package com.monkfitness.app.character

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

/**
 * PR-2a body PBR skin contract: the athlete bodies carry real embedded 2K albedo, tangent-space
 * normal and calibrated roughness PNGs with valid normals, and the monk keeps its own maps.
 */
class BodySkinTextureTest {

    private class Glb(val json: JSONObject, val binary: ByteArray)

    private fun glb(path: String): Glb {
        val file = File("src/main/assets/$path")
        assertTrue("generated asset missing: ${file.absolutePath}", file.exists())
        val raw = file.readBytes()
        val buffer = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(0x46546c67, buffer.getInt(0))
        val jsonLength = buffer.getInt(12)
        val jsonBytes = raw.copyOfRange(20, 20 + jsonLength)
        val doc = JSONObject(String(jsonBytes, Charsets.UTF_8).trim())
        val binStart = 20 + jsonLength + 8
        return Glb(doc, raw.copyOfRange(binStart, raw.size))
    }

    private fun pngSize(bytes: ByteArray): Pair<Int, Int> {
        val magic = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
        )
        for (i in magic.indices) assertEquals("png magic byte $i", magic[i], bytes[i])
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        return buffer.getInt(16) to buffer.getInt(20)
    }

    private fun embeddedImage(glb: Glb, textureIndex: Int): Pair<Int, Int> {
        val textures = glb.json.getJSONArray("textures")
        val images = glb.json.getJSONArray("images")
        val views = glb.json.getJSONArray("bufferViews")
        val image = images.getJSONObject(textures.getJSONObject(textureIndex).getInt("source"))
        val view = views.getJSONObject(image.getInt("bufferView"))
        val offset = view.optInt("byteOffset", 0)
        val length = view.getInt("byteLength")
        return pngSize(glb.binary.copyOfRange(offset, offset + length))
    }

    private fun skinMaterial(glb: Glb): JSONObject {
        val materials = glb.json.getJSONArray("materials")
        for (i in 0 until materials.length()) {
            val material = materials.getJSONObject(i)
            if (material.optString("name") == "Skin") return material
        }
        error("no Skin material")
    }

    @Test
    fun athleteBodiesCarryEmbedded2kSkinPbrMaps() {
        for (preset in listOf(CharacterPreset.MALE_ATHLETIC, CharacterPreset.FEMALE_ATHLETIC)) {
            val glb = glb(preset.bodyAssetPath)
            val material = skinMaterial(glb)
            val pbr = material.getJSONObject("pbrMetallicRoughness")
            val albedo = embeddedImage(glb, pbr.getJSONObject("baseColorTexture").getInt("index"))
            val normal = embeddedImage(glb, material.getJSONObject("normalTexture").getInt("index"))
            val rough = embeddedImage(glb, pbr.getJSONObject("metallicRoughnessTexture").getInt("index"))
            assertTrue("${preset.id} albedo is ${albedo.first}x${albedo.second}", albedo.first >= 1024 && albedo.second >= 1024)
            assertTrue("${preset.id} normal is ${normal.first}x${normal.second}", normal.first >= 512 && normal.first == normal.second)
            assertTrue("${preset.id} roughness is ${rough.first}x${rough.second}", rough.first >= 256 && rough.first == rough.second)
            assertEquals("${preset.id} metallic factor", 0.0, pbr.getDouble("metallicFactor"), 1e-6)
            assertEquals("${preset.id} roughness factor", 1.0, pbr.getDouble("roughnessFactor"), 1e-6)
            val factor = pbr.getJSONArray("baseColorFactor")
            val red = factor.getDouble(0)
            val green = factor.getDouble(1)
            val blue = factor.getDouble(2)
            assertTrue("${preset.id} authored tint is warm: $red/$green/$blue", red in 0.5..0.95 && red > green && green > blue)
        }
    }

    @Test
    fun monkKeepsItsEmbeddedPbrSkinMaps() {
        val glb = glb(CharacterPreset.MONK.bodyAssetPath)
        val material = skinMaterial(glb)
        val pbr = material.getJSONObject("pbrMetallicRoughness")
        val albedo = embeddedImage(glb, pbr.getJSONObject("baseColorTexture").getInt("index"))
        val normal = embeddedImage(glb, material.getJSONObject("normalTexture").getInt("index"))
        val rough = embeddedImage(glb, pbr.getJSONObject("metallicRoughnessTexture").getInt("index"))
        assertTrue("monk albedo", albedo.first >= 1024 && albedo.second >= 1024)
        assertTrue("monk normal", normal.first >= 512 && normal.first == normal.second)
        assertTrue("monk roughness", rough.first >= 256 && rough.first == rough.second)
    }

    @Test
    fun bodyNormalsAreValidUnitVectorsOnEveryVertex() {
        for (preset in CharacterPreset.entries) {
            val glb = glb(preset.bodyAssetPath)
            val accessors = glb.json.getJSONArray("accessors")
            val views = glb.json.getJSONArray("bufferViews")
            val prim = glb.json.getJSONArray("meshes").getJSONObject(0)
                .getJSONArray("primitives").getJSONObject(0)
            val attrs = prim.getJSONObject("attributes")
            val posAccessor = accessors.getJSONObject(attrs.getInt("POSITION"))
            val normalAccessor = accessors.getJSONObject(attrs.getInt("NORMAL"))
            assertEquals("${preset.id} normal count", posAccessor.getInt("count"), normalAccessor.getInt("count"))
            val normalView = views.getJSONObject(normalAccessor.getInt("bufferView"))
            val offset = normalView.optInt("byteOffset", 0) + normalAccessor.optInt("byteOffset", 0)
            val buffer = ByteBuffer.wrap(glb.binary, offset, normalAccessor.getInt("count") * 12)
                .order(ByteOrder.LITTLE_ENDIAN)
            var bad = 0
            val count = normalAccessor.getInt("count")
            for (v in 0 until count) {
                val x = buffer.getFloat()
                val y = buffer.getFloat()
                val z = buffer.getFloat()
                val len = kotlin.math.sqrt(x * x + y * y + z * z)
                if (abs(len - 1f) > 0.02f) bad++
            }
            assertEquals("${preset.id} non-unit normals", 0, bad)
        }
    }

    @Test
    fun appearanceEyePngStays512() {
        for (preset in listOf(CharacterPreset.MALE_ATHLETIC, CharacterPreset.FEMALE_ATHLETIC)) {
            val glb = glb(preset.appearanceAssetPath)
            val images = glb.json.getJSONArray("images")
            assertNotNull(images)
            val views = glb.json.getJSONArray("bufferViews")
            var found = false
            for (i in 0 until images.length()) {
                val view = views.getJSONObject(images.getJSONObject(i).getInt("bufferView"))
                val offset = view.optInt("byteOffset", 0)
                val bytes = glb.binary.copyOfRange(offset, offset + view.getInt("byteLength"))
                if (bytes[0] == 0x89.toByte()) {
                    val (w, h) = pngSize(bytes)
                    if (w == 512 && h == 512) found = true
                }
            }
            assertTrue("${preset.id} 512x512 eye PNG", found)
        }
    }
}
