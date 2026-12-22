#!/usr/bin/env python3
"""Unit & FastAPI route tests for recording_splitter.py, /api/batch, and /api/session/*."""

from __future__ import annotations

import math
import os
import struct
import sys
import tempfile
import time
import wave
from pathlib import Path
from unittest import mock

from fastapi.testclient import TestClient

sys.path.insert(0, str(Path(__file__).resolve().parent))
import phone_server  # noqa: E402
import recording_splitter  # noqa: E402


def _write_multi_song_wav(path: Path) -> None:
    """Create a 70s 8kHz mono WAV with 3 distinct loud songs separated by 2.2s silence gaps."""
    sr = 8000
    parts: list[bytes] = []

    def tone(sec: float, freq: float, amp: int) -> bytes:
        n = int(sr * sec)
        return struct.pack(
            f"<{n}h",
            *[int(amp * math.sin(2.0 * math.pi * freq * i / sr)) for i in range(n)],
        )

    def silence(sec: float) -> bytes:
        return b"\x00\x00" * int(sr * sec)

    parts.append(tone(22.0, 220.0, 14000))  # Track 1: 0..22s
    parts.append(silence(2.2))              # Gap 1: 22..24.2s
    parts.append(tone(22.0, 330.0, 15000))  # Track 2: 24.2..46.2s
    parts.append(silence(2.2))              # Gap 2: 46.2..48.4s
    parts.append(tone(21.6, 440.0, 13000))  # Track 3: 48.4..70s

    with wave.open(str(path), "wb") as wf:
        wf.setnchannels(1)
        wf.setsampwidth(2)
        wf.setframerate(sr)
        wf.writeframes(b"".join(parts))


def test_compute_energy_and_cuts_detects_three_songs():
    with tempfile.TemporaryDirectory() as td:
        wav_p = Path(td) / "live_set.wav"
        _write_multi_song_wav(wav_p)
        with wave.open(str(wav_p), "rb") as wf:
            pcm = wf.readframes(wf.getnframes())
        dur_ms, bins, segs = recording_splitter._compute_energy_and_cuts(pcm, sample_rate=8000)
        assert 69_000 <= dur_ms <= 71_000, f"Unexpected dur_ms={dur_ms}"
        assert len(bins) == recording_splitter.DEFAULT_ENERGY_BINS
        assert len(segs) == 3, f"Expected 3 segments, got {len(segs)}: {segs}"
        assert segs[0]["start_ms"] == 0
        assert 22_000 <= segs[0]["end_ms"] <= 24_200
        assert 46_200 <= segs[1]["end_ms"] <= 48_400
        assert segs[2]["end_ms"] == dur_ms

        # Visual hints slightly off from silence gaps should snap cleanly into the silence gaps
        snapped = recording_splitter.snap_hints_to_audio_gaps(
            pcm,
            [
                {"start_ms": 0, "end_ms": 23_900, "title": "Grand Curtain Call", "artist": "Alphasine", "cover_index": 0},
                {"start_ms": 23_900, "end_ms": 47_900, "title": "Second Song", "artist": "Alphasine", "cover_index": 1},
                {"start_ms": 47_900, "end_ms": dur_ms, "title": "Third Song", "artist": "Alphasine", "cover_index": 2},
            ],
            duration_ms=dur_ms,
        )
        assert snapped[0]["title"] == "Grand Curtain Call"
        assert snapped[0]["artist"] == "Alphasine"
        assert snapped[0]["cover_index"] == 0
        assert 22_000 <= snapped[0]["end_ms"] <= 24_200
        assert 46_200 <= snapped[1]["end_ms"] <= 48_400


def test_analyze_slice_and_routes():
    with tempfile.TemporaryDirectory() as td:
        td_path = Path(td)
        wav_p = td_path / "concert_set.wav"
        _write_multi_song_wav(wav_p)
        songs_dir = td_path / "Songs"
        uploads_dir = td_path / "Uploads"
        sessions_dir = uploads_dir / "sessions"
        songs_dir.mkdir()
        uploads_dir.mkdir()

        old_vals = (
            phone_server.SONGS_DIR,
            phone_server.UPLOAD_CACHE_DIR,
            phone_server.SESSIONS_DIR,
            os.environ.get("CH_BRIDGE_TOKEN"),
        )
        phone_server.SONGS_DIR = songs_dir
        phone_server.UPLOAD_CACHE_DIR = uploads_dir
        phone_server.SESSIONS_DIR = sessions_dir
        os.environ.pop("CH_BRIDGE_TOKEN", None)

        def fake_chart_song(source, songs_root, title_override=None, artist_override=None, **kwargs):
            title = title_override or Path(str(source)).stem or "Mock Track"
            folder = f"{artist_override or 'Suno2CH'} - {title}"
            sdir = Path(songs_root) / folder
            sdir.mkdir(parents=True, exist_ok=True)
            (sdir / "song.ini").write_text(f"[song]\nname = {title}\n", encoding="utf-8")
            (sdir / "notes.chart").write_text("[Song]\n{\n  Resolution = 192\n}\n", encoding="utf-8")
            return {
                "folder_name": folder,
                "song_dir": str(sdir),
                "title": title,
                "artist": artist_override or "Suno2CH",
                "bpm": 120.0,
                "duration_sec": 22.0,
                "used_seed": 42,
                "available_parts": ["guitar"],
            }

        client = TestClient(phone_server.app)
        try:
            # 1. Analyze recording via POST /api/session/analyze
            with wav_p.open("rb") as f:
                r = client.post(
                    "/api/session/analyze",
                    files={"file": ("concert_set.wav", f, "audio/wav")},
                    data={"title": "Live Set"},
                )
            assert r.status_code == 200, r.text
            data = r.json()
            assert data["ok"] is True
            sid = data["session_id"]
            assert len(data["segments"]) == 3
            assert len(data["energy_bins"]) == recording_splitter.DEFAULT_ENERGY_BINS

            # 2. Stream seekable preview audio
            r_aud = client.get(f"/api/session/{sid}/audio")
            assert r_aud.status_code == 200
            assert len(r_aud.content) > 1000
            assert len(data.get("waveform_bins") or []) == recording_splitter.DEFAULT_ENERGY_BINS
            assert {"rms", "peak", "low", "mid", "high"}.issubset(data["waveform_bins"][0].keys())

            # 2b. Zoomed waveform slice via GET /api/session/{sid}/waveform
            r_wf = client.get(f"/api/session/{sid}/waveform?start_ms=10000&end_ms=30000&bins=120")
            assert r_wf.status_code == 200, r_wf.text
            wf_data = r_wf.json()
            assert len(wf_data["waveform_bins"]) == 120
            assert phone_server._parse_gen_options({"target": "lead_guitar"})["target"] == "lead_guitar"
            assert phone_server._parse_gen_options({"target": "invalid_xyz"})["target"] == "auto"

            # 3. Chart selected segments via POST /api/session/{sid}/chart-segments
            with (
                mock.patch.object(phone_server.suno2ch, "chart_song", side_effect=fake_chart_song),
                mock.patch.object(phone_server.validate_chart, "validate_package", return_value={"ok": True, "errors": [], "warnings": [], "stats": {"bpm_median": 120.0, "difficulties": {"ExpertSingle": {"note_events": 100, "avg_nps": 4.5, "open_notes": 0, "star_power_phrases": 4}}, "available_parts": ["guitar"]}}),
                mock.patch.object(phone_server, "sync_song", return_value={"desktop": "local", "msi": "skipped", "phone": "skipped"}),
            ):
                r_seg = client.post(
                    f"/api/session/{sid}/chart-segments",
                    json={
                        "segments": [
                            {"start_ms": data["segments"][0]["start_ms"], "end_ms": data["segments"][0]["end_ms"], "title": "Opener", "include": True},
                            {"start_ms": data["segments"][1]["start_ms"], "end_ms": data["segments"][1]["end_ms"], "title": "Middle", "include": False},
                            {"start_ms": data["segments"][2]["start_ms"], "end_ms": data["segments"][2]["end_ms"], "title": "Encore", "include": True},
                        ],
                        "artist": "Test Band",
                        "controls": {"recipe": "rainfall", "preset": "wild"},
                    },
                )
                assert r_seg.status_code == 200, r_seg.text
                jid = r_seg.json()["job_id"]
                assert r_seg.json()["count"] == 2

                for _ in range(40):
                    jr = client.get(f"/api/jobs/{jid}").json()
                    if jr["status"] in ("done", "error"):
                        break
                    time.sleep(0.1)
                assert jr["status"] == "done", jr
                assert jr["batch_total"] == 2
                assert len(jr["batch_items"]) == 2
                assert all(it["status"] == "done" for it in jr["batch_items"])

                # 4. Batch multi-file upload via POST /api/batch
                with wav_p.open("rb") as f1, wav_p.open("rb") as f2:
                    r_b = client.post(
                        "/api/batch",
                        files=[
                            ("files", ("song_one.wav", f1, "audio/wav")),
                            ("files", ("song_two.wav", f2, "audio/wav")),
                        ],
                        data={"artist": "Batch Artist"},
                    )
                assert r_b.status_code == 200, r_b.text
                bjid = r_b.json()["job_id"]
                for _ in range(40):
                    jb = client.get(f"/api/jobs/{bjid}").json()
                    if jb["status"] in ("done", "error"):
                        break
                    time.sleep(0.1)
                assert jb["status"] == "done", jb
                assert jb["batch_total"] == 2
        finally:
            phone_server.SONGS_DIR, phone_server.UPLOAD_CACHE_DIR, phone_server.SESSIONS_DIR, prev_tok = old_vals
            if prev_tok is not None:
                os.environ["CH_BRIDGE_TOKEN"] = prev_tok


test_compute_energy_and_cuts_detects_three_songs()
test_analyze_slice_and_routes()
print("ALL RECORDING SPLITTER & BATCH TESTS PASSED")
