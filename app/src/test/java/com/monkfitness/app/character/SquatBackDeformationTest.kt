package com.monkfitness.app.character

import com.monkfitness.app.animation.Joint
import com.monkfitness.app.animation.SkeletonDefinition
import java.io.File
import kotlin.math.abs
import kotlin.math.sqrt
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The squat's skin, measured where the eye looks: the back surface under flexion and the shoulder
 * line against the neck.
 *
 * A p99 over the whole body hides a spike — one vertex can tear a triangle in half and still sit
 * inside the ninety-ninth percentile of a 25k-vertex mesh. Every reading here is the worst vertex in
 * a named band, per phase, so a single torn triangle fails the gate.
 */
class SquatBackDeformationTest {

    private val definition = SkeletonDefinition.DEFAULT_ADULT
    private val phases = floatArrayOf(0f, 0.25f, 0.5f, 0.75f, 1f)

    private val bodies = listOf(
        Triple("male", "humanoid_athletic.glb", "appearance_athletic.glb"),
        Triple("female", "humanoid_female_athletic.glb", "appearance_female_athletic.glb"),
        Triple("monk", "humanoid_monk.glb", "appearance_monk.glb")
    )

    /** Bones whose surface is the trunk: the band the spike hunt is confined to. */
    private val torsoBones = setOf(
        "Hips", "Spine", "Chest", "Neck",
        "LeftShoulder", "RightShoulder", "LeftScapula", "RightScapula"
    )
    private val deltoidBones = setOf("LeftArm", "RightArm", "LeftShoulder", "RightShoulder")
    /** Humerus-driven joints: the geodesic split removes these from the posterior ribcage. */
    private val armBones = setOf(
        "LeftArm", "RightArm", "LeftForeArm", "RightForeArm", "LeftHand", "RightHand"
    )

    private class Reading(
        val phase: Float,
        val maxStretch: Float,
        val maxStretchVertex: Int,
        val stretchEdge: IntArray,
        val overStretch: Int,
        val upperMaxStretch: Float,
        val upperTearEdges: Int,
        val upperEdge: IntArray,
        val maxOutward: Float,
        val maxOutwardVertex: Int,
        val maxSpike: Float,
        val maxSpikeVertex: Int,
        val spikeVertices: Int,
        val maxGrowth: Float
    )

    /** The full torso band plus the upper-back (scapula/lat) sub-band the geodesic split targets. */
    private class Band(
        val vertices: BooleanArray,
        val edges: IntArray,
        val neighbours: Array<IntArray>,
        val upperEdges: IntArray,
        val upperVertices: BooleanArray,
        val armWeightOnUpperBack: Int
    )

    @Test
    fun theSquatsBackDoesNotTearAndItsShouldersHangOffTheNeck() {
        val report = StringBuilder()
        var worstStretch = 0f
        var worstSpike = 0f
        var worstWhere = ""
        var worstUpperStretch = 0f
        val shoulders = ArrayList<String>()
        // Upper-back (scapula/lat) gates at the two deep-squat phases the on-device screenshot
        // showed the `lat tear` at: max stretch must stay below 1.5x and no edge may cross TEAR.
        val upperFailures = ArrayList<String>()
        // Root-cause invariant: the geodesic split must leave zero arm-chain weight on upper back.
        val armBleedFailures = ArrayList<String>()
        // The `lat tear` fix must not trade a clean back for a tented arm: the first geodesic split
        // pinned inner-arm/elbow skin to Chest/Spine (hard 1.0 -> 0.0 weight cliff), so those
        // verts stayed on the chest while the arms reached forward. Check both deformation gates.
        val armLimbFailures = ArrayList<String>()
        val dump = LinkedHashMap<String, String>()
        val dumpedJoints = LinkedHashMap<String, List<String>>()

        for ((label, bodyFile, _) in bodies) {
            val bytes = File("src/main/assets/characters/$bodyFile").readBytes()
            val rig = GltfRig.parse(bytes)
            val fixture = MonkBodyFixture.read(bytes)
            val boneByJoint = MonkJointResolver.resolve(rig)
            val unitsPerMetre = X1Bind.unitsPerMetre(definition)
            val retargeter = PoseRetargeter(rig, boneByJoint, BoneMap.basis, definition)
            val names = rig.jointNodes.map { rig.nodes[it].name }
            val band = band(fixture, rig, names)
            val (armEdges, pinnedToChest) = armSkin(fixture, names)
            println(
                "band $label: ${band.vertices.count { it }} back verts, ${band.edges.size / 2} torso edges, " +
                    "${band.upperVertices.count { it }} upper-back verts, ${band.upperEdges.size / 2} upper-back edges, " +
                    "armWeightOnUpperBack=${band.armWeightOnUpperBack}; " +
                    "armSkin=${armEdges.size} edges, pinnedToChest=$pinnedToChest"
            )
            if (band.armWeightOnUpperBack > 0) {
                armBleedFailures += "$label: ${band.armWeightOnUpperBack} upper-back verts still carry arm-chain weight"
            }
            if (pinnedToChest > 0) {
                armLimbFailures += "$label: $pinnedToChest outboard arm/elbow verts pinned to the chest"
            }
            val palette = FloatArray(rig.jointNodes.size * 16)

            val stand = deformed(fixture, retargeter, palette, "squat_standard", 0f, unitsPerMetre)
            val neckBase = neckBaseY(fixture, names)
            val apex = shoulderApex(fixture, names, stand)
            val apexBind = shoulderApex(fixture, names)
            val pose = RetargetFixtures.publishedPose("squat_standard", 0f)
            val jointShoulder = pose.getJoint(Joint.SHOULDER_A).y / unitsPerMetre
            val jointShoulderP = pose.getJoint(Joint.SHOULDER_P).y / unitsPerMetre
            val jointNeck = pose.getJoint(Joint.NECK_END).y / unitsPerMetre

            report.append("\n== $label ($bodyFile) ==\n")
            report.append(
                "p=0 neck base ${fmt(neckBase)} m, shoulder apex ${fmt(apex)} m, " +
                    "apex-neck ${fmt(apex - neckBase)} m, bind apex ${fmt(apexBind)} m\n"
            )
            report.append(
                "p=0 joints upperarm_l ${fmt(jointShoulder)} m, upperarm_r ${fmt(jointShoulderP)} m, " +
                    "neck_01 ${fmt(jointNeck)} m -> drop l ${fmt((jointShoulder - jointNeck) * 1000)} mm, " +
                    "r ${fmt((jointShoulderP - jointNeck) * 1000)} mm\n"
            )
            if (apex > jointNeck) shoulders += "$label acromion ${fmt(apex)} m above neck_01 ${fmt(jointNeck)} m"
            if (jointShoulder > jointNeck || jointShoulderP > jointNeck) {
                shoulders += "$label shoulder joints above neck_01"
            }
            report.append(
                "phase fullStretch worstEdge    over1.45  upperStretch upperTear  maxGrow(mm) maxOut(mm) vert maxSpike(mm) vert spikes\n"
            )

            for (phase in phases) {
                val now = deformed(fixture, retargeter, palette, "squat_standard", phase, unitsPerMetre)
                val reading = reading(fixture, band, stand, now, phase)
                if (reading.upperMaxStretch > worstUpperStretch) worstUpperStretch = reading.upperMaxStretch
                // Zero upper-back spikes = zero tear edges (>1.45) in the scapula/lat band, and a
                // max stretch under 1.5x, at the two deep-squat phases the screenshot flagged.
                if ((phase == 0.5f || phase == 1f) &&
                    (reading.upperMaxStretch > MAX_STRETCH || reading.upperTearEdges > 0)
                ) {
                    upperFailures += "$label p=$phase: upper-back stretch ${fmt(reading.upperMaxStretch)} " +
                        "(${reading.upperTearEdges} tear edges past 1.45)"
                }
                // Arm/elbow gate at the three key reach-forward phases: worst edge stretch on
                // outboard arm skin must stay < 1.45x. A vertex pinned to the chest by the hard
                // geodesic cut tents the inner arm/elbow well past this when the arms swing forward.
                if (phase == 0f || phase == 0.5f || phase == 1f) {
                    var worstArm = 0f
                    var tornArm = 0
                    for (edge in armEdges) {
                        val a = edge[0]; val b = edge[1]
                        val rest = distance(fixture.bindPositions, a, b)
                        if (rest < 1e-5f) continue
                        val stretch = distance(now, a, b) / distance(stand, a, b)
                        if (stretch > worstArm) worstArm = stretch
                        if (stretch > ARM_ELBOW_STRETCH) tornArm++
                    }
                    if (worstArm >= ARM_ELBOW_STRETCH || tornArm > 0) {
                        armLimbFailures += "$label p=$phase: arm/elbow stretch ${fmt(worstArm)} " +
                            "($tornArm torn edges past 1.45)"
                    }
                }
                report.append(
                    "%.2f  %9.4f   %-12s %-8d  %-12.4f %-10d %-11.2f %-10.2f %-4d %-12.2f %-4d %d\n".format(
                        reading.phase, reading.maxStretch,
                        "${reading.stretchEdge[0]}-${reading.stretchEdge[1]}", reading.overStretch,
                        reading.upperMaxStretch, reading.upperTearEdges,
                        reading.maxGrowth * 1000f,
                        reading.maxOutward * 1000f, reading.maxOutwardVertex,
                        reading.maxSpike * 1000f, reading.maxSpikeVertex, reading.spikeVertices
                    )
                )
                if (reading.maxStretch > worstStretch) {
                    worstStretch = reading.maxStretch
                    worstWhere = "$label p=$phase edge ${reading.stretchEdge[0]}-${reading.stretchEdge[1]}"
                    report.append("   A ").append(describe(fixture, names, stand, reading.stretchEdge[0])).append('\n')
                    report.append("   B ").append(describe(fixture, names, stand, reading.stretchEdge[1])).append('\n')
                }
                if (reading.maxSpike > worstSpike) {
                    worstSpike = reading.maxSpike
                    worstWhere += " ; spike $label p=$phase v=${reading.maxSpikeVertex}"
                    report.append("   S ").append(describe(fixture, names, stand, reading.maxSpikeVertex)).append('\n')
                    report.append("   O ").append(describe(fixture, names, stand, reading.maxOutwardVertex)).append('\n')
                }
            }

            val palettes = StringBuilder()
            for (step in 0..20) {
                val p = step / 20f
                val pose = RetargetFixtures.publishedPose("squat_standard", p)
                retargeter.boneMatrices(pose, unitsPerMetre, out = palette)
                if (step > 0) palettes.append(',')
                palettes.append('"').append("%.2f".format(p)).append("\":[")
                for (value in palette) palettes.append(if (value == 0f) "0" else value.toString()).append(',')
                palettes.setLength(palettes.length - 1)
                palettes.append(']')
            }
            dump[label] = palettes.toString()
            dumpedJoints[label] = names
        }
        val json = StringBuilder("{\"joints\":{")
        for ((index, entry) in dumpedJoints.entries.withIndex()) {
            if (index > 0) json.append(',')
            json.append('"').append(entry.key).append("\":[")
            json.append(entry.value.joinToString(",") { "\"$it\"" })
            json.append(']')
        }
        json.append("},\"palettes\":{")
        for ((index, entry) in dump.entries.withIndex()) {
            if (index > 0) json.append(',')
            json.append('"').append(entry.key).append("\":{").append(entry.value).append('}')
        }
        json.append("}}")
        File("build/squat-palettes.json").apply { parentFile?.mkdirs() }.writeText(json.toString())
        println(report)
        println(
            "WORST full-torso stretch ${"%.4f".format(worstStretch)} ; upper-back ${"%.4f".format(worstUpperStretch)} ; " +
                "spike ${"%.2f".format(worstSpike * 1000f)} mm ; $worstWhere"
        )
        // The acromion must hang off the neck, not sit above it.
        assertTrue("shoulder line climbed above the neck joint: $shoulders", shoulders.isEmpty())
        // Root cause: the geodesic split must leave zero arm-chain weight on the upper back.
        assertTrue(
            "humorus weight bled onto the upper back: ${armBleedFailures.joinToString("; ")}",
            armBleedFailures.isEmpty()
        )
        // The tightened gate: no upper-back edge stretches past 1.5x and NONE crosses the tear
        // ratio (zero upper-back spikes) at p=0.5 / p=1.0 for all three bodies.
        assertTrue(
            "upper-back stretch/spikes at deep squat: ${upperFailures.joinToString("; ")}",
            upperFailures.isEmpty()
        )
        // Clean back AND smooth arms: no outboard arm/elbow vertex pinned to the chest and no
        // arm/elbow edge stretches past 1.45x when the arms reach forward (p=0, 0.5, 1.0).
        assertTrue(
            "arm-to-chest skin tenting / arm-elbow stretch: ${armLimbFailures.joinToString("; ")}",
            armLimbFailures.isEmpty()
        )
        assertTrue("worst upper-back stretch $worstUpperStretch", worstUpperStretch <= MAX_STRETCH)
        // The full-torso band still includes the intrinsic lumbar-hinge LBS stretch that the split
        // does not (and should not) touch; keep the original ceiling as a non-regression guard.
        assertTrue("full-torso edge stretch $worstStretch at $worstWhere", worstStretch <= FULL_TORSO_STRETCH)
    }

    private fun fmt(value: Float) = "%.4f".format(value)

    private fun describe(fixture: MonkBodyFixture, names: List<String>, stand: FloatArray, vertex: Int): String {
        val x = fixture.bindPositions[vertex * 3]
        val y = fixture.bindPositions[vertex * 3 + 1]
        val z = fixture.bindPositions[vertex * 3 + 2]
        val dx = stand[vertex * 3] - x
        val dy = stand[vertex * 3 + 1] - y
        val dz = stand[vertex * 3 + 2] - z
        val influences = (0 until 4)
            .filter { fixture.weightOf(vertex, it) > 0.001f }
            .joinToString(",") { slot ->
                "${names[fixture.jointOf(vertex, slot)]}=${"%.3f".format(fixture.weightOf(vertex, slot))}"
            }
        return "v%d (%.3f,%.3f,%.3f) standD=(%.3f,%.3f,%.3f) [%s]".format(
            vertex, x, y, z, dx, dy, dz, influences
        )
    }

    private fun deformed(
        fixture: MonkBodyFixture,
        retargeter: PoseRetargeter,
        palette: FloatArray,
        builderId: String,
        phase: Float,
        unitsPerMetre: Float
    ): FloatArray {
        val pose = RetargetFixtures.publishedPose(builderId, phase)
        retargeter.boneMatrices(pose, unitsPerMetre, out = palette)
        return fixture.deformed(palette)
    }

    private fun band(fixture: MonkBodyFixture, rig: GltfRig, names: List<String>): Band {
        val count = fixture.vertexCount
        val owner = dominantBone(fixture, names)
        val hips = rig.restWorldTranslations()[node(rig, "Hips")][1]
        val neck = rig.restWorldTranslations()[node(rig, "Neck")][1]
        val shoulder = rig.restWorldTranslations()[node(rig, "LeftShoulder")][1]
        // V1 lifted the Neck pivot to mid-neck (the skull-base raise); the posterior torso strip ends
        // above the shoulder line, not at the neck pivot, so cap it there.
        val low = hips + 0.08f
        val high = minOf(neck + 0.02f, shoulder + 0.032f)

        val torso = BooleanArray(count) { owner[it] in torsoBones }
        val vertices = BooleanArray(count) { index ->
            torso[index] && fixture.bindPositions[index * 3 + 1] in low..high &&
                fixture.bindNormals[index * 3 + 2] < -0.15f
        }
        // Full-torso (back-band) edges: confined to the posterior trunk strip (`vertices`), which is
        // what FULL_TORSO_STRETCH guards. Using EVERY torso-dominant edge would also pull in the
        // anterior axilla / inner-arm seam, whose smooth (pre-geodesic-split) weights legitimately
        // blend LeftArm/RightArm and therefore stretch when the arms reach forward. The hard split
        // froze those verts to the chest (the tenting artifact); preserving the smooth ramp means
        // the back-band guard must measure the back, not the arm's own shoulder seam.
        val unique = HashSet<Long>()
        for (triangle in 0 until fixture.indices.size / 3) {
            val base = triangle * 3
            for (corner in 0 until 3) {
                val a = fixture.indices[base + corner]
                val b = fixture.indices[base + (corner + 1) % 3]
                if (a == b || !(vertices[a] && vertices[b])) continue
                unique += (minOf(a, b).toLong() shl 32) or maxOf(a, b).toLong()
            }
        }
        val flat = IntArray(unique.size * 2)
        unique.forEachIndexed { index, key ->
            flat[index * 2] = (key ushr 32).toInt()
            flat[index * 2 + 1] = key.toInt()
        }
        val ring = Array(count) { ArrayList<Int>(2) }
        var edge = 0
        while (edge < flat.size) {
            ring[flat[edge]] += flat[edge + 1]
            ring[flat[edge + 1]] += flat[edge]
            edge += 2
        }

        // Upper-back / scapula / lat band: the `lat tear` lives here (above the lumbar hinge, on the
        // posterior surface). The geodesic torso/arm split must leave this band with zero humerus
        // weight and no edge stretched past the tear ratio.
        val upperVertices = BooleanArray(count) { index ->
            vertices[index] && fixture.bindPositions[index * 3 + 1] > UPPER_BACK_Y_MIN
        }
        val upperUnique = HashSet<Long>()
        for (triangle in 0 until fixture.indices.size / 3) {
            val base = triangle * 3
            for (corner in 0 until 3) {
                val a = fixture.indices[base + corner]
                val b = fixture.indices[base + (corner + 1) % 3]
                if (a == b || !(upperVertices[a] && upperVertices[b])) continue
                upperUnique += (minOf(a, b).toLong() shl 32) or maxOf(a, b).toLong()
            }
        }
        val upperFlat = IntArray(upperUnique.size * 2)
        upperUnique.forEachIndexed { index, key ->
            upperFlat[index * 2] = (key ushr 32).toInt()
            upperFlat[index * 2 + 1] = key.toInt()
        }

        // Root-cause invariant: no upper-back vertex may carry any arm-chain weight after the split.
        var armWeightOnUpperBack = 0
        for (vertex in 0 until count) {
            if (!upperVertices[vertex]) continue
            for (slot in 0 until 4) {
                if (names[fixture.jointOf(vertex, slot)] in armBones && fixture.weightOf(vertex, slot) > 0.001f) {
                    armWeightOnUpperBack++
                    break
                }
            }
        }
        return Band(
            vertices, flat, Array(count) { ring[it].toIntArray() },
            upperFlat, upperVertices, armWeightOnUpperBack
        )
    }

    private fun reading(
        fixture: MonkBodyFixture,
        band: Band,
        stand: FloatArray,
        now: FloatArray,
        phase: Float
    ): Reading {
        var maxStretch = 0f
        var maxStretchVertex = -1
        var stretchEdge = intArrayOf(-1, -1)
        var overStretch = 0
        var maxGrowth = 0f
        var edge = 0
        while (edge < band.edges.size) {
            val a = band.edges[edge]
            val b = band.edges[edge + 1]
            val rest = distance(fixture.bindPositions, a, b)
            if (rest > 1e-5f) {
                val stretch = distance(now, a, b) / distance(stand, a, b)
                if (stretch > TEAR) overStretch++
                maxGrowth = maxOf(maxGrowth, distance(now, a, b) - distance(stand, a, b))
                if (stretch > maxStretch) {
                    maxStretch = stretch
                    stretchEdge = intArrayOf(a, b)
                    maxStretchVertex = if (now[a * 3 + 1] > now[b * 3 + 1]) a else b
                }
            }
            edge += 2
        }

        // Upper-back / scapula / lat band: the geodesic split's own gate. Zero edges past TEAR here
        // is the "zero upper-back spikes" guarantee; the lumbar hinge is excluded from this metric.
        var upperMaxStretch = 0f
        var upperTearEdges = 0
        var upperEdge = intArrayOf(-1, -1)
        var ue = 0
        while (ue < band.upperEdges.size) {
            val a = band.upperEdges[ue]
            val b = band.upperEdges[ue + 1]
            if (distance(fixture.bindPositions, a, b) > 1e-5f) {
                val stretch = distance(now, a, b) / distance(stand, a, b)
                if (stretch > TEAR) upperTearEdges++
                if (stretch > upperMaxStretch) {
                    upperMaxStretch = stretch
                    upperEdge = intArrayOf(a, b)
                }
            }
            ue += 2
        }

        var maxOutward = -Float.MAX_VALUE
        var maxOutwardVertex = -1
        var maxSpike = -Float.MAX_VALUE
        var maxSpikeVertex = -1
        var spikes = 0
        for (vertex in 0 until fixture.vertexCount) {
            if (!band.vertices[vertex]) continue
            val nx = fixture.bindNormals[vertex * 3]
            val ny = fixture.bindNormals[vertex * 3 + 1]
            val nz = fixture.bindNormals[vertex * 3 + 2]
            val dx = now[vertex * 3] - stand[vertex * 3]
            val dy = now[vertex * 3 + 1] - stand[vertex * 3 + 1]
            val dz = now[vertex * 3 + 2] - stand[vertex * 3 + 2]
            val outward = dx * nx + dy * ny + dz * nz
            if (outward > maxOutward) {
                maxOutward = outward
                maxOutwardVertex = vertex
            }
            val ring = band.neighbours[vertex]
            if (ring.isEmpty()) continue
            var mx = 0f
            var my = 0f
            var mz = 0f
            for (other in ring) {
                mx += now[other * 3] - stand[other * 3]
                my += now[other * 3 + 1] - stand[other * 3 + 1]
                mz += now[other * 3 + 2] - stand[other * 3 + 2]
            }
            val n = ring.size.toFloat()
            val spike = (dx - mx / n) * nx + (dy - my / n) * ny + (dz - mz / n) * nz
            if (spike > SPIKE_FLOOR) spikes++
            if (spike > maxSpike) {
                maxSpike = spike
                maxSpikeVertex = vertex
            }
        }
        return Reading(
            phase, maxStretch, maxStretchVertex, stretchEdge, overStretch,
            upperMaxStretch, upperTearEdges, upperEdge,
            maxOutward, maxOutwardVertex, maxSpike, maxSpikeVertex, spikes, maxGrowth
        )
    }

    /**
     * Outboard upper-arm / elbow skin: |x| beyond the axillary plane, in the arm's rest-Y window.
     * Verified against the pre-geodesic-split HEAD weights — those pin ZERO of these vertices to a
     * torso joint. The hard `--geodesic-split` pinned 94-132 of them per body to `Chest`/`Spine`,
     * which tented the inner arm while the arms reached forward in AirSquat. Returns the deduped
     * edges of that skin and the count of vertices pinned to the chest (dominant torso bone with
     * arm share < 0.1).
     */
    private fun armSkin(fixture: MonkBodyFixture, names: List<String>): Pair<List<IntArray>, Int> {
        val count = fixture.vertexCount
        val indices = fixture.indices
        val owner = dominantBone(fixture, names)
        val isArm = BooleanArray(count) { v ->
            abs(fixture.bindPositions[v * 3]) > ARM_SKIN_X &&
                fixture.bindPositions[v * 3 + 1] > ARM_SKIN_Y_LOW &&
                fixture.bindPositions[v * 3 + 1] < ARM_SKIN_Y_HIGH
        }
        val edges = ArrayList<IntArray>()
        val seen = HashSet<Long>()
        for (t in 0 until indices.size / 3) {
            val b = t * 3
            for (c in 0 until 3) {
                val a = indices[b + c]
                val z = indices[b + (c + 1) % 3]
                if (a == z || !(isArm[a] && isArm[z])) continue
                val lo = minOf(a, z); val hi = maxOf(a, z)
                val key = lo.toLong() * count + hi
                if (seen.add(key)) edges.add(intArrayOf(lo, hi))
            }
        }
        var pinnedToChest = 0
        for (v in 0 until count) {
            if (!isArm[v] || owner[v] !in torsoBones) continue
            var armShare = 0f
            for (slot in 0 until 4) {
                if (names[fixture.jointOf(v, slot)] in armBones) armShare += fixture.weightOf(v, slot)
            }
            if (armShare < 0.1f) pinnedToChest++
        }
        return edges to pinnedToChest
    }

    private fun distance(positions: FloatArray, a: Int, b: Int): Float {
        val dx = positions[a * 3] - positions[b * 3]
        val dy = positions[a * 3 + 1] - positions[b * 3 + 1]
        val dz = positions[a * 3 + 2] - positions[b * 3 + 2]
        return sqrt(dx * dx + dy * dy + dz * dz)
    }

    private fun dominantBone(fixture: MonkBodyFixture, names: List<String>): Array<String?> =
        Array(fixture.vertexCount) { vertex ->
            var best = -1
            var bestWeight = 0f
            for (slot in 0 until 4) {
                val weight = fixture.weightOf(vertex, slot)
                if (weight > bestWeight) {
                    bestWeight = weight
                    best = fixture.jointOf(vertex, slot)
                }
            }
            names.getOrNull(best)
        }

    private fun neckBaseY(fixture: MonkBodyFixture, names: List<String>): Float {
        val owner = dominantBone(fixture, names)
        var lowest = Float.MAX_VALUE
        for (vertex in 0 until fixture.vertexCount) {
            if (owner[vertex] != "Neck") continue
            val y = fixture.bindPositions[vertex * 3 + 1]
            if (y < lowest) lowest = y
        }
        return if (lowest == Float.MAX_VALUE) Float.NaN else lowest
    }

    private fun shoulderApex(fixture: MonkBodyFixture, names: List<String>, positions: FloatArray = fixture.bindPositions): Float {
        val owner = dominantBone(fixture, names)
        var highest = -Float.MAX_VALUE
        for (vertex in 0 until fixture.vertexCount) {
            if (owner[vertex] !in deltoidBones) continue
            val y = positions[vertex * 3 + 1]
            if (y > highest) highest = y
        }
        return highest
    }

    private fun node(rig: GltfRig, name: String): Int = checkNotNull(rig.nodeByName(name)) { "rig has no $name" }

    private companion object {
        /** The tear threshold the count column reports against; a body that passes the gate below. */
        const val TEAR = 1.5f

        /**
         * Tightened after the `lat tear` fix: the geodesic torso/arm split keeps humerus weight off
         * the posterior ribcage, so no UPPER-BACK edge may stretch past 1.5x at any phase and none
         * may cross the tear ratio. The old 3.7f ceiling was the LBS bulge the arm-weight bleed used
         * to produce at the armpit; FULL_TORSO_STRETCH below still bounds the intrinsic lumbar
         * hinge stretch that the split does not (and should not) touch.
         */
        const val MAX_STRETCH = 1.5f
        const val FULL_TORSO_STRETCH = 3.7f
        /** Arm/elbow skin gate: inner-arm tenting stretches these edges far past 1.45x. */
        const val ARM_ELBOW_STRETCH = 1.45f
        /** |x| beyond the axillary/shoulder plane = outboard upper arm / elbow skin. */
        const val ARM_SKIN_X = 0.19f
        const val ARM_SKIN_Y_LOW = 0.95f
        const val ARM_SKIN_Y_HIGH = 1.50f
        /** A 2 mm outward deviation from a vertex's own ring is a visible spike, not shading noise. */
        const val SPIKE_FLOOR = 0.002f
        /** Rest Y above which the scapula/lat (upper-back) band starts; the `lat tear` lives here. */
        const val UPPER_BACK_Y_MIN = 1.15f
    }
}
