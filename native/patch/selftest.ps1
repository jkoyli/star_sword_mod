# Runs the end-to-end self test of the generic offline patch tool.
# The self test is completely synthetic: it compiles starsword.selftest.* with the local JDK at run
# time and needs no third-party jar and no real targets.
#
# Success => prints "PATCH SELFTEST OK" and exits 0.
$ErrorActionPreference = 'Stop'

$jdk = $null
if (Test-Path 'C:\Program Files\Microsoft\jdk-17.0.11.9-hotspot\bin\java.exe') {
    $jdk = 'C:\Program Files\Microsoft\jdk-17.0.11.9-hotspot'
} elseif ($env:JAVA_HOME -and (Test-Path (Join-Path $env:JAVA_HOME 'bin\java.exe'))) {
    $jdk = $env:JAVA_HOME
} else {
    throw "JDK 17 not found. Set JAVA_HOME or install the pinned JDK at C:\Program Files\Microsoft\jdk-17.0.11.9-hotspot"
}
$java = Join-Path $jdk 'bin\java.exe'

Push-Location $PSScriptRoot
try {
    if (-not (Test-Path 'build\classes\starsword\patch\SelfTest.class')) {
        & (Join-Path $PSScriptRoot 'build.ps1')
    }
    New-Item -ItemType Directory -Force -Path 'build\reports' | Out-Null
    & $java -cp 'build\classes' starsword.patch.SelfTest @args
    exit $LASTEXITCODE
} finally {
    Pop-Location
}
