package com.monkfitness.app.character

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Twenty `Male`/`Female` toggles with exercise switches in between, at the seam that can be run
 * without a native library.
 *
 * The defect this covers is a *lifecycle* one, not a rendering one. Every toggle used to free the
 * outgoing body — destroying the material provider it drew from — and load the incoming one in the
 * same frame; a repeated toggle then died in `SkinMaterialSurface.destroy` on an instance whose
 * provider was already gone, and a frame that outlived a surface teardown crashed in
 * `Renderer.beginFrame` on the chain that teardown had freed. The invariant now: a preset is loaded
 * once, a toggle only moves entities between the scene and the cache, and a body is destroyed exactly
 * once, when the session closes. Filament cannot be loaded on a host JVM, so [RigGenerations] and
 * [StageCommandQueue] are driven in the exact order [CharacterSession] drives them, with a scene
 * ledger standing in for the assets, the stages and the scene.
 */
class StageRigSwitchStressTest {

    /** The four frees one body owns, in the order the session performs them. */
    private val teardown = listOf("scene.removeEntities", "destroyStages", "destroyAsset", "destroyLoader")

    private class Rig(val generation: Int, val preset: CharacterPreset) {
        val released = ArrayList<String>()
        var attached = false
        var freed = false
    }

    /** The session's swap policy, over the production ledger, with a scene log a test can read. */
    private class RigHost {
        val ledger = RigGenerations()
        var engineBuilds = 0
        var sceneBuilds = 0
        var rigsBuilt = 0
        var live: Rig? = null
        val built = ArrayList<Rig>()
        val cache = LinkedHashMap<String, Rig>()
        val events = ArrayList<String>()

        init {
            // One engine, one renderer, one scene, one view, one camera: the session's constructor.
            engineBuilds++
            sceneBuilds++
            assertFalse("a generation that was never issued cannot be retired", ledger.retire(ledger.current))
        }

        /** Builds a preset the first time it is asked for, then only moves scene membership. */
        fun swap(next: CharacterPreset) {
            val target = cache[next.id] ?: Rig(ledger.begin(), next).also {
                rigsBuilt++
                built += it
                cache[next.id] = it
                events += "load#${it.generation} ${next.id}"
            }
            if (target === live) return
            live?.let { outgoing ->
                assertTrue("a body leaves the scene before it stops being live", outgoing.attached)
                outgoing.attached = false
                events += "detach#${outgoing.generation}"
            }
            target.attached = true
            live = target
            events += "attach#${target.generation}"
        }

        fun close() {
            live?.let {
                it.attached = false
                events += "detach#${it.generation}"
            }
            live = null
            for (rig in built) free(rig)
        }

        private fun free(rig: Rig) {
            if (rig.freed) return
            assertTrue("a loaded body is retirable exactly once", ledger.retire(rig.generation))
            assertFalse("a freed body is out of the scene", rig.attached)
            for (step in listOf("scene.removeEntities", "destroyStages", "destroyAsset", "destroyLoader")) {
                rig.released += step
                events += "free#${rig.generation} $step"
            }
            rig.freed = true
        }
    }

    @Test
    fun twentyTogglesKeepOneEngineAndTwoCachedBodies() {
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

        assertEquals("twenty-one toggles are served by two bodies", 2, host.rigsBuilt)
        assertEquals("the engine is built once for the stage's whole life", 1, host.engineBuilds)
        assertEquals("the scene is built once for the stage's whole life", 1, host.sceneBuilds)
        assertEquals("nothing is freed while the session draws", 0, host.built.count { it.freed })
        assertTrue(
            "every body the run drew is still live and cached",
            host.built.all { it.generation in host.ledger.liveIds }
        )
        assertEquals("two generations are live at once, not one", 2, host.ledger.liveIds.size)
        assertNotNull("one body is attached at the end", host.live)
        assertEquals("and it is the last one asked for", preset, host.live?.preset)
    }

    @Test
    fun aSwapDetachesOneBodyAndAttachesTheOtherWithoutFreeingEither() {
        val host = RigHost()
        host.swap(CharacterPreset.MALE_ATHLETIC)
        host.events.clear()

        host.swap(CharacterPreset.FEMALE_ATHLETIC)

        val detach = host.events.indexOfFirst { it.startsWith("detach#") }
        val attach = host.events.indexOfFirst { it.startsWith("attach#") }
        assertTrue("the outgoing body leaves the scene ($host.events)", detach >= 0)
        assertTrue("the incoming body enters it after the outgoing one left", detach < attach)
        assertEquals(
            "a swap frees nothing: the outgoing body is a cache entry, not a leak",
            0,
            host.events.count { it.startsWith("free#") }
        )
        assertEquals("two bodies, two generations, both live", 2, host.ledger.liveIds.size)
    }

    @Test
    fun closingTheSessionFreesEveryCachedBodyExactlyOnce() {
        val host = RigHost()
        host.swap(CharacterPreset.MALE_ATHLETIC)
        host.swap(CharacterPreset.FEMALE_ATHLETIC)
        host.swap(CharacterPreset.MALE_ATHLETIC)
        assertEquals("a cached body is never loaded twice", 2, host.rigsBuilt)

        host.close()

        assertEquals("both cached bodies are freed at session close", 2, host.built.count { it.freed })
        for (rig in host.built) {
            assertEquals("a body is freed in one order, and only that order", teardown, rig.released)
        }
        assertEquals(2, host.ledger.retiredIds.size)
        assertEquals(
            "and no generation was retired twice",
            host.ledger.retiredIds.size,
            host.ledger.retiredIds.distinct().size
        )
        assertTrue("nothing is live once the session is closed", host.ledger.liveIds.isEmpty())
    }

    @Test
    fun aSecondFreeOfTheSameGenerationIsRefusedNotExecuted() {
        val host = RigHost()
        host.swap(CharacterPreset.FEMALE_ATHLETIC)
        val rig = host.live!!

        host.close()
        assertTrue("the body is gone", rig.freed)
        assertFalse("a repeat free is refused", host.ledger.retire(rig.generation))
        // The session reaches its teardown once, from destroy(); a second call must be the no-op that
        // this refusal makes it.
        host.close()
        host.close()
        assertEquals(
            "the body's four frees were recorded once, however often the teardown was asked for",
            4,
            host.events.count { it.startsWith("free#${rig.generation} ") }
        )
    }

    @Test
    fun swappingToTheBodyAlreadyDrawnTouchesNothing() {
        val host = RigHost()
        host.swap(CharacterPreset.MALE_ATHLETIC)
        val before = host.built.size
        val attaches = host.events.count { it.startsWith("attach#") }

        host.swap(CharacterPreset.MALE_ATHLETIC)

        assertEquals("a preset that is already live is not a switch", before, host.built.size)
        assertEquals(
            "and the scene is not written again",
            attaches,
            host.events.count { it.startsWith("attach#") }
        )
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
    fun theSwapPathNeverFreesABody() {
        val session = File("src/main/java/com/monkfitness/app/character/CharacterSession.kt")
        assertTrue("CharacterSession must be at the module root's path", session.isFile)
        val text = session.readText()
        assertFalse(
            "a body swap must not dispose the outgoing body: that teardown is what crashed the second " +
                "toggle on both backends",
            text.contains("disposeRig")
        )

        val show = text.indexOf("private fun showRig(")
        val next = text.indexOf("private fun ", show + 1)
        assertTrue("the swap must exist as one function", show >= 0 && next > show)
        val swap = text.substring(show, next)
        assertFalse("and it must free nothing", swap.contains(".release()"))
        assertTrue("it detaches the body it replaces", swap.contains("current?.detach()"))
        assertTrue("and attaches the one it cached or built", swap.contains("target.attach()"))
        assertTrue(
            "the drain comes before the scene write: Vulkan's endFrame only submits, so a frame that " +
                "still walks the outgoing body's entities is in flight when the swap runs",
            swap.indexOf("engine.flushAndWait()") in 0 until swap.indexOf("current?.detach()")
        )
    }

    @Test
    fun everyRequestIsAppliedBeforeTheFrameIsBegun() {
        val session = File("src/main/java/com/monkfitness/app/character/CharacterSession.kt")
        val text = session.readText()
        val drain = text.indexOf("applyPending()")
        val begin = text.indexOf("renderer.beginFrame(")
        val upload = text.indexOf("body.uploadMuscleLayer(layers.selection)")
        assertTrue("the frame must drain its requests", drain >= 0)
        assertTrue("the frame must begin", begin >= 0)
        assertTrue(
            "the pending state must be applied before renderer.beginFrame: a body built after it is a " +
                "frame drawn from an asset the driver is already reading",
            drain < begin
        )
        // The chain is taken at the point of use, after the work that takes milliseconds: a surface
        // torn down in that window must leave this frame drawing nothing rather than into a freed chain.
        val take = text.indexOf("val chain = swapChain", upload)
        assertTrue("the frame must take the chain", take >= 0)
        assertTrue("after the frame's own work, not before it", take > upload)
        assertTrue("and before the frame it draws", take < begin)
    }

    @Test
    fun aSurfaceTeardownClearsTheChainBeforeItFreesIt() {
        val session = File("src/main/java/com/monkfitness/app/character/CharacterSession.kt")
        val text = session.readText()
        val release = text.indexOf("private fun releaseSwapChain()")
        assertTrue("the chain must be freed in one place", release >= 0)
        val take = text.indexOf("swapChain = null", release)
        val destroy = text.indexOf("engine.destroySwapChain(chain)", release)
        assertTrue("the field must be cleared", take > release)
        assertTrue(
            "the field must be cleared before the handle is freed, never after",
            destroy > take
        )
        assertEquals(
            "and the local taken from the field is what is freed, not the field read again",
            1, Regex("engine\\.destroySwapChain\\(chain\\)").findAll(text).count()
        )
        assertEquals(
            "no other site may destroy a chain",
            1, Regex("destroySwapChain\\(").findAll(text).count()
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
