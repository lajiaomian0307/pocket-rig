# Use a temporary drive alias for ndk-build (GNU make rejects spaces in paths).
$ErrorActionPreference='Stop'
$repository=Split-Path $PSScriptRoot
$activation=Join-Path $repository '.toolchains\android\activate.ps1'
if (!(Test-Path -LiteralPath $activation)) { throw 'Run scripts\setup-android-toolchain.ps1 first.' }
$drive=$null
$code=1
$previous=@{}
foreach ($key in 'JAVA_HOME','ANDROID_HOME','ANDROID_SDK_ROOT','ANDROID_USER_HOME','GRADLE_USER_HOME','Path') {
    $previous[$key]=[Environment]::GetEnvironmentVariable($key,'Process')
}
try {
    if ($repository -match '\s') {
        foreach ($n in 71..90) {
            $candidate=([string][char]$n)+':'
            if (Test-Path "$candidate\") { continue }
            subst.exe $candidate $repository | Out-Null
            if ($LASTEXITCODE -eq 0) { $drive=$candidate; break }
        }
        if (!$drive) { throw 'No temporary drive letter available.' }
        $repository="$drive\"
    }
    Push-Location (Join-Path $repository 'android-client')
    try {
        . (Join-Path $repository '.toolchains\android\activate.ps1')
        & .\gradlew.bat @args --no-daemon --console=plain --max-workers=6
        $code=$LASTEXITCODE
    } finally { Pop-Location }
} finally {
    foreach ($key in $previous.Keys) { [Environment]::SetEnvironmentVariable($key,$previous[$key],'Process') }
    if ($drive) { subst.exe $drive /D | Out-Null }
}
exit $code
