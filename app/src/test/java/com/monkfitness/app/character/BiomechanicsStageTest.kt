package com.monkfitness.app.character

import com.monkfitness.app.animation.PoseContext
import com.monkfitness.app.animation.Side
import com.monkfitness.app.animation.SkeletonDefinition
import com.monkfitness.app.animation.SkeletonPipeline
import com.monkfitness.app.animation.SkeletonPose
import com.monkfitness.app.poses.PoseRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * The biomechanics pass, measured over the whole exercise corpus on both presets: every joint inside
 * its physiological range across the rep, no capsule overlap, the stance soles on or above the floor,
 * and no quaternion that is NaN or off unit length.
 *
 * The sweep is the registry, not a hand-written list, so a newly registered exercise is covered by
 * being registered. Frames are produced through the same call the renderer makes
 * (`pipeline.produceFrame(builder, environment, supported)` after the same 11-frame warm-up), and the
 * measurement reads the rig transforms the skinning palette is built from — a gate on the drawn pose,
 * not on the intent.
 *
 * Before/after, because a gate that cannot fail proves nothing: [raw] retargets without the pass and
 * [solved] with it, and the range test requires the raw sweep to actually leave a joint out of range.
 */
class BiomechanicsStageTest {

    private class Frame(val id: String, val progress: Float, val pose: SkeletonPose)

    /** One preset's cached sweep: the frames, plus both sides of the pass for each frame. */
    private class Sweep(
        val preset: CharacterPreset,
        val rig: GltfRig,
        val rom: RomProfile,
        val capsules: BodyCapsuleSet,
        val frames: List<Frame>,
        /** Solver attached: the state the skin is drawn from. */
        val solved: List<FloatArray>,
        val solvedPositions: List<Array<FloatArray>>,
        /** Solver absent: what the retarget alone produces. */
        val raw: List<FloatArray>,
        val rawPositions: List<Array<FloatArray>>
    )

    private fun rigOf(preset: CharacterPreset): GltfRig =
        GltfRig.parse(File("src/main/assets/${preset.bodyAssetPath}").readBytes())

    private fun build(preset: CharacterPreset): Sweep {
        val rig = rigOf(preset)
        val rom = RomProfile.forPreset(preset)
        val capsules = BodyCapsuleSet.forPreset(preset)
        val solver = BiomechanicsSolver(rig, rom, capsules, floorY = 0f)
        // The poses stay on the shared definition, but the bind the bones are aimed from is the one
        // the body was authored in: the runtime reads `preset.bindDefinition` here, and a preset whose
        // mesh binds in its own stance would otherwise be swept against a stance it does not have.
        val bind = preset.bindDefinition
        val solvedRetarget = PoseRetargeter(rig, MonkJointResolver.resolve(rig), BoneMap.basis, bind, solver)
        val rawRetarget = PoseRetargeter(rig, MonkJointResolver.resolve(rig), BoneMap.basis, bind, null)
        val frames = ArrayList<Frame>(2048)
        val solved = ArrayList<FloatArray>(2048)
        val solvedPositions = ArrayList<Array<FloatArray>>(2048)
        val raw = ArrayList<FloatArray>(2048)
        val rawPositions = ArrayList<Array<FloatArray>>(2048)

        for (id in PoseRegistry.animationIds.sorted()) {
            val config = PoseRegistry.getPoseConfig(id)!!
            val builder = config.builder
            val pipeline = SkeletonPipeline(DEF)
            val environment = builder.metadata.environment
            val supported = builder.metadata.support.supportPoints
            fun ctx(p: Float, s: Side) = PoseContext(p, s, DEF, 0.0166f, 2500f)
            val sides = if (config.alternating) listOf(Side.RIGHT, Side.LEFT) else listOf(Side.RIGHT)
            for (side in sides) {
                repeat(11) { pipeline.produceFrame(builder.build(ctx(0.3f, side)), environment, supported) }
                for (step in 0..STEPS) {
                    val progress = step.toFloat() / STEPS
                    val pose = pipeline.produceFrame(builder.build(ctx(progress, side)), environment, supported).pose
                    val copy = SkeletonPose().apply { copyFrom(pose) }
                    frames += Frame("$id/${side.name}", progress, copy)
                    rawRetarget.boneMatrices(copy, unitsPerMetre)
                    solvedRetarget.boneMatrices(copy, unitsPerMetre)
                    raw += rawRetarget.worldRotations.copyOf()
                    rawPositions += copyPositions(rawRetarget)
                    solved += solvedRetarget.worldRotations.copyOf()
                    solvedPositions += copyPositions(solvedRetarget)
                }
            }
        }
        return Sweep(preset, rig, rom, capsules, frames, solved, solvedPositions, raw, rawPositions)
    }

    private fun copyPositions(retargeter: PoseRetargeter): Array<FloatArray> =
        Array(retargeter.worldPositions.size) { retargeter.worldPositions[it].copyOf() }

    /** Every joint inside its range, on every frame of every exercise, on both presets. */
    @Test
    fun everyJointStaysInsideItsRangeAcrossTheCorpus() {
        var frames = 0
        var clamped = 0
        val violations = ArrayList<String>()
        for (sweep in SWEEPS) {
            val solver = BiomechanicsSolver(sweep.rig, sweep.rom, sweep.capsules, floorY = 0f)
            for (index in sweep.frames.indices) {
                frames++
                var frameClamped = false
                for ((bone, limit) in sweep.rom.limits) {
                    if (sweep.rom.referenceOf(bone) == null) continue
                    val angle = solver.jointAngleDegrees(bone, sweep.solved[index], sweep.solvedPositions[index])
                    if (angle.isNaN()) continue
                    if (angle > limit.maxAngleDegrees + RANGE_TOLERANCE_DEG) {
                        violations += "${sweep.preset.id} ${sweep.frames[index].id}@${sweep.frames[index].progress} " +
                            "$bone $angle > ${limit.maxAngleDegrees}"
                    }
                    if (limit.hinge) {
                        val plane = solver.hingePlaneDeviationDegrees(bone, sweep.solved[index], sweep.solvedPositions[index])
                        // The allowance is the one the pass enforces: a stance that already leaves the
                        // plane by θ spends it, so the corpus is judged against the hinge it has.
                        val slack = solver.hingePlaneSlackDegrees(
                            bone, sweep.solved[index], sweep.solvedPositions[index]
                        )
                        if (!plane.isNaN() && plane > slack + PLANE_TOLERANCE_DEG) {
                            violations += "${sweep.preset.id} ${sweep.frames[index].id}@${sweep.frames[index].progress} " +
                                "$bone ${plane}deg out of its hinge plane, slack $slack"
                        }
                    }
                    if (angle > limit.maxAngleDegrees * 0.98f) frameClamped = true
                }
                if (frameClamped) clamped++
            }
        }
        println("AUDIT solved sweep frames=$frames near-limit frames=$clamped violations=${violations.size}")
        assertTrue("joints outside their range:\n" + violations.take(20).joinToString("\n"), violations.isEmpty())
        assertTrue("anti-vacuity: the sweep covers every exercise on both sides (measured $frames frames)", frames >= 3000)
        assertTrue("anti-vacuity: some frames must sit near a limit, or the range was never reached ($clamped)", clamped > 0)
    }

    /**
     * The oracle, re-derived from the frame the skin was drawn from: on a limb whose two bones share
     * an axis at rest the joint angle *is* the angle between the drawn segments. The pass used to
     * measure a vector that was neither bone — 90 degrees at rest on every elbow and knee — which is
     * why the range gate could read green over a folded joint.
     */
    @Test
    fun theMeasuredAngleIsTheAngleTheDrawnBonesMake() {
        val limbs = listOf(
            Triple("LeftArm", "LeftForeArm", "LeftHand"),
            Triple("RightArm", "RightForeArm", "RightHand"),
            Triple("LeftUpLeg", "LeftLeg", "LeftFoot"),
            Triple("RightUpLeg", "RightLeg", "RightFoot")
        )
        var worst = 0f
        var worstWhere = ""
        var frames = 0
        for (sweep in SWEEPS) {
            val solver = BiomechanicsSolver(sweep.rig, sweep.rom, sweep.capsules, floorY = 0f)
            val nodes = limbs.map {
                intArrayOf(
                    sweep.rig.nodeByName(it.first)!!,
                    sweep.rig.nodeByName(it.second)!!,
                    sweep.rig.nodeByName(it.third)!!
                )
            }
            val names = limbs.map { it.second }
            for (index in sweep.frames.indices) {
                frames++
                val positions = sweep.solvedPositions[index]
                for (limb in nodes.indices) {
                    val joints = nodes[limb]
                    val drawn = segmentAngle(positions[joints[0]], positions[joints[1]], positions[joints[2]])
                    val measured = solver.jointAngleDegrees(names[limb], sweep.solved[index], positions)
                    val error = abs(measured - drawn)
                    if (error > worst) {
                        worst = error
                        worstWhere = "${sweep.preset.id} ${sweep.frames[index].id}@${sweep.frames[index].progress} " +
                            "${names[limb]} measured ${"%.2f".format(measured)} deg, drawn ${"%.2f".format(drawn)} deg"
                    }
                }
            }
        }
        println("AUDIT angle oracle: $frames frames x ${limbs.size} limbs, worst disagreement ${"%.4f".format(worst)} deg")
        assertTrue(
            "the measured joint angle must be the angle the bones were drawn at, worst at $worstWhere",
            worst < 0.05f
        )
    }

    /** Angle between the segments `a→b` and `b→c`, in degrees, from world positions alone. */
    private fun segmentAngle(a: FloatArray, b: FloatArray, c: FloatArray): Float {
        val ux = b[0] - a[0]; val uy = b[1] - a[1]; val uz = b[2] - a[2]
        val vx = c[0] - b[0]; val vy = c[1] - b[1]; val vz = c[2] - b[2]
        val cx = uy * vz - uz * vy
        val cy = uz * vx - ux * vz
        val cz = ux * vy - uy * vx
        val dot = ux * vx + uy * vy + uz * vz
        return Math.toDegrees(kotlin.math.atan2(sqrt(cx * cx + cy * cy + cz * cz), dot).toDouble()).toFloat()
    }

    /** The same measurement without the pass: the corpus does leave joints outside their range. */
    @Test
    fun theCorpusItselfExceedsSomeRangeSoTheGateIsDiscriminating() {
        var worstExcess = 0f
        var worstWhere = ""
        for (sweep in SWEEPS) {
            val solver = BiomechanicsSolver(sweep.rig, sweep.rom, sweep.capsules, floorY = 0f)
            for (index in sweep.frames.indices) {
                for ((bone, limit) in sweep.rom.limits) {
                    if (sweep.rom.referenceOf(bone) == null) continue
                    val angle = solver.jointAngleDegrees(bone, sweep.raw[index], sweep.rawPositions[index])
                    if (angle.isNaN()) continue
                    val excess = angle - limit.maxAngleDegrees
                    if (excess > worstExcess) {
                        worstExcess = excess
                        worstWhere = "${sweep.preset.id} ${sweep.frames[index].id}@${sweep.frames[index].progress} $bone"
                    }
                }
            }
        }
        println("AUDIT raw joint excess: worst=${worstExcess}deg at $worstWhere")
        assertTrue(
            "the raw retarget must exceed some joint's range, otherwise this gate cannot fail " +
                "(worst $worstExcess deg at $worstWhere)",
            worstExcess > 1f
        )
    }

    /** No capsule pair interpenetrates on any frame of either preset. */
    @Test
    fun noCapsulePairPenetratesOnAnyFrame() {
        var worst = 0f
        var worstWhere = ""
        var worstPair = ""
        var frames = 0
        for (sweep in SWEEPS) {
            val solver = BiomechanicsSolver(sweep.rig, sweep.rom, sweep.capsules, floorY = 0f)
            for (index in sweep.frames.indices) {
                frames++
                val depth = solver.deepestPenetration(sweep.solved[index], sweep.solvedPositions[index])
                if (depth > worst) {
                    worst = depth
                    worstWhere = "${sweep.preset.id} ${sweep.frames[index].id}@${sweep.frames[index].progress}"
                    worstPair = solver.deepestPenetrationPair(sweep.solved[index], sweep.solvedPositions[index])
                }
            }
        }
        println("AUDIT solved capsule penetration: worst=${worst * 1000f}mm at $worstWhere ($worstPair)")
        assertTrue(
            "capsule pairs penetrate by up to ${worst * 1000f} mm at $worstWhere ($worstPair)",
            worst <= PENETRATION_TOLERANCE_M
        )
        assertTrue("anti-vacuity: the sweep covers every exercise on both sides (measured $frames frames)", frames >= 3000)
    }

    /** The pose the retarget produces alone does penetrate, so the projection is doing real work. */
    @Test
    fun theRawRetargetPenetratesCapsulesSoTheProjectionIsDoingWork() {
        var worst = 0f
        var worstWhere = ""
        for (sweep in SWEEPS) {
            val solver = BiomechanicsSolver(sweep.rig, sweep.rom, sweep.capsules, floorY = 0f)
            for (index in sweep.frames.indices) {
                val depth = solver.deepestPenetration(sweep.raw[index], sweep.rawPositions[index])
                if (depth > worst) {
                    worst = depth
                    worstWhere = "${sweep.preset.id} ${sweep.frames[index].id}@${sweep.frames[index].progress}"
                }
            }
        }
        println("AUDIT raw capsule penetration: worst=${worst * 1000f}mm at $worstWhere")
        assertTrue(
            "the uncorrected retarget must overlap some capsule pair (worst $worst m at $worstWhere)",
            worst > 0.005f
        )
    }

    /** The stance soles never pass through the floor. */
    @Test
    fun stanceSolesNeverPassThroughTheFloor() {
        var lowest = Float.MAX_VALUE
        var lowestWhere = ""
        for (sweep in SWEEPS) {
            val solver = BiomechanicsSolver(sweep.rig, sweep.rom, sweep.capsules, floorY = 0f)
            for (index in sweep.frames.indices) {
                val sole = solver.lowestSole(sweep.solved[index], sweep.solvedPositions[index])
                if (sole < lowest) {
                    lowest = sole
                    lowestWhere = "${sweep.preset.id} ${sweep.frames[index].id}@${sweep.frames[index].progress}"
                }
            }
        }
        println("AUDIT lowest sole: ${lowest * 1000f}mm at $lowestWhere")
        assertTrue(
            "a stance sole reached y=$lowest at $lowestWhere",
            lowest >= -FLOOR_TOLERANCE_M
        )
    }

    /** Grounding is one-sided: a pose whose support is a bench is not dragged down to the floor. */
    @Test
    fun groundingLiftsOnlyAndLeavesASupportedPoseWhereItIs() {
        val sweep = SWEEPS.first { it.preset == CharacterPreset.MALE_ATHLETIC }
        val rig = sweep.rig
        val solver = BiomechanicsSolver(rig, sweep.rom, sweep.capsules, floorY = 0f)
        val index = sweep.frames.indexOfFirst { it.id.startsWith("step_up_standard") }
        assertTrue("the corpus must carry the step-up exercise", index >= 0)
        val before = sweep.rawPositions[index][rig.nodeByName("Hips")!!].copyOf()
        solver.solve(sweep.raw[index], sweep.rawPositions[index])
        val after = sweep.rawPositions[index][rig.nodeByName("Hips")!!]
        assertEquals(
            "a step-up supported on a box must not be pulled down to the floor",
            before[1], after[1], 1e-4f
        )
    }

    /** Every published quaternion is finite and unit length, on the frame the skin is drawn from. */
    @Test
    fun everyPublishedQuaternionIsFiniteAndUnitLength() {
        for (sweep in SWEEPS) {
            for (index in sweep.solved.indices) {
                val quats = sweep.solved[index]
                val positions = sweep.solvedPositions[index]
                for (node in 0 until quats.size / 4) {
                    assertTrue(
                        "${sweep.preset.id} ${sweep.frames[index].id}@${sweep.frames[index].progress} " +
                            "node $node is not a unit quaternion",
                        RigQuatMath.isUnit(quats, node * 4)
                    )
                    for (axis in 0..2) {
                        assertTrue(
                            "${sweep.preset.id} ${sweep.frames[index].id} node $node position is not finite",
                            positions[node][axis].isFinite()
                        )
                    }
                }
            }
        }
    }

    /** The capsule set covers every part the limiter claims, on both presets, with sane margins. */
    @Test
    fun theCapsuleSetCoversEachPartWithAPositiveRadius() {
        for (preset in CharacterPreset.entries) {
            val set = BodyCapsuleSet.forPreset(preset)
            assertEquals("$preset part count", 11, set.size)
            val parts = set.capsules.map { it.id }
            for (required in listOf("head", "chest", "pelvis", "upper_armL", "upper_armR", "forearmL",
                "forearmR", "thighL", "thighR", "calfL", "calfR")) {
                assertTrue("$preset must model $required", parts.contains(required))
            }
            for (capsule in set.capsules) {
                assertTrue("${capsule.id} radius must be positive", capsule.radius > 0f)
                assertTrue("${capsule.id} span must be a range", capsule.startFraction < capsule.endFraction)
            }
            assertTrue("$preset pair count", set.pairs.size >= 30)
        }
    }

    private companion object {
        val DEF = SkeletonDefinition.DEFAULT_ADULT
        val unitsPerMetre: Float = X1Bind.unitsPerMetre(DEF)

        /** Steps per rep: the same 1/24 sampling the kinematic invariant sweep uses. */
        const val STEPS = 24

        const val RANGE_TOLERANCE_DEG = 0.5f
        const val PLANE_TOLERANCE_DEG = 0.5f
        const val PENETRATION_TOLERANCE_M = 0.0005f
        const val FLOOR_TOLERANCE_M = 0.002f

        /** Both presets, swept once: the pass runs over the whole corpus and is read by every gate. */
        val SWEEPS: List<Sweep> by lazy {
            val test = BiomechanicsStageTest()
            CharacterPreset.entries.map { test.build(it) }
        }
    }
}
