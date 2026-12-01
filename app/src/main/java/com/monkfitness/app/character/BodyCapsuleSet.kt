package com.monkfitness.app.character

/**
 * The body's collision capsules, bound to rig bones.
 *
 * A capsule is the *core* of the limb — the volume the soft tissue and the garment wrap — not the
 * skin's own extent, so two limbs that touch at rest (forearms beside the thighs) are not reported
 * as clipping. Its axis runs between two rig joints, parameterised by [startFraction] and
 * [endFraction] along the bone's bind offset, and it rides the bone as the pose rotates it.
 *
 * [evasionWeight] says how much of a resolved penetration this part gives up: the trunk holds, the
 * limbs yield, so a forearm pressed into the ribcage moves the arm.
 */
class BodyCapsule(
    val id: String,
    val bone: String,
    val tailBone: String,
    val startFraction: Float,
    val endFraction: Float,
    val radius: Float,
    val evasionWeight: Float
)

/**
 * A pair of capsules whose gap the solver watches. The required gap is measured on the bind stance
 * by [BodyCapsuleSet.pairsOf], not carried here: it depends on where the pair already sits.
 */
class CapsulePair(val a: Int, val b: Int)

/**
 * One preset's capsule set: radii measured off that preset's own body mesh (mid-band radial extent)
 * and the pair clearances measured on its bind stance, so a preset's own stance is always satisfied.
 */
class BodyCapsuleSet(
    val capsules: List<BodyCapsule>,
    val pairs: List<CapsulePair>
) {
    val size: Int get() = capsules.size

    companion object {

        /** Skin-plus-apparel clearance the solver keeps between two capsules that clear at bind. */
        const val CLEARANCE_METRES: Float = 0.008f

        /** Floats per capsule in the solver's scratch layout: `[ax, ay, az, bx, by, bz]`. */
        const val STRIDE: Int = CapsuleGeometry.STRIDE

        /**
         * How far an arm may sink into the trunk before it counts as clipping.
         *
         * A capsule pair cannot tell "the forearm is resting on the ribs" from "the forearm is inside
         * the ribs": both are a core overlap. Fifteen millimetres is the depth at which the drawn
         * surface stops touching and starts interpenetrating (a forearm is 45 mm across, so this is a
         * third of its own thickness), and it is only granted arm-to-trunk — two limbs have no such
         * excuse, and their band stays at the clearance.
         */
        const val ARM_TRUNK_CONTACT_METRES: Float = 0.015f

        /** True when [a] and [b] are an arm and the trunk, the one pair with a contact allowance. */
        fun armToTrunk(a: BodyCapsule, b: BodyCapsule): Boolean {
            val armA = a.id.contains("arm")
            val armB = b.id.contains("arm")
            val trunkA = a.id == PELVIS || a.id == CHEST || a.id == HEAD
            val trunkB = b.id == PELVIS || b.id == CHEST || b.id == HEAD
            return (armA && trunkB) || (armB && trunkA)
        }

        private const val HEAD = "head"
        private const val CHEST = "chest"
        private const val PELVIS = "pelvis"
        private const val UPPER_ARM = "upper_arm"
        private const val FOREARM = "forearm"
        private const val THIGH = "thigh"
        private const val CALF = "calf"

        /**
         * Radii in metres: the *core* of each part — the skeletal envelope the garment hangs on,
         * measured at roughly half the mesh's mid-band radial extent — not the skin's own surface.
         * Two limbs that rest against each other at bind (a forearm beside a thigh) have surfaces in
         * contact; only their cores staying apart means nothing is passing through the body.
         */
        fun forPreset(preset: CharacterPreset): BodyCapsuleSet {
            val side = preset == CharacterPreset.FEMALE_ATHLETIC
            fun r(part: String): Float = when (part) {
                HEAD -> if (side) 0.070f else 0.075f
                CHEST -> if (side) 0.080f else 0.085f
                PELVIS -> if (side) 0.077f else 0.075f
                UPPER_ARM -> if (side) 0.026f else 0.030f
                FOREARM -> if (side) 0.020f else 0.023f
                THIGH -> if (side) 0.043f else 0.047f
                CALF -> if (side) 0.029f else 0.032f
                else -> error("unknown capsule part $part")
            }

            val list = ArrayList<BodyCapsule>(11)
            list += BodyCapsule(PELVIS, "Hips", "Chest", 0f, 0.32f, r(PELVIS), 0f)
            list += BodyCapsule(CHEST, "Hips", "Chest", 0.32f, 1f, r(CHEST), 0f)
            list += BodyCapsule(HEAD, "Head", "HeadTop_End", 0.15f, 0.85f, r(HEAD), 0f)
            for (arm in ARMS) {
                list += BodyCapsule(UPPER_ARM + arm.suffix, arm.upper, arm.fore, 0.2f, 0.8f, r(UPPER_ARM), 0.8f)
                list += BodyCapsule(FOREARM + arm.suffix, arm.fore, arm.hand, 0.2f, 0.8f, r(FOREARM), 0.9f)
            }
            for (leg in LEGS) {
                list += BodyCapsule(THIGH + leg.suffix, leg.upper, leg.lower, 0.3f, 0.7f, r(THIGH), 0.4f)
                list += BodyCapsule(CALF + leg.suffix, leg.lower, leg.foot, 0.2f, 0.9f, r(CALF), 0.4f)
            }
            return BodyCapsuleSet(list, pairsOf(list))
        }

        private class Arm(val suffix: String, val upper: String, val fore: String, val hand: String)
        private class Leg(val suffix: String, val upper: String, val lower: String, val foot: String)

        private val ARMS = listOf(
            Arm("L", "LeftArm", "LeftForeArm", "LeftHand"),
            Arm("R", "RightArm", "RightForeArm", "RightHand")
        )
        private val LEGS = listOf(
            Leg("L", "LeftUpLeg", "LeftLeg", "LeftFoot"),
            Leg("R", "RightUpLeg", "RightLeg", "RightFoot")
        )

        /**
         * Every capsule pair that is not joined directly in the bone hierarchy.
         *
         * A parent and its own child share a joint, so their capsules meet by construction; the
         * clearance question only exists between parts separated by at least one joint. The required
         * gap is the smaller of [CLEARANCE_METRES] and the gap the bind stance already has — a pair
         * that touches at bind (forearm beside the thigh) may not close further, and a pair that
         * clears must keep the full margin.
         */
        private fun pairsOf(capsules: List<BodyCapsule>): List<CapsulePair> {
            val out = ArrayList<CapsulePair>(32)
            for (i in capsules.indices) {
                for (j in i + 1 until capsules.size) {
                    if (joined(capsules[i], capsules[j])) continue
                    out += CapsulePair(i, j)
                }
            }
            return out
        }

        /** True when the two capsules are one continuous volume: parent/child, or inside one another. */
        private fun joined(a: BodyCapsule, b: BodyCapsule): Boolean =
            PARENT[a.bone] == b.bone || PARENT[b.bone] == a.bone || SHARED_VOLUME.contains(a.id to b.id)

        /**
         * Pairs that share a body volume rather than meeting as two parts: the two torso capsules are
         * one column split for measurement, the head sits on the chest through the neck, and the
         * humeral head lives inside the shoulder girdle — the arm's core capsule cannot clear the
         * chest's, because a real deltoid does not.
         */
        private val SHARED_VOLUME: Set<Pair<String, String>> = setOf(
            "pelvis" to "chest",
            "chest" to "head",
            "chest" to "upper_armL",
            "chest" to "upper_armR"
        )

        /** Rig parent per bone, over the bones a capsule is bound to. */
        private val PARENT: Map<String, String> = mapOf(
            "Chest" to "Hips", "Head" to "Neck", "Neck" to "Chest",
            "LeftArm" to "LeftScapula", "LeftForeArm" to "LeftArm",
            "RightArm" to "RightScapula", "RightForeArm" to "RightArm",
            "LeftUpLeg" to "Hips", "LeftLeg" to "LeftUpLeg",
            "RightUpLeg" to "Hips", "RightLeg" to "RightUpLeg"
        )
    }
}
