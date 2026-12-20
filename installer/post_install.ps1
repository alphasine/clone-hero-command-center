# Post-install setup for Clone Hero Command Center on Windows.
param(
    [string]$InstallDir = (Split-Path -Parent $PSScriptRoot)
)

$ErrorActionPreference = "SilentlyContinue"

# 1. Create config.json on first install without overwriting an existing one
$ConfigExample = Join-Path $InstallDir "config.example.json"
$ConfigJson    = Join-Path $InstallDir "config.json"
if ((Test-Path $ConfigExample) -and (-not (Test-Path $ConfigJson))) {
    Copy-Item -Path $ConfigExample -Destination $ConfigJson -Force
}

# 2. Copy optional starter songs into Documents\Clone Hero\Songs\Command Center Originals\
$StarterDir = Join-Path $InstallDir "starter-songs"
if (Test-Path $StarterDir) {
    $SongFolders = Get-ChildItem -Path $StarterDir -Directory
    if ($SongFolders.Count -gt 0) {
        $Docs = [Environment]::GetFolderPath("MyDocuments")
        $DestRoot = Join-Path $Docs "Clone Hero\Songs\Command Center Originals"
        New-Item -ItemType Directory -Path $DestRoot -Force | Out-Null
        foreach ($folder in $SongFolders) {
            $dest = Join-Path $DestRoot $folder.Name
            if (-not (Test-Path $dest)) {
                Copy-Item -Path $folder.FullName -Destination $dest -Recurse -Force
            }
        }
    }
}

# 3. Add Windows Firewall inbound TCP rules for ports 18770 and 18771
#    Private profile + Public profile scoped to LocalSubnet so fresh PCs pair immediately.
$RuleDefs = @(
    @{ Name = "Clone Hero Command Center Bridge (TCP 18770 Private)"; Port = 18770; Profile = "private"; RemoteIp = "any" },
    @{ Name = "Clone Hero Command Center Bridge (TCP 18770 LocalSubnet)"; Port = 18770; Profile = "public"; RemoteIp = "localsubnet" },
    @{ Name = "Clone Hero Command Center Suno2CH (TCP 18771 Private)"; Port = 18771; Profile = "private"; RemoteIp = "any" },
    @{ Name = "Clone Hero Command Center Suno2CH (TCP 18771 LocalSubnet)"; Port = 18771; Profile = "public"; RemoteIp = "localsubnet" }
)
& netsh advfirewall firewall delete rule name="Clone Hero Command Center Bridge (TCP 18770)" 2>$null | Out-Null
foreach ($rd in $RuleDefs) {
    & netsh advfirewall firewall delete rule name="$($rd.Name)" 2>$null | Out-Null
    & netsh advfirewall firewall add rule name="$($rd.Name)" dir=in action=allow protocol=TCP localport=$($rd.Port) profile=$($rd.Profile) remoteip=$($rd.RemoteIp) 2>$null | Out-Null
}

# 4. Register auto-start on login (HKCU Run)
$StartScript = Join-Path $InstallDir "scripts\start_daemon.ps1"
$RunCmd = 'powershell.exe -NoProfile -WindowStyle Hidden -ExecutionPolicy Bypass -File "' + $StartScript + '" -InstallDir "' + $InstallDir + '"'
$RunKey = "HKCU:\Software\Microsoft\Windows\CurrentVersion\Run"
New-ItemProperty -Path $RunKey -Name "CloneHeroCommandCenter" -Value $RunCmd -PropertyType String -Force | Out-Null

# 5. Start PC Bridge Daemon and open http://localhost:18770/pair in the default browser
$OpenQrScript = Join-Path $InstallDir "scripts\open_pair_qr.ps1"
if (Test-Path $OpenQrScript) {
    & $OpenQrScript -InstallDir $InstallDir
}

exit 0
