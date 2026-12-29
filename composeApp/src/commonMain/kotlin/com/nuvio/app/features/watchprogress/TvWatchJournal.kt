package com.nuvio.app.features.watchprogress

import com.nuvio.app.core.logging.InAppLogger
import com.nuvio.app.features.profiles.ProfileRepository
import com.nuvio.app.features.watching.application.WatchingActions
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** One line of the TV's own watch log. [track] is what [TvWatchJournal.describe] had made of the video. */
internal data class TvWatchedRow(
    val track: String,
    val positionMs: Long,
    val durationMs: Long,
    val ended: Boolean,
    val watchedAtMs: Long,
)

/**
 * Brings watch progress up to date after the TV played on without this phone. iOS stops the app when
 * the phone is locked, so then only the TV knows which episodes were watched.
 */
internal object TvWatchJournal {
    private const val STALE_MS = 15 * 60_000L

    @Serializable
    private data class Track(val profileId: Int, val entry: WatchProgressEntry)

    private class Known(val positionMs: Long, val untilMs: Long)

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }

    /** How far the TV got in videos that a player screen here may still remember from earlier. */
    private val known = mutableMapOf<String, Known>()

    fun describe(session: WatchProgressPlaybackSession): String {
        if (session.isLiveTvSession()) return ""
        return json.encodeToString(
            Track.serializer(),
            Track(
                session.profileId,
                WatchProgressEntry(
                    contentType = session.contentType,
                    parentMetaId = session.parentMetaId,
                    parentMetaType = session.parentMetaType,
                    videoId = session.videoId,
                    title = session.title,
                    logo = session.logo,
                    poster = session.poster,
                    background = session.background,
                    seasonNumber = session.seasonNumber,
                    episodeNumber = session.episodeNumber,
                    episodeTitle = session.episodeTitle,
                    episodeThumbnail = session.episodeThumbnail,
                    lastPositionMs = 0L,
                    durationMs = 0L,
                    lastUpdatedEpochMs = 0L,
                    providerName = session.providerName,
                    providerAddonId = session.providerAddonId,
                ),
            ),
        )
    }

    /** Takes over the rows from after [heardUntilMs], when this phone last followed the TV itself. */
    fun apply(rows: List<TvWatchedRow>, heardUntilMs: Long) {
        val missed = rows.filter { it.watchedAtMs > heardUntilMs + 3_000L && it.durationMs > 0L }.sortedBy { it.watchedAtMs }
        if (missed.isEmpty()) return
        val now = WatchProgressClock.nowEpochMs()
        val entries = missed.mapNotNull { row ->
            val track = runCatching { json.decodeFromString(Track.serializer(), row.track) }.getOrNull()
            if (track == null || track.profileId != ProfileRepository.activeProfileId) return@mapNotNull null
            val before = WatchProgressRepository.progressForVideo(
                videoId = track.entry.videoId,
                parentMetaId = track.entry.parentMetaId,
                seasonNumber = track.entry.seasonNumber,
                episodeNumber = track.entry.episodeNumber,
            )
            known[track.entry.videoId] = Known(if (row.ended) Long.MAX_VALUE else row.positionMs, now + STALE_MS)
            track.entry.copy(
                lastPositionMs = if (row.ended) row.durationMs else row.positionMs,
                durationMs = row.durationMs,
                isCompleted = row.ended,
                // What this phone wrote down when it lost the TV is newer, but knows less.
                lastUpdatedEpochMs = maxOf(row.watchedAtMs, (before?.lastUpdatedEpochMs ?: 0L) + 1L),
            ).normalizedCompletion()
        }
        if (entries.isEmpty()) return
        // Whatever came first on the TV also comes first here.
        var last = 0L
        val ordered = entries.map { entry ->
            last = maxOf(entry.lastUpdatedEpochMs, last + 1L)
            entry.copy(lastUpdatedEpochMs = last)
        }
        InAppLogger.info("TvWatchJournal", "taking over ${ordered.size} videos from the TV")
        ordered.map { it.parentMetaId }.distinct()
            .forEach(ContinueWatchingPreferencesRepository::removeDismissedNextUpKeysForContent)
        WatchProgressRepository.applyExternalProgress(ordered)
        ordered.filter { it.isCompleted }.forEach { WatchingActions.onProgressEntryUpdated(it) }
    }

    /** True for a position that this phone remembers from before the TV played on without it. */
    fun knowsBetter(videoId: String, positionMs: Long, isPlaying: Boolean): Boolean {
        val entry = known[videoId] ?: return false
        if (isPlaying || WatchProgressClock.nowEpochMs() > entry.untilMs) {
            known.remove(videoId)
            return false
        }
        return positionMs < entry.positionMs
    }
}
