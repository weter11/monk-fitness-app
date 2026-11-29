package com.monkfitness.app.character

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The appearance guard: a change writes only the parts that moved, and a frame that asks for what is
 * already drawn writes nothing at all. That is the whole cost model of the wardrobe — the chips fire
 * on every tap, and a rebuilt session re-applies the look it already has.
 *
 * The axis tests start from the bare look on purpose: they are about which axis a change touches, and
 * the shipped default is dressed, so a default start would hide the garment and tone behind "already
 * worn". `theFirstApplyOfTheDefaultWritesNothing` is the one that reads the real start state.
 */
class AppearanceSwitchTest {

    /** Records what reached the wardrobe; [accepts] models a part the stage cannot draw. */
    private class Recorder(
        private val acceptsHair: (HairStyle) -> Boolean = { true },
        private val acceptsApparel: (ApparelSet) -> Boolean = { true },
        private val acceptsSkin: (SkinTone) -> Boolean = { true }
    ) : AppearanceTarget {
        val hair = ArrayList<Pair<HairStyle, HairColor>>()
        val apparel = ArrayList<ApparelSet>()
        val skin = ArrayList<SkinTone>()
        var attempts = 0
            private set

        override fun applyHair(style: HairStyle, color: HairColor): Boolean {
            attempts++
            if (!acceptsHair(style)) return false
            hair += style to color
            return true
        }

        override fun applyApparel(set: ApparelSet): Boolean {
            attempts++
            if (!acceptsApparel(set)) return false
            apparel += set
            return true
        }

        override fun applySkin(tone: SkinTone): Boolean {
            attempts++
            if (!acceptsSkin(tone)) return false
            skin += tone
            return true
        }
    }

    /** A switch on the bare look, so each axis has somewhere to move to. */
    private fun bareSwitch(recorder: AppearanceTarget): AppearanceSwitch =
        AppearanceSwitch(recorder, Appearance())

    @Test
    fun theFirstApplyOfTheDefaultWritesNothing() {
        val recorder = Recorder()
        val switch = AppearanceSwitch(recorder)

        assertFalse("the session starts in the default look", switch.apply(Appearance.DEFAULT))

        assertEquals(0, recorder.attempts)
        assertEquals(0, switch.transitions)
        assertEquals(0, switch.hairWrites + switch.apparelWrites + switch.skinWrites)
    }

    @Test
    fun aSteadyFrameWritesNothing() {
        val recorder = Recorder()
        val switch = bareSwitch(recorder)
        val look = Appearance(HairStyle.BOB_CUT, HairColor.AUBURN, ApparelSet.COMPRESSION_SET, SkinTone.OLIVE)

        assertTrue(switch.apply(look))
        repeat(120) { assertFalse("frame $it re-applied the look it already drew", switch.apply(look)) }

        assertEquals("one transition for 120 frames", 1, switch.transitions)
        assertEquals(listOf(HairStyle.BOB_CUT to HairColor.AUBURN), recorder.hair)
        assertEquals(listOf(ApparelSet.COMPRESSION_SET), recorder.apparel)
        assertEquals(listOf(SkinTone.OLIVE), recorder.skin)
    }

    @Test
    fun aColourChangeWritesTheHairAndNothingElse() {
        val recorder = Recorder()
        val switch = bareSwitch(recorder)
        switch.apply(Appearance(HairStyle.SHORT_CROP, HairColor.BRUNETTE, ApparelSet.COMPRESSION_SET, SkinTone.TAN))

        assertTrue(switch.apply(Appearance(HairStyle.SHORT_CROP, HairColor.BLONDE, ApparelSet.COMPRESSION_SET, SkinTone.TAN)))

        assertEquals("the colour is the hair's own write", 2, switch.hairWrites)
        assertEquals("the garment was not rewritten", 1, switch.apparelWrites)
        assertEquals("the tone was not rewritten", 1, switch.skinWrites)
    }

    @Test
    fun aGarmentChangeWritesTheGarmentAndNothingElse() {
        val recorder = Recorder()
        val switch = bareSwitch(recorder)
        switch.apply(Appearance(HairStyle.HIGH_PONYTAIL, HairColor.BLACK, ApparelSet.NONE, SkinTone.FAIR))

        assertTrue(switch.apply(Appearance(HairStyle.HIGH_PONYTAIL, HairColor.BLACK, ApparelSet.COMPRESSION_SET, SkinTone.FAIR)))

        assertEquals("the haircut did not move again", 1, switch.hairWrites)
        assertEquals("only the garment was rewritten", 1, switch.apparelWrites)
        assertEquals("the tone did not move", 1, switch.skinWrites)
        assertEquals(listOf(ApparelSet.COMPRESSION_SET), recorder.apparel)
    }

    @Test
    fun aToneChangeWritesTheToneAndNothingElse() {
        val recorder = Recorder()
        val switch = bareSwitch(recorder)
        switch.apply(Appearance(apparel = ApparelSet.COMPRESSION_SET))

        assertTrue(switch.apply(Appearance(apparel = ApparelSet.COMPRESSION_SET).withSkin(SkinTone.DEEP)))

        assertEquals("the hair did not move", 0, switch.hairWrites)
        assertEquals("the garment was written once, when it was put on", 1, switch.apparelWrites)
        assertEquals("the tone is the body's own write", 1, switch.skinWrites)
        assertEquals(listOf(SkinTone.DEEP), recorder.skin)
    }

    @Test
    fun aRefusedPartIsAskedForOnceAndCostsNoTransition() {
        val recorder = Recorder(acceptsHair = { it == HairStyle.NONE })
        val switch = bareSwitch(recorder)

        assertFalse("a haircut the asset cannot draw is not a change", switch.apply(Appearance(HairStyle.BOB_CUT)))
        repeat(120) { switch.apply(Appearance(HairStyle.BOB_CUT)) }

        assertEquals("a refused style must not be retried every frame", 1, recorder.attempts)
        assertEquals(0, switch.transitions)
        assertEquals(0, switch.hairWrites)
        assertTrue("the refusal is named for the readout", switch.refused.any { it.startsWith("hair=") })
    }

    @Test
    fun aRefusedPartDoesNotStopTheOthers() {
        val recorder = Recorder(acceptsApparel = { it == ApparelSet.NONE })
        val switch = bareSwitch(recorder)

        assertTrue(
            "the hair still lands when the garment is refused",
            switch.apply(Appearance(HairStyle.SHORT_CROP, HairColor.AUBURN, ApparelSet.COMPRESSION_SET))
        )
        assertEquals(1, switch.hairWrites)
        assertEquals(0, switch.apparelWrites)
        assertEquals("one part moved, so the frame is one transition", 1, switch.transitions)
    }

    @Test
    fun aToggleOutAndBackIsTwoTransitionsAndTheFramesBetweenCostNothing() {
        val switch = AppearanceSwitch(Recorder())
        val bare = Appearance.DEFAULT.withApparel(ApparelSet.NONE)

        assertTrue("taking the default garment off is a change", switch.apply(bare))
        repeat(60) { switch.apply(bare) }
        assertTrue(switch.apply(Appearance.DEFAULT))
        repeat(60) { switch.apply(Appearance.DEFAULT) }

        assertEquals(2, switch.transitions)
        assertEquals("off writes once, on writes once", 2, switch.apparelWrites)
    }
}
