[CmdletBinding()]
param(
    [ValidateSet('Windows', 'Android', 'All')]
    [string]$Platform = 'All',
    [switch]$Force,
    [string]$CacheDir
)

$ErrorActionPreference = 'Stop'
$version = 'v2.7.2'
$repo = Split-Path -Parent $PSScriptRoot
$release = 'https://github.com/EasyTier/EasyTier/releases/download/' + $version
Add-Type -AssemblyName System.IO.Compression.FileSystem

function Test-Hash([string]$Path, [string]$Expected) {
    (Test-Path -LiteralPath $Path -PathType Leaf) -and
        (Get-FileHash -LiteralPath $Path -Algorithm SHA256).Hash -eq $Expected
}

function Install-Platform($Asset, $CacheName, $ArchiveHash, $Files) {
    $missing = @($Files | Where-Object { $Force -or !(Test-Hash (Join-Path $repo $_.Path) $_.Hash) })
    if ($missing.Count -eq 0) {
        Write-Output "$Asset binaries already verified"
        return
    }

    $work = Join-Path ([IO.Path]::GetTempPath()) ('pocketrig-easytier-' + [guid]::NewGuid())
    New-Item -ItemType Directory -Path $work | Out-Null
    try {
        $archive = Join-Path $work $Asset
        if ($CacheDir) {
            foreach ($name in @($Asset, $CacheName)) {
                $cached = Join-Path $CacheDir $name
                if (Test-Path -LiteralPath $cached -PathType Leaf) {
                    Copy-Item -LiteralPath $cached -Destination $archive
                    break
                }
            }
        }
        if (!(Test-Path -LiteralPath $archive -PathType Leaf)) {
            if (Get-Command gh -ErrorAction SilentlyContinue) {
                & gh release download $version -R EasyTier/EasyTier --pattern $Asset --dir $work
                if ($LASTEXITCODE -ne 0) {
                    Remove-Item -LiteralPath $archive -Force -ErrorAction SilentlyContinue
                }
            }
            if (!(Test-Path -LiteralPath $archive -PathType Leaf)) {
                & curl.exe --fail --location --proto '=https' --proto-redir '=https' --retry 2 --output $archive "$release/$Asset"
                if ($LASTEXITCODE -ne 0) { throw "Download failed: $Asset" }
            }
        }
        if (!(Test-Hash $archive $ArchiveHash)) { throw "Archive SHA-256 mismatch: $Asset" }

        $zip = [IO.Compression.ZipFile]::OpenRead($archive)
        try {
            foreach ($file in $missing) {
                $entry = $zip.GetEntry($file.Entry)
                if (!$entry) { throw "Missing archive entry: $($file.Entry)" }
                $temporary = Join-Path $work ([IO.Path]::GetFileName($file.Path))
                [IO.Compression.ZipFileExtensions]::ExtractToFile($entry, $temporary)
                if (!(Test-Hash $temporary $file.Hash)) { throw "Binary SHA-256 mismatch: $($file.Entry)" }
            }
        } finally { $zip.Dispose() }

        foreach ($file in $missing) {
            $destination = Join-Path $repo $file.Path
            New-Item -ItemType Directory -Path (Split-Path -Parent $destination) -Force | Out-Null
            Copy-Item -LiteralPath (Join-Path $work ([IO.Path]::GetFileName($file.Path))) -Destination $destination -Force
            Write-Output "Verified $($file.Path) SHA-256 $($file.Hash)"
        }
    } finally { Remove-Item -LiteralPath $work -Recurse -Force }
}

if ($Platform -in 'Windows', 'All') {
    Install-Platform "easytier-windows-x86_64-$version.zip" 'win.zip' 'DB80FA6721DF18CD2A11DF9A9EE5061FC39D6CE2FFCA005F213EB2B5D9C8BC95' @(
        @{ Entry = 'easytier-windows-x86_64/easytier-core.exe'; Path = 'pc-hub/vendor/easytier/easytier-core.exe'
           Hash = 'E0B4C1FDB1041E179235451AD6433D691E4B2978E87E8C762DB48CB7BAA747A9' }
        @{ Entry = 'easytier-windows-x86_64/easytier-cli.exe'; Path = 'pc-hub/vendor/easytier/easytier-cli.exe'
           Hash = '2FE5D84768FA6E9942715310306F6759FC108A8F7715A446AC9E75EB6D3AC611' }
        @{ Entry = 'easytier-windows-x86_64/Packet.dll'; Path = 'pc-hub/vendor/easytier/Packet.dll'
           Hash = 'C7C03A87EAC7243CCBE331554624B18803010B740E311FC8CFDDB573096EACAC' }
    )
}
if ($Platform -in 'Android', 'All') {
    Install-Platform "easytier-linux-aarch64-$version.zip" 'linux-aarch64.zip' '61E122EB92A778F8128629EBF4E606BA9F16ADF1CA734E0B8A120CEF0CD22234' @(
        @{ Entry = 'easytier-linux-aarch64/easytier-core'; Path = 'android-client/app/src/main/jniLibs/arm64-v8a/libeasytier_core.so'
           Hash = 'BB1FB565257998ED23F8CFF03DC81D8AF4C7064D281CDC88F5B7CB5BAEB55BAE' }
    )
}
