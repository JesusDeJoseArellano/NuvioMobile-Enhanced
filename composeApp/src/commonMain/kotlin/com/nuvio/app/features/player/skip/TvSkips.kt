package com.nuvio.app.features.player.skip

/** A part of a video that the TV passes over by itself, in milliseconds. */
data class TvSkip(val startMs: Long, val endMs: Long, val targetMs: Long, val kind: String)

/** What automatic skipping would do here, for a TV that does it without this phone. */
internal fun List<SkipInterval>.toTvSkips(
    selectedTypes: Set<AutoSkipSegmentType>,
    offsetSeconds: Int,
    durationMs: Long = 0L,
): List<TvSkip> = mapNotNull { interval ->
    if (!interval.shouldAutoSkip(selectedTypes)) return@mapNotNull null
    val kind = AutoSkipSegmentType.fromSkipIntervalType(interval.type) ?: return@mapNotNull null
    val action = interval.internalSkipAction(this, durationMs) ?: return@mapNotNull null
    val start = maxOf(interval.startTime, interval.skipButtonStartTime(offsetSeconds))
    TvSkip(
        startMs = (start * 1_000.0).toLong(),
        endMs = (interval.endTime * 1_000.0).toLong(),
        targetMs = action.targetMs,
        kind = kind.storedValue,
    )
}.filter { it.endMs in it.startMs + 1..MAX_TIME_MS && it.targetMs in it.endMs..MAX_TIME_MS }

private const val MAX_TIME_MS = 48L * 3_600_000L

internal fun SkipInterval.skipButtonStartTime(offsetSeconds: Int): Double =
    if (isIntroLikeSkipInterval() && offsetSeconds != 0) {
        (startTime + offsetSeconds).coerceIn(0.0, maxOf(startTime, endTime - 1.0))
    } else {
        startTime
    }

private fun SkipInterval.isIntroLikeSkipInterval(): Boolean =
    when (type.lowercase()) {
        "intro", "op", "mixed-op" -> true
        else -> false
    }
