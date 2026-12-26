[CmdletBinding()]
param(
    [switch]$Json,
    [Alias('GamePath')][string]$TargetPath='D:\Games\Longshot',
    [string]$ConfigDir=$env:GC_APOLLO_CONFIG_DIR,
    [ValidateRange(1,65535)][int]$Port=19527
)
$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = New-Object System.Text.UTF8Encoding($false)
. "$PSScriptRoot\windows-common.ps1"
$checks = New-Object System.Collections.Generic.List[object]
function Add-Check($id, $title, $status, $summary, $action) {
    $item = [ordered]@{id=$id;title=$title;status=$status;summary=$summary}
    if ($action) { $item['fixActionId']=$action }
    $checks.Add($item)
}

try {
    $stream = Get-StreamingHost $ConfigDir
    $states = @($stream.Services | ForEach-Object { "$($_.Name)=$($_.State)" }) -join ', '
    if (!$states) { $states='未检测到服务' }
    $admin = New-Object Net.Sockets.TcpClient
    try {
        $null = $admin.ConnectAsync('127.0.0.1',47990).Wait(800)
    } catch {} finally { $open=$admin.Connected; $admin.Dispose() }
    $summary = "Apollo=$([bool]$stream.Apollo.Count), Sunshine=$([bool]$stream.Sunshine.Count), $states, TCP 47990=$open"
    $hostStatus = Get-ApolloHostStatus ([bool]$stream.Apollo.Count) $open $stream.Services
    if ($hostStatus.status -eq 'error') { Add-Check apollo_host 'Apollo / Sunshine' error "$summary。未检测到 Apollo，需安装并初始化。" install_apollo }
    elseif ($hostStatus.status -eq 'warn') { Add-Check apollo_host 'Apollo / Sunshine' warn $summary }
    else { Add-Check apollo_host 'Apollo / Sunshine' ok "$($hostStatus.mode)。$summary" }
} catch { Add-Check apollo_host 'Apollo / Sunshine' error '无法查询 Windows 服务或管理端口' }

try {
    $devices = @(Get-CimInstance Win32_PnPEntity -Filter "PNPClass = 'Display' OR Name LIKE '%ViGEm%' OR Name LIKE '%Nefarius%' OR Name LIKE '%Sudo%VDA%' OR Name LIKE '%Virtual Display%' OR Name LIKE '%OrayIdd%'")
    $gpus = @($devices | Where-Object PNPClass -eq 'Display')
    $nv = $gpus | Where-Object { $_.Name -match 'NVIDIA' -and $_.Status -eq 'OK' } | Select-Object -First 1
    $names = ($gpus.Name -join '、')
    $dual = if ($nv -and ($gpus.Name -match 'AMD|Intel')) { '双显卡环境' } else { '未确认双显卡' }
    if ($nv) { Add-Check gpu_nvenc 'NVIDIA 独显与 NVENC' ok "$names。$dual，建议固定 NVIDIA 编码器。" pin_nvidia_apollo }
    else { Add-Check gpu_nvenc 'NVIDIA 独显与 NVENC' error "未检测到就绪的 NVIDIA 显卡。$names" }
    $conf = Join-Path $stream.ConfigDir 'sunshine.conf'
    $values = @{}
    if (Test-Path -LiteralPath $conf) {
        foreach ($line in Get-Content -Encoding UTF8 -LiteralPath $conf) {
            if ($line -match '^\s*(encoder|adapter_name|hevc_mode)\s*=\s*(.*?)\s*$') { $values[$Matches[1]] = $Matches[2] }
        }
    }
    if ($nv -and $values.encoder -eq 'nvenc' -and $values.adapter_name -eq $nv.Name -and $values.hevc_mode -eq '3') {
        Add-Check apollo_encoder 'Apollo 编码器设置' ok '已锁定独显、NVENC 和 HEVC Main10'
    } else { Add-Check apollo_encoder 'Apollo 编码器设置' warn '缺少配置或未锁定 NVIDIA、NVENC 和 HEVC Main10' pin_nvidia_apollo }
} catch { Add-Check gpu_config 'GPU / Apollo' warn '显卡或配置文件读取失败' }

try {
    if (!$devices) { throw 'Unable to query PnP' }
    foreach ($driver in @(
        @('vigembus','ViGEmBus','ViGEm|Nefarius Virtual Gamepad Emulation Bus'),
        @('sudovda','SudoVDA','Sudo.*VDA|Sudo.*Virtual Display')
    )) {
        $found = @($devices | Where-Object { $_.Name -match $driver[2] })
        $desc = @($found | ForEach-Object { "$($_.Name)=$($_.Status)" }) -join ', '
        if ('OK' -in $found.Status) { Add-Check $driver[0] $driver[1] ok $desc }
        else { Add-Check $driver[0] $driver[1] warn "设备缺失或未就绪。$desc" }
    }
    $others = $devices.Name -match 'OrayIdd|GameViewer'
    if ($others) { Add-Check other_displays '其他虚拟显示器' warn "$($others -join ', ')。注意避免多个远控程序争抢主屏。" }
} catch { Add-Check drivers '虚拟设备' error '无法查询即插即用设备' }

try {
    $principal = [Security.Principal.WindowsPrincipal]::new([Security.Principal.WindowsIdentity]::GetCurrent())
    $admin = $principal.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)
    $extSvc = @($stream.Services | Where-Object { $_.Name -eq 'ApolloService' -and $_.State -eq 'Running' }).Count -gt 0
    $effectiveElevated = ($admin -or $extSvc)
    $badNames = @()
    $statePath = Join-Path $stream.ConfigDir 'sunshine_state.json'
    if (Test-Path -LiteralPath $statePath -PathType Leaf) {
        try {
            $stateDoc = (Get-Content -LiteralPath $statePath -Raw -Encoding UTF8).TrimStart([char]0xFEFF) | ConvertFrom-Json
            $namedList = if ($stateDoc.root -and $stateDoc.root.named_devices) { @($stateDoc.root.named_devices) }
                         elseif ($stateDoc.named_devices) { @($stateDoc.named_devices) } else { @() }
            foreach ($nd in $namedList) {
                if ($nd -and !($nd -is [string]) -and ($nd.PSObject.Properties.Name -contains 'name')) {
                    $nm = [string]$nd.name
                    if (!$nm -or $nm.Length -gt 13 -or $nm -notmatch '^[A-Za-z0-9 -]{1,13}$' -or $nm -match '^[ -]|[ -]$|  |--') {
                        $badNames += $nm
                    }
                }
            }
        } catch {}
    }
    $vdApi = $null
    $vdErr = $null
    $logPath = Join-Path $stream.ConfigDir 'sunshine.log'
    if (Test-Path -LiteralPath $logPath -PathType Leaf) {
        try {
            $tailLines = @(Get-Content -LiteralPath $logPath -Tail 400 -Encoding UTF8 -ErrorAction SilentlyContinue)
            $tailText = $tailLines -join "`n"
            $idx = $tailText.LastIndexOf('Display mode for client [')
            $scopeText = if ($idx -ge 0) { $tailText.Substring($idx) } else { $tailText }
            $apiMatches = [regex]::Matches($scopeText, '(?i)Trying to apply display device settings\.\s*API is available:\s*(true|false)')
            if ($apiMatches.Count -gt 0) {
                $vdApi = ($apiMatches[$apiMatches.Count - 1].Groups[1].Value.ToLowerInvariant() -eq 'true')
            }
            $errMatches = [regex]::Matches($scopeText, '(?i)(Virtual Display creation failed[^\r\n]*|Failed to create virtual display[^\r\n]*)')
            if ($errMatches.Count -gt 0) {
                $vdErr = $errMatches[$errMatches.Count - 1].Groups[1].Value.Trim()
            } elseif ($vdApi -eq $false) {
                $vdErr = 'Trying to apply display device settings. API is available: false'
            }
        } catch {}
    }
    $isoParts = @(
        "管理员权限=$(if ($effectiveElevated) { '已就绪' } else { '未提权' })",
        "显示拓扑API=$(if ($null -eq $vdApi) { '待串流验证' } elseif ($vdApi) { '可用' } else { '受限(false)' })"
    )
    if ($badNames.Count -gt 0) {
        Add-Check apollo_isolation '虚拟屏隔离与 EDID 设备名' warn "$($isoParts -join '，')。检测到非 ASCII 或超 13 字符配对名（$($badNames -join '、')），会导致 SudoVDA 虚拟屏创建超时，请一键修复为 ASCII。" sanitize_apollo_devices
    } elseif (!$effectiveElevated -or $vdErr) {
        $detail = if ($vdErr) { "最近虚拟屏告警：$vdErr。" } else { '' }
        Add-Check apollo_isolation '虚拟屏隔离与管理员权限' warn "$($isoParts -join '，')。${detail}非管理员权限下 Windows 会拒绝 SudoVDA 独立虚拟屏拓扑切换，建议通过 relaunch-elevated.ps1 以管理员身份运行 Game Connector。"
    } else {
        Add-Check apollo_isolation '虚拟屏隔离与管理员权限' ok "$($isoParts -join '，')，配对设备名符合 13 字节 ASCII EDID 规范"
    }
} catch { Add-Check apollo_isolation '虚拟屏隔离与管理员权限' warn '无法检查管理员权限或虚拟屏日志状态' }

try {
    $physical = @(Get-NetAdapter -Physical | Where-Object Status -eq 'Up')
    $ips = @(Get-NetIPAddress -AddressFamily IPv4 -AddressState Preferred | Where-Object {
        $_.InterfaceIndex -in $physical.ifIndex -and $_.IPAddress -match '^(10\.|172\.(1[6-9]|2\d|3[01])\.|192\.168\.)'
    } | Select-Object -ExpandProperty IPAddress -Unique)
    if ($ips.Count) { Add-Check lan_ipv4 'LAN IPv4' ok ($ips -join ', ') }
    else { Add-Check lan_ipv4 'LAN IPv4' warn '未检测到有效物理局域网 IPv4' }
} catch { Add-Check lan_ipv4 'LAN IPv4' warn '无法读取网卡地址' }

try {
    $wanted = @{ TCP=@(47984,47989,47990,48010,$Port); UDP=@(47998,47999,48000,48002,48010,5353) }
    $allowed = @{}
    $rules = @(Get-NetFirewallRule -PolicyStore ActiveStore -Direction Inbound -Enabled True -Action Allow |
        Where-Object { $_.Profile -match 'Private|Any' })
    if ($rules.Count) {
        foreach ($filter in ($rules | Get-NetFirewallPortFilter)) {
            $proto = [string]$filter.Protocol
            foreach ($range in $filter.LocalPort) {
                if ($range -match '^(\d+)(?:-(\d+))?$') {
                    $first = [int]$Matches[1]
                    $last = if ($Matches[2]) { [int]$Matches[2] } else { $first }
                    foreach ($p in $wanted[$proto]) {
                        if ($p -ge $first -and $p -le $last) { $allowed["$proto/$p"]=$true }
                    }
                }
            }
        }
    }
    $ports = foreach ($proto in 'TCP','UDP') {
        foreach ($p in $wanted[$proto]) {
            $key="$proto/$p"
            if ($allowed[$key]) { "$key=允许规则" } else { "$key=未确认" }
        }
    }
    $status = if ($ports -match '未确认') { 'warn' } else { 'ok' }
    Add-Check firewall '防火墙（专用网络显式入站规则，仍受程序和地址限制）' $status ($ports -join ', ') allow_firewall
} catch { Add-Check firewall 'Windows 防火墙' warn '无法读取规则，请使用管理员权限重新体检。' allow_firewall }

if ($TargetPath) {
    try {
        $item = Get-Item -LiteralPath $TargetPath
        if ($item.PSIsContainer) {
            $preferred = $item.Name + '.lnk'
            $item = Get-ChildItem -LiteralPath $item.FullName -File -Filter '*.lnk' |
                Sort-Object @{Expression={$_.Name -ne $preferred}}, Name | Select-Object -First 1
        }
        $link = Read-GameShortcut $item.FullName
        Add-Check game_shortcut '游戏快捷方式' ok "$($item.FullName) | TargetPath=$($link.TargetPath) | Arguments=$($link.Arguments) | WorkingDirectory=$($link.WorkingDirectory) | IconLocation=$($link.IconLocation)"
    } catch { Add-Check game_shortcut '游戏快捷方式' warn '未找到可读取的 .lnk 文件' }
}
$overall = if ('error' -in $checks.status) { 'error' } elseif ('warn' -in $checks.status) { 'warn' } else { 'ok' }
$report = [ordered]@{checkedAt=[DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds(); overall=$overall; checks=$checks.ToArray()}
if ($Json) { $report | ConvertTo-Json -Depth 5 -Compress } else { $checks | ForEach-Object { "[$($_.status)] $($_.title) - $($_.summary)" } }
