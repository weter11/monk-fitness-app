package com.monkfitness.app.character

import kotlin.math.sqrt

/**
 * The secondary-motion chains a rig can carry, built from bone names rather than authored in an asset.
 *
 * A shipped body declares none: its hands are driven by the exercise pose and the delicate motion a
 * spring adds is not wanted on a training animation. [digits] is the chain set the debug host installs
 * so a device run can see the articulated hand move and a screenshot can prove it.
 */
object SpringChains {

    /**
     * One chain per digit over its two distal joints, curled toward the palm. The proximal joint is the
     * frozen pose bone: it stays where the retargeter puts it, and only the phalanges a grip would bend
     * are simulated.
     */
    fun digits(rig: GltfRig, curl: Float = 1.0f, radius: Float = 0.006f): List<SpringChain> {
        val rest = rig.restWorldTranslations()
        val rotations = rig.restWorldRotations()
        val out = ArrayList<SpringChain>(10)
        for (side in 0 until 2) {
            val prefix = if (side == 0) "Left" else "Right"
            val proximal = arrayOf(
                prefix + "HandThumb", prefix + "HandIndex", prefix + "HandMiddle",
                prefix + "HandRing", prefix + "HandPinky"
            )
            var palmX = rest[rig.nodeByName(prefix + "Hand")!!][0]
            var palmY = rest[rig.nodeByName(prefix + "Hand")!!][1]
            var palmZ = rest[rig.nodeByName(prefix + "Hand")!!][2]
            var seen = 1
            for (name in proximal) {
                val index = rig.nodeByName(name) ?: continue
                palmX += rest[index][0]
                palmY += rest[index][1]
                palmZ += rest[index][2]
                seen++
            }
            palmX /= seen
            palmY /= seen
            palmZ /= seen
            for (name in proximal) {
                val rootName = name + "2"
                val tipName = name + "3"
                val bones = if (rig.nodeByName(tipName) != null) listOf(rootName, tipName)
                else listOf(rootName)
                if (rig.nodeByName(bones[0]) == null) continue
                val root = rig.nodeByName(bones[0])!!
                val anchor = rig.nodes[root].parent
                val dx = rest[root][0] - rest[anchor][0]
                val dy = rest[root][1] - rest[anchor][1]
                val dz = rest[root][2] - rest[anchor][2]
                val dl = sqrt(dx * dx + dy * dy + dz * dz)
                var ix = palmX - rest[root][0]
                var iy = palmY - rest[root][1]
                var iz = palmZ - rest[root][2]
                val il = sqrt(ix * ix + iy * iy + iz * iz)
                var axis = FloatArray(3)
                if (dl > 1e-6f && il > 1e-6f) {
                    val ax = dy * iz - dz * iy
                    val ay = dz * ix - dx * iz
                    val az = dx * iy - dy * ix
                    val len = sqrt(ax * ax + ay * ay + az * az)
                    if (len > 1e-6f) axis = floatArrayOf(ax / len, ay / len, az / len)
                }
                // The solver bends the offset in the parent's frame, so the world axis is carried there.
                val parentRotation = rotations[anchor]
                val basis = floatArrayOf(parentRotation.x, parentRotation.y, parentRotation.z, parentRotation.w)
                val inverse = FloatArray(4)
                RigQuatMath.conjugate(inverse, 0, basis, 0)
                val local = FloatArray(3)
                RigQuatMath.rotateVector(local, 0, inverse, 0, axis[0], axis[1], axis[2])
                out += SpringChain(
                    name = "digit:" + bones[0],
                    bones = bones,
                    stiffness = 55f,
                    drag = 6f,
                    // A finger is not free cloth: gravity is a hint, the rest arc is the shape.
                    gravityScale = 0.12f,
                    restCurl = if (bones.size > 1) curl else 0f,
                    curlAxis = local,
                    radius = radius
                )
            }
        }
        return out
    }
}
