# Starts the Clone Hero Command Center PC Bridge Daemon silently if not already running.
param(
    [string]$InstallDir = (Split-Path -Parent $PSScriptRoot)
)

$ErrorActionPreference = "SilentlyContinue"
$Port = 18770
$PairInfoUrl = "http://127.0.0.1:$Port/api/pair-info"

# If already running, exit cleanly
try {
    $resp = Invoke-WebRequest -Uri $PairInfoUrl -UseBasicParsing -TimeoutSec 2
    if ($resp.StatusCode -eq 200) {
        exit 0
    }
} catch {}

$ServerPy = Join-Path $InstallDir "pc-daemon\ch_bridge_server.py"
$ApkPath  = Join-Path $InstallDir "app\CloneHeroCommandCenter.apk"

if (-not (Test-Path $ServerPy)) {
    Write-Error "Bridge daemon script not found: $ServerPy"
    exit 1
}

$env:CH_BRIDGE_APK_PATH = $ApkPath

# Locate Python (prefer pythonw.exe for windowless background execution)
$PythonExe = $null
$QuotedPy = '"' + $ServerPy + '"'
$PythonArgs = @($QuotedPy)

$cmdPythonw = Get-Command pythonw.exe -ErrorAction SilentlyContinue
if ($cmdPythonw) {
    $PythonExe = $cmdPythonw.Source
} else {
    $cmdPython = Get-Command python.exe -ErrorAction SilentlyContinue
    if ($cmdPython) {
        $PythonExe = $cmdPython.Source
    } else {
        $cmdPy = Get-Command py.exe -ErrorAction SilentlyContinue
        if ($cmdPy) {
            $PythonExe = $cmdPy.Source
            $PythonArgs = @("-3", $QuotedPy)
        }
    }
}

if (-not $PythonExe) {
    Write-Error "Python 3 not found on PATH. Please install Python 3 from https://www.python.org/downloads/ and re-run."
    exit 1
}

Start-Process -FilePath $PythonExe -ArgumentList $PythonArgs -WorkingDirectory (Join-Path $InstallDir "pc-daemon") -WindowStyle Hidden

# Also start Suno2CH server if installed alongside the Bridge daemon
$SunoDir = Join-Path $InstallDir "Suno2CH"
if (-not (Test-Path (Join-Path $SunoDir "phone_server.py"))) {
    $SunoDir = Join-Path $InstallDir "suno2ch"
}
$SunoPy = Join-Path $SunoDir "phone_server.py"
if (Test-Path $SunoPy) {
    $sunoUp = $false
    try {
        $sr = Invoke-WebRequest -Uri "http://127.0.0.1:18771/api/health" -UseBasicParsing -TimeoutSec 2
        if ($sr.StatusCode -eq 200) { $sunoUp = $true }
    } catch {}
    if (-not $sunoUp) {
        $venvPyw = Join-Path $SunoDir "venv\Scripts\pythonw.exe"
        $sunoExe = if (Test-Path $venvPyw) { $venvPyw } else { $PythonExe }
        $sunoArgs = @('"' + $SunoPy + '"')
        Start-Process -FilePath $sunoExe -ArgumentList $sunoArgs -WorkingDirectory $SunoDir -WindowStyle Hidden
    }
}
exit 0
