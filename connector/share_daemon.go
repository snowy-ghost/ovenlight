package main

import (
	"cmp"
	"context"
	"crypto/ed25519"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"maps"
	"net/http"
	"slices"
	"strings"
	"time"
	"unicode"

	"github.com/snowy-ghost/ovenlight/connector/internal/mailbox"
	"github.com/snowy-ghost/ovenlight/connector/internal/policy"
	"github.com/snowy-ghost/ovenlight/connector/internal/push"
	"github.com/snowy-ghost/ovenlight/connector/internal/tsapi"
)

// api returns the control server client: Headscale's CLI in development, otherwise
// Tailscale's API with the credential from `ovenlight auth set`, reread on every call
// so a new credential takes effect without a restart.
func (d *daemon) api() (controlAPI, error) {
	if d.dev.Headscale != "" {
		return headscaleAPI{bin: d.dev.Headscale, config: d.dev.HeadscaleConfig}, nil
	}
	creds, err := loadCredentials(d.configPath)
	if err != nil {
		return nil, err
	}
	return d.client(creds)
}

// client is the Tailscale API client for creds, kept while the credential stays the same.
func (d *daemon) client(creds tsapi.Credentials) (controlAPI, error) {
	d.apiMu.Lock()
	defer d.apiMu.Unlock()
	if d.apiClient == nil || d.apiFinger != creds.Type+creds.Fingerprint()+creds.BaseURL {
		c, err := tsapi.New(creds, nil)
		if err != nil {
			return nil, err
		}
		d.apiClient, d.apiFinger = c, creds.Type+creds.Fingerprint()+creds.BaseURL
	}
	return d.apiClient, nil
}

func (d *daemon) controlURL() string {
	if d.dev.ControlURL != "" {
		return d.dev.ControlURL
	}
	return defaultControl
}

const apiTimeout = 45 * time.Second

func apiContext() (context.Context, context.CancelFunc) {
	return context.WithTimeout(context.Background(), apiTimeout)
}

// opContext is a context for one call: it ends after timeout, as the connector stops, or as
// also closes (nil for none). A call under opMu uses it so that shutdown, which takes opMu,
// waits only for the call to return. The Pilot Light's requests to the relay pass
// pilot.ending, so on an uninstall the heartbeat loop goes on to its last request before the
// process exits.
func (d *daemon) opContext(timeout time.Duration, also <-chan struct{}) (context.Context, context.CancelFunc) {
	ctx, cancel := context.WithTimeout(context.Background(), timeout)
	stop := d.stopping()
	go func() {
		select {
		case <-stop:
			cancel()
		case <-also:
			cancel()
		case <-ctx.Done():
		}
	}()
	return ctx, cancel
}

// withAuthHint words a credential the API turned down as what to do about it, for the
// config at configPath (empty for the default). Any other error is returned as it is.
func withAuthHint(err error, configPath string) error {
	if !tsapi.IsUnauthorized(err) {
		return err
	}
	cmd := "ovenlight auth set"
	if configPath != "" {
		cmd += pathFlags(&paths{config: configPath, state: defaultStateDir()})
	}
	return tokenRefused{err: err, authSet: cmd}
}

// tokenRefused reads as what to do about a refused credential, the way a phone shows it
// too, and unwraps to the API's answer, so tsapi.IsUnauthorized still finds it.
type tokenRefused struct {
	err     error
	authSet string
}

func (e tokenRefused) Error() string {
	return "Your Tailscale API access token expired or was revoked. On your computer, make a new one at " + consoleKeys + " and run `" + e.authSet + "`."
}

func (e tokenRefused) Unwrap() error { return e.err }

// mintAppKey makes a short-lived, single-use key that logs a node in as an app node.
func (d *daemon) mintAppKey(slug string) (tsapi.Key, error) {
	api, err := d.api()
	if err != nil {
		return tsapi.Key{}, err
	}
	ctx, cancel := d.opContext(apiTimeout, nil)
	defer cancel()
	return newAppKey(ctx, api, slug, []string{policy.AppTag(slug)})
}

// newAppKey mints a short-lived, single-use, preauthorized key for an app node's first
// login: tagged, or untagged to log it in as the credential's user.
func newAppKey(ctx context.Context, api controlAPI, slug string, tags []string) (tsapi.Key, error) {
	return api.CreateAuthKey(ctx, tsapi.KeyRequest{Tags: tags, Preauthorized: true, Expiry: appKeyTTL, Description: "ovenlight app " + slug})
}

// dropKey deletes a minted key that will go unused. It is best effort: a failure is
// only logged, and the key expires on its own after appKeyTTL. It ends with the stop, as
// every call made under opMu does, so a shutdown doesn't wait behind it.
func (d *daemon) dropKey(api controlAPI, slug, id string) {
	ctx, cancel := d.opContext(15*time.Second, nil)
	defer cancel()
	if err := api.DeleteKey(ctx, id); err != nil && !tsapi.IsNotFound(err) {
		log.Printf("[%s] couldn't delete the unused auth key %s: %v", slug, id, err)
	}
}

// mintOwnerKey makes an untagged key that logs a new unshared app node in as the
// owner, so it needs no browser sign-in. It returns no key and no error when no
// credential is stored. A key whose user isn't the owner is deleted, so another admin's
// token can't take the node.
func (d *daemon) mintOwnerKey(slug, owner string) (tsapi.Key, error) {
	if d.dev.Headscale != "" {
		return tsapi.Key{}, nil
	}
	creds, err := loadCredentials(d.configPath)
	if errors.Is(err, tsapi.ErrNoCredentials) {
		return tsapi.Key{}, nil
	}
	if err != nil {
		return tsapi.Key{}, err
	}
	if owner == "" {
		return tsapi.Key{}, errors.New("no owner is recorded or known yet")
	}
	api, err := d.client(creds)
	if err != nil {
		return tsapi.Key{}, err
	}
	ctx, cancel := d.opContext(apiTimeout, nil)
	defer cancel()
	key, err := newAppKey(ctx, api, slug, nil)
	if err != nil {
		return tsapi.Key{}, err
	}
	login := ""
	if key.UserID != "" {
		login, err = api.UserLogin(ctx, key.UserID)
	}
	if login == "" || !policy.EqualFoldASCII(login, owner) {
		d.dropKey(api, slug, key.ID)
		if err != nil {
			return tsapi.Key{}, fmt.Errorf("couldn't tell whose key it is: %w", err)
		}
		return tsapi.Key{}, fmt.Errorf("the API token belongs to %s, not the owner %s", cmp.Or(login, "no user"), owner)
	}
	return key, nil
}

func (d *daemon) handleSharingControl(req controlRequest, reply controlReply) controlReply {
	fail := func(err error) controlReply {
		var self errSelfNamed
		errors.As(err, &self)
		return controlReply{Error: err.Error(), Confirm: self.confirm}
	}
	switch req.Cmd {
	case "share":
		var res shareResult
		var err error
		if req.Group != "" {
			res, err = d.createGroupInvite(req.Group, req.Slug, "terminal")
		} else {
			res, err = d.createInvite(req.guestRef, req.Slug, "terminal", req.Review)
		}
		if err != nil {
			return fail(forTerminal(err))
		}
		reply.Share = &res
	case "share-cancel":
		inv, errs, err := d.cancelInvite(req.ID)
		if err != nil {
			return fail(err)
		}
		reply.Invite, reply.CancelErrors = &inv, errs
		d.sh.mu.Lock()
		reply.StillJoined = d.sh.st.activeOn(inv.ID)
		d.sh.mu.Unlock()
	case "guests":
		g := d.guestList()
		reply.Guests = &g
	case "revoke":
		res, err := d.revoke(cmp.Or(req.Person, req.ID), req.App, req.Person != "")
		if err != nil {
			return fail(err)
		}
		reply.Revoke = &res
	case "guests-move":
		res, err := d.moveDevice(req.ID, req.guestRef)
		if err != nil {
			return fail(forTerminal(err))
		}
		reply.Moved = &res
	case "make-shareable":
		msg, err := d.makeShareable(req.Slug)
		if err != nil {
			return fail(err)
		}
		reply.Message = msg
	case "health":
		reply.Health = d.health()
	case "sync":
		reply.Message = d.syncOnce()
	}
	return reply
}

// ---------- invites ----------

// shareResult is a minted invite. Link (the universal link to send) and AppLink (the
// same invite as ovenlight://, for when Link opens the web page) carry the key and are
// shown once.
type shareResult struct {
	Invite  Invite `json:"invite"`
	Link    string `json:"link,omitempty"`
	AppLink string `json:"appLink,omitempty"`
	AppName string `json:"appName,omitempty"`
	Owner   string `json:"owner,omitempty"`
	// Devices names the person's devices already in the tailnet for another app, which
	// can now reach this one too; TagErrors says which of them couldn't be tagged yet.
	Devices   []string `json:"devices,omitempty"`
	TagErrors []string `json:"tagErrors,omitempty"`
	Message   string   `json:"message,omitempty"` // what the owner sends: inviteMessage
	// Starter is what the invite's starter copy waits for, and "" when it gets none.
	Starter string `json:"starter,omitempty"`
}

// The values of shareResult.Starter: the owner has a copy it's made from, or is about to,
// or first has to open the app.
const (
	starterReady    = "ready"
	starterUnopened = "unopened"
)

func validGuestName(name string) (string, error) {
	name = strings.TrimSpace(name)
	if name == "" {
		return "", errors.New(`say who the invite is for: --to "Name"`)
	}
	if len([]rune(name)) > 64 {
		return "", errors.New("the name is too long (64 characters at most, and an emoji can count as several)")
	}
	if strings.HasPrefix(name, "-") {
		return "", errors.New(`the name can't start with "-", which commands would read as an option`)
	}
	// Apps decode RFC 2047 encoded words in names, so one typed as a name could reach them
	// as any other name, or as characters refused here.
	if strings.Contains(name, "=?") {
		return "", errors.New(`the name has "=?", which apps would read as an encoded name`)
	}
	for _, r := range name {
		switch {
		case unicode.IsControl(r):
			return "", errors.New("the name has control characters")
		// Bidi controls can make a name read as another. Zero-width joiners stay, for emoji.
		case unicode.Is(unicode.Bidi_Control, r):
			return "", errors.New("the name has characters that change the direction of text")
		case unicode.In(r, unicode.Zl, unicode.Zp):
			return "", errors.New("the name has a character that breaks a line")
		}
	}
	if nameKey(name) == "" {
		return "", errors.New("the name has no visible characters")
	}
	return name, nil
}

// shareableApp checks the app exists, is shareable, sharing is set up, and its running
// node carries the app's tag, the only node a guest's tag reaches. publish --shareable
// marks the app shareable before it turns the node into a tagged one, which can fail. It
// returns the node's name as it checked it, the one an invite reserves and links to.
func (d *daemon) shareableApp(slug string) (App, Config, string, error) {
	cfg := d.config()
	app, err := cfg.Published(slug)
	if err != nil {
		return App{}, cfg, "", err
	}
	if !app.Shareable {
		return App{}, cfg, "", fmt.Errorf("%s isn't shareable yet: run `ovenlight publish --slug %s --shareable`", app.Name, slug)
	}
	if cfg.Owner == "" {
		return App{}, cfg, "", errors.New("no owner is recorded: run `ovenlight setup-sharing --owner <your Tailscale login>`")
	}
	n := d.node(slug)
	var host string
	if n != nil {
		host = n.DNSName()
	}
	if host == "" {
		return App{}, cfg, "", fmt.Errorf("%s's node isn't up yet; check `ovenlight status`", app.Name)
	}
	if !n.isTagged(policy.AppTag(slug)) {
		return App{}, cfg, "", fmt.Errorf("%s's node isn't tagged %s yet, so a guest couldn't reach it: run `ovenlight publish --slug %s --shareable` again", app.Name, policy.AppTag(slug), slug)
	}
	return app, cfg, host, nil
}

// guestRef says who an invite is for: someone new called To, or someone already shared
// with, by Person ID or, with Existing, by their name. Confirm is that person's ID, from
// the owner who was told they named themselves (see refuseSelfNamed). It is a string, as
// the phones send every field of these requests.
type guestRef struct {
	To       string `json:"to"`
	Person   string `json:"person,omitempty"`
	Existing bool   `json:"existing,omitempty"`
	Confirm  string `json:"confirm,omitempty"`
}

// resolvePerson turns a guestRef into a person ID and the name to show. A new person's
// name must be free, so new guests never share a name with a current one.
func (st *sharingState) resolvePerson(ref guestRef) (person, name string, err error) {
	people := st.people()
	if ref.Person != "" {
		name, ok := people[ref.Person]
		if !ok {
			return "", "", fmt.Errorf("no one you share with has the person ID %q; see `ovenlight guests`", ref.Person)
		}
		return ref.Person, name, nil
	}
	name, err = validGuestName(ref.To)
	if err != nil {
		return "", "", err
	}
	named := st.peopleNamed(name)
	switch {
	case !ref.Existing && len(named) == 0:
		return newID(), name, nil
	case !ref.Existing:
		return "", "", st.nameTakenBy(name)
	case len(named) == 1:
		return named[0], people[named[0]], nil
	case len(named) == 0:
		return "", "", fmt.Errorf("you don't share with anyone called %q; invite them as someone new instead", name)
	default:
		return "", "", errAmbiguousName{name: name, people: named}
	}
}

// createInvite mints an invite a person asked for, in a terminal or in Ovenlight. A
// review invite, for an app store's review, has a key for the same guest tag, but
// reusable, for up to reviewInviteDevices devices of the reviewer, and valid for
// reviewInviteTTL, because the review may come weeks later. Only `share --review` in a
// terminal asks for one.
func (d *daemon) createInvite(ref guestRef, slug, by string, review bool) (shareResult, error) {
	if _, _, _, err := d.shareableApp(slug); err != nil {
		return shareResult{}, err
	}
	d.sh.mu.Lock()
	person, to, err := d.sh.st.resolvePerson(ref)
	if err == nil {
		// Only a new ID is ever marked, so one that passes here stays unmarked.
		err = d.sh.st.refuseSelfNamed(person, "", ref)
	}
	d.sh.mu.Unlock()
	if err != nil {
		return shareResult{}, err
	}
	return d.mintInvite(Invite{ID: newID(), To: to, Person: person, App: slug, RequestedBy: by, Created: time.Now(), Review: review})
}

// createGroupInvite mints an invite for a group chat, labeled as the owner calls the
// group: a reusable key for up to groupInviteDevices devices, valid for groupInviteTTL,
// each joining as its own person (see claimInvite).
func (d *daemon) createGroupInvite(label, slug, by string) (shareResult, error) {
	if strings.TrimSpace(label) == "" {
		return shareResult{}, errors.New(`name the group, as you'd call it: --group "Family chat"`)
	}
	label, err := validGuestName(label)
	if err != nil {
		return shareResult{}, err
	}
	return d.mintInvite(Invite{ID: newID(), To: label, App: slug, RequestedBy: by, Created: time.Now(), Group: true})
}

// startsWarm reports whether an invite gets a starter copy while Pilot Light is active:
// a personal invite to an app whose Keep Warm puts copies on guests' phones.
func startsWarm(inv Invite, app App) bool { return !inv.Group && app.warmsGuests() }

// warmsGuests reports whether the app's Keep Warm puts copies on guests' phones: a
// starter for each personal invite unless it's off, and under everyone their own too.
func (a App) warmsGuests() bool { return a.KeepWarm != keepWarmOff }

// inviteSign is the signing key the invite's link carries, or "" for none. It tells the
// phone to look for a starter copy signed with this key, at a name derived from the link
// and host. Whoever holds the link could take that name first, so it goes only once the
// relay holds the name for this computer (see reserveStarter), which writes the starter
// itself (see boxRound.plan): while Pilot Light is active, and Keep Warm isn't off, for an
// invite that isn't a group's. A phone the person already uses for another of the owner's
// apps opens this one with no starter, so their invite carries no key, unless they have
// this app too: then it's for a new phone.
func (d *daemon) inviteSign(inv Invite, app App, host string) string {
	if !startsWarm(inv, app) || !d.pilot.active() {
		return ""
	}
	d.sh.mu.Lock()
	reused := len(d.sh.st.otherDevicesOf(inv.Person, inv.App)) > 0 &&
		!slices.ContainsFunc(d.sh.st.Guests, func(g Guest) bool { return g.Active() && g.Person == inv.Person && g.App == inv.App })
	d.sh.mu.Unlock()
	if reused {
		return ""
	}
	signer, err := d.pilot.signer()
	if err != nil || !d.reserveStarter(inv, app, host, signer) {
		return ""
	}
	return mailbox.SigningKeyText(signer.Public().(ed25519.PublicKey))
}

// starterState is the shareResult.Starter of an invite with a starter: "" for an app whose
// pages leave the owner no copy to make it from.
func (d *daemon) starterState(app App, host string) string {
	n := d.node(app.Slug)
	if n == nil {
		return ""
	}
	owner := n.ownerLogin()
	if n.copies.Keeps(owner, host) || n.copies.Awaits(owner) {
		return starterReady
	}
	if used, _ := n.copies.Requests(owner); len(used) == 0 {
		return starterUnopened
	}
	return ""
}

// mintInvite creates the invite's guest key and records the invite. The key is
// preauthorized whatever the tailnet's device approval setting; docs/security.md
// (Invites) says why.
func (d *daemon) mintInvite(inv Invite) (shareResult, error) {
	app, cfg, host, err := d.shareableApp(inv.App)
	if err != nil {
		return shareResult{}, err
	}
	api, err := d.api()
	if err != nil {
		return shareResult{}, err
	}
	ctx, cancel := apiContext()
	defer cancel()
	ttl, desc := inviteTTL, "ovenlight invite "+inv.ID
	switch {
	case inv.Review:
		ttl, desc = reviewInviteTTL, "ovenlight review invite "+inv.ID
	case inv.Group:
		ttl, desc = groupInviteTTL, "ovenlight group link "+inv.ID
	}
	// Whoever holds the key could join with a stock client and reach whatever the policy
	// lets guest devices reach, so no key is made while it lets them reach more than their
	// apps, or can't be read. The check counts this key and the other shareable apps' guests,
	// and its answer replaces the sync's.
	d.sh.mu.Lock()
	tags := d.sh.st.prospectiveTags(cfg)
	d.sh.mu.Unlock()
	found, err := d.checkPolicy(ctx, api, &cfg, nil, tags)
	switch {
	case tsapi.IsUnauthorized(err): // plain words, as for the policy below
		return shareResult{}, withAuthHint(err, d.configPath)
	case err != nil:
		return shareResult{}, fmt.Errorf("no invite made: couldn't check the tailnet policy: %w", err)
	case len(found.risks) > 0 && inv.RequestedBy == "ovenlight": // a phone shows up to 1000 bytes
		return shareResult{}, errors.New("No invite made: your tailnet policy lets guest devices reach more than their apps. Run ovenlight doctor on your computer to see what to change.")
	case len(found.risks) > 0:
		d.sh.mu.Lock()
		fix := policyFix(&d.sh.st, found.risks, nil)
		d.sh.mu.Unlock()
		return shareResult{}, fmt.Errorf("no invite made: %s.\n%s", exposureWarning(found.risks), fix)
	case slices.Contains(found.lost, lostApp{app.Slug, app.Name}): // whoever joined on it couldn't open the app
		return shareResult{}, fmt.Errorf("No invite made: your tailnet policy no longer has Ovenlight's rules for %s. Run ovenlight setup-sharing on your computer.", app.Name)
	}
	// CreateAuthKey refuses a key with no expiry, so the invite's end is on Tailscale's
	// clock, which a starter's hold takes as the relay's (see starterHold).
	key, err := api.CreateAuthKey(ctx, tsapi.KeyRequest{Tags: []string{policy.GuestTag(app.Slug)}, Reusable: inv.Review || inv.Group, Preauthorized: true,
		Expiry: ttl, Description: desc})
	if tsapi.IsUnauthorized(err) {
		return shareResult{}, withAuthHint(err, d.configPath)
	}
	if err != nil {
		return shareResult{}, fmt.Errorf("couldn't create the invite key: %w", err)
	}
	inv.State, inv.KeyID, inv.KeyHash, inv.Reusable = inviteSent, key.ID, hashKey(key.Key), key.Reusable
	inv.Expires = key.Expires
	sign := d.inviteSign(inv, app, host)
	inv.Signed, inv.Host = sign != "", host
	d.sh.mu.Lock()
	// Ovenlight reuses a device the person already has in this tailnet (for another of your
	// apps) instead of joining again, so that device needs this app's tag to reach the
	// app and claim. It is recorded first: if tagging fails, the sync adds the tag. A group
	// invite is no one's, so it tags no device ahead of its claim: a phone already here
	// claims it through an app it holds. It goes in a list of its own (see Invite.Group).
	// One refused as it's recorded is kept canceled with its key, so the sync deletes the
	// key if it can't be deleted now.
	var refused error
	switch {
	case inv.Group:
		d.sh.st.Groups = append(d.sh.st.Groups, inv)
	case d.sh.st.nameTaken(inv):
		refused, inv.State = d.sh.st.nameTakenBy(inv.To), inviteCanceled
		d.sh.st.Invites = append(d.sh.st.Invites, inv)
	default:
		inv.Devices = d.sh.st.otherDevicesOf(inv.Person, inv.App)
		d.sh.st.Invites = append(d.sh.st.Invites, inv)
	}
	err = d.sh.saveLocked()
	if refused == nil && err != nil { // undone, so no one lists it as open or tags a device for it
		inv.State = inviteCanceled
		d.sh.st.invite(inv.ID).State = inviteCanceled
	}
	d.sh.keyLocked(inv.ID) // its key was just made
	names := map[string]string{}
	for _, g := range d.sh.st.Guests {
		names[g.DeviceID] = g.DeviceName
	}
	d.sh.mu.Unlock()
	if err = cmp.Or(refused, err); err != nil {
		d.deleteInviteKey(ctx, api, inv, false)
		return shareResult{}, err
	}
	log.Printf("invite %s for %q to %s: key %s, expires %s, review %v, group %v (requested by %s)", inv.ID, inv.To, inv.App, key.ID,
		inv.Expires.Format(time.RFC3339), inv.Review, inv.Group, inv.RequestedBy)
	res := shareResult{Invite: inv, AppName: app.Name, Owner: cfg.OwnerLabel}
	if len(inv.Devices) > 0 {
		_, retagged, errs := d.retag(ctx, api, inv.Devices)
		for _, dev := range retagged {
			res.Devices = append(res.Devices, cmp.Or(names[dev], dev))
		}
		res.TagErrors = errs
	}
	link := InviteLink{Control: d.controlURL(), Key: key.Key, Owner: cfg.OwnerLabel, App: app.Slug, Invite: inv.ID,
		Host: host, Name: app.Name, To: inv.To, Group: inv.Group}
	link.Sign = sign
	if inv.Signed {
		d.pilot.pokeMailbox() // its starter copy
		res.Starter = d.starterState(app, host)
	}
	res.Link, res.AppLink = link.String(), link.AppLink()
	res.Message = inviteMessage(&res)
	return res, nil
}

var errNoInvite = errors.New("no unused invite")

// cancelInvite withdraws an open invite and deletes its key. Devices that claimed a
// review invite before keep the app until they are revoked. The invite it returns
// keeps its KeyID while the key couldn't be deleted: until the sync manages it, the key
// can still join the tailnet, though the connector refuses its claim. What it couldn't
// change in the tailnet comes back as a revoke's Errors do.
func (d *daemon) cancelInvite(id string) (Invite, []string, error) {
	d.sh.mu.Lock()
	p := d.sh.st.invite(id)
	if p == nil || p.State != inviteSent {
		d.sh.mu.Unlock()
		return Invite{}, nil, fmt.Errorf("%w %q", errNoInvite, id)
	}
	p.State = inviteCanceled
	inv := d.sh.st.counted(*p)
	reach := d.sh.st.reachOf(inv)
	err := d.sh.saveLocked()
	d.sh.mu.Unlock()
	if err != nil {
		return inv, nil, err
	}
	log.Printf("invite %s for %q canceled", id, inv.To)
	// Before the API, which may hang, as a revoke has them.
	d.sweepCopies() // its starter copy
	d.pilot.pokeMailbox()
	var errs []string
	if inv.KeyID != "" || len(reach) > 0 {
		// Devices given this app's tag for the invite lose it again.
		invs := []Invite{inv}
		_, _, errs = d.followInTailnet(invs, reach, false)
		inv = invs[0]
	}
	return inv, errs, nil
}

// deleteInviteKey deletes the key of an invite that can't be used any more and clears
// its KeyID, so the sync retries only the ones that failed. A key already gone counts as
// deleted only for the sync, which first checks the credential against the device list
// (see anchorNodes): another tailnet answers 404 for a key that still works. That 404 goes
// unlogged, since Tailscale drops a single-use key itself as its device joins.
func (d *daemon) deleteInviteKey(ctx context.Context, api controlAPI, inv Invite, fromSync bool) error {
	if err := api.DeleteKey(ctx, inv.KeyID); err != nil && !(fromSync && tsapi.IsNotFound(err)) {
		if !tsapi.IsNotFound(err) {
			log.Printf("invite %s is %s, but deleting its key %s failed (retried every few minutes): %v", inv.ID, inv.State, inv.KeyID, err)
		}
		return err
	}
	d.sh.mu.Lock()
	defer d.sh.mu.Unlock()
	if p := d.sh.st.invite(inv.ID); p != nil && p.KeyID == inv.KeyID {
		p.KeyID = ""
		if err := d.sh.saveLocked(); err != nil {
			log.Printf("invite %s: recording its deleted key: %v", inv.ID, err)
		}
	}
	return nil
}

// ---------- claim ----------

const claimReadTimeout = 10 * time.Second

// handleClaim binds the calling guest device to the invite whose key it presents, for app,
// whose node it reached, or for another shareable app (see claimInvite).
func (d *daemon) handleClaim(w http.ResponseWriter, r *http.Request, caller Identity, app App) {
	if r.Method != http.MethodPost {
		writeError(w, http.StatusMethodNotAllowed, codeBadRequest, "POST only")
		return
	}
	// A device that holds no invite can reach only this; it mustn't hold a connection open.
	http.NewResponseController(w).SetReadDeadline(time.Now().Add(claimReadTimeout))
	var body struct {
		Key string `json:"key"`
		// Waited is how long, in seconds, the guest's phone has waited to claim, since it
		// first found this computer out of reach where a starter copy would have opened.
		Waited int64 `json:"waited"`
		// Name is who joins on a group invite, as typed on the phone.
		Name string `json:"name"`
	}
	if err := json.NewDecoder(io.LimitReader(r.Body, 8<<10)).Decode(&body); err != nil || body.Key == "" {
		writeError(w, http.StatusBadRequest, codeBadRequest, `send {"key": "<the invite's auth key>"}`)
		return
	}
	cfg := d.config()
	var apps []string
	for _, a := range cfg.Apps {
		if a.Shareable {
			apps = append(apps, a.Slug)
		}
	}
	keyHash := hashKey(body.Key)
	d.sh.mu.Lock()
	var was Invite // as it was, to log a claim that settles who it's for
	if p := d.sh.st.inviteByKey(keyHash); p != nil {
		was = *p
	}
	// Each name_taken answer tells the caller a name is taken here, so a device gets
	// maxNameTaken of them on a group invite, and is then refused it. Whoever holds the
	// link can bring up new devices, so the link gives maxNameTaken per place in all, and
	// then takes no one new, whatever the name: only a device that already has a person
	// still joins, as them, which tells no name.
	asked, link := [2]string{was.ID, caller.DeviceID}, [2]string{was.ID, ""}
	var inv *Invite
	var g *Guest
	var fresh bool
	var err error
	if was.Group && (d.sh.nameTaken[asked] >= maxNameTaken ||
		d.sh.nameTaken[link] >= maxNameTaken*groupInviteDevices && d.sh.st.personOfDevice(caller.DeviceID) == "") {
		err = errNotInvited
	} else {
		guests, named := slices.Clone(d.sh.st.Guests), maps.Clone(d.sh.st.SelfNamed)
		inv, g, fresh, err = d.sh.st.claimInvite(keyHash, app.Slug, apps, caller, time.Now(), body.Name, cfg.OwnerLabel)
		if errors.As(err, new(errJoinNameTaken)) {
			if d.sh.nameTaken == nil {
				d.sh.nameTaken = map[[2]string]int{}
			}
			d.sh.nameTaken[asked]++
			d.sh.nameTaken[link]++
		}
		if err == nil && fresh {
			if err = d.sh.saveLocked(); err != nil {
				// Undone, so the phone's retry claims again and is saved, rather than
				// finding a claim only memory holds.
				d.sh.st.Guests, d.sh.st.SelfNamed, *inv = guests, named, was
			}
		}
	}
	var invCopy Invite
	var guestCopy Guest
	var retagNeeded bool
	if err == nil {
		invCopy, guestCopy = *inv, *g
		retagNeeded = fresh && !slices.Equal(d.sh.st.tagsFor(tsapi.Device{NodeID: caller.DeviceID, Tags: caller.Tags}, cfg.unpublished), guestTagsOf(caller.Tags))
	}
	d.sh.mu.Unlock()
	if err != nil {
		log.Printf("[%s] claim rejected from %s (%s): %v", app.Slug, caller.DeviceName, caller.DeviceID, err)
		status, code, msg := http.StatusForbidden, codeNotInvited, err.Error()
		switch {
		case errors.Is(err, errInviteUsed):
			code = codeUsedElsewhere
		case errors.Is(err, errOtherPerson):
			code = codeOtherPerson
		case errors.Is(err, errNeedName):
			status, code = http.StatusBadRequest, codeBadRequest
		case errors.As(err, new(errJoinNameTaken)):
			status, code = http.StatusConflict, codeNameTaken
		case !errors.Is(err, errNotInvited):
			// Saving failed; the error names the owner's files, so the guest gets none of it.
			status, code, msg = http.StatusInternalServerError, codeInternal, "the connector couldn't record the claim; try again in a moment"
		}
		writeError(w, status, code, msg)
		return
	}
	if fresh {
		if invCopy.Person != was.Person && !invCopy.Group {
			log.Printf("[%s] invite %s for %q claimed by %s (%s) through %s: now %s's", invCopy.App, invCopy.ID, was.To, caller.DeviceName,
				caller.DeviceID, app.Slug, guestCopy.Name)
		} else {
			log.Printf("[%s] %s (%s, %s) claimed invite %s", invCopy.App, guestCopy.Name, caller.DeviceName, caller.DeviceID, invCopy.ID)
		}
		// A wait counts toward Pilot Light's card where a starter copy would have helped and
		// the person had none: by the invite's app, whichever node took the claim. A signed
		// invite's link sends its guest to a starter copy while they wait. A device this claim
		// retags gets none either way: its phone opens a starter only for a host it lists,
		// which, for a guest who already has another of the owner's apps, waits for the retag.
		// Nor does one the invite tagged, whose link carries no key for that reason.
		if ia, ok := cfg.Find(invCopy.App); ok && startsWarm(invCopy, ia) && !invCopy.Signed && !retagNeeded && !slices.Contains(invCopy.Devices, caller.DeviceID) {
			d.pilot.counts.waited(invCopy.App, guestCopy.Name, time.Duration(min(max(body.Waited, 0), int64(maxWait/time.Second)))*time.Second)
		}
		d.sweepCopies() // the invite's starter copy, once it's used up
		d.pilot.pokeMailbox()
		// The key is spent if this device joined with it. If it joined with another
		// one, deleting this key keeps it from adding a second device. A review or
		// group invite's reusable key stays until its last device claims.
		d.background.Go(func() {
			api, err := d.api()
			if err != nil {
				return
			}
			ctx, cancel := apiContext()
			defer cancel()
			if invCopy.KeyID != "" && invCopy.State == inviteClaimed {
				d.deleteInviteKey(ctx, api, invCopy, false)
			}
			if retagNeeded {
				d.retag(ctx, api, []string{caller.DeviceID})
			}
		})
	}
	claimed, _ := cfg.Find(invCopy.App)
	writeJSON(w, http.StatusOK, claimView{Name: guestCopy.Name, UserID: guestCopy.UserID(), App: claimed.Slug, AppName: claimed.Name,
		Owner: cfg.OwnerLabel})
}

// noteOwnerName keeps the display name apps are shown for the owner (Ovenlight-User), so
// no one joining with a group invite takes it, whatever the owner's label says. It takes
// the name only of login when that is the computer's one owner.
func (d *daemon) noteOwnerName(login, name string) {
	if !d.oneOwner().is(login) {
		return
	}
	d.sh.mu.Lock()
	defer d.sh.mu.Unlock()
	if name == "" || d.sh.st.OwnerName == name {
		return
	}
	d.sh.st.OwnerName = name
	if err := d.sh.saveLocked(); err != nil {
		log.Printf("noting the owner's name: %v", err)
	}
}

// ---------- guests ----------

type guestList struct {
	Guests       []Guest        `json:"guests"`
	Invites      []Invite       `json:"invites"`      // waiting for the guest
	GroupInvites []Invite       `json:"groupInvites"` // open, or canceled by the sync until they'd have expired
	Unclaimed    []tsapi.Device `json:"unclaimed"`    // guest devices that never claimed an invite; the owner removes them
	OpenedSince  time.Time      `json:"openedSince,omitzero"`
	Tagged       *taggedDevices `json:"taggedDevices,omitempty"`
	LastSync     time.Time      `json:"lastSync,omitzero"`
	SyncError    string         `json:"syncError,omitempty"`
	Away         []awayGuest    `json:"away,omitempty"` // see sharing.awayLocked
	// PolicyWarning is what the tailnet policy lets guest devices reach beyond their apps,
	// as of the last check (see checkPolicy).
	PolicyWarning string `json:"policyWarning,omitempty"`
	// SelfNamed is, by person ID, how each person in Guests who named themselves did.
	SelfNamed map[string]selfNamedView `json:"selfNamed,omitempty"`
}

func (d *daemon) guestList() guestList {
	d.sh.mu.Lock()
	defer d.sh.mu.Unlock()
	l := buildGuestList(d.sh.st, d.sh.unclaimed, d.sh.tagged, d.sh.lastSync, d.sh.syncErr, d.sh.now())
	l.PolicyWarning, l.Away = exposureWarning(d.sh.policyRisks.risks), d.sh.awayLocked()
	return l
}

func buildGuestList(st sharingState, unclaimed []tsapi.Device, tagged *taggedDevices, lastSync time.Time, syncErr string, now time.Time) guestList {
	out := guestList{Guests: []Guest{}, Invites: []Invite{}, GroupInvites: []Invite{}, Unclaimed: slices.Clone(unclaimed), OpenedSince: st.OpenedSince,
		Tagged: tagged, LastSync: lastSync, SyncError: syncErr}
	for _, inv := range st.Groups {
		// One the sync canceled stays listed with why, until it would have expired.
		if inv.open() || inv.CanceledWhy != "" && now.Before(inv.Expires.Add(claimGrace)) {
			out.GroupInvites = append(out.GroupInvites, st.counted(inv))
		}
	}
	if out.Unclaimed == nil {
		out.Unclaimed = []tsapi.Device{}
	}
	for _, g := range st.Guests {
		inv := st.invite(g.InviteID)
		g.Review = inv != nil && inv.Review
		out.Guests = append(out.Guests, g)
		if link, at, ok := st.namedThemselves(g.Person); ok {
			if out.SelfNamed == nil {
				out.SelfNamed = map[string]selfNamedView{}
			}
			v := selfNamedView{At: at}
			if link != nil {
				v.Link = link.To
			}
			out.SelfNamed[g.Person] = v
		}
	}
	for _, inv := range st.Invites {
		if inv.State == inviteSent {
			out.Invites = append(out.Invites, inv)
		}
	}
	return out
}

type revokeResult struct {
	Removed  []Guest  `json:"removed"`
	Deleted  []string `json:"deletedDevices"`
	Retagged []string `json:"retaggedDevices,omitempty"` // kept for another app, minus this app's tag
	// Canceled are the person's open invites when removed by person, the invite named by
	// its ID, and the open group links removed devices joined with; keyId stays while the
	// key couldn't be deleted.
	Canceled []Invite `json:"canceledInvites,omitempty"`
	Errors   []string `json:"errors,omitempty"`
}

// revoke removes guests as matchGuests finds them, and a person's open invites, or the
// open invite named by its ID: the connector refuses them at once and ends their open
// connections, then their devices are deleted from the tailnet, or, if they still hold
// another of the owner's apps, lose only this app's tag. Each open group link a removed
// device joined with closes too.
func (d *daemon) revoke(ref, app string, byPerson bool) (revokeResult, error) {
	var res revokeResult
	d.sh.mu.Lock()
	idx, person, err := d.sh.st.matchGuests(ref, app, byPerson)
	if err != nil {
		d.sh.mu.Unlock()
		return res, err
	}
	// An invite named by its ID goes too, or a review invite would keep admitting devices,
	// the removed ones among them once they join again.
	named := d.sh.st.invite(ref)
	if byPerson || person != "" || named == nil || !named.open() || (app != "" && named.App != app) {
		named = nil
	}
	if len(idx) == 0 && named == nil && !slices.ContainsFunc(d.sh.st.Invites, func(inv Invite) bool {
		return person != "" && inv.Person == person && inv.open() && (app == "" || inv.App == app)
	}) {
		d.sh.mu.Unlock()
		return res, fmt.Errorf("no current guest matches %q; see `ovenlight guests`", ref)
	}
	// Removing a person, by name or ID, is final: their open invites go too.
	var canceled []Invite
	var devices []string
	if person != "" {
		canceled = d.sh.st.cancelInvitesOf(person, app)
	}
	if named != nil {
		named.State = inviteCanceled
		canceled = append(canceled, d.sh.st.counted(*named))
	}
	for _, inv := range canceled {
		devices = append(devices, d.sh.st.reachOf(inv)...)
	}
	for _, i := range idx {
		devices = append(devices, d.sh.st.Guests[i].DeviceID)
	}
	d.sh.st.removeGuests(idx, removedByOwner, d.sh.now())
	for _, i := range idx {
		res.Removed = append(res.Removed, d.sh.st.Guests[i])
	}
	res.Canceled = append(canceled, d.sh.st.closeRejoinable()...) // the group links they joined with
	// Someone taken off everything, or a device that was, leaves with every tag it has.
	all := app == "" && (person != "" || slices.ContainsFunc(res.Removed, func(g Guest) bool { return g.DeviceID == ref }))
	if all {
		d.sh.st.strip(devices, d.sh.now())
	}
	saveErr := d.sh.saveLocked()
	d.sh.mu.Unlock()
	if saveErr != nil {
		res.Errors = append(res.Errors, "removed, but saving that failed; a restart before the next successful save would bring them back: "+saveErr.Error())
	}
	for _, g := range res.Removed {
		if n := d.node(g.App); n != nil {
			n.dropGuest(g.DeviceID)
		}
		log.Printf("[%s] removed guest %s (%s)", g.App, g.Name, g.DeviceID)
	}
	d.sweepCopies()
	d.sweepPush(nil)
	d.pilot.pokeMailbox()
	var errs []string
	res.Deleted, res.Retagged, errs = d.followInTailnet(res.Canceled, devices, all)
	res.Errors = append(res.Errors, errs...)
	return res, nil
}

// followInTailnet brings the tailnet in line with a revoke or cancel already in force
// here: it deletes the canceled invites' keys, clearing KeyID in invs for each one
// deleted, and retags devices, with all down to what the records call for alone (see
// strayTags). What it can't change comes back worded for the owner.
func (d *daemon) followInTailnet(invs []Invite, devices []string, all bool) (deleted, retagged, errs []string) {
	api, err := d.api()
	if err != nil {
		return nil, nil, []string{"blocked on your computer, but can't change the devices in the tailnet: " + err.Error()}
	}
	ctx, cancel := apiContext()
	defer cancel()
	for i, inv := range invs {
		if inv.KeyID != "" && d.deleteInviteKey(ctx, api, inv, false) == nil {
			invs[i].KeyID = ""
		}
	}
	if all {
		deleted, retagged, errs = d.retagIn(ctx, api, devices, nil, false)
	} else {
		deleted, retagged, errs = d.retag(ctx, api, devices)
	}
	for i, e := range errs {
		errs[i] = "blocked on your computer, but " + e
	}
	return deleted, retagged, errs
}

// moveResult is a guest device moved to another person: the names it had and has, the
// new person's ID, and its records as they are now.
type moveResult struct {
	From   string   `json:"from"`
	To     string   `json:"to"`
	Person string   `json:"person"`
	Guests []Guest  `json:"guests"`
	Errors []string `json:"errors,omitempty"` // what went wrong after the move, as revoke's
}

// moveDevice puts a guest device under another person (see sharingState.moveDevice), then
// retags it for that person's open invites. Its open connections end, so each comes back
// under the new name. When it takes another person ID, the old person's Keep Warm copy of
// each of its apps goes, holding what the device opened, to be rebuilt at their next
// open, all but whether they opened its start page (see copies.Store.Forget), before the
// move is saved, so a crash between leaves the move undone and the copy gone, and one it
// can't delete undoes the move (errNotMoved); its phone's registrations follow
// (sweepPush), and the mailbox replaces what it held as the old person. The old name's
// invites given a fresh person lose the starters built as the old one, and the next round
// builds them again.
func (d *daemon) moveDevice(deviceID string, ref guestRef) (moveResult, error) {
	d.sh.mu.Lock()
	before := d.sh.st.clone()
	m, err := d.sh.st.moveDevice(deviceID, ref)
	if err != nil {
		d.sh.mu.Unlock()
		return moveResult{}, err
	}
	// Its requests end before Forget, under sh.mu: each one is tracked before it takes its
	// person under sh.mu (see ServeHTTP), so none taken as the old person records after
	// Forget (copies.Store.Record checks its context).
	for _, g := range m.Guests {
		if n := d.node(g.App); n != nil {
			n.dropGuest(deviceID)
		}
	}
	// Each app's store is reached by its folder, so a node that's down or being replaced
	// doesn't keep the old copy.
	old := Guest{Person: m.FromPerson}.UserID()
	if m.rekeyed() {
		for _, g := range m.Guests {
			if err := openCopies(d.root, d.stateDir, g.App).Forget(old); err != nil {
				d.sh.st = before
				d.sh.mu.Unlock()
				return moveResult{}, fmt.Errorf("%w: %s's Keep Warm paths for %s can't be deleted on this computer: %v", errNotMoved, m.FromName, g.App, err)
			}
		}
	}
	saveErr := d.sh.saveLocked()
	d.sh.mu.Unlock()
	g := m.Guests[0]
	res := moveResult{From: m.FromName, To: g.Name, Person: g.Person, Guests: m.Guests}
	if saveErr != nil {
		res.Errors = append(res.Errors, "moved, but saving that failed; a restart before the next successful save would undo it: "+saveErr.Error())
	}
	log.Printf("moved guest device %s (%s) from %s to %s", g.DeviceName, deviceID, res.From, res.To)
	for _, inv := range m.Rekeyed {
		openCopies(d.root, d.stateDir, inv.App).Keep(func(userID string) bool { return userID != starterMember(inv.ID) })
	}
	if m.rekeyed() {
		d.sweepCopies()
		d.sweepPush(nil)
	}
	// The round comes now, for a rename too, so no copy or starter built as the old person
	// waits for the next write to be replaced (see moved).
	d.pilot.pokeMailbox()
	api, err := d.api()
	if err != nil {
		res.Errors = append(res.Errors, "moved, but can't change the device in the tailnet: "+err.Error())
		return res, nil
	}
	ctx, cancel := apiContext()
	defer cancel()
	_, _, errs := d.retag(ctx, api, []string{deviceID})
	for _, e := range errs {
		log.Printf("moving guest device %s: %s", deviceID, e)
		res.Errors = append(res.Errors, "moved, but "+e)
	}
	return res, nil
}

// retag brings the devices' tags in line with the records, right after a change to them.
// It reads the tailnet's list for the tags each device has, since one that nothing on
// record explains stays (see strayTags).
func (d *daemon) retag(ctx context.Context, api controlAPI, devices []string) (deleted, retagged, errs []string) {
	if len(devices) == 0 {
		return nil, nil, nil
	}
	list, err := api.Devices(ctx)
	if err != nil {
		return nil, nil, []string{fmt.Sprintf("reading the tailnet's devices failed (retried every few minutes): %v", withAuthHint(err, d.configPath))}
	}
	return d.retagIn(ctx, api, devices, list, false)
}

// retagIn gives each guest device exactly the tags tagsFor names for it, or deletes it when
// that's none. The tags are worked out under tagMu right before they are written, so a
// slower caller can never leave a device with tags from an older state. list is the
// tailnet's devices, and fromSync is as for deleteInviteKey.
func (d *daemon) retagIn(ctx context.Context, api controlAPI, devices []string, list []tsapi.Device, fromSync bool) (deleted, retagged, errs []string) {
	d.tagMu.Lock()
	defer d.tagMu.Unlock()
	cfg := d.config()
	d.sh.mu.Lock()
	changes, strip := d.sh.st.changesFor(devices, list, cfg.unpublished), maps.Clone(d.sh.st.Strip)
	d.sh.mu.Unlock()
	deleted, retagged, errs = d.applyDeviceChanges(ctx, api, changes, fromSync)
	d.sh.mu.Lock()
	defer d.sh.mu.Unlock()
	if d.sh.st.stripped(slices.Concat(deleted, retagged), strip) {
		if err := d.sh.saveLocked(); err != nil {
			log.Printf("saving the guest records: %v", err) // the next sync does them again
		}
	}
	return deleted, retagged, errs
}

// applyDeviceChanges retags guest devices, or deletes the ones that hold no app. A device
// the API doesn't find counts as done only for the sync, as an invite's key does (see
// deleteInviteKey).
func (d *daemon) applyDeviceChanges(ctx context.Context, api controlAPI, changes []deviceChange, fromSync bool) (deleted, retagged, errs []string) {
	for _, c := range changes {
		if c.delete() {
			if err := api.DeleteDevice(ctx, c.DeviceID); err != nil && !(fromSync && tsapi.IsNotFound(err)) {
				errs = append(errs, d.deviceFailure(c.DeviceID, "deleting device "+c.DeviceID+" from the tailnet", err))
				continue
			}
			deleted = append(deleted, c.DeviceID)
			log.Printf("deleted guest device %s from the tailnet", c.DeviceID)
			continue
		}
		if err := api.SetDeviceTags(ctx, c.DeviceID, c.Tags); err != nil {
			if !(fromSync && tsapi.IsNotFound(err)) {
				errs = append(errs, d.deviceFailure(c.DeviceID, fmt.Sprintf("tagging device %s %s", c.DeviceID, strings.Join(c.Tags, ", ")), err))
			}
			continue
		}
		retagged = append(retagged, c.DeviceID)
		log.Printf("guest device %s now tagged %s", c.DeviceID, strings.Join(c.Tags, ", "))
	}
	return deleted, retagged, errs
}

// deviceFailure words a failed change to a guest device. One the API doesn't find may be
// gone already, or the credential may be another tailnet's.
func (d *daemon) deviceFailure(id, change string, err error) string {
	if tsapi.IsNotFound(err) {
		return fmt.Sprintf("device %s isn't in the tailnet your Tailscale API credential reaches. If the admin console still lists it under Machines, run `ovenlight auth set` on your computer with a credential for the tailnet it's in", id)
	}
	return fmt.Sprintf("%s failed (retried every few minutes): %v", change, withAuthHint(err, d.configPath))
}

// retireUnpublished ends sharing for the apps the loaded config says were unpublished (see
// sharingState.retireUnpublished) and reports whether it changed anything. The sync's
// reconcile and spent keys then take the guest tags off devices and delete the keys.
func (d *daemon) retireUnpublished() bool {
	d.mu.Lock()
	cfg, loaded := d.cfg, d.loaded
	d.mu.Unlock()
	if !loaded {
		return false
	}
	d.sh.mu.Lock()
	defer d.sh.mu.Unlock()
	canceled, removed := d.sh.st.retireUnpublished(cfg.unpublished, d.sh.now())
	if len(canceled)+len(removed) == 0 {
		return false
	}
	if err := d.sh.saveLocked(); err != nil {
		log.Printf("saving the guests of unpublished apps: %v", err)
	}
	for _, inv := range canceled {
		log.Printf("[%s] unpublished: invite %s for %q canceled", inv.App, inv.ID, inv.To)
	}
	for _, g := range removed {
		log.Printf("[%s] unpublished: removed guest %s (%s)", g.App, g.Name, g.DeviceID)
	}
	return true
}

// ---------- shareable app nodes ----------

// makeShareable turns an app's node into a tagged app node: it mints a tagged key,
// deletes the old user-owned device (freeing its name), and logs a fresh node in with
// the key under the same name.
func (d *daemon) makeShareable(slug string) (string, error) {
	d.opMu.Lock()
	defer d.opMu.Unlock()
	cfg := d.config()
	app, ok := cfg.Find(slug)
	if !ok || !app.Shareable {
		return "", fmt.Errorf("%q isn't a shareable app in the config", slug)
	}
	n := d.node(slug)
	if n == nil {
		return "", fmt.Errorf("no node is running for %q", slug)
	}
	if n.taggedLoginPending() {
		// Its first login is already under way with a tagged key. A node that ran and
		// then lost its login, or whose key expired first, is keyed again below.
		return waitTagged(n, app, d.stopping())
	}
	if nodeLoggedIn(n.dir) {
		if err := waitSettled(n, app, d.stopping()); err != nil {
			return "", err
		}
	}
	if n.isTagged(policy.AppTag(slug)) {
		return fmt.Sprintf("%s is already a shareable app node (%s)", app.Name, policy.AppTag(slug)), nil
	}
	api, err := d.api()
	if err != nil {
		return "", err
	}
	ctx, cancel := d.opContext(2*time.Minute, nil)
	defer cancel()
	key, err := newAppKey(ctx, api, slug, []string{policy.AppTag(slug)})
	if err != nil {
		return "", fmt.Errorf("couldn't create a tagged key: %w", withAuthHint(err, d.configPath))
	}
	if old := n.deviceID(); old != "" {
		if err := api.DeleteDevice(ctx, old); err != nil && !tsapi.IsNotFound(err) {
			d.dropKey(api, slug, key.ID)
			if ctx.Err() != nil { // the stop or the bound cut the call off, which may have landed
				return "", fmt.Errorf("couldn't tell whether the old node left the tailnet: %w; once the connector runs, run `%s` again", err, reshareCommand(slug))
			}
			return "", fmt.Errorf("couldn't remove the old node from the tailnet, nothing changed: %w", err)
		}
		log.Printf("[%s] deleted the untagged node %s to make it shareable", slug, old)
	}
	d.mu.Lock()
	delete(d.nodes, slug)
	d.mu.Unlock()
	n.close()
	n.dropUnusedKey() // an untagged first-login key it never used
	err = clearNodeState(d.root, slug)
	d.mu.Lock()
	d.setPersonLocked(slug, nodeLogin(n.dir)) // none, once its login is gone
	d.mu.Unlock()
	if err != nil {
		d.noteFailed(slug)
		d.dropKey(api, slug, key.ID) // the tagged key above, never used
		return "", fmt.Errorf("couldn't fully clear the old login in %s, so the app is stopped and isn't shareable yet (%w). Nothing outside the connector's state folder was deleted. If %s or the nodes folder holding it is a link or junction, replace it with a real folder, then try again.", n.dir, err, n.dir)
	}
	nn := newAppNode(app, d.stateDir, d.root, d.dev, d)
	nn.setOwner(cfg.Owner)
	nn.authKey, nn.keyID, nn.keyMinted = key.Key, key.ID, time.Now()
	if err := nn.start(); err != nil {
		d.noteFailed(slug)
		nn.dropUnusedKey()
		return "", fmt.Errorf("the new node didn't start: %w", err)
	}
	d.mu.Lock()
	d.nodes[slug] = nn
	d.mu.Unlock()
	return waitTagged(nn, app, d.stopping())
}

const tagWait = 90 * time.Second

// settleWait bounds waitSettled, well within the three minutes publish waits in all.
const settleWait = 30 * time.Second

// waitSettled waits for a node started from saved state to run or to need a login.
// Before its first network map it knows neither its tags nor its device ID, so replacing
// it then would wipe a tagged node's state, or keep its device holding the name.
func waitSettled(n *appNode, app App, stop <-chan struct{}) error {
	deadline := time.Now().Add(settleWait)
	for time.Now().Before(deadline) {
		if b := n.status().Backend; b == "Running" || b == "NeedsLogin" {
			return nil
		}
		select {
		case <-stop:
			return fmt.Errorf("the connector stopped before %s's node came up; once it runs again, run `%s` again", app.Name, reshareCommand(app.Slug))
		case <-time.After(500 * time.Millisecond):
		}
	}
	return fmt.Errorf("%s's node hasn't come up within %s, so Ovenlight left it as it is; see `ovenlight status`", app.Name, humanDuration(settleWait))
}

// waitTagged waits for a node logging in with a tagged key to be up.
func waitTagged(n *appNode, app App, stop <-chan struct{}) (string, error) {
	deadline := time.Now().Add(tagWait)
	for time.Now().Before(deadline) {
		st := n.status()
		if slices.Contains(st.Tags, policy.AppTag(app.Slug)) && st.Backend == "Running" && st.DNSName != "" {
			if st.State == "locked-out" { // publish says how to sign it
				return fmt.Sprintf("%s's new shareable app node (%s) waits to be signed before anyone can reach it", app.Name, policy.AppTag(app.Slug)), nil
			}
			return fmt.Sprintf("%s runs as a shareable app node (%s) at https://%s/", app.Name, policy.AppTag(app.Slug), st.DNSName), nil
		}
		if loginRefused(st) {
			return "", fmt.Errorf("%s. %s", refusedText(app.Name, st.LoginErr), refusedFix(app.Slug))
		}
		select {
		case <-stop:
			return "", fmt.Errorf("the connector stopped before %s's tagged node came up; once it runs again, run `ovenlight publish --slug %s --shareable` again", app.Name, app.Slug)
		case <-time.After(500 * time.Millisecond):
		}
	}
	return "", fmt.Errorf("the tagged node for %s hasn't come up within %s; see `ovenlight status`", app.Name, humanDuration(tagWait))
}

// ---------- health and sync ----------

// health lists what each app node sees, for setup-sharing's check after a policy change.
func (d *daemon) health() map[string][]peerInfo {
	out := map[string][]peerInfo{}
	for _, n := range d.snapshot() {
		ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		peers, err := n.peers(ctx)
		cancel()
		if err == nil {
			if peers == nil {
				peers = []peerInfo{}
			}
			out[n.App().Slug] = peers
		}
	}
	return out
}

func (d *daemon) syncLoop() {
	time.Sleep(15 * time.Second) // let the nodes come up first
	d.syncOnce()
	close(d.synced)
	for {
		// Go's timers stop while the computer sleeps, and the wall clock doesn't, so the
		// first sync after a wake comes within seconds: until then a phone deleted from the
		// tailnet meanwhile still gets pushes.
		for start := time.Now(); time.Since(start) < reconcileEvery && time.Now().Round(0).Sub(start.Round(0)) < reconcileEvery; {
			time.Sleep(15 * time.Second)
		}
		d.syncOnce()
	}
}

// syncOnce reconciles the guest records with the tailnet's device list, one sync at a
// time: the loop, a reload and the control command each call it.
func (d *daemon) syncOnce() string {
	d.syncMu.Lock()
	defer d.syncMu.Unlock()
	// Records an unpublished app gained after its reload (an invite minted meanwhile) go
	// here; the reconcile and spent keys below take care of their devices and keys.
	d.retireUnpublished()
	// Before the API, which may fail for days with an expired credential.
	if err := d.sh.saveUnsaved(); err != nil {
		log.Printf("guest sync: saving the guest records: %v", err)
	}
	// The copies age whatever the API does: every sync sweeps them, last, so the copies of
	// guests its reconcile removes go too.
	defer d.sweepCopies()
	// No credential isn't a failed sync: status says there is none, and a fresh install
	// has none until sharing is set up. A sync that stops short still sweeps, for the owner
	// devices the app nodes' maps let go (see leftMaps).
	setErr := func(err error) string {
		d.sweepPush(nil)
		msg := withAuthHint(err, d.configPath).Error()
		none, kept := errors.Is(err, tsapi.ErrNoCredentials), msg
		if none {
			kept = ""
		}
		d.sh.mu.Lock()
		first := d.sh.syncErr != kept
		d.sh.syncErr = kept
		d.sh.mu.Unlock()
		if first && !none {
			log.Printf("guest sync: %s", msg)
		}
		return msg
	}
	api, err := d.api()
	if err != nil {
		d.sh.mu.Lock()
		d.sh.tokenExpires = time.Time{} // no token, or none that can be used
		d.sh.mu.Unlock()
		return setErr(err)
	}
	ctx, cancel := apiContext()
	defer cancel()
	d.sh.mu.Lock()
	fetched := d.sh.now()
	d.sh.mu.Unlock()
	devices, err := api.Devices(ctx)
	if err != nil {
		return setErr(err)
	}
	d.noteTokenExpiry(ctx, api)
	if len(devices) == 0 {
		return setErr(errors.New("the tailnet's device list came back empty; not trusting it"))
	}
	d.mu.Lock()
	cfg, loaded := d.cfg, d.loaded
	d.mu.Unlock()
	// The list speaks only for the apps whose node it holds (see reconcile), counting only
	// the nodes anchorNodes picks. If it holds none of them, the credential may be another
	// tailnet's, whose 404s would count spent invite keys as deleted, so the sync stops,
	// unless a loaded config lists no apps to check.
	var nodes []NodeStatus
	for _, n := range d.snapshot() {
		nodes = append(nodes, n.status())
	}
	anchors, what := anchorNodes(nodes)
	var checked []string
	for _, st := range anchors {
		if slices.ContainsFunc(devices, func(dev tsapi.Device) bool { return dev.NodeID == st.DeviceID }) {
			checked = append(checked, st.Slug)
		}
	}
	if len(anchors) > 0 && len(checked) == 0 {
		return setErr(fmt.Errorf("the tailnet's device list has none of this computer's %s; is the Tailscale API credential for another tailnet?", what))
	}
	if len(anchors) == 0 && (len(cfg.Apps) > 0 || !loaded) {
		return setErr(fmt.Errorf("this computer's %s aren't connected yet; the guest sync waits for them", what))
	}
	d.sh.mu.Lock()
	res := d.sh.st.reconcile(devices, checked, fetched, cfg.unpublished)
	d.sh.unclaimed, d.sh.tagged, d.sh.lastSync, d.sh.syncErr = res.Unclaimed, &res.Tagged, time.Now(), ""
	// The list speaks for the apps whose node it holds: each device it holds with one's guest
	// tag is vouched for as that app's guest, and lacked as each other's.
	inList, freed := map[[2]string]bool{}, false
	for _, dev := range devices {
		for _, slug := range checked {
			if slices.Contains(dev.Tags, policy.GuestTag(slug)) {
				inList[[2]string{slug, dev.NodeID}] = true
				freed = d.sh.vouchLocked(fetched, slug, dev.NodeID) || freed
			}
		}
	}
	for key := range d.sh.vouched {
		if !inList[key] && slices.Contains(checked, key[0]) {
			if d.sh.lacked == nil {
				d.sh.lacked = map[[2]string]time.Time{}
			}
			d.sh.lacked[key] = fetched
		}
	}
	var unkeyed []Invite
	for _, inv := range d.sh.st.Invites {
		if inv.Signed && inv.open() && inv.KeyID != "" && !d.sh.keyed[inv.ID] {
			unkeyed = append(unkeyed, inv)
		}
	}
	var saveErr error
	if res.changed() {
		saveErr = d.sh.saveLocked()
	}
	spent := d.sh.st.spentKeys()
	d.sh.mu.Unlock()
	if freed {
		d.pilot.pokeMailbox()
	}
	if saveErr != nil {
		log.Printf("guest sync: saving: %v", saveErr)
	}
	for _, r := range res.Removed {
		log.Printf("guest sync: %s is gone from the tailnet; removed", r)
	}
	for _, e := range res.Expired {
		log.Printf("guest sync: invite %s expired unused", e)
	}
	for _, e := range res.Leaked {
		log.Printf("guest sync: canceled group link %s", e)
	}
	d.dropRemovedGuests()
	// A device the list doesn't hold no longer reaches the apps whose node it holds, as an
	// owner's lost phone deleted in the admin console: its registrations go, but for one
	// made since the list came. As with guests (see missed), one list may be incomplete, so
	// they go on a list fetched relistAfter or more after the first in a row that lacks the
	// device, and a device that reappears is kept. The note is its own, not missed: it spans every registered device,
	// owner phones included, by the apps whose node the list holds.
	listed := func(id string) bool {
		return id != "" && slices.ContainsFunc(devices, func(dev tsapi.Device) bool { return dev.NodeID == id })
	}
	held := map[string]bool{}
	for _, st := range nodes {
		held[st.Slug] = listed(st.DeviceID)
	}
	d.sh.mu.Lock()
	before := d.sh.pushMissed
	d.sh.mu.Unlock()
	missed := map[[2]string]time.Time{}
	d.sweepPush(func(reg push.Registration) bool {
		if !held[reg.App] || listed(reg.Device) || reg.Updated.After(fetched) {
			return true
		}
		key := [2]string{reg.App, reg.Device}
		first, seen := before[key]
		if seen && fetched.Sub(first) >= relistAfter {
			return false
		}
		missed[key] = cmp.Or(first, fetched)
		return true
	})
	d.sh.mu.Lock()
	d.sh.pushMissed = missed
	d.sh.mu.Unlock()
	_, _, errs := d.retagIn(ctx, api, res.Devices, devices, true)
	for _, e := range errs {
		log.Printf("guest sync: %s", e)
	}
	for _, inv := range spent {
		d.deleteInviteKey(ctx, api, inv, true)
	}
	for _, inv := range unkeyed {
		if k, err := api.Key(ctx, inv.KeyID); err == nil && !k.Invalid && k.Revoked.IsZero() && (k.Expires.IsZero() || k.Expires.After(time.Now())) {
			d.sh.mu.Lock()
			d.sh.keyLocked(inv.ID)
			d.sh.mu.Unlock()
			d.pilot.pokeMailbox() // its starter
		}
	}
	// A rule the owner adds later may let guest devices reach more than their apps, as
	// anyone holding an invite's key could join with a stock client: checked on the first
	// sync, then hourly, while an app is shareable (so a new invite could add a guest) or a
	// guest device or a key that may still join is in the tailnet. A failed read is tried
	// again at the next sync.
	d.sh.mu.Lock()
	tags := d.sh.st.prospectiveTags(cfg)
	due := d.sh.policyRead.IsZero() || d.sh.policyErr != "" || d.sh.now().Sub(d.sh.policyRead) >= policyEvery
	d.sh.mu.Unlock()
	guests := len(tags) > 0 || slices.ContainsFunc(devices, func(dev tsapi.Device) bool { return slices.ContainsFunc(dev.Tags, policy.IsGuestTag) })
	switch {
	case !guests:
		d.notePolicy(policyFindings{}, nil, time.Time{})
	case due:
		d.checkPolicy(ctx, api, &cfg, policyDevices(devices), tags)
	}
	return fmt.Sprintf("synced with %d devices: %d guests removed, %d invites expired, %d unclaimed",
		len(devices), len(res.Removed), len(res.Expired), len(res.Unclaimed))
}

// noteTokenExpiry records when the API access token expires, for status and doctor. It
// is read off the token's own entry in the key list, so a token stored by an earlier
// connector is covered too; Headscale's development API has none.
func (d *daemon) noteTokenExpiry(ctx context.Context, api controlAPI) {
	c, ok := api.(interface {
		TokenExpires(context.Context) (time.Time, error)
	})
	if !ok {
		return
	}
	expires, err := c.TokenExpires(ctx)
	if err != nil { // the next sync tries again; until then the last answer stands
		return
	}
	d.sh.mu.Lock()
	d.sh.tokenExpires = expires
	d.sh.mu.Unlock()
}

// anchorNodes picks, from the app nodes that know their ID, those a device list must hold
// one of for the guest sync to trust it, and says what they are. Only a shareable app's
// node, tagged as its app's, is sure to be in the tailnet its guests and invite keys are
// in: an unshared app's node may have signed in to another. While no app is shareable,
// every node counts, so the sync still deletes the devices of guests whose app was
// unpublished.
func anchorNodes(apps []NodeStatus) (anchors []NodeStatus, what string) {
	shared := slices.ContainsFunc(apps, func(st NodeStatus) bool { return st.Shareable })
	for _, st := range apps {
		if st.DeviceID != "" && (!shared || slices.Contains(st.Tags, policy.AppTag(st.Slug))) {
			anchors = append(anchors, st)
		}
	}
	if shared {
		return anchors, "shareable apps"
	}
	return anchors, "apps"
}

// policyReader is the part of the API checkPolicy reads, which Headscale has none of.
type policyReader interface {
	GetPolicy(ctx context.Context) (tsapi.Policy, error)
}

// checkPolicy reads the tailnet policy and judges it (see judgePolicy), noting the answer
// for status, guests and the admin API.
func (d *daemon) checkPolicy(ctx context.Context, api controlAPI, cfg *Config, devices []policy.Device, tags []string) (policyFindings, error) {
	pr, ok := api.(policyReader)
	if !ok {
		return policyFindings{}, nil
	}
	fetched := d.sh.now()
	live, err := pr.GetPolicy(ctx)
	var found policyFindings
	if err == nil {
		found, err = judgePolicy(live.Body, devices, tags, cfg)
	}
	d.notePolicy(found, err, fetched)
	return found, err
}

// notePolicy keeps a policy check's answer and logs each change. fetched is when the
// policy was read, zero when nothing was checked for lack of guests, and an answer older
// than the one held is ignored. A policy it couldn't read or parse says nothing either way,
// so what was found last stays, and the next sync reads it again. Without guests nothing is
// checked, and the next sync with guests checks at once.
func (d *daemon) notePolicy(found policyFindings, err error, fetched time.Time) {
	d.sh.mu.Lock()
	defer d.sh.mu.Unlock()
	if !fetched.IsZero() && fetched.Before(d.sh.policyRead) {
		return
	}
	d.sh.policyRead = fetched
	if err != nil {
		if msg := withAuthHint(err, d.configPath).Error(); msg != d.sh.policyErr {
			d.sh.policyErr = msg
			log.Printf("policy check: couldn't read the tailnet policy: %s", msg)
		}
		return
	}
	was := d.sh.policyRisks
	d.sh.policyRisks, d.sh.policyErr = found, ""
	switch {
	case len(found.risks) > 0 && !slices.Equal(found.risks, was.risks):
		log.Printf("policy check: %s", exposureWarning(found.risks))
	case len(found.risks) == 0 && len(was.risks) > 0 && !fetched.IsZero(): // not when nothing was checked
		log.Printf("policy check: the tailnet policy keeps guest devices to their apps again")
	}
	switch {
	case len(found.lost) > 0 && !slices.Equal(found.lost, was.lost):
		log.Printf("policy check: %s", lostRules(found.lost))
	case len(found.lost) == 0 && len(was.lost) > 0 && !fetched.IsZero():
		log.Printf("policy check: the tailnet policy has Ovenlight's rules for every shareable app again")
	}
}

// phonePolicyWarning is the admin API's exposureWarning, short enough for a phone to show.
const phonePolicyWarning = "Your tailnet policy lets guest devices reach more than their apps: run ovenlight doctor on your computer to see what to change."

// policyFix is the manual edit that keeps guest devices to their apps again, for the risks
// policy.GuestExposure found, naming the open links anyone holding them can join with. A
// policy with no rules has one way out: revoking the guests can't clear it while an app is
// shareable, since the check counts that app's next guests (prospectiveTags). invitee
// prints who each link is for, fencing it where agents read it. With invitee nil, the fix
// leaves the links to doctor, which lists them fenced.
func policyFix(st *sharingState, risks []string, invitee func(Invite) string) string {
	fix := "In the Tailscale admin console (Access controls), make the change each finding names. "
	if slices.ContainsFunc(risks, func(r string) bool { return strings.HasSuffix(r, policy.WildcardFix) }) {
		fix += "For a rule that lets everything reach everything, run `ovenlight setup-sharing` instead, which narrows it. "
	}
	if slices.Contains(risks, policy.NoRulesReason) {
		fix = "In the Tailscale admin console (Access controls), add the rule a new tailnet starts with, " + policy.AllowAllGrant +
			", and run `ovenlight setup-sharing`, which narrows it so your devices still reach each other and the people you share devices with keep their access, while guest devices get none of it. "
		if len(risks) > 1 {
			fix += "Make the change each other finding names. "
		}
	}
	fix += "Then remove the guest devices `ovenlight guests` lists as never having claimed an invite (Machines in the admin console)."
	open := st.openLinks()
	if len(open) > 0 && invitee == nil {
		return fix + " Anyone holding one of your open links can still join: run `ovenlight doctor` to see which links are open, and cancel any whose holders you don't all know (`ovenlight share --cancel <id>`)."
	}
	var links []string
	for _, inv := range open {
		kind := "review invite"
		if inv.Group {
			kind = "group link"
		}
		links = append(links, fmt.Sprintf("%s %s (%s)", kind, inv.ID, invitee(inv)))
	}
	if len(links) > 0 {
		fix += " Anyone holding these open links can still join: " + strings.Join(links, ", ") +
			". Cancel any whose holders you don't all know (`ovenlight share --cancel <id>`)."
	}
	return fix
}

// dropRemovedGuests ends open connections of guests who are no longer admitted.
func (d *daemon) dropRemovedGuests() {
	d.sh.mu.Lock()
	var removed []Guest
	for _, g := range d.sh.st.Guests {
		if !g.Active() && d.sh.st.activeGuest(g.DeviceID, g.App) == nil {
			removed = append(removed, g)
		}
	}
	d.sh.mu.Unlock()
	for _, g := range removed {
		if n := d.node(g.App); n != nil {
			n.dropGuest(g.DeviceID)
		}
	}
}
