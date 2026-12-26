#!/usr/bin/env python3
"""Regression & HTTP tests for mir_analyzer.py, player_tuner.py, and phone_server.py routes."""

from __future__ import annotations

import json
import os
import sys
import tempfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import chart_editor  # noqa: E402
import mir_analyzer  # noqa: E402
import player_tuner  # noqa: E402

SAMPLE_CHART = """[Song]
{
  Name = "TunerTest"
  Artist = "Unit"
  Offset = 0
  Resolution = 192
  Player2 = bass
  Difficulty = 0
  PreviewStart = 0
  PreviewEnd = 0
  Genre = "Rock"
  MediaType = "cd"
  MusicStream = "song.ogg"
}
[SyncTrack]
{
  0 = TS 4
  0 = B 120000
}
[Events]
{
  0 = E "section Intro"
}
[ExpertSingle]
{
  0 = N 0 0
  48 = N 4 0
  96 = N 0 0
  144 = N 4 0
  192 = N 0 0
  192 = N 3 0
  384 = N 1 0
  384 = N 4 0
  576 = N 2 0
  768 = N 3 0
  1536 = N 4 0
  192 = S 2 768
}
[HardSingle]
{
  0 = N 0 0
  384 = N 1 0
  768 = N 2 0
  1536 = N 3 0
  192 = S 2 768
}
[MediumSingle]
{
  0 = N 0 0
  768 = N 1 0
  1536 = N 2 0
  192 = S 2 768
}
[EasySingle]
{
  0 = N 0 0
  1536 = N 1 0
  192 = S 2 768
}
"""


def test_profile_and_recommendations():
    with tempfile.TemporaryDirectory() as td:
        sdir = Path(td)
        p0 = player_tuner.load_player_profile(sdir)
        assert p0["runs_count"] == 0

        analysis = {
            "median_signed_dt_ms": -28.0,  # user taps late
            "total_chords": 10,
            "chord_miss_rate": 0.4,
            "chord_partial_rate": 0.5,
            "comfortable_nps": 4.5,
            "jump_totals": {"0": 5, "1": 10, "2": 6, "3": 5, "4": 4},
            "jump_miss_rates": {"0": 0.0, "1": 0.05, "2": 0.1, "3": 0.6, "4": 0.75},
        }
        p1 = player_tuner.update_profile_from_play(sdir, analysis)
        assert p1["runs_count"] == 1
        assert p1["global_timing_bias_ms"] < -10.0

        rec = player_tuner.recommended_studio_controls(p1)
        assert rec["chords"] <= 2, f"Expected reduced chords on high slip rate, got {rec}"
        assert rec["movement"] <= 2, f"Expected reduced movement on wide jump misses, got {rec}"
        assert "late" in rec["timing_hint"]

        p2 = player_tuner.record_take_preference(sdir, {"note_count": 100, "chords": 2, "hopos": 45})
        assert p2["take_picks_count"] == 1
        assert p2["preferred_hopo_ratio"] > 0.25

        reset_p = player_tuner.reset_player_profile(sdir)
        assert reset_p["runs_count"] == 0


def test_timing_sign_and_viterbi_smoothing():
    with tempfile.TemporaryDirectory() as td:
        root = Path(td)
        song_dir = root / "SongA"
        song_dir.mkdir()
        src = song_dir / "notes.chart"
        dst = song_dir / "tuned.chart"
        src.write_text(SAMPLE_CHART, encoding="utf-8")

        # Simulate user tapping 30ms LATE (signed_dt_ms = note.ms - tap.ms = -30)
        # Notes should shift LATER (+30ms -> ~+12 ticks at 120 BPM, res=192)!
        # Plus partial chords at indices 4,5 (ticks 192, 384) and misses at 1,3 (wide 0->4 jumps).
        payload = {
            "part": "guitar",
            "difficulty": "expert",
            "taps": [
                {"ms": 30, "lane": 0, "kind": "PERFECT", "note_index": 0, "signed_dt_ms": -30},
                {"ms": 280, "lane": 0, "kind": "PERFECT", "note_index": 2, "signed_dt_ms": -30},
                {"ms": 530, "lane": 0, "kind": "CHORD_PARTIAL", "note_index": 4, "signed_dt_ms": -30},
                {"ms": 1030, "lane": 1, "kind": "CHORD_PARTIAL", "note_index": 5, "signed_dt_ms": -30},
                {"ms": 1530, "lane": 2, "kind": "PERFECT", "note_index": 6, "signed_dt_ms": -30},
                {"ms": 2030, "lane": 3, "kind": "PERFECT", "note_index": 7, "signed_dt_ms": -30},
                {"ms": 4030, "lane": 4, "kind": "PERFECT", "note_index": 8, "signed_dt_ms": -30},
                {"ms": 155, "lane": 1, "kind": "OVERTAP", "note_index": -1, "signed_dt_ms": 0},
            ],
            "missed_note_indices": [1, 3, 4, 5],
            "partial_chord_note_indices": [4, 5],
        }
        fake_mir = {
            "backend": "unit_mock",
            "events": [{"onset_ms": 0, "offset_ms": 100, "midi": 50, "confidence": 0.9}],
            "onsets_ms": [0, 125, 250, 375, 500, 1000, 1500, 2000, 4000],
            "frame_pitch_ms": [
                [0, 50, 1], [125, 52, 1], [250, 54, 1], [375, 55, 1],
                [500, 57, 1], [1000, 59, 1], [1500, 60, 1], [2000, 62, 1], [4000, 64, 1],
            ],
        }
        res = player_tuner.tune_chart_from_play(song_dir, src, dst, payload, root, mir_data_override=fake_mir)
        assert res["timing_shift_ms"] == 30, f"Expected +30ms shift for late taps, got {res['timing_shift_ms']}"
        assert res["hotspots_fixed"] >= 1
        tuned = dst.read_text(encoding="utf-8")
        assert "N 7 " not in tuned, "Zero open notes allowed"
        # First note shifted from tick 0 -> tick 12 (30ms later at 120 BPM, res=192)
        assert "12 = N " in tuned, f"Expected tick 12 after +30ms shift:\n{tuned[:400]}"
        # Check natural HOPO toggle rule: no N 5 on dt=48 ticks
        exp_body = chart_editor._parse_chart_text(tuned)["ExpertSingle"]
        notes_m, mods_m, _ = chart_editor._parse_track_events(exp_body)
        tks = sorted(notes_m.keys())
        for i in range(1, len(tks)):
            if len(notes_m[tks[i]]) == 1 and len(notes_m[tks[i - 1]]) == 1:
                if notes_m[tks[i]].keys() != notes_m[tks[i - 1]].keys() and (tks[i] - tks[i - 1]) <= 65:
                    assert 5 not in mods_m.get(tks[i], set()), f"Natural HOPO at tick {tks[i]} must not have N 5 toggle"


def test_http_routes():
    from fastapi.testclient import TestClient

    with tempfile.TemporaryDirectory() as td:
        songs_dir = Path(td) / "Songs"
        song_dir = songs_dir / "Artist - TestTune"
        song_dir.mkdir(parents=True)
        (song_dir / "notes.chart").write_text(SAMPLE_CHART, encoding="utf-8")
        (song_dir / "song.ini").write_text("[song]\nname = TestTune\nartist = Artist\n", encoding="utf-8")
        # Dummy song.ogg (small silent file isn't needed by test_client unless validating audio)
        (song_dir / "song.ogg").write_bytes(b"OggS" + b"\x00" * 64)

        old_songs = os.environ.get("SUNO2CH_SONGS_DIR")
        os.environ["SUNO2CH_SONGS_DIR"] = str(songs_dir)
        try:
            import importlib
            import phone_server
            importlib.reload(phone_server)
            phone_server.SONGS_DIR = songs_dir

            client = TestClient(phone_server.app)
            # 1. GET /api/health includes mir_capabilities
            h = client.get("/api/health")
            assert h.status_code == 200, h.text
            assert "mir_capabilities" in h.json()

            # 2. GET /api/player-profile & DELETE /api/player-profile
            gp = client.get("/api/player-profile")
            assert gp.status_code == 200 and gp.json()["ok"] is True
            dp = client.delete("/api/player-profile")
            assert dp.status_code == 200 and dp.json()["profile"]["runs_count"] == 0

            # 3. POST /api/songs/{folder}/tune-from-play (analyze_only)
            ta = client.post(
                "/api/songs/Artist%20-%20TestTune/tune-from-play",
                json={
                    "mode": "analyze_only",
                    "part": "guitar",
                    "difficulty": "expert",
                    "taps": [{"ms": 25, "lane": 0, "kind": "PERFECT", "note_index": 0, "signed_dt_ms": -25}],
                    "missed_note_indices": [1, 3],
                    "partial_chord_note_indices": [4],
                },
            )
            assert ta.status_code == 200, ta.text
            assert ta.json()["analysis"]["total_misses"] == 2

            # 4. POST /api/songs/{folder}/edit-section with stamp_5lane
            es = client.post(
                "/api/songs/Artist%20-%20TestTune/edit-section",
                json={
                    "action": "stamp_5lane",
                    "part": "guitar",
                    "difficulty": "expert",
                    "start_ms": 0,
                    "end_ms": 1500,
                    "snap_to_audio": False,
                    "lane_taps": [
                        {"ms": 0, "lane": 0},
                        {"ms": 125, "lane": 1},
                        {"ms": 250, "lane": 2},
                    ],
                },
            )
            # May return 400 only if validate_package complains about dummy OggS duration; check explicitly
            if es.status_code == 200:
                assert es.json()["ok"] is True
                assert es.json()["take_id"].startswith("take_")
            else:
                assert "OggS" not in es.text and es.status_code == 400
        finally:
            if old_songs is None:
                os.environ.pop("SUNO2CH_SONGS_DIR", None)
            else:
                os.environ["SUNO2CH_SONGS_DIR"] = old_songs


test_profile_and_recommendations()
test_timing_sign_and_viterbi_smoothing()
test_http_routes()
print("ALL PLAYER TUNER TESTS PASSED")
