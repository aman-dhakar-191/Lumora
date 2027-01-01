# Stops and removes Lumora Backup. Your backed-up photos and the settings stay.
# Only removing the Windows Firewall rule needs administrator rights.
param([switch]$Firewall)
$name = 'Lumora Backup'

if ($Firewall) {
    # The part that runs as administrator. The scheduled task is from versions up to 1.1.0.
    Stop-ScheduledTask -TaskName $name -ErrorAction SilentlyContinue
    Unregister-ScheduledTask -TaskName $name -Confirm:$false -ErrorAction SilentlyContinue
    Get-Process lumora-backup -ErrorAction SilentlyContinue | Stop-Process -Force
    Get-NetFirewallRule -DisplayName "$name*" -ErrorAction SilentlyContinue | Remove-NetFirewallRule
    exit
}

$exe = Join-Path $env:LOCALAPPDATA 'Programs\LumoraBackup\lumora-backup.exe'
Remove-ItemProperty -Path 'HKCU:\Software\Microsoft\Windows\CurrentVersion\Run' -Name $name -ErrorAction SilentlyContinue
Get-Process lumora-backup -ErrorAction SilentlyContinue | Where-Object { $_.Path -eq $exe } |
    Stop-Process -Force -ErrorAction SilentlyContinue
try {
    Start-Process powershell -Verb RunAs -Wait `
        -ArgumentList "-NoProfile -ExecutionPolicy Bypass -File `"$PSCommandPath`" -Firewall"
} catch {
    Write-Host 'The firewall rule was left in place.'
}
Start-Sleep -Seconds 1
Remove-Item (Split-Path $exe) -Recurse -Force -ErrorAction SilentlyContinue
Read-Host 'Removed. Press Enter to close'
