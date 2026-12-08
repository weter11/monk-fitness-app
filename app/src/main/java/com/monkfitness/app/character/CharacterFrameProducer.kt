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
    private val poseSource: CharacterPoseSource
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

    // The stage builds every exercise against the default adult rig; the stand must use the same one.
    private fun standPose(): SkeletonPose = standingPreview.build(
        PoseContext(progress = 0f, side = Side.RIGHT, definition = SkeletonDefinition.DEFAULT_ADULT)
    )

    private val standingPreview = StandingPreviewPose()
}
