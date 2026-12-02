; Tessura PC installer (NSIS 3). Build it with installer\build.ps1, which fetches the parts,
; finds the release exe and passes the three defines below.
;
;   /DVERSION=2.1.1  /DEXE_SOURCE=C:\...\tessura-pc.exe  /DPAYLOAD=C:\...\payload  /DOUT_FILE=C:\...\Tessura-Setup-2.1.1.exe
;
; Installs for the current user only (no administrator prompt). The 7-Zip, UnRAR and ADB check
; marks put those programs in Tessura's own "tools" folder, which is where the app looks for them.

Unicode true
!include "MUI2.nsh"
!include "LogicLib.nsh"
!include "Sections.nsh"
!include "FileFunc.nsh"

!ifndef VERSION
  !define VERSION "2.1.1"
!endif
!ifndef EXE_SOURCE
  !error "Pass /DEXE_SOURCE=<path to the release tessura-pc.exe> (installer\build.ps1 does this)."
!endif
!ifndef PAYLOAD
  !define PAYLOAD "payload"
!endif
!ifndef OUT_FILE
  !define OUT_FILE "Tessura-Setup-${VERSION}.exe"
!endif

Var Updating
!define APP "Tessura"
!define EXE "tessura-pc.exe"
!define UNINST_KEY "Software\Microsoft\Windows\CurrentVersion\Uninstall\Tessura"
!define RUN_KEY "Software\Microsoft\Windows\CurrentVersion\Run"
!define WEBVIEW2_KEY "Microsoft\EdgeUpdate\Clients\{F3017226-FE2A-4295-8BDF-00C3A9A7E4C5}"

Name "${APP}"
OutFile "${OUT_FILE}"
InstallDir "$LOCALAPPDATA\Programs\Tessura"
InstallDirRegKey HKCU "Software\Tessura" "InstallDir"
RequestExecutionLevel user
SetCompressor /SOLID lzma
ManifestDPIAware true
BrandingText "Tessura ${VERSION}"
VIProductVersion "${VERSION}.0"
VIAddVersionKey "ProductName" "Tessura"
VIAddVersionKey "FileDescription" "Tessura setup"
VIAddVersionKey "FileVersion" "${VERSION}"
VIAddVersionKey "LegalCopyright" "Tessura"

; ---------------------------------------------------------------- look

!define MUI_ICON "..\app\icons\icon.ico"
!define MUI_UNICON "..\app\icons\icon.ico"
!define MUI_HEADERIMAGE
!define MUI_HEADERIMAGE_RIGHT
!define MUI_HEADERIMAGE_BITMAP "art\header.bmp"
!define MUI_HEADERIMAGE_UNBITMAP "art\header.bmp"
!define MUI_WELCOMEFINISHPAGE_BITMAP "art\side.bmp"
!define MUI_UNWELCOMEFINISHPAGE_BITMAP "art\side.bmp"
!define MUI_ABORTWARNING
!define MUI_COMPONENTSPAGE_SMALLDESC

!define MUI_WELCOMEPAGE_TITLE "Set up Tessura"
!define MUI_WELCOMEPAGE_TEXT "Tessura receives files from your phone, checks every one, and unpacks games for you.$\r$\n$\r$\nIt installs for you only, so Windows will not ask for an administrator password."
!define MUI_COMPONENTSPAGE_TEXT_TOP "Tick what you want. Point at a line to see what it is for."
!define MUI_FINISHPAGE_RUN "$INSTDIR\${EXE}"
!define MUI_FINISHPAGE_RUN_TEXT "Open Tessura now"
!define MUI_UNCONFIRMPAGE_TEXT_TOP "Tessura will be removed from this PC. The files you received and your settings are kept."

!insertmacro MUI_PAGE_WELCOME
!insertmacro MUI_PAGE_COMPONENTS
!insertmacro MUI_PAGE_DIRECTORY
!insertmacro MUI_PAGE_INSTFILES
!insertmacro MUI_PAGE_FINISH

!insertmacro MUI_UNPAGE_CONFIRM
!insertmacro MUI_UNPAGE_INSTFILES

!insertmacro MUI_LANGUAGE "English"

; ---------------------------------------------------------------- what gets installed

Section "Tessura" SecApp
  SectionIn RO

  ; A copy that is running would keep its exe locked.
  nsExec::Exec 'taskkill /IM ${EXE} /F'
  Pop $0
  Sleep 500

  SetOutPath "$INSTDIR"
  File "/oname=${EXE}" "${EXE_SOURCE}"
  CreateDirectory "$INSTDIR\tools"
  WriteUninstaller "$INSTDIR\Uninstall.exe"
  CreateShortcut "$SMPROGRAMS\Tessura.lnk" "$INSTDIR\${EXE}"

  WriteRegStr HKCU "Software\Tessura" "InstallDir" "$INSTDIR"
  WriteRegStr HKCU "${UNINST_KEY}" "DisplayName" "Tessura"
  WriteRegStr HKCU "${UNINST_KEY}" "DisplayVersion" "${VERSION}"
  WriteRegStr HKCU "${UNINST_KEY}" "Publisher" "Tessura"
  WriteRegStr HKCU "${UNINST_KEY}" "DisplayIcon" "$INSTDIR\${EXE}"
  WriteRegStr HKCU "${UNINST_KEY}" "InstallLocation" "$INSTDIR"
  WriteRegStr HKCU "${UNINST_KEY}" "UninstallString" '"$INSTDIR\Uninstall.exe"'
  WriteRegStr HKCU "${UNINST_KEY}" "QuietUninstallString" '"$INSTDIR\Uninstall.exe" /S'
  WriteRegDWORD HKCU "${UNINST_KEY}" "NoModify" 1
  WriteRegDWORD HKCU "${UNINST_KEY}" "NoRepair" 1

  ; Remembered for updates: 0 here, 1 if the UnRAR section below runs.
  WriteRegDWORD HKCU "Software\Tessura" "UnRAR" 0

  ; Start-with-Windows is written again below only if its box is ticked, so unticking it on a
  ; reinstall switches it off.
  DeleteRegValue HKCU "${RUN_KEY}" "Tessura"

  Call EnsureWebView2
SectionEnd

!if /FileExists "${PAYLOAD}\7zip\7z.exe"
Section "7-Zip (unpacks .rar and .7z)" Sec7z
  SetOutPath "$INSTDIR\tools"
  File "${PAYLOAD}\7zip\7z.exe"
  File "${PAYLOAD}\7zip\7z.dll"
  File "/oname=7-Zip-License.txt" "${PAYLOAD}\7zip\License.txt"
SectionEnd
!endif

!if /FileExists "${PAYLOAD}\unrar\UnRAR.exe"
Section "UnRAR (low space mode for .rar)" SecUnrar
  SetOutPath "$INSTDIR\tools"
  File "${PAYLOAD}\unrar\UnRAR.exe"
  File "/oname=UnRAR-License.txt" "${PAYLOAD}\unrar\license.txt"
  WriteRegDWORD HKCU "Software\Tessura" "UnRAR" 1
SectionEnd
!endif

!if /FileExists "${PAYLOAD}\adb\adb.exe"
Section "ADB (send over a USB cable)" SecAdb
  SetOutPath "$INSTDIR\tools"
  File "${PAYLOAD}\adb\adb.exe"
  File "${PAYLOAD}\adb\AdbWinApi.dll"
  File "${PAYLOAD}\adb\AdbWinUsbApi.dll"
SectionEnd
!endif

Section "Desktop shortcut" SecDesk
  SetOutPath "$INSTDIR"
  CreateShortcut "$DESKTOP\Tessura.lnk" "$INSTDIR\${EXE}"
SectionEnd

; /o = not ticked unless the user ticks it (or it was on before: see .onInit)
Section /o "Start Tessura when Windows starts" SecAuto
  ; --tray: it starts quietly in the tray, ready to receive, without opening its window
  WriteRegStr HKCU "${RUN_KEY}" "Tessura" '"$INSTDIR\${EXE}" --tray'
SectionEnd

; Runs last (the leading "-" hides it from the list): the size shown in Windows' Apps list.
Section "-size"
  ${GetSize} "$INSTDIR" "/S=0K" $0 $1 $2
  IntFmt $0 "0x%08X" $0
  WriteRegDWORD HKCU "${UNINST_KEY}" "EstimatedSize" "$0"
SectionEnd

; After Tessura updated itself, open it again.
Section "-reopen"
  ${If} $Updating == 1
    Exec '"$INSTDIR\${EXE}"'
  ${EndIf}
SectionEnd

!insertmacro MUI_FUNCTION_DESCRIPTION_BEGIN
  !insertmacro MUI_DESCRIPTION_TEXT ${SecApp} "The app itself. Always installed."
  !ifdef Sec7z
    !insertmacro MUI_DESCRIPTION_TEXT ${Sec7z} "Lets Tessura unpack .rar and .7z games. Goes in Tessura's own tools folder; a 7-Zip you already have is left alone."
  !endif
  !ifdef SecUnrar
    !insertmacro MUI_DESCRIPTION_TEXT ${SecUnrar} "The official unpacker for .rar. Lets low space mode free a .rar game while it unpacks, and names a broken part exactly. A WinRAR you already have is left alone."
  !endif
  !ifdef SecAdb
    !insertmacro MUI_DESCRIPTION_TEXT ${SecAdb} "Android's USB tool. Needed to send from your phone over a cable instead of Wi-Fi."
  !endif
  !insertmacro MUI_DESCRIPTION_TEXT ${SecDesk} "An icon on your desktop."
  !insertmacro MUI_DESCRIPTION_TEXT ${SecAuto} "Tessura starts quietly in the tray when you sign in, so your phone can send at any time."
!insertmacro MUI_FUNCTION_DESCRIPTION_END

; ---------------------------------------------------------------- helpers

Function .onInit
  ; Keep "start with Windows" ticked on an update if it was on.
  ReadRegStr $0 HKCU "${RUN_KEY}" "Tessura"
  ${If} $0 != ""
    !insertmacro SelectSection ${SecAuto}
  ${EndIf}
  ; For a silent install: "Tessura-Setup.exe /S /AUTOSTART" ticks it from the command line.
  ${GetParameters} $1
  ClearErrors
  ${GetOptions} $1 "/AUTOSTART" $2
  ${IfNot} ${Errors}
    !insertmacro SelectSection ${SecAuto}
  ${EndIf}
  ; "/S /UPDATE" is how Tessura updates itself: every choice stays as it is on this PC now.
  ClearErrors
  ${GetOptions} $1 "/UPDATE" $2
  ${IfNot} ${Errors}
    StrCpy $Updating 1
    !ifdef Sec7z
      ${IfNot} ${FileExists} "$INSTDIR\tools\7z.exe"
        !insertmacro UnselectSection ${Sec7z}
      ${EndIf}
    !endif
    !ifdef SecUnrar
      ; UnRAR joined in 2.1.1. A copy installed before that has no record of the choice, so
      ; it gets UnRAR if it took 7-Zip; after that, the recorded choice stands.
      ReadRegDWORD $3 HKCU "Software\Tessura" "UnRAR"
      ${If} ${Errors}
        ClearErrors
        ${IfNot} ${FileExists} "$INSTDIR\tools\7z.exe"
          !insertmacro UnselectSection ${SecUnrar}
        ${EndIf}
      ${ElseIf} $3 == 0
        !insertmacro UnselectSection ${SecUnrar}
      ${EndIf}
    !endif
    !ifdef SecAdb
      ${IfNot} ${FileExists} "$INSTDIR\tools\adb.exe"
        !insertmacro UnselectSection ${SecAdb}
      ${EndIf}
    !endif
    ${IfNot} ${FileExists} "$DESKTOP\Tessura.lnk"
      !insertmacro UnselectSection ${SecDesk}
    ${EndIf}
  ${EndIf}
FunctionEnd

; Tessura's window is drawn by Microsoft Edge WebView2. Windows 11 always has it and most
; Windows 10 PCs do; where it is missing, Microsoft's small setup program fetches it.
Function EnsureWebView2
  ReadRegStr $0 HKLM "SOFTWARE\WOW6432Node\${WEBVIEW2_KEY}" "pv"
  ${If} $0 == ""
    ReadRegStr $0 HKLM "SOFTWARE\${WEBVIEW2_KEY}" "pv"
  ${EndIf}
  ${If} $0 == ""
    ReadRegStr $0 HKCU "Software\${WEBVIEW2_KEY}" "pv"
  ${EndIf}
  ${If} $0 != ""
  ${AndIf} $0 != "0.0.0.0"
    Return
  ${EndIf}
  !if /FileExists "${PAYLOAD}\webview2\MicrosoftEdgeWebview2Setup.exe"
    DetailPrint "Getting Microsoft Edge WebView2 (this needs the internet)..."
    InitPluginsDir
    SetOutPath "$PLUGINSDIR"
    File "${PAYLOAD}\webview2\MicrosoftEdgeWebview2Setup.exe"
    ExecWait '"$PLUGINSDIR\MicrosoftEdgeWebview2Setup.exe" /silent /install'
    SetOutPath "$INSTDIR"
  !else
    MessageBox MB_OK|MB_ICONINFORMATION "This PC does not have Microsoft Edge WebView2, which Tessura needs to show its window. Get it from microsoft.com/edge/webview2, then open Tessura." /SD IDOK
  !endif
FunctionEnd

; ---------------------------------------------------------------- uninstall

Section "Uninstall"
  nsExec::Exec 'taskkill /IM ${EXE} /F'
  Pop $0
  Sleep 500

  Delete "$INSTDIR\${EXE}"
  Delete "$INSTDIR\tools\7z.exe"
  Delete "$INSTDIR\tools\7z.dll"
  Delete "$INSTDIR\tools\7-Zip-License.txt"
  Delete "$INSTDIR\tools\UnRAR.exe"
  Delete "$INSTDIR\tools\UnRAR-License.txt"
  Delete "$INSTDIR\tools\adb.exe"
  Delete "$INSTDIR\tools\AdbWinApi.dll"
  Delete "$INSTDIR\tools\AdbWinUsbApi.dll"
  RMDir "$INSTDIR\tools"      ; only goes if empty: helpers you added yourself stay
  Delete "$INSTDIR\Uninstall.exe"
  RMDir "$INSTDIR"

  Delete "$SMPROGRAMS\Tessura.lnk"
  Delete "$DESKTOP\Tessura.lnk"
  DeleteRegValue HKCU "${RUN_KEY}" "Tessura"
  DeleteRegKey HKCU "${UNINST_KEY}"
  DeleteRegKey HKCU "Software\Tessura"
SectionEnd
