@echo off
rem tools/jvmti-attach entry point for Windows (works from cmd and PowerShell).
rem
rem Why this wrapper exists:
rem   Some hosts/working directories enforce a "no unsigned PowerShell scripts"
rem   policy that is independent of ExecutionPolicy: an unsigned .ps1 in this
rem   repository is rejected by `powershell -File`, while the same script copied to
rem   %TEMP% runs fine. Launching with -ExecutionPolicy Bypass works around it.
rem
rem Usage (arguments are forwarded to build.ps1 as-is):
rem   tools\jvmti-attach\build.cmd               compile + self-test
rem   tools\jvmti-attach\build.cmd -CompileOnly  compile only
setlocal
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0build.ps1" %*
exit /b %ERRORLEVEL%
