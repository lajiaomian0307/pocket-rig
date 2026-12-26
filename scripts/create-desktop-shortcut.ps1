[CmdletBinding(SupportsShouldProcess)]
param(
    [string]$TargetDir = [Environment]::GetFolderPath('Desktop'),
    [string]$ShortcutName = 'Game Connector.lnk',
    [switch]$Json
)
$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = New-Object System.Text.UTF8Encoding($false)
. "$PSScriptRoot\windows-common.ps1"

if (!$TargetDir) { $TargetDir = Join-Path $env:USERPROFILE 'Desktop' }
if ($TargetDir -notmatch '^[a-zA-Z]:[\\/]' -or $TargetDir -match '[\x00-\x1f"<>|*?]') {
    throw 'TargetDir must be a valid local Windows path.'
}
if ($ShortcutName -notmatch '^[^\\/:*?"<>|\x00-\x1f]+\.lnk$') {
    throw 'ShortcutName must be a valid .lnk filename.'
}

$repoRoot = Split-Path -Parent $PSScriptRoot
$desktopAppDir = Join-Path $repoRoot 'pc-hub\desktop'
$pngPath = Join-Path $desktopAppDir 'tray.png'
$bundledIcoPath = Join-Path $desktopAppDir 'tray.ico'

$electronExe = Join-Path $repoRoot 'pc-hub\node_modules\electron\dist\electron.exe'
if (!(Test-Path -LiteralPath $electronExe -PathType Leaf)) {
    $pathTxt = Join-Path $repoRoot 'pc-hub\node_modules\electron\path.txt'
    if (Test-Path -LiteralPath $pathTxt -PathType Leaf) {
        $rel = (Get-Content -LiteralPath $pathTxt -Raw).Trim()
        if ($rel) { $electronExe = Join-Path $repoRoot "pc-hub\node_modules\electron\dist\$rel" }
    }
}
if (!(Test-Path -LiteralPath $electronExe -PathType Leaf)) {
    throw "Electron binary not found at $electronExe. Run 'npm ci' inside pc-hub first."
}

function Convert-PngToIcoBytes {
    param([Parameter(Mandatory)][string]$PngFile)
    Add-Type -AssemblyName System.Drawing
    $pngBytes = [IO.File]::ReadAllBytes($PngFile)
    $img = [Drawing.Image]::FromFile($PngFile)
    try {
        $w = if ($img.Width -ge 256) { 0 } else { [byte]$img.Width }
        $h = if ($img.Height -ge 256) { 0 } else { [byte]$img.Height }
    } finally {
        $img.Dispose()
    }
    $ms = New-Object IO.MemoryStream
    $bw = New-Object IO.BinaryWriter($ms)
    try {
        $bw.Write([uint16]0)
        $bw.Write([uint16]1)
        $bw.Write([uint16]1)
        $bw.Write([byte]$w)
        $bw.Write([byte]$h)
        $bw.Write([byte]0)
        $bw.Write([byte]0)
        $bw.Write([uint16]1)
        $bw.Write([uint16]32)
        $bw.Write([uint32]$pngBytes.Length)
        $bw.Write([uint32]22)
        $bw.Write($pngBytes)
        $bw.Flush()
        return $ms.ToArray()
    } finally {
        $bw.Dispose()
        $ms.Dispose()
    }
}

$resolvedTargetDir = [IO.Path]::GetFullPath($TargetDir)
$shortcutPath = Join-Path $resolvedTargetDir $ShortcutName
$icoPath = $bundledIcoPath
if (!(Test-Path -LiteralPath $icoPath -PathType Leaf)) {
    $fallbackDir = if ($env:LOCALAPPDATA) { Join-Path $env:LOCALAPPDATA 'GameConnector' } else { $resolvedTargetDir }
    $icoPath = Join-Path $fallbackDir 'game-connector.ico'
}

$iconLocation = "$icoPath,0"
$arguments = '.'
$alreadyUpToDate = $false

if (Test-Path -LiteralPath $shortcutPath -PathType Leaf) {
    try {
        $existing = Read-GameShortcut $shortcutPath
        if ($existing.TargetPath -ieq $electronExe -and
            $existing.Arguments -eq $arguments -and
            $existing.WorkingDirectory -ieq $desktopAppDir -and
            $existing.IconLocation -ieq $iconLocation -and
            (Test-Path -LiteralPath $icoPath -PathType Leaf)) {
            $alreadyUpToDate = $true
        }
    } catch {}
}

$created = $false
if ($alreadyUpToDate) {
    $created = $false
} elseif ($PSCmdlet.ShouldProcess($shortcutPath, "创建无黑框桌面快捷方式 -> $electronExe ($desktopAppDir)")) {
    $null = [IO.Directory]::CreateDirectory($resolvedTargetDir)
    if (!(Test-Path -LiteralPath $icoPath -PathType Leaf)) {
        if (!(Test-Path -LiteralPath $pngPath -PathType Leaf)) { throw "Icon source missing: $pngPath" }
        $null = [IO.Directory]::CreateDirectory((Split-Path -Parent $icoPath))
        $icoBytes = Convert-PngToIcoBytes -PngFile $pngPath
        [IO.File]::WriteAllBytes($icoPath, $icoBytes)
    }
    $shell = New-Object -ComObject WScript.Shell
    $lnk = $shell.CreateShortcut($shortcutPath)
    $lnk.TargetPath = $electronExe
    $lnk.Arguments = $arguments
    $lnk.WorkingDirectory = $desktopAppDir
    $lnk.IconLocation = $iconLocation
    $lnk.WindowStyle = 1
    $lnk.Description = 'Game Connector PC Hub'
    $lnk.Save()
    $created = $true
}

$result = [ordered]@{
    shortcutPath = $shortcutPath
    targetPath   = $electronExe
    arguments    = $arguments
    workingDir   = $desktopAppDir
    iconPath     = $icoPath
    created      = $created
    upToDate     = ($alreadyUpToDate -or $created)
}

if ($Json) {
    $result | ConvertTo-Json -Compress
} else {
    if ($alreadyUpToDate) {
        Write-Output "桌面快捷方式已是最新：$shortcutPath"
    } elseif ($created) {
        Write-Output "已生成桌面快捷方式：$shortcutPath"
    } else {
        Write-Output "预览完成（未写入文件）：$shortcutPath"
    }
}
