# Architecture

## Components
- **android-app** — Kotlin / Jetpack Compose app ("Clone Hero Bridge" launcher label, v2.3.0). Talks HTTP to the
  bridge daemon on each PC. Holds the Suno2CH Studio UI and 3-device sync controls.
- **pc-daemon** — Python stdlib \`ThreadingHTTPServer\` on \`0.0.0.0:18770\`. Launches Clone Hero, drives the
  controller bridge (WiitarThing, scrcpy \`--gamepad=uhid\`, adb), reads/writes calibration offsets in
  \`settings.ini\`, exports/imports sync bundles with backups, and proxies \`/suno/*\` to \`127.0.0.1:18771\`.
- **suno2ch** — FastAPI server on \`0.0.0.0:18771\` plus the conversion pipeline. Jobs run one at a time; progress
  is polled by the UI. Finished folders are pushed to the peer PC (via its \`/suno/api/songs/import\`) and to the
  phone over adb.

## Suno2CH v3 pipeline
1. Input: Suno song URL/UUID, playlist URL, or uploaded audio.
2. Decode to WAV (ffmpeg), separate stems (Demucs) and render \`guitar.ogg\`.
3. If Node.js, \`autochart_runner.cjs\` and \`autochart_runtime/node_modules/onnxruntime-node\` are present:
   run Fretformer 3 (\`autochart.fretformer.v3-guitar-onnx\`) headless. Otherwise use the built-in Python
   5-fret charter.
4. Post-process: remap open notes \`N 7\` → \`N 0\`, enforce chord rules, write all four difficulties.
5. Write \`notes.chart\`, \`song.ini\`, \`song.ogg\`, cover art; run validation.
6. Sync to Desktop, gaming laptop and phone.

## Roles
Each PC decides its role: \`SUNO2CH_ROLE=desktop|msi\`, else "msi" if the hostname contains "msi", else "desktop".
The peer address comes from \`config.json\` (\`peers.desktop\` / \`peers.laptop\`) or env vars. If no peer is
configured, peer sync is skipped and local + phone sync still run.

## Chart rules
5-fret GH style (0–4), zero open notes, playable chords only, Easy/Medium/Hard/Expert.
