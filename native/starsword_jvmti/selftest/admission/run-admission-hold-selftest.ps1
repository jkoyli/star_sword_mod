# 3-4 AdmissionHold -> native CFLH selftest (pure JVM fixture, no game).
[CmdletBinding()]
param(
    [string]$Dll = '',
    [string]$JdkHome = 'C:\Program Files\Microsoft\jdk-17.0.11.9-hotspot'
)
$ErrorActionPreference = 'Stop'
$script:Checks = 0
$script:Failures = New-Object System.Collections.ArrayList
function Check([bool]$cond, [string]$name) {
    $script:Checks++
    if ($cond) { Write-Host ("[ ok ] " + $name) }
    else { [void]$script:Failures.Add($name); Write-Host ("[FAIL] " + $name) -ForegroundColor Red }
}
$selfDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$root = (Resolve-Path (Join-Path $selfDir '..\..\..\..')).Path
if (-not $Dll) { $Dll = Join-Path $root 'native\starsword_jvmti\build-batch3\starsword_jvmti.dll' }
if (-not (Test-Path -LiteralPath $Dll)) { throw "DLL not found: $Dll" }
$work = Join-Path $root 'build\admission-hold-selftest'
Remove-Item -LiteralPath $work -Recurse -Force -ErrorAction SilentlyContinue
New-Item -ItemType Directory -Force -Path (Join-Path $work 'classes') | Out-Null
$javac = Join-Path $JdkHome 'bin\javac.exe'
$java = Join-Path $JdkHome 'bin\java.exe'
& $javac -encoding UTF-8 -d (Join-Path $work 'classes') (Join-Path $selfDir 'AdmissionMain.java') (Join-Path $selfDir 'LateTarget.java')
Check ($LASTEXITCODE -eq 0) 'fixture compiled'

function Run-Case([string]$mode, [string]$expectInit, [string]$expectKeep) {
    $dir = Join-Path $work $mode
    $hollow = Join-Path $dir 'hollow'
    New-Item -ItemType Directory -Force -Path $hollow | Out-Null
    $log = Join-Path $dir 'native.log'
    $opts = "log=$($log -replace '\\','/'),loglevel=info,selftest=0,deathtrap=0,hollowdir=$($hollow -replace '\\','/')"
    $argMode = if ($mode -eq 'keep') { 'keep' } else { 'clear' }
    $out = & $java "-agentpath:$Dll=$opts" -cp (Join-Path $work 'classes') AdmissionMain $hollow (Join-Path $work 'classes') $argMode 2>&1 | Out-String
    $text = if (Test-Path -LiteralPath $log) { Get-Content -LiteralPath $log -Raw } else { '' }
    Write-Host ("--- case {0} ---" -f $mode)
    Write-Host $out.Trim()
    Check ($out -match 'DONE') "case ${mode}: fixture completed"
    Check ($out -match ("INIT_RAN=" + $expectInit)) "case ${mode}: <clinit> initRan=$expectInit"
    Check ($out -match 'VALUE=0') "case ${mode}: hollowed value() returns 0"
    Check ($text -match 'event=admission\.hold\.load') "case ${mode}: native admission.hold.load"
    Check ($text -match ('keepclinit=' + $expectKeep)) "case ${mode}: native keepclinit=$expectKeep"
    Check ($text -match 'event=admission\.nativehold' -and $text -match 'event=admission\.loadhollow') "case ${mode}: native CFLH hold hit logged"
}

Run-Case 'clear' '0' '0'
Run-Case 'keep' '1' '1'

if ($script:Failures.Count -eq 0) {
    Write-Host ("ADMISSION HOLD SELFTEST OK ({0} checks)" -f $script:Checks) -ForegroundColor Green
    exit 0
}
Write-Host ("ADMISSION HOLD SELFTEST FAILED ({0}/{1})" -f $script:Failures.Count, $script:Checks) -ForegroundColor Red
foreach ($f in $script:Failures) { Write-Host ("  - " + $f) -ForegroundColor Red }
exit 1
