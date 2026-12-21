; Tunio Spot installer for Windows x64 (Inno Setup 6).
;
;   ISCC.exe /DAppVersion=1.14.1 /DAppBuild=51 windows\installer\tunio_spot.iss
;
; Takes the output of `flutter build windows --release` and writes
; build\windows\installer\TunioSpot-Setup-<version>.exe. Installing over an
; older version (or over a point that ran the zip) is an upgrade: the player is
; stopped, the files replaced and the player started again. Settings, the PIN
; and the cache live in %APPDATA%\Tunio AI\Tunio Spot and survive both upgrade
; and uninstall.
;
; Silent install for remote rollouts: TunioSpot-Setup-<version>.exe /VERYSILENT

#ifndef AppVersion
  #error Pass the version: ISCC /DAppVersion=1.2.3 /DAppBuild=45 tunio_spot.iss
#endif
#ifndef AppBuild
  #define AppBuild "0"
#endif
#ifndef SourceDir
  #define SourceDir "..\..\build\windows\x64\runner\Release"
#endif

#define AppName "Tunio Spot"
#define AppExe "tunio_spot.exe"
; Must equal autostart::Command() in windows/runner/autostart.cpp, or the
; player's settings show launch at startup as off.
#define RunKey "Software\Microsoft\Windows\CurrentVersion\Run"
#define RunValue "TunioSpot"

[Setup]
; Never change: Windows tells installs of the same app apart by this id.
AppId={{8C1E5C44-2F0B-4B8E-9C55-6D1F2A7B3E10}
AppName={#AppName}
AppVersion={#AppVersion}
AppVerName={#AppName} {#AppVersion}
AppPublisher=Tunio AI
AppPublisherURL=https://tunio.ai
AppSupportURL=https://docs.tunio.ai
VersionInfoVersion={#AppVersion}.{#AppBuild}
VersionInfoProductName={#AppName}
VersionInfoCompany=Tunio AI
DefaultDirName={autopf}\{#AppName}
DefaultGroupName={#AppName}
DisableProgramGroupPage=yes
DisableDirPage=auto
PrivilegesRequired=admin
; The launch-at-startup value goes to the current user's hive on purpose: that
; is where the player itself reads and writes it.
UsedUserAreasWarning=no
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
MinVersion=10.0
SetupIconFile=..\runner\resources\app_icon.ico
UninstallDisplayIcon={app}\{#AppExe}
UninstallDisplayName={#AppName}
WizardStyle=modern
Compression=lzma2/max
SolidCompression=yes
CloseApplications=yes
RestartApplications=no
OutputDir=..\..\build\windows\installer
OutputBaseFilename=TunioSpot-Setup-{#AppVersion}

[Languages]
Name: "ru"; MessagesFile: "compiler:Languages\Russian.isl"
Name: "en"; MessagesFile: "compiler:Default.isl"

[CustomMessages]
ru.AutostartTask=Запускать Tunio Spot при входе в Windows
en.AutostartTask=Start Tunio Spot when I sign in to Windows
ru.WebView2Missing=Не удалось установить Microsoft Edge WebView2 Runtime. Музыка будет играть, но экраны с видео и картинками не откроются, пока он не установлен.
en.WebView2Missing=Microsoft Edge WebView2 Runtime could not be installed. Music will play, but screens with video and images will not open until it is installed.

[Tasks]
Name: "autostart"; Description: "{cm:AutostartTask}"
Name: "desktopicon"; Description: "{cm:CreateDesktopIcon}"; GroupDescription: "{cm:AdditionalIcons}"

[Files]
Source: "{#SourceDir}\*"; DestDir: "{app}"; Flags: ignoreversion recursesubdirs createallsubdirs

[InstallDelete]
; Flutter rewrites its asset bundle wholesale; leftovers from an older build
; would otherwise be served next to the new ones.
Type: filesandordirs; Name: "{app}\data\flutter_assets"

[Icons]
Name: "{autoprograms}\{#AppName}"; Filename: "{app}\{#AppExe}"
Name: "{autodesktop}\{#AppName}"; Filename: "{app}\{#AppExe}"; Tasks: desktopicon

[Registry]
Root: HKCU; Subkey: "{#RunKey}"; ValueType: string; ValueName: "{#RunValue}"; ValueData: """{app}\{#AppExe}"" --minimized"; Flags: uninsdeletevalue; Tasks: autostart

[Run]
Filename: "{app}\{#AppExe}"; Description: "{cm:LaunchProgram,{#AppName}}"; Flags: nowait postinstall skipifsilent runasoriginaluser
; A silent rollout leaves the point playing, not stopped.
Filename: "{app}\{#AppExe}"; Flags: nowait runasoriginaluser; Check: WizardSilent

[Code]
const
  WebView2ClientKey = 'Microsoft\EdgeUpdate\Clients\{F3017226-FE2A-4295-8BDF-00C3A9A7E4C5}';
  WebView2BootstrapperUrl = 'https://go.microsoft.com/fwlink/p/?LinkId=2124703';

procedure StopPlayer;
var
  ResultCode: Integer;
begin
  Exec(ExpandConstant('{sys}\taskkill.exe'), '/F /T /IM {#AppExe}', '', SW_HIDE,
    ewWaitUntilTerminated, ResultCode);
  // The image stays locked for a moment after the process is gone.
  Sleep(1500);
end;

function WebView2Installed: Boolean;
var
  Version: String;
begin
  Result :=
    (RegQueryStringValue(HKLM, 'SOFTWARE\WOW6432Node\' + WebView2ClientKey, 'pv', Version) or
     RegQueryStringValue(HKLM, 'SOFTWARE\' + WebView2ClientKey, 'pv', Version) or
     RegQueryStringValue(HKCU, 'Software\' + WebView2ClientKey, 'pv', Version)) and
    (Version <> '') and (Version <> '0.0.0.0');
end;

// Windows 11 ships the runtime; older Windows 10 installs may not have it, and
// the player's screens are built on it.
procedure EnsureWebView2;
var
  ResultCode: Integer;
  Installed: Boolean;
begin
  if WebView2Installed then
    Exit;
  Installed := False;
  try
    DownloadTemporaryFile(WebView2BootstrapperUrl, 'MicrosoftEdgeWebview2Setup.exe', '', nil);
    Installed := Exec(ExpandConstant('{tmp}\MicrosoftEdgeWebview2Setup.exe'), '/silent /install', '',
      SW_HIDE, ewWaitUntilTerminated, ResultCode) and (ResultCode = 0);
  except
    Log('WebView2 download failed: ' + GetExceptionMessage);
  end;
  if not Installed then
  begin
    Log('WebView2 Runtime is not installed');
    if not WizardSilent then
      MsgBox(CustomMessage('WebView2Missing'), mbInformation, MB_OK);
  end;
end;

function PrepareToInstall(var NeedsRestart: Boolean): String;
begin
  StopPlayer;
  Result := '';
end;

procedure CurStepChanged(CurStep: TSetupStep);
begin
  if CurStep = ssPostInstall then
  begin
    // Unticking the task on an upgrade has to switch autostart off, not leave
    // the value from the previous install behind.
    if not WizardIsTaskSelected('autostart') then
      RegDeleteValue(HKCU, '{#RunKey}', '{#RunValue}');
    EnsureWebView2;
  end;
end;

function InitializeUninstall: Boolean;
begin
  StopPlayer;
  Result := True;
end;

procedure CurUninstallStepChanged(CurUninstallStep: TUninstallStep);
begin
  if CurUninstallStep = usPostUninstall then
    RegDeleteValue(HKCU, '{#RunKey}', '{#RunValue}');
end;
