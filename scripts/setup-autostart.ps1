[CmdletBinding(SupportsShouldProcess)]
param(
    [Parameter(Mandatory,ParameterSetName='Install')][switch]$Install,
    [Parameter(Mandatory,ParameterSetName='Uninstall')][switch]$Uninstall,
    [Parameter(Mandatory,ParameterSetName='Status')][switch]$Status,
    [switch]$Json
)
$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = New-Object System.Text.UTF8Encoding($false)

$taskName = 'GameConnectorElevatedAutostart'
$repo = Split-Path -Parent $PSScriptRoot
$packaged = (Split-Path $repo -Leaf) -eq 'app-assets' -and
    (Split-Path (Split-Path $repo -Parent) -Leaf) -eq 'resources'
$desktop = Join-Path $repo 'pc-hub\desktop'
$electronRoot = Join-Path $repo 'pc-hub\node_modules\electron'
$electron = Join-Path $electronRoot 'dist\electron.exe'
$pathFile = Join-Path $electronRoot 'path.txt'
if (!(Test-Path -LiteralPath $electron -PathType Leaf) -and (Test-Path -LiteralPath $pathFile -PathType Leaf)) {
    $relative = [IO.File]::ReadAllText($pathFile).Trim()
    if ($relative -match '^[\w.-]+\.exe$') { $electron = Join-Path $electronRoot "dist\$relative" }
}
if ($packaged) {
    $desktop = Split-Path (Split-Path $repo -Parent) -Parent
    $electron = Join-Path $desktop 'PocketRig.exe'
}
$identity = [Security.Principal.WindowsIdentity]::GetCurrent()
$result = [ordered]@{
    ok=$false; taskName=$taskName; action=$PSCmdlet.ParameterSetName; whatIf=[bool]$WhatIfPreference
    installed=$null; changed=$false; state=$null; runLevel='Highest'
    user=$identity.Name; executable=$electron; workingDirectory=$desktop; error=$null
}
function Get-AutostartTask {
    try { Get-ScheduledTask -TaskName $taskName -TaskPath '\' -ErrorAction Stop }
    catch {
        if ($_.CategoryInfo.Category -ne 'ObjectNotFound') { throw }
    }
}

try {
    if ($Status) {
        $task = Get-AutostartTask
        $result.installed = [bool]$task
        $result.state = if ($task) { [string]$task.State } else { 'Missing' }
        $result.runLevel = if ($task) { [string]$task.Principal.RunLevel } else { $null }
    } elseif (!$WhatIfPreference -and $PSCmdlet.ShouldProcess($taskName, $result.action)) {
        $admin = [Security.Principal.WindowsPrincipal]::new($identity)
        if (!$admin.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)) {
            throw 'Run this command in an elevated PowerShell window.'
        }
        if ($Install) {
            if (!(Test-Path -LiteralPath $electron -PathType Leaf) -or
                (!$packaged -and !(Test-Path -LiteralPath (Join-Path $desktop 'dist\main.js') -PathType Leaf))) {
                throw 'Electron desktop build is missing. Run npm ci and npm run build in pc-hub.'
            }
            $launchArgs = @{ Execute=$electron; WorkingDirectory=$desktop }
            if (!$packaged) { $launchArgs.Argument = '.' }
            $action = New-ScheduledTaskAction @launchArgs
            $trigger = New-ScheduledTaskTrigger -AtLogOn -User $identity.Name
            $principal = New-ScheduledTaskPrincipal -UserId $identity.Name -LogonType Interactive -RunLevel Highest
            $settingsArgs = @{ AllowStartIfOnBatteries=$true; DontStopIfGoingOnBatteries=$true
                ExecutionTimeLimit=[TimeSpan]::Zero; MultipleInstances='IgnoreNew' }
            $settings = New-ScheduledTaskSettingsSet @settingsArgs
            $taskArgs = @{ TaskName=$taskName; TaskPath='\'; Action=$action; Trigger=$trigger
                Principal=$principal; Settings=$settings; Description='Start Game Connector at interactive logon.' }
            $null = Register-ScheduledTask @taskArgs -Force
            $result.installed = $true
            $result.changed = $true
        } else {
            $task = Get-AutostartTask
            if ($task) {
                Unregister-ScheduledTask -InputObject $task -Confirm:$false
                $result.changed = $true
            }
            $result.installed = $false
        }
    }
    $result.ok = $true
} catch { $result.error = $_.Exception.Message }

if ($Json) { $result | ConvertTo-Json -Compress }
else { [pscustomobject]$result | Format-List }
if (!$result.ok) { exit 1 }
