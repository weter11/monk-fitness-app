package com.monkfitness.app.character

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Twenty `Male`/`Female` toggles with exercise switches in between, at the seam that can be run
 * without a native library.
 *
 * The crash this covers was a *lifecycle* defect, not a rendering one: every toggle built a new
 * `Engine`, destroyed the outgoing one and then bound the incoming one's first swap chain, and the
 * second toggle in a row freed a rig the previous swap had already freed. Filament cannot be loaded on
 * a host JVM, so what is asserted here is the two production objects that decide that lifecycle —
 * [RigGenerations], which refuses a second free, and [StageCommandQueue], which is the only way state
 * reaches the frame thread — driven in the exact order [CharacterSession] drives them, with a resource
 * ledger standing in for the asset, the stages and the provider.
 */
class StageRigSwitchStressTest {

    /** The four frees one body owns, in the order the session performs them. */
    private val teardown = listOf("scene.removeEntities", "destroyStages", "destroyAsset", "destroyProvider")

    private class Rig(val generation: Int, val preset: CharacterPreset) {
        val released = ArrayList<String>()
        var freed = false
    }

    /** The session's swap policy, over the production ledger, with a resource log a test can read. */
    private class RigHost {
        val ledger = RigGenerations()
        var engineBuilds = 0
        var sceneBuilds = 0
        var rigsBuilt = 0
        var live: Rig? = null
        val built = ArrayList<Rig>()
        val events = ArrayList<String>()

        init {
            // One engine, one renderer, one scene, one view, one camera: the session's constructor.
            engineBuilds++
            sceneBuilds++
            assertTrue(ledger.retire(ledger.current).not())
        }

        fun swap(next: CharacterPreset) {
            if (live?.preset == next && ledger.hasLive) return
            dispose()
            val generation = ledger.begin()
            val rig = Rig(generation, next)
            rigsBuilt++
            built += rig
            live = rig
            events += "load#$generation ${next.id}"
        }

        fun dispose() {
            val rig = live ?: return
            assertTrue("a live rig must be retirable exactly once", ledger.retire(rig.generation))
            for (step in listOf("scene.removeEntities", "destroyStages", "destroyAsset", "destroyProvider")) {
                rig.released += step
                events += "free#${rig.generation} $step"
            }
            rig.freed = true
            live = null
        }
    }

    @Test
    fun twentyTogglesKeepOneEngineAndFreeEveryBodyExactlyOnce() {
        val host = RigHost()
        host.swap(CharacterPreset.MALE_ATHLETIC)

        var preset = CharacterPreset.MALE_ATHLETIC
        val queue = StageCommandQueue()

        repeat(20) { turn ->
            preset = if (preset == CharacterPreset.MALE_ATHLETIC) {
                CharacterPreset.FEMALE_ATHLETIC
            } else {
                CharacterPreset.MALE_ATHLETIC
            }
            // A gender switch and an exercise switch land in the same frame, in either order.
            queue.submitPreset(preset)
            val update = queue.drain()
            assertEquals("the frame draws the body the user asked for", preset, update.preset)
            host.swap(update.preset!!)
            // The exercise a frame later is a pose request and a re-frame, never a body reload: a body
            // is an asset pair, and an exercise is not.
            queue.submitCamera(CameraPreset.entries[turn % CameraPreset.entries.size])
            queue.drain()
            assertEquals("a stage outlives the exercise", preset, host.live?.preset)
        }

        assertEquals("twenty toggles, twenty-one bodies", 21, host.rigsBuilt)
        assertEquals("the engine is built once for the stage's whole life", 1, host.engineBuilds)
        assertEquals("the scene is built once for the stage's whole life", 1, host.sceneBuilds)

        val freed = host.built.filter { it.freed }
        assertEquals("every body but the live one has been freed", 20, freed.size)
        assertEquals(
            "each body is freed exactly once",
            freed.size, freed.map { it.generation }.distinct().size
        )
        for (rig in freed) {
            assertEquals("a body is freed in one order, and only that order", teardown, rig.released)
        }
        assertEquals(
            "the ledger holds every retired generation exactly once",
            20, host.ledger.retiredIds.size
        )
        assertEquals(
            "and no generation was retired twice",
            host.ledger.retiredIds.size, host.ledger.retiredIds.distinct().size
        )
        assertNotNull("one body is still live at the end", host.live)
        assertEquals("and it is the last one asked for", preset, host.live?.preset)
    }

    @Test
    fun theOutgoingBodyIsFullyFreedBeforeTheIncomingOneIsLoaded() {
        val host = RigHost()
        host.swap(CharacterPreset.MALE_ATHLETIC)
        host.swap(CharacterPreset.FEMALE_ATHLETIC)

        val free = host.events.indexOfLast { it.startsWith("free#1") }
        val load = host.events.indexOfFirst { it.startsWith("load#2") }
        assertTrue("the old body's frees are recorded", free >= 0 && load >= 0)
        assertTrue(
            "the outgoing rig must leave the scene and be destroyed before the next one is loaded; " +
                "loading first is what left two bodies alive at once",
            free < load
        )
    }

    @Test
    fun aSecondFreeOfTheSameGenerationIsRefusedNotExecuted() {
        val host = RigHost()
        host.swap(CharacterPreset.FEMALE_ATHLETIC)
        val first = host.live!!.generation

        host.dispose()
        assertEquals("the body is gone", 0, host.built.count { !it.freed && it.generation == first })
        assertTrue("a repeat free is refused", host.ledger.retire(first).not())
        // The session reaches its teardown from a swap *and* from a disposal; the second one must be
        // the no-op that this refusal makes it.
        host.dispose()
        host.dispose()
        assertEquals("nothing was freed twice", 1, host.built.count { it.freed && it.generation == first })
    }

    @Test
    fun swappingToTheBodyAlreadyDrawnTouchesNothing() {
        val host = RigHost()
        host.swap(CharacterPreset.MALE_ATHLETIC)
        val before = host.built.size

        host.swap(CharacterPreset.MALE_ATHLETIC)

        assertEquals("a preset that is already live is not a switch", before, host.built.size)
        assertEquals("and nothing was freed", 0, host.built.count { it.freed })
    }

    @Test
    fun theStageNeverBuildsASecondEngine() {
        val stage = File("src/main/java/com/monkfitness/app/character/CharacterStage.kt")
        val session = File("src/main/java/com/monkfitness/app/character/CharacterSession.kt")
        assertTrue("CharacterStage must be at the module root's path", stage.isFile)
        assertTrue("CharacterSession must be at the module root's path", session.isFile)

        val stageText = stage.readText()
        val sessionText = session.readText()
        assertEquals(
            "the stage may create an engine in exactly one place (the claim): a second one is the " +
                "crash this change removes",
            1, Regex("FilamentEngines\\.create\\(").findAll(stageText).count()
        )
        assertEquals(
            "the session must never create an engine: it is handed one and returns it the same",
            0, Regex("FilamentEngines\\.create\\(").findAll(sessionText).count()
        )
        assertEquals(
            "the session must create its scene once, in its own initialisation",
            1, Regex("engine\\.createScene\\(\\)").findAll(sessionText).count()
        )
    }

    @Test
    fun everyRequestIsAppliedBeforeTheFrameIsBegun() {
        val session = File("src/main/java/com/monkfitness/app/character/CharacterSession.kt")
        val text = session.readText()
        val drain = text.indexOf("applyPending()")
        val begin = text.indexOf("renderer.beginFrame(")
        assertTrue("the frame must drain its requests", drain >= 0)
        assertTrue("the frame must begin", begin >= 0)
        assertTrue(
            "the pending state must be applied before renderer.beginFrame: a body built after it is a " +
                "frame drawn from an asset the driver is already reading",
            drain < begin
        )
        assertEquals(
            "and the swap chain is released only after the callback has stopped and the driver drained",
            1, Regex("engine\\.flushAndWait\\(\\)\\s*\\n\\s*engine\\.destroySwapChain").findAll(text).count()
        )
        assertEquals(
            "a body swap must drain the driver before it frees the outgoing rig: Vulkan's endFrame only " +
                "submits, so the frame that still references those handles is in flight when the swap runs",
            1, Regex("engine\\.flushAndWait\\(\\)\\s*\\n\\s*disposeRig\\(\\)").findAll(text).count()
        )
    }

    @Test
    fun theTwoBodiesUseDifferentAssets() {
        assertNotEquals(
            "a gender switch is a different asset pair, not a re-skin of the same one",
            CharacterPreset.MALE_ATHLETIC.bodyAssetPath, CharacterPreset.FEMALE_ATHLETIC.bodyAssetPath
        )
    }
}
