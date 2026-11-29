package com.monkfitness.app.ui.screens

/** Which layout draws the exercise screen's one character stage. */
enum class HeroStageLayout { CARD, OVERLAY }

/**
 * The exercise screen's fullscreen rules, kept out of the composable so they can be asserted.
 *
 * The stage is a single composition moved between two layouts, so exactly one layout may draw it: two
 * live movable slots are a composition error, and a rebuilt one loses the engine, the camera and the
 * rep behind a black frame. The back gesture belongs to the overlay, and the full control bar belongs
 * to whichever layout has the height for it.
 */
object HeroFullscreen {

    fun layoutOf(isFullscreen: Boolean): HeroStageLayout =
        if (isFullscreen) HeroStageLayout.OVERLAY else HeroStageLayout.CARD

    /** True when system back must close the overlay instead of popping the screen under it. */
    fun consumesBack(isFullscreen: Boolean): Boolean = isFullscreen

    /** True when the stage draws its whole control bar, which only the full-bleed layout has room for. */
    fun showsFullBar(isFullscreen: Boolean): Boolean = isFullscreen
}
