package com.monkfitness.app.character

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The maps the monk's wardrobe ships are real images, and the app's own decoder can read them.
 *
 * A `.glb` that names a texture it does not carry, or carries a PNG the decoder refuses, fails here
 * rather than on the handset: the material would otherwise draw its factor and read as flat cloth.
 */
class AppearanceTextureTest {

    private val asset: AppearanceAsset by lazy {
        val file = File("src/main/assets/${CharacterPreset.MONK.appearanceAssetPath}")
        assertTrue("generated asset missing: ${file.absolutePath}", file.exists())
        AppearanceAsset.read(file.readBytes())
    }

    private fun decoded(index: Int): CharacterImage {
        assertTrue("image $index is inside the asset", index < asset.images.size)
        return CharacterImage.decode(asset.images[index])
    }

    @Test
    fun theRobeShipsABaseColourANormalAndARoughnessMap() {
        val slots = asset.textures["Apparel"]
        assertTrue("the robe material names its maps", slots != null && slots.any)
        assertEquals("four maps: iris, linen albedo, linen normal, linen roughness", 4, asset.images.size)

        val albedo = decoded(slots!!.baseColor)
        assertEquals("linen albedo size", 1024, albedo.width)
        val normal = decoded(slots.normal)
        assertEquals("linen normal size", 1024, normal.width)
        val roughness = decoded(slots.metallicRoughness)
        assertEquals("linen roughness size", 1024, roughness.width)

        // The map is unbleached linen, not the finished colour: the saffron tunic, charcoal trousers
        // and dark sash are baked into the garment's COLOR_0 tint, so the base map stays a warm fibre.
        var red = 0L
        var green = 0L
        var blue = 0L
        val step = 4 * 97
        var count = 0
        for (pixel in 0 until albedo.width * albedo.height step 97) {
            red += albedo.rgba[pixel * 4].toInt() and 0xFF
            green += albedo.rgba[pixel * 4 + 1].toInt() and 0xFF
            blue += albedo.rgba[pixel * 4 + 2].toInt() and 0xFF
            count++
        }
        val meanRed = red / count
        val meanBlue = blue / count
        println("linen mean r=$meanRed g=${green / count} b=$meanBlue")
        assertTrue("the linen must stay a warm fibre, not a greyscale placeholder", meanRed > meanBlue + 8)
        assertTrue("the linen must not be blown out to paper white", meanRed < 245)
        assertTrue("the weave varies across the tile", green / count > 0)

        // A tangent-space normal map sits around +Z: red and green near half, blue high.
        var normalBlue = 0L
        var pixels = 0
        for (pixel in 0 until normal.width * normal.height step 89) {
            normalBlue += normal.rgba[pixel * 4 + 2].toInt() and 0xFF
            pixels++
        }
        val meanNormalBlue = normalBlue / pixels
        println("linen normal mean b=$meanNormalBlue")
        assertTrue("the normal map is mostly +Z ($meanNormalBlue)", meanNormalBlue in 140..255)
        assertTrue("the roughness map is not a constant zero", roughness.rgba.any { it.toInt() != 0 })
    }

    @Test
    fun theAthletePresetsAlsoNameTheirNormalMap() {
        val presets = listOf(
            CharacterPreset.MALE_ATHLETIC to "male",
            CharacterPreset.FEMALE_ATHLETIC to "female"
        )
        for ((preset, label) in presets) {
            val file = File("src/main/assets/${preset.appearanceAssetPath}")
            assertTrue("$label appearance asset missing: ${file.absolutePath}", file.exists())
            val appearance = AppearanceAsset.read(file.readBytes())
            val slots = appearance.textures["Apparel"]
            assertTrue("$label apparel material names its maps", slots != null)
            assertTrue("$label normal slot bound (${slots!!.normal})", slots.normal >= 0)
            assertTrue("$label base colour slot bound", slots.baseColor >= 0)
            assertTrue("$label metallic-roughness slot bound", slots.metallicRoughness >= 0)

            val normal = CharacterImage.decode(appearance.images[slots.normal])
            assertEquals("$label linen normal size", 1024, normal.width)
            var blue = 0L
            var count = 0
            for (pixel in 0 until normal.width * normal.height step 97) {
                blue += normal.rgba[pixel * 4 + 2].toInt() and 0xFF
                count++
            }
            val meanBlue = blue / count
            println("$label normal mean b=$meanBlue")
            assertTrue("$label normal map is mostly +Z ($meanBlue)", meanBlue in 140..255)
        }
    }

    @Test
    fun theEyeShipsAnIrisAndAPupil() {
        val slots = asset.textures["Eye"]
        assertTrue("the eye material names its map", slots != null && slots.baseColor >= 0)
        val iris = decoded(slots!!.baseColor)
        assertEquals("iris map size", 1024, iris.width)
        // v = 0 is the forward pole: the top rows are the pupil, the band under it the iris.
        fun mean(row: Int): Int {
            var total = 0L
            val width = iris.width
            for (x in 0 until width) {
                val at = (row * width + x) * 4
                total += (iris.rgba[at].toInt() and 0xFF) +
                    (iris.rgba[at + 1].toInt() and 0xFF) +
                    (iris.rgba[at + 2].toInt() and 0xFF)
            }
            return (total / (width * 3)).toInt()
        }
        val pupil = mean(20)
        val irisBand = mean((0.12 * 1024).toInt())
        val sclera = mean((0.60 * 1024).toInt())
        println("eye rows pupil=$pupil iris=$irisBand sclera=$sclera")
        assertTrue("the pupil is the darkest band ($pupil)", pupil < irisBand)
        assertTrue("the iris is darker than the sclera ($irisBand < $sclera)", irisBand < sclera)
        assertTrue("the sclera is bright ($sclera)", sclera > 180)
    }
}
