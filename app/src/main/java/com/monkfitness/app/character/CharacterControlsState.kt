package com.monkfitness.app.character

/**
 * The live viewport's control strip: open until the user closes it.
 *
 * The strip is the only route to the wardrobe and the room without the debug host, and a collapsed
 * default is exactly what left a device build showing a bare grey figure with nothing on screen to
 * dress it. Collapsing is therefore the user's choice and the state is held per viewport, not derived
 * from the session: a rebuilt session must not re-open a strip the user folded away, and a rotation
 * keeps what the eye last saw.
 */
class CharacterControlsState(expanded: Boolean = true) {

    var expanded: Boolean = expanded
        private set

    /** Flips the strip and returns its new state, so a caller can read what the tap produced. */
    fun toggle(): Boolean {
        expanded = !expanded
        return expanded
    }

    /**
     * Fullscreen has the height for the whole strip, so entering it opens the strip. Leaving it keeps
     * whatever the user chose: exiting must not fold away a strip they opened on the card, and must not
     * re-open one they folded in the overlay.
     */
    fun onFullscreenChange(fullscreen: Boolean) {
        if (fullscreen) expanded = true
    }
}
