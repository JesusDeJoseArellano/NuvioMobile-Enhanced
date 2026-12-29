package com.nuvio.app.features.autosync

import kotlin.math.abs
import kotlin.math.roundToLong

private const val TV_TIMING_TOLERANCE_MS = 20L

/**
 * The correction as the TV app reads it, or an empty text when the original timing stays: rows of
 * the moment in the video, the moment in the subtitle file that belongs to it, both in
 * milliseconds, and how fast the file runs from there, in millionths.
 */
internal fun AutoSyncDetails.toTvTiming(): String {
    if (!applied || segments.isEmpty()) return ""
    // Single lines already contain every later change of the offset.
    val rows = (if (cues.isEmpty()) segments else segments.take(1)).mapTo(mutableListOf()) { segment ->
        Row(segment.fromMediaMs, ((segment.fromMediaMs - segment.shiftMs) / segment.scale).roundToLong(), 1.0 / segment.scale)
    }
    if (cues.isNotEmpty()) {
        var last = rows.first()
        var lastVideoMs = last.videoMs
        var lastFileMs = Long.MIN_VALUE
        for (cue in cues.sortedBy { it.startTimeMs }) {
            if (cue.startTimeMs <= lastVideoMs || cue.originalStartTimeMs <= lastFileMs) continue
            lastVideoMs = cue.startTimeMs
            lastFileMs = cue.originalStartTimeMs
            val expected = last.fileMs + ((cue.startTimeMs - last.videoMs) * last.rate).roundToLong()
            if (abs(expected - cue.originalStartTimeMs) <= TV_TIMING_TOLERANCE_MS) continue
            last = Row(cue.startTimeMs, cue.originalStartTimeMs, last.rate)
            rows += last
        }
    }
    return rows.joinToString("*") { "${it.videoMs}_${it.fileMs}_${(it.rate * 1_000_000.0).roundToLong()}" }
}

private class Row(val videoMs: Long, val fileMs: Long, val rate: Double)
