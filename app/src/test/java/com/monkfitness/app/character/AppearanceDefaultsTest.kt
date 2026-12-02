package com.monkfitness.app.character

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The look a session opens with, measured against the assets it is drawn from.
 *
 * The defect this pins: the shipped start state was `NONE` / `NONE` / `NATIVE`, so the 3D viewport
 * opened on an untextured grey figure with nothing on screen to dress it. A default is only complete
 * if the preset's own appearance asset can draw it — a haircut that names a mesh the GLB does not ship
 * is refused by the stage and leaves the head bare again, silently.
 */
class AppearanceDefaultsTest {

    /** Counts what reached the wardrobe, so "the start state costs nothing" is a number. */
    private class Recorder : AppearanceTarget {
        var attempts = 0
            private set

        override fun applyHair(style: HairStyle, color: HairColor): Boolean {
            attempts++
            return true
        }

        override fun applyApparel(set: ApparelSet): Boolean {
            attempts++
            return true
        }

        override fun applySkin(tone: SkinTone): Boolean {
            attempts++
            return true
        }
    }

    private fun asset(preset: CharacterPreset): AppearanceAsset =
        AppearanceAsset.read(File("src/main/assets/${preset.appearanceAssetPath}").readBytes())

    @Test
    fun everyPresetStartsInAFullLookItsOwnAssetCanDraw() {
        for (preset in CharacterPreset.entries) {
            val look = AppearanceDefaults.forPreset(preset)
            assertNotEquals("${preset.id} must not open undressed", ApparelSet.NONE, look.apparel)
            // A shaved head is an authored look, so NONE is allowed — but only when the asset ships
            // no haircut to draw, and a preset whose asset does ship one must wear it.
            val styles = HairStyle.entries.filter { it.meshName != null }
            if (look.hairStyle == HairStyle.NONE) {
                assertTrue(
                    "${preset.id} opens bare-headed, so its asset must ship no haircut",
                    styles.none { asset(preset).part(it.meshName) != null }
                )
            }
            assertTrue(
                "${preset.id} must open on an authored tone or on its own baked maps",
                look.skinTone.authored || look.skinTone == SkinTone.NATIVE
            )

            val worn = asset(preset)
            // A bare-headed look names no part; a style it does name has to be in the asset.
            look.hairStyle.meshName?.let {
                assertNotNull("${preset.id} cannot draw its default haircut ${look.hairStyle.id}", worn.part(it))
            }
            assertNotNull(
                "${preset.id} cannot draw its default garment ${look.apparel.id}",
                worn.part(look.apparel.meshName)
            )
            assertNotNull("${preset.id} lost its eyes", worn.part("Eyes"))
        }
    }

    @Test
    fun eachBodyWearsItsOwnHaircutAndTheWardrobeIsShared() {
        val male = AppearanceDefaults.forPreset(CharacterPreset.MALE_ATHLETIC)
        val female = AppearanceDefaults.forPreset(CharacterPreset.FEMALE_ATHLETIC)

        assertNotEquals(
            "a preset-matched haircut that is the same on both bodies is not preset-matched",
            male.hairStyle,
            female.hairStyle
        )
        assertEquals(HairStyle.SHORT_CROP, male.hairStyle)
        assertEquals(HairStyle.HIGH_PONYTAIL, female.hairStyle)
        assertEquals("the shade is the wardrobe's, not the body's", male.hairColor, female.hairColor)
        assertEquals(male.apparel, female.apparel)
        assertEquals(male.skinTone, female.skinTone)
        assertEquals("the default body wears its own default look", Appearance.DEFAULT, male)
    }

    @Test
    fun aBodySwitchRehomesTheHaircutAndKeepsEverythingTheUserChose() {
        val chosen = Appearance(HairStyle.NONE, HairColor.AUBURN, ApparelSet.NONE, SkinTone.DEEP)

        val moved = AppearanceDefaults.afterPresetChange(
            chosen,
            CharacterPreset.FEMALE_ATHLETIC,
            hairChosen = false
        )

        assertEquals("the new body brings its own haircut", HairStyle.HIGH_PONYTAIL, moved.hairStyle)
        assertEquals("the shade is the user's", HairColor.AUBURN, moved.hairColor)
        assertEquals("a garment the user took off stays off", ApparelSet.NONE, moved.apparel)
        assertEquals("the tone is the user's", SkinTone.DEEP, moved.skinTone)
    }

    @Test
    fun aChosenHaircutSurvivesEveryBodyThatCanWearIt() {
        val chosen = Appearance(HairStyle.BOB_CUT, HairColor.BLONDE, ApparelSet.COMPRESSION_SET, SkinTone.FAIR)

        for (preset in CharacterPreset.entries.filter { !it.ownLook }) {
            assertEquals(
                "a chosen look must not be re-homed onto ${preset.id}",
                chosen,
                AppearanceDefaults.afterPresetChange(chosen, preset, hairChosen = true)
            )
        }

        // The monk is a whole look: his asset ships one garment and his skin maps are the surface, so
        // the athlete's set and flat tone cannot be drawn on him. The body chip dresses him instead of
        // leaving the stage to refuse a mesh it does not carry.
        val monk = AppearanceDefaults.afterPresetChange(chosen, CharacterPreset.MONK, hairChosen = true)
        assertEquals("the user's haircut still rides the new body", HairStyle.BOB_CUT, monk.hairStyle)
        assertEquals("the shade is the user's", HairColor.BLONDE, monk.hairColor)
        assertEquals("the monk wears the robe his asset carries", ApparelSet.SHAOLIN_ROBE, monk.apparel)
        assertEquals("the monk's baked maps are his tone", SkinTone.NATIVE, monk.skinTone)
    }

    @Test
    fun theMonksWardrobeDoesNotFollowHimOntoAnAthlete() {
        val monk = AppearanceDefaults.forPreset(CharacterPreset.MONK)
        for (preset in CharacterPreset.entries.filter { !it.ownLook }) {
            val athlete = AppearanceDefaults.afterPresetChange(monk, preset, hairChosen = false)
            assertEquals("${preset.id} cannot wear the robe", AppearanceDefaults.APPAREL, athlete.apparel)
            assertEquals("${preset.id} has no baked maps to draw", AppearanceDefaults.SKIN_TONE, athlete.skinTone)
            assertEquals("the new body brings its own haircut", AppearanceDefaults.hairFor(preset), athlete.hairStyle)
        }
    }

    @Test
    fun aSessionThatStartsWithItsOwnLookWritesNothing() {
        // A rebuilt session re-applies the look it already draws; the guard is what makes that free.
        for (preset in CharacterPreset.entries) {
            val recorder = Recorder()
            val look = AppearanceDefaults.forPreset(preset)
            val switch = AppearanceSwitch(recorder, look)

            repeat(120) { assertFalse("frame $it rewrote the start state", switch.apply(look)) }

            assertEquals("${preset.id} asked the wardrobe for a look it already had", 0, recorder.attempts)
            assertEquals(0, switch.transitions)
        }
    }

    @Test
    fun theDefaultGarmentLeavesTheSceneUnderXray() {
        for (preset in CharacterPreset.entries) {
            val look = AppearanceDefaults.forPreset(preset)
            assertEquals(
                "an opaque body wears the default garment opaque",
                ApparelDraw.OPAQUE,
                apparelDraw(look.apparel, SkinMode.OPAQUE)
            )
            assertEquals(
                "X-ray is an anatomy view: no cloth between the eye and the muscle layers",
                ApparelDraw.HIDDEN,
                apparelDraw(look.apparel, SkinMode.XRAY)
            )
        }
    }
}
