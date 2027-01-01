package main

// What makes the program a Windows app: it installs itself for the signed-in user, starts at sign-in, opens
// its page in a window of its own, and restarts after an update. Only the firewall rule needs administrator
// rights.

import (
	_ "embed"
	"errors"
	"fmt"
	"log"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"syscall"
	"time"
	"unsafe"
)

const (
	appName = "Lumora Backup"
	runKey  = `HKCU\Software\Microsoft\Windows\CurrentVersion\Run`
)

// hidden runs a Windows tool without a console window appearing.
func hidden(name string, args ...string) *exec.Cmd {
	cmd := exec.Command(name, args...)
	cmd.SysProcAttr = &syscall.SysProcAttr{HideWindow: true, CreationFlags: 0x08000000}
	return cmd
}

func powershell(script string) (string, error) {
	out, err := hidden("powershell", "-NoProfile", "-NonInteractive", "-Command", script).CombinedOutput()
	return strings.TrimSpace(string(out)), err
}

func quoted(s string) string { return "'" + strings.ReplaceAll(s, "'", "''") + "'" }

func installDir() string {
	return filepath.Join(os.Getenv("LOCALAPPDATA"), "Programs", "LumoraBackup")
}

func installedExe() string { return filepath.Join(installDir(), programName) }

func installed() bool {
	self, err := os.Executable()
	return err == nil && strings.EqualFold(filepath.Dir(self), installDir())
}

// stopCopies ends copies of the program running from target.
func stopCopies(target string) {
	powershell(fmt.Sprintf("Get-Process | Where-Object { $_.Path -eq %s -and $_.Id -ne %d } | Stop-Process -Force",
		quoted(target), os.Getpid()))
}

// otherAccount is true in an administrator window of an account other than the one at the desktop, where
// everything would be installed for the wrong person.
func otherAccount() bool {
	out, _ := powershell(`$me = [Security.Principal.WindowsIdentity]::GetCurrent()
if (([Security.Principal.WindowsPrincipal]$me).IsInRole('Administrators')) {
  $desk = @(Get-CimInstance Win32_Process -Filter "Name='explorer.exe'" | ForEach-Object { (Invoke-CimMethod -InputObject $_ -MethodName GetOwnerSid).Sid })
  if ($desk.Count -gt 0 -and $desk -notcontains $me.User.Value) { 'other' }
}`)
	return out == "other"
}

func ruleName(protocol string) string { return appName + " (" + protocol + ")" }

// firewallReady is true when both rules let target through and nothing is left over from version 1.1.0 or older.
func firewallReady(target string) bool {
	for _, protocol := range []string{"TCP", "UDP"} {
		out, err := hidden("netsh", "advfirewall", "firewall", "show", "rule", "name="+ruleName(protocol), "verbose").Output()
		if err != nil || !strings.Contains(strings.ToLower(string(out)), strings.ToLower(target)) {
			return false
		}
	}
	return hidden("schtasks", "/Query", "/TN", appName).Run() != nil
}

// setFirewall runs as administrator: it lets phones on the same network (Wi-Fi or a USB cable) reach target,
// never the internet, or takes that back.
func setFirewall(target string, allow bool) error {
	// Versions up to 1.1.0 started from a scheduled task, set up as administrator.
	hidden("schtasks", "/End", "/TN", appName).Run()
	hidden("schtasks", "/Delete", "/TN", appName, "/F").Run()
	// Not when removing: -uninstall runs from target, and would be stopped before it finished.
	if allow {
		stopCopies(target)
	}
	// Also drops the "block" rule left behind if a Windows Firewall question was ever dismissed.
	hidden("netsh", "advfirewall", "firewall", "delete", "rule", "name=all", "program="+target).Run()
	for _, protocol := range []string{"TCP", "UDP"} {
		hidden("netsh", "advfirewall", "firewall", "delete", "rule", "name="+ruleName(protocol)).Run()
		if !allow {
			continue
		}
		out, err := hidden("netsh", "advfirewall", "firewall", "add", "rule", "name="+ruleName(protocol), "dir=in",
			"action=allow", "protocol="+protocol, "localport=8765", "program="+target, "remoteip=localsubnet",
			"profile=any").CombinedOutput()
		if err != nil {
			return fmt.Errorf("%v: %s", err, out)
		}
	}
	return nil
}

// asAdministrator runs this program again with Windows' permission prompt, and waits.
func asAdministrator(args ...string) error {
	self, err := os.Executable()
	if err != nil {
		return err
	}
	list := make([]string, len(args))
	for i, a := range args {
		if strings.Contains(a, " ") {
			a = `"` + a + `"`
		}
		list[i] = quoted(a)
	}
	_, err = powershell(fmt.Sprintf("$ErrorActionPreference = 'Stop'; Start-Process -FilePath %s -ArgumentList %s -Verb RunAs -Wait",
		quoted(self), strings.Join(list, ",")))
	return err
}

func copyProgram(from, to string) error {
	data, err := os.ReadFile(from)
	if err != nil {
		return err
	}
	// A copy that was just stopped can hold the file for a moment.
	for try := 0; ; try++ {
		if err = os.WriteFile(to, data, 0o700); err == nil || try == 20 {
			return err
		}
		time.Sleep(250 * time.Millisecond)
	}
}

//go:embed ui/icon.ico
var icon []byte

func shortcutPath() string {
	return filepath.Join(os.Getenv("APPDATA"), "Microsoft", "Windows", "Start Menu", "Programs", appName+".lnk")
}

// install copies this program into the user's own programs, sets it to start at sign-in, adds it to the Start
// menu and starts it. It is what opening a downloaded copy does.
func install() error {
	if otherAccount() {
		return errors.New("Open this again without \"Run as administrator\", so it installs for you.")
	}
	self, err := os.Executable()
	if err != nil {
		return err
	}
	target := installedExe()
	stopCopies(target)
	if !firewallReady(target) {
		if err := asAdministrator("-firewall", target); err != nil {
			log.Printf("firewall: %v", err)
		}
	}
	if err := os.MkdirAll(installDir(), 0o700); err != nil {
		return err
	}
	if err := copyProgram(self, target); err != nil {
		return fmt.Errorf("couldn't install: %w", err)
	}
	if out, err := hidden("reg", "add", runKey, "/v", appName, "/t", "REG_SZ", "/d", `"`+target+`" -background`, "/f").CombinedOutput(); err != nil {
		return fmt.Errorf("couldn't set it to start at sign-in: %v %s", err, out)
	}
	ico := filepath.Join(installDir(), "icon.ico")
	os.WriteFile(ico, icon, 0o600)
	powershell(fmt.Sprintf("$s = (New-Object -ComObject WScript.Shell).CreateShortcut(%s); $s.TargetPath = %s; $s.IconLocation = %s; $s.Save()",
		quoted(shortcutPath()), quoted(target), quoted(ico)))

	if err := exec.Command(target).Start(); err != nil {
		return fmt.Errorf("couldn't start: %w", err)
	}
	data, err := os.UserConfigDir()
	if err != nil {
		return err
	}
	data = filepath.Join(data, "LumoraBackup")
	cfg, err := loadConfig(data)
	if err != nil {
		return err
	}
	if !waitForVersion(fmt.Sprintf("http://127.0.0.1:%d", cfg.AdminPort), version, 30*time.Second) {
		text, _ := os.ReadFile(filepath.Join(data, "server.log"))
		lines := strings.Split(strings.TrimSpace(string(text)), "\n")
		return fmt.Errorf("Lumora Backup did not start.\n\n%s", strings.Join(lines[max(0, len(lines)-4):], "\n"))
	}
	if !firewallReady(target) {
		return errors.New("Lumora Backup is running, but the firewall rule was not added, so your phone may not reach this PC. Open the downloaded file again and choose Yes.")
	}
	return nil
}

func uninstallApp() {
	hidden("reg", "delete", runKey, "/v", appName, "/f").Run()
	os.Remove(shortcutPath())
	stopCopies(installedExe())
	if err := asAdministrator("-firewall", installedExe(), "-firewall-remove"); err != nil {
		log.Printf("firewall: %v", err)
	}
	// A running program can't delete its own folder, so a command does it once this one has ended. It tries
	// for a while, as Windows can hold the file a little longer.
	cmd := exec.Command("cmd")
	cmd.SysProcAttr = &syscall.SysProcAttr{HideWindow: true, CreationFlags: 0x08000000,
		CmdLine: fmt.Sprintf(`cmd /c for /l %%i in (1,1,30) do @if exist "%[1]s" (ping -n 2 127.0.0.1 >nul & rmdir /s /q "%[1]s")`, installDir())}
	cmd.Dir = os.TempDir()
	if err := cmd.Start(); err != nil {
		log.Printf("removing the program: %v", err)
	}
	showError(appName + " was removed. Your backed-up photos and its settings are still there.")
}

// openWindow shows the page in its own window, without a browser's address bar and tabs, using Edge, which
// comes with Windows. Without Edge it opens in the default browser.
func openWindow(page string) {
	if quiet() {
		return
	}
	for _, base := range []string{os.Getenv("ProgramFiles(x86)"), os.Getenv("ProgramFiles"), os.Getenv("LOCALAPPDATA")} {
		edge := filepath.Join(base, "Microsoft", "Edge", "Application", "msedge.exe")
		if _, err := os.Stat(edge); base != "" && err == nil {
			if exec.Command(edge, "--app="+page, "--window-size=820,940").Start() == nil {
				return
			}
		}
	}
	hidden("rundll32", "url.dll,FileProtocolHandler", page).Start()
}

func openFolder(dir string) error { return exec.Command("explorer", dir).Start() }

// quiet is set by automated checks, which have nobody to press OK or close a window.
func quiet() bool { return os.Getenv("LUMORA_QUIET") != "" }

var messageBox = syscall.NewLazyDLL("user32.dll").NewProc("MessageBoxW")

func showError(message string) {
	log.Print(message)
	if quiet() {
		return
	}
	text, _ := syscall.UTF16PtrFromString(message)
	title, _ := syscall.UTF16PtrFromString(appName)
	messageBox.Call(0, uintptr(unsafe.Pointer(text)), uintptr(unsafe.Pointer(title)), 0x40)
}

// restartAs swaps in the verified program, closes this one's ports and starts it. If the new one doesn't
// answer, the old one is put back and started, and that version is not tried again.
func restartAs(u *updater, program []byte, next, page string, closeAll func()) error {
	exe, err := os.Executable()
	if err != nil {
		return err
	}
	check := func(path string) (string, error) {
		out, err := hidden(path, "-selfcheck").Output()
		return strings.TrimSpace(string(out)), err
	}
	if err := swap(exe, program, next, check); err != nil {
		os.WriteFile(u.failedFile(), []byte(next), 0o600)
		return err
	}
	log.Printf("update: starting version %s", next)
	closeAll()
	child := exec.Command(exe, "-background")
	if err := child.Start(); err == nil {
		if waitForVersion(page, next, 40*time.Second) {
			os.Exit(0)
		}
		child.Process.Kill()
		child.Wait()
	}
	log.Printf("update: version %s did not start, going back to %s", next, version)
	os.WriteFile(u.failedFile(), []byte(next), 0o600)
	if err := rollback(exe); err != nil {
		log.Printf("update: going back: %v", err)
	}
	exec.Command(exe, "-background").Start()
	os.Exit(0)
	return nil
}
