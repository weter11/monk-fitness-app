package com.monkfitness.app.character

import com.monkfitness.app.animation.Vector3
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * The spring pass, measured on a three-node fixture: a static anchor and a two-segment chain that
 * hangs in +X. Every number below is read from the solver's own buffers, not from a re-implementation.
 */
class SpringBoneSolverTest {

    private val rig: GltfRig = RetargetFixtures.chainRig(
        names = listOf("Anchor", "C0", "C1"),
        parents = listOf(-1, 0, 1),
        translations = listOf(Vector3(0f, 1f, 0f), Vector3(0.12f, 0f, 0f), Vector3(0.12f, 0f, 0f))
    )

    private fun rotations(): FloatArray {
        val q = FloatArray(rig.nodes.size * 4)
        for (index in 0 until rig.nodes.size) q[index * 4 + 3] = 1f
        return q
    }

    private fun solver(
        gravityScale: Float = 1f,
        stiffness: Float = 30f,
        restCurl: Float = 0f,
        curlAxis: FloatArray = floatArrayOf(0f, 0f, 1f)
    ) = SpringBoneSolver(
        rig,
        listOf(
            SpringChain(
                name = "fixture",
                bones = listOf("C0", "C1"),
                stiffness = stiffness,
                drag = 2f,
                gravityScale = gravityScale,
                restCurl = restCurl,
                curlAxis = curlAxis
            )
        )
    )

    private fun run(
        solver: SpringBoneSolver,
        steps: Int,
        dt: Float = 1f / 60f,
        rotations: FloatArray = rotations(),
        positions: Array<FloatArray> = rig.restWorldTranslations(),
        capsules: FloatArray = FloatArray(0),
        onStep: (Int) -> Unit = {}
    ): Pair<FloatArray, Array<FloatArray>> {
        var r = rotations
        var p = positions
        for (step in 0 until steps) {
            solver.step(dt, r, p, capsules)
            onStep(step)
        }
        return r to p
    }

    @Test
    fun aChainSagsUnderGravityAndSettles() {
        val spring = solver()
        val (_, moved) = run(spring, 400)
        // The array that came back is the one passed in: the solver writes the caller's positions.
        assertTrue("the solver must write the caller's array", moved[2][1] < 0.999f)
        val sag = 1f - moved[2][1]
        assertTrue("a hanging chain sags by millimetres, not metres: $sag", sag in 0.001f..0.05f)

        // Settled: the last ten steps move less than half a millimetre in total.
        val before = moved[2].copyOf()
        run(spring, 10, positions = moved)
        val drift = sqrt(
            (moved[2][0] - before[0]) * (moved[2][0] - before[0]) +
                (moved[2][1] - before[1]) * (moved[2][1] - before[1]) +
                (moved[2][2] - before[2]) * (moved[2][2] - before[2])
        )
        assertTrue("a settled chain must stop moving, drifted $drift m", drift < 5e-4f)
    }

    @Test
    fun aWeightlessChainConvergesOntoItsRestShape() {
        val spring = solver(gravityScale = 0f, stiffness = 60f)
        val positions = rig.restWorldTranslations()
        positions[2][0] += 0.08f
        positions[2][1] -= 0.08f
        run(spring, 600, positions = positions)
        val error = sqrt(
            (positions[2][0] - 0.24f) * (positions[2][0] - 0.24f) +
                (positions[2][1] - 1f) * (positions[2][1] - 1f) +
                positions[2][2] * positions[2][2]
        )
        assertTrue("the chain must converge onto its rest target, off by $error m", error < 0.002f)
    }

    @Test
    fun anAnchorImpulseLeavesTheChainBehindAndItRecovers() {
        val spring = solver(gravityScale = 0f, stiffness = 45f)
        val rotations = rotations()
        val positions = rig.restWorldTranslations()
        run(spring, 200, rotations = rotations, positions = positions)

        // The body lunges 12 cm in one frame: the tail may not arrive with it.
        positions[0][0] += 0.12f
        spring.step(1f / 60f, rotations, positions, FloatArray(0))
        val lag = abs(positions[2][0] - 0.36f)
        assertTrue("the chain must lag a root impulse, lag was $lag m", lag > 0.01f)

        run(spring, 400, rotations = rotations, positions = positions)
        val recovered = abs(positions[2][0] - 0.36f)
        assertTrue("the chain must settle after the impulse, still $recovered m out", recovered < 0.01f)
    }

    @Test
    fun aChainIsPushedOutOfEveryCapsule() {
        val spring = solver()
        // A capsule under the chain, close enough that gravity would bury the tail in it.
        val capsules = floatArrayOf(0f, 0.975f, 0f, 0.35f, 0.975f, 0f, 0.03f)
        val rotations = rotations()
        val positions = rig.restWorldTranslations()
        run(spring, 400, rotations = rotations, positions = positions, capsules = capsules)

        assertEquals("a projected chain carries no penetration", 0f, spring.worstPenetration(capsules), 1e-5f)
        assertTrue("the projection must have run", spring.report.capsuleCorrections > 0)
        val clearance = 0.03f + 0.004f
        for (index in 1..2) {
            assertTrue(
                "particle $index sits ${positions[index][1] - 0.975f} m above the capsule axis",
                positions[index][1] - 0.975f >= clearance - 1e-4f
            )
        }
    }

    @Test
    fun everyWrittenBoneStaysAFiniteUnitQuaternionUnderAMovingRoot() {
        val spring = solver()
        val rotations = rotations()
        val positions = rig.restWorldTranslations()
        var extreme = 0
        for (step in 0 until 1200) {
            // A squat-sized oscillation with a jittering clock, including the pathological values.
            val phase = step / 17f
            positions[0][0] = 0.10f * kotlin.math.sin(phase)
            positions[0][1] = 1f - 0.05f * kotlin.math.cos(phase)
            val dt = when (step % 211) {
                0 -> Float.NaN
                1 -> -1f
                2 -> 0f
                3 -> 1e9f
                else -> 1f / 60f
            }
            spring.step(dt, rotations, positions, FloatArray(0))
            if (!rotationsFinite(rotations)) extreme++
        }
        assertEquals("no step may write a non-finite rotation", 0, extreme)
        for (index in 0 until rig.nodes.size) {
            assertTrue("joint $index must be a unit quaternion", RigQuatMath.isUnit(rotations, index * 4))
        }
        for (index in 0 until rig.nodes.size) {
            assertTrue(
                "joint $index position must be finite",
                positions[index][0].isFinite() && positions[index][1].isFinite() &&
                    positions[index][2].isFinite()
            )
        }
    }

    @Test
    fun anInvalidClockChangesNothing() {
        val spring = solver()
        val rotations = rotations()
        val positions = rig.restWorldTranslations()
        run(spring, 60, rotations = rotations, positions = positions)
        val x = positions[2][0]
        val y = positions[2][1]
        assertEquals("a zero step is not a frame", 0, spring.step(0f, rotations, positions, FloatArray(0)))
        assertEquals("a NaN step is not a frame", 0, spring.step(Float.NaN, rotations, positions, FloatArray(0)))
        assertEquals("a negative step is not a frame", 0, spring.step(-0.5f, rotations, positions, FloatArray(0)))
        assertEquals("a rejected step must not move the chain", x, positions[2][0], 0f)
        assertEquals("a rejected step must not move the chain", y, positions[2][1], 0f)
    }

    @Test
    fun anEmptyRigDoesNoWorkAtAll() {
        val spring = SpringBoneSolver(rig, emptyList())
        assertTrue("a rig without chains must report the no-op", spring.isEmpty)
        assertEquals(0, spring.chainCount)
        val rotations = rotations()
        val positions = rig.restWorldTranslations()
        assertEquals(0, spring.step(1f / 60f, rotations, positions, FloatArray(0)))
        assertEquals("nothing ran, so the clock did not advance", 0L, spring.report.steps)
    }

    @Test
    fun aRestCurlBendsTheChainInsteadOfLeavingItStraight() {
        val straight = solver(gravityScale = 0f, stiffness = 60f)
        val straightPositions = rig.restWorldTranslations()
        run(straight, 60, positions = straightPositions)

        val curled = solver(gravityScale = 0f, stiffness = 60f, restCurl = 1f)
        val curledPositions = rig.restWorldTranslations()
        run(curled, 60, positions = curledPositions)

        val bend = abs(curledPositions[2][1] - straightPositions[2][1])
        assertTrue("a 1 radian rest curl must lift the tail off the straight line, moved $bend m", bend > 0.02f)
    }

    /** True when every rotation block the solver may have written is finite. */
    private fun rotationsFinite(q: FloatArray): Boolean {
        for (index in 0 until q.size) if (!q[index].isFinite()) return false
        return true
    }

    @Test
    fun aChainThatIsNotAParentChildRunIsRefused() {
        val error = runCatching {
            SpringBoneSolver(rig, listOf(SpringChain("broken", listOf("C0", "Anchor"))))
        }.exceptionOrNull()
        assertTrue("an out-of-order chain must be refused, got $error", error is IllegalArgumentException)
    }
}
