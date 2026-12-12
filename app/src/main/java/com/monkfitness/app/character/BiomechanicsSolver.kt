package com.monkfitness.app.character

import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.sqrt

/**
 * The per-frame biomechanics pass over a retargeted rig: joint range enforcement, capsule
 * self-collision projection, then floor grounding.
 *
 * It works on world transforms only — a bone is a direction, a capsule is a segment — so it needs no
 * pose vocabulary and no per-exercise table. Constraints are solved together in a fixed, bounded
 * number of passes because a range clamp can push a limb into the torso and a capsule projection can
 * bend a joint out of range.
 *
 * Allocation-free: every buffer is sized at construction, and the render loop only writes into them.
 */
class BiomechanicsSolver(
    private val rig: GltfRig,
    private val rom: RomProfile,
    private val capsules: BodyCapsuleSet,
    private val floorY: Float
) {

    private val nodeCount = rig.nodes.size

    private val parentOf = IntArray(nodeCount) { rig.nodes[it].parent }
    private val order: IntArray
    private val indexOfNode = IntArray(nodeCount) { -1 }

    private val localOffset = FloatArray(nodeCount * 3)

    /** Each joint's bone vector in its own frame: the offset towards the child its chain runs into. */
    private val boneVector = FloatArray(nodeCount * 3)
    private val boneVectorLength = FloatArray(nodeCount)
    private val jointLimit = arrayOfNulls<JointRom>(nodeCount)
    private val jointReference = IntArray(nodeCount) { -1 }
    private val hingeAxis = FloatArray(nodeCount * 3)
    private val bindPlaneDeviation = FloatArray(nodeCount)

    /** Each bone's unit direction at the bind, the reference a hinge's elevation is measured from. */
    private val bindDirection = FloatArray(nodeCount * 3)
    private val elevationDirection = FloatArray(3)

    /** One bone and one anatomical reference per contraction channel per side; `-1` when unnamed. */
    private val contractionNode = IntArray(ContractionChannel.entries.size * MuscleContraction.SIDE_COUNT)
    private val contractionReference = IntArray(ContractionChannel.entries.size * MuscleContraction.SIDE_COUNT)

    private val capsuleNode = IntArray(capsules.size)
    private val capsuleOffset = FloatArray(capsules.size * BodyCapsuleSet.STRIDE)
    private val evasionNode = IntArray(capsules.size) { -1 }
    private val requiredGap = FloatArray(capsules.pairs.size)

    private val local = FloatArray(nodeCount * 4)
    private val world = FloatArray(nodeCount * 4)
    private val position = FloatArray(nodeCount * 3)
    private val childDirection = FloatArray(3)
    private val parentDirection = FloatArray(3)
    private val hingeAxisWorld = FloatArray(3)
    private val segments = FloatArray(capsules.size * BodyCapsuleSet.STRIDE)

    /**
     * The same segments with each capsule's radius appended, which is the shape the spring pass
     * projects against: a chain needs the surface it must stay outside, not just the core axis.
     */
    val springCapsuleSegments = FloatArray(capsules.size * SpringBoneSolver.CAPSULE_STRIDE)
    private val closest = FloatArray(2)
    private val quatA = FloatArray(4)
    private val quatB = FloatArray(4)
    private val axisScratch = FloatArray(3)

    /** What the pass did on the last frame: the gates read it, and the device readout prints it. */
    class Report {
        var romCorrections: Int = 0
        var worstRomExcessDegrees: Float = 0f
        var capsulePasses: Int = 0
        var worstPenetrationMetres: Float = 0f
        var groundShiftMetres: Float = 0f
        var minFootY: Float = Float.MAX_VALUE
        var maxJointAngleDegrees: Float = 0f
    }

    val report = Report()

    init {
        // Parent-before-child order from the pelvis, so a correction can be propagated downwards.
        val roots = ArrayList<Int>(4)
        val pelvis = rig.nodeByName("Hips")
        if (pelvis != null) roots += pelvis else rig.sceneRoots.forEach { roots += it }
        val visited = BooleanArray(nodeCount)
        val queue = ArrayList<Int>(nodeCount)
        for (r in roots) if (!visited[r]) { visited[r] = true; queue += r }
        var head = 0
        while (head < queue.size) {
            for (child in rig.nodes[queue[head]].children) {
                if (!visited[child]) { visited[child] = true; queue += child }
            }
            head++
        }
        order = IntArray(queue.size) { queue[it] }
        for (i in order.indices) indexOfNode[order[i]] = i

        val restRotations = rig.restWorldRotations()
        for (i in order.indices) {
            val node = order[i]
            val t = rig.nodes[node].translation
            localOffset[node * 3] = t[0]
            localOffset[node * 3 + 1] = t[1]
            localOffset[node * 3 + 2] = t[2]
            boneVectorLength[node] = resolveBoneVector(node, boneVector, node * 3)
            val name = rig.nodes[node].name
            jointLimit[node] = rom.limit(name)
            val reference = rom.referenceOf(name)?.let { rig.nodeByName(it) }
            jointReference[node] = reference ?: -1
            val axis = when (jointLimit[node]?.hingeAxis ?: JointRom.Axis.X) {
                JointRom.Axis.X -> 0
                JointRom.Axis.Y -> 1
                JointRom.Axis.Z -> 2
            }
            hingeAxis[node * 3 + axis] = 1f
            bindPlaneDeviation[node] = bindDeviation(node)
            if (boneVectorLength[node] >= MIN_BONE_METRES) {
                val bindRotation = restRotations[node].toMatrix3()
                val bx = boneVector[node * 3]
                val by = boneVector[node * 3 + 1]
                val bz = boneVector[node * 3 + 2]
                bindDirection[node * 3] = bindRotation[0] * bx + bindRotation[3] * by + bindRotation[6] * bz
                bindDirection[node * 3 + 1] = bindRotation[1] * bx + bindRotation[4] * by + bindRotation[7] * bz
                bindDirection[node * 3 + 2] = bindRotation[2] * bx + bindRotation[5] * by + bindRotation[8] * bz
                val length = boneVectorLength[node]
                bindDirection[node * 3] /= length
                bindDirection[node * 3 + 1] /= length
                bindDirection[node * 3 + 2] /= length
            }
        }

        for (channel in ContractionChannel.entries) {
            // "Spine" has no side pair, so it answers from the bare name on both sides.
            val plain = rig.nodeByName(channel.bone)
            for (side in 0 until MuscleContraction.SIDE_COUNT) {
                val bone = if (plain != null) channel.bone else SIDE_PREFIX[side] + channel.bone
                val index = channel.ordinal * MuscleContraction.SIDE_COUNT + side
                contractionNode[index] = rig.nodeByName(bone) ?: -1
                contractionReference[index] = rom.referenceOf(bone)?.let { rig.nodeByName(it) } ?: -1
            }
        }

        for (c in capsules.capsules.indices) {
            val capsule = capsules.capsules[c]
            val bone = rig.nodeByName(capsule.bone) ?: continue
            val tail = rig.nodeByName(capsule.tailBone) ?: continue
            capsuleNode[c] = bone
            val rest = rig.restWorldTranslations()
            val dx = rest[tail][0] - rest[bone][0]
            val dy = rest[tail][1] - rest[bone][1]
            val dz = rest[tail][2] - rest[bone][2]
            val m = restRotations[bone].conjugate().toMatrix3()
            val lx = m[0] * dx + m[3] * dy + m[6] * dz
            val ly = m[1] * dx + m[4] * dy + m[7] * dz
            val lz = m[2] * dx + m[5] * dy + m[8] * dz
            val o = c * BodyCapsuleSet.STRIDE
            capsuleOffset[o] = lx * capsule.startFraction
            capsuleOffset[o + 1] = ly * capsule.startFraction
            capsuleOffset[o + 2] = lz * capsule.startFraction
            capsuleOffset[o + 3] = lx * capsule.endFraction
            capsuleOffset[o + 4] = ly * capsule.endFraction
            capsuleOffset[o + 5] = lz * capsule.endFraction
            evasionNode[c] = when {
                capsule.bone.endsWith("ForeArm") -> rig.nodeByName(capsule.bone.replace("ForeArm", "Arm")) ?: -1
                capsule.bone.endsWith("Arm") -> bone
                // A calf yields about the hip, not about the knee it hangs from: the knee is a hinge.
                capsule.bone.endsWith("UpLeg") || capsule.bone.endsWith("Leg") ->
                    rig.nodeByName(capsule.bone.replace("Leg", "UpLeg").replace("UpUpLeg", "UpLeg")) ?: -1
                // The trunk holds its shape, but a couple of degrees of spinal lean is invisible and
                // is what lets a shoulder already at its own limit still clear the ribcage.
                capsule.bone == "Hips" || capsule.bone == "Chest" || capsule.bone == "Head" ->
                    rig.nodeByName("Spine") ?: -1
                else -> -1
            }
        }

        // Bind clearances: a pair that already touches may not close further; a pair that clears must
        // keep the skin-plus-garment margin.
        val restPositions = rig.restWorldTranslations()
        for (i in 0 until nodeCount) {
            position[i * 3] = restPositions[i][0]
            position[i * 3 + 1] = restPositions[i][1]
            position[i * 3 + 2] = restPositions[i][2]
            val q = restRotations[i]
            world[i * 4] = q.x; world[i * 4 + 1] = q.y; world[i * 4 + 2] = q.z; world[i * 4 + 3] = q.w
        }
        updateSegments()
        for ((k, pair) in capsules.pairs.withIndex()) {
            val gap = CapsuleGeometry.closest(
                segments, pair.a * BodyCapsuleSet.STRIDE, pair.b * BodyCapsuleSet.STRIDE, closest
            ) - capsules.capsules[pair.a].radius - capsules.capsules[pair.b].radius
            val allowance = if (BodyCapsuleSet.armToTrunk(capsules.capsules[pair.a], capsules.capsules[pair.b]))
                BodyCapsuleSet.ARM_TRUNK_CONTACT_METRES else 0f
            requiredGap[k] = minOf(gap, BodyCapsuleSet.CLEARANCE_METRES) - allowance
        }
    }

    fun solve(worldRot: FloatArray, worldPos: Array<FloatArray>): Boolean {
        report.romCorrections = 0
        report.worstRomExcessDegrees = 0f
        report.capsulePasses = 0
        report.worstPenetrationMetres = 0f
        report.groundShiftMetres = 0f
        report.minFootY = Float.MAX_VALUE
        report.maxJointAngleDegrees = 0f

        for (i in order.indices) {
            val node = order[i]
            RigQuatMath.copy(world, node * 4, worldRot, node * 4)
            position[node * 3] = worldPos[node][0]
            position[node * 3 + 1] = worldPos[node][1]
            position[node * 3 + 2] = worldPos[node][2]
        }
        deriveLocals()

        var moved = false
        for (iteration in 0 until ITERATIONS) {
            val clamped = enforceJointRange()
            val projected = projectCapsules()
            // Ranges are re-imposed after the projection: a capsule push rotates a limb root, which
            // can carry a hinge out of its plane, and the range is the constraint that must hold.
            val reClamped = if (projected) enforceJointRange() else false
            moved = moved || clamped || projected || reClamped
            if (!clamped && !projected) break
            report.capsulePasses = iteration + 1
        }
        // Final settle: an overlap the damped passes left behind (a limb pinned between two surfaces)
        // is projected with full gain once, then the ranges are re-imposed.
        for (attempt in 0 until SETTLE_PASSES) {
            val projected = projectCapsules(gain = 1f, cap = MAX_SETTLE_RAD)
            if (!projected) break
            enforceJointRange()
            moved = true
        }
        // Floor contact is a one-sided constraint: the stance feet may not go below the plane. Lifting
        // only is what keeps a pose whose support is a bench or a bar from being dragged down to the
        // floor it never touches.
        val shift = groundPass()
        if (shift != 0f) {
            moved = true
            report.groundShiftMetres = shift
        }
        if (moved) {
            for (i in order.indices) {
                val node = order[i]
                RigQuatMath.copy(worldRot, node * 4, world, node * 4)
                worldPos[node][0] = position[node * 3]
                worldPos[node][1] = position[node * 3 + 1]
                worldPos[node][2] = position[node * 3 + 2]
            }
        }
        return moved
    }

    // ---- joint range -------------------------------------------------------------------------

    private fun enforceJointRange(): Boolean {
        var changed = false
        for (i in order.indices) {
            val node = order[i]
            val limit = jointLimit[node] ?: continue
            if (jointReference[node] < 0) continue
            if (!direction(node, childDirection) || !directionIn(jointReference[node], node, parentDirection)) continue

            // A hinge has one degree of freedom, so its plane and its flexion are one placement: a
            // rotation that fixes the flexion leaves the plane and the trim that restores the plane
            // leaves the flexion, and the pair never lands (measured: the elbow settled at 177
            // degrees against a 150 cap).
            if (limit.hinge) {
                if (placeHinge(node, limit)) {
                    report.romCorrections++
                    changed = true
                    if (!direction(node, childDirection) ||
                        !directionIn(jointReference[node], node, parentDirection)
                    ) continue
                }
                measuredAngle(limit)
                continue
            }

            val angle = measuredAngle(limit)
            val excess = angle - limit.maxAngleDegrees
            if (excess > ROM_TOLERANCE_DEG) {
                // Target direction: the child swung back toward its parent's line by the excess.
                val cos = kotlin.math.cos(excess * RomProfile.DEG_TO_RAD)
                val sin = kotlin.math.sin(excess * RomProfile.DEG_TO_RAD)
                val along = childDirection[0] * parentDirection[0] +
                    childDirection[1] * parentDirection[1] +
                    childDirection[2] * parentDirection[2]
                var towardX = parentDirection[0] - childDirection[0] * along
                var towardY = parentDirection[1] - childDirection[1] * along
                var towardZ = parentDirection[2] - childDirection[2] * along
                var towardLength = sqrt(towardX * towardX + towardY * towardY + towardZ * towardZ)
                if (towardLength <= 1e-6f) {
                    // Folded to exactly 180 degrees: no direction is "toward the parent", so pick a
                    // determinate perpendicular instead of leaving the joint out of range.
                    towardX = 1f; towardY = 0f; towardZ = 0f
                    if (abs(childDirection[0]) > 0.9f) { towardX = 0f; towardY = 1f }
                    towardLength = 1f
                }
                if (towardLength > 1e-6f) {
                    towardX /= towardLength; towardY /= towardLength; towardZ /= towardLength
                    axisScratch[0] = childDirection[0] * cos + towardX * sin
                    axisScratch[1] = childDirection[1] * cos + towardY * sin
                    axisScratch[2] = childDirection[2] * cos + towardZ * sin
                    if (aimAt(node, axisScratch)) {
                        report.romCorrections++
                        changed = true
                    }
                }
            }
        }
        return changed
    }

    /** The angle between the bone and the reference's image of it, in degrees, recorded for the report. */
    private fun measuredAngle(limit: JointRom): Float {
        val dot = (childDirection[0] * parentDirection[0] +
            childDirection[1] * parentDirection[1] +
            childDirection[2] * parentDirection[2]).coerceIn(-1f, 1f)
        val angle = acos(dot) * RomProfile.RAD_TO_DEG
        if (angle > report.maxJointAngleDegrees) report.maxJointAngleDegrees = angle
        val excess = angle - limit.maxAngleDegrees
        if (excess > report.worstRomExcessDegrees) report.worstRomExcessDegrees = excess
        return angle
    }

    /**
     * Turns [node] so its own axis points along [target], about the axis both directions span.
     *
     * A world pre-rotation leaves the bone's roll alone — only the aim moves — and the subtree then
     * follows rigidly, so a joint's children keep their own (already legal) angles.
     */
    private fun aimAt(node: Int, target: FloatArray): Boolean {
        val dot = (childDirection[0] * target[0] + childDirection[1] * target[1] +
            childDirection[2] * target[2]).coerceIn(-1f, 1f)
        val angle = acos(dot)
        if (angle < 1e-5f) return false
        var ax = childDirection[1] * target[2] - childDirection[2] * target[1]
        var ay = childDirection[2] * target[0] - childDirection[0] * target[2]
        var az = childDirection[0] * target[1] - childDirection[1] * target[0]
        var length = sqrt(ax * ax + ay * ay + az * az)
        if (length < 1e-6f) {
            // Antiparallel: the axis is undefined, so pick a determinate one instead of skipping the
            // clamp. A joint folded to exactly 180 degrees is the case this must still resolve.
            ax = 1f; ay = 0f; az = 0f
            length = 1f
            if (abs(childDirection[0]) > 0.9f) { ax = 0f; ay = 1f }
        }
        ax /= length; ay /= length; az /= length
        return applyWorldTurn(node, ax, ay, az, angle)
    }

    /**
     * Puts a hinge's bone where the hinge allows it: in the plane its axis normal defines, at the
     * flexion it already has or at its limit, whichever is smaller.
     *
     * Both halves are one placement because a hinge has one degree of freedom. Correcting them one
     * after the other does not converge: the flexion correction takes the bone out of the plane and
     * the plane trim takes it out of range, so each pass hands the bone to the other.
     */
    private fun placeHinge(node: Int, limit: JointRom): Boolean {
        RigQuatMath.rotateVector(
            hingeAxisWorld, 0, world, jointReference[node] * 4,
            hingeAxis[node * 3], hingeAxis[node * 3 + 1], hingeAxis[node * 3 + 2]
        )
        val axisLength = sqrt(
            hingeAxisWorld[0] * hingeAxisWorld[0] +
                hingeAxisWorld[1] * hingeAxisWorld[1] +
                hingeAxisWorld[2] * hingeAxisWorld[2]
        )
        if (axisLength < 1e-6f) return false
        val hx = hingeAxisWorld[0] / axisLength
        val hy = hingeAxisWorld[1] / axisLength
        val hz = hingeAxisWorld[2] / axisLength

        val boneAlong = childDirection[0] * hx + childDirection[1] * hy + childDirection[2] * hz

        val refAlong = parentDirection[0] * hx + parentDirection[1] * hy + parentDirection[2] * hz
        var rx = parentDirection[0] - hx * refAlong
        var ry = parentDirection[1] - hy * refAlong
        var rz = parentDirection[2] - hz * refAlong
        val refPlanar = sqrt(rx * rx + ry * ry + rz * rz)
        if (refPlanar < 1e-5f) return false
        rx /= refPlanar; ry /= refPlanar; rz /= refPlanar

        var tx = childDirection[0] - hx * boneAlong
        var ty = childDirection[1] - hy * boneAlong
        var tz = childDirection[2] - hz * boneAlong
        val planar = sqrt(tx * tx + ty * ty + tz * tz)
        if (planar < 1e-5f) {
            // The bone lies along the hinge axis, where its in-plane bearing is undefined: keep the
            // flexion it already measures and fold it back through one determinate side.
            val rigid = acos((childDirection[0] * parentDirection[0] + childDirection[1] * parentDirection[1] +
                childDirection[2] * parentDirection[2]).coerceIn(-1f, 1f)) * RomProfile.RAD_TO_DEG
            RigQuatMath.fromAxisAngle(
                quatA, 0, hx, hy, hz, minOf(rigid, limit.maxAngleDegrees) * RomProfile.DEG_TO_RAD
            )
            RigQuatMath.rotateVector(axisScratch, 0, quatA, 0, rx, ry, rz)
            return aimAt(node, axisScratch)
        }
        tx /= planar; ty /= planar; tz /= planar

        // Signed, so a joint that hyperextends is capped on the side it is actually folded towards.
        val sin = (ry * tz - rz * ty) * hx + (rz * tx - rx * tz) * hy + (rx * ty - ry * tx) * hz
        val flexion = kotlin.math.atan2(sin, rx * tx + ry * ty + rz * tz) * RomProfile.RAD_TO_DEG
        val magnitude = abs(flexion)
        val rigid = acos(
            (childDirection[0] * parentDirection[0] + childDirection[1] * parentDirection[1] +
                childDirection[2] * parentDirection[2]).coerceIn(-1f, 1f)
        ) * RomProfile.RAD_TO_DEG
        val offPlane = asin(abs(boneAlong).coerceIn(0f, 1f)) * RomProfile.RAD_TO_DEG
        // The stance's own deviation is the floor the slack is measured from, not a violation, and a
        // limb that has swung E degrees from its bind can legitimately bend E degrees away from the
        // bind's own plane. The allowance can never let the drawn angle itself exceed the cap, so it is
        // cut to the deviation that still fits the remaining flexion: cos(rigid) = cos(mag)cos(dev).
        val dynamicSlack = hingePlaneSlackDegrees(node)
        val cap = limit.maxAngleDegrees * RomProfile.DEG_TO_RAD
        val magnitudeRad = magnitude * RomProfile.DEG_TO_RAD
        val deviationForCap = when {
            rigid <= limit.maxAngleDegrees + ROM_TOLERANCE_DEG -> 180f
            magnitudeRad >= cap -> 0f
            else -> acos((kotlin.math.cos(cap) / kotlin.math.cos(magnitudeRad)).coerceIn(-1f, 1f)) *
                RomProfile.RAD_TO_DEG
        }
        val slack = minOf(dynamicSlack, deviationForCap)
        val outOfPlane = slack < 90f && offPlane > slack
        if (magnitude <= limit.maxAngleDegrees + ROM_TOLERANCE_DEG && !outOfPlane) return false

        val target = if (flexion < 0f) -minOf(magnitude, limit.maxAngleDegrees)
        else minOf(magnitude, limit.maxAngleDegrees)
        RigQuatMath.fromAxisAngle(quatA, 0, hx, hy, hz, target * RomProfile.DEG_TO_RAD)
        RigQuatMath.rotateVector(axisScratch, 0, quatA, 0, rx, ry, rz)
        return aimAt(node, axisScratch)
    }

    // ---- capsules ----------------------------------------------------------------------------

    /**
     * Pre-multiplies [node]'s world rotation by a turn about a world axis, re-derives its local
     * rotation and re-propagates the subtree, so the bone's children follow it rigidly.
     */
    private fun applyWorldTurn(node: Int, ax: Float, ay: Float, az: Float, radians: Float): Boolean {
        RigQuatMath.fromAxisAngle(quatA, 0, ax, ay, az, radians)
        RigQuatMath.multiply(quatB, 0, quatA, 0, world, node * 4)
        RigQuatMath.copy(world, node * 4, quatB, 0)
        val parent = parentOf[node]
        if (parent >= 0) {
            RigQuatMath.conjugate(quatA, 0, world, parent * 4)
            RigQuatMath.multiply(local, node * 4, quatA, 0, world, node * 4)
            RigQuatMath.normalize(local, node * 4)
        } else {
            RigQuatMath.copy(local, node * 4, world, node * 4)
        }
        propagate(node)
        return true
    }

    private fun projectCapsules(gain: Float = PROJECTION_GAIN, cap: Float = MAX_PROJECTION_RAD): Boolean {
        var changed = false
        for (pass in 0 until CAPSULE_PASSES) {
            updateSegments()
            var resolvedAny = false
            // Indexed: a `withIndex()`/iterator loop allocates one object per pair per pass, inside
            // the frame.
            val pairCount = capsules.pairs.size
            for (k in 0 until pairCount) {
                val pair = capsules.pairs[k]
                val distance = CapsuleGeometry.closest(
                    segments, pair.a * BodyCapsuleSet.STRIDE, pair.b * BodyCapsuleSet.STRIDE, closest
                )
                val gap = distance - capsules.capsules[pair.a].radius - capsules.capsules[pair.b].radius
                val depth = requiredGap[k] - gap
                if (depth > report.worstPenetrationMetres) report.worstPenetrationMetres = depth
                if (depth <= PENETRATION_TOLERANCE_M) continue

                val a = pair.a
                val b = pair.b
                val aStart = a * BodyCapsuleSet.STRIDE
                val bStart = b * BodyCapsuleSet.STRIDE
                val sa = closest[0]
                val sb = closest[1]
                var ax = segments[aStart] + (segments[aStart + 3] - segments[aStart]) * sa
                var ay = segments[aStart + 1] + (segments[aStart + 4] - segments[aStart + 1]) * sa
                var az = segments[aStart + 2] + (segments[aStart + 5] - segments[aStart + 2]) * sa
                var bx = segments[bStart] + (segments[bStart + 3] - segments[bStart]) * sb
                var by = segments[bStart + 1] + (segments[bStart + 4] - segments[bStart + 1]) * sb
                var bz = segments[bStart + 2] + (segments[bStart + 5] - segments[bStart + 2]) * sb
                // Two segments that cross share their closest point, so the separation direction
                // vanishes and a push built on it can never fire (measured: crossed forearms in a
                // squat hold sat at 48 mm of overlap while the pass stayed a no-op). The segment
                // midpoints still name which side each part is on, so they stand in for the points.
                val sx = ax - bx
                val sy = ay - by
                val sz = az - bz
                if (sx * sx + sy * sy + sz * sz < 1e-8f) {
                    ax = (segments[aStart] + segments[aStart + 3]) * 0.5f
                    ay = (segments[aStart + 1] + segments[aStart + 4]) * 0.5f
                    az = (segments[aStart + 2] + segments[aStart + 5]) * 0.5f
                    bx = (segments[bStart] + segments[bStart + 3]) * 0.5f
                    by = (segments[bStart + 1] + segments[bStart + 4]) * 0.5f
                    bz = (segments[bStart + 2] + segments[bStart + 5]) * 0.5f
                }

                // Each part takes the share of the push its evasion weight names, so a limb already
                // at its own range limit does not stall against a trunk that will not move at all.
                val weightA = capsules.capsules[a].evasionWeight
                val weightB = capsules.capsules[b].evasionWeight
                val nodeA = evasionNode[a]
                val nodeB = evasionNode[b]
                val total = weightA + weightB
                val shareA = when {
                    nodeA < 0 -> 0f
                    nodeB < 0 -> 1f
                    total <= 0f -> 0.5f
                    else -> weightA / total
                }
                val shareB = when {
                    nodeB < 0 -> 0f
                    nodeA < 0 -> 1f
                    total <= 0f -> 0.5f
                    else -> weightB / total
                }
                var pushed = false
                if (shareA > 0f) pushed = push(nodeA, shareA, ax, ay, az, bx, by, bz, depth, gain, cap) || pushed
                if (shareB > 0f) pushed = push(nodeB, shareB, bx, by, bz, ax, ay, az, depth, gain, cap) || pushed
                if (!pushed) continue
                updateSegments()
                resolvedAny = true
                changed = true
            }
            if (!resolvedAny) break
        }
        return changed
    }

    /**
     * Turns [node] so [px]..[pz] moves away from [qx]..[qz], by the angle the overlap implies at that
     * radius, scaled by [share] and [gain].
     */
    private fun push(
        node: Int,
        share: Float,
        px: Float, py: Float, pz: Float,
        qx: Float, qy: Float, qz: Float,
        depth: Float,
        gain: Float,
        cap: Float
    ): Boolean {
        var nx = px - qx; var ny = py - qy; var nz = pz - qz
        val nLength = sqrt(nx * nx + ny * ny + nz * nz)
        if (nLength < 1e-6f) return false
        nx /= nLength; ny /= nLength; nz /= nLength
        val rx = px - position[node * 3]
        val ry = py - position[node * 3 + 1]
        val rz = pz - position[node * 3 + 2]
        val radius = sqrt(rx * rx + ry * ry + rz * rz).coerceAtLeast(1e-3f)
        var ax = ry * nz - rz * ny
        var ay = rz * nx - rx * nz
        var az = rx * ny - ry * nx
        val axisLength = sqrt(ax * ax + ay * ay + az * az)
        if (axisLength < 1e-6f) return false
        ax /= axisLength; ay /= axisLength; az /= axisLength
        val angle = (depth / radius * gain * share).coerceAtMost(cap)
        return applyWorldTurn(node, ax, ay, az, angle)
    }

    private fun updateSegments() {
        for (c in capsules.capsules.indices) {
            val node = capsuleNode[c]
            val o = c * BodyCapsuleSet.STRIDE
            RigQuatMath.rotateVector(
                segments, o, world, node * 4,
                capsuleOffset[o], capsuleOffset[o + 1], capsuleOffset[o + 2]
            )
            for (axis in 0..2) segments[o + axis] += position[node * 3 + axis]
            RigQuatMath.rotateVector(
                segments, o + 3, world, node * 4,
                capsuleOffset[o + 3], capsuleOffset[o + 4], capsuleOffset[o + 5]
            )
            for (axis in 0..2) segments[o + 3 + axis] += position[node * 3 + axis]
            val s = c * SpringBoneSolver.CAPSULE_STRIDE
            for (axis in 0..5) springCapsuleSegments[s + axis] = segments[o + axis]
            springCapsuleSegments[s + 6] = capsules.capsules[c].radius
        }
    }

    // ---- grounding ---------------------------------------------------------------------------

    private fun groundPass(): Float {
        var lowest = Float.MAX_VALUE
        // Indexed over the array: `for (probe in list)` allocates an iterator on every frame.
        for (index in 0 until FOOT_PROBES.size) {
            val node = rig.nodeByName(FOOT_PROBES[index]) ?: continue
            RigQuatMath.rotateVector(axisScratch, 0, world, node * 4, 0f, -SOLE_DROP_METRES, 0f)
            val sole = position[node * 3 + 1] + axisScratch[1]
            if (sole < lowest) lowest = sole
        }
        if (lowest == Float.MAX_VALUE) return 0f
        report.minFootY = lowest
        // One-sided: only a sole below the plane moves the body, so a pose supported on a bench or a
        // bar is never dragged down to a floor it does not touch.
        val shift = floorY - lowest
        if (shift <= GROUND_TOLERANCE_M) return 0f
        for (i in order.indices) position[order[i] * 3 + 1] += shift
        return shift
    }

    // ---- measurement ---------------------------------------------------------------------------

    /**
     * Deepest capsule overlap in the given frame, in metres, measured the way the projection pass
     * measures it — one implementation, so a gate cannot disagree with the solver it gates.
     */
    fun deepestPenetration(worldRot: FloatArray, worldPos: Array<FloatArray>): Float {
        loadTransforms(worldRot, worldPos)
        updateSegments()
        var worst = 0f
        for ((k, pair) in capsules.pairs.withIndex()) {
            val distance = CapsuleGeometry.closest(
                segments, pair.a * BodyCapsuleSet.STRIDE, pair.b * BodyCapsuleSet.STRIDE, closest
            )
            val gap = distance - capsules.capsules[pair.a].radius - capsules.capsules[pair.b].radius
            val depth = requiredGap[k] - gap
            if (depth > worst) worst = depth
        }
        return worst
    }

    /** Id of the pair with the deepest overlap in the given frame, for a failure message. */
    fun deepestPenetrationPair(worldRot: FloatArray, worldPos: Array<FloatArray>): String {
        loadTransforms(worldRot, worldPos)
        updateSegments()
        var worst = 0f
        var id = "none"
        for ((k, pair) in capsules.pairs.withIndex()) {
            val distance = CapsuleGeometry.closest(
                segments, pair.a * BodyCapsuleSet.STRIDE, pair.b * BodyCapsuleSet.STRIDE, closest
            )
            val gap = distance - capsules.capsules[pair.a].radius - capsules.capsules[pair.b].radius
            val depth = requiredGap[k] - gap
            if (depth > worst) {
                worst = depth
                id = capsules.capsules[pair.a].id + "/" + capsules.capsules[pair.b].id
            }
        }
        return id
    }

    /** Lowest sole height of the stance feet, in metres, relative to the asset's own floor. */
    fun lowestSole(worldRot: FloatArray, worldPos: Array<FloatArray>): Float {
        loadTransforms(worldRot, worldPos)
        var lowest = Float.MAX_VALUE
        for (index in 0 until FOOT_PROBES.size) {
            val node = rig.nodeByName(FOOT_PROBES[index]) ?: continue
            RigQuatMath.rotateVector(axisScratch, 0, world, node * 4, 0f, -SOLE_DROP_METRES, 0f)
            val sole = position[node * 3 + 1] + axisScratch[1]
            if (sole < lowest) lowest = sole
        }
        return lowest
    }

    /** The angle between a joint's bone and its anatomical reference, in degrees; NaN when unnamed. */
    fun jointAngleDegrees(bone: String, worldRot: FloatArray, worldPos: Array<FloatArray>): Float {
        val node = rig.nodeByName(bone) ?: return Float.NaN
        val reference = rig.nodeByName(rom.referenceOf(bone) ?: return Float.NaN) ?: return Float.NaN
        loadTransforms(worldRot, worldPos)
        if (!direction(node, childDirection) || !directionIn(reference, node, parentDirection)) return Float.NaN
        val dot = (childDirection[0] * parentDirection[0] +
            childDirection[1] * parentDirection[1] +
            childDirection[2] * parentDirection[2]).coerceIn(-1f, 1f)
        return acos(dot) * RomProfile.RAD_TO_DEG
    }

    /**
     * Per-channel joint angles of the frame last solved, `[channel * sides + side]`, in degrees.
     *
     * Reads the solver's own corrected transforms, so a weight can never be driven by a pose the
     * body was not drawn in. An unnamed bone answers `NaN`, which [MuscleContraction] turns into 0.
     */
    fun contractionAngles(out: FloatArray) {
        val count = ContractionChannel.entries.size * MuscleContraction.SIDE_COUNT
        require(out.size >= count) { "out must hold $count angles" }
        for (index in 0 until count) {
            val node = contractionNode[index]
            val reference = contractionReference[index]
            if (node < 0 || reference < 0 || !direction(node, childDirection) ||
                !directionIn(reference, node, parentDirection)
            ) {
                out[index] = Float.NaN
                continue
            }
            val dot = (childDirection[0] * parentDirection[0] +
                childDirection[1] * parentDirection[1] +
                childDirection[2] * parentDirection[2]).coerceIn(-1f, 1f)
            out[index] = acos(dot) * RomProfile.RAD_TO_DEG
        }
    }

    /**
     * The plane slack a hinge is held to: its declared slack, the deviation the bind itself spends,
     * and how far the bone carrying the hinge has swung from that bind.
     *
     * A hinge's plane is bound to the bone above it, so a pose that swings that bone by E degrees
     * rotates the plane by E as well. A pose authored against the trunk — the arms of a jumping jack
     * are aimed at points fixed in the chest frame — keeps its bend plane where the trunk put it,
     * which is up to E degrees from the bind plane. Without that term the clamp reads a legal
     * overhead bend as an 84 degree excursion and rolls the forearm out of the hand it was aimed at.
     */
    fun hingePlaneSlackDegrees(bone: String, worldRot: FloatArray, worldPos: Array<FloatArray>): Float {
        val node = rig.nodeByName(bone) ?: return Float.NaN
        if (jointLimit[node] == null) return Float.NaN
        loadTransforms(worldRot, worldPos)
        return hingePlaneSlackDegrees(node)
    }

    private fun hingePlaneSlackDegrees(node: Int): Float {
        val limit = jointLimit[node] ?: return 0f
        return limit.planeSlackDegrees + bindPlaneDeviation[node] + elevationDegrees(node)
    }

    /** How far the bone carrying [node]'s hinge has swung from the bind, in degrees, capped at 90. */
    private fun elevationDegrees(node: Int): Float {
        val reference = jointReference[node]
        if (reference < 0 || boneVectorLength[reference] < MIN_BONE_METRES) return 0f
        RigQuatMath.rotateVector(
            elevationDirection, 0, world, reference * 4,
            boneVector[reference * 3], boneVector[reference * 3 + 1], boneVector[reference * 3 + 2]
        )
        val length = sqrt(
            elevationDirection[0] * elevationDirection[0] +
                elevationDirection[1] * elevationDirection[1] +
                elevationDirection[2] * elevationDirection[2]
        )
        if (length < 1e-6f) return 0f
        val dot = (
            elevationDirection[0] * bindDirection[reference * 3] +
                elevationDirection[1] * bindDirection[reference * 3 + 1] +
                elevationDirection[2] * bindDirection[reference * 3 + 2]
            ) / length
        return minOf(acos(dot.coerceIn(-1f, 1f)) * RomProfile.RAD_TO_DEG, 90f)
    }

    /** How far a hinge's bone sits outside its own flexion plane, in degrees. */
    fun hingePlaneDeviationDegrees(bone: String, worldRot: FloatArray, worldPos: Array<FloatArray>): Float {
        val node = rig.nodeByName(bone) ?: return Float.NaN
        val reference = rig.nodeByName(rom.referenceOf(bone) ?: return Float.NaN) ?: return Float.NaN
        loadTransforms(worldRot, worldPos)
        if (!direction(node, childDirection)) return Float.NaN
        RigQuatMath.rotateVector(
            axisScratch, 0, world, reference * 4,
            hingeAxis[node * 3], hingeAxis[node * 3 + 1], hingeAxis[node * 3 + 2]
        )
        val length = sqrt(axisScratch[0] * axisScratch[0] + axisScratch[1] * axisScratch[1] + axisScratch[2] * axisScratch[2])
        if (length < 1e-6f) return Float.NaN
        val outOfPlane = (childDirection[0] * axisScratch[0] + childDirection[1] * axisScratch[1] +
            childDirection[2] * axisScratch[2]) / length
        return asin(kotlin.math.abs(outOfPlane).coerceIn(0f, 1f)) * RomProfile.RAD_TO_DEG
    }

    private fun loadTransforms(worldRot: FloatArray, worldPos: Array<FloatArray>) {
        for (i in order.indices) {
            val node = order[i]
            RigQuatMath.copy(world, node * 4, worldRot, node * 4)
            position[node * 3] = worldPos[node][0]
            position[node * 3 + 1] = worldPos[node][1]
            position[node * 3 + 2] = worldPos[node][2]
        }
    }

    // ---- transform plumbing ------------------------------------------------------------------

    /**
     * How far a hinge's own bone already stands out of its declared plane at the bind, in degrees.
     *
     * The plane is a bound on *excursion*, so a stance that leaves the plane by θ has that much to
     * spend before a pose is bending the joint somewhere it was never meant to go: the athletic
     * bodies bind with their elbows flat in the lateral plane (0 degrees, unchanged), and an A-pose
     * spends its abduction instead of having every elbow correction undo it.
     */
    private fun bindDeviation(node: Int): Float {
        if (jointLimit[node]?.hinge != true || boneVectorLength[node] < MIN_BONE_METRES) return 0f
        val along = (boneVector[node * 3] * hingeAxis[node * 3] +
            boneVector[node * 3 + 1] * hingeAxis[node * 3 + 1] +
            boneVector[node * 3 + 2] * hingeAxis[node * 3 + 2]) / boneVectorLength[node]
        return asin(abs(along).coerceIn(0f, 1f)) * RomProfile.RAD_TO_DEG
    }

    /** Local rotations implied by the incoming world transforms; the solver's source of truth. */
    private fun deriveLocals() {
        for (i in order.indices) {
            val node = order[i]
            val parent = parentOf[node]
            if (parent >= 0 && indexOfNode[parent] >= 0) {
                RigQuatMath.conjugate(quatA, 0, world, parent * 4)
                RigQuatMath.multiply(local, node * 4, quatA, 0, world, node * 4)
            } else {
                RigQuatMath.copy(local, node * 4, world, node * 4)
            }
            RigQuatMath.normalize(local, node * 4)
        }
    }

    /**
     * Fills `out[o..o+2]` with [node]'s bone vector in the node's own frame and answers its length.
     *
     * The bone is the segment towards the joint the chain runs into — the one the limb's own aim
     * carries, and the one a goniometer is laid along. A coincident joint has no segment of its own
     * (the spine sits on the hips, the shoulder on the chest), so it resolves down its chain to the
     * first child that travels; a leaf (a toe, a fingertip) has none at all, and its bone is the link
     * it hangs from.
     */
    private fun resolveBoneVector(node: Int, out: FloatArray, o: Int): Float {
        var current = node
        while (true) {
            var best = -1
            var bestLength = 0f
            val children = rig.nodes[current].children
            if (children.isNotEmpty()) best = children[0]
            for (k in children.indices) {
                val child = children[k]
                val t = rig.nodes[child].translation
                val length = sqrt(t[0] * t[0] + t[1] * t[1] + t[2] * t[2])
                if (length > bestLength) {
                    bestLength = length
                    best = child
                }
            }
            if (best >= 0 && bestLength >= MIN_BONE_METRES) {
                val t = rig.nodes[best].translation
                out[o] = t[0]; out[o + 1] = t[1]; out[o + 2] = t[2]
                return bestLength
            }
            if (best < 0) break
            // Every child is coincident, so the next real segment starts where this joint does.
            current = best
        }
        val t = rig.nodes[node].translation
        out[o] = t[0]; out[o + 1] = t[1]; out[o + 2] = t[2]
        return sqrt(t[0] * t[0] + t[1] * t[1] + t[2] * t[2])
    }

    /** Unit world direction of [node]'s own bone: the vector the joint aims and its range bounds. */
    private fun direction(node: Int, out: FloatArray): Boolean = directionIn(node, node, out)

    /**
     * Unit direction of [node]'s bone as [frame]'s world rotation carries it.
     *
     * A joint angle is one bone seen twice: through the joint's rotation and through its reference's.
     * Reading the reference's *own* bone instead would report the rest offset as if it were
     * excursion — the shin stands 90 degrees from the foot at rest and the thigh 180 from the pelvis'
     * up axis — so no joint could read the angle it is actually at.
     */
    private fun directionIn(frame: Int, node: Int, out: FloatArray): Boolean {
        if (boneVectorLength[node] < MIN_BONE_METRES) return false
        RigQuatMath.rotateVector(
            out, 0, world, frame * 4,
            boneVector[node * 3], boneVector[node * 3 + 1], boneVector[node * 3 + 2]
        )
        val length = sqrt(out[0] * out[0] + out[1] * out[1] + out[2] * out[2])
        if (length < 1e-6f) return false
        out[0] /= length; out[1] /= length; out[2] /= length
        return true
    }

    /** Recomputes world rotations and positions for [node]'s subtree from the current locals. */
    private fun propagate(node: Int) {
        val from = indexOfNode[node]
        if (from < 0) return
        for (k in from + 1 until order.size) {
            val child = order[k]
            val parent = parentOf[child]
            if (indexOfNode[parent] < from) continue
            RigQuatMath.multiply(world, child * 4, world, parent * 4, local, child * 4)
        }
        for (k in from + 1 until order.size) {
            val child = order[k]
            val parent = parentOf[child]
            if (indexOfNode[parent] < from) continue
            RigQuatMath.rotateVector(
                position, child * 3, world, parent * 4,
                localOffset[child * 3], localOffset[child * 3 + 1], localOffset[child * 3 + 2]
            )
            position[child * 3] += position[parent * 3]
            position[child * 3 + 1] += position[parent * 3 + 1]
            position[child * 3 + 2] += position[parent * 3 + 2]
        }
    }

    private companion object {
        const val ITERATIONS = 4
        const val CAPSULE_PASSES = 2
        const val ROM_TOLERANCE_DEG = 0.25f
        const val MIN_BONE_METRES = 1e-4f
        const val PENETRATION_TOLERANCE_M = 0.0005f
        const val PROJECTION_GAIN = 0.8f
        const val MAX_PROJECTION_RAD = 0.35f
        const val MAX_SETTLE_RAD = 1.2f

        /** Each pass only takes its share of the overlap, so a deep contact needs several to land. */
        const val SETTLE_PASSES = 10
        const val GROUND_TOLERANCE_M = 0.0002f
        const val SOLE_DROP_METRES = 0.0725f
        val FOOT_PROBES = arrayOf("LeftFoot", "RightFoot", "LeftToeBase", "RightToeBase")
        val SIDE_PREFIX = arrayOf("Left", "Right")
    }
}
