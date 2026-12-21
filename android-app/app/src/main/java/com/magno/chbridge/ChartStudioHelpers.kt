package com.magno.chbridge

import kotlin.math.abs
import kotlin.math.max

const val AB_MATCH_WINDOW_MS = 28L
const val TECHNIQUE_MASK = 3 // FLAG_HOPO (1) or FLAG_TAP (2)

sealed class PrimaryNoteDiffStatus {
    data object UNCHANGED : PrimaryNoteDiffStatus()
    data object ADDED : PrimaryNoteDiffStatus()
    data class MODIFIED(
        val addedFretsMask: Int,
        val techniqueChanged: Boolean,
    ) : PrimaryNoteDiffStatus()
}

data class GhostNoteOverlay(
    val ms: Long,
    val durMs: Long,
    val ghostFretsMask: Int,
    val fullReferenceMask: Int,
    val flags: Int,
)

data class AbNoteDiffResult(
    val primaryNotes: List<PreviewNote>,
    val primaryStatuses: List<PrimaryNoteDiffStatus>,
    val ghostNotes: List<GhostNoteOverlay>,
)

fun lowerBoundPreviewNotes(notes: List<PreviewNote>, targetMs: Long): Int {
    var lo = 0
    var hi = notes.size
    while (lo < hi) {
        val mid = (lo + hi) ushr 1
        if (notes[mid].ms + notes[mid].durMs < targetMs) lo = mid + 1 else hi = mid
    }
    return lo
}

private fun sliceVisibleNotes(
    notes: List<PreviewNote>,
    windowStartMs: Long,
    windowEndMs: Long,
): List<PreviewNote> {
    if (notes.isEmpty() || windowEndMs < windowStartMs) return emptyList()
    val startIdx = lowerBoundPreviewNotes(notes, windowStartMs)
    if (startIdx >= notes.size) return emptyList()
    val out = ArrayList<PreviewNote>()
    for (i in startIdx until notes.size) {
        val n = notes[i]
        if (n.ms > windowEndMs) break
        out.add(n)
    }
    return out
}

/**
 * Classifies visible primary notes against a reference chart slice for A/B Ghost Overlay
 * and Split diff-rim highlighting.
 */
fun classifyVisibleAbNotes(
    primaryNotes: List<PreviewNote>,
    referenceNotes: List<PreviewNote>,
    windowStartMs: Long,
    windowEndMs: Long,
    fretMaskBits: Int = 0x1F,
): AbNoteDiffResult {
    val priSlice = sliceVisibleNotes(primaryNotes, windowStartMs, windowEndMs)
    val refSlice = sliceVisibleNotes(referenceNotes, windowStartMs, windowEndMs)

    if (refSlice.isEmpty()) {
        return AbNoteDiffResult(
            primaryNotes = priSlice,
            primaryStatuses = List(priSlice.size) { PrimaryNoteDiffStatus.ADDED },
            ghostNotes = emptyList(),
        )
    }

    val priUsed = BooleanArray(priSlice.size)
    val priStatuses = Array<PrimaryNoteDiffStatus>(priSlice.size) { PrimaryNoteDiffStatus.ADDED }
    val ghosts = ArrayList<GhostNoteOverlay>()

    var scanStart = 0
    for (ref in refSlice) {
        while (scanStart < priSlice.size && priSlice[scanStart].ms < ref.ms - AB_MATCH_WINDOW_MS) {
            scanStart++
        }
        var bestIdx = -1
        var bestDist = Long.MAX_VALUE
        var j = scanStart
        while (j < priSlice.size && priSlice[j].ms <= ref.ms + AB_MATCH_WINDOW_MS) {
            if (!priUsed[j]) {
                val dist = abs(priSlice[j].ms - ref.ms)
                if (dist < bestDist) {
                    bestDist = dist
                    bestIdx = j
                }
            }
            j++
        }

        if (bestIdx >= 0) {
            priUsed[bestIdx] = true
            val pri = priSlice[bestIdx]
            val priMask = pri.mask and fretMaskBits
            val refMask = ref.mask and fretMaskBits
            val techChanged = (pri.flags and TECHNIQUE_MASK) != (ref.flags and TECHNIQUE_MASK)
            if (priMask == refMask && !techChanged) {
                priStatuses[bestIdx] = PrimaryNoteDiffStatus.UNCHANGED
            } else {
                val addedMask = priMask and refMask.inv()
                val removedMask = refMask and priMask.inv()
                priStatuses[bestIdx] = PrimaryNoteDiffStatus.MODIFIED(
                    addedFretsMask = addedMask,
                    techniqueChanged = techChanged,
                )
                if (removedMask != 0) {
                    ghosts.add(
                        GhostNoteOverlay(
                            ms = pri.ms,
                            durMs = ref.durMs,
                            ghostFretsMask = removedMask,
                            fullReferenceMask = refMask,
                            flags = ref.flags,
                        )
                    )
                }
            }
        } else {
            val refMask = ref.mask and fretMaskBits
            if (refMask != 0) {
                ghosts.add(
                    GhostNoteOverlay(
                        ms = ref.ms,
                        durMs = ref.durMs,
                        ghostFretsMask = refMask,
                        fullReferenceMask = refMask,
                        flags = ref.flags,
                    )
                )
            }
        }
    }

    return AbNoteDiffResult(
        primaryNotes = priSlice,
        primaryStatuses = priStatuses.toList(),
        ghostNotes = ghosts,
    )
}

/**
 * Converts snake_case or raw section markers into clean display Title Case
 * while preserving already-clean labels like "Bars 1–8" or "Intro 1".
 */
fun formatSectionTitle(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return "Section"
    if (!trimmed.contains('_') && trimmed.any { it.isUpperCase() }) {
        return trimmed
    }
    return trimmed
        .replace('_', ' ')
        .split(Regex("\\s+"))
        .filter { it.isNotEmpty() }
        .joinToString(" ") { word ->
            if (word.length == 1 && word[0].isDigit()) word
            else word.replaceFirstChar { ch -> if (ch.isLowerCase()) ch.titlecase() else ch.toString() }
        }
}

/**
 * Removes trailing duplicate or prefix-redundant recipe tags from take labels.
 * e.g. "Intro 1 · Fresh Take · Fresh" -> "Intro 1 · Fresh Take"
 *      "Full · Classic GH · Classic" -> "Full · Classic GH"
 */
fun cleanTakeLabel(raw: String): String {
    val parts = raw.split("·").map { it.trim() }.filter { it.isNotEmpty() }.toMutableList()
    while (parts.size >= 2) {
        val last = parts.last().lowercase()
        val prev = parts[parts.size - 2].lowercase()
        val isDuplicateOrPrefix = last == prev ||
            prev.startsWith("$last ") ||
            (parts.size >= 3 && parts.dropLast(1).any { it.equals(parts.last(), ignoreCase = true) })
        if (isDuplicateOrPrefix) {
            parts.removeAt(parts.lastIndex)
        } else {
            break
        }
    }
    return if (parts.isEmpty()) raw.trim() else parts.joinToString(" · ")
}

/**
 * Returns (noteCount, nps) for notes falling inside [section.ms, section.endMs).
 */
fun computeSectionStats(section: PreviewSection, notes: List<PreviewNote>): Pair<Int, Double> {
    if (notes.isEmpty() || section.endMs <= section.ms) return 0 to 0.0
    var lo = 0
    var hi = notes.size
    while (lo < hi) {
        val mid = (lo + hi) ushr 1
        if (notes[mid].ms < section.ms) lo = mid + 1 else hi = mid
    }
    var count = 0
    for (i in lo until notes.size) {
        val n = notes[i]
        if (n.ms >= section.endMs) break
        count++
    }
    val spanSec = max(0.5, (section.endMs - section.ms).toDouble() / 1000.0)
    return count to (count.toDouble() / spanSec)
}

/**
 * Instantaneous local notes/sec readout at playheadMs.
 */
fun livePlayheadNps(
    densityBins: List<Float>,
    maxBinNps: Double,
    notes: List<PreviewNote>,
    durationMs: Long,
    playheadMs: Long,
): Double {
    val safeDur = max(1000L, durationMs)
    if (densityBins.isNotEmpty() && maxBinNps > 0.0) {
        val idx = ((playheadMs.toDouble() / safeDur.toDouble()) * densityBins.size)
            .toInt()
            .coerceIn(0, densityBins.lastIndex)
        return (densityBins[idx].toDouble().coerceIn(0.0, 1.0) * maxBinNps)
    }
    if (notes.isEmpty()) return 0.0
    val winLo = playheadMs - 1000L
    val winHi = playheadMs + 1000L
    var count = 0
    val startIdx = lowerBoundPreviewNotes(notes, winLo)
    for (i in startIdx until notes.size) {
        val n = notes[i]
        if (n.ms > winHi) break
        if (n.ms >= winLo) count++
    }
    return count.toDouble() / 2.0
}
