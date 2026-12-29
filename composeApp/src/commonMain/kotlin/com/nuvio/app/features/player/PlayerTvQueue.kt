package com.nuvio.app.features.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import com.nuvio.app.features.autosync.AutoSyncPreferencesRepository
import com.nuvio.app.features.autosync.AutoSyncSubtitleCandidate
import com.nuvio.app.features.autosync.AutomaticSubtitleSync
import com.nuvio.app.features.autosync.toAutoSyncDetails
import com.nuvio.app.features.autosync.toTvTiming
import com.nuvio.app.features.details.MetaVideo
import com.nuvio.app.features.player.skip.NextEpisodeInfo
import com.nuvio.app.features.player.skip.PlayerNextEpisodeRules
import com.nuvio.app.features.player.skip.SkipInterval
import com.nuvio.app.features.player.skip.TvVideoInfo
import com.nuvio.app.features.player.skip.toTvSkips
import com.nuvio.app.features.streams.StreamItem
import com.nuvio.app.features.watching.application.WatchingActions
import com.nuvio.app.features.watchprogress.TvWatchJournal
import com.nuvio.app.features.watchprogress.buildPlaybackVideoId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** How many episodes the TV gets ahead of time, for when this phone sleeps. */
private const val TV_QUEUE_SIZE = 3
private const val TV_QUEUE_START_DELAY_MS = 8_000L
private const val TV_QUEUE_SEARCH_LIMIT_MS = 150_000L
private const val TV_SKIPS_LIMIT_MS = 12_000L
private const val TV_SUBTITLE_LIMIT_MS = 60_000L
private const val TV_NEXT_ANSWER_LIMIT_MS = 10_000L
private const val TV_GONE_DELAY_MS = 1_500L
private const val TV_FINISHED_DELAY_MS = 20_000L

/** An episode as the TV needs it: an address that the TV can open by itself. */
data class TvQueueItem(
    val videoId: String,
    val url: String,
    val headers: Map<String, String>,
    val responseHeaders: Map<String, String>,
    val streamType: String?,
    val title: String,
    val info: TvVideoInfo = TvVideoInfo(),
    val subtitle: TvQueueSubtitle? = null,
)

/** An add-on subtitle in the language that is on now, already fitted to the next episode's video. */
data class TvQueueSubtitle(val url: String, val timing: String, val selectionKey: String)

/**
 * The TV went on without being told to. [videoId] is the episode it plays now or, with [stopped],
 * the last queued one it played to the end. [completed] tells whether the video on screen here ended.
 */
data class TvMovedOn(val videoId: String?, val completed: Boolean, val stopped: Boolean)

internal class TvQueuedEpisode(val item: TvQueueItem, val stream: StreamItem, val episode: MetaVideo)

/** Asks once per player screen, before anything is opened, unless a TV is already connected. */
@Composable
internal fun PlayerScreenRuntime.BindWatchPlaceChoice() {
    val onTv by remember(this) {
        derivedStateOf {
            playbackSnapshot.castDeviceName != null ||
                // Between two videos nothing is reported yet. A video the TV can't play runs here.
                TvReceiver.connectedName != null && !initialLoadCompleted
        }
    }
    // Read here, not in the effect, so that a change runs it again.
    val remote = onTv
    val upright = remote || !watchPlaceChosen
    val mini = isMiniPresentation
    SideEffect {
        playsOnTv = remote
        if (!mini) PlayerUprightMode.upright = upright
    }
    DisposableEffect(this) {
        onDispose { PlayerUprightMode.upright = true }
    }
    val parked = TvReceiver.isParked
    val finished = playbackSnapshot.isEnded && !nextEpisodeAutoPlaySearching && nextEpisodeAutoPlayCountdown == null
    LaunchedEffect(this, parked, finished) {
        if (!parked || !finished) return@LaunchedEffect
        delay(TV_FINISHED_DELAY_MS)
        flushWatchProgress()
        TvReceiver.closeParked()
    }
    LaunchedEffect(this, parked, remote) {
        if (!parked || remote) return@LaunchedEffect
        delay(TV_GONE_DELAY_MS) // between two episodes nothing is on the TV for a moment
        flushWatchProgress()
        TvReceiver.closeParked()
    }

    val chooseTv = rememberTvReceiverChooser()
    LaunchedEffect(this) {
        if (watchPlaceChosen) return@LaunchedEffect
        chooseTv(
            TvChoice(
                onConnected = { watchPlaceChosen = true },
                onPlayHere = { watchPlaceChosen = true },
                onCancel = { args.onBack() },
            ),
        )
    }
}

/** Finds the sources of the next episodes and hands them to the TV while this one plays. */
@Composable
internal fun PlayerScreenRuntime.BindTvQueueEffects(shuffled: Boolean) {
    val enabled = playerSettingsUiState.streamAutoPlayNextEpisodeEnabled && !isPartySynced
    LaunchedEffect(
        activePlaybackKey,
        playbackSnapshot.tvCanQueue,
        enabled,
        playerMetaVideos.size,
        nextEpisodeInfo?.videoId,
        shuffled,
        showEpisodesPanel,
        playerSettingsUiState.stillWatchingEnabled,
        playerSettingsUiState.stillWatchingEpisodeThreshold,
    ) {
        if (tvQueueVideoId != activeVideoId) {
            tvQueueVideoId = activeVideoId
            tvQueue = emptyList()
        }
        if (!playbackSnapshot.tvCanQueue) return@LaunchedEffect
        if (!enabled) tvQueue = emptyList()
        playerController?.setTvQueue(tvQueue.map { it.item })
        // The episodes panel shows the results of the same search.
        if (!enabled || !isSeries || showEpisodesPanel) return@LaunchedEffect
        delay(TV_QUEUE_START_DELAY_MS)
        val size = if (playerSettingsUiState.stillWatchingEnabled) {
            (playerSettingsUiState.stillWatchingEpisodeThreshold - consecutiveAutoPlayCount).coerceIn(0, TV_QUEUE_SIZE)
        } else {
            TV_QUEUE_SIZE
        }
        while (tvQueue.size < size) {
            val episode = episodeAfterTvQueue(shuffled) ?: break
            val stream = findStreamForTvQueue(episode) ?: break
            val item = tvQueueItem(stream, episode)?.let {
                it.copy(info = tvInfoOf(episode, stream), subtitle = tvSubtitleFor(episode, it))
            } ?: break
            tvQueue = tvQueue + TvQueuedEpisode(item, stream, episode)
            playerController?.setTvQueue(tvQueue.map { it.item })
        }
    }
}

private fun PlayerScreenRuntime.episodeAfterTvQueue(shuffled: Boolean): MetaVideo? {
    val last = tvQueue.lastOrNull()?.episode
    val next = when {
        !shuffled -> PlayerNextEpisodeRules.resolveNextEpisode(
            videos = playerMetaVideos,
            currentSeason = last?.season ?: activeSeasonNumber,
            currentEpisode = last?.episode ?: activeEpisodeNumber,
        )
        // Shuffle only knows what follows the episode on screen.
        last == null -> playerMetaVideos.firstOrNull { it.id == nextEpisodeInfo?.videoId }
        else -> null
    }
    return next?.takeIf { PlayerNextEpisodeRules.hasEpisodeAired(it.released) }
}

/** The source that auto-play would pick, or null when it finds none or the episode is a download. */
private suspend fun PlayerScreenRuntime.findStreamForTvQueue(episode: MetaVideo): StreamItem? = coroutineScope {
    val found = CompletableDeferred<StreamItem?>()
    val before = tvQueue.lastOrNull()?.stream ?: activeStream
    val search = launchPlayerNextEpisodeAutoPlay(
        previousJob = null,
        nextEpisodeInfo = NextEpisodeInfo(
            videoId = episode.id,
            season = episode.season ?: 0,
            episode = episode.episode ?: 0,
            title = episode.title,
            thumbnail = episode.thumbnail,
            overview = episode.overview,
            released = episode.released,
            hasAired = true,
            isWatched = false,
            unairedMessage = null,
        ),
        allEpisodes = playerMetaVideos,
        parentMetaId = parentMetaId,
        parentMetaType = parentMetaType,
        contentType = contentType,
        settings = playerSettingsUiState,
        currentStreamBingeGroup = before?.behaviorHints?.bingeGroup ?: currentStreamBingeGroup,
        currentAddonId = before?.addonId,
        currentAddonName = before?.addonName,
        onDownloadedEpisodeSelected = { _, _ -> found.complete(null) },
        onEpisodeStreamSelected = { stream, _, _ -> found.complete(stream) },
        onManualSelectionRequired = { found.complete(null) },
        onSearchingChanged = {},
        onSourceNameChanged = {},
        onCountdownChanged = {},
        onNextEpisodeCardVisibleChanged = {},
    ) ?: return@coroutineScope null
    try {
        withTimeoutOrNull(TV_QUEUE_SEARCH_LIMIT_MS) { found.await() }
    } finally {
        search.cancel()
    }
}

/** Which parts the TV may skip in a video. Not in a party, where everyone skips together. */
internal fun PlayerScreenRuntime.tvVideoInfo(intervals: List<SkipInterval>, durationMs: Long = 0L): TvVideoInfo {
    val settings = playerSettingsUiState
    if (!settings.skipIntroEnabled || isPartySynced) return TvVideoInfo()
    return TvVideoInfo(
        skips = intervals.toTvSkips(settings.autoSkipSegmentTypes, settings.skipIntroOffsetSeconds, durationMs),
        autoKinds = settings.autoSkipSegmentTypes.mapTo(mutableSetOf()) { it.storedValue },
        // A film's last chapter often hides a scene after the credits.
        readChapters = isSeries,
    )
}

private fun PlayerScreenRuntime.playbackVideoId(episode: MetaVideo): String = buildPlaybackVideoId(
    parentMetaId = parentMetaId,
    seasonNumber = episode.season,
    episodeNumber = episode.episode,
    fallbackVideoId = episode.id,
)

private suspend fun PlayerScreenRuntime.tvInfoOf(episode: MetaVideo, stream: StreamItem): TvVideoInfo {
    val videoId = playbackVideoId(episode)
    val intervals = if (playerSettingsUiState.skipIntroEnabled) {
        withTimeoutOrNull(TV_SKIPS_LIMIT_MS) {
            resolveCreditsMarkerIntervals(isMovie = false, vid = videoId, season = episode.season, episode = episode.episode)
        }.orEmpty()
    } else {
        emptyList()
    }
    val track = if (shouldTrackWatchProgress) {
        TvWatchJournal.describe(
            playbackSession.copy(
                videoId = episode.id.takeIf { it.isNotBlank() } ?: videoId,
                seasonNumber = episode.season,
                episodeNumber = episode.episode,
                episodeTitle = episode.title,
                episodeThumbnail = episode.thumbnail,
                providerName = stream.addonName,
                providerAddonId = stream.addonId,
            ),
        )
    } else {
        ""
    }
    return tvVideoInfo(intervals).copy(track = track)
}

/** Without this, the TV only has the subtitles inside the next video. */
private suspend fun PlayerScreenRuntime.tvSubtitleFor(episode: MetaVideo, item: TvQueueItem): TvQueueSubtitle? {
    val current = selectedAddonSubtitle ?: return null
    val found = loadAddonSubtitles(addonSubtitleRequests(activeAddonSubtitleType, playbackVideoId(episode)))
        .filter { SubtitleLanguageMatching.matchesLanguageCode(it.language, current.language) }
    val best = found.firstOrNull { it.addonName == current.addonName } ?: found.firstOrNull() ?: return null
    AutoSyncPreferencesRepository.ensureLoaded()
    val fitted = if (AutoSyncPreferencesRepository.preferredSubtitleAutoSyncOnStart.value) {
        try {
            withTimeoutOrNull(TV_SUBTITLE_LIMIT_MS) {
                AutomaticSubtitleSync.findTimelineRetime(
                    sourceKey = item.url,
                    sourceHeaders = item.headers,
                    selectedSubtitleUrl = best.url,
                    selectedSubtitleHeaders = emptyMap(),
                    preferredLanguage = best.language,
                    alternativeSubtitles = found.filter { it.url != best.url }.map {
                        AutoSyncSubtitleCandidate(url = it.url, language = it.language, name = it.addonName ?: it.display)
                    },
                    allowLiveReference = false,
                )
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            null
        }
    } else {
        null
    }
    val url = fitted?.subtitleUrl ?: best.url
    return TvQueueSubtitle(
        url = url,
        timing = fitted?.timeline?.toAutoSyncDetails(url, applied = true)?.toTvTiming().orEmpty(),
        selectionKey = found.firstOrNull { it.url == url }?.selectionKey ?: url,
    )
}

private fun PlayerScreenRuntime.tvQueueItem(stream: StreamItem, episode: MetaVideo): TvQueueItem? {
    if (stream.serverTarget != null || stream.shouldOpenExternally || stream.behaviorHints.clearKeys != null) return null
    val url = stream.playableDirectUrl?.takeIf(::canTvOpen) ?: return null
    val number = "S${episode.season}E${episode.episode}"
    return TvQueueItem(
        videoId = episode.id,
        url = url,
        headers = sanitizePlaybackHeaders(stream.behaviorHints.proxyHeaders?.request),
        responseHeaders = sanitizePlaybackResponseHeaders(stream.behaviorHints.proxyHeaders?.response),
        streamType = stream.streamType,
        title = listOf(title, number, episode.title).filter { it.isNotBlank() }.joinToString(" - "),
    )
}

/** Addresses on this phone stop answering when it sleeps, so they can't be queued. */
internal fun canTvOpen(url: String): Boolean {
    val scheme = url.substringBefore("://", "").lowercase()
    if (scheme != "http" && scheme != "https") return false
    val host = url.substringAfter("://").substringBefore('/').substringBefore('?').substringAfterLast('@').lowercase()
    return host.isNotEmpty() && !host.startsWith("localhost") && !host.startsWith("127.") &&
        !host.startsWith("0.0.0.0") && !host.startsWith("[::1]")
}

/** True when the TV already has the next episode, so that no new search is needed. */
internal fun PlayerScreenRuntime.playQueuedEpisodeOnTv(nextVideoId: String, automatic: Boolean): Boolean {
    val controller = playerController ?: return false
    if (!playbackSnapshot.tvCanQueue || tvQueue.firstOrNull()?.item?.videoId != nextVideoId) return false
    nextEpisodeAutoPlayJob?.cancel()
    nextEpisodeAutoPlayJob = scope.launch {
        if (automatic) {
            for (i in 3 downTo 1) {
                nextEpisodeAutoPlayCountdown = i
                delay(1_000L)
            }
        } else {
            nextEpisodeAutoPlaySearching = true
        }
        controller.playNextOnTv()
        delay(TV_NEXT_ANSWER_LIMIT_MS)
        // No answer: forget the queue, so that the next try searches as usual.
        tvQueue = emptyList()
        controller.setTvQueue(emptyList())
        cancelNextEpisodeAutoPlay()
    }
    return true
}

/** Brings this screen up to date after the TV went on to a queued episode, or finished them all. */
internal fun PlayerScreenRuntime.onTvMovedOn(move: TvMovedOn) {
    if (tvMoveHandled) return
    val index = tvQueue.indexOfFirst { it.item.videoId == move.videoId }
    if (index < 0 && !move.stopped) return
    markWatchedOnTv(tvQueue.take(if (move.stopped) index + 1 else index).map { it.episode })
    tvMoveHandled = true
    if (move.stopped) {
        flushWatchProgress()
        args.onBack()
        return
    }
    val target = tvQueue[index]
    val rest = tvQueue.drop(index + 1)
    switchToEpisodeStream(target.stream, target.episode, isAutoPlay = true)
    if (activeVideoId != target.episode.id) return
    // The TV is already somewhere in this episode; it isn't to be moved.
    activeInitialPositionMs = 0L
    activeInitialProgressFraction = null
    tvPickedTracksFor = target.episode.id
    tvPickedSubtitle = target.item.subtitle?.selectionKey
    tvQueueVideoId = target.episode.id
    tvQueue = rest
    tvMoveHandled = false
}

private fun PlayerScreenRuntime.markWatchedOnTv(episodes: List<MetaVideo>) {
    val meta = playerMeta?.takeIf { it.id == parentMetaId } ?: return
    if (episodes.isEmpty() || !shouldTrackWatchProgress) return
    WatchingActions.togglePreviousEpisodesWatched(meta, episodes, areCurrentlyWatched = false)
}
