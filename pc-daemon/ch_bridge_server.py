#!/usr/bin/env python3
"""Clone Hero Bridge PC Daemon for Windows PCs (Desktop & Gaming Laptop).

Pure Python stdlib HTTP daemon listening on 0.0.0.0:18770 (Tailscale + LAN).
Supports:
  - Phone Bridge mode: WiitarThing, scrcpy (--gamepad=uhid), adb Space, phone settings.ini calibration
  - Native PC HDMI mode: WiitarThing, local Clone Hero.exe, local Space key, local settings.ini calibration
  - Cross-Device Sync: manifest, zip bundle export/import with automatic backups, peer push, song count
"""

from __future__ import annotations

import base64
import ctypes
import hashlib
import hmac
import html
import ipaddress
import io
import json
import logging
from logging.handlers import RotatingFileHandler
import os
import re
import secrets
import shlex
import shutil
import socket
import subprocess
import sys
import tempfile
import threading
import time
import urllib.error
import urllib.request
import zipfile
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any, Optional
from urllib.parse import parse_qs, quote, urlparse

# --- Configuration ---
BRIDGE_DIR = Path.home() / "CloneHeroBridge"
SCRCPY_DIR = BRIDGE_DIR / "scrcpy" / "scrcpy-win64-v5.1"
ADB_EXE = SCRCPY_DIR / "adb.exe"
SCRCPY_EXE = SCRCPY_DIR / "scrcpy.exe"
SONGS_DIR = BRIDGE_DIR / "Songs"
SYNC_BACKUPS_DIR = BRIDGE_DIR / "sync_backups"
STATE_FILE = BRIDGE_DIR / "daemon_state.json"
LOG_FILE = BRIDGE_DIR / "ch_bridge_daemon.log"

REMOTE_CH_DIR = "/sdcard/Documents/Clone Hero"
REMOTE_SETTINGS_PATH = f"{REMOTE_CH_DIR}/settings.ini"
# Phone adb address (IP:port or serial). Configure via CH_BRIDGE_PHONE env var or the saved daemon state.
DEFAULT_PHONE = os.environ.get("CH_BRIDGE_PHONE", "").strip()
PORT = 18770
APP_VERSION = "2.8.0"
MAX_BUNDLE_BYTES = 50 * 1024 * 1024  # 50 MB safety cap
MAX_UNZIPPED_BUNDLE_BYTES = 100 * 1024 * 1024  # 100 MB extracted safety cap
MAX_ZIP_ENTRIES = 500
SYNC_LEDGER_FILENAME = ".chcc_sync_state.json"
BUNDLE_LEDGER_FILENAME = ".sync_bundle_ledger.json"
PAIR_TICKET_TTL_SEC = 600.0
PAIR_TICKET_MAX = 32
BRIDGE_AUTH_TOKEN = os.environ.get("CH_BRIDGE_TOKEN", "").strip()

CREATE_NO_WINDOW = 0x08000000 if os.name == "nt" else 0
DETACHED_PROCESS = 0x00000008 if os.name == "nt" else 0
PHONE_RE = re.compile(r"^[0-9A-Za-z._:-]{3,80}$")


def _find_exe(root: Path, filename: str) -> Path:
    direct = root / filename
    if direct.exists():
        return direct
    if root.exists():
        for p in root.rglob(filename):
            return p
    return direct


def get_wiitar_exe() -> Path:
    return _find_exe(BRIDGE_DIR / "WiitarThing", "WiitarThing.exe")


def get_clone_hero_exe() -> Path:
    p = _find_exe(BRIDGE_DIR / "CloneHero", "Clone Hero.exe")
    if p.exists():
        return p
    pf = Path(r"C:\Program Files\Clone Hero\Clone Hero.exe")
    if pf.exists():
        return pf
    return p


def get_my_documents() -> Path:
    if os.name == "nt":
        try:
            buf = ctypes.create_unicode_buffer(260)
            ctypes.windll.shell32.SHGetFolderPathW(None, 5, None, 0, buf)
            if buf.value:
                return Path(buf.value)
        except Exception:
            pass
    return Path.home() / "Documents"


def get_pc_ch_docs() -> Path:
    return get_my_documents() / "Clone Hero"


def get_pc_ch_local() -> Path:
    return Path.home() / "AppData" / "LocalLow" / "srylain Inc_" / "Clone Hero"


def get_pc_settings_path() -> Path:
    return get_pc_ch_docs() / "settings.ini"


# --- Logging ---
def setup_logging() -> logging.Logger:
    logger = logging.getLogger("ch_bridge")
    logger.setLevel(logging.INFO)
    if logger.handlers:
        return logger
    fmt = logging.Formatter("%(asctime)s [%(levelname)s] %(message)s")
    try:
        LOG_FILE.parent.mkdir(parents=True, exist_ok=True)
        fh = RotatingFileHandler(LOG_FILE, maxBytes=1_000_000, backupCount=2, encoding="utf-8")
        fh.setFormatter(fmt)
        logger.addHandler(fh)
    except Exception:
        sh = logging.StreamHandler(sys.stderr)
        sh.setFormatter(fmt)
        logger.addHandler(sh)
    return logger


log = setup_logging()

# --- Shared State ---
_state_lock = threading.Lock()
_bundle_sync_lock = threading.RLock()
_scrcpy_target: Optional[str] = None
_cal_cache: dict[str, Any] = {"ts": 0.0, "phone": None, "data": None}
_song_count_cache: dict[str, Any] = {"ts": 0.0, "count": 0}
_pair_tickets: dict[str, float] = {}


def _clean_secret(val: Any) -> str:
    s = str(val or "").strip()
    if not s or s.startswith("<"):
        return ""
    return s


def _load_bridge_config() -> dict[str, Any]:
    for cand in (
        os.environ.get("CHCC_CONFIG", "").strip(),
        str(BRIDGE_DIR / "config.json"),
    ):
        if cand:
            p = Path(cand)
            if p.is_file():
                try:
                    data = json.loads(p.read_text(encoding="utf-8"))
                    if isinstance(data, dict):
                        return data
                except Exception:
                    pass
    return {}


def get_bridge_token() -> str:
    env_tok = _clean_secret(os.environ.get("CH_BRIDGE_TOKEN", ""))
    if env_tok:
        return env_tok
    mod_tok = _clean_secret(BRIDGE_AUTH_TOKEN)
    if mod_tok:
        return mod_tok
    cfg = _load_bridge_config()
    return _clean_secret(cfg.get("auth_token") or cfg.get("bridge_token"))


def _auth_headers() -> dict[str, str]:
    tok = get_bridge_token()
    return {"Authorization": f"Bearer {tok}"} if tok else {}


def _allowed_cors_origins() -> set[str]:
    raw = os.environ.get("CH_BRIDGE_CORS_ORIGINS", "")
    return {o.strip().rstrip("/") for o in raw.split(",") if o.strip() and o.strip() != "*"}


def _is_loopback_ip(ip: str) -> bool:
    try:
        return ipaddress.ip_address(ip).is_loopback
    except ValueError:
        return False


def _prune_pair_tickets_locked(now: float) -> None:
    expired = [k for k, exp in _pair_tickets.items() if exp <= now]
    for k in expired:
        _pair_tickets.pop(k, None)
    if len(_pair_tickets) > PAIR_TICKET_MAX:
        oldest = sorted(_pair_tickets.items(), key=lambda kv: kv[1])
        for k, _ in oldest[: len(_pair_tickets) - PAIR_TICKET_MAX]:
            _pair_tickets.pop(k, None)


def mint_pair_ticket() -> str:
    now = time.monotonic()
    ticket = secrets.token_urlsafe(24)
    with _state_lock:
        _prune_pair_tickets_locked(now)
        _pair_tickets[ticket] = now + PAIR_TICKET_TTL_SEC
        _prune_pair_tickets_locked(now)
    return ticket


def is_valid_pair_ticket(ticket: str) -> bool:
    t = (ticket or "").strip()
    if not t:
        return False
    now = time.monotonic()
    with _state_lock:
        _prune_pair_tickets_locked(now)
        for stored, exp in _pair_tickets.items():
            if hmac.compare_digest(stored, t) and exp > now:
                return True
    return False


def consume_pair_ticket(ticket: str) -> bool:
    t = (ticket or "").strip()
    if not t:
        return False
    now = time.monotonic()
    with _state_lock:
        _prune_pair_tickets_locked(now)
        matched_key: Optional[str] = None
        for stored, exp in _pair_tickets.items():
            if hmac.compare_digest(stored, t) and exp > now:
                matched_key = stored
                break
        if matched_key is not None:
            _pair_tickets.pop(matched_key, None)
            return True
    return False


def invalidate_song_cache() -> None:
    with _state_lock:
        _song_count_cache["ts"] = 0.0


def load_state() -> dict[str, Any]:
    with _state_lock:
        try:
            if STATE_FILE.exists():
                data = json.loads(STATE_FILE.read_text(encoding="utf-8"))
                if isinstance(data, dict):
                    return data
        except Exception as exc:
            log.warning("Failed to load state: %s", exc)
    return {"phone": DEFAULT_PHONE}


def save_state(state: dict[str, Any]) -> None:
    with _state_lock:
        try:
            STATE_FILE.parent.mkdir(parents=True, exist_ok=True)
            fd, tmp_path = tempfile.mkstemp(prefix=".daemon_state_", suffix=".tmp", dir=str(STATE_FILE.parent))
            try:
                with os.fdopen(fd, "w", encoding="utf-8") as f:
                    f.write(json.dumps(state, indent=2))
                os.replace(tmp_path, STATE_FILE)
            except Exception:
                if os.path.exists(tmp_path):
                    os.remove(tmp_path)
                raise
        except Exception as exc:
            log.warning("Failed to save state: %s", exc)


def get_target_phone(requested: Optional[str] = None) -> str:
    if requested:
        phone = requested.strip()
        if PHONE_RE.match(phone):
            return phone
    st = load_state()
    phone = str(st.get("phone") or DEFAULT_PHONE).strip()
    return phone if PHONE_RE.match(phone) else DEFAULT_PHONE


# --- INI Parsing / Updating (Clone Hero v1.1 [offsets] section) ---
def parse_settings_ini_offsets(text: str) -> dict[str, Optional[int]]:
    """Parse [offsets] audio & video integer values from Clone Hero settings.ini."""
    in_offsets = False
    audio: Optional[int] = None
    video: Optional[int] = None
    for raw_line in text.splitlines():
        line = raw_line.strip()
        if not line or line.startswith("#") or line.startswith(";"):
            continue
        if line.startswith("[") and line.endswith("]"):
            in_offsets = line[1:-1].strip().lower() == "offsets"
            continue
        if in_offsets and "=" in line:
            key, val = line.split("=", 1)
            key = key.strip().lower()
            val = val.strip()
            if key == "audio":
                try:
                    audio = int(float(val))
                except ValueError:
                    pass
            elif key == "video":
                try:
                    video = int(float(val))
                except ValueError:
                    pass
    return {"audio_offset": audio, "video_offset": video}


def update_settings_ini_offsets(text: str, audio_offset: int, video_offset: int) -> str:
    """Update [offsets] audio and video keys in-place, preserving all other lines."""
    newline = "\r\n" if "\r\n" in text else "\n"
    lines = text.splitlines()
    out: list[str] = []
    in_offsets = False
    found_section = False
    wrote_audio = False
    wrote_video = False

    def flush_missing() -> None:
        nonlocal wrote_audio, wrote_video
        if not wrote_video:
            out.append(f"video = {video_offset}")
            wrote_video = True
        if not wrote_audio:
            out.append(f"audio = {audio_offset}")
            wrote_audio = True

    for raw_line in lines:
        stripped = raw_line.strip()
        if stripped.startswith("[") and stripped.endswith("]"):
            if in_offsets:
                flush_missing()
            section_name = stripped[1:-1].strip().lower()
            in_offsets = section_name == "offsets"
            if in_offsets:
                found_section = True
            out.append(raw_line)
            continue

        if in_offsets and "=" in stripped and not stripped.startswith(("#", ";")):
            key, _ = stripped.split("=", 1)
            k_low = key.strip().lower()
            if k_low == "audio":
                out.append(f"audio = {audio_offset}")
                wrote_audio = True
                continue
            if k_low == "video":
                out.append(f"video = {video_offset}")
                wrote_video = True
                continue

        out.append(raw_line)

    if in_offsets:
        flush_missing()
    elif not found_section:
        if out and out[-1].strip() != "":
            out.append("")
        out.append("[offsets]")
        out.append(f"video = {video_offset}")
        out.append(f"audio = {audio_offset}")

    trailing_nl = text.endswith("\n") or text.endswith("\r\n")
    result = newline.join(out)
    if trailing_nl or not result.endswith(newline):
        result += newline
    return result


# --- Windows / Process / XInput Helpers ---
def _run_hidden(cmd: list[str], timeout: float = 10.0, cwd: Optional[Path] = None) -> subprocess.CompletedProcess:
    return subprocess.run(
        cmd,
        capture_output=True,
        text=True,
        timeout=timeout,
        cwd=str(cwd) if cwd else None,
        creationflags=CREATE_NO_WINDOW,
    )


def is_process_running(image_name: str) -> bool:
    if os.name != "nt":
        return False
    try:
        res = _run_hidden(["tasklist", "/FI", f"IMAGENAME eq {image_name}", "/NH"], timeout=5.0)
        return image_name.lower() in (res.stdout or "").lower()
    except Exception as exc:
        log.warning("tasklist failed for %s: %s", image_name, exc)
        return False


def count_xinput_controllers() -> int:
    if os.name != "nt":
        return 0
    xinput = None
    for dll_name in ("xinput1_4", "xinput1_3", "xinput9_1_0"):
        try:
            xinput = getattr(ctypes.windll, dll_name)
            break
        except Exception:
            continue
    if xinput is None:
        return 0

    class XINPUT_GAMEPAD(ctypes.Structure):
        _fields_ = [
            ("wButtons", ctypes.c_ushort),
            ("bLeftTrigger", ctypes.c_ubyte),
            ("bRightTrigger", ctypes.c_ubyte),
            ("sThumbLX", ctypes.c_short),
            ("sThumbLY", ctypes.c_short),
            ("sThumbRX", ctypes.c_short),
            ("sThumbRY", ctypes.c_short),
        ]

    class XINPUT_STATE(ctypes.Structure):
        _fields_ = [
            ("dwPacketNumber", ctypes.c_uint32),
            ("Gamepad", XINPUT_GAMEPAD),
        ]

    connected = 0
    for idx in range(4):
        st = XINPUT_STATE()
        try:
            if xinput.XInputGetState(idx, ctypes.byref(st)) == 0:
                connected += 1
        except Exception:
            pass
    return connected


def _find_adb_exe() -> Optional[Path]:
    cands = [
        ADB_EXE,
        BRIDGE_DIR / "platform-tools" / "adb.exe",
    ]
    local_app = os.environ.get("LOCALAPPDATA", "")
    if local_app:
        cands.append(Path(local_app) / "Android" / "Sdk" / "platform-tools" / "adb.exe")
    for c in cands:
        if c.is_file():
            return c
    found = shutil.which("adb")
    return Path(found) if found else None


def adb_list_devices() -> list[str]:
    adb = _find_adb_exe()
    if not adb:
        return []
    try:
        res = _run_hidden([str(adb), "devices"], timeout=5.0)
        serials: list[str] = []
        for line in (res.stdout or "").splitlines()[1:]:
            parts = line.strip().split()
            if len(parts) >= 2 and parts[1] == "device":
                serials.append(parts[0])
        return serials
    except Exception as exc:
        log.warning("adb devices failed: %s", exc)
        return []


def adb_is_connected(phone: str) -> bool:
    adb = _find_adb_exe()
    if not adb:
        return False
    serials = adb_list_devices()
    if phone and phone in serials:
        return True
    return False


def adb_connect(phone: str) -> tuple[bool, str]:
    adb = _find_adb_exe()
    if not adb:
        return False, "adb.exe not found on this PC"
    try:
        res = _run_hidden([str(adb), "connect", phone], timeout=8.0)
        out = ((res.stdout or "") + " " + (res.stderr or "")).strip()
        ok = adb_is_connected(phone)
        return ok, out
    except Exception as exc:
        return False, str(exc)


def _adb_mdns_connect_targets() -> list[str]:
    adb = _find_adb_exe()
    if not adb:
        return []
    try:
        res = _run_hidden([str(adb), "mdns", "services"], timeout=5.0)
        targets: list[str] = []
        for line in (res.stdout or "").splitlines():
            if "_adb-tls-connect._tcp" not in line:
                continue
            m = re.search(r"(\d{1,3}(?:\.\d{1,3}){3}:\d{2,5})", line)
            if m and m.group(1) not in targets:
                targets.append(m.group(1))
        return targets
    except Exception:
        return []


def adb_discover_and_connect(requested: str = "") -> dict[str, Any]:
    """Auto-find an already-connected USB/wireless phone or reconnect via saved IP / mDNS."""
    adb = _find_adb_exe()
    if not adb:
        return {"ok": False, "adb_connected": False, "adb_target": "", "message": "adb not found on this PC"}

    # 1. Any already-connected phone (prefer non-emulator hardware).
    existing = [s for s in adb_list_devices() if not s.startswith("emulator-")]
    if requested and requested in existing:
        save_state({"phone": requested})
        return {"ok": True, "adb_connected": True, "adb_target": requested, "message": "Phone ADB connected"}
    if existing:
        chosen = existing[0]
        save_state({"phone": chosen})
        return {"ok": True, "adb_connected": True, "adb_target": chosen, "message": "Phone ADB connected"}

    # 2. Try requested / saved Wireless Debug IP:port.
    for cand in [requested.strip(), get_target_phone("")]:
        if cand and ":" in cand and PHONE_RE.match(cand):
            ok, _ = adb_connect(cand)
            if ok:
                save_state({"phone": cand})
                return {"ok": True, "adb_connected": True, "adb_target": cand, "message": "Reconnected phone ADB"}

    # 3. Try mDNS-discovered already-paired phones (handles rotating Android ports automatically!).
    for target in _adb_mdns_connect_targets():
        ok, _ = adb_connect(target)
        if ok:
            save_state({"phone": target})
            return {"ok": True, "adb_connected": True, "adb_target": target, "message": "Auto-reconnected via Wireless Debug"}

    return {
        "ok": False,
        "adb_connected": False,
        "adb_target": requested.strip() or get_target_phone(""),
        "message": "No paired phone found. Pair once with Wireless Debug code or plug in USB.",
    }


def adb_pair_wireless(ip: str, pair_port: int, code: str, connect_port: Optional[int] = None) -> dict[str, Any]:
    """Run one-time Android Wireless Debugging pair (never logs the 6-digit code)."""
    adb = _find_adb_exe()
    if not adb:
        return {"ok": False, "adb_connected": False, "message": "adb not found on this PC"}
    clean_ip = (ip or "").strip()
    clean_code = (code or "").strip()
    if not re.match(r"^[0-9A-Za-z._-]{3,64}$", clean_ip):
        return {"ok": False, "adb_connected": False, "message": "Invalid phone IP"}
    if not (1 <= int(pair_port) <= 65535):
        return {"ok": False, "adb_connected": False, "message": "Invalid pair port"}
    if not re.match(r"^\d{6}$", clean_code):
        return {"ok": False, "adb_connected": False, "message": "Pairing code must be 6 digits"}
    pair_target = f"{clean_ip}:{int(pair_port)}"
    try:
        res = _run_hidden([str(adb), "pair", pair_target, clean_code], timeout=15.0)
        out = ((res.stdout or "") + " " + (res.stderr or "")).strip()
        if "successfully paired" not in out.lower():
            return {"ok": False, "adb_connected": False, "message": "Pairing rejected — check IP:Port and 6-digit code"}
    except Exception:
        return {"ok": False, "adb_connected": False, "message": "ADB pair command failed"}

    # Connect using explicit connect_port if provided, otherwise auto-discover via mDNS.
    req = f"{clean_ip}:{int(connect_port)}" if (connect_port and 1 <= int(connect_port) <= 65535) else ""
    conn = adb_discover_and_connect(req)
    if conn.get("adb_connected"):
        conn["message"] = "Paired & connected wirelessly!"
        return conn
    return {"ok": True, "adb_connected": False, "adb_target": req, "message": "Paired! Tap Auto-Connect once Wireless Debug settles."}


# --- Phone Calibration ---
def read_calibration(phone: str, use_cache: bool = False) -> Optional[dict[str, Optional[int]]]:
    now = time.monotonic()
    with _state_lock:
        if (
            use_cache
            and _cal_cache["phone"] == phone
            and _cal_cache["data"] is not None
            and (now - _cal_cache["ts"]) < 5.0
        ):
            return dict(_cal_cache["data"])

    adb = _find_adb_exe()
    if not adb or not adb_is_connected(phone):
        return None

    tmp_path = None
    try:
        fd, tmp_path = tempfile.mkstemp(prefix="ch_settings_", suffix=".ini")
        os.close(fd)
        res = _run_hidden([str(adb), "-s", phone, "pull", REMOTE_SETTINGS_PATH, tmp_path], timeout=8.0)
        if res.returncode != 0 or not os.path.exists(tmp_path):
            log.warning("adb pull settings.ini failed: %s %s", res.stdout, res.stderr)
            return None
        text = Path(tmp_path).read_text(encoding="utf-8", errors="replace")
        parsed = parse_settings_ini_offsets(text)
        with _state_lock:
            _cal_cache["ts"] = time.monotonic()
            _cal_cache["phone"] = phone
            _cal_cache["data"] = dict(parsed)
        return parsed
    except Exception as exc:
        log.warning("read_calibration failed: %s", exc)
        return None
    finally:
        if tmp_path and os.path.exists(tmp_path):
            try:
                os.remove(tmp_path)
            except OSError:
                pass


def write_calibration(phone: str, audio_offset: int, video_offset: int) -> tuple[bool, str, Optional[dict[str, Optional[int]]]]:
    adb = _find_adb_exe()
    if not adb:
        return False, "adb.exe not found", None
    if not adb_is_connected(phone):
        ok, msg = adb_connect(phone)
        if not ok:
            return False, f"Phone not connected via adb: {msg}", None

    tmp_path = None
    try:
        fd, tmp_path = tempfile.mkstemp(prefix="ch_settings_edit_", suffix=".ini")
        os.close(fd)
        res = _run_hidden([str(adb), "-s", phone, "pull", REMOTE_SETTINGS_PATH, tmp_path], timeout=8.0)
        if res.returncode != 0:
            return False, f"Failed to pull settings.ini: {(res.stderr or res.stdout).strip()}", None

        original = Path(tmp_path).read_text(encoding="utf-8", errors="replace")
        updated = update_settings_ini_offsets(original, audio_offset, video_offset)
        Path(tmp_path).write_text(updated, encoding="utf-8")

        push_res = _run_hidden([str(adb), "-s", phone, "push", tmp_path, REMOTE_SETTINGS_PATH], timeout=8.0)
        if push_res.returncode != 0:
            return False, f"Failed to push settings.ini: {(push_res.stderr or push_res.stdout).strip()}", None

        parsed = parse_settings_ini_offsets(updated)
        with _state_lock:
            _cal_cache["ts"] = time.monotonic()
            _cal_cache["phone"] = phone
            _cal_cache["data"] = dict(parsed)
        return True, "Calibration updated", parsed
    except Exception as exc:
        return False, str(exc), None
    finally:
        if tmp_path and os.path.exists(tmp_path):
            try:
                os.remove(tmp_path)
            except OSError:
                pass


# --- Local PC Calibration ---
def read_pc_calibration() -> dict[str, Optional[int]]:
    sp = get_pc_settings_path()
    if not sp.exists():
        return {"audio_offset": 0, "video_offset": 0}
    try:
        text = sp.read_text(encoding="utf-8", errors="replace")
        parsed = parse_settings_ini_offsets(text)
        return {
            "audio_offset": parsed["audio_offset"] if parsed["audio_offset"] is not None else 0,
            "video_offset": parsed["video_offset"] if parsed["video_offset"] is not None else 0,
        }
    except Exception as exc:
        log.warning("read_pc_calibration failed: %s", exc)
        return {"audio_offset": 0, "video_offset": 0}


def write_pc_calibration(audio_offset: int, video_offset: int) -> tuple[bool, str, dict[str, Optional[int]]]:
    sp = get_pc_settings_path()
    try:
        sp.parent.mkdir(parents=True, exist_ok=True)
        original = sp.read_text(encoding="utf-8", errors="replace") if sp.exists() else ""
        updated = update_settings_ini_offsets(original, audio_offset, video_offset)
        sp.write_text(updated, encoding="utf-8")
        return True, "PC calibration updated", parse_settings_ini_offsets(updated)
    except Exception as exc:
        return False, str(exc), {"audio_offset": audio_offset, "video_offset": video_offset}


# --- Song Counting ---
def count_local_songs(use_cache: bool = True) -> int:
    now = time.monotonic()
    with _state_lock:
        if use_cache and (now - _song_count_cache["ts"]) < 15.0:
            return int(_song_count_cache["count"])
    count = 0
    if SONGS_DIR.exists():
        try:
            for root, _dirs, files in os.walk(SONGS_DIR):
                lower_files = {f.lower() for f in files}
                if "song.ini" in lower_files or "notes.chart" in lower_files or "notes.mid" in lower_files:
                    count += 1
                else:
                    for f in lower_files:
                        if f.endswith(".sng"):
                            count += 1
        except Exception as exc:
            log.warning("count_local_songs error: %s", exc)
    with _state_lock:
        _song_count_cache["ts"] = time.monotonic()
        _song_count_cache["count"] = count
    return count


def count_phone_songs(phone: str) -> Optional[int]:
    adb = _find_adb_exe()
    if not adb or not adb_is_connected(phone):
        return None
    try:
        remote_songs = shlex.quote(f"{REMOTE_CH_DIR}/Songs")
        cmd = [
            str(adb), "-s", phone, "shell",
            f"find {remote_songs} -type f \\( -iname 'song.ini' -o -iname '*.sng' \\) 2>/dev/null | wc -l",
        ]
        res = _run_hidden(cmd, timeout=12.0)
        if res.returncode == 0:
            val = (res.stdout or "").strip().split()
            if val and val[0].isdigit():
                return int(val[0])
    except Exception as exc:
        log.warning("count_phone_songs error: %s", exc)
    return None


# --- WiitarThing / scrcpy / Clone Hero Process Controls ---
def ensure_wiitarthing_running() -> tuple[bool, bool]:
    """Ensure WiitarThing.exe is running. Returns (running, newly_started)."""
    if is_process_running("WiitarThing.exe"):
        return True, False
    wiitar = get_wiitar_exe()
    if not wiitar.exists():
        log.error("WiitarThing.exe missing at %s", wiitar)
        return False, False
    try:
        subprocess.Popen(
            [str(wiitar)],
            cwd=str(wiitar.parent),
            creationflags=DETACHED_PROCESS,
            close_fds=True,
        )
        time.sleep(1.0)
        return is_process_running("WiitarThing.exe"), True
    except Exception as exc:
        log.error("Failed to launch WiitarThing: %s", exc)
        return False, False


def stop_scrcpy() -> None:
    global _scrcpy_target
    if os.name == "nt":
        try:
            _run_hidden(["taskkill", "/F", "/IM", "scrcpy.exe"], timeout=5.0)
        except Exception:
            pass
    _scrcpy_target = None


def start_bridge(phone: str) -> dict[str, Any]:
    global _scrcpy_target
    state = load_state()
    state["phone"] = phone
    save_state(state)

    wiitar_ok, _ = ensure_wiitarthing_running()
    adb_ok, adb_msg = adb_connect(phone)

    scrcpy_running = is_process_running("scrcpy.exe")
    if scrcpy_running and _scrcpy_target and _scrcpy_target != phone:
        stop_scrcpy()
        scrcpy_running = False

    scrcpy_msg = "already running"
    if adb_ok and not scrcpy_running:
        if SCRCPY_EXE.exists():
            try:
                subprocess.Popen(
                    [str(SCRCPY_EXE), "-s", phone, "--gamepad=uhid", "--no-audio", "--no-video"],
                    cwd=str(SCRCPY_DIR),
                    creationflags=CREATE_NO_WINDOW | DETACHED_PROCESS,
                    stdin=subprocess.DEVNULL,
                    stdout=subprocess.DEVNULL,
                    stderr=subprocess.DEVNULL,
                    close_fds=True,
                )
                _scrcpy_target = phone
                time.sleep(0.8)
                scrcpy_running = is_process_running("scrcpy.exe")
                scrcpy_msg = "started" if scrcpy_running else "exited early"
            except Exception as exc:
                scrcpy_msg = f"launch error: {exc}"
        else:
            scrcpy_msg = f"scrcpy.exe not found at {SCRCPY_EXE}"
    elif not adb_ok:
        scrcpy_msg = f"skipped (adb offline: {adb_msg})"

    status = build_status(phone)
    status["message"] = (
        f"WiitarThing={'ok' if wiitar_ok else 'missing'}, "
        f"adb={'connected' if adb_ok else 'offline'}, scrcpy={scrcpy_msg}"
    )
    return status


def start_pc_clone_hero() -> dict[str, Any]:
    """Stop scrcpy (if running), ensure WiitarThing is running, and launch local Clone Hero.exe."""
    if is_process_running("scrcpy.exe"):
        stop_scrcpy()
    wiitar_ok, _ = ensure_wiitarthing_running()

    ch_exe = get_clone_hero_exe()
    ch_running = is_process_running("Clone Hero.exe")
    ch_msg = "already running"
    if not ch_running:
        if ch_exe.exists():
            try:
                subprocess.Popen(
                    [str(ch_exe)],
                    cwd=str(ch_exe.parent),
                    creationflags=DETACHED_PROCESS,
                    close_fds=True,
                )
                time.sleep(1.2)
                ch_running = is_process_running("Clone Hero.exe")
                ch_msg = "launched" if ch_running else "starting"
            except Exception as exc:
                ch_msg = f"launch error: {exc}"
        else:
            ch_msg = f"Clone Hero.exe not found at {ch_exe}"

    st = build_pc_status()
    st["message"] = f"WiitarThing={'ok' if wiitar_ok else 'missing'}, Clone Hero={ch_msg}"
    return st


def stop_pc_clone_hero(stop_wiitarthing: bool = False) -> dict[str, Any]:
    if os.name == "nt":
        try:
            _run_hidden(["taskkill", "/F", "/IM", "Clone Hero.exe"], timeout=5.0)
        except Exception:
            pass
        if stop_wiitarthing:
            try:
                _run_hidden(["taskkill", "/F", "/IM", "WiitarThing.exe"], timeout=5.0)
            except Exception:
                pass
    time.sleep(0.3)
    st = build_pc_status()
    st["message"] = "Stopped Clone Hero" + (" & WiitarThing" if stop_wiitarthing else "")
    return st


def restart_pc_clone_hero() -> dict[str, Any]:
    """Stop Clone Hero (if running), wait briefly for exit, then relaunch it."""
    if is_process_running("Clone Hero.exe"):
        stop_pc_clone_hero(stop_wiitarthing=False)
        for _ in range(12):
            if not is_process_running("Clone Hero.exe"):
                break
            time.sleep(0.25)
    st = start_pc_clone_hero()
    st["message"] = f"Restarted ({st.get('message', 'ok')})"
    return st


OFFICIAL_UPDATE_PS1_URL = "https://raw.githubusercontent.com/alphasine/clone-hero-command-center/main/suno2ch/update_on_pc.ps1"


def trigger_pc_self_update() -> dict[str, Any]:
    """Spawn a detached PowerShell updater so the PC daemon & Suno2CH update without pasting commands."""
    if os.name != "nt":
        return {"ok": False, "error": "Remote PC self-update is Windows-only", "hostname": socket.gethostname()}
    log_path = BRIDGE_DIR / "update_on_pc.log"
    BRIDGE_DIR.mkdir(parents=True, exist_ok=True)
    ps_cmd = (
        f"Start-Sleep -Seconds 1; "
        f"try {{ "
        f"$s = (Invoke-WebRequest -UseBasicParsing -Uri '{OFFICIAL_UPDATE_PS1_URL}' -TimeoutSec 30).Content; "
        f"Invoke-Expression $s *>&1 | Out-File -FilePath '{str(log_path)}' -Encoding utf8 "
        f"}} catch {{ $_ | Out-File -FilePath '{str(log_path)}' -Encoding utf8 }}"
    )
    try:
        subprocess.Popen(
            ["powershell", "-NoProfile", "-ExecutionPolicy", "Bypass", "-WindowStyle", "Hidden", "-Command", ps_cmd],
            cwd=str(BRIDGE_DIR),
            creationflags=DETACHED_PROCESS | subprocess.CREATE_NEW_PROCESS_GROUP,
            close_fds=True,
        )
        return {
            "ok": True,
            "hostname": socket.gethostname(),
            "message": f"Updating {socket.gethostname()} in background (~15s)...",
        }
    except Exception as exc:
        return {"ok": False, "hostname": socket.gethostname(), "error": str(exc)}


def focus_pc_clone_hero_and_send_space(delay_sec: float = 0.5) -> tuple[bool, str]:
    if delay_sec > 0:
        time.sleep(delay_sec)
    if os.name != "nt":
        return False, "Windows only"
    if not is_process_running("Clone Hero.exe"):
        return False, "Clone Hero is not running on this PC"
    ps = r"""
Add-Type -AssemblyName Microsoft.VisualBasic
Add-Type -AssemblyName System.Windows.Forms
$proc = Get-Process -Name "Clone Hero" -ErrorAction SilentlyContinue | Select-Object -First 1
if ($proc) {
    try { [Microsoft.VisualBasic.Interaction]::AppActivate($proc.Id) } catch {}
    Start-Sleep -Milliseconds 350
    [System.Windows.Forms.SendKeys]::SendWait(" ")
    Write-Output "SENT"
} else {
    Write-Output "NOT_RUNNING"
}
"""
    try:
        res = _run_hidden(["powershell", "-NoProfile", "-WindowStyle", "Hidden", "-Command", ps], timeout=6.0)
        out = (res.stdout or "").strip()
        if "SENT" in out:
            return True, "Focused Clone Hero and sent Space to open Controls"
        return False, f"Could not focus Clone Hero ({out or res.stderr.strip()})"
    except Exception as exc:
        return False, str(exc)


def trigger_wii_sync() -> dict[str, Any]:
    running, newly_started = ensure_wiitarthing_running()
    if newly_started:
        time.sleep(0.8)
    auto_clicked = False
    detail = "WiitarThing open"

    if running and os.name == "nt":
        ps_script = r"""
Add-Type -AssemblyName UIAutomationClient
Add-Type -AssemblyName UIAutomationTypes
$root = [System.Windows.Automation.AutomationElement]::RootElement
$proc = Get-Process -Name WiitarThing -ErrorAction SilentlyContinue | Select-Object -First 1
if ($proc -and $proc.MainWindowHandle -ne 0) {
    $win = [System.Windows.Automation.AutomationElement]::FromHandle($proc.MainWindowHandle)
    $cond = New-Object System.Windows.Automation.PropertyCondition(
        [System.Windows.Automation.AutomationElement]::NameProperty, "Sync"
    )
    $btn = $win.FindFirst([System.Windows.Automation.TreeScope]::Descendants, $cond)
    if ($btn) {
        $pat = $btn.GetCurrentPattern([System.Windows.Automation.InvokePattern]::Pattern)
        $pat.Invoke()
        Write-Output "CLICKED"
    } else {
        Write-Output "NO_BUTTON"
    }
} else {
    Write-Output "NO_WINDOW"
}
"""
        try:
            res = _run_hidden(
                ["powershell", "-NoProfile", "-WindowStyle", "Hidden", "-Command", ps_script],
                timeout=5.0,
            )
            out = (res.stdout or "").strip()
            if "CLICKED" in out:
                auto_clicked = True
                detail = "Clicked Sync in WiitarThing — press the red SYNC button inside the Wii Remote battery cover."
            else:
                detail = f"WiitarThing is open ({out or 'ready'}) — click Sync in WiitarThing and press the red SYNC button on the Wii Remote."
        except Exception as exc:
            detail = f"WiitarThing is open (UI click skipped: {exc}) — click Sync in WiitarThing and press red SYNC on the Wii Remote."

    return {
        "ok": running,
        "wiitarthing_running": running,
        "auto_clicked": auto_clicked,
        "message": detail,
    }


def send_space_keyevent(phone: str, delay_sec: float) -> None:
    if delay_sec > 0:
        time.sleep(delay_sec)
    adb = _find_adb_exe()
    if not adb:
        log.warning("open-controls failed: adb not found")
        return
    if not adb_is_connected(phone):
        adb_connect(phone)
    try:
        res = _run_hidden([str(adb), "-s", phone, "shell", "input", "keyevent", "62"], timeout=6.0)
        log.info("open-controls keyevent 62 rc=%s", res.returncode)
    except Exception as exc:
        log.warning("open-controls failed: %s", exc)


# --- Status Builders ---
def build_status(phone: Optional[str] = None) -> dict[str, Any]:
    target = get_target_phone(phone)
    adb_ok = adb_is_connected(target)
    cal = read_calibration(target, use_cache=True) if adb_ok else None
    return {
        "ok": True,
        "hostname": socket.gethostname(),
        "wiitarthing_running": is_process_running("WiitarThing.exe"),
        "scrcpy_running": is_process_running("scrcpy.exe"),
        "xinput_count": count_xinput_controllers(),
        "adb_target": target,
        "adb_connected": adb_ok,
        "calibration": cal,
    }


def build_pc_status() -> dict[str, Any]:
    score_path = get_pc_ch_local() / "scoredata.bin"
    score_mtime = score_path.stat().st_mtime if score_path.exists() else None
    return {
        "ok": True,
        "hostname": socket.gethostname(),
        "wiitarthing_running": is_process_running("WiitarThing.exe"),
        "clone_hero_running": is_process_running("Clone Hero.exe"),
        "xinput_count": count_xinput_controllers(),
        "calibration": read_pc_calibration(),
        "song_count": count_local_songs(use_cache=True),
        "score_mtime": score_mtime,
    }


# --- Cross-Device Sync Helpers ---
def _file_meta(path: Path) -> Optional[dict[str, Any]]:
    if not path.exists() or not path.is_file():
        return None
    st = path.stat()
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(65536), b""):
            h.update(chunk)
    return {"size": st.st_size, "mtime": st.st_mtime, "sha256": h.hexdigest()}


def _sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def _bundle_ledger_path() -> Path:
    return BRIDGE_DIR / BUNDLE_LEDGER_FILENAME


def _load_bundle_ledger() -> dict[str, str]:
    p = _bundle_ledger_path()
    try:
        if p.is_file():
            raw = json.loads(p.read_text(encoding="utf-8"))
            if isinstance(raw, dict):
                return {str(k): str(v) for k, v in raw.items()}
    except Exception as exc:
        log.warning("Failed to read bundle ledger: %s", exc)
    return {}


def _save_bundle_ledger(ledger: dict[str, str]) -> None:
    p = _bundle_ledger_path()
    try:
        p.parent.mkdir(parents=True, exist_ok=True)
        fd, tmp_path = tempfile.mkstemp(prefix=".bundle_ledger_", suffix=".tmp", dir=str(p.parent))
        try:
            with os.fdopen(fd, "w", encoding="utf-8") as f:
                f.write(json.dumps(ledger, indent=2))
            os.replace(tmp_path, p)
        except Exception:
            if os.path.exists(tmp_path):
                os.remove(tmp_path)
            raise
    except Exception as exc:
        log.warning("Failed to save bundle ledger: %s", exc)


def _select_newest_score_path(ch_local: Path) -> Optional[Path]:
    cands = [
        ch_local / "scoredata.bin",
        BRIDGE_DIR / "CloneHero" / "GameData" / "scoredata.bin",
    ]
    existing = [p for p in cands if p.is_file()]
    if not existing:
        return None
    return max(existing, key=lambda p: p.stat().st_mtime)


def _read_effective_profiles(ch_docs: Path) -> Optional[tuple[bytes, float]]:
    doc_p = ch_docs / "profiles.ini"
    port_p = BRIDGE_DIR / "CloneHero" / "PlayerData" / "profiles.ini"
    has_doc = doc_p.is_file()
    has_port = port_p.is_file()
    if not has_doc and not has_port:
        return None
    if has_doc and not has_port:
        return doc_p.read_bytes(), doc_p.stat().st_mtime
    if has_port and not has_doc:
        return port_p.read_bytes(), port_p.stat().st_mtime
    doc_mt = doc_p.stat().st_mtime
    port_mt = port_p.stat().st_mtime
    doc_txt = doc_p.read_text(encoding="utf-8", errors="replace")
    port_txt = port_p.read_text(encoding="utf-8", errors="replace")
    merged = merge_profiles_ini(doc_txt, port_txt, prefer_incoming=(port_mt > doc_mt + 1.0))
    return merged.encode("utf-8"), max(doc_mt, port_mt)


def build_sync_manifest(phone: Optional[str] = None) -> dict[str, Any]:
    with _bundle_sync_lock:
        ch_docs = get_pc_ch_docs()
        ch_local = get_pc_ch_local()
        files: dict[str, Any] = {}

        score_p = _select_newest_score_path(ch_local)
        if score_p is not None:
            score = _file_meta(score_p)
            if score:
                files["LocalLow/scoredata.bin"] = score

        prof_eff = _read_effective_profiles(ch_docs)
        if prof_eff is not None:
            p_bytes, p_mtime = prof_eff
            files["Documents/profiles.ini"] = {
                "size": len(p_bytes),
                "mtime": p_mtime,
                "sha256": _sha256_bytes(p_bytes),
            }

        for sub in ("Setlists", "Custom"):
            sdir = ch_docs / sub
            if sdir.exists():
                for item in sorted(sdir.rglob("*")):
                    if item.is_file() and not item.name.lower().endswith(".bak") and not item.name.startswith("."):
                        rel = item.relative_to(ch_docs).as_posix()
                        meta = _file_meta(item)
                        if meta:
                            files[f"Documents/{rel}"] = meta

        newest_mtime = max((m["mtime"] for m in files.values()), default=0.0)
        score_mtime = files.get("LocalLow/scoredata.bin", {}).get("mtime", 0.0)

        out: dict[str, Any] = {
            "ok": True,
            "hostname": socket.gethostname(),
            "score_mtime": score_mtime,
            "newest_mtime": newest_mtime,
            "file_count": len(files),
            "song_count": count_local_songs(use_cache=True),
            "files": files,
        }

    if phone:
        target = get_target_phone(phone)
        if adb_is_connected(target):
            out["phone"] = {
                "adb_target": target,
                "connected": True,
                "song_count": count_phone_songs(target),
            }
        else:
            out["phone"] = {"adb_target": target, "connected": False}
    return out


def create_sync_bundle_bytes() -> bytes:
    """Create a zip bundle of scoredata.bin, profiles.ini, Setlists/, Custom/.
    Includes _chcc_bundle_meta.json with per-file mtimes/hashes for conflict safety.
    Never includes settings.ini or TouchControllerLayouts.
    """
    with _bundle_sync_lock:
        ch_docs = get_pc_ch_docs()
        ch_local = get_pc_ch_local()
        meta_files: dict[str, dict[str, Any]] = {}
        buf = io.BytesIO()
        with zipfile.ZipFile(buf, "w", compression=zipfile.ZIP_DEFLATED) as zf:
            score_p = _select_newest_score_path(ch_local)
            if score_p is not None:
                data = score_p.read_bytes()
                mtime = score_p.stat().st_mtime
                zf.writestr("LocalLow/scoredata.bin", data)
                meta_files["LocalLow/scoredata.bin"] = {"mtime": mtime, "sha256": _sha256_bytes(data)}

            prof_eff = _read_effective_profiles(ch_docs)
            if prof_eff is not None:
                p_bytes, p_mtime = prof_eff
                zf.writestr("Documents/profiles.ini", p_bytes)
                meta_files["Documents/profiles.ini"] = {"mtime": p_mtime, "sha256": _sha256_bytes(p_bytes)}

            for sub in ("Setlists", "Custom"):
                sdir = ch_docs / sub
                if sdir.exists():
                    for item in sorted(sdir.rglob("*")):
                        if item.is_file() and not item.name.lower().endswith(".bak") and not item.name.startswith("."):
                            rel = item.relative_to(ch_docs).as_posix()
                            arc = f"Documents/{rel}"
                            data = item.read_bytes()
                            zf.writestr(arc, data)
                            meta_files[arc] = {"mtime": item.stat().st_mtime, "sha256": _sha256_bytes(data)}

            bundle_meta = {
                "files": meta_files,
                "base_hashes": _load_bundle_ledger(),
                "hostname": socket.gethostname(),
                "created_at": time.time(),
            }
            zf.writestr("_chcc_bundle_meta.json", json.dumps(bundle_meta, indent=2).encode("utf-8"))
        return buf.getvalue()


def _safe_rel_path(name: str) -> Optional[str]:
    norm = name.replace("\\", "/").lstrip("/")
    if not norm or norm.endswith("/") or ".." in norm.split("/"):
        return None
    low = norm.lower()
    # Never allow settings.ini or TouchControllerLayouts
    if "settings.ini" in low or "touchcontrollerlayouts" in low:
        return None
    if norm == "LocalLow/scoredata.bin" or norm == "Documents/profiles.ini":
        return norm
    if norm.startswith("Documents/Setlists/") or norm.startswith("Documents/Custom/"):
        return norm
    return None


def _parse_profiles_ini_sections(text: str) -> list[tuple[str, dict[str, str]]]:
    """Parse Clone Hero profiles.ini into an ordered list of (player_key, ordered_kv_dict)."""
    sections: list[tuple[str, dict[str, str]]] = []
    cur_name: Optional[str] = None
    cur_kv: dict[str, str] = {}
    for raw_line in text.splitlines():
        line = raw_line.strip()
        if not line or line.startswith(("#", ";")):
            continue
        if line.startswith("[") and line.endswith("]"):
            if cur_name is not None and cur_kv:
                pkey = cur_kv.get("player_name", "").strip().lower() or cur_name.lower()
                sections.append((pkey, cur_kv))
            cur_name = line[1:-1].strip()
            cur_kv = {}
        elif cur_name is not None and "=" in line:
            k, v = line.split("=", 1)
            cur_kv[k.strip()] = v.strip()
    if cur_name is not None and cur_kv:
        pkey = cur_kv.get("player_name", "").strip().lower() or cur_name.lower()
        sections.append((pkey, cur_kv))
    return sections


def merge_profiles_ini(local_text: str, incoming_text: str, prefer_incoming: bool = True) -> str:
    """Union-merge Clone Hero profiles.ini by player_name so local profiles are never wiped.
    When prefer_incoming=False, local values win for matching players while missing keys/profiles are added.
    """
    merged: list[tuple[str, dict[str, str]]] = _parse_profiles_ini_sections(local_text)
    index_by_key: dict[str, int] = {k: i for i, (k, _) in enumerate(merged)}
    for key, kv in _parse_profiles_ini_sections(incoming_text):
        if key in index_by_key:
            idx = index_by_key[key]
            if prefer_incoming:
                updated = dict(merged[idx][1])
                updated.update(kv)
                merged[idx] = (key, updated)
            else:
                updated = dict(kv)
                updated.update(merged[idx][1])
                merged[idx] = (key, updated)
        else:
            index_by_key[key] = len(merged)
            merged.append((key, dict(kv)))
    newline = "\r\n" if os.name == "nt" else "\n"
    blocks: list[str] = []
    for i, (_, kv) in enumerate(merged):
        lines = [f"[profile{i}]"]
        for k, v in kv.items():
            lines.append(f"{k} = {v}")
        blocks.append(newline.join(lines))
    return (newline + newline).join(blocks) + (newline if blocks else "")


def _mirror_portable_profiles(prof_bytes: bytes) -> None:
    """Keep portable CloneHero/PlayerData/profiles.ini union-merged even when Documents/profiles.ini was skipped."""
    portable_dir = BRIDGE_DIR / "CloneHero" / "PlayerData"
    if not portable_dir.is_dir():
        return
    portable_prof = portable_dir / "profiles.ini"
    try:
        inc_txt = prof_bytes.decode("utf-8", errors="replace")
        if portable_prof.is_file():
            p_local = portable_prof.read_text(encoding="utf-8", errors="replace")
            p_merged = merge_profiles_ini(p_local, inc_txt, prefer_incoming=True)
            out_b = p_merged.encode("utf-8")
            if _sha256_bytes(out_b) == _sha256_bytes(portable_prof.read_bytes()):
                return
            shutil.copy2(portable_prof, portable_prof.with_suffix(".ini.bak"))
            _atomic_write_bytes(portable_prof, out_b)
        else:
            _atomic_write_bytes(portable_prof, prof_bytes)
    except Exception as p_exc:
        log.warning("portable PlayerData profiles.ini mirror failed: %s", p_exc)


def _mirror_portable_scores(src_path: Path, force: bool = False) -> None:
    """Keep portable CloneHero/GameData/scoredata.bin (and PlayerData if present) mirrored from newest local scoredata.bin."""
    if not src_path.is_file():
        return
    try:
        src_bytes = src_path.read_bytes()
        src_sha = _sha256_bytes(src_bytes)
        src_mtime = src_path.stat().st_mtime
    except OSError:
        return
    for rel in (("CloneHero", "GameData"), ("CloneHero", "PlayerData")):
        target_dir = BRIDGE_DIR.joinpath(*rel)
        if not target_dir.is_dir():
            continue
        target_file = target_dir / "scoredata.bin"
        try:
            if target_file.is_file():
                if _sha256_bytes(target_file.read_bytes()) == src_sha:
                    continue
                if not force and target_file.stat().st_mtime > src_mtime + 1.0:
                    continue
                shutil.copy2(target_file, target_file.with_suffix(".bin.bak"))
            _atomic_write_bytes(target_file, src_bytes, mtime=src_mtime)
        except Exception as s_exc:
            log.warning("portable %s scoredata.bin mirror failed: %s", "/".join(rel), s_exc)


def _is_zip_symlink(info: zipfile.ZipInfo) -> bool:
    return ((info.external_attr >> 16) & 0o170000) == 0o120000


def _atomic_write_bytes(dst: Path, data: bytes, mtime: Optional[float] = None) -> None:
    dst.parent.mkdir(parents=True, exist_ok=True)
    fd, tmp_path = tempfile.mkstemp(prefix=".chsync_", suffix=".tmp", dir=str(dst.parent))
    try:
        with os.fdopen(fd, "wb") as out_f:
            out_f.write(data)
        os.replace(tmp_path, dst)
        if mtime is not None and mtime > 0:
            try:
                os.utime(dst, (mtime, mtime))
            except OSError:
                pass
    except Exception:
        if os.path.exists(tmp_path):
            os.remove(tmp_path)
        raise


def apply_sync_bundle_bytes(raw_zip: bytes) -> dict[str, Any]:
    if len(raw_zip) > MAX_BUNDLE_BYTES:
        return {"ok": False, "error": "Bundle too large"}
    with _bundle_sync_lock:
        ch_docs = get_pc_ch_docs()
        ch_local = get_pc_ch_local()
        ch_docs.mkdir(parents=True, exist_ok=True)
        ch_local.mkdir(parents=True, exist_ok=True)

        ts = time.strftime("%Y%m%d_%H%M%S")
        backup_dir = SYNC_BACKUPS_DIR / ts
        applied: list[str] = []
        skipped_identical: list[str] = []
        conflicts: list[str] = []
        ledger = _load_bundle_ledger()
        ledger_dirty = False

        total_bytes = 0
        try:
            with zipfile.ZipFile(io.BytesIO(raw_zip), "r") as zf:
                infos = zf.infolist()
                if len(infos) > MAX_ZIP_ENTRIES:
                    return {"ok": False, "error": "Bundle contains too many files"}

                bundle_meta_files: dict[str, dict[str, Any]] = {}
                for info in infos:
                    if _is_zip_symlink(info):
                        return {"ok": False, "error": f"Symlinks are not allowed in bundle: {info.filename}"}
                    if info.filename.replace("\\", "/").lstrip("/") == "_chcc_bundle_meta.json":
                        raw_meta = zf.read(info)
                        if len(raw_meta) <= 1024 * 1024:
                            try:
                                mobj = json.loads(raw_meta.decode("utf-8"))
                                if isinstance(mobj, dict) and isinstance(mobj.get("files"), dict):
                                    bundle_meta_files = mobj["files"]
                            except Exception:
                                pass

                for info in infos:
                    safe = _safe_rel_path(info.filename)
                    if not safe:
                        continue
                    if safe.startswith("LocalLow/"):
                        rel = safe[len("LocalLow/"):]
                        dst = ch_local / rel
                    else:
                        rel = safe[len("Documents/"):]
                        dst = ch_docs / rel

                    buf = bytearray()
                    with zf.open(info) as srcf:
                        while True:
                            chunk = srcf.read(256 * 1024)
                            if not chunk:
                                break
                            total_bytes += len(chunk)
                            if total_bytes > MAX_UNZIPPED_BUNDLE_BYTES:
                                return {"ok": False, "error": "Extracted bundle exceeds size limit"}
                            buf += chunk

                    inc_bytes = bytes(buf)
                    inc_sha = _sha256_bytes(inc_bytes)
                    meta_entry = bundle_meta_files.get(safe) if isinstance(bundle_meta_files.get(safe), dict) else {}
                    inc_mtime = float(meta_entry.get("mtime") or 0.0)
                    dst.parent.mkdir(parents=True, exist_ok=True)
                    local_exists = dst.exists() and dst.is_file()
                    local_bytes = dst.read_bytes() if local_exists else b""
                    local_sha = _sha256_bytes(local_bytes) if local_exists else ""
                    local_mtime = dst.stat().st_mtime if local_exists else 0.0

                    if safe.lower() == "documents/profiles.ini":
                        prefer_inc = (inc_mtime <= 0.0) or (not local_exists) or (inc_mtime >= local_mtime - 1.0)
                        if local_exists:
                            if local_sha == inc_sha:
                                skipped_identical.append(safe)
                                ledger[safe] = local_sha
                                ledger_dirty = True
                                _mirror_portable_profiles(local_bytes)
                                continue
                            try:
                                local_txt = local_bytes.decode("utf-8", errors="replace")
                                inc_txt = inc_bytes.decode("utf-8", errors="replace")
                                merged_txt = merge_profiles_ini(local_txt, inc_txt, prefer_incoming=prefer_inc)
                                out_bytes = merged_txt.encode("utf-8")
                            except Exception as m_exc:
                                log.warning("profiles.ini merge error, preserving local and backing up incoming: %s", m_exc)
                                c_dst = backup_dir / f"{safe}.incoming_conflict"
                                c_dst.parent.mkdir(parents=True, exist_ok=True)
                                c_dst.write_bytes(inc_bytes)
                                conflicts.append(f"{safe}: merge failed, kept local")
                                continue
                        else:
                            out_bytes = inc_bytes

                        out_sha = _sha256_bytes(out_bytes)
                        if local_exists and out_sha == local_sha:
                            skipped_identical.append(safe)
                            ledger[safe] = local_sha
                            ledger_dirty = True
                            _mirror_portable_profiles(local_bytes)
                            continue
                        if local_exists:
                            b_dst = backup_dir / safe
                            b_dst.parent.mkdir(parents=True, exist_ok=True)
                            shutil.copy2(dst, b_dst)
                            shutil.copy2(dst, dst.with_suffix(dst.suffix + ".bak"))
                        _atomic_write_bytes(dst, out_bytes, mtime=max(local_mtime, inc_mtime) if (local_mtime or inc_mtime) else None)
                        ledger[safe] = out_sha
                        ledger_dirty = True
                        applied.append(safe)
                        _mirror_portable_profiles(out_bytes)
                        continue

                    if safe.lower() == "locallow/scoredata.bin":
                        if local_exists and local_sha == inc_sha:
                            skipped_identical.append(safe)
                            ledger[safe] = local_sha
                            ledger_dirty = True
                            _mirror_portable_scores(dst)
                            continue

                        if local_exists:
                            b_dst = backup_dir / safe
                            b_dst.parent.mkdir(parents=True, exist_ok=True)
                            shutil.copy2(dst, b_dst)
                            shutil.copy2(dst, dst.with_suffix(dst.suffix + ".bak"))
                            last_sha = ledger.get(safe, "")
                            inc_is_older = inc_mtime > 0.0 and local_mtime > inc_mtime + 1.0
                            inc_is_ancestor = bool(last_sha) and inc_sha == last_sha
                            local_is_ancestor = bool(last_sha) and local_sha == last_sha
                            diverged = bool(last_sha) and (not inc_is_ancestor) and (not local_is_ancestor)

                            if inc_is_older or inc_is_ancestor:
                                # Keep newer local scoredata.bin; save incoming copy if it holds unseen progress.
                                if not inc_is_ancestor:
                                    conflict_copy = ch_local / f"scoredata.conflict_{ts}.bin"
                                    c_idx = 1
                                    while conflict_copy.exists():
                                        conflict_copy = ch_local / f"scoredata.conflict_{ts}_{c_idx}.bin"
                                        c_idx += 1
                                    _atomic_write_bytes(conflict_copy, inc_bytes, mtime=inc_mtime or None)
                                    conflicts.append(f"{safe}: kept newer local; saved incoming copy as {conflict_copy.name}")
                                else:
                                    skipped_identical.append(safe)
                                _mirror_portable_scores(dst)
                                continue

                            if diverged or inc_mtime <= 0.0 or abs(local_mtime - inc_mtime) <= 1.0:
                                # Binary scores cannot be merged safely — preserve displaced copy!
                                conflict_copy = ch_local / f"scoredata.conflict_{ts}.bin"
                                c_idx = 1
                                while conflict_copy.exists():
                                    conflict_copy = ch_local / f"scoredata.conflict_{ts}_{c_idx}.bin"
                                    c_idx += 1
                                if inc_mtime > local_mtime + 1.0 or (abs(local_mtime - inc_mtime) <= 1.0 and inc_sha > local_sha):
                                    _atomic_write_bytes(conflict_copy, local_bytes, mtime=local_mtime)
                                    _atomic_write_bytes(dst, inc_bytes, mtime=inc_mtime or None)
                                    ledger[safe] = inc_sha
                                    ledger_dirty = True
                                    applied.append(safe)
                                    conflicts.append(f"{safe}: conflict resolved by newer/hash; saved previous copy as {conflict_copy.name}")
                                else:
                                    _atomic_write_bytes(conflict_copy, inc_bytes, mtime=inc_mtime or None)
                                    conflicts.append(f"{safe}: conflict preserved local; saved incoming copy as {conflict_copy.name}")
                                    _mirror_portable_scores(dst)
                                    continue
                            else:
                                _atomic_write_bytes(dst, inc_bytes, mtime=inc_mtime or None)
                                ledger[safe] = inc_sha
                                ledger_dirty = True
                                applied.append(safe)
                        else:
                            _atomic_write_bytes(dst, inc_bytes, mtime=inc_mtime or None)
                            ledger[safe] = inc_sha
                            ledger_dirty = True
                            applied.append(safe)

                        _mirror_portable_scores(dst, force=True)
                        continue

                    # Setlists / Custom files
                    if local_exists:
                        if local_sha == inc_sha:
                            skipped_identical.append(safe)
                            continue
                        if inc_mtime > 0.0 and local_mtime > inc_mtime + 1.0:
                            c_dst = backup_dir / f"{safe}.incoming_conflict"
                            c_dst.parent.mkdir(parents=True, exist_ok=True)
                            c_dst.write_bytes(inc_bytes)
                            conflicts.append(f"{safe}: kept newer local file")
                            continue
                        b_dst = backup_dir / safe
                        b_dst.parent.mkdir(parents=True, exist_ok=True)
                        shutil.copy2(dst, b_dst)
                        shutil.copy2(dst, dst.with_suffix(dst.suffix + ".bak"))
                    _atomic_write_bytes(dst, inc_bytes, mtime=inc_mtime or None)
                    applied.append(safe)
        except zipfile.BadZipFile:
            return {"ok": False, "error": "Invalid zip bundle"}
        except Exception as exc:
            return {"ok": False, "error": str(exc)}

        if ledger_dirty:
            _save_bundle_ledger(ledger)

        msg = f"Applied {len(applied)} files to {socket.gethostname()}"
        if skipped_identical:
            msg += f", {len(skipped_identical)} unchanged"
        if conflicts:
            msg += f" ({len(conflicts)} conflict(s) preserved)"
        return {
            "ok": True,
            "hostname": socket.gethostname(),
            "applied_count": len(applied),
            "applied": applied,
            "skipped_identical": skipped_identical,
            "conflicts": conflicts,
            "backup_dir": str(backup_dir) if backup_dir.exists() else None,
            "message": msg,
        }


def push_docs_to_phone(phone: str) -> tuple[bool, str]:
    """Push profiles.ini, Setlists/, and Custom/ safely to phone via ADB (never settings.ini or TouchControllerLayouts)."""
    adb = _find_adb_exe()
    if not adb:
        return False, "adb.exe not available on this PC"
    if not adb_is_connected(phone):
        ok, msg = adb_connect(phone)
        if not ok:
            return False, f"Phone offline ({msg})"

    ch_docs = get_pc_ch_docs()
    pushed: list[str] = []
    failures: list[str] = []
    # Backup profiles.ini on phone before overwriting
    remote_prof = shlex.quote(f"{REMOTE_CH_DIR}/profiles.ini")
    remote_prof_bak = shlex.quote(f"{REMOTE_CH_DIR}/profiles.ini.bak")
    try:
        _run_hidden(
            [
                str(adb), "-s", phone, "shell",
                f"if [ -f {remote_prof} ]; then cp {remote_prof} {remote_prof_bak}; fi",
            ],
            timeout=6.0,
        )
    except Exception as exc:
        log.warning("phone profiles.ini backup skipped: %s", exc)

    prof = ch_docs / "profiles.ini"
    if prof.exists():
        try:
            res = _run_hidden([str(adb), "-s", phone, "push", str(prof), f"{REMOTE_CH_DIR}/profiles.ini"], timeout=10.0)
            if res.returncode == 0:
                pushed.append("profiles.ini")
            else:
                failures.append("profiles.ini")
        except Exception:
            failures.append("profiles.ini")

    for sub in ("Setlists", "Custom"):
        sdir = ch_docs / sub
        if sdir.exists():
            try:
                mk = _run_hidden([str(adb), "-s", phone, "shell", f"mkdir -p {shlex.quote(f'{REMOTE_CH_DIR}/{sub}')}"], timeout=6.0)
                if mk.returncode != 0:
                    failures.append(f"{sub}/ (mkdir)")
                    continue
            except Exception:
                failures.append(f"{sub}/ (mkdir)")
                continue
            for item in sorted(sdir.rglob("*")):
                if item.is_file():
                    rel = item.relative_to(sdir).as_posix()
                    remote_dst = f"{REMOTE_CH_DIR}/{sub}/{rel}"
                    remote_parent = os.path.dirname(remote_dst)
                    try:
                        mkp = _run_hidden([str(adb), "-s", phone, "shell", f"mkdir -p {shlex.quote(remote_parent)}"], timeout=5.0)
                        if mkp.returncode != 0:
                            failures.append(f"{sub}/{rel}")
                            continue
                        res = _run_hidden([str(adb), "-s", phone, "push", str(item), remote_dst], timeout=10.0)
                        if res.returncode == 0:
                            pushed.append(f"{sub}/{rel}")
                        else:
                            failures.append(f"{sub}/{rel}")
                    except Exception:
                        failures.append(f"{sub}/{rel}")

    if failures:
        return False, f"Pushed {len(pushed)} files; {len(failures)} failed ({', '.join(failures[:3])})"
    return True, f"Pushed {len(pushed)} files to phone ({', '.join(pushed[:5])})"


def push_bundle_to_peer(peer_url: str, bundle: bytes) -> tuple[bool, str]:
    url = peer_url.strip().rstrip("/") + "/sync/apply-bundle"
    headers = {"Content-Type": "application/zip", **_auth_headers()}
    req = urllib.request.Request(
        url,
        data=bundle,
        method="POST",
        headers=headers,
    )
    try:
        with urllib.request.urlopen(req, timeout=15) as resp:
            body = resp.read().decode("utf-8", errors="replace")
            data = json.loads(body) if body else {}
            if resp.status == 200 and data.get("ok", True):
                return True, str(data.get("message") or f"Synced to {peer_url}")
            return False, str(data.get("error") or f"HTTP {resp.status}")
    except Exception as exc:
        return False, f"Peer sync failed ({peer_url}): {exc}"


def fetch_peer_manifest(peer_url: str) -> Optional[dict[str, Any]]:
    url = peer_url.strip().rstrip("/") + "/sync/manifest"
    req = urllib.request.Request(url, headers=_auth_headers(), method="GET")
    try:
        with urllib.request.urlopen(req, timeout=6) as resp:
            if resp.status == 200:
                return json.loads(resp.read().decode("utf-8", errors="replace"))
    except Exception as exc:
        log.warning("fetch_peer_manifest failed (%s): %s", peer_url, exc)
    return None


def fetch_peer_bundle(peer_url: str) -> Optional[bytes]:
    url = peer_url.strip().rstrip("/") + "/sync/bundle"
    req = urllib.request.Request(url, headers=_auth_headers(), method="GET")
    try:
        with urllib.request.urlopen(req, timeout=15) as resp:
            if resp.status == 200:
                return resp.read()
    except Exception as exc:
        log.warning("fetch_peer_bundle failed (%s): %s", peer_url, exc)
    return None


# --- HTTP Handler ---
# --- Suno2CH reverse proxy: /suno/<path> -> http://127.0.0.1:18771/<path> ---
SUNO2CH_UPSTREAM = ("127.0.0.1", 18771)
SUNO_PROXY_MAX_BODY = 2 * 1024 * 1024 * 1024  # 2 GB for long screen recordings
_HOP_HEADERS = {"connection", "keep-alive", "proxy-authenticate", "proxy-authorization", "te", "trailers",
                "transfer-encoding", "upgrade", "host", "content-length"}


def _is_suno_path(path: str) -> bool:
    return path == "/suno" or path.startswith("/suno/")


def _read_chunked_body(rfile, max_body: int) -> bytes:
    """Read an HTTP/1.1 chunked request body and return the decoded bytes."""
    out = bytearray()
    while True:
        line = rfile.readline(65536)
        if not line:
            raise ValueError("unexpected end of stream")
        size_txt = line.split(b";", 1)[0].strip()
        try:
            size = int(size_txt, 16)
        except ValueError:
            raise ValueError("bad chunk size")
        if size < 0:
            raise ValueError("bad chunk size")
        if size == 0:
            # trailers (if any) until the terminating empty line
            while True:
                t = rfile.readline(65536)
                if t in (b"\r\n", b"\n", b""):
                    break
            break
        if len(out) + size > max_body:
            raise ValueError("too_large")
        remaining = size
        while remaining > 0:
            buf = rfile.read(min(remaining, 256 * 1024))
            if not buf:
                raise ValueError("unexpected end of chunk")
            out += buf
            remaining -= len(buf)
        rfile.read(2)  # CRLF after chunk data
    return bytes(out)


def proxy_suno(handler, method: str) -> None:
    import http.client

    parsed = urlparse(handler.path)
    upstream_path = parsed.path[len("/suno"):] or "/"
    if parsed.query:
        upstream_path += "?" + parsed.query
    chunked = "chunked" in (handler.headers.get("Transfer-Encoding") or "").lower()
    try:
        length = int(handler.headers.get("Content-Length") or "0")
    except ValueError:
        handler._send_json(400, {"ok": False, "error": "Invalid Content-Length header"})
        return
    if length < 0:
        handler._send_json(400, {"ok": False, "error": "Invalid Content-Length header"})
        return
    if length > SUNO_PROXY_MAX_BODY:
        handler._send_json(413, {"ok": False, "error": "Upload too large (max 2 GB)"})
        return
    if chunked:
        # OkHttp streams multipart file uploads with Transfer-Encoding: chunked (no
        # Content-Length). Decode the chunks so the multipart body reaches Suno2CH.
        try:
            body = _read_chunked_body(handler.rfile, SUNO_PROXY_MAX_BODY)
        except ValueError as exc:
            if str(exc) == "too_large":
                handler._send_json(413, {"ok": False, "error": "Upload too large (max 2 GB)"})
            else:
                handler._send_json(400, {"ok": False, "error": "Malformed chunked upload: " + str(exc)})
            return
        if not body:
            body = None
    else:
        body = None
    headers = {k: v for k, v in handler.headers.items() if k.lower() not in _HOP_HEADERS}
    tok = get_bridge_token()
    if tok:
        headers["Authorization"] = f"Bearer {tok}"
    if body is not None:
        headers["Content-Length"] = str(len(body))
    elif not chunked and length > 0:
        headers["Content-Length"] = str(length)
    upstream_timeout = 900 if method in ("POST", "PUT") else 30
    conn = http.client.HTTPConnection(*SUNO2CH_UPSTREAM, timeout=upstream_timeout)
    headers_sent = False
    try:
        if not chunked and length > 0:
            conn.putrequest(method, upstream_path)
            for hk, hv in headers.items():
                conn.putheader(hk, hv)
            conn.endheaders()
            rem = length
            while rem > 0:
                chunk = handler.rfile.read(min(262144, rem))
                if not chunk:
                    raise EOFError("Client closed connection mid-upload")
                conn.send(chunk)
                rem -= len(chunk)
        else:
            conn.request(method, upstream_path, body=body, headers=headers)
        resp = conn.getresponse()
        handler.send_response(resp.status)
        for k, v in resp.getheaders():
            kl = k.lower()
            if kl in _HOP_HEADERS or kl in ("access-control-allow-origin", "access-control-allow-methods", "access-control-allow-headers"):
                continue
            handler.send_header(k, v)
        if hasattr(handler, "_apply_cors_headers"):
            handler._apply_cors_headers()
        data_len = resp.getheader("Content-Length")
        if data_len is None:
            data = resp.read()
            handler.send_header("Content-Length", str(len(data)))
            handler.end_headers()
            headers_sent = True
            if method != "HEAD":
                handler.wfile.write(data)
            return
        handler.send_header("Content-Length", data_len)
        handler.end_headers()
        headers_sent = True
        if method != "HEAD":
            while True:
                chunk = resp.read(256 * 1024)
                if not chunk:
                    break
                handler.wfile.write(chunk)
    except Exception as exc:
        if headers_sent and isinstance(exc, (BrokenPipeError, ConnectionResetError, ConnectionAbortedError, OSError)):
            return
        if not headers_sent:
            try:
                handler._send_json(502, {"ok": False, "error": "Suno2CH server unavailable on port 18771: " + str(exc)})
            except Exception:
                pass
    finally:
        conn.close()




# --- QR Pairing & Offline APK Hosting ---
def _is_valid_lan_ipv4(ip: str) -> bool:
    try:
        addr = ipaddress.IPv4Address(ip)
    except ValueError:
        return False
    return not (addr.is_loopback or addr.is_link_local or addr.is_unspecified or addr.is_multicast)


def _is_tailscale_ipv4(ip: str) -> bool:
    try:
        addr = ipaddress.IPv4Address(ip)
    except ValueError:
        return False
    return addr in ipaddress.IPv4Network("100.64.0.0/10")


def _all_local_ipv4s() -> list[str]:
    found: list[str] = []
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            ip = info[4][0]
            if ip not in found:
                found.append(ip)
    except Exception:
        pass
    return found


def detect_lan_ip() -> str:
    """Detect primary LAN IPv4 address via UDP socket route probe with local fallback."""
    override = os.environ.get("CH_BRIDGE_LAN_IP", "").strip()
    if override and _is_valid_lan_ipv4(override):
        return override

    udp_ip: Optional[str] = None
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
            s.settimeout(0.5)
            s.connect(("8.8.8.8", 80))
            cand = s.getsockname()[0]
            if _is_valid_lan_ipv4(cand):
                udp_ip = cand
    except Exception:
        pass

    if udp_ip and not _is_tailscale_ipv4(udp_ip):
        return udp_ip

    # Fallback: scan local IPv4 addresses, preferring private non-Tailscale LAN IPs
    local_ips = [ip for ip in _all_local_ipv4s() if _is_valid_lan_ipv4(ip)]
    for ip in local_ips:
        if not _is_tailscale_ipv4(ip) and ipaddress.IPv4Address(ip).is_private:
            return ip
    for ip in local_ips:
        if not _is_tailscale_ipv4(ip):
            return ip
    if udp_ip:
        return udp_ip
    if local_ips:
        return local_ips[0]
    return "127.0.0.1"


def detect_tailscale_ip() -> Optional[str]:
    """Optionally detect a Tailscale CGNAT (100.64.0.0/10) IPv4 address."""
    override = os.environ.get("CH_BRIDGE_TAILSCALE_IP", "").strip()
    if override and _is_tailscale_ipv4(override):
        return override
    for ip in _all_local_ipv4s():
        if _is_tailscale_ipv4(ip):
            return ip
    return None


def get_apk_path() -> Optional[Path]:
    """Locate the bundled CloneHeroCommandCenter.apk if present on disk."""
    env_path = os.environ.get("CH_BRIDGE_APK_PATH", "").strip()
    if env_path:
        p = Path(env_path)
        return p if p.is_file() else None

    here = Path(__file__).resolve().parent
    candidates = [
        here.parent / "app" / "CloneHeroCommandCenter.apk",
        BRIDGE_DIR / "app" / "CloneHeroCommandCenter.apk",
        here / "app" / "CloneHeroCommandCenter.apk",
    ]
    for c in candidates:
        if c.is_file():
            return c
    return None


def _probe_suno_ready() -> bool:
    try:
        req = urllib.request.Request("http://127.0.0.1:18771/api/health", headers=_auth_headers(), method="GET")
        with urllib.request.urlopen(req, timeout=0.6) as resp:
            if resp.status != 200:
                return False
            data = json.loads(resp.read().decode("utf-8") or "{}")
            return bool(data.get("ok"))
    except Exception:
        return False


def build_pair_info(port: int = PORT, ticket: str = "") -> dict[str, Any]:
    hostname = socket.gethostname()
    lan_ip = detect_lan_ip()
    tailscale_ip = detect_tailscale_ip()
    default_target = "msi" if "msi" in hostname.lower() else "desktop"
    auth_required = bool(get_bridge_token())
    t_qs = f"&ticket={quote(ticket, safe='')}" if (auth_required and ticket) else ""
    pair_url = f"http://{lan_ip}:{port}/pair?from=qr{t_qs}"
    deep_link_desktop = f"chbridge://pair?host={quote(lan_ip)}&port={port}&name={quote(hostname)}&target=desktop{t_qs}"
    deep_link_msi = f"chbridge://pair?host={quote(lan_ip)}&port={port}&name={quote(hostname)}&target=msi{t_qs}"
    deep_link = deep_link_msi if default_target == "msi" else deep_link_desktop
    deep_link_tailscale = (
        f"chbridge://pair?host={quote(tailscale_ip)}&port={port}&name={quote(hostname)}&target={default_target}{t_qs}"
        if tailscale_ip
        else None
    )
    apk = get_apk_path()
    return {
        "ok": True,
        "hostname": hostname,
        "lan_ip": lan_ip,
        "tailscale_ip": tailscale_ip,
        "port": port,
        "default_target": default_target,
        "pair_url": pair_url,
        "deep_link": deep_link,
        "deep_link_desktop": deep_link_desktop,
        "deep_link_msi": deep_link_msi,
        "deep_link_tailscale": deep_link_tailscale,
        "apk_available": apk is not None,
        "suno_ready": _probe_suno_ready(),
        "auth_required": auth_required,
        "ticket_active": bool(auth_required and ticket),
        "version": APP_VERSION,
    }


def render_pair_html(info: dict[str, Any]) -> str:
    """Render a self-contained, 100% offline dark-mode HTML QR pairing & APK page."""
    sys.path.insert(0, str(Path(__file__).resolve().parent))
    import qr_svg

    pair_url = str(info["pair_url"])
    deep_link = str(info["deep_link"])
    default_target = str(info.get("default_target") or "desktop")
    alt_label = "Pair as Desktop (1st PC)" if default_target == "msi" else "Pair as 2nd PC (Laptop / MSI)"
    alt_link = str(info.get("deep_link_desktop") if default_target == "msi" else info.get("deep_link_msi") or deep_link)
    ts_deep_link = str(info["deep_link_tailscale"]) if info.get("deep_link_tailscale") else None
    hostname = html.escape(str(info["hostname"]))
    lan_ip = html.escape(str(info["lan_ip"]))
    ts_ip = html.escape(str(info["tailscale_ip"])) if info.get("tailscale_ip") else None
    port = int(info["port"])
    version = html.escape(str(info.get("version", APP_VERSION)))
    apk_available = bool(info.get("apk_available"))
    suno_ready = bool(info.get("suno_ready"))

    svg_qr = qr_svg.qr_to_svg(pair_url, quiet_zone=4, module_px=7)
    esc_pair_url = html.escape(pair_url, quote=True)
    esc_deep_link = html.escape(deep_link, quote=True)
    esc_alt_link = html.escape(alt_link, quote=True)
    esc_alt_label = html.escape(alt_label)

    if apk_available:
        apk_btn = (
            '<a class="btn btn-primary" href="/download/app.apk">'
            '1. Install Android App (.apk)'
            '</a>'
            '<p class="hint">Android will ask once to allow <strong>Install unknown apps</strong> for your browser.</p>'
        )
    else:
        apk_btn = (
            '<div class="btn btn-disabled">1. Android APK Not Found on This PC</div>'
            '<p class="hint">Place <code>CloneHeroCommandCenter.apk</code> in the <code>app/</code> folder or set <code>CH_BRIDGE_APK_PATH</code>.</p>'
        )

    ts_row = f'<div class="meta-row"><span>Tailscale IP</span><code>{ts_ip}</code></div>' if ts_ip else ""
    suno_status_text = "Ready" if suno_ready else "Starting"
    suno_status_color = "#22c55e" if suno_ready else "#f59e0b"
    suno_row = f'<div class="meta-row"><span>Suno2CH Studio</span><code style="color:{suno_status_color}">{suno_status_text}</code></div>'
    auth_hint = ""
    if info.get("auth_required"):
        if info.get("ticket_active"):
            auth_hint = '<p class="hint" style="color:#86efac">Auth enabled — this QR carries a one-time pairing ticket (never your raw token).</p>'
        else:
            auth_hint = '<p class="hint" style="color:#fcd34d">Auth enabled — open <code>http://localhost:' + str(port) + '/pair</code> on the PC to generate a one-time pairing ticket, or enter your Bridge Token in app Connections.</p>'
    ts_btn = (
        f'<a class="btn btn-outline" href="{html.escape(ts_deep_link, quote=True)}">Connect via Tailscale (works anywhere)</a>'
        if ts_deep_link
        else ""
    )

    return f"""<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>Clone Hero Command Center — Pair Phone</title>
<style>
  :root {{
    --bg: #0f1117;
    --card: #181c26;
    --card2: #232836;
    --text: #f1f5f9;
    --muted: #94a3b8;
    --green: #22c55e;
    --green-dark: #071a0e;
    --sky: #38bdf8;
    --sky-dark: #071824;
    --border: rgba(148, 163, 184, 0.18);
  }}
  * {{ box-sizing: border-box; }}
  body {{
    margin: 0;
    min-height: 100vh;
    background: radial-gradient(circle at top, #182235 0%, var(--bg) 55%);
    color: var(--text);
    font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
    display: flex;
    align-items: center;
    justify-content: center;
    padding: 20px 14px;
  }}
  .wrap {{
    width: 100%;
    max-width: 480px;
    background: var(--card);
    border: 1px solid var(--border);
    border-radius: 20px;
    padding: 24px 20px;
    box-shadow: 0 24px 60px rgba(0, 0, 0, 0.45);
  }}
  .badge {{
    display: inline-block;
    font-size: 12px;
    font-weight: 700;
    letter-spacing: 0.04em;
    color: var(--green);
    background: rgba(34, 197, 94, 0.14);
    border: 1px solid rgba(34, 197, 94, 0.35);
    border-radius: 999px;
    padding: 4px 10px;
    margin-bottom: 10px;
  }}
  h1 {{
    margin: 0 0 6px 0;
    font-size: 22px;
    line-height: 1.25;
  }}
  .sub {{
    margin: 0 0 18px 0;
    color: var(--muted);
    font-size: 14px;
    line-height: 1.45;
  }}
  .qr-box {{
    background: #ffffff;
    border-radius: 16px;
    padding: 14px;
    display: flex;
    justify-content: center;
    align-items: center;
    margin: 0 auto 14px auto;
    max-width: 290px;
  }}
  .qr-box svg {{
    width: 100%;
    height: auto;
    max-width: 260px;
    display: block;
  }}
  .url-row {{
    display: flex;
    gap: 8px;
    margin-bottom: 18px;
  }}
  .url-input {{
    flex: 1;
    min-width: 0;
    background: var(--card2);
    color: var(--text);
    border: 1px solid var(--border);
    border-radius: 10px;
    padding: 10px 12px;
    font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
    font-size: 13px;
  }}
  .btn-copy {{
    background: var(--card2);
    color: var(--text);
    border: 1px solid var(--border);
    border-radius: 10px;
    padding: 10px 14px;
    font-weight: 600;
    font-size: 13px;
    cursor: pointer;
    white-space: nowrap;
  }}
  .btn-copy:hover {{ border-color: var(--sky); color: var(--sky); }}
  .actions {{
    display: flex;
    flex-direction: column;
    gap: 10px;
    margin-bottom: 18px;
  }}
  .btn {{
    display: block;
    width: 100%;
    text-align: center;
    text-decoration: none;
    padding: 14px 16px;
    border-radius: 12px;
    font-weight: 700;
    font-size: 15px;
    transition: transform 0.08s ease, opacity 0.15s ease;
  }}
  .btn:active {{ transform: scale(0.98); }}
  .btn-primary {{
    background: var(--green);
    color: var(--green-dark);
  }}
  .btn-secondary {{
    background: var(--sky);
    color: var(--sky-dark);
  }}
  .btn-outline {{
    background: transparent;
    color: var(--text);
    border: 1px solid var(--border);
    font-size: 13px;
    padding: 10px 14px;
  }}
  .btn-outline:hover {{ border-color: var(--sky); color: var(--sky); }}
  .btn-disabled {{
    background: var(--card2);
    color: var(--muted);
    border: 1px dashed var(--border);
    cursor: not-allowed;
  }}
  .hint {{
    margin: -2px 0 6px 0;
    font-size: 12px;
    color: var(--muted);
    line-height: 1.4;
    text-align: center;
  }}
  .meta {{
    background: rgba(15, 17, 23, 0.55);
    border: 1px solid var(--border);
    border-radius: 12px;
    padding: 12px 14px;
    font-size: 13px;
  }}
  .meta-row {{
    display: flex;
    justify-content: space-between;
    align-items: center;
    padding: 4px 0;
    color: var(--muted);
  }}
  .meta-row code {{
    color: var(--text);
    font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
    font-size: 13px;
  }}
  .steps {{
    margin: 14px 0 0 0;
    padding-left: 18px;
    color: var(--muted);
    font-size: 13px;
    line-height: 1.55;
  }}
</style>
</head>
<body>
  <main class="wrap">
    <div class="badge">CLONE HERO COMMAND CENTER v{version}</div>
    <h1>Pair Your Android Phone</h1>
    <p class="sub">Scan this QR code with your phone camera on the same Wi-Fi to install the app and auto-connect to <strong>{hostname}</strong>.</p>

    <div class="qr-box">{svg_qr}</div>

    <div class="url-row">
      <input id="pairUrl" class="url-input" type="text" readonly value="{esc_pair_url}">
      <button id="copyBtn" class="btn-copy" type="button" onclick="copyPairUrl()">Copy URL</button>
    </div>

    <div class="actions">
      {apk_btn}
      <a class="btn btn-secondary" href="{esc_deep_link}">2. Connect App to This PC</a>
      <a class="btn btn-outline" href="{esc_alt_link}">{esc_alt_label}</a>
      {ts_btn}
      {auth_hint}
      <p class="hint">Already installed? Tap above to auto-pair without typing any IP address.</p>
    </div>

    <div class="meta">
      <div class="meta-row"><span>PC Name</span><code>{hostname}</code></div>
      <div class="meta-row"><span>LAN IP</span><code>{lan_ip}:{port}</code></div>
      {ts_row}
      {suno_row}
    </div>

    <ol class="steps">
      <li>Make sure your phone and PC are on the same Wi-Fi network.</li>
      <li>Scan the QR code above with your phone camera to open this page on your phone.</li>
      <li>Tap <strong>Install Android App</strong>, then tap <strong>Connect App to This PC</strong>.</li>
    </ol>
  </main>
  <script>
    function copyPairUrl() {{
      var el = document.getElementById("pairUrl");
      var btn = document.getElementById("copyBtn");
      el.select();
      el.setSelectionRange(0, 99999);
      if (navigator.clipboard && navigator.clipboard.writeText) {{
        navigator.clipboard.writeText(el.value).then(function() {{
          btn.textContent = "Copied!";
          setTimeout(function() {{ btn.textContent = "Copy URL"; }}, 1800);
        }}).catch(function() {{
          document.execCommand("copy");
          btn.textContent = "Copied!";
          setTimeout(function() {{ btn.textContent = "Copy URL"; }}, 1800);
        }});
      }} else {{
        document.execCommand("copy");
        btn.textContent = "Copied!";
        setTimeout(function() {{ btn.textContent = "Copy URL"; }}, 1800);
      }}
    }}
  </script>
</body>
</html>
"""


# --- All-Songs Smart Union Sync (missing-only, bidirectional, never deletes) ---
MAX_SONG_ZIP_BYTES = 200 * 1024 * 1024
_songs_sync_jobs: dict[str, dict[str, Any]] = {}
_songs_sync_lock = threading.Lock()


def _safe_song_rel_path(rel_path: str) -> Optional[Path]:
    raw = (rel_path or "").replace("\\", "/").strip("/")
    if not raw or ":" in raw or raw.startswith("/"):
        return None
    parts = [p for p in raw.split("/") if p]
    if not parts or any(p in (".", "..") or p.startswith(".") for p in parts):
        return None
    root = SONGS_DIR.resolve()
    target = (root / Path(*parts)).resolve()
    try:
        target.relative_to(root)
    except ValueError:
        return None
    if target == root:
        return None
    return target


def _sync_ledger_path(songs_root: Optional[Path] = None) -> Path:
    root = (songs_root or SONGS_DIR).resolve()
    return root / SYNC_LEDGER_FILENAME


def _load_song_sync_state(songs_root: Optional[Path] = None) -> dict[str, Any]:
    p = _sync_ledger_path(songs_root)
    try:
        if p.is_file():
            data = json.loads(p.read_text(encoding="utf-8"))
            if isinstance(data, dict):
                return {
                    "file_cache": data.get("file_cache") if isinstance(data.get("file_cache"), dict) else {},
                    "tombstones": data.get("tombstones") if isinstance(data.get("tombstones"), dict) else {},
                }
    except Exception as exc:
        log.warning("Failed to load song sync state: %s", exc)
    return {"file_cache": {}, "tombstones": {}}


def _save_song_sync_state(state: dict[str, Any], songs_root: Optional[Path] = None) -> None:
    p = _sync_ledger_path(songs_root)
    try:
        p.parent.mkdir(parents=True, exist_ok=True)
        fd, tmp_path = tempfile.mkstemp(prefix=".chcc_sync_", suffix=".tmp", dir=str(p.parent))
        try:
            with os.fdopen(fd, "w", encoding="utf-8") as f:
                f.write(json.dumps(state, indent=2))
            os.replace(tmp_path, p)
        except Exception:
            if os.path.exists(tmp_path):
                os.remove(tmp_path)
            raise
    except Exception as exc:
        log.warning("Failed to save song sync state: %s", exc)


def _compute_song_digest(song_dir: Path, file_cache: dict[str, Any], root: Path) -> tuple[str, int, float]:
    h = hashlib.sha256()
    total_size = 0
    newest = 0.0
    rel_files: list[tuple[str, Path]] = []
    for f in sorted(song_dir.rglob("*")):
        if not f.is_file():
            continue
        rel = f.relative_to(song_dir)
        if any(part.startswith(".") for part in rel.parts):
            continue
        rel_files.append((rel.as_posix(), f))
    rel_files.sort(key=lambda item: item[0])
    for rel_name, fp in rel_files:
        try:
            st = fp.stat()
        except OSError:
            continue
        total_size += st.st_size
        if st.st_mtime > newest:
            newest = st.st_mtime
        ck = fp.relative_to(root).as_posix()
        cached = file_cache.get(ck)
        if (
            isinstance(cached, list)
            and len(cached) == 3
            and cached[0] == st.st_size
            and cached[1] == st.st_mtime_ns
        ):
            fsha = str(cached[2])
        else:
            fh = hashlib.sha256()
            try:
                with fp.open("rb") as fh_in:
                    for chunk in iter(lambda: fh_in.read(65536), b""):
                        fh.update(chunk)
            except OSError:
                continue
            fsha = fh.hexdigest()
            file_cache[ck] = [st.st_size, st.st_mtime_ns, fsha]
        h.update(rel_name.encode("utf-8"))
        h.update(b"\0")
        h.update(fsha.encode("ascii"))
        h.update(b"\n")
    return h.hexdigest(), total_size, round(newest, 2)


def get_song_tombstones(songs_root: Optional[Path] = None) -> dict[str, dict[str, Any]]:
    with _songs_sync_lock:
        state = _load_song_sync_state(songs_root)
        return dict(state.get("tombstones") or {})


def record_song_tombstone(
    rel_path: str,
    deleted_at: Optional[float] = None,
    deleted_sha256: str = "",
    songs_root: Optional[Path] = None,
) -> None:
    clean = (rel_path or "").replace("\\", "/").strip("/")
    if not clean:
        return
    ts = float(deleted_at) if deleted_at is not None else time.time()
    with _songs_sync_lock:
        state = _load_song_sync_state(songs_root)
        tombs = state.setdefault("tombstones", {})
        prev = tombs.get(clean)
        if isinstance(prev, dict) and float(prev.get("deleted_at") or 0.0) > ts:
            return
        tombs[clean] = {"deleted_at": round(ts, 2), "deleted_sha256": str(deleted_sha256 or "")}
        _save_song_sync_state(state, songs_root)


def _clear_song_tombstone(rel_path: str, songs_root: Optional[Path] = None) -> None:
    clean = (rel_path or "").replace("\\", "/").strip("/")
    if not clean:
        return
    with _songs_sync_lock:
        state = _load_song_sync_state(songs_root)
        if clean in state.get("tombstones", {}):
            state["tombstones"].pop(clean, None)
            _save_song_sync_state(state, songs_root)


def _tombstone_matches_song(tomb: dict[str, Any], song_meta: dict[str, Any]) -> bool:
    t_at = float(tomb.get("deleted_at") or 0.0)
    t_sha = str(tomb.get("deleted_sha256") or "")
    s_at = float(song_meta.get("mtime") or 0.0)
    s_sha = str(song_meta.get("sha256") or "")
    if t_sha and s_sha and t_sha == s_sha:
        return True
    if s_at <= t_at + 1.0:
        return True
    return False


def delete_local_song_with_tombstone(
    rel_path: str,
    deleted_at: Optional[float] = None,
    deleted_sha256: str = "",
) -> dict[str, Any]:
    target = _safe_song_rel_path(rel_path)
    if target is None:
        return {"ok": False, "error": "Invalid song path"}
    clean_rel = target.relative_to(SONGS_DIR.resolve()).as_posix()
    ts = float(deleted_at) if deleted_at is not None else time.time()
    with _songs_sync_lock:
        state = _load_song_sync_state()
        file_cache = state.get("file_cache", {})
        if target.is_dir():
            local_sha, local_size, local_mtime = _compute_song_digest(target, file_cache, SONGS_DIR.resolve())
            local_meta = {"sha256": local_sha, "size": local_size, "mtime": local_mtime}
            if deleted_at is not None and not _tombstone_matches_song({"deleted_at": ts, "deleted_sha256": deleted_sha256}, local_meta):
                # Song was modified after the deletion with new content — preserve newer copy and clear tombstone.
                state.get("tombstones", {}).pop(clean_rel, None)
                _save_song_sync_state(state)
                return {"ok": True, "status": "kept_newer", "path": clean_rel, "sha256": local_sha}
            shutil.rmtree(target)
            invalidate_song_cache()
            state.setdefault("tombstones", {})[clean_rel] = {
                "deleted_at": round(ts, 2),
                "deleted_sha256": str(deleted_sha256 or local_sha),
            }
            _save_song_sync_state(state)
            return {"ok": True, "status": "deleted", "path": clean_rel, "sha256": str(deleted_sha256 or local_sha)}
        else:
            tombs = state.setdefault("tombstones", {})
            prev = tombs.get(clean_rel)
            if not (isinstance(prev, dict) and float(prev.get("deleted_at") or 0.0) > ts):
                tombs[clean_rel] = {"deleted_at": round(ts, 2), "deleted_sha256": str(deleted_sha256 or "")}
            _save_song_sync_state(state)
            return {"ok": True, "status": "already_absent", "path": clean_rel}


def _list_all_songs(songs_root: Optional[Path] = None) -> dict[str, dict[str, Any]]:
    """Return {rel_posix_path: {size, mtime, sha256}} for every song folder under songs_root."""
    root = (songs_root or SONGS_DIR).resolve()
    out: dict[str, dict[str, Any]] = {}
    if not root.is_dir():
        return out
    with _songs_sync_lock:
        state = _load_song_sync_state(root)
        file_cache: dict[str, Any] = dict(state.get("file_cache") or {})
        tombs: dict[str, Any] = dict(state.get("tombstones") or {})
        orig_cache_json = json.dumps(file_cache, sort_keys=True)
        tombs_changed = False
        for dirpath, dirnames, filenames in os.walk(root):
            dirnames[:] = [d for d in dirnames if not d.startswith(".")]
            low_files = {f.lower() for f in filenames if not f.startswith(".")}
            is_song = ("notes.chart" in low_files) or ("notes.mid" in low_files) or any(f.endswith(".sng") for f in low_files)
            if is_song:
                dp = Path(dirpath)
                try:
                    rel = dp.relative_to(root).as_posix()
                except ValueError:
                    continue
                sha, total_size, newest = _compute_song_digest(dp, file_cache, root)
                meta = {"size": total_size, "mtime": newest, "sha256": sha}
                out[rel] = meta
                if rel in tombs and not _tombstone_matches_song(tombs[rel], meta):
                    tombs.pop(rel, None)
                    tombs_changed = True
                dirnames[:] = []  # don't descend inside a song folder
        if tombs_changed or json.dumps(file_cache, sort_keys=True) != orig_cache_json:
            state["file_cache"] = file_cache
            state["tombstones"] = tombs
            _save_song_sync_state(state, root)
    return out


def _zip_song_folder(rel_path: str) -> Optional[bytes]:
    target = _safe_song_rel_path(rel_path)
    if target is None or not target.is_dir():
        return None
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w", zipfile.ZIP_DEFLATED) as z:
        for f in sorted(target.rglob("*")):
            if not f.is_file():
                continue
            rel = f.relative_to(target)
            if any(part.startswith(".") for part in rel.parts):
                continue
            z.write(f, rel.as_posix())
    return buf.getvalue()


def _backup_song_dir(src: Path, rel_path: str, bucket: str = "songs") -> None:
    try:
        ts = time.strftime("%Y%m%d_%H%M%S")
        slug = re.sub(r"[^A-Za-z0-9._-]+", "_", rel_path).strip("_")[:64] or "song"
        bdir = SYNC_BACKUPS_DIR / bucket / f"{ts}_{slug}_{secrets.token_hex(2)}"
        bdir.parent.mkdir(parents=True, exist_ok=True)
        shutil.copytree(src, bdir, dirs_exist_ok=True)
    except Exception as exc:
        log.warning("Failed to backup replaced song %s: %s", rel_path, exc)


def _extract_song_folder_zip(rel_path: str, data: bytes, backup_existing: bool = True) -> dict[str, Any]:
    dest = _safe_song_rel_path(rel_path)
    if dest is None:
        return {"ok": False, "error": "Invalid song path"}
    try:
        zf = zipfile.ZipFile(io.BytesIO(data))
    except zipfile.BadZipFile:
        return {"ok": False, "error": "Invalid zip"}
    with zf as z:
        infos = [i for i in z.infolist() if not i.filename.endswith("/")]
        if not infos:
            return {"ok": False, "error": "Empty zip"}
        if len(infos) > MAX_ZIP_ENTRIES:
            return {"ok": False, "error": "Zip contains too many files"}
        for info in infos:
            if _is_zip_symlink(info):
                return {"ok": False, "error": f"Symlink not allowed: {info.filename}"}
        dest.parent.mkdir(parents=True, exist_ok=True)
        tmp = dest.parent / f".incoming_{int(time.time() * 1000)}_{os.getpid()}_{secrets.token_hex(3)}"
        tmp.mkdir(parents=True, exist_ok=True)
        total = 0
        try:
            for info in infos:
                n = info.filename
                norm = n.replace("\\", "/").lstrip("/")
                parts = Path(norm).parts
                if not parts or ".." in parts or ":" in norm or any(p.startswith(".") for p in parts):
                    return {"ok": False, "error": f"Unsafe path in zip: {n}"}
                out_path = (tmp / Path(*parts)).resolve()
                try:
                    out_path.relative_to(tmp.resolve())
                except ValueError:
                    return {"ok": False, "error": f"Unsafe path in zip: {n}"}
                out_path.parent.mkdir(parents=True, exist_ok=True)
                with z.open(info) as src, open(out_path, "wb") as dst:
                    while True:
                        chunk = src.read(256 * 1024)
                        if not chunk:
                            break
                        total += len(chunk)
                        if total > MAX_SONG_ZIP_BYTES:
                            return {"ok": False, "error": "Song exceeds size limit"}
                        dst.write(chunk)
                # Preserve archived mtime when valid so subsequent diffs converge cleanly.
                try:
                    if info.date_time and info.date_time[0] >= 1980:
                        mt = time.mktime((*info.date_time, 0, 0, -1))
                        os.utime(out_path, (mt, mt))
                except Exception:
                    pass
            clean_rel = dest.relative_to(SONGS_DIR.resolve()).as_posix()
            with _songs_sync_lock:
                backup_old: Optional[Path] = None
                if dest.exists():
                    if backup_existing:
                        _backup_song_dir(dest, clean_rel, bucket="songs")
                    # Preserve .takes history on existing song folders during updates
                    old_takes = dest / ".takes"
                    if old_takes.is_dir() and not (tmp / ".takes").exists():
                        shutil.copytree(old_takes, tmp / ".takes")
                    backup_old = dest.parent / f".replace_{secrets.token_hex(4)}"
                    os.replace(dest, backup_old)
                try:
                    os.replace(tmp, dest)
                except Exception:
                    if backup_old is not None and backup_old.exists() and not dest.exists():
                        os.replace(backup_old, dest)
                    raise
                if backup_old is not None and backup_old.exists():
                    shutil.rmtree(backup_old, ignore_errors=True)
            _clear_song_tombstone(clean_rel)
            invalidate_song_cache()
            return {"ok": True, "path": clean_rel, "bytes": total}
        finally:
            if tmp.exists():
                shutil.rmtree(tmp, ignore_errors=True)


def _list_phone_songs(phone: str) -> Optional[set[str]]:
    adb = _find_adb_exe()
    if not adb or not adb_is_connected(phone):
        return None
    try:
        cmd = (
            f"find {shlex.quote(REMOTE_CH_DIR + '/Songs')} -type f "
            "\\( -iname 'notes.chart' -o -iname 'notes.mid' -o -iname '*.sng' \\) 2>/dev/null"
        )
        res = _run_hidden([str(adb), "-s", phone, "shell", cmd], timeout=25.0)
        if res.returncode != 0 and not (res.stdout or "").strip():
            return set()
        prefix = (REMOTE_CH_DIR + "/Songs/").lower()
        found: set[str] = set()
        for line in (res.stdout or "").splitlines():
            p = line.strip().replace("\\", "/")
            if not p or "/" not in p:
                continue
            parent = p.rsplit("/", 1)[0]
            if parent.lower().startswith(prefix):
                rel = parent[len(prefix):].strip("/")
                if rel and not any(part.startswith(".") for part in rel.split("/")):
                    found.add(rel)
        return found
    except Exception:
        return None


def _push_song_to_phone(phone: str, rel_path: str) -> bool:
    adb = _find_adb_exe()
    target = _safe_song_rel_path(rel_path)
    if not adb or target is None or not target.is_dir():
        return False
    remote_dir = f"{REMOTE_CH_DIR}/Songs/{rel_path}"
    try:
        _run_hidden([str(adb), "-s", phone, "shell", f"mkdir -p {shlex.quote(remote_dir)}"], timeout=15.0)
        for f in sorted(target.iterdir()):
            if f.is_file() and not f.name.startswith("."):
                r = _run_hidden([str(adb), "-s", phone, "push", str(f), f"{remote_dir}/{f.name}"], timeout=120.0)
                if r.returncode != 0:
                    return False
        return True
    except Exception:
        return False


def _delete_song_on_phone(phone: str, rel_path: str) -> bool:
    adb = _find_adb_exe()
    target = _safe_song_rel_path(rel_path)
    if not adb or target is None:
        return False
    clean_rel = target.relative_to(SONGS_DIR.resolve()).as_posix()
    remote_dir = f"{REMOTE_CH_DIR}/Songs/{clean_rel}"
    try:
        r = _run_hidden([str(adb), "-s", phone, "shell", f"rm -rf {shlex.quote(remote_dir)}"], timeout=20.0)
        return r.returncode == 0
    except Exception:
        return False


def _run_songs_diff_job(job_id: str, peer_url: str, push_phone: bool, phone: str) -> None:
    def update(status: str, pct: int, message: str, **extra: Any) -> None:
        with _songs_sync_lock:
            j = _songs_sync_jobs.setdefault(job_id, {})
            j.update({"status": status, "pct": pct, "message": message, **extra})

    try:
        update("running", 5, "Scanning songs...")
        local_songs = _list_all_songs()
        local_tombs = get_song_tombstones()
        pushed = 0
        pulled = 0
        deleted_local = 0
        deleted_peer = 0
        phone_pushed = 0
        phone_deleted = 0
        conflicts: list[str] = []
        errors: list[str] = []
        updated_for_phone: set[str] = set()
        merged_tombs: dict[str, dict[str, Any]] = dict(local_tombs)
        auth_hdr = _auth_headers()

        if peer_url:
            p_base = peer_url.rstrip("/")
            try:
                req_m = urllib.request.Request(f"{p_base}/sync/songs-manifest", headers=auth_hdr, method="GET")
                with urllib.request.urlopen(req_m, timeout=20) as r:
                    p_data = json.loads(r.read().decode("utf-8") or "{}")
                peer_songs: Optional[dict[str, dict[str, Any]]] = p_data.get("songs") or {}
                peer_tombs: dict[str, dict[str, Any]] = p_data.get("tombstones") or {}
            except Exception as exc:
                errors.append(f"Peer unreachable ({exc})")
                peer_songs = None
                peer_tombs = {}

            if peer_songs is not None:
                # Merge tombstones (newest deleted_at wins per path)
                for rel, pt in peer_tombs.items():
                    if not isinstance(pt, dict):
                        continue
                    lt = merged_tombs.get(rel)
                    if lt is None or float(pt.get("deleted_at") or 0.0) > float(lt.get("deleted_at") or 0.0):
                        merged_tombs[rel] = pt
                        record_song_tombstone(rel, pt.get("deleted_at"), str(pt.get("deleted_sha256") or ""))

                # Apply tombstones locally & propagate to peer so deleted songs never resurrect
                to_push: list[str] = []
                to_pull: list[str] = []
                to_delete_peer: list[tuple[str, dict[str, Any]]] = []

                all_rels = sorted(set(local_songs.keys()) | set(peer_songs.keys()) | set(merged_tombs.keys()))
                for rel in all_rels:
                    lmeta = local_songs.get(rel)
                    pmeta = peer_songs.get(rel)
                    tomb = merged_tombs.get(rel)

                    if tomb is not None:
                        l_tomb = lmeta is not None and _tombstone_matches_song(tomb, lmeta)
                        p_tomb = pmeta is not None and _tombstone_matches_song(tomb, pmeta)
                        if l_tomb:
                            dres = delete_local_song_with_tombstone(rel, tomb.get("deleted_at"), str(tomb.get("deleted_sha256") or ""))
                            if dres.get("status") == "deleted":
                                deleted_local += 1
                            lmeta = None
                        if p_tomb:
                            to_delete_peer.append((rel, tomb))
                            pmeta = None
                        elif pmeta is None and rel not in peer_tombs:
                            to_delete_peer.append((rel, tomb))

                    if lmeta is not None and pmeta is None:
                        to_push.append(rel)
                    elif pmeta is not None and lmeta is None:
                        to_pull.append(rel)
                    elif lmeta is not None and pmeta is not None:
                        l_sha = str(lmeta.get("sha256") or "")
                        p_sha = str(pmeta.get("sha256") or "")
                        if l_sha and p_sha and l_sha != p_sha:
                            l_mt = float(lmeta.get("mtime") or 0.0)
                            p_mt = float(pmeta.get("mtime") or 0.0)
                            if l_mt > p_mt + 1.0:
                                to_push.append(rel)
                                updated_for_phone.add(rel)
                            elif p_mt > l_mt + 1.0:
                                to_pull.append(rel)
                                updated_for_phone.add(rel)
                            else:
                                # Concurrent edit within 1s — deterministically converge while preserving loser backup!
                                if p_sha > l_sha:
                                    to_pull.append(rel)
                                    updated_for_phone.add(rel)
                                else:
                                    to_push.append(rel)
                                    updated_for_phone.add(rel)
                                conflicts.append(f"conflict:{rel}")

                total = max(1, len(to_push) + len(to_pull) + len(to_delete_peer))
                done = 0

                for rel, tomb in to_delete_peer:
                    done += 1
                    update("running", min(80, int(10 + 70 * done / total)), f"Removing deleted {rel.rsplit('/', 1)[-1]} ({done}/{total})")
                    try:
                        payload = json.dumps({
                            "path": rel,
                            "deleted_at": tomb.get("deleted_at"),
                            "deleted_sha256": tomb.get("deleted_sha256", ""),
                        }).encode("utf-8")
                        req = urllib.request.Request(
                            f"{p_base}/sync/song-delete",
                            data=payload,
                            headers={"Content-Type": "application/json", **auth_hdr},
                            method="POST",
                        )
                        with urllib.request.urlopen(req, timeout=30) as r:
                            resp = json.loads(r.read().decode("utf-8") or "{}")
                        if resp.get("ok"):
                            if resp.get("status") == "deleted":
                                deleted_peer += 1
                        else:
                            errors.append(f"delete_peer:{rel}")
                    except Exception:
                        errors.append(f"delete_peer:{rel}")

                for rel in to_push:
                    done += 1
                    update("running", min(80, int(10 + 70 * done / total)), f"Sending {rel.rsplit('/', 1)[-1]} ({done}/{total})")
                    zbytes = _zip_song_folder(rel)
                    if not zbytes:
                        errors.append(f"zip:{rel}")
                        continue
                    try:
                        req = urllib.request.Request(
                            f"{p_base}/sync/song-import?path={quote(rel, safe='')}",
                            data=zbytes,
                            headers={"Content-Type": "application/zip", **auth_hdr},
                            method="POST",
                        )
                        with urllib.request.urlopen(req, timeout=180) as r:
                            resp = json.loads(r.read().decode("utf-8") or "{}")
                        if resp.get("ok"):
                            pushed += 1
                        else:
                            errors.append(f"push:{rel}")
                    except Exception:
                        errors.append(f"push:{rel}")

                for rel in to_pull:
                    done += 1
                    update("running", min(80, int(10 + 70 * done / total)), f"Getting {rel.rsplit('/', 1)[-1]} ({done}/{total})")
                    try:
                        req_z = urllib.request.Request(
                            f"{p_base}/sync/song-zip?path={quote(rel, safe='')}",
                            headers=auth_hdr,
                            method="GET",
                        )
                        with urllib.request.urlopen(req_z, timeout=180) as r:
                            zbytes = r.read()
                        resp = _extract_song_folder_zip(rel, zbytes, backup_existing=True)
                        if resp.get("ok"):
                            pulled += 1
                        else:
                            errors.append(f"pull:{rel}")
                    except Exception:
                        errors.append(f"pull:{rel}")

                if pushed or pulled or deleted_local or deleted_peer:
                    invalidate_song_cache()
                    local_songs = _list_all_songs()
                    merged_tombs = get_song_tombstones()

        local_set = set(local_songs.keys())
        phone_status = "skipped"
        if push_phone:
            if not phone or not adb_is_connected(phone):
                phone_status = "offline"
                errors.append("phone:offline")
            else:
                update("running", 85, "Checking phone songs...")
                phone_set = _list_phone_songs(phone)
                if phone_set is None:
                    phone_status = "offline"
                    errors.append("phone:list_failed")
                else:
                    phone_status = "ok"
                    # Delete tombstoned songs on phone that weren't recreated locally
                    phone_tomb_del = sorted((phone_set & set(merged_tombs.keys())) - local_set)
                    for rel in phone_tomb_del:
                        if _delete_song_on_phone(phone, rel):
                            phone_deleted += 1
                        else:
                            errors.append(f"phone_del:{rel}")
                    # Push missing or updated Suno Originals to phone (skip multi-GB PC custom packs over wireless ADB)
                    suno_local = {r for r in local_set if r.startswith("Suno Originals/")}
                    missing_phone = sorted((suno_local - phone_set) | (updated_for_phone & suno_local))
                    for idx, rel in enumerate(missing_phone, 1):
                        update("running", min(98, int(85 + 13 * idx / max(1, len(missing_phone)))), f"Phone {idx}/{len(missing_phone)}: {rel.rsplit('/', 1)[-1]}")
                        if _push_song_to_phone(phone, rel):
                            phone_pushed += 1
                        else:
                            errors.append(f"phone:{rel}")

        parts = []
        if pushed:
            parts.append(f"+{pushed} to peer")
        if pulled:
            parts.append(f"+{pulled} from peer")
        if deleted_peer:
            parts.append(f"-{deleted_peer} peer")
        if deleted_local:
            parts.append(f"-{deleted_local} local")
        if phone_pushed:
            parts.append(f"+{phone_pushed} to phone")
        if phone_deleted:
            parts.append(f"-{phone_deleted} phone")
        if conflicts:
            parts.append(f"{len(conflicts)} conflict(s) backed up")
        summary = ", ".join(parts) if parts else "All songs in sync"
        if errors:
            summary += f" ({len(errors)} err)"
        update(
            "done",
            100,
            summary,
            ok=(len(errors) == 0),
            partial=(len(errors) > 0),
            pushed=pushed,
            pulled=pulled,
            deleted_local=deleted_local,
            deleted_peer=deleted_peer,
            phone_pushed=phone_pushed,
            phone_deleted=phone_deleted,
            phone_status=phone_status,
            conflicts=conflicts[:10],
            errors=errors[:10],
        )
    except Exception as exc:
        update("error", 0, str(exc)[:200], ok=False, partial=False)


_POST_ONLY_PATHS = {
    "/start",
    "/stop",
    "/sync-wii",
    "/open-controls",
    "/pc/start",
    "/pc/stop",
    "/pc/restart",
    "/pc/self-update",
    "/pc/open-controls",
    "/adb/auto-connect",
    "/adb/pair",
    "/api/pair-exchange",
    "/sync/songs-diff",
    "/sync/song-import",
    "/sync/song-delete",
    "/sync/apply-bundle",
    "/sync/push-peer",
}


class BridgeHandler(BaseHTTPRequestHandler):
    def log_message(self, format: str, *args: Any) -> None:
        msg = format % args
        msg = re.sub(r"((?:ticket|token)=)[^&\s\"]+", r"\1<REDACTED>", msg, flags=re.IGNORECASE)
        log.info("%s - %s", self.address_string(), msg)

    def _apply_cors_headers(self) -> None:
        origin = (self.headers.get("Origin") or "").strip().rstrip("/")
        if origin and origin in _allowed_cors_origins():
            self.send_header("Access-Control-Allow-Origin", origin)
            self.send_header("Vary", "Origin")

    def _send_json(self, code: int, payload: dict[str, Any]) -> None:
        raw = json.dumps(payload).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(raw)))
        self._apply_cors_headers()
        self.end_headers()
        if self.command != "HEAD":
            try:
                self.wfile.write(raw)
            except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError, OSError):
                pass

    def _send_bytes(self, code: int, content_type: str, data: bytes) -> None:
        self.send_response(code)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(data)))
        self._apply_cors_headers()
        self.end_headers()
        if self.command != "HEAD":
            try:
                self.wfile.write(data)
            except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError, OSError):
                pass

    def _authorized(self) -> bool:
        expected = get_bridge_token()
        if not expected:
            return True
        auth = (self.headers.get("Authorization") or "").strip()
        provided = ""
        if auth.lower().startswith("bearer "):
            provided = auth[7:].strip()
        if not provided:
            provided = (self.headers.get("X-Bridge-Token") or "").strip()
        if provided and hmac.compare_digest(provided, expected):
            return True
        self._send_json(401, {"ok": False, "error": "Unauthorized"})
        return False

    def _read_raw_body_checked(self, max_len: int = 65536) -> tuple[Optional[bytes], int, str]:
        chunked = "chunked" in (self.headers.get("Transfer-Encoding") or "").lower()
        if chunked:
            try:
                return _read_chunked_body(self.rfile, max_len), 0, ""
            except ValueError as exc:
                self.close_connection = True
                if str(exc) == "too_large":
                    return None, 413, "Payload too large"
                return None, 400, f"Malformed chunked body: {exc}"
        try:
            length = int(self.headers.get("Content-Length") or "0")
        except ValueError:
            self.close_connection = True
            return None, 400, "Invalid Content-Length header"
        if length < 0:
            self.close_connection = True
            return None, 400, "Invalid Content-Length header"
        if length > max_len:
            self.close_connection = True
            return None, 413, "Payload too large"
        if length == 0:
            return b"", 0, ""
        out = bytearray()
        remaining = length
        while remaining > 0:
            chunk = self.rfile.read(min(remaining, 256 * 1024))
            if not chunk:
                self.close_connection = True
                return None, 400, "Incomplete request body"
            out += chunk
            remaining -= len(chunk)
        return bytes(out), 0, ""

    def _read_raw_body(self, max_len: int = 65536) -> Optional[bytes]:
        raw, status, _ = self._read_raw_body_checked(max_len)
        return raw if status == 0 else None

    def _read_json_body_checked(self) -> Optional[dict[str, Any]]:
        raw, status, err = self._read_raw_body_checked(65536)
        if status != 0 or raw is None:
            self._send_json(status or 400, {"ok": False, "error": err or "Invalid request body"})
            return None
        if not raw:
            return {}
        try:
            data = json.loads(raw.decode("utf-8"))
        except Exception:
            self._send_json(400, {"ok": False, "error": "Invalid JSON body"})
            return None
        if not isinstance(data, dict):
            self._send_json(400, {"ok": False, "error": "JSON body must be an object"})
            return None
        return data

    def do_HEAD(self) -> None:
        parsed = urlparse(self.path)
        if parsed.path == "/pair":
            self.send_response(200)
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            return
        if parsed.path == "/download/app.apk":
            apk_path = get_apk_path()
            if apk_path is None or not apk_path.is_file():
                self._send_json(404, {"ok": False, "error": "CloneHeroCommandCenter.apk not found on this PC"})
                return
            self.send_response(200)
            self.send_header("Content-Type", "application/vnd.android.package-archive")
            self.send_header("Content-Length", str(apk_path.stat().st_size))
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            return
        if not self._authorized():
            return
        if _is_suno_path(parsed.path):
            proxy_suno(self, "HEAD")
            return
        if parsed.path == "/status":
            self._send_json(200, build_status(parse_qs(parsed.query).get("phone", [None])[0]))
            return
        if parsed.path in _POST_ONLY_PATHS:
            self._send_json(405, {"ok": False, "error": "Method not allowed"})
            return
        self._send_json(404, {"ok": False, "error": "Not found"})

    def do_DELETE(self) -> None:
        if not self._authorized():
            return
        if _is_suno_path(urlparse(self.path).path):
            proxy_suno(self, "DELETE")
            return
        self._send_json(404, {"ok": False, "error": "Not found"})

    def do_OPTIONS(self) -> None:
        self.send_response(204)
        self._apply_cors_headers()
        self.send_header("Access-Control-Allow-Methods", "GET, HEAD, POST, DELETE, OPTIONS")
        self.send_header("Access-Control-Allow-Headers", "Content-Type, Authorization, X-Bridge-Token")
        self.end_headers()

    def do_GET(self) -> None:
        parsed = urlparse(self.path)
        qs = parse_qs(parsed.query)
        req_phone = qs.get("phone", [None])[0]

        # Public QR pairing page & APK download only (never exposes raw auth token)
        if parsed.path == "/pair":
            port = self.server.server_address[1] if hasattr(self, "server") and self.server else PORT
            ticket = ""
            if get_bridge_token():
                client_ip = self.client_address[0] if self.client_address else ""
                if _is_loopback_ip(client_ip):
                    ticket = mint_pair_ticket()
                else:
                    cand = (qs.get("ticket", [""])[0] or "").strip()
                    if is_valid_pair_ticket(cand):
                        ticket = cand
            html_body = render_pair_html(build_pair_info(port=port, ticket=ticket)).encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.send_header("Content-Length", str(len(html_body)))
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            try:
                self.wfile.write(html_body)
            except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError, OSError):
                pass
            return

        if parsed.path == "/download/app.apk":
            apk_path = get_apk_path()
            if apk_path is None or not apk_path.is_file():
                self._send_json(404, {"ok": False, "error": "CloneHeroCommandCenter.apk not found on this PC"})
                return
            data = apk_path.read_bytes()
            self.send_response(200)
            self.send_header("Content-Type", "application/vnd.android.package-archive")
            self.send_header("Content-Disposition", 'attachment; filename="CloneHeroCommandCenter.apk"')
            self.send_header("Content-Length", str(len(data)))
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            try:
                self.wfile.write(data)
            except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError, OSError):
                pass
            return

        if not self._authorized():
            return

        if _is_suno_path(parsed.path):
            proxy_suno(self, "GET")
            return

        if parsed.path in _POST_ONLY_PATHS:
            self._send_json(405, {"ok": False, "error": "Method not allowed; use POST"})
            return

        # --- Authenticated Pair Info ---
        if parsed.path == "/api/pair-info":
            port = self.server.server_address[1] if hasattr(self, "server") and self.server else PORT
            self._send_json(200, build_pair_info(port=port))
            return

        # --- Phone Bridge endpoints ---
        if parsed.path == "/status":
            self._send_json(200, build_status(req_phone))
            return

        if parsed.path == "/calibration":
            target = get_target_phone(req_phone)
            cal = read_calibration(target, use_cache=False)
            if cal is None:
                self._send_json(503, {"ok": False, "error": "Could not read settings.ini via adb", "adb_target": target})
            else:
                self._send_json(200, {"ok": True, "adb_target": target, **cal})
            return

        # --- Native PC HDMI endpoints ---
        if parsed.path == "/pc/status":
            self._send_json(200, build_pc_status())
            return

        if parsed.path == "/pc/calibration":
            cal = read_pc_calibration()
            self._send_json(200, {"ok": True, "hostname": socket.gethostname(), **cal})
            return

        # --- Cross-Device Sync endpoints ---
        if parsed.path == "/sync/manifest":
            self._send_json(200, build_sync_manifest(req_phone))
            return

        if parsed.path == "/sync/bundle":
            bundle = create_sync_bundle_bytes()
            self._send_bytes(200, "application/zip", bundle)
            return

        if parsed.path == "/sync/songs-manifest":
            songs_map = _list_all_songs()
            self._send_json(
                200,
                {
                    "ok": True,
                    "hostname": socket.gethostname(),
                    "song_count": len(songs_map),
                    "songs": songs_map,
                    "tombstones": get_song_tombstones(),
                },
            )
            return

        if parsed.path == "/sync/song-zip":
            rel = qs.get("path", [""])[0]
            zbytes = _zip_song_folder(rel)
            if zbytes is None:
                self._send_json(404, {"ok": False, "error": "Song not found or invalid path"})
                return
            self._send_bytes(200, "application/zip", zbytes)
            return

        if parsed.path.startswith("/sync/songs-job/"):
            jid = parsed.path.rsplit("/", 1)[-1]
            with _songs_sync_lock:
                job = dict(_songs_sync_jobs[jid]) if jid in _songs_sync_jobs else None
            if not job:
                self._send_json(404, {"ok": False, "error": "Job not found"})
                return
            self._send_json(200, {"ok": bool(job.get("ok", True)) if job.get("status") == "done" else (job.get("status") != "error"), "job_id": jid, **job})
            return

        if parsed.path == "/sync/songs-status":
            local_count = count_local_songs(use_cache=False)
            phone_count = count_phone_songs(get_target_phone(req_phone)) if req_phone else None
            self._send_json(
                200,
                {
                    "ok": True,
                    "hostname": socket.gethostname(),
                    "songs_dir": str(SONGS_DIR),
                    "song_count": local_count,
                    "phone_song_count": phone_count,
                },
            )
            return

        self._send_json(404, {"ok": False, "error": "Not found"})

    def do_POST(self) -> None:
        parsed = urlparse(self.path)

        # One-time pairing ticket exchange (exempt from bearer auth because it issues the token via opaque QR ticket)
        if parsed.path == "/api/pair-exchange":
            body = self._read_json_body_checked()
            if body is None:
                return
            expected = get_bridge_token()
            if not expected:
                self._send_json(200, {"ok": True, "auth_required": False, "token": ""})
                return
            ticket = str(body.get("ticket") or "").strip()
            if not consume_pair_ticket(ticket):
                self._send_json(401, {"ok": False, "error": "Invalid or expired pairing ticket"})
                return
            self.send_response(200)
            raw = json.dumps({"ok": True, "auth_required": True, "token": expected}).encode("utf-8")
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(raw)))
            self.send_header("Cache-Control", "no-store")
            self._apply_cors_headers()
            self.end_headers()
            try:
                self.wfile.write(raw)
            except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError, OSError):
                pass
            return

        if not self._authorized():
            return
        if _is_suno_path(parsed.path):
            proxy_suno(self, "POST")
            return

        # Raw binary ZIP endpoints (kept separate from JSON body parsing)
        if parsed.path == "/sync/song-import":
            qs = parse_qs(parsed.query)
            rel = qs.get("path", [""])[0] or (self.headers.get("X-Song-Rel-Path") or "")
            raw, status, err = self._read_raw_body_checked(MAX_SONG_ZIP_BYTES)
            if status != 0 or raw is None:
                self._send_json(status or 413, {"ok": False, "error": err or "Song zip too large"})
                return
            if not raw:
                self._send_json(400, {"ok": False, "error": "Empty song zip body"})
                return
            res = _extract_song_folder_zip(rel, raw, backup_existing=True)
            self._send_json(200 if res.get("ok") else 400, res)
            return

        if parsed.path == "/sync/apply-bundle":
            ctype = (self.headers.get("Content-Type") or "").lower()
            raw, status, err = self._read_raw_body_checked(MAX_BUNDLE_BYTES)
            if status != 0 or raw is None:
                self._send_json(status or 413, {"ok": False, "error": err or "Bundle too large or invalid Content-Length"})
                return
            if not raw:
                self._send_json(400, {"ok": False, "error": "Empty bundle body"})
                return
            if "application/json" in ctype:
                try:
                    obj = json.loads(raw.decode("utf-8"))
                    raw = base64.b64decode(obj["bundle_b64"])
                except Exception as exc:
                    self._send_json(400, {"ok": False, "error": f"Invalid JSON bundle: {exc}"})
                    return
            res = apply_sync_bundle_bytes(raw)
            self._send_json(200 if res.get("ok") else 400, res)
            return

        body = self._read_json_body_checked()
        if body is None:
            return
        req_phone = body.get("phone") if isinstance(body.get("phone"), str) else None

        if parsed.path == "/sync/songs-diff":
            peer_url = str(body.get("peer_url") or "").strip()
            push_phone = bool(body.get("push_phone", False))
            phone = get_target_phone(req_phone)
            job_id = f"songs_{int(time.time() * 1000)}_{os.getpid()}_{secrets.token_hex(2)}"
            with _songs_sync_lock:
                if len(_songs_sync_jobs) >= 100:
                    done_ids = [k for k, v in _songs_sync_jobs.items() if v.get("status") in ("done", "error")]
                    for k in done_ids[: max(1, len(_songs_sync_jobs) - 99)]:
                        _songs_sync_jobs.pop(k, None)
                _songs_sync_jobs[job_id] = {"status": "queued", "pct": 0, "message": "Queued..."}
            threading.Thread(
                target=_run_songs_diff_job,
                args=(job_id, peer_url, push_phone, phone),
                daemon=True,
            ).start()
            self._send_json(200, {"ok": True, "job_id": job_id})
            return

        if parsed.path == "/sync/song-delete":
            rel = str(body.get("path") or "").strip()
            deleted_at = body.get("deleted_at")
            try:
                ts_val = float(deleted_at) if deleted_at is not None else None
            except (TypeError, ValueError):
                ts_val = None
            deleted_sha = str(body.get("deleted_sha256") or "").strip()
            res = delete_local_song_with_tombstone(rel, deleted_at=ts_val, deleted_sha256=deleted_sha)
            self._send_json(200 if res.get("ok") else 400, res)
            return

        # --- Phone Bridge endpoints ---
        if parsed.path == "/start":
            target = get_target_phone(req_phone)
            self._send_json(200, start_bridge(target))
            return

        if parsed.path == "/stop":
            target = get_target_phone(req_phone)
            stop_scrcpy()
            if body.get("stop_wiitarthing") is True and os.name == "nt":
                try:
                    _run_hidden(["taskkill", "/F", "/IM", "WiitarThing.exe"], timeout=5.0)
                except Exception:
                    pass
            st = build_status(target)
            st["message"] = "Stopped scrcpy bridge"
            self._send_json(200, st)
            return

        if parsed.path == "/sync-wii":
            self._send_json(200, trigger_wii_sync())
            return

        if parsed.path == "/open-controls":
            target = get_target_phone(req_phone)
            try:
                delay_sec = float(body.get("delay_sec", 3.0))
            except (TypeError, ValueError):
                delay_sec = 3.0
            delay_sec = max(0.0, min(15.0, delay_sec))
            threading.Thread(target=send_space_keyevent, args=(target, delay_sec), daemon=True).start()
            self._send_json(
                200,
                {
                    "ok": True,
                    "adb_target": target,
                    "delay_sec": delay_sec,
                    "message": f"Sending Space to Clone Hero in {delay_sec:.1f}s",
                },
            )
            return

        if parsed.path == "/calibration":
            target = get_target_phone(req_phone)
            try:
                audio = int(body["audio_offset"])
                video = int(body["video_offset"])
            except Exception:
                self._send_json(400, {"ok": False, "error": "audio_offset and video_offset integers are required"})
                return
            if not (-500 <= audio <= 500 and -500 <= video <= 500):
                self._send_json(400, {"ok": False, "error": "Offsets must be between -500 and 500 ms"})
                return
            ok, msg, cal = write_calibration(target, audio, video)
            self._send_json(
                200 if ok else 503,
                {
                    "ok": ok,
                    "message": msg,
                    "adb_target": target,
                    "audio_offset": cal["audio_offset"] if cal else audio,
                    "video_offset": cal["video_offset"] if cal else video,
                },
            )
            return

        # --- Native PC HDMI endpoints ---
        if parsed.path == "/pc/start":
            self._send_json(200, start_pc_clone_hero())
            return

        if parsed.path == "/pc/stop":
            stop_wii = body.get("stop_wiitarthing") is True
            self._send_json(200, stop_pc_clone_hero(stop_wiitarthing=stop_wii))
            return

        if parsed.path == "/pc/restart":
            self._send_json(200, restart_pc_clone_hero())
            return

        if parsed.path == "/pc/self-update":
            res = trigger_pc_self_update()
            self._send_json(200 if res.get("ok") else 500, res)
            return

        if parsed.path == "/pc/open-controls":
            try:
                delay_sec = float(body.get("delay_sec", 0.5))
            except (TypeError, ValueError):
                delay_sec = 0.5
            delay_sec = max(0.0, min(10.0, delay_sec))
            ok, msg = focus_pc_clone_hero_and_send_space(delay_sec)
            self._send_json(200 if ok else 409, {"ok": ok, "message": msg, "hostname": socket.gethostname()})
            return

        if parsed.path == "/pc/calibration":
            try:
                audio = int(body["audio_offset"])
                video = int(body["video_offset"])
            except Exception:
                self._send_json(400, {"ok": False, "error": "audio_offset and video_offset integers are required"})
                return
            if not (-500 <= audio <= 500 and -500 <= video <= 500):
                self._send_json(400, {"ok": False, "error": "Offsets must be between -500 and 500 ms"})
                return
            ok, msg, cal = write_pc_calibration(audio, video)
            self._send_json(
                200 if ok else 500,
                {
                    "ok": ok,
                    "message": msg,
                    "hostname": socket.gethostname(),
                    "audio_offset": cal.get("audio_offset", audio),
                    "video_offset": cal.get("video_offset", video),
                },
            )
            return

        # --- ADB Auto-Reconnect & Wireless Debugging Pairing ---
        if parsed.path == "/adb/auto-connect":
            req_p = str(body.get("phone") or "").strip()
            res = adb_discover_and_connect(req_p)
            self._send_json(200, res)
            return

        if parsed.path == "/adb/pair":
            ip = str(body.get("ip") or "").strip()
            raw_port = str(body.get("port") or "").strip()
            if ":" in ip and not raw_port:
                parts = ip.rsplit(":", 1)
                ip, raw_port = parts[0].strip(), parts[1].strip()
            code = str(body.get("code") or "").strip()
            raw_cport = str(body.get("connect_port") or "").strip()
            try:
                pair_port = int(raw_port)
            except ValueError:
                self._send_json(400, {"ok": False, "adb_connected": False, "message": "Enter a valid Pair IP:Port"})
                return
            connect_port: Optional[int] = None
            if raw_cport:
                try:
                    connect_port = int(raw_cport)
                except ValueError:
                    connect_port = None
            res = adb_pair_wireless(ip=ip, pair_port=pair_port, code=code, connect_port=connect_port)
            self._send_json(200 if res.get("ok") else 400, res)
            return

        # --- Cross-Device Sync endpoints ---
        if parsed.path == "/sync/push-peer":
            peer_url = str(body.get("peer_url") or "").strip()
            push_phone = bool(body.get("push_phone", False))
            smart = bool(body.get("smart", True))
            results: list[str] = []
            conflicts: list[str] = []
            all_ok = True

            if peer_url:
                if smart:
                    peer_manifest = fetch_peer_manifest(peer_url)
                    if peer_manifest is None:
                        all_ok = False
                        results.append(f"Peer unreachable ({peer_url}) — skipped bundle overwrite")
                    else:
                        peer_bundle = fetch_peer_bundle(peer_url)
                        if not peer_bundle:
                            all_ok = False
                            results.append(f"Could not download bundle from {peer_url}")
                        else:
                            applied = apply_sync_bundle_bytes(peer_bundle)
                            if applied.get("ok"):
                                results.append(str(applied.get("message") or "Merged peer saves"))
                                conflicts.extend(applied.get("conflicts") or [])
                            else:
                                all_ok = False
                                results.append(f"Pull from peer failed: {applied.get('error')}")

                        # Push reconciled/newer local bundle back if local differs from peer manifest
                        local_manifest = build_sync_manifest()
                        p_files = peer_manifest.get("files") if isinstance(peer_manifest.get("files"), dict) else {}
                        l_files = local_manifest.get("files") if isinstance(local_manifest.get("files"), dict) else {}
                        need_push = any(
                            (k not in p_files)
                            or (
                                l_files[k].get("sha256") != p_files[k].get("sha256")
                                and float(l_files[k].get("mtime") or 0.0) >= float(p_files[k].get("mtime") or 0.0) - 1.0
                            )
                            for k in l_files
                        )
                        if need_push:
                            bundle = create_sync_bundle_bytes()
                            ok_p, msg_p = push_bundle_to_peer(peer_url, bundle)
                            if not ok_p:
                                all_ok = False
                            results.append(msg_p)
                else:
                    bundle = create_sync_bundle_bytes()
                    ok_p, msg_p = push_bundle_to_peer(peer_url, bundle)
                    if not ok_p:
                        all_ok = False
                    results.append(msg_p)

            if push_phone:
                target = get_target_phone(req_phone)
                ok_ph, msg_ph = push_docs_to_phone(target)
                if not ok_ph:
                    all_ok = False
                results.append(msg_ph)

            if not results:
                results.append("No peer_url or push_phone specified")
                all_ok = False

            self._send_json(
                200 if all_ok else 207,
                {
                    "ok": all_ok,
                    "partial": not all_ok,
                    "conflicts": conflicts,
                    "hostname": socket.gethostname(),
                    "message": " | ".join(results),
                    "details": results,
                },
            )
            return

        self._send_json(404, {"ok": False, "error": "Not found"})


class ReusableThreadingHTTPServer(ThreadingHTTPServer):
    allow_reuse_address = True
    daemon_threads = True


def create_server() -> ReusableThreadingHTTPServer:
    for attempt in range(15):
        try:
            srv = ReusableThreadingHTTPServer(("0.0.0.0", PORT), BridgeHandler)
            log.info("Listening on 0.0.0.0:%d (host=%s)", PORT, socket.gethostname())
            return srv
        except OSError as exc:
            if attempt < 14:
                log.warning("Bind 0.0.0.0:%d failed (%s); retrying in 2s...", PORT, exc)
                time.sleep(2.0)
    raise RuntimeError(f"Could not bind port {PORT}")


def main() -> None:
    log.info("Starting Clone Hero Bridge daemon on %s...", socket.gethostname())
    srv = create_server()
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        srv.server_close()
        log.info("Clone Hero Bridge daemon stopped.")


if __name__ == "__main__":
    main()
