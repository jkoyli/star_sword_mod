@echo off
rem StarSword watchdog entry point for double-click / operations.
rem All arguments are passed through to StarSwordWatchdog.ps1.
rem Example:
rem   run-watchdog.cmd -GameDir "D:\Games\MyServer" -ParentPid 1234
rem   run-watchdog.cmd -GameDir "D:\Games\MyServer" -SelfTest

setlocal
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0StarSwordWatchdog.ps1" %*
exit /b %ERRORLEVEL%
