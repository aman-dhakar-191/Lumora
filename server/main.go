// Command lumora-backup keeps copies of a phone's photos and videos on this PC.
// It is the other end of Lumora's PC backup. See README.md.
package main

import (
	"errors"
	"flag"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"time"
)

var version = "dev"

func main() {
	defaultDir := "lumora-backup"
	if base, err := os.UserConfigDir(); err == nil {
		defaultDir = filepath.Join(base, "LumoraBackup")
	}
	dir := flag.String("config", defaultDir, "folder for the settings and log")
	background := flag.Bool("background", false, "start without opening the window")
	selfcheck := flag.Bool("selfcheck", false, "print the version if this program can run here")
	uninstall := flag.Bool("uninstall", false, "remove the program; backups and settings stay")
	firewall := flag.String("firewall", "", "used by the installer, as administrator: the program to let through")
	remove := flag.Bool("firewall-remove", false, "used by -uninstall, as administrator")
	flag.Parse()

	switch {
	case *selfcheck:
		if _, err := loadConfig(*dir); err != nil {
			os.Exit(1)
		}
		fmt.Print(version)
		return
	case *firewall != "":
		if err := setFirewall(*firewall, !*remove); err != nil {
			showError("Could not change the firewall: " + err.Error())
			os.Exit(1)
		}
		return
	case *uninstall:
		uninstallApp()
		return
	}

	// With -config it is a test or development run: nothing is installed or opened.
	custom := false
	flag.Visit(func(f *flag.Flag) { custom = custom || f.Name == "config" })
	if !custom && !installed() {
		if err := install(); err != nil {
			showError(err.Error())
		}
		return
	}
	serve(*dir, !custom && !*background, !custom)
}

func serve(dir string, window, updates bool) {
	// Built as a windowless program on Windows, so the log file is where messages go. It is opened first,
	// so that a problem with the settings is written down too.
	os.MkdirAll(dir, 0o700)
	logPath := filepath.Join(dir, "server.log")
	if info, err := os.Stat(logPath); err == nil && info.Size() > 5<<20 {
		os.Rename(logPath, logPath+".old")
	}
	if f, err := os.OpenFile(logPath, os.O_CREATE|os.O_WRONLY|os.O_APPEND, 0o600); err == nil {
		log.SetOutput(&tee{f, os.Stderr})
	}
	cfg, err := loadConfig(dir)
	if err != nil {
		fatal("settings: %v", err)
	}
	page := fmt.Sprintf("http://127.0.0.1:%d", cfg.AdminPort)

	server := newServer(cfg)
	// The admin page first: if it can't start, another copy is already running.
	adminListener, err := net.Listen("tcp", fmt.Sprintf("127.0.0.1:%d", cfg.AdminPort))
	if err != nil {
		if window && runningVersion(page) != "" {
			openWindow(page) // opening the app again just shows its window
			return
		}
		fatal("is Lumora Backup already running? %v", err)
	}
	listener, err := net.Listen("tcp", fmt.Sprintf(":%d", cfg.Port))
	if err != nil {
		fatal("port %d: %v", cfg.Port, err)
	}
	stopDiscovery := discover(cfg, cfg.Port)
	go emptyBins(cfg)
	admin := &http.Server{Handler: server.adminHandler(cfg.AdminPort), ReadHeaderTimeout: 10 * time.Second}
	api := &http.Server{Handler: server.handler(), ReadHeaderTimeout: 10 * time.Second, ReadTimeout: 5 * time.Minute,
		WriteTimeout: 5 * time.Minute, IdleTimeout: 2 * time.Minute, MaxHeaderBytes: 16 << 10}
	run := func(s *http.Server, l net.Listener) {
		if err := s.Serve(l); !errors.Is(err, http.ErrServerClosed) {
			fatal("%v", err)
		}
	}
	server.quit = func() { os.Exit(0) }
	if updates && updateKey != "" {
		u, err := newUpdater(updateKey, releasesURL, version, dir)
		if err != nil {
			log.Print(err)
		} else {
			u.idle = func() bool { return time.Since(time.Unix(server.lastCall.Load(), 0)) > 2*time.Minute }
			u.install = func(program []byte, next string) error {
				return restartAs(u, program, next, page, func() {
					stopDiscovery()
					api.Close()
					admin.Close()
				})
			}
			server.updater = u
			go u.loop()
		}
	}
	go run(admin, adminListener)
	go run(api, listener)
	log.Printf("Lumora Backup %s is running; its window is at %s", version, page)
	if window {
		openWindow(page)
	}
	select {}
}

func fatal(format string, args ...any) {
	log.Printf(format, args...)
	os.Exit(1)
}

// runningVersion asks the program serving page which version it is, or "" when none answers.
func runningVersion(page string) string {
	client := http.Client{Timeout: 2 * time.Second}
	res, err := client.Get(page + "/version")
	if err != nil {
		return ""
	}
	defer res.Body.Close()
	body, err := io.ReadAll(io.LimitReader(res.Body, 64))
	if err != nil || res.StatusCode != 200 {
		return ""
	}
	return strings.TrimSpace(string(body))
}

func waitForVersion(page, want string, limit time.Duration) bool {
	for end := time.Now().Add(limit); time.Now().Before(end); time.Sleep(500 * time.Millisecond) {
		if runningVersion(page) == want {
			return true
		}
	}
	return false
}

// emptyBins deletes, now and every few hours, what has waited out its time in a bin.
func emptyBins(cfg *Config) {
	for {
		purgeAll(cfg, time.Now())
		time.Sleep(6 * time.Hour)
	}
}

func purgeAll(cfg *Config, now time.Time) {
	cfg.mu.Lock()
	locations := append([]*Location{}, cfg.Locations...)
	cfg.mu.Unlock()
	for _, l := range locations {
		st, err := cfg.store(l)
		if err != nil {
			continue // the drive is unplugged
		}
		n, err := st.Purge(now)
		if err != nil {
			log.Printf("%s: emptying the bin: %v", l.Name, err)
		}
		if n > 0 {
			log.Printf("%s: deleted %d files that were in the bin for %d days", l.Name, n, binDays)
		}
	}
}

// tee writes to every writer, carrying on when one fails (there is no stderr without a console).
type tee struct{ a, b io.Writer }

func (t *tee) Write(p []byte) (int, error) {
	t.a.Write(p)
	t.b.Write(p)
	return len(p), nil
}
