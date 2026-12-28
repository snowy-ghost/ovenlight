package main

import (
	"cmp"
	"encoding/json"
	"errors"
	"fmt"
	"maps"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"time"

	"github.com/snowy-ghost/ovenlight/connector/internal/copies"
	"github.com/snowy-ghost/ovenlight/connector/internal/jsonfile"
	"github.com/snowy-ghost/ovenlight/connector/internal/policy"
	"github.com/snowy-ghost/ovenlight/connector/internal/push"
)

// onRecord counts who still has an app: the people with access to it, and its open
// invites, group links included.
type onRecord struct {
	People  int `json:"people"`
	Invites int `json:"invites"`
}

// onRecord is who still has the app with this slug, leaving out those an unpublish covers,
// whom the connector removes.
func (c *Config) onRecord(st *sharingState, slug string) (r onRecord) {
	people := map[string]bool{}
	for _, g := range st.Guests {
		if g.App == slug && g.Active() && !c.unpublished(slug, g.ClaimedAt) {
			people[cmp.Or(g.Person, g.DeviceID)] = true
		}
	}
	for _, inv := range slices.Concat(st.Invites, st.Groups) {
		if inv.App == slug && inv.open() && !c.unpublished(slug, inv.Created) {
			r.Invites++
		}
	}
	r.People = len(people)
	return r
}

// String is who still has the app, as in "2 guests and 1 open invite".
func (r onRecord) String() string {
	guests, invites := plural(r.People, "guest"), plural(r.Invites, "open invite")
	switch {
	case r.People == 0:
		return invites
	case r.Invites == 0:
		return guests
	}
	return guests + " and " + invites
}

// unlistedApp is an app published here that is neither listed nor unpublished, as after
// its config was lost, restored or edited: what it has stays, without access.
type unlistedApp struct {
	Slug string `json:"slug"`
	onRecord
	left leftSettings
}

// sharedUnlisted are the unlisted apps guests still have.
func (c *Config) sharedUnlisted(st *sharingState) map[string]unlistedApp {
	apps := map[string]unlistedApp{}
	add := func(slug string) {
		if _, listed := c.Find(slug); !listed {
			if r := c.onRecord(st, slug); r != (onRecord{}) {
				apps[slug] = unlistedApp{slug, r, c.left[slug]}
			}
		}
	}
	for _, g := range st.Guests {
		add(g.App)
	}
	for _, inv := range slices.Concat(st.Invites, st.Groups) {
		add(inv.App)
	}
	return apps
}

// unlistedApps are the unlisted apps in order: the shared ones, and those with a phone
// registered in regs, copies in stateDir or an entry beside the config. A node folder says
// nothing, since unpublishing an app of the owner's leaves it.
func (c *Config) unlistedApps(shared map[string]unlistedApp, regs []push.Registration, stateDir string) []unlistedApp {
	apps := maps.Clone(shared)
	add := func(slug string) {
		_, listed := c.Find(slug)
		if _, there := apps[slug]; !there && !listed && slugPattern.MatchString(slug) {
			apps[slug] = unlistedApp{Slug: slug, left: c.left[slug]}
		}
	}
	for _, reg := range regs {
		if !c.unpublished(reg.App, reg.Updated) {
			add(reg.App)
		}
	}
	dirs, _ := os.ReadDir(filepath.Join(stateDir, "copies"))
	for _, e := range dirs {
		if e.IsDir() && !c.unpublished(e.Name(), copies.MadeIn(copiesDir(stateDir, e.Name()))) {
			add(e.Name())
		}
	}
	for slug := range c.left {
		add(slug)
	}
	return slices.SortedFunc(maps.Values(apps), func(a, b unlistedApp) int { return strings.Compare(a.Slug, b.Slug) })
}

// unlistedIn is unlistedApps for a command, which reads the connector's files itself.
func (c *Config) unlistedIn(st *sharingState, stateDir string) []unlistedApp {
	return c.unlistedApps(c.sharedUnlisted(st), savedRegistrations(stateDir), stateDir)
}

// savedRegistrations are the phones registered in stateDir, none for a damaged file, which
// the connector puts aside as it starts.
func savedRegistrations(stateDir string) []push.Registration {
	var saved struct {
		Devices []push.Registration `json:"devices"`
	}
	if readBeside(filepath.Join(stateDir, "push.json"), &saved) != nil {
		return nil
	}
	return saved.Devices
}

func (u unlistedApp) check(p *paths) Check {
	c := Check{ID: "app-unlisted", App: u.Slug, Status: statusWarn, Actor: actorPerson}
	end := "take it out for good"
	switch {
	case u.People > 0:
		c.Message = fmt.Sprintf("%s still %s %s, but it isn't in your app list, so they can't open it", plural(u.People, "person"), hasHave(u.People), u.Slug)
		end = "remove them"
	case u.Invites > 0:
		c.Message = fmt.Sprintf("%s still has %s, but it isn't in your app list, so nobody can join it", u.Slug, plural(u.Invites, "open invite"))
		end = "cancel what is open"
	default:
		c.Message = u.Slug + " was published here, but it isn't in your app list, so it can't be opened"
	}
	run := ""
	if u.left.Run == "" {
		run = ", with --dir and --run as well if the connector started it"
	}
	c.Fix = fmt.Sprintf("To bring it back, run `%s` in a terminal%s. To %s, run ovenlight unpublish %s", u.publishCommand(p), run, end, u.Slug)
	return c
}

// publishCommand publishes the app again, with what the files beside the config still say
// of it filled in.
func (u unlistedApp) publishCommand(p *paths) string {
	kw := u.left.keepWarmEntry
	app := App{Name: kw.Name, Slug: u.Slug, Port: kw.Port, KeepWarm: kw.KeepWarm, KeepWarmDays: kw.Days, Run: u.left.Run, Dir: u.left.Dir}
	if app.Validate() == nil {
		return publishAgain(p, app)
	}
	cmd := republish(p, u.Slug) + " --name '<name>' --port <port>"
	if app.Run != "" {
		cmd += " --dir " + shellQuote(app.Dir) + " --run " + shellQuote(app.Run)
	}
	return cmd
}

func hasHave(n int) string {
	if n == 1 {
		return "has"
	}
	return "have"
}

// unlistedChecks is doctor's finding for each unlisted app.
func unlistedChecks(p *paths, cfg *Config) (checks []Check) {
	st, err := loadSharingState(sharingPath(p.state))
	if err != nil {
		return nil // the connector doesn't start on it, and says why
	}
	for _, u := range cfg.unlistedIn(&st, p.state) {
		checks = append(checks, u.check(p))
	}
	return checks
}

// taggedPrivateChecks is doctor's finding for each app the list calls private whose device
// still has its tag, as after a lost list and a plain publish: the connector lets in no
// guest of a private app, and its owner reaches a tagged device only by a rule that names it.
func taggedPrivateChecks(p *paths, cfg *Config, reply *controlReply) (checks []Check) {
	for _, app := range cfg.Apps {
		if app.Shareable || !deviceTagged(app.Slug, reply) {
			continue
		}
		back := ""
		if st, err := loadSharingState(sharingPath(p.state)); err == nil {
			if left := cfg.onRecord(&st, app.Slug); left != (onRecord{}) {
				back = ", which gives it back to the " + left.String() + " still on record"
			}
		}
		checks = append(checks, Check{ID: "app-private-tagged", App: app.Slug, Status: statusFail, Actor: actorPerson,
			Message: app.Name + "'s device is still set up for sharing, but your app list says the app is private, so guests can't open it, and you may not be able to either",
			Fix: fmt.Sprintf("To share it again, run `%s --shareable` in a terminal%s. To stop sharing it, run ovenlight unpublish %s, and then you can publish it again for yourself",
				publishAgain(p, app), back, app.Slug)})
	}
	return checks
}

// deviceTagged reports whether the app's device carries its tag, as a shareable app's does.
func deviceTagged(slug string, reply *controlReply) bool {
	st := nodeStatus(slug, reply)
	return st != nil && slices.Contains(st.Tags, policy.AppTag(slug))
}

// maybeShared reports whether an app the list doesn't call shareable may have a shared app's
// device: one with its tag now, or by its saved login while no tag shows, as with the
// connector stopped or Tailscale out of reach. A login that can't be read counts too.
// Accepted: a person's device tagged by hand since doesn't, as Ovenlight never gave it guests.
func maybeShared(stateDir, slug string) bool {
	reply, _ := callDaemon(stateDir, "status", 10*time.Second)
	if deviceTagged(slug, reply) {
		return true
	}
	dir := nodeDir(stateDir, slug)
	if loginUnread(dir) {
		return true
	}
	profiles, _ := nodeProfiles(dir)
	for _, p := range profiles {
		if p.UserProfile.LoginName == "tagged-devices" {
			return true
		}
	}
	return false
}

// loginUnread reports whether the node in dir may have logged in, but its state can't be
// read to say as whom. The state of one that never did reads fine and holds no profiles.
func loginUnread(dir string) bool {
	data, err := jsonfile.ReadFile(filepath.Join(dir, "tailscaled.state"))
	if errors.Is(err, os.ErrNotExist) {
		return false
	}
	var state map[string][]byte
	if err != nil || json.Unmarshal(data, &state) != nil {
		return true
	}
	saved, some := state["_profiles"]
	var profiles map[string]nodeProfile
	return some && json.Unmarshal(saved, &profiles) != nil
}

// stillOnRecord is who still has an app about to be published that isn't shared now. It is an
// error while the connector has yet to remove those an unpublish covers, since with the
// slug listed again it never would (see retireUnpublished).
func stillOnRecord(p *paths, cfg *Config, slug string) (onRecord, error) {
	st, err := loadSharingState(sharingPath(p.state))
	if err != nil {
		return onRecord{}, err
	}
	r := cfg.onRecord(&st, slug)
	if r != (&Config{}).onRecord(&st, slug) {
		return r, fmt.Errorf("the connector hasn't removed %s's earlier guests yet. Start it (or wait for it) and run this again", slug)
	}
	return r, nil
}

// publishAgainPrompt asks the owner before an app that isn't listed, or is listed as
// private, goes back to the people who still have it, as app. was is the name it had, when
// that is known.
func (r onRecord) publishAgainPrompt(app App, was string, listed bool) string {
	who := app.Slug
	if was != "" && was != app.Name {
		who += " (" + was + ")"
	}
	if listed {
		who += " is private in your app list, but it still has " + r.String()
	} else {
		who += " isn't in your app list, but it still has " + r.String()
	}
	if r.People == 0 {
		keep := "invite"
		if r.Invites > 1 {
			keep = "invites"
		}
		return fmt.Sprintf("%s. Type yes to publish it again as %s and keep the %s: ", who, app.Name, keep)
	}
	return fmt.Sprintf("%s. Type yes to publish it for them again as %s: ", who, app.Name)
}

func itThem(n int) string {
	if n == 1 {
		return "it"
	}
	return "them"
}

func (r onRecord) publishAgainRefusal(slug, command string) error {
	return fmt.Errorf("%s still has %s from before, so it can only be published again in a terminal: %s", slug, r, command)
}

// unpublishPrompt asks the owner before an unpublish that takes the app from its guests.
func (r onRecord) unpublishPrompt(name string) string {
	if r.People == 0 {
		return fmt.Sprintf("%s has %s. Unpublishing cancels %s. Type yes to unpublish: ", name, r, itThem(r.Invites))
	}
	each := "each needs"
	if r.People == 1 {
		each = "they need"
	}
	return fmt.Sprintf("%s has %s. Unpublishing removes them, and %s a new invite to come back. Type yes to unpublish: ", name, r, each)
}

// latestOnRecord is when the newest guest, invite or registration of the app began.
func latestOnRecord(st *sharingState, regs []push.Registration, slug string) (latest time.Time) {
	see := func(app string, at time.Time) {
		if app == slug && at.After(latest) {
			latest = at
		}
	}
	for _, g := range st.Guests {
		see(g.App, g.ClaimedAt)
	}
	for _, inv := range slices.Concat(st.Invites, st.Groups) {
		see(inv.App, inv.Created)
	}
	for _, reg := range regs {
		see(reg.App, reg.Updated)
	}
	return latest
}
