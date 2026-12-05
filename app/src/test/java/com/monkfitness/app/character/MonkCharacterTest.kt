package com.monkfitness.app.character

import com.monkfitness.app.anatomy.MuscleLayer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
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
        //
        // The asset splits vertices along its UV chart seams, so a glTF edge index alone reports every
        // seam as a boundary. Welding by exact position restores the surface the generator built and
        // is the measurement that matters: a seam may duplicate a vertex, it may not tear the mesh.
        val doc = GlbDoc(bytes(preset.bodyAssetPath))
        val primitive = doc.primitive(0)
        val positions = doc.floats(primitive.getJSONObject("attributes").getInt("POSITION"))
        val indices = doc.ints(primitive.getInt("indices"))
        val weld = weld(positions)
        val census = edgeCensus(indices, weld)
        println(
            "monk body edges=${census.total} boundary=${census.boundary} nonManifold=${census.nonManifold} " +
                "vertices=${positions.size / 3} welded=${weld.distinct().size}"
        )
        assertEquals("a closed surface has no boundary edge", 0, census.boundary)
        assertEquals("no edge is shared by more than two triangles", 0, census.nonManifold)
        assertTrue("the census must have walked a real surface", census.total > 30_000)
        assertTrue(
            "the chart seams must only duplicate vertices, never drop one",
            weld.distinct().size in 18_000..positions.size / 3
        )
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
        fun ringsOf(part: List<FloatArray>): List<List<FloatArray>> =
            part.chunked(RING).sortedBy { ring -> ring.sumOf { it[1].toDouble() } }
        // The ring's own centre: the garment follows the torso's centre line, so its z radius is not
        // measured from the asset's origin.
        fun radiiAt(rings: List<List<FloatArray>>, y: Float): FloatArray {
            var above = rings.first()
            var below = rings.first()
            for (ring in rings) {
                val ringY = ring.sumOf { it[1].toDouble() }.toFloat() / ring.size
                if (ringY <= y) below = ring
                if (ringY >= y) { above = ring; break }
            }
            fun half(ring: List<FloatArray>, axis: Int): Float =
                (ring.maxOf { it[axis] } - ring.minOf { it[axis] }) / 2f
            fun centre(ring: List<FloatArray>, axis: Int): Float =
                (ring.maxOf { it[axis] } + ring.minOf { it[axis] }) / 2f
            val belowY = below.sumOf { it[1].toDouble() }.toFloat() / below.size
            val aboveY = above.sumOf { it[1].toDouble() }.toFloat() / above.size
            val span = (aboveY - belowY).takeIf { it > 1e-6f }
            val t = if (span == null) 0f else ((y - belowY) / span).coerceIn(0f, 1f)
            return FloatArray(3) { axisIndex ->
                val source = if (axisIndex == 0) 0 else 2
                val a = if (axisIndex == 2) centre(below, source) else half(below, source)
                val b = if (axisIndex == 2) centre(above, source) else half(above, source)
                a + (b - a) * t
            }
        }

        var worstSash = 0f
        var worstTunic = 0f
        for (vertex in trousers) {
            val (x, y, z) = Triple(vertex[0], vertex[1], vertex[2])
            if (y >= sashBottom) {
                val radii = radiiAt(ringsOf(sash), y)
                worstSash = maxOf(worstSash, (x / radii[0]) * (x / radii[0]) +
                    ((z - radii[2]) / radii[1]) * ((z - radii[2]) / radii[1]))
            }
            if (y >= tunicHem && y < sashBottom) {
                val radii = radiiAt(ringsOf(tunic), y)
                worstTunic = maxOf(worstTunic, (x / radii[0]) * (x / radii[0]) +
                    ((z - radii[2]) / radii[1]) * ((z - radii[2]) / radii[1]))
            }
        }
        println("waist coverage: sash $worstSash tunic $worstTunic")
        assertTrue("the trouser waist is inside the sash where the two overlap ($worstSash)", worstSash <= 1f)
        assertTrue("the tunic hem covers the trousers down to $tunicHem ($worstTunic)", worstTunic <= 1f)
    }

    @Test
    fun theMonkIsHisOwnSurfaceAndNotTheAthleticBodyUnderAnotherName() {
        // The monk used to be the athletic surface re-skinned, and this test pinned the two digests
        // together so the muscle pair could be shared. He is his own frame now (a leaner ribcage, a
        // longer neck, a smaller skull), so what has to hold is the opposite: a body silently rebuilt
        // from the athletic preset — which would leave his muscles clamped to a surface that is not
        // drawn — has to fail here. The pairing itself is gated by MonkMuscleContainmentTest, which
        // reads the shipped skin and refuses a ring vertex that crosses it.
        val monk = GlbDoc(bytes(preset.bodyAssetPath))
        val athletic = GlbDoc(bytes(CharacterPreset.MALE_ATHLETIC.bodyAssetPath))
        val monkPrim = monk.primitive(0)
        val athPrim = athletic.primitive(0)
        val monkSurface = surfaceDigest(monkPrim, monk)
        val athSurface = surfaceDigest(athPrim, athletic)
        println("body surface digest=$athSurface/$monkSurface")
        assertNotEquals("the monk must not carry the athletic body's surface", athSurface, monkSurface)
        val monkTargets = monkPrim.getJSONArray("targets")
        val athTargets = athPrim.getJSONArray("targets")
        assertEquals("morph count", athTargets.length(), monkTargets.length())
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

    @Test
    fun everyGarmentFacePointsAwayFromItsOwnAxis() {
        // The right trouser ring was mirrored by a signed radius cap, so every face below the waist
        // wound inward and drew its back side. This reads the shipped triangles, not the builder.
        val doc = GlbDoc(bytes(preset.appearanceAssetPath))
        val robe = doc.mesh("Apparel_ShaolinRobe")
        val ranges = robe.getJSONObject("extras").getJSONObject("parts")
        val primitive = robe.getJSONArray("primitives").getJSONObject(0)
        val attributes = primitive.getJSONObject("attributes")
        val positions = doc.floats(attributes.getInt("POSITION"))
        val indices = doc.ints(primitive.getInt("indices"))
        var evaluated = 0
        var inward = 0
        var rimFold = 0
        val keys = ranges.keys()
        while (keys.hasNext()) {
            val name = keys.next()
            val range = ranges.getJSONArray(name)
            val start = range.getInt(0)
            val count = range.getInt(1)
            var axisX = 0f
            if (name.startsWith("Trousers")) {
                for (vertex in start until start + count) axisX += positions[vertex * 3]
                axisX /= count
            }
            val axisZ = if (name == "Tunic" || name == "Sash_Band") 0.004f else 0f
            var triangle = 0
            while (triangle + 2 < indices.size) {
                val a = indices[triangle]
                val b = indices[triangle + 1]
                val c = indices[triangle + 2]
                if (a in start until start + count && b in start until start + count &&
                    c in start until start + count
                ) {
                    val ax = positions[a * 3]; val ay = positions[a * 3 + 1]; val az = positions[a * 3 + 2]
                    val bx = positions[b * 3]; val by = positions[b * 3 + 1]; val bz = positions[b * 3 + 2]
                    val cx = positions[c * 3]; val cy = positions[c * 3 + 1]; val cz = positions[c * 3 + 2]
                    val nx = (by - ay) * (cz - az) - (bz - az) * (cy - ay)
                    val nz = (bx - ax) * (cy - ay) - (by - ay) * (cx - ax)
                    val centroidX = (ax + bx + cx) / 3f
                    val centroidZ = (az + bz + cz) / 3f
                    val radialX = if (name.startsWith("Sash_Tail")) 0f else centroidX - axisX
                    val radialZ = if (name.startsWith("Sash_Tail")) 1f else centroidZ - axisZ
                    evaluated++
                    if (nx * radialX + nz * radialZ <= 0f) {
                        // The tunic's open armhole rim is a fold: its faces can look up and inward,
                        // and the garment material is double-sided so they are never culled.
                        if (name == "Tunic" && cy > 1.30f) rimFold++ else inward++
                    }
                }
                triangle += 3
            }
        }
        println("garment faces evaluated=$evaluated inward=$inward rimFold=$rimFold")
        assertEquals("a garment face on the clothed surface points into the body", 0, inward)
        assertTrue("the armhole fold must stay a small open edge ($rimFold of $evaluated)", rimFold < evaluated / 8)
    }

    @Test
    fun theGarmentsCarrySaffronCharcoalAndADarkSash() {
        val doc = GlbDoc(bytes(preset.appearanceAssetPath))
        val robe = doc.mesh("Apparel_ShaolinRobe")
        val ranges = robe.getJSONObject("extras").getJSONObject("parts")
        val primitive = robe.getJSONArray("primitives").getJSONObject(0)
        val attributes = primitive.getJSONObject("attributes")
        assertTrue("the garment must carry its baked colour", attributes.has("COLOR_0"))
        val colours = doc.bytes(attributes.getInt("COLOR_0"))
        fun mean(name: String): FloatArray {
            val range = ranges.getJSONArray(name)
            val start = range.getInt(0)
            val count = range.getInt(1)
            val mean = FloatArray(4)
            for (vertex in start until start + count) {
                for (channel in 0 until 4) {
                    mean[channel] += (colours[vertex * 4 + channel].toInt() and 0xFF) / 255f
                }
            }
            for (channel in 0 until 4) mean[channel] /= count
            return mean
        }
        val tunic = mean("Tunic")
        val trousers = mean("Trousers_L")
        val sash = mean("Sash_Band")
        println("garment colours tunic=${tunic.toList()} trousers=${trousers.toList()} sash=${sash.toList()}")
        assertTrue("the tunic must be saffron: red ${tunic[0]} green ${tunic[1]} blue ${tunic[2]}",
            tunic[0] > 0.35f && tunic[0] > tunic[1] * 2.0f && tunic[1] > tunic[2] * 4.0f)
        assertTrue("the trousers must be charcoal: ${trousers.toList()}",
            (trousers.take(3).maxOrNull() ?: 0f) < 0.06f)
        assertTrue("the sash must be dark and warmer than the trousers: ${sash.toList()}",
            sash[0] in 0.02f..0.09f && sash[0] > sash[1] && sash[1] > sash[2])
        assertTrue("the tunic and trousers must contrast", tunic[0] > trousers[0] * 8f)
    }

    @Test
    fun theTrouserHipsClearTheThighsByTheWidenedMargin() {
        val appearance = GlbDoc(bytes(preset.appearanceAssetPath))
        val robe = appearance.mesh("Apparel_ShaolinRobe")
        val ranges = robe.getJSONObject("extras").getJSONObject("parts")
        val primitive = robe.getJSONArray("primitives").getJSONObject(0)
        val positions = appearance.floats(
            primitive.getJSONObject("attributes").getInt("POSITION")
        )
        val body = GlbDoc(bytes(preset.bodyAssetPath))
        val bodyPositions = body.floats(
            body.primitive(0).getJSONObject("attributes").getInt("POSITION")
        )
        val y = 0.84f
        for (side in listOf("L", "R")) {
            val sign = if (side == "L") 1f else -1f
            val range = ranges.getJSONArray("Trousers_$side")
            val start = range.getInt(0)
            val count = range.getInt(1)
            val rings = (0 until count / RING).map { ring ->
                (0 until RING).map { k ->
                    val at = (start + ring * RING + k) * 3
                    floatArrayOf(positions[at], positions[at + 1], positions[at + 2])
                }
            }.sortedBy { ring -> ring.sumOf { it[1].toDouble() } }
            var below = rings.first()
            var above = rings.first()
            for (ring in rings) {
                val ringY = ring.sumOf { it[1].toDouble() }.toFloat() / ring.size
                if (ringY <= y) below = ring
                if (ringY >= y) { above = ring; break }
            }
            fun half(ring: List<FloatArray>, axis: Int): Float =
                (ring.maxOf { it[axis] } - ring.minOf { it[axis] }) / 2f
            val belowY = below.sumOf { it[1].toDouble() }.toFloat() / below.size
            val aboveY = above.sumOf { it[1].toDouble() }.toFloat() / above.size
            val t = if (aboveY - belowY > 1e-6f) ((y - belowY) / (aboveY - belowY)).coerceIn(0f, 1f) else 0f
            val halfX = half(below, 0) + (half(above, 0) - half(below, 0)) * t
            val halfZ = half(below, 2) + (half(above, 2) - half(below, 2)) * t
            val centreX = (below.maxOf { it[0] } + below.minOf { it[0] }) / 2f

            var bodyZ = 0f
            var bodyX = -Float.MAX_VALUE
            var vertex = 0
            while (vertex * 3 + 2 < bodyPositions.size) {
                val x = bodyPositions[vertex * 3]
                val vertexY = bodyPositions[vertex * 3 + 1]
                val z = bodyPositions[vertex * 3 + 2]
                if (x * sign > 0.02f && abs(x) < 0.16f && vertexY in 0.80f..0.88f) {
                    bodyZ = maxOf(bodyZ, abs(z))
                    bodyX = maxOf(bodyX, x * sign)
                }
                vertex++
            }
            val clearanceZ = halfZ - bodyZ
            val clearanceX = (centreX + sign * halfX) * sign - bodyX
            println(
                "trouser $side at y=$y: halfX=$halfX halfZ=$halfZ bodyX=$bodyX bodyZ=$bodyZ " +
                    "clearanceX=$clearanceX clearanceZ=$clearanceZ"
            )
            assertTrue("the $side trouser front/back must clear the glute by 20 mm, got $clearanceZ", clearanceZ >= 0.020f)
            assertTrue("the $side trouser outer thigh must clear the skin by 15 mm, got $clearanceX", clearanceX >= 0.015f)
        }
    }

    @Test
    fun theTunicSidesSitOutsideTheChest() {
        val appearance = GlbDoc(bytes(preset.appearanceAssetPath))
        val robe = appearance.mesh("Apparel_ShaolinRobe")
        val ranges = robe.getJSONObject("extras").getJSONObject("parts")
        val primitive = robe.getJSONArray("primitives").getJSONObject(0)
        val positions = appearance.floats(
            primitive.getJSONObject("attributes").getInt("POSITION")
        )
        val body = GlbDoc(bytes(preset.bodyAssetPath))
        val bodyPrim = body.primitive(0)
        val bodyAttributes = bodyPrim.getJSONObject("attributes")
        val bodyPositions = body.floats(bodyAttributes.getInt("POSITION"))
        // The chest envelope is the torso, not the arm that hangs beside it: at chest height the
        // upper arm reaches the same |x| a barrel-shaped tunic was built to, which is exactly how
        // that shape got a passing grade. Read the dominant joint and keep only the torso.
        val joints = body.bytes(bodyAttributes.getInt("JOINTS_0"))
        val weights = body.floats(bodyAttributes.getInt("WEIGHTS_0"))
        val names = jointNames(rig())
        val torso = listOf("Hips", "Spine", "Chest", "Neck", "LeftShoulder", "RightShoulder",
            "LeftScapula", "RightScapula").map { names.indexOf(it) }.toSet()
        fun torsoVertex(vertex: Int): Boolean {
            var best = -1
            var bestWeight = 0f
            for (slot in 0 until 4) {
                val weight = weights[vertex * 4 + slot]
                if (weight > bestWeight) {
                    bestWeight = weight
                    best = joints[vertex * 4 + slot].toInt() and 0xFF
                }
            }
            return best in torso
        }

        val range = ranges.getJSONArray("Tunic")
        val start = range.getInt(0)
        val count = range.getInt(1)
        for ((low, high) in listOf(1.20f to 1.30f, 1.35f to 1.45f)) {
            var tunic = 0f
            for (vertex in start until start + count) {
                val at = vertex * 3
                if (positions[at + 1] in low..high) tunic = maxOf(tunic, abs(positions[at]))
            }
            var skin = 0f
            var vertex = 0
            while (vertex * 3 + 2 < bodyPositions.size) {
                val at = vertex * 3
                if (bodyPositions[at + 1] in low..high && torsoVertex(vertex)) {
                    skin = maxOf(skin, abs(bodyPositions[at]))
                }
                vertex++
            }
            println("tunic chest y=$low..$high: tunic=$tunic torso=$skin clearance=${tunic - skin}")
            // The old profile sampled only |x| < 0.165, so the tunic was built at 0.19 m while the
            // pectorals reached 0.23 m: the body occluded the cloth and the chest read as bare.
            assertTrue(
                "the tunic must enclose the torso at y=$low..$high, got tunic=$tunic torso=$skin",
                tunic >= skin + 0.015f
            )
        }
    }

    @Test
    fun theShoulderWeightsRampInsteadOfStepping() {
        val doc = GlbDoc(bytes(preset.bodyAssetPath))
        val primitive = doc.primitive(0)
        val attributes = primitive.getJSONObject("attributes")
        val positions = doc.floats(attributes.getInt("POSITION"))
        val joints = doc.bytes(attributes.getInt("JOINTS_0"))
        val weights = doc.floats(attributes.getInt("WEIGHTS_0"))
        val indices = doc.ints(primitive.getInt("indices"))
        val names = jointNames(rig())
        val count = positions.size / 3
        val rows = Array(count) { FloatArray(names.size) }
        for (vertex in 0 until count) {
            for (slot in 0 until 4) {
                rows[vertex][joints[vertex * 4 + slot].toInt() and 0xFF] += weights[vertex * 4 + slot]
            }
        }
        val shoulder = listOf("Chest", "LeftShoulder", "RightShoulder", "LeftScapula", "RightScapula",
            "LeftArm", "RightArm").map { names.indexOf(it) }.filter { it >= 0 }
        fun inRegion(vertex: Int): Boolean =
            positions[vertex * 3 + 1] > 1.15f && abs(positions[vertex * 3]) > 0.05f
        var maxStep = 0f
        var edges = 0
        var triangle = 0
        while (triangle + 2 < indices.size) {
            val a = indices[triangle]
            val b = indices[triangle + 1]
            val c = indices[triangle + 2]
            for (edge in listOf(a to b, b to c, c to a)) {
                if (!inRegion(edge.first) || !inRegion(edge.second)) continue
                var step = 0f
                for (column in shoulder) step += abs(rows[edge.first][column] - rows[edge.second][column])
                maxStep = maxOf(maxStep, step)
                edges++
            }
            triangle += 3
        }
        println("shoulder weight L1 step=$maxStep over $edges edges")
        assertTrue("the shoulder weight field must not step by $maxStep across one edge", maxStep < 0.75f)
    }

    // ---- helpers -------------------------------------------------------------------------------

    private class EdgeCensus(val total: Int, val boundary: Int, val nonManifold: Int)

    /** Canonical id per vertex, keyed on the exact position: split chart corners collapse again. */
    private fun weld(positions: FloatArray): IntArray {
        val ids = HashMap<Long, Int>(positions.size / 3)
        val out = IntArray(positions.size / 3)
        val buffer = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
        for (vertex in out.indices) {
            buffer.clear()
            buffer.putFloat(positions[vertex * 3])
            buffer.putFloat(positions[vertex * 3 + 1])
            buffer.putFloat(positions[vertex * 3 + 2])
            buffer.putFloat(0f)
            buffer.flip()
            val key = buffer.getLong(0) * 1_000_003L xor buffer.getLong(8)
            out[vertex] = ids.getOrPut(key) { ids.size }
        }
        return out
    }

    private fun edgeCensus(indices: IntArray, weld: IntArray): EdgeCensus {
        val counts = HashMap<Long, Int>(indices.size)
        var triangle = 0
        while (triangle + 2 < indices.size) {
            val a = weld[indices[triangle]]
            val b = weld[indices[triangle + 1]]
            val c = weld[indices[triangle + 2]]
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

    /** One digest over every triangle as welded ids, rotated to its smallest id and sorted. */
    private fun surfaceDigest(primitive: org.json.JSONObject, doc: GlbDoc): String {
        val positions = doc.floats(primitive.getJSONObject("attributes").getInt("POSITION"))
        val indices = doc.ints(primitive.getInt("indices"))
        val weld = weld(positions)
        val triangles = LongArray(indices.size / 3)
        var triangle = 0
        while (triangle + 2 < indices.size) {
            val a = weld[indices[triangle]]
            val b = weld[indices[triangle + 1]]
            val c = weld[indices[triangle + 2]]
            val (x, y, z) = when {
                a <= b && a <= c -> Triple(a, b, c)
                b <= a && b <= c -> Triple(b, c, a)
                else -> Triple(c, a, b)
            }
            // The surface is the same whether a triangle runs clockwise or counter-clockwise; the
            // winding gate reads the normals, this one only asks whether the two bodies agree on the
            // triangles they carry.
            val forward = (x.toLong() shl 42) or (y.toLong() shl 21) or z.toLong()
            val reversed = (x.toLong() shl 42) or (z.toLong() shl 21) or y.toLong()
            triangles[triangle / 3] = minOf(forward, reversed)
            triangle += 3
        }
        triangles.sort()
        val buffer = ByteBuffer.allocate(triangles.size * 8).order(ByteOrder.LITTLE_ENDIAN)
        for (value in triangles) buffer.putLong(value)
        return java.security.MessageDigest.getInstance("SHA-256").digest(buffer.array())
            .joinToString("") { "%02x".format(it) }.take(16)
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
        /** Every loft in the generator emits a 32-vertex ring. */
        const val RING = 32
    }
}
