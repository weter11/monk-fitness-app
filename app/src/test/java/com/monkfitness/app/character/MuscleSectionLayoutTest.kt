package com.monkfitness.app.character

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A partition's sections share one vertex buffer and two index buffers — the belly range and its
 * tendon ends — so their slices must tile all three without a gap, and a steady mask or selection
 * must report no change, because the stage only rewrites the streams a change names.
 */
class MuscleSectionLayoutTest {

    @Test
    fun theSlicesTileTheMergedBuffersWithoutAGap() {
        // A head is 206 vertices, 384 belly-index and 24 tendon-index of a two-head section.
        val layout = MuscleSectionLayout.ofCounts(
            listOf(Triple(206, 384, 24), Triple(412, 768, 48), Triple(206, 408, 0))
        )

        assertEquals("three slices", 3, layout.slices.size)
        assertEquals("vertices are concatenated", 824, layout.vertexCount)
        assertEquals("belly indices are concatenated", 1560, layout.bellyIndexCount)
        assertEquals("tendon indices are concatenated", 72, layout.tendonIndexCount)
        var nextVertex = 0
        var nextBelly = 0
        var nextTendon = 0
        for (slice in layout.slices) {
            assertEquals("a slice starts where the last one ended", nextVertex, slice.vertexOffset)
            assertEquals("a belly range starts where the last one ended", nextBelly, slice.bellyIndexOffset)
            assertEquals("a tendon range starts where the last one ended", nextTendon, slice.tendonIndexOffset)
            nextVertex += slice.vertexCount
            nextBelly += slice.bellyIndexCount
            nextTendon += slice.tendonIndexCount
        }
        assertEquals("the last slice ends at the merged count", layout.vertexCount, nextVertex)
        assertEquals("the last belly range ends at the merged count", layout.bellyIndexCount, nextBelly)
        assertEquals("the last tendon range ends at the merged count", layout.tendonIndexCount, nextTendon)
    }

    @Test
    fun aSectionThatIsNotWholeTrianglesIsRefused() {
        val error = runCatching { MuscleSectionLayout.ofCounts(listOf(Triple(206, 382, 24))) }.exceptionOrNull()
        assertTrue("an open triangle run is refused", error is IllegalArgumentException)
    }

    @Test
    fun aSectionWithNoBellyTriangleIsRefused() {
        // The tendon ends are the second primitive; a section that is only tendon has nothing to draw
        // under the belly's material, and its slice would start where no triangle does.
        val error = runCatching { MuscleSectionLayout.ofCounts(listOf(Triple(206, 0, 408))) }.exceptionOrNull()
        assertTrue("a tendon-only section is refused", error is IllegalArgumentException)
    }

    @Test
    fun aSteadyMaskAndSelectionReportNoChange() {
        val state = MuscleSectionState(4)
        state.showAll()

        assertTrue("hiding one section moves the mask", state.show(1, false))
        assertFalse("re-hiding it rewrites nothing", state.show(1, false))
        assertTrue("showing it again moves the mask", state.show(1, true))
        assertFalse("re-showing it rewrites nothing", state.show(1, true))

        assertTrue("selecting a section moves the highlight", state.select(2))
        assertFalse("re-selecting it rewrites nothing", state.select(2))
        assertTrue("clearing the selection moves it", state.select(MuscleSectionState.NO_SECTION))
        assertFalse("clearing it twice rewrites nothing", state.select(MuscleSectionState.NO_SECTION))
    }

    @Test
    fun aSelectionWritesOneSectionPerChange() {
        var writes = 0
        val selection = MuscleHighlightSelection(3, object : MuscleHighlightTarget {
            override fun setHighlight(section: Int, level: MuscleHighlightLevel): Boolean {
                writes++
                return true
            }
        })

        assertEquals("the first selection writes one section", 1, selection.apply(MuscleHighlightPlan.single(1)))
        assertEquals("and it landed", 1, writes)
        assertEquals("re-applying it writes nothing", 0, selection.apply(MuscleHighlightPlan.single(1)))
        assertEquals(
            "a move writes the section that lost and the one that won",
            2,
            selection.apply(MuscleHighlightPlan.single(2))
        )
        assertEquals("clearing writes the last section only", 1, selection.apply(MuscleHighlightPlan.NONE))
        assertEquals("a steady clear writes nothing", 0, selection.apply(MuscleHighlightPlan.NONE))
        assertEquals("the writes are the four moves, not the applies", 4, writes)
    }

    @Test
    fun aPlanLightsMoversAndSynergistsDifferently() {
        val levels = arrayOfNulls<MuscleHighlightLevel>(4)
        val selection = MuscleHighlightSelection(4, object : MuscleHighlightTarget {
            override fun setHighlight(section: Int, level: MuscleHighlightLevel): Boolean {
                levels[section] = level
                return true
            }
        })

        val plan = MuscleHighlightPlan(primary = intArrayOf(0, 2), secondary = intArrayOf(1))
        assertEquals("one write per section the plan names", 3, selection.apply(plan))
        assertEquals(MuscleHighlightLevel.PRIMARY, levels[0])
        assertEquals(MuscleHighlightLevel.SECONDARY, levels[1])
        assertEquals(MuscleHighlightLevel.PRIMARY, levels[2])
        assertEquals("a section the plan omits is left alone", null, levels[3])
        assertEquals("three sections carry a role", 3, selection.highlighted)

        assertEquals("a steady frame re-applies nothing", 0, selection.apply(plan))
        assertEquals(
            "moving a mover to synergist is one write",
            1,
            selection.apply(MuscleHighlightPlan(primary = intArrayOf(2), secondary = intArrayOf(0, 1)))
        )
        assertEquals(MuscleHighlightLevel.SECONDARY, levels[0])
        assertEquals("still three lit, only the roles moved", 3, selection.highlighted)
    }
}
