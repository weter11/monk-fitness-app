package com.monkfitness.app.arch

import com.monkfitness.app.character.CharacterPreset
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The character renderer is a consumer of the motion engine, never a dependency of it. Keeping the
 * boundary structural means Filament can be removed — or the presenter replaced — without touching
 * a pose, a solver or a validator.
 */
class CharacterBoundaryTest {

    private val engineRoots = listOf(
        File("src/main/java/com/monkfitness/app/animation"),
        File("src/main/java/com/monkfitness/app/poses")
    )

    private val characterRoot = File("src/main/java/com/monkfitness/app/character")

    /**
     * The other half of the dependency rule: the presenter consumes the frame the engine published.
     * A second solver here would share root authority with the engine, and editing a carrier after
     * the pipeline returned it would publish a reading nobody validated.
     */
    @Test
    fun theCharacterPresenterNeverDrivesAnEngineStageOrEditsAPose() {
        val forbidden = listOf(
            "ConstraintSolver" to "constraint solving owns the root; a second caller splits it",
            "IkStage" to "IK is an engine stage, not a presenter concern",
            "SkeletonPoseFinalizer" to "finalization publishes the frame; the presenter must not republish it",
            "bakeIkLimb" to "limb authoring belongs to the pose, not the presenter",
            ".setJoint(" to "the presenter builds a carrier through its constructor, never edits one",
            ".setJointRotation(" to "the presenter builds a carrier through its constructor, never edits one",
            ".copyFrom(" to "copying one pose over another is pose mutation"
        )
        val offenders = characterRoot.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .flatMap { file ->
                file.readLines().withIndex().flatMap { (index, line) ->
                    val trimmed = line.trimStart()
                    if (trimmed.startsWith("//") || trimmed.startsWith("*") || trimmed.startsWith("/*")) {
                        return@flatMap emptyList()
                    }
                    val hit = forbidden.firstOrNull { (token, _) -> line.contains(token) }
                    if (hit == null) emptyList()
                    else listOf("${file.name}:${index + 1}: ${line.trim()} — ${hit.second}")
                }
            }
            .toList()

        assertTrue(
            "character/ must consume the engine's frame, not drive or edit it:\n" + offenders.joinToString("\n"),
            offenders.isEmpty()
        )
    }

    @Test
    fun theMotionEngineDoesNotReferenceFilamentOrTheCharacterPresenter() {
        val forbidden = listOf("filament", "com.monkfitness.app.character")
        val offenders = engineRoots
            .flatMap { root -> root.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() }
            .flatMap { file ->
                file.readLines().withIndex().flatMap { (index, line) ->
                    val hit = forbidden.firstOrNull { line.contains(it, ignoreCase = true) }
                    if (hit == null) emptyList() else listOf("${file.path}:${index + 1}: ${line.trim()}")
                }
            }

        assertTrue(
            "the motion engine must not depend on the renderer:\n" + offenders.joinToString("\n"),
            offenders.isEmpty()
        )
    }

    @Test
    fun theCharacterAssetsLiveInTheAppModuleTheEngineShippedWith() {
        // Bound to the runtime's own paths: the guard follows a cutover instead of duplicating them.
        for (preset in CharacterPreset.entries) {
            val path = "src/main/assets/${preset.bodyAssetPath}"
            val asset = File(path)
            assertTrue("the runtime must ship the body it names for ${preset.id}: $path", asset.isFile)
            assertTrue("a compressed GLB cannot be memory-mapped by gltfio", asset.length() > 1_000_000)
            val appearance = File("src/main/assets/${preset.appearanceAssetPath}")
            assertTrue(
                "the runtime must ship the wardrobe it names for ${preset.id}: ${preset.appearanceAssetPath}",
                appearance.isFile
            )
        }
    }

    /**
     * The authored layer's renderer is addressed by section key and index. A muscle identity, a side
     * or a solve verdict reaching it would put a decision the presenter owns inside the draw call.
     */
    @Test
    fun theAuthoredLayerRendererReadsNoMuscleIdentityAndNoSolveVerdict() {
        val stage = File(characterRoot, "MuscleLayerStage.kt")
        val allowed = setOf("AnatomyFrame")
        val offendingImports = stage.readLines()
            .map { it.trim() }
            .filter { it.startsWith("import com.monkfitness.app.anatomy.") }
            .filter { it.removePrefix("import com.monkfitness.app.anatomy.") !in allowed }
        assertTrue(
            "MuscleLayerStage.kt must not import a muscle identity, a side or a path status: $offendingImports",
            offendingImports.isEmpty()
        )

        val forbidden = listOf("MuscleInstanceId", "MuscleHeadId", "MuscleSide", "PathStatus", "PathReason", "SearchOutcome")
        val offenders = stage.readLines().withIndex().flatMap { (index, line) ->
            val trimmed = line.trimStart()
            if (trimmed.startsWith("//") || trimmed.startsWith("*") || trimmed.startsWith("/*")) {
                return@flatMap emptyList()
            }
            val hit = forbidden.firstOrNull { line.contains(it) }
            if (hit == null) emptyList() else listOf("${stage.name}:${index + 1}: ${line.trim()} names $hit")
        }
        assertTrue(offenders.joinToString("\n"), offenders.isEmpty())
    }

    /**
     * The locations are a backdrop, not a second skin. The crash boundary measured on the Adreno 735 is
     * the number of live skinned renderables, so a location adds rigid parts only — and it is written
     * on a selection, never from a frame, because a per-frame entry point is how a backdrop starts
     * costing the frame it was supposed to sit behind.
     */
    @Test
    fun theEnvironmentStageAddsNoSkinnedRenderableAndNoPerFrameEntryPoint() {
        val stage = File(characterRoot, "EnvironmentStage.kt")
        val forbidden = mapOf(
            "skinning(" to "a location is rigid geometry; the skinned budget must not move",
            "SkinningBuffer" to "a location has no palette",
            "MorphTargetBuffer" to "a location has no morph targets",
            "setMorphWeights" to "a location has no morph targets",
            "setBonesAsMatrices" to "a location has no bones",
            "fun render(" to "the stage is written on selection, never per frame",
            "fun update(" to "the stage is written on selection, never per frame"
        )
        val offenders = stage.readLines().withIndex().flatMap { (index, line) ->
            val trimmed = line.trimStart()
            if (trimmed.startsWith("//") || trimmed.startsWith("*") || trimmed.startsWith("/*")) {
                return@flatMap emptyList()
            }
            val hit = forbidden.entries.firstOrNull { line.contains(it.key) }
            if (hit == null) emptyList()
            else listOf("${stage.name}:${index + 1}: names ${hit.key} — ${hit.value}")
        }
        assertTrue(offenders.joinToString("\n"), offenders.isEmpty())
    }
}
