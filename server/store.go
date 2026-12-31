package main

import (
	"bufio"
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"path"
	"path/filepath"
	"strings"
	"sync"
	"time"
)

// Meta is what the phone says about a file, so that a restore can put it back where it was.
type Meta struct {
	Name     string   `json:"name"`
	Path     string   `json:"path"`
	Mime     string   `json:"mime"`
	Taken    int64    `json:"taken,omitempty"`
	Modified int64    `json:"modified,omitempty"`
	Albums   []string `json:"albums,omitempty"`
	Hidden   bool     `json:"hidden,omitempty"`
}

// Item is one stored file. There is one per SHA-256, which is what keeps the backup free of
// duplicates.
type Item struct {
	Sha  string `json:"sha"`
	Size int64  `json:"size"`
	// File is where it is under the location's "files" folder, slash separated.
	File string `json:"file"`
	Meta Meta   `json:"meta"`
	// Gone means the phone reported that it was deleted there. The file is kept; a restore skips
	// it unless asked.
	Gone    bool  `json:"gone,omitempty"`
	AddedAt int64 `json:"addedAt"`
}

// Store is the files and the index of one backup location. It has no way to delete a backed-up file.
type Store struct {
	mu    sync.Mutex
	dir   string
	items map[string]*Item
	order []string // SHA-256s in the order first added, so listing can be paged
}

var errNotHex = errors.New("not a SHA-256")

func validSha(s string) bool {
	if len(s) != 64 {
		return false
	}
	for _, c := range s {
		if (c < '0' || c > '9') && (c < 'a' || c > 'f') {
			return false
		}
	}
	return true
}

func openStore(dir string) (*Store, error) {
	s := &Store{dir: dir, items: map[string]*Item{}}
	f, err := os.Open(s.indexPath())
	if errors.Is(err, os.ErrNotExist) {
		return s, nil
	}
	if err != nil {
		return nil, err
	}
	lines := 0
	r := bufio.NewReader(f)
	for {
		line, err := r.ReadBytes('\n')
		if len(bytes.TrimSpace(line)) > 0 {
			var it Item
			// A line cut off by a power cut is skipped: the phone sees the file as missing and sends it again.
			if json.Unmarshal(line, &it) == nil && validSha(it.Sha) {
				lines++
				if _, seen := s.items[it.Sha]; !seen {
					s.order = append(s.order, it.Sha)
				}
				s.items[it.Sha] = &it
			}
		}
		if err == io.EOF {
			break
		}
		if err != nil {
			f.Close()
			return nil, err
		}
	}
	f.Close()
	if lines > 2*len(s.items)+100 {
		if err := s.compact(); err != nil {
			return nil, err
		}
	}
	return s, nil
}

func (s *Store) indexPath() string { return filepath.Join(s.dir, "index.jsonl") }

// Available reports whether the location's folder is there (a USB drive can be unplugged).
func (s *Store) Available() bool {
	info, err := os.Stat(s.dir)
	return err == nil && info.IsDir()
}

func (s *Store) compact() error {
	var buf bytes.Buffer
	for _, sha := range s.order {
		line, err := json.Marshal(s.items[sha])
		if err != nil {
			return err
		}
		buf.Write(line)
		buf.WriteByte('\n')
	}
	return writeFileAtomic(s.indexPath(), buf.Bytes())
}

// append records items at the end of the index and makes sure they are on the disk.
func (s *Store) append(items ...*Item) error {
	var buf bytes.Buffer
	// Start on a fresh line in case the last write was cut off.
	buf.WriteByte('\n')
	for _, it := range items {
		line, err := json.Marshal(it)
		if err != nil {
			return err
		}
		buf.Write(line)
		buf.WriteByte('\n')
	}
	f, err := os.OpenFile(s.indexPath(), os.O_CREATE|os.O_WRONLY|os.O_APPEND, 0o600)
	if err != nil {
		return err
	}
	if _, err := f.Write(buf.Bytes()); err != nil {
		f.Close()
		return err
	}
	if err := f.Sync(); err != nil {
		f.Close()
		return err
	}
	return f.Close()
}

func (s *Store) abs(rel string) string { return filepath.Join(s.dir, "files", filepath.FromSlash(rel)) }

// onDisk is false when someone removed or changed the file on the PC, so it gets sent again.
func (s *Store) onDisk(it *Item) bool {
	info, err := os.Stat(s.abs(it.File))
	return err == nil && info.Size() == it.Size
}

func (s *Store) partialPath(device, sha string) string {
	return filepath.Join(s.dir, "partial", cleanSegment(device)+"-"+sha)
}

// Have splits the asked hashes into those stored and, for the rest, how much of each has arrived.
// Asking also clears "gone": the phone has it again.
func (s *Store) Have(device string, shas []string) (have []string, partial map[string]int64, err error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	have, partial = []string{}, map[string]int64{}
	var back []*Item
	for _, sha := range shas {
		if !validSha(sha) {
			return nil, nil, errNotHex
		}
		if it := s.items[sha]; it != nil && s.onDisk(it) {
			have = append(have, sha)
			if it.Gone {
				it.Gone = false
				back = append(back, it)
			}
			continue
		}
		if info, err := os.Stat(s.partialPath(device, sha)); err == nil {
			partial[sha] = info.Size()
		}
	}
	if len(back) > 0 {
		err = s.append(back...)
	}
	return have, partial, err
}

// Put adds a chunk at offset. When the offset isn't where the partial file ends, nothing is
// written and the current length is returned so the phone can continue from there.
func (s *Store) Put(device, sha string, size, offset int64, chunk []byte) (int64, error) {
	if !validSha(sha) {
		return 0, errNotHex
	}
	if size < 0 || offset < 0 || offset+int64(len(chunk)) > size {
		return 0, errors.New("chunk is outside the file")
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if free, err := freeBytes(s.dir); err == nil && free < uint64(size-offset)+(1<<30) {
		return 0, errors.New("this location is almost full")
	}
	p := s.partialPath(device, sha)
	if err := os.MkdirAll(filepath.Dir(p), 0o700); err != nil {
		return 0, err
	}
	f, err := os.OpenFile(p, os.O_CREATE|os.O_WRONLY, 0o600)
	if err != nil {
		return 0, err
	}
	defer f.Close()
	info, err := f.Stat()
	if err != nil {
		return 0, err
	}
	have := info.Size()
	if have > size { // left over from something else: start again
		if err := f.Truncate(0); err != nil {
			return 0, err
		}
		have = 0
	}
	if offset != have {
		return have, nil
	}
	if _, err := f.WriteAt(chunk, offset); err != nil {
		return have, err
	}
	return offset + int64(len(chunk)), nil
}

func hashFile(p string) (string, int64, error) {
	f, err := os.Open(p)
	if err != nil {
		return "", 0, err
	}
	defer f.Close()
	h := sha256.New()
	n, err := io.Copy(h, f)
	if err != nil {
		return "", 0, err
	}
	return hex.EncodeToString(h.Sum(nil)), n, nil
}

// Commit checks the assembled file against its hash and moves it into the backup.
func (s *Store) Commit(device, sha string, size int64, meta Meta) error {
	if !validSha(sha) {
		return errNotHex
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if it := s.items[sha]; it != nil && s.onDisk(it) {
		os.Remove(s.partialPath(device, sha))
		return nil
	}
	p := s.partialPath(device, sha)
	if size == 0 {
		if err := os.MkdirAll(filepath.Dir(p), 0o700); err != nil {
			return err
		}
		if err := os.WriteFile(p, nil, 0o600); err != nil {
			return err
		}
	}
	// Flush before trusting it: a power cut must not leave an indexed file that is half there.
	if f, err := os.OpenFile(p, os.O_RDWR, 0o600); err == nil {
		f.Sync()
		f.Close()
	}
	got, n, err := hashFile(p)
	if err != nil {
		return err
	}
	if got != sha || n != size {
		os.Remove(p)
		return errors.New("the file arrived damaged or changed; send it again")
	}
	rel, err := s.freeName(meta, sha)
	if err != nil {
		return err
	}
	dest := s.abs(rel)
	if err := os.MkdirAll(filepath.Dir(dest), 0o700); err != nil {
		return err
	}
	if err := os.Rename(p, dest); err != nil {
		return err
	}
	if meta.Modified > 0 {
		t := time.UnixMilli(meta.Modified)
		os.Chtimes(dest, t, t)
	}
	old := s.items[sha]
	it := &Item{Sha: sha, Size: size, File: rel, Meta: meta, AddedAt: time.Now().UnixMilli()}
	if err := s.append(it); err != nil {
		return err
	}
	if old == nil {
		s.order = append(s.order, sha)
	}
	s.items[sha] = it
	return nil
}

// freeName is where to put a new file: its own folder and name, with part of the hash added when
// a different file already has that name.
func (s *Store) freeName(meta Meta, sha string) (string, error) {
	name := cleanSegment(meta.Name)
	if name == "" {
		name = "file-" + sha[:12]
	}
	folder := cleanFolder(meta.Path)
	ext := path.Ext(name)
	stem := strings.TrimSuffix(name, ext)
	for _, candidate := range []string{name, stem + " (" + sha[:8] + ")" + ext, stem + " (" + sha + ")" + ext} {
		rel := path.Join(folder, candidate)
		_, err := os.Lstat(s.abs(rel))
		if errors.Is(err, os.ErrNotExist) {
			return rel, nil
		}
		if err != nil {
			return "", err
		}
		// Already there with these very bytes (the index lost it): reuse the name.
		if got, _, err := hashFile(s.abs(rel)); err == nil && got == sha {
			return rel, nil
		}
	}
	return "", fmt.Errorf("no free name for %q", name)
}

// SetMeta updates albums and folder names of files already stored.
func (s *Store) SetMeta(metas map[string]Meta) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	var changed []*Item
	for sha, meta := range metas {
		if it := s.items[sha]; it != nil {
			it.Meta = meta
			changed = append(changed, it)
		}
	}
	if len(changed) == 0 {
		return nil
	}
	return s.append(changed...)
}

// MarkGone records that files were deleted on the phone. The files stay.
func (s *Store) MarkGone(shas []string) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	var changed []*Item
	for _, sha := range shas {
		if it := s.items[sha]; it != nil && !it.Gone {
			it.Gone = true
			changed = append(changed, it)
		}
	}
	if len(changed) == 0 {
		return nil
	}
	return s.append(changed...)
}

// List returns up to limit items from position after, and the next position (-1 at the end).
func (s *Store) List(after, limit int) ([]Item, int) {
	s.mu.Lock()
	defer s.mu.Unlock()
	out := []Item{}
	if after < 0 {
		after = 0
	}
	i := after
	for ; i < len(s.order) && len(out) < limit; i++ {
		if it := s.items[s.order[i]]; s.onDisk(it) {
			out = append(out, *it)
		}
	}
	if i >= len(s.order) {
		return out, -1
	}
	return out, i
}

// Read returns up to length bytes of a stored file from offset.
func (s *Store) Read(sha string, offset int64, length int) ([]byte, error) {
	s.mu.Lock()
	it := s.items[sha]
	var p string
	if it != nil {
		p = s.abs(it.File)
	}
	s.mu.Unlock()
	if it == nil {
		return nil, errors.New("no such file in this backup")
	}
	f, err := os.Open(p)
	if err != nil {
		return nil, err
	}
	defer f.Close()
	if length <= 0 || length > chunkSize {
		length = chunkSize
	}
	buf := make([]byte, length)
	n, err := f.ReadAt(buf, offset)
	if err != nil && err != io.EOF {
		return nil, err
	}
	return buf[:n], nil
}

func (s *Store) Count() int {
	s.mu.Lock()
	defer s.mu.Unlock()
	return len(s.items)
}

func writeFileAtomic(p string, data []byte) error {
	tmp := p + ".tmp"
	f, err := os.OpenFile(tmp, os.O_CREATE|os.O_WRONLY|os.O_TRUNC, 0o600)
	if err != nil {
		return err
	}
	if _, err := f.Write(data); err != nil {
		f.Close()
		return err
	}
	if err := f.Sync(); err != nil {
		f.Close()
		return err
	}
	if err := f.Close(); err != nil {
		return err
	}
	return os.Rename(tmp, p)
}
