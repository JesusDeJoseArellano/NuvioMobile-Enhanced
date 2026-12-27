package com.nuvio.app.features.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import com.nuvio.app.features.player.losslesscast.LosslessCastHub

internal actual object TvReceiver {
    actual val connectedName: String? get() = LosslessCastHub.connectedName
}

@Composable
internal actual fun rememberTvReceiverChooser(): (onConnected: (() -> Unit)?) -> Unit {
    val context = LocalContext.current
    return remember(context) {
        { onConnected -> context.findHostActivity()?.let { LosslessCastHub.choose(it, onConnected) } }
    }
}
