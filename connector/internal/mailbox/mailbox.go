// Package mailbox is Pilot Light's mailbox on the connector's side: Keep Warm copies left
// sealed on the relay, so a phone can open one while the app's computer can't be reached.
//
// Each body is sealed once, with AES-256-GCM under a random key of its own. Each device's
// manifest for an app names its bodies with their keys and is sealed to that device's push
// key with HPKE, in push's suite under its own info, so only that device learns which
// bodies are its and how to open them. A starter copy, for an invite not yet claimed, is
// sealed under a key derived from the invite's auth key and signed by the connector's
// Ed25519 key, whose public half the invite link carries. The relay holds only
// ciphertext, under names that say nothing of what they hold. The bytes themselves are
// package seal's, which Android's Go core shares.
package mailbox

import (
	"crypto/ed25519"
	"crypto/rand"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"strings"
	"time"

	"github.com/snowy-ghost/ovenlight/connector/internal/copies"
	"github.com/snowy-ghost/ovenlight/connector/seal"
)

// Manifest kinds.
const (
	KindCopy    = "copy"
	KindRemoved = "removed" // the person's access ended: the phone wipes the copy and the app
	KindOff     = "off"     // the phone wipes its copy, ordered by seq alone like removed: its whoami names the person the phone reaches the app as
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
	// MaxAge is a copy's or starter's: how many seconds the phone may keep it, the app's
	// Keep Warm limit. A revocation carries none.
	MaxAge int64 `json:"maxAge,omitempty"`
	// Expires is a starter's: the invite's expiry, claim grace included.
	Expires *time.Time `json:"expires,omitempty"`
	// Invite is a starter's: the ID of the invite it was made for, which the phone checks
	// against the link's invite, so a starter sealed again under another invite's key
	// opens nowhere.
	Invite  string          `json:"invite,omitempty"`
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

// Small is the most bytes the relay may let a manifest or starter in at past a day's writes,
// on the room it keeps for revocations (relay src/index.ts, isRevocation).
const Small = 1 << 10

// Pad is plain, a manifest's JSON that sealed to sealed bytes, with a "pad" field after its
// last that takes it past Small sealed the same way, so the relay never lets it into that
// room (the redesign doc's Pacing). The seal's overhead is fixed, so
// it lands on Small+1, or, when even one byte of padding and the field's own 9 overshoot
// that, on the fewest bytes past it, Small+10 at most. Plain as it is when it's past Small
// already.
func Pad(plain []byte, sealed int) []byte {
	short := Small + 1 - sealed
	if short <= 0 {
		return plain
	}
	field := len(`,"pad":""`)
	return fmt.Appendf(plain[:len(plain)-1:len(plain)-1], `,"pad":"%s"}`, strings.Repeat("0", max(short-field, 1)))
}

// NewName is a random object name, a body's.
func NewName() string {
	b := make([]byte, seal.NameSize)
	rand.Read(b)
	return base64.RawURLEncoding.EncodeToString(b)
}

// NewKey is a random body key.
func NewKey() []byte {
	b := make([]byte, 32)
	rand.Read(b)
	return b
}

// SigningKeyText is a signing key's public half as the invite link carries it.
func SigningKeyText(pub ed25519.PublicKey) string { return base64.RawURLEncoding.EncodeToString(pub) }
