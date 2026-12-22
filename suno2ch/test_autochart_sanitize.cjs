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

// 5b. Diagonal Rainfall cascade & auto-promoted HOPO runs (keeps note 1 strum anchor)
{
  const runBody = [
    "192 = N 0 0",
    "288 = N 1 0",
    "384 = N 1 0",
    "480 = N 2 0",
  ].join("\n");
  const res = sanitizeTrackBody(runBody, "ExpertSingle", { cascadeHopo: true, knobHopos: "6" });
  const lines = res.text.split("\n").map((l) => l.trim());
  assert(!lines.some((l) => l.startsWith("192 = N 5")), "First note of phrase must stay a strum anchor");
  assert(lines.some((l) => l.startsWith("288 = N 5")), "Note 2 of fast run should be promoted to Forced HOPO");
  assert(lines.some((l) => l.startsWith("384 = N 2")), "Same-fret repeated note should cascade forward to fret 2");
  assert(lines.some((l) => l.startsWith("384 = N 5")), "Note 3 of fast run should be Forced HOPO");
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
  const singleFrets = [];
  for (const line of res.text.split("\n")) {
    const m = line.trim().match(/^(\d+)\s*=\s*N\s+([0-4])\s+\d+$/);
    if (m) singleFrets.push(Number(m[2]));
  }
  assert.strictEqual(singleFrets.length, 4);
  for (let i = 1; i < singleFrets.length; i += 1) {
    assert.notStrictEqual(singleFrets[i], singleFrets[i - 1], `Same-fret double HOPO survived cascadeHopo: ${singleFrets}`);
  }
}

console.log("ALL AUTOCHART SANITIZE TESTS PASSED");
