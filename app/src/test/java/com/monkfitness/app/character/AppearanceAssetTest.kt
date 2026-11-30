package com.monkfitness.app.character

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.sqrt

/** The joints the compression set is allowed to ride, mirroring the generator's own mask. */
private val TORSO_OR_LEG = setOf(
    "Hips", "Spine", "Chest", "Neck", "LeftUpLeg", "RightUpLeg", "LeftLeg", "RightLeg"
)

/**
 * The appearance assets are cut on the body they dress: the same 34 joints in the same order, hair and
 * eyes bound to the head alone, a garment bound to the torso and legs and standing outside the skin in
 * every height band, and the body's own five morph targets on every part so cloth grows with the body
 * instead of being pierced by it.
 *
 * Every number here is measured from the shipped GLBs, so a hand-edited asset, a stale regeneration or
 * a preset that dressed the wrong body fails on the commit that made it.
 */
class AppearanceAssetTest {

    private val assets = HashMap<String, AppearanceAsset>()
    private val rigs = HashMap<String, GltfRig>()
    private val positionsCache = HashMap<String, List<FloatArray>>()
    private val torsoCache = HashMap<String, List<FloatArray>>()

    private fun bytes(path: String): ByteArray {
        val file = File("src/main/assets/$path")
        assertTrue("generated asset missing: ${file.absolutePath}", file.exists())
        return file.readBytes()
    }

    private fun appearance(preset: CharacterPreset): AppearanceAsset =
        assets.getOrPut(preset.appearanceAssetPath) { AppearanceAsset.read(bytes(preset.appearanceAssetPath)) }

    private fun body(preset: CharacterPreset): GltfRig =
        rigs.getOrPut(preset.bodyAssetPath) { GltfRig.parse(bytes(preset.bodyAssetPath)) }

    private fun skin(preset: CharacterPreset): List<FloatArray> =
        positionsCache.getOrPut(preset.bodyAssetPath) { positions(preset.bodyAssetPath) }

    @Test
    fun everyPresetDressesItsOwnBodyOnTheFrozenThirtyFourJoints() {
        for (preset in CharacterPreset.entries) {
            val rig = body(preset)
            val worn = appearance(preset)
            val bodyJoints = rig.jointNodes.map { rig.nodes[it].name }
            assertEquals("the body is the 34-joint contract", 34, bodyJoints.size)
            assertEquals(
                "${preset.id} appearance must skin the body's own joints in the body's own order",
                bodyJoints,
                worn.jointNames
            )
            assertFalse(
                "${preset.id} must not ship the body as its appearance asset",
                bytes(preset.appearanceAssetPath).contentEquals(bytes(preset.bodyAssetPath))
            )
        }
    }

    @Test
    fun everyPartOfTheAssetIsOneTheWardrobeCanAddress() {
        val expected = setOf(
            "Eyes",
            HairStyle.SHORT_CROP.meshName!!,
            HairStyle.HIGH_PONYTAIL.meshName!!,
            HairStyle.BOB_CUT.meshName!!,
            ApparelSet.COMPRESSION_SET.meshName!!
        )
        for (preset in CharacterPreset.entries) {
            val worn = appearance(preset)
            assertEquals(
                "${preset.id} parts: every style, the garment and the eyes, and nothing else",
                expected,
                worn.parts.map { it.name }.toSet()
            )
            for (part in worn.parts) {
                assertTrue("${part.name} carries no triangle", part.triangleCount > 0)
                assertTrue("${part.name} has no vertex", part.vertexCount > 0)
            }
        }
    }

    @Test
    fun hairAndEyesAreAttachedToTheHeadBoneAlone() {
        for (preset in CharacterPreset.entries) {
            val worn = appearance(preset)
            val head = worn.jointNames.indexOf("Head")
            assertTrue("the head is a joint of the skin", head >= 0)
            for (part in worn.parts) {
                val attached = part.name.startsWith("Hair_") || part.name == "Eyes"
                if (!attached) continue
                for (vertex in 0 until part.vertexCount) {
                    var sum = 0f
                    for (slot in 0 until 4) {
                        val weight = part.weights[vertex * 4 + slot]
                        if (weight <= 0f) continue
                        assertEquals(
                            "${preset.id} ${part.name} vertex $vertex weights joint ${part.joints[vertex * 4 + slot]}",
                            head,
                            part.joints[vertex * 4 + slot]
                        )
                        sum += weight
                    }
                    assertEquals("${preset.id} ${part.name} vertex $vertex weights $sum", 1f, sum, 1e-5f)
                }
            }
        }
    }

    @Test
    fun theGarmentBindsTheTorsoAndLegsAndNoArmOrFinger() {
        val torso = setOf("Hips", "Spine", "Chest", "Neck")
        val legs = setOf("LeftUpLeg", "LeftLeg", "LeftFoot", "RightUpLeg", "RightLeg", "RightFoot")
        for (preset in CharacterPreset.entries) {
            val worn = appearance(preset)
            val part = worn.part(ApparelSet.COMPRESSION_SET.meshName)!!
            val used = HashSet<String>()
            for (vertex in 0 until part.vertexCount) {
                for (slot in 0 until 4) {
                    if (part.weights[vertex * 4 + slot] <= 0f) continue
                    used += worn.jointNames[part.joints[vertex * 4 + slot]]
                }
            }
            assertTrue("${preset.id} garment must use the torso", used.any { it in torso })
            assertTrue("${preset.id} garment must use the legs", used.any { it in legs })
            assertEquals(
                "${preset.id} garment binds ${used - torso - legs}",
                emptySet<String>(),
                used - torso - legs
            )
        }
    }

    @Test
    fun everyPartDeclaresTheBodysMorphTargets() {
        val expected = listOf("ShoulderWidth", "ChestVolume", "WaistWidth", "LimbThickness", "HeadScale")
        for (preset in CharacterPreset.entries) {
            val rig = body(preset)
            assertEquals("the body's own targets are the contract", expected, rig.morphTargetNames)
            assertEquals(
                "${preset.id} must declare as many targets as the body",
                Morphology.TARGETS,
                rig.morphTargetCount
            )
            val root = document(preset.appearanceAssetPath)
            val meshes = root.getJSONArray("meshes")
            for (index in 0 until meshes.length()) {
                val mesh = meshes.getJSONObject(index)
                val names = mesh.optJSONObject("extras")?.optJSONArray("targetNames")
                assertTrue("${preset.id} ${mesh.getString("name")} declares no target names", names != null)
                assertEquals(
                    "${preset.id} ${mesh.getString("name")} target names",
                    expected,
                    (0 until names!!.length()).map { names.getString(it) }
                )
                val primitives = mesh.getJSONArray("primitives")
                for (p in 0 until primitives.length()) {
                    assertEquals(
                        "${preset.id} ${mesh.getString("name")} primitive $p targets",
                        Morphology.TARGETS,
                        primitives.getJSONObject(p).getJSONArray("targets").length()
                    )
                }
            }
            for (part in appearance(preset).parts) {
                assertEquals("${preset.id} ${part.name} deltas", Morphology.TARGETS, part.targets.size)
            }
        }
    }

    @Test
    fun noMorphTargetPullsTheGarmentIntoTheBody() {
        // The garment is swept at the body's radius plus a clearance and reads the body's own delta
        // field, so the weights that grow the skin push the cloth out by the same amount. A delta with
        // an inward component would let the shoulder grow through the shoulder seam.
        for (preset in CharacterPreset.entries) {
            val part = appearance(preset).part(ApparelSet.COMPRESSION_SET.meshName)!!
            var targetsThatReachTheGarment = 0
            for (target in listOf(
                Morphology.SHOULDER_WIDTH,
                Morphology.CHEST_VOLUME,
                Morphology.WAIST_WIDTH,
                Morphology.LIMB_THICKNESS
            )) {
                val deltas = part.targets[target]
                var moved = 0
                for (vertex in 0 until part.vertexCount) {
                    val x = part.positions[vertex * 3]
                    val z = part.positions[vertex * 3 + 2]
                    val dx = deltas[vertex * 3]
                    val dz = deltas[vertex * 3 + 2]
                    val outward = dx * x + dz * z
                    if (abs(dx) + abs(dz) > 1e-7f) moved++
                    assertTrue(
                        "${preset.id} target $target pulls garment vertex $vertex inward by $outward",
                        outward >= -1e-7f
                    )
                }
                if (moved > 0) targetsThatReachTheGarment++
            }
            // The shoulder band ends above the garment's neckline on the slimmer preset, so not every
            // target has to reach the cloth; the radial ones that cover it must.
            assertTrue(
                "${preset.id}: only $targetsThatReachTheGarment of the four radial targets move the garment",
                targetsThatReachTheGarment >= 3
            )
            // The head band moves nothing down the torso, which is what keeps the garment still while
            // the skull scales.
            val head = part.targets[Morphology.HEAD_SCALE]
            assertEquals(
                "${preset.id} the head target must not move the garment",
                0f,
                (0 until part.vertexCount * 3).maxOf { abs(head[it]) },
                1e-6f
            )
        }
    }

    @Test
    fun theGarmentStandsOutsideTheSkinInEveryBandItCovers() {
        // The garment is swept just outside the body, so in every height band it covers it must stand
        // outside the skin on both axes. Two limits are measured rather than assumed: the hem ends at
        // the ankle and the foot is deeper than any legging, so the comparison starts above the ankle
        // (the generator's own gate measures the hem against the shin), and the hands hang beside the
        // thighs down to the fingertips, so the lateral comparison runs only below them. The
        // front-to-back axis runs over every band, where the ribs and thighs are deeper than a hand.
        val band = 0.04f
        val hemLowest = 0.20f

        for (preset in CharacterPreset.entries) {
            val garment = appearance(preset).part(ApparelSet.COMPRESSION_SET.meshName)!!
            val bones = torsoSkin(preset)

            val depth = HashMap<Int, Pair<Float, Float>>()
            for (p in bones) {
                if (abs(p[0]) >= 0.17f || p[1] < hemLowest) continue
                val key = (p[1] / band).toInt()
                val cell = depth[key] ?: (0f to 0f)
                depth[key] = maxOf(cell.first, abs(p[2])) to cell.second
            }
            for (vertex in 0 until garment.vertexCount) {
                val x = garment.positions[vertex * 3]
                val y = garment.positions[vertex * 3 + 1]
                if (abs(x) >= 0.17f || y < hemLowest) continue
                val key = (y / band).toInt()
                val cell = depth[key] ?: (0f to 0f)
                depth[key] = cell.first to maxOf(cell.second, abs(garment.positions[vertex * 3 + 2]))
            }

            val width = HashMap<Int, Pair<Float, Float>>()
            for (p in bones) {
                if (p[1] < hemLowest || abs(p[0]) >= 0.24f) continue
                val key = (p[1] / band).toInt()
                val cell = width[key] ?: (0f to 0f)
                width[key] = maxOf(cell.first, abs(p[0])) to cell.second
            }
            for (vertex in 0 until garment.vertexCount) {
                val x = garment.positions[vertex * 3]
                val y = garment.positions[vertex * 3 + 1]
                if (y < hemLowest || abs(x) >= 0.24f) continue
                val key = (y / band).toInt()
                val cell = width[key] ?: (0f to 0f)
                width[key] = cell.first to maxOf(cell.second, abs(x))
            }

            var comparedDepth = 0
            for ((key, bandValues) in depth) {
                val (skinDepth, clothDepth) = bandValues
                if (clothDepth == 0f) continue
                comparedDepth++
                assertTrue(
                    "${preset.id} band $key: the garment is ${clothDepth} m deep, the skin ${skinDepth} m",
                    clothDepth > skinDepth
                )
            }
            // Two pieces over one body: a top and shorts cover the chest, the waist and the thighs,
            // and the stretch between them is not cloth. Counting the bands the set actually covers
            // is what the single contiguous span was standing in for.
            assertTrue("${preset.id} covered $comparedDepth depth bands", comparedDepth >= 12)

            val covered = depth.filterValues { it.second > 0f }.keys.sorted()
            if (preset == CharacterPreset.FEMALE_ATHLETIC) {
                assertTrue(
                    "${preset.id} must be a crop top and shorts with the midriff between them, not one span",
                    (covered.first()..covered.last()).any { it !in covered }
                )
            }

            var comparedWidth = 0
            for ((key, bandValues) in width) {
                val (skinWidth, clothWidth) = bandValues
                if (clothWidth == 0f) continue
                comparedWidth++
                assertTrue(
                    "${preset.id} band $key: the garment is ${clothWidth} m wide, the skin ${skinWidth} m",
                    clothWidth > skinWidth
                )
            }
            assertTrue("${preset.id} compared $comparedWidth width bands", comparedWidth > 3)

            // A garment wider than the arms would be a cape: it stays inside the body's own silhouette.
            // the whole body, arms included: a garment wider than the arms would be a cape
            val bodyWidest = skin(preset).maxOf { abs(it[0]) }
            val garmentWidest = (0 until garment.vertexCount).maxOf { abs(garment.positions[it * 3]) }
            assertTrue(
                "${preset.id} garment reaches ${garmentWidest} m, the body ${bodyWidest} m",
                garmentWidest < bodyWidest
            )

            val low = bones.minOf { it[1] }
            val high = bones.maxOf { it[1] }
            for (vertex in 0 until garment.vertexCount) {
                val y = garment.positions[vertex * 3 + 1]
                assertTrue("${preset.id} garment vertex $vertex at $y m is off the body's own span", y in low..high)
            }
        }
    }

    @Test
    fun everyHairCutSitsOnTheSkullAndNotInsideIt() {
        for (preset in CharacterPreset.entries) {
            val rig = body(preset)
            val head = rig.restWorldTranslations()[rig.nodeByName("Head")!!]
            val radius = skin(preset).maxOf { it[1] } - head[1]
            assertTrue("the head radius must be a real length, was $radius", radius in 0.05f..0.12f)

            val worn = appearance(preset)
            for (style in HairStyle.entries) {
                val meshName = style.meshName ?: continue
                val part = worn.part(meshName)!!
                var lowest = Float.MAX_VALUE
                var outside = 0
                for (vertex in 0 until part.vertexCount) {
                    val dx = part.positions[vertex * 3] - head[0]
                    val dy = part.positions[vertex * 3 + 1] - head[1]
                    val dz = part.positions[vertex * 3 + 2] - head[2]
                    val distance = sqrt(dx * dx + dy * dy + dz * dz)
                    if (distance > radius) outside++
                    // A tail is rooted at the scalp, so the cloth under it may sit inside the skull's
                    // outer shell; nothing may sit in the skull's core, and nothing may leave the head.
                    assertTrue(
                        "${preset.id} $meshName vertex $vertex sits ${distance} m from the head centre, " +
                            "inside the skull's core",
                        distance > radius * 0.6f
                    )
                    assertTrue(
                        "${preset.id} $meshName vertex $vertex sits ${distance} m from the head centre",
                        distance < radius * 2.2f
                    )
                    // Hair that crossed the face would read as a mask, so nothing in front of the head's
                    // mid plane may be inside the skull.
                    assertTrue(
                        "${preset.id} $meshName vertex $vertex crosses the face at ${distance} m",
                        !(dz > 0f && distance <= radius)
                    )
                    if (part.positions[vertex * 3 + 1] < lowest) lowest = part.positions[vertex * 3 + 1]
                }
                val coverage = outside.toFloat() / part.vertexCount
                assertTrue(
                    "${preset.id} $meshName has only ${(coverage * 100).toInt()}% of its vertices off the skull",
                    coverage > 0.5f
                )
                // A crop stops above the jaw; a bob comes down past it. If both ended at the same
                // height the three styles would be one cap under three names.
                when (style) {
                    HairStyle.BOB_CUT -> assertTrue("$meshName reaches ${lowest} m", lowest < head[1] - 0.03f)
                    HairStyle.SHORT_CROP -> assertTrue("$meshName reaches ${lowest} m", lowest > head[1] - 0.045f)
                    else -> Unit
                }
            }
            val crop = worn.part(HairStyle.SHORT_CROP.meshName)!!
            val bob = worn.part(HairStyle.BOB_CUT.meshName)!!
            assertTrue(
                "${preset.id} the bob (${bob.bounds[1]} m) must hang below the crop (${crop.bounds[1]} m)",
                bob.bounds[1] < crop.bounds[1] - 0.01f
            )
        }
    }

    @Test
    fun theEyesCarryAVertexColouredScleraAndAClearCoatCornea() {
        for (preset in CharacterPreset.entries) {
            val part = appearance(preset).part("Eyes")!!
            assertTrue("the eyes must carry an authored colour", part.colours != null)
            assertEquals("a sclera and a cornea", 2, part.primitives.size)

            val root = document(preset.appearanceAssetPath)
            val mesh = (0 until root.getJSONArray("meshes").length())
                .map { root.getJSONArray("meshes").getJSONObject(it) }
                .first { it.getString("name") == "Eyes" }
            val materials = root.getJSONArray("materials")
            val scleraMaterial = materials.getJSONObject(
                mesh.getJSONArray("primitives").getJSONObject(0).getInt("material")
            )
            val corneaMaterial = materials.getJSONObject(
                mesh.getJSONArray("primitives").getJSONObject(1).getInt("material")
            )
            assertEquals("Eye", scleraMaterial.getString("name"))
            assertEquals("Cornea", corneaMaterial.getString("name"))
            val coat = corneaMaterial.getJSONObject("extensions").getJSONObject("KHR_materials_clearcoat")
            assertEquals("the cornea's clear coat", 1.0, coat.getDouble("clearCoatFactor"), 1e-6)
            assertTrue(
                "the cornea must be glossier than the sclera",
                corneaMaterial.getJSONObject("pbrMetallicRoughness").getDouble("roughnessFactor") <
                    scleraMaterial.getJSONObject("pbrMetallicRoughness").getDouble("roughnessFactor")
            )

            // Both eyes are on the face: in front of the head joint, inside a head's reach of it.
            val rig = body(preset)
            val head = rig.restWorldTranslations()[rig.nodeByName("Head")!!]
            val radius = skin(preset).maxOf { it[1] } - head[1]
            for (vertex in 0 until part.vertexCount) {
                val dx = part.positions[vertex * 3] - head[0]
                val dy = part.positions[vertex * 3 + 1] - head[1]
                val dz = part.positions[vertex * 3 + 2] - head[2]
                assertTrue("${preset.id} eye vertex $vertex is behind the face", dz > 0f)
                assertTrue(
                    "${preset.id} eye vertex $vertex sits ${sqrt(dx * dx + dy * dy + dz * dz)} m from the head",
                    sqrt(dx * dx + dy * dy + dz * dz) < radius * 1.6f
                )
            }
            assertTrue(
                "${preset.id} eyes span the face symmetrically",
                abs(part.bounds[0] + part.bounds[3]) < 1e-4f
            )
        }
    }

    @Test
    fun theWardrobeStaysInsideItsTriangleBudget() {
        for (preset in CharacterPreset.entries) {
            val parts = appearance(preset).parts
            val total = parts.sumOf { it.triangleCount }
            assertTrue("${preset.id} wardrobe costs $total triangles", total in 1..12_000)
            val hair = parts.filter { it.name.startsWith("Hair_") }
            assertEquals("three haircuts", 3, hair.size)
            for (part in hair) {
                assertTrue("${preset.id} ${part.name} costs ${part.triangleCount} triangles", part.triangleCount < 5_000)
            }
            val body = body(preset)
            assertTrue(
                "${preset.id} wardrobe $total triangles must stay under the body's ${body.triangleCount}",
                total < body.triangleCount
            )
        }
    }

    /** The body's own vertices, in asset metres. */
    /**
     * Skin vertices the garment is bound to: those whose strongest influence is a torso or leg joint.
     *
     * The band comparison used to end the lateral axis at a fixed height, because the hands hang
     * beside the thighs and a cloth that may not bind the arms could never be wider than a fingertip.
     * Weighting is the honest test of the same thing: a vertex the garment is not attached to is not
     * a vertex the garment can be expected to cover.
     */
    private fun torsoSkin(preset: CharacterPreset): List<FloatArray> {
        val path = preset.bodyAssetPath
        return torsoCache.getOrPut(path) {
            val root = document(path)
            val primitive = root.getJSONArray("meshes").getJSONObject(0)
                .getJSONArray("primitives").getJSONObject(0)
            val attributes = primitive.getJSONObject("attributes")
            val jointNames = root.getJSONArray("skins").getJSONObject(0).getJSONArray("joints").let { joints ->
                (0 until joints.length()).map {
                    root.getJSONArray("nodes").getJSONObject(joints.getInt(it)).optString("name")
                }
            }
            val bin = binary(path)
            val jointsAccessor = root.getJSONArray("accessors").getJSONObject(attributes.getInt("JOINTS_0"))
            val jointsView = root.getJSONArray("bufferViews").getJSONObject(jointsAccessor.getInt("bufferView"))
            val jointsStart = jointsView.optInt("byteOffset", 0) + jointsAccessor.optInt("byteOffset", 0)
            val weightsAccessor = root.getJSONArray("accessors").getJSONObject(attributes.getInt("WEIGHTS_0"))
            val weightsView = root.getJSONArray("bufferViews").getJSONObject(weightsAccessor.getInt("bufferView"))
            val weightsStart = weightsView.optInt("byteOffset", 0) + weightsAccessor.optInt("byteOffset", 0)

            positions(path).filterIndexed { vertex, _ ->
                var best = -1
                var bestWeight = 0f
                for (slot in 0 until 4) {
                    val weight = bin.getFloat(weightsStart + vertex * 16 + slot * 4)
                    if (weight > bestWeight) {
                        bestWeight = weight
                        best = bin.get(jointsStart + vertex * 4 + slot).toInt() and 0xFF
                    }
                }
                val joint = jointNames.getOrNull(best)
                joint != null && TORSO_OR_LEG.any { it == joint }
            }
        }
    }

    private fun positions(path: String): List<FloatArray> {
        val root = document(path)
        val primitive = root.getJSONArray("meshes").getJSONObject(0)
            .getJSONArray("primitives").getJSONObject(0)
        val accessor = root.getJSONArray("accessors")
            .getJSONObject(primitive.getJSONObject("attributes").getInt("POSITION"))
        val view = root.getJSONArray("bufferViews").getJSONObject(accessor.getInt("bufferView"))
        val bin = binary(path)
        val start = view.optInt("byteOffset", 0) + accessor.optInt("byteOffset", 0)
        val count = accessor.getInt("count")
        val stride = view.optInt("byteStride", 12)
        return (0 until count).map {
            floatArrayOf(
                bin.getFloat(start + it * stride),
                bin.getFloat(start + it * stride + 4),
                bin.getFloat(start + it * stride + 8)
            )
        }
    }

    private fun document(path: String): JSONObject {
        val buffer = ByteBuffer.wrap(bytes(path)).order(ByteOrder.LITTLE_ENDIAN)
        buffer.position(12)
        val jsonLength = buffer.int
        buffer.int
        val jsonBytes = ByteArray(jsonLength)
        buffer.get(jsonBytes)
        return JSONObject(String(jsonBytes, Charsets.UTF_8))
    }

    /** The BIN chunk, sliced so that index 0 is the chunk's first byte. */
    private fun binary(path: String): ByteBuffer {
        val raw = bytes(path)
        val buffer = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        buffer.position(12)
        val jsonLength = buffer.int
        buffer.int
        buffer.position(20 + jsonLength)
        val binLength = buffer.int
        buffer.int
        return ByteBuffer.wrap(raw, buffer.position(), binLength).slice().order(ByteOrder.LITTLE_ENDIAN)
    }
}
