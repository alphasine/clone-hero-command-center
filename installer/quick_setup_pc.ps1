# Clone Hero Command Center + Suno2CH v3 -- Fresh Windows PC One-Command Setup
# Installs prerequisites (via winget if missing), sets up PC Bridge (18770) + Suno2CH (18771)
# + Fretformer 3 Guitar, configures firewall + login auto-start, downloads latest APK,
# and opens the offline QR Phone Pairing page in your browser.
#
# Run on any fresh Windows 10/11 PC with:
#   irm https://raw.githubusercontent.com/alphasine/clone-hero-command-center/main/installer/quick_setup_pc.ps1 | iex
$ErrorActionPreference = "Stop"

$RepoUrl = "https://github.com/alphasine/clone-hero-command-center.git"
$ReleaseApi = "https://api.github.com/repos/alphasine/clone-hero-command-center/releases/latest"

$BridgeDir = Join-Path $env:USERPROFILE "CloneHeroBridge"
$RepoDir = Join-Path $BridgeDir "repo"
$SunoDir = Join-Path $BridgeDir "Suno2CH"
$SongsDir = Join-Path $BridgeDir "Songs\Suno Originals"
$AppDir = Join-Path $BridgeDir "app"
$VenvDir = Join-Path $SunoDir "venv"
$ApkPath = Join-Path $AppDir "CloneHeroCommandCenter.apk"

function Refresh-PathEnv {
    $machine = [Environment]::GetEnvironmentVariable("Path", "Machine")
    $user = [Environment]::GetEnvironmentVariable("Path", "User")
    $env:Path = "$machine;$user"
}

function Ensure-WingetTool {
    param(
        [string]$CmdName,
        [string]$WingetId,
        [string]$Label
    )
    if (Get-Command $CmdName -ErrorAction SilentlyContinue) {
        Write-Host "[OK] $Label found." -ForegroundColor Green
        return
    }
    if (-not (Get-Command winget -ErrorAction SilentlyContinue)) {
        throw "$Label is required but was not found, and winget is unavailable. Please install $Label manually and re-run."
    }
    Write-Host "Installing $Label ($WingetId) via winget..." -ForegroundColor Yellow
    winget install --id $WingetId -e --silent --accept-package-agreements --accept-source-agreements
    Refresh-PathEnv
    if (-not (Get-Command $CmdName -ErrorAction SilentlyContinue)) {
        Write-Host "Note: $Label was installed. If the next step cannot find it, open a new PowerShell window and re-run." -ForegroundColor Yellow
    }
}

Write-Host "=== Clone Hero Command Center -- Fresh PC Setup ===" -ForegroundColor Cyan

# 1. Prerequisites
Ensure-WingetTool -CmdName "git" -WingetId "Git.Git" -Label "Git"
Ensure-WingetTool -CmdName "python" -WingetId "Python.Python.3.11" -Label "Python 3.11"
Ensure-WingetTool -CmdName "node" -WingetId "OpenJS.NodeJS.LTS" -Label "Node.js LTS"
Ensure-WingetTool -CmdName "ffmpeg" -WingetId "Gyan.FFmpeg" -Label "FFmpeg"

New-Item -ItemType Directory -Force -Path $BridgeDir, $SunoDir, $SongsDir, $AppDir | Out-Null

# 2. Clone or update repository
$LocalScriptRoot = $null
if ($MyInvocation.MyCommand.Path) {
    $cand = Split-Path -Parent (Split-Path -Parent $MyInvocation.MyCommand.Path)
    if (Test-Path (Join-Path $cand "pc-daemon\ch_bridge_server.py")) {
        $LocalScriptRoot = $cand
    }
}

if ($LocalScriptRoot) {
    $SourceRoot = $LocalScriptRoot
    Write-Host "[OK] Using local repository at $SourceRoot" -ForegroundColor Green
} elseif (Test-Path (Join-Path $RepoDir ".git")) {
    Write-Host "Updating repository in $RepoDir..." -ForegroundColor Cyan
    Push-Location $RepoDir
    git pull --ff-only origin main
    Pop-Location
    $SourceRoot = $RepoDir
} else {
    Write-Host "Cloning repository into $RepoDir..." -ForegroundColor Cyan
    git clone --depth 1 $RepoUrl $RepoDir
    $SourceRoot = $RepoDir
}

# 3. Copy Bridge daemon + Suno2CH files
Write-Host "Installing PC Bridge daemon into $BridgeDir..." -ForegroundColor Cyan
foreach ($f in @("ch_bridge_server.py", "qr_svg.py", "setup_pc_clonehero.py", "Start_CH_Bridge_Daemon.vbs")) {
    $src = Join-Path $SourceRoot "pc-daemon\$f"
    if (Test-Path $src) {
        Copy-Item -Force -Path $src -Destination (Join-Path $BridgeDir $f)
    }
}

$CfgPath = Join-Path $BridgeDir "config.json"
if (-not (Test-Path $CfgPath)) {
    Copy-Item -Force -Path (Join-Path $SourceRoot "config.example.json") -Destination $CfgPath
}

Write-Host "Installing Suno2CH files into $SunoDir..." -ForegroundColor Cyan
foreach ($f in @("suno2ch.py", "validate_chart.py", "phone_server.py", "chart_inspector.py", "takes_store.py", "mobile_ui.html", "autochart_runner.cjs", "requirements.txt")) {
    $src = Join-Path $SourceRoot "suno2ch\$f"
    if (Test-Path $src) {
        Copy-Item -Force -Path $src -Destination (Join-Path $SunoDir $f)
    }
}

$RuntimeSrc = Join-Path $SourceRoot "suno2ch\autochart_runtime"
$RuntimeDst = Join-Path $SunoDir "autochart_runtime"
if ((Test-Path $RuntimeSrc) -and ((Resolve-Path $RuntimeSrc).Path -ne (Resolve-Path $RuntimeDst -ErrorAction SilentlyContinue).Path)) {
    Copy-Item -Recurse -Force -Path $RuntimeSrc -Destination $SunoDir
}

# Normalize bundled license .txt files to LF for pinned SHA-256 verification
$LicDir = Join-Path $RuntimeDst "engine\licenses"
if (Test-Path $LicDir) {
    $utf8NoBom = New-Object System.Text.UTF8Encoding($false)
    Get-ChildItem $LicDir -Filter "*.txt" -File | ForEach-Object {
        $raw = [System.IO.File]::ReadAllText($_.FullName)
        if ($raw.Contains("`r`n")) {
            [System.IO.File]::WriteAllText($_.FullName, ($raw -replace "`r`n", "`n"), $utf8NoBom)
        }
    }
}

# 4. Python venv & packages (auto-detect CUDA GPU vs CPU)
$HasGpu = [bool](Get-Command nvidia-smi -ErrorAction SilentlyContinue)
$TorchIndex = if ($HasGpu) { "https://download.pytorch.org/whl/cu124" } else { "https://download.pytorch.org/whl/cpu" }
Write-Host ("PyTorch mode: " + ($(if ($HasGpu) { "NVIDIA CUDA (GPU)" } else { "CPU" }))) -ForegroundColor Green

$VenvPy = Join-Path $VenvDir "Scripts\python.exe"
if (-not (Test-Path $VenvPy)) {
    if (Get-Command uv -ErrorAction SilentlyContinue) {
        uv venv --python 3.11 $VenvDir
    } elseif (Get-Command py -ErrorAction SilentlyContinue) {
        & py -3.11 -m venv $VenvDir
    } else {
        & python -m venv $VenvDir
    }
}

$Pkgs = @("torch", "torchaudio", "demucs", "librosa", "scipy", "soundfile", "pillow", "fastapi", "uvicorn", "python-multipart", "httpx", "basic-pitch", "onnxruntime")
if (Get-Command uv -ErrorAction SilentlyContinue) {
    uv pip install --python $VenvPy --extra-index-url $TorchIndex $Pkgs
} else {
    & $VenvPy -m pip install --upgrade pip
    & $VenvPy -m pip install --extra-index-url $TorchIndex $Pkgs
}

# 5. Node runtime dependencies & Fretformer 3 Guitar model pack
Write-Host "Installing Autochart Node dependencies..." -ForegroundColor Cyan
Push-Location $RuntimeDst
npm install --no-audit --no-fund
Pop-Location

$ModelsDir = Join-Path $SunoDir "autochart_models"
New-Item -ItemType Directory -Force -Path $ModelsDir | Out-Null
Write-Host "Downloading Fretformer 3 Guitar model pack (approx 675 MB)..." -ForegroundColor Cyan
Push-Location $SunoDir
node autochart_runner.cjs --install-only --models "$ModelsDir" --hardware auto
Pop-Location

# 6. Download latest Android APK from GitHub Releases (for offline QR pairing)
if (-not (Test-Path $ApkPath)) {
    Write-Host "Downloading latest Android APK for QR phone pairing..." -ForegroundColor Cyan
    try {
        $rel = Invoke-RestMethod -Uri $ReleaseApi -Headers @{ "User-Agent" = "CHCC-QuickSetup" } -TimeoutSec 20
        $asset = $rel.assets | Where-Object { $_.name -like "*.apk" } | Select-Object -First 1
        if ($asset -and $asset.browser_download_url) {
            Invoke-WebRequest -UseBasicParsing -Uri $asset.browser_download_url -OutFile $ApkPath -TimeoutSec 120
            Write-Host "[OK] Saved APK: $($asset.name)" -ForegroundColor Green
        } else {
            Write-Host "Note: No .apk asset found in latest release; QR pairing will still work for already-installed apps." -ForegroundColor Yellow
        }
    } catch {
        Write-Host "Note: Could not download APK ($($_.Exception.Message)). You can drop CloneHeroCommandCenter.apk into $AppDir later." -ForegroundColor Yellow
    }
}

# 6b. Optionally run setup_pc_clonehero.py to install Clone Hero + WiitarThing (skip with CH_SKIP_GAME=1)
$SkipGame = ($env:CH_SKIP_GAME -match '^(1|true|yes|on)$')
$SetupChPy = Join-Path $BridgeDir "setup_pc_clonehero.py"
if (-not $SkipGame -and (Test-Path $SetupChPy)) {
    Write-Host "Setting up Clone Hero + WiitarThing + controller helpers..." -ForegroundColor Cyan
    try {
        & python $SetupChPy
    } catch {
        Write-Host "Note: Clone Hero / WiitarThing helper returned a warning ($($_.Exception.Message)). You can re-run setup_pc_clonehero.py later." -ForegroundColor Yellow
    }
}

# 7. Windows Firewall rule for Bridge daemon (TCP 18770).
#    Port 18771 stays loopback-only unless SUNO2CH_ALLOW_LAN=1 is explicitly set.
$AllowSunoLan = ($env:SUNO2CH_ALLOW_LAN -match '^(1|true|yes|on)$')
Write-Host "Configuring Windows Firewall rules (TCP 18770)..." -ForegroundColor Cyan
$RuleDefs = @(
    @{ Name = "Clone Hero Command Center Bridge (TCP 18770 Private)"; Port = 18770; Profile = "private"; RemoteIp = "any" },
    @{ Name = "Clone Hero Command Center Bridge (TCP 18770 LocalSubnet)"; Port = 18770; Profile = "public"; RemoteIp = "localsubnet" }
)
& netsh advfirewall firewall delete rule name="Clone Hero Command Center Suno2CH (TCP 18771 Private)" 2>$null | Out-Null
& netsh advfirewall firewall delete rule name="Clone Hero Command Center Suno2CH (TCP 18771 LocalSubnet)" 2>$null | Out-Null
if ($AllowSunoLan) {
    $RuleDefs += @{ Name = "Clone Hero Command Center Suno2CH (TCP 18771 Private)"; Port = 18771; Profile = "private"; RemoteIp = "any" }
    $RuleDefs += @{ Name = "Clone Hero Command Center Suno2CH (TCP 18771 LocalSubnet)"; Port = 18771; Profile = "public"; RemoteIp = "localsubnet" }
}
foreach ($rd in $RuleDefs) {
    try {
        & netsh advfirewall firewall delete rule name="$($rd.Name)" 2>$null | Out-Null
        & netsh advfirewall firewall add rule name="$($rd.Name)" dir=in action=allow protocol=TCP localport=$($rd.Port) profile=$($rd.Profile) remoteip=$($rd.RemoteIp) 2>$null | Out-Null
    } catch {}
}

# 8. Register login auto-start Scheduled Tasks
$BridgePy = Join-Path $BridgeDir "ch_bridge_server.py"
$SunoPy = Join-Path $SunoDir "phone_server.py"
$VenvPyW = Join-Path $VenvDir "Scripts\pythonw.exe"
$SysPyW = (Get-Command pythonw.exe -ErrorAction SilentlyContinue).Source
if (-not $SysPyW) { $SysPyW = $VenvPyW }

try {
    $bAction = New-ScheduledTaskAction -Execute $SysPyW -Argument ('"' + $BridgePy + '"') -WorkingDirectory $BridgeDir
    $bTrigger = New-ScheduledTaskTrigger -AtLogOn -User $env:USERNAME
    $bSettings = New-ScheduledTaskSettingsSet -AllowStartIfOnBatteries -DontStopIfGoingOnBatteries -ExecutionTimeLimit ([TimeSpan]::Zero) -RestartCount 3 -RestartInterval (New-TimeSpan -Minutes 1)
    Register-ScheduledTask -TaskName "CH_Bridge_Daemon" -Action $bAction -Trigger $bTrigger -Settings $bSettings -Force | Out-Null

    $sAction = New-ScheduledTaskAction -Execute $VenvPyW -Argument ('"' + $SunoPy + '"') -WorkingDirectory $SunoDir
    Register-ScheduledTask -TaskName "Suno2CH_Server" -Action $sAction -Trigger $bTrigger -Settings $bSettings -Force | Out-Null
} catch {
    Write-Host "Note: Could not register Scheduled Tasks (try running as Administrator for auto-start at logon)." -ForegroundColor Yellow
}

# 9. Stop any previous instances and launch both detached
Get-NetTCPConnection -LocalPort 18770,18771 -State Listen -ErrorAction SilentlyContinue | ForEach-Object {
    Stop-Process -Id $_.OwningProcess -Force -ErrorAction SilentlyContinue
}
Start-Sleep -Seconds 1

[void](Invoke-CimMethod -ClassName Win32_Process -MethodName Create -Arguments @{
    CommandLine      = "`"$SysPyW`" `"$BridgePy`""
    CurrentDirectory = $BridgeDir
})
[void](Invoke-CimMethod -ClassName Win32_Process -MethodName Create -Arguments @{
    CommandLine      = "`"$VenvPyW`" `"$SunoPy`""
    CurrentDirectory = $SunoDir
})

# 10. Wait for health & open offline QR pairing page
$AuthHeaders = @{}
$tok = $env:CH_BRIDGE_TOKEN
if (-not $tok) { $tok = $env:BRIDGE_AUTH_TOKEN }
if (-not $tok -and (Test-Path $CfgPath)) {
    try {
        $cfg = Get-Content -Raw $CfgPath | ConvertFrom-Json
        if ($cfg.auth_token -and -not ($cfg.auth_token -like "<*")) { $tok = [string]$cfg.auth_token }
        elseif ($cfg.bridge_token -and -not ($cfg.bridge_token -like "<*")) { $tok = [string]$cfg.bridge_token }
    } catch {}
}
if ($tok -and -not ($tok -like "<*")) {
    $AuthHeaders = @{ Authorization = "Bearer $tok" }
}
Write-Host "Waiting for services to come online..." -ForegroundColor Cyan
$PairOk = $false
$SunoOk = $false
for ($i = 0; $i -lt 30; $i++) {
    Start-Sleep -Seconds 2
    if (-not $PairOk) {
        try {
            $pi = Invoke-RestMethod -Uri "http://127.0.0.1:18770/api/pair-info" -Headers $AuthHeaders -TimeoutSec 4
            if ($pi.ok) { $PairOk = $true }
        } catch {}
    }
    if (-not $SunoOk) {
        try {
            $sh = Invoke-RestMethod -Uri "http://127.0.0.1:18770/suno/api/health" -Headers $AuthHeaders -TimeoutSec 4
            if ($sh.ok) { $SunoOk = $true }
        } catch {}
    }
    if ($PairOk -and $SunoOk) { break }
}

if ($PairOk) {
    Write-Host "=== PC Bridge (18770): ONLINE ===" -ForegroundColor Green
    if ($SunoOk) {
        Write-Host "=== Suno2CH v3 (18771): ONLINE ===" -ForegroundColor Green
    } else {
        Write-Host "=== Suno2CH v3 (18771): Still starting (check in a few seconds) ===" -ForegroundColor Yellow
    }
    Write-Host "Opening offline QR phone pairing page: http://localhost:18770/pair" -ForegroundColor Cyan
    Start-Process "http://localhost:18770/pair"
} else {
    Write-Host "=== Setup complete, but Bridge did not answer on port 18770 yet. Check $BridgeDir\ch_bridge_daemon.log ===" -ForegroundColor Red
    exit 1
}
