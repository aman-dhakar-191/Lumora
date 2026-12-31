package main

// The wire format shared with app/src/insider/java/com/aman/lumora/backup/Wire.kt.
//
// Every request and response body is AES-256-GCM sealed with a key that only one phone and one
// backup location hold. So a request is both encrypted and signed: without the key nobody between
// the two (the Wi-Fi, Cloudflare) can read it, change it or make one.
//
//	key   = HKDF-SHA256(ikm = secret, salt = nonce(s), info = "lumora1 req" | "lumora1 res")
//	iv    = 12 zero bytes (safe: the salt is random per message, so no key is used twice)
//	aad   = "lumora1\n<req|res>\n<who>\n<time>\n<base64 nonce(s)>"
//	plain = uint32 header length | JSON header | binary payload

import (
	"crypto/aes"
	"crypto/cipher"
	"crypto/hkdf"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/binary"
	"errors"
)

const (
	headerWho   = "X-Lumora-Device"
	headerTime  = "X-Lumora-Time"
	headerNonce = "X-Lumora-Nonce"

	nonceSize = 16
	// chunkSize is what the phone sends and asks for at a time: far below the 100 MB a
	// Cloudflare tunnel accepts per request.
	chunkSize = 4 << 20
	// maxBody bounds a request: one chunk plus its header, or a large batch of hashes.
	maxBody = chunkSize + 2<<20
)

func messageKey(secret, salt []byte, direction string) (cipher.AEAD, error) {
	key, err := hkdf.Key(sha256.New, secret, salt, "lumora1 "+direction, 32)
	if err != nil {
		return nil, err
	}
	block, err := aes.NewCipher(key)
	if err != nil {
		return nil, err
	}
	return cipher.NewGCM(block)
}

func aad(direction, who, time string, salt []byte) []byte {
	return []byte("lumora1\n" + direction + "\n" + who + "\n" + time + "\n" + base64.StdEncoding.EncodeToString(salt))
}

func seal(secret, salt []byte, direction, who, time string, header, payload []byte) ([]byte, error) {
	gcm, err := messageKey(secret, salt, direction)
	if err != nil {
		return nil, err
	}
	plain := make([]byte, 4, 4+len(header)+len(payload))
	binary.BigEndian.PutUint32(plain, uint32(len(header)))
	plain = append(plain, header...)
	plain = append(plain, payload...)
	return gcm.Seal(nil, make([]byte, 12), plain, aad(direction, who, time, salt)), nil
}

func open(secret, salt []byte, direction, who, time string, body []byte) (header, payload []byte, err error) {
	gcm, err := messageKey(secret, salt, direction)
	if err != nil {
		return nil, nil, err
	}
	plain, err := gcm.Open(nil, make([]byte, 12), body, aad(direction, who, time, salt))
	if err != nil {
		return nil, nil, errors.New("this message was not sealed with this phone's key")
	}
	if len(plain) < 4 {
		return nil, nil, errors.New("short message")
	}
	n := int(binary.BigEndian.Uint32(plain))
	if n < 0 || n > len(plain)-4 {
		return nil, nil, errors.New("bad header length")
	}
	return plain[4 : 4+n], plain[4+n:], nil
}

func randomBytes(n int) []byte {
	b := make([]byte, n)
	if _, err := rand.Read(b); err != nil {
		panic(err)
	}
	return b
}

func randomID() string { return base64.RawURLEncoding.EncodeToString(randomBytes(12)) }
