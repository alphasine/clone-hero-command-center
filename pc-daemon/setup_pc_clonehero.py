#!/usr/bin/env python3
"""Setup Clone Hero v1.1.0.6169 + WiitarThing v2.7.0.6 + installers + settings.ini on Windows."""
from __future__ import annotations

import ctypes
import json
import os
import re
import shutil
import subprocess
import sys
import zipfile
from pathlib import Path

BASE = Path.home() / "CloneHeroBridge"
INSTALLERS = BASE / "installers"
CH_DIR = BASE / "CloneHero"
WIITAR_DIR = BASE / "WiitarThing"
SONGS_DIR = BASE / "Songs"

URLS = {
    "clone_hero": "https://github.com/clonehero-game/releases/releases/download/v1.1.0.6169-final/CloneHero-Win-x64.zip",
    "wiitarthing": "https://github.com/TheNathannator/WiitarThing/releases/download/v2.7.0.6/WiitarThing_v2_7_0_6.zip",
    "vigembus": "https://github.com/nefarius/ViGEmBus/releases/download/v1.22.0/ViGEmBus_1.22.0_x64_x86_arm64.exe",
    "tailscale": "https://pkgs.tailscale.com/stable/tailscale-setup-latest-amd64.msi",
}


def get_my_documents() -> Path:
    buf = ctypes.create_unicode_buffer(260)
    ctypes.windll.shell32.SHGetFolderPathW(None, 5, None, 0, buf)
    if buf.value:
        return Path(buf.value)
    return Path.home() / "Documents"


def download(url: str, dest: Path, min_bytes: int = 100_000) -> bool:
    dest.parent.mkdir(parents=True, exist_ok=True)
    if dest.exists() and dest.stat().st_size >= min_bytes:
        return True
    tmp = dest.with_suffix(dest.suffix + ".part")
    cmd = ["curl.exe", "-fSL", "--retry", "3", "--connect-timeout", "20", "-o", str(tmp), url]
    res = subprocess.run(cmd, capture_output=True, text=True)
    if res.returncode != 0 or not tmp.exists() or tmp.stat().st_size < min_bytes:
        if tmp.exists():
            tmp.unlink(missing_ok=True)
        raise RuntimeError(f"Download failed for {url}: rc={res.returncode} err={res.stderr.strip()}")
    if dest.exists():
        dest.unlink()
    tmp.replace(dest)
    return True


def safe_extract_zip(zf: zipfile.ZipFile, target: Path) -> None:
    root = target.resolve()
    for info in zf.infolist():
        dest = (root / info.filename).resolve()
        try:
            dest.relative_to(root)
        except ValueError:
            raise RuntimeError(f"Unsafe path in zip archive: {info.filename}")
        zf.extract(info, root)


def find_exe(root: Path, filename: str) -> Path | None:
    if not root.exists():
        return None
    direct = root / filename
    if direct.exists():
        return direct
    for p in root.rglob(filename):
        return p
    return None


def flatten_if_single_subdir(target: Path, marker_file: str) -> None:
    if (target / marker_file).exists():
        return
    found = find_exe(target, marker_file)
    if not found:
        return
    src_dir = found.parent
    if src_dir == target:
        return
    for item in list(src_dir.iterdir()):
        dst = target / item.name
        if dst.exists():
            if dst.is_dir():
                shutil.rmtree(dst)
            else:
                dst.unlink()
        shutil.move(str(item), str(dst))
    try:
        if not any(src_dir.iterdir()):
            src_dir.rmdir()
    except Exception:
        pass


def ensure_settings_path0(settings_path: Path, songs_dir: Path) -> None:
    songs_str = str(songs_dir)
    if not settings_path.exists():
        settings_path.write_text(f"[directories]\npath0 = {songs_str}\n", encoding="utf-8")
        return
    text = settings_path.read_text(encoding="utf-8", errors="replace")
    lines = text.splitlines()
    out: list[str] = []
    in_dirs = False
    found_dirs = False
    replaced_path0 = False
    for line in lines:
        s = line.strip()
        if s.startswith("[") and s.endswith("]"):
            if in_dirs and not replaced_path0:
                out.append(f"path0 = {songs_str}")
                replaced_path0 = True
            in_dirs = s[1:-1].strip().lower() == "directories"
            if in_dirs:
                found_dirs = True
            out.append(line)
            continue
        if in_dirs and re.match(r"^path0\s*=", s, re.IGNORECASE):
            out.append(f"path0 = {songs_str}")
            replaced_path0 = True
            continue
        out.append(line)
    if in_dirs and not replaced_path0:
        out.append(f"path0 = {songs_str}")
        replaced_path0 = True
    if not found_dirs:
        if out and out[-1].strip():
            out.append("")
        out.append("[directories]")
        out.append(f"path0 = {songs_str}")
    settings_path.write_text("\n".join(out) + "\n", encoding="utf-8")


def main() -> None:
    for d in (BASE, INSTALLERS, CH_DIR, WIITAR_DIR, SONGS_DIR):
        d.mkdir(parents=True, exist_ok=True)

    report: dict[str, object] = {"host": os.environ.get("COMPUTERNAME", ""), "base": str(BASE)}

    # 1. Clone Hero v1.1.0.6169-final
    ch_exe = find_exe(CH_DIR, "Clone Hero.exe")
    if not ch_exe:
        ch_zip = INSTALLERS / "CloneHero-Win-x64.zip"
        download(URLS["clone_hero"], ch_zip, min_bytes=50_000_000)
        with zipfile.ZipFile(ch_zip, "r") as zf:
            safe_extract_zip(zf, CH_DIR)
        flatten_if_single_subdir(CH_DIR, "Clone Hero.exe")
        ch_exe = find_exe(CH_DIR, "Clone Hero.exe")
    report["clone_hero_exe"] = str(ch_exe) if ch_exe else None

    # 2. WiitarThing v2.7.0.6
    wii_exe = find_exe(WIITAR_DIR, "WiitarThing.exe")
    if not wii_exe:
        wii_zip = INSTALLERS / "WiitarThing_v2_7_0_6.zip"
        download(URLS["wiitarthing"], wii_zip, min_bytes=100_000)
        with zipfile.ZipFile(wii_zip, "r") as zf:
            safe_extract_zip(zf, WIITAR_DIR)
        wii_exe = find_exe(WIITAR_DIR, "WiitarThing.exe")
    report["wiitarthing_exe"] = str(wii_exe) if wii_exe else None

    # 3. ViGEmBus check & installer download
    sc = subprocess.run(["sc.exe", "query", "ViGEmBus"], capture_output=True, text=True)
    vigem_installed = sc.returncode == 0
    report["vigembus_installed"] = vigem_installed
    if not vigem_installed:
        vigem_exe = INSTALLERS / "ViGEmBus_Setup.exe"
        download(URLS["vigembus"], vigem_exe, min_bytes=1_000_000)
        report["vigembus_installer"] = str(vigem_exe)

    # 4. Tailscale check & installer download
    ts_found = shutil.which("tailscale") or (
        r"C:\Program Files\Tailscale\tailscale.exe"
        if Path(r"C:\Program Files\Tailscale\tailscale.exe").exists()
        else None
    )
    report["tailscale_installed"] = bool(ts_found)
    if not ts_found:
        ts_msi = INSTALLERS / "tailscale-setup-amd64.msi"
        download(URLS["tailscale"], ts_msi, min_bytes=10_000_000)
        report["tailscale_installer"] = str(ts_msi)

    # 5. Clone Hero Documents & LocalLow + restore backup on DESKTOP + settings.ini path0
    my_docs = get_my_documents()
    ch_docs = my_docs / "Clone Hero"
    ch_local = Path.home() / "AppData" / "LocalLow" / "srylain Inc_" / "Clone Hero"
    (ch_docs / "Setlists").mkdir(parents=True, exist_ok=True)
    (ch_docs / "Custom").mkdir(parents=True, exist_ok=True)
    ch_local.mkdir(parents=True, exist_ok=True)

    bak_docs = BASE / "MSI_CloneHero_Backup" / "Documents_CloneHero"
    bak_local = BASE / "MSI_CloneHero_Backup" / "LocalLow_CloneHero"
    restored: list[str] = []
    if bak_local.exists():
        src_score = bak_local / "scoredata.bin"
        dst_score = ch_local / "scoredata.bin"
        if src_score.exists() and not dst_score.exists():
            shutil.copy2(src_score, dst_score)
            restored.append("scoredata.bin")
    if bak_docs.exists():
        for fname in ("profiles.ini", "settings.ini"):
            s = bak_docs / fname
            d = ch_docs / fname
            if s.exists() and not d.exists():
                shutil.copy2(s, d)
                restored.append(fname)
        for sub in ("Setlists", "Custom"):
            sdir = bak_docs / sub
            if sdir.exists():
                for item in sdir.rglob("*"):
                    if item.is_file():
                        rel = item.relative_to(sdir)
                        dst = ch_docs / sub / rel
                        dst.parent.mkdir(parents=True, exist_ok=True)
                        if not dst.exists():
                            shutil.copy2(item, dst)
                            restored.append(f"{sub}/{rel}")

    ensure_settings_path0(ch_docs / "settings.ini", SONGS_DIR)
    report["ch_docs"] = str(ch_docs)
    report["ch_local"] = str(ch_local)
    report["restored_from_backup"] = restored

    # 6. Startup VBS for silent pythonw daemon
    pythonw = Path(sys.executable).with_name("pythonw.exe")
    if not pythonw.exists():
        pythonw = Path(sys.executable)
    vbs_content = (
        'Set WshShell = CreateObject("WScript.Shell")\r\n'
        f'WshShell.Run """{pythonw}"" ""{BASE / "ch_bridge_server.py"}""", 0, False\r\n'
    )
    vbs_base = BASE / "Start_CH_Bridge_Daemon.vbs"
    if not vbs_base.exists():
        vbs_base.write_text(vbs_content, encoding="utf-8")
    startup_dir = Path(os.environ.get("APPDATA", "")) / "Microsoft" / "Windows" / "Start Menu" / "Programs" / "Startup"
    if startup_dir.exists():
        (startup_dir / "Start_CH_Bridge_Daemon.vbs").write_text(vbs_content, encoding="utf-8")
        report["startup_vbs"] = str(startup_dir / "Start_CH_Bridge_Daemon.vbs")

    print(json.dumps(report, indent=2))


if __name__ == "__main__":
    main()
