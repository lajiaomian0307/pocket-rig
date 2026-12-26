[CmdletBinding(SupportsShouldProcess)]
param(
    [ValidateNotNullOrEmpty()][string]$Root,
    [ValidateRange(26,99)][int]$CompileSdk=36,
    [ValidatePattern('^\d{2}\.\d+\.\d+$')][string]$BuildTools='36.0.0',
    [ValidatePattern('^\d{2}\.\d+\.\d+$')][string]$NdkVersion='27.0.12077973',
    [switch]$AcceptLicenses
)
$ErrorActionPreference='Stop'
if (!$Root) { $Root=Join-Path (Split-Path $PSScriptRoot) '.toolchains\android' }
if ($Root -notmatch '^[A-Za-z]:\\' -or $Root -match '[;!%"]') { throw 'Root must be an absolute local directory without shell delimiters.' }
$Root=[IO.Path]::GetFullPath($Root).TrimEnd('\')
if ($Root.Length -lt 4) { throw 'Use a dedicated directory, not a drive root.' }
$jdk="$Root\jdk-17"
$sdk="$Root\sdk"
$tools="$sdk\cmdline-tools\latest"
$manager="$tools\bin\sdkmanager.bat"
$cache="$Root\downloads"
$packages=@('platform-tools',"platforms;android-$CompileSdk","build-tools;$BuildTools","ndk;$NdkVersion")
Write-Output "Temurin 17 | CLI 13114758 | $($packages -join ', ') | $Root"
if (!$PSCmdlet.ShouldProcess($Root,'安装隔离的 Android 编译环境')) { return }

function Install-VerifiedZip([string]$Url,[string]$Sha,[string]$File,[string]$Destination,[string]$Check) {
    if (Test-Path -LiteralPath $Destination) { throw "Incomplete or unknown installation at $Destination. Use a separate -Root." }
    if ($Sha -notmatch '^[a-f0-9]{64}$' -or $Url -notmatch '^https://(github\.com/adoptium/temurin17-binaries/releases/download/|dl\.google\.com/android/repository/)') { throw 'Invalid download metadata.' }
    $zip=Join-Path $cache $File
    if (!(Test-Path -LiteralPath $zip) -or (Get-FileHash -LiteralPath $zip).Hash -ne $Sha) {
        curl.exe -fLsS --retry 3 --proto '=https' --proto-redir '=https' -o $zip $Url
        if ($LASTEXITCODE -ne 0 -or (Get-FileHash -LiteralPath $zip).Hash -ne $Sha) { throw "Download or SHA-256 failed for $File" }
    }
    $stage=Join-Path $cache ([guid]::NewGuid().ToString())
    Expand-Archive -LiteralPath $zip -DestinationPath $stage
    $folders=@(Get-ChildItem -LiteralPath $stage -Directory)
    if ($folders.Count -ne 1 -or !(Test-Path -LiteralPath (Join-Path $folders[0].FullName $Check))) { throw 'Unexpected package structure.' }
    $null=[IO.Directory]::CreateDirectory((Split-Path $Destination))
    $source=(Resolve-Path -LiteralPath $folders[0].FullName).Path
    if (!$source.StartsWith("$stage\",[StringComparison]::OrdinalIgnoreCase) -or !$Destination.StartsWith("$Root\",[StringComparison]::OrdinalIgnoreCase)) { throw 'Unexpected staging path.' }
    [IO.Directory]::Move($source,$Destination)
    [IO.Directory]::Delete($stage)
}
$null=[IO.Directory]::CreateDirectory($cache)
if (!(Test-Path -LiteralPath "$jdk\bin\javac.exe")) {
    $assets=Invoke-RestMethod 'https://api.adoptium.net/v3/assets/latest/17/hotspot?architecture=x64&image_type=jdk&os=windows&vendor=eclipse' -TimeoutSec 45
    $package=@($assets)[0].binary.package
    Install-VerifiedZip $package.link $package.checksum 'temurin17.zip' $jdk 'bin\javac.exe'
}
if (!(Select-String -LiteralPath "$jdk\release" -Pattern '^JAVA_VERSION="17(\.|")' -Quiet)) { throw 'Expected JDK 17.' }
if (!(Test-Path -LiteralPath $manager)) {
    Install-VerifiedZip 'https://dl.google.com/android/repository/commandlinetools-win-13114758_latest.zip' '98b565cb657b012dae6794cefc0f66ae1efb4690c699b78a614b4a6a3505b003' 'commandline-tools.zip' $tools 'bin\sdkmanager.bat'
}
$activation=@'
$env:JAVA_HOME=Join-Path $PSScriptRoot 'jdk-17'
$env:ANDROID_HOME=Join-Path $PSScriptRoot 'sdk'
$env:ANDROID_SDK_ROOT=$env:ANDROID_HOME
$env:ANDROID_USER_HOME=Join-Path $PSScriptRoot 'user'
$env:GRADLE_USER_HOME=Join-Path $PSScriptRoot 'gradle'
$paths=@("$env:JAVA_HOME\bin","$env:ANDROID_HOME\cmdline-tools\latest\bin","$env:ANDROID_HOME\platform-tools")
$env:Path=($paths + @($env:Path -split ';' | Where-Object { $_ -notin $paths })) -join ';'
'@
$activate=Join-Path $Root 'activate.ps1'
[IO.File]::WriteAllText($activate,$activation,[Text.Encoding]::UTF8)
$previous=@{}
foreach ($key in 'JAVA_HOME','ANDROID_HOME','ANDROID_SDK_ROOT','ANDROID_USER_HOME','GRADLE_USER_HOME','Path') {
    $previous[$key]=[Environment]::GetEnvironmentVariable($key,'Process')
}
try {
    . $activate
    $expected=@("$sdk\platform-tools\adb.exe","$sdk\platforms\android-$CompileSdk\android.jar","$sdk\build-tools\$BuildTools\aapt2.exe","$sdk\ndk\$NdkVersion\ndk-build.cmd")
    $missing=@(for ($i=0;$i -lt $expected.Count;$i++) { if (!(Test-Path -LiteralPath $expected[$i])) { $packages[$i] } })
    if ($missing.Count) {
        $proxyArgs=@()
        if ($env:HTTPS_PROXY) {
            $proxy=[uri]$env:HTTPS_PROXY
            if ($proxy.Scheme -eq 'http') { $proxyArgs=@('--proxy=http',"--proxy_host=$($proxy.Host)","--proxy_port=$($proxy.Port)") }
        }
        if ($AcceptLicenses) { 1..100 | ForEach-Object { 'y' } | & $manager "--sdk_root=$sdk" @proxyArgs --licenses }
        else { & $manager "--sdk_root=$sdk" @proxyArgs --licenses }
        if ($LASTEXITCODE -ne 0) { throw 'SDK license step failed.' }
        & $manager "--sdk_root=$sdk" @proxyArgs @missing
        if ($LASTEXITCODE -ne 0) { throw 'SDK package installation failed.' }
    }
    foreach ($file in $expected) { if (!(Test-Path -LiteralPath $file)) { throw "Missing $file" } }
} finally {
    foreach ($key in $previous.Keys) { [Environment]::SetEnvironmentVariable($key,$previous[$key],'Process') }
}
Write-Output "Activate in this shell only: . '$activate'"
