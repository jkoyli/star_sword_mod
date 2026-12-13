<#
.SYNOPSIS
  B3 native 打空生成器离线自测（不启动 JVM agent、不 attach）。

.DESCRIPTION
  验证链路：
    1) javac 编译 Fixture.java（构造器/int/String/void/long/static 等）；
    2) gcc 编译 ss_hollowgen.c + hollowgen_harness.c（与最终 DLL 同一份生成源码）；
    3) harness 读取原始 .class，调用 ss_hollowgen_generate，写出生成 .class；
    4) java 加载生成的 Fixture，断言构造器执行、各方法返回默认值、void 不再改状态；
    5) HollowStructure 结构指纹 + javap -p -s 对比确认结构不变。

  通过：最后一行 HOLLOWGEN SELFTEST OK，退出码 0。
  失败：退出码 1；环境缺失（gcc/javac）退出码 2。

.EXAMPLE
  powershell -NoProfile -ExecutionPolicy Bypass -File native\starsword_jvmti\selftest\hollowgen\run-hollowgen-selftest.ps1
#>
[CmdletBinding()]
param(
    [string]$JdkHome = ''
)

$ErrorActionPreference = 'Stop'

function Write-Step([string]$msg) { Write-Host "[hollowgen] $msg" -ForegroundColor Cyan }
function Fail([string]$msg) { Write-Host "[hollowgen] FAIL: $msg" -ForegroundColor Red; exit 1 }
function Missing([string]$msg) { Write-Host "[hollowgen] SKIP: $msg" -ForegroundColor Yellow; exit 2 }

# ---- JDK 17 -----------------------------------------------------------------
if (-not $JdkHome) { $JdkHome = $env:JDK_HOME }
$commonJdk17 = 'C:\Program Files\Microsoft\jdk-17.0.11.9-hotspot'
if (-not $JdkHome -and (Test-Path -LiteralPath $commonJdk17)) { $JdkHome = $commonJdk17 }
if (-not $JdkHome) { $JdkHome = $env:JAVA_HOME }
if (-not $JdkHome -or -not (Test-Path -LiteralPath (Join-Path $JdkHome 'bin\javac.exe'))) {
    Missing "找不到 JDK（需要 bin\javac.exe）；用 -JdkHome 指定 JDK 17。"
}
$JdkHome = (Resolve-Path -LiteralPath $JdkHome).Path
$javac = Join-Path $JdkHome 'bin\javac.exe'
$java = Join-Path $JdkHome 'bin\java.exe'
$javap = Join-Path $JdkHome 'bin\javap.exe'

# ---- gcc（本机 native 工具链） ---------------------------------------------
$gcc = Join-Path $env:LOCALAPPDATA 'native-toolchain\msys2\mingw64\bin\gcc.exe'
if (-not (Test-Path -LiteralPath $gcc)) {
    $cmd = Get-Command gcc.exe -ErrorAction SilentlyContinue
    if ($cmd) { $gcc = $cmd.Source } else { Missing "找不到 gcc.exe（期望 $gcc）。" }
}
# gcc 的 cc1.exe 依赖同目录 DLL（libisl/libmpc 等）：必须把工具链 bin 放回 PATH。
$gccBin = Split-Path -Parent $gcc
$env:PATH = "$gccBin;$env:PATH"

# ---- 路径 -------------------------------------------------------------------
$here = $PSScriptRoot
$jvmtiRoot = (Resolve-Path -LiteralPath (Join-Path $here '..\..')).Path
$srcDir = Join-Path $jvmtiRoot 'src'
$repoRoot = (Resolve-Path -LiteralPath (Join-Path $here '..\..\..\..')).Path
$hollowStructure = Join-Path $repoRoot 'src\main\java\cn\autoforged\star_sword_mod_1785589476\dispatch\HollowStructure.java'
if (-not (Test-Path -LiteralPath (Join-Path $srcDir 'ss_hollowgen.c'))) {
    Fail "找不到生成器源码：$srcDir\ss_hollowgen.c"
}
if (-not (Test-Path -LiteralPath $hollowStructure)) {
    Fail "找不到 HollowStructure.java：$hollowStructure"
}

$build = Join-Path $here 'build'
if (Test-Path -LiteralPath $build) { Remove-Item -LiteralPath $build -Recurse -Force }
$origDir = Join-Path $build 'orig'
$genDir = Join-Path $build 'gen'
$verifyDir = Join-Path $build 'verify'
$objDir = Join-Path $build 'obj'
foreach ($d in @($origDir, $genDir, $verifyDir, $objDir)) {
    New-Item -ItemType Directory -Path $d -Force | Out-Null
}

# ---- 1) 编译 fixture --------------------------------------------------------
Write-Step "javac Fixture.java"
& $javac -encoding UTF-8 -d $origDir (Join-Path $here 'Fixture.java')
if ($LASTEXITCODE -ne 0) { Fail "javac（Fixture）失败：$LASTEXITCODE" }
$origClass = Join-Path $origDir 'Fixture.class'
$genClass = Join-Path $genDir 'Fixture.class'

# ---- 2) 编译 harness（与最终 DLL 同一份 ss_hollowgen.c） --------------------
Write-Step "gcc ss_hollowgen.c + hollowgen_harness.c"
$exe = Join-Path $objDir 'hollowgen_harness.exe'
& $gcc -O2 -std=c11 -Wall -Wextra -I $srcDir `
    (Join-Path $here 'hollowgen_harness.c') (Join-Path $srcDir 'ss_hollowgen.c') `
    -o $exe
if ($LASTEXITCODE -ne 0) { Fail "gcc 编译 harness 失败：$LASTEXITCODE" }

# ---- 3) 生成 ----------------------------------------------------------------
Write-Step "generate Fixture.class"
$harnessOut = (& $exe $origClass $genClass 2>&1) | Out-String
if ($LASTEXITCODE -ne 0) {
    Write-Host $harnessOut
    Fail "harness 生成失败：$LASTEXITCODE"
}
Write-Host ("  " + $harnessOut.Trim())
if ($harnessOut -notmatch 'HARNESS OK methods=(\d+)') { Fail "harness 输出缺少 methods 计数" }
$methods = [int]$Matches[1]
if ($methods -lt 9) { Fail "可打空方法数偏少：$methods（期望 >= 9）" }

# ---- 4) 编译/运行 Java 验证 ------------------------------------------------
Write-Step "javac HollowGenVerify + HollowStructure"
& $javac -encoding UTF-8 -d $verifyDir (Join-Path $here 'HollowGenVerify.java') $hollowStructure
if ($LASTEXITCODE -ne 0) { Fail "javac（verify）失败：$LASTEXITCODE" }

Write-Step "java 加载生成的 Fixture 并断言默认值"
$verifyOut = (& $java -cp "$verifyDir;$genDir" HollowGenVerify $origClass $genClass 2>&1) | Out-String
Write-Host $verifyOut
if ($LASTEXITCODE -ne 0) { Fail "HollowGenVerify 失败：$LASTEXITCODE" }
if ($verifyOut -notmatch 'HOLLOWGEN VERIFY OK') { Fail "HollowGenVerify 未输出 OK" }

# ---- 5) 结构指纹（javap -p -s 文本对比） -----------------------------------
Write-Step "javap -p -s 结构对比"
$origJavap = (& $javap -p -s -cp $origDir Fixture 2>&1) | Out-String
$genJavap = (& $javap -p -s -cp $genDir Fixture 2>&1) | Out-String
if ($origJavap -cne $genJavap) {
    Write-Host '--- original javap ---'
    Write-Host $origJavap
    Write-Host '--- generated javap ---'
    Write-Host $genJavap
    Fail "javap 结构输出不一致"
}
Write-Host "  javap 结构一致（$($origJavap.Split([Environment]::NewLine).Count) 行）"

# 额外打印生成类的字节码，人工可核对构造器仍保留、其余方法只有默认返回。
Write-Step "generated Fixture 字节码（片段）"
$code = (& $javap -p -c -cp $genDir Fixture 2>&1) | Out-String
Write-Host $code

Write-Step "PASS：native 生成器结构/默认值/fail-open 前置验证通过"
Write-Host "HOLLOWGEN SELFTEST OK (methods=$methods)" -ForegroundColor Green
exit 0
