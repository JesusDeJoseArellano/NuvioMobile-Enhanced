package com.nuvio.app.features.player.skip

/** A part of a video that the TV passes over by itself, in milliseconds. */
data class TvSkip(val startMs: Long, val endMs: Long, val targetMs: Long, val kind: String, val auto: Boolean)

/** What the TV needs to know to do without this phone. */
data class TvVideoInfo(
    val skips: List<TvSkip> = emptyList(),
    /** What to skip by itself when the TV finds it among the file's own chapters. */
    val autoKinds: Set<String> = emptySet(),
    val readChapters: Boolean = false,
    /** For the TV's watch log. */
    val track: String = "",
)

/** The parts that can be skipped. The TV passes over some by itself and has a button for the others. */
internal fun List<SkipInterval>.toTvSkips(
    selectedTypes: Set<AutoSkipSegmentType>,
    offsetSeconds: Int,
    durationMs: Long = 0L,
): List<TvSkip> = mapNotNull { interval ->
    if (!interval.startTime.isFinite() || !interval.endTime.isFinite() || interval.startTime < 0) return@mapNotNull null
    val kind = AutoSkipSegmentType.fromSkipIntervalType(interval.type) ?: return@mapNotNull null
    val action = interval.internalSkipAction(this, durationMs) ?: return@mapNotNull null
    val start = maxOf(interval.startTime, interval.skipButtonStartTime(offsetSeconds))
    TvSkip(
        startMs = (start * 1_000.0).toLong(),
        endMs = (interval.endTime * 1_000.0).toLong(),
        targetMs = action.targetMs,
        kind = kind.storedValue,
        auto = interval.shouldAutoSkip(selectedTypes),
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
