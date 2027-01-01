package main

// The admin page: locations, pairing, paired phones and restore approvals. It listens on
// 127.0.0.1 only, on its own port, so neither the home network nor the tunnel reaches it.

import (
	"embed"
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

//go:embed ui
var ui embed.FS

var adminPage = template.Must(template.ParseFS(ui, "ui/admin.html"))

type deviceView struct{ ID, Name, Initial, Seen string }
type locationView struct {
	ID, Name, Dir, Free, LastSeen     string
	Files                             int
	Available                         bool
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
	Version, Update              string
	CanUpdate                    bool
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
	mux.Handle("GET /ui/", http.FileServerFS(ui))
	mux.HandleFunc("GET /version", func(w http.ResponseWriter, r *http.Request) { fmt.Fprint(w, version) })
	mux.HandleFunc("POST /open", a.post(func(r *http.Request) error {
		s.cfg.mu.Lock()
		defer s.cfg.mu.Unlock()
		l := s.cfg.location(r.PostFormValue("id"))
		if l == nil {
			return fmt.Errorf("no such location")
		}
		return openFolder(l.Dir)
	}))
	mux.HandleFunc("POST /update", a.post(func(r *http.Request) error {
		if s.updater != nil {
			s.updater.checkNow()
		}
		return nil
	}))
	mux.HandleFunc("POST /quit", func(w http.ResponseWriter, r *http.Request) {
		if !a.allowed(w, r) {
			return
		}
		fmt.Fprint(w, "Lumora Backup has stopped. You can close this window.")
		if s.quit != nil {
			time.AfterFunc(time.Second, s.quit)
		}
	})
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

func seenAt(ms int64, layout string) string {
	if ms == 0 {
		return "never"
	}
	return time.UnixMilli(ms).Format(layout)
}

func (a *admin) render(w http.ResponseWriter, data adminData) {
	data.Token = a.token
	data.Version = version
	data.Update = "Updates are not set up yet."
	if a.s.updater != nil {
		data.CanUpdate, data.Update = a.s.updater.status()
	}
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
		v := locationView{ID: l.ID, LastSeen: "never"}
		if st, err := cfg.store(l); err == nil {
			v.Available = true
			v.Files, v.Binned = st.Count()
			v.Free = "?"
			if free, err := freeBytes(l.Dir); err == nil {
				v.Free = fmt.Sprintf("%.0f GB", float64(free)/(1<<30))
			}
		}
		cfg.mu.Lock()
		v.Name, v.Dir, v.Receive, v.Restore, v.RestoreApproval = l.Name, l.Dir, l.Receive, l.Restore, l.RestoreApproval
		var last int64
		for _, d := range l.Devices {
			initial := "?"
			for _, r := range d.Name {
				initial = strings.ToUpper(string(r))
				break
			}
			v.Devices = append(v.Devices, deviceView{ID: d.ID, Name: d.Name, Initial: initial, Seen: seenAt(d.LastSeen, "2 Jan 15:04")})
			last = max(last, d.LastSeen)
		}
		cfg.mu.Unlock()
		layout := "2 Jan"
		if time.UnixMilli(last).Format(time.DateOnly) == time.Now().Format(time.DateOnly) {
			layout = "15:04"
		}
		v.LastSeen = seenAt(last, layout)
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
