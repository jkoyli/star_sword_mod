#Requires -Version 5.1
<#
.SYNOPSIS
  重建 docs/code-index.md（逐文件用途索引）。
.DESCRIPTION
  扫描各源码根目录下的源码文件，读取每个文件头部的 Javadoc / 块注释 / 行注释首行作为“用途”，
  生成按源码根分组的 Markdown 表格。仅用于定位入口，完整语义以源码为准。
  不修改任何源码；新增/移动/删除源码后重新运行即可。
  用法（仓库根目录）：
    powershell -NoProfile -ExecutionPolicy Bypass -File tools\code-index.ps1
    pwsh -NoProfile -File tools\code-index.ps1
#>
[CmdletBinding()]
param(
  [string]$RepoRoot,
  [string]$OutFile
)
Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

if (-not $RepoRoot) {
  $scriptDir = if ($PSScriptRoot) { $PSScriptRoot } else { Split-Path -Parent $MyInvocation.MyCommand.Path }
  $RepoRoot = Split-Path -Parent $scriptDir
}
if (-not $OutFile) { $OutFile = Join-Path $RepoRoot 'docs\code-index.md' }
$utf8NoBom = New-Object System.Text.UTF8Encoding($false)

$sections = @(
  @{ Root = 'src/main/java';          Label = '主模组 `src/main/java`';                      Ext = @('*.java') },
  @{ Root = 'src/test/java';          Label = '测试 `src/test/java`';                        Ext = @('*.java') },
  @{ Root = 'agent/src';              Label = '嵌入 agent 子项目 `agent/src`';              Ext = @('*.java') },
  @{ Root = 'mechanic-editor/src';    Label = 'Swing 编辑器 `mechanic-editor/src`';         Ext = @('*.java') },
  @{ Root = 'attacker/src';           Label = '敌意 agent 夹具 `attacker/src`';             Ext = @('*.java') },
  @{ Root = 'tools/jvmti-attach/src'; Label = 'attach 工具 `tools/jvmti-attach/src`';        Ext = @('*.java') },
  @{ Root = 'native';                 Label = 'native 源码（不含第三方 `native/minhook`）';  Ext = @('*.c','*.h','*.cpp','*.hpp','*.java') }
)

function ConvertTo-CleanText {
  param([string]$Text)
  if ($null -eq $Text) { return '' }
  $t = $Text
  $t = [regex]::Replace($t, '<br\s*/?>', ' ')
  $t = [regex]::Replace($t, '<[^>]+>', '')
  $t = [regex]::Replace($t, '\{@(?:linkplain|link|code|literal|value|inheritDoc)\s+([^}]*)\}', '$1')
  $t = [regex]::Replace($t, '\{@[^}]*\}', '')
  $t = [System.Net.WebUtility]::HtmlDecode($t)
  $t = [regex]::Replace($t, '\s+', ' ')
  return $t.Trim()
}

function Get-FirstPurpose {
  param([string]$Path)
  $text = [System.IO.File]::ReadAllText($Path, [System.Text.Encoding]::UTF8)
  if ($text.Length -gt 12000) { $text = $text.Substring(0, 12000) }
  $found = $null

  # 1) 块注释（/** ... */ 或 /* ... */）：拼出第一段说明（到空行/结构标签/句末）
  foreach ($m in [regex]::Matches($text, '/\*(?<body>.*?)\*/', [System.Text.RegularExpressions.RegexOptions]::Singleline)) {
    $body = $m.Groups['body'].Value
    $acc = New-Object System.Collections.Generic.List[string]
    $started = $false
    foreach ($line in ($body -split "`r?`n")) {
      $l = $line.Trim()
      if ($l.StartsWith('*')) { $l = $l.Substring(1).Trim() }
      if ($l -eq '') { if ($started) { break } else { continue } }
      if ($l -match '^@(?:param|return|throws|author|since|see|deprecated|version)\b') { if ($started) { break } else { continue } }
      if ($l -match '^<(?:/?ul|/?ol|/?table|/?h[1-6]|/?pre|/?blockquote)\b') { if ($started) { break } else { continue } }
      $clean = ConvertTo-CleanText $l
      if ($clean.Length -lt 2) { continue }
      if (-not $started -and ($clean -match '^(Copyright|All rights reserved|SPDX-|Licensed under|Redistribution|This file is part of|Permission is hereby)')) { continue }
      $acc.Add($clean)
      $started = $true
      $joined = ($acc -join ' ')
      if ($joined -match '[。！？.!?；;：:]$' -or $joined.Length -ge 170) { break }
    }
    if ($acc.Count -gt 0) { $found = ($acc -join ' '); break }
  }

  # 2) 文件开头的连续 // 注释
  if ($null -eq $found) {
    $acc = @()
    foreach ($line in ($text -split "`r?`n")) {
      $t = $line.Trim()
      if ($t -eq '') { if ($acc.Count -gt 0) { break } else { continue } }
      if ($t.StartsWith('//')) {
        $clean = ConvertTo-CleanText ($t.Substring(2))
        if ($clean -match '^(Copyright|All rights reserved|SPDX-|Licensed under|Redistribution)') { continue }
        if ($clean.Length -ge 4) { $acc += $clean }
      } else { break }
    }
    if ($acc.Count -gt 0) { $found = ($acc -join ' ') }
  }

  if ($null -eq $found) { return '（无头部注释）' }
  if ($found.Length -gt 180) { $found = $found.Substring(0, 177) + '...' }
  return $found
}

$generated = (Get-Date).ToString('yyyy-MM-dd')
$parts = New-Object System.Collections.Generic.List[string]
$total = 0
$missing = 0

foreach ($sec in $sections) {
  $rootFull = Join-Path $RepoRoot $sec.Root
  if (-not (Test-Path -LiteralPath $rootFull)) { continue }
  $files = Get-ChildItem -Path $rootFull -Recurse -File -Include $sec.Ext -ErrorAction SilentlyContinue | Where-Object {
    ($_.FullName -notmatch '\\build\\|\\build-[^\\]*\\') -and
    ($sec.Root -ne 'native' -or $_.FullName -notmatch '\\minhook\\')
  } | Sort-Object FullName
  if (-not $files -or $files.Count -eq 0) { continue }

  $rows = New-Object System.Collections.Generic.List[string]
  foreach ($f in $files) {
    $rel = $f.FullName.Substring($rootFull.Length + 1).Replace('\', '/')
    $purpose = Get-FirstPurpose $f.FullName
    if ($purpose -eq '（无头部注释）') { $missing++ }
    $purpose = $purpose.Replace('|', '\|')
    $rows.Add("| ``$rel`` | $purpose |")
    $total++
  }
  $parts.Add("## $($sec.Label)（$($rows.Count) 个文件）`n`n| 文件（相对本节根目录） | 用途（文件头部注释首行） |`n| --- | --- |`n" + ($rows -join "`n") + "`n")
}

$header = @"
# 代码索引（逐文件用途）

> 自动生成，**请勿手改**；由 ``tools/code-index.ps1`` 扫描各源码根目录下的文件头部注释生成。
> 仅用于**定位入口**：先用关键词 grep 本文件，再按相对路径只读命中的源码片段；完整语义以源码为准。不要为了“了解全貌”整读本文件或整个 ``src/``。
> 重新生成（仓库根目录）：``powershell -NoProfile -ExecutionPolicy Bypass -File tools\code-index.ps1``（PowerShell 7 可用 ``pwsh -NoProfile -File tools\code-index.ps1``）。
> 范围：``src/main/java``、``src/test/java``、``agent/src``、``mechanic-editor/src``、``attacker/src``、``tools/jvmti-attach/src`` 的 Java 文件，以及 ``native/`` 的 C/C++/Java 文件；排除第三方 ``native/minhook/``、构建产物与生成代码。
> 共 $total 个文件（无头部注释 $missing 个）；生成日期：$generated。

"@

$content = $header + "`n" + ($parts -join "`n")
$outDir = Split-Path -Parent $OutFile
if (-not (Test-Path -LiteralPath $outDir)) { New-Item -ItemType Directory -Path $outDir -Force | Out-Null }
[System.IO.File]::WriteAllText($OutFile, $content, $utf8NoBom)

Write-Output "Wrote $OutFile | files=$total | no-comment=$missing | sections=$($parts.Count)"
