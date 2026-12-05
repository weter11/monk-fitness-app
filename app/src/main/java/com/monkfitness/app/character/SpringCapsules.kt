package com.monkfitness.app.character

/**
 * The body's collision capsules, written in the layout the spring solver reads — one frame, one array.
 *
 * The solver already takes capsule segments from [BiomechanicsSolver] when a pose is being constrained
 * and the claim runs on the frame the pose produced, but a session with the muscle layer hidden has no
 * biomechanics pass at all, and a garment then hangs through the thighs. This is the same set of
 * capsules ([BodyCapsuleSet], measured off the preset's own body) written from the frame's own bone
 * transforms, so the sash and hem collide with the body whether or not anything else is solving.
 *
 * The array is sized once and rewritten in place; [write] allocates nothing.
 */
class SpringCapsules(
    private val rig: GltfRig,
    private val set: BodyCapsuleSet
) {

    /** `[ax, ay, az, bx, by, bz, radius]` per capsule, the solver's own stride. */
    val segments = FloatArray(set.size * SpringBoneSolver.CAPSULE_STRIDE)

    private val node = IntArray(set.size)
    private val radius = FloatArray(set.size)
    private val localStart = FloatArray(set.size * 3)
    private val localEnd = FloatArray(set.size * 3)
    private val active = BooleanArray(set.size)
    private val inverse = FloatArray(rig.nodes.size * 4)

    init {
        val rest = rig.restWorldTranslations()
        val rotations = rig.restWorldRotations()
        for (index in 0 until rig.nodes.size) {
            val q = rotations[index]
            inverse[index * 4] = -q.x
            inverse[index * 4 + 1] = -q.y
            inverse[index * 4 + 2] = -q.z
            inverse[index * 4 + 3] = q.w
        }
        for (index in set.capsules.indices) {
            val capsule = set.capsules[index]
            val head = rig.nodeByName(capsule.bone)
            val tail = rig.nodeByName(capsule.tailBone)
            if (head == null || tail == null) {
                active[index] = false
                continue
            }
            active[index] = true
            node[index] = head
            radius[index] = capsule.radius
            // The capsule's axis runs between two rig joints, parameterised along the bind offset; the
            // offsets are carried in the bone's own frame so a rotated bone carries its capsule.
            for (axis in 0 until 3) {
                val direction = rest[tail][axis] - rest[head][axis]
                val start = rest[head][axis] + direction * capsule.startFraction
                val end = rest[head][axis] + direction * capsule.endFraction
                localStart[index * 3 + axis] = start - rest[head][axis]
                localEnd[index * 3 + axis] = end - rest[head][axis]
            }
            // Carried into the bone's own frame so a rotated bone carries its capsule with it.
            val slot = index * 3
            RigQuatMath.rotateVector(
                localStart, slot, inverse, head * 4,
                localStart[slot], localStart[slot + 1], localStart[slot + 2]
            )
            RigQuatMath.rotateVector(
                localEnd, slot, inverse, head * 4,
                localEnd[slot], localEnd[slot + 1], localEnd[slot + 2]
            )
        }
    }

    /** Rewrites every capsule from [worldRotations] and [worldPositions]; returns the same array. */
    fun write(worldRotations: FloatArray, worldPositions: Array<FloatArray>): FloatArray {
        for (index in 0 until set.size) {
            val out = index * SpringBoneSolver.CAPSULE_STRIDE
            if (!active[index]) {
                // A capsule whose bones the rig does not carry is parked at the origin with no radius,
                // which the solver's own overlap test never reports.
                for (slot in 0 until SpringBoneSolver.CAPSULE_STRIDE) segments[out + slot] = 0f
                continue
            }
            val bone = node[index]
            val rotation = bone * 4
            val position = worldPositions[bone]
            RigQuatMath.rotateVector(
                segments, out, worldRotations, rotation,
                localStart[index * 3], localStart[index * 3 + 1], localStart[index * 3 + 2]
            )
            RigQuatMath.rotateVector(
                segments, out + 3, worldRotations, rotation,
                localEnd[index * 3], localEnd[index * 3 + 1], localEnd[index * 3 + 2]
            )
            for (axis in 0 until 3) {
                segments[out + axis] += position[axis]
                segments[out + 3 + axis] += position[axis]
            }
            segments[out + 6] = radius[index]
        }
        return segments
    }
}
