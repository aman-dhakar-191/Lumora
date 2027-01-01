package main

// The admin page: locations, pairing, paired phones and restore approvals. It listens on
// 127.0.0.1 only, on its own port, so neither the home network nor the tunnel reaches it.

import (
	"encoding/base64"
	"encoding/json"
	"fmt"
	"html/template"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"time"

	"rsc.io/qr"
)

type pairCode struct {
	Location     string   `json:"l"`
	Name         string   `json:"n"`
	Secret       string   `json:"c"`
	URLs         []string `json:"u"`
	AccessID     string   `json:"ai,omitempty"`
	AccessSecret string   `json:"as,omitempty"`
}

const pairPrefix = "lumorabackup1:"

// pairText is what the QR code holds.
func (s *Server) pairText(l *Location) string {
	secret := s.NewPairing(l.ID)
	s.cfg.mu.Lock()
	code := pairCode{Location: l.ID, Name: l.Name, Secret: base64.RawURLEncoding.EncodeToString(secret),
		URLs: addresses(s.cfg.Port, s.cfg.PublicURL), AccessID: s.cfg.AccessClientID, AccessSecret: s.cfg.AccessClientSecret}
	s.cfg.mu.Unlock()
	data, _ := json.Marshal(code)
	return pairPrefix + base64.RawURLEncoding.EncodeToString(data)
}

var adminPage = template.Must(template.New("admin").Parse(`<!doctype html>
<html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>Lumora Backup</title>
<style>
body{font:15px/1.5 system-ui,sans-serif;margin:0 auto;max-width:720px;padding:24px;background:#0f1118;color:#f2f1f7}
h1{font-size:24px}h2{font-size:18px;margin:0 0 4px}
section{background:#181b24;border-radius:16px;padding:16px;margin:12px 0}
input[type=text],input[type=url],input[type=password]{width:100%;box-sizing:border-box;padding:8px;border-radius:8px;border:1px solid #2c3040;background:#0f1118;color:inherit;margin:4px 0 8px}
button{background:#c5a6ff;color:#0f1118;border:0;border-radius:999px;padding:8px 16px;font:inherit;font-weight:600;cursor:pointer}
button.quiet{background:#272b3a;color:#f2f1f7}
form{display:inline}.muted{color:#a8acbd}.warn{color:#ff8a8a}
img{image-rendering:pixelated;width:320px;background:#fff;padding:16px;border-radius:12px}
textarea{width:100%;height:80px;background:#0f1118;color:#a8acbd;border:1px solid #2c3040;border-radius:8px}
</style></head><body>
<h1>Lumora Backup</h1>
{{with .Error}}<p class="warn">{{.}}</p>{{end}}
{{if .QR}}<section><h2>Pair a phone with {{.QRName}}</h2>
<p>On the phone: Lumora, Settings, Backup, Add a backup location. The code works once, for 10 minutes. Don't share a picture of it.</p>
<img src="{{.QR}}" alt="Pairing code">
<details><summary class="muted">Camera not working? Type or paste this instead</summary><textarea readonly>{{.QRText}}</textarea></details>
<p><a href="/" style="color:#c5a6ff">Done</a></p></section>{{end}}
{{range .Waiting}}<section><h2>{{.Device}} wants to restore from or clean up {{.Location}}</h2>
<p class="muted">Approve only if you just tapped Restore or Clean up on that phone. It lasts one hour, and lets the phone
read the backup and move files to the bin.</p>
<form method="post" action="/decide"><input type="hidden" name="token" value="{{$.Token}}"><input type="hidden" name="device" value="{{.ID}}"><input type="hidden" name="yes" value="1"><button>Approve</button></form>
<form method="post" action="/decide"><input type="hidden" name="token" value="{{$.Token}}"><input type="hidden" name="device" value="{{.ID}}"><button class="quiet">Don't approve</button></form>
</section>{{end}}
{{range .Locations}}<section><h2>{{.Name}}</h2>
<div class="muted">{{.Dir}} · {{.State}}</div>
{{if .Binned}}<p class="muted">{{.Binned}} removed on a phone and waiting in the bin. Each is deleted for good 30 days after it was removed.
<form method="post" action="/unremove"><input type="hidden" name="token" value="{{$.Token}}"><input type="hidden" name="id" value="{{.ID}}"><button class="quiet">Bring them all back</button></form></p>{{end}}
{{range .Devices}}<p>{{.Name}} <span class="muted">last seen {{.Seen}}</span>
<form method="post" action="/unpair" onsubmit="return confirm('Remove this phone? It can no longer back up or restore.')"><input type="hidden" name="token" value="{{$.Token}}"><input type="hidden" name="device" value="{{.ID}}"><button class="quiet">Remove</button></form></p>{{end}}
<form method="post" action="/location"><input type="hidden" name="token" value="{{$.Token}}"><input type="hidden" name="id" value="{{.ID}}">
<label><input type="checkbox" name="receive" {{if .Receive}}checked{{end}}> Accept backups</label><br>
<label><input type="checkbox" name="restore" {{if .Restore}}checked{{end}}> Allow restoring</label><br>
<label><input type="checkbox" name="approval" {{if .RestoreApproval}}checked{{end}}> Ask me here before a restore</label><br>
<button class="quiet">Save</button></form>
<form method="post" action="/pair"><input type="hidden" name="token" value="{{$.Token}}"><input type="hidden" name="id" value="{{.ID}}"><button>Pair a phone</button></form>
</section>{{end}}
<section><h2>Add a backup location</h2>
<p class="muted">A folder on this PC or on a plugged-in drive. Turn on drive encryption (BitLocker or Device encryption) so a stolen drive can't be read.</p>
<form method="post" action="/add" style="display:block"><input type="hidden" name="token" value="{{.Token}}">
<input type="text" name="name" placeholder="Name, like Home PC" value="{{.DefaultName}}">
<input type="text" name="dir" placeholder="Folder" value="{{.DefaultDir}}">
<button>Add location</button></form></section>
<section><h2>Away from home</h2>
<p class="muted">The address your Cloudflare Tunnel serves. Leave empty to back up only at home. Pair again after changing it.</p>
<form method="post" action="/public" style="display:block"><input type="hidden" name="token" value="{{.Token}}">
<input type="url" name="url" placeholder="https://backup.example.com" value="{{.PublicURL}}">
<details><summary class="muted">Cloudflare Access service token (optional)</summary>
<input type="text" name="accessId" placeholder="Client ID" value="{{.AccessID}}" autocomplete="off">
<input type="password" name="accessSecret" placeholder="Client secret (leave empty to keep)" autocomplete="off"></details>
<button class="quiet">Save</button></form></section>
{{if not .QR}}<script>
// Shows new restore requests, without wiping anything being typed.
let typed = false;
document.addEventListener('input', () => typed = true);
setInterval(() => { if (!typed && !document.querySelector('details[open]')) location.replace('/') }, 5000);
</script>{{end}}
</body></html>`))

type deviceView struct{ ID, Name, Seen string }
type locationView struct {
	ID, Name, Dir, State              string
	Receive, Restore, RestoreApproval bool
	Devices                           []deviceView
	Binned                            int
}
type waitingView struct{ ID, Device, Location string }

type adminData struct {
	Token, Error, QRName, QRText string
	QR                           template.URL
	Waiting                      []waitingView
	Locations                    []locationView
	DefaultName, DefaultDir      string
	PublicURL, AccessID          string
}

type admin struct {
	s     *Server
	token string
	port  int
}

func (s *Server) adminHandler(port int) http.Handler {
	a := &admin{s: s, token: randomID(), port: port}
	mux := http.NewServeMux()
	mux.HandleFunc("GET /{$}", func(w http.ResponseWriter, r *http.Request) {
		a.render(w, adminData{Error: r.URL.Query().Get("error")})
	})
	mux.HandleFunc("POST /add", a.post(func(r *http.Request) error {
		_, err := s.cfg.AddLocation(r.PostFormValue("name"), r.PostFormValue("dir"))
		return err
	}))
	mux.HandleFunc("POST /location", a.post(func(r *http.Request) error {
		s.cfg.mu.Lock()
		defer s.cfg.mu.Unlock()
		l := s.cfg.location(r.PostFormValue("id"))
		if l == nil {
			return fmt.Errorf("no such location")
		}
		l.Receive = r.PostFormValue("receive") != ""
		l.Restore = r.PostFormValue("restore") != ""
		l.RestoreApproval = r.PostFormValue("approval") != ""
		return s.cfg.save()
	}))
	mux.HandleFunc("POST /public", a.post(func(r *http.Request) error {
		address := strings.TrimRight(strings.TrimSpace(r.PostFormValue("url")), "/")
		if address != "" {
			u, err := url.Parse(address)
			if err != nil || u.Scheme != "https" || u.Host == "" {
				return fmt.Errorf("the address must start with https://")
			}
		}
		s.cfg.mu.Lock()
		defer s.cfg.mu.Unlock()
		s.cfg.PublicURL = address
		id := strings.TrimSpace(r.PostFormValue("accessId"))
		if secret := strings.TrimSpace(r.PostFormValue("accessSecret")); secret != "" {
			s.cfg.AccessClientSecret = secret
		}
		if id == "" {
			s.cfg.AccessClientSecret = ""
		}
		s.cfg.AccessClientID = id
		return s.cfg.save()
	}))
	mux.HandleFunc("POST /unremove", a.post(func(r *http.Request) error {
		s.cfg.mu.Lock()
		l := s.cfg.location(r.PostFormValue("id"))
		s.cfg.mu.Unlock()
		if l == nil {
			return fmt.Errorf("no such location")
		}
		st, err := s.cfg.store(l)
		if err != nil {
			return err
		}
		return st.BringBack(st.Binned())
	}))
	mux.HandleFunc("POST /unpair", a.post(func(r *http.Request) error { return s.cfg.removeDevice(r.PostFormValue("device")) }))
	mux.HandleFunc("POST /decide", a.post(func(r *http.Request) error {
		s.Decide(r.PostFormValue("device"), r.PostFormValue("yes") == "1")
		return nil
	}))
	mux.HandleFunc("POST /pair", func(w http.ResponseWriter, r *http.Request) {
		if !a.allowed(w, r) {
			return
		}
		s.cfg.mu.Lock()
		l := s.cfg.location(r.PostFormValue("id"))
		s.cfg.mu.Unlock()
		if l == nil {
			a.render(w, adminData{Error: "no such location"})
			return
		}
		text := s.pairText(l)
		code, err := qr.Encode(text, qr.L)
		if err != nil {
			a.render(w, adminData{Error: err.Error()})
			return
		}
		code.Scale = 6
		a.render(w, adminData{QRName: l.Name, QRText: text,
			QR: template.URL("data:image/png;base64," + base64.StdEncoding.EncodeToString(code.PNG()))})
	})
	// A web page elsewhere can't use a name that points at 127.0.0.1 to read this page.
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Host != fmt.Sprintf("127.0.0.1:%d", a.port) && r.Host != fmt.Sprintf("localhost:%d", a.port) {
			http.Error(w, "open this page as http://127.0.0.1", http.StatusForbidden)
			return
		}
		w.Header().Set("Cache-Control", "no-store")
		w.Header().Set("X-Frame-Options", "DENY")
		mux.ServeHTTP(w, r)
	})
}

// allowed checks that a form came from this page.
func (a *admin) allowed(w http.ResponseWriter, r *http.Request) bool {
	r.Body = http.MaxBytesReader(w, r.Body, 64<<10)
	if r.PostFormValue("token") != a.token {
		http.Redirect(w, r, "/?error="+url.QueryEscape("The page was out of date. Try again."), http.StatusSeeOther)
		return false
	}
	return true
}

func (a *admin) post(do func(*http.Request) error) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		if !a.allowed(w, r) {
			return
		}
		target := "/"
		if err := do(r); err != nil {
			target = "/?error=" + url.QueryEscape(err.Error())
		}
		http.Redirect(w, r, target, http.StatusSeeOther)
	}
}

func (a *admin) render(w http.ResponseWriter, data adminData) {
	data.Token = a.token
	cfg := a.s.cfg
	waiting := a.s.Waiting()
	sort.Strings(waiting)
	cfg.mu.Lock()
	data.PublicURL, data.AccessID = cfg.PublicURL, cfg.AccessClientID
	locations := append([]*Location{}, cfg.Locations...)
	for _, id := range waiting {
		if l, d := cfg.device(id); d != nil {
			data.Waiting = append(data.Waiting, waitingView{ID: id, Device: d.Name, Location: l.Name})
		}
	}
	cfg.mu.Unlock()
	for _, l := range locations {
		state := "not available (is the drive plugged in?)"
		binned := 0
		if st, err := cfg.store(l); err == nil {
			var kept int
			kept, binned = st.Count()
			state = fmt.Sprintf("%d files", kept)
			if free, err := freeBytes(l.Dir); err == nil {
				state += fmt.Sprintf(" · %.0f GB free", float64(free)/(1<<30))
			}
		}
		cfg.mu.Lock()
		v := locationView{ID: l.ID, Name: l.Name, Dir: l.Dir, State: state, Receive: l.Receive, Restore: l.Restore, RestoreApproval: l.RestoreApproval,
			Binned: binned}
		for _, d := range l.Devices {
			seen := "never"
			if d.LastSeen > 0 {
				seen = time.UnixMilli(d.LastSeen).Format("2 Jan 15:04")
			}
			v.Devices = append(v.Devices, deviceView{ID: d.ID, Name: d.Name, Seen: seen})
		}
		cfg.mu.Unlock()
		data.Locations = append(data.Locations, v)
	}
	if len(data.Locations) == 0 {
		data.DefaultName, _ = os.Hostname()
		if home, err := os.UserHomeDir(); err == nil {
			data.DefaultDir = filepath.Join(home, "Pictures", "Lumora Backup")
		}
	}
	w.Header().Set("Content-Type", "text/html; charset=utf-8")
	adminPage.Execute(w, data)
}
