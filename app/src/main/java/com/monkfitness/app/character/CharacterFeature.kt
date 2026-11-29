package com.monkfitness.app.character

import com.monkfitness.app.BuildConfig
import com.monkfitness.app.anatomy.MuscleLayer

/**
 * Build-time switch for the Filament character. On in every checked-in configuration;
 * `-Pmonk.filamentCharacter=false` builds the 2D renderer, which the legacy control run needs.
 */
object CharacterFeature {

    /**
     * The baseline mannequin every preset is a reskin of — same joints, same rest stance, same
     * inverse binds. The rig tests still measure it, and each preset's body is checked against it.
     */
    const val BASELINE_ASSET_PATH = "characters/humanoid_v2.glb"

    const val ANATOMY_PATH = "anatomy/anatomy_v1.json"

    /** The label a partition's failures carry in the readout. */
    fun muscleAssetLabel(layer: MuscleLayer): String = layer.name.lowercase(java.util.Locale.US)

    val isEnabled: Boolean get() = BuildConfig.FILAMENT_CHARACTER_ENABLED

    /**
     * Whether a viewport draws the live character instead of the 2D renderer: only the active view
     * asks for it, the engine has to be compiled in, and a load that failed has to fall back rather
     * than leave the slot it could not fill blank.
     */
    fun presentsLiveCharacter(
        liveCharacter: Boolean,
        unavailable: Boolean,
        enabled: Boolean = isEnabled
    ): Boolean = liveCharacter && enabled && !unavailable
}

/** Exactly one live animated character may exist per process; every other view renders 2D. */
object ActiveCharacter {
    private val slot = CharacterSlot()

    fun acquire(token: Any): Boolean = slot.acquire(token)
    fun release(token: Any): Boolean = slot.release(token)
    val isOccupied: Boolean get() = slot.isOccupied

    /** Claims the process-wide slot and builds inside it; see [CharacterSlot.claim]. */
    fun <T> claim(build: () -> T?): CharacterClaim<T> = slot.claim(build)
}

/**
 * Single-owner guard. Ownership is by identity, so a released token can never release a slot that
 * has since been handed to another view.
 */
class CharacterSlot {

    private var owner: Any? = null

    @Synchronized
    fun acquire(token: Any): Boolean {
        val current = owner
        if (current != null && current !== token) return false
        owner = token
        return true
    }

    @Synchronized
    fun release(token: Any): Boolean {
        if (owner !== token) return false
        owner = null
        return true
    }

    @Synchronized
    fun isHeldBy(token: Any): Boolean = owner === token

    @get:Synchronized
    val isOccupied: Boolean get() = owner != null

    /**
     * Claims the slot and runs [build] inside it, releasing again when the build yields nothing.
     * Stages call this after the composition commit, so an outgoing stage has already released.
     */
    fun <T> claim(build: () -> T?): CharacterClaim<T> {
        val token = Any()
        if (!acquire(token)) return CharacterClaim(this, token, null, slotWasFree = false)
        val built = try {
            build()
        } catch (error: Throwable) {
            release(token)
            throw error
        }
        if (built == null) {
            release(token)
            return CharacterClaim(this, token, null, slotWasFree = true)
        }
        return CharacterClaim(this, token, built, slotWasFree = true)
    }
}

/** A claim on the single-owner slot: what was built inside it and the token that holds it. */
class CharacterClaim<T> internal constructor(
    private val slot: CharacterSlot,
    /** The token that owns the slot; no other token can release it. */
    val token: Any,
    /** What [CharacterSlot.claim]'s build returned, or null when nothing was built. */
    val session: T?,
    /** False when another live stage still owned the slot, so nothing was built. */
    val slotWasFree: Boolean
) {

    /** Frees the slot. A claim the slot has already moved past frees nothing. */
    fun release(): Boolean = slot.release(token)
}

