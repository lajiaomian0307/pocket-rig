[CmdletBinding(SupportsShouldProcess)]
param(
    [switch]$DownloadInstaller, [switch]$LaunchInstaller,
    [switch]$ApplyConfig, [switch]$AllowFirewall, [switch]$SaveCredential,
    [ValidateRange(1,65535)][int]$Port=19527,
    [string]$ConfigDir=$env:GC_APOLLO_CONFIG_DIR,
    [string]$DataDir=$env:GC_DATA_DIR,
    [string]$HighPerformanceExe
)
$ErrorActionPreference = 'Stop'
. "$PSScriptRoot\windows-common.ps1"
if ($LaunchInstaller -and !$DownloadInstaller) { throw 'Use -DownloadInstaller with -LaunchInstaller.' }
if ($ConfigDir -and $ConfigDir -notmatch '^[a-z]:\\') { throw 'ConfigDir must be an absolute local path.' }
if (!$DataDir) { $DataDir=Join-Path (Split-Path $PSScriptRoot) 'data\runtime' }
if ($DataDir -notmatch '^[a-z]:\\') { throw 'DataDir must be an absolute local path.' }
if ($HighPerformanceExe -and ($HighPerformanceExe -notmatch '^[a-z]:\\.+\.exe$' -or !(Test-Path -LiteralPath $HighPerformanceExe -PathType Leaf))) { throw 'Expected an existing local .exe.' }

$stream = Get-StreamingHost $ConfigDir
$conf = Join-Path $stream.ConfigDir 'sunshine.conf'
$releasePage='https://github.com/ClassicOldSong/Apollo/releases/latest'
if (!$stream.Apollo.Count) {
    Write-Output "未检测到 Apollo。请从 $releasePage 下载 Windows 安装程序，安装 SudoVDA 后打开 https://127.0.0.1:47990 初始化管理员账号。"
    if ($stream.Sunshine.Count) { Write-Output '已安装 Sunshine，请先检查端口和服务冲突。' }
    if ($DownloadInstaller -and $PSCmdlet.ShouldProcess('Apollo','下载并校验官方安装程序')) {
        $release = Invoke-RestMethod 'https://api.github.com/repos/ClassicOldSong/Apollo/releases/latest' -TimeoutSec 30
        $assets = @($release.assets | Where-Object { $_.name -match '^Apollo-[\w.-]+\.exe$' })
        if ($assets.Count -ne 1) { throw "Cannot uniquely identify Apollo installer. See $releasePage" }
        $asset=$assets[0]
        if ($asset.browser_download_url -notmatch '^https://github\.com/ClassicOldSong/Apollo/releases/download/[\w.-]+/Apollo-[\w.-]+\.exe$' -or
            $asset.digest -notmatch '^sha256:([a-f0-9]{64})$') { throw 'Missing trusted release URL or SHA-256.' }
        $digest=$asset.digest.Substring(7)
        $target=Join-Path ([IO.Path]::GetTempPath()) $asset.name
        if (!(Test-Path -LiteralPath $target) -or (Get-FileHash -LiteralPath $target).Hash -ne $digest) {
            $tmp="$target.$([guid]::NewGuid()).tmp"
            try {
                curl.exe -fLsS --retry 3 --proto '=https' --proto-redir '=https' -o $tmp $asset.browser_download_url
                if ($LASTEXITCODE -ne 0 -or (Get-Item -LiteralPath $tmp).Length -ne $asset.size -or (Get-FileHash -LiteralPath $tmp).Hash -ne $digest) { throw 'Apollo installer download or integrity check failed.' }
                if (Test-Path -LiteralPath $target) { $target="$target.$([guid]::NewGuid()).exe" }
                [IO.File]::Move($tmp,$target)
            } finally { if (Test-Path -LiteralPath $tmp) { Remove-Item -LiteralPath $tmp } }
        }
        Write-Output "SHA-256 已验证，安装包位于 $target"
        if ($LaunchInstaller -and $PSCmdlet.ShouldProcess($target,'打开交互式安装程序')) { Start-Process -FilePath $target -Wait }
    }
} else { Write-Output "Apollo 已安装于 $($stream.Apollo -join ', ')" }

$patch = [ordered]@{
    adapter_name='NVIDIA GeForce RTX 3060 Laptop GPU'
    encoder='nvenc'
    hevc_mode='3'
    av1_mode='1'
    dd_configuration_option='ensure_primary'
    dd_resolution_option='auto'
    dd_refresh_rate_option='auto'
    dd_config_revert_on_disconnect='enabled'
}
Write-Output "推荐配置（$conf），虚拟屏由每款游戏的 virtual-display 开启。"
$lines = @($patch.Keys | ForEach-Object { "$_ = $($patch[$_])" })
Write-Output $lines
if ($ApplyConfig -and $PSCmdlet.ShouldProcess($conf,'备份并更新 Apollo 配置')) {
    if (!$ConfigDir -and !$stream.Apollo.Count) { throw 'Install Apollo first, or specify the Apollo -ConfigDir explicitly.' }
    if (!(Test-Path -LiteralPath $stream.ConfigDir -PathType Container)) { throw 'Initialize Apollo before patching.' }
    $exists = Test-Path -LiteralPath $conf -PathType Leaf
    $before = if ($exists) { [IO.File]::ReadAllText($conf) } else { '' }
    $keep = @($before -split '\r?\n' | Where-Object { !($_ -match '^\s*([\w-]+)\s*=' -and $patch.Contains($Matches[1])) })
    $after = ((($keep -join [Environment]::NewLine).TrimEnd() + [Environment]::NewLine).TrimStart([char[]]"`r`n") + ($lines -join [Environment]::NewLine)) + [Environment]::NewLine
    if ($before -cne $after) {
        $temp = "$conf.$([guid]::NewGuid()).tmp"
        try {
            [IO.File]::WriteAllText($temp,$after,(New-Object Text.UTF8Encoding($false)))
            if ($exists) {
                $backup = "$conf.$(Get-Date -Format yyyyMMdd-HHmmss-fffffff).bak"
                if ([IO.File]::ReadAllText($conf) -cne $before) { throw 'Configuration changed during update.' }
                [IO.File]::Replace($temp,$conf,$backup)
                Write-Output "原配置已备份至 $backup"
            } else { [IO.File]::Move($temp,$conf) }
            Write-Output '请在串流空闲时重启 Apollo 生效。'
        } finally { if (Test-Path -LiteralPath $temp) { Remove-Item -LiteralPath $temp } }
    }
}
if ($SaveCredential -and $PSCmdlet.ShouldProcess($DataDir,'保存当前 Windows 用户专属的 Apollo 凭据')) {
    $credential=Get-Credential -Message 'Apollo administrator (Windows DPAPI)'
    if (!$credential) { throw 'Credential entry cancelled.' }
    $null=[IO.Directory]::CreateDirectory($DataDir)
    $credential | Export-Clixml -LiteralPath (Join-Path $DataDir 'apollo.dpapi') -Force
}
if ($HighPerformanceExe -and $PSCmdlet.ShouldProcess($HighPerformanceExe,'仅为当前 Windows 用户设置高性能 GPU 首选项')) {
    $key='HKCU:\Software\Microsoft\DirectX\UserGpuPreferences'
    if (!(Test-Path $key)) { $null=New-Item -Path $key }
    $pref=[string](Get-Item -LiteralPath $key).GetValue($HighPerformanceExe)
    $pref=($pref -replace 'GpuPreference=\d+;?', '').TrimEnd(';')
    if ($pref) { $pref+=';' }
    Set-ItemProperty -LiteralPath $key -Name $HighPerformanceExe -Value ($pref+'GpuPreference=2;')
}
if ($AllowFirewall -and $PSCmdlet.ShouldProcess('Private / LocalSubnet','放行 Apollo、Companion 与 mDNS 端口')) {
    $principal=New-Object Security.Principal.WindowsPrincipal([Security.Principal.WindowsIdentity]::GetCurrent())
    if (!$principal.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)) { throw '防火墙操作需要管理员权限。请使用管理员 PowerShell 运行 -AllowFirewall。' }
    $ports=@{TCP=@('47984','47989','47990','48010',"$Port");UDP=@('47998-48000','48002','48010','5353')}
    foreach ($protocol in 'TCP','UDP') {
        $name="GameConnector-LAN-$protocol"
        $params=@{Name=$name;Enabled='True';Direction='Inbound';Profile='Private';Action='Allow';RemoteAddress='LocalSubnet';Protocol=$protocol;LocalPort=$ports[$protocol]}
        if (Get-NetFirewallRule -Name $name -ErrorAction SilentlyContinue) { Set-NetFirewallRule @params | Out-Null }
        else { New-NetFirewallRule @params -DisplayName $name | Out-Null }
    }
}
