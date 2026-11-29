package com.monkfitness.app.ui.navigation

/**
 * Where a cold start lands. Onboarding until it is behind the user, the home tab after — never a
 * diagnostic host or a character viewer, which exist only behind an explicit intent or a tap.
 *
 * The routes live here rather than inline in the graph so the decision can be asserted without a
 * device: a launcher that resolved to a rig screen is a routing defect, not a rendering one.
 */
object ColdStart {

    const val HOME = "home"

    const val ONBOARDING = "onboarding"

    fun route(onboardingCompleted: Boolean): String =
        if (onboardingCompleted) HOME else ONBOARDING
}
