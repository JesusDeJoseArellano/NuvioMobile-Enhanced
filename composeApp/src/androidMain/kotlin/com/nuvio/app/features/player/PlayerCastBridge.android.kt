package com.nuvio.app.features.player

import com.nuvio.app.features.autosync.AutoSyncPlayerController
import com.nuvio.app.features.player.losslesscast.LosslessCastHub
import com.nuvio.app.features.player.losslesscast.LosslessCastRequest
import com.nuvio.app.features.player.losslesscast.LosslessCastStatus
import com.nuvio.app.features.streams.StreamSubtitle
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CastConnected
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.runBlocking
import nuvio.composeapp.generated.resources.*
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.stringResource

private const val CAST_METADATA_GRACE_MS = 1_500L

internal data class PlayerCastSource(
    val url: String,
    val audioUrl: String?,
    val headers: Map<String, String>,
    val encrypted: Boolean,
    val subtitles: List<StreamSubtitle>,
    val responseHeaders: Map<String, String>,
    val streamType: String?,
    val initialPositionMs: Long?,
)

internal class PlayerCastBridge(private val hostContext: Context) {

    private val appContext: Context = hostContext.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())

    var isCasting by mutableStateOf(false)
        private set

    var deviceName by mutableStateOf<String?>(null)
        private set

    private var delegate: PlayerEngineController? = null
    private var source: PlayerCastSource? = null
    private var nowPlaying: PlayerNowPlayingInfo? = null
    private var snapshotSink: (PlayerPlaybackSnapshot) -> Unit = {}
    private var controllerSink: (PlayerEngineController) -> Unit = {}
    private var latestLocal = PlayerPlaybackSnapshot()
    private var loadedUrl: String? = null
    private var metadataGraceOver = false
    private var metadataGraceScheduled = false
    private var warnedUrl: String? = null
    private var lastRemotePositionMs: Long = 0L
    private var started = false

    private var tvKey: String? = null
    private var tvStatus = LosslessCastStatus()
    private var tvPaused = false
    private var tvSpeed = 1f
    private var chosenSubtitleUrl: String? = null

    private val tvObserver = object : LosslessCastHub.Observer {
        override fun onTvConnected() {
            loadedUrl = null
            refreshMode()
            if (!isCasting) emitLocal()
        }

        override fun onTvStatus(status: LosslessCastStatus) = onTvReport(status)

        override fun onTvReconnected(status: LosslessCastStatus?) {
            if (!isCasting || tvKey == null) return
            if (status?.key == tvKey && status?.state != "error") return
            if (LosslessCastHub.playsWithoutPhone) {
                // It went on without this phone and has finished or been stopped since.
                LosslessCastHub.disconnect(stopPlayback = false)
            } else {
                loadedUrl = null
                ensureLoaded(startAt = lastRemotePositionMs)
            }
        }

        override fun onTvGone(resumeHere: Boolean) = onTvLost(resumeHere)
    }

    private val onTv: Boolean get() = LosslessCastHub.connectedName != null

    fun start() {
        if (started) return
        started = true
        LosslessCastHub.attach(tvObserver)
        if (onTv) refreshMode()
        emitLocal()
    }

    fun release() {
        LosslessCastHub.detach(tvObserver, leaving = tvKey != null)
        tvKey = null
        started = false
        mainHandler.removeCallbacksAndMessages(null)
    }

    fun bind(
        source: PlayerCastSource,
        snapshotSink: (PlayerPlaybackSnapshot) -> Unit,
        controllerSink: (PlayerEngineController) -> Unit,
    ) {
        val changed = this.source?.url != source.url
        if (changed) chosenSubtitleUrl = null
        this.source = source
        this.snapshotSink = snapshotSink
        this.controllerSink = controllerSink
        if (changed && started) refreshMode()
    }

    fun onLocalControllerReady(controller: PlayerEngineController) {
        delegate = controller
        controllerSink(
            if (controller is AutoSyncPlayerController) {
                AutoSyncCastAwareController(controller, this, controller)
            } else {
                PlayerCastAwareController(controller, this)
            },
        )
        if (isCasting) controller.pause()
    }

    fun onLocalSnapshot(snapshot: PlayerPlaybackSnapshot) {
        latestLocal = snapshot
        if (isCasting) {
            if (snapshot.isPlaying) delegate?.pause()
            if (onTv && loadedUrl == null) ensureLoaded()
        } else {
            emitLocal()
        }
    }

    fun onNowPlaying(info: PlayerNowPlayingInfo) {
        nowPlaying = info
        if (isCasting) ensureLoaded()
    }

    fun showDialog() {
        val activity = hostContext.findHostActivity() ?: return
        if (activity.isFinishing) return
        LosslessCastHub.choose(activity, onConnected = null)
    }

    fun play(): Boolean {
        if (!isCasting) return false
        if (tvCommand("cmd" to "play")) tvPaused = false
        return true
    }

    fun pause(): Boolean {
        if (!isCasting) return false
        if (tvCommand("cmd" to "pause")) tvPaused = true
        return true
    }

    fun seekTo(positionMs: Long): Boolean {
        if (!isCasting) return false
        val target = positionMs.coerceAtLeast(0L)
        if (tvCommand("cmd" to "seek", "pos" to target)) lastRemotePositionMs = target
        return true
    }

    fun seekBy(offsetMs: Long): Boolean {
        if (!isCasting) return false
        val duration = tvStatus.durationMs.takeIf { it > 0L } ?: Long.MAX_VALUE
        return seekTo((lastRemotePositionMs + offsetMs).coerceIn(0L, duration))
    }

    fun setSpeed(speed: Float): Boolean {
        if (!isCasting) return false
        tvSpeed = speed
        tvCommand("cmd" to "speed", "rate" to speed)
        return true
    }

    fun retry(): Boolean {
        if (!isCasting) return false
        loadedUrl = null
        ensureLoaded()
        return true
    }

    fun remoteVolume(): PlayerAudioLevel? {
        if (!isCasting) return null
        return PlayerAudioLevel(fraction = tvStatus.volume, isMuted = tvStatus.volume <= 0.001f)
    }

    fun setRemoteVolume(level: Float): PlayerAudioLevel? {
        if (!isCasting) return null
        val target = level.coerceIn(0f, 1f)
        tvStatus = tvStatus.copy(volume = target)
        LosslessCastHub.command("cmd" to "volume", "level" to target)
        return PlayerAudioLevel(fraction = target, isMuted = target <= 0.001f)
    }

    private fun tvCommand(vararg pairs: Pair<String, Any>): Boolean {
        if (!onTv || tvKey == null) return false
        LosslessCastHub.command(*pairs)
        return true
    }

    /** The person picked other audio or subtitles; the local player has already switched. */
    fun onTracksChosen(subtitleUrl: String? = chosenSubtitleUrl, audioIndex: Int? = null, subtitleIndex: Int? = null) {
        val before = chosenSubtitleUrl
        chosenSubtitleUrl = subtitleUrl
        if (!isCasting || !onTv || tvKey == null) return
        if (subtitleUrl != null || before != null) {
            loadedUrl = null // a separate subtitle file only comes with a fresh start
            ensureLoaded(startAt = lastRemotePositionMs)
        } else {
            tvCommand(
                "cmd" to "tracks",
                "audio" to (audioIndex ?: selectedAudioIndex()),
                "text" to (subtitleIndex ?: selectedSubtitleIndex()),
            )
        }
    }

    private fun selectedAudioIndex(): Int =
        runCatching { delegate?.getAudioTracks()?.firstOrNull { it.isSelected }?.index }.getOrNull() ?: -1

    private fun selectedSubtitleIndex(): Int =
        runCatching { delegate?.getSubtitleTracks()?.firstOrNull { it.isSelected }?.index }.getOrNull() ?: -1

    private fun loadOnTv(src: PlayerCastSource, startMs: Long) {
        val subtitleUrl = chosenSubtitleUrl
        lastRemotePositionMs = startMs
        tvStatus = LosslessCastStatus(state = "buffering", positionMs = startMs, volume = tvStatus.volume)
        tvPaused = false
        tvKey = LosslessCastHub.load(
            appContext,
            LosslessCastRequest(
                url = src.url,
                headers = src.headers,
                mimeType = src.streamingMimeType(),
                title = listOfNotNull(nowPlaying?.title, nowPlaying?.subtitle?.takeIf { it.isNotBlank() })
                    .joinToString(" - "),
                startMs = startMs,
                durationMs = latestLocal.durationMs,
                speed = tvSpeed,
                audioIndex = selectedAudioIndex(),
                subtitleIndex = if (subtitleUrl == null) selectedSubtitleIndex() else -1,
                subtitleUrl = subtitleUrl,
                subtitleHeaders = src.subtitles.firstOrNull { it.url == subtitleUrl }?.headers.orEmpty(),
                subtitleMimeType = subtitleUrl?.let(PlayerSubtitleUtils::mimeTypeFromUrl),
            ),
        )
    }

    /** Only for HLS and DASH: the TV recognises ordinary files by their contents. */
    private fun PlayerCastSource.streamingMimeType(): String? =
        playbackMediaItemFromUrl(url = url, responseHeaders = responseHeaders, streamType = streamType)
            .localConfiguration?.mimeType
            ?.takeIf { it == "application/x-mpegURL" || it == "application/dash+xml" }

    private fun onTvReport(status: LosslessCastStatus) {
        val key = tvKey
        if (!isCasting || key == null) return
        if (status.key == key) {
            tvStatus = status
            if (status.state == "error") {
                showMessage(Res.string.player_cast_playback_failed)
                LosslessCastHub.disconnect(stopPlayback = true)
                return
            }
            emitTv()
        } else if (status.state == "stopped" && tvStatus.state in setOf("playing", "paused")) {
            // Someone pressed Back on the TV remote.
            tvPaused = true
            LosslessCastHub.disconnect(stopPlayback = false)
        }
    }

    private fun onTvLost(resume: Boolean) {
        val hadMedia = tvKey != null
        val ended = tvStatus.state == "ended"
        val resumePlaying = resume && !tvPaused && tvStatus.state != "paused"
        val resumeAt = lastRemotePositionMs
        tvKey = null
        tvStatus = LosslessCastStatus()
        loadedUrl = null
        isCasting = false
        deviceName = null
        if (hadMedia && !ended) {
            delegate?.seekTo(resumeAt)
            if (resumePlaying) delegate?.play()
        }
        emitLocal()
    }

    private fun emitTv() {
        val state = tvStatus.state
        val ended = state == "ended"
        val duration = tvStatus.durationMs.takeIf { it > 0L } ?: latestLocal.durationMs
        lastRemotePositionMs = if (ended && duration > 0L) duration else tvStatus.positionMs
        snapshotSink(
            latestLocal.copy(
                isLoading = state == "buffering",
                isPlaying = !tvPaused && (state == "playing" || state == "buffering"),
                isEnded = ended,
                endedEarly = false,
                durationMs = duration,
                positionMs = lastRemotePositionMs,
                bufferedPositionMs = maxOf(tvStatus.bufferedMs, lastRemotePositionMs),
                playbackSpeed = tvSpeed,
                castAvailable = true,
                castDeviceName = deviceName,
            ),
        )
    }

    private fun refreshMode() {
        val src = source
        val connected = onTv
        val castable = src != null && src.isCastableToTv()
        deviceName = LosslessCastHub.connectedName
        val shouldCast = connected && castable
        if (connected && src != null && !castable && warnedUrl != src.url) {
            warnedUrl = src.url
            showMessage(Res.string.player_cast_stream_unsupported)
        }
        if (shouldCast && !isCasting) {
            isCasting = true
            delegate?.pause()
        } else if (!shouldCast && isCasting) {
            isCasting = false
            loadedUrl = null
            emitLocal()
            return
        }
        if (isCasting) {
            ensureLoaded()
            emitTv()
        }
    }

    private fun ensureLoaded(startAt: Long? = null) {
        if (!onTv) return
        val src = source ?: return
        if (loadedUrl == src.url) return
        if (nowPlaying == null && !metadataGraceOver) {
            if (!metadataGraceScheduled) {
                metadataGraceScheduled = true
                mainHandler.postDelayed(
                    {
                        metadataGraceOver = true
                        if (isCasting) ensureLoaded()
                    },
                    CAST_METADATA_GRACE_MS,
                )
            }
            return
        }
        val startMs = startAt ?: latestLocal.positionMs.takeIf { it > 0L }
            ?: src.initialPositionMs
            ?: 0L
        loadedUrl = src.url
        loadOnTv(src, startMs)
        emitTv()
    }

    private fun emitLocal() {
        snapshotSink(
            latestLocal.copy(
                castAvailable = true,
                castDeviceName = null,
            ),
        )
    }

    private fun showMessage(resource: StringResource) {
        val text = runBlocking { getString(resource) }
        Toast.makeText(appContext, text, Toast.LENGTH_LONG).show()
    }

    private fun PlayerCastSource.isCastableToTv(): Boolean =
        audioUrl.isNullOrBlank() && !encrypted && LosslessCastHub.canPlay(url, streamingMimeType())
}

private open class PlayerCastAwareController(
    private val base: PlayerEngineController,
    private val bridge: PlayerCastBridge,
) : PlayerEngineController by base {

    override fun play() {
        if (!bridge.play()) base.play()
    }

    override fun pause() {
        if (!bridge.pause()) base.pause()
    }

    override fun seekTo(positionMs: Long) {
        if (!bridge.seekTo(positionMs)) base.seekTo(positionMs)
    }

    override fun seekBy(offsetMs: Long) {
        if (!bridge.seekBy(offsetMs)) base.seekBy(offsetMs)
    }

    override fun retry() {
        if (!bridge.retry()) base.retry()
    }

    override fun setPlaybackSpeed(speed: Float) {
        if (!bridge.setSpeed(speed)) base.setPlaybackSpeed(speed)
    }

    override fun currentPlayerVolume(): PlayerAudioLevel =
        bridge.remoteVolume() ?: base.currentPlayerVolume()

    override fun setPlayerVolume(level: Float): PlayerAudioLevel =
        bridge.setRemoteVolume(level) ?: base.setPlayerVolume(level)

    override fun updateNowPlayingMetadata(info: PlayerNowPlayingInfo) {
        bridge.onNowPlaying(info)
        base.updateNowPlayingMetadata(info)
    }

    override fun selectAudioTrack(index: Int) {
        base.selectAudioTrack(index)
        bridge.onTracksChosen(audioIndex = index)
    }

    override fun selectSubtitleTrack(index: Int) {
        base.selectSubtitleTrack(index)
        bridge.onTracksChosen(subtitleUrl = null, subtitleIndex = index)
    }

    override fun setSubtitleUri(url: String) {
        base.setSubtitleUri(url)
        bridge.onTracksChosen(subtitleUrl = url)
    }

    override fun clearExternalSubtitle() {
        base.clearExternalSubtitle()
        bridge.onTracksChosen(subtitleUrl = null, subtitleIndex = -1)
    }

    override fun clearExternalSubtitleAndSelect(trackIndex: Int) {
        base.clearExternalSubtitleAndSelect(trackIndex)
        bridge.onTracksChosen(subtitleUrl = null, subtitleIndex = trackIndex)
    }

    override fun showCastDialog() {
        bridge.showDialog()
    }
}

@Composable
internal fun rememberPlayerCastBridge(enabled: Boolean): PlayerCastBridge? {
    if (!enabled) return null
    val context = LocalContext.current
    val bridge = remember(context) { PlayerCastBridge(context) }
    DisposableEffect(bridge) {
        bridge.start()
        onDispose { bridge.release() }
    }
    return bridge
}

@Composable
internal fun PlayerCastOverlay(bridge: PlayerCastBridge, modifier: Modifier = Modifier) {
    if (!bridge.isCasting) return
    Box(
        modifier = modifier.background(Color.Black),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.padding(horizontal = 32.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.CastConnected,
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier.size(56.dp),
            )
            Text(
                text = stringResource(Res.string.player_cast_casting_to, bridge.deviceName.orEmpty()),
                color = Color.White,
                fontSize = 16.sp,
                textAlign = TextAlign.Center,
            )
        }
    }
}

internal tailrec fun Context.findHostActivity(): Activity? =
    when (this) {
        is Activity -> this
        is ContextWrapper -> baseContext.findHostActivity()
        else -> null
    }

private class AutoSyncCastAwareController(
    base: PlayerEngineController,
    private val castBridge: PlayerCastBridge,
    private val autoSync: AutoSyncPlayerController,
) : PlayerCastAwareController(base, castBridge), AutoSyncPlayerController by autoSync {

    override fun setSubtitleUriWithAutoSync(url: String) {
        autoSync.setSubtitleUriWithAutoSync(url)
        castBridge.onTracksChosen(subtitleUrl = url)
    }

    override fun setSubtitleUriWithSelectedAutoSync(url: String) {
        autoSync.setSubtitleUriWithSelectedAutoSync(url)
        castBridge.onTracksChosen(subtitleUrl = url)
    }

    override fun setSubtitleUriWithRestoredAutoSync(url: String) {
        autoSync.setSubtitleUriWithRestoredAutoSync(url)
        castBridge.onTracksChosen(subtitleUrl = url)
    }
}
