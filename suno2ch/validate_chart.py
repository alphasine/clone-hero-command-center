#!/usr/bin/env python3
"""Validator for Clone Hero .chart packages produced by Suno2CH."""

from __future__ import annotations

import configparser
import json
import re
import subprocess
import sys
from collections import defaultdict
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
REQUIRED_SECTIONS = [
    "Song", "SyncTrack", "Events",
    "ExpertSingle", "HardSingle", "MediumSingle", "EasySingle",
]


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


def validate_package(song_dir: Path) -> dict:
    errors: list[str] = []
    warnings: list[str] = []
    stats: dict = {"song_dir": str(song_dir), "difficulties": {}}

    chart_path = song_dir / "notes.chart"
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

    # Validate each difficulty
    for diff in ("ExpertSingle", "HardSingle", "MediumSingle", "EasySingle"):
        lines = sections.get(diff, [])
        max_fret = DIFF_MAX_FRET[diff]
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
                errors.append(f"{diff}: unparseable line: {line}")
                continue
            tick, kind, code, length = int(m.group(1)), m.group(2), int(m.group(3)), int(m.group(4))
            if tick < prev_tick:
                out_of_order += 1
            prev_tick = tick
            if kind == "N":
                if code == 7:
                    open_note_count += 1
                elif code in (5, 6):
                    # HOPO / tap modifier
                    continue
                elif 0 <= code <= 4:
                    if code > max_fret:
                        errors.append(f"{diff} tick {tick}: fret {code} exceeds max {max_fret}")
                    notes_by_tick[tick].append((code, length))
                else:
                    errors.append(f"{diff} tick {tick}: invalid note code {code}")
            elif kind == "S":
                if code == 2:
                    sp_phrases.append((tick, length))

        if open_note_count > 0:
            errors.append(f"{diff}: found {open_note_count} FORBIDDEN open notes (fret 7)!")
        if out_of_order > 0:
            errors.append(f"{diff}: {out_of_order} non-monotonic tick entries")
        if not sp_phrases:
            errors.append(f"{diff}: zero Star Power phrases (S 2)")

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
                    errors.append(f"{diff} tick {tick}: invalid chord shape {frets}")

        if sustain_overlaps > 0:
            errors.append(f"{diff}: {sustain_overlaps} sustain overlaps with next note")

        total_events = len(sorted_ticks)
        total_gems = sum(len({f for f, _ in notes_by_tick[t]}) for t in sorted_ticks)
        chord_pct = round(100.0 * chord_events / total_events, 1) if total_events else 0.0
        stats["difficulties"][diff] = {
            "note_events": total_events,
            "total_gems": total_gems,
            "chords": chord_events,
            "two_note_chords": two_note_chords,
            "three_note_chords": three_note_chords,
            "chord_pct": chord_pct,
            "sustains": sustain_events,
            "star_power_phrases": len(sp_phrases),
            "open_notes": open_note_count,
        }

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
