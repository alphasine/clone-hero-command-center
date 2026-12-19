# Ensures the PC Bridge Daemon is running and opens the offline QR phone-pairing page.
param(
    [string]$InstallDir = (Split-Path -Parent $PSScriptRoot)
)

$ErrorActionPreference = "SilentlyContinue"
$Port = 18770
$PairInfoUrl = "http://127.0.0.1:$Port/api/pair-info"
$PairPageUrl = "http://localhost:$Port/pair"

function Test-BridgeUp {
    try {
        $r = Invoke-WebRequest -Uri $PairInfoUrl -UseBasicParsing -TimeoutSec 2
        return ($r.StatusCode -eq 200)
    } catch {
        return $false
    }
}

if (-not (Test-BridgeUp)) {
    $StartScript = Join-Path $PSScriptRoot "start_daemon.ps1"
    if (Test-Path $StartScript) {
        & $StartScript -InstallDir $InstallDir
    }
    for ($i = 0; $i -lt 16; $i++) {
        Start-Sleep -Milliseconds 500
        if (Test-BridgeUp) { break }
    }
}

Start-Process $PairPageUrl
exit 0
