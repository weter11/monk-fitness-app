package com.monkfitness.app.character

import com.google.android.filament.Box
import com.google.android.filament.BufferObject
import com.google.android.filament.Engine
import com.google.android.filament.EntityManager
import com.google.android.filament.IndexBuffer
import com.google.android.filament.Material
import com.google.android.filament.MaterialInstance
import com.google.android.filament.MorphTargetBuffer
import com.google.android.filament.RenderableManager
import com.google.android.filament.Scene
import com.google.android.filament.SkinningBuffer
import com.google.android.filament.SurfaceOrientation
import com.google.android.filament.VertexBuffer
import com.google.android.filament.gltfio.MaterialProvider
import com.google.android.filament.gltfio.UbershaderProvider
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.IntBuffer

/**
 * The wardrobe: the eyes, the three haircuts and the garment, drawn from one appearance asset whose
 * skin is the body's own 34 joints.
 *
 * One renderable per part, and only the parts the appearance selects are in the scene, so the live
 * skinned renderable count is body 1 + muscles 2 + eyes 1 + at most one haircut + at most one garment
 * = 6. All of them read one skinning buffer, which the session fills once per frame with the palette it
 * already computed for the body: hair and cloth are the same skin, so they cost one extra upload, not
 * one per part. A change of appearance writes the material instances it moved and nothing else, which
 * is what keeps a steady frame free of writes.
 */
internal class AppearanceStage(
    private val engine: Engine,
    private val scene: Scene,
    private val provider: UbershaderProvider?,
    private val asset: AppearanceAsset,
    private val bodyJoints: List<String>
) {

    /** One part's GPU state. [shown] tracks the scene, so a steady frame touches no entity. */
    private class Part(
        val mesh: AppearancePart,
        val entity: Int,
        val instances: MutableList<MaterialInstance>,
        var morph: MorphTargetBuffer? = null,
        var shown: Boolean = false
    )

    private val renderableManager: RenderableManager = engine.renderableManager
    private val parts = ArrayList<Part>(asset.parts.size)
    private val hairInstances = LinkedHashMap<HairColor, MaterialInstance>()
    private val skinningBuffers = ArrayList<SkinningBuffer>(1)
    private val ownedInstances = ArrayList<MaterialInstance>(MATERIAL_COUNT)
    private val ownedBuffers = ArrayList<Any>(64)
    private val morphBuffers = ArrayList<MorphTargetBuffer>(asset.parts.size)
    private val uploads = ArrayList<Any>(32)

    private var apparelOpaque: MaterialInstance? = null

    /** The uploaded linen and iris maps; owned here so the stage's teardown frees them. */
    private var textures: CharacterTextures? = null
    private var eyeInstances: List<MaterialInstance> = emptyList()

    private var prepared = false
    private var destroyed = false
    /** Whether this rig's parts are in the scene; a cached body's wardrobe stays out of it. */
    private var attached = true
    private var morphology: Morphology = Morphology.NEUTRAL
    private var morphWeights: FloatArray? = null

    var hairStyle: HairStyle = HairStyle.NONE
        private set
    var hairColor: HairColor = HairColor.BRUNETTE
        private set
    var apparel: ApparelSet = ApparelSet.NONE
        private set
    var skinMode: SkinMode = SkinMode.OPAQUE
        private set
    var drawState: ApparelDraw = ApparelDraw.HIDDEN
        private set

    /** Why the wardrobe could not be built, or null when it drew. */
    var failure: String? = null
        private set

    /** Why a selected haircut or garment could not be shown, or null. */
    var refusal: String? = null
        private set

    /** What the provider could not give this stage — a sheen lobe, a clear coat — or empty. */
    val degraded = ArrayList<String>(2)

    /** Material-instance swaps and parameter writes; a steady frame must not move it. */
    var materialWrites: Int = 0
        private set

    /** Scene add/remove pairs; a steady frame must not move it. */
    var visibilityChanges: Int = 0
        private set

    /** Morph weight uploads; a steady setting must not move it. */
    var morphWrites: Int = 0
        private set

    /** Frames whose palette reached the wardrobe's skinning buffer. */
    var boneUploads: Long = 0
        private set

    /** Parts currently in the scene: the live skinned renderables this stage adds. */
    val liveParts: Int get() = parts.count { it.shown }

    /** Morph targets every part declares, or 0 when the asset carries none. */
    val morphTargets: Int get() = parts.maxOfOrNull { it.mesh.targets.size } ?: 0

    /**
     * Builds every part and the material instances the four appearance axes select between. Returns
     * the failure, or null when the wardrobe drew; a broken part tears the stage down and reports
     * itself rather than leaving a half-built scene behind.
     */
    fun prepare(): String? {
        if (prepared) return failure
        prepared = true
        val materialProvider = provider ?: run {
            failure = "the wardrobe has no material provider"
            return failure
        }
        if (asset.jointNames != bodyJoints) {
            failure = "the appearance asset skins ${asset.jointNames.size} joints that are not the body's"
            return failure
        }
        try {
            buildInstances(materialProvider)
            val shared = SkinningBuffer.Builder().boneCount(asset.jointNames.size).initialize().build(engine)
            skinningBuffers += shared
            for (mesh in asset.parts) buildPart(mesh, shared)
            morphWeights = FloatArray(morphTargets).takeIf { it.isNotEmpty() }
            showEyes()
            failure = null
        } catch (error: Throwable) {
            failure = "${error.javaClass.simpleName}: ${error.message.orEmpty()}".trim()
            android.util.Log.w("Wardrobe", "part build failed", error)
            destroy()
        }
        return failure
    }

    private fun buildInstances(materialProvider: UbershaderProvider) {
        for (color in HairColor.entries) {
            val instance = hairInstance(materialProvider, color)
            ownedInstances += instance
            hairInstances[color] = instance
        }

        val textureStore = CharacterTextures(engine)
        textures = textureStore
        val apparelSlots = asset.textures[APPAREL_MATERIAL] ?: MaterialTextureIndices()
        val opaque = materialProvider.createMaterialInstance(
            apparelKey(apparelSlots), intArrayOf(0, 0), "apparel", null
        ) ?: throw IllegalStateException("the provider has no material for the garment")
        // A map multiplies the factor, so a textured garment draws with a white factor and lets the
        // linen's own colour through; the flat colour is the fallback when the asset ships none.
        val authored = asset.materialFactors[APPAREL_MATERIAL]
        if (apparelSlots.baseColor >= 0) opaque.setParameter(BASE_COLOR, 1f, 1f, 1f, 1f)
        else authored?.baseColor?.let { rgba ->
            opaque.setParameter(BASE_COLOR, rgba[0], rgba[1], rgba[2], rgba.getOrElse(3) { 1f })
        } ?: opaque.setParameter(BASE_COLOR, APPAREL_RED, APPAREL_GREEN, APPAREL_BLUE, 1f)
        // Draw what the GLB authored: the shared config is the single source and the exporter writes
        // those factors into every preset, so there is no runtime override to drift out of sync.
        opaque.setParameter(METALLIC, authored?.metallic ?: APPAREL_METALLIC_FALLBACK)
        opaque.setParameter(ROUGHNESS, authored?.roughness ?: APPAREL_ROUGHNESS_FALLBACK)
        val sheenColor = authored?.sheenColor
        val sheenRoughness = authored?.sheenRoughness
        if (sheenColor != null && sheenRoughness != null && sheenColor.size >= 3) {
            setSheen(opaque, sheenColor[0], sheenColor[1], sheenColor[2], sheenRoughness)
        }
        bindSlots(opaque, apparelSlots, textureStore)
        ownedInstances += opaque
        apparelOpaque = opaque

        val eyeSlots = asset.textures[EYE_MATERIAL] ?: MaterialTextureIndices()
        val sclera = materialProvider.createMaterialInstance(
            eyeKey(clearCoat = false, texture = eyeSlots.baseColor >= 0), intArrayOf(0, 0), "eye", null
        ) ?: throw IllegalStateException("the provider has no material for the eye")
        sclera.setParameter(BASE_COLOR, 1f, 1f, 1f, 1f)
        sclera.setParameter(METALLIC, 0f)
        sclera.setParameter(ROUGHNESS, SCLERA_ROUGHNESS)
        bindSlots(sclera, eyeSlots, textureStore)
        ownedInstances += sclera
        val cornea = corneaInstance(materialProvider)
        ownedInstances += cornea
        eyeInstances = listOf(sclera, cornea)
    }

    /**
     * A hair colour. The sheen lobe is the point of the preset, but a provider without it must not cost
     * the character its hair: the base colour, roughness and a note in the readout are the fallback.
     */
    private fun hairInstance(materialProvider: UbershaderProvider, color: HairColor): MaterialInstance {
        val sheen = materialProvider.createMaterialInstance(hairKey(sheen = true), intArrayOf(0, 0), "hair-${color.id}", null)
        val instance = if (sheen != null && sheen.material.hasParameter(SHEEN_COLOR)) {
            sheen
        } else {
            sheen?.let { engine.destroyMaterialInstance(it) }
            degraded += "hair"
            materialProvider.createMaterialInstance(hairKey(sheen = false), intArrayOf(0, 0), "hair-${color.id}", null)
                ?: throw IllegalStateException("the provider has no material for hair")
        }
        instance.setParameter(BASE_COLOR, color.red, color.green, color.blue, 1f)
        instance.setParameter(METALLIC, METALLIC_FACTOR)
        instance.setParameter(ROUGHNESS, color.roughness)
        setSheen(instance, color.sheenRed, color.sheenGreen, color.sheenBlue, color.sheenRoughness)
        return instance
    }

    /** The iris disc's clear coat, or the glossiest plain permutation when the coat is unavailable. */
    private fun corneaInstance(materialProvider: UbershaderProvider): MaterialInstance {
        val coated = materialProvider.createMaterialInstance(
            eyeKey(clearCoat = true, blended = true), intArrayOf(0, 0), "cornea", null
        )
        val instance = if (coated != null && coated.material.hasParameter(CLEAR_COAT)) {
            coated
        } else {
            coated?.let { engine.destroyMaterialInstance(it) }
            degraded += "cornea"
            materialProvider.createMaterialInstance(
                eyeKey(clearCoat = false, blended = true), intArrayOf(0, 0), "cornea", null
            ) ?: throw IllegalStateException("the provider has no material for the cornea")
        }
        instance.setParameter(BASE_COLOR, 1f, 1f, 1f, CORNEA_ALPHA)
        instance.setParameter(METALLIC, 0f)
        instance.setParameter(ROUGHNESS, CORNEA_ROUGHNESS)
        if (instance.material.hasParameter(CLEAR_COAT)) {
            instance.setParameter(CLEAR_COAT, CORNEA_COAT)
            instance.setParameter(CLEAR_COAT_ROUGHNESS, CORNEA_COAT_ROUGHNESS)
        }
        return instance
    }

    private fun setSheen(instance: MaterialInstance, red: Float, green: Float, blue: Float, roughness: Float) {
        if (!instance.material.hasParameter(SHEEN_COLOR)) return
        instance.setParameter(SHEEN_COLOR, red, green, blue)
        if (instance.material.hasParameter(SHEEN_ROUGHNESS)) instance.setParameter(SHEEN_ROUGHNESS, roughness)
    }

    private fun buildPart(mesh: AppearancePart, shared: SkinningBuffer) {
        val drawn = mesh.primitives.map { primitive ->
            when (primitive.material) {
                EYE_MATERIAL -> eyeInstances.getOrNull(0) ?: throw IllegalStateException("no eye material")
                CORNEA_MATERIAL -> eyeInstances.getOrNull(1) ?: throw IllegalStateException("no cornea material")
                HAIR_MATERIAL -> hairInstances[HairColor.BRUNETTE] ?: throw IllegalStateException("no hair material")
                APPAREL_MATERIAL -> apparelOpaque ?: throw IllegalStateException("no garment material")
                else -> throw IllegalStateException("${mesh.name} names material ${primitive.material}")
            }
        }
        val supplies = buildSet {
            add(VertexBuffer.VertexAttribute.POSITION)
            add(VertexBuffer.VertexAttribute.UV0)
            add(VertexBuffer.VertexAttribute.UV1)
            add(VertexBuffer.VertexAttribute.COLOR)
            add(VertexBuffer.VertexAttribute.TANGENTS)
            add(VertexBuffer.VertexAttribute.BONE_INDICES)
            add(VertexBuffer.VertexAttribute.BONE_WEIGHTS)
        }
        for ((index, instance) in drawn.withIndex()) {
            val missing = instance.material.requiredAttributes - supplies
            if (missing.isNotEmpty()) {
                throw IllegalStateException(
                    "${mesh.name}'s material $index needs $missing, the part supplies $supplies"
                )
            }
        }

        val vertexBuffer = vertexBuffer(mesh)
        val indexBuffers = mesh.primitives.map { indexBuffer(it.indices) }
        val entity = EntityManager.get().create()
        // A scene entity without a transform reads an unset component on every frame.
        engine.transformManager.create(entity)
        val part = Part(mesh, entity, drawn.toMutableList())
        parts += part
        val morph = buildMorphTargets(part)
        // Only the garment takes part in the shadow pass: it is the surface the key light has to fall
        // across for the folds to read, and it casts onto the floor the body's own quad carries. Eyes
        // and hair stay out of it, so a cornea never draws a hard edge across the cheek.
        val shaded = mesh.primitives.any { it.material == APPAREL_MATERIAL }

        val builder = RenderableManager.Builder(mesh.primitives.size)
            .boundingBox(boxOf(mesh.bounds))
            .culling(false)
            .castShadows(shaded)
            .receiveShadows(shaded)
            // A skinned renderable is DYNAMIC to Filament even though only the GPU moves the
            // vertices: the engine refuses skinning on STATIC geometry.
            .geometryType(RenderableManager.Builder.GeometryType.DYNAMIC)
        for ((index, primitive) in mesh.primitives.withIndex()) {
            builder.geometry(
                index, RenderableManager.PrimitiveType.TRIANGLES,
                vertexBuffer, indexBuffers[index], 0, primitive.indices.size
            )
            builder.material(index, drawn[index])
        }
        builder.enableSkinningBuffers(true).skinning(shared, asset.jointNames.size, 0)
        if (morph != null) builder.morphing(morph)
        builder.build(engine, entity)
        val renderable = engine.renderableManager.getInstance(entity)
        engine.renderableManager.setCastShadows(renderable, shaded)
        engine.renderableManager.setReceiveShadows(renderable, shaded)
    }

    /** The part's AABB in Filament's centre-and-half-extent form; a zero extent is refused. */
    private fun boxOf(bounds: FloatArray): Box = Box(
        (bounds[0] + bounds[3]) * 0.5f,
        (bounds[1] + bounds[4]) * 0.5f,
        (bounds[2] + bounds[5]) * 0.5f,
        maxOf((bounds[3] - bounds[0]) * 0.5f, 1e-3f),
        maxOf((bounds[4] - bounds[1]) * 0.5f, 1e-3f),
        maxOf((bounds[5] - bounds[2]) * 0.5f, 1e-3f)
    )

    private fun buildMorphTargets(part: Part): MorphTargetBuffer? {
        val mesh = part.mesh
        if (mesh.targets.isEmpty()) return null
        val buffer = MorphTargetBuffer.Builder()
            .vertexCount(mesh.vertexCount)
            .count(mesh.targets.size)
            .withPositions()
            .build(engine)
        // glTF targets are deltas from the base position, and the ubershader adds them.
        for ((index, deltas) in mesh.targets.withIndex()) {
            // the count is vertices: the buffer is sized in vertices and the array carries three floats each
            buffer.setPositionsAt(engine, index, deltas, mesh.vertexCount)
        }
        morphBuffers += buffer
        part.morph = buffer
        return buffer
    }

    private fun vertexBuffer(mesh: AppearancePart): VertexBuffer {
        // Filament carries a normal as the tangent frame's quaternion, not as its own attribute.
        val streams = ArrayList<Stream>(6)
        streams += Stream(VertexBuffer.VertexAttribute.POSITION, VertexBuffer.AttributeType.FLOAT3, false, floatBytes(mesh.positions))
        val uvBytes = floatBytes(mesh.uvs)
        streams += Stream(VertexBuffer.VertexAttribute.UV0, VertexBuffer.AttributeType.FLOAT2, false, uvBytes)
        // A lit permutation may declare a second texture set and a vertex tint it does not sample.
        // Both are supplied neutrally — the set carries no pattern and no per-vertex tint — so the
        // wardrobe binds instead of being refused for channels the asset has nothing to put there.
        streams += Stream(VertexBuffer.VertexAttribute.UV1, VertexBuffer.AttributeType.FLOAT2, false, uvBytes)
        streams += Stream(
            VertexBuffer.VertexAttribute.COLOR, VertexBuffer.AttributeType.UBYTE4, true,
            mesh.colours ?: ByteArray(mesh.vertexCount * 4) { 0xFF.toByte() }
        )
        // The tangent frame is derived rather than generated: a sheen lobe reads the material's own
        // basis, and a permutation that wants it must not be refused for a missing attribute.
        streams += Stream(
            VertexBuffer.VertexAttribute.TANGENTS, VertexBuffer.AttributeType.SHORT4, true,
            quatBytes(mesh.normals, mesh.vertexCount)
        )
        streams += Stream(
            VertexBuffer.VertexAttribute.BONE_INDICES, VertexBuffer.AttributeType.USHORT4, false,
            ushortBytes(mesh.joints)
        )
        streams += Stream(
            VertexBuffer.VertexAttribute.BONE_WEIGHTS, VertexBuffer.AttributeType.FLOAT4, false,
            floatBytes(mesh.weights)
        )
        val builder = VertexBuffer.Builder()
            .vertexCount(mesh.vertexCount)
            .bufferCount(streams.size)
            .enableBufferObjects(true)
        for ((index, stream) in streams.withIndex()) {
            builder.attribute(stream.attribute, index, stream.type)
            if (stream.normalized) builder.normalized(stream.attribute)
        }
        val vertexBuffer = builder.build(engine)
        for ((index, stream) in streams.withIndex()) {
            val objectBuffer = BufferObject.Builder()
                .size(stream.bytes.size)
                .bindingType(BufferObject.BindingType.VERTEX)
                .build(engine)
            vertexBuffer.setBufferObjectAt(engine, index, objectBuffer)
            ownedBuffers += objectBuffer
            upload(objectBuffer, stream.bytes)
        }
        ownedBuffers += vertexBuffer
        return vertexBuffer
    }

    /**
     * One upload descriptor per stream. Filament reads the bytes until the driver has consumed them,
     * so the descriptor stays reachable for as long as the buffer object does.
     */
    private fun upload(target: BufferObject, bytes: ByteArray) {
        val upload = direct(bytes)
        uploads += upload
        target.setBuffer(engine, upload, 0, bytes.size)
    }

    private fun indexBuffer(indices: IntArray): IndexBuffer {
        val buffer = IndexBuffer.Builder()
            .indexCount(indices.size)
            .bufferType(IndexBuffer.Builder.IndexType.UINT)
            .build(engine)
        val upload = intBuffer(indices)
        uploads += upload
        // the count is indices, not bytes: Filament multiplies by the index width itself
        buffer.setBuffer(engine, upload, 0, indices.size)
        ownedBuffers += buffer
        return buffer
    }

    /** The eyes always draw: they are part of the character, not a garment that can be taken off. */
    private fun showEyes() {
        for (part in parts) {
            if (part.mesh.name == EYES_PART) setShown(part, true)
        }
    }

    /** Swaps the styles' meshes and the colour's instances; returns whether anything was written. */
    fun applyHair(style: HairStyle, color: HairColor): Boolean {
        val meshName = style.meshName
        val target = meshName?.let { name -> parts.firstOrNull { it.mesh.name == name } }
        if (meshName != null && target == null) {
            refusal = "the appearance asset has no $meshName"
            return false
        }
        val instance = hairInstances[color] ?: return false
        var wrote = false
        for (part in parts) {
            if (!part.mesh.name.startsWith(HAIR_PREFIX)) continue
            val show = part === target
            if (show && swapInstances(part, instance)) wrote = true
            if (part.shown != show) {
                setShown(part, show)
                wrote = true
            }
        }
        hairStyle = style
        hairColor = color
        return wrote
    }

    /** Shows the garment set, or hides it with [ApparelSet.NONE]; returns whether anything was written. */
    fun applyApparel(set: ApparelSet): Boolean {
        val meshName = set.meshName
        val target = meshName?.let { name -> parts.firstOrNull { it.mesh.name == name } }
        if (meshName != null && target == null) {
            refusal = "the appearance asset has no $meshName"
            return false
        }
        apparel = set
        return resolveApparelDraw()
    }

    /**
     * Re-reads the garment's draw state from the muscle switchboard. Called with the skin mode every
     * frame and with a new garment set on a chip; only a state that actually moved reaches the GPU.
     */
    fun applyXray(mode: SkinMode): Boolean {
        if (mode == skinMode) return false
        skinMode = mode
        return resolveApparelDraw()
    }

    private fun resolveApparelDraw(): Boolean {
        val next = apparelDraw(apparel, skinMode)
        if (next == drawState) return false
        drawState = next
        val instance = if (next == ApparelDraw.OPAQUE) apparelOpaque else null
        var wrote = false
        for (part in parts) {
            if (!part.mesh.name.startsWith(APPAREL_PREFIX)) continue
            val show = next != ApparelDraw.HIDDEN && part.mesh.name == apparel.meshName
            if (show && instance != null && swapInstances(part, instance)) wrote = true
            if (part.shown != show) {
                setShown(part, show)
                wrote = true
            }
        }
        return wrote
    }

    /** Points every primitive of [part] at [instance]; true when at least one moved. */
    private fun swapInstances(part: Part, instance: MaterialInstance): Boolean {
        val renderable = renderableManager.getInstance(part.entity)
        if (renderable == 0) return false
        var wrote = false
        for (index in part.instances.indices) {
            if (part.instances[index] === instance) continue
            renderableManager.setMaterialInstanceAt(renderable, index, instance)
            part.instances[index] = instance
            materialWrites++
            wrote = true
        }
        return wrote
    }

    /**
     * Writes the morphology into every part's morph target buffer: the garment is swept at the body's
     * own radius plus a clearance, so the weights that grow the skin grow the cloth by as much.
     */
    fun setMorphology(next: Morphology): Boolean {
        if (next == morphology) return false
        val weights = morphWeights ?: return false
        if (parts.none { it.mesh.targets.isNotEmpty() }) return false
        next.writeWeights(weights, weights.size)
        for (part in parts) {
            if (part.mesh.targets.isEmpty()) continue
            val renderable = renderableManager.getInstance(part.entity)
            if (renderable != 0) renderableManager.setMorphWeights(renderable, weights, 0)
        }
        morphology = next
        morphWrites++
        return true
    }

    /** Uploads the per-frame pose-driven morph slots (arm_lowered + PSD flexion/muscle targets). */
    fun setPoseMorphs(weights: FloatArray): Boolean {
        if (destroyed || parts.none { it.mesh.targets.isNotEmpty() }) return false
        for (part in parts) {
            if (part.mesh.targets.isEmpty()) continue
            val renderable = renderableManager.getInstance(part.entity)
            if (renderable != 0) renderableManager.setMorphWeights(renderable, weights, 0)
        }
        return true
    }

    /**
     * Uploads the body's palette — the same matrices the skinned body was just given — to the one
     * skinning buffer every part reads. One upload per frame whatever the wardrobe is wearing.
     */
    fun uploadBones(bones: FloatBuffer, jointCount: Int): Boolean {
        if (destroyed || parts.none { it.shown }) return false
        val buffer = skinningBuffers.firstOrNull() ?: return false
        if (jointCount != asset.jointNames.size) return false
        bones.rewind()
        buffer.setBonesAsMatrices(engine, bones, jointCount, 0)
        boneUploads++
        return true
    }

    private fun setShown(part: Part, show: Boolean) {
        if (part.shown == show) return
        part.shown = show
        // A detached rig remembers what it wants drawn and writes nothing to the scene it is not in.
        if (!attached) return
        if (show) scene.addEntity(part.entity) else scene.remove(part.entity)
        visibilityChanges++
    }

    /**
     * Takes every part this rig shows out of the scene without changing what it wants drawn, so a
     * cached body neither appears beside the live one nor loses the look it was wearing.
     */
    fun detach() {
        if (destroyed || !attached) return
        for (part in parts) if (part.shown) scene.remove(part.entity)
        attached = false
    }

    /** Puts the parts back exactly as they were left, and nothing else. */
    fun attach() {
        if (destroyed || attached) return
        for (part in parts) if (part.shown) scene.addEntity(part.entity)
        attached = true
    }

    /**
     * Frees the wardrobe: the parts leave the scene, their renderables go, and only then the buffers
     * those renderables were drawn from.
     *
     * [morphBuffers] is the sole owner of the morph target buffers. A part holds the same object, so
     * freeing it per part as well destroys one handle twice — a `use-after-free of Handle` panic on
     * the second call, not a leak to be tidy about.
     */
    fun destroy() {
        if (destroyed) return
        destroyed = true
        for (part in parts) {
            if (part.shown && attached) scene.remove(part.entity)
            part.shown = false
            part.morph = null
            if (part.entity != 0) engine.destroyEntity(part.entity)
        }
        parts.clear()
        for (buffer in morphBuffers) engine.destroyMorphTargetBuffer(buffer)
        morphBuffers.clear()
        for (buffer in ownedBuffers) {
            when (buffer) {
                is VertexBuffer -> engine.destroyVertexBuffer(buffer)
                is IndexBuffer -> engine.destroyIndexBuffer(buffer)
                is BufferObject -> engine.destroyBufferObject(buffer)
            }
        }
        ownedBuffers.clear()
        uploads.clear()
        for (buffer in skinningBuffers) engine.destroySkinningBuffer(buffer)
        skinningBuffers.clear()
        for (instance in ownedInstances) engine.destroyMaterialInstance(instance)
        ownedInstances.clear()
        textures?.destroy()
        textures = null
        hairInstances.clear()
        eyeInstances = emptyList()
        apparelOpaque = null
    }

    private fun hairKey(sheen: Boolean): MaterialProvider.MaterialKey = MaterialProvider.MaterialKey().apply {
        hasVertexColors = false
        doubleSided = true
        hasSheen = sheen
    }

    private fun apparelKey(slots: MaterialTextureIndices = MaterialTextureIndices()): MaterialProvider.MaterialKey =
        MaterialProvider.MaterialKey().apply {
            // The tunic/trousers/sash colours are per-vertex tints over one neutral linen weave, so the
            // single garment material has to sample COLOR_0.
            hasVertexColors = true
            doubleSided = true
            hasSheen = true
            if (slots.baseColor >= 0) {
                hasBaseColorTexture = true
                baseColorUV = 0
            }
            if (slots.normal >= 0) {
                hasNormalTexture = true
                normalUV = 0
            }
            if (slots.metallicRoughness >= 0) {
                hasMetallicRoughnessTexture = true
                metallicRoughnessUV = 0
            }
        }

    private fun eyeKey(clearCoat: Boolean, texture: Boolean = false, blended: Boolean = false): MaterialProvider.MaterialKey =
        MaterialProvider.MaterialKey().apply {
            hasVertexColors = true
            doubleSided = false
            hasClearCoat = clearCoat
            // 2 is BLEND. The cornea is a shell over the painted iris: opaque it whitewashes the eye.
            if (blended) alphaMode = 2
            if (texture) {
                hasBaseColorTexture = true
                baseColorUV = 0
            }
        }

    /**
     * Uploads and binds the maps [slots] names. A map that fails to decode is a fallback, not a
     * failure: the garment keeps its flat colour and the readout says which slot degraded.
     */
    private fun bindSlots(instance: MaterialInstance, slots: MaterialTextureIndices, store: CharacterTextures) {
        if (!slots.any) return
        val bindings = arrayOf(
            Triple("baseColorMap", slots.baseColor, true),
            Triple("normalMap", slots.normal, false),
            Triple("metallicRoughnessMap", slots.metallicRoughness, false)
        )
        for ((name, image, srgb) in bindings) {
            if (image < 0 || image >= asset.images.size) continue
            try {
                val decoded = CharacterImage.decode(asset.images[image])
                val texture = store.upload(decoded, srgb)
                if (!store.bind(instance, name, texture)) {
                    degraded += name
                    android.util.Log.w("AppearanceStage", "$name binding was rejected by the material")
                }
            } catch (error: Throwable) {
                degraded += name
                android.util.Log.w("AppearanceStage", "$name upload failed", error)
            }
        }
    }

    private class Stream(
        val attribute: VertexBuffer.VertexAttribute,
        val type: VertexBuffer.AttributeType,
        val normalized: Boolean,
        val bytes: ByteArray
    )

    private companion object {
        const val EYES_PART = "Eyes"
        const val HAIR_PREFIX = "Hair_"
        const val APPAREL_PREFIX = "Apparel"
        const val EYE_MATERIAL = "Eye"
        const val CORNEA_MATERIAL = "Cornea"
        const val HAIR_MATERIAL = "Hair"
        const val APPAREL_MATERIAL = "Apparel"

        const val BASE_COLOR = "baseColorFactor"
        const val METALLIC = "metallicFactor"
        const val ROUGHNESS = "roughnessFactor"
        const val SHEEN_COLOR = "sheenColorFactor"
        const val SHEEN_ROUGHNESS = "sheenRoughnessFactor"
        const val CLEAR_COAT = "clearCoatFactor"
        const val CLEAR_COAT_ROUGHNESS = "clearCoatRoughnessFactor"

        const val METALLIC_FACTOR = 0f

        const val APPAREL_RED = 0.09f
        const val APPAREL_GREEN = 0.11f
        const val APPAREL_BLUE = 0.15f
        /** Fallbacks for a legacy GLB with no authored factors; the shipped assets carry its own. */
        const val APPAREL_METALLIC_FALLBACK = 0.0f
        const val APPAREL_ROUGHNESS_FALLBACK = 0.96f

        /** The skin's own X-ray alpha: a garment at a different alpha would read as a second layer. */

        const val SCLERA_ROUGHNESS = 0.45f
        const val CORNEA_ROUGHNESS = 0.06f
        const val CORNEA_ALPHA = 0.15f
        const val CORNEA_COAT = 1.0f
        const val CORNEA_COAT_ROUGHNESS = 0.03f

        /** Four hair colours, an opaque and a blended garment, a sclera and a cornea. */
        const val MATERIAL_COUNT = 8

        fun floatBytes(values: FloatArray): ByteArray {
            val buffer = ByteBuffer.allocate(values.size * 4).order(ByteOrder.nativeOrder())
            buffer.asFloatBuffer().put(values)
            return buffer.array()
        }

        fun ushortBytes(values: IntArray): ByteArray {
            val buffer = ByteBuffer.allocate(values.size * 2).order(ByteOrder.nativeOrder())
            for (value in values) buffer.putShort(value.toShort())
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

        fun intBuffer(values: IntArray): IntBuffer {
            val ints = ByteBuffer.allocateDirect(values.size * 4).order(ByteOrder.nativeOrder()).asIntBuffer()
            ints.put(values)
            ints.rewind()
            return ints
        }

        fun direct(bytes: ByteArray): ByteBuffer =
            ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder()).put(bytes).apply { rewind() }
    }
}
