# run-watchdog.ps1 - transparent PowerShell wrapper around StarSwordWatchdog.ps1.
# Kept ASCII-only for Windows PowerShell 5.1.

[CmdletBinding()]
param(
    [string]$GameDir = '',
    [int]$ParentPid = 0,
    [int]$IntervalMs = 3000,
    [int]$StaleMs = 8000,
    [switch]$SelfTest,
    [switch]$Restart,
    [string]$RestartCommand = '',
    [switch]$Once,
    [switch]$NoNotify,
    [string]$LogDir = ''
)

$watchdog = Join-Path $PSScriptRoot 'StarSwordWatchdog.ps1'

# Pass parameters explicitly. Array splatting of a lone switch token
# ("-SelfTest") is treated as a positional value by Windows PowerShell 5.1.
& $watchdog `
    -GameDir $GameDir `
    -ParentPid $ParentPid `
    -IntervalMs $IntervalMs `
    -StaleMs $StaleMs `
    -SelfTest:$SelfTest `
    -Restart:$Restart `
    -RestartCommand $RestartCommand `
    -Once:$Once `
    -NoNotify:$NoNotify `
    -LogDir $LogDir

# Propagate the child's exit code (exit in a called script does not end the caller).
exit $LASTEXITCODE
