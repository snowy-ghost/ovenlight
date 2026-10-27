package push

import (
	"encoding/json"
	"errors"
	"fmt"
	"io/fs"
	"slices"
	"strings"
	"sync"
	"time"

	"github.com/snowy-ghost/ovenlight/connector/internal/jsonfile"
)

// Registration is one phone's push key for one app, the owner's or a guest's while
// they're a guest, with where it takes pushes, if anywhere. Copies are sealed for every
// registration, address or not.
type Registration struct {
	App    string   `json:"app"`
	Device string   `json:"device"` // the tailnet's stable ID for the device
	UserID string   `json:"userId"` // as the app sees the person in Ovenlight-User-Id
	Owner  bool     `json:"owner,omitempty"`
	To     *Address `json:"to,omitempty"`
	Key    string   `json:"key"` // the phone's public key for the app, base64
	// Alerts is the app's notifications, Wakes a push when the phone's copy changes, and
	// Sleep (the owner's only) the sleep alert, which is about the computer, not the app.
	// Each needs an address.
	Alerts  bool      `json:"alerts,omitempty"`
	Wakes   bool      `json:"wakes,omitempty"`
	Sleep   bool      `json:"sleep,omitempty"`
	Updated time.Time `json:"updated"`
	held    bool      // kept from every push until it's forgotten (see Registry.Hold), and never saved
}

// Address is where a phone takes pushes: exactly one transport.
type Address struct {
	APNs *APNs `json:"apns,omitempty"`
	FCM  *FCM  `json:"fcm,omitempty"`
}

// APNs is an iPhone's device token, lowercase hex.
type APNs struct {
	Token   string `json:"token"`
	Sandbox bool   `json:"sandbox"`
}

// FCM is an Android phone's address with Firebase Cloud Messaging: its installation ID,
// or on a phone whose Play services predate FID registration, its registration token.
// Exactly one, kept as given: unlike an APNs token, its case matters.
type FCM struct {
	FID   string `json:"fid,omitempty"`
	Token string `json:"token,omitempty"`
}

// ErrAddress is an address that names no transport Ovenlight knows, or a malformed one.
var ErrAddress = errors.New(`"to" must be {"apns": {"token": "<APNs device token, lowercase hex>", "sandbox": false}}, {"fcm": {"fid": "<Firebase installation ID>"}} or {"fcm": {"token": "<FCM registration token>"}}`)

// Check reports whether a is an address pushes can go to.
func (a *Address) Check() error {
	switch {
	case a == nil || (a.APNs == nil) == (a.FCM == nil):
		return ErrAddress
	case a.APNs != nil && !ValidToken(a.APNs.Token):
		return ErrAddress
	case a.FCM != nil && (a.FCM.FID == "") == (a.FCM.Token == ""),
		a.FCM != nil && a.FCM.FID != "" && !validFID(a.FCM.FID),
		a.FCM != nil && a.FCM.Token != "" && !validFCMToken(a.FCM.Token):
		return ErrAddress
	}
	return nil
}

// validFID reports whether f looks like a Firebase installation ID: 22 letters, digits,
// _ and -.
func validFID(f string) bool {
	return len(f) == 22 && strings.Trim(f, "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789_-") == ""
}

// validFCMToken reports whether t looks like an FCM registration token: 32 to 4,096
// letters, digits and _:.-
func validFCMToken(t string) bool {
	if len(t) < 32 || len(t) > 4096 {
		return false
	}
	for _, c := range t {
		if !('a' <= c && c <= 'z' || 'A' <= c && c <= 'Z' || '0' <= c && c <= '9' || strings.ContainsRune("_:.-", c)) {
			return false
		}
	}
	return true
}

// ID is the address as one string, its transport first: the same for one phone however
// it registers, and for an APNs token in either environment (see DropAddresses).
func (a *Address) ID() string {
	switch {
	case a == nil:
		return ""
	case a.APNs != nil:
		return "apns:" + a.APNs.Token
	case a.FCM != nil && a.FCM.FID != "":
		return "fcm:" + a.FCM.FID
	case a.FCM != nil:
		return "fcm:" + a.FCM.Token
	}
	return ""
}

// Registry is the connector's registrations, saved in one file after every change (see
// edit).
type Registry struct {
	mu      sync.Mutex
	path    string
	regs    []Registration
	unsaved bool // whether the last save failed
}

type registryFile struct {
	Devices []Registration `json:"devices"`
}

// OpenRegistry reads the registrations at path. A missing file is none, and a damaged
// one is an error, so it never forgets every device without saying so.
func OpenRegistry(path string) (*Registry, error) {
	r := &Registry{path: path}
	data, err := jsonfile.ReadFile(path)
	if errors.Is(err, fs.ErrNotExist) {
		return r, nil
	}
	if err != nil {
		return nil, err
	}
	var f registryFile
	if err := json.Unmarshal(data, &f); err != nil {
		return nil, fmt.Errorf("%s is damaged (%v); move it aside, then restart, and Ovenlight registers each phone again", path, err)
	}
	r.regs = f.Devices
	return r, nil
}

// Set records reg, in place of the device's earlier registration for the app and of the
// same person's with the same key: one phone can reach a connector as two tailnet devices
// (Ovenlight's own node, and the Tailscale app's), and would otherwise get everything
// twice. Two phones have two keys, with or without an address.
func (r *Registry) Set(reg Registration) error {
	_, err := r.edit(func(regs []Registration) ([]Registration, bool) {
		regs = slices.DeleteFunc(regs, func(old Registration) bool {
			return old.App == reg.App && (old.Device == reg.Device || old.Key == reg.Key && old.UserID == reg.UserID)
		})
		return append(regs, reg), true
	})
	return err
}

// Remove forgets a phone's registration for an app it removed: the device's, and the
// same person's with the same key (from another tailnet device). It reports whether there
// was one.
func (r *Registry) Remove(app, device, key, userID string) (bool, error) {
	return r.keep(func(reg Registration) bool {
		return reg.App != app || reg.Device != device && (reg.Key != key || reg.UserID != userID)
	})
}

// DropAddresses forgets every registration at one of these addresses, which their push
// service no longer takes. Only those at the exact address go, the same transport, token
// and, for APNs, environment: anyone can register another phone's token in the other
// environment, whose pushes APNs turns down, and that phone's own registrations stay.
func (r *Registry) DropAddresses(gone []Address) error {
	return r.Keep(func(reg Registration) bool { return reg.To == nil || !slices.ContainsFunc(gone, reg.To.is) })
}

// is whether the address is exactly b.
func (a *Address) is(b Address) bool {
	switch {
	case a.APNs != nil && b.APNs != nil:
		return *a.APNs == *b.APNs
	case a.FCM != nil && b.FCM != nil:
		return *a.FCM == *b.FCM
	}
	return false
}

// Keep forgets the registrations keep turns down.
func (r *Registry) Keep(keep func(Registration) bool) error {
	_, err := r.keep(keep)
	return err
}

// keep is Keep, and reports whether it forgot any.
func (r *Registry) keep(keep func(Registration) bool) (bool, error) {
	return r.edit(func(regs []Registration) ([]Registration, bool) {
		n := len(regs)
		regs = slices.DeleteFunc(regs, func(reg Registration) bool { return !keep(reg) })
		return regs, len(regs) < n
	})
}

// Hold keeps the registrations keep turns down from For and Owners, and so from every
// push, without forgetting them, in memory or on disk, until Forget does: sweepPush holds
// those it finds gone until the mailbox's ledger has saved their revocations. It returns
// every registration it holds, and those it didn't hold before. One that replaces a held
// registration (see Set) isn't held.
func (r *Registry) Hold(keep func(Registration) bool) (held, fresh []Registration) {
	r.mu.Lock()
	defer r.mu.Unlock()
	for i, reg := range r.regs {
		if !reg.held && !keep(reg) {
			reg.held = true
			r.regs[i] = reg
			fresh = append(fresh, reg)
		}
		if reg.held {
			held = append(held, reg)
		}
	}
	return held, fresh
}

// Forget forgets the registrations Hold holds.
func (r *Registry) Forget() error {
	return r.Keep(func(reg Registration) bool { return !reg.held })
}

// Rename gives each registration the user ID userID returns for it.
func (r *Registry) Rename(userID func(Registration) string) error {
	_, err := r.edit(func(regs []Registration) ([]Registration, bool) {
		changed := false
		for i := range regs {
			if id := userID(regs[i]); id != regs[i].UserID {
				regs[i].UserID, changed = id, true
			}
		}
		return regs, changed
	})
	return err
}

// For is the app's registrations that match, but for those held (see Hold).
func (r *Registry) For(app string, match func(Registration) bool) []Registration {
	r.mu.Lock()
	defer r.mu.Unlock()
	var out []Registration
	for _, reg := range r.regs {
		if reg.App == app && !reg.held && match(reg) {
			out = append(out, reg)
		}
	}
	return out
}

// All is every registration.
func (r *Registry) All() []Registration {
	r.mu.Lock()
	defer r.mu.Unlock()
	return slices.Clone(r.regs)
}

// Owners is the owner's phones that take the sleep alert, one registration for each
// address, whichever app it came from: the most recent, but for those held (see Hold).
// The sleep alert is sealed for that registration's key.
func (r *Registry) Owners() []Registration {
	r.mu.Lock()
	defer r.mu.Unlock()
	var out []Registration
	for _, reg := range r.regs {
		if !reg.Owner || !reg.Sleep || reg.To == nil || reg.held {
			continue
		}
		i := slices.IndexFunc(out, func(o Registration) bool { return o.To.ID() == reg.To.ID() })
		switch {
		case i < 0:
			out = append(out, reg)
		case reg.Updated.After(out[i].Updated):
			out[i] = reg
		}
	}
	return out
}

// edit is every change to the registrations: change edits a copy and reports whether it
// changed it. They're saved if it did, or if the last save failed, and kept whether or not
// that works, so the connector goes on from them as it would with a healthy disk, and the
// next edit saves them. Whatever a restart before then loses comes back: the sweeps rename
// and forget again, a push service answers gone again, and a phone registers again each
// time Ovenlight comes to the front, and sends its removal again until one is saved.
func (r *Registry) edit(change func([]Registration) ([]Registration, bool)) (bool, error) {
	r.mu.Lock()
	defer r.mu.Unlock()
	regs, changed := change(slices.Clone(r.regs))
	if !changed && !r.unsaved {
		return false, nil
	}
	if regs == nil {
		regs = []Registration{}
	}
	err := jsonfile.Save(r.path, registryFile{Devices: regs})
	r.regs, r.unsaved = regs, err != nil
	return changed, err
}
