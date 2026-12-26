# Suno2CH v3 Windows PC One-Shot Installer (any Windows PC or gaming laptop)
# Run with: powershell -ExecutionPolicy Bypass -File install_on_pc.ps1
$ErrorActionPreference = "Stop"

$BridgeDir = Join-Path $env:USERPROFILE "CloneHeroBridge"
$InstallDir = Join-Path $BridgeDir "Suno2CH"
$SongsDir = Join-Path $BridgeDir "Songs\Suno Originals"
$VenvDir = Join-Path $InstallDir "venv"
$Port = 18771

Write-Host "=== Installing Suno2CH into $InstallDir ===" -ForegroundColor Cyan
New-Item -ItemType Directory -Force -Path $InstallDir | Out-Null
New-Item -ItemType Directory -Force -Path $SongsDir | Out-Null

$ScriptRoot = Split-Path -Parent $MyInvocation.MyCommand.Path
foreach ($f in @("suno2ch.py", "validate_chart.py", "phone_server.py", "chart_editor.py", "chart_inspector.py", "mir_analyzer.py", "player_tuner.py", "recording_splitter.py", "takes_store.py", "mobile_ui.html", "autochart_runner.cjs", "requirements.txt")) {
    $src = Join-Path $ScriptRoot $f
    if ((Test-Path $src) -and ($ScriptRoot -ne $InstallDir)) {
        Copy-Item -Force $src (Join-Path $InstallDir $f)
    }
}

$RuntimeSrc = Join-Path $ScriptRoot "autochart_runtime"
if ((Test-Path $RuntimeSrc) -and ($RuntimeSrc -ne (Join-Path $InstallDir "autochart_runtime"))) {
    Copy-Item -Recurse -Force $RuntimeSrc $InstallDir
}

if (-not (Get-Command ffmpeg -ErrorAction SilentlyContinue)) {
    Write-Host "Installing ffmpeg via winget..." -ForegroundColor Yellow
    winget install --id Gyan.FFmpeg -e --silent --accept-package-agreements --accept-source-agreements
}

$UseUv = [bool](Get-Command uv -ErrorAction SilentlyContinue)
$HasGpu = [bool](Get-Command nvidia-smi -ErrorAction SilentlyContinue)
$TorchIndex = if ($HasGpu) { "https://download.pytorch.org/whl/cu124" } else { "https://download.pytorch.org/whl/cpu" }
Write-Host ("PyTorch mode: " + ($(if ($HasGpu) { "NVIDIA CUDA (GPU accelerated!)" } else { "CPU" }))) -ForegroundColor Green

if ($UseUv) {
    uv venv --python 3.11 $VenvDir
    $Py = Join-Path $VenvDir "Scripts\python.exe"
    uv pip install --python $Py --extra-index-url $TorchIndex torch torchaudio demucs librosa scipy soundfile pillow fastapi uvicorn python-multipart httpx basic-pitch onnxruntime
} else {
    if (Get-Command py -ErrorAction SilentlyContinue) {
        & py -3.11 -m venv $VenvDir
    } else {
        & python -m venv $VenvDir
    }
    $Py = Join-Path $VenvDir "Scripts\python.exe"
    & $Py -m pip install --upgrade pip
    & $Py -m pip install --extra-index-url $TorchIndex torch torchaudio demucs librosa scipy soundfile pillow fastapi uvicorn python-multipart httpx basic-pitch onnxruntime
}

if ($env:SUNO2CH_ALLOW_LAN -match '^(1|true|yes|on)$') {
    try {
        New-NetFirewallRule -DisplayName "Suno2CH Phone Server (TCP 18771)" -Direction Inbound -Protocol TCP -LocalPort $Port -Action Allow -Profile Private -ErrorAction SilentlyContinue | Out-Null
    } catch {}
} else {
    try {
        Remove-NetFirewallRule -DisplayName "Suno2CH Phone Server (TCP 18771)" -ErrorAction SilentlyContinue | Out-Null
    } catch {}
}

# Register auto-start at logon via Task Scheduler (runs outside any remote shell job)
$PyW = Join-Path $VenvDir "Scripts\pythonw.exe"
$ServerPy = Join-Path $InstallDir "phone_server.py"
$action = New-ScheduledTaskAction -Execute $PyW -Argument ('"' + $ServerPy + '"') -WorkingDirectory $InstallDir
$trigger = New-ScheduledTaskTrigger -AtLogOn -User $env:USERNAME
$settings = New-ScheduledTaskSettingsSet -AllowStartIfOnBatteries -DontStopIfGoingOnBatteries -ExecutionTimeLimit ([TimeSpan]::Zero) -RestartCount 3 -RestartInterval (New-TimeSpan -Minutes 1)
Register-ScheduledTask -TaskName "Suno2CH_Server" -Action $action -Trigger $trigger -Settings $settings -Force | Out-Null

# Stop any old instance on port 18771 and start fresh
Get-NetTCPConnection -LocalPort $Port -State Listen -ErrorAction SilentlyContinue | ForEach-Object {
    Stop-Process -Id $_.OwningProcess -Force -ErrorAction SilentlyContinue
}
Start-ScheduledTask -TaskName "Suno2CH_Server"

$AuthHeaders = @{}
$tok = $env:CH_BRIDGE_TOKEN
if (-not $tok) { $tok = $env:BRIDGE_AUTH_TOKEN }
if (-not $tok) {
    $cfgPath = Join-Path $BridgeDir "config.json"
    if (Test-Path $cfgPath) {
        try {
            $cfg = Get-Content -Raw $cfgPath | ConvertFrom-Json
            if ($cfg.auth_token -and -not ($cfg.auth_token -like "<*")) { $tok = [string]$cfg.auth_token }
            elseif ($cfg.bridge_token -and -not ($cfg.bridge_token -like "<*")) { $tok = [string]$cfg.bridge_token }
        } catch {}
    }
}
if ($tok -and -not ($tok -like "<*")) {
    $AuthHeaders = @{ Authorization = "Bearer $tok" }
}
$Health = $null
for ($i = 0; $i -lt 30; $i++) {
    Start-Sleep -Seconds 3
    try { $Health = Invoke-RestMethod -Uri "http://127.0.0.1:$Port/api/health" -Headers $AuthHeaders -TimeoutSec 5; break } catch {}
}
if ($Health) {
    Write-Host "=== Suno2CH is LIVE! ===" -ForegroundColor Green
    $Health | ConvertTo-Json
} else {
    Write-Host "=== Suno2CH did not answer on port $Port yet ===" -ForegroundColor Yellow
    if (Test-Path (Join-Path $InstallDir "server.log")) { Get-Content (Join-Path $InstallDir "server.log") -Tail 30 }
}
