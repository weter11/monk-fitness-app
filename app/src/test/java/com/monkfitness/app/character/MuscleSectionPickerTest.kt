package com.monkfitness.app.character

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Tap picking over one partition's merged sections: the nearest drawn section wins, a hidden one is
 * not there to hit, and the answer follows the pose because the ray is resolved against skinned
 * vertices rather than against the bind pose.
 */
class MuscleSectionPickerTest {

    /** Two quads, one metre apart along the ray, as one partition laid out back to back. */
    private val layout = MuscleSectionLayout.ofCounts(listOf(Triple(4, 6, 0), Triple(4, 6, 0)))

    private fun quad(z: Float, halfSize: Float = 1f): FloatArray = FloatArray(12).also { positions ->
        val corners = listOf(-halfSize to -halfSize, halfSize to -halfSize, halfSize to halfSize, -halfSize to halfSize)
        for ((corner, point) in corners.withIndex()) {
            val base = corner * 3
            positions[base] = point.first
            positions[base + 1] = point.second
            positions[base + 2] = z
        }
    }

    /** Two quads as one buffer, both triangles of each: a pick counts both faces. */
    private val bellyIndices = intArrayOf(0, 1, 2, 0, 2, 3, 4, 5, 6, 4, 6, 7)

    private fun picker(nearZ: Float = 0f, farZ: Float = -1f): MuscleSectionPicker = MuscleSectionPicker(
        positions = quad(nearZ) + quad(farZ),
        joints = IntArray(8 * 4),
        weights = FloatArray(8 * 4) { entry -> if (entry % 4 == 0) 1f else 0f },
        bellyIndices = bellyIndices,
        tendonIndices = IntArray(0),
        slices = layout.slices
    )

    private val identity = FloatArray(16).also { matrix ->
        matrix[0] = 1f
        matrix[5] = 1f
        matrix[10] = 1f
        matrix[15] = 1f
    }

    private fun rayDown(z: Float, x: Float = 0f, y: Float = 0f): PickRay = PickRay(x, y, z, 0f, 0f, -1f)

    @Test
    fun theNearestSectionAlongTheRayWins() {
        val hit = picker().pick(rayDown(2f), identity) { true }!!
        assertEquals("the near quad is the first surface", 0, hit.section)
        assertEquals("it stands two metres along the ray", 2f, hit.distance, 1e-4f)
    }

    @Test
    fun aHiddenSectionIsNotThereToHit() {
        val skipped = picker().pick(rayDown(2f), identity) { section -> section != 0 }!!
        assertEquals("the far quad answers once the near one is hidden", 1, skipped.section)
        assertEquals("and it stands three metres along the ray", 3f, skipped.distance, 1e-4f)
    }

    @Test
    fun aRayThatMissesEveryDrawnSectionPicksNothing() {
        val picker = picker()
        assertNull("a ray beside both quads hits nothing", picker.pick(rayDown(2f, x = 5f), identity) { true })
        assertNull("a layer with no drawn section answers nothing", picker.pick(rayDown(2f), identity) { false })
        assertNull(
            "a ray pointing away from both quads hits nothing",
            picker.pick(PickRay(0f, 0f, 2f, 0f, 0f, 1f), identity) { true }
        )
    }

    @Test
    fun thePickFollowsTheSkinRatherThanTheBindPose() {
        // The bone lifts both quads three metres. A pick against the bind pose would still answer 5.
        val lifted = identity.copyOf().also { matrix -> matrix[14] = 3f }
        val hit = picker().pick(rayDown(5f), lifted) { true }!!
        assertEquals("the skinned near quad is where the pose put it", 2f, hit.distance, 1e-4f)
        assertEquals("and it is still the same section", 0, hit.section)
    }
}
