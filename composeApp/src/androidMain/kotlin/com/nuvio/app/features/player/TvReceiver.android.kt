package com.nuvio.app.features.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import com.nuvio.app.features.player.losslesscast.LosslessCastHub

internal actual object TvReceiver {
    actual val connectedName: String? get() = LosslessCastHub.connectedName

    actual fun lookForTvs() = LosslessCastHub.searchNow()

    // Android has the mini player for this.
    actual val isParked: Boolean get() = false

    actual fun park(): Boolean = false

    actual fun closeParked() = Unit
}

@Composable
internal actual fun rememberTvReceiverChooser(): (TvChoice?) -> Unit {
    val context = LocalContext.current
    return remember(context) {
        { choice ->
            val activity = context.findHostActivity()
            if (activity != null) LosslessCastHub.choose(activity, choice) else choice?.onPlayHere?.invoke()
        }
    }
}
