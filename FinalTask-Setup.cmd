@echo off
setlocal
cd /d "%~dp0"
echo FinalTask one-package installer / SDK bootstrap
echo.
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%~dp0tools\Setup-FinalTask.ps1" %*
if errorlevel 1 (
  echo.
  echo FinalTask setup did not complete. Read the message above.
  pause
) else (
  echo.
  echo Press Enter to close this window.
  pause
)
endlocal
