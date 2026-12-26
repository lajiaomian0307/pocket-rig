[CmdletBinding(SupportsShouldProcess)]
param(
    [ValidateRange(1,65535)][int]$Port = 19527,
    [string]$ConfigDir = $env:GC_APOLLO_CONFIG_DIR,
    [string]$TargetPath = 'D:\Games\Longshot',
    [switch]$CreateDesktopShortcut,
    [switch]$Json
)
$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = New-Object System.Text.UTF8Encoding($false)

# Preload read-only system modules with WhatIf disabled so PowerShell 5.1 CDXML module
# initialization (Set-Alias inside CimCmdlets/NetAdapter/NetSecurity) is not noisy under -WhatIf.
$callerWhatIf = $WhatIfPreference
try {
    $WhatIfPreference = $false
    Import-Module CimCmdlets, NetAdapter, NetConnection, NetSecurity, NetTCPIP -ErrorAction SilentlyContinue | Out-Null
    . "$PSScriptRoot\windows-common.ps1"
} finally {
    $WhatIfPreference = $callerWhatIf
}

if ($ConfigDir -and $ConfigDir -notmatch '^[a-zA-Z]:\\') {
    throw 'ConfigDir must be an absolute local path.'
}

function Invoke-ReadOnly([scriptblock]$Block) {
    $prev = $WhatIfPreference
    try {
        $WhatIfPreference = $false
        & $Block
    } finally {
        $WhatIfPreference = $prev
    }
}

$principal = New-Object Security.Principal.WindowsPrincipal([Security.Principal.WindowsIdentity]::GetCurrent())
$isAdmin = $principal.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)
$steps = New-Object System.Collections.Generic.List[object]

function Add-StepResult([string]$id, [string]$title, [string]$status, [string]$detail) {
    $steps.Add([ordered]@{ id=$id; title=$title; status=$status; detail=$detail })
}

# 1. WLAN / 活动物理网卡切换专用网络 (Private)
try {
    $netInfo = Invoke-ReadOnly {
        $up = @(Get-NetAdapter -Physical -ErrorAction SilentlyContinue | Where-Object Status -eq 'Up')
        $profs = @(Get-NetConnectionProfile -ErrorAction SilentlyContinue | Where-Object {
            !$up.Count -or $_.InterfaceIndex -in $up.ifIndex
        })
        $profs
    }
    $profiles = @($netInfo)
    if (!$profiles.Count) {
        Add-StepResult 'network_profile' '专用网络检查' 'warn' '未检测到活动物理网络连接。'
    } else {
        foreach ($prof in $profiles) {
            $label = "$($prof.Name) ($($prof.InterfaceAlias))"
            if ($prof.NetworkCategory -eq 'Private') {
                Add-StepResult 'network_profile' '专用网络配置' 'ok' "$label 已是专用网络 (Private)。"
            } elseif ($prof.NetworkCategory -eq 'DomainAuthenticated') {
                Add-StepResult 'network_profile' '专用网络配置' 'ok' "$label 为域网络，无需更改。"
            } elseif (!$PSCmdlet.ShouldProcess($label, '将网络连接类别切换为专用网络 (Private)')) {
                Add-StepResult 'network_profile' '专用网络配置' 'whatif' "预览：将 $label 从 $($prof.NetworkCategory) 切换为 Private。"
            } elseif (!$isAdmin) {
                Add-StepResult 'network_profile' '专用网络配置' 'warn' "$label 当前为 $($prof.NetworkCategory)，切换专用网络需管理员权限运行本脚本。"
            } else {
                Set-NetConnectionProfile -InterfaceIndex $prof.InterfaceIndex -NetworkCategory Private
                Add-StepResult 'network_profile' '专用网络配置' 'ok' "已将 $label 切换为专用网络 (Private)。"
            }
        }
    }
} catch {
    Add-StepResult 'network_profile' '专用网络配置' 'warn' '读取或更新网络连接配置文件失败。'
}

# 2. LocalSubnet 防火墙放行 (Apollo + Companion + mDNS)
try {
    $fwTarget = "Private / LocalSubnet (Companion TCP $Port + Apollo + mDNS)"
    if (!$PSCmdlet.ShouldProcess($fwTarget, '放行专用网络本地子网入站规则')) {
        Add-StepResult 'firewall' 'LocalSubnet 防火墙放行' 'whatif' '预览：创建或更新 GameConnector-LAN-TCP 与 GameConnector-LAN-UDP 入站规则。'
    } elseif (!$isAdmin) {
        Add-StepResult 'firewall' 'LocalSubnet 防火墙放行' 'warn' '放行 Windows 防火墙需要管理员权限，请在管理员 PowerShell 中运行 .\scripts\init-pc-environment.ps1。'
    } else {
        $ports = @{
            TCP = @('47984','47989','47990','48010',"$Port")
            UDP = @('47998-48000','48002','48010','5353')
        }
        foreach ($protocol in 'TCP','UDP') {
            $name = "GameConnector-LAN-$protocol"
            $params = @{
                Name          = $name
                Enabled       = 'True'
                Direction     = 'Inbound'
                Profile       = 'Private'
                Action        = 'Allow'
                RemoteAddress = 'LocalSubnet'
                Protocol      = $protocol
                LocalPort     = $ports[$protocol]
            }
            if (Get-NetFirewallRule -Name $name -ErrorAction SilentlyContinue) {
                Set-NetFirewallRule @params | Out-Null
            } else {
                New-NetFirewallRule @params -DisplayName $name | Out-Null
            }
        }
        Add-StepResult 'firewall' 'LocalSubnet 防火墙放行' 'ok' "已放行专用网络 LocalSubnet 入站端口（含 Companion $Port、Apollo 与 mDNS）。"
    }
} catch {
    Add-StepResult 'firewall' 'LocalSubnet 防火墙放行' 'warn' '配置 Windows 防火墙规则失败。'
}

# 3. RTX 3060 / NVIDIA NVENC + HEVC Main10 配置
try {
    $hw = Invoke-ReadOnly {
        $st = Get-StreamingHost $ConfigDir
        $gpu = @(Get-CimInstance Win32_PnPEntity -Filter "PNPClass = 'Display'" -ErrorAction SilentlyContinue |
            Where-Object { $_.Name -match 'NVIDIA' -and $_.Status -eq 'OK' }) | Select-Object -First 1
        [pscustomobject]@{ Stream = $st; Nvidia = $gpu }
    }
    $stream = $hw.Stream
    $nv = $hw.Nvidia
    $adapterName = if ($nv) { $nv.Name } else { 'NVIDIA GeForce RTX 3060 Laptop GPU' }
    $conf = Join-Path $stream.ConfigDir 'sunshine.conf'

    if (!(Test-Path -LiteralPath $stream.ConfigDir -PathType Container)) {
        Add-StepResult 'nvenc_config' 'NVIDIA NVENC 编码配置' 'warn' "未检测到 Apollo 配置目录 $($stream.ConfigDir)，请先安装或初始化 Apollo。"
    } elseif (!$nv) {
        Add-StepResult 'nvenc_config' 'NVIDIA NVENC 编码配置' 'warn' '未检测到就绪的 NVIDIA 独显，跳过 NVENC 配置写入。'
    } elseif (!$PSCmdlet.ShouldProcess($conf, "写入 $adapterName + NVENC + HEVC Main10 推荐配置")) {
        Add-StepResult 'nvenc_config' 'NVIDIA NVENC 编码配置' 'whatif' "预览：锁定 $adapterName、nvenc 与 hevc_mode=3 至 $conf。"
    } else {
        $patchRes = Update-ApolloNvencConfig -ConfigDir $stream.ConfigDir -AdapterName $adapterName
        $msg = if ($patchRes.changed) { "已更新 $conf 并锁定 $adapterName + NVENC + HEVC Main10。" } else { "$conf 已处于最佳 NVENC 配置。" }
        Add-StepResult 'nvenc_config' 'NVIDIA NVENC 编码配置' 'ok' $msg
    }
} catch {
    Add-StepResult 'nvenc_config' 'NVIDIA NVENC 编码配置' 'warn' '更新 Apollo NVENC 配置失败，请检查目录写入权限。'
}

# 4. 可选生成桌面快捷方式
if ($CreateDesktopShortcut) {
    try {
        if (!$PSCmdlet.ShouldProcess('Desktop\Game Connector.lnk', '创建桌面快捷方式')) {
            $null = & "$PSScriptRoot\create-desktop-shortcut.ps1" -WhatIf
            Add-StepResult 'desktop_shortcut' '桌面快捷方式' 'whatif' '预览：将在桌面创建 Game Connector.lnk。'
        } else {
            $scJson = & "$PSScriptRoot\create-desktop-shortcut.ps1" -Json | ConvertFrom-Json
            Add-StepResult 'desktop_shortcut' '桌面快捷方式' 'ok' "快捷方式就绪：$($scJson.shortcutPath)"
        }
    } catch {
        Add-StepResult 'desktop_shortcut' '桌面快捷方式' 'warn' '生成桌面快捷方式失败。'
    }
}

# 5. 环境体检汇总
$doctorRaw = Invoke-ReadOnly {
    $doctorArgs = @{ Json = $true; Port = $Port; TargetPath = $TargetPath }
    if ($ConfigDir) { $doctorArgs['ConfigDir'] = $ConfigDir }
    & "$PSScriptRoot\doctor-windows.ps1" @doctorArgs
}
$doctor = $doctorRaw | ConvertFrom-Json

if ($Json) {
    [ordered]@{
        isAdmin = $isAdmin
        steps   = $steps.ToArray()
        doctor  = $doctor
    } | ConvertTo-Json -Depth 6 -Compress
} else {
    Write-Output '=== Game Connector PC 环境一键初始化 ==='
    foreach ($s in $steps) {
        Write-Output "[$($s.status)] $($s.title) - $($s.detail)"
    }
    Write-Output ''
    Write-Output "=== 环境体检汇总 (overall=$($doctor.overall)) ==="
    foreach ($c in $doctor.checks) {
        Write-Output "[$($c.status)] $($c.title) - $($c.summary)"
    }
}
