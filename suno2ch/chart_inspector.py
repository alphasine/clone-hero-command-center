#!/usr/bin/env python3
"""Parse Clone Hero notes.chart files into timeline-indexed JSON for preview & inpainting."""

from __future__ import annotations

import re
from collections import defaultdict
from pathlib import Path
from typing import Any

from validate_chart import parse_chart

DIFF_SUFFIX_MAP = (
    ("easy", "Easy"),
    ("medium", "Medium"),
    ("hard", "Hard"),
    ("expert", "Expert"),
)

# Note event bit flags for guitar/bass: [ms, dur_ms, fret_mask, flags]
FLAG_HOPO = 1
FLAG_TAP = 2
FLAG_STAR_POWER = 4

# Additional drum cymbal flags for Pro Drums: [ms, 0, lane_mask, flags]
FLAG_CYMBAL_YELLOW = 8
FLAG_CYMBAL_BLUE = 16
FLAG_CYMBAL_GREEN = 32
DRUM_DOUBLE_KICK_BIT = 32  # bit 5 in lane_mask


class ChartTimeline:
    """Piecewise tempo + time-signature timeline converting ticks <-> ms with Offset."""

    def __init__(
        self,
        resolution: int,
        offset_ms: int,
        tempos: list[tuple[int, int]],
        time_sigs: list[tuple[int, int, int]],
    ) -> None:
        self.resolution = max(1, int(resolution))
        self.offset_ms = int(offset_ms)

        sorted_tempos = sorted((int(t), int(b)) for t, b in tempos if int(b) > 0)
        if not sorted_tempos or sorted_tempos[0][0] > 0:
            sorted_tempos.insert(0, (0, 120000))
        self.segments: list[tuple[int, int, float]] = []
        cum_ms = 0.0
        for i, (tk, mbpm) in enumerate(sorted_tempos):
            if i > 0:
                prev_tk, prev_mbpm = sorted_tempos[i - 1]
                cum_ms += (tk - prev_tk) * 60_000_000.0 / (prev_mbpm * self.resolution)
            self.segments.append((tk, mbpm, cum_ms))

        sorted_ts = sorted((int(t), max(1, int(n)), max(1, int(d))) for t, n, d in time_sigs)
        if not sorted_ts or sorted_ts[0][0] > 0:
            sorted_ts.insert(0, (0, 4, 4))
        self.time_sigs = sorted_ts

    @classmethod
    def from_sections(cls, sections: dict[str, list[str]]) -> "ChartTimeline":
        resolution = 192
        offset_ms = 0
        for line in sections.get("Song", []):
            m_res = re.match(r'^Resolution\s*=\s*"?(\d+)"?$', line, re.I)
            if m_res and int(m_res.group(1)) > 0:
                resolution = int(m_res.group(1))
            m_off = re.match(r'^Offset\s*=\s*"?(-?[\d.]+)"?$', line, re.I)
            if m_off:
                try:
                    offset_ms = int(round(float(m_off.group(1)) * 1000.0))
                except ValueError:
                    pass

        tempos: list[tuple[int, int]] = []
        time_sigs: list[tuple[int, int, int]] = []
        for line in sections.get("SyncTrack", []):
            mb = re.match(r"^(\d+)\s*=\s*B\s+(\d+)$", line)
            if mb:
                tempos.append((int(mb.group(1)), int(mb.group(2))))
                continue
            mts = re.match(r"^(\d+)\s*=\s*TS\s+(\d+)(?:\s+(\d+))?$", line)
            if mts:
                num = int(mts.group(2))
                denom_exp = int(mts.group(3)) if mts.group(3) is not None else 2
                time_sigs.append((int(mts.group(1)), num, 1 << denom_exp))

        return cls(resolution, offset_ms, tempos, time_sigs)

    @property
    def bpm_median(self) -> float:
        vals = sorted(mbpm / 1000.0 for _, mbpm, _ in self.segments)
        return round(vals[len(vals) // 2], 2) if vals else 120.0

    def tempos_json(self) -> list[dict[str, Any]]:
        return [
            {
                "tick": tk,
                "ms": int(round(self.offset_ms + seg_ms)),
                "bpm": round(mbpm / 1000.0, 2),
            }
            for tk, mbpm, seg_ms in self.segments
        ]

    def tick_to_ms(self, tick: float) -> int:
        tk_val = float(tick)
        seg_tk, seg_mbpm, seg_ms = self.segments[0]
        for cand in self.segments[1:]:
            if cand[0] > tk_val:
                break
            seg_tk, seg_mbpm, seg_ms = cand
        ms = self.offset_ms + seg_ms + (tk_val - seg_tk) * 60_000_000.0 / (seg_mbpm * self.resolution)
        return int(round(ms))

    def ms_to_tick(self, ms: float) -> int:
        rel_ms = float(ms) - self.offset_ms
        if rel_ms <= 0.0:
            return 0
        seg_tk, seg_mbpm, seg_ms = self.segments[0]
        for cand in self.segments[1:]:
            if cand[2] > rel_ms:
                break
            seg_tk, seg_mbpm, seg_ms = cand
        tick = seg_tk + (rel_ms - seg_ms) * (seg_mbpm * self.resolution) / 60_000_000.0
        return max(0, int(round(tick)))

    def build_bars(self, max_tick: int) -> list[dict[str, Any]]:
        bars: list[dict[str, Any]] = []
        ts_idx = 0
        cur_tick = 0
        bar_num = 1
        target_end = max(0, int(max_tick))
        while True:
            while ts_idx + 1 < len(self.time_sigs) and self.time_sigs[ts_idx + 1][0] <= cur_tick:
                ts_idx += 1
            _, num, denom = self.time_sigs[ts_idx]
            bar_ticks = max(1, int(round(self.resolution * num * (4.0 / denom))))
            end_tick = cur_tick + bar_ticks
            bars.append({
                "bar": bar_num,
                "tick": cur_tick,
                "ms": self.tick_to_ms(cur_tick),
                "end_tick": end_tick,
                "end_ms": self.tick_to_ms(end_tick),
                "beats": num,
            })
            bar_num += 1
            cur_tick = end_tick
            if cur_tick > target_end or bar_num > 4000:
                break
        return bars

    def bar_for_tick(self, bars: list[dict[str, Any]], tick: int) -> int:
        if not bars:
            return 1
        lo, hi = 0, len(bars) - 1
        best = 0
        while lo <= hi:
            mid = (lo + hi) // 2
            if bars[mid]["tick"] <= tick:
                best = mid
                lo = mid + 1
            else:
                hi = mid - 1
        return int(bars[best]["bar"])

    def snap_ms_range_to_bars(
        self,
        start_ms: int,
        end_ms: int,
        bars: list[dict[str, Any]],
    ) -> tuple[int, int]:
        if end_ms <= start_ms:
            end_ms = start_ms + 2000
        start_tick = self.ms_to_tick(start_ms)
        end_tick = self.ms_to_tick(end_ms)
        if not bars:
            bar_len = self.resolution * 4
            s = (start_tick // bar_len) * bar_len
            e = max(s + bar_len, ((end_tick + bar_len - 1) // bar_len) * bar_len)
            return int(s), int(e)
        s_bar = bars[0]
        e_bar = bars[-1]
        for b in bars:
            if b["tick"] <= start_tick:
                s_bar = b
            else:
                break
        for b in bars:
            if b["end_tick"] >= end_tick:
                e_bar = b
                break
        out_start = int(s_bar["tick"])
        out_end = int(e_bar["end_tick"])
        if out_end <= out_start:
            out_end = int(s_bar["end_tick"])
        return out_start, out_end


def _clean_section_name(raw_name: str) -> str:
    cleaned = raw_name.strip().strip('"').strip()
    if cleaned.startswith("[") and cleaned.endswith("]"):
        cleaned = cleaned[1:-1].strip()
    if cleaned.lower().startswith("section "):
        cleaned = cleaned[8:].strip()
    cleaned = cleaned.replace("_", " ")
    return re.sub(r"\s+", " ", cleaned).strip() or "Section"


def _parse_events(
    event_lines: list[str],
    timeline: ChartTimeline,
    bars: list[dict[str, Any]],
    duration_ms: int,
    last_chart_ms: int,
) -> tuple[list[dict[str, Any]], list[dict[str, Any]]]:
    raw_sections: list[tuple[int, str]] = []
    lyric_events: list[tuple[int, str]] = []
    phrase_starts: list[int] = []
    phrase_ends: list[int] = []

    for line in event_lines:
        m = re.match(r'^(\d+)\s*=\s*E\s+"?(.*?)"?$', line)
        if not m:
            continue
        tick = int(m.group(1))
        text = m.group(2).strip()
        low = text.lower()
        if low.startswith("section "):
            raw_sections.append((tick, _clean_section_name(text)))
        elif low.startswith("[section ") and low.endswith("]"):
            raw_sections.append((tick, _clean_section_name(text)))
        elif low == "phrase_start":
            phrase_starts.append(tick)
        elif low == "phrase_end":
            phrase_ends.append(tick)
        elif low.startswith("lyric "):
            word = text[6:].strip()
            if word and word != "+":
                lyric_events.append((tick, word))

    total_end_ms = max(int(duration_ms), int(last_chart_ms))
    raw_sections.sort(key=lambda x: x[0])
    sections: list[dict[str, Any]] = []
    for i, (tk, name) in enumerate(raw_sections):
        start_ms = timeline.tick_to_ms(tk)
        if i + 1 < len(raw_sections):
            end_tick = raw_sections[i + 1][0]
            end_ms = timeline.tick_to_ms(end_tick)
        else:
            end_ms = max(total_end_ms, start_ms + 1000)
            end_tick = timeline.ms_to_tick(end_ms)
        sections.append({
            "name": name,
            "tick": tk,
            "ms": start_ms,
            "end_tick": end_tick,
            "end_ms": end_ms,
            "start_bar": timeline.bar_for_tick(bars, tk),
            "end_bar": max(timeline.bar_for_tick(bars, tk), timeline.bar_for_tick(bars, max(tk, end_tick - 1))),
        })

    lyric_phrases: list[dict[str, Any]] = []
    if lyric_events:
        lyric_events.sort(key=lambda x: x[0])
        phrase_starts.sort()
        phrase_ends.sort()
        if phrase_starts:
            p_ranges: list[tuple[int, int]] = []
            for i, ps in enumerate(phrase_starts):
                pe_cands = [pe for pe in phrase_ends if pe > ps]
                next_ps = phrase_starts[i + 1] if i + 1 < len(phrase_starts) else None
                if pe_cands and (next_ps is None or pe_cands[0] <= next_ps):
                    pe = pe_cands[0]
                elif next_ps is not None:
                    pe = next_ps
                else:
                    pe = max(ps + timeline.resolution, lyric_events[-1][0] + timeline.resolution)
                p_ranges.append((ps, pe))
            for ps, pe in p_ranges:
                words = [
                    {"ms": timeline.tick_to_ms(tk), "text": w.rstrip("#").strip()}
                    for tk, w in lyric_events
                    if ps <= tk <= pe
                ]
                words = [w for w in words if w["text"]]
                if words:
                    lyric_phrases.append({
                        "ms": timeline.tick_to_ms(ps),
                        "end_ms": timeline.tick_to_ms(pe),
                        "words": words,
                    })
        else:
            # 2000ms gap fallback when no phrase_start/phrase_end markers exist
            cur_words: list[dict[str, Any]] = []
            for tk, w in lyric_events:
                clean_w = w.rstrip("#").strip()
                if not clean_w:
                    continue
                ms = timeline.tick_to_ms(tk)
                if cur_words and ms - cur_words[-1]["ms"] > 2000:
                    lyric_phrases.append({
                        "ms": cur_words[0]["ms"],
                        "end_ms": cur_words[-1]["ms"] + 600,
                        "words": cur_words,
                    })
                    cur_words = []
                cur_words.append({"ms": ms, "text": clean_w})
            if cur_words:
                lyric_phrases.append({
                    "ms": cur_words[0]["ms"],
                    "end_ms": cur_words[-1]["ms"] + 600,
                    "words": cur_words,
                })

    return sections, lyric_phrases


def _parse_fret_track(lines: list[str], timeline: ChartTimeline) -> tuple[dict[str, Any], int]:
    frets_by_tick: dict[int, dict[int, int]] = defaultdict(dict)
    n5_ticks: set[int] = set()
    n6_ticks: set[int] = set()
    sp_ranges: list[tuple[int, int]] = []
    solos: list[dict[str, Any]] = []
    open_solo_tick: int | None = None
    max_tick = 0

    for line in lines:
        me = re.match(r'^(\d+)\s*=\s*E\s+"?(\S+?)"?$', line)
        if me:
            tk = int(me.group(1))
            ev = me.group(2).lower()
            if ev == "solo":
                open_solo_tick = tk
            elif ev in ("soloend", "solo_end") and open_solo_tick is not None:
                solos.append({
                    "tick": open_solo_tick,
                    "end_tick": tk,
                    "ms": timeline.tick_to_ms(open_solo_tick),
                    "end_ms": timeline.tick_to_ms(tk),
                })
                open_solo_tick = None
            max_tick = max(max_tick, tk)
            continue

        m = re.match(r"^(\d+)\s*=\s*([NS])\s+(\d+)\s+(\d+)$", line)
        if not m:
            continue
        tk, kind, code, length = int(m.group(1)), m.group(2), int(m.group(3)), int(m.group(4))
        max_tick = max(max_tick, tk + length)
        if kind == "N":
            if code == 5:
                n5_ticks.add(tk)
            elif code == 6:
                n6_ticks.add(tk)
            else:
                fret = 0 if code == 7 else code
                if 0 <= fret <= 4:
                    prev = frets_by_tick[tk].get(fret, -1)
                    if length > prev:
                        frets_by_tick[tk][fret] = length
        elif kind == "S" and code == 2 and length > 0:
            sp_ranges.append((tk, tk + length))

    sp_ranges.sort()
    sp_idx = 0
    hopo_cutoff = (65 * timeline.resolution) // 192
    sorted_ticks = sorted(frets_by_tick.keys())

    notes: list[list[int]] = []
    prev_tick: int | None = None
    prev_mask = 0

    for tk in sorted_ticks:
        fmap = frets_by_tick[tk]
        fret_mask = 0
        max_len = 0
        for f, slen in fmap.items():
            fret_mask |= (1 << f)
            if slen > max_len:
                max_len = slen
        is_single = (fret_mask & (fret_mask - 1)) == 0
        is_natural_hopo = (
            prev_tick is not None
            and is_single
            and (tk - prev_tick) <= hopo_cutoff + 1
            and fret_mask != prev_mask
        )
        is_hopo = (not is_natural_hopo) if (tk in n5_ticks) else is_natural_hopo
        is_tap = tk in n6_ticks
        if is_tap:
            is_hopo = False

        while sp_idx < len(sp_ranges) and sp_ranges[sp_idx][1] <= tk:
            sp_idx += 1
        in_sp = sp_idx < len(sp_ranges) and sp_ranges[sp_idx][0] <= tk < sp_ranges[sp_idx][1]

        flags = (FLAG_HOPO if is_hopo else 0) | (FLAG_TAP if is_tap else 0) | (FLAG_STAR_POWER if in_sp else 0)
        start_ms = timeline.tick_to_ms(tk)
        dur_ms = max(0, timeline.tick_to_ms(tk + max_len) - start_ms) if max_len > 0 else 0
        notes.append([start_ms, dur_ms, fret_mask, flags])
        prev_tick = tk
        prev_mask = fret_mask

    sp_json = [
        {"tick": s, "end_tick": e, "ms": timeline.tick_to_ms(s), "end_ms": timeline.tick_to_ms(e)}
        for s, e in sp_ranges
    ]
    return {"notes": notes, "star_power": sp_json, "solos": solos}, max_tick


def _parse_drum_track(lines: list[str], timeline: ChartTimeline) -> tuple[dict[str, Any], int]:
    lanes_by_tick: dict[int, int] = defaultdict(int)
    cymbals_by_tick: dict[int, int] = defaultdict(int)
    sp_ranges: list[tuple[int, int]] = []
    solos: list[dict[str, Any]] = []
    open_solo_tick: int | None = None
    max_tick = 0

    for line in lines:
        me = re.match(r'^(\d+)\s*=\s*E\s+"?(\S+?)"?$', line)
        if me:
            tk = int(me.group(1))
            ev = me.group(2).lower()
            if ev == "solo":
                open_solo_tick = tk
            elif ev in ("soloend", "solo_end") and open_solo_tick is not None:
                solos.append({
                    "tick": open_solo_tick,
                    "end_tick": tk,
                    "ms": timeline.tick_to_ms(open_solo_tick),
                    "end_ms": timeline.tick_to_ms(tk),
                })
                open_solo_tick = None
            max_tick = max(max_tick, tk)
            continue

        m = re.match(r"^(\d+)\s*=\s*([NS])\s+(\d+)\s+(\d+)$", line)
        if not m:
            continue
        tk, kind, code, length = int(m.group(1)), m.group(2), int(m.group(3)), int(m.group(4))
        max_tick = max(max_tick, tk + length)
        if kind == "N":
            if 0 <= code <= 4:
                lanes_by_tick[tk] |= (1 << code)
            elif code == 32:
                lanes_by_tick[tk] |= (1 | DRUM_DOUBLE_KICK_BIT)
            elif code == 66:
                cymbals_by_tick[tk] |= FLAG_CYMBAL_YELLOW
            elif code == 67:
                cymbals_by_tick[tk] |= FLAG_CYMBAL_BLUE
            elif code == 68:
                cymbals_by_tick[tk] |= FLAG_CYMBAL_GREEN
        elif kind == "S" and code == 2 and length > 0:
            sp_ranges.append((tk, tk + length))

    sp_ranges.sort()
    sp_idx = 0
    notes: list[list[int]] = []
    for tk in sorted(lanes_by_tick.keys()):
        mask = lanes_by_tick[tk]
        if mask == 0:
            continue
        while sp_idx < len(sp_ranges) and sp_ranges[sp_idx][1] <= tk:
            sp_idx += 1
        in_sp = sp_idx < len(sp_ranges) and sp_ranges[sp_idx][0] <= tk < sp_ranges[sp_idx][1]
        flags = cymbals_by_tick.get(tk, 0) | (FLAG_STAR_POWER if in_sp else 0)
        notes.append([timeline.tick_to_ms(tk), 0, mask, flags])

    sp_json = [
        {"tick": s, "end_tick": e, "ms": timeline.tick_to_ms(s), "end_ms": timeline.tick_to_ms(e)}
        for s, e in sp_ranges
    ]
    return {"notes": notes, "star_power": sp_json, "solos": solos}, max_tick


def _compute_density_bins(
    notes: list[list[int]],
    duration_ms: int,
    num_bins: int = 80,
) -> tuple[list[float], float]:
    """Compute normalized [0..1] note-density sparkline bins across the song duration."""
    if num_bins <= 0:
        return [], 0.0
    total_ms = max(1000, int(duration_ms))
    if not notes:
        return [0.0] * num_bins, 0.0
    counts = [0] * num_bins
    for n in notes:
        ms = n[0]
        idx = int((max(0, ms) * num_bins) / total_ms)
        if idx >= num_bins:
            idx = num_bins - 1
        counts[idx] += 1
    bucket_sec = max(0.05, (total_ms / num_bins) / 1000.0)
    nps_vals = [c / bucket_sec for c in counts]
    max_nps = max(1.0, max(nps_vals))
    bins = [round(v / max_nps, 3) for v in nps_vals]
    return bins, round(max_nps, 2)


def parse_chart_for_preview(chart_path: Path, duration_ms: int = 0) -> dict[str, Any]:
    """Parse notes.chart into a compact preview JSON dict in milliseconds."""
    sections_raw = parse_chart(chart_path)
    timeline = ChartTimeline.from_sections(sections_raw)

    parts: dict[str, dict[str, Any]] = {}
    available_parts: list[str] = []
    max_tick = timeline.ms_to_tick(duration_ms) if duration_ms > 0 else 0

    for part_name, suffix, parser_fn in (
        ("guitar", "Single", _parse_fret_track),
        ("bass", "DoubleBass", _parse_fret_track),
        ("drums", "Drums", _parse_drum_track),
    ):
        part_data: dict[str, Any] = {}
        has_any = False
        for diff_key, diff_prefix in DIFF_SUFFIX_MAP:
            sec_name = f"{diff_prefix}{suffix}"
            if sec_name not in sections_raw:
                continue
            parsed, sec_max = parser_fn(sections_raw[sec_name], timeline)
            max_tick = max(max_tick, sec_max)
            part_data[diff_key] = parsed
            if parsed["notes"]:
                has_any = True
        if has_any or part_name == "guitar":
            parts[part_name] = part_data
            available_parts.append(part_name)

    bars = timeline.build_bars(max_tick)
    last_chart_ms = timeline.tick_to_ms(max_tick)
    total_duration_ms = max(int(duration_ms), int(last_chart_ms))

    # Populate 80-bin density sparklines on every parsed track
    for part_data in parts.values():
        for track in part_data.values():
            bins, max_bin_nps = _compute_density_bins(track["notes"], total_duration_ms, 80)
            track["density_bins"] = bins
            track["max_bin_nps"] = max_bin_nps

    sections_json, lyric_phrases = _parse_events(
        sections_raw.get("Events", []),
        timeline,
        bars,
        duration_ms,
        last_chart_ms,
    )

    return {
        "ok": True,
        "resolution": timeline.resolution,
        "offset_ms": timeline.offset_ms,
        "bpm_median": timeline.bpm_median,
        "duration_ms": total_duration_ms,
        "tempos": timeline.tempos_json(),
        "bars": bars,
        "sections": sections_json,
        "lyric_phrases": lyric_phrases,
        "available_parts": available_parts,
        "parts": parts,
    }
