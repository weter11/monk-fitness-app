package com.monkfitness.app.character

import android.content.Context
import android.view.TextureView
import android.view.View
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.monkfitness.app.R
import com.monkfitness.app.anatomy.MuscleInstanceId
import com.monkfitness.app.anatomy.MuscleLayer
import com.monkfitness.app.animation.MotionCurves
import com.monkfitness.app.animation.PoseBuilder
import com.monkfitness.app.animation.PoseContext
import com.monkfitness.app.animation.SkeletonDefinition
import com.monkfitness.app.poses.PoseConfig
import com.monkfitness.app.poses.PoseRegistry
import com.monkfitness.app.render.rememberAnimationController
import kotlinx.coroutines.delay
import java.util.Locale

/** Everything one stage's session is built from; a keyed exercise switch produces a new value. */
private class CharacterAttachSpec(
    val request: BackendRequest,
    val preset: CharacterPreset,
    val poseSource: CharacterPoseSource,
    val poseBuilder: PoseBuilder,
    val alternating: Boolean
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
        CharacterPoseSource {
            val progress = MotionCurves.transform(poseConfig.builder.metadata.motionCurve, controller.progress)
            poseConfig.builder.build(PoseContext(progress = progress, side = controller.side, definition = definition))
        }
    }

    // The strip and the debug overlay drive these; a caller that passes a new value takes them back.
    var activePreset by remember { mutableStateOf(preset) }
    var activeMorphology by remember { mutableStateOf(morphology) }
    // A session starts dressed for the body it draws; a caller-named look is the user's own from then on.
    var activeAppearance by remember { mutableStateOf(appearance ?: AppearanceDefaults.forPreset(preset)) }
    var hairChosen by remember { mutableStateOf(appearance != null) }
    var activeEnvironment by remember { mutableStateOf(environment) }
    val controlsState = remember { CharacterControlsState() }

    // A body is an asset pair, so a switch rebuilds the session. The haircut follows the new body
    // unless the user picked one; the colour, garment and tone are the user's and never move with it.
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

    val attachment = rememberCharacterAttachment(
        poseSource = poseSource,
        request = backendRequest,
        preset = activePreset,
        poseBuilder = poseConfig.builder,
        alternating = poseConfig.alternating
    )

    LaunchedEffect(attachment) {
        attachment.failure?.let(onUnavailable)
    }
    // The session arrives after the effect below commits, so the morphology follows the session and
    // not the first composition: keying on it alone would leave the initial build unapplied.
    LaunchedEffect(attachment.session, activeMorphology) {
        attachment.session?.setMorphology(activeMorphology)
    }
    LaunchedEffect(attachment.session, activeAppearance) {
        attachment.session?.setAppearance(activeAppearance)
    }
    LaunchedEffect(attachment.session, activeEnvironment) {
        attachment.session?.setEnvironment(activeEnvironment)
    }
    // One plan per session: the exercise's roles are resolved once the frame order is known, and a
    // session is per exercise, so a switch arrives as a new session rather than as a new argument.
    LaunchedEffect(attachment.session, highlightFor) {
        val session = attachment.session ?: return@LaunchedEffect
        session.setExerciseHighlight(highlightFor(session.muscleInstances))
    }

    val session = attachment.session
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(session, lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> session?.start()
                Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP -> session?.pause()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        if (lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) session?.start()
        onSession(session)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            onSession(null)
        }
    }

    if (session != null) {
        Box(modifier = modifier.fillMaxSize()) {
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
            // Below the readout and above the view: a tap inspects the muscle under it, and the chips
            // still take their own clicks because they are drawn after this layer.
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(session) {
                        detectTapGestures { offset ->
                            val section = session.pickSection(offset.x, offset.y)
                            if (section != MuscleSectionState.NO_SECTION && session.selectSection(section)) {
                                onMuscleSelected(session.muscleSection(section))
                            }
                        }
                    }
            )
            if (debugLayers && CharacterFeature.isEnabled) {
                // The stage itself is full-bleed, so the readout owns the status bar inset it sits under.
                MuscleDebugOverlay(
                    session = session,
                    preset = activePreset,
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
            if (controls) {
                // Mounted with the viewport and not with the debug flag: a device build has to be
                // able to dress the figure and move the room without the diagnostics host.
                CharacterControlStrip(
                    session = session,
                    preset = activePreset,
                    appearance = activeAppearance,
                    environment = activeEnvironment,
                    state = controlsState,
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
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .padding(6.dp)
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

@Composable
private fun rememberCharacterAttachment(
    poseSource: CharacterPoseSource,
    request: BackendRequest,
    preset: CharacterPreset,
    poseBuilder: PoseBuilder,
    alternating: Boolean
): CharacterAttachment {
    val context = LocalContext.current.applicationContext
    val spec = remember(request, preset, poseSource, poseBuilder, alternating) {
        CharacterAttachSpec(request, preset, poseSource, poseBuilder, alternating)
    }
    var attachment by remember(spec) { mutableStateOf(CharacterAttachment.NONE) }

    // The claim is made here, in a disposal-scoped effect, and not in a remember: on a keyed switch
    // Compose disposes the outgoing stage's effect before this block runs, so the incoming claim can
    // never meet a slot its own predecessor still holds. A claim made during composition ran before
    // that dispose, was refused, and left the new exercise showing the 2D fallback for good.
    DisposableEffect(spec) {
        val claim = ActiveCharacter.claim { loadCharacter(context, spec) }
        val loaded = claim.session
        if (loaded?.session == null) claim.release()
        attachment = CharacterAttachment(
            session = loaded?.session,
            failure = when {
                loaded?.session != null -> null
                !claim.slotWasFree -> "another view already owns the character"
                else -> loaded?.failure ?: "no Filament backend available"
            }
        )
        onDispose {
            attachment = CharacterAttachment.NONE
            loaded?.session?.destroy()
            claim.release()
        }
    }
    return attachment
}

/** Builds the session this stage would draw with; runs inside the claim, so a failure frees nothing. */
private fun loadCharacter(context: Context, spec: CharacterAttachSpec): CharacterLoad {
    return try {
        val capabilities = GraphicsProbe.read(context)
        val selection = FilamentEngines.create(spec.request)
        val engine = selection.value
            ?: return CharacterLoad(null, selection.fallbackReason ?: "no Filament backend available")
        val session = CharacterSession(
            context = context,
            engine = engine,
            request = spec.request,
            selection = selection,
            capabilities = capabilities,
            preset = spec.preset,
            poseSource = spec.poseSource,
            poseBuilder = spec.poseBuilder,
            alternating = spec.alternating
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
