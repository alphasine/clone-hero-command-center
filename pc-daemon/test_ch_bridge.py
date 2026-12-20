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
        assert info["version"] == "2.6.1"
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


test_merge_profiles_ini()
test_all_songs_smart_sync()
print("ALL PC DAEMON UNIT TESTS PASSED")
