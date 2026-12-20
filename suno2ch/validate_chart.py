#!/usr/bin/env python3
"""Validator for Clone Hero .chart packages produced by Suno2CH."""

from __future__ import annotations

import configparser
import json
import re
import subprocess
import sys
from collections import defaultdict, deque
from pathlib import Path

ALLOWED_2_CHORDS = {
    (0, 1), (1, 2), (2, 3), (3, 4),
    (0, 2), (1, 3), (2, 4),
    (0, 3), (1, 4),
}
ALLOWED_3_CHORDS = {
    (0, 2, 4),
    (0, 1, 2), (1, 2, 3), (2, 3, 4),
    (0, 2, 3), (1, 3, 4),
}
ALLOWED_CHORDS = ALLOWED_2_CHORDS | ALLOWED_3_CHORDS

DIFF_MAX_FRET = {
    "EasySingle": 2,
    "MediumSingle": 3,
    "HardSingle": 4,
    "ExpertSingle": 4,
}
BASS_DIFF_MAX_FRET = {
    "EasyDoubleBass": 2,
    "MediumDoubleBass": 3,
    "HardDoubleBass": 4,
    "ExpertDoubleBass": 4,
}
DRUM_DIFF_SECTIONS = ("ExpertDrums", "HardDrums", "MediumDrums", "EasyDrums")
REQUIRED_SECTIONS = [
    "Song", "SyncTrack", "Events",
    "ExpertSingle", "HardSingle", "MediumSingle", "EasySingle",
]


def _build_tick_to_sec(sections: dict[str, list[str]]):
    resolution = 192
    offset_sec = 0.0
    for line in sections.get("Song", []):
        m_res = re.match(r'^Resolution\s*=\s*"?(\d+)"?$', line, re.I)
        if m_res and int(m_res.group(1)) > 0:
            resolution = int(m_res.group(1))
        m_off = re.match(r'^Offset\s*=\s*"?(-?[\d.]+)"?$', line, re.I)
        if m_off:
            try:
                offset_sec = float(m_off.group(1))
            except ValueError:
                pass
    tempos: list[tuple[int, int]] = []
    for line in sections.get("SyncTrack", []):
        m = re.match(r"^(\d+)\s*=\s*B\s+(\d+)$", line)
        if m and int(m.group(2)) > 0:
            tempos.append((int(m.group(1)), int(m.group(2))))
    tempos.sort(key=lambda t: t[0])
    if not tempos or tempos[0][0] > 0:
        tempos.insert(0, (0, 120000))
    segs: list[tuple[int, int, float]] = []
    cum = 0.0
    for i, (tk, mbpm) in enumerate(tempos):
        if i > 0:
            prev_tk, prev_mbpm = tempos[i - 1]
            cum += (tk - prev_tk) * 60000.0 / (prev_mbpm * resolution)
        segs.append((tk, mbpm, cum))

    def tick_to_sec(tick: int) -> float:
        seg_tk, seg_mbpm, seg_sec = segs[0]
        for cand in segs[1:]:
            if cand[0] > tick:
                break
            seg_tk, seg_mbpm, seg_sec = cand
        return offset_sec + seg_sec + (tick - seg_tk) * 60000.0 / (seg_mbpm * resolution)

    return tick_to_sec


def _compute_nps_metrics(sorted_ticks: list[int], tick_to_sec) -> tuple[float, float]:
    if len(sorted_ticks) < 2:
        return (1.0 if len(sorted_ticks) == 1 else 0.0, float(len(sorted_ticks)))
    times = [tick_to_sec(t) for t in sorted_ticks]
    span = max(1.0, times[-1] - times[0])
    avg_nps = round(len(times) / span, 2)
    win: deque[float] = deque()
    peak = 0
    for ts in times:
        win.append(ts)
        while win and ts - win[0] > 1.0:
            win.popleft()
        if len(win) > peak:
            peak = len(win)
    return avg_nps, float(peak)


def ffprobe_duration_sec(path: Path) -> float | None:
    try:
        out = subprocess.check_output(
            [
                "ffprobe", "-v", "error",
                "-show_entries", "format=duration",
                "-of", "default=noprint_wrappers=1:nokey=1",
                str(path),
            ],
            stderr=subprocess.DEVNULL,
            text=True,
        ).strip()
        return float(out) if out else None
    except Exception:
        return None


def parse_chart(chart_path: Path) -> dict[str, list[str]]:
    sections: dict[str, list[str]] = {}
    current: str | None = None
    in_brace = False
    for raw in chart_path.read_text(encoding="utf-8-sig").splitlines():
        line = raw.strip()
        if not line:
            continue
        if line.startswith("[") and line.endswith("]"):
            current = line[1:-1]
            sections.setdefault(current, [])
            in_brace = False
        elif line == "{":
            in_brace = True
        elif line == "}":
            in_brace = False
            current = None
        elif current is not None and in_brace:
            sections[current].append(line)
    return sections


def validate_package(song_dir: Path, chart_path_override: Path | None = None) -> dict:
    errors: list[str] = []
    warnings: list[str] = []
    stats: dict = {"song_dir": str(song_dir), "difficulties": {}}

    chart_path = chart_path_override if chart_path_override is not None else (song_dir / "notes.chart")
    ini_path = song_dir / "song.ini"
    guitar_ogg = song_dir / "guitar.ogg"
    song_ogg = song_dir / "song.ogg"
    album_png = song_dir / "album.png"

    for p in (chart_path, ini_path, song_ogg):
        if not p.exists() or p.stat().st_size == 0:
            errors.append(f"Missing or empty required file: {p.name}")

    if not album_png.exists():
        warnings.append("No album.png cover art present")

    if errors:
        return {"ok": False, "errors": errors, "warnings": warnings, "stats": stats}

    # Check song.ini
    cfg = configparser.ConfigParser(interpolation=None)
    try:
        cfg.read(ini_path, encoding="utf-8")
        if "song" not in cfg:
            errors.append("song.ini missing [song] section")
        else:
            s = cfg["song"]
            for k in ("name", "artist", "charter", "song_length"):
                if not s.get(k):
                    errors.append(f"song.ini missing key: {k}")
            stats["song_ini"] = dict(s)
    except Exception as e:
        errors.append(f"song.ini parse error: {e}")

    # Check audio durations
    has_gtr = guitar_ogg.exists() and guitar_ogg.stat().st_size > 0
    g_dur = ffprobe_duration_sec(guitar_ogg) if has_gtr else None
    s_dur = ffprobe_duration_sec(song_ogg)
    stats["audio"] = {
        "guitar_ogg_sec": round(g_dur, 2) if g_dur else None,
        "song_ogg_sec": round(s_dur, 2) if s_dur else None,
        "stem_delta_sec": round(abs(g_dur - s_dur), 3) if (has_gtr and g_dur is not None and s_dur is not None) else 0.0,
        "guitar_ogg_mb": round(guitar_ogg.stat().st_size / (1024 * 1024), 2) if has_gtr else None,
        "song_ogg_mb": round(song_ogg.stat().st_size / (1024 * 1024), 2),
    }
    if s_dur is None:
        errors.append("Could not probe audio duration for song.ogg")
    elif has_gtr and g_dur is None:
        errors.append("Could not probe audio duration for guitar.ogg")
    elif has_gtr and abs(g_dur - s_dur) > 0.5:
        errors.append(f"Stem duration mismatch: guitar.ogg={g_dur:.2f}s vs song.ogg={s_dur:.2f}s")

    # Parse notes.chart
    sections = parse_chart(chart_path)
    for sec in REQUIRED_SECTIONS:
        if sec not in sections:
            errors.append(f"notes.chart missing [{sec}]")

    tick_to_sec = _build_tick_to_sec(sections)

    # Parse SyncTrack BPM
    bpms = []
    for line in sections.get("SyncTrack", []):
        m = re.match(r"^(\d+)\s*=\s*B\s+(\d+)$", line)
        if m:
            bpms.append(int(m.group(2)) / 1000.0)
    if not bpms:
        errors.append("SyncTrack has no BPM events")
    else:
        stats["bpm_median"] = round(sorted(bpms)[len(bpms) // 2], 2)
        stats["bpm_min"] = round(min(bpms), 2)
        stats["bpm_max"] = round(max(bpms), 2)
        stats["tempo_markers"] = len(bpms)

    stats["section_markers"] = len(sections.get("Events", []))

    def _validate_fret_section(diff_name: str, max_fret: int, strict_sp: bool = True) -> dict:
        lines = sections.get(diff_name, [])
        prev_tick = -1
        notes_by_tick: dict[int, list[tuple[int, int]]] = defaultdict(list)
        sp_phrases: list[tuple[int, int]] = []
        open_note_count = 0
        out_of_order = 0

        for line in lines:
            if re.match(r"^\d+\s*=\s*E\s+\S", line):
                continue
            m = re.match(r"^(\d+)\s*=\s*([NS])\s+(\d+)\s+(\d+)$", line)
            if not m:
                errors.append(f"{diff_name}: unparseable line: {line}")
                continue
            tick, kind, code, length = int(m.group(1)), m.group(2), int(m.group(3)), int(m.group(4))
            if tick < prev_tick:
                out_of_order += 1
            prev_tick = tick
            if kind == "N":
                if code == 7:
                    open_note_count += 1
                elif code in (5, 6):
                    continue
                elif 0 <= code <= 4:
                    if code > max_fret:
                        errors.append(f"{diff_name} tick {tick}: fret {code} exceeds max {max_fret}")
                    notes_by_tick[tick].append((code, length))
                else:
                    errors.append(f"{diff_name} tick {tick}: invalid note code {code}")
            elif kind == "S" and code == 2:
                sp_phrases.append((tick, length))

        if open_note_count > 0:
            errors.append(f"{diff_name}: found {open_note_count} FORBIDDEN open notes (fret 7)!")
        if out_of_order > 0:
            errors.append(f"{diff_name}: {out_of_order} non-monotonic tick entries")
        if strict_sp and not sp_phrases:
            errors.append(f"{diff_name}: zero Star Power phrases (S 2)")

        sorted_ticks = sorted(notes_by_tick.keys())
        chord_events = 0
        two_note_chords = 0
        three_note_chords = 0
        sustain_events = 0
        invalid_chords = 0
        sustain_overlaps = 0

        for i, tick in enumerate(sorted_ticks):
            evts = notes_by_tick[tick]
            frets = tuple(sorted({f for f, _ in evts}))
            max_len = max(l for _, l in evts)
            if max_len > 0:
                sustain_events += 1
                if i + 1 < len(sorted_ticks) and tick + max_len >= sorted_ticks[i + 1]:
                    sustain_overlaps += 1
            if len(frets) >= 2:
                chord_events += 1
                if len(frets) == 2:
                    two_note_chords += 1
                elif len(frets) == 3:
                    three_note_chords += 1
                if frets not in ALLOWED_CHORDS:
                    invalid_chords += 1
                    errors.append(f"{diff_name} tick {tick}: invalid chord shape {frets}")

        if sustain_overlaps > 0:
            errors.append(f"{diff_name}: {sustain_overlaps} sustain overlaps with next note")

        total_events = len(sorted_ticks)
        total_gems = sum(len({f for f, _ in notes_by_tick[t]}) for t in sorted_ticks)
        chord_pct = round(100.0 * chord_events / total_events, 1) if total_events else 0.0
        avg_nps, peak_nps = _compute_nps_metrics(sorted_ticks, tick_to_sec)
        return {
            "note_events": total_events,
            "total_gems": total_gems,
            "chords": chord_events,
            "two_note_chords": two_note_chords,
            "three_note_chords": three_note_chords,
            "chord_pct": chord_pct,
            "invalid_chords": invalid_chords,
            "sustains": sustain_events,
            "star_power_phrases": len(sp_phrases),
            "open_notes": open_note_count,
            "avg_nps": avg_nps,
            "peak_nps": peak_nps,
        }

    # Validate each guitar difficulty
    for diff in ("ExpertSingle", "HardSingle", "MediumSingle", "EasySingle"):
        stats["difficulties"][diff] = _validate_fret_section(diff, DIFF_MAX_FRET[diff], strict_sp=True)

    # Validate optional multi-instrument parts when present
    available_parts = ["guitar"]
    extra_parts: dict = {}

    bass_stats = {}
    for diff in ("ExpertDoubleBass", "HardDoubleBass", "MediumDoubleBass", "EasyDoubleBass"):
        if diff in sections and any("= N " in l for l in sections[diff]):
            bass_stats[diff] = _validate_fret_section(diff, BASS_DIFF_MAX_FRET[diff], strict_sp=False)
    if bass_stats:
        extra_parts["bass"] = bass_stats
        available_parts.append("bass")

    drum_stats = {}
    for diff in DRUM_DIFF_SECTIONS:
        if diff not in sections:
            continue
        hit_ticks: set[int] = set()
        cymbal_count = 0
        sp_count = 0
        for line in sections[diff]:
            m = re.match(r"^(\d+)\s*=\s*([NS])\s+(\d+)\s+(\d+)$", line)
            if not m:
                continue
            tick, kind, code = int(m.group(1)), m.group(2), int(m.group(3))
            if kind == "N":
                if code in (0, 1, 2, 3, 4, 32):
                    hit_ticks.add(tick)
                elif code in (66, 67, 68):
                    cymbal_count += 1
            elif kind == "S" and code == 2:
                sp_count += 1
        if hit_ticks:
            sorted_drum_ticks = sorted(hit_ticks)
            avg_nps, peak_nps = _compute_nps_metrics(sorted_drum_ticks, tick_to_sec)
            drum_stats[diff] = {
                "note_events": len(sorted_drum_ticks),
                "cymbals": cymbal_count,
                "star_power_phrases": sp_count,
                "avg_nps": avg_nps,
                "peak_nps": peak_nps,
            }
    if drum_stats:
        extra_parts["drums"] = drum_stats
        available_parts.append("drums")

    lyric_count = 0
    phrase_count = 0
    for line in sections.get("Events", []):
        m = re.match(r'^\d+\s*=\s*E\s+"?(.*?)"?$', line)
        if not m:
            continue
        low = m.group(1).strip().lower()
        if low.startswith("lyric "):
            lyric_count += 1
        elif low == "phrase_start":
            phrase_count += 1
    if lyric_count > 0:
        extra_parts["vocals"] = {"lyric_events": lyric_count, "phrases": phrase_count}
        available_parts.append("vocals")

    stats["extra_parts"] = extra_parts
    stats["available_parts"] = available_parts

    return {
        "ok": len(errors) == 0,
        "errors": errors,
        "warnings": warnings,
        "stats": stats,
    }


def main() -> int:
    if len(sys.argv) < 2:
        print("Usage: validate_chart.py <song_dir>", file=sys.stderr)
        return 2
    result = validate_package(Path(sys.argv[1]))
    print(json.dumps(result, indent=2))
    return 0 if result["ok"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
