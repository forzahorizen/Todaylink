@echo off
setlocal
cd /d "%~dp0"

set "NODE_EXE="
for /f "delims=" %%F in ('where node 2^>nul') do if not defined NODE_EXE set "NODE_EXE=%%F"
if not defined NODE_EXE (
  for /f "delims=" %%F in ('dir /b /s "%~dp0.runtime\sdk\node\node.exe" 2^>nul') do if not defined NODE_EXE set "NODE_EXE=%%F"
)
if not defined NODE_EXE (
  echo [FinalTask] Node.js not found. Run FinalTask-Setup.cmd first, or install Node.js 22 LTS.
  pause
  exit /b 1
)
for %%I in ("%NODE_EXE%") do set "NODE_DIR=%%~dpI"
set "PATH=%NODE_DIR%;%PATH%"

rem The platform opens http://127.0.0.1:8977 in the default browser once it is listening.
"%NODE_EXE%" "%~dp0deploy\platform\server.mjs"
if errorlevel 1 pause
