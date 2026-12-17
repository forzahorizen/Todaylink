@echo off
setlocal
cd /d "%~dp0"
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%~dp0tools\Setup-FinalTask.ps1" -Mode stop
echo.
echo Press Enter to close this window.
pause
endlocal
