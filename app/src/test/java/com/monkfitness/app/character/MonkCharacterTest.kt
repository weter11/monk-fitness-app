package com.monkfitness.app.character

import com.monkfitness.app.anatomy.MuscleLayer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.lang.reflect.Method
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The monk preset: the athletic surface on the shared rig, ten cloth bones after it, and a spring
 * pass that keeps the sash and hem out of the body.
 *
 * The body is the same surface the muscle layers were sculpted against — the parity gate is what makes
 * reusing those assets legitimate rather than hopeful — and the cloth bones are appended so the
 * palette prefix every other consumer uploads cannot move.
 */
class MonkCharacterTest {

    private val preset = CharacterPreset.MONK

    private fun bytes(path: String): ByteArray {
        val file = File("src/main/assets/$path")
        assertTrue("generated asset missing: ${file.absolutePath}", file.exists())
        return file.readBytes()
    }

    private fun rig(): GltfRig = GltfRig.parse(bytes(preset.bodyAssetPath))

    private fun jointNames(rig: GltfRig): List<String> = rig.jointNodes.map { rig.nodes[it].name }

    @Test
    fun theBodyIsTheSharedRigPlusItsOwnClothBones() {
        val body = rig()
        val names = jointNames(body)
        val athletic = jointNames(GltfRig.parse(bytes(CharacterPreset.MALE_ATHLETIC.bodyAssetPath)))
        assertEquals("the monk declares its cloth bones", preset.clothBones, 10)
        assertEquals("the monk's joint count", CharacterPreset.BASE_JOINTS + 10, names.size)
        assertEquals("the shared rig is untouched and in order", athletic, names.take(CharacterPreset.BASE_JOINTS))
        assertEquals(
            "the cloth bones are the ones the chains name",
            listOf("Sash_L1", "Sash_L2", "Sash_L3", "Sash_R1", "Sash_R2", "Sash_R3",
                   "Hem_F1", "Hem_F2", "Hem_B1", "Hem_B2"),
            names.drop(CharacterPreset.BASE_JOINTS)
        )
    }

    @Test
    fun everyClothBoneIsAParentChildRunTheSolverCanStep() {
        val body = rig()
        val chains = SpringChains.forPreset(preset, body)
        assertEquals("two sash tails and two hem runs", 4, chains.size)
        // Constructing the solver is the gate: it refuses a chain naming an unknown bone, or one that
        // is not a parent-child run.
        val solver = SpringBoneSolver(body, chains)
        assertEquals(4, solver.chainCount)
        for (chain in chains) {
            for (bone in chain.bones) {
                assertTrue("${chain.name} names a bone the asset carries", body.nodeByName(bone) != null)
            }
        }
    }

    @Test
    fun theMonkStaysInsideTheSkinnedRenderableCeiling() {
        val look = AppearanceDefaults.forPreset(preset)
        val partitions = 2
        val normal = SceneBudget.active(partitions, look, SkinMode.OPAQUE)
        val xray = SceneBudget.active(partitions, look, SkinMode.XRAY)
        assertEquals("body, two muscle partitions, eyes, one robe", 5, normal)
        assertEquals("x-ray removes the robe", 4, xray)
        assertTrue("normal mode at the driver's ceiling", normal <= SceneBudget.ceiling(SkinMode.OPAQUE))
        assertTrue("x-ray at the driver's ceiling", xray <= SceneBudget.ceiling(SkinMode.XRAY))
        assertEquals("the monk is bare-headed and robed", HairStyle.NONE, look.hairStyle)
        assertEquals("the robe is the monk's garment", ApparelSet.SHAOLIN_ROBE, look.apparel)
        assertEquals("the baked skin maps draw only on NATIVE", SkinTone.NATIVE, look.skinTone)
    }

    @Test
    fun theShippedBodySurfaceHasNoBoundaryAndNoNonManifoldEdge() {
        // Stage 6A's note: the generated numbers measured the body before export. This counts the
        // edges of the primitive the runtime actually skins, from the GLB's own index buffer.
        val census = edgeCensus(bytes(preset.bodyAssetPath), "HumanoidBody")
        println("monk body edges=${census.total} boundary=${census.boundary} nonManifold=${census.nonManifold}")
        assertEquals("a closed surface has no boundary edge", 0, census.boundary)
        assertEquals("no edge is shared by more than two triangles", 0, census.nonManifold)
        assertTrue("the census must have walked a real surface", census.total > 30_000)
    }

    @Test
    fun theBodySurfaceTheMusclesWereSculptedForIsByteIdentical() {
        // Reusing muscles_sup/deep is only sound if the monk's surface is the athletic surface: the
        // muscles sit within 1.5 mm of the skin they were clamped to.
        val monk = GlbDoc(bytes(preset.bodyAssetPath))
        val athletic = GlbDoc(bytes(CharacterPreset.MALE_ATHLETIC.bodyAssetPath))
        val monkPrim = monk.primitive(0)
        val athPrim = athletic.primitive(0)
        val monkPosition = monk.hash(monkPrim.getJSONObject("attributes").getInt("POSITION"))
        val athPosition = athletic.hash(athPrim.getJSONObject("attributes").getInt("POSITION"))
        println("body parity position=$athPosition/$monkPosition")
        assertEquals("positions", athPosition, monkPosition)
        assertEquals("indices", athletic.hash(athPrim.getInt("indices")), monk.hash(monkPrim.getInt("indices")))
        val monkTargets = monkPrim.getJSONArray("targets")
        val athTargets = athPrim.getJSONArray("targets")
        assertEquals("morph count", athTargets.length(), monkTargets.length())
        for (index in 0 until athTargets.length()) {
            val ath = athletic.hash(athTargets.getJSONObject(index).getInt("POSITION"))
            val own = monk.hash(monkTargets.getJSONObject(index).getInt("POSITION"))
            println("morph $index parity=$ath/$own")
            assertEquals("morph target $index", ath, own)
        }
    }

    @Test
    fun theSpringPassAllocatesNothingAndLeavesNoCapsulePenetration() {
        val body = rig()
        val chains = SpringChains.forPreset(preset, body)
        val solver = SpringBoneSolver(body, chains)
        val capsules = SpringCapsules(body, BodyCapsuleSet.forPreset(preset))
        val rest = body.restWorldTranslations()
        val positions = Array(rest.size) { rest[it].copyOf() }
        val rotations = FloatArray(body.nodes.size * 4).also { q ->
            for (index in 0 until body.nodes.size) q[index * 4 + 3] = 1f
        }
        val hips = body.nodeByName("Hips")

        // A squat: the pelvis drops and the whole body turns forward, which is the motion that swings
        // a sash into the thigh.
        fun pose(step: Int) {
            val phase = step * 0.12f
            val drop = 0.09f * kotlin.math.sin(phase).coerceAtLeast(0f)
            for (index in positions.indices) positions[index][1] = rest[index][1] - drop
            if (hips != null) {
                val angle = 0.55f * kotlin.math.sin(phase)
                val c = kotlin.math.cos(angle / 2)
                val s = kotlin.math.sin(angle / 2)
                // Rotation about X, carried into every bone below the pelvis.
                for (index in 0 until body.nodes.size) {
                    rotations[index * 4] = s
                    rotations[index * 4 + 1] = 0f
                    rotations[index * 4 + 2] = 0f
                    rotations[index * 4 + 3] = c
                }
            }
        }

        for (step in 0 until 120) {
            pose(step)
            solver.step(1f / 60f, rotations, positions, capsules.write(rotations, positions))
        }
        val corrections = solver.report.capsuleCorrections
        println("monk spring: steps=${solver.report.steps} moved=${solver.report.moved} " +
            "maxDisp=${solver.report.maxDisplacementMetres} capsuleCorrections=$corrections")
        assertEquals("a penetrations-free sash: the solver never has to push a particle out", 0, corrections)
        assertTrue("the chains must actually move", solver.report.moved > 0)

        // Allocation: the same window as an empty loop, measured the way the pass runs in the frame.
        repeat(200) { step ->
            pose(step)
            solver.step(1f / 60f, rotations, positions, capsules.write(rotations, positions))
        }
        val counter = allocationCounter()
        val baseline = steadyAllocation(counter) { }
        val measured = steadyAllocation(counter) {
            solver.step(1f / 60f, rotations, positions, capsules.write(rotations, positions))
        }
        assertEquals("one frame of cloth motion must allocate no more than an empty loop", baseline, measured)
    }

    // ---- helpers -------------------------------------------------------------------------------

    private class EdgeCensus(val total: Int, val boundary: Int, val nonManifold: Int)

    private fun edgeCensus(bytes: ByteArray, meshName: String): EdgeCensus {
        val doc = GlbDoc(bytes)
        val primitive = doc.primitive(0, meshName)
        val indices = doc.ints(primitive.getInt("indices"))
        val counts = HashMap<Long, Int>(indices.size)
        var triangle = 0
        while (triangle + 2 < indices.size) {
            val a = indices[triangle]
            val b = indices[triangle + 1]
            val c = indices[triangle + 2]
            for ((x, y) in listOf(a to b, b to c, c to a)) {
                val key = (minOf(x, y).toLong() shl 32) or maxOf(x, y).toLong()
                counts[key] = (counts[key] ?: 0) + 1
            }
            triangle += 3
        }
        var boundary = 0
        var nonManifold = 0
        for (count in counts.values) {
            if (count == 1) boundary++
            if (count > 2) nonManifold++
        }
        return EdgeCensus(counts.size, boundary, nonManifold)
    }

    private class GlbDoc(private val bytes: ByteArray) {
        private val json: JSONObject
        private val bin: ByteBuffer

        init {
            val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            buffer.int
            buffer.int
            buffer.int
            val length = buffer.int
            buffer.int  // chunk type: JSON
            val chunk = ByteArray(length)
            buffer.get(chunk)
            json = JSONObject(String(chunk, Charsets.UTF_8))
            val binLength = buffer.int
            val binType = buffer.int
            check(binType == 0x004E4942) { "second chunk is not BIN" }
            val binBytes = ByteArray(binLength)
            buffer.get(binBytes)
            bin = ByteBuffer.wrap(binBytes).order(ByteOrder.LITTLE_ENDIAN)
        }

        fun primitive(index: Int, meshName: String? = null): JSONObject {
            val meshes = json.getJSONArray("meshes")
            val mesh = if (meshName == null) meshes.getJSONObject(0)
            else (0 until meshes.length()).map { meshes.getJSONObject(it) }
                .first { it.optString("name") == meshName }
            return mesh.getJSONArray("primitives").getJSONObject(index)
        }

        private fun accessor(index: Int): Pair<Int, Int> {
            val entry = json.getJSONArray("accessors").getJSONObject(index)
            val view = json.getJSONArray("bufferViews").getJSONObject(entry.getInt("bufferView"))
            val base = view.optInt("byteOffset", 0) + entry.optInt("byteOffset", 0)
            return base to view.getInt("byteLength")
        }

        fun hash(accessorIndex: Int): String =
            java.security.MessageDigest.getInstance("SHA-256").digest(slice(accessorIndex))
                .joinToString("") { "%02x".format(it) }.take(16)

        fun slice(accessorIndex: Int): ByteArray {
            val (base, length) = accessor(accessorIndex)
            val out = ByteArray(length)
            val copy = bin.duplicate()
            copy.position(base)
            copy.get(out)
            return out
        }

        fun ints(accessorIndex: Int): IntArray {
            val entry = json.getJSONArray("accessors").getJSONObject(accessorIndex)
            val raw = slice(accessorIndex)
            val component = entry.getInt("componentType")
            val count = entry.getInt("count")
            return when (component) {
                5123 -> IntArray(count) { ((raw[it * 2].toInt() and 0xFF) or
                    ((raw[it * 2 + 1].toInt() and 0xFF) shl 8)) }
                5125 -> IntArray(count) { ByteBuffer.wrap(raw, it * 4, 4)
                    .order(ByteOrder.LITTLE_ENDIAN).int }
                else -> error("unsupported index component $component")
            }
        }
    }

    private var sink: Any? = null

    private fun steadyAllocation(counter: AllocationCounter, body: () -> Unit): Long {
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
        val enabled = mx.getMethod("isThreadAllocatedMemoryEnabled").invoke(bean) as Boolean
        if (!enabled) mx.getMethod("setThreadAllocatedMemoryEnabled", java.lang.Boolean.TYPE).invoke(bean, true)
        return AllocationCounter(bean!!, mx.getMethod("getThreadAllocatedBytes", java.lang.Long.TYPE),
            Thread.currentThread().id)
    }

    private class AllocationCounter(
        private val bean: Any,
        private val getter: Method,
        private val threadId: Long
    ) {
        fun bytes(): Long = getter.invoke(bean, threadId) as Long
    }

    private companion object {
        const val WINDOWS = 3
        const val MEASURED = 500
    }
}
