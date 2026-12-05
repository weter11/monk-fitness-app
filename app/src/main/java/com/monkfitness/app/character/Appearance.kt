package com.monkfitness.app.character

/**
 * A modular haircut. [meshName] is the part of the appearance asset it draws, or null for [NONE].
 *
 * A style is a mesh swap inside one asset, never a second rig: every hair part binds the `Head` joint
 * alone, so a style change cannot move a bone or a pose.
 */
enum class HairStyle(val id: String, val meshName: String?) {
    NONE("none", null),
    SHORT_CROP("short_crop", "Hair_ShortCrop"),
    HIGH_PONYTAIL("high_ponytail", "Hair_HighPonytail"),
    BOB_CUT("bob_cut", "Hair_BobCut")
}

/**
 * A hair colour: the base colour the strands draw in and the sheen lobe that makes light catch them.
 *
 * The sheen is a second specular lobe rather than a brighter base colour, which is what keeps a dark
 * head of hair from reading as a black helmet under a moving light.
 */
enum class HairColor(
    val id: String,
    val red: Float,
    val green: Float,
    val blue: Float,
    val sheenRed: Float,
    val sheenGreen: Float,
    val sheenBlue: Float,
    val roughness: Float,
    val sheenRoughness: Float
) {
    BLONDE("blonde", 0.42f, 0.30f, 0.11f, 0.75f, 0.62f, 0.36f, 0.34f, 0.28f),
    BRUNETTE("brunette", 0.10f, 0.062f, 0.034f, 0.34f, 0.24f, 0.15f, 0.38f, 0.32f),
    BLACK("black", 0.022f, 0.020f, 0.019f, 0.15f, 0.15f, 0.16f, 0.30f, 0.30f),
    AUBURN("auburn", 0.20f, 0.055f, 0.020f, 0.55f, 0.24f, 0.10f, 0.36f, 0.30f)
}

/**
 * A skin tone preset: the body's PBR base colour and the roughness that goes with it.
 *
 * [NATIVE] keeps the asset's own authored tone — the body ships its own colour, and a preset that
 * claimed to be the default would silently repaint it. A deeper tone ships a lower roughness because
 * the same skin reads glossier the darker it is; that difference is what stops the body reading as one
 * uniform plastic shell across the presets.
 */
enum class SkinTone(
    val id: String,
    val red: Float,
    val green: Float,
    val blue: Float,
    val roughness: Float
) {
    NATIVE("native", 0f, 0f, 0f, 0f),
    FAIR("fair", 0.72f, 0.56f, 0.47f, 0.62f),
    TAN("tan", 0.56f, 0.38f, 0.26f, 0.56f),
    OLIVE("olive", 0.42f, 0.30f, 0.19f, 0.55f),
    DEEP("deep", 0.18f, 0.11f, 0.075f, 0.48f);

    /** False for [NATIVE]: the body's own instance draws, and nothing is written. */
    val authored: Boolean get() = this != NATIVE
}

/** A modular garment set; [meshName] is the part of the appearance asset it draws. */
enum class ApparelSet(val id: String, val meshName: String?) {
    NONE("none", null),
    COMPRESSION_SET("compression_set", "Apparel_CompressionSet"),

    /**
     * The monk's training robe: one merged linen mesh holding the sleeveless tunic, the trousers and
     * the waist sash, so the whole outfit is one skinned renderable and one draw of the scene budget.
     */
    SHAOLIN_ROBE("shaolin_robe", "Apparel_ShaolinRobe")
}

/** What a garment draws as this frame, once the muscle layers have had their say. */
enum class ApparelDraw { HIDDEN, OPAQUE }

/**
 * The garment's own answer to the X-ray pass.
 *
 * X-ray is an anatomy view: translucent skin, the muscle layers and the skeleton, and nothing over
 * them. A garment that merely blended would still put a coloured surface between the eye and the
 * layer the mode was opened to inspect, and it would keep one more skinned renderable in the scene,
 * so it leaves the scene entirely — the live renderable count drops by one while the mode is on.
 */
fun apparelDraw(set: ApparelSet, mode: SkinMode): ApparelDraw = when {
    set.meshName == null || mode == SkinMode.XRAY -> ApparelDraw.HIDDEN
    else -> ApparelDraw.OPAQUE
}

/**
 * Everything the wardrobe decides: a haircut, its colour, a garment set and a skin tone.
 *
 * It is a value rather than four setters because a change lands as one guarded apply: the switch reads
 * which of the four moved and writes only those, so dragging a colour chip cannot rewrite the garment.
 */
class Appearance(
    val hairStyle: HairStyle = HairStyle.NONE,
    val hairColor: HairColor = HairColor.BRUNETTE,
    val apparel: ApparelSet = ApparelSet.NONE,
    val skinTone: SkinTone = SkinTone.NATIVE
) {

    /** A stable token for a cache key, distinct for every distinct setting. */
    val id: String = "${hairStyle.id}/${hairColor.id}/${apparel.id}/${skinTone.id}"

    fun withHair(style: HairStyle, color: HairColor = hairColor): Appearance =
        Appearance(style, color, apparel, skinTone)

    fun withApparel(next: ApparelSet): Appearance = Appearance(hairStyle, hairColor, next, skinTone)

    fun withSkin(tone: SkinTone): Appearance = Appearance(hairStyle, hairColor, apparel, tone)

    override fun equals(other: Any?): Boolean =
        other is Appearance && other.hairStyle == hairStyle && other.hairColor == hairColor &&
            other.apparel == apparel && other.skinTone == skinTone

    override fun hashCode(): Int =
        ((hairStyle.hashCode() * 31 + hairColor.hashCode()) * 31 + apparel.hashCode()) * 31 + skinTone.hashCode()

    override fun toString(): String = "Appearance($id)"

    companion object {
        /**
         * The look a session starts in: dressed, preset-matched and complete, so the figure is not an
         * untextured silhouette on first launch. [Appearance] without arguments stays the bare look.
         */
        val DEFAULT: Appearance = AppearanceDefaults.forPreset(CharacterPreset.DEFAULT)
    }
}
