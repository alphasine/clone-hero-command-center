import io
import json
import os
import sys
import tempfile
import threading
import urllib.error
import urllib.request
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent
sys.path.insert(0, str(ROOT))
import ch_bridge_server as srv
import qr_svg
import setup_pc_clonehero as setup_mod

SAMPLE_INI = """[audio]
whammy_sfx = 1

[offsets]
video = 0
audio = -7

[video]
framerate = 60
"""

# --- 1. Existing settings.ini calibration offset tests ---
parsed = srv.parse_settings_ini_offsets(SAMPLE_INI)
assert parsed == {"audio_offset": -7, "video_offset": 0}, f"Unexpected parse: {parsed}"

updated = srv.update_settings_ini_offsets(SAMPLE_INI, audio_offset=35, video_offset=45)
assert "[audio]\nwhammy_sfx = 1" in updated
assert "[video]\nframerate = 60" in updated
assert srv.parse_settings_ini_offsets(updated) == {"audio_offset": 35, "video_offset": 45}

# Test negative values and CRLF preservation
crlf_ini = SAMPLE_INI.replace("\n", "\r\n")
updated_crlf = srv.update_settings_ini_offsets(crlf_ini, audio_offset=-12, video_offset=15)
assert "\r\n" in updated_crlf
assert srv.parse_settings_ini_offsets(updated_crlf) == {"audio_offset": -12, "video_offset": 15}

# Test missing [offsets] section
no_sec = "[audio]\nwhammy_sfx = 1\n"
added = srv.update_settings_ini_offsets(no_sec, audio_offset=10, video_offset=20)
assert srv.parse_settings_ini_offsets(added) == {"audio_offset": 10, "video_offset": 20}

# --- 2. LAN IP & Tailscale IP helper tests ---
assert srv._is_valid_lan_ipv4("192.168.1.50") is True
assert srv._is_valid_lan_ipv4("10.0.0.12") is True
assert srv._is_valid_lan_ipv4("127.0.0.1") is False
assert srv._is_valid_lan_ipv4("169.254.10.20") is False
assert srv._is_valid_lan_ipv4("not-an-ip") is False

assert srv._is_tailscale_ipv4("100.64.0.1") is True
assert srv._is_tailscale_ipv4("100.127.255.254") is True
assert srv._is_tailscale_ipv4("192.168.1.10") is False

old_lan_env = os.environ.get("CH_BRIDGE_LAN_IP")
try:
    os.environ["CH_BRIDGE_LAN_IP"] = "192.168.50.77"
    assert srv.detect_lan_ip() == "192.168.50.77"
    os.environ.pop("CH_BRIDGE_LAN_IP", None)
    detected = srv.detect_lan_ip()
    assert isinstance(detected, str) and len(detected.split(".")) == 4
    assert not detected.startswith("169.254.")
finally:
    if old_lan_env is not None:
        os.environ["CH_BRIDGE_LAN_IP"] = old_lan_env
    else:
        os.environ.pop("CH_BRIDGE_LAN_IP", None)

# --- 3. Pure-Python offline QR SVG generator tests ---
svg_out = qr_svg.qr_to_svg("http://192.168.1.50:18770/pair?from=qr")
assert svg_out.startswith("<svg ") and svg_out.endswith("</svg>")
assert "<rect " in svg_out

# --- 4. Live HTTP endpoint tests (/api/pair-info, /pair, /download/app.apk) ---
server = srv.ReusableThreadingHTTPServer(("127.0.0.1", 0), srv.BridgeHandler)
port = server.server_address[1]
t = threading.Thread(target=server.serve_forever, daemon=True)
t.start()

old_apk_env = os.environ.get("CH_BRIDGE_APK_PATH")
try:
    base = f"http://127.0.0.1:{port}"

    # 4a. APK missing -> apk_available=False and /download/app.apk returns 404
    os.environ["CH_BRIDGE_APK_PATH"] = "/nonexistent/CloneHeroCommandCenter.apk"
    with urllib.request.urlopen(f"{base}/api/pair-info", timeout=5) as resp:
        assert resp.status == 200
        info = json.loads(resp.read().decode("utf-8"))
        assert info["ok"] is True
        assert info["port"] == port
        assert info["version"] == "2.7.0"
        assert info["apk_available"] is False
        assert info["pair_url"].endswith(f":{port}/pair?from=qr")
        assert info["deep_link"].startswith("chbridge://pair?host=")
        assert f"&port={port}&name=" in info["deep_link"]

    try:
        urllib.request.urlopen(f"{base}/download/app.apk", timeout=5)
        raise AssertionError("Expected 404 when APK is missing")
    except urllib.error.HTTPError as e:
        assert e.code == 404

    # 4b. APK present -> apk_available=True, /download/app.apk serves exact bytes & headers
    fake_apk_bytes = b"PK\x03\x04fake-apk-payload-for-unit-test"
    with tempfile.TemporaryDirectory() as tmpdir:
        apk_file = Path(tmpdir) / "CloneHeroCommandCenter.apk"
        apk_file.write_bytes(fake_apk_bytes)
        os.environ["CH_BRIDGE_APK_PATH"] = str(apk_file)

        with urllib.request.urlopen(f"{base}/api/pair-info", timeout=5) as resp:
            info2 = json.loads(resp.read().decode("utf-8"))
            assert info2["apk_available"] is True

        with urllib.request.urlopen(f"{base}/download/app.apk", timeout=5) as resp:
            assert resp.status == 200
            assert resp.headers.get("Content-Type") == "application/vnd.android.package-archive"
            disp = resp.headers.get("Content-Disposition") or ""
            assert 'filename="CloneHeroCommandCenter.apk"' in disp
            assert resp.read() == fake_apk_bytes

        # 4c. /pair renders dark-mode offline HTML with inline SVG QR, APK link, and deep link
        with urllib.request.urlopen(f"{base}/pair?from=qr", timeout=5) as resp:
            assert resp.status == 200
            ctype = resp.headers.get("Content-Type") or ""
            assert "text/html" in ctype
            body = resp.read().decode("utf-8")
            assert "<svg " in body
            assert "/download/app.apk" in body
            assert "chbridge://pair?host=" in body
            assert "Install Android App" in body
            assert "Connect App to This PC" in body
            # Zero external CDN scripts
            assert "https://" not in body and "http://cdn" not in body
finally:
    server.shutdown()
    server.server_close()
    if old_apk_env is not None:
        os.environ["CH_BRIDGE_APK_PATH"] = old_apk_env
    else:
        os.environ.pop("CH_BRIDGE_APK_PATH", None)

# --- 5. _safe_rel_path guardrails ---
assert srv._safe_rel_path("LocalLow/scoredata.bin") == "LocalLow/scoredata.bin"
assert srv._safe_rel_path("Documents/profiles.ini") == "Documents/profiles.ini"
assert srv._safe_rel_path("Documents/Setlists/favs.setlist") == "Documents/Setlists/favs.setlist"
assert srv._safe_rel_path("Documents/settings.ini") is None
assert srv._safe_rel_path("Documents/TouchControllerLayouts/default.json") is None
assert srv._safe_rel_path("../etc/passwd") is None
assert srv._safe_rel_path("Documents/Setlists/../settings.ini") is None
assert srv._safe_rel_path("Documents/Other/evil.exe") is None

# Test safe_extract_zip blocks zip-slip
with tempfile.TemporaryDirectory() as td:
    zbuf = io.BytesIO()
    with zipfile.ZipFile(zbuf, "w") as zf:
        zf.writestr("../escape.txt", "boom")
    zbuf.seek(0)
    blocked = False
    try:
        with zipfile.ZipFile(zbuf, "r") as zf:
            setup_mod.safe_extract_zip(zf, Path(td) / "dest")
    except RuntimeError:
        blocked = True
    assert blocked, "safe_extract_zip did not reject zip-slip path"

# Test prefix-collision containment helper logic matches phone_server fix
with tempfile.TemporaryDirectory() as td:
    base = Path(td) / "Suno Originals"
    evil = Path(td) / "Suno Originals_evil"
    base.mkdir()
    evil.mkdir()
    good = base / "My Song"
    good.mkdir()

    def is_within(target: Path, root: Path) -> bool:
        try:
            target.resolve().relative_to(root.resolve())
            return True
        except ValueError:
            return False

    assert is_within(good, base)
    assert not is_within(evil, base)

# Test atomic state roundtrip
with tempfile.TemporaryDirectory() as td:
    old_state = srv.STATE_FILE
    try:
        srv.STATE_FILE = Path(td) / "daemon_state.json"
        srv.save_state({"phone": "192.0.2.10:5555"})
        assert srv.load_state()["phone"] == "192.0.2.10:5555"
    finally:
        srv.STATE_FILE = old_state

# --- 6. Seekable Range audio proxy & mid-stream abort tests ---
from http.server import BaseHTTPRequestHandler

_AUDIO_BYTES = b"OggS" + (b"0123456789ABCDEF" * 64)

class _RangeUpstreamHandler(BaseHTTPRequestHandler):
    def log_message(self, format, *args):
        return

    def do_GET(self):
        rng = self.headers.get("Range")
        if rng and rng.startswith("bytes="):
            s_part, e_part = rng[6:].split("-", 1)
            start = int(s_part or 0)
            end = int(e_part) if e_part else len(_AUDIO_BYTES) - 1
            end = min(end, len(_AUDIO_BYTES) - 1)
            chunk = _AUDIO_BYTES[start:end + 1]
            self.send_response(206)
            self.send_header("Content-Type", "audio/ogg")
            self.send_header("Accept-Ranges", "bytes")
            self.send_header("Content-Range", f"bytes {start}-{end}/{len(_AUDIO_BYTES)}")
            self.send_header("Content-Length", str(len(chunk)))
            self.end_headers()
            self.wfile.write(chunk)
        else:
            self.send_response(200)
            self.send_header("Content-Type", "audio/ogg")
            self.send_header("Accept-Ranges", "bytes")
            self.send_header("Content-Length", str(len(_AUDIO_BYTES)))
            self.end_headers()
            self.wfile.write(_AUDIO_BYTES)

up_srv = srv.ReusableThreadingHTTPServer(("127.0.0.1", 0), _RangeUpstreamHandler)
px_srv = srv.ReusableThreadingHTTPServer(("127.0.0.1", 0), srv.BridgeHandler)
old_upstream = srv.SUNO2CH_UPSTREAM
srv.SUNO2CH_UPSTREAM = ("127.0.0.1", up_srv.server_address[1])
threading.Thread(target=up_srv.serve_forever, daemon=True).start()
threading.Thread(target=px_srv.serve_forever, daemon=True).start()
try:
    req = urllib.request.Request(
        f"http://127.0.0.1:{px_srv.server_address[1]}/suno/api/songs/test/audio",
        headers={"Range": "bytes=0-15"},
    )
    with urllib.request.urlopen(req, timeout=5) as resp:
        assert resp.status == 206, f"Expected 206, got {resp.status}"
        assert resp.headers.get("Accept-Ranges") == "bytes"
        assert resp.headers.get("Content-Range") == f"bytes 0-15/{len(_AUDIO_BYTES)}"
        assert resp.read() == _AUDIO_BYTES[:16]

    # Simulate client disconnect mid-stream after headers are sent -> must NOT emit 502 JSON
    sent_json = []
    class _BrokenWrite:
        def write(self, data):
            raise BrokenPipeError("client seeked away")
    class _FakeHandler:
        def __init__(self):
            self.path = "/suno/api/songs/test/audio"
            self.headers = {}
            self.rfile = io.BytesIO()
            self.wfile = _BrokenWrite()
        def send_response(self, code):
            pass
        def send_header(self, k, v):
            pass
        def end_headers(self):
            pass
        def _send_json(self, code, payload):
            sent_json.append((code, payload))

    srv.proxy_suno(_FakeHandler(), "GET")
    assert sent_json == [], f"Unexpected 502 JSON after headers sent: {sent_json}"
finally:
    srv.SUNO2CH_UPSTREAM = old_upstream
    px_srv.shutdown()
    px_srv.server_close()
    up_srv.shutdown()
    up_srv.server_close()

def test_all_songs_smart_sync() -> None:
    import tempfile
    from pathlib import Path
    with tempfile.TemporaryDirectory() as td:
        root = Path(td)
        old_root = srv.SONGS_DIR
        try:
            srv.SONGS_DIR = root
            s1 = root / "Suno Originals" / "Artist - Song A"
            s1.mkdir(parents=True)
            (s1 / "notes.chart").write_text("[Song]\n{\n}\n", encoding="utf-8")
            (s1 / "song.ini").write_text("[song]\nname = A\n", encoding="utf-8")
            takes = s1 / ".takes"
            takes.mkdir()
            (takes / "take_001.chart").write_text("hidden", encoding="utf-8")

            s2 = root / "Guitar Hero III DLC" / "Track B"
            s2.mkdir(parents=True)
            (s2 / "notes.mid").write_bytes(b"MThd")

            found = srv._list_all_songs(root)
            assert set(found.keys()) == {
                "Suno Originals/Artist - Song A",
                "Guitar Hero III DLC/Track B",
            }, f"Unexpected songs: {found}"

            assert srv._safe_song_rel_path("../outside") is None
            assert srv._safe_song_rel_path("Suno Originals/.takes") is None

            zbytes = srv._zip_song_folder("Suno Originals/Artist - Song A")
            assert zbytes is not None
            import io, zipfile
            with zipfile.ZipFile(io.BytesIO(zbytes)) as z:
                names = z.namelist()
                assert "notes.chart" in names and "song.ini" in names
                assert not any(".takes" in n for n in names)

            res = srv._extract_song_folder_zip("Restored/Song A", zbytes)
            assert res["ok"] is True
            assert (root / "Restored" / "Song A" / "notes.chart").is_file()
        finally:
            srv.SONGS_DIR = old_root


def test_merge_profiles_ini() -> None:
    local = (
        "[profile0]\nplayer_name = Momy\nnote_speed = 8\n\n"
        "[profile1]\nplayer_name = Daddy :)\nnote_speed = 7\n"
    )
    incoming = (
        "[profile0]\nplayer_name = AA\nnote_speed = 7\n\n"
        "[profile1]\nplayer_name = Daddy :)\nnote_speed = 9\n"
    )
    merged = srv.merge_profiles_ini(local, incoming)
    assert "player_name = Momy" in merged
    assert "player_name = Daddy :)" in merged
    assert "player_name = AA" in merged
    assert "note_speed = 9" in merged  # updated Daddy :) from incoming
    assert "[profile0]" in merged and "[profile1]" in merged and "[profile2]" in merged


def test_routes_auth_and_sync_regressions() -> None:
    import time
    from http.server import BaseHTTPRequestHandler
    from unittest import mock

    # 1. merge_profiles_ini(prefer_incoming=False) preserves newer local settings
    local_ini = "[profile0]\nplayer_name = Alice\nnote_speed = 9\n"
    incoming_ini = "[profile0]\nplayer_name = Alice\nnote_speed = 6\n\n[profile1]\nplayer_name = Bob\nnote_speed = 7\n"
    merged_keep = srv.merge_profiles_ini(local_ini, incoming_ini, prefer_incoming=False)
    assert "note_speed = 9" in merged_keep
    assert "player_name = Bob" in merged_keep

    # 2. push_docs_to_phone returns (False, msg) when adb push fails
    from types import SimpleNamespace
    with tempfile.TemporaryDirectory() as td:
        docs_dir = Path(td) / "Docs"
        docs_dir.mkdir()
        (docs_dir / "profiles.ini").write_text("[profile0]\nplayer_name = Alice\n", encoding="utf-8")

        def fake_hidden(args, timeout=15.0):
            if "push" in args:
                return SimpleNamespace(returncode=1, stdout="", stderr="permission denied")
            return SimpleNamespace(returncode=0, stdout="", stderr="")

        with (
            mock.patch.object(srv, "get_pc_ch_docs", return_value=docs_dir),
            mock.patch.object(srv, "_find_adb_exe", return_value=Path("adb.exe")),
            mock.patch.object(srv, "adb_is_connected", return_value=True),
            mock.patch.object(srv, "_run_hidden", side_effect=fake_hidden),
        ):
            ok_push, _ = srv.push_docs_to_phone("127.0.0.1:5555")
            assert ok_push is False

    # 3. HTTP route regressions, body order, auth, CORS, opaque pairing ticket & single-use exchange
    token = "test-secret-token-for-regression-only"
    with tempfile.TemporaryDirectory() as td:
        bridge_dir = Path(td) / "Bridge"
        root = Path(td) / "Songs"
        backups = Path(td) / "Backups"
        docs = Path(td) / "Docs"
        locallow = Path(td) / "LocalLow"
        bridge_dir.mkdir()
        root.mkdir()
        backups.mkdir()
        docs.mkdir()
        locallow.mkdir()
        song_a = root / "Suno Originals" / "Artist - Alpha"
        song_a.mkdir(parents=True)
        (song_a / "notes.chart").write_text("[Song]\n{\n  Name = \"Alpha\"\n}\n", encoding="utf-8")
        (song_a / "song.ini").write_text("[song]\nname = Alpha\n", encoding="utf-8")

        old_vals = (
            srv.BRIDGE_DIR,
            srv.STATE_FILE,
            srv.SONGS_DIR,
            srv.SYNC_BACKUPS_DIR,
            srv.SUNO2CH_UPSTREAM,
            os.environ.get("CH_BRIDGE_TOKEN"),
        )
        seen_upstream_auth = []

        class _AuthEchoUpstream(BaseHTTPRequestHandler):
            def log_message(self, format, *args):
                return
            def do_GET(self):
                seen_upstream_auth.append(self.headers.get("Authorization"))
                body = b'{"ok":true}'
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Access-Control-Allow-Origin", "*")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

        up_srv = srv.ReusableThreadingHTTPServer(("127.0.0.1", 0), _AuthEchoUpstream)
        http_srv = srv.ReusableThreadingHTTPServer(("127.0.0.1", 0), srv.BridgeHandler)
        threading.Thread(target=up_srv.serve_forever, daemon=True).start()
        threading.Thread(target=http_srv.serve_forever, daemon=True).start()
        base = f"http://127.0.0.1:{http_srv.server_address[1]}"

        srv.BRIDGE_DIR = bridge_dir
        srv.STATE_FILE = bridge_dir / "daemon_state.json"
        srv.SONGS_DIR = root
        srv.SYNC_BACKUPS_DIR = backups
        srv.SUNO2CH_UPSTREAM = ("127.0.0.1", up_srv.server_address[1])
        os.environ["CH_BRIDGE_TOKEN"] = token
        srv.invalidate_song_cache()

        def req_status(path, method="GET", headers=None, data=None):
            r = urllib.request.Request(f"{base}{path}", data=data, method=method, headers=headers or {})
            try:
                with urllib.request.urlopen(r, timeout=5) as resp:
                    return resp.status, dict(resp.headers), resp.read()
            except urllib.error.HTTPError as e:
                return e.code, dict(e.headers), e.read()

        auth_h = {"Authorization": f"Bearer {token}"}
        try:
            with (
                mock.patch.object(srv, "get_pc_ch_docs", return_value=docs),
                mock.patch.object(srv, "get_pc_ch_local", return_value=locallow),
            ):
                # 3a. Unauthorized calls rejected across GET, HEAD, POST, proxy
                for path, meth in [
                    ("/status", "GET"),
                    ("/api/pair-info", "GET"),
                    ("/sync/manifest", "GET"),
                    ("/sync/songs-manifest", "GET"),
                    ("/sync/songs-manifest", "HEAD"),
                    ("/sync/songs-diff", "POST"),
                    ("/sync/song-delete", "POST"),
                    ("/suno/api/health", "GET"),
                ]:
                    st, hdrs, _ = req_status(path, method=meth, data=(b"{}" if meth == "POST" else None))
                    assert st == 401, f"Expected 401 on {meth} {path}, got {st}"
                    assert hdrs.get("Access-Control-Allow-Origin") != "*", "Wildcard CORS must not be emitted"

                # 3b. Proxy injects Authorization header upstream and strips wildcard CORS
                st, hdrs, _ = req_status("/suno/api/health", headers=auth_h)
                assert st == 200
                assert seen_upstream_auth and seen_upstream_auth[-1] == f"Bearer {token}"
                assert hdrs.get("Access-Control-Allow-Origin") != "*"

                # 3c. /pair is accessible on loopback without exposing raw token; ticket exchange is single-use
                st, _, raw_html = req_status("/pair?from=qr")
                assert st == 200
                html_txt = raw_html.decode("utf-8")
                assert token not in html_txt, "Raw bridge token must NEVER appear in /pair HTML"
                import re
                m = re.search(r"ticket=([A-Za-z0-9_-]+)", html_txt)
                assert m, "Expected opaque ticket in /pair deep link"
                ticket = m.group(1)
                ex_body = json.dumps({"ticket": ticket}).encode("utf-8")
                st, _, raw_ex = req_status("/api/pair-exchange", method="POST", data=ex_body, headers={"Content-Type": "application/json"})
                assert st == 200
                assert json.loads(raw_ex.decode("utf-8"))["token"] == token
                st2, _, _ = req_status("/api/pair-exchange", method="POST", data=ex_body, headers={"Content-Type": "application/json"})
                assert st2 == 401, "Pair ticket must be single-use"

                # 3d. Duplicated GET ADB handlers now return 405
                for path in ("/adb/auto-connect", "/adb/pair"):
                    st, _, _ = req_status(path, method="GET", headers=auth_h)
                    assert st == 405, f"Expected 405 on GET {path}, got {st}"

                # 3e. Malformed JSON returns 400
                st, _, _ = req_status("/sync/songs-diff", method="POST", data=b"{not-json", headers={**auth_h, "Content-Type": "application/json"})
                assert st == 400, f"Expected 400 on malformed JSON, got {st}"

                # 3f. Oversized /sync/song-import and /sync/apply-bundle return 413
                old_max_zip = srv.MAX_SONG_ZIP_BYTES
                old_max_bundle = srv.MAX_BUNDLE_BYTES
                srv.MAX_SONG_ZIP_BYTES = 128
                srv.MAX_BUNDLE_BYTES = 128
                try:
                    st, _, _ = req_status("/sync/song-import?path=Suno%20Originals/Big", method="POST", data=b"X" * 512, headers={**auth_h, "Content-Type": "application/zip"})
                    assert st == 413, f"Expected 413 on oversized song-import, got {st}"
                    st, _, _ = req_status("/sync/apply-bundle", method="POST", data=b"X" * 512, headers={**auth_h, "Content-Type": "application/zip"})
                    assert st == 413, f"Expected 413 on oversized apply-bundle, got {st}"
                finally:
                    srv.MAX_SONG_ZIP_BYTES = old_max_zip
                    srv.MAX_BUNDLE_BYTES = old_max_bundle

                # 3g. Real HTTP POST /sync/songs-diff no longer throws UnboundLocalError and reports offline phone truthfully
                with mock.patch.object(srv, "_list_phone_songs", return_value=None):
                    diff_req = json.dumps({"peer_url": "", "push_phone": True, "phone": "192.0.2.5:5555"}).encode("utf-8")
                    st, _, raw = req_status("/sync/songs-diff", method="POST", data=diff_req, headers={**auth_h, "Content-Type": "application/json"})
                    assert st == 200, f"Expected 200 on POST /sync/songs-diff, got {st}: {raw!r}"
                    jid = json.loads(raw.decode("utf-8"))["job_id"]
                    final = None
                    for _ in range(40):
                        st_j, _, raw_j = req_status(f"/sync/songs-job/{jid}", headers=auth_h)
                        assert st_j == 200
                        jj = json.loads(raw_j.decode("utf-8"))
                        if jj.get("status") in ("done", "error"):
                            final = jj
                            break
                        time.sleep(0.05)
                    assert final is not None and final["status"] == "done"
                    assert final["ok"] is False and final["partial"] is True
                    assert final["phone_status"] == "offline"

                # 3h. Score conflict preservation: older rejected, divergent same-second preserved as conflict copy
                score_path = locallow / "scoredata.bin"
                score_path.write_bytes(b"NEW_SCORE_DATA")
                new_mtime = time.time()
                os.utime(score_path, (new_mtime, new_mtime))
                older_buf = io.BytesIO()
                with zipfile.ZipFile(older_buf, "w") as z:
                    z.writestr("LocalLow/scoredata.bin", b"OLD_SCORE_DATA")
                    z.writestr("_chcc_bundle_meta.json", json.dumps({"files": {"LocalLow/scoredata.bin": {"mtime": new_mtime - 60.0, "sha256": "aaa"}}}))
                srv.apply_sync_bundle_bytes(older_buf.getvalue())
                assert score_path.read_bytes() == b"NEW_SCORE_DATA", "Older scoredata.bin must not overwrite newer"
                older_conflicts = list(locallow.glob("scoredata.conflict_*.bin"))
                assert older_conflicts and any(c.read_bytes() == b"OLD_SCORE_DATA" for c in older_conflicts), "Unseen older scoredata.bin must be preserved"

                div_buf = io.BytesIO()
                with zipfile.ZipFile(div_buf, "w") as z:
                    z.writestr("LocalLow/scoredata.bin", b"OTHER_NEW_SCORE")
                    z.writestr("_chcc_bundle_meta.json", json.dumps({"files": {"LocalLow/scoredata.bin": {"mtime": new_mtime, "sha256": "bbb"}}}))
                srv.apply_sync_bundle_bytes(div_buf.getvalue())
                all_score_copies = {score_path.read_bytes()} | {c.read_bytes() for c in locallow.glob("scoredata.conflict_*.bin")}
                assert b"NEW_SCORE_DATA" in all_score_copies and b"OTHER_NEW_SCORE" in all_score_copies, "Both divergent scoredata.bin copies must be preserved"

                # 3i. Offline deletion tombstone prevents resurrection & changed song pulls with backup
                del_res = srv.delete_local_song_with_tombstone("Suno Originals/Artist - Alpha")
                assert del_res["ok"] is True and not song_a.exists()
                srv.invalidate_song_cache()
                st_m, _, raw_m = req_status("/sync/songs-manifest", headers=auth_h)
                assert st_m == 200
                m_data = json.loads(raw_m.decode("utf-8"))
                assert "Suno Originals/Artist - Alpha" in m_data["tombstones"]

                # Recreate peer holding deleted Alpha (older mtime) + a newer Beta song
                peer_root = Path(td) / "PeerSongs"
                peer_alpha = peer_root / "Suno Originals" / "Artist - Alpha"
                peer_alpha.mkdir(parents=True)
                (peer_alpha / "notes.chart").write_text("[Song]\n{\n  Name = \"Alpha\"\n}\n", encoding="utf-8")
                (peer_alpha / "song.ini").write_text("[song]\nname = Alpha\n", encoding="utf-8")
                old_ts = time.time() - 120.0
                for fp in peer_alpha.iterdir():
                    os.utime(fp, (old_ts, old_ts))

                peer_beta = peer_root / "Custom" / "Beta"
                peer_beta.mkdir(parents=True)
                (peer_beta / "notes.chart").write_text("[Song]\n{\n  Name = \"Beta v2\"\n}\n", encoding="utf-8")
                (peer_beta / "song.ini").write_text("[song]\nname = Beta v2\n", encoding="utf-8")
                local_beta = root / "Custom" / "Beta"
                local_beta.mkdir(parents=True)
                (local_beta / "notes.chart").write_text("[Song]\n{\n  Name = \"Beta v1\"\n}\n", encoding="utf-8")
                (local_beta / "song.ini").write_text("[song]\nname = Beta v1\n", encoding="utf-8")
                for fp in local_beta.iterdir():
                    os.utime(fp, (old_ts, old_ts))

                peer_deleted = []

                class _FakePeer(BaseHTTPRequestHandler):
                    def log_message(self, format, *args):
                        return
                    def do_GET(self):
                        if self.path.startswith("/sync/songs-manifest"):
                            songs = srv._list_all_songs(peer_root)
                            payload = json.dumps({"ok": True, "songs": songs, "tombstones": {}}).encode("utf-8")
                            self.send_response(200)
                            self.send_header("Content-Type", "application/json")
                            self.send_header("Content-Length", str(len(payload)))
                            self.end_headers()
                            self.wfile.write(payload)
                        elif self.path.startswith("/sync/song-zip"):
                            buf = io.BytesIO()
                            with zipfile.ZipFile(buf, "w") as z:
                                for fp in peer_beta.iterdir():
                                    z.write(fp, fp.name)
                            payload = buf.getvalue()
                            self.send_response(200)
                            self.send_header("Content-Type", "application/zip")
                            self.send_header("Content-Length", str(len(payload)))
                            self.end_headers()
                            self.wfile.write(payload)
                        else:
                            self.send_response(404)
                            self.end_headers()
                    def do_POST(self):
                        ln = int(self.headers.get("Content-Length") or "0")
                        body = self.rfile.read(ln)
                        if self.path == "/sync/song-delete":
                            peer_deleted.append(json.loads(body.decode("utf-8"))["path"])
                        payload = json.dumps({"ok": True, "status": "deleted"}).encode("utf-8")
                        self.send_response(200)
                        self.send_header("Content-Type", "application/json")
                        self.send_header("Content-Length", str(len(payload)))
                        self.end_headers()
                        self.wfile.write(payload)

                peer_srv = srv.ReusableThreadingHTTPServer(("127.0.0.1", 0), _FakePeer)
                threading.Thread(target=peer_srv.serve_forever, daemon=True).start()
                try:
                    peer_url = f"http://127.0.0.1:{peer_srv.server_address[1]}"
                    for _ in range(2):  # repeat sync must be idempotent
                        diff_req = json.dumps({"peer_url": peer_url, "push_phone": False}).encode("utf-8")
                        st, _, raw = req_status("/sync/songs-diff", method="POST", data=diff_req, headers={**auth_h, "Content-Type": "application/json"})
                        assert st == 200
                        jid = json.loads(raw.decode("utf-8"))["job_id"]
                        for _ in range(40):
                            _, _, raw_j = req_status(f"/sync/songs-job/{jid}", headers=auth_h)
                            jj = json.loads(raw_j.decode("utf-8"))
                            if jj.get("status") in ("done", "error"):
                                break
                            time.sleep(0.05)
                    assert not song_a.exists(), "Deleted song must NEVER resurrect during sync"
                    assert "Suno Originals/Artist - Alpha" in peer_deleted
                    assert "Beta v2" in (local_beta / "notes.chart").read_text(encoding="utf-8")
                    assert list((backups / "songs").rglob("notes.chart")), "Replaced song version must be backed up"
                finally:
                    peer_srv.shutdown()
                    peer_srv.server_close()
        finally:
            http_srv.shutdown()
            http_srv.server_close()
            up_srv.shutdown()
            up_srv.server_close()
            (
                srv.BRIDGE_DIR,
                srv.STATE_FILE,
                srv.SONGS_DIR,
                srv.SYNC_BACKUPS_DIR,
                srv.SUNO2CH_UPSTREAM,
                prev_tok,
            ) = old_vals
            if prev_tok is not None:
                os.environ["CH_BRIDGE_TOKEN"] = prev_tok
            else:
                os.environ.pop("CH_BRIDGE_TOKEN", None)
            srv.invalidate_song_cache()


def test_portable_profile_mirror_even_when_docs_identical():
    from unittest import mock
    with tempfile.TemporaryDirectory() as td:
        td_path = Path(td)
        bridge_dir = td_path / "Bridge"
        docs = td_path / "Docs"
        locallow = td_path / "LocalLow"
        backups = td_path / "Backups"
        player_data = bridge_dir / "CloneHero" / "PlayerData"
        game_data = bridge_dir / "CloneHero" / "GameData"
        player_data.mkdir(parents=True)
        game_data.mkdir(parents=True)
        docs.mkdir()
        locallow.mkdir()
        backups.mkdir()

        prof_txt = "[profile0]\r\nplayer_name = AA\r\n[profile1]\r\nplayer_name = Sexy Fox\r\n[profile2]\r\n\r\n"
        cleaned_txt = srv.merge_profiles_ini(prof_txt, "")
        assert "[profile2]" not in cleaned_txt
        (docs / "profiles.ini").write_text(cleaned_txt, encoding="utf-8")
        (player_data / "profiles.ini").write_text("[profile0]\r\nplayer_name = Guest\r\n", encoding="utf-8")
        (locallow / "scoredata.bin").write_bytes(b"SCORE_V1")

        meta = {"files": {
            "Documents/profiles.ini": {"mtime": 2000.0, "sha256": srv._sha256_bytes(cleaned_txt.encode("utf-8"))},
            "LocalLow/scoredata.bin": {"mtime": 2000.0, "sha256": srv._sha256_bytes(b"SCORE_V1")},
        }}
        buf = io.BytesIO()
        with zipfile.ZipFile(buf, "w") as z:
            z.writestr("manifest.json", json.dumps(meta))
            z.writestr("Documents/profiles.ini", cleaned_txt.encode("utf-8"))
            z.writestr("LocalLow/scoredata.bin", b"SCORE_V1")
        buf.seek(0)
        old_vals = (srv.BRIDGE_DIR, srv.SYNC_BACKUPS_DIR, srv.STATE_FILE)
        srv.BRIDGE_DIR = bridge_dir
        srv.SYNC_BACKUPS_DIR = backups
        srv.STATE_FILE = bridge_dir / "daemon_state.json"
        try:
            with (
                mock.patch.object(srv, "get_pc_ch_docs", return_value=docs),
                mock.patch.object(srv, "get_pc_ch_local", return_value=locallow),
            ):
                srv.apply_sync_bundle_bytes(buf.getvalue())
        finally:
            srv.BRIDGE_DIR, srv.SYNC_BACKUPS_DIR, srv.STATE_FILE = old_vals

        pd_prof = (player_data / "profiles.ini").read_text(encoding="utf-8")
        assert "AA" in pd_prof and "Sexy Fox" in pd_prof and "Guest" in pd_prof
        assert (game_data / "scoredata.bin").read_bytes() == b"SCORE_V1"
        assert (player_data / "scoredata.bin").read_bytes() == b"SCORE_V1"


def test_pc_restart_and_self_update_routes():
    from unittest import mock
    import urllib.request
    import urllib.error

    token = "test-secret-token-for-regression-only"
    with tempfile.TemporaryDirectory() as td:
        bridge_dir = Path(td) / "Bridge"
        bridge_dir.mkdir()
        old_vals = (srv.BRIDGE_DIR, srv.STATE_FILE, os.environ.get("CH_BRIDGE_TOKEN"))
        srv.BRIDGE_DIR = bridge_dir
        srv.STATE_FILE = bridge_dir / "daemon_state.json"
        os.environ["CH_BRIDGE_TOKEN"] = token

        http_srv = srv.ReusableThreadingHTTPServer(("127.0.0.1", 0), srv.BridgeHandler)
        threading.Thread(target=http_srv.serve_forever, daemon=True).start()
        base = f"http://127.0.0.1:{http_srv.server_address[1]}"
        auth_h = {"Authorization": f"Bearer {token}", "Content-Type": "application/json"}
        try:
            # Unauthorized rejected
            for p in ("/pc/restart", "/pc/self-update"):
                req = urllib.request.Request(f"{base}{p}", data=b"{}", method="POST")
                try:
                    urllib.request.urlopen(req, timeout=5)
                    raise AssertionError(f"Expected 401 for {p}")
                except urllib.error.HTTPError as e:
                    assert e.code == 401

            with (
                mock.patch.object(srv, "stop_pc_clone_hero", return_value={"ok": True}) as m_stop,
                mock.patch.object(srv, "start_pc_clone_hero", return_value={"ok": True, "message": "launched"}) as m_start,
                mock.patch.object(srv, "is_process_running", side_effect=[True, False]),
            ):
                req = urllib.request.Request(f"{base}/pc/restart", data=b"{}", headers=auth_h, method="POST")
                with urllib.request.urlopen(req, timeout=5) as r:
                    assert r.status == 200
                    body = json.loads(r.read().decode("utf-8"))
                    assert body["ok"] is True and "Restarted" in body["message"]
                m_stop.assert_called_once()
                m_start.assert_called_once()

            with mock.patch.object(srv.subprocess, "Popen") as m_popen:
                req = urllib.request.Request(f"{base}/pc/self-update", data=b"{}", headers=auth_h, method="POST")
                with urllib.request.urlopen(req, timeout=5) as r:
                    assert r.status == 200
                    body = json.loads(r.read().decode("utf-8"))
                    assert body["ok"] is True
                m_popen.assert_called_once()
        finally:
            http_srv.shutdown()
            http_srv.server_close()
            srv.BRIDGE_DIR, srv.STATE_FILE, prev_tok = old_vals
            if prev_tok is not None:
                os.environ["CH_BRIDGE_TOKEN"] = prev_tok
            else:
                os.environ.pop("CH_BRIDGE_TOKEN", None)


test_merge_profiles_ini()
test_all_songs_smart_sync()
test_routes_auth_and_sync_regressions()
test_portable_profile_mirror_even_when_docs_identical()
test_pc_restart_and_self_update_routes()
print("ALL PC DAEMON UNIT TESTS PASSED")
