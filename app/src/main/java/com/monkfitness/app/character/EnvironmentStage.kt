package com.monkfitness.app.character

import com.google.android.filament.Box
import com.google.android.filament.BufferObject
import com.google.android.filament.Engine
import com.google.android.filament.EntityManager
import com.google.android.filament.IndirectLight
import com.google.android.filament.IndexBuffer
import com.google.android.filament.LightManager
import com.google.android.filament.Material
import com.google.android.filament.MaterialInstance
import com.google.android.filament.RenderableManager
import com.google.android.filament.Renderer
import com.google.android.filament.Scene
import com.google.android.filament.Skybox
import com.google.android.filament.SurfaceOrientation
import com.google.android.filament.Texture
import com.google.android.filament.VertexBuffer
import com.google.android.filament.gltfio.MaterialProvider
import com.google.android.filament.gltfio.UbershaderProvider
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The training location: its generated geometry, its three lights and the ambient term integrated from
 * its own sky, for all three presets at once.
 *
 * Every preset is built once, at load, and a location change costs one light write per light, one
 * `scene.indirectLight` assignment, one clear colour, one lens — and, when [RoomProbe.DRAWS_ROOM] is on, one
 * `scene.addEntity`/`remove` per part. Nothing here is skinned: the parts are rigid static geometry, so
 * the live skinned renderable count the Adreno 735 cares about is unchanged, and there is no per-frame
 * upload path to write into at all.
 */
internal class EnvironmentStage(
    private val engine: Engine,
    private val scene: Scene,
    private val renderer: Renderer,
    /** Asset access for the terrace's tiled PBR maps; absent in tests that build no textures. */
    private val assets: android.content.res.AssetManager? = null,
    /** Whether the generated parts join the scene; see [RoomProbe]. */
    private val drawsRoom: Boolean = RoomProbe.enabled
) : EnvironmentTarget {

    private class PbrMaps(val albedo: Texture?, val roughness: Texture?, val normal: Texture?)

    private class BuiltPart(
        val name: String,
        val entity: Int,
        val vertexBuffer: VertexBuffer,
        val indexBuffer: IndexBuffer,
        val triangles: Int,
        /** Kept alive until teardown: the driver reads these bytes asynchronously. */
        val uploads: List<ByteBuffer>,
        /** The stream objects the vertex buffer reads; the app owns and frees them. */
        val bufferObjects: List<BufferObject>,
        var shown: Boolean = false
    )

    private class Built(
        val environment: CharacterEnvironment,
        val parts: List<BuiltPart>,
        val indirect: IndirectLight,
        val clear: Renderer.ClearOptions,
        /** The procedural backdrop, when this location paints one; a texture, never a renderable. */
        val skybox: Skybox? = null,
        val skyTexture: Texture? = null,
        /** Kept alive until teardown: the driver reads the face bytes asynchronously. */
        val skyUploads: List<ByteBuffer> = emptyList()
    )

    /** The ambient illuminance the scene is being lit at, in lux; a readout, never a decision. */
    val ambientLux: Float get() = built[environment]?.let { environment.sky.lux } ?: 0f

    /** The key light's illuminance, in lux, for the same reason. */
    val keyLux: Float get() = environment.key.intensity

    private val renderableManager: RenderableManager = engine.renderableManager
    private val lightManager: LightManager = engine.lightManager
    private val built = LinkedHashMap<CharacterEnvironment, Built>(CharacterEnvironment.entries.size)
    private val ownedInstances = ArrayList<MaterialInstance>(8)
    private val lights = IntArray(LIGHT_COUNT)
    private var glow: MaterialInstance? = null
    private val maps = LinkedHashMap<EnvironmentTextureSet, PbrMaps>(2)
    private val textureStore = CharacterTextures(engine)
    private var lightsAttempted = false
    private var lightsReady = false
    private var geometryReady = false
    private var destroyed = false

    var environment: CharacterEnvironment = CharacterEnvironment.DEFAULT
        private set

    /** Why a location could not be built, or null when all three drew. */
    var failure: String? = null
        private set

    /** Light parameter writes; a steady frame must not move it. */
    var lightWrites: Int = 0
        private set

    /** Scene add/remove calls; a steady frame must not move it. */
    var sceneWrites: Int = 0
        private set

    /** The current location's parts in the scene. */
    val liveParts: Int get() = built[environment]?.parts?.count { it.shown } ?: 0

    val triangles: Int get() = built[environment]?.parts?.sumOf { it.triangles } ?: 0

    val vertices: Int get() = built[environment]?.parts?.sumOf { it.vertexBuffer.vertexCount } ?: 0

    /** Whether the current location paints a procedural skybox; a readout, not a scene count. */
    val hasSkybox: Boolean get() = built[environment]?.skybox != null

    /** Why the panorama could not be uploaded, or null when it drew. */
    var skyboxFailure: String? = null
        private set

    /**
     * Builds the three directional lights and puts the default location's mood on them. Called from
     * the session's scene setup, before any asset exists: the lights are not the environment's asset.
     */
    fun prepareLights(): String? {
        if (lightsAttempted) return failure
        lightsAttempted = true
        try {
            // Filament 1.81 evaluates only the dominant directional light unless
            // `enableMultipleDirectionalLights` is set at engine creation, and Android's
            // Engine.create() does not expose that config. Keep one sun and let the sky IBL be
            // the cool fill: one key light, and that key is the one that casts shadows.
            lights[KEY] = createLight(castShadows = true)
            // Ready before the first write: `writeLights` is a no-op while this is false, and a
            // frame lit at the builder's 1 lux is the black viewport this stage must never ship.
            lightsReady = true
            writeLights(environment)
            applyClear(environment)
            failure = null
        } catch (error: Throwable) {
            lightsReady = false
            failure = "${error.javaClass.simpleName}: ${error.message.orEmpty()}".trim()
            android.util.Log.w("EnvironmentStage", "prepareLights failed: $failure", error)
        }
        return failure
    }

    private fun createLight(castShadows: Boolean): Int {
        val entity = EntityManager.get().create()
        val shadows = LightManager.ShadowOptions().apply {
            mapSize = SHADOW_MAP_SIZE
            // stable=true disables the resolution-enhancing features and gives visibly blurrier
            // shadows; keep the map sharp instead.
            stable = false
            shadowCascades = 1
            // Millimetre biases keep the feet's contact shadow anchored; the default normal bias is
            // a whole world unit and steps the shadow off a 1.8 m figure.
            shadowNearHint = 0.3f
            shadowFarHint = 8f
            normalBias = 0.02f
            constantBias = 0.002f
        }
        LightManager.Builder(LightManager.Type.DIRECTIONAL)
            .color(1f, 1f, 1f)
            .intensity(1f)
            .direction(0f, -1f, 0f)
            .castShadows(castShadows)
            .build(engine, entity)
        scene.addEntity(entity)
        if (castShadows) {
            val instance = lightManager.getInstance(entity)
            lightManager.setShadowCaster(instance, true)
            lightManager.setShadowOptions(instance, shadows)
        }
        return entity
    }


    /**
     * Generates and uploads all three locations. A broken provider leaves the body drawing under the
     * last lights that worked: the environment is an overlay, never a reason to fail the character.
     */
    fun prepareGeometry(provider: UbershaderProvider?): String? {
        if (geometryReady) return failure
        geometryReady = true
        val materialProvider = provider ?: run {
            failure = "the environment has no material provider"
            return failure
        }
        try {
            val glowInstance = materialProvider.createMaterialInstance(
                glowKey(), IntArray(UV_SETS), "environment-glow", null
            ) ?: throw IllegalStateException("the provider has no unlit material for the environment")
            glowInstance.setParameter(BASE_COLOR, 1f, 1f, 1f, 1f)
            glow = glowInstance
            ownedInstances += glowInstance
            for (candidate in CharacterEnvironment.entries) {
                built[candidate] = build(candidate, materialProvider)
            }
            enter(environment)
            failure = null
        } catch (error: Throwable) {
            failure = "${error.javaClass.simpleName}: ${error.message.orEmpty()}".trim()
            android.util.Log.w("EnvironmentStage", "prepareGeometry failed: $failure", error)
            releaseBuilt()
            releaseGeometry()
        }
        return failure
    }

    private fun build(environment: CharacterEnvironment, provider: UbershaderProvider): Built {
        val mesh = EnvironmentGeometry.build(environment)
        val parts = ArrayList<BuiltPart>(mesh.parts.size)
        for (part in mesh.parts) {
            parts += buildPart(environment, part, provider)
        }

        // The skybox has to exist before the indirect light: its cubemap is the specular source the
        // IBL samples, so it is built first and handed to `reflections()` below.
        val sky = environment.panorama?.let { ShaolinTerracePanorama.forId(it) }
        val (skybox, skyTexture, skyUploads) = if (sky != null) {
            buildSkybox(sky) ?: Triple<Skybox?, Texture?, List<ByteBuffer>>(null, null, emptyList())
        } else {
            Triple<Skybox?, Texture?, List<ByteBuffer>>(null, null, emptyList())
        }

        // Nine coefficients (three SH bands), not the constant term alone: the y/z/x and quadratic
        // terms carry the directional sky/sun gradient across the shoulder, scapula and spine, so the
        // diffuse shading reads the muscle planes instead of washing them into one flat albedo. The
        // prefiltered cubemap supplies the matching specular term; an enclosed location has no skybox
        // and keeps its diffuse-only ambient, which is still a strict improvement over one SH band.
        val harmonics = EnvironmentLighting.harmonics(environment)
        val indirect = IndirectLight.Builder()
            .irradiance(3, harmonics)
            .apply { if (skyTexture != null) reflections(skyTexture) }
            .intensity(environment.sky.lux)
            .build(engine)
        val clear = Renderer.ClearOptions().apply {
            clearColor = doubleArrayOf(
                environment.horizonRed.toDouble(),
                environment.horizonGreen.toDouble(),
                environment.horizonBlue.toDouble(),
                1.0
            )
            clear = true
            discard = false
        }
        return Built(environment, parts, indirect, clear, skybox, skyTexture, skyUploads)
    }

    /**
     * Uploads the panorama as one cubemap and binds it as the scene's skybox. A failure here is a
     * fallback, never a reason to lose the room's lights: the clear colour still paints the backdrop.
     */
    private fun buildSkybox(panorama: ShaolinTerracePanorama): Triple<Skybox?, Texture?, List<ByteBuffer>>? {
        var texture: Texture? = null
        val uploads = ArrayList<ByteBuffer>(6)
        try {
            // A prefiltered cubemap: the IBL's `reflections()` samples the mip chain by roughness, so
            // the texture needs the whole chain down to 1x1, not just level 0. `generateMipmaps`
            // box-filters the LDR faces into those levels — the specular half of the ambient.
            val levels = 1 + (32 - Integer.numberOfLeadingZeros(panorama.size - 1))
            val built = Texture.Builder()
                .width(panorama.size)
                .height(panorama.size)
                .levels(levels)
                .usage(Texture.Usage.DEFAULT or Texture.Usage.GEN_MIPMAPPABLE)
                .sampler(Texture.Sampler.SAMPLER_CUBEMAP)
                .format(Texture.InternalFormat.SRGB8_A8)
                .build(engine)
            texture = built
            val faces = panorama.srgbBytes()
            for (face in faces.indices) {
                val upload = direct(faces[face])
                uploads += upload
                val descriptor = Texture.PixelBufferDescriptor(
                    upload, Texture.Format.RGBA, Texture.Type.UBYTE,
                    1, 0, 0, panorama.size, null, null
                )
                // Cubemaps are a 2D array of six layers: `zoffset` selects the face, depth is one.
                built.setImage(engine, 0, 0, 0, face, panorama.size, panorama.size, 1, descriptor)
            }
            // Fill the roughness chain the IBL reads. Level 0 is the sharp sky; each higher mip is a
            // coarser, blurred radiance sample, which is what a specular lobe at higher roughness sees.
            built.generateMipmaps(engine)
            val skybox = Skybox.Builder()
                .environment(built)
                .intensity(SKYBOX_INTENSITY)
                .build(engine)
            skyboxFailure = null
            return Triple<Skybox?, Texture?, List<ByteBuffer>>(skybox, built, uploads)
        } catch (error: Throwable) {
            skyboxFailure = "${error.javaClass.simpleName}: ${error.message.orEmpty()}".trim()
            android.util.Log.w("EnvironmentStage", "skybox upload failed: $skyboxFailure", error)
            texture?.let { engine.destroyTexture(it) }
            return null
        }
    }

    private fun buildPart(
        environment: CharacterEnvironment,
        part: EnvironmentPart,
        provider: UbershaderProvider
    ): BuiltPart {
        // Only the floor of a drawn location stays under the figure, and it is the surface that has to
        // catch the figure's shadow. Planter bushes both receive and cast so they sit in the sun.
        val bushes = part.name == "Bushes"
        val receivesShadow = (part.name == environment.floorPart && RoomProbe.enabled) || bushes
        val castsShadow = bushes
        val pbr = part.textureSet?.let { pbrMaps(it) }
        val instance = when (part.surface) {
            EnvironmentSurface.GLOW -> glow ?: throw IllegalStateException("no glow material")
            EnvironmentSurface.LIT -> {
                val textured = part.textureSet != null && pbr != null && pbr.albedo != null
                val lit = provider.createMaterialInstance(
                    if (textured) texturedLitKey() else litKey(),
                    IntArray(UV_SETS),
                    "${environment.id}-${part.name.lowercase()}",
                    null
                ) ?: throw IllegalStateException("the provider has no lit material for ${part.name}")
                lit.setParameter(BASE_COLOR, 1f, 1f, 1f, 1f)
                lit.setParameter(METALLIC, part.metallic)
                lit.setParameter(ROUGHNESS, part.roughness)
                if (textured) {
                    textureStore.bind(lit, BASE_COLOR_MAP, pbr!!.albedo!!)
                    pbr.roughness?.let { textureStore.bind(lit, METALLIC_ROUGHNESS_MAP, it) }
                    pbr.normal?.let {
                        textureStore.bind(lit, NORMAL_MAP, it)
                        lit.setParameter(NORMAL_SCALE, 1.25f)
                    }
                }
                ownedInstances += lit
                lit
            }
        }
        val required = instance.material.requiredAttributes
        val supplies = buildSet {
            add(VertexBuffer.VertexAttribute.POSITION)
            add(VertexBuffer.VertexAttribute.UV0)
            add(VertexBuffer.VertexAttribute.UV1)
            add(VertexBuffer.VertexAttribute.COLOR)
            if (VertexBuffer.VertexAttribute.TANGENTS in required) add(VertexBuffer.VertexAttribute.TANGENTS)
        }
        val missing = instance.material.requiredAttributes - supplies
        if (missing.isNotEmpty()) {
            throw IllegalStateException("${part.name}'s material needs $missing, the part supplies $supplies")
        }

        val streams = ArrayList<Stream>(5)
        streams += Stream(VertexBuffer.VertexAttribute.POSITION, VertexBuffer.AttributeType.FLOAT3, false, floatBytes(part.positions))
        streams += Stream(VertexBuffer.VertexAttribute.UV0, VertexBuffer.AttributeType.FLOAT2, false, floatBytes(part.uv0))
        // The second UV set is the occlusion hint the ubershader declares; there is no texture to read.
        streams += Stream(
            VertexBuffer.VertexAttribute.UV1, VertexBuffer.AttributeType.FLOAT2, false,
            floatBytes(FloatArray(part.vertexCount * 2))
        )
        streams += Stream(VertexBuffer.VertexAttribute.COLOR, VertexBuffer.AttributeType.UBYTE4, true, part.colors)
        if (VertexBuffer.VertexAttribute.TANGENTS in supplies) {
            streams += Stream(
                VertexBuffer.VertexAttribute.TANGENTS, VertexBuffer.AttributeType.SHORT4, true,
                quatBytes(
                    part.positions, part.normals,
                    if (part.textureSet != null) part.uv0 else null,
                    if (part.textureSet != null) part.indices else null,
                    part.vertexCount
                )
            )
        }

        val builder = VertexBuffer.Builder()
            .vertexCount(part.vertexCount)
            .bufferCount(streams.size)
            .enableBufferObjects(true)
        for ((index, stream) in streams.withIndex()) {
            builder.attribute(stream.attribute, index, stream.type)
            if (stream.normalized) builder.normalized(stream.attribute)
        }
        val vertexBuffer = builder.build(engine)
        val uploads = ArrayList<ByteBuffer>(streams.size + 1)
        // One owned stream per attribute, uploaded once: this is the binding the tube layer's own
        // generated renderable uses on this handset, and the plain `setBufferAt` attributes it
        // replaced faulted the render pass as soon as the body shared the frame with the room.
        val bufferObjects = ArrayList<BufferObject>(streams.size)
        for ((index, stream) in streams.withIndex()) {
            val bound = BufferObject.Builder()
                .size(stream.bytes.size)
                .bindingType(BufferObject.BindingType.VERTEX)
                .build(engine)
            bufferObjects += bound
            val upload = direct(stream.bytes)
            uploads += upload
            bound.setBuffer(engine, upload, 0, stream.bytes.size)
            vertexBuffer.setBufferObjectAt(engine, index, bound)
        }

        val indexBuffer = IndexBuffer.Builder()
            .indexCount(part.indices.size)
            .bufferType(IndexBuffer.Builder.IndexType.UINT)
            .build(engine)
        val indexUpload = intBuffer(part.indices)
        uploads += indexUpload
        indexBuffer.setBuffer(engine, indexUpload, 0, part.indices.size * 4)

        val entity = EntityManager.get().create()
        RenderableManager.Builder(1)
            .boundingBox(boxOf(part))
            // Culling is off and the box is static, which is the shape the tube layer's own generated
            // renderable uses on this handset: with culling on, the world AABB is recomputed from the
            // entity's transform every frame, and in a scene that also holds the skinned body that read
            // faults inside the render pass.
            .culling(false)
            .castShadows(castsShadow)
            // A drawn floor is the shadow catcher: it is the only part in the scene that a grounded
            // figure has to land on, and a room that receives nothing hides the contact.
            .receiveShadows(receivesShadow)
            .geometry(0, RenderableManager.PrimitiveType.TRIANGLES, vertexBuffer, indexBuffer, 0, part.indices.size)
            .material(0, instance)
            .build(engine, entity)
        // After the renderable, exactly as the tube layer does it: the entity needs its transform
        // component, and creating it first leaves the renderable holding the wrong one.
        engine.transformManager.create(entity)
        if (receivesShadow || castsShadow) {
            val renderable = engine.renderableManager.getInstance(entity)
            if (receivesShadow) engine.renderableManager.setReceiveShadows(renderable, true)
            if (castsShadow) engine.renderableManager.setCastShadows(renderable, true)
        }

        return BuiltPart(part.name, entity, vertexBuffer, indexBuffer, part.triangleCount, uploads, bufferObjects)
    }

    /** The part's AABB in Filament's centre-and-half-extent form; a zero extent is refused. */
    private fun boxOf(part: EnvironmentPart): Box = Box(
        (part.minX + part.maxX) * 0.5f,
        (part.minY + part.maxY) * 0.5f,
        (part.minZ + part.maxZ) * 0.5f,
        maxOf((part.maxX - part.minX) * 0.5f, MIN_HALF_EXTENT),
        maxOf((part.maxY - part.minY) * 0.5f, MIN_HALF_EXTENT),
        maxOf((part.maxZ - part.minZ) * 0.5f, MIN_HALF_EXTENT)
    )

    /**
     * Moves the location: the lights and the ambient first, then one set of parts out and the next in.
     * Nothing is rebuilt and nothing is uploaded — the geometry for every preset already exists.
     */
    override fun apply(next: CharacterEnvironment): Boolean {
        if (destroyed) return false
        writeLights(next)
        applyClear(next)
        val target = built[next]
        if (target != null) {
            scene.indirectLight = target.indirect
            scene.skybox = target.skybox
            val current = built[environment]
            if (current !== null && current !== target) {
                for (part in current.parts) setShown(part, false)
            }
            enter(next)
        }
        environment = next
        return true
    }

    private fun enter(environment: CharacterEnvironment) {
        val next = built[environment] ?: return
        if (!drawsRoom && !environment.drawsFloor) return
        for (part in next.parts) {
            // The terrace draws its whole set — tiled deck, parapet, planters, hedges and the hill
            // skirt — with its clean skybox behind it; the enclosed interiors draw their whole room.
            setShown(part, RoomProbe.enabled)
        }
    }

    /**
     * Re-asserts the current location on the scene and the renderer, for a host that has just moved
     * bodies: nothing is rebuilt and nothing is re-uploaded, and a scene that lost its indirect light
     * gets the one this location built back. A rig swap must never be a reason to tear the room down.
     */
    fun rebind(): Boolean {
        if (destroyed) return false
        val target = built[environment] ?: return false
        scene.indirectLight = target.indirect
        scene.skybox = target.skybox
        writeLights(environment)
        applyClear(environment)
        return true
    }

    private fun setShown(part: BuiltPart, show: Boolean) {
        if (part.shown == show) return
        if (show) scene.addEntity(part.entity) else scene.remove(part.entity)
        part.shown = show
        sceneWrites++
    }

    private fun writeLights(environment: CharacterEnvironment) {
        if (!lightsReady) return
        writeLight(lights[KEY], environment.key)
        writeLight(lights[FILL], environment.fill)
        writeLight(lights[RIM], environment.rim)
    }

    private fun writeLight(entity: Int, light: EnvironmentLight) {
        if (entity == 0) return
        // Filament 1.81's manager API takes component instances, not entities.
        val instance = lightManager.getInstance(entity)
        lightManager.setColor(instance, light.red, light.green, light.blue)
        lightManager.setIntensity(instance, light.intensity)
        lightManager.setDirection(instance, light.directionX, light.directionY, light.directionZ)
        lightWrites++
    }

    private fun applyClear(environment: CharacterEnvironment) {
        val options = built[environment]?.clear ?: Renderer.ClearOptions().apply {
            clearColor = doubleArrayOf(
                environment.horizonRed.toDouble(),
                environment.horizonGreen.toDouble(),
                environment.horizonBlue.toDouble(),
                1.0
            )
            clear = true
            discard = false
        }
        renderer.setClearOptions(options)
    }

    fun destroy() {
        if (destroyed) return
        destroyed = true
        scene.indirectLight = null
        scene.skybox = null
        releaseBuilt()
        for (index in 0 until LIGHT_COUNT) {
            if (lights[index] == 0) continue
            scene.remove(lights[index])
            engine.destroyEntity(lights[index])
            lights[index] = 0
        }
        releaseGeometry()
        maps.clear()
        textureStore.destroy()
    }

    /** Frees every generated part and its ambient term; the lights are the body's and stay. */
    private fun releaseBuilt() {
        for (entry in built.values) {
            for (part in entry.parts) {
                if (part.shown) scene.remove(part.entity)
                part.shown = false
                // The renderable is what references the two buffers, so it dies first: a buffer freed
                // under a live renderable is a handle the next frame still reads.
                if (part.entity != 0) engine.destroyEntity(part.entity)
                for (stream in part.bufferObjects) engine.destroyBufferObject(stream)
                engine.destroyVertexBuffer(part.vertexBuffer)
                engine.destroyIndexBuffer(part.indexBuffer)
            }
            engine.destroyIndirectLight(entry.indirect)
            entry.skybox?.let { engine.destroySkybox(it) }
            entry.skyTexture?.let { engine.destroyTexture(it) }
        }
        built.clear()
    }

    /** Drops the material instances a failed build may hold, keeping the lights for the body. */
    private fun releaseGeometry() {
        for (instance in ownedInstances) engine.destroyMaterialInstance(instance)
        ownedInstances.clear()
        glow = null
    }

    private fun litKey(): MaterialProvider.MaterialKey = MaterialProvider.MaterialKey().apply {
        hasVertexColors = true
        doubleSided = false
        alphaMode = OPAQUE_ALPHA_MODE
        // No texture set: -1 keeps the shader off the sampler entirely. Asking for UV0 here samples an
        // unbound texture in the PBR pass.
        baseColorUV = -1
        metallicRoughnessUV = -1
    }

    /** Lit material with albedo, metallic-roughness and normal maps sampled through UV0. */
    private fun texturedLitKey(): MaterialProvider.MaterialKey = MaterialProvider.MaterialKey().apply {
        hasVertexColors = true
        doubleSided = false
        alphaMode = OPAQUE_ALPHA_MODE
        hasBaseColorTexture = true
        hasMetallicRoughnessTexture = true
        hasNormalTexture = true
        baseColorUV = 0
        metallicRoughnessUV = 0
        normalUV = 0
    }

    /**
     * Loads and uploads one texture set's three PNGs the first time a part asks for it. A missing
     * asset or decode failure logs and yields null so the part falls back to flat lit colour instead
     * of taking the whole location down.
     */
    private fun pbrMaps(set: EnvironmentTextureSet): PbrMaps? {
        maps[set]?.let { return it }
        val manager = assets ?: return null
        val prefix = when (set) {
            EnvironmentTextureSet.TERRACE_TILE -> "environments/terrace_tile"
            EnvironmentTextureSet.TERRACE_STONE -> "environments/terrace_stone"
            EnvironmentTextureSet.TERRACE_FOLIAGE -> "environments/terrace_foliage"
        }
        fun load(suffix: String, srgb: Boolean): Texture? = try {
            val bytes = manager.open("${prefix}_${suffix}.png").use { it.readBytes() }
            val image = CharacterImage.decode(bytes)
            textureStore.upload(image, srgb)
        } catch (error: Throwable) {
            android.util.Log.w("EnvironmentStage", "texture ${prefix}_${suffix}.png failed: ${error.message}", error)
            null
        }
        val loaded = PbrMaps(
            albedo = load("albedo", srgb = true),
            roughness = load("roughness", srgb = false),
            normal = load("normal", srgb = false)
        )
        maps[set] = loaded
        return loaded
    }

    private fun glowKey(): MaterialProvider.MaterialKey = MaterialProvider.MaterialKey().apply {
        unlit = true
        hasVertexColors = true
        doubleSided = false
        alphaMode = OPAQUE_ALPHA_MODE
        baseColorUV = -1
        metallicRoughnessUV = -1
    }

    private class Stream(
        val attribute: VertexBuffer.VertexAttribute,
        val type: VertexBuffer.AttributeType,
        val normalized: Boolean,
        val bytes: ByteArray
    )

    private companion object {
        const val KEY = 0
        const val FILL = 1
        const val RIM = 2
        const val LIGHT_COUNT = 3

        const val SHADOW_MAP_SIZE = 2048

        /** The skybox is a backdrop, not a light: its radiance is authored already exposed. */
        const val SKYBOX_INTENSITY = 0.9f

        const val UV_SETS = 8
        const val BASE_COLOR = "baseColorFactor"
        const val BASE_COLOR_MAP = "baseColorMap"
        const val METALLIC_ROUGHNESS_MAP = "metallicRoughnessMap"
        const val NORMAL_MAP = "normalMap"
        const val NORMAL_SCALE = "normalScale"
        const val METALLIC = "metallicFactor"
        const val ROUGHNESS = "roughnessFactor"
        const val OPAQUE_ALPHA_MODE = 0

        /** A bounding box with a zero extent is a hard precondition, so a flat pane keeps a sliver. */
        const val MIN_HALF_EXTENT = 1e-3f

        fun floatBytes(values: FloatArray): ByteArray {
            val buffer = ByteBuffer.allocate(values.size * 4).order(ByteOrder.nativeOrder())
            buffer.asFloatBuffer().put(values)
            return buffer.array()
        }

        /** Normal-derived tangent quaternions, packed as Filament's normalized short4 TANGENTS. */
        fun quatBytes(
            positions: FloatArray,
            normals: FloatArray,
            uvs: FloatArray?,
            indices: IntArray?,
            vertexCount: Int
        ): ByteArray {
            val source = ByteBuffer.allocateDirect(normals.size * 4).order(ByteOrder.nativeOrder())
            source.asFloatBuffer().put(normals)
            source.rewind()
            val uvBuffer = uvs?.let { values ->
                ByteBuffer.allocateDirect(values.size * 4).order(ByteOrder.nativeOrder())
                    .also { buffer -> buffer.asFloatBuffer().put(values) }
                    .also { it.rewind() }
                    .asFloatBuffer()
            }
            val positionBuffer = ByteBuffer.allocateDirect(positions.size * 4).order(ByteOrder.nativeOrder())
                .also { buffer -> buffer.asFloatBuffer().put(positions) }
                .also { it.rewind() }
                .asFloatBuffer()
            val triangleBuffer = indices?.let { values ->
                ByteBuffer.allocateDirect(values.size * 2).order(ByteOrder.nativeOrder()).also { buffer ->
                    val shorts = buffer.asShortBuffer()
                    for (index in values) shorts.put(index.toShort())
                }.also { it.rewind() }.asShortBuffer()
            }
            val quats = ByteBuffer.allocateDirect(vertexCount * 4 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
            val orientationBuilder = SurfaceOrientation.Builder()
                .vertexCount(vertexCount)
                .normals(source.asFloatBuffer())
            // With UVs present the quats carry the real tangent frame, which is what the normal map
            // needs; that path also needs positions and the triangle list to orient each vertex's
            // frame. Without UVs the shader falls back to an arbitrary tangent (flat lit parts).
            if (uvBuffer != null && triangleBuffer != null && indices != null) {
                orientationBuilder
                    .positions(positionBuffer)
                    .uvs(uvBuffer)
                    .triangleCount(indices.size / 3)
                    .triangles_uint16(triangleBuffer)
            }
            val orientation = orientationBuilder.build()
            try {
                orientation.getQuatsAsFloat(quats)
            } finally {
                orientation.destroy()
            }
            val out = ByteArray(vertexCount * 8)
            val shorts = ByteBuffer.wrap(out).order(ByteOrder.nativeOrder()).asShortBuffer()
            for (index in 0 until vertexCount * 4) {
                shorts.put((quats.get(index) * 32767f).toInt().coerceIn(-32767, 32767).toShort())
            }
            return out
        }

        fun intBuffer(values: IntArray): ByteBuffer {
            val bytes = ByteBuffer.allocateDirect(values.size * 4).order(ByteOrder.nativeOrder())
            bytes.asIntBuffer().put(values)
            bytes.rewind()
            return bytes
        }

        fun direct(bytes: ByteArray): ByteBuffer =
            ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder()).put(bytes).apply { rewind() }
    }
}

/**
 * The switch behind the generated environment parts.
 *
 * It was off because the render pass used to fault on this handset when a generated static part
 * shared a frame with the skinned body. The buffer-object binding above fixed that: the location
 * geometry now runs beside the body through the workout viewport (terrace deck only, plus the
 * enclosed interiors for studio/loft/ridge) with no `nRender` fault in logcat. When [enabled] is
 * false the scene falls back to skybox + lights + clear colour only.
 */
object RoomProbe {

    const val DRAWS_ROOM = true

    @Volatile var enabled: Boolean = DRAWS_ROOM
}
