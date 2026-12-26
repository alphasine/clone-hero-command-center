#!/usr/bin/env python3
"""Unit tests for suno2ch/chart_editor.py (quick transforms, Tap-to-Guide, per-note edits)."""

from __future__ import annotations

import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import chart_editor  # noqa: E402

SAMPLE_CHART = """[Song]
{
  Name = "Test"
  Resolution = 192
  Offset = 0
}
[SyncTrack]
{
  0 = B 120000
}
[Events]
{
  0 = E "section Intro"
}
[ExpertSingle]
{
  0 = N 0 0
  0 = N 1 0
  192 = N 1 0
  384 = N 1 0
  576 = N 2 0
  768 = N 3 0
  1536 = N 4 0
}
"""


def test_flatten_and_hopo_run():
    flat = chart_editor.flatten_chords_to_singles(SAMPLE_CHART, "guitar", "expert", 0, 2000)
    assert "0 = N 0 0" not in flat
    assert "0 = N 1 0" in flat

    hopo = chart_editor.convert_section_to_hopo(flat, "guitar", "expert", 0, 2000, cascade=True)
    # Note 1 at tick 0 must remain a strum (no N 5 0)
    assert "0 = N 5 0" not in hopo
    # Repeated fret 1 at tick 192 cascades forward to fret 2 and becomes Forced HOPO
    assert "192 = N 2 0" in hopo
    assert "192 = N 5 0" in hopo


def test_nudge_section_timing():
    nudged = chart_editor.nudge_section_timing(SAMPLE_CHART, "guitar", "expert", 400, 1200, delta_ms=125)
    # At 120 BPM & res=192, 125ms = 48 ticks: tick 192 (500ms) -> tick 240
    assert "240 = N 1 0" in nudged
    # Tick 0 (0ms) outside window stays unchanged
    assert "0 = N 0 0" in nudged


def test_hopo_toggle_natural_vs_forced():
    # At 120 BPM & res=192: dt=48 ticks (125ms) is a natural HOPO (<=65) -> must NOT emit N 5.
    # dt=96 ticks (250ms) is >65 -> MUST emit N 5 to force HOPO.
    chart = """[Song]
{
  Name = "HopoTest"
  Resolution = 192
  Offset = 0
}
[SyncTrack]
{
  0 = B 120000
}
[Events]
{
  0 = E "section Verse"
}
[ExpertSingle]
{
  0 = N 0 0
  48 = N 1 0
  96 = N 2 0
  192 = N 3 0
}
"""
    hopo = chart_editor.convert_section_to_hopo(chart, "guitar", "expert", 0, 1000, cascade=True)
    assert "0 = N 5 0" not in [ln.strip() for ln in hopo.splitlines()], "Note 1 anchor must stay strum"
    assert "48 = N 5 0" not in [ln.strip() for ln in hopo.splitlines()], "Natural HOPO (dt=48) must NOT get N 5 toggle"
    assert "96 = N 5 0" not in [ln.strip() for ln in hopo.splitlines()], "Natural HOPO (dt=48) must NOT get N 5 toggle"
    assert "192 = N 5 0" in [ln.strip() for ln in hopo.splitlines()], "Slower note (dt=96) SHOULD get N 5 force HOPO"


def test_stamp_tap_rhythm():
    stamped = chart_editor.stamp_tap_rhythm(
        SAMPLE_CHART,
        "guitar",
        "expert",
        start_ms=0,
        end_ms=1800,
        tap_timestamps_ms=[0, 125, 375, 625],
        hopo_mode=True,
    )
    # 0, 125, 375, 625ms at 120 BPM = ticks 0, 48, 144, 240
    lines = [ln.strip() for ln in stamped.splitlines()]
    assert any(ln.startswith("0 = N ") for ln in lines)
    assert any(ln.startswith("48 = N ") for ln in lines)
    assert any(ln.startswith("144 = N ") for ln in lines)
    assert any(ln.startswith("240 = N ") for ln in lines)
    assert "0 = N 5 0" not in lines
    assert "48 = N 5 0" not in lines, "Natural HOPO (dt=48) must NOT get N 5 toggle"
    assert "144 = N 5 0" in lines, "dt=96 note SHOULD get N 5 force HOPO"


def test_stamp_5lane_chords_and_onset_snap():
    # Two taps within 35ms form a chord; invalid (0,4) is clamped; onset snap pulls 540ms -> 500ms (tick 192).
    stamped = chart_editor.stamp_5lane_taps(
        SAMPLE_CHART,
        "guitar",
        "expert",
        start_ms=0,
        end_ms=1800,
        lane_taps=[
            {"ms": 0, "lane": 0},
            {"ms": 20, "lane": 4},   # chord (0,4) -> clamped to allowed chord
            {"ms": 540, "lane": 2},  # snapped to onset 500ms (tick 192)
            {"ms": 625, "lane": 3},  # tick 240, dt=48 -> natural HOPO (no N 5)
            {"ms": 875, "lane": 4},  # tick 336, dt=96 -> forced HOPO (N 5)
        ],
        hopo_mode=True,
        audio_onsets_ms=[0, 500, 625, 875],
    )
    assert "N 7 " not in stamped, "Zero open notes allowed"
    # Check tick 0 does NOT have both 0 and 4 (unplayable stretch)
    assert not ("0 = N 0 0" in stamped and "0 = N 4 0" in stamped), "Unplayable (0,4) chord survived"
    assert "192 = N 2 0" in stamped, "Onset snap failed to pull 540ms -> 500ms (tick 192)"
    assert "240 = N 3 0" in stamped
    assert "240 = N 5 0" not in stamped, "dt=48 natural HOPO must not get N 5"
    assert "336 = N 4 0" in stamped
    assert "336 = N 5 0" in stamped, "dt=96 note should get N 5"


def test_per_note_edit():
    moved = chart_editor.edit_note_at_ms(SAMPLE_CHART, "guitar", "expert", note_ms=500, action="move_fret", fret=3)
    assert "192 = N 3 0" in moved
    toggled = chart_editor.edit_note_at_ms(moved, "guitar", "expert", note_ms=500, action="toggle_hopo")
    assert "192 = N 5 0" in toggled
    deleted = chart_editor.edit_note_at_ms(toggled, "guitar", "expert", note_ms=500, action="delete")
    assert "192 = N 3 0" not in deleted
    added = chart_editor.edit_note_at_ms(deleted, "guitar", "expert", note_ms=500, action="add", fret=4)
    assert "192 = N 4 0" in added


test_flatten_and_hopo_run()
test_hopo_toggle_natural_vs_forced()
test_nudge_section_timing()
test_stamp_tap_rhythm()
test_stamp_5lane_chords_and_onset_snap()
test_per_note_edit()
print("ALL CHART EDITOR TESTS PASSED")
