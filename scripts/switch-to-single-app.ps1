[CmdletBinding(SupportsShouldProcess)]
param([switch]$Json)
$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = New-Object System.Text.UTF8Encoding($false)
. "$PSScriptRoot\windows-common.ps1"
$dir = Join-Path (Split-Path $PSScriptRoot) 'Apollo\config'
$result = [ordered]@{ ok=$false; whatIf=[bool]$WhatIfPreference; service='Missing'; startType=$null; configDir=$dir; changed=$false; backup=$null; message='' }
try {
    $svc = Get-Service -Name ApolloService -ErrorAction SilentlyContinue
    if ($svc) {
        $result.service = [string]$svc.Status
        $result.startType = [string]$svc.StartType
    }
    $principal = [Security.Principal.WindowsPrincipal]::new([Security.Principal.WindowsIdentity]::GetCurrent())
    $admin = $principal.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)
    if ($WhatIfPreference) {
        $result.message = '仅预览。切换时将停止 ApolloService（如存在）并设为手动启动，隐藏引擎托盘。未作任何更改。'
        if ($svc -and !$admin) { $result.message += '实际切换需要管理员权限。' }
        if (!(Test-Path -LiteralPath $dir -PathType Container)) { $result.message += '未找到本地 Apollo 配置目录。' }
    } elseif (!(Test-Path -LiteralPath $dir -PathType Container)) {
        throw '未找到本地 Apollo 配置目录。'
    } elseif ($svc -and !$admin) {
        throw '需要管理员权限。请用管理员 PowerShell 重新运行。'
    } elseif ($PSCmdlet.ShouldProcess($dir,'停止 ApolloService 并设为手动启动，隐藏引擎托盘')) {
        $patch = Update-ApolloNvencConfig -ConfigDir $dir -TrayOnly
        $result.changed = $patch.changed
        $result.backup = $patch.backup
        if ($svc) {
            if ($svc.StartType -ne 'Manual') {
                Set-Service -Name ApolloService -StartupType Manual
                $result.changed = $true
            }
            if ($svc.Status -ne 'Stopped') {
                Stop-Service -Name ApolloService
                $result.changed = $true
            }
            $svc = Get-Service -Name ApolloService
            $result.service = [string]$svc.Status
            $result.startType = [string]$svc.StartType
            if ($svc.Status -ne 'Stopped' -or $svc.StartType -ne 'Manual') { throw '服务状态未切换完成。' }
        }
        $credDir = Join-Path $dir 'credentials'
        if (Test-Path -LiteralPath $credDir -PathType Container) {
            $user = [Security.Principal.WindowsIdentity]::GetCurrent().Name
            & icacls.exe $credDir /grant "${user}:(OI)(CI)F" /T /Q | Out-Null
            if ($LASTEXITCODE -ne 0) { throw '无法为当前用户授权 credentials 证书目录。' }
            $result.changed = $true
        }
        $result.message = '切换完成。请退出并重新打开 Game Connector。'
    } else { $result.message = '已取消。' }
    $result.ok = $true
} catch { $result.message = $_.Exception.Message }
if ($Json) { $result | ConvertTo-Json -Compress }
else { [pscustomobject]$result | Format-List }
if (!$result.ok) { exit 1 }
