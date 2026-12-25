# Dot-sourced by the setup and diagnostic scripts. Windows PowerShell 5.1.
function Get-StreamingHost {
    param([string]$ConfigDir)
    $services = @(Get-CimInstance Win32_Service -Filter "Name LIKE '%sunshine%' OR Name LIKE '%apollo%' OR DisplayName LIKE '%sunshine%' OR DisplayName LIKE '%apollo%'" |
        Where-Object { $_.PathName -match '(?i)\\(apollo|sunshine)(\\|[a-z_-]*\.exe)' })
    $roots = @()
    foreach ($svc in $services) {
        if ($svc.PathName -match '(?i)^"?(.+?)\\(?:tools\\)?[^\\"]+\.exe') { $roots += $Matches[1] }
    }
    $roots += @("$env:ProgramFiles\Apollo", "$env:ProgramFiles\Sunshine")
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
