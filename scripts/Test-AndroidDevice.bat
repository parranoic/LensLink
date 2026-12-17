@echo off
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0Test-AndroidDevice.ps1" %*
if "%~1"=="" pause
exit /b %errorlevel%
