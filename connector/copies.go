package main

import (
	"cmp"
	"context"
	"errors"
	"fmt"
	"net"
	"net/http"
	"net/url"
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
	// shareHeader marks a phone's share, and web views carry a GET's across a redirect, which
	// the manifest's action can't see. Like every Ovenlight-* header it stops here, and a page
	// that sets it on its own fetch only keeps that request out of its own person's copy.
	shareHeader = "Ovenlight-Share"
)

// Who an app keeps copies for, its App.KeepWarm.
const (
	keepWarmOwner    = "owner" // the owner's devices, which an unset KeepWarm also means
	keepWarmEveryone = "everyone"
	keepWarmOff      = "off"
)

// Keep Warm's limit, App.KeepWarmDays: how many days phones keep a copy of an app without
// a new one. The most is the phones' own cap, which is also the default.
const (
	keepWarmMinDays = 2
	keepWarmMaxDays = int(copyMaxAge / (24 * time.Hour))
)

// keepWarmDays is the app's Keep Warm limit in days.
func (a App) keepWarmDays() int { return cmp.Or(a.KeepWarmDays, keepWarmMaxDays) }

// keepFor is how long phones keep a copy of the app without a new one.
func (a App) keepFor() time.Duration { return time.Duration(a.keepWarmDays()) * 24 * time.Hour }

// maxAge is keepFor in seconds, as each copy's manifest carries it.
func (a App) maxAge() int64 { return int64(a.keepFor() / time.Second) }

func copiesDir(stateDir, slug string) string { return filepath.Join(stateDir, "copies", slug) }

// openCopies is the app's copies store in stateDir, which root is opened on.
func openCopies(root *os.Root, stateDir, slug string) *copies.Store {
	return copies.Open(root, stateDir, filepath.Join("copies", slug))
}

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

// tookCopiesFrom reports whether a setting on record keeps no copies for a caller with this
// role, so the ones they have go. With the Keep Warm file lost or damaged none does.
func (a App) tookCopiesFrom(r Role) bool {
	return a.KeepWarm != "" && !a.keepWarmUnread && !a.keepsCopiesFor(r)
}

// keepWarmLine says who keeps copies of the app, for publish and status.
func keepWarmLine(name, setting string) string {
	switch setting {
	case keepWarmOff:
		return fmt.Sprintf("Keep Warm is off for %s: phones keep no new copy of it, and each deletes the one it has when it next reaches this computer, or after 30 days.", name)
	case keepWarmEveryone:
		return fmt.Sprintf("Keep Warm: your phone and your guests' phones keep a copy of %s for when this computer can't be reached. "+
			"A guest you remove keeps theirs, read-only, until Ovenlight on their phone learns of it, 30 days at most.", name)
	}
	return fmt.Sprintf("Keep Warm: your phone keeps a copy of %s for when this computer can't be reached.", name)
}

// keepWarmOnLine tells a first publish on the default setting that the owner's phone keeps
// a copy, and that off, the command that publishes the app again with Keep Warm off,
// keeps none.
func keepWarmOnLine(name, off string) string {
	return keepWarmLine(name, keepWarmOwner) + " To keep none, run: " + off
}

// keepWarmDaysLine says how long phones keep a copy of the app, for publish, status and
// doctor.
func keepWarmDaysLine(name string, days int) string {
	return fmt.Sprintf("Keep Warm: phones delete their copy of %s after %d days without a new one.", name, days)
}

// keepWarmShareLine says, after an invite with that shareResult.Starter, whose phones keep
// a copy of the app, and how to let guests' keep one when only the owner's do. Nothing
// while Keep Warm is off.
func keepWarmShareLine(app App, starter string) string {
	switch app.KeepWarm {
	case keepWarmOff:
		return ""
	case keepWarmEveryone:
		return fmt.Sprintf("Keep Warm: their phone keeps a copy of %s, as they see it, for when this computer can't be reached.", app.Name)
	}
	owner := "Keep Warm: only your phone keeps a copy of %s for when this computer can't be reached."
	switch starter {
	case starterReady:
		owner = "Keep Warm: until they join, their phone can open a starter copy while this computer is asleep. After that, only your phone keeps a copy of %s for when this computer can't be reached."
	case starterUnopened:
		owner = "Keep Warm: open %s on your phone once first, so the invite can carry a copy. After they join, only your phone keeps one for when this computer can't be reached."
	}
	return fmt.Sprintf(owner+" To let your guests keep one too:\n  ovenlight publish --slug %s --keep-warm everyone", app.Name, app.Slug)
}

// guestCopiesGoLine says what becomes of guests' copies once only the owner's phones keep
// one. The line for off says it for every phone.
const guestCopiesGoLine = "Your guests' phones delete their copies when they next reach this computer, or after 30 days."

// removedGuestCopyLine says what becomes of a removed guest's copy.
func removedGuestCopyLine(name, app string) string {
	return fmt.Sprintf("%s's phone deletes its copy of %s when Ovenlight there learns of it, 30 days at most.", name, app)
}

// recordForCopy, for the proxy's answer, notes that the caller opened the app when one of
// its pages sent the request, whatever the answer, then a GET the caller's copy should keep.
// A start page marked no-store is recorded too, as one the caller opened: no phone shows a
// copy without it, so the build ends their copy (see copies.Store.Build) rather than ask the
// app for every other path. A share isn't (see isGETShare and shareHeader).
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
	// A first opening lately counts as a write: the mailbox stops waiting after it found no
	// copy for them, as for a phone moved to a fresh person, or a guest back after a month.
	if fromAppPage(req) && n.copies.Opened(req.Context(), c.userID()) && n.host != nil {
		n.host.pilot.pokeMailboxSoon(n.App().Slug)
	}
	path := req.URL.RequestURI()
	if copies.Keepable(req.Method, req.URL, req.Header, resp.StatusCode, resp.Header) &&
		(path == "/" || copies.Withheld(resp.Header) == "") && !c.share && !n.isGETShare(req.URL) {
		n.copies.Record(req.Context(), c.userID(), path, req.Header.Get("Accept"))
	}
	return nil
}

// isGETShare is a request to the app's GET share target with a query, which holds what the
// person shared. It goes on no disk and is never asked for again, and a copy never holds it.
// The phone coming back to that address comes without the header. It asks what the connector
// last read, so a page load never waits on a reread of the app.
func (n *appNode) isGETShare(u *url.URL) bool {
	target := n.lastManifest().ShareTarget
	if target == nil || target.Method != http.MethodGet || u.RawQuery == "" {
		return false
	}
	action, _, _ := strings.Cut(target.Action, "?")
	return u.EscapedPath() == action
}

// handleCopy answers GET /__ovenlight/copy with the caller's copy, and
// /__ovenlight/copy/<sha256> with one body it names.
func (n *appNode) handleCopy(w http.ResponseWriter, r *http.Request, c caller) {
	if r.Method != http.MethodGet && r.Method != http.MethodHead {
		writeError(w, http.StatusMethodNotAllowed, codeBadRequest, "GET only")
		return
	}
	// The phone may hold a copy from a folder since lost, which a 404 would delete.
	lost := func() bool { return n.copies.Lost(c.userID(), n.copies.Now().Add(-copyMaxAge)) }
	// An older connector answers 404 not_found too: either way the phone has no copy.
	if app := n.App(); !app.keepsCopiesFor(c.Role) {
		if !app.tookCopiesFrom(c.Role) && (n.copies.Saved(c.userID()) != nil || lost()) {
			writeError(w, http.StatusServiceUnavailable, codeUnavailable, "Keep Warm makes no new copies of this app for you right now")
			return
		}
		writeError(w, http.StatusNotFound, codeNotFound, "Keep Warm keeps no copies of this app for you")
		return
	}
	if hash, ok := strings.CutPrefix(r.URL.Path, copyBodyPrefix); ok {
		n.serveCopyBody(w, r, c, hash)
		return
	}
	man, err := n.copies.Build(r.Context(), c.userID(), c.host, n.whoami(c), n.replayAs(c))
	if err == nil && !copies.LandsInCopy(man.Entries, c.host) {
		err = copies.ErrNoCopy
	}
	switch {
	case errors.Is(err, copies.ErrNoCopy) && !n.App().tookCopiesFrom(c.Role) && lost(): // the setting may have changed meanwhile
		writeError(w, http.StatusServiceUnavailable, codeUnavailable, fmt.Sprintf("%s has no copy for you yet. Open the app and it makes one.", n.App().Name))
	case errors.Is(err, copies.ErrNoCopy):
		writeError(w, http.StatusNotFound, codeNotFound, fmt.Sprintf("Keep Warm keeps no copy of %s for you: you haven't opened it in 30 days, or its start page can't be kept or asks you to sign in.", n.App().Name))
	case errors.Is(err, copies.ErrNoStartPage):
		writeError(w, http.StatusServiceUnavailable, codeUnavailable, fmt.Sprintf("%s is answering, but not with its start page right now", n.App().Name))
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
	Transport: onApp{&http.Transport{
		DialContext:         (&net.Dialer{Timeout: 5 * time.Second}).DialContext,
		MaxIdleConnsPerHost: 4,
		IdleConnTimeout:     30 * time.Second,
	}},
	CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
}

// replayAs asks the app for a path as the caller would: with their identity headers, the
// build's host as Host and the Accept they sent, marked with copyHeader. Its user agent is
// Ovenlight's own, never the person's, and doesn't change with Go's.
func (n *appNode) replayAs(c caller) copies.Fetch {
	return func(ctx context.Context, host, path, accept string) (*http.Response, error) {
		req, err := http.NewRequestWithContext(ctx, http.MethodGet, n.upstream().String()+path, nil)
		if err != nil {
			return nil, err
		}
		req.Host = host
		applyIdentity(req.Header, c)
		req.Header.Set(copyHeader, "1")
		req.Header.Set("User-Agent", "Ovenlight")
		setForwarded(req.Header, host, noAddress)
		if accept != "" {
			req.Header.Set("Accept", accept)
		}
		return copyClient.Do(req)
	}
}

// deleteUnpublishedCopies deletes, through their stores, the copies of every app the owner
// unpublished, the connector running or not then. Only reload calls it, under opMu, so no
// node is opening a store it deletes. With no config file read, it deletes nothing.
func (d *daemon) deleteUnpublishedCopies() {
	d.mu.Lock()
	cfg, loaded := d.cfg, d.loaded
	d.mu.Unlock()
	if !loaded {
		return
	}
	for _, e := range readDirIn(d.root, "copies") {
		if !e.IsDir() {
			continue
		}
		if store := openCopies(d.root, d.stateDir, e.Name()); cfg.unpublished(e.Name(), store.Made()) {
			store.Delete()
		}
	}
}

// sweepCopies deletes the copies the apps' settings and the guest list no longer allow:
// those of apps whose Keep Warm is off, of guests removed or no longer kept, and the
// starter copies of invites no longer open. A guest or an invite with no record at all
// keeps theirs, which each store ages with the rest (copies.Store.Keep). With no config
// file read, it deletes nothing.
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
				return app.Shareable && !app.tookCopiesFrom(RoleOwner) && !slices.ContainsFunc(invites, func(inv Invite) bool {
					return inv.ID == id && !inv.open()
				})
			}
			if strings.HasPrefix(userID, "guest:") {
				theirs := func(g Guest) bool { return g.App == app.Slug && g.UserID() == userID }
				return !app.tookCopiesFrom(RoleGuest) && (!slices.ContainsFunc(guests, theirs) ||
					slices.ContainsFunc(guests, func(g Guest) bool { return theirs(g) && g.Active() }))
			}
			// An owner not known yet (the node's status not read) can't be told apart.
			return !app.tookCopiesFrom(RoleOwner) && (owner == "" || policy.EqualFoldASCII(userID, owner))
		})
	}
}
