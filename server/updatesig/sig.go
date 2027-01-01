// Package updatesig is what a release of the PC program signs: the version together with the program, so an
// older signed program can't be passed off as a newer one.
package updatesig

import (
	"crypto/sha256"
	"encoding/hex"
)

// Message is the bytes the release key signs.
func Message(version string, program []byte) []byte {
	sum := sha256.Sum256(program)
	return []byte("lumora-backup\n" + version + "\n" + hex.EncodeToString(sum[:]))
}
