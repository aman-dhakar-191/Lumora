package main

import (
	"path"
	"strings"
	"unicode/utf8"
)

// Names and folders come from the phone. They are cleaned here so nothing can be written outside
// the location's folder and nothing is a name Windows refuses.

var reservedNames = map[string]bool{
	"con": true, "prn": true, "aux": true, "nul": true,
	"com1": true, "com2": true, "com3": true, "com4": true, "com5": true, "com6": true, "com7": true, "com8": true, "com9": true,
	"lpt1": true, "lpt2": true, "lpt3": true, "lpt4": true, "lpt5": true, "lpt6": true, "lpt7": true, "lpt8": true, "lpt9": true,
}

const maxSegment = 120

// cleanSegment makes one file or folder name safe; it returns "" when nothing usable is left.
func cleanSegment(s string) string {
	s = strings.ToValidUTF8(s, "_")
	s = strings.Map(func(r rune) rune {
		if r < 32 || strings.ContainsRune(`<>:"|?*/\`, r) {
			return '_'
		}
		return r
	}, s)
	s = strings.TrimRight(strings.TrimSpace(s), ". ")
	if len(s) > maxSegment {
		ext := path.Ext(s)
		if len(ext) > 12 {
			ext = ""
		}
		keep := maxSegment - len(ext)
		for keep > 0 && !utf8.RuneStart(s[keep]) {
			keep--
		}
		s = strings.TrimRight(s[:keep], ". ") + ext
	}
	if s == "" || s == "." || s == ".." {
		return ""
	}
	stem := strings.ToLower(s)
	if i := strings.IndexByte(stem, '.'); i >= 0 {
		stem = stem[:i]
	}
	if reservedNames[strings.TrimSpace(stem)] {
		s = "_" + s
	}
	return s
}

// cleanFolder turns a phone folder such as "DCIM/Camera" into safe slash-separated segments.
func cleanFolder(folder string) string {
	var parts []string
	for _, p := range strings.FieldsFunc(folder, func(r rune) bool { return r == '/' || r == '\\' }) {
		if c := cleanSegment(p); c != "" {
			parts = append(parts, c)
		}
		if len(parts) == 8 {
			break
		}
	}
	return strings.Join(parts, "/")
}
