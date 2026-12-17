package com.monkfitness.app.character

import com.google.android.filament.Box
import com.google.android.filament.BufferObject
import com.google.android.filament.Engine
import com.google.android.filament.EntityManager
import com.google.android.filament.IndexBuffer
import com.google.android.filament.MaterialInstance
import com.google.android.filament.RenderableManager
import com.google.android.filament.Scene
import com.google.android.filament.SkinningBuffer
import com.google.android.filament.SurfaceOrientation
import com.google.android.filament.VertexBuffer
import com.google.android.filament.gltfio.MaterialProvider
import com.google.android.filament.gltfio.UbershaderProvider
import com.monkfitness.app.anatomy.AnatomyFrame
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * One partition's exported skin: its GLB bytes and the palette that drives it, under the label its
 * diagnostics use. The label is the only identity the renderer holds, so no muscle or layer type
 * crosses this seam.
 */
internal class MuscleLayerAsset(
    val label: String,
    val bytes: ByteArray,
    val skinner: MuscleLayerSkinner
)

/**
 * The authored muscle layers: one merged skinned renderable per partition, driven by the same palette
 * the body uploads followed by one bone per helper, so a solved path moves the mesh without touching
 * a vertex on the CPU.
 *
 * A partition's sections are concatenated into one vertex buffer and two index buffers — the belly
 * range and its tendon ends — so the scene holds two skinned renderables, each drawn as two
 * primitives of one skin, and each partition uploads one bone buffer per frame. The two primitives
 * differ only in the material instance they draw under, which is how the tendon ends answer light
 * differently from the belly. Sections stay addressable by their slice: hiding one zeroes its four
 * skin weights, so the GPU sends every vertex of it to the origin in every pose, and showing it
 * restores the authored weights — both only when the mask actually changes; a selection rewrites the
 * vertex colour of the two affected sections and nothing else.
 * Sections are addressed by index into the keys handed in, and each key names the asset that carries
 * it, so no muscle identity, side or solve verdict crosses into this class.
 */
internal class MuscleLayerStage(
    private val engine: Engine,
    private val scene: Scene,
    private val provider: UbershaderProvider?,
    assets: List<MuscleLayerAsset>,
    sectionKeys: List<String>,
    sectionAssets: IntArray
) {

    private val layers: Array<Layer> = Array(assets.size) { Layer(assets[it]) }

    private val keys: List<String> = sectionKeys.toList()

    /** Which asset carries each section, and its slice inside that asset's merged buffer. */
    private val sectionLayer: IntArray
    private val sectionLocal: IntArray

    /** The keys each asset carries, in the frame's own section order. */
    private val layerKeys: Array<Array<String>>

    /** Every global section of each asset, in the order its slice occupies. */
    private val layerSections: Array<IntArray>

    /** One mask bit and one highlight per section; the merged renderable carries both in geometry. */
    val state = MuscleSectionState(keys.size)

    private val renderableManager: RenderableManager = engine.renderableManager

    private var prepared = false

    /** True once the buffers are freed, so a second teardown cannot touch native handles twice. */
    private var destroyed = false

    /** Whether this rig's partitions are in the scene; a cached body's layers stay out of it. */
    private var attached = true

    /** Sections the loaded partitions publish between them; the readout's `mesh total`. */
    var renderableCount: Int = 0
        private set

    /** Partitions whose merged renderable exists; a failed asset drops the count by one. */
    val livePartitions: Int get() = layers.count { it.entities.isNotEmpty() }

    /** Frames whose palettes reached the GPU; a frozen counter means the upload never ran. */
    var skinUploads: Long = 0
        private set

    /** Mask-driven weight rewrites; a steady frame must not move it. */
    var weightWrites: Int = 0
        private set

    /** Selection-driven colour rewrites; a steady frame must not move it. */
    var colorWrites: Int = 0
        private set

    /** Contraction-driven position rewrites; a steady pose must not move it. */
    var contractionWrites: Int = 0
        private set

    /** Why an asset could not be built, or null when every partition loaded. */
    var failure: String? = null
        private set

    /** Why a selection cannot tint its section, or null when the highlight is live. */
    var highlightError: String? = null
        private set

    /** True while the selected section's colour is the highlight's. */
    var highlightApplied: Boolean = false
        private set

    init {
        require(assets.isNotEmpty()) { "the layer needs at least one asset" }
        require(sectionAssets.size == keys.size) { "$sectionAssets marks ${keys.size} sections" }
        // Two instances under one key would tie one instance's mask to another's draw.
        require(keys.toSet().size == keys.size) { "two instances share a section: $keys" }
        sectionLayer = IntArray(keys.size)
        sectionLocal = IntArray(keys.size)
        val counts = IntArray(assets.size)
        for (section in keys.indices) {
            val layer = sectionAssets[section]
            require(layer in assets.indices) { "section $section names asset $layer of ${assets.size}" }
            sectionLayer[section] = layer
            sectionLocal[section] = counts[layer]
            counts[layer]++
        }
        for (index in assets.indices) {
            require(counts[index] > 0) { "asset ${assets[index].label} carries no section" }
        }
        val collected = Array(assets.size) { index -> ArrayList<String>(counts[index]) }
        val sections = Array(assets.size) { index -> ArrayList<Int>(counts[index]) }
        for (section in keys.indices) {
            collected[sectionLayer[section]] += keys[section]
            sections[sectionLayer[section]] += section
        }
        layerKeys = Array(assets.size) { index -> collected[index].toTypedArray() }
        layerSections = Array(assets.size) { index -> sections[index].toIntArray() }
    }

    /** Which partitions the highlight move in progress dirtied, so each uploads its colours once. */
    private val dirtyLayers = BooleanArray(layers.size)

    /** Which partitions a contraction weight dirtied, so each uploads its positions once. */
    private val dirtyGeometry = BooleanArray(layers.size)

    /** The local sections each partition must re-upload this frame, and how many of them. */
    private val dirtySections = Array(layers.size) { IntArray(sectionLocal.size) }
    private val dirtyCounts = IntArray(layers.size)

    private val highlightSelection = MuscleHighlightSelection(keys.size, object : MuscleHighlightTarget {
        override fun setHighlight(section: Int, level: MuscleHighlightLevel): Boolean {
            val index = sectionLayer[section]
            val colours = layers[index].colours ?: return false
            if (!colours.setHighlight(sectionLocal[section], level)) return false
            dirtyLayers[index] = true
            return true
        }
    })

    /** How many sections the last frame showed. */
    val visibleCount: Int get() = state.shownCount

    /** Sections carrying a role; the readout's `highlighted n`. */
    val highlightedCount: Int get() = highlightSelection.highlighted

    /**
     * Builds one merged renderable per partition. Returns the failures joined, or null when both
     * skins draw; a refusal is per asset and leaves the other one live.
     */
    fun prepare(): String? {
        if (prepared) return failure
        prepared = true
        val materialProvider = provider ?: run {
            for (index in layers.indices) layers[index].failure = "the layer has no material provider"
            return publishFailures()
        }
        for (index in layers.indices) load(index, materialProvider)
        renderableCount = layers.filter { it.entities.isNotEmpty() }.sumOf { it.slices.size }
        return publishFailures()
    }

    /**
     * Skins one solved frame into each partition's buffer and uploads it once per partition. [body]
     * is the rig's own bone matrices; each partition's helpers follow them, so one frame drives both
     * skins.
     */
    fun skin(frame: AnatomyFrame, body: FloatArray): Boolean {
        var uploaded = false
        for (index in layers.indices) {
            val layer = layers[index]
            val buffer = layer.skinningBuffer ?: continue
            layer.skinner.write(frame, body, layer.matrices)
            layer.palette.clear()
            layer.palette.put(layer.matrices)
            layer.palette.rewind()
            buffer.setBonesAsMatrices(engine, layer.palette, layer.jointCount, 0)
            uploaded = true
        }
        if (uploaded) skinUploads++
        return uploaded
    }

    /**
     * Applies this frame's contraction weights, one per section, and uploads each partition's merged
     * position stream once.
     *
     * The weights come from the solved joint angles, never from the pose intent, and each section's
     * slice is rebuilt from the export's own vertices, so a weight that returns to zero restores the
     * authored surface exactly rather than leaving a residue. A section whose weight did not move
     * rewrites nothing, so a held pose uploads nothing at all.
     */
    fun setContractions(weights: FloatArray): Int {
        if (destroyed) return 0
        for (index in dirtyGeometry.indices) {
            dirtyGeometry[index] = false
            dirtyCounts[index] = 0
        }
        var writes = 0
        val count = minOf(weights.size, keys.size)
        for (section in 0 until count) {
            val layerIndex = sectionLayer[section]
            val geometry = layers[layerIndex].geometry ?: continue
            if (!geometry.setWeight(sectionLocal[section], weights[section])) continue
            dirtyGeometry[layerIndex] = true
            dirtySections[layerIndex][dirtyCounts[layerIndex]++] = sectionLocal[section]
            writes++
        }
        for (index in dirtyGeometry.indices) {
            if (!dirtyGeometry[index]) continue
            uploadPositions(layers[index], dirtySections[index], dirtyCounts[index])
        }
        return writes
    }

    /** Hides or shows one section; only a changed mask rewrites its weights. */
    fun setShown(section: Int, on: Boolean) {
        if (!state.show(section, on)) return
        val index = sectionLayer[section]
        val layer = layers[index]
        val weights = layer.weights ?: return
        if (!weights.setHidden(sectionLocal[section], hidden = !on)) return
        uploadStream(layer, BONE_WEIGHTS_SLOT, floatBytes(weights.weights))
        weightWrites++
        applyMask(index)
    }

    /**
     * Applies this frame's highlight plan and records the section a manual pick owns. Only a section
     * whose role moved rewrites its colour slice, and each partition uploads once, so a steady frame
     * writes nothing. Returns the sections whose tint moved.
     */
    fun setHighlights(plan: MuscleHighlightPlan, selected: Int = MuscleSectionState.NO_SECTION): Int {
        for (index in dirtyLayers.indices) dirtyLayers[index] = false
        val writes = highlightSelection.apply(plan)
        for (index in dirtyLayers.indices) {
            if (!dirtyLayers[index]) continue
            val colours = layers[index].colours ?: continue
            uploadStream(layers[index], COLOR_SLOT, colours.colours)
            colorWrites++
        }
        state.select(if (selected >= 0 && selected < keys.size) selected else MuscleSectionState.NO_SECTION)
        highlightApplied = highlightSelection.highlighted > 0
        return writes
    }

    /** The role [section]'s colour slice currently carries; the readout reads it back off the stage. */
    fun highlightLevel(section: Int): MuscleHighlightLevel =
        if (section in keys.indices) highlightSelection.levelOf(section) else MuscleHighlightLevel.NONE

    /**
     * The nearest drawn section along [ray], or `-1` on a miss. A hidden section is out of the mask, so
     * a tap cannot see through the layer it toggled off, and each partition answers from its own
     * palette — one frame of pose, two skins.
     */
    fun pick(ray: PickRay): Int {
        // Before the first skin upload the palettes are still zeros, which would collapse every section
        // onto the origin and answer a pick nobody could see.
        if (destroyed || skinUploads == 0L) return MuscleSectionState.NO_SECTION
        var best = MuscleSectionState.NO_SECTION
        var bestDistance = Float.MAX_VALUE
        for (index in layers.indices) {
            val layer = layers[index]
            val picker = layer.picker ?: continue
            val globals = layerSections[index]
            val hit = picker.pick(ray, layer.matrices) { local -> state.draws(globals[local]) } ?: continue
            if (hit.distance < bestDistance) {
                bestDistance = hit.distance
                best = globals[hit.section]
            }
        }
        return best
    }

    fun hideAll() {
        for (section in keys.indices) setShown(section, false)
        setHighlights(MuscleHighlightPlan.NONE)
    }

    /**
     * Takes the partitions out of the scene without touching their buffers, masks or palette: a
     * cached body must not draw beside the live one, and must draw the same sections when it returns.
     */
    fun detach() {
        if (destroyed || !attached) return
        for (layer in layers) if (layer.entities.isNotEmpty()) scene.removeEntities(layer.entities)
        attached = false
    }

    fun attach() {
        if (destroyed || attached) return
        for (layer in layers) if (layer.entities.isNotEmpty()) scene.addEntities(layer.entities)
        attached = true
    }

    /** Skips a partition's draw when every one of its sections is hidden. */
    private fun applyMask(index: Int) {
        val layer = layers[index]
        if (layer.entities.isEmpty()) return
        var shown = false
        for (section in layerSections[index]) {
            if (state.draws(section)) {
                shown = true
                break
            }
        }
        renderableManager.setLayerMask(renderableManager.getInstance(layer.entities[0]), LAYER_BIT, if (shown) LAYER_BIT else 0)
    }

    /** Drains the render thread, then releases each partition's buffers, instance and skin. */
    fun destroy() {
        if (destroyed) return
        destroyed = true
        // A queued frame referencing a freed instance or buffer is a native crash inside FEngine::loop.
        engine.flushAndWait()
        // No colour upload here: the buffers are about to be freed, and a write queued after the drain
        // would be the one crash this teardown order exists to prevent.
        highlightApplied = false
        for (index in layers.indices) {
            val layer = layers[index]
            if (layer.entities.isNotEmpty() && attached) scene.removeEntities(layer.entities)
            for (entity in layer.entities) if (entity != 0) engine.destroy(entity)
            layer.entities = IntArray(0)
            layer.material?.let { engine.destroyMaterialInstance(it) }
            layer.material = null
            layer.tendonMaterial?.let { engine.destroyMaterialInstance(it) }
            layer.tendonMaterial = null
            for (buffer in layer.bufferObjects) engine.destroyBufferObject(buffer)
            layer.bufferObjects.clear()
            layer.vertexBuffer?.let { engine.destroy(it) }
            layer.vertexBuffer = null
            layer.indexBuffer?.let { engine.destroy(it) }
            layer.indexBuffer = null
            layer.tendonIndexBuffer?.let { engine.destroy(it) }
            layer.tendonIndexBuffer = null
            layer.skinningBuffer?.let { engine.destroySkinningBuffer(it) }
            layer.skinningBuffer = null
            layer.geometry = null
            layer.positionUploads = null
            layer.positionFloats = null
            layer.jointCount = 0
            layer.matrices = FloatArray(0)
        }
        renderableCount = 0
        state.hideAll()
        highlightApplied = false
    }

    private fun load(index: Int, materialProvider: UbershaderProvider) {
        val layer = layers[index]
        var shared: SkinningBuffer? = null
        try {
            val mesh = MuscleMeshAsset.read(layer.bytes)
            layer.jointCount = mesh.jointCount
            require(layer.jointCount == layer.skinner.paletteCount) {
                "${layer.label} skins ${layer.jointCount} joints, its palette has ${layer.skinner.paletteCount}"
            }
            val byName = HashMap<String, MuscleSectionMesh>(mesh.sections.size * 2)
            for (section in mesh.sections) {
                if (byName.put(section.name, section) != null) {
                    throw IllegalStateException("${layer.label} names two sections ${section.name}")
                }
            }
            val ordered = layerKeys[index].map { key ->
                byName[key] ?: throw IllegalStateException("${layer.label} has no section named $key")
            }
            val layout = MuscleSectionLayout.of(ordered)

            val belly = instanceFor(materialProvider, layer.label, MUSCLE_ROUGHNESS)
            layer.material = belly
            val tendon = instanceFor(materialProvider, "${layer.label}-tendon", TENDON_ROUGHNESS)
            layer.tendonMaterial = tendon

            shared = SkinningBuffer.Builder()
                .boneCount(mesh.jointCount)
                .initialize()
                .build(engine)
            layer.skinningBuffer = shared

            layer.slices = layout.slices
            layer.bindPositions = mergedPositions(ordered, layout)
            val sectionWeights = MuscleSectionWeights(mergedWeights(ordered, layout), layout.slices)
            layer.weights = sectionWeights
            layer.joints = mergedJoints(ordered, layout)
            val authored = mergedColours(ordered, layout)
            layer.colours = MuscleSectionColors(authored, layout.slices)
            layer.geometry = MuscleSectionGeometry(
                bind = layer.bindPositions,
                normals = mergedNormals(ordered, layout),
                bellyness = bellynessOf(authored),
                slices = layout.slices
            )

            val entity = EntityManager.get().create()
            layer.entities = intArrayOf(entity)
            layer.vertexBuffer = buildVertexBuffer(ordered, layout, layer)
            val bellyIndices = mergedIndices(ordered, layout, tendon = false)
            layer.bellyIndices = bellyIndices
            val bellyBuffer = indexBuffer(bellyIndices, layer)
            layer.indexBuffer = bellyBuffer
            val tendonIndices = mergedIndices(ordered, layout, tendon = true)
            layer.tendonIndices = tendonIndices
            // The picker reads the same three arrays the vertex buffer was filled from, so a tap and a
            // draw can never disagree about where a section is.
            layer.picker = MuscleSectionPicker(
                positions = layer.bindPositions,
                joints = layer.joints,
                weights = sectionWeights.weights,
                bellyIndices = bellyIndices,
                tendonIndices = tendonIndices,
                slices = layout.slices
            )

            // A scene entity without a transform reads an unset component on every frame.
            engine.transformManager.create(entity)
            val primitives = if (tendonIndices.isEmpty()) 1 else 2
            val builder = RenderableManager.Builder(primitives)
                .boundingBox(boxOf(layer.bindPositions))
                .culling(false)
                .castShadows(false)
                .receiveShadows(false)
                // A skinned renderable is DYNAMIC to Filament even though only the GPU moves the
                // vertices: the engine refuses skinning on STATIC geometry.
                .geometryType(RenderableManager.Builder.GeometryType.DYNAMIC)
                .geometry(
                    0, RenderableManager.PrimitiveType.TRIANGLES,
                    layer.vertexBuffer!!, bellyBuffer, 0, bellyIndices.size
                )
            if (primitives == 2) {
                val tendonBuffer = indexBuffer(tendonIndices, layer)
                layer.tendonIndexBuffer = tendonBuffer
                builder.geometry(
                    1, RenderableManager.PrimitiveType.TRIANGLES,
                    layer.vertexBuffer!!, tendonBuffer, 0, tendonIndices.size
                )
            }
            builder.material(0, belly)
            // A material index names a primitive: with one geometry entry there is nothing for the
            // tendon instance to draw, and Filament refuses a material without a primitive.
            if (primitives == 2) builder.material(1, tendon)
            builder
                .enableSkinningBuffers(true)
                .skinning(shared, mesh.jointCount, 0)
                .build(engine, entity)
            scene.addEntity(entity)
            renderableManager.setLayerMask(entity, LAYER_BIT, LAYER_BIT)

            layer.matrices = FloatArray(mesh.jointCount * 16)
            layer.positionUploads = Array(UPLOAD_RING) {
                ByteBuffer.allocateDirect(layout.vertexCount * 3 * 4).order(ByteOrder.nativeOrder())
            }
            layer.positionFloats = Array(UPLOAD_RING) { index ->
                layer.positionUploads!![index].asFloatBuffer()
            }
            layer.palette = ByteBuffer.allocateDirect(mesh.jointCount * 16 * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer()
        } catch (error: Throwable) {
            layer.failure = "${layer.label}: " +
                "${error.javaClass.simpleName}: ${error.message.orEmpty()}".trim()
            if (layer.entities.isNotEmpty()) scene.removeEntities(layer.entities)
            for (entity in layer.entities) if (entity != 0) engine.destroy(entity)
            layer.material?.let { engine.destroyMaterialInstance(it) }
            layer.material = null
            layer.tendonMaterial?.let { engine.destroyMaterialInstance(it) }
            layer.tendonMaterial = null
            for (buffer in layer.bufferObjects) engine.destroyBufferObject(buffer)
            layer.bufferObjects.clear()
            layer.vertexBuffer?.let { engine.destroy(it) }
            layer.vertexBuffer = null
            layer.indexBuffer?.let { engine.destroy(it) }
            layer.indexBuffer = null
            layer.tendonIndexBuffer?.let { engine.destroy(it) }
            layer.tendonIndexBuffer = null
            shared?.let { engine.destroySkinningBuffer(it) }
            layer.skinningBuffer = null
            layer.entities = IntArray(0)
            layer.slices = emptyList()
            layer.jointCount = 0
            layer.joints = IntArray(0)
            layer.bellyIndices = IntArray(0)
            layer.tendonIndices = IntArray(0)
            layer.picker = null
            layer.weights = null
        }
    }

    /**
     * One material instance per appearance: the provider's untextured variant with vertex colours, so
     * the section tint and the belly-to-tendon blend are both vertex streams rather than per-section
     * instances. The belly and its tendon ends differ only in how they answer light.
     */
    private fun instanceFor(
        materialProvider: UbershaderProvider,
        label: String,
        roughness: Float
    ): MaterialInstance {
        val key = MaterialProvider.MaterialKey()
        key.hasVertexColors = true
        val instance = materialProvider.createMaterialInstance(key, intArrayOf(0, 0), "muscle-$label", null)
            ?: throw IllegalStateException("the provider has no material for $label")
        val missing = instance.material.requiredAttributes - REQUIRED_ATTRIBUTES
        if (missing.isNotEmpty()) {
            engine.destroyMaterialInstance(instance)
            throw IllegalStateException(
                "the material of $label needs $missing, the section layout supplies $REQUIRED_ATTRIBUTES"
            )
        }
        val absent = APPEARANCE_PARAMETERS.filterNot(instance.material::hasParameter)
        if (absent.isNotEmpty()) {
            engine.destroyMaterialInstance(instance)
            if (HIGHLIGHT_PARAMETER in absent) highlightError = "the material of $label has no ${absent.joinToString()}"
            throw IllegalStateException("the material of $label has no ${absent.joinToString()}")
        }
        instance.setParameter(BASE_COLOR_PARAMETER, 1f, 1f, 1f, 1f)
        instance.setParameter(METALLIC_PARAMETER, 0f)
        instance.setParameter(ROUGHNESS_PARAMETER, roughness)
        instance.setParameter(HIGHLIGHT_PARAMETER, 0f, 0f, 0f)
        return instance
    }

    /** One merged index buffer for one of the partition's two triangle ranges. */
    private fun indexBuffer(indices: IntArray, layer: Layer): IndexBuffer {
        val buffer = IndexBuffer.Builder()
            .indexCount(indices.size)
            .bufferType(IndexBuffer.Builder.IndexType.UINT)
            .build(engine)
        val upload = intBuffer(indices)
        layer.uploads += upload
        buffer.setBuffer(engine, upload, 0, indices.size * 4)
        return buffer
    }

    /** One vertex stream: the attribute it fills, how it is typed, and the bytes it carries. */
    private class Stream(
        val attribute: VertexBuffer.VertexAttribute,
        val type: VertexBuffer.AttributeType,
        val normalized: Boolean,
        val bytes: ByteArray
    )

    private fun buildVertexBuffer(
        sections: List<MuscleSectionMesh>,
        layout: MuscleSectionLayout,
        layer: Layer
    ): VertexBuffer {
        val weights = layer.weights
            ?: throw IllegalStateException("${layer.label} builds a vertex buffer with no weights")
        val streams = streams(sections, layout, weights.weights, layer.colours!!.colours)
        val builder = VertexBuffer.Builder()
            .vertexCount(layout.vertexCount)
            .bufferCount(streams.size)
            .enableBufferObjects(true)
        for ((index, stream) in streams.withIndex()) {
            builder.attribute(stream.attribute, index, stream.type)
            if (stream.normalized) builder.normalized(stream.attribute)
        }
        val vertexBuffer = builder.build(engine)
        require(vertexBuffer.vertexCount == layout.vertexCount) {
            "${layer.label} built ${vertexBuffer.vertexCount} vertices of ${layout.vertexCount}"
        }
        for ((index, stream) in streams.withIndex()) {
            val objectBuffer = BufferObject.Builder()
                .size(stream.bytes.size)
                .bindingType(BufferObject.BindingType.VERTEX)
                .build(engine)
            vertexBuffer.setBufferObjectAt(engine, index, objectBuffer)
            layer.bufferObjects += objectBuffer
            upload(layer, objectBuffer, stream.bytes)
        }
        return vertexBuffer
    }

    /**
     * The merged partition's streams, typed exactly as [TubeMesh]'s plan types its slots: uv1 as
     * normalized ushort2, colour as normalized ubyte4, the tangent frame as a normalized short4
     * quaternion. Weights and colour are the two streams a hide or a selection rewrites.
     */
    private fun streams(
        sections: List<MuscleSectionMesh>,
        layout: MuscleSectionLayout,
        weights: FloatArray,
        colours: ByteArray
    ): List<Stream> {
        val vertexCount = layout.vertexCount
        val positions = FloatArray(vertexCount * 3)
        val uvs = FloatArray(vertexCount * 2)
        val tangents = ByteArray(vertexCount * 8)
        val joints = IntArray(vertexCount * 4)
        for ((index, section) in sections.withIndex()) {
            val slice = layout.slice(index)
            section.positions.copyInto(positions, slice.vertexOffset * 3)
            section.uvs.copyInto(uvs, slice.vertexOffset * 2)
            tangentBytes(section).copyInto(tangents, slice.vertexOffset * 8)
            section.joints.copyInto(joints, slice.vertexOffset * 4)
        }
        return listOf(
            Stream(VertexBuffer.VertexAttribute.POSITION, VertexBuffer.AttributeType.FLOAT3, false, floatBytes(positions)),
            Stream(VertexBuffer.VertexAttribute.UV0, VertexBuffer.AttributeType.FLOAT2, false, floatBytes(uvs)),
            Stream(VertexBuffer.VertexAttribute.UV1, VertexBuffer.AttributeType.USHORT2, true, ByteArray(vertexCount * 4)),
            Stream(VertexBuffer.VertexAttribute.COLOR, VertexBuffer.AttributeType.UBYTE4, true, colours),
            Stream(VertexBuffer.VertexAttribute.TANGENTS, VertexBuffer.AttributeType.SHORT4, true, tangents),
            Stream(VertexBuffer.VertexAttribute.BONE_INDICES, VertexBuffer.AttributeType.USHORT4, false, ushortBytes(joints)),
            Stream(VertexBuffer.VertexAttribute.BONE_WEIGHTS, VertexBuffer.AttributeType.FLOAT4, false, floatBytes(weights))
        )
    }

    private fun mergedPositions(
        sections: List<MuscleSectionMesh>,
        layout: MuscleSectionLayout
    ): FloatArray {
        val positions = FloatArray(layout.vertexCount * 3)
        for ((index, section) in sections.withIndex()) {
            section.positions.copyInto(positions, layout.slice(index).vertexOffset * 3)
        }
        return positions
    }

    private fun mergedWeights(
        sections: List<MuscleSectionMesh>,
        layout: MuscleSectionLayout
    ): FloatArray {
        val weights = FloatArray(layout.vertexCount * 4)
        for ((index, section) in sections.withIndex()) {
            section.weights.copyInto(weights, layout.slice(index).vertexOffset * 4)
        }
        return weights
    }

    /** The four palette slots per vertex, back to back: what a pick multiplies its matrices by. */
    private fun mergedJoints(
        sections: List<MuscleSectionMesh>,
        layout: MuscleSectionLayout
    ): IntArray {
        val joints = IntArray(layout.vertexCount * 4)
        for ((index, section) in sections.withIndex()) {
            section.joints.copyInto(joints, layout.slice(index).vertexOffset * 4)
        }
        return joints
    }

    /** One of the partition's two triangle ranges, its section offsets re-based on the merged buffer. */
    private fun mergedIndices(
        sections: List<MuscleSectionMesh>,
        layout: MuscleSectionLayout,
        tendon: Boolean
    ): IntArray {
        val indices = IntArray(if (tendon) layout.tendonIndexCount else layout.bellyIndexCount)
        var written = 0
        for ((index, section) in sections.withIndex()) {
            val slice = layout.slice(index)
            val source = if (tendon) section.tendonIndices else section.bellyIndices
            val base = if (tendon) slice.tendonIndexOffset else slice.bellyIndexOffset
            for (entry in source.indices) {
                indices[base + entry] = source[entry] + slice.vertexOffset
                written++
            }
        }
        check(written == indices.size) { "the ${if (tendon) "tendon" else "belly"} range is short by ${indices.size - written}" }
        return indices
    }

    /** The authored per-vertex colours of every section, back to back in the merged buffer. */
    private fun mergedColours(sections: List<MuscleSectionMesh>, layout: MuscleSectionLayout): ByteArray {
        val colours = ByteArray(layout.vertexCount * 4)
        for ((index, section) in sections.withIndex()) {
            section.colours.copyInto(colours, layout.slice(index).vertexOffset * 4)
        }
        return colours
    }

    /** The merged partition's authored normals, in the same vertex order as its positions. */
    private fun mergedNormals(sections: List<MuscleSectionMesh>, layout: MuscleSectionLayout): FloatArray {
        val normals = FloatArray(layout.vertexCount * 3)
        for ((index, section) in sections.withIndex()) {
            section.normals.copyInto(normals, layout.slice(index).vertexOffset * 3)
        }
        return normals
    }

    /**
     * How much of each vertex is contractile belly rather than tendon, `0..1`.
     *
     * Recovered from the exported colour rather than from a second table: the export blends crimson
     * (green 0.20) into ivory (green 0.80) along the path, so the green channel already carries the
     * authored origin/insertion gradient of that section. A tendon end therefore never bulges, which
     * is what keeps the tendon from thickening against the joint it crosses.
     */
    private fun bellynessOf(colours: ByteArray): FloatArray {
        val vertices = colours.size / 4
        val bellyness = FloatArray(vertices)
        for (vertex in 0 until vertices) {
            val green = (colours[vertex * 4 + 1].toInt() and 0xFF) / 255f
            bellyness[vertex] = ((TENDON_GREEN - green) / (TENDON_GREEN - BELLY_GREEN)).coerceIn(0f, 1f)
        }
        return bellyness
    }

    /** The section's authored normal and tangent, packed into snorm16 quaternions. */
    private fun tangentBytes(section: MuscleSectionMesh): ByteArray {
        val quats = ByteBuffer.allocateDirect(section.vertexCount * 4 * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer()
        val orientation = SurfaceOrientation.Builder()
            .vertexCount(section.vertexCount)
            .normals(direct(section.normals))
            .tangents(direct(section.tangents))
            .build()
        try {
            orientation.getQuatsAsFloat(quats)
        } finally {
            orientation.destroy()
        }
        quats.rewind()
        val bytes = ByteBuffer.allocate(section.vertexCount * 8).order(ByteOrder.nativeOrder())
        for (entry in 0 until section.vertexCount * 4) {
            val value = quats.get(entry).coerceIn(-1f, 1f)
            bytes.putShort((value * 32767f).toInt().toShort())
        }
        return bytes.array()
    }

    private fun boxOf(positions: FloatArray): Box {
        val min = FloatArray(3) { Float.MAX_VALUE }
        val max = FloatArray(3) { -Float.MAX_VALUE }
        for (vertex in positions.indices step 3) {
            for (component in 0 until 3) {
                val value = positions[vertex + component]
                if (value < min[component]) min[component] = value
                if (value > max[component]) max[component] = value
            }
        }
        val box = Box()
        box.setCenter(
            (min[0] + max[0]) * 0.5f,
            (min[1] + max[1]) * 0.5f,
            (min[2] + max[2]) * 0.5f
        )
        box.setHalfExtent(
            maxOf((max[0] - min[0]) * 0.5f, 1e-3f),
            maxOf((max[1] - min[1]) * 0.5f, 1e-3f),
            maxOf((max[2] - min[2]) * 0.5f, 1e-3f)
        )
        return box
    }

    /** Rewrites one whole stream of a loaded partition; only a mask or selection change reaches here. */
    private fun uploadStream(layer: Layer, slot: Int, bytes: ByteArray) {
        val buffer = layer.bufferObjects.getOrNull(slot) ?: return
        upload(layer, buffer, bytes)
    }

    /**
     * Rewrites the moved sections' vertices from a fixed ring of buffers.
     *
     * Only the sections whose weight moved are copied and only their byte ranges are handed to
     * Filament, so an animating pose costs a few kilobytes rather than the partition's whole stream.
     * `setBuffer` is asynchronous and zero-copy, so the bytes have to outlive the call: a fresh array
     * per frame is what put the process out of memory in a minute of animation, and three slots is one
     * being filled plus the two frames the driver may still be reading.
     */
    private fun uploadPositions(layer: Layer, dirty: IntArray, count: Int) {
        val buffer = layer.bufferObjects.getOrNull(POSITION_SLOT) ?: return
        val ring = layer.positionUploads ?: return
        val positions = layer.geometry?.positions ?: return
        val index = layer.positionSlot
        val floats = layer.positionFloats?.get(index) ?: return
        val slot = ring[index]
        layer.positionSlot = (index + 1) % ring.size
        for (entry in 0 until count) {
            val slice = layer.slices[dirty[entry]]
            val from = slice.vertexOffset * 3
            val length = slice.vertexCount * 3
            floats.position(from)
            floats.put(positions, from, length)
            buffer.setBuffer(engine, slot, from * 4, length * 4)
        }
        contractionWrites++
    }

    private fun upload(layer: Layer, buffer: BufferObject, bytes: ByteArray) {
        // Filament reads an upload's bytes until the driver has consumed it, so the descriptor stays
        // reachable from the layer for as long as the buffer object does.
        val upload = direct(bytes)
        layer.uploads += upload
        buffer.setBuffer(engine, upload, 0, bytes.size)
    }

    private fun floatBytes(values: FloatArray): ByteArray {
        val buffer = ByteBuffer.allocate(values.size * 4).order(ByteOrder.nativeOrder())
        buffer.asFloatBuffer().put(values)
        return buffer.array()
    }

    private fun ushortBytes(values: IntArray): ByteArray {
        val buffer = ByteBuffer.allocate(values.size * 2).order(ByteOrder.nativeOrder())
        for (value in values) buffer.putShort(value.toShort())
        return buffer.array()
    }

    private fun intBuffer(values: IntArray): ByteBuffer {
        val buffer = ByteBuffer.allocateDirect(values.size * 4).order(ByteOrder.nativeOrder())
        buffer.asIntBuffer().put(values)
        buffer.rewind()
        return buffer
    }

    private fun direct(bytes: ByteArray): ByteBuffer {
        val buffer = ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder())
        buffer.put(bytes)
        buffer.rewind()
        return buffer
    }

    private fun direct(values: FloatArray): ByteBuffer = direct(floatBytes(values))

    private fun publishFailures(): String? {
        var joined: String? = null
        var error: String? = null
        for (layer in layers) {
            val failed = layer.failure ?: continue
            joined = if (joined == null) failed else "$joined; $failed"
            val highlight = layer.highlightError
            if (highlight != null) error = if (error == null) highlight else "$error; $highlight"
        }
        if (joined != null) failure = joined
        if (error != null) highlightError = error
        if (renderableCount > 0) state.showAll()
        return joined
    }

    /**
     * One partition's Filament state and the CPU arrays its two rewritable streams mirror. Every
     * field has an empty value until [load] publishes it, so a refusal leaves nothing a later frame
     * or teardown could dereference.
     */
    private class Layer(val spec: MuscleLayerAsset) {
        val label: String get() = spec.label
        val bytes: ByteArray get() = spec.bytes
        val skinner: MuscleLayerSkinner get() = spec.skinner

        var material: MaterialInstance? = null
        /** The tendon ends' instance: the same vertices, a tighter surface response. */
        var tendonMaterial: MaterialInstance? = null
        var skinningBuffer: SkinningBuffer? = null
        var vertexBuffer: VertexBuffer? = null
        var indexBuffer: IndexBuffer? = null
        var tendonIndexBuffer: IndexBuffer? = null
        var jointCount = 0
        var entities = IntArray(0)
        var slices: List<MuscleSectionSlice> = emptyList()
        var bindPositions = FloatArray(0)
        /** The merged palette slots and triangle ranges a pick resolves the ray against. */
        var joints = IntArray(0)
        var bellyIndices = IntArray(0)
        var tendonIndices = IntArray(0)
        var picker: MuscleSectionPicker? = null
        /** The authored skin weights and the copy the BONE_WEIGHTS stream mirrors; null until load. */
        var weights: MuscleSectionWeights? = null
        /** The authored colours and the highlight the COLOR stream mirrors; null until load. */
        var colours: MuscleSectionColors? = null
        /** The bind vertices and the bulge the POSITION stream mirrors; null until load. */
        var geometry: MuscleSectionGeometry? = null
        var matrices = FloatArray(0)
        /** The position stream's upload ring; allocated with the buffer, never per frame. */
        var positionUploads: Array<ByteBuffer>? = null
        /** One float view per ring slot, so an upload allocates nothing. */
        var positionFloats: Array<FloatBuffer>? = null
        var positionSlot = 0
        var palette: FloatBuffer =
            ByteBuffer.allocateDirect(16).order(ByteOrder.nativeOrder()).asFloatBuffer()
        /** Slot 3 is the colour stream and slot 6 the weight stream; both are rewritten in place. */
        val bufferObjects = ArrayList<BufferObject>()
        /** Every CPU descriptor Filament may still be reading; released with the layer. */
        val uploads = ArrayList<ByteBuffer>()
        var failure: String? = null
        var highlightError: String? = null

    }

    private companion object {
        const val LAYER_BIT = 1
        const val POSITION_SLOT = 0

        /** Filled slot + the two frames the driver may still be reading, for the position upload. */
        const val UPLOAD_RING = 3
        const val COLOR_SLOT = 3
        const val BONE_WEIGHTS_SLOT = 6

        /** The export's crimson and ivory greens: the two ends of the belly-to-tendon blend. */
        const val BELLY_GREEN = 0.20f
        const val TENDON_GREEN = 0.80f
        const val HIGHLIGHT_PARAMETER = "emissiveFactor"
        const val BASE_COLOR_PARAMETER = "baseColorFactor"
        const val METALLIC_PARAMETER = "metallicFactor"
        const val ROUGHNESS_PARAMETER = "roughnessFactor"

        /** The belly's response, and the glossier one its tendon ends carry. */
        const val MUSCLE_ROUGHNESS = 0.62f
        const val TENDON_ROUGHNESS = 0.28f

        val APPEARANCE_PARAMETERS = listOf(
            BASE_COLOR_PARAMETER,
            METALLIC_PARAMETER,
            ROUGHNESS_PARAMETER,
            HIGHLIGHT_PARAMETER
        )

        val REQUIRED_ATTRIBUTES = setOf(
            VertexBuffer.VertexAttribute.POSITION,
            VertexBuffer.VertexAttribute.TANGENTS,
            VertexBuffer.VertexAttribute.UV0,
            VertexBuffer.VertexAttribute.UV1,
            VertexBuffer.VertexAttribute.COLOR,
            VertexBuffer.VertexAttribute.BONE_INDICES,
            VertexBuffer.VertexAttribute.BONE_WEIGHTS
        )
    }
}

/**
 * One partition's authored skin weights and the copy its `BONE_WEIGHTS` stream mirrors.
 *
 * Hiding a section zeroes its four weights per vertex: under GPU skinning a zero weight sends the
 * vertex to (0, 0, 0) in every pose, which collapsing `POSITION` alone cannot do because the bone
 * transforms still move the slice. Showing it copies the authored slice back, so a hide/show cycle is
 * bit-exact rather than clipping the section to its first vertex. A request for the state the mask
 * already holds reports no change, so a steady frame uploads nothing.
 */
internal class MuscleSectionWeights(
    bind: FloatArray,
    private val slices: List<MuscleSectionSlice>
) {

    /** The weights exactly as exported, four per vertex, kept so a shown section can be restored. */
    val bindWeights: FloatArray = bind.copyOf()

    /** The weights the vertex buffer carries; only a mask change rewrites a section's slice. */
    val weights: FloatArray = bind.copyOf()

    private val sectionHidden = BooleanArray(slices.size)

    /** Zeroes or restores one section; false when the mask already held that state. */
    fun setHidden(section: Int, hidden: Boolean): Boolean {
        if (sectionHidden[section] == hidden) return false
        sectionHidden[section] = hidden
        val place = slices[section]
        val start = place.vertexOffset * 4
        val end = (place.vertexOffset + place.vertexCount) * 4
        if (hidden) {
            weights.fill(0f, start, end)
        } else {
            bindWeights.copyInto(weights, destinationOffset = start, startIndex = start, endIndex = end)
        }
        return true
    }
}

/**
 * One partition's authored per-vertex colours and the copy its `COLOR` stream mirrors.
 *
 * The authored bytes blend the belly's crimson into the tendon's pale fibre vertex by vertex, so a role
 * tint has to remember what it overwrote: lighting a section writes the tint into its slice, clearing it
 * copies the authored slice back. A request for the level the stream already carries reports no change,
 * so a steady frame uploads nothing.
 */
internal class MuscleSectionColors(
    bind: ByteArray,
    private val slices: List<MuscleSectionSlice>
) {

    /** The colours exactly as exported, four bytes per vertex, kept so a cleared section restores. */
    val bindColours: ByteArray = bind.copyOf()

    /** The colours the vertex buffer carries; only a moved role rewrites a section's slice. */
    val colours: ByteArray = bind.copyOf()

    /** One flat tint per level, built once: a level replaces a whole section's slice, authored blend and all. */
    private val tints: Array<ByteArray> = Array(MuscleHighlightLevel.entries.size) { index ->
        val level = MuscleHighlightLevel.entries[index]
        val bytes = byteArrayOf(
            (level.red * 255f).toInt().toByte(),
            (level.green * 255f).toInt().toByte(),
            (level.blue * 255f).toInt().toByte(),
            0xFF.toByte()
        )
        ByteArray(bind.size) { entry -> bytes[entry % 4] }
    }

    private val levels = IntArray(slices.size)

    /** Tints or restores one section; false when the slice already carried [level]. */
    fun setHighlight(section: Int, level: MuscleHighlightLevel): Boolean {
        if (levels[section] == level.ordinal) return false
        levels[section] = level.ordinal
        val place = slices[section]
        val start = place.vertexOffset * 4
        val end = (place.vertexOffset + place.vertexCount) * 4
        val source = if (level == MuscleHighlightLevel.NONE) bindColours else tints[level.ordinal]
        source.copyInto(colours, destinationOffset = start, startIndex = start, endIndex = end)
        return true
    }

    /** The level [section]'s slice carries; a test reads the tint back through it. */
    fun levelOf(section: Int): MuscleHighlightLevel = MuscleHighlightLevel.entries[levels[section]]
}
