// Package push is Pilot Light's notifications on the connector's side: each message is
// sealed for one device, with HPKE (RFC 9180) base mode, DHKEM(X25519, HKDF-SHA256),
// HKDF-SHA256 and ChaCha20-Poly1305, which CryptoKit opens as
// HPKE.Ciphersuite.Curve25519_SHA256_ChachaPoly. Devices give their public keys only to
// connectors, over the tailnet, so the relay that carries the sealed messages can neither
// read one nor seal one of its own.
package push

import (
	"crypto/ecdh"
	"crypto/hpke"
	"crypto/rand"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"strings"
	"unicode"
	"unicode/utf8"
)

// info binds a sealed message to this use, so no other HPKE message opens as one.
const info = "ovenlight push v1"

// Limits on what an app may send, in characters. A message's sealed form must also fit
// MaxSealed, so a long body in a script with wide characters is cut further (see Seal).
const (
	MaxTitle   = 120
	MaxBody    = 1000
	MaxAppName = 100
	MaxPath    = 512 // in bytes, since a URL path percent-encodes anything else
	// MaxSealed is the relay's cap on a sealed message in base64, which keeps the APNs
	// payload around it under Apple's 4 KB.
	MaxSealed = 3000
)

var kem = hpke.DHKEM(ecdh.X25519())

// ErrKey is a device key that isn't a 32-byte X25519 public key in standard base64.
var ErrKey = errors.New("the key must be a 32-byte X25519 public key in base64")

// ParseKey reads a device's public key as the phone sends it: CryptoKit's
// rawRepresentation in standard base64. A key nothing can be sealed for, such as one of
// X25519's low-order points, is refused here rather than failing every later seal.
func ParseKey(b64 string) ([]byte, error) {
	raw, err := base64.StdEncoding.DecodeString(b64)
	if err != nil || len(raw) != 32 {
		return nil, ErrKey
	}
	pk, err := kem.NewPublicKey(raw)
	if err != nil {
		return nil, ErrKey
	}
	if _, err := hpke.Seal(pk, hpke.HKDFSHA256(), hpke.ChaCha20Poly1305(), []byte(info), nil); err != nil {
		return nil, ErrKey
	}
	return raw, nil
}

// ValidToken reports whether t looks like an APNs device token: lowercase hex, an even
// number of digits, 32 to 100 bytes.
func ValidToken(t string) bool {
	if len(t) < 64 || len(t) > 200 || len(t)%2 != 0 || strings.ToLower(t) != t {
		return false
	}
	_, err := hex.DecodeString(t)
	return err == nil
}

// AppMessage is what an app sends, as the device sees it once opened.
type AppMessage struct {
	V     int    `json:"v"`
	Kind  string `json:"kind"` // "app"
	Host  string `json:"host"` // the app's tailnet name, which says which app it's from
	App   string `json:"app"`  // the app's name
	Title string `json:"title"`
	Body  string `json:"body,omitempty"`
	Path  string `json:"path,omitempty"` // where a tap opens the app, on its own origin
	ID    string `json:"id"`
	At    int64  `json:"at"` // when it was sealed, in Unix seconds
}

// DownMessage is the sleep alert, sealed ahead of time and sent by the relay when the
// connector stops checking in. It names at most MaxDownApps apps and counts the rest, so
// it always fits MaxSealed.
type DownMessage struct {
	V        int      `json:"v"`
	Kind     string   `json:"kind"` // "down"
	Computer string   `json:"computer"`
	Apps     []string `json:"apps"`
	More     int      `json:"more,omitempty"` // apps beyond those named
	ID       string   `json:"id"`
	At       int64    `json:"at"`
}

// MaxDownApps is how many apps the sleep alert names, as many as the iPhone shows.
const MaxDownApps = 3

// NewID is a message's ID, which lets the device drop one it has already shown.
func NewID() string {
	b := make([]byte, 16)
	rand.Read(b)
	return base64.RawURLEncoding.EncodeToString(b)
}

// Seal seals msg for the device whose key is key, as base64. An AppMessage whose sealed
// form would pass MaxSealed loses the end of its body until it fits.
func Seal(key []byte, msg any) (string, error) {
	pk, err := kem.NewPublicKey(key)
	if err != nil {
		return "", ErrKey
	}
	for {
		plain, err := json.Marshal(msg)
		if err != nil {
			return "", err
		}
		sealed, err := hpke.Seal(pk, hpke.HKDFSHA256(), hpke.ChaCha20Poly1305(), []byte(info), plain)
		if err != nil {
			return "", err
		}
		out := base64.StdEncoding.EncodeToString(sealed)
		if len(out) <= MaxSealed {
			return out, nil
		}
		m, ok := msg.(AppMessage)
		if !ok || m.Body == "" {
			return "", errors.New("the message is too long to send")
		}
		m.Body = Cut(m.Body, utf8.RuneCountInString(m.Body)*3/4)
		msg = m
	}
}

// OpenSealed opens a sealed message with the device's private key, as the phone does.
// The connector never holds a device's private key: this is for tests and tools.
func OpenSealed(priv hpke.PrivateKey, sealed string) ([]byte, error) {
	raw, err := base64.StdEncoding.DecodeString(sealed)
	if err != nil {
		return nil, err
	}
	return hpke.Open(priv, hpke.HKDFSHA256(), hpke.ChaCha20Poly1305(), []byte(info), raw)
}

// NewDeviceKey makes a device key pair, as the phone does. For tests and tools.
func NewDeviceKey() (hpke.PrivateKey, error) { return kem.GenerateKey() }

// Clean takes control characters out of s (newlines and tabs stay when multiline) and
// trims its spaces.
func Clean(s string, multiline bool) string {
	return strings.TrimSpace(strings.Map(func(r rune) rune {
		if unicode.IsControl(r) && !(multiline && (r == '\n' || r == '\t')) {
			return -1
		}
		return r
	}, s))
}

// Cut shortens s to at most max characters, ending with an ellipsis when it cut.
func Cut(s string, max int) string {
	if utf8.RuneCountInString(s) <= max {
		return s
	}
	if max < 1 {
		return ""
	}
	r := []rune(s)
	return strings.TrimSpace(string(r[:max-1])) + "…"
}

// ValidPath reports whether p can be where a tap opens an app: a path on the app's own
// origin, not one that leaves it (//host).
func ValidPath(p string) bool {
	return p == "" || (strings.HasPrefix(p, "/") && !strings.HasPrefix(p, "//") && !strings.HasPrefix(p, "/\\") &&
		len(p) <= MaxPath && Clean(p, false) == p)
}
