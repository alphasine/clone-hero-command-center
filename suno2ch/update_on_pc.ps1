# Clone Hero Command Center + Suno2CH v3 -- Zero-Reinstall PC/Laptop Updater
# Preserves venv/, autochart_models/, autochart_cache/, Songs/, and config.json.
# Run on any PC/laptop with:
#   irm https://raw.githubusercontent.com/alphasine/clone-hero-command-center/main/suno2ch/update_on_pc.ps1 | iex
$ErrorActionPreference = "Stop"

$RepoRaw = "https://raw.githubusercontent.com/alphasine/clone-hero-command-center/main"
$SunoFiles = @(
    "suno2ch.py",
    "validate_chart.py",
    "phone_server.py",
    "chart_editor.py",
    "chart_inspector.py",
    "mir_analyzer.py",
    "player_tuner.py",
    "recording_splitter.py",
    "takes_store.py",
    "mobile_ui.html",
    "autochart_runner.cjs"
)

$BridgeDir = Join-Path $env:USERPROFILE "CloneHeroBridge"
$DefaultSunoDir = Join-Path $BridgeDir "Suno2CH"

Write-Host "=== Updating Clone Hero Command Center + Suno2CH ===" -ForegroundColor Cyan

# Detect currently running processes before stopping them so we preserve exact exe + script paths.
$RunningSuno = @()
$RunningBridge = @()
Get-CimInstance Win32_Process | Where-Object { $_.Name -match "^python" } | ForEach-Object {
    $cl = [string]$_.CommandLine
    if ($cl -match '([A-Za-z]:\\[^"]+?phone_server\.py)') {
        $RunningSuno += [pscustomobject]@{
            ProcessId = $_.ProcessId
            Exe       = $_.ExecutablePath
            Script    = $Matches[1]
            Dir       = Split-Path -Parent $Matches[1]
        }
    } elseif ($cl -match '([A-Za-z]:\\[^"]+?ch_bridge_server\.py)') {
        $RunningBridge += [pscustomobject]@{
            ProcessId = $_.ProcessId
            Exe       = $_.ExecutablePath
            Script    = $Matches[1]
            Dir       = Split-Path -Parent $Matches[1]
        }
    }
}

$SunoDirs = New-Object System.Collections.Generic.HashSet[string] ([StringComparer]::OrdinalIgnoreCase)
foreach ($p in $RunningSuno) { if (Test-Path $p.Dir) { [void]$SunoDirs.Add($p.Dir) } }
if (Test-Path $DefaultSunoDir) { [void]$SunoDirs.Add($DefaultSunoDir) }

$BridgeDirs = New-Object System.Collections.Generic.HashSet[string] ([StringComparer]::OrdinalIgnoreCase)
foreach ($p in $RunningBridge) { if (Test-Path $p.Dir) { [void]$BridgeDirs.Add($p.Dir) } }
if (Test-Path (Join-Path $BridgeDir "ch_bridge_server.py")) { [void]$BridgeDirs.Add($BridgeDir) }

if ($SunoDirs.Count -eq 0 -and $BridgeDirs.Count -eq 0) {
    Write-Host "No existing Suno2CH or Bridge installation found." -ForegroundColor Yellow
    Write-Host "Run suno2ch\install_on_pc.ps1 for a fresh install." -ForegroundColor Yellow
    exit 1
}

# Support local execution from a git clone (if present) or raw GitHub download.
$LocalRoot = $null
if ($MyInvocation.MyCommand.Path) {
    $cand = Split-Path -Parent $MyInvocation.MyCommand.Path
    if (Test-Path (Join-Path $cand "phone_server.py")) {
        $LocalRoot = Split-Path -Parent $cand
    }
}

function Install-UpdatedFile {
    param(
        [string]$RepoRelPath,
        [string]$DestPath
    )
    if ($LocalRoot -and (Test-Path (Join-Path $LocalRoot $RepoRelPath))) {
        $src = Join-Path $LocalRoot $RepoRelPath
        if ((Resolve-Path $src).Path -ne (Resolve-Path $DestPath -ErrorAction SilentlyContinue).Path) {
            Copy-Item -Force -Path $src -Destination $DestPath
        }
    } else {
        $url = "$RepoRaw/$($RepoRelPath -replace '\\', '/')"
        $tmp = "$DestPath.tmp"
        Invoke-WebRequest -UseBasicParsing -Uri $url -OutFile $tmp -TimeoutSec 30
        Move-Item -Force -Path $tmp -Destination $DestPath
    }
}

Write-Host "Stopping running daemons..." -ForegroundColor Yellow
foreach ($p in ($RunningSuno + $RunningBridge)) {
    Stop-Process -Id $p.ProcessId -Force -ErrorAction SilentlyContinue
}
Get-NetTCPConnection -LocalPort 18771 -State Listen -ErrorAction SilentlyContinue | ForEach-Object {
    Stop-Process -Id $_.OwningProcess -Force -ErrorAction SilentlyContinue
}
Get-NetTCPConnection -LocalPort 18770 -State Listen -ErrorAction SilentlyContinue | ForEach-Object {
    Stop-Process -Id $_.OwningProcess -Force -ErrorAction SilentlyContinue
}
Get-CimInstance Win32_Process | Where-Object { $_.Name -match "^python" -and ([string]$_.CommandLine -match "phone_server\.py|ch_bridge_server\.py") } | ForEach-Object {
    Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue
}
for ($w = 0; $w -lt 10; $w++) {
    $still = Get-NetTCPConnection -LocalPort 18770,18771 -State Listen -ErrorAction SilentlyContinue
    if (-not $still) { break }
    Start-Sleep -Milliseconds 500
}
Start-Sleep -Seconds 1

foreach ($dir in $SunoDirs) {
    Write-Host "Updating Suno2CH in: $dir" -ForegroundColor Cyan
    foreach ($f in $SunoFiles) {
        Install-UpdatedFile -RepoRelPath "suno2ch\$f" -DestPath (Join-Path $dir $f)
    }
    foreach ($rtFile in @("fileSafety.cjs", "assetInstaller.cjs", "archiveSafety.cjs")) {
        $rtPath = Join-Path $dir "autochart_runtime\electron\$rtFile"
        if (Test-Path $rtPath) {
            Install-UpdatedFile -RepoRelPath "suno2ch\autochart_runtime\electron\$rtFile" -DestPath $rtPath
        }
    }
    $licDir = Join-Path $dir "autochart_runtime\engine\licenses"
    if (Test-Path $licDir) {
        $utf8NoBom = New-Object System.Text.UTF8Encoding($false)
        Get-ChildItem $licDir -Filter "*.txt" -File | ForEach-Object {
            $raw = [System.IO.File]::ReadAllText($_.FullName)
            if ($raw.Contains("`r`n")) {
                [System.IO.File]::WriteAllText($_.FullName, ($raw -replace "`r`n", "`n"), $utf8NoBom)
            }
        }
    }
}

foreach ($dir in $BridgeDirs) {
    Write-Host "Updating PC Bridge in: $dir" -ForegroundColor Cyan
    Install-UpdatedFile -RepoRelPath "pc-daemon\ch_bridge_server.py" -DestPath (Join-Path $dir "ch_bridge_server.py")
}

# Restart Suno2CH server (Scheduled Task first, otherwise detached WMI launch)
$sunoTask = Get-ScheduledTask -TaskName "Suno2CH_Server" -ErrorAction SilentlyContinue
if ($sunoTask) {
    Write-Host "Starting Scheduled Task: Suno2CH_Server" -ForegroundColor Green
    Start-ScheduledTask -TaskName "Suno2CH_Server"
} elseif ($RunningSuno.Count -gt 0) {
    $primary = $RunningSuno[0]
    $exe = $primary.Exe
    if ($exe -match "python\.exe$") {
        $w = $exe -replace "python\.exe$", "pythonw.exe"
        if (Test-Path $w) { $exe = $w }
    }
    $cmd = "`"$exe`" `"$($primary.Script)`""
    Write-Host "Starting Suno2CH detached..." -ForegroundColor Green
    [void](Invoke-CimMethod -ClassName Win32_Process -MethodName Create -Arguments @{
        CommandLine      = $cmd
        CurrentDirectory = $primary.Dir
    })
} else {
    $dir = ($SunoDirs | Select-Object -First 1)
    if ($dir) {
        $py = Join-Path $dir "venv\Scripts\pythonw.exe"
        if (-not (Test-Path $py)) { $py = "pythonw.exe" }
        $script = Join-Path $dir "phone_server.py"
        [void](Invoke-CimMethod -ClassName Win32_Process -MethodName Create -Arguments @{
            CommandLine      = "`"$py`" `"$script`""
            CurrentDirectory = $dir
        })
    }
}

# Restart PC Bridge daemon detached
$bridgeTask = Get-ScheduledTask -TaskName "CH_Bridge_Daemon" -ErrorAction SilentlyContinue
$localBridgeStarter = $null
foreach ($bd in $BridgeDirs) {
    $cand = Join-Path (Split-Path -Parent $bd) "local\start_bridge.ps1"
    if (Test-Path $cand) { $localBridgeStarter = $cand; break }
}
if ($bridgeTask) {
    Write-Host "Starting Scheduled Task: CH_Bridge_Daemon" -ForegroundColor Green
    Start-ScheduledTask -TaskName "CH_Bridge_Daemon"
} elseif ($localBridgeStarter) {
    Write-Host "Starting PC Bridge via local\start_bridge.ps1..." -ForegroundColor Green
    [void](Invoke-CimMethod -ClassName Win32_Process -MethodName Create -Arguments @{
        CommandLine      = "powershell.exe -NoProfile -WindowStyle Hidden -ExecutionPolicy Bypass -File `"$localBridgeStarter`""
        CurrentDirectory = (Split-Path -Parent $localBridgeStarter)
    })
} elseif ($RunningBridge.Count -gt 0) {
    $primary = $RunningBridge[0]
    $exe = $primary.Exe
    if ($exe -match "python\.exe$") {
        $w = $exe -replace "python\.exe$", "pythonw.exe"
        if (Test-Path $w) { $exe = $w }
    }
    $cmd = "`"$exe`" `"$($primary.Script)`""
    Write-Host "Starting PC Bridge detached..." -ForegroundColor Green
    [void](Invoke-CimMethod -ClassName Win32_Process -MethodName Create -Arguments @{
        CommandLine      = $cmd
        CurrentDirectory = $primary.Dir
    })
} else {
    $dir = ($BridgeDirs | Select-Object -First 1)
    if ($dir) {
        $vbs = Join-Path $dir "Start_CH_Bridge_Daemon.vbs"
        if (Test-Path $vbs) {
            [void](Invoke-CimMethod -ClassName Win32_Process -MethodName Create -Arguments @{
                CommandLine      = "wscript.exe `"$vbs`""
                CurrentDirectory = $dir
            })
        } else {
            $script = Join-Path $dir "ch_bridge_server.py"
            [void](Invoke-CimMethod -ClassName Win32_Process -MethodName Create -Arguments @{
                CommandLine      = "pythonw.exe `"$script`""
                CurrentDirectory = $dir
            })
        }
    }
}

# Verify health and v2.7.0 /takes endpoint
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
Write-Host "Waiting for Suno2CH health check..." -ForegroundColor Cyan
$Health = $null
for ($i = 0; $i -lt 20; $i++) {
    Start-Sleep -Seconds 2
    try {
        $Health = Invoke-RestMethod -Uri "http://127.0.0.1:18770/suno/api/health" -Headers $AuthHeaders -TimeoutSec 5
        if ($Health.ok) { break }
    } catch {}
}

if (-not $Health -or -not $Health.ok) {
    Write-Host "Warning: http://127.0.0.1:18770/suno/api/health did not respond yet." -ForegroundColor Yellow
    Write-Host "Trying direct port 18771..." -ForegroundColor Yellow
    try { $Health = Invoke-RestMethod -Uri "http://127.0.0.1:18771/api/health" -Headers $AuthHeaders -TimeoutSec 5 } catch {}
}

if ($Health -and $Health.ok) {
    Write-Host "=== Suno2CH is LIVE ($($Health.song_count) songs) ===" -ForegroundColor Green
    $base = "http://127.0.0.1:18770/suno"
    try {
        $songsResp = Invoke-RestMethod -Uri "$base/api/songs" -Headers $AuthHeaders -TimeoutSec 8
        if ($songsResp.songs -and $songsResp.songs.Count -gt 0) {
            $folder = [uri]::EscapeDataString($songsResp.songs[0].folder)
            $takesResp = Invoke-RestMethod -Uri "$base/api/songs/$folder/takes" -Headers $AuthHeaders -TimeoutSec 8
            if ($takesResp.ok) {
                Write-Host "=== v2.7.0 Drafts & A/B Compare VERIFIED (/takes OK) ===" -ForegroundColor Green
            }
        } else {
            Write-Host "v2.7.0 files installed (no songs in library yet to probe /takes)." -ForegroundColor Green
        }
    } catch {
        Write-Host "Note: /takes check returned: $($_.Exception.Message)" -ForegroundColor Yellow
    }
} else {
    Write-Host "=== Update finished, but server did not answer yet. Check logs or restart PC. ===" -ForegroundColor Red
    exit 1
}
