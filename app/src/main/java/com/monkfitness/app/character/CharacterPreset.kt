package com.monkfitness.app.character

import com.monkfitness.app.anatomy.MuscleLayer
import com.monkfitness.app.animation.SkeletonDefinition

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
    val appearanceAssetPath: String,
    /**
     * Swing-twist helper bones the asset carries after its 52 shared rig joints.
     *
     * Stage 2.3 ships the same four (upper-arm and forearm twists per side) on every preset, so
     * the retargeter can route shoulder and wrist axial twist without candy-wrapper collapse.
     */
    val twistBones: Int = 4,
    /**
     * Bones the asset carries after its 52 rig joints and twist helpers that only cloth is skinned to.
     *
     * They ride the same skin as the body so the wardrobe shares one palette upload; a body that
     * declares none is a body whose garment cannot swing.
     */
    val clothBones: Int = 0,
    /**
     * Whether the asset also carries the stationary floor root the ground quad rides.
     *
     * The floor is a primitive of the body's own skinned renderable, and the root is outside the
     * pelvis subtree so a squat cannot move it: one more entity beside the figure is what faults this
     * driver's render pass, while one more primitive costs a draw range.
     */
    val groundAnchored: Boolean = false,
    /**
     * Whether this preset is a whole look rather than a body: its own garment family and its baked
     * skin. The athlete garments are cut for the athlete assets and the monk's skin maps are the
     * surface itself, so a body switch may only carry over what the target can actually draw.
     */
    val ownLook: Boolean = false,
    /**
     * The bind stance this preset's rig was authored in. Poses stay on the engine's shared
     * definition; only a body whose mesh moved a pivot states its own.
     */
    val bindDefinition: SkeletonDefinition = SkeletonDefinition.DEFAULT_ADULT,
    /**
     * Abduction of the arms in this preset's mesh bind, degrees from straight down: the monk's mesh
     * binds in its nodes' 41.1247° A-pose, the athletic meshes bind arms-down under A-pose nodes.
     */
    val meshArmAbductionDegrees: Float = 41.1247f
) {
    MALE_ATHLETIC(
        id = "male_athletic",
        label = "male",
        bodyAssetPath = "characters/humanoid_athletic.glb",
        superficialAssetPath = "characters/muscles_sup.glb",
        deepAssetPath = "characters/muscles_deep.glb",
        appearanceAssetPath = "characters/appearance_athletic.glb",
        // Binds in the 41.1247° A-pose like the female asset and the monk; the preset's bind
        // definition must state it so poses authored from it rest at the mesh's own stance.
        bindDefinition = SkeletonDefinition.MALE_ATHLETIC,
        // The mesh binds arms-down under A-pose nodes (see meshArmAbductionDegrees).
        meshArmAbductionDegrees = 0f
    ),
    FEMALE_ATHLETIC(
        id = "female_athletic",
        label = "female",
        bodyAssetPath = "characters/humanoid_female_athletic.glb",
        superficialAssetPath = "characters/muscles_sup_female.glb",
        deepAssetPath = "characters/muscles_deep_female.glb",
        appearanceAssetPath = "characters/appearance_female_athletic.glb",
        // Her humeral heads sit 21 mm inboard of the male's, so the bind and every muscle path have to
        // be solved on her own frame rather than on the shared adult one.
        bindDefinition = SkeletonDefinition.FEMALE,
        meshArmAbductionDegrees = 0f
    ),

    /**
     * The Shaolin monk: the athletic male surface the muscle atlas is calibrated against, dressed in
     * a loose linen tunic, trousers and sash, with ten cloth bones after the rig's fifty-two so the
     * hem and the sash ends can be sprung.
     */
    MONK(
        id = "monk",
        label = "monk",
        bodyAssetPath = "characters/humanoid_monk.glb",
        // Its own pair: the sections are clamped to the skin they are drawn on, and this body binds
        // its arms in MPFB's A-pose where the athletic one hangs them.
        superficialAssetPath = "characters/muscles_sup_monk.glb",
        deepAssetPath = "characters/muscles_deep_monk.glb",
        appearanceAssetPath = "characters/appearance_monk.glb",
        clothBones = 10,
        groundAnchored = true,
        ownLook = true,
        bindDefinition = SkeletonDefinition.MONK,
        meshArmAbductionDegrees = 41.1247f
    );

    /** Every joint the asset carries: the 52 the pose drives, twist helpers, cloth and floor roots. */
    val jointCount: Int get() = BASE_JOINTS + appendedBones

    /** Bones past the shared rig: twist helpers, the cloth chains, then the floor root when present. */
    val appendedBones: Int get() = twistBones + clothBones + if (groundAnchored) 1 else 0

    /** The GLB that skins [layer] for this preset: each partition is exported under the 255-bone limit. */
    fun muscleAssetPath(layer: MuscleLayer): String = when (layer) {
        MuscleLayer.SUPERFICIAL -> superficialAssetPath
        MuscleLayer.DEEP -> deepAssetPath
    }

    companion object {
        /** The rig every preset shares; a preset's [jointCount] adds its own cloth bones to it. */
        const val BASE_JOINTS = 52

        val DEFAULT: CharacterPreset = MALE_ATHLETIC

        fun byId(id: String): CharacterPreset = entries.firstOrNull { it.id == id } ?: DEFAULT
    }
}
