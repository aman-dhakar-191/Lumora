package main

import (
	"crypto/ed25519"
	"encoding/base64"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"testing"

	"github.com/aman-dhakar-191/Lumora/server/updatesig"
)

type fakeAsset struct {
	Name string `json:"name"`
	URL  string `json:"browser_download_url"`
}

type fakeRelease struct {
	Tag    string      `json:"tag_name"`
	Draft  bool        `json:"draft"`
	Assets []fakeAsset `json:"assets"`
}

// releases serves releases of version → program; signed says which version and program each signature is for.
func releases(t *testing.T, key ed25519.PrivateKey, programs map[string]string, signed map[string][2]string) string {
	var list []fakeRelease
	files := map[string][]byte{}
	var web *httptest.Server
	web = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/releases" {
			json.NewEncoder(w).Encode(list)
			return
		}
		w.Write(files[r.URL.Path])
	}))
	t.Cleanup(web.Close)
	for version, program := range programs {
		as := signed[version]
		if as[0] == "" {
			as = [2]string{version, program}
		}
		files["/"+version] = []byte(program)
		files["/"+version+".sig"] = []byte(base64.StdEncoding.EncodeToString(ed25519.Sign(key, updatesig.Message(as[0], []byte(as[1])))))
		list = append(list, fakeRelease{Tag: "server-v" + version, Assets: []fakeAsset{
			{programName, web.URL + "/" + version}, {programName + ".sig", web.URL + "/" + version + ".sig"}}})
	}
	// Releases of the phone app, and one without a signature, are passed over.
	list = append(list, fakeRelease{Tag: "v9.9.9"}, fakeRelease{Tag: "server-v9.0.0", Assets: []fakeAsset{{programName, web.URL}}})
	return web.URL + "/releases"
}

func TestUpdateOnlyTakesSignedNewerReleases(t *testing.T) {
	public, private, _ := ed25519.GenerateKey(nil)
	_, stranger, _ := ed25519.GenerateKey(nil)
	key := base64.StdEncoding.EncodeToString(public)

	run := func(url, current string) (string, error) {
		u, _ := newUpdater(key, url, current, t.TempDir())
		got := ""
		u.install = func(program []byte, version string) error { got = version + " " + string(program); return nil }
		err := u.run()
		return got, err
	}

	good := releases(t, private, map[string]string{"2.0.1": "older", "2.10.0": "newest", "2.9.0": "middle"}, nil)
	if got, err := run(good, "2.0.0"); err != nil || got != "2.10.0 newest" {
		t.Fatal(got, err)
	}
	if got, err := run(good, "2.10.0"); err != nil || got != "" {
		t.Fatal("installed although up to date", got, err)
	}
	if got, err := run(good, "dev"); err != nil || got != "" {
		t.Fatal("a development build updated itself", got, err)
	}
	for name, url := range map[string]string{
		"someone else's key": releases(t, stranger, map[string]string{"3.0.0": "bad"}, nil),
		"changed program":    releases(t, private, map[string]string{"3.0.0": "bad"}, map[string][2]string{"3.0.0": {"3.0.0", "good"}}),
		// A real, older release offered again under a higher number.
		"relabelled": releases(t, private, map[string]string{"3.0.0": "old"}, map[string][2]string{"3.0.0": {"1.0.0", "old"}}),
	} {
		if got, err := run(url, "2.0.0"); err == nil || got != "" {
			t.Fatal(name, got, err)
		}
	}
	if _, err := newUpdater("", good, "2.0.0", ""); err == nil {
		t.Fatal("no key accepted")
	}

	// A phone at work puts it off, and a version that failed before is left alone.
	u, _ := newUpdater(key, good, "2.0.0", t.TempDir())
	u.idle = func() bool { return false }
	if err := u.run(); err != errBusy {
		t.Fatal(err)
	}
	os.WriteFile(u.failedFile(), []byte("2.10.0"), 0o600)
	if found, err := u.newer(); err != nil || found.Version != "2.9.0" {
		t.Fatal(found, err)
	}
}

func TestSwapKeepsTheOldProgram(t *testing.T) {
	exe := filepath.Join(t.TempDir(), "lumora-backup.exe")
	os.WriteFile(exe, []byte("one"), 0o700)
	read := func() string { data, _ := os.ReadFile(exe); return string(data) }

	// A download that doesn't say it is the expected version is not put in place.
	if err := swap(exe, []byte("two"), "2.0.0", func(string) (string, error) { return "", os.ErrPermission }); err == nil || read() != "one" {
		t.Fatal(err, read())
	}
	if err := swap(exe, []byte("two"), "2.0.0", func(string) (string, error) { return "2.0.0", nil }); err != nil || read() != "two" {
		t.Fatal(err, read())
	}
	if err := rollback(exe); err != nil || read() != "one" {
		t.Fatal(err, read())
	}
}
