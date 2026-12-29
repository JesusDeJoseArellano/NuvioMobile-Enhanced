package com.nuvio.app.features.player.losslesscast

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CastConnected
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.nuvio.app.features.player.PlayerAudioLevel
import com.nuvio.app.features.player.PlayerEngineController
import com.nuvio.app.features.player.PlayerNowPlayingInfo
import com.nuvio.app.features.player.PlayerPlaybackSnapshot
import com.nuvio.app.features.player.AudioTrack
import com.nuvio.app.features.player.NuvioTvRemote
import com.nuvio.app.features.player.SubtitleTrack
import com.nuvio.app.features.player.TvMovedOn
import com.nuvio.app.features.player.TvRemotePlayback
import com.nuvio.app.features.player.TvQueueItem
import com.nuvio.app.features.player.skip.TvVideoInfo
import com.nuvio.app.features.streams.StreamSubtitle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.math.abs
import nuvio.composeapp.generated.resources.*
import org.jetbrains.compose.resources.stringResource

internal data class LosslessPlayerCastSource(
    val url: String,
    val headers: Map<String, String>,
    val audioUrl: String?,
    val responseHeaders: Map<String, String>,
    val streamType: String?,
    val encrypted: Boolean,
    val subtitles: List<StreamSubtitle>,
    val initialPositionMs: Long?,
)

/** Connects one player screen to the TV. While casting, the local player stays paused or unopened. */
internal class LosslessPlayerCast(private val scope: CoroutineScope) : LosslessCastHub.Observer {
    var isCasting by mutableStateOf(false)
        private set
    var deviceName by mutableStateOf("")
        private set

    private var local: PlayerEngineController? = null
    private var source: LosslessPlayerCastSource? = null
    private var nowPlaying: PlayerNowPlayingInfo? = null
    private var latest = PlayerPlaybackSnapshot()
    private var status = LosslessCastStatus()
    private var key: String? = null
    private var pending = false
    private var pendingPolls = 0
    private var paused = false
    private var speed = 1f
    private var positionMs = 0L
    private var subtitleUrl: String? = null
    private var subtitleTiming = ""
    private var subtitleDelayMs = 0
    private var tvInfo = TvVideoInfo()
    private var movedOn: TvMovedOn? = null
    private var localTurn: Any? = null
    private val localWaits: Boolean get() = localTurn != null

    fun start() {
        LosslessCastHub.attach(this)
        if (LosslessCastHub.connectedName != null) begin()
    }

    /** What the bar and the lock screen show. */
    private fun publish(report: LosslessCastStatus = status, title: String? = null) {
        if (!isCasting) return
        val info = nowPlaying
        NuvioTvRemote.show(
            this,
            TvRemotePlayback(
                title = title ?: info?.title.orEmpty(),
                subtitle = info?.subtitle.takeIf { title == null }.orEmpty(),
                artworkUrl = info?.artworkUrl,
                tvName = deviceName,
                isPlaying = report.state == "playing" || report.state == "buffering",
                positionMs = report.positionMs,
                durationMs = report.durationMs,
                speed = speed,
            ),
        )
    }

    fun release() {
        NuvioTvRemote.show(this, null)
        LosslessCastHub.detach(this, leaving = key != null)
        local = null
        key = null
        isCasting = false
    }

    fun bind(newLocal: PlayerEngineController, newSource: LosslessPlayerCastSource) {
        local = newLocal
        val changed = source?.url != newSource.url
        source = newSource
        if (!changed) return
        subtitleUrl = null
        subtitleTiming = ""
        tvInfo = TvVideoInfo()
        latest = PlayerPlaybackSnapshot()
        if (LosslessCastHub.connectedName != null) begin()
    }

    /**
     * Keeps the local player from opening a video that plays on the TV. Returns once it should,
     * with the position the TV had reached, or at once with null when nothing is on the TV.
     */
    suspend fun awaitLocalTurn(): Long? {
        if (!isCasting) return null
        val mine = Any()
        localTurn = mine
        try {
            snapshotFlow { isCasting }.first { !it }
        } finally {
            if (localTurn === mine) localTurn = null
        }
        return positionMs
    }

    private fun begin() {
        val current = source ?: return
        deviceName = LosslessCastHub.connectedName.orEmpty()
        movedOn = null
        LosslessCastHub.adopt(current.url)?.let { (video, report) ->
            // The TV went on to this one by itself, so there is nothing to load.
            isCasting = true
            pending = false
            key = video.key
            subtitleUrl = video.request.subtitleUrl
            status = report
            positionMs = report.positionMs
            paused = report.state == "paused"
            publish()
            return
        }
        val playable = current.audioUrl.isNullOrBlank() && !current.encrypted &&
            LosslessCastHub.canPlay(current.url, current.mimeType())
        if (!playable) {
            isCasting = false
            if (key != null) LosslessCastHub.command("cmd" to "stop")
            key = null
            scope.launch { LosslessCastHub.say(Res.string.player_cast_stream_unsupported) }
            return
        }
        isCasting = true
        paused = false
        status = LosslessCastStatus(state = "buffering", volume = status.volume)
        positionMs = latest.positionMs.takeIf { it > 0L } ?: current.initialPositionMs ?: 0L
        key = null
        pending = true
        pendingPolls = 0
        local?.pause()
    }

    private fun load(startMs: Long, keepQueue: Boolean = true, chosen: Int? = null) {
        val current = source ?: return
        val subtitle = subtitleUrl
        pending = false
        positionMs = startMs
        status = LosslessCastStatus(state = "buffering", positionMs = startMs, volume = status.volume)
        key = LosslessCastHub.load(
            LosslessCastRequest(
                url = current.url,
                headers = current.headers,
                mimeType = current.mimeType(),
                title = listOfNotNull(nowPlaying?.title, nowPlaying?.subtitle?.takeIf { it.isNotBlank() })
                    .joinToString(" - "),
                startMs = startMs,
                durationMs = latest.durationMs,
                speed = speed,
                audioIndex = selectedAudio(),
                subtitleIndex = if (subtitle == null) chosen ?: selectedSubtitle() else -1,
                subtitleUrl = subtitle,
                subtitleHeaders = current.subtitles.firstOrNull { it.url == subtitle }?.headers.orEmpty(),
                subtitleMimeType = subtitle?.let(::subtitleMimeType),
                extras = { infoFields(tvInfo) + timingFields() },
            ),
            keepQueue,
        )
    }

    private fun selectedAudio(): Int = tvTracks?.audio?.indexOfFirst { it.isSelected } ?: local?.takeUnless { localWaits }?.getAudioTracks()?.firstOrNull { it.isSelected }?.index ?: -1

    private fun selectedSubtitle(): Int = tvTracks?.text?.indexOfFirst { it.isSelected } ?: local?.takeUnless { localWaits }?.getSubtitleTracks()?.firstOrNull { it.isSelected }?.index ?: -1

    /** Called with every local report; returns what the screen should show. */
    fun onLocalSnapshot(report: PlayerPlaybackSnapshot): PlayerPlaybackSnapshot {
        // Until the local player opens this video, it can only tell about an earlier one.
        val snapshot = if (localWaits) PlayerPlaybackSnapshot() else report
        latest = snapshot
        if (!isCasting) return snapshot.copy(castAvailable = true)
        if (snapshot.isPlaying) local?.pause()
        if (pending) {
            // Give the local player a moment to say where to start and which tracks are chosen.
            pendingPolls++
            val ready = snapshot.durationMs > 0L || localWaits && nowPlaying != null
            if (ready && pendingPolls >= 2 || pendingPolls >= 12) {
                load(snapshot.positionMs.takeIf { it > 0L } ?: positionMs, keepQueue = false)
            }
        }
        val ended = status.state == "ended"
        val duration = status.durationMs.takeIf { it > 0L } ?: snapshot.durationMs
        val position = if (ended && duration > 0L) duration else positionMs
        movedOn?.let { move ->
            // One last report about this video. If it ended, its position counts as reached.
            return snapshot.copy(
                isLoading = false,
                isOpening = false,
                isPlaying = false,
                isEnded = false,
                endedEarly = false,
                durationMs = duration,
                positionMs = if (move.completed && duration > 0L) duration else position,
                castAvailable = true,
                castDeviceName = deviceName,
                tvMovedOn = move,
            )
        }
        return snapshot.copy(
            isLoading = status.state == "buffering",
            isOpening = pending,
            isPlaying = !paused && (status.state == "playing" || status.state == "buffering"),
            isEnded = ended,
            endedEarly = false,
            durationMs = duration,
            positionMs = position,
            bufferedPositionMs = maxOf(status.bufferedMs, position),
            playbackSpeed = speed,
            castAvailable = true,
            castDeviceName = deviceName,
            tvCanQueue = key != null && LosslessCastHub.canQueue,
            tvSkipsParts = key != null && LosslessCastHub.tvSkipsParts,
        )
    }

    // ---- news from the TV
    override fun onTvConnected() = begin()

    override fun onTvStatus(status: LosslessCastStatus) {
        val current = key ?: return
        if (status.key == current) {
            this.status = status
            LosslessCastHub.heard()
            publish()
            if (status.state != "error") positionMs = status.positionMs
            when (status.state) {
                "error" -> {
                    scope.launch { LosslessCastHub.say(Res.string.player_cast_playback_failed) }
                    LosslessCastHub.disconnect(stopPlayback = true)
                }
                "playing" -> paused = false
                "paused" -> paused = true
            }
        } else if (hasMovedOn(status)) {
            return
        } else if (status.state == "stopped" && (this.status.state == "playing" || this.status.state == "paused")) {
            // Someone pressed Back on the TV remote. The TV stays connected for the next video.
            movedOn = TvMovedOn(videoId = null, completed = false, stopped = true)
        }
    }

    /** True when the TV plays a queued video now, or stopped after it had played one. */
    private fun hasMovedOn(report: LosslessCastStatus): Boolean {
        val queued = LosslessCastHub.queued
        val finished = queued.firstOrNull { it.key == report.finished }
        val playing = queued.firstOrNull { it.key == report.key }
        if (playing != null) {
            movedOn = TvMovedOn(playing.id, completed = finished != null || report.finished == key, stopped = false)
            LosslessCastHub.movedTo = playing to report
            publish(report, playing.request.title)
            return true
        }
        if (report.state != "stopped" || movedOn == null && finished == null) return false
        movedOn = TvMovedOn(finished?.id, completed = finished != null || report.finished == key, stopped = true)
        return true
    }

    override fun onTvReconnected(status: LosslessCastStatus?) {
        val current = key ?: return
        if (status?.key == current && status.state != "error") {
            onTvStatus(status)
        } else if (status != null && hasMovedOn(status)) {
            return
        } else if (LosslessCastHub.playsWithoutPhone && status?.state == "stopped" && status.finished == current) {
            movedOn = TvMovedOn(videoId = null, completed = true, stopped = true) // it ended while this phone slept
        } else if (LosslessCastHub.playsWithoutPhone) {
            // It went on without this phone and has been stopped since.
            movedOn = TvMovedOn(videoId = null, completed = false, stopped = true)
        } else {
            load(positionMs)
        }
    }

    override fun onTvGone(resumeHere: Boolean) {
        val hadMedia = key != null || pending
        val resume = resumeHere && !paused && hadMedia && status.state != "ended"
        val at = positionMs
        key = null
        pending = false
        status = LosslessCastStatus()
        NuvioTvRemote.show(this, null)
        if (!localWaits) {
            if (hadMedia && at > 0L) local?.seekTo(at)
            if (resume) local?.play()
        }
        isCasting = false
    }

    // ---- controls: each returns true when the TV took care of it
    fun play(): Boolean = onTv {
        paused = false
        LosslessCastHub.command("cmd" to "play")
    }

    fun pause(): Boolean = onTv {
        paused = true
        LosslessCastHub.command("cmd" to "pause")
    }

    fun seekTo(target: Long): Boolean = onTv {
        if (abs(target - positionMs) < 1_000L) return@onTv // already there, such as the starting position
        positionMs = target.coerceAtLeast(0L)
        if (key != null) LosslessCastHub.command("cmd" to "seek", "pos" to positionMs)
    }

    fun seekBy(offsetMs: Long): Boolean {
        val end = status.durationMs.takeIf { it > 0L } ?: Long.MAX_VALUE
        return seekTo((positionMs + offsetMs).coerceIn(0L, end))
    }

    fun setSpeed(target: Float): Boolean = onTv {
        speed = target
        LosslessCastHub.command("cmd" to "speed", "rate" to target)
    }

    fun retry(): Boolean = onTv { load(positionMs) }

    fun setQueue(items: List<TvQueueItem>) {
        if (!isCasting || key == null) return
        LosslessCastHub.setQueue(
            items.map { item ->
                item.videoId to LosslessCastRequest(
                    url = item.url,
                    headers = item.headers,
                    mimeType = streamingMimeType(item.url, item.responseHeaders, item.streamType),
                    title = item.title,
                    startMs = 0L,
                    durationMs = 0L,
                    speed = speed,
                    audioIndex = -1,
                    subtitleIndex = -1,
                    subtitleUrl = item.subtitle?.url,
                    subtitleHeaders = emptyMap(),
                    subtitleMimeType = item.subtitle?.url?.let(::subtitleMimeType),
                    extras = { infoFields(item.info) + ("submap" to item.subtitle?.timing.orEmpty()) },
                    subtitleOnline = item.subtitle != null,
                )
            },
        )
    }

    fun setInfo(info: TvVideoInfo) {
        if (info == tvInfo) return
        tvInfo = info
        val current = key ?: return
        if (isCasting) LosslessCastHub.command("cmd" to "skips", "key" to current, *infoFields(info).toTypedArray())
    }

    private fun infoFields(info: TvVideoInfo): List<Pair<String, Any>> {
        val offers = LosslessCastHub.tvHasLog // older apps skip all they get
        return listOf(
            "skips" to info.skips.filter { offers || it.auto }.joinToString("*") {
                "${it.startMs}_${it.endMs}_${it.targetMs}_${it.kind}" + if (offers) "_${if (it.auto) 1 else 0}" else ""
            },
            "autoskip" to info.autoKinds.joinToString("_"),
            "chapters" to if (info.readChapters) 1 else 0,
            "track" to info.track,
        )
    }

    /**
     * Automatic sync found out how [url] fits this video. It may also have picked another file than
     * the one on the TV. A null [url] takes the correction back.
     */
    fun onSubtitleSynced(url: String?, timing: String) {
        if (url != null && subtitleUrl == null) return
        val other = url != null && url != subtitleUrl
        if (!other && timing == subtitleTiming) return
        subtitleTiming = timing
        if (other) {
            subtitleUrl = url
            if (isCasting && key != null) load(positionMs)
        } else {
            sendTiming()
        }
    }

    fun setSubtitleDelay(delayMs: Int) {
        if (delayMs == subtitleDelayMs) return
        subtitleDelayMs = delayMs
        sendTiming()
    }

    private fun timingFields(): List<Pair<String, Any>> =
        listOf("submap" to subtitleTiming, "subdelay" to subtitleDelayMs)

    private fun sendTiming() {
        val current = key ?: return
        if (isCasting) LosslessCastHub.command("cmd" to "subtiming", "key" to current, *timingFields().toTypedArray())
    }

    /** Where the TV is, or null while this phone plays. */
    val tvPositionMs: Long? get() = positionMs.takeIf { isCasting }
    val tvDurationMs: Long? get() = status.durationMs.takeIf { isCasting }
    val tvIsPlaying: Boolean? get() = (status.state == "playing").takeIf { isCasting }

    /** Names the current video, so that a TV that has just gone on by itself doesn't skip another. */
    fun playNext() {
        val current = key ?: return
        if (isCasting) LosslessCastHub.command("cmd" to "next", "after" to current)
    }

    fun volume(): PlayerAudioLevel? = if (isCasting) PlayerAudioLevel(status.volume, status.volume <= 0.001f) else null

    fun setVolume(level: Float): PlayerAudioLevel? {
        if (!isCasting) return null
        status = status.copy(volume = level.coerceIn(0f, 1f))
        LosslessCastHub.command("cmd" to "volume", "level" to status.volume)
        return volume()
    }

    fun onNowPlaying(info: PlayerNowPlayingInfo) {
        nowPlaying = info
        if (key != null) publish()
    }

    /** What the phone's own lock screen entry should say once it plays here again. */
    val currentInfo: PlayerNowPlayingInfo? get() = nowPlaying

    // ---- audio and subtitles, as the TV lists them
    private val tvTracks: LosslessCastTracks? get() = LosslessCastHub.tracks?.takeIf { isCasting && it.key == key }

    /** Null while this phone's own player is the one to ask. */
    fun audioTracks(): List<AudioTrack>? = tvTracks?.audio?.mapIndexed { index, track ->
        AudioTrack(
            index = index,
            id = "tv-audio-$index",
            label = listOf(track.label, formatName(track.format, track.channels))
                .filter { it.isNotBlank() }.joinToString(" · ").ifBlank { "Track ${index + 1}" },
            language = track.language.ifBlank { null },
            isSelected = track.isSelected,
        )
    } ?: emptyList<AudioTrack>().takeIf { isCasting && localWaits }

    fun subtitleTracks(): List<SubtitleTrack>? = tvTracks?.text?.mapIndexed { index, track ->
        SubtitleTrack(
            index = index,
            id = "tv-text-$index",
            label = track.label.ifBlank { "Track ${index + 1}" },
            language = track.language.ifBlank { null },
            isSelected = track.isSelected,
            isForced = track.isForced,
        )
    } ?: emptyList<SubtitleTrack>().takeIf { isCasting && localWaits }

    /** True when the TV took care of it. */
    fun selectAudio(index: Int): Boolean {
        val tracks = tvTracks ?: return false
        if (index !in tracks.audio.indices) return true
        LosslessCastHub.tracks = tracks.copy(
            audio = tracks.audio.mapIndexed { i, track -> track.copy(isSelected = i == index) },
        )
        // A separate subtitle file is the TV's last one; naming it keeps it on.
        LosslessCastHub.command("cmd" to "tracks", "audio" to index, "text" to selectedSubtitle())
        return true
    }

    fun selectSubtitle(index: Int): Boolean {
        val tracks = tvTracks ?: return false
        LosslessCastHub.tracks = tracks.copy(
            text = tracks.text.mapIndexed { i, track -> track.copy(isSelected = i == index) },
        )
        if (subtitleUrl != null) {
            subtitleUrl = null
            subtitleTiming = ""
            load(positionMs, chosen = index)
        } else {
            LosslessCastHub.command("cmd" to "tracks", "audio" to selectedAudio(), "text" to index)
        }
        return true
    }

    /** The person picked other audio or subtitles; the local player has already switched. */
    fun onTracksChosen(newSubtitleUrl: String? = subtitleUrl, audioIndex: Int? = null, subtitleIndex: Int? = null) {
        val before = subtitleUrl
        subtitleUrl = newSubtitleUrl
        if (newSubtitleUrl != before) subtitleTiming = "" // it was for the other file
        if (!isCasting || key == null) return
        if (newSubtitleUrl != null && newSubtitleUrl == before && audioIndex == null) return
        if (newSubtitleUrl != null || before != null) {
            load(positionMs) // a separate subtitle file only comes with a fresh start
        } else {
            LosslessCastHub.command(
                "cmd" to "tracks",
                "audio" to (audioIndex ?: selectedAudio()),
                "text" to (subtitleIndex ?: selectedSubtitle()),
            )
        }
    }

    private inline fun onTv(action: () -> Unit): Boolean {
        if (!isCasting) return false
        action()
        return true
    }
}

/** Only for HLS and DASH: the TV recognises ordinary files by their contents. */
private fun LosslessPlayerCastSource.mimeType(): String? = streamingMimeType(url, responseHeaders, streamType)

private fun streamingMimeType(url: String, responseHeaders: Map<String, String>, streamType: String?): String? {
    val path = url.substringBefore('?').substringBefore('#').lowercase()
    val type = responseHeaders.entries.firstOrNull { it.key.equals("content-type", ignoreCase = true) }?.value.orEmpty().lowercase()
    val kind = streamType.orEmpty().lowercase()
    return when {
        path.endsWith(".m3u8") || "mpegurl" in type || kind == "hls" -> "application/x-mpegURL"
        path.endsWith(".mpd") || "dash+xml" in type || kind == "dash" -> "application/dash+xml"
        else -> null
    }
}

private fun formatName(mimeType: String, channels: Int): String {
    val name = when (mimeType.lowercase()) {
        "audio/true-hd" -> "TrueHD"
        "audio/vnd.dts" -> "DTS"
        "audio/vnd.dts.hd", "audio/vnd.dts.hd;profile=lbr" -> "DTS-HD"
        "audio/eac3" -> "Dolby Digital Plus"
        "audio/eac3-joc" -> "Dolby Atmos"
        "audio/ac3" -> "Dolby Digital"
        "audio/flac" -> "FLAC"
        "audio/mp4a-latm" -> "AAC"
        "audio/opus" -> "Opus"
        "audio/mpeg" -> "MP3"
        "audio/raw" -> "PCM"
        else -> ""
    }
    val layout = when (channels) {
        0 -> ""
        1 -> "Mono"
        2 -> "Stereo"
        6 -> "5.1"
        8 -> "7.1"
        else -> "$channels ch"
    }
    return listOf(name, layout).filter { it.isNotEmpty() }.joinToString(" ")
}

private fun subtitleMimeType(url: String): String {
    val path = url.substringBefore('?').substringBefore('#').lowercase()
    return when {
        path.endsWith(".vtt") || path.endsWith(".webvtt") -> "text/vtt"
        path.endsWith(".ass") || path.endsWith(".ssa") -> "text/x-ssa"
        path.endsWith(".ttml") || path.endsWith(".dfxp") -> "application/ttml+xml"
        else -> "application/x-subrip"
    }
}

@Composable
internal fun LosslessPlayerCastOverlay(cast: LosslessPlayerCast) {
    if (!cast.isCasting) return
    Box(modifier = Modifier.fillMaxSize().background(Color.Black), contentAlignment = BiasAlignment(0f, -0.5f)) {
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
                text = stringResource(Res.string.player_cast_casting_to, cast.deviceName),
                color = Color.White,
                fontSize = 16.sp,
                textAlign = TextAlign.Center,
            )
        }
    }
}
