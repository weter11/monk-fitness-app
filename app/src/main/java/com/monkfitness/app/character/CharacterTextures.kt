package com.monkfitness.app.character

import com.google.android.filament.Engine
import com.google.android.filament.MaterialInstance
import com.google.android.filament.Texture
import com.google.android.filament.TextureSampler
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The wardrobe's own textures: a GLB's PNG maps uploaded once and bound to the instances that name
 * them.
 *
 * The body's maps are gltfio's business — it decodes them while loading the asset. The garment and
 * the eyes are not: the stage creates their materials itself, so a texture the asset ships has to be
 * decoded ([CharacterImage]) and uploaded here, or the linen draws as one flat colour and the iris as
 * a white shell. Both formats are RGBA8: sRGB for colour, linear for the normal and roughness maps.
 */
internal class CharacterTextures(private val engine: Engine) {

    private val owned = ArrayList<Texture>(4)

    /** One sampler for every map: the weave tiles, so it repeats, and it has no mip chain. */
    private val sampler = TextureSampler(
        TextureSampler.MinFilter.LINEAR,
        TextureSampler.MagFilter.LINEAR,
        TextureSampler.WrapMode.REPEAT
    )

    /** Uploads [image] and returns the texture; the caller owns it through [destroy]. */
    fun upload(image: CharacterImage, srgb: Boolean): Texture {
        val texture = Texture.Builder()
            .width(image.width)
            .height(image.height)
            .levels(1)
            .sampler(Texture.Sampler.SAMPLER_2D)
            .format(if (srgb) Texture.InternalFormat.SRGB8_A8 else Texture.InternalFormat.RGBA8)
            .build(engine)
        val pixels = ByteBuffer.allocateDirect(image.rgba.size).order(ByteOrder.nativeOrder())
        pixels.put(image.rgba).rewind()
        // No explicit stride: Filament's four-argument constructor takes *alignment*, not a row
        // stride, so passing width*4 here made a 1024-wide map describe a 4096-byte row and the
        // upload was rejected. The three-argument form defaults the stride to width*4 exactly.
        val descriptor = Texture.PixelBufferDescriptor(
            pixels, Texture.Format.RGBA, Texture.Type.UBYTE
        )
        texture.setImage(engine, 0, descriptor)
        owned += texture
        return texture
    }

    /** Binds [texture] to [name] when the instance's material declares it; false when it does not. */
    fun bind(instance: MaterialInstance, name: String, texture: Texture): Boolean {
        if (!instance.material.hasParameter(name)) return false
        instance.setParameter(name, texture, sampler)
        return true
    }

    fun destroy() {
        for (texture in owned) engine.destroyTexture(texture)
        owned.clear()
    }
}
