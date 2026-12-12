package com.monkfitness.app.character

import com.monkfitness.app.animation.Joint
import com.monkfitness.app.animation.PoseContext
import com.monkfitness.app.animation.Side
import com.monkfitness.app.animation.SkeletonDefinition
import com.monkfitness.app.animation.SkeletonPipeline
import com.monkfitness.app.animation.SkeletonPose
import com.monkfitness.app.animation.Vector3
import com.monkfitness.app.poses.StandingPreviewPose
import org.junit.Test
import java.io.File
import kotlin.math.sqrt

/**
 * Diagnostic: where does the symmetric authored stand (builder == bind, verified) become
 * asymmetric between builder output, pipeline output, and retargeted GLB world space?
 * Prints segment directions and skinned shear summary for both arms/chest.
 */
class StandingBindFidelityTest {

    private fun sub(a: Vector3, b: Vector3) = Vector3(a.x - b.x, a.y - b.y, a.z - b.z)
    private fun len(v: Vector3) = sqrt(v.x * v.x + v.y * v.y + v.z * v.z)
    private fun dir(a: Vector3, b: Vector3): Vector3 {
        val d = sub(b, a); val l = len(d); return Vector3(d.x / l, d.y / l, d.z / l)
    }

    private fun arms(tag: String, pose: SkeletonPose) {
        val sa = dir(pose.getJoint(Joint.SHOULDER_A), pose.getJoint(Joint.ELBOW_A))
        val sp = dir(pose.getJoint(Joint.SHOULDER_P), pose.getJoint(Joint.ELBOW_P))
        val fa = dir(pose.getJoint(Joint.ELBOW_A), pose.getJoint(Joint.HAND_A))
        val fp = dir(pose.getJoint(Joint.ELBOW_P), pose.getJoint(Joint.HAND_P))
        println(
            "$tag upperA=(${sa.x},${sa.y},${sa.z}) upperP=(${sp.x},${sp.y},${sp.z}) " +
                "foreA=(${fa.x},${fa.y},${fa.z}) foreP=(${fp.x},${fp.y},${fp.z})"
        )
        println(
            "$tag elbowA=${pose.getJoint(Joint.ELBOW_A)} elbowP=${pose.getJoint(Joint.ELBOW_P)} " +
                "handA=${pose.getJoint(Joint.HAND_A)} handP=${pose.getJoint(Joint.HAND_P)}"
        )
    }

    @Test
    fun diagnoseStandAsymmetry() {
        val def = SkeletonDefinition.FEMALE
        val units = X1Bind.unitsPerMetre(def)
        val builder = StandingPreviewPose()
        fun ctx() = PoseContext(progress = 0f, side = Side.RIGHT, definition = def)

        val raw = builder.build(ctx())
        arms("RAW", raw)

        val pipeline = SkeletonPipeline(def)
        repeat(3) { pipeline.produceFrame(builder.build(ctx())) }
        val frame = pipeline.produceFrame(builder.build(ctx())).pose
        arms("PIPE", frame)

        // Exact device path: exercise frames first (history), then producer standingFrame().
        val meta = com.monkfitness.app.animation.PoseMetadata(
            environment = com.monkfitness.app.animation.EnvironmentDefinition(),
            support = com.monkfitness.app.animation.SupportDefinition(
                com.monkfitness.app.animation.PivotType.FEET, emptySet()
            )
        )
        val source = object : CharacterPoseSource {
            override fun pose(): SkeletonPose = builder.build(ctx())
        }
        val producer = CharacterFrameProducer(pipeline, meta, source, def)
        repeat(2) { producer.next() }
        val held = producer.standingFrame()
        arms("PRODUCER-STAND", held)
        val live = producer.next()
        arms("PRODUCER-NEXT", live)

        val bodyFile = File("src/main/assets/characters/humanoid_female_athletic.glb")
        val rig = GltfRig.parse(bodyFile.readBytes())
        val retargeter = PoseRetargeter(rig, MonkJointResolver.resolve(rig), BoneMap.basis, def)
        val mats = retargeter.boneMatrices(frame, units)
        val body = MonkBodyFixture.read(bodyFile.readBytes())
        val bindPose = SkeletonPose().apply {
            X1Bind.bindJoints(def).forEach { (j, p) -> setJoint(j, Vector3(p.x / units, p.y / units, p.z / units)) }
        }
        val bindMats = retargeter.boneMatrices(bindPose, units)
        val skinned = body.deformed(mats)
        val skinnedBind = body.deformed(bindMats)
        var worst = 0f; var worstV = -1
        for (i in 0 until body.vertexCount) {
            val dx = skinnedBind[i * 3] - skinned[i * 3]
            val dy = skinnedBind[i * 3 + 1] - skinned[i * 3 + 1]
            val dz = skinnedBind[i * 3 + 2] - skinned[i * 3 + 2]
            val d = sqrt(dx * dx + dy * dy + dz * dz)
            if (d > worst) { worst = d; worstV = i }
        }
        val bp = floatArrayOf(skinnedBind[worstV * 3], skinnedBind[worstV * 3 + 1], skinnedBind[worstV * 3 + 2])
        val sp = floatArrayOf(skinned[worstV * 3], skinned[worstV * 3 + 1], skinned[worstV * 3 + 2])
        println("SKIN worstVertex=$worstV shift=$worst bind=(${bp[0]},${bp[1]},${bp[2]}) stand=(${sp[0]},${sp[1]},${sp[2]})")
        var chestWorst = 0f; var chestCount = 0
        for (i in 0 until body.vertexCount) {
            val y = skinnedBind[i * 3 + 1]
            if (y in 1.1f..1.5f) {
                chestCount++
                val dx = skinnedBind[i * 3] - skinned[i * 3]
                val dy = skinnedBind[i * 3 + 1] - skinned[i * 3 + 1]
                val dz = skinnedBind[i * 3 + 2] - skinned[i * 3 + 2]
                val d = sqrt(dx * dx + dy * dy + dz * dz)
                if (d > chestWorst) chestWorst = d
            }
        }
        println("SKIN chestVerts=$chestCount chestWorstShift=$chestWorst")
    }

    @Test
    fun diagnoseSolverAsymmetry() {
        for (preset in listOf(CharacterPreset.FEMALE_ATHLETIC, CharacterPreset.MALE_ATHLETIC)) {
            val bodyFile = File("src/main/assets/${preset.bodyAssetPath}")
            val rig = GltfRig.parse(bodyFile.readBytes())
            val def = preset.bindDefinition
            val units = X1Bind.unitsPerMetre(def)
            val builder = StandingPreviewPose()
            val pipeline = SkeletonPipeline(def)
            val meta = com.monkfitness.app.animation.PoseMetadata(
                environment = com.monkfitness.app.animation.EnvironmentDefinition(),
                support = com.monkfitness.app.animation.SupportDefinition(
                    com.monkfitness.app.animation.PivotType.FEET, emptySet()
                )
            )
            val source = object : CharacterPoseSource {
                override fun pose(): SkeletonPose = builder.build(
                    PoseContext(progress = 0f, side = Side.RIGHT, definition = def)
                )
            }
            val producer = CharacterFrameProducer(pipeline, meta, source, def)
            repeat(2) { producer.next() }
            val stand = producer.standingFrame()

            val solver = BiomechanicsSolver(
                rig, RomProfile.forPreset(preset), BodyCapsuleSet.forPreset(preset), floorY = 0f
            )
            val retargeter = PoseRetargeter(
                rig, MonkJointResolver.resolve(rig), BoneMap.basis, def, biomechanics = solver
            )
            retargeter.boneMatrices(stand, units)
            fun node(n: String) = rig.nodeByName(n)!!
            fun p(n: String): String {
                val i = node(n)
                val q = retargeter.worldPositions[i]
                return "(${"%.4f".format(q[0])},${"%.4f".format(q[1])},${"%.4f".format(q[2])})"
            }
            println(
                "${preset.name} L arm=${p("LeftArm")} fore=${p("LeftForeArm")} hand=${p("LeftHand")} | " +
                    "R arm=${p("RightArm")} fore=${p("RightForeArm")} hand=${p("RightHand")}"
            )
            println(
                "${preset.name} report rom=${solver.report.romCorrections} worstExcess=${solver.report.worstRomExcessDegrees} " +
                    "capsulePasses=${solver.report.capsulePasses} worstPen=${solver.report.worstPenetrationMetres} " +
                    "ground=${solver.report.groundShiftMetres} maxAngle=${solver.report.maxJointAngleDegrees}"
            )
            // Per-pair depth, sorted worst-first, to name the offending pair.
            val caps = BodyCapsuleSet.forPreset(preset)
            println("${preset.name} capsules=${caps.size} pairs=${caps.pairs.size}")
        }
    }
}
