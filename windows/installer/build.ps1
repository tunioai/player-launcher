# Packs build\windows\x64\runner\Release into the setup .exe.
# Run from the repository root after `flutter build windows --release`;
# prints the path of the installer it wrote.
$ErrorActionPreference = 'Stop'

$pubspec = (Select-String -Path pubspec.yaml -Pattern '^version:\s*(\S+)').Matches[0].Groups[1].Value
$version, $build = $pubspec -split '\+'
if (-not $build) { $build = '0' }

$iscc = Get-Command ISCC.exe -ErrorAction SilentlyContinue | Select-Object -ExpandProperty Source
if (-not $iscc) {
  $iscc = @("${env:ProgramFiles(x86)}\Inno Setup 6\ISCC.exe", "$env:ProgramFiles\Inno Setup 6\ISCC.exe",
            "$env:LOCALAPPDATA\Programs\Inno Setup 6\ISCC.exe") |
    Where-Object { Test-Path $_ } | Select-Object -First 1
}
if (-not $iscc) { throw 'Inno Setup 6 is not installed (winget install JRSoftware.InnoSetup)' }

& $iscc /Q "/DAppVersion=$version" "/DAppBuild=$build" windows\installer\tunio_spot.iss
if ($LASTEXITCODE -ne 0) { throw "ISCC failed with exit code $LASTEXITCODE" }

Resolve-Path "build\windows\installer\TunioSpot-Setup-$version.exe" | Select-Object -ExpandProperty Path
