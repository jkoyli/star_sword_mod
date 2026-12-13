# Task 0: two java agents in one JVM; prove A (own manager cannot see an earlier agent's
# transformer instance) and B (global class enumeration + redefine transform to return null),
# then prove B is reversible by restoring the baseline bytes.
#
# Order matters: defense starts first (earlier in the hook chain), attacker second
# (later, overwrites the defense injection) -- this mirrors a runtime-attached attacker.
#
# Usage: powershell -NoProfile -File tools/s3-fixture/run-task0.ps1 [-NoNative]
# Exit 0 = B feasible and reversible; 1 = failed; 2 = build/environment failure.

[CmdletBinding()]
param(
    [string]$Jdk = '',
    [string]$NativeLib = '',
    [switch]$NoNative
)

$ErrorActionPreference = 'Stop'
$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path
$out = Join-Path $repoRoot 'build\s3-fixture'

function Find-Jdk17([string] $explicit) {
    $candidates = @()
    if ($explicit) { $candidates += $explicit }
    if ($env:STAR_SWORD_JDK17) { $candidates += $env:STAR_SWORD_JDK17 }
    if ($env:JAVA_HOME) { $candidates += $env:JAVA_HOME }
    $candidates += 'C:\Program Files\Microsoft\jdk-17.0.11.9-hotspot'
    foreach ($candidate in $candidates) {
        if ([string]::IsNullOrWhiteSpace($candidate)) { continue }
        $exe = Join-Path $candidate 'bin\java.exe'
        if (-not (Test-Path -LiteralPath $exe)) { continue }
        $release = Join-Path $candidate 'release'
        if (Test-Path -LiteralPath $release) {
            $content = Get-Content -LiteralPath $release -Raw
            if ($content -match 'JAVA_VERSION="(\d+)') {
                if ([int]$Matches[1] -eq 17) { return $candidate }
                continue
            }
        }
        return $candidate
    }
    return $null
}

$jdkHome = Find-Jdk17 $Jdk
if (-not $jdkHome) { Write-Host 'JDK 17 not found'; exit 2 }
$java = Join-Path $jdkHome 'bin\java.exe'

& (Join-Path $PSScriptRoot 'build.ps1') -JdkPath $jdkHome -OutDir $out
if ($LASTEXITCODE -ne 0) { Write-Host 'fixture build failed'; exit 2 }

$defenseJar = Join-Path $out 'defense-agent.jar'
$attackerJar = Join-Path $out 'attacker-agent.jar'
$harness = Join-Path $out 'classes\harness'
$dumpDir = Join-Path $out 'dump'
New-Item -ItemType Directory -Force -Path $dumpDir | Out-Null
$log = Join-Path $out 'task0.log'

$jvmArgs = @()
if (-not $NoNative) {
    if (-not $NativeLib) {
        $NativeLib = Join-Path $repoRoot 'native\starsword_jvmti\build-snap\starsword_jvmti.dll'
    }
    if (Test-Path -LiteralPath $NativeLib) {
        $nativeLog = Join-Path $out 'native.log'
        $options = 'log=' + ($nativeLog -replace '\\', '/') +
            ',dumpdir=' + ($dumpDir -replace '\\', '/') +
            ',applydump=1,applydumppoll=100'
        $jvmArgs += ('-agentpath:' + $NativeLib + '=' + $options)
    } else {
        Write-Host ('WARN native lib not found, running without applydump: ' + $NativeLib)
    }
}
$jvmArgs += ('-javaagent:' + $defenseJar)
$jvmArgs += ('-javaagent:' + $attackerJar)
$jvmArgs += @('-cp', ($harness + ';' + (Join-Path $out 'classes\base')), 's3fixture.Main')

Write-Host 'RUN TASK 0 FIXTURE'
Write-Host ('  java : ' + $java)
Write-Host ('  args : ' + ($jvmArgs -join ' '))
$output = & $java @jvmArgs 2>&1 | Tee-Object -FilePath $log
$exit = $LASTEXITCODE

$text = ($output | Out-String)
Write-Host ''
Write-Host '--- TASK 0 MARKERS ---'
foreach ($line in ($output | Where-Object { $_ -match '^\[fixture-|^TASK0' })) {
    Write-Host ('  ' + $line)
}
$ok = $text -match 'TASK0 RESULT B=FEASIBLE REVERSIBLE=1'
$own = $text -match 'attackerInOwnManager=0'
$neutral = $text -match 'phase2\] getHealth=100 attackerNeutralized=1'
$restored = $text -match 'phase3\] getHealth=1 attackerRestored=1'
Write-Host ''
Write-Host ('  A own-manager-cannot-see-attacker = ' + $own)
Write-Host ('  B attacker neutralized            = ' + $neutral)
Write-Host ('  C attacker restored (reversible)  = ' + $restored)
Write-Host ('  log = ' + $log)
if ($ok -and $own -and $neutral -and $restored) {
    Write-Host 'TASK0 PASS (B feasible + reversible; native heap enumeration not required)'
    exit 0
}
Write-Host ('TASK0 FAIL (java exit=' + $exit + ')')
exit 1
