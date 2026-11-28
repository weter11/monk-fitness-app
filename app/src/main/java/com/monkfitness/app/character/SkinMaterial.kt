package com.monkfitness.app.character

import com.google.android.filament.Engine
import com.google.android.filament.Material
import com.google.android.filament.MaterialInstance
import com.google.android.filament.RenderableManager
import com.google.android.filament.gltfio.MaterialProvider
import com.google.android.filament.gltfio.UbershaderProvider

/**
 * Swaps the skinned body between the asset's own opaque material and a translucent instance built
 * from the same ubershader permutation.
 *
 * The asset stays opaque: X-ray is one instance created here, set on the body's primitive only while
 * a muscle layer draws. A blended instance never writes depth, so the opaque muscle renderables
 * beneath it are already in the frame buffer when the skin covers them — there is nothing to sort
 * against, and no per-frame material write once the mode settles.
 */
internal class SkinMaterialSurface(
    private val engine: Engine,
    private val renderableManager: RenderableManager,
    private val provider: UbershaderProvider?,
    private val entity: Int
) : SkinSurfaceTarget {

    /** The instance the asset shipped with: the asset owns it, so it is never destroyed here. */
    private var opaque: MaterialInstance? = null
    private var xray: MaterialInstance? = null
    private var renderable = 0

    /** Why X-ray could not be built, or null when the surface switches. */
    var refusal: String? = null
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
        val chosen = if (mode == SkinMode.XRAY) xray ?: return false else shipped
        renderableManager.setMaterialInstanceAt(renderable, 0, chosen)
        return true
    }

    /** Puts the asset's instance back before the translucent one dies, then frees it. */
    fun destroy() {
        if (renderable != 0) {
            opaque?.let { renderableManager.setMaterialInstanceAt(renderable, 0, it) }
        }
        xray?.let { engine.destroyMaterialInstance(it) }
        xray = null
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

    private companion object {
        const val LABEL = "skinXray"
        const val BLEND_ALPHA_MODE = 2
        const val UV_SETS = 8
        const val METALLIC = 0f
        const val SKIN_RED = 0.82f
        const val SKIN_GREEN = 0.70f
        const val SKIN_BLUE = 0.62f

        /** Low enough that a section behind the sternum still reads, high enough to keep the outline. */
        const val XRAY_ALPHA = 0.30f
        const val XRAY_ROUGHNESS = 0.42f
    }
}
