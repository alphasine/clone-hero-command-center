"""Long recording analyzer & segment slicer for Suno2CH Studio.

Extracts a seekable mono preview audio track, computes an RMS energy waveform,
auto-detects silence/gap boundaries between songs, and slices chosen ranges.
"""

from __future__ import annotations

import json
import math
import os
import shutil
import struct
import subprocess
import time
from pathlib import Path
from typing import Any

try:
    import numpy as np
except Exception:  # pragma: no cover - fallback if numpy unavailable
    np = None  # type: ignore[assignment]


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


def _compute_rich_waveform_bytes(
    pcm_s16le: bytes,
    sample_rate: int = 8000,
    frame_ms: int = 50,
) -> tuple[int, bytes]:
    """Compute quantized 5-byte-per-frame [rms, peak, low, mid, high] (0..255) waveform."""
    total_samples = len(pcm_s16le) // 2
    if total_samples <= 0:
        return 0, b""
    duration_ms = int((total_samples * 1000) / sample_rate)
    frame_samples = max(1, (sample_rate * frame_ms) // 1000)
    n_frames = max(1, total_samples // frame_samples)
    used_samples = n_frames * frame_samples

    if np is not None and used_samples >= frame_samples:
        arr = np.frombuffer(pcm_s16le[: used_samples * 2], dtype="<i2").astype(np.float32) / 32768.0
        frames = arr.reshape(n_frames, frame_samples)
        rms = np.sqrt(np.mean(frames * frames, axis=1) + 1e-12)
        peak = np.max(np.abs(frames), axis=1)

        win = np.hanning(frame_samples).astype(np.float32)
        spec = np.abs(np.fft.rfft(frames * win, axis=1))
        freqs = np.fft.rfftfreq(frame_samples, d=1.0 / float(sample_rate))
        low_mask = (freqs >= 20.0) & (freqs < 260.0)
        mid_mask = (freqs >= 260.0) & (freqs < 2200.0)
        high_mask = freqs >= 2200.0

        low = np.sqrt(np.mean(spec[:, low_mask] ** 2, axis=1) + 1e-12) if np.any(low_mask) else np.zeros(n_frames, dtype=np.float32)
        mid = np.sqrt(np.mean(spec[:, mid_mask] ** 2, axis=1) + 1e-12) if np.any(mid_mask) else np.zeros(n_frames, dtype=np.float32)
        high = np.sqrt(np.mean(spec[:, high_mask] ** 2, axis=1) + 1e-12) if np.any(high_mask) else np.zeros(n_frames, dtype=np.float32)

        def _norm_amp(v: "np.ndarray", gamma: float) -> "np.ndarray":
            p10 = float(np.percentile(v, 10))
            p96 = float(np.percentile(v, 96))
            fl = p10 * 0.80
            sp = max(1e-6, p96 - fl)
            return np.power(np.clip((v - fl) / sp, 0.0, 1.0), gamma)

        rms_n = _norm_amp(rms, 1.15)
        peak_n = np.maximum(rms_n, _norm_amp(peak, 0.90))

        # Normalize each frequency band by its 92nd percentile so RGB reflects spectral character
        low_n = low / max(1e-6, float(np.percentile(low, 92)))
        mid_n = mid / max(1e-6, float(np.percentile(mid, 92)))
        high_n = high / max(1e-6, float(np.percentile(high, 92)))
        band_max = np.maximum(1e-6, np.maximum(low_n, np.maximum(mid_n, high_n)))
        low_c = np.clip(low_n / band_max, 0.0, 1.0)
        mid_c = np.clip(mid_n / band_max, 0.0, 1.0)
        high_c = np.clip(high_n / band_max, 0.0, 1.0)

        stacked = np.stack([rms_n, peak_n, low_c, mid_c, high_c], axis=1)
        q = np.clip(np.rint(stacked * 255.0), 0, 255).astype(np.uint8)
        return duration_ms, q.tobytes()

    # Pure-Python fallback if numpy is absent
    samples = struct.unpack(f"<{used_samples}h", pcm_s16le[: used_samples * 2])
    out = bytearray(n_frames * 5)
    raw_rms: list[float] = []
    raw_pk: list[float] = []
    for i in range(n_frames):
        seg = samples[i * frame_samples : (i + 1) * frame_samples]
        sq = sum(s * s for s in seg)
        raw_rms.append(math.sqrt(sq / len(seg)) / 32768.0)
        raw_pk.append(max(abs(s) for s in seg) / 32768.0)
    s_rms = sorted(raw_rms)
    p10 = s_rms[int(len(s_rms) * 0.10)]
    p96 = max(p10 + 1e-4, s_rms[int(len(s_rms) * 0.96)])
    for i in range(n_frames):
        r = max(0.0, min(1.0, (raw_rms[i] - p10 * 0.8) / (p96 - p10 * 0.8))) ** 1.15
        p = max(r, max(0.0, min(1.0, (raw_pk[i] - p10 * 0.8) / (p96 - p10 * 0.8))) ** 0.90)
        out[i * 5 + 0] = int(round(r * 255))
        out[i * 5 + 1] = int(round(p * 255))
        out[i * 5 + 2] = 100
        out[i * 5 + 3] = 220
        out[i * 5 + 4] = 120
    return duration_ms, bytes(out)


def downsample_rich_waveform(
    raw_bytes: bytes,
    duration_ms: int,
    frame_ms: int = 50,
    start_ms: int = 0,
    end_ms: int | None = None,
    num_bins: int = DEFAULT_ENERGY_BINS,
) -> list[dict[str, float]]:
    """Downsample [start_ms, end_ms] of 5-byte-per-frame waveform into num_bins dicts."""
    n_frames = len(raw_bytes) // 5
    if n_frames <= 0 or duration_ms <= 0 or num_bins <= 0:
        return []
    s_ms = max(0, min(start_ms, max(0, duration_ms - 100)))
    e_ms = duration_ms if end_ms is None else max(s_ms + 100, min(duration_ms, end_ms))

    f0 = max(0, min(n_frames - 1, int(s_ms // frame_ms)))
    f1 = max(f0 + 1, min(n_frames, int(math.ceil(e_ms / frame_ms))))
    span_frames = f1 - f0

    bins: list[dict[str, float]] = []
    for b in range(num_bins):
        i0 = f0 + int(b * span_frames / num_bins)
        i1 = f0 + max(int(b * span_frames / num_bins) + 1, int((b + 1) * span_frames / num_bins))
        i0 = max(f0, min(f1 - 1, i0))
        i1 = max(i0 + 1, min(f1, i1))
        count = i1 - i0
        rms_sum = 0
        pk_max = 0
        low_sum = 0
        mid_sum = 0
        high_sum = 0
        for idx in range(i0, i1):
            base = idx * 5
            rms_sum += raw_bytes[base]
            pk = raw_bytes[base + 1]
            if pk > pk_max:
                pk_max = pk
            low_sum += raw_bytes[base + 2]
            mid_sum += raw_bytes[base + 3]
            high_sum += raw_bytes[base + 4]
        bins.append({
            "rms": round((rms_sum / count) / 255.0, 3),
            "peak": round(pk_max / 255.0, 3),
            "low": round((low_sum / count) / 255.0, 3),
            "mid": round((mid_sum / count) / 255.0, 3),
            "high": round((high_sum / count) / 255.0, 3),
        })
    return bins


def query_session_waveform(
    session_dir: Path,
    start_ms: int = 0,
    end_ms: int | None = None,
    num_bins: int = 240,
) -> dict[str, Any]:
    """Read cached high-res waveform.bin for a recording session and slice [start_ms, end_ms]."""
    meta_path = session_dir / "waveform_meta.json"
    bin_path = session_dir / "waveform.bin"
    if not meta_path.is_file() or not bin_path.is_file():
        return {"duration_ms": 0, "start_ms": start_ms, "end_ms": end_ms or 0, "waveform_bins": []}
    meta = json.loads(meta_path.read_text(encoding="utf-8"))
    duration_ms = int(meta.get("duration_ms", 0))
    frame_ms = int(meta.get("frame_ms", 50))
    raw_bytes = bin_path.read_bytes()
    s_ms = max(0, min(start_ms, max(0, duration_ms - 100)))
    e_ms = duration_ms if end_ms is None else max(s_ms + 100, min(duration_ms, end_ms))
    bins = downsample_rich_waveform(
        raw_bytes,
        duration_ms=duration_ms,
        frame_ms=frame_ms,
        start_ms=s_ms,
        end_ms=e_ms,
        num_bins=max(32, min(480, int(num_bins))),
    )
    return {
        "duration_ms": duration_ms,
        "start_ms": s_ms,
        "end_ms": e_ms,
        "waveform_bins": bins,
    }


def snap_hints_to_audio_gaps(
    pcm_s16le: bytes,
    hints: list[dict[str, Any]],
    duration_ms: int,
    sample_rate: int = 8000,
    search_window_ms: int = 1500,
) -> list[dict[str, Any]]:
    """Refine visual OCR/cover segment boundaries to the quietest audio dip within +-search_window_ms."""
    if not hints or duration_ms <= 0:
        return []
    total_samples = len(pcm_s16le) // 2
    frame_samples = max(1, sample_rate // 10)  # 100ms frames
    frame_rms: list[float] = []
    if total_samples > 0:
        samples = struct.unpack(f"<{total_samples}h", pcm_s16le[: total_samples * 2])
        for start in range(0, total_samples, frame_samples):
            chunk = samples[start : start + frame_samples]
            if chunk:
                frame_rms.append(math.sqrt(sum(s * s for s in chunk) / len(chunk)))

    cleaned: list[dict[str, Any]] = []
    for idx, h in enumerate(hints):
        s_ms = max(0, min(duration_ms - 1000, int(h.get("start_ms", 0))))
        e_ms = max(s_ms + 1000, min(duration_ms, int(h.get("end_ms", duration_ms))))
        cleaned.append({
            "start_ms": s_ms,
            "end_ms": e_ms,
            "title": str(h.get("title") or f"Track {idx + 1}").strip() or f"Track {idx + 1}",
            "artist": str(h.get("artist") or "").strip(),
            "cover_index": int(h.get("cover_index", idx if h.get("has_cover") else -1)),
            "include": bool(h.get("include", True)),
        })

    if not cleaned:
        return []
    cleaned[0]["start_ms"] = 0
    cleaned[-1]["end_ms"] = duration_ms

    if frame_rms:
        for i in range(len(cleaned) - 1):
            approx_ms = cleaned[i]["end_ms"]
            lo_ms = max(cleaned[i]["start_ms"] + 5000, approx_ms - search_window_ms)
            hi_ms = min(cleaned[i + 1]["end_ms"] - 5000, approx_ms + search_window_ms)
            if hi_ms > lo_ms:
                f0 = max(0, min(len(frame_rms) - 1, lo_ms // 100))
                f1 = max(f0 + 1, min(len(frame_rms), (hi_ms // 100) + 1))
                best_f = min(range(f0, f1), key=lambda fi: frame_rms[fi])
                snapped = max(lo_ms, min(hi_ms, best_f * 100 + 50))
                cleaned[i]["end_ms"] = snapped
                cleaned[i + 1]["start_ms"] = snapped

    return cleaned


def analyze_recording(
    src_path: Path,
    session_dir: Path,
    title_hint: str = "",
    num_bins: int = DEFAULT_ENERGY_BINS,
    hints: list[dict[str, Any]] | None = None,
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
    used_hints = False
    if hints:
        snapped = snap_hints_to_audio_gaps(res_pcm.stdout, hints, duration_ms, sample_rate=8000)
        if snapped:
            segments = snapped
            used_hints = True
    frame_ms = 50
    _, rich_bytes = _compute_rich_waveform_bytes(res_pcm.stdout, sample_rate=8000, frame_ms=frame_ms)
    if rich_bytes:
        (session_dir / "waveform.bin").write_bytes(rich_bytes)
        (session_dir / "waveform_meta.json").write_text(
            json.dumps({"duration_ms": duration_ms, "frame_ms": frame_ms}),
            encoding="utf-8",
        )
    waveform_bins = downsample_rich_waveform(
        rich_bytes, duration_ms=duration_ms, frame_ms=frame_ms, start_ms=0, end_ms=duration_ms, num_bins=num_bins
    )

    clean_hint = title_hint.strip()
    if not used_hints:
        if clean_hint and len(segments) > 1:
            for i, seg in enumerate(segments, 1):
                seg["title"] = f"{clean_hint} Pt {i}"
        elif clean_hint and len(segments) == 1:
            segments[0]["title"] = clean_hint

    return {
        "duration_ms": duration_ms,
        "energy_bins": energy_bins,
        "waveform_bins": waveform_bins,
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
