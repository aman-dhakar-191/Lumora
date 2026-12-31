package main

import (
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"
)

// Device is a paired phone. Key is what seals its messages; removing the device ends its access.
type Device struct {
	ID       string `json:"id"`
	Name     string `json:"name"`
	Key      []byte `json:"key"`
	Paired   int64  `json:"paired"`
	LastSeen int64  `json:"lastSeen"`
}

// Location is one place backups go: a folder with its own identity, keys and rules.
type Location struct {
	ID              string    `json:"id"`
	Name            string    `json:"name"`
	Dir             string    `json:"dir"`
	Receive         bool      `json:"receive"`
	Restore         bool      `json:"restore"`
	RestoreApproval bool      `json:"restoreApproval"`
	Devices         []*Device `json:"devices"`
}

type Config struct {
	Port      int    `json:"port"`
	AdminPort int    `json:"adminPort"`
	PublicURL string `json:"publicUrl"`
	// A Cloudflare Access service token, if Access guards the public address. Given to phones at pairing.
	AccessClientID     string      `json:"accessClientId,omitempty"`
	AccessClientSecret string      `json:"accessClientSecret,omitempty"`
	Locations          []*Location `json:"locations"`

	mu     sync.Mutex
	path   string
	stores map[string]*Store
}

func loadConfig(dir string) (*Config, error) {
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return nil, err
	}
	c := &Config{Port: 8765, AdminPort: 8766, path: filepath.Join(dir, "server.json"), stores: map[string]*Store{}}
	data, err := os.ReadFile(c.path)
	if errors.Is(err, os.ErrNotExist) {
		return c, c.save()
	}
	if err != nil {
		return nil, err
	}
	if err := json.Unmarshal(data, c); err != nil {
		return nil, err
	}
	return c, nil
}

// save must be called with mu held, or before the server starts.
func (c *Config) save() error {
	data, err := json.MarshalIndent(c, "", "  ")
	if err != nil {
		return err
	}
	return writeFileAtomic(c.path, data)
}

func (c *Config) location(id string) *Location {
	for _, l := range c.Locations {
		if l.ID == id {
			return l
		}
	}
	return nil
}

// device finds which location a device id belongs to.
func (c *Config) device(id string) (*Location, *Device) {
	for _, l := range c.Locations {
		for _, d := range l.Devices {
			if d.ID == id {
				return l, d
			}
		}
	}
	return nil, nil
}

// AddLocation creates the folder and gives it a new identity.
func (c *Config) AddLocation(name, dir string) (*Location, error) {
	name, dir = strings.TrimSpace(name), strings.TrimSpace(dir)
	if name == "" || dir == "" {
		return nil, errors.New("give the location a name and a folder")
	}
	if !filepath.IsAbs(dir) {
		return nil, errors.New("use a full folder path, like D:\\Lumora Backup")
	}
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return nil, err
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	for _, l := range c.Locations {
		if strings.EqualFold(filepath.Clean(l.Dir), filepath.Clean(dir)) {
			return nil, errors.New("that folder is already a location")
		}
	}
	l := &Location{ID: randomID(), Name: name, Dir: filepath.Clean(dir), Receive: true, Restore: true, RestoreApproval: true}
	c.Locations = append(c.Locations, l)
	return l, c.save()
}

// store opens a location's index once. It fails while the folder is missing.
func (c *Config) store(l *Location) (*Store, error) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if s := c.stores[l.ID]; s != nil && s.Available() {
		return s, nil
	}
	info, err := os.Stat(l.Dir)
	if err != nil || !info.IsDir() {
		delete(c.stores, l.ID)
		return nil, errors.New("this location's folder is not available (is the drive plugged in?)")
	}
	s, err := openStore(l.Dir)
	if err != nil {
		return nil, err
	}
	c.stores[l.ID] = s
	return s, nil
}

func (c *Config) addDevice(l *Location, name string) (*Device, error) {
	c.mu.Lock()
	defer c.mu.Unlock()
	d := &Device{ID: randomID(), Name: name, Key: randomBytes(32), Paired: time.Now().UnixMilli()}
	l.Devices = append(l.Devices, d)
	return d, c.save()
}

func (c *Config) removeDevice(id string) error {
	c.mu.Lock()
	defer c.mu.Unlock()
	for _, l := range c.Locations {
		for i, d := range l.Devices {
			if d.ID == id {
				l.Devices = append(l.Devices[:i:i], l.Devices[i+1:]...)
				return c.save()
			}
		}
	}
	return nil
}
