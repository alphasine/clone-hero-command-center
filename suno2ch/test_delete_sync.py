#!/usr/bin/env python3
"""Unit tests for cross-device delete sync in suno2ch/phone_server.py."""

from __future__ import annotations

import asyncio
import sys
import tempfile
import urllib.error
from pathlib import Path
from types import SimpleNamespace
from unittest import mock

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))

import phone_server as ps  # noqa: E402
from fastapi import HTTPException  # noqa: E402


def _make_song(songs_dir: Path, name: str) -> Path:
    d = songs_dir / name
    d.mkdir(parents=True, exist_ok=True)
    (d / "notes.chart").write_text("[Song]\n{\n}\n", encoding="utf-8")
    (d / "song.ini").write_text("[song]\nname = Test\n", encoding="utf-8")
    return d


def test_local_delete_and_peer_propagation() -> None:
    with tempfile.TemporaryDirectory() as td:
        songs_dir = Path(td)
        song_dir = _make_song(songs_dir, "Artist - Song One")
        calls = []

        def fake_http_json(url, data=None, method="GET", ctype=None, timeout=120.0):
            calls.append((url, method))
            return {"ok": True, "deleted": "Artist - Song One", "sync": {"msi": "deleted", "phone": "ok"}}

        with (
            mock.patch.object(ps, "SONGS_DIR", songs_dir),
            mock.patch.object(ps, "_role", return_value="desktop"),
            mock.patch.object(ps, "_peer_role", return_value="msi"),
            mock.patch.object(ps, "_peer_base", return_value="http://peer.invalid:18770/suno"),
            mock.patch.object(ps, "_http_json", side_effect=fake_http_json),
            mock.patch.object(ps, "_delete_phone_song", return_value="offline: should not run") as m_phone,
        ):
            res = ps.delete_song_everywhere("Artist - Song One", propagate=True, delete_phone=True)
            assert not song_dir.exists()
            assert res["desktop"] == "deleted"
            assert res["msi"] == "deleted"
            assert res["phone"] == "ok"
            assert len(calls) == 1
            url, method = calls[0]
            assert method == "DELETE"
            assert "propagate=0" in url and "delete_phone=1" in url
            assert "Artist%20-%20Song%20One" in url
            m_phone.assert_not_called()


def test_idempotent_absent_when_propagate_zero() -> None:
    with tempfile.TemporaryDirectory() as td:
        songs_dir = Path(td)
        with (
            mock.patch.object(ps, "SONGS_DIR", songs_dir),
            mock.patch.object(ps, "_role", return_value="desktop"),
            mock.patch.object(ps, "_peer_role", return_value="msi"),
            mock.patch.object(ps, "_peer_base", return_value=""),
            mock.patch.object(ps, "_delete_phone_song", return_value="ok"),
        ):
            out = asyncio.run(ps.api_delete_song("Missing Song", propagate=0, delete_phone=1))
            assert out["ok"] is True
            assert out["sync"]["desktop"] == "already_absent"
            assert out["sync"]["phone"] == "ok"


def test_peer_404_treated_as_already_absent() -> None:
    with tempfile.TemporaryDirectory() as td:
        songs_dir = Path(td)
        _make_song(songs_dir, "Only Local")
        err = urllib.error.HTTPError("http://peer.invalid", 404, "Not Found", {}, None)
        with (
            mock.patch.object(ps, "SONGS_DIR", songs_dir),
            mock.patch.object(ps, "_role", return_value="desktop"),
            mock.patch.object(ps, "_peer_role", return_value="msi"),
            mock.patch.object(ps, "_peer_base", return_value="http://peer.invalid:18770/suno"),
            mock.patch.object(ps, "_http_json", side_effect=err),
            mock.patch.object(ps, "_delete_phone_song", return_value="ok"),
        ):
            res = ps.delete_song_everywhere("Only Local", propagate=True, delete_phone=True)
            assert res["desktop"] == "deleted"
            assert res["msi"] == "already_absent"
            assert res["phone"] == "ok"


def test_path_traversal_rejected() -> None:
    with tempfile.TemporaryDirectory() as td:
        songs_dir = Path(td)
        with mock.patch.object(ps, "SONGS_DIR", songs_dir):
            for bad in ("../evil", "a/b", "a\\b", "..", "."):
                try:
                    ps.delete_song_everywhere(bad)
                    raise AssertionError(f"Expected 400 for {bad}")
                except HTTPException as exc:
                    assert exc.status_code == 400
                p_res = ps._delete_phone_song(bad)
                assert p_res.startswith("error:")


def test_delete_phone_song_adb_mock() -> None:
    with tempfile.TemporaryDirectory() as td:
        songs_dir = Path(td)
        seen = []

        def fake_adb_run(adb, args, timeout=120.0):
            seen.append(args)
            return SimpleNamespace(returncode=0, stdout="", stderr="")

        with (
            mock.patch.object(ps, "SONGS_DIR", songs_dir),
            mock.patch.object(ps, "_find_adb", return_value=Path("adb.exe")),
            mock.patch.object(ps, "_adb_phone_serial", return_value="TESTSERIAL"),
            mock.patch.object(ps, "_adb_run", side_effect=fake_adb_run),
        ):
            res = ps._delete_phone_song("My Song")
            assert res == "ok"
            assert len(seen) == 1
            assert seen[0][:4] == ["-s", "TESTSERIAL", "shell", seen[0][3]]
            assert seen[0][3].startswith("rm -rf ")
            assert "Suno Originals/My Song" in seen[0][3]


def main() -> None:
    test_local_delete_and_peer_propagation()
    test_idempotent_absent_when_propagate_zero()
    test_peer_404_treated_as_already_absent()
    test_path_traversal_rejected()
    test_delete_phone_song_adb_mock()
    print("ALL DELETE SYNC TESTS PASSED")


if __name__ == "__main__":
    main()
