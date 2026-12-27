package com.nuvio.app.features.player

import androidx.compose.runtime.Composable

/** The TV running Lossless Caster. While one is connected, videos open there and not on this phone. */
internal expect object TvReceiver {
    /** Compose state: the connected TV's name, or null. */
    val connectedName: String?

    /** Looks for TVs ahead of time, so that the list opens without a wait. */
    fun lookForTvs()

    /** The player screen has made way for a small bar, but it is still alive. */
    val isParked: Boolean

    /** Leaves the player screen while the TV plays on. False when that isn't possible here. */
    fun park(): Boolean

    fun closeParked()
}

/**
 * What to do once the person has chosen. [onPlayHere] adds "Play on this phone" to the list. With
 * [onCancel], a TV that can't be reached leads back to the list, so one of the three always runs.
 */
internal class TvChoice(
    val onConnected: () -> Unit,
    val onPlayHere: (() -> Unit)? = null,
    val onCancel: (() -> Unit)? = null,
)

/**
 * Opens the list of TVs, or the connected TV's options. With a [TvChoice], a TV that is already
 * connected counts as chosen.
 */
@Composable
internal expect fun rememberTvReceiverChooser(): (TvChoice?) -> Unit
