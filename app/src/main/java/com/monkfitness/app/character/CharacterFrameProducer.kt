package com.monkfitness.app.character

import com.monkfitness.app.animation.PoseContext
import com.monkfitness.app.animation.PoseMetadata
import com.monkfitness.app.animation.Side
import com.monkfitness.app.animation.SkeletonDefinition
import com.monkfitness.app.animation.SkeletonPipeline
import com.monkfitness.app.animation.SkeletonPose
import com.monkfitness.app.animation.SupportPoint
import com.monkfitness.app.poses.StandingPreviewPose

/**
 * The live 3D render loop's frame production, with the exercise's support declaration re-stamped on
 * every frame.
 *
 * A built pose does not carry its own declaration: `IntentBuilder.reset()` clears
 * `supportedPoints` and resets `environment` at the start of every build, and the pose only states
 * them in its metadata. The 2D renderer therefore passes the metadata's two values alongside the
 * built pose. Omitting them here leaves the Finalizer with no support plane, so the palm chain is
 * laid along the forearm and a planted hand is published under the mat — the same figure that
 * renders correctly in 2D.
 */
class CharacterFrameProducer(
    private val pipeline: SkeletonPipeline,
    metadata: PoseMetadata,
    private val poseSource: CharacterPoseSource,
    private var bindDefinition: SkeletonDefinition = SkeletonDefinition.DEFAULT_ADULT
) {
    // Resolved once: `supportPoints` builds a fresh set per call and the render loop runs at 60 fps.
    private val environment = metadata.environment
    private val supportedPoints: Set<SupportPoint> = metadata.support.supportPoints

    fun next(): SkeletonPose =
        pipeline.produceFrame(poseSource.pose(), environment, supportedPoints).pose

    /**
     * The customizer's paused frame. Produced through the same pipeline (so support and the finalizer
     * still own the floor) and warmed for a few frames, because the solver eases the root between
     * frames and a cold single frame would publish a half-eased stand.
     */
    fun standingFrame(): SkeletonPose {
        repeat(2) { pipeline.produceFrame(standPose(), environment, supportedPoints) }
        val frame = pipeline.produceFrame(standPose(), environment, supportedPoints).pose
        return SkeletonPose().apply { copyFrom(frame) }
    }

    /** Rebinds the paused stand to another preset's bind stance (a body switch re-stands). */
    fun rebindStand(definition: SkeletonDefinition) {
        bindDefinition = definition
    }

    // The stand is authored on the active preset's bind definition: every shipped body binds its
    // arms in the 41.1247° A-pose, so a stand posed at 0° adducts the whole arm chain 41° away
    // from the mesh's rest pose and the garment (re-weighted to the body) shears through the chest.
    // Exercises keep building on the shared definition; only the paused stand rests at the bind.
    /** The paused stand's builder, exposed so framing can sample the stand itself. */
    val standingBuilder: StandingPreviewPose get() = standingPreview

    private fun standPose(): SkeletonPose = standingPreview.build(
        PoseContext(progress = 0f, side = Side.RIGHT, definition = bindDefinition)
    )

    private val standingPreview = StandingPreviewPose()
}
