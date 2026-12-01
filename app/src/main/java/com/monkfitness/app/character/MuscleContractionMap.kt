package com.monkfitness.app.character

/**
 * The join between the atlas's muscle ids and the renderer's joint channels.
 *
 * It lives beside the stage but is read by the composition root and by the gates: the stage itself is
 * handed numbers, so no muscle name ever reaches the draw path. A section key is `"<muscle>_<side>"`,
 * which is the identity the exported partitions already carry.
 */
internal object MuscleContractionMap {

    /** Which joint channel shortens each muscle the atlas carries, or null for one no joint drives. */
    fun channelOf(muscle: String): ContractionChannel? = when (muscle) {
        "biceps_brachii", "brachialis", "brachioradialis", "flexor_carpi_radialis" -> ContractionChannel.ELBOW
        "triceps_brachii" -> ContractionChannel.ELBOW_CO
        "pectoralis_major", "deltoid", "serratus_anterior" -> ContractionChannel.SHOULDER
        "latissimus_dorsi", "infraspinatus", "teres_major", "trapezius",
        "rhomboid_major", "levator_scapulae" -> ContractionChannel.SHOULDER_CO
        "psoas_major", "iliacus", "rectus_femoris", "tensor_fasciae_latae" -> ContractionChannel.HIP
        "gluteus_maximus", "gluteus_medius", "piriformis" -> ContractionChannel.HIP_CO
        "biceps_femoris", "semitendinosus", "gastrocnemius", "tibialis_anterior" -> ContractionChannel.KNEE
        "vastus_lateralis" -> ContractionChannel.KNEE_CO
        "rectus_abdominis", "external_oblique", "internal_oblique", "transversus_abdominis",
        "erector_spinae", "sternocleidomastoid", "splenius_capitis" -> ContractionChannel.CORE
        else -> null
    }

    /** `channel * sides + side` for a section key, or `-1` when no channel drives it. */
    fun sectionIndexOf(key: String): Int {
        val cut = key.lastIndexOf('_')
        if (cut <= 0) return -1
        val side = when (key.substring(cut + 1)) {
            "A" -> 0
            "P" -> 1
            else -> return -1
        }
        val channel = channelOf(key.substring(0, cut)) ?: return -1
        return channel.ordinal * MuscleContraction.SIDE_COUNT + side
    }
}
