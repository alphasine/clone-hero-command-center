#!/usr/bin/env python3
"""Suno2CH Mobile Phone Upload Web Server (Companion to Clone Hero Bridge on port 18771)."""

from __future__ import annotations

import sys

import configparser
import hashlib
import hmac
import io
import json
import os
import shlex
import shutil
import socket
import tempfile
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
import zipfile
from pathlib import Path
from typing import Any, Optional

import uvicorn
from fastapi import FastAPI, File, Form, HTTPException, Request, UploadFile
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import FileResponse, HTMLResponse, JSONResponse
from starlette.types import ASGIApp, Message, Receive, Scope, Send

import chart_editor
import chart_inspector
import mir_analyzer
import player_tuner
import recording_splitter
import suno2ch
import takes_store
import validate_chart

# Under pythonw.exe on Windows sys.stdout/sys.stderr are None; uvicorn logging calls
# sys.stderr.isatty() and crashes. Redirect both to server.log next to this script.
if sys.stdout is None or sys.stderr is None:
    _log_f = open(Path(__file__).resolve().parent / "server.log", "a", encoding="utf-8", buffering=1)
    if sys.stdout is None:
        sys.stdout = _log_f
    if sys.stderr is None:
        sys.stderr = _log_f

APP_VERSION = "2.8.0"
PORT = int(os.environ.get("SUNO2CH_PORT", "18771"))
DEFAULT_SONGS_DIR = Path.home() / "CloneHeroBridge" / "Songs" / "Suno Originals"
SONGS_DIR = Path(os.environ.get("SUNO2CH_SONGS_DIR", str(DEFAULT_SONGS_DIR)))
UPLOAD_CACHE_DIR = Path(os.environ.get("SUNO2CH_UPLOAD_DIR", str(Path(__file__).parent / "uploads")))
SESSIONS_DIR = UPLOAD_CACHE_DIR / "sessions"
BRIDGE_STATUS_URL = os.environ.get("CH_BRIDGE_URL", "http://127.0.0.1:18770/status")
UI_HTML_PATH = Path(__file__).parent / "mobile_ui.html"

MAX_UPLOAD_BYTES = 2 * 1024 * 1024 * 1024  # 2 GB for long screen recordings
MAX_UNZIPPED_BYTES = 500 * 1024 * 1024
ALLOWED_MEDIA_EXTS = {
    ".mp3", ".wav", ".m4a", ".ogg", ".opus", ".flac", ".aac", ".wma", ".aiff", ".aif", ".alac",
    ".mp4", ".m4v", ".mov", ".mkv", ".webm", ".avi", ".3gp", ".3g2", ".ts", ".mts", ".m2ts", ".flv", ".wmv", ".mpg", ".mpeg",
}
_MIME_TO_EXT = {
    "audio/mpeg": ".mp3",
    "audio/mp3": ".mp3",
    "audio/wav": ".wav",
    "audio/x-wav": ".wav",
    "audio/mp4": ".m4a",
    "audio/x-m4a": ".m4a",
    "audio/ogg": ".ogg",
    "application/ogg": ".ogg",
    "audio/opus": ".opus",
    "audio/flac": ".flac",
    "audio/aac": ".aac",
    "video/mp4": ".mp4",
    "video/quicktime": ".mov",
    "video/x-matroska": ".mkv",
    "video/webm": ".webm",
    "video/x-msvideo": ".avi",
    "video/3gpp": ".3gp",
    "video/mp2t": ".ts",
}
MAX_SMALL_BODY_BYTES = 1 * 1024 * 1024
MAX_ZIP_ENTRIES = 500
MAX_JOBS_RETAINED = 100
SYNC_LEDGER_FILENAME = ".chcc_sync_state.json"
_TEMP_DIR_PREFIXES = (".staging_", ".incoming_", ".replace_")

SONGS_DIR.mkdir(parents=True, exist_ok=True)
UPLOAD_CACHE_DIR.mkdir(parents=True, exist_ok=True)


def _load_config() -> dict:
    for cand in (
        os.environ.get("CHCC_CONFIG", ""),
        str(Path.home() / "CloneHeroBridge" / "config.json"),
        str(Path(__file__).resolve().parent / "config.json"),
    ):
        if cand and Path(cand).is_file():
            try:
                data = json.loads(Path(cand).read_text(encoding="utf-8"))
                if isinstance(data, dict):
                    return data
            except Exception:
                pass
    return {}


_CFG = _load_config()


def _real(value: str) -> str:
    """Treat unfilled <PLACEHOLDER> values from config.example.json as unset."""
    return "" if value.startswith("<") else value


def _is_truthy(value: str) -> bool:
    return value.strip().lower() in ("1", "true", "yes", "on")


def get_bridge_token() -> str:
    for env_name in ("CH_BRIDGE_TOKEN", "BRIDGE_AUTH_TOKEN"):
        val = _real(os.environ.get(env_name, "").strip())
        if val:
            return val
    cfg = _load_config()
    for key in ("auth_token", "bridge_token"):
        val = _real(str(cfg.get(key) or "").strip())
        if val:
            return val
    return ""


def _auth_headers() -> dict[str, str]:
    tok = get_bridge_token()
    return {"Authorization": f"Bearer {tok}"} if tok else {}


def _allowed_cors_origins() -> list[str]:
    raw = os.environ.get("SUNO2CH_CORS_ORIGINS") or os.environ.get("CH_BRIDGE_CORS_ORIGINS") or ""
    origins: list[str] = []
    for item in raw.split(","):
        origin = item.strip()
        if origin and origin != "*":
            origins.append(origin)
    return origins


def get_bind_host() -> str:
    explicit = os.environ.get("SUNO2CH_HOST", "").strip()
    if explicit:
        return explicit
    if _is_truthy(os.environ.get("SUNO2CH_ALLOW_LAN", "")):
        return "0.0.0.0"
    return "127.0.0.1"


def _cleanup_stale_temp_dirs(max_age_sec: float = 600.0) -> int:
    removed = 0
    if not SONGS_DIR.exists():
        return removed
    now = time.time()
    for d in list(SONGS_DIR.iterdir()):
        if not d.is_dir() or not d.name.startswith(_TEMP_DIR_PREFIXES):
            continue
        try:
            if (now - d.stat().st_mtime) >= max_age_sec:
                shutil.rmtree(d, ignore_errors=True)
                removed += 1
        except OSError:
            pass
    return removed


_cleanup_stale_temp_dirs()


def _is_within_dir(target: Path, root: Path) -> bool:
    try:
        target.resolve().relative_to(root.resolve())
        return True
    except ValueError:
        return False


def _torch_device_info() -> tuple[str, Optional[str]]:
    try:
        import torch
        if torch.cuda.is_available():
            return "cuda", torch.cuda.get_device_name(0)
    except Exception:
        pass
    return "cpu", None

class _BodySizeLimitMiddleware:
    """Enforce request body size limits before FastAPI buffers bodies into memory."""

    def __init__(self, app: ASGIApp) -> None:
        self.app = app

    async def _send_413(self, send: Send, limit: int) -> None:
        payload = json.dumps({"ok": False, "detail": f"Request body too large (max {limit} bytes)"}).encode("utf-8")
        await send({
            "type": "http.response.start",
            "status": 413,
            "headers": [
                (b"content-type", b"application/json"),
                (b"content-length", str(len(payload)).encode("ascii")),
            ],
        })
        await send({"type": "http.response.body", "body": payload, "more_body": False})

    async def __call__(self, scope: Scope, receive: Receive, send: Send) -> None:
        if scope.get("type") != "http":
            await self.app(scope, receive, send)
            return
        path = (scope.get("path") or "").rstrip("/")
        if path == "/api/songs/import":
            limit = MAX_UPLOAD_BYTES
        elif path in ("/api/chart", "/api/batch", "/api/session/analyze"):
            limit = MAX_UPLOAD_BYTES + (64 * 1024)
        else:
            limit = MAX_SMALL_BODY_BYTES

        headers = {k.lower(): v for k, v in (scope.get("headers") or [])}
        raw_cl = headers.get(b"content-length")
        if raw_cl is not None:
            try:
                cl = int(raw_cl.decode("ascii").strip())
            except ValueError:
                cl = -1
            if cl > limit:
                await self._send_413(send, limit)
                return

        seen = 0
        exceeded = False
        response_started = False

        async def guarded_receive() -> Message:
            nonlocal seen, exceeded
            msg = await receive()
            if msg.get("type") == "http.request":
                seen += len(msg.get("body") or b"")
                if seen > limit:
                    exceeded = True
                    raise _BodyTooLargeError()
            return msg

        async def tracking_send(msg: Message) -> None:
            nonlocal response_started
            if exceeded:
                return
            if msg.get("type") == "http.response.start":
                response_started = True
            await send(msg)

        try:
            await self.app(scope, guarded_receive, tracking_send)
        except _BodyTooLargeError:
            pass
        if exceeded and not response_started:
            await self._send_413(send, limit)


class _BodyTooLargeError(Exception):
    pass


class _AuthMiddleware:
    """Enforce CH_BRIDGE_TOKEN on direct port 18771 requests when configured."""

    def __init__(self, app: ASGIApp) -> None:
        self.app = app

    async def __call__(self, scope: Scope, receive: Receive, send: Send) -> None:
        if scope.get("type") != "http":
            await self.app(scope, receive, send)
            return
        if (scope.get("method") or "").upper() == "OPTIONS":
            await self.app(scope, receive, send)
            return
        expected = get_bridge_token()
        if expected:
            headers = {k.lower(): v.decode("latin-1").strip() for k, v in (scope.get("headers") or [])}
            provided = ""
            auth = headers.get(b"authorization", "")
            if auth.lower().startswith("bearer "):
                provided = auth[7:].strip()
            if not provided:
                provided = headers.get(b"x-bridge-token", "")
            if not provided or not hmac.compare_digest(provided, expected):
                payload = json.dumps({"ok": False, "detail": "Unauthorized"}).encode("utf-8")
                await send({
                    "type": "http.response.start",
                    "status": 401,
                    "headers": [
                        (b"content-type", b"application/json"),
                        (b"content-length", str(len(payload)).encode("ascii")),
                        (b"www-authenticate", b"Bearer"),
                    ],
                })
                await send({"type": "http.response.body", "body": payload, "more_body": False})
                return
        await self.app(scope, receive, send)


app = FastAPI(title="Suno2CH Phone Studio", version=APP_VERSION)
app.add_middleware(_BodySizeLimitMiddleware)
app.add_middleware(_AuthMiddleware)
_cors_origins = _allowed_cors_origins()
if _cors_origins:
    app.add_middleware(
        CORSMiddleware,
        allow_origins=_cors_origins,
        allow_methods=["GET", "HEAD", "POST", "DELETE", "OPTIONS"],
        allow_headers=["Authorization", "Content-Type", "X-Bridge-Token", "Range"],
    )

_jobs_lock = threading.Lock()
_jobs: dict[str, dict[str, Any]] = {}
_worker_lock = threading.Lock()


def _check_bridge_online() -> bool:
    try:
        req = urllib.request.Request(BRIDGE_STATUS_URL, method="GET")
        for k, v in _auth_headers().items():
            req.add_header(k, v)
        with urllib.request.urlopen(req, timeout=1.2) as r:
            return r.status == 200
    except Exception:
        return False


def _summarize_sync(sync_dict: Optional[dict[str, Any]]) -> dict[str, Any]:
    if not isinstance(sync_dict, dict):
        return {"sync_state": "skipped", "partial": False, "summary": "No sync targets configured."}
    me = _role()
    failed: list[str] = []
    ok_targets: list[str] = []
    if sync_dict.get("error"):
        return {
            "sync_state": "partial",
            "partial": True,
            "summary": f"Saved locally; sync failed ({str(sync_dict.get('error'))[:120]})",
        }
    for k, v in sync_dict.items():
        if k in (me, "from", "sync_state", "partial", "error"):
            continue
        vs = str(v) if v is not None else "offline"
        if vs == "skipped":
            continue
        if vs in ("ok", "deleted", "already_absent"):
            ok_targets.append(k)
        else:
            failed.append(f"{k}: {vs[:60]}")
    if failed:
        return {
            "sync_state": "partial",
            "partial": True,
            "summary": "Saved locally; sync incomplete (" + "; ".join(failed) + ")",
        }
    if ok_targets:
        return {
            "sync_state": "full",
            "partial": False,
            "summary": "Synced to " + ", ".join(ok_targets) + "!",
        }
    return {
        "sync_state": "skipped",
        "partial": False,
        "summary": "Saved locally (no sync targets configured).",
    }


def _update_job(job_id: str, **kwargs: Any) -> None:
    now = time.time()
    with _jobs_lock:
        j = _jobs.get(job_id)
        if j is None:
            return
        prev_msg = j.get("message")
        j.update(kwargs)
        j["updated_at"] = now
        started = float(j.get("started_at") or j.get("created_at") or now)
        if j.get("status") == "running" and "started_at" not in j:
            j["started_at"] = now
            started = now
        elapsed = max(0.0, now - started)
        j["elapsed_sec"] = int(elapsed)
        pct = int(j.get("pct") or 0)
        if j.get("status") == "running" and 5 <= pct < 100 and elapsed >= 1.5:
            j["eta_sec"] = max(1, int((elapsed / pct) * (100 - pct)))
        elif j.get("status") in ("done", "error"):
            j["eta_sec"] = 0
        new_msg = j.get("message")
        if new_msg and new_msg != prev_msg:
            ev = j.setdefault("events", [])
            ev.append({"t": time.strftime("%H:%M:%S"), "msg": str(new_msg)[:140], "pct": pct})
            if len(ev) > 25:
                del ev[:-25]


def _detect_available_parts(chart_p: Path) -> list[str]:
    parts = ["guitar"]
    try:
        txt = chart_p.read_text(encoding="utf-8-sig", errors="ignore")
        if "[ExpertDoubleBass]" in txt or "[HardDoubleBass]" in txt:
            parts.append("bass")
        if "[ExpertDrums]" in txt or "[HardDrums]" in txt:
            parts.append("drums")
        if 'E "lyric ' in txt or "E lyric " in txt:
            parts.append("vocals")
    except Exception:
        pass
    return parts


def _parse_gen_options(raw: dict[str, Any]) -> dict[str, Any]:
    preset = str(raw.get("preset") or raw.get("presetId") or "standard").strip().lower()
    if preset not in ("tight", "standard", "wild"):
        preset = "standard"

    def _knob(v: Any) -> str:
        s = str(v if v is not None else "auto").strip().lower()
        if not s or s == "auto":
            return "auto"
        try:
            return str(max(0, min(6, int(float(s)))))
        except ValueError:
            return "auto"

    def _nps(v: Any) -> str:
        s = str(v if v is not None else "auto").strip().lower()
        if not s or s == "auto":
            return "auto"
        try:
            val = max(1.0, min(12.0, float(s)))
            return str(round(val * 2.0) / 2.0)
        except ValueError:
            return "auto"

    def _bool(v: Any, default: bool) -> bool:
        if isinstance(v, bool):
            return v
        s = str(v if v is not None else "").strip().lower()
        if s in ("1", "true", "yes", "on"):
            return True
        if s in ("0", "false", "no", "off"):
            return False
        return default

    raw_parts = raw.get("parts") or "guitar"
    if isinstance(raw_parts, list):
        p_list = [str(p).strip().lower() for p in raw_parts]
    else:
        p_list = [p.strip().lower() for p in str(raw_parts).split(",")]
    valid_parts = [p for p in ("guitar", "bass", "drums", "vocals") if p in p_list] or ["guitar"]
    if "guitar" not in valid_parts:
        valid_parts.insert(0, "guitar")

    seed_raw = str(raw.get("seed") or "").strip()
    seed_mode = str(raw.get("seed_mode") or raw.get("seedMode") or ("fixed" if seed_raw else "random")).strip().lower()
    if seed_mode != "fixed" or not seed_raw.isdigit():
        seed_mode = "random"
        seed_val = ""
    else:
        seed_val = seed_raw

    def _guidance(v: Any) -> str:
        s = str(v if v is not None else "auto").strip().lower()
        if not s or s == "auto":
            return "auto"
        try:
            f = max(1.0, min(8.0, float(s)))
            return f"{round(f * 2.0) / 2.0:.1f}"
        except Exception:
            return "auto"

    target_raw = str(raw.get("target") or raw.get("stemTarget") or "auto").strip().lower()
    if target_raw not in getattr(suno2ch, "VALID_CHART_TARGETS", ("auto",)):
        target_raw = "auto"

    return {
        "presetId": preset,
        "nps": _nps(raw.get("nps")),
        "knobChords": _knob(raw.get("chords") if "chords" in raw else raw.get("knobChords")),
        "knobHopos": _knob(raw.get("hopos") if "hopos" in raw else raw.get("knobHopos")),
        "knobTaps": _knob(raw.get("taps") if "taps" in raw else raw.get("knobTaps")),
        "knobMovement": _knob(raw.get("movement") if "movement" in raw else raw.get("knobMovement")),
        "guidanceScale": _guidance(raw.get("guidance_scale") if "guidance_scale" in raw else raw.get("guidanceScale")),
        "forceSolo": _bool(raw.get("force_solo") if "force_solo" in raw else raw.get("forceSolo"), False),
        "cascadeHopo": _bool(raw.get("cascade_hopo") if "cascade_hopo" in raw else raw.get("cascadeHopo"), False),
        "audioEnhance": _bool(raw.get("audio_enhance") if "audio_enhance" in raw else raw.get("audioEnhance"), True),
        "solos": _bool(raw.get("solos"), True),
        "seedMode": seed_mode,
        "seed": seed_val,
        "parts": valid_parts,
        "target": target_raw,
    }


def _create_job(initial_msg: str = "Queued...") -> str:
    job_id = uuid.uuid4().hex[:10]
    with _jobs_lock:
        if len(_jobs) >= MAX_JOBS_RETAINED:
            finished = sorted(
                ((jid, j.get("updated_at", 0.0)) for jid, j in _jobs.items() if j.get("status") in ("done", "error")),
                key=lambda item: item[1],
            )
            for jid, _ in finished[: max(1, len(_jobs) - MAX_JOBS_RETAINED + 1)]:
                _jobs.pop(jid, None)
        _jobs[job_id] = {
            "job_id": job_id, "status": "queued", "stage": "queued", "pct": 0,
            "message": initial_msg, "created_at": time.time(), "updated_at": time.time(),
            "elapsed_sec": 0, "eta_sec": None,
            "events": [{"t": time.strftime("%H:%M:%S"), "msg": initial_msg, "pct": 0}],
            "result": None, "error": None,
        }
    return job_id


def _run_chart_job(
    job_id: str,
    source: str,
    suno_url_for_meta: Optional[str],
    title: Optional[str],
    artist: Optional[str],
    album: Optional[str],
    density: str,
    cleanup_file: Optional[Path] = None,
    gen_options: Optional[dict[str, Any]] = None,
) -> None:
    def progress_cb(stage: str, pct: int, msg: str) -> None:
        _update_job(job_id, stage=stage, pct=pct, message=msg)

    try:
        _update_job(job_id, status="queued", stage="queued", pct=2, message="Waiting for audio worker...")
        with _worker_lock:
            _update_job(job_id, status="running", stage="starting", pct=5, message="Starting Suno2CH pipeline...")
            if not Path(source).exists() and suno2ch.is_suno_playlist_url(source):
                urls = suno2ch.fetch_suno_playlist(source)
                if not urls:
                    raise RuntimeError("No songs found in that Suno playlist URL.")
                results = []
                any_partial = False
                for idx, u in enumerate(urls, 1):
                    def sub_cb(st: str, p: int, m: str, i: int = idx, n: int = len(urls)) -> None:
                        overall = int(((i - 1) + (p / 100.0)) * 100.0 / n)
                        _update_job(job_id, stage=st, pct=overall, message=f"[{i}/{n}] {m}")
                    res = suno2ch.chart_song(
                        u, SONGS_DIR, artist_override=artist, album_override=album,
                        density=density, progress_cb=sub_cb, gen_options=gen_options,
                    )
                    val = validate_chart.validate_package(Path(res["song_dir"]))
                    res["validation"] = val
                    if not val.get("ok"):
                        errs = "; ".join(val.get("errors") or ["validation failed"])
                        raise RuntimeError(f"Chart validation failed for {res.get('title', u)}: {errs}")
                    _clear_song_tombstone(res["folder_name"])
                    try:
                        res["sync"] = sync_song(res["folder_name"])
                    except Exception as sync_exc:
                        res["sync"] = {"error": str(sync_exc)}
                    smeta = _summarize_sync(res.get("sync"))
                    res["sync_state"] = smeta["sync_state"]
                    res["partial"] = smeta["partial"]
                    if smeta["partial"]:
                        any_partial = True
                    results.append(res)
                playlist_msg = (
                    f"Charted {len(results)} songs; some sync targets were offline."
                    if any_partial
                    else f"Charted {len(results)} songs to Clone Hero!"
                )
                _update_job(
                    job_id, status="done", stage="done", pct=100,
                    message=playlist_msg,
                    sync_state="partial" if any_partial else "full",
                    partial=any_partial,
                    result={"playlist_count": len(results), "songs": results},
                )
            else:
                res = suno2ch.chart_song(
                    source,
                    SONGS_DIR,
                    title_override=title,
                    artist_override=artist,
                    album_override=album,
                    density=density,
                    suno_url_for_meta=suno_url_for_meta,
                    progress_cb=progress_cb,
                    gen_options=gen_options,
                )
                val = validate_chart.validate_package(Path(res["song_dir"]))
                res["validation"] = val
                if not val.get("ok"):
                    errs = "; ".join(val.get("errors") or ["validation failed"])
                    raise RuntimeError(f"Chart validation failed: {errs}")
                _clear_song_tombstone(res["folder_name"])
                _update_job(job_id, stage="syncing", pct=97, message="Syncing to Desktop, MSI and Phone...")
                try:
                    res["sync"] = sync_song(res["folder_name"])
                except Exception as sync_exc:
                    res["sync"] = {"error": str(sync_exc)}
                smeta = _summarize_sync(res.get("sync"))
                res["sync_state"] = smeta["sync_state"]
                res["partial"] = smeta["partial"]
                if smeta["partial"]:
                    msg = f"Charted locally ({res['title']} · {res['bpm']} BPM) — {smeta['summary']}"
                elif smeta["sync_state"] == "full":
                    msg = f"Ready in Clone Hero! ({res['title']} · {res['bpm']} BPM) · {smeta['summary']}"
                else:
                    msg = f"Ready locally! ({res['title']} · {res['bpm']} BPM) · {smeta['summary']}"
                _update_job(
                    job_id,
                    status="done",
                    stage="done",
                    pct=100,
                    message=msg,
                    result=res,
                    sync=res.get("sync"),
                    sync_state=smeta["sync_state"],
                    partial=smeta["partial"],
                )
    except Exception as exc:
        _update_job(job_id, status="error", stage="error", pct=0, message=str(exc), error=str(exc))
    finally:
        if cleanup_file and cleanup_file.exists():
            try:
                cleanup_file.unlink()
            except Exception:
                pass


def _run_batch_job(
    batch_id: str,
    batch_items: list[dict[str, Any]],
    density: str,
    gen_options: Optional[dict[str, Any]] = None,
    cleanup_files: Optional[list[Path]] = None,
) -> None:
    total = max(1, len(batch_items))
    item_states = [
        {
            "index": i,
            "title": str(it.get("title") or f"Track {i + 1}"),
            "status": "queued",
            "pct": 0,
            "message": "Queued",
            "folder_name": None,
        }
        for i, it in enumerate(batch_items)
    ]

    def publish_batch(status: str, pct: int, message: str, **extra: Any) -> None:
        _update_job(
            batch_id,
            status=status,
            stage=status,
            pct=pct,
            message=message,
            batch_total=total,
            batch_items=[dict(x) for x in item_states],
            **extra,
        )

    try:
        publish_batch("queued", 2, f"Queued {total} song(s)...")
        with _worker_lock:
            succeeded = 0
            failed = 0
            any_partial = False
            last_res: Optional[dict[str, Any]] = None

            for idx, item in enumerate(batch_items):
                label = item_states[idx]["title"]
                item_states[idx]["status"] = "running"
                item_states[idx]["message"] = "Starting..."

                def sub_cb(st: str, p: int, m: str, i: int = idx, lbl: str = label) -> None:
                    item_states[i]["pct"] = int(p)
                    item_states[i]["message"] = m
                    overall = int(((i + (p / 100.0)) / total) * 100.0)
                    publish_batch("running", max(3, min(99, overall)), f"[{i + 1}/{total}] {lbl}: {m}")

                try:
                    res = suno2ch.chart_song(
                        str(item["source"]),
                        SONGS_DIR,
                        title_override=item.get("title") or None,
                        artist_override=item.get("artist") or None,
                        album_override=item.get("album") or None,
                        density=density,
                        suno_url_for_meta=item.get("meta_url"),
                        progress_cb=sub_cb,
                        gen_options=gen_options,
                        cover_override=item.get("cover_override"),
                    )
                    val = validate_chart.validate_package(Path(res["song_dir"]))
                    res["validation"] = val
                    if not val.get("ok"):
                        errs = "; ".join(val.get("errors") or ["validation failed"])
                        raise RuntimeError(f"Validation failed: {errs}")
                    _clear_song_tombstone(res["folder_name"])
                    try:
                        res["sync"] = sync_song(res["folder_name"])
                    except Exception as sync_exc:
                        res["sync"] = {"error": str(sync_exc)}
                    smeta = _summarize_sync(res.get("sync"))
                    res["sync_state"] = smeta["sync_state"]
                    res["partial"] = smeta["partial"]
                    if smeta["partial"]:
                        any_partial = True
                    succeeded += 1
                    last_res = res
                    item_states[idx]["status"] = "done"
                    item_states[idx]["pct"] = 100
                    item_states[idx]["folder_name"] = res["folder_name"]
                    item_states[idx]["message"] = f"Ready ({res['bpm']} BPM)"
                except Exception as item_exc:
                    failed += 1
                    item_states[idx]["status"] = "error"
                    item_states[idx]["pct"] = 0
                    item_states[idx]["message"] = str(item_exc)[:160]

            if succeeded == 0:
                first_err = next((x["message"] for x in item_states if x["status"] == "error"), "All batch items failed")
                publish_batch("error", 0, f"Batch failed: {first_err}", error=first_err)
                return

            msg_parts = [f"Charted {succeeded}/{total} song(s)"]
            if failed:
                msg_parts.append(f"{failed} failed")
            if any_partial:
                msg_parts.append("some sync targets offline")
            final_msg = " · ".join(msg_parts)
            publish_batch(
                "done",
                100,
                final_msg,
                result=last_res,
                sync=last_res.get("sync") if last_res else None,
                sync_state="partial" if (any_partial or failed) else "full",
                partial=bool(any_partial or failed),
            )
    except Exception as exc:
        publish_batch("error", 0, str(exc), error=str(exc))
    finally:
        for cf in cleanup_files or []:
            try:
                if cf.exists():
                    cf.unlink()
            except Exception:
                pass


def _list_charted_songs() -> list[dict[str, Any]]:
    songs: list[dict[str, Any]] = []
    if not SONGS_DIR.exists():
        return songs
    for d in sorted(SONGS_DIR.iterdir(), key=lambda p: p.stat().st_mtime, reverse=True):
        if not d.is_dir() or d.name.startswith("."):
            continue
        ini_p = d / "song.ini"
        chart_p = d / "notes.chart"
        if not ini_p.exists() or not chart_p.exists():
            continue
        cfg = configparser.ConfigParser(interpolation=None)
        try:
            cfg.read(ini_p, encoding="utf-8")
            s = cfg["song"] if "song" in cfg else {}
        except Exception:
            s = {}
        songs.append({
            "folder": d.name,
            "name": s.get("name", d.name),
            "artist": s.get("artist", "Suno2CH"),
            "album": s.get("album", "Suno Originals"),
            "diff_guitar": s.get("diff_guitar", "3"),
            "song_length_ms": int(s.get("song_length", "0") or 0),
            "has_cover": (d / "album.png").exists(),
            "available_parts": _detect_available_parts(chart_p),
            "mtime": d.stat().st_mtime,
        })
    return songs


@app.get("/api/health")
def api_health() -> dict[str, Any]:
    dev, gpu_name = _torch_device_info()
    return {
        "ok": True,
        "version": APP_VERSION,
        "hostname": socket.gethostname(),
        "port": PORT,
        "songs_dir": str(SONGS_DIR),
        "device": dev,
        "gpu_name": gpu_name,
        "bridge_online": _check_bridge_online(),
        "song_count": len(_list_charted_songs()),
        "engine": "v3-fretformer3" if suno2ch.autochart_available() else "v2-python",
        "autochart_ready": suno2ch.autochart_available(),
        "mir_capabilities": mir_analyzer.get_mir_capabilities(),
    }


@app.get("/api/songs")
def api_songs() -> dict[str, Any]:
    return {"songs": _list_charted_songs(), "songs_dir": str(SONGS_DIR)}


@app.get("/api/songs/{folder}/cover")
def api_song_cover(folder: str):
    song_dir = _safe_song_dir(folder)
    target = (song_dir / "album.png").resolve()
    if not _is_within_dir(target, SONGS_DIR) or not target.exists():
        raise HTTPException(status_code=404, detail="Cover not found")
    return FileResponse(target, media_type="image/png")


@app.get("/api/songs/{folder}/audio")
async def api_song_audio(folder: str):
    from starlette.concurrency import run_in_threadpool
    song_dir = _safe_song_dir(folder)
    if not song_dir.is_dir():
        raise HTTPException(status_code=404, detail="Song not found")
    try:
        target = await run_in_threadpool(suno2ch.resolve_mix_audio_for_song, song_dir)
    except FileNotFoundError:
        raise HTTPException(status_code=404, detail="Audio not found")
    if not _is_within_dir(target, SONGS_DIR):
        raise HTTPException(status_code=400, detail="Invalid audio path")
    return FileResponse(target, media_type="audio/ogg")


@app.get("/api/songs/{folder}/stem/{stem_name}")
async def api_song_stem_audio(folder: str, stem_name: str):
    from starlette.concurrency import run_in_threadpool
    song_dir = _safe_song_dir(folder)
    if not song_dir.is_dir():
        raise HTTPException(status_code=404, detail="Song not found")
    try:
        target = await run_in_threadpool(suno2ch.resolve_audition_stem_audio, song_dir, stem_name)
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc))
    except FileNotFoundError:
        raise HTTPException(status_code=404, detail="Audio not found")
    if not _is_within_dir(target, SONGS_DIR):
        raise HTTPException(status_code=400, detail="Invalid stem path")
    return FileResponse(target, media_type="audio/ogg")


@app.get("/api/songs/{folder}/chart")
async def api_song_chart(folder: str, take: Optional[str] = None) -> dict[str, Any]:
    from starlette.concurrency import run_in_threadpool
    song_dir = _safe_song_dir(folder)
    try:
        chart_p = takes_store.resolve_take_chart_path(song_dir, take)
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc))
    except FileNotFoundError:
        raise HTTPException(status_code=404, detail="Chart/take not found")
    _, dur_sec = suno2ch._read_song_meta_from_ini(song_dir)
    dur_ms = int(round(dur_sec * 1000))
    return await run_in_threadpool(chart_inspector.parse_chart_for_preview, chart_p, dur_ms)


@app.get("/api/songs/{folder}/report")
async def api_song_report(folder: str, take: Optional[str] = None) -> dict[str, Any]:
    from starlette.concurrency import run_in_threadpool
    song_dir = _safe_song_dir(folder)
    if not song_dir.is_dir():
        raise HTTPException(status_code=404, detail="Song not found")
    try:
        chart_p = takes_store.resolve_take_chart_path(song_dir, take)
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc))
    except FileNotFoundError:
        raise HTTPException(status_code=404, detail="Take not found")
    rep = await run_in_threadpool(validate_chart.validate_package, song_dir, chart_p)
    meta_p = song_dir / ".chart_meta.json"
    if meta_p.is_file():
        try:
            rep["chart_meta"] = json.loads(meta_p.read_text(encoding="utf-8"))
        except Exception:
            pass
    return rep


@app.get("/api/songs/{folder}/takes")
async def api_song_takes(folder: str) -> dict[str, Any]:
    from starlette.concurrency import run_in_threadpool
    song_dir = _safe_song_dir(folder)
    if not song_dir.is_dir():
        raise HTTPException(status_code=404, detail="Song not found")
    return await run_in_threadpool(takes_store.list_takes, song_dir)


@app.post("/api/songs/{folder}/takes/{take_id}/apply")
async def api_apply_take(folder: str, take_id: str, request: Request) -> JSONResponse:
    from starlette.concurrency import run_in_threadpool
    song_dir = _safe_song_dir(folder)
    if not song_dir.is_dir():
        raise HTTPException(status_code=404, detail="Song not found")
    try:
        body = await request.json()
    except Exception:
        body = {}
    do_sync = bool(body.get("sync", True)) if isinstance(body, dict) else True

    def _validate_and_apply() -> tuple[dict[str, Any], dict[str, Any]]:
        with takes_store.song_lock(song_dir):
            take_chart_p = takes_store.resolve_take_chart_path(song_dir, take_id)
            pre_val = validate_chart.validate_package(song_dir, chart_path_override=take_chart_p)
            if not pre_val.get("ok"):
                errs = "; ".join(pre_val.get("errors") or ["validation failed"])
                raise HTTPException(status_code=422, detail=f"Take chart is invalid and cannot be applied: {errs}")
            applied = takes_store.apply_take(song_dir, take_id)
            suno2ch.update_song_ini_for_chart(song_dir, song_dir / "notes.chart")
            post_val = validate_chart.validate_package(song_dir)
            try:
                if isinstance(applied.get("summary"), dict):
                    player_tuner.record_take_preference(SONGS_DIR, applied["summary"])
            except Exception:
                pass
            return applied, post_val

    try:
        take, val = await run_in_threadpool(_validate_and_apply)
    except HTTPException:
        raise
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc))
    except FileNotFoundError:
        raise HTTPException(status_code=404, detail="Take not found")
    _clear_song_tombstone(folder)
    sync_job_id: Optional[str] = None
    if do_sync:
        sync_job_id = _create_job(f"Syncing {folder} to all devices...")
        def _bg_sync() -> None:
            try:
                _update_job(sync_job_id, status="running", stage="syncing", pct=30, message="Syncing to Desktop, MSI & Phone...")
                sres = sync_song(folder)
                smeta = _summarize_sync(sres)
                msg = "Synced to all devices!" if smeta["sync_state"] == "full" else smeta["summary"]
                _update_job(
                    sync_job_id,
                    status="done",
                    stage="done",
                    pct=100,
                    message=msg,
                    sync=sres,
                    sync_state=smeta["sync_state"],
                    partial=smeta["partial"],
                )
            except Exception as exc:
                _update_job(sync_job_id, status="error", stage="error", pct=0, message=str(exc), error=str(exc))
        threading.Thread(target=_bg_sync, daemon=True).start()
    return JSONResponse({
        "ok": True,
        "active_take_id": take["id"],
        "take": take,
        "validation": val,
        "sync_job_id": sync_job_id,
    })


@app.delete("/api/songs/{folder}/takes/{take_id}")
async def api_delete_take(folder: str, take_id: str) -> dict[str, Any]:
    from starlette.concurrency import run_in_threadpool
    song_dir = _safe_song_dir(folder)
    if not song_dir.is_dir():
        raise HTTPException(status_code=404, detail="Song not found")
    try:
        return await run_in_threadpool(takes_store.delete_take, song_dir, take_id)
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc))
    except FileNotFoundError:
        raise HTTPException(status_code=404, detail="Take not found")


@app.get("/api/models")
def api_models() -> dict[str, Any]:
    return suno2ch.list_autochart_models()


ALLOWED_MODEL_PACKS = {"fretformer-3-guitar", "fretformer-3-bass", "fretformer-3-drums", "vocals-small"}


@app.post("/api/models/install")
async def api_models_install(request: Request) -> JSONResponse:
    try:
        body = await request.json()
    except Exception:
        body = {}
    raw_pack = str(body.get("pack_id") or "").strip()
    pack_ids = [p.strip() for p in raw_pack.split(",") if p.strip()]
    if not pack_ids or any(p not in ALLOWED_MODEL_PACKS for p in pack_ids):
        raise HTTPException(status_code=400, detail=f"Invalid pack_id. Allowed: {sorted(ALLOWED_MODEL_PACKS)}")
    job_id = _create_job(f"Queued download for {', '.join(pack_ids)}...")

    def worker() -> None:
        try:
            with _worker_lock:
                _update_job(job_id, status="running", stage="installing", pct=5, message=f"Downloading {', '.join(pack_ids)}...")
                res = suno2ch.install_autochart_pack(
                    ",".join(pack_ids),
                    progress_cb=lambda st, p, m: _update_job(job_id, stage=st, pct=p, message=m),
                )
                _update_job(job_id, status="done", stage="done", pct=100, message=f"Installed {', '.join(pack_ids)}!", result=res)
        except Exception as exc:
            _update_job(job_id, status="error", stage="error", pct=0, message=str(exc), error=str(exc))

    threading.Thread(target=worker, daemon=True).start()
    return JSONResponse({"ok": True, "job_id": job_id})


@app.post("/api/songs/{folder}/reroll")
async def api_song_reroll(folder: str, request: Request) -> JSONResponse:
    song_dir = _safe_song_dir(folder)
    if not song_dir.is_dir():
        raise HTTPException(status_code=404, detail="Song not found")
    try:
        body = await request.json()
    except Exception:
        body = {}
    if not isinstance(body, dict):
        body = {}
    do_sync = bool(body.get("sync", True))
    is_draft = bool(body.get("draft", True))
    label = str(body.get("label") or "").strip()
    recipe = str(body.get("recipe") or "").strip()
    gen_options = _parse_gen_options(body)
    if "seed" not in body and "seed_mode" not in body and "seedMode" not in body:
        gen_options["seedMode"] = "random"
        gen_options["seed"] = ""
    job_id = _create_job(f"Queued re-roll for {folder}...")

    def worker() -> None:
        tmp_draft: Optional[Path] = None
        try:
            with _worker_lock:
                _update_job(job_id, status="running", stage="starting", pct=5, message=f"Generating draft re-roll for {folder}...")
                takes_store.ensure_original_take(song_dir)
                if is_draft:
                    tdir = song_dir / takes_store.TAKES_DIRNAME
                    tdir.mkdir(parents=True, exist_ok=True)
                    tmp_draft = tdir / f".draft_{job_id}.chart"
                res = suno2ch.reroll_existing_song(
                    song_dir,
                    gen_options=gen_options,
                    progress_cb=lambda st, p, m: _update_job(job_id, stage=st, pct=p, message=m),
                    out_chart_path=tmp_draft,
                )
                if is_draft and tmp_draft is not None:
                    draft_val = validate_chart.validate_package(song_dir, chart_path_override=tmp_draft)
                    if not draft_val.get("ok"):
                        errs = "; ".join(draft_val.get("errors") or ["validation failed"])
                        raise RuntimeError(f"Re-roll chart validation failed: {errs}")
                    use_label = label or f"Full Re-roll ({recipe or gen_options.get('presetId', 'standard')})"
                    take_entry = takes_store.save_draft_take(
                        song_dir,
                        tmp_draft,
                        label=use_label,
                        kind="reroll",
                        part="guitar",
                        difficulty="expert",
                        seed=res.get("used_seed"),
                        recipe=recipe or gen_options.get("presetId", ""),
                        controls=gen_options,
                    )
                    res["take_id"] = take_entry["id"]
                    res["take"] = take_entry
                    res["draft"] = True
                    res["validation"] = draft_val
                    _update_job(
                        job_id,
                        status="done",
                        stage="done",
                        pct=100,
                        message=f"Draft ready to compare! ({take_entry['label']})",
                        result=res,
                    )
                else:
                    val = validate_chart.validate_package(song_dir)
                    res["validation"] = val
                    if not val.get("ok"):
                        errs = "; ".join(val.get("errors") or ["validation failed"])
                        raise RuntimeError(f"Re-roll chart validation failed: {errs}")
                    _clear_song_tombstone(folder)
                    smeta = {"sync_state": "skipped", "partial": False, "summary": "Sync skipped."}
                    if do_sync:
                        _update_job(job_id, stage="syncing", pct=97, message="Syncing re-rolled chart...")
                        try:
                            res["sync"] = sync_song(folder)
                        except Exception as sync_exc:
                            res["sync"] = {"error": str(sync_exc)}
                        smeta = _summarize_sync(res.get("sync"))
                    res["sync_state"] = smeta["sync_state"]
                    res["partial"] = smeta["partial"]
                    msg = f"Re-rolled! ({res['title']} · seed {res.get('used_seed')})"
                    if do_sync and smeta["partial"]:
                        msg += f" — {smeta['summary']}"
                    _update_job(
                        job_id,
                        status="done",
                        stage="done",
                        pct=100,
                        message=msg,
                        result=res,
                        sync=res.get("sync"),
                        sync_state=smeta["sync_state"],
                        partial=smeta["partial"],
                    )
        except Exception as exc:
            _update_job(job_id, status="error", stage="error", pct=0, message=str(exc), error=str(exc))
        finally:
            if tmp_draft is not None and tmp_draft.exists():
                tmp_draft.unlink(missing_ok=True)

    threading.Thread(target=worker, daemon=True).start()
    return JSONResponse({"ok": True, "job_id": job_id})


@app.post("/api/songs/{folder}/edit-section")
async def api_song_edit_section(folder: str, request: Request) -> JSONResponse:
    """Instant deterministic section transform, Tap-to-Guide rhythm stamp, or per-note edit saved as Draft B."""
    from starlette.concurrency import run_in_threadpool
    song_dir = _safe_song_dir(folder)
    if not song_dir.is_dir():
        raise HTTPException(status_code=404, detail="Song not found")
    try:
        body = await request.json()
    except Exception:
        raise HTTPException(status_code=400, detail="Invalid JSON body")
    if not isinstance(body, dict):
        raise HTTPException(status_code=400, detail="Invalid JSON body")

    base_take = str(body.get("base_take") or "live").strip() or "live"
    try:
        src_chart_p = takes_store.resolve_take_chart_path(song_dir, base_take)
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc))
    except FileNotFoundError:
        src_chart_p = song_dir / "notes.chart"
    if not src_chart_p.is_file():
        raise HTTPException(status_code=404, detail="notes.chart not found")

    part = str(body.get("part") or "guitar").strip().lower()
    diff = str(body.get("difficulty") or "expert").strip().lower()
    region_bars = body.get("region_bars") if isinstance(body.get("region_bars"), list) else None
    start_ms = int(body.get("start_ms", 0))
    end_ms = int(body.get("end_ms", start_ms + 4000))

    def _run_edit() -> dict[str, Any]:
        tmp_out = song_dir / f".edit_{os.getpid()}_{uuid.uuid4().hex[:8]}.notes.chart"
        try:
            audio_p = mir_analyzer.pick_song_audio_for_mir(song_dir)
            _, label = chart_editor.apply_chart_edit(src_chart_p, tmp_out, body, audio_path=audio_p)
            val = validate_chart.validate_package(song_dir, chart_path_override=tmp_out)
            if not val.get("ok"):
                errs = "; ".join(val.get("errors") or ["validation failed"])
                raise ValueError(f"Edited chart failed validation: {errs}")
            take = takes_store.save_draft_take(
                song_dir,
                tmp_out,
                label=str(body.get("label") or "").strip() or label,
                kind="edit",
                part=part,
                difficulty=diff,
                region_bars=region_bars,
                region_ms=[start_ms, end_ms],
                recipe=str(body.get("action") or "edit"),
            )
            return take
        finally:
            if tmp_out.exists():
                try:
                    tmp_out.unlink()
                except OSError:
                    pass

    try:
        take = await run_in_threadpool(_run_edit)
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc))
    return JSONResponse({"ok": True, "take_id": take["id"], "take": take})


@app.get("/api/player-profile")
def api_get_player_profile() -> dict[str, Any]:
    prof = player_tuner.load_player_profile(SONGS_DIR)
    return {
        "ok": True,
        "profile": prof,
        "recommended_controls": player_tuner.recommended_studio_controls(prof),
        "mir_capabilities": mir_analyzer.get_mir_capabilities(),
    }


@app.delete("/api/player-profile")
def api_reset_player_profile() -> dict[str, Any]:
    prof = player_tuner.reset_player_profile(SONGS_DIR)
    return {
        "ok": True,
        "profile": prof,
        "recommended_controls": player_tuner.recommended_studio_controls(prof),
        "mir_capabilities": mir_analyzer.get_mir_capabilities(),
    }


@app.post("/api/songs/{folder}/tune-from-play")
async def api_song_tune_from_play(folder: str, request: Request) -> JSONResponse:
    """Analyze Tap Play telemetry and optionally auto-tune or Best-of-3 rerank a song as a Draft Take."""
    from starlette.concurrency import run_in_threadpool

    song_dir = _safe_song_dir(folder)
    if not song_dir.is_dir():
        raise HTTPException(status_code=404, detail="Song not found")
    try:
        body = await request.json()
    except Exception:
        raise HTTPException(status_code=400, detail="Invalid JSON body")
    if not isinstance(body, dict):
        raise HTTPException(status_code=400, detail="Invalid JSON body")

    mode = str(body.get("mode") or "auto_tune").strip().lower()
    base_take = str(body.get("base_take") or "live").strip() or "live"
    part = str(body.get("part") or "guitar").strip().lower()
    diff = str(body.get("difficulty") or "expert").strip().lower()
    try:
        src_chart_p = takes_store.resolve_take_chart_path(song_dir, base_take)
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc))
    except FileNotFoundError:
        src_chart_p = song_dir / "notes.chart"
    if not src_chart_p.is_file():
        raise HTTPException(status_code=404, detail="notes.chart not found")

    if mode == "analyze_only":
        def _analyze_only() -> dict[str, Any]:
            txt = src_chart_p.read_text(encoding="utf-8-sig", errors="replace")
            analysis = player_tuner.analyze_play_session(txt, part, diff, body)
            prof = player_tuner.load_player_profile(SONGS_DIR)
            return {
                "ok": True,
                "analysis": analysis,
                "profile": prof,
                "recommended_controls": player_tuner.recommended_studio_controls(prof),
                "mir_capabilities": mir_analyzer.get_mir_capabilities(),
            }

        return JSONResponse(await run_in_threadpool(_analyze_only))

    if mode == "rerank_inpaint":
        job_id = _create_job(f"AI Best-of-3 rerank for {folder}...")

        def _rerank_worker() -> None:
            tmp_files: list[Path] = []
            try:
                with _worker_lock:
                    _update_job(job_id, status="running", stage="analyzing", pct=10, message="Analyzing missed hotspots & Basic Pitch contour...")
                    txt = src_chart_p.read_text(encoding="utf-8-sig", errors="replace")
                    analysis = player_tuner.analyze_play_session(txt, part, diff, body)
                    profile = player_tuner.update_profile_from_play(SONGS_DIR, analysis)
                    mir_data = mir_analyzer.analyze_song_mir(song_dir)
                    hotspots = analysis.get("hotspots") or []
                    if not hotspots:
                        raise RuntimeError("No missed hotspots found to rerank — try Auto-Tune instead.")
                    worst = max(hotspots, key=lambda h: int(h.get("miss_count", 0)) + int(h.get("partial_chord_count", 0)))
                    s_ms = int(worst["start_ms"])
                    e_ms = int(worst["end_ms"])
                    b_start = int(worst["bar_start"])
                    b_end = int(worst["bar_end"])

                    sections = chart_editor._parse_chart_text(txt)
                    timeline = chart_inspector.ChartTimeline.from_sections(sections)
                    s_tick = chart_editor.ms_to_tick(timeline, s_ms)
                    e_tick = max(s_tick + timeline.resolution, chart_editor.ms_to_tick(timeline, e_ms))

                    tdir = song_dir / takes_store.TAKES_DIRNAME
                    tdir.mkdir(parents=True, exist_ok=True)
                    candidates: list[tuple[float, dict[str, Any], Path, str]] = []

                    # Candidate 1: Basic Pitch + Ergonomic Viterbi (fast, pitch-locked)
                    _update_job(job_id, stage="scoring", pct=28, message=f"Scoring Viterbi pitch-locked candidate (bars {b_start}-{b_end})...")
                    cand_v = tdir / f".rerank_vit_{job_id}.chart"
                    tmp_files.append(cand_v)
                    tune_res = player_tuner.tune_chart_from_play(
                        song_dir, src_chart_p, cand_v, body, SONGS_DIR, mir_data_override=mir_data,
                    )
                    val_v = validate_chart.validate_package(song_dir, chart_path_override=cand_v)
                    if val_v.get("ok"):
                        sc_v = player_tuner.score_candidate_chart(
                            cand_v.read_text(encoding="utf-8-sig", errors="replace"),
                            part, diff, s_ms, e_ms, mir_data=mir_data, analysis=analysis, profile=profile,
                        )
                        candidates.append((sc_v["total"], sc_v, cand_v, "Viterbi Pitch-Locked"))

                    # Candidates 2 & 3: Fretformer 3 inpaint with varied seeds
                    if suno2ch.autochart_available():
                        for idx, (label_s, pct_s) in enumerate([("Fretformer Tight #1", 52), ("Fretformer Tight #2", 76)], start=1):
                            _update_job(job_id, stage="inpainting", pct=pct_s, message=f"Generating {label_s} for bars {b_start}-{b_end}...")
                            cand_f = tdir / f".rerank_f3_{idx}_{job_id}.chart"
                            tmp_files.append(cand_f)
                            try:
                                suno2ch.inpaint_existing_song(
                                    song_dir,
                                    inpaint_spec={
                                        "part": part,
                                        "difficulties": [diff],
                                        "regions": [{"startTick": s_tick, "endTick": e_tick}],
                                        "tries": 2,
                                    },
                                    gen_options={"preset": "tight", "guidanceScale": 2.0, "seedMode": "random"},
                                    out_chart_path=cand_f,
                                )
                                val_f = validate_chart.validate_package(song_dir, chart_path_override=cand_f)
                                if val_f.get("ok"):
                                    sc_f = player_tuner.score_candidate_chart(
                                        cand_f.read_text(encoding="utf-8-sig", errors="replace"),
                                        part, diff, s_ms, e_ms, mir_data=mir_data, analysis=analysis, profile=profile,
                                    )
                                    candidates.append((sc_f["total"], sc_f, cand_f, label_s))
                            except Exception:
                                continue

                    if not candidates:
                        raise RuntimeError("No valid candidate chart passed validation.")
                    candidates.sort(key=lambda c: c[0], reverse=True)
                    best_score, best_breakdown, best_path, best_name = candidates[0]
                    takes_store.ensure_original_take(song_dir)
                    take = takes_store.save_draft_take(
                        song_dir,
                        best_path,
                        label=f"AI Best-of-{len(candidates)}: {best_name} ({int(round(best_score))}pts)",
                        kind="auto_tune",
                        part=part,
                        difficulty=diff,
                        region_bars=[b_start, b_end],
                        region_ms=[s_ms, e_ms],
                        recipe="rerank_inpaint",
                    )
                    _update_job(
                        job_id,
                        status="done",
                        stage="done",
                        pct=100,
                        message=f"Winner: {best_name} ({best_score:.1f}/100)",
                        result={
                            "ok": True,
                            "take_id": take["id"],
                            "take": take,
                            "winner": best_name,
                            "score": best_score,
                            "breakdown": best_breakdown,
                            "candidates_tested": len(candidates),
                            "mir_backend": tune_res.get("mir_backend"),
                            "timing_shift_ms": tune_res.get("timing_shift_ms", 0),
                            "hotspots_fixed": len(hotspots),
                        },
                    )
            except Exception as exc:
                _update_job(job_id, status="error", stage="error", pct=0, message=str(exc), error=str(exc))
            finally:
                for tf in tmp_files:
                    try:
                        if tf.exists():
                            tf.unlink()
                    except OSError:
                        pass

        threading.Thread(target=_rerank_worker, daemon=True).start()
        return JSONResponse({"ok": True, "job_id": job_id, "mode": "rerank_inpaint"})

    def _run_auto_tune() -> dict[str, Any]:
        tdir = song_dir / takes_store.TAKES_DIRNAME
        tdir.mkdir(parents=True, exist_ok=True)
        tmp_out = tdir / f".tune_{os.getpid()}_{uuid.uuid4().hex[:8]}.notes.chart"
        try:
            takes_store.ensure_original_take(song_dir)
            res = player_tuner.tune_chart_from_play(
                song_dir, src_chart_p, tmp_out, body, SONGS_DIR,
            )
            val = validate_chart.validate_package(song_dir, chart_path_override=tmp_out)
            if not val.get("ok"):
                errs = "; ".join(val.get("errors") or ["validation failed"])
                raise ValueError(f"Tuned chart failed validation: {errs}")
            hotspots = (res.get("analysis") or {}).get("hotspots") or []
            region_bars = None
            region_ms = None
            if hotspots:
                region_bars = [hotspots[0]["bar_start"], hotspots[-1]["bar_end"]]
                region_ms = [hotspots[0]["start_ms"], hotspots[-1]["end_ms"]]
            take = takes_store.save_draft_take(
                song_dir,
                tmp_out,
                label=res["label"],
                kind="auto_tune",
                part=part,
                difficulty=diff,
                region_bars=region_bars,
                region_ms=region_ms,
                recipe="auto_tune",
            )
            return {
                "ok": True,
                "take_id": take["id"],
                "take": take,
                "summary": res["summary"],
                "timing_shift_ms": res["timing_shift_ms"],
                "hotspots_fixed": res["hotspots_fixed"],
                "mir_backend": res["mir_backend"],
                "analysis": res["analysis"],
                "profile": res["profile"],
                "recommended_controls": player_tuner.recommended_studio_controls(res["profile"]),
            }
        finally:
            if tmp_out.exists():
                try:
                    tmp_out.unlink()
                except OSError:
                    pass

    try:
        out = await run_in_threadpool(_run_auto_tune)
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc))
    return JSONResponse(out)


@app.post("/api/songs/{folder}/inpaint")
async def api_song_inpaint(folder: str, request: Request) -> JSONResponse:
    song_dir = _safe_song_dir(folder)
    chart_p = song_dir / "notes.chart"
    if not chart_p.is_file():
        raise HTTPException(status_code=404, detail="notes.chart not found")
    try:
        body = await request.json()
    except Exception:
        raise HTTPException(status_code=400, detail="Invalid JSON body")
    if not isinstance(body, dict):
        raise HTTPException(status_code=400, detail="Invalid JSON body")

    part = str(body.get("part") or "guitar").strip().lower()
    if part not in ("guitar", "bass", "drums"):
        raise HTTPException(status_code=400, detail="part must be guitar, bass, or drums")
    diff = str(body.get("difficulty") or "expert").strip().lower()
    if diff not in ("easy", "medium", "hard", "expert", "all"):
        raise HTTPException(status_code=400, detail="Invalid difficulty")
    do_sync = bool(body.get("sync", True))
    is_draft = bool(body.get("draft", True))
    label = str(body.get("label") or "").strip()
    recipe = str(body.get("recipe") or "").strip()
    region_bars = body.get("region_bars") if isinstance(body.get("region_bars"), list) else None
    region_ms = body.get("region_ms") if isinstance(body.get("region_ms"), list) else None

    if body.get("start_tick") is not None and body.get("end_tick") is not None:
        start_tick = max(0, int(body["start_tick"]))
        end_tick = max(start_tick + 192, int(body["end_tick"]))
    elif body.get("start_ms") is not None and body.get("end_ms") is not None:
        sections_raw = validate_chart.parse_chart(chart_p)
        tl = chart_inspector.ChartTimeline.from_sections(sections_raw)
        _, dur_sec = suno2ch._read_song_meta_from_ini(song_dir)
        bars = tl.build_bars(max(tl.ms_to_tick(dur_sec * 1000), tl.ms_to_tick(int(body["end_ms"]))))
        start_tick, end_tick = tl.snap_ms_range_to_bars(int(body["start_ms"]), int(body["end_ms"]), bars)
    else:
        raise HTTPException(status_code=400, detail="Provide start_tick/end_tick or start_ms/end_ms")

    if region_ms is None:
        sections_raw = validate_chart.parse_chart(chart_p)
        tl = chart_inspector.ChartTimeline.from_sections(sections_raw)
        region_ms = [tl.tick_to_ms(start_tick), tl.tick_to_ms(end_tick)]

    gen_options = _parse_gen_options(body)
    tries_raw = body.get("tries", 2)
    try:
        tries_val = max(1, min(4, int(tries_raw)))
    except Exception:
        tries_val = 2
    inpaint_spec = {
        "part": part,
        "difficulty": diff,
        "regions": [{"startTick": start_tick, "endTick": end_tick}],
        "tries": tries_val,
    }
    job_id = _create_job(f"Queued section regen for {folder}...")

    def worker() -> None:
        tmp_draft: Optional[Path] = None
        try:
            with _worker_lock:
                _update_job(job_id, status="running", stage="inpainting", pct=5, message=f"Generating draft for {part} section...")
                takes_store.ensure_original_take(song_dir)
                if is_draft:
                    tdir = song_dir / takes_store.TAKES_DIRNAME
                    tdir.mkdir(parents=True, exist_ok=True)
                    tmp_draft = tdir / f".draft_{job_id}.chart"
                res = suno2ch.inpaint_existing_song(
                    song_dir,
                    inpaint_spec=inpaint_spec,
                    gen_options=gen_options,
                    progress_cb=lambda st, p, m: _update_job(job_id, stage=st, pct=p, message=m),
                    out_chart_path=tmp_draft,
                )
                if is_draft and tmp_draft is not None:
                    draft_val = validate_chart.validate_package(song_dir, chart_path_override=tmp_draft)
                    if not draft_val.get("ok"):
                        errs = "; ".join(draft_val.get("errors") or ["validation failed"])
                        raise RuntimeError(f"Section redo validation failed: {errs}")
                    use_label = label or (
                        f"Bars {region_bars[0]}–{region_bars[1]}" if region_bars and len(region_bars) == 2 else "Section Redo"
                    )
                    if recipe and recipe.lower() not in use_label.lower():
                        use_label = f"{use_label} · {recipe.capitalize()}"
                    take_entry = takes_store.save_draft_take(
                        song_dir,
                        tmp_draft,
                        label=use_label,
                        kind="inpaint",
                        part=part,
                        difficulty="expert" if diff == "all" else diff,
                        region_bars=region_bars,
                        region_ms=region_ms,
                        seed=res.get("used_seed"),
                        recipe=recipe,
                        controls=gen_options,
                    )
                    res["take_id"] = take_entry["id"]
                    res["take"] = take_entry
                    res["draft"] = True
                    res["validation"] = draft_val
                    _update_job(
                        job_id,
                        status="done",
                        stage="done",
                        pct=100,
                        message=f"Draft ready to compare A/B! ({take_entry['label']})",
                        result=res,
                    )
                else:
                    val = validate_chart.validate_package(song_dir)
                    res["validation"] = val
                    if not val.get("ok"):
                        errs = "; ".join(val.get("errors") or ["validation failed"])
                        raise RuntimeError(f"Section redo validation failed: {errs}")
                    _clear_song_tombstone(folder)
                    smeta = {"sync_state": "skipped", "partial": False, "summary": "Sync skipped."}
                    if do_sync:
                        _update_job(job_id, stage="syncing", pct=97, message="Syncing updated chart...")
                        try:
                            res["sync"] = sync_song(folder)
                        except Exception as sync_exc:
                            res["sync"] = {"error": str(sync_exc)}
                        smeta = _summarize_sync(res.get("sync"))
                    res["sync_state"] = smeta["sync_state"]
                    res["partial"] = smeta["partial"]
                    msg = f"Updated {', '.join(res.get('updated_sections', []))}!"
                    if do_sync and smeta["partial"]:
                        msg += f" — {smeta['summary']}"
                    _update_job(
                        job_id,
                        status="done",
                        stage="done",
                        pct=100,
                        message=msg,
                        result=res,
                        sync=res.get("sync"),
                        sync_state=smeta["sync_state"],
                        partial=smeta["partial"],
                    )
        except Exception as exc:
            _update_job(job_id, status="error", stage="error", pct=0, message=str(exc), error=str(exc))
        finally:
            if tmp_draft is not None and tmp_draft.exists():
                tmp_draft.unlink(missing_ok=True)

    threading.Thread(target=worker, daemon=True).start()
    return JSONResponse({"ok": True, "job_id": job_id})


@app.delete("/api/songs/{folder}")
async def api_delete_song(folder: str, propagate: int = 1, delete_phone: int = 1) -> dict[str, Any]:
    from starlette.concurrency import run_in_threadpool
    me = _role()
    peer = _peer_role()
    res = await run_in_threadpool(delete_song_everywhere, folder, bool(propagate), bool(delete_phone))
    if propagate != 0 and res.get(me) == "already_absent" and res.get(peer) != "deleted" and res.get("phone") != "ok":
        raise HTTPException(status_code=404, detail="Song not found")
    return {"ok": True, "deleted": folder, "sync": res}


@app.post("/api/chart")
async def api_chart(
    file: Optional[UploadFile] = File(default=None),
    suno_url: str = Form(default=""),
    title: str = Form(default=""),
    artist: str = Form(default=""),
    album: str = Form(default=""),
    density: str = Form(default="auto"),
    preset: str = Form(default="standard"),
    nps: str = Form(default="auto"),
    chords: str = Form(default="auto"),
    hopos: str = Form(default="auto"),
    taps: str = Form(default="auto"),
    movement: str = Form(default="auto"),
    guidance_scale: str = Form(default="auto"),
    force_solo: str = Form(default="false"),
    cascade_hopo: str = Form(default="false"),
    audio_enhance: str = Form(default="true"),
    solos: str = Form(default="true"),
    seed_mode: str = Form(default="random"),
    seed: str = Form(default=""),
    parts: str = Form(default="guitar"),
    target: str = Form(default="auto"),
) -> JSONResponse:
    density = density if density in ("auto", "chill", "balanced", "shred") else "auto"
    gen_options = _parse_gen_options({
        "preset": preset,
        "nps": nps,
        "chords": chords,
        "hopos": hopos,
        "taps": taps,
        "movement": movement,
        "guidance_scale": guidance_scale,
        "force_solo": force_solo,
        "cascade_hopo": cascade_hopo,
        "audio_enhance": audio_enhance,
        "solos": solos,
        "seed_mode": seed_mode,
        "seed": seed,
        "parts": parts,
        "target": target,
    })
    suno_url = suno_url.strip()
    title_o = title.strip() or None
    artist_o = artist.strip() or None
    album_o = album.strip() or None

    cleanup_path: Optional[Path] = None
    source: str = ""
    meta_url: Optional[str] = None

    if file is not None and file.filename:
        ext = Path(file.filename).suffix.lower()
        if not ext:
            ctype = (file.content_type or "").split(";")[0].strip().lower()
            ext = _MIME_TO_EXT.get(ctype, ".mp3")
        if ext not in ALLOWED_MEDIA_EXTS:
            raise HTTPException(status_code=400, detail=f"Unsupported media format: {ext}")
        saved = UPLOAD_CACHE_DIR / f"{uuid.uuid4().hex}{ext}"
        written = 0
        try:
            with open(saved, "wb") as out:
                while True:
                    chunk = file.file.read(1024 * 1024)
                    if not chunk:
                        break
                    written += len(chunk)
                    if written > MAX_UPLOAD_BYTES:
                        raise HTTPException(status_code=413, detail="Upload too large (max 2 GB)")
                    out.write(chunk)
        except Exception:
            saved.unlink(missing_ok=True)
            raise
        source = str(saved)
        cleanup_path = saved
        meta_url = suno_url if suno_url else None
        if not title_o and (not meta_url or not suno2ch.extract_suno_id(meta_url)):
            title_o = Path(file.filename).stem.replace("_", " ").strip() or None
    elif suno_url:
        source = suno_url
    else:
        raise HTTPException(status_code=400, detail="Please upload an audio file or paste a Suno link.")

    job_id = _create_job("Queued...")

    t = threading.Thread(
        target=_run_chart_job,
        args=(job_id, source, meta_url, title_o, artist_o, album_o, density, cleanup_path, gen_options),
        daemon=True,
    )
    t.start()
    return JSONResponse({"ok": True, "job_id": job_id})


def _save_upload_bounded(up: UploadFile, dest_dir: Path, max_bytes_left: int) -> tuple[Path, int]:
    ext = Path(up.filename or "audio.mp3").suffix.lower()
    if not ext:
        ctype = (up.content_type or "").split(";")[0].strip().lower()
        ext = _MIME_TO_EXT.get(ctype, ".mp3")
    if ext not in ALLOWED_MEDIA_EXTS:
        raise HTTPException(status_code=400, detail=f"Unsupported media format: {ext}")
    dest_dir.mkdir(parents=True, exist_ok=True)
    saved = dest_dir / f"{uuid.uuid4().hex}{ext}"
    written = 0
    try:
        with open(saved, "wb") as out:
            while True:
                chunk = up.file.read(1024 * 1024)
                if not chunk:
                    break
                written += len(chunk)
                if written > max_bytes_left:
                    raise HTTPException(status_code=413, detail="Upload too large (max 500 MB)")
                out.write(chunk)
    except Exception:
        saved.unlink(missing_ok=True)
        raise
    return saved, written


@app.post("/api/batch")
async def api_batch(
    files: list[UploadFile] = File(default=[]),
    urls_json: str = Form(default="[]"),
    items_json: str = Form(default="[]"),
    artist: str = Form(default=""),
    album: str = Form(default=""),
    density: str = Form(default="auto"),
    preset: str = Form(default="standard"),
    nps: str = Form(default="auto"),
    chords: str = Form(default="auto"),
    hopos: str = Form(default="auto"),
    taps: str = Form(default="auto"),
    movement: str = Form(default="auto"),
    guidance_scale: str = Form(default="auto"),
    force_solo: str = Form(default="false"),
    cascade_hopo: str = Form(default="false"),
    audio_enhance: str = Form(default="true"),
    solos: str = Form(default="true"),
    seed_mode: str = Form(default="random"),
    seed: str = Form(default=""),
    parts: str = Form(default="guitar"),
    target: str = Form(default="auto"),
) -> JSONResponse:
    density = density if density in ("auto", "chill", "balanced", "shred") else "auto"
    gen_options = _parse_gen_options({
        "preset": preset, "nps": nps, "chords": chords, "hopos": hopos,
        "taps": taps, "movement": movement, "guidance_scale": guidance_scale,
        "force_solo": force_solo, "cascade_hopo": cascade_hopo,
        "audio_enhance": audio_enhance, "solos": solos,
        "seed_mode": seed_mode, "seed": seed, "parts": parts, "target": target,
    })
    try:
        raw_urls = json.loads(urls_json or "[]")
        urls = [str(u).strip() for u in (raw_urls if isinstance(raw_urls, list) else []) if str(u).strip()]
    except Exception:
        urls = [u.strip() for u in (urls_json or "").splitlines() if u.strip()]
    try:
        raw_meta = json.loads(items_json or "[]")
        meta_list = raw_meta if isinstance(raw_meta, list) else []
    except Exception:
        meta_list = []

    UPLOAD_CACHE_DIR.mkdir(parents=True, exist_ok=True)
    cleanup_paths: list[Path] = []
    batch_items: list[dict[str, Any]] = []
    remaining_bytes = MAX_UPLOAD_BYTES
    artist_def = artist.strip() or None
    album_def = album.strip() or None

    idx = 0
    for f in files:
        if not f or not f.filename:
            continue
        saved, used = _save_upload_bounded(f, UPLOAD_CACHE_DIR, remaining_bytes)
        remaining_bytes -= used
        cleanup_paths.append(saved)
        m = meta_list[idx] if idx < len(meta_list) and isinstance(meta_list[idx], dict) else {}
        t_val = str(m.get("title") or "").strip() or (Path(f.filename).stem.replace("_", " ").strip() or f"Track {idx + 1}")
        a_val = str(m.get("artist") or "").strip() or artist_def
        batch_items.append({"source": str(saved), "title": t_val, "artist": a_val, "album": album_def, "meta_url": None})
        idx += 1

    for u in urls:
        m = meta_list[idx] if idx < len(meta_list) and isinstance(meta_list[idx], dict) else {}
        t_val = str(m.get("title") or "").strip() or f"Link {idx + 1}"
        a_val = str(m.get("artist") or "").strip() or artist_def
        batch_items.append({"source": u, "title": t_val, "artist": a_val, "album": album_def, "meta_url": u})
        idx += 1

    if not batch_items:
        raise HTTPException(status_code=400, detail="Add at least one file or link for batch charting.")

    batch_id = _create_job(f"Queued {len(batch_items)} song(s)...")
    t = threading.Thread(
        target=_run_batch_job,
        args=(batch_id, batch_items, density, gen_options, cleanup_paths),
        daemon=True,
    )
    t.start()
    return JSONResponse({"ok": True, "job_id": batch_id, "count": len(batch_items)})


def _resolve_session_dir(session_id: str) -> Path:
    if not session_id or not all(ch in "0123456789abcdefABCDEF_-" for ch in session_id):
        raise HTTPException(status_code=400, detail="Invalid session_id")
    sdir = (SESSIONS_DIR / session_id).resolve()
    if sdir.parent != SESSIONS_DIR.resolve() or not sdir.is_dir():
        raise HTTPException(status_code=404, detail="Recording session not found")
    return sdir


@app.post("/api/session/analyze")
async def api_session_analyze(
    file: Optional[UploadFile] = File(default=None),
    title: str = Form(default=""),
    hints_json: str = Form(default="[]"),
    covers: list[UploadFile] = File(default=[]),
) -> JSONResponse:
    if file is None or not file.filename:
        raise HTTPException(status_code=400, detail="Please pick a recording file to analyze.")
    recording_splitter.prune_old_sessions(SESSIONS_DIR)
    session_id = uuid.uuid4().hex[:16]
    sdir = SESSIONS_DIR / session_id
    saved, _ = _save_upload_bounded(file, sdir, MAX_UPLOAD_BYTES)
    title_hint = title.strip() or Path(file.filename).stem.replace("_", " ").strip()
    try:
        parsed_hints = json.loads(hints_json or "[]")
        if not isinstance(parsed_hints, list):
            parsed_hints = []
    except Exception:
        parsed_hints = []
    covers_dir = sdir / "covers"
    for idx, cov in enumerate(covers):
        if cov and cov.filename:
            try:
                cov_saved, _ = _save_upload_bounded(cov, covers_dir, 4 * 1024 * 1024)
                target_cov = covers_dir / f"{idx}.jpg"
                os.replace(cov_saved, target_cov)
            except Exception:
                pass
    try:
        info = recording_splitter.analyze_recording(saved, sdir, title_hint=title_hint, hints=parsed_hints)
        # Keep preview.mp3 for playback & slicing; remove large original video if preview exists
        if Path(info["preview_path"]).is_file() and saved.suffix.lower() not in (".wav", ".flac"):
            try:
                saved.unlink()
            except OSError:
                pass
        return JSONResponse({
            "ok": True,
            "session_id": session_id,
            "title": title_hint or "Long Recording",
            "duration_ms": info["duration_ms"],
            "energy_bins": info["energy_bins"],
            "waveform_bins": info.get("waveform_bins", []),
            "segments": info["segments"],
        })
    except Exception as exc:
        shutil.rmtree(sdir, ignore_errors=True)
        raise HTTPException(status_code=500, detail=str(exc))


@app.get("/api/session/{session_id}/waveform")
def api_session_waveform(
    session_id: str,
    start_ms: int = 0,
    end_ms: Optional[int] = None,
    bins: int = 240,
) -> JSONResponse:
    sdir = _resolve_session_dir(session_id)
    data = recording_splitter.query_session_waveform(
        sdir,
        start_ms=max(0, start_ms),
        end_ms=end_ms,
        num_bins=bins,
    )
    return JSONResponse({"ok": True, **data})


@app.get("/api/session/{session_id}/audio")
def api_session_audio(session_id: str) -> FileResponse:
    sdir = _resolve_session_dir(session_id)
    prev = sdir / "preview.mp3"
    if not prev.is_file():
        raise HTTPException(status_code=404, detail="Session preview audio not found")
    return FileResponse(prev, media_type="audio/mpeg", filename="preview.mp3")


@app.post("/api/session/{session_id}/chart-segments")
async def api_session_chart_segments(session_id: str, request: Request) -> JSONResponse:
    sdir = _resolve_session_dir(session_id)
    preview_mp3 = sdir / "preview.mp3"
    if not preview_mp3.is_file():
        raise HTTPException(status_code=404, detail="Session audio not found")
    try:
        payload = await request.json()
    except Exception:
        raise HTTPException(status_code=400, detail="Invalid JSON body")

    segs = payload.get("segments") if isinstance(payload, dict) else None
    if not isinstance(segs, list) or not segs:
        raise HTTPException(status_code=400, detail="No segments selected")

    chosen = [s for s in segs if isinstance(s, dict) and s.get("include", True)]
    if not chosen:
        raise HTTPException(status_code=400, detail="Enable at least one track segment")

    controls = payload.get("controls") if isinstance(payload.get("controls"), dict) else {}
    gen_options = _parse_gen_options(controls)
    density = str(controls.get("density") or "auto")
    if density not in ("auto", "chill", "balanced", "shred"):
        density = "auto"
    default_artist = str(payload.get("artist") or "").strip() or None
    default_album = str(payload.get("album") or "").strip() or None

    slices_dir = sdir / "slices"
    batch_items: list[dict[str, Any]] = []
    cleanup_paths: list[Path] = []
    for idx, seg in enumerate(chosen, 1):
        try:
            start_ms = int(seg["start_ms"])
            end_ms = int(seg["end_ms"])
        except Exception:
            raise HTTPException(status_code=400, detail=f"Invalid segment timestamps at index {idx}")
        out_wav = slices_dir / f"slice_{idx}_{uuid.uuid4().hex[:6]}.wav"
        recording_splitter.slice_recording_segment(preview_mp3, out_wav, start_ms, end_ms)
        cleanup_paths.append(out_wav)
        seg_title = str(seg.get("title") or "").strip() or f"Track {idx}"
        seg_artist = str(seg.get("artist") or "").strip() or default_artist
        cov_idx = seg.get("cover_index", -1)
        cov_override: Optional[str] = None
        if isinstance(cov_idx, int) and cov_idx >= 0:
            cand_cov = sdir / "covers" / f"{cov_idx}.jpg"
            if cand_cov.is_file():
                cov_override = str(cand_cov)
        batch_items.append({
            "source": str(out_wav),
            "title": seg_title,
            "artist": seg_artist,
            "album": default_album,
            "meta_url": None,
            "cover_override": cov_override,
        })

    batch_id = _create_job(f"Queued {len(batch_items)} sliced track(s)...")
    t = threading.Thread(
        target=_run_batch_job,
        args=(batch_id, batch_items, density, gen_options, cleanup_paths),
        daemon=True,
    )
    t.start()
    return JSONResponse({"ok": True, "job_id": batch_id, "count": len(batch_items)})


@app.get("/api/jobs/{job_id}")
def api_job_status(job_id: str) -> dict[str, Any]:
    with _jobs_lock:
        job = _jobs.get(job_id)
    if not job:
        raise HTTPException(status_code=404, detail="Job not found")
    return job


@app.post("/api/jobs/cancel")
def api_jobs_cancel() -> dict[str, Any]:
    killed = suno2ch.cancel_active_jobs()
    cancelled_ids: list[str] = []
    with _jobs_lock:
        now = time.time()
        for jid, j in _jobs.items():
            if j.get("status") in ("queued", "running"):
                j["status"] = "error"
                j["stage"] = "cancelled"
                j["message"] = "Cancelled by user"
                j["error"] = "Cancelled by user"
                j["updated_at"] = now
                cancelled_ids.append(jid)
    return {"ok": True, "killed_processes": killed, "cancelled_jobs": cancelled_ids}


# ===================== All-device sync (Desktop <-> Gaming Laptop <-> Phone) =====================

# Peer PC addresses for cross-device song sync. Leave empty to disable peer sync.
# Prefer config.json (see /config.example.json); env vars override it.
_PEERS = _CFG.get("peers", {}) if isinstance(_CFG.get("peers", {}), dict) else {}
DESKTOP_TS = _real(os.environ.get("SUNO2CH_DESKTOP_TS", str(_PEERS.get("desktop", ""))).strip())
MSI_TS = _real(os.environ.get("SUNO2CH_MSI_TS", str(_PEERS.get("laptop", ""))).strip())
PHONE_SERIAL = _real(os.environ.get("SUNO2CH_PHONE_SERIAL", str(_CFG.get("phone_adb_serial", ""))).strip())
PHONE_SONGS_DIR = "/sdcard/Documents/Clone Hero/Songs"
BRIDGE_DIR_PC = Path.home() / "CloneHeroBridge"
_sync_lock = threading.Lock()
_ledger_lock = threading.Lock()


def _compute_song_sha256(song_dir: Path) -> str:
    h = hashlib.sha256()
    rel_files: list[tuple[str, Path]] = []
    if not song_dir.is_dir():
        return ""
    for f in sorted(song_dir.rglob("*")):
        if not f.is_file():
            continue
        rel = f.relative_to(song_dir)
        if any(part.startswith(".") for part in rel.parts):
            continue
        rel_files.append((rel.as_posix(), f))
    rel_files.sort(key=lambda item: item[0])
    for rel_name, fp in rel_files:
        fh = hashlib.sha256()
        try:
            with fp.open("rb") as fh_in:
                for chunk in iter(lambda: fh_in.read(65536), b""):
                    fh.update(chunk)
        except OSError:
            continue
        h.update(rel_name.encode("utf-8"))
        h.update(b"\0")
        h.update(fh.hexdigest().encode("ascii"))
        h.update(b"\n")
    return h.hexdigest()


def _update_tombstone_file(ledger_path: Path, key: str, entry: Optional[dict[str, Any]]) -> None:
    try:
        data: dict[str, Any] = {"file_cache": {}, "tombstones": {}}
        if ledger_path.is_file():
            loaded = json.loads(ledger_path.read_text(encoding="utf-8"))
            if isinstance(loaded, dict):
                data = {
                    "file_cache": loaded.get("file_cache") if isinstance(loaded.get("file_cache"), dict) else {},
                    "tombstones": loaded.get("tombstones") if isinstance(loaded.get("tombstones"), dict) else {},
                }
        tombs = data.setdefault("tombstones", {})
        if entry is None:
            if key not in tombs:
                return
            tombs.pop(key, None)
        else:
            prev = tombs.get(key)
            if isinstance(prev, dict) and float(prev.get("deleted_at") or 0.0) > float(entry.get("deleted_at") or 0.0):
                return
            tombs[key] = entry
        ledger_path.parent.mkdir(parents=True, exist_ok=True)
        fd, tmp_name = tempfile.mkstemp(prefix=".chcc_sync_", suffix=".tmp", dir=str(ledger_path.parent))
        try:
            with os.fdopen(fd, "w", encoding="utf-8") as f:
                f.write(json.dumps(data, indent=2))
            os.replace(tmp_name, ledger_path)
        finally:
            if os.path.exists(tmp_name):
                try:
                    os.unlink(tmp_name)
                except OSError:
                    pass
    except Exception:
        pass


def _record_song_tombstone(folder: str, deleted_sha256: str = "", deleted_at: Optional[float] = None) -> None:
    ts = round(float(deleted_at if deleted_at is not None else time.time()), 2)
    entry = {"deleted_at": ts, "deleted_sha256": str(deleted_sha256 or "")}
    with _ledger_lock:
        _update_tombstone_file(SONGS_DIR / SYNC_LEDGER_FILENAME, folder, entry)
        if SONGS_DIR.name == "Suno Originals":
            _update_tombstone_file(SONGS_DIR.parent / SYNC_LEDGER_FILENAME, f"Suno Originals/{folder}", entry)


def _clear_song_tombstone(folder: str) -> None:
    with _ledger_lock:
        _update_tombstone_file(SONGS_DIR / SYNC_LEDGER_FILENAME, folder, None)
        if SONGS_DIR.name == "Suno Originals":
            _update_tombstone_file(SONGS_DIR.parent / SYNC_LEDGER_FILENAME, f"Suno Originals/{folder}", None)


def _is_zip_symlink(info: zipfile.ZipInfo) -> bool:
    return ((info.external_attr >> 16) & 0o170000) == 0o120000


def _role() -> str:
    forced = os.environ.get("SUNO2CH_ROLE", "").strip().lower()
    if forced in ("desktop", "msi"):
        return forced
    return "msi" if "msi" in socket.gethostname().lower() else "desktop"


def _peer_role() -> str:
    return "desktop" if _role() == "msi" else "msi"


def _peer_base() -> str:
    ip = DESKTOP_TS if _peer_role() == "desktop" else MSI_TS
    if not ip:
        return ""
    return f"http://{ip}:18770/suno"


def _safe_song_dir(folder: str) -> Path:
    root = SONGS_DIR.resolve()
    target = (root / folder).resolve()
    if not _is_within_dir(target, root) or target == root:
        raise HTTPException(status_code=400, detail="Invalid folder")
    return target


def _zip_song(folder: str) -> bytes:
    src = _safe_song_dir(folder)
    if not src.is_dir():
        raise HTTPException(status_code=404, detail="Song not found")
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w", zipfile.ZIP_DEFLATED) as z:
        for f in sorted(src.rglob("*")):
            if f.is_file() and not any(part.startswith(".") for part in f.relative_to(src).parts):
                z.write(f, str(Path(folder) / f.relative_to(src)))
    return buf.getvalue()


def _extract_song_zip(data: bytes) -> str:
    try:
        zf_ctx = zipfile.ZipFile(io.BytesIO(data))
    except zipfile.BadZipFile:
        raise HTTPException(status_code=400, detail="Not a valid zip")
    with zf_ctx as z:
        infos = [info for info in z.infolist() if not info.is_dir()]
        if not infos:
            raise HTTPException(status_code=400, detail="Empty zip")
        if len(infos) > MAX_ZIP_ENTRIES:
            raise HTTPException(status_code=400, detail=f"Too many files in zip (max {MAX_ZIP_ENTRIES})")
        for info in infos:
            n = info.filename
            if _is_zip_symlink(info):
                raise HTTPException(status_code=400, detail=f"Symlink entry not allowed in zip: {n}")
            parts = Path(n.replace("\\", "/")).parts
            if n.startswith(("/", "\\")) or ".." in parts or (len(n) > 1 and n[1] == ":"):
                raise HTTPException(status_code=400, detail=f"Unsafe path in zip: {n}")
        names = [info.filename for info in infos]
        tops = {Path(n.replace("\\", "/")).parts[0] for n in names}
        has_top_dir = all(len(Path(n.replace("\\", "/")).parts) > 1 for n in names) and len(tops) == 1
        if not has_top_dir:
            raise HTTPException(status_code=400, detail="Zip must contain one song folder")
        folder = next(iter(tops))
        if folder.startswith(".") or folder in (".", ".."):
            raise HTTPException(status_code=400, detail="Invalid song folder name")
        chart_names = [Path(n).name.lower() for n in names]
        if "notes.chart" not in chart_names and not any(c.endswith(".sng") for c in chart_names):
            raise HTTPException(status_code=400, detail="Zip does not contain notes.chart")
        dest = _safe_song_dir(folder)
        tmp = SONGS_DIR / f".incoming_{uuid.uuid4().hex}"
        tmp.mkdir(parents=True, exist_ok=True)
        total_extracted = 0
        try:
            for info in infos:
                n = info.filename
                rel = Path(*Path(n.replace("\\", "/")).parts[1:])
                out = (tmp / rel).resolve()
                if not _is_within_dir(out, tmp):
                    raise HTTPException(status_code=400, detail=f"Unsafe path in zip: {n}")
                out.parent.mkdir(parents=True, exist_ok=True)
                with z.open(info) as srcf, open(out, "wb") as dstf:
                    while True:
                        chunk = srcf.read(256 * 1024)
                        if not chunk:
                            break
                        total_extracted += len(chunk)
                        if total_extracted > MAX_UNZIPPED_BYTES:
                            raise HTTPException(status_code=413, detail="Extracted zip exceeds size limit")
                        dstf.write(chunk)
            if (tmp / "song.ini").is_file() and (tmp / "song.ogg").is_file() and (tmp / "notes.chart").is_file():
                val = validate_chart.validate_package(tmp)
                if not val.get("ok"):
                    errs = "; ".join(val.get("errors") or ["validation failed"])
                    raise HTTPException(status_code=422, detail=f"Imported chart is invalid: {errs}")
            with takes_store.song_lock(dest):
                saved_takes: Optional[Path] = None
                old_backup: Optional[Path] = None
                if dest.exists():
                    existing_takes = dest / takes_store.TAKES_DIRNAME
                    if existing_takes.is_dir():
                        saved_takes = SONGS_DIR / f".replace_{uuid.uuid4().hex}_takes"
                        shutil.move(str(existing_takes), str(saved_takes))
                    old_backup = SONGS_DIR / f".replace_{uuid.uuid4().hex}"
                    shutil.move(str(dest), str(old_backup))
                try:
                    shutil.move(str(tmp), str(dest))
                    if saved_takes is not None and saved_takes.is_dir():
                        dst_takes = dest / takes_store.TAKES_DIRNAME
                        if dst_takes.exists():
                            shutil.rmtree(dst_takes, ignore_errors=True)
                        shutil.move(str(saved_takes), str(dst_takes))
                    if old_backup is not None and old_backup.exists():
                        shutil.rmtree(old_backup, ignore_errors=True)
                except Exception:
                    if old_backup is not None and old_backup.exists() and not dest.exists():
                        shutil.move(str(old_backup), str(dest))
                    if saved_takes is not None and saved_takes.is_dir() and dest.exists():
                        shutil.move(str(saved_takes), str(dest / takes_store.TAKES_DIRNAME))
                    raise
                finally:
                    if saved_takes is not None and saved_takes.exists():
                        shutil.rmtree(saved_takes, ignore_errors=True)
                    if old_backup is not None and old_backup.exists():
                        shutil.rmtree(old_backup, ignore_errors=True)
        finally:
            if tmp.exists():
                shutil.rmtree(tmp, ignore_errors=True)
    _clear_song_tombstone(folder)
    return folder


def _find_adb() -> Optional[Path]:
    cands = [
        BRIDGE_DIR_PC / "scrcpy" / "scrcpy-win64-v5.1" / "adb.exe",
        BRIDGE_DIR_PC / "platform-tools" / "adb.exe",
    ]
    for c in cands:
        if c.exists():
            return c
    found = shutil.which("adb")
    return Path(found) if found else None


def _adb_run(adb: Path, args: list[str], timeout: float = 120.0):
    import subprocess
    kwargs: dict[str, Any] = {}
    if os.name == "nt":
        kwargs["creationflags"] = 0x08000000
    return subprocess.run([str(adb), *args], capture_output=True, text=True, timeout=timeout, **kwargs)


def _adb_phone_serial(adb: Path) -> Optional[str]:
    try:
        out = _adb_run(adb, ["devices"], timeout=10).stdout or ""
    except Exception:
        return None
    serials = []
    for line in out.splitlines()[1:]:
        parts = line.split()
        if len(parts) >= 2 and parts[1] == "device":
            serials.append(parts[0])
    for sr in serials:
        if PHONE_SERIAL and PHONE_SERIAL in sr:
            return sr
    return serials[0] if serials else None


def _push_phone(folder: str) -> str:
    adb = _find_adb()
    if not adb:
        return "offline: adb not found on this PC"
    serial = _adb_phone_serial(adb)
    if not serial:
        return "offline: phone not connected via adb"
    src = _safe_song_dir(folder)
    if not src.is_dir():
        return "error: song folder missing"
    remote = f"{PHONE_SONGS_DIR}/Suno Originals/{folder}"
    try:
        r = _adb_run(adb, ["-s", serial, "shell", f"mkdir -p {shlex.quote(remote)} && touch {shlex.quote(PHONE_SONGS_DIR + '/.nomedia')} {shlex.quote(PHONE_SONGS_DIR + '/Suno Originals/.nomedia')}"], timeout=10)
        if r.returncode != 0:
            return "offline: " + ((r.stderr or r.stdout).strip()[:160] or "mkdir failed")
        pushed = 0
        for f in sorted(src.iterdir()):
            if f.is_file() and not f.name.startswith("."):
                r = _adb_run(adb, ["-s", serial, "push", str(f), f"{remote}/{f.name}"], timeout=45)
                if r.returncode != 0:
                    return "error: push " + f.name + " failed: " + ((r.stderr or r.stdout).strip()[:160])
                pushed += 1
        chk = _adb_run(adb, ["-s", serial, "shell", f"ls -1 {shlex.quote(remote)}"], timeout=10)
        names = {line.strip() for line in (chk.stdout or "").splitlines() if line.strip()}
        if "notes.chart" in names and ("song.ogg" in names or "guitar.ogg" in names):
            return "ok"
        return f"error: pushed {pushed} files but verify failed ({' '.join(sorted(names))[:120]})"
    except Exception as exc:
        return "error: " + str(exc)[:160]


def _http_json(url: str, data: Optional[bytes] = None, method: str = "GET", ctype: Optional[str] = None, timeout: float = 120.0) -> dict[str, Any]:
    req = urllib.request.Request(url, data=data, method=method)
    if ctype:
        req.add_header("Content-Type", ctype)
    for k, v in _auth_headers().items():
        req.add_header(k, v)
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        return json.loads(resp.read().decode("utf-8") or "{}")


def _phone_has_song(folder: str) -> Optional[bool]:
    adb = _find_adb()
    if not adb:
        return None
    serial = _adb_phone_serial(adb)
    if not serial:
        return None
    try:
        remote_dir = f"{PHONE_SONGS_DIR}/Suno Originals/{folder}"
        r = _adb_run(adb, ["-s", serial, "shell", f"ls -1 {shlex.quote(remote_dir)}"], timeout=20)
        return "notes.chart" in {line.strip() for line in (r.stdout or "").splitlines() if line.strip()}
    except Exception:
        return None


def _delete_phone_song(folder: str) -> str:
    if not folder or "/" in folder or "\\" in folder or folder in (".", "..") or ".." in Path(folder).parts:
        return "error: invalid folder name"
    _safe_song_dir(folder)
    adb = _find_adb()
    if not adb:
        return "offline: adb not found on this PC"
    serial = _adb_phone_serial(adb)
    if not serial:
        return "offline: phone not connected via adb"
    remote = f"{PHONE_SONGS_DIR}/Suno Originals/{folder}"
    try:
        r = _adb_run(adb, ["-s", serial, "shell", f"rm -rf {shlex.quote(remote)}"], timeout=20)
        if r.returncode != 0:
            return "error: " + ((r.stderr or r.stdout).strip()[:160] or "rm failed")
        return "ok"
    except Exception as exc:
        return "error: " + str(exc)[:160]


def delete_song_everywhere(folder: str, propagate: bool = True, delete_phone: bool = True) -> dict[str, Any]:
    """Delete a song folder locally, on the peer PC, and on the connected phone."""
    if not folder or "/" in folder or "\\" in folder or folder in (".", "..") or ".." in Path(folder).parts:
        raise HTTPException(status_code=400, detail="Invalid folder")
    with _sync_lock:
        me, peer = _role(), _peer_role()
        result: dict[str, Any] = {me: None, peer: None, "phone": None, "from": me}
        target = _safe_song_dir(folder)
        with takes_store.song_lock(target):
            pre_sha = _compute_song_sha256(target) if target.is_dir() else ""
            if target.exists():
                shutil.rmtree(target)
                result[me] = "deleted"
            else:
                result[me] = "already_absent"
            _record_song_tombstone(folder, deleted_sha256=pre_sha)

        phone_done = False
        peer_base = _peer_base()
        if propagate and peer_base:
            enc = urllib.parse.quote(folder, safe="")
            url = peer_base + f"/api/songs/{enc}?propagate=0&delete_phone=" + ("1" if delete_phone else "0")
            try:
                resp = _http_json(url, method="DELETE", timeout=30)
                peer_sync = resp.get("sync") if isinstance(resp.get("sync"), dict) else {}
                peer_state = peer_sync.get(peer)
                result[peer] = peer_state if peer_state else ("deleted" if resp.get("ok") else "error: " + str(resp)[:140])
                p_phone = peer_sync.get("phone") or resp.get("phone")
                if p_phone in ("ok", "deleted", "already_absent"):
                    result["phone"] = "ok" if p_phone in ("ok", "deleted") else p_phone
                    phone_done = True
                elif p_phone:
                    result["phone"] = p_phone
            except urllib.error.HTTPError as exc:
                if exc.code == 404:
                    result[peer] = "already_absent"
                else:
                    result[peer] = f"error: HTTP {exc.code}"
            except Exception as exc:
                result[peer] = "offline: " + str(exc)[:140]
        elif propagate:
            result[peer] = "skipped"
        else:
            result[peer] = "skipped"

        if delete_phone and not phone_done:
            local_phone = _delete_phone_song(folder)
            if local_phone == "ok":
                result["phone"] = "ok"
            elif result.get("phone") is None or str(result.get("phone")).startswith("offline"):
                result["phone"] = local_phone
        elif not delete_phone:
            result["phone"] = "skipped"
        if result.get("phone") is None:
            result["phone"] = "offline: no adb path to phone"
        return result


def sync_song(folder: str, propagate: bool = True, sync_phone: bool = True) -> dict[str, Any]:
    """Push a chart folder to the peer PC and the phone. Returns per-device results."""
    with _sync_lock:
        me, peer = _role(), _peer_role()
        result: dict[str, Any] = {me: "local", peer: None, "phone": None}
        phone_done = False
        peer_base = _peer_base()
        if propagate and peer_base:
            try:
                data = _zip_song(folder)
                url = peer_base + "/api/songs/import?propagate=0&sync_phone=" + ("1" if sync_phone else "0")
                resp = _http_json(url, data=data, method="POST", ctype="application/zip", timeout=300)
                result[peer] = "ok" if resp.get("ok") else "error: " + str(resp)[:160]
                if (resp.get("phone") or "") == "ok":
                    result["phone"] = "ok"
                    phone_done = True
                elif resp.get("phone"):
                    result["phone"] = resp.get("phone")
            except Exception as exc:
                result[peer] = "offline: " + str(exc)[:140]
        elif propagate:
            result[peer] = "skipped"
        if sync_phone and not phone_done:
            local_phone = _push_phone(folder)
            if local_phone == "ok":
                result["phone"] = "ok"
            elif result.get("phone") is None or str(result.get("phone")).startswith("offline"):
                result["phone"] = local_phone
        elif not sync_phone:
            result["phone"] = "skipped"
        if result.get("phone") is None:
            result["phone"] = "offline: no adb path to phone"
        result["from"] = me
        return result


@app.get("/api/songs/{folder}/zip")
def api_song_zip(folder: str):
    from fastapi.responses import Response
    data = _zip_song(folder)
    return Response(content=data, media_type="application/zip")


@app.post("/api/songs/import")
async def api_song_import(request: Request, propagate: int = 0, sync_phone: int = 0) -> dict[str, Any]:
    from starlette.concurrency import run_in_threadpool
    total = 0
    with tempfile.SpooledTemporaryFile(max_size=2 * 1024 * 1024) as spool:
        async for chunk in request.stream():
            if not chunk:
                continue
            total += len(chunk)
            if total > MAX_UPLOAD_BYTES:
                raise HTTPException(status_code=413, detail="Zip too large")
            spool.write(chunk)
        spool.seek(0)
        data = spool.read()
    folder = await run_in_threadpool(_extract_song_zip, data)
    out: dict[str, Any] = {"ok": True, "folder": folder, "host": socket.gethostname()}
    if sync_phone:
        out["phone"] = await run_in_threadpool(_push_phone, folder)
    if propagate:
        sync = await run_in_threadpool(sync_song, folder, True, bool(sync_phone))
        smeta = _summarize_sync(sync)
        out["sync"] = sync
        out["sync_state"] = smeta["sync_state"]
        out["partial"] = smeta["partial"]
    return out


@app.post("/api/songs/{folder}/sync")
async def api_song_sync(folder: str) -> dict[str, Any]:
    from starlette.concurrency import run_in_threadpool
    if not _safe_song_dir(folder).is_dir():
        raise HTTPException(status_code=404, detail="Song not found")
    sync = await run_in_threadpool(sync_song, folder, True, True)
    smeta = _summarize_sync(sync)
    return {
        "ok": not smeta["partial"],
        "folder": folder,
        "sync": sync,
        "sync_state": smeta["sync_state"],
        "partial": smeta["partial"],
        "message": smeta["summary"],
    }


@app.get("/api/songs/{folder}/phone-presence")
async def api_phone_presence(folder: str) -> dict[str, Any]:
    from starlette.concurrency import run_in_threadpool
    return {"folder": folder, "phone": await run_in_threadpool(_phone_has_song, folder)}


@app.get("/api/songs/{folder}/presence")
async def api_song_presence(folder: str) -> dict[str, Any]:
    from starlette.concurrency import run_in_threadpool

    def check() -> dict[str, Any]:
        import urllib.parse
        me, peer = _role(), _peer_role()
        peer_base = _peer_base()
        res: dict[str, Any] = {me: _safe_song_dir(folder).is_dir()}
        if peer_base:
            try:
                j = _http_json(peer_base + "/api/songs", timeout=8)
                res[peer] = any(sng.get("folder") == folder for sng in j.get("songs", []))
            except Exception:
                res[peer] = None
        else:
            res[peer] = None
        local_phone = _phone_has_song(folder)
        if local_phone is None and peer_base:
            try:
                j = _http_json(peer_base + "/api/songs/" + urllib.parse.quote(folder) + "/phone-presence", timeout=30)
                local_phone = j.get("phone")
            except Exception:
                local_phone = None
        res["phone"] = local_phone
        return res

    return {"folder": folder, "presence": await run_in_threadpool(check)}



@app.get("/", response_class=HTMLResponse)
def index() -> HTMLResponse:
    return HTMLResponse(UI_HTML_PATH.read_text(encoding="utf-8"))


if __name__ == "__main__":
    uvicorn.run(app, host=get_bind_host(), port=PORT, log_level="info", log_config=None)
