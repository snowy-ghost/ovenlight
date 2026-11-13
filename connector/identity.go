package main

import (
	"encoding/base64"
	"mime"
	"net/http"
	"slices"
	"strings"
	"unicode/utf8"

	"github.com/snowy-ghost/ovenlight/connector/internal/policy"
)

// Identity is who is calling, as the tailnet's WhoIs reports it.
type Identity struct {
	Login      string   // for example alice@example.com; empty or meaningless when tagged
	Name       string   // display name
	Tagged     bool     // a tagged device has no user behind it
	Tags       []string // the device's tags
	DeviceID   string   // stable node ID
	DeviceName string
}

// Role is what the caller may do.
type Role string

const (
	RoleOwner Role = "owner"
	RoleGuest Role = "guest"
	// RoleUnclaimed is a guest device that holds no invite for this app (never claimed
	// one, or was removed). It may only claim an invite.
	RoleUnclaimed Role = "unclaimed"
	RoleDenied    Role = ""
)

// decideRole maps a caller to a role for one app. The owner is an untagged device of
// the configured owner login; a guest is a device tagged as a guest of this app, with
// an active claim on it. Anything unknown fails closed.
func decideRole(caller Identity, ownerLogin string, guest *Guest, app string) Role {
	if caller.Tagged {
		if !slices.Contains(caller.Tags, policy.GuestTag(app)) {
			return RoleDenied
		}
		if guest != nil && guest.Active() && guest.DeviceID == caller.DeviceID && caller.DeviceID != "" {
			return RoleGuest
		}
		return RoleUnclaimed
	}
	if ownerLogin == "" || caller.Login == "" {
		return RoleDenied
	}
	if policy.EqualFoldASCII(caller.Login, ownerLogin) {
		return RoleOwner
	}
	return RoleDenied
}

// reservedPrefixes and reservedNames are headers only the connector may set: identity
// and client address. Apps trust them, so any copy arriving from the network is removed
// before the request is proxied.
var (
	reservedPrefixes = []string{"tailscale-", "ovenlight-", "x-ovenlight-", "x-forwarded-"}
	reservedNames    = []string{"forwarded", "x-real-ip", "true-client-ip", "client-ip", "cf-connecting-ip", "x-client-ip",
		"x-cluster-client-ip", "fastly-client-ip"}
)

// isReservedHeader matches case-insensitively and treats any character other than an
// ASCII letter or digit as "-", because frameworks (CGI, WSGI, PHP) map "_" and "."
// to the same variable name as "-".
func isReservedHeader(name string) bool {
	n := headerKey(name)
	for _, prefix := range reservedPrefixes {
		if strings.HasPrefix(n, prefix) {
			return true
		}
	}
	return slices.Contains(reservedNames, n)
}

func headerKey(name string) string {
	return strings.Map(func(r rune) rune {
		switch {
		case 'a' <= r && r <= 'z', '0' <= r && r <= '9':
			return r
		case 'A' <= r && r <= 'Z':
			return r + 'a' - 'A'
		}
		return '-'
	}, name)
}

func stripReservedHeaders(h http.Header) {
	for name := range h {
		if isReservedHeader(name) {
			delete(h, name)
		}
	}
}

// stripOwnAnswerHeaders removes the connector's own names from an app's answer: a phone
// takes an Ovenlight-* header on it for the connector's, an Ovenlight-Error above all, and
// no app may send one (app-contract.md). A trailer goes too, announced or under
// http.TrailerPrefix.
func stripOwnAnswerHeaders(h http.Header) {
	for name := range h {
		if n := headerKey(strings.TrimPrefix(name, http.TrailerPrefix)); strings.HasPrefix(n, "ovenlight-") || strings.HasPrefix(n, "x-ovenlight-") {
			delete(h, name)
		}
	}
}

// applyIdentity replaces every reserved header with the caller's verified identity.
// Owners get Tailscale's own headers too; guests have no Tailscale user, so they get
// only the Ovenlight-* ones, with the name the owner gave them.
func applyIdentity(h http.Header, c caller) {
	stripReservedHeaders(h)
	switch c.Role {
	case RoleOwner:
		display := c.Name
		if display == "" {
			display = c.Login
		}
		h.Set("Tailscale-User-Login", headerValue(c.Login))
		h.Set("Tailscale-User-Name", headerValue(c.Name))
		h.Set("Ovenlight-User", headerValue(display))
		h.Set("Ovenlight-User-Id", headerValue(c.Login))
	case RoleGuest:
		if c.Guest == nil {
			return
		}
		h.Set("Ovenlight-User", headerValue(c.Guest.Name))
		h.Set("Ovenlight-User-Id", headerValue(c.Guest.UserID()))
	default:
		return
	}
	h.Set("Ovenlight-Role", string(c.Role))
}

// headerValue keeps plain ASCII as is and RFC 2047-encodes anything else, as
// `tailscale serve` does, so a display name like "Zoë" can't produce an invalid header.
// ASCII that holds "=?" is encoded too, as B-encoded words built here (mime's encoders
// leave ASCII as it is): apps decode encoded words, so a name typed as one would reach
// them as whatever it encodes, past every check on names.
func headerValue(s string) string {
	if strings.Contains(s, "=?") {
		return bEncoded(s)
	}
	for _, r := range s {
		if r < 0x20 || r > 0x7e {
			return mime.QEncoding.Encode("utf-8", s)
		}
	}
	return s
}

// bEncoded is s as B-encoded words of at most 75 characters each, split between
// characters, separated by spaces, which decoders drop between encoded words.
func bEncoded(s string) string {
	const maxBytes = 45 // 60 characters of base64, 72 with "=?utf-8?b?" and "?="
	var words []string
	for len(s) > 0 {
		n := min(len(s), maxBytes)
		for n < len(s) && n > 0 && !utf8.RuneStart(s[n]) {
			n--
		}
		words = append(words, "=?utf-8?b?"+base64.StdEncoding.EncodeToString([]byte(s[:n]))+"?=")
		s = s[n:]
	}
	return strings.Join(words, " ")
}
