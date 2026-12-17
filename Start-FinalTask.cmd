@echo off
setlocal
cd /d "%~dp0"
if not exist "%~dp0server\dist\index.js" (
  echo First run detected; building the server and Android client first...
  powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%~dp0tools\Setup-FinalTask.ps1" -Mode all
) else (
  powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%~dp0tools\Setup-FinalTask.ps1" -Mode start
)
echo.
echo Press Enter to close this window.
pause
endlocal
