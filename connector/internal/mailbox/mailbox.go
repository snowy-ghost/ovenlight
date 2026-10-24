// Package mailbox is Pilot Light's mailbox on the connector's side: Keep Warm copies left
// sealed on the relay, so a phone can open one while the app's computer can't be reached.
//
// Each body is sealed once, with AES-256-GCM under a random key of its own. Each device's
// manifest for an app names its bodies with their keys and is sealed to that device's push
// key with HPKE, in push's suite under its own info, so only that device learns which
// bodies are its and how to open them. A starter copy, for an invite not yet claimed, is
// sealed under a key derived from the invite's auth key and signed by the connector's
// Ed25519 key, whose public half the invite link carries. The relay holds only
// ciphertext, under names that say nothing of what they hold.
package mailbox

import (
	"crypto/aes"
	"crypto/cipher"
	"crypto/ecdh"
	"crypto/ed25519"
	"crypto/hkdf"
	"crypto/hpke"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"errors"
	"strings"
	"time"

	"github.com/snowy-ghost/ovenlight/connector/internal/copies"
)

// The labels that bind each derivation and seal to its one use.
const (
	copyInfo   = "ovenlight copy v1"
	slotLabel  = "ovenlight slot v1"
	starterID  = "ovenlight starter id v1"
	starterKey = "ovenlight starter key v1"
)

// Manifest kinds.
const (
	KindCopy    = "copy"
	KindRemoved = "removed" // the person's access ended: the phone wipes the copy and the app
	KindOff     = "off"     // Keep Warm keeps no copy for the person any more: the phone wipes the copy
	KindStarter = "starter"
)

// Manifest is a device's copy of one app as the mailbox holds it: a direct copy's
// manifest plus what says which app and kind it is, and each body's object and key.
type Manifest struct {
	Version int    `json:"version"`
	Kind    string `json:"kind"`
	Host    string `json:"host"`
	// Seq is newer than every earlier manifest's for the slot, so none can be put back.
	Seq  int64     `json:"seq"`
	Made time.Time `json:"made"`
	// Expires is a starter's: the invite's expiry, claim grace included.
	Expires *time.Time      `json:"expires,omitempty"`
	Whoami  json.RawMessage `json:"whoami"`
	Entries []Entry         `json:"entries"`
}

// Entry is one answer in a copy: Body stays the body's SHA-256, Chunk names its object
// and Key opens it.
type Entry struct {
	copies.Entry
	Chunk string `json:"chunk"`
	Key   string `json:"key"` // 32 bytes, standard base64
}

// NameSize is the bytes in an object's name.
const NameSize = 16

var kem = hpke.DHKEM(ecdh.X25519())

// ErrOpen is an object that doesn't open: the wrong key, or one changed or forged.
var ErrOpen = errors.New("the object doesn't open with this key")

func encode(b []byte) string { return base64.RawURLEncoding.EncodeToString(b) }

// NewName is a random object name, a body's.
func NewName() string {
	b := make([]byte, NameSize)
	rand.Read(b)
	return encode(b)
}

// NewKey is a random body key.
func NewKey() []byte {
	b := make([]byte, 32)
	rand.Read(b)
	return b
}

// SlotName is where a device's manifest for an app lives, from the device's push key for
// that app (its 32-byte raw public key). Both sides derive it, so neither stores it.
func SlotName(pushKey []byte) string {
	sum := sha256.Sum256(append([]byte(slotLabel), pushKey...))
	return encode(sum[:NameSize])
}

// seal is AES-256-GCM with a random nonce in front and no associated data.
func seal(key, plain []byte) ([]byte, error) {
	aead, err := gcm(key)
	if err != nil {
		return nil, err
	}
	nonce := make([]byte, aead.NonceSize())
	rand.Read(nonce)
	return aead.Seal(nonce, nonce, plain, nil), nil
}

func open(key, object []byte) ([]byte, error) {
	aead, err := gcm(key)
	if err != nil {
		return nil, err
	}
	if len(object) < aead.NonceSize() {
		return nil, ErrOpen
	}
	plain, err := aead.Open(nil, object[:aead.NonceSize()], object[aead.NonceSize():], nil)
	if err != nil {
		return nil, ErrOpen
	}
	return plain, nil
}

func gcm(key []byte) (cipher.AEAD, error) {
	block, err := aes.NewCipher(key)
	if err != nil {
		return nil, err
	}
	return cipher.NewGCM(block)
}

// SealBody seals a body under its key.
func SealBody(key, body []byte) ([]byte, error) { return seal(key, body) }

// OpenBody opens a body, as the phone does.
func OpenBody(key, object []byte) ([]byte, error) { return open(key, object) }

// SealManifest seals a manifest's JSON to a device's push key (raw, 32 bytes): the
// encapsulated key, then the ciphertext.
func SealManifest(pushKey, manifest []byte) ([]byte, error) {
	pk, err := kem.NewPublicKey(pushKey)
	if err != nil {
		return nil, err
	}
	return hpke.Seal(pk, hpke.HKDFSHA256(), hpke.ChaCha20Poly1305(), []byte(copyInfo), manifest)
}

// OpenManifest opens a sealed manifest with the device's private key, as the phone does.
// The connector never holds one: this is for tests.
func OpenManifest(priv hpke.PrivateKey, object []byte) ([]byte, error) {
	return hpke.Open(priv, hpke.HKDFSHA256(), hpke.ChaCha20Poly1305(), []byte(copyInfo), object)
}

// Starter is the name and key of an invite's starter copy of the app at host, from the
// invite's KeyHash: the SHA-256 of its auth key, which the link carries.
func Starter(keyHash [32]byte, host string) (name string, key []byte) {
	host = strings.ToLower(host)
	id, err := hkdf.Key(sha256.New, keyHash[:], nil, starterID+host, NameSize)
	if err != nil {
		panic(err) // only for a length HKDF can't give
	}
	key, err = hkdf.Key(sha256.New, keyHash[:], nil, starterKey+host, 32)
	if err != nil {
		panic(err)
	}
	return encode(id), key
}

// SealStarter signs a starter manifest's JSON and seals the signature, then the JSON,
// under the starter's key.
func SealStarter(key []byte, signer ed25519.PrivateKey, manifest []byte) ([]byte, error) {
	return seal(key, append(ed25519.Sign(signer, manifest), manifest...))
}

// OpenStarter opens a starter and checks that signer signed it, as the phone does, and
// returns the manifest's JSON.
func OpenStarter(key []byte, signer ed25519.PublicKey, object []byte) ([]byte, error) {
	plain, err := open(key, object)
	if err != nil {
		return nil, err
	}
	if len(plain) < ed25519.SignatureSize || !ed25519.Verify(signer, plain[ed25519.SignatureSize:], plain[:ed25519.SignatureSize]) {
		return nil, ErrOpen
	}
	return plain[ed25519.SignatureSize:], nil
}

// SigningKeyText is a signing key's public half as the invite link carries it.
func SigningKeyText(pub ed25519.PublicKey) string { return encode(pub) }
