# Stops and removes Lumora Backup. Your backed-up photos and the settings stay.
$me = [Security.Principal.WindowsIdentity]::GetCurrent()
if (-not ([Security.Principal.WindowsPrincipal]$me).IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)) {
    Start-Process powershell -Verb RunAs -ArgumentList "-NoProfile -ExecutionPolicy Bypass -File `"$PSCommandPath`""
    exit
}
$exe = Join-Path $env:LOCALAPPDATA 'Programs\LumoraBackup\lumora-backup.exe'
Stop-ScheduledTask -TaskName 'Lumora Backup' -ErrorAction SilentlyContinue
Unregister-ScheduledTask -TaskName 'Lumora Backup' -Confirm:$false -ErrorAction SilentlyContinue
Get-Process lumora-backup -ErrorAction SilentlyContinue | Where-Object { $_.Path -eq $exe } | Stop-Process -Force
Get-NetFirewallRule -DisplayName 'Lumora Backup*' -ErrorAction SilentlyContinue | Remove-NetFirewallRule
Start-Sleep -Seconds 1
Remove-Item (Split-Path $exe) -Recurse -Force -ErrorAction SilentlyContinue
Read-Host 'Removed. Press Enter to close'
