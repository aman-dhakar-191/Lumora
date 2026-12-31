# Installs Lumora Backup for this Windows user, starts it now and at every sign-in.
# Asks for administrator rights once, to let phones on your home network or USB cable reach it.
$ErrorActionPreference = 'Stop'
$me = [Security.Principal.WindowsIdentity]::GetCurrent()
if (-not ([Security.Principal.WindowsPrincipal]$me).IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)) {
    Start-Process powershell -Verb RunAs -ArgumentList "-NoProfile -ExecutionPolicy Bypass -File `"$PSCommandPath`""
    exit
}
try {
    $source = Join-Path $PSScriptRoot 'lumora-backup.exe'
    $dir = Join-Path $env:LOCALAPPDATA 'Programs\LumoraBackup'
    $exe = Join-Path $dir 'lumora-backup.exe'
    Stop-ScheduledTask -TaskName 'Lumora Backup' -ErrorAction SilentlyContinue
    Get-Process lumora-backup -ErrorAction SilentlyContinue | Where-Object { $_.Path -eq $exe } | Stop-Process -Force
    Start-Sleep -Seconds 1
    New-Item -ItemType Directory -Force $dir | Out-Null
    Copy-Item $source $exe -Force
    Unblock-File $exe

    $user = $me.Name
    $action = New-ScheduledTaskAction -Execute $exe
    $trigger = New-ScheduledTaskTrigger -AtLogOn -User $user
    $settings = New-ScheduledTaskSettingsSet -AllowStartIfOnBatteries -DontStopIfGoingOnBatteries `
        -ExecutionTimeLimit ([TimeSpan]::Zero) -RestartCount 3 -RestartInterval (New-TimeSpan -Minutes 1)
    $principal = New-ScheduledTaskPrincipal -UserId $user -LogonType Interactive -RunLevel Limited
    Register-ScheduledTask -TaskName 'Lumora Backup' -Action $action -Trigger $trigger -Settings $settings -Principal $principal -Force | Out-Null

    Get-NetFirewallRule -DisplayName 'Lumora Backup*' -ErrorAction SilentlyContinue | Remove-NetFirewallRule
    # Only devices on the same network (Wi-Fi or a USB cable), never the internet.
    foreach ($protocol in 'TCP', 'UDP') {
        New-NetFirewallRule -DisplayName "Lumora Backup ($protocol)" -Direction Inbound -Action Allow -Protocol $protocol `
            -LocalPort 8765 -Program $exe -RemoteAddress LocalSubnet -Profile Any | Out-Null
    }

    Start-ScheduledTask -TaskName 'Lumora Backup'
    Start-Sleep -Seconds 2
    Write-Host 'Lumora Backup is running. Opening http://127.0.0.1:8766'
    Start-Process explorer.exe 'http://127.0.0.1:8766'
} catch {
    Write-Host "Install failed: $_" -ForegroundColor Red
}
Read-Host 'Press Enter to close'
