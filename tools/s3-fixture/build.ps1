# Task 0 fixture build (pure JDK; no Gradle, no game classes, no third-party libs).
#
# Outputs:
#   build/s3-fixture/defense-agent.jar   first -javaagent (our injection, earlier in the chain)
#   build/s3-fixture/attacker-agent.jar  second -javaagent (overwrite source, later in the chain)
#   build/s3-fixture/classes/harness     fixture Main
#
# Usage: powershell -NoProfile -File tools/s3-fixture/build.ps1

[CmdletBinding()]
param(
    [string]$JdkPath = '',
    [string]$OutDir = ''
)

$ErrorActionPreference = 'Stop'
$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path

function Find-Jdk17Home([string] $explicit) {
    $candidates = @()
    if ($explicit) { $candidates += $explicit }
    if ($env:STAR_SWORD_JDK17) { $candidates += $env:STAR_SWORD_JDK17 }
    $candidates += 'C:\Program Files\Microsoft\jdk-17.0.11.9-hotspot'
    $candidates += Get-ChildItem 'C:\Program Files\*\jdk*17*', 'C:\Program Files\Java\jdk*17*' `
        -Directory -ErrorAction SilentlyContinue | Select-Object -ExpandProperty FullName
    if ($env:JAVA_HOME) { $candidates += $env:JAVA_HOME }
    foreach ($candidate in $candidates) {
        if ([string]::IsNullOrWhiteSpace($candidate)) { continue }
        $exe = Join-Path $candidate 'bin\javac.exe'
        if (-not (Test-Path -LiteralPath $exe)) { continue }
        $release = Join-Path $candidate 'release'
        if (Test-Path -LiteralPath $release) {
            $content = Get-Content -LiteralPath $release -Raw
            if ($content -match 'JAVA_VERSION="(\d+)') {
                if ([int]$Matches[1] -eq 17) { return $candidate }
                continue
            }
        }
    }
    return ''
}

$jdkHome = Find-Jdk17Home $JdkPath
if (-not $jdkHome) {
    Write-Error 'JDK 17 is required for the S3 fixture build.'
    exit 1
}
$jdkInfo = @{ Home = $jdkHome; Major = 17 }
$javac = Join-Path $jdkInfo.Home 'bin\javac.exe'
$jar = Join-Path $jdkInfo.Home 'bin\jar.exe'
Write-Host ('JDK 17: ' + $jdkInfo.Home)

if (-not $OutDir) { $OutDir = Join-Path $repoRoot 'build\s3-fixture' }
$out = [System.IO.Path]::GetFullPath($OutDir)
if (Test-Path -LiteralPath $out) { Remove-Item -LiteralPath $out -Recurse -Force }
New-Item -ItemType Directory -Force -Path $out | Out-Null

function Compile {
    param(
        [string[]] $Sources,
        [string] $Dest,
        [string[]] $ClassPath = @()
    )
    New-Item -ItemType Directory -Force -Path $Dest | Out-Null
    $javacArgs = @('-encoding', 'UTF-8', '-d', $Dest)
    if ($ClassPath.Count -gt 0) {
        $javacArgs += @('-cp', ($ClassPath -join ';'))
    }
    $javacArgs += $Sources
    & $javac @javacArgs
    if ($LASTEXITCODE -ne 0) { throw ('javac failed for ' + $Dest) }
}

# 1) Three Subject variants: same class name fixture.Subject, only method bodies differ.
Compile -Sources @((Join-Path $PSScriptRoot 'base\fixture\Subject.java')) `
    -Dest (Join-Path $out 'classes\base')
Compile -Sources @((Join-Path $PSScriptRoot 'variants\attacker\fixture\Subject.java')) `
    -Dest (Join-Path $out 'classes\attacker-variant')
Compile -Sources @((Join-Path $PSScriptRoot 'variants\defense\fixture\Subject.java')) `
    -Dest (Join-Path $out 'classes\defense-variant')

# 2) Production classes relevant to task 0 (compiled from this repo, not a parallel copy).
$agentSrc = Join-Path $repoRoot 'agent\src\main\java\cn\autoforged\star_sword_mod_1785589476\agent'
$agentClasses = Join-Path $out 'classes\agent'
Compile -Sources @(
    (Join-Path $agentSrc 'AgentLog.java'),
    (Join-Path $agentSrc 'TrustAnchor.java'),
    (Join-Path $agentSrc 'TransformerAttribution.java'),
    (Join-Path $agentSrc 'ClassStructure.java'),
    (Join-Path $agentSrc 'S3QuarantinePatch.java'),
    (Join-Path $agentSrc 'S3Baseline.java'),
    (Join-Path $agentSrc 'TransformerInventory.java')
) -Dest $agentClasses

# 3) Two agents + harness.
Compile -Sources @((Join-Path $PSScriptRoot 'defense\s3fixture\defense\DefenseAgent.java')) `
    -Dest (Join-Path $out 'classes\defense') -ClassPath @($agentClasses)
Compile -Sources @((Join-Path $PSScriptRoot 'attacker\s3fixture\attacker\AttackerAgent.java')) `
    -Dest (Join-Path $out 'classes\attacker')
Compile -Sources @((Join-Path $PSScriptRoot 'harness\s3fixture\Main.java')) `
    -Dest (Join-Path $out 'classes\harness')

# 4) Resources: variant class files under unique resource paths (internal name unchanged).
$resDefense = Join-Path $out 'res\defense\s3fixture\defense'
$resAttacker = Join-Path $out 'res\attacker\s3fixture\attacker'
New-Item -ItemType Directory -Force -Path $resDefense, $resAttacker | Out-Null
Copy-Item (Join-Path $out 'classes\defense-variant\fixture\Subject.class') `
    (Join-Path $resDefense 'Subject.class')
Copy-Item (Join-Path $out 'classes\attacker-variant\fixture\Subject.class') `
    (Join-Path $resAttacker 'Subject.class')

$defenseManifest = Join-Path $out 'defense.mf'
$attackerManifest = Join-Path $out 'attacker.mf'
Set-Content -LiteralPath $defenseManifest -Encoding ASCII -Value @(
    'Premain-Class: s3fixture.defense.DefenseAgent',
    'Can-Retransform-Classes: true',
    'Can-Redefine-Classes: true',
    ''
)
Set-Content -LiteralPath $attackerManifest -Encoding ASCII -Value @(
    'Premain-Class: s3fixture.attacker.AttackerAgent',
    'Can-Retransform-Classes: true',
    'Can-Redefine-Classes: true',
    ''
)

$defenseJar = Join-Path $out 'defense-agent.jar'
$attackerJar = Join-Path $out 'attacker-agent.jar'
& $jar cfm $defenseJar $defenseManifest -C (Join-Path $out 'classes\defense') . `
    -C $agentClasses . -C (Join-Path $out 'res\defense') .
if ($LASTEXITCODE -ne 0) { throw 'jar failed (defense)' }
& $jar cfm $attackerJar $attackerManifest -C (Join-Path $out 'classes\attacker') . `
    -C (Join-Path $out 'res\attacker') .
if ($LASTEXITCODE -ne 0) { throw 'jar failed (attacker)' }

Write-Host ('OUT: ' + $out)
Write-Host ('  defense  : ' + $defenseJar)
Write-Host ('  attacker : ' + $attackerJar)
Write-Host ('  harness  : ' + (Join-Path $out 'classes\harness'))
