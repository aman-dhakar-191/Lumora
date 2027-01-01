package main

import (
	"bytes"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"
	"testing"
	"time"
)

type phone struct {
	t      *testing.T
	url    string
	who    string
	secret []byte
}

func (p *phone) raw(req map[string]any, payload []byte, stamp time.Time, nonce []byte) (int, map[string]any, []byte) {
	head, _ := json.Marshal(req)
	ts := strconv.FormatInt(stamp.UnixMilli(), 10)
	body, err := seal(p.secret, nonce, "req", p.who, ts, head, payload)
	if err != nil {
		p.t.Fatal(err)
	}
	r, _ := http.NewRequest("POST", p.url+"/v1/call", bytes.NewReader(body))
	r.Header.Set(headerWho, p.who)
	r.Header.Set(headerTime, ts)
	r.Header.Set(headerNonce, base64.StdEncoding.EncodeToString(nonce))
	res, err := http.DefaultClient.Do(r)
	if err != nil {
		p.t.Fatal(err)
	}
	defer res.Body.Close()
	data, _ := io.ReadAll(res.Body)
	if res.StatusCode != 200 {
		return res.StatusCode, nil, nil
	}
	resNonce, _ := base64.StdEncoding.DecodeString(res.Header.Get(headerNonce))
	salt := append(append([]byte{}, nonce...), resNonce...)
	rh, rp, err := open(p.secret, salt, "res", p.who, ts, data)
	if err != nil {
		p.t.Fatal(err)
	}
	var out map[string]any
	json.Unmarshal(rh, &out)
	return 200, out, rp
}

func (p *phone) call(req map[string]any, payload []byte) (map[string]any, []byte) {
	code, out, body := p.raw(req, payload, time.Now(), randomBytes(nonceSize))
	if code != 200 {
		p.t.Fatalf("%v: HTTP %d", req["op"], code)
	}
	return out, body
}

func setup(t *testing.T) (*Server, *Location, *phone, string) {
	cfg, err := loadConfig(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	dir := filepath.Join(t.TempDir(), "backup")
	loc, err := cfg.AddLocation("Test PC", dir)
	if err != nil {
		t.Fatal(err)
	}
	s := newServer(cfg)
	web := httptest.NewServer(s.handler())
	t.Cleanup(web.Close)

	secret := s.NewPairing(loc.ID)
	pairer := &phone{t, web.URL, pairWhoPrefix + pairingID(secret), secret}
	got, _ := pairer.call(map[string]any{"op": "pair", "name": "Pixel"}, nil)
	key, _ := base64.StdEncoding.DecodeString(got["key"].(string))
	// The code works once.
	if code, _, _ := pairer.raw(map[string]any{"op": "pair", "name": "Other"}, nil, time.Now(), randomBytes(nonceSize)); code != 401 {
		t.Fatalf("second pairing: HTTP %d", code)
	}
	return s, loc, &phone{t, web.URL, got["device"].(string), key}, dir
}

func sum(data []byte) string { h := sha256.Sum256(data); return hex.EncodeToString(h[:]) }

func upload(t *testing.T, p *phone, data []byte, meta map[string]any) map[string]any {
	sha := sum(data)
	half := len(data) / 2
	p.call(map[string]any{"op": "put", "sha": sha, "size": len(data), "offset": 0}, data[:half])
	// Asking from the wrong place says where to continue.
	got, _ := p.call(map[string]any{"op": "put", "sha": sha, "size": len(data), "offset": 0}, data[:half])
	if int(got["offset"].(float64)) != half {
		t.Fatalf("offset = %v", got["offset"])
	}
	have, _ := p.call(map[string]any{"op": "have", "shas": []string{sha}}, nil)
	if int(have["partial"].(map[string]any)[sha].(float64)) != half {
		t.Fatalf("partial = %v", have["partial"])
	}
	p.call(map[string]any{"op": "put", "sha": sha, "size": len(data), "offset": half}, data[half:])
	out, _ := p.call(map[string]any{"op": "commit", "sha": sha, "size": len(data), "meta": meta}, nil)
	return out
}

func TestBackupAndRestore(t *testing.T) {
	s, _, p, dir := setup(t)
	photo := bytes.Repeat([]byte("abcdefgh"), 1000)
	meta := map[string]any{"name": "IMG_1.jpg", "path": "DCIM/Camera", "mime": "image/jpeg", "albums": []string{"Trips"}}
	if out := upload(t, p, photo, meta); out["error"] != nil {
		t.Fatal(out)
	}
	stored, err := os.ReadFile(filepath.Join(dir, "files", "Albums", "Trips", "IMG_1.jpg"))
	if err != nil || !bytes.Equal(stored, photo) {
		t.Fatalf("stored file: %v", err)
	}
	// The same bytes under another name are not stored again.
	got, _ := p.call(map[string]any{"op": "have", "shas": []string{sum(photo)}}, nil)
	if len(got["have"].([]any)) != 1 {
		t.Fatal(got)
	}
	// A different file with the same name keeps both.
	other := []byte("a different picture")
	upload(t, p, other, meta)
	if _, err := os.Stat(filepath.Join(dir, "files", "Albums", "Trips", "IMG_1 ("+sum(other)[:8]+").jpg")); err != nil {
		t.Fatal(err)
	}

	p.call(map[string]any{"op": "gone", "shas": []string{sum(other)}}, nil)

	// Restore waits for approval on the PC.
	out, _ := p.call(map[string]any{"op": "list"}, nil)
	if out["error"] != "approval" {
		t.Fatal(out)
	}
	out, _ = p.call(map[string]any{"op": "get", "sha": sum(photo)}, nil)
	if out["error"] != "approval" {
		t.Fatal(out)
	}
	out, _ = p.call(map[string]any{"op": "restoreAsk"}, nil)
	if out["status"] != "pending" || len(s.Waiting()) != 1 {
		t.Fatal(out)
	}
	s.Decide(p.who, true)
	out, _ = p.call(map[string]any{"op": "list"}, nil)
	items := out["items"].([]any)
	if len(items) != 2 || items[1].(map[string]any)["gone"] != true || items[0].(map[string]any)["gone"] != nil {
		t.Fatal(items)
	}
	_, data := p.call(map[string]any{"op": "get", "sha": sum(photo), "offset": 8, "length": 16}, nil)
	if !bytes.Equal(data, photo[8:24]) {
		t.Fatalf("got %q", data)
	}

	// The index survives a restart.
	again, err := openStore(dir)
	if kept, _ := again.Count(); err != nil || kept != 2 || !again.items[sum(other)].Gone {
		t.Fatalf("reopen: %v", err)
	}
}

func TestDamagedUploadIsRefused(t *testing.T) {
	_, _, p, _ := setup(t)
	sha := sum([]byte("what it should be"))
	p.call(map[string]any{"op": "put", "sha": sha, "size": 9, "offset": 0}, []byte("something"))
	out, _ := p.call(map[string]any{"op": "commit", "sha": sha, "size": 9, "meta": map[string]any{"name": "x.jpg"}}, nil)
	if out["error"] == nil {
		t.Fatal("damaged file accepted")
	}
}

func TestStrangersAreRefused(t *testing.T) {
	s, _, p, _ := setup(t)
	hello := map[string]any{"op": "hello"}
	nonce := randomBytes(nonceSize)
	if _, out, _ := p.raw(hello, nil, time.Now(), nonce); out["online"] != true {
		t.Fatal(out)
	}
	if _, out, _ := p.raw(hello, nil, time.Now(), nonce); out["error"] != "replay" {
		t.Fatal("replay accepted", out)
	}
	if _, out, _ := p.raw(hello, nil, time.Now().Add(-time.Hour), randomBytes(nonceSize)); out["error"] != "clock" {
		t.Fatal("old request accepted", out)
	}
	wrong := &phone{t, p.url, p.who, randomBytes(32)}
	if code, _, _ := wrong.raw(hello, nil, time.Now(), randomBytes(nonceSize)); code != 401 {
		t.Fatal("wrong key:", code)
	}
	// A removed phone is out.
	if err := s.cfg.removeDevice(p.who); err != nil {
		t.Fatal(err)
	}
	if code, _, _ := p.raw(hello, nil, time.Now(), randomBytes(nonceSize)); code != 401 {
		t.Fatal("removed phone:", code)
	}
}

func TestNoDeleteRequest(t *testing.T) {
	_, _, p, dir := setup(t)
	data := []byte("keep me")
	upload(t, p, data, map[string]any{"name": "a.jpg"})
	for _, op := range []string{"delete", "purge", "wipe"} {
		if out, _ := p.call(map[string]any{"op": op, "sha": sum(data)}, nil); out["error"] == nil {
			t.Fatal(op, "answered without an error")
		}
	}
	if _, err := os.Stat(filepath.Join(dir, "files", "a.jpg")); err != nil {
		t.Fatal(err)
	}
}

func TestBin(t *testing.T) {
	s, loc, p, dir := setup(t)
	now := time.Now()
	s.now = func() time.Time { return now }
	keep, drop := []byte("keep me"), []byte("clutter")
	upload(t, p, keep, map[string]any{"name": "a.jpg", "path": "DCIM/Camera"})
	upload(t, p, drop, map[string]any{"name": "b.jpg", "path": "Pictures/Memes"})
	onPC := filepath.Join(dir, "files", "Pictures", "Memes", "b.jpg")

	// Removing needs the owner's yes on the PC, like a restore.
	remove := map[string]any{"op": "remove", "shas": []string{sum(drop)}}
	if out, _ := p.call(remove, nil); out["error"] != "approval" {
		t.Fatal(out)
	}
	p.call(map[string]any{"op": "restoreAsk"}, nil)
	s.Decide(p.who, true)
	if out, _ := p.call(remove, nil); out["error"] != nil {
		t.Fatal(out)
	}
	count := func(bin bool) int {
		out, _ := p.call(map[string]any{"op": "list", "after": 0, "bin": bin}, nil)
		return len(out["items"].([]any))
	}
	// A phone that doesn't know about the bin never sees what is in it.
	if count(false) != 1 || count(true) != 2 {
		t.Fatal("list", count(false), count(true))
	}

	store, err := s.cfg.store(loc)
	if err != nil {
		t.Fatal(err)
	}
	if n, err := store.Purge(now.Add(29 * 24 * time.Hour)); n != 0 || err != nil {
		t.Fatal("purged early", n, err)
	}
	if out, _ := p.call(map[string]any{"op": "bringBack", "shas": []string{sum(drop)}}, nil); out["error"] != nil {
		t.Fatal(out)
	}
	if n, _ := store.Purge(now.Add(40 * 24 * time.Hour)); n != 0 || count(false) != 2 {
		t.Fatal("brought back and still purged", n)
	}

	// The phone having it again also takes it out.
	p.call(remove, nil)
	p.call(map[string]any{"op": "have", "shas": []string{sum(drop)}}, nil)
	if count(false) != 2 {
		t.Fatal("have left it in the bin")
	}

	p.call(remove, nil)
	if n, err := store.Purge(now.Add(31 * 24 * time.Hour)); n != 1 || err != nil {
		t.Fatal("purge", n, err)
	}
	if _, err := os.Stat(onPC); !os.IsNotExist(err) {
		t.Fatal("still on disk", err)
	}
	if _, err := os.Stat(filepath.Dir(onPC)); !os.IsNotExist(err) {
		t.Fatal("empty folder left", err)
	}
	if _, err := os.Stat(filepath.Join(dir, "files", "DCIM", "Camera", "a.jpg")); err != nil {
		t.Fatal(err)
	}
	// And the index agrees after a restart.
	again, err := openStore(dir)
	if err != nil {
		t.Fatal(err)
	}
	if kept, binned := again.Count(); kept != 1 || binned != 0 {
		t.Fatal(kept, binned)
	}
}

func TestAlbumFolders(t *testing.T) {
	_, _, p, dir := setup(t)
	photo := []byte("a picture in an album")
	sha := sum(photo)
	meta := map[string]any{"name": "a.jpg", "path": "Pictures/Reelix", "mime": "image/jpeg"}
	upload(t, p, photo, meta)
	at := func(parts ...string) string { return filepath.Join(append([]string{dir, "files"}, parts...)...) }
	has := func(parts ...string) {
		t.Helper()
		if got, err := os.ReadFile(at(parts...)); err != nil || !bytes.Equal(got, photo) {
			t.Fatalf("%v: %v", parts, err)
		}
	}
	gone := func(parts ...string) {
		t.Helper()
		if _, err := os.Stat(at(parts...)); !os.IsNotExist(err) {
			t.Fatalf("%v is still there", parts)
		}
	}
	setAlbums := func(albums ...string) {
		meta["albums"] = albums
		p.call(map[string]any{"op": "meta", "metas": map[string]any{sha: meta}}, nil)
	}
	has("Pictures", "Reelix", "a.jpg")
	setAlbums("Jennie")
	has("Albums", "Jennie", "a.jpg")
	gone("Pictures")
	// A second album: it is kept once, where it already is.
	setAlbums("Best", "Jennie")
	has("Albums", "Jennie", "a.jpg")
	gone("Albums", "Best")
	setAlbums("Best")
	has("Albums", "Best", "a.jpg")
	gone("Albums", "Jennie")
	setAlbums()
	has("Pictures", "Reelix", "a.jpg")
	gone("Albums")

	// A backup made before album folders is moved when it is opened.
	old := t.TempDir()
	os.MkdirAll(filepath.Join(old, "files", "Pictures", "Reelix"), 0o700)
	os.WriteFile(filepath.Join(old, "files", "Pictures", "Reelix", "a.jpg"), photo, 0o600)
	line, _ := json.Marshal(Item{Sha: sha, Size: int64(len(photo)), File: "Pictures/Reelix/a.jpg",
		Meta: Meta{Name: "a.jpg", Path: "Pictures/Reelix", Albums: []string{"Jennie"}}})
	os.WriteFile(filepath.Join(old, "index.jsonl"), append(line, '\n'), 0o600)
	for range 2 {
		st, err := openStore(old)
		if err != nil || st.items[sha].File != "Albums/Jennie/a.jpg" || st.items[sha].Meta.Path != "Pictures/Reelix" {
			t.Fatalf("%v %+v", err, st.items[sha])
		}
		if got, err := st.Read(sha, 0, 0); err != nil || !bytes.Equal(got, photo) {
			t.Fatal(err)
		}
	}
}

func TestNamesStayInside(t *testing.T) {
	for in, want := range map[string]string{
		"../../Windows/System32": "Windows/System32",
		`..\..\x`:                "x",
		"C:/Users":               "C_/Users",
		"DCIM/Camera":            "DCIM/Camera",
	} {
		if got := cleanFolder(in); got != want {
			t.Errorf("cleanFolder(%q) = %q, want %q", in, got, want)
		}
	}
	for in, want := range map[string]string{"..": "", "CON.jpg": "_CON.jpg", "a?b.jpg": "a_b.jpg", "name. ": "name"} {
		if got := cleanSegment(in); got != want {
			t.Errorf("cleanSegment(%q) = %q, want %q", in, got, want)
		}
	}
	if got := cleanSegment(strings.Repeat("é", 200) + ".jpg"); len(got) > maxSegment || !strings.HasSuffix(got, ".jpg") {
		t.Errorf("long name: %d bytes", len(got))
	}
}

func TestAdminPage(t *testing.T) {
	cfg, _ := loadConfig(t.TempDir())
	s := newServer(cfg)
	web := httptest.NewUnstartedServer(nil)
	port := web.Listener.Addr().String()
	n, _ := strconv.Atoi(port[strings.LastIndex(port, ":")+1:])
	web.Config.Handler = s.adminHandler(n)
	web.Start()
	defer web.Close()

	get := func(u string) string {
		res, err := http.Get(u)
		if err != nil {
			t.Fatal(err)
		}
		defer res.Body.Close()
		body, _ := io.ReadAll(res.Body)
		return string(body)
	}
	token := regexp.MustCompile(`name="token" value="([^"]+)"`).FindStringSubmatch(get(web.URL))[1]
	dir := filepath.Join(t.TempDir(), "pics")
	http.PostForm(web.URL+"/add", url.Values{"token": {"wrong"}, "name": {"Home"}, "dir": {dir}})
	if len(cfg.Locations) != 0 {
		t.Fatal("accepted a form without the page's token")
	}
	http.PostForm(web.URL+"/add", url.Values{"token": {token}, "name": {"Home"}, "dir": {dir}})
	if len(cfg.Locations) != 1 {
		t.Fatal("no location added")
	}
	res, _ := http.PostForm(web.URL+"/pair", url.Values{"token": {token}, "id": {cfg.Locations[0].ID}})
	body, _ := io.ReadAll(res.Body)
	if !strings.Contains(string(body), "data:image/png;base64,") || !strings.Contains(string(body), pairPrefix) {
		t.Fatal("no pairing code on the page")
	}
	// Another host name pointing here is refused.
	r, _ := http.NewRequest("GET", web.URL, nil)
	r.Host = "evil.example"
	res, _ = http.DefaultClient.Do(r)
	if res.StatusCode != 403 {
		t.Fatal(res.StatusCode)
	}
}
