@echo off
rem ---------------------------------------------------------------------------
rem  star_sword_mod - policy editor launcher (ASCII-only on purpose)
rem
rem  WHY THIS FILE EXISTS
rem  Double-clicking the .JAR relies on the Windows file association, which on
rem  many machines points at a Java 8 `javaw.exe`. Our classes are Java 17, so
rem  that shows the generic "A Java Exception has occurred" dialog.
rem  This launcher finds a real JDK 17+, verifies it by running the editor's
rem  --self-test, and only then starts the GUI with javaw.
rem
rem  USAGE
rem    policy-editor.cmd                     open editor for the current folder
rem    policy-editor.cmd "C:\mcv\server"     open editor for a specific game dir
rem ---------------------------------------------------------------------------
setlocal EnableExtensions EnableDelayedExpansion
chcp 65001 >nul 2>nul

set "HERE=%~dp0"
set "GAMEDIR=%~1"
if "%GAMEDIR%"=="" set "GAMEDIR=%HERE%"

rem --- locate the mod jar: same folder first, then dist\, then build\libs\ -----
set "JAR="
for %%F in ("%HERE%star_sword_mod-*.JAR") do if exist "%%~fF" set "JAR=%%~fF"
if not defined JAR for %%F in ("%HERE%star_sword_mod-*.jar") do if exist "%%~fF" set "JAR=%%~fF"
if not defined JAR for %%F in ("%HERE%dist\star_sword_mod-*.JAR") do if exist "%%~fF" set "JAR=%%~fF"
if not defined JAR for %%F in ("%HERE%..\dist\star_sword_mod-*.JAR") do if exist "%%~fF" set "JAR=%%~fF"
if not defined JAR for %%F in ("%HERE%build\libs\star_sword_mod-*.jar") do if exist "%%~fF" set "JAR=%%~fF"
if not defined JAR for %%F in ("%HERE%..\build\libs\star_sword_mod-*.jar") do if exist "%%~fF" set "JAR=%%~fF"

if not defined JAR (
  echo [policy-editor] Cannot find star_sword_mod-*.JAR or *.jar near:
  echo   %HERE%
  echo Build it first:  gradlew jar   or   gradlew distJar
  echo.
  pause
  exit /b 2
)

rem --- candidate JDK: JAVA_HOME, PATH, common install roots --------------------
set "CANDIDATE="
if defined JAVA_HOME if exist "%JAVA_HOME%\bin\java.exe" set "CANDIDATE=%JAVA_HOME%\bin\java.exe"
if not defined CANDIDATE for /f "delims=" %%P in ('where java 2^>nul') do if not defined CANDIDATE set "CANDIDATE=%%P"
if not defined CANDIDATE for /d %%D in ("C:\Program Files\Microsoft\jdk-17*") do if not defined CANDIDATE if exist "%%~fD\bin\java.exe" set "CANDIDATE=%%~fD\bin\java.exe"
if not defined CANDIDATE for /d %%D in ("C:\Program Files\Eclipse Adoptium\jdk-17*") do if not defined CANDIDATE if exist "%%~fD\bin\java.exe" set "CANDIDATE=%%~fD\bin\java.exe"
if not defined CANDIDATE for /d %%D in ("%LOCALAPPDATA%\Programs\Eclipse Adoptium\jdk-17*") do if not defined CANDIDATE if exist "%%~fD\bin\java.exe" set "CANDIDATE=%%~fD\bin\java.exe"
if not defined CANDIDATE for /d %%D in ("C:\Program Files\Java\jdk-17*") do if not defined CANDIDATE if exist "%%~fD\bin\java.exe" set "CANDIDATE=%%~fD\bin\java.exe"

if not defined CANDIDATE (
  echo [policy-editor] No java.exe found. Install JDK 17 or set JAVA_HOME.
  echo.
  pause
  exit /b 3
)

rem --- verify the candidate really can run our jar (catches Java 8/11) --------
set "SELFTEST=%TEMP%\starsword-policy-selftest.log"
"%CANDIDATE%" -jar "%JAR%" --self-test >"%SELFTEST%" 2>&1
if errorlevel 1 (
  echo [policy-editor] This Java cannot run the editor:
  echo   %CANDIDATE%
  echo.
  echo It is probably older than JDK 17. Details:
  echo ------------------------------------------------------------------
  type "%SELFTEST%"
  echo ------------------------------------------------------------------
  echo.
  echo Fix: install JDK 17 and set JAVA_HOME to it, or run:
  echo   "C:\Program Files\Microsoft\jdk-17.0.11.9-hotspot\bin\javaw.exe" -jar "%JAR%"
  echo.
  pause
  exit /b 4
)

rem --- launch detached GUI with the javaw next to the verified java.exe --------
set "JAVAW=%CANDIDATE:java.exe=javaw.exe%"
if not exist "%JAVAW%" set "JAVAW=%CANDIDATE%"
echo [policy-editor] jar : %JAR%
echo [policy-editor] java: %CANDIDATE%
echo [policy-editor] dir : %GAMEDIR%
start "" "%JAVAW%" -jar "%JAR%" --game-dir "%GAMEDIR%"
exit /b 0
