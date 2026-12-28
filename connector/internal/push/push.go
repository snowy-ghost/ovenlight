// Package push is Pilot Light's notifications on the connector's side: each message is
// sealed for one device with package seal's HPKE. Devices give their public keys only to
// connectors, over the tailnet, so the relay that carries the sealed messages can neither
// read one nor seal one of its own.
package push

import (
	"bytes"
	"crypto/rand"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"slices"
	"strings"
	"unicode"
	"unicode/utf8"

	"github.com/snowy-ghost/ovenlight/connector/seal"
	"golang.org/x/text/unicode/norm"
)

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
	if _, err := seal.SealPush(raw, nil); err != nil {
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

// ValidGrant reports whether g is a push grant as base64url writes 16 bytes, with no
// padding. Decoding alone passes a grant with a line break in it, which the relay
// refuses, and with it the whole batch.
func ValidGrant(g string) bool {
	b, err := base64.RawURLEncoding.DecodeString(g)
	return err == nil && len(b) == 16 && base64.RawURLEncoding.EncodeToString(b) == g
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

// DownMessage is the Offline Alert, sealed ahead of time and sent by the relay when the
// connector stops checking in. It names at most MaxDownApps apps and counts the rest, so
// it always fits MaxSealed.
type DownMessage struct {
	V        int      `json:"v"`
	Kind     string   `json:"kind"` // "down"
	Computer string   `json:"computer"`
	Apps     []string `json:"apps"`
	More     int      `json:"more,omitempty"` // apps beyond those named
	// Key is the computer's alert key, which its all-clear carries too, so the phone
	// replaces the one with the other.
	Key string `json:"key,omitempty"`
	ID  string `json:"id"`
	At  int64  `json:"at"`
	// Until is the end of the owner's quiet hours the relay holds this alert to, in Unix
	// seconds, when the check-in that carried it said one.
	Until int64 `json:"until,omitempty"`
	// QuietFrom is when the quiet hours that end at Until begin, in Unix seconds, so a
	// phone can sound an alert that lands before them. It's 0 when Until isn't theirs.
	QuietFrom int64 `json:"quietFrom,omitempty"`
}

// UpMessage is the all-clear: the computer is back after its Offline Alert went, which
// this replaces on the phone, quietly.
type UpMessage struct {
	V        int    `json:"v"`
	Kind     string `json:"kind"` // "up"
	Computer string `json:"computer"`
	Key      string `json:"key"`
	ID       string `json:"id"`
	At       int64  `json:"at"`
}

// MaxDownApps is how many apps the Offline Alert names, as many as the phone shows.
const MaxDownApps = 3

// NewID is a message's ID, which lets the device drop one it has already shown.
func NewID() string {
	b := make([]byte, 16)
	rand.Read(b)
	return base64.RawURLEncoding.EncodeToString(b)
}

// Marshal is v as JSON, with <, > and & as themselves, a byte each, as it's sealed.
func Marshal(v any) ([]byte, error) {
	var b bytes.Buffer
	enc := json.NewEncoder(&b)
	enc.SetEscapeHTML(false)
	err := enc.Encode(v)
	return bytes.TrimSuffix(b.Bytes(), []byte("\n")), err
}

// Seal seals msg for the device whose key is key, as base64. An AppMessage whose sealed
// form would pass MaxSealed loses the end of its body until it fits, and a DownMessage
// the ends of its app names.
func Seal(key []byte, msg any) (string, error) {
	for {
		plain, err := Marshal(msg)
		if err != nil {
			return "", err
		}
		out, err := seal.SealPush(key, plain)
		if err != nil {
			return "", err
		}
		if len(out) <= MaxSealed {
			return out, nil
		}
		switch m := msg.(type) {
		case AppMessage:
			if m.Body == "" {
				return "", errTooLong
			}
			m.Body = Cut(m.Body, utf8.RuneCountInString(m.Body)*3/4)
			msg = m
		case DownMessage:
			if strings.Join(m.Apps, "") == "" {
				return "", errTooLong
			}
			m.Apps = slices.Clone(m.Apps)
			for i, name := range m.Apps {
				m.Apps[i] = Cut(name, utf8.RuneCountInString(name)*3/4)
			}
			msg = m
		default:
			return "", errTooLong
		}
	}
}

var errTooLong = errors.New("the message is too long to send")

// StripControl takes control characters out of s, which a terminal would act on, and the
// characters that change the direction of text (U+202A to U+202E, U+2066 to U+2069),
// which reorder a line on screen, but for newlines and tabs when multiline.
func StripControl(s string, multiline bool) string {
	return strings.Map(func(r rune) rune {
		if unicode.IsControl(r) && !(multiline && (r == '\n' || r == '\t')) || r >= '\u202a' && r <= '\u202e' || r >= '\u2066' && r <= '\u2069' {
			return -1
		}
		return r
	}, s)
}

// Clean is StripControl with s's spaces trimmed.
func Clean(s string, multiline bool) string { return strings.TrimSpace(StripControl(s, multiline)) }

// Cut shortens s to at most max characters, ending with an ellipsis when it cut. It cuts
// between the characters people see, not inside one: never before a mark, a variation
// selector, an emoji modifier or a zero-width joiner, nor after a joiner or a virama.
func Cut(s string, max int) string {
	if utf8.RuneCountInString(s) <= max {
		return s
	}
	if max < 1 {
		return ""
	}
	r := []rune(s)
	n := max - 1
	for n > 0 && (joinsPrevious(r[n]) || r[n-1] == '\u200d' || norm.NFD.PropertiesString(string(r[n-1])).CCC() == 9) {
		n--
	}
	return strings.TrimSpace(string(r[:n])) + "…"
}

// joinsPrevious reports whether r belongs with the character before it.
func joinsPrevious(r rune) bool {
	return unicode.In(r, unicode.Mn, unicode.Me, unicode.Mc, unicode.Variation_Selector) ||
		r >= 0x1f3fb && r <= 0x1f3ff || r == '\u200d' // emoji modifiers (skin tones), joiner
}

// ValidPath reports whether p can be where a tap opens an app: a path on the app's own
// origin, not one that leaves it (//host), with none of the backslashes the phones refuse.
func ValidPath(p string) bool {
	return p == "" || (strings.HasPrefix(p, "/") && !strings.HasPrefix(p, "//") && !strings.Contains(p, "\\") &&
		len(p) <= MaxPath && Clean(p, false) == p)
}
