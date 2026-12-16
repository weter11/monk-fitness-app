package com.monkfitness.app.character

import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.TextureView
import android.view.View
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.monkfitness.app.BuildConfig
import com.monkfitness.app.R
import com.monkfitness.app.anatomy.MuscleInstanceId
import com.monkfitness.app.anatomy.MuscleLayer
import com.monkfitness.app.animation.MotionCurves
import com.monkfitness.app.animation.PoseBuilder
import com.monkfitness.app.animation.PoseContext
import com.monkfitness.app.animation.SkeletonPose
import com.monkfitness.app.animation.SkeletonDefinition
import com.monkfitness.app.poses.PoseConfig
import com.monkfitness.app.poses.PoseRegistry
import com.monkfitness.app.render.rememberAnimationController
import kotlinx.coroutines.delay
import java.util.Locale

/** Everything one stage's session is built from once; later state arrives as [StageUpdate]s. */
private class CharacterAttachSpec(
    val request: BackendRequest,
    val preset: CharacterPreset,
    val pose: StagePose
)

/** What a claim built: a live session, or why there is none. */
private class CharacterLoad(val session: CharacterSession?, val failure: String?)

private class CharacterAttachment(
    val session: CharacterSession?,
    val failure: String?
) {
    companion object {
        /** The state of a stage whose effect has not claimed the slot yet. */
        val NONE = CharacterAttachment(null, null)
    }
}

/** The live 3D character for one exercise, or the 2D fallback when it cannot start. */
@Composable
fun CharacterStage(
    animationId: String,
    modifier: Modifier = Modifier,
    backendRequest: BackendRequest = BackendPolicy.production,
    /** The body archetype to load; a different preset is a different asset pair, so a new session. */
    preset: CharacterPreset = CharacterPreset.DEFAULT,
    morphology: Morphology = Morphology.NEUTRAL,
    /** The haircut, garment set and skin tone to draw; null draws the preset's complete look. */
    appearance: Appearance? = null,
    /** The training location to draw; a change moves the lights and one set of parts, no rebuild. */
    environment: CharacterEnvironment = CharacterEnvironment.DEFAULT,
    debugLayers: Boolean = false,
    /** Draws the viewport's own control strip; off only for a host that draws a full panel instead. */
    controls: Boolean = true,
    /** True while this stage fills the screen; the HUD opens and the bars stay back. */
    fullscreen: Boolean = false,
    /** Draws the expand button in the stage's top corner; null hides it for a host that owns it. */
    onToggleFullscreen: (() -> Unit)? = null,
    /**
     * Resolves the muscles this motion trains, by the section index the renderer addresses them with.
     * It is a caller's function because the mapping names muscles, and this package never does.
     */
    highlightFor: (List<MuscleInstanceId>) -> MuscleHighlightPlan = { MuscleHighlightPlan.NONE },
    onSession: (CharacterSession?) -> Unit = {},
    onUnavailable: (String) -> Unit = {},
    onMuscleSelected: (MuscleInstanceId?) -> Unit = {}
) {
    val poseConfig = remember(animationId) { PoseRegistry.getPoseConfig(animationId) }
    if (poseConfig == null) {
        LaunchedEffect(animationId) { onUnavailable("no pose registered for $animationId") }
        return
    }
    CharacterStage(
        poseConfig = poseConfig,
        modifier = modifier,
        backendRequest = backendRequest,
        preset = preset,
        morphology = morphology,
        appearance = appearance,
        environment = environment,
        debugLayers = debugLayers,
        controls = controls,
        fullscreen = fullscreen,
        onToggleFullscreen = onToggleFullscreen,
        highlightFor = highlightFor,
        onSession = onSession,
        onUnavailable = onUnavailable,
        onMuscleSelected = onMuscleSelected
    )
}

/**
 * The same viewport for a pose that is not in [PoseRegistry] — a validation pose, for one. A builder
 * that ignores progress draws the same frozen stance here that the 2D renderer drew.
 */
@Composable
fun CharacterStage(
    poseConfig: PoseConfig,
    modifier: Modifier = Modifier,
    backendRequest: BackendRequest = BackendPolicy.production,
    preset: CharacterPreset = CharacterPreset.DEFAULT,
    morphology: Morphology = Morphology.NEUTRAL,
    appearance: Appearance? = null,
    environment: CharacterEnvironment = CharacterEnvironment.DEFAULT,
    debugLayers: Boolean = false,
    controls: Boolean = true,
    fullscreen: Boolean = false,
    onToggleFullscreen: (() -> Unit)? = null,
    highlightFor: (List<MuscleInstanceId>) -> MuscleHighlightPlan = { MuscleHighlightPlan.NONE },
    onSession: (CharacterSession?) -> Unit = {},
    onUnavailable: (String) -> Unit = {},
    onMuscleSelected: (MuscleInstanceId?) -> Unit = {}
) {
    val controller = rememberAnimationController(
        metadata = poseConfig.builder.metadata,
        alternating = poseConfig.alternating
    )
    val definition = SkeletonDefinition.DEFAULT_ADULT
    val poseSource = remember(poseConfig, controller, definition) {
        object : CharacterPoseSource {
            override fun pose(): SkeletonPose {
                val progress = MotionCurves.transform(poseConfig.builder.metadata.motionCurve, controller.progress)
                return poseConfig.builder.build(PoseContext(progress = progress, side = controller.side, definition = definition))
            }
            override fun progress(): Float = controller.progress
        }
    }

    // The strip and the debug overlay drive these; a caller that passes a new value takes them back.
    var activePreset by remember { mutableStateOf(preset) }
    var activeMorphology by remember { mutableStateOf(morphology) }
    // A session starts dressed for the body it draws; a caller-named look is the user's own from then on.
    var activeAppearance by remember { mutableStateOf(appearance ?: AppearanceDefaults.forPreset(preset)) }
    var hairChosen by remember { mutableStateOf(appearance != null) }
    var activeEnvironment by remember { mutableStateOf(environment) }
    var activeCamera by remember { mutableStateOf(CameraPreset.DEFAULT) }
    var paused by remember { mutableStateOf(false) }
    // The viewport can be cleared for inspection: the strip and the debug readout both fold away, and
    // one corner button brings them back, so a device build shows the body without a panel over it.
    var hudVisible by remember { mutableStateOf(true) }
    // The card folds its secondary controls away so the body is not covered; fullscreen opens them.
    val controlsState = remember { CharacterControlsState(expanded = fullscreen) }

    // The body is replaced inside the live session, not by building a new one: the haircut follows the
    // new body unless the user picked one, and the colour, garment and tone never move with it.
    fun choosePreset(next: CharacterPreset) {
        if (next == activePreset) return
        activeAppearance = AppearanceDefaults.afterPresetChange(activeAppearance, next, hairChosen)
        activePreset = next
    }

    LaunchedEffect(preset) { choosePreset(preset) }
    LaunchedEffect(morphology) { activeMorphology = morphology }
    LaunchedEffect(appearance) {
        appearance?.let {
            activeAppearance = it
            hairChosen = true
        }
    }
    LaunchedEffect(environment) { activeEnvironment = environment }
    LaunchedEffect(fullscreen) { controlsState.onFullscreenChange(fullscreen) }

    // Keyed on the backend request alone: the exercise, the body and the camera are state this one
    // session draws, so none of them may build another one.
    val attachment = rememberCharacterAttachment(
        request = backendRequest,
        preset = activePreset,
        pose = StagePose(poseConfig.builder, poseConfig.alternating, poseSource)
    )

    LaunchedEffect(attachment) {
        attachment.failure?.let(onUnavailable)
    }
    val session = attachment.session
    // The user's own camera gesture layer. Kept beside the session so a body rebuild starts clean,
    // and animated back to identity by a reset signal rather than snapping in a single frame.
    // Debug builds may open the stage pre-zoomed/offset from intent extras so screenshot QA can
    // show a close-up without a human pinch.
    val activityIntent = LocalContext.current.findActivity()?.intent
    val initialCamera = remember(session) {
        if (BuildConfig.DEBUG && activityIntent != null &&
            activityIntent.hasExtra(DEBUG_CAMERA_EXTRA)
        ) {
            UserCamera3D(
                yawRadians = activityIntent.getFloatExtra(DEBUG_CAMERA_YAW_EXTRA, 0f),
                pitchRadians = activityIntent.getFloatExtra(DEBUG_CAMERA_PITCH_EXTRA, 0f),
                zoom = activityIntent.getFloatExtra(DEBUG_CAMERA_EXTRA, 1f),
                panUp = activityIntent.getFloatExtra(DEBUG_CAMERA_PAN_EXTRA, 0f)
            )
        } else {
            UserCamera3D.IDENTITY
        }
    }
    val cameraState = remember(session) { mutableStateOf(initialCamera) }
    val cameraAnimationGeneration = remember(session) { mutableIntStateOf(0) }
    val cameraResetSignal = remember(session) { mutableIntStateOf(0) }
    val reportMuscleSelected by rememberUpdatedState(onMuscleSelected)
    // The control strip's real height, measured rather than guessed, sets the usable frame band.
    var stageHeightPx by remember(session) { mutableIntStateOf(0) }
    var controlsHeightPx by remember(session) { mutableIntStateOf(0) }
    LaunchedEffect(session, stageHeightPx, controlsHeightPx) {
        if (stageHeightPx > 0 && controlsHeightPx > 0) {
            // Extra 4% headroom so the sole and its shadow stay above the strip's rounded top edge.
            val fraction = (controlsHeightPx + stageHeightPx * 0.04f) / stageHeightPx
            session?.submitBottomInset(fraction.coerceIn(0f, 0.45f))
        }
    }
    // The body the session actually draws, as opposed to the one the last tap asked for. The chips
    // and the summary read this, so a swap the session refuses cannot leave a `female` chip selected
    // over the male rig that is still in the scene.
    var loadedPreset by remember(session) { mutableStateOf(session?.activePreset ?: activePreset) }
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    DisposableEffect(session) {
        val remove = session?.observePreset { applied -> mainHandler.post { loadedPreset = applied } }
        onDispose { remove?.invoke() }
    }
    // Every one of these is a queue write on the caller's thread; the frame thread applies them before
    // it begins the frame. A rebuild here would be the crash this stage was rebuilt to remove.
    LaunchedEffect(session, poseSource) {
        session?.submitPose(StagePose(poseConfig.builder, poseConfig.alternating, poseSource))
    }
    LaunchedEffect(session, activeMorphology) { session?.submitMorphology(activeMorphology) }
    // The body and the look it wears go in one request: a frame that took the body but not the look
    // would draw the new preset wearing the old one's haircut and garment.
    LaunchedEffect(session, activePreset, activeAppearance) {
        session?.submit(StageUpdate(preset = activePreset, appearance = activeAppearance))
    }
    LaunchedEffect(session, activeEnvironment) { session?.submitEnvironment(activeEnvironment) }
    val lastPreset = remember(session) { mutableStateOf(activeCamera) }
    LaunchedEffect(session, activeCamera) {
        session?.submitCamera(activeCamera)
        // A preset switch is a canonical view, so any orbit/zoom/pan eases away with it. Only a
        // real change resets: the first composition may be a debug/QA initial camera.
        if (activeCamera != lastPreset.value) {
            lastPreset.value = activeCamera
            if (!cameraState.value.isIdentity) cameraResetSignal.intValue++
        }
    }
    LaunchedEffect(session, cameraState.value) { session?.submitUserCamera(cameraState.value) }
    LaunchedEffect(session, cameraResetSignal.intValue) {
        if (cameraResetSignal.intValue == 0) return@LaunchedEffect
        val from = cameraState.value
        if (from.isIdentity) return@LaunchedEffect
        val generation = cameraAnimationGeneration.intValue
        val start = withFrameNanos { it }
        while (true) {
            val now = withFrameNanos { it }
            if (cameraAnimationGeneration.intValue != generation) return@LaunchedEffect
            val fraction = ((now - start) / 1_000_000f / CAMERA_RESET_MILLIS).coerceIn(0f, 1f)
            val eased = fraction * fraction * (3f - 2f * fraction)
            cameraState.value = from.towards(UserCamera3D.IDENTITY, eased)
            if (fraction >= 1f) break
        }
    }
    LaunchedEffect(session, paused) { session?.submitPaused(paused) }
    // One resolver per exercise: the session re-runs it after every body load, because the sections a
    // motion trains are addressed by the index of the atlas that was just rebuilt.
    LaunchedEffect(session, highlightFor) { session?.submitHighlight(highlightFor) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(session, lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> session?.resumeSurface()
                // The chain goes with the pause: a backgrounded surface must not keep a frame in flight.
                Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP -> session?.pauseSurface()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        if (lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) session?.resumeSurface()
        onSession(session)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            onSession(null)
        }
    }

    if (session != null) {
        Box(
            modifier = modifier
                .fillMaxSize()
                .onSizeChanged { stageHeightPx = it.height }
        ) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { context ->
                    TextureView(context).also { view ->
                        view.isOpaque = true
                        // UiHelper needs a live SurfaceTexture, which does not exist until the view is in
                        // a window; attaching from the factory hands it a surface that is not there yet.
                        view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                            override fun onViewAttachedToWindow(v: View) = session.attach(view)
                            override fun onViewDetachedFromWindow(v: View) = session.detach()
                        })
                    }
                }
            )
            // Below the readout and above the view: one finger orbits, two fingers pinch-zoom and pan,
            // and a tap without movement inspects the muscle under it. The control strip is drawn
            // after this layer, so its own touches never reach these gestures.
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(session) {
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            var traveled = 0f
                            var multiTouch = false
                            var gestureMoved = false
                            while (true) {
                                val event = awaitPointerEvent()
                                val pressed = event.changes.filter { it.pressed }
                                if (pressed.isEmpty()) break
                                if (pressed.size >= 2) {
                                    multiTouch = true
                                    val zoom = event.calculateZoom()
                                    val pan = event.calculatePan()
                                    if (zoom != 1f || pan != Offset.Zero) {
                                        cameraAnimationGeneration.intValue++
                                        var next = cameraState.value
                                        if (zoom.isFinite() && zoom != 1f) next = next.zoomedBy(zoom)
                                        if (pan != Offset.Zero) {
                                            next = next.pannedByPixels(
                                                pan.x, pan.y, size.height
                                            )
                                        }
                                        if (next != cameraState.value) {
                                            cameraState.value = next
                                            gestureMoved = true
                                        }
                                        event.changes.forEach { it.consume() }
                                    }
                                } else if (!multiTouch && pressed.size == 1) {
                                    val change = pressed.first()
                                    val delta = change.position - change.previousPosition
                                    if (delta != Offset.Zero) {
                                        traveled += delta.getDistance()
                                        if (traveled > viewConfiguration.touchSlop) {
                                            cameraAnimationGeneration.intValue++
                                            cameraState.value = cameraState.value.orbitedByPixels(
                                                delta.x, delta.y, size.height
                                            )
                                            gestureMoved = true
                                            change.consume()
                                        }
                                    }
                                }
                            }
                            if (!multiTouch && !gestureMoved) {
                                val section = session.pickSection(down.position.x, down.position.y)
                                if (section != MuscleSectionState.NO_SECTION &&
                                    session.selectSection(section)
                                ) {
                                    reportMuscleSelected(session.muscleSection(section))
                                }
                            }
                        }
                    }
            )
            if (debugLayers && CharacterFeature.isEnabled && hudVisible) {
                // The stage itself is full-bleed, so the readout owns the status bar inset it sits under.
                MuscleDebugOverlay(
                    session = session,
                    preset = loadedPreset,
                    morphology = activeMorphology,
                    appearance = activeAppearance,
                    environment = activeEnvironment,
                    onPreset = ::choosePreset,
                    onMorphology = { activeMorphology = it },
                    onAppearance = {
                        if (it.hairStyle != activeAppearance.hairStyle) hairChosen = true
                        activeAppearance = it
                    },
                    onEnvironment = { activeEnvironment = it },
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .statusBarsPadding()
                )
            }
            if (controls && hudVisible) {
                // Mounted with the viewport and not with the debug flag: a device build has to be
                // able to dress the figure and move the room without the diagnostics host.
                CharacterControlStrip(
                    session = session,
                    preset = loadedPreset,
                    appearance = activeAppearance,
                    environment = activeEnvironment,
                    camera = activeCamera,
                    paused = paused,
                    state = controlsState,
                    fullscreen = fullscreen,
                    onPreset = ::choosePreset,
                    onHairStyle = { style ->
                        // Picking a style takes the haircut over from the body preset for good.
                        hairChosen = true
                        activeAppearance = activeAppearance.withHair(style)
                    },
                    onHairColor = { color ->
                        activeAppearance = activeAppearance.withHair(activeAppearance.hairStyle, color)
                    },
                    onSkin = { tone -> activeAppearance = activeAppearance.withSkin(tone) },
                    onApparel = { set -> activeAppearance = activeAppearance.withApparel(set) },
                    onEnvironment = { activeEnvironment = it },
                    onCamera = { next ->
                        // Tapping the active preset again is a reset request too.
                        if (next == activeCamera) cameraResetSignal.intValue++ else activeCamera = next
                    },
                    onTogglePause = { paused = !paused },
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .onSizeChanged { controlsHeightPx = it.height }
                        .padding(6.dp)
                )
            }
            onToggleFullscreen?.let { toggle ->
                // The stage's own corner, in both layouts: the same 48 dp target whether it is a card
                // or the whole screen, so the way back is where the way in was.
                FullscreenToggle(
                    fullscreen = fullscreen,
                    onToggle = toggle,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .statusBarsPadding()
                        .padding(8.dp)
                )
            }
            // Below the fullscreen target when both exist, so neither hides the other; the last
            // control on screen once the strip and the readout have folded away.
            HudToggle(
                visible = hudVisible,
                onToggle = { hudVisible = !hudVisible },
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .statusBarsPadding()
                    .padding(top = if (onToggleFullscreen != null) 60.dp else 8.dp, end = 8.dp)
            )
            if (hudVisible) {
                // Below the HUD toggle, so a reset is always one tap away and never covers the view
                // toggle; the gesture layer above the view keeps it clear of the control strip.
                CameraRecenterButton(
                    onClick = { cameraResetSignal.intValue++ },
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .statusBarsPadding()
                        .padding(
                            top = if (onToggleFullscreen != null) 112.dp else 60.dp,
                            end = 8.dp
                        )
                )
            }
        }
    }
}

/**
 * Dev-only readout for the anatomy layers: the toggles that decide what the procedural pass draws, and
 * each head's modelled length change against the rest stance.
 */
@Composable
private fun MuscleDebugOverlay(
    session: CharacterSession,
    preset: CharacterPreset,
    morphology: Morphology,
    appearance: Appearance,
    environment: CharacterEnvironment,
    onPreset: (CharacterPreset) -> Unit,
    onMorphology: (Morphology) -> Unit,
    onAppearance: (Appearance) -> Unit,
    onEnvironment: (CharacterEnvironment) -> Unit,
    modifier: Modifier = Modifier
) {
    val controller = session.layers
    var diagnostics by remember(session) { mutableStateOf(session.diagnostics()) }
    var selection by remember(session) { mutableStateOf(controller.selection) }
    DisposableEffect(session) {
        val remove = controller.observeSelection {
            diagnostics = session.diagnostics()
            selection = controller.selection
        }
        onDispose(remove)
    }
    LaunchedEffect(session) {
        while (true) {
            diagnostics = session.diagnostics()
            selection = controller.selection
            delay(DEBUG_REFRESH_MILLIS)
        }
    }

    Column(
        modifier = modifier
            .padding(8.dp)
            .background(Color(0xB30B0F14))
            .padding(8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        androidx.compose.foundation.layout.Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            // A preset is an asset pair, so a tap here rebuilds the session and reframes with it.
            CharacterPreset.entries.forEach { candidate ->
                FilterChip(
                    selected = candidate == preset,
                    onClick = { if (candidate != preset) onPreset(candidate) },
                    label = {
                        Text(
                            text = stringResource(
                                when (candidate) {
                                    CharacterPreset.MALE_ATHLETIC -> R.string.character_debug_preset_male
                                    CharacterPreset.FEMALE_ATHLETIC -> R.string.character_debug_preset_female
                                    CharacterPreset.MONK -> R.string.character_debug_preset_monk
                                }
                            ),
                            fontSize = 11.sp
                        )
                    }
                )
            }
        }
        androidx.compose.foundation.layout.Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            // The location is not an asset: a tap moves the lights and one set of parts, no rebuild.
            CharacterEnvironment.entries.forEach { candidate ->
                FilterChip(
                    selected = candidate == environment,
                    onClick = { if (candidate != environment) onEnvironment(candidate) },
                    label = { Text(candidate.id, fontSize = 10.sp) }
                )
            }
        }
        androidx.compose.foundation.layout.Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            MorphologyControl(
                label = stringResource(R.string.character_debug_morph_mass),
                value = morphology.muscleMass,
                onChange = { onMorphology(Morphology(it, morphology.bodyFat, morphology.build)) }
            )
            MorphologyControl(
                label = stringResource(R.string.character_debug_morph_fat),
                value = morphology.bodyFat,
                onChange = { onMorphology(Morphology(morphology.muscleMass, it, morphology.build)) }
            )
            MorphologyControl(
                label = stringResource(R.string.character_debug_morph_build),
                value = morphology.build,
                onChange = { onMorphology(Morphology(morphology.muscleMass, morphology.bodyFat, it)) }
            )
        }
        androidx.compose.foundation.layout.Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            // A haircut is a mesh swap inside the appearance asset; a colour is one instance swap.
            HairStyle.entries.forEach { style ->
                FilterChip(
                    selected = appearance.hairStyle == style,
                    onClick = { if (appearance.hairStyle != style) onAppearance(appearance.withHair(style)) },
                    label = { Text(style.id, fontSize = 10.sp) }
                )
            }
            HairColor.entries.forEach { color ->
                FilterChip(
                    selected = appearance.hairStyle != HairStyle.NONE && appearance.hairColor == color,
                    onClick = { onAppearance(appearance.withHair(appearance.hairStyle, color)) },
                    label = {
                        Text(
                            text = color.id,
                            fontSize = 10.sp,
                            color = Color(
                                red = (color.red * 2.6f).coerceIn(0f, 1f),
                                green = (color.green * 2.6f).coerceIn(0f, 1f),
                                blue = (color.blue * 2.6f).coerceIn(0f, 1f)
                            )
                        )
                    }
                )
            }
        }
        androidx.compose.foundation.layout.Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            ApparelSet.entries.forEach { set ->
                FilterChip(
                    selected = appearance.apparel == set,
                    onClick = { if (appearance.apparel != set) onAppearance(appearance.withApparel(set)) },
                    label = { Text(set.id, fontSize = 10.sp) }
                )
            }
            SkinTone.entries.forEach { tone ->
                FilterChip(
                    selected = appearance.skinTone == tone,
                    onClick = { if (appearance.skinTone != tone) onAppearance(appearance.withSkin(tone)) },
                    label = { Text(tone.id, fontSize = 10.sp) }
                )
            }
        }
        androidx.compose.foundation.layout.Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            FilterChip(
                selected = selection.showsTubes,
                onClick = {
                    controller.toggleTubes()
                    selection = controller.selection
                },
                label = { Text(stringResource(R.string.character_debug_layer_tubes), fontSize = 11.sp) }
            )
            FilterChip(
                selected = selection.showsMeshes,
                onClick = {
                    controller.toggleMeshes()
                    selection = controller.selection
                },
                label = { Text(stringResource(R.string.character_debug_layer_meshes), fontSize = 11.sp) }
            )
            MuscleLayer.entries.forEach { layer ->
                FilterChip(
                    // Both views draw the same two partitions, so either one being on makes the
                    // layer's own toggle live.
                    selected = (selection.showsTubes || selection.showsMeshes) && layer in selection.layers,
                    onClick = {
                        controller.toggleLayer(CharacterLayerId.of(layer))
                        selection = controller.selection
                    },
                    label = { Text(layer.name.lowercase(Locale.US), fontSize = 11.sp) }
                )
            }
            MuscleHighlightMode.entries.forEach { mode ->
                FilterChip(
                    selected = selection.highlightMode == mode,
                    onClick = {
                        controller.setHighlightMode(mode)
                        selection = controller.selection
                    },
                    label = {
                        Text(
                            text = stringResource(
                                when (mode) {
                                    MuscleHighlightMode.EXERCISE -> R.string.character_debug_highlight_auto
                                    MuscleHighlightMode.MANUAL -> R.string.character_debug_highlight_manual
                                }
                            ),
                            fontSize = 11.sp
                        )
                    }
                )
            }
        }
        val instances = session.muscleInstances
        if (selection.showsMeshes && instances.isNotEmpty()) {
            androidx.compose.foundation.layout.Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                instances.forEachIndexed { section, instance ->
                    val hidden = instance in selection.hidden
                    val picked = instance == selection.selected
                    FilterChip(
                        selected = picked,
                        // One control, three states: select, then hide, then back to plain.
                        onClick = {
                            when {
                                picked -> controller.setInstanceVisible(instance, false)
                                hidden -> controller.setInstanceVisible(instance, true)
                                else -> controller.selectInstance(instance)
                            }
                            selection = controller.selection
                        },
                        label = {
                            Text(
                                text = "$section ${instance.muscleId}·${instance.side.name}",
                                fontSize = 10.sp
                            )
                        }
                    )
                }
            }
        }
        SelectionContainer {
            Text(
                text = describeMuscles(session, diagnostics),
                color = Color(0xFFB4C8DC),
                fontSize = 10.sp
            )
        }
    }
}

/** One `0..1` morphology slider, sized to sit three across a phone's debug overlay. */
@Composable
private fun MorphologyControl(
    label: String,
    value: Float,
    onChange: (Float) -> Unit,
    modifier: Modifier = Modifier
) {
    Column(modifier = modifier.width(104.dp)) {
        Text(text = "$label ${(value * 100f).toInt()}", color = Color(0xFFB4C8DC), fontSize = 10.sp)
        androidx.compose.material3.Slider(
            value = value,
            onValueChange = onChange,
            valueRange = 0f..1f,
            modifier = Modifier.height(20.dp)
        )
    }
}

private fun describeMuscles(session: CharacterSession, diagnostics: CharacterDiagnostics): String = buildString {
    // First line, so a device screenshot names the preset and the weights it is reading.
    append(diagnostics.preset).append(" · ").append(diagnostics.morphology)
    append('\n')
    // The location is independent of the anatomy solve, so it prints before the solve can truncate.
    append("env ").append(diagnostics.environment).append(" · ")
    append(diagnostics.environmentLive).append(" parts · ")
    append(diagnostics.environmentTriangles).append(" triangles · ")
    append(diagnostics.environmentWrites).append(" writes")
    diagnostics.environmentError?.let { append("\nlocation: ").append(it) }
    append(" · skinned ").append(diagnostics.sceneRenderables)
    append('/').append(diagnostics.sceneCeiling)
    append('\n')
    if (diagnostics.muscleHeads == 0) {
        append("anatomy solve not built")
        return@buildString
    }
    if (!diagnostics.musclesSolved) {
        append(diagnostics.muscleHeads).append(" heads · layers hidden — solve skipped")
        return@buildString
    }
    append(diagnostics.muscleHeads).append(" heads · ")
    append(diagnostics.muscleHeadsRefused).append(" refused · ")
    append(diagnostics.muscleInstancesDrawn).append(" drawn · ")
    append(diagnostics.muscleTriangles).append(" triangles")
    for (reading in diagnostics.muscleReadings) {
        append('\n').append(reading.head).append(": modelled ")
        append(String.format(Locale.US, "%+.1f%%", reading.relativePathLengthChange * 100f))
        if (!reading.drawn) append(" · not drawn")
    }
    if (diagnostics.muscleAssetSections > 0 || diagnostics.muscleAssetError != null) {
        append("\nmesh ").append(diagnostics.muscleAssetDrawn).append('/')
        append(diagnostics.muscleAssetSections).append(" sections · ")
        append(diagnostics.muscleAssetLayers.joinToString(",").ifEmpty { "no layer" }).append(" · ")
        append(diagnostics.muscleAssetUploads).append(" palette uploads")
        if (diagnostics.muscleHighlightedSections > 0) {
            append("\nhighlighted ").append(diagnostics.muscleHighlightedSections)
            append(" · ").append(diagnostics.muscleHighlightMode)
        }
        if (diagnostics.muscleAssetSelected >= 0) {
            append(" · selected ").append(diagnostics.muscleAssetSelected)
            val role = session.muscleRole(diagnostics.muscleAssetSelected)
            if (role != MuscleHighlightLevel.NONE) append(' ').append(role.name.lowercase(Locale.US))
            if (diagnostics.muscleHighlightApplied) append(" · material applied")
        }
        val undrawn = diagnostics.muscleAssetSections - diagnostics.muscleAssetDrawn
        if (undrawn > 0) append(" · not drawn ").append(undrawn)
    }
    diagnostics.muscleAssetError?.let { append("\nmesh: ").append(it) }
    if (diagnostics.muscleSelectedInstance != null) {
        append("\nselected ").append(diagnostics.muscleSelectedInstance)
    }
    if (diagnostics.muscleHiddenInstances.isNotEmpty()) {
        append("\nhidden ").append(diagnostics.muscleHiddenInstances.joinToString(","))
    }
    diagnostics.muscleHighlightError?.let { append("\nhighlight: ").append(it) }
    if (diagnostics.muscleAttributes.isNotBlank()) {
        append("\nattrs ").append(diagnostics.muscleAttributes)
        if (diagnostics.muscleMaterialCandidate >= 0) {
            append(" · candidate ").append(diagnostics.muscleMaterialCandidate)
        }
    }
    diagnostics.muscleMaterialError?.let { append("\ntubes: ").append(it) }
    append("\nhair ").append(diagnostics.hairStyle).append('/').append(diagnostics.hairColor)
    append(" · skin ").append(diagnostics.skinTone)
    append(" · apparel ").append(diagnostics.apparel).append(" (").append(diagnostics.apparelDraw).append(')')
    append(" · ").append(diagnostics.appearanceLive).append(" parts · ")
    append(diagnostics.appearanceWrites).append(" writes · ")
    append(diagnostics.appearanceBones).append(" bone uploads")
    listOfNotNull(diagnostics.appearanceError, diagnostics.skinToneError).forEach {
        append("\nwardrobe: ").append(it)
    }
}

private const val DEBUG_REFRESH_MILLIS = 500L
private const val CAMERA_RESET_MILLIS = 240f
private const val DEBUG_CAMERA_EXTRA = "monk.debug.camera.zoom"
private const val DEBUG_CAMERA_YAW_EXTRA = "monk.debug.camera.yaw"
private const val DEBUG_CAMERA_PITCH_EXTRA = "monk.debug.camera.pitch"
private const val DEBUG_CAMERA_PAN_EXTRA = "monk.debug.camera.panUp"

private tailrec fun android.content.Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is android.content.ContextWrapper -> baseContext.findActivity()
    else -> null
}

@Composable
private fun rememberCharacterAttachment(
    request: BackendRequest,
    preset: CharacterPreset,
    pose: StagePose
): CharacterAttachment {
    val context = LocalContext.current.applicationContext
    // The *first* body and exercise only: this value is what the claim builds with, and it must not
    // change underneath a live session. Everything after it is a queue write (see the call site), so a
    // switch has nothing here to re-key.
    val spec = remember(request) { CharacterAttachSpec(request, preset, pose) }
    var attachment by remember(spec) { mutableStateOf(CharacterAttachment.NONE) }

    // The claim is made here, in a disposal-scoped effect, and not in a remember: a claim made during
    // composition runs before the outgoing stage's dispose, is refused, and is never retried.
    DisposableEffect(spec) {
        val claim = ActiveCharacter.claim { loadCharacter(context, spec) }
        val loaded = claim.session
        if (loaded?.session == null) claim.release()
        val failure = when {
            loaded?.session != null -> null
            !claim.slotWasFree -> "another view already owns the character"
            else -> loaded?.failure ?: "no Filament backend available"
        }
        // Shipping screens have no diagnostics panel: the reason a viewport fell back to 2D has to
        // reach logcat, or the only evidence is a box that animates differently than expected.
        failure?.let { Log.i("CharacterSession", "onUnavailable reason=$it pose=${spec.pose.builder.metadata.name}") }
        attachment = CharacterAttachment(session = loaded?.session, failure = failure)
        onDispose {
            attachment = CharacterAttachment.NONE
            loaded?.session?.destroy()
            claim.release()
        }
    }
    return attachment
}

/** The HUD's own corner target: folds the strip and the readout away, and brings them back. */
@Composable
private fun HudToggle(
    visible: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier
) {
    val label = stringResource(if (visible) R.string.character_hud_hide else R.string.character_hud_show)
    Box(
        modifier = modifier
            .size(48.dp)
            .clip(CircleShape)
            .background(Color(0xB30B0F14))
            .clickable(onClickLabel = label) { onToggle() },
        contentAlignment = Alignment.Center
    ) {
        Icon(
            painter = painterResource(if (visible) R.drawable.ic_hud_visible else R.drawable.ic_hud_hidden),
            contentDescription = label,
            tint = Color(0xFFE6EDF5),
            modifier = Modifier.size(24.dp)
        )
    }
}

/** Puts the user's zoom, orbit and pan back on the canonical preset framing. */
@Composable
private fun CameraRecenterButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val label = stringResource(R.string.character_camera_recenter)
    Box(
        modifier = modifier
            .size(48.dp)
            .clip(CircleShape)
            .background(Color(0xB30B0F14))
            .clickable(onClickLabel = label) { onClick() },
        contentAlignment = Alignment.Center
    ) {
        Icon(
            painter = painterResource(R.drawable.ic_recenter),
            contentDescription = label,
            tint = Color(0xFFE6EDF5),
            modifier = Modifier.size(24.dp)
        )
    }
}

/** The stage's own expand/collapse target: one 48 dp button, in both layouts, in the same corner. */
@Composable
private fun FullscreenToggle(
    fullscreen: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier
) {
    val label = stringResource(
        if (fullscreen) R.string.character_fullscreen_exit else R.string.character_fullscreen_enter
    )
    Box(
        modifier = modifier
            .size(48.dp)
            .clip(CircleShape)
            .background(Color(0xB30B0F14))
            .clickable(onClickLabel = label) { onToggle() },
        contentAlignment = Alignment.Center
    ) {
        Icon(
            painter = painterResource(
                if (fullscreen) R.drawable.ic_fullscreen_exit else R.drawable.ic_fullscreen
            ),
            contentDescription = label,
            tint = Color(0xFFE6EDF5),
            modifier = Modifier.size(24.dp)
        )
    }
}

/** Builds the session this stage would draw with; runs inside the claim, so a failure frees nothing. */
private fun loadCharacter(context: Context, spec: CharacterAttachSpec): CharacterLoad {
    return try {
        val capabilities = GraphicsProbe.read(context)
        val selection = FilamentEngines.create(spec.request, context)
        val engine = selection.value
            ?: return CharacterLoad(null, selection.fallbackReason ?: "no Filament backend available")
        val session = CharacterSession(
            context = context,
            engine = engine,
            request = spec.request,
            selection = selection,
            capabilities = capabilities,
            initialPreset = spec.preset,
            initialPose = spec.pose,
            definition = spec.preset.bindDefinition
        )
        val failure = session.load()
        if (failure != null) {
            session.destroy()
            CharacterLoad(null, failure)
        } else {
            CharacterLoad(session, null)
        }
    } catch (error: Throwable) {
        CharacterLoad(null, "${error.javaClass.simpleName}: ${error.message.orEmpty()}")
    }
}
