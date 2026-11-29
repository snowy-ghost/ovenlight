package tsapi

import (
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io/fs"
	"net/url"
	"os"
	"strings"

	"github.com/snowy-ghost/ovenlight/connector/internal/jsonfile"
)

// TypeToken is the one credential type: an API access token (tskey-api-...).
const TypeToken = "token"

// Credentials are what the connector uses to call the API. They live in one file,
// readable only by the owner, and never appear in logs: String and GoString redact.
type Credentials struct {
	Type    string `json:"type"`
	Token   string `json:"token,omitempty"`
	Tailnet string `json:"tailnet,omitempty"` // default "-": the credential's own tailnet
	BaseURL string `json:"baseURL,omitempty"` // default DefaultBaseURL
}

// ErrNoCredentials means `ovenlight auth set` hasn't been run.
var ErrNoCredentials = errors.New("no Tailscale API credential is set: create an API access token at https://console.tailscale.com/admin/settings/keys, then run `ovenlight auth set` to store it")

// ErrOAuthClient refuses an OAuth client, whether `ovenlight auth set` is given its secret
// or an earlier connector stored one. Tailscale mints a client a key only with the
// client's own tags or tags they own, and sharing mints each key with one app's tag,
// which the policy gives to autogroup:admin alone.
var ErrOAuthClient = errors.New("Ovenlight takes only an API access token, so create one in the Tailscale admin console under Settings, Keys, and store it with `ovenlight auth set`")

func (c Credentials) String() string {
	return fmt.Sprintf("tsapi.Credentials{%s %s}", c.Type, c.Fingerprint())
}

func (c Credentials) GoString() string { return c.String() }

// Fingerprint identifies the secret without revealing it: the start of its SHA-256.
func (c Credentials) Fingerprint() string {
	if c.Token == "" {
		return "none"
	}
	sum := sha256.Sum256([]byte(c.Token))
	return "sha256:" + hex.EncodeToString(sum[:])[:16]
}

// KeyID is the ID of the API access token's own entry in the tailnet's key list, read off
// the token (tskey-api-<id>-<secret>), or "" when it isn't in that form.
func (c Credentials) KeyID() string {
	rest, ok := strings.CutPrefix(c.Token, "tskey-api-")
	id, _, cut := strings.Cut(rest, "-")
	if !ok || !cut {
		return ""
	}
	return id
}

// Validate checks the credential is complete. It doesn't call the API.
func (c Credentials) Validate() error {
	if c.Type != TypeToken {
		return fmt.Errorf("unknown credential type %q", c.Type)
	}
	if strings.TrimSpace(c.Token) == "" {
		return errors.New("the API access token is empty")
	}
	if c.BaseURL != "" {
		u, err := url.Parse(c.BaseURL)
		if err != nil || u.Host == "" || (u.Scheme != "https" && u.Scheme != "http") {
			return fmt.Errorf("API URL %q isn't an http(s) URL", c.BaseURL)
		}
	}
	return nil
}

// LoadCredentials reads the credential file, the one way every reader gets the credential.
// It refuses one other users could read, an OAuth client an earlier connector stored, and
// an http API URL without OVENLIGHT_DEV=1, the gate `auth set --api-url` has.
func LoadCredentials(path string) (Credentials, error) {
	_, err := os.Stat(path)
	if errors.Is(err, fs.ErrNotExist) {
		return Credentials{}, ErrNoCredentials
	}
	if err != nil && !errors.Is(err, fs.ErrPermission) { // which a list hidden from the owner causes, as CheckPrivate says
		return Credentials{}, err
	}
	var list *jsonfile.AccessListError
	if err := jsonfile.CheckPrivate(path); errors.Is(err, fs.ErrPermission) || errors.As(err, &list) && list.Hidden {
		return Credentials{}, err // nothing says another account read it
	} else if err != nil {
		return Credentials{}, fmt.Errorf("%w. Replace the credential and store the new one with `ovenlight auth set`, which saves it readable only by you", err)
	}
	data, err := jsonfile.ReadFile(path)
	if err != nil {
		return Credentials{}, err
	}
	var c Credentials
	if err := json.Unmarshal(data, &c); err != nil {
		return Credentials{}, fmt.Errorf("%s: %w", path, err)
	}
	if c.Type == "oauth" { // earlier connectors' type for a client; its ID and secret are never read in
		return Credentials{}, fmt.Errorf("%s holds an OAuth client from an earlier connector. %w", path, ErrOAuthClient)
	}
	if err := c.Validate(); err != nil {
		return Credentials{}, fmt.Errorf("%s: %w", path, err)
	}
	if u, _ := url.Parse(c.BaseURL); u.Scheme == "http" && os.Getenv("OVENLIGHT_DEV") != "1" { // Validate parsed it
		return Credentials{}, fmt.Errorf("%s: the API URL %q is plain http, which only development takes (OVENLIGHT_DEV=1): run `ovenlight auth set` to store a credential for Tailscale's API", path, c.BaseURL)
	}
	return c, nil
}

// SaveCredentials writes the credential file atomically, readable only by the owner, in
// a directory only the owner can enter.
func SaveCredentials(path string, c Credentials) error {
	if err := c.Validate(); err != nil {
		return err
	}
	return jsonfile.Save(path, c)
}
