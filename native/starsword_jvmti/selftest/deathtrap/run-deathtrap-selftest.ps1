# ---------------------------------------------------------------------------
# run-deathtrap-selftest.ps1 — A2 假死亡屏 native 守卫（纯 JVM 夹具，不需真机）
#
# 它验证三件事：
#   hp=20  : native 在 setScreen 入口命中 -> 写 Minecraft.screen=null、removed()/grabMouse()、
#            ForceEarlyReturnVoid 短路（SET_CALLS=1，不会设置死亡屏）
#   hp=0   : 真死放行（死亡屏正常设置，SET_CALLS=2）
#   hp=NaN : 读不到权威血量 -> fail-open（死亡屏正常设置）
#
# 用法：
#   powershell -NoProfile -ExecutionPolicy Bypass -File run-deathtrap-selftest.ps1
# 通过：最后一行 DEATHTRAP NATIVE SELFTEST OK，退出码 0
# ---------------------------------------------------------------------------
[CmdletBinding()]
param(
    [string]$Dll = '',
    [string]$ProjectRoot = ''
)

$ErrorActionPreference = 'Stop'
$script:Checks = 0
$script:Failures = New-Object System.Collections.ArrayList

function Check([bool]$cond, [string]$name) {
    $script:Checks++
    if ($cond) {
        Write-Host ("[ ok ] {0}" -f $name)
    } else {
        [void]$script:Failures.Add($name)
        Write-Host ("[FAIL] {0}" -f $name) -ForegroundColor Red
    }
}

$selfDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$root = if ($ProjectRoot) { $ProjectRoot } else { (Resolve-Path (Join-Path $selfDir '..\..\..\..')).Path }
$srcDir = Join-Path $root 'native\starsword_jvmti'
$fixture = Join-Path $selfDir 'FixtureMain.java'
$work = Join-Path $root 'build\deathtrap-selftest'
New-Item -ItemType Directory -Force -Path $work | Out-Null

$jdk = 'C:\Program Files\Microsoft\jdk-17.0.11.9-hotspot'
if (-not (Test-Path (Join-Path $jdk 'bin\java.exe'))) {
    throw "JDK 17 not found: $jdk"
}

# ---- 1) DLL：显式 -Dll 优先，否则用 CMake/Ninja 构建 ----------------------
if (-not $Dll) {
    $Dll = Join-Path $srcDir 'build-deathtrap\starsword_jvmti.dll'
}
if (-not (Test-Path -LiteralPath $Dll)) {
    $tool = Join-Path $env:LOCALAPPDATA 'native-toolchain'
    $cmake = Join-Path $tool 'msys2\mingw64\bin\cmake.exe'
    if (-not (Test-Path $cmake)) { throw "native toolchain missing: $cmake" }
    . (Join-Path $tool 'env.ps1') | Out-Null
    $build = Join-Path $srcDir 'build-deathtrap'
    & $cmake -S $srcDir -B $build -G Ninja "-DSS_JDK_HOME=$($jdk -replace '\\','/')" | Out-Null
    if ($LASTEXITCODE -ne 0) { throw "cmake configure failed ($LASTEXITCODE)" }
    & $cmake --build $build | Out-Null
    if ($LASTEXITCODE -ne 0) { throw "cmake build failed ($LASTEXITCODE)" }
    $Dll = Join-Path $build 'starsword_jvmti.dll'
}
Check (Test-Path -LiteralPath $Dll) "native DLL exists: $Dll"

# ---- 2) 编译夹具 ----------------------------------------------------------
$javac = Join-Path $jdk 'bin\javac.exe'
& $javac -encoding UTF-8 -d $work $fixture
Check ($LASTEXITCODE -eq 0) 'fixture compiled'

$java = Join-Path $jdk 'bin\java.exe'
$log = Join-Path $work 'native.log'

function Run-Case([string]$hp, [string]$name, [string]$variant = '', [string]$method = 'setScreen', [string]$className = 'fixture.FakeMinecraft', [int]$ms = 10, [string]$logLevel = 'debug', [int]$delayMs = 1200) {
    if (Test-Path -LiteralPath $log) { Remove-Item -LiteralPath $log -Force }
    $opts = @(
        "log=$($log -replace '\\','/')",
        "loglevel=$logLevel",
        'selftest=0',
        'deathtrap=1',
        "deathtrapms=$ms",
        'deathtrapthread=main',
        "deathtrapclass=$className",
        "deathtrapmethod=$method",
        'deathtrapsig=(Lfixture/FakeScreen#)V',
        'deathtrapslot=1',
        'deathtrapscreen=fixture.FakeDeathScreen',
        'deathtraphealth=fixture.Health:AUTHORITY_HEALTH',
        'deathtrapscreenfield=screen',
        'deathtrapscreendesc=Lfixture/FakeScreen#',
        'deathtrapremoved=removed',
        'deathtrapmousefield=mouseHandler',
        'deathtrapmousedesc=Lfixture/FakeMouseHandler#',
        'deathtrapgrab=grabMouse',
        'deathtrapcallback=fixture.Hook:onNativeClose:(Lfixture/FakeScreen#)V',
        "deathtrapstatus=$($work -replace '\\','/')/status.txt"
    ) -join ','
    Write-Host ("--- case {0} (hp={1}) ---" -f $name, $hp)
    $fixtureArgs = @($hp, $(if ($variant) { $variant } else { 'plain' }), [string]$delayMs)
    $out = & $java "-Dfixture.status=$($work -replace '\\','/')/status.txt" "-agentpath:$Dll=$opts" -cp $work fixture.FixtureMain @fixtureArgs 2>&1 | Out-String
    Write-Host $out.Trim()
    $script:LastOut = $out
    $script:LastLog = if (Test-Path -LiteralPath $log) { Get-Content -LiteralPath $log -Raw } else { '' }
    return $out
}

# ---- 3) 三个用例 ----------------------------------------------------------
[void](Run-Case '20' 'alive')
Check ($script:LastOut -match 'NORMAL_OK=true') 'alive: normal screen allowed'
Check ($script:LastOut -match 'FINAL_SCREEN=null') 'alive: death screen dropped (field written to null)'
Check ($script:LastOut -match 'SET_CALLS=1') 'alive: setScreen body short-circuited (only normal counted)'
Check ($script:LastOut -match 'REMOVED=1') 'alive: removed() called on old death screen'
Check ($script:LastOut -match 'GRABS=1') 'alive: grabMouse() called'
Check ($script:LastOut -match 'STATUS_ARMED=1') 'alive: Java can read status armed=1 while running'
Check ($script:LastOut -match 'STATUS_PID_OK=1') 'alive: status pid matches current process'
Check ($script:LastOut -match 'NATIVE_CALLBACKS=1') 'alive: A3 Java callback ran exactly once'
Check ($script:LastLog -match 'event=deathtrap\.native\.armed') 'alive: native guard armed'
Check ($script:LastLog -match 'event=deathtrap\.native\.close count=1 .*path=native') 'alive: log deathtrap.native.close path=native'
Check ($script:LastLog -match 'early=1') 'alive: ForceEarlyReturnVoid succeeded'
Check ($script:LastLog -notmatch '"setScreen"') 'alive: no Java setScreen call in native log'

[void](Run-Case '0' 'dead')
Check ($script:LastOut -match 'FINAL_SCREEN=FakeDeathScreen') 'dead: death screen allowed (hp=0)'
Check ($script:LastOut -match 'SET_CALLS=2') 'dead: original setScreen body executed'
Check ($script:LastOut -notmatch 'NORMAL_OK=false') 'dead: normal screen still allowed'
Check ($script:LastOut -match 'NATIVE_CALLBACKS=0') 'dead: no A3 callback on fail-open'
Check ($script:LastLog -notmatch 'event=deathtrap\.native\.close') 'dead: no native close recorded'
Check ($script:LastLog -match 'health-dead-or-unavailable') 'dead: fail-open reason logged'

[void](Run-Case 'NaN' 'nan')
Check ($script:LastOut -match 'FINAL_SCREEN=FakeDeathScreen') 'nan: death screen allowed (health unreadable)'
Check ($script:LastOut -match 'SET_CALLS=2') 'nan: original setScreen body executed'
Check ($script:LastLog -notmatch 'event=deathtrap\.native\.close') 'nan: no native close recorded'
Check ($script:LastLog -match 'health-dead-or-unavailable') 'nan: fail-open reason logged'

# ---- 3b) 3-3：SRG 方法名兼容（setScreen <-> m_91152_）与失败可见性 -------------
[void](Run-Case '20' 'srg-alias' 'srg' 'setScreen' 'fixture.FakeSrgMinecraft' 10 'debug')
Check ($script:LastOut -match 'FINAL_SCREEN=null') 'srg-alias: setScreen config matches m_91152_ target and drops death screen'
Check ($script:LastLog -match 'event=deathtrap\.native\.armed') 'srg-alias: native guard armed on SRG method name'
Check ($script:LastLog -match 'event=deathtrap\.native\.close count=1') 'srg-alias: native close recorded'

[void](Run-Case '20' 'reverse-alias' '' 'm_91152_' 'fixture.FakeMinecraft' 10 'debug')
Check ($script:LastOut -match 'FINAL_SCREEN=null') 'reverse-alias: m_91152_ config matches setScreen target'
Check ($script:LastLog -match 'event=deathtrap\.native\.close count=1') 'reverse-alias: native close recorded'

[void](Run-Case '20' 'missing-target' '' 'notARealMethod' 'fixture.FakeMinecraft' 1 'info' 8000)
Check ($script:LastLog -match 'event=deathtrap\.native\.disabled reason=target-not-resolved') 'missing-target: explicit deathtrap.native.disabled reason=target-not-resolved (no silent failure)'
Check ($script:LastOut -match 'FINAL_SCREEN=FakeDeathScreen') 'missing-target: fail-open, original screen allowed'

# ---- 4) 状态文件：Java 侧据此显示 guard=native -----------------------------
$status = Join-Path $work 'status.txt'
Check (Test-Path -LiteralPath $status) 'status file written'
if (Test-Path -LiteralPath $status) {
    $statusText = Get-Content -LiteralPath $status -Raw
    Check ($statusText -match 'armed=0') 'status: final armed=0 (VMDeath 汇总)'
    Check ($statusText -match 'path=native') 'status: path=native'
}

Write-Host ''
if ($script:Failures.Count -eq 0) {
    Write-Host ("DEATHTRAP NATIVE SELFTEST OK ({0} checks)" -f $script:Checks) -ForegroundColor Green
    exit 0
}
Write-Host ("DEATHTRAP NATIVE SELFTEST FAILED ({0}/{1})" -f $script:Failures.Count, $script:Checks) -ForegroundColor Red
foreach ($f in $script:Failures) { Write-Host ("  - " + $f) -ForegroundColor Red }
exit 1
