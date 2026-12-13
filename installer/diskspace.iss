; DiskSpace Windows installer (Inno Setup 6.7+).
;
; Expects the GraalVM-native binary (Authenticode-signed in release builds) staged at:
;   installer\diskspace.exe
;
; Local build examples:
;   scripts\build-native -BuildInstaller
;   "C:\Program Files (x86)\Inno Setup 6\ISCC.exe" /DMyVersion=0.3.4 installer\diskspace.iss
; Release signing + installer build:
;   scripts\sign-release -Tag v0.3.4

#ifndef MyVersion
  #define MyVersion "0.3.4"
#endif

; Strip any pre-release suffix (e.g. "-SNAPSHOT") for Win32 numeric VersionInfoVersion.
#if Pos("-", MyVersion) > 0
  #define MyNumericVersion Copy(MyVersion, 1, Pos("-", MyVersion) - 1)
#else
  #define MyNumericVersion MyVersion
#endif

[Setup]
; Stable AppId — do NOT change so upgrades install cleanly over earlier versions.
AppId={{B5A4F1F2-9C3E-4D5A-9C0E-1F2D3E4A5B6C}
AppName=DiskSpace
AppVersion={#MyVersion}
AppVerName=DiskSpace {#MyVersion}
AppPublisher=Marcus Hirt
AppPublisherURL=https://hirt.se/
AppSupportURL=https://github.com/thegreystone/diskspace/issues
AppUpdatesURL=https://github.com/thegreystone/diskspace/releases
DefaultDirName={autopf}\DiskSpace
DefaultGroupName=DiskSpace
DisableWelcomePage=no
DisableProgramGroupPage=yes
LicenseFile=..\LICENSE
OutputDir=Output
OutputBaseFilename=diskspace-{#MyVersion}-windows-x86_64-setup
SetupIconFile=..\src\windows\assets\icon.ico
UninstallDisplayIcon={app}\diskspace.exe
VersionInfoVersion={#MyNumericVersion}
VersionInfoCompany=Marcus Hirt
VersionInfoDescription=DiskSpace Setup
VersionInfoCopyright=Copyright (C) 2026 Marcus Hirt
VersionInfoProductName=DiskSpace
VersionInfoProductTextVersion={#MyVersion}
Compression=lzma2
SolidCompression=yes
WizardStyle=modern dark
WizardBackColor=#090d1c
WizardImageFile=wizard-sidebar.png
WizardSmallImageFile=wizard-small.png
WizardImageBackColor=#050814
WizardSmallImageBackColor=#090d1c
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
PrivilegesRequiredOverridesAllowed=dialog

[Languages]
Name: "english"; MessagesFile: "compiler:Default.isl"

[Messages]
WelcomeLabel1=Welcome to DiskSpace
WelcomeLabel2=This will install [name/ver] on your computer.%n%nDiskSpace visualizes where your storage went with interactive sunburst, squarified treemap, and weighted Voronoi views.

[Tasks]
Name: "desktopicon"; Description: "Create a desktop shortcut"; GroupDescription: "Additional icons:"; Flags: unchecked

[Files]
; Splash artwork placed first with dontcopy + noencryption so InitializeWizard extracts it instantaneously.
Source: "splash.png"; Flags: dontcopy noencryption
Source: "diskspace.exe"; DestDir: "{app}"; Flags: ignoreversion

[Icons]
Name: "{group}\DiskSpace"; Filename: "{app}\diskspace.exe"
Name: "{group}\Uninstall DiskSpace"; Filename: "{uninstallexe}"
Name: "{autodesktop}\DiskSpace"; Filename: "{app}\diskspace.exe"; Tasks: desktopicon

[Run]
Filename: "{app}\diskspace.exe"; Description: "Launch DiskSpace"; Flags: nowait postinstall skipifsilent

[Code]
type
  TMsg = record
    hwnd: HWND;
    message: UINT;
    wParam: LongInt;
    lParam: LongInt;
    time: DWORD;
    pt: TPoint;
  end;

const
  GWL_EXSTYLE = -20;
  WS_EX_LAYERED = $00080000;
  WS_EX_TOOLWINDOW = $00000080;
  LWA_ALPHA = $00000002;
  PM_REMOVE = $0001;
  SPLASH_FADE_IN_MS = 240;
  SPLASH_HOLD_MS = 1500;
  SPLASH_FADE_OUT_MS = 200;

var
  SplashDismissed: Boolean;

function GetWindowLong(hWnd: HWND; nIndex: Integer): LongInt;
  external 'GetWindowLongW@user32.dll stdcall';
function SetWindowLong(hWnd: HWND; nIndex: Integer; dwNewLong: LongInt): LongInt;
  external 'SetWindowLongW@user32.dll stdcall';
function SetLayeredWindowAttributes(hWnd: HWND; crKey: DWORD; bAlpha: Byte; dwFlags: DWORD): BOOL;
  external 'SetLayeredWindowAttributes@user32.dll stdcall';
function PeekMessage(var lpMsg: TMsg; hWnd: HWND; wMsgFilterMin, wMsgFilterMax, wRemoveMsg: UINT): BOOL;
  external 'PeekMessageW@user32.dll stdcall';
function TranslateMessage(const lpMsg: TMsg): BOOL;
  external 'TranslateMessage@user32.dll stdcall';
function DispatchMessage(const lpMsg: TMsg): LongInt;
  external 'DispatchMessageW@user32.dll stdcall';
function GetTickCount: DWORD;
  external 'GetTickCount@kernel32.dll stdcall';

procedure PumpMessages;
var
  Msg: TMsg;
begin
  while PeekMessage(Msg, 0, 0, 0, PM_REMOVE) do begin
    TranslateMessage(Msg);
    DispatchMessage(Msg);
  end;
end;

procedure SplashDismissClick(Sender: TObject);
begin
  SplashDismissed := True;
end;

procedure SplashKeyPress(Sender: TObject; var Key: Char);
begin
  if (Key = #27) or (Key = #13) or (Key = ' ') then
    SplashDismissed := True;
end;

procedure SiteLinkClick(Sender: TObject);
var
  ErrorCode: Integer;
begin
  ShellExecAsOriginalUser('open', 'https://github.com/thegreystone/diskspace', '', '', SW_SHOWNORMAL, ewNoWait, ErrorCode);
end;

procedure ShowSplashScreen;
var
  SplashForm: TForm;
  SplashImage: TBitmapImage;
  SplashPath: String;
  ExStyle: LongInt;
  StartTick, Elapsed: DWORD;
  Alpha: Integer;
begin
  ExtractTemporaryFile('splash.png');
  SplashPath := ExpandConstant('{tmp}\splash.png');
  if not FileExists(SplashPath) then
    Exit;

  SplashDismissed := False;
  SplashForm := TForm.Create(nil);
  try
    SplashForm.BorderStyle := bsNone;
    SplashForm.FormStyle := fsStayOnTop;
    SplashForm.Color := StrToColor('#050814');
    SplashForm.ClientWidth := ScaleX(640);
    SplashForm.ClientHeight := ScaleY(360);
    SplashForm.Position := poScreenCenter;
    SplashForm.KeyPreview := True;
    SplashForm.OnKeyPress := @SplashKeyPress;
    SplashForm.OnClick := @SplashDismissClick;

    SplashImage := TBitmapImage.Create(SplashForm);
    SplashImage.Parent := SplashForm;
    SplashImage.Left := 0;
    SplashImage.Top := 0;
    SplashImage.Width := SplashForm.ClientWidth;
    SplashImage.Height := SplashForm.ClientHeight;
    SplashImage.Stretch := True;
    SplashImage.Cursor := crHand;
    SplashImage.OnClick := @SplashDismissClick;
    SplashImage.PngImage.LoadFromFile(SplashPath);

    ExStyle := GetWindowLong(SplashForm.Handle, GWL_EXSTYLE);
    SetWindowLong(SplashForm.Handle, GWL_EXSTYLE, ExStyle or WS_EX_LAYERED or WS_EX_TOOLWINDOW);
    SetLayeredWindowAttributes(SplashForm.Handle, 0, 0, LWA_ALPHA);

    SplashForm.Show;
    SplashForm.Update;

    StartTick := GetTickCount;
    while not SplashDismissed do begin
      Elapsed := GetTickCount - StartTick;
      if Elapsed >= SPLASH_FADE_IN_MS then
        Break;
      Alpha := (Integer(Elapsed) * 255) div SPLASH_FADE_IN_MS;
      if Alpha > 255 then
        Alpha := 255;
      SetLayeredWindowAttributes(SplashForm.Handle, 0, Alpha, LWA_ALPHA);
      PumpMessages;
      Sleep(12);
    end;
    SetLayeredWindowAttributes(SplashForm.Handle, 0, 255, LWA_ALPHA);

    StartTick := GetTickCount;
    while (not SplashDismissed) and ((GetTickCount - StartTick) < SPLASH_HOLD_MS) do begin
      PumpMessages;
      Sleep(15);
    end;

    StartTick := GetTickCount;
    while True do begin
      Elapsed := GetTickCount - StartTick;
      if Elapsed >= SPLASH_FADE_OUT_MS then
        Break;
      Alpha := 255 - ((Integer(Elapsed) * 255) div SPLASH_FADE_OUT_MS);
      if Alpha < 0 then
        Alpha := 0;
      SetLayeredWindowAttributes(SplashForm.Handle, 0, Alpha, LWA_ALPHA);
      PumpMessages;
      Sleep(12);
    end;

    SplashForm.Close;
  finally
    SplashForm.Free;
  end;
end;

procedure InitializeWizard;
var
  SiteLink: TNewStaticText;
begin
  SiteLink := TNewStaticText.Create(WizardForm);
  SiteLink.Parent := WizardForm;
  SiteLink.Caption := 'github.com/thegreystone/diskspace';
  SiteLink.Cursor := crHand;
  SiteLink.OnClick := @SiteLinkClick;
  if not HighContrastActive then begin
    SiteLink.StyleElements := SiteLink.StyleElements - [seFont];
    SiteLink.Font.Color := StrToColor('#7ad3d9');
  end;
  SiteLink.Left := WizardForm.ClientWidth - WizardForm.CancelButton.Left - WizardForm.CancelButton.Width;
  SiteLink.Top := WizardForm.CancelButton.Top + ((WizardForm.CancelButton.Height - SiteLink.Height) div 2);
  SiteLink.Anchors := [akLeft, akBottom];

  if not WizardSilent then
    ShowSplashScreen;
end;
