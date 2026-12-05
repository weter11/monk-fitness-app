package com.monkfitness.app.anatomyexport

import com.monkfitness.app.anatomy.AnatomyDefinitionLoader
import com.monkfitness.app.anatomy.MuscleLayer
import com.monkfitness.app.character.CharacterPreset
import com.monkfitness.app.character.HelperBindSet
import com.monkfitness.app.character.MuscleMeshBuild
import java.io.File

/**
 * Writes one skinned GLB per muscle layer per body preset — `muscles_sup.glb` and `muscles_deep.glb`
 * for the male athletic skin, `muscles_sup_female.glb` and `muscles_deep_female.glb` for the female
 * one — from the same builder the app's tests re-run, so the shipped assets and the check that guards
 * them cannot drift.
 *
 * Each pair is built against its own preset's body: the sections are clamped to that skin, so a
 * preset's muscle layer is enclosed by construction rather than by a runtime correction.
 *
 * `--check` regenerates every pair in memory and compares it with the file on disk instead of
 * writing: a stale asset fails the build rather than being silently replaced.
 */
object MuscleMeshExport {

    @JvmStatic
    fun main(args: Array<String>) {
        val root = File(option(args, "--root") ?: "../..")
        val anatomyFile = File(root, option(args, "--anatomy") ?: "app/src/main/assets/anatomy/anatomy_v1.json")
        val manifestFile = File(root, option(args, "--helpers") ?: "app/src/main/assets/anatomy/helpers_v1.json")
        val check = args.contains("--check")

        val definition = AnatomyDefinitionLoader.load(anatomyFile.readText())
        val atlas = HelperBindSet.read(manifestFile.readText())

        var stale = 0
        var written = 0
        for (preset in CharacterPreset.entries) {
            val bodyFile = File(root, "app/src/main/assets/${preset.bodyAssetPath}")
            // The paths must be solved on the stance the body binds in: the monk's arms stand 41.1
            // degrees abducted, so solving them on the shared arms-down definition would sculpt every
            // arm section beside the arm it is meant to cover.
            val input = MuscleMeshBuild.Input.of(
                definition, atlas, bodyFile.readBytes(), preset.bindDefinition
            )
            for (layer in MuscleLayer.entries) {
                val bytes = MuscleMeshBuild.build(input, layer)
                val outFile = File(root, "app/src/main/assets/${preset.muscleAssetPath(layer)}")
                if (check) {
                    val existing = if (outFile.isFile) outFile.readBytes() else null
                    val same = existing != null && existing.contentEquals(bytes)
                    println(
                        "${if (same) "confirmed" else "STALE"} ${outFile.path}: ${preset.id} $layer " +
                            "${bytes.size} bytes" + if (existing == null) " (missing)" else ""
                    )
                    if (!same) stale++
                } else {
                    outFile.parentFile?.mkdirs()
                    outFile.writeBytes(bytes)
                    written++
                    println("wrote ${outFile.path}: ${preset.id} $layer ${bytes.size} bytes")
                }
            }
        }
        if (check) {
            require(stale == 0) { "$stale muscle asset(s) do not match the builder; re-run exportMuscles" }
        } else {
            require(written == CharacterPreset.entries.size * MuscleLayer.entries.size) {
                "wrote $written of ${CharacterPreset.entries.size * MuscleLayer.entries.size} muscle assets"
            }
        }
    }

    private fun option(args: Array<String>, name: String): String? {
        val index = args.indexOf(name)
        return if (index >= 0 && index + 1 < args.size) args[index + 1] else null
    }
}
