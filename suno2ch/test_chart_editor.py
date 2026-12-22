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


def test_stamp_tap_rhythm():
    stamped = chart_editor.stamp_tap_rhythm(
        SAMPLE_CHART,
        "guitar",
        "expert",
        start_ms=0,
        end_ms=1800,
        tap_timestamps_ms=[0, 250, 500, 750, 1000],
        hopo_mode=True,
    )
    # 0, 250, 500, 750, 1000ms at 120 BPM = ticks 0, 96, 192, 288, 384
    assert "0 = N " in stamped
    assert "96 = N " in stamped
    assert "192 = N " in stamped
    assert "288 = N " in stamped
    assert "384 = N " in stamped
    assert "0 = N 5 0" not in stamped
    assert "96 = N 5 0" in stamped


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
test_nudge_section_timing()
test_stamp_tap_rhythm()
test_per_note_edit()
print("ALL CHART EDITOR TESTS PASSED")
