package com.monkfitness.app.ui.character

import com.monkfitness.app.anatomy.AnatomyDefinitionLoader
import com.monkfitness.app.anatomy.AnatomyFrame
import com.monkfitness.app.anatomy.MuscleInstanceId
import com.monkfitness.app.anatomy.MuscleSide
import com.monkfitness.app.animation.AnimationRegistry
import com.monkfitness.app.character.MuscleHighlightPlan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The exercise-to-muscle join: every motion the table names exists, every muscle it names exists, and
 * the plan it resolves addresses sections by identity so no day, phase or program position can change
 * which muscles light.
 */
class ExerciseMuscleMapTest {

    private val definition = AnatomyDefinitionLoader.load(
        File("src/main/assets/anatomy/anatomy_v1.json").readText()
    )

    /** The instances a frame carries, in the solve order the renderer addresses them by. */
    private val instances: List<MuscleInstanceId> = AnatomyFrame.of(definition).instances

    private val atlasIds: Set<String> = definition.muscles.mapTo(HashSet()) { it.id }

    @Test
    fun everyMotionTheTableNamesIsARegisteredAnimation() {
        val unknown = ExerciseMuscleMap.animationIds.filter { AnimationRegistry.get(it) == null }
        assertTrue(
            "the table names motions the registry does not carry: $unknown",
            unknown.isEmpty()
        )
        assertTrue("the table maps some motions", ExerciseMuscleMap.animationIds.isNotEmpty())
    }

    @Test
    fun everyMuscleTheTableNamesIsInTheShippedAtlas() {
        val unknown = ExerciseMuscleMap.muscleIds - atlasIds
        assertTrue("the table names muscles the atlas does not carry: $unknown", unknown.isEmpty())
    }

    @Test
    fun aMotionsMoversAndItsSynergistsAreDisjointAndNonEmpty() {
        for (animationId in ExerciseMuscleMap.animationIds) {
            val roles = ExerciseMuscleMap.rolesFor(animationId)!!
            assertTrue("$animationId names no mover", roles.primary.isNotEmpty())
            assertTrue("$animationId names no synergist", roles.secondary.isNotEmpty())
            val shared = roles.primary.toSet() intersect roles.secondary.toSet()
            assertTrue("$animationId has one muscle in both roles: $shared", shared.isEmpty())
        }
    }

    @Test
    fun thePlanLightsBothSidesOfEveryMuscleTheMotionNames() {
        val roles = ExerciseMuscleMap.rolesFor("pushup_standard")!!
        val plan = ExerciseMuscleMap.planFor("pushup_standard", instances)

        val lit = plan.primary.map { instances[it] }.toSet()
        val expected = instances.indices.filter { instances[it].muscleId in roles.primary }.map { instances[it] }.toSet()
        assertEquals("every mover instance is a mover section", expected, lit)
        assertTrue(
            "a paired muscle lights on both sides",
            lit.any { it.side == MuscleSide.A } && lit.any { it.side == MuscleSide.P }
        )
        assertEquals(
            "no synergist is lit as a mover",
            0,
            plan.primary.count { instances[it].muscleId in roles.secondary }
        )
        assertEquals(
            "no mover is lit as a synergist",
            0,
            plan.secondary.count { instances[it].muscleId in roles.primary }
        )
    }

    @Test
    fun thePlanIsTheSameWhicheverOrderTheFrameCarriesItsSections() {
        // A program position is not an input: the same motion resolves the same muscles out of a frame
        // whose section order differs, which is what a schedule-agnostic mapping has to survive.
        val forward = ExerciseMuscleMap.planFor("pullup_standard", instances)
        val reversed = ExerciseMuscleMap.planFor("pullup_standard", instances.reversed())

        val forwardMovers = forward.primary.map { instances[it] }.toSet()
        val reversedMovers = reversed.primary.map { instances.reversed()[it] }.toSet()
        assertEquals("the same mover instances, addressed from either order", forwardMovers, reversedMovers)
        assertEquals(
            "and the same count",
            forward.primary.size,
            reversed.primary.size
        )
    }

    @Test
    fun aMotionTheTableDoesNotNameLightsNothing() {
        assertEquals(
            "an unmapped motion is a plan with no section, never a guess",
            MuscleHighlightPlan.NONE,
            ExerciseMuscleMap.planFor("no_such_motion", instances)
        )
        assertNotNull(
            "and the instances still resolve, so the caller cannot tell the difference by shape",
            ExerciseMuscleMap.planFor("pushup_standard", instances)
        )
    }
}
