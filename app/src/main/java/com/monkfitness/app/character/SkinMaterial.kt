package com.monkfitness.app.character

import com.google.android.filament.Engine
import com.google.android.filament.Material
import com.google.android.filament.MaterialInstance
import com.google.android.filament.RenderableManager
import com.google.android.filament.gltfio.MaterialProvider
import com.google.android.filament.gltfio.UbershaderProvider

/**
 * Swaps the skinned body between the asset's own opaque material, a tone's opaque instance and a
 * translucent instance built from the same ubershader permutation.
 *
 * The asset stays opaque and is never modified: X-ray is one instance created here, set on the body's
 * primitive only while a muscle layer draws. A blended instance never writes depth, so the opaque
 * muscle renderables beneath it are already in the frame buffer when the skin covers them — there is
 * nothing to sort against, and no per-frame material write once the mode settles. A tone is a second
 * opaque instance because the shipped one belongs to the asset; the body goes back to it whenever the
 * tone is [SkinTone.NATIVE].
 */
internal class SkinMaterialSurface(
    private val engine: Engine,
    private val renderableManager: RenderableManager,
    private val provider: UbershaderProvider?,
    private val entity: Int,
    /** True when the body ships PBR skin maps that a tone must tint rather than replace. */
    private val textured: Boolean = false
) : SkinSurfaceTarget {

    /** The instance the asset shipped with: the asset owns it, so it is never destroyed here. */
    private var opaque: MaterialInstance? = null
    private var xray: MaterialInstance? = null

    /** The tone's own opaque instance, or null while [SkinTone.NATIVE] draws the shipped one. */
    private var tone: MaterialInstance? = null
    private var toneValue: SkinTone = SkinTone.NATIVE
    private var renderable = 0

    /** What the body's primitive is currently drawing, so a tone never flips the X-ray pass off. */
    private var appliedMode: SkinMode = SkinMode.OPAQUE

    /** Why X-ray could not be built, or null when the surface switches. */
    var refusal: String? = null
        private set

    /** Why a skin tone could not be applied, or null when the tone draws. */
    var toneRefusal: String? = null
        private set

    /** Builds the translucent instance; returns the reason it was refused, or null. */
    fun prepare(): String? {
        renderable = renderableManager.getInstance(entity)
        if (renderable == 0) return refuse("$entity has no renderable")
        val shipped = renderableManager.getMaterialInstanceAt(renderable, 0) ?: return refuse("the body has no material")
        opaque = shipped
        val translucent = try {
            provider?.createMaterialInstance(xrayKey(), IntArray(UV_SETS), LABEL, null)
        } catch (error: Throwable) {
            return refuse("${error.javaClass.simpleName}: ${error.message.orEmpty()}".trim())
        }
        if (translucent == null) return refuse("the provider built no translucent skin instance")
        // A permutation whose shader wants an attribute the body does not carry would draw garbage
        // rather than fail, so the body's own instance is the contract the swap must match.
        val wanted = attributes(translucent)
        val carried = attributes(shipped)
        if (wanted != carried) {
            engine.destroyMaterialInstance(translucent)
            return refuse("translucent skin needs $wanted, the body carries $carried")
        }
        translucent.setParameter("baseColorFactor", SKIN_RED, SKIN_GREEN, SKIN_BLUE, XRAY_ALPHA)
        translucent.setParameter("metallicFactor", METALLIC)
        // Rougher than the opaque skin: the grazing angle carries the silhouette edge, which is what
        // reads as a body rather than a flat tint.
        translucent.setParameter("roughnessFactor", XRAY_ROUGHNESS)
        translucent.setDoubleSided(false)
        translucent.setCullingMode(Material.CullingMode.BACK)
        translucent.setDepthWrite(false)
        translucent.setTransparencyMode(Material.TransparencyMode.TWO_PASSES_ONE_SIDE)
        xray = translucent
        refusal = null
        return null
    }

    override fun apply(mode: SkinMode): Boolean {
        if (renderable == 0) return false
        val shipped = opaque ?: return false
        val chosen = when (mode) {
            SkinMode.XRAY -> xray ?: return false
            SkinMode.OPAQUE -> tone ?: shipped
        }
        renderableManager.setMaterialInstanceAt(renderable, 0, chosen)
        appliedMode = mode
        return true
    }

    /**
     * Moves the body to [next]. The tone instance is built on the first authored tone and rewritten in
     * place after that: one parameter write per change, none on a frame that did not change it.
     * [SkinTone.NATIVE] puts the asset's own instance back, so the default look is the authored one.
     */
    fun applyTone(next: SkinTone): Boolean {
        if (next == toneValue) return false
        if (textured) {
            // The texture already carries the skin albedo: tint it with a relative factor
            // (tone / albedo mean) and leave the calibrated roughness map at full strength.
            val shipped = opaque ?: return false
            val factor = TEXTURE_TINTS[next] ?: TEXTURE_TINTS.getValue(SkinTone.OLIVE)
            shipped.setParameter("baseColorFactor", factor[0], factor[1], factor[2], 1f)
            shipped.setParameter("roughnessFactor", 1f)
            toneValue = next
            if (appliedMode == SkinMode.OPAQUE) return apply(SkinMode.OPAQUE)
            return true
        }
        if (next.authored) {
            val instance = tone ?: buildTone() ?: return false
            instance.setParameter("baseColorFactor", next.red, next.green, next.blue, 1f)
            instance.setParameter("roughnessFactor", next.roughness)
        } else {
            tone = null
        }
        toneValue = next
        // The tone belongs to the opaque pass: while X-ray draws, the tone lands the next time the
        // body goes back to opaque rather than flipping the pass off under the muscle layer.
        if (appliedMode == SkinMode.OPAQUE) return apply(SkinMode.OPAQUE)
        return true
    }

    private fun buildTone(): MaterialInstance? {
        val shipped = opaque ?: return null
        val built = try {
            provider?.createMaterialInstance(toneKey(), IntArray(UV_SETS), "$LABEL-tone", null)
        } catch (error: Throwable) {
            toneRefusal = "${error.javaClass.simpleName}: ${error.message.orEmpty()}".trim()
            return null
        }
        if (built == null) {
            toneRefusal = "the provider built no opaque skin instance for a tone"
            return null
        }
        if (attributes(built) != attributes(shipped)) {
            engine.destroyMaterialInstance(built)
            toneRefusal = "a toned skin needs ${attributes(built)}, the body carries ${attributes(shipped)}"
            return null
        }
        built.setParameter("metallicFactor", METALLIC)
        built.setDoubleSided(false)
        built.setCullingMode(Material.CullingMode.BACK)
        tone = built
        toneRefusal = null
        return built
    }

    /** Puts the asset's instance back before the instances this session built die, then frees them. */
    fun destroy() {
        if (renderable != 0) {
            opaque?.let { renderableManager.setMaterialInstanceAt(renderable, 0, it) }
        }
        xray?.let { engine.destroyMaterialInstance(it) }
        tone?.let { engine.destroyMaterialInstance(it) }
        xray = null
        tone = null
        opaque = null
        renderable = 0
    }

    private fun attributes(instance: MaterialInstance): Set<String> =
        instance.material.requiredAttributes.map { it.name.replace("_0", "") }.toSet()

    private fun refuse(reason: String): String {
        refusal = reason
        return reason
    }

    private fun xrayKey(): MaterialProvider.MaterialKey = MaterialProvider.MaterialKey().apply {
        doubleSided = false
        alphaMode = BLEND_ALPHA_MODE
        baseColorUV = 0
        metallicRoughnessUV = 0
    }

    private fun toneKey(): MaterialProvider.MaterialKey = MaterialProvider.MaterialKey().apply {
        doubleSided = false
        alphaMode = OPAQUE_ALPHA_MODE
        baseColorUV = 0
        metallicRoughnessUV = 0
    }

    private companion object {
        const val LABEL = "skinXray"
        const val BLEND_ALPHA_MODE = 2
        const val OPAQUE_ALPHA_MODE = 1
        const val UV_SETS = 8
        const val METALLIC = 0f
        const val SKIN_RED = 0.82f
        const val SKIN_GREEN = 0.70f
        const val SKIN_BLUE = 0.62f

        /** Multipliers over the normalised 2K body albedo, pegged to the warm monk skin band. */
        val TEXTURE_TINTS: Map<SkinTone, FloatArray> = mapOf(
            SkinTone.FAIR to floatArrayOf(0.86f, 0.66f, 0.52f),
            SkinTone.TAN to floatArrayOf(0.80f, 0.57f, 0.41f),
            SkinTone.OLIVE to floatArrayOf(0.72f, 0.49f, 0.33f),
            SkinTone.DEEP to floatArrayOf(0.40f, 0.26f, 0.17f),
            SkinTone.NATIVE to floatArrayOf(0.72f, 0.49f, 0.33f)
        )

        /** Low enough that a section behind the sternum still reads, high enough to keep the outline. */
        const val XRAY_ALPHA = 0.30f
        const val XRAY_ROUGHNESS = 0.42f
    }
}
