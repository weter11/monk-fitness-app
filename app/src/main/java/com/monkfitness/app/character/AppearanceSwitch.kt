package com.monkfitness.app.character

/**
 * Where an [Appearance] lands: the wardrobe stage owns the hair and the garment, the body's material
 * owns the tone. Each method reports whether it actually wrote, so a refused part is not counted as a
 * transition and cannot hide a broken asset behind a moving counter.
 */
internal interface AppearanceTarget {
    fun applyHair(style: HairStyle, color: HairColor): Boolean
    fun applyApparel(set: ApparelSet): Boolean
    fun applySkin(tone: SkinTone): Boolean
}

/**
 * Hands an [Appearance] to the wardrobe only where it differs from what is already drawn.
 *
 * The overlay's chips and sliders fire on every tap or drag event and a rebuilt session re-applies the
 * current appearance, so the guard is what keeps a steady frame free of writes: a change costs the
 * writes of the parts that moved, and every frame after it costs none. A part the target refuses is
 * adopted anyway — the mesh is not there, and re-asking every frame would be a per-frame cost for a
 * static answer — and is reported through [refused] for the readout.
 */
internal class AppearanceSwitch(
    private val target: AppearanceTarget,
    /** The look already drawn when the switch is built; a rebuilt session passes its own look. */
    initial: Appearance = Appearance.DEFAULT
) {

    var appearance: Appearance = initial
        private set

    /** Applies that changed at least one part; a steady frame leaves it still. */
    var transitions: Int = 0
        private set

    /** Hair material or mesh writes; a steady frame leaves it still. */
    var hairWrites: Int = 0
        private set

    var apparelWrites: Int = 0
        private set

    var skinWrites: Int = 0
        private set

    /** The parts the target refused, as `part=value`, so the readout can name them. */
    var refused: List<String> = emptyList()
        private set

    /** Returns true when this call changed the character. */
    fun apply(next: Appearance): Boolean {
        var changed = false
        if (next.hairStyle != appearance.hairStyle || next.hairColor != appearance.hairColor) {
            if (target.applyHair(next.hairStyle, next.hairColor)) {
                hairWrites++
                changed = true
            } else {
                refused = refused + "hair=${next.hairStyle.id}/${next.hairColor.id}"
            }
        }
        if (next.apparel != appearance.apparel) {
            if (target.applyApparel(next.apparel)) {
                apparelWrites++
                changed = true
            } else {
                refused = refused + "apparel=${next.apparel.id}"
            }
        }
        if (next.skinTone != appearance.skinTone) {
            if (target.applySkin(next.skinTone)) {
                skinWrites++
                changed = true
            } else {
                refused = refused + "skin=${next.skinTone.id}"
            }
        }
        appearance = next
        if (changed) transitions++
        return changed
    }
}
