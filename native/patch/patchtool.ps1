# Wrapper for the generic offline patch tool. Run from anywhere; the tool runs with CWD = native/patch
# so relative paths in --spec/--baseline resolve against this directory.
#
# The tool has NO built-in targets: the caller supplies --spec=<file> every time.
#
# Examples:
#   powershell -File native/patch/patchtool.ps1 scan  <jar> --spec=<spec.tsv>
#   powershell -File native/patch/patchtool.ps1 patch <jar> build\out\my-patchdir --spec=<spec.tsv> [--baseline=<baseline.tsv>]
#   powershell -File native/patch/patchtool.ps1 verify <jar> build\out\my-patchdir --spec=<spec.tsv>
#   # runtime bytes: a directory of loose *.class files (recursive, file names ignored)
#   powershell -File native/patch/patchtool.ps1 baseline --classes=<dumpDir> --spec=<spec.tsv> --out=<baseline.tsv>
#   powershell -File native/patch/patchtool.ps1 patch    --classes=<dumpDir> build\out\my-patchdir --spec=<spec.tsv> --baseline=<baseline.tsv>
#   powershell -File native/patch/patchtool.ps1 verify   --classes=<dumpDir> build\out\my-patchdir --spec=<spec.tsv>
#   # compare two byte sets of the same class(es); exit 1 when they differ
#   powershell -File native/patch/patchtool.ps1 diff <a.class|dirA> <b.class|dirB>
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
    if (-not (Test-Path 'build\classes\starsword\patch\PatchTool.class')) {
        & (Join-Path $PSScriptRoot 'build.ps1')
    }
    & $java -cp 'build\classes' starsword.patch.PatchTool @args
    exit $LASTEXITCODE
} finally {
    Pop-Location
}
