#ifndef AiraBuildDir
  #define AiraBuildDir "..\dist\AIRA"
#endif
#ifndef AiraExeName
  #define AiraExeName "AIRA.exe"
#endif
#ifndef AiraOutputName
  #define AiraOutputName "AIRA-Setup"
#endif

#define AiraExePath AiraBuildDir + "\" + AiraExeName

[Setup]
AppId={{5E50B318-A93E-4EDB-8479-63B7D87F8A26}
AppName=AIRA Personal Assistant
AppVersion=0.1.0
AppPublisher=AIRA
AppMutex=Local\AIRA-Personal-Assistant
CloseApplications=yes
DefaultDirName={%LOCALAPPDATA}\Programs\AIRA
DefaultGroupName=AIRA Personal Assistant
DisableProgramGroupPage=yes
PrivilegesRequired=lowest
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64
OutputDir=..\dist\installer
OutputBaseFilename={#AiraOutputName}
Compression=lzma2/ultra64
SolidCompression=yes
WizardStyle=modern
SetupIconFile=..\aira\assets\aira.ico
UninstallDisplayIcon={app}\{#AiraExeName}
SetupLogging=yes

[Languages]
Name: "english"; MessagesFile: "compiler:Default.isl"

[Tasks]
Name: "desktopicon"; Description: "Create a desktop shortcut"; GroupDescription: "Additional shortcuts:"; Flags: unchecked

[Files]
Source: "{#AiraBuildDir}\*"; DestDir: "{app}"; Flags: ignoreversion recursesubdirs createallsubdirs

[Icons]
Name: "{autoprograms}\AIRA Personal Assistant"; Filename: "{app}\{#AiraExeName}"
Name: "{autodesktop}\AIRA Personal Assistant"; Filename: "{app}\{#AiraExeName}"; Tasks: desktopicon

[Run]
Filename: "{app}\{#AiraExeName}"; Description: "Launch AIRA Personal Assistant"; Flags: postinstall nowait skipifsilent

[Registry]
Root: HKCU; Subkey: "Software\Microsoft\Windows\CurrentVersion\Run"; ValueName: "AIRA"; Flags: uninsdeletevalue

[Code]
procedure StopRunningAira();
var
  ResultCode: Integer;
begin
  Exec('taskkill.exe', '/IM AIRA.exe /IM AIRA-Voice.exe /IM AIRA-Wake.exe /IM llama-server.exe /F', '', SW_HIDE, ewWaitUntilTerminated, ResultCode);
end;

function PrepareToInstall(var NeedsRestart: Boolean): String;
begin
  StopRunningAira();
  Result := '';
end;

procedure CurUninstallStepChanged(CurUninstallStep: TUninstallStep);
begin
  if CurUninstallStep = usUninstall then
    StopRunningAira();
end;

