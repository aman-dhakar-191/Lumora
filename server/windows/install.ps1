# Installs Lumora Backup for the person signed in to this PC. The program, and starting it at sign-in, both
# run as that person. Only the Windows Firewall rule (so phones can reach the PC) needs administrator
# rights, and this script asks for them for that one step.
param([switch]$Firewall, [string]$Program)
$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'
$name = 'Lumora Backup'

if ($Firewall) {
    # The part that runs as administrator.
    try {
        # Versions up to 1.1.0 started it with a scheduled task, set up from an administrator window.
        if (Get-ScheduledTask -TaskName $name -ErrorAction SilentlyContinue) {
            Stop-ScheduledTask -TaskName $name -ErrorAction SilentlyContinue
            Unregister-ScheduledTask -TaskName $name -Confirm:$false
        }
        Get-Process lumora-backup -ErrorAction SilentlyContinue | Stop-Process -Force
        Get-NetFirewallRule -DisplayName "$name*" -ErrorAction SilentlyContinue | Remove-NetFirewallRule
        # Also drops the "block" rule left behind if a Windows Firewall question was ever dismissed.
        Get-NetFirewallApplicationFilter -Program $Program -ErrorAction SilentlyContinue |
            Get-NetFirewallRule | Remove-NetFirewallRule
        # Only devices on the same network (Wi-Fi or a USB cable), never the internet.
        foreach ($protocol in 'TCP', 'UDP') {
            New-NetFirewallRule -DisplayName "$name ($protocol)" -Direction Inbound -Action Allow -Protocol $protocol `
                -LocalPort 8765 -Program $Program -RemoteAddress LocalSubnet -Profile Any | Out-Null
        }
        exit 0
    } catch {
        Write-Host "Could not add the firewall rule: $_" -ForegroundColor Red
        Start-Sleep -Seconds 10
        exit 1
    }
}

try {
    $me = [Security.Principal.WindowsIdentity]::GetCurrent()
    $admin = ([Security.Principal.WindowsPrincipal]$me).IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)
    # Who is at the desktop. Run as another account, everything would be installed for that account.
    $desktop = @(Get-CimInstance Win32_Process -Filter "Name='explorer.exe'" |
        ForEach-Object { (Invoke-CimMethod -InputObject $_ -MethodName GetOwnerSid).Sid })
    if ($admin -and $desktop.Count -gt 0 -and $desktop -notcontains $me.User.Value) {
        throw 'This window belongs to another account. Close it and double-click install.cmd, without "Run as administrator".'
    }

    $source = Join-Path $PSScriptRoot 'lumora-backup.exe'
    $dir = Join-Path $env:LOCALAPPDATA 'Programs\LumoraBackup'
    $exe = Join-Path $dir 'lumora-backup.exe'
    Get-Process lumora-backup -ErrorAction SilentlyContinue | Where-Object { $_.Path -eq $exe } |
        Stop-Process -Force -ErrorAction SilentlyContinue

    Write-Host 'Windows now asks for administrator permission, only for the firewall rule that lets your phone reach this PC.'
    $reachable = $false
    try {
        $step = Start-Process powershell -Verb RunAs -Wait -PassThru `
            -ArgumentList "-NoProfile -ExecutionPolicy Bypass -File `"$PSCommandPath`" -Firewall -Program `"$exe`""
        $reachable = $step.ExitCode -eq 0
    } catch { }

    Start-Sleep -Seconds 1
    New-Item -ItemType Directory -Force $dir | Out-Null
    Copy-Item $source $exe -Force
    Unblock-File $exe

    # Start at sign-in, as this user.
    $run = 'HKCU:\Software\Microsoft\Windows\CurrentVersion\Run'
    if (-not (Test-Path $run)) { New-Item -Path $run -Force | Out-Null }
    Set-ItemProperty -Path $run -Name $name -Value "`"$exe`""

    # Start it now. From an administrator window, hand it to Explorer so that it does not run as administrator.
    if ($admin -and $desktop.Count -gt 0) {
        Start-Process explorer.exe -ArgumentList "`"$exe`""
    } else {
        Start-Process $exe
    }

    # Say it is running only once the setup page answers.
    $data = Join-Path $env:APPDATA 'LumoraBackup'
    $port = 8766
    $settings = Join-Path $data 'server.json'
    if (Test-Path $settings) { $port = (Get-Content $settings -Raw | ConvertFrom-Json).adminPort }
    $page = "http://127.0.0.1:$port"
    $up = $false
    foreach ($try in 1..30) {
        Start-Sleep -Milliseconds 500
        if (-not (Get-Process lumora-backup -ErrorAction SilentlyContinue)) { continue }
        try { Invoke-WebRequest -UseBasicParsing "$page/" -TimeoutSec 2 | Out-Null; $up = $true; break } catch { }
    }
    if (-not $up) {
        Write-Host 'Lumora Backup did not start.' -ForegroundColor Red
        $log = Join-Path $data 'server.log'
        if (Test-Path $log) {
            Write-Host "Last lines of $log"
            Get-Content $log -Tail 8
        } else {
            Write-Host 'It wrote no log. Windows may have blocked it: see Windows Security > Virus & threat protection > Protection history.'
        }
    } else {
        Write-Host "Lumora Backup is running as $($me.Name). Opening $page"
        if (-not $reachable) {
            Write-Host 'The firewall rule was not added, so your phone may not reach this PC. Run install.cmd again and choose Yes.' -ForegroundColor Yellow
        }
        Start-Process explorer.exe $page
    }
} catch {
    Write-Host "Install failed: $_" -ForegroundColor Red
}
Read-Host 'Press Enter to close'
