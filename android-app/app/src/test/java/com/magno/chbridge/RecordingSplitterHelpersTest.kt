package com.magno.chbridge

import org.junit.Assert.assertEquals
import org.junit.Test

class RecordingSplitterHelpersTest {

    @Test
    fun splitSegmentsAtMsSplitsMiddleTrack() {
        val segs = listOf(
            RecordingSegment(0L, 30_000L, "Track 1"),
            RecordingSegment(30_000L, 90_000L, "Track 2"),
        )
        val res = splitSegmentsAtMs(segs, 60_000L, 90_000L)
        assertEquals(3, res.size)
        assertEquals(30_000L, res[1].startMs)
        assertEquals(60_000L, res[1].endMs)
        assertEquals(60_000L, res[2].startMs)
        assertEquals(90_000L, res[2].endMs)
    }

    @Test
    fun splitIgnoresCutTooCloseToBoundary() {
        val segs = listOf(RecordingSegment(0L, 20_000L, "Track 1"))
        val res = splitSegmentsAtMs(segs, 1_500L, 20_000L)
        assertEquals(1, res.size)
    }

    @Test
    fun moveSegmentBoundaryClampsSafely() {
        val segs = listOf(
            RecordingSegment(0L, 30_000L, "Track 1"),
            RecordingSegment(30_000L, 60_000L, "Track 2"),
        )
        val moved = moveSegmentBoundary(segs, 0, 59_000L)
        assertEquals(60_000L - MIN_SPLIT_GAP_MS, moved[0].endMs)
        assertEquals(60_000L - MIN_SPLIT_GAP_MS, moved[1].startMs)
    }

    @Test
    fun mergeSegmentsAtBoundaryCombinesTwoTracks() {
        val segs = listOf(
            RecordingSegment(0L, 25_000L, "Track 1"),
            RecordingSegment(25_000L, 55_000L, "Track 2"),
            RecordingSegment(55_000L, 80_000L, "Track 3"),
        )
        val merged = mergeSegmentsAtBoundary(segs, 0)
        assertEquals(2, merged.size)
        assertEquals(0L, merged[0].startMs)
        assertEquals(55_000L, merged[0].endMs)
        assertEquals("Track 1", merged[0].title)
    }

    @Test
    fun parseAndFormatPreciseTimesWork() {
        assertEquals("3:18.5", fmtRecordingTimePrecise(198_500L))
        assertEquals(198_500L, parseRecordingTimeMs("3:18.5"))
        assertEquals(198_000L, parseRecordingTimeMs("3:18"))
        assertEquals(45_500L, parseRecordingTimeMs("45.5"))
        assertEquals(null, parseRecordingTimeMs("bad"))
    }

    @Test
    fun setSegmentStartAndEndUpdateAdjacentBoundary() {
        val segs = listOf(
            RecordingSegment(0L, 30_000L, "Track 1"),
            RecordingSegment(30_000L, 60_000L, "Track 2"),
        )
        val nudged = setSegmentEndMs(segs, 0, 30_500L, 60_000L)
        assertEquals(30_500L, nudged[0].endMs)
        assertEquals(30_500L, nudged[1].startMs)
        val nudgedStart = setSegmentStartMs(nudged, 1, 29_500L)
        assertEquals(29_500L, nudgedStart[0].endMs)
        assertEquals(29_500L, nudgedStart[1].startMs)
    }

    @Test
    fun parseSunoPlayerOcrExtractsTitleArtistAndTimes() {
        val boxes = listOf(
            OcrLineBox("Grand Curtain Call (Polychor...", top = 20, bottom = 54, left = 30, right = 680),
            OcrLineBox("Alphasine", top = 66, bottom = 92, left = 30, right = 210),
            OcrLineBox("Spin", top = 120, bottom = 148, left = 240, right = 330),
            OcrLineBox("Create again", top = 120, bottom = 148, left = 420, right = 640),
            OcrLineBox("00:42", top = 185, bottom = 205, left = 25, right = 95),
            OcrLineBox("02:33", top = 185, bottom = 205, left = 610, right = 680),
        )
        val parsed = parseSunoPlayerOcr(boxes, stripHeight = 250)
        assertEquals("Grand Curtain Call", parsed.title)
        assertEquals("Alphasine", parsed.artist)
        assertEquals(42_000L, parsed.elapsedMs)
        assertEquals(153_000L, parsed.totalMs)

        // Merged timer line ("00:42   02:33") must also parse both timestamps
        val mergedBoxes = listOf(
            OcrLineBox("Crown of Harmonics", top = 20, bottom = 54, left = 30, right = 500),
            OcrLineBox("Alphasine", top = 66, bottom = 92, left = 30, right = 210),
            OcrLineBox("00:42   02:33", top = 185, bottom = 205, left = 25, right = 680),
        )
        val parsedMerged = parseSunoPlayerOcr(mergedBoxes, stripHeight = 250)
        assertEquals("Crown of Harmonics", parsedMerged.title)
        assertEquals(42_000L, parsedMerged.elapsedMs)
        assertEquals(153_000L, parsedMerged.totalMs)
    }

    @Test
    fun finalizeTrackHintsKeepsSunoPairsSeparateAndNumbersVersions() {
        val probes = listOf(
            // Suno Pair Version 1 probed twice (same take, same startMs ~0) -> should merge
            TrackProbeHit(VideoTrackHint(0L, 225_000L, "Grand Curtain Call", "Alphasine"), probeMs = 6_000L, hasTimer = true, totalMs = 225_000L),
            TrackProbeHit(VideoTrackHint(1_000L, 226_000L, "Grand Curtain Call", "Alphasine"), probeMs = 90_000L, hasTimer = true, totalMs = 225_000L),
            // Suno Pair Version 2 (exact same title & cover, but clock reset so startMs = 226_000L) -> MUST stay separate!
            TrackProbeHit(VideoTrackHint(226_000L, 456_000L, "Grand Curtain Call", "Alphasine"), probeMs = 231_000L, hasTimer = true, totalMs = 230_000L),
            // Early-skipped song: next track started at 400_000L before v2's 456_000L finished
            TrackProbeHit(VideoTrackHint(400_000L, 610_000L, "Crown of Harmonics", "Alphasine"), probeMs = 460_000L, hasTimer = true, totalMs = 210_000L),
        )
        val out = finalizeTrackHints(probes, durationMs = 610_000L)
        assertEquals(3, out.size)
        assertEquals("Grand Curtain Call (v1)", out[0].title)
        assertEquals(0L, out[0].startMs)
        assertEquals(226_000L, out[0].endMs)
        assertEquals("Grand Curtain Call (v2)", out[1].title)
        assertEquals(226_000L, out[1].startMs)
        assertEquals(400_000L, out[1].endMs)
        assertEquals("Crown of Harmonics", out[2].title)
        assertEquals(400_000L, out[2].startMs)
        assertEquals(610_000L, out[2].endMs)
    }
}
