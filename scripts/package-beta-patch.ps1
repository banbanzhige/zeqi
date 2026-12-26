<#
.SYNOPSIS
    一键生成择栖 ZeQi Windows 内测双文件增量补丁包（ZeQi-BetaPatch-vX.Y.Z-beta.N.zip）并执行安装/回退字节级自测。
.DESCRIPTION
    从已完成打包的 ZeQi-Portable-Full 目录提取 app\zeqi.jar 与 ZeQi.exe，生成包含：
      - payload/zeqi.jar 与 payload/ZeQi.exe
      - ZeQiPatch.ps1（SHA-256 校验、成对备份、原子替换、异常回滚与防重解析点）
      - 一键安装内测补丁.bat / 回退到原版本.bat / 内测补丁使用说明.txt
      - <beta.N> 内测重点与复测清单.txt
    并同步输出 SHA256SUMS-BetaPatch-v<版本>.txt，自动使用本机上一版本便携包在临时目录演练 Install -> Restore 字节级验收。
.EXAMPLE
    $env:ZEQI_DIST_ROOT='E:\dist\ZeQi\v1.2.9-beta.1'
    .\scripts\package-beta-patch.ps1
.EXAMPLE
    .\scripts\package-beta-patch.ps1 -DistRoot 'E:\dist\ZeQi\v1.2.9-beta.1' -ChecklistPath 'E:\dist\ZeQi\v1.2.9-beta.1\beta.1 内测重点与复测清单.txt'
#>
[CmdletBinding()]
param(
    [string]$Version = '',
    [string]$DistRoot = '',
    [string]$ChecklistPath = '',
    [string]$MinFromVersion = '1.2.0',
    [string]$SelfTestBaseDir = '',
    [switch]$SkipSelfTest
)

$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
$OutputEncoding = [System.Text.Encoding]::UTF8

Add-Type -AssemblyName System.IO.Compression
Add-Type -AssemblyName System.IO.Compression.FileSystem

$RepoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
. (Join-Path $PSScriptRoot 'ReleasePathSafety.ps1')

function Resolve-AppVersion([string]$Override) {
    if ($Override -and $Override.Trim()) {
        return ($Override.Trim() -replace '^[vV]', '')
    }
    $gradle = Get-Content -LiteralPath (Join-Path $RepoRoot 'build.gradle.kts') -Raw -Encoding UTF8
    if ($gradle -match '(?m)^\s*version\s*=\s*"([^"]+)"') {
        return $Matches[1].Trim()
    }
    throw '无法从 build.gradle.kts 解析版本号，请通过 -Version 显式指定'
}

function Get-JarBuildVersion([string]$JarPath) {
    $archive = [IO.Compression.ZipFile]::OpenRead($JarPath)
    try {
        if (-not $archive.GetEntry('BOOT-INF/classes/com/zeqi/ZeQiApplication.class')) {
            throw "非择栖后端包：$JarPath"
        }
        $entry = $archive.GetEntry('META-INF/build-info.properties')
        if (-not $entry) { $entry = $archive.GetEntry('BOOT-INF/classes/META-INF/build-info.properties') }
        if (-not $entry) { throw "后端 JAR 缺少 build-info.properties：$JarPath" }
        $reader = [IO.StreamReader]::new($entry.Open(), [Text.Encoding]::UTF8)
        try {
            if ($reader.ReadToEnd() -match '(?m)^build\.version=([^\s]+)') {
                return $Matches[1].Trim()
            }
            throw "无法读取后端 JAR 版本号：$JarPath"
        } finally {
            $reader.Dispose()
        }
    } finally {
        $archive.Dispose()
    }
}

function Parse-BaseSemver([string]$Ver) {
    if ($Ver -match '^(\d+)\.(\d+)\.(\d+)(?:-([0-9A-Za-z.-]+))?$') {
        return [pscustomobject]@{
            Major      = [int]$Matches[1]
            Minor      = [int]$Matches[2]
            Patch      = [int]$Matches[3]
            PreRelease = $Matches[4]
        }
    }
    return $null
}

function Resolve-SelfTestBase([string]$Requested, [string]$CurrentDistDir, [string]$TargetVersion) {
    if ($Requested -and $Requested.Trim()) {
        $abs = [IO.Path]::GetFullPath($Requested.Trim())
        Assert-NoReparsePoint $abs
        if (-not (Test-Path -LiteralPath (Join-Path $abs 'ZeQi.exe') -PathType Leaf) -or
            -not (Test-Path -LiteralPath (Join-Path $abs 'app\zeqi.jar') -PathType Leaf)) {
            throw "指定的自测基线目录缺少 ZeQi.exe 或 app\zeqi.jar：$abs"
        }
        return $abs
    }

    $parentDist = Split-Path -Parent $CurrentDistDir
    if (-not $parentDist -or -not (Test-Path -LiteralPath $parentDist -PathType Container)) {
        return $null
    }

    $candidates = New-Object System.Collections.Generic.List[object]
    foreach ($dir in (Get-ChildItem -LiteralPath $parentDist -Directory -ErrorAction SilentlyContinue)) {
        if ($dir.FullName -ieq $CurrentDistDir) { continue }
        if ($dir.Name -notmatch '^v(\d+\.\d+\.\d+(?:-[0-9A-Za-z.-]+)?)$') { continue }
        $verStr = $Matches[1]
        if ($verStr -ceq $TargetVersion) { continue }
        $parsed = Parse-BaseSemver $verStr
        if (-not $parsed) { continue }
        if ($parsed.Major -lt 1 -or ($parsed.Major -eq 1 -and $parsed.Minor -lt 2)) { continue }
        $portable = Join-Path $dir.FullName 'ZeQi-Portable-Full'
        if ((Test-Path -LiteralPath (Join-Path $portable 'ZeQi.exe') -PathType Leaf) -and
            (Test-Path -LiteralPath (Join-Path $portable 'app\zeqi.jar') -PathType Leaf)) {
            $isStable = [string]::IsNullOrEmpty($parsed.PreRelease)
            $candidates.Add([pscustomobject]@{
                PortableDir = $portable
                Version     = $verStr
                IsStable    = $isStable
                SortKey     = ('{0:D4}.{1:D4}.{2:D4}.{3}.{4}' -f $parsed.Major, $parsed.Minor, $parsed.Patch, $(if ($isStable) { 1 } else { 0 }), $verStr)
            })
        }
    }

    if ($candidates.Count -eq 0) { return $null }
    $best = $candidates | Sort-Object -Property IsStable, SortKey -Descending | Select-Object -First 1
    return $best.PortableDir
}

$AppVersion = Resolve-AppVersion -Override $Version
if ($AppVersion -cnotmatch '^\d+\.\d+\.\d+-([0-9A-Za-z.-]+)$') {
    throw "package-beta-patch.ps1 仅用于预发布内测版本（如 1.2.9-beta.1），当前版本：$AppVersion"
}
$PreLabel = $Matches[1]
$TagName = "v$AppVersion"

$MinParsed = Parse-BaseSemver $MinFromVersion
if (-not $MinParsed) {
    throw "无效的 MinFromVersion：$MinFromVersion"
}

$ResolvedDistRoot = if ($DistRoot -and $DistRoot.Trim()) {
    Resolve-ZeQiDistRoot $DistRoot
} elseif ($env:ZEQI_DIST_ROOT) {
    Resolve-ZeQiDistRoot $env:ZEQI_DIST_ROOT
} else {
    Resolve-ZeQiDistRoot (Join-Path (Resolve-ZeQiDistRoot '') $TagName)
}

$PortableDir = Join-Path $ResolvedDistRoot 'ZeQi-Portable-Full'
$SrcJar = Join-Path $PortableDir 'app\zeqi.jar'
$SrcExe = Join-Path $PortableDir 'ZeQi.exe'

if (-not (Test-Path -LiteralPath $SrcJar -PathType Leaf)) {
    throw "未找到便携包后端 JAR：$SrcJar（请先运行 package-desktop.ps1 -IncludeChrome）"
}
if (-not (Test-Path -LiteralPath $SrcExe -PathType Leaf)) {
    throw "未找到便携包桌面壳：$SrcExe（请先运行 package-desktop.ps1 -IncludeChrome）"
}
Assert-NoReparsePoint $SrcJar
Assert-NoReparsePoint $SrcExe

$ActualJarVer = Get-JarBuildVersion $SrcJar
if ($ActualJarVer -cne $AppVersion) {
    throw "便携包 app\zeqi.jar 版本 ($ActualJarVer) 与目标版本 ($AppVersion) 不一致"
}
$ExeInfo = [Diagnostics.FileVersionInfo]::GetVersionInfo($SrcExe)
if ($ExeInfo.ProductName -ine 'ZeQi' -or $ExeInfo.ProductVersion -cne $AppVersion) {
    throw "便携包 ZeQi.exe 信息异常（ProductName=$($ExeInfo.ProductName), ProductVersion=$($ExeInfo.ProductVersion)，期望 ZeQi / $AppVersion）"
}

$ChecklistFileName = "$PreLabel 内测重点与复测清单.txt"
$DistChecklistPath = Join-Path $ResolvedDistRoot $ChecklistFileName
$SourceChecklistPath = if ($ChecklistPath -and $ChecklistPath.Trim()) {
    [IO.Path]::GetFullPath($ChecklistPath.Trim())
} else {
    $DistChecklistPath
}
if (-not (Test-Path -LiteralPath $SourceChecklistPath -PathType Leaf)) {
    throw "未找到本轮复测清单：$SourceChecklistPath（请先在该路径编写本轮内测重点与复测清单，或通过 -ChecklistPath 指定）"
}
$ChecklistContent = Get-Content -LiteralPath $SourceChecklistPath -Raw -Encoding UTF8
if ([string]::IsNullOrWhiteSpace($ChecklistContent)) {
    throw "复测清单内容为空：$SourceChecklistPath"
}

$PatchJarHash = (Get-FileHash -LiteralPath $SrcJar -Algorithm SHA256).Hash
$PatchExeHash = (Get-FileHash -LiteralPath $SrcExe -Algorithm SHA256).Hash

Write-Host '============================================================' -ForegroundColor Cyan
Write-Host "  择栖 ZeQi $TagName Windows 增量补丁打包 (ZeQi-BetaPatch)" -ForegroundColor Cyan
Write-Host "  产物目录: $ResolvedDistRoot" -ForegroundColor Cyan
Write-Host "  复测清单: $ChecklistFileName" -ForegroundColor Cyan
Write-Host '============================================================' -ForegroundColor Cyan
Write-Host "  app\zeqi.jar SHA-256 : $PatchJarHash"
Write-Host "  ZeQi.exe     SHA-256 : $PatchExeHash"

$Utf8Bom = New-Object System.Text.UTF8Encoding($true)
$Utf8NoBom = New-Object System.Text.UTF8Encoding($false)
$Ascii = [System.Text.Encoding]::ASCII

$InstallBat = @"
@echo off
setlocal DisableDelayedExpansion
"%SystemRoot%\System32\WindowsPowerShell\v1.0\powershell.exe" -NoLogo -NoProfile -File "%~dp0ZeQiPatch.ps1" -Mode Install
set "PatchExit=%ERRORLEVEL%"
if not "%PatchExit%"=="0" echo Please see the TXT guide for manual installation or rollback.
pause
exit /b %PatchExit%
"@ -replace "`r?`n", "`r`n"

$RestoreBat = @"
@echo off
setlocal DisableDelayedExpansion
"%SystemRoot%\System32\WindowsPowerShell\v1.0\powershell.exe" -NoLogo -NoProfile -File "%~dp0ZeQiPatch.ps1" -Mode Restore
set "PatchExit=%ERRORLEVEL%"
if not "%PatchExit%"=="0" echo Please see the TXT guide for manual installation or rollback.
pause
exit /b %PatchExit%
"@ -replace "`r?`n", "`r`n"

$UsageTxt = @"
择栖 v$AppVersion 内测补丁

适用于 Windows 便携版 v$MinFromVersion 及以上版本（含各 beta 版本）。
保留原择栖文件夹、内置浏览器（runtime）与 data 数据目录，仅同步替换 app\zeqi.jar 与 ZeQi.exe 两个文件。

安装前
1. 在右下角系统托盘右键点击「退出择栖」，确认程序完全退出。
2. 将本补丁完整解压到一个单独的新文件夹（请勿直接解压覆盖到原择栖目录）。
3. 如果系统提示“禁止运行脚本”，请按下面的方法一直接复制两个文件，无需修改系统安全策略。

方法一　手动安装（最稳妥）
1. 打开原来的择栖文件夹（能看到 ZeQi.exe），新建一个空文件夹「安装 $AppVersion 前备份」。
2. 将原目录里的 ZeQi.exe 与 app\zeqi.jar 两个文件复制到备份文件夹，确认大小一致并保留备份。
3. 打开本补丁里的 payload 文件夹，分别复制替换：
   - 把 payload\ZeQi.exe 复制到原择栖根目录并替换 ZeQi.exe；
   - 把 payload\zeqi.jar 复制到原择栖的 app 文件夹并替换 zeqi.jar。
4. 双击原目录的 ZeQi.exe，进入「设置 → 关于与更新」确认版本显示为 v$AppVersion 。
手动回退时，完全退出择栖后，把备份文件夹里的原 ZeQi.exe 与 zeqi.jar 分别复制回原位置替换即可。

方法二　使用自动备份与安装脚本
双击「一键安装内测补丁.bat」，把原来的择栖文件夹拖进黑框窗口，按回车即可。
程序会自动校验并成对备份原 ZeQi.exe 与 app\zeqi.jar，再做 SHA-256 原子替换，不改动 data 与 runtime 文件夹。
如需回退：完全退出择栖后，双击「回退到原版本.bat」拖入同一个原择栖文件夹按回车即可一键同步还原。

本测试版诊断说明
- v$AppVersion 为内测 Beta 构建，默认自动开启「详细」本机诊断模式（仅留本机，按白名单脱敏记录，绝不自动上传）。
- 后续升级到正式版时，诊断模式会自动恢复默认的「基础」模式。
- 测完后请进入「设置 → 关于与更新」导出脱敏诊断包发回，切勿发送简历、聊天记录、账号密码或 data 文件夹。
"@

$TargetBaseVer = ($AppVersion -split '-', 2)[0]
$TargetParsed = Parse-BaseSemver $TargetBaseVer

$PatchPs1 = @"
param([ValidateSet('Install','Restore')][string]`$Mode = 'Install', [string]`$TargetDir)
`$ErrorActionPreference = 'Stop'
`$patchJarHash = '$PatchJarHash'
`$patchExeHash = '$PatchExeHash'
`$version = '$AppVersion'
`$minMajor = $($MinParsed.Major)
`$minMinor = $($MinParsed.Minor)
`$minPatch = $($MinParsed.Patch)
`$maxMajor = $($TargetParsed.Major)
`$maxMinor = $($TargetParsed.Minor)
`$maxPatch = $($TargetParsed.Patch)
`$minFromLabel = '$MinFromVersion'

function Test-ZeqiPatchPath([string]`$Path) {
    if (-not [IO.Path]::IsPathRooted(`$Path) -or `$Path -notmatch '^[A-Za-z]:\\' -or `$Path.Substring(2).Contains(':')) {
        throw '请选择本机磁盘中的择栖文件夹。'
    }
    `$absolute = [IO.Path]::GetFullPath(`$Path)
    for (`$p=`$absolute; `$p; `$p=[IO.Path]::GetDirectoryName(`$p)) {
        if ([IO.File]::GetAttributes(`$p) -band [IO.FileAttributes]::ReparsePoint) {
            throw '该路径包含链接或重解析点，请改用原始文件夹。'
        }
    }
    if ((Resolve-Path -LiteralPath `$absolute).ProviderPath -ine `$absolute) { throw '无法核实文件位置。' }
    return `$absolute
}

function Get-ZeqiPatchHash([string]`$Path) {
    (Get-FileHash -LiteralPath (Test-ZeqiPatchPath `$Path) -Algorithm SHA256).Hash
}

function Get-ZeqiPatchVersion([string]`$Path) {
    `$archive = [IO.Compression.ZipFile]::OpenRead((Test-ZeqiPatchPath `$Path))
    try {
        if (-not `$archive.GetEntry('BOOT-INF/classes/com/zeqi/ZeQiApplication.class')) { throw '没有找到择栖程序。' }
        `$entry = `$archive.GetEntry('META-INF/build-info.properties')
        if (-not `$entry) { `$entry = `$archive.GetEntry('BOOT-INF/classes/META-INF/build-info.properties') }
        if (-not `$entry) { throw '无法读取程序版本。' }
        `$stream = [IO.StreamReader]::new(`$entry.Open())
        try {
            if (`$stream.ReadToEnd() -match '(?m)^build\.version=([^\s]+)') { return `$Matches[1] }
            throw '无法读取程序版本。'
        } finally { `$stream.Dispose() }
    } finally { `$archive.Dispose() }
}

function Test-ZeqiSourceVersionEligible([string]`$Ver) {
    if (`$Ver -ceq `$version) { return `$false }
    if (`$Ver -notmatch '^(\d+)\.(\d+)\.(\d+)(?:-[0-9A-Za-z.-]+)?$') { return `$false }
    `$maj = [int]`$Matches[1]; `$min = [int]`$Matches[2]; `$pat = [int]`$Matches[3]
    `$geMin = (`$maj -gt `$minMajor) -or
             (`$maj -eq `$minMajor -and `$min -gt `$minMinor) -or
             (`$maj -eq `$minMajor -and `$min -eq `$minMinor -and `$pat -ge `$minPatch)
    `$leMax = (`$maj -lt `$maxMajor) -or
             (`$maj -eq `$maxMajor -and `$min -lt `$maxMinor) -or
             (`$maj -eq `$maxMajor -and `$min -eq `$maxMinor -and `$pat -le `$maxPatch)
    if (-not (`$geMin -and `$leMax)) { return `$false }
    # 不允许用同一主版本的 beta 降级覆盖已发布的正式版（例如 v1.2.9 正式版不再打 v1.2.9-beta.1）
    if (`$maj -eq `$maxMajor -and `$min -eq `$maxMinor -and `$pat -eq `$maxPatch -and `$Ver -notmatch '-') {
        return `$false
    }
    return `$true
}

function Assert-ZeqiExeValid([string]`$Path, [string]`$ExpectedVersion) {
    `$checked = Test-ZeqiPatchPath `$Path
    `$vi = [Diagnostics.FileVersionInfo]::GetVersionInfo(`$checked)
    if (`$vi.ProductName -ine 'ZeQi') { throw 'ZeQi.exe 校验失败，非择栖桌面程序。' }
    if (`$ExpectedVersion -and `$vi.ProductVersion -cne `$ExpectedVersion) {
        throw "ZeQi.exe 版本校验失败（检测到 `$(`$vi.ProductVersion)，应为 `$ExpectedVersion）。"
    }
}

function Test-TargetProcessesRunning([string]`$TargetRoot) {
    if (Get-Process -Name 'ZeQi' -ErrorAction SilentlyContinue) {
        throw '择栖仍在运行，请从系统托盘完全退出后再试。'
    }
    `$jrePrefix = (Join-Path `$TargetRoot 'runtime\jre\').ToLowerInvariant()
    `$runningJava = @(Get-CimInstance Win32_Process -Filter "Name='java.exe' OR Name='javaw.exe'" -ErrorAction SilentlyContinue |
        Where-Object { `$_.ExecutablePath -and `$_.ExecutablePath.ToLowerInvariant().StartsWith(`$jrePrefix) })
    if (`$runningJava.Count -gt 0) {
        throw '择栖后台服务仍在运行，请等待几秒确认完全退出后再试。'
    }
}

`$stagedJar = `$null
`$stagedExe = `$null
`$rollbackJar = `$null
try {
    Add-Type -AssemblyName System.IO.Compression
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    Write-Host "择栖 v`$version 内测补丁（同步更新后端与桌面壳）"
    Write-Host '请先在系统托盘中完全退出择栖。'
    if ([string]::IsNullOrWhiteSpace(`$TargetDir)) {
        `$TargetDir = Read-Host '把包含 ZeQi.exe 的原择栖文件夹拖到这里，按回车继续'
    }
    `$target = Test-ZeqiPatchPath (`$TargetDir.Trim().Trim('"').TrimEnd('\'))
    `$destExe = Test-ZeqiPatchPath (Join-Path `$target 'ZeQi.exe')
    `$app = Test-ZeqiPatchPath (Join-Path `$target 'app')
    `$destJar = Test-ZeqiPatchPath (Join-Path `$app 'zeqi.jar')
    Test-TargetProcessesRunning `$target

    `$currentJar = Get-ZeqiPatchHash `$destJar
    `$currentExe = Get-ZeqiPatchHash `$destExe
    `$original = Get-ZeqiPatchVersion `$destJar
    `$escapedVer = [regex]::Escape(`$version)
    `$jarBackups = @(Get-ChildItem -LiteralPath `$app -Filter "zeqi.jar.pre-`$version.*.bak" -Force)
    `$exeBackups = @(Get-ChildItem -LiteralPath `$target -Filter "ZeQi.exe.pre-`$version.*.bak" -Force)

    if (`$Mode -eq 'Install') {
        `$sourceJar = Test-ZeqiPatchPath (Join-Path `$PSScriptRoot 'payload\zeqi.jar')
        `$sourceExe = Test-ZeqiPatchPath (Join-Path `$PSScriptRoot 'payload\ZeQi.exe')
        `$expectedJar = `$patchJarHash
        `$expectedExe = `$patchExeHash
        if (`$currentJar -eq `$expectedJar -and `$currentExe -eq `$expectedExe) {
            Write-Host "此目录已安装相同的 `$version 补丁。"
            exit 0
        }
        if (`$currentJar -eq `$expectedJar -or `$currentExe -eq `$expectedExe) {
            throw "检测到目录中仅有部分文件为 `$version，请先执行回退或改用完整便携包，避免版本混跑。"
        }
        if (-not (Test-ZeqiSourceVersionEligible `$original)) {
            throw "当前版本为 `$original，请先升级到 v`$minFromLabel 及以上旧版本，或直接使用本次完整便携测试包。"
        }
        if ((Get-ZeqiPatchHash `$sourceJar) -ne `$expectedJar -or (Get-ZeqiPatchVersion `$sourceJar) -ne `$version) {
            throw '补丁后端校验失败，原程序未改动。请重新下载并完整解压。'
        }
        if ((Get-ZeqiPatchHash `$sourceExe) -ne `$expectedExe) {
            throw '补丁桌面壳校验失败，原程序未改动。请重新下载并完整解压。'
        }
        Assert-ZeqiExeValid `$sourceExe `$version

        `$backupJar = Join-Path `$app "zeqi.jar.pre-`$version.`$currentJar.bak"
        `$backupExe = Join-Path `$target "ZeQi.exe.pre-`$version.`$currentExe.bak"
        if (`$jarBackups.Count -gt 1 -or (`$jarBackups.Count -eq 1 -and `$jarBackups[0].FullName -ine `$backupJar)) {
            throw '检测到其他安装版本的后端回退备份，已保留原文件并取消安装。'
        }
        if (`$exeBackups.Count -gt 1 -or (`$exeBackups.Count -eq 1 -and `$exeBackups[0].FullName -ine `$backupExe)) {
            throw '检测到其他安装版本的桌面壳回退备份，已保留原文件并取消安装。'
        }
        if (`$jarBackups.Count -eq 0) { [IO.File]::Copy(`$destJar, `$backupJar, `$false) }
        if (`$exeBackups.Count -eq 0) { [IO.File]::Copy(`$destExe, `$backupExe, `$false) }
        if ((Get-ZeqiPatchHash `$backupJar) -ne `$currentJar -or (Get-ZeqiPatchHash `$backupExe) -ne `$currentExe) {
            throw '原程序备份校验失败，已取消安装。'
        }
    } else {
        if (`$currentJar -ne `$patchJarHash -or `$currentExe -ne `$patchExeHash) {
            throw "当前程序并非完整的 `$version 补丁状态，已取消回退。"
        }
        if (`$jarBackups.Count -ne 1 -or `$jarBackups[0].Name -notmatch "^zeqi\.jar\.pre-`$escapedVer\.([0-9A-F]{64})\.bak$") {
            throw '未找到唯一的后端安装前备份。请保留现有文件。'
        }
        `$expectedJar = `$Matches[1]
        `$sourceJar = Test-ZeqiPatchPath `$jarBackups[0].FullName
        if (`$exeBackups.Count -ne 1 -or `$exeBackups[0].Name -notmatch "^ZeQi\.exe\.pre-`$escapedVer\.([0-9A-F]{64})\.bak$") {
            throw '未找到唯一的桌面壳安装前备份。请保留现有文件。'
        }
        `$expectedExe = `$Matches[1]
        `$sourceExe = Test-ZeqiPatchPath `$exeBackups[0].FullName
        if ((Get-ZeqiPatchHash `$sourceJar) -ne `$expectedJar -or (Get-ZeqiPatchHash `$sourceExe) -ne `$expectedExe) {
            throw '备份文件校验失败，已取消回退。'
        }
        Assert-ZeqiExeValid `$sourceExe ''
    }

    `$newVersion = Get-ZeqiPatchVersion `$sourceJar
    `$token = [guid]::NewGuid().ToString('N')
    `$stagedJar = Join-Path `$app "zeqi-patch-`$token.tmp"
    `$stagedExe = Join-Path `$target "zeqi-exe-patch-`$token.tmp"
    `$rollbackJar = Join-Path `$app "zeqi-rollback-`$token.tmp"

    [IO.File]::Copy(`$sourceJar, `$stagedJar, `$false)
    [IO.File]::Copy(`$sourceExe, `$stagedExe, `$false)
    [IO.File]::Copy(`$destJar, `$rollbackJar, `$false)
    if ((Get-ZeqiPatchHash `$stagedJar) -ne `$expectedJar -or (Get-ZeqiPatchHash `$stagedExe) -ne `$expectedExe -or
        (Get-ZeqiPatchHash `$destJar) -ne `$currentJar -or (Get-ZeqiPatchHash `$destExe) -ne `$currentExe) {
        throw '文件在校验期间发生变化，已取消替换。'
    }

    `$jarReplaced = `$false
    try {
        [IO.File]::Replace(`$stagedJar, `$destJar, [System.Management.Automation.Language.NullString]::Value)
        `$jarReplaced = `$true
        [IO.File]::Replace(`$stagedExe, `$destExe, [System.Management.Automation.Language.NullString]::Value)
    } catch {
        if (`$jarReplaced -and (Test-Path -LiteralPath `$rollbackJar)) {
            try {
                [IO.File]::Replace(`$rollbackJar, `$destJar, [System.Management.Automation.Language.NullString]::Value)
            } catch {}
        }
        throw "替换程序文件失败（可能被杀毒软件或进程占用），已自动恢复原状：`$(`$_.Exception.Message)"
    }

    if ((Get-ZeqiPatchHash `$destJar) -ne `$expectedJar -or (Get-ZeqiPatchHash `$destExe) -ne `$expectedExe) {
        throw '替换后校验失败，请保留备份并暂停启动。'
    }
    Write-Host "已完成双文件校验（app\zeqi.jar 与 ZeQi.exe）。程序从 v`$original 切换为 v`$newVersion 。"
    Write-Host '现在可以双击原目录的 ZeQi.exe 启动。补丁没有修改 data 文件夹。'
    exit 0
} catch {
    Write-Host ('操作未完成。' + `$_.Exception.Message) -ForegroundColor Red
    exit 1
} finally {
    foreach (`$tmp in @(`$stagedJar, `$stagedExe, `$rollbackJar)) {
        if (`$tmp -and (Test-Path -LiteralPath `$tmp)) {
            Remove-Item -LiteralPath `$tmp -Force -ErrorAction SilentlyContinue
        }
    }
}
"@

$StageRoot = Join-Path ([IO.Path]::GetTempPath()) ("zeqi-betapatch-" + [guid]::NewGuid().ToString('N'))
$PayloadDir = Join-Path $StageRoot 'payload'
New-Item -ItemType Directory -Path $PayloadDir -Force | Out-Null

try {
    [IO.File]::WriteAllText((Join-Path $StageRoot '一键安装内测补丁.bat'), $InstallBat, $Ascii)
    [IO.File]::WriteAllText((Join-Path $StageRoot '回退到原版本.bat'), $RestoreBat, $Ascii)
    [IO.File]::WriteAllText((Join-Path $StageRoot '内测补丁使用说明.txt'), $UsageTxt, $Utf8NoBom)
    [IO.File]::WriteAllText((Join-Path $StageRoot $ChecklistFileName), $ChecklistContent, $Utf8NoBom)
    [IO.File]::WriteAllText((Join-Path $StageRoot 'ZeQiPatch.ps1'), $PatchPs1, $Utf8Bom)
    Copy-Item -LiteralPath $SrcJar -Destination (Join-Path $PayloadDir 'zeqi.jar')
    Copy-Item -LiteralPath $SrcExe -Destination (Join-Path $PayloadDir 'ZeQi.exe')

    $ZipName = "ZeQi-BetaPatch-$TagName.zip"
    $ZipPath = Join-Path $ResolvedDistRoot $ZipName
    if (Test-Path -LiteralPath $ZipPath) {
        Remove-Item -LiteralPath $ZipPath -Force
    }
    [IO.Compression.ZipFile]::CreateFromDirectory($StageRoot, $ZipPath, [IO.Compression.CompressionLevel]::Optimal, $false)

    $ZipHash = (Get-FileHash -LiteralPath $ZipPath -Algorithm SHA256).Hash.ToLowerInvariant()
    $ShaPath = Join-Path $ResolvedDistRoot "SHA256SUMS-BetaPatch-$TagName.txt"
    [IO.File]::WriteAllText($ShaPath, "$ZipHash  $ZipName`n", $Utf8NoBom)
    if ($SourceChecklistPath -ine $DistChecklistPath) {
        [IO.File]::WriteAllText($DistChecklistPath, $ChecklistContent, $Utf8NoBom)
    }

    $ZipSizeMB = [math]::Round((Get-Item -LiteralPath $ZipPath).Length / 1MB, 2)
    Write-Host "`n已生成增量补丁包：$ZipPath ($ZipSizeMB MB)" -ForegroundColor Green
    Write-Host "已写入校验文件  ：$ShaPath ($ZipHash)" -ForegroundColor Green

    if (-not $SkipSelfTest) {
        $BaseDir = Resolve-SelfTestBase -Requested $SelfTestBaseDir -CurrentDistDir $ResolvedDistRoot -TargetVersion $AppVersion
        if (-not $BaseDir) {
            Write-Host '[提示] 未在同级发布目录找到可用于演练的旧版本 ZeQi-Portable-Full，已跳过安装/回退自测（可通过 -SelfTestBaseDir 指定）。' -ForegroundColor DarkYellow
        } else {
            Write-Host "`n[自测] 使用旧版基线演练 Install -> Restore：$BaseDir" -ForegroundColor Yellow
            $MockTarget = Join-Path ([IO.Path]::GetTempPath()) ("zeqi-patch-sim-" + [guid]::NewGuid().ToString('N'))
            $MockUnzip = Join-Path ([IO.Path]::GetTempPath()) ("zeqi-patch-unzip-" + [guid]::NewGuid().ToString('N'))
            try {
                New-Item -ItemType Directory -Path (Join-Path $MockTarget 'app') -Force | Out-Null
                Copy-Item -LiteralPath (Join-Path $BaseDir 'ZeQi.exe') -Destination (Join-Path $MockTarget 'ZeQi.exe')
                Copy-Item -LiteralPath (Join-Path $BaseDir 'app\zeqi.jar') -Destination (Join-Path $MockTarget 'app\zeqi.jar')
                $OrigJarHash = (Get-FileHash -LiteralPath (Join-Path $MockTarget 'app\zeqi.jar') -Algorithm SHA256).Hash
                $OrigExeHash = (Get-FileHash -LiteralPath (Join-Path $MockTarget 'ZeQi.exe') -Algorithm SHA256).Hash

                [IO.Compression.ZipFile]::ExtractToDirectory($ZipPath, $MockUnzip)
                $ExtractedScript = Join-Path $MockUnzip 'ZeQiPatch.ps1'

                & powershell.exe -NoLogo -NoProfile -ExecutionPolicy Bypass -File $ExtractedScript -Mode Install -TargetDir $MockTarget
                if ($LASTEXITCODE -ne 0) { throw "补丁 Install 自测失败（exit=$LASTEXITCODE）" }
                if ((Get-FileHash -LiteralPath (Join-Path $MockTarget 'app\zeqi.jar') -Algorithm SHA256).Hash -ne $PatchJarHash) {
                    throw '补丁 Install 后 app\zeqi.jar 校验和不一致'
                }
                if ((Get-FileHash -LiteralPath (Join-Path $MockTarget 'ZeQi.exe') -Algorithm SHA256).Hash -ne $PatchExeHash) {
                    throw '补丁 Install 后 ZeQi.exe 校验和不一致'
                }

                & powershell.exe -NoLogo -NoProfile -ExecutionPolicy Bypass -File $ExtractedScript -Mode Restore -TargetDir $MockTarget
                if ($LASTEXITCODE -ne 0) { throw "补丁 Restore 自测失败（exit=$LASTEXITCODE）" }
                if ((Get-FileHash -LiteralPath (Join-Path $MockTarget 'app\zeqi.jar') -Algorithm SHA256).Hash -ne $OrigJarHash) {
                    throw '补丁 Restore 后 app\zeqi.jar 校验和不一致'
                }
                if ((Get-FileHash -LiteralPath (Join-Path $MockTarget 'ZeQi.exe') -Algorithm SHA256).Hash -ne $OrigExeHash) {
                    throw '补丁 Restore 后 ZeQi.exe 校验和不一致'
                }
                Write-Host 'PATCH_SELF_TEST_OK（安装与回退均通过字节级校验）' -ForegroundColor Green
            } finally {
                Remove-Item -LiteralPath $MockTarget -Recurse -Force -ErrorAction SilentlyContinue
                Remove-Item -LiteralPath $MockUnzip -Recurse -Force -ErrorAction SilentlyContinue
            }
        }
    }
} finally {
    Remove-Item -LiteralPath $StageRoot -Recurse -Force -ErrorAction SilentlyContinue
}
