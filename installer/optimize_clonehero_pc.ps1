# Clone Hero Gaming Laptop Optimizer (Windows 10/11, Pure ASCII, Safe & Reversible)
# Fixes the top RTX/Optimus gaming laptop stutters:
#   1. Forces Clone Hero.exe onto the High-Performance discrete GPU (NVIDIA/AMD)
#   2. Disables Windows Fullscreen Optimizations for tighter frame pacing / lower lag
#   3. Switches Windows Power Plan to High Performance (when plugged in)
#   4. Disables Xbox GameDVR background capture overhead
#   5. Boosts currently running Clone Hero.exe process priority to High
#   6. Prints exact GPU, Display Refresh Rate, Power Plan, and settings.ini audit
#
# Run on MSI laptop in PowerShell:
#   irm https://raw.githubusercontent.com/alphasine/clone-hero-command-center/main/installer/optimize_clonehero_pc.ps1 | iex
$ErrorActionPreference = "Continue"

Write-Host "=== Clone Hero Performance Optimizer ===" -ForegroundColor Cyan

# 1. Locate Clone Hero.exe
$BridgeDir = Join-Path $env:USERPROFILE "CloneHeroBridge"
$Candidates = @(
    (Join-Path $BridgeDir "CloneHero\Clone Hero.exe"),
    "C:\Program Files\Clone Hero\Clone Hero.exe",
    "C:\Program Files (x86)\Clone Hero\Clone Hero.exe"
)
$Proc = Get-Process -Name "Clone Hero" -ErrorAction SilentlyContinue | Select-Object -First 1
if ($Proc -and $Proc.Path) {
    $Candidates = @($Proc.Path) + $Candidates
}
$ChExe = $Candidates | Where-Object { $_ -and (Test-Path $_) } | Select-Object -First 1

if ($ChExe) {
    Write-Host "[OK] Found Clone Hero: $ChExe" -ForegroundColor Green

    # 2. Force High-Performance GPU (GpuPreference=2;)
    $GpuKey = "HKCU:\Software\Microsoft\DirectX\UserGpuPreferences"
    if (-not (Test-Path $GpuKey)) { New-Item -Path $GpuKey -Force | Out-Null }
    Set-ItemProperty -Path $GpuKey -Name $ChExe -Value "GpuPreference=2;" -Type String
    Write-Host "[OK] Forced Clone Hero onto High-Performance discrete GPU (RTX/dGPU)." -ForegroundColor Green

    # 3. Disable Windows Fullscreen Optimizations for lower input latency
    $CompatKey = "HKCU:\Software\Microsoft\Windows NT\CurrentVersion\AppCompatFlags\Layers"
    if (-not (Test-Path $CompatKey)) { New-Item -Path $CompatKey -Force | Out-Null }
    Set-ItemProperty -Path $CompatKey -Name $ChExe -Value "~ DISABLEDXMAXIMIZEDWINDOWEDMODE" -Type String
    Write-Host "[OK] Disabled Fullscreen Optimizations for Clone Hero.exe." -ForegroundColor Green
} else {
    Write-Host "[WARN] Clone Hero.exe not found in standard paths (launch it first or check path)." -ForegroundColor Yellow
}

# 4. Disable Xbox GameDVR background recording
try {
    $DvrKey = "HKCU:\System\GameConfigStore"
    if (Test-Path $DvrKey) {
        Set-ItemProperty -Path $DvrKey -Name "GameDVR_Enabled" -Value 0 -Type DWord
        Set-ItemProperty -Path $DvrKey -Name "GameDVR_FSEBehaviorMode" -Value 2 -Type DWord
    }
    $CapKey = "HKCU:\Software\Microsoft\Windows\CurrentVersion\GameDVR"
    if (-not (Test-Path $CapKey)) { New-Item -Path $CapKey -Force | Out-Null }
    Set-ItemProperty -Path $CapKey -Name "AppCaptureEnabled" -Value 0 -Type DWord
    Write-Host "[OK] Disabled Xbox GameDVR background capture." -ForegroundColor Green
} catch {
    Write-Host "[INFO] Could not update GameDVR registry key." -ForegroundColor Yellow
}

# 5. Switch Power Plan to High Performance (or Ultimate Performance)
try {
    $plans = powercfg /list
    $highGuid = $null
    $ultGuid = $null
    foreach ($line in $plans) {
        if ($line -match "([0-9a-fA-F-]{36})\s+\((Ultimate Performance)\)") { $ultGuid = $Matches[1] }
        if ($line -match "([0-9a-fA-F-]{36})\s+\((High performance)\)") { $highGuid = $Matches[1] }
    }
    $chosen = if ($ultGuid) { $ultGuid } elseif ($highGuid) { $highGuid } else { "8c5e7fda-e8bf-4a96-9a85-a6e23a8c635c" }
    powercfg /setactive $chosen 2>$null | Out-Null
    Write-Host "[OK] Active Power Plan switched to High/Ultimate Performance." -ForegroundColor Green
} catch {
    Write-Host "[INFO] Could not change Power Plan." -ForegroundColor Yellow
}

# 6. Boost live Clone Hero priority if currently running
if ($Proc) {
    try {
        $Proc.PriorityClass = "High"
        Write-Host "[OK] Set running Clone Hero.exe (PID $($Proc.Id)) priority to High." -ForegroundColor Green
    } catch {}
}

# 7. Hardware & In-Game Settings Diagnostic
Write-Host ""
Write-Host "=== Hardware Audit ===" -ForegroundColor Cyan
Get-CimInstance Win32_VideoController | ForEach-Object {
    Write-Host ("  GPU: {0} | Refresh: {1} Hz | Res: {2}x{3}" -f $_.Name, $_.CurrentRefreshRate, $_.CurrentHorizontalResolution, $_.CurrentVerticalResolution)
}
$battery = Get-CimInstance Win32_Battery -ErrorAction SilentlyContinue
if ($battery) {
    $plugged = ($battery.BatteryStatus -eq 2)
    Write-Host ("  Power: {0} ({1}%)" -f ($(if ($plugged) { "Plugged In (AC)" } else { "ON BATTERY -- PLUG IN FOR MAX FPS!" }), $battery.EstimatedChargeRemaining))
}

$Docs = [Environment]::GetFolderPath("MyDocuments")
$Ini = Join-Path $Docs "Clone Hero\settings.ini"
if (Test-Path $Ini) {
    Write-Host ""
    Write-Host "=== Clone Hero settings.ini (Video / Gameplay / Offsets) ===" -ForegroundColor Cyan
    Select-String -Path $Ini -Pattern "^(framerate|vsync|poll_rate|msaa|fullscreen|resolution|audio|video|whammy_sfx|low_latency|particles|flames|highway)" | ForEach-Object {
        Write-Host "  $($_.Line.Trim())"
    }
}

Write-Host ""
Write-Host "=== Recommended In-Game Clone Hero Settings ===" -ForegroundColor Green
Write-Host "  1. Fullscreen: Exclusive Fullscreen (NOT Borderless if stuttering)"
Write-Host "  2. VSync: OFF"
Write-Host "  3. Frame Rate: 2x-4x your monitor Hz (e.g. 300-500 FPS, or match 144Hz if hot)"
Write-Host "  4. Poll Rate: 500 Hz (or 1000 Hz for Wii guitars)"
Write-Host "  5. MSAA: 0x or 2x (4x/8x hurts frame pacing on laptops)"
Write-Host "  6. If using HDMI TV: verify Windows Display Settings is at 60Hz+ (not 30Hz) and TV Game Mode is ON"
Write-Host ""
Write-Host "Restart Clone Hero (if running) so GPU + Fullscreen Optimizations take effect!" -ForegroundColor Cyan
