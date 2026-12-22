"""Long recording analyzer & segment slicer for Suno2CH Studio.

Extracts a seekable mono preview audio track, computes an RMS energy waveform,
auto-detects silence/gap boundaries between songs, and slices chosen ranges.
"""

from __future__ import annotations

import math
import os
import shutil
import struct
import subprocess
import time
from pathlib import Path
from typing import Any


_NO_WINDOW = getattr(subprocess, "CREATE_NO_WINDOW", 0)
DEFAULT_ENERGY_BINS = 320
MIN_SEGMENT_MS = 12_000


def _find_ffmpeg() -> str:
    found = shutil.which("ffmpeg")
    if found:
        return found
    for cand in (
        Path(os.environ.get("LOCALAPPDATA", "")) / "Microsoft" / "WinGet" / "Links" / "ffmpeg.exe",
        Path("C:/ffmpeg/bin/ffmpeg.exe"),
    ):
        if cand.is_file():
            return str(cand)
    raise RuntimeError("ffmpeg not found on PATH; cannot analyze or slice recording")


def prune_old_sessions(sessions_root: Path, max_age_sec: float = 6 * 3600.0, keep_max: int = 6) -> None:
    if not sessions_root.is_dir():
        return
    now = time.time()
    dirs = [d for d in sessions_root.iterdir() if d.is_dir()]
    dirs.sort(key=lambda d: d.stat().st_mtime, reverse=True)
    for idx, d in enumerate(dirs):
        try:
            age = now - d.stat().st_mtime
            if idx >= keep_max or age > max_age_sec:
                shutil.rmtree(d, ignore_errors=True)
        except OSError:
            pass


def _compute_energy_and_cuts(
    pcm_s16le: bytes,
    sample_rate: int = 8000,
    num_bins: int = DEFAULT_ENERGY_BINS,
    min_silence_ms: int = 1400,
    min_track_ms: int = 20_000,
) -> tuple[int, list[float], list[dict[str, Any]]]:
    total_samples = len(pcm_s16le) // 2
    if total_samples <= 0:
        return 0, [0.0] * num_bins, []

    duration_ms = int((total_samples * 1000) / sample_rate)
    samples = struct.unpack(f"<{total_samples}h", pcm_s16le[: total_samples * 2])

    # 1. Compute 100ms RMS frames for accurate silence detection
    frame_samples = max(1, sample_rate // 10)  # 100ms
    frame_rms: list[float] = []
    for start in range(0, total_samples, frame_samples):
        chunk = samples[start : start + frame_samples]
        if not chunk:
            continue
        sq = sum(s * s for s in chunk)
        frame_rms.append(math.sqrt(sq / len(chunk)))

    if not frame_rms:
        return duration_ms, [0.0] * num_bins, [{"start_ms": 0, "end_ms": duration_ms, "title": "Track 1", "include": True}]

    sorted_rms = sorted(frame_rms)
    p10 = sorted_rms[min(len(sorted_rms) - 1, int(len(sorted_rms) * 0.10))]
    p95 = sorted_rms[min(len(sorted_rms) - 1, int(len(sorted_rms) * 0.95))]
    non_zero = [v for v in sorted_rms if v > 0.0]
    med = non_zero[len(non_zero) // 2] if non_zero else 0.0
    floor = p10 * 0.85
    span = max(1.0, p95 - floor)

    # 2. Downsample into num_bins high-contrast normalized [0.0..1.0] energy bars
    bins: list[float] = []
    n_frames = len(frame_rms)
    for b in range(num_bins):
        i0 = int(b * n_frames / num_bins)
        i1 = max(i0 + 1, int((b + 1) * n_frames / num_bins))
        win = frame_rms[i0:min(n_frames, i1)]
        avg_val = sum(win) / len(win)
        scaled = max(0.0, min(1.0, (avg_val - floor) / span))
        bins.append(round(scaled ** 1.35, 3))

    # 3. Detect silence gaps between songs
    silence_thresh = max(40.0, min(med * 0.22, p95 * 0.10))
    min_silence_frames = max(3, min_silence_ms // 100)

    silent_runs: list[tuple[int, int]] = []
    run_start: int | None = None
    for idx, val in enumerate(frame_rms):
        if val <= silence_thresh:
            if run_start is None:
                run_start = idx
        else:
            if run_start is not None:
                if idx - run_start >= min_silence_frames:
                    silent_runs.append((run_start, idx))
                run_start = None
    if run_start is not None and len(frame_rms) - run_start >= min_silence_frames:
        silent_runs.append((run_start, len(frame_rms)))

    # Convert interior silence runs into split midpoints
    cut_points_ms: list[int] = []
    for s_idx, e_idx in silent_runs:
        s_ms = s_idx * 100
        e_ms = min(duration_ms, e_idx * 100)
        if s_ms <= 2000 or e_ms >= duration_ms - 2000:
            continue
        mid_ms = (s_ms + e_ms) // 2
        if not cut_points_ms or (mid_ms - cut_points_ms[-1]) >= min_track_ms:
            cut_points_ms.append(mid_ms)

    # Build segments from cut points
    bounds = [0] + cut_points_ms + [duration_ms]
    segments: list[dict[str, Any]] = []
    track_idx = 1
    for i in range(len(bounds) - 1):
        seg_s = bounds[i]
        seg_e = bounds[i + 1]
        if seg_e - seg_s < MIN_SEGMENT_MS and len(bounds) > 2:
            continue
        segments.append({
            "start_ms": seg_s,
            "end_ms": seg_e,
            "title": f"Track {track_idx}",
            "include": True,
        })
        track_idx += 1

    if not segments:
        segments = [{"start_ms": 0, "end_ms": duration_ms, "title": "Track 1", "include": True}]

    return duration_ms, bins, segments


def analyze_recording(
    src_path: Path,
    session_dir: Path,
    title_hint: str = "",
    num_bins: int = DEFAULT_ENERGY_BINS,
) -> dict[str, Any]:
    """Extract seekable MP3 preview, compute RMS energy bins, and auto-detect song boundaries."""
    ffmpeg = _find_ffmpeg()
    session_dir.mkdir(parents=True, exist_ok=True)
    preview_mp3 = session_dir / "preview.mp3"

    # 1. Extract seekable mono MP3 preview for instant scrubbing on Android
    cmd_prev = [
        ffmpeg, "-y", "-hide_banner", "-loglevel", "error",
        "-i", str(src_path),
        "-vn", "-ac", "1", "-ar", "22050", "-b:a", "96k",
        str(preview_mp3),
    ]
    res_prev = subprocess.run(cmd_prev, capture_output=True, text=True, timeout=180, creationflags=_NO_WINDOW)
    if res_prev.returncode != 0 or not preview_mp3.is_file():
        raise RuntimeError(f"Audio extraction failed: {(res_prev.stderr or '').strip()[:200]}")

    # 2. Decode fast 8kHz mono PCM to compute waveform & silence cuts
    cmd_pcm = [
        ffmpeg, "-hide_banner", "-loglevel", "error",
        "-i", str(preview_mp3),
        "-f", "s16le", "-acodec", "pcm_s16le", "-ac", "1", "-ar", "8000",
        "pipe:1",
    ]
    res_pcm = subprocess.run(cmd_pcm, capture_output=True, timeout=120, creationflags=_NO_WINDOW)
    if res_pcm.returncode != 0 or not res_pcm.stdout:
        raise RuntimeError("Failed to analyze recording audio waveform")

    duration_ms, energy_bins, segments = _compute_energy_and_cuts(res_pcm.stdout, sample_rate=8000, num_bins=num_bins)
    clean_hint = title_hint.strip()
    if clean_hint and len(segments) > 1:
        for i, seg in enumerate(segments, 1):
            seg["title"] = f"{clean_hint} Pt {i}"
    elif clean_hint and len(segments) == 1:
        segments[0]["title"] = clean_hint

    return {
        "duration_ms": duration_ms,
        "energy_bins": energy_bins,
        "segments": segments,
        "preview_path": str(preview_mp3),
    }


def slice_recording_segment(
    src_audio: Path,
    out_wav: Path,
    start_ms: int,
    end_ms: int,
) -> Path:
    """Slice [start_ms, end_ms] from recording into a clean 44.1kHz stereo WAV for charting."""
    if end_ms <= start_ms + 1000:
        raise ValueError(f"Segment too short: {start_ms}ms..{end_ms}ms")
    ffmpeg = _find_ffmpeg()
    out_wav.parent.mkdir(parents=True, exist_ok=True)
    start_sec = max(0.0, start_ms / 1000.0)
    end_sec = end_ms / 1000.0
    cmd = [
        ffmpeg, "-y", "-hide_banner", "-loglevel", "error",
        "-ss", f"{start_sec:.3f}",
        "-to", f"{end_sec:.3f}",
        "-i", str(src_audio),
        "-vn", "-ar", "44100", "-ac", "2",
        str(out_wav),
    ]
    res = subprocess.run(cmd, capture_output=True, text=True, timeout=120, creationflags=_NO_WINDOW)
    if res.returncode != 0 or not out_wav.is_file() or out_wav.stat().st_size < 1024:
        raise RuntimeError(f"Slice failed ({start_sec:.1f}s..{end_sec:.1f}s): {(res.stderr or '').strip()[:180]}")
    return out_wav
