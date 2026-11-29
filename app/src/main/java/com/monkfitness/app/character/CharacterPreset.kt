package com.monkfitness.app.character

import com.monkfitness.app.anatomy.MuscleLayer

/**
 * A body archetype: the skin asset the camera sees and the muscle layers sculpted to sit inside it.
 *
 * Every preset rides the same 34-joint rig and the same helper binds, so switching one is a load of
 * a different asset pair — never a re-bind of the skeleton, a second set of poses or a second
 * animation. A preset's muscle asset is exported against that preset's own skin, so enclosure is a
 * property of the pair rather than a runtime correction.
 */
enum class CharacterPreset(
    val id: String,
    /** The short label the viewport's body chips draw; the [id] is the token the readout prints. */
    val label: String,
    val bodyAssetPath: String,
    private val superficialAssetPath: String,
    private val deepAssetPath: String,
    /** The eyes, haircuts and garments cut on this preset's own skin. */
    val appearanceAssetPath: String
) {
    MALE_ATHLETIC(
        id = "male_athletic",
        label = "male",
        bodyAssetPath = "characters/humanoid_athletic.glb",
        superficialAssetPath = "characters/muscles_sup.glb",
        deepAssetPath = "characters/muscles_deep.glb",
        appearanceAssetPath = "characters/appearance_athletic.glb"
    ),
    FEMALE_ATHLETIC(
        id = "female_athletic",
        label = "female",
        bodyAssetPath = "characters/humanoid_female_athletic.glb",
        superficialAssetPath = "characters/muscles_sup_female.glb",
        deepAssetPath = "characters/muscles_deep_female.glb",
        appearanceAssetPath = "characters/appearance_female_athletic.glb"
    );

    /** The GLB that skins [layer] for this preset: each partition is exported under the 255-bone limit. */
    fun muscleAssetPath(layer: MuscleLayer): String = when (layer) {
        MuscleLayer.SUPERFICIAL -> superficialAssetPath
        MuscleLayer.DEEP -> deepAssetPath
    }

    companion object {
        val DEFAULT: CharacterPreset = MALE_ATHLETIC

        fun byId(id: String): CharacterPreset = entries.firstOrNull { it.id == id } ?: DEFAULT
    }
}
