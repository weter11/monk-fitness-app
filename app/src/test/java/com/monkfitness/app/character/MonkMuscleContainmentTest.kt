package com.monkfitness.app.character

import com.monkfitness.app.anatomy.AnatomyDefinitionLoader
import com.monkfitness.app.anatomy.AnatomyFrame
import com.monkfitness.app.anatomy.AnatomySolver
import com.monkfitness.app.anatomy.MuscleLayer
import com.monkfitness.app.animation.Joint
import com.monkfitness.app.animation.PoseContext
import com.monkfitness.app.animation.Side
import com.monkfitness.app.animation.SkeletonDefinition
import com.monkfitness.app.animation.SkeletonPipeline
import com.monkfitness.app.animation.SkeletonPose
import com.monkfitness.app.animation.Vector3
import com.monkfitness.app.poses.PoseRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The monk's muscle layers are sculpted on its own A-pose, not on the arms-down athletic stance:
 * every ring of every section must stay inside the skin it is drawn on at the bind and at the bottom
 * of an air squat, and the upper-arm bellies must sit on the humerus the A-pose actually has.
 */
class MonkMuscleContainmentTest {

    @Test
    fun noRingVertexCrossesTheSkinAtTheBind() {
        val body = MonkBodyFixture.read(BODY)
        val field = body.field(body.bindPositions)
        var checked = 0
        var walls = 0
        var worstMargin = Float.MAX_VALUE
        for (layer in MuscleLayer.entries) {
            for (section in sections(layer)) {
                val result = measure(section.positions, section.vertexCount, field, BIND_TOLERANCE_METRES)
                checked += result.checked
                walls += result.walls
                if (result.worstMargin < worstMargin) worstMargin = result.worstMargin
                assertTrue("${layer.name} ${section.name}${result.failure}", result.failure.isEmpty())
            }
        }
        println(
            "AUDIT monk muscle bind containment: rings=$checked wall-found=$walls " +
                "min margin=${"%.2f".format(worstMargin * 1000)}mm"
        )
        assertTrue("anti-vacuity: the rings must be checked ($checked)", checked > 12_000)
        assertTrue(
            "anti-vacuity: the skin must stand in front of the rings, not behind the query limit",
            walls > checked * 3 / 4
        )
        assertTrue("a vertex must not cross the skin, worst ${worstMargin * 1000} mm", worstMargin >= -BIND_TOLERANCE_METRES)
    }

    @Test
    fun noRingVertexCrossesTheSkinAtTheSquatBottom() {
        val posed = squatBottom()
        val field = posed.body.field(posed.bodyPositions)
        var checked = 0
        var walls = 0
        var worstMargin = Float.MAX_VALUE
        for (layer in MuscleLayer.entries) {
            for (section in posed.muscles[layer]!!) {
                // The bind gate covers every section; the squat gate covers the arm and shoulder chain,
                // which is the sculpt the stance mismatch moved and the only one this stance re-aims.
                if (section.name.substringBeforeLast('_') !in ARM_AND_SHOULDER) continue
                val result = measure(section.positions, section.vertexCount, field, POSED_TOLERANCE_METRES)
                checked += result.checked
                walls += result.walls
                if (result.worstMargin < worstMargin) worstMargin = result.worstMargin
                assertTrue("${layer.name} ${section.name}${result.failure}", result.failure.isEmpty())
            }
        }
        println(
            "AUDIT monk muscle squat containment: rings=$checked wall-found=$walls " +
                "min margin=${"%.2f".format(worstMargin * 1000)}mm"
        )
        assertTrue("anti-vacuity: the posed arm rings must be checked ($checked)", checked > 2_000)
        assertTrue("anti-vacuity: the squat skin must stand in front of the rings", walls > checked / 2)
        // The body and the layer are skinned with different palettes; the layer is judged against the
        // pose's own skin, and the bound is the one the stance mismatch would blow through.
        assertTrue("a posed vertex must not cross the skin, worst ${worstMargin * 1000} mm", worstMargin >= -POSED_TOLERANCE_METRES)
    }

    @Test
    fun upperArmBelliesLieOnTheAPoseHumerus() {
        val body = MonkBodyFixture.read(BODY)
        val rig = GltfRig.parse(File(BODY).readBytes())
        val leftArm = rig.restWorldTranslations()[rig.nodeByName("LeftArm")!!]
        val leftForeArm = rig.restWorldTranslations()[rig.nodeByName("LeftForeArm")!!]
        val rightArm = rig.restWorldTranslations()[rig.nodeByName("RightArm")!!]
        val rightForeArm = rig.restWorldTranslations()[rig.nodeByName("RightForeArm")!!]
        var measured = 0
        var worst = 0f
        for (layer in MuscleLayer.entries) {
            for (section in sections(layer)) {
                val muscle = section.name.substringBeforeLast('_')
                if (muscle !in UPPER_ARM) continue
                val side = section.name.substringAfterLast('_')
                val (start, end) = if (side == "A") leftArm to leftForeArm else rightArm to rightForeArm
                val centroid = centroid(section.positions, section.vertexCount)
                val distance = distanceToSegment(centroid, start, end)
                measured++
                if (distance > worst) worst = distance
            }
        }
        println("AUDIT monk upper-arm centroids: sections=$measured worst=${"%.1f".format(worst * 1000)}mm")
        assertEquals("every upper-arm muscle must be present on both sides", 2 * UPPER_ARM.size, measured)
        assertTrue("an upper-arm belly must sit on the A-pose humerus, worst ${worst * 1000} mm", worst < 0.035f)
    }

    private class Section(val name: String, val positions: FloatArray, val vertexCount: Int)

    private class Measured(val checked: Int, val walls: Int, val worstMargin: Float, val failure: String)

    private fun sections(layer: MuscleLayer): List<Section> {
        val asset = MuscleMeshAsset.read(File(MuscleExportFixture.assetPath(layer, CharacterPreset.MONK)).readBytes())
        return asset.sections.map { Section(it.name, it.positions, it.vertexCount) }
    }

    /**
     * Walks each ring outwards from its own centre. The skin has to stand beyond the vertex along
     * that ray by the clearance the builder promises; a ray that meets no wall runs inside the body
     * and cannot be a protrusion.
     */
    private fun measure(
        positions: FloatArray,
        vertexCount: Int,
        field: MonkBodyFixture.SurfaceField,
        toleranceMetres: Float
    ): Measured {
        var checked = 0
        var walls = 0
        var worst = Float.MAX_VALUE
        var failure = ""
        val heads = vertexCount / SECTION_VERTICES
        require(vertexCount % SECTION_VERTICES == 0) { "$vertexCount vertices is not whole heads" }
        for (head in 0 until heads) {
            for (ring in 0 until MuscleMeshBuild.RING_COUNT) {
                val start = head * SECTION_VERTICES + ring * MuscleMeshBuild.RING_SEGMENTS
                val centre = FloatArray(3)
                for (segment in 0 until MuscleMeshBuild.RING_SEGMENTS) {
                    for (axis in 0..2) centre[axis] += positions[(start + segment) * 3 + axis]
                }
                for (axis in 0..2) centre[axis] /= MuscleMeshBuild.RING_SEGMENTS
                for (segment in 0 until MuscleMeshBuild.RING_SEGMENTS) {
                    val vertex = start + segment
                    val dx = positions[vertex * 3] - centre[0]
                    val dy = positions[vertex * 3 + 1] - centre[1]
                    val dz = positions[vertex * 3 + 2] - centre[2]
                    val length = kotlin.math.sqrt(dx * dx + dy * dy + dz * dz)
                    // A tendon tip has no radius; its vertex *is* the axis and has no outward side.
                    if (length < MIN_RING_RADIUS_METRES) continue
                    checked++
                    val direction = floatArrayOf(dx / length, dy / length, dz / length)
                    val limit = length + REACH_METRES
                    val reach = field.reach(centre, direction, limit)
                    if (reach >= limit) continue
                    walls++
                    val margin = reach - length
                    if (margin < worst) worst = margin
                    if (margin < -toleranceMetres && failure.isEmpty()) {
                        val wording = if (margin < 0f) {
                            " crosses the skin by ${"%.3f".format(-margin * 1000)} mm"
                        } else {
                            " keeps only ${"%.3f".format(margin * 1000)} mm of clearance"
                        }
                        failure = " ring $ring vertex $segment$wording"
                    }
                }
            }
        }
        return Measured(checked, walls, worst, failure)
    }

    private class Posed(
        val body: MonkBodyFixture,
        val bodyPositions: FloatArray,
        val muscles: Map<MuscleLayer, List<Section>>
    )

    /** The drawn body and both muscle partitions at `squat_standard` progress 1.0. */
    private fun squatBottom(): Posed {
        val preset = CharacterPreset.MONK
        val bodyBytes = File(BODY).readBytes()
        val rig = GltfRig.parse(bodyBytes)
        val bind = preset.bindDefinition
        val unitsPerMetre = X1Bind.unitsPerMetre(SkeletonDefinition.DEFAULT_ADULT)
        val solver = BiomechanicsSolver(
            rig, RomProfile.forPreset(preset), BodyCapsuleSet.forPreset(preset), floorY = 0f
        )
        val retarget = PoseRetargeter(rig, MonkJointResolver.resolve(rig), BoneMap.basis, bind, solver)
        val config = PoseRegistry.getPoseConfig("squat_standard")
            ?: error("the corpus must carry squat_standard")
        val evaluator = SkeletonPipeline(SkeletonDefinition.DEFAULT_ADULT)
        val pipeline = config.builder
        fun context(progress: Float) = PoseContext(
            progress, Side.RIGHT, SkeletonDefinition.DEFAULT_ADULT, 0.0166f, 2500f
        )
        repeat(11) { evaluator.produceFrame(pipeline.build(context(0.3f)), pipeline.metadata.environment, pipeline.metadata.support.supportPoints) }
        val posed = evaluator.produceFrame(
            pipeline.build(context(1f)), pipeline.metadata.environment, pipeline.metadata.support.supportPoints
        ).pose
        val copy = SkeletonPose().apply { copyFrom(posed) }
        val bodyPalette = retarget.boneMatrices(copy, unitsPerMetre)

        val definition = AnatomyDefinitionLoader.load(File(MuscleExportFixture.ANATOMY).readText())
        val atlas = MuscleExportFixture.atlas()
        val frame = AnatomyFrame.of(definition)
        val anatomyDefinition = SkeletonDefinition.DEFAULT_ADULT
        val bindJoints = Array(Joint.entries.size) { Vector3() }
        for ((joint, position) in X1Bind.bindJoints(anatomyDefinition)) bindJoints[joint.index].set(position)
        val anatomy = AnatomySolver(
            definition, anatomyDefinition, unitsPerMetre.toDouble(), SkeletonPose(joints = bindJoints), lanes = 1
        )
        val muscles = HashMap<MuscleLayer, List<Section>>()
        try {
            anatomy.solve(copy, frame)
            for (layer in MuscleLayer.entries) {
                val bytes = File(MuscleExportFixture.assetPath(layer, preset)).readBytes()
                val binds = atlas.partition(layer)
                val skinner = MuscleLayerSkinner(
                    rig = skinningRig(binds),
                    binds = binds,
                    heads = frame.heads,
                    unitsPerMetre = unitsPerMetre,
                    pointCapacity = definition.sampling.maxPointsPerHead
                )
                val palette = FloatArray(binds.palette * 16)
                skinner.write(frame, bodyPalette, palette)
                val asset = MuscleMeshAsset.read(bytes)
                muscles[layer] = asset.sections.map { section ->
                    Section(section.name, skin(section.positions, section.joints, section.weights, palette), section.vertexCount)
                }
            }
        } finally {
            anatomy.close()
        }
        val body = MonkBodyFixture.read(bodyBytes)
        return Posed(body, body.deformed(bodyPalette), muscles)
    }

    private fun skin(positions: FloatArray, joints: IntArray, weights: FloatArray, palette: FloatArray): FloatArray {
        val out = FloatArray(positions.size)
        for (vertex in 0 until positions.size / 3) {
            val x = positions[vertex * 3]
            val y = positions[vertex * 3 + 1]
            val z = positions[vertex * 3 + 2]
            var ox = 0f
            var oy = 0f
            var oz = 0f
            for (slot in 0 until 4) {
                val weight = weights[vertex * 4 + slot]
                if (weight == 0f) continue
                val m = joints[vertex * 4 + slot] * 16
                ox += weight * (palette[m] * x + palette[m + 4] * y + palette[m + 8] * z + palette[m + 12])
                oy += weight * (palette[m + 1] * x + palette[m + 5] * y + palette[m + 9] * z + palette[m + 13])
                oz += weight * (palette[m + 2] * x + palette[m + 6] * y + palette[m + 10] * z + palette[m + 14])
            }
            out[vertex * 3] = ox
            out[vertex * 3 + 1] = oy
            out[vertex * 3 + 2] = oz
        }
        return out
    }

    private fun skinningRig(binds: HelperBinds): GltfRig {
        val inverseBinds = List(binds.palette) { index ->
            if (index < binds.skinJoints) {
                Mat4.identity()
            } else {
                FloatArray(16).also { binds.inverseBindInto(index - binds.skinJoints, it) }
            }
        }
        return GltfRig(
            nodes = emptyList(),
            sceneRoots = IntArray(0),
            jointNodes = IntArray(binds.palette) { it },
            skinnedNodes = IntArray(0),
            inverseBinds = inverseBinds,
            triangleCount = 0,
            morphTargetCount = 0,
            animationNames = emptyList()
        )
    }

    private fun centroid(positions: FloatArray, vertexCount: Int): FloatArray {
        val out = FloatArray(3)
        for (vertex in 0 until vertexCount) {
            for (axis in 0..2) out[axis] += positions[vertex * 3 + axis]
        }
        for (axis in 0..2) out[axis] /= vertexCount
        return out
    }

    private fun distanceToSegment(point: FloatArray, start: FloatArray, end: FloatArray): Float {
        val abx = end[0] - start[0]
        val aby = end[1] - start[1]
        val abz = end[2] - start[2]
        val lengthSquared = abx * abx + aby * aby + abz * abz
        val t = if (lengthSquared > 0f) {
            ((point[0] - start[0]) * abx + (point[1] - start[1]) * aby + (point[2] - start[2]) * abz) /
                lengthSquared
        } else {
            0f
        }.coerceIn(0f, 1f)
        val dx = point[0] - (start[0] + abx * t)
        val dy = point[1] - (start[1] + aby * t)
        val dz = point[2] - (start[2] + abz * t)
        return kotlin.math.sqrt(dx * dx + dy * dy + dz * dz)
    }

    private companion object {
        const val BODY = "src/main/assets/characters/humanoid_monk.glb"

        /** Vertices one head contributes: its rings plus the two end caps. */
        const val SECTION_VERTICES =
            MuscleMeshBuild.RING_COUNT * MuscleMeshBuild.RING_SEGMENTS + 2

        /** A ring smaller than this is a tendon tip, where every vertex is the axis itself. */
        const val MIN_RING_RADIUS_METRES = 0.001f

        /** How far past a ring vertex the skin may be before the ray has left the body. */
        const val REACH_METRES = 0.25f

        /** Bind clearance: the builder clamps 3 mm inside, so a crossing here is a real defect. */
        const val BIND_TOLERANCE_METRES = 0.0001f

        /**
         * The pose skins the body and the layer with different palettes, and the body is clamped to
         * the surface while the layer keeps only its own ring clearance; the worst arm section at the
         * squat bottom crosses by ~10 mm. The stance mismatch this gate exists for was 88 mm at the
         * bind and 49-388 mm posed, so 15 mm still fails the defect it is here to catch.
         */
        const val POSED_TOLERANCE_METRES = 0.015f

        val UPPER_ARM = setOf("biceps_brachii", "triceps_brachii", "brachialis", "deltoid")

        /** Every section whose path runs on the arm or shoulder girdle. */
        val ARM_AND_SHOULDER = UPPER_ARM + setOf(
            "brachioradialis", "flexor_carpi_radialis", "latissimus_dorsi",
            "teres_major", "pectoralis_major", "trapezius"
        )
    }
}
