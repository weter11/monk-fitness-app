package com.monkfitness.app.character

import com.monkfitness.app.animation.Joint
import com.monkfitness.app.animation.PoseContext
import com.monkfitness.app.animation.Side
import com.monkfitness.app.animation.SkeletonDefinition
import com.monkfitness.app.animation.SkeletonPipeline
import com.monkfitness.app.poses.PoseRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * The user camera layer's contract: pinch, orbit and pan are pure, clamped transforms over the
 * canonical preset view, reset is exact, and the preset framing keeps a deep squat above the bottom
 * control strip.
 */
class ExerciseCameraFramer3DTest {

    private val framer = ExerciseCameraFramer3D()
    private val definition = SkeletonDefinition.DEFAULT_ADULT
    private val unitsPerMetre = X1Bind.unitsPerMetre(definition)

    private fun canonicalSquat(aspect: Float = HERO_ASPECT, preset: CameraPreset = CameraPreset.AUTO): CameraView3D {
        val config = PoseRegistry.getPoseConfig("squat_standard") ?: error("no squat_standard pose")
        return framer.frame(config.builder, config.alternating, aspect, preset)
    }

    private fun distance(view: CameraView3D): Float {
        val dx = view.eyeX - view.targetX
        val dy = view.eyeY - view.targetY
        val dz = view.eyeZ - view.targetZ
        return sqrt(dx * dx + dy * dy + dz * dz)
    }

    private fun project(view: CameraView3D, point: FloatArray, aspect: Float): FloatArray {
        val fx = view.targetX - view.eyeX
        val fy = view.targetY - view.eyeY
        val fz = view.targetZ - view.eyeZ
        val fl = sqrt(fx * fx + fy * fy + fz * fz)
        val forward = floatArrayOf(fx / fl, fy / fl, fz / fl)
        val rx = forward[1] * view.upZ - forward[2] * view.upY
        val ry = forward[2] * view.upX - forward[0] * view.upZ
        val rz = forward[0] * view.upY - forward[1] * view.upX
        val rl = sqrt(rx * rx + ry * ry + rz * rz)
        val right = floatArrayOf(rx / rl, ry / rl, rz / rl)
        val up = floatArrayOf(
            right[1] * forward[2] - right[2] * forward[1],
            right[2] * forward[0] - right[0] * forward[2],
            right[0] * forward[1] - right[1] * forward[0]
        )
        val dx = point[0] - view.eyeX
        val dy = point[1] - view.eyeY
        val dz = point[2] - view.eyeZ
        val depth = dx * forward[0] + dy * forward[1] + dz * forward[2]
        val x = dx * right[0] + dy * right[1] + dz * right[2]
        val y = dx * up[0] + dy * up[1] + dz * up[2]
        val tanHalf = tan(Math.toRadians(view.fovVerticalDegrees / 2.0)).toFloat()
        return floatArrayOf(x / (depth * tanHalf * aspect), y / (depth * tanHalf))
    }

    /** The NDC vertical bounds of the squat at [progress] (0 = standing, 0.5 = bottom). */
    private fun squatVerticalBounds(
        view: CameraView3D,
        aspect: Float,
        progress: Float
    ): FloatArray {
        val config = PoseRegistry.getPoseConfig("squat_standard") ?: error("no squat_standard pose")
        val pipeline = SkeletonPipeline(definition)
        val sides = if (config.alternating) listOf(Side.RIGHT, Side.LEFT) else listOf(Side.RIGHT)
        var minY = Float.MAX_VALUE
        var maxY = -Float.MAX_VALUE
        val point = FloatArray(3)
        for (side in sides) {
            val pose = pipeline.produceFrame(
                config.builder,
                PoseContext(progress = progress, side = side, definition = definition)
            ).pose
            for (joint in Joint.entries) {
                X1Bind.toAssetInto(pose.joints[joint.index], unitsPerMetre, point)
                val ndc = project(view, point, aspect)
                if (ndc[1] < minY) minY = ndc[1]
                if (ndc[1] > maxY) maxY = ndc[1]
            }
        }
        return floatArrayOf(minY, maxY)
    }

    @Test
    fun pinchZoomScalesDistanceWithinBoundsAndMovesTheEyeMonotonically() {
        val canonical = canonicalSquat()
        val canonicalDistance = distance(canonical)
        val canonicalTarget = floatArrayOf(canonical.targetX, canonical.targetY, canonical.targetZ)

        var camera = UserCamera3D.IDENTITY
        val distances = mutableListOf(distance(camera.applyTo(canonical)))
        var previousEye = floatArrayOf(canonical.eyeX, canonical.eyeY, canonical.eyeZ)
        var previousDistance = canonicalDistance

        // Pinch in well past the near bound: the first steps must be strict, the last clamped.
        repeat(24) {
            camera = camera.zoomedBy(1.25f)
            val view = camera.applyTo(canonical)
            val d = distance(view)
            assertTrue(
                "distance $d outside [${UserCamera3D.MIN_DISTANCE_METRES}, ${UserCamera3D.MAX_DISTANCE_METRES}]",
                d >= UserCamera3D.MIN_DISTANCE_METRES - 1e-4f &&
                    d <= UserCamera3D.MAX_DISTANCE_METRES + 1e-4f
            )
            distances += d
            val eyeMoved = abs(view.eyeX - previousEye[0]) +
                abs(view.eyeY - previousEye[1]) + abs(view.eyeZ - previousEye[2])
            if (abs(d - previousDistance) > 1e-5f) {
                assertTrue("a distance change must move the eye", eyeMoved > 0f)
            }
            previousDistance = d
            previousEye = floatArrayOf(view.eyeX, view.eyeY, view.eyeZ)
            assertEquals("zoom must not move the aim point", canonicalTarget[0], view.targetX, 1e-4f)
            assertEquals(canonicalTarget[1], view.targetY, 1e-4f)
            assertEquals(canonicalTarget[2], view.targetZ, 1e-4f)
        }
        for (i in 1 until distances.size) {
            assertTrue("distance must not grow while zooming in", distances[i] <= distances[i - 1] + 1e-5f)
        }
        assertTrue("zooming in must actually get closer", distances.last() < canonicalDistance)
        assertEquals(
            maxOf(
                UserCamera3D.MIN_DISTANCE_METRES,
                canonicalDistance * UserCamera3D.MIN_ZOOM_SCALE
            ).coerceAtMost(UserCamera3D.MAX_DISTANCE_METRES),
            distances.last(),
            1e-3f
        )

        // Pinch out well past the far bound.
        var out = UserCamera3D.IDENTITY
        var previousOut = canonicalDistance
        repeat(24) {
            out = out.zoomedBy(1f / 1.25f)
            val d = distance(out.applyTo(canonical))
            assertTrue(
                d in (UserCamera3D.MIN_DISTANCE_METRES - 1e-4f)..(UserCamera3D.MAX_DISTANCE_METRES + 1e-4f)
            )
            assertTrue("distance must not shrink while zooming out", d >= previousOut - 1e-5f)
            previousOut = d
        }
        assertEquals(
            minOf(
                UserCamera3D.MAX_DISTANCE_METRES,
                canonicalDistance * UserCamera3D.MAX_ZOOM_SCALE
            ).coerceAtLeast(UserCamera3D.MIN_DISTANCE_METRES),
            previousOut,
            1e-3f
        )
    }

    @Test
    fun orbitDragUpdatesAnglesCleanlyAndResetRestoresTheCanonicalFraming() {
        val canonical = canonicalSquat()
        val baseDistance = distance(canonical)
        val baseTarget = floatArrayOf(canonical.targetX, canonical.targetY, canonical.targetZ)

        val dragged = UserCamera3D.IDENTITY.orbitedByPixels(120f, -90f, 800)
        assertTrue("horizontal drag must change yaw", abs(dragged.yawRadians) > 0.1f)
        assertTrue("upward drag must raise the camera", dragged.pitchRadians > 0.05f)
        // Drag sensitivity doubled: 120 px across an 800 px viewport is 0.84 rad of yaw, and 90 px
        // vertically is 0.63 rad of tilt.
        assertEquals(0.84f, dragged.yawRadians, 1e-3f)
        assertEquals(0.63f, dragged.pitchRadians, 1e-3f)
        val orbited = dragged.applyTo(canonical)
        assertEquals("orbit holds the target", baseTarget[0], orbited.targetX, 1e-3f)
        assertEquals(baseTarget[1], orbited.targetY, 1e-3f)
        assertEquals(baseTarget[2], orbited.targetZ, 1e-3f)
        assertEquals("orbit holds the distance", baseDistance, distance(orbited), 1e-3f)
        assertNotEquals("orbit moves the eye", canonical.eyeX, orbited.eyeX, 1e-3f)
        val levelOrbit = UserCamera3D.IDENTITY.orbitedByPixels(120f, 0f, 800).applyTo(canonical)
        assertEquals(
            "orbiting must keep the eye at the same elevation (never mirrored through the aim point)",
            canonical.eyeY - canonical.targetY,
            levelOrbit.eyeY - levelOrbit.targetY,
            1e-3f
        )

        // Horizontal rotation is free all the way round; a full turn comes back to the start.
        val turn = 2f * PI.toFloat()
        val fullTurn = UserCamera3D.IDENTITY.orbitedByPixels(
            800f * turn / UserCamera3D.ORBIT_RADIANS_PER_HEIGHT, 0f, 800
        )
        assertEquals(0f, fullTurn.yawRadians, 1e-3f)
        assertEquals(canonical.eyeX, fullTurn.applyTo(canonical).eyeX, 1e-3f)

        // Vertical tilt is clamped short of the poles in both directions.
        val up = UserCamera3D.IDENTITY.orbitedByPixels(0f, -100_000f, 800)
        val down = UserCamera3D.IDENTITY.orbitedByPixels(0f, 100_000f, 800)
        assertEquals(UserCamera3D.MAX_PITCH_RADIANS, up.pitchRadians, 1e-4f)
        assertEquals(-UserCamera3D.MAX_PITCH_RADIANS, down.pitchRadians, 1e-4f)
        assertTrue(
            "tilting all the way down must keep the eye above the deck",
            down.applyTo(canonical).eyeY >= UserCamera3D.MIN_EYE_HEIGHT_METRES - 1e-4f
        )
        assertTrue("tilting up keeps the eye above the aim point", up.applyTo(canonical).eyeY > canonical.eyeY)

        // Pan moves the aim point vertically and laterally without changing the eye-target distance.
        val panned = UserCamera3D.IDENTITY.pannedByPixels(80f, -140f, 800)
        val pannedView = panned.applyTo(canonical)
        assertTrue("vertical pan moves the target", abs(pannedView.targetY - canonical.targetY) > 1e-3f)
        assertTrue("lateral pan moves the target", abs(pannedView.targetX - canonical.targetX) +
            abs(pannedView.targetZ - canonical.targetZ) > 1e-3f)
        assertEquals(baseDistance, distance(pannedView), 1e-3f)
        val clampedPan = UserCamera3D.IDENTITY.pannedByPixels(100_000f, -100_000f, 800)
        assertEquals(-UserCamera3D.MAX_PAN_FRACTION, clampedPan.panRight, 1e-4f)
        assertEquals(-UserCamera3D.MAX_PAN_FRACTION, clampedPan.panUp, 1e-4f)
        val oppositePan = UserCamera3D.IDENTITY.pannedByPixels(-100_000f, 100_000f, 800)
        assertEquals(UserCamera3D.MAX_PAN_FRACTION, oppositePan.panRight, 1e-4f)
        assertEquals(UserCamera3D.MAX_PAN_FRACTION, oppositePan.panUp, 1e-4f)

        // Reset returns the canonical view exactly, not just an equivalent one.
        assertEquals(canonical, dragged.reset().applyTo(canonical))
        assertTrue(dragged.reset().isIdentity)
    }

    @Test
    fun bottomSheetInsetKeepsStandingAndDeepSquatAboveTheControlStrip() {
        val config = PoseRegistry.getPoseConfig("squat_standard") ?: error("no squat_standard pose")
        // 0.20 is a typical fullscreen sheet; 0.35 is the measured folded strip; 0.40 adds the
        // stage's 4% foot clearance margin.
        for (inset in listOf(0.20f, 0.35f, 0.40f)) {
            val insetFramer = ExerciseCameraFramer3D(
                settings = ExerciseCameraFramer3D.Settings(bottomInsetFraction = inset)
            )
            val cutoff = -1f + 2f * inset
            for (aspect in listOf(0.5625f, 1.0f, HERO_ASPECT)) {
                for (preset in listOf(CameraPreset.AUTO, CameraPreset.SIDE)) {
                    val view = insetFramer.frame(config.builder, config.alternating, aspect, preset)
                    for ((label, progress) in listOf("standing" to 0f, "deep squat" to 0.5f)) {
                        val bounds = squatVerticalBounds(view, aspect, progress)
                        assertTrue(
                            "$preset @ $aspect inset $inset $label: feet sink to ${bounds[0]} below " +
                                "the bottom-sheet cutoff $cutoff",
                            bounds[0] > cutoff
                        )
                        assertTrue(
                            "$preset @ $aspect inset $inset $label: crown leaves the frame at ${bounds[1]}",
                            bounds[1] <= 1f
                        )
                    }
                }
            }
        }
    }

    private companion object {
        const val HERO_ASPECT = 1.333f
    }
}
