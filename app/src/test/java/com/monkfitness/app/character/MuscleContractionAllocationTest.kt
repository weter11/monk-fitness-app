package com.monkfitness.app.character

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * The contraction step runs on the frame thread and is allowed no allocation at all.
 *
 * `for (channel in ContractionChannel.entries)` reads as an array walk but lowers to an iterator over
 * the enum entries, i.e. one object per frame. The instrument is the JVM's own per-thread byte counter,
 * reached reflectively because the Android unit-test classpath has no `java.lang.management` at compile
 * time while the run itself is a real JVM, and every window is compared against an empty loop rather
 * than against zero: the instrument reports a small cost of its own.
 */
class MuscleContractionAllocationTest {

    private val angles = FloatArray(ContractionChannel.entries.size * MuscleContraction.SIDE_COUNT) { it * 9f }
    private val contraction = MuscleContraction()

    /** A field write the compiler cannot elide, so the measured work is really done. */
    private var accumulator = 0

    @Test
    fun updatingEveryChannelAllocatesNothing() {
        val counter = allocationCounter()
        repeat(WARMUP) { accumulator += contraction.update(angles) }

        val baseline = steadyAllocation(counter) { }
        val measured = steadyAllocation(counter) { accumulator += contraction.update(angles) }

        assertEquals(
            "the per-frame contraction must allocate no more than an empty loop: baseline=$baseline measured=$measured bytes",
            baseline,
            measured
        )
        assertTrue("the measured update must have run", contraction.weight(ContractionChannel.ELBOW, 0) >= 0f)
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
        accumulator += intArrayOf(1, 2, 3, 4).size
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
        assumeTrue(
            "the JVM does not support thread allocation counting",
            mx.getMethod("isThreadAllocatedMemorySupported").invoke(bean) as Boolean
        )
        if (!(mx.getMethod("isThreadAllocatedMemoryEnabled").invoke(bean) as Boolean)) {
            mx.getMethod("setThreadAllocatedMemoryEnabled", java.lang.Boolean.TYPE).invoke(bean, true)
        }
        assumeTrue(
            "thread allocation counting could not be enabled",
            mx.getMethod("isThreadAllocatedMemoryEnabled").invoke(bean) as Boolean
        )
        val method = mx.getMethod("getThreadAllocatedBytes", java.lang.Long.TYPE)
        return AllocationCounter { method.invoke(bean, Thread.currentThread().id) as Long }
    }

    private fun interface AllocationCounter {
        fun bytes(): Long
    }

    private companion object {
        const val WARMUP = 200
        const val MEASURED = 500
        const val WINDOWS = 5
    }
}
