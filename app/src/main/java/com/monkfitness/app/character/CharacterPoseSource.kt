package com.monkfitness.app.character

import com.monkfitness.app.animation.SkeletonPose

/** Supplies the engine frame to show, before any 2D projection; the pose carrier is reused. */
fun interface CharacterPoseSource {
    fun pose(): SkeletonPose
    /** Authored cycle fraction for the current frame; pose-driven morph weights read it. */
    fun progress(): Float = 0f
}

/** Snapshot for the diagnostics screen; never read by the production UI. */
data class CharacterDiagnostics(
    val requested: BackendRequest,
    val activeBackend: String,
    /** The active backend as `backend=vulkan` / `backend=opengl` telemetry reads it. */
    val backendToken: String = "unknown",
    val attempts: List<BackendAttempt>,
    val capabilities: GraphicsCapabilities,
    val fallbackReason: String?,
    val joints: Int,
    val morphTargets: Int,
    /** The preset whose body and muscle assets this session loaded. */
    val preset: String = CharacterPreset.DEFAULT.id,
    val morphology: String,
    val frames: Long,
    val fps: Float,
    val frameTimeP95Ms: Float,
    val hasSurface: Boolean,
    val running: Boolean,
    val error: String?,
    /** Anatomy heads in the definition; zero until a flagged session has built its solve. */
    val muscleHeads: Int = 0,
    val muscleHeadsRefused: Int = 0,
    val muscleInstancesDrawn: Int = 0,
    val muscleTriangles: Int = 0,
    val muscleReadings: List<MuscleHeadReading> = emptyList(),
    /** The vertex attributes the tube material required, as planned; empty until a flagged session ran. */
    val muscleAttributes: String = "",
    /** Why the tube layer refused to build, or null when it drew. */
    val muscleMaterialError: String? = null,
    /** Which material candidate drew: 0 is the provider's permutation, n>0 a donor instance. */
    val muscleMaterialCandidate: Int = -1,
    /** How many GPU primitives the tube layer has built: one per session while the topology is fixed. */
    val muscleTubeBuilds: Int = 0,
    /** False when no muscle layer is drawn: the solve is skipped and the carrier is cleared. */
    val musclesSolved: Boolean = false,
    /** Head-solves by the pass the solver reported; index 0 is a refusal before the loop ran. */
    val anatomyPassCounts: List<Int> = emptyList(),
    /** The route search's pass budget, so a histogram row can be read against it. */
    val anatomyPassCap: Int = 0,
    /** Sections the skinned muscle assets carry a renderable for; zero until they load. */
    val muscleAssetSections: Int = 0,
    /** Instances the skinned assets drew on the last frame. */
    val muscleAssetDrawn: Int = 0,
    /** Which partitions the selection currently shows, so a toggle is readable beside the draw count. */
    val muscleAssetLayers: List<String> = emptyList(),
    /** Palette uploads the skinned layer has made; frozen while the layer is off. */
    val muscleAssetUploads: Long = 0,
    /** Why the skinned muscle asset refused to load, or null when it loaded. */
    val muscleAssetError: String? = null,
    /** The section carrying the selection highlight, or `-1` when nothing is selected. */
    val muscleAssetSelected: Int = -1,
    /** Why a selection cannot tint its section, or null when the highlight is live. */
    val muscleHighlightError: String? = null,
    /** True while the selected section's own instance carries the highlight uniform. */
    val muscleHighlightApplied: Boolean = false,
    /** Which role source lights the sections: `exercise` or `manual`. */
    val muscleHighlightMode: String = "exercise",
    /** Sections the last frame's plan lit, movers and synergists together. */
    val muscleHighlightedSections: Int = 0,
    val muscleHiddenInstances: List<String> = emptyList(),
    val muscleSelectedInstance: String? = null,
    /** The body's own surface: `opaque`, or `xray` while a muscle layer draws through it. */
    val skinMode: String = "opaque",
    /** Why the translucent skin instance was refused, or null when the body can switch. */
    val skinError: String? = null,
    /** The haircut, its colour, the garment set and the skin tone the wardrobe draws. */
    val hairStyle: String = HairStyle.NONE.id,
    val hairColor: String = HairColor.BRUNETTE.id,
    val apparel: String = ApparelSet.NONE.id,
    val skinTone: String = SkinTone.NATIVE.id,
    /** What the garment draws as: `opaque`, `xray` under a muscle layer, or `hidden`. */
    val apparelDraw: String = "hidden",
    /** Why the tone instance was refused, or null when the tone draws. */
    val skinToneError: String? = null,
    /** Why the wardrobe could not be built or shown, or null when it drew. */
    val appearanceError: String? = null,
    /** Appearance writes (hair, garment, tone): a steady frame must leave this still. */
    val appearanceWrites: Int = 0,
    /** Parts of the appearance asset in the scene: the eyes, at most one haircut, at most one garment. */
    val appearanceLive: Int = 0,
    /** Skinned renderables this frame is predicted to draw, against the driver's own ceiling. */
    val sceneRenderables: Int = 0,
    /** The ceiling [skinMode] is held to, so the readout carries the rule and not a copy of it. */
    val sceneCeiling: Int = 0,
    /** Frames whose palette reached the wardrobe's skinning buffer. */
    val appearanceBones: Long = 0,
    /** The training location this session draws, by id. */
    val environment: String = CharacterEnvironment.DEFAULT.id,
    /** Generated parts of that location in the scene; rigid, never skinned. */
    val environmentLive: Int = 0,
    val environmentTriangles: Int = 0,
    val environmentVertices: Int = 0,
    /** Location transitions the switch actually wrote; a steady frame must leave it still. */
    val environmentWrites: Int = 0,
    /** Why a location could not be generated, or null when all three were built. */
    val environmentError: String? = null,
    /** Per-stage p50/p95 over the same window as [frameTimeP95Ms]; empty until a frame ran. */
    val frameStages: List<FrameStageReading> = emptyList(),
    /** Joint-range corrections the biomechanics pass made on the last frame. */
    val romCorrections: Int = 0,
    /** Capsule-projection passes the solver ran on the last frame; 0 means it converged at once. */
    val capsulePasses: Int = 0,
    /** Deepest capsule overlap the last frame carried, in metres. */
    val worstPenetrationMetres: Float = 0f,
    /** Sections whose contraction weight was above the rewrite tolerance on the last frame. */
    val contractionSections: Int = 0,
    /** POSITION stream uploads the contraction made; a held pose must leave it still. */
    val contractionWrites: Int = 0,
    /** Secondary-motion chains the active rig is simulating; 0 for every shipped body. */
    val springChains: Int = 0,
    /** How far the furthest spring particle sat from its rest target on the last frame, metres. */
    val springDisplacementMetres: Float = 0f,
    /** Capsule pushes the spring pass made on the last frame. */
    val springCapsulePushes: Int = 0
)

/**
 * One head's modelled reading. [relativePathLengthChange] is a ratio against the rest stance, so it is
 * dimensionless: a percentage of the reference length, never a length in any unit.
 */
data class MuscleHeadReading(
    val head: String,
    val relativePathLengthChange: Float,
    val drawn: Boolean
)
