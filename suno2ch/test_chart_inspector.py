#!/usr/bin/env python3
"""Unit tests for chart_inspector.py and enhanced validate_chart.py metrics."""

from __future__ import annotations

import sys
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent
sys.path.insert(0, str(ROOT))

import chart_inspector as ci
import validate_chart as vc

SAMPLE_CHART = """[Song]
{
  Name = "Test Jam"
  Artist = "Unit Tester"
  Resolution = 192
  Offset = 0.5
}
[SyncTrack]
{
  0 = TS 4
  0 = B 120000
  768 = B 150000
}
[Events]
{
  0 = E "section intro"
  768 = E "section chorus_1"
  768 = E "phrase_start"
  768 = E "lyric Hel-"
  960 = E "lyric lo#"
  1152 = E "phrase_end"
}
[ExpertSingle]
{
  0 = N 0 192
  192 = N 1 0
  240 = N 2 0
  288 = N 2 0
  336 = N 3 0
  336 = N 6 0
  384 = N 0 0
  384 = N 2 0
  384 = N 5 0
  576 = N 7 0
  768 = S 2 384
  768 = E solo
  960 = N 4 0
  1152 = E soloend
}
[HardSingle]
{
  0 = N 0 0
  768 = S 2 192
}
[MediumSingle]
{
  0 = N 0 0
  768 = S 2 192
}
[EasySingle]
{
  0 = N 0 0
  768 = S 2 192
}
[ExpertDoubleBass]
{
  0 = N 0 0
  384 = N 1 0
  768 = S 2 192
}
[ExpertDrums]
{
  0 = N 0 0
  0 = N 2 0
  0 = N 66 0
  192 = N 32 0
  192 = N 3 0
  192 = N 67 0
  384 = N 4 0
  384 = N 68 0
  768 = S 2 192
}
"""

with tempfile.TemporaryDirectory() as td:
    chart_p = Path(td) / "notes.chart"
    chart_p.write_text(SAMPLE_CHART, encoding="utf-8")

    # 1. Parse chart for preview
    res = ci.parse_chart_for_preview(chart_p, duration_ms=10000)
    assert res["ok"] is True
    assert res["resolution"] == 192
    assert res["offset_ms"] == 500
    assert res["bpm_median"] == 150.0  # sorted [120, 150] -> index 1
    assert set(res["available_parts"]) == {"guitar", "bass", "drums"}

    # Verify Offset + tempo change timing:
    # At 120 BPM (500ms/beat), tick 0 = 500ms, tick 192 = 1000ms, tick 768 = 2500ms.
    # At 150 BPM (400ms/beat), tick 960 = 2500 + 400 = 2900ms.
    exp_notes = res["parts"]["guitar"]["expert"]["notes"]
    assert exp_notes[0][0] == 500 and exp_notes[0][1] == 500 and exp_notes[0][2] == 1  # G sustain
    assert exp_notes[1][0] == 1000 and (exp_notes[1][3] & ci.FLAG_HOPO) == 0  # strum
    assert exp_notes[2][0] == 1125 and (exp_notes[2][3] & ci.FLAG_HOPO) != 0  # natural HOPO (48 ticks)
    assert exp_notes[3][0] == 1250 and (exp_notes[3][3] & ci.FLAG_HOPO) == 0  # same fret -> strum
    assert exp_notes[4][0] == 1375 and (exp_notes[4][3] & ci.FLAG_TAP) != 0 and (exp_notes[4][3] & ci.FLAG_HOPO) == 0
    assert exp_notes[5][2] == ((1 << 0) | (1 << 2))  # G+Y chord
    assert exp_notes[6][2] == 1  # N 7 defensively remapped to Green (bit 0)
    assert exp_notes[7][0] == 2900 and (exp_notes[7][3] & ci.FLAG_STAR_POWER) != 0

    # Verify density sparkline bins
    dbins = res["parts"]["guitar"]["expert"]["density_bins"]
    assert len(dbins) == 80, f"Expected 80 density bins, got {len(dbins)}"
    assert all(0.0 <= b <= 1.0 for b in dbins), "Density bin out of [0,1] range"
    assert res["parts"]["guitar"]["expert"]["max_bin_nps"] > 0.0

    # Verify solo range
    solos = res["parts"]["guitar"]["expert"]["solos"]
    assert len(solos) == 1 and solos[0]["ms"] == 2500 and solos[0]["end_ms"] == 3300

    # Verify sections + bar numbers
    secs = res["sections"]
    assert len(secs) == 2
    assert secs[0]["name"].lower() == "intro" and secs[0]["start_bar"] == 1
    assert secs[1]["name"].lower() == "chorus 1" and secs[1]["ms"] == 2500 and secs[1]["start_bar"] == 2

    # Verify lyric phrases (talky '#' stripped)
    phrases = res["lyric_phrases"]
    assert len(phrases) == 1
    assert [w["text"] for w in phrases[0]["words"]] == ["Hel-", "lo"]

    # Verify Pro Drums bitmasks (kick, double-kick, cymbal flags)
    drums = res["parts"]["drums"]["expert"]["notes"]
    assert len(drums) == 3
    assert drums[0][2] == (1 | (1 << 2)) and (drums[0][3] & ci.FLAG_CYMBAL_YELLOW) != 0
    assert (drums[1][2] & ci.DRUM_DOUBLE_KICK_BIT) != 0 and (drums[1][3] & ci.FLAG_CYMBAL_BLUE) != 0
    assert (drums[2][3] & ci.FLAG_CYMBAL_GREEN) != 0

    # Verify bar snapping
    tl = ci.ChartTimeline.from_sections(vc.parse_chart(chart_p))
    s_tk, e_tk = tl.snap_ms_range_to_bars(2600, 3100, res["bars"])
    assert s_tk == 768 and e_tk == 1536, f"Unexpected snap: {(s_tk, e_tk)}"

    # 2. Verify validate_chart.py enhanced stats (skip ffprobe dependency by testing NPS & helper directly)
    tick_to_sec = vc._build_tick_to_sec(vc.parse_chart(chart_p))
    avg_nps, peak_nps = vc._compute_nps_metrics([0, 192, 240, 288, 336, 384, 576, 960], tick_to_sec)
    assert avg_nps > 2.0 and peak_nps >= 5.0, f"Unexpected NPS: {(avg_nps, peak_nps)}"

    # Verify validate_package picks up extra_parts (bass, drums, vocals) and invalid_chords
    (Path(td) / "song.ini").write_text(
        "[song]\nname = Test Jam\nartist = Unit Tester\ncharter = Suno2CH\nsong_length = 10000\n",
        encoding="utf-8",
    )
    (Path(td) / "song.ogg").write_bytes(b"fake")  # ffprobe fails gracefully; structure & extra_parts still validated
    val = vc.validate_package(Path(td))
    assert "avg_nps" in val["stats"]["difficulties"]["ExpertSingle"]
    assert "peak_nps" in val["stats"]["difficulties"]["ExpertSingle"]
    assert val["stats"]["difficulties"]["ExpertSingle"]["invalid_chords"] == 0
    assert set(val["stats"]["available_parts"]) == {"guitar", "bass", "drums", "vocals"}
    assert val["stats"]["extra_parts"]["drums"]["ExpertDrums"]["cymbals"] == 3
    assert val["stats"]["extra_parts"]["vocals"]["lyric_events"] == 2
    assert val["stats"]["extra_parts"]["vocals"]["phrases"] == 1
    assert "stem_delta_sec" in val["stats"]["audio"]

print("ALL CHART INSPECTOR TESTS PASSED")
