package com.monkfitness.app.character

/**
 * Where one section's vertices and its two triangle ranges live inside a partition's merged buffers.
 *
 * A section's belly and its tendon ends are separate primitives — the same vertices, drawn under two
 * material instances — so each section carries one index range in each of the partition's two index
 * buffers.
 */
internal class MuscleSectionSlice(
    val vertexOffset: Int,
    val vertexCount: Int,
    val bellyIndexOffset: Int,
    val bellyIndexCount: Int,
    val tendonIndexOffset: Int,
    val tendonIndexCount: Int
)

/**
 * The partition's sections laid out back to back in one vertex buffer and two index buffers, with
 * each section's slices kept so a hide or a selection can rewrite just that section.
 */
internal class MuscleSectionLayout private constructor(
    val slices: List<MuscleSectionSlice>,
    val vertexCount: Int,
    val bellyIndexCount: Int,
    val tendonIndexCount: Int
) {

    fun slice(section: Int): MuscleSectionSlice = slices[section]

    companion object {

        fun of(sections: List<MuscleSectionMesh>): MuscleSectionLayout =
            ofCounts(sections.map { Triple(it.vertexCount, it.bellyIndices.size, it.tendonIndices.size) })

        /** Tests and fixtures can lay out sizes without a GLB; the arithmetic is the same one. */
        fun ofSizes(counts: List<Pair<Int, Int>>): MuscleSectionLayout =
            ofCounts(counts.map { (vertices, indices) -> Triple(vertices, indices, 0) })

        /** `vertices`, `belly indices`, `tendon indices` per section, in draw order. */
        fun ofCounts(counts: List<Triple<Int, Int, Int>>): MuscleSectionLayout {
            require(counts.isNotEmpty()) { "a merged partition needs at least one section" }
            val slices = ArrayList<MuscleSectionSlice>(counts.size)
            var vertex = 0
            var belly = 0
            var tendon = 0
            for ((order, count) in counts.withIndex()) {
                val (vertices, bellyIndices, tendonIndices) = count
                require(vertices > 0) { "section $order has no vertex" }
                require(bellyIndices > 0 && bellyIndices % 3 == 0) { "section $order has no belly triangle" }
                require(tendonIndices >= 0 && tendonIndices % 3 == 0) {
                    "section $order's tendon range is not whole triangles"
                }
                slices += MuscleSectionSlice(vertex, vertices, belly, bellyIndices, tendon, tendonIndices)
                vertex += vertices
                belly += bellyIndices
                tendon += tendonIndices
            }
            return MuscleSectionLayout(slices, vertex, belly, tendon)
        }
    }
}
