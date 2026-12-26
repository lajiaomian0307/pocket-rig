[CmdletBinding()]
param([string]$Apk)
$ErrorActionPreference='Stop'
$repository=Split-Path $PSScriptRoot
if (!$Apk) { $Apk=Join-Path $repository 'android-client\app\build\outputs\apk\debug\app-debug.apk' }
$tools=Join-Path $repository '.toolchains\android\sdk\build-tools\36.0.0'
$file=Get-Item -LiteralPath $Apk
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip=[IO.Compression.ZipFile]::OpenRead($file.FullName)
try {
    $entry=$zip.GetEntry('lib/arm64-v8a/libmoonlight-core.so')
    if (!$entry) { throw 'Missing arm64-v8a moonlight-core.' }
    $stream=$entry.Open()
    try {
        $reader=[IO.BinaryReader]::new($stream)
        $header=$reader.ReadBytes(20)
        # ELF64 little-endian, ET_DYN, EM_AARCH64.
        if ([BitConverter]::ToString($header,0,6) -ne '7F-45-4C-46-02-01' -or
            [BitConverter]::ToString($header,16,4) -ne '03-00-B7-00') { throw 'Invalid ARM64 ELF header.' }
    } finally { $stream.Dispose() }
    Write-Output "$($entry.FullName) $($entry.Length) bytes"
} finally { $zip.Dispose() }
& "$repository\.toolchains\android\jdk-17\bin\java.exe" -jar "$tools\lib\apksigner.jar" verify --verbose $file.FullName
if ($LASTEXITCODE -ne 0) { throw 'Signature verification failed.' }
& "$tools\aapt.exe" dump badging $file.FullName | Select-String '^(package|sdkVersion|targetSdkVersion|launchable-activity|native-code):' | ForEach-Object { $_.Line }
if ($LASTEXITCODE -ne 0) { throw 'Cannot inspect APK.' }
Write-Output "$($file.FullName) $($file.Length) bytes"
Write-Output "SHA256 $((Get-FileHash $file.FullName).Hash)"
