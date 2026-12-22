# Clone Hero Command Center + Suno2CH v3

<p align="center">
  <a href="https://github.com/alphasine/clone-hero-command-center/releases/latest"><img src="https://img.shields.io/github/v/release/alphasine/clone-hero-command-center?label=Release&color=6D28D9&style=flat-square" alt="Latest Release" /></a>
  <img src="https://img.shields.io/badge/Platform-Windows%20%2B%20Android-0EA5E9?style=flat-square" alt="Windows and Android" />
  <img src="https://img.shields.io/badge/Engine-Fretformer%203%20(GPU)-22C55E?style=flat-square" alt="Fretformer 3 GPU" />
  <img src="https://img.shields.io/badge/License-MIT%20%2B%20AGPL--3.0-64748B?style=flat-square" alt="License" />
</p>

**One-tap rhythm gaming. Any beat. Any screen.**

Paste a Suno link (or drop an MP3) from your Android phone or mobile browser. Your own PC's GPU auto-charts it locally with **Fretformer 3** (Autochart 0.3.1) into all four native difficulties (Easy, Medium, Hard, Expert) in **5-fret Guitar Hero style with zero open notes** — then syncs the finished song folder straight to your Desktop PC, gaming laptop, and phone.

<p align="center">
  <img src="docs/assets/demo-preview.gif" alt="Clone Hero Command Center + Suno2CH v3 animated preview" width="760" />
</p>

<p align="center">
  <a href="https://github.com/alphasine/clone-hero-command-center/releases/latest"><strong>⬇️ Download v2.8.0 Release</strong></a> ·
  <a href="advert/clone_hero_command_center_ad.mp4"><strong>🎬 Watch Full 32s HD Video</strong></a> ·
  <a href="docs/presentation/Clone_Hero_Command_Center_Deck.pptx"><strong>📊 Slide Deck (11 slides)</strong></a> ·
  <a href="docs/ARCHITECTURE.md"><strong>🏗️ Architecture Docs</strong></a>
</p>

---

## Quick Install (Windows + Offline QR Phone Pairing)

### Option A: Brand-New Windows PC (Recommended — 1 Command)
Open PowerShell on any Windows 10/11 PC and run:
```powershell
irm https://raw.githubusercontent.com/alphasine/clone-hero-command-center/main/installer/quick_setup_pc.ps1 | iex
```
It automatically installs missing prerequisites (`git`, Python 3.11, Node.js LTS, FFmpeg via `winget`), sets up **Clone Hero + WiitarThing** (`setup_pc_clonehero.py`, skip with `$env:CH_SKIP_GAME=1`), **PC Bridge (`18770`)** + **Suno2CH v3 (`18771`)** + **Fretformer 3 Guitar** (CUDA GPU or CPU), adds Windows Firewall rules (Private + Public `LocalSubnet`), registers login auto-start, downloads the latest Android `.apk`, and opens **`http://localhost:18770/pair`** with a **100% offline QR code**.

**Already installed on a PC or laptop? Update in ~5 seconds** (preserves your `venv`, models, songs, and `config.json`):
```powershell
irm https://raw.githubusercontent.com/alphasine/clone-hero-command-center/main/suno2ch/update_on_pc.ps1 | iex
```

### Option B: Windows Installer (`.exe`)
You can also download **`CloneHeroCommandCenter-Setup.exe`** from **[GitHub Releases](https://github.com/alphasine/clone-hero-command-center/releases/latest)** (note: the `.exe` release is updated periodically; Option A always installs the latest `main` + latest APK).

### Pair Your Android Phone (QR Code — Zero IP Typing)
1. Make sure your phone and PC are on the same Wi-Fi network (or Tailscale).
2. **Scan the QR code** on `http://localhost:18770/pair` with your phone camera:
   - Tap **1. Install Android App (.apk)** (allow *Install unknown apps* once for your browser).
   - Tap **2. Connect App to This PC** (or **Pair as 2nd PC** / **Connect via Tailscale**).
3. You're live! Deleting a song from the app now removes it across **Desktop, Laptop, and Phone** together.

> You can reopen the QR pairing screen anytime from the Desktop or Start Menu shortcut **"Clone Hero Command Center — Pair Phone (QR)"**. Want to bundle starter songs into your own custom installer build? Drop song folders into `installer/starter-songs/` and run `installer/build_installer.sh`.

---

## Why players switch

| The old manual juggle | With Command Center + Suno2CH v3 |
|---|---|
| Walk to the PC, hunt for chart packs, or chart by hand | Paste a Suno link or share any MP3/WAV straight from your phone |
| Run separate stem-separation and charting scripts | Local GPU **Fretformer 3** charts all 4 difficulties automatically |
| Fight open notes & awkward chords on a 5-fret guitar | 5-fret GH style enforced; open notes (`N 7`) remapped to Green; checked by `validate_chart.py` |
| Copy song folders onto every device over USB | Safe cross-device sync for scores, profiles, setlists, and songs (with `.bak` backups) |
| Re-tune TV lag and launch controller tools every session | 1-tap launch, WiitarThing/phone bridge, and saved per-screen calibration presets |

---

## What's new in v2.8.0

- **Smart Video Splitter (`Split Set`):** On-device Suno player **Timer-Jump OCR** (`ML Kit`) detects song boundaries, handles **Suno pairs `(v1)` / `(v2)`**, extracts **Title, Artist & square Album Art**, strips 1+ GB screen recordings down to lightweight `.m4a` before uploading, and renders a zoomable (`1×–8×`) **3-band RGB Peak+RMS waveform** with `0.5s / 1s` precision cut controls.
- **Demucs 6-Stem Targeting & Solo Auditioning:** Target `Auto Lead`, `Lead Gtr (>320 Hz)`, `Guitar`, `Keys/Synth`, `Vocals`, `Beat/Drums`, `Bass`, or `Full Mix` per song or section—and solo-listen to any cached stem right inside **Preview → Listen**.
- **Calibrated Beat-Locked Presets + `autoHopoRuns`:** All recipes tuned to Fretformer 3's calibrated `tight` (`temp=0.90, topP=0.95`) + `CFG 2.0–2.5` defaults, with **Hybrid Flow** as the new default and phrase-aware diagonal Forced-HOPO promotion.
- **Instant Section Quick-Edit, Tap-to-Guide & Per-Note Editor:** Stop rolling the dice—run zero-wait **`HOPO Run`**, **`Singles Only`**, **`-25ms / +25ms`**, **record your own taps** to stamp exact rhythm timing, or edit individual notes (`G/R/Y/B/O`, `HOPO`, `Tap`, `+ Note`, `Delete`) right inside **Preview → Redo**, saved safely as **Draft B** with Ghost/Split A/B Compare & Undo.
- **God-Eye Activity Console & Background Job Persistence:** Tap the header **eye icon** for live file-size savings, upload MB/s, 5-stage stepper, elapsed/ETA, and logs. `SunoJobPoller` & `SunoSplitSessionStore` keep jobs running across tab switches with 1-tap **`Cancel Job`**.

## What's inside

- **Android Command Center app** (`android-app/`): native Kotlin + Jetpack Compose companion. Switch target screens (Phone / Desktop HDMI / Gaming laptop HDMI), 1-tap *Connect & Play*, control WiitarThing / scrcpy / adb bridging, manage per-TV audio/video offsets, smart-sync scores & setlists (without overwriting local `settings.ini`), queue songs in **Suno2CH Studio** with one-tap **musical recipes** (Classic GH, Shred / Solo, Heavy Rhythm, Chill, Fresh Take) plus a collapsed *Fine-Tune* drawer (Tight/Standard/Wild presets, target NPS, Chords/HOPOs/Taps/Movement knobs, Force Solo, random/fixed seed, and optional Bass/Pro Drums/Vocals), and inspect every track inside the **Compose Studio Preview Sheet** (Media3 ExoPlayer-synced 2D Note Highway, 80-bin **Note-Density Sparkline** scrubber, Loop Section, **A/B Compare** live vs. draft takes, **Keep & Sync**, and full **Take History / Undo**). Also accepts *Share → audio / Suno link*.
- **PC Bridge Daemon** (`pc-daemon/`): lightweight Python-stdlib HTTP server on port **`18770`** that launches Clone Hero, manages controller bridging, syncs calibration & progress bundles safely (zip-slip checks + atomic writes), serves the offline `/pair` QR page, and reverse-proxies `/suno/*` to Suno2CH.
- **Suno2CH v3** (`suno2ch/`): phone web UI + FastAPI server on port **`18771`**. Decodes audio via ffmpeg, runs headless Autochart 0.3.1 / Fretformer 3 on Node.js + `onnxruntime-node` (CUDA GPU with CPU fallback), writes `notes.chart`, `song.ini`, `song.ogg` (+ `guitar.ogg`, cover art), validates every chart, and syncs across your devices. Falls back to the built-in Python pipeline if the Node/Fretformer runtime isn't installed.
- **Windows Installer** (`installer/`): NSIS setup script (`CloneHeroCommandCenter.nsi`) + post-install PowerShell helpers and offline QR launch flow.
- **Media & Deck** (`advert/`, `docs/`): 32-second HD promo video, HTML motion-graphics source, animated README preview GIF, contact sheet, and 11-slide presentation deck.

<details>
<summary><strong>📸 View advert storyboard contact sheet</strong></summary>
<br />
<img src="advert/frames_preview/contact_sheet.png" alt="Advert contact sheet" width="100%" />
</details>

---

## Repository map

```text
.
├── android-app/          Android Command Center app (Kotlin + Jetpack Compose, Gradle wrapper)
│   └── app/src/main/java/com/magno/chbridge/   MainActivity.kt, BridgeApi.kt, SunoCh.kt, ChartPreviewSheet.kt
├── pc-daemon/            Windows PC Bridge daemon (port 18770) + offline QR + setup + tests
│   ├── ch_bridge_server.py
│   ├── qr_svg.py
│   ├── setup_pc_clonehero.py
│   ├── Start_CH_Bridge_Daemon.vbs
│   └── test_ch_bridge.py
├── suno2ch/              Suno2CH v3 converter + phone server (port 18771)
│   ├── suno2ch.py                conversion pipeline (CLI, reroll, inpaint, model manager)
│   ├── phone_server.py           FastAPI server + preview/takes/A-B/inpaint/delete-sync API + 3-device sync
│   ├── chart_inspector.py        notes.chart -> ms-indexed JSON + 80-bin density sparkline parser
│   ├── takes_store.py            non-destructive .takes/ draft store for A/B Compare & undo
│   ├── mobile_ui.html            phone web UI
│   ├── validate_chart.py         chart rule checker (incl. NPS, invalid chords, extra parts)
│   ├── autochart_runner.cjs      headless Autochart 0.3.1 / Fretformer 3 runner (controls, inpaint, multi-part)
│   ├── autochart_runtime/        Autochart 0.3.1 engine source (no node_modules, no model weights)
│   ├── install_on_pc.ps1         Windows installer for Suno2CH
│   ├── update_on_pc.ps1          zero-reinstall 1-line updater for existing PCs/laptops
│   ├── test_autochart_sanitize.cjs
│   ├── test_chart_inspector.py
│   ├── test_takes_store.py
│   ├── test_delete_sync.py
│   └── requirements.txt
├── installer/            quick_setup_pc.ps1, NSIS installer scripts, starter-songs hook
├── advert/               ad.html, clone_hero_command_center_ad.mp4, frames_preview/
├── docs/
│   ├── ARCHITECTURE.md           ports, data flow, chart rules
│   ├── assets/                   demo-preview.gif, demo-preview.jpg
│   └── presentation/             Clone_Hero_Command_Center_Deck.pptx
├── licenses/             Autochart AGPL-3.0 license, Fretformer 3 model license, notices
├── config.example.json   template for your device addresses and paths
├── AGENTS.md             guide for AI agents working on this repo
├── LICENSE               MIT license for original wrapper/daemon/app code
└── README.md
```

---

## Manual Setup & Developer Quickstart

### Prerequisites
- Windows PC (NVIDIA GPU recommended) with **Python 3.11+**, **Node.js 18+**, and **ffmpeg**.
- **Clone Hero** installed on each device you play on (download from the official Clone Hero site).
- Android phone with the Command Center app on the same LAN (or connected via a VPN such as Tailscale).
- Optional: `scrcpy`/`adb` platform-tools and **WiitarThing** for the controller bridge (the setup script downloads them).

### 1. PC Bridge Daemon (port `18770`)
```powershell
mkdir %USERPROFILE%\CloneHeroBridge
copy pc-daemon\ch_bridge_server.py %USERPROFILE%\CloneHeroBridge\
python %USERPROFILE%\CloneHeroBridge\setup_pc_clonehero.py     # optional: Clone Hero, WiitarThing, drivers
python %USERPROFILE%\CloneHeroBridge\ch_bridge_server.py        # run in foreground
```
- To auto-start hidden at logon, put a shortcut to `pc-daemon\Start_CH_Bridge_Daemon.vbs` in `shell:startup`.
- Optional: set the phone adb address with `set CH_BRIDGE_PHONE=<YOUR_PHONE_IP>:5555`.
- Optional: set `CH_BRIDGE_TOKEN` to require Bearer auth on sensitive endpoints.
- Allow inbound TCP `18770` in Windows Firewall if other devices need to reach it.
- Unit tests: `python pc-daemon\test_ch_bridge.py`

### 2. Suno2CH v3 (port `18771`)
```powershell
cd suno2ch
powershell -ExecutionPolicy Bypass -File install_on_pc.ps1
```
The installer creates `%USERPROFILE%\CloneHeroBridge\Suno2CH\`, a Python venv (`requirements.txt` lists the same packages), a firewall rule for `18771`, and a logon scheduled task `Suno2CH_Server`.

Then add the Fretformer 3 runtime pieces that are **not** committed to this repo:
```powershell
cd %USERPROFILE%\CloneHeroBridge\Suno2CH
copy <repo>\suno2ch\autochart_runner.cjs .
xcopy /E /I <repo>\suno2ch\autochart_runtime autochart_runtime
cd autochart_runtime
npm install            # installs mediabunny, onnxruntime-node, tar, yauzl
cd ..
node autochart_runner.cjs --install-only --models autochart_models --hardware auto
```
`--install-only` downloads the Fretformer 3 model pack from the Autochart model host on Hugging Face. Review the model license first (see **Attribution & licenses**). Without these pieces Suno2CH still works using its built-in Python charting fallback.

Configure cross-device sync (optional): copy `config.example.json` to `%USERPROFILE%\CloneHeroBridge\config.json` and fill in your Desktop and laptop addresses and phone adb serial. On the laptop set `SUNO2CH_ROLE=msi` (or include `msi` in its hostname) so it knows which peer is which.

Open the phone UI at `http://<YOUR_PC_IP>:18770/suno/` (through the bridge proxy) or `http://<YOUR_PC_IP>:18771/`.

CLI usage:
```bash
python suno2ch.py "https://suno.com/song/<uuid>" -o ./output --density balanced
python validate_chart.py "./output/<Artist - Title>"
```

### 3. Android Command Center app
```bash
cd android-app
./gradlew assembleDebug          # Windows: gradlew.bat assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```
Requires JDK 17+ and Android SDK 36. Prebuilt APKs are hosted on **GitHub Releases** — never committed to git.

On first launch, scan the `/pair` QR code or open **Settings** in the app and enter:
- Desktop Bridge URL: `http://<YOUR_PC_IP>:18770`
- Gaming laptop Bridge URL: `http://<YOUR_GAMING_LAPTOP_IP>:18770`
- Phone adb address: `<YOUR_PHONE_IP>:5555`

---

## Chart rules (5-fret GH style)

Automated checks in `suno2ch/validate_chart.py` keep every generated track fun on plastic:

| Rule | Target | Why it matters on the highway |
|---|---|---|
| **Fret Range** | `0–4` (`G, R, Y, B, O`) | Classic 5-fret Guitar Hero layout |
| **Open Notes** | Zero (`N 7` → `N 0`) | Remapped to Green so charts stay GH-style |
| **3-Note Chords** | Playable shapes only | Natural hand grips on a physical controller |
| **Difficulties** | Easy, Medium, Hard, Expert | All four tiers written with sensible density caps |
| **Star Power** | `S 2` phrases required | Score chasing and Overdrive work properly |
| **Stem Sync** | `≤ 0.5 s` duration gap | Prevents drifted audio on long jams |

---

## Privacy

This repository contains **no personal addresses, device serials, or credentials**. All device endpoints are placeholders or read from environment variables / a local `config.json` (git-ignored). Do not commit `config.json`, APKs, model weights, song libraries, or score/profile data.

## Attribution & licenses

- **Built with Autochart.** The charting engine in `suno2ch/autochart_runtime/` is source from **Autochart 0.3.1** ([dvar0/autochart](https://github.com/dvar0/autochart)), licensed **AGPL-3.0-or-later** — see [`licenses/AUTOCHART-AGPL-3.0.txt`](licenses/AUTOCHART-AGPL-3.0.txt) and [`licenses/AUTOCHART-NOTICE.txt`](licenses/AUTOCHART-NOTICE.txt). Because Suno2CH calls this code, distributing Suno2CH together with it must comply with the AGPL (keep source and notices available).
- **Fretformer 3 model weights** are **not** included. They are licensed under the **Fretformer 3 Model License 1.0**: **non-commercial use only**, keep the "Built with Autochart" credit. See [`licenses/FRETFORMER-3-LICENSE-MODELS.md`](licenses/FRETFORMER-3-LICENSE-MODELS.md) and the notices in `suno2ch/autochart_runtime/engine/licenses/`. Some companion models carry CC BY-NC terms.
- **Clone Hero** is a separate third-party game and is not included or redistributed here.
- Only chart music you have the right to use.
- Original Command Center, PC daemon, NSIS installer, and Suno2CH wrapper code is licensed under the **MIT License** — see [`LICENSE`](LICENSE). Third-party components in `suno2ch/autochart_runtime/` remain under their own licenses.
