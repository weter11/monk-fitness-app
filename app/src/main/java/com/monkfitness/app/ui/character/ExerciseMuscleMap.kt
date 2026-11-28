package com.monkfitness.app.ui.character

import com.monkfitness.app.anatomy.MuscleInstanceId
import com.monkfitness.app.character.MuscleHighlightPlan

/**
 * Which muscles a motion trains, in the anatomy atlas's own vocabulary.
 *
 * The atlas authors the muscles; the catalogue authors the exercises; neither knows the other, so the
 * join is this table and nothing else. It is keyed by the animation the character plays rather than by
 * a day, a phase or a schedule mode: the same exercise highlights the same muscles in the 56-day
 * program and in any workout generated later, because no position in a program is an input here.
 */
object ExerciseMuscleMap {

    /** One motion's movers and its stabilisers, as atlas muscle ids. */
    class Roles(val primary: List<String>, val secondary: List<String>)

    private val roles: Map<String, Roles> = mapOf(
        "world_greatest_stretch" to Roles(
            listOf("psoas_major", "biceps_femoris"),
            listOf("gluteus_maximus", "erector_spinae", "latissimus_dorsi")
        ),
        "birddog_hold" to Roles(
            listOf("erector_spinae", "transversus_abdominis"),
            listOf("gluteus_maximus", "deltoid")
        ),
        "birddog_reps" to Roles(
            listOf("erector_spinae", "transversus_abdominis"),
            listOf("gluteus_maximus", "deltoid")
        ),
        "cat_cow_reps" to Roles(
            listOf("erector_spinae", "rectus_abdominis"),
            listOf("latissimus_dorsi", "gluteus_maximus")
        ),
        "superman_prone" to Roles(
            listOf("erector_spinae", "gluteus_maximus"),
            listOf("semitendinosus", "trapezius", "deltoid")
        ),
        "pushup_standard" to Roles(
            listOf("pectoralis_major", "triceps_brachii"),
            listOf("deltoid", "serratus_anterior", "rectus_abdominis")
        ),
        "pushup_wide" to Roles(
            listOf("pectoralis_major"),
            listOf("deltoid", "triceps_brachii", "serratus_anterior")
        ),
        "pushup_military" to Roles(
            listOf("deltoid", "triceps_brachii"),
            listOf("pectoralis_major", "serratus_anterior")
        ),
        "pushup_knee" to Roles(
            listOf("pectoralis_major", "triceps_brachii"),
            listOf("deltoid", "rectus_abdominis")
        ),
        "pushup_diamond" to Roles(
            listOf("triceps_brachii"),
            listOf("pectoralis_major", "deltoid")
        ),
        "pushup_decline" to Roles(
            listOf("deltoid", "pectoralis_major"),
            listOf("triceps_brachii", "serratus_anterior")
        ),
        "pike_pushup_standard" to Roles(
            listOf("deltoid"),
            listOf("triceps_brachii", "trapezius", "serratus_anterior")
        ),
        "squat_standard" to Roles(
            listOf("rectus_femoris", "gluteus_maximus"),
            listOf("vastus_lateralis", "biceps_femoris", "erector_spinae")
        ),
        "squat_sumo" to Roles(
            listOf("gluteus_maximus", "vastus_lateralis"),
            listOf("rectus_femoris", "erector_spinae")
        ),
        "squat_jump" to Roles(
            listOf("rectus_femoris", "gastrocnemius"),
            listOf("gluteus_maximus", "vastus_lateralis")
        ),
        "deep_squat_hold" to Roles(
            listOf("gluteus_maximus", "rectus_femoris"),
            listOf("biceps_femoris", "erector_spinae")
        ),
        "couch_stretch_hold" to Roles(
            listOf("rectus_femoris", "psoas_major"),
            listOf("gluteus_maximus", "iliacus")
        ),
        "hip_flexor_stretch_hold" to Roles(
            listOf("psoas_major", "iliacus"),
            listOf("rectus_femoris", "tensor_fasciae_latae")
        ),
        "thoracic_rotations_reps" to Roles(
            listOf("erector_spinae", "external_oblique"),
            listOf("latissimus_dorsi", "trapezius")
        ),
        "thoracic_extension_reps" to Roles(
            listOf("erector_spinae"),
            listOf("trapezius", "latissimus_dorsi")
        ),
        "hamstring_stretch_hold" to Roles(
            listOf("biceps_femoris", "semitendinosus"),
            listOf("gastrocnemius", "erector_spinae")
        ),
        "glute_bridge_standard" to Roles(
            listOf("gluteus_maximus"),
            listOf("biceps_femoris", "semitendinosus", "erector_spinae")
        ),
        "pelvic_tilt_standard" to Roles(
            listOf("rectus_abdominis", "transversus_abdominis"),
            listOf("gluteus_maximus", "erector_spinae")
        ),
        "burpee_standard" to Roles(
            listOf("rectus_femoris", "pectoralis_major"),
            listOf("gluteus_maximus", "triceps_brachii", "gastrocnemius")
        ),
        "face_pull_banded" to Roles(
            listOf("rhomboid_major", "trapezius"),
            listOf("deltoid", "infraspinatus", "teres_major")
        ),
        "scapular_retraction_hold" to Roles(
            listOf("rhomboid_major", "trapezius"),
            listOf("levator_scapulae", "infraspinatus")
        ),
        "wall_slide_standard" to Roles(
            listOf("trapezius", "serratus_anterior"),
            listOf("deltoid", "rhomboid_major")
        ),
        "cobra_stretch_hold" to Roles(
            listOf("erector_spinae"),
            listOf("gluteus_maximus", "latissimus_dorsi")
        ),
        "side_plank_standard" to Roles(
            listOf("external_oblique", "transversus_abdominis"),
            listOf("gluteus_medius", "deltoid")
        ),
        "plank_standard" to Roles(
            listOf("rectus_abdominis", "transversus_abdominis"),
            listOf("external_oblique", "deltoid", "serratus_anterior")
        ),
        "pullup_standard" to Roles(
            listOf("latissimus_dorsi", "biceps_brachii"),
            listOf("teres_major", "rhomboid_major", "brachialis")
        ),
        "chinup_standard" to Roles(
            listOf("biceps_brachii", "latissimus_dorsi"),
            listOf("brachialis", "rhomboid_major")
        ),
        "pullup_neutral" to Roles(
            listOf("latissimus_dorsi", "brachialis"),
            listOf("teres_major", "brachioradialis")
        ),
        "pullup_wide" to Roles(
            listOf("latissimus_dorsi", "teres_major"),
            listOf("biceps_brachii", "rhomboid_major")
        ),
        "dead_hang" to Roles(
            listOf("flexor_carpi_radialis", "latissimus_dorsi"),
            listOf("teres_major", "trapezius")
        ),
        "arm_circles_hold" to Roles(
            listOf("deltoid"),
            listOf("trapezius", "serratus_anterior")
        ),
        "hip_cars_standard" to Roles(
            listOf("gluteus_medius", "piriformis"),
            listOf("iliacus", "tensor_fasciae_latae")
        ),
        "lunge_forward" to Roles(
            listOf("rectus_femoris", "gluteus_maximus"),
            listOf("vastus_lateralis", "biceps_femoris", "gluteus_medius")
        ),
        "lunge_reverse" to Roles(
            listOf("gluteus_maximus", "rectus_femoris"),
            listOf("biceps_femoris", "gluteus_medius")
        ),
        "lunge_side" to Roles(
            listOf("gluteus_medius", "vastus_lateralis"),
            listOf("rectus_femoris", "tensor_fasciae_latae")
        ),
        "cossack_squat" to Roles(
            listOf("gluteus_medius", "rectus_femoris"),
            listOf("vastus_lateralis", "erector_spinae")
        ),
        "step_up_standard" to Roles(
            listOf("rectus_femoris", "gluteus_maximus"),
            listOf("vastus_lateralis", "biceps_femoris")
        ),
        "dead_bug_standard" to Roles(
            listOf("transversus_abdominis", "rectus_abdominis"),
            listOf("psoas_major", "external_oblique")
        ),
        "leg_raise_standard" to Roles(
            listOf("rectus_abdominis"),
            listOf("psoas_major", "transversus_abdominis")
        ),
        "mountain_climber_standard" to Roles(
            listOf("rectus_abdominis", "iliacus"),
            listOf("psoas_major", "rectus_femoris", "deltoid")
        ),
        "kb_swing_backpack" to Roles(
            listOf("gluteus_maximus", "erector_spinae"),
            listOf("biceps_femoris", "deltoid")
        ),
        "reverse_snow_angel_prone" to Roles(
            listOf("trapezius", "rhomboid_major"),
            listOf("infraspinatus", "erector_spinae", "deltoid")
        ),
        "scapular_pullup_deadhang" to Roles(
            listOf("trapezius", "latissimus_dorsi"),
            listOf("rhomboid_major", "teres_major")
        ),
        "lat_stretch_hold" to Roles(
            listOf("latissimus_dorsi", "teres_major"),
            listOf("serratus_anterior", "erector_spinae")
        ),
        "horse_stance_hold" to Roles(
            listOf("vastus_lateralis", "rectus_femoris", "gluteus_medius"),
            listOf("erector_spinae")
        ),
        "wall_sit_hold" to Roles(
            listOf("vastus_lateralis", "rectus_femoris"),
            listOf("gluteus_maximus", "gastrocnemius")
        ),
        "ankle_mobility_standard" to Roles(
            listOf("tibialis_anterior", "gastrocnemius"),
            listOf("biceps_femoris")
        ),
        "calf_stretch_hold" to Roles(
            listOf("gastrocnemius"),
            listOf("biceps_femoris", "tibialis_anterior")
        ),
        "row_standard" to Roles(
            listOf("latissimus_dorsi", "rhomboid_major"),
            listOf("biceps_brachii", "teres_major", "trapezius")
        ),
        "dip_parallel_bar" to Roles(
            listOf("triceps_brachii", "pectoralis_major"),
            listOf("deltoid", "serratus_anterior")
        ),
        "band_pull_aparts_standard" to Roles(
            listOf("rhomboid_major", "trapezius"),
            listOf("infraspinatus", "teres_major")
        ),
        "yt_raises_standard" to Roles(
            listOf("trapezius", "rhomboid_major"),
            listOf("deltoid", "infraspinatus")
        ),
        "hip_circles_hold" to Roles(
            listOf("iliacus", "gluteus_medius"),
            listOf("psoas_major", "piriformis")
        ),
        "leg_swings_hold" to Roles(
            listOf("iliacus", "rectus_femoris"),
            listOf("gluteus_medius", "biceps_femoris")
        ),
        "ninety_ninety_hips" to Roles(
            listOf("piriformis", "gluteus_medius"),
            listOf("biceps_femoris", "tensor_fasciae_latae")
        ),
        "piriformis_stretch_hold" to Roles(
            listOf("piriformis"),
            listOf("gluteus_maximus", "gluteus_medius")
        ),
        "chin_tuck_standard" to Roles(
            listOf("sternocleidomastoid", "splenius_capitis"),
            listOf("levator_scapulae", "trapezius")
        ),
        "neck_circles_hold" to Roles(
            listOf("sternocleidomastoid", "splenius_capitis"),
            listOf("levator_scapulae")
        ),
        "shoulder_cars_standard" to Roles(
            listOf("deltoid", "infraspinatus"),
            listOf("trapezius", "serratus_anterior", "levator_scapulae")
        ),
        "jumping_jack_standard" to Roles(
            listOf("deltoid", "gastrocnemius"),
            listOf("gluteus_medius", "rectus_femoris")
        ),
        "child_pose_hold" to Roles(
            listOf("erector_spinae", "latissimus_dorsi"),
            listOf("gluteus_maximus")
        )
    )

    /** Every motion the table names, so a coverage test can hold it against the animation registry. */
    val animationIds: Set<String> get() = roles.keys

    /** The motion's roles, or null when this animation trains nothing the atlas authors. */
    fun rolesFor(animationId: String): Roles? = roles[animationId]

    /** Every muscle id the table names, both roles of every motion. */
    val muscleIds: Set<String> get() = roles.values.flatMapTo(HashSet<String>()) { it.primary + it.secondary }

    /**
     * The plan [animationId] drives, resolved against the sections the frame carries. Both sides of a
     * paired muscle light, and an id the atlas does not carry contributes nothing rather than shifting
     * the indices that follow it.
     */
    fun planFor(animationId: String, instances: List<MuscleInstanceId>): MuscleHighlightPlan {
        val spec = roles[animationId] ?: return MuscleHighlightPlan.NONE
        return MuscleHighlightPlan(
            instancesOf(spec.primary, instances),
            instancesOf(spec.secondary, instances)
        )
    }

    private fun instancesOf(ids: List<String>, instances: List<MuscleInstanceId>): IntArray {
        val sections = ArrayList<Int>(ids.size * 2)
        for (section in instances.indices) {
            if (instances[section].muscleId in ids) sections += section
        }
        return sections.toIntArray()
    }
}
