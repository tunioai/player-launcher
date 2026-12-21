# Installs, upgrades over and uninstalls a setup .exe the way a point would,
# failing on the first thing that is not where it should be.
#   windows\installer\smoke-test.ps1 build\windows\installer\TunioSpot-Setup-1.14.1.exe
param([Parameter(Mandatory)][string]$Setup)
$ErrorActionPreference = 'Stop'

$app = "$env:ProgramFiles\Tunio Spot"
$exe = "$app\tunio_spot.exe"
$runKey = 'HKCU:\Software\Microsoft\Windows\CurrentVersion\Run'
$uninstallKey = 'HKLM:\SOFTWARE\Microsoft\Windows\CurrentVersion\Uninstall\{8C1E5C44-2F0B-4B8E-9C55-6D1F2A7B3E10}_is1'

function Check($ok, $what) {
  if (-not $ok) { throw "FAIL: $what" }
  Write-Host "ok: $what"
}

function Run($file, $log) {
  # Not -Wait: it also waits for the player the setup starts, which never exits.
  $p = Start-Process $file -ArgumentList '/VERYSILENT', '/SUPPRESSMSGBOXES', '/NORESTART', "/LOG=$log" -PassThru
  if (-not $p.WaitForExit(600000)) { Get-Content $log -ErrorAction SilentlyContinue | Write-Host; throw "FAIL: $file still running after 10 minutes" }
  if ($p.ExitCode -ne 0) { Get-Content $log -ErrorAction SilentlyContinue | Write-Host; throw "FAIL: $file exited with $($p.ExitCode)" }
}

function PlayerRunning {
  for ($i = 0; $i -lt 20; $i++) {
    if (Get-Process tunio_spot -ErrorAction SilentlyContinue) { return $true }
    Start-Sleep 1
  }
  $false
}

$Setup = (Resolve-Path $Setup).Path

Run $Setup "$env:TEMP\spot-install.log"
foreach ($f in 'tunio_spot.exe', 'tunio_spot.com', 'flutter_windows.dll', 'data\app.so', 'msvcp140.dll', 'vcruntime140.dll', 'vcruntime140_1.dll') {
  Check (Test-Path "$app\$f") "installed $f"
}
Check ((Get-ItemProperty $runKey -ErrorAction SilentlyContinue).TunioSpot -eq "`"$exe`" --minimized") 'launch at sign-in points at the installed player'
Check (Test-Path "$env:ProgramData\Microsoft\Windows\Start Menu\Programs\Tunio Spot.lnk") 'Start menu shortcut'
Check (Test-Path $uninstallKey) 'listed in Apps & features'
Check (PlayerRunning) 'player started after a silent install'

Run $Setup "$env:TEMP\spot-upgrade.log"
Check (Test-Path $exe) 'upgrade over a running player'
Check (PlayerRunning) 'player started again after the upgrade'

# The uninstaller hands over to a copy of itself in %TEMP% and returns at once.
Run "$app\unins000.exe" "$env:TEMP\spot-uninstall.log"
for ($i = 0; $i -lt 30 -and ((Test-Path $uninstallKey) -or (Test-Path $exe)); $i++) { Start-Sleep 1 }
# The uninstaller exits a moment after its last step.
for ($i = 0; $i -lt 30 -and (Get-Process unins000, '_iu*' -ErrorAction SilentlyContinue); $i++) { Start-Sleep 1 }
Check (-not (Test-Path $exe)) 'uninstall removed the player'
Check (-not (Get-Process tunio_spot -ErrorAction SilentlyContinue)) 'uninstall stopped the player'
Check ($null -eq (Get-ItemProperty $runKey -ErrorAction SilentlyContinue).TunioSpot) 'uninstall removed launch at sign-in'
Check (-not (Test-Path $uninstallKey)) 'uninstall removed the Apps & features entry'
Write-Host 'installer smoke test passed'
