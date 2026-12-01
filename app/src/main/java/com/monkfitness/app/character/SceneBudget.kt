package com.monkfitness.app.character

/**
 * How many skinned renderables a frame draws, derived from what the scene decides rather than from a
 * table.
 *
 * The number is a hardware constraint: the target handset's render pass faults once too many skinned
 * renderables share it, so a new visual part is a primitive on an existing buffer, never another
 * entity. The room is rigid geometry and is not counted; it ships out of the scene.
 */
object SceneBudget {

    /** The gltfio body; every preset loads exactly one. */
    const val BODY = 1

    /** The appearance asset's eye pair, drawn by every preset. */
    const val EYES = 1

    /** The most the driver's render pass takes before it faults, in normal mode. */
    const val NORMAL_CEILING = 6

    /** The same ceiling in `skin=xray`, where the garment leaves the scene entirely. */
    const val XRAY_CEILING = 5

    /**
     * The skinned renderables [look] draws on [mode], with [partitions] muscle assets loaded.
     *
     * The garment is asked through [apparelDraw] rather than by mode, so the x-ray drop is the
     * wardrobe's own decision and cannot drift from what the stage actually adds to the scene.
     */
    fun active(partitions: Int, look: Appearance, mode: SkinMode): Int {
        var live = BODY + partitions + EYES
        if (look.hairStyle.meshName != null) live++
        if (apparelDraw(look.apparel, mode) == ApparelDraw.OPAQUE) live++
        return live
    }

    /** The ceiling [mode] is held to; a count above it is the fault the ceiling exists to catch. */
    fun ceiling(mode: SkinMode): Int = if (mode == SkinMode.XRAY) XRAY_CEILING else NORMAL_CEILING
}
