package com.nuvio.app.features.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import com.nuvio.app.features.player.losslesscast.LosslessCastHub

internal actual object TvReceiver {
    actual val connectedName: String? get() = LosslessCastHub.connectedName

    actual fun lookForTvs() = LosslessCastHub.lookForTvs()

    actual val isParked: Boolean get() = NuvioTvRemote.isParked

    actual fun park(): Boolean = NuvioTvRemote.park()

    actual fun closeParked() = NuvioTvRemote.close()
}

@Composable
internal actual fun rememberTvReceiverChooser(): (TvChoice?) -> Unit =
    remember { { choice -> LosslessCastHub.choose(choice) } }
