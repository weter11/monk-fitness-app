package com.monkfitness.app.character

/**
 * The look a session starts in, and the rule that keeps a haircut on the body it was cut for.
 *
 * The empty look is an inspection state, not a first impression: a bare head, no garment and the
 * asset's own flat tone read on a phone as an untextured grey mannequin, so a session starts dressed.
 * Every `NONE` / `NATIVE` value stays one tap away in the viewport's control strip, because dressing
 * the figure must not cost the ability to look at the asset underneath it.
 *
 * Nothing here touches a stage: the look is a value, and the constants exist so the default is one
 * answer in one place rather than three call sites that can drift apart.
 */
object AppearanceDefaults {

    /** A dark brown reads as hair at arm's length on both skins, and every preset asset draws it. */
    val HAIR_COLOR: HairColor = HairColor.BRUNETTE

    /**
     * Mid-band, so both the base colour and the roughness read without a light rig's help: the
     * near-white and the near-black presets both lose their shading on a small preview.
     */
    val SKIN_TONE: SkinTone = SkinTone.OLIVE

    val APPAREL: ApparelSet = ApparelSet.COMPRESSION_SET

    /**
     * The haircut cut for [preset]: a short crop on the male skin, a high ponytail on the female one,
     * and none at all on the monk — his head is shaved, and a scalp texel is what proves it.
     */
    fun hairFor(preset: CharacterPreset): HairStyle = when (preset) {
        CharacterPreset.MALE_ATHLETIC -> HairStyle.SHORT_CROP
        CharacterPreset.FEMALE_ATHLETIC -> HairStyle.HIGH_PONYTAIL
        CharacterPreset.MONK -> HairStyle.NONE
    }

    /** The garment set cut for [preset]: sportswear on the athletes, the training robe on the monk. */
    fun apparelFor(preset: CharacterPreset): ApparelSet = when (preset) {
        CharacterPreset.MONK -> ApparelSet.SHAOLIN_ROBE
        else -> APPAREL
    }

    /**
     * The skin tone [preset] starts on. The monk's body ships with its own baked skin maps, so
     * `NATIVE` is the only tone that draws them — a flat preset colour would paint over the texture.
     */
    fun toneFor(preset: CharacterPreset): SkinTone = when (preset) {
        CharacterPreset.MONK -> SkinTone.NATIVE
        else -> SKIN_TONE
    }

    /** The complete look [preset] wears when nothing has been chosen: hair, tone and clothing. */
    fun forPreset(preset: CharacterPreset): Appearance =
        Appearance(hairFor(preset), HAIR_COLOR, apparelFor(preset), toneFor(preset))

    /** The garment sets [preset]'s asset is cut for: a mesh authored against one body is not another's. */
    fun garmentsFor(preset: CharacterPreset): Set<ApparelSet> =
        if (preset.ownLook) setOf(apparelFor(preset))
        else ApparelSet.entries.toSet() - apparelFor(CharacterPreset.MONK)

    /** The tones [preset]'s skin can take; a body whose skin maps are the surface has only NATIVE. */
    fun tonesFor(preset: CharacterPreset): Set<SkinTone> =
        if (preset.ownLook) setOf(SkinTone.NATIVE) else SkinTone.entries.toSet() - SkinTone.NATIVE

    /**
     * The look a body switch produces: the new body's own haircut unless the user picked one, and
     * every axis the new body can draw left exactly as the user chose it. An axis it cannot draw —
     * an athlete's compression set on the monk, or the robe on an athlete — falls back to the target's
     * own default, because the alternative is a garment the stage refuses and a body left undressed.
     */
    fun afterPresetChange(current: Appearance, preset: CharacterPreset, hairChosen: Boolean): Appearance {
        val hair = if (hairChosen) current.hairStyle else hairFor(preset)
        val apparel = if (current.apparel in garmentsFor(preset)) current.apparel else apparelFor(preset)
        val tone = if (current.skinTone in tonesFor(preset)) current.skinTone else toneFor(preset)
        return Appearance(hair, current.hairColor, apparel, tone)
    }
}
