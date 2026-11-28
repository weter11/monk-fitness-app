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
        val selection = MuscleHighlightSelection(object : MuscleHighlightTarget {
            override fun setHighlight(section: Int, on: Boolean) {
                writes++
            }
        })

        selection.select(1)
        assertEquals("the first selection writes one section", 1, writes)
        selection.select(1)
        assertEquals("re-selecting it writes nothing", 1, writes)
        selection.select(2)
        assertEquals("a move writes the section that lost and the one that won", 3, writes)
        selection.select(MuscleSectionState.NO_SECTION)
        assertEquals("clearing writes the last section only", 4, writes)
    }
}
