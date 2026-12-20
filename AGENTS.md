# AGENTS.md — Guide for AI agents working on this repo

Read this before editing. It applies to any coding agent (Gemini, Antigravity, Cursor, Claude, etc.).

## What this is
**Clone Hero Command Center** (Android app + Windows PC bridge daemon) and **Suno2CH v3**
(phone-driven, local-GPU auto-charting of Suno links / MP3s into Clone Hero songs, synced to 3 devices).

## Architecture
\`\`\`
 Android phone                                   Windows PC(s)
┌──────────────────────────┐   HTTP :18770   ┌──────────────────────────────┐
│ Command Center app       │ ───────────────▶│ pc-daemon/ch_bridge_server.py│
│  - 1-tap launch          │                 │  launch CH, controller bridge│
│  - Suno2CH Studio        │── /suno/* ─────▶│  calibration, sync bundles   │
│  - sync / calibration    │   (proxy)       │  reverse proxy ──┐           │
└──────────────────────────┘                 └──────────────────┼───────────┘
 Phone browser ── :18771 ─────────────────────────────────────┐│
┌──────────────────────────┐                 ┌────────────────▼▼───────────┐
│ suno2ch/mobile_ui.html   │ ───────────────▶│ suno2ch/phone_server.py     │
└──────────────────────────┘                 │  FastAPI, jobs, 3-dev sync  │
                                             └──────────────┬──────────────┘
                                                            ▼
                                             suno2ch/suno2ch.py
                                               ├─ fetch Suno audio / accept upload
                                               ├─ stems (Demucs) + guitar.ogg
                                               ├─ node autochart_runner.cjs
                                               │    └─ autochart_runtime (Fretformer 3, onnxruntime-node, GPU)
                                               │    └─ fallback: built-in Python 5-fret charter
                                               ├─ N 7 → N 0 remap, write song.ini / notes.chart
                                               └─ validate_chart.py
                                                            ▼
                                   Songs/Suno Originals/<Artist - Title>/  ──sync──▶ Desktop · Laptop · Phone
\`\`\`

## Ports
| Port | Service | Notes |
|---|---|---|
| **18770** | PC Bridge daemon (\`pc-daemon/ch_bridge_server.py\`) | \`/suno/*\` is proxied to 18771 |
| **18771** | Suno2CH server (\`suno2ch/phone_server.py\`) | override with \`SUNO2CH_PORT\` |
| 5555 | adb over TCP on the phone | address is user-configured |

## Where to edit
| Area | Files |
|---|---|
| Android UI / flows | \`android-app/app/src/main/java/com/magno/chbridge/MainActivity.kt\` |
| Android HTTP client + sync | \`android-app/app/src/main/java/com/magno/chbridge/BridgeApi.kt\` |
| Android Suno2CH Studio section | \`android-app/app/src/main/java/com/magno/chbridge/SunoCh.kt\` |
| Android 2D Highway Preview, A/B Compare & Sparkline | \`android-app/app/src/main/java/com/magno/chbridge/ChartPreviewSheet.kt\` |
| Android build config | \`android-app/app/build.gradle.kts\`, \`android-app/settings.gradle.kts\` |
| PC daemon endpoints, sync, proxy | \`pc-daemon/ch_bridge_server.py\` |
| PC setup / auto-start | \`pc-daemon/setup_pc_clonehero.py\`, \`pc-daemon/Start_CH_Bridge_Daemon.vbs\` |
| Conversion pipeline / charter / v3 runner call | \`suno2ch/suno2ch.py\` |
| Phone server, jobs, 3-device sync | \`suno2ch/phone_server.py\` |
| Phone web UI | \`suno2ch/mobile_ui.html\` |
| Chart validation rules | \`suno2ch/validate_chart.py\` |
| Chart preview JSON parser (ms, bars, lyrics, drums, 80-bin density) | \`suno2ch/chart_inspector.py\` |
| Non-destructive \`.takes/\` draft store (A/B Compare, undo) | \`suno2ch/takes_store.py\` |
| Headless Fretformer 3 runner + open-note remap + inpaint | \`suno2ch/autochart_runner.cjs\` |
| Upstream Autochart engine (avoid edits unless necessary) | \`suno2ch/autochart_runtime/\` |
| Advert | \`advert/ad.html\` (defines \`window.render(t)\`), \`advert/clone_hero_command_center_ad.mp4\` |

## Golden rules
1. **5-fret Guitar Hero style only** (frets 0–4). Guitar track only.
2. **Zero open notes.** Any \`N 7\` must be remapped to \`N 0\` (Green) — see \`autochart_runner.cjs\`.
3. Only playable 2- and 3-note chords; all four difficulties (Easy/Medium/Hard/Expert) must be written.
4. Run \`validate_chart.py\` on every generated song folder before calling it good.
5. **Never commit personal data**: no real IPs (LAN or Tailscale), hostnames, Windows usernames,
   emails, adb serials, tokens or passwords. Use placeholders (\`<YOUR_PC_IP>\`), env vars, or a git-ignored \`config.json\`.
6. **Never commit** APKs, Clone Hero game binaries, song packs, audio files, model weights (\`.onnx\`),
   \`node_modules/\`, build output, score/profile data, zips or backups.
7. Keep Autochart / Fretformer 3 attribution and license files (\`licenses/\`, \`autochart_runtime/engine/licenses/\`).
   Fretformer 3 weights are non-commercial.
8. Charting is done by the local engine, not by an LLM writing notes.
9. Do not change ports 18770 / 18771 without updating the app, daemon proxy, installer and docs together.

## Build & test
\`\`\`bash
# Android (JDK 17+, Android SDK 36)
cd android-app && ./gradlew assembleDebug
# output: android-app/app/build/outputs/apk/debug/app-debug.apk

# PC daemon unit test (settings.ini offset parsing)
python pc-daemon/test_ch_bridge.py

# Python syntax check
python -m py_compile pc-daemon/ch_bridge_server.py suno2ch/suno2ch.py suno2ch/phone_server.py suno2ch/validate_chart.py suno2ch/chart_inspector.py suno2ch/takes_store.py
node --check suno2ch/autochart_runner.cjs

# Chart validation
python suno2ch/validate_chart.py "<song_dir>"     # prints JSON; non-zero exit / errors on open notes etc.

# Privacy scan before every commit (must print nothing)
rg -n -i "100\\.(6[4-9]|[7-9][0-9]|1[01][0-9]|12[0-7])\\.|C:\\\\Users\\\\|@[a-z]*mail\.|BEGIN .*PRIVATE KEY" .
\`\`\`

## Configuration
See \`config.example.json\`. \`phone_server.py\` reads \`CHCC_CONFIG\`, then
\`~/CloneHeroBridge/config.json\`, then \`./config.json\`; env vars \`SUNO2CH_DESKTOP_TS\`,
\`SUNO2CH_MSI_TS\`, \`SUNO2CH_PHONE_SERIAL\`, \`SUNO2CH_ROLE\` override it. The daemon reads \`CH_BRIDGE_PHONE\`.
The Android app stores addresses in its Settings screen.
