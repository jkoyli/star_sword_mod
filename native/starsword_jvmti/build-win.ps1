<#
.SYNOPSIS
  构建 starsword_jvmti 原生 agent（Windows x64，MSVC）。

.DESCRIPTION
  本脚本只走 MSVC，只能在"有 MSVC 的机器"上跑；**本机交付环境没有 MSVC，请用 MinGW 路线**：
  powershell -NoProfile -ExecutionPolicy Bypass -File "%LOCALAPPDATA%\native-toolchain\build-jvmti.ps1" ^
    -BuildDir "<repo>\native\starsword_jvmti\build-snap"
  产物 native\starsword_jvmti\build-snap\starsword_jvmti.dll（含 applydump）。

  两种构建方式：
    1) 已进入 VS 开发者环境（x64 Native Tools Command Prompt / Launch-VsDevShell）：
       cl.exe 在 PATH 上 -> 直接调用 cl 编 DLL（最快，不依赖 CMake）。
    2) 普通 PowerShell：cl.exe 不在 PATH -> 自动尝试用 cmake + Visual Studio 生成器。
       需要 cmake 在 PATH 上，且已安装 "使用 C++ 的桌面开发" 工作负载。

  找不到工具链时脚本会打印准确的手动步骤并以退出码 2 结束（不是失败，是"环境不具备"）。

.PARAMETER JdkHome
  JDK 17 安装目录（含 include\jvmti.h）。缺省顺序：本参数 > $env:JDK_HOME > $env:JAVA_HOME
  > C:\Program Files\Microsoft\jdk-17.0.11.9-hotspot（本仓库开发机的常见位置）。

.PARAMETER UseCmake
  强制走 CMake 构建（即使 cl.exe 在 PATH 上）。

.PARAMETER NoExportCheck
  跳过 dumpbin 导出符号检查。

.EXAMPLE
  # 在 "x64 Native Tools Command Prompt for VS 2022" 里：
  cd native\starsword_jvmti
  .\build-win.ps1
  # 产物：build\starsword_jvmti.dll

.EXAMPLE
  # 普通 PowerShell（需要 cmake + VS）：
  .\build-win.ps1 -JdkHome "C:\Program Files\Microsoft\jdk-17.0.11.9-hotspot"
#>
[CmdletBinding()]
param(
    [string]$JdkHome = "",
    [switch]$UseCmake,
    [switch]$NoExportCheck
)

$ErrorActionPreference = 'Stop'
$scriptName = 'build-win'

function Write-Info([string]$msg) { Write-Host "[$scriptName] $msg" }
function Write-Warn([string]$msg) { Write-Host "[$scriptName] WARN: $msg" -ForegroundColor Yellow }
function Fail([string]$msg) { Write-Host "[$scriptName] ERROR: $msg" -ForegroundColor Red; exit 1 }

function Show-ToolchainHelp {
    Write-Host @"
[$scriptName] 没有找到可用的 MSVC 工具链（未找到 cl.exe，且 cmake/Visual Studio 也不可用）。

请在有 Visual Studio 2022（或 2019，需 "使用 C++ 的桌面开发" 工作负载）的机器上按下面任一方式构建：

  方式 A（推荐）：打开 "x64 Native Tools Command Prompt for VS 2022"（开始菜单里搜 Native Tools），然后：
      cd native\starsword_jvmti
      .\build-win.ps1

  方式 B：在普通 PowerShell 里先加载 VS 环境，再构建：
      & "`${env:ProgramFiles(x86)}\Microsoft Visual Studio\2022\Community\Common7\Tools\Launch-VsDevShell.ps1" -Arch amd64
      cd native\starsword_jvmti
      .\build-win.ps1

  方式 C：装好 CMake（>= 3.16）后，脚本会自动用 cmake + Visual Studio 生成器：
      .\build-win.ps1 -UseCmake

  方式 D：手工 cl：
      cl /nologo /LD /O2 /W4 /utf-8 /D_CRT_SECURE_NO_WARNINGS ^
         /I"<JDK>\include" /I"<JDK>\include\win32" /I src ^
         src\*.c /Fe:build\starsword_jvmti.dll /link /INCREMENTAL:NO

  编译成功后可再用 `dumpbin /exports build\starsword_jvmti.dll` 确认存在
  Agent_OnLoad / Agent_OnAttach / JNI_OnLoad 三个导出符号。

注意：本仓库交付机（Windows x64）没有安装任何 C 工具链，也没有联网安装权限，
因此这里只保证源码/构建脚本正确；真实 DLL 必须在上述机器上产出。
"@
    exit 2
}

# ---------------------------------------------------------------------------
# 1) 定位 JDK 17
#
# 优先级：-JdkHome > $env:JDK_HOME > 本仓库开发机常见 JDK17 路径 > $env:JAVA_HOME。
# 注意：本机 $env:JAVA_HOME 可能指向别的 JDK（例如 JDK 25），而项目目标/验证环境是
# JDK 17；因此若拿到的主版本不是 17 会打印 WARN，建议显式 -JdkHome 指向 JDK 17。
# ---------------------------------------------------------------------------
$jdk = $JdkHome
if (-not $jdk) { $jdk = $env:JDK_HOME }
$commonJdk17 = 'C:\Program Files\Microsoft\jdk-17.0.11.9-hotspot'
if (-not $jdk -and (Test-Path -LiteralPath $commonJdk17)) { $jdk = $commonJdk17 }
if (-not $jdk) { $jdk = $env:JAVA_HOME }
if (-not $jdk) { Fail "找不到 JDK 17。请用 -JdkHome <路径> 指定，或设置 JDK_HOME/JAVA_HOME。" }
if (-not (Test-Path -LiteralPath $jdk)) { Fail "JDK 路径不存在：$jdk" }
$jdk = (Resolve-Path -LiteralPath $jdk).Path
$incRoot = Join-Path $jdk 'include'
$incWin = Join-Path $jdk 'include\win32'
if (-not (Test-Path -LiteralPath (Join-Path $incRoot 'jvmti.h'))) {
    Fail "在 $jdk\include 下找不到 jvmti.h，请确认指向 JDK 17 安装目录（不是 JRE）。"
}
Write-Info "JDK_HOME  = $jdk"
$releaseFile = Join-Path $jdk 'release'
if (Test-Path -LiteralPath $releaseFile) {
    $relText = Get-Content -LiteralPath $releaseFile -Raw
    if ($relText -match 'JAVA_VERSION="([^"]+)"') {
        $jdkVersion = $Matches[1]
        Write-Info "JDK 版本  = $jdkVersion"
        if ($jdkVersion -notmatch '^17\.') {
            Write-Warn "目标运行环境是 JDK 17，当前 JDK 是 $jdkVersion。请用 -JdkHome 指向 JDK 17 再构建（JVMTI 1.2 接口兼容，但应按目标版本验证）。"
        }
    }
}

# ---------------------------------------------------------------------------
# 2) 输出目录
# ---------------------------------------------------------------------------
$srcDir = Join-Path $PSScriptRoot 'src'
$outDir = Join-Path $PSScriptRoot 'build'
if (-not (Test-Path -LiteralPath $srcDir)) { Fail "找不到源码目录：$srcDir" }
if (-not (Test-Path -LiteralPath $outDir)) { New-Item -ItemType Directory -Path $outDir | Out-Null }
$dllPath = Join-Path $outDir 'starsword_jvmti.dll'

$sources = @(Get-ChildItem -LiteralPath $srcDir -Filter '*.c' -File | ForEach-Object { $_.FullName })
if ($sources.Count -eq 0) { Fail "src 下没有 .c 文件" }
Write-Info "源文件 $($sources.Count) 个，输出目录：$outDir"

function Test-ExportSymbols([string]$dll) {
    if ($NoExportCheck) {
        Write-Info "已指定 -NoExportCheck，跳过导出符号检查"
        return
    }
    $dumpbin = Get-Command dumpbin.exe -ErrorAction SilentlyContinue
    if (-not $dumpbin) {
        Write-Warn "PATH 上没有 dumpbin.exe，跳过导出符号检查（建议手动执行 dumpbin /exports $dll）"
        return
    }
    $out = (& $dumpbin.Source /nologo /exports $dll 2>&1) | Out-String
    $required = @('Agent_OnLoad', 'Agent_OnAttach', 'JNI_OnLoad')
    foreach ($sym in $required) {
        if ($out -notmatch [regex]::Escape($sym)) {
            Fail "DLL 缺少导出符号 $sym（Windows JVMTI agent 必需 Agent_OnLoad/Agent_OnAttach）。"
        }
    }
    Write-Info "导出符号检查通过：Agent_OnLoad / Agent_OnAttach / JNI_OnLoad"
}

function Invoke-DirectCompile([string]$clPath) {
    Write-Info "使用 cl.exe：$clPath（直接编译模式）"
    $clArgs = @(
        '/nologo', '/LD', '/O2', '/W4', '/utf-8',
        '/D_CRT_SECURE_NO_WARNINGS',
        "/I$incRoot", "/I$incWin", "/I$srcDir"
    ) + $sources + @(
        "/Fe:$dllPath",
        '/link', '/INCREMENTAL:NO'
    )
    & $clPath @clArgs
    if ($LASTEXITCODE -ne 0) {
        Fail "cl.exe 编译失败，退出码 $LASTEXITCODE"
    }
    if (-not (Test-Path -LiteralPath $dllPath)) {
        Fail "编译命令成功但未找到产物：$dllPath"
    }
    $size = (Get-Item -LiteralPath $dllPath).Length
    Write-Info ("构建成功：{0}（{1} 字节）" -f $dllPath, $size)
    Test-ExportSymbols $dllPath
}

function Invoke-CmakeBuild {
    $cmake = Get-Command cmake.exe -ErrorAction SilentlyContinue
    if (-not $cmake) {
        Write-Warn "PATH 上没有 cmake.exe"
        Show-ToolchainHelp
    }

    # 找 Visual Studio 安装（用 vswhere，VS2017+ 自带）
    $generator = $null
    $vswhereCandidates = @()
    if (${env:ProgramFiles(x86)}) {
        $vswhereCandidates += (Join-Path ${env:ProgramFiles(x86)} 'Microsoft Visual Studio\Installer\vswhere.exe')
    }
    if ($env:ProgramFiles) {
        $vswhereCandidates += (Join-Path $env:ProgramFiles 'Microsoft Visual Studio\Installer\vswhere.exe')
    }
    $vswhere = $null
    foreach ($cand in $vswhereCandidates) {
        if (Test-Path -LiteralPath $cand) { $vswhere = $cand; break }
    }
    if ($vswhere) {
        $vsVersion = (& $vswhere -latest -products * -property installationVersion 2>$null) | Select-Object -First 1
        if ($vsVersion -match '^17\.') { $generator = 'Visual Studio 17 2022' }
        elseif ($vsVersion -match '^16\.') { $generator = 'Visual Studio 16 2019' }
    }
    if (-not $generator) {
        Write-Warn "找不到 Visual Studio（或版本过旧）"
        Show-ToolchainHelp
    }

    Write-Info "CMake 构建模式，生成器：$generator"
    & $cmake.Source -S $PSScriptRoot -B $outDir -G $generator -A x64 "-DSS_JDK_HOME=$jdk"
    if ($LASTEXITCODE -ne 0) {
        Fail "cmake configure 失败，退出码 $LASTEXITCODE"
    }
    & $cmake.Source --build $outDir --config Release
    if ($LASTEXITCODE -ne 0) {
        Fail "cmake build 失败，退出码 $LASTEXITCODE"
    }

    # CMakeLists 已把输出拉平到 build 根目录；这里再兜底找一次（兼容旧 CMake）
    if (-not (Test-Path -LiteralPath $dllPath)) {
        $found = @(Get-ChildItem -LiteralPath $outDir -Recurse -Filter 'starsword_jvmti.dll' -File -ErrorAction SilentlyContinue)
        if ($found.Count -gt 0) {
            Copy-Item -LiteralPath $found[0].FullName -Destination $dllPath -Force
        }
    }
    if (-not (Test-Path -LiteralPath $dllPath)) {
        Fail "构建结束但未找到 $dllPath"
    }
    $size = (Get-Item -LiteralPath $dllPath).Length
    Write-Info ("构建成功：{0}（{1} 字节）" -f $dllPath, $size)
    Test-ExportSymbols $dllPath
}

# ---------------------------------------------------------------------------
# 3) 选择构建方式
# ---------------------------------------------------------------------------
$cl = Get-Command cl.exe -ErrorAction SilentlyContinue
if ($cl -and -not $UseCmake) {
    Invoke-DirectCompile $cl.Source
} else {
    Write-Info "未找到 cl.exe 或指定了 -UseCmake，尝试 CMake 模式"
    Invoke-CmakeBuild
}

Write-Info "完成。下一步（M0 实机验证）见 README.md 的 M0 验收步骤。"
exit 0
