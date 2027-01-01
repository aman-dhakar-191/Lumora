# Lumora Backup

Keeps copies of your phone's photos and videos on your own Windows PC. The phone side is
Settings > Backup in Lumora (Insider build).

## Install

1. Download `lumora-backup-windows.zip` from the newest "Lumora Backup server" release and unzip it.
2. Double-click `install.cmd` (not "Run as administrator"). Windows asks for administrator permission for
   one step only, the firewall rule that lets your phone reach the PC. The program is not code-signed, so
   Windows may warn first: choose **More info > Run anyway**.
3. The setup page opens at <http://127.0.0.1:8766> (it can only be opened on the PC itself). Add a location:
   a name and a folder, on this PC or a plugged-in drive.
4. Tap **Pair a phone**. On the phone: Lumora > Settings > Backup > Add a backup location > Scan.

It runs as you, not as administrator, and starts when you sign in to Windows. Uploads wait while the PC is asleep or signed out.
Turn on BitLocker or Device encryption for the drive, and keep a second copy of the folder elsewhere:
one disk can die.

## How the phone reaches the PC

- **Home Wi-Fi:** directly.
- **USB cable:** turn on USB tethering on the phone and tap Back up now.
- **Away from home:** through a Cloudflare Tunnel (below).

### Away from home with a Cloudflare Tunnel

1. In the Cloudflare dashboard: **Networking > Tunnels > Create a tunnel**, name it, choose Windows, and run the
   shown `cloudflared` install command in an administrator terminal on the PC.
2. In the tunnel: **Routes > Add route > Published application**. Hostname `backup` on your domain, service URL
   `http://localhost:8765`. Never publish port 8766, the setup page.
3. On the setup page, under **Away from home**, save `https://backup.<your domain>`. Then pair the phone again.

Everything is encrypted before it leaves the phone, so Cloudflare sees only scrambled bytes. If Bot Fight Mode
or a challenge rule is on for the hostname, the phone will be blocked: turn it off for this hostname.
Cloudflare's terms limit serving video and large files through its proxy on the free plan, so think about
keeping big video backups to home Wi-Fi or USB.

Optional outer lock: put a Cloudflare Access application on the hostname with a **Service Auth** policy, and
paste the service token's ID and secret on the setup page before pairing.

## Update

Download the newest zip, unzip it and run `install.cmd` again. Your locations, paired phones and backed-up files
stay as they are.

## What is where

- Photos, as ordinary files: those in a Lumora album are in `<location folder>\files\Albums\<album>`, the rest in
  `<location folder>\files\<the phone's folders>`. A photo in two albums is kept once, in one of them. `index.jsonl` beside them records
  hashes, albums and what was deleted on the phone.
- Settings, paired phones and the log: `%APPDATA%\LumoraBackup`.

## How it works

- Each file is known by its SHA-256, so it is stored once per location, whatever it is called.
- Each phone gets its own key at pairing (from the one-time QR code). Every request and answer is AES-256-GCM
  sealed with it (`wire.go`). Removing the phone on the setup page ends its access.
- Deleting on the phone never deletes from the backup. It only marks the file, and Restore skips marked files
  unless asked.
- To clear clutter, use **Clean up** on the phone. What you remove there waits 30 days in a bin, where it can be
  brought back (on the phone, or with **Bring them all back** on the setup page), and is then deleted for good.
  Removing needs the same Approve click on the PC as a restore.
- Restore can require an Approve click on the PC (on by default, per location).

## Develop

    go test ./...
    GOOS=windows GOARCH=amd64 go build -ldflags "-s -w -H=windowsgui" -o lumora-backup.exe .
