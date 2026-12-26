#!/usr/bin/env python3
"""Pure-ONNX Music Information Retrieval (MIR) analyzer for Suno2CH.

Runs Spotify Basic Pitch's `nmp.onnx` model directly via `onnxruntime` without
importing `basic_pitch` (whose `__init__.py` eagerly imports TensorFlow, which
crashes on NumPy 2.x). Falls back gracefully to a fast NumPy/SciPy spectral-flux
onset + harmonic pitch estimator if ONNX Runtime or `nmp.onnx` is unavailable.
"""

from __future__ import annotations

import importlib.util
import json
import os
import subprocess
import sys
import threading
import wave
from pathlib import Path
from typing import Any, Optional

import numpy as np

# Basic Pitch ICASSP 2022 ONNX contract (verified against nmp.onnx)
AUDIO_SAMPLE_RATE = 22050
AUDIO_N_SAMPLES = 43844
FFT_HOP = 256
ANNOTATIONS_FPS = AUDIO_SAMPLE_RATE / FFT_HOP  # 86.1328125 fps (~11.61 ms/frame)
N_OVERLAPPING_FRAMES = 30
OVERLAP_LEN = N_OVERLAPPING_FRAMES * FFT_HOP  # 7680 samples
HOP_SIZE = AUDIO_N_SAMPLES - OVERLAP_LEN  # 36164 samples
HALF_OVERLAP_FRAMES = N_OVERLAPPING_FRAMES // 2  # 15 frames
MIDI_OFFSET = 21  # A0

_ONNX_INPUT_NAME = "serving_default_input_2:0"
_ONNX_OUT_NOTE = "StatefulPartitionedCall:1"
_ONNX_OUT_ONSET = "StatefulPartitionedCall:2"
_ONNX_OUT_CONTOUR = "StatefulPartitionedCall:0"

_CACHE_VERSION = 1
_SESSION_LOCK = threading.Lock()
_ONNX_SESSION: Any = None
_ONNX_PATH: Optional[Path] = None
_ONNX_LOAD_FAILED = False


def find_basic_pitch_onnx() -> Optional[Path]:
    """Locate `nmp.onnx` via env var, local models dir, or sys.path without importing basic_pitch."""
    candidates: list[Path] = []
    env_p = os.environ.get("SUNO2CH_BASIC_PITCH_ONNX", "").strip()
    if env_p:
        candidates.append(Path(env_p))
    here = Path(__file__).resolve().parent
    candidates.append(here / "models" / "nmp.onnx")
    candidates.append(here / "autochart_models" / "nmp.onnx")
    for entry in sys.path:
        if not entry:
            continue
        p = Path(entry) / "basic_pitch" / "saved_models" / "icassp_2022" / "nmp.onnx"
        candidates.append(p)
    for cand in candidates:
        try:
            if cand.is_file() and cand.stat().st_size > 10_000:
                return cand
        except OSError:
            continue
    return None


def _get_onnx_session() -> tuple[Any, Optional[Path]]:
    """Lazy-load a singleton onnxruntime.InferenceSession for `nmp.onnx`."""
    global _ONNX_SESSION, _ONNX_PATH, _ONNX_LOAD_FAILED
    if _ONNX_SESSION is not None:
        return _ONNX_SESSION, _ONNX_PATH
    if _ONNX_LOAD_FAILED:
        return None, None
    with _SESSION_LOCK:
        if _ONNX_SESSION is not None:
            return _ONNX_SESSION, _ONNX_PATH
        if _ONNX_LOAD_FAILED:
            return None, None
        onnx_path = find_basic_pitch_onnx()
        if onnx_path is None:
            _ONNX_LOAD_FAILED = True
            return None, None
        try:
            import onnxruntime as ort

            avail = set(ort.get_available_providers())
            preferred = [p for p in ("CUDAExecutionProvider", "DmlExecutionProvider", "CPUExecutionProvider") if p in avail]
            if not preferred:
                preferred = ["CPUExecutionProvider"]
            sess = None
            try:
                sess = ort.InferenceSession(str(onnx_path), providers=preferred)
            except Exception:
                sess = ort.InferenceSession(str(onnx_path), providers=["CPUExecutionProvider"])
            _ONNX_SESSION = sess
            _ONNX_PATH = onnx_path
            return _ONNX_SESSION, _ONNX_PATH
        except Exception:
            _ONNX_LOAD_FAILED = True
            return None, None


def get_mir_capabilities() -> dict[str, Any]:
    """Inspect available MIR backends without importing TensorFlow or heavy modules."""
    onnx_path = find_basic_pitch_onnx()
    has_ort = importlib.util.find_spec("onnxruntime") is not None
    has_beat_this = importlib.util.find_spec("beat_this") is not None
    has_audio_sep = importlib.util.find_spec("audio_separator") is not None
    has_demucs = importlib.util.find_spec("demucs") is not None
    return {
        "basic_pitch_onnx": bool(has_ort and onnx_path is not None),
        "basic_pitch_path": str(onnx_path) if onnx_path is not None else None,
        "onnxruntime": has_ort,
        "beat_this": has_beat_this,
        "bs_roformer": has_audio_sep,
        "demucs": has_demucs,
    }


def _decode_audio_mono_22k(
    audio_path: Path,
    start_ms: int = 0,
    end_ms: Optional[int] = None,
) -> tuple[np.ndarray, int]:
    """Decode audio slice to mono float32 at AUDIO_SAMPLE_RATE via ffmpeg (or wave fallback)."""
    cmd = ["ffmpeg", "-nostdin", "-v", "error"]
    start_s = max(0.0, float(start_ms) / 1000.0)
    if start_s > 0.0:
        cmd.extend(["-ss", f"{start_s:.3f}"])
    cmd.extend(["-i", str(audio_path)])
    if end_ms is not None and end_ms > start_ms:
        dur_s = max(0.1, float(end_ms - start_ms) / 1000.0)
        cmd.extend(["-t", f"{dur_s:.3f}"])
    cmd.extend(["-ac", "1", "-ar", str(AUDIO_SAMPLE_RATE), "-f", "f32le", "pipe:1"])
    try:
        proc = subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE, check=True, timeout=120)
        arr = np.frombuffer(proc.stdout, dtype=np.float32)
        if arr.size > 0:
            return arr.copy(), AUDIO_SAMPLE_RATE
    except Exception:
        pass

    # Lightweight WAV fallback (for tests or environments without ffmpeg on PATH)
    if audio_path.suffix.lower() == ".wav":
        with wave.open(str(audio_path), "rb") as wf:
            sr = wf.getframerate()
            ch = wf.getnchannels()
            sw = wf.getsampwidth()
            raw = wf.readframes(wf.getnframes())
        if sw == 2:
            data = np.frombuffer(raw, dtype=np.int16).astype(np.float32) / 32768.0
        elif sw == 4:
            data = np.frombuffer(raw, dtype=np.int32).astype(np.float32) / 2147483648.0
        else:
            data = (np.frombuffer(raw, dtype=np.uint8).astype(np.float32) - 128.0) / 128.0
        if ch > 1:
            data = data.reshape(-1, ch).mean(axis=1)
        i0 = int(round(start_s * sr))
        i1 = int(round((float(end_ms) / 1000.0) * sr)) if (end_ms is not None and end_ms > start_ms) else data.size
        data = data[max(0, i0):min(data.size, i1)]
        if sr != AUDIO_SAMPLE_RATE and data.size > 1:
            new_len = max(1, int(round(data.size * AUDIO_SAMPLE_RATE / sr)))
            data = np.interp(
                np.linspace(0, data.size - 1, new_len, dtype=np.float64),
                np.arange(data.size, dtype=np.float64),
                data.astype(np.float64),
            ).astype(np.float32)
        return data, AUDIO_SAMPLE_RATE

    raise RuntimeError(f"Could not decode audio: {audio_path}")


def _window_audio(audio: np.ndarray) -> np.ndarray:
    """Slice mono float32 audio into overlapping Basic Pitch windows (n_win, 43844, 1)."""
    padded = np.pad(audio, (OVERLAP_LEN // 2, 0), mode="constant")
    windows: list[np.ndarray] = []
    pos = 0
    while pos < padded.size:
        win = padded[pos : pos + AUDIO_N_SAMPLES]
        if win.size < AUDIO_N_SAMPLES:
            win = np.pad(win, (0, AUDIO_N_SAMPLES - win.size), mode="constant")
        windows.append(win.reshape(AUDIO_N_SAMPLES, 1))
        pos += HOP_SIZE
    if not windows:
        return np.zeros((1, AUDIO_N_SAMPLES, 1), dtype=np.float32)
    return np.stack(windows, axis=0).astype(np.float32, copy=False)


def _unwrap_output(window_outputs: np.ndarray, audio_len: int) -> np.ndarray:
    """Trim half-overlap from each window and concatenate into (T, bins)."""
    trimmed = window_outputs[:, HALF_OVERLAP_FRAMES:-HALF_OVERLAP_FRAMES, :]
    flat = trimmed.reshape(-1, window_outputs.shape[-1])
    expected_frames = max(1, int(audio_len * (ANNOTATIONS_FPS / AUDIO_SAMPLE_RATE)))
    return flat[:expected_frames]


def _merge_onsets(onsets: list[int], min_gap_ms: int = 40) -> list[int]:
    if not onsets:
        return []
    ordered = sorted(int(o) for o in onsets)
    out = [ordered[0]]
    for o in ordered[1:]:
        if o - out[-1] >= min_gap_ms:
            out.append(o)
    return out


def _decode_basic_pitch_outputs(
    note_probs: np.ndarray,
    onset_probs: np.ndarray,
    offset_ms: int = 0,
    onset_thresh: float = 0.45,
    frame_thresh: float = 0.30,
    min_note_frames: int = 4,
) -> dict[str, Any]:
    """Decode Basic Pitch (T, 88) note/onset probabilities into structured events & contour."""
    n_frames, n_pitches = note_probs.shape
    ms_per_frame = 1000.0 / ANNOTATIONS_FPS

    events: list[dict[str, Any]] = []
    # Local-maxima onset picking across time per MIDI pitch
    if n_frames >= 3:
        is_peak = (
            (onset_probs[1:-1] >= onset_thresh)
            & (onset_probs[1:-1] >= onset_probs[:-2])
            & (onset_probs[1:-1] > onset_probs[2:])
        )
        peak_frames, peak_pitches = np.nonzero(is_peak)
        peak_frames = peak_frames + 1
    else:
        peak_frames, peak_pitches = np.array([], dtype=np.int64), np.array([], dtype=np.int64)

    for fr, p_idx in zip(peak_frames.tolist(), peak_pitches.tolist()):
        conf = float(onset_probs[fr, p_idx])
        end_fr = fr + 1
        while end_fr < n_frames and note_probs[end_fr, p_idx] >= frame_thresh:
            # Stop note if another strong onset retriggers the same pitch
            if end_fr > fr + 2 and onset_probs[end_fr, p_idx] >= onset_thresh:
                break
            end_fr += 1
        if end_fr - fr < min_note_frames:
            end_fr = min(n_frames, fr + min_note_frames)
        on_ms = offset_ms + int(round(fr * ms_per_frame))
        off_ms = offset_ms + int(round(end_fr * ms_per_frame))
        events.append({
            "onset_ms": on_ms,
            "offset_ms": max(on_ms + 30, off_ms),
            "midi": MIDI_OFFSET + int(p_idx),
            "confidence": round(conf, 3),
        })

    events.sort(key=lambda e: (e["onset_ms"], e["midi"]))

    # Per-frame dominant pitch + estimated polyphony count (guitar-friendly band E2=40..E6=88)
    guitar_lo = max(0, 40 - MIDI_OFFSET)
    guitar_hi = min(n_pitches, 89 - MIDI_OFFSET)
    frame_pitch_ms: list[list[int]] = []
    for fr in range(n_frames):
        sl = note_probs[fr, guitar_lo:guitar_hi]
        active = np.nonzero(sl >= frame_thresh)[0]
        if active.size == 0:
            continue
        top_local = int(np.argmax(sl))
        top_midi = MIDI_OFFSET + guitar_lo + top_local
        poly = int(min(4, active.size))
        frame_pitch_ms.append([offset_ms + int(round(fr * ms_per_frame)), top_midi, poly])

    onsets_ms = _merge_onsets([e["onset_ms"] for e in events], min_gap_ms=40)
    return {
        "events": events,
        "onsets_ms": onsets_ms,
        "frame_pitch_ms": frame_pitch_ms,
    }


def _analyze_with_basic_pitch_onnx(audio: np.ndarray, offset_ms: int = 0) -> dict[str, Any]:
    sess, _ = _get_onnx_session()
    if sess is None:
        raise RuntimeError("Basic Pitch ONNX session unavailable")
    windows = _window_audio(audio)
    batch_size = 8
    note_chunks: list[np.ndarray] = []
    onset_chunks: list[np.ndarray] = []
    for i in range(0, windows.shape[0], batch_size):
        batch = windows[i : i + batch_size]
        note_out, onset_out = sess.run(
            [_ONNX_OUT_NOTE, _ONNX_OUT_ONSET],
            {_ONNX_INPUT_NAME: batch},
        )
        note_chunks.append(note_out)
        onset_chunks.append(onset_out)
    note_full = _unwrap_output(np.concatenate(note_chunks, axis=0), audio.size)
    onset_full = _unwrap_output(np.concatenate(onset_chunks, axis=0), audio.size)
    decoded = _decode_basic_pitch_outputs(note_full, onset_full, offset_ms=offset_ms)
    decoded["backend"] = "basic_pitch_onnx"
    return decoded


def _analyze_with_scipy_fallback(audio: np.ndarray, sr: int, offset_ms: int = 0) -> dict[str, Any]:
    """Fast NumPy/SciPy spectral-flux onset + dominant pitch estimator fallback."""
    if audio.size < 512:
        return {"backend": "scipy_spectral_fallback", "events": [], "onsets_ms": [], "frame_pitch_ms": []}
    n_fft = 1024
    hop = 256
    win = np.hanning(n_fft).astype(np.float32)
    n_frames = max(1, (audio.size - n_fft) // hop + 1)
    # Build magnitude spectrogram cleanly using pure numpy (no librosa required)
    mags = np.empty((n_frames, n_fft // 2 + 1), dtype=np.float32)
    for i in range(n_frames):
        seg = audio[i * hop : i * hop + n_fft]
        if seg.size < n_fft:
            seg = np.pad(seg, (0, n_fft - seg.size))
        mags[i] = np.abs(np.fft.rfft(seg * win))

    freqs = np.fft.rfftfreq(n_fft, d=1.0 / sr)
    band = (freqs >= 82.0) & (freqs <= 1320.0)
    band_freqs = freqs[band]
    band_mags = mags[:, band]

    log_mags = np.log1p(band_mags * 10.0)
    flux = np.zeros(n_frames, dtype=np.float32)
    if n_frames > 1:
        diff = np.maximum(0.0, log_mags[1:] - log_mags[:-1])
        flux[1:] = diff.mean(axis=1)

    thresh = float(np.mean(flux) + 1.15 * np.std(flux))
    thresh = max(thresh, 0.08)
    ms_per_frame = 1000.0 * hop / sr

    events: list[dict[str, Any]] = []
    frame_pitch_ms: list[list[int]] = []
    for i in range(n_frames):
        row = band_mags[i]
        mx = float(row.max())
        if mx < 1e-3:
            continue
        peak_bin = int(np.argmax(row))
        freq = float(band_freqs[peak_bin])
        midi = int(round(69.0 + 12.0 * np.log2(max(freq, 40.0) / 440.0)))
        strong = int(np.sum(row >= mx * 0.55))
        poly = max(1, min(3, strong // 2))
        t_ms = offset_ms + int(round(i * ms_per_frame))
        frame_pitch_ms.append([t_ms, midi, poly])
        if 1 <= i < n_frames - 1 and flux[i] >= thresh and flux[i] >= flux[i - 1] and flux[i] > flux[i + 1]:
            events.append({
                "onset_ms": t_ms,
                "offset_ms": t_ms + 120,
                "midi": midi,
                "confidence": round(min(1.0, float(flux[i] / max(thresh * 2.0, 1e-3))), 3),
            })

    onsets_ms = _merge_onsets([e["onset_ms"] for e in events], min_gap_ms=45)
    return {
        "backend": "scipy_spectral_fallback",
        "events": events,
        "onsets_ms": onsets_ms,
        "frame_pitch_ms": frame_pitch_ms,
    }


def analyze_audio_mir(
    audio_path: Path,
    start_ms: int = 0,
    end_ms: Optional[int] = None,
) -> dict[str, Any]:
    """Analyze an audio file (or slice) with Basic Pitch ONNX, falling back to SciPy spectral flux."""
    audio, sr = _decode_audio_mono_22k(Path(audio_path), start_ms=start_ms, end_ms=end_ms)
    if audio.size == 0:
        return {"backend": "empty", "events": [], "onsets_ms": [], "frame_pitch_ms": []}
    try:
        return _analyze_with_basic_pitch_onnx(audio, offset_ms=int(start_ms))
    except Exception:
        return _analyze_with_scipy_fallback(audio, sr, offset_ms=int(start_ms))


def extract_onsets_ms(
    audio_path: Path,
    start_ms: int = 0,
    end_ms: Optional[int] = None,
) -> list[int]:
    """Convenience helper returning merged audio onset timestamps in milliseconds."""
    res = analyze_audio_mir(audio_path, start_ms=start_ms, end_ms=end_ms)
    return list(res.get("onsets_ms") or [])


def pick_song_audio_for_mir(song_dir: Path) -> Optional[Path]:
    """Prefer isolated guitar stem if present and non-trivial, otherwise song.ogg."""
    candidates = [
        song_dir / ".stems" / "guitar.ogg",
        song_dir / "guitar.ogg",
        song_dir / "song.ogg",
        song_dir / "song.mp3",
        song_dir / "song.wav",
    ]
    for cand in candidates:
        try:
            if cand.is_file() and cand.stat().st_size > 16_384:
                return cand
        except OSError:
            continue
    return None


def analyze_song_mir(
    song_dir: Path,
    start_ms: int = 0,
    end_ms: Optional[int] = None,
    use_cache: bool = True,
) -> dict[str, Any]:
    """Analyze a song folder with JSON caching in `<song_dir>/.takes/mir_cache.json`."""
    audio_p = pick_song_audio_for_mir(Path(song_dir))
    if audio_p is None:
        return {"backend": "no_audio", "events": [], "onsets_ms": [], "frame_pitch_ms": []}

    st = audio_p.stat()
    cache_key = f"v{_CACHE_VERSION}|{audio_p.name}|{st.st_size}|{int(st.st_mtime)}|{int(start_ms)}|{int(end_ms) if end_ms is not None else 'full'}"
    cache_path = Path(song_dir) / ".takes" / "mir_cache.json"

    if use_cache and cache_path.is_file():
        try:
            cached = json.loads(cache_path.read_text(encoding="utf-8"))
            if isinstance(cached, dict) and cached.get("key") == cache_key and isinstance(cached.get("data"), dict):
                return cached["data"]
        except Exception:
            pass

    data = analyze_audio_mir(audio_p, start_ms=start_ms, end_ms=end_ms)
    if use_cache:
        try:
            cache_path.parent.mkdir(parents=True, exist_ok=True)
            tmp = cache_path.with_suffix(".json.tmp")
            tmp.write_text(json.dumps({"key": cache_key, "data": data}), encoding="utf-8")
            tmp.replace(cache_path)
        except Exception:
            pass
    return data
