package com.nuvio.app.features.player

import androidx.compose.runtime.Composable

/** The TV running Lossless Caster. While one is connected, videos open there and not on this phone. */
internal expect object TvReceiver {
    /** Compose state: the connected TV's name, or null. */
    val connectedName: String?
}

/**
 * Opens the list of TVs, or the connected TV's options. With an action, it runs as soon as a TV is
 * connected, which is at once when one already is.
 */
@Composable
internal expect fun rememberTvReceiverChooser(): (onConnected: (() -> Unit)?) -> Unit
