# tools/jvmti-attach 的构建 + 自测脚本（纯 JDK，不碰根目录 gradlew）。
#
# 用法（在仓库任意目录都可执行）：
#   powershell -NoProfile -ExecutionPolicy Bypass -File tools/jvmti-attach/build.ps1              # 编译 + 跑自测
#   powershell -NoProfile -ExecutionPolicy Bypass -File tools/jvmti-attach/build.ps1 -CompileOnly # 只编译
#
# 为什么单独写脚本：根目录 gradlew 是给 mod 构建用的（其它 agent 可能正在跑），
# 本工具只需要 javac/java，且必须能独立重复执行（自测会自己起/杀 dummy 目标 JVM）。

[CmdletBinding()]
param(
    [switch]$CompileOnly
)

$ErrorActionPreference = 'Stop'

$toolDir = $PSScriptRoot
$repoRoot = Resolve-Path (Join-Path $toolDir '..\..')

# JDK 17：优先 JAVA_HOME，其次本机固定路径（与 _research 文档里的构建环境一致）。
$jdkHome = $env:JAVA_HOME
if ([string]::IsNullOrWhiteSpace($jdkHome) -or -not (Test-Path (Join-Path $jdkHome 'bin\javac.exe'))) {
    $jdkHome = 'C:\Program Files\Microsoft\jdk-17.0.11.9-hotspot'
}
$javac = Join-Path $jdkHome 'bin\javac.exe'
$java = Join-Path $jdkHome 'bin\java.exe'
if (-not (Test-Path $javac) -or -not (Test-Path $java)) {
    throw "找不到 JDK 17 的 javac/java: $jdkHome；请设置 JAVA_HOME 或修改本脚本里的默认路径"
}

$buildDir = Join-Path $toolDir 'build'
$classesDir = Join-Path $buildDir 'classes'
New-Item -ItemType Directory -Force -Path $classesDir | Out-Null

$sources = @()
$sources += Get-ChildItem -Path (Join-Path $toolDir 'src\starsword\attach') -Filter '*.java' -File |
    ForEach-Object { $_.FullName }
$sources += (Join-Path $toolDir 'SelfTest.java')
$sources += (Join-Path $toolDir 'AttachSelfTestTarget.java')

Write-Host "[build] javac -> $classesDir"
& $javac -encoding UTF-8 -Xlint:all -d $classesDir @sources
if ($LASTEXITCODE -ne 0) {
    throw "javac 失败 (exit $LASTEXITCODE)"
}
Write-Host "[build] compiled $($sources.Count) source files"

if ($CompileOnly) {
    exit 0
}

# 自测必须在仓库根目录跑：它会按 workspace 相对路径找 agent/build/libs 下的测试 jar。
Push-Location $repoRoot
try {
    Write-Host "[build] running SelfTest ..."
    & $java '-Dfile.encoding=UTF-8' -cp $classesDir SelfTest
    $exitCode = $LASTEXITCODE
} finally {
    Pop-Location
}
Write-Host "[build] SelfTest exit=$exitCode"
exit $exitCode
