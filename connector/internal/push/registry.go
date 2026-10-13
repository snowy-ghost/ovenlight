package push

import (
	"encoding/json"
	"errors"
	"fmt"
	"io/fs"
	"slices"
	"sync"
	"time"

	"github.com/snowy-ghost/ovenlight/connector/internal/jsonfile"
)

// Registration is one device that takes one app's notifications: the owner's, or a
// guest's while they're a guest.
type Registration struct {
	App     string `json:"app"`
	Device  string `json:"device"` // the tailnet's stable ID for the device
	UserID  string `json:"userId"` // as the app sees the person in Ovenlight-User-Id
	Owner   bool   `json:"owner,omitempty"`
	Token   string `json:"token"` // APNs device token, hex
	Sandbox bool   `json:"sandbox,omitempty"`
	Key     string `json:"key"` // the device's public key, base64
	// Off is a device that turned the app's notifications off. It still takes the sleep
	// alert, which is about the computer, not the app.
	Off     bool      `json:"off,omitempty"`
	Updated time.Time `json:"updated"`
}

// Registry is the connector's registrations, saved in one file after every change.
type Registry struct {
	mu   sync.Mutex
	path string
	regs []Registration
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
		return nil, fmt.Errorf("%s is damaged (%v); move it aside, then restart, and Ovenlight registers each iPhone again", path, err)
	}
	r.regs = f.Devices
	return r, nil
}

// Set records reg, in place of the device's earlier registration for the app and of the
// same person's with the same token: one iPhone can reach a connector as two tailnet
// devices (Ovenlight's own node, and the Tailscale app's), and would otherwise get
// everything twice.
func (r *Registry) Set(reg Registration) error {
	r.mu.Lock()
	defer r.mu.Unlock()
	regs := slices.DeleteFunc(slices.Clone(r.regs), func(old Registration) bool {
		return old.App == reg.App && (old.Device == reg.Device || old.Token == reg.Token && old.UserID == reg.UserID)
	})
	return r.save(append(regs, reg))
}

// Delete forgets the device's registration for the app.
func (r *Registry) Delete(app, device string) error {
	return r.Keep(func(reg Registration) bool { return reg.App != app || reg.Device != device })
}

// Remove forgets an iPhone's registration for an app it removed: the device's, and the
// same person's with the same token (from another tailnet device), when token is set.
func (r *Registry) Remove(app, device, token, userID string) error {
	return r.Keep(func(reg Registration) bool {
		return reg.App != app || reg.Device != device && (token == "" || reg.Token != token || reg.UserID != userID)
	})
}

// DropTokens forgets every registration with one of these tokens, which APNs no longer
// takes.
func (r *Registry) DropTokens(tokens []string) error {
	return r.Keep(func(reg Registration) bool { return !slices.Contains(tokens, reg.Token) })
}

// Keep forgets the registrations keep turns down.
func (r *Registry) Keep(keep func(Registration) bool) error {
	r.mu.Lock()
	defer r.mu.Unlock()
	regs := slices.DeleteFunc(slices.Clone(r.regs), func(reg Registration) bool { return !keep(reg) })
	if len(regs) == len(r.regs) {
		return nil
	}
	return r.save(regs)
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

// Owners is the owner's iPhones, one registration each, whichever app it came from: one
// of an app whose notifications are on before one that's off, then the most recent. The
// sleep alert is sealed for that registration's key.
func (r *Registry) Owners() []Registration {
	r.mu.Lock()
	defer r.mu.Unlock()
	var out []Registration
	for _, reg := range r.regs {
		if !reg.Owner {
			continue
		}
		i := slices.IndexFunc(out, func(o Registration) bool { return o.Token == reg.Token })
		switch {
		case i < 0:
			out = append(out, reg)
		case out[i].Off && !reg.Off, out[i].Off == reg.Off && reg.Updated.After(out[i].Updated):
			out[i] = reg
		}
	}
	return out
}

// save writes regs and, once that works, keeps them. Call with mu held.
func (r *Registry) save(regs []Registration) error {
	if regs == nil {
		regs = []Registration{}
	}
	if err := jsonfile.Save(r.path, registryFile{Devices: regs}); err != nil {
		return err
	}
	r.regs = regs
	return nil
}
