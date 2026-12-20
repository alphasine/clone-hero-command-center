#!/usr/bin/env python3
"""Non-destructive take storage under song_dir/.takes/ for A/B compare & undo."""

from __future__ import annotations

import json
import os
import re
import shutil
import tempfile
import threading
import time
from pathlib import Path
from typing import Any, Optional

import chart_inspector

TAKES_DIRNAME = ".takes"
INDEX_FILENAME = "index.json"
MAX_TAKES = 20
_SAFE_TAKE_RE = re.compile(r"^[a-zA-Z0-9_-]{1,32}$")
_SONG_LOCKS_GUARD = threading.Lock()
_SONG_LOCKS: dict[str, threading.RLock] = {}


def song_lock(song_dir: Path) -> threading.RLock:
    """Return a re-entrant per-song lock shared across takes, apply, reroll, inpaint, and delete."""
    key = str(song_dir.resolve())
    with _SONG_LOCKS_GUARD:
        lock = _SONG_LOCKS.get(key)
        if lock is None:
            lock = threading.RLock()
            _SONG_LOCKS[key] = lock
        return lock


def _takes_dir(song_dir: Path) -> Path:
    return song_dir / TAKES_DIRNAME


def _index_path(song_dir: Path) -> Path:
    return _takes_dir(song_dir) / INDEX_FILENAME


def _safe_take_id(take_id: str) -> str:
    clean = str(take_id or "").strip()
    if not _SAFE_TAKE_RE.match(clean):
        raise ValueError(f"Invalid take_id: {take_id}")
    return clean


def _read_index(song_dir: Path) -> dict[str, Any]:
    p = _index_path(song_dir)
    if not p.is_file():
        return {"active_take_id": None, "next_seq": 1, "takes": []}
    return json.loads(p.read_text(encoding="utf-8"))


def _write_index(song_dir: Path, data: dict[str, Any]) -> None:
    tdir = _takes_dir(song_dir)
    tdir.mkdir(parents=True, exist_ok=True)
    fd, tmp_name = tempfile.mkstemp(prefix=".index_", suffix=".tmp.json", dir=str(tdir))
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as f:
            f.write(json.dumps(data, indent=2))
        os.replace(tmp_name, _index_path(song_dir))
    finally:
        if os.path.exists(tmp_name):
            try:
                os.unlink(tmp_name)
            except OSError:
                pass


def _atomic_copy(src: Path, dst: Path) -> None:
    dst.parent.mkdir(parents=True, exist_ok=True)
    fd, tmp_name = tempfile.mkstemp(prefix=f".tmp_{dst.stem}_", suffix=dst.suffix or ".tmp", dir=str(dst.parent))
    os.close(fd)
    try:
        shutil.copy2(src, tmp_name)
        os.replace(tmp_name, dst)
    finally:
        if os.path.exists(tmp_name):
            try:
                os.unlink(tmp_name)
            except OSError:
                pass


def _stats_for_notes(notes: list[list[int]], span_sec: float) -> dict[str, Any]:
    note_count = len(notes)
    chords = 0
    hopos = 0
    taps = 0
    for n in notes:
        mask, flags = int(n[2]), int(n[3])
        if mask & (mask - 1):
            chords += 1
        if flags & chart_inspector.FLAG_HOPO:
            hopos += 1
        if flags & chart_inspector.FLAG_TAP:
            taps += 1
    avg_nps = round(note_count / max(1.0, span_sec), 2) if note_count else 0.0
    return {
        "notes": note_count,
        "nps": avg_nps,
        "chords": chords,
        "hopos": hopos,
        "taps": taps,
    }


def compute_take_summary(
    chart_path: Path,
    part: str = "guitar",
    difficulty: str = "expert",
    region_ms: Optional[tuple[int, int]] = None,
) -> dict[str, Any]:
    parsed = chart_inspector.parse_chart_for_preview(chart_path)
    p_key = part if part in parsed["parts"] else "guitar"
    p_tracks = parsed["parts"].get(p_key, {})
    d_key = difficulty if difficulty in p_tracks else (
        "expert" if "expert" in p_tracks else next(iter(p_tracks.keys()), "expert")
    )
    track = p_tracks.get(d_key, {"notes": [], "star_power": []})
    notes = track.get("notes", [])
    if len(notes) >= 2:
        full_span = max(1.0, (notes[-1][0] - notes[0][0]) / 1000.0)
    else:
        full_span = max(1.0, parsed.get("duration_ms", 1000) / 1000.0)
    full_stats = _stats_for_notes(notes, full_span)
    summary: dict[str, Any] = {
        "note_count": full_stats["notes"],
        "avg_nps": full_stats["nps"],
        "chords": full_stats["chords"],
        "hopos": full_stats["hopos"],
        "taps": full_stats["taps"],
        "star_power": len(track.get("star_power", [])),
        "available_parts": parsed.get("available_parts", ["guitar"]),
    }
    if region_ms is not None:
        s_ms, e_ms = int(region_ms[0]), int(region_ms[1])
        r_notes = [n for n in notes if s_ms <= n[0] <= e_ms]
        r_span = max(1.0, (e_ms - s_ms) / 1000.0)
        summary["region_stats"] = _stats_for_notes(r_notes, r_span)
    return summary


def ensure_original_take(song_dir: Path) -> dict[str, Any]:
    with song_lock(song_dir):
        idx_p = _index_path(song_dir)
        live_chart = song_dir / "notes.chart"
        if idx_p.is_file():
            data = _read_index(song_dir)
            if data.get("takes"):
                return data
        if not live_chart.is_file():
            return {"active_take_id": None, "next_seq": 1, "takes": []}

        tdir = _takes_dir(song_dir)
        tdir.mkdir(parents=True, exist_ok=True)
        orig_id = "take_001"
        orig_path = tdir / f"{orig_id}.chart"
        _atomic_copy(live_chart, orig_path)
        summary = compute_take_summary(orig_path, part="guitar", difficulty="expert")
        data = {
            "active_take_id": orig_id,
            "next_seq": 2,
            "takes": [
                {
                    "id": orig_id,
                    "label": "Original",
                    "kind": "original",
                    "part": "guitar",
                    "difficulty": "expert",
                    "recipe": "",
                    "seed": None,
                    "region_bars": None,
                    "region_ms": None,
                    "created_at": time.time(),
                    "summary": summary,
                    "diff_vs_active": None,
                }
            ],
        }
        _write_index(song_dir, data)
        return data


def save_draft_take(
    song_dir: Path,
    chart_path: Path,
    *,
    label: str,
    kind: str,
    part: str = "guitar",
    difficulty: str = "expert",
    region_bars: Optional[list[int]] = None,
    region_ms: Optional[list[int]] = None,
    seed: Optional[int] = None,
    recipe: str = "",
    controls: Optional[dict[str, Any]] = None,
) -> dict[str, Any]:
    with song_lock(song_dir):
        return _save_draft_take_locked(
            song_dir,
            chart_path,
            label=label,
            kind=kind,
            part=part,
            difficulty=difficulty,
            region_bars=region_bars,
            region_ms=region_ms,
            seed=seed,
            recipe=recipe,
            controls=controls,
        )


def _save_draft_take_locked(
    song_dir: Path,
    chart_path: Path,
    *,
    label: str,
    kind: str,
    part: str = "guitar",
    difficulty: str = "expert",
    region_bars: Optional[list[int]] = None,
    region_ms: Optional[list[int]] = None,
    seed: Optional[int] = None,
    recipe: str = "",
    controls: Optional[dict[str, Any]] = None,
) -> dict[str, Any]:
    data = ensure_original_take(song_dir)
    seq = int(data.get("next_seq", 1))
    take_id = f"take_{seq:03d}"
    tdir = _takes_dir(song_dir)
    dest = tdir / f"{take_id}.chart"
    _atomic_copy(chart_path, dest)

    diff_key = difficulty if difficulty in ("easy", "medium", "hard", "expert") else "expert"
    r_tuple = (int(region_ms[0]), int(region_ms[1])) if region_ms and len(region_ms) == 2 else None
    new_sum = compute_take_summary(dest, part=part, difficulty=diff_key, region_ms=r_tuple)

    # Compare against current live chart
    live_chart = song_dir / "notes.chart"
    diff_vs_active: Optional[dict[str, Any]] = None
    if live_chart.is_file():
        old_sum = compute_take_summary(live_chart, part=part, difficulty=diff_key, region_ms=r_tuple)
        if r_tuple is not None and "region_stats" in new_sum and "region_stats" in old_sum:
            ns, os_ = new_sum["region_stats"], old_sum["region_stats"]
            diff_vs_active = {
                "delta_notes": int(ns["notes"] - os_["notes"]),
                "delta_nps": round(ns["nps"] - os_["nps"], 2),
                "delta_chords": int(ns["chords"] - os_["chords"]),
                "delta_hopos": int(ns["hopos"] - os_["hopos"]),
                "delta_taps": int(ns["taps"] - os_["taps"]),
            }
        else:
            diff_vs_active = {
                "delta_notes": int(new_sum["note_count"] - old_sum["note_count"]),
                "delta_nps": round(new_sum["avg_nps"] - old_sum["avg_nps"], 2),
                "delta_chords": int(new_sum["chords"] - old_sum["chords"]),
                "delta_hopos": int(new_sum["hopos"] - old_sum["hopos"]),
                "delta_taps": int(new_sum["taps"] - old_sum["taps"]),
            }

    entry: dict[str, Any] = {
        "id": take_id,
        "label": str(label or f"Take {seq}").strip()[:60],
        "kind": kind,
        "part": part,
        "difficulty": diff_key,
        "recipe": str(recipe or ""),
        "seed": int(seed) if seed is not None else None,
        "region_bars": [int(region_bars[0]), int(region_bars[1])] if region_bars and len(region_bars) == 2 else None,
        "region_ms": [int(r_tuple[0]), int(r_tuple[1])] if r_tuple is not None else None,
        "created_at": time.time(),
        "summary": new_sum,
        "diff_vs_active": diff_vs_active,
        "controls": controls or {},
    }

    takes = list(data.get("takes", []))
    takes.append(entry)
    active_id = data.get("active_take_id")

    # Prune oldest non-active, non-take_001 drafts if exceeding MAX_TAKES
    while len(takes) > MAX_TAKES:
        drop_idx = next(
            (i for i, t in enumerate(takes) if t["id"] != active_id and t["id"] != "take_001"),
            None,
        )
        if drop_idx is None:
            break
        dropped = takes.pop(drop_idx)
        (tdir / f"{dropped['id']}.chart").unlink(missing_ok=True)

    data["takes"] = takes
    data["next_seq"] = seq + 1
    _write_index(song_dir, data)
    return {**entry, "is_active": False}


def list_takes(song_dir: Path) -> dict[str, Any]:
    with song_lock(song_dir):
        data = ensure_original_take(song_dir)
        tdir = _takes_dir(song_dir)
        active_id = data.get("active_take_id")
        valid_takes = []
        for t in data.get("takes", []):
            if (tdir / f"{t['id']}.chart").is_file():
                valid_takes.append({**t, "is_active": t["id"] == active_id})
        valid_takes.sort(key=lambda t: t.get("created_at", 0.0), reverse=True)
        return {
            "ok": True,
            "active_take_id": active_id,
            "takes": valid_takes,
        }


def resolve_take_chart_path(song_dir: Path, take_id: Optional[str]) -> Path:
    with song_lock(song_dir):
        if not take_id or str(take_id).strip().lower() == "live":
            live = song_dir / "notes.chart"
            if not live.is_file():
                raise FileNotFoundError("notes.chart not found")
            return live
        safe_id = _safe_take_id(take_id)
        target = _takes_dir(song_dir) / f"{safe_id}.chart"
        if not target.is_file():
            raise FileNotFoundError(f"Take not found: {safe_id}")
        return target


def apply_take(song_dir: Path, take_id: str) -> dict[str, Any]:
    with song_lock(song_dir):
        data = ensure_original_take(song_dir)
        safe_id = _safe_take_id(take_id)
        src = _takes_dir(song_dir) / f"{safe_id}.chart"
        if not src.is_file():
            raise FileNotFoundError(f"Take not found: {safe_id}")
        _atomic_copy(src, song_dir / "notes.chart")
        data["active_take_id"] = safe_id
        _write_index(song_dir, data)
        entry = next((t for t in data.get("takes", []) if t["id"] == safe_id), {"id": safe_id})
        return {**entry, "is_active": True}


def delete_take(song_dir: Path, take_id: str) -> dict[str, Any]:
    with song_lock(song_dir):
        data = ensure_original_take(song_dir)
        safe_id = _safe_take_id(take_id)
        if safe_id == data.get("active_take_id"):
            raise ValueError("Cannot delete the currently active live take.")
        takes = data.get("takes", [])
        before = len(takes)
        data["takes"] = [t for t in takes if t["id"] != safe_id]
        if len(data["takes"]) == before:
            raise FileNotFoundError(f"Take not found: {safe_id}")
        (_takes_dir(song_dir) / f"{safe_id}.chart").unlink(missing_ok=True)
        _write_index(song_dir, data)
        return {"ok": True, "deleted": safe_id}
