package com.monkfitness.app.character

import android.content.Context
import android.util.Log
import android.view.Choreographer
import android.view.Surface
import android.view.TextureView
import com.google.android.filament.Camera
import com.google.android.filament.Engine
import com.google.android.filament.EntityManager
import com.google.android.filament.Renderer
import com.google.android.filament.Scene
import com.google.android.filament.SwapChain
import com.google.android.filament.View
import com.google.android.filament.Viewport
import com.google.android.filament.android.UiHelper
import com.google.android.filament.gltfio.AssetLoader
import com.google.android.filament.gltfio.FilamentAsset
import com.google.android.filament.gltfio.FilamentInstance
import com.google.android.filament.gltfio.ResourceLoader
import com.google.android.filament.gltfio.UbershaderProvider
import com.monkfitness.app.anatomy.AnatomyDefinition
import com.monkfitness.app.anatomy.AnatomyDefinitionLoader
import com.monkfitness.app.anatomy.AnatomyFrame
import com.monkfitness.app.anatomy.AnatomySolver
import com.monkfitness.app.anatomy.MuscleInstanceId
import com.monkfitness.app.anatomy.MuscleLayer
import com.monkfitness.app.anatomy.PathStatus
import com.monkfitness.app.animation.Joint
import com.monkfitness.app.animation.SkeletonDefinition
import com.monkfitness.app.animation.SkeletonPipeline
import com.monkfitness.app.animation.SkeletonPose
import com.monkfitness.app.animation.Vector3
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * One live character and every Filament object it owns; [destroy] is the only teardown path.
 *
 * The session outlives the exercise and the body it draws. The engine, renderer, scene, view, camera
 * and swap chain are built once and freed once, and an exercise switch, a `Male`/`Female` switch, a
 * camera preset or a fullscreen move all arrive through [submit] and land on the frame thread. Two
 * consecutive gender switches used to build two engines in a row and free the outgoing one while the
 * incoming one bound its first swap chain, which is the native crash the Adreno 735 reported.
 */
class CharacterSession(
    private val context: Context,
    private val engine: Engine,
    private val request: BackendRequest,
    private val selection: BackendSelection<Engine>,
    private val capabilities: GraphicsCapabilities,
    initialPreset: CharacterPreset = CharacterPreset.DEFAULT,
    initialPose: StagePose,
    private val definition: SkeletonDefinition = SkeletonDefinition.DEFAULT_ADULT
) {

    private val renderer: Renderer = engine.createRenderer()
    private val scene: Scene = engine.createScene()
    private val view: View = engine.createView()
    private val cameraEntity: Int = EntityManager.get().create()
    private val camera: Camera = engine.createCamera(cameraEntity)
    private val renderableManager = engine.renderableManager
    private val uiHelper = UiHelper(UiHelper.ContextErrorPolicy.DONT_CHECK)
    private val choreographer = Choreographer.getInstance()
    private val pipeline = SkeletonPipeline(definition)
    private val framer = ExerciseCameraFramer3D(definition)

    /** Everything the UI thread has asked for since the last frame; never read outside [render]. */
    private val commands = StageCommandQueue()

    /** The bodies this session has loaded, and the guard that frees each of them exactly once. */
    private val rigs = RigGenerations()

    private var rigGeneration = RigGenerations.NONE
    private var preset: CharacterPreset = initialPreset
    private var pose: StagePose = initialPose
    private var frameProducer =
        CharacterFrameProducer(pipeline, initialPose.builder.metadata, initialPose.source)
    private var cameraPreset: CameraPreset = CameraPreset.DEFAULT
    private var paused = false
    private var heldPose: SkeletonPose? = null
    private var highlightResolver: StageHighlightResolver = { MuscleHighlightPlan.NONE }

    private var swapChain: SwapChain? = null
    /** The surface the chain was made from, so a pause can free the chain and a resume rebuild it. */
    private var lastSurface: Surface? = null
    private var assetLoader: AssetLoader? = null
    private var asset: FilamentAsset? = null
    private var materialProvider: UbershaderProvider? = null

    private var skinnedRenderables: IntArray = IntArray(0)
    private var morphTargetsByRenderable: Map<Int, Int> = emptyMap()
    private var boneMatrices = FloatArray(0)
    private var boneBuffer: FloatBuffer = ByteBuffer.allocateDirect(16)
        .order(ByteOrder.nativeOrder()).asFloatBuffer()
    private var jointCount = 0
    private var unitsPerMetre = 1f

    private var retargeter: PoseRetargeter? = null
    private var morphology: Morphology = Morphology.NEUTRAL
    /** One upload buffer per asset target count, allocated at load and rewritten in place. */
    private var morphUpload: FloatArray = FloatArray(0)
    /** Rebuilt per rig: a reloaded body has to be told the weights again. */
    private var morphologySwitch = MorphologySwitch { next -> uploadMorphology(next) }

    /** The dev-only layer switchboard: toggled from the debug overlay, read by the diagnostics. */
    val layers: CharacterLayerController = CharacterLayerController()

    private var anatomySolver: AnatomySolver? = null
    private var anatomyFrame: AnatomyFrame? = null
    private var muscleMesh: ProceduralMuscleMesh? = null
    private var sceneFrame: CharacterSceneFrame? = null
    private var tubeMesh: TubeMesh? = null
    private var tubeError: String? = null
    private var muscleStage: MuscleLayerStage? = null
    private var muscleError: String? = null
    private var skinSurface: SkinSurfaceSwitch? = null
    private var skinMaterial: SkinMaterialSurface? = null
    private var appearanceStage: AppearanceStage? = null
    private var appearanceSwitch: AppearanceSwitch? = null
    private var appearance: Appearance = AppearanceDefaults.forPreset(initialPreset)
    private var appearanceError: String? = null
    private var environmentStage: EnvironmentStage? = null
    private var environmentSwitch: EnvironmentSwitch? = null
    private var environment: CharacterEnvironment = CharacterEnvironment.DEFAULT
    private var environmentError: String? = null
    /** The body's own joint names, in palette order: the contract hair and cloth are skinned to. */
    private var bodyJointNames: List<String> = emptyList()
    private var skinMode: SkinMode = SkinMode.OPAQUE
    private var morphWeights: MorphWeightSet? = null
    private var anatomyError: String? = null
    private var muscleTriangles = 0
    private var muscleHeadsRefused = 0
    private var muscleInstancesDrawn = 0
    private var musclesSolved = false
    private var tubeSlotCleared = false

    private var destroyed = false
    private var lastFrameNanos = 0L
    private var smoothedFps = 0f
    private var frames = 0L
    /** True between a surface arriving and the driver taking it away; the loop honours it. */
    private var isSurfaceReady = false
    /** The framing the camera was last placed with; a tap rebuilds its ray from it, never a new frame. */
    private var framedView: CameraView3D? = null
    private var viewportWidth = 0
    private var viewportHeight = 0
    private val frameTimesNanos = LongArray(FRAME_SAMPLE_COUNT)
    private var frameTimeCursor = 0
    private var frameTimeSamples = 0
    private val stageTimings = FrameStageTimings(FRAME_SAMPLE_COUNT)
    private var lastDiagnostics: CharacterDiagnostics? = null

    // Read once, while the engine is valid: the report must still be readable after destroy().
    private val backendName: String = engine.backend?.name ?: "unknown"

    var error: String? = null
        private set

    var running: Boolean = false
        private set

    val backend: String get() = backendName

    /** The backend as the telemetry line prints it: `vulkan`, `opengl` or `unknown`. */
    val backendLabel: String get() = backendToken(backendName)

    /** The body this session draws; a preset request replaces it on the frame thread. */
    val activePreset: CharacterPreset get() = preset

    /** The generation that owns the live body's Filament resources, or [RigGenerations.NONE]. */
    val rigId: Int get() = rigGeneration

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!running || destroyed) return
            val delta = if (lastFrameNanos == 0L) 0L else frameTimeNanos - lastFrameNanos
            lastFrameNanos = frameTimeNanos
            if (delta > 0) {
                val fps = 1_000_000_000f / delta
                smoothedFps = if (smoothedFps == 0f) fps else smoothedFps * 0.9f + fps * 0.1f
            }
            render(frameTimeNanos)
            // A frame that paused the loop (or a surface that went away in it) must not re-arm it.
            if (running && !destroyed) choreographer.postFrameCallback(this)
        }
    }

    private val renderCallback = object : UiHelper.RendererCallback {
        override fun onNativeWindowChanged(surface: Surface) {
            // The old chain may still be referenced by a frame the render thread is executing;
            // Vulkan frees it asynchronously, so the drain has to come before the destroy.
            releaseSwapChain()
            swapChain = engine.createSwapChain(surface)
            isSurfaceReady = true
            lastSurface = surface
            // The callback is never stacked: [running] is the only reason to post it, and it is removed
            // first so a surface that arrives twice in a row cannot double the loop.
            if (running && !destroyed) {
                choreographer.removeFrameCallback(frameCallback)
                choreographer.postFrameCallback(frameCallback)
            }
        }

        override fun onDetachedFromSurface() {
            // The order is the point: the frame callback stops, the driver drains, and only then is the
            // chain those frames were drawing into freed. Destroying it while a queued frame still
            // references it is a crash inside FEngine::loop, not an exception.
            isSurfaceReady = false
            lastSurface = null
            choreographer.removeFrameCallback(frameCallback)
            releaseSwapChain()
        }

        override fun onResized(width: Int, height: Int) {
            view.viewport = Viewport(0, 0, width, height)
            if (height <= 0 || width <= 0) return
            applyFraming(width, height)
        }
    }

    init {
        uiHelper.setRenderCallback(renderCallback)
        configureScene()
    }

    /**
     * Loads and binds the initial body. Returns an error message, or null on success.
     *
     * Only the first load reports through its return value: a later preset switch is applied on the
     * frame thread, where a failure is published through [error] and the last good body stays up.
     */
    fun load(): String? {
        if (destroyed) return "session already destroyed"
        rigGeneration = rigs.begin()
        return loadRig(preset)
    }

    /** Hands the frame thread a state change. Safe from the main thread; none of it touches Filament. */
    fun submit(update: StageUpdate) = commands.post(update)

    fun submitPose(pose: StagePose) = commands.submitPose(pose)

    fun submitMorphology(morphology: Morphology) = commands.submitMorphology(morphology)

    fun submitEnvironment(environment: CharacterEnvironment) = commands.submitEnvironment(environment)

    fun submitCamera(camera: CameraPreset) = commands.submitCamera(camera)

    fun submitPaused(paused: Boolean) = commands.submitPaused(paused)

    /** Adopts the roles the active exercise resolves to; re-resolved after every rig load. */
    fun submitHighlight(resolver: StageHighlightResolver) = commands.submitHighlight(resolver)

    /** The appearance this session draws; a caller that has not set one reads the preset's look. */
    val appearanceSettings: Appearance get() = appearance

    /** The location this session draws; a caller that has not set one reads the default. */
    val environmentSettings: CharacterEnvironment get() = environment

    /** The camera preset this session frames with. */
    val cameraSettings: CameraPreset get() = cameraPreset

    val isPaused: Boolean get() = paused

    private fun loadRig(next: CharacterPreset): String? {
        val assetPath = next.bodyAssetPath
        return try {
            val bytes = context.assets.open(assetPath).use { it.readBytes() }
            val buffer = ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder())
            buffer.put(bytes)
            buffer.rewind()

            // The provider owns every material instance the session clones; dropping it here would leave
            // the tube layer holding instances whose materials no longer exist.
            val provider = UbershaderProvider(engine)
            materialProvider = provider
            val loader = AssetLoader(engine, provider, EntityManager.get())
            assetLoader = loader
            val loaded = loader.createAsset(buffer) ?: return "gltfio could not load $assetPath"
            asset = loaded

            val resources = ResourceLoader(engine)
            try {
                resources.loadResources(loaded)
            } finally {
                resources.destroy()
            }
            scene.addEntities(loaded.entities)

            val rig = GltfRig.parse(bytes)
            bodyJointNames = rig.jointNodes.map { rig.nodes[it].name }
            val boneByJoint = MonkJointResolver.resolve(rig)
            val mapper = PoseRetargeter(rig, boneByJoint, BoneMap.basis, definition)
            retargeter = mapper

            val instance = loaded.instance
            jointCount = if (instance.skinCount > 0) instance.getJointCountAt(0) else 0
            if (jointCount == 0) return "$assetPath has no skin"
            // The upload stride must equal the skin's joint count; a parser that disagrees with the
            // asset would deform the mesh silently, so fail the load instead.
            if (rig.jointNodes.size != jointCount) {
                return "parser found ${rig.jointNodes.size} joints, skin has $jointCount"
            }

            val skinnedNames = rig.skinnedNodes.map { rig.nodes[it].name }.toSet()
            skinnedRenderables = loaded.renderableEntities.filter { loaded.getName(it) in skinnedNames }.toIntArray()
            if (skinnedRenderables.isEmpty()) return "$assetPath has no skinned renderable"

            morphTargetsByRenderable = skinnedRenderables.associateWith { entity ->
                loaded.getMorphTargetNames(entity)?.size ?: 0
            }
            boneMatrices = FloatArray(jointCount * 16)
            boneBuffer = ByteBuffer.allocateDirect(jointCount * 16 * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer()
            unitsPerMetre = X1Bind.unitsPerMetre(definition)
            val targetCount = morphTargetsByRenderable.values.maxOrNull() ?: 0
            morphWeights = MorphWeightSet(targetCount)
            morphUpload = FloatArray(targetCount)

            // A reloaded body starts from the asset's own build: the switch's memory of the last upload
            // described the rig that was just freed.
            morphologySwitch = MorphologySwitch { weights -> uploadMorphology(weights) }
            applyMorphology(morphology)
            prepareSkinSurface()
            prepareAppearance()
            prepareEnvironment(provider)
            prepareAnatomy(instance)
            applyHighlight()
            null
        } catch (error: Throwable) {
            val message = "${error.javaClass.simpleName}: ${error.message.orEmpty()}".trim()
            this.error = message
            message
        }
    }

    /**
     * Frees the live rig in the one order that is safe: its entities leave the scene, then the stages
     * that own material instances, then the asset, and the provider last because it owns the materials
     * every instance above was made from.
     *
     * The caller owns the drain: every handle freed here was reachable from the last submitted frame,
     * so it must have called [Engine.flushAndWait] first.
     *
     * Retiring the generation is what makes a second call a no-op. Nulling the references is not
     * enough on its own: a swap and a destroy both reach here, and a `null` check cannot see a
     * resource that a failed load already handed back.
     */
    private fun disposeRig() {
        if (!rigs.retire(rigs.current)) return
        rigGeneration = RigGenerations.NONE
        anatomySolver?.close()
        anatomySolver = null
        // Before the asset and the provider that own the materials: the body goes back to the
        // instance the asset shipped with, then the translucent instance this session built dies.
        skinSurface = null
        skinMaterial?.destroy()
        skinMaterial = null
        // Before the provider and the engine: every instance and buffer this stage built is its own.
        appearanceSwitch = null
        appearanceStage?.destroy()
        appearanceStage = null
        // The lights belong to the session; the room's geometry was made from this rig's provider.
        environmentSwitch = null
        environmentStage?.releaseForRigSwap()
        // Before the asset and the provider that own this layer's material: the tube instance was made
        // by the provider and, on the fallback path, copied an instance the asset is about to free.
        tubeMesh?.destroy()
        tubeMesh = null
        // Before the provider that owns the asset's materials, and before the asset loader.
        muscleStage?.destroy()
        muscleStage = null
        asset?.let { loaded ->
            scene.removeEntities(loaded.entities)
            assetLoader?.destroyAsset(loaded)
        }
        asset = null
        assetLoader?.destroy()
        assetLoader = null
        // Materials outlive every instance that references them, so the provider goes last of the three.
        materialProvider?.destroyMaterials()
        materialProvider?.destroy()
        materialProvider = null
        // Everything that addressed the freed objects goes with them, so the frames between the swap
        // and the next successful load cannot read a stale index.
        skinnedRenderables = IntArray(0)
        morphTargetsByRenderable = emptyMap()
        boneMatrices = FloatArray(0)
        // The next body is written with the new skin's own joint count, not this one's stride.
        boneBuffer = ByteBuffer.allocateDirect(16).order(ByteOrder.nativeOrder()).asFloatBuffer()
        morphWeights = null
        morphUpload = FloatArray(0)
        sceneFrame = null
        anatomyFrame = null
        muscleMesh = null
        retargeter = null
        jointCount = 0
        bodyJointNames = emptyList()
        tubeError = null
        muscleError = null
        appearanceError = null
        musclesSolved = false
        muscleTriangles = 0
        muscleHeadsRefused = 0
        muscleInstancesDrawn = 0
        heldPose = null
    }

    /**
     * Replaces the body on the frame thread. The engine, the scene, the view and the swap chain are
     * not touched: that is the point of the swap, and the reason a second toggle no longer races a
     * freshly created engine against the one it is replacing.
     */
    private fun swapRig(next: CharacterPreset) {
        // The drain comes first, and nothing else in the swap can stand in for it: `renderer.endFrame`
        // only submits, so on Vulkan the frame that still holds this rig's renderables, buffers and
        // instances is in flight exactly here. Freeing any of them under it is the `use-after-free of
        // Handle` postcondition panic the Adreno 735 reported.
        engine.flushAndWait()
        disposeRig()
        rigGeneration = rigs.begin()
        preset = next
        val failure = loadRig(next)
        if (failure != null) {
            error = failure
            Log.w(TAG, "swapRig preset=${next.id} failed: $failure")
        } else {
            Log.i(TAG, "swapRig preset=${next.id} rig=$rigGeneration frames=$frames ok")
        }
    }

    private fun applyHighlight() {
        layers.setExerciseHighlight(highlightResolver(muscleInstances))
    }

    /**
     * Applies one frame's worth of requests. It runs on the thread that owns every Filament object and
     * before the frame is begun, so a body built here is complete before anything draws it.
     */
    private fun applyPending() {
        val update = commands.drain()
        if (update.isEmpty) return
        update.pose?.let { next ->
            // The stage re-submits the exercise it is already drawing whenever it recomposes; only a
            // different builder or carrier is a switch, and only a switch re-derives the camera.
            if (next.builder === pose.builder && next.source === pose.source) return@let
            pose = next
            frameProducer = CharacterFrameProducer(pipeline, next.builder.metadata, next.source)
            heldPose = null
            // The view belongs to the exercise, not to the stage: a switch re-derives it.
            reframe()
        }
        update.camera?.let { next ->
            if (next != cameraPreset) {
                cameraPreset = next
                reframe()
            }
        }
        update.preset?.let { next ->
            if (next != preset || !rigs.hasLive) {
                swapRig(next)
                reframe()
            }
        }
        update.morphology?.let { applyMorphology(it) }
        update.appearance?.let { setAppearanceNow(it) }
        update.environment?.let { setEnvironmentNow(it) }
        update.highlight?.let {
            highlightResolver = it
            applyHighlight()
        }
        update.paused?.let { paused = it }
    }

    /** Re-derives the camera for the surface it is drawing on; a zero size is not a frame yet. */
    private fun reframe() {
        if (viewportWidth <= 0 || viewportHeight <= 0) return
        applyFraming(viewportWidth, viewportHeight)
    }

    /**
     * Moves the body to [next]. The upload is the only work: the weights are rewritten in place into
     * a buffer sized at load, so a setting the asset already holds costs nothing and a steady frame
     * never touches the renderable again.
     */
    private fun applyMorphology(next: Morphology) {
        morphology = next
        morphologySwitch.apply(next)
    }

    /** Writes the weights and hands them to every skinned renderable; false when nothing was set. */
    private fun uploadMorphology(next: Morphology): Boolean {
        val weights = morphWeights ?: return false
        if (morphTargetsByRenderable.isEmpty()) return false
        weights.apply(next)
        morphTargetsByRenderable.forEach { (entity, count) ->
            if (count <= 0) return@forEach
            val renderable = renderableManager.getInstance(entity)
            if (renderable == 0) return@forEach
            // Each renderable may declare fewer targets than the asset's widest one; the upload is
            // read from the head of the same buffer, so it is one copy rather than one array each.
            weights.copyInto(morphUpload)
            renderableManager.setMorphWeights(renderable, morphUpload, 0)
        }
        // The garment is swept outside the body at zero weights, so it takes the same weights.
        appearanceStage?.setMorphology(next)
        return true
    }

    /**
     * Builds the X-ray instance before the first frame. A refusal leaves the body opaque: the
     * translucent pass is an overlay state, never a reason to fail the load.
     */
    private fun prepareSkinSurface() {
        val entity = skinnedRenderables.firstOrNull() ?: return
        val surface = SkinMaterialSurface(engine, renderableManager, materialProvider, entity)
        skinSurface = SkinSurfaceSwitch(surface)
        skinMaterial = surface
        surface.prepare()
    }

    /**
     * Moves the wardrobe to [next]. The switch reads which of the four axes moved and writes only
     * those, so a colour change cannot rewrite the garment and a steady frame writes nothing.
     */
    private fun setAppearanceNow(next: Appearance) {
        appearance = next
        appearanceSwitch?.apply(next)
    }

    /**
     * Moves the location to [next]. The stage was built at load and the switch guards the write, so a
     * location change costs one call and a steady frame costs none.
     */
    private fun setEnvironmentNow(next: CharacterEnvironment) {
        environment = next
        environmentSwitch?.apply(next)
    }

    /**
     * Generates the three locations and uploads them once. A refusal is reported and the body still
     * draws: the environment is a backdrop, never a reason to fail the character.
     */
    private fun prepareEnvironment(provider: UbershaderProvider) {
        try {
            // The scene setup already built the lights; this only adds the geometry to that stage.
            val stage = environmentStage ?: EnvironmentStage(engine, scene, renderer).also {
                environmentStage = it
                environmentError = it.prepareLights()
            }
            val failure = stage.prepareGeometry(provider)
            environmentSwitch = EnvironmentSwitch(stage, environment)
            stage.apply(environment)
            environmentError = failure
        } catch (error: Throwable) {
            environmentError = "${error.javaClass.simpleName}: ${error.message.orEmpty()}".trim()
        }
    }

    /**
     * Loads the preset's appearance asset — the eyes, the haircuts and the garment — and applies the
     * look the caller has already asked for. A broken asset is reported and the body still draws: the
     * wardrobe is an overlay, and its absence is not a character failure.
     */
    private fun prepareAppearance() {
        try {
            val bytes = context.assets.open(preset.appearanceAssetPath).use { it.readBytes() }
            val asset = AppearanceAsset.read(bytes)
            val stage = AppearanceStage(engine, scene, materialProvider, asset, bodyJointNames)
            val failure = stage.prepare()
            if (failure != null) {
                appearanceError = failure
                return
            }
            appearanceStage = stage
            stage.setMorphology(morphology)
            stage.applyXray(layers.selection.skinMode())
            val switch = AppearanceSwitch(object : AppearanceTarget {
                override fun applyHair(style: HairStyle, color: HairColor): Boolean = stage.applyHair(style, color)
                override fun applyApparel(set: ApparelSet): Boolean = stage.applyApparel(set)
                override fun applySkin(tone: SkinTone): Boolean = skinMaterial?.applyTone(tone) ?: false
            }, appearance)
            appearanceSwitch = switch
            switch.apply(appearance)
        } catch (error: Throwable) {
            appearanceError = "${error.javaClass.simpleName}: ${error.message.orEmpty()}".trim()
        }
    }

    /**
     * Builds the anatomy solve this session will run every frame — only when the character flag is on,
     * because the rest solve is a one-off cost the 2D renderer must never pay.
     */
    private fun prepareAnatomy(instance: FilamentInstance) {
        if (!CharacterFeature.isEnabled) return
        // The body is the character and the tubes are an overlay: a broken anatomy asset must leave the
        // skinned figure on screen and report itself, not take the whole load down with it.
        try {
            prepareAnatomyUnchecked(instance)
        } catch (error: Throwable) {
            anatomyError = "${error.javaClass.simpleName}: ${error.message.orEmpty()}".trim()
        }
    }

    private fun prepareAnatomyUnchecked(instance: FilamentInstance) {
        val anatomy: AnatomyDefinition = AnatomyDefinitionLoader.load(
            context.assets.open(CharacterFeature.ANATOMY_PATH).bufferedReader().use { it.readText() }
        )
        // The host builds the reference carrier through the constructor: the presenter consumes a
        // pose, it never edits one, and the bind stance is the only carrier it creates.
        val bindJoints = Array(Joint.entries.size) { Vector3() }
        for ((joint, position) in X1Bind.bindJoints(definition)) {
            bindJoints[joint.index].set(position)
        }
        val bind = SkeletonPose(joints = bindJoints)
        // The rest stance the anatomy is measured against is the rig's own bind stance, so a muscle's
        // reference length and the character's reference pose cannot drift apart.
        val solver = AnatomySolver(anatomy, definition, unitsPerMetre.toDouble(), bind, lanes = SOLVE_LANES)
        val frame = AnatomyFrame.of(anatomy)
        val mesh = ProceduralMuscleMesh(anatomy, unitsPerMetre.toDouble())
        anatomySolver = solver
        anatomyFrame = frame
        muscleMesh = mesh
        val geometry = mesh.slot()
        val sectionFrame = CharacterSceneFrame(
            anatomy = frame,
            morph = morphWeights ?: MorphWeightSet(0),
            geometry = geometry,
            selection = layers.selection
        )
        sceneFrame = sectionFrame
        // The GPU layer is built here, where the engine and the asset both exist and the buffers can be
        // sized from the definition once instead of per frame.
        val tubes = TubeMesh(
            engine = engine,
            scene = scene,
            vertexCapacity = mesh.vertexCapacity,
            indexCapacity = mesh.triangleCapacity * 3,
            palette = SkinPalette.DEFAULT,
            provider = materialProvider,
            assetInstance = instance
        )
        tubeMesh = tubes
        tubeError = tubes.prepare()
        prepareMuscleLayer(frame, sectionFrame.partition)
    }

    /**
     * Loads one helper-bound asset per partition and the skinner that drives it. A failure is reported
     * and the body still draws: a layer is an overlay, and its absence is not a character failure.
     */
    private fun prepareMuscleLayer(frame: AnatomyFrame, partition: MuscleSectionPartition) {
        try {
            val atlas = HelperBindSet.read(
                context.assets.open(HelperBindSet.ASSET_PATH).bufferedReader().use { it.readText() }
            )
            // One palette per partition: each GLB binds only its own layer's helpers, so the whole
            // atlas is skinned in two ranges that are both inside the 255-joint limit.
            val assets = ArrayList<MuscleLayerAsset>(MuscleLayer.entries.size)
            val layerIndex = HashMap<MuscleLayer, Int>(MuscleLayer.entries.size)
            for (layer in MuscleLayer.entries) {
                val binds = atlas.partition(layer)
                val bytes = context.assets.open(preset.muscleAssetPath(layer)).use { it.readBytes() }
                val skinner = MuscleLayerSkinner(
                    rig = GltfRig.parse(bytes),
                    binds = binds,
                    heads = frame.heads,
                    unitsPerMetre = unitsPerMetre,
                    pointCapacity = frame.pointCapacity
                )
                layerIndex[layer] = assets.size
                assets += MuscleLayerAsset(CharacterFeature.muscleAssetLabel(layer), bytes, skinner)
            }
            // The renderer is handed the section keys and each section's asset index, never a muscle
            // or a side.
            val sectionAssets = IntArray(partition.size) { section ->
                layerIndex[partition.layer(section)]
                    ?: throw IllegalArgumentException("no asset carries ${partition.layer(section)}")
            }
            val stage = MuscleLayerStage(engine, scene, materialProvider, assets, partition.keys, sectionAssets)
            muscleError = stage.prepare()
            muscleStage = stage
        } catch (error: Throwable) {
            muscleError = "${error.javaClass.simpleName}: ${error.message.orEmpty()}".trim()
        }
    }

    /**
     * The anatomy solve, between the produced pose and the bone upload: the pose is read here and the
     * result never reaches the renderer directly, because the tube geometry it fills is consumed by its
     * own drawable rather than by the skinned body.
     */
    private fun solveMuscles(pose: SkeletonPose) {
        val solver = if (CharacterFeature.isEnabled) anatomySolver else null
        val frame = anatomyFrame
        val mesh = muscleMesh
        val scene = sceneFrame
        if (solver == null || frame == null || mesh == null || scene == null) {
            // The 2D renderer never pays for the rest solve, so these stages read zero rather than missing.
            stageTimings.record(FrameStage.ANATOMY_SOLVE, 0L)
            stageTimings.record(FrameStage.ANATOMY_DERIVE, 0L)
            stageTimings.record(FrameStage.ANATOMY_PATHS, 0L)
            stageTimings.record(FrameStage.TUBE_WRITE_UPLOAD, 0L)
            return
        }

        val selection = layers.selection
        if (!selection.showsAnyLayer) {
            skipMuscles(frame, scene, selection)
            return
        }

        val solveStart = System.nanoTime()
        solver.solve(pose, frame)
        val solveNanos = System.nanoTime() - solveStart
        stageTimings.record(FrameStage.ANATOMY_DERIVE, solver.telemetry.deriveNanos)
        stageTimings.record(FrameStage.ANATOMY_PATHS, solver.telemetry.pathsNanos)
        musclesSolved = true

        scene.select(selection)

        var refused = 0
        for (slot in 0 until frame.headCount) {
            if (frame.statuses[slot] != PathStatus.VALID.ordinal) refused++
        }
        muscleHeadsRefused = refused
        muscleInstancesDrawn = frame.renderable.count { it }

        val rebuild = scene.needsRebuild(layers.revision)
        if (selection.showsTubes) {
            val writeStart = System.nanoTime()
            muscleTriangles = mesh.write(frame, scene.geometry, scene.selection)
            tubeMesh?.let { tubes ->
                tubes.upload(scene.geometry, rebuild)
                tubes.setVisible(scene.geometry.indexCount > 0)
            }
            tubeSlotCleared = false
            scene.markBuilt(layers.revision)
            stageTimings.record(FrameStage.TUBE_WRITE_UPLOAD, System.nanoTime() - writeStart)
        } else if (!tubeSlotCleared) {
            // The path still feeds the skinned layer, but a hidden tube must not leave stale vertices
            // uploaded or hold a drawable that only a layer mask keeps invisible.
            val writeStart = System.nanoTime()
            scene.geometry.begin()
            tubeMesh?.setVisible(false)
            tubeMesh?.upload(scene.geometry, rebuild)
            tubeSlotCleared = true
            muscleTriangles = 0
            stageTimings.record(FrameStage.TUBE_WRITE_UPLOAD, System.nanoTime() - writeStart)
        } else {
            stageTimings.record(FrameStage.TUBE_WRITE_UPLOAD, 0L)
        }

        stageTimings.record(FrameStage.ANATOMY_SOLVE, solveNanos)
    }

    /**
     * Nothing is drawn this frame, so nothing may be left solved: the carrier goes back to
     * `NOT_PROCESSED`, the tube drawable is hidden before its stale vertices can reach a frame, and
     * the counters follow the geometry to zero. The next visible frame rebuilds because the toggle
     * that hid the layer also advanced the revision the scene frame is built against.
     */
    private fun skipMuscles(frame: AnatomyFrame, scene: CharacterSceneFrame, selection: MuscleSelection) {
        frame.clear()
        scene.select(selection)
        scene.geometry.begin()
        tubeMesh?.setVisible(false)
        muscleTriangles = 0
        muscleHeadsRefused = 0
        muscleInstancesDrawn = 0
        musclesSolved = false
        tubeSlotCleared = false
        stageTimings.record(FrameStage.ANATOMY_SOLVE, 0L)
        stageTimings.record(FrameStage.ANATOMY_DERIVE, 0L)
        stageTimings.record(FrameStage.ANATOMY_PATHS, 0L)
        stageTimings.record(FrameStage.TUBE_WRITE_UPLOAD, 0L)
    }

    private fun configureScene() {
        // The location owns the key/fill/rim lights and the ambient term: even before any asset
        // exists, the body's PBR pass needs all four, so they are built with the scene.
        val stage = EnvironmentStage(engine, scene, renderer)
        environmentStage = stage
        environmentError = stage.prepareLights()

        view.setShadowType(View.ShadowType.PCF)
        view.setAntiAliasing(View.AntiAliasing.FXAA)
        // A view with no scene draws nothing at all: the surface keeps its default black and even
        // the clear colour never lands.
        view.scene = scene
        view.camera = camera
        view.setPostProcessingEnabled(true)

        // The surface size is not known until the first resize, which re-frames for the aspect it
        // actually got; composing for a square placeholder keeps the first frame composed too.
        applyFraming(PLACEHOLDER_WIDTH, PLACEHOLDER_HEIGHT)
    }

    /**
     * Frames the exercise for the surface it is drawn on: one view for the whole rep, re-derived only
     * when the exercise, the camera preset or the surface aspect changes. All three are inputs, never
     * the current phase.
     */
    private fun applyFraming(width: Int, height: Int) {
        val framing = framer.frame(pose.builder, pose.alternating, width, height, cameraPreset)
        framedView = framing
        viewportWidth = width
        viewportHeight = height
        camera.setLensProjection(
            framing.fovVerticalDegrees.toDouble(), width.toDouble() / height.toDouble(), 0.05, 100.0
        )
        camera.lookAt(
            framing.eyeX.toDouble(), framing.eyeY.toDouble(), framing.eyeZ.toDouble(),
            framing.targetX.toDouble(), framing.targetY.toDouble(), framing.targetZ.toDouble(),
            framing.upX.toDouble(), framing.upY.toDouble(), framing.upZ.toDouble()
        )
    }

    fun attach(textureView: TextureView) {
        if (destroyed) return
        uiHelper.attachTo(textureView)
    }

    fun detach() {
        if (destroyed) return
        uiHelper.detach()
    }

    fun start() {
        if (destroyed || running) return
        running = true
        lastFrameNanos = 0L
        choreographer.removeFrameCallback(frameCallback)
        choreographer.postFrameCallback(frameCallback)
    }

    /**
     * Stops the loop and frees the swap chain, keeping the surface: what a pause must do before the
     * screen goes away. The callback stops first, the driver drains, and only then is the chain freed.
     */
    fun pauseSurface() {
        pause()
        releaseSwapChain()
    }

    /** Rebuilds the chain from the surface this session still holds and starts the loop again. */
    fun resumeSurface() {
        val surface = lastSurface
        if (surface != null && swapChain == null) {
            swapChain = engine.createSwapChain(surface)
            isSurfaceReady = true
        }
        start()
    }

    fun pause() {
        running = false
        choreographer.removeFrameCallback(frameCallback)
    }

    /** The authored layer's instances in solve order; empty until the anatomy is built. */
    val muscleInstances: List<MuscleInstanceId> get() = sceneFrame?.partition?.instances.orEmpty()

    /** The instance a section index carries; the layer above maps it to a muscle, a side and a role. */
    fun muscleSection(section: Int): MuscleInstanceId? = muscleInstances.getOrNull(section)

    /** The role a section's colour slice carries, or [MuscleHighlightLevel.NONE] when it is unlit. */
    fun muscleRole(section: Int): MuscleHighlightLevel =
        muscleStage?.highlightLevel(section) ?: MuscleHighlightLevel.NONE

    fun setMuscleHighlightMode(mode: MuscleHighlightMode) {
        layers.setHighlightMode(mode)
    }

    /**
     * Moves the highlight onto [section] and leaves automatic highlighting for inspection. False when
     * the layer carries no such section, so a tap on the body cannot select a muscle nobody drew.
     */
    fun selectSection(section: Int): Boolean {
        val instance = muscleInstances.getOrNull(section) ?: return false
        layers.selectInstance(instance)
        return true
    }

    /**
     * The section under a viewport pixel, or [MuscleSectionState.NO_SECTION]. The ray is rebuilt from
     * the framing this session already solved, so a tap never re-frames the exercise.
     */
    fun pickSection(pixelX: Float, pixelY: Float): Int {
        val stage = muscleStage ?: return MuscleSectionState.NO_SECTION
        val framing = framedView ?: return MuscleSectionState.NO_SECTION
        val ray = PickRay.through(
            eyeX = framing.eyeX, eyeY = framing.eyeY, eyeZ = framing.eyeZ,
            forwardX = framing.targetX - framing.eyeX,
            forwardY = framing.targetY - framing.eyeY,
            forwardZ = framing.targetZ - framing.eyeZ,
            upX = framing.upX, upY = framing.upY, upZ = framing.upZ,
            fovVerticalDegrees = framing.fovVerticalDegrees,
            width = viewportWidth, height = viewportHeight,
            pixelX = pixelX, pixelY = pixelY
        ) ?: return MuscleSectionState.NO_SECTION
        return stage.pick(ray)
    }

    fun destroy() {
        if (destroyed) return
        destroyed = true
        pause()
        // The render thread drains before anything a queued frame could still reference is freed: the
        // one native crash this layer produced on hardware was in FEngine::loop during a session swap.
        engine.flushAndWait()
        // After the frame loop stops, so no solve is in flight: the lanes are threads, and a session
        // that leaves them parked holds four stacks per exercise switch.
        disposeRig()
        uiHelper.detach()
        releaseSwapChain()
        // The lights are the session's own; the rig's geometry went with the rig.
        environmentSwitch = null
        environmentStage?.destroy()
        environmentStage = null
        engine.destroyRenderer(renderer)
        // The view is bound to the scene, so it is torn down before the scene it points at.
        engine.destroyView(view)
        engine.destroyScene(scene)
        engine.destroyCameraComponent(cameraEntity)
        engine.destroy()
    }

    /** Frees the chain the frames draw into; the caller has already stopped the frame callback. */
    private fun releaseSwapChain() {
        isSurfaceReady = false
        swapChain?.let {
            engine.flushAndWait()
            engine.destroySwapChain(it)
        }
        swapChain = null
    }

    fun diagnostics(): CharacterDiagnostics {
        lastDiagnostics?.takeIf { destroyed }?.let { return it }
        val selectionGate = layers.selection
        val diagnostics = CharacterDiagnostics(
            requested = request,
            activeBackend = backend,
            backendToken = backendLabel,
            attempts = selection.attempts,
            capabilities = capabilities,
            fallbackReason = selection.fallbackReason,
            joints = jointCount,
            morphTargets = morphTargetsByRenderable.values.maxOrNull() ?: 0,
            preset = preset.id,
            morphology = morphology.id,
            frames = frames,
            fps = smoothedFps,
            frameTimeP95Ms = frameTimeP95Nanos() / 1_000_000f,
            hasSurface = swapChain != null,
            running = running,
            error = listOfNotNull(error, anatomyError).joinToString("; ").ifEmpty { null },
            muscleHeads = anatomyFrame?.headCount ?: 0,
            muscleHeadsRefused = muscleHeadsRefused,
            muscleInstancesDrawn = muscleInstancesDrawn,
            muscleTriangles = muscleTriangles,
            musclesSolved = musclesSolved,
            muscleReadings = if (musclesSolved) muscleReadings() else emptyList(),
            anatomyPassCounts = anatomyPassCounts(),
            anatomyPassCap = anatomySolver?.telemetry?.passCap ?: 0,
            muscleAttributes = tubeMesh?.materialAttributes.orEmpty(),
            muscleMaterialError = tubeError,
            muscleMaterialCandidate = tubeMesh?.materialCandidate ?: -1,
            muscleTubeBuilds = tubeMesh?.primitiveBuilds ?: 0,
            muscleAssetSections = muscleStage?.renderableCount ?: 0,
            muscleAssetDrawn = muscleStage?.visibleCount ?: 0,
            muscleAssetLayers = MuscleLayer.entries.filter { it in selectionGate.layers }
                .map { it.name.lowercase(java.util.Locale.US) },
            muscleAssetUploads = muscleStage?.skinUploads ?: 0,
            muscleAssetError = muscleError,
            muscleAssetSelected = muscleStage?.state?.selected ?: MuscleSectionState.NO_SECTION,
            muscleHighlightError = muscleStage?.highlightError,
            muscleHighlightApplied = muscleStage?.highlightApplied == true,
            muscleHighlightMode = selectionGate.highlightMode.name.lowercase(java.util.Locale.US),
            muscleHighlightedSections = muscleStage?.highlightedCount ?: 0,
            muscleHiddenInstances = selectionGate.hidden.map { "${it.muscleId}:${it.side.name}" },
            muscleSelectedInstance = selectionGate.selected?.let { "${it.muscleId}:${it.side.name}" },
            skinMode = skinMode.name.lowercase(java.util.Locale.US),
            skinError = skinMaterial?.refusal,
            hairStyle = appearance.hairStyle.id,
            hairColor = appearance.hairColor.id,
            apparel = appearance.apparel.id,
            skinTone = appearance.skinTone.id,
            apparelDraw = (appearanceStage?.drawState ?: ApparelDraw.HIDDEN).name.lowercase(java.util.Locale.US),
            skinToneError = skinMaterial?.toneRefusal,
            appearanceError = listOfNotNull(
                appearanceError,
                appearanceStage?.failure,
                appearanceStage?.xrayRefusal,
                appearanceStage?.refusal,
                appearanceStage?.degraded?.takeIf { it.isNotEmpty() }
                    ?.let { "the provider has no ${it.joinToString("/")} permutation" }
            ).joinToString("; ").ifEmpty { null },
            appearanceWrites = appearanceSwitch?.let { it.hairWrites + it.apparelWrites + it.skinWrites } ?: 0,
            appearanceLive = appearanceStage?.liveParts ?: 0,
            appearanceBones = appearanceStage?.boneUploads ?: 0,
            environment = environment.id,
            environmentLive = environmentStage?.liveParts ?: 0,
            environmentTriangles = environmentStage?.triangles ?: 0,
            environmentVertices = environmentStage?.vertices ?: 0,
            environmentWrites = environmentSwitch?.writes ?: 0,
            environmentError = listOfNotNull(environmentError, environmentStage?.failure)
                .distinct().joinToString("; ").ifEmpty { null },
            frameStages = stageTimings.readings()
        )
        lastDiagnostics = diagnostics
        return diagnostics
    }

    /**
     * Head-solves by the pass that reported them, index `0` for a refusal before the loop ran.
     * Cumulative for the session: a single frame of the bounded search is too noisy to read.
     */
    private fun anatomyPassCounts(): List<Int> {
        val telemetry = anatomySolver?.telemetry ?: return emptyList()
        val counts = ArrayList<Int>(telemetry.passCap + 1)
        for (pass in 0..telemetry.passCap) counts += telemetry.passCount(pass)
        return counts
    }

    private fun muscleReadings(): List<MuscleHeadReading> {
        val frame = anatomyFrame ?: return emptyList()
        val readings = ArrayList<MuscleHeadReading>(frame.headCount)
        for (slot in 0 until frame.headCount) {
            val state = frame.muscleStates[slot]
            val label = state.headLabel.ifBlank { "head" + state.headIndex }
            readings += MuscleHeadReading(
                head = state.id + " " + state.side.name + " " + label,
                relativePathLengthChange = state.relativePathLengthChange,
                drawn = state.renderable
            )
        }
        return readings
    }

    private fun render(frameTimeNanos: Long) {
        // Everything the UI asked for lands here, before the frame that will draw it: a body built in
        // this step is complete before renderer.beginFrame, and the frame that referenced the body it
        // replaces has already finished.
        applyPending()
        if (!isSurfaceReady) return
        val chain = swapChain ?: return
        if (!uiHelper.isReadyToRender) return
        val started = System.nanoTime()
        val mapper = retargeter ?: return

        val poseStart = System.nanoTime()
        // A paused viewport keeps the frame it stopped on; the loop still runs, so a resize, a camera
        // preset or a body switch still land while the exercise is held.
        val frame = if (paused) heldPose ?: frameProducer.next() else frameProducer.next()
        heldPose = frame
        stageTimings.record(FrameStage.POSE_BUILD, System.nanoTime() - poseStart)

        // A steady frame asks for the mode it already draws and writes nothing; only a toggle lands.
        skinSurface?.apply(layers.selection.skinMode())
        skinMode = skinSurface?.mode ?: SkinMode.OPAQUE
        // The garment follows the same mode: opaque while the body is, blended or hidden under X-ray.
        appearanceStage?.applyXray(skinMode)

        solveMuscles(frame)

        val retargetStart = System.nanoTime()
        mapper.boneMatrices(frame, unitsPerMetre, out = boneMatrices)
        boneBuffer.clear()
        boneBuffer.put(boneMatrices)
        boneBuffer.rewind()
        skinnedRenderables.forEach { entity ->
            val renderable = renderableManager.getInstance(entity)
            if (renderable != 0) {
                boneBuffer.rewind()
                renderableManager.setBonesAsMatrices(renderable, boneBuffer, jointCount, 0)
            }
        }
        // Hair and cloth ride the palette the body was just given: one upload for every part.
        appearanceStage?.uploadBones(boneBuffer, jointCount)
        stageTimings.record(FrameStage.RETARGET_UPLOAD, System.nanoTime() - retargetStart)

        uploadMuscleLayer(layers.selection)

        // beginFrame blocks until the swapchain is free, so this window is the vsync wait and not our work.
        val beginStart = System.nanoTime()
        val began = renderer.beginFrame(chain, frameTimeNanos)
        stageTimings.record(FrameStage.BEGIN_FRAME_WAIT, System.nanoTime() - beginStart)
        if (began) {
            val renderStart = System.nanoTime()
            renderer.render(view)
            renderer.endFrame()
            stageTimings.record(FrameStage.RENDER_END_FRAME, System.nanoTime() - renderStart)
            recordFrameTime(System.nanoTime() - started)
            frames++
        } else {
            // A refused frame draws nothing, and a zero keeps its sample count aligned with the others.
            stageTimings.record(FrameStage.RENDER_END_FRAME, 0L)
        }
    }

    /**
     * Uploads the skinned layer's palette and pushes this frame's per-section decisions. The solved
     * frame is read here and never written: the skinner owns the matrices, the anatomy owns the paths.
     */
    private fun uploadMuscleLayer(selection: MuscleSelection) {
        val stage = muscleStage ?: return
        val frame = anatomyFrame
        val scene = sceneFrame
        if (frame == null || scene == null || !selection.showsMeshes || !musclesSolved) {
            stage.hideAll()
            // Recorded, not skipped: the row must read "this stage did not run" rather than keep a
            // percentile from the last frame the layer was shown.
            stageTimings.record(FrameStage.MUSCLE_SKIN, 0L)
            return
        }
        val start = System.nanoTime()
        if (!stage.skin(frame, boneMatrices)) return
        val partition = scene.partition
        for (section in 0 until partition.size) {
            // A head the solve refused leaves its instance hidden rather than drawing its bind pose
            // over the body; the mask returns on the frame that head solves again.
            stage.setShown(section, selection.showsSection(partition, section, frame))
        }
        stage.setHighlights(
            selection.highlightPlan(partition),
            selection.selected?.let(partition::indexOf) ?: MuscleSectionState.NO_SECTION
        )
        stageTimings.record(FrameStage.MUSCLE_SKIN, System.nanoTime() - start)
    }

    private fun recordFrameTime(nanos: Long) {
        frameTimesNanos[frameTimeCursor] = nanos
        frameTimeCursor = (frameTimeCursor + 1) % frameTimesNanos.size
        if (frameTimeSamples < frameTimesNanos.size) frameTimeSamples++
    }

    private fun frameTimeP95Nanos(): Float {
        if (frameTimeSamples == 0) return 0f
        val sorted = frameTimesNanos.copyOf(frameTimeSamples).apply { sort() }
        val index = ((frameTimeSamples - 1) * 0.95f).toInt().coerceIn(0, frameTimeSamples - 1)
        return sorted[index].toFloat()
    }

    private companion object {
        /** The tag a device run greps for: one line per completed rig swap. */
        const val TAG = "CharacterSession"

        const val FRAME_SAMPLE_COUNT = 120

        /**
         * Four lanes: the frame thread and three workers. The set is deliberately smaller than the
         * cores a handset publishes, because the frame also needs one for the render thread's own work
         * and the tubes' upload, and the solve splits into whole heads rather than finer tasks.
         */
        const val SOLVE_LANES = 4

        /** The square surface the camera is composed for until the first size arrives. */
        const val PLACEHOLDER_WIDTH = 1
        const val PLACEHOLDER_HEIGHT = 1
    }
}
