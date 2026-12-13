# TrapFixture build (acceptance-only, NOT shipped).
#
# Output: tools/TrapFixture/build/trapfixture.jar
# Requires: agent/build/libs/star_sword_agent-*.jar (contains shaded Javassist).
#
# Usage:
#   powershell -NoProfile -ExecutionPolicy Bypass -File tools\TrapFixture\build.ps1
param(
    [string] $Jdk = 'C:\Program Files\Microsoft\jdk-17.0.11.9-hotspot',
    # Default changed 2026-12-13: build/trapfixture.jar can be locked by a crashed
    # client JVM on this machine, so keep the fresh artifact in build2.
    [string] $OutDir = 'build2'
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$src = Join-Path $PSScriptRoot 'src'
$out = Join-Path $PSScriptRoot $OutDir
$classes = Join-Path $out 'classes'

$agentJar = Get-ChildItem (Join-Path $root 'agent\build\libs') -Filter 'star_sword_agent-*.jar' `
    -ErrorAction SilentlyContinue | Select-Object -First 1
if (-not $agentJar) {
    throw 'agent jar not found; run: gradlew :agent:jar'
}

if (Test-Path $out) { Remove-Item -Recurse -Force $out }
New-Item -ItemType Directory -Force -Path $classes | Out-Null

$sources = Get-ChildItem -Recurse -File (Join-Path $src '*.java') | Select-Object -ExpandProperty FullName
& (Join-Path $Jdk 'bin\javac.exe') -encoding UTF-8 -cp $agentJar.FullName -d $classes $sources
if ($LASTEXITCODE -ne 0) { throw 'fixture javac failed' }

# Bundle the shaded Javassist so the fixture agent is self-contained at runtime.
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [System.IO.Compression.ZipFile]::OpenRead($agentJar.FullName)
try {
    foreach ($entry in $zip.Entries) {
        if (-not $entry.FullName.StartsWith('javassist/')) { continue }
        if ($entry.FullName.EndsWith('/')) { continue }
        $relative = $entry.FullName -replace '/', [System.IO.Path]::DirectorySeparatorChar
        $target = Join-Path $classes $relative
        [System.IO.Directory]::CreateDirectory([System.IO.Path]::GetDirectoryName($target)) | Out-Null
        [System.IO.Compression.ZipFileExtensions]::ExtractToFile($entry, $target, $true)
    }
} finally {
    $zip.Dispose()
}

$manifest = Join-Path $out 'MANIFEST.MF'
@(
    'Manifest-Version: 1.0'
    'Premain-Class: cn.autoforged.trapfixture.TrapFixtureAgent'
    'Agent-Class: cn.autoforged.trapfixture.TrapFixtureAgent'
    'Can-Retransform-Classes: true'
    'Can-Redefine-Classes: true'
) | Set-Content -Path $manifest -Encoding ASCII

$jarPath = Join-Path $out 'trapfixture.jar'
& (Join-Path $Jdk 'bin\jar.exe') --create --file $jarPath --manifest $manifest -C $classes .
if ($LASTEXITCODE -ne 0) { throw 'fixture jar failed' }

Write-Host "TrapFixture built: $jarPath"
Write-Host "Run (client JVM): -javaagent:$jarPath"
