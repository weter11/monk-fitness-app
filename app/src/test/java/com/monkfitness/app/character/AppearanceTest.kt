package com.monkfitness.app.character

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The wardrobe's vocabulary: every colour preset is its own look, every haircut and garment names a
 * mesh or nothing, and the garment's answer to the X-ray pass is a rule a test can read.
 */
class AppearanceTest {

    @Test
    fun everyHairStyleEitherNamesAMeshOrDrawsNothing() {
        for (style in HairStyle.entries) {
            if (style == HairStyle.NONE) {
                assertEquals("a bare head draws no mesh", null, style.meshName)
            } else {
                assertTrue("${style.id} must name the mesh it draws", style.meshName?.startsWith("Hair_") == true)
            }
        }
        assertEquals("four styles, one of them bare", 4, HairStyle.entries.size)
        assertEquals("every style id is distinct", HairStyle.entries.size, HairStyle.entries.map { it.id }.toSet().size)
        assertEquals("every mesh name is distinct", 3, HairStyle.entries.mapNotNull { it.meshName }.toSet().size)
    }

    @Test
    fun everyHairColourIsItsOwnShadeWithItsOwnSheen() {
        assertEquals(4, HairColor.entries.size)
        assertEquals(HairColor.entries.size, HairColor.entries.map { it.id }.toSet().size)
        for (colour in HairColor.entries) {
            for (component in listOf(colour.red, colour.green, colour.blue)) {
                assertTrue("${colour.id} base colour $component outside 0..1", component in 0f..1f)
            }
            for (component in listOf(colour.sheenRed, colour.sheenGreen, colour.sheenBlue)) {
                assertTrue("${colour.id} sheen $component outside 0..1", component in 0f..1f)
            }
            assertTrue("${colour.id} roughness outside 0..1", colour.roughness in 0f..1f)
            assertTrue("${colour.id} sheen roughness outside 0..1", colour.sheenRoughness in 0f..1f)
            // The sheen lobe is what catches the light on a strand: a sheen at or below the base colour
            // would be invisible on the dark presets and the head would read as a solid cap.
            val base = colour.red + colour.green + colour.blue
            val sheen = colour.sheenRed + colour.sheenGreen + colour.sheenBlue
            assertTrue("${colour.id} sheen $sheen must be brighter than its base $base", sheen > base)
        }
        assertEquals(4, HairColor.entries.map { listOf(it.red, it.green, it.blue) }.toSet().size)
    }

    @Test
    fun theSkinTonesVaryToneAndResponseAndTheNativeOneWritesNothing() {
        assertFalse("the native tone is the asset's own colour", SkinTone.NATIVE.authored)
        for (tone in SkinTone.entries - SkinTone.NATIVE) {
            assertTrue("${tone.id} must be authored", tone.authored)
            for (component in listOf(tone.red, tone.green, tone.blue)) {
                assertTrue("${tone.id} colour $component outside 0..1", component in 0f..1f)
            }
            assertTrue("${tone.id} roughness outside 0..1", tone.roughness in 0f..1f)
        }
        // A tone that only moved the colour would still read as the same plastic: the presets differ
        // in roughness too, and the deepest skin is the glossiest.
        val roughness = SkinTone.entries.filter { it.authored }.map { it.roughness }
        assertEquals("every tone ships its own roughness", roughness.size, roughness.toSet().size)
        assertTrue(
            "the deepest tone must be no rougher than the fairest",
            SkinTone.DEEP.roughness < SkinTone.FAIR.roughness
        )
    }

    @Test
    fun theApparelDrawRuleFollowsTheMuscleLayerAndNeverBlocksIt() {
        assertEquals("no set is no draw", ApparelDraw.HIDDEN, apparelDraw(ApparelSet.NONE, SkinMode.OPAQUE, true))
        assertEquals(
            "an opaque body wears an opaque garment",
            ApparelDraw.OPAQUE,
            apparelDraw(ApparelSet.COMPRESSION_SET, SkinMode.OPAQUE, true)
        )
        assertEquals(
            "under X-ray the garment blends at the skin's alpha",
            ApparelDraw.XRAY,
            apparelDraw(ApparelSet.COMPRESSION_SET, SkinMode.XRAY, true)
        )
        assertEquals(
            "a body that cannot blend hides the garment rather than hiding the layer",
            ApparelDraw.HIDDEN,
            apparelDraw(ApparelSet.COMPRESSION_SET, SkinMode.XRAY, translucent = false)
        )
        assertEquals(
            "the refusal is the X-ray's alone: the opaque mode still wears it",
            ApparelDraw.OPAQUE,
            apparelDraw(ApparelSet.COMPRESSION_SET, SkinMode.OPAQUE, translucent = false)
        )
    }

    @Test
    fun anAppearanceIsAValueAndItsTokenIsDistinct() {
        val base = Appearance()
        assertEquals(base, Appearance(HairStyle.NONE, HairColor.BRUNETTE, ApparelSet.NONE, SkinTone.NATIVE))
        assertEquals(base.hashCode(), Appearance().hashCode())
        assertEquals(base.id, Appearance().id)

        val variants = buildList {
            for (style in HairStyle.entries - HairStyle.NONE) add(base.withHair(style))
            for (colour in HairColor.entries - HairColor.BRUNETTE) add(base.withHair(HairStyle.SHORT_CROP, colour))
            for (set in ApparelSet.entries - ApparelSet.NONE) add(base.withApparel(set))
            for (tone in SkinTone.entries - SkinTone.NATIVE) add(base.withSkin(tone))
        }
        assertEquals("every look away from the default is its own value", 11, variants.size)
        assertTrue("no variant may equal the default", variants.none { it == base })
        assertEquals("every distinct setting has a distinct token", variants.size, variants.map { it.id }.toSet().size)
        assertNotEquals(base, base.withApparel(ApparelSet.COMPRESSION_SET))
        assertEquals("a style change keeps the colour", base.withHair(HairStyle.BOB_CUT).hairColor, base.hairColor)
        assertEquals("a tone change keeps the garment", base.withSkin(SkinTone.DEEP).apparel, base.apparel)

        for (preset in CharacterPreset.entries) {
            assertTrue(
                "${preset.id} needs an appearance asset beside its body",
                preset.appearanceAssetPath.endsWith(".glb") && preset.appearanceAssetPath.startsWith("characters/")
            )
        }
        assertEquals(
            "the two presets are two assets",
            CharacterPreset.entries.map { it.appearanceAssetPath }.toSet().size,
            CharacterPreset.entries.size
        )
    }
}
