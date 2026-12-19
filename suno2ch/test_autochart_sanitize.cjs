const assert = require("assert");
const { sanitizeTrackBody, ALLOWED_CHORD_KEYS, DIFF_MAX_FRET } = require("./autochart_runner.cjs");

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

console.log("ALL AUTOCHART SANITIZE TESTS PASSED");
