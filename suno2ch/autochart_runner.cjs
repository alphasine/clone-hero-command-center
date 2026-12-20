#!/usr/bin/env node
/**
 * Suno2CH v3 Headless Runner for Autochart 0.3.1 (Fretformer 3 Guitar).
 *
 * Modes:
 *   node autochart_runner.cjs --install-only --models <dir> [--hardware auto]
 *   node autochart_runner.cjs --audio <file> --out <notes.chart> --models <dir> --cache <dir> [--hardware auto] [--title ...] [--artist ...]
 */
const fs = require("fs/promises");
const fsSync = require("fs");
const path = require("path");
const { randomUUID } = require("crypto");
const { pathToFileURL } = require("url");

const RUNTIME_ROOT = path.resolve(__dirname, "autochart_runtime");
let assetInstaller = null;
let engineManager = null;
let hardwareProbe = null;
let modelManager = null;

function loadRuntime() {
  if (!assetInstaller) {
    assetInstaller = require(path.join(RUNTIME_ROOT, "electron", "assetInstaller.cjs"));
    engineManager = require(path.join(RUNTIME_ROOT, "electron", "engineManager.cjs"));
    hardwareProbe = require(path.join(RUNTIME_ROOT, "electron", "hardwareProbe.cjs"));
    modelManager = require(path.join(RUNTIME_ROOT, "electron", "modelManager.cjs"));
  }
}

const ALLOWED_2_CHORDS = [
  [0, 1], [1, 2], [2, 3], [3, 4],
  [0, 2], [1, 3], [2, 4],
  [0, 3], [1, 4],
];
const ALLOWED_3_CHORDS = [
  [0, 2, 4],
  [0, 1, 2], [1, 2, 3], [2, 3, 4],
  [0, 2, 3], [1, 3, 4],
];
const ALLOWED_CHORD_KEYS = new Set([
  ...ALLOWED_2_CHORDS.map((c) => c.join(",")),
  ...ALLOWED_3_CHORDS.map((c) => c.join(",")),
]);
const DIFF_MAX_FRET = {
  EasySingle: 2,
  MediumSingle: 3,
  HardSingle: 4,
  ExpertSingle: 4,
};

function clampChordToAllowed(frets, maxFret) {
  const clamped = [...new Set(frets.map((f) => Math.max(0, Math.min(maxFret, f))))].sort((a, b) => a - b);
  if (clamped.length <= 1) return clamped;
  if (ALLOWED_CHORD_KEYS.has(clamped.join(","))) return clamped;
  const targetSize = clamped.length >= 3 && maxFret >= 2 ? 3 : 2;
  const pool = (targetSize === 3 ? ALLOWED_3_CHORDS : ALLOWED_2_CHORDS).filter((c) => c[c.length - 1] <= maxFret);
  const fallbackPool = pool.length ? pool : ALLOWED_2_CHORDS.filter((c) => c[c.length - 1] <= maxFret);
  if (!fallbackPool.length) return [clamped[0]];
  let best = fallbackPool[0];
  let bestScore = Infinity;
  for (const cand of fallbackPool) {
    const score = Math.abs(cand[0] - clamped[0]) + Math.abs(cand[cand.length - 1] - clamped[clamped.length - 1]);
    if (score < bestScore) {
      bestScore = score;
      best = cand;
    }
  }
  return [...best];
}

function parseArgs(argv) {
  const args = {
    installOnly: false,
    audio: "",
    out: "",
    models: path.resolve(__dirname, "autochart_models"),
    cache: path.resolve(__dirname, "autochart_cache"),
    hardware: "auto",
    generator: "autochart.fretformer.v3-guitar-onnx",
    title: "Untitled",
    artist: "Suno2CH",
    seed: 20260622,
    timeoutSec: 600,
  };
  for (let i = 0; i < argv.length; i += 1) {
    const a = argv[i];
    const next = () => {
      i += 1;
      if (i >= argv.length) throw new Error("Missing value for " + a);
      return argv[i];
    };
    if (a === "--install-only") args.installOnly = true;
    else if (a === "--audio") args.audio = path.resolve(next());
    else if (a === "--out") args.out = path.resolve(next());
    else if (a === "--models") args.models = path.resolve(next());
    else if (a === "--cache") args.cache = path.resolve(next());
    else if (a === "--hardware") args.hardware = next();
    else if (a === "--generator") args.generator = next();
    else if (a === "--title") args.title = next();
    else if (a === "--artist") args.artist = next();
    else if (a === "--seed") args.seed = parseInt(next(), 10);
    else if (a === "--timeout") args.timeoutSec = parseInt(next(), 10);
  }
  return args;
}

function progress(pct, stage, message) {
  process.stdout.write("PROGRESS_JSON:" + JSON.stringify({ pct, stage, message }) + "\n");
}

function mimeForAudio(filePath) {
  const ext = path.extname(filePath).toLowerCase();
  if (ext === ".mp3") return "audio/mpeg";
  if (ext === ".wav") return "audio/wav";
  if (ext === ".flac") return "audio/flac";
  if (ext === ".ogg" || ext === ".opus") return "audio/ogg";
  if (ext === ".m4a" || ext === ".aac") return "audio/mp4";
  return "application/octet-stream";
}

function settingsWithHardware(settings, hardware) {
  return {
    ...settings,
    effectiveHardwareMode: hardware?.effectiveHardwareMode || hardware?.selectedMode || "",
    selectedRuntimePack: hardware?.selectedRuntimePack || "",
  };
}

async function ensureModels(settings, generatorId) {
  const manifest = await engineManager.loadManifest();
  const catalog = await modelManager.loadCatalog(manifest);
  const generator = manifest.generators?.find((g) => g.id === generatorId) || manifest.generators?.[0];
  if (!generator) throw new Error("Generator not found: " + generatorId);

  let hardware = await hardwareProbe.probeHardware(settings);
  let rtSettings = settingsWithHardware(settings, hardware);
  let scan = await modelManager.scanModelSetup({ settings: rtSettings, manifest });

  const component = catalog.components.find((c) => c.generatorIds?.includes(generator.id));
  const manifestFile = component?.files?.find((f) => f.path.endsWith("/manifest.json"));
  const subFolder = manifestFile ? path.dirname(manifestFile.path) : "f3-guitar-1";
  const selectedReady =
    fsSync.existsSync(path.join(settings.modelsFolder, subFolder, "manifest.json")) ||
    fsSync.existsSync(path.join(settings.modelsFolder, "manifest.json"));

  if (!scan?.generationReady || !scan?.standardPack?.ready || !selectedReady) {
    const packs = (catalog.packs || []).filter((p) => component && p.components?.includes(component.id));
    const packId = (packs.find((p) => p.id === catalog.defaults?.packId) || packs[0])?.id || "fretformer-3-guitar";
    progress(5, "installing", "Downloading Fretformer 3 models (" + packId + ")...");
    const install = await assetInstaller.installAssets(rtSettings, {
      packId,
      onProgress: (ev) => {
        if (ev.type === "progress" && Number.isFinite(ev.percent)) {
          process.stderr.write("\r[autochart] install " + ev.percent + "% " + (ev.filePath || ev.path || "").slice(0, 80));
        }
      },
    });
    process.stderr.write("\n");
    if (!install?.ok) throw new Error("Fretformer 3 model install failed");
    hardware = await hardwareProbe.probeHardware(settings);
    rtSettings = settingsWithHardware(settings, hardware);
    scan = await modelManager.scanModelSetup({ settings: rtSettings, manifest });
  }
  return { manifest, generator, hardware, settings: rtSettings, scan };
}

async function buildGenSettings(generator, difficulty, seed) {
  const modUrl = pathToFileURL(path.join(RUNTIME_ROOT, "src", "data", "generationSettings.js")).href;
  const mod = await import(modUrl);
  const controls = {
    ...mod.DEFAULT_GENERATION_CONTROLS,
    difficulty,
    seedMode: "fixed",
    seed: String(seed),
  };
  return mod.buildGenerationSettings({ generatorId: generator.id, controls, generator }).generation;
}

function extractSection(chartText, sectionName) {
  const re = new RegExp("\\[" + sectionName + "\\]\\s*\\{([\\s\\S]*?)\\}", "m");
  const m = chartText.match(re);
  return m ? m[1] : null;
}

/**
 * Remap any open notes (N 7 <len>) to Green fret (N 0 <len>) and deduplicate
 * per-tick fret entries so Clone Hero / validate_chart.py sees 0 open notes
 * and 0 duplicate frets.
 */
function sanitizeTrackBody(body, sectionName = "ExpertSingle") {
  const maxFret = DIFF_MAX_FRET[sectionName] ?? 4;
  const lines = body.split(/\r?\n/);
  const notesByTick = new Map(); // tick -> Map(fret -> maxLen)
  const otherEvents = []; // { tick, line }

  for (const raw of lines) {
    const line = raw.trim();
    if (!line) continue;
    const mn = line.match(/^(\d+)\s*=\s*N\s+(\d+)\s+(\d+)$/);
    if (mn) {
      const tick = parseInt(mn[1], 10);
      let fret = parseInt(mn[2], 10);
      const len = parseInt(mn[3], 10);
      if (fret === 7) fret = 0; // Remap open note -> Green fret (5-fret GH style rule)
      if (!notesByTick.has(tick)) notesByTick.set(tick, new Map());
      const fmap = notesByTick.get(tick);
      if (!fmap.has(fret) || len > fmap.get(fret)) {
        fmap.set(fret, len);
      }
      continue;
    }
    const mo = line.match(/^(\d+)\s*=/);
    if (mo) {
      otherEvents.push({ tick: parseInt(mo[1], 10), line });
    }
  }

  // Merge sorted by tick; notes first (frets 0..4 then modifiers 5..6), then S/E lines
  const allTicks = new Set([...notesByTick.keys(), ...otherEvents.map((e) => e.tick)]);
  const sortedTicks = [...allTicks].sort((a, b) => a - b);
  const out = [];
  const otherByTick = new Map();
  for (const e of otherEvents) {
    if (!otherByTick.has(e.tick)) otherByTick.set(e.tick, []);
    otherByTick.get(e.tick).push(e.line);
  }
  const noteTicks = [...notesByTick.keys()].sort((a, b) => a - b);
  let noteTickIdx = 0;
  let eventCount = 0;
  for (const tk of sortedTicks) {
    const fmap = notesByTick.get(tk);
    if (fmap) {
      const frets = [...fmap.keys()].sort((a, b) => a - b);
      // Clamp frets to difficulty limit and map any invalid chords to the nearest allowed GH shape
      const playFrets = frets.filter((f) => f >= 0 && f <= 4);
      const modFrets = frets.filter((f) => f === 5 || f === 6);
      const maxOrigSustain = playFrets.reduce((mx, f) => Math.max(mx, fmap.get(f) || 0), 0);
      const kept = clampChordToAllowed(playFrets, maxFret);
      if (kept.length > 0) eventCount += 1;
      // Trim sustain so it never overlaps the next note tick
      const nextNoteTick = noteTicks[noteTickIdx + 1];
      for (const f of kept) {
        let slen = fmap.has(f) ? fmap.get(f) : maxOrigSustain;
        if (slen > 0 && nextNoteTick !== undefined && tk + slen >= nextNoteTick) {
          slen = Math.max(0, nextNoteTick - tk - 24);
          if (slen < 48) slen = 0;
        }
        out.push("  " + tk + " = N " + f + " " + slen);
      }
      noteTickIdx += 1;
      for (const f of modFrets) {
        out.push("  " + tk + " = N " + f + " " + fmap.get(f));
      }
    }
    const olist = otherByTick.get(tk);
    if (olist) {
      for (const l of olist) out.push("  " + l);
    }
  }
  return { text: out.join("\n"), eventCount };
}

async function runOneDifficulty(userData, settings, generator, args, difficulty, pctBase, pctSpan) {
  const genSettings = await buildGenSettings(generator, difficulty, args.seed);
  const jobId = randomUUID();
  let lastDevice = settings.effectiveHardwareMode || args.hardware;
  const sender = {
    isDestroyed: () => false,
    send(channel, payload) {
      if (channel !== "engine:jobEvent") return;
      if (payload.type === "stage") {
        if (payload.device) lastDevice = payload.device;
        const p = Number.isFinite(payload.progress) ? payload.progress : 0.5;
        const pct = Math.min(95, Math.round(pctBase + pctSpan * p));
        progress(pct, payload.stage || difficulty, "[" + difficulty + "] " + (payload.stage || "working") + " (" + lastDevice + ")");
      }
    },
  };

  let timer = null;
  const result = await new Promise((resolve, reject) => {
    timer = setTimeout(() => {
      engineManager.cancelJob(jobId, sender);
      reject(new Error("Autochart timed out on " + difficulty));
    }, args.timeoutSec * 1000);
    engineManager
      .generateChart(
        userData,
        sender,
        {
          jobId,
          generatorId: generator.id,
          audio: {
            path: args.audio,
            name: path.basename(args.audio),
            mime: mimeForAudio(args.audio),
          },
          difficulty,
          style: "default",
          intensity: 0.5,
          generation: genSettings,
          metadata: { title: args.title, artist: args.artist },
          title: args.title,
        },
        { settings }
      )
      .then(resolve, reject);
  }).finally(() => {
    if (timer) clearTimeout(timer);
  });

  const chartPath = result?.chartPath || path.join(result?.outputDir || "", "chart", "notes.chart");
  const chartText = await fs.readFile(chartPath, "utf8");
  return { chartText, chartPath, device: lastDevice, result };
}

async function main() {
  loadRuntime();
  const t0 = Date.now();
  const args = parseArgs(process.argv.slice(2));
  await fs.mkdir(args.models, { recursive: true });
  await fs.mkdir(args.cache, { recursive: true });
  const projectsDir = path.join(args.cache, "projects");
  const userDataDir = path.join(args.cache, "userdata");
  await fs.mkdir(projectsDir, { recursive: true });
  await fs.mkdir(userDataDir, { recursive: true });

  const baseSettings = {
    projectsFolder: projectsDir,
    modelsFolder: args.models,
    cacheFolder: args.cache,
    cloneHeroLibraryFolder: "",
    hardwareMode: args.hardware,
  };

  const { generator, hardware, settings } = await ensureModels(baseSettings, args.generator);

  if (args.installOnly) {
    const out = {
      ok: true,
      mode: "install-only",
      generator: generator.id,
      modelsFolder: args.models,
      hardware: hardware.effectiveHardwareMode || hardware.selectedMode || "cpu",
      elapsedSec: Number(((Date.now() - t0) / 1000).toFixed(2)),
    };
    process.stdout.write("RESULT_JSON:" + JSON.stringify(out) + "\n");
    return;
  }

  if (!args.audio || !args.out) {
    throw new Error("--audio and --out are required unless --install-only is set");
  }

  // Run Expert first (populates Melsplit + Diffusion beat cache), then Hard, Medium, Easy
  const diffs = [
    ["expert", "ExpertSingle", 15, 35],
    ["hard", "HardSingle", 50, 15],
    ["medium", "MediumSingle", 65, 14],
    ["easy", "EasySingle", 79, 13],
  ];

  const tracks = {};
  const counts = {};
  let expertChart = "";
  let usedDevice = hardware.effectiveHardwareMode || "cpu";

  for (const [diff, secName, pBase, pSpan] of diffs) {
    progress(pBase, "transcribing", "Fretformer 3 charting " + diff + "...");
    const r = await runOneDifficulty(userDataDir, settings, generator, args, diff, pBase, pSpan);
    usedDevice = r.device || usedDevice;
    if (diff === "expert") expertChart = r.chartText;
    const rawBody = extractSection(r.chartText, secName);
    if (!rawBody) throw new Error("Missing [" + secName + "] in Fretformer 3 output for " + diff);
    const cleaned = sanitizeTrackBody(rawBody, secName);
    tracks[secName] = cleaned.text;
    counts[secName] = cleaned.eventCount;
  }

  const songSec = extractSection(expertChart, "Song") || "";
  const syncSec = extractSection(expertChart, "SyncTrack") || "";
  const evSec = extractSection(expertChart, "Events") || "";

  // Extract median BPM from SyncTrack for reporting
  const bpms = [...syncSec.matchAll(/=\s*B\s+(\d+)/g)].map((m) => parseInt(m[1], 10) / 1000.0).sort((a, b) => a - b);
  const medBpm = bpms.length ? Number(bpms[Math.floor(bpms.length / 2)].toFixed(2)) : 120.0;

  const merged = [
    "[Song]",
    "{",
    songSec.trim(),
    "}",
    "[SyncTrack]",
    "{",
    syncSec.trim(),
    "}",
    "[Events]",
    "{",
    evSec.trim(),
    "}",
    "[ExpertSingle]",
    "{",
    tracks.ExpertSingle,
    "}",
    "[HardSingle]",
    "{",
    tracks.HardSingle,
    "}",
    "[MediumSingle]",
    "{",
    tracks.MediumSingle,
    "}",
    "[EasySingle]",
    "{",
    tracks.EasySingle,
    "}",
    "",
  ].join("\n");

  await fs.mkdir(path.dirname(args.out), { recursive: true });
  await fs.writeFile(args.out, merged, "utf8");

  const out = {
    ok: true,
    engine: "autochart-v3-fretformer3",
    generator: generator.id,
    device: usedDevice,
    bpm: medBpm,
    counts,
    chartPath: args.out,
    elapsedSec: Number(((Date.now() - t0) / 1000).toFixed(2)),
  };
  progress(96, "chart", "Fretformer 3 merged all 4 difficulties (0 open notes)!");
  process.stdout.write("RESULT_JSON:" + JSON.stringify(out) + "\n");
}

if (require.main === module) {
  main().catch((err) => {
    console.error("[autochart_runner] ERROR:", err?.stack || err);
    process.exit(1);
  });
} else {
  module.exports = { sanitizeTrackBody, clampChordToAllowed, ALLOWED_CHORD_KEYS, DIFF_MAX_FRET };
}
