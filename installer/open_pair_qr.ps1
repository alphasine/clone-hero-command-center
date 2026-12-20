# Ensures the PC Bridge Daemon is running and opens the offline QR phone-pairing page.
param(
    [string]$InstallDir = (Split-Path -Parent $PSScriptRoot)
)

$ErrorActionPreference = "SilentlyContinue"
$Port = 18770
$PairInfoUrl = "http://127.0.0.1:$Port/api/pair-info"
$PairPageUrl = "http://localhost:$Port/pair"

function Get-BridgeAuthHeaders {
    param([string]$RootDir)
    $tok = $env:CH_BRIDGE_TOKEN
    if (-not $tok) { $tok = $env:BRIDGE_AUTH_TOKEN }
    if (-not $tok) {
        foreach ($cfgPath in @(
            (Join-Path $RootDir "config.json"),
            (Join-Path $env:USERPROFILE "CloneHeroBridge\config.json")
        )) {
            if ($cfgPath -and (Test-Path $cfgPath)) {
                try {
                    $cfg = Get-Content -Raw $cfgPath | ConvertFrom-Json
                    if ($cfg.auth_token -and -not ($cfg.auth_token -like "<*")) { $tok = [string]$cfg.auth_token; break }
                    if ($cfg.bridge_token -and -not ($cfg.bridge_token -like "<*")) { $tok = [string]$cfg.bridge_token; break }
                } catch {}
            }
        }
    }
    if ($tok -and -not ($tok -like "<*")) {
        return @{ Authorization = "Bearer $tok" }
    }
    return @{}
}

$AuthHeaders = Get-BridgeAuthHeaders -RootDir $InstallDir

function Test-BridgeUp {
    try {
        $r = Invoke-WebRequest -Uri $PairInfoUrl -Headers $AuthHeaders -UseBasicParsing -TimeoutSec 2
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
