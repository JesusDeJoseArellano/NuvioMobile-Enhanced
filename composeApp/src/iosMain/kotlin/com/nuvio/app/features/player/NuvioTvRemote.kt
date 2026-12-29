package com.nuvio.app.features.player

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.nuvio.app.features.player.losslesscast.LosslessCastHub
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** What plays on the TV, for the bar above the tabs and for the lock screen. */
data class TvRemotePlayback(
    val title: String,
    val subtitle: String,
    val artworkUrl: String?,
    val tvName: String,
    val isPlaying: Boolean,
    val positionMs: Long,
    val durationMs: Long,
    val speed: Float,
)

/** Implemented in Swift. Everything is called on the main thread. */
interface NuvioTvRemoteHost {
    /** Leaves the player screen but keeps it alive behind the bar. False when it can't be left. */
    fun park(): Boolean
    fun close()
    fun show(playback: TvRemotePlayback?)
}

/** Connects the TV playback in Kotlin with the bar and the lock screen in Swift. */
object NuvioTvRemote {
    private const val CLEAR_DELAY_MS = 3_000L
    private val scope = MainScope()
    private var host: NuvioTvRemoteHost? = null
    private var owner: Any? = null
    private var playback: TvRemotePlayback? = null

    var isParked by mutableStateOf(false)
        private set

    fun register(newHost: NuvioTvRemoteHost) {
        host = newHost
        LosslessCastHub.start()
    }

    fun parkedChanged(parked: Boolean) {
        isParked = parked
    }

    internal fun park(): Boolean = host?.park() == true

    internal fun close() {
        host?.close()
    }

    /** Between two episodes one player screen makes way for the next, so clearing waits a moment. */
    internal fun show(from: Any, newPlayback: TvRemotePlayback?) {
        if (newPlayback == null) {
            if (owner !== from) return
            scope.launch {
                delay(CLEAR_DELAY_MS)
                if (owner !== from) return@launch
                owner = null
                playback = null
                host?.show(null)
            }
            return
        }
        owner = from
        if (playback == newPlayback) return
        playback = newPlayback
        host?.show(newPlayback)
    }

    // Straight to the TV: the player screen may be asleep behind the lock screen.
    fun setPlaying(playing: Boolean) {
        if (playback == null) return
        LosslessCastHub.command("cmd" to if (playing) "play" else "pause")
    }

    fun toggle() = setPlaying(playback?.isPlaying != true)

    fun seekTo(positionMs: Long) {
        val current = playback ?: return
        val end = current.durationMs.takeIf { it > 0L } ?: Long.MAX_VALUE
        val target = positionMs.coerceIn(0L, end)
        LosslessCastHub.command("cmd" to "seek", "pos" to target)
        playback = current.copy(positionMs = target) // so that quick taps add up
    }

    fun seekBy(offsetMs: Long) {
        val current = playback ?: return
        seekTo(current.positionMs + offsetMs)
    }

    fun showOptions() = LosslessCastHub.choose(null)
}
