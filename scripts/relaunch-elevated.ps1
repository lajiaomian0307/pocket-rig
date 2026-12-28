[CmdletBinding(SupportsShouldProcess)]
param([switch]$Json)
$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = New-Object System.Text.UTF8Encoding($false)

$repoRoot = Split-Path -Parent $PSScriptRoot
$packaged = (Split-Path $repoRoot -Leaf) -eq 'app-assets' -and
    (Split-Path (Split-Path $repoRoot -Parent) -Leaf) -eq 'resources'
$desktopAppDir = Join-Path $repoRoot 'pc-hub\desktop'
$electronExe = Join-Path $repoRoot 'pc-hub\node_modules\electron\dist\electron.exe'
if (!(Test-Path -LiteralPath $electronExe -PathType Leaf)) {
    $pathTxt = Join-Path $repoRoot 'pc-hub\node_modules\electron\path.txt'
    if (Test-Path -LiteralPath $pathTxt -PathType Leaf) {
        $rel = (Get-Content -LiteralPath $pathTxt -Raw).Trim()
        if ($rel) { $electronExe = Join-Path $repoRoot "pc-hub\node_modules\electron\dist\$rel" }
    }
}
if ($packaged) {
    $desktopAppDir = Split-Path (Split-Path $repoRoot -Parent) -Parent
    $electronExe = Join-Path $desktopAppDir 'PocketRig.exe'
}

$principal = [Security.Principal.WindowsPrincipal]::new([Security.Principal.WindowsIdentity]::GetCurrent())
$admin = $principal.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)

$result = [ordered]@{
    ok              = $false
    whatIf          = [bool]$WhatIfPreference
    alreadyElevated = [bool]$admin
    targetPath      = $electronExe
    workingDir      = $desktopAppDir
    launched        = $false
    message         = ''
}

try {
    if ($WhatIfPreference) {
        $result.ok = $true
        $result.message = if ($admin) {
            '仅预览。当前已具备管理员权限，无需提权，执行时将直接重启 Game Connector。'
        } else {
            '仅预览。执行时将请求 Windows UAC 管理员授权，优雅退出旧实例并以管理员权限重启 Game Connector（激活 SudoVDA 独立虚拟屏拓扑切换 API）。'
        }
    } elseif (!(Test-Path -LiteralPath $electronExe -PathType Leaf)) {
        throw "未找到 Electron 运行时：$electronExe，请先在 pc-hub 目录执行 npm ci 与 npm run build。"
    } elseif (!$admin) {
        if ($PSCmdlet.ShouldProcess($electronExe, '通过 Windows UAC 提权重启 Game Connector')) {
            $argLine = "-NoProfile -ExecutionPolicy Bypass -File `"$PSCommandPath`""
            $proc = Start-Process -FilePath 'powershell.exe' -ArgumentList $argLine -Verb RunAs -WorkingDirectory $repoRoot -PassThru
            $result.ok = $true
            $result.launched = [bool]$proc
            $result.message = '已发起管理员提权重启请求，请在 Windows UAC 弹窗中点击「是」。'
        } else {
            $result.ok = $true
            $result.message = '已取消提权重启。'
        }
    } elseif ($PSCmdlet.ShouldProcess($electronExe, '优雅关闭非提权实例并以管理员身份启动 Game Connector')) {
        $exeName = if ($packaged) { 'PocketRig.exe' } else { 'electron.exe' }
        $existing = @(Get-CimInstance Win32_Process -Filter "Name = '$exeName'" -ErrorAction SilentlyContinue |
            Where-Object {
                $_.ExecutablePath -and
                [string]::Equals($_.ExecutablePath, $electronExe, [StringComparison]::OrdinalIgnoreCase) -and
                $_.CommandLine -notmatch '--type=' -and
                (!$packaged -or $_.CommandLine -notmatch '[\\/]backend[\\/]dist[\\/]server\.js')
            })
        foreach ($item in $existing) {
            try {
                $p = Get-Process -Id $item.ProcessId -ErrorAction SilentlyContinue
                if ($p) {
                    $null = $p.CloseMainWindow()
                    if (!$p.WaitForExit(4500)) { Stop-Process -Id $p.Id -Force -ErrorAction SilentlyContinue }
                }
            } catch {}
        }
        Start-Sleep -Milliseconds 350
        $launchArgs = @{ FilePath=$electronExe; WorkingDirectory=$desktopAppDir; PassThru=$true }
        if (!$packaged) { $launchArgs.ArgumentList = '.' }
        $started = Start-Process @launchArgs
        $result.ok = $true
        $result.launched = [bool]$started
        $result.message = '已使用管理员权限启动 Game Connector，SudoVDA 独立虚拟屏隔离已解锁。'
    }
} catch {
    $result.message = $_.Exception.Message
}

if ($Json) { $result | ConvertTo-Json -Compress }
else { [pscustomobject]$result | Format-List }
if (!$result.ok) { exit 1 }
