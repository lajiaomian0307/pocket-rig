# Internal bridge. Arguments supplied by games and pairing travel via env, never -Command.
param([Parameter(Mandatory)][ValidateSet('shortcut','icon','credential','save-credential')][string]$Operation)
$ErrorActionPreference='Stop'
[Console]::OutputEncoding=New-Object System.Text.UTF8Encoding($false)
switch ($Operation) {
    'save-credential' {
        if (![Console]::IsInputRedirected) { throw 'Expected a private input pipe.' }
        try {
            [Console]::InputEncoding=New-Object System.Text.UTF8Encoding($false)
            $inputData=[Console]::In.ReadToEnd() | ConvertFrom-Json
            if (!$inputData.username -or !$inputData.password) { throw 'Invalid credential' }
            $secret=ConvertTo-SecureString $inputData.password -AsPlainText -Force
            $credential=[PSCredential]::new($inputData.username,$secret)
            . "$PSScriptRoot\windows-common.ps1"
            Save-ApolloCredential $credential $env:GC_INPUT_FILE
        } catch { throw 'Credential storage failed.' }
    }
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
