; Inno Setup script: wraps the PyInstaller folder into SK-Downloader-Setup.exe
#define AppVersion GetEnv("APP_VERSION")
#if AppVersion == ""
  #define AppVersion "1.0.0"
#endif

[Setup]
AppId={{6B0E1F55-3C2E-4D3A-9E8B-5A1D2C7F9A10}
AppName=SK Downloader
AppVersion={#AppVersion}
AppPublisher=SK Tech
DefaultDirName={autopf}\SK Downloader
DefaultGroupName=SK Downloader
OutputDir=..\dist-installer
OutputBaseFilename=SK-Downloader-Setup
SetupIconFile=icon.ico
UninstallDisplayIcon={app}\SK Downloader.exe
Compression=lzma2/max
SolidCompression=yes
WizardStyle=modern
PrivilegesRequiredOverridesAllowed=dialog
ArchitecturesInstallIn64BitMode=x64compatible

[Tasks]
Name: "desktopicon"; Description: "Create a desktop shortcut"; GroupDescription: "Shortcuts:"

[Files]
Source: "..\dist\SK Downloader\*"; DestDir: "{app}"; Flags: recursesubdirs ignoreversion

[Icons]
Name: "{group}\SK Downloader"; Filename: "{app}\SK Downloader.exe"
Name: "{autodesktop}\SK Downloader"; Filename: "{app}\SK Downloader.exe"; Tasks: desktopicon

[Run]
; Phone remote: let the phone reach this computer (encrypted, password + Allow still required).
; First remove old rules for the program (a dismissed Windows popup leaves "Block" rules behind).
Filename: "{sys}\netsh.exe"; Parameters: "advfirewall firewall delete rule name=all program=""{app}\SK Downloader.exe"""; Flags: runhidden; Check: IsAdminInstallMode
Filename: "{sys}\netsh.exe"; Parameters: "advfirewall firewall add rule name=""SK Downloader phone remote"" dir=in action=allow program=""{app}\SK Downloader.exe"" protocol=TCP localport=47390 profile=any"; Flags: runhidden; Check: IsAdminInstallMode
Filename: "{sys}\netsh.exe"; Parameters: "advfirewall firewall add rule name=""SK Downloader phone finder"" dir=in action=allow program=""{app}\SK Downloader.exe"" protocol=UDP localport=47391 profile=any"; Flags: runhidden; Check: IsAdminInstallMode
Filename: "{app}\SK Downloader.exe"; Description: "Start SK Downloader now"; Flags: nowait postinstall skipifsilent

[UninstallRun]
Filename: "{sys}\netsh.exe"; Parameters: "advfirewall firewall delete rule name=all program=""{app}\SK Downloader.exe"""; Flags: runhidden; RunOnceId: "RemoveFirewallRules"
