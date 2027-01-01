// Command sign is used by the release workflow. The key (32 random bytes, base64) comes from
// LUMORA_SIGNING_KEY and is never printed.
//
//	go run ./sign public                  the public key to build into the program
//	go run ./sign sign 2.0.0 program.exe  the program's signature
package main

import (
	"crypto/ed25519"
	"encoding/base64"
	"fmt"
	"os"
	"strings"

	"github.com/aman-dhakar-191/Lumora/server/updatesig"
)

func fail(why string) {
	fmt.Fprintln(os.Stderr, why)
	os.Exit(1)
}

func main() {
	seed, err := base64.StdEncoding.DecodeString(strings.TrimSpace(os.Getenv("LUMORA_SIGNING_KEY")))
	if err != nil || len(seed) != ed25519.SeedSize {
		fail("LUMORA_SIGNING_KEY must be 32 bytes, base64")
	}
	key := ed25519.NewKeyFromSeed(seed)
	switch {
	case len(os.Args) == 2 && os.Args[1] == "public":
		fmt.Print(base64.StdEncoding.EncodeToString(key.Public().(ed25519.PublicKey)))
	case len(os.Args) == 4 && os.Args[1] == "sign":
		program, err := os.ReadFile(os.Args[3])
		if err != nil {
			fail(err.Error())
		}
		fmt.Print(base64.StdEncoding.EncodeToString(ed25519.Sign(key, updatesig.Message(os.Args[2], program))))
	default:
		fail("usage: sign public | sign sign <version> <program>")
	}
}
