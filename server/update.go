package main

// The program updates itself from the server-v* releases of its own repository. A download is run only if it
// carries a signature made with the release key, whose public half is built in (see sign/). The settings,
// pairings and backups are never touched, and the old program comes back if the new one doesn't start.

import (
	"crypto/ed25519"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net/http"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/aman-dhakar-191/Lumora/server/updatesig"
)

// Set when a release is built. Without a key nothing is downloaded.
var (
	updateKey   = ""
	releasesURL = "https://api.github.com/repos/aman-dhakar-191/Lumora/releases?per_page=50"
)

const (
	programName = "lumora-backup.exe"
	tagPrefix   = "server-v"
	maxProgram  = 100 << 20
)

type release struct {
	Version, Program, Signature string
}

type updater struct {
	url, current string
	key          ed25519.PublicKey
	data         string // where the note of a failed version is kept
	client       *http.Client
	idle         func() bool
	// install replaces the running program with the verified one and restarts. It returns only on failure.
	install func(program []byte, version string) error
	wake    chan struct{}

	mu   sync.Mutex
	note string
}

func newUpdater(key, url, current, data string) (*updater, error) {
	public, err := base64.StdEncoding.DecodeString(key)
	if err != nil || len(public) != ed25519.PublicKeySize {
		return nil, errors.New("this build has no usable update key")
	}
	return &updater{url: url, current: current, key: public, data: data, client: &http.Client{Timeout: 5 * time.Minute},
		idle: func() bool { return true }, wake: make(chan struct{}, 1), note: "It updates itself."}, nil
}

func (u *updater) status() (bool, string) {
	u.mu.Lock()
	defer u.mu.Unlock()
	return true, u.note
}

func (u *updater) say(note string) {
	u.mu.Lock()
	u.note = note
	u.mu.Unlock()
}

func (u *updater) checkNow() {
	u.say("Checking for updates…")
	select {
	case u.wake <- struct{}{}:
	default:
	}
}

// loop checks shortly after starting, then every few hours, and when asked.
func (u *updater) loop() {
	wait := time.NewTimer(time.Minute)
	for {
		select {
		case <-wait.C:
		case <-u.wake:
		}
		again := 6 * time.Hour
		if err := u.run(); errors.Is(err, errBusy) {
			again = 5 * time.Minute
		} else if err != nil {
			log.Printf("update: %v", err)
			u.say("Couldn't check for updates. It will try again.")
		}
		wait.Reset(again)
	}
}

var errBusy = errors.New("a phone is using the program")

func (u *updater) run() error {
	found, err := u.newer()
	if err != nil {
		return err
	}
	if found == nil {
		u.say("Up to date.")
		return nil
	}
	if !u.idle() {
		u.say("Version " + found.Version + " installs when the phone has finished.")
		return errBusy
	}
	program, err := u.verified(found)
	if err != nil {
		return err
	}
	u.say("Installing version " + found.Version + "…")
	return u.install(program, found.Version)
}

func parseVersion(s string) (v [3]int, ok bool) {
	parts := strings.Split(s, ".")
	if len(parts) != 3 {
		return v, false
	}
	for i, p := range parts {
		n, err := strconv.Atoi(p)
		if err != nil || n < 0 {
			return v, false
		}
		v[i] = n
	}
	return v, true
}

func later(a, b [3]int) bool {
	for i := range a {
		if a[i] != b[i] {
			return a[i] > b[i]
		}
	}
	return false
}

func (u *updater) failedFile() string { return filepath.Join(u.data, "update-failed") }

// newer is the highest signed release above the running version, or nil.
func (u *updater) newer() (*release, error) {
	current, ok := parseVersion(u.current)
	if !ok {
		return nil, nil // a development build
	}
	body, err := u.get(u.url, 4<<20)
	if err != nil {
		return nil, err
	}
	var list []struct {
		Tag    string `json:"tag_name"`
		Draft  bool   `json:"draft"`
		Assets []struct {
			Name string `json:"name"`
			URL  string `json:"browser_download_url"`
		} `json:"assets"`
	}
	if err := json.Unmarshal(body, &list); err != nil {
		return nil, err
	}
	failed, _ := os.ReadFile(u.failedFile())
	var best *release
	top := current
	for _, r := range list {
		name, tagged := strings.CutPrefix(r.Tag, tagPrefix)
		v, ok := parseVersion(name)
		if r.Draft || !tagged || !ok || !later(v, top) || name == strings.TrimSpace(string(failed)) {
			continue
		}
		found := release{Version: name}
		for _, a := range r.Assets {
			switch a.Name {
			case programName:
				found.Program = a.URL
			case programName + ".sig":
				found.Signature = a.URL
			}
		}
		if found.Program != "" && found.Signature != "" {
			best, top = &found, v
		}
	}
	return best, nil
}

// verified downloads a release and returns its program only if the signature is the release key's.
func (u *updater) verified(r *release) ([]byte, error) {
	sig, err := u.get(r.Signature, 1<<10)
	if err != nil {
		return nil, err
	}
	signature, err := base64.StdEncoding.DecodeString(strings.TrimSpace(string(sig)))
	if err != nil {
		return nil, errors.New("the signature can't be read")
	}
	program, err := u.get(r.Program, maxProgram)
	if err != nil {
		return nil, err
	}
	if !ed25519.Verify(u.key, updatesig.Message(r.Version, program), signature) {
		return nil, fmt.Errorf("version %s is not signed with the release key, so it was not run", r.Version)
	}
	return program, nil
}

func (u *updater) get(url string, limit int64) ([]byte, error) {
	req, err := http.NewRequest("GET", url, nil)
	if err != nil {
		return nil, err
	}
	req.Header.Set("User-Agent", "lumora-backup")
	res, err := u.client.Do(req)
	if err != nil {
		return nil, err
	}
	defer res.Body.Close()
	if res.StatusCode != 200 {
		return nil, fmt.Errorf("%s: HTTP %d", url, res.StatusCode)
	}
	data, err := io.ReadAll(io.LimitReader(res.Body, limit+1))
	if err == nil && int64(len(data)) > limit {
		err = errors.New("the download is too big")
	}
	return data, err
}

func sibling(exe, suffix string) string { return strings.TrimSuffix(exe, ".exe") + suffix + ".exe" }

// swap puts program in place of exe, after check has run it and found it to be version. The old program stays
// beside it for rollback.
func swap(exe string, program []byte, version string, check func(path string) (string, error)) error {
	next, old := sibling(exe, "-new"), sibling(exe, "-old")
	if err := os.WriteFile(next, program, 0o700); err != nil {
		return err
	}
	got, err := check(next)
	if err != nil || got != version {
		os.Remove(next)
		return fmt.Errorf("the downloaded program didn't start (said %q): %v", got, err)
	}
	os.Remove(old)
	if err := os.Rename(exe, old); err != nil {
		return err
	}
	if err := os.Rename(next, exe); err != nil {
		os.Rename(old, exe)
		return err
	}
	return nil
}

// rollback brings the previous program back.
func rollback(exe string) error {
	bad := sibling(exe, "-failed")
	os.Remove(bad)
	if err := os.Rename(exe, bad); err != nil {
		return err
	}
	return os.Rename(sibling(exe, "-old"), exe)
}
