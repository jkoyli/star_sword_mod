#requires -Version 5.1
<#
.SYNOPSIS
    Builds the generic end-to-end offline-patch fixture used by the native agent's M2 test.

.DESCRIPTION
    Fully synthetic and neutral: compiles src/starsword/selftest/*.java with the local JDK, packages
    them into build/inputs.jar, then drives native/patch's CLI to produce a patchDir:

        build/patchdir/
        ├─ classes/starsword.selftest.Guard.class
        ├─ manifest.tsv          (4 columns, no header)
        └─ fingerprints.json

    and compares behavior before/after:
        build/before.txt   (unpatched class bytes)   => GUARD allow=false limit=1 untouched=5
        build/after.txt    (patched class bytes)     => GUARD allow=true  limit=42 untouched=5
        build/expected.txt (machine-readable description of the expected flip)

    It also self-checks the patchDir contract: every SHA-256 in manifest.tsv must match the actual
    bytes on disk (orig = compiled class / input jar entry, patched = patchdir class file).

    Exit code 0 + final line "FIXTURE OK" on success; throws (non-zero) on any mismatch.
#>
$ErrorActionPreference = 'Stop'

# ---- locate JDK 17 (pinned first, then JAVA_HOME) ----
$jdk = $null
if (Test-Path 'C:\Program Files\Microsoft\jdk-17.0.11.9-hotspot\bin\java.exe') {
    $jdk = 'C:\Program Files\Microsoft\jdk-17.0.11.9-hotspot'
} elseif ($env:JAVA_HOME -and (Test-Path (Join-Path $env:JAVA_HOME 'bin\java.exe'))) {
    $jdk = $env:JAVA_HOME
} else {
    throw "JDK 17 not found. Set JAVA_HOME or install the pinned JDK at C:\Program Files\Microsoft\jdk-17.0.11.9-hotspot"
}
$java = Join-Path $jdk 'bin\java.exe'
$javac = Join-Path $jdk 'bin\javac.exe'
$jarExe = Join-Path $jdk 'bin\jar.exe'

$fixtureDir = $PSScriptRoot
$patchDir = Join-Path (Split-Path -Parent $PSScriptRoot) 'patch'
$patchClasses = Join-Path $patchDir 'build\classes'
$specFile = Join-Path $fixtureDir 'targets.synthetic.tsv'

function Get-Sha256([string]$path) {
    if (-not (Test-Path -LiteralPath $path)) {
        throw "file missing: $path"
    }
    return (Get-FileHash -LiteralPath $path -Algorithm SHA256).Hash.ToLowerInvariant()
}

Push-Location $fixtureDir
try {
    # ---- 0) build the patch tool if needed ----
    if (-not (Test-Path (Join-Path $patchClasses 'starsword\patch\PatchTool.class'))) {
        Write-Host "[fixture] building native/patch ..."
        & (Join-Path $patchDir 'build.ps1')
        if ($LASTEXITCODE -ne 0) { throw "native/patch build failed (exit $LASTEXITCODE)" }
    }

    # ---- 1) clean + compile synthetic sources ----
    Write-Host "[fixture] compiling synthetic classes ..."
    Remove-Item -Recurse -Force 'build' -ErrorAction SilentlyContinue
    New-Item -ItemType Directory -Force -Path 'build\classes' | Out-Null
    $sources = Get-ChildItem -Path 'src\starsword\selftest' -Filter '*.java' | ForEach-Object { $_.FullName }
    & $javac --release 17 -encoding UTF-8 -d 'build\classes' $sources
    if ($LASTEXITCODE -ne 0) { throw "javac failed (exit $LASTEXITCODE)" }
    $guardClass = 'build\classes\starsword\selftest\Guard.class'
    $runnerClass = 'build\classes\starsword\selftest\Runner.class'
    if (-not (Test-Path $guardClass) -or -not (Test-Path $runnerClass)) { throw 'expected synthetic classes missing' }

    # ---- 2) package build/inputs.jar ----
    Write-Host "[fixture] packaging build/inputs.jar ..."
    & $jarExe --create --file 'build\inputs.jar' -C 'build\classes' .
    if ($LASTEXITCODE -ne 0) { throw "jar failed (exit $LASTEXITCODE)" }

    # ---- 3) scan ----
    Write-Host "[fixture] scan ..."
    & $java -cp $patchClasses starsword.patch.PatchTool scan 'build\inputs.jar' "--spec=$specFile" |
        Out-File -Encoding utf8 'build\scan.txt'
    if ($LASTEXITCODE -ne 0) { throw "scan failed (exit $LASTEXITCODE), see build\scan.txt" }

    # ---- 4) patch (first generation: spec has no origClassSha256, no --baseline) ----
    Write-Host "[fixture] generating build\patchdir ..."
    & $java -cp $patchClasses starsword.patch.PatchTool patch 'build\inputs.jar' 'build\patchdir' "--spec=$specFile" |
        Out-File -Encoding utf8 'build\patch.txt'
    if ($LASTEXITCODE -ne 0) { throw "patch failed (exit $LASTEXITCODE), see build\patch.txt" }

    # ---- 5) verify ----
    Write-Host "[fixture] verifying build\patchdir ..."
    & $java -cp $patchClasses starsword.patch.PatchTool verify 'build\inputs.jar' 'build\patchdir' "--spec=$specFile" |
        Out-File -Encoding utf8 'build\verify.txt'
    if ($LASTEXITCODE -ne 0) { throw "verify failed (exit $LASTEXITCODE), see build\verify.txt" }

    # ---- 6) behavior BEFORE (unpatched bytes) ----
    Write-Host "[fixture] running Runner with unpatched bytes ..."
    & $java -cp 'build\classes' starsword.selftest.Runner | Out-File -Encoding utf8 'build\before.txt'
    if ($LASTEXITCODE -ne 0) { throw "Runner (before) failed (exit $LASTEXITCODE)" }

    # ---- 7) behavior AFTER (patched bytes; on-disk simulation of the ClassFileLoadHook replacement) ----
    Write-Host "[fixture] running Runner with patched bytes ..."
    New-Item -ItemType Directory -Force -Path 'build\after-classes' | Out-Null
    Copy-Item -Recurse -Path 'build\classes\*' -Destination 'build\after-classes'
    Copy-Item -Force -Path 'build\patchdir\classes\starsword.selftest.Guard.class' `
        -Destination 'build\after-classes\starsword\selftest\Guard.class'
    & $java -cp 'build\after-classes' starsword.selftest.Runner | Out-File -Encoding utf8 'build\after.txt'
    if ($LASTEXITCODE -ne 0) { throw "Runner (after) failed (exit $LASTEXITCODE)" }

    # ---- 8) behavior assertions ----
    $beforeLine = (Get-Content -LiteralPath 'build\before.txt' -Raw).Trim()
    $afterLine = (Get-Content -LiteralPath 'build\after.txt' -Raw).Trim()
    $expectedBefore = 'GUARD allow=false limit=1 untouched=5'
    $expectedAfter = 'GUARD allow=true limit=42 untouched=5'
    if ($beforeLine -ne $expectedBefore) {
        throw "unexpected BEFORE behavior: '$beforeLine' (expected '$expectedBefore')"
    }
    if ($afterLine -ne $expectedAfter) {
        throw "unexpected AFTER behavior: '$afterLine' (expected '$expectedAfter')"
    }
    if ($beforeLine -eq $afterLine) { throw 'behavior did not flip after patching' }

    # ---- 9) patchDir contract self-check (manifest SHA-256 must match real bytes) ----
    $manifestPath = 'build\patchdir\manifest.tsv'
    if (-not (Test-Path $manifestPath)) { throw 'patchdir/manifest.tsv missing' }
    $manifestLines = @(Get-Content -LiteralPath $manifestPath | Where-Object { $_.Trim() -ne '' })
    if ($manifestLines.Count -ne 1) {
        throw "expected exactly 1 manifest line for the fixture, got $($manifestLines.Count)"
    }
    $cols = $manifestLines[0] -split "`t"
    if ($cols.Count -ne 4) { throw "manifest line must have 4 TAB columns, got $($cols.Count)" }
    $internalName = $cols[0]
    $origSha = $cols[1].ToLowerInvariant()
    $patchedSha = $cols[2].ToLowerInvariant()
    $methodCount = [int]$cols[3]
    if ($internalName -ne 'starsword.selftest.Guard') { throw "unexpected manifest class: $internalName" }
    if ($methodCount -ne 2) { throw "expected methodCount=2, got $methodCount" }
    $expectedOrigSha = Get-Sha256 $guardClass
    $patchedClassPath = Join-Path 'build\patchdir' ("classes\" + $internalName + '.class')
    $expectedPatchedSha = Get-Sha256 $patchedClassPath
    if ($origSha -ne $expectedOrigSha) {
        throw "manifest orig SHA-256 mismatch: manifest=$origSha actual=$expectedOrigSha"
    }
    if ($patchedSha -ne $expectedPatchedSha) {
        throw "manifest patched SHA-256 mismatch: manifest=$patchedSha actual=$expectedPatchedSha"
    }
    if (-not (Test-Path 'build\patchdir\fingerprints.json')) { throw 'patchdir/fingerprints.json missing' }

    # ---- 10) expected.txt ----
    $expectedText = @"
# Generic M2 behavior-flip fixture (synthetic, neutral, no real targets)
#
# inputs:
#   build/inputs.jar                     synthetic jar (starsword.selftest.Guard + Runner)
#   build/patchdir/                      offline patchDir generated by native/patch
#       manifest.tsv                     internalName<TAB>origClassSha256<TAB>patchedClassSha256<TAB>methodCount
#       classes/starsword.selftest.Guard.class
#       fingerprints.json
#   build/before.txt / build/after.txt   Runner output with unpatched / patched Guard bytes
#
# patch spec (targets.synthetic.tsv): Guard.allow()Z -> true, Guard.limit()I -> 42
# untouched: Guard.untouched(I)I must keep its bytecode and behaviour
#
# manifest.tsv:
$($manifestLines[0])
#
# expected runner output:
BEFORE: $expectedBefore
AFTER:  $expectedAfter
#
# native agent M2 usage:
#   install ClassFileLoadHook; load manifest.tsv (4 columns, no header);
#   when incoming class bytes SHA-256 == origClassSha256, replace the class bytes with
#   classes/<internalName>.class (and update new_class_data/new_class_data_len);
#   a JVM that then loads build/inputs.jar must print the AFTER line.
#   SHA-256 mismatch must be refused (no blind replacement by class name).
"@
    [System.IO.File]::WriteAllText((Join-Path (Get-Location) 'build\expected.txt'), $expectedText,
        (New-Object System.Text.UTF8Encoding($false)))

    # ---- 11) summary ----
    Write-Host ''
    Write-Host '=== generic patch fixture ready ==='
    Write-Host "inputs.jar       : $((Resolve-Path 'build\inputs.jar').Path)"
    Write-Host "  sha256         : $(Get-Sha256 'build\inputs.jar')"
    Write-Host "patchdir         : $((Resolve-Path 'build\patchdir').Path)"
    Write-Host "  manifest.tsv   : $((Resolve-Path $manifestPath).Path)"
    Write-Host "  $($manifestLines[0])"
    Write-Host "  patched class  : $((Resolve-Path $patchedClassPath).Path)"
    Write-Host "  patched sha256 : $patchedSha"
    Write-Host "before           : $beforeLine"
    Write-Host "after            : $afterLine"
    Write-Host "expected.txt     : $((Resolve-Path 'build\expected.txt').Path)"
    Write-Host 'FIXTURE OK'
} finally {
    Pop-Location
}
