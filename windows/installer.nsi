Unicode true
!include "x64.nsh"
!include "WinVer.nsh"
!define NAME "RSV Voice Worker"
!define REGKEY "Software\Microsoft\Windows\CurrentVersion\Uninstall\RSVVoiceWorker"
Name "${NAME}"
OutFile "RSV-Dell-Setup.exe"
InstallDir "$LOCALAPPDATA\RSVVoice"
RequestExecutionLevel user
SetCompressor /SOLID lzma
AutoCloseWindow true
ShowInstDetails show
VIProductVersion "1.1.0.0"
VIAddVersionKey "ProductName" "${NAME}"
VIAddVersionKey "FileDescription" "RSV Voice Worker online setup"
VIAddVersionKey "FileVersion" "1.1.0"
VIAddVersionKey "LegalCopyright" "RSV Voice Worker"
Page instfiles
UninstPage uninstConfirm
UninstPage instfiles

Function .onInit
  ${IfNot} ${AtLeastWin10}
  ${OrIfNot} ${RunningX64}
    MessageBox MB_ICONSTOP "Windows 10 or 11 x64 is required."
    Abort
  ${EndIf}
FunctionEnd

Section "Worker"
  SetShellVarContext current
  SetOutPath "$INSTDIR\worker\pipeline"
  File "../worker/pipeline/*.py"
  SetOutPath "$INSTDIR\worker"
  File "../worker/main.py"
  File "../worker/requirements.txt"
  File "../worker/.env.example"
  File "bootstrap.py"
  SetOutPath "$INSTDIR"
  File "Worker.ps1"
  File "../README.md"
  WriteUninstaller "$INSTDIR\Uninstall.exe"
  WriteRegStr HKCU "${REGKEY}" "DisplayName" "${NAME}"
  WriteRegStr HKCU "${REGKEY}" "DisplayVersion" "1.1.0"
  WriteRegStr HKCU "${REGKEY}" "UninstallString" '"$INSTDIR\Uninstall.exe"'
  WriteRegDWORD HKCU "${REGKEY}" "NoModify" 1
  WriteRegDWORD HKCU "${REGKEY}" "NoRepair" 1
  CreateDirectory "$SMPROGRAMS\${NAME}"
  StrCpy $0 "$WINDIR\System32\WindowsPowerShell\v1.0\powershell.exe"
  StrCpy $1 '-NoProfile -STA -ExecutionPolicy RemoteSigned -File "$INSTDIR\Worker.ps1"'
  CreateShortCut "$DESKTOP\${NAME}.lnk" "$0" "$1" "$INSTDIR\Uninstall.exe"
  CreateShortCut "$SMPROGRAMS\${NAME}\Start and show connection.lnk" "$0" "$1"
  CreateShortCut "$SMPROGRAMS\${NAME}\Configure models.lnk" "$0" "$1 -Configure"
  CreateShortCut "$SMPROGRAMS\${NAME}\Repair setup.lnk" "$0" "$1 -Install"
  Exec '"$WINDIR\Sysnative\WindowsPowerShell\v1.0\powershell.exe" $1 -Install'
  IfErrors 0 +2
    MessageBox MB_ICONSTOP "Cannot launch Windows PowerShell. Use Repair setup in the Start menu."
SectionEnd

Section "Uninstall"
  SetShellVarContext current
  MessageBox MB_OKCANCEL "Stop the worker before continuing. Uninstall removes the local tokens and program files. Saved voices, jobs, shared runtimes, model caches and the firewall rule are retained." IDOK +2
    Abort
  Delete "$DESKTOP\${NAME}.lnk"
  Delete "$SMPROGRAMS\${NAME}\Start and show connection.lnk"
  Delete "$SMPROGRAMS\${NAME}\Configure models.lnk"
  Delete "$SMPROGRAMS\${NAME}\Repair setup.lnk"
  RMDir "$SMPROGRAMS\${NAME}"
  DeleteRegKey HKCU "${REGKEY}"
  RMDir /r "$INSTDIR\tools"
  RMDir /r "$INSTDIR\worker\.venv"
  RMDir /r "$INSTDIR\worker\pipeline"
  RMDir /r "$INSTDIR\worker\__pycache__"
  Delete "$INSTDIR\worker\.env"
  Delete "$INSTDIR\worker\.env.example"
  Delete "$INSTDIR\worker\bootstrap.py"
  Delete "$INSTDIR\worker\main.py"
  Delete "$INSTDIR\worker\requirements.txt"
  RMDir "$INSTDIR\worker"
  Delete "$INSTDIR\Worker.ps1"
  Delete "$INSTDIR\README.md"
  Delete "$INSTDIR\Uninstall.exe"
  RMDir "$INSTDIR"
SectionEnd
