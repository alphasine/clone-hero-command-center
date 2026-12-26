#!/usr/bin/env python3
"""Ergonomic 5-fret Viterbi optimizer, Play-Recording analyzer, and Player Profile learner.

Turns Tap Play session telemetry + Basic Pitch ONNX MIR features into non-destructive
improved draft charts that match how the player actually hears and plays the song:
  1. Global timing offset alignment from median early/late ms.
  2. Hotspot detection (missed bursts, partial/awkward chords, on-beat wrong-lane taps).
  3. 5-fret ergonomic Viterbi re-fretting obeying:
       - 0 open notes (N 7 never emitted)
       - Allowed 2/3-note GH chords only
       - .chart N 5 force-toggle semantics (never invert natural HOPOs at dt <= 65 ticks)
  4. Persistent Player Comfort Profile learned from runs and A/B Take picks.
"""

from __future__ import annotations

import json
import math
import statistics
import time
from collections import defaultdict
from pathlib import Path
from typing import Any, Optional

import chart_editor
import mir_analyzer
from chart_inspector import ChartTimeline
from validate_chart import ALLOWED_2_CHORDS, ALLOWED_3_CHORDS, ALLOWED_CHORDS

PROFILE_FILENAME = ".player_profile.json"
_PROFILE_VERSION = 1


def _default_profile() -> dict[str, Any]:
    return {
        "version": _PROFILE_VERSION,
        "runs_count": 0,
        "global_timing_bias_ms": 0.0,
        "chord_miss_rate": 0.0,
        "chord_partial_rate": 0.0,
        "max_comfortable_nps": 6.0,
        "jump_miss_rates": {"0": 0.0, "1": 0.0, "2": 0.0, "3": 0.0, "4": 0.0},
        "take_picks_count": 0,
        "preferred_chord_ratio": 0.12,
        "preferred_hopo_ratio": 0.25,
        "updated_at": 0.0,
    }


def _profile_path(songs_dir: Path) -> Path:
    return Path(songs_dir) / PROFILE_FILENAME


def load_player_profile(songs_dir: Path) -> dict[str, Any]:
    p = _profile_path(songs_dir)
    base = _default_profile()
    if p.is_file():
        try:
            raw = json.loads(p.read_text(encoding="utf-8"))
            if isinstance(raw, dict):
                for k in base:
                    if k in raw:
                        base[k] = raw[k]
                if not isinstance(base.get("jump_miss_rates"), dict):
                    base["jump_miss_rates"] = _default_profile()["jump_miss_rates"]
                else:
                    for step in ("0", "1", "2", "3", "4"):
                        base["jump_miss_rates"].setdefault(step, 0.0)
        except Exception:
            pass
    return base


def save_player_profile(songs_dir: Path, profile: dict[str, Any]) -> dict[str, Any]:
    profile = dict(profile)
    profile["version"] = _PROFILE_VERSION
    profile["updated_at"] = round(time.time(), 2)
    p = _profile_path(songs_dir)
    p.parent.mkdir(parents=True, exist_ok=True)
    tmp = p.with_suffix(".json.tmp")
    tmp.write_text(json.dumps(profile, indent=2), encoding="utf-8")
    tmp.replace(p)
    return profile


def reset_player_profile(songs_dir: Path) -> dict[str, Any]:
    return save_player_profile(songs_dir, _default_profile())


def _ema(old: float, new: float, alpha: float = 0.25) -> float:
    return round((1.0 - alpha) * float(old) + alpha * float(new), 4)


def update_profile_from_play(songs_dir: Path, analysis: dict[str, Any]) -> dict[str, Any]:
    prof = load_player_profile(songs_dir)
    runs = int(prof.get("runs_count", 0))
    alpha = 0.5 if runs == 0 else 0.25

    med_dt = float(analysis.get("median_signed_dt_ms", 0.0))
    if abs(med_dt) <= 120.0:
        prof["global_timing_bias_ms"] = _ema(prof["global_timing_bias_ms"], med_dt, alpha)

    if analysis.get("total_chords", 0) >= 2:
        prof["chord_miss_rate"] = _ema(prof["chord_miss_rate"], float(analysis.get("chord_miss_rate", 0.0)), alpha)
        prof["chord_partial_rate"] = _ema(prof["chord_partial_rate"], float(analysis.get("chord_partial_rate", 0.0)), alpha)

    comf_nps = analysis.get("comfortable_nps")
    if comf_nps is not None and float(comf_nps) > 0:
        prof["max_comfortable_nps"] = _ema(prof["max_comfortable_nps"], float(comf_nps), alpha)

    jmr = dict(prof.get("jump_miss_rates") or {})
    run_jmr = analysis.get("jump_miss_rates") or {}
    run_jtot = analysis.get("jump_totals") or {}
    for step in ("0", "1", "2", "3", "4"):
        if int(run_jtot.get(step, 0)) >= 2:
            jmr[step] = _ema(float(jmr.get(step, 0.0)), float(run_jmr.get(step, 0.0)), alpha)
    prof["jump_miss_rates"] = jmr
    prof["runs_count"] = runs + 1
    return save_player_profile(songs_dir, prof)


def record_take_preference(
    songs_dir: Path,
    winner_summary: dict[str, Any],
    loser_summaries: Optional[list[dict[str, Any]]] = None,
) -> dict[str, Any]:
    """Update preferred chord & HOPO ratios whenever the user promotes a Draft Take."""
    prof = load_player_profile(songs_dir)
    n_notes = max(1, int(winner_summary.get("note_count") or 0))
    if n_notes <= 1:
        return prof
    chord_ratio = min(0.6, max(0.0, float(winner_summary.get("chords") or 0) / n_notes))
    hopo_ratio = min(0.8, max(0.0, float(winner_summary.get("hopos") or 0) / n_notes))
    picks = int(prof.get("take_picks_count", 0))
    alpha = 0.4 if picks == 0 else 0.2
    prof["preferred_chord_ratio"] = _ema(prof["preferred_chord_ratio"], chord_ratio, alpha)
    prof["preferred_hopo_ratio"] = _ema(prof["preferred_hopo_ratio"], hopo_ratio, alpha)
    prof["take_picks_count"] = picks + 1
    return save_player_profile(songs_dir, prof)


def recommended_studio_controls(profile: dict[str, Any]) -> dict[str, Any]:
    """Translate learned comfort stats into actionable Studio knob recommendations."""
    chord_slip = max(float(profile.get("chord_miss_rate", 0.0)), float(profile.get("chord_partial_rate", 0.0)))
    jmr = profile.get("jump_miss_rates") or {}
    wide_jump_miss = max(float(jmr.get("3", 0.0)), float(jmr.get("4", 0.0)))
    pref_chords = float(profile.get("preferred_chord_ratio", 0.12))
    pref_hopos = float(profile.get("preferred_hopo_ratio", 0.25))
    bias_ms = float(profile.get("global_timing_bias_ms", 0.0))
    comf_nps = float(profile.get("max_comfortable_nps", 6.0))

    if chord_slip >= 0.30 or pref_chords < 0.05:
        chords = 1
    elif pref_chords >= 0.22 and chord_slip < 0.12:
        chords = 4
    else:
        chords = 2

    if pref_hopos >= 0.35:
        hopos = 5
    elif pref_hopos >= 0.22:
        hopos = 3
    else:
        hopos = 2

    movement = 1 if wide_jump_miss >= 0.30 else (2 if wide_jump_miss >= 0.18 else 3)

    if chord_slip >= 0.30 and pref_hopos >= 0.30:
        recipe_id = "hopo_solo"
    elif pref_chords >= 0.22 and chord_slip < 0.15:
        recipe_id = "rhythm"
    elif pref_hopos >= 0.28:
        recipe_id = "hybrid_flow"
    else:
        recipe_id = "classic"

    if abs(bias_ms) < 8:
        timing_hint = "On beat"
    elif bias_ms > 0:
        timing_hint = f"{int(round(abs(bias_ms)))}ms early"
    else:
        timing_hint = f"{int(round(abs(bias_ms)))}ms late"

    return {
        "recipe_id": recipe_id,
        "preset": "tight",
        "chords": chords,
        "hopos": hopos,
        "movement": movement,
        "nps": round(max(2.0, min(9.0, round(comf_nps * 2) / 2)), 1) if profile.get("runs_count", 0) >= 2 else None,
        "timing_hint": timing_hint,
    }


def _extract_ordered_notes(
    sections: dict[str, list[str]],
    timeline: ChartTimeline,
    part: str,
    difficulty: str,
) -> list[dict[str, Any]]:
    sec_name = chart_editor.section_name_for(part, difficulty)
    notes_map, mods_map, _ = chart_editor._parse_track_events(sections.get(sec_name, []))
    out: list[dict[str, Any]] = []
    for tk in sorted(notes_map.keys()):
        fmap = notes_map[tk]
        if not fmap:
            continue
        frets = sorted(fmap.keys())
        out.append({
            "tick": tk,
            "ms": int(round(timeline.tick_to_ms(tk))),
            "frets": frets,
            "sustain_len": max(fmap.values()),
            "mods": set(mods_map.get(tk, set())),
        })
    return out


def analyze_play_session(
    chart_text: str,
    part: str,
    difficulty: str,
    payload: dict[str, Any],
) -> dict[str, Any]:
    """Analyze Tap Play telemetry against the chart to detect timing drift and missed hotspots."""
    sections = chart_editor._parse_chart_text(chart_text)
    timeline = ChartTimeline.from_sections(sections)
    ordered = _extract_ordered_notes(sections, timeline, part, difficulty)
    n_notes = len(ordered)

    raw_taps = payload.get("taps") or []
    missed_set = {int(i) for i in (payload.get("missed_note_indices") or []) if 0 <= int(i) < n_notes}
    partial_set = {int(i) for i in (payload.get("partial_chord_note_indices") or []) if 0 <= int(i) < n_notes}

    hit_dts: list[float] = []
    hit_by_note: dict[int, list[dict[str, Any]]] = defaultdict(list)
    overtaps: list[dict[str, Any]] = []
    for t in raw_taps:
        if not isinstance(t, dict):
            continue
        kind = str(t.get("kind") or "").upper()
        n_idx = int(t.get("note_index", -1))
        signed_dt = float(t.get("signed_dt_ms", 0))
        lane = int(t.get("lane", -1))
        ms = int(t.get("ms", 0))
        if kind in ("PERFECT", "GREAT", "GOOD"):
            hit_dts.append(signed_dt)
            if 0 <= n_idx < n_notes:
                hit_by_note[n_idx].append({"ms": ms, "lane": lane, "signed_dt_ms": signed_dt, "kind": kind})
        elif kind == "CHORD_PARTIAL" and 0 <= n_idx < n_notes:
            partial_set.add(n_idx)
        elif kind == "OVERTAP":
            overtaps.append({"ms": ms, "lane": lane})

    median_dt = float(statistics.median(hit_dts)) if hit_dts else 0.0
    if len(hit_dts) >= 4:
        qs = statistics.quantiles(hit_dts, n=4)
        iqr_dt = float(qs[2] - qs[0])
    else:
        iqr_dt = 0.0

    # Match on-beat overtaps near missed notes -> wrong-lane player intent hints
    wrong_lane_hints: dict[int, int] = {}
    for idx in missed_set:
        n_ms = ordered[idx]["ms"]
        best_ot = None
        best_d = 96
        for ot in overtaps:
            d = abs(ot["ms"] - n_ms)
            if d < best_d and 0 <= ot["lane"] <= 4:
                best_d = d
                best_ot = ot["lane"]
        if best_ot is not None:
            wrong_lane_hints[idx] = best_ot

    # Per-chord & per-jump miss rates
    total_chords = 0
    missed_chords = 0
    partial_chords = 0
    jump_totals = {str(s): 0 for s in range(5)}
    jump_misses = {str(s): 0 for s in range(5)}
    hit_window_nps: list[float] = []

    for i, item in enumerate(ordered):
        if len(item["frets"]) >= 2:
            total_chords += 1
            if i in missed_set:
                missed_chords += 1
            if i in partial_set:
                partial_chords += 1
        if i > 0 and len(item["frets"]) == 1 and len(ordered[i - 1]["frets"]) == 1:
            step = min(4, abs(item["frets"][0] - ordered[i - 1]["frets"][0]))
            key = str(step)
            jump_totals[key] += 1
            if i in missed_set:
                jump_misses[key] += 1

    jump_miss_rates = {
        s: round(jump_misses[s] / jump_totals[s], 3) if jump_totals[s] > 0 else 0.0
        for s in ("0", "1", "2", "3", "4")
    }

    # Group into 4-bar windows to detect localized hotspots
    ticks_per_bar = timeline.resolution * 4
    win_ticks = ticks_per_bar * 4
    windows: dict[int, dict[str, Any]] = {}
    for i, item in enumerate(ordered):
        w_id = item["tick"] // win_ticks
        w = windows.setdefault(w_id, {
            "w_id": w_id,
            "bar_start": w_id * 4 + 1,
            "bar_end": (w_id + 1) * 4,
            "start_ms": int(round(timeline.tick_to_ms(w_id * win_ticks))),
            "end_ms": int(round(timeline.tick_to_ms((w_id + 1) * win_ticks))),
            "note_count": 0,
            "miss_count": 0,
            "partial_chord_count": 0,
            "overtap_count": 0,
            "dts": [],
        })
        w["note_count"] += 1
        if i in missed_set:
            w["miss_count"] += 1
        if i in partial_set:
            w["partial_chord_count"] += 1
        for h in hit_by_note.get(i, ()):
            w["dts"].append(h["signed_dt_ms"])

    for ot in overtaps:
        tk = chart_editor.ms_to_tick(timeline, ot["ms"])
        w_id = tk // win_ticks
        if w_id in windows:
            windows[w_id]["overtap_count"] += 1

    hotspots: list[dict[str, Any]] = []
    for w_id in sorted(windows.keys()):
        w = windows[w_id]
        dur_s = max(0.5, (w["end_ms"] - w["start_ms"]) / 1000.0)
        avg_nps = round(w["note_count"] / dur_s, 2)
        errs = w["miss_count"] + w["partial_chord_count"]
        err_rate = errs / max(1, w["note_count"])
        if err_rate < 0.15 and w["note_count"] >= 4:
            hit_window_nps.append(avg_nps)
        w_med_dt = float(statistics.median(w["dts"])) if w["dts"] else 0.0
        reasons: list[str] = []
        if errs >= 2 or (w["note_count"] >= 4 and err_rate >= 0.22):
            if w["partial_chord_count"] >= 1:
                reasons.append("awkward_chords")
            if w["miss_count"] >= 2:
                reasons.append("missed_notes")
        if len(w["dts"]) >= 3 and abs(w_med_dt) >= 22.0:
            reasons.append("timing_drift")
        if reasons:
            hotspots.append({
                "bar_start": w["bar_start"],
                "bar_end": w["bar_end"],
                "start_ms": w["start_ms"],
                "end_ms": w["end_ms"],
                "note_count": w["note_count"],
                "miss_count": w["miss_count"],
                "partial_chord_count": w["partial_chord_count"],
                "overtap_count": w["overtap_count"],
                "median_dt_ms": round(w_med_dt, 1),
                "avg_nps": avg_nps,
                "reasons": reasons,
            })

    # Merge adjacent hotspot windows
    merged_hotspots: list[dict[str, Any]] = []
    for hs in hotspots:
        if merged_hotspots and hs["bar_start"] <= merged_hotspots[-1]["bar_end"] + 1:
            prev = merged_hotspots[-1]
            prev["bar_end"] = max(prev["bar_end"], hs["bar_end"])
            prev["end_ms"] = max(prev["end_ms"], hs["end_ms"])
            prev["note_count"] += hs["note_count"]
            prev["miss_count"] += hs["miss_count"]
            prev["partial_chord_count"] += hs["partial_chord_count"]
            prev["overtap_count"] += hs["overtap_count"]
            prev["reasons"] = sorted(set(prev["reasons"]) | set(hs["reasons"]))
        else:
            merged_hotspots.append(hs)

    return {
        "total_notes": n_notes,
        "total_misses": len(missed_set),
        "total_partials": len(partial_set),
        "total_overtaps": len(overtaps),
        "total_chords": total_chords,
        "chord_miss_rate": round(missed_chords / total_chords, 3) if total_chords > 0 else 0.0,
        "chord_partial_rate": round(partial_chords / total_chords, 3) if total_chords > 0 else 0.0,
        "median_signed_dt_ms": round(median_dt, 1),
        "iqr_dt_ms": round(iqr_dt, 1),
        "comfortable_nps": round(max(hit_window_nps), 2) if hit_window_nps else None,
        "jump_totals": jump_totals,
        "jump_miss_rates": jump_miss_rates,
        "missed_note_indices": sorted(missed_set),
        "partial_chord_note_indices": sorted(partial_set),
        "wrong_lane_hints": {str(k): int(v) for k, v in wrong_lane_hints.items()},
        "hotspots": merged_hotspots,
    }


def _query_mir_at_ms(
    mir_data: Optional[dict[str, Any]],
    target_ms: int,
    tol_ms: int = 80,
) -> tuple[Optional[int], int]:
    """Return (top_midi, polyphony_count) nearest target_ms from mir_data."""
    if not mir_data:
        return None, 1
    frames = mir_data.get("frame_pitch_ms") or []
    if not frames:
        return None, 1
    best = None
    best_d = tol_ms + 1
    # Binary search on sorted ms
    lo, hi = 0, len(frames) - 1
    while lo <= hi:
        mid = (lo + hi) // 2
        if frames[mid][0] < target_ms:
            lo = mid + 1
        else:
            hi = mid - 1
    for idx in (lo - 1, lo):
        if 0 <= idx < len(frames):
            d = abs(frames[idx][0] - target_ms)
            if d < best_d:
                best_d = d
                best = frames[idx]
    if best is None:
        return None, 1
    return int(best[1]), int(best[2])


def _candidate_states(max_fret: int, allow_3_chords: bool = True) -> list[tuple[int, ...]]:
    states: list[tuple[int, ...]] = [(f,) for f in range(max_fret + 1)]
    for c in sorted(ALLOWED_2_CHORDS):
        if c[-1] <= max_fret:
            states.append(c)
    if allow_3_chords and max_fret >= 2:
        for c in sorted(ALLOWED_3_CHORDS):
            if c[-1] <= max_fret:
                states.append(c)
    return states


def _state_center(state: tuple[int, ...]) -> float:
    return sum(state) / len(state)


def viterbi_solve_frets(
    events: list[dict[str, Any]],
    max_fret: int,
    resolution: int,
    profile: Optional[dict[str, Any]] = None,
    prefer_hopo: bool = False,
) -> list[tuple[int, ...]]:
    """Find the globally smoothest, pitch-faithful 5-fret sequence via Viterbi DP."""
    if not events:
        return []
    prof = profile or _default_profile()
    chord_slip = max(float(prof.get("chord_miss_rate", 0.0)), float(prof.get("chord_partial_rate", 0.0)))
    jmr = prof.get("jump_miss_rates") or {}
    allow_3 = max_fret >= 4 and chord_slip < 0.25
    states = _candidate_states(max_fret, allow_3_chords=allow_3)
    n_states = len(states)
    n_ev = len(events)

    # Normalize pitch range inside this phrase for smooth fret mapping
    pitches = [ev["pitch_midi"] for ev in events if ev.get("pitch_midi") is not None]
    if pitches:
        p_min = min(pitches)
        p_max = max(pitches)
        p_span = max(1.0, float(p_max - p_min))
    else:
        p_min = 0
        p_span = 1.0

    def emission_cost(ev: dict[str, Any], st: tuple[int, ...]) -> float:
        cost = 0.0
        center = _state_center(st)
        orig = tuple(sorted(ev.get("orig_frets") or ()))
        poly = int(ev.get("polyphony") or 1)
        missed = bool(ev.get("was_missed"))
        partial = bool(ev.get("was_partial_chord"))
        player_lane = ev.get("player_lane")

        # Match relative pitch contour if MIR pitch is known
        pm = ev.get("pitch_midi")
        if pm is not None and len(pitches) >= 2:
            target_f = ((pm - p_min) / p_span) * float(max_fret)
            cost += 1.35 * abs(center - target_f)

        # Strongly honor player's on-beat wrong-lane tap during a missed note
        if player_lane is not None:
            if st == (int(player_lane),):
                cost -= 4.5
            else:
                cost += 1.5 * abs(center - float(player_lane))

        # Mildly anchor to original note when player hit it cleanly
        if not missed and not partial and orig:
            if st == orig:
                cost -= 2.2
            else:
                cost += 0.45 * abs(center - _state_center(orig))

        # Chord ergonomics vs polyphony & player chord slip rate
        if len(st) == 3:
            if partial or poly < 3 or chord_slip >= 0.20:
                cost += 8.0
            else:
                cost += 1.5
        elif len(st) == 2:
            if partial:
                cost += 6.5
            elif missed and poly < 2:
                cost += 4.5
            elif poly >= 2 and chord_slip < 0.28:
                cost -= 1.0
            elif poly == 1 and len(orig) == 1:
                cost += 2.6
            # Penalize wide 2-note stretches like (0,3) or (1,4) if player struggles with chords
            if st[-1] - st[0] >= 3:
                cost += 2.0 + 3.0 * chord_slip
        else:
            if partial:
                cost -= 2.0  # Simplify slipped chord to crisp single note
            elif len(orig) >= 2 and poly >= 2 and not missed and chord_slip < 0.15:
                cost += 1.4
        return cost

    def transition_cost(prev_ev: dict[str, Any], cur_ev: dict[str, Any], s_prev: tuple[int, ...], s_cur: tuple[int, ...]) -> float:
        dt = max(1, int(cur_ev["tick"]) - int(prev_ev["tick"]))
        c_prev = _state_center(s_prev)
        c_cur = _state_center(s_cur)
        step = abs(c_cur - c_prev)
        step_bucket = str(min(4, int(round(step))))
        jump_pen_mult = 1.0 + 3.0 * float(jmr.get(step_bucket, 0.0))
        fast_mult = 1.8 if dt <= (resolution // 2) else (1.25 if dt <= resolution else 1.0)

        cost = 0.0
        if step >= 3.0:
            cost += (3.8 * (step - 1.5)) * jump_pen_mult * fast_mult
        elif step >= 2.0:
            cost += 1.3 * jump_pen_mult * fast_mult
        elif step == 0.0:
            if prefer_hopo and dt <= (resolution // 2):
                cost += 2.4
            elif prev_ev.get("pitch_midi") is not None and cur_ev.get("pitch_midi") is not None:
                if abs(cur_ev["pitch_midi"] - prev_ev["pitch_midi"]) >= 2:
                    cost += 2.0
        else:
            cost += 0.25  # smooth adjacent step

        # Reward matching melodic pitch direction
        p0 = prev_ev.get("pitch_midi")
        p1 = cur_ev.get("pitch_midi")
        if p0 is not None and p1 is not None:
            dp = p1 - p0
            df = c_cur - c_prev
            if dp > 1:
                cost += -1.0 if df > 0 else (1.8 if df < 0 else 0.7)
            elif dp < -1:
                cost += -1.0 if df < 0 else (1.8 if df > 0 else 0.7)

        # Penalize rapid chord-to-chord shape flips
        if len(s_prev) >= 2 and len(s_cur) >= 2 and s_prev != s_cur and dt <= (resolution // 2):
            cost += 2.0
        return cost

    dp = [[0.0] * n_states for _ in range(n_ev)]
    back = [[0] * n_states for _ in range(n_ev)]

    for s in range(n_states):
        dp[0][s] = emission_cost(events[0], states[s])

    for i in range(1, n_ev):
        prev_ev = events[i - 1]
        cur_ev = events[i]
        for s_cur in range(n_states):
            em = emission_cost(cur_ev, states[s_cur])
            best_val = math.inf
            best_p = 0
            st_c = states[s_cur]
            for s_prev in range(n_states):
                val = dp[i - 1][s_prev] + transition_cost(prev_ev, cur_ev, states[s_prev], st_c)
                if val < best_val:
                    best_val = val
                    best_p = s_prev
            dp[i][s_cur] = best_val + em
            back[i][s_cur] = best_p

    # Backtrack best path
    last_s = min(range(n_states), key=lambda s: dp[n_ev - 1][s])
    path = [0] * n_ev
    path[n_ev - 1] = last_s
    for i in range(n_ev - 2, -1, -1):
        path[i] = back[i + 1][path[i + 1]]
    return [states[s] for s in path]


def _apply_viterbi_to_events(
    notes: dict[int, dict[int, int]],
    mods: dict[int, set[int]],
    timeline: ChartTimeline,
    target_indices: list[int],
    ordered: list[dict[str, Any]],
    max_fret: int,
    mir_data: Optional[dict[str, Any]],
    profile: Optional[dict[str, Any]],
    analysis: Optional[dict[str, Any]] = None,
    prefer_hopo: bool = False,
) -> None:
    if not target_indices:
        return
    missed_set = set((analysis or {}).get("missed_note_indices") or [])
    partial_set = set((analysis or {}).get("partial_chord_note_indices") or [])
    wrong_hints = (analysis or {}).get("wrong_lane_hints") or {}

    ev_list: list[dict[str, Any]] = []
    for idx in target_indices:
        item = ordered[idx]
        midi, poly = _query_mir_at_ms(mir_data, item["ms"])
        wlane = wrong_hints.get(str(idx))
        ev_list.append({
            "idx": idx,
            "tick": item["tick"],
            "ms": item["ms"],
            "orig_frets": item["frets"],
            "sustain_len": item["sustain_len"],
            "pitch_midi": midi,
            "polyphony": poly,
            "was_missed": idx in missed_set,
            "was_partial_chord": idx in partial_set,
            "player_lane": int(wlane) if wlane is not None else None,
        })

    solved = viterbi_solve_frets(ev_list, max_fret=max_fret, resolution=timeline.resolution, profile=profile, prefer_hopo=prefer_hopo)
    hopo_cutoff = (65 * timeline.resolution) // 192
    pref_hopo = prefer_hopo or (float((profile or {}).get("preferred_hopo_ratio", 0.25)) >= 0.30)

    run_len = 0
    prev_single_fret: Optional[int] = None
    prev_single_tick: Optional[int] = None

    for ev, new_frets in zip(ev_list, solved):
        tk = ev["tick"]
        slen = ev["sustain_len"]
        notes[tk] = {f: slen for f in new_frets}
        mset = set(mods.get(tk, set()))
        # Clear stale N 5 toggle on single notes; obey exact .chart toggle semantics
        if len(new_frets) == 1:
            cur_f = new_frets[0]
            if prev_single_fret is not None and prev_single_tick is not None:
                dt = tk - prev_single_tick
                step = abs(cur_f - prev_single_fret)
                if dt <= (timeline.resolution * 2 // 3):
                    run_len += 1
                else:
                    run_len = 1
                if cur_f != prev_single_fret and dt <= hopo_cutoff:
                    # Already a natural HOPO: strip N 5 toggle so Clone Hero doesn't invert it to strum
                    mset.discard(5)
                elif pref_hopo and run_len >= 3 and cur_f != prev_single_fret and step <= 2 and hopo_cutoff < dt <= (timeline.resolution * 2 // 3):
                    mset.discard(6)
                    mset.add(5)
                else:
                    mset.discard(5)
            else:
                run_len = 1
                mset.discard(5)
            prev_single_fret = cur_f
            prev_single_tick = tk
        else:
            mset.discard(5)
            run_len = 0
            prev_single_fret = None
            prev_single_tick = None

        if mset:
            mods[tk] = mset
        else:
            mods.pop(tk, None)


def viterbi_smooth_section(
    chart_text: str,
    part: str,
    difficulty: str,
    start_ms: int,
    end_ms: int,
    mir_data: Optional[dict[str, Any]] = None,
    profile: Optional[dict[str, Any]] = None,
    prefer_hopo: bool = False,
) -> str:
    """Smooth [start_ms, end_ms] into natural, pitch-faithful 5-fret phrasing via Viterbi DP."""
    max_fret = chart_editor.max_fret_for(difficulty)

    def _xf(notes, mods, others, timeline: ChartTimeline):
        t0 = chart_editor.ms_to_tick(timeline, start_ms)
        t1 = chart_editor.ms_to_tick(timeline, end_ms)
        ordered: list[dict[str, Any]] = []
        target_indices: list[int] = []
        for tk in sorted(notes.keys()):
            fmap = notes[tk]
            if not fmap:
                continue
            item = {
                "tick": tk,
                "ms": int(round(timeline.tick_to_ms(tk))),
                "frets": sorted(fmap.keys()),
                "sustain_len": max(fmap.values()),
            }
            if t0 <= tk <= t1:
                target_indices.append(len(ordered))
            ordered.append(item)
        _apply_viterbi_to_events(
            notes, mods, timeline, target_indices, ordered,
            max_fret=max_fret, mir_data=mir_data, profile=profile, prefer_hopo=prefer_hopo,
        )
        return notes, mods, others

    return chart_editor._apply_to_section(chart_text, part, difficulty, _xf)


def score_candidate_chart(
    chart_text: str,
    part: str,
    difficulty: str,
    start_ms: int,
    end_ms: int,
    mir_data: Optional[dict[str, Any]] = None,
    analysis: Optional[dict[str, Any]] = None,
    profile: Optional[dict[str, Any]] = None,
) -> dict[str, Any]:
    """Score a candidate chart slice on 0..100 for Best-of-N reranking."""
    sections = chart_editor._parse_chart_text(chart_text)
    timeline = ChartTimeline.from_sections(sections)
    ordered = _extract_ordered_notes(sections, timeline, part, difficulty)
    slice_notes = [n for n in ordered if start_ms <= n["ms"] <= end_ms]
    if not slice_notes:
        return {"total": 0.0, "onset": 0.0, "contour": 0.0, "ergonomics": 0.0, "preference": 0.0}

    prof = profile or _default_profile()
    onsets = (mir_data or {}).get("onsets_ms") or []
    onset_hits = 0
    if onsets:
        for n in slice_notes:
            if any(abs(o - n["ms"]) <= 60 for o in onsets):
                onset_hits += 1
        onset_score = 100.0 * (onset_hits / len(slice_notes))
    else:
        onset_score = 65.0

    # Pitch contour agreement
    pairs = 0
    matches = 0
    for i in range(1, len(slice_notes)):
        p0, _ = _query_mir_at_ms(mir_data, slice_notes[i - 1]["ms"])
        p1, _ = _query_mir_at_ms(mir_data, slice_notes[i]["ms"])
        if p0 is not None and p1 is not None and abs(p1 - p0) >= 2:
            pairs += 1
            f0 = sum(slice_notes[i - 1]["frets"]) / len(slice_notes[i - 1]["frets"])
            f1 = sum(slice_notes[i]["frets"]) / len(slice_notes[i]["frets"])
            if (p1 > p0 and f1 >= f0) or (p1 < p0 and f1 <= f0):
                matches += 1
    contour_score = (100.0 * matches / pairs) if pairs >= 2 else 70.0

    # Ergonomic comfort score (penalizes awkward 3-4 fret jumps and disallowed chords)
    pen = 0.0
    jmr = prof.get("jump_miss_rates") or {}
    for i, n in enumerate(slice_notes):
        if len(n["frets"]) >= 2 and tuple(n["frets"]) not in ALLOWED_CHORDS:
            pen += 20.0
        if i > 0:
            c0 = sum(slice_notes[i - 1]["frets"]) / len(slice_notes[i - 1]["frets"])
            c1 = sum(n["frets"]) / len(n["frets"])
            step = abs(c1 - c0)
            if step >= 3.0:
                pen += 4.5 * (1.0 + 2.0 * float(jmr.get(str(min(4, int(round(step)))), 0.0)))
    ergonomics_score = max(0.0, min(100.0, 100.0 - pen))

    # Player preference match (chord ratio + optional wrong-lane alignment)
    chord_ratio = sum(1 for n in slice_notes if len(n["frets"]) >= 2) / len(slice_notes)
    pref_c = float(prof.get("preferred_chord_ratio", 0.12))
    pref_score = max(0.0, 100.0 - 180.0 * abs(chord_ratio - pref_c))

    total = round(0.32 * onset_score + 0.24 * contour_score + 0.28 * ergonomics_score + 0.16 * pref_score, 2)
    return {
        "total": total,
        "onset": round(onset_score, 1),
        "contour": round(contour_score, 1),
        "ergonomics": round(ergonomics_score, 1),
        "preference": round(pref_score, 1),
    }


def tune_chart_from_play(
    song_dir: Path,
    src_chart_path: Path,
    dst_chart_path: Path,
    payload: dict[str, Any],
    songs_dir: Path,
    mir_data_override: Optional[dict[str, Any]] = None,
) -> dict[str, Any]:
    """Run full Play-Recording auto-tune: timing alignment + hotspot Viterbi + profile update."""
    chart_text = Path(src_chart_path).read_text(encoding="utf-8-sig", errors="replace")
    part = str(payload.get("part") or "guitar").strip().lower()
    diff = str(payload.get("difficulty") or "expert").strip().lower()
    max_fret = chart_editor.max_fret_for(diff)

    analysis = analyze_play_session(chart_text, part, diff, payload)
    profile = update_profile_from_play(songs_dir, analysis)

    mir_data = mir_data_override
    if mir_data is None:
        try:
            mir_data = mir_analyzer.analyze_song_mir(Path(song_dir))
        except Exception:
            mir_data = {"backend": "unavailable", "events": [], "onsets_ms": [], "frame_pitch_ms": []}
    mir_backend = str(mir_data.get("backend") or "unavailable")

    # 1. Global timing alignment:
    #    In TapArcadeEngine.kt, signed_dt_ms = note.ms - tap.ms:
    #      signed_dt > 0 -> user tapped EARLY -> shift notes EARLIER (-signed_dt)
    #      signed_dt < 0 -> user tapped LATE  -> shift notes LATER   (+abs(signed_dt))
    med_dt = float(analysis.get("median_signed_dt_ms", 0.0))
    iqr_dt = float(analysis.get("iqr_dt_ms", 0.0))
    timing_shift_ms = 0
    if 15.0 <= abs(med_dt) <= 110.0 and (iqr_dt <= 75.0 or analysis.get("total_notes", 0) < 12):
        timing_shift_ms = int(round(-med_dt))
        chart_text = chart_editor.nudge_section_timing(
            chart_text, part, diff, 0, 10_000_000, delta_ms=timing_shift_ms,
        )

    # 2. Ergonomic Viterbi smoothing over detected hotspots (or jump-heavy clusters if clean run)
    hotspots = list(analysis.get("hotspots") or [])
    hotspots_fixed = 0

    def _xf(notes, mods, others, timeline: ChartTimeline):
        nonlocal hotspots_fixed
        ordered: list[dict[str, Any]] = []
        for tk in sorted(notes.keys()):
            fmap = notes[tk]
            if not fmap:
                continue
            ordered.append({
                "tick": tk,
                "ms": int(round(timeline.tick_to_ms(tk))),
                "frets": sorted(fmap.keys()),
                "sustain_len": max(fmap.values()),
            })
        if hotspots:
            for hs in hotspots:
                s_ms = hs["start_ms"] + timing_shift_ms
                e_ms = hs["end_ms"] + timing_shift_ms
                idxs = [i for i, it in enumerate(ordered) if s_ms <= it["ms"] <= e_ms]
                if idxs:
                    _apply_viterbi_to_events(
                        notes, mods, timeline, idxs, ordered,
                        max_fret=max_fret, mir_data=mir_data, profile=profile, analysis=analysis,
                    )
                    hotspots_fixed += 1
        else:
            # Smooth any isolated 3-4 fret jump clusters so even clean runs feel smoother
            jump_idxs: set[int] = set()
            for i in range(1, len(ordered)):
                c0 = sum(ordered[i - 1]["frets"]) / len(ordered[i - 1]["frets"])
                c1 = sum(ordered[i]["frets"]) / len(ordered[i]["frets"])
                if abs(c1 - c0) >= 3.0:
                    for j in range(max(0, i - 2), min(len(ordered), i + 3)):
                        jump_idxs.add(j)
            if jump_idxs:
                _apply_viterbi_to_events(
                    notes, mods, timeline, sorted(jump_idxs), ordered,
                    max_fret=max_fret, mir_data=mir_data, profile=profile, analysis=analysis,
                )
                hotspots_fixed = 1
        return notes, mods, others

    tuned_text = chart_editor._apply_to_section(chart_text, part, diff, _xf)
    Path(dst_chart_path).parent.mkdir(parents=True, exist_ok=True)
    Path(dst_chart_path).write_text(tuned_text, encoding="utf-8")

    parts_msg: list[str] = []
    if timing_shift_ms != 0:
        parts_msg.append(f"shifted {timing_shift_ms:+d}ms")
    if hotspots_fixed > 0:
        parts_msg.append(f"smoothed {hotspots_fixed} hotspot{'s' if hotspots_fixed != 1 else ''}")
    if not parts_msg:
        parts_msg.append("no major issues found")
    summary = ", ".join(parts_msg).capitalize()
    label = f"Tuned ({summary})"
    return {
        "label": label,
        "summary": summary,
        "timing_shift_ms": timing_shift_ms,
        "hotspots_fixed": hotspots_fixed,
        "mir_backend": mir_backend,
        "analysis": analysis,
        "profile": profile,
    }
