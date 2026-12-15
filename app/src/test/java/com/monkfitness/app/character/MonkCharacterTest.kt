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
        assertEquals("the monk's joint count", preset.jointCount, names.size)
        assertEquals("the shared rig is untouched and in order", athletic.take(CharacterPreset.BASE_JOINTS), names.take(CharacterPreset.BASE_JOINTS))
        assertEquals(
            "the twist helpers follow the shared rig",
            BoneMap.TWIST_BONES,
            names.subList(CharacterPreset.BASE_JOINTS, CharacterPreset.BASE_JOINTS + preset.twistBones)
        )
        val clothStart = CharacterPreset.BASE_JOINTS + preset.twistBones
        assertEquals(
            "the cloth bones are the ones the chains name",
            listOf("Sash_L1", "Sash_L2", "Sash_L3", "Sash_R1", "Sash_R2", "Sash_R3",
                   "Hem_F1", "Hem_F2", "Hem_B1", "Hem_B2"),
            names.subList(clothStart, clothStart + 10)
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
        assertEquals("the floor declares the body's own morph count", Morphology.TARGETS, targets.length())
        for (index in 0 until targets.length()) {
            val delta = doc.floats(targets.getJSONObject(index).getInt("POSITION"))
            assertTrue("morph $index leaves the floor alone", delta.all { it == 0f })
        }
    }

    @Test
    fun theSashCinchesTheWaistAndTheSkirtHangsOutsideTheTrousers() {
        // The robe is cut from the body, so what has to hold is that the panel sewn on at the waist
        // covers the trousers' own section: a skirt narrower than the trousers shows cloth through
        // cloth, which is how the barrel's successors first failed.
        val robe = robe()
        val sash = robe.points("Sash_Band")
        val skirt = robe.points("Tunic").filter { it[1] < 0.955f }
        val trousers = robe.points("Trousers")

        val sashBottom = sash.minOf { it[1] }
        val sashTop = sash.maxOf { it[1] }
        val trouserTop = trousers.maxOf { it[1] }
        val skirtHem = skirt.minOf { it[1] }
        println("waist: sash $sashBottom..$sashTop trouserTop=$trouserTop skirtHem=$skirtHem")

        assertTrue(
            "the trouser waist must reach into the sash band: top $trouserTop, band $sashBottom..$sashTop",
            trouserTop in (sashBottom + 0.02f)..sashTop
        )
        assertTrue("the skirt must hang below the sash to mid-thigh, got $skirtHem", skirtHem in 0.66f..0.74f)

        val skirtEnvelope = Envelope(skirt)
        var outside = 0
        var worst = 0f
        for (point in trousers) {
            if (point[1] < skirtHem + 0.01f) continue
            val angle = kotlin.math.atan2(point[0], point[2] - 0.01f)
            val reach = skirtEnvelope.at(angle, point[1])
            if (reach == 0f) continue
            val radius = kotlin.math.hypot(point[0], point[2] - 0.01f)
            if (radius > reach) {
                outside++
                worst = maxOf(worst, radius - reach)
            }
        }
        assertEquals("trouser vertices outside the skirt by up to ${worst * 1000} mm", 0, outside)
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
    fun noGarmentFaceIsWoundAgainstItsNeighbours() {
        // A face wound against the face beside it is the one that draws its back side: culled, it is
        // a hole. Two neighbours traverse a shared edge in opposite directions, so the signed sum of
        // the directions over an interior edge is zero; a magnitude of two is a flipped face.
        val robe = robe()
        val indices = robe.indices
        val sums = HashMap<Long, Int>()
        var triangle = 0
        while (triangle + 2 < indices.size) {
            val a = indices[triangle]
            val b = indices[triangle + 1]
            val c = indices[triangle + 2]
            for ((x, y) in listOf(a to b, b to c, c to a)) {
                val key = (minOf(x, y).toLong() shl 32) or maxOf(x, y).toLong()
                sums[key] = (sums[key] ?: 0) + if (x < y) 1 else -1
            }
            triangle += 3
        }
        val conflicts = sums.count { abs(it.value) > 1 }
        println("garment winding: ${sums.size} edges, $conflicts face(s) wound against a neighbour")
        assertEquals("a garment face is wound against the face beside it", 0, conflicts)
        assertTrue("the gate must have walked the robe", sums.size > 20_000)
    }

    @Test
    fun everyPanelOfTheWardrobeReadsAsLitCloth() {
        // COLOR_0 is linear. A wardrobe authored in that space and read as if it were sRGB turns the
        // trousers, wraps and belt black, and the figure loses its silhouette under one key light:
        // this gate is the albedo that reaches the material, stated in the space the eye sees.
        val doc = GlbDoc(bytes(preset.appearanceAssetPath))
        val robe = doc.mesh("Apparel_ShaolinRobe")
        val ranges = robe.getJSONObject("extras").getJSONObject("parts")
        val primitive = robe.getJSONArray("primitives").getJSONObject(0)
        val attributes = primitive.getJSONObject("attributes")
        assertTrue("the garment must carry its baked colour", attributes.has("COLOR_0"))
        val colours = doc.bytes(attributes.getInt("COLOR_0"))
        fun displayed(channel: Float): Float = if (channel <= 0.0031308f) {
            channel * 12.92f
        } else {
            1.055f * Math.pow(channel.toDouble(), 1.0 / 2.4).toFloat() - 0.055f
        }
        fun mean(name: String): FloatArray {
            val range = ranges.getJSONArray(name)
            val start = range.getInt(0)
            val count = range.getInt(1)
            val mean = FloatArray(4)
            for (vertex in start until start + count) {
                for (channel in 0 until 4) {
                    mean[channel] += displayed((colours[vertex * 4 + channel].toInt() and 0xFF) / 255f)
                }
            }
            for (channel in 0 until 4) mean[channel] /= count
            return mean
        }
        fun luminance(rgb: FloatArray) = 0.2126f * rgb[0] + 0.7152f * rgb[1] + 0.0722f * rgb[2]
        val tunic = mean("Tunic")
        val trousers = mean("Trousers")
        val sash = mean("Sash_Band")
        val wraps = mean("ShinWrap_L")
        println("garment albedo (sRGB) tunic=${tunic.toList()} trousers=${trousers.toList()} " +
            "sash=${sash.toList()} wraps=${wraps.toList()}")
        for ((name, part) in listOf("tunic" to tunic, "trousers" to trousers, "sash" to sash,
                "wraps" to wraps, "collar" to mean("Collar_L"), "shoe" to mean("Shoe_L"))) {
            assertTrue("$name reads as black at ${part.toList()}", luminance(part) > 0.12f)
        }
        assertTrue("the tunic must stay warm cloth: ${tunic.toList()}", tunic[0] > tunic[2] + 0.05f)
        assertTrue("the tunic must be mid-tone, not a highlight: ${tunic[0]}",
            tunic[0] in 0.28f..0.46f)
        assertTrue("the sash must read darker than the robe it cinches: " +
            "${luminance(sash)} vs ${luminance(tunic)}", luminance(sash) < luminance(tunic) - 0.08f)
        assertTrue("the shin wraps must read lighter than the trousers: " +
            "${luminance(wraps)} vs ${luminance(trousers)}",
            luminance(wraps) > luminance(trousers) + 0.12f)
        assertEquals("the wardrobe is one cloth, one draw", 1, robe.getJSONArray("primitives").length())
    }

    @Test
    fun theRobeHasThreeQuarterSleevesSkinnedToTheArms() {
        // The defect this replaces was a sleeveless barrel: the shoulders were bare and the cloth
        // stopped at the armpit. A sleeve has to hang past the elbow and be driven by the arm bones,
        // or it is a shoulder pad.
        val robe = robe()
        val tunic = robe.points("Tunic")
        val sleeve = tunic.filter { abs(it[0]) > 0.155f && it[1] < 1.14f }
        println("sleeve vertices below the elbow: ${sleeve.size}, lowest y=${sleeve.minOfOrNull { it[1] }}")
        assertTrue("the sleeve must extend past the elbow (1.157 m)", sleeve.minOf { it[1] } < 1.09f)
        assertTrue("a sleeve needs real cloth on it", sleeve.size > 300)

        val names = jointNames(rig()).toList()
        val joints = robe.joints
        val weights = robe.weights
        var armDriven = 0
        var chestDriven = 0
        for (vertex in robe.slice("Tunic")) {
            val y = robe.positions[vertex * 3 + 1]
            val x = abs(robe.positions[vertex * 3])
            if (y !in 1.10f..1.20f || x < 0.17f) continue
            var best = -1
            var bestWeight = 0f
            for (slot in 0 until 4) {
                if (weights[vertex * 4 + slot] > bestWeight) {
                    bestWeight = weights[vertex * 4 + slot]
                    best = joints[vertex * 4 + slot].toInt() and 0xFF
                }
            }
            val bone = names.getOrNull(best) ?: continue
            if (bone.endsWith("ForeArm") || bone.endsWith("Arm")) armDriven++
            if (bone == "Chest") chestDriven++
        }
        println("sleeve weights: arm=$armDriven chest=$chestDriven")
        assertTrue("the cuff must ride the forearm, not the chest ($armDriven vs $chestDriven)",
            armDriven > chestDriven)
    }

    @Test
    fun theCollarBandsCrossTheChest() {
        // A cross-collar closes the chest with two bands that meet high at the neck and cross over
        // the sternum; a single ring at the throat would leave the chest to the V cut.
        val robe = robe()
        val left = robe.points("Collar_L")
        val right = robe.points("Collar_R")
        for ((name, band) in listOf("left" to left, "right" to right)) {
            assertEquals("the $name band must start at the neck", true, band.maxOf { it[1] } > 1.42f)
            assertEquals("the $name band must reach the waist", true, band.minOf { it[1] } < 1.12f)
            assertTrue("the $name band must be a real band", band.size > 60)
        }
        assertTrue("the left band must cross the midline", left.minOf { it[0] } < -0.02f)
        assertTrue("the right band must cross the midline", right.maxOf { it[0] } > 0.02f)
        println("collar: left y=${left.minOf { it[1] }}..${left.maxOf { it[1] }}, " +
            "right y=${right.minOf { it[1] }}..${right.maxOf { it[1] }}")
    }

    @Test
    fun theSkirtHangsInFoldsAndFlaresBelowTheSash() {
        // The barrel test. A swept tube has one radius per height; cloth that hangs has a radius that
        // varies around the circumference and grows towards the hem.
        val robe = robe()
        val tunic = robe.points("Tunic")
        fun radiiIn(low: Float, high: Float): List<Float> = tunic
            .filter { it[1] in low..high }
            .map { kotlin.math.hypot(it[0], it[2] - 0.01f) }
        val waist = radiiIn(0.94f, 0.96f)
        val skirt = radiiIn(0.78f, 0.82f)
        val hem = radiiIn(0.70f, 0.72f)
        val spread = skirt.max() - skirt.min()
        println("skirt: waist r~${waist.average()} skirt r~${skirt.average()} spread=${spread * 1000} mm " +
            "hem r~${hem.average()}")
        assertTrue("the skirt must vary around the body, got ${spread * 1000} mm", spread > 0.008f)
        assertTrue("the skirt must flare below the waist",
            skirt.average() > waist.average() + 0.020)
        assertTrue("the skirt must keep flaring to the hem", hem.average() > skirt.average() + 0.010)
    }

    @Test
    fun theRobeCoversTheChestHipsAndThighs() {
        // Skin through cloth is the failure a barrel fit hides: the cloth is a separate surface, and
        // the only honest gate is every skin vertex's own radius against the panel that covers it.
        val robe = robe()
        val tunic = Envelope(robe.points("Tunic"))
        val trousers = Envelope(robe.points("Trousers"))
        val body = GlbDoc(bytes(preset.bodyAssetPath))
        val primitive = body.primitive(0)
        val attributes = primitive.getJSONObject("attributes")
        val positions = body.floats(attributes.getInt("POSITION"))
        val joints = body.bytes(attributes.getInt("JOINTS_0"))
        val weights = body.floats(attributes.getInt("WEIGHTS_0"))
        val names = jointNames(rig())
        val torso = listOf("Hips", "Spine", "Chest", "Neck", "LeftShoulder", "RightShoulder",
            "LeftScapula", "RightScapula").map { names.indexOf(it) }.toSet()
        val legs = listOf("LeftUpLeg", "RightUpLeg", "LeftLeg", "RightLeg").map { names.indexOf(it) }.toSet()

        fun dominant(vertex: Int): Int {
            var best = -1
            var bestWeight = 0f
            for (slot in 0 until 4) {
                val weight = weights[vertex * 4 + slot]
                if (weight > bestWeight) {
                    bestWeight = weight
                    best = joints[vertex * 4 + slot].toInt() and 0xFF
                }
            }
            return best
        }

        var exposed = 0
        var checked = 0
        var worst = 0f
        val count = positions.size / 3
        for (vertex in 0 until count) {
            val y = positions[vertex * 3 + 1]
            val bone = dominant(vertex)
            val envelope = when {
                bone in torso && y in 1.16f..1.42f -> tunic
                bone in torso && y in 0.74f..0.92f -> tunic
                bone in legs && y in 0.48f..0.88f -> trousers
                else -> null
            } ?: continue
            val x = positions[vertex * 3]
            val z = positions[vertex * 3 + 2]
            val radius = kotlin.math.hypot(x, z - 0.01f)
            val reach = envelope.at(kotlin.math.atan2(x, z - 0.01f), y)
            if (reach == 0f) continue
            checked++
            if (radius > reach) {
                exposed++
                worst = maxOf(worst, radius - reach)
            }
        }
        println("coverage: $checked skin vertices checked, $exposed outside by up to ${worst * 1000} mm")
        assertTrue("the gate must have measured real skin", checked > 800)
        assertEquals("skin outside the cloth by up to ${worst * 1000} mm", 0, exposed)
    }

    @Test
    fun theTrousersClearTheHipsAndThighs() {
        val robe = robe()
        val envelope = Envelope(robe.points("Trousers"))
        val body = GlbDoc(bytes(preset.bodyAssetPath))
        val primitive = body.primitive(0)
        val attributes = primitive.getJSONObject("attributes")
        val positions = body.floats(attributes.getInt("POSITION"))
        val joints = body.bytes(attributes.getInt("JOINTS_0"))
        val weights = body.floats(attributes.getInt("WEIGHTS_0"))
        val names = jointNames(rig())
        val legs = listOf("LeftUpLeg", "RightUpLeg", "LeftLeg", "RightLeg").map { names.indexOf(it) }.toSet()
        var checked = 0
        var outside = 0
        var worst = 0f
        for (vertex in 0 until positions.size / 3) {
            val y = positions[vertex * 3 + 1]
            if (y !in 0.52f..0.88f) continue
            var best = -1
            var bestWeight = 0f
            for (slot in 0 until 4) {
                if (weights[vertex * 4 + slot] > bestWeight) {
                    bestWeight = weights[vertex * 4 + slot]
                    best = joints[vertex * 4 + slot].toInt() and 0xFF
                }
            }
            if (best !in legs) continue
            val x = positions[vertex * 3]
            val z = positions[vertex * 3 + 2]
            val reach = envelope.at(kotlin.math.atan2(x, z - 0.01f), y)
            if (reach == 0f) continue
            checked++
            val radius = kotlin.math.hypot(x, z - 0.01f)
            if (radius > reach) {
                outside++
                worst = maxOf(worst, radius - reach)
            }
        }
        println("trouser clearance: $checked leg vertices, $outside outside by up to ${worst * 1000} mm")
        assertTrue("the gate must have measured the legs", checked > 400)
        assertEquals("leg skin outside the trousers", 0, outside)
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
        // Strict smooth-ramp ceiling. The `lat tear` fix gates humerus-bleed removal to the
        // anatomically-fixed posterior ribcage and restores the smooth limb weights everywhere
        // outboard of the axilla, so no torso/arm boundary cliff is acceptable. No re-baselining.
        assertTrue("the shoulder weight field must not step by $maxStep across one edge", maxStep < 0.75f)
    }

    // ---- helpers -------------------------------------------------------------------------------

    private inner class Robe {
        val doc = GlbDoc(bytes(preset.appearanceAssetPath))
        private val mesh = doc.mesh("Apparel_ShaolinRobe")
        private val primitive = mesh.getJSONArray("primitives").getJSONObject(0)
        private val attributes = primitive.getJSONObject("attributes")
        private val parts = mesh.getJSONObject("extras").getJSONObject("parts")
        val positions = doc.floats(attributes.getInt("POSITION"))
        val normals = doc.floats(attributes.getInt("NORMAL"))
        val indices = doc.ints(primitive.getInt("indices"))
        val joints = doc.bytes(attributes.getInt("JOINTS_0"))
        val weights = doc.floats(attributes.getInt("WEIGHTS_0"))

        fun slice(name: String): IntRange {
            val range = parts.getJSONArray(name)
            val start = range.getInt(0)
            return start until start + range.getInt(1)
        }

        fun points(name: String): List<FloatArray> = slice(name).map { vertex ->
            val at = vertex * 3
            floatArrayOf(positions[at], positions[at + 1], positions[at + 2])
        }
    }

    private fun robe() = Robe()

    /** Widest radius per (angle, height) cell: the honest way to compare two surfaces around an axis. */
    private class Envelope(points: List<FloatArray>, angleStep: Float = 0.10f, yStep: Float = 0.02f) {
        private val angleStep = angleStep
        private val yStep = yStep
        private val bins = HashMap<Long, Float>()

        private fun key(angleIndex: Int, yIndex: Int): Long =
            (yIndex + 500L) * 100_000L + (angleIndex + 5_000L)

        init {
            for (point in points) {
                val angle = kotlin.math.atan2(point[0], point[2] - 0.01f)
                val angleIndex = kotlin.math.floor(angle / angleStep).toInt()
                val yIndex = kotlin.math.floor(point[1] / yStep).toInt()
                val radius = kotlin.math.hypot(point[0], point[2] - 0.01f)
                val k = key(angleIndex, yIndex)
                bins[k] = maxOf(bins[k] ?: 0f, radius)
            }
        }

        fun at(angle: Float, y: Float): Float {
            val angleIndex = kotlin.math.floor(angle / angleStep).toInt()
            val yIndex = kotlin.math.floor(y / yStep).toInt()
            var best = 0f
            for (dy in -1..1) for (da in -1..1) {
                best = maxOf(best, bins[key(angleIndex + da, yIndex + dy)] ?: 0f)
            }
            return best
        }
    }

    /** Signed offset from the nearest skin triangle, on a 5 cm grid. */
    private class TriangleGrid(points: FloatArray, indices: IntArray, cell: Float = 0.05f) {
        private val points = points
        private val indices = indices
        private val cell = cell
        private val buckets = HashMap<Long, MutableList<Int>>()

        init {
            var triangle = 0
            while (triangle + 2 < indices.size) {
                val cx = (points[indices[triangle] * 3] + points[indices[triangle + 1] * 3] +
                    points[indices[triangle + 2] * 3]) / 3f
                val cy = (points[indices[triangle] * 3 + 1] + points[indices[triangle + 1] * 3 + 1] +
                    points[indices[triangle + 2] * 3 + 1]) / 3f
                val cz = (points[indices[triangle] * 3 + 2] + points[indices[triangle + 1] * 3 + 2] +
                    points[indices[triangle + 2] * 3 + 2]) / 3f
                buckets.getOrPut(key(bucket(cx), bucket(cy), bucket(cz))) { ArrayList() }.add(triangle)
                triangle += 3
            }
        }

        private fun key(x: Int, y: Int, z: Int): Long =
            ((x + 512L) shl 42) or ((y + 512L) shl 21) or (z + 512L)

        private fun bucket(value: Float): Int = kotlin.math.floor(value / cell).toInt()

        class Hit(val indices: IntArray, val offset: Float)

        fun closest(x: Float, y: Float, z: Float): Hit? {
            var best = Float.MAX_VALUE
            var bestTriangle = -1
            var px = 0f; var py = 0f; var pz = 0f
            for (dx in -2..2) for (dy in -2..2) for (dz in -2..2) {
                for (triangle in buckets[key(bucket(x) + dx, bucket(y) + dy, bucket(z) + dz)] ?: continue) {
                    val ax = points[indices[triangle] * 3]; val ay = points[indices[triangle] * 3 + 1]
                    val az = points[indices[triangle] * 3 + 2]
                    val bx = points[indices[triangle + 1] * 3]; val by = points[indices[triangle + 1] * 3 + 1]
                    val bz = points[indices[triangle + 1] * 3 + 2]
                    val cx = points[indices[triangle + 2] * 3]; val cy = points[indices[triangle + 2] * 3 + 1]
                    val cz = points[indices[triangle + 2] * 3 + 2]
                    val closest = closestOnTriangle(x, y, z, ax, ay, az, bx, by, bz, cx, cy, cz)
                    val d = (closest[0] - x) * (closest[0] - x) + (closest[1] - y) * (closest[1] - y) +
                        (closest[2] - z) * (closest[2] - z)
                    if (d < best) {
                        best = d
                        bestTriangle = triangle
                        px = closest[0]; py = closest[1]; pz = closest[2]
                    }
                }
            }
            if (bestTriangle < 0) return null
            val ax = points[indices[bestTriangle] * 3]; val ay = points[indices[bestTriangle] * 3 + 1]
            val az = points[indices[bestTriangle] * 3 + 2]
            val bx = points[indices[bestTriangle + 1] * 3]; val by = points[indices[bestTriangle + 1] * 3 + 1]
            val bz = points[indices[bestTriangle + 1] * 3 + 2]
            val cx = points[indices[bestTriangle + 2] * 3]; val cy = points[indices[bestTriangle + 2] * 3 + 1]
            val cz = points[indices[bestTriangle + 2] * 3 + 2]
            val nX = (by - ay) * (cz - az) - (bz - az) * (cy - ay)
            val nY = (bz - az) * (cx - ax) - (bx - ax) * (cz - az)
            val nZ = (bx - ax) * (cy - ay) - (by - ay) * (cx - ax)
            val length = kotlin.math.sqrt(nX * nX + nY * nY + nZ * nZ)
            if (length < 1e-12f) return null
            val offset = ((x - px) * nX + (y - py) * nY + (z - pz) * nZ) / length
            return Hit(intArrayOf(indices[bestTriangle], indices[bestTriangle + 1],
                indices[bestTriangle + 2]), offset)
        }

        /** Ericson, Real-Time Collision Detection: the closest point of a triangle to a point. */
        private fun closestOnTriangle(
            px: Float, py: Float, pz: Float,
            ax: Float, ay: Float, az: Float,
            bx: Float, by: Float, bz: Float,
            cx: Float, cy: Float, cz: Float
        ): FloatArray {
            val abx = bx - ax; val aby = by - ay; val abz = bz - az
            val acx = cx - ax; val acy = cy - ay; val acz = cz - az
            val apx = px - ax; val apy = py - ay; val apz = pz - az
            val d1 = abx * apx + aby * apy + abz * apz
            val d2 = acx * apx + acy * apy + acz * apz
            if (d1 <= 0f && d2 <= 0f) return floatArrayOf(ax, ay, az)
            val bpx = px - bx; val bpy = py - by; val bpz = pz - bz
            val d3 = abx * bpx + aby * bpy + abz * bpz
            val d4 = acx * bpx + acy * bpy + acz * bpz
            if (d3 >= 0f && d4 <= d3) return floatArrayOf(bx, by, bz)
            val vc = d1 * d4 - d3 * d2
            if (vc <= 0f && d1 >= 0f && d3 <= 0f) {
                val v = d1 / (d1 - d3)
                return floatArrayOf(ax + abx * v, ay + aby * v, az + abz * v)
            }
            val cpx = px - cx; val cpy = py - cy; val cpz = pz - cz
            val d5 = abx * cpx + aby * cpy + abz * cpz
            val d6 = acx * cpx + acy * cpy + acz * cpz
            if (d6 >= 0f && d5 <= d6) return floatArrayOf(cx, cy, cz)
            val vb = d5 * d2 - d1 * d6
            if (vb <= 0f && d2 >= 0f && d6 <= 0f) {
                val w = d2 / (d2 - d6)
                return floatArrayOf(ax + acx * w, ay + acy * w, az + acz * w)
            }
            val va = d3 * d6 - d5 * d4
            if (va <= 0f && (d4 - d3) >= 0f && (d5 - d6) >= 0f) {
                val w = (d4 - d3) / ((d4 - d3) + (d5 - d6))
                return floatArrayOf(bx + (cx - bx) * w, by + (cy - by) * w, bz + (cz - bz) * w)
            }
            val denominator = 1f / (va + vb + vc)
            val v = vb * denominator
            val w = vc * denominator
            return floatArrayOf(ax + abx * v + acx * w, ay + aby * v + acy * w, az + abz * v + acz * w)
        }
    }

    /** Nearest body vertex by position, on a 3 cm grid. */
    private class NearestGrid(points: FloatArray, cell: Float = 0.03f) {
        private val cell = cell
        private val points = points
        private val buckets = HashMap<Long, MutableList<Int>>()

        private fun key(x: Int, y: Int, z: Int): Long =
            ((x + 512L) shl 42) or ((y + 512L) shl 21) or (z + 512L)

        init {
            for (index in 0 until points.size / 3) {
                val k = key(bucket(points[index * 3]), bucket(points[index * 3 + 1]),
                    bucket(points[index * 3 + 2]))
                buckets.getOrPut(k) { ArrayList() }.add(index)
            }
        }

        private fun bucket(value: Float): Int = kotlin.math.floor(value / cell).toInt()

        fun distance(x: Float, y: Float, z: Float): Float {
            val index = nearest(x, y, z)
            val dx = points[index * 3] - x
            val dy = points[index * 3 + 1] - y
            val dz = points[index * 3 + 2] - z
            return kotlin.math.sqrt(dx * dx + dy * dy + dz * dz)
        }

        fun nearest(x: Float, y: Float, z: Float): Int {
            var best = 0
            var bestDistance = Float.MAX_VALUE
            for (radius in 0..3) {
                var found = false
                for (dx in -radius..radius) for (dy in -radius..radius) for (dz in -radius..radius) {
                    if (maxOf(abs(dx), abs(dy), abs(dz)) != radius) continue
                    val list = buckets[key(bucket(x) + dx, bucket(y) + dy, bucket(z) + dz)] ?: continue
                    found = true
                    for (index in list) {
                        val d = (points[index * 3] - x) * (points[index * 3] - x) +
                            (points[index * 3 + 1] - y) * (points[index * 3 + 1] - y) +
                            (points[index * 3 + 2] - z) * (points[index * 3 + 2] - z)
                        if (d < bestDistance) {
                            bestDistance = d
                            best = index
                        }
                    }
                }
                if (found && radius >= 1) break
            }
            return best
        }
    }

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
        fun jointNames(): List<String> {
            val skin = json.getJSONArray("skins").getJSONObject(0)
            val joints = skin.getJSONArray("joints")
            val nodes = json.getJSONArray("nodes")
            return (0 until joints.length()).map {
                nodes.getJSONObject(joints.getInt(it)).getString("name")
            }
        }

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
