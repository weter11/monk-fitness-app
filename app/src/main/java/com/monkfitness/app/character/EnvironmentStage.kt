package com.monkfitness.app.character

import com.google.android.filament.Box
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
import com.google.android.filament.SurfaceOrientation
import com.google.android.filament.VertexBuffer
import com.google.android.filament.gltfio.MaterialProvider
import com.google.android.filament.gltfio.UbershaderProvider
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The training location: generated geometry plus the three lights and the ambient term that make its
 * mood, for all three presets at once.
 *
 * Every preset is built once, at load, and only one preset's parts are in the scene at a time. A
 * location change therefore costs one light write per light, one `scene.indirectLight` assignment, one
 * clear colour and a `scene.addEntity`/`remove` per part — and a frame that changes nothing touches
 * none of them. Nothing here is skinned: the parts are rigid static geometry, so the live skinned
 * renderable count the Adreno 735 cares about is unchanged, and there is no per-frame upload path to
 * write into at all.
 */
internal class EnvironmentStage(
    private val engine: Engine,
    private val scene: Scene,
    private val renderer: Renderer
) : EnvironmentTarget {

    private class BuiltPart(
        val name: String,
        val entity: Int,
        val vertexBuffer: VertexBuffer,
        val indexBuffer: IndexBuffer,
        val triangles: Int,
        /** Kept alive until teardown: `setBufferAt` hands the driver these bytes asynchronously. */
        val uploads: List<ByteBuffer>,
        var shown: Boolean = false
    )

    private class Built(
        val environment: CharacterEnvironment,
        val parts: List<BuiltPart>,
        val indirect: IndirectLight,
        val clear: Renderer.ClearOptions
    )

    private val renderableManager: RenderableManager = engine.renderableManager
    private val lightManager: LightManager = engine.lightManager
    private val built = LinkedHashMap<CharacterEnvironment, Built>(CharacterEnvironment.entries.size)
    private val ownedInstances = ArrayList<MaterialInstance>(8)
    private val lights = IntArray(LIGHT_COUNT)
    private var glow: MaterialInstance? = null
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

    /**
     * Builds the three directional lights and puts the default location's mood on them. Called from
     * the session's scene setup, before any asset exists: the lights are not the environment's asset.
     */
    fun prepareLights(): String? {
        if (lightsAttempted) return failure
        lightsAttempted = true
        try {
            lights[KEY] = createLight(castShadows = true)
            lights[FILL] = createLight(castShadows = false)
            lights[RIM] = createLight(castShadows = false)
            writeLights(environment)
            applyClear(environment)
            lightsReady = true
            failure = null
        } catch (error: Throwable) {
            failure = "${error.javaClass.simpleName}: ${error.message.orEmpty()}".trim()
        }
        return failure
    }

    private fun createLight(castShadows: Boolean): Int {
        val entity = EntityManager.get().create()
        LightManager.Builder(LightManager.Type.DIRECTIONAL)
            .color(1f, 1f, 1f)
            .intensity(1f)
            .direction(0f, -1f, 0f)
            .castShadows(castShadows)
            .build(engine, entity)
        scene.addEntity(entity)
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
        val ambient = environment.ambient
        val indirect = IndirectLight.Builder()
            .irradiance(1, floatArrayOf(ambient.red, ambient.green, ambient.blue))
            .intensity(ambient.intensity)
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
        return Built(environment, parts, indirect, clear)
    }

    private fun buildPart(
        environment: CharacterEnvironment,
        part: EnvironmentPart,
        provider: UbershaderProvider
    ): BuiltPart {
        val instance = when (part.surface) {
            EnvironmentSurface.GLOW -> glow ?: throw IllegalStateException("no glow material")
            EnvironmentSurface.LIT -> {
                val lit = provider.createMaterialInstance(
                    litKey(), IntArray(UV_SETS), "${environment.id}-${part.name.lowercase()}", null
                ) ?: throw IllegalStateException("the provider has no lit material for ${part.name}")
                lit.setParameter(BASE_COLOR, 1f, 1f, 1f, 1f)
                lit.setParameter(METALLIC, part.metallic)
                lit.setParameter(ROUGHNESS, part.roughness)
                ownedInstances += lit
                lit
            }
        }
        val supplies = buildSet {
            add(VertexBuffer.VertexAttribute.POSITION)
            add(VertexBuffer.VertexAttribute.UV0)
            add(VertexBuffer.VertexAttribute.UV1)
            add(VertexBuffer.VertexAttribute.COLOR)
            if (part.surface == EnvironmentSurface.LIT) add(VertexBuffer.VertexAttribute.TANGENTS)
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
        if (part.surface == EnvironmentSurface.LIT) {
            streams += Stream(
                VertexBuffer.VertexAttribute.TANGENTS, VertexBuffer.AttributeType.SHORT4, true,
                quatBytes(part.normals, part.vertexCount)
            )
        }

        val builder = VertexBuffer.Builder()
            .vertexCount(part.vertexCount)
            .bufferCount(streams.size)
        for ((index, stream) in streams.withIndex()) {
            builder.attribute(stream.attribute, index, stream.type)
            if (stream.normalized) builder.normalized(stream.attribute)
        }
        val vertexBuffer = builder.build(engine)
        val uploads = ArrayList<ByteBuffer>(streams.size + 1)
        for ((index, stream) in streams.withIndex()) {
            val upload = direct(stream.bytes)
            uploads += upload
            vertexBuffer.setBufferAt(engine, index, upload, 0, stream.bytes.size)
        }

        val indexBuffer = IndexBuffer.Builder()
            .indexCount(part.indices.size)
            .bufferType(IndexBuffer.Builder.IndexType.UINT)
            .build(engine)
        val indexUpload = intBuffer(part.indices)
        uploads += indexUpload
        indexBuffer.setBuffer(engine, indexUpload, 0, part.indices.size * 4)

        val entity = EntityManager.get().create()
        engine.transformManager.create(entity)
        RenderableManager.Builder(1)
            .boundingBox(boxOf(part))
            .culling(true)
            .castShadows(false)
            // Only a lit surface can read a shadow; the character's own shadow lands on the floor.
            .receiveShadows(part.surface == EnvironmentSurface.LIT)
            .geometry(0, RenderableManager.PrimitiveType.TRIANGLES, vertexBuffer, indexBuffer, 0, part.indices.size)
            .material(0, instance)
            .build(engine, entity)

        return BuiltPart(part.name, entity, vertexBuffer, indexBuffer, part.triangleCount, uploads)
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
        for (part in next.parts) setShown(part, true)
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
        lightManager.setColor(entity, light.red, light.green, light.blue)
        lightManager.setIntensity(entity, light.intensity)
        lightManager.setDirection(entity, light.directionX, light.directionY, light.directionZ)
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

    /**
     * Frees the location's geometry and the instances it was made from, keeping the lights.
     *
     * A body swap rebuilds the provider, and every part of the room holds an instance of it; the lights
     * have no materials and belong to the session, so they stay and the new provider's room is built
     * into the same three lights.
     */
    fun releaseForRigSwap() {
        if (destroyed) return
        // The scene holds the ambient term by reference; freeing it while the scene still points at it
        // leaves the render thread reading freed memory on the next frame, not an exception.
        scene.indirectLight = null
        releaseBuilt()
        releaseGeometry()
        geometryReady = false
        failure = null
    }

    fun destroy() {
        if (destroyed) return
        destroyed = true
        scene.indirectLight = null
        releaseBuilt()
        for (index in 0 until LIGHT_COUNT) {
            if (lights[index] == 0) continue
            scene.remove(lights[index])
            engine.destroyEntity(lights[index])
            lights[index] = 0
        }
        releaseGeometry()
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
                engine.destroyVertexBuffer(part.vertexBuffer)
                engine.destroyIndexBuffer(part.indexBuffer)
            }
            engine.destroyIndirectLight(entry.indirect)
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
        baseColorUV = 0
        metallicRoughnessUV = 0
    }

    private fun glowKey(): MaterialProvider.MaterialKey = MaterialProvider.MaterialKey().apply {
        unlit = true
        hasVertexColors = true
        doubleSided = false
        alphaMode = OPAQUE_ALPHA_MODE
        baseColorUV = 0
        metallicRoughnessUV = 0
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

        const val UV_SETS = 8
        const val BASE_COLOR = "baseColorFactor"
        const val METALLIC = "metallicFactor"
        const val ROUGHNESS = "roughnessFactor"
        const val OPAQUE_ALPHA_MODE = 1

        /** A bounding box with a zero extent is a hard precondition, so a flat pane keeps a sliver. */
        const val MIN_HALF_EXTENT = 1e-3f

        fun floatBytes(values: FloatArray): ByteArray {
            val buffer = ByteBuffer.allocate(values.size * 4).order(ByteOrder.nativeOrder())
            buffer.asFloatBuffer().put(values)
            return buffer.array()
        }

        /** Normal-derived tangent quaternions, packed as Filament's normalized short4 TANGENTS. */
        fun quatBytes(normals: FloatArray, vertexCount: Int): ByteArray {
            val source = ByteBuffer.allocateDirect(normals.size * 4).order(ByteOrder.nativeOrder())
            source.asFloatBuffer().put(normals)
            source.rewind()
            val quats = ByteBuffer.allocateDirect(vertexCount * 4 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
            val orientation = SurfaceOrientation.Builder()
                .vertexCount(vertexCount)
                .normals(source.asFloatBuffer())
                .build()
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
