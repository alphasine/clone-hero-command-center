#!/usr/bin/env node
/**
 * Suno2CH v3 Headless Runner for Autochart 0.3.1 (Fretformer 3).
 *
 * Modes:
 *   node autochart_runner.cjs --list-models --models <dir>
 *   node autochart_runner.cjs --install-only --models <dir> [--pack <packId[,packId]>] [--hardware auto]
 *   node autochart_runner.cjs --audio <file> --out <notes.chart> --models <dir> --cache <dir> [options]
 */
const fs = require("fs/promises");
const fsSync = require("fs");
const path = require("path");
const { randomUUID, randomInt } = require("crypto");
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

const PART_SPECS = Object.freeze({
  guitar: {
    generatorId: "autochart.fretformer.v3-guitar-onnx",
    packId: "fretformer-3-guitar",
    folder: "f3-guitar-1",
    suffix: "Single",
  },
  bass: {
    generatorId: "autochart.fretformer.v3-bass-onnx",
    packId: "fretformer-3-bass",
    folder: "f3-bass-1",
    suffix: "DoubleBass",
  },
  drums: {
    generatorId: "autochart.fretformer.v3-drums-onnx",
    packId: "fretformer-3-drums",
    folder: "f3-drums-1",
    suffix: "Drums",
  },
  vocals: {
    generatorId: "autochart.fretformer.v3-vocals-small-onnx",
    packId: "vocals-small",
    folder: "vocals-0.6b-1",
    suffix: null,
  },
});

const SHARED_F3_FOLDERS = Object.freeze(["melsplit-1", "mel-80-1", "md-beat-1"]);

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
  EasyDoubleBass: 2,
  MediumDoubleBass: 3,
  HardDoubleBass: 4,
  ExpertDoubleBass: 4,
};
const NPS_SCALE_BY_DIFF = {
  expert: 1.0,
  hard: 0.75,
  medium: 0.52,
  easy: 0.35,
};
const DIFF_ORDER = [
  ["expert", "Expert", 0.0, 0.5],
  ["hard", "Hard", 0.5, 0.2],
  ["medium", "Medium", 0.7, 0.16],
  ["easy", "Easy", 0.86, 0.14],
];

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

function normalizeKnobValue(raw) {
  if (raw === undefined || raw === null) return "auto";
  const txt = String(raw).trim().toLowerCase();
  if (!txt || txt === "auto") return "auto";
  const n = Number.parseInt(txt, 10);
  if (!Number.isFinite(n)) return "auto";
  return String(Math.max(0, Math.min(6, n)));
}

function normalizeNpsValue(raw) {
  if (raw === undefined || raw === null) return "auto";
  const txt = String(raw).trim().toLowerCase();
  if (!txt || txt === "auto") return "auto";
  const n = Number.parseFloat(txt);
  if (!Number.isFinite(n)) return "auto";
  const clamped = Math.max(1.0, Math.min(12.0, n));
  return String(Math.round(clamped * 2) / 2);
}

function scaleNpsForDifficulty(npsRaw, difficulty) {
  const norm = normalizeNpsValue(npsRaw);
  if (norm === "auto") return "auto";
  const base = Number.parseFloat(norm);
  const scale = NPS_SCALE_BY_DIFF[String(difficulty || "expert").toLowerCase()] ?? 1.0;
  const scaled = Math.max(1.0, Math.min(12.0, base * scale));
  return String(Math.round(scaled * 2) / 2);
}

function normalizeBool(raw, fallback) {
  if (typeof raw === "boolean") return raw;
  if (raw === undefined || raw === null || raw === "") return fallback;
  const txt = String(raw).trim().toLowerCase();
  if (["1", "true", "yes", "on"].includes(txt)) return true;
  if (["0", "false", "no", "off"].includes(txt)) return false;
  return fallback;
}

function normalizeRunOptions(raw = {}) {
  const presetRaw = String(raw.presetId ?? raw.preset ?? "standard").trim().toLowerCase();
  const presetId = ["tight", "standard", "wild"].includes(presetRaw) ? presetRaw : "standard";

  const guidanceRaw = String(raw.guidanceScale ?? raw.guidance_scale ?? "auto").trim().toLowerCase();
  let guidanceScale = "auto";
  if (guidanceRaw && guidanceRaw !== "auto") {
    const gNum = Number.parseFloat(guidanceRaw);
    if (Number.isFinite(gNum)) guidanceScale = String(Math.max(1.0, Math.min(8.0, gNum)));
  }

  const rawParts = Array.isArray(raw.parts)
    ? raw.parts
    : typeof raw.parts === "string"
      ? raw.parts.split(",")
      : ["guitar"];
  const partSet = new Set();
  for (const p of rawParts) {
    const clean = String(p || "").trim().toLowerCase();
    if (clean && PART_SPECS[clean]) partSet.add(clean);
  }
  if (partSet.size === 0) partSet.add("guitar");
  const orderedParts = ["guitar", "bass", "drums", "vocals"].filter((p) => partSet.has(p));

  const explicitSeedRaw = raw.seed;
  const hasExplicitSeed = explicitSeedRaw !== undefined && explicitSeedRaw !== null && String(explicitSeedRaw).trim() !== "";
  const modeRaw = String(raw.seedMode ?? raw.seed_mode ?? (hasExplicitSeed ? "fixed" : "random")).trim().toLowerCase();
  let seedMode = modeRaw === "fixed" ? "fixed" : "random";
  let parsedSeed = hasExplicitSeed ? Number.parseInt(String(explicitSeedRaw).trim(), 10) : NaN;
  if (seedMode === "fixed" && (!Number.isFinite(parsedSeed) || parsedSeed < 1)) {
    seedMode = "random";
  }
  const resolvedSeed =
    seedMode === "fixed"
      ? Math.max(1, Math.min(2147483646, parsedSeed))
      : 1 + randomInt(2147483645);

  let inpaint = null;
  if (raw.inpaint && typeof raw.inpaint === "object") {
    const ipPart = String(raw.inpaint.part || "guitar").trim().toLowerCase();
    const validPart = ["guitar", "bass", "drums"].includes(ipPart) ? ipPart : "guitar";
    const rawDiffs = Array.isArray(raw.inpaint.difficulties)
      ? raw.inpaint.difficulties
      : typeof raw.inpaint.difficulty === "string"
        ? (raw.inpaint.difficulty.toLowerCase() === "all" ? ["expert", "hard", "medium", "easy"] : [raw.inpaint.difficulty])
        : ["expert"];
    const difficulties = [...new Set(rawDiffs.map((d) => String(d || "").trim().toLowerCase()).filter((d) => ["expert", "hard", "medium", "easy"].includes(d)))];
    const regions = (Array.isArray(raw.inpaint.regions) ? raw.inpaint.regions : [])
      .map((r) => ({
        startTick: Math.trunc(Number(r?.startTick ?? r?.start_tick)),
        endTick: Math.trunc(Number(r?.endTick ?? r?.end_tick)),
      }))
      .filter((r) => Number.isFinite(r.startTick) && Number.isFinite(r.endTick) && r.startTick >= 0 && r.endTick > r.startTick);
    const chartPath = String(raw.inpaint.chartPath ?? raw.inpaint.chart_path ?? "").trim();
    if (regions.length > 0 && chartPath) {
      inpaint = {
        chartPath: path.resolve(chartPath),
        part: validPart,
        difficulties: difficulties.length ? difficulties : ["expert"],
        regions,
        tries: Math.max(1, Math.min(4, Math.trunc(Number(raw.inpaint.tries ?? 2)) || 2)),
      };
    }
  }

  return {
    presetId,
    nps: normalizeNpsValue(raw.nps),
    knobChords: normalizeKnobValue(raw.knobChords ?? raw.chords),
    knobHopos: normalizeKnobValue(raw.knobHopos ?? raw.hopos),
    knobTaps: normalizeKnobValue(raw.knobTaps ?? raw.taps),
    knobMovement: normalizeKnobValue(raw.knobMovement ?? raw.movement),
    guidanceScale,
    solos: normalizeBool(raw.solos, true),
    forceSolo: normalizeBool(raw.forceSolo ?? raw.force_solo, false),
    cascadeHopo: normalizeBool(raw.cascadeHopo ?? raw.cascade_hopo, false),
    seedMode,
    resolvedSeed,
    parts: orderedParts,
    inpaint,
  };
}

function parseArgs(argv) {
  const args = {
    installOnly: false,
    listModels: false,
    pack: "",
    audio: "",
    out: "",
    models: path.resolve(__dirname, "autochart_models"),
    cache: path.resolve(__dirname, "autochart_cache"),
    hardware: "auto",
    generator: "autochart.fretformer.v3-guitar-onnx",
    title: "Untitled",
    artist: "Suno2CH",
    timeoutSec: 600,
    optionsJsonRaw: "",
    cliOpts: {},
  };
  for (let i = 0; i < argv.length; i += 1) {
    const a = argv[i];
    const next = () => {
      i += 1;
      if (i >= argv.length) throw new Error("Missing value for " + a);
      return argv[i];
    };
    if (a === "--install-only") args.installOnly = true;
    else if (a === "--list-models") args.listModels = true;
    else if (a === "--pack") args.pack = next();
    else if (a === "--audio") args.audio = path.resolve(next());
    else if (a === "--out") args.out = path.resolve(next());
    else if (a === "--models") args.models = path.resolve(next());
    else if (a === "--cache") args.cache = path.resolve(next());
    else if (a === "--hardware") args.hardware = next();
    else if (a === "--generator") args.generator = next();
    else if (a === "--title") args.title = next();
    else if (a === "--artist") args.artist = next();
    else if (a === "--timeout") args.timeoutSec = parseInt(next(), 10);
    else if (a === "--options-json") args.optionsJsonRaw = next();
    else if (a === "--preset") args.cliOpts.presetId = next();
    else if (a === "--nps") args.cliOpts.nps = next();
    else if (a === "--chords") args.cliOpts.chords = next();
    else if (a === "--hopos") args.cliOpts.hopos = next();
    else if (a === "--taps") args.cliOpts.taps = next();
    else if (a === "--movement") args.cliOpts.movement = next();
    else if (a === "--force-solo") args.cliOpts.forceSolo = true;
    else if (a === "--seed-mode") args.cliOpts.seedMode = next();
    else if (a === "--seed") args.cliOpts.seed = next();
    else if (a === "--parts") args.cliOpts.parts = next();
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

function checkModelsOnDisk(modelsDir) {
  const sharedReady = SHARED_F3_FOLDERS.every((f) => fsSync.existsSync(path.join(modelsDir, f, "manifest.json")));
  const parts = {};
  for (const [partName, spec] of Object.entries(PART_SPECS)) {
    const installed =
      fsSync.existsSync(path.join(modelsDir, spec.folder, "manifest.json")) ||
      (partName === "guitar" && fsSync.existsSync(path.join(modelsDir, "manifest.json")));
    parts[partName] = {
      installed: Boolean(installed),
      packId: spec.packId,
      generatorId: spec.generatorId,
      folder: spec.folder,
      ready: Boolean(installed && sharedReady),
    };
  }
  return { sharedReady, parts };
}

async function ensureModels(settings, generatorId, explicitPackId = "") {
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
    (generator.id === "autochart.fretformer.v3-guitar-onnx" && fsSync.existsSync(path.join(settings.modelsFolder, "manifest.json")));
  const sharedReady = SHARED_F3_FOLDERS.every((f) => fsSync.existsSync(path.join(settings.modelsFolder, f, "manifest.json")));

  if (!selectedReady || !sharedReady || (!explicitPackId && (!scan?.generationReady || !scan?.standardPack?.ready))) {
    const packs = (catalog.packs || []).filter((p) => component && p.components?.includes(component.id));
    const packId =
      explicitPackId ||
      (packs.find((p) => p.id === catalog.defaults?.packId) || packs[0])?.id ||
      "fretformer-3-guitar";
    progress(5, "installing", "Downloading Fretformer 3 models (" + packId + ")...");
    let lastReportedPct = -1;
    const install = await assetInstaller.installAssets(rtSettings, {
      packId,
      onProgress: (ev) => {
        if (ev.type === "progress" && Number.isFinite(ev.percent)) {
          const pInt = Math.max(0, Math.min(99, Math.round(ev.percent)));
          if (pInt !== lastReportedPct) {
            lastReportedPct = pInt;
            progress(Math.max(5, Math.min(95, pInt)), "installing", "Downloading " + packId + " (" + pInt + "%)...");
          }
          process.stderr.write("\r[autochart] install " + ev.percent + "% " + (ev.filePath || ev.path || "").slice(0, 80));
        }
      },
    });
    process.stderr.write("\n");
    if (!install?.ok) throw new Error("Fretformer 3 model install failed for " + packId);
    hardware = await hardwareProbe.probeHardware(settings);
    rtSettings = settingsWithHardware(settings, hardware);
    scan = await modelManager.scanModelSetup({ settings: rtSettings, manifest });
  }
  return { manifest, generator, hardware, settings: rtSettings, scan };
}

async function buildGenSettings(generator, difficulty, opts, part = "guitar") {
  const modUrl = pathToFileURL(path.join(RUNTIME_ROOT, "src", "data", "generationSettings.js")).href;
  const mod = await import(modUrl);
  let controls = mod.controlsForGenerationPreset(opts.presetId, { ...mod.DEFAULT_GENERATION_CONTROLS });
  controls = {
    ...controls,
    difficulty,
    seedMode: "fixed",
    seed: String(opts.resolvedSeed),
  };
  if (part === "guitar" || part === "bass") {
    controls = {
      ...controls,
      nps: scaleNpsForDifficulty(opts.nps, difficulty),
      knobChords: opts.knobChords,
      knobHopos: opts.knobHopos,
      knobTaps: opts.knobTaps,
      knobMovement: opts.knobMovement,
      guidanceScale: opts.guidanceScale,
      solos: opts.solos,
      forceSolo: opts.forceSolo,
    };
  }
  return mod.buildGenerationSettings({ generatorId: generator.id, controls, generator, part }).generation;
}

function extractSection(chartText, sectionName) {
  const re = new RegExp("\\[" + sectionName + "\\]\\s*\\{([\\s\\S]*?)\\}", "m");
  const m = chartText.match(re);
  return m ? m[1] : null;
}

function replaceChartSection(chartText, sectionName, newBody) {
  const re = new RegExp("(\\[" + sectionName + "\\]\\s*\\{)[\\s\\S]*?(\\})", "m");
  const block = "  " + newBody.trim().replace(/\n+/g, "\n  ");
  const formatted = newBody.trim() ? "\n" + newBody.trim() + "\n" : "\n";
  if (re.test(chartText)) {
    return chartText.replace(re, "$1" + formatted + "$2");
  }
  return chartText.replace(/\s*$/, "") + "\n[" + sectionName + "]\n{" + formatted + "}\n";
}

function ensureStarPowerPhrases(trackText, fallbackTrackText = "") {
  const lines = String(trackText || "").split(/\r?\n/).map((l) => l.trim()).filter(Boolean);
  const noteTicks = [];
  let hasSp = false;
  for (const line of lines) {
    const m = line.match(/^(\d+)\s*=\s*([NS])\s+(\d+)\s+(\d+)$/);
    if (!m) continue;
    if (m[2] === "S" && Number(m[3]) === 2 && Number(m[4]) > 0) hasSp = true;
    if (m[2] === "N" && Number(m[3]) >= 0 && Number(m[3]) <= 4) noteTicks.push(Number(m[1]));
  }
  if (hasSp || noteTicks.length === 0) return trackText;

  const addedSp = [];
  if (fallbackTrackText) {
    for (const raw of String(fallbackTrackText).split(/\r?\n/)) {
      const l = raw.trim();
      if (/^\d+\s*=\s*S\s+2\s+\d+$/.test(l)) addedSp.push(l);
    }
  }
  if (addedSp.length === 0) {
    noteTicks.sort((a, b) => a - b);
    const startIdx = Math.min(noteTicks.length - 1, Math.floor(noteTicks.length * 0.25));
    const startTk = noteTicks[startIdx];
    const endIdx = Math.min(noteTicks.length - 1, startIdx + Math.max(4, Math.floor(noteTicks.length * 0.15)));
    const lenTk = Math.max(192, noteTicks[endIdx] - startTk);
    addedSp.push(startTk + " = S 2 " + lenTk);
  }

  const combined = [...lines, ...addedSp].map((line, idx) => {
    const m = line.match(/^(\d+)\s*=/);
    const isNote = /^(\d+)\s*=\s*N\s+/.test(line);
    return { tick: m ? parseInt(m[1], 10) : 0, ord: isNote ? 0 : 1, idx, line };
  });
  combined.sort((a, b) => a.tick - b.tick || a.ord - b.ord || a.idx - b.idx);
  return combined.map((c) => "  " + c.line).join("\n");
}

/**
 * Remap any open notes (N 7 <len>) to Green fret (N 0 <len>) and deduplicate
 * per-tick fret entries so Clone Hero / validate_chart.py sees 0 open notes
 * and 0 duplicate frets.
 */
function sanitizeTrackBody(body, sectionName = "ExpertSingle", opts = {}) {
  const maxFret = DIFF_MAX_FRET[sectionName] ?? 4;
  const isGuitarLike = sectionName.endsWith("Single") || sectionName.endsWith("DoubleBass");
  const cascadeHopo = Boolean(opts && opts.cascadeHopo) && isGuitarLike;
  const hopoKnobNum = Number.parseFloat(String(opts && opts.knobHopos !== undefined ? opts.knobHopos : "auto"));
  const autoHopoRuns = (cascadeHopo || (Number.isFinite(hopoKnobNum) && hopoKnobNum >= 4)) &&
    (sectionName === "ExpertSingle" || sectionName === "HardSingle" || sectionName === "ExpertDoubleBass");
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
  let prevSingleFret = null;
  let prevOrigSingleFret = null;
  let prevPrevSingleFret = null;
  let prevSingleTick = -999999;
  let cascadeDir = 1;
  let runLen = 0;
  for (const tk of sortedTicks) {
    const fmap = notesByTick.get(tk);
    if (fmap) {
      const frets = [...fmap.keys()].sort((a, b) => a - b);
      const playFrets = frets.filter((f) => f >= 0 && f <= 4);
      let modFrets = frets.filter((f) => f === 5 || f === 6);
      const maxOrigSustain = playFrets.reduce((mx, f) => Math.max(mx, fmap.get(f) || 0), 0);
      let kept = clampChordToAllowed(playFrets, maxFret);
      const dt = tk - prevSingleTick;
      const naturalHopoMaxDt = 65; // Clone Hero / Moonscraper native HOPO threshold at Resolution=192
      const origSingleFret = kept.length === 1 ? kept[0] : null;
      let wasMovedFromRepeat = false;
      const origHadForce = modFrets.includes(5);
      const origIsTap = modFrets.includes(6);
      const isGuitarSingle = isGuitarLike && kept.length === 1 && (sectionName === "ExpertSingle" || sectionName === "HardSingle");
      if (isGuitarSingle && prevSingleFret !== null && dt <= 96) {
        let curFret = kept[0];
        const origFret = curFret;
        const rawJump = curFret - prevSingleFret;
        // Rule 1: Smooth fast 3-4 fret teleport jumps into natural, playable rainfall steps.
        if (Math.abs(rawJump) >= 3 && maxFret >= 2) {
          const dir = rawJump > 0 ? 1 : -1;
          const stepSize = dt <= naturalHopoMaxDt ? 1 : 2;
          curFret = Math.max(0, Math.min(maxFret, prevSingleFret + dir * stepSize));
          kept = [curFret];
        } else if (curFret === prevSingleFret && (cascadeHopo || ((origHadForce || origIsTap) && dt <= naturalHopoMaxDt)) && maxFret >= 1) {
          // Rule 2: Break awkward fast same-fret double-HOPOs/taps into clean diagonal sweeps.
          const isFastForcedHopo = origHadForce && !origIsTap;
          const isFastTap = origIsTap;
          const isFastUnflagged = !origHadForce && !origIsTap && dt <= naturalHopoMaxDt;
          if (isFastForcedHopo || isFastTap || isFastUnflagged) {
            let nextFret = curFret + cascadeDir;
            if (nextFret > maxFret || nextFret < 0) {
              cascadeDir = -cascadeDir;
              nextFret = curFret + cascadeDir;
            }
            if (dt > 64 && prevPrevSingleFret !== null && nextFret === prevPrevSingleFret) {
              const altDir = -cascadeDir;
              const altFret = curFret + altDir;
              if (altFret >= 0 && altFret <= maxFret) {
                cascadeDir = altDir;
                nextFret = altFret;
              }
            }
            curFret = Math.max(0, Math.min(maxFret, nextFret));
            kept = [curFret];
            wasMovedFromRepeat = curFret !== origFret;
          }
        }
        if (prevSingleFret !== null && curFret !== prevSingleFret) {
          cascadeDir = curFret > prevSingleFret ? 1 : -1;
        }
        if (kept[0] !== origFret) {
          const origLen = fmap.get(origFret) || maxOrigSustain || 0;
          fmap.delete(origFret);
          fmap.set(kept[0], origLen);
        }
      }
      // In .chart format, N 5 is a FORCE TOGGLE (not "always HOPO"):
      //   different fret & dt <= 65 ticks -> ALREADY a natural HOPO (N 5 would flip it to a STRUM!).
      //   Rule 3: Strip N 5 on fast different-fret notes inside runs (prevents surprise mid-run
      //   forced-strum combo breaks), and whenever a same-fret forced HOPO became different-fret.
      const wasSameFretForcedHopo =
        prevOrigSingleFret !== null && origSingleFret === prevOrigSingleFret && origHadForce && !origIsTap && dt <= naturalHopoMaxDt;
      const inFastRun = isGuitarSingle && prevSingleFret !== null && kept[0] !== prevSingleFret && dt <= naturalHopoMaxDt && (runLen >= 1 || wasMovedFromRepeat || wasSameFretForcedHopo);
      if (origHadForce && !origIsTap && kept.length === 1 && prevSingleFret !== null && kept[0] !== prevSingleFret && dt <= naturalHopoMaxDt && (inFastRun || wasMovedFromRepeat || wasSameFretForcedHopo)) {
        modFrets = modFrets.filter((m) => m !== 5);
        fmap.delete(5);
      }
      // Track fast single-note phrases and promote notes 3..N of tight melodic runs to HOPO.
      if (kept.length === 1) {
        const curFret = kept[0];
        const fretStep = prevSingleFret !== null ? Math.abs(curFret - prevSingleFret) : 99;
        const isNowNaturalHopo = prevSingleFret !== null && curFret !== prevSingleFret && dt <= naturalHopoMaxDt;
        if (prevSingleFret !== null && dt <= 128) {
          runLen += 1;
          if (
            autoHopoRuns &&
            runLen >= 3 &&
            curFret !== prevSingleFret &&
            fretStep <= 2 &&
            !isNowNaturalHopo &&
            !modFrets.includes(5) &&
            !modFrets.includes(6)
          ) {
            // Only add N 5 toggle when the note is NOT already a natural HOPO (dt > 65 ticks).
            modFrets.push(5);
            fmap.set(5, 0);
          }
        } else {
          runLen = 1;
        }
        prevPrevSingleFret = prevSingleFret;
        prevSingleFret = curFret;
        prevOrigSingleFret = origSingleFret;
        prevSingleTick = tk;
      } else {
        prevPrevSingleFret = null;
        prevSingleFret = null;
        prevOrigSingleFret = null;
        prevSingleTick = -999999;
        runLen = 0;
      }
      if (kept.length > 0) eventCount += 1;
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

function countTrackNoteEvents(body) {
  const ticks = new Set();
  for (const raw of String(body || "").split(/\r?\n/)) {
    const m = raw.trim().match(/^(\d+)\s*=\s*N\s+(\d+)\s+\d+$/);
    if (!m) continue;
    const code = parseInt(m[2], 10);
    if ((code >= 0 && code <= 4) || code === 32) ticks.add(m[1]);
  }
  return ticks.size;
}

async function retimeBodyIfNeeded(bodyText, srcChartText, targetChartText, partTracksMod) {
  if (!partTracksMod || !srcChartText || !targetChartText) return bodyText;
  const from = partTracksMod.chartTiming(srcChartText);
  const to = partTracksMod.chartTiming(targetChartText);
  if (from.key === to.key && from.offsetMs === to.offsetMs) return bodyText;
  const shiftMs = from.offsetMs - to.offsetMs;
  const at = (tick) => partTracksMod.msToTick(to, partTracksMod.tickToMs(from, tick) + shiftMs);
  const out = [];
  for (const raw of bodyText.split(/\r?\n/)) {
    const m = raw.match(/^(\s*)(\d+)(\s*=\s*)([A-Za-z]+)(.*)$/);
    if (!m) {
      if (raw.trim()) out.push(raw);
      continue;
    }
    const [, indent, tkTxt, eq, kind, rest] = m;
    const tk = Number(tkTxt);
    const exact = at(tk);
    if (exact < -0.5) continue;
    const nextTk = Math.max(0, Math.round(exact));
    let value = rest;
    const lenMatch = (kind === "N" || kind === "S") && rest.match(/^(\s+\d+\s+)(\d+)(.*)$/);
    if (lenMatch && Number(lenMatch[2]) > 0) {
      const endTk = Math.round(at(tk + Number(lenMatch[2])));
      value = lenMatch[1] + Math.max(kind === "S" ? 1 : 0, endTk - nextTk) + lenMatch[3];
    }
    out.push(indent + nextTk + eq + kind + value);
  }
  return out.join("\n");
}

function spliceVocalLyricsIntoEvents(chartText, vocalsReport, partTracksMod) {
  if (!vocalsReport || !Array.isArray(vocalsReport.lines) || !vocalsReport.lines.length) {
    return chartText;
  }
  const line = vocalsReport.lines.find((l) => l.id === "lead") || vocalsReport.lines[0];
  if (!line || !Array.isArray(line.notes) || line.notes.length === 0) return chartText;

  const fromRes = Number(vocalsReport.resolution) || 192;
  const fromTempos = ((vocalsReport.sync && vocalsReport.sync.bpms) || [])
    .filter((b) => Number(b.bpm) > 0)
    .map((b) => ({ tick: Number(b.tick) || 0, value: Math.round(Number(b.bpm) * 1000) }));
  const fromTiming = partTracksMod.tempoTiming(fromRes, fromTempos, (Number(vocalsReport.offset) || 0) * 1000);
  const toTiming = partTracksMod.chartTiming(chartText);
  const shiftMs = fromTiming.offsetMs - toTiming.offsetMs;
  const atTick = (tk) => Math.max(0, Math.round(partTracksMod.msToTick(toTiming, partTracksMod.tickToMs(fromTiming, tk) + shiftMs)));

  const fresh = [];
  for (const ph of line.phrases || []) {
    const startTk = atTick(ph[0]);
    const endTk = Math.max(startTk + 1, atTick(ph[0] + Math.max(1, ph[1])));
    fresh.push({ tick: startTk, ord: 1, line: `  ${startTk} = E "phrase_start"` });
    fresh.push({ tick: endTk, ord: 0, line: `  ${endTk} = E "phrase_end"` });
  }
  for (const note of line.notes) {
    const lyric = String(note[3] ?? "").trim();
    if (!lyric || lyric === "+") continue;
    const tk = atTick(note[0]);
    fresh.push({ tick: tk, ord: 2, line: `  ${tk} = E "lyric ${lyric.replace(/"/g, "'")}"` });
  }
  if (!fresh.length) return chartText;

  const existingEv = extractSection(chartText, "Events") || "";
  const kept = existingEv
    .split(/\r?\n/)
    .map((l) => l.trim())
    .filter((l) => l && !/^\d+\s*=\s*E\s+"?(?:lyric\s|phrase_start|phrase_end)/i.test(l))
    .map((l, idx) => {
      const m = l.match(/^(\d+)\s*=/);
      return { tick: m ? parseInt(m[1], 10) : 0, ord: 3, idx, line: "  " + l };
    });

  const merged = [...kept, ...fresh.map((e, i) => ({ ...e, idx: i }))].sort(
    (a, b) => a.tick - b.tick || a.ord - b.ord || a.idx - b.idx
  );
  return replaceChartSection(chartText, "Events", merged.map((m) => m.line).join("\n"));
}

async function runOneDifficulty(userData, settings, generator, args, opts, part, difficulty, pctBase, pctSpan, inpaintPayload = null) {
  const genSettings = await buildGenSettings(generator, difficulty, opts, part);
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
        progress(pct, payload.stage || difficulty, "[" + part + " · " + difficulty + "] " + (payload.stage || "working") + " (" + lastDevice + ")");
      }
    },
  };

  let timer = null;
  const result = await new Promise((resolve, reject) => {
    timer = setTimeout(() => {
      engineManager.cancelJob(jobId, sender);
      reject(new Error("Autochart timed out on " + part + " " + difficulty));
    }, args.timeoutSec * 1000);
    engineManager
      .generateChart(
        userData,
        sender,
        {
          jobId,
          generatorId: generator.id,
          part,
          audio: {
            path: args.audio,
            name: path.basename(args.audio),
            mime: mimeForAudio(args.audio),
          },
          difficulty,
          style: "default",
          intensity: 0.5,
          generation: genSettings,
          ...(inpaintPayload ? { inpaint: inpaintPayload } : {}),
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

async function loadRunOptions(args) {
  let parsed = {};
  if (args.optionsJsonRaw) {
    if (fsSync.existsSync(args.optionsJsonRaw)) {
      const rawText = await fs.readFile(args.optionsJsonRaw, "utf8");
      parsed = JSON.parse(rawText);
    } else {
      parsed = JSON.parse(args.optionsJsonRaw);
    }
  }
  return normalizeRunOptions({ ...parsed, ...args.cliOpts });
}

async function main() {
  loadRuntime();
  const t0 = Date.now();
  const args = parseArgs(process.argv.slice(2));
  await fs.mkdir(args.models, { recursive: true });
  await fs.mkdir(args.cache, { recursive: true });

  if (args.listModels) {
    const info = checkModelsOnDisk(args.models);
    process.stdout.write("RESULT_JSON:" + JSON.stringify({ ok: true, mode: "list-models", modelsFolder: args.models, ...info }) + "\n");
    return;
  }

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

  if (args.installOnly) {
    const packIds = args.pack
      ? args.pack.split(",").map((s) => s.trim()).filter(Boolean)
      : ["fretformer-3-guitar"];
    let lastHw = "cpu";
    const installed = [];
    for (const packId of packIds) {
      const spec = Object.values(PART_SPECS).find((p) => p.packId === packId);
      const genId = spec ? spec.generatorId : args.generator;
      const ensured = await ensureModels(baseSettings, genId, packId);
      lastHw = ensured.hardware.effectiveHardwareMode || ensured.hardware.selectedMode || "cpu";
      installed.push(packId);
    }
    const out = {
      ok: true,
      mode: "install-only",
      installedPacks: installed,
      modelsFolder: args.models,
      hardware: lastHw,
      elapsedSec: Number(((Date.now() - t0) / 1000).toFixed(2)),
    };
    progress(100, "done", "Installed " + installed.join(", "));
    process.stdout.write("RESULT_JSON:" + JSON.stringify(out) + "\n");
    return;
  }

  if (!args.audio || !args.out) {
    throw new Error("--audio and --out are required unless --install-only or --list-models is set");
  }

  const opts = await loadRunOptions(args);

  // ---- Mode: Section / Bar Inpainting ----
  if (opts.inpaint) {
    const ip = opts.inpaint;
    const spec = PART_SPECS[ip.part] || PART_SPECS.guitar;
    const { generator, hardware, settings } = await ensureModels(baseSettings, spec.generatorId);
    let currentChart = await fs.readFile(ip.chartPath, "utf8");
    const knobs = {};
    for (const [kName, kVal] of [
      ["chords", opts.knobChords],
      ["hopos", opts.knobHopos],
      ["taps", opts.knobTaps],
      ["movement", opts.knobMovement],
    ]) {
      if (kVal !== "auto") knobs[kName] = parseInt(kVal, 10);
    }

    let usedDevice = hardware.effectiveHardwareMode || "cpu";
    const updatedSections = [];
    const total = ip.difficulties.length;
    for (let i = 0; i < total; i += 1) {
      const diff = ip.difficulties[i];
      const secName = diff[0].toUpperCase() + diff.slice(1) + spec.suffix;
      const pBase = Math.round(10 + (80 * i) / total);
      const pSpan = Math.round(80 / total);
      progress(pBase, "inpainting", "Regenerating " + ip.part + " (" + diff + ") bars...");
      const inpaintPayload = {
        chartText: currentChart,
        difficulty: diff,
        regions: ip.regions,
        knobs,
        tries: ip.tries,
        seed: opts.resolvedSeed,
      };
      const r = await runOneDifficulty(userDataDir, settings, generator, args, opts, ip.part, diff, pBase, pSpan, inpaintPayload);
      usedDevice = r.device || usedDevice;
      const rawBody = extractSection(r.chartText, secName);
      if (!rawBody) throw new Error("Inpaint output missing [" + secName + "]");
      if (ip.part === "guitar" || ip.part === "bass") {
        const cleaned = sanitizeTrackBody(rawBody, secName, opts);
        const withSp = ensureStarPowerPhrases(cleaned.text, extractSection(currentChart, secName) || "");
        currentChart = replaceChartSection(currentChart, secName, withSp);
      } else {
        currentChart = replaceChartSection(currentChart, secName, rawBody);
      }
      updatedSections.push(secName);
    }

    await fs.mkdir(path.dirname(args.out), { recursive: true });
    await fs.writeFile(args.out, currentChart, "utf8");
    const out = {
      ok: true,
      mode: "inpaint",
      engine: "autochart-v3-fretformer3",
      part: ip.part,
      updatedSections,
      usedSeed: opts.resolvedSeed,
      device: usedDevice,
      chartPath: args.out,
      elapsedSec: Number(((Date.now() - t0) / 1000).toFixed(2)),
    };
    progress(96, "chart", "Regenerated " + updatedSections.join(", ") + "!");
    process.stdout.write("RESULT_JSON:" + JSON.stringify(out) + "\n");
    return;
  }

  // ---- Mode: Full Chart Generation (Guitar + optional Bass / Drums / Vocals) ----
  const partTracksMod = await import(pathToFileURL(path.join(RUNTIME_ROOT, "shared", "partTracks.js")).href);
  const { generator: gGen, hardware, settings: gSettings } = await ensureModels(baseSettings, PART_SPECS.guitar.generatorId);

  const wantBass = opts.parts.includes("bass");
  const wantDrums = opts.parts.includes("drums");
  const wantVocals = opts.parts.includes("vocals");
  const extraPartsCount = (wantBass ? 1 : 0) + (wantDrums ? 1 : 0) + (wantVocals ? 1 : 0);
  const guitarSpan = extraPartsCount === 0 ? 77 : 48;

  const tracks = {};
  const counts = {};
  let expertChart = "";
  let usedDevice = hardware.effectiveHardwareMode || "cpu";

  for (const [diff, diffCap, relStart, relSpan] of DIFF_ORDER) {
    const secName = diffCap + "Single";
    const pBase = Math.round(15 + guitarSpan * relStart);
    const pSpan = Math.max(5, Math.round(guitarSpan * relSpan));
    progress(pBase, "transcribing", "Fretformer 3 charting guitar " + diff + "...");
    const r = await runOneDifficulty(userDataDir, gSettings, gGen, args, opts, "guitar", diff, pBase, pSpan);
    usedDevice = r.device || usedDevice;
    if (diff === "expert") expertChart = r.chartText;
    const rawBody = extractSection(r.chartText, secName);
    if (!rawBody) throw new Error("Missing [" + secName + "] in Fretformer 3 output for " + diff);
    const cleaned = sanitizeTrackBody(rawBody, secName, opts);
    tracks[secName] = ensureStarPowerPhrases(cleaned.text, tracks.ExpertSingle || "");
    counts[secName] = cleaned.eventCount;
  }

  const songSec = extractSection(expertChart, "Song") || "";
  const syncSec = extractSection(expertChart, "SyncTrack") || "";
  const evSec = extractSection(expertChart, "Events") || "";

  const bpms = [...syncSec.matchAll(/=\s*B\s+(\d+)/g)].map((m) => parseInt(m[1], 10) / 1000.0).sort((a, b) => a - b);
  const medBpm = bpms.length ? Number(bpms[Math.floor(bpms.length / 2)].toFixed(2)) : 120.0;

  let merged = [
    "[Song]", "{", songSec.trim(), "}",
    "[SyncTrack]", "{", syncSec.trim(), "}",
    "[Events]", "{", evSec.trim(), "}",
    "[ExpertSingle]", "{", tracks.ExpertSingle, "}",
    "[HardSingle]", "{", tracks.HardSingle, "}",
    "[MediumSingle]", "{", tracks.MediumSingle, "}",
    "[EasySingle]", "{", tracks.EasySingle, "}",
    "",
  ].join("\n");

  const extraSections = [];
  let cursor = 15 + guitarSpan;
  const extraSlice = extraPartsCount > 0 ? Math.floor((92 - cursor) / extraPartsCount) : 0;
  const completedParts = ["guitar"];

  if (wantBass) {
    const { generator: bGen, settings: bSettings } = await ensureModels(baseSettings, PART_SPECS.bass.generatorId);
    let expertBassText = "";
    for (const [diff, diffCap, relStart, relSpan] of DIFF_ORDER) {
      const secName = diffCap + "DoubleBass";
      const pBase = Math.round(cursor + extraSlice * relStart);
      const pSpan = Math.max(2, Math.round(extraSlice * relSpan));
      progress(pBase, "transcribing", "Fretformer 3 charting bass " + diff + "...");
      const r = await runOneDifficulty(userDataDir, bSettings, bGen, args, opts, "bass", diff, pBase, pSpan);
      const rawBody = extractSection(r.chartText, secName);
      if (!rawBody) continue;
      const retimed = await retimeBodyIfNeeded(rawBody, r.chartText, merged, partTracksMod);
      const cleaned = sanitizeTrackBody(retimed, diffCap + "Single", opts);
      const withSp = ensureStarPowerPhrases(cleaned.text, expertBassText || tracks.ExpertSingle);
      if (diff === "expert") expertBassText = withSp;
      extraSections.push("[" + secName + "]\n{\n" + withSp + "\n}");
      counts[secName] = cleaned.eventCount;
    }
    completedParts.push("bass");
    cursor += extraSlice;
  }

  if (wantDrums) {
    const { generator: dGen, settings: dSettings } = await ensureModels(baseSettings, PART_SPECS.drums.generatorId);
    for (const [diff, diffCap, relStart, relSpan] of DIFF_ORDER) {
      const secName = diffCap + "Drums";
      const pBase = Math.round(cursor + extraSlice * relStart);
      const pSpan = Math.max(2, Math.round(extraSlice * relSpan));
      progress(pBase, "transcribing", "Fretformer 3 charting Pro Drums " + diff + "...");
      const r = await runOneDifficulty(userDataDir, dSettings, dGen, args, opts, "drums", diff, pBase, pSpan);
      const rawBody = extractSection(r.chartText, secName);
      if (!rawBody) continue;
      // Preserve Pro Drums cymbal markers (66/67/68), double-kick (32), rolls & fills untouched!
      const retimed = await retimeBodyIfNeeded(rawBody, r.chartText, merged, partTracksMod);
      extraSections.push("[" + secName + "]\n{\n" + retimed.trim() + "\n}");
      counts[secName] = countTrackNoteEvents(retimed);
    }
    completedParts.push("drums");
    cursor += extraSlice;
  }

  if (extraSections.length) {
    merged = merged.replace(/\s*$/, "") + "\n" + extraSections.join("\n") + "\n";
  }

  if (wantVocals) {
    const { generator: vGen, settings: vSettings } = await ensureModels(baseSettings, PART_SPECS.vocals.generatorId);
    progress(Math.round(cursor), "transcribing", "Fretformer 3 transcribing vocals & lyrics...");
    const r = await runOneDifficulty(userDataDir, vSettings, vGen, args, opts, "vocals", "expert", Math.round(cursor), Math.max(4, extraSlice));
    const vocalsReport = r.result?.report?.vocals || null;
    if (vocalsReport) {
      merged = spliceVocalLyricsIntoEvents(merged, vocalsReport, partTracksMod);
      completedParts.push("vocals");
    }
  }

  await fs.mkdir(path.dirname(args.out), { recursive: true });
  await fs.writeFile(args.out, merged, "utf8");

  const out = {
    ok: true,
    engine: "autochart-v3-fretformer3",
    generator: gGen.id,
    device: usedDevice,
    bpm: medBpm,
    counts,
    parts: completedParts,
    usedSeed: opts.resolvedSeed,
    presetId: opts.presetId,
    chartPath: args.out,
    elapsedSec: Number(((Date.now() - t0) / 1000).toFixed(2)),
  };
  progress(96, "chart", "Fretformer 3 finished " + completedParts.join(", ") + " (0 open notes)!");
  process.stdout.write("RESULT_JSON:" + JSON.stringify(out) + "\n");
}

if (require.main === module) {
  main().catch((err) => {
    console.error("[autochart_runner] ERROR:", err?.stack || err);
    process.exit(1);
  });
} else {
  module.exports = {
    sanitizeTrackBody,
    clampChordToAllowed,
    ALLOWED_CHORD_KEYS,
    DIFF_MAX_FRET,
    normalizeRunOptions,
    scaleNpsForDifficulty,
    ensureStarPowerPhrases,
    replaceChartSection,
    extractSection,
  };
}
