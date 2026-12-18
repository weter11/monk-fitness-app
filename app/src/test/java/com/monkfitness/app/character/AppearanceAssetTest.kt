package com.monkfitness.app.character

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.Inflater
import kotlin.math.abs
import kotlin.math.sqrt

/** The joints the compression set is allowed to ride, mirroring the generator's own mask. */
private val TORSO_OR_LEG = setOf(
    "Hips", "Spine", "Chest", "Neck", "LeftUpLeg", "RightUpLeg", "LeftLeg", "RightLeg"
)

/**
 * The appearance assets are cut on the body they dress: the same 34 joints in the same order, hair and
 * eyes bound to the head alone, a garment fitted by MPFB's own MHCLO loader and merged into one mesh
 * that stands clear of the skin it covers, and the body's own five morph targets on every part so cloth
 * grows with the body instead of being pierced by it.
 *
 * Every number here is measured from the shipped GLBs, so a hand-edited asset, a stale regeneration or
 * a preset that dressed the wrong body fails on the commit that made it. Nothing here knows how the
 * garment was cut: a body-sliced shell and a fitted CC0 garment are checked by the same measurements.
 */
class AppearanceAssetTest {

    private val assets = HashMap<String, AppearanceAsset>()
    private val rigs = HashMap<String, GltfRig>()
    private val positionsCache = HashMap<String, List<FloatArray>>()
    private val torsoCache = HashMap<String, List<FloatArray>>()
    private val surfaceCache = HashMap<String, SkinSurface>()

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
    fun everyPresetDressesItsOwnBodyOnEveryJointTheBodyCarries() {
        for (preset in CharacterPreset.entries) {
            val rig = body(preset)
            val worn = appearance(preset)
            val bodyJoints = rig.jointNodes.map { rig.nodes[it].name }
            assertEquals("the body carries the articulated rig and its own cloth bones", preset.jointCount, bodyJoints.size)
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
        val hairNames = HairStyle.entries.mapNotNull { it.meshName }.toSet()
        val garmentNames = ApparelSet.entries.mapNotNull { it.meshName }.toSet()
        for (preset in CharacterPreset.entries) {
            val worn = appearance(preset)
            val names = worn.parts.map { it.name }.toSet()
            assertEquals(
                "${preset.id} parts: the eyes, a known haircut or a known garment, and nothing else",
                names.filter { it != "Eyes" && it !in hairNames && it !in garmentNames }.toSet(),
                emptySet<String>()
            )
            assertTrue("${preset.id} must ship eyes", "Eyes" in names)
            if (preset.clothBones == 0) {
                assertEquals(
                    "${preset.id} parts: every style, the garment and the eyes, and nothing else",
                    setOf("Eyes") + hairNames + ApparelSet.COMPRESSION_SET.meshName!!,
                    names
                )
            }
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
        // The shoulder girdle is torso-side: a bra strap that stayed bound to Chest while the skin under
        // it followed Scapula sank into the shoulder by 21 mm on the female body.
        val torso = setOf("Hips", "Spine", "Chest", "Neck", "LeftShoulder", "RightShoulder",
            "LeftScapula", "RightScapula")
        val legs = setOf("LeftUpLeg", "LeftLeg", "LeftFoot", "RightUpLeg", "RightLeg", "RightFoot")
        // The cloth bones are the same kind of binding — a hem hangs off the waist — and they are the
        // preset's own: a rig without them cannot name one.
        val cloth = setOf("Sash_L1", "Sash_L2", "Sash_L3", "Sash_R1", "Sash_R2", "Sash_R3",
            "Hem_F1", "Hem_F2", "Hem_B1", "Hem_B2")
        for (preset in CharacterPreset.entries) {
            val worn = appearance(preset)
            val part = worn.part(AppearanceDefaults.forPreset(preset).apparel.meshName)!!
            val used = HashSet<String>()
            for (vertex in 0 until part.vertexCount) {
                for (slot in 0 until 4) {
                    if (part.weights[vertex * 4 + slot] <= 0f) continue
                    used += worn.jointNames[part.joints[vertex * 4 + slot]]
                }
            }
            assertTrue("${preset.id} garment must use the torso", used.any { it in torso })
            assertTrue("${preset.id} garment must use the legs", used.any { it in legs })
            // A sleeved robe is bound to the arm it covers and a shoe to the toe it holds; what no
            // wardrobe may do is follow a hand (a cuff that rides a finger shears at the wrist).
            val sleevesAndFeet = if (preset.clothBones > 0) {
                setOf("LeftArm", "RightArm", "LeftForeArm", "RightForeArm",
                    "LeftToeBase", "RightToeBase") + BoneMap.TWIST_BONES
            } else {
                emptySet()
            }
            assertEquals(
                "${preset.id} garment binds ${used - torso - legs - cloth - sleevesAndFeet}",
                emptySet<String>(),
                used - torso - legs - cloth - sleevesAndFeet
            )
            assertTrue(
                "${preset.id} garment must not bind a hand",
                used.none { it.startsWith("LeftHand") || it.startsWith("RightHand") }
            )
        }
    }

    @Test
    fun everyPartDeclaresTheBodysMorphTargets() {
        val expected = listOf(
            "ShoulderWidth", "ChestVolume", "WaistWidth", "LimbThickness", "HeadScale",
            "arm_lowered", "joint_elbow_flex", "joint_knee_hip_flex",
            "muscle_biceps_triceps", "muscle_quads_calves_glutes", "muscle_abs_core"
        )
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
        // "Bare torso" is the athlete sets' premise; a robe that covers the chest carries the chest
        // delta by design, and its morph follow is asserted in MonkCharacterTest.

        // Every garment vertex reads the same delta field the skin does, so the targets that cover the
        // piece move it outward with the body. A delta with an inward radial component would let the
        // waist grow through a waistband.
        for (preset in CharacterPreset.entries) {
            if (preset.clothBones != 0) continue
            val part = appearance(preset).part(AppearanceDefaults.forPreset(preset).apparel.meshName)!!
            val reaches = HashMap<Int, Int>()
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
                        outward >= -1e-6f
                    )
                }
                reaches[target] = moved
            }
            // The piece answers the target that covers its own band, and only that one: the male set is
            // shorts with a bare torso, so nothing above the waist may move it.
            assertTrue(
                "${preset.id} the waist target must move a garment that ends at the waistband",
                (reaches[Morphology.WAIST_WIDTH] ?: 0) > 0
            )
            if (preset == CharacterPreset.FEMALE_ATHLETIC) {
                assertTrue(
                    "${preset.id} the chest target must move the bra",
                    (reaches[Morphology.CHEST_VOLUME] ?: 0) > 0
                )
            } else {
                assertEquals(
                    "${preset.id} has a bare torso: no chest delta may reach the shorts",
                    0,
                    reaches[Morphology.CHEST_VOLUME]
                )
            }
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
    fun everyGarmentVertexStandsClearOfTheSkinItCovers() {
        // The monks robe is a lofted closed shell rather than a fitted garment: its inside/outside
        // test is calibrated on the athletes' sets, where every vertex is authored against the skin it
        // covers. The monk's clearance is measured in MonkCharacterTest instead.

        // The garment is fitted cloth, not a shell swept at a fixed radius, so what is worth asserting
        // is a measured distance to the skin surface: outside it everywhere, tight enough to read as
        // cloth, and never a parachute. "Outside" is a ray-parity test, not the sign of a nearest-vertex
        // normal: at an inseam a vertex sits outside one thigh and behind the other, so the sign flips
        // with whichever patch of skin happened to be closest.
        val proudLimit = 0.05f
        val medianLimit = 0.015f
        // Parity is exact for a point well inside or well outside; a vertex sitting microns off the
        // skin can flip either way with float32 rounding, so "inside" means deeper than this.
        val touching = 0.0005f
        for (preset in CharacterPreset.entries) {
            if (preset.clothBones != 0) continue
            val part = appearance(preset).part(AppearanceDefaults.forPreset(preset).apparel.meshName)!!
            val surface = surface(preset)
            val separation = FloatArray(part.vertexCount)
            var buried = 0
            for (vertex in 0 until part.vertexCount) {
                val point = floatArrayOf(
                    part.positions[vertex * 3],
                    part.positions[vertex * 3 + 1],
                    part.positions[vertex * 3 + 2]
                )
                val distance = surface.distance(point)
                if (distance > touching && surface.contains(point)) buried++
                separation[vertex] = distance
            }
            separation.sort()
            val lowest = separation.first()
            val median = separation[separation.size / 2]
            val highest = separation.last()
            assertEquals(
                "${preset.id} has $buried garment vertices more than $touching m inside the body",
                0,
                buried
            )
            assertTrue(
                "${preset.id} a garment vertex touches the skin exactly at ${lowest} m",
                lowest > 0f
            )
            assertTrue(
                "${preset.id} garment stands ${highest} m off the skin: that is a parabola, not cloth",
                highest <= proudLimit
            )
            assertTrue(
                "${preset.id} garment median clearance is ${median} m: it does not follow the body",
                median <= medianLimit
            )
        }
    }

    @Test
    fun theGarmentCoversTheBandsItIsCutForAndNothingElse() {
        // Bounding coverage: shorts end above the knee and at the waistband, the female set reaches the
        // chest with a midriff between the pieces, the male set leaves the torso bare, and no set is
        // ever wider than the body it is worn on.
        val bin = 0.005f
        for (preset in CharacterPreset.entries) {
            val rig = body(preset)
            val joints = rig.restWorldTranslations()
            val hips = joints[rig.nodeByName("Hips")!!][1]
            val chest = joints[rig.nodeByName("Chest")!!][1]
            val knee = joints[rig.nodeByName("LeftLeg")!!][1]
            val garment = appearance(preset).part(AppearanceDefaults.forPreset(preset).apparel.meshName)!!

            val heights = (0 until garment.vertexCount).map { garment.positions[it * 3 + 1] }.sorted()
            val low = heights.first()
            val high = heights.last()
            // A robe covers the leg to the ankle; a shorts set stops above the knee. Either is a cut,
            // and neither may reach the floor.
            val fullLength = low < knee
            // The monk wears shoes: his wardrobe is the only one that may touch the ground.
            val floor = if (preset.clothBones > 0) 0f else 0.03f
            assertTrue("${preset.id} garment reaches the floor at ${low} m", low > floor)
            if (!fullLength) {
                assertTrue(
                    "${preset.id} garment starts at ${low} m, at or below the knee at ${knee} m",
                    low > knee + 0.10f
                )
            }
            if (fullLength) {
                assertTrue(
                    "${preset.id} robe stops at ${high} m, below the chest at ${chest} m",
                    high > chest - 0.05f
                )
            } else if (preset == CharacterPreset.MALE_ATHLETIC) {
                assertTrue(
                    "${preset.id} tops out at ${high} m: shorts over a bare torso, not a top",
                    high < hips + 0.15f && high < chest - 0.20f
                )
            } else {
                assertTrue(
                    "${preset.id} stops at ${high} m, below the chest at ${chest} m",
                    high > chest - 0.02f
                )
                // A crop top over shorts leaves the midriff between them: an empty band, not a seam.
                val occupied = BooleanArray(((high - low) / bin).toInt() + 1)
                for (y in heights) occupied[((y - low) / bin).toInt()] = true
                val gap = longestEmptyRun(occupied)
                assertTrue(
                    "${preset.id} has no gap between its pieces: the set is one span",
                    gap * bin >= 0.02f
                )
            }
            // The body's widest point is a hand hanging beside the hip, so cloth over a hip may stand a
            // centimetre or two outside it and still be worn rather than carried. A loose sleeve hangs
            // outboard of the arm it covers, so a robe gets the sleeve's own width on top of that; a
            // cape would be much wider than either.
            val widest = (0 until garment.vertexCount).maxOf { abs(garment.positions[it * 3]) }
            val bodyWidest = skin(preset).maxOf { abs(it[0]) }
            val sleeveAllowance = if (preset.clothBones > 0) 0.04f else 0.02f
            assertTrue(
                "${preset.id} garment reaches ${widest} m across, the body ${bodyWidest} m",
                widest < bodyWidest + sleeveAllowance
            )
        }
    }

    private fun longestEmptyRun(occupied: BooleanArray): Int {
        var longest = 0
        var current = 0
        for (index in 1 until occupied.size - 1) {
            if (occupied[index]) {
                current = 0
            } else {
                current++
                if (current > longest) longest = current
            }
        }
        return longest
    }

    @Test
    fun everyHairCutSitsOnTheSkullAndNotInsideIt() {
        for (preset in CharacterPreset.entries) {
            val rig = body(preset)
            val head = rig.restWorldTranslations()[rig.nodeByName("Head")!!]
            val radius = skin(preset).maxOf { it[1] } - head[1]
            // A skull sphere measured from the crown down to the head's pivot: brow height on the
            // athlete rigs, the skull's base on the monk's, whose head bone is the whole skull.
            assertTrue("the head radius must be a real length, was $radius", radius in 0.05f..0.21f)

            val worn = appearance(preset)
            for (style in HairStyle.entries) {
                val meshName = style.meshName ?: continue
                val part = worn.part(meshName) ?: continue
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
            val crop = worn.part(HairStyle.SHORT_CROP.meshName) ?: continue
            val bob = worn.part(HairStyle.BOB_CUT.meshName) ?: continue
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
            val root = document(preset.appearanceAssetPath)
            val mesh = (0 until root.getJSONArray("meshes").length())
                .map { root.getJSONArray("meshes").getJSONObject(it) }
                .first { it.getString("name") == "Eyes" }
            val materials = root.getJSONArray("materials")
            val scleraMaterial = materials.getJSONObject(
                mesh.getJSONArray("primitives").getJSONObject(0).getInt("material")
            )
            assertEquals("Eye", scleraMaterial.getString("name"))
            if (part.primitives.size == 1) {
                // An eye that carries its own iris map needs no separate cornea cap: the wardrobe draws
                // a cornea as an opaque clear-coat shell, which over a painted iris is a white eye.
                assertTrue(
                    "${preset.id} single-primitive eyes must name a base-colour map",
                    scleraMaterial.getJSONObject("pbrMetallicRoughness").has("baseColorTexture")
                )
            } else {
                assertEquals("a sclera and a cornea", 2, part.primitives.size)
                assertTrue("the eyes must carry an authored colour", part.colours != null)
                val corneaMaterial = materials.getJSONObject(
                    mesh.getJSONArray("primitives").getJSONObject(1).getInt("material")
                )
                assertEquals("Cornea", corneaMaterial.getString("name"))
                val coat = corneaMaterial.getJSONObject("extensions").getJSONObject("KHR_materials_clearcoat")
                assertEquals("the cornea's clear coat", 1.0, coat.getDouble("clearCoatFactor"), 1e-6)
                assertTrue(
                    "the cornea must be glossier than the sclera",
                    corneaMaterial.getJSONObject("pbrMetallicRoughness").getDouble("roughnessFactor") <
                        scleraMaterial.getJSONObject("pbrMetallicRoughness").getDouble("roughnessFactor")
                )
            }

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
            // The robe is cut from the body's own surface, so its budget is the body's own cost: a
            // wardrobe that outweighs the figure it dresses is the line worth holding, not a constant.
            val bodyCost = body(preset).triangleCount
            assertTrue("${preset.id} wardrobe costs $total triangles", total in 1..bodyCost)
            val hair = parts.filter { it.name.startsWith("Hair_") }
            if (preset.clothBones == 0) assertEquals("three haircuts", 3, hair.size)
            for (part in hair) {
                assertTrue("${preset.id} ${part.name} costs ${part.triangleCount} triangles", part.triangleCount < 5_000)
            }
            val garment = parts.first { it.name == AppearanceDefaults.forPreset(preset).apparel.meshName }
            val garmentBudget = if (preset.clothBones > 0) bodyCost else 3_000
            assertTrue(
                "${preset.id} garment set costs ${garment.triangleCount} triangles",
                garment.triangleCount in 1..garmentBudget
            )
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

    /** The body's skin as triangles, for a signed distance to the surface rather than to a vertex. */
    private fun surface(preset: CharacterPreset): SkinSurface = surfaceCache.getOrPut(preset.bodyAssetPath) {
        SkinSurface(skin(preset), triangles(preset.bodyAssetPath))
    }

    private fun triangles(path: String): List<IntArray> {
        val root = document(path)
        val primitive = root.getJSONArray("meshes").getJSONObject(0)
            .getJSONArray("primitives").getJSONObject(0)
        val accessor = root.getJSONArray("accessors").getJSONObject(primitive.getInt("indices"))
        val view = root.getJSONArray("bufferViews").getJSONObject(accessor.getInt("bufferView"))
        val bin = binary(path)
        val start = view.optInt("byteOffset", 0) + accessor.optInt("byteOffset", 0)
        val component = accessor.getInt("componentType")
        val stride = if (component == 5123) 2 else 4
        return (0 until accessor.getInt("count") / 3).map {
            val base = start + it * 3 * stride
            val a = if (stride == 2) bin.getShort(base).toInt() and 0xFFFF else bin.getInt(base)
            val b = if (stride == 2) bin.getShort(base + 2).toInt() and 0xFFFF else bin.getInt(base + 4)
            val c = if (stride == 2) bin.getShort(base + 4).toInt() and 0xFFFF else bin.getInt(base + 8)
            intArrayOf(a, b, c)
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
    @Test
    fun athleticEyeTextureIsValidPng() {
        for (preset in listOf(CharacterPreset.MALE_ATHLETIC, CharacterPreset.FEMALE_ATHLETIC)) {
            val root = document(preset.appearanceAssetPath)
            val image = root.getJSONArray("images").getJSONObject(0)
            assertEquals("$preset eye mime", "image/png", image.getString("mimeType"))
            val view = root.getJSONArray("bufferViews").getJSONObject(image.getInt("bufferView"))
            val offset = view.optInt("byteOffset", 0)
            val length = view.getInt("byteLength")
            assertTrue("$preset eye PNG only $length bytes", length > 10_000)
            val png = ByteArray(length)
            val dup = binary(preset.appearanceAssetPath).duplicate()
            dup.position(offset)
            dup.get(png)
            val magic = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
            assertTrue("$preset eye buffer lacks PNG signature", png.copyOfRange(0, 8).contentEquals(magic))
            fun be32(at: Int): Int = ((png[at].toInt() and 0xFF) shl 24) or
                ((png[at + 1].toInt() and 0xFF) shl 16) or
                ((png[at + 2].toInt() and 0xFF) shl 8) or (png[at + 3].toInt() and 0xFF)
            assertEquals("$preset eye width", 512, be32(16))
            assertEquals("$preset eye height", 512, be32(20))
            assertEquals("$preset eye bit depth", 8, png[24].toInt() and 0xFF)
            val channels = if ((png[25].toInt() and 0xFF) == 6) 4 else 3
            val idat = java.io.ByteArrayOutputStream()
            var at = 8
            while (at + 12 <= png.size) {
                val len = be32(at)
                val type = String(png, at + 4, 4, Charsets.US_ASCII)
                if (type == "IDAT") idat.write(png, at + 8, len)
                at += 12 + len
                if (type == "IEND") break
            }
            val inflater = Inflater()
            inflater.setInput(idat.toByteArray())
            val expected = 512 * (1 + 512 * channels)
            val raw = ByteArray(expected)
            var got = 0
            while (got < expected && !inflater.finished()) {
                val n = inflater.inflate(raw, got, expected - got)
                if (n == 0) break
                got += n
            }
            assertEquals("$preset eye PNG inflate bytes", expected, got)
        }
    }

    @Test
    fun shortCropHairClearsSkull() {
        val meshName = HairStyle.SHORT_CROP.meshName ?: return
        for (preset in CharacterPreset.entries) {
            val part = appearance(preset).part(meshName) ?: continue
            val skull = surface(preset)
            var inside = 0
            for (vertex in 0 until part.vertexCount) {
                val point = floatArrayOf(
                    part.positions[vertex * 3],
                    part.positions[vertex * 3 + 1],
                    part.positions[vertex * 3 + 2]
                )
                if (skull.contains(point)) inside++
            }
            assertEquals("${preset.id} Hair_ShortCrop has $inside vertices inside the skull", 0, inside)
            val root = document(preset.appearanceAssetPath)
            val mesh = (0 until root.getJSONArray("meshes").length())
                .map { root.getJSONArray("meshes").getJSONObject(it) }
                .firstOrNull { it.optString("name") == meshName }!!
            val material = root.getJSONArray("materials").getJSONObject(
                mesh.getJSONArray("primitives").getJSONObject(0).getInt("material")
            )
            assertTrue("${preset.id} Hair_ShortCrop material must be doubleSided", material.optBoolean("doubleSided", false))
        }
    }

}

/**
 * The body's skin as a triangle soup, answering a signed distance to the nearest surface point.
 *
 * Triangles are bucketed by height, so a garment vertex only measures against the ring of the body it
 * can reach; that keeps the test linear in the garment's vertices rather than in the body's triangles.
 */
private class SkinSurface(private val vertices: List<FloatArray>, private val triangles: List<IntArray>) {

    private val bucketSize = 0.02f
    private val buckets = HashMap<Int, MutableList<Int>>()
    private val columns = HashMap<Long, MutableList<Int>>()

    init {
        for (index in triangles.indices) {
            val tri = triangles[index]
            val y = (vertices[tri[0]][1] + vertices[tri[1]][1] + vertices[tri[2]][1]) / 3f
            buckets.getOrPut((y / bucketSize).toInt()) { ArrayList() } += index
            // A +Y ray only meets triangles over the point's own footprint, so the column index is what
            // keeps the parity test from walking the whole body for every cloth vertex.
            val xs = tri.map { vertices[it][0] / bucketSize }
            val zs = tri.map { vertices[it][2] / bucketSize }
            for (xi in xs.min().toInt()..xs.max().toInt()) {
                for (zi in zs.min().toInt()..zs.max().toInt()) {
                    columns.getOrPut(key(xi, zi)) { ArrayList() } += index
                }
            }
        }
    }

    private fun key(x: Int, z: Int): Long = (x.toLong() shl 32) xor (z.toLong() and 0xFFFFFFFFL)

    /** Unsigned distance from [point] to the nearest skin triangle, in metres. */
    fun distance(point: FloatArray): Float {
        val centre = (point[1] / bucketSize).toInt()
        var best = Float.MAX_VALUE
        for (offset in -3..3) {
            val candidates = buckets[centre + offset] ?: continue
            for (index in candidates) {
                val tri = triangles[index]
                val closest = closestPoint(point, vertices[tri[0]], vertices[tri[1]], vertices[tri[2]])
                val dx = point[0] - closest[0]
                val dy = point[1] - closest[1]
                val dz = point[2] - closest[2]
                val distance = dx * dx + dy * dy + dz * dz
                if (distance < best) best = distance
            }
        }
        return if (best == Float.MAX_VALUE) 0f else sqrt(best)
    }

    /**
     * Ray parity: the body is watertight, so an odd crossing count means inside.
     *
     * One axis is not enough — a ray that grazes a shared edge can be counted twice or dropped — so a
     * vertex the +Y ray calls buried is confirmed against the other two axes and needs a majority. The
     * column index makes the common case cheap; the confirmation runs over every triangle, but only
     * for the handful of vertices that reach it.
     */
    fun contains(point: FloatArray): Boolean {
        if (!parity(point, axis = 1, indexed = true)) return false
        val votes = (if (parity(point, axis = 0, indexed = false)) 1 else 0) + 1 +
            (if (parity(point, axis = 2, indexed = false)) 1 else 0)
        return votes >= 2
    }

    private fun parity(point: FloatArray, axis: Int, indexed: Boolean): Boolean {
        val candidates = if (indexed) {
            columns[key((point[0] / bucketSize).toInt(), (point[2] / bucketSize).toInt())]
                ?: return false
        } else {
            triangles.indices
        }
        val dx = if (axis == 0) 1f else 0f
        val dy = if (axis == 1) 1f else 0f
        val dz = if (axis == 2) 1f else 0f
        var crossings = 0
        for (index in candidates) {
            val tri = triangles[index]
            val a = vertices[tri[0]]
            val b = vertices[tri[1]]
            val c = vertices[tri[2]]
            val e1x = b[0] - a[0]; val e1y = b[1] - a[1]; val e1z = b[2] - a[2]
            val e2x = c[0] - a[0]; val e2y = c[1] - a[1]; val e2z = c[2] - a[2]
            val px = dy * e2z - dz * e2y
            val py = dz * e2x - dx * e2z
            val pz = dx * e2y - dy * e2x
            val determinant = e1x * px + e1y * py + e1z * pz
            if (abs(determinant) < 1e-12f) continue
            val inverse = 1f / determinant
            val tx = point[0] - a[0]; val ty = point[1] - a[1]; val tz = point[2] - a[2]
            val u = (tx * px + ty * py + tz * pz) * inverse
            if (u < 0f || u > 1f) continue
            val qx = ty * e1z - tz * e1y
            val qy = tz * e1x - tx * e1z
            val qz = tx * e1y - ty * e1x
            val v = (qx * dx + qy * dy + qz * dz) * inverse
            if (v < 0f || u + v > 1f) continue
            val distance = (qx * e2x + qy * e2y + qz * e2z) * inverse
            if (distance > 1e-6f) crossings++
        }
        return crossings % 2 == 1
    }

    /** Ericson's closest point on a triangle: region tests, then the edge or the plane projection. */
    private fun closestPoint(p: FloatArray, a: FloatArray, b: FloatArray, c: FloatArray): FloatArray {
        val abx = b[0] - a[0]; val aby = b[1] - a[1]; val abz = b[2] - a[2]
        val acx = c[0] - a[0]; val acy = c[1] - a[1]; val acz = c[2] - a[2]
        val apx = p[0] - a[0]; val apy = p[1] - a[1]; val apz = p[2] - a[2]
        val d1 = abx * apx + aby * apy + abz * apz
        val d2 = acx * apx + acy * apy + acz * apz
        if (d1 <= 0f && d2 <= 0f) return a
        val bpx = p[0] - b[0]; val bpy = p[1] - b[1]; val bpz = p[2] - b[2]
        val d3 = abx * bpx + aby * bpy + abz * bpz
        val d4 = acx * bpx + acy * bpy + acz * bpz
        if (d3 >= 0f && d4 <= d3) return b
        val vc = d1 * d4 - d3 * d2
        if (vc <= 0f && d1 >= 0f && d3 <= 0f) {
            val v = d1 / (d1 - d3)
            return floatArrayOf(a[0] + abx * v, a[1] + aby * v, a[2] + abz * v)
        }
        val cpx = p[0] - c[0]; val cpy = p[1] - c[1]; val cpz = p[2] - c[2]
        val d5 = abx * cpx + aby * cpy + abz * cpz
        val d6 = acx * cpx + acy * cpy + acz * cpz
        if (d6 >= 0f && d5 <= d6) return c
        val vb = d5 * d2 - d1 * d6
        if (vb <= 0f && d2 >= 0f && d6 <= 0f) {
            val w = d2 / (d2 - d6)
            return floatArrayOf(a[0] + acx * w, a[1] + acy * w, a[2] + acz * w)
        }
        val va = d3 * d6 - d5 * d4
        if (va <= 0f && d4 - d3 >= 0f && d5 - d6 >= 0f) {
            val w = (d4 - d3) / ((d4 - d3) + (d5 - d6))
            return floatArrayOf(b[0] + (c[0] - b[0]) * w, b[1] + (c[1] - b[1]) * w, b[2] + (c[2] - b[2]) * w)
        }
        val denominator = 1f / (va + vb + vc)
        val v = vb * denominator
        val w = vc * denominator
        return floatArrayOf(
            a[0] + abx * v + acx * w,
            a[1] + aby * v + acy * w,
            a[2] + abz * v + acz * w
        )
    }

}
