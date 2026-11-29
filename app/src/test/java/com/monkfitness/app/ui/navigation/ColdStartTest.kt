package com.monkfitness.app.ui.navigation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * A cold start has one destination per onboarding state, and it is an app screen. The graph's other
 * routes — the character host, the validation viewer, an exercise — are reached by a tap or an
 * explicit intent, never by launching the app.
 */
class ColdStartTest {

    @Test
    fun aFinishedOnboardingLandsOnHome() {
        assertEquals(ColdStart.HOME, ColdStart.route(onboardingCompleted = true))
    }

    @Test
    fun aFreshInstallLandsOnOnboarding() {
        assertEquals(ColdStart.ONBOARDING, ColdStart.route(onboardingCompleted = false))
    }

    @Test
    fun theStartDestinationIsNeverARigOrDiagnosticsRoute() {
        val starts = listOf(ColdStart.route(true), ColdStart.route(false))
        val rigRoutes = listOf("validation/", "character", "exercise/", "diagnostics")
        for (start in starts) {
            assertNotEquals("the two states must not share a destination", starts[0], starts[1])
            for (rig in rigRoutes) {
                assertEquals(
                    "a cold start must not land on $rig (got $start)",
                    false,
                    start.contains(rig)
                )
            }
        }
    }
}
