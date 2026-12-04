package com.monkfitness.app.anatomy

import com.monkfitness.app.animation.SkeletonDefinition
import com.monkfitness.app.animation.Vector3
import com.monkfitness.app.character.CharacterPreset
import com.monkfitness.app.character.GltfRig
import com.monkfitness.app.character.HelperBindManifest
import com.monkfitness.app.character.HelperBindSet
import com.monkfitness.app.character.HelperBinds
import com.monkfitness.app.character.MuscleMeshBuild
import com.monkfitness.app.character.MuscleSkinSurface
import com.monkfitness.app.character.X1Bind
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * The exported helper binds are a claim about the solver's rest path: four per head at 0/30/70/100 % of
 * arc, exactly on the polyline, in the same asset metres and axes as `humanoid_athletic.glb`'s
 * skeleton. Both are re-derived here, so a solver change that moves a rest path, or an export that
 * leaves in engine units, fails instead of shipping a layer bound off the body.
 *
 * The atlas is exported as one asset per layer, and every gate below runs on both: a layer that
 * crossed the palette limit, lost its body prefix or bound a section to another layer's helpers would
 * otherwise pass on the asset the gates happened to read.
 */
class HelperBindTest {

    private val definition: AnatomyDefinition = AnatomyDefinitionLoader.load(File(ASSET).readText())
    private val skeleton = SkeletonDefinition.DEFAULT_ADULT
    private val scale: Float = X1Bind.unitsPerMetre(skeleton)
    private val restPose = AnatomyPoseFixture.bindPose(skeleton)

    private val atlas: HelperBindSet = HelperBindSet.read(File(MANIFEST).readText())

    /**
     * Every preset's exported layers, each with its own partition, asset, body and coverage. Each
     * preset's muscle pair is sculpted against its own skin, so a gate that read only the pair the
     * runtime happens to load first would leave the other preset's enclosure unmeasured.
     */
    private val layers: List<LayerAsset> = CharacterPreset.entries.flatMap { preset ->
        MuscleLayer.entries.map { layer ->
            LayerAsset(preset, layer, preset.muscleAssetPath(layer).substringAfterLast('/'))
        }
    }

    /**
     * One layer's export: the partition its manifest carries, the heads that partition binds, and the
     * GLB it was written to. The count these gates measure is the partition's own coverage — read from
     * the manifest, never a list of names — and [eachLayerExportCoversEveryHeadOfThatLayerInFrameOrder]
     * pins that coverage to the frame's head order.
     */
    private inner class LayerAsset(val preset: CharacterPreset, val layer: MuscleLayer, file: String) {

        val name: String = "${preset.id}/$file"
        val binds: HelperBinds = atlas.partition(layer)
        val exportedHeads: List<MuscleHeadId> = binds.binds.map { it.head }.distinct()
        val muscles: Set<String> = exportedHeads.mapTo(HashSet()) { it.muscleId }
        val asset: MuscleAsset = MuscleAsset(File("$DIR/$file"))

        /** The body this asset's sections were clamped to, in the same metres and axes. */
        val skin: MuscleSkinSurface by lazy {
            MuscleSkinSurface.read(File("src/main/assets/${preset.bodyAssetPath}").readBytes())
        }

        val body: GltfRig by lazy { GltfRig.parse(File("src/main/assets/${preset.bodyAssetPath}").readBytes()) }
    }

    @Test
    fun eachLayerExportCoversEveryHeadOfThatLayerInFrameOrder() {
        // The skinner maps a frame slot to a helper group by slot order, so an export that dropped or
        // reordered a head would skin one muscle with another's path while every count still agreed.
        val frame = restFrame()
        val layerOf = definition.muscles.associate { it.id to it.layer }
        for (layer in layers) {
            assertTrue("${layer.name} covers no head", layer.exportedHeads.isNotEmpty())
            assertEquals(
                "${layer.name} carries the ${layer.layer} heads the frame orders, not another set or order",
                frame.heads.filter { layerOf[it.muscleId] == layer.layer },
                layer.exportedHeads
            )
        }
        for (preset in CharacterPreset.entries) {
            assertEquals(
                "${preset.id}: the two layer assets must cover the whole atlas, head for head",
                frame.headCount,
                layers.filter { it.preset == preset }.sumOf { it.exportedHeads.size }
            )
        }
    }

    @Test
    fun everyHelperBindsOnTheSolverRestPathAtItsStation() {
        val frame = restFrame()
        val helpers = manifest().getJSONArray("helpers")
        assertEquals("four helpers per head-side path in the atlas", atlas.helperCount, helpers.length())
        assertEquals("the atlas binds every head of the definition", frame.headCount * STATIONS, helpers.length())

        var worstPosition = 0.0
        var worstAxis = 0.0
        for (index in 0 until helpers.length()) {
            val helper = helpers.getJSONObject(index)
            val name = helper.getString("name")
            val station = helper.getDouble("station")
            val (point, tangent) = stationFrame(frame, slotOf(frame, helper), station)

            val expectedPosition = toAsset(point)
            val positionResidual = distance(expectedPosition, helper.getJSONArray("position"))
            worstPosition = maxOf(worstPosition, positionResidual)
            assertTrue("$name binds $positionResidual m off the rest path at station $station", positionResidual <= TOLERANCE_METRES)

            // The basis' +Y is the path's own direction, carried onto the rig's axes.
            val expectedAxis = toAssetDirection(tangent)
            val axis = helper.getJSONArray("basis").getJSONArray(1)
            val axisResidual = maxOf(
                maxOf(abs(axis.getDouble(0) - expectedAxis[0]), abs(axis.getDouble(1) - expectedAxis[1])),
                abs(axis.getDouble(2) - expectedAxis[2])
            )
            worstAxis = maxOf(worstAxis, axisResidual)
            assertTrue("$name basis points $axisResidual off the rest path tangent at station $station", axisResidual <= TOLERANCE_METRES)
        }
        println("worst helper bind residual = $worstPosition m, worst basis-axis residual = $worstAxis")
    }

    @Test
    fun everyHelperCarriesRotationOnly() {
        val helpers = manifest().getJSONArray("helpers")
        for (index in 0 until helpers.length()) {
            val helper = helpers.getJSONObject(index)
            val name = helper.getString("name")
            val basis = helper.getJSONArray("basis")
            val rows = (0 until 3).map { row ->
                (0 until 3).map { column -> basis.getJSONArray(row).getDouble(column) }
            }
            for (row in 0 until 3) {
                assertEquals("$name row $row is not unit length", 1.0, magnitude(rows[row]), 1e-6)
            }
            for (first in 0 until 3) for (second in first + 1 until 3) {
                assertEquals("$name rows $first/$second are not orthogonal", 0.0, dot(rows[first], rows[second]), 1e-6)
            }
            assertEquals("$name basis is not a right-handed rotation", 1.0, determinant(rows), 1e-6)
        }
    }

    @Test
    fun everyHelperLandsInsideTheRigInMetres() {
        val manifest = manifest()
        assertEquals("helpers are written in the rig's own unit", HelperBindManifest.UNITS, manifest.getString("units"))

        val helpers = manifest.getJSONArray("helpers")
        var lowest = Double.MAX_VALUE
        var highest = -Double.MAX_VALUE
        // Every preset is measured, because a helper that leaves the female skin never has to leave
        // the male one: the atlas is shared and only the surface under it differs.
        for (preset in CharacterPreset.entries) {
            val envelope = bodyEnvelope(preset.bodyAssetPath)
            // The rig is a metre-scale body: a manifest left in engine units is ~247x this tall.
            assertTrue(
                "the ${preset.id} body is ${envelope[4]} m tall, not a metre-scale human",
                envelope[4] in 1.4..2.0
            )
            for (index in 0 until helpers.length()) {
                val helper = helpers.getJSONObject(index)
                val name = helper.getString("name")
                val position = helper.getJSONArray("position")
                val point = doubleArrayOf(position.getDouble(0), position.getDouble(1), position.getDouble(2))
                lowest = minOf(lowest, point[1])
                highest = maxOf(highest, point[1])
                assertTrue(
                    "$name sits at y=${point[1]} m, outside the body's 0.0..1.75 m",
                    point[1] >= 0.0 && point[1] <= 1.75
                )
                assertTrue(
                    "$name at (${point[0]}, ${point[1]}, ${point[2]}) m leaves the ${preset.id} body " +
                        "envelope x ${envelope[0]}..${envelope[3]}, y ${envelope[1]}..${envelope[4]}, " +
                        "z ${envelope[2]}..${envelope[5]}",
                    point[0] >= envelope[0] && point[0] <= envelope[3] &&
                        point[1] >= envelope[1] && point[1] <= envelope[4] &&
                        point[2] >= envelope[2] && point[2] <= envelope[5]
                )
            }
        }
        println("helper y bounds = $lowest..$highest m, inside every preset's envelope")
    }

    @Test
    fun eachMuscleAssetCarriesItsLayerPaletteAndOneSectionPerInstance() {
        for (layer in layers) {
            val asset = layer.asset
            assertEquals(
                "${layer.name}'s palette is the ${layer.layer} partition's, not the atlas' total",
                layer.binds.palette,
                asset.joints.size
            )
            assertEquals("one inverse bind per palette joint", asset.joints.size, asset.inverseBinds.size)
            assertTrue(
                "${layer.name} skins ${asset.joints.size} joints, over the ${HelperBindManifest.PALETTE_LIMIT} a renderable binds",
                asset.joints.size <= HelperBindManifest.PALETTE_LIMIT
            )

            // One section per exported instance, in the manifest's own head order.
            val expected = ArrayList<String>()
            for (head in layer.exportedHeads) {
                val section = "${head.muscleId}_${head.side.name}"
                if (expected.isEmpty() || expected.last() != section) expected += section
            }
            assertEquals("${layer.name}: one section per ${layer.layer} muscle instance", expected, asset.sectionNames.toList())
            assertEquals(
                "${layer.name} draws every ${layer.layer} muscle on both sides",
                layer.muscles.size * MuscleSide.entries.size,
                asset.sectionNames.size
            )
            assertEquals(
                "the rig's own range is the first ${layer.binds.skinJoints} joints",
                layer.binds.skinJoints,
                asset.joints.take(layer.binds.skinJoints).size
            )
        }
    }

    @Test
    fun everyMuscleAssetKeepsTheBodyRigAsItsJointPrefix() {
        // The host passes the body's own skinning buffer into the layer's palette, so the first joints
        // must be the rig's, matrix for matrix: any edit there would move the whole body. A preset
        // that reuses another preset's muscle files did not export them — the prefix is the exporting
        // body's, and the runtime still uploads whichever body is drawn.
        for (layer in layers) {
            val owner = CharacterPreset.entries.first {
                it.muscleAssetPath(layer.layer) == layer.preset.muscleAssetPath(layer.layer)
            }
            val body = if (owner === layer.preset) {
                layer.body
            } else {
                GltfRig.parse(File("src/main/assets/${owner.bodyAssetPath}").readBytes())
            }
            assertTrue(
                "${layer.name} prefixes the rig's ${body.jointNodes.size} joints",
                body.jointNodes.size >= layer.binds.skinJoints
            )
            assertEquals(
                "${layer.name} binds exactly its own palette prefix",
                layer.binds.skinJoints,
                layer.asset.joints.take(layer.binds.skinJoints).size
            )
            for (index in 0 until layer.binds.skinJoints) {
                val expected = body.inverseBinds[index]
                val actual = layer.asset.inverseBinds[index]
                var delta = 0.0
                for (entry in 0 until 16) delta = maxOf(delta, abs((expected[entry] - actual[entry]).toDouble()))
                assertEquals(
                    "${layer.name} joint $index (${body.nodes[body.jointNodes[index]].name}) is $delta off the body rig",
                    0.0,
                    delta,
                    0.0
                )
                assertEquals(
                    "${layer.name} joint $index is renamed",
                    body.nodes[body.jointNodes[index]].name,
                    layer.asset.rig.nodes[layer.asset.rig.jointNodes[index]].name
                )
            }
        }
    }

    @Test
    fun everyMuscleSectionBindsItsHelpersWhereTheManifestSays() {
        for (layer in layers) {
            val asset = layer.asset
            val skinJoints = layer.binds.skinJoints
            var worstPosition = 0.0
            var worstAxis = 0.0
            for (index in 0 until layer.binds.helperCount) {
                val helper = layer.binds.binds[index]
                val matrix = asset.inverseBinds[skinJoints + index]
                val bind = asset.bindOf(matrix)
                val residual = sqrt(
                    (0 until 3).sumOf { component ->
                        val delta = bind[component] - helper.position[component]
                        delta * delta
                    }
                )
                worstPosition = maxOf(worstPosition, residual)
                assertTrue(
                    "${layer.name} helper $index binds $residual m off the manifest",
                    residual <= TOLERANCE_METRES
                )
                for (row in 0 until 3) {
                    for (column in 0 until 3) {
                        val expected = helper.basis[row * 3 + column].toDouble()
                        // The asset's bind rotation is the manifest basis' transpose, by construction.
                        val actual = matrix[column * 4 + row]
                        worstAxis = maxOf(worstAxis, abs(actual - expected))
                    }
                }
            }
            assertTrue("a helper's bind rotation is $worstAxis off the manifest", worstAxis <= TOLERANCE_METRES)
            println("worst helper bind residual in ${layer.name} = $worstPosition m")
        }
    }

    @Test
    fun everyMuscleVertexCarriesAtMostFourFiniteInfluences() {
        for (layer in layers) {
            val asset = layer.asset
            val skinJoints = layer.binds.skinJoints
            var vertices = 0
            var worstWeight = 0.0
            for (primitive in asset.primitives) {
                for (vertex in primitive.joints.indices) {
                    vertices++
                    val weights = primitive.weights[vertex]
                    var influences = 0
                    for (slot in 0 until 4) {
                        val joint = primitive.joints[vertex][slot]
                        assertTrue("vertex $vertex names joint $joint", joint in asset.joints.indices)
                        if (weights[slot] == 0f) continue
                        influences++
                        // A vertex weighted to the body would not follow the path, which is the whole layer.
                        assertTrue("${layer.name} vertex $vertex is weighted to body joint $joint", joint >= skinJoints)
                    }
                    assertTrue("a vertex carries $influences influences, over the 4 a JOINTS_0 holds", influences <= 4)
                    worstWeight = maxOf(worstWeight, abs(weights.sumOf { it.toDouble() } - 1.0))
                    for (component in 0 until 3) {
                        assertTrue("positions must be finite", primitive.positions[vertex][component].isFinite())
                        assertTrue("normals must be finite", primitive.normals[vertex][component].isFinite())
                        assertEquals(
                            "a normal is a unit vector",
                            1.0,
                            sqrt(primitive.normals[vertex].sumOf { (it * it).toDouble() }),
                            1e-4
                        )
                    }
                    for (component in 0 until 4) {
                        assertTrue("tangents must be finite", primitive.tangents[vertex][component].isFinite())
                    }
                }
            }
            assertEquals(
                "${layer.name}: $RING_COUNT rings of $RING_SEGMENTS plus two cap centres for each of " +
                    "the ${layer.exportedHeads.size} exported heads",
                layer.exportedHeads.size * VERTICES_PER_HEAD,
                vertices
            )
            assertTrue("a vertex's weights must sum to 1, worst $worstWeight", worstWeight <= 1e-4)
        }
    }

    @Test
    fun everyHelperInTheMuscleAssetScalesByExactlyOne() {
        for (layer in layers) {
            val asset = layer.asset
            val skinJoints = layer.binds.skinJoints
            for (index in skinJoints until asset.inverseBinds.size) {
                val matrix = asset.inverseBinds[index]
                for (column in 0 until 3) {
                    val length = sqrt(
                        (0 until 3).sumOf { row -> (matrix[column * 4 + row] * matrix[column * 4 + row]).toDouble() }
                    )
                    // §7.6: path following only. A helper that carried scale would stretch its muscle.
                    assertEquals("${layer.name} helper ${index - skinJoints} column $column", 1.0, length, 1e-5)
                }
            }
        }
    }

    @Test
    fun theMuscleSurfaceFacesTheWayItsNormalsClaim() {
        for (layer in layers) {
            val asset = layer.asset
            val binds = layer.binds
            val hairpins = hairpinIntervals(layer.layer)
            val intervals = hairpins.bySection.mapValues { (section, ranges) ->
                val helperOffset = binds.binds.indexOfFirst { "${it.head.muscleId}_${it.head.side.name}" == section }
                require(helperOffset >= 0) { "$section has no helpers" }
                ranges.map { range ->
                    val start = hairpins.stationIndexOf(range.start)
                    val end = hairpins.stationIndexOf(range.endInclusive)
                    (helperOffset + start..helperOffset + end).toSet()
                }
            }
            var triangles = 0
            var folded = 0
            var foldedArea = 0.0
            for (primitive in asset.primitives) {
                var triangle = 0
                while (triangle < primitive.indices.size) {
                    val a = primitive.indices[triangle]
                    val b = primitive.indices[triangle + 1]
                    val c = primitive.indices[triangle + 2]
                    val normal = cross(primitive.positions[a], primitive.positions[b], primitive.positions[c])
                    val area = 0.5 * sqrt(normal.sumOf { (it * it).toDouble() })
                    val facing = normal.indices.sumOf { component ->
                        (normal[component] * (primitive.normals[a][component] +
                            primitive.normals[b][component] + primitive.normals[c][component]) / 3.0).toDouble()
                    }
                    triangles++
                    if (facing < 0.0) {
                        folded++
                        foldedArea += area
                        // A rest path that doubles back inside one ring step cannot carry a tube of the
                        // muscle's own radius: only a vertex influenced by that interval may fold.
                        val exempt = intervals[primitive.name].orEmpty().any { helpers ->
                            influenced(primitive, a, helpers, binds.skinJoints) ||
                                influenced(primitive, b, helpers, binds.skinJoints) ||
                                influenced(primitive, c, helpers, binds.skinJoints)
                        }
                        assertTrue(
                            "${layer.name} ${primitive.name} folds a ${area} m2 triangle outside a hairpin station interval",
                            exempt
                        )
                    }
                    triangle += 3
                }
            }
            assertTrue("${layer.name} has no triangles", triangles > 0)
            println("muscle surface ${layer.name}: $triangles triangles, $folded folded in ${hairpins.bySection}, $foldedArea m2")
            assertTrue(
                "${layer.name}'s folded area $foldedArea m2 is over the $FOLDED_AREA_SQUARE_METRES m2 per layer a hairpin may cost",
                foldedArea <= FOLDED_AREA_SQUARE_METRES
            )
        }
    }

    // ---- L5: the mesh itself, read from the GLB rather than from the exporter's claims ----------

    @Test
    fun noMuscleSectionCarriesADegenerateTriangle() {
        for (layer in layers) {
            val asset = layer.asset
            var triangles = 0
            var smallest = Double.MAX_VALUE
            var smallestWhere = ""
            for (primitive in asset.primitives) {
                var triangle = 0
                while (triangle < primitive.indices.size) {
                    val a = primitive.positions[primitive.indices[triangle]]
                    val b = primitive.positions[primitive.indices[triangle + 1]]
                    val c = primitive.positions[primitive.indices[triangle + 2]]
                    val area = 0.5 * magnitude(cross(a, b, c))
                    assertTrue(
                        "${layer.name} ${primitive.name} triangle ${triangle / 3} has an area of $area m2, " +
                            "which no draw can shade",
                        area.isFinite() && area > 0.0
                    )
                    if (area < smallest) {
                        smallest = area
                        smallestWhere = "${primitive.name} triangle ${triangle / 3}"
                    }
                    triangles++
                    triangle += 3
                }
            }
            assertEquals(
                "${layer.name}: every head is ${RING_COUNT - 1} bands of $RING_SEGMENTS quads plus two capped ends",
                layer.exportedHeads.size * ((RING_COUNT - 1) * RING_SEGMENTS * 2 + 2 * RING_SEGMENTS),
                triangles
            )
            println("L5 ${layer.name} degenerate triangles: none of $triangles; smallest area $smallest m2 at $smallestWhere")
        }
    }

    @Test
    fun everyMuscleSectionEnclosesAPositiveVolume() {
        for (layer in layers) {
            val asset = layer.asset
            var smallest = Double.MAX_VALUE
            var smallestWhere = ""
            val volumes = LinkedHashMap<String, Double>()
            for (primitive in asset.primitives) {
                var section = 0.0
                for (head in 0 until headsIn(primitive)) {
                    val volume = volumeOf(primitive, head)
                    val where = if (headsIn(primitive) > 1) "${primitive.name} head $head" else primitive.name
                    // A negative volume is outward winding reversed: the section would draw inside out.
                    assertTrue(
                        "${layer.name} $where encloses $volume m3, so its surface faces inward or is open",
                        volume > 0.0
                    )
                    if (volume < smallest) {
                        smallest = volume
                        smallestWhere = where
                    }
                    section += volume
                }
                volumes[primitive.name] = section
            }
            assertEquals(
                "${layer.name}: every exported muscle is a section on both sides",
                layer.muscles.size * MuscleSide.entries.size,
                volumes.size
            )
            println(
                "L5 ${layer.name} section volumes (m3): " +
                    volumes.entries.joinToString(", ") { "${it.key} ${"%.3e".format(it.value)}" } +
                    "; smallest $smallest at $smallestWhere"
            )
        }
    }

    @Test
    fun everyMuscleSectionNormalisesItsSkinWeights() {
        for (layer in layers) {
            var worst = 0.0
            var worstWhere = ""
            for (primitive in layer.asset.primitives) {
                for (vertex in primitive.weights.indices) {
                    val sum = primitive.weights[vertex].sumOf { it.toDouble() }
                    val residual = abs(sum - 1.0)
                    assertTrue(
                        "${layer.name} ${primitive.name} vertex $vertex weighs $sum, which drifts the surface it skins",
                        residual <= WEIGHT_SUM_TOLERANCE
                    )
                    if (residual > worst) {
                        worst = residual
                        worstWhere = "${primitive.name} vertex $vertex"
                    }
                }
            }
            println("L5 ${layer.name} weight sum: worst residual $worst at $worstWhere")
        }
    }

    /**
     * Two muscles must never occupy one space. Inside one section the stand-in's uniform cylinder may
     * cross itself only where its own path doubles back, or where two heads of that muscle share a
     * tendon — the two conditions the geometry itself declares.
     *
     * Across sections the same rule applies to contact: this asset is a tube of the authored width swept
     * along the rest path, not a shaped belly, so where two centre lines run closer than the two widths
     * they carry, the tubes must interpenetrate — the authoring, not the export, puts them there. A
     * crossing is accepted only when that spacing explains it, measured from the asset's own rings, so a
     * section misplaced by the export still fails.
     *
     * Layers are separate assets and separate skins, so a superficial section may sit over a deep one;
     * the gate is per asset, and every pair within it is checked.
     */
    @Test
    fun noMuscleSectionCrossesAnotherAndFoldsOnlyWhereItsGeometryAllowsIt() {
        for (layer in layers) {
            val asset = layer.asset
            val binds = layer.binds
            val hairpins = hairpinIntervals(layer.layer)
            val geometry = asset.primitives.map { it to trianglesOf(it) }

            val acrossByPair = LinkedHashMap<Pair<String, String>, Int>()
            for (first in geometry.indices) {
                for (second in first + 1 until geometry.size) {
                    val left = geometry[first]
                    val right = geometry[second]
                    for (a in left.second) {
                        for (b in right.second) {
                            if (!a.overlaps(b) || !crosses(a, b)) continue
                            val pair = left.first.name to right.first.name
                            acrossByPair[pair] = (acrossByPair[pair] ?: 0) + 1
                        }
                    }
                }
            }
            for ((pair, crossings) in acrossByPair) {
                val left = geometry.first { it.first.name == pair.first }.first
                val right = geometry.first { it.first.name == pair.second }.first
                val leftSpacing = spacingOf(left)
                val rightSpacing = spacingOf(right)
                val nearest = leftSpacing.nearest(rightSpacing)
                val widths = leftSpacing.widest + rightSpacing.widest
                assertTrue(
                    "${layer.name} ${pair.first} x ${pair.second} crosses on $crossings triangle pairs while their " +
                        "centre lines stay $nearest m apart, wider than the $widths m the two authored widths carry: " +
                        "the export put a section where the rest path does not",
                    nearest <= widths
                )
            }
            val acrossSections = acrossByPair.values.sum()
            println(
                "L5 ${layer.name} cross-section: $acrossSections triangle pairs over ${acrossByPair.size} section pair(s) " +
                    "of ${geometry.size * (geometry.size - 1) / 2}, all within the spacing the paths and widths author"
            )

            var withinOneHead = 0
            var betweenHeads = 0
            var sectionCount = 0
            for ((primitive, triangles) in geometry) {
                val exempt = hairpinHelperIndices(primitive.name, binds, hairpins)
                var folds = 0
                var merges = 0
                for (i in triangles.indices) {
                    for (j in i + 1 until triangles.size) {
                        val left = triangles[i]
                        val right = triangles[j]
                        if (left.sharesVertexWith(right) || !left.overlaps(right) || !crosses(left, right)) continue
                        if (left.indices[0] / VERTICES_PER_HEAD != right.indices[0] / VERTICES_PER_HEAD) {
                            merges++
                            continue
                        }
                        folds++
                        // A fold away from a hairpin means the surface passes through the belly it draws.
                        assertTrue(
                            "${layer.name} ${primitive.name} crosses itself at " +
                                "${left.indices.joinToString()} x ${right.indices.joinToString()}, " +
                                "away from any station interval whose path turns through a right angle",
                            left.indices.any { influenced(primitive, it, exempt, binds.skinJoints) }
                        )
                    }
                }
                if (folds > 0) sectionCount++
                withinOneHead += folds
                betweenHeads += merges
                if (folds > 0 || merges > 0) println("L5 ${layer.name} ${primitive.name}: $folds fold(s) inside a head, $merges between its heads")
            }
            println(
                "L5 ${layer.name} self-intersection: 0 across sections; $withinOneHead inside a head on " +
                    "$sectionCount section(s), all at a hairpin; $betweenHeads between the heads of one muscle"
            )
        }
    }

    /**
     * Between two adjacent helper stations the skinning interpolates two rigid frames, so it reproduces
     * the straight chord and not the path. This measures how far the authored surface leaves that chord
     * against the [DEVIATION_BUDGET_METRES] the skinning error is allowed to cost.
     */
    @Test
    fun theSurfaceStaysWithinTheHelperChordBudget() {
        var worst = 0.0
        var worstWhere = ""
        for (layer in layers) {
            val frame = restFrame(layer.preset)
            val binds = layer.binds
            for (primitive in layer.asset.primitives) {
                val side = MuscleSide.entries.first { primitive.name.endsWith("_${it.name}") }
                val muscleId = primitive.name.removeSuffix("_${side.name}")
                for (head in 0 until headsIn(primitive)) {
                    val slot = frame.heads.indexOf(MuscleHeadId(muscleId, side, head))
                    require(slot >= 0) { "${primitive.name} head $head is not a slot of this definition" }
                    val stations = binds.stations.map { station -> toAsset(stationFrame(frame, slot, station.toDouble()).first) }
                    for (index in 0 until stations.size - 1) {
                        val from = binds.stations[index].toDouble()
                        val to = binds.stations[index + 1].toDouble()
                        for (ring in 0 until RING_COUNT) {
                            val u = ring.toDouble() / (RING_COUNT - 1)
                            if (u < from - 1e-9 || u > to + 1e-9) continue
                            val centre = centreOf(primitive, head, ring)
                            for (segment in 0 until RING_SEGMENTS) {
                                val vertex = primitive.positions[vertexOf(head, ring, segment)]
                                val radius = distanceTo(vertex, centre)
                                val deviation = abs(distanceToSegment(vertex, stations[index], stations[index + 1]) - radius)
                                if (deviation > worst) {
                                    worst = deviation
                                    worstWhere = "${layer.name} ${primitive.name} head $head, stations $from..$to, ring $ring"
                                }
                            }
                        }
                    }
                }
            }
        }
        println(
            "L5 between-helper surface deviation = ${"%.6f".format(worst)} m " +
                "(${"%.2f".format(worst * 1000)} mm), budget ${"%.2f".format(DEVIATION_BUDGET_METRES * 1000)} mm, at $worstWhere"
        )
        assertTrue(
            "the surface leaves the straight line between adjacent helper stations by $worst m, " +
                "over the $DEVIATION_BUDGET_METRES m budget",
            worst <= DEVIATION_BUDGET_METRES
        )
    }

    /**
     * The sections are drawn inside the body, so the skin must bound every one of them: along a ring
     * vertex's own ray from the ring's centre line, the body has to extend at least as far as the
     * vertex stands. Where a path grazes the skin no section fits at all, and the export collapses
     * that ring to the narrowest face it can draw — so that floor, and nothing wider, is the
     * tolerance this gate carries.
     */
    @Test
    fun everyMuscleVertexStaysShortOfTheSkin() {
        for (layer in layers) {
            val frame = restFrame(layer.preset)
            val skin = layer.skin
            var vertices = 0
            var beyond = 0
            var worst = 0.0
            var worstWhere = ""
            var rings = 0
            var gapRings = 0
            for (primitive in layer.asset.primitives) {
                val side = MuscleSide.entries.first { primitive.name.endsWith("_${it.name}") }
                val muscleId = primitive.name.removeSuffix("_${side.name}")
                for (head in 0 until headsIn(primitive)) {
                    val slot = frame.heads.indexOf(MuscleHeadId(muscleId, side, head))
                    require(slot >= 0) { "${primitive.name} head $head is not a slot of this definition" }
                    for (ring in 0 until RING_COUNT) {
                        // The muscle's own centre line, not the mean of its vertices: a dented ring's
                        // centroid drifts, and a ray cast from it would read a neighbouring part.
                        val centre = centrePoint(frame, slot, ring.toDouble() / (RING_COUNT - 1))
                        val centreAt = floatArrayOf(centre[0].toFloat(), centre[1].toFloat(), centre[2].toFloat())
                        var widest = -1.0
                        var widestVertex = 0
                        for (segment in 0 until RING_SEGMENTS) {
                            val length = distanceTo(primitive.positions[vertexOf(head, ring, segment)], centre)
                            if (length > widest) {
                                widest = length
                                widestVertex = segment
                            }
                        }
                        rings++
                        if (widest > 0.0) {
                            val reach = skin.reach(
                                centreAt,
                                unit(centre, primitive.positions[vertexOf(head, ring, widestVertex)]),
                                SKIN_REACH_METRES
                            )
                            // A gap between two body parts answers `reach` with the whole ray, so this
                            // counts the rings that look out through one rather than through skin.
                            if (reach >= SKIN_REACH_METRES) gapRings++
                        }
                        for (segment in 0 until RING_SEGMENTS) {
                            val vertex = primitive.positions[vertexOf(head, ring, segment)]
                            val length = distanceTo(vertex, centre)
                            if (!(length > 0.0)) {
                                throw AssertionError("${primitive.name} head $head ring $ring vertex $segment sits on its own centre")
                            }
                            val direction = unit(centre, vertex)
                            vertices++
                            // Only the run of surface the vertex could reach matters: a longer ray
                            // cannot make the body end sooner.
                            val room = skin.reach(centreAt, direction, MuscleMeshBuild.SKIN_REACH_METRES) - SKIN_MARGIN
                            val allowed = maxOf(room, MuscleMeshBuild.MIN_MINOR_RADIUS_METRES)
                            val breach = length - allowed.toDouble()
                            if (breach > 0.0) beyond++
                            if (breach > worst) {
                                worst = breach
                                worstWhere = "${primitive.name} head $head ring $ring vertex $segment"
                            }
                        }
                    }
                }
            }
            assertTrue("${layer.name} has no vertex to bound", vertices > 0)
            assertTrue(
                "${layer.name}: $worstWhere stands ${"%.2f".format(worst * 1000)} mm beyond the skin, over the " +
                    "${"%.2f".format(MuscleMeshBuild.MIN_MINOR_RADIUS_METRES * 1000)} mm a collapsed ring needs",
                worst <= MuscleMeshBuild.MIN_MINOR_RADIUS_METRES + 1e-4
            )
            println(
                "L5 ${layer.name} enclosure: $beyond of $vertices vertices reach the skin's floor " +
                    "(${"%.2f".format(worst * 1000)} mm worst), $gapRings of $rings rings look out through a " +
                    "gap between body parts"
            )
        }
    }

    /**
     * Where a belly ends is stated twice — by the atlas' tendon fractions and by the vertex colour that
     * fades into fibre — and the tendon primitive is a third. All three must agree, or the pale ends
     * would be drawn under the belly's matte material and the split would be a decoration.
     */
    @Test
    fun theTendonPrimitiveIsThePaleEndOfEverySection() {
        for (layer in layers) {
            for (primitive in layer.asset.primitives) {
                val muscleId = primitive.name.substringBeforeLast('_')
                val muscle = definition.muscle(muscleId)
                    ?: throw AssertionError("${primitive.name} names no muscle of the atlas")
                val origin = muscle.tendon.originFraction
                val insertion = muscle.tendon.insertionFraction
                assertTrue("${primitive.name} carries no tendon triangle", primitive.tendonIndices.isNotEmpty())

                // Every vertex of a tendon triangle sits at one end of its own head's path.
                val fades = TENDON_FADE_ALLOWANCE
                for (index in primitive.tendonIndices) {
                    val u = primitive.uvs[index][0]
                    assertTrue(
                        "${primitive.name} draws vertex $index (path ${"%.3f".format(u)}) as tendon, " +
                            "outside the $origin/$insertion the atlas authors",
                        u <= origin + fades || u >= 1f - insertion - fades
                    )
                }

                var bellyGreen = 0.0
                var bellyRed = 0.0
                for (index in primitive.bellyIndices) {
                    bellyGreen += primitive.colours[index][1]
                    bellyRed += primitive.colours[index][0]
                }
                var tendonGreen = 0.0
                var tendonRed = 0.0
                for (index in primitive.tendonIndices) {
                    tendonGreen += primitive.colours[index][1]
                    tendonRed += primitive.colours[index][0]
                }
                val belly = primitive.bellyIndices.size
                val tendon = primitive.tendonIndices.size
                assertTrue(
                    "${primitive.name}: the tendon end is not paler than the belly it belongs to",
                    tendonGreen / tendon > bellyGreen / belly + 20.0
                )
                assertTrue(
                    "${primitive.name}: the belly is not red-dominant where its tendon is not",
                    (bellyRed / belly - bellyGreen / belly) > (tendonRed / tendon - tendonGreen / tendon) + 30.0
                )
            }
        }
    }

    /**
     * The rest path's own point at arc fraction [u], in the rig's asset metres: the centre line a ring
     * is built around.
     */
    private fun centrePoint(frame: AnatomyFrame, slot: Int, u: Double): DoubleArray {
        val count = frame.pointCounts[slot]
        val cumulative = DoubleArray(count)
        for (index in 1 until count) cumulative[index] = cumulative[index - 1] + distance(frame, slot, index - 1, index)
        val target = cumulative[count - 1] * u
        var segment = 0
        while (segment < count - 2 && cumulative[segment + 1] < target) segment++
        val span = cumulative[segment + 1] - cumulative[segment]
        val blend = if (span > 0.0) ((target - cumulative[segment]) / span).coerceIn(0.0, 1.0) else 0.0
        val engine = DoubleArray(3) { component ->
            frame.pointComponent(slot, segment, component) +
                (frame.pointComponent(slot, segment + 1, component) - frame.pointComponent(slot, segment, component)) * blend
        }
        return toAsset(engine)
    }

    /** The unit direction from a ring's centre out to one of its vertices. */
    private fun unit(centre: DoubleArray, vertex: FloatArray): FloatArray {
        val dx = vertex[0] - centre[0]
        val dy = vertex[1] - centre[1]
        val dz = vertex[2] - centre[2]
        val length = sqrt(dx * dx + dy * dy + dz * dz)
        return floatArrayOf((dx / length).toFloat(), (dy / length).toFloat(), (dz / length).toFloat())
    }

    /** Whether at least one vertex in the triangle has an influence from a helper in [indices]. */
    private fun influenced(
        primitive: MuscleAsset.Primitive,
        vertex: Int,
        indices: Set<Int>,
        skinJoints: Int
    ): Boolean = primitive.joints[vertex].indices.any { slot ->
        primitive.weights[vertex][slot] > 0f && primitive.joints[vertex][slot] - skinJoints in indices
    }

    /** The helpers whose station interval is a hairpin, as indices within the section's own group. */
    private fun hairpinHelperIndices(section: String, binds: HelperBinds, hairpins: HairpinIntervals): Set<Int> {
        val offset = binds.binds.indexOfFirst { "${it.head.muscleId}_${it.head.side.name}" == section }
        require(offset >= 0) { "$section has no helpers" }
        val out = HashSet<Int>()
        for (range in hairpins.bySection[section].orEmpty()) {
            for (station in hairpins.stationIndexOf(range.start)..hairpins.stationIndexOf(range.endInclusive)) {
                out += offset + station
            }
        }
        return out
    }

    /** How many heads the section's vertices are divided into, each a closed surface of its own. */
    private fun headsIn(primitive: MuscleAsset.Primitive): Int {
        require(primitive.positions.size % VERTICES_PER_HEAD == 0) {
            "${primitive.name} carries ${primitive.positions.size} vertices, not a whole number of heads"
        }
        return primitive.positions.size / VERTICES_PER_HEAD
    }

    private fun vertexOf(head: Int, ring: Int, segment: Int): Int =
        head * VERTICES_PER_HEAD + ring * RING_SEGMENTS + segment

    /** A section's centre line and the widest radius it carries: the tube its rest path is swept into. */
    private class Spacing(val centres: List<DoubleArray>, val widest: Double) {
        fun nearest(other: Spacing): Double {
            var best = Double.MAX_VALUE
            for (left in centres) for (right in other.centres) {
                var sum = 0.0
                for (component in 0..2) {
                    val delta = left[component] - right[component]
                    sum += delta * delta
                }
                best = minOf(best, sum)
            }
            return sqrt(best)
        }
    }

    private fun spacingOf(primitive: MuscleAsset.Primitive): Spacing {
        val centres = ArrayList<DoubleArray>()
        var widest = 0.0
        for (head in 0 until headsIn(primitive)) {
            for (ring in 0 until RING_COUNT) {
                val centre = centreOf(primitive, head, ring)
                centres += centre
                for (segment in 0 until RING_SEGMENTS) {
                    widest = maxOf(widest, distanceTo(primitive.positions[vertexOf(head, ring, segment)], centre))
                }
            }
        }
        return Spacing(centres, widest)
    }

    /** A ring's centre recovered from its own vertices: the eight radial directions cancel. */
    private fun centreOf(primitive: MuscleAsset.Primitive, head: Int, ring: Int): DoubleArray {
        val out = DoubleArray(3)
        for (segment in 0 until RING_SEGMENTS) {
            val vertex = primitive.positions[vertexOf(head, ring, segment)]
            for (component in 0..2) out[component] += vertex[component] / RING_SEGMENTS
        }
        return out
    }

    /** Signed volume by the divergence theorem, over one head's closed surface. */
    private fun volumeOf(primitive: MuscleAsset.Primitive, head: Int): Double {
        val first = head * VERTICES_PER_HEAD
        val last = first + VERTICES_PER_HEAD - 1
        var volume = 0.0
        var triangle = 0
        while (triangle < primitive.indices.size) {
            val a = primitive.indices[triangle]
            if (a !in first..last) {
                triangle += 3
                continue
            }
            val p = primitive.positions[a]
            val q = primitive.positions[primitive.indices[triangle + 1]]
            val r = primitive.positions[primitive.indices[triangle + 2]]
            volume += (
                p[0].toDouble() * (q[1].toDouble() * r[2] - q[2].toDouble() * r[1]) -
                    p[1].toDouble() * (q[0].toDouble() * r[2] - q[2].toDouble() * r[0]) +
                    p[2].toDouble() * (q[0].toDouble() * r[1] - q[1].toDouble() * r[0])
                ) / 6.0
            triangle += 3
        }
        return volume
    }

    private fun trianglesOf(primitive: MuscleAsset.Primitive): List<Triangle> {
        val out = ArrayList<Triangle>(primitive.indices.size / 3)
        var triangle = 0
        while (triangle < primitive.indices.size) {
            val indices = intArrayOf(
                primitive.indices[triangle],
                primitive.indices[triangle + 1],
                primitive.indices[triangle + 2]
            )
            out += Triangle(indices, indices.map { primitive.positions[it] })
            triangle += 3
        }
        return out
    }

    private fun distanceTo(point: FloatArray, centre: DoubleArray): Double {
        var sum = 0.0
        for (component in 0..2) {
            val delta = point[component] - centre[component]
            sum += delta * delta
        }
        return sqrt(sum)
    }

    private fun distanceToSegment(point: FloatArray, from: DoubleArray, to: DoubleArray): Double {
        var lengthSquared = 0.0
        var along = 0.0
        for (component in 0..2) {
            val edge = to[component] - from[component]
            lengthSquared += edge * edge
            along += (point[component] - from[component]) * edge
        }
        val t = if (lengthSquared > 0.0) (along / lengthSquared).coerceIn(0.0, 1.0) else 0.0
        var sum = 0.0
        for (component in 0..2) {
            val delta = point[component] - (from[component] + (to[component] - from[component]) * t)
            sum += delta * delta
        }
        return sqrt(sum)
    }

    private fun magnitude(v: FloatArray): Double = sqrt(v[0].toDouble() * v[0] + v[1].toDouble() * v[1] + v[2].toDouble() * v[2])

    private fun crosses(first: Triangle, second: Triangle): Boolean = first.crosses(second)

    /**
     * One triangle of a section's surface, with the box and the plane-interval test the overlap check
     * needs. Two triangles that only touch along a face or a corner are not a crossing, which is why
     * the shared chord must be longer than [INTERSECTION_EPSILON].
     */
    private class Triangle(val indices: IntArray, val corners: List<FloatArray>) {

        private val lo = DoubleArray(3) { axis -> corners.minOf { it[axis].toDouble() } }
        private val hi = DoubleArray(3) { axis -> corners.maxOf { it[axis].toDouble() } }

        fun overlaps(other: Triangle): Boolean {
            for (axis in 0..2) if (lo[axis] > other.hi[axis] || other.lo[axis] > hi[axis]) return false
            return true
        }

        fun sharesVertexWith(other: Triangle): Boolean = indices.any { other.indices.contains(it) }

        /** Möller's plane interval: both planes are straddled and the two chords on their line overlap. */
        fun crosses(other: Triangle): Boolean {
            val normalOfOther = unitNormalOf(other) ?: return false
            val firstSide = side(corners, other.corners[0], normalOfOther)
            if (firstSide.all { it > INTERSECTION_EPSILON } || firstSide.all { it < -INTERSECTION_EPSILON }) return false
            val normalOfThis = unitNormalOf(this) ?: return false
            val secondSide = side(other.corners, corners[0], normalOfThis)
            if (secondSide.all { it > INTERSECTION_EPSILON } || secondSide.all { it < -INTERSECTION_EPSILON }) return false
            val axis = normalOfThis cross normalOfOther ?: return false
            val mine = chordOn(corners, firstSide, axis) ?: return false
            val theirs = chordOn(other.corners, secondSide, axis) ?: return false
            return minOf(mine[1], theirs[1]) - maxOf(mine[0], theirs[0]) > INTERSECTION_EPSILON
        }

        private fun unitNormalOf(triangle: Triangle): DoubleArray? {
            val a = triangle.corners[0]
            val b = triangle.corners[1]
            val c = triangle.corners[2]
            val u = DoubleArray(3) { b[it].toDouble() - a[it] }
            val v = DoubleArray(3) { c[it].toDouble() - a[it] }
            val normal = u cross v ?: return null
            val length = sqrt(normal[0] * normal[0] + normal[1] * normal[1] + normal[2] * normal[2])
            if (!(length > INTERSECTION_EPSILON)) return null
            return DoubleArray(3) { normal[it] / length }
        }

        private fun side(points: List<FloatArray>, origin: FloatArray, normal: DoubleArray): DoubleArray =
            DoubleArray(3) { index ->
                (0..2).sumOf { (points[index][it] - origin[it]) * normal[it] }
            }

        /** Where the plane cuts the triangle, projected on the line both planes share. */
        private fun chordOn(points: List<FloatArray>, distances: DoubleArray, axis: DoubleArray): DoubleArray? {
            val crossings = ArrayList<Double>(2)
            for (index in 0..2) {
                val next = (index + 1) % 3
                if (distances[index] * distances[next] >= 0.0) continue
                val t = distances[index] / (distances[index] - distances[next])
                crossings += (0..2).sumOf { component ->
                    (points[index][component] + (points[next][component] - points[index][component]) * t) * axis[component]
                }
            }
            if (crossings.size < 2) return null
            return doubleArrayOf(crossings.minOrNull()!!, crossings.maxOrNull()!!)
        }

        private infix fun DoubleArray.cross(other: DoubleArray): DoubleArray? {
            val out = doubleArrayOf(
                this[1] * other[2] - this[2] * other[1],
                this[2] * other[0] - this[0] * other[2],
                this[0] * other[1] - this[1] * other[0]
            )
            val length = sqrt(out[0] * out[0] + out[1] * out[1] + out[2] * out[2])
            if (!(length > INTERSECTION_EPSILON)) return null
            return DoubleArray(3) { out[it] / length }
        }
    }

    private data class HairpinIntervals(
        val bySection: Map<String, List<ClosedFloatingPointRange<Double>>>,
        val stations: JSONArray
    ) {
        fun stationIndexOf(station: Double): Int =
            (0 until stations.length()).first { stations.getDouble(it) == station }
    }

    /**
     * The section and helper-station intervals whose rest path turns by more than a right angle — the
     * only places a swept tube can fold. Read from the manifest's own basis, so the exemption is a
     * property of the anatomy and not a list of names.
     */
    private fun hairpinIntervals(layer: MuscleLayer): HairpinIntervals {
        val document = manifest()
        val helpers = document.getJSONArray("helpers")
        val groups = LinkedHashMap<String, MutableList<JSONObject>>()
        for (index in 0 until helpers.length()) {
            val helper = helpers.getJSONObject(index)
            if (helper.getString("layer") != layer.name) continue
            val key = helper.getString("muscleId") + "_" + helper.getString("side")
            groups.getOrPut(key) { ArrayList() } += helper
        }
        val out = LinkedHashMap<String, MutableList<ClosedFloatingPointRange<Double>>>()
        for ((key, list) in groups) {
            for (index in 0 until list.size - 1) {
                val first = list[index].getJSONArray("basis").getJSONArray(1)
                val second = list[index + 1].getJSONArray("basis").getJSONArray(1)
                val dot = (0 until 3).sumOf { component -> first.getDouble(component) * second.getDouble(component) }
                if (Math.toDegrees(Math.acos(dot.coerceIn(-1.0, 1.0))) > HAIRPIN_DEGREES) {
                    out.getOrPut(key) { ArrayList() } +=
                        list[index].getDouble("station")..list[index + 1].getDouble("station")
                }
            }
        }
        return HairpinIntervals(out, document.getJSONArray("stations"))
    }

    @Test
    fun eachPartitionIsTheWritersOwnCountAndTheGateRefusesOneOver() {
        val skin = atlas.skinJoints
        assertEquals("the atlas is the sum of its partitions", atlas.helperCount, atlas.partitions.sumOf { it.helperCount })
        for (partition in atlas.partitions) {
            assertEquals(
                "${partition.layer}'s palette is the writer's own count",
                partition.palette,
                HelperBindManifest.requireWithinPalette(skin, partition.helperCount, partition.layer)
            )
            assertTrue(
                "${partition.layer} must fit the renderable",
                partition.palette <= HelperBindManifest.PALETTE_LIMIT
            )
        }

        // The budget exactly is bindable and one joint over is not, so an off-by-one gate cannot ship.
        val budget = HelperBindManifest.PALETTE_LIMIT
        assertEquals(budget, HelperBindManifest.requireWithinPalette(skin, budget - skin))
        assertThrows(IllegalArgumentException::class.java) {
            HelperBindManifest.requireWithinPalette(skin, budget - skin + 1)
        }
    }

    @Test
    fun aNonFiniteRestLengthIsRefusedBeforeItReachesTheJson() {
        for (bad in doubleArrayOf(Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, Double.NaN)) {
            assertThrows("$bad passes a bare `> 0` rest length", IllegalArgumentException::class.java) {
                HelperBindManifest.requireRestLength("rectus_abdominis_A_0", bad)
            }
            assertThrows("$bad would be written as JSON no reader accepts", IllegalArgumentException::class.java) {
                HelperBindManifest.number(bad)
            }
        }
        val zero = assertThrows(IllegalArgumentException::class.java) {
            HelperBindManifest.requireRestLength("rectus_abdominis_A_0", 0.0)
        }
        assertTrue("a zero-length head must be refused, not sampled: ${zero.message}", zero.message?.contains("zero-length") == true)
    }

    private fun restFrame(): AnatomyFrame {
        val solver = AnatomySolver(definition, skeleton, scale.toDouble(), restPose)
        val frame = AnatomyFrame.of(definition)
        return solver.solve(restPose, frame)
    }

    /**
     * The rest frame a preset's pair was sculpted on: the same atlas, solved on the stance that
     * body binds in. The monk's arms stand 41 degrees abducted, so its sections cannot be measured
     * against the arms-down frame the shared manifest describes.
     */
    private fun restFrame(preset: CharacterPreset): AnatomyFrame {
        val bind = preset.bindDefinition
        val pose = AnatomyPoseFixture.bindPose(bind)
        val solver = AnatomySolver(definition, bind, X1Bind.unitsPerMetre(bind).toDouble(), pose)
        val frame = AnatomyFrame.of(definition)
        return try {
            solver.solve(pose, frame)
        } finally {
            solver.close()
        }
    }

    private fun slotOf(frame: AnatomyFrame, helper: JSONObject): Int {
        val id = MuscleHeadId(
            helper.getString("muscleId"),
            MuscleSide.valueOf(helper.getString("side")),
            helper.getInt("headIndex")
        )
        val slot = frame.heads.indexOf(id)
        assertTrue("$id is not a slot of this definition", slot >= 0)
        return slot
    }

    /**
     * The engine-space point and unit tangent at [station] of [slot]'s polyline, by arc length: the
     * exporter's own sample, before it converts the pair into the rig's space.
     */
    private fun stationFrame(frame: AnatomyFrame, slot: Int, station: Double): Pair<DoubleArray, DoubleArray> {
        val count = frame.pointCounts[slot]
        val cumulative = DoubleArray(count)
        for (index in 1 until count) cumulative[index] = cumulative[index - 1] + distance(frame, slot, index - 1, index)
        val target = cumulative[count - 1] * station
        var segment = 0
        while (segment < count - 2 && cumulative[segment + 1] < target) segment++
        val span = cumulative[segment + 1] - cumulative[segment]
        val u = if (span > 0.0) ((target - cumulative[segment]) / span).coerceIn(0.0, 1.0) else 0.0
        val point = DoubleArray(3) { component ->
            val from = frame.pointComponent(slot, segment, component).toDouble()
            val to = frame.pointComponent(slot, segment + 1, component).toDouble()
            from + (to - from) * u
        }
        var tangent = DoubleArray(3) { component ->
            (frame.pointComponent(slot, segment + 1, component) - frame.pointComponent(slot, segment, component)).toDouble()
        }
        if (!(magnitude(tangent) > 0.0)) {
            tangent = DoubleArray(3) { component ->
                (frame.pointComponent(slot, count - 1, component) - frame.pointComponent(slot, 0, component)).toDouble()
            }
        }
        val length = magnitude(tangent)
        if (length > 0.0) for (component in 0..2) tangent[component] /= length
        return point to tangent
    }

    /** Engine units → the rig's asset metres, `B⁻¹ · p / unitsPerMetre`. */
    private fun toAsset(engine: DoubleArray): DoubleArray {
        val out = FloatArray(3)
        X1Bind.toAssetInto(Vector3(engine[0].toFloat(), engine[1].toFloat(), engine[2].toFloat()), scale, out)
        return doubleArrayOf(out[0].toDouble(), out[1].toDouble(), out[2].toDouble())
    }

    /** A direction on the rig's axes, unscaled: how the exporter rotates a basis axis. */
    private fun toAssetDirection(engine: DoubleArray): DoubleArray {
        val direction = X1Bind.toAssetDirection(Vector3(engine[0].toFloat(), engine[1].toFloat(), engine[2].toFloat()))
        return doubleArrayOf(direction.x.toDouble(), direction.y.toDouble(), direction.z.toDouble())
    }

    /** `[minX, minY, minZ, maxX, maxY, maxZ]` of [path]'s skinned body, read from the GLB's accessors. */
    private fun bodyEnvelope(path: String = RIG): DoubleArray {
        val buffer = ByteBuffer.wrap(File("src/main/assets/$path").readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        buffer.int // magic
        buffer.int // version
        buffer.int // total length
        val jsonLength = buffer.int
        buffer.int // chunk type: JSON
        val json = ByteArray(jsonLength).also { buffer.get(it) }
        val root = JSONObject(String(json, Charsets.UTF_8))
        val accessors = root.getJSONArray("accessors")

        val min = doubleArrayOf(Double.MAX_VALUE, Double.MAX_VALUE, Double.MAX_VALUE)
        val max = doubleArrayOf(-Double.MAX_VALUE, -Double.MAX_VALUE, -Double.MAX_VALUE)
        var skinnedPrimitives = 0
        val meshes = root.getJSONArray("meshes")
        for (mesh in 0 until meshes.length()) {
            val primitives = meshes.getJSONObject(mesh).getJSONArray("primitives")
            for (index in 0 until primitives.length()) {
                val attributes = primitives.getJSONObject(index).getJSONObject("attributes")
                if (!attributes.has("JOINTS_0")) continue
                val bounds = accessors.getJSONObject(attributes.getInt("POSITION"))
                for (component in 0..2) {
                    min[component] = minOf(min[component], bounds.getJSONArray("min").getDouble(component))
                    max[component] = maxOf(max[component], bounds.getJSONArray("max").getDouble(component))
                }
                skinnedPrimitives++
            }
        }
        assertTrue("the rig has no skinned primitive to bound", skinnedPrimitives > 0)
        return doubleArrayOf(min[0], min[1], min[2], max[0], max[1], max[2])
    }

    private fun distance(expected: DoubleArray, actual: JSONArray): Double {
        var sum = 0.0
        for (component in 0..2) {
            val delta = expected[component] - actual.getDouble(component)
            sum += delta * delta
        }
        return sqrt(sum)
    }

    private fun distance(frame: AnatomyFrame, slot: Int, from: Int, to: Int): Double {
        var sum = 0.0
        for (component in 0..2) {
            val delta = (frame.pointComponent(slot, to, component) - frame.pointComponent(slot, from, component)).toDouble()
            sum += delta * delta
        }
        return sqrt(sum)
    }

    private fun magnitude(v: DoubleArray): Double = sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2])

    private fun magnitude(v: List<Double>): Double = sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2])

    private fun dot(a: List<Double>, b: List<Double>): Double = a[0] * b[0] + a[1] * b[1] + a[2] * b[2]

    private fun determinant(m: List<List<Double>>): Double =
        m[0][0] * (m[1][1] * m[2][2] - m[1][2] * m[2][1]) -
            m[0][1] * (m[1][0] * m[2][2] - m[1][2] * m[2][0]) +
            m[0][2] * (m[1][0] * m[2][1] - m[1][1] * m[2][0])

    private fun manifest(): JSONObject = JSONObject(File(MANIFEST).readText())

    /** `cross(b - a, c - a)`: twice the area normal of a triangle, in the winding order given. */
    private fun cross(a: FloatArray, b: FloatArray, c: FloatArray): FloatArray = floatArrayOf(
        (b[1] - a[1]) * (c[2] - a[2]) - (b[2] - a[2]) * (c[1] - a[1]),
        (b[2] - a[2]) * (c[0] - a[0]) - (b[0] - a[0]) * (c[2] - a[2]),
        (b[0] - a[0]) * (c[1] - a[1]) - (b[1] - a[1]) * (c[0] - a[0])
    )

    /**
     * The skinned muscle asset read straight from its GLB chunks: joint order, inverse binds, and one
     * primitive's attributes per section. Nothing here trusts the generator's own claims.
     */
    private class MuscleAsset(file: File) {

        private val root: JSONObject
        private val bin: ByteBuffer
        private val accessors: JSONArray
        private val views: JSONArray

        val rig: GltfRig
        val joints: List<Int>
        val inverseBinds: List<FloatArray>
        val primitives: List<Primitive>

        init {
            val bytes = file.readBytes()
            rig = GltfRig.parse(bytes)
            val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            buffer.int // magic
            buffer.int // version
            buffer.int // total length
            val jsonLength = buffer.int
            buffer.int // chunk type: JSON
            root = JSONObject(String(ByteArray(jsonLength).also { buffer.get(it) }, Charsets.UTF_8))
            var binChunk = ByteBuffer.allocate(0)
            while (buffer.remaining() >= 8) {
                val length = buffer.int
                val type = buffer.int
                if (length < 0 || length > buffer.remaining()) break
                val chunk = ByteArray(length).also { buffer.get(it) }
                if (type == 0x004E4942) binChunk = ByteBuffer.wrap(chunk).order(ByteOrder.LITTLE_ENDIAN)
            }
            bin = binChunk
            accessors = root.getJSONArray("accessors")
            views = root.getJSONArray("bufferViews")
            val skin = root.getJSONArray("skins").getJSONObject(0)
            joints = skin.getJSONArray("joints").let { array -> (0 until array.length()).map { array.getInt(it) } }
            inverseBinds = matrices(skin.getInt("inverseBindMatrices"))

            val meshes = root.getJSONArray("meshes")
            primitives = (0 until meshes.length()).map { index ->
                val mesh = meshes.getJSONObject(index)
                val declared = mesh.getJSONArray("primitives")
                val attributes = declared.getJSONObject(0).getJSONObject("attributes")
                // The belly is the first primitive and the tendon ends the second; the geometric
                // gates run over both, because a section is whatever the renderer draws for it.
                val belly = ints(declared.getJSONObject(0).getInt("indices"))
                val tendon = if (declared.length() > 1) ints(declared.getJSONObject(1).getInt("indices")) else IntArray(0)
                Primitive(
                    name = mesh.getString("name"),
                    positions = vectors(attributes.getInt("POSITION"), 3),
                    normals = vectors(attributes.getInt("NORMAL"), 3),
                    tangents = vectors(attributes.getInt("TANGENT"), 4),
                    joints = shorts(attributes.getInt("JOINTS_0"), 4),
                    weights = vectors(attributes.getInt("WEIGHTS_0"), 4),
                    uvs = vectors(attributes.getInt("TEXCOORD_0"), 2),
                    colours = bytes(attributes.getInt("COLOR_0"), 4),
                    bellyIndices = belly,
                    tendonIndices = tendon,
                    indices = belly + tendon
                )
            }
        }

        val sectionNames: List<String> get() = primitives.map { it.name }

        /** A helper's bind position, recovered from its inverse bind rather than from the file's claims. */
        fun bindOf(inverseBind: FloatArray): DoubleArray = doubleArrayOf(
            -(inverseBind[0] * inverseBind[12] + inverseBind[1] * inverseBind[13] + inverseBind[2] * inverseBind[14]).toDouble(),
            -(inverseBind[4] * inverseBind[12] + inverseBind[5] * inverseBind[13] + inverseBind[6] * inverseBind[14]).toDouble(),
            -(inverseBind[8] * inverseBind[12] + inverseBind[9] * inverseBind[13] + inverseBind[10] * inverseBind[14]).toDouble()
        )

        private fun layout(accessorIndex: Int): Triple<Int, Int, Int> {
            val accessor = accessors.getJSONObject(accessorIndex)
            val view = views.getJSONObject(accessor.getInt("bufferView"))
            val components = when (accessor.getString("type")) {
                "SCALAR" -> 1
                "VEC2" -> 2
                "VEC3" -> 3
                "VEC4" -> 4
                "MAT4" -> 16
                else -> error("unexpected accessor type")
            }
            val width = when (accessor.getInt("componentType")) {
                5126 -> 4
                5121 -> 1
                5123 -> 2
                5125 -> 4
                else -> error("unexpected component type")
            }
            val base = view.optInt("byteOffset", 0) + accessor.optInt("byteOffset", 0)
            return Triple(base, accessor.getInt("count"), components * width)
        }

        private fun matrices(accessorIndex: Int): List<FloatArray> {
            val (base, count, stride) = layout(accessorIndex)
            return (0 until count).map { index ->
                FloatArray(16) { entry -> bin.getFloat(base + index * stride + entry * 4) }
            }
        }

        private fun vectors(accessorIndex: Int, components: Int): List<FloatArray> {
            val (base, count, stride) = layout(accessorIndex)
            return (0 until count).map { index ->
                FloatArray(components) { entry -> bin.getFloat(base + index * stride + entry * 4) }
            }
        }

        private fun shorts(accessorIndex: Int, components: Int): List<IntArray> {
            val (base, count, stride) = layout(accessorIndex)
            return (0 until count).map { index ->
                IntArray(components) { entry -> bin.getShort(base + index * stride + entry * 2).toInt() and 0xFFFF }
            }
        }

        private fun bytes(accessorIndex: Int, components: Int): List<IntArray> {
            val (base, count, stride) = layout(accessorIndex)
            return (0 until count).map { index ->
                IntArray(components) { entry -> bin.get(base + index * stride + entry).toInt() and 0xFF }
            }
        }

        private fun ints(accessorIndex: Int): IntArray {
            val (base, count, stride) = layout(accessorIndex)
            return IntArray(count) { index -> bin.getInt(base + index * stride) }
        }

        class Primitive(
            val name: String,
            val positions: List<FloatArray>,
            val normals: List<FloatArray>,
            val tangents: List<FloatArray>,
            val joints: List<IntArray>,
            val weights: List<FloatArray>,
            /** Path fraction and ring fraction per vertex. */
            val uvs: List<FloatArray>,
            /** Four normalized bytes per vertex: the authored belly-to-tendon blend. */
            val colours: List<IntArray>,
            val bellyIndices: IntArray,
            val tendonIndices: IntArray,
            /** Both ranges, the belly first: what the section draws, whatever material draws it. */
            val indices: IntArray
        )
    }

    private companion object {
        const val ASSET = "src/main/assets/anatomy/anatomy_v1.json"
        const val MANIFEST = "src/main/assets/anatomy/helpers_v1.json"
        const val DIR = "src/main/assets/characters"
        /** The default preset's skin: the shared rig contract is measured against it first. */
        val RIG = CharacterPreset.DEFAULT.bodyAssetPath

        /** A turn this sharp between two helper stations folds any tube of the muscle's own radius. */
        const val HAIRPIN_DEGREES = 90.0

        /** Total folded area one layer's hairpins may cost: it disappears with the authored asset. */
        const val FOLDED_AREA_SQUARE_METRES = 5e-5
        const val TOLERANCE_METRES = 1e-3
        const val STATIONS = 4

        /** The bound the between-helper skinning error may reach: the widest radius the definition authors. */
        const val DEVIATION_BUDGET_METRES = 0.024

        /** Vertices around the path; the exporter's own ring, mirrored here as the section's contract. */
        const val RING_SEGMENTS = 12

        /** Rings per head, so a belly's contour and its two tendon tapers interpolate rather than cut. */
        const val RING_COUNT = 17

        /** How far a ring's own ray looks for the skin before a gap between body parts explains it. */
        const val SKIN_REACH_METRES = MuscleMeshBuild.SKIN_REACH_METRES

        /** The two capped ends a head adds to its rings. */
        const val VERTICES_PER_HEAD = RING_COUNT * RING_SEGMENTS + 2

        /** A weight sum may drift by this much before the skin starts pulling the surface. */
        const val WEIGHT_SUM_TOLERANCE = 1e-4

        /** The colour fade into the tendon that the atlas' fractions bound from either side. */
        const val TENDON_FADE_ALLOWANCE = 0.03f

        /** Clearance the export keeps between a muscle vertex and the skin it must stay inside. */
        const val SKIN_MARGIN = 0.0015f

        /** Two triangles must share this much chord before they count as crossing, not touching. */
        const val INTERSECTION_EPSILON = 1e-9
    }
}
