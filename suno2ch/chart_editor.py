#!/usr/bin/env python3
"""Deterministic section quick-transforms, Tap-to-Guide rhythm stamping, and per-note editor.

Produces valid 5-fret Guitar Hero notes.chart outputs (zero open notes N 7) meant to be
saved non-destructively into .takes/ via takes_store.save_draft_take().
"""

from __future__ import annotations

import re
from collections import defaultdict
from pathlib import Path
from typing import Any, Optional

from chart_inspector import ChartTimeline
from validate_chart import ALLOWED_CHORDS

_PART_SUFFIX = {
    "guitar": "Single",
    "bass": "DoubleBass",
    "drums": "Drums",
}

_DIFF_PREFIX = {
    "easy": "Easy",
    "medium": "Medium",
    "hard": "Hard",
    "expert": "Expert",
}

_DIFF_MAX_FRET = {
    "easy": 2,
    "medium": 3,
    "hard": 4,
    "expert": 4,
}

_NOTE_RE = re.compile(r"^(\d+)\s*=\s*N\s+(\d+)\s+(\d+)$")
_SECTION_RE = re.compile(r"(\[([^\]]+)\]\s*\{)([\s\S]*?)(\})", re.M)


def section_name_for(part: str, difficulty: str) -> str:
    p = (part or "guitar").strip().lower()
    d = (difficulty or "expert").strip().lower()
    return f"{_DIFF_PREFIX.get(d, 'Expert')}{_PART_SUFFIX.get(p, 'Single')}"


def max_fret_for(difficulty: str) -> int:
    return _DIFF_MAX_FRET.get((difficulty or "expert").strip().lower(), 4)


def ms_to_tick(timeline: ChartTimeline, target_ms: float) -> int:
    """Invert ChartTimeline piecewise tempo segments from ms -> tick."""
    rel_ms = max(0.0, float(target_ms) - float(timeline.offset_ms))
    chosen = timeline.segments[0]
    for seg in timeline.segments:
        if seg[2] <= rel_ms:
            chosen = seg
        else:
            break
    tk0, mbpm, cum_ms = chosen
    delta_ms = rel_ms - cum_ms
    delta_ticks = delta_ms * (mbpm * timeline.resolution) / 60_000_000.0
    return max(0, int(round(tk0 + delta_ticks)))


def _parse_track_events(lines: list[str]) -> tuple[dict[int, dict[int, int]], dict[int, set[int]], list[tuple[int, str]]]:
    """Return (notes_by_tick{tick: {fret: len}}, mods_by_tick{tick: {5|6}}, other_events[(tick, line)])."""
    notes: dict[int, dict[int, int]] = defaultdict(dict)
    mods: dict[int, set[int]] = defaultdict(set)
    others: list[tuple[int, str]] = []
    for raw in lines:
        ln = raw.strip()
        if not ln:
            continue
        m = _NOTE_RE.match(ln)
        if m:
            tk = int(m.group(1))
            code = int(m.group(2))
            slen = int(m.group(3))
            if code == 7:
                code = 0  # Zero open notes rule
            if 0 <= code <= 4:
                prev = notes[tk].get(code, -1)
                if slen > prev:
                    notes[tk][code] = slen
            elif code in (5, 6):
                mods[tk].add(code)
            else:
                others.append((tk, ln))
            continue
        mo = re.match(r"^(\d+)\s*=", ln)
        if mo:
            others.append((int(mo.group(1)), ln))
    return dict(notes), dict(mods), others


def _clamp_chord(frets: list[int], max_fret: int) -> list[int]:
    if not frets:
        return []
    uniq = sorted({max(0, min(max_fret, int(f))) for f in frets})
    if len(uniq) == 1:
        return uniq
    t = tuple(uniq)
    if t in ALLOWED_CHORDS:
        return uniq
    # Try dropping inner/extra frets to match an allowed 2- or 3-note shape
    if len(uniq) >= 3:
        cand3 = (uniq[0], uniq[1], uniq[-1])
        if cand3 in ALLOWED_CHORDS:
            return list(cand3)
    cand2 = (uniq[0], uniq[-1])
    if cand2 in ALLOWED_CHORDS:
        return list(cand2)
    return [uniq[0], min(max_fret, uniq[0] + 1)] if max_fret >= 1 else [0]


def _serialize_track_events(
    notes: dict[int, dict[int, int]],
    mods: dict[int, set[int]],
    others: list[tuple[int, str]],
) -> str:
    other_by_tick: dict[int, list[str]] = defaultdict(list)
    for tk, ln in others:
        other_by_tick[tk].append(ln)
    all_ticks = sorted(set(notes.keys()) | set(mods.keys()) | set(other_by_tick.keys()))
    out: list[str] = []
    for tk in all_ticks:
        fmap = notes.get(tk)
        if fmap:
            for f in sorted(fmap.keys()):
                out.append(f"  {tk} = N {f} {max(0, int(fmap[f]))}")
            for mod in sorted(mods.get(tk, set())):
                out.append(f"  {tk} = N {mod} 0")
        for ln in other_by_tick.get(tk, ()):
            out.append(f"  {ln}")
    return "\n".join(out)


def _replace_section_body(chart_text: str, section_name: str, new_body: str) -> str:
    replaced = False

    def _sub(match: re.Match[str]) -> str:
        nonlocal replaced
        if match.group(2) == section_name:
            replaced = True
            return f"{match.group(1)}\n{new_body}\n{match.group(4)}"
        return match.group(0)

    out = _SECTION_RE.sub(_sub, chart_text)
    if not replaced:
        raise ValueError(f"Section [{section_name}] not found in notes.chart")
    return out


def _parse_chart_text(chart_text: str) -> dict[str, list[str]]:
    sections: dict[str, list[str]] = {}
    cur: Optional[str] = None
    in_block = False
    for raw in chart_text.splitlines():
        ln = raw.strip()
        if not ln:
            continue
        if ln.startswith("[") and ln.endswith("]"):
            cur = ln[1:-1].strip()
            sections.setdefault(cur, [])
            in_block = False
        elif ln == "{":
            in_block = True
        elif ln == "}":
            in_block = False
            cur = None
        elif in_block and cur is not None:
            sections[cur].append(ln)
    return sections


def _apply_to_section(
    chart_text: str,
    part: str,
    difficulty: str,
    transform_fn,
) -> str:
    sections = _parse_chart_text(chart_text)
    timeline = ChartTimeline.from_sections(sections)
    sec_name = section_name_for(part, difficulty)
    if sec_name not in sections:
        raise ValueError(f"Section [{sec_name}] not found in notes.chart")
    notes, mods, others = _parse_track_events(sections[sec_name])
    new_notes, new_mods, new_others = transform_fn(notes, mods, others, timeline)
    new_body = _serialize_track_events(new_notes, new_mods, new_others)
    return _replace_section_body(chart_text, sec_name, new_body)


def _diagonal_pattern(count: int, seed_frets: list[int], max_fret: int) -> list[int]:
    """Generate a smooth diagonal rainfall fret sequence of length `count`."""
    if count <= 0:
        return []
    out: list[int] = []
    if seed_frets:
        for i in range(count):
            f = max(0, min(max_fret, seed_frets[i % len(seed_frets)]))
            if out and f == out[-1] and max_fret >= 1:
                step = 1 if (out[-1] < max_fret and (len(out) < 2 or out[-1] >= out[-2])) else -1
                f = max(0, min(max_fret, out[-1] + step))
            out.append(f)
        return out
    cur = 0
    direction = 1
    for _ in range(count):
        out.append(cur)
        nxt = cur + direction
        if nxt > max_fret or nxt < 0:
            direction = -direction
            nxt = cur + direction
        cur = max(0, min(max_fret, nxt))
    return out


def convert_section_to_hopo(
    chart_text: str,
    part: str,
    difficulty: str,
    start_ms: int,
    end_ms: int,
    cascade: bool = True,
) -> str:
    """Keep note 1 strummed and promote subsequent single notes in [start_ms, end_ms] to Forced HOPO."""
    max_fret = max_fret_for(difficulty)

    def _xf(notes, mods, others, timeline: ChartTimeline):
        t0 = ms_to_tick(timeline, start_ms)
        t1 = ms_to_tick(timeline, end_ms)
        in_ticks = sorted(tk for tk in notes.keys() if t0 <= tk <= t1)
        prev_fret: Optional[int] = None
        direction = 1
        for idx, tk in enumerate(in_ticks):
            fmap = notes[tk]
            if len(fmap) != 1:
                prev_fret = None
                continue
            orig_f = next(iter(fmap.keys()))
            slen = fmap[orig_f]
            cur_f = orig_f
            if cascade and prev_fret is not None and cur_f == prev_fret and max_fret >= 1:
                nxt = cur_f + direction
                if nxt > max_fret or nxt < 0:
                    direction = -direction
                    nxt = cur_f + direction
                cur_f = max(0, min(max_fret, nxt))
                notes[tk] = {cur_f: slen}
            if prev_fret is not None and cur_f != prev_fret:
                direction = 1 if cur_f > prev_fret else -1
            if idx == 0:
                # Anchor note 1 as a clean strum
                mset = set(mods.get(tk, set()))
                mset.discard(5)
                if mset:
                    mods[tk] = mset
                else:
                    mods.pop(tk, None)
            elif prev_fret is not None and cur_f != prev_fret:
                mset = set(mods.get(tk, set()))
                mset.discard(6)
                mset.add(5)
                mods[tk] = mset
            prev_fret = cur_f
        return notes, mods, others

    return _apply_to_section(chart_text, part, difficulty, _xf)


def flatten_chords_to_singles(
    chart_text: str,
    part: str,
    difficulty: str,
    start_ms: int,
    end_ms: int,
) -> str:
    """Collapse chords inside [start_ms, end_ms] down to their top melody fret."""
    def _xf(notes, mods, others, timeline: ChartTimeline):
        t0 = ms_to_tick(timeline, start_ms)
        t1 = ms_to_tick(timeline, end_ms)
        for tk in list(notes.keys()):
            if t0 <= tk <= t1 and len(notes[tk]) > 1:
                top_f = max(notes[tk].keys())
                notes[tk] = {top_f: notes[tk][top_f]}
        return notes, mods, others

    return _apply_to_section(chart_text, part, difficulty, _xf)


def nudge_section_timing(
    chart_text: str,
    part: str,
    difficulty: str,
    start_ms: int,
    end_ms: int,
    delta_ms: int,
) -> str:
    """Shift notes inside [start_ms, end_ms] by delta_ms converted to ticks."""
    def _xf(notes, mods, others, timeline: ChartTimeline):
        t0 = ms_to_tick(timeline, start_ms)
        t1 = ms_to_tick(timeline, end_ms)
        moved_notes: dict[int, dict[int, int]] = {}
        moved_mods: dict[int, set[int]] = {}
        for tk, fmap in notes.items():
            if t0 <= tk <= t1:
                src_ms = timeline.tick_to_ms(tk)
                new_tk = ms_to_tick(timeline, max(0.0, src_ms + float(delta_ms)))
                moved_notes[new_tk] = fmap
                if tk in mods:
                    moved_mods[new_tk] = set(mods[tk])
            else:
                moved_notes[tk] = fmap
                if tk in mods:
                    moved_mods[tk] = set(mods[tk])
        return moved_notes, moved_mods, others

    return _apply_to_section(chart_text, part, difficulty, _xf)


def stamp_tap_rhythm(
    chart_text: str,
    part: str,
    difficulty: str,
    start_ms: int,
    end_ms: int,
    tap_timestamps_ms: list[int],
    hopo_mode: bool = True,
    quantize_div: int = 4,
) -> str:
    """Replace note timings in [start_ms, end_ms] with quantized user-recorded taps."""
    max_fret = max_fret_for(difficulty)

    def _xf(notes, mods, others, timeline: ChartTimeline):
        t0 = ms_to_tick(timeline, start_ms)
        t1 = ms_to_tick(timeline, end_ms)
        step = max(12, timeline.resolution // max(1, quantize_div))  # default 1/16 note

        # Gather existing single-note fret contour inside region before replacing
        orig_in_ticks = sorted(tk for tk in notes.keys() if t0 <= tk <= t1)
        seed_frets: list[int] = []
        for tk in orig_in_ticks:
            seed_frets.append(max(notes[tk].keys()))

        # Keep everything outside [t0, t1]
        out_notes = {tk: fmap for tk, fmap in notes.items() if not (t0 <= tk <= t1)}
        out_mods = {tk: set(m) for tk, m in mods.items() if not (t0 <= tk <= t1)}

        # Quantize & dedupe user tap timestamps inside [start_ms, end_ms]
        q_ticks: list[int] = []
        seen: set[int] = set()
        for ms in sorted(int(x) for x in tap_timestamps_ms):
            if ms < start_ms - 120 or ms > end_ms + 120:
                continue
            raw_tk = ms_to_tick(timeline, ms)
            q_tk = max(0, int(round(raw_tk / step)) * step)
            if q_tk not in seen:
                seen.add(q_tk)
                q_ticks.append(q_tk)
        if not q_ticks:
            return notes, mods, others

        frets = _diagonal_pattern(len(q_ticks), seed_frets, max_fret)
        for idx, tk in enumerate(q_ticks):
            out_notes[tk] = {frets[idx]: 0}
            if hopo_mode and idx > 0 and frets[idx] != frets[idx - 1]:
                out_mods[tk] = {5}
        return out_notes, out_mods, others

    return _apply_to_section(chart_text, part, difficulty, _xf)


def edit_note_at_ms(
    chart_text: str,
    part: str,
    difficulty: str,
    note_ms: int,
    action: str,
    fret: Optional[int] = None,
) -> str:
    """Per-note quick edit at the paused playhead: toggle_hopo, toggle_tap, toggle_fret, move_fret, delete, add."""
    max_fret = max_fret_for(difficulty)
    act = (action or "").strip().lower()

    def _xf(notes, mods, others, timeline: ChartTimeline):
        target_tk = ms_to_tick(timeline, note_ms)
        step = max(12, timeline.resolution // 4)
        # Snap to nearest existing note tick within ~95ms if editing an existing note
        nearest_tk: Optional[int] = None
        best_dist = 95.0
        for tk in notes.keys():
            d = abs(timeline.tick_to_ms(tk) - float(note_ms))
            if d < best_dist:
                best_dist = d
                nearest_tk = tk

        if act == "add":
            q_tk = max(0, int(round(target_tk / step)) * step)
            f = max(0, min(max_fret, int(fret if fret is not None else 0)))
            existing = dict(notes.get(q_tk, {}))
            existing[f] = existing.get(f, 0)
            allowed = _clamp_chord(list(existing.keys()), max_fret)
            notes[q_tk] = {af: existing.get(af, 0) for af in allowed}
            return notes, mods, others

        if nearest_tk is None:
            return notes, mods, others

        if act == "delete":
            notes.pop(nearest_tk, None)
            mods.pop(nearest_tk, None)
        elif act == "toggle_hopo":
            mset = set(mods.get(nearest_tk, set()))
            if 5 in mset:
                mset.discard(5)
            else:
                mset.discard(6)
                mset.add(5)
            if mset:
                mods[nearest_tk] = mset
            else:
                mods.pop(nearest_tk, None)
        elif act == "toggle_tap":
            mset = set(mods.get(nearest_tk, set()))
            if 6 in mset:
                mset.discard(6)
            else:
                mset.discard(5)
                mset.add(6)
            if mset:
                mods[nearest_tk] = mset
            else:
                mods.pop(nearest_tk, None)
        elif act == "move_fret" and fret is not None:
            f = max(0, min(max_fret, int(fret)))
            slen = max(notes[nearest_tk].values()) if notes[nearest_tk] else 0
            notes[nearest_tk] = {f: slen}
        elif act == "toggle_fret" and fret is not None:
            f = max(0, min(max_fret, int(fret)))
            fmap = dict(notes[nearest_tk])
            if f in fmap and len(fmap) > 1:
                del fmap[f]
                notes[nearest_tk] = fmap
            elif f not in fmap:
                fmap[f] = max(fmap.values()) if fmap else 0
                allowed = _clamp_chord(list(fmap.keys()), max_fret)
                notes[nearest_tk] = {af: fmap.get(af, 0) for af in allowed}
        return notes, mods, others

    return _apply_to_section(chart_text, part, difficulty, _xf)


def apply_chart_edit(
    src_chart_path: Path,
    dst_chart_path: Path,
    payload: dict[str, Any],
) -> tuple[Path, str]:
    """Run an edit-section action from JSON payload and write the edited chart to dst_chart_path."""
    text = src_chart_path.read_text(encoding="utf-8-sig", errors="replace")
    action = str(payload.get("action") or "").strip().lower()
    part = str(payload.get("part") or "guitar").strip().lower()
    diff = str(payload.get("difficulty") or "expert").strip().lower()
    start_ms = int(payload.get("start_ms", 0))
    end_ms = int(payload.get("end_ms", start_ms + 4000))

    if action == "hopo_run":
        edited = convert_section_to_hopo(text, part, diff, start_ms, end_ms, cascade=bool(payload.get("cascade", True)))
        label = "Edit: HOPO Run"
    elif action == "flatten_chords":
        edited = flatten_chords_to_singles(text, part, diff, start_ms, end_ms)
        label = "Edit: Singles Only"
    elif action == "nudge_ms":
        delta = int(payload.get("delta_ms", 0))
        edited = nudge_section_timing(text, part, diff, start_ms, end_ms, delta)
        label = f"Edit: Nudge {delta:+d}ms"
    elif action == "stamp_taps":
        taps = payload.get("tap_timestamps_ms") or []
        if not isinstance(taps, list) or not taps:
            raise ValueError("No tap timestamps recorded")
        edited = stamp_tap_rhythm(
            text, part, diff, start_ms, end_ms,
            [int(x) for x in taps],
            hopo_mode=bool(payload.get("hopo_mode", True)),
        )
        label = f"Tap Rhythm ({len(taps)} taps)"
    elif action == "edit_note":
        note_ms = int(payload.get("note_ms", start_ms))
        note_action = str(payload.get("note_action") or "").strip().lower()
        fret = payload.get("fret")
        edited = edit_note_at_ms(
            text, part, diff, note_ms, note_action,
            fret=int(fret) if fret is not None else None,
        )
        label = f"Note Edit: {note_action}"
    else:
        raise ValueError(f"Unsupported edit action: {action}")

    dst_chart_path.parent.mkdir(parents=True, exist_ok=True)
    dst_chart_path.write_text(edited, encoding="utf-8")
    return dst_chart_path, label
