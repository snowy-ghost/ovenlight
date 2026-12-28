package push

import (
	"encoding/json"
	"errors"
	"io/fs"
	"log"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"time"

	"github.com/snowy-ghost/ovenlight/connector/internal/jsonfile"
)

// Registration is one phone's push key for one app, the owner's or a guest's while
// they're a guest, with where it takes pushes, if anywhere, and the grant the relay
// checks on every push there. Copies are sealed for every registration, address or not.
type Registration struct {
	App    string   `json:"app"`
	Host   string   `json:"host"`   // the app's name the phone registered through, which its key is for
	Device string   `json:"device"` // the tailnet's stable ID for the device
	UserID string   `json:"userId"` // as the app sees the person in Ovenlight-User-Id
	Owner  bool     `json:"owner,omitempty"`
	To     *Address `json:"to,omitempty"`
	// Grant is the phone's push grant for the app, base64url, which the relay confirmed
	// it allows for To before the phone handed it out: set with To, and only with it.
	Grant string `json:"grant,omitempty"`
	Key   string `json:"key"` // the phone's public key for the app, base64
	// Alerts is the app's notifications, Wakes a push when the phone's copy changes, and
	// Sleep (the owner's only) the Offline Alert, which is about the computer, not the app.
	// Each needs an address. The Offline Alert keeps its first name, sleep, on the wire and
	// in the connector's identifiers (the phones call it sleepAlert).
	Alerts  bool      `json:"alerts,omitempty"`
	Wakes   bool      `json:"wakes,omitempty"`
	Sleep   bool      `json:"sleep,omitempty"`
	Updated time.Time `json:"updated"`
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
// it registers, and for an APNs token in either environment (see Refused).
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
	lost    bool // whether there was no file to read, or a damaged one
}

type registryFile struct {
	Devices []Registration `json:"devices"`
}

// OpenRegistry reads the registrations at path. A missing file is none, and so is a
// damaged one, which it logs and moves aside: each phone registers again when Ovenlight
// next opens on it, and stopping the connector instead would take every app down.
func OpenRegistry(path string) (*Registry, error) {
	r := &Registry{path: path, lost: true}
	data, err := jsonfile.ReadFile(path)
	if errors.Is(err, fs.ErrNotExist) {
		return r, nil
	}
	if err != nil {
		return nil, err
	}
	var f registryFile
	if err := json.Unmarshal(data, &f); err != nil {
		log.Printf("Pilot Light: %s is damaged, so it's kept as %s.damaged and each phone registers again: %v", path, filepath.Base(path), err)
		os.Rename(path, path+".damaged") // the next save writes a new one, kept aside or not
		return r, nil
	}
	// An address saved without a valid grant loses it, as Refused takes one: the
	// relay refuses a whole batch for one item with no grant, or one it can't read. The
	// phone hands its address on again once the relay confirms its grant.
	for i, reg := range f.Devices {
		if reg.To != nil && !ValidGrant(reg.Grant) {
			f.Devices[i].To, f.Devices[i].Grant = nil, ""
		}
	}
	r.regs, r.lost = f.Devices, false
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

// Refused forgets, in one save, the addresses the relay's answers to these pushes turn
// down, results[i] being sent[i]'s. One answered gone goes, as its push service no longer
// takes it. One answered not_allowed goes from only the registrations at that exact
// address with that grant, which the phone no longer allows or has no binding for: the
// grant stays the same when the phone's address changes, so a push still on its way to
// the old address mustn't take the new one. Only the exact address goes, the same
// transport, token and, for APNs, environment: anyone can register another phone's token
// in the other environment, whose pushes APNs turns down, and that phone's own
// registrations keep it. Each registration keeps its key and switches without its
// address, so the phone's copies still go, and it takes no push until it registers again
// with a grant the relay confirmed.
func (r *Registry) Refused(sent []Outgoing, results []Result) error {
	var gone []Address
	var denied []Outgoing
	for i, res := range results[:min(len(results), len(sent))] {
		switch res.Status {
		case StatusGone:
			gone = append(gone, sent[i].To)
		case StatusNotAllowed:
			denied = append(denied, sent[i])
		}
	}
	if len(gone) == 0 && len(denied) == 0 {
		return nil
	}
	_, err := r.edit(func(regs []Registration) ([]Registration, bool) {
		changed := false
		for i, reg := range regs {
			if reg.To != nil && (slices.ContainsFunc(gone, reg.To.is) ||
				reg.Grant != "" && slices.ContainsFunc(denied, func(o Outgoing) bool { return o.Grant == reg.Grant && reg.To.is(o.To) })) {
				regs[i].To, regs[i].Grant, changed = nil, "", true
			}
		}
		return regs, changed
	})
	return err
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

// For is the app's registrations that match.
func (r *Registry) For(app string, match func(Registration) bool) []Registration {
	r.mu.Lock()
	defer r.mu.Unlock()
	var out []Registration
	for _, reg := range r.regs {
		if reg.App == app && match(reg) {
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

// Owners is the owner's phones that take the Offline Alert, one registration for each
// address, whichever app it came from: the most recent. The Offline Alert is sealed for
// that registration's key.
func (r *Registry) Owners() []Registration {
	r.mu.Lock()
	defer r.mu.Unlock()
	var out []Registration
	for _, reg := range r.regs {
		if !reg.Owner || !reg.Sleep || reg.To == nil {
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

// Lost is whether the registry opened with no file to read, or a damaged one.
func (r *Registry) Lost() bool { return r.lost }

// Unsaved is whether the last save failed: what's kept isn't on disk yet.
func (r *Registry) Unsaved() bool {
	r.mu.Lock()
	defer r.mu.Unlock()
	return r.unsaved
}

// edit is every change to the registrations: change edits a copy and reports whether it
// changed it. They're saved if it did, or if the last save failed, and kept whether or not
// that works, so the connector goes on from them as it would with a healthy disk, and the
// next edit saves them. Whatever a restart before then loses comes back: the sweeps forget
// again, a push service answers gone again, and a phone registers again each time
// Ovenlight comes to the front, and sends its removal again until one is saved.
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
