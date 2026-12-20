#!/usr/bin/env python3
"""Unit tests for takes_store.py non-destructive takes & A/B diffs."""

from __future__ import annotations

import sys
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent
sys.path.insert(0, str(ROOT))

import takes_store as ts

CHART_V1 = """[Song]
{
  Name = "Take Test"
  Resolution = 192
  Offset = 0
}
[SyncTrack]
{
  0 = TS 4
  0 = B 120000
}
[Events]
{
  0 = E "section verse_1"
}
[ExpertSingle]
{
  0 = N 0 0
  384 = N 1 0
  768 = S 2 384
  768 = N 2 0
}
"""

CHART_V2 = """[Song]
{
  Name = "Take Test"
  Resolution = 192
  Offset = 0
}
[SyncTrack]
{
  0 = TS 4
  0 = B 120000
}
[Events]
{
  0 = E "section verse_1"
}
[ExpertSingle]
{
  0 = N 0 0
  192 = N 1 0
  240 = N 2 0
  384 = N 0 0
  384 = N 2 0
  768 = S 2 384
  768 = N 3 0
  960 = N 4 0
}
"""

with tempfile.TemporaryDirectory() as td:
    song_dir = Path(td) / "Artist - Take Test"
    song_dir.mkdir()
    live_chart = song_dir / "notes.chart"
    live_chart.write_text(CHART_V1, encoding="utf-8")

    # 1. ensure_original_take snapshots live chart as take_001
    listing = ts.list_takes(song_dir)
    assert listing["active_take_id"] == "take_001"
    assert len(listing["takes"]) == 1
    assert listing["takes"][0]["label"] == "Original"
    assert listing["takes"][0]["is_active"] is True

    # 2. save_draft_take does NOT overwrite live notes.chart and computes diff_vs_active
    draft_src = Path(td) / "draft.chart"
    draft_src.write_text(CHART_V2, encoding="utf-8")
    t2 = ts.save_draft_take(
        song_dir,
        draft_src,
        label="Redo Verse 1 · Shred",
        kind="inpaint",
        part="guitar",
        difficulty="expert",
        region_bars=[1, 2],
        region_ms=[0, 3000],
        seed=42,
        recipe="shred",
    )
    assert t2["id"] == "take_002"
    assert t2["is_active"] is False
    assert t2["diff_vs_active"]["delta_notes"] == 3  # 6 notes vs 3 notes
    assert t2["diff_vs_active"]["delta_chords"] == 1
    assert t2["diff_vs_active"]["delta_hopos"] == 1
    # Live chart must remain untouched!
    assert live_chart.read_text(encoding="utf-8") == CHART_V1

    # 3. resolve_take_chart_path returns draft path vs live path
    assert ts.resolve_take_chart_path(song_dir, None) == live_chart
    assert ts.resolve_take_chart_path(song_dir, "take_002").name == "take_002.chart"

    # 4. Cannot delete active take
    blocked = False
    try:
        ts.delete_take(song_dir, "take_001")
    except ValueError:
        blocked = True
    assert blocked, "Expected ValueError when deleting active take"

    # 5. Apply take_002 -> live notes.chart updates, and undo back to take_001 works
    applied = ts.apply_take(song_dir, "take_002")
    assert applied["is_active"] is True
    assert live_chart.read_text(encoding="utf-8") == CHART_V2

    # Now take_001 can be restored (undo) and take_002 deleted
    ts.apply_take(song_dir, "take_001")
    assert live_chart.read_text(encoding="utf-8") == CHART_V1
    del_res = ts.delete_take(song_dir, "take_002")
    assert del_res["ok"] is True
    assert len(ts.list_takes(song_dir)["takes"]) == 1

    # 6. Pruning cap keeps MAX_TAKES while preserving take_001 & active
    for i in range(25):
        ts.save_draft_take(song_dir, draft_src, label=f"Draft {i}", kind="reroll")
    all_takes = ts.list_takes(song_dir)["takes"]
    assert len(all_takes) == ts.MAX_TAKES, f"Expected {ts.MAX_TAKES}, got {len(all_takes)}"
    assert any(t["id"] == "take_001" for t in all_takes)

    # 7. Concurrent 8-thread stress test (save/apply/list/delete)
    import threading
    errors = []

    def worker(idx: int) -> None:
        try:
            for j in range(10):
                t_new = ts.save_draft_take(song_dir, draft_src if (idx + j) % 2 == 0 else live_chart, label=f"T{idx}-{j}", kind="reroll")
                listing_now = ts.list_takes(song_dir)
                assert isinstance(listing_now["takes"], list) and listing_now["takes"]
                if j % 3 == 0:
                    ts.apply_take(song_dir, t_new["id"])
                elif j % 3 == 1:
                    try:
                        ts.delete_take(song_dir, t_new["id"])
                    except (ValueError, FileNotFoundError):
                        pass
        except Exception as exc:
            errors.append(exc)

    threads = [threading.Thread(target=worker, args=(i,)) for i in range(8)]
    for th in threads:
        th.start()
    for th in threads:
        th.join()
    assert errors == [], f"Concurrent take operations raised errors: {errors}"
    final_listing = ts.list_takes(song_dir)
    assert final_listing["active_take_id"]
    assert (song_dir / "notes.chart").is_file() and "[Song]" in (song_dir / "notes.chart").read_text(encoding="utf-8")
    assert not list((song_dir / ts.TAKES_DIRNAME).glob(".index_*.tmp.json"))
    assert not list(song_dir.glob(".tmp_*"))

# 8. Chart Year metadata regression (no ", 2026")
import suno2ch
assert suno2ch._clean_chart_year(", 2026") == "2026"
assert suno2ch._clean_chart_year("2026") == "2026"
assert suno2ch._clean_chart_year('", 2025"') == "2025"
with tempfile.TemporaryDirectory() as td:
    meta = suno2ch.SongMeta(title="Year Test", artist="Artist", album="Album", year=", 2026")
    out_chart = Path(td) / "notes.chart"
    tm = suno2ch.TempoMap(
        bpm_median=120.0,
        events=[(0, 120000)],
        anchor_ticks=suno2ch.np.array([0]),
        anchor_secs=suno2ch.np.array([0.0]),
    )
    empty_tracks = {k: ([], [], {}) for k in ("EasySingle", "MediumSingle", "HardSingle", "ExpertSingle")}
    suno2ch.write_notes_chart(out_chart, meta, tm, [(0, "intro")], empty_tracks)
    txt = out_chart.read_text(encoding="utf-8")
    assert 'Year = "2026"' in txt and 'Year = ", ' not in txt, f"Malformed Year in chart: {txt[:300]}"
    out_chart.write_text(txt.replace('Year = "2026"', 'Year = ", 2026"'), encoding="utf-8")
    suno2ch._rewrite_chart_song_header(out_chart, meta, has_guitar_ogg=False)
    rewritten = out_chart.read_text(encoding="utf-8")
    assert 'Year = "2026"' in rewritten and 'Year = ", ' not in rewritten

print("ALL TAKES STORE TESTS PASSED")
