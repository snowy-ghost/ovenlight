package main

import (
	"context"
	"errors"
	"fmt"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"time"

	"github.com/snowy-ghost/ovenlight/connector/internal/copies"
	"github.com/snowy-ghost/ovenlight/connector/internal/policy"
)

// Keep Warm: copies of an app that Ovenlight opens, read-only, while the app's computer
// can't be reached. The proxy notes which GET requests each member's devices made (see
// internal/copies), and Ovenlight fetches its member's copy over the tailnet while the
// computer is up:
//
//	GET /__ovenlight/copy           the caller's copy, made now or within copies.Fresh
//	GET /__ovenlight/copy/<sha256>  one body the caller's copy names
const (
	copyPath       = "/__ovenlight/copy"
	copyBodyPrefix = copyPath + "/"
	// copyHeader marks the connector's own requests for a copy, so an app can tell them
	// from a visit. Like every Ovenlight-* header, a client can't send it.
	copyHeader = "Ovenlight-Copy"
)

// Who an app keeps copies for, its App.KeepWarm.
const (
	keepWarmOwner    = "owner" // the owner's devices, which an unset KeepWarm also means
	keepWarmEveryone = "everyone"
	keepWarmOff      = "off"
)

func copiesDir(stateDir, slug string) string { return filepath.Join(stateDir, "copies", slug) }

// keepsCopiesFor reports whether the app keeps copies for a caller with this role.
func (a App) keepsCopiesFor(r Role) bool {
	switch a.KeepWarm {
	case keepWarmOff:
		return false
	case keepWarmEveryone:
		return r == RoleOwner || r == RoleGuest
	}
	return r == RoleOwner
}

// keepWarmLine says who keeps copies of the app, for publish and status.
func keepWarmLine(name, setting string) string {
	switch setting {
	case keepWarmOff:
		return fmt.Sprintf("Keep Warm is off for %s: no phone keeps a copy of it.", name)
	case keepWarmEveryone:
		return fmt.Sprintf("Keep Warm: your phone and your guests' phones keep a copy of %s for when this computer can't be reached. "+
			"A guest you remove keeps theirs, read-only, until Ovenlight on their phone learns of it, 30 days at most.", name)
	}
	return fmt.Sprintf("Keep Warm: your phone keeps a copy of %s for when this computer can't be reached.", name)
}

// keepWarmShareLine says, after an invite, whose phones keep a copy of the app, and how
// to let guests' keep one when only the owner's do. Nothing while Keep Warm is off.
func keepWarmShareLine(app App) string {
	switch app.KeepWarm {
	case keepWarmOff:
		return ""
	case keepWarmEveryone:
		return fmt.Sprintf("Keep Warm: their phone keeps a copy of %s, as they see it, for when this computer can't be reached.", app.Name)
	}
	return fmt.Sprintf("Keep Warm: only your phone keeps a copy of %s for when this computer can't be reached. To let your guests keep one too:\n  ovenlight publish --slug %s --keep-warm everyone",
		app.Name, app.Slug)
}

// guestCopiesGoLine says what becomes of guests' copies once the setting no longer
// covers them.
const guestCopiesGoLine = "Your guests' phones delete their copies when they next reach this computer, or after 30 days."

// removedGuestCopyLine says what becomes of a removed guest's copy.
func removedGuestCopyLine(name, app string) string {
	return fmt.Sprintf("%s's phone deletes its copy of %s when Ovenlight there learns of it, 30 days at most.", name, app)
}

// recordForCopy is the proxy's ModifyResponse: it notes a GET the caller's copy should
// keep, and one it leaves out only for its no-store.
func (n *appNode) recordForCopy(resp *http.Response) error {
	req := resp.Request
	c, _ := req.Context().Value(callerKey{}).(caller)
	// A write may change what anyone's copy holds, so the mailbox sends them again.
	if n.host != nil && n.App().KeepWarm != keepWarmOff && resp.StatusCode < 400 &&
		req.Method != http.MethodGet && req.Method != http.MethodHead && req.Method != http.MethodOptions {
		n.copies.Wrote()
		n.host.pilot.pokeMailboxSoon(n.App().Slug)
	}
	if !n.App().keepsCopiesFor(c.Role) {
		return nil
	}
	switch {
	case copies.Worth(req.Method, req.URL, req.Header, resp.StatusCode, resp.Header):
		n.copies.Record(req.Context(), c.userID(), req.URL.RequestURI(), req.Header.Get("Accept"))
		n.sawNoStore(req.URL.Path, false)
	case copies.LeftOut(req.Method, req.URL, req.Header, resp.StatusCode, resp.Header):
		n.sawNoStore(req.URL.Path, true)
	}
	return nil
}

// maxNoStore is how many paths answered with no-store a node remembers, for check.
const maxNoStore = 3

// sawNoStore notes whether the app last answered path with no-store, which copies leave
// out: the paths it did, most recent first. Whoever sent the request chose the path, so
// it's kept as the proxy's log prints one.
func (n *appNode) sawNoStore(path string, noStore bool) {
	n.mu.Lock()
	defer n.mu.Unlock()
	if !noStore && len(n.noStore) == 0 {
		return
	}
	path = logPath(path)
	n.noStore = slices.DeleteFunc(n.noStore, func(p string) bool { return p == path })
	if noStore {
		n.noStore = slices.Insert(n.noStore, 0, path)[:min(len(n.noStore)+1, maxNoStore)]
	}
}

// handleCopy answers GET /__ovenlight/copy with the caller's copy, and
// /__ovenlight/copy/<sha256> with one body it names.
func (n *appNode) handleCopy(w http.ResponseWriter, r *http.Request, c caller) {
	if r.Method != http.MethodGet && r.Method != http.MethodHead {
		writeError(w, http.StatusMethodNotAllowed, codeBadRequest, "GET only")
		return
	}
	// An older connector answers 404 not_found too: either way the phone has no copy.
	if !n.App().keepsCopiesFor(c.Role) {
		writeError(w, http.StatusNotFound, codeNotFound, "Keep Warm keeps no copies of this app for you")
		return
	}
	if hash, ok := strings.CutPrefix(r.URL.Path, copyBodyPrefix); ok {
		n.serveCopyBody(w, r, c, hash)
		return
	}
	man, err := n.copies.Build(r.Context(), c.userID(), n.DNSName(), n.whoami(c), n.replayAs(c))
	switch {
	case errors.Is(err, copies.ErrNoCopy):
		writeError(w, http.StatusNotFound, codeNotFound, fmt.Sprintf("%s keeps no copy for you: it refuses you its start page", n.App().Name))
	case errors.Is(err, copies.ErrUnavailable):
		writeError(w, http.StatusServiceUnavailable, codeUnavailable, fmt.Sprintf("%s isn't responding on its computer right now", n.App().Name))
	case err != nil:
		if r.Context().Err() == nil {
			n.logf("making a copy: %v", err)
		}
		writeError(w, http.StatusInternalServerError, codeInternal, "the connector couldn't make the copy")
	default:
		writeJSON(w, http.StatusOK, man)
	}
}

func (n *appNode) serveCopyBody(w http.ResponseWriter, r *http.Request, c caller, hash string) {
	path, ok := n.copies.Body(c.userID(), hash)
	var f *os.File
	var err error
	if ok {
		f, err = os.Open(path)
	}
	if !ok || err != nil {
		writeError(w, http.StatusNotFound, codeNotFound, "not in your copy")
		return
	}
	defer f.Close()
	w.Header().Set("Content-Type", "application/octet-stream")
	w.Header().Set("Cache-Control", "no-store")
	w.Header().Set("X-Content-Type-Options", "nosniff")
	http.ServeContent(w, r, "", time.Time{}, f)
}

// copyClient asks the app for a copy's paths on 127.0.0.1. It keeps a redirect as the
// answer and sends no cookies.
var copyClient = &http.Client{
	Transport: &http.Transport{
		DialContext:         (&net.Dialer{Timeout: 5 * time.Second}).DialContext,
		MaxIdleConnsPerHost: 4,
		IdleConnTimeout:     30 * time.Second,
	},
	CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
}

// replayAs asks the app for a path as the caller would: with their identity headers, the
// node's name as Host and the Accept they sent, marked with copyHeader.
func (n *appNode) replayAs(c caller) copies.Fetch {
	return func(ctx context.Context, path, accept string) (*http.Response, error) {
		req, err := http.NewRequestWithContext(ctx, http.MethodGet, n.upstream().String()+path, nil)
		if err != nil {
			return nil, err
		}
		name := n.DNSName()
		req.Host = name
		applyIdentity(req.Header, c)
		req.Header.Set(copyHeader, "1")
		req.Header.Set("X-Forwarded-Host", name)
		req.Header.Set("X-Forwarded-Proto", "https")
		if accept != "" {
			req.Header.Set("Accept", accept)
		}
		return copyClient.Do(req)
	}
}

// deleteUnpublishedCopies deletes, through their stores, the copies of every app the
// config no longer has, the connector running or not when it went. Only reload calls it,
// under opMu, so no node is opening a store it deletes. With no config file read, it
// deletes nothing.
func (d *daemon) deleteUnpublishedCopies() {
	d.mu.Lock()
	cfg, loaded := d.cfg, d.loaded
	d.mu.Unlock()
	if !loaded {
		return
	}
	dirs, _ := os.ReadDir(filepath.Join(d.stateDir, "copies"))
	for _, e := range dirs {
		if _, ok := cfg.Find(e.Name()); !ok {
			copies.Open(copiesDir(d.stateDir, e.Name())).Delete()
		}
	}
}

// sweepCopies deletes the copies the apps' settings and the guest list no longer allow:
// those of apps whose Keep Warm is off, of guests removed or no longer kept, and the
// starter copies of invites no longer open. Each store also ages the rest
// (copies.Store.Keep). With no config file read, it deletes nothing.
func (d *daemon) sweepCopies() {
	d.mu.Lock()
	loaded := d.loaded
	nodes := make([]*appNode, 0, len(d.nodes))
	for _, n := range d.nodes {
		nodes = append(nodes, n)
	}
	d.mu.Unlock()
	if !loaded {
		return
	}
	d.sh.mu.Lock()
	guests, invites := slices.Clone(d.sh.st.Guests), slices.Clone(d.sh.st.Invites)
	d.sh.mu.Unlock()
	for _, n := range nodes {
		app, owner := n.App(), n.ownerLogin()
		n.copies.Keep(func(userID string) bool {
			// A starter copy (mailbox.go) stays while its invite is open.
			if id, ok := strings.CutPrefix(userID, "invite:"); ok {
				return app.Shareable && app.KeepWarm != keepWarmOff && slices.ContainsFunc(invites, func(inv Invite) bool {
					return inv.ID == id && inv.App == app.Slug && inv.open()
				})
			}
			if strings.HasPrefix(userID, "guest:") {
				return app.keepsCopiesFor(RoleGuest) && slices.ContainsFunc(guests, func(g Guest) bool {
					return g.App == app.Slug && g.Active() && g.UserID() == userID
				})
			}
			// An owner not known yet (the node's status not read) can't be told apart.
			return app.keepsCopiesFor(RoleOwner) && (owner == "" || policy.EqualFoldASCII(userID, owner))
		})
	}
}
