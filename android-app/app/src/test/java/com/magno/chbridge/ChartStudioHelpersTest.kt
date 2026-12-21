package com.magno.chbridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChartStudioHelpersTest {

    @Test
    fun unchangedNotesProduceZeroGhosts() {
        val notes = listOf(
            PreviewNote(ms = 1000L, durMs = 0L, mask = 0b00001, flags = 0),
            PreviewNote(ms = 1500L, durMs = 200L, mask = 0b00101, flags = 1),
        )
        val res = classifyVisibleAbNotes(
            primaryNotes = notes,
            referenceNotes = notes,
            windowStartMs = 0L,
            windowEndMs = 3000L,
        )
        assertEquals(2, res.primaryStatuses.size)
        assertEquals(PrimaryNoteDiffStatus.UNCHANGED, res.primaryStatuses[0])
        assertEquals(PrimaryNoteDiffStatus.UNCHANGED, res.primaryStatuses[1])
        assertTrue(res.ghostNotes.isEmpty())
    }

    @Test
    fun chordToSingleNoteEmitsGhostGemAndFullRefMask() {
        val liveA = listOf(
            PreviewNote(ms = 1000L, durMs = 0L, mask = 0b00101, flags = 0), // Green + Yellow chord
        )
        val draftB = listOf(
            PreviewNote(ms = 1008L, durMs = 0L, mask = 0b00001, flags = 0), // Green only
        )
        val res = classifyVisibleAbNotes(
            primaryNotes = draftB,
            referenceNotes = liveA,
            windowStartMs = 0L,
            windowEndMs = 2000L,
        )
        assertEquals(1, res.primaryStatuses.size)
        assertEquals(
            PrimaryNoteDiffStatus.MODIFIED(addedFretsMask = 0, techniqueChanged = false),
            res.primaryStatuses[0],
        )
        assertEquals(1, res.ghostNotes.size)
        val ghost = res.ghostNotes[0]
        assertEquals(1008L, ghost.ms)
        assertEquals(0b00100, ghost.ghostFretsMask)
        assertEquals(0b00101, ghost.fullReferenceMask)
    }

    @Test
    fun strumToHopoSameFretMarksModifiedWithoutGhost() {
        val liveA = listOf(
            PreviewNote(ms = 2000L, durMs = 0L, mask = 0b00010, flags = 0),
        )
        val draftB = listOf(
            PreviewNote(ms = 2000L, durMs = 0L, mask = 0b00010, flags = 1), // HOPO
        )
        val res = classifyVisibleAbNotes(
            primaryNotes = draftB,
            referenceNotes = liveA,
            windowStartMs = 0L,
            windowEndMs = 3000L,
        )
        assertEquals(
            PrimaryNoteDiffStatus.MODIFIED(addedFretsMask = 0, techniqueChanged = true),
            res.primaryStatuses[0],
        )
        assertTrue(res.ghostNotes.isEmpty())
    }

    @Test
    fun removedAndAddedNotesClassifyProperly() {
        val liveA = listOf(
            PreviewNote(ms = 1000L, durMs = 150L, mask = 0b01000, flags = 2), // removed
        )
        val draftB = listOf(
            PreviewNote(ms = 1500L, durMs = 0L, mask = 0b10000, flags = 1), // added
        )
        val res = classifyVisibleAbNotes(
            primaryNotes = draftB,
            referenceNotes = liveA,
            windowStartMs = 0L,
            windowEndMs = 3000L,
        )
        assertEquals(PrimaryNoteDiffStatus.ADDED, res.primaryStatuses[0])
        assertEquals(1, res.ghostNotes.size)
        assertEquals(1000L, res.ghostNotes[0].ms)
        assertEquals(0b01000, res.ghostNotes[0].ghostFretsMask)
        assertEquals(150L, res.ghostNotes[0].durMs)
        assertEquals(2, res.ghostNotes[0].flags)
    }

    @Test
    fun formatSectionTitleCleansSnakeCaseAndPreservesCleanLabels() {
        assertEquals("Gtr Solo 1", formatSectionTitle("gtr_solo_1"))
        assertEquals("Verse 1", formatSectionTitle("verse_1"))
        assertEquals("Chorus 2a", formatSectionTitle("chorus_2a"))
        assertEquals("Bars 1–8", formatSectionTitle("Bars 1–8"))
        assertEquals("Intro 1", formatSectionTitle("Intro 1"))
    }

    @Test
    fun cleanTakeLabelRemovesRedundantSuffixes() {
        assertEquals("Intro 1 · Fresh Take", cleanTakeLabel("Intro 1 · Fresh Take · Fresh"))
        assertEquals("Full · Classic GH", cleanTakeLabel("Full · Classic GH · Classic"))
        assertEquals("Chorus 1 · Rainfall", cleanTakeLabel("Chorus 1 · Rainfall · Rainfall"))
        assertEquals("Original", cleanTakeLabel("Original"))
    }

    @Test
    fun computeSectionStatsCountsNotesInsideHalfOpenRange() {
        val sec = PreviewSection(
            name = "Chorus 1",
            tick = 0L,
            ms = 1000L,
            endTick = 1000L,
            endMs = 3000L,
            startBar = 5,
            endBar = 8,
        )
        val notes = listOf(
            PreviewNote(999L, 0L, 1, 0),
            PreviewNote(1000L, 0L, 1, 0),
            PreviewNote(1500L, 0L, 2, 0),
            PreviewNote(2999L, 0L, 4, 0),
            PreviewNote(3000L, 0L, 8, 0),
        )
        val (count, nps) = computeSectionStats(sec, notes)
        assertEquals(3, count)
        assertEquals(1.5, nps, 0.001)
    }
}
