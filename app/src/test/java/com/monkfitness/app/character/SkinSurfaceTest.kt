package com.monkfitness.app.character

import com.monkfitness.app.anatomy.MuscleLayer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The body's own surface follows the layer switchboard: opaque while nothing draws through it, X-ray
 * while either muscle layer does, and a frame that does not change the mode writes nothing.
 */
class SkinSurfaceTest {

    /** Records what reached the surface; [accepts] lets a test model a surface that refuses X-ray. */
    private class Recorder(private val accepts: (SkinMode) -> Boolean = { true }) : SkinSurfaceTarget {
        val applied = ArrayList<SkinMode>()
        var attempts = 0
            private set

        override fun apply(mode: SkinMode): Boolean {
            attempts++
            if (!accepts(mode)) return false
            applied += mode
            return true
        }
    }

    @Test
    fun aBodyWithNothingDrawnThroughItStaysOpaque() {
        assertEquals(SkinMode.OPAQUE, MuscleSelection().skinMode())
        assertEquals(
            "the meshes view is off, so a selected layer draws nothing",
            SkinMode.OPAQUE,
            MuscleSelection(showsMeshes = false, layers = MuscleLayer.entries.toSet()).skinMode()
        )
        assertEquals(
            "no layer under the meshes view is still an opaque body",
            SkinMode.OPAQUE,
            MuscleSelection(showsMeshes = true, layers = emptySet()).skinMode()
        )
    }

    @Test
    fun eitherMuscleLayerTurnsTheBodyTranslucent() {
        assertEquals(
            SkinMode.XRAY,
            MuscleSelection(showsMeshes = true, layers = setOf(MuscleLayer.SUPERFICIAL)).skinMode()
        )
        assertEquals(
            SkinMode.XRAY,
            MuscleSelection(showsMeshes = true, layers = setOf(MuscleLayer.DEEP)).skinMode()
        )
        assertEquals(
            SkinMode.XRAY,
            MuscleSelection(showsMeshes = true, layers = MuscleLayer.entries.toSet()).skinMode()
        )
    }

    @Test
    fun theDiagnosticTubeViewGetsTheSameXray() {
        assertEquals(
            SkinMode.XRAY,
            MuscleSelection(showsTubes = true, showsMeshes = false, layers = setOf(MuscleLayer.SUPERFICIAL)).skinMode()
        )
    }

    @Test
    fun theFirstFrameAppliesNothingItAlreadyDraws() {
        val recorder = Recorder()
        val switch = SkinSurfaceSwitch(recorder)

        assertFalse("the body starts opaque, so the first opaque frame is not a transition", switch.apply(SkinMode.OPAQUE))
        assertEquals(0, switch.transitions)
        assertTrue(recorder.applied.isEmpty())
    }

    @Test
    fun aSteadyFrameWritesNoMaterial() {
        val recorder = Recorder()
        val switch = SkinSurfaceSwitch(recorder)
        switch.apply(SkinMode.XRAY)

        repeat(120) { assertFalse("frame $it re-applied the mode it already drew", switch.apply(SkinMode.XRAY)) }

        assertEquals("one transition for 120 frames", 1, switch.transitions)
        assertEquals(listOf(SkinMode.XRAY), recorder.applied)
    }

    @Test
    fun aToggleCostsOneWriteAndTheFramesAfterItCostNone() {
        val recorder = Recorder()
        val switch = SkinSurfaceSwitch(recorder)

        assertTrue(switch.apply(SkinMode.XRAY))
        repeat(60) { switch.apply(SkinMode.XRAY) }
        assertTrue(switch.apply(SkinMode.OPAQUE))
        repeat(60) { switch.apply(SkinMode.OPAQUE) }

        assertEquals(listOf(SkinMode.XRAY, SkinMode.OPAQUE), recorder.applied)
        assertEquals(2, switch.transitions)
    }

    @Test
    fun aRefusedXrayLeavesTheBodyOpaqueAndIsAskedForOnce() {
        val recorder = Recorder(accepts = { it == SkinMode.OPAQUE })
        val switch = SkinSurfaceSwitch(recorder)

        repeat(120) { assertFalse(switch.apply(SkinMode.XRAY)) }

        assertEquals(SkinMode.OPAQUE, switch.mode)
        assertEquals("a refused mode must not be retried every frame", 1, recorder.attempts)
        assertEquals(0, switch.transitions)
        assertTrue(recorder.applied.isEmpty())
    }

    @Test
    fun theSwitchboardDrivesTheSurfaceWithTheTogglesAReviewerPresses() {
        val controller = CharacterLayerController()
        val recorder = Recorder()
        val switch = SkinSurfaceSwitch(recorder)

        switch.apply(controller.selection.skinMode())
        assertTrue(recorder.applied.isEmpty())

        controller.toggleMeshes(true)
        switch.apply(controller.selection.skinMode())
        assertEquals(listOf(SkinMode.XRAY), recorder.applied)

        controller.toggleLayer(CharacterLayerId.DEEP_MUSCLE)
        switch.apply(controller.selection.skinMode())
        assertEquals("one layer left is still an X-ray", listOf(SkinMode.XRAY), recorder.applied)

        controller.toggleLayer(CharacterLayerId.SUPERFICIAL_MUSCLE)
        switch.apply(controller.selection.skinMode())
        assertEquals(
            "the last layer out restores the opaque body",
            listOf(SkinMode.XRAY, SkinMode.OPAQUE),
            recorder.applied
        )
        assertEquals(2, switch.transitions)
    }
}
