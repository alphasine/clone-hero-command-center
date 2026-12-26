package com.magno.chbridge

import java.security.MessageDigest
import kotlin.math.abs
import kotlin.math.max

const val TAP_PERFECT_MS = 65L
const val TAP_GREAT_MS = 125L
const val TAP_GOOD_MS = 185L
const val TAP_MISS_AFTER_MS = 205L
const val TAP_CHORD_WINDOW_MS = 85L
const val TAP_SUSTAIN_MIN_DUR_MS = 180L
const val TAP_SUSTAIN_TICK_MS = 85L
const val TAP_MAX_SUSTAIN_TICKS_PER_FRAME = 4
const val TAP_FLAG_STAR_POWER = 4

enum class TapJudgementKind {
    PERFECT,
    GREAT,
    GOOD,
    MISS,
    OVERTAP,
    CHORD_PARTIAL,
}

data class TapNote(
    val ms: Long,
    val durMs: Long,
    val mask: Int,
    val flags: Int,
)

data class TapEvent(
    val kind: TapJudgementKind,
    val noteIndex: Int,
    val lane: Int,
    val timingSub: String,
    val pointsAwarded: Long,
    val isStarPower: Boolean,
    val chordComplete: Boolean,
)

data class TapRecordEntry(
    val ms: Long,
    val lane: Int,
    val kind: TapJudgementKind,
    val noteIndex: Int,
    val signedDtMs: Long,
)

data class PlaySessionTelemetry(
    val taps: List<TapRecordEntry>,
    val missedNoteIndices: List<Int>,
    val partialChordNoteIndices: List<Int>,
    val medianSignedDtMs: Long,
    val totalNotes: Int,
)

data class TapScoreSnapshot(
    val score: Long,
    val combo: Int,
    val maxCombo: Int,
    val perfect: Int,
    val great: Int,
    val good: Int,
    val miss: Int,
    val overtap: Int,
    val totalNotes: Int,
    val starEnergy: Float,
    val feverActive: Boolean,
    val feverEndMs: Long,
    val feverDurationMs: Long,
    val activeSustainMask: Int,
) {
    val multiplier: Int
        get() {
            val baseMul = when {
                combo >= 30 -> 4
                combo >= 20 -> 3
                combo >= 10 -> 2
                else -> 1
            }
            return if (feverActive) baseMul * 2 else baseMul
        }

    val liveAccuracy: Double
        get() {
            val judged = perfect + great + good + miss + overtap
            if (judged <= 0) return 100.0
            val weighted = perfect * 1.0 + great * 0.75 + good * 0.45
            return (weighted / judged.toDouble()) * 100.0
        }

    val accuracy: Double
        get() {
            val denom = totalNotes + overtap
            if (denom <= 0) return 100.0
            val weighted = perfect * 1.0 + great * 0.75 + good * 0.45
            return (weighted / denom.toDouble()) * 100.0
        }

    val grade: String
        get() = when {
            accuracy >= 98.0 && miss == 0 && overtap == 0 -> "S+"
            accuracy >= 93.0 -> "S"
            accuracy >= 85.0 -> "A"
            accuracy >= 75.0 -> "B"
            accuracy >= 60.0 -> "C"
            else -> "D"
        }

    val isFullCombo: Boolean
        get() = totalNotes > 0 && miss == 0 && overtap == 0 && (perfect + great + good) >= totalNotes
}

fun tapNoteLowerBound(notes: List<TapNote>, minEndMs: Long): Int {
    var lo = 0
    var hi = notes.size
    while (lo < hi) {
        val mid = (lo + hi) ushr 1
        if (notes[mid].ms + notes[mid].durMs < minEndMs) lo = mid + 1 else hi = mid
    }
    return lo
}

fun computeChartVersionHash(notes: List<TapNote>): String {
    val md = MessageDigest.getInstance("SHA-256")
    for (n in notes) {
        val line = "${n.ms}:${n.durMs}:${n.mask}:${n.flags}\n"
        md.update(line.toByteArray(Charsets.UTF_8))
    }
    return md.digest().take(6).joinToString("") { "%02x".format(it) }
}

fun personalBestKeys(folder: String, diff: String, chartVersionHash: String): Pair<String, String> =
    "best_${folder}_${diff}_$chartVersionHash" to "grade_${folder}_${diff}_$chartVersionHash"

fun shouldRecordPersonalBest(finished: Boolean, score: Long, bestScore: Long, speed: Float): Boolean =
    finished && speed >= 0.99f && score > bestScore

class TapArcadeSession(val notes: List<TapNote>) {
    private val hitIndices = BooleanArray(notes.size)
    private val missedIndices = BooleanArray(notes.size)
    private val partialChordMask = IntArray(notes.size)
    private val partialChordFirstTapMs = LongArray(notes.size)
    private val partialChordWorstAbsDt = LongArray(notes.size)
    private val partialChordLastSignedDt = LongArray(notes.size)

    var score: Long = 0L
        private set
    var combo: Int = 0
        private set
    var maxCombo: Int = 0
        private set
    var perfect: Int = 0
        private set
    var great: Int = 0
        private set
    var good: Int = 0
        private set
    var miss: Int = 0
        private set
    var overtap: Int = 0
        private set
    var starEnergy: Float = 0f
        private set
    var feverActive: Boolean = false
        private set
    var feverEndMs: Long = 0L
        private set
    var feverDurationMs: Long = 1L
        private set
    var activeSustainMask: Int = 0
        private set

    private var lastSustainTickMs: Long = 0L
    private var lastPlayheadMs: Long = 0L
    private val recordedTaps = mutableListOf<TapRecordEntry>()
    private val missedNoteLog = linkedSetOf<Int>()
    private val partialChordNoteLog = linkedSetOf<Int>()

    fun isNoteHit(index: Int): Boolean = index in hitIndices.indices && hitIndices[index]

    fun isNoteMissed(index: Int): Boolean = index in missedIndices.indices && missedIndices[index]

    fun exportTelemetry(): PlaySessionTelemetry {
        val hitDts = recordedTaps
            .filter { it.kind == TapJudgementKind.PERFECT || it.kind == TapJudgementKind.GREAT || it.kind == TapJudgementKind.GOOD }
            .map { it.signedDtMs }
            .sorted()
        val medianDt = when {
            hitDts.isEmpty() -> 0L
            hitDts.size % 2 == 1 -> hitDts[hitDts.size / 2]
            else -> (hitDts[hitDts.size / 2 - 1] + hitDts[hitDts.size / 2]) / 2L
        }
        return PlaySessionTelemetry(
            taps = recordedTaps.toList(),
            missedNoteIndices = missedNoteLog.toList(),
            partialChordNoteIndices = partialChordNoteLog.toList(),
            medianSignedDtMs = medianDt,
            totalNotes = notes.size,
        )
    }

    fun reset() {
        hitIndices.fill(false)
        missedIndices.fill(false)
        partialChordMask.fill(0)
        partialChordFirstTapMs.fill(0L)
        partialChordWorstAbsDt.fill(0L)
        partialChordLastSignedDt.fill(0L)
        score = 0L
        combo = 0
        maxCombo = 0
        perfect = 0
        great = 0
        good = 0
        miss = 0
        overtap = 0
        starEnergy = 0f
        feverActive = false
        feverEndMs = 0L
        feverDurationMs = 1L
        activeSustainMask = 0
        lastSustainTickMs = 0L
        lastPlayheadMs = 0L
        recordedTaps.clear()
        missedNoteLog.clear()
        partialChordNoteLog.clear()
    }

    fun snapshot(): TapScoreSnapshot = TapScoreSnapshot(
        score = score,
        combo = combo,
        maxCombo = maxCombo,
        perfect = perfect,
        great = great,
        good = good,
        miss = miss,
        overtap = overtap,
        totalNotes = notes.size,
        starEnergy = starEnergy,
        feverActive = feverActive,
        feverEndMs = feverEndMs,
        feverDurationMs = feverDurationMs,
        activeSustainMask = activeSustainMask,
    )

    private fun currentMultiplier(): Int {
        val baseMul = when {
            combo >= 30 -> 4
            combo >= 20 -> 3
            combo >= 10 -> 2
            else -> 1
        }
        return if (feverActive) baseMul * 2 else baseMul
    }

    private fun isHoldingActiveSustainLane(laneBit: Int, nowMs: Long): Boolean {
        val susStart = tapNoteLowerBound(notes, nowMs - 40L)
        for (i in susStart until notes.size) {
            val n = notes[i]
            if (n.ms > nowMs) break
            if (!hitIndices[i]) continue
            if (n.durMs > TAP_SUSTAIN_MIN_DUR_MS && nowMs >= n.ms && nowMs <= n.ms + n.durMs) {
                if ((n.mask and laneBit) != 0) return true
            }
        }
        return false
    }

    fun onLaneTap(lane: Int, nowMs: Long): TapEvent? {
        if (lane !in 0..4) return null
        val bit = 1 shl lane
        var bestIdx = -1
        var bestSignedDt = 0L
        var bestAbsDt = Long.MAX_VALUE
        var bestPrefersPartial = false
        val startIdx = tapNoteLowerBound(notes, nowMs - TAP_GOOD_MS)

        for (i in startIdx until notes.size) {
            val n = notes[i]
            val dt = n.ms - nowMs
            if (dt > TAP_GOOD_MS) break
            if (hitIndices[i] || missedIndices[i]) continue
            if (dt < -TAP_GOOD_MS) continue
            val reqMask = n.mask and 0x1F
            if ((reqMask and bit) == 0) continue
            if ((partialChordMask[i] and bit) != 0) {
                // Already tapped this lane for this chord; ignore only if still within chord window
                if (abs(nowMs - partialChordFirstTapMs[i]) <= TAP_CHORD_WINDOW_MS) {
                    continue
                }
            }
            val ad = abs(dt)
            val isInProgress = partialChordMask[i] != 0 && abs(nowMs - partialChordFirstTapMs[i]) <= TAP_CHORD_WINDOW_MS
            val better = when {
                bestIdx < 0 -> true
                isInProgress && !bestPrefersPartial -> true
                isInProgress == bestPrefersPartial && ad < bestAbsDt -> true
                else -> false
            }
            if (better) {
                bestIdx = i
                bestAbsDt = ad
                bestSignedDt = dt
                bestPrefersPartial = isInProgress
            }
        }

        if (bestIdx < 0) {
            if (isHoldingActiveSustainLane(bit, nowMs)) {
                return null
            }
            overtap += 1
            combo = 0
            recordedTaps.add(TapRecordEntry(ms = nowMs, lane = lane, kind = TapJudgementKind.OVERTAP, noteIndex = -1, signedDtMs = 0L))
            return TapEvent(
                kind = TapJudgementKind.OVERTAP,
                noteIndex = -1,
                lane = lane,
                timingSub = "",
                pointsAwarded = 0L,
                isStarPower = false,
                chordComplete = false,
            )
        }

        val note = notes[bestIdx]
        val reqMask = note.mask and 0x1F
        val isSp = (note.flags and TAP_FLAG_STAR_POWER) != 0
        var evalAbsDt = bestAbsDt
        var evalSignedDt = bestSignedDt

        if (Integer.bitCount(reqMask) >= 2) {
            if (partialChordMask[bestIdx] != 0 && abs(nowMs - partialChordFirstTapMs[bestIdx]) > TAP_CHORD_WINDOW_MS) {
                // Prior partial tap expired outside CHORD_WINDOW_MS; restart from this lane only.
                partialChordMask[bestIdx] = 0
                partialChordFirstTapMs[bestIdx] = 0L
                partialChordWorstAbsDt[bestIdx] = 0L
            }
            if (partialChordMask[bestIdx] == 0) {
                partialChordFirstTapMs[bestIdx] = nowMs
                partialChordWorstAbsDt[bestIdx] = 0L
            }
            partialChordMask[bestIdx] = partialChordMask[bestIdx] or bit
            partialChordWorstAbsDt[bestIdx] = max(partialChordWorstAbsDt[bestIdx], bestAbsDt)
            partialChordLastSignedDt[bestIdx] = bestSignedDt
            if ((partialChordMask[bestIdx] and reqMask) != reqMask) {
                partialChordNoteLog.add(bestIdx)
                recordedTaps.add(TapRecordEntry(ms = nowMs, lane = lane, kind = TapJudgementKind.CHORD_PARTIAL, noteIndex = bestIdx, signedDtMs = bestSignedDt))
                return TapEvent(
                    kind = TapJudgementKind.CHORD_PARTIAL,
                    noteIndex = bestIdx,
                    lane = lane,
                    timingSub = "",
                    pointsAwarded = 0L,
                    isStarPower = isSp,
                    chordComplete = false,
                )
            }
            evalAbsDt = partialChordWorstAbsDt[bestIdx]
            evalSignedDt = partialChordLastSignedDt[bestIdx]
        }

        hitIndices[bestIdx] = true
        partialChordMask[bestIdx] = 0
        val timingSub = when {
            evalAbsDt <= 32L -> ""
            evalSignedDt > 0L -> "EARLY"
            else -> "LATE"
        }
        val (kind, basePts) = when {
            evalAbsDt <= TAP_PERFECT_MS -> {
                perfect += 1
                TapJudgementKind.PERFECT to 300
            }
            evalAbsDt <= TAP_GREAT_MS -> {
                great += 1
                TapJudgementKind.GREAT to 200
            }
            else -> {
                good += 1
                TapJudgementKind.GOOD to 100
            }
        }
        combo += 1
        if (combo > maxCombo) maxCombo = combo
        val awarded = (basePts * currentMultiplier()).toLong()
        score += awarded
        if (!feverActive) {
            val gain = if (isSp) 0.095f else 0.042f
            starEnergy = (starEnergy + gain).coerceAtMost(1f)
        }
        recordedTaps.add(TapRecordEntry(ms = nowMs, lane = lane, kind = kind, noteIndex = bestIdx, signedDtMs = evalSignedDt))
        return TapEvent(
            kind = kind,
            noteIndex = bestIdx,
            lane = lane,
            timingSub = timingSub,
            pointsAwarded = awarded,
            isStarPower = isSp,
            chordComplete = true,
        )
    }

    fun activateFever(nowMs: Long): Boolean {
        if (feverActive || starEnergy < 0.5f) return false
        val dur = (starEnergy * 11000f).toLong().coerceAtLeast(5000L)
        feverActive = true
        feverDurationMs = dur
        feverEndMs = nowMs + dur
        starEnergy = 0f
        return true
    }

    fun tick(nowMs: Long, pressedLanesMask: Int): List<TapEvent> {
        if (lastPlayheadMs > 0L && nowMs + 250L < lastPlayheadMs) {
            reset()
        }
        lastPlayheadMs = nowMs

        if (feverActive && nowMs >= feverEndMs) {
            feverActive = false
        }

        val events = mutableListOf<TapEvent>()
        val missStart = tapNoteLowerBound(notes, nowMs - TAP_MISS_AFTER_MS - 300L)
        for (i in missStart until notes.size) {
            val n = notes[i]
            if (n.ms > nowMs) break
            if (hitIndices[i] || missedIndices[i]) continue
            if (nowMs - n.ms > TAP_MISS_AFTER_MS) {
                missedIndices[i] = true
                if (partialChordMask[i] != 0) partialChordNoteLog.add(i)
                missedNoteLog.add(i)
                partialChordMask[i] = 0
                partialChordFirstTapMs[i] = 0L
                partialChordWorstAbsDt[i] = 0L
                miss += 1
                combo = 0
                events.add(
                    TapEvent(
                        kind = TapJudgementKind.MISS,
                        noteIndex = i,
                        lane = -1,
                        timingSub = "",
                        pointsAwarded = 0L,
                        isStarPower = false,
                        chordComplete = false,
                    )
                )
            }
        }

        var susMask = 0
        val susStart = tapNoteLowerBound(notes, nowMs - 40L)
        for (i in susStart until notes.size) {
            val n = notes[i]
            if (n.ms > nowMs) break
            if (!hitIndices[i]) continue
            if (n.durMs > TAP_SUSTAIN_MIN_DUR_MS && nowMs >= n.ms && nowMs <= n.ms + n.durMs) {
                val reqMask = n.mask and 0x1F
                if (reqMask != 0 && (pressedLanesMask and reqMask) == reqMask) {
                    susMask = susMask or reqMask
                }
            }
        }
        activeSustainMask = susMask

        if (susMask != 0) {
            if (lastSustainTickMs == 0L) {
                lastSustainTickMs = nowMs
                score += (18 * currentMultiplier()).toLong()
                if (!feverActive) starEnergy = (starEnergy + 0.008f).coerceAtMost(1f)
            } else {
                var ticks = 0
                while (nowMs - lastSustainTickMs >= TAP_SUSTAIN_TICK_MS && ticks < TAP_MAX_SUSTAIN_TICKS_PER_FRAME) {
                    lastSustainTickMs += TAP_SUSTAIN_TICK_MS
                    ticks += 1
                    score += (18 * currentMultiplier()).toLong()
                    if (!feverActive) starEnergy = (starEnergy + 0.008f).coerceAtMost(1f)
                }
                if (ticks >= TAP_MAX_SUSTAIN_TICKS_PER_FRAME && nowMs - lastSustainTickMs >= TAP_SUSTAIN_TICK_MS) {
                    lastSustainTickMs = nowMs
                }
            }
        } else {
            lastSustainTickMs = 0L
        }

        return events
    }
}
