const assert = require("assert");
const {
  sanitizeTrackBody,
  ALLOWED_CHORD_KEYS,
  DIFF_MAX_FRET,
  normalizeRunOptions,
  scaleNpsForDifficulty,
  ensureStarPowerPhrases,
  replaceChartSection,
  extractSection,
} = require("./autochart_runner.cjs");

// 1. Open notes (N 7) must be remapped to Green (N 0)
{
  const body = "192 = N 7 0\n384 = N 7 96\n";
  const res = sanitizeTrackBody(body, "ExpertSingle");
  assert(!/N 7 /.test(res.text), "Open note N 7 survived sanitizeTrackBody");
  assert(/192 = N 0 0/.test(res.text));
  assert(/384 = N 0 96/.test(res.text));
}

// 2. Unplayable 4-note chord and (0,4) stretch and invalid 3-note chord (0,1,4)
{
  const body = [
    "192 = N 0 0",
    "192 = N 1 0",
    "192 = N 3 0",
    "192 = N 4 0",
    "576 = N 0 0",
    "576 = N 4 0",
    "960 = N 0 0",
    "960 = N 1 0",
    "960 = N 4 0",
  ].join("\n");
  const res = sanitizeTrackBody(body, "ExpertSingle");
  const byTick = new Map();
  for (const line of res.text.split("\n")) {
    const m = line.trim().match(/^(\d+)\s*=\s*N\s+(\d+)\s+(\d+)$/);
    if (!m) continue;
    const t = m[1];
    if (!byTick.has(t)) byTick.set(t, []);
    byTick.get(t).push(Number(m[2]));
  }
  for (const [t, frets] of byTick.entries()) {
    const sorted = [...frets].sort((a, b) => a - b);
    assert(sorted.length <= 3, `Tick ${t} has >3 frets: ${sorted}`);
    if (sorted.length >= 2) {
      assert(ALLOWED_CHORD_KEYS.has(sorted.join(",")), `Tick ${t} has disallowed chord: ${sorted}`);
    }
  }
}

// 3. Difficulty fret caps: Easy <= 2, Medium <= 3
{
  const body = "192 = N 4 0\n384 = N 3 0\n";
  for (const diff of ["EasySingle", "MediumSingle"]) {
    const res = sanitizeTrackBody(body, diff);
    const maxAllowed = DIFF_MAX_FRET[diff];
    for (const line of res.text.split("\n")) {
      const m = line.trim().match(/^(\d+)\s*=\s*N\s+(\d+)\s+(\d+)$/);
      if (m) {
        assert(Number(m[2]) <= maxAllowed, `${diff} exceeded max fret ${maxAllowed}: ${line}`);
      }
    }
  }
}

// 4. normalizeRunOptions & NPS difficulty scaling
{
  const o1 = normalizeRunOptions({ preset: "tight", nps: "6.3", chords: "4", hopos: "9", taps: "auto", movement: "-2", force_solo: "true", seed_mode: "random", parts: "guitar,drums,bass,invalid" });
  assert.strictEqual(o1.presetId, "tight");
  assert.strictEqual(o1.nps, "6.5");
  assert.strictEqual(o1.knobChords, "4");
  assert.strictEqual(o1.knobHopos, "6");
  assert.strictEqual(o1.knobTaps, "auto");
  assert.strictEqual(o1.knobMovement, "0");
  assert.strictEqual(o1.forceSolo, true);
  assert.strictEqual(o1.seedMode, "random");
  assert(o1.resolvedSeed >= 1 && o1.resolvedSeed <= 2147483646);
  assert.deepStrictEqual(o1.parts, ["guitar", "bass", "drums"]);

  const o2 = normalizeRunOptions({ seed: "12345" });
  assert.strictEqual(o2.seedMode, "fixed");
  assert.strictEqual(o2.resolvedSeed, 12345);

  assert.strictEqual(scaleNpsForDifficulty("8", "expert"), "8");
  assert.strictEqual(scaleNpsForDifficulty("8", "hard"), "6");
  assert.strictEqual(scaleNpsForDifficulty("8", "medium"), "4");
  assert.strictEqual(scaleNpsForDifficulty("8", "easy"), "3");
  assert.strictEqual(scaleNpsForDifficulty("auto", "easy"), "auto");
}

// 5. ensureStarPowerPhrases synthesizes or copies S 2 when missing
{
  const noSp = "  192 = N 0 0\n  384 = N 1 0\n  576 = N 2 0\n  768 = N 3 0\n  960 = N 4 0";
  const withCopied = ensureStarPowerPhrases(noSp, "  576 = S 2 384");
  assert(/576 = S 2 384/.test(withCopied), "Failed to copy fallback S 2 phrase");

  const withSynth = ensureStarPowerPhrases(noSp, "");
  assert(/= S 2 \d+/.test(withSynth), "Failed to synthesize S 2 phrase");
}

// 5b. Diagonal Rainfall cascade & accurate HOPO force-flag handling:
//   - N 5 is a FORCE TOGGLE in .chart format: dt <= 65 different-fret notes are ALREADY natural HOPOs
//     so autoHopoRuns must NOT emit N 5 on them (which would invert them to forced strums!).
//   - runLen >= 3 with dt in (65, 128] and step <= 2 SHOULD receive N 5 (force HOPO).
//   - Same-fret fast repeated note cascades forward cleanly.
{
  const runBody = [
    "192 = N 0 0",
    "240 = N 1 0", // dt=48, natural HOPO -> must NOT get N 5 toggle
    "288 = N 1 0", // dt=48, repeat -> cascades to 2, natural HOPO -> must NOT get N 5 toggle
    "384 = N 3 0", // dt=96, runLen=4, step=1 -> NOT natural HOPO -> SHOULD get N 5 force HOPO
    "576 = N 3 0", // dt=192 -> slow repeated strum, must NOT be rewritten
  ].join("\n");
  const res = sanitizeTrackBody(runBody, "ExpertSingle", { cascadeHopo: true, knobHopos: "6" });
  const lines = res.text.split("\n").map((l) => l.trim());
  assert(!lines.some((l) => l.startsWith("192 = N 5")), "First note of phrase must stay a strum anchor");
  assert(!lines.some((l) => l.startsWith("240 = N 5")), "Natural 16th-note HOPO (dt=48) must NOT get N 5 toggle");
  assert(lines.some((l) => l.startsWith("288 = N 2")), "Same-fret fast note should cascade forward to fret 2");
  assert(!lines.some((l) => l.startsWith("288 = N 5")), "Cascaded fast different-fret note (dt=48) must stay natural HOPO");
  assert(lines.some((l) => l.startsWith("384 = N 5")), "Note in 3+ note melodic run at dt=96 should be forced HOPO");
  assert(lines.some((l) => l.startsWith("576 = N 3")), "Slow repeated note (dt=192) must NOT be cascaded");
}

// 5c. autoHopoRuns does NOT force N 5 on a 2-note pair or a wide 3+ fret jump (at dt=120 > 96)
{
  const body = [
    "192 = N 0 0",
    "288 = N 1 0", // dt=96, only 2nd note of pair -> do NOT force HOPO
    "408 = N 4 0", // dt=120, 3-fret jump (1 -> 4) -> do NOT force HOPO
  ].join("\n");
  const res = sanitizeTrackBody(body, "ExpertSingle", { knobHopos: "6" });
  const lines = res.text.split("\n").map((l) => l.trim());
  assert(!lines.some((l) => l.startsWith("288 = N 5")), "2-note pair must not be forced HOPO");
  assert(!lines.some((l) => l.startsWith("408 = N 5")), "Wide 3-fret jump must not be forced HOPO");
}

// 6. replaceChartSection preserves extra instrument sections & Events lyrics when inpainting ExpertSingle
{
  const orig = [
    "[Events]",
    "{",
    '  192 = E "lyric Hello"',
    "}",
    "[ExpertSingle]",
    "{",
    "  192 = N 0 0",
    "}",
    "[ExpertDoubleBass]",
    "{",
    "  192 = N 1 0",
    "}",
    "[ExpertDrums]",
    "{",
    "  192 = N 32 0",
    "  192 = N 66 0",
    "}",
    "",
  ].join("\n");
  const patched = replaceChartSection(orig, "ExpertSingle", "  192 = N 4 0\n  384 = S 2 192");
  assert(/192 = N 4 0/.test(extractSection(patched, "ExpertSingle")));
  assert(/192 = E "lyric Hello"/.test(extractSection(patched, "Events")));
  assert(/192 = N 1 0/.test(extractSection(patched, "ExpertDoubleBass")));
  const drumsSec = extractSection(patched, "ExpertDrums");
  assert(/192 = N 32 0/.test(drumsSec) && /192 = N 66 0/.test(drumsSec), "Pro Drums markers were altered!");
}

// 7. cascadeHopo ("Rainfall Flow") eliminates same-fret double HOPOs into diagonal cascades
//    and strips N 5 toggle on moved fast notes (dt <= 65) so Clone Hero plays them as natural HOPOs.
{
  const repeatedHopos = [
    "192 = N 2 0",
    "192 = N 5 0",
    "240 = N 2 0",
    "240 = N 5 0",
    "288 = N 2 0",
    "288 = N 5 0",
    "336 = N 2 0",
    "336 = N 5 0",
  ].join("\n");
  const res = sanitizeTrackBody(repeatedHopos, "ExpertSingle", { cascadeHopo: true });
  const lines = res.text.split("\n").map((l) => l.trim());
  const singleFrets = [];
  for (const line of lines) {
    const m = line.match(/^(\d+)\s*=\s*N\s+([0-4])\s+\d+$/);
    if (m) singleFrets.push(Number(m[2]));
  }
  assert.strictEqual(singleFrets.length, 4);
  for (let i = 1; i < singleFrets.length; i += 1) {
    assert.notStrictEqual(singleFrets[i], singleFrets[i - 1], `Same-fret double HOPO survived cascadeHopo: ${singleFrets}`);
  }
  assert(!lines.some((l) => /^(240|288|336) = N 5/.test(l)), "Moved fast note must strip N 5 so it stays a natural HOPO");
}

// 8. Clean Rainfall polish: strips surprise mid-run N 5 forced strums & smooths fast 3-4 fret teleport jumps
{
  const choppy = [
    "192 = N 0 0",
    "240 = N 4 0", // dt=48, 0 -> 4 teleport jump! Should smooth to fret 1
    "240 = N 5 0", // surprise N 5 forced strum mid-run -> stripped!
    "288 = N 0 0", // dt=48, 1 -> 0 smooth step
    "288 = N 5 0", // surprise N 5 forced strum mid-run -> stripped!
    "336 = N 3 0", // dt=48, 0 -> 3 teleport jump! Should smooth to fret 1
  ].join("\n");
  const res = sanitizeTrackBody(choppy, "ExpertSingle");
  const lines = res.text.split("\n").map((l) => l.trim());
  assert(!lines.some((l) => /^(240|288|336) = N 5/.test(l)), "Surprise mid-run N 5 forced strum must be stripped");
  assert(lines.some((l) => l === "240 = N 1 0"), `Expected 0->4 fast jump smoothed to 1:\n${res.text}`);
  assert(lines.some((l) => l === "336 = N 1 0"), `Expected 0->3 fast jump smoothed to 1:\n${res.text}`);
}

console.log("ALL AUTOCHART SANITIZE TESTS PASSED");
