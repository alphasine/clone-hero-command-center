#!/usr/bin/env python3
"""Regression tests for Suno2CH phone_server.py security, upload limits, ZIP safety, and job truthfulness."""

from __future__ import annotations

import io
import json
import os
import sys
import tempfile
import time
import zipfile
from pathlib import Path
from unittest import mock

from fastapi.testclient import TestClient

ROOT = Path(__file__).resolve().parent
sys.path.insert(0, str(ROOT))

import phone_server as ps
import suno2ch


def _valid_chart(name: str = "Test Song") -> str:
    return f"""[Song]
{{
  Name = "{name}"
  Resolution = 192
  Offset = 0
}}
[SyncTrack]
{{
  0 = TS 4
  0 = B 120000
}}
[Events]
{{
  0 = E "section intro"
}}
[EasySingle]
{{
  0 = N 0 0
  384 = N 1 0
}}
[MediumSingle]
{{
  0 = N 0 0
  384 = N 1 0
}}
[HardSingle]
{{
  0 = N 0 0
  384 = N 1 0
}}
[ExpertSingle]
{{
  0 = N 0 0
  384 = N 1 0
}}
"""


def _invalid_chart_open_note() -> str:
    return _valid_chart("Bad Song").replace("384 = N 1 0\n}\n", "384 = N 7 0\n}\n", 1)


def _zip_bytes(entries: list[tuple[str, bytes]]) -> bytes:
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w", zipfile.ZIP_DEFLATED) as z:
        for name, data in entries:
            z.writestr(name, data)
    return buf.getvalue()


def test_bind_host_defaults_loopback() -> None:
    old_host = os.environ.pop("SUNO2CH_HOST", None)
    old_lan = os.environ.pop("SUNO2CH_ALLOW_LAN", None)
    try:
        assert ps.get_bind_host() == "127.0.0.1"
        os.environ["SUNO2CH_ALLOW_LAN"] = "1"
        assert ps.get_bind_host() == "0.0.0.0"
        os.environ["SUNO2CH_HOST"] = "127.0.0.1"
        assert ps.get_bind_host() == "127.0.0.1"
    finally:
        if old_host is not None:
            os.environ["SUNO2CH_HOST"] = old_host
        else:
            os.environ.pop("SUNO2CH_HOST", None)
        if old_lan is not None:
            os.environ["SUNO2CH_ALLOW_LAN"] = old_lan
        else:
            os.environ.pop("SUNO2CH_ALLOW_LAN", None)


def test_auth_cors_limits_and_zip_safety() -> None:
    token = "unit-test-suno-token"
    with tempfile.TemporaryDirectory() as td:
        songs_dir = Path(td) / "Suno Originals"
        songs_dir.mkdir(parents=True)
        # Hidden staging folder must never be listed in /api/songs
        staging = songs_dir / ".staging_leftover"
        staging.mkdir()
        (staging / "song.ini").write_text("[song]\nname = Hidden\n", encoding="utf-8")
        (staging / "notes.chart").write_text(_valid_chart("Hidden"), encoding="utf-8")

        old_songs = ps.SONGS_DIR
        old_max = ps.MAX_UPLOAD_BYTES
        old_tok = os.environ.get("CH_BRIDGE_TOKEN")
        ps.SONGS_DIR = songs_dir
        os.environ["CH_BRIDGE_TOKEN"] = token
        try:
            client = TestClient(ps.app)
            auth = {"Authorization": f"Bearer {token}"}

            # Direct 18771 auth enforcement & no wildcard CORS
            r_unauth = client.get("/api/songs")
            assert r_unauth.status_code == 401
            assert r_unauth.headers.get("access-control-allow-origin") != "*"

            r_health = client.get("/api/health", headers=auth)
            assert r_health.status_code == 200
            assert r_health.json()["version"] == "2.8.0"
            assert r_health.headers.get("access-control-allow-origin") != "*"

            # Hidden .staging_* folder omitted from /api/songs
            r_songs = client.get("/api/songs", headers=auth)
            assert r_songs.status_code == 200
            assert r_songs.json()["songs"] == []

            # Streaming 413 on oversized /api/songs/import & /api/chart
            ps.MAX_UPLOAD_BYTES = 4096
            r_big_zip = client.post(
                "/api/songs/import",
                content=b"Z" * 5000,
                headers={**auth, "Content-Type": "application/zip"},
            )
            assert r_big_zip.status_code == 413, f"Expected 413 on import, got {r_big_zip.status_code}"

            r_big_chart = client.post(
                "/api/chart",
                files={"file": ("track.mp3", b"M" * 5000, "audio/mpeg")},
                headers=auth,
            )
            assert r_big_chart.status_code == 413, f"Expected 413 on /api/chart, got {r_big_chart.status_code}"

            # Streaming 413 on non-upload JSON route before FastAPI parses JSON
            old_small = ps.MAX_SMALL_BODY_BYTES
            ps.MAX_SMALL_BODY_BYTES = 256
            try:
                def _chunked_json():
                    for _ in range(8):
                        yield b"{" * 128

                r_big_json = client.post(
                    "/api/models/install",
                    content=_chunked_json(),
                    headers={**auth, "Content-Type": "application/json"},
                )
                assert r_big_json.status_code == 413, f"Expected 413 on oversized JSON, got {r_big_json.status_code}"
            finally:
                ps.MAX_SMALL_BODY_BYTES = old_small

            # Video upload (.mp4) & MIME-inferred extension are accepted by /api/chart
            with mock.patch.object(ps, "_run_chart_job") as m_job:
                r_mp4 = client.post(
                    "/api/chart",
                    files={"file": ("guitar_solo.mp4", b"\x00\x00\x00\x18ftypmp42", "video/mp4")},
                    headers=auth,
                )
                assert r_mp4.status_code == 200, f"Expected 200 on .mp4 upload, got {r_mp4.status_code}: {r_mp4.text}"
                assert m_job.called
                saved_src = Path(m_job.call_args.args[1])
                assert saved_src.suffix == ".mp4"
                saved_src.unlink(missing_ok=True)

                r_bad_ext = client.post(
                    "/api/chart",
                    files={"file": ("malware.exe", b"MZ", "application/octet-stream")},
                    headers=auth,
                )
                assert r_bad_ext.status_code == 400

            # ZIP traversal, missing notes.chart, and decompression bomb rejected
            ps.MAX_UPLOAD_BYTES = 120 * 1024 * 1024
            trav = _zip_bytes([("../evil/notes.chart", b"[Song]\n{\n}\n")])
            assert client.post("/api/songs/import", content=trav, headers=auth).status_code == 400

            no_chart = _zip_bytes([("Artist - Track/song.ini", b"[song]\nname = X\n")])
            assert client.post("/api/songs/import", content=no_chart, headers=auth).status_code == 400

            old_unzipped = ps.MAX_UNZIPPED_BYTES
            ps.MAX_UNZIPPED_BYTES = 512
            try:
                bomb = _zip_bytes([("Artist - Bomb/notes.chart", b"A" * 2048)])
                r_bomb = client.post("/api/songs/import", content=bomb, headers=auth)
                assert r_bomb.status_code == 413, f"Expected 413 on bomb zip, got {r_bomb.status_code}"
            finally:
                ps.MAX_UNZIPPED_BYTES = old_unzipped
        finally:
            ps.SONGS_DIR = old_songs
            ps.MAX_UPLOAD_BYTES = old_max
            if old_tok is not None:
                os.environ["CH_BRIDGE_TOKEN"] = old_tok
            else:
                os.environ.pop("CH_BRIDGE_TOKEN", None)


def test_invalid_chart_and_partial_sync_jobs() -> None:
    with tempfile.TemporaryDirectory() as td:
        songs_dir = Path(td) / "Suno Originals"
        songs_dir.mkdir(parents=True)
        old_songs = ps.SONGS_DIR
        old_tok = os.environ.pop("CH_BRIDGE_TOKEN", None)
        ps.SONGS_DIR = songs_dir
        try:
            # 1. Invalid chart job fails without calling sync_song or creating .staging_* leftovers
            def fake_bad_chart(source, out_root, **kwargs):
                d = Path(out_root) / "Artist - Invalid"
                d.mkdir(parents=True, exist_ok=True)
                (d / "song.ini").write_text("[song]\nname = Invalid\nartist = Artist\nsong_length = 10000\n", encoding="utf-8")
                (d / "notes.chart").write_text(_invalid_chart_open_note(), encoding="utf-8")
                (d / "song.ogg").write_bytes(b"OggSfake")
                return {"folder_name": d.name, "song_dir": str(d), "title": "Invalid", "bpm": 120}

            sync_calls = []
            with mock.patch.object(suno2ch, "chart_song", side_effect=fake_bad_chart):
                with mock.patch.object(ps, "sync_song", side_effect=lambda f: sync_calls.append(f) or {}):
                    jid = ps._create_job("bad")
                    ps._run_chart_job(jid, "https://suno.com/song/bad", None, None, None, None, "auto")
                    job = ps._jobs[jid]
                    assert job["status"] == "error", f"Expected error status for invalid chart, got {job}"
                    assert sync_calls == [], "Invalid chart must never be synced"
                    assert not list(songs_dir.glob(".staging_*"))

            # 2. Valid chart with offline sync targets reports sync_state='partial', partial=True
            def fake_good_chart(source, out_root, **kwargs):
                d = Path(out_root) / "Artist - Valid"
                d.mkdir(parents=True, exist_ok=True)
                (d / "song.ini").write_text("[song]\nname = Valid\nartist = Artist\nsong_length = 10000\n", encoding="utf-8")
                (d / "notes.chart").write_text(_valid_chart("Valid"), encoding="utf-8")
                (d / "song.ogg").write_bytes(b"OggSfake")
                return {"folder_name": d.name, "song_dir": str(d), "title": "Valid", "bpm": 120}

            fake_val_ok = {"ok": True, "errors": [], "warnings": [], "stats": {}}
            with mock.patch.object(suno2ch, "chart_song", side_effect=fake_good_chart):
                with mock.patch.object(ps.validate_chart, "validate_package", return_value=fake_val_ok):
                    with mock.patch.object(
                        ps,
                        "sync_song",
                        return_value={"desktop": "local", "msi": "offline: timeout", "phone": "offline: no adb", "from": "desktop"},
                    ):
                        jid2 = ps._create_job("good-partial")
                        ps._run_chart_job(jid2, "https://suno.com/song/good", None, None, None, None, "auto")
                        job2 = ps._jobs[jid2]
                        assert job2["status"] == "done"
                        assert job2["sync_state"] == "partial"
                        assert job2["partial"] is True
                        assert "Synced to all devices" not in job2["message"]
        finally:
            ps.SONGS_DIR = old_songs
            if old_tok is not None:
                os.environ["CH_BRIDGE_TOKEN"] = old_tok


def test_video_audio_extraction_with_ffmpeg() -> None:
    import shutil
    import subprocess
    if not shutil.which("ffmpeg"):
        return
    with tempfile.TemporaryDirectory() as td:
        mp4 = Path(td) / "sample_video.mp4"
        wav = Path(td) / "extracted.wav"
        thumb = Path(td) / "thumb.jpg"
        cmd = [
            "ffmpeg", "-y", "-v", "error",
            "-f", "lavfi", "-i", "color=c=blue:s=64x64:d=0.4",
            "-f", "lavfi", "-i", "sine=frequency=440:duration=0.4",
            "-c:v", "mpeg4", "-c:a", "aac", "-shortest",
            str(mp4),
        ]
        subprocess.run(cmd, check=True)
        out_wav = suno2ch.decode_to_wav_44k_stereo(mp4, wav)
        assert out_wav.is_file() and out_wav.stat().st_size > 1000
        out_thumb = suno2ch.extract_video_thumbnail(mp4, thumb)
        assert out_thumb is not None and out_thumb.is_file() and out_thumb.stat().st_size > 100


if __name__ == "__main__":
    test_bind_host_defaults_loopback()
    test_auth_cors_limits_and_zip_safety()
    test_invalid_chart_and_partial_sync_jobs()
    test_video_audio_extraction_with_ffmpeg()
    print("ALL SUNO2CH SECURITY AND JOB TESTS PASSED")
