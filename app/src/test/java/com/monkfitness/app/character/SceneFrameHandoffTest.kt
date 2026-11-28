package com.monkfitness.app.character

import com.monkfitness.app.anatomy.AnatomyDefinition
import com.monkfitness.app.anatomy.AnatomyDefinitionLoader
import com.monkfitness.app.anatomy.AnatomyFrame
import com.monkfitness.app.anatomy.AnatomySolver
import com.monkfitness.app.anatomy.MuscleInstanceId
import com.monkfitness.app.anatomy.MuscleLayer
import com.monkfitness.app.anatomy.MuscleSide
import com.monkfitness.app.animation.SkeletonDefinition
import com.monkfitness.app.animation.SkeletonPose
import com.monkfitness.app.animation.Vector3
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The frame-to-renderer handoff: the scene carries the solved frame itself, not a copy of it, and the
 * geometry is rebuilt on a selection change and only then.
 */
class SceneFrameHandoffTest {

    private val definition: AnatomyDefinition = AnatomyDefinitionLoader.load(File(ASSET).readText())
    private val skeleton = SkeletonDefinition.DEFAULT_ADULT
    private val unitsPerMetre = X1Bind.unitsPerMetre(skeleton).toDouble()
    private val mesh = ProceduralMuscleMesh(definition, unitsPerMetre)

    private fun bindPose(shiftX: Float = 0f): SkeletonPose {
        val pose = SkeletonPose()
        for ((joint, v) in X1Bind.bindJoints(skeleton)) pose.setJoint(joint, Vector3(v.x + shiftX, v.y, v.z))
        return pose
    }

    private fun solver(): AnatomySolver =
        AnatomySolver(definition, skeleton, unitsPerMetre, bindPose())

    private fun sceneFrame(): CharacterSceneFrame = CharacterSceneFrame(
        anatomy = AnatomyFrame.of(definition),
        morph = MorphWeightSet(5),
        geometry = mesh.slot(),
        selection = MuscleSelection(showsTubes = true)
    )

    @Test
    fun theSceneCarriesTheFrameTheSolverWroteRatherThanACopy() {
        val scene = sceneFrame()
        val solved = solver().solve(bindPose(), scene.anatomy)
        assertSame("the renderer must read the solved carrier, not a snapshot", scene.anatomy, solved)
        assertEquals("the carrier keeps the definition's head slots", definition.headCount, solved.headCount)
        assertTrue("a solved frame is a frame of results", (0 until solved.headCount).any { solved.pointCounts[it] > 0 })
    }

    @Test
    fun everyCarrierTheSceneHoldsIsTheInstanceThatWasHandedIn() {
        val anatomy = AnatomyFrame.of(definition)
        val morph = MorphWeightSet(5)
        val slot = mesh.slot()
        val scene = CharacterSceneFrame(anatomy, SkinPalette.DEFAULT, morph, slot)
        assertSame(anatomy, scene.anatomy)
        assertSame(morph, scene.morph)
        assertSame(slot, scene.geometry)
        assertSame(SkinPalette.DEFAULT, scene.skin)
        assertEquals("nothing has been built for a selection yet", -1, scene.builtRevision)
    }

    @Test
    fun aFrameRebuildsOnlyWhenTheSelectionRevisionMoved() {
        val controller = CharacterLayerController()
        val scene = CharacterSceneFrame(AnatomyFrame.of(definition), morph = MorphWeightSet(0), geometry = mesh.slot())
        assertTrue(scene.needsRebuild(controller.revision))

        scene.markBuilt(controller.revision)
        assertFalse("a moving pose alone must not force a rebuild", scene.needsRebuild(controller.revision))

        controller.toggleTubes(true)
        assertTrue(scene.needsRebuild(controller.revision))
        scene.markBuilt(controller.revision)
        assertFalse(scene.needsRebuild(controller.revision))
    }

    @Test
    fun theGeometryFollowsTheSolvedPoseThroughTheSameSlot() {
        val scene = sceneFrame()
        val solver = solver()
        val slot = scene.geometry

        solver.solve(bindPose(), scene.anatomy)
        assertEquals(mesh.triangleCapacity, mesh.write(scene.anatomy, slot, scene.selection))
        val bindPositions = slot.positions.copyOf(slot.vertexCount * 3)

        // The whole figure translated: same tessellation, different geometry. A slot still holding the
        // bind vertices would be indistinguishable from a working one on counts alone.
        solver.solve(bindPose(shiftX = 0.05f * X1Bind.unitsPerMetre(skeleton)), scene.anatomy)
        assertEquals(mesh.triangleCapacity, mesh.write(scene.anatomy, slot, scene.selection))
        assertEquals(bindPositions.size, slot.vertexCount * 3)
        assertFalse(
            "the slot must carry the new pose, not the previous one",
            bindPositions.contentEquals(slot.positions.copyOf(bindPositions.size))
        )
        assertNotEquals(bindPositions[0], slot.positions[0], 1e-4f)
    }

    @Test
    fun everyInstanceMapsToTheSectionItsOwnPartitionNames() {
        val partition = sceneFrame().partition

        assertEquals(
            "the atlas carries one section per instance, not one per head",
            definition.instanceCount,
            partition.size
        )
        assertEquals("the partition follows the frame's own instance order", AnatomyFrame.of(definition).instances, partition.instances)
        assertEquals("two instances never share a section", partition.size, partition.keys.toSet().size)
        assertEquals(
            "a key is the authored section name",
            partition.instances.map { "${it.muscleId}_${it.side.name}" },
            partition.keys
        )
        for (section in 0 until partition.size) {
            val instance = partition.instance(section)
            assertEquals("section $section carries $instance", section, partition.indexOf(instance))
            assertEquals(definition.muscle(instance.muscleId)?.layer, partition.layer(section))
        }
        assertEquals("an instance the frame does not carry has no section", -1, partition.indexOf(MuscleInstanceId("not_a_muscle", MuscleSide.A)))
        // Each GLB is one partition's export, so it must publish exactly that partition's sections:
        // a section in the wrong asset would be skinned by a palette that does not hold its helpers.
        for (layer in MuscleExportFixture.LAYERS) {
            val keys = (0 until partition.size).filter { partition.layer(it) == layer }
                .map { partition.keys[it] }.toSet()
            assertEquals("the $layer asset must publish exactly its own sections", keys, assetSectionNames(layer))
        }
        assertEquals(
            "the two exports name every instance of the atlas and no others",
            partition.keys.toSet(),
            assetSectionNames(MuscleLayer.SUPERFICIAL) + assetSectionNames(MuscleLayer.DEEP)
        )
    }

    @Test
    fun aSelectionCarriesTheOneInstanceAReviewerPicked() {
        val controller = CharacterLayerController()
        val first = MuscleInstanceId(definition.muscles.first().id, MuscleSide.A)
        val second = MuscleInstanceId(definition.muscles.last().id, MuscleSide.P)

        controller.selectInstance(first)
        assertEquals(first, controller.selection.selected)

        val revision = controller.revision
        controller.selectInstance(first)
        assertEquals("re-picking the same instance is not a change", revision, controller.revision)

        controller.selectInstance(second)
        assertEquals(second, controller.selection.selected)
        controller.selectInstance(null)
        assertNull("null clears the highlight", controller.selection.selected)
    }

    @Test
    fun automaticHighlightingYieldsToInspectionAndComesBack() {
        val controller = CharacterLayerController()
        val partition = MuscleSectionPartition.of(AnatomyFrame.of(definition))
        val exercisePlan = MuscleHighlightPlan(primary = intArrayOf(1, 2), secondary = intArrayOf(3))

        controller.setExerciseHighlight(exercisePlan)
        assertEquals(
            "the exercise's own roles light by default",
            exercisePlan,
            controller.selection.highlightPlan(partition)
        )
        assertEquals(MuscleHighlightMode.EXERCISE, controller.selection.highlightMode)

        val revision = controller.revision
        controller.setExerciseHighlight(exercisePlan)
        assertEquals("re-adopting the same plan is not a change", revision, controller.revision)

        controller.selectInstance(partition.instances[5])
        assertEquals("a pick inspects", MuscleHighlightMode.MANUAL, controller.selection.highlightMode)
        assertEquals(
            "inspection lights the one section it landed on",
            MuscleHighlightPlan.single(5),
            controller.selection.highlightPlan(partition)
        )

        controller.setHighlightMode(MuscleHighlightMode.EXERCISE)
        assertEquals("the exercise's roles return", exercisePlan, controller.selection.highlightPlan(partition))
        assertEquals("and the pick is still recorded for the overlay", partition.instances[5], controller.selection.selected)
    }

    @Test
    fun hidingOneLayerKeepsTheOtherDrawnAndOnlyTheLastOneOutStopsTheView() {
        val controller = CharacterLayerController()
        controller.toggleMeshes(true)

        controller.toggleLayer(CharacterLayerId.SUPERFICIAL_MUSCLE)
        assertTrue("the deep layer still has something to draw", controller.selection.showsMeshes)
        assertTrue(controller.selection.showsAnyLayer)
        assertTrue("the deep layer is still on", MuscleLayer.DEEP in controller.selection.layers)
        assertFalse("the superficial layer is off", MuscleLayer.SUPERFICIAL in controller.selection.layers)

        controller.toggleLayer(CharacterLayerId.DEEP_MUSCLE)
        assertFalse("the last layer out takes the mesh view with it", controller.selection.showsMeshes)
        assertFalse(controller.selection.showsAnyLayer)

        // Turning one back on is a change the renderer must rebuild for.
        controller.toggleMeshes(true)
        val revision = controller.revision
        controller.toggleLayer(CharacterLayerId.DEEP_MUSCLE)
        assertTrue(controller.revision > revision)
        assertTrue(MuscleLayer.DEEP in controller.selection.layers)
    }

    @Test
    fun hidingTheSelectedInstanceDropsItsHighlight() {
        val controller = CharacterLayerController()
        val instance = MuscleInstanceId(definition.muscles.first().id, MuscleSide.P)
        controller.selectInstance(instance)
        controller.setInstanceVisible(instance, false)

        assertNull("a hidden instance cannot stay highlighted", controller.selection.selected)
        assertTrue(instance in controller.selection.hidden)

        controller.setInstanceVisible(instance, true)
        assertNull("showing it again does not restore a highlight nobody asked for", controller.selection.selected)
    }

    @Test
    fun theMorphologyNeverOutgrowsTheAssetsTargets() {
        val heavy = Morphology(bodyFat = 1f, build = 1f)
        val expected = FloatArray(Morphology.TARGETS)
        heavy.writeWeights(expected)

        val three = MorphWeightSet(3)
        assertEquals("an asset with three targets accepts a prefix of the morphology", 3, three.apply(heavy))
        val out = FloatArray(8)
        assertEquals(3, three.copyInto(out))
        assertArrayEquals(expected.copyOf(3), out.copyOf(3), 0f)
        assertEquals("the tail is never written", 0f, out[3], 0f)

        assertEquals(0, MorphWeightSet(0).apply(heavy))
        assertEquals(5, MorphWeightSet(5).apply(heavy))
    }

    private fun assetSectionNames(layer: MuscleLayer): Set<String> {
        val buffer = java.nio.ByteBuffer.wrap(File(MuscleExportFixture.assetPath(layer)).readBytes())
            .order(java.nio.ByteOrder.LITTLE_ENDIAN)
        buffer.int; buffer.int; buffer.int
        val jsonLength = buffer.int
        buffer.int
        val json = String(ByteArray(jsonLength).also { buffer.get(it) }, Charsets.UTF_8)
        val meshes = org.json.JSONObject(json).getJSONArray("meshes")
        return (0 until meshes.length()).map { meshes.getJSONObject(it).getString("name") }.toSet()
    }

    private companion object {
        const val ASSET = "src/main/assets/anatomy/anatomy_v1.json"
    }
}
