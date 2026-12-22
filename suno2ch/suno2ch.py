#!/usr/bin/env python3
"""Suno-to-Clone Hero (Suno2CH v2) — Musical 5-Fret Guitar Charting Pipeline.

Upgrades over v1:
  1. Per-window smart lead-stem routing (guitar -> piano -> articulated other -> monophonic vocals)
     so ballads/R&B/jazz/blues tracks chart the audible musical lead instead of string-pad bleed.
  2. True polyphonic chord vs. single-note classifier: strips octave & 5th harmonic overtone ghosts,
     requires tight simultaneous attack (<=28ms), gates on real instrumental onset strength + energy,
     never forces synthetic downbeat chords, and never puts chords on vocal-led passages.
  3. Viterbi dynamic-programming 5-fret solver: enforces strict pitch-contour direction faithfulness,
     ergonomic hand-position transitions, and reserves Green/Orange for true lows/highs.
  4. Bar-level motif & hook locking: repeated musical phrases get the exact same learnable fret pattern.
  5. Ballad-aware tempo disambiguation + audio-verified sustains (zero fake staccato tails).
  6. 100% compliant with the Clone Hero gameplay rules: 5-fret guitar only, ZERO open notes (fret 7),
     playable 2- and 3-note GH chords only, all 4 difficulties, Chill/Balanced/Shred presets.
"""

from __future__ import annotations

import argparse
import html as html_lib
import json
import math
import os
import re
import shutil
import subprocess
import sys
import tempfile
import time
import urllib.request
import uuid
from dataclasses import dataclass
from pathlib import Path
from typing import Callable, Optional

import librosa
import numpy as np
import soundfile as sf
import torch
from PIL import Image

RESOLUTION = 192  # Standard Moonscraper / Clone Hero ticks per quarter note

# Guaranteed playable 5-fret Guitar Hero chords (NEVER fret 7 open, NEVER 0+4 stretch, NEVER 4/5-note)
ALLOWED_2_CHORDS = [
    (0, 1), (1, 2), (2, 3), (3, 4),  # narrow (3rds / adjacent)
    (0, 2), (1, 3), (2, 4),          # medium (power chords / 5ths)
    (0, 3), (1, 4),                  # wide (6ths / 7ths)
]
ALLOWED_3_CHORDS = [
    (0, 2, 4),
    (0, 1, 2), (1, 2, 3), (2, 3, 4),
    (0, 2, 3), (1, 3, 4),
]

UUID_RE = re.compile(r"([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})", re.I)

_DEMUCS_MODEL = None
_DEMUCS_DEVICE = None
_BASIC_PITCH_MODEL = None


class SunoDRMError(RuntimeError):
    """Raised when Suno returns a 403 or DRM-encrypted stream instead of a playable file."""


@dataclass
class SongMeta:
    title: str
    artist: str = "Suno2CH"
    album: str = "Suno Originals"
    genre: str = "Suno Original"
    year: str = "2026"
    suno_id: Optional[str] = None
    audio_url: Optional[str] = None
    cover_url: Optional[str] = None


def _http_get_text(url: str, timeout: int = 30) -> str:
    req = urllib.request.Request(
        url,
        headers={
            "User-Agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/126.0 Safari/537.36",
            "Accept": "text/html,application/xhtml+xml,*/*;q=0.9",
        },
    )
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        return resp.read().decode("utf-8", errors="replace")


def _http_download(url: str, dest: Path, timeout: int = 120) -> Path:
    req = urllib.request.Request(
        url,
        headers={"User-Agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36"},
    )
    with urllib.request.urlopen(req, timeout=timeout) as resp, open(dest, "wb") as f:
        shutil.copyfileobj(resp, f)
    return dest


def sanitize_filename(name: str) -> str:
    cleaned = re.sub(r'[<>:"/\\|?*]+', "", name).strip()
    cleaned = re.sub(r"\s+", " ", cleaned)
    return cleaned[:90] or "Untitled Song"


def extract_suno_id(text: str) -> Optional[str]:
    m = UUID_RE.search(text.strip())
    return m.group(1).lower() if m else None


def is_suno_playlist_url(text: str) -> bool:
    return "suno.com/playlist/" in text.lower()


def fetch_suno_playlist(url: str) -> list[str]:
    body = _http_get_text(url)
    pl_id = extract_suno_id(url)
    song_ids: list[str] = []
    seen = set()
    for pat in (
        r"/song/([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})",
        r"/clip/([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})",
        r"image_large_([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})",
    ):
        for m in re.finditer(pat, body, re.I):
            sid = m.group(1).lower()
            if sid != pl_id and sid not in seen:
                seen.add(sid)
                song_ids.append(sid)
    return [f"https://suno.com/song/{sid}" for sid in song_ids]


def _is_valid_audio(path: Path) -> bool:
    try:
        out = subprocess.check_output(
            [
                "ffprobe", "-v", "error",
                "-select_streams", "a:0",
                "-show_entries", "stream=codec_type,duration",
                "-of", "default=noprint_wrappers=1:nokey=1",
                str(path),
            ],
            stderr=subprocess.DEVNULL,
            text=True,
        ).strip()
        return "audio" in out
    except Exception:
        return False


def fetch_suno_metadata(url_or_id: str, work_dir: Path) -> tuple[Optional[Path], SongMeta]:
    sid = extract_suno_id(url_or_id)
    if not sid:
        raise ValueError(f"Could not find Suno song UUID in: {url_or_id}")

    page_url = f"https://suno.com/song/{sid}"
    title = f"Suno Track {sid[:8]}"
    artist = "Suno2CH"
    audio_url = None
    cover_url = None

    try:
        page = _http_get_text(page_url)
        m_title = re.search(r'<meta[^>]+property=["\x27]og:title["\x27][^>]+content=["\x27]([^"\x27]+)["\x27]', page, re.I)
        if m_title:
            title = html_lib.unescape(m_title.group(1)).strip()
        m_desc = re.search(r'<meta[^>]+name=["\x27]description["\x27][^>]+content=["\x27]([^"\x27]+)["\x27]', page, re.I)
        if m_desc:
            desc = html_lib.unescape(m_desc.group(1))
            m_by = re.search(r"\bby\s+([^(.@]+)", desc)
            if m_by:
                artist = m_by.group(1).strip()
        m_img = re.search(r'<meta[^>]+property=["\x27]og:image["\x27][^>]+content=["\x27]([^"\x27]+)["\x27]', page, re.I)
        if m_img:
            cover_url = html_lib.unescape(m_img.group(1)).strip()
        m_clip = re.search(
            rf"https://[^\x22\x27\s<>]+?/clip/{re.escape(sid)}\.(?:m4a|mp3|wav)[^\x22\x27\s<>]*",
            page,
            re.I,
        )
        if m_clip:
            audio_url = m_clip.group(0)
    except Exception:
        pass

    cover_path: Optional[Path] = None
    for cu in [c for c in (
        cover_url,
        f"https://cdn2.suno.ai/image_large_{sid}.jpeg",
        f"https://cdn2.suno.ai/image_{sid}.jpeg",
    ) if c]:
        dest = work_dir / f"{sid}_cover.jpg"
        try:
            _http_download(cu, dest, timeout=30)
            if dest.stat().st_size > 1000:
                cover_path = dest
                cover_url = cu
                break
        except Exception:
            continue

    meta = SongMeta(title=title, artist=artist, suno_id=sid, audio_url=audio_url, cover_url=cover_url)
    return cover_path, meta


def fetch_suno_song(url_or_id: str, work_dir: Path) -> tuple[Path, Optional[Path], SongMeta]:
    cover_path, meta = fetch_suno_metadata(url_or_id, work_dir)
    sid = meta.suno_id
    assert sid is not None

    candidate_audio_urls = [u for u in (
        f"https://cdn1.suno.ai/{sid}.mp3",
        meta.audio_url,
        f"https://d2lwuy8qc234o3.cloudfront.net/1/clip/{sid}.m4a",
    ) if u]

    audio_path: Optional[Path] = None
    saw_drm = False
    last_err = None
    for u in candidate_audio_urls:
        ext = ".m4a" if ".m4a" in u.lower() else ".mp3"
        dest = work_dir / f"{sid}{ext}"
        try:
            _http_download(u, dest)
            if dest.stat().st_size > 10_000:
                if _is_valid_audio(dest):
                    audio_path = dest
                    meta.audio_url = u
                    break
                else:
                    saw_drm = True
                    dest.unlink(missing_ok=True)
        except Exception as e:
            last_err = e

    if audio_path is None:
        if saw_drm or (last_err and "403" in str(last_err)):
            raise SunoDRMError(
                f"Suno v6 protects direct streaming for '{meta.title}' (DRM/403). "
                "In Suno on your phone, tap (...) -> Download -> MP3 Audio, then upload the MP3 below "
                "(keep the Suno link pasted to auto-fill Title, Artist & Cover Art!)."
            )
        raise RuntimeError(f"Failed to download Suno audio for {sid}: {last_err}")

    return audio_path, cover_path, meta


def fetch_any_url_source(url: str, work_dir: Path) -> tuple[Path, Optional[Path], SongMeta]:
    """Fetch audio/video + cover art + metadata from Suno, a direct media URL, or yt-dlp."""
    clean_url = (url or "").strip()
    if extract_suno_id(clean_url):
        return fetch_suno_song(clean_url, work_dir)

    parsed = urllib.parse.urlparse(clean_url)
    if parsed.scheme not in ("http", "https"):
        raise RuntimeError(f"Unsupported URL scheme: {parsed.scheme or 'none'}")

    path_ext = Path(urllib.parse.unquote(parsed.path)).suffix.lower()
    direct_exts = {
        ".mp3", ".wav", ".m4a", ".ogg", ".opus", ".flac", ".aac", ".wma", ".aiff", ".aif",
        ".mp4", ".m4v", ".mov", ".mkv", ".webm", ".avi", ".3gp", ".ts", ".mts", ".flv", ".wmv",
    }
    if path_ext in direct_exts:
        dest = work_dir / f"direct_{uuid.uuid4().hex[:8]}{path_ext}"
        _http_download(clean_url, dest, timeout=180)
        if dest.stat().st_size > 1024:
            raw_title = Path(urllib.parse.unquote(parsed.path)).stem.replace("_", " ").strip() or "Downloaded Media"
            return dest, None, SongMeta(title=raw_title)

    yt_dlp_bin = shutil.which("yt-dlp")
    cmd_prefix = [yt_dlp_bin] if yt_dlp_bin else [sys.executable, "-m", "yt_dlp"]
    out_tpl = str(work_dir / "ytdlp_media.%(ext)s")
    cmd = [
        *cmd_prefix,
        "--no-playlist",
        "--no-warnings",
        "--write-info-json",
        "--write-thumbnail",
        "-f", "bestaudio/best",
        "-o", out_tpl,
        clean_url,
    ]
    res = subprocess.run(cmd, capture_output=True, text=True, timeout=300)
    if res.returncode != 0:
        err_txt = (res.stderr or res.stdout or "").strip()
        if "No module named yt_dlp" in err_txt:
            raise RuntimeError(
                "Non-Suno webpage URLs require yt-dlp (pip install yt-dlp), or download the MP3/MP4 and upload it directly."
            )
        raise RuntimeError(f"Could not download media from URL: {err_txt[:220] or 'yt-dlp failed'}")

    media_files = [
        p for p in sorted(work_dir.glob("ytdlp_media.*"))
        if p.is_file() and not p.name.endswith(".json") and p.suffix.lower() not in (".jpg", ".jpeg", ".png", ".webp", ".part")
    ]
    if not media_files:
        raise RuntimeError("No media file produced from URL.")
    audio_src = media_files[0]

    cover_src: Optional[Path] = None
    for ext_img in (".jpg", ".jpeg", ".png", ".webp"):
        cands = list(work_dir.glob(f"ytdlp_media*{ext_img}"))
        if cands:
            cover_src = cands[0]
            break

    title = "Downloaded Track"
    artist = "Suno2CH"
    info_files = list(work_dir.glob("ytdlp_media*.info.json"))
    if info_files:
        try:
            info = json.loads(info_files[0].read_text(encoding="utf-8", errors="ignore"))
            if isinstance(info, dict):
                title = str(info.get("title") or title).strip() or title
                artist = str(info.get("artist") or info.get("uploader") or info.get("channel") or artist).strip() or artist
        except Exception:
            pass

    return audio_src, cover_src, SongMeta(title=title, artist=artist)


def extract_video_thumbnail(src: Path, dest_jpg: Path) -> Optional[Path]:
    """Extract a representative frame from a video file to use as album art when none is provided."""
    for seek in ("00:00:03", "00:00:00"):
        cmd = [
            "ffmpeg", "-y", "-v", "error",
            "-ss", seek,
            "-i", str(src),
            "-frames:v", "1",
            "-q:v", "2",
            str(dest_jpg),
        ]
        r = subprocess.run(cmd, capture_output=True, text=True)
        if r.returncode == 0 and dest_jpg.is_file() and dest_jpg.stat().st_size > 100:
            return dest_jpg
    return None


def enhance_audio_for_charting(src_wav: Path, dest_wav: Path) -> Path:
    """Apply studio cleanup (45 Hz highpass, light FFT denoise, EBU R128 loudness norm) locally.

    Improves transient clarity for Demucs & Fretformer 3 on quiet phone recordings and videos.
    Falls back cleanly to src_wav if a filter fails.
    """
    cmd = [
        "ffmpeg", "-y", "-v", "error",
        "-i", str(src_wav),
        "-af", "highpass=f=45,afftdn=nf=-25,loudnorm=I=-14:TP=-1.0:LRA=11",
        "-ar", "44100", "-ac", "2",
        "-c:a", "pcm_f32le",
        str(dest_wav),
    ]
    try:
        res = subprocess.run(cmd, capture_output=True, text=True, timeout=180)
        if res.returncode == 0 and dest_wav.is_file() and dest_wav.stat().st_size > 44:
            return dest_wav
    except Exception:
        pass
    return src_wav


def decode_to_wav_44k_stereo(src: Path, dest: Path) -> Path:
    cmd = [
        "ffmpeg", "-y", "-v", "error",
        "-i", str(src),
        "-vn",
        "-ar", "44100", "-ac", "2",
        "-c:a", "pcm_f32le",
        str(dest),
    ]
    res = subprocess.run(cmd, capture_output=True, text=True)
    if res.returncode != 0 or not dest.is_file() or dest.stat().st_size <= 44:
        err = (res.stderr or "").strip()[:220]
        raise RuntimeError(
            f"Could not extract audio from '{src.name}'" + (f": {err}" if err else " (no audio stream or unsupported codec)")
        )
    return dest


def encode_ogg(src_wav: Path, dest_ogg: Path, quality: int = 5) -> Path:
    cmd = [
        "ffmpeg", "-y", "-v", "error",
        "-i", str(src_wav),
        "-c:a", "libvorbis", "-q:a", str(quality),
        str(dest_ogg),
    ]
    subprocess.run(cmd, check=True)
    return dest_ogg


def save_square_album_art(src_img: Optional[Path], dest_png: Path) -> bool:
    if not src_img or not src_img.exists():
        return False
    try:
        with Image.open(src_img) as im:
            im = im.convert("RGB")
            w, h = im.size
            side = min(w, h)
            left = (w - side) // 2
            top = (h - side) // 2
            im = im.crop((left, top, left + side, top + side))
            im = im.resize((512, 512), Image.Resampling.LANCZOS)
            im.save(dest_png, format="PNG", optimize=True)
        return True
    except Exception:
        return False


def get_demucs_model():
    global _DEMUCS_MODEL, _DEMUCS_DEVICE
    if _DEMUCS_MODEL is None:
        from demucs.pretrained import get_model
        device = "cuda" if torch.cuda.is_available() else "cpu"
        if device == "cpu":
            torch.set_num_threads(min(8, os.cpu_count() or 4))
        model = get_model("htdemucs_6s")
        model.to(device)
        model.eval()
        _DEMUCS_MODEL = model
        _DEMUCS_DEVICE = device
    return _DEMUCS_MODEL, _DEMUCS_DEVICE


def _rms(x: np.ndarray) -> float:
    return float(np.sqrt(np.mean(np.square(x)) + 1e-12))


def separate_stems(wav_path: Path, work_dir: Path, cached_stems_dir: Optional[Path] = None) -> dict:
    """Run Demucs htdemucs_6s and build per-window smart lead stem + clean guitar.ogg / song.ogg."""
    sr = 44100
    stems: dict[str, np.ndarray] = {}
    device = "cached"

    if cached_stems_dir and (cached_stems_dir / "guitar.wav").exists():
        for name in ("drums", "bass", "other", "vocals", "guitar", "piano"):
            arr, sr = sf.read(cached_stems_dir / f"{name}.wav", dtype="float32", always_2d=True)
            stems[name] = arr
    else:
        from demucs.apply import apply_model
        audio, sr = sf.read(wav_path, dtype="float32", always_2d=True)
        mix_t = torch.from_numpy(audio.T).unsqueeze(0)
        model, device = get_demucs_model()
        with torch.no_grad():
            sources = apply_model(
                model, mix_t.to(device), shifts=1, split=True, overlap=0.25, progress=False
            )[0].cpu().numpy()
        for i, name in enumerate(model.sources):
            stems[name] = sources[i].T

    n_samples = len(stems["guitar"])
    duration_sec = n_samples / float(sr)

    guitar = stems["guitar"]
    piano = stems["piano"]
    other = stems["other"]
    vocals = stems["vocals"]
    drums = stems["drums"]
    bass = stems["bass"]

    # Compute per-2-second-window smart lead routing so every section tracks the audible lead!
    win_sec = 2.0
    win_len = int(win_sec * sr)
    n_wins = max(1, int(math.ceil(n_samples / win_len)))
    fade_len = min(int(0.12 * sr), win_len // 4)

    # Pre-compute onset envelope on 'other' at 22050 Hz to tell articulated synth/brass leads from flat string pads
    other_mono_22k = librosa.resample(other.mean(axis=1), orig_sr=sr, target_sr=22050)
    other_oenv = librosa.onset.onset_strength(y=other_mono_22k, sr=22050)
    oenv_hop_sec = 512.0 / 22050.0

    window_choices: list[str] = []
    for w in range(n_wins):
        s0 = w * win_len
        s1 = min(n_samples, s0 + win_len)
        g_r = _rms(guitar[s0:s1])
        p_r = _rms(piano[s0:s1])
        o_r = _rms(other[s0:s1])
        v_r = _rms(vocals[s0:s1])

        f0 = int((s0 / sr) / oenv_hop_sec)
        f1 = max(f0 + 1, int((s1 / sr) / oenv_hop_sec))
        seg_oenv = other_oenv[f0:min(len(other_oenv), f1)]
        other_crest = float(np.percentile(seg_oenv, 90) / (np.mean(seg_oenv) + 1e-5)) if len(seg_oenv) > 4 else 1.0

        # Priority 1: Real guitar whenever clearly audible
        if g_r >= 0.008 and g_r >= 0.28 * max(p_r, o_r):
            choice = "guitar"
        # Priority 2: Real piano/keys whenever clearly audible
        elif p_r >= 0.008 and p_r >= 0.30 * o_r:
            choice = "piano"
        # Priority 3: Articulated synth/brass/sax lead in 'other' (not a flat sustained string pad!)
        elif o_r >= 0.012 and other_crest >= 2.35:
            choice = "other"
        # Priority 4: Soaring vocal melody when guitar & piano are silent and 'other' is just background pads
        elif v_r >= 0.025:
            choice = "vocals"
        # Fallback: loudest instrumental stem
        else:
            choice = max(("guitar", "piano", "other"), key=lambda k: {"guitar": g_r, "piano": p_r, "other": o_r}[k])
        window_choices.append(choice)

    # Smooth isolated 1-window blips (median-like hysteresis: don't switch for a single 2s blip)
    if len(window_choices) >= 3:
        smoothed = list(window_choices)
        for i in range(1, len(window_choices) - 1):
            if window_choices[i - 1] == window_choices[i + 1] and window_choices[i] != window_choices[i - 1]:
                smoothed[i] = window_choices[i - 1]
        window_choices = smoothed

    # Build smooth crossfaded transcription stem from chosen per-window lead
    transcribe_out = np.zeros_like(guitar)
    for w, choice in enumerate(window_choices):
        s0 = w * win_len
        s1 = min(n_samples, s0 + win_len)
        seg = stems[choice][s0:s1].copy()
        # Normalize each active window gently toward consistent transcription level so quiet guitar isn't drowned out
        r = _rms(seg)
        if r > 0.004:
            gain = min(2.5, max(0.5, 0.045 / r))
            seg = seg * gain
        # Apply short edge fades at stem-switch boundaries
        if w > 0 and window_choices[w - 1] != choice and len(seg) > fade_len:
            ramp = np.linspace(0.0, 1.0, fade_len, dtype=np.float32)[:, None]
            seg[:fade_len] *= ramp
        if w + 1 < n_wins and window_choices[w + 1] != choice and len(seg) > fade_len:
            ramp = np.linspace(1.0, 0.0, fade_len, dtype=np.float32)[:, None]
            seg[-fade_len:] *= ramp
        transcribe_out[s0:s1] += seg

    # Build clean Clone Hero audio stems: guitar.ogg (playable instrumental lead) + song.ogg (exact complement)
    # Never put lead vocals inside guitar.ogg so a missed note never mutes the singer's voice!
    g_rms, p_rms, o_rms = _rms(guitar), _rms(piano), _rms(other)
    if g_rms >= 0.25 * max(p_rms, o_rms, 1e-6):
        guitar_out = guitar + 0.25 * piano
        backing_out = drums + bass + vocals + 0.75 * piano + other
        stem_mode = "guitar_lead"
    elif p_rms >= 0.35 * o_rms:
        guitar_out = guitar + 0.85 * piano + 0.20 * other
        backing_out = drums + bass + vocals + 0.15 * piano + 0.80 * other
        stem_mode = "guitar_piano_lead"
    else:
        guitar_out = guitar + 0.80 * piano + 0.45 * other
        backing_out = drums + bass + vocals + 0.20 * piano + 0.55 * other
        stem_mode = "hybrid_melodic_lead"

    peak = max(float(np.max(np.abs(guitar_out))), float(np.max(np.abs(backing_out))), 1e-6)
    if peak > 0.98:
        scale = 0.98 / peak
        guitar_out = guitar_out * scale
        backing_out = backing_out * scale

    guitar_wav = work_dir / "guitar.wav"
    backing_wav = work_dir / "song.wav"
    transcribe_wav = work_dir / "transcribe.wav"

    sf.write(guitar_wav, guitar_out, sr, subtype="PCM_16")
    sf.write(backing_wav, backing_out, sr, subtype="PCM_16")
    sf.write(transcribe_wav, transcribe_out, sr, subtype="PCM_16")

    # Summary of stem routing percentages
    counts = {k: window_choices.count(k) for k in ("guitar", "piano", "other", "vocals")}
    routing_pct = {k: round(100.0 * v / len(window_choices), 1) for k, v in counts.items() if v > 0}

    return {
        "guitar_wav": guitar_wav,
        "backing_wav": backing_wav,
        "transcribe_wav": transcribe_wav,
        "duration_sec": duration_sec,
        "guitar_rms": round(g_rms, 4),
        "piano_rms": round(p_rms, 4),
        "other_rms": round(o_rms, 4),
        "stem_mode": stem_mode,
        "window_sec": win_sec,
        "window_choices": window_choices,
        "routing_pct": routing_pct,
        "device": device,
    }


VALID_CHART_TARGETS = (
    "auto",
    "full_mix",
    "guitar",
    "lead_guitar",
    "keys",
    "vocals",
    "bass",
    "drums",
)


def _highpass_lead_np(arr: np.ndarray, sr: int, cutoff_hz: float = 320.0) -> np.ndarray:
    """Fast 1-pole high-pass in NumPy to strip muddy low rhythm chugs and highlight lead riffs."""
    rc = 1.0 / (2.0 * math.pi * cutoff_hz)
    dt = 1.0 / float(sr)
    alpha = rc / (rc + dt)
    out = np.empty_like(arr, dtype=np.float32)
    if arr.shape[0] == 0:
        return out
    out[0] = arr[0]
    # Vectorized IIR via scipy if available, else fast Python loop per channel is avoided by scipy
    try:
        from scipy.signal import butter, sosfiltfilt  # type: ignore
        sos = butter(2, cutoff_hz, btype="highpass", fs=sr, output="sos")
        return sosfiltfilt(sos, arr, axis=0).astype(np.float32)
    except Exception:
        # Fallback: FFT brick-wall-tapered highpass (zero-phase, pure numpy, <15ms for 4 min!)
        n = arr.shape[0]
        freqs = np.fft.rfftfreq(n, d=1.0 / float(sr))
        gain = np.clip((freqs - cutoff_hz * 0.65) / max(1.0, cutoff_hz * 0.55), 0.0, 1.0).astype(np.float32)[:, None]
        spec = np.fft.rfft(arr, axis=0)
        return np.fft.irfft(spec * gain, n=n, axis=0).astype(np.float32)


def ensure_song_stems_cached(
    stems_dir: Path,
    mix_audio: Path,
    report: Optional[Callable[[str, int, str], None]] = None,
) -> Path:
    """Ensure 6-stem Demucs htdemucs_6s OGGs exist in stems_dir; run Demucs once if missing."""
    stem_names = ("drums", "bass", "other", "vocals", "guitar", "piano")
    if all((stems_dir / f"{n}.ogg").is_file() for n in stem_names):
        return stems_dir

    stems_dir.mkdir(parents=True, exist_ok=True)
    if report:
        report("separating", 15, "Separating 6 stems (Demucs htdemucs_6s, cached for instant re-rolls)...")

    from demucs.apply import apply_model
    audio, sr = sf.read(str(mix_audio), dtype="float32", always_2d=True)
    if sr != 44100:
        resampled = [librosa.resample(audio[:, ch], orig_sr=sr, target_sr=44100) for ch in range(audio.shape[1])]
        audio = np.stack(resampled, axis=1).astype(np.float32)
        sr = 44100
    mix_t = torch.from_numpy(audio.T).unsqueeze(0)
    model, device = get_demucs_model()
    with torch.no_grad():
        sources = apply_model(
            model, mix_t.to(device), shifts=1, split=True, overlap=0.25, progress=False
        )[0].cpu().numpy()

    for i, name in enumerate(model.sources):
        arr = sources[i].T.astype(np.float32)
        tmp_p = stems_dir / f".{name}_{uuid.uuid4().hex[:6]}.tmp.ogg"
        final_p = stems_dir / f"{name}.ogg"
        sf.write(str(tmp_p), arr, sr, format="OGG", subtype="VORBIS")
        os.replace(tmp_p, final_p)

    return stems_dir


def _synthesize_target_array(stems_dir: Path, target: str) -> tuple[np.ndarray, int]:
    """Mix/filter cached Demucs stems for the requested instrument/sound target."""
    def _load(name: str) -> tuple[np.ndarray, int]:
        arr, sr = sf.read(str(stems_dir / f"{name}.ogg"), dtype="float32", always_2d=True)
        return arr, sr

    if target == "guitar":
        out, sr = _load("guitar")
    elif target == "lead_guitar":
        g, sr = _load("guitar")
        out = _highpass_lead_np(g, sr, cutoff_hz=320.0)
    elif target == "keys":
        p, sr = _load("piano")
        o, _ = _load("other")
        out = p + 0.65 * o
    elif target == "vocals":
        out, sr = _load("vocals")
    elif target == "bass":
        out, sr = _load("bass")
    elif target == "drums":
        out, sr = _load("drums")
    else:
        g, sr = _load("guitar")
        out = g

    r = _rms(out)
    if r > 0.002:
        gain = min(3.5, max(0.6, 0.08 / r))
        out = out * gain
    peak = float(np.max(np.abs(out))) if out.size else 0.0
    if peak > 0.96:
        out = out * (0.96 / peak)
    return out.astype(np.float32), sr


def build_targeted_audio_for_chart(
    mix_audio: Path,
    work_dir: Path,
    target: str,
    stems_cache_dir: Path,
    report: Optional[Callable[[str, int, str], None]] = None,
) -> Path:
    """Return either mix_audio (for auto/full_mix) or a stem-isolated WAV for Fretformer 3."""
    clean_target = (target or "auto").strip().lower()
    if clean_target in ("", "auto", "full_mix") or clean_target not in VALID_CHART_TARGETS:
        return mix_audio

    ensure_song_stems_cached(stems_cache_dir, mix_audio, report=report)
    if report:
        report("separating", 30, f"Isolating '{clean_target.replace('_', ' ')}' stem for charting...")
    arr, sr = _synthesize_target_array(stems_cache_dir, clean_target)
    out_wav = work_dir / f"target_{clean_target}_{uuid.uuid4().hex[:6]}.wav"
    sf.write(str(out_wav), arr, sr, subtype="PCM_16")
    return out_wav


def resolve_audition_stem_audio(song_dir: Path, stem_name: str) -> Path:
    """Return an OGG path for solo-listening to mix or an isolated stem in Preview."""
    clean = (stem_name or "mix").strip().lower()
    mix_audio = resolve_mix_audio_for_song(song_dir)
    if clean in ("", "mix", "auto", "full_mix"):
        return mix_audio
    if clean not in ("guitar", "lead_guitar", "keys", "vocals", "drums", "bass", "piano", "other"):
        raise ValueError(f"Unsupported stem name: {stem_name}")

    stems_dir = ensure_song_stems_cached(song_dir / ".stems", mix_audio)
    direct = stems_dir / f"{clean}.ogg"
    if direct.is_file():
        return direct

    arr, sr = _synthesize_target_array(stems_dir, clean)
    tmp_p = stems_dir / f".{clean}_{uuid.uuid4().hex[:6]}.tmp.ogg"
    sf.write(str(tmp_p), arr, sr, format="OGG", subtype="VORBIS")
    os.replace(tmp_p, direct)
    return direct


@dataclass
class TempoMap:
    bpm_median: float
    events: list[tuple[int, int]]  # (tick, millibpm)
    anchor_ticks: np.ndarray
    anchor_secs: np.ndarray

    def sec_to_tick(self, sec: float) -> int:
        if sec <= 0.0:
            return 0
        idx = int(np.searchsorted(self.anchor_secs, sec, side="right")) - 1
        idx = max(0, min(idx, len(self.anchor_secs) - 1))
        t0 = float(self.anchor_secs[idx])
        tk0 = float(self.anchor_ticks[idx])
        millibpm = self.events[min(idx, len(self.events) - 1)][1]
        ticks_per_sec = ((millibpm / 1000.0) / 60.0) * RESOLUTION
        return max(0, int(round(tk0 + (sec - t0) * ticks_per_sec)))

    def tick_to_sec(self, tick: int) -> float:
        if tick <= 0:
            return 0.0
        idx = int(np.searchsorted(self.anchor_ticks, tick, side="right")) - 1
        idx = max(0, min(idx, len(self.anchor_ticks) - 1))
        t0 = float(self.anchor_secs[idx])
        tk0 = float(self.anchor_ticks[idx])
        millibpm = self.events[min(idx, len(self.events) - 1)][1]
        ticks_per_sec = ((millibpm / 1000.0) / 60.0) * RESOLUTION
        return t0 + (tick - tk0) / ticks_per_sec


def analyze_tempo(mix_wav: Path) -> tuple[TempoMap, np.ndarray, float]:
    """Track beats with ballad-aware octave disambiguation and bar-locked [SyncTrack]."""
    y, sr = librosa.load(str(mix_wav), sr=22050, mono=True)
    duration = len(y) / float(sr)

    onset_env = librosa.onset.onset_strength(y=y, sr=sr)
    # Use a gentle 92 BPM prior so slow ballads (65-85 BPM) aren't falsely doubled to 140+ BPM
    tempo_est, beat_frames = librosa.beat.beat_track(
        onset_envelope=onset_env, sr=sr, start_bpm=92.0, tightness=100
    )
    beat_times = librosa.frames_to_time(beat_frames, sr=sr)

    if len(beat_times) < 8:
        bpm_val = float(np.atleast_1d(tempo_est)[0]) if tempo_est is not None else 95.0
        bpm_val = max(60.0, min(165.0, bpm_val))
        tmap = TempoMap(
            bpm_median=round(bpm_val, 2),
            events=[(0, int(round(bpm_val * 1000)))],
            anchor_ticks=np.array([0.0]),
            anchor_secs=np.array([0.0]),
        )
        return tmap, beat_times, duration

    ibis = np.diff(beat_times)
    med_bpm = 60.0 / max(float(np.median(ibis)), 1e-3)

    # Tempo-octave disambiguation: if tracked > 124 BPM, check if every-other beat is much stronger (ballad!)
    if med_bpm > 124.0 and len(beat_frames) >= 16:
        even_str = float(np.mean(onset_env[beat_frames[0::2]]))
        odd_str = float(np.mean(onset_env[beat_frames[1::2]]))
        ratio = max(even_str, odd_str) / max(min(even_str, odd_str), 1e-5)
        if ratio >= 1.22 or med_bpm > 158.0:
            offset = 0 if even_str >= odd_str else 1
            beat_times = beat_times[offset::2]
            med_bpm *= 0.5
    elif med_bpm < 58.0:
        mid_beats = 0.5 * (beat_times[:-1] + beat_times[1:])
        beat_times = np.sort(np.concatenate([beat_times, mid_beats]))
        med_bpm *= 2.0

    # Build clean bar-level (every 4 beats) tempo map clamped within +/-4% of median BPM
    events: list[tuple[int, int]] = []
    anchor_ticks: list[float] = [0.0]
    anchor_secs: list[float] = [0.0]

    med_mbpm = int(round(med_bpm * 1000))
    min_bpm, max_bpm = med_bpm * 0.96, med_bpm * 1.04

    b0 = float(beat_times[0])
    beats_before_b0 = max(1, int(round(b0 * med_bpm / 60.0))) if b0 > 0.12 else 0
    if beats_before_b0 > 0:
        init_bpm = max(min_bpm, min(max_bpm, (beats_before_b0 * 60.0) / b0))
        events.append((0, int(round(init_bpm * 1000))))
        cur_tick = beats_before_b0 * RESOLUTION
        cur_sec = b0
    else:
        events.append((0, med_mbpm))
        cur_tick = 0
        cur_sec = 0.0

    step = 4
    idx = 0
    while idx + step < len(beat_times):
        t_start, t_end = float(beat_times[idx]), float(beat_times[idx + step])
        dt = t_end - t_start
        if dt > 0.2:
            bar_bpm = max(min_bpm, min(max_bpm, (step * 60.0) / dt))
            mbpm = int(round(bar_bpm * 1000))
            if idx == 0 and cur_tick == 0:
                events[0] = (0, mbpm)
            elif abs(mbpm - events[-1][1]) >= 200:
                events.append((cur_tick, mbpm))
                anchor_ticks.append(float(cur_tick))
                anchor_secs.append(cur_sec)
            cur_tick += step * RESOLUTION
            cur_sec = t_end
        idx += step

    tmap = TempoMap(
        bpm_median=round(med_bpm, 2),
        events=events,
        anchor_ticks=np.array(anchor_ticks, dtype=float),
        anchor_secs=np.array(anchor_secs, dtype=float),
    )
    return tmap, beat_times, duration


def _shield_broken_tensorflow() -> None:
    """basic_pitch imports TensorFlow at import time but only catches ImportError.
    If an installed TensorFlow is broken (e.g. NumPy ABI mismatch -> TypeError/AttributeError),
    hide it so basic_pitch falls back to its ONNX model via onnxruntime."""
    if "basic_pitch" in sys.modules:
        return
    try:
        import tensorflow  # noqa: F401
        return
    except ImportError:
        return
    except Exception:
        pass
    import importlib.abc

    class _BlockBrokenTF(importlib.abc.MetaPathFinder):
        def find_spec(self, fullname, path=None, target=None):
            if fullname == "tensorflow" or fullname.startswith("tensorflow."):
                raise ImportError("TensorFlow is installed but broken; using ONNX instead")
            return None

    for name in [m for m in sys.modules if m == "tensorflow" or m.startswith("tensorflow.")]:
        sys.modules.pop(name, None)
    sys.meta_path.insert(0, _BlockBrokenTF())


def transcribe_notes(transcribe_wav: Path, density: str = "balanced") -> list[tuple[float, float, int, float]]:
    global _BASIC_PITCH_MODEL
    _shield_broken_tensorflow()
    from basic_pitch import ICASSP_2022_MODEL_PATH
    from basic_pitch.inference import Model, predict

    if _BASIC_PITCH_MODEL is None:
        onnx_path = Path(str(ICASSP_2022_MODEL_PATH) + ".onnx")
        model_path = str(onnx_path) if onnx_path.exists() else str(ICASSP_2022_MODEL_PATH)
        _BASIC_PITCH_MODEL = Model(model_path)

    if density == "shred":
        onset_th, frame_th, min_len = 0.44, 0.32, 55.0
    elif density == "chill":
        onset_th, frame_th, min_len = 0.60, 0.44, 90.0
    else:
        onset_th, frame_th, min_len = 0.52, 0.38, 70.0

    _, _, note_events = predict(
        str(transcribe_wav),
        model_or_model_path=_BASIC_PITCH_MODEL,
        onset_threshold=onset_th,
        frame_threshold=frame_th,
        minimum_note_length=min_len,
        minimum_frequency=80.0,
        maximum_frequency=1400.0,
    )

    cleaned: list[tuple[float, float, int, float]] = []
    for ev in note_events:
        start_s, end_s, pitch, amp = float(ev[0]), float(ev[1]), int(ev[2]), float(ev[3])
        if 40 <= pitch <= 92 and end_s > start_s + 0.035:
            cleaned.append((start_s, end_s, pitch, amp))
    cleaned.sort(key=lambda x: (x[0], -x[3]))
    return cleaned


def _compute_audio_features(transcribe_wav: Path, guitar_wav: Path) -> dict:
    """Precompute onset strength and RMS envelope for chord gating and sustain verification."""
    y_tr, sr = librosa.load(str(transcribe_wav), sr=22050, mono=True)
    y_gt, _ = librosa.load(str(guitar_wav), sr=22050, mono=True)
    hop = 512
    oenv_tr = librosa.onset.onset_strength(y=y_tr, sr=sr, hop_length=hop)
    oenv_gt = librosa.onset.onset_strength(y=y_gt, sr=sr, hop_length=hop)
    rms_tr = librosa.feature.rms(y=y_tr, hop_length=hop)[0]
    rms_gt = librosa.feature.rms(y=y_gt, hop_length=hop)[0]
    return {
        "sr": sr,
        "hop": hop,
        "oenv_tr": oenv_tr,
        "oenv_gt": oenv_gt,
        "rms_tr": rms_tr,
        "rms_gt": rms_gt,
        "oenv_gt_p65": float(np.percentile(oenv_gt, 65)) if len(oenv_gt) else 0.0,
        "oenv_gt_p82": float(np.percentile(oenv_gt, 82)) if len(oenv_gt) else 0.0,
        "rms_gt_p35": float(np.percentile(rms_gt, 35)) if len(rms_gt) else 0.0,
        "rms_gt_p75": float(np.percentile(rms_gt, 75)) if len(rms_gt) else 0.0,
    }


def _sample_env(env: np.ndarray, sec: float, sr: int, hop: int, radius: int = 2) -> float:
    if len(env) == 0:
        return 0.0
    f = int(round(sec * sr / hop))
    lo = max(0, f - radius)
    hi = min(len(env), f + radius + 1)
    return float(np.max(env[lo:hi])) if hi > lo else 0.0


def _cluster_and_classify_notes(
    raw_notes: list[tuple[float, float, int, float]],
    window_choices: list[str],
    window_sec: float,
    feats: dict,
) -> list[dict]:
    """Tight 28ms onset clustering + overtone/octave ghost stripping + real polyphonic chord classification."""
    if not raw_notes:
        return []

    clusters_raw: list[list[tuple[float, float, int, float]]] = []
    cur = [raw_notes[0]]
    for ev in raw_notes[1:]:
        # Tight 28ms window: real guitar/piano strums land together; arpeggio/reverb tails do not!
        if ev[0] - cur[0][0] <= 0.028:
            cur.append(ev)
        else:
            clusters_raw.append(cur)
            cur = [ev]
    if cur:
        clusters_raw.append(cur)

    sr, hop = feats["sr"], feats["hop"]
    out: list[dict] = []

    for evs in clusters_raw:
        # Keep loudest instance per MIDI pitch
        by_pitch: dict[int, tuple[float, float, float]] = {}
        for s, e, p, a in evs:
            if p not in by_pitch or a > by_pitch[p][2]:
                by_pitch[p] = (s, e, a)

        # Anchor on the strongest pitch in the onset cluster
        ranked = sorted(by_pitch.items(), key=lambda kv: -kv[1][2])
        p_main, (s_main, e_main, amp_main) = ranked[0]

        win_idx = min(len(window_choices) - 1, max(0, int(s_main / window_sec)))
        active_stem = window_choices[win_idx]

        # Strip octave ghosts (+12/+24) and harmonic 5th overtone ghosts (+7/+19) unless genuinely strong
        kept_pitches = [p_main]
        for p2, (s2, e2, amp2) in ranked[1:]:
            if amp2 < amp_main * 0.68:
                continue
            diff = abs(p2 - p_main)
            if diff == 0:
                continue
            if diff % 12 == 0 and amp2 < amp_main * 0.88:
                continue  # octave ghost
            if (p2 - p_main) in (12, 19, 24) and amp2 < amp_main * 0.85:
                continue  # upper harmonic overtone ghost
            kept_pitches.append(p2)

        kept_pitches = sorted(set(kept_pitches))
        distinct_pcs = sorted({p % 12 for p in kept_pitches})

        # Measure real instrumental attack & energy at this timestamp
        onset_gt = _sample_env(feats["oenv_gt"], s_main, sr, hop, radius=2)
        rms_gt = _sample_env(feats["rms_gt"], s_main, sr, hop, radius=2)

        # True polyphonic chord gate:
        # - NEVER on vocal-led passages (monophonic melody!)
        # - Require >= 2 distinct pitch classes (not just octave doubling)
        # - Require real percussive/strum attack above song's 65th percentile AND energy above 35th percentile
        chord_size = 1
        if (
            active_stem in ("guitar", "piano", "other")
            and len(distinct_pcs) >= 2
            and onset_gt >= feats["oenv_gt_p65"]
            and rms_gt >= feats["rms_gt_p35"]
        ):
            if (
                s_main >= 15.0
                and len(distinct_pcs) >= 3
                and onset_gt >= feats["oenv_gt_p82"]
                and rms_gt >= feats["rms_gt_p75"]
            ):
                chord_size = 3
            else:
                chord_size = 2

        # Compute actual audio sustain verification: does stem RMS stay >= 25% of onset RMS halfway through?
        raw_dur = max(e_main - s_main, 0.05)
        onset_rms = _sample_env(feats["rms_tr"], s_main, sr, hop, radius=1)
        mid_rms = _sample_env(feats["rms_tr"], s_main + 0.50 * raw_dur, sr, hop, radius=1)
        audio_sustains = (onset_rms > 1e-5) and (mid_rms >= 0.25 * onset_rms)

        # Musical pitch for melodic contour: root for chords, loudest melody pitch for single notes
        melody_pitch = kept_pitches[0] if chord_size >= 2 else p_main
        interval_span = (kept_pitches[-1] - kept_pitches[0]) if len(kept_pitches) >= 2 else 0

        out.append({
            "start_s": s_main,
            "end_s": e_main,
            "pitches": kept_pitches,
            "pitch": melody_pitch,
            "interval_span": interval_span,
            "amp": amp_main,
            "chord_size": chord_size,
            "active_stem": active_stem,
            "onset_gt": onset_gt,
            "audio_sustains": audio_sustains,
        })
    return out


def _viterbi_assign_frets(
    events: list[dict],
    max_fret: int,
    p_low: float,
    p_high: float,
) -> list[int]:
    """Viterbi DP solver: guarantees pitch-contour faithfulness and ergonomic 5-fret movement."""
    n = len(events)
    if n == 0:
        return []
    k = max_fret + 1
    span = max(8.0, p_high - p_low)

    def ideal_fret(pitch: int) -> float:
        norm = max(0.0, min(1.0, (pitch - p_low) / span))
        return norm * max_fret

    dp = np.full((n, k), 1e9, dtype=float)
    back = np.zeros((n, k), dtype=int)

    # First note unary cost
    id0 = ideal_fret(events[0]["pitch"])
    for f in range(k):
        dp[0, f] = abs(f - id0) * 1.2

    for i in range(1, n):
        p_cur = events[i]["pitch"]
        p_prev = events[i - 1]["pitch"]
        dpitch = p_cur - p_prev
        id_f = ideal_fret(p_cur)
        dt_ticks = events[i]["tick"] - events[i - 1]["tick"]
        is_new_phrase = dt_ticks >= RESOLUTION * 4  # >= 1 full bar rest resets hand position!

        for f in range(k):
            # Unary cost: keep Green (0) for bottom pitches and Orange (max_fret) for top pitches
            unary = abs(f - id_f) * 1.15
            if f == 0 and id_f > 1.2:
                unary += 0.6
            if f == max_fret and id_f < max_fret - 1.2:
                unary += 0.6

            best_cost = 1e9
            best_pf = 0
            for pf in range(k):
                if is_new_phrase:
                    trans = 0.0
                else:
                    df = f - pf
                    if dpitch == 0:
                        trans = 0.0 if df == 0 else 12.0 + abs(df)
                    elif dpitch > 0:
                        if df > 0:
                            # Ideal step size scales with pitch jump
                            ideal_step = 1 if dpitch <= 3 else (2 if dpitch <= 7 else 3)
                            trans = abs(df - ideal_step) * 0.8
                        elif df == 0:
                            # Only allow staying put at ceiling (max_fret) or very small +1 semitone
                            trans = 1.5 if pf == max_fret else (3.5 if dpitch == 1 else 6.0)
                        else:
                            # Going down when pitch goes up: strongly forbidden unless wrapping from top fret!
                            trans = 2.8 if (pf == max_fret and f in (1, 2)) else (16.0 + abs(df) * 2.0)
                    else:  # dpitch < 0
                        if df < 0:
                            ideal_step = 1 if abs(dpitch) <= 3 else (2 if abs(dpitch) <= 7 else 3)
                            trans = abs(abs(df) - ideal_step) * 0.8
                        elif df == 0:
                            trans = 1.5 if pf == 0 else (3.5 if dpitch == -1 else 6.0)
                        else:
                            trans = 2.8 if (pf == 0 and f in (max_fret - 1, max_fret - 2)) else (16.0 + abs(df) * 2.0)

                    # Discourage awkward 4-fret teleport (0 <-> 4) unless pitch leaps >= 10 semitones
                    if abs(df) >= 4 and abs(dpitch) < 10:
                        trans += 6.0

                cost = dp[i - 1, pf] + trans + unary
                if cost < best_cost:
                    best_cost = cost
                    best_pf = pf
            dp[i, f] = best_cost
            back[i, f] = best_pf

    # Backtrack optimal path
    frets = [0] * n
    frets[-1] = int(np.argmin(dp[-1]))
    for i in range(n - 2, -1, -1):
        frets[i] = int(back[i + 1, frets[i + 1]])
    return frets


def _lock_repeated_bar_motifs(
    events: list[dict],
    frets: list[int],
) -> tuple[list[int], int]:
    """Detect repeated 1-bar & half-bar musical hooks (by quantized rhythm + pitch contour) and lock their fret shapes."""
    out_frets = list(frets)
    locked_units = 0

    for unit_ticks, min_notes in ((RESOLUTION * 4, 3), (RESOLUTION * 2, 3)):
        buckets: dict[int, list[int]] = {}
        for idx, ev in enumerate(events):
            b = ev["tick"] // unit_ticks
            buckets.setdefault(b, []).append(idx)

        canonical: dict[tuple, list[int]] = {}
        for b in sorted(buckets.keys()):
            idxs = buckets[b]
            if len(idxs) < min_notes or len(idxs) > 12:
                continue
            # Signature: (beat_slot_in_quarter, relative contour steps -1/0/+1, coarse interval step)
            sig_items = []
            for k, i in enumerate(idxs):
                slot = (events[i]["tick"] % unit_ticks) // 96
                if k == 0:
                    sig_items.append((slot, 0, 0))
                else:
                    dp = events[i]["pitch"] - events[idxs[k - 1]]["pitch"]
                    sgn = 0 if abs(dp) <= 1 else (1 if dp > 0 else -1)
                    mag = min(2, int(round(abs(dp) / 4.0)))
                    sig_items.append((slot, sgn, mag))
            fp = tuple(sig_items)
            if fp in canonical and len(canonical[fp]) == len(idxs):
                # Only lock if the anchor pitch is within an octave (same register/hook)
                if abs(events[idxs[0]]["pitch"] - events[canonical[fp][0]]["pitch"]) <= 7:
                    for i, ci in zip(idxs, canonical[fp]):
                        out_frets[i] = out_frets[ci]
                    locked_units += 1
            else:
                canonical[fp] = list(idxs)

    return out_frets, locked_units


def _pick_musical_chord(
    root_fret: int,
    chord_size: int,
    interval_span: int,
    max_fret: int,
    allow_three: bool,
) -> tuple[int, ...]:
    """Pick a guaranteed-playable GH chord whose fret width reflects the real musical interval."""
    if chord_size >= 3 and allow_three and max_fret >= 4:
        cands3 = [c for c in ALLOWED_3_CHORDS if c[-1] <= max_fret]
        if cands3:
            cands3.sort(key=lambda c: (abs(c[0] - root_fret), abs((c[-1] - c[0]) - (4 if interval_span >= 9 else 2))))
            return cands3[0]

    cands2 = [c for c in ALLOWED_2_CHORDS if c[-1] <= max_fret]
    if not cands2:
        return (min(root_fret, max_fret),)

    # Match chord span to actual harmonic interval:
    # 3-4 semitones (3rd) -> adjacent (span 1); 5-7 semitones (4th/5th) -> power chord (span 2); >=8 -> wide (span 3)
    target_span = 1 if interval_span <= 4 else (2 if interval_span <= 10 else 3)
    target_span = min(target_span, max_fret)
    cands2.sort(key=lambda c: (abs(c[0] - root_fret), abs((c[1] - c[0]) - target_span)))
    return cands2[0]


def detect_sections_and_preview(
    mix_wav: Path, guitar_wav: Path, tempo_map: TempoMap, duration_sec: float
) -> tuple[list[tuple[int, str]], int]:
    y_mix, sr = librosa.load(str(mix_wav), sr=22050, mono=True)
    y_gtr, _ = librosa.load(str(guitar_wav), sr=22050, mono=True)

    bar_ticks = RESOLUTION * 4
    total_ticks = tempo_map.sec_to_tick(duration_sec)
    n_bars = max(1, total_ticks // bar_ticks)

    mix_bar_rms, gtr_bar_rms = [], []
    for b in range(n_bars):
        t0, t1 = tempo_map.tick_to_sec(b * bar_ticks), tempo_map.tick_to_sec((b + 1) * bar_ticks)
        s0, s1 = int(t0 * sr), min(len(y_mix), int(t1 * sr))
        if s1 > s0:
            mix_bar_rms.append(float(np.sqrt(np.mean(y_mix[s0:s1] ** 2))))
            gtr_bar_rms.append(float(np.sqrt(np.mean(y_gtr[s0:s1] ** 2))))
        else:
            mix_bar_rms.append(0.0)
            gtr_bar_rms.append(0.0)

    mix_arr, gtr_arr = np.array(mix_bar_rms), np.array(gtr_bar_rms)

    solo_bar = None
    if n_bars >= 16:
        lo, hi = int(n_bars * 0.45), int(n_bars * 0.88)
        best_val, best_b = -1.0, lo
        for b in range(lo, max(lo + 1, hi - 4)):
            val = float(np.mean(gtr_arr[b : b + 4]))
            if val > best_val:
                best_val, best_b = val, b
        if best_val > float(np.median(gtr_arr)) * 1.2:
            solo_bar = (best_b // 4) * 4

    sections: list[tuple[int, str]] = [(0, "Intro")]
    if n_bars >= 12:
        med_e = float(np.median(mix_arr))
        v_num, c_num, solo_done = 1, 1, False
        step_b = 8 if n_bars >= 32 else 4
        b = step_b
        while b < n_bars - 4:
            if solo_bar is not None and not solo_done and abs(b - solo_bar) <= 4:
                sections.append((b * bar_ticks, "Solo"))
                solo_done = True
                b += step_b
                continue
            win_e = float(np.mean(mix_arr[b : min(n_bars, b + step_b)]))
            if win_e >= med_e * 1.05:
                sections.append((b * bar_ticks, f"Chorus {c_num}"))
                c_num += 1
            else:
                sections.append((b * bar_ticks, f"Verse {v_num}"))
                v_num += 1
            b += step_b
        outro_bar = max(step_b, ((n_bars - 4) // 4) * 4)
        if outro_bar * bar_ticks > sections[-1][0]:
            sections.append((outro_bar * bar_ticks, "Outro"))

    best_p_sec = max(10.0, duration_sec * 0.25)
    if n_bars >= 10:
        lo_b, hi_b = int(n_bars * 0.20), int(n_bars * 0.78)
        best_e = -1.0
        for b in range(lo_b, max(lo_b + 1, hi_b)):
            e = float(np.mean(mix_arr[b : min(n_bars, b + 4)]) + 0.5 * np.mean(gtr_arr[b : min(n_bars, b + 4)]))
            if e > best_e:
                best_e = e
                best_p_sec = tempo_map.tick_to_sec(b * bar_ticks)

    return sections, int(round(best_p_sec * 1000))


def build_difficulty_track(
    clusters: list[dict],
    tempo_map: TempoMap,
    diff_name: str,
    density: str = "balanced",
    p_low: float = 48.0,
    p_high: float = 76.0,
) -> tuple[list[tuple[int, tuple[int, ...], int]], list[tuple[int, int]], dict]:
    """Quantize, Viterbi-map, motif-lock, and place chords/sustains/Star Power."""
    cfg = {
        "ExpertSingle": {
            "grid": 48,        # 16th note
            "min_gap": 48,
            "max_fret": 4,
            "amp_pct": 14,
            "allow_3": True,
            "allow_chords": True,
            "chord_min_gap": 96,
        },
        "HardSingle": {
            "grid": 96,        # 8th note
            "min_gap": 96,
            "max_fret": 4,
            "amp_pct": 28,
            "allow_3": True,
            "allow_chords": True,
            "chord_min_gap": 192,
        },
        "MediumSingle": {
            "grid": 96,        # 8th note
            "min_gap": 144,
            "max_fret": 3,     # G R Y B only
            "amp_pct": 44,
            "allow_3": False,
            "allow_chords": True,
            "chord_min_gap": 288,
        },
        "EasySingle": {
            "grid": 192,       # quarter note
            "min_gap": 288,
            "max_fret": 2,     # G R Y only
            "amp_pct": 62,
            "allow_3": False,
            "allow_chords": True,
            "chord_min_gap": 384,
        },
    }[diff_name]

    grid = cfg["grid"]
    min_gap = cfg["min_gap"]
    max_fret = cfg["max_fret"]
    amp_pct = cfg["amp_pct"]

    if density == "chill":
        amp_pct = min(80, amp_pct + 14)
        min_gap = int(min_gap * 1.25)
    elif density == "shred":
        amp_pct = max(4, amp_pct - 10)

    if not clusters:
        return [], [], {"contour_acc": 100.0, "locked_bars": 0}

    amps = np.array([c["amp"] for c in clusters], dtype=float)
    amp_thresh = float(np.percentile(amps, amp_pct))

    # Quantize to clean musical grid (48 = 1/16, 96 = 1/8, 192 = 1/4)
    by_tick: dict[int, dict] = {}
    for c in clusters:
        raw_tick = tempo_map.sec_to_tick(c["start_s"])
        q_tick = int(round(raw_tick / grid)) * grid
        end_tick = tempo_map.sec_to_tick(c["end_s"])
        dur_ticks = max(0, int(round((end_tick - q_tick) / 48)) * 48)
        on_beat = (q_tick % RESOLUTION) == 0
        on_downbeat = (q_tick % (RESOLUTION * 4)) == 0
        score = c["amp"] * (1.18 if on_downbeat else (1.08 if on_beat else 1.0))
        if score < amp_thresh and not (on_downbeat and c["amp"] >= np.percentile(amps, 40)):
            continue
        prev = by_tick.get(q_tick)
        if prev is None or score > prev["score"]:
            by_tick[q_tick] = {**c, "tick": q_tick, "dur_ticks": dur_ticks, "score": score}

    ordered = sorted(by_tick.values(), key=lambda x: x["tick"])
    filtered: list[dict] = []
    for ev in ordered:
        if not filtered:
            filtered.append(ev)
        elif ev["tick"] - filtered[-1]["tick"] < min_gap:
            if ev["score"] > filtered[-1]["score"] * 1.15:
                filtered[-1] = ev
        else:
            filtered.append(ev)

    if not filtered:
        return [], [], {"contour_acc": 100.0, "locked_bars": 0}

    # Step 1: Viterbi optimal pitch-contour & ergonomic 5-fret assignment
    raw_frets = _viterbi_assign_frets(filtered, max_fret, p_low, p_high)
    # Step 2: Lock repeated 1-bar musical motifs to identical fret sequences
    frets, locked_bars = _lock_repeated_bar_motifs(filtered, raw_frets)

    # Measure pitch-contour direction accuracy for quality reporting
    contour_ok, contour_tot = 0, 0
    for i in range(1, len(filtered)):
        if filtered[i]["tick"] - filtered[i - 1]["tick"] >= RESOLUTION * 4:
            continue
        dp = filtered[i]["pitch"] - filtered[i - 1]["pitch"]
        df = frets[i] - frets[i - 1]
        contour_tot += 1
        if (dp == 0 and df == 0) or (dp > 0 and df > 0) or (dp < 0 and df < 0):
            contour_ok += 1
    contour_acc = round(100.0 * contour_ok / max(1, contour_tot), 1)

    # Step 3: Build final note events with true polyphonic chords & audio-verified sustains
    events: list[tuple[int, tuple[int, ...], int]] = []
    last_chord_tick = -99999
    for i, ev in enumerate(filtered):
        base_fret = frets[i]
        want_chord = (
            cfg["allow_chords"]
            and ev["chord_size"] >= 2
            and (ev["tick"] - last_chord_tick) >= cfg["chord_min_gap"]
        )
        if want_chord:
            # On Easy, only allow 2-note power chords on strong beats
            if diff_name == "EasySingle" and (ev["tick"] % RESOLUTION) != 0:
                note_frets = (base_fret,)
            else:
                note_frets = _pick_musical_chord(
                    base_fret, ev["chord_size"], ev["interval_span"], max_fret, cfg["allow_3"]
                )
                last_chord_tick = ev["tick"]
        else:
            note_frets = (base_fret,)

        # Audio-verified sustain: require duration >= 1 beat AND real stem sustain energy
        sustain = 0
        if ev["dur_ticks"] >= 144 and ev["audio_sustains"]:
            max_sus = ev["dur_ticks"]
            if i + 1 < len(filtered):
                gap = filtered[i + 1]["tick"] - ev["tick"]
                max_sus = min(max_sus, gap - 48)
            max_sus = (max_sus // 48) * 48
            if max_sus >= 96:
                sustain = max_sus

        events.append((ev["tick"], note_frets, sustain))

    # Step 4: Place Star Power phrases (S 2) every ~8-12 bars on active energetic windows
    sp_phrases: list[tuple[int, int]] = []
    bar_ticks = RESOLUTION * 4
    last_tick = events[-1][0]
    win_len = bar_ticks * 2
    cursor = bar_ticks * 4
    while cursor + win_len <= last_tick:
        best_cnt, best_start = 0, cursor
        for off in range(0, bar_ticks * 5, bar_ticks):
            s = cursor + off
            e = s + win_len
            cnt = sum(1 for tk, _, _ in events if s <= tk < e)
            if cnt > best_cnt:
                best_cnt, best_start = cnt, s
        if best_cnt >= 4:
            in_win = [tk for tk, _, _ in events if best_start <= tk < best_start + win_len]
            sp_start = in_win[0]
            sp_len = max(RESOLUTION, in_win[-1] + 48 - sp_start)
            if not sp_phrases or sp_start >= sp_phrases[-1][0] + sp_phrases[-1][1] + bar_ticks * 4:
                sp_phrases.append((sp_start, sp_len))
            cursor = sp_start + bar_ticks * 10
        else:
            cursor += bar_ticks * 4

    if not sp_phrases and len(events) >= 6:
        mid = len(events) // 3
        sp_s = events[mid][0]
        sp_e = events[min(len(events) - 1, mid + 4)][0] + 48
        sp_phrases.append((sp_s, max(RESOLUTION, sp_e - sp_s)))

    return events, sp_phrases, {"contour_acc": contour_acc, "locked_bars": locked_bars}


def _clean_chart_year(year: str) -> str:
    cleaned = re.sub(r'^["\',\s]+', "", str(year or "2026")).strip(' "\'').replace('"', "'")
    return cleaned or "2026"


def write_notes_chart(
    dest: Path,
    meta: SongMeta,
    tempo_map: TempoMap,
    sections: list[tuple[int, str]],
    diff_tracks: dict[str, tuple[list[tuple[int, tuple[int, ...], int]], list[tuple[int, int]], dict]],
) -> None:
    def esc(s: str) -> str:
        return s.replace('"', "'")

    lines = [
        "[Song]", "{",
        f'  Name = "{esc(meta.title)}"',
        f'  Artist = "{esc(meta.artist)}"',
        '  Charter = "Suno2CH v2"',
        f'  Album = "{esc(meta.album)}"',
        f'  Year = "{_clean_chart_year(meta.year)}"',
        "  Offset = 0",
        f"  Resolution = {RESOLUTION}",
        "  Player2 = bass",
        "  Difficulty = 0",
        "  PreviewStart = 0",
        "  PreviewEnd = 0",
        f'  Genre = "{esc(meta.genre)}"',
        '  MediaType = "cd"',
        '  MusicStream = "song.ogg"',
        '  GuitarStream = "guitar.ogg"',
        "}",
        "[SyncTrack]", "{", "  0 = TS 4",
    ]
    for tk, mbpm in tempo_map.events:
        lines.append(f"  {tk} = B {mbpm}")
    lines.extend(["}", "[Events]", "{"])
    for tk, name in sections:
        lines.append(f'  {tk} = E "section {esc(name)}"')
    lines.append("}")

    for diff in ("ExpertSingle", "HardSingle", "MediumSingle", "EasySingle"):
        notes, sp, _ = diff_tracks[diff]
        merged: list[tuple[int, int, str]] = []
        for tk, sp_len in sp:
            merged.append((tk, 0, f"  {tk} = S 2 {sp_len}"))
        for tk, frets, sus in notes:
            for f in frets:
                assert 0 <= f <= 4, f"Forbidden fret {f}!"
                merged.append((tk, 1 + f, f"  {tk} = N {f} {sus}"))
        merged.sort(key=lambda x: (x[0], x[1]))
        lines.extend([f"[{diff}]", "{"])
        lines.extend(row[2] for row in merged)
        lines.append("}")

    dest.write_text("\n".join(lines) + "\n", encoding="utf-8")


def write_song_ini(
    dest: Path,
    meta: SongMeta,
    duration_sec: float,
    preview_start_ms: int,
    expert_nps: float,
    charter_label: str = "Suno2CH v3 (Fretformer 3)",
    loading_phrase: str = "Charted by Suno2CH v3 · Fretformer 3 (5-fret Guitar Hero · Auto Density)",
    parts: Optional[list[str]] = None,
) -> None:
    part_set = {p.lower() for p in (parts or ["guitar"])}
    diff_guitar = max(1, min(6, int(round(expert_nps * 1.15))))
    diff_bass = 3 if "bass" in part_set else -1
    diff_drums = 3 if "drums" in part_set else -1
    diff_vocals = 3 if "vocals" in part_set else -1
    ini = [
        "[song]",
        f"name = {meta.title}",
        f"artist = {meta.artist}",
        f"album = {meta.album}",
        f"genre = {meta.genre}",
        f"year = {meta.year}",
        f"charter = {charter_label}",
        f"diff_guitar = {diff_guitar}",
        f"diff_bass = {diff_bass}",
        f"diff_drums = {diff_drums}",
        "diff_keys = -1",
        f"diff_vocals = {diff_vocals}",
    ]
    if "drums" in part_set:
        ini.append("pro_drums = True")
    ini.extend([
        f"song_length = {int(round(duration_sec * 1000))}",
        f"preview_start_time = {preview_start_ms}",
        "icon = suno2ch",
        f"loading_phrase = {loading_phrase}",
    ])
    dest.write_text("\n".join(ini) + "\n", encoding="utf-8")


AUTOCHART_PART_FOLDERS = {
    "guitar": ("fretformer-3-guitar", "f3-guitar-1", 675),
    "bass": ("fretformer-3-bass", "f3-bass-1", 568),
    "drums": ("fretformer-3-drums", "f3-drums-1", 644),
    "vocals": ("vocals-small", "vocals-0.6b-1", 1270),
}
SHARED_F3_MODEL_FOLDERS = ("melsplit-1", "mel-80-1", "md-beat-1")


def _autochart_paths() -> tuple[Path, Path, Path]:
    base = Path(__file__).resolve().parent
    models_dir = Path(os.environ.get("SUNO2CH_AUTOCHART_MODELS", str(base / "autochart_models")))
    cache_dir = Path(os.environ.get("SUNO2CH_AUTOCHART_CACHE", str(base / "autochart_cache")))
    return base, models_dir, cache_dir


def list_autochart_models() -> dict:
    """Fast local check for installed Fretformer 3 instrument packs."""
    _, models_dir, _ = _autochart_paths()
    shared_ready = all((models_dir / f / "manifest.json").is_file() for f in SHARED_F3_MODEL_FOLDERS)
    parts: dict[str, dict] = {}
    for part_name, (pack_id, folder, approx_mb) in AUTOCHART_PART_FOLDERS.items():
        installed = (models_dir / folder / "manifest.json").is_file() or (
            part_name == "guitar" and (models_dir / "manifest.json").is_file()
        )
        parts[part_name] = {
            "pack_id": pack_id,
            "folder": folder,
            "installed": installed,
            "ready": bool(installed and shared_ready),
            "size_mb": approx_mb,
        }
    return {
        "ok": True,
        "autochart_ready": autochart_available(),
        "shared_ready": shared_ready,
        "models_dir": str(models_dir),
        "parts": parts,
    }


def install_autochart_pack(
    pack_id: str,
    progress_cb: Optional[Callable[[str, int, str], None]] = None,
) -> dict:
    base, models_dir, cache_dir = _autochart_paths()
    node_bin = _find_node_bin()
    if not node_bin:
        raise RuntimeError("Node.js not found for Autochart v3")
    runner = base / "autochart_runner.cjs"
    hw = os.environ.get("SUNO2CH_AUTOCHART_HW", "auto")
    cmd = [
        node_bin,
        str(runner),
        "--install-only",
        "--pack", pack_id,
        "--models", str(models_dir),
        "--cache", str(cache_dir),
        "--hardware", hw,
    ]
    proc = subprocess.Popen(
        cmd,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
        encoding="utf-8",
        errors="replace",
    )
    result_obj = None
    assert proc.stdout is not None
    for line in proc.stdout:
        line = line.strip()
        if line.startswith("PROGRESS_JSON:") and progress_cb:
            try:
                ev = json.loads(line[len("PROGRESS_JSON:"):])
                progress_cb(ev.get("stage", "installing"), int(ev.get("pct", 10)), ev.get("message", f"Installing {pack_id}..."))
            except Exception:
                pass
        elif line.startswith("RESULT_JSON:"):
            result_obj = json.loads(line[len("RESULT_JSON:"):])
    stderr_txt = proc.stderr.read() if proc.stderr else ""
    rc = proc.wait()
    if rc != 0 or not result_obj or not result_obj.get("ok"):
        raise RuntimeError(f"Model pack install failed (rc={rc}): {stderr_txt[-400:]}")
    return result_obj


def resolve_mix_audio_for_song(song_dir: Path) -> Path:
    """Return a single full-mix audio file for preview/reroll/inpaint, mixing legacy v2 stems if needed."""
    song_ogg = song_dir / "song.ogg"
    guitar_ogg = song_dir / "guitar.ogg"
    if song_ogg.is_file() and guitar_ogg.is_file():
        mix_ogg = song_dir / ".preview_mix.ogg"
        if (
            not mix_ogg.is_file()
            or mix_ogg.stat().st_mtime < max(song_ogg.stat().st_mtime, guitar_ogg.stat().st_mtime)
        ):
            tmp_mix = song_dir / f".preview_mix_{uuid.uuid4().hex[:8]}.tmp.ogg"
            try:
                cmd = [
                    "ffmpeg", "-y", "-v", "error",
                    "-i", str(song_ogg),
                    "-i", str(guitar_ogg),
                    "-filter_complex", "amix=inputs=2:duration=longest:dropout_transition=0:normalize=0",
                    "-c:a", "libvorbis", "-q:a", "5",
                    str(tmp_mix),
                ]
                subprocess.run(cmd, check=True)
                os.replace(tmp_mix, mix_ogg)
            finally:
                if tmp_mix.exists():
                    try:
                        tmp_mix.unlink()
                    except OSError:
                        pass
        return mix_ogg
    if song_ogg.is_file():
        return song_ogg
    if guitar_ogg.is_file():
        return guitar_ogg
    raise FileNotFoundError(f"No audio file found in {song_dir}")


def _read_song_meta_from_ini(song_dir: Path) -> tuple[SongMeta, float]:
    import configparser
    ini_p = song_dir / "song.ini"
    cfg = configparser.ConfigParser(interpolation=None)
    s: dict = {}
    if ini_p.is_file():
        try:
            cfg.read(ini_p, encoding="utf-8")
            if "song" in cfg:
                s = dict(cfg["song"])
        except Exception:
            pass
    meta = SongMeta(
        title=s.get("name", song_dir.name),
        artist=s.get("artist", "Suno2CH"),
        album=s.get("album", "Suno Originals"),
        genre=s.get("genre", "Suno Original"),
        year=s.get("year", "2026"),
    )
    dur_sec = float(s.get("song_length", "0") or 0) / 1000.0
    return meta, dur_sec


def _save_chart_meta(song_dir: Path, payload: dict) -> None:
    tmp_path: Optional[Path] = None
    try:
        meta_path = song_dir / ".chart_meta.json"
        fd, tmp_name = tempfile.mkstemp(prefix=".chart_meta_", suffix=".tmp.json", dir=str(song_dir))
        tmp_path = Path(tmp_name)
        with os.fdopen(fd, "w", encoding="utf-8") as f:
            f.write(json.dumps(payload, indent=2))
        os.replace(tmp_path, meta_path)
    except Exception:
        if tmp_path is not None and tmp_path.exists():
            try:
                tmp_path.unlink()
            except OSError:
                pass


def _find_node_bin() -> Optional[str]:
    base = Path(__file__).resolve().parent
    for cand in (
        base / "node" / "node.exe",
        base / "node" / "bin" / "node",
        Path(os.environ.get("SUNO2CH_NODE_BIN", "")) if os.environ.get("SUNO2CH_NODE_BIN") else None,
    ):
        if cand and cand.is_file():
            return str(cand)
    return shutil.which("node")


def autochart_available() -> bool:
    base = Path(__file__).resolve().parent
    runner = base / "autochart_runner.cjs"
    rt = base / "autochart_runtime" / "node_modules" / "onnxruntime-node"
    return bool(_find_node_bin() and runner.is_file() and rt.exists())


def _rewrite_chart_song_header(chart_path: Path, meta: SongMeta, has_guitar_ogg: bool = False) -> None:
    txt = chart_path.read_text(encoding="utf-8")
    def esc(s: str) -> str:
        return s.replace('"', "'")
    hdr_lines = [
        "[Song]",
        "{",
        f'  Name = "{esc(meta.title)}"',
        f'  Artist = "{esc(meta.artist)}"',
        f'  Charter = "Suno2CH v3 (Fretformer 3)"',
        f'  Album = "{esc(meta.album)}"',
        f'  Year = "{_clean_chart_year(meta.year)}"',
        "  Offset = 0",
        "  Resolution = 192",
        "  Player2 = bass",
        "  Difficulty = 0",
        "  PreviewStart = 0",
        "  PreviewEnd = 0",
        f'  Genre = "{esc(meta.genre)}"',
        '  MediaType = "cd"',
        '  MusicStream = "song.ogg"',
    ]
    if has_guitar_ogg:
        hdr_lines.append('  GuitarStream = "guitar.ogg"')
    hdr_lines.append("}")
    new_hdr = "\n".join(hdr_lines)
    txt2 = re.sub(r"\[Song\]\s*\{.*?\}", new_hdr, txt, count=1, flags=re.S)
    chart_path.write_text(txt2, encoding="utf-8")


_active_autochart_procs: set[subprocess.Popen] = set()
_active_procs_lock = threading.Lock() if "threading" in globals() else __import__("threading").Lock()
_autochart_cancel_epoch = 0


def cancel_active_jobs() -> int:
    """Terminate any currently running Autochart v3 child processes so stuck/accidental jobs stop fast."""
    global _autochart_cancel_epoch
    _autochart_cancel_epoch += 1
    killed = 0
    with _active_procs_lock:
        procs = list(_active_autochart_procs)
    for p in procs:
        try:
            if p.poll() is None:
                p.terminate()
                try:
                    p.wait(timeout=2.0)
                except Exception:
                    p.kill()
                killed += 1
        except Exception:
            pass
    return killed


def _run_autochart_v3(
    mix_audio: Path,
    out_chart: Path,
    meta: SongMeta,
    report: Callable[[str, int, str], None],
    gen_options: Optional[dict] = None,
) -> dict:
    base, models_dir, cache_dir = _autochart_paths()
    node_bin = _find_node_bin()
    if not node_bin:
        raise RuntimeError("Node.js not found for Autochart v3")
    runner = base / "autochart_runner.cjs"
    hw = os.environ.get("SUNO2CH_AUTOCHART_HW", "auto")

    opts_file: Optional[Path] = None
    cmd = [
        node_bin,
        str(runner),
        "--audio", str(mix_audio),
        "--out", str(out_chart),
        "--models", str(models_dir),
        "--cache", str(cache_dir),
        "--hardware", hw,
        "--title", meta.title,
        "--artist", meta.artist,
    ]
    if gen_options:
        fd, opts_path_str = tempfile.mkstemp(prefix="suno2ch_opts_", suffix=".json")
        opts_file = Path(opts_path_str)
        with os.fdopen(fd, "w", encoding="utf-8") as f:
            json.dump(gen_options, f)
        cmd.extend(["--options-json", str(opts_file)])

    start_epoch = _autochart_cancel_epoch
    proc: Optional[subprocess.Popen] = None
    try:
        proc = subprocess.Popen(
            cmd,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            encoding="utf-8",
            errors="replace",
        )
        with _active_procs_lock:
            _active_autochart_procs.add(proc)
        result_obj = None
        assert proc.stdout is not None
        for line in proc.stdout:
            if _autochart_cancel_epoch != start_epoch:
                raise RuntimeError("Job cancelled by user")
            line = line.strip()
            if line.startswith("PROGRESS_JSON:"):
                try:
                    ev = json.loads(line[len("PROGRESS_JSON:"):])
                    report(ev.get("stage", "transcribing"), int(ev.get("pct", 50)), ev.get("message", "Fretformer 3..."))
                except Exception:
                    pass
            elif line.startswith("RESULT_JSON:"):
                result_obj = json.loads(line[len("RESULT_JSON:"):])
        stderr_txt = proc.stderr.read() if proc.stderr else ""
        rc = proc.wait()
        if _autochart_cancel_epoch != start_epoch:
            raise RuntimeError("Job cancelled by user")
        if rc != 0 or not result_obj or not result_obj.get("ok"):
            err_lines = [ln.strip() for ln in stderr_txt.splitlines() if ln.strip() and not ln.strip().startswith("at ")]
            err_summary = " | ".join(err_lines[-3:]) if err_lines else stderr_txt[-300:].strip()
            raise RuntimeError(f"Autochart v3 failed (rc={rc}): {err_summary[:360]}")
        return result_obj
    finally:
        if proc is not None:
            with _active_procs_lock:
                _active_autochart_procs.discard(proc)
        if opts_file and opts_file.exists():
            try:
                opts_file.unlink()
            except Exception:
                pass


def update_song_ini_for_chart(song_dir: Path, chart_path: Path) -> None:
    """Keep song.ini diff_*/pro_drums keys aligned with the active notes.chart."""
    meta, dur_sec = _read_song_meta_from_ini(song_dir)
    if dur_sec <= 0.0:
        try:
            audio_path = resolve_mix_audio_for_song(song_dir)
            info = sf.info(str(audio_path))
            dur_sec = float(info.frames) / float(info.samplerate)
        except Exception:
            dur_sec = 180.0
    txt = chart_path.read_text(encoding="utf-8-sig", errors="ignore")
    parts = ["guitar"]
    if "[ExpertDoubleBass]" in txt or "[HardDoubleBass]" in txt:
        parts.append("bass")
    if "[ExpertDrums]" in txt or "[HardDrums]" in txt:
        parts.append("drums")
    if 'E "lyric ' in txt or "E lyric " in txt:
        parts.append("vocals")
    m_exp = re.search(r"\[ExpertSingle\]\s*\{([\s\S]*?)\}", txt)
    exp_ticks = set(re.findall(r"^\s*(\d+)\s*=\s*N\s+[0-4]\s+", m_exp.group(1), re.M)) if m_exp else set()
    expert_nps = len(exp_ticks) / max(1.0, dur_sec)
    preview_ms = int(round(min(max(15.0, dur_sec * 0.28), max(15.0, dur_sec - 25.0)) * 1000))
    write_song_ini(song_dir / "song.ini", meta, dur_sec, preview_ms, expert_nps, parts=parts)


def reroll_existing_song(
    song_dir: Path,
    gen_options: Optional[dict] = None,
    progress_cb: Optional[Callable[[str, int, str], None]] = None,
    out_chart_path: Optional[Path] = None,
) -> dict:
    """Re-chart an existing song folder using cached stems/beats and new Fretformer 3 options.
    When out_chart_path is provided (draft mode), live notes.chart/song.ini are left untouched."""
    if not autochart_available():
        raise RuntimeError("Fretformer 3 runtime is not available on this PC.")
    t_start = time.time()

    def report(stage: str, pct: int, msg: str) -> None:
        if progress_cb:
            progress_cb(stage, pct, msg)

    meta, dur_sec = _read_song_meta_from_ini(song_dir)
    audio_path = resolve_mix_audio_for_song(song_dir)
    if dur_sec <= 0.0:
        try:
            info = sf.info(str(audio_path))
            dur_sec = float(info.frames) / float(info.samplerate)
        except Exception:
            dur_sec = 180.0

    opts = dict(gen_options or {})
    if opts.get("seedMode") != "fixed" and not opts.get("seed"):
        opts["seedMode"] = "random"

    dest_chart = out_chart_path if out_chart_path is not None else (song_dir / "notes.chart")
    tmp_chart = dest_chart.parent / f".reroll_{os.getpid()}_{uuid.uuid4().hex[:8]}.notes.chart"
    tmp_chart.parent.mkdir(parents=True, exist_ok=True)
    target_mode = str(opts.get("target") or "auto").strip().lower()
    tmp_target_wav: Optional[Path] = None
    try:
        chart_audio = audio_path
        if target_mode not in ("", "auto", "full_mix"):
            chart_audio = build_targeted_audio_for_chart(
                audio_path, dest_chart.parent, target_mode, song_dir / ".stems", report=report
            )
            if chart_audio != audio_path:
                tmp_target_wav = chart_audio
        report("transcribing", 12, f"Re-rolling '{meta.title}' with Fretformer 3...")
        ac_res = _run_autochart_v3(chart_audio, tmp_chart, meta, report, gen_options=opts)
        has_gtr = (song_dir / "guitar.ogg").is_file()
        _rewrite_chart_song_header(tmp_chart, meta, has_guitar_ogg=has_gtr)
        if out_chart_path is None:
            import validate_chart as _vc
            val = _vc.validate_package(song_dir, chart_path_override=tmp_chart)
            if not val.get("ok"):
                raise RuntimeError("Re-rolled chart failed validation: " + "; ".join(val.get("errors", [])[:3]))
        os.replace(tmp_chart, dest_chart)
    finally:
        if tmp_chart.exists():
            try:
                tmp_chart.unlink()
            except Exception:
                pass
        if tmp_target_wav is not None and tmp_target_wav.exists():
            try:
                tmp_target_wav.unlink()
            except Exception:
                pass

    parts = ac_res.get("parts") or ["guitar"]
    if out_chart_path is None:
        expert_events = int(ac_res.get("counts", {}).get("ExpertSingle", 0))
        expert_nps = expert_events / max(1.0, dur_sec)
        preview_ms = int(round(min(max(15.0, dur_sec * 0.28), max(15.0, dur_sec - 25.0)) * 1000))
        write_song_ini(
            song_dir / "song.ini",
            meta,
            dur_sec,
            preview_ms,
            expert_nps,
            parts=parts,
        )
        _save_chart_meta(song_dir, {
            "controls": {k: v for k, v in opts.items() if k != "inpaint"},
            "used_seed": ac_res.get("usedSeed"),
            "preset_id": ac_res.get("presetId", opts.get("presetId", "standard")),
            "parts": parts,
            "updated_at": time.time(),
        })
    elapsed = round(time.time() - t_start, 2)
    report("done", 100, f"Draft ready for '{meta.title}' in {elapsed}s!" if out_chart_path else f"Re-rolled '{meta.title}' in {elapsed}s!")
    return {
        "ok": True,
        "mode": "reroll",
        "draft": out_chart_path is not None,
        "engine": "suno2ch_v3_fretformer3",
        "song_dir": str(song_dir),
        "folder_name": song_dir.name,
        "title": meta.title,
        "artist": meta.artist,
        "bpm": ac_res.get("bpm", 120.0),
        "duration_sec": round(dur_sec, 2),
        "counts": ac_res.get("counts", {}),
        "parts": parts,
        "used_seed": ac_res.get("usedSeed"),
        "chart_path": str(dest_chart),
        "elapsed_sec": elapsed,
    }


def inpaint_existing_song(
    song_dir: Path,
    inpaint_spec: dict,
    gen_options: Optional[dict] = None,
    progress_cb: Optional[Callable[[str, int, str], None]] = None,
    out_chart_path: Optional[Path] = None,
) -> dict:
    """Regenerate selected bar/tick regions of an existing song's notes.chart.
    When out_chart_path is provided (draft mode), live notes.chart is left untouched."""
    if not autochart_available():
        raise RuntimeError("Fretformer 3 runtime is not available on this PC.")
    t_start = time.time()

    def report(stage: str, pct: int, msg: str) -> None:
        if progress_cb:
            progress_cb(stage, pct, msg)

    src_chart = song_dir / "notes.chart"
    if not src_chart.is_file():
        raise FileNotFoundError(f"notes.chart not found in {song_dir}")
    meta, dur_sec = _read_song_meta_from_ini(song_dir)
    audio_path = resolve_mix_audio_for_song(song_dir)

    opts = dict(gen_options or {})
    opts["inpaint"] = {
        **inpaint_spec,
        "chartPath": str(src_chart),
    }

    dest_chart = out_chart_path if out_chart_path is not None else src_chart
    tmp_chart = dest_chart.parent / f".inpaint_{os.getpid()}_{uuid.uuid4().hex[:8]}.notes.chart"
    tmp_chart.parent.mkdir(parents=True, exist_ok=True)
    target_mode = str(opts.get("target") or "auto").strip().lower()
    tmp_target_wav2: Optional[Path] = None
    try:
        chart_audio = audio_path
        if target_mode not in ("", "auto", "full_mix"):
            chart_audio = build_targeted_audio_for_chart(
                audio_path, dest_chart.parent, target_mode, song_dir / ".stems", report=report
            )
            if chart_audio != audio_path:
                tmp_target_wav2 = chart_audio
        report("inpainting", 12, f"Regenerating bars in '{meta.title}'...")
        ac_res = _run_autochart_v3(chart_audio, tmp_chart, meta, report, gen_options=opts)
        has_gtr = (song_dir / "guitar.ogg").is_file()
        _rewrite_chart_song_header(tmp_chart, meta, has_guitar_ogg=has_gtr)
        if out_chart_path is None:
            import validate_chart as _vc
            val = _vc.validate_package(song_dir, chart_path_override=tmp_chart)
            if not val.get("ok"):
                raise RuntimeError("Inpainted chart failed validation: " + "; ".join(val.get("errors", [])[:3]))
        os.replace(tmp_chart, dest_chart)
    finally:
        if tmp_chart.exists():
            try:
                tmp_chart.unlink()
            except Exception:
                pass
        if tmp_target_wav2 is not None and tmp_target_wav2.exists():
            try:
                tmp_target_wav2.unlink()
            except Exception:
                pass

    elapsed = round(time.time() - t_start, 2)
    report("done", 100, f"Draft ready ({', '.join(ac_res.get('updatedSections', []))}) in {elapsed}s!")
    return {
        "ok": True,
        "mode": "inpaint",
        "draft": out_chart_path is not None,
        "engine": "suno2ch_v3_fretformer3",
        "song_dir": str(song_dir),
        "folder_name": song_dir.name,
        "title": meta.title,
        "artist": meta.artist,
        "duration_sec": round(dur_sec, 2),
        "updated_sections": ac_res.get("updatedSections", []),
        "used_seed": ac_res.get("usedSeed"),
        "chart_path": str(dest_chart),
        "elapsed_sec": elapsed,
    }


def chart_song(
    source: str,
    output_root: Path,
    title_override: Optional[str] = None,
    artist_override: Optional[str] = None,
    album_override: Optional[str] = None,
    density: str = "auto",
    suno_url_for_meta: Optional[str] = None,
    progress_cb: Optional[Callable[[str, int, str], None]] = None,
    cached_stems_dir: Optional[Path] = None,
    engine: str = "auto",
    gen_options: Optional[dict] = None,
    cover_override: Optional[str | Path] = None,
) -> dict:
    t_start = time.time()

    def report(stage: str, pct: int, msg: str) -> None:
        if progress_cb:
            progress_cb(stage, pct, msg)

    output_root.mkdir(parents=True, exist_ok=True)

    with tempfile.TemporaryDirectory(prefix="suno2ch_") as tmp:
        work = Path(tmp)
        src_path = Path(source)
        cover_src: Optional[Path] = None

        if src_path.exists() and src_path.is_file():
            report("downloading", 8, f"Loading local file {src_path.name}")
            audio_src = src_path
            if suno_url_for_meta and extract_suno_id(suno_url_for_meta):
                try:
                    cover_src, meta = fetch_suno_metadata(suno_url_for_meta, work)
                except Exception:
                    meta = SongMeta(title=src_path.stem.replace("_", " ").strip())
            else:
                meta = SongMeta(title=src_path.stem.replace("_", " ").strip())
            if cover_src is None and src_path.suffix.lower() in (".mp4", ".m4v", ".mov", ".mkv", ".webm", ".avi", ".3gp", ".ts", ".mts", ".m2ts", ".flv", ".wmv", ".mpg", ".mpeg"):
                cover_src = extract_video_thumbnail(src_path, work / "video_thumb.jpg")
        else:
            report("downloading", 8, "Downloading media & metadata...")
            audio_src, cover_src, meta = fetch_any_url_source(source, work)
            if cover_src is None and audio_src.suffix.lower() in (".mp4", ".m4v", ".mov", ".mkv", ".webm", ".avi", ".3gp", ".ts", ".mts", ".m2ts", ".flv", ".wmv", ".mpg", ".mpeg"):
                cover_src = extract_video_thumbnail(audio_src, work / "video_thumb.jpg")

        if title_override and title_override.strip():
            meta.title = title_override.strip()
        if artist_override and artist_override.strip():
            meta.artist = artist_override.strip()
        if album_override and album_override.strip():
            meta.album = album_override.strip()
        if cover_override:
            cov_p = Path(cover_override)
            if cov_p.is_file() and cov_p.stat().st_size > 500:
                cover_src = cov_p

        report("decoding", 15, "Decoding audio to 44.1 kHz studio WAV...")
        mix_wav = decode_to_wav_44k_stereo(audio_src, work / "mix.wav")
        if (gen_options or {}).get("audioEnhance", True):
            report("decoding", 17, "Cleaning & normalizing audio for clearer note detection...")
            mix_wav = enhance_audio_for_charting(mix_wav, work / "mix_clean.wav")

        if meta.album and meta.album != "Suno Originals" and meta.album.lower() != meta.title.lower():
            folder_name = sanitize_filename(f"{meta.album} - {meta.title}")
        else:
            folder_name = sanitize_filename(f"{meta.artist} - {meta.title}")
        song_dir = output_root / folder_name
        stage_dir = output_root / f".staging_{uuid.uuid4().hex[:10]}"
        stage_dir.mkdir(parents=True, exist_ok=True)

        def _promote_staged() -> None:
            import validate_chart as _vc
            val = _vc.validate_package(stage_dir)
            if not val.get("ok"):
                errs = "; ".join(val.get("errors", [])[:4]) or "unknown validation error"
                raise RuntimeError(f"Generated chart failed validation: {errs}")
            backup_old: Optional[Path] = None
            try:
                import takes_store as _ts
                lock_ctx = _ts.song_lock(song_dir)
            except Exception:
                import contextlib
                _ts = None  # type: ignore[assignment]
                lock_ctx = contextlib.nullcontext()
            with lock_ctx:
                if song_dir.exists():
                    if _ts is not None:
                        try:
                            _ts.ensure_original_take(song_dir)
                        except Exception:
                            pass
                    old_takes = song_dir / ".takes"
                    if old_takes.is_dir() and not (stage_dir / ".takes").exists():
                        shutil.copytree(old_takes, stage_dir / ".takes")
                    old_stems = song_dir / ".stems"
                    if old_stems.is_dir() and not (stage_dir / ".stems").exists():
                        shutil.copytree(old_stems, stage_dir / ".stems")
                    old_cover = song_dir / "album.png"
                    if old_cover.is_file() and not (stage_dir / "album.png").exists():
                        shutil.copy2(old_cover, stage_dir / "album.png")
                    backup_old = output_root / f".replace_{uuid.uuid4().hex[:8]}"
                    os.replace(song_dir, backup_old)
                try:
                    os.replace(stage_dir, song_dir)
                except Exception:
                    if backup_old is not None and backup_old.exists() and not song_dir.exists():
                        os.replace(backup_old, song_dir)
                    raise
                if backup_old is not None and backup_old.exists():
                    shutil.rmtree(backup_old, ignore_errors=True)

        try:
            use_autochart = (engine in ("auto", "autochart", "v3")) and autochart_available() and cached_stems_dir is None
            if use_autochart:
                report("packaging", 17, "Encoding persistent studio song.ogg for cache reuse...")
                song_ogg = stage_dir / "song.ogg"
                tmp_ogg = work / "song.ogg"
                encode_ogg(mix_wav, tmp_ogg, quality=6)
                shutil.copy2(tmp_ogg, song_ogg)

                target_mode = str((gen_options or {}).get("target") or "auto").strip().lower()
                chart_input_audio = build_targeted_audio_for_chart(
                    song_ogg, work, target_mode, stage_dir / ".stems", report=report
                )
                report("separating", 18, "Running Fretformer 3 (Melsplit + Diffusion Beats + 4 Difficulties)...")
                ac_res = _run_autochart_v3(chart_input_audio, stage_dir / "notes.chart", meta, report, gen_options=gen_options)
                _rewrite_chart_song_header(stage_dir / "notes.chart", meta, has_guitar_ogg=False)
                info = sf.info(str(mix_wav))
                duration_sec = float(info.frames) / float(info.samplerate)
                parts = ac_res.get("parts") or ["guitar"]
                expert_events = int(ac_res.get("counts", {}).get("ExpertSingle", 0))
                expert_nps = expert_events / max(1.0, duration_sec)
                preview_ms = int(round(min(max(15.0, duration_sec * 0.28), max(15.0, duration_sec - 25.0)) * 1000))
                write_song_ini(stage_dir / "song.ini", meta, duration_sec, preview_ms, expert_nps, parts=parts)
                has_cover = save_square_album_art(cover_src, stage_dir / "album.png") or (song_dir / "album.png").exists()
                _save_chart_meta(stage_dir, {
                    "controls": {k: v for k, v in (gen_options or {}).items() if k != "inpaint"},
                    "used_seed": ac_res.get("usedSeed"),
                    "preset_id": ac_res.get("presetId", (gen_options or {}).get("presetId", "standard")),
                    "parts": parts,
                    "updated_at": time.time(),
                })
                _promote_staged()
                elapsed = round(time.time() - t_start, 2)
                report("done", 100, f"Charted '{meta.title}' with Fretformer 3 in {elapsed}s!")
                return {
                    "ok": True,
                    "engine": "suno2ch_v3_fretformer3",
                    "song_dir": str(song_dir),
                    "folder_name": folder_name,
                    "title": meta.title,
                    "artist": meta.artist,
                    "album": meta.album,
                    "density": (gen_options or {}).get("presetId", "auto"),
                    "bpm": ac_res.get("bpm", 120.0),
                    "duration_sec": round(duration_sec, 2),
                    "device": ac_res.get("device", "auto"),
                    "has_cover": has_cover,
                    "counts": ac_res.get("counts", {}),
                    "parts": parts,
                    "used_seed": ac_res.get("usedSeed"),
                    "elapsed_sec": elapsed,
                }

            report("separating", 22, "Splitting stems & scoring per-section lead (Demucs htdemucs_6s)...")
            stem_info = separate_stems(mix_wav, work, cached_stems_dir=cached_stems_dir)

            report("tempo", 62, "Locking beat grid & ballad-aware tempo map...")
            tempo_map, _, duration_sec = analyze_tempo(mix_wav)
            sections, preview_ms = detect_sections_and_preview(
                mix_wav, Path(stem_info["guitar_wav"]), tempo_map, duration_sec
            )

            report("transcribing", 70, "Transcribing lead notes & classifying real chords (Basic Pitch ONNX)...")
            raw_notes = transcribe_notes(Path(stem_info["transcribe_wav"]), density=density)
            feats = _compute_audio_features(Path(stem_info["transcribe_wav"]), Path(stem_info["guitar_wav"]))
            clusters = _cluster_and_classify_notes(
                raw_notes, stem_info["window_choices"], stem_info["window_sec"], feats
            )

            if clusters:
                all_p = [c["pitch"] for c in clusters]
                p_low = float(np.percentile(all_p, 5))
                p_high = float(np.percentile(all_p, 95))
            else:
                p_low, p_high = 48.0, 76.0

            report("mapping", 82, "Solving 5-fret Viterbi pitch contour & locking motifs...")
            diff_tracks = {}
            for diff in ("ExpertSingle", "HardSingle", "MediumSingle", "EasySingle"):
                diff_tracks[diff] = build_difficulty_track(
                    clusters, tempo_map, diff, density=density, p_low=p_low, p_high=p_high
                )

            report("packaging", 90, "Encoding guitar.ogg + song.ogg and writing notes.chart...")
            write_notes_chart(stage_dir / "notes.chart", meta, tempo_map, sections, diff_tracks)
            expert_nps = len(diff_tracks["ExpertSingle"][0]) / max(1.0, duration_sec)
            write_song_ini(
                stage_dir / "song.ini", meta, duration_sec, preview_ms, expert_nps,
                charter_label="Suno2CH v2",
                loading_phrase="Charted by Suno2CH v2 · 5-fret Guitar Hero",
            )
            encode_ogg(Path(stem_info["guitar_wav"]), stage_dir / "guitar.ogg", quality=5)
            encode_ogg(Path(stem_info["backing_wav"]), stage_dir / "song.ogg", quality=5)
            has_cover = save_square_album_art(cover_src, stage_dir / "album.png") or (song_dir / "album.png").exists()
            _promote_staged()

            elapsed = round(time.time() - t_start, 2)
            report("done", 100, f"Charted '{meta.title}' in {elapsed}s!")

            return {
                "ok": True,
                "engine": "suno2ch_v2",
                "song_dir": str(song_dir),
                "folder_name": folder_name,
                "title": meta.title,
                "artist": meta.artist,
                "album": meta.album,
                "density": density,
                "bpm": tempo_map.bpm_median,
                "duration_sec": round(duration_sec, 2),
                "stem_mode": stem_info["stem_mode"],
                "routing_pct": stem_info["routing_pct"],
                "device": stem_info["device"],
                "has_cover": has_cover,
                "raw_notes": len(raw_notes),
                "clusters": len(clusters),
                "expert_contour_acc": diff_tracks["ExpertSingle"][2]["contour_acc"],
                "expert_locked_bars": diff_tracks["ExpertSingle"][2]["locked_bars"],
                "elapsed_sec": elapsed,
            }
        finally:
            if stage_dir.exists():
                shutil.rmtree(stage_dir, ignore_errors=True)


def main() -> int:
    parser = argparse.ArgumentParser(description="Suno-to-Clone Hero v2 5-Fret Guitar Charting CLI")
    parser.add_argument("source", help="Local audio file path OR Suno song/playlist URL or UUID")
    parser.add_argument("-o", "--output", default=str(Path.home() / "CloneHeroBridge" / "Songs" / "Suno Originals"), help="Output Songs directory")
    parser.add_argument("--title", default=None, help="Override song title")
    parser.add_argument("--artist", default=None, help="Override artist name")
    parser.add_argument("--album", default=None, help="Override album name")
    parser.add_argument("--density", choices=["chill", "balanced", "shred"], default="balanced")
    parser.add_argument("--suno-url", default=None, help="Optional Suno URL for auto Title/Artist/Cover Art")
    parser.add_argument("--cached-stems", default=None, help="Optional directory with pre-split 6-stem wavs")
    args = parser.parse_args()

    def cli_progress(stage: str, pct: int, msg: str) -> None:
        print(f"[{pct:3d}%] ({stage}) {msg}", flush=True)

    out_root = Path(args.output)
    cached_dir = Path(args.cached_stems) if args.cached_stems else None

    if is_suno_playlist_url(args.source):
        urls = fetch_suno_playlist(args.source)
        print(f"Found {len(urls)} songs in Suno playlist.", flush=True)
        results = []
        for idx, u in enumerate(urls, 1):
            print(f"\n=== [{idx}/{len(urls)}] {u} ===", flush=True)
            results.append(chart_song(u, out_root, artist_override=args.artist, album_override=args.album, density=args.density, progress_cb=cli_progress))
        print(json.dumps(results, indent=2))
        return 0

    res = chart_song(
        args.source,
        out_root,
        title_override=args.title,
        artist_override=args.artist,
        album_override=args.album,
        density=args.density,
        suno_url_for_meta=args.suno_url,
        progress_cb=cli_progress,
        cached_stems_dir=cached_dir,
    )
    print(json.dumps(res, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
