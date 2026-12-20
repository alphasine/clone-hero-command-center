!include "MUI2.nsh"

!ifndef APP_VERSION
  !define APP_VERSION "2.7.0"
!endif
!ifndef STAGE_DIR
  !define STAGE_DIR "stage"
!endif
!ifndef OUT_FILE
  !define OUT_FILE "..\dist-release\CloneHeroCommandCenter-Setup.exe"
!endif

!define APP_NAME "Clone Hero Command Center"
!define APP_PUBLISHER "Clone Hero Command Center"
!define UNINST_KEY "Software\Microsoft\Windows\CurrentVersion\Uninstall\CloneHeroCommandCenter"
!define RUN_KEY "Software\Microsoft\Windows\CurrentVersion\Run"

Unicode True
Name "${APP_NAME} v${APP_VERSION}"
OutFile "${OUT_FILE}"
InstallDir "$LOCALAPPDATA\CloneHeroCommandCenter"
InstallDirRegKey HKCU "${UNINST_KEY}" "InstallLocation"
RequestExecutionLevel admin
SetCompressor /SOLID lzma

!define MUI_ABORTWARNING
!define MUI_FINISHPAGE_TITLE "Clone Hero Command Center Installed"
!define MUI_FINISHPAGE_TEXT "The PC Bridge Daemon is starting and your browser will open the QR Phone Pairing page (http://localhost:18770/pair).$\r$\n$\r$\nScan the QR code with your Android phone on the same Wi-Fi to install the app and auto-connect."

!insertmacro MUI_PAGE_WELCOME
!insertmacro MUI_PAGE_LICENSE "${STAGE_DIR}\LICENSE"
!insertmacro MUI_PAGE_DIRECTORY
!insertmacro MUI_PAGE_INSTFILES
!insertmacro MUI_PAGE_FINISH

!insertmacro MUI_UNPAGE_CONFIRM
!insertmacro MUI_UNPAGE_INSTFILES

!insertmacro MUI_LANGUAGE "English"

Section "Clone Hero Command Center" SecMain
  SectionIn RO
  SetOutPath "$INSTDIR"

  ; Core metadata and config template
  File "${STAGE_DIR}\LICENSE"
  File "${STAGE_DIR}\config.example.json"
  IfFileExists "$INSTDIR\config.json" +2 0
    CopyFiles /SILENT "$INSTDIR\config.example.json" "$INSTDIR\config.json"

  ; Bundled directories
  SetOutPath "$INSTDIR\pc-daemon"
  File /r "${STAGE_DIR}\pc-daemon\*.*"

  SetOutPath "$INSTDIR\suno2ch"
  File /r "${STAGE_DIR}\suno2ch\*.*"

  SetOutPath "$INSTDIR\app"
  File /r "${STAGE_DIR}\app\*.*"

  SetOutPath "$INSTDIR\scripts"
  File /r "${STAGE_DIR}\scripts\*.*"

  SetOutPath "$INSTDIR\starter-songs"
  File /r "${STAGE_DIR}\starter-songs\*.*"

  SetOutPath "$INSTDIR\licenses"
  File /r "${STAGE_DIR}\licenses\*.*"

  SetOutPath "$INSTDIR"

  ; Create Uninstaller & Add/Remove Programs metadata
  WriteUninstaller "$INSTDIR\Uninstall.exe"
  WriteRegStr HKCU "${UNINST_KEY}" "DisplayName" "${APP_NAME}"
  WriteRegStr HKCU "${UNINST_KEY}" "DisplayVersion" "${APP_VERSION}"
  WriteRegStr HKCU "${UNINST_KEY}" "Publisher" "${APP_PUBLISHER}"
  WriteRegStr HKCU "${UNINST_KEY}" "InstallLocation" "$INSTDIR"
  WriteRegStr HKCU "${UNINST_KEY}" "UninstallString" '"$INSTDIR\Uninstall.exe"'
  WriteRegDWORD HKCU "${UNINST_KEY}" "NoModify" 1
  WriteRegDWORD HKCU "${UNINST_KEY}" "NoRepair" 1

  ; Start Menu & Desktop Shortcuts
  CreateDirectory "$SMPROGRAMS\${APP_NAME}"
  CreateShortCut "$SMPROGRAMS\${APP_NAME}\Clone Hero Command Center — Pair Phone (QR).lnk" \
    "$SYSDIR\WindowsPowerShell\v1.0\powershell.exe" \
    '-NoProfile -WindowStyle Hidden -ExecutionPolicy Bypass -File "$INSTDIR\scripts\open_pair_qr.ps1" -InstallDir "$INSTDIR"'
  CreateShortCut "$SMPROGRAMS\${APP_NAME}\Start Bridge Daemon.lnk" \
    "$SYSDIR\WindowsPowerShell\v1.0\powershell.exe" \
    '-NoProfile -WindowStyle Hidden -ExecutionPolicy Bypass -File "$INSTDIR\scripts\start_daemon.ps1" -InstallDir "$INSTDIR"'
  CreateShortCut "$SMPROGRAMS\${APP_NAME}\Uninstall ${APP_NAME}.lnk" "$INSTDIR\Uninstall.exe"

  CreateShortCut "$DESKTOP\Clone Hero Command Center — Pair Phone (QR).lnk" \
    "$SYSDIR\WindowsPowerShell\v1.0\powershell.exe" \
    '-NoProfile -WindowStyle Hidden -ExecutionPolicy Bypass -File "$INSTDIR\scripts\open_pair_qr.ps1" -InstallDir "$INSTDIR"'

  ; Run post-install script (firewall rule, auto-start, optional starter songs, start daemon & open QR page)
  DetailPrint "Configuring Windows Firewall, auto-start, and launching QR Phone Pairing..."
  nsExec::ExecToLog '"$SYSDIR\WindowsPowerShell\v1.0\powershell.exe" -NoProfile -WindowStyle Hidden -ExecutionPolicy Bypass -File "$INSTDIR\scripts\post_install.ps1" -InstallDir "$INSTDIR"'
SectionEnd

Section "Uninstall"
  ; Remove auto-start entry
  DeleteRegValue HKCU "${RUN_KEY}" "CloneHeroCommandCenter"

  ; Remove Windows Firewall rules (including legacy 18771 rules)
  nsExec::ExecToLog 'netsh advfirewall firewall delete rule name="Clone Hero Command Center Bridge (TCP 18770)"'
  nsExec::ExecToLog 'netsh advfirewall firewall delete rule name="Clone Hero Command Center Bridge (TCP 18770 Private)"'
  nsExec::ExecToLog 'netsh advfirewall firewall delete rule name="Clone Hero Command Center Bridge (TCP 18770 LocalSubnet)"'
  nsExec::ExecToLog 'netsh advfirewall firewall delete rule name="Clone Hero Command Center Suno2CH (TCP 18771 Private)"'
  nsExec::ExecToLog 'netsh advfirewall firewall delete rule name="Clone Hero Command Center Suno2CH (TCP 18771 LocalSubnet)"'
  nsExec::ExecToLog 'netsh advfirewall firewall delete rule name="Suno2CH Phone Server (TCP 18771)"'

  ; Remove shortcuts
  Delete "$DESKTOP\Clone Hero Command Center — Pair Phone (QR).lnk"
  RMDir /r "$SMPROGRAMS\${APP_NAME}"

  ; Remove Add/Remove Programs entry
  DeleteRegKey HKCU "${UNINST_KEY}"

  ; Remove installed files (leaves Documents\Clone Hero\Songs untouched)
  RMDir /r "$INSTDIR\pc-daemon"
  RMDir /r "$INSTDIR\suno2ch"
  RMDir /r "$INSTDIR\app"
  RMDir /r "$INSTDIR\scripts"
  RMDir /r "$INSTDIR\starter-songs"
  RMDir /r "$INSTDIR\licenses"
  Delete "$INSTDIR\LICENSE"
  Delete "$INSTDIR\config.example.json"
  Delete "$INSTDIR\Uninstall.exe"
  RMDir "$INSTDIR"
SectionEnd
