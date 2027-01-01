package main

import (
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io"
	"log"
	"net/http"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

const (
	clockSlack     = 5 * time.Minute
	pairingLife    = 10 * time.Minute
	approvalLife   = time.Hour
	listPage       = 500
	maxBatch       = 1000
	pairWhoPrefix  = "pair-"
	protocolNumber = 1
)

type pairing struct {
	location string
	secret   []byte
	expires  time.Time
}

type approval struct {
	until time.Time // zero while waiting
	asked time.Time
}

// Server answers phones. The same handler serves the home network, USB and the tunnel.
type Server struct {
	cfg *Config

	mu       sync.Mutex
	nonces   map[string]time.Time
	pairings map[string]pairing   // by pairing id
	approved map[string]*approval // by device id
	now      func() time.Time

	lastCall atomic.Int64 // when a paired phone last asked for something, in Unix seconds
	updater  *updater     // nil when this build doesn't update itself
	quit     func()
}

func newServer(cfg *Config) *Server {
	return &Server{cfg: cfg, nonces: map[string]time.Time{}, pairings: map[string]pairing{},
		approved: map[string]*approval{}, now: time.Now}
}

func pairingID(secret []byte) string {
	sum := sha256.Sum256(secret)
	return hex.EncodeToString(sum[:8])
}

// NewPairing makes a one-time secret for a location, shown only on this PC's screen.
func (s *Server) NewPairing(location string) []byte {
	secret := randomBytes(32)
	s.mu.Lock()
	defer s.mu.Unlock()
	for id, p := range s.pairings {
		if s.now().After(p.expires) || p.location == location {
			delete(s.pairings, id)
		}
	}
	s.pairings[pairingID(secret)] = pairing{location: location, secret: secret, expires: s.now().Add(pairingLife)}
	return secret
}

// fresh records a nonce; false means this exact request was seen before.
func (s *Server) fresh(key string) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	now := s.now()
	if len(s.nonces) > 4096 {
		for k, t := range s.nonces {
			if now.Sub(t) > 2*clockSlack {
				delete(s.nonces, k)
			}
		}
	}
	if _, seen := s.nonces[key]; seen {
		return false
	}
	s.nonces[key] = now
	return true
}

func (s *Server) handler() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("POST /v1/call", s.call)
	return mux
}

type request struct {
	Op string `json:"op"`

	Name   string          `json:"name"`
	Sha    string          `json:"sha"`
	Shas   []string        `json:"shas"`
	Size   int64           `json:"size"`
	Offset int64           `json:"offset"`
	Length int             `json:"length"`
	After  int             `json:"after"`
	Meta   Meta            `json:"meta"`
	Metas  map[string]Meta `json:"metas"`
	Bin    bool            `json:"bin"`
}

type reply map[string]any

func (s *Server) call(w http.ResponseWriter, r *http.Request) {
	who := r.Header.Get(headerWho)
	stamp := r.Header.Get(headerTime)
	nonce, err := base64.StdEncoding.DecodeString(r.Header.Get(headerNonce))
	if who == "" || len(who) > 64 || err != nil || len(nonce) != nonceSize {
		http.Error(w, "bad request", http.StatusBadRequest)
		return
	}

	// Find the key before reading the body, so a stranger can't make the PC read megabytes.
	var secret []byte
	var loc *Location
	var dev *Device
	pairingRequest := strings.HasPrefix(who, pairWhoPrefix)
	if pairingRequest {
		s.mu.Lock()
		p, ok := s.pairings[strings.TrimPrefix(who, pairWhoPrefix)]
		s.mu.Unlock()
		if ok && s.now().Before(p.expires) {
			s.cfg.mu.Lock()
			loc = s.cfg.location(p.location)
			s.cfg.mu.Unlock()
			secret = p.secret
		}
	} else {
		s.cfg.mu.Lock()
		loc, dev = s.cfg.device(who)
		if dev != nil {
			secret = dev.Key
		}
		s.cfg.mu.Unlock()
	}
	if secret == nil || loc == nil {
		// Unsealed on purpose: there is no key to seal with. The phone says it is no longer paired.
		http.Error(w, "not paired", http.StatusUnauthorized)
		return
	}

	limit := int64(maxBody)
	if pairingRequest {
		limit = 4096
	}
	body, err := io.ReadAll(http.MaxBytesReader(w, r.Body, limit))
	if err != nil {
		http.Error(w, "too large", http.StatusRequestEntityTooLarge)
		return
	}
	head, payload, err := open(secret, nonce, "req", who, stamp, body)
	if err != nil {
		http.Error(w, "not paired", http.StatusUnauthorized)
		return
	}

	respond := func(data reply, out []byte) {
		encoded, _ := json.Marshal(data)
		resNonce := randomBytes(nonceSize)
		salt := append(append([]byte{}, nonce...), resNonce...)
		sealed, err := seal(secret, salt, "res", who, stamp, encoded, out)
		if err != nil {
			http.Error(w, "error", http.StatusInternalServerError)
			return
		}
		w.Header().Set("Content-Type", "application/octet-stream")
		w.Header().Set("Cache-Control", "no-store")
		w.Header().Set(headerNonce, base64.StdEncoding.EncodeToString(resNonce))
		w.Write(sealed)
	}
	fail := func(code, message string) { respond(reply{"error": code, "message": message}, nil) }

	millis, err := strconv.ParseInt(stamp, 10, 64)
	if skew := s.now().Sub(time.UnixMilli(millis)); err != nil || skew > clockSlack || skew < -clockSlack {
		respond(reply{"error": "clock", "message": "the phone and PC clocks differ", "serverTime": s.now().UnixMilli()}, nil)
		return
	}
	if !s.fresh(who + string(nonce)) {
		fail("replay", "this request was already handled")
		return
	}

	var req request
	if err := json.Unmarshal(head, &req); err != nil {
		fail("bad", "unreadable request")
		return
	}

	if pairingRequest {
		if req.Op != "pair" {
			fail("bad", "pair first")
			return
		}
		// One use only, even if two phones scan the same code at once.
		id := strings.TrimPrefix(who, pairWhoPrefix)
		s.mu.Lock()
		_, still := s.pairings[id]
		delete(s.pairings, id)
		s.mu.Unlock()
		if !still {
			fail("used", "this code was already used")
			return
		}
		name := cleanSegment(req.Name)
		if name == "" {
			name = "Phone"
		}
		d, err := s.cfg.addDevice(loc, name)
		if err != nil {
			fail("server", err.Error())
			return
		}
		log.Printf("paired %q with %q", d.Name, loc.Name)
		respond(reply{"device": d.ID, "key": d.Key, "location": loc.ID, "name": loc.Name}, nil)
		return
	}

	s.cfg.mu.Lock()
	dev.LastSeen = s.now().UnixMilli()
	s.lastCall.Store(time.Now().Unix())
	receive, restore, needsApproval, locID, locName, dir := loc.Receive, loc.Restore, loc.RestoreApproval, loc.ID, loc.Name, loc.Dir
	public := s.cfg.PublicURL
	port := s.cfg.Port
	s.cfg.mu.Unlock()

	if req.Op == "hello" {
		info := reply{"protocol": protocolNumber, "location": locID, "name": locName, "receive": receive, "restore": restore,
			"types": []string{"image", "video"}, "restoreApproval": needsApproval, "serverTime": s.now().UnixMilli(),
			"binDays": binDays,
			"urls":    addresses(port, public), "online": false}
		if st, err := s.cfg.store(loc); err == nil {
			info["online"] = true
			info["count"], _ = st.Count()
			if free, err := freeBytes(dir); err == nil {
				info["freeBytes"] = free
			}
		}
		respond(info, nil)
		return
	}

	store, err := s.cfg.store(loc)
	if err != nil {
		fail("offline", err.Error())
		return
	}

	restoreOp := req.Op == "list" || req.Op == "get" || req.Op == "restoreAsk"
	if restoreOp {
		if !restore {
			fail("disabled", "restoring from this location is turned off on the PC")
			return
		}
		if needsApproval && !s.isApproved(who) {
			if req.Op != "restoreAsk" {
				fail("approval", "approve this restore on the PC first")
				return
			}
		}
	} else if !receive {
		fail("disabled", "backing up to this location is turned off on the PC")
		return
	}
	// Removing from a backup needs the same yes on the PC as reading it, so a stolen phone can't empty it.
	if (req.Op == "remove" || req.Op == "bringBack") && needsApproval && !s.isApproved(who) {
		fail("approval", "approve this on the PC first")
		return
	}
	if len(req.Shas) > maxBatch || len(req.Metas) > maxBatch {
		fail("bad", "too many at once")
		return
	}

	failed := func(err error) { log.Printf("%s: %s: %v", locName, req.Op, err); fail("server", err.Error()) }
	switch req.Op {
	case "have":
		have, partial, err := store.Have(who, req.Shas)
		if err != nil {
			failed(err)
			return
		}
		respond(reply{"have": have, "partial": partial}, nil)
	case "put":
		offset, err := store.Put(who, req.Sha, req.Size, req.Offset, payload)
		if err != nil {
			failed(err)
			return
		}
		respond(reply{"offset": offset}, nil)
	case "commit":
		if err := store.Commit(who, req.Sha, req.Size, req.Meta); err != nil {
			failed(err)
			return
		}
		respond(reply{}, nil)
	case "meta":
		if err := store.SetMeta(req.Metas); err != nil {
			failed(err)
			return
		}
		respond(reply{}, nil)
	case "gone":
		if err := store.MarkGone(req.Shas); err != nil {
			failed(err)
			return
		}
		respond(reply{}, nil)
	case "remove":
		if err := store.Remove(req.Shas, s.now()); err != nil {
			failed(err)
			return
		}
		respond(reply{}, nil)
	case "bringBack":
		if err := store.BringBack(req.Shas); err != nil {
			failed(err)
			return
		}
		respond(reply{}, nil)
	case "restoreAsk":
		status := "approved"
		if needsApproval {
			status = s.askApproval(who)
		}
		respond(reply{"status": status}, nil)
	case "list":
		items, next := store.List(req.After, listPage, req.Bin)
		respond(reply{"items": items, "next": next}, nil)
	case "get":
		data, err := store.Read(req.Sha, req.Offset, req.Length)
		if err != nil {
			failed(err)
			return
		}
		respond(reply{}, data)
	default:
		failed(errors.New("unknown request"))
	}
}

func (s *Server) isApproved(device string) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	a := s.approved[device]
	return a != nil && s.now().Before(a.until)
}

func (s *Server) askApproval(device string) string {
	s.mu.Lock()
	defer s.mu.Unlock()
	a := s.approved[device]
	if a != nil && s.now().Before(a.until) {
		return "approved"
	}
	s.approved[device] = &approval{asked: s.now()}
	return "pending"
}

// Waiting lists the devices asking to restore.
func (s *Server) Waiting() []string {
	s.mu.Lock()
	defer s.mu.Unlock()
	var out []string
	for id, a := range s.approved {
		if a.until.IsZero() && s.now().Sub(a.asked) < approvalLife {
			out = append(out, id)
		}
	}
	return out
}

// Decide approves a waiting restore for an hour, or drops it.
func (s *Server) Decide(device string, yes bool) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if a := s.approved[device]; a != nil && yes {
		a.until = s.now().Add(approvalLife)
		return
	}
	delete(s.approved, device)
}
