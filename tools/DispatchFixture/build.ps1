# DispatchFixture build (acceptance only; never shipped).
#
# Uses existing Forge 1.20.1 artifacts and the Mixin jar from the Gradle cache; no new deps:
#   - forge-1.20.1-47.4.10-srg.jar       runtime SRG names (fixture source uses m_*/f_*)
#   - forge-1.20.1-47.4.10-universal.jar Forge event classes
#   - javafmllanguage-*.jar             @Mod annotation
#   - eventbus-*.jar                    @SubscribeEvent (kept for extensions)
#   - modlauncher-*.jar                 ILaunchPluginService
#   - mixin-0.8.5.jar                   @Mixin/@Inject
#
# Usage:
#   powershell -NoProfile -ExecutionPolicy Bypass -File tools\DispatchFixture\build.ps1
# Output:
#   tools/DispatchFixture/build/dispatchfixture.jar
param(
    [string] $Jdk = 'C:\Program Files\Microsoft\jdk-17.0.11.9-hotspot',
    [string] $OutDir = 'build'
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$src = Join-Path $PSScriptRoot 'src'
$out = Join-Path $PSScriptRoot $OutDir
$classes = Join-Path $out 'classes'

function Find-FirstJar([string[]] $roots, [string] $pattern) {
    foreach ($r in $roots) {
        if (-not (Test-Path $r)) { continue }
        $hit = Get-ChildItem -Recurse -File $r -Filter $pattern -ErrorAction SilentlyContinue |
            Select-Object -First 1
        if ($hit) { return $hit.FullName }
    }
    throw "dependency jar not found: $pattern (roots: $($roots -join ', '))"
}

$userGradle = Join-Path $env:USERPROFILE '.gradle\caches'
$workspaceGradle = Join-Path $root '.gradle\caches'
$searchRoots = @(
    (Join-Path $workspaceGradle 'forge_gradle'),
    (Join-Path $userGradle 'forge_gradle'),
    (Join-Path $userGradle 'modules-2')
)

$forgeSrg = Find-FirstJar $searchRoots 'forge-1.20.1-47.4.10-srg.jar'
$forgeUniversal = Find-FirstJar $searchRoots 'forge-1.20.1-47.4.10-universal.jar'
$javaFml = Find-FirstJar $searchRoots 'javafmllanguage-1.20.1-47.4.10.jar'
$eventBus = Find-FirstJar $searchRoots 'eventbus-6.0.5.jar'
$modLauncher = Find-FirstJar @('C:\mcv\server\libraries', $userGradle) 'modlauncher-10.0.9.jar'
$mixin = Find-FirstJar @('C:\mcv\server\libraries', $userGradle) 'mixin-0.8.5.jar'
$asm = Find-FirstJar $searchRoots 'asm-9.5.jar'
$asmTree = Find-FirstJar $searchRoots 'asm-tree-9.5.jar'

$cp = @($forgeSrg, $forgeUniversal, $javaFml, $eventBus, $modLauncher, $mixin, $asm, $asmTree) -join ';'
Write-Host 'classpath:'
$cp -split ';' | ForEach-Object { Write-Host "  $_" }

if (Test-Path $out) { Remove-Item -Recurse -Force $out }
New-Item -ItemType Directory -Force -Path $classes | Out-Null

$sources = Get-ChildItem -Recurse -File (Join-Path $src '*.java') |
    Select-Object -ExpandProperty FullName
& (Join-Path $Jdk 'bin\javac.exe') -encoding UTF-8 -proc:none -cp $cp -d $classes $sources
if ($LASTEXITCODE -ne 0) { throw 'fixture javac failed' }

# Resources (mods.toml / mixins.json / META-INF/services)
$resources = Join-Path $src 'main\resources'
Copy-Item -Recurse -Force (Join-Path $resources '*') $classes

$manifest = Join-Path $out 'MANIFEST.MF'
@(
    'Manifest-Version: 1.0'
    'MixinConfigs: dispatchfixture.mixins.json'
    'Implementation-Title: DispatchFixture'
    'Implementation-Version: 1.0.0'
) | Set-Content -Path $manifest -Encoding ASCII

$jarPath = Join-Path $out 'dispatchfixture.jar'
& (Join-Path $Jdk 'bin\jar.exe') --create --file $jarPath --manifest $manifest -C $classes .
if ($LASTEXITCODE -ne 0) { throw 'fixture jar failed' }

$size = (Get-Item $jarPath).Length
Write-Host ''
Write-Host "DispatchFixture built: $jarPath ($size bytes)"
Write-Host 'Deploy: copy to <server>/mods/; server must run Forge 1.20.1 (SRG runtime).'
