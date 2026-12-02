package com.monkfitness.app.character

import com.monkfitness.app.animation.Vector3
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.lang.reflect.Method

/**
 * The spring pass runs inside the frame loop, so it is measured against an empty loop rather than
 * against zero: the counter reports a cost of its own for any window. A calibration case proves the
 * instrument still moves, because a zero assertion can otherwise pass on a dead counter.
 */
class SpringBoneSolverAllocationTest {

    private val rig: GltfRig = RetargetFixtures.chainRig(
        names = listOf("Anchor", "C0", "C1", "C2"),
        parents = listOf(-1, 0, 1, 2),
        translations = listOf(
            Vector3(0f, 1f, 0f), Vector3(0.1f, 0f, 0f),
            Vector3(0.1f, 0f, 0f), Vector3(0.1f, 0f, 0f)
        )
    )

    private val solver = SpringBoneSolver(
        rig,
        listOf(
            SpringChain(
                name = "fixture",
                bones = listOf("C0", "C1", "C2"),
                stiffness = 40f,
                drag = 3f,
                restCurl = 0.4f,
                curlAxis = floatArrayOf(0f, 0f, 1f)
            )
        )
    )

    private val rotations = FloatArray(rig.nodes.size * 4).also { q ->
        for (index in 0 until rig.nodes.size) q[index * 4 + 3] = 1f
    }
    private val positions: Array<FloatArray> = rig.restWorldTranslations()
    private val capsules = floatArrayOf(0f, 0.94f, 0f, 0.4f, 0.94f, 0f, 0.02f)

    /** A field read of an allocated object cannot be optimised away; a local could be. */
    private var sink: Any? = null

    @Test
    fun aStepAllocatesNoMoreThanAnEmptyLoop() {
        repeat(WARMUP) { solver.step(DT, rotations, positions, capsules) }
        val counter = allocationCounter()

        val baseline = steadyAllocation(counter) { }
        val measured = steadyAllocation(counter) { solver.step(DT, rotations, positions, capsules) }

        assertEquals(
            "one frame of spring motion must allocate no more than an empty loop",
            baseline,
            measured
        )
        assertTrue("the fixture must actually simulate particles", solver.report.moved > 0)
    }

    @Test
    fun theCounterSeesARealAllocationSoTheComparisonIsNotVacuous() {
        val counter = allocationCounter()
        repeat(WARMUP) { allocateControl() }

        val baseline = steadyAllocation(counter) { }
        val measured = steadyAllocation(counter) { allocateControl() }

        assertTrue(
            "the instrument must see a known allocation: baseline=$baseline measured=$measured bytes",
            measured > baseline
        )
    }

    private fun allocateControl() {
        sink = IntArray(ARRAY_INTS)
    }

    /** The smallest count over several identical windows: a JIT transition can only add bytes. */
    private inline fun steadyAllocation(counter: AllocationCounter, body: () -> Unit): Long {
        var best = Long.MAX_VALUE
        repeat(WINDOWS) {
            val before = counter.bytes()
            repeat(MEASURED) { body() }
            best = minOf(best, counter.bytes() - before)
        }
        return best
    }

    private fun allocationCounter(): AllocationCounter {
        val factory = runCatching { Class.forName("java.lang.management.ManagementFactory") }.getOrNull()
        val mxType = runCatching { Class.forName("com.sun.management.ThreadMXBean") }.getOrNull()
        assumeTrue("this gate needs HotSpot's thread management bean", factory != null && mxType != null)

        val bean = factory!!.getMethod("getThreadMXBean").invoke(null)
        val mx = mxType!!
        assumeTrue("the thread bean is not a com.sun.management.ThreadMXBean", mx.isInstance(bean))
        val supported = mx.getMethod("isThreadAllocatedMemorySupported").invoke(bean) as Boolean
        assumeTrue("the JVM does not support thread allocation counting", supported)

        val enabled = mx.getMethod("isThreadAllocatedMemoryEnabled").invoke(bean) as Boolean
        if (!enabled) mx.getMethod("setThreadAllocatedMemoryEnabled", java.lang.Boolean.TYPE).invoke(bean, true)
        assumeTrue(
            "thread allocation counting could not be enabled",
            mx.getMethod("isThreadAllocatedMemoryEnabled").invoke(bean) as Boolean
        )

        return AllocationCounter(
            bean!!, mx.getMethod("getThreadAllocatedBytes", java.lang.Long.TYPE), Thread.currentThread().id
        )
    }

    private class AllocationCounter(
        private val bean: Any,
        private val getter: Method,
        private val threadId: Long
    ) {
        fun bytes(): Long = getter.invoke(bean, threadId) as Long
    }

    private companion object {
        const val DT = 1f / 60f
        const val WARMUP = 200
        const val MEASURED = 500
        const val WINDOWS = 3
        const val ARRAY_INTS = 1024
    }
}
