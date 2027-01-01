// Command lumora-backup keeps copies of a phone's photos and videos on this PC.
// It is the other end of Lumora's PC backup. See README.md.
package main

import (
	"flag"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"time"
)

var version = "dev"

func main() {
	defaultDir := "lumora-backup"
	if base, err := os.UserConfigDir(); err == nil {
		defaultDir = filepath.Join(base, "LumoraBackup")
	}
	dir := flag.String("config", defaultDir, "folder for the settings and log")
	flag.Parse()

	// Built as a windowless program on Windows, so the log file is where messages go. It is opened first,
	// so that a problem with the settings is written down too.
	os.MkdirAll(*dir, 0o700)
	logPath := filepath.Join(*dir, "server.log")
	if info, err := os.Stat(logPath); err == nil && info.Size() > 5<<20 {
		os.Rename(logPath, logPath+".old")
	}
	if f, err := os.OpenFile(logPath, os.O_CREATE|os.O_WRONLY|os.O_APPEND, 0o600); err == nil {
		log.SetOutput(&tee{f, os.Stderr})
	}
	cfg, err := loadConfig(*dir)
	if err != nil {
		log.Fatalf("settings: %v", err)
	}

	server := newServer(cfg)
	// The admin page first: if it can't start, another copy is already running.
	adminListener, err := net.Listen("tcp", fmt.Sprintf("127.0.0.1:%d", cfg.AdminPort))
	if err != nil {
		log.Fatalf("is Lumora Backup already running? %v", err)
	}
	listener, err := net.Listen("tcp", fmt.Sprintf(":%d", cfg.Port))
	if err != nil {
		log.Fatalf("port %d: %v", cfg.Port, err)
	}
	go discover(cfg, cfg.Port)
	go emptyBins(cfg)
	go func() {
		admin := &http.Server{Handler: server.adminHandler(cfg.AdminPort), ReadHeaderTimeout: 10 * time.Second}
		log.Fatal(admin.Serve(adminListener))
	}()
	log.Printf("Lumora Backup %s: open http://127.0.0.1:%d on this PC to set it up", version, cfg.AdminPort)
	api := &http.Server{Handler: server.handler(), ReadHeaderTimeout: 10 * time.Second, ReadTimeout: 5 * time.Minute,
		WriteTimeout: 5 * time.Minute, IdleTimeout: 2 * time.Minute, MaxHeaderBytes: 16 << 10}
	log.Fatal(api.Serve(listener))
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
