package main

import (
	"encoding/json"
	"flag"
	"fmt"
	"hash/fnv"
	"io"
	"log"
	"math/rand/v2"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/snowy-ghost/ovenlight/connector/internal/policy"
	"tailscale.com/ipn/ipnstate"
	"tailscale.com/tailcfg"
	tsviews "tailscale.com/types/views"
)

// signedInAs is the status of n's node signed in as who, with its network map.
func signedInAs(n *appNode, who string) *ipnstate.Status {
	h := fnv.New32a()
	h.Write([]byte(who))
	id := tailcfg.UserID(h.Sum32()) + 1
	slug := n.App().Slug
	return &ipnstate.Status{BackendState: "Running",
		Self: &ipnstate.PeerStatus{ID: tailcfg.StableNodeID("n" + slug), DNSName: slug + ".tail1.ts.net.", UserID: id, InNetworkMap: true},
		User: map[tailcfg.UserID]tailcfg.UserProfile{id: {LoginName: who, DisplayName: who}}}
}

// signedOut is the status of n's node signed out with no network map, as tsnet reports a
// node that restarts with an expired key: Self names no user.
func signedOut(n *appNode) *ipnstate.Status {
	return &ipnstate.Status{BackendState: "NeedsLogin", Self: &ipnstate.PeerStatus{ID: tailcfg.StableNodeID("n" + n.App().Slug), Expired: true}}
}

// saveLogin writes the login tsnet saves for a node signed in as who, "" for none.
func saveLogin(t testing.TB, stateDir, slug, who string) {
	t.Helper()
	dir := nodeDir(stateDir, slug)
	if who == "" {
		if err := os.RemoveAll(dir); err != nil {
			t.Fatal(err)
		}
		return
	}
	profiles, _ := json.Marshal(map[string]nodeProfile{"p1": {NodeID: "n" + slug, Key: "profile-p1", UserProfile: struct{ LoginName string }{who}}})
	state, _ := json.Marshal(map[string][]byte{"_profiles": profiles, "_current-profile": []byte("profile-p1")})
	if err := os.MkdirAll(dir, 0o700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(dir, "tailscaled.state"), state, 0o600); err != nil {
		t.Fatal(err)
	}
}

// With no owner recorded, the owner's node that comes back signed out, its status naming
// no one, still counts as the person its saved login names: a stray login on another app
// leaves the computer no one's, never the stray account's.
func TestASignedOutNodeStillCountsAsItsLogin(t *testing.T) {
	d, _, _ := pilotDaemon(t)
	addApp(d, App{Name: "Notes", Slug: "notes", Port: 4400})
	d.mu.Lock()
	d.cfg.Owner = ""
	d.mu.Unlock()
	coach, notes := d.nodes["coach"], d.nodes["notes"]
	stranger := Identity{Login: "stranger@evil.example", Name: "Eve", DeviceID: "nEve"}
	for n, who := range map[*appNode]string{coach: ownerID.Login, notes: stranger.Login} {
		n.setOwner("")
		saveLogin(t, d.stateDir, n.App().Slug, who)
		n.applyStatus(signedInAs(n, who))
	}
	d.pilot.setProof(signedTransaction(monthly, wireT0.Add(300*24*time.Hour)))
	if d.oneOwner().two == nil {
		t.Fatal("two people's nodes leave the computer an owner")
	}
	coach.applyStatus(signedOut(coach))
	if two := d.oneOwner().two; two == nil {
		t.Errorf("with the owner's node signed out, the computer is %+v's", d.oneOwner())
	}
	whoIsAs(notes, stranger)
	for _, call := range [][3]string{{"GET", "/v1/apps", ""}, {"GET", "/v1/feedback", ""}, {"GET", "/v1/pilot-light", ""}, {"PUT", "/v1/pilot-light/alerts", `{"on": false}`}} {
		rec := adminCall(notes, call[0], call[1], call[2])
		var refusal struct{ Code string }
		json.NewDecoder(rec.Body).Decode(&refusal)
		if rec.Code != http.StatusForbidden || refusal.Code != codeTwoOwners {
			t.Errorf("%s %s for the stray account: %d %s", call[0], call[1], rec.Code, refusal.Code)
		}
	}
}

var (
	ownerRuns  = flag.Int("owner-runs", 6, "TestOneOwnerInvariants: the runs, each from its own seed")
	ownerSteps = flag.Int("owner-steps", 120, "TestOneOwnerInvariants: the events in each run")
	ownerSeed  = flag.Uint64("owner-seed", 0, "TestOneOwnerInvariants: the first run's seed (0 for one from the clock)")
)

// ownerModel is what an owner run's apps went through, as Tailscale and the disk hold it:
// each app's saved login, which the last sign-in on its node wrote, and the person its
// running node's status last named, which may be another.
type ownerModel struct {
	recorded string            // the owner recorded in the config, if any
	saved    map[string]string // each app's saved login, "" for none or tagged
	status   map[string]string // the person each running node's status named, "" for tagged; none before it names one
	inConfig map[string]bool
}

// owner is who should own the computer: the recorded owner, or with none the one person
// behind the configured apps: each running node's status names, and any other's saved
// login, "" for no one.
func (m *ownerModel) owner() string {
	if m.recorded != "" {
		return m.recorded
	}
	one := ""
	for slug := range m.inConfig {
		login := m.saved[slug]
		if named, ok := m.status[slug]; ok {
			login = named
		}
		switch {
		case !m.inConfig[slug] || login == "":
		case one == "":
			one = login
		case !sameUser(one, login):
			return ""
		}
	}
	return one
}

// The one-owner rule over random runs of what apps and their nodes go through, with and
// without a recorded owner: a node signing in, as one person or another, with its device
// approved or not, or tagged; losing its network map, as when its key expires or its
// device is removed; failing to start; the connector restarting; an app unpublished, with
// or without its folder, and published again; a replaced node's late status; a running
// node's status naming someone other than its saved login. On every step
// nobody but the owner passes the admin API, Pilot Light's or feedback's owner check, and
// a lone owner who signed in is never refused. A failure names its seed: -owner-seed and
// -owner-runs 1 repeat it, and -owner-runs and -owner-steps make it a soak.
func TestOneOwnerInvariants(t *testing.T) {
	seed := *ownerSeed
	if seed == 0 {
		seed = uint64(time.Now().UnixNano())
	}
	log.SetOutput(io.Discard)
	t.Cleanup(func() { log.SetOutput(os.Stderr) })
	for run := range uint64(*ownerRuns) {
		ownerRun(t, seed+run, *ownerSteps)
		if t.Failed() {
			return
		}
	}
}

func ownerRun(t *testing.T, seed uint64, steps int) {
	rng := rand.New(rand.NewPCG(seed, 0))
	people := []Identity{ownerID, {Login: "sam@example.com", Name: "Sam", DeviceID: "nSam"}, {Login: "eve@evil.example", Name: "Eve", DeviceID: "nEve"}}
	d, _, _ := pilotDaemon(t)
	m := &ownerModel{saved: map[string]string{}, status: map[string]string{}, inConfig: map[string]bool{}}
	if rng.IntN(2) == 0 {
		m.recorded = ownerID.Login
	}
	slugs := []string{"coach", "notes", "diary"}[:2+rng.IntN(2)]
	d.mu.Lock()
	d.cfg = Config{Owner: m.recorded}
	d.nodes, d.failed, d.persons = map[string]*appNode{}, map[string]bool{}, nil
	d.mu.Unlock()
	var retired []*appNode // nodes replaced, whose status may still come in
	var events []string
	fail := func(format string, args ...any) {
		t.Helper()
		t.Fatalf("seed %d, step %d (owner recorded %q, want owner %q): %s\nevents:\n  %s", seed, len(events), m.recorded, m.owner(),
			fmt.Sprintf(format, args...), strings.Join(events[max(0, len(events)-20):], "\n  "))
	}
	// reload is what reload does to the config and the people behind its apps.
	reload := func() {
		d.mu.Lock()
		d.cfg.Apps = nil
		for _, slug := range slugs {
			if m.inConfig[slug] {
				d.cfg.Apps = append(d.cfg.Apps, App{Name: slug, Slug: slug, Port: 4400})
			}
		}
		cfg := d.cfg
		d.mu.Unlock()
		saved := savedPersons(d.stateDir, cfg.Apps)
		d.mu.Lock()
		for slug, n := range d.nodes {
			if !m.inConfig[slug] {
				delete(d.nodes, slug)
				delete(d.failed, slug)
				delete(m.status, slug)
				retired = append(retired, n)
			}
		}
		d.adoptPersonsLocked(saved)
		d.mu.Unlock()
	}
	signIn := func(n *appNode, who string, backend string) {
		slug := n.App().Slug
		saveLogin(t, d.stateDir, slug, who)
		m.saved[slug], m.status[slug] = who, who
		st := signedInAs(n, who)
		st.BackendState = backend
		n.applyStatus(st)
	}
	for range steps {
		slug := slugs[rng.IntN(len(slugs))]
		d.mu.Lock()
		n, failed := d.nodes[slug], d.failed[slug]
		d.mu.Unlock()
		who := people[rng.IntN(len(people))].Login
		var event string
		switch k := rng.IntN(13); {
		case !m.inConfig[slug]:
			event = "publish " + slug
			m.inConfig[slug] = true
			reload()
		case n == nil && !failed && k < 9:
			event = "start " + slug
			delete(m.status, slug)
			n = newAppNode(App{Name: slug, Slug: slug, Port: 4400}, d.stateDir, d.root, devOptions{}, d)
			n.setOwner(m.recorded)
			d.mu.Lock()
			d.nodes[slug] = n
			d.mu.Unlock()
		case n == nil && !failed:
			event = "fail to start " + slug
			d.mu.Lock()
			d.failed[slug] = true
			d.mu.Unlock()
		case n == nil:
			event = "retry " + slug
			d.mu.Lock()
			delete(d.failed, slug)
			d.mu.Unlock()
		case k < 3:
			event = "sign " + slug + " in as " + who
			signIn(n, who, "Running")
		case k == 3:
			event = "sign " + slug + " in as " + who + ", waiting for approval"
			signIn(n, who, "NeedsMachineAuth")
		case k == 4:
			event = "sign " + slug + " in with a tagged key"
			saveLogin(t, d.stateDir, slug, "tagged-devices")
			m.saved[slug], m.status[slug] = "", ""
			st := signedInAs(n, "tagged-devices")
			tags := tsviews.SliceOf([]string{policy.AppTag(slug)})
			st.Self.Tags = &tags
			n.applyStatus(st)
		case k == 5:
			event = slug + " loses its network map (key expired or device removed)"
			n.applyStatus(signedOut(n))
		case k == 6:
			event = slug + " starts with no network map yet"
			n.applyStatus(&ipnstate.Status{BackendState: "NoState", Self: &ipnstate.PeerStatus{}})
		case k == 7:
			event = "the connector restarts"
			d.mu.Lock()
			for _, n := range d.nodes {
				retired = append(retired, n)
			}
			d.nodes, d.failed, d.persons = map[string]*appNode{}, map[string]bool{}, nil
			d.mu.Unlock()
			m.status = map[string]string{}
			reload()
		case k == 8 && len(retired) > 0:
			old := retired[rng.IntN(len(retired))]
			event = "a replaced node for " + old.App().Slug + " names " + who
			old.applyStatus(signedInAs(old, who))
		case k == 9:
			event = "unpublish " + slug
			m.inConfig[slug] = false
			if rng.IntN(2) == 0 {
				event += ", deleting its folder"
				saveLogin(t, d.stateDir, slug, "")
				m.saved[slug] = ""
			}
			reload()
		case k == 10:
			event = slug + "'s status names " + who + ", its saved login unchanged"
			m.status[slug] = who
			n.applyStatus(signedInAs(n, who))
		default:
			event = slug + " runs on"
			n.applyStatus(&ipnstate.Status{BackendState: "Running"})
		}
		events = append(events, event)

		owner := m.owner()
		got := d.oneOwner()
		for _, p := range people {
			if got.is(p.Login) != (p.Login == owner) {
				fail("oneOwner %+v: is(%s) %v", got, p.Login, got.is(p.Login))
			}
		}
		for _, n := range d.snapshot() {
			st := n.status()
			for _, p := range people {
				whoIsAs(n, p)
				for _, path := range []string{"/v1/apps", "/v1/pilot-light"} {
					rec := adminCall(n, http.MethodGet, path, "")
					switch {
					case p.Login != owner && rec.Code == http.StatusOK:
						fail("%s passed the admin API through %s: %s %d", p.Login, st.Slug, path, rec.Code)
					case p.Login == owner && st.Backend == "Running" && st.DNSName != "" && (m.recorded != "" || sameUser(st.NodeUser, owner)) && rec.Code != http.StatusOK:
						fail("the one owner was refused through %s: %s %d %s", st.Slug, path, rec.Code, rec.Body)
					}
				}
			}
		}
	}
}
