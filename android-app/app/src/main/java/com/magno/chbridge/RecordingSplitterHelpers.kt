package com.magno.chbridge

import kotlin.math.max
import kotlin.math.min

const val MIN_SPLIT_GAP_MS = 3_000L

data class RecordingSegment(
    val startMs: Long,
    val endMs: Long,
    val title: String,
    val artist: String = "",
    val coverIndex: Int = -1,
    val include: Boolean = true,
)

data class WaveformBin(
    val rms: Float,
    val peak: Float,
    val low: Float,
    val mid: Float,
    val high: Float,
)

data class RecordingSessionInfo(
    val sessionId: String,
    val title: String,
    val durationMs: Long,
    val energyBins: List<Float>,
    val initialSegments: List<RecordingSegment>,
    val waveformBins: List<WaveformBin> = emptyList(),
)

data class BatchItemProgress(
    val index: Int,
    val title: String,
    val status: String,
    val pct: Int,
    val message: String,
    val folderName: String?,
)

fun fmtRecordingTime(ms: Long): String {
    val sec = (ms.coerceAtLeast(0L) / 1000L).toInt()
    val m = sec / 60
    val s = sec % 60
    return "$m:${s.toString().padStart(2, '0')}"
}

fun fmtRecordingTimePrecise(ms: Long): String {
    val clamped = ms.coerceAtLeast(0L)
    val totalTenths = (clamped + 50L) / 100L
    val tenths = (totalTenths % 10L).toInt()
    val totalSec = (totalTenths / 10L).toInt()
    val m = totalSec / 60
    val s = totalSec % 60
    return "$m:${s.toString().padStart(2, '0')}.$tenths"
}

/**
 * Parses "M:SS", "M:SS.d", "H:MM:SS.d", or raw seconds "123.5" into milliseconds.
 */
fun parseRecordingTimeMs(raw: String): Long? {
    val t = raw.trim()
    if (t.isEmpty()) return null
    val parts = t.split(":")
    return when (parts.size) {
        1 -> {
            val sec = parts[0].toDoubleOrNull() ?: return null
            if (sec < 0.0) return null
            (sec * 1000.0).toLong()
        }
        2 -> {
            val m = parts[0].toLongOrNull() ?: return null
            val s = parts[1].toDoubleOrNull() ?: return null
            if (m < 0L || s < 0.0 || s >= 60.0) return null
            m * 60_000L + (s * 1000.0).toLong()
        }
        3 -> {
            val h = parts[0].toLongOrNull() ?: return null
            val m = parts[1].toLongOrNull() ?: return null
            val s = parts[2].toDoubleOrNull() ?: return null
            if (h < 0L || m < 0L || m >= 60L || s < 0.0 || s >= 60.0) return null
            h * 3_600_000L + m * 60_000L + (s * 1000.0).toLong()
        }
        else -> null
    }
}

/**
 * Splits whichever segment contains [cutMs] into two segments at [cutMs],
 * enforcing [MIN_SPLIT_GAP_MS] on both halves.
 */
fun splitSegmentsAtMs(
    segments: List<RecordingSegment>,
    cutMs: Long,
    durationMs: Long,
): List<RecordingSegment> {
    if (segments.isEmpty()) {
        if (durationMs <= MIN_SPLIT_GAP_MS * 2) return emptyList()
        val c = cutMs.coerceIn(MIN_SPLIT_GAP_MS, durationMs - MIN_SPLIT_GAP_MS)
        return listOf(
            RecordingSegment(0L, c, "Track 1"),
            RecordingSegment(c, durationMs, "Track 2"),
        )
    }
    val out = ArrayList<RecordingSegment>(segments.size + 1)
    var didSplit = false
    for (seg in segments) {
        if (!didSplit && cutMs > seg.startMs + MIN_SPLIT_GAP_MS && cutMs < seg.endMs - MIN_SPLIT_GAP_MS) {
            out.add(seg.copy(endMs = cutMs))
            out.add(
                RecordingSegment(
                    startMs = cutMs,
                    endMs = seg.endMs,
                    title = "Track ${out.size + 1}",
                    artist = seg.artist,
                    include = seg.include,
                )
            )
            didSplit = true
        } else {
            out.add(seg)
        }
    }
    return out
}

/**
 * Moves the boundary between segment [boundaryIdx] and [boundaryIdx + 1] to [newCutMs],
 * clamped within [MIN_SPLIT_GAP_MS] of neighboring boundaries.
 */
fun moveSegmentBoundary(
    segments: List<RecordingSegment>,
    boundaryIdx: Int,
    newCutMs: Long,
): List<RecordingSegment> {
    if (boundaryIdx < 0 || boundaryIdx >= segments.size - 1) return segments
    val left = segments[boundaryIdx]
    val right = segments[boundaryIdx + 1]
    val lo = left.startMs + MIN_SPLIT_GAP_MS
    val hi = right.endMs - MIN_SPLIT_GAP_MS
    if (hi <= lo) return segments
    val clamped = newCutMs.coerceIn(lo, hi)
    return segments.mapIndexed { idx, seg ->
        when (idx) {
            boundaryIdx -> seg.copy(endMs = clamped)
            boundaryIdx + 1 -> seg.copy(startMs = clamped)
            else -> seg
        }
    }
}

fun setSegmentStartMs(
    segments: List<RecordingSegment>,
    segIdx: Int,
    newStartMs: Long,
): List<RecordingSegment> {
    if (segIdx !in segments.indices) return segments
    if (segIdx > 0 && segments[segIdx - 1].endMs == segments[segIdx].startMs) {
        return moveSegmentBoundary(segments, segIdx - 1, newStartMs)
    }
    val cur = segments[segIdx]
    val minAllowed = if (segIdx > 0) segments[segIdx - 1].endMs else 0L
    val maxAllowed = cur.endMs - MIN_SPLIT_GAP_MS
    if (maxAllowed <= minAllowed) return segments
    val clamped = newStartMs.coerceIn(minAllowed, maxAllowed)
    return segments.mapIndexed { i, s -> if (i == segIdx) s.copy(startMs = clamped) else s }
}

fun setSegmentEndMs(
    segments: List<RecordingSegment>,
    segIdx: Int,
    newEndMs: Long,
    durationMs: Long,
): List<RecordingSegment> {
    if (segIdx !in segments.indices) return segments
    if (segIdx < segments.lastIndex && segments[segIdx].endMs == segments[segIdx + 1].startMs) {
        return moveSegmentBoundary(segments, segIdx, newEndMs)
    }
    val cur = segments[segIdx]
    val minAllowed = cur.startMs + MIN_SPLIT_GAP_MS
    val maxAllowed = if (segIdx < segments.lastIndex) segments[segIdx + 1].startMs else durationMs
    if (maxAllowed <= minAllowed) return segments
    val clamped = newEndMs.coerceIn(minAllowed, maxAllowed)
    return segments.mapIndexed { i, s -> if (i == segIdx) s.copy(endMs = clamped) else s }
}

/**
 * Merges segment [boundaryIdx] and [boundaryIdx + 1] back into one segment.
 */
fun mergeSegmentsAtBoundary(
    segments: List<RecordingSegment>,
    boundaryIdx: Int,
): List<RecordingSegment> {
    if (boundaryIdx < 0 || boundaryIdx >= segments.size - 1) return segments
    val out = ArrayList<RecordingSegment>(segments.size - 1)
    var i = 0
    while (i < segments.size) {
        if (i == boundaryIdx) {
            val left = segments[i]
            val right = segments[i + 1]
            out.add(left.copy(endMs = right.endMs, include = left.include || right.include))
            i += 2
        } else {
            out.add(segments[i])
            i += 1
        }
    }
    return out
}
