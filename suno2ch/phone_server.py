#!/usr/bin/env python3
"""Suno2CH Mobile Phone Upload Web Server (Companion to Clone Hero Bridge on port 18771)."""

from __future__ import annotations

import sys

import configparser
import json
import os
import shlex
import shutil
import socket
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from pathlib import Path
from typing import Any, Optional

import uvicorn
from fastapi import FastAPI, File, Form, HTTPException, Request, UploadFile
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import FileResponse, HTMLResponse, JSONResponse

import chart_inspector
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

PORT = int(os.environ.get("SUNO2CH_PORT", "18771"))
DEFAULT_SONGS_DIR = Path.home() / "CloneHeroBridge" / "Songs" / "Suno Originals"
SONGS_DIR = Path(os.environ.get("SUNO2CH_SONGS_DIR", str(DEFAULT_SONGS_DIR)))
UPLOAD_CACHE_DIR = Path(os.environ.get("SUNO2CH_UPLOAD_DIR", str(Path(__file__).parent / "uploads")))
BRIDGE_STATUS_URL = os.environ.get("CH_BRIDGE_URL", "http://127.0.0.1:18770/status")
UI_HTML_PATH = Path(__file__).parent / "mobile_ui.html"

MAX_UPLOAD_BYTES = 120 * 1024 * 1024
MAX_UNZIPPED_BYTES = 200 * 1024 * 1024
MAX_JOBS_RETAINED = 100

SONGS_DIR.mkdir(parents=True, exist_ok=True)
UPLOAD_CACHE_DIR.mkdir(parents=True, exist_ok=True)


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

app = FastAPI(title="Suno2CH Phone Studio", version="1.0.0")
app.add_middleware(CORSMiddleware, allow_origins=["*"], allow_methods=["*"], allow_headers=["*"])

_jobs_lock = threading.Lock()
_jobs: dict[str, dict[str, Any]] = {}
_worker_lock = threading.Lock()


def _check_bridge_online() -> bool:
    try:
        with urllib.request.urlopen(BRIDGE_STATUS_URL, timeout=1.2) as r:
            return r.status == 200
    except Exception:
        return False


def _update_job(job_id: str, **kwargs: Any) -> None:
    with _jobs_lock:
        if job_id in _jobs:
            _jobs[job_id].update(kwargs)
            _jobs[job_id]["updated_at"] = time.time()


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

    return {
        "presetId": preset,
        "nps": _nps(raw.get("nps")),
        "knobChords": _knob(raw.get("chords") if "chords" in raw else raw.get("knobChords")),
        "knobHopos": _knob(raw.get("hopos") if "hopos" in raw else raw.get("knobHopos")),
        "knobTaps": _knob(raw.get("taps") if "taps" in raw else raw.get("knobTaps")),
        "knobMovement": _knob(raw.get("movement") if "movement" in raw else raw.get("knobMovement")),
        "guidanceScale": _guidance(raw.get("guidance_scale") if "guidance_scale" in raw else raw.get("guidanceScale")),
        "forceSolo": _bool(raw.get("force_solo") if "force_solo" in raw else raw.get("forceSolo"), False),
        "solos": _bool(raw.get("solos"), True),
        "seedMode": seed_mode,
        "seed": seed_val,
        "parts": valid_parts,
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
                for idx, u in enumerate(urls, 1):
                    def sub_cb(st: str, p: int, m: str, i: int = idx, n: int = len(urls)) -> None:
                        overall = int(((i - 1) + (p / 100.0)) * 100.0 / n)
                        _update_job(job_id, stage=st, pct=overall, message=f"[{i}/{n}] {m}")
                    res = suno2ch.chart_song(
                        u, SONGS_DIR, artist_override=artist, album_override=album,
                        density=density, progress_cb=sub_cb, gen_options=gen_options,
                    )
                    res["validation"] = validate_chart.validate_package(Path(res["song_dir"]))
                    try:
                        res["sync"] = sync_song(res["folder_name"])
                    except Exception as sync_exc:
                        res["sync"] = {"error": str(sync_exc)}
                    results.append(res)
                _update_job(
                    job_id, status="done", stage="done", pct=100,
                    message=f"Charted {len(results)} songs to Clone Hero!",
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
                _update_job(job_id, stage="syncing", pct=97, message="Syncing to Desktop, MSI and Phone...")
                try:
                    res["sync"] = sync_song(res["folder_name"])
                except Exception as sync_exc:
                    res["sync"] = {"error": str(sync_exc)}
                _update_job(
                    job_id,
                    status="done",
                    stage="done",
                    pct=100,
                    message=f"Ready in Clone Hero! ({res['title']} · {res['bpm']} BPM)",
                    result=res,
                    sync=res.get("sync"),
                )
    except Exception as exc:
        _update_job(job_id, status="error", stage="error", pct=0, message=str(exc), error=str(exc))
    finally:
        if cleanup_file and cleanup_file.exists():
            try:
                cleanup_file.unlink()
            except Exception:
                pass


def _list_charted_songs() -> list[dict[str, Any]]:
    songs: list[dict[str, Any]] = []
    if not SONGS_DIR.exists():
        return songs
    for d in sorted(SONGS_DIR.iterdir(), key=lambda p: p.stat().st_mtime, reverse=True):
        if not d.is_dir():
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
        "hostname": socket.gethostname(),
        "port": PORT,
        "songs_dir": str(SONGS_DIR),
        "device": dev,
        "gpu_name": gpu_name,
        "bridge_online": _check_bridge_online(),
        "song_count": len(_list_charted_songs()),
        "engine": "v3-fretformer3" if suno2ch.autochart_available() else "v2-python",
        "autochart_ready": suno2ch.autochart_available(),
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
    try:
        take = await run_in_threadpool(takes_store.apply_take, song_dir, take_id)
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc))
    except FileNotFoundError:
        raise HTTPException(status_code=404, detail="Take not found")
    await run_in_threadpool(suno2ch.update_song_ini_for_chart, song_dir, song_dir / "notes.chart")
    val = await run_in_threadpool(validate_chart.validate_package, song_dir)
    sync_job_id: Optional[str] = None
    if do_sync:
        sync_job_id = _create_job(f"Syncing {folder} to all devices...")
        def _bg_sync() -> None:
            try:
                _update_job(sync_job_id, status="running", stage="syncing", pct=30, message="Syncing to Desktop, MSI & Phone...")
                sres = sync_song(folder)
                _update_job(sync_job_id, status="done", stage="done", pct=100, message="Synced to all devices!", sync=sres)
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
                    res["validation"] = validate_chart.validate_package(
                        song_dir, chart_path_override=takes_store.resolve_take_chart_path(song_dir, take_entry["id"])
                    )
                    _update_job(
                        job_id,
                        status="done",
                        stage="done",
                        pct=100,
                        message=f"Draft ready to compare! ({take_entry['label']})",
                        result=res,
                    )
                else:
                    res["validation"] = validate_chart.validate_package(song_dir)
                    if do_sync:
                        _update_job(job_id, stage="syncing", pct=97, message="Syncing re-rolled chart...")
                        try:
                            res["sync"] = sync_song(folder)
                        except Exception as sync_exc:
                            res["sync"] = {"error": str(sync_exc)}
                    _update_job(
                        job_id,
                        status="done",
                        stage="done",
                        pct=100,
                        message=f"Re-rolled! ({res['title']} · seed {res.get('used_seed')})",
                        result=res,
                        sync=res.get("sync"),
                    )
        except Exception as exc:
            _update_job(job_id, status="error", stage="error", pct=0, message=str(exc), error=str(exc))
        finally:
            if tmp_draft is not None and tmp_draft.exists():
                tmp_draft.unlink(missing_ok=True)

    threading.Thread(target=worker, daemon=True).start()
    return JSONResponse({"ok": True, "job_id": job_id})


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
                    res["validation"] = validate_chart.validate_package(
                        song_dir, chart_path_override=takes_store.resolve_take_chart_path(song_dir, take_entry["id"])
                    )
                    _update_job(
                        job_id,
                        status="done",
                        stage="done",
                        pct=100,
                        message=f"Draft ready to compare A/B! ({take_entry['label']})",
                        result=res,
                    )
                else:
                    res["validation"] = validate_chart.validate_package(song_dir)
                    if do_sync:
                        _update_job(job_id, stage="syncing", pct=97, message="Syncing updated chart...")
                        try:
                            res["sync"] = sync_song(folder)
                        except Exception as sync_exc:
                            res["sync"] = {"error": str(sync_exc)}
                    _update_job(
                        job_id,
                        status="done",
                        stage="done",
                        pct=100,
                        message=f"Updated {', '.join(res.get('updated_sections', []))}!",
                        result=res,
                        sync=res.get("sync"),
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
    solos: str = Form(default="true"),
    seed_mode: str = Form(default="random"),
    seed: str = Form(default=""),
    parts: str = Form(default="guitar"),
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
        "solos": solos,
        "seed_mode": seed_mode,
        "seed": seed,
        "parts": parts,
    })
    suno_url = suno_url.strip()
    title_o = title.strip() or None
    artist_o = artist.strip() or None
    album_o = album.strip() or None

    cleanup_path: Optional[Path] = None
    source: str = ""
    meta_url: Optional[str] = None

    if file is not None and file.filename:
        ext = Path(file.filename).suffix.lower() or ".mp3"
        if ext not in (".mp3", ".wav", ".m4a", ".ogg", ".flac", ".aac"):
            raise HTTPException(status_code=400, detail=f"Unsupported audio format: {ext}")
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
                        raise HTTPException(status_code=413, detail="Upload too large (max 120 MB)")
                    out.write(chunk)
        except Exception:
            saved.unlink(missing_ok=True)
            raise
        source = str(saved)
        cleanup_path = saved
        meta_url = suno_url if suno_url else None
        if not title_o and not meta_url:
            title_o = Path(file.filename).stem.replace("_", " ").strip()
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


@app.get("/api/jobs/{job_id}")
def api_job_status(job_id: str) -> dict[str, Any]:
    with _jobs_lock:
        job = _jobs.get(job_id)
    if not job:
        raise HTTPException(status_code=404, detail="Job not found")
    return job


# ===================== All-device sync (Desktop <-> Gaming Laptop <-> Phone) =====================
import io
import zipfile

# Peer PC addresses for cross-device song sync. Leave empty to disable peer sync.
# Prefer config.json (see /config.example.json); env vars override it.
def _load_config() -> dict:
    for cand in (os.environ.get("CHCC_CONFIG", ""), str(Path.home() / "CloneHeroBridge" / "config.json"),
                 str(Path(__file__).resolve().parent / "config.json")):
        if cand and Path(cand).is_file():
            try:
                return json.loads(Path(cand).read_text(encoding="utf-8"))
            except Exception:
                pass
    return {}

_CFG = _load_config()
_PEERS = _CFG.get("peers", {}) if isinstance(_CFG.get("peers", {}), dict) else {}
DESKTOP_TS = os.environ.get("SUNO2CH_DESKTOP_TS", str(_PEERS.get("desktop", ""))).strip()
MSI_TS = os.environ.get("SUNO2CH_MSI_TS", str(_PEERS.get("laptop", ""))).strip()
PHONE_SERIAL = os.environ.get("SUNO2CH_PHONE_SERIAL", str(_CFG.get("phone_adb_serial", ""))).strip()


def _real(value: str) -> str:
    """Treat unfilled <PLACEHOLDER> values from config.example.json as unset."""
    return "" if value.startswith("<") else value


DESKTOP_TS = _real(DESKTOP_TS)
MSI_TS = _real(MSI_TS)
PHONE_SERIAL = _real(PHONE_SERIAL)
PHONE_SONGS_DIR = "/sdcard/Documents/Clone Hero/Songs"
BRIDGE_DIR_PC = Path.home() / "CloneHeroBridge"
_sync_lock = threading.Lock()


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
        names = [n for n in z.namelist() if not n.endswith("/")]
        if not names:
            raise HTTPException(status_code=400, detail="Empty zip")
        for n in names:
            parts = Path(n.replace("\\", "/")).parts
            if n.startswith(("/", "\\")) or ".." in parts or (len(n) > 1 and n[1] == ":"):
                raise HTTPException(status_code=400, detail=f"Unsafe path in zip: {n}")
        tops = {Path(n.replace("\\", "/")).parts[0] for n in names}
        has_top_dir = all(len(Path(n.replace("\\", "/")).parts) > 1 for n in names) and len(tops) == 1
        if not has_top_dir:
            raise HTTPException(status_code=400, detail="Zip must contain one song folder")
        folder = next(iter(tops))
        chart_names = [Path(n).name.lower() for n in names]
        if "notes.chart" not in chart_names and not any(c.endswith(".sng") for c in chart_names):
            raise HTTPException(status_code=400, detail="Zip does not contain notes.chart")
        dest = _safe_song_dir(folder)
        tmp = SONGS_DIR / f".incoming_{uuid.uuid4().hex}"
        tmp.mkdir(parents=True, exist_ok=True)
        total_extracted = 0
        try:
            for n in names:
                rel = Path(*Path(n.replace("\\", "/")).parts[1:])
                out = (tmp / rel).resolve()
                if not _is_within_dir(out, tmp):
                    raise HTTPException(status_code=400, detail=f"Unsafe path in zip: {n}")
                out.parent.mkdir(parents=True, exist_ok=True)
                with z.open(n) as srcf, open(out, "wb") as dstf:
                    while True:
                        chunk = srcf.read(256 * 1024)
                        if not chunk:
                            break
                        total_extracted += len(chunk)
                        if total_extracted > MAX_UNZIPPED_BYTES:
                            raise HTTPException(status_code=413, detail="Extracted zip exceeds size limit")
                        dstf.write(chunk)
            if dest.exists():
                shutil.rmtree(dest)
            shutil.move(str(tmp), str(dest))
        finally:
            if tmp.exists():
                shutil.rmtree(tmp, ignore_errors=True)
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
        r = _adb_run(adb, ["-s", serial, "shell", f"mkdir -p {shlex.quote(remote)}"], timeout=20)
        if r.returncode != 0:
            return "offline: " + ((r.stderr or r.stdout).strip()[:160] or "mkdir failed")
        pushed = 0
        for f in sorted(src.iterdir()):
            if f.is_file() and not f.name.startswith("."):
                r = _adb_run(adb, ["-s", serial, "push", str(f), f"{remote}/{f.name}"], timeout=180)
                if r.returncode != 0:
                    return "error: push " + f.name + " failed: " + ((r.stderr or r.stdout).strip()[:160])
                pushed += 1
        chk = _adb_run(adb, ["-s", serial, "shell", f"ls -1 {shlex.quote(remote)}"], timeout=20)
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
        if target.exists():
            shutil.rmtree(target)
            result[me] = "deleted"
        else:
            result[me] = "already_absent"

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
    data = await request.body()
    if len(data) > 120 * 1024 * 1024:
        raise HTTPException(status_code=413, detail="Zip too large")
    folder = await run_in_threadpool(_extract_song_zip, data)
    out: dict[str, Any] = {"ok": True, "folder": folder, "host": socket.gethostname()}
    if sync_phone:
        out["phone"] = await run_in_threadpool(_push_phone, folder)
    if propagate:
        out["sync"] = await run_in_threadpool(sync_song, folder, True, bool(sync_phone))
    return out


@app.post("/api/songs/{folder}/sync")
async def api_song_sync(folder: str) -> dict[str, Any]:
    from starlette.concurrency import run_in_threadpool
    if not _safe_song_dir(folder).is_dir():
        raise HTTPException(status_code=404, detail="Song not found")
    sync = await run_in_threadpool(sync_song, folder, True, True)
    return {"ok": True, "folder": folder, "sync": sync}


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
    uvicorn.run(app, host="0.0.0.0", port=PORT, log_level="info", log_config=None)
