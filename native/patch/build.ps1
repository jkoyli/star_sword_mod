# Builds native/patch (pure JDK 17, no third-party dependencies).
# Usage (from anywhere):  powershell -ExecutionPolicy Bypass -File native/patch/build.ps1
$ErrorActionPreference = 'Stop'

# Prefer the pinned JDK 17 (the tool is compiled with --release 17 so it also runs on JAVA_HOME JDK 17).
$jdk = $null
if (Test-Path 'C:\Program Files\Microsoft\jdk-17.0.11.9-hotspot\bin\javac.exe') {
    $jdk = 'C:\Program Files\Microsoft\jdk-17.0.11.9-hotspot'
} elseif ($env:JAVA_HOME -and (Test-Path (Join-Path $env:JAVA_HOME 'bin\javac.exe'))) {
    $jdk = $env:JAVA_HOME
} else {
    throw "JDK 17 not found. Set JAVA_HOME or install the pinned JDK at C:\Program Files\Microsoft\jdk-17.0.11.9-hotspot"
}
$javac = Join-Path $jdk 'bin\javac.exe'

Push-Location $PSScriptRoot
try {
    New-Item -ItemType Directory -Force -Path 'build\classes' | Out-Null
    & $javac --release 17 -encoding UTF-8 -d 'build\classes' (Get-ChildItem -Path 'src\starsword\patch' -Filter '*.java' | ForEach-Object { $_.FullName })
    if ($LASTEXITCODE -ne 0) { throw "javac failed with exit code $LASTEXITCODE" }
    Write-Host "built native/patch/build/classes with $javac (--release 17)"
} finally {
    Pop-Location
}
