; ErciLink Windows Desktop v0.1.65 Inno Setup installer.
; Per-user install (no admin by default), user-selectable destination, real uninstaller and embedded icon.
; Silent: ErciLink-Setup-0.1.65.exe /VERYSILENT /SUPPRESSMSGBOXES /NORESTART /DIR="D:\ErciLink"
#define MyAppName "ErciLink"
#define MyAppVersion "0.1.69"
#define MyAppPublisher "ErciLink"
#define MyAppExeName "erci-link-desktop.exe"

[Setup]
AppId={{51C523B1-7A80-4BC4-973E-925DEFF373AA}
AppName={#MyAppName}
AppVersion={#MyAppVersion}
AppVerName={#MyAppName} {#MyAppVersion}
AppPublisher={#MyAppPublisher}
VersionInfoVersion={#MyAppVersion}.0
VersionInfoDescription=ErciLink Windows Desktop Installer
DefaultDirName={localappdata}\Programs\ErciLink
DefaultGroupName=ErciLink
DisableDirPage=no
DisableProgramGroupPage=yes
PrivilegesRequired=lowest
OutputDir=..\..\build
OutputBaseFilename=ErciLink-Setup-{#MyAppVersion}
SetupIconFile=erci-link.ico
UninstallDisplayIcon={app}\{#MyAppExeName}
UninstallDisplayName=ErciLink 桌面端
Uninstallable=yes
CreateUninstallRegKey=yes
Compression=lzma2/max
SolidCompression=yes
WizardStyle=modern
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
AppMutex=Local\ErciLinkRustDesktopSingleInstanceR6

[Languages]
Name: "chinesesimp"; MessagesFile: "compiler:Languages\ChineseSimplified.isl"

[Tasks]
Name: "desktopicon"; Description: "创建桌面快捷方式"; GroupDescription: "附加图标："; Flags: unchecked

[Files]
Source: "..\target-msvc\release\{#MyAppExeName}"; DestDir: "{app}"; Flags: ignoreversion
Source: "..\README.md"; DestDir: "{app}"; Flags: ignoreversion
Source: "erci-link.ico"; DestDir: "{app}"; Flags: ignoreversion

[Icons]
Name: "{autoprograms}\ErciLink"; Filename: "{app}\{#MyAppExeName}"; IconFilename: "{app}\{#MyAppExeName}"; WorkingDir: "{app}"
Name: "{autoprograms}\卸载 ErciLink"; Filename: "{uninstallexe}"; IconFilename: "{app}\{#MyAppExeName}"
Name: "{autodesktop}\ErciLink"; Filename: "{app}\{#MyAppExeName}"; IconFilename: "{app}\{#MyAppExeName}"; WorkingDir: "{app}"; Tasks: desktopicon

[Run]
Filename: "{app}\{#MyAppExeName}"; Parameters: "--install-context-menu"; Flags: runhidden waituntilterminated; StatusMsg: "正在注册鼠标右键“发送到 ErciLink”…"
Filename: "{app}\{#MyAppExeName}"; Description: "启动 ErciLink"; Flags: nowait postinstall skipifsilent

[UninstallRun]
Filename: "{app}\{#MyAppExeName}"; Parameters: "--uninstall-context-menu"; Flags: runhidden waituntilterminated; RunOnceId: "RemoveErciContextMenu"

[UninstallDelete]
Type: filesandordirs; Name: "{app}\information"
