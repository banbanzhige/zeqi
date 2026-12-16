# Start the local application with its Java and database prerequisites.
param(
    [switch]$RebuildFrontend,
    [switch]$EnablePresence,
    [Parameter(ValueFromRemainingArguments = $true)]
    [string[]]$GradleArgs
)

$ErrorActionPreference = 'Stop'
Set-Location $PSScriptRoot

if (-not $env:JAVA_HOME -or -not (Test-Path "$env:JAVA_HOME/bin/java.exe")) {
    $jdkCandidates = @(
        (Join-Path $PSScriptRoot '..\.tools\jdk21'),
        "$env:USERPROFILE\.gradle\jdks"
    )
    $jdk = $null
    foreach ($dir in $jdkCandidates) {
        if (Test-Path $dir) {
            $jdk = Get-ChildItem $dir -Directory -ErrorAction SilentlyContinue |
                Where-Object { Test-Path "$($_.FullName)/bin/java.exe" } | Select-Object -First 1
            if ($jdk) { break }
        }
    }
    if (-not $jdk) { throw 'Please install JDK 21 and configure JAVA_HOME.' }
    $env:JAVA_HOME = $jdk.FullName
}
$env:Path = "$env:JAVA_HOME/bin;$env:Path"
$env:SERVER_ADDRESS = '127.0.0.1'
if ($env:JAVA_TOOL_OPTIONS -notmatch 'jdk.net.unixdomain.tmpdir') {
    $env:JAVA_TOOL_OPTIONS = "$env:JAVA_TOOL_OPTIONS -Djdk.net.unixdomain.tmpdir=$env:SystemRoot\Temp".Trim()
}
if (-not (Test-Path 'db/zeqi.db')) {
    throw 'Missing db/zeqi.db. Download zeqi.db.template from Releases and rename it; see README.'
}

function Test-LoopbackPortFree {
    param([int]$Port)
    if ($Port -le 0 -or $Port -gt 65535) { return $false }
    $client = $null
    try {
        $client = New-Object System.Net.Sockets.TcpClient
        $ar = $client.BeginConnect('127.0.0.1', $Port, $null, $null)
        if ($ar.AsyncWaitHandle.WaitOne(80)) {
            $client.EndConnect($ar)
            return $false
        }
    } catch {
        # Connect refused or failed -> proceed to bind check
    } finally {
        if ($client) { $client.Dispose() }
    }

    $listener = $null
    try {
        $listener = New-Object System.Net.Sockets.TcpListener([System.Net.IPAddress]::Loopback, $Port)
        $listener.Server.ExclusiveAddressUse = $true
        $listener.Start()
        return $true
    } catch {
        return $false
    } finally {
        if ($listener) { $listener.Stop() }
    }
}

function Test-ZeQiRunningOnPort {
    param([int]$Port)
    try {
        $ProgressPreference = 'SilentlyContinue'
        $resp = Invoke-WebRequest -Uri "http://127.0.0.1:$Port/api/health" -TimeoutSec 2 -UseBasicParsing -ErrorAction Stop
        if ($resp.StatusCode -eq 200 `
            -and $resp.Content -match '"service"\s*:\s*"ZeQi"' `
            -and $resp.Content -match '"status"\s*:\s*"(UP|DEGRADED|HEALTHY)"') {
            return $true
        }
    } catch {
        return $false
    }
    return $false
}

function Stop-IfExistingZeQiOnPort {
    param([int]$Port)
    if (Test-ZeQiRunningOnPort -Port $Port) {
        Write-Host ""
        Write-Host "[择栖] 检测到 127.0.0.1:$Port 上已有择栖实例正在运行（可能最小化在右下角系统托盘，或已启动 ZeQi.exe）。" -ForegroundColor Yellow
        Write-Host "[择栖] 为避免多个实例同时写入同一个 SQLite 数据库，已中止本次重复启动。" -ForegroundColor Yellow
        Write-Host "[择栖] 请直接使用现有窗口 / 访问 http://127.0.0.1:$Port/ ，或先从托盘右键「退出择栖」后再启动。" -ForegroundColor Cyan
        exit 1
    }
}

$preferredPort = 9527
if ($env:SERVER_PORT -and ($env:SERVER_PORT -match '^\d+$')) {
    $preferredPort = [int]$env:SERVER_PORT
}

if (-not (Test-LoopbackPortFree -Port $preferredPort)) {
    Stop-IfExistingZeQiOnPort -Port $preferredPort

    $selectedPort = $null
    foreach ($candidate in @(19527, 29527, 39527)) {
        if ($candidate -eq $preferredPort) { continue }
        if (Test-LoopbackPortFree -Port $candidate) {
            if (-not $selectedPort) {
                $selectedPort = $candidate
            }
        } else {
            Stop-IfExistingZeQiOnPort -Port $candidate
        }
    }
    if (-not $selectedPort) {
        $ephemeral = New-Object System.Net.Sockets.TcpListener([System.Net.IPAddress]::Loopback, 0)
        $ephemeral.Start()
        $selectedPort = $ephemeral.LocalEndpoint.Port
        $ephemeral.Stop()
    }
    $env:SERVER_PORT = "$selectedPort"
    Write-Host "[择栖] 首选端口 $preferredPort 已被其他程序占用，已自动切换至空闲端口 $selectedPort 启动。" -ForegroundColor Green
} else {
    foreach ($candidate in @(19527, 29527, 39527)) {
        if ($candidate -ne $preferredPort -and -not (Test-LoopbackPortFree -Port $candidate)) {
            Stop-IfExistingZeQiOnPort -Port $candidate
        }
    }
    $env:SERVER_PORT = "$preferredPort"
}

function Get-NewestWriteTimeUtc {
    param([string[]]$Paths)
    $latest = [DateTime]::MinValue
    foreach ($p in $Paths) {
        if (-not (Test-Path $p)) { continue }
        $item = Get-Item $p -ErrorAction SilentlyContinue
        if (-not $item) { continue }
        if ($item.PSIsContainer) {
            $child = Get-ChildItem $p -File -Recurse -ErrorAction SilentlyContinue |
                Sort-Object LastWriteTimeUtc -Descending | Select-Object -First 1
            if ($child -and $child.LastWriteTimeUtc -gt $latest) {
                $latest = $child.LastWriteTimeUtc
            }
        } elseif ($item.LastWriteTimeUtc -gt $latest) {
            $latest = $item.LastWriteTimeUtc
        }
    }
    return $latest
}

function Sync-FrontendDistIfNeeded {
    $frontDir = Join-Path $PSScriptRoot 'front'
    if (-not (Test-Path $frontDir)) { return $false }

    $distIndex = Join-Path $PSScriptRoot 'src\main\resources\dist\index.html'
    $outIndex = Join-Path $frontDir 'out\index.html'
    $sourcePaths = @(
        (Join-Path $frontDir 'app'),
        (Join-Path $frontDir 'components'),
        (Join-Path $frontDir 'lib'),
        (Join-Path $frontDir 'public'),
        (Join-Path $frontDir 'scripts'),
        (Join-Path $frontDir 'package.json'),
        (Join-Path $frontDir 'next.config.ts'),
        (Join-Path $frontDir 'next.config.mjs'),
        (Join-Path $frontDir 'next.config.js'),
        (Join-Path $frontDir 'tailwind.config.ts'),
        (Join-Path $frontDir 'tailwind.config.js'),
        (Join-Path $frontDir 'postcss.config.mjs'),
        (Join-Path $frontDir 'postcss.config.js'),
        (Join-Path $frontDir 'tsconfig.json')
    )
    $latestSource = Get-NewestWriteTimeUtc -Paths $sourcePaths
    $distTime = if (Test-Path $distIndex) { (Get-Item $distIndex).LastWriteTimeUtc } else { [DateTime]::MinValue }
    $outTime = if (Test-Path $outIndex) { (Get-Item $outIndex).LastWriteTimeUtc } else { [DateTime]::MinValue }

    if ($RebuildFrontend) {
        Write-Host '[择栖] 已指定 -RebuildFrontend，将在启动前重建管理页面。' -ForegroundColor Cyan
        return $true
    }
    if (-not (Test-Path $distIndex)) {
        return $false
    }
    if ($latestSource -le $distTime -and $outTime -le $distTime) {
        return $false
    }

    if ((Test-Path $outIndex) -and $outTime -ge $latestSource -and $outTime -gt $distTime) {
        $nodeCmd = Get-Command node -ErrorAction SilentlyContinue
        if ($nodeCmd) {
            Write-Host '[择栖] 检测到 front/out 已为最新构建，正在快速同步至 src/main/resources/dist ...' -ForegroundColor Cyan
            Push-Location $frontDir
            try {
                & $nodeCmd.Source 'scripts/copy-dist.mjs' | Out-Host
                if ($LASTEXITCODE -eq 0) {
                    return $false
                }
            } finally {
                Pop-Location
            }
        }
    }

    Write-Host '[择栖] 检测到 front/ 前端源码较上次打包有更新，将自动重建管理页面...' -ForegroundColor Cyan
    return $true
}

if ($EnablePresence) {
    $env:ZEQI_PRESENCE_ALLOW_IN_DEV = 'true'
    Write-Host '[择栖] 已开启开发态在线状态上报（ZEQI_PRESENCE_ALLOW_IN_DEV=true）。' -ForegroundColor Cyan
}

$extraGradleArgs = @()
if ($GradleArgs) {
    $extraGradleArgs += $GradleArgs
}
$hasRebuildProp = $extraGradleArgs | Where-Object { $_ -like '-PrebuildFrontend*' }
if (-not $hasRebuildProp -and (Sync-FrontendDistIfNeeded)) {
    $extraGradleArgs += '-PrebuildFrontend'
}

& ./gradlew.bat bootRun @extraGradleArgs
exit $LASTEXITCODE
