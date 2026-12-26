<#
.SYNOPSIS
    择栖 ZeQi 标准化 GitHub Release 一键校验与发布脚本（支持 Dry-Run 与 Draft 草稿防呆）。
.DESCRIPTION
    自动执行五道发版门禁：
      1. 单源版本号全量一致性核验（Gradle / YAML / Java / 前端 / 桌面壳 / 更新日志）
      2. Git 分支、工作区洁净度、仓库卫生合规与 Tag 状态校验
      3. 全内置便携包、模板库、SHA256SUMS、update-manifest.json 与 Ed25519 签名全量核验
      4. 从 doc/更新日志.md 自动生成规范 Release Notes（零 Emoji）
      5. 自动定位本机 gh CLI 并创建 GitHub Release（默认 --draft 草稿，人工确认后再点 Publish）
.EXAMPLE
    .\scripts\publish-release.ps1 -HygieneOnly
    仅执行只读仓库合规卫生与单源版本号快速体检（无需构建产物或登录 gh）。
.EXAMPLE
    .\scripts\publish-release.ps1 -DryRun
    本地全量预检，包括 Release Notes 内容生成。
.EXAMPLE
    .\scripts\publish-release.ps1
    推送 main 与 vX.Y.Z Tag，创建 Draft 草稿 Release 上传 Windows 5 项标准资产，并自动触发云端 package-macos.yml 将 macOS .dmg 直传补齐至同一草稿。
.EXAMPLE
    .\scripts\publish-release.ps1 -WatchMacOS
    推送 main 与 vX.Y.Z Tag，创建 Draft 草稿上传 Windows 5 项标准资产，触发云端 package-macos.yml 并持续等待 macOS 打包直传草稿全部完成。
.EXAMPLE
    .\scripts\publish-release.ps1 -SkipMacOS
    仅上传 Windows 资产并创建 Draft 草稿 Release，不触发云端 macOS 打包。
.EXAMPLE
    .\scripts\publish-release.ps1 -BuildMacIntel -WatchMacOS
    创建 Draft 草稿并同时触发 Apple Silicon (arm64) 与 Intel (x64) 双架构 macOS 云端打包并等待完成。
.EXAMPLE
    .\scripts\publish-release.ps1 -Publish
    直接创建正式（非草稿）GitHub Release（会立即触发桌面端在线自更新检查；不自动触发 macOS 草稿补传）。
#>
[CmdletBinding()]
param(
    [string]$Version = '',
    [string]$DistRoot = '',
    [string]$Repo = 'banbanzhige/zeqi',
    [switch]$DryRun,
    [switch]$HygieneOnly,
    [switch]$Publish,
    [switch]$SkipPush,
    [switch]$SkipMacOS,
    [switch]$BuildMacIntel,
    [switch]$WatchMacOS,
    [int]$WatchTimeoutMinutes = 35,
    [switch]$ResumeDraft,
    [string]$MacOSTemplateVersion = '',
    [switch]$AllowDirty,
    [switch]$AllowNonMain
)

$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
$OutputEncoding = [System.Text.Encoding]::UTF8

$RepoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
. (Join-Path $PSScriptRoot 'ReleasePathSafety.ps1')

function Resolve-AppVersion([string]$Override) {
    if ($Override -and $Override.Trim()) { return ($Override.Trim() -replace '^[vV]', '') }
    $gradle = Get-Content -LiteralPath (Join-Path $RepoRoot 'build.gradle.kts') -Raw -Encoding UTF8
    if ($gradle -match '(?m)^version\s*=\s*"([^"]+)"') { return $Matches[1].Trim() }
    throw '无法从 build.gradle.kts 解析 version'
}

function Resolve-GhExe {
    $cmd = Get-Command gh -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }
    $candidates = @(
        'C:\Program Files\GitHub CLI\gh.exe',
        'C:\Program Files (x86)\GitHub CLI\gh.exe',
        (Join-Path $env:LOCALAPPDATA 'Programs\GitHub CLI\gh.exe'),
        (Join-Path $env:USERPROFILE 'scoop\shims\gh.exe')
    )
    foreach ($p in $candidates) {
        if ($p -and (Test-Path -LiteralPath $p -PathType Leaf)) { return $p }
    }
    throw '未找到 GitHub CLI (gh.exe)，请先安装：winget install GitHub.cli 并执行 gh auth login'
}

function Resolve-JavaExe {
    $candidates = New-Object System.Collections.Generic.List[string]
    if ($env:JAVA_HOME) { $candidates.Add((Join-Path $env:JAVA_HOME 'bin\java.exe')) }
    foreach ($toolsRoot in @(
        (Join-Path $RepoRoot '.tools\jdk21'),
        (Join-Path (Split-Path -Parent $RepoRoot) '.tools\jdk21')
    )) {
        if (Test-Path -LiteralPath $toolsRoot) {
            $candidates.Add((Join-Path $toolsRoot 'bin\java.exe'))
            Get-ChildItem -LiteralPath $toolsRoot -Directory -ErrorAction SilentlyContinue | ForEach-Object {
                $candidates.Add((Join-Path $_.FullName 'bin\java.exe'))
            }
        }
    }
    foreach ($baseDir in @('C:\Program Files\Eclipse Adoptium', 'C:\Program Files\Java')) {
        if (Test-Path -LiteralPath $baseDir) {
            Get-ChildItem -LiteralPath $baseDir -Directory -ErrorAction SilentlyContinue | Sort-Object Name -Descending | ForEach-Object {
                $candidates.Add((Join-Path $_.FullName 'bin\java.exe'))
            }
        }
    }
    $cmd = Get-Command java -ErrorAction SilentlyContinue
    if ($cmd) { $candidates.Add($cmd.Source) }
    foreach ($c in $candidates) {
        if ($c -and (Test-Path -LiteralPath $c -PathType Leaf)) {
            $javac = Join-Path (Split-Path -Parent $c) 'javac.exe'
            if (Test-Path -LiteralPath $javac -PathType Leaf) { return $c }
        }
    }
    throw '未找到完整 JDK 21（含 javac.exe，用于运行 SignUpdateManifest.java 校验 Ed25519 签名），请设置 JAVA_HOME'
}

function Resolve-UpdatePublicKey {
    $pkgScript = Get-Content -LiteralPath (Join-Path $RepoRoot 'scripts\package-desktop.ps1') -Raw -Encoding UTF8
    if ($pkgScript -match "\`$UpdatePublicKey\s*=\s*'([0-9a-fA-F]{64})'") {
        return $Matches[1].ToLowerInvariant()
    }
    throw '无法从 scripts/package-desktop.ps1 读取内置 Ed25519 公钥'
}

function Assert-VersionSync([string]$Expected, [switch]$SkipChangelog) {
    $checks = [ordered]@{
        'build.gradle.kts'                = @{ Path = 'build.gradle.kts'; Regex = '(?m)^version\s*=\s*"([^"]+)"' }
        'application.yaml'                = @{ Path = 'src\main\resources\application.yaml'; Regex = '(?m)^\s+version:\s*([^\s#]+)' }
        'HealthController.java'           = @{ Path = 'src\main\java\com\zeqi\application\controller\HealthController.java'; Regex = 'spring\.info\.app\.version:([^}"]+)' }
        'UpdateService.java'              = @{ Path = 'src\main\java\com\zeqi\application\update\UpdateService.java'; Regex = 'spring\.info\.app\.version:([^}"]+)' }
        'DiagnosticsController.java'      = @{ Path = 'src\main\java\com\zeqi\application\diagnostics\DiagnosticsController.java'; Regex = 'spring\.info\.app\.version:([^}"]+)' }
        'PresenceService.java'            = @{ Path = 'src\main\java\com\zeqi\application\presence\PresenceService.java'; Regex = 'spring\.info\.app\.version:([^}"]+)' }
        'McpProtocolHandler.java'         = @{ Path = 'src\main\java\com\zeqi\application\mcp\McpProtocolHandler.java'; Regex = 'spring\.info\.app\.version:([^}"]+)' }
        'front/package.json'              = @{ Path = 'front\package.json'; Regex = '"version"\s*:\s*"([^"]+)"' }
        'front/server.config.js'          = @{ Path = 'front\server.config.js'; Regex = "(?m)^\s*version\s*:\s*['""]([^'""]+)['""]" }
        'front/lib/brand.ts (version)'    = @{ Path = 'front\lib\brand.ts'; Regex = "APP_VERSION\s*\|\|\s*'([^']+)'" }
        'desktop/tauri.conf.json'         = @{ Path = 'desktop\src-tauri\tauri.conf.json'; Regex = '"version"\s*:\s*"([^"]+)"' }
        'desktop/Cargo.toml'              = @{ Path = 'desktop\src-tauri\Cargo.toml'; Regex = '(?m)^version\s*=\s*"([^"]+)"' }
        'desktop/Cargo.lock'              = @{ Path = 'desktop\src-tauri\Cargo.lock'; Regex = '(?ms)name\s*=\s*"zeqi-desktop"\r?\nversion\s*=\s*"([^"]+)"' }
    }
    if (-not $SkipChangelog) {
        $checks['front/lib/brand.ts (CHANGELOG)'] = @{ Path = 'front\lib\brand.ts'; Regex = "CHANGELOG\s*:[^=]+=\s*\[\s*\{\s*version\s*:\s*'([^']+)'" }
    }
    $mismatches = @()
    foreach ($label in $checks.Keys) {
        $spec = $checks[$label]
        $fullPath = Join-Path $RepoRoot $spec.Path
        if (-not (Test-Path -LiteralPath $fullPath)) {
            $mismatches += "$label -> 文件不存在"
            continue
        }
        $raw = Get-Content -LiteralPath $fullPath -Raw -Encoding UTF8
        if ($raw -match $spec.Regex) {
            $actual = $Matches[1].Trim()
            if ($actual -cne $Expected) {
                $mismatches += "$label -> $actual (期望 $Expected)"
            }
        } else {
            $mismatches += "$label -> 未匹配到版本号"
        }
    }
    if ($mismatches.Count -gt 0) {
        throw ("单源版本号校验未通过：`n  - " + ($mismatches -join "`n  - "))
    }
    return $checks.Count
}

function Assert-RepoHygiene {
    $issues = New-Object System.Collections.Generic.List[string]

    # 1. 敏感文件/目录零跟踪
    # 后续按实际文件名检查路径，避免 Git 将中文路径输出为带引号的八进制转义串。
    $trackedFiles = @(git -C $RepoRoot -c core.quotePath=false ls-files)
    if ($LASTEXITCODE -ne 0) {
        throw '无法读取 git ls-files 以执行仓库卫生扫描'
    }
    $sensitivePattern = '(^|/)(data|db|plans|dist-desktop|browser-data[^/]*|cookies|zeqi-data)/|\.(db|db-wal|db-shm|db-journal|sqlite|sqlite3|pem|key)$|(^|/)\.env($|\.(?!example$))'
    foreach ($file in $trackedFiles) {
        if ($file -match $sensitivePattern) {
            $issues.Add("敏感路径被 Git 跟踪：$file")
        }
    }

    # 2. 非测试源码/文档零本机绝对路径泄露
    $grepArgs = @(
        '-C', $RepoRoot, 'grep', '-I', '-n', '-E',
        'file:///|[A-Za-z]:[\\/]{1,2}Users[\\/]|[A-Za-z]:[\\/]{1,2}project[\\/]',
        '--', '.',
        ':!src/test/**',
        ':!AGENTS.md',
        ':!CONTRIBUTING.md',
        ':!.agents/**',
        ':!scripts/publish-release.ps1',
        ':!*.lock',
        ':!pnpm-lock.yaml'
    )
    $pathHits = @(& git @grepArgs)
    if ($LASTEXITCODE -eq 0 -and $pathHits.Count -gt 0) {
        $preview = ($pathHits | Select-Object -First 10) -join "`n    "
        $extra = if ($pathHits.Count -gt 10) { "`n    ... 共 $($pathHits.Count) 处" } else { '' }
        $issues.Add("已跟踪文本包含本机绝对路径：`n    $preview$extra")
    } elseif ($LASTEXITCODE -gt 1) {
        throw "git grep 扫描本机路径失败（exit=$LASTEXITCODE）"
    }

    # 3. gradle.properties 禁止写死未注释代理
    $gradlePropsPath = Join-Path $RepoRoot 'gradle.properties'
    if (Test-Path -LiteralPath $gradlePropsPath -PathType Leaf) {
        $lineNo = 0
        foreach ($line in (Get-Content -LiteralPath $gradlePropsPath -Encoding UTF8)) {
            $lineNo++
            if ($line -match '^\s*#') { continue }
            if ($line -match '(?i)^\s*systemProp\.https?\.proxy(Host|Port)\s*=') {
                $issues.Add("gradle.properties:$lineNo 包含未注释的本机代理配置：$($line.Trim())")
            }
        }
    }

    # 4. 公开文档零系统 Emoji（README.md 与 doc/**/*.md）
    $publicDocs = @(git -C $RepoRoot -c core.quotePath=false ls-files 'README.md' 'doc/*.md')
    if ($LASTEXITCODE -ne 0) {
        throw '无法读取公开文档列表'
    }
    $emojiRegex = '[\uD83C-\uDBFF][\uDC00-\uDFFF]|[\u2600-\u27BF]|\uFE0F'
    foreach ($docRel in $publicDocs) {
        $docFull = Join-Path $RepoRoot $docRel
        if (-not (Test-Path -LiteralPath $docFull -PathType Leaf)) { continue }
        $docRaw = Get-Content -LiteralPath $docFull -Raw -Encoding UTF8
        $emojiMatches = [regex]::Matches($docRaw, $emojiRegex)
        if ($emojiMatches.Count -gt 0) {
            $sample = (($emojiMatches | ForEach-Object { $_.Value } | Select-Object -Unique) | Select-Object -First 5) -join ' '
            $issues.Add("公开文档包含系统 Emoji/装饰符号：$docRel（共 $($emojiMatches.Count) 处，示例：$sample）")
        }
    }

    # 5. gradlew 保持 100755 可执行权限与 LF 换行
    $gradlewPath = Join-Path $RepoRoot 'gradlew'
    if (Test-Path -LiteralPath $gradlewPath -PathType Leaf) {
        $stageLine = @(git -C $RepoRoot ls-files --stage gradlew)
        if ($LASTEXITCODE -ne 0 -or $stageLine.Count -eq 0 -or $stageLine[0] -notmatch '^100755\s+') {
            $issues.Add("gradlew Git 索引权限非 100755（当前：$($stageLine -join ' ')）")
        }
        $gradlewBytes = [System.IO.File]::ReadAllBytes($gradlewPath)
        if ([Array]::IndexOf($gradlewBytes, [byte]13) -ge 0) {
            $issues.Add('gradlew 包含 CRLF 换行，请转换为 LF')
        }
    }

    if ($issues.Count -gt 0) {
        throw ("仓库合规与卫生校验未通过：`n  - " + ($issues -join "`n  - "))
    }
}

function Extract-ChangelogSection([string]$ExpectedVersion) {
    $changelogPath = Join-Path $RepoRoot 'doc\更新日志.md'
    $raw = Get-Content -LiteralPath $changelogPath -Raw -Encoding UTF8
    $pattern = "(?ms)^##\s+v$([regex]::Escape($ExpectedVersion))(?=\s|$)[^\r\n]*\r?\n(?<body>.*?)(?=^##\s+v\d|\z)"
    $m = [regex]::Match($raw, $pattern)
    if (-not $m.Success) {
        throw "doc/更新日志.md 中未找到 ## v$ExpectedVersion 章节，请先补齐更新日志"
    }
    $headerLine = ($m.Value -split "`r?`n")[0].Trim()
    $body = ($m.Groups['body'].Value.Trim() -replace '(\r?\n---\s*)+$', '').Trim()
    $after = $raw.Substring($m.Index + $m.Length)
    $prevMatch = [regex]::Match($after, '(?m)^##\s+v(?<ver>\d+\.\d+\.\d+(?:-[0-9A-Za-z.-]+)?)')
    $prevVersion = if ($prevMatch.Success) { $prevMatch.Groups['ver'].Value.Trim() } else { $null }
    return @{ Header = $headerLine; Body = $body; PrevVersion = $prevVersion }
}

function Assert-OriginRepo([string]$ExpectedRepo) {
    foreach ($argsForUrl in @(@('get-url', 'origin'), @('get-url', '--push', 'origin'))) {
        $url = git -C $RepoRoot remote @argsForUrl
        if ($LASTEXITCODE -ne 0 -or $url -notmatch '^(?:https://github\.com/|ssh://git@github\.com/|git@github\.com:)(?<repo>[\w.-]+/[\w.-]+?)(?:\.git)?/?$' -or
            $Matches.repo -ine $ExpectedRepo) {
            throw "Git origin 的拉取和推送地址必须对应 GitHub 仓库 $ExpectedRepo"
        }
    }
}

function Test-LocalTag([string]$TagRef, [string]$Commit) {
    git -C $RepoRoot show-ref --verify --quiet $TagRef
    if ($LASTEXITCODE -eq 1) { return $false }
    if ($LASTEXITCODE -ne 0) { throw "无法检查本地标签 $TagRef" }
    $target = git -C $RepoRoot rev-parse --verify "${TagRef}^{commit}"
    if ($LASTEXITCODE -ne 0 -or $target -cne $Commit) { throw "本地标签 $TagRef 未指向当前提交 $Commit" }
    return $true
}

function Invoke-ExternalRaw([string]$Exe, [string[]]$Arguments) {
    $prevEap = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    $stdout = New-Object System.Collections.Generic.List[string]
    $stderr = New-Object System.Collections.Generic.List[string]
    try {
        & $Exe @Arguments 2>&1 | ForEach-Object {
            if ($_ -is [System.Management.Automation.ErrorRecord]) {
                $stderr.Add($_.ToString())
            } else {
                $stdout.Add([string]$_)
            }
        }
        $code = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $prevEap
    }
    $all = @($stdout) + @($stderr)
    return [pscustomobject]@{
        ExitCode    = $code
        StdoutLines = @($stdout)
        StderrLines = @($stderr)
        Stdout      = ($stdout -join "`n").Trim()
        Stderr      = ($stderr -join "`n").Trim()
        Output      = ($all -join "`n").Trim()
    }
}

function Test-TransientNetworkMessage([string]$Text, [switch]$IncludeGhAuthBlip) {
    if ([string]::IsNullOrWhiteSpace($Text)) { return $false }
    if ($Text -match '(?i)(\bEOF\b|unexpected eof|TLS|SSL|OpenSSL|connection reset|connection refused|broken pipe|timed out|timeout|i/o timeout|context deadline exceeded|remote end hung up|could not resolve host|Temporary failure|HTTP/2 stream|stream error|proxyconnect|wsarecv|wsasend|ECONNRESET|ETIMEDOUT|error connecting to|HTTP 50[0234]|Bad Gateway|Service Unavailable|Gateway Timeout|try again)') {
        return $true
    }
    if ($IncludeGhAuthBlip -and ($Text -match '(?i)token in keyring is invalid')) {
        return $true
    }
    return $false
}

function Invoke-WithNetworkRetry {
    param(
        [string]$ActionLabel,
        [scriptblock]$Action,
        [int]$MaxAttempts = 5,
        [int[]]$BackoffSeconds = @(3, 6, 12, 24),
        [switch]$IncludeGhAuthBlip
    )
    $lastRes = $null
    for ($attempt = 1; $attempt -le $MaxAttempts; $attempt++) {
        $lastRes = & $Action
        if ($lastRes.ExitCode -eq 0) { return $lastRes }
        $isTransient = Test-TransientNetworkMessage -Text $lastRes.Output -IncludeGhAuthBlip:$IncludeGhAuthBlip
        if ($attempt -lt $MaxAttempts -and $isTransient) {
            $idx = [Math]::Min($attempt - 1, $BackoffSeconds.Length - 1)
            $delay = $BackoffSeconds[$idx]
            $snippet = (($lastRes.Output -split "`r?`n" | Where-Object { $_.Trim() } | Select-Object -First 2) -join ' | ')
            if ($snippet.Length -gt 220) { $snippet = $snippet.Substring(0, 220) + '...' }
            Write-Warning "$ActionLabel 第 $attempt/$MaxAttempts 次遇到瞬时网络/代理波动，${delay} 秒后自动重试..."
            if ($snippet) { Write-Host "    详情：$snippet" -ForegroundColor DarkGray }
            Start-Sleep -Seconds $delay
            continue
        }
        return $lastRes
    }
    return $lastRes
}

function Test-RemoteBranchAtCommit([string]$BranchName, [string]$Commit) {
    $branchRef = "refs/heads/$BranchName"
    $res = Invoke-WithNetworkRetry -ActionLabel "检查远端分支 origin/$BranchName" -Action {
        Invoke-ExternalRaw 'git' @('-C', $RepoRoot, 'ls-remote', '--heads', 'origin', $branchRef)
    }
    if ($res.ExitCode -ne 0) {
        throw "无法读取远端分支 $branchRef（已自动重试）：$($res.Output)"
    }
    foreach ($line in $res.StdoutLines) {
        if (-not $line.Trim()) { continue }
        if ($line -match '^(?<sha>[0-9a-f]{40})\t(?<ref>.+)$' -and $Matches.ref -ceq $branchRef) {
            return ($Matches.sha -ceq $Commit)
        }
    }
    return $false
}

function Test-RemoteTag([string]$TagRef, [string]$Commit) {
    $peeledRef = "${TagRef}^{}"
    $res = Invoke-WithNetworkRetry -ActionLabel "检查远端标签 $TagRef" -Action {
        Invoke-ExternalRaw 'git' @('-C', $RepoRoot, 'ls-remote', '--tags', 'origin', $TagRef, $peeledRef)
    }
    if ($res.ExitCode -ne 0) { throw "无法读取 origin 标签 $TagRef（已自动重试）：$($res.Output)" }
    $tags = @{}
    foreach ($line in $res.StdoutLines) {
        if (-not $line.Trim()) { continue }
        if ($line -notmatch '^(?<sha>[0-9a-f]{40})\t(?<ref>.+)$') { throw "远端标签响应格式无效：$line" }
        $tags[$Matches.ref] = $Matches.sha
    }
    if (-not $tags.ContainsKey($TagRef)) { return $false }
    $target = if ($tags.ContainsKey($peeledRef)) { $tags[$peeledRef] } else { $tags[$TagRef] }
    if ($target -cne $Commit) { throw "远端标签 $TagRef 指向 $target，与构建提交 $Commit 冲突" }
    return $true
}

function Get-RemoteReleaseInfo([string]$GhExePath, [string]$TargetTag, [string]$TargetRepo) {
    $res = Invoke-WithNetworkRetry -ActionLabel "查询远端 Release $TargetTag" -MaxAttempts 4 -BackoffSeconds @(3, 6, 12) -Action {
        Invoke-ExternalRaw $GhExePath @('release', 'view', $TargetTag, '--repo', $TargetRepo, '--json', 'isDraft,url,tagName,assets')
    }
    if ($res.ExitCode -eq 0) {
        return ($res.Stdout | ConvertFrom-Json)
    }
    if ($res.Output -match '(?i)release not found|not found|HTTP 404') {
        return $null
    }
    throw "查询远端 Release $TargetTag 状态失败（已自动重试）：$($res.Output)"
}

$AppVersion = Resolve-AppVersion -Override $Version
if ($AppVersion -cnotmatch '^\d+\.\d+\.\d+(?:-[0-9A-Za-z.-]+)?(?:\+[0-9A-Za-z.-]+)?$') { throw '无效的发布版本号' }
if ($Repo -cnotmatch '^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$') { throw 'GitHub 仓库应采用 owner/repo 格式' }
$TagName = "v$AppVersion"
$TagRef = "refs/tags/$TagName"

if ($HygieneOnly) {
    $isPreRelease = ($AppVersion -match '-')
    Write-Host '============================================================' -ForegroundColor Cyan
    Write-Host "  择栖 ZeQi $TagName 仓库合规与卫生快速体检（只读）" -ForegroundColor Cyan
    Write-Host '============================================================' -ForegroundColor Cyan

    Write-Host "`n[1/2] 核验单源版本号一致性..." -ForegroundColor Yellow
    $versionCheckCount = Assert-VersionSync -Expected $AppVersion -SkipChangelog:$isPreRelease
    if ($isPreRelease) {
        Write-Host "  ✓ $versionCheckCount 处代码/配置版本号均为 $AppVersion（预发布版本，已跳过公开更新日志章节校验）" -ForegroundColor Green
    } else {
        $Changelog = Extract-ChangelogSection -ExpectedVersion $AppVersion
        Write-Host "  ✓ $versionCheckCount 处版本号均为 $AppVersion，已匹配更新日志：$($Changelog.Header)" -ForegroundColor Green
    }

    Write-Host "`n[2/2] 执行仓库合规与卫生扫描..." -ForegroundColor Yellow
    Assert-RepoHygiene
    Write-Host '  ✓ 敏感文件、本机路径、gradle.properties 代理、公开文档零 Emoji 与 gradlew 权限/换行全部通过' -ForegroundColor Green

    $statusLines = @(git -C $RepoRoot status --porcelain)
    if ($LASTEXITCODE -eq 0 -and $statusLines.Count -gt 0) {
        Write-Host "`n[提示] 当前工作区有 $($statusLines.Count) 项未提交变更（HygieneOnly 仅作提示，不阻断）：" -ForegroundColor DarkYellow
        foreach ($st in ($statusLines | Select-Object -First 12)) {
            Write-Host "  $st" -ForegroundColor DarkGray
        }
        if ($statusLines.Count -gt 12) {
            Write-Host "  ... 共 $($statusLines.Count) 项" -ForegroundColor DarkGray
        }
    }
    Write-Host "`n[HygieneOnly 完成] 全部确定性体检项通过。" -ForegroundColor Green
    exit 0
}

$ResolvedMacTplVersion = if ($MacOSTemplateVersion -and $MacOSTemplateVersion.Trim()) {
    ($MacOSTemplateVersion.Trim() -replace '^[vV]', '')
} else { '' }
if ($ResolvedMacTplVersion -and $ResolvedMacTplVersion -cnotmatch '^\d+\.\d+\.\d+(?:-[0-9A-Za-z.-]+)?$') {
    throw "无效的 MacOSTemplateVersion：$MacOSTemplateVersion"
}
if (-not $DistRoot -or -not $DistRoot.Trim()) {
    if ($env:ZEQI_DIST_ROOT) {
        $DistRoot = $env:ZEQI_DIST_ROOT
    } else {
        $versionedDefault = Join-Path 'E:\dist\ZeQi' $TagName
        if (Test-Path -LiteralPath (Join-Path $versionedDefault "ZeQi-Portable-Full-$TagName-win-x64.zip") -PathType Leaf) {
            $DistRoot = $versionedDefault
        } else {
            $DistRoot = 'E:\dist\ZeQi'
        }
    }
}
$DistRoot = Resolve-ZeQiDistRoot $DistRoot
$WillTriggerMacOS = (-not $Publish) -and (-not $SkipMacOS)
$MacArchDesc = if ($BuildMacIntel) { 'arm64 + x64' } else { 'arm64' }

Write-Host '============================================================' -ForegroundColor Cyan
Write-Host "  择栖 ZeQi $TagName GitHub Release 校验与发布流水线" -ForegroundColor Cyan
Write-Host "  仓库   : $Repo" -ForegroundColor Cyan
Write-Host "  产物目录: $DistRoot" -ForegroundColor Cyan
Write-Host "  模式   : $(if ($DryRun) { 'Dry-Run 预检（不写远端）' } elseif ($Publish) { '正式发布（Publish）' } else { '草稿发布（Draft · 推荐）' })" -ForegroundColor Cyan
Write-Host "  macOS  : $(if ($WillTriggerMacOS) { "自动触发云端打包 ($MacArchDesc) 并直传本草稿" } else { '跳过云端触发' })" -ForegroundColor Cyan
Write-Host '============================================================' -ForegroundColor Cyan

# 1. 单源版本号全量核验
Write-Host "`n[1/5] 核验单源版本号与更新日志..." -ForegroundColor Yellow
$versionCheckCount = Assert-VersionSync -Expected $AppVersion
$Changelog = Extract-ChangelogSection -ExpectedVersion $AppVersion
Write-Host "  ✓ $versionCheckCount 处版本号均为 $AppVersion，已匹配更新日志：$($Changelog.Header)" -ForegroundColor Green

# 2. Git 洁净度、仓库合规卫生、目标仓库与本地标签
Write-Host "`n[2/5] 核验 Git 分支、工作区、仓库卫生与本地标签..." -ForegroundColor Yellow
$branch = git -C $RepoRoot rev-parse --abbrev-ref HEAD
if ($LASTEXITCODE -ne 0 -or -not $branch -or $branch -eq 'HEAD') { throw '请在 Git 分支上执行发布预检' }
if (-not $AllowNonMain -and $branch -cne 'main') { throw "当前分支为 $branch，请在 main 分支执行发版" }
$dirty = git -C $RepoRoot status --porcelain
if ($LASTEXITCODE -ne 0 -or ($dirty -and (-not $DryRun -or -not $AllowDirty))) {
    throw 'Git 工作区存在未提交改动或无法读取其状态，请在干净的候选提交上执行发版'
}
if ($dirty) { Write-Warning '当前预检包含未提交改动，签名产物只对应 HEAD' }
$headFullSha = git -C $RepoRoot rev-parse --verify HEAD
if ($LASTEXITCODE -ne 0 -or $headFullSha -cnotmatch '^[0-9a-f]{40}$') { throw '无法确定当前 Git 提交' }
Assert-OriginRepo $Repo
Assert-RepoHygiene
$localTagExists = Test-LocalTag $TagRef $headFullSha
$localTagStatus = if ($localTagExists) { '已核验本地标签' } else { '本地标签尚未创建' }
Write-Host "  $branch @ $headFullSha · $localTagStatus · 仓库卫生通过" -ForegroundColor Green

# 3. 产物完整性、SHA256SUMS 与 Ed25519 验签
Write-Host "`n[3/5] 核验全内置便携包、SHA256 与 Ed25519 签名..." -ForegroundColor Yellow
$FullZipName = "ZeQi-Portable-Full-$TagName-win-x64.zip"
$FullZipPath = Resolve-PackageOutputPath (Join-Path $DistRoot $FullZipName) $DistRoot
$TemplateName = 'zeqi.db.template'
$TemplatePath = Resolve-PackageOutputPath (Join-Path $DistRoot $TemplateName) $DistRoot
$ChecksumName = "SHA256SUMS-$TagName.txt"
$ChecksumPath = Resolve-PackageOutputPath (Join-Path $DistRoot $ChecksumName) $DistRoot
$AssetsDir = Resolve-PackageOutputPath (Join-Path $DistRoot "release-assets-$TagName") $DistRoot
$ManifestPath = Resolve-PackageOutputPath (Join-Path $AssetsDir 'update-manifest.json') $DistRoot
$ManifestSigPath = Resolve-PackageOutputPath (Join-Path $AssetsDir 'update-manifest.json.sig') $DistRoot

foreach ($must in @($FullZipPath, $TemplatePath, $ChecksumPath, $ManifestPath, $ManifestSigPath)) {
    if (-not (Test-Path -LiteralPath $must -PathType Leaf)) {
        throw "缺少必传发版文件：$must（请先运行 .\scripts\package-desktop.ps1 -IncludeChrome -SkipFrontend -EmitUpdateArtifacts）"
    }
}

# 先验签，再依据清单读取组件路径。
$JavaExe = Resolve-JavaExe
$PubKey = Resolve-UpdatePublicKey
$SignTool = Join-Path $RepoRoot 'scripts\SignUpdateManifest.java'
& $JavaExe $SignTool verify $PubKey $ManifestPath $ManifestSigPath
if ($LASTEXITCODE -ne 0) { throw 'Ed25519 签名校验失败，请重打签名包' }

$manifest = Get-Content -LiteralPath $ManifestPath -Raw -Encoding UTF8 | ConvertFrom-Json
if ($manifest.schemaVersion -ne 1 -or $manifest.version -cne $AppVersion) {
    throw "update-manifest.json 版本不匹配：actual=$($manifest.version), expected=$AppVersion"
}
if ($manifest.PSObject.Properties['minMacShellVersion'] -and [string]$manifest.minMacShellVersion) {
    $macMin = ([string]$manifest.minMacShellVersion).Trim()
    if ($macMin -cnotmatch '^\d+\.\d+\.\d+(?:-[0-9A-Za-z.-]+)?(?:\+[0-9A-Za-z.-]+)?$') {
        throw "update-manifest.json 中 minMacShellVersion 格式非法：$macMin"
    }
}
if ($manifest.gitCommit -cne $headFullSha) {
    throw "签名清单对应提交 $($manifest.gitCommit)，当前 HEAD 为 $headFullSha，请重新打包"
}
if ($manifest.releasePageUrl -ine "https://github.com/$Repo/releases/tag/$TagName") {
    throw '签名清单中的发布仓库或标签与本次发布目标不一致'
}
$fullUri = $null
if (-not [Uri]::TryCreate([string]$manifest.fullPackageUrl, [UriKind]::Absolute, [ref]$fullUri) -or
    $fullUri.Scheme -ne 'https' -or $fullUri.UserInfo -or -not $fullUri.AbsolutePath.EndsWith("/$FullZipName")) {
    throw "签名清单的 fullPackageUrl 未指向全内置包 $FullZipName"
}

$UploadAssets = New-Object System.Collections.Generic.List[string]
$UploadAssets.Add($FullZipPath)
$expectedBundleName = "zeqi-update-$TagName.zip"
$expectedBundleEntries = @(
    'app/zeqi.jar',
    'app/template/zeqi.db',
    'LICENSE',
    'NOTICE',
    'THIRD_PARTY_NOTICES.md',
    'runtime/patchright-driver'
)
$compProps = @($manifest.components.PSObject.Properties)
if ($compProps.Count -ne 1 -or $compProps[0].Name -cne 'bundle') {
    throw '签名清单应仅包含单一 bundle 热更新组件（请使用新版 package-desktop.ps1 重新打包）'
}
$bundle = $manifest.components.bundle
if (-not $bundle -or $bundle.kind -cne 'zip-bundle' -or $bundle.target -cne '.' -or
    $bundle.asset -cne $expectedBundleName -or $bundle.sha256 -cnotmatch '^[0-9a-f]{64}$') {
    throw '签名清单中的 bundle 组件元数据无效'
}
$actualEntries = @($bundle.allowedEntries)
if (($actualEntries -join '|') -cne ($expectedBundleEntries -join '|')) {
    throw "bundle allowedEntries 与标准白名单不符：$($actualEntries -join ', ')"
}
$BundleAssetPath = Resolve-PackageOutputPath (Join-Path $AssetsDir $bundle.asset) $DistRoot
if (-not (Test-Path -LiteralPath $BundleAssetPath -PathType Leaf)) { throw "缺少热更新单包 $BundleAssetPath" }
$actualBundleSha = (Get-FileHash -LiteralPath $BundleAssetPath -Algorithm SHA256).Hash.ToLowerInvariant()
if ((Get-Item -LiteralPath $BundleAssetPath).Length -ne [long]$bundle.size -or $actualBundleSha -cne $bundle.sha256) {
    throw "热更新单包 ($($bundle.asset)) 大小或 SHA256 与清单不符"
}
$UploadAssets.Add($BundleAssetPath)
$UploadAssets.Add($ManifestPath)
$UploadAssets.Add($ManifestSigPath)

# 校验本地 SHA256SUMS 内容严格等于本次主包 + 热更新单包 + 模板库；同步准备面向用户的 Windows 主包单文件校验清单 SHA256SUMS-win-x64.txt
$ExpectedSums = [ordered]@{
    $TemplateName       = (Get-FileHash -LiteralPath $TemplatePath -Algorithm SHA256).Hash.ToLowerInvariant()
    $FullZipName        = (Get-FileHash -LiteralPath $FullZipPath -Algorithm SHA256).Hash.ToLowerInvariant()
    $expectedBundleName = $actualBundleSha
}
if ($manifest.fullPackageSha256 -cne $ExpectedSums[$FullZipName]) {
    throw '全内置压缩包与签名清单的 SHA256 不一致'
}
$ActualSums = [ordered]@{}
foreach ($line in (Get-Content -LiteralPath $ChecksumPath -Encoding UTF8)) {
    if (-not $line.Trim()) { continue }
    if ($line -match '^(?<hash>[a-f0-9]{64})\s+\*?(?<name>[^\\/:]+)$') {
        if ($ActualSums.Contains($Matches.name)) { throw "SHA256SUMS 重复列出 $($Matches.name)" }
        $ActualSums[$Matches.name] = $Matches.hash.ToLowerInvariant()
    } else {
        throw "SHA256SUMS 格式异常：$line"
    }
}
if ($ActualSums.Count -ne $ExpectedSums.Count) {
    throw "$ChecksumName 包含多余或缺失条目（当前：$($ActualSums.Keys -join ', ')；期望：$($ExpectedSums.Keys -join ', ')）"
}
foreach ($k in $ExpectedSums.Keys) {
    if (-not $ActualSums.Contains($k) -or $ActualSums[$k] -cne $ExpectedSums[$k]) {
        throw "$ChecksumName 中 $k 哈希不匹配"
    }
}
$WinReleaseChecksumName = 'SHA256SUMS-win-x64.txt'
$WinReleaseChecksumPath = Resolve-PackageOutputPath (Join-Path $AssetsDir $WinReleaseChecksumName) $DistRoot
$WinReleaseChecksumLine = "$($ExpectedSums[$FullZipName])  $FullZipName"
$UploadAssets.Add($WinReleaseChecksumPath)

# 同时检查主包与热更新包，包括 DryRun。诊断模式的默认值由 DiagnosticModeTest 覆盖。
& $JavaExe (Join-Path $RepoRoot 'scripts\CheckReleaseDiagnostics.java') $AppVersion $FullZipPath $BundleAssetPath
if ($LASTEXITCODE -ne 0) { throw '发布包诊断隔离检查失败，请检查构建版本、测试文件和本机诊断数据' }

Write-Host "  ✓ 全部 $($UploadAssets.Count) 个发布资产完整性、SHA256SUMS 与 Ed25519 签名校验通过：" -ForegroundColor Green
foreach ($f in $UploadAssets) {
    if (Test-Path -LiteralPath $f -PathType Leaf) {
        $mb = [math]::Round(((Get-Item -LiteralPath $f).Length / 1MB), 2)
        Write-Host ("    - {0,-44} ({1,7:N2} MB)" -f (Split-Path -Leaf $f), $mb) -ForegroundColor DarkGray
    } else {
        Write-Host ("    - {0,-44} (发布时生成 · {1} B)" -f (Split-Path -Leaf $f), ([System.Text.Encoding]::UTF8.GetByteCount($WinReleaseChecksumLine + "`n"))) -ForegroundColor DarkGray
    }
}

# 4. 生成标准化 Release Notes（极简用户视角：置顶直链 + 分组更新日志 + 版本差异链接，零系统 Emoji）
Write-Host "`n[4/5] 生成标准化 Release Notes..." -ForegroundColor Yellow
$FullZipMB = [math]::Round(((Get-Item -LiteralPath $FullZipPath).Length / 1MB), 1)
$NotesPath = Resolve-PackageOutputPath (Join-Path $DistRoot "release-notes-$TagName.md") $DistRoot
$compareBlock = ''
if ($Changelog.PrevVersion -and ($Changelog.Body -notmatch '/compare/')) {
    $compareBlock = "`n`n[完整版本差异](https://github.com/$Repo/compare/v$($Changelog.PrevVersion)...$TagName)"
}
$NotesContent = @"
**[下载 Windows 便携版：$FullZipName（约 $FullZipMB MB）](https://github.com/$Repo/releases/download/$TagName/$FullZipName)**

解压到不含中文和空格的目录后双击 ``ZeQi.exe`` 即可使用；老用户可直接在软件左下角版本号处一键在线更新。

## 更新内容

$($Changelog.Body)$compareBlock

> 其余附件中，``$expectedBundleName`` 与 ``update-manifest.json(.sig)`` 供应用内一键在线更新使用，``$WinReleaseChecksumName`` 为 Windows 安装包校验文件，普通用户无需手动下载。
"@
if ([string]::IsNullOrWhiteSpace($NotesContent)) { throw '生成的 Release Notes 为空' }
Write-Host '  Release Notes 内容和目标路径校验通过' -ForegroundColor Green

# 5. 检查 gh CLI 与执行发布
Write-Host "`n[5/5] 校验 GitHub CLI 与发布通道..." -ForegroundColor Yellow
$GhExe = Resolve-GhExe
Write-Host "  gh CLI : $GhExe" -ForegroundColor DarkGray

if ($DryRun) {
    Write-Host "`n[Dry-Run 完成] 以上检查全部通过，未执行 git push、gh release create 或云端 workflow 触发。" -ForegroundColor Green
    if ($WillTriggerMacOS) {
        Write-Host "正式执行时将在创建 Draft 草稿后自动触发 package-macos.yml ($MacArchDesc)，云端冒烟通过后直传 .dmg 至本草稿。" -ForegroundColor DarkCyan
    }
    Write-Host "确认无误后执行以下命令创建 Draft 草稿并等待云端 macOS 自动补传完成：" -ForegroundColor Cyan
    Write-Host "  .\scripts\publish-release.ps1 -WatchMacOS" -ForegroundColor White
    exit 0
}

$authRes = Invoke-WithNetworkRetry -ActionLabel '校验 GitHub CLI 登录态' -MaxAttempts 4 -BackoffSeconds @(3, 6, 12) -IncludeGhAuthBlip -Action {
    Invoke-ExternalRaw $GhExe @('auth', 'status')
}
if ($authRes.ExitCode -ne 0) {
    throw "GitHub CLI 未登录或网络不可达（已自动重试）：$($authRes.Output)`n请检查代理或执行 gh auth login"
}

# 检查是否已存在同版本 Release：正式版严禁覆盖；不完整草稿自动断点续传，完整草稿需显式 -ResumeDraft
$existingReleaseInfo = Get-RemoteReleaseInfo -GhExePath $GhExe -TargetTag $TagName -TargetRepo $Repo
$resumingExistingDraft = $false
$existingAssetNames = @()
if ($null -ne $existingReleaseInfo) {
    if (-not $existingReleaseInfo.isDraft) {
        throw "远端仓库 $Repo 已存在正式 Release $TagName ($($existingReleaseInfo.url))，严禁覆盖；请升级版本号后再发版"
    }
    if ($Publish) {
        throw "远端仓库 $Repo 已存在 Draft 草稿 $TagName ($($existingReleaseInfo.url))，-Publish 模式下禁止覆盖，请先在 GitHub 核对或手动删除草稿"
    }
    $existingAssetNames = @($existingReleaseInfo.assets | ForEach-Object { [string]$_.name })
    $expectedWinNames = @($UploadAssets | ForEach-Object { Split-Path -Leaf $_ })
    $missingWinNames = @($expectedWinNames | Where-Object { $existingAssetNames -notcontains $_ })
    if ($missingWinNames.Count -gt 0) {
        Write-Warning "检测到同版本未完成 Draft 草稿 $TagName（缺少 Windows 资产：$($missingWinNames -join ', ')），自动启用断点续传模式补齐草稿与资产。"
        $resumingExistingDraft = $true
    } elseif ($ResumeDraft) {
        Write-Warning "已启用 -ResumeDraft：将原地更新 Draft 草稿 $TagName 正文并覆写全部 Windows 资产。"
        $resumingExistingDraft = $true
    } else {
        throw "远端仓库 $Repo 已存在包含全部 Windows 资产的 Draft 草稿 $TagName ($($existingReleaseInfo.url))，为防误覆盖已中止；如需原地刷新请附加 -ResumeDraft，或先在 GitHub 删除旧草稿"
    }
}

$currentCommit = git -C $RepoRoot rev-parse --verify HEAD
if ($LASTEXITCODE -ne 0 -or $currentCommit -cne $headFullSha) { throw '预检期间 HEAD 已变化，请重新预检' }
Assert-OriginRepo $Repo
$localTagExists = Test-LocalTag $TagRef $headFullSha
$remoteBranchSynced = Test-RemoteBranchAtCommit -BranchName $branch -Commit $headFullSha
$remoteTagExists = Test-RemoteTag $TagRef $headFullSha
if ($SkipPush -and -not $remoteTagExists) { throw "启用 -SkipPush 时，远端必须已有对应提交的 $TagName" }

Assert-NoReparsePoint $NotesPath
[System.IO.File]::WriteAllText($NotesPath, $NotesContent + [Environment]::NewLine, [System.Text.UTF8Encoding]::new($false))
Write-Host "  已生成 Release Notes：$NotesPath" -ForegroundColor Green

Assert-NoReparsePoint $WinReleaseChecksumPath
[System.IO.File]::WriteAllText($WinReleaseChecksumPath, $WinReleaseChecksumLine + "`n", [System.Text.UTF8Encoding]::new($false))
Write-Host "  已生成 Windows 校验文件：$WinReleaseChecksumPath" -ForegroundColor Green

if (-not $SkipPush) {
    if ($remoteBranchSynced -and $remoteTagExists) {
        Write-Host "  ✓ 远端 origin/$branch 与标签 $TagName 均已指向 $headFullSha，自动跳过重复 git push" -ForegroundColor Green
    } else {
        $refspecs = New-Object System.Collections.Generic.List[string]
        if (-not $remoteBranchSynced) {
            $refspecs.Add("${headFullSha}:refs/heads/$branch")
        }
        if (-not $remoteTagExists) {
            if (-not $localTagExists) {
                git -C $RepoRoot tag -a $TagName $headFullSha -m "Release $TagName"
                if ($LASTEXITCODE -ne 0) { throw "创建本地标签 $TagName 失败" }
            }
            $refspecs.Add("${TagRef}:$TagRef")
        }
        $pushArgs = @('-C', $RepoRoot, 'push', '--atomic', 'origin') + @($refspecs)
        $pushRes = Invoke-WithNetworkRetry -ActionLabel "原子推送 $branch 与 $TagName" -MaxAttempts 5 -BackoffSeconds @(3, 6, 12, 24) -Action {
            Invoke-ExternalRaw 'git' $pushArgs
        }
        if ($pushRes.ExitCode -ne 0) {
            # 若最后一次在服务端已落盘但代理断连，做一次远端实态复核
            $postBranchOk = Test-RemoteBranchAtCommit -BranchName $branch -Commit $headFullSha
            $postTagOk = Test-RemoteTag $TagRef $headFullSha
            if (-not ($postBranchOk -and $postTagOk)) {
                throw "原子推送分支与标签失败（已自动重试）：$($pushRes.Output)"
            }
            Write-Host "  ✓ 远端复核确认 origin/$branch 与 $TagName 已落盘" -ForegroundColor Green
        }
    }
}
if (-not (Test-RemoteTag $TagRef $headFullSha)) { throw "远端缺少已验证的标签 $TagName" }

# 分两阶段创建/更新草稿并逐个上传资产（--clobber + 指数退避重试），防大文件传输因代理瞬断导致半残草稿
if ($resumingExistingDraft) {
    Write-Host "`n正在更新既有 Draft 草稿正文与标题 ($TagName)..." -ForegroundColor Yellow
    $editRes = Invoke-WithNetworkRetry -ActionLabel "更新 Draft 草稿 $TagName 正文" -MaxAttempts 4 -BackoffSeconds @(3, 6, 12) -Action {
        Invoke-ExternalRaw $GhExe @('release', 'edit', $TagName, '--repo', $Repo, '--title', $TagName, '--notes-file', $NotesPath)
    }
    if ($editRes.ExitCode -ne 0) {
        throw "更新 Draft 草稿正文失败（已自动重试）：$($editRes.Output)"
    }
} else {
    Write-Host "`n正在创建空 Draft 草稿 Release ($TagName)..." -ForegroundColor Yellow
    $createArgs = @(
        'release', 'create', $TagName,
        '--repo', $Repo,
        '--verify-tag',
        '--title', $TagName,
        '--notes-file', $NotesPath,
        '--draft'
    )
    $createRes = Invoke-WithNetworkRetry -ActionLabel "创建 Draft 草稿 $TagName" -MaxAttempts 4 -BackoffSeconds @(3, 6, 12) -Action {
        $r = Invoke-ExternalRaw $GhExe $createArgs
        if ($r.ExitCode -ne 0) {
            # 防止首轮已在服务端创建成功但返回 EOF 时重复报错
            $check = Invoke-ExternalRaw $GhExe @('release', 'view', $TagName, '--repo', $Repo, '--json', 'isDraft')
            if ($check.ExitCode -eq 0) {
                $info = $check.Stdout | ConvertFrom-Json
                if ($info.isDraft) {
                    return [pscustomobject]@{ ExitCode = 0; StdoutLines = @(); StderrLines = @(); Stdout = ''; Stderr = ''; Output = '' }
                }
            }
        }
        return $r
    }
    if ($createRes.ExitCode -ne 0) {
        throw "创建 Draft 草稿 Release 失败（已自动重试）：$($createRes.Output)"
    }
}

Write-Host "`n正在逐个上传 $($UploadAssets.Count) 个 Windows 标准资产（内置 --clobber 与断线自动重试）..." -ForegroundColor Yellow
$assetIndex = 0
foreach ($asset in $UploadAssets) {
    $assetIndex++
    $leaf = Split-Path -Leaf $asset
    $mb = [math]::Round(((Get-Item -LiteralPath $asset).Length / 1MB), 2)
    Write-Host ("  [{0}/{1}] 上传 {2} ({3:N2} MB)..." -f $assetIndex, $UploadAssets.Count, $leaf, $mb) -ForegroundColor DarkCyan
    $upRes = Invoke-WithNetworkRetry -ActionLabel "上传资产 $leaf" -MaxAttempts 5 -BackoffSeconds @(5, 10, 20, 30) -Action {
        Invoke-ExternalRaw $GhExe @('release', 'upload', $TagName, $asset, '--repo', $Repo, '--clobber')
    }
    if ($upRes.ExitCode -ne 0) {
        throw "上传发布资产 $leaf 失败（已自动重试）：$($upRes.Output)"
    }
}

if ($Publish) {
    Write-Host "`n正在将完整草稿切换为正式发布状态 ($TagName)..." -ForegroundColor Yellow
    $pubRes = Invoke-WithNetworkRetry -ActionLabel "正式发布 $TagName" -MaxAttempts 4 -BackoffSeconds @(3, 6, 12) -Action {
        Invoke-ExternalRaw $GhExe @('release', 'edit', $TagName, '--repo', $Repo, '--draft=false')
    }
    if ($pubRes.ExitCode -ne 0) {
        throw "切换为正式发布状态失败（已自动重试）：$($pubRes.Output)"
    }
}

$draftInfoAfterWin = Get-RemoteReleaseInfo -GhExePath $GhExe -TargetTag $TagName -TargetRepo $Repo
$draftUrl = if ($draftInfoAfterWin -and $draftInfoAfterWin.url) { $draftInfoAfterWin.url } else { "https://github.com/$Repo/releases" }
Write-Host "`n✓ GitHub Release $TagName Windows 资产上传完成！" -ForegroundColor Green
Write-Host "  草稿链接：$draftUrl" -ForegroundColor Cyan

if ($WillTriggerMacOS) {
    $expectedMacAssets = New-Object System.Collections.Generic.List[string]
    $expectedMacAssets.Add("ZeQi-$TagName-mac-arm64.dmg")
    $expectedMacAssets.Add('SHA256SUMS-mac-arm64.txt')
    if ($BuildMacIntel) {
        $expectedMacAssets.Add("ZeQi-$TagName-mac-x64.dmg")
        $expectedMacAssets.Add('SHA256SUMS-mac-x64.txt')
    }
    $currentDraftAssetNames = if ($draftInfoAfterWin -and $draftInfoAfterWin.assets) {
        @($draftInfoAfterWin.assets | ForEach-Object { [string]$_.name })
    } else { @() }
    $missingMacAssets = @($expectedMacAssets | Where-Object { $currentDraftAssetNames -notcontains $_ })

    if ($resumingExistingDraft -and $missingMacAssets.Count -eq 0) {
        Write-Host "`n✓ 现有草稿已包含全部预期 macOS 资产（$($expectedMacAssets -join ', ')），无需重复触发云端打包。" -ForegroundColor Green
    } else {
        Write-Host "`n正在自动触发云端 macOS 预览版打包工作流 (package-macos.yml, $MacArchDesc)..." -ForegroundColor Yellow
        $dispatchUtc = [DateTime]::UtcNow.AddSeconds(-15)
        $wfArgs = @(
            'workflow', 'run', 'package-macos.yml',
            '--repo', $Repo,
            '--ref', $TagName,
            '-f', "attach_draft_tag=$TagName"
        )
        if ($BuildMacIntel) {
            $wfArgs += @('-f', 'build_intel=true')
        }
        if ($ResolvedMacTplVersion) {
            $wfArgs += @('-f', "template_release_version=$ResolvedMacTplVersion")
        }
        $wfRes = Invoke-WithNetworkRetry -ActionLabel '触发云端 package-macos.yml' -MaxAttempts 4 -BackoffSeconds @(3, 6, 12) -Action {
            Invoke-ExternalRaw $GhExe $wfArgs
        }
        if ($wfRes.ExitCode -eq 0) {
            Write-Host "✓ 已触发云端 macOS 打包（https://github.com/$Repo/actions/workflows/package-macos.yml）" -ForegroundColor Green
            Write-Host "  云端通过 codesign 与自动冒烟后，将直接把 .dmg 与校验文件上传至 $TagName 草稿并补全正文（无需本机中转）。" -ForegroundColor Cyan

            if ($WatchMacOS) {
                Write-Host "`n正在自动等待云端 macOS 打包与草稿补传完成（最长等待 $WatchTimeoutMinutes 分钟，内置断线自动重连）..." -ForegroundColor Yellow
                $watchDeadline = [DateTime]::UtcNow.AddMinutes([Math]::Max(5, $WatchTimeoutMinutes))
                $runId = $null
                $runUrl = $null

                # 最多等待 120 秒定位刚刚派发的 workflow_dispatch 运行 ID
                $locateDeadline = [DateTime]::UtcNow.AddSeconds(120)
                while ([DateTime]::UtcNow -lt $locateDeadline) {
                    Start-Sleep -Seconds 6
                    $listRes = Invoke-WithNetworkRetry -ActionLabel '查找刚派发的 macOS Actions Run' -MaxAttempts 3 -BackoffSeconds @(3, 6) -Action {
                        Invoke-ExternalRaw $GhExe @(
                            'run', 'list',
                            '--workflow', 'package-macos.yml',
                            '--repo', $Repo,
                            '--event', 'workflow_dispatch',
                            '--limit', '8',
                            '--json', 'databaseId,status,conclusion,createdAt,url,headSha,headBranch'
                        )
                    }
                    if ($listRes.ExitCode -eq 0 -and $listRes.Stdout) {
                        $runs = @($listRes.Stdout | ConvertFrom-Json)
                        foreach ($r in $runs) {
                            $createdUtc = [DateTime]::Parse([string]$r.createdAt, $null, [System.Globalization.DateTimeStyles]::RoundtripKind).ToUniversalTime()
                            $shaMatches = (-not $r.headSha) -or ($r.headSha -ceq $headFullSha)
                            $refMatches = ($r.headBranch -ceq $TagName) -or $shaMatches
                            if ($createdUtc -ge $dispatchUtc -and $refMatches) {
                                $runId = [string]$r.databaseId
                                $runUrl = [string]$r.url
                                break
                            }
                        }
                        if ($runId) { break }
                    }
                }

                if (-not $runId) {
                    throw "已触发 package-macos.yml，但在 120 秒内未能定位运行实例；Windows 草稿已就绪 ($draftUrl)，请查看 https://github.com/$Repo/actions/workflows/package-macos.yml"
                }

                Write-Host "  已锁定云端运行 #$runId : $runUrl" -ForegroundColor Cyan
                $watchStart = [DateTime]::UtcNow
                $lastSummaryLine = ''
                $completedRun = $null

                while ([DateTime]::UtcNow -lt $watchDeadline) {
                    $viewRes = Invoke-WithNetworkRetry -ActionLabel "查询云端 Run #$runId 状态" -MaxAttempts 3 -BackoffSeconds @(4, 8) -Action {
                        Invoke-ExternalRaw $GhExe @('run', 'view', $runId, '--repo', $Repo, '--json', 'status,conclusion,url,jobs')
                    }
                    if ($viewRes.ExitCode -eq 0 -and $viewRes.Stdout) {
                        $runObj = $viewRes.Stdout | ConvertFrom-Json
                        $elapsed = [DateTime]::UtcNow - $watchStart
                        $elapsedStr = '{0:00}:{1:00}' -f [int][Math]::Floor($elapsed.TotalMinutes), $elapsed.Seconds
                        $jobParts = @()
                        foreach ($j in @($runObj.jobs)) {
                            $jState = if ($j.conclusion) { "$($j.status)/$($j.conclusion)" } else { "$($j.status)" }
                            $jobParts += "$($j.name): $jState"
                        }
                        $summaryLine = "[$elapsedStr] Run #$runId ($($runObj.status)) | $($jobParts -join ' ; ')"
                        if ($summaryLine -cne $lastSummaryLine) {
                            Write-Host "  $summaryLine" -ForegroundColor DarkGray
                            $lastSummaryLine = $summaryLine
                        }
                        if ($runObj.status -ceq 'completed') {
                            $completedRun = $runObj
                            break
                        }
                    } else {
                        Write-Warning "查询 Run #$runId 遇网络波动，20 秒后继续重连..."
                    }
                    Start-Sleep -Seconds 20
                }

                if (-not $completedRun) {
                    throw "等待云端 macOS 打包超时（已超过 $WatchTimeoutMinutes 分钟），Windows 草稿已就绪 ($draftUrl)，请继续关注：$runUrl"
                }
                if ($completedRun.conclusion -cne 'success') {
                    $failedJobs = @($completedRun.jobs | Where-Object { $_.conclusion -and $_.conclusion -cne 'success' -and $_.conclusion -cne 'skipped' } | ForEach-Object { "$($_.name) ($($_.conclusion))" })
                    throw "云端 macOS 打包工作流失败（conclusion=$($completedRun.conclusion)，失败作业：$($failedJobs -join ', ')）；Windows 草稿已安全保留 ($draftUrl)，请查看日志：$runUrl"
                }

                # 校验云端 macOS 资产已实际挂载到 Draft 草稿
                $finalDraft = Get-RemoteReleaseInfo -GhExePath $GhExe -TargetTag $TagName -TargetRepo $Repo
                $finalNames = if ($finalDraft -and $finalDraft.assets) { @($finalDraft.assets | ForEach-Object { [string]$_.name }) } else { @() }
                $stillMissingMac = @($expectedMacAssets | Where-Object { $finalNames -notcontains $_ })
                if ($stillMissingMac.Count -gt 0) {
                    throw "云端 Run #$runId 显示成功，但草稿中仍缺少 macOS 资产：$($stillMissingMac -join ', ')；请核查 $runUrl 与 $draftUrl"
                }

                Write-Host "`n✓ 云端 macOS 打包、codesign 校验、自动冒烟与草稿直传全部转绿！" -ForegroundColor Green
                Write-Host "  最终 Draft 资产列表（共 $($finalNames.Count) 项）：" -ForegroundColor Green
                foreach ($a in @($finalDraft.assets)) {
                    $amb = [math]::Round(([double]$a.size / 1MB), 2)
                    Write-Host ("    - {0,-44} ({1,7:N2} MB)" -f $a.name, $amb) -ForegroundColor DarkGray
                }
            }
        } else {
            Write-Warning "自动触发 package-macos.yml 失败（已自动重试），Windows 草稿已安全创建。可手动补跑："
            Write-Host "  gh workflow run package-macos.yml --repo $Repo --ref $TagName -f attach_draft_tag=$TagName" -ForegroundColor White
            if ($WatchMacOS) {
                throw "已开启 -WatchMacOS 但触发 package-macos.yml 失败（Windows 草稿已就绪：$draftUrl）：$($wfRes.Output)"
            }
        }
    }
}
if (-not $Publish) {
    Write-Host "`n  当前为 Draft 草稿状态，打开以下链接核对无误后点击「Publish release」即可正式上线：" -ForegroundColor Cyan
    Write-Host "  $draftUrl" -ForegroundColor White
}
