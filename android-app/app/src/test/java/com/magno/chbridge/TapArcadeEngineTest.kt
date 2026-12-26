package com.magno.chbridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TapArcadeEngineTest {

    @Test
    fun hitWindowBoundariesMatchSpec() {
        fun judgeAt(offsetMs: Long): TapJudgementKind? {
            val session = TapArcadeSession(listOf(TapNote(ms = 1000L, durMs = 0L, mask = 1, flags = 0)))
            return session.onLaneTap(0, 1000L + offsetMs)?.kind
        }

        assertEquals(TapJudgementKind.PERFECT, judgeAt(0L))
        assertEquals(TapJudgementKind.PERFECT, judgeAt(65L))
        assertEquals(TapJudgementKind.PERFECT, judgeAt(-65L))
        assertEquals(TapJudgementKind.GREAT, judgeAt(66L))
        assertEquals(TapJudgementKind.GREAT, judgeAt(-66L))
        assertEquals(TapJudgementKind.GREAT, judgeAt(125L))
        assertEquals(TapJudgementKind.GREAT, judgeAt(-125L))
        assertEquals(TapJudgementKind.GOOD, judgeAt(126L))
        assertEquals(TapJudgementKind.GOOD, judgeAt(-126L))
        assertEquals(TapJudgementKind.GOOD, judgeAt(185L))
        assertEquals(TapJudgementKind.GOOD, judgeAt(-185L))

        val missSession = TapArcadeSession(listOf(TapNote(ms = 1000L, durMs = 0L, mask = 1, flags = 0)))
        val misses = missSession.tick(1206L, pressedLanesMask = 0)
        assertEquals(1, misses.size)
        assertEquals(TapJudgementKind.MISS, misses[0].kind)
        assertEquals(1, missSession.miss)
    }

    @Test
    fun chordRequiresAllLanesWithinChordWindow() {
        // Two-note chord on lanes 0 and 1 at 1000ms
        val chord = listOf(TapNote(ms = 1000L, durMs = 0L, mask = (1 shl 0) or (1 shl 1), flags = 0))

        // Single lane tap alone must NOT complete the chord and eventually misses
        val singleLane = TapArcadeSession(chord)
        val first = singleLane.onLaneTap(0, 1000L)
        assertNotNull(first)
        assertEquals(TapJudgementKind.CHORD_PARTIAL, first!!.kind)
        assertEquals(0L, singleLane.score)
        assertEquals(0, singleLane.combo)
        val misses = singleLane.tick(1206L, pressedLanesMask = 0)
        assertEquals(1, misses.size)
        assertEquals(TapJudgementKind.MISS, misses[0].kind)

        // Second lane tapped 150ms later (> 85ms CHORD_WINDOW_MS) must NOT complete the chord
        val tooWide = TapArcadeSession(chord)
        assertEquals(TapJudgementKind.CHORD_PARTIAL, tooWide.onLaneTap(0, 1000L)?.kind)
        val lateSecond = tooWide.onLaneTap(1, 1150L)
        assertEquals(TapJudgementKind.CHORD_PARTIAL, lateSecond?.kind)
        assertEquals(0L, tooWide.score)
        val missesWide = tooWide.tick(1206L, pressedLanesMask = 0)
        assertEquals(1, missesWide.size)

        // Simultaneous / within 85ms completes chord cleanly with zero overtaps
        val valid = TapArcadeSession(chord)
        assertEquals(TapJudgementKind.CHORD_PARTIAL, valid.onLaneTap(0, 1000L)?.kind)
        val done = valid.onLaneTap(1, 1030L)
        assertEquals(TapJudgementKind.PERFECT, done?.kind)
        assertTrue(done!!.chordComplete)
        assertEquals(0, valid.overtap)
        assertEquals(1, valid.combo)
        assertEquals(300L, valid.score)
    }

    @Test
    fun overtapMashingBreaksComboDilutesAccuracyAndBlocksFullCombo() {
        val notes = listOf(
            TapNote(ms = 1000L, durMs = 0L, mask = 1, flags = 0),
            TapNote(ms = 2000L, durMs = 0L, mask = 2, flags = 0),
        )
        val session = TapArcadeSession(notes)
        assertEquals(TapJudgementKind.PERFECT, session.onLaneTap(0, 1000L)?.kind)
        assertEquals(1, session.combo)

        // Empty-lane mash breaks combo and counts as overtap
        val mash = session.onLaneTap(4, 1400L)
        assertEquals(TapJudgementKind.OVERTAP, mash?.kind)
        assertEquals(0, session.combo)
        assertEquals(1, session.overtap)

        assertEquals(TapJudgementKind.PERFECT, session.onLaneTap(1, 2000L)?.kind)
        val snap = session.snapshot()
        assertEquals(0, snap.miss)
        assertEquals(1, snap.overtap)
        assertTrue(snap.accuracy < 100.0)
        assertFalse(snap.isFullCombo)
        assertNotEquals("S+", snap.grade)
    }

    @Test
    fun chordSustainRequiresAllBitsHeldAndAllowsRegrip() {
        val sustainChord = listOf(
            TapNote(ms = 1000L, durMs = 600L, mask = (1 shl 0) or (1 shl 2), flags = 0)
        )
        val session = TapArcadeSession(sustainChord)
        session.onLaneTap(0, 1000L)
        session.onLaneTap(2, 1010L)
        val baseScore = session.score

        // Holding only one lane does NOT score sustain ticks
        session.tick(1200L, pressedLanesMask = (1 shl 0))
        assertEquals(0, session.activeSustainMask)
        assertEquals(baseScore, session.score)

        // Re-gripping an active sustain lane does NOT trigger overtap penalty
        val regrip = session.onLaneTap(2, 1210L)
        assertNull(regrip)
        assertEquals(0, session.overtap)

        // Holding both lanes activates sustain and scores ticks (capped)
        session.tick(1300L, pressedLanesMask = (1 shl 0) or (1 shl 2))
        assertEquals((1 shl 0) or (1 shl 2), session.activeSustainMask)
        assertTrue(session.score > baseScore)
    }

    @Test
    fun backwardSeekResetsStateAndSpeedAndHashGatePersonalBests() {
        val notesV1 = listOf(
            TapNote(ms = 1000L, durMs = 0L, mask = 1, flags = 0),
            TapNote(ms = 1500L, durMs = 0L, mask = 2, flags = 0),
        )
        val notesV2 = listOf(
            TapNote(ms = 1000L, durMs = 0L, mask = 1, flags = 0),
            TapNote(ms = 1500L, durMs = 0L, mask = 4, flags = 0),
        )

        val session = TapArcadeSession(notesV1)
        session.onLaneTap(0, 1000L)
        session.tick(1000L, pressedLanesMask = 0)
        assertEquals(300L, session.score)

        // Seeking backward clears prior hits/scores
        session.tick(200L, pressedLanesMask = 0)
        assertEquals(0L, session.score)
        assertFalse(session.isNoteHit(0))

        // Practice speed 0.75f must never record PB; 1.0f does
        assertFalse(shouldRecordPersonalBest(finished = true, score = 9999L, bestScore = 0L, speed = 0.75f))
        assertTrue(shouldRecordPersonalBest(finished = true, score = 9999L, bestScore = 0L, speed = 1.0f))
        assertFalse(shouldRecordPersonalBest(finished = false, score = 9999L, bestScore = 0L, speed = 1.0f))

        // Chart version hash changes when chart notes change
        val h1 = computeChartVersionHash(notesV1)
        val h2 = computeChartVersionHash(notesV2)
        assertNotEquals(h1, h2)
        assertNotEquals(
            personalBestKeys("SongA", "expert", h1).first,
            personalBestKeys("SongA", "expert", h2).first,
        )
    }

    @Test
    fun telemetryRecordsSignedDtPartialChordsMissesAndResetsCleanly() {
        val notes = listOf(
            TapNote(ms = 1000L, durMs = 0L, mask = 1, flags = 0),
            TapNote(ms = 2000L, durMs = 0L, mask = 2, flags = 0),
            TapNote(ms = 3000L, durMs = 0L, mask = (1 shl 0) or (1 shl 1), flags = 0),
            TapNote(ms = 4000L, durMs = 0L, mask = 4, flags = 0),
        )
        val session = TapArcadeSession(notes)
        // Tap 1: 20ms EARLY (signedDt = +20)
        session.onLaneTap(0, 980L)
        // Tap 2: 40ms LATE (signedDt = -40)
        session.onLaneTap(1, 2040L)
        // Note 3: partial chord only (lane 0), then expires -> miss + partial logged
        session.onLaneTap(0, 3000L)
        session.tick(3250L, pressedLanesMask = 0)
        // Note 4: completely missed
        session.tick(4250L, pressedLanesMask = 0)
        // Overtap
        session.onLaneTap(4, 4600L)

        val tel = session.exportTelemetry()
        assertEquals(4, tel.totalNotes)
        assertEquals(-10L, tel.medianSignedDtMs) // median of (+20, -40)
        assertTrue(tel.partialChordNoteIndices.contains(2))
        assertEquals(listOf(2, 3), tel.missedNoteIndices)
        assertTrue(tel.taps.any { it.kind == TapJudgementKind.OVERTAP && it.lane == 4 })
        assertTrue(tel.taps.any { it.kind == TapJudgementKind.CHORD_PARTIAL && it.noteIndex == 2 })

        session.reset()
        val afterReset = session.exportTelemetry()
        assertTrue(afterReset.taps.isEmpty())
        assertTrue(afterReset.missedNoteIndices.isEmpty())
        assertTrue(afterReset.partialChordNoteIndices.isEmpty())
        assertEquals(0L, afterReset.medianSignedDtMs)
    }
}
