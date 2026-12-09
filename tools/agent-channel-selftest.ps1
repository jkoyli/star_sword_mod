# Mod-side channel wiring self test (no game, no Minecraft classes).
#
# Verifies:
#   1) NativeChannel offline logic  -> NATIVE CHANNEL TEST OK
#   1b) HybridChannelPolicy offline logic -> HYBRID CHANNEL SELFTEST OK
#   1c) native-lib extraction (synthetic jar + real dist/*.JAR) -> NATIVE LIB EXTRACTION SELFTEST OK
#   1d) AgentConfig config-file layer (system prop > config > default) -> AGENT CONFIG SELFTEST OK
#   2) helper process native mode   -> java -cp <agent jar> Attacher <pid> --lib <dll> --lib-options ...
#      (same code path the mod uses; requires the native toolchain build)
#   3) helper process java mode     -> legacy loadAgent path still works
#   4) native failure path          -> missing lib exits non-zero (mod then falls back to java in auto mode)
#
# Exit 0 and prints "AGENT CHANNEL SELFTEST OK" when everything checks out.
# The native part is SKIPPED (not failed) when no DLL can be found on this machine.
$ErrorActionPreference = 'Continue'

function Resolve-Jdk {
    if ($env:JAVA_HOME -and (Test-Path (Join-Path $env:JAVA_HOME 'bin\javac.exe'))) { return $env:JAVA_HOME }
    $pinned = 'C:\Program Files\Microsoft\jdk-17.0.11.9-hotspot'
    if (Test-Path (Join-Path $pinned 'bin\javac.exe')) { return $pinned }
    throw 'JDK 17 not found (set JAVA_HOME)'
}

function Find-NativeLib {
    $names = @('starsword_jvmti.dll', 'libstarsword_jvmti.so', 'libstarsword_jvmti.dylib')
    $candidates = @()
    if ($env:STARSWORD_JVMTI_LIB) { $candidates += $env:STARSWORD_JVMTI_LIB }
    if ($env:STARSWORD_JVMTI_TOOLCHAIN_OUT) { $candidates += (Join-Path $env:STARSWORD_JVMTI_TOOLCHAIN_OUT 'starsword_jvmti.dll') }
    if ($env:LOCALAPPDATA) { $candidates += (Join-Path $env:LOCALAPPDATA 'native-toolchain\out\starsword_jvmti\starsword_jvmti.dll') }
    foreach ($n in $names) {
        $candidates += (Join-Path $repoRoot ('native\starsword_jvmti\build\' + $n))
        $candidates += (Join-Path $repoRoot ('native\starsword_jvmti\build\Release\' + $n))
    }
    foreach ($c in $candidates) { if ($c -and (Test-Path $c)) { return $c } }
    return $null
}

$repoRoot = Resolve-Path (Join-Path $PSScriptRoot '..')
$jdk = Resolve-Jdk
$java = Join-Path $jdk 'bin\java.exe'
$javac = Join-Path $jdk 'bin\javac.exe'
$failures = 0
function Check([string]$name, [bool]$ok) {
    if ($ok) { Write-Host "[PASS] $name" } else { Write-Host "[FAIL] $name"; $script:failures++ }
}

$work = Join-Path $env:TEMP ('ss-agent-channel-' + [guid]::NewGuid().ToString('N').Substring(0, 8))
$target = $null
New-Item -ItemType Directory -Force -Path $work | Out-Null

try {
    Write-Host '=== [1/4] NativeChannel offline logic ==='
    $classes = Join-Path $work 'classes'
    New-Item -ItemType Directory -Force -Path $classes | Out-Null
    & $javac -encoding UTF-8 -d $classes `
        (Join-Path $repoRoot 'src\main\java\cn\autoforged\star_sword_mod_1785589476\agent\AgentConfig.java') `
        (Join-Path $repoRoot 'src\main\java\cn\autoforged\star_sword_mod_1785589476\agent\NativeChannel.java') `
        (Join-Path $repoRoot 'tools\NativeChannelTest.java')
    Check 'NativeChannel compiles' ($LASTEXITCODE -eq 0)
    $channelOut = & $java -cp $classes NativeChannelTest 2>&1
    $channelText = ($channelOut | Out-String)
    Check 'NativeChannel semantics test' ($channelText -match 'NATIVE CHANNEL TEST OK')

    Write-Host '=== [1b/4] hybrid channel / native extraction self tests ==='
    # 混合通道决策逻辑（HybridChannelPolicy）——native 成功后仍要追加 java 钩子。
    $hybridDir = Join-Path $work 'hybrid-classes'
    New-Item -ItemType Directory -Force -Path $hybridDir | Out-Null
    & $javac -encoding UTF-8 -d $hybridDir `
        (Join-Path $repoRoot 'src\main\java\cn\autoforged\star_sword_mod_1785589476\agent\HybridChannelPolicy.java') `
        (Join-Path $repoRoot 'src\main\java\cn\autoforged\star_sword_mod_1785589476\agent\HybridChannelSelfTest.java')
    Check 'HybridChannelPolicy compiles' ($LASTEXITCODE -eq 0)
    $hybridOut = & $java -cp $hybridDir cn.autoforged.star_sword_mod_1785589476.agent.HybridChannelSelfTest 2>&1
    Check 'hybrid channel policy selftest' ((($hybridOut | Out-String)) -match 'HYBRID CHANNEL SELFTEST OK')

    # jar 内嵌原生库的提取链路（分发形态 W2/T5d 的基础）。
    & $javac -encoding UTF-8 -d $classes `
        (Join-Path $repoRoot 'src\main\java\cn\autoforged\star_sword_mod_1785589476\agent\AgentConfig.java') `
        (Join-Path $repoRoot 'src\main\java\cn\autoforged\star_sword_mod_1785589476\agent\NativeChannel.java') `
        (Join-Path $repoRoot 'src\main\java\cn\autoforged\star_sword_mod_1785589476\agent\NativeLibExtractionSelfTest.java')
    Check 'NativeLibExtractionSelfTest compiles' ($LASTEXITCODE -eq 0)
    $extractOut = & $java -cp $classes cn.autoforged.star_sword_mod_1785589476.agent.NativeLibExtractionSelfTest 2>&1
    Check 'native lib extraction selftest (synthetic)' ((($extractOut | Out-String)) -match 'NATIVE LIB EXTRACTION SELFTEST OK')

    # 真实分发 jar（gradlew distJar 产物）：jar 内确有 DLL，且提取链路可用。
    $distJar = Get-ChildItem (Join-Path $repoRoot 'dist') -Filter 'star_sword_mod-*.JAR' -ErrorAction SilentlyContinue |
        Sort-Object LastWriteTime -Descending | Select-Object -First 1
    if ($distJar) {
        Add-Type -AssemblyName System.IO.Compression.FileSystem
        $zip = [System.IO.Compression.ZipFile]::OpenRead($distJar.FullName)
        try {
            $nativeEntry = $zip.Entries | Where-Object {
                $_.FullName -match '^starsword/native/[^/]+/[^/]+\.(dll|so|dylib)$'
            } | Select-Object -First 1 -ExpandProperty FullName
        } finally {
            $zip.Dispose()
        }
        Check "dist jar embeds native lib ($($distJar.Name))" ($null -ne $nativeEntry)
        if ($nativeEntry) {
            $gameDir = Join-Path $work 'game-extract'
            New-Item -ItemType Directory -Force -Path $gameDir | Out-Null
            $realOut = & $java -cp $classes cn.autoforged.star_sword_mod_1785589476.agent.NativeLibExtractionSelfTest $distJar.FullName $gameDir 2>&1
            Check 'native lib extraction selftest (real dist jar)' ((($realOut | Out-String)) -match 'NATIVE LIB EXTRACTION SELFTEST OK')
        }
    } else {
        Write-Host '  [SKIP] no dist/star_sword_mod-*.JAR (run: gradlew distJar)'
    }

    Write-Host '=== [1d/4] agent config (config/star_sword/agent.properties) self test ==='
    # 开关落 config 的读取层：系统属性（显式设置）> config 文件 > 默认值；缺文件行为不变。
    $configDir = Join-Path $work 'config-classes'
    New-Item -ItemType Directory -Force -Path $configDir | Out-Null
    & $javac -encoding UTF-8 -d $configDir `
        (Join-Path $repoRoot 'src\main\java\cn\autoforged\star_sword_mod_1785589476\agent\NativeChannel.java') `
        (Join-Path $repoRoot 'src\main\java\cn\autoforged\star_sword_mod_1785589476\agent\HybridChannelPolicy.java') `
        (Join-Path $repoRoot 'src\main\java\cn\autoforged\star_sword_mod_1785589476\agent\AgentConfig.java') `
        (Join-Path $repoRoot 'src\main\java\cn\autoforged\star_sword_mod_1785589476\agent\AgentConfigSelfTest.java')
    Check 'AgentConfig compiles' ($LASTEXITCODE -eq 0)
    if ($LASTEXITCODE -eq 0) {
        $configOut = & $java -cp $configDir cn.autoforged.star_sword_mod_1785589476.agent.AgentConfigSelfTest 2>&1
        $configText = ($configOut | Out-String)
        Check 'agent config file selftest' ($configText -match 'AGENT CONFIG SELFTEST OK')
        if ($configText -notmatch 'AGENT CONFIG SELFTEST OK') { Write-Host $configText }
    }

    Write-Host '=== [1e/4] premain setup script static checks (read-only) ==='
    # 部署链静态检查：脚本存在、新参数声明、完整 JAVA_TOOL_OPTIONS 三形式、patchdir 校验函数。
    # 不启动 JVM、不读 agent jar、不写任何文件。
    $premainSetup = Join-Path $repoRoot 'tools\starsword-premain-setup.ps1'
    Check 'premain setup script exists' (Test-Path -LiteralPath $premainSetup -PathType Leaf)
    $premainSetupText = if (Test-Path -LiteralPath $premainSetup -PathType Leaf) { Get-Content -LiteralPath $premainSetup -Raw } else { '' }
    Check 'premain setup declares -AgentOptions and -PatchDir parameters' `
        ($premainSetupText -match '\[string\]\$AgentOptions' -and $premainSetupText -match '\[string\]\$PatchDir')
    Check 'premain setup prints full JAVA_TOOL_OPTIONS in set/$env:/setx forms' `
        ($premainSetupText -match 'set "JAVA_TOOL_OPTIONS=' -and $premainSetupText -match '\$env:JAVA_TOOL_OPTIONS' -and $premainSetupText -match 'setx JAVA_TOOL_OPTIONS')
    Check 'premain setup validates patchdir against manifest.tsv/classes (Assert-PatchDir)' `
        ($premainSetupText -match 'function Assert-PatchDir' -and $premainSetupText -match 'manifest\.tsv' -and $premainSetupText -match 'patchdir=')

    Write-Host '=== [2/4] helper native mode (same code path as the mod) ==='
    $agentJar = Get-ChildItem (Join-Path $repoRoot 'agent\build\libs') -Filter 'star_sword_agent-*.jar' -ErrorAction SilentlyContinue |
        Sort-Object LastWriteTime -Descending | Select-Object -First 1
    if (-not $agentJar) { throw 'agent jar missing; run: gradlew :agent:jar' }
    $lib = Find-NativeLib
    Write-Host "  agent jar = $($agentJar.FullName)"
    # Read-only: the agent jar must be usable as BOTH a premain agent (-javaagent:..., the E6
    # env entry) and an attach agent (Agent-Class). No JVM is started for this check.
    $agentManifest = ''
    try {
        Add-Type -AssemblyName System.IO.Compression.FileSystem
        $agentZip = [System.IO.Compression.ZipFile]::OpenRead($agentJar.FullName)
        try {
            $manifestEntry = $agentZip.GetEntry('META-INF/MANIFEST.MF')
            if ($manifestEntry) {
                $manifestReader = New-Object System.IO.StreamReader($manifestEntry.Open())
                try { $agentManifest = $manifestReader.ReadToEnd() } finally { $manifestReader.Close() }
            }
        } finally { $agentZip.Dispose() }
    } catch { $agentManifest = '' }
    # unfold MANIFEST continuation lines (a header may wrap with one leading space)
    $agentManifestFlat = if ($agentManifest) { $agentManifest -replace "\r?\n ", '' } else { '' }
    Check 'agent jar MANIFEST has Premain-Class (E6 env premain entry)' ($agentManifestFlat -match '(?m)^Premain-Class:\s*\S+')
    Check 'agent jar MANIFEST has Agent-Class (attach entry)' ($agentManifestFlat -match '(?m)^Agent-Class:\s*\S+')
    if (-not $lib) { Write-Host '  [SKIP] native lib not found (build it with the native toolchain)' }
    else { Write-Host "  native lib = $lib" }

    # dummy target JVM: prints PID, then sleeps long enough for the helper to attach
    $dummy = Join-Path $work 'DummyTarget.java'
    @'
public final class DummyTarget {
    public static void main(String[] a) throws Exception {
        System.out.println("PID=" + ProcessHandle.current().pid());
        System.out.flush();
        Thread.sleep(25000);
    }
}
'@ | Set-Content -Encoding ASCII $dummy
    & $javac -encoding UTF-8 -d $work $dummy
    Check 'dummy target compiles' ($LASTEXITCODE -eq 0)

    $target = Start-Process -FilePath $java -ArgumentList @('-cp', $work, 'DummyTarget') `
        -RedirectStandardOutput (Join-Path $work 'target.out') -PassThru -WindowStyle Hidden
    $targetPid = $null
    for ($i = 0; $i -lt 100; $i++) {
        Start-Sleep -Milliseconds 100
        $line = Get-Content (Join-Path $work 'target.out') -ErrorAction SilentlyContinue |
            Select-String '^PID=' | Select-Object -First 1
        if ($line) { $targetPid = ($line.Line -replace '^PID=', '').Trim(); break }
    }
    Check 'dummy target PID captured' ($null -ne $targetPid)

    if ($lib -and $targetPid) {
        $nativeLog = Join-Path $work 'native.log'
        $libOptions = "log=$nativeLog"
        $nativeOut = & $java -cp $agentJar.FullName `
            'cn.autoforged.star_sword_mod_1785589476.agent.Attacher' $targetPid `
            '--lib' $lib '--lib-options' $libOptions 2>&1
        $nativeExit = $LASTEXITCODE
        Check 'helper native mode exit=0' ($nativeExit -eq 0)
        Check 'helper reports channel=native' ((($nativeOut | Out-String)) -match 'load OK channel=native mode=path')
        Start-Sleep -Milliseconds 300
        $logText = if (Test-Path $nativeLog) { Get-Content $nativeLog -Raw } else { '' }
        Check 'target JVM native agent initialised' ($logText -match 'agent\.getenv ok=1')
    }

    Write-Host '=== [3/4] helper native failure path (missing lib) ==='
    if ($targetPid) {
        & $java -cp $agentJar.FullName `
            'cn.autoforged.star_sword_mod_1785589476.agent.Attacher' $targetPid `
            '--lib' (Join-Path $work 'no-such.dll') 2>&1 | Out-Null
        Check 'helper native exits non-zero on missing lib' ($LASTEXITCODE -ne 0)
    }

    Write-Host '=== [4/4] helper java agent mode (legacy path) ==='
    if ($targetPid) {
        $javaOut = & $java -cp $agentJar.FullName `
            'cn.autoforged.star_sword_mod_1785589476.agent.Attacher' $targetPid `
            $agentJar.FullName 'mode=probe' 2>&1
        $javaExit = $LASTEXITCODE
        Check 'helper java mode exit=0 (legacy channel still works)' ($javaExit -eq 0)
        Check 'helper reports channel=java' ((($javaOut | Out-String)) -match 'attach OK channel=java')
    }

    if ($target -and -not $target.HasExited) { $target.Kill() }
    Write-Host '=== summary ==='
    if ($failures -eq 0) {
        Write-Host 'AGENT CHANNEL SELFTEST OK'
        exit 0
    }
    Write-Host "AGENT CHANNEL SELFTEST FAILED ($failures)"
    exit 1
} finally {
    if ($target -and -not $target.HasExited) { $target.Kill() }
    Remove-Item -Recurse -Force $work -ErrorAction SilentlyContinue
}


