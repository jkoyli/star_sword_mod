# ModLauncher classDump mixin-marker diff (generic, no target-mod names baked in).
#
# Purpose: compare the mixin injection markers present in a transformed class
# between two client sessions. Used by the JVMTI/native-channel work to tell
# "whose mixins were stripped" when an adversary mod is present:
#   A = baseline session (adversary off), B = experiment session (adversary on/patch).
#
# Inputs are ModLauncher classDump directories (one per client launch, under
# %TEMP%\classDump*), or direct .class files.
#
# Markers are ASCII runs matching [A-Za-z0-9_$./-]*(mixin|Mixin)[A-Za-z0-9_$./-]*.
# Mixin merges leave such strings in the constant pool (handler names, MixinMerged
# annotations, mixin class names), so set differences approximate "whose mixin
# handlers are present".
#
# Examples:
#   powershell -NoProfile -ExecutionPolicy Bypass -File tools\classdump-mixin-diff.ps1 `
#       -A C:\mcv\client\evidence\classdump-archive-20261209\classDump10400752478728769183 `
#       -B C:\mcv\client\evidence\classdump-archive-20261209\classDump10758584608669828137
#   ... -Class net.minecraft.world.entity.LivingEntity.class
#
# Exit codes: 0 = compared, 1 = input/usage error.
# ASCII-only on purpose (Windows PowerShell 5.1 needs BOM for non-ASCII .ps1).
param(
    [Parameter(Mandatory = $true)][string]$A,
    [Parameter(Mandatory = $true)][string]$B,
    [string]$Class = 'net.minecraft.world.entity.Entity.class',
    [string]$Out = ''
)
$ErrorActionPreference = 'Stop'

function Resolve-ClassFile([string]$root, [string]$rel) {
    if (-not (Test-Path -LiteralPath $root)) { throw "input not found: $root" }
    $item = Get-Item -LiteralPath $root
    if (-not $item.PSIsContainer) { return $item.FullName }
    $p = Join-Path $root $rel
    # ModLauncher classDump uses nested directories; some tooling flattens to <dot.name>.class
    if (Test-Path -LiteralPath $p) { return $p }
    $flat = Join-Path $root (($rel -replace '\.class$', '') + '.class')
    if (Test-Path -LiteralPath $flat) { return $flat }
    throw "class not found under ${root}: $rel"
}

function Get-MixinMarkers([string]$path) {
    $bytes = [System.IO.File]::ReadAllBytes($path)
    $text = [System.Text.Encoding]::ASCII.GetString($bytes)
    $set = @{}
    foreach ($m in [regex]::Matches($text, '[A-Za-z0-9_$./-]*(mixin|Mixin)[A-Za-z0-9_$./-]*')) {
        $v = $m.Value
        if ($v.Length -ge 8) { $set[$v] = $true }
    }
    return @($set.Keys | Sort-Object)
}

$fileA = Resolve-ClassFile $A $Class
$fileB = Resolve-ClassFile $B $Class
$markersA = Get-MixinMarkers $fileA
$markersB = Get-MixinMarkers $fileB

$onlyA = @($markersA | Where-Object { $markersB -notcontains $_ })
$onlyB = @($markersB | Where-Object { $markersA -notcontains $_ })

$lines = New-Object System.Collections.Generic.List[string]
$lines.Add('# classDump mixin marker diff')
$lines.Add('')
$lines.Add('- A: ' + $fileA + '  (' + (Get-Item -LiteralPath $fileA).Length + ' B)')
$lines.Add('- B: ' + $fileB + '  (' + (Get-Item -LiteralPath $fileB).Length + ' B)')
$lines.Add('- class: ' + $Class)
$lines.Add('- markers: A=' + $markersA.Count + '  B=' + $markersB.Count)
$lines.Add('')
$lines.Add('## only in A (lost in B)')
$lines.Add('')
foreach ($x in $onlyA) { $lines.Add('- ' + $x) }
$lines.Add('')
$lines.Add('## only in B (added in B)')
$lines.Add('')
foreach ($x in $onlyB) { $lines.Add('- ' + $x) }

$text = $lines -join "`r`n"
if ($Out) {
    [IO.File]::WriteAllText($Out, $text, (New-Object System.Text.UTF8Encoding($false)))
    Write-Output ('wrote ' + $Out)
} else {
    Write-Output $text
}
exit 0
