package com.monkfitness.app.character

import android.content.Context
import android.util.Log
import android.view.Choreographer
import android.view.Surface
import android.view.TextureView
import com.google.android.filament.Camera
import com.google.android.filament.ColorGrading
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
import java.util.concurrent.CopyOnWriteArrayList

/**
 * One live character and every Filament object it owns; [destroy] is the only teardown path.
 *
 * The session outlives the exercise and the bodies it draws. The engine, renderer, scene, view, camera,
 * swap chain and material provider are built once and freed once; an exercise switch, a `Male`/`Female`
 * switch, a camera preset or a fullscreen move all arrive through [submit] and land on the frame thread.
 * Two consecutive gender switches used to build two engines in a row and free the outgoing one while
 * the incoming one bound its first swap chain, which is the native crash the Adreno 735 reported; every
 * body is now built once and kept in [loaded] until [destroy], so a toggle moves entities between the
 * scene and the cache instead of freeing and re-reading an asset.
 */
class CharacterSession(
    private val context: Context,
    private val engine: Engine,
    private val request: BackendRequest,
    private val selection: BackendSelection<Engine>,
    private val capabilities: GraphicsCapabilities,
    initialPreset: CharacterPreset = CharacterPreset.DEFAULT,
    initialPose: StagePose,
    private var definition: SkeletonDefinition = initialPreset.bindDefinition
) {

    private val renderer: Renderer = engine.createRenderer()
    private val scene: Scene = engine.createScene()
    private val view: View = engine.createView()
    /** Filmic colour grading the view owns; freed in [destroy] before the view itself goes. */
    private var colorGrading: ColorGrading? = null
    private val cameraEntity: Int = EntityManager.get().create()
    private val camera: Camera = engine.createCamera(cameraEntity)
    private val renderableManager = engine.renderableManager
    private val uiHelper = UiHelper(UiHelper.ContextErrorPolicy.DONT_CHECK)
    private val choreographer = Choreographer.getInstance()
    private var pipeline = SkeletonPipeline(definition)
    private var framer = ExerciseCameraFramer3D(definition)
    private var framerSettings = ExerciseCameraFramer3D.Settings()
    private var currentInsetFraction: Float? = null

    /** Everything the UI thread has asked for since the last frame; never read outside [render]. */
    private val commands = StageCommandQueue()

    /** The bodies this session has loaded, and the guard that frees each of them exactly once. */
    private val rigs = RigGenerations()

    /** Every body this viewport has built, by preset id: a toggle re-attaches one, it does not load. */
    private val loaded = LinkedHashMap<String, RigBody>(CharacterPreset.entries.size)

    /** The body in the scene; every other loaded body stays cached beside it, out of the scene. */
    private var active: RigBody? = null

    /** The preset the caller last asked for; [activePreset] is the body that request resolved to. */
    private var preset: CharacterPreset = initialPreset

    /**
     * Listeners told which body is in the scene, on the frame thread, after every applied or refused
     * request. The control strip binds its chips to this rather than to its own request: a swap the
     * session cannot perform must not leave a chip naming a body that is not drawn.
     */
    private val presetListeners = CopyOnWriteArrayList<(CharacterPreset) -> Unit>()

    /** Subscribes to the body actually in the scene; the returned lambda unsubscribes. */
    fun observePreset(listener: (CharacterPreset) -> Unit): () -> Unit {
        presetListeners.add(listener)
        return { presetListeners.remove(listener) }
    }

    /** Tells every listener which body the scene holds; [activePreset], never the request. */
    private fun publishPreset() {
        val applied = activePreset
        // A body switch re-stands on the new bind; drop the held stand so it is re-authored.
        if (applied.bindDefinition !== frameProducerBind) {
            frameProducer.rebindStand(applied.bindDefinition)
            frameProducerBind = applied.bindDefinition
            heldPose = null
            heldStanding = false
        }
        for (listener in presetListeners) listener(applied)
    }
    private var pose: StagePose = initialPose
    private var frameProducer =
        CharacterFrameProducer(pipeline, initialPose.builder.metadata, initialPose.source, preset.bindDefinition)
    private var frameProducerBind: SkeletonDefinition = preset.bindDefinition
    private var cameraPreset: CameraPreset = CameraPreset.DEFAULT
    private var paused = false

    /** Whether the debug host has asked for the rig's secondary-motion chains; off in production. */
    private var secondaryDemo = false
    private var heldPose: SkeletonPose? = null
    private var heldStanding = false
    private var highlightResolver: StageHighlightResolver = { MuscleHighlightPlan.NONE }

    private var swapChain: SwapChain? = null
    /** The surface the chain was made from, so a pause can free the chain and a resume rebuild it. */
    private var lastSurface: Surface? = null

    /**
     * The one material provider every body, room and layer in this session draws from.
     *
     * It is the session's, not a body's: the room's geometry and a cached body's instances must
     * outlive a `Male`/`Female` toggle, and a provider freed under them is a handle the next frame
     * reads. Materials are only destroyed in [destroy], after the last stage that holds an instance.
     */
    private val materialProvider: UbershaderProvider = UbershaderProvider(engine)

    private var morphology: Morphology = Morphology.NEUTRAL

    /** The dev-only layer switchboard: toggled from the debug overlay, read by the diagnostics. */
    val layers: CharacterLayerController = CharacterLayerController()

    private var appearance: Appearance = AppearanceDefaults.forPreset(initialPreset)
    private var environmentStage: EnvironmentStage? = null
    private var environmentSwitch: EnvironmentSwitch? = null
    private var environment: CharacterEnvironment = CharacterEnvironment.DEFAULT
    private var environmentError: String? = null
    private var skinMode: SkinMode = SkinMode.OPAQUE


    private var destroyed = false
    private var lastFrameNanos = 0L
    private var smoothedFps = 0f
    private var frames = 0L
    /** True between a surface arriving and the driver taking it away; the loop honours it. */
    private var isSurfaceReady = false
    /** The framing the camera was last placed with; a tap rebuilds its ray from it, never a new frame. */
    private var framedView: CameraView3D? = null
    /** The preset's own view, before the user's orbit/zoom/pan is laid over it. */
    private var canonicalView: CameraView3D? = null
    private var userCamera: UserCamera3D = UserCamera3D.IDENTITY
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

    /** The body this session draws; a preset request moves it on the frame thread. */
    val activePreset: CharacterPreset get() = active?.preset ?: preset

    /** The generation that owns the live body's Filament resources, or [RigGenerations.NONE]. */
    val rigId: Int get() = active?.generation ?: RigGenerations.NONE

    /** How many bodies this viewport has built and kept; a swap past the first adds none. */
    val cachedRigCount: Int get() = loaded.size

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
        // The room is the session's, not a body's: built once from the shared provider, so no swap
        // has to rebuild it and the lights never leave the scene.
        prepareEnvironment()
        val body = loadRig(preset) ?: return error ?: "${preset.id} could not be loaded"
        active = body
        body.attach()
        environmentStage?.rebind()
        applyExposure()
        publishPreset()
        Log.i(
            TAG,
            "session start backend=${engine.backend} preset=${preset.id} room=${environment.id} " +
                "indirectIntensity=${environmentStage?.ambientLux ?: 0f} " +
                "keyLux=${environmentStage?.keyLux ?: 0f} ev100=${environment.exposure.ev100}"
        )
        return null
    }

    /** Hands the frame thread a state change. Safe from the main thread; none of it touches Filament. */
    fun submit(update: StageUpdate) = commands.post(update)

    fun submitPose(pose: StagePose) = commands.submitPose(pose)

    fun submitMorphology(morphology: Morphology) = commands.submitMorphology(morphology)

    fun submitEnvironment(environment: CharacterEnvironment) = commands.submitEnvironment(environment)

    fun submitCamera(camera: CameraPreset) = commands.submitCamera(camera)

    /** The user's drag/pinch layer over the preset framing; identity returns to the preset view. */
    fun submitUserCamera(camera: UserCamera3D) = commands.submitUserCamera(camera)

    /** The measured share of the viewport hidden by the control strip, so the fit clears it. */
    fun submitBottomInset(fraction: Float) = commands.submitBottomInset(fraction)

    fun submitPaused(paused: Boolean) = commands.submitPaused(paused)

    /** Turns the rig's secondary-motion chains on or off; a shipped body declares none. */
    fun submitSecondary(enabled: Boolean) = commands.submitSecondary(enabled)

    /** Adopts the roles the active exercise resolves to; re-resolved after every rig load. */
    fun submitHighlight(resolver: StageHighlightResolver) = commands.submitHighlight(resolver)

    /** The appearance this session draws; a caller that has not set one reads the preset's look. */
    val appearanceSettings: Appearance get() = appearance

    /** The location this session draws; a caller that has not set one reads the default. */
    val environmentSettings: CharacterEnvironment get() = environment

    /** The camera preset this session frames with. */
    val cameraSettings: CameraPreset get() = cameraPreset

    val isPaused: Boolean get() = paused

    /**
     * Builds the body for [next] once and keeps it for the session's life. Null means the load
     * failed, [error] says why, and the body already in the scene stays — a swap never leaves the
     * viewport empty because the incoming asset was broken.
     */
    private fun loadRig(next: CharacterPreset): RigBody? {
        loaded[next.id]?.let { return it }
        val body = RigBody(next, rigs.begin())
        val failure = body.load()
        if (failure == null) {
            loaded[next.id] = body
            Log.i(TAG, "load preset=${next.id} rig=${body.generation} cached=${loaded.size} frames=$frames")
            return body
        }
        error = failure
        Log.w(TAG, "load preset=${next.id} rig=${body.generation} failed: $failure")
        // Whatever the failed load built is freed now, and the generation is retired with it, so the
        // teardown at session close cannot reach a half-built body a second time.
        body.release()
        return null
    }

    /**
     * Puts [next] in the scene. A body this session has already built is taken out of the cache and
     * re-attached — no asset is read, no provider is rebuilt — and only a preset it has never drawn is
     * loaded. The session's own state (the look, the weights, the highlight plan) is re-applied to the
     * incoming body, because a cached body comes back wearing what it left in.
     */
    private fun showRig(next: CharacterPreset) {
        val target = loadRig(next)
        if (target == null) {
            // A refused swap leaves the request unanswered: `preset` keeps naming the body in the
            // scene, so the next identical request is retried instead of being read as applied, and
            // the listeners hear the body that is still drawn.
            publishPreset()
            return
        }
        preset = next
        // Pipeline and framer follow the body: poses are finalised and framed against the active
        // preset's bind definition, so a switch re-derives both or the new body's bind stance is
        // posed at the old one's angles (the 41° garment shear). The frame producer holds the
        // pipeline instance it was built with, so it is re-derived with the new one or the paused
        // stand keeps finalising through the outgoing body's definition.
        definition = next.bindDefinition
        pipeline = SkeletonPipeline(next.bindDefinition)
        framer = ExerciseCameraFramer3D(definition, framerSettings)
        frameProducer = CharacterFrameProducer(pipeline, pose.builder.metadata, pose.source, next.bindDefinition)
        frameProducerBind = next.bindDefinition
        heldPose = null
        heldStanding = false
        val current = active
        if (target === current) return
        // The drain precedes the scene write for the same reason it precedes a free: `endFrame` only
        // submits, so on Vulkan a frame that still walks the outgoing body's entities is in flight.
        engine.flushAndWait()
        current?.detach()
        active = target
        target.attach()
        // The room outlives the body, but the scene the new one just joined has to be told its
        // indirect light and lights again: a cached body comes back to a scene that never lost them,
        // and a first load returns to one that already has them, so this is a re-assert, not a rebuild.
        environmentStage?.rebind()
        reframe()
        publishPreset()
        Log.i(
            TAG,
            "show preset=${next.id} rig=${target.generation} cached=${loaded.size} " +
                "attached=${target.inScene} frames=$frames"
        )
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
            frameProducer = CharacterFrameProducer(
                pipeline, next.builder.metadata, next.source, activePreset.bindDefinition
            )
            heldPose = null
            heldStanding = false
            // The view belongs to the exercise, not to the stage: a switch re-derives it.
            reframe()
        }
        update.camera?.let { next ->
            if (next != cameraPreset) {
                cameraPreset = next
                // A preset is a canonical view, so the user's own orbit/zoom/pan is dropped with it.
                userCamera = UserCamera3D.IDENTITY
                reframe()
            }
        }
        update.userCamera?.let { next ->
            if (next != userCamera) {
                userCamera = next
                applyUserCamera()
            }
        }
        update.bottomInsetFraction?.let { next ->
            // Same 0.45 cap as ExerciseCameraFramer3D.Settings.bottomInsetFraction accepts.
            val clamped = next.coerceIn(0f, 0.45f)
            if (currentInsetFraction == null ||
                kotlin.math.abs(clamped - currentInsetFraction!!) > 0.005f
            ) {
                currentInsetFraction = clamped
                framerSettings = framerSettings.copy(bottomInsetFraction = clamped)
                framer = ExerciseCameraFramer3D(definition, framerSettings)
                reframe()
            }
        }
        update.preset?.let { next ->
            if (next != preset || active == null) showRig(next)
        }
        update.morphology?.let { applyMorphology(it) }
        // The look is cut for one body's measurements, so it only lands on the body it was asked with:
        // beside a refused swap it would dress this rig in the other preset's garment.
        update.appearance?.let { next ->
            if (update.preset == null || preset == update.preset) setAppearanceNow(next)
        }
        update.environment?.let { setEnvironmentNow(it) }
        update.highlight?.let {
            highlightResolver = it
            applyHighlight()
        }
        update.paused?.let { paused = it }
        update.secondary?.let { enabled ->
            secondaryDemo = enabled
            applySecondary(active)
        }
    }

    /**
     * Installs the rig's spring chains: the ones the preset's own cloth declares, plus the debug
     * host's finger chains when it asks for them.
     *
     * A shipped rig that declares cloth chains gets them in production — the secondary pass is not a
     * debug-only layer, and a robe whose hem cannot move is a static skirt.
     */
    private fun applySecondary(body: RigBody?, target: CharacterPreset = preset) {
        val mapper = body?.retargeter ?: return
        val rig = body.rig ?: return
        // The preset is passed in, not read from the field: a body is built before the session adopts
        // it, so the field still names the body being replaced when the chains are installed.
        val declared = SpringChains.forPreset(target, rig)
        val chains = if (secondaryDemo) declared + SpringChains.digits(rig) else declared
        mapper.springs = if (chains.isEmpty()) null else SpringBoneSolver(rig, chains)
        mapper.springCapsules = if (chains.isEmpty()) null else
            SpringCapsules(rig, BodyCapsuleSet.forPreset(target))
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
        active?.morphologySwitch?.apply(next)
    }

    /**
     * Moves the wardrobe to [next]. The switch reads which of the four axes moved and writes only
     * those, so a colour change cannot rewrite the garment and a steady frame writes nothing.
     */
    private fun setAppearanceNow(next: Appearance) {
        appearance = next
        active?.appearanceSwitch?.apply(next)
    }

    /**
     * Moves the location to [next]. The stage was built at load and the switch guards the write, so a
     * location change costs one call, one lens and a steady frame costs none.
     */
    private fun setEnvironmentNow(next: CharacterEnvironment) {
        environment = next
        environmentSwitch?.apply(next)
        applyExposure()
        Log.i(
            TAG,
            "environment room=${next.id} indirectIntensity=${environmentStage?.ambientLux ?: 0f} " +
                "keyLux=${next.key.intensity} ev100=${next.exposure.ev100} " +
                "parts=${environmentStage?.liveParts ?: 0} triangles=${environmentStage?.triangles ?: 0} " +
                "skybox=${environmentStage?.hasSkybox ?: false} " +
                "skyboxError=${environmentStage?.skyboxFailure}"
        )
    }

    /** The location owns the lens: its lux and its exposure are one decision, so they move together. */
    private fun applyExposure() {
        val exposure = environment.exposure
        camera.setExposure(exposure.aperture, exposure.shutterSpeed, exposure.sensitivity)
    }

    /**
     * Generates the three locations and uploads them once, from the session's provider. A refusal is
     * reported and the body still draws: the environment is a backdrop, never a reason to fail the
     * character. Built once, because the provider and the lights outlive every body.
     */
    private fun prepareEnvironment() {
        if (environmentSwitch != null) return
        val stage = environmentStage ?: return
        try {
            val failure = stage.prepareGeometry(materialProvider)
            environmentSwitch = EnvironmentSwitch(stage, environment)
            stage.apply(environment)
            environmentError = failure
            // A location that could not build is the one thing that leaves the viewport showing the
            // clear colour, so the reason ships in the log rather than only in the debug overlay.
            Log.i(
                TAG,
                "environment room=${environment.id} indirectIntensity=${stage.ambientLux} " +
                    "keyLux=${environment.key.intensity} parts=${stage.liveParts} " +
                    "triangles=${stage.triangles} error=${failure ?: "-"}"
            )
        } catch (error: Throwable) {
            environmentError = "${error.javaClass.simpleName}: ${error.message.orEmpty()}".trim()
            Log.w(TAG, "environment room=${environment.id} failed: $environmentError")
        }
    }

    private fun configureScene() {
        // The location owns the key/fill/rim lights and the ambient term: even before any asset
        // exists, the body's PBR pass needs all four, so they are built with the scene.
        val stage = EnvironmentStage(engine, scene, renderer, context.assets)
        environmentStage = stage
        environmentError = stage.prepareLights()

        view.setShadowType(View.ShadowType.PCF)
        // Grounded shadows: the key light is the caster, the drawn floor the receiver. Enabled here
        // rather than per location, because a view that never turns shadowing on draws every frame as
        // if the figure were floating.
        view.setShadowingEnabled(true)
        view.setSoftShadowOptions(View.SoftShadowOptions().apply {
            penumbraScale = 1.0f
            penumbraRatioScale = 1.0f
        })
        view.setAntiAliasing(View.AntiAliasing.FXAA)
        // A view with no scene draws nothing at all: the surface keeps its default black and even
        // the clear colour never lands.
        view.scene = scene
        view.camera = camera
        view.setPostProcessingEnabled(true)
        // A 60–90 klux key over a bright skin albedo clips straight to white under a linear transfer:
        // the shoulder, scapula and spine planes all wash into one flat silhouette. ACES (filmic)
        // rolls those highlights off instead of clipping, so the specular and diffuse shading the
        // three-band IBL produces below actually reads as anatomy on device.
        view.setToneMapping(View.ToneMapping.ACES)
        colorGrading = ColorGrading.Builder()
            .toneMapping(ColorGrading.ToneMapping.ACES)
            .quality(ColorGrading.QualityLevel.MEDIUM)
            .luminanceScaling(true)
            .gamutMapping(true)
            .build(engine)
        view.setColorGrading(colorGrading!!)
        // Before the first frame: the default lens is a sunny-16 daylight exposure, and a room lit by
        // a 60–90 klux key through it lands anywhere but in the midtones.
        applyExposure()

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
        // While the paused stand is held, frame the stand itself: the exercise envelope tops out
        // below a standing crown (a squat's peak pose), so framing against it crops the head of
        // the figure the customizer is showing. Playing frames the exercise as before.
        val standing = paused && heldStanding
        val builder = if (standing) frameProducer.standingBuilder else pose.builder
        val framed = framer.frame(builder, pose.alternating, width, height, cameraPreset)
        val framing = if (standing) standingPreviewView(framed) else framed
        canonicalView = framing
        viewportWidth = width
        viewportHeight = height
        // setProjection takes degrees; setLensProjection would read the 45 as a 45 mm focal length
        // and narrow the lens (a ~37 degree vertical FOV on the card), which cut heads off. The
        // framer and its invariant tests are all written against the vertical FOV, so use it.
        camera.setProjection(
            framing.fovVerticalDegrees.toDouble(), width.toDouble() / height.toDouble(), 0.05, 100.0
        )
        // The backdrop is authored in a dropped frame, so the direction the lens actually points is
        // the one number that decides where its rail lands: log it beside the framing it belongs to.
        val lookX = (framing.targetX - framing.eyeX).toDouble()
        val lookY = (framing.targetY - framing.eyeY).toDouble()
        val lookZ = (framing.targetZ - framing.eyeZ).toDouble()
        val pitch = Math.toDegrees(kotlin.math.atan2(lookY, kotlin.math.hypot(lookX, lookZ)))
        val distance = kotlin.math.sqrt(lookX * lookX + lookY * lookY + lookZ * lookZ)
        Log.i(TAG, "framing pitch=${"%.1f".format(pitch)} fov=${framing.fovVerticalDegrees} " +
            "surface=${width}x$height dist=${"%.2f".format(distance)} " +
            "targetY=${"%.2f".format(framing.targetY)}")
        applyUserCamera()
    }

    /**
     * The paused standing preview aims into the control-strip-aware band, which lowers the eye to
     * shin height and leaves the figure in a low-angle, ~10-degree-upward perspective. Lift the eye
     * onto the chest line (and the target a little), then pull back ~8% so the raised camera still
     * keeps the crown inside the frame and the figure clear of the control sheet.
     */
    private fun standingPreviewView(view: CameraView3D): CameraView3D {
        val targetLift = 0.10f
        val eyeLift = 0.55f
        val pullBack = 1.08f
        val dx = view.eyeX - view.targetX
        val dz = view.eyeZ - view.targetZ
        return view.copy(
            targetY = view.targetY + targetLift,
            eyeY = view.eyeY + eyeLift,
            eyeX = view.targetX + dx * pullBack,
            eyeZ = view.targetZ + dz * pullBack
        )
    }

    /**
     * Places the eye on top of the cached canonical framing. Called on every gesture event at most
     * once: it reads no skeleton, uploads nothing, and touches only the camera and the framed view
     * the pick ray is built from.
     */
    private fun applyUserCamera() {
        val canonical = canonicalView ?: return
        val framing = userCamera.applyTo(canonical)
        framedView = framing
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
    val muscleInstances: List<MuscleInstanceId>
        get() = active?.sceneFrame?.partition?.instances.orEmpty()

    /** The instance a section index carries; the layer above maps it to a muscle, a side and a role. */
    fun muscleSection(section: Int): MuscleInstanceId? = muscleInstances.getOrNull(section)

    /** The role a section's colour slice carries, or [MuscleHighlightLevel.NONE] when it is unlit. */
    fun muscleRole(section: Int): MuscleHighlightLevel =
        active?.muscleStage?.highlightLevel(section) ?: MuscleHighlightLevel.NONE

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
        val stage = active?.muscleStage ?: return MuscleSectionState.NO_SECTION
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
        // Every body this viewport built goes now, and only now: a swap keeps them, so this is the one
        // place an asset, a stage or a material instance is freed. The drain above covers all of them.
        active?.detach()
        active = null
        for (body in loaded.values) body.release()
        loaded.clear()
        uiHelper.detach()
        releaseSwapChain()
        // The room shares the provider the bodies used, so it goes before the materials do.
        environmentSwitch = null
        environmentStage?.destroy()
        environmentStage = null
        // Materials outlive every instance that referenced them, including the room's.
        materialProvider.destroyMaterials()
        materialProvider.destroy()
        engine.destroyRenderer(renderer)
        // The view is bound to the scene, so it is torn down before the scene it points at.
        engine.destroyView(view)
        // The grading LUT is a separate engine object; free it only once the view that sampled it is
        // gone, so no teardown path can leave the view holding a destroyed grading pointer.
        colorGrading?.let { engine.destroyColorGrading(it) }
        colorGrading = null
        engine.destroyScene(scene)
        engine.destroyCameraComponent(cameraEntity)
        engine.destroy()
    }

    /**
     * Frees the chain the frames draw into; the caller has already stopped the frame callback.
     *
     * The field is cleared before the destroy, not after: a frame that reads a chain being freed is the
     * `use-after-free of Handle` this session reported inside `beginFrame`, and a driver that frees the
     * handle asynchronously widens that window past the call.
     */
    private fun releaseSwapChain() {
        isSurfaceReady = false
        val chain = swapChain ?: return
        swapChain = null
        engine.flushAndWait()
        engine.destroySwapChain(chain)
    }

    fun diagnostics(): CharacterDiagnostics {
        lastDiagnostics?.takeIf { destroyed }?.let { return it }
        val selectionGate = layers.selection
        val body = active
        val solved = body?.musclesSolved == true
        val diagnostics = CharacterDiagnostics(
            requested = request,
            activeBackend = backend,
            backendToken = backendLabel,
            attempts = selection.attempts,
            capabilities = capabilities,
            fallbackReason = selection.fallbackReason,
            joints = body?.jointCount ?: 0,
            morphTargets = body?.morphTargetsByRenderable?.values?.maxOrNull() ?: 0,
            preset = activePreset.id,
            morphology = morphology.id,
            frames = frames,
            fps = smoothedFps,
            frameTimeP95Ms = frameTimeP95Nanos() / 1_000_000f,
            hasSurface = swapChain != null,
            running = running,
            error = listOfNotNull(error, body?.anatomyError).joinToString("; ").ifEmpty { null },
            muscleHeads = body?.anatomyFrame?.headCount ?: 0,
            muscleHeadsRefused = body?.muscleHeadsRefused ?: 0,
            muscleInstancesDrawn = body?.muscleInstancesDrawn ?: 0,
            muscleTriangles = body?.muscleTriangles ?: 0,
            musclesSolved = solved,
            muscleReadings = if (solved) muscleReadings() else emptyList(),
            anatomyPassCounts = anatomyPassCounts(),
            anatomyPassCap = body?.anatomySolver?.telemetry?.passCap ?: 0,
            muscleAttributes = body?.tubeMesh?.materialAttributes.orEmpty(),
            muscleMaterialError = body?.tubeError,
            muscleMaterialCandidate = body?.tubeMesh?.materialCandidate ?: -1,
            muscleTubeBuilds = body?.tubeMesh?.primitiveBuilds ?: 0,
            muscleAssetSections = body?.muscleStage?.renderableCount ?: 0,
            muscleAssetDrawn = body?.muscleStage?.visibleCount ?: 0,
            muscleAssetLayers = MuscleLayer.entries.filter { it in selectionGate.layers }
                .map { it.name.lowercase(java.util.Locale.US) },
            muscleAssetUploads = body?.muscleStage?.skinUploads ?: 0,
            muscleAssetError = body?.muscleError,
            muscleAssetSelected = body?.muscleStage?.state?.selected ?: MuscleSectionState.NO_SECTION,
            muscleHighlightError = body?.muscleStage?.highlightError,
            muscleHighlightApplied = body?.muscleStage?.highlightApplied == true,
            muscleHighlightMode = selectionGate.highlightMode.name.lowercase(java.util.Locale.US),
            muscleHighlightedSections = body?.muscleStage?.highlightedCount ?: 0,
            muscleHiddenInstances = selectionGate.hidden.map { "${it.muscleId}:${it.side.name}" },
            muscleSelectedInstance = selectionGate.selected?.let { "${it.muscleId}:${it.side.name}" },
            skinMode = skinMode.name.lowercase(java.util.Locale.US),
            skinError = body?.skinMaterial?.refusal,
            hairStyle = appearance.hairStyle.id,
            hairColor = appearance.hairColor.id,
            apparel = appearance.apparel.id,
            skinTone = appearance.skinTone.id,
            apparelDraw = (body?.appearanceStage?.drawState ?: ApparelDraw.HIDDEN)
                .name.lowercase(java.util.Locale.US),
            skinToneError = body?.skinMaterial?.toneRefusal,
            appearanceError = listOfNotNull(
                body?.appearanceError,
                body?.appearanceStage?.failure,
                body?.appearanceStage?.refusal,
                body?.appearanceStage?.degraded?.takeIf { it.isNotEmpty() }
                    ?.let { "the provider has no ${it.joinToString("/")} permutation" }
            ).joinToString("; ").ifEmpty { null },
            appearanceWrites = body?.appearanceSwitch
                ?.let { it.hairWrites + it.apparelWrites + it.skinWrites } ?: 0,
            appearanceLive = body?.appearanceStage?.liveParts ?: 0,
            sceneRenderables = SceneBudget.active(
                body?.muscleStage?.livePartitions ?: 0, appearance, skinMode
            ),
            sceneCeiling = SceneBudget.ceiling(skinMode),
            appearanceBones = body?.appearanceStage?.boneUploads ?: 0,
            environment = environment.id,
            environmentLive = environmentStage?.liveParts ?: 0,
            environmentTriangles = environmentStage?.triangles ?: 0,
            environmentVertices = environmentStage?.vertices ?: 0,
            environmentWrites = environmentSwitch?.writes ?: 0,
            environmentError = listOfNotNull(environmentError, environmentStage?.failure)
                .distinct().joinToString("; ").ifEmpty { null },
            frameStages = stageTimings.readings(),
            romCorrections = body?.biomechanics?.report?.romCorrections ?: 0,
            capsulePasses = body?.biomechanics?.report?.capsulePasses ?: 0,
            worstPenetrationMetres = body?.biomechanics?.report?.worstPenetrationMetres ?: 0f,
            contractionSections = body?.activeSections() ?: 0,
            contractionWrites = body?.muscleStage?.contractionWrites ?: 0,
            springChains = body?.retargeter?.springs?.chainCount ?: 0,
            springDisplacementMetres = body?.retargeter?.springs?.report?.maxDisplacementMetres ?: 0f,
            springCapsulePushes = body?.retargeter?.springs?.report?.capsuleCorrections ?: 0
        )
        lastDiagnostics = diagnostics
        return diagnostics
    }

    /**
     * Head-solves by the pass that reported them, index `0` for a refusal before the loop ran.
     * Cumulative for the session: a single frame of the bounded search is too noisy to read.
     */
    private fun anatomyPassCounts(): List<Int> {
        val telemetry = active?.anatomySolver?.telemetry ?: return emptyList()
        val counts = ArrayList<Int>(telemetry.passCap + 1)
        for (pass in 0..telemetry.passCap) counts += telemetry.passCount(pass)
        return counts
    }

    private fun muscleReadings(): List<MuscleHeadReading> {
        val frame = active?.anatomyFrame ?: return emptyList()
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
        if (!uiHelper.isReadyToRender) return
        val body = active ?: return
        val started = System.nanoTime()
        val mapper = body.retargeter ?: return

        val poseStart = System.nanoTime()
        // A paused viewport holds the rig's plumb stand rather than the rep it happened to stop on:
        // the customizer is there to look at the body and the garment, and a half-rep reads as a
        // postural fault. The loop still runs, so a resize, a camera preset or a body switch still
        // land while the stand is held.
        val frame = if (paused) {
            if (!heldStanding) {
                heldPose = frameProducer.standingFrame()
                heldStanding = true
                // The stand is framed, not the exercise it interrupted: re-derive the view now
                // that the sampled envelope is the stand's own (see applyFraming).
                reframe()
            }
            heldPose!!
        } else {
            if (heldStanding) reframe()
            heldStanding = false
            frameProducer.next()
        }
        stageTimings.record(FrameStage.POSE_BUILD, System.nanoTime() - poseStart)

        // A steady frame asks for the mode it already draws and writes nothing; only a toggle lands.
        body.skinSurface?.apply(layers.selection.skinMode())
        skinMode = body.skinSurface?.mode ?: SkinMode.OPAQUE
        // The garment follows the same mode: opaque while the body is, blended or hidden under X-ray.
        body.appearanceStage?.applyXray(skinMode)

        body.solveMuscles(frame)
        body.uploadPoseMorphs(frame, standing = heldStanding)

        val retargetStart = System.nanoTime()
        mapper.boneMatrices(frame, body.unitsPerMetre, out = body.boneMatrices)
        body.boneBuffer.clear()
        body.boneBuffer.put(body.boneMatrices)
        body.boneBuffer.rewind()
        body.skinnedRenderables.forEach { entity ->
            val renderable = renderableManager.getInstance(entity)
            if (renderable != 0) {
                body.boneBuffer.rewind()
                renderableManager.setBonesAsMatrices(renderable, body.boneBuffer, body.jointCount, 0)
            }
        }
        // Hair and cloth ride the palette the body was just given: one upload for every part.
        body.appearanceStage?.uploadBones(body.boneBuffer, body.jointCount)
        stageTimings.record(FrameStage.RETARGET_UPLOAD, System.nanoTime() - retargetStart)

        body.uploadMuscleLayer(layers.selection)

        // The chain is read here and not at the top of the frame: everything above runs for
        // milliseconds, and a surface torn down in that window frees the handle this frame would draw
        // into. A frame that finds no chain draws nothing, which is what a teardown asked for.
        val chain = swapChain
        if (chain == null || !isSurfaceReady) return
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

    /**
     * One loaded body and every Filament object that belongs to it.
     *
     * A `Male`/`Female` toggle used to free the outgoing body and load the incoming one in the same
     * frame. On both backends a repeated toggle then died in `SkinMaterialSurface.destroy`, on an
     * instance whose provider the previous swap had already destroyed. A body is therefore built once
     * per preset and kept for the session's life: the swap takes one body's entities out of the scene
     * and puts the other's in, nothing is read from disk, and nothing is freed until [release], which
     * only [destroy] reaches. The provider, the room and the lights stay the session's.
     */
    private inner class RigBody(val preset: CharacterPreset, val generation: Int) {

        var assetLoader: AssetLoader? = null
        var asset: FilamentAsset? = null
        var skinnedRenderables: IntArray = IntArray(0)

        /**
         * The asset's own ground quad renderables. Every drawn environment supplies its own floor, so
         * the stale white GLB quad is taken out of the scene in [attach]; it would otherwise sit at
         * the same height as the deck, hide its tiles and swallow the contact shadow. The asset file
         * is untouched — only the live entities are held off the scene.
         */
        var groundRenderables: IntArray = IntArray(0)
        var morphTargetsByRenderable: Map<Int, Int> = emptyMap()
        var boneMatrices = FloatArray(0)
        var boneBuffer: FloatBuffer = ByteBuffer.allocateDirect(16)
            .order(ByteOrder.nativeOrder()).asFloatBuffer()
        var jointCount = 0
        var unitsPerMetre = 1f

        var retargeter: PoseRetargeter? = null
        /** The parsed asset this body animates; the spring chains are built over its own bones. */
        var rig: GltfRig? = null
        /** One upload buffer per asset target count, allocated at load and rewritten in place. */
        var morphUpload = FloatArray(0)
        var morphWeights: MorphWeightSet? = null
        /** Built with the body, so a body that returns is told the weights it is already wearing. */
        var morphologySwitch = MorphologySwitch { next -> uploadMorphology(next) }

        var anatomySolver: AnatomySolver? = null
        /** The solved joint angles the contraction weights are read from; null until the body loads. */
        var biomechanics: BiomechanicsSolver? = null
        /** This body's contraction weights, one per channel per side; rewritten from the solve. */
        val contraction = MuscleContraction()
        val contractionAngles = FloatArray(ContractionChannel.entries.size * MuscleContraction.SIDE_COUNT)
        /** Which contraction channel each of this layer's sections rides, `channel * sides + side`. */
        var sectionContraction = IntArray(0)
        /** One weight per section, rewritten from this frame's channel weights. */
        var sectionWeights = FloatArray(0)

        /** Sections carrying a contraction weight above the rewrite tolerance this frame. */
        fun activeSections(): Int {
            var count = 0
            for (index in 0 until sectionWeights.size) {
                if (sectionWeights[index] > MuscleContraction.CHANGE_TOLERANCE) count++
            }
            return count
        }
        var anatomyFrame: AnatomyFrame? = null
        var muscleMesh: ProceduralMuscleMesh? = null
        var sceneFrame: CharacterSceneFrame? = null
        var tubeMesh: TubeMesh? = null
        var tubeError: String? = null
        var tubeSlotCleared = false
        var muscleStage: MuscleLayerStage? = null
        var muscleError: String? = null
        var musclesSolved = false
        var muscleTriangles = 0
        var muscleHeadsRefused = 0
        var muscleInstancesDrawn = 0
        var anatomyError: String? = null

        var skinSurface: SkinSurfaceSwitch? = null
        var skinMaterial: SkinMaterialSurface? = null
        var appearanceStage: AppearanceStage? = null
        var appearanceSwitch: AppearanceSwitch? = null
        var appearanceError: String? = null
        /** The body's own joint names, in palette order: the contract hair and cloth are skinned to. */
        var bodyJointNames: List<String> = emptyList()

        /** True while this body's entities are in the scene; a cached body's are not. */
        var inScene = false

        /**
         * Reads and binds this body's asset. Returns the failure, or null when the body is complete;
         * the caller attaches it, so nothing here touches the scene.
         */
        fun load(): String? {
            val assetPath = preset.bodyAssetPath
            return try {
                val bytes = context.assets.open(assetPath).use { it.readBytes() }
                val buffer = ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder())
                buffer.put(bytes)
                buffer.rewind()

                val loader = AssetLoader(engine, materialProvider, EntityManager.get())
                assetLoader = loader
                val loaded = loader.createAsset(buffer) ?: return "gltfio could not load $assetPath"
                asset = loaded

                val resources = ResourceLoader(engine)
                try {
                    resources.loadResources(loaded)
                } finally {
                    resources.destroy()
                }

                val rig = GltfRig.parse(bytes)
                this@RigBody.rig = rig
                bodyJointNames = rig.jointNodes.map { rig.nodes[it].name }
                val boneByJoint = MonkJointResolver.resolve(rig)
                val biomechanics = BiomechanicsSolver(
                    rig,
                    RomProfile.forPreset(preset),
                    BodyCapsuleSet.forPreset(preset),
                    floorY = 0f
                )
                this@RigBody.biomechanics = biomechanics
                val mapper = PoseRetargeter(
                    rig, boneByJoint, BoneMap.basis, preset.bindDefinition, biomechanics,
                    meshArmAbductionDegrees = preset.meshArmAbductionDegrees
                )
                retargeter = mapper
                applySecondary(this@RigBody, preset)

                val instance = loaded.instance
                jointCount = if (instance.skinCount > 0) instance.getJointCountAt(0) else 0
                if (jointCount == 0) return "$assetPath has no skin"
                // The upload stride must equal the skin's joint count; a parser that disagrees with
                // the asset would deform the mesh silently, so fail the load instead.
                if (rig.jointNodes.size != jointCount) {
                    return "parser found ${rig.jointNodes.size} joints, skin has $jointCount"
                }

                val skinnedNames = rig.skinnedNodes.map { rig.nodes[it].name }.toSet()
                skinnedRenderables = loaded.renderableEntities
                    .filter { loaded.getName(it) in skinnedNames }.toIntArray()
                // M/F ship the floor as its own node named "Ground"; Monk packs the same floor as an
                // extra primitive of the body mesh, where gltfio names it after the body entity and
                // only the material still says "Ground". Clear that primitive's material instance so
                // the render pass skips it instead of z-fighting the terrace.
                val renderables = engine.renderableManager
                groundRenderables = loaded.renderableEntities.filter { entity ->
                    if (loaded.getName(entity) == GROUND_MESH_NAME) return@filter true
                    val renderable = renderables.getInstance(entity)
                    for (primitive in 0 until renderables.getPrimitiveCount(renderable)) {
                        val material = renderables.getMaterialInstanceAt(renderable, primitive)
                        if (material?.name == GROUND_MESH_NAME) {
                            renderables.clearMaterialInstanceAt(renderable, primitive)
                        }
                    }
                    false
                }.toIntArray()
                if (skinnedRenderables.isEmpty()) return "$assetPath has no skinned renderable"
                // The figure is what casts onto the ground floor; the room's own parts never cast.
                // It also receives, which is what puts the chin's shade on the neck and the arms'
                // shade on the torso: without self-receipt a directional key flattens the body.
                for (entity in skinnedRenderables) {
                    val renderable = engine.renderableManager.getInstance(entity)
                    engine.renderableManager.setCastShadows(renderable, true)
                    engine.renderableManager.setReceiveShadows(renderable, true)
                }

                morphTargetsByRenderable = skinnedRenderables.associateWith { entity ->
                    loaded.getMorphTargetNames(entity)?.size ?: 0
                }
                boneMatrices = FloatArray(jointCount * 16)
                boneBuffer = ByteBuffer.allocateDirect(jointCount * 16 * 4)
                    .order(ByteOrder.nativeOrder()).asFloatBuffer()
                unitsPerMetre = X1Bind.unitsPerMetre(preset.bindDefinition)
                val targetCount = morphTargetsByRenderable.values.maxOrNull() ?: 0
                morphWeights = MorphWeightSet(targetCount)
                morphUpload = FloatArray(targetCount)

                // A new body starts from the asset's own build, so its switch must not remember the
                // upload that described another rig.
                morphologySwitch = MorphologySwitch { weights -> uploadMorphology(weights) }
                morphologySwitch.apply(morphology)
                prepareSkinSurface()
                prepareWardrobe()
                prepareAnatomy(instance)
                null
            } catch (error: Throwable) {
                val message = "${error.javaClass.simpleName}: ${error.message.orEmpty()}".trim()
                this@CharacterSession.error = message
                message
            }
        }

        /**
         * Frees this body in the one order that is safe: its entities leave the scene, then the stages
         * that own material instances, then the asset, then the loader. The provider is not here — it
         * is shared with every other cached body and with the room, so the session frees it.
         *
         * The caller owns the drain: every handle freed here was reachable from the last submitted
         * frame, so it must have called [Engine.flushAndWait] first. [RigGenerations.retire] is what
         * makes a second call a no-op.
         */
        fun release() {
            if (!rigs.retire(generation)) return
            anatomySolver?.close()
            anatomySolver = null
            // Before the asset that owns the materials: the body goes back to the instance the asset
            // shipped with, then the translucent instance this body built dies.
            skinSurface = null
            skinMaterial?.destroy()
            skinMaterial = null
            // Before the engine: every instance and buffer this stage built is its own.
            appearanceSwitch = null
            appearanceStage?.destroy()
            appearanceStage = null
            // Before the asset and the provider that own this layer's material: the tube instance was
            // made by the provider and, on the fallback path, copied an instance the asset frees here.
            tubeMesh?.destroy()
            tubeMesh = null
            muscleStage?.destroy()
            muscleStage = null
            asset?.let { loaded ->
                if (inScene) scene.removeEntities(loaded.entities)
                assetLoader?.destroyAsset(loaded)
            }
            inScene = false
            asset = null
            groundRenderables = IntArray(0)
            assetLoader?.destroy()
            assetLoader = null
            // Everything that addressed the freed objects goes with them.
            skinnedRenderables = IntArray(0)
            morphTargetsByRenderable = emptyMap()
            boneMatrices = FloatArray(0)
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
            anatomyError = null
            musclesSolved = false
            muscleTriangles = 0
            muscleHeadsRefused = 0
            muscleInstancesDrawn = 0
            heldPose = null
            heldStanding = false
        }

        /**
         * Puts this body in the scene, wearing the look, the weights, the x-ray pass and the highlight
         * plan the session holds now. A cached body comes back with what it left in, so every one of
         * them is re-applied: the alternative is a `Female` figure drawn in the male session's look.
         */
        fun attach() {
            if (inScene) return
            asset?.let { scene.addEntities(it.entities) }
            // The environment draws the floor the figure stands on.
            if (groundRenderables.isNotEmpty()) scene.removeEntities(groundRenderables)
            appearanceStage?.attach()
            tubeMesh?.attach()
            muscleStage?.attach()
            inScene = true
            appearanceSwitch?.apply(appearance)
            skinSurface?.apply(layers.selection.skinMode())
            appearanceStage?.applyXray(layers.selection.skinMode())
            morphologySwitch.apply(morphology)
            applyHighlight()
        }

        /** Takes this body out of the scene without freeing anything it owns or forgetting its state. */
        fun detach() {
            if (!inScene) return
            appearanceStage?.detach()
            tubeMesh?.detach()
            muscleStage?.detach()
            asset?.let { scene.removeEntities(it.entities) }
            inScene = false
        }

        /**
         * Builds the X-ray instance before the first frame. A refusal leaves the body opaque: the
         * translucent pass is an overlay state, never a reason to fail the load.
         */
        private fun prepareSkinSurface() {
            val entity = skinnedRenderables.firstOrNull() ?: return
            val surface = SkinMaterialSurface(
                engine, renderableManager, materialProvider, entity,
                textured = !preset.ownLook
            )
            skinSurface = SkinSurfaceSwitch(surface)
            skinMaterial = surface
            surface.prepare()
        }

        /**
         * Loads this preset's appearance asset — the eyes, the haircuts and the garment — and applies
         * the look the caller has already asked for. A broken asset is reported and the body still
         * draws: the wardrobe is an overlay, and its absence is not a character failure.
         */
        private fun prepareWardrobe() {
            try {
                val bytes = context.assets.open(preset.appearanceAssetPath).use { it.readBytes() }
                val appearanceAsset = AppearanceAsset.read(bytes)
                val stage = AppearanceStage(engine, scene, materialProvider, appearanceAsset, bodyJointNames)
                val failure = stage.prepare()
                if (failure != null) {
                    appearanceError = failure
                    android.util.Log.w("Wardrobe", "${preset.id}: prepare failed: $failure")
                    return
                }
                appearanceStage = stage
                stage.setMorphology(morphology)
                stage.applyXray(layers.selection.skinMode())
                val switch = AppearanceSwitch(object : AppearanceTarget {
                    override fun applyHair(style: HairStyle, color: HairColor): Boolean =
                        stage.applyHair(style, color)

                    override fun applyApparel(set: ApparelSet): Boolean = stage.applyApparel(set)

                    override fun applySkin(tone: SkinTone): Boolean = skinMaterial?.applyTone(tone) ?: false
                }, appearance)
                // The stage starts with the wardrobe hidden, so the look has to be drawn once before
                // the switch adopts it: the switch only writes parts that moved, and a fresh stage has
                // moved from nothing to everything.
                stage.applyHair(appearance.hairStyle, appearance.hairColor)
                stage.applyApparel(appearance.apparel)
                appearanceSwitch = switch
            } catch (error: Throwable) {
                appearanceError = "${error.javaClass.simpleName}: ${error.message.orEmpty()}".trim()
                // A refused wardrobe used to reach only the debug overlay, which needs a working
                // character to read: the stack belongs in logcat where a broken build can be seen.
                android.util.Log.w("Wardrobe", "${preset.id}: wardrobe threw", error)
            }
        }

        /**
         * Builds the anatomy solve this body runs every frame — only when the character flag is on,
         * because the rest solve is a one-off cost the 2D renderer must never pay.
         */
        private fun prepareAnatomy(instance: FilamentInstance) {
            if (!CharacterFeature.isEnabled) return
            // The body is the character and the tubes are an overlay: a broken anatomy asset must leave
            // the skinned figure on screen and report itself, not take the whole load down with it.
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
            for ((joint, position) in X1Bind.bindJoints(preset.bindDefinition)) {
                bindJoints[joint.index].set(position)
            }
            val bind = SkeletonPose(joints = bindJoints)
            // The rest stance the anatomy is measured against is the rig's own bind stance, so a
            // muscle's reference length and the character's reference pose cannot drift apart.
            val solver = AnatomySolver(anatomy, preset.bindDefinition, unitsPerMetre.toDouble(), bind, lanes = SOLVE_LANES)
            val frame = AnatomyFrame.of(anatomy)
            // The stance this body was bound in, solved once: helper frames are re-read here so a
            // body whose bind differs from the manifest's own stance still starts undeformed.
            val rest = AnatomyFrame.of(anatomy).also { solver.solve(bind, it) }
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
            // The GPU layer is built here, where the engine and the asset both exist and the buffers
            // can be sized from the definition once instead of per frame.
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
            prepareMuscleLayer(frame, sectionFrame.partition, rest)
        }

        /**
         * Loads one helper-bound asset per partition and the skinner that drives it. A failure is
         * reported and the body still draws: a layer is an overlay, not a character failure.
         */
        private fun prepareMuscleLayer(
            frame: AnatomyFrame,
            partition: MuscleSectionPartition,
            rest: AnatomyFrame
        ) {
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
                        .reboundTo(rest, frame.heads, unitsPerMetre)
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
                // The renderer is handed the section keys and each section's asset index, never a
                // muscle or a side.
                val sectionAssets = IntArray(partition.size) { section ->
                    layerIndex[partition.layer(section)]
                        ?: throw IllegalArgumentException("no asset carries ${partition.layer(section)}")
                }
                val stage = MuscleLayerStage(engine, scene, materialProvider, assets, partition.keys, sectionAssets)
                muscleError = stage.prepare()
                muscleStage = stage
                sectionContraction = IntArray(partition.size) { section ->
                    sectionChannel(partition.keys[section])
                }
                sectionWeights = FloatArray(partition.size)
            } catch (error: Throwable) {
                muscleError = "${error.javaClass.simpleName}: ${error.message.orEmpty()}".trim()
            }
        }

        /**
         * Writes the weights and hands them to every skinned renderable; false when nothing was set.
         */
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

        /** Writes the pose-driven morph slots for this frame and re-uploads them to body + cloth. */
        fun uploadPoseMorphs(pose: SkeletonPose, standing: Boolean) {
            val weights = morphWeights ?: return
            if (morphTargetsByRenderable.isEmpty()) return
            frameProducer.writePoseMorphs(weights.weights, pose, standing)
            morphTargetsByRenderable.forEach { (entity, count) ->
                if (count <= 0) return@forEach
                val renderable = renderableManager.getInstance(entity)
                if (renderable == 0) return@forEach
                val upload = weights.copyInto(morphUpload)
                if (upload <= 0) return@forEach
                renderableManager.setMorphWeights(renderable, morphUpload, 0)
            }
            appearanceStage?.setPoseMorphs(weights.weights)
        }

        /**
         * The anatomy solve, between the produced pose and the bone upload: the pose is read here and
         * the result never reaches the renderer directly, because the tube geometry it fills is
         * consumed by its own drawable rather than by the skinned body.
         */
        fun solveMuscles(pose: SkeletonPose) {
            val solver = if (CharacterFeature.isEnabled) anatomySolver else null
            val frame = anatomyFrame
            val mesh = muscleMesh
            val sections = sceneFrame
            if (solver == null || frame == null || mesh == null || sections == null) {
                // The 2D renderer never pays for the rest solve, so these read zero rather than missing.
                stageTimings.record(FrameStage.ANATOMY_SOLVE, 0L)
                stageTimings.record(FrameStage.ANATOMY_DERIVE, 0L)
                stageTimings.record(FrameStage.ANATOMY_PATHS, 0L)
                stageTimings.record(FrameStage.TUBE_WRITE_UPLOAD, 0L)
                return
            }

            val selection = layers.selection
            if (!selection.showsAnyLayer) {
                skipMuscles(frame, sections, selection)
                return
            }

            val solveStart = System.nanoTime()
            solver.solve(pose, frame)
            val solveNanos = System.nanoTime() - solveStart
            stageTimings.record(FrameStage.ANATOMY_DERIVE, solver.telemetry.deriveNanos)
            stageTimings.record(FrameStage.ANATOMY_PATHS, solver.telemetry.pathsNanos)
            musclesSolved = true

            sections.select(selection)

            var refused = 0
            for (slot in 0 until frame.headCount) {
                if (frame.statuses[slot] != PathStatus.VALID.ordinal) refused++
            }
            muscleHeadsRefused = refused
            muscleInstancesDrawn = frame.renderable.count { it }

            val rebuild = sections.needsRebuild(layers.revision)
            if (selection.showsTubes) {
                val writeStart = System.nanoTime()
                muscleTriangles = mesh.write(frame, sections.geometry, sections.selection)
                tubeMesh?.let { tubes ->
                    tubes.upload(sections.geometry, rebuild)
                    tubes.setVisible(sections.geometry.indexCount > 0)
                }
                tubeSlotCleared = false
                sections.markBuilt(layers.revision)
                stageTimings.record(FrameStage.TUBE_WRITE_UPLOAD, System.nanoTime() - writeStart)
            } else if (!tubeSlotCleared) {
                // The path still feeds the skinned layer, but a hidden tube must not leave stale
                // vertices uploaded or hold a drawable that only a layer mask keeps invisible.
                val writeStart = System.nanoTime()
                sections.geometry.begin()
                tubeMesh?.setVisible(false)
                tubeMesh?.upload(sections.geometry, rebuild)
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
        private fun skipMuscles(frame: AnatomyFrame, sections: CharacterSceneFrame, selection: MuscleSelection) {
            frame.clear()
            sections.select(selection)
            sections.geometry.begin()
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

        /**
         * Uploads the skinned layer's palette and pushes this frame's per-section decisions. The solved
         * frame is read here and never written: the skinner owns the matrices, the anatomy owns the
         * paths.
         */
        fun uploadMuscleLayer(selection: MuscleSelection) {
            val stage = muscleStage ?: return
            val frame = anatomyFrame
            val sections = sceneFrame
            if (frame == null || sections == null || !selection.showsMeshes || !musclesSolved) {
                stage.hideAll()
                // Recorded, not skipped: the row must read "this stage did not run" rather than keep a
                // percentile from the last frame the layer was shown.
                stageTimings.record(FrameStage.MUSCLE_SKIN, 0L)
                return
            }
            val start = System.nanoTime()
            if (!stage.skin(frame, boneMatrices)) return
            val partition = sections.partition
            pushContraction(stage, partition)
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

        /**
         * Rewrites the sections whose joint has moved. The angles come from the corrected frame the
         * skin was just built from, so a weight can never describe a pose the body is not drawn in.
         */
        private fun pushContraction(stage: MuscleLayerStage, partition: MuscleSectionPartition) {
            val solver = biomechanics ?: return
            if (sectionWeights.size != partition.size) return
            solver.contractionAngles(contractionAngles)
            contraction.update(contractionAngles)
            for (section in 0 until partition.size) {
                val channel = if (section < sectionContraction.size) sectionContraction[section] else -1
                sectionWeights[section] = if (channel < 0) 0f else contraction.weights[channel]
            }
            stage.setContractions(sectionWeights)
        }
    }

    private companion object {
        /** The tag a device run greps for: one line per completed rig swap. */
        const val TAG = "CharacterSession"

        /** The humanoid GLBs' built-in ground quad node, superseded by the environment's floor. */
        const val GROUND_MESH_NAME = "Ground"

        /**
         * Which contraction channel a section key rides, `channel * sides + side`, or `-1` for a group
         * no joint drives. The table itself is [MuscleContractionMap]; this is the call site.
         */
        fun sectionChannel(key: String): Int = MuscleContractionMap.sectionIndexOf(key)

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
