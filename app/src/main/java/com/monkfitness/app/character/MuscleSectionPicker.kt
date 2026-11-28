package com.monkfitness.app.character

/**
 * Ray picking over one partition's merged section geometry, skinned exactly as the GPU skins it.
 *
 * The CPU copy of the positions is the bind pose the vertex buffer was built from, so a tap resolves
 * the ray against `Σ wᵢ · Mᵢ · p` — the same product the vertex shader evaluates. Picking the bind pose
 * instead would answer where a section stood before the pose moved it.
 */
internal class MuscleSectionPicker(
    private val positions: FloatArray,
    private val joints: IntArray,
    private val weights: FloatArray,
    private val bellyIndices: IntArray,
    private val tendonIndices: IntArray,
    private val slices: List<MuscleSectionSlice>
) {

    private val vertexCount = positions.size / 3

    /** The skinned vertices of the pick in progress; reused, because a tap must not allocate 15k points. */
    private val skinned = FloatArray(positions.size)

    private var bestDistance = Float.MAX_VALUE

    private var bestSection = MuscleSectionState.NO_SECTION

    init {
        require(positions.size % 3 == 0) { "positions are ${positions.size} floats, not whole vertices" }
        require(joints.size >= vertexCount * 4) { "joints cover ${joints.size / 4} of $vertexCount vertices" }
        require(weights.size >= vertexCount * 4) { "weights cover ${weights.size / 4} of $vertexCount vertices" }
        require(bellyIndices.size % 3 == 0 && tendonIndices.size % 3 == 0) {
            "a pick reads whole triangles, ${bellyIndices.size}/${tendonIndices.size} indices"
        }
    }

    /**
     * The nearest section along [ray] that [drawn] admits, or `-1` on a miss. [palette] holds the skin's
     * column-major matrices for the frame being picked, so the answer follows the pose on screen.
     */
    fun pick(ray: PickRay, palette: FloatArray, drawn: (Int) -> Boolean): SectionHit? {
        if (slices.isEmpty()) return null
        // A palette is whole 4x4 matrices or it is not a skin: a short one would read past the end.
        if (palette.size < 16 || palette.size % 16 != 0) return null
        skin(palette)
        bestDistance = Float.MAX_VALUE
        bestSection = MuscleSectionState.NO_SECTION
        for (section in slices.indices) {
            if (!drawn(section)) continue
            val slice = slices[section]
            scan(ray, bellyIndices, slice.bellyIndexOffset, slice.bellyIndexCount, section)
            scan(ray, tendonIndices, slice.tendonIndexOffset, slice.tendonIndexCount, section)
        }
        return if (bestSection == MuscleSectionState.NO_SECTION) null else SectionHit(bestSection, bestDistance)
    }

    private fun skin(palette: FloatArray) {
        for (vertex in 0 until vertexCount) {
            val px = positions[vertex * 3]
            val py = positions[vertex * 3 + 1]
            val pz = positions[vertex * 3 + 2]
            var ox = 0f
            var oy = 0f
            var oz = 0f
            for (slot in 0 until 4) {
                val weight = weights[vertex * 4 + slot]
                if (weight <= 0f) continue
                val base = joints[vertex * 4 + slot] * 16
                if (base + 15 >= palette.size) continue
                ox += weight * (palette[base] * px + palette[base + 4] * py + palette[base + 8] * pz + palette[base + 12])
                oy += weight * (palette[base + 1] * px + palette[base + 5] * py + palette[base + 9] * pz + palette[base + 13])
                oz += weight * (palette[base + 2] * px + palette[base + 6] * py + palette[base + 10] * pz + palette[base + 14])
            }
            skinned[vertex * 3] = ox
            skinned[vertex * 3 + 1] = oy
            skinned[vertex * 3 + 2] = oz
        }
    }

    /** Möller–Trumbore over one index range, keeping the nearest hit; both faces count, so a section seen from inside still picks. */
    private fun scan(ray: PickRay, indices: IntArray, offset: Int, count: Int, section: Int) {
        var entry = offset
        val end = offset + count
        while (entry + 2 < end) {
            val a = indices[entry] * 3
            val b = indices[entry + 1] * 3
            val c = indices[entry + 2] * 3
            entry += 3
            val e1x = skinned[b] - skinned[a]
            val e1y = skinned[b + 1] - skinned[a + 1]
            val e1z = skinned[b + 2] - skinned[a + 2]
            val e2x = skinned[c] - skinned[a]
            val e2y = skinned[c + 1] - skinned[a + 1]
            val e2z = skinned[c + 2] - skinned[a + 2]
            val hx = ray.directionY * e2z - ray.directionZ * e2y
            val hy = ray.directionZ * e2x - ray.directionX * e2z
            val hz = ray.directionX * e2y - ray.directionY * e2x
            val determinant = e1x * hx + e1y * hy + e1z * hz
            if (determinant > -1e-9f && determinant < 1e-9f) continue
            val inverse = 1f / determinant
            val sx = ray.originX - skinned[a]
            val sy = ray.originY - skinned[a + 1]
            val sz = ray.originZ - skinned[a + 2]
            val u = inverse * (sx * hx + sy * hy + sz * hz)
            if (u < 0f || u > 1f) continue
            val qx = sy * e1z - sz * e1y
            val qy = sz * e1x - sx * e1z
            val qz = sx * e1y - sy * e1x
            val v = inverse * (ray.directionX * qx + ray.directionY * qy + ray.directionZ * qz)
            if (v < 0f || u + v > 1f) continue
            val distance = inverse * (e2x * qx + e2y * qy + e2z * qz)
            if (distance > 1e-4f && distance < bestDistance) {
                bestDistance = distance
                bestSection = section
            }
        }
    }
}
