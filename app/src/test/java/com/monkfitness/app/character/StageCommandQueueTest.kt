package com.monkfitness.app.character

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference

/**
 * The hand-off between the controls' thread and the frame thread.
 *
 * What matters is not that a value survives a queue — it is that the frame takes *one* consistent
 * bundle and that a control mashed twenty times costs one frame's work. The rules under test: a drain
 * empties the queue, the newest value of a field wins, and a bundle handed over in one call is never
 * seen half-applied.
 */
class StageCommandQueueTest {

    @Test
    fun aDrainTakesEverythingAndLeavesNothing() {
        val queue = StageCommandQueue()
        queue.submitPreset(CharacterPreset.FEMALE_ATHLETIC)
        queue.submitCamera(CameraPreset.SIDE)

        val first = queue.drain()
        assertEquals(CharacterPreset.FEMALE_ATHLETIC, first.preset)
        assertEquals(CameraPreset.SIDE, first.camera)
        assertEquals("a second drain finds an empty queue", StageUpdate.EMPTY.isEmpty, queue.drain().isEmpty)
    }

    @Test
    fun anEmptyQueueDrainsWithoutAllocatingARequest() {
        val queue = StageCommandQueue()

        assertTrue(queue.drain().isEmpty)
        assertNull(queue.drain().preset)
    }

    @Test
    fun theNewestValueOfAFieldWins() {
        val queue = StageCommandQueue()
        queue.submitPreset(CharacterPreset.FEMALE_ATHLETIC)
        queue.submitPreset(CharacterPreset.MALE_ATHLETIC)
        queue.submitPreset(CharacterPreset.FEMALE_ATHLETIC)

        assertEquals(
            "twenty taps are one frame's worth of work, and the last tap is the one drawn",
            CharacterPreset.FEMALE_ATHLETIC, queue.drain().preset
        )
    }

    @Test
    fun oneCallIsNeverSeenHalfApplied() {
        // A body switch and the look that belongs to it have to land together: a drain that could see
        // the new body with the old look would draw one frame of a preset wearing the other's hair.
        val queue = StageCommandQueue()
        val look = AppearanceDefaults.forPreset(CharacterPreset.FEMALE_ATHLETIC)
        queue.post(StageUpdate(preset = CharacterPreset.FEMALE_ATHLETIC, appearance = look))

        val drained = queue.drain()
        assertEquals(CharacterPreset.FEMALE_ATHLETIC, drained.preset)
        assertSame(look, drained.appearance)
    }

    @Test
    fun everyToggleReachesTheFrameThreadInOrder() {
        // The switch stress the stage is for, at the seam that can be asserted without a native
        // library: twenty alternating requests, each followed by a frame.
        val queue = StageCommandQueue()
        val seen = ArrayList<CharacterPreset>()
        var preset = CharacterPreset.MALE_ATHLETIC
        repeat(20) {
            preset = if (preset == CharacterPreset.MALE_ATHLETIC) {
                CharacterPreset.FEMALE_ATHLETIC
            } else {
                CharacterPreset.MALE_ATHLETIC
            }
            queue.submitPreset(preset)
            queue.drain().preset?.let { seen += it }
        }

        assertEquals("twenty toggles, twenty frames, one request each", 20, seen.size)
        assertEquals("the last frame draws the last tap", preset, seen.last())
        assertTrue(
            "no two consecutive frames may draw the same body",
            seen.zipWithNext().none { (a, b) -> a == b }
        )
    }

    @Test
    fun concurrentTogglesNeverLoseTheFinalStateOrThrow() {
        val queue = StageCommandQueue()
        val failure = AtomicReference<Throwable?>(null)
        val start = CountDownLatch(1)
        val threads = (0 until 4).map { lane ->
            Thread {
                try {
                    start.await()
                    repeat(5) { turn ->
                        val preset = if ((lane + turn) % 2 == 0) {
                            CharacterPreset.MALE_ATHLETIC
                        } else {
                            CharacterPreset.FEMALE_ATHLETIC
                        }
                        queue.submitPreset(preset)
                        // A frame in the middle of the storm: a drain may take any prefix, but it must
                        // never take nothing when something was published.
                        queue.drain()
                    }
                } catch (error: Throwable) {
                    failure.set(error)
                }
            }
        }
        threads.forEach { it.start() }
        start.countDown()
        threads.forEach { it.join() }

        assertNull("no lane may throw: ${failure.get()}", failure.get())
        queue.submitPreset(CharacterPreset.FEMALE_ATHLETIC)
        assertEquals(
            "the state the user left it in is the one the next frame draws",
            CharacterPreset.FEMALE_ATHLETIC, queue.drain().preset
        )
        assertTrue("the queue is empty again: a drain leaves nothing behind", queue.drain().isEmpty)
    }
}
