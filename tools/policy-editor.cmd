@echo off
rem 星辉剑 2.5.0 策略编辑器启动包装（双击 jar 的备用入口）。
rem
rem 用法：
rem   tools\policy-editor.cmd                 打开当前工作区/游戏目录
rem   tools\policy-editor.cmd "C:\mcv\server" 指定游戏目录
rem
rem 说明：编辑器只依赖 JDK 17 + Swing，不会加载 Minecraft/Forge 类；
rem 无论从 dist\ 还是 build\libs\ 启动，都优先用同一份 mod jar 的 Main-Class。
setlocal EnableExtensions

set "ROOT=%~dp0.."
set "GAMEDIR=%~1"
if "%GAMEDIR%"=="" set "GAMEDIR=%ROOT%"

set "JAR=%ROOT%\dist\star_sword_mod-2.5.0.JAR"
if not exist "%JAR%" set "JAR=%ROOT%\build\libs\star_sword_mod-2.5.0.jar"
if not exist "%JAR%" (
  echo [policy-editor] 找不到 2.5.0 jar：
  echo   %ROOT%\dist\star_sword_mod-2.5.0.JAR
  echo   %ROOT%\build\libs\star_sword_mod-2.5.0.jar
  echo 先运行 gradlew jar 或 gradlew distJar。
  exit /b 2
)

where javaw >nul 2>nul
if errorlevel 1 (
  echo [policy-editor] 找不到 javaw。请安装 JDK 17 并把 bin 加入 PATH。
  exit /b 3
)

start "" javaw -jar "%JAR%" --game-dir "%GAMEDIR%"
exit /b 0
