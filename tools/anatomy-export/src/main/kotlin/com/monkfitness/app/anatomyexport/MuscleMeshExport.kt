package com.monkfitness.app.anatomyexport

import com.monkfitness.app.anatomy.AnatomyDefinitionLoader
import com.monkfitness.app.anatomy.MuscleLayer
import com.monkfitness.app.character.HelperBindSet
import com.monkfitness.app.character.MuscleMeshBuild
import java.io.File

/**
 * Writes one skinned GLB per muscle layer — `muscles_sup.glb` and `muscles_deep.glb` — from the same
 * builder the app's tests re-run, so the shipped assets and the check that guards them cannot drift.
 *
 * `--check` regenerates both layers in memory and compares them with the files on disk instead of
 * writing: a stale asset fails the build rather than being silently replaced.
 */
object MuscleMeshExport {

    @JvmStatic
    fun main(args: Array<String>) {
        val root = File(option(args, "--root") ?: "../..")
        val anatomyFile = File(root, option(args, "--anatomy") ?: "app/src/main/assets/anatomy/anatomy_v1.json")
        val rigFile = File(root, option(args, "--rig") ?: "app/src/main/assets/characters/humanoid_athletic.glb")
        val manifestFile = File(root, option(args, "--helpers") ?: "app/src/main/assets/anatomy/helpers_v1.json")
        val check = args.contains("--check")

        val definition = AnatomyDefinitionLoader.load(anatomyFile.readText())
        val atlas = HelperBindSet.read(manifestFile.readText())
        val input = MuscleMeshBuild.Input.of(definition, atlas, rigFile.readBytes())

        var stale = 0
        for (layer in MuscleLayer.entries) {
            val bytes = MuscleMeshBuild.build(input, layer)
            val outFile = File(root, output(args, layer))
            if (check) {
                val existing = if (outFile.isFile) outFile.readBytes() else null
                val same = existing != null && existing.contentEquals(bytes)
                println(
                    "${if (same) "confirmed" else "STALE"} ${outFile.path}: $layer " +
                        "${bytes.size} bytes" + if (existing == null) " (missing)" else ""
                )
                if (!same) stale++
            } else {
                outFile.parentFile?.mkdirs()
                outFile.writeBytes(bytes)
                println("wrote ${outFile.path}: $layer ${bytes.size} bytes")
            }
        }
        require(stale == 0) { "$stale muscle asset(s) do not match the builder; re-run exportMuscles" }
    }

    /** Where a layer's asset lands; the superficial path keeps the `--out` the Stage-3 exporter had. */
    private fun output(args: Array<String>, layer: MuscleLayer): String = when (layer) {
        MuscleLayer.SUPERFICIAL ->
            option(args, "--sup-out") ?: option(args, "--out") ?: "app/src/main/assets/characters/muscles_sup.glb"
        MuscleLayer.DEEP ->
            option(args, "--deep-out") ?: "app/src/main/assets/characters/muscles_deep.glb"
    }

    private fun option(args: Array<String>, name: String): String? {
        val index = args.indexOf(name)
        return if (index >= 0 && index + 1 < args.size) args[index + 1] else null
    }
}
