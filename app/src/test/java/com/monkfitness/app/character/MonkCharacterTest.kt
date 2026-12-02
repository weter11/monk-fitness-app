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
import kotlin.math.abs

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
    fun theBodyIsTheSharedRigPlusItsOwnClothBonesAndTheGroundRoot() {
        val body = rig()
        val names = jointNames(body)
        val athletic = jointNames(GltfRig.parse(bytes(CharacterPreset.MALE_ATHLETIC.bodyAssetPath)))
        assertEquals("the monk declares its cloth bones", preset.clothBones, 10)
        assertEquals("the monk's joint count", CharacterPreset.BASE_JOINTS + 11, names.size)
        assertEquals("the shared rig is untouched and in order", athletic, names.take(CharacterPreset.BASE_JOINTS))
        assertEquals(
            "the cloth bones are the ones the chains name",
            listOf("Sash_L1", "Sash_L2", "Sash_L3", "Sash_R1", "Sash_R2", "Sash_R3",
                   "Hem_F1", "Hem_F2", "Hem_B1", "Hem_B2"),
            names.subList(CharacterPreset.BASE_JOINTS, CharacterPreset.BASE_JOINTS + 10)
        )
        // The floor's root is last and outside the pelvis subtree, so the retargeter's walk never
        // reaches it: a squat must not lift the ground with the hips.
        assertEquals("the stationary floor root", "Ground", names.last())
        val ground = requireNotNull(body.nodeByName("Ground")) { "the ground root is not a bone of the asset" }
        assertEquals("the ground hangs off the armature, not the pelvis", 0, body.nodes[ground].parent)
        val rest = body.restWorldTranslations()[ground]
        assertEquals("the ground root sits at the origin", 0f, rest[0], 1e-6f)
        assertEquals("the ground root sits at the origin", 0f, rest[1], 1e-6f)
        assertEquals("the ground root sits at the origin", 0f, rest[2], 1e-6f)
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
    fun theGroundIsASkinnedQuadOnTheStationaryRoot() {
        // The floor is a primitive of the body's own skinned renderable, not a second entity: one more
        // entity beside the figure is what faults this driver's render pass. This is the gate that keeps
        // it that way, and keeps it on the ground at y = 0.
        val doc = GlbDoc(bytes(preset.bodyAssetPath))
        val primitive = doc.primitive(1, "HumanoidBody")
        val attributes = primitive.getJSONObject("attributes")
        val indices = doc.ints(primitive.getInt("indices"))
        assertEquals("a quad is two triangles", 6, indices.size)
        assertEquals("the quad never shares a vertex with the body", "[0, 2, 1, 0, 3, 2]", indices.toList().toString())

        val positions = doc.floats(attributes.getInt("POSITION"))
        assertEquals("four vertices", 12, positions.size)
        for (vertex in 0 until 4) {
            assertEquals("the floor lies at y = 0", 0f, positions[vertex * 3 + 1], 1e-6f)
            assertEquals("the floor reaches the camera's stand-off", 8f, abs(positions[vertex * 3]), 1e-5f)
            assertEquals("the floor reaches the camera's stand-off", 8f, abs(positions[vertex * 3 + 2]), 1e-5f)
        }
        val normals = doc.floats(attributes.getInt("NORMAL"))
        for (vertex in 0 until 4) {
            assertEquals("the quad faces the sky", 1f, normals[vertex * 3 + 1], 1e-5f)
        }

        // a ubyte4 accessor, one row per vertex: values 0..62, so the raw bytes are the joint slots.
        val joints = doc.bytes(attributes.getInt("JOINTS_0"))
        val weights = doc.floats(attributes.getInt("WEIGHTS_0"))
        val ground = jointNames(rig()).indexOf("Ground")
        assertTrue("the ground is a joint of the body's skin", ground >= 0)
        for (vertex in 0 until 4) {
            assertEquals("vertex $vertex rides the ground root", ground, joints[vertex * 4].toInt() and 0xFF)
            assertEquals("vertex $vertex is fully bound to the root", 1f, weights[vertex * 4], 1e-6f)
            assertEquals("vertex $vertex has no second influence", 0f, weights[vertex * 4 + 1], 1e-6f)
        }
        // Every morph target is declared, with no delta: a target count that differed between the two
        // primitives makes gltfio refuse the mesh, and a non-zero delta would lift the floor with the body.
        val targets = primitive.getJSONArray("targets")
        assertEquals("the floor declares the body's own morph count", 5, targets.length())
        for (index in 0 until targets.length()) {
            val delta = doc.floats(targets.getJSONObject(index).getInt("POSITION"))
            assertTrue("morph $index leaves the floor alone", delta.all { it == 0f })
        }
    }

    @Test
    fun theTrouserWaistIsClosedUnderTheSashAndInsideTheTunic() {
        // The open top edge of a trouser tube was visible between the tunic's hem and the sash. This
        // measures the two surfaces that have to cover it, from the shipped asset's own vertices.
        val doc = GlbDoc(bytes(preset.appearanceAssetPath))
        val robe = doc.mesh("Apparel_ShaolinRobe")
        val ranges = robe.getJSONObject("extras").getJSONObject("parts")
        val positions = doc.floats(
            robe.getJSONArray("primitives").getJSONObject(0).getJSONObject("attributes").getInt("POSITION")
        )
        fun part(name: String): List<FloatArray> {
            val range = ranges.getJSONArray(name)
            val start = range.getInt(0)
            val count = range.getInt(1)
            return (start until start + count).map {
                floatArrayOf(positions[it * 3], positions[it * 3 + 1], positions[it * 3 + 2])
            }
        }

        val sash = part("Sash_Band")
        val trousers = part("Trousers_L") + part("Trousers_R")
        val tunic = part("Tunic")
        val sashBottom = sash.minOf { it[1] }
        val sashTop = sash.maxOf { it[1] }
        val trouserTop = trousers.maxOf { it[1] }
        val tunicHem = tunic.minOf { it[1] }

        assertTrue(
            "the trouser waist must reach into the sash band: top $trouserTop, band $sashBottom..$sashTop",
            trouserTop in (sashBottom + 0.02f)..sashTop
        )

        // A ring is 24 vertices; the surfaces are lofted, so the radius at a height is the two nearest
        // rings' own half extents, interpolated.
        fun ringsOf(part: List<FloatArray>): List<List<FloatArray>> = part.chunked(RING)
        fun radiiAt(rings: List<List<FloatArray>>, y: Float): Pair<Float, Float> {
            var above = rings.first()
            var below = rings.first()
            for (ring in rings) {
                val ringY = ring.sumOf { it[1].toDouble() }.toFloat() / ring.size
                if (ringY <= y) below = ring
                if (ringY >= y) { above = ring; break }
            }
            fun half(ring: List<FloatArray>, axis: Int): Float =
                (ring.maxOf { it[axis] } - ring.minOf { it[axis] }) / 2f
            val belowY = below.sumOf { it[1].toDouble() }.toFloat() / below.size
            val aboveY = above.sumOf { it[1].toDouble() }.toFloat() / above.size
            val span = (aboveY - belowY).takeIf { it > 1e-6f }
            val t = if (span == null) 0f else ((y - belowY) / span).coerceIn(0f, 1f)
            return (half(below, 0) + (half(above, 0) - half(below, 0)) * t) to
                (half(below, 2) + (half(above, 2) - half(below, 2)) * t)
        }

        var worstSash = 0f
        var worstTunic = 0f
        for (vertex in trousers) {
            val (x, y, z) = Triple(vertex[0], vertex[1], vertex[2])
            if (y >= sashBottom) {
                val (a, b) = radiiAt(ringsOf(sash), y)
                worstSash = maxOf(worstSash, (x / a) * (x / a) + (z / b) * (z / b))
            }
            if (y >= tunicHem) {
                val (a, b) = radiiAt(ringsOf(tunic), y)
                worstTunic = maxOf(worstTunic, (x / a) * (x / a) + (z / b) * (z / b))
            }
        }
        println("waist coverage: sash $worstSash tunic $worstTunic")
        assertTrue("the trouser waist is inside the sash where the two overlap ($worstSash)", worstSash <= 1f)
        assertTrue("the tunic hem covers the trousers down to $tunicHem ($worstTunic)", worstTunic <= 1f)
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
            val mesh = if (meshName == null) json.getJSONArray("meshes").getJSONObject(0)
            else mesh(meshName)
            return mesh.getJSONArray("primitives").getJSONObject(index)
        }

        fun mesh(name: String): JSONObject {
            val meshes = json.getJSONArray("meshes")
            return (0 until meshes.length()).map { meshes.getJSONObject(it) }
                .first { it.optString("name") == name }
        }

        /** Every float of a `VECn`/`SCALAR` accessor, in vertex order. */
        fun floats(accessorIndex: Int): FloatArray {
            val entry = json.getJSONArray("accessors").getJSONObject(accessorIndex)
            check(entry.getInt("componentType") == 5126) { "accessor $accessorIndex is not float" }
            val components = when (entry.getString("type")) {
                "SCALAR" -> 1
                "VEC2" -> 2
                "VEC3" -> 3
                "VEC4" -> 4
                else -> error("accessor $accessorIndex has type ${entry.getString("type")}")
            }
            val (base, length) = accessor(accessorIndex)
            val out = FloatArray(entry.getInt("count") * components)
            check(out.size * 4 == length) { "accessor $accessorIndex is ${length}B for ${out.size} floats" }
            val copy = bin.duplicate().order(ByteOrder.LITTLE_ENDIAN)
            copy.position(base)
            val floats = copy.asFloatBuffer()
            floats.get(out, 0, out.size)
            return out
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

        /** The accessor's own bytes, for attributes whose components are not one of [ints]' shapes. */
        fun bytes(accessorIndex: Int): ByteArray = slice(accessorIndex)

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
        /** Every lofts in the generator emit a 24-vertex ring. */
        const val RING = 24
    }
}
