package com.monkfitness.app.character

import com.monkfitness.app.anatomy.MuscleInstanceId
import com.monkfitness.app.animation.PoseBuilder

/**
 * One exercise as the render loop needs it: the builder it poses with, whether it alternates sides
 * and the carrier the pose is read from.
 *
 * It travels through [StageCommandQueue] rather than as a constructor argument, because the stage
 * outlives the exercise it is showing: a switch is a new value here, never a new session.
 */
class StagePose(
    val builder: PoseBuilder,
    val alternating: Boolean,
    val source: CharacterPoseSource
)

/** Resolves the sections an exercise trains; the session re-runs it after a rig load, so it outlives one. */
typealias StageHighlightResolver = (List<MuscleInstanceId>) -> MuscleHighlightPlan

/**
 * What a viewport has been asked to draw since its last frame. Every field is nullable and `null`
 * means "unchanged", so a frame nobody asked anything of costs one null check per field.
 *
 * Fields are independent on purpose: a gender switch and a morphology drag can be in flight at the
 * same time, and the frame applies both. What may not happen is a *single* write being split — a
 * caller that needs two fields to move together hands them over in one [StageUpdate].
 */
class StageUpdate(
    val pose: StagePose? = null,
    val preset: CharacterPreset? = null,
    val morphology: Morphology? = null,
    val appearance: Appearance? = null,
    val environment: CharacterEnvironment? = null,
    val highlight: StageHighlightResolver? = null,
    val camera: CameraPreset? = null,
    val paused: Boolean? = null,
    /** Enables the rig's secondary-motion chains; null means unchanged, like every other field. */
    val secondary: Boolean? = null,
    /** The user's orbit/zoom/pan on top of the canonical framing; identity is the preset view. */
    val userCamera: UserCamera3D? = null,
    /** Fraction of the viewport covered by the bottom control strip; sets the framing band. */
    val bottomInsetFraction: Float? = null
) {
    val isEmpty: Boolean
        get() = pose == null && preset == null && morphology == null && appearance == null &&
            environment == null && highlight == null && camera == null && paused == null &&
            secondary == null && userCamera == null && bottomInsetFraction == null

    internal fun mergedWith(newer: StageUpdate): StageUpdate = StageUpdate(
        pose = newer.pose ?: pose,
        preset = newer.preset ?: preset,
        morphology = newer.morphology ?: morphology,
        appearance = newer.appearance ?: appearance,
        environment = newer.environment ?: environment,
        highlight = newer.highlight ?: highlight,
        camera = newer.camera ?: camera,
        paused = newer.paused ?: paused,
        secondary = newer.secondary ?: secondary,
        userCamera = newer.userCamera ?: userCamera,
        bottomInsetFraction = newer.bottomInsetFraction ?: bottomInsetFraction
    )

    companion object {
        val EMPTY = StageUpdate()
    }
}

/**
 * The hand-off between the thread that draws the controls and the thread that owns Filament.
 *
 * A `LaunchedEffect`, a click callback and a lifecycle observer all run on the main thread, and none
 * of them may touch an entity, an instance, a transform or the camera: on the target driver that is a
 * frame mutating what the render thread is reading. They publish here instead, and the loop takes the
 * whole bundle off the queue in one atomic step at the top of the frame, before it begins it.
 *
 * Latest-wins per field, so a chip mashed twenty times costs one frame's worth of work, and the
 * queue never grows with the number of taps.
 */
class StageCommandQueue {

    private val lock = Any()
    private var pending: StageUpdate? = null
    private var drains = 0

    /** Publishes [update]; atomic, so a multi-field bundle is never seen half-applied. */
    fun post(update: StageUpdate) {
        if (update.isEmpty) return
        synchronized(lock) {
            pending = pending?.mergedWith(update) ?: update
        }
    }

    fun submitPose(pose: StagePose) = post(StageUpdate(pose = pose))

    fun submitPreset(preset: CharacterPreset) = post(StageUpdate(preset = preset))

    fun submitMorphology(morphology: Morphology) = post(StageUpdate(morphology = morphology))

    fun submitAppearance(appearance: Appearance) = post(StageUpdate(appearance = appearance))

    fun submitEnvironment(environment: CharacterEnvironment) = post(StageUpdate(environment = environment))

    fun submitHighlight(resolver: StageHighlightResolver) = post(StageUpdate(highlight = resolver))

    fun submitCamera(camera: CameraPreset) = post(StageUpdate(camera = camera))

    fun submitPaused(paused: Boolean) = post(StageUpdate(paused = paused))

    fun submitSecondary(enabled: Boolean) = post(StageUpdate(secondary = enabled))

    fun submitUserCamera(camera: UserCamera3D) = post(StageUpdate(userCamera = camera))

    fun submitBottomInset(fraction: Float) = post(StageUpdate(bottomInsetFraction = fraction))

    /** Everything asked for since the last drain, in one immutable bundle. Never null. */
    fun drain(): StageUpdate = synchronized(lock) {
        val taken = pending ?: return StageUpdate.EMPTY
        pending = null
        drains++
        taken
    }

    /** Drains so far; a steady viewport must not move it. */
    val drainCount: Int get() = synchronized(lock) { drains }
}
