package com.monkfitness.app.character

import com.monkfitness.app.anatomy.AnatomyFrame
import com.monkfitness.app.anatomy.MuscleHeadId
import com.monkfitness.app.anatomy.PathStatus

/**
 * Derives one partition's whole skin palette each frame: the rig's own joint matrices as the base
 * range, then one matrix per helper bone re-sampled from the solved path.
 *
 * A helper's matrix is `world · inverseBind` in the rig's asset space — the same convention
 * [PoseRetargeter] uploads for the body — so both ranges reach one renderable unmodified. Both
 * partitions are skinned from the same solved frame, so a head another partition binds is skipped
 * here rather than refused: one frame, two skins.
 */
class MuscleLayerSkinner(
    private val rig: GltfRig,
    private val binds: HelperBinds,
    heads: List<MuscleHeadId>,
    private val unitsPerMetre: Float,
    pointCapacity: Int
) {

    /** The partition's bind group per frame slot, or -1 for a head this partition does not carry. */
    private val groupBySlot: IntArray

    /**
     * The helper range's inverse binds, taken from the binds this skinner was handed rather than from
     * the asset: the bind is the stance the helper's mesh was clamped in, and a body whose bind the
     * caller re-solved (see [HelperBinds.reboundTo]) must skin against that stance, not the file's.
     */
    private val helperInverseBinds = FloatArray(binds.helperCount * 16)

    init {
        require(unitsPerMetre > 0f) { "unitsPerMetre must be positive, was $unitsPerMetre" }
        require(pointCapacity >= 2) { "pointCapacity $pointCapacity cannot hold a path" }
        require(rig.jointNodes.size == binds.palette) {
            "the rig skins ${rig.jointNodes.size} joints, the binds need ${binds.palette}"
        }
        require(rig.inverseBinds.size >= binds.palette) {
            "the rig carries ${rig.inverseBinds.size} inverse binds for ${binds.palette} joints"
        }
        val inverse = FloatArray(16)
        for (helper in 0 until binds.helperCount) {
            binds.inverseBindInto(helper, inverse)
            inverse.copyInto(helperInverseBinds, helper * 16)
        }
        groupBySlot = IntArray(heads.size) { slot -> binds.groupOf(heads[slot]) }
        var bound = 0
        for (slot in groupBySlot.indices) if (groupBySlot[slot] >= 0) bound++
        require(bound * binds.stationCount == binds.helperCount) {
            "$bound of ${heads.size} frame heads carry ${bound * binds.stationCount} helpers, " +
                "the manifest ${binds.helperCount}: some helper would never be written"
        }
        val seen = BooleanArray(bound)
        for (slot in groupBySlot.indices) {
            val group = groupBySlot[slot]
            if (group < 0) continue
            require(!seen[group]) { "frame slot $slot repeats the ${heads[slot]} helper group" }
            seen[group] = true
        }
    }

    /** Every joint the partition's renderable must accept: the rig's own plus one per helper. */
    val paletteCount: Int get() = binds.palette

    val helperCount: Int get() = binds.helperCount

    /** The rig's own joint count, the size of the base range [write] copies. */
    val skinJoints: Int get() = binds.skinJoints

    /**
     * Fills [out] with [paletteCount] column-major skinning matrices: [body]'s joints first, then the
     * helpers in manifest order. Allocates nothing, so the steady skinning path can run per frame.
     */
    fun write(frame: AnatomyFrame, body: FloatArray, out: FloatArray) {
        val base = binds.skinJoints * 16
        require(body.size >= base) { "body must hold $base floats, was ${body.size}" }
        require(out.size >= paletteCount * 16) { "out must hold ${paletteCount * 16} floats, was ${out.size}" }
        require(frame.headCount == groupBySlot.size) {
            "the frame carries ${frame.headCount} heads, the skinner ${groupBySlot.size}"
        }
        System.arraycopy(body, 0, out, 0, base)
        for (slot in 0 until frame.headCount) {
            val group = groupBySlot[slot]
            if (group < 0) continue
            writeHead(frame, slot, group, out)
        }
    }

    private fun writeHead(frame: AnatomyFrame, slot: Int, group: Int, out: FloatArray) {
        val count = frame.pointCounts[slot]
        val path = frame.statuses[slot] == PathStatus.VALID.ordinal && count >= 2
        val total = if (path) sampler.arcLength(frame, slot, count) else 0.0
        if (!path || !(total > 0.0) || !total.isFinite()) {
            // A head with no path has no frame to follow. Identity leaves its vertices at the bind
            // instead of at NaN or at last frame's pose; the instance is not drawn either way.
            for (station in 0 until binds.stationCount) {
                identityInto(out, helperOffset(group, station))
            }
            return
        }
        val stations = binds.stations
        for (station in 0 until binds.stationCount) {
            val helper = binds.helperIndexOf(group, station)
            sampler.frameInto(frame, slot, count, total, stations[station])
            writeMatrix(sampler.world, helperInverseBinds, helper * 16, out, helperOffset(group, station))
        }
    }

    private fun helperOffset(group: Int, station: Int): Int =
        binds.paletteIndex(binds.helperIndexOf(group, station)) * 16

    private fun writeMatrix(
        world: FloatArray, inverseBind: FloatArray, inverseOffset: Int, out: FloatArray, offset: Int
    ) {
        for (column in 0 until 4) {
            for (row in 0 until 4) {
                var sum = 0f
                for (k in 0 until 4) sum += world[k * 4 + row] * inverseBind[inverseOffset + column * 4 + k]
                out[offset + column * 4 + row] = sum
            }
        }
    }

    private fun identityInto(out: FloatArray, offset: Int) {
        for (entry in 0 until 16) out[offset + entry] = 0f
        out[offset] = 1f
        out[offset + 5] = 1f
        out[offset + 10] = 1f
        out[offset + 15] = 1f
    }

    // Reused every frame: a per-frame allocation here is a per-frame GC cost on the render thread.
    private val sampler = HelperFrameSampler(unitsPerMetre, pointCapacity)
}
