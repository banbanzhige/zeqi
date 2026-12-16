@echo off
chcp 65001 >nul
cd /d "%~dp0"
echo Starting ZeQi...
powershell -NoExit -ExecutionPolicy Bypass -File "%~dp0start-local.ps1" --no-daemon %*
