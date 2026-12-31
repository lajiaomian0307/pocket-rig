# Dot-sourced by the setup and diagnostic scripts. Windows PowerShell 5.1.
function Get-ApolloHostStatus {
    param([bool]$Installed, [bool]$Open, [object[]]$Services)
    if (!$Installed) { return [pscustomobject]@{ status='error'; mode='' } }
    if (!$Open) { return [pscustomobject]@{ status='warn'; mode='' } }
    $external = $Services | Where-Object { $_.Name -eq 'ApolloService' -and $_.State -eq 'Running' }
    $mode = if ($external) { '独立系统服务运行中' } else { '单一体托管运行中' }
    [pscustomobject]@{ status='ok'; mode=$mode }
}

function Get-StreamingHost {
    param([string]$ConfigDir)
    $repoApollo = Join-Path (Split-Path $PSScriptRoot) 'Apollo'
    $services = @(Get-CimInstance Win32_Service -Filter "Name LIKE '%sunshine%' OR Name LIKE '%apollo%' OR DisplayName LIKE '%sunshine%' OR DisplayName LIKE '%apollo%'" |
        Where-Object { $_.PathName -match '(?i)\\(apollo|sunshine)(\\|[a-z_-]*\.exe)' })
    $roots = @()
    foreach ($svc in $services) {
        if ($svc.PathName -match '(?i)^"?(.+?)\\(?:tools\\)?[^\\"]+\.exe') { $roots += $Matches[1] }
    }
    $roots += @($repoApollo, (Join-Path (Split-Path $PSScriptRoot) 'runtime\engine'), "$env:ProgramFiles\Apollo", "$env:LOCALAPPDATA\Apollo", "$env:ProgramFiles\Sunshine")
    $apps = @($roots | Select-Object -Unique | Where-Object {
        (Test-Path -LiteralPath "$_\sunshine.exe") -or (Test-Path -LiteralPath "$_\apollo.exe")
    })
    $apollo = @($apps | Where-Object { $_ -match '\\Apollo$' -or (Test-Path -LiteralPath "$_\apollo.exe") -or
        ((Get-Item -LiteralPath "$_\sunshine.exe" -ErrorAction SilentlyContinue).VersionInfo.ProductName -match 'Apollo') })
    $sunshine = @($apps | Where-Object { $_ -notin $apollo })
    if (!$ConfigDir) {
        $ConfigDir = if ($apollo.Count) { "$($apollo[0])\config" } elseif ($sunshine.Count) { "$($sunshine[0])\config" } else { "$env:ProgramFiles\Apollo\config" }
    }
    [pscustomobject]@{ Apollo=$apollo; Sunshine=$sunshine; Services=$services; ConfigDir=$ConfigDir }
}

function Read-GameShortcut {
    param([Parameter(Mandatory)][string]$Path)
    $file = Get-Item -LiteralPath $Path -ErrorAction Stop
    if ($file.Extension -ne '.lnk') { throw 'Expected .lnk file' }
    $lnk = (New-Object -ComObject WScript.Shell).CreateShortcut($file.FullName)
    [pscustomobject]@{
        TargetPath=$lnk.TargetPath; Arguments=$lnk.Arguments
        WorkingDirectory=$lnk.WorkingDirectory; IconLocation=$lnk.IconLocation
    }
}

function Save-ApolloCredential {
    param([Parameter(Mandatory)][PSCredential]$Credential, [Parameter(Mandatory)][string]$File)
    Add-Type -AssemblyName System.Security
    $json = @{username=$Credential.UserName;password=$Credential.GetNetworkCredential().Password} | ConvertTo-Json -Compress
    $bytes = [Text.Encoding]::UTF8.GetBytes($json)
    try {
        $encrypted = [Security.Cryptography.ProtectedData]::Protect($bytes,$null,'CurrentUser')
        $tmp="$File.$([guid]::NewGuid()).tmp"
        try {
            [IO.File]::WriteAllBytes($tmp,$encrypted)
            if ([IO.File]::Exists($File)) {
                [IO.File]::Replace($tmp,$File,"$tmp.previous")
            } else { [IO.File]::Move($tmp,$File) }
        } finally {
            [IO.File]::Delete($tmp)
            [IO.File]::Delete("$tmp.previous")
        }
    } finally { [Array]::Clear($bytes,0,$bytes.Length) }
}

function Get-ApolloNvencSettings {
    param(
        [ValidateSet('virtual_only','keep_physical')][string]$DisplayMode='keep_physical',
        [string]$AdapterName='NVIDIA GeForce RTX 3060 Laptop GPU',
        [ValidateSet('ultra_low_latency','balanced_2k144','cinema_hq','wan_stable')][string]$EncodingProfile
    )
    if ($EncodingProfile) {
        $preset = switch ($EncodingProfile) {
            'ultra_low_latency' { '1' }
            'balanced_2k144' { '2' }
            'cinema_hq' { '4' }
            'wan_stable' { '2' }
        }
        return [ordered]@{
            encoder='nvenc'; hevc_mode='3'; nvenc_preset=$preset
            nvenc_twopass=$(if ($preset -eq '1') { 'disabled' } else { 'quarter_res' })
            nvenc_spatial_aq=$(if ($preset -eq '4') { 'enabled' } else { 'disabled' })
            nvenc_vbv_increase='0'
            nvenc_intra_refresh=$(if ($EncodingProfile -eq 'wan_stable') { 'enabled' } else { 'disabled' })
            fec_percentage=$(if ($EncodingProfile -eq 'wan_stable') { '30' } else { '20' })
            min_threads='2'
        }
    }
    return [ordered]@{
        adapter_name=$AdapterName
        encoder='nvenc'
        hevc_mode='3'
        av1_mode='1'
        dd_configuration_option=$(if ($DisplayMode -eq 'virtual_only') { 'ensure_only_display' } else { 'ensure_primary' })
        dd_resolution_option='auto'
        dd_refresh_rate_option='auto'
        dd_config_revert_on_disconnect='enabled'
    }
}

function Update-ApolloNvencConfig {
    param(
        [Parameter(Mandatory)][string]$ConfigDir,
        [switch]$DisplayOnly,
        [switch]$TrayOnly,
        [ValidateSet('virtual_only','keep_physical')][string]$DisplayMode='keep_physical',
        [string]$AdapterName='NVIDIA GeForce RTX 3060 Laptop GPU',
        [ValidateSet('ultra_low_latency','balanced_2k144','cinema_hq','wan_stable')][string]$EncodingProfile,
        [ValidateSet('ipv4','both')][string]$AddressFamily,
        [ValidateSet('enabled','disabled')][string]$Upnp
    )
    if ($ConfigDir -notmatch '^[a-zA-Z]:\\') { throw 'ConfigDir must be an absolute local path.' }
    if (!(Test-Path -LiteralPath $ConfigDir -PathType Container)) { throw 'Apollo config directory does not exist.' }
    $conf = Join-Path $ConfigDir 'sunshine.conf'
    $patch = Get-ApolloNvencSettings -DisplayMode $DisplayMode -AdapterName $AdapterName
    if ($DisplayOnly) {
        $patch = [ordered]@{ dd_configuration_option=$patch.dd_configuration_option; dd_config_revert_on_disconnect='enabled' }
    }
    if ($TrayOnly) { $patch = [ordered]@{} }
    if (!$DisplayOnly -and !$EncodingProfile) {
        $patch['hide_tray_controls']='enabled'
        $patch['system_tray']='disabled'
    }
    if ($EncodingProfile) { $patch = Get-ApolloNvencSettings -EncodingProfile $EncodingProfile }
    $networkOnly = $AddressFamily -or $Upnp
    if ($networkOnly) {
        $patch = [ordered]@{}
        if ($AddressFamily) { $patch['address_family'] = $AddressFamily.ToLowerInvariant() }
        if ($Upnp) { $patch['upnp'] = $Upnp.ToLowerInvariant() }
    }
    # Serialize writers even when the bridge and a setup script run concurrently.
    $sha = [Security.Cryptography.SHA256]::Create()
    try {
        $key = [BitConverter]::ToString($sha.ComputeHash([Text.Encoding]::UTF8.GetBytes(
            [IO.Path]::GetFullPath($conf).ToLowerInvariant()))).Replace('-', '')
    } finally { $sha.Dispose() }
    $lock = New-Object Threading.Mutex($false, "GameConnector.Nvenc.$key")
    $acquired = $false
    try {
        try { $acquired = $lock.WaitOne(5000) }
        catch [Threading.AbandonedMutexException] { $acquired = $true }
        if (!$acquired) { throw 'Apollo configuration is busy.' }
        $profileOnly = $networkOnly -or [bool]$EncodingProfile
        Write-ApolloNvencConfig -Conf $conf -Patch $patch -ProfileOnly:$profileOnly -SkipIfEqual:($DisplayOnly -or $TrayOnly -or $profileOnly)
    } finally {
        if ($acquired) { $lock.ReleaseMutex() }
        $lock.Dispose()
    }
}

function Write-ApolloNvencConfig {
    param([string]$Conf, [System.Collections.Specialized.OrderedDictionary]$Patch, [switch]$ProfileOnly, [switch]$SkipIfEqual)
    $lines = @($patch.Keys | ForEach-Object { "$_ = $($patch[$_])" })
    $exists = Test-Path -LiteralPath $conf -PathType Leaf
    $encoding = New-Object Text.UTF8Encoding($false)
    if ($ProfileOnly -and $exists) {
        $bytes = [IO.File]::ReadAllBytes($conf)
        $hasPreamble = $bytes.Length -ge 3 -and $bytes[0] -eq 0xEF -and $bytes[1] -eq 0xBB -and $bytes[2] -eq 0xBF
        $encoding = New-Object Text.UTF8Encoding($hasPreamble,$true)
        $offset = if ($hasPreamble) { 3 } else { 0 }
        $before = $encoding.GetString($bytes,$offset,$bytes.Length - $offset)
        if ($before.Contains([char]0)) { throw 'Expected a UTF-8 Apollo configuration.' }
    } else {
        $before = if ($exists) { [IO.File]::ReadAllText($conf) } else { '' }
    }
    if ($SkipIfEqual) {
        $unchanged = $true
        foreach ($key in $patch.Keys) {
            $entries = [regex]::Matches($before, "(?im)^[ \t]*$key[ \t]*=[ \t]*([^\s#]*)")
            if ($entries.Count -ne 1 -or $entries[0].Groups[1].Value -cne $patch[$key]) { $unchanged = $false }
        }
        if ($unchanged) { return [pscustomobject]@{ changed=$false; backup=$null } }
    }
    if ($ProfileOnly) {
        $nl = if ($before.Contains("`r`n") -or !$before.Contains("`n")) { "`r`n" } else { "`n" }
        $keys = $patch.Keys -join '|'
        $after = [regex]::Replace($before, "(?im)^[ \t]*(?:$keys)[ \t]*=[^\r\n]*(?:\r?\n|\z)", '')
        if ($after -and !$after.EndsWith("`n")) { $after += $nl }
        $after += ($lines -join $nl) + $nl
    } else {
        $keep = @($before -split '\r?\n' | Where-Object { !($_ -match '^\s*([\w-]+)\s*=' -and $patch.Contains($Matches[1])) })
        $after = ((($keep -join [Environment]::NewLine).TrimEnd() + [Environment]::NewLine).TrimStart([char[]]"`r`n") + ($lines -join [Environment]::NewLine)) + [Environment]::NewLine
    }
    if ($before -ceq $after) { return [pscustomobject]@{ changed=$false; backup=$null } }
    $temp = "$conf.$([guid]::NewGuid()).tmp"
    $backup = $null
    try {
        [IO.File]::WriteAllText($temp,$after,$encoding)
        if ($exists) {
            $backup = "$conf.$(Get-Date -Format yyyyMMdd-HHmmss-fffffff).bak"
            if ([IO.File]::ReadAllText($conf) -cne $before) { throw 'Configuration changed during update.' }
            [IO.File]::Replace($temp,$conf,$backup)
        } else {
            [IO.File]::Move($temp,$conf)
        }
        return [pscustomobject]@{ changed=$true; backup=$backup }
    } finally {
        if (Test-Path -LiteralPath $temp) { Remove-Item -LiteralPath $temp -Force -ErrorAction SilentlyContinue }
    }
}
