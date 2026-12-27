package com.nuvio.app.features.player

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ListAlt
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.CastConnected
import androidx.compose.material.icons.rounded.Groups
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.nuvio.app.core.ui.AppIconResource
import com.nuvio.app.core.ui.appIconPainter
import com.nuvio.app.core.ui.nuvio
import kotlinx.coroutines.delay
import kotlin.math.abs
import nuvio.composeapp.generated.resources.*
import org.jetbrains.compose.resources.stringResource

private val RemoteBackground = Color(0xFF0B0B0D)
private val RemoteDock = Color(0xFF1A1A1E)
private val RemoteButton = Color(0xFF1D1D21)
private val RemoteMuted = Color(0xFFB4B4BC)
private const val VOLUME_STEP = 0.02f
private const val VOLUME_SETTLE_MS = 1_500L

/** The TV that this phone is the remote for. */
internal class TvRemoteInfo(
    val name: String,
    val volume: Float,
    val onVolumeChange: (Float) -> Unit,
)

private class RemoteTool(
    val label: String,
    val icon: Painter,
    val onClick: () -> Unit,
    val popup: (@Composable () -> Unit)? = null,
)

/**
 * The upright remote while a video plays on the TV. There is no picture to leave room for, so every
 * tool is in sight with its name under it, instead of in a strip that scrolls.
 */
@Composable
internal fun TvRemoteControls(
    tv: TvRemoteInfo,
    title: String,
    seasonNumber: Int?,
    episodeNumber: Int?,
    episodeTitle: String?,
    releaseInfo: String?,
    playbackSnapshot: PlayerPlaybackSnapshot,
    displayedPositionMs: Long,
    metrics: PlayerLayoutMetrics,
    showRemainingTime: Boolean,
    onRuntimeClick: () -> Unit,
    skipBackwardSeconds: Int,
    skipForwardSeconds: Int,
    chapters: List<PlayerChapter>,
    speedPickerVisible: Boolean,
    onBack: () -> Unit,
    onCastClick: (() -> Unit)?,
    onTogglePlayback: () -> Unit,
    onSeekBack: () -> Unit,
    onSeekForward: () -> Unit,
    onScrubChange: (Long) -> Unit,
    onScrubFinished: (Long) -> Unit,
    onTimelineTouchChange: (Boolean) -> Unit,
    onSubtitleClick: (() -> Unit)?,
    onAudioClick: (() -> Unit)?,
    onNextEpisodeClick: (() -> Unit)?,
    onEpisodesClick: (() -> Unit)?,
    onSpeedClick: (() -> Unit)?,
    onSpeedSelected: (Float) -> Unit,
    onSpeedPickerDismiss: () -> Unit,
    onSourcesClick: (() -> Unit)?,
    onChaptersClick: (() -> Unit)?,
    onPartyClick: (() -> Unit)?,
    onInfoClick: (() -> Unit)?,
    onLockToggle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tools = buildList {
        onSubtitleClick?.let {
            add(RemoteTool(stringResource(Res.string.compose_player_subtitles), appIconPainter(AppIconResource.PlayerSubtitles), it))
        }
        onAudioClick?.let {
            add(RemoteTool(stringResource(Res.string.compose_player_audio), appIconPainter(AppIconResource.PlayerAudioFilled), it))
        }
        onNextEpisodeClick?.let {
            add(RemoteTool(stringResource(Res.string.tv_remote_next), rememberVectorPainter(Icons.Rounded.SkipNext), it))
        }
        onEpisodesClick?.let {
            add(RemoteTool(stringResource(Res.string.compose_player_episodes), appIconPainter(AppIconResource.PlayerEpisodes), it))
        }
        onSpeedClick?.let {
            val speed = playbackSnapshot.playbackSpeed
            add(
                RemoteTool(
                    if (speed == 1f) stringResource(Res.string.tv_remote_speed) else formatPlaybackSpeedLabel(speed),
                    rememberVectorPainter(Icons.Rounded.Speed),
                    it,
                    popup = {
                        PlayerSpeedPopup(
                            visible = speedPickerVisible,
                            currentSpeed = speed,
                            onSpeedSelected = onSpeedSelected,
                            onDismiss = onSpeedPickerDismiss,
                        )
                    },
                ),
            )
        }
        onSourcesClick?.let {
            add(RemoteTool(stringResource(Res.string.compose_player_sources), appIconPainter(AppIconResource.PlayerSource), it))
        }
        onChaptersClick?.let {
            add(RemoteTool(stringResource(Res.string.player_chapters), rememberVectorPainter(Icons.AutoMirrored.Rounded.ListAlt), it))
        }
        onInfoClick?.let {
            add(RemoteTool(stringResource(Res.string.tv_remote_info), rememberVectorPainter(Icons.Rounded.Info), it))
        }
        onPartyClick?.let {
            add(RemoteTool(stringResource(Res.string.tv_remote_party), rememberVectorPainter(Icons.Rounded.Groups), it))
        }
        add(RemoteTool(stringResource(Res.string.tv_remote_lock), rememberVectorPainter(Icons.Rounded.Lock), onLockToggle))
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .background(RemoteBackground)
            .windowInsetsPadding(WindowInsets.safeDrawing),
        contentAlignment = Alignment.TopCenter,
    ) {
        val compact = maxHeight < 680.dp
        val columns = if (tools.size in 5..6) 3 else 4
        val rows = tools.chunked(columns)
        val toolHeight = if (compact || rows.size > 2) 68.dp else 88.dp
        Column(
            modifier = Modifier
                .widthIn(max = 520.dp)
                .fillMaxSize()
                .padding(start = 24.dp, end = 24.dp, bottom = 8.dp),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            RemoteTopBar(tv.name, onBack, onCastClick)
            RemoteTitle(
                title = title,
                seasonNumber = seasonNumber,
                episodeNumber = episodeNumber,
                episodeTitle = episodeTitle,
                releaseInfo = releaseInfo,
                playbackSnapshot = playbackSnapshot,
                displayedPositionMs = displayedPositionMs,
                metrics = metrics,
                compact = compact,
            )
            Column {
                PlayerTimeline(
                    snapshot = playbackSnapshot,
                    displayedPositionMs = displayedPositionMs,
                    onScrubChange = onScrubChange,
                    onScrubFinished = onScrubFinished,
                    onTouchChange = onTimelineTouchChange,
                    chapters = chapters,
                )
                Row(
                    modifier = Modifier.fillMaxWidth().clickable(onClick = onRuntimeClick),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(formatPlaybackTime(displayedPositionMs), color = RemoteMuted, fontSize = 14.sp)
                    Text(
                        text = if (showRemainingTime) {
                            formatPlaybackRemaining(displayedPositionMs, playbackSnapshot.durationMs)
                        } else {
                            formatPlaybackTime(playbackSnapshot.durationMs)
                        },
                        color = RemoteMuted,
                        fontSize = 14.sp,
                    )
                }
            }
            RemoteTransport(
                snapshot = playbackSnapshot,
                compact = compact,
                skipBackwardSeconds = skipBackwardSeconds,
                skipForwardSeconds = skipForwardSeconds,
                onTogglePlayback = onTogglePlayback,
                onSeekBack = onSeekBack,
                onSeekForward = onSeekForward,
            )
            RemoteVolume(tv)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(26.dp))
                    .background(RemoteDock)
                    .padding(horizontal = 6.dp, vertical = 8.dp),
            ) {
                rows.forEach { row ->
                    Row {
                        row.forEach { tool -> RemoteToolButton(tool, toolHeight, Modifier.weight(1f)) }
                        repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
            }
        }
    }
}

@Composable
private fun RemoteTopBar(tvName: String, onBack: () -> Unit, onCastClick: (() -> Unit)?) {
    Row(modifier = Modifier.fillMaxWidth().height(56.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onBack, modifier = Modifier.offset(x = (-12).dp).size(48.dp)) {
            Icon(
                imageVector = Icons.Rounded.KeyboardArrowDown,
                contentDescription = stringResource(Res.string.compose_player_close),
                tint = Color.White,
                modifier = Modifier.size(32.dp),
            )
        }
        Text(
            text = stringResource(Res.string.tv_remote_playing_on, tvName),
            color = Color(0xFFD6D6DA),
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        IconButton(
            onClick = { onCastClick?.invoke() },
            enabled = onCastClick != null,
            modifier = Modifier.offset(x = 12.dp).size(48.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.CastConnected,
                contentDescription = stringResource(Res.string.tv_remote_options),
                tint = MaterialTheme.nuvio.colors.accent,
                modifier = Modifier.size(26.dp),
            )
        }
    }
}

@Composable
private fun RemoteTitle(
    title: String,
    seasonNumber: Int?,
    episodeNumber: Int?,
    episodeTitle: String?,
    releaseInfo: String?,
    playbackSnapshot: PlayerPlaybackSnapshot,
    displayedPositionMs: Long,
    metrics: PlayerLayoutMetrics,
    compact: Boolean,
) {
    val detail = if (seasonNumber != null && episodeNumber != null) {
        listOfNotNull("S$seasonNumber E$episodeNumber", episodeTitle?.takeIf { it.isNotBlank() }).joinToString(" · ")
    } else {
        releaseInfo.orEmpty()
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = title,
            color = Color.White,
            fontSize = if (compact) 28.sp else 36.sp,
            lineHeight = if (compact) 32.sp else 41.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = detail,
                color = RemoteMuted,
                fontSize = 15.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            PlayerEndTimeLabel(
                positionMs = displayedPositionMs,
                durationMs = playbackSnapshot.durationMs,
                playbackSpeed = playbackSnapshot.playbackSpeed,
                isPlaying = playbackSnapshot.isPlaying,
                metrics = metrics,
            )
        }
    }
}

@Composable
private fun RemoteTransport(
    snapshot: PlayerPlaybackSnapshot,
    compact: Boolean,
    skipBackwardSeconds: Int,
    skipForwardSeconds: Int,
    onTogglePlayback: () -> Unit,
    onSeekBack: () -> Unit,
    onSeekForward: () -> Unit,
) {
    val playSize = if (compact) 88.dp else 108.dp
    val sideSize = if (compact) 64.dp else 76.dp
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(30.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RemoteRoundButton(
            description = stringResource(Res.string.compose_player_seek_back_seconds, skipBackwardSeconds),
            size = sideSize,
            color = RemoteButton,
            onClick = onSeekBack,
        ) { SkipStepIcon(seconds = skipBackwardSeconds, forward = false, size = 38.dp) }
        RemoteRoundButton(
            description = stringResource(if (snapshot.isPlaying) Res.string.mini_player_pause else Res.string.mini_player_play),
            size = playSize,
            color = Color.White,
            onClick = onTogglePlayback,
        ) {
            if (snapshot.isLoading) {
                CircularProgressIndicator(color = RemoteBackground, strokeWidth = 4.dp, modifier = Modifier.size(44.dp))
            } else {
                Icon(
                    painter = appIconPainter(if (snapshot.isPlaying) AppIconResource.PlayerPause else AppIconResource.PlayerPlay),
                    contentDescription = null,
                    tint = RemoteBackground,
                    modifier = Modifier.size(46.dp),
                )
            }
        }
        RemoteRoundButton(
            description = stringResource(Res.string.compose_player_seek_forward_seconds, skipForwardSeconds),
            size = sideSize,
            color = RemoteButton,
            onClick = onSeekForward,
        ) { SkipStepIcon(seconds = skipForwardSeconds, forward = true, size = 38.dp) }
    }
}

@Composable
private fun RemoteRoundButton(
    description: String,
    size: Dp,
    color: Color,
    onClick: () -> Unit,
    icon: @Composable () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(size)
            .clip(CircleShape)
            .background(color)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) { icon() }
}

@Composable
private fun RemoteVolume(tv: TvRemoteInfo) {
    // The finger leads; the TV's own report takes over again once it has had time to catch up.
    var chosen by remember { mutableStateOf<Float?>(null) }
    var sent by remember { mutableStateOf(-1f) }
    LaunchedEffect(chosen) {
        if (chosen == null) return@LaunchedEffect
        delay(VOLUME_SETTLE_MS)
        chosen = null
    }
    val description = stringResource(Res.string.tv_remote_volume)
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Icon(Icons.AutoMirrored.Rounded.VolumeUp, contentDescription = null, tint = Color(0xFFD6D6DA), modifier = Modifier.size(24.dp))
        Slider(
            value = (chosen ?: tv.volume).coerceIn(0f, 1f),
            onValueChange = { level ->
                chosen = level
                if (abs(level - sent) >= VOLUME_STEP) {
                    sent = level
                    tv.onVolumeChange(level)
                }
            },
            onValueChangeFinished = {
                chosen?.let(tv.onVolumeChange)
                sent = -1f
            },
            colors = SliderDefaults.colors(
                thumbColor = Color.White,
                activeTrackColor = Color.White,
                inactiveTrackColor = Color(0xFF3A3A41),
            ),
            modifier = Modifier.weight(1f).semantics { contentDescription = description },
        )
    }
}

@Composable
private fun RemoteToolButton(tool: RemoteTool, height: Dp, modifier: Modifier) {
    Box(modifier = modifier) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .height(height)
                .clip(RoundedCornerShape(18.dp))
                .clickable(role = Role.Button, onClick = tool.onClick),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(7.dp, Alignment.CenterVertically),
        ) {
            Icon(tool.icon, contentDescription = null, tint = Color.White, modifier = Modifier.size(26.dp))
            Text(
                text = tool.label,
                color = Color.White,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 2.dp),
            )
        }
        tool.popup?.invoke()
    }
}
