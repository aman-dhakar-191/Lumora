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
	"log"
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
	Gone bool `json:"gone,omitempty"`
	// Removed is when the owner removed it from the backup on the phone, or 0. It waits that long in the bin,
	// where it can be brought back, and is then deleted for good (see Purge).
	Removed int64 `json:"removed,omitempty"`
	AddedAt int64 `json:"addedAt"`
}

// binLife is how long a removed file waits before it is deleted.
const (
	binDays = 30
	binLife = binDays * 24 * time.Hour
)

// Store is the files and the index of one backup location. The only way a backed-up file is deleted is Purge,
// for files the owner removed at least binLife ago.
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
	s.regroup()
	return s, nil
}

// albumsDir holds one folder per Lumora album, beside the folders copied from the phone.
const albumsDir = "Albums"

// folderFor is the folder under "files" for meta: its Lumora album's, or else the phone folder. A file in
// several albums is stored once: it stays in the one it is already in (current), or goes to the first.
func folderFor(meta Meta, current string) string {
	first := ""
	for _, album := range meta.Albums {
		name := cleanSegment(album)
		if name == "" {
			continue
		}
		folder := path.Join(albumsDir, name)
		if strings.EqualFold(folder, current) {
			return folder
		}
		if first == "" {
			first = folder
		}
	}
	if first != "" {
		return first
	}
	return cleanFolder(meta.Path)
}

// place moves a stored file to the folder its albums now call for, and says whether it moved. A file that
// can't be moved (open in another program, changed on the PC) stays, and is tried again next time.
func (s *Store) place(it *Item) bool {
	current := path.Dir(it.File)
	if current == "." {
		current = ""
	}
	want := folderFor(it.Meta, current)
	if strings.EqualFold(want, current) || !s.onDisk(it) {
		return false
	}
	meta := it.Meta
	meta.Name = path.Base(it.File)
	rel, err := s.freeName(want, meta.Name, it.Sha)
	if err != nil {
		return false
	}
	if err := os.MkdirAll(filepath.Dir(s.abs(rel)), 0o700); err != nil {
		return false
	}
	old := s.abs(it.File)
	if err := os.Rename(old, s.abs(rel)); err != nil {
		return false
	}
	it.File = rel
	s.dropEmptyDirs(filepath.Dir(old))
	return true
}

// regroup places every file, which moves a backup made by an earlier version into album folders.
func (s *Store) regroup() {
	var moved []*Item
	for _, sha := range s.order {
		if it := s.items[sha]; s.place(it) {
			moved = append(moved, it)
		}
	}
	if len(moved) == 0 {
		return
	}
	// If this can't be written the phone finds those files missing and sends them again, which lands on
	// the moved copies.
	if err := s.append(moved...); err != nil {
		log.Printf("%s: noting moved files: %v", s.dir, err)
		return
	}
	log.Printf("%s: moved %d files into their folders", s.dir, len(moved))
}

// dropEmptyDirs removes dir and its parents while empty; Remove refuses one with something in it.
func (s *Store) dropEmptyDirs(dir string) {
	root := filepath.Join(s.dir, "files")
	for ; strings.HasPrefix(dir, root+string(os.PathSeparator)); dir = filepath.Dir(dir) {
		if os.Remove(dir) != nil {
			return
		}
	}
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
// Asking also clears "gone" and takes the file out of the bin: the phone has it again.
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
			if it.Gone || it.Removed > 0 {
				it.Gone, it.Removed = false, 0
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
		if it.Removed > 0 {
			it.Removed, it.Gone = 0, false
			return s.append(it)
		}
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
	rel, err := s.freeName(folderFor(meta, ""), meta.Name, sha)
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

// freeName is where to put a file in folder: its own name, with part of the hash added when a different
// file already has that name.
func (s *Store) freeName(folder, original, sha string) (string, error) {
	name := cleanSegment(original)
	if name == "" {
		name = "file-" + sha[:12]
	}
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
			s.place(it)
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

// Remove moves files to the bin.
func (s *Store) Remove(shas []string, now time.Time) error {
	return s.setRemoved(shas, now.UnixMilli())
}

// BringBack takes files out of the bin.
func (s *Store) BringBack(shas []string) error {
	return s.setRemoved(shas, 0)
}

func (s *Store) setRemoved(shas []string, at int64) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	var changed []*Item
	for _, sha := range shas {
		if it := s.items[sha]; it != nil && (it.Removed > 0) != (at > 0) {
			it.Removed = at
			changed = append(changed, it)
		}
	}
	if len(changed) == 0 {
		return nil
	}
	return s.append(changed...)
}

// Binned returns the SHA-256s waiting in the bin.
func (s *Store) Binned() []string {
	s.mu.Lock()
	defer s.mu.Unlock()
	var out []string
	for _, sha := range s.order {
		if s.items[sha].Removed > 0 {
			out = append(out, sha)
		}
	}
	return out
}

// Purge deletes for good the files that have been in the bin for binLife, and says how many went.
// A file that someone has changed on the PC is left where it is, and only forgotten.
func (s *Store) Purge(now time.Time) (int, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	kept := s.order[:0:0]
	purged := 0
	for _, sha := range s.order {
		it := s.items[sha]
		if it.Removed == 0 || now.Sub(time.UnixMilli(it.Removed)) < binLife {
			kept = append(kept, sha)
			continue
		}
		p := s.abs(it.File)
		if got, _, err := hashFile(p); err == nil && got == sha {
			if err := os.Remove(p); err != nil {
				kept = append(kept, sha) // in use: try again later
				continue
			}
			s.dropEmptyDirs(filepath.Dir(p))
		}
		delete(s.items, sha)
		purged++
	}
	if purged == 0 {
		return 0, nil
	}
	s.order = kept
	return purged, s.compact()
}

// List returns up to limit items from position after, and the next position (-1 at the end). Files in the
// bin are listed only when bin is true.
func (s *Store) List(after, limit int, bin bool) ([]Item, int) {
	s.mu.Lock()
	defer s.mu.Unlock()
	out := []Item{}
	if after < 0 {
		after = 0
	}
	i := after
	for ; i < len(s.order) && len(out) < limit; i++ {
		if it := s.items[s.order[i]]; (bin || it.Removed == 0) && s.onDisk(it) {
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

// Count is how many files are in the backup, and how many more wait in the bin.
func (s *Store) Count() (kept, binned int) {
	s.mu.Lock()
	defer s.mu.Unlock()
	for _, it := range s.items {
		if it.Removed > 0 {
			binned++
		} else {
			kept++
		}
	}
	return kept, binned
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
