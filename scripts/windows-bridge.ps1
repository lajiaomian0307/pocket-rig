# Internal bridge. Arguments supplied by games and pairing travel via env, never -Command.
param([Parameter(Mandatory)][ValidateSet('shortcut','icon','credential')][string]$Operation)
$ErrorActionPreference='Stop'
[Console]::OutputEncoding=New-Object System.Text.UTF8Encoding($false)
switch ($Operation) {
    'shortcut' {
        . "$PSScriptRoot\windows-common.ps1"
        Read-GameShortcut $env:GC_INPUT_FILE | ConvertTo-Json -Compress
    }
    'icon' {
        Add-Type -AssemblyName System.Drawing
        $icon=[System.Drawing.Icon]::ExtractAssociatedIcon($env:GC_INPUT_FILE)
        if (!$icon) { throw 'No icon' }
        $stream=New-Object IO.MemoryStream
        try {
            $bitmap=$icon.ToBitmap()
            $bitmap.Save($stream,[System.Drawing.Imaging.ImageFormat]::Png)
            [Convert]::ToBase64String($stream.ToArray())
        } finally {
            if ($bitmap) { $bitmap.Dispose() }
            $icon.Dispose()
            $stream.Dispose()
        }
    }
    'credential' {
        if (![Console]::IsOutputRedirected) { throw 'Internal operation only.' }
        Add-Type -AssemblyName System.Security
        $encrypted=[IO.File]::ReadAllBytes($env:GC_INPUT_FILE)
        $bytes=[Security.Cryptography.ProtectedData]::Unprotect($encrypted,$null,'CurrentUser')
        try { [Text.Encoding]::UTF8.GetString($bytes) }
        finally { [Array]::Clear($bytes,0,$bytes.Length) }
    }
}
