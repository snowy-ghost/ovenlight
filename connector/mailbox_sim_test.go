package main

import (
	"bytes"
	"cmp"
	"context"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"maps"
	"math/rand/v2"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"reflect"
	"slices"
	"strconv"
	"strings"
	"sync"
	"testing"
	"testing/cryptotest"
	"time"

	"github.com/snowy-ghost/ovenlight/connector/internal/copies"
	"github.com/snowy-ghost/ovenlight/connector/internal/jsonfile"
	"github.com/snowy-ghost/ovenlight/connector/internal/mailbox"
	"github.com/snowy-ghost/ovenlight/connector/internal/push"
	"github.com/snowy-ghost/ovenlight/connector/seal"
	"tailscale.com/ipn/ipnstate"
	"tailscale.com/tailcfg"
	"tailscale.com/types/key"
)

// TestMailboxSimulator drives the mailbox through random sequences of what happens around
// it, against the fake relay and state files that fail to save on command, and checks its
// invariants after every step and once failures stop (the redesign plan's "Invariants").
// OVENLIGHT_MAILBOX_SIM is how many sequences run (12, or 3 under -race), and
// OVENLIGHT_MAILBOX_SEED the first's seed. OVENLIGHT_MAILBOX_SLOW=1 has every sequence's
// uploads slow from its start (see forcedSlow).
func TestMailboxSimulator(t *testing.T) {
	runs, first := 12, int64(1)
	if raceBuild {
		runs = 3
	}
	if n, err := strconv.Atoi(os.Getenv("OVENLIGHT_MAILBOX_SIM")); err == nil {
		runs = n
	}
	if n, err := strconv.ParseInt(os.Getenv("OVENLIGHT_MAILBOX_SEED"), 10, 64); err == nil {
		first = n
	}
	for seed := first; seed < first+int64(runs); seed++ {
		t.Run(fmt.Sprint(seed), func(t *testing.T) {
			m := newSim(t, seed)
			// A quarter of the runs keep only a few writes for revocations past each relay
			// day's, so a day spent past them answers its next revocation 429 to the relay's
			// 00:00, a hold of every revocation to then (see keptSpent and roomHeld).
			if kr := rand.New(rand.NewPCG(uint64(seed), 13)); kr.IntN(4) == 0 {
				m.relay.mu.Lock()
				m.relay.keep = 1 + kr.IntN(8)
				m.relay.mu.Unlock()
				// Half of those refuse wakes while a day's revocations land in that room, so a
				// landed revocation's wake is still owed when the room runs out (see gate).
				m.nowake = rand.New(rand.NewPCG(uint64(seed), 14)).IntN(2) == 0
			}
			// Whether any round reached the cap, without which saturated credits no wait.
			defer func() {
				n := 0
				for _, r := range m.timed {
					if m.capped(r) {
						n++
					}
				}
				fmt.Printf("seed %d capped rounds: %d\n", seed, n)
			}()
			m.run()
			m.loseLists()
			m.loseCopies()
			m.loseRegistry()
		})
	}
}

// loseLists has the connector start, once a run has converged, without the app in its app
// list, then with config.json lost and another app published since, and then on a guest list
// from before one guest joined, with no removal on record for any, as after a file was lost
// or an older one put back. No phone that reached the app gets a removal for it, unless it
// had one already, as at an owner's old key (see kept), a guest removed meanwhile gets
// theirs, and once each list is back every copy goes on.
func (m *sim) loseLists() {
	lose := func(what, person string, change, putBack func()) {
		m.note("%s", what)
		change()
		m.restart(false, false)
		m.live(20 * time.Minute)
		if i := slices.IndexFunc(m.phones, func(p *simPhone) bool {
			return p.gone < 0 && p.person != "" && p.person != person && !m.isUnmapped(p)
		}); i >= 0 {
			p := m.phones[i]
			m.drop(p)
			m.live(20 * time.Minute)
			if man, ok := m.open(p); p.had && (!ok || man.Kind != mailbox.KindRemoved) {
				m.fail("%s was removed, but its slot holds %q", p.dev.DeviceID, man.Kind)
			}
		}
		m.note("it's put back")
		putBack()
		m.restart(false, false)
		m.haveWrites(len(m.phones))
		m.write("coach")
		m.live(3 * time.Hour)
		for _, p := range m.phones {
			if p.gone < 0 && m.named(p) && !m.current(p) {
				m.fail("%s doesn't have its copy again", p.dev.DeviceID)
			}
		}
	}
	apps := m.d.cfg.Apps
	setApps := func(apps []App) func() {
		return func() {
			m.d.mu.Lock()
			defer m.d.mu.Unlock()
			m.d.cfg.Apps = apps
		}
	}
	m.keepAllNotRemoved()
	lose("the app list lacks the app", "", setApps(nil), setApps(apps))
	was := m.d.cfg
	setConfig := func(cfg Config) {
		m.d.mu.Lock()
		defer m.d.mu.Unlock()
		m.d.cfg = cfg
	}
	lose("config.json is lost and another app is published", "", func() { setConfig(m.publishOnLostConfig(was)) }, func() { setConfig(was) })
	p := m.pick(true)
	if p == nil {
		return
	}
	var records []Guest
	lose("the guest list lacks "+p.dev.DeviceID, p.person, func() {
		m.d.sh.mu.Lock()
		defer m.d.sh.mu.Unlock()
		m.d.sh.st.Guests = slices.DeleteFunc(slices.Clone(m.d.sh.st.Guests), func(g Guest) bool {
			lost := g.DeviceID == p.dev.DeviceID
			if lost {
				records = append(records, g)
			}
			return lost
		})
	}, func() {
		m.d.sh.mu.Lock()
		defer m.d.sh.mu.Unlock()
		m.d.sh.st.Guests = append(m.d.sh.st.Guests, records...)
	})
}

// keepAllNotRemoved has scan fail on a removal sent from now on to a phone whose slot holds
// none yet, an empty slot included (see kept).
func (m *sim) keepAllNotRemoved() {
	for _, p := range m.phones {
		if man, ok := m.peek(p); !ok || man.Kind != mailbox.KindRemoved {
			m.kept[p.key] = true
		}
	}
}

// publishOnLostConfig is the app list once config.json, which held cfg, is lost and another
// app is published. The files beside it still have the app's Keep Warm setting.
func (m *sim) publishOnLostConfig(cfg Config) Config {
	path := filepath.Join(m.t.TempDir(), "config.json")
	err := cmp.Or(cfg.Save(path), os.Remove(path), UpdateConfig(path, func(c *Config) error {
		c.Upsert(App{Name: "Diary", Slug: "diary", Port: 4999})
		return nil
	}))
	now, loadErr := LoadConfig(path)
	if err := cmp.Or(err, loadErr); err != nil {
		m.t.Fatal(err)
	}
	if want, _ := cfg.Find("coach"); now.left["coach"].KeepWarm != want.KeepWarm {
		m.fail("the Keep Warm setting went with config.json: %+v", now.left)
	}
	return *now
}

// loseCopies has the connector start with the app's copies folder gone. No phone's copy
// goes for it (see checkSlots), and each is replaced once its person opens the app.
func (m *sim) loseCopies() {
	m.note("the copies folder is lost")
	m.d.node("coach").copies.Flush()
	m.clock.add(time.Minute)
	if err := os.RemoveAll(copiesDir(m.d.stateDir, "coach")); err != nil {
		m.t.Fatal(err)
	}
	m.pages.Lock()
	for _, p := range m.phones {
		m.wordless[m.personOf(p)] = true
	}
	m.pages.Unlock()
	m.restart(false, false)
	m.live(3 * time.Hour)
	check := func() {
		for _, p := range m.phones {
			if p.gone < 0 && m.named(p) && !m.current(p) {
				m.fail("%s doesn't have its copy", p.dev.DeviceID)
			}
		}
	}
	check()
	m.haveWrites(len(m.phones))
	for _, p := range m.phones {
		if p.gone < 0 {
			m.opens(p)
		}
	}
	m.write("coach")
	m.live(3 * time.Hour)
	check()
}

// loseRegistry has the connector start twice with push.json gone, then missing nothing.
// The owner's phones, none of which registers again meanwhile, keep their copies and take
// new ones (see kept), and a guest's keeps its copy until it registers again.
func (m *sim) loseRegistry() {
	m.again = nil
	m.losePush()
	due := m.again
	m.again = nil
	for range 2 {
		m.haveWrites(len(m.phones))
		m.write("coach")
		m.live(3 * time.Hour)
		for _, p := range m.phones {
			if m.kept[p.key] && p.gone < 0 && m.named(p) && !m.current(p) {
				m.fail("the owner's phone %s takes no copies since push.json was lost", p.dev.DeviceID)
			}
		}
		m.restart(false, false)
	}
	m.haveWrites(len(m.phones))
	for _, a := range due {
		m.registerAgain(a.p)
	}
	m.write("coach")
	m.live(3 * time.Hour)
	for _, p := range m.phones {
		if p.gone < 0 && m.named(p) && !m.current(p) {
			m.fail("%s doesn't have its copy again", p.dev.DeviceID)
		}
	}
}

// newSim is the simulator's sequence for seed, before its first step.
func newSim(t *testing.T, seed int64) *sim {
	// The seed replays the run: the phones' keys, and so their slots' names and order, come
	// from it too.
	cryptotest.SetGlobalRandom(t, uint64(seed))
	m := &sim{seed: seed, scene: newScene(t, keepWarmEveryone), keep: keepWarmEveryone, keepOffs: map[string]int64{}, marked: map[string]bool{}, rng: rand.New(rand.NewPCG(uint64(seed), 0)), orng: rand.New(rand.NewPCG(uint64(seed), 1)), nrng: rand.New(rand.NewPCG(uint64(seed), 2)), arng: rand.New(rand.NewPCG(uint64(seed), 3)), srng: rand.New(rand.NewPCG(uint64(seed), 4)), brng: rand.New(rand.NewPCG(uint64(seed), 5)), revived: map[string]bool{}, bodiless: map[string]int64{}, lacks: map[string]string{}, unseen: map[string]bool{}, uncopied: map[string]bool{}, wordless: map[string]bool{}, reopened: map[string]int{}, movedOut: map[string]int{}, waits: map[string]string{}, crng: rand.New(rand.NewPCG(uint64(seed), 6)), drng: rand.New(rand.NewPCG(uint64(seed), 7)), krng: rand.New(rand.NewPCG(uint64(seed), 8)), lrng: rand.New(rand.NewPCG(uint64(seed), 9)), frng: rand.New(rand.NewPCG(uint64(seed), 10)), tries: map[[32]byte]int64{}, grng: rand.New(rand.NewPCG(uint64(seed), 11)), wrng: rand.New(rand.NewPCG(uint64(seed), 12)), tailnet: map[string]bool{}, unmapped: map[string]bool{}, blink: map[string]bool{}, hidden: map[string]time.Time{}, lack: map[string]time.Time{}, absentFrom: map[string]int{}, heldAgain: map[string]int{}, moved: map[string]bool{}, holding: map[string]*simHeld{}, preLost: map[[32]byte]bool{}, changed: map[string]time.Time{}, since: map[string]int{}, prints: map[string]string{}, failing: map[string][]byte{}, denied: map[string]*simPhone{}, deniedHad: map[string]bool{}, called: map[string]uint64{}, regLost: map[string]bool{}, regUnsaved: map[string]bool{}, kept: map[string]bool{}, lost: map[string]bool{}, failed: map[string]bool{},
		copies: map[string][]time.Time{}, wakes: map[string][]time.Time{}, probed: map[time.Time]bool{}, slots: map[string]*simSlot{},
		holds: map[string]mailbox.RelayTime{}, reentries: map[time.Time]bool{}, ends: map[int]time.Time{}, holdGens: map[string]uint64{}, landings: map[string]uint64{}, probes: map[time.Time]int{}, probeIDs: map[int]bool{}, unsettled: map[string]bool{}, lasts: map[string]simLast{}, tried: map[string]simTry{}, unlearned: map[string]bool{}, dropped: map[string]int{}, renewed: map[time.Time]int{}, backAcross: map[time.Time]int{}, guessed: map[time.Time]int{}, newProof: map[int]bool{}, rebuildProbe: map[int]bool{}, wiped: map[time.Time]int{}, unanswered: map[time.Time]int{}, held: map[string]time.Time{}, starters: map[string]*starter{}, forgot: map[string]bool{}, gaps: map[string]bool{}, gapPuts: map[string]int{}, lostSeqs: map[string]int64{}, behind: map[string]simBehind{}, redropped: map[string]bool{}}
	// The relay's clock is the computer's, set back by back, and off by a skew of up to
	// 40 minutes either way. The day's writes run short enough that pacing decides.
	m.skew = time.Duration(m.rng.IntN(81)-40) * time.Minute
	// OVENLIGHT_MAILBOX_SLOW=1 has the uploads slow for the whole run, so capped rounds meet
	// everything else a run does. It is a scouting tool, off by default, and gates nothing.
	// Each body takes 150 to 270 seconds, one body of about 4 to 8 MiB on a link at the floor
	// rate: requestTimeout (internal/push) gives an 8 MiB body (copies.MaxBody) 276 seconds,
	// so no PUT that succeeds takes longer. The knob doesn't
	// bound a copy's sum, though. A copy holds at most copies.maxCopy, 32
	// MiB, so its bodies together take at most 1,024 seconds at the
	// floor plus requestTimeout's 20 a request, and the knob lets a copy of many bodies run past
	// that: its reds are leads to trace, not verdicts. A round reaches roundTimeout at its
	// third or fourth body. Off, the run draws nothing for it.
	if os.Getenv("OVENLIGHT_MAILBOX_SLOW") == "1" {
		m.forcedSlow = time.Duration(150+m.rng.IntN(121)) * time.Second
		m.slow = m.forcedSlow
	}
	m.relay.mu.Lock()
	m.relay.putHook, m.relay.date, m.relay.boot, m.relay.writes = m.put, m.relayNow, m.clock.sinceBoot, 30+m.rng.IntN(300)
	m.relay.indexHook = m.noteMarks
	m.relay.refuseFor, m.relay.refuseRead = m.gate(""), m.readBack
	m.relay.mu.Unlock()
	m.proof = m.proofNow()
	a := m.apps["coach"]
	a.mu.Lock()
	a.now, a.noCopy, a.refusedAt = m.clock.now, map[string]bool{}, map[string]time.Time{}
	a.opened = func(id string) bool {
		_, opened := m.asks(id, "/")
		return opened
	}
	a.mu.Unlock()
	srv := httptest.NewServer(m.serve(a))
	t.Cleanup(srv.Close)
	n := m.d.node("coach")
	n.lcStat = m.netmap
	app := n.App()
	app.Port = srv.Listener.Addr().(*net.TCPAddr).Port
	n.setApp(app)
	m.d.mu.Lock()
	for i := range m.d.cfg.Apps {
		if m.d.cfg.Apps[i].Slug == "coach" {
			m.d.cfg.Apps[i] = app
		}
	}
	m.d.mu.Unlock()
	// Half the runs keep the default limit, and the rest set one before the first round.
	if days := m.drawDays(); days != 0 {
		m.setDays(days)
	}
	return m
}

// drawDays draws a Keep Warm limit from its own stream: the default half the time, else 2
// to 30 days.
func (m *sim) drawDays() int {
	if m.wrng.IntN(2) == 0 {
		return 0
	}
	return keepWarmMinDays + m.wrng.IntN(keepWarmMaxDays-keepWarmMinDays+1)
}

// setDays sets the app's Keep Warm limit as the config's reload does, poking the mailbox.
// A round under way may seal the new limit as well as the one it began with.
func (m *sim) setDays(days int) {
	m.note("Keep Warm limit %d days", cmp.Or(days, keepWarmMaxDays))
	m.days = days
	m.relay.mu.Lock()
	m.plan.limits = append(m.plan.limits, m.maxAge())
	m.relay.mu.Unlock()
	m.keepWarmDays("coach", days)
}

// maxAge is the app's Keep Warm limit in seconds, as a copy's manifest carries it.
func (m *sim) maxAge() int64 { return int64(cmp.Or(m.days, keepWarmMaxDays)) * 24 * 60 * 60 }

// sealsLimit checks the Keep Warm limit of man, which goes up to the relay at name: a copy,
// or a starter with entries, carries a limit in force since the round began, and a
// revocation or an empty starter carries none, since a phone keeps nothing of it.
func (m *sim) sealsLimit(name string, man mailbox.Manifest) {
	m.relay.mu.Lock()
	limits := slices.Clone(m.plan.limits)
	m.relay.mu.Unlock()
	keeps := man.Kind == mailbox.KindCopy || man.Kind == mailbox.KindStarter && len(man.Entries) > 0
	switch {
	case keeps && !slices.Contains(limits, man.MaxAge):
		m.fail("%s: the %s with %d entries went up for %d seconds, though the app's limit since its round began is %v (limit)", name, man.Kind, len(man.Entries), man.MaxAge, limits)
	case !keeps && man.MaxAge != 0:
		m.fail("%s: the %s with %d entries went up for %d seconds, though a phone keeps nothing of it (limit)", name, man.Kind, len(man.Entries), man.MaxAge)
	}
}

// homePage is the start page a phone that starts elsewhere opens the app at (see register).
const homePage = "/home"

// serve is the app as the simulator serves it: copyApp, which refuses only /, but for
// homePage, which it answers m.refused 404, or no-store, while m.page says so, as copyApp
// does /. It follows what the copies store keeps of homePage for each person: a copy's ask
// for it answered tells it's kept, refused that it goes (see lacks), and a write has the
// next build ask everyone for what they opened again.
func (m *sim) serve(a *copyApp) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		id, user, copied := r.Header.Get("Ovenlight-User-Id"), r.Header.Get("Ovenlight-User"), r.Header.Get(copyHeader) != ""
		if !copied {
			m.pages.Lock()
			write := r.Method != http.MethodGet && r.Method != http.MethodHead && r.Method != http.MethodOptions && m.keep != keepWarmOff
			m.pages.Unlock()
			m.mu.Lock()
			now := m.clock.now()
			m.asked = append(m.asked, simAsked{real: now.Add(m.back), write: write})
			m.mu.Unlock()
		}
		m.pages.Lock()
		refused := user != "" && user == m.refused
		// Any request of theirs that reaches the app counts as an opening while Keep Warm
		// keeps them copies (recordForCopy), whatever the answer.
		if id != "" && !copied && (m.keep == keepWarmEveryone || m.keep == keepWarmOwner && !strings.HasPrefix(id, "guest:")) {
			delete(m.unseen, id)
			if _, ok := m.reopened[id]; !ok && m.uncopied[id] {
				m.reopened[id] = m.roundsRun
			}
		}
		// A build as them asks for /, and what it makes is the copy Saved finds from its end,
		// saved as it ends (copies.Store.build's Flush), or none when the app's answers end it
		// (see foundNone) or the app refuses a / they opened, which fails the build and keeps
		// the copy they had, none (copies.ErrNoStartPage).
		if id != "" && copied && r.URL.Path == "/" && !(refused && m.page == "/" && !m.soft) {
			delete(m.wordless, id)
			delete(m.uncopied, id)
			delete(m.reopened, id)
		}
		switch {
		case r.Method != http.MethodGet && r.Method != http.MethodHead && r.Method != http.MethodOptions:
			for id, why := range m.lacks {
				if why == "relearn" {
					delete(m.lacks, id)
				}
			}
		case r.URL.Path == homePage && refused && m.page == homePage:
			if copied {
				m.lacks[id] = "refused"
			}
			how := m.how
			m.pages.Unlock()
			if how == "refuses" {
				w.WriteHeader(http.StatusNotFound)
				return
			}
			w.Header().Set("Cache-Control", "no-store")
			a.ServeHTTP(w, r)
			return
		case r.URL.Path == homePage && copied:
			delete(m.lacks, id)
		case r.URL.Path == homePage && m.lacks[id] != "":
			m.lacks[id] = "relearn"
		}
		m.pages.Unlock()
		a.ServeHTTP(w, r)
	}
}

// simSoon is a slot stale and free as the pace began, its since then, its device's last
// build's end in real time, and the relay's clock as the pace's first round began, which
// mayCopy's write arm lets its copy go in (see wroteDue).
type simSoon struct {
	s               *simSlot
	since, last, at time.Time
}

// simAsked is a request from a person's page that reached the app, which may poke the
// mailbox (recordForCopy's pokeMailboxSoon), in real time, which the boot clock moves with
// (see due). write is whether it pokes for certain: one
// other than a GET, HEAD or OPTIONS while Keep Warm isn't off, all scene.write's, which
// fails its test on any answer but 200. The rest may be a first opening lately, which the
// simulator can't tell from one that isn't (copies.Store.Opened), so none counts as a
// write since a build, and each counts against the quiet minute (see wroteDue).
type simAsked struct {
	real  time.Time
	write bool
}

// lacksOf is why the copies store may hold no start page of p's for its person (see lacks).
func (m *sim) lacksOf(p *simPhone) string {
	if p.start == "/" {
		return ""
	}
	m.pages.Lock()
	defer m.pages.Unlock()
	return m.lacks[m.personOf(p)]
}

// unjudged is whether what p's slot is owed waits on more than the mailbox: the app refuses
// its person's / or answers it no-store, which holds their copy back (see refuseAs), but for
// a phone that starts elsewhere when that / is one they never opened, or the
// copies store may have forgotten the start page p opens the app at, until p opens it again
// and a write follows (see lacks).
func (m *sim) unjudged(p *simPhone) bool {
	why := m.lacksOf(p)
	return m.refused == p.name && m.page == "/" && !(m.soft && p.start != "/") || why == "forgot" || why == "relearn"
}

// sim is one sequence: the scene, what it did, and what it expects of each phone.
type sim struct {
	*scene
	seed int64
	rng  *rand.Rand
	// expected is one known false red, matched whole and taken once by fail in place of an
	// error; a second copy reds. Only
	// TestMailboxSimulatorAGuestsLongCopyWaitsBehindAnOwnersAcrossALedgerLoss sets it.
	expected string
	// The phones' side (see simHeld) draws from a stream of its own, so a seed's steps stay as they were.
	orng    *rand.Rand
	nrng    *rand.Rand           // the renames' stream (see rename), for the same reason
	arng    *rand.Rand           // and a phone's adding the app again at a new name (see readd)
	srng    *rand.Rand           // and the start page each phone opens the app at (see register)
	brng    *rand.Rand           // and a restore from a backup (see restoreRemoved)
	crng    *rand.Rand           // and the app node's map (see unmap, glitch and gap)
	drng    *rand.Rand           // and the whole state folder restored (see restoreFolder)
	krng    *rand.Rand           // and the computer's clock set hours off (see clockOff)
	lrng    *rand.Rand           // and an owner's phone lost while push.json can't be saved (see lostUnsaved)
	frng    *rand.Rand           // and a guest's slot whose every write is cut (see failingGuest)
	grng    *rand.Rand           // and the answers to the connector's reads of the box (see readBack), under relay.mu
	wrng    *rand.Rand           // and the app's Keep Warm limit (see drawDays)
	days    int                  // the app's Keep Warm limit in days, 0 for the default (App.KeepWarmDays)
	backup  *simBackup           // the state folder as it was just before the last removal
	revived map[string]bool      // the removed people a restore brought back, by person
	holding map[string]*simHeld  // by device and the name it holds the app at (see simPhone.at)
	names   []string             // the names the node has had, the first first, set under mu
	preLost map[[32]byte]bool    // the slot objects the relay held at a restart without the ledger
	until   time.Time            // the end of the last lost ledger's rebuild, as its ledger last said, zero until it says, under relay.mu
	changed map[string]time.Time // by device, when its access or its person's keep last changed, in real time
	since   map[string]int       // by device, the puts there were at the scan before the one that saw its last change (see took)
	scanned int                  // the puts there were at the last scan
	prints  map[string]string    // by device, its access and its person's keep as scan last saw them
	did     []string             // each step, for a failure's report
	failing map[string][]byte    // state files that can't be saved, each with what it held as last saved
	denied  map[string]*simPhone // by slot, the phones whose registration was answered with an error, as the simulator knew them
	mode    string               // the relay's failure: "", "down", "cut", "lose", "full", "spent" or "busy"
	keptAt  map[time.Time]int    // the relay's kept writes, by day, as "spent" last began
	nowake  bool                 // the relay refuses wakes from its day's first kept write until it turns a revocation back for the room (see gate)
	wakeNo  time.Time            // in real time, when it last refused one
	askable map[string]bool      // the slots owing a wake the hour allows as the last tick ended (see heldWakes)
	keep    string               // the app's Keep Warm
	refused string               // the user whose start page the app refuses or answers no-store, "" for none
	back    time.Duration        // how far the clock was set back in all: real time is the clock's plus this
	lost    map[string]bool      // devices deleted from the tailnet, which each guest sync finds
	// tailnet is the devices the tailnet holds, which the app node's map lists (see netmap),
	// under tmu: a phone's joins as it first registers, and leaves at its person's removal,
	// at lose and at unmap. The map leaves out blink's devices on the next sweep's read
	// alone (see glitch), and hidden's until a time, in real time (see gap).
	tailnet map[string]bool
	blink   map[string]bool
	hidden  map[string]time.Time
	tmu     sync.Mutex
	// unmapped is the guests' devices deleted in the admin console with no working API
	// credential, so no guest sync finds them (see unmap).
	unmapped map[string]bool
	// lack is, for each guest's device the last sweep's read lacked, when on the boot clock
	// the first read in a row since the start lacked it; absentFrom, for each one two reads relistAfter or
	// more apart lacked, the request the second came at: from then on it takes an off where
	// its slot may hold a copy, and neither copy nor notification (see mapRead); heldAgain, for
	// each one a read held again, the index calls before that read, as a round planned
	// before it may still write its off. Under tmu.
	lack       map[string]time.Time
	absentFrom map[string]int
	heldAgain  map[string]int
	// keepOffs is the keep's offs owed, by slot, each with the relay's seq there when noted,
	// under tmu (see noteKeepOffs). It alone excuses an off sent again after its answer was
	// lost, refused stale at the seq the relay holds and sent past it, once a round has ended
	// uncopied's excuse (TestMailboxSimulatorKeepOffLandsAfterKeepWarmReturns reds without it, and so
	// does the battery's map-keep-off-unnoted).
	keepOffs map[string]int64
	// marked is the slots the ledger held Revoked or an off at as desire last read it, before
	// a round's mark (see noteMarks), under tmu.
	marked map[string]bool
	// restored is the phones of the guest a whole-folder restore brought back, until each
	// took its revocation (see restoreFolder).
	restored *simRestored
	// unbacked is the bodies the relay held as a whole-folder restore put mailbox.json back
	// that the restored ledger doesn't name, until one is put again, and redropped those of
	// them an index dropped while a phone's copy still named them (see gate). Under relay.mu.
	unbacked, redropped map[string]bool
	// moved is the people a move took a phone from or to (see move), whose phones take offs
	// mapChecks can't tell from a false one.
	moved  map[string]bool
	phones []*simPhone
	made   int                    // devices made, for fresh names
	seen   int                    // relay requests checked
	copies map[string][]time.Time // the copies each phone took since the last restart, by device, or by slot name for a denied phone the simulator never followed (see put)
	wakes  map[string][]time.Time // the wakes each token took since the last restart
	held   map[string]time.Time   // each signed invite's starter names the relay held, until their hold, in the relay's time
	// deniedHad is the denied slots a copy went to since the ledger started over, from a
	// registration the connector held unsaved.
	deniedHad map[string]bool
	// calls counts the owner's phones' registration calls the connector took (see send),
	// called is each phone's last by its key, and startCall the count at the connector's
	// last start: the ordinals removedBack reads. startPuts is len(puts) at that start, of
	// any kind, where what the mailbox keeps in memory alone starts over (see noAnswer).
	calls     uint64
	called    map[string]uint64
	startCall uint64
	startPuts int
	replaced  []*simPhone // phones that took a new key, whose old slots nobody reads
	steps     int         // the steps so far
	again     []simAgain  // phones that register again some steps after push.json was lost
	// regLost is the keys whose registration the connector lost by a fault the simulator
	// drew: push.json lost or restored (see loseRegs), an answer of 500 before a restart, or
	// another key registered from the same device, whose registration takes its place. A key
	// leaves it when it registers with a 200 (see send). regUnsaved is the keys answered 500
	// since the connector's last start. Rule 8's off checks and the index invariant excuse a
	// phone by regLost (see regGone).
	regLost, regUnsaved map[string]bool
	// kept is the keys of the owner's phones that lose nothing for a lost file: those the
	// ledger said held their copy as push.json was lost, and those with no removal as the app
	// list was. None is sent removed until its registration goes another way, as when its
	// phone takes a new key (see scan).
	kept map[string]bool
	// starters is each signed invite's starter, by its name on the relay, so put tells the
	// empty one that holds the name, which goes as a revocation does.
	starters map[string]*starter
	forgot   map[string]bool // the starter names whose holds a lost ledger took with it
	// gaps are the slots a start read a confirmed revocation for while the relay held another
	// that landed unsaved over it, until the slot's next landing (see noteGap), and gapPuts
	// the index in puts of that unsaved one, read only while its slot is in gaps.
	gaps    map[string]bool
	gapPuts map[string]int
	// lostSeqs is the seq the relay held for each box object as a ledger lost its word of it:
	// while the relay holds no later one, a stale refusal under it is the lost ledger's.
	lostSeqs map[string]int64
	inviting bool            // whether an invite is being made, whose starter name put doesn't know yet
	failed   map[string]bool // the checks that failed, each reported once
	// mu is held by put, which runs on the relay's goroutine and may outlive its request,
	// and by the steps where they change phones, copies or back.
	mu sync.Mutex

	// Pacing, all on the relay's clock.
	skew          time.Duration   // how far the relay's clock is ahead of real time
	puts          []simPut        // every box PUT, as it came
	timed         []simRound      // the rounds the loop ran (see saturated)
	tickAt        time.Time       // when the loop's last tick began, as a round it ran would
	answeredNames map[string]bool // the bodies the relay answered 2xx since the ledger last started over, by name (see simPut.repeat)
	bodies        int             // the bodies put since the last manifest or starter
	copyID        int             // the copy those bodies are of, counting each manifest or starter put
	retry         string          // the slot whose manifest the relay just refused stale, which goes again a day ahead
	readsLost     bool            // whether the reads' answers are lost too in this lose mode, under relay.mu
	reads         []simRead       // the box reads in order, under relay.mu
	probeIDs      map[int]bool    // the copies that went as probes
	most          int             // the most writes a copy took
	loaded        int             // the scripts opened had phones open
	reading       simReading      // the day's writes left, as the connector last heard
	// sent is each name a body went up under, by its sum as the ledger took it (see
	// simPut.resent).
	sent map[string][]string
	// unsaved is whether mailbox.json failed a save since reading was last heard, so a start
	// may find it without the reading (see reread).
	unsaved bool
	// oldSave is whether mailbox.json failed a save since a round last settled with it saving
	// (see live), so a start reads a ledger older than what landed: the landings Ledger.Edit
	// kept in memory go again.
	oldSave  bool
	probed   map[time.Time]bool // the days a copy's write went past the cap with no reading of the day
	restarts []simRestart       // each start that forgets what landed: without the ledger, from a save older than what landed (see oldSave), or with the round before its settle lost
	wiped    map[time.Time]int  // the starts each relay day without the day's word saved, with the ledger or without
	probes   map[time.Time]int  // the copies each relay day that went with no word of its writes left
	renewed  map[time.Time]int  // the proof changes each relay day, each owed a probe of its own
	guessed  map[time.Time]int  // the probes each relay day that went on a day the connector read off it, or as a rebuild's first (see put)
	started  int                // the answers the relay delivered before the connector last started
	rounds   int                // the minutes in which a round reached the relay
	proof    string             // the proof the last PUT carried
	renewals int                // the proofs the relay handed on
	// unanswered counts the probes each relay day whose answer the connector never had.
	unanswered map[time.Time]int
	// backAcross counts the probes each relay day is owed by the relay's clock stepping back
	// across 00:00, each step once a day (see put): the day before's, when a probe asks for it
	// while the connector's word is for the day after, and that day's asked again once a write
	// in the step back replaced its word. crossed is when the relay's day last went back,
	// beforeAt and againAt the steps (crossed) last credited, and backDay the word's day a
	// write in the step back went under.
	backAcross                 map[time.Time]int
	crossed, beforeAt, againAt time.Time
	backDay                    int64
	// newProof marks the copies that went as a new proof's probe on a day the connector had word of.
	newProof     map[int]bool
	rebuildProbe map[int]bool                 // the copies that went as the probe of a start, not in restarts, that found the ledger rebuilding
	probing      bool                         // whether the round now running sent a probe
	probeCopy    bool                         // whether the probe's copy is still going up, its writes after its answer the probe's own
	overstated   bool                         // whether the connector reads more writes left than the relay counts, after a lost answer or a start from a ledger the simulator's crash before a settle or failed save left behind, until an answer says what's left
	cutting      bool                         // whether the restart now starting is cut's
	heard        bool                         // whether one of its writes was answered
	probeDay     time.Time                    // its relay day
	probeGuessed bool                         // whether it went on a day the connector read off the relay's, or as a rebuild's first (see put)
	crash        int                          // 1 while a restart is to cut the probe's round short after its answer, 2 once it has
	cutRow       int                          // the cuts in a row, which a start of another cause, a probe round not cut or a round that settles ends
	quiet        bool                         // whether settle's quiet hour is running, which draws no cut (see quietHour)
	cutSeqs      map[string]int64             // the seqs the relay held then
	unsettled    map[string]bool              // the slots whose copy landed after it, which the ledger never learned, until one lands again
	cutPut       int                          // the first put of its round, whose revocations aren't written ahead
	unlearned    map[string]bool              // the slots whose last landing the connector never learned: after it, or answered lost
	tries        map[[32]byte]int64           // each revocation's and empty starter's try since the connector's last start, by its object's sum, to its seq (see book)
	booking      int                          // the puts book has read
	dropped      map[string]int               // by slot, the minutes of a working relay since an index dropped a revocation record it was owed, until one lands
	bodiless     map[string]int64             // by slot, the relay's seq for the copy manifest an index kept there without its bodies (see gate)
	behind       map[string]simBehind         // by slot, what its phone is owed for convergence, and for how long (see converge)
	atProbe      simReading                   // the day's writes left as the probe's answer said
	holds        map[string]mailbox.RelayTime // each hold's paced stamp, by paced key, as watch last saw it
	holdGens     map[string]uint64            // and its round
	paces        map[string]pace              // the mailbox's paces as the last watch left them
	landings     map[string]uint64            // the round of each paced key's last pace stamped as its copy landed
	ahead        bool                         // whether the relay holds an index seq more than a day ahead
	base         int64                        // where the round under way's seqs start (see bounded)
	roundSeq     int64                        // the connector's seqs as the round under way began (see bounded)
	namedSeq     int64                        // the highest seq a stale box answer named in the round under way (see bounded)
	fresh        bool                         // whether the round under way has sent no seq yet
	slow         time.Duration                // how long each body takes to upload
	forcedSlow   time.Duration                // slow outside busy, set for the run by OVENLIGHT_MAILBOX_SLOW
	building     time.Duration                // how long a round's builds and index take before send's first turn (see gate)
	drifted      time.Time                    // when the relay's clock last drifted
	moves        []simMove                    // each start and each drift of the relay's clock, in order (see relayAt)
	slots        map[string]*simSlot          // by slot
	watched      int                          // the puts watch has seen
	longed       int                          // the rounds watch has read for long copies (see isLong)
	capRead      int                          // the rounds capCheck has read
	capPut       int                          // the puts capCheck has read for a manifest a cap left
	reentries    map[time.Time]bool           // the paces the relay's clock drifted back into (see reentered), which the progress rule judges none of
	seen1        time.Time                    // when watch last ran
	leapt        bool                         // the simulator slept or drifted the relay ahead across a pace's start since watch last ran (see sleep, drift, and jumped in watch)
	short        time.Time                    // the day whose writes ran short of the copies due, until it ends
	dawn         time.Time                    // the 00:00 after a day that ran short, while a copy is due within 2 paces of it
	paceAt       time.Time                    // the pace watch is in
	top          time.Time                    // the latest pace watch or the connector's reading of the relay's clock reached
	reentered    bool                         // whether paceAt is one the relay's clock drifted back into
	landed       bool                         // whether a copy or starter landed in it
	first        *simSlot                     // a slot stale and free to take a copy as the pace began
	lasts        map[string]simLast           // by slot, its last copy's or starter's landing since the ledger started over
	tried        map[string]simTry            // by device, its last copy tried since the connector started (see put)
	roundTried   map[string]simTry            // tried as the round under way began, which send ranks by (see ordered)
	triedTurn    int                          // that round's turn (see simPut.turn)
	failSlot     string                       // a guest's slot whose every write the relay cuts while it fails, "" for none (see failingGuest)
	cutPath      string                       // the PUT put flagged for the gate to cut
	prevGuest    *simLast                     // the last guest's copy that landed, with its slot's landing before it
	firstAt      time.Time                    // its since then
	firstLast    time.Time                    // and its device's last build's end, in real time (see builtInPace)
	soon         *simSoon                     // a slot the write arm lets go in the pace though its last copy came in the tick before it, judged in a pace with no first (see wroteDue)
	asked        []simAsked                   // the app's requests from people's pages, under mu (see serve)
	ends         map[int]time.Time            // by round (see simPut.round), real time at the watch after it: as it ended
	next         *simNext                     // a first slot whose copy the round past the pace's end moved to the next (see judgePlan)
	// plan is the round a tick runs, as live and the relay saw it (see judgePlan), and
	// movedOut by slot the round the last judgePlan found moved a copy out of by its turn's pace,
	// and handOn that turn's pace, zero when it moved none.
	plan     simPlan
	movedOut map[string]int
	handOn   mailbox.RelayTime
	// waits is each slot's revocation wait as the connector keeps it since its last start:
	// the kind its last put sent that went with no answer, until a plan finds the slot owing
	// another kind or none (see noAnswer). put writes it under mu, and plan's turns under the
	// relay's mutex, before the fake relay's handler takes that mutex to record the request,
	// and gate writes plan while the handler holds it. live takes it through indexes right
	// after each tick, before any read of either, so restart, notePlan, noAnswer and
	// judgePlan's copy of plan read them in order without mu, and the race detector reports
	// none.
	waits map[string]string

	// page is the start page the app refuses m.refused at, "/" or homePage, and how how
	// (see refuseAs). soft is whether that / is one the copies store never counted them
	// opening, so their phones that start elsewhere keep their copies.
	page, how string
	soft      bool
	startAt   string // when set, the start page of each phone that registers, for the named scenes below
	// pages is held by serve, which runs on the app's goroutines, for page, how and lacks.
	pages sync.Mutex
	// lacks is, by person, why the copies store may hold no homePage for them: "refused" once
	// a copy as them found it refused or no-store, so their copy goes without it (rule 8's
	// paths), "forgot" once Keep Warm left them out, a move took their paths or a crash lost
	// them (see restart), and "relearn" once they opened it again since, until a write has
	// the next build ask for it.
	lacks map[string]string
	// unseen is, by person, that the copies store counts no opening of theirs lately, so it
	// builds them none (ErrNoCopy) and their phones hold off or nothing, until a request of
	// theirs reaches the app while Keep Warm keeps them copies (see serve): someone new
	// after a move, and anyone whose openings a crash lost (see restart).
	unseen map[string]bool
	// uncopied is, by person, that the copies store holds no copy of theirs since it dropped
	// them, so Store.Saved finds none, until a build as them asks the app for / (see serve),
	// whatever they open meanwhile: Keep's sweep deleted them as Keep Warm left them out or
	// they were removed, a move forgot them (Store.Forget) or they are new to it, or a crash
	// lost every opening of theirs. Each of those is on disk as it happens, as is a build's
	// copy, so a crash keeps it as it was and a backup holds it.
	uncopied map[string]bool
	// wordless is, by person, that the copies folder was lost and no build has asked for a
	// copy of theirs since: the store has no word of them, which takes no copy off a phone.
	wordless map[string]bool
	// reopened is, by person the store holds no copy of (see uncopied), roundsRun as they
	// first opened the app since it dropped them. From the first round begun after that, the
	// store holds a member who opened the app lately and has no copy, so their slots want an
	// off (desire), which differs from a copy job's kind, and consider builds for them: the
	// store's lack of a copy no longer excuses their slots (see keepsNone).
	reopened  map[string]int
	roundsRun int // the rounds the loop ran, whether or not they reached the relay
	ticks     int // the loop's ticks so far, a round run or not (see live, simRound.tick)
	// traces records each phone's slot reads, wakes and opens as the model takes them, nil
	// unless a test asks (see TestMailboxSimulatorTraces).
	traces *simTraces
}

// simPlan is a round as it went: the ledger's slot seqs, the pace the day's writes began
// (Writes.PaceAt), the mailbox's paces and last undone round, and whether the ledger
// rebuilt, as the tick began, which nothing moves before its plan; the connector's reading
// of the relay's clock as the round's first index went, the plan's (mailboxPlan reads it
// with no request between); and the reading as each request after it went (a box PUT's from
// put, before its upload's time), with last whether the last of them was the index or a box
// PUT, after which the reading stands until the round ends. The sim's clock moves only in a
// request, so a copy's turn between two of them reads the reading the next one went on.
type simPlan struct {
	seqs       map[string]int64
	paceAt     mailbox.RelayTime
	paced      map[string]pace
	undone     stamp
	rebuilding bool
	waits      map[string]string // each slot's revocation or empty starter waiting out a failure, by kind
	indexed    bool
	reading    simTurn
	turns      []simTurn
	last       bool
	// limits are the app's Keep Warm limits in seconds, the one in force as the round began
	// and each set since, any of which its copies and starters may carry (see sealsLimit),
	// under relay.mu.
	limits []int64
}

// simTurn is a reading of the relay's clock as the connector takes it (relayReading): at is
// the relay's time an answer since the start dated, or else the computer's clock standing
// in (mailbox.StandIn), with dated which, answered whether any answer came since the start
// (mailboxState.answered, which covers reads as known on an undated reading), and box
// whether the request it went with was the index or a box PUT.
type simTurn struct {
	at                   time.Time
	dated, answered, box bool
}

// turnLocked is the connector's reading now (see simTurn), with relay.mu held.
func (m *sim) turnLocked(box bool) simTurn {
	if at := m.connectorReadingLocked(); !at.IsZero() {
		return simTurn{at: at, dated: true, answered: true, box: box}
	}
	return simTurn{at: m.clock.now(), answered: m.relay.delivered != m.started, box: box}
}

// simMove is a start, or a drift of the relay's clock by drift, at the real time it came,
// with the skew after it (see relayAt).
type simMove struct {
	at          time.Time
	drift, skew time.Duration
	start       bool
}

// simNext is a first slot whose copy the round that ran past the pace's end moved to the
// next by its turn's pace (see judgePlan): it goes in that one.
type simNext struct {
	s        *simSlot
	since    time.Time // its since as the pace ended
	key      string    // its slot's
	round    int       // the round that moved its copy past the pace's end (see judgePlan)
	at       int       // len(sim.puts) then
	restarts int       // len(sim.restarts) then
	pace     time.Time // the pace it was stale in
}

// simPut is a box PUT as the relay took it: its manifest's or starter's slot, kind and
// writes, the day's writes left as it came, and whether it spent one, 429'd for them, or
// went on the room kept for revocations.
type simPut struct {
	at                    time.Time
	clock                 time.Time     // the computer's clock as it went
	back                  time.Duration // how far the clock had been set back in all as it went (see sim.back): real time is clock plus back
	slot, who, kind, mode string
	guest                 bool
	cost, left            int
	counts, refused, kept bool
	sealed                int       // the object's bytes
	stale                 bool      // refused for its seq
	equal                 bool      // refused stale for the very seq the relay holds, which says nothing of whose record it is (see boxRound.put)
	busy                  bool      // answered busy: landed nothing, said nothing of the day
	lost                  bool      // refused for a seq the relay held from before a ledger lost it
	reached               time.Time // the pace the connector's ledger had begun as it went, once the relay's clock had read it, or zero
	again                 bool      // the at-once resend of a manifest the relay just refused stale
	seq                   int64     // its manifest's or starter's seq
	booked                bool      // a revocation's or empty starter's stale answer at its own seq that the connector took as its landing (see book)
	copy                  int       // the copy it is a write of (see copyID)
	round                 int       // the indexes put before it: a round's index goes first, so its puts share one (-1 while the ledger rebuilds, when none does)
	// pos is its place among the relay's requests, and turn the place of its round's index
	// (-1 with round): the one event order a round's turn and a copy's try both take (see
	// ordered). cut is whether the relay cut it as the failing slot's (see failingGuest).
	pos, turn int
	cut       bool
	// unheld is whether a removal went while the connector held no registration with its
	// slot's key, or held an owner's with no call from the phone since the connector's last
	// start while its ledger already read the slot removed, as desire's rule for an owner's
	// phone sends one (see removedBack). The ledger's Kind at the PUT is the one the round
	// planned from, since the edits before a PUT change Revoked, Sum, RevSeq and RevSum,
	// never Kind (see boxRound.send).
	unheld bool
	// calls is sim.calls as it went. No call reaches the connector during a round, and a
	// round's puts follow its plan, so it is the count as the round began (see removedBack).
	calls uint64
	// held is whether the relay held anything at a copy's slot as it came, or at a body's
	// name (see fresh), and prior its device's last copy tried as its round began since the connector started,
	// zero for none (see ordered).
	held  bool
	prior simTry
	// reading is the connector's reading of the relay's clock as the write went, zero for a
	// revocation's and before any answer since a start (see sim.connectorReading).
	reading time.Time
	// word is the writes left the connector read as it went while the ledger read more than
	// the relay counts (see sim.overstated), -1 otherwise or with no word of the day. heard is
	// the day's writes left as the last answer that said them put it before this write went,
	// -1 with no word of the relay's day then (see heldByBudget).
	word, heard int
	// said is whether its answer said the day's writes left, as store reads them.
	said bool
	// sum is a revocation's Sum as the ledger takes it, and unsaved whether the save a start
	// would read lacked send's mark for its slot as it went (see noteGap).
	sum     string
	unsaved bool
	maxAge  int64 // the Keep Warm limit its manifest or starter carries, in seconds
	// end is the computer's clock as its answer came, after a body's upload. A body's
	// namers are the slots the ledger named it at as it went, and resent is whether the relay
	// held the same body, by its sum, for this connector as it came, under this name or one
	// it went up under before (see saturated): a body the ledger and the index let go is new
	// to the relay when a copy needs it again. repeat is whether the relay held a body's name
	// as it came and had answered it 2xx since the ledger last started over
	// (sim.answeredNames), on the relay's truth alone: a rebuild learns a body the relay kept
	// by putting it again, which is no repeat.
	end    time.Time
	namers []string
	resent bool
	repeat bool
}

// simRound is a round the loop ran: from and to on the computer's clock, rel how far the
// relay's clock read ahead of it, and its PUTs m.puts[first:last].
type simRound struct {
	from, to    time.Time
	rel, back   time.Duration // back is sim.back as it ran: its real start is from plus back
	first, last int
	reqs        int // the relay's requests as its tick began (sim.requests), the from answered takes
	// deferred is whether it sent revocations and empty starters alone, one of them its
	// slot's first try by the waits as the plan began, which drops the round's jobs for the
	// next (daemon.mailboxRound), and moved the slots judgePlan found it moved a copy out of
	// by its turn's pace.
	deferred bool
	moved    map[string]int
	handOn   mailbox.RelayTime // the moved copies' turn's pace (see sim.handOn)
	// tick is the loop's tick that ran it (sim.ticks): the round after it came at the loop's
	// next tick when its tick is the next (see jammed). handedOn is whether it ended on a
	// write the relay cut whose failure ended in a later pace than its plan's (see failedOn).
	// rebuild is whether its plan found the ledger rebuilding: it puts no index, so judgePlan
	// has no plan reading to date a turn against, and records no hand-on (see rebuildIn).
	tick     int
	handedOn bool
	rebuild  bool
}

// simBehind is what a phone is owed for convergence, and for how long of the loop.
type simBehind struct {
	owes  string
	since time.Duration
}

// simRestart is a start without the ledger: when, by the relay's clock, and the box PUTs
// before it. resends is each slot, with its kind, whose last landing before a start that
// read a save is a revocation that save doesn't hold (see resent).
type simRestart struct {
	at      time.Time
	puts    int
	resends map[string]string
	// from is a whole-folder restore's start's: the puts before its backup was taken, so
	// those in [from, puts) landed after the ledger it put back was saved, or -1. writes is
	// the word of the day's writes and the pace's floors the start read (see reread).
	from   int
	writes mailbox.Writes
}

// simReading is the day's writes left, as the last answer that said put it.
type simReading struct {
	day  time.Time
	left int
	ok   bool
}

// simSlot is a phone's slot as watch follows it: since when it has been stale while free
// to take a copy (zero while it isn't), its last copy, and the most stale slots of its
// kind, owners' or guests', it waited behind. Which came first goes by sinceN and landedN,
// the puts before each, never by the relay's clock, which can step back between them.
type simSlot struct {
	who             string
	guest           bool
	since, landed   time.Time
	landedR         time.Time // landed in real time, whose order the send order keeps whatever the clocks say (see ordered)
	sinceN, landedN int       // len(m.puts) as it went stale, and the landing put's index plus one (0 for none)
	behind          int
	// long is whether its copy runs longer than one round, from the end of a capped round
	// that held a fresh put for it (see fresh) while stale since longAt, until the copy lands
	// or since starts again (see isLong). Its paces from next on are judged by the progress
	// rule (see progress) in place of saturated and filled: owed from t0, each wet or dry,
	// dry its consecutive dry paces (L2), n invariant 2's bound at its last watch as a stale
	// slot, waits convergence's wait by pace until the pace is judged, and covered the wait
	// of paces judged jammed ahead of it, for convergence to give back (see longWait).
	long             bool
	longAt, t0, next time.Time
	dry, n           int
	longN            int // the first put a long mark may date from: its last landing's or unstale's, kept across a restart (see longSince)
	waits            map[time.Time]time.Duration
	covered          time.Duration
}

// simLast is a slot's landing: the round it went in and that round's turn. Or a slot's
// rank as send gives it, the turn of its last landing or its phone's last try (see ordered),
// unknown when that try can't be told.
type simLast struct {
	round   int
	turn    int
	unknown bool
	prev    *simLast // for prevGuest, its slot's rank as its copy went
	who     string
	lost    bool // whether it was answered lost, so the connector never learned it
}

// after is whether k's slot waited less than l's, so send orders it after: by their turns
// in the relay's requests, whatever the computer's clock did between, and an unknown one
// not at all.
func (k simLast) after(l simLast) bool {
	return !k.unknown && !l.unknown && k.turn > l.turn
}

// simTry is a device's last copy tried: its write's place among the relay's requests (see
// simPut.pos), and when it went in real time. unknown is whether it was a body several
// copies name, which goes as the first of them (see put).
type simTry struct {
	pos     int
	at      time.Time
	unknown bool
}

// simPhone is a registered phone, its person, and whether it still reaches the app.
type simPhone struct {
	*phone
	dev    Identity
	person string // the guest's person, "" for an owner's phone
	gone   int    // the relay request from which it gets no push, -1 while it reaches the app
	had    bool   // whether its slot has held a copy
	as     string // whose copy its slot last held, which a move leaves it owed an off over
	// replaced is whether its phone took a new key since (see rekey).
	replaced bool
	// cut is whether it lost the app as unmap's device: the app's node map lacked it on
	// two sweeps, so no copy or notification goes to it from gone on, and an off is as
	// good as its removed record.
	cut bool
	// restored is whether a whole-folder restore made its person a guest again, on a device
	// the tailnet deleted with their removal (see restoreFolder).
	restored bool
	// host is the name the phone holds the app at: the node's as it registered, which no
	// phone ever changes.
	host string
	// start is the start page it opens the app at, the path of the URL it was added by: /,
	// or homePage for one phone in six (see register).
	start string
}

// at is the phone's device and the name it holds the app at, which key what it holds.
func (p *simPhone) at() string { return p.dev.DeviceID + " " + p.host }

// named is whether the node has the name p's phone holds the app at, the only one it
// reaches the app at.
func (m *sim) named(p *simPhone) bool { return p.host == m.d.node("coach").DNSName() }

// leftInDoubt is whether object, p's slot as the relay holds it, is a manifest from before
// a ledger was lost, for a guest's phone the tailnet hasn't vouched for since this start,
// once the rebuild's day is over: the index that ends the rebuild names that slot, which
// may hold a removal, but not the bodies the ledger never knew (the redesign doc's
// residual for a guest in doubt a day after a lost ledger). The day is kept as the ledger
// last said it, so the checks after the rebuild ends still have it. Bodies go only by an
// index, which gate sees while the ledger still says it rebuilds. relay.mu is held.
func (m *sim) leftInDoubt(p *simPhone, object []byte) bool {
	if rb := m.d.pilot.box.ledger.Read().Rebuilding; rb != nil && !rb.Until.IsZero() {
		m.until = rb.Until
	}
	return p != nil && p.person != "" && object != nil && m.preLost[sha256.Sum256(object)] &&
		!m.until.IsZero() && !m.clock.now().Before(m.until) && m.d.sh.doubted("coach", p.dev.DeviceID)
}

// simRead is a read of a box object, the place among the relay's requests it came at, and
// its answer: "answered" with its bytes' sum, "failed" (a 500), "missing" (a 404) or "cut"
// (its answer lost).
type simRead struct {
	name, fault string
	pos         int
	sum         [32]byte
}

// readBack answers a read of a box object as the relay may, under relay.mu, and notes it
// in reads: in lose mode each is answered, or each one's answer is lost as the writes' are,
// as the mode drew, and otherwise half are answered and a sixth each fail, find nothing or
// lose their answer. One answered finds what the box holds, or nothing.
func (m *sim) readBack(name string) *push.Error {
	fault := map[bool]string{false: "answered", true: "cut"}[m.readsLost]
	if !m.relay.lose {
		fault = []string{"answered", "answered", "answered", "failed", "missing", "cut"}[m.grng.IntN(6)]
	}
	r := simRead{name: name, fault: fault, pos: len(m.relay.requests)}
	if object, ok := m.relay.box[name]; fault == "answered" && (!ok || m.relay.held[name]) {
		r.fault = "missing"
	} else if fault == "answered" {
		r.sum = sha256.Sum256(object)
	}
	m.reads = append(m.reads, r)
	switch fault {
	case "failed":
		return &push.Error{Status: http.StatusInternalServerError, Message: "failed"}
	case "missing":
		return &push.Error{Status: http.StatusNotFound, Code: "not_found"}
	case "cut":
		return errCut
	}
	return nil
}

// simAgain is a phone that registers again at its next start, the step it comes at.
type simAgain struct {
	p    *simPhone
	step int
}

// stepBack sets the computer's clock back, or ahead for a negative back. The connector's
// waits and paces are on the boot clock, which that doesn't move, and send ranks slots in
// the order they went, which it doesn't change either (see ordered).
func (m *sim) stepBack(back time.Duration) {
	m.mu.Lock()
	m.back += back
	m.mu.Unlock()
	m.clock.step(-back)
}

// sleep moves the clocks d ahead at once, as a computer asleep for d wakes to: the rounds
// the paces between would have run never ran, so watch judges none of them (see leapt).
func (m *sim) sleep(d time.Duration) {
	m.clock.add(d)
	m.leapt = true
}

// clockOff sets the computer's clock hours off while the app is busy with three guests or
// more, as a computer that starts two operating systems has it until its first time sync,
// since one keeps the hardware clock in local time and the other in UTC: back, or ahead
// and then back again. Their stale slots outrun a short share pace after pace on either
// side of each jump (invariants 2 and 3).
func (m *sim) clockOff() {
	guests := 0
	for _, p := range m.phones {
		if p.person != "" && p.gone < 0 {
			guests++
		}
	}
	for ; guests < 3; guests++ {
		m.guest()
	}
	busy := func() {
		for end := m.clock.now().Add(time.Duration(30+m.krng.IntN(90)) * time.Minute); m.clock.now().Before(end); {
			m.write("coach")
			m.live(time.Duration(2+m.krng.IntN(4)) * time.Minute)
		}
	}
	busy()
	off := time.Duration(1+m.krng.IntN(9)) * time.Hour
	if m.krng.IntN(2) == 0 {
		m.note("clock set back %v", off)
		m.stepBack(off)
	} else {
		m.note("clock set %v ahead", off)
		m.stepBack(-off)
		busy()
		m.note("the clock's first time sync sets it back %v", off)
		m.stepBack(off)
	}
	busy()
}

// failingGuest has the relay cut every copy write of one guest's slot, its manifests and
// the bodies no other slot names, for three hours or more of an app busy with five guests or
// more, whose writes due outrun a pace's share as the day goes on: a copy that keeps failing
// must hold the guests' floor from none of the rest (invariant 2), as send ranks it by its
// last try behind the copies that haven't tried since (see ordered). The slot itself is
// excused while it fails, and waits as any does once its writes land again.
func (m *sim) failingGuest() {
	var guests []*simPhone
	for _, p := range m.phones {
		if p.person != "" && p.gone < 0 && !p.replaced {
			guests = append(guests, p)
		}
	}
	for len(guests) < 5 {
		guests = append(guests, m.guest())
	}
	if m.mode != "" {
		m.setRelay("")
	}
	p := guests[m.frng.IntN(len(guests))]
	m.mu.Lock()
	m.failSlot = slotOf(m.t, p.device)
	m.mu.Unlock()
	m.note("the relay cuts every write of %s's slot", p.dev.DeviceID)
	for end := m.clock.now().Add(time.Duration(180+m.frng.IntN(60)) * time.Minute); m.clock.now().Before(end); {
		m.write("coach")
		m.live(time.Duration(2+m.frng.IntN(4)) * time.Minute)
	}
	m.mu.Lock()
	m.failSlot = ""
	if s := m.slots[slotOf(m.t, p.device)]; s != nil {
		m.unstale(s) // its wait starts as its writes stop failing
	}
	m.mu.Unlock()
	m.note("the relay takes %s's writes again", p.dev.DeviceID)
}

// slotsNaming is the slots the ledger names a body PUT's object for, which it writes ahead
// before the PUT (see boxRound.writeAhead).
func (m *sim) slotsNaming(name string) []string {
	body, ok := strings.CutPrefix(name, push.BoxBody+"/")
	if !ok {
		return nil
	}
	rec := m.d.pilot.box.ledger.Read()
	var out []string
	for h, c := range rec.Bodies {
		if c.Name != body {
			continue
		}
		for key, slot := range rec.Slots {
			if slices.Contains(slot.Bodies, h) && !slices.Contains(out, key) {
				out = append(out, key)
			}
		}
	}
	return out
}

// namedBy is the devices whose slots the ledger names a body PUT's object for.
func (m *sim) namedBy(name string) []string {
	var out []string
	for _, key := range m.slotsNaming(name) {
		for _, p := range slices.Concat(m.phones, m.replaced) {
			if slotOf(m.t, p.device) == key && !slices.Contains(out, p.dev.DeviceID) {
				out = append(out, p.dev.DeviceID)
			}
		}
		// A denied phone's tries go under its slot's name (see put), so it is one of them too.
		if m.denied[key] != nil && !slices.Contains(out, key) {
			out = append(out, key)
		}
	}
	return out
}

// failsAt is whether the relay cuts the PUT of name as the failing slot's: its manifest, or
// a body no other slot names (see failingGuest). put cuts only a copy's, so the slot's offs
// and removed records go.
func (m *sim) failsAt(name string) bool {
	return m.failSlot != "" && (name == m.failSlot || slices.Equal(m.slotsNaming(name), []string{m.failSlot}))
}

func (m *sim) step() {
	m.steps++
	m.startAgain()
	if m.nrng.IntN(20) == 0 {
		m.rename()
	}
	m.readd()
	m.tapRoot()
	if m.brng.IntN(20) == 0 {
		m.restoreRemoved()
	}
	if m.drng.IntN(20) == 0 {
		m.restoreFolder()
	}
	if m.crng.IntN(20) == 0 {
		m.unmap()
	}
	if m.crng.IntN(20) == 0 {
		m.glitch()
	}
	if m.crng.IntN(40) == 0 {
		m.gap()
	}
	if m.krng.IntN(40) == 0 {
		m.clockOff()
	}
	if m.lrng.IntN(100) == 0 {
		m.lostUnsaved()
	}
	if m.frng.IntN(80) == 0 {
		m.failingGuest()
	}
	switch k := m.rng.IntN(32); {
	case k < 4:
		m.guest()
	case k == 4:
		m.made++
		m.register(Identity{Login: ownerID.Login, Name: "Alex", DeviceID: fmt.Sprintf("nOwner%d", m.made)}, "Alex", "")
	case k == 5:
		m.remove()
	case k == 6:
		m.move()
	case k == 7:
		m.lose()
	case k < 10:
		m.note("write")
		m.write("coach")
	case k == 10:
		m.disk("mailbox.json")
	case k == 11:
		m.disk("push.json")
	case k < 14:
		m.setRelay([]string{"", "", "down", "cut", "lose", "full", "spent", "busy"}[m.rng.IntN(8)])
	case k == 14:
		lost := m.rng.IntN(3) == 0
		m.restart(lost, lost)
	case k == 15:
		m.note("notify")
		m.d.notify(m.t.Context(), "coach", nil, true, "Hi", "", "/")
		m.d.heartbeat()
	case k == 16:
		if m.rng.IntN(2) == 0 {
			m.note("sleep")
			m.sleep(time.Duration(1+m.rng.IntN(8)) * time.Hour)
		} else {
			m.note("clock set back")
			m.stepBack(time.Duration(1+m.rng.IntN(10)) * time.Minute)
		}
		m.live(time.Minute)
	case k == 17:
		// The relay's clock drifts against real time, within the skew's 40 minutes.
		d := time.Duration(1+m.rng.IntN(5)) * time.Minute
		if m.rng.IntN(2) == 0 {
			d = -d
		}
		if (m.skew + d).Abs() > 40*time.Minute {
			d = -d
		}
		m.note("the relay's clock drifts %v", d)
		m.drift(d)
		m.live(time.Minute)
	case k == 18:
		m.deploy()
	case k == 19:
		m.busy()
	case k == 20:
		// The relay holds an index seq more than a day past the connector's, as after the
		// clock was set back past a jumped index never saved, so the next index is refused
		// stale twice. A removal then still goes in the round (invariant 6).
		m.note("the relay's index seq is days ahead")
		seq := max(m.d.pilot.box.seq, m.clock.now().UnixMilli()) + (49 * time.Hour).Milliseconds()
		conn := m.d.pilot.connectorID()
		m.relay.mu.Lock()
		m.relay.indexed[conn] = max(m.relay.indexed[conn], seq)
		m.relay.mu.Unlock()
		m.ahead = true
		m.remove()
		m.ahead = false
	case k == 21:
		m.burst()
	case k == 22:
		m.renew()
	case k == 23:
		m.invite()
	case k == 24:
		m.cancel()
	case k == 25:
		m.setKeepWarm([]string{keepWarmEveryone, keepWarmOwner, keepWarmOff}[m.rng.IntN(3)])
		if m.wrng.IntN(3) == 0 {
			m.setDays(m.drawDays())
		}
	case k == 26:
		m.refuse()
	case k == 27:
		m.losePush()
	case k == 28:
		if p := m.pick(m.rng.IntN(3) > 0); p != nil {
			m.registerAgain(p)
		}
	case k == 29:
		m.rekey()
	case k == 30:
		m.unsavedRegistration()
	default:
		m.live(time.Duration(1+m.rng.IntN(20)) * time.Minute)
	}
	m.scan()
	for _, p := range m.phones {
		if m.orng.IntN(2) == 0 {
			m.read(p)
		}
	}
}

// rename has the node take another tailnet name, as the admin console renames it, or half
// the time one it had before. Each phone holds the app at the name it was added at (see
// simPhone.host), and reaches it only while the node has that name.
func (m *sim) rename() {
	n := m.d.node("coach")
	names := slices.Clone(m.names)
	if len(names) == 0 {
		names = []string{n.DNSName()}
	}
	host := fmt.Sprintf("coach-%d.tail1.ts.net", len(names)+1)
	if before := slices.DeleteFunc(slices.Clone(names), func(h string) bool { return h == n.DNSName() }); len(before) > 0 && m.nrng.IntN(2) == 0 {
		host = before[m.nrng.IntN(len(before))]
	} else {
		names = append(names, host)
	}
	m.note("rename to %s", host)
	m.mu.Lock()
	m.names = names
	m.mu.Unlock()
	nodeUp(n, host)
}

// readd has, at each step it can, a guest's phone that held a copy at a name the node had
// before come back to the app at its name now, as invited again, and the app then refuse
// that person and change: the build as them finds no copy, and the slot the phone still
// reads at the old name, with no registration and at a host the node no longer has, owes
// its off.
func (m *sim) readd() {
	var at []*simPhone
	for _, p := range m.phones {
		if p.gone < 0 && p.had && p.person != "" && !m.named(p) && !m.isUnmapped(p) {
			at = append(at, p)
		}
	}
	if len(at) == 0 || m.refused != "" {
		return
	}
	p := at[m.arng.IntN(len(at))]
	m.newKey(p)
	m.refuseAs(p, []string{"refuses", "answers no-store to"}[m.arng.IntN(2)])
	m.note("write")
	m.write("coach")
}

// starterAt is the starter whose invite's name is name: at the name its link carries, or
// at another the node has had, where the connector builds the invite's starter while the
// node has it (see boxRound.planStarters).
func (m *sim) starterAt(name string) *starter {
	if st := m.starters[name]; st != nil {
		return st
	}
	for _, st := range m.starters {
		for _, host := range m.names {
			if object, key := seal.Starter(sha256.Sum256([]byte(st.link.Key)), host); push.BoxStarter+"/"+object == name {
				return &starter{link: st.link, key: key, signer: st.signer}
			}
		}
	}
	return nil
}

// setKeepWarm sets the app's Keep Warm, as the config's reload does: the copies it no
// longer allows go, and the mailbox is poked.
func (m *sim) setKeepWarm(keepWarm string) {
	m.note("Keep Warm %s", keepWarm)
	was := m.keep
	m.pages.Lock()
	m.keep = keepWarm // serve reads it
	m.pages.Unlock()
	m.keepWarm("coach", keepWarm)
	// The copies of the people it leaves out go, refusals and all, and what they open while
	// out isn't recorded, so the app keeps them none until a copy as them asks the app again,
	// whose / goes like any path until they open it themselves (the redesign doc's copies
	// store under What is durable, and rule 8), and the store holds them none until then,
	// whatever they open (see uncopied). That holds for everyone it left out, with or without
	// a copy asked for as them yet.
	out := func(keep, id string) bool {
		return keep == keepWarmOff || keep == keepWarmOwner && strings.HasPrefix(id, "guest:")
	}
	var people []string
	for _, p := range m.phones {
		people = append(people, m.personOf(p))
	}
	a := m.apps["coach"]
	a.mu.Lock()
	for _, id := range slices.Concat(people, slices.Collect(maps.Keys(a.noCopy)), slices.Collect(maps.Keys(a.refusedAt))) {
		if out(keepWarm, id) || out(was, id) {
			a.noCopy[id] = true
			delete(a.refusedAt, id)
			m.pages.Lock()
			m.lacks[id] = "forgot"
			m.uncopy(id)
			m.pages.Unlock()
		}
	}
	a.mu.Unlock()
	m.d.sweepCopies()
	m.d.pilot.pokeMailbox()
	m.live(time.Minute)
}

// refuse has the app refuse a person's start page, or redirect it to a no-store page, or,
// while it does, answer them again. The start page is the one the phone picked opens the
// app at.
func (m *sim) refuse() {
	p := m.pick(m.rng.IntN(3) > 0)
	switch {
	case m.refused == "" && p != nil:
		m.refuseAs(p, []string{"refuses", "answers no-store to"}[m.rng.IntN(2)])
	case m.refused != "":
		m.refuseAs(nil, "answers")
	}
}

// refuseAs has the app refuse p's person's start page, the one p opens the app at, or
// answer it no-store, as how says, or with a nil p answer the person it refuses again. A /
// the copies store never counted as opened, for a person with a phone that starts
// elsewhere, goes like any path: its refusal leaves their copy, which copyApp rules as for
// one unopened, and its no-store answer leaves it answering, as copyApp ends any copy then.
func (m *sim) refuseAs(p *simPhone, how string) {
	name, was, page, soft := "", m.refused, m.page, false
	if p != nil {
		name, was, page = p.name, p.name, p.start
		soft = page == "/" && m.rootless(m.personOf(p))
	}
	if soft && how != "refuses" {
		m.note("the app keeps answering %s's start page, which they never opened", p.name)
		return
	}
	if page == "/" {
		m.note("the app %s %s's start page", how, was)
	} else {
		m.note("the app %s %s's start page %s", how, was, page)
	}
	m.pages.Lock()
	m.refused, m.page, m.how, m.soft = name, page, how, soft
	m.pages.Unlock()
	a := m.apps["coach"]
	a.mu.Lock()
	a.refuses, a.private = "", ""
	switch {
	case page != "/":
	case how == "refuses":
		a.refuses = name
	default:
		a.private = name
	}
	a.mu.Unlock()
	if p != nil && page == homePage && m.srng.IntN(2) == 0 {
		m.another(p)
	}
}

// another has, before any write, another phone of p's person register, or register again,
// so a copy as them goes now and drops the start page the app refuses: their other slots,
// held by the pace their last copy went in, then owe that removal by the mailbox's
// removal-due rule alone (see currentIn).
func (m *sim) another(p *simPhone) {
	if p.person == "" {
		m.made++
		m.register(Identity{Login: ownerID.Login, Name: "Alex", DeviceID: fmt.Sprintf("nOwner%d", m.made)}, "Alex", "")
		return
	}
	var sibs []*simPhone
	for _, q := range m.phones {
		if q != p && q.gone < 0 && m.personOf(q) == m.personOf(p) && m.named(q) && !m.isUnmapped(q) {
			sibs = append(sibs, q)
		}
	}
	if len(sibs) == 0 {
		return
	}
	q := sibs[m.srng.IntN(len(sibs))]
	if m.srng.IntN(2) == 0 {
		m.newKey(q)
		return
	}
	m.clock.add(time.Second) // as registerAgain, which opens the app on m.rng's draw
	rec := m.send("coach", q.dev, http.MethodPost, pushPath, q.device.body(true))
	m.note("%s registers %s again with its key: %d", q.name, q.dev.DeviceID, rec.Code)
}

// tapRoot has, now and then, a phone that starts elsewhere open / live while the app refuses
// its person a / they never opened, as a link in the app's page would: the copies store
// records the opening alone (recordForCopy), so the phone keeps its copy (see unjudged).
func (m *sim) tapRoot() {
	if !m.soft || m.srng.IntN(3) > 0 {
		return
	}
	for _, p := range m.phones {
		if p.name == m.refused && p.start != "/" && p.gone < 0 && m.named(p) {
			rec := m.send("coach", p.dev, http.MethodGet, "/", "")
			m.note("%s opens / live: %d", p.dev.DeviceID, rec.Code)
			return
		}
	}
}

// rootless is whether person has a phone that starts elsewhere and the copies store counts
// no / they opened, as when they only ever opened the app there, or only an invite's
// starter asked for / (see asks).
func (m *sim) rootless(person string) bool {
	_, opened := m.asks(person, "/")
	return !opened && slices.ContainsFunc(m.phones, func(q *simPhone) bool { return q.start != "/" && m.personOf(q) == person })
}

// asks is whether the copies store's builds ask for path as person, and whether it counts
// as a page they opened.
func (m *sim) asks(person, path string) (asked, opened bool) {
	rs, _ := m.d.node("coach").copies.Requests(person)
	i := slices.IndexFunc(rs, func(r copies.Request) bool { return r.Path == path })
	return i >= 0, i >= 0 && rs[i].Opened
}

// owedRecord is whether p's phone is owed a revocation record in its slot: once a copy
// landed there since the ledger started over, removed if it lost the app, and off if the
// app keeps it no copy or it moved to another person since its last copy.
func (m *sim) owedRecord(p *simPhone) bool {
	return p.had && (p.gone >= 0 || m.keepsNone(p) || p.as != m.personOf(p))
}

// keepsNone is whether the app keeps p's person no copy now, as copies.Store.Keeps finds
// none saved for them (internal/copies/copies.go): Keep Warm leaves them out, the copies
// store counts no opening of theirs lately (see unseen), holds no copy of theirs since it
// dropped them (see uncopied), or the app's answers to the copies as them end their copy
// (see copyApp.noCopy).
func (m *sim) keepsNone(p *simPhone) bool {
	m.pages.Lock()
	unseen, uncopied := m.unseen[m.personOf(p)], m.uncopied[m.personOf(p)]
	if at, ok := m.reopened[m.personOf(p)]; ok && m.roundsRun > at {
		uncopied = false // a round since was due to build them a copy (see reopened)
	}
	m.pages.Unlock()
	return m.keptOut(p) || unseen || uncopied || m.foundNone(m.personOf(p))
}

// uncopy has the copies store hold id no copy (see uncopied), with m.pages held.
func (m *sim) uncopy(id string) {
	m.uncopied[id] = true
	delete(m.reopened, id)
}

// reopen notes, after a restore, whether the copies store's file holds an opening of id's
// within its requestTTL as of now, with m.pages held: one of a person it holds no copy of
// came since it dropped them, which deleted their file or left it no opening (Keep,
// Forget), so the next round builds them a copy (see reopened).
func (m *sim) reopen(id string) {
	delete(m.reopened, id)
	if at := m.storedMember(id).LastOpened; m.uncopied[id] && !at.IsZero() && m.clock.now().Sub(at) <= requestTTL {
		m.reopened[id] = m.roundsRun
	}
}

// requestTTL is internal/copies' own, how long the copies store counts a member's last
// opening (member.openedLately).
const requestTTL = 30 * 24 * time.Hour

// simStoredMember is what the copies store's file holds of a member, as the simulator reads it.
type simStoredMember struct {
	RefusedSince time.Time        `json:"refusedSince"`
	LastOpened   time.Time        `json:"lastOpened"`
	Manifest     *copies.Manifest `json:"manifest"`
}

// storedMember is id's member as the copies store's file holds it, zero for no file.
func (m *sim) storedMember(id string) (mb simStoredMember) {
	sum := sha256.Sum256([]byte(id))
	data, _ := os.ReadFile(filepath.Join(copiesDir(m.d.stateDir, "coach"), "members", hex.EncodeToString(sum[:])+".json"))
	json.Unmarshal(data, &mb)
	return mb
}

// keptOut is whether Keep Warm leaves p's person out.
func (m *sim) keptOut(p *simPhone) bool {
	return m.keep == keepWarmOff || m.keep == keepWarmOwner && p.person != ""
}

// foundNone is whether the app's answers to the copies as person end their copy, which the
// connector's build waits on for the app to change. It is the app's record, not the
// connector's, so it holds across a restart that forgets the build.
func (m *sim) foundNone(person string) bool {
	a := m.apps["coach"]
	a.mu.Lock()
	defer a.mu.Unlock()
	return a.noCopy[person]
}

// refusalFound is whether the app refuses p's person the start page they opened, and a
// build as them found that refusal by at (see copyApp.refusedAt), so the copies store's
// grace for it began by then, on the computer's clock.
func (m *sim) refusalFound(p *simPhone, at time.Time) bool {
	if m.refused != p.name || m.page != "/" || m.how != "refuses" || m.soft {
		return false
	}
	a := m.apps["coach"]
	a.mu.Lock()
	defer a.mu.Unlock()
	found, ok := a.refusedAt[m.personOf(p)]
	return ok && !found.After(at)
}

// fetchRefusal has the first phone of the person whose start page the app refuses fetch
// its copy directly, as the phone does when opened, if no build as them has found the
// refusal yet, so that settle's hour, which has no write, shows rule 8's own build ending
// the copy.
func (m *sim) fetchRefusal() {
	if m.refused == "" || m.page != "/" || m.how != "refuses" || m.soft {
		return
	}
	for _, p := range m.phones {
		if p.name != m.refused || p.gone >= 0 || !m.named(p) {
			continue
		}
		a := m.apps["coach"]
		a.mu.Lock()
		_, found := a.refusedAt[m.personOf(p)]
		a.mu.Unlock()
		if !found {
			m.note("%s fetches its copy: %d", p.dev.DeviceID, m.send("coach", p.dev, http.MethodGet, copyPath, "").Code)
		}
		return
	}
}

// quietRefusal shows rule 8 on a mailbox that has settled, as the run's own refusals rarely
// last to settle on a phone holding its copy. While the app refuses no one, it refuses the
// start page of the first guest whose phone at the node's name holds their current copy
// and is registered with the connector, and that phone fetches its copy directly. With no
// write since, each of the person's registered phones that had a copy holds off within rule
// 8's worst case on an unloaded link, 46 minutes, and a round.
func (m *sim) quietRefusal() {
	i := slices.IndexFunc(m.phones, func(p *simPhone) bool {
		return p.person != "" && p.gone < 0 && p.start == "/" && m.named(p) && !m.regGone(p.key) && !m.isUnmapped(p) && !m.keptOut(p) && !m.rootless(m.personOf(p)) && m.current(p)
	})
	if m.refused != "" || i < 0 {
		return
	}
	g := m.phones[i]
	m.refuseAs(g, "refuses")
	m.note("%s fetches its copy: %d", g.dev.DeviceID, m.send("coach", g.dev, http.MethodGet, copyPath, "").Code)
	began := m.clock.now()
	m.live(47 * time.Minute)
	for _, p := range m.phones {
		if kind, off := m.holdsOff(p); p.gone < 0 && p.had && !off && m.named(p) && !m.regGone(p.key) && m.refusalFound(p, began) && !m.roomHeld() {
			m.fail("47 minutes after %s's direct fetch found the app refusing its person's start page, with no write since, %s's slot holds %q (off invariant)", g.dev.DeviceID, p.dev.DeviceID, kind)
		}
	}
}

// holdsOff is whether p's slot holds off, or removed for an owner's phone whose
// registration is gone, which wipes its copy too, or a copy that does as an off does there.
func (m *sim) holdsOff(p *simPhone) (string, bool) {
	sealed := m.relay.object(slotOf(m.t, p.device))
	man, ok := m.openAs(p, sealed)
	return man.Kind, m.isOff(p, man, ok, sealed)
}

// isOff is whether man, p's slot as it opened from sealed (ok if it held one), is a record
// that takes the copy back (see holdsOff): off, removed for an owner's phone, or a copy
// without the start page the phone opens the app at that leaves it holding none, as take
// would leave it now (rule B).
func (m *sim) isOff(p *simPhone, man mailbox.Manifest, ok bool, sealed []byte) bool {
	switch {
	case !ok:
		return false
	case man.Kind == mailbox.KindOff || man.Kind == mailbox.KindRemoved && p.person == "":
		return true
	case man.Kind != mailbox.KindCopy || slices.ContainsFunc(man.Entries, func(e mailbox.Entry) bool { return e.Path == p.start }):
		return false
	}
	h := *m.heldOf(p)
	m.takeInto(&h, p, sealed, true)
	return h.person == ""
}

// invite opens an invite no one claims, whose starter the mailbox keeps.
func (m *sim) invite() {
	m.made++
	name := fmt.Sprintf("I%d", m.made)
	res, err := m.createInvite(name)
	m.note("invite %s: signed %v, %v", name, res.Invite.Signed, err)
	if err == nil {
		m.follow(res)
	}
}

// cancel cancels an open invite.
func (m *sim) cancel() {
	m.d.sh.mu.Lock()
	var open []string
	for _, inv := range m.d.sh.st.Invites {
		if inv.open() {
			open = append(open, inv.ID)
		}
	}
	m.d.sh.mu.Unlock()
	if len(open) == 0 {
		return
	}
	id := open[m.rng.IntN(len(open))]
	_, _, err := m.d.cancelInvite(id)
	m.note("cancel %s: %v", id, err)
}

func (m *sim) note(format string, args ...any) {
	m.did = append(m.did, m.clock.now().Format("15:04 ")+fmt.Sprintf(format, args...))
}

// fail reports a broken invariant with the steps that led to it, once a sequence each.
func (m *sim) fail(format string, args ...any) {
	m.t.Helper()
	msg := fmt.Sprintf(format, args...)
	if m.expected != "" && msg == m.expected {
		m.expected = ""
		return
	}
	check := "other"
	for _, c := range []string{"(invariant 1)", "(invariant 2)", "(invariant 3)", "(invariant 4)", "(invariant 5)", "(invariant 6)", "(L1, invariant 1)", "(L2, invariant 2)", "(L5, invariant 5)", "(ruling 5)", "(probe invariant)", "(index invariant)", "(off invariant)", "(registry invariant)", "(stale-seq bound)", "(P1)", "(P2)", "(P3)", "(cost property)", "(convergence)", "(kept room)", "(kept room outcome)", "(limit)"} {
		if strings.Contains(msg, c) {
			check = c
		}
	}
	if !m.failed[check] {
		m.failed[check] = true
		m.t.Errorf("seed %d: %s\nsteps:\n  %s", m.seed, msg, strings.Join(m.did, "\n  "))
	}
}

// relayNow is the relay's clock.
func (m *sim) relayNow() time.Time { return m.clock.now().Add(m.back + m.skew) }

// realNow is real time, the computer's clock plus how far it was set back. The world's
// deadlines run on it, as the connector's waits run on its boot clock, so a clock set back
// or ahead neither stretches nor cuts them (seed 7002858): a gap's end (see gap) and the
// wait after a busy or stale answer (see waiting). A relay's window runs on relayNow.
func (m *sim) realNow() time.Time { return m.clock.now().Add(m.back) }

// real is the real time w went at (see realNow).
func (w simPut) real() time.Time { return w.clock.Add(w.back) }

// waiting is whether the connector still waits out mailboxRetry after w's answer.
func (m *sim) waiting(w simPut) bool { return m.waitingAt(w, m.realNow()) }

// waitingAt is whether the connector still waited out mailboxRetry after w's answer at at,
// in real time. The simulator's busy and stale answers carry no Retry-After, nor does a put
// with no answer, so each wait is mailboxRetry from the put.
func (m *sim) waitingAt(w simPut, at time.Time) bool { return at.Sub(w.real()) < mailboxRetry }

// began is the real time the round answered follows began: the last round the loop ran, if
// its requests began at from or later, or now with none since (a scene's from).
func (m *sim) began(from int) time.Time {
	if n := len(m.timed); n > 0 && m.timed[n-1].reqs >= from {
		return m.timed[n-1].from.Add(m.timed[n-1].back)
	}
	return m.realNow()
}

// connectorReading is the connector's reading of the relay's clock now: the last Date
// moved on by the boot clock since (relayNowLocked, as fakeRelay.dated models it), which a
// relay clock that drifted since leaves off the relay's, and zero before any answer since
// a start.
func (m *sim) connectorReading() time.Time {
	m.relay.mu.Lock()
	defer m.relay.mu.Unlock()
	return m.connectorReadingLocked()
}

// connectorReadingLocked is connectorReading with relay.mu held.
func (m *sim) connectorReadingLocked() time.Time {
	if m.relay.boot == nil || m.relay.last.IsZero() {
		return time.Time{}
	}
	return m.relay.last.Add(m.relay.boot() - m.relay.lastBoot)
}

// connectorPace is the pace the connector is in when the relay's clock reads at and the
// connector's reading of it reached reading. It begins a pace by its reading (budget and
// store) and stays in the pace it reached while the relay's clock is back within one
// (nowLocked), so that's the reading's pace when it's the one after the relay's, and the
// relay's otherwise. paced and watch both judge by it.
func connectorPace(at, reading time.Time) time.Time {
	pace := at.Truncate(mailboxPace)
	if ahead := reading.Truncate(mailboxPace); ahead.Equal(pace.Add(mailboxPace)) {
		return ahead
	}
	return pace
}

// keptSpent is whether the relay day spent its writes kept for revocations, 1,000 unless
// the run keeps fewer, so it turns them back until its end too.
func (m *sim) keptSpent(day time.Time) bool {
	m.relay.mu.Lock()
	defer m.relay.mu.Unlock()
	return m.relay.kept[day] >= cmp.Or(m.relay.keep, 1_000)
}

// roomHeld is whether the relay turned a revocation or empty starter back for the room it
// keeps for them, on a relay day not yet a retry past its end: the connector holds every
// one until that day's 00:00 (see mailboxPlan), so none is owed before.
func (m *sim) roomHeld() bool {
	now := m.relayNow()
	return slices.ContainsFunc(m.puts, func(w simPut) bool {
		return w.refused && revoking(w.kind) && now.Before(w.at.UTC().Truncate(24*time.Hour).Add(24*time.Hour+mailboxRetry))
	})
}

// heldWakes checks invariant 6 through a revocation's own 429 for the day: it holds every
// revocation, but no wake, so on a pool of their own the wakes landed revocations owe go
// as the hour allows, unless the relay fails them: down, cut or refusing wakes (no other
// mode touches a wake). One owed and allowed as two ticks in a row end went in neither's
// round.
func (m *sim) heldWakes() {
	was := m.askable
	m.askable = map[string]bool{}
	proof, refused := m.d.pilot.current()
	if _, _, _, revocations := m.d.pilot.box.held(m.d.pilot.relayTime(m.clock.now()), proof); refused || !revocations || m.mode == "down" || m.mode == "cut" || m.wokeNo() {
		return
	}
	for key, slot := range m.d.pilot.box.ledger.Read().Slots {
		if w := slot.Wake; w != nil && m.askedBefore(w.To) < 2 {
			if was[key] {
				m.fail("pace %s, slot %s: with revocations held for the room kept for them, a landed revocation's record went in no wake as the hour allowed (invariant 6)", paceName(m.relayNow()), key)
			}
			m.askable[key] = true
		}
	}
}

// wokeNo is whether the relay refused a wake within the retry the connector waits out
// before it asks again (see gate).
func (m *sim) wokeNo() bool { return m.realNow().Sub(m.wakeNo) <= mailboxRetry+time.Minute }

// left is the day's writes the relay has left at now.
func (m *sim) left(now time.Time) int {
	m.relay.mu.Lock()
	defer m.relay.mu.Unlock()
	return max(m.relay.writes-m.relay.wrote[now.UTC().Truncate(24*time.Hour)], 0)
}

// share is what the pace at now may spend of left: left over the paces to the relay's 00:00.
func share(now time.Time, left int) int {
	pace := now.Truncate(mailboxPace)
	paces := int(pace.UTC().Truncate(24*time.Hour).Add(24*time.Hour).Sub(pace) / mailboxPace)
	return (left + paces - 1) / paces
}

// paceName names now's pace for a failure.
func paceName(now time.Time) string { return now.Truncate(mailboxPace).UTC().Format("Jan 2 15:04") }

// busy has the owner on three phones or more, writing every few minutes for one to two
// hours, so their stale slots outrun a short share pace after pace (invariant 2).
func (m *sim) busy() {
	owners := 0
	for _, p := range m.phones {
		if p.person == "" && p.gone < 0 {
			owners++
		}
	}
	for ; owners < 3; owners++ {
		m.made++
		m.register(Identity{Login: ownerID.Login, Name: "Alex", DeviceID: fmt.Sprintf("nOwner%d", m.made)}, "Alex", "")
	}
	// Bodies may take a while to upload, so rounds run long.
	if m.rng.IntN(2) == 0 {
		m.slow = time.Duration(30+m.rng.IntN(90)) * time.Second
	}
	m.note("busy, with uploads taking %v a body", m.slow)
	defer func() { m.slow = m.forcedSlow }()
	for end := m.clock.now().Add(time.Duration(60+m.rng.IntN(60)) * time.Minute); m.clock.now().Before(end); {
		m.write("coach")
		m.live(time.Duration(2+m.rng.IntN(4)) * time.Minute)
	}
}

// burst gives the app four guests or more and an owner's phone, then has the owner write
// as the relay's next pace begins and remove up to four guests in the same minute, so the
// removals' records may take more than the pace's share ahead of the owner's copy
// (invariant 1).
func (m *sim) burst() {
	guests := 0
	for _, p := range m.phones {
		if p.person != "" && p.gone < 0 {
			guests++
		}
	}
	for ; guests < 4; guests++ {
		m.guest()
	}
	if m.pick(false) == nil {
		m.made++
		m.register(Identity{Login: ownerID.Login, Name: "Alex", DeviceID: fmt.Sprintf("nOwner%d", m.made)}, "Alex", "")
	}
	m.live(20 * time.Minute)
	now := m.relayNow()
	m.live(now.Truncate(mailboxPace).Add(mailboxPace).Sub(now))
	m.note("burst")
	m.write("coach")
	for range 1 + m.rng.IntN(4) {
		p := m.pick(true)
		if p == nil {
			break
		}
		m.drop(p)
	}
	m.live(time.Duration(2+m.rng.IntN(15)) * time.Minute)
}

// deploy has the app's start page name k new scripts, up to 3 times the pace's share, and
// every phone that reaches it open it, which the copies then carry once a write through
// the app says it changed. A copy takes at most half the relay's day, since a real one of
// copies.maxRequests paths takes about 5% of a purchase's 5,000 writes. A larger copy that
// still fits the writes left goes too (see send), which
// TestMailboxBudgetSendsACopyNeedingMostOfTheWritesLeft covers.
func (m *sim) deploy() {
	now := m.relayNow()
	k := 1 + m.rng.IntN(max(3*share(now, m.left(now)), 1))
	k = max(min(k, m.relay.writes/2-4-int(m.apps["coach"].scripts.Load())), 0) // "/", app.js, data.json and the manifest
	m.note("deploy %d scripts", k)
	to := m.apps["coach"].scripts.Add(int64(k))
	for _, p := range m.phones {
		if p.gone < 0 && m.named(p) {
			m.opens(p)
			for i := to - int64(k); i < to; i++ {
				m.send("coach", p.dev, http.MethodGet, fmt.Sprintf("/js/%d.js", i+1), "")
			}
		}
	}
	m.write("coach")
	m.live(time.Minute)
}

func (m *sim) guest() *simPhone {
	m.made++
	name := fmt.Sprintf("G%d", m.made)
	dev := Identity{Tagged: true, Tags: []string{guestTag}, DeviceID: "n" + name, DeviceName: strings.ToLower(name) + "-phone"}
	res, err := m.createInvite(name)
	if err != nil {
		m.t.Fatal(err)
	}
	link := m.follow(res)
	app, _ := m.d.cfg.Find("coach")
	if code, out := claimApp(m.t, m.d, dev, link.Key, app); code != 200 {
		m.t.Fatalf("claim: %d %v", code, out)
	}
	waitFor(m.t, func() bool { return keyDeleted(m.d, res.Invite.ID) }, "the spent key to be deleted")
	return m.register(dev, name, res.Invite.Person)
}

// createInvite opens an invite for name. The relay takes its starter's name before it
// returns, with the empty starter put tells by inviting.
func (m *sim) createInvite(name string) (shareResult, error) {
	m.mu.Lock()
	m.inviting = true
	m.mu.Unlock()
	defer func() {
		m.mu.Lock()
		m.inviting = false
		m.mu.Unlock()
	}()
	return m.d.createInvite(guestRef{To: name}, "coach", "terminal", false)
}

// follow keeps the starter of the invite made as res, as scene.follow does, and returns
// its link.
func (m *sim) follow(res shareResult) InviteLink {
	link, _ := parseInviteLink(res.Link)
	signer, _ := base64.RawURLEncoding.DecodeString(linkField(m.t, res.Link, "sign"))
	object, key := seal.Starter(sha256.Sum256([]byte(link.Key)), link.Host)
	m.mu.Lock()
	m.starters[push.BoxStarter+"/"+object] = &starter{link: link, key: key, signer: signer}
	m.mu.Unlock()
	return link
}

// register has a phone register with the app and open it, and returns it. One the
// connector answers with an error isn't followed: the phone would try again at its next
// start.
func (m *sim) register(dev Identity, name, person string) *simPhone {
	dv := newDevice(m.t, fmt.Sprintf("%02x", m.made))
	p := &simPhone{phone: &phone{device: dv, app: "coach", name: name, want: mailbox.KindCopy}, dev: dev, person: person, gone: -1, host: m.d.node("coach").DNSName(), start: "/"}
	if m.srng.IntN(6) == 0 {
		p.start = homePage
	}
	if m.startAt != "" {
		p.start = m.startAt
	}
	m.tmu.Lock()
	m.tailnet[dev.DeviceID] = true
	m.tmu.Unlock()
	rec := m.send("coach", dev, http.MethodPost, pushPath, dv.body(true))
	m.note("%s registers %s: %d", name, dev.DeviceID, rec.Code)
	if rec.Code != http.StatusOK {
		m.mu.Lock()
		m.denied[slotOf(m.t, dv)] = p
		m.mu.Unlock()
		return p
	}
	m.opens(p)
	m.mu.Lock()
	m.phones = append(m.phones, p)
	m.mu.Unlock()
	return p
}

// registerAgain has a phone that still reaches the app register again with its same key,
// as at its next start, and open the app half the time: after push.json was lost, while an
// off is in doubt, or with nothing changed at all. One holding the app at a name the node
// has no more reaches nothing.
func (m *sim) registerAgain(p *simPhone) {
	if !m.named(p) {
		return
	}
	m.clock.add(time.Second) // a phone starts after the round before it, never in the same instant
	rec := m.send("coach", p.dev, http.MethodPost, pushPath, p.device.body(true))
	m.note("%s registers %s again with its key: %d", p.name, p.dev.DeviceID, rec.Code)
	if rec.Code == http.StatusOK && m.rng.IntN(2) == 0 {
		m.opens(p)
	}
}

// startAgain has each phone due since push.json was lost register again.
func (m *sim) startAgain() {
	var later []simAgain
	for _, a := range m.again {
		switch {
		case a.step > m.steps, a.p.gone < 0 && !a.p.replaced && !m.named(a.p): // the latter once the node has its name again
			later = append(later, a)
		case a.p.gone < 0 && !a.p.replaced:
			m.registerAgain(a.p)
		}
	}
	m.again = later
}

// rekey has a phone that still has the app take a new key, with no removal. At the name it
// holds the app at, as after the app is reinstalled, the new registration takes the old
// one's place, and the phone reads only the new key's slot (rule 1). At a name the node
// took since, as when invited there again, the phone adds the app a second time: the new
// key's entry joins, and the old one keeps reading its slot.
func (m *sim) rekey() {
	if p := m.pick(m.rng.IntN(3) > 0); p != nil {
		m.newKey(p)
	}
}

// newKey has p's phone take a new key at the node's name now (see rekey).
func (m *sim) newKey(p *simPhone) {
	m.made++
	q := &simPhone{phone: &phone{device: newDevice(m.t, fmt.Sprintf("%02x", m.made)), app: "coach", name: p.name, want: mailbox.KindCopy}, dev: p.dev, person: p.person, gone: -1, host: m.d.node("coach").DNSName(), start: p.start}
	rec := m.send("coach", p.dev, http.MethodPost, pushPath, q.device.body(true))
	m.note("%s registers %s with a new key at %s: %d", p.name, p.dev.DeviceID, q.host, rec.Code)
	m.mu.Lock()
	// The phone keeps its new key whatever the answer: a new key answered with an error is
	// denied, never followed.
	for _, o := range slices.Clone(m.phones) {
		if o.dev.DeviceID != q.dev.DeviceID || o.host != q.host {
			continue
		}
		// It reads only the new key's slot there: the old one retires either way.
		o.replaced = true
		m.phones = slices.DeleteFunc(m.phones, func(r *simPhone) bool { return r == o })
		m.replaced = append(m.replaced, o)
		// No phone reads the retired slot, so it is stale for no one (invariant 1).
		if s := m.slots[slotOf(m.t, o.device)]; s != nil {
			s.since = time.Time{}
		}
		delete(m.slots, slotOf(m.t, o.device))
		// The phone wipes its copy store there as it takes the new key, so its new slot starts
		// with nothing to answer for. The app at another name keeps its own.
		delete(m.holding, o.at())
	}
	if rec.Code != http.StatusOK {
		m.denied[slotOf(m.t, q.device)] = q
		m.mu.Unlock()
		return
	}
	m.phones = append(m.phones, q)
	m.mu.Unlock()
	m.opens(q)
}

// unsavedRegistration has a phone register while push.json can't be saved: the connector
// answers 500, though it holds the registration, and copies to it, until it stops. Then it
// crashes, push.json saving again or not, and the phone tries again with the same key at
// its next start.
func (m *sim) unsavedRegistration() {
	if _, failing := m.failing["push.json"]; !failing {
		m.disk("push.json")
	}
	var p *simPhone
	if m.rng.IntN(3) > 0 {
		p = m.guest()
	} else {
		m.made++
		p = m.register(Identity{Login: ownerID.Login, Name: "Alex", DeviceID: fmt.Sprintf("nOwner%d", m.made)}, "Alex", "")
	}
	if slices.Contains(m.phones, p) {
		return
	}
	m.live(time.Duration(1+m.rng.IntN(20)) * time.Minute)
	if m.rng.IntN(2) == 0 {
		m.disk("push.json")
	}
	m.note("crash")
	m.restart(false, true)
	m.clock.add(time.Second)
	rec := m.send("coach", p.dev, http.MethodPost, pushPath, p.device.body(true))
	m.note("%s registers %s again with its key: %d", p.name, p.dev.DeviceID, rec.Code)
	if rec.Code != http.StatusOK {
		return
	}
	m.opens(p)
	slot := slotOf(m.t, p.device)
	m.mu.Lock()
	defer m.mu.Unlock()
	delete(m.denied, slot)
	if p.had = m.deniedHad[slot]; p.had {
		p.as = m.personOf(p)
	}
	m.phones = append(m.phones, p)
}

// lostUnsaved is the road design C closed: an owner's phone with a copy is deleted from the
// tailnet while push.json can't be saved, so the guest sync forgets its registration in
// memory alone, and its removal lands. A crash then brings the registration back from
// push.json, still unsaved, and the start's first sync only notes the device missing, as
// the guest sync's relist does, so the start's first round holds it. The next sync forgets
// it (the redesign doc's residual for an owner's phone whose removal went while the
// connector held no registration for it). It returns the phone.
func (m *sim) lostUnsaved() *simPhone {
	if _, failing := m.failing["push.json"]; failing {
		m.disk("push.json") // so the phone's registration saves
	}
	p := m.owner()
	m.live(time.Duration(2+m.rng.IntN(10)) * time.Minute)
	m.disk("push.json")
	if m.loseOf(p) == nil {
		return p
	}
	m.live(time.Duration(5+m.rng.IntN(20)) * time.Minute)
	// One whose removal hadn't landed may take a copy and its wake past the start (the
	// residual for push.json unsavable, then a stop), which the checks don't excuse.
	if !slices.ContainsFunc(m.puts, func(w simPut) bool { return w.who == p.dev.DeviceID && w.kind == mailbox.KindRemoved && w.landed() }) {
		return p
	}
	m.note("crash")
	delete(m.lost, p.dev.DeviceID)
	m.restart(false, true)
	m.lost[p.dev.DeviceID] = true
	m.live(3 * time.Minute) // past the next sync, which forgets it
	return p
}

// pick is a phone that still reaches the app, a guest's or the owner's, or nil.
func (m *sim) pick(guest bool) *simPhone {
	var out []*simPhone
	for _, p := range m.phones {
		if p.gone < 0 && (p.person != "") == guest && !m.isUnmapped(p) {
			out = append(out, p)
		}
	}
	if len(out) == 0 {
		return nil
	}
	return out[m.rng.IntN(len(out))]
}

// drop has the app remove p's person: each of their phones that still reaches it is owed
// a removal from the relay's next request.
func (m *sim) drop(p *simPhone) {
	m.note("remove %s", p.person)
	m.backUp(p.person)
	from := m.requests()
	m.scene.remove(p.person)
	m.pages.Lock()
	m.uncopy(m.personOf(p)) // the removal's sweep (daemon.revoke) deletes their copies
	m.pages.Unlock()
	m.tmu.Lock()
	defer m.tmu.Unlock()
	for _, q := range m.phones {
		if q.person == p.person && q.gone < 0 {
			q.gone, q.want = from, mailbox.KindRemoved
			delete(m.tailnet, q.dev.DeviceID)
		}
		if q.person == p.person && q.cut {
			q.cut, q.want = false, mailbox.KindRemoved
		}
	}
}

func (m *sim) remove() {
	p := m.pick(true)
	if p == nil {
		return
	}
	m.drop(p)
	// Revocations never wait (invariant 6): with the day's pools spent but for the room kept
	// for revocations, or the day's writes or the pace's spent, the removal's record lands
	// and its wake goes within a round, as the hour allows.
	now := m.relayNow()
	left, spent := m.left(now), 0
	for _, w := range m.puts {
		if w.at.Truncate(mailboxPace).Equal(now.Truncate(mailboxPace)) && w.counts && !revoking(w.kind) {
			left, spent = max(left, w.left), spent+1
		}
	}
	// Past the room kept for them, a revocation's own 429 holds every revocation to the day's
	// end, this removal too, but no wake (see heldWakes).
	if m.keptSpent(now.UTC().Truncate(24 * time.Hour)) {
		return
	}
	if !(m.ahead && m.mode == "") && m.mode != "spent" && (m.mode != "" && m.mode != "full" || m.left(now) > 0 && spent < share(now, left)) {
		return
	}
	m.live(time.Minute)
	rec := m.d.pilot.box.ledger.Read()
	for _, q := range m.phones {
		// A slot whose removal failed waits out its retry (see revoke).
		if q.person != p.person || !q.had || m.d.pilot.box.waiting(slotOf(m.t, q.device), mailbox.KindRemoved, "coach", m.clock.sinceBoot()) {
			continue
		}
		if man, ok := m.open(q); !ok || man.Kind != mailbox.KindRemoved {
			m.fail("pace %s, slot %s: with the copies' pools, the day's writes or the pace's spent, the slot holds %q a round after the removal (invariant 6)%s", paceName(now), q.dev.DeviceID, man.Kind, map[bool]string{true: ", with the index refused stale"}[m.ahead])
		} else if w := rec.Slots[slotOf(m.t, q.device)].Wake; w != nil && m.askedBefore(w.To) < 2 && !m.wokeNo() {
			m.fail("pace %s, slot %s: with the copies' pools, the day's writes or the pace's spent, the removal record went in no wake a round after the removal (invariant 6)", paceName(now), q.dev.DeviceID)
		}
	}
}

// simBackup is the state folder's sharing.json, push.json and app copies as a backup
// taken just before person's removal holds them.
type simBackup struct {
	dir, person string
	names       map[string]string // each phone's name by device as the backup was taken
	puts        int               // len(m.puts) as it was taken, or -1 when its ledger may be older (see oldSave)
	uncopied    map[string]bool   // m.uncopied as it was taken
}

func (m *sim) backUp(person string) {
	dir := m.t.TempDir()
	for _, f := range []string{sharingFileName, "push.json", "mailbox.json", filepath.Join("copies", "coach")} {
		if _, err := os.Stat(filepath.Join(m.d.stateDir, f)); err == nil {
			copyTree(m.t, filepath.Join(m.d.stateDir, f), filepath.Join(dir, f))
		}
	}
	names := map[string]string{}
	for _, p := range m.phones {
		names[p.dev.DeviceID] = p.name
	}
	puts := len(m.puts)
	if m.oldSave || m.unsaved {
		puts = -1
	}
	m.pages.Lock()
	m.backup = &simBackup{dir, person, names, puts, maps.Clone(m.uncopied)}
	m.pages.Unlock()
}

// simRestored is a whole-folder restore's guest brought back (see restoreFolder).
type simRestored struct {
	phones     []*simPhone
	puts, from int // the PUTs and relay requests before it
	last       int // the relay requests before the last round it answered since
}

// restoreFolder has the owner restore the whole state folder, sharing.json, push.json, the
// app's copies and mailbox.json, from the backup taken just before the last removal, once
// that removal's record landed at each phone it reached, and start the connector again.
// Only a backup that nothing but the removal changed sharing.json since is restored, as
// the simulator follows no guest a restore forgets. The removed guest is one again, on a
// device the tailnet deleted, so the app node's map lacks it, and the restored ledger
// names their slots as holding copies: each of their phones is owed an off or a removed
// record with its wake within two sweeps and mailboxRetry (see answered). The
// registry and the ledger go back too: every phone registers again at its next start, as
// after losePush, and the ledger starts behind what landed (see oldSave).
//
// It can't reach a guest removed before the backup who was invited again on the same
// phone after it and took a copy, so the restored ledger says removed
// while the relay holds that copy: the simulator never invites a device again, and a claim
// since the backup leaves the folder unrestored.
func (m *sim) restoreFolder() {
	b := m.backup
	if b == nil || len(m.failing) > 0 {
		return
	}
	var phones []*simPhone
	for _, p := range m.phones {
		if p.person != b.person {
			continue
		}
		if man, ok := m.peek(p); p.gone < 0 || p.had && (!ok || man.Kind != mailbox.KindRemoved) {
			return
		}
		phones = append(phones, p)
	}
	for _, f := range []string{sharingFileName, "push.json", "mailbox.json"} {
		if info, err := os.Stat(filepath.Join(b.dir, f)); err == nil && info.IsDir() {
			return // it couldn't be saved as the backup was taken (see unsave)
		}
	}
	was, err := loadSharingState(filepath.Join(b.dir, sharingFileName))
	if err != nil {
		m.t.Fatal(err)
	}
	m.d.sh.mu.Lock()
	now := m.d.sh.st
	m.d.sh.mu.Unlock()
	if len(was.Guests) != len(now.Guests) || len(was.Invites) != len(now.Invites) {
		return
	}
	for i, g := range now.Guests {
		w := was.Guests[i]
		if w.DeviceID != g.DeviceID || w.Person != g.Person || w.DeviceGone != g.DeviceGone || len(w.MovedFrom) != len(g.MovedFrom) ||
			(w.RemovedAt == nil) != (g.RemovedAt == nil || g.Person == b.person) {
			return
		}
	}
	for i, inv := range now.Invites {
		if w := was.Invites[i]; w.ID != inv.ID || w.State != inv.State || w.KeyID != inv.KeyID || w.Joined != inv.Joined {
			return
		}
	}
	m.backup = nil
	m.note("restore the state folder from before %s's removal", b.person)
	// It undoes a rename made since the backup, so each phone expects the name it had as the backup was taken.
	for _, p := range m.phones {
		if name, ok := b.names[p.dev.DeviceID]; ok {
			p.name = name
		}
	}
	m.d.node("coach").copies.Flush()
	m.pages.Lock()
	m.uncopied, m.reopened = maps.Clone(b.uncopied), map[string]int{} // reopened as the restored store says, below
	m.pages.Unlock()
	for _, f := range []string{sharingFileName, "push.json", "mailbox.json", filepath.Join("copies", "coach")} {
		os.RemoveAll(filepath.Join(m.d.stateDir, f))
		if _, err := os.Stat(filepath.Join(b.dir, f)); err == nil {
			copyTree(m.t, filepath.Join(b.dir, f), filepath.Join(m.d.stateDir, f))
		}
	}
	// The restored ledger predates the bodies that landed since the backup, so its first
	// index drops those the relay still holds, and the copies that name them go again.
	var rec mailbox.Record
	if data, err := os.ReadFile(filepath.Join(m.d.stateDir, "mailbox.json")); err == nil {
		json.Unmarshal(data, &rec)
	}
	backed := map[string]bool{}
	for _, c := range rec.Bodies {
		backed[push.BoxBody+"/"+c.Name] = true
	}
	m.relay.mu.Lock()
	m.unbacked = map[string]bool{}
	for name := range m.relay.box {
		if strings.HasPrefix(name, push.BoxBody+"/") && !backed[name] {
			m.unbacked[name] = true
		}
	}
	m.relay.mu.Unlock()
	// The connector starts again from what the folder holds now.
	st, err := loadSharingState(filepath.Join(m.d.stateDir, sharingFileName))
	if err != nil {
		m.t.Fatal(err)
	}
	reg, err := push.OpenRegistry(filepath.Join(m.d.stateDir, "push.json"))
	if err != nil {
		m.t.Fatal(err)
	}
	m.d.sh.mu.Lock()
	m.d.sh.st = st
	m.d.sh.mu.Unlock()
	m.d.pilot.reg = reg
	m.tmu.Lock()
	for _, p := range phones {
		p.restored = true // the app node's map lacks it again from here (see mapRead)
	}
	m.tmu.Unlock()
	m.revived[b.person], m.oldSave = true, true
	// A refusal the restored copies store holds no date for, as one a build found since the
	// backup, ages from the connector's first build after the restart (the redesign doc's
	// copies store under What is durable, and rule 8), so the app's clock for it begins again
	// too, and the copy it ruled ended is kept until then. The store's file is read, not the
	// app's clock as the backup was taken, since the store saves a change up to a minute after
	// it (see live).
	member := m.storedMember
	a := m.apps["coach"]
	a.mu.Lock()
	for id := range a.refusedAt {
		if member(id).RefusedSince.IsZero() {
			delete(a.refusedAt, id)
			a.noCopy[id] = false
		}
	}
	// A no-store finding leaves the store no date at all, so a person the restored store
	// keeps a copy that lands, as Keeps finds it at the node's name now, keeps it until a
	// build as them finds the no-store again (the redesign doc's restore residual, seed
	// 9731235).
	host := m.d.node("coach").DNSName()
	for id, none := range a.noCopy {
		mb := member(id)
		if _, refused := a.refusedAt[id]; none && !refused && mb.Manifest != nil && m.clock.now().Sub(mb.LastOpened) <= requestTTL && copies.LandsInCopy(mb.Manifest.Entries, host) {
			a.noCopy[id] = false
		}
	}
	a.mu.Unlock()
	// A person a crash's empty copies store left unseen is seen again once the restored store
	// holds an opening of theirs within the store's requestTTL as of now, the window its
	// Keeps reads (member.openedLately in internal/copies), so the copy it keeps them is owed.
	m.pages.Lock()
	for id := range m.unseen {
		if m.clock.now().Sub(member(id).LastOpened) <= requestTTL {
			delete(m.unseen, id)
		}
	}
	for id := range m.uncopied {
		m.reopen(id)
	}
	m.pages.Unlock()
	m.restart(false, true)
	m.restarts[len(m.restarts)-1].from = b.puts // the restart oldSave brings
	m.restored = &simRestored{phones: phones, puts: len(m.puts), from: m.requests()}
	m.loseRegs()
	m.restored.last = m.restored.from
	for _, p := range m.phones {
		if p.gone < 0 {
			m.again = append(m.again, simAgain{p, m.steps + 1 + m.drng.IntN(15)})
		}
	}
}

// restoreRemoved has the owner restore the state folder from the backup taken just before
// the last removal, once that removal's record has landed at each phone it reached, and
// start the connector again. What the removal deleted comes back: the guest's records,
// registrations and copies. The tailnet still lacks their devices, and nothing else goes
// back, so the checks can follow: the guest's phones lost the app (P3, and no push after
// gone), and the connector, which no list tells otherwise, takes them for a guest for the
// rest of the run. A revocation it sends them since, as an off at a Keep Warm change, is
// as good as their removed record.
func (m *sim) restoreRemoved() {
	b := m.backup
	if b == nil || len(m.failing) > 0 {
		return
	}
	var devices []string
	for _, p := range m.phones {
		if p.person != b.person {
			continue
		}
		if man, ok := m.open(p); p.gone < 0 || p.had && (!ok || man.Kind != mailbox.KindRemoved) {
			return
		}
		devices = append(devices, p.dev.DeviceID)
	}
	m.backup = nil
	m.note("restore from before %s's removal", b.person)
	st, err := loadSharingState(filepath.Join(b.dir, sharingFileName))
	if err != nil {
		m.t.Fatal(err)
	}
	m.d.sh.mu.Lock()
	for _, g := range st.Guests {
		if g.Person == b.person && g.RemovedAt == nil && m.d.sh.st.activeGuest(g.DeviceID, g.App) == nil {
			m.d.sh.st.Guests = append(slices.DeleteFunc(m.d.sh.st.Guests, func(h Guest) bool { return h.DeviceID == g.DeviceID && h.App == g.App }), g)
		}
	}
	err = m.d.sh.saveLocked()
	m.d.sh.mu.Unlock()
	if err != nil {
		m.t.Fatal(err)
	}
	if reg, err := push.OpenRegistry(filepath.Join(b.dir, "push.json")); err == nil {
		for _, r := range reg.All() {
			if slices.Contains(devices, r.Device) && len(m.d.pilot.reg.For(r.App, func(q push.Registration) bool { return q.Device == r.Device })) == 0 {
				if err := m.d.pilot.reg.Set(r); err != nil {
					m.t.Fatal(err)
				}
			}
		}
	}
	sum := sha256.Sum256([]byte(Guest{Person: b.person}.UserID()))
	from, to := filepath.Join(b.dir, "copies", "coach"), copiesDir(m.d.stateDir, "coach")
	member := filepath.Join("members", hex.EncodeToString(sum[:])+".json")
	if _, err := os.Stat(filepath.Join(to, member)); errors.Is(err, os.ErrNotExist) {
		if _, err := os.Stat(filepath.Join(from, member)); err == nil {
			copyTree(m.t, filepath.Join(from, member), filepath.Join(to, member))
			id := Guest{Person: b.person}.UserID()
			m.pages.Lock()
			m.uncopied[id] = b.uncopied[id]
			m.reopen(id)
			m.pages.Unlock()
			bodies, _ := os.ReadDir(filepath.Join(from, "bodies"))
			for _, e := range bodies {
				if _, err := os.Stat(filepath.Join(to, "bodies", e.Name())); errors.Is(err, os.ErrNotExist) {
					copyTree(m.t, filepath.Join(from, "bodies", e.Name()), filepath.Join(to, "bodies", e.Name()))
				}
			}
		}
	}
	m.revived[b.person] = true
	m.restart(false, false)
}

// askedBefore is how many wakes the connector asked for the address in the hour before
// the last round: at two, it holds a third back (see wake).
func (m *sim) askedBefore(to push.Address) int {
	box, now := m.d.pilot.box, m.clock.sinceBoot()
	box.mu.Lock()
	defer box.mu.Unlock()
	return len(slices.DeleteFunc(slices.Clone(box.asked[to.ID()]), func(at time.Duration) bool { return at >= now || now-at >= time.Hour }))
}

func (m *sim) move() {
	p := m.pick(true)
	if p == nil {
		return
	}
	ref := guestRef{To: fmt.Sprintf("M%d", m.rng.IntN(1000))}
	if q := m.pick(true); q != nil && q.person != p.person && m.rng.IntN(2) == 0 {
		ref = guestRef{Person: q.person}
	}
	from := m.personOf(p)
	res, err := m.d.moveDevice(p.dev.DeviceID, ref)
	m.note("move %s to %+v: %v", p.dev.DeviceID, ref, err)
	if err != nil {
		return
	}
	// The copies store forgets what the old person opened (copies.Store.Forget), and the
	// new one may never have opened the moved phone's start page.
	to := Guest{Person: res.Person}.UserID()
	m.moved[from], m.moved[to] = true, true
	asked, _ := m.asks(to, homePage)
	m.pages.Lock()
	m.lacks[from] = "forgot"
	if !asked {
		m.lacks[to] = "forgot"
	}
	// Someone new has opened nothing, so the phone holds off until they open the app
	// (protocol.md's "Moving a phone"). A person renamed keeps their ID and all it holds.
	if res.Person != p.person && !slices.ContainsFunc(m.phones, func(q *simPhone) bool { return q != p && q.person == res.Person }) {
		m.unseen[to] = true
		m.uncopy(to)
	}
	// A move to another ID forgets when the old person last opened the app too (Forget), so
	// their other phones get off and no copy until one of them opens it again.
	if res.Person != p.person {
		m.unseen[from] = true
		m.uncopy(from)
	}
	m.pages.Unlock()
	for _, q := range m.phones {
		if q.dev.DeviceID == p.dev.DeviceID {
			q.person, q.name = res.Person, res.To
		}
	}
}

// renew has the purchase renew under a new proof, which the relay's next answer under the
// stored one hands on.
func (m *sim) renew() {
	m.renewals++
	newer := signedTransaction(monthly, wireT0.Add(time.Duration(30*(m.renewals+1))*24*time.Hour))
	m.note("the purchase renews under a new proof")
	proof := m.proofNow()
	m.relay.mu.Lock()
	m.relay.replaced[proof] = newer
	m.relay.mu.Unlock()
	m.live(time.Minute)
}

// proofNow is the proof the connector holds.
func (m *sim) proofNow() string {
	m.d.pilot.mu.Lock()
	defer m.d.pilot.mu.Unlock()
	return m.d.pilot.st.Proof
}

// lose has the guest sync find an owner's phone deleted from the tailnet.
func (m *sim) lose() { m.loseOf(m.pick(false)) }

// loseOf is lose for p, which it returns, or nil when the sync finds no registration of it.
func (m *sim) loseOf(p *simPhone) *simPhone {
	// The sync finds only registered phones: one push.json lost has its removed record already.
	if p == nil || !holdsKey(m.d.pilot.reg.All(), p.key) {
		return nil
	}
	m.note("lose %s", p.dev.DeviceID)
	from := m.requests()
	for _, q := range m.phones {
		if q.dev.DeviceID == p.dev.DeviceID && q.gone < 0 { // the app at each name it holds it at
			q.gone, q.want = from, mailbox.KindRemoved
		}
	}
	m.lost[p.dev.DeviceID] = true
	m.tmu.Lock()
	delete(m.tailnet, p.dev.DeviceID)
	m.tmu.Unlock()
	m.sync()
	return p
}

// sync is the guest sync's sweep, as every 3 minutes.
func (m *sim) sync() {
	m.d.sweepPush(func(reg push.Registration) bool { return !m.lost[reg.Device] })
}

// unmap has the owner delete a guest's device in the admin console while the connector
// holds no working API credential: the tailnet lets the device go, so the app node's map
// lacks it, but no guest sync removes the guest. The phone, logged out of the tailnet,
// reaches the app no more but still reads its slot.
func (m *sim) unmap() {
	p := m.guestPhone()
	if p == nil {
		return
	}
	m.note("the admin console deletes %s, with no working API credential", p.dev.DeviceID)
	m.unmapped[p.dev.DeviceID] = true
	m.tmu.Lock()
	delete(m.tailnet, p.dev.DeviceID)
	m.tmu.Unlock()
}

// glitch has the next sweep's read of the app node's map miss a guest's device, or every
// guest's a third of the time, as a map one read short does: the read after holds them
// again, so none takes an off.
func (m *sim) glitch() {
	p := m.guestPhone()
	if p == nil {
		return
	}
	m.tmu.Lock()
	defer m.tmu.Unlock()
	if m.crng.IntN(3) > 0 {
		m.note("the next map read misses %s", p.dev.DeviceID)
		m.blink[p.dev.DeviceID] = true
		return
	}
	m.note("the next map read misses every guest")
	for _, q := range m.phones {
		if q.person != "" && q.gone < 0 {
			m.blink[q.dev.DeviceID] = true
		}
	}
}

// gap has a policy edit keep every guest's device out of the app node's map, and so from
// the app, for 10 to 50 minutes of real time: each takes an off once two reads lacked it,
// and its copy again once a read holds it.
func (m *sim) gap() {
	until := m.realNow().Add(time.Duration(10+m.crng.IntN(41)) * time.Minute)
	m.tmu.Lock()
	defer m.tmu.Unlock()
	if len(m.hidden) > 0 {
		return
	}
	m.note("a policy edit keeps every guest from the app until %s", until.Add(-m.back).Format("15:04"))
	for _, q := range m.phones {
		if q.person != "" && q.gone < 0 && !m.unmapped[q.dev.DeviceID] {
			m.hidden[q.dev.DeviceID] = until
		}
	}
}

// guestPhone is a guest's phone that reaches the app, drawn by crng, nil for none.
func (m *sim) guestPhone() *simPhone {
	var out []*simPhone
	for _, p := range m.phones {
		if p.gone < 0 && p.person != "" && !m.isUnmapped(p) {
			out = append(out, p)
		}
	}
	if len(out) == 0 {
		return nil
	}
	return out[m.crng.IntN(len(out))]
}

// isUnmapped is whether p's device reaches the app no more: unmap deleted it, or a gap
// keeps it out for now.
func (m *sim) isUnmapped(p *simPhone) bool {
	m.tmu.Lock()
	defer m.tmu.Unlock()
	return m.unmapped[p.dev.DeviceID] || m.realNow().Before(m.hidden[p.dev.DeviceID])
}

// mapped is whether the app node's map holds dev now, under tmu.
func (m *sim) mapped(dev string) bool {
	return m.tailnet[dev] && !m.blink[dev] && !m.realNow().Before(m.hidden[dev])
}

// lacking is whether the last sweep's read of the app node's map lacked p's device.
func (m *sim) lacking(p *simPhone) bool {
	m.tmu.Lock()
	defer m.tmu.Unlock()
	_, ok := m.lack[p.dev.DeviceID]
	return ok
}

// absentAt is whether p's device was absent from the app node's map (see lack) by request
// at, and absent says whether it is at all.
func (m *sim) absentAt(p *simPhone, at int) (by, absent bool) {
	m.tmu.Lock()
	defer m.tmu.Unlock()
	from, ok := m.absentFrom[p.dev.DeviceID]
	return ok && from <= at, ok
}

// mapRead follows a read of the app node's map, any sweep's (a sync's, a revoke's, a move's
// or a start's), as leftMaps' two reads in a row go (see lack), under tmu. A device unmap
// deleted has its phones lose the app once it is absent (see simPhone.cut). A gap's devices
// come back as their gap ends, and blink's after one read.
func (m *sim) mapRead() {
	now, boot, from := m.realNow(), time.Time{}.Add(m.clock.sinceBoot()), m.requests()
	for _, p := range m.phones {
		dev := p.dev.DeviceID
		first, seen := m.lack[dev]
		switch {
		case p.person == "" || p.gone >= 0 && !p.cut && !p.restored:
		case m.mapped(dev):
			if _, ok := m.absentFrom[dev]; ok {
				m.heldAgain[dev] = m.indexes()
			}
			delete(m.lack, dev)
			delete(m.absentFrom, dev)
		case !seen:
			m.lack[dev] = boot
		case boot.Sub(first) >= relistAfter:
			if _, ok := m.absentFrom[dev]; !ok {
				m.absentFrom[dev] = from
			}
		}
	}
	clear(m.blink)
	for dev, until := range m.hidden {
		if !now.Before(until) {
			delete(m.hidden, dev)
		}
	}
	for _, q := range m.phones {
		if _, ok := m.absentFrom[q.dev.DeviceID]; ok && m.unmapped[q.dev.DeviceID] && q.gone < 0 {
			q.gone, q.want, q.cut = from, mailbox.KindOff, true
			m.note("%s lost the app: two sweeps' maps lacked it", q.dev.DeviceID)
		}
	}
}

// netmap is the app node's map: the devices the tailnet holds, as peers (see appNode.peers).
func (m *sim) netmap(context.Context) (*ipnstate.Status, error) {
	m.tmu.Lock()
	defer m.tmu.Unlock()
	st := &ipnstate.Status{BackendState: "Running", Peer: map[key.NodePublic]*ipnstate.PeerStatus{}}
	for dev := range m.tailnet {
		if !m.mapped(dev) {
			continue
		}
		sum := sha256.Sum256([]byte(dev))
		var k key.NodePublic
		if err := k.UnmarshalText([]byte("nodekey:" + hex.EncodeToString(sum[:]))); err != nil {
			return nil, err
		}
		st.Peer[k] = &ipnstate.PeerStatus{ID: tailcfg.StableNodeID(dev), Online: true}
	}
	m.mapRead()
	return st, nil
}

// send is scene.send, but a device unmap deleted or a gap keeps out reaches no app. It
// keeps regLost for a registration call (register, not remove) the connector took:
// answered 200, or 500 for a save that failed. Such a call takes the place of the device's
// registration with another key (Registry.Set keeps one per device and app), so it marks
// lost the key of every followed phone and every denied entry from the same device with
// another key. It counts the call too if it came from an owner's phone, with the
// connector holding the owner's registration with its key after it.
func (m *sim) send(slug string, who Identity, method, path, body string) *httptest.ResponseRecorder {
	m.tmu.Lock()
	cut := m.unmapped[who.DeviceID] || m.realNow().Before(m.hidden[who.DeviceID])
	m.tmu.Unlock()
	if cut {
		rec := httptest.NewRecorder()
		rec.Code = http.StatusBadGateway
		return rec
	}
	rec := m.scene.send(slug, who, method, path, body)
	var call struct {
		Key    string `json:"key"`
		Remove bool   `json:"remove"`
	}
	if method != http.MethodPost || path != pushPath || json.Unmarshal([]byte(body), &call) != nil || call.Remove {
		return rec
	}
	switch rec.Code {
	case http.StatusOK:
		delete(m.regLost, call.Key)
		delete(m.regUnsaved, call.Key)
	case http.StatusInternalServerError:
		m.regUnsaved[call.Key] = true
	default:
		return rec
	}
	for _, p := range m.phones {
		if p.dev.DeviceID == who.DeviceID && p.key != call.Key {
			m.regLost[p.key], m.kept[p.key] = true, false
		}
	}
	for _, q := range m.denied {
		if q.dev.DeviceID == who.DeviceID && q.key != call.Key {
			m.regLost[q.key] = true
		}
	}
	if slices.ContainsFunc(m.d.pilot.reg.All(), func(r push.Registration) bool { return r.Owner && r.Device == who.DeviceID && r.Key == call.Key }) {
		m.calls++
		m.called[call.Key] = m.calls
	}
	return rec
}

// disk has the state file fail every save from now on, as a full disk or a scanner
// holding it does, or puts it back as last saved.
func (m *sim) disk(name string) {
	path := filepath.Join(m.d.stateDir, name)
	if saved, ok := m.failing[name]; ok {
		m.note("%s saves again", name)
		delete(m.failing, name)
		m.restore(path, saved)
		return
	}
	m.note("%s can't be saved", name)
	m.unsaved = m.unsaved || name == "mailbox.json"
	m.oldSave = m.oldSave || name == "mailbox.json"
	saved, _ := os.ReadFile(path)
	m.failing[name] = saved
	m.unsave(path)
}

func (m *sim) unsave(path string) {
	os.Remove(path)
	if err := os.MkdirAll(filepath.Join(path, "x"), 0o700); err != nil {
		m.t.Fatal(err)
	}
}

func (m *sim) restore(path string, saved []byte) {
	os.RemoveAll(path)
	if saved != nil {
		if err := os.WriteFile(path, saved, 0o600); err != nil {
			m.t.Fatal(err)
		}
	}
}

func (m *sim) setRelay(mode string) {
	m.note("relay %q", mode)
	was := m.mode
	m.mode = mode
	m.relay.mu.Lock()
	defer m.relay.mu.Unlock()
	// A day whose writes were spent stays spent until it ends, as the relay's does: the one
	// the mode ends in, and each it kept a write in, answered with none left, which a relay
	// clock set back since may put before it.
	if mode == "spent" && was != "spent" {
		m.keptAt = maps.Clone(m.relay.kept)
	}
	if day := m.relayNow().UTC().Truncate(24 * time.Hour); was == "spent" && mode != "spent" && m.relay.wrote != nil {
		m.relay.wrote[day] = max(m.relay.wrote[day], m.relay.writes)
		for d, n := range m.relay.kept {
			if n > m.keptAt[d] {
				m.relay.wrote[d] = max(m.relay.wrote[d], m.relay.writes)
			}
		}
	}
	m.relay.refuse, m.relay.refuseFor, m.relay.lose, m.relay.room, m.relay.spent, m.relay.refuseAdmitted = nil, m.gate(mode), false, 0, nil, nil
	switch mode {
	case "busy":
		// The relay admits a PUT, charging the day's write, before its box answers busy
		// (relay src/index.ts, store), then gives the write back while the day's refunds last,
		// so a busy PUT lands nothing, a body's as a manifest's, and the connector counts it
		// in its pace either way (Writes.PaceRefused).
		m.relay.refuseAdmitted = func(string) *push.Error {
			return &push.Error{Status: http.StatusServiceUnavailable, Code: push.CodeBusy}
		}
	case "down":
		m.relay.refuse = &push.Error{Status: http.StatusServiceUnavailable, Message: "down"}
	case "lose":
		m.relay.lose, m.readsLost = true, m.grng.IntN(2) == 0
	case "full":
		m.relay.room = 1
	case "spent":
		m.relay.spent = func(string) bool { return true }
	}
}

// restart is the connector starting again from what its files hold, the ledger lost or
// not. A clean stop saves the apps' copies stores first, as each node's close does, and a
// crash saves nothing more: what their members changed since the loop last ran is gone,
// as are their timers. A restart without the ledger comes after a crash.
func (m *sim) restart(lost, crash bool) {
	maps.Copy(m.regLost, m.regUnsaved) // a registration answered 500 may be gone with the registry's unsaved state
	clear(m.regUnsaved)
	if !m.cutting {
		m.cutRow = 0
	}
	m.scan()
	clear(m.tried) // the connector keeps its copies' tries in memory alone (send's order)
	clear(m.tries) // and its revocations' in doubt (boxRound.doubt)
	m.mu.Lock()
	m.copies, m.wakes = map[string][]time.Time{}, map[string][]time.Time{}
	m.mu.Unlock()
	// A ledger lost, or one that fails to save or saves again with no round settled since, and
	// so starts from its last save, takes what only it kept with it (the day's word of its
	// writes goes by what reread finds).
	ledger := filepath.Join(m.d.stateDir, "mailbox.json")
	_, failing := m.failing["mailbox.json"]
	behind := failing || m.oldSave || m.cutting
	lossy := lost || failing || m.oldSave
	if lossy {
		if lost || failing {
			m.note("restart without mailbox.json")
		} else {
			m.note("restart from a mailbox.json saved before what landed since")
		}
		m.restarts = append(m.restarts, simRestart{at: m.relayNow(), puts: len(m.puts), from: -1})
		m.unsaved = true
		// Its slots go with it: the relay keeps what a slot held until the index drops it, and
		// a phone owes its removed record only once a copy lands in its slot again. A ledger
		// that only fails to save starts from its last save, so a slot that save names whose
		// it was keeps its phone owed.
		// A start with no save to read starts over as Rebuilding, as a lost ledger does (the
		// redesign doc's What is durable), so it notes no resends.
		var saved mailbox.Record
		read := false
		if data, failing := m.failing["mailbox.json"]; failing && !lost {
			read = data != nil
			json.Unmarshal(data, &saved)
		} else if data, err := os.ReadFile(ledger); err == nil && !lost {
			read = true
			json.Unmarshal(data, &saved)
		}
		clear(m.gaps) // what the start read decides it again
		if read {
			m.restarts[len(m.restarts)-1].resends = m.resent(saved)
			m.noteGap(saved)
		}
		for _, p := range m.phones {
			p.had = p.had && saved.Slots[slotOf(m.t, p.device)].As != ""
		}
		m.lostLedger()
		if !read {
			clear(m.answeredNames) // it starts over as Rebuilding (see simPut.repeat)
		}
		clear(m.deniedHad)
		// So does the order among guests: none of their copies before it counts (invariant 3).
		for _, s := range m.slots {
			s.landed, s.landedR, s.landedN = time.Time{}, time.Time{}, 0
		}
		clear(m.lasts)
		// And the holds of the starters made so far, and of those built at another name the
		// node had, which only the ledger keeps: the next index drops them.
		for key := range m.starters {
			m.forgot[key] = true
		}
		for key := range m.held {
			m.forgot[key] = true
		}
		clear(m.held)
		m.loseSeqs(nil)
	} else {
		m.note("restart")
	}
	if lost {
		delete(m.failing, "mailbox.json")
		os.RemoveAll(ledger)
	}
	for name, saved := range m.failing {
		m.restore(filepath.Join(m.d.stateDir, name), saved)
	}
	if writes := m.reread(ledger); lossy {
		m.restarts[len(m.restarts)-1].writes = writes
	}
	for slug := range m.d.nodes {
		m.restartCopies(slug, crash)
	}
	// A crash loses what the copies store recorded since it last saved, a start page among
	// them (see live), so the phone has no copy until it opens that page again, and an
	// opening, so a person whose only one lately it was has none until they open the app.
	for _, p := range m.phones {
		asked, _ := m.asks(m.personOf(p), homePage)
		_, opened := m.d.node("coach").copies.Requests(m.personOf(p))
		m.pages.Lock()
		if why := m.lacks[m.personOf(p)]; crash && p.start == homePage && (why == "" || why == "relearn") && !asked {
			m.lacks[m.personOf(p)] = "forgot"
		}
		if crash && opened.IsZero() && !m.wordless[m.personOf(p)] {
			m.unseen[m.personOf(p)] = true
			m.uncopy(m.personOf(p))
		}
		m.pages.Unlock()
	}
	// A registry whose last save worked starts again from exactly what it held.
	regPath, held := filepath.Join(m.d.stateDir, "push.json"), m.d.pilot.reg.All()
	_, statErr := os.Stat(regPath)
	saved := statErr == nil && !m.d.pilot.reg.Unsaved()
	p, err := openPilot(m.d.stateDir)
	if err != nil {
		m.t.Fatal(err)
	}
	if loaded := p.reg.All(); saved && !reflect.DeepEqual(loaded, held) {
		m.fail("a start loaded a registry that differs from the one the last save left: held %d registrations, loaded %d (registry invariant)", len(held), len(loaded))
	}
	m.t.Cleanup(p.counts.close)
	p.relay.Base, p.now, p.wake.boot = m.relay.URL, m.clock.now, m.clock.sinceBoot
	m.d.pilot = p
	m.startCall, m.startPuts = m.calls, len(m.puts)
	clear(m.waits)
	m.moves = append(m.moves, simMove{at: m.realNow(), skew: m.skew, start: true})
	m.noteMarks()
	m.relay.mu.Lock()
	m.started, m.relay.last = m.relay.delivered, time.Time{} // the new start has no Date yet
	m.fresh, m.roundSeq = true, p.box.seq                    // its seqs start from its ledger's (see bounded)
	m.relay.mu.Unlock()
	for name := range m.failing {
		m.unsave(filepath.Join(m.d.stateDir, name))
	}
	_, m.oldSave = m.failing["mailbox.json"] // the new start's ledger is what it read
	// The start's first list shows every open invite's key (see sharing.doubted), and the
	// load's sweep reads the app node's map, which vouches for the devices the tailnet holds.
	// What the maps lacked before the start counts again from the start's first read.
	m.d.sh.mu.Lock()
	m.d.sh.vouched, m.d.sh.lacked, m.d.sh.keyed, m.d.sh.mapMissed, m.d.sh.away = nil, nil, nil, nil, nil
	for _, inv := range m.d.sh.st.Invites {
		if inv.open() {
			m.d.sh.keyLocked(inv.ID)
		}
	}
	m.d.sh.mu.Unlock()
	m.tmu.Lock()
	clear(m.lack)
	clear(m.absentFrom)
	clear(m.heldAgain)
	m.tmu.Unlock()
	m.d.sweepPush(nil) // as the daemon's load does
	now := m.relayNow()
	left := m.left(now)
	p.box.mu.Lock()
	// A lost answer's mark outlasts a clean start, whose ledger keeps the word it overstated.
	m.overstated = (behind || m.overstated) && p.box.writes.Day == now.Unix()/86_400 && p.box.writes.Left > left
	p.box.mu.Unlock()
	p.pokeMailbox()
	m.sync() // the mailbox's first round waits for it
}

// reread rebuilds the simulator's view of the day's word of its writes from the ledger the
// connector is about to open, at every start. A reading the ledger doesn't hold is gone, and
// so is the start's word of the relay's day, which is then owed a probe of its own (the probe
// invariant). Only a save that failed since it was heard, or a ledger lost, may lose it:
// a start that finds a reading missing otherwise failed to save it. It returns the word and
// the floors the ledger holds, none for a ledger it can't read.
func (m *sim) reread(ledger string) mailbox.Writes {
	var rec mailbox.Record
	data, err := jsonfile.ReadFile(ledger)
	if err == nil {
		err = json.Unmarshal(data, &rec)
	}
	w := rec.Writes
	holds := func(day time.Time) bool {
		return err == nil && w.Day == day.Unix()/86_400 && w.For == proofSum(m.proof)
	}
	if m.reading.ok && !holds(m.reading.day) {
		// A later day's word, as a 429's spend saves, leaves the old reading of no use.
		if later := err == nil && w.Day > m.reading.day.Unix()/86_400; !later && !m.unsaved {
			m.fail("a start found the ledger without the day's word of its writes, heard for %s with %d left, and no save failed since (probe invariant)", m.reading.day.Format("Jan 2"), m.reading.left)
		}
		m.reading = simReading{}
	} else if m.reading.ok {
		// The word the ledger kept, which can miss writes the relay counted: a crash before
		// the settle saves leaves it high, as the connector goes by it.
		m.reading.left = w.Left
	}
	if day := m.relayNow().UTC().Truncate(24 * time.Hour); m.unsaved && !holds(day) {
		m.probed = map[time.Time]bool{}
		if m.probes[day] > 0 { // the day's first probe is owed anyway
			m.wiped[day]++
		}
	}
	_, m.unsaved = m.failing["mailbox.json"]
	return w
}

// losePush is the connector starting again with push.json lost: the phones keep the app
// and their access, the owner's their copies (see kept), and all register again at their
// next start, each 1 to 15 steps later. A phone whose slot at the relay already holds
// removed lost its copy before, whatever a ledger that missed a save says.
func (m *sim) losePush() {
	m.note("push.json is lost")
	m.loseRegs()
	delete(m.failing, "push.json")
	os.RemoveAll(filepath.Join(m.d.stateDir, "push.json"))
	m.restart(false, false)
	slots := m.d.pilot.box.ledger.Read().Slots
	for _, p := range m.phones {
		slot := slots[slotOf(m.t, p.device)]
		man, held := m.peek(p)
		m.kept[p.key] = p.gone < 0 && p.person == "" && slot.Kind == mailbox.KindCopy && slot.Owed.IsZero() && !(held && man.Kind == mailbox.KindRemoved)
		if p.gone < 0 {
			m.again = append(m.again, simAgain{p, m.steps + 1 + m.rng.IntN(15)})
		}
	}
}

// loseSeqs notes the seqs the relay holds that a ledger lost its word of: every one, or
// with saved, the ones the relay took since it held saved.
func (m *sim) loseSeqs(saved map[string]int64) {
	m.relay.mu.Lock()
	defer m.relay.mu.Unlock()
	for name, seq := range m.relay.seqs {
		if was, ok := saved[name]; saved == nil || !ok || seq != was {
			m.lostSeqs[name] = seq
		}
	}
}

// cut restarts the connector from the ledger as the probe's answer left it, the round's
// settle lost: it keeps the day's word, as conn-m saves it on the answer (the probe
// invariant), and the copies that landed in the round go again.
func (m *sim) cut() {
	m.crash, m.cutRow = 0, m.cutRow+1
	m.note("the connector stops between the probe's answer and the round's settle")
	for key, s := range m.slots {
		if s.landedN > m.cutPut {
			m.unsettled[key] = true
		}
	}
	for _, w := range m.puts[min(m.cutPut, len(m.puts)):] {
		if w.slot != "" && w.counts && !w.refused && !w.busy && !w.stale {
			m.unlearned[w.slot] = true
		}
	}
	m.restore(filepath.Join(m.d.stateDir, "mailbox.json"), m.failing["mailbox.json"])
	delete(m.failing, "mailbox.json")
	reading := m.atProbe
	m.loseSeqs(m.cutSeqs)
	// The probe's answer saved the ledger whole, as the cut comes only while it saves, so
	// what's lost is the settle's, which unsettled and unlearned note.
	m.oldSave, m.cutting = false, true
	m.restart(false, true)
	m.cutting = false
	m.reading, m.restarts = reading, append(m.restarts, simRestart{at: m.relayNow(), puts: len(m.puts), from: -1})
}

// simTick is how often live runs the loop, which mailboxLoop runs every 10 seconds
// on its ticker: a round comes within one of a device's pace ending.
const simTick = time.Minute

// taken is the PUTs so far, read under m.mu, which put appends them under on the fake
// relay's handler goroutine. None is still going when a tick returns: the round's PUTs are
// synchronous on this goroutine, each waiting on its answer (boxRound.store's Put), and the fake
// relay answers, or aborts for a cut or a lost answer, only after putHook returns
// (newFakeRelay's handler). Nothing gives up on a PUT sooner: the round's context
// ends only at a stop, which no tick makes, and the cap is checked between PUTs. The HTTP
// client's own request timeout, at least 20 seconds (requestTimeout, in push.Relay.do), runs on
// the wall clock, and put spends none of it waiting: the slow link moves the simulator's
// clock (put's m.clock.add) and put sleeps on nothing, so a PUT takes no real time to
// speak of on any runner. So the lock changes no value. It shows the race detector, which
// sees no order through the loopback socket, that put's appends came first.
func (m *sim) taken() []simPut {
	m.mu.Lock()
	defer m.mu.Unlock()
	return m.puts
}

// live runs the loop for d, a tick at a time, with the guest sync every 3 minutes, and
// checks what the relay holds after each round.
func (m *sim) live(d time.Duration) {
	var last time.Time
	poke := false // a poke seen waiting as a step began, any step since the last round's
	for end := m.clock.now().Add(d); m.clock.now().Before(end); {
		// A copies store saves a change 30 seconds on by a timer of its own, which the
		// simulator's clock outruns, so each minute saves what the one before changed: a
		// crash loses what changed since the loop last ran (see restart).
		for _, n := range m.d.nodes {
			n.copies.Flush()
		}
		poked, owing, indexes, was, from := len(m.d.pilot.box.poke) > 0, m.d.pilot.box.owing, m.indexes(), m.clock.now(), m.requests()
		poke = poke || poked
		m.relay.mu.Lock()
		m.fresh, m.roundSeq = true, m.d.pilot.box.seq
		m.relay.mu.Unlock()
		m.notePlan()
		first := len(m.taken())
		m.tickAt = was.Add(simTick)
		m.ticks++
		m.relay.mu.Lock()
		planned := m.turnLocked(false).at.Add(simTick) // the plan's reading, a tick on, as the clock moves before it
		m.relay.mu.Unlock()
		round := m.tick(simTick)
		m.mu.Lock()
		m.book("")
		m.mu.Unlock()
		// While the relay is down or cut every request fails, so a round that made one left
		// something undone and restamped box.undone, past any poke before it.
		failed := round && m.requests() > from && (m.mode == "down" || m.mode == "cut")
		if round {
			puts := m.taken()[first:]
			deferred := len(puts) > 0 && !slices.ContainsFunc(puts, func(w simPut) bool { return !revoking(w.kind) }) && slices.ContainsFunc(puts, func(w simPut) bool {
				return m.plan.waits[w.slot] != map[bool]string{true: mailbox.KindStarter, false: w.kind}[w.kind == simEmpty]
			})
			handedOn := false
			if n := len(puts); n > 0 && puts[n-1].cut {
				w := puts[n-1]
				failed := w.end // the reading as its failure ended: the computer's clock standing in, or the dated reading on from it
				if !w.reading.IsZero() {
					failed = w.reading.Add(w.end.Sub(w.clock))
				}
				m.d.pilot.box.mu.Lock()
				paceAt := m.d.pilot.box.writes.PaceAt
				m.d.pilot.box.mu.Unlock()
				handedOn = !paceIn(failed, paceAt).Equal(paceIn(planned, m.plan.paceAt))
			}
			m.timed = append(m.timed, simRound{from: was.Add(simTick), to: m.clock.now(), rel: m.back + m.skew, back: m.back, first: first, last: first + len(puts), reqs: from, deferred: deferred, tick: m.ticks, handedOn: handedOn, rebuild: m.plan.rebuilding})
			m.pages.Lock()
			m.roundsRun++
			m.pages.Unlock()
		}
		m.noteKeepOffs()
		m.noteMarks()
		// A round ends at its settle, whose Ledger.Edit saves the whole ledger when the file
		// takes it, unless its index fails other than by a rate limit, which only a relay down
		// or cut does (spent rate-limits it, busy and lose answer it): a round that sends none
		// settles in any mode. One whose builds ran past its timeout ends before its settle, so
		// clearing here can only count a later start more strictly.
		if _, failing := m.failing["mailbox.json"]; round && !failing && (m.mode != "down" && m.mode != "cut" || m.indexes() == indexes) {
			m.oldSave, m.cutRow = false, 0
		}
		ran := m.indexes() > indexes
		if ran {
			m.rounds++
		}
		m.judgePlan(ran)
		if round {
			m.timed[len(m.timed)-1].moved, m.timed[len(m.timed)-1].handOn = maps.Clone(m.movedOut), m.handOn
		}
		if m.clock.now().Minute()%3 == 0 {
			m.sync()
		}
		m.scan()
		m.watch()
		if m.crash == 2 {
			m.cut()
		}
		m.converge(m.clock.now().Sub(was))
		m.heldWakes()
		if !ran {
			poke = poke && !failed // a failed round that sent no index took the poke all the same
			continue
		}
		// While the relay fails, rounds come 5 minutes apart at most often, but for those a
		// poke or a newly owed revocation brings. A poke that lands in a round's own step,
		// after its plan, brings the next (boxRound.due's box.poked past box.undone's gen),
		// however many steps between drain the channel and run none, so it counts from any
		// step after the last round's, as the channel showed it as the step began.
		if (m.mode == "down" || m.mode == "cut") && !poke && !m.owedAnew(owing) && !last.IsZero() && m.clock.now().Sub(last) < mailboxRetry {
			m.fail("rounds %v apart while failing", m.clock.now().Sub(last))
		}
		last, poke = m.clock.now(), false
		if (m.mode == "" || m.mode == "full" || m.mode == "spent") && !m.roomHeld() {
			m.answered(from)
		}
	}
}

// owedAnew is whether the round just run, which the relay failing left undone, held a
// revocation the undone round before it didn't, given the ones that round held (see due).
func (m *sim) owedAnew(owing map[string]string) bool {
	for key, sum := range m.d.pilot.box.owing {
		if owing[key] != sum {
			return true
		}
	}
	return false
}

// saturated is the span of s's wait to now the link had no room for it, on the relay's
// clock, both zero for none. It is the chain of rounds the loop ran back to back up to now,
// the last at the tick now follows and each before it at the tick after the one before's
// end, as a round its cap cut is due at once (see boxRound.due), back to the first after s
// went stale. In each, every PUT up to s's own copy ranks at or ahead of that copy in send's
// order: a body never landed before by its sum that s's copy lacks, a revocation or an empty
// starter, which go ahead of every copy, and for a guest also a body never landed that an
// owner's copy names and an owner's manifest but one refused stale at the very seq the
// relay holds (simPut.equal), as send's first key puts every owner's copy ahead of every
// guest's (boxRound.send's sort of due). Anything else ends the chain: a body sent again, one only a
// starter or a copy behind s's names (another owner's too, since the simulator keeps no turn
// exact enough to rank owners among themselves, see m.tried), and any other manifest. A
// product that sends guests first, or that sends an owner's landed manifest again at the seq
// the relay holds ahead of the guests each round, reds past it. One sent again under a fresh
// seq ranks ahead, as the product's own resends do (overtake's, a cut's copies), and takes no
// time on the slow link. An equal seq can also be a ledger that lost its word landing on the
// relay's seq, which ends the chain: that adds only a false red.
//
// Each round in it ends for one of the product's reasons, a closed list, and a round ending
// for any other ends the chain uncredited:
//
//	(i)   the cap: the round ends on a body that took it to roundTimeout, the
//	      store's errRoundCap (boxRound.capped), or on what store lets past the cap
//	      after that body, the manifest of a copy it named and that manifest's resend
//	      after a stale answer (see capped). A product that holds a copy's manifest a
//	      round past its bodies after a cap reds past it, at the direct check (capCheck).
//	(ii)  a revocation's first try: the round sent revocations and empty starters alone
//	      and dropped its jobs for the next (mailboxRound, r.deferred), by box.waits as the plan
//	      began (see simRound.deferred). A product that drops the jobs of the round after
//	      too, with no first try in it, reds past it.
//	(iii) the hand-on for s: judgePlan found the round moved s's copy to the next by its
//	      turn's pace (boxRound.send's pace check, see sim.movedOut). A product that moves a guest's
//	      copy a round with its turn in the plan's pace reds past it. A round that sent no PUT
//	      at all, as every copy's turn read past the plan, is a link of no length, from its
//	      start to its end, and the next round starts at the next tick. One that hands s's copy
//	      on to the pace the round before it already handed it on to is no link.
//	(iv)  s's own copy landing, which ends the chain, and the span with it at that
//	      copy's PUT, past the cap too when s's last body went before it in the round
//	      (see capped). A product that holds a guest's manifest a round after a cap reds
//	      past it.
//
// A chain none of whose rounds ended by (i) credits nothing. The span runs from the chain's
// first round's start, or since if later, to its last one's end. Invariant 2 counts s's
// paces from its since moved on by its length, invariants 1 and 5 judge no wait it covers
// whole (see filled), and convergence counts none of it (see covers). Invariants 1, 2 and 5
// read the chain that ends now, so a chain that breaks takes its credit with it, and
// anything the walk can't rank, such as another guest ahead of s by turn, drops earlier
// credit while s is still stale, which only adds false reds. Convergence subtracts each
// tick's own stretch as the tick runs, so what was covered stays credited after the chain
// ends. So a product whose round after a cap waits five minutes past roundTimeout (see
// boxRound.due) reds invariant 2 at once, and convergence, which allows an hour of wait
// uncovered, only hours later if ever.
func (m *sim) saturated(s *simSlot) (from, to time.Time) {
	key := ""
	for k, o := range m.slots {
		if o == s {
			key = k
		}
	}
	if key == "" || len(m.timed) == 0 || !m.timed[len(m.timed)-1].from.Equal(m.tickAt) {
		return
	}
	ahead := func(w simPut) bool { return m.aheadOf(s, key, w) }
	capped, next := false, m.tickAt
rounds:
	for i := len(m.timed) - 1; i >= 0; i-- {
		r := m.timed[i]
		puts, end := m.puts[r.first:r.last], r.to
		_, moved := r.moved[key]
		if next.Sub(r.to) > simTick {
			break
		}
		if len(puts) == 0 {
			// (iii) in a round that sent no PUT: a zero-length link, the next round at the
			// next tick. One right after another hand-on of s's copy to the same pace is no
			// link, as that one's next round planned in the pace its turn read.
			again := false
			if i > 0 && r.from.Sub(m.timed[i-1].to) <= simTick {
				_, again = m.timed[i-1].moved[key]
				again = again && m.timed[i-1].handOn.Equal(r.handOn)
			}
			if !moved || again || r.to.Add(r.rel).Before(s.since) {
				break
			}
			from, next = r.from.Add(r.rel), r.from
			if to.IsZero() {
				to = end.Add(r.rel)
			}
			continue
		}
		if !r.to.Add(r.rel).After(s.since) {
			break
		}
		own := slices.IndexFunc(puts, func(w simPut) bool { return w.slot == key && w.kind == mailbox.KindCopy })
		if own >= 0 {
			if !to.IsZero() || !puts[own].landed() {
				break
			}
			puts, end = puts[:own], puts[own].clock
		}
		if slices.ContainsFunc(puts, func(w simPut) bool { return !ahead(w) }) {
			break
		}
		switch {
		case own >= 0, r.deferred, moved:
		case m.capped(r):
			capped = true
		default:
			break rounds
		}
		from, next = r.from.Add(r.rel), r.from
		if to.IsZero() {
			to = end.Add(r.rel)
		}
	}
	if !capped {
		return time.Time{}, time.Time{}
	}
	if from.Before(s.since) {
		from = s.since
	}
	return from, to
}

// capped is whether round r ended by the cap: its last put ended at or past roundTimeout,
// whatever its kind. store checks the cap as each write starts (boxRound.capped), so once a put
// ends past it the only writes that may still start are the manifest of the copy in flight and
// that manifest's resend after a stale answer (see capCheck), and each is then the round's last
// put. Either kind of capped round reads the same whether the cap or a skip left a slot out, so
// a skip is caught by order, never by how the round ended: by the walk for a copy that fits in
// a round, and for a long copy only when it costs a pace, by L1 on the dry pace and L2 as dry
// paces pile up. An order inversion inside a round that costs the skipped copy no pace goes
// unseen by the simulator. The order between classes is the first key of the due queue's sort
// in boxRound.send, which reads no copy's length (only the last key, a tie-break among copies
// level on every other, counts the bytes a copy still uploads), and the product's unit tests
// hold it: TestMailboxBudgetCopyThatStopsReachingAfterABodyTakesItsFloor and
// TestMailboxRebuildWaitsForACutCopy each red when a lower class's copy goes ahead within a
// round. Length counts after the sort, where a copy the pace's share can't carry steps aside
// for one it can, and L1 and L2 judge that by the pace.
func (m *sim) capped(r simRound) bool {
	return r.last > r.first && !m.puts[r.last-1].end.Before(r.from.Add(roundTimeout))
}

// cutBetween is whether the cap ended round r on a body that took it to roundTimeout (see
// capped), so the write it stopped was its copy's next body or another copy's.
func (m *sim) cutBetween(r simRound) bool {
	return r.last > r.first && m.puts[r.last-1].kind == "body" && m.capped(r)
}

// capCheck judges the rounds watch hasn't read by the round's cap (boxRound.capped and
// store). No PUT starts at or past roundTimeout, on the boot clock as capped reads it, but
// the manifest of a copy whose own write left in the round, and its resend after a stale
// answer: by the round's order, the put right after its last body, when that body names its
// slot, and that manifest's resend right after it. Whose write a body was the puts don't
// say, and a body two copies share names both, so the order alone tells the copy whose write
// it was from one that needed only its manifest (TestMailboxSimulatorPastTheCapAManifestOnlyCopyWaits).
// And a round the cap ended on a body the relay stored, the last write naming its
// slot before that slot's manifest, carried the manifest too: every body that copy needed
// was on the relay, so store let it past the cap. A start before the manifest forgets the
// round and judges none.
func (m *sim) capCheck() {
	for _, r := range m.timed[m.capRead:] {
		puts := m.puts[r.first:r.last]
		for i, w := range puts {
			if w.clock.Sub(r.from) < roundTimeout {
				continue
			}
			j := i - 1
			if w.again && j > 0 && puts[j].kind != "body" && puts[j].slot == w.slot {
				j--
			}
			if w.kind == "body" || j < 0 || puts[j].kind != "body" || !slices.Contains(puts[j].namers, w.slot) {
				m.fail("round from %s: a %s PUT at %s started %s into the round, past roundTimeout, for no copy whose own write left in it", r.from.UTC().Format("15:04:05"), w.kind, w.slot, w.clock.Sub(r.from))
			}
		}
	}
	m.capRead = len(m.timed)
	// A manifest that a round the cap ended left for a later one: the last write naming its
	// slot before it ended a capped round.
	names := func(o simPut, slot string) bool {
		return o.kind == "body" && slices.Contains(o.namers, slot) || o.kind != "body" && o.slot == slot
	}
	for ; m.capPut < len(m.puts); m.capPut++ {
		at, w := m.capPut, m.puts[m.capPut]
		if w.kind == "body" || revoking(w.kind) || w.again {
			continue
		}
		i := slices.IndexFunc(m.timed, func(r simRound) bool { return r.first <= at && at < r.last })
		if i < 0 || slices.ContainsFunc(m.puts[m.timed[i].first:at], func(o simPut) bool { return names(o, w.slot) }) {
			continue
		}
		for j := i - 1; j >= 0; j-- {
			r := m.timed[j]
			if !slices.ContainsFunc(m.puts[r.first:r.last], func(o simPut) bool { return names(o, w.slot) }) {
				continue
			}
			// A shared last body reads as the write of each copy that names it. The copy that
			// owned it sends its manifest next, so a capped round ends on that body only when
			// that manifest was held, and the slot named may be another phone's.
			b := m.puts[r.last-1]
			if b.kind == "body" && slices.Contains(b.namers, w.slot) && b.stored() && !b.cut && m.capped(r) && !slices.ContainsFunc(m.restarts, func(x simRestart) bool { return x.puts >= r.last && x.puts <= at }) {
				m.fail("round from %s: the cap ended it on a body of the copy at %s that the relay stored, its last write before the manifest, which went only in the round from %s", r.from.UTC().Format("15:04:05"), w.slot, m.timed[i].from.UTC().Format("15:04:05"))
			}
			break
		}
	}
}

// filled is whether saturated's span for s covers a wait from start to end whole, by the
// loop's ticks rather than the second: from the first tick a round could start at in the
// wait, at or after start, or s's since if later, to the end. The loop ticks a tick after a
// round's end, so a span from before start plus a tick leaves no round run in the wait
// before it, and a tick the product let pass without a round leaves the wait uncovered.
func (m *sim) filled(s *simSlot, start, end time.Time) bool {
	from, to := m.saturated(s)
	if s.since.After(start) {
		start = s.since
	}
	return !to.IsZero() && from.Before(start.Add(simTick)) && !to.Before(end)
}

// covers is how much of the wait from start to end saturated's span for s covers.
func (m *sim) covers(s *simSlot, start, end time.Time) time.Duration {
	from, to := m.saturated(s)
	if to.IsZero() || !to.After(start) || !from.Before(end) {
		return 0
	}
	if from.After(start) {
		start = from
	}
	if to.Before(end) {
		end = to
	}
	return end.Sub(start)
}

// aheadOf is whether w, in a round that ran while s's copy at key was owed, took no room
// from it as the walk ranks (see saturated): one ranksAhead puts first that isn't a body
// the relay held for this connector, by its sum, as it went (see simPut.resent).
func (m *sim) aheadOf(s *simSlot, key string, w simPut) bool {
	return !(w.kind == "body" && w.resent) && m.ranksAhead(s, key, w)
}

// ranksAhead is whether w goes before s's copy at key in the walk's order: a revocation
// or empty starter, a body of its own or, for a guest's, of an owner's copy, or an owner's
// copy manifest for a guest's.
func (m *sim) ranksAhead(s *simSlot, key string, w simPut) bool {
	switch o := m.slots[w.slot]; {
	case revoking(w.kind):
		return true
	case w.kind == "body":
		return slices.ContainsFunc(w.namers, func(k string) bool {
			o := m.slots[k]
			return k == key || s.guest && o != nil && !o.guest
		})
	case w.kind == mailbox.KindCopy:
		return s.guest && o != nil && !o.guest && !w.equal
	}
	return false
}

// The progress rule. A copy longer than one round on a slow link spans capped rounds, the
// budget's holds between them and the idle ticks after, so the walk above (saturated), whose
// credit is all or nothing across a chain, can't follow it. Such a slot is long (see
// simSlot.long) from the end of a capped round that held a fresh put for it, and from then
// on its paces are judged by what went up for it. A pace is owed from t0, the latest of its
// start, since and the device's due on the relay's clock (relayAt(due(last)+simTick), as
// invariant 1 owes a short copy), and is wet when the slot's manifest landed in it or its
// fresh puts in it outnumbered its repeats (see fresh and simPut.repeat), dry otherwise. A
// round ends for the slot (see endedFor) by the cap, deferred, or handing its copy on by its
// turn's pace. Each pace is judged once it is over, never at a tick inside it, as a hold's
// own tick ends a round with no puts. While the slot is long:
//
//	L1 (invariant 1): every pace owed is wet, unless (a) a jump, a step back or a pace the
//	   clock drifted back into skips it, as the walk's do (short days, failing modes and
//	   the failing slot end since or are skipped as before), or t0 is at or past its end,
//	   or since falls within a tick of it, so no tick could serve it, (b) every round run in it
//	   while the slot was owed ended for it or on a write the relay failed, back to back
//	   within that pace, whoever's bodies it carried (see jammed), but a capped round begun
//	   at or past t0 with guests' copies alone counts for no owner's slot, since owners sort
//	   first, so an owner's copy that sent nothing in it was held at its turn or wasn't due
//	   (see guestsFilled), or (c) invariant 4's count has the pace's share spent and the
//	   slot's class floor taken by another copy, with each write charged as store charges it
//	   (see excused and byAnswer).
//	L2 (invariant 2): its consecutive dry paces, counted from the later of t0 and its last
//	   wet pace, stay at or under n, the bounded wait's n. It takes no excuse, and counts no
//	   pace jammed ahead of the slot: (b) by rounds that ended for it, with every counted
//	   body put inside the pace a fresh one for a copy ranksAhead puts before it (see
//	   jammedAhead).
//	L3 (printed, gating nothing): a budget hold on its paced key in a pace where that
//	   count leaves two writes of share or more. It sees no pace with no puts.
//	L5 (invariant 5): after a day that ran short, one of the 2 paces from the relay's
//	   00:00 is wet.
//
// Convergence counts a long slot's wet paces, and those jammed ahead of it, as covered
// whole (see longWait).

// fresh is whether w carries the copy at slot key forward: a body the ledger names there
// that the relay answered 2xx and that is no repeat (simPut.repeat), or the slot's copy
// manifest landing.
func fresh(w simPut, key string) bool {
	if w.kind == "body" {
		return w.said && !w.repeat && slices.Contains(w.namers, key)
	}
	return w.kind == mailbox.KindCopy && w.slot == key && w.stored()
}

// isLong is whether s's copy is long (see simSlot.long): it hasn't landed, and since hasn't
// started again since it went long.
func (m *sim) isLong(s *simSlot) bool {
	return s != nil && s.long && !s.since.IsZero() && s.since.Equal(s.longAt)
}

// keyOf is s's slot.
func (m *sim) keyOf(s *simSlot) string {
	for k, o := range m.slots {
		if o == s {
			return k
		}
	}
	return ""
}

// lastCopy is s's last copy, on the relay's clock and in real time: its landing, or, with
// none since the ledger started over, as a new key's, its phone's last copy tried since the
// start, whose pace holds it across the device's keys (job.paced).
func (m *sim) lastCopy(s *simSlot) (last, lastR time.Time) {
	last, lastR = s.landed, s.landedR
	if s.landedN == 0 && !m.tried[s.who].at.IsZero() {
		for _, w := range slices.Backward(m.puts) {
			if w.kind == mailbox.KindCopy && w.who == s.who && !w.refused && !w.stale { // the put its pace stamped
				return w.at, w.real()
			}
		}
	}
	return last, lastR
}

// wroteDue is the relay's clock as the pace's first round began, when mayCopy's write arm
// (mailbox.go 378 to 379) lets s's copy go in it though its last copy isn't a pace old:
// that copy wasn't early (see early), a write reached the app since its build, and no
// request of anyone's reached the app in the mailboxAfterWrite before the round's boot.
// Zero when it doesn't, or with no round begun in the pace yet. A write is since the build
// once it comes after the copy's first put of the round it landed in, as the round builds
// before it sends any put (mailboxRound), and one after the round began but before that put
// may be in the copy. The quiet minute takes no slack, because both sides compare the
// round's boot with the app's last request, the boot clock moving as real time does (see
// due), and the agreement check showed them equal. A request at the boot itself came after
// the round began, as a tick runs its round at once (scene.tick). Openings count against
// the quiet minute but never as a write since the build, as the record can't tell one
// (see simAsked). Read as possible false reds: a refused body the ledger names under no key
// of the slot, which early misses, and a budget or until hold set in the pace's first round.
func (m *sim) wroteDue(s *simSlot) time.Time {
	key, n := m.keyOf(s), s.landedN-1
	if s.landedN == 0 && !m.tried[s.who].at.IsZero() {
		for i, w := range slices.Backward(m.puts) {
			if w.kind == mailbox.KindCopy && w.who == s.who && !w.refused && !w.stale { // the put lastCopy reads
				n = i
				break
			}
		}
	}
	first := slices.IndexFunc(m.timed, func(r simRound) bool { return !r.from.Add(r.rel).Before(m.paceAt) })
	if n < 0 || first < 0 || m.early(s.who, key, n) {
		return time.Time{}
	}
	built := m.puts[n].real()
	if i := slices.IndexFunc(m.timed, func(r simRound) bool { return r.first <= n && n < r.last }); i >= 0 {
		r := m.timed[i]
		k := slices.IndexFunc(m.puts[r.first:n+1], func(w simPut) bool {
			return w.kind == "body" && slices.Contains(w.namers, key) || w.kind == m.puts[n].kind && w.who == s.who
		})
		built = m.puts[r.first+k].real()
	}
	r := m.timed[first]
	boot := r.from.Add(r.back)
	m.mu.Lock()
	asked := m.asked
	m.mu.Unlock()
	since := slices.ContainsFunc(asked, func(a simAsked) bool { return a.write && a.real.After(built) && a.real.Before(boot) })
	if !since || slices.ContainsFunc(asked, func(a simAsked) bool { return a.real.After(boot.Add(-mailboxAfterWrite)) && a.real.Before(boot) }) {
		return time.Time{}
	}
	return r.from.Add(r.rel)
}

// early is whether the device's pace reads early as the copy put at m.puts[n] left it
// (boxRound.pace and charge, mailbox.go 2314 to 2333): it was refused, the answer to the
// device's copy before it since the last start, which empties paced, came within
// mailboxPace of its own, or another came after it. Each of the device's manifests counts
// as an answer whatever it was, and each refused body named for its slot, as more answers
// make it early only more often. One put before the last start reads early, as the start
// left the device unpaced (see due).
func (m *sim) early(who, key string, n int) bool {
	answer := func(w simPut) bool {
		return w.kind == mailbox.KindCopy && w.who == who || w.kind == "body" && w.refused && slices.Contains(w.namers, key)
	}
	if n < m.startPuts || m.puts[n].refused || slices.ContainsFunc(m.puts[n+1:], answer) {
		return true
	}
	at := m.puts[n].end.Add(m.puts[n].back)
	for _, w := range slices.Backward(m.puts[m.startPuts:n]) {
		if answer(w) {
			return at.Sub(w.end.Add(w.back)) < mailboxPace
		}
	}
	return false
}

// goneLong marks each slot that a capped round since the last watch held a fresh put for
// long, its paces judged from that round's. A slot whose since was zero then, as its phone
// still read the copy before as current, is marked as watch sets its since (see longSince).
func (m *sim) goneLong() {
	for _, r := range m.timed[m.longed:] {
		if !m.capped(r) {
			continue
		}
		for _, w := range m.puts[r.first:r.last] {
			keys := w.namers
			if w.kind != "body" {
				keys = []string{w.slot}
			}
			for _, k := range keys {
				if s := m.slots[k]; s != nil && !s.since.IsZero() && !m.isLong(s) && fresh(w, k) {
					m.markLong(s, r)
				}
			}
		}
	}
	m.longed = len(m.timed)
}

// longSince marks s, at key, long as watch sets its since, from the first capped round that
// held a fresh put for it since its last landing and since it last stopped being stale (see
// unstale): goneLong read that round while s's since was zero.
func (m *sim) longSince(s *simSlot, key string) {
	for _, r := range m.timed[:m.longed] {
		if r.first < s.longN || !m.capped(r) {
			continue
		}
		if slices.ContainsFunc(m.puts[r.first:r.last], func(w simPut) bool { return fresh(w, key) }) {
			m.markLong(s, r)
			return
		}
	}
}

// markLong marks s long from capped round r (see simSlot.long).
func (m *sim) markLong(s *simSlot, r simRound) {
	_, lastR := m.lastCopy(s)
	s.long, s.longAt, s.next, s.dry = true, s.since, r.from.Add(r.rel).Truncate(mailboxPace), 0
	if s.t0 = m.relayAt(m.due(lastR).Add(simTick)); s.t0.Before(s.since) {
		s.t0 = s.since
	}
}

// unstale ends s's since other than by a landing, for longSince.
func (m *sim) unstale(s *simSlot) {
	if !s.since.IsZero() {
		s.since, s.longN = time.Time{}, len(m.puts)
	}
}

// wetIn is whether the copy at key had a wet pace from start to end, by the relay's clock:
// its manifest landed, or its fresh puts outnumbered its repeats.
func (m *sim) wetIn(key string, start, end time.Time) bool {
	n := 0
	for _, w := range m.puts {
		switch {
		case w.at.Before(start) || !w.at.Before(end):
		case w.kind == "body" && w.said && w.repeat && slices.Contains(w.namers, key):
			n--
		case w.kind == "body" && fresh(w, key):
			n++
		case fresh(w, key):
			return true
		}
	}
	return n > 0
}

// endedFor is whether round r ended for the copy at key as the walk credits: by the cap,
// deferred, or handing the copy on by its turn's pace (simRound.moved).
func (m *sim) endedFor(r simRound, key string) bool {
	_, moved := r.moved[key]
	return m.capped(r) || r.deferred || moved
}

// failedOn is whether round r ended on a write the relay failed, its last put the failing
// slot's, which the relay cut and which counts none (see failingGuest), and that failure
// ended in a later pace than the round's plan. A cut is no push.Error, so send goes on past
// it, and the copies after it go to the next round by their turn's pace (boxRound.send's
// pace check), which judgePlan can't record for a round with a put that counts none. A
// cut that ends inside the plan's pace hands nothing on, so the round has room for the copy.
func (m *sim) failedOn(r simRound) bool {
	return r.handedOn
}

// jammed is the rounds that left the link no room for the copy at key from start to end
// (L1's excuse b), none if they didn't: a round ran at every tick of it, back to back, and
// each ended for the copy, or, with failed, on a write the relay failed (see failedOn).
// Rounds before start lend it nothing. Back to back is mailboxLoop's: its ticker runs
// throughout, so a round that ends finds the next tick waiting (or one at most a tick on),
// and the next round, if one is due, goes at that tick. live runs the loop a step of
// simTick at a time, and the walk may move the clock between two steps (a phone starting
// takes a second, see registerAgain) while the product's ticker goes on, so a round comes
// at the loop's next tick when its tick is the one after the round before's, whatever the
// clock read between. The first comes within a tick of start, or at the tick after a round
// that ended at start.
func (m *sim) jammed(key string, start, end time.Time, failed bool) (rounds []simRound) {
	next, tick := start, -1
	for _, r := range m.timed {
		from, to := r.from.Add(r.rel), r.to.Add(r.rel)
		if !to.After(start) || !from.Before(end) {
			tick = -1
			if to.Equal(start) {
				tick = r.tick
			}
			continue
		}
		if from.Sub(next) > simTick && r.tick != tick+1 || !m.endedFor(r, key) && !(failed && m.failedOn(r)) {
			return nil
		}
		next, tick, rounds = to, r.tick, append(rounds, r)
	}
	if next.Add(simTick).Before(end) {
		return nil
	}
	return rounds
}

// jammedAhead is whether the link was full of new bodies for copies ahead of s's, at key,
// in the pace from at (L2 and convergence): jammed from start to end, by rounds that ended
// for the copy (a round a relay failure ended carried nothing for anyone), and each counted body
// put of those rounds inside the pace new by the relay's word and one ranksAhead puts before
// s's. It reads no resent, unlike aheadOf: !repeat does its job, stricter where it matters
// (a body the relay held and had answered) and right after a ledger loss, when a rebuild
// puts again under new names bodies the relay holds under old ones: resent, but new work on
// the link.
func (m *sim) jammedAhead(s *simSlot, key string, at, start, end time.Time) bool {
	rounds := m.jammed(key, start, end, false)
	for _, r := range rounds {
		for _, w := range m.puts[r.first:r.last] {
			if w.kind == "body" && w.counts && !w.at.Before(at) && w.at.Before(end) && (!w.said || w.repeat || !m.ranksAhead(s, key, w)) {
				return false
			}
		}
	}
	return rounds != nil
}

// excused is why L1 lets s's dry pace from at go, "" for no reason: the link jammed, or the
// pace's share spent with its class's floor taken by another copy (L1's b and c).
func (m *sim) excused(s *simSlot, key string, at, start time.Time) string {
	end := at.Add(mailboxPace)
	if rounds := m.jammed(key, start, end, true); rounds != nil && !slices.ContainsFunc(rounds, func(r simRound) bool { return m.guestsFilled(s, key, r) }) {
		return "the link jammed"
	}
	stats, _ := m.paceStats(byAnswer)
	if st := stats[at]; st != nil && st.spent(at, s, key, func(int) bool { return false }) {
		return "the share spent"
	}
	return ""
}

// spent is whether st, the pace from at, spent its share without the puts skip names, with
// s's class floor taken by another slot's copy (L1's c, and the next-round rule).
func (st *paceStat) spent(at time.Time, s *simSlot, key string, skip func(i int) bool) bool {
	n := st.writes
	for _, i := range st.puts {
		if skip(i) {
			n--
		}
	}
	return n >= share(at, st.left) && slices.ContainsFunc(st.took[s.guest], func(k string) bool { return k != key })
}

// heldByBudget is whether the connector's budget held s's copy, at key, out of the pace from
// at in its own right (invariant 1): before the copy could go there, while the slot was not
// yet stale or not yet due at owed, the pace spent its share and s's class floor went to
// another slot, whatever that write's answer. It counts the spend as budget does: the fall
// in the day's writes left from those the pace began with, at its first copy by the word
// the connector held or at an answer that begins it in store (the day's first, or a copy's
// that comes before any copy asked the budget), plus each write refused busy or stale and
// each copy's write cut or with its answer lost on a dated reading, revocations' too, which
// paceStats leaves out. The simulator runs one computer, so no other computer's room comes
// off the share. A start without the ledger, or from an older save, goes on from what it
// read (see reread): the pace's count and s's class floor carry over only where that save
// holds them for the pace, and a floor it holds that no write seen here took holds
// nothing. Like budget, it counts a lost answer that landed twice, in the fall and as a
// refusal, and one lost near the pace's end in this pace rather than the next: it follows
// item 62's fix of both when that comes. A body's class is its namers' (see paceStats),
// and one whose namers' class the simulator can't tell holds nothing.
func (m *sim) heldByBudget(s *simSlot, key string, at, owed time.Time) bool {
	guestAt := func(k string) (guest, ok bool) {
		if o := m.slots[k]; o != nil {
			return o.guest, true
		}
		if q := m.denied[k]; q != nil {
			return q.person != "", true
		}
		for _, p := range slices.Concat(m.phones, m.replaced) {
			if slotOf(m.t, p.device) == k {
				return p.person != "", true
			}
		}
		return false, false
	}
	begun, floor, other := false, false, false
	paceLeft, left, refused, restart := 0, -1, 0, 0
	for i, w := range m.puts {
		if i >= s.sinceN && !w.at.Before(owed) {
			break
		}
		for ; restart < len(m.restarts) && m.restarts[restart].puts <= i; restart++ {
			wr := m.restarts[restart].writes
			taken := wr.OwnerAt
			if s.guest {
				taken = wr.GuestAt
			}
			if !mailbox.Wire(taken).Equal(at) {
				floor, other = false, false
			} else if !floor {
				floor = true // by a write it can't name
			}
			begun, left = false, -1
			if wr.Day == at.Unix()/86_400 && wr.For == proofSum(m.proof) && mailbox.Wire(wr.PaceAt).Equal(at) {
				begun, paceLeft, refused, left = true, wr.PaceLeft, wr.PaceRefused, wr.Left
			}
		}
		if !w.at.Truncate(mailboxPace).Equal(at) {
			continue
		}
		if left < 0 {
			left = w.heard
		}
		copying := !revoking(w.kind) && (w.kind == "body" || w.slot != "")
		if copying && !begun && left >= 0 { // budget begins the pace at its first copy
			begun, paceLeft, refused = true, left, 0
		}
		switch {
		case w.said:
			if w.heard < 0 || copying && !begun { // store begins it at the day's first answer, or a copy's
				begun, paceLeft, refused = true, w.left, 0
			}
			left = max(w.left-1, 0)
		case w.stale || w.busy:
			refused++
		case w.refused || w.mode == "full" && w.kind == "body":
			left = max(left-1, 0) // charged, as the 429's or the full box's 403 is
		case copying && !w.reading.IsZero() && (w.cut || w.mode == "down" || w.mode == "lose" && w.counts):
			refused++
		}
		dated := !w.reading.IsZero() || w.said || w.stale || w.busy || w.refused
		if !copying || floor || !dated {
			continue
		}
		guest, slots := w.guest, []string{w.slot}
		if w.kind == "body" {
			known := false
			guest, slots = true, nil
			for _, k := range w.namers {
				if g, ok := guestAt(k); ok {
					known, guest = true, guest && g
				}
			}
			if !known {
				return false
			}
			for _, k := range w.namers {
				if g, ok := guestAt(k); ok && g == guest {
					slots = append(slots, k)
				}
			}
		}
		if guest == s.guest {
			floor, other = true, !slices.Contains(slots, key)
		}
	}
	return begun && other && paceLeft-left+refused >= share(at, paceLeft)
}

// spentBefore is whether the share of the pace after n's was spent before its slot's turn in
// the round after the move, as L1's c counts it, leaving out that round's puts of a class send
// orders after the slot's: guests' copies after owners', starters after both, a body with the
// copy it went with, or with the first class that names it when no manifest of its copy
// followed in the round. The order within the slot's class goes unjudged.
func (m *sim) spentBefore(n *simNext) bool {
	class := func(k string) int {
		if o := m.slots[k]; o != nil {
			return map[bool]int{false: 0, true: 1}[o.guest]
		}
		return 2 // a starter's, or none
	}
	at := n.pace.Add(mailboxPace)
	stats, _ := m.paceStats(byAnswer)
	st := stats[at]
	return st != nil && st.spent(at, n.s, n.key, func(i int) bool {
		w := m.puts[i]
		keys := append([]string{w.slot}, w.namers...)
		if w.kind == "body" {
			if j := slices.IndexFunc(m.puts[i+1:], func(v simPut) bool {
				return v.round == w.round && v.copy == w.copy && (v.kind == mailbox.KindCopy || v.kind == mailbox.KindStarter)
			}); j >= 0 {
				keys = []string{m.puts[i+1+j].slot}
			}
		}
		return w.round == n.round+1 && !slices.ContainsFunc(keys, func(k string) bool { return class(k) <= class(n.key) })
	})
}

// guestsFilled is whether round r counts for nothing in L1's excuse (b) for s's copy at
// key: s is an owner's, r began at or past s's t0, the cap ended it with no deferral, move
// of the copy or hand-on, and its every put was a guest copy's, a body only guests' copies
// name or a guest's manifest. Guest against guest is left to excuse (c) and L2.
func (m *sim) guestsFilled(s *simSlot, key string, r simRound) bool {
	guests := func(k string) bool { o := m.slots[k]; return o != nil && o.guest }
	if _, moved := r.moved[key]; s.guest || moved || r.deferred || r.handedOn || !m.capped(r) || r.from.Add(r.rel).Before(s.t0) {
		return false
	}
	return !slices.ContainsFunc(m.puts[r.first:r.last], func(w simPut) bool {
		if w.kind == "body" {
			return len(w.namers) == 0 || slices.ContainsFunc(w.namers, func(k string) bool { return !guests(k) })
		}
		return w.kind != mailbox.KindCopy || !guests(w.slot)
	})
}

// progress judges long s's paces that are over by now, by L1 and L2. A jump or a step back
// judges none across it, nor the pace it comes to, and a pace the clock drifted back into
// is skipped, as is one that ends by t0, which is already the device's due a tick on (see
// markLong), or within a tick of s going stale: invariant 1 owes neither (see due).
func (m *sim) progress(s *simSlot, n int, now time.Time, skip bool) {
	key, pace := m.keyOf(s), now.Truncate(mailboxPace)
	if skip {
		s.next = pace.Add(mailboxPace)
		return
	}
	for ; s.next.Before(pace); s.next = s.next.Add(mailboxPace) {
		at, end := s.next, s.next.Add(mailboxPace)
		start := at
		if s.t0.After(at) {
			start = s.t0
		}
		if !start.Before(end) || s.since.Add(simTick).After(end) || m.reentries[at] {
			continue
		}
		if m.wetIn(key, at, end) {
			s.dry = 0
			continue
		}
		if m.jammedAhead(s, key, at, start, end) {
			s.covered += s.waits[at]
			continue
		}
		s.dry++
		if why := m.excused(s, key, at, start); why == "" {
			m.fail("pace %s, slot %s: stale since %s, its copy longer than one round, and no more of it went up new than again in the pace (L1, invariant 1)%s", paceName(at), s.who, s.since.UTC().Format("15:04:05"), m.rebuildIn(at, end))
		}
		if s.dry > n {
			m.fail("pace %s, slot %s: stale since %s, its copy longer than one round, %d paces in a row with no more of it going up new than again, past its %d (L2, invariant 2)%s", paceName(at), s.who, s.since.UTC().Format("15:04:05"), s.dry, n, m.rebuildIn(at, end))
		}
	}
	maps.DeleteFunc(s.waits, func(at time.Time, _ time.Duration) bool { return at.Before(s.next) })
}

// rebuildIn labels a red of L1, L2 or the walk's invariants 1 and 2 whose span from at to
// end, the pace or the wait it judges, held a rebuild round (see simRound.rebuild). Neither
// the walk nor the progress rule credits a hand-on in such a round, so a pace whose only
// rounds are such hand-ons reds: a false red in the class rebuild-round-unexcused, never a
// hidden fault. The label changes no verdict.
func (m *sim) rebuildIn(at, end time.Time) string {
	if slices.ContainsFunc(m.timed, func(r simRound) bool {
		return r.rebuild && r.to.Add(r.rel).After(at) && r.from.Add(r.rel).Before(end)
	}) {
		return " (a rebuild round in the pace)"
	}
	return ""
}

// longWait is the wait convergence counts for long s at a tick that ran ran to now: none in
// a wet pace, the pace's ticks before as it turns wet given back, and so are those of a pace
// judged jammed ahead of it (see progress).
func (m *sim) longWait(s *simSlot, now time.Time, ran time.Duration) time.Duration {
	pace := now.Truncate(mailboxPace)
	back := s.covered
	s.covered = 0
	if m.wetIn(m.keyOf(s), pace, pace.Add(mailboxPace)) {
		back += s.waits[pace]
		delete(s.waits, pace)
		return -back
	}
	if s.waits == nil {
		s.waits = map[time.Time]time.Duration{}
	}
	s.waits[pace] += ran
	return ran - back
}

// revoking is whether a manifest of kind revokes, the person removed or the copy turned off,
// or is an empty starter: these go outside the day's writes and the budget, so no copy check
// counts them.
func revoking(kind string) bool {
	return kind == mailbox.KindRemoved || kind == mailbox.KindOff || kind == simEmpty
}

// noteKeepOffs notes each slot whose phone may hold a copy while the app keeps its person
// none (see keepsNone), and whose slot owes a revocation, or whose person Keep Warm leaves
// out (a round that fails at its index sets no Owed): the keep's off, which the connector
// owes until it lands, even once Keep Warm takes the person back, as the copies store keeps
// them nothing until a build. While the note stands, mapChecks excuses every off PUT there,
// refused, stale or stored. It goes once the relay stores a newer manifest there that the
// ledger's Seq has reached, the off landed or a copy written ahead, so it stays while its
// off is in doubt.
func (m *sim) noteKeepOffs() {
	rec, now := m.d.pilot.box.ledger.Read(), m.clock.now()
	var owed []string
	for _, p := range m.phones {
		if slot := rec.Slots[slotName(p.device)]; p.person != "" && slot.MayHold(now) && m.keepsNone(p) && (!slot.Owed.IsZero() || m.keptOut(p)) {
			owed = append(owed, slotName(p.device))
		}
	}
	m.relay.mu.Lock()
	seqs := maps.Clone(m.relay.seqs)
	m.relay.mu.Unlock()
	m.tmu.Lock()
	defer m.tmu.Unlock()
	maps.DeleteFunc(m.keepOffs, func(name string, seq int64) bool { return seqs[name] > seq && rec.Slots[name].Seq >= seqs[name] })
	for _, name := range owed {
		if _, ok := m.keepOffs[name]; !ok {
			m.keepOffs[name] = seqs[name]
		}
	}
}

// noteMarks notes the slots the ledger holds Revoked or an off at, as desire reads them
// before a round marks its revocations' slots: at the round's index, which outside a
// rebuild comes before send, after each tick, for a rebuild's round, and at a restart, whose
// ledger may lack marks noted before it.
func (m *sim) noteMarks() {
	rec := m.d.pilot.box.ledger.Read()
	m.tmu.Lock()
	defer m.tmu.Unlock()
	clear(m.marked)
	for name, slot := range rec.Slots {
		if slot.Revoked || slot.Kind == mailbox.KindOff {
			m.marked[name] = true
		}
	}
}

// mapChecks checks a manifest landing at p's slot against the app node's map (see lack): a
// device absent from it takes no copy, and its off or removed record comes only by the
// rules. A guest's off by the map goes only once two reads relistAfter apart lacked the
// device, so none goes to a device the map held or lacked on one read alone, and the map's
// lack turns a copy off but never removes the guest. Offs the other rules send are left
// out where the simulator can't tell them from the map's: a person moved, kept none, or
// with their start page refused, a slot at a name the node had before, and the off desire
// sends a slot that held Revoked or an off before the round marked it (see noteMarks) while
// the connector holds no registration of its phone, which goes whatever the map says, and a
// keep's off still owed (see noteKeepOffs).
func (m *sim) mapChecks(p *simPhone, man mailbox.Manifest) {
	_, absent := m.absentAt(p, 0)
	round := m.indexes()
	m.tmu.Lock()
	again, ok := m.heldAgain[p.dev.DeviceID]
	_, keepOff := m.keepOffs[slotName(p.device)]
	marked := m.marked[slotName(p.device)]
	m.tmu.Unlock()
	absent = absent || man.Kind == mailbox.KindOff && ok && again == round
	switch {
	case man.Kind == mailbox.KindCopy && (absent || p.cut):
		m.fail("%s took a copy after two sweeps' maps lacked its device (map)", p.dev.DeviceID)
	case p.person == "" || p.replaced || m.revived[p.person] || p.gone >= 0 && !p.cut || p.host != m.d.node("coach").DNSName() || m.unjudged(p):
	case man.Kind == mailbox.KindOff && !absent && !p.cut && !m.moved[m.personOf(p)] && !m.keepsNone(p) && !keepOff && (holdsKey(m.d.pilot.reg.All(), p.key) || !marked):
		m.fail("%s took an off while no two sweeps' maps lacked its device (map)", p.dev.DeviceID)
	case man.Kind == mailbox.KindRemoved && (absent || m.lacking(p)):
		m.fail("%s took a removed record while its person stays a guest: the map's lack turns a copy off, never removes (map)", p.dev.DeviceID)
	}
}

// keptRefusal is the kept-room oracle's outcome half (design-kept-room.md section 4): w, a
// removed or off, was refused for the room the relay keeps for revocations on a relay day
// whose kept writes before it weren't all a revoking kind's. Revocations' and empty
// starters' resends are revoking, and room a scene presets, or that "spent" counts as
// another computer's, is no put here, so each is excused. The probe invariant's allowances,
// unanswered probes among them, excuse nothing.
func keptRefusal(puts []simPut, w simPut) bool {
	if !w.refused || w.kind != mailbox.KindRemoved && w.kind != mailbox.KindOff || w.sealed > 1<<10 {
		return false
	}
	day := w.at.UTC().Truncate(24 * time.Hour)
	return slices.ContainsFunc(puts, func(p simPut) bool {
		return p.kept && !revoking(p.kind) && p.at.UTC().Truncate(24*time.Hour).Equal(day)
	})
}

// simEmpty is the kind put gives an empty starter, which holds its invite's name.
const simEmpty = "empty starter"

// put notes a box PUT as it comes, and checks that a copy's writes trust the day: none
// goes once the day's writes read 0 but the rest of the probe's own copy (invariant 5),
// and none past the cap but one probe a day with no reading of it, so none is 429'd for
// them or lands on the room kept for revocations (invariant 4).
func (m *sim) put(name, proof string, object []byte) {
	m.mu.Lock()
	defer m.mu.Unlock()
	m.book(name)
	m.relay.mu.Lock()
	delete(m.unbacked, name) // written ahead, so the ledger names it now
	m.relay.mu.Unlock()
	// The connector stops between the probe's answer and the round's settle: what the
	// round saves from here on is lost.
	if m.crash == 1 && m.probing && m.heard {
		path := filepath.Join(m.d.stateDir, "mailbox.json")
		saved, _ := os.ReadFile(path)
		m.crash, m.cutPut, m.failing["mailbox.json"], m.unsaved = 2, m.watched, saved, true
		m.relay.mu.Lock()
		m.cutSeqs = maps.Clone(m.relay.seqs)
		m.relay.mu.Unlock()
		m.unsave(path)
	}
	at := m.relayNow()
	day := at.UTC().Truncate(24 * time.Hour)
	// The day the connector reads as the PUT goes. Before any answer since a start it's the
	// computer's own clock: every answer carries the relay's Date, and a request cut or whose
	// answer was lost tells it nothing. After one it's the relay's clock as the last Date put
	// it, moved on by the boot clock since (relayNowLocked, as fakeRelay.dated models it),
	// which a relay clock that drifted since leaves off the relay's. Outside a rebuild the
	// round's index goes first, and its answer dates the reading before any copy's turn, so
	// it's the relay's clock then (mailboxRound). A Date is whole seconds, so the reading
	// trails the relay's clock by under one: at an exact 00:00 it reads the new day once its
	// Date came on a whole second, as every one does here, and within the second after, it
	// may read the day before, as the connector does.
	rebuilding := m.d.pilot.box.ledger.Read().Rebuilding != nil
	connNow, reading := at, m.connectorReading()
	m.relay.mu.Lock()
	fresh := m.relay.delivered == m.started
	if m.plan.indexed {
		m.plan.turns, m.plan.last = append(m.plan.turns, m.turnLocked(true)), true
	}
	m.relay.mu.Unlock()
	switch {
	case fresh:
		connNow = m.clock.now()
	case rebuilding:
		connNow = reading
	}
	connDay := connNow.UTC().Truncate(24 * time.Hour)
	// A new proof starts the day's word over: the connector probes under it once more.
	if proof != m.proof {
		m.proof, m.reading, m.probed = proof, simReading{}, map[time.Time]bool{}
		m.renewed[day]++
	}
	w := simPut{at: at, clock: m.clock.now(), back: m.back, mode: m.mode, kind: "body", who: "a body", left: m.left(at), copy: m.copyID, round: m.indexes(), calls: m.calls, sealed: len(object)}
	if m.d.pilot.box.ledger.Read().Rebuilding != nil {
		w.round = -1
	}
	m.relay.mu.Lock()
	high := m.relay.high
	m.relay.mu.Unlock()
	m.d.pilot.box.mu.Lock()
	if began := mailbox.Wire(m.d.pilot.box.writes.PaceAt); !began.IsZero() && !began.After(high) {
		w.reached = began
	}
	m.d.pilot.box.mu.Unlock()
	w.word, w.heard = -1, -1
	if m.overstated && m.reading.ok && m.reading.day.Equal(day) {
		w.word = m.reading.left
	}
	if m.reading.ok && m.reading.day.Equal(day) {
		w.heard = m.reading.left
	}
	m.relay.mu.Lock()
	w.pos, w.turn = len(m.relay.requests), -1 // it's added after putHook
	for i := len(m.relay.requests) - 1; w.round >= 0 && i >= 0; i-- {
		if m.relay.requests[i].Path == "/v1/box/index" {
			w.turn = i
			break
		}
	}
	m.relay.mu.Unlock()
	if w.turn != m.triedTurn {
		m.roundTried, m.triedTurn = maps.Clone(m.tried), w.turn
	}
	switch kind, _, _ := strings.Cut(name, "/"); kind {
	case push.BoxManifest, push.BoxStarter:
		// A manifest the relay refused stale goes again at once, as the same copy.
		if name == m.retry {
			w.copy, w.again = m.copyID-1, true
		} else {
			m.copyID++
		}
		w.slot, w.who, w.cost, w.guest, w.kind, m.bodies = name, name, m.bodies+1, true, mailbox.KindStarter, 0
		// One whose seq isn't above what the slot last took is refused stale, so it lands
		// nothing and says nothing of the day.
		stale := func(seq int64) bool {
			m.relay.mu.Lock()
			defer m.relay.mu.Unlock()
			held := m.relay.seqs[name]
			w.lost = seq <= held && held == m.lostSeqs[name]
			w.equal, w.seq = seq == held, seq
			return seq <= held
		}
		job := false // a copy, or a starter with entries
		for _, p := range slices.Concat(m.phones, m.replaced) {
			if name != slotOf(m.t, p.device) {
				continue
			}
			w.who, w.guest = p.dev.DeviceID, p.person != ""
			if man, ok := m.openAs(p, object); ok {
				w.kind, w.stale, w.maxAge = man.Kind, stale(man.Seq), man.MaxAge
				m.sealsLimit(name, man)
				if revoking(man.Kind) {
					w.sum, w.unsaved = manifestSum(man), !m.markSaved(name, man.Seq)
				}
				job = job || man.Kind == mailbox.KindCopy
				w.unheld = man.Kind == mailbox.KindRemoved && (!holdsKey(m.d.pilot.reg.All(), p.key) ||
					slices.ContainsFunc(m.d.pilot.reg.All(), func(r push.Registration) bool { return r.Owner && r.Key == p.key }) &&
						m.called[p.key] <= m.startCall && m.d.pilot.box.ledger.Read().Slots[name].Kind == mailbox.KindRemoved)
				if man.Kind == mailbox.KindCopy && !w.stale && !p.replaced {
					m.copies[p.dev.DeviceID] = append(m.copies[p.dev.DeviceID], m.clock.now().Add(m.back))
				}
				m.mapChecks(p, man)
			}
		}
		// A revocation of one never followed is still a revocation.
		if dv := m.denied[name]; dv != nil && w.who == name {
			var man mailbox.Manifest
			if plain, err := seal.OpenManifest(dv.priv, object); err == nil && json.Unmarshal(plain, &man) == nil {
				w.kind, w.stale, w.maxAge = man.Kind, stale(man.Seq), man.MaxAge
				m.sealsLimit(name, man)
				job = job || man.Kind == mailbox.KindCopy
				w.unheld = man.Kind == mailbox.KindRemoved && (!holdsKey(m.d.pilot.reg.All(), dv.key) ||
					slices.ContainsFunc(m.d.pilot.reg.All(), func(r push.Registration) bool { return r.Owner && r.Key == dv.key }) &&
						m.called[dv.key] <= m.startCall && m.d.pilot.box.ledger.Read().Slots[name].Kind == mailbox.KindRemoved)
				m.deniedHad[name] = m.deniedHad[name] || man.Kind == mailbox.KindCopy && !w.stale
				// Its copies count toward the three a pace by its slot, the only name it has.
				if man.Kind == mailbox.KindCopy && !w.stale {
					m.copies[name] = append(m.copies[name], m.clock.now().Add(m.back))
				}
			}
		}
		// An empty starter, which takes or holds its invite's name, goes as a revocation does.
		if st := m.starterAt(name); st != nil && len(st.signer) > 0 {
			var man mailbox.Manifest
			plain, err := seal.OpenStarter(st.key, st.signer, object)
			if err == nil && json.Unmarshal(plain, &man) == nil && len(man.Entries) == 0 {
				w.kind, w.stale = simEmpty, stale(man.Seq)
			} else if err == nil {
				w.stale = stale(man.Seq)
				job = job || len(man.Entries) > 0
			}
			if err == nil {
				w.maxAge = man.MaxAge
				m.sealsLimit(name, man)
			}
		} else if st == nil && kind == push.BoxStarter && m.inviting {
			w.kind = simEmpty
		}
		// Every stale answer, a revocation's or empty starter's at its own seq too, sends it
		// again at once past the seq named (boxRound.overtake), but one booked as its landing
		// (see book).
		if m.retry = ""; w.stale {
			m.retry = name
		}
		if revoking(w.kind) && w.seq > 0 {
			m.tries[sha256.Sum256(object)] = w.seq
		}
		// The kept-room oracle's structural half, in every mode, excusing nothing: a copy or a
		// job's starter goes padded past the KiB the relay may let into the room it keeps for
		// revocations (design-kept-room.md section 4).
		if job && len(object) <= 1<<10 {
			m.fail("pace %s, slot %s: a %s went up in %d sealed bytes, which the relay may let into the room it keeps for revocations (kept room)", paceName(at), w.who, w.kind, len(object))
		}
		if !revoking(w.kind) {
			m.most = max(m.most, w.cost)
		}
	default:
		m.bodies, m.retry = m.bodies+1, ""
		m.relay.mu.Lock()
		_, w.held = m.relay.box[name]
		m.relay.mu.Unlock()
	}
	kept := (strings.HasPrefix(name, push.BoxManifest+"/") || strings.HasPrefix(name, push.BoxStarter+"/")) && len(object) <= 1<<10
	if w.cut = (w.kind == mailbox.KindCopy || w.kind == "body") && m.failsAt(name); w.cut {
		m.relay.mu.Lock()
		m.cutPath = "/v1/box/" + name
		m.relay.mu.Unlock()
	}
	w.counts = !w.cut && (m.mode == "" || m.mode == "full" || m.mode == "lose" || m.mode == "busy" || m.mode == "spent" && kept)
	if m.mode == "spent" {
		w.left = 0 // a spent day answers a kept revocation none left
	}
	over, roomed := w.counts && w.left == 0, kept && !m.keptSpent(day)
	w.refused, w.kept = over && !roomed, over && roomed
	if keptRefusal(m.puts, w) {
		m.fail("pace %s, slot %s: a %s was refused for the room the relay keeps for revocations, which the relay day's kept writes of copies or starters helped fill (kept room outcome)", paceName(at), w.who, w.kind)
	}
	// Each write of a copy that reaches the relay is a try of its phone's, whatever the
	// answer: a copy's first write to leave takes its device's turn, and its manifest's answer
	// another (boxRound's store, pace and charge). send orders by it (see ordered).
	try := simTry{pos: w.pos, at: w.clock.Add(w.back)}
	if strings.HasPrefix(name, push.BoxManifest+"/") && w.kind == mailbox.KindCopy {
		m.relay.mu.Lock()
		_, w.held = m.relay.box[name]
		m.relay.mu.Unlock()
		w.prior, m.tried[w.who] = m.roundTried[w.who], try
	}
	if w.kind == "body" {
		// A body goes as the copy that sent it, the first of those whose slots the ledger
		// writes it ahead for. One several name is the first's of them, which the simulator
		// can't tell, so each one's try is unknown until its own next write.
		who := m.namedBy(name)
		for _, d := range who {
			m.tried[d] = simTry{pos: try.pos, at: try.at, unknown: len(who) > 1}
		}
	}
	if w.kind == "body" && (w.refused || w.cut || m.mode == "busy" || m.mode == "lose") {
		// A copy the cap cut short, or whose body came back busy or lost, which the connector
		// gives up on (boxRound.send), spent the bodies it sent: the next bodies are another
		// copy's.
		w.cost, m.bodies, m.copyID = m.bodies, 0, m.copyID+1
	}
	// The relay turns a write past the day's cap away on its headers, before the body comes
	// (relay src/index.ts, its admission ahead of the write), so its 429's Date is the instant
	// its Retry-After counts from: only a body it takes takes upload time.
	if !revoking(w.kind) {
		w.reading = reading
	}
	if w.kind == "body" && !w.refused {
		m.clock.add(m.slow)
	}
	w.end = m.clock.now()
	if w.kind == "body" {
		rec, sum := m.d.pilot.box.ledger.Read(), name // a body the ledger no longer holds goes by its name
		for h, c := range rec.Bodies {
			if push.BoxBody+"/"+c.Name == name {
				sum = h
				for key, slot := range rec.Slots {
					if slices.Contains(slot.Bodies, h) {
						w.namers = append(w.namers, key)
					}
				}
				slices.Sort(w.namers)
			}
		}
		if m.sent == nil {
			m.sent = map[string][]string{}
		}
		conn := m.d.pilot.connectorID()
		m.relay.mu.Lock()
		w.resent = slices.ContainsFunc(m.sent[sum], func(n string) bool { _, held := m.relay.box[n]; return held && m.relay.owners[n] == conn })
		m.relay.mu.Unlock()
		if !slices.Contains(m.sent[sum], name) {
			m.sent[sum] = append(m.sent[sum], name)
		}
	}
	// A copy on a day the connector has no word of goes alone, and on a day it reads off the
	// relay's (above), by a computer clock a day off before any answer since a start, or while
	// the ledger rebuilds by a relay clock that drifted across 00:00 since the last answer,
	// that one may go past the relay's 0 (the redesign doc's residual for the day's first
	// copy). So may the first copy since a start while the ledger rebuilds, when nothing yet
	// dates the relay's clock: it goes as the probe whatever the saved reading says (the
	// residual for a restart's first copy while the ledger rebuilds).
	rebuild := fresh && rebuilding
	guessed := !connDay.Equal(day) || rebuild
	if !revoking(w.kind) {
		read := m.reading.ok && m.reading.day.Equal(day)
		switch {
		case guessed && (!m.probing || m.probeIDs[w.copy]): // the day's first copy, on a day read off the relay's, or a rebuild's (above)
		// The probe's own copy may finish past a 0 its answer read, its manifest's at-once
		// resend after a stale refusal too. Any other copy stops at the answer that reads the
		// rest of it past the writes left, one whose answer ended an overstated count too.
		case read && m.reading.left == 0 && !m.probeCopy && !(w.again && m.probeIDs[w.copy]):
			m.fail("pace %s, slot %s: a copy's write went after the relay's day read 0 writes left (invariant 5)", paceName(at), w.who)
		case over && !read && m.probed[day]:
			m.fail("pace %s, slot %s: a copy's write went past the day's cap (429 %v, kept room %v) after a probe already had (invariant 4)", paceName(at), w.who, w.refused, w.kept)
		case over && !read:
			m.probed[day] = true
		}
	}
	w.busy = m.mode == "busy" && !w.refused
	answered := w.counts && !w.refused && !w.stale && !w.busy && m.mode != "lose" && !(m.mode == "full" && w.kind == "body" && len(object) > 1)
	// A write the relay counted whose answer was lost leaves the connector's word for the
	// day overstated, as a crash before a settle does (the redesign doc's residual for it).
	if w.counts && !w.refused && !w.stale && !w.busy && m.mode == "lose" {
		box := m.d.pilot.box
		box.mu.Lock()
		if box.writes.Day == day.Unix()/86_400 && box.writes.For == proofSum(proof) && box.writes.Left > m.left(at) {
			m.overstated = true
		}
		box.mu.Unlock()
	}
	w.said = answered
	if w.kind == "body" {
		if m.answeredNames == nil {
			m.answeredNames = map[string]bool{}
		}
		w.repeat = w.held && m.answeredNames[name]
		m.answeredNames[name] = m.answeredNames[name] || answered
	}
	if answered {
		m.reading = simReading{day: day, left: max(w.left-1, 0), ok: true}
		_, m.unsaved = m.failing["mailbox.json"]
	}
	// One probe a relay day while the ledger lasts (the probe invariant): a copy or starter
	// that goes with no word of the day's writes left, beyond one for each restart without
	// the ledger, each probe whose answer never came, each new proof and each step back
	// across 00:00 that asks for the day again (see backAcross). That last is the redesign
	// doc's own allowance, not an excuse: its Pacing ("a step back across 00:00 asks once
	// for the day before's, and again for the next day's") and the residual "The day's
	// first copy goes alone" (seed 2000317).
	box := m.d.pilot.box
	box.mu.Lock()
	sameDay := box.writes.Day == connDay.Unix()/86_400
	knows := sameDay && box.writes.For == proofSum(proof)
	wordDay, wordFor := box.writes.Day, box.writes.For
	box.mu.Unlock()
	if wordFor == proofSum(proof) && wordDay < m.backDay && m.againAt != m.crossed {
		m.againAt = m.crossed
		m.backAcross[time.Unix(m.backDay*86_400, 0).UTC()]++
	}
	m.backDay = 0
	if wordFor == proofSum(proof) && wordDay > day.Unix()/86_400 {
		m.backDay = wordDay
	}
	if !revoking(w.kind) && (!knows || rebuild) && !m.probing {
		m.probing, m.probeCopy, m.heard, m.probeDay, m.probeIDs[w.copy], m.probeGuessed = true, true, false, day, true, guessed
		m.newProof[w.copy] = m.newProof[w.copy] || sameDay
		m.rebuildProbe[w.copy] = m.rebuildProbe[w.copy] || rebuild && !slices.ContainsFunc(m.restarts, func(x simRestart) bool { return x.puts == m.startPuts })
		// A probe on a day read off the relay's is the residual's, and counts toward none of the day's.
		if guessed {
			m.guessed[day]++
		} else {
			m.probes[day]++
			if m.backDay != 0 && m.beforeAt != m.crossed {
				m.beforeAt = m.crossed
				m.backAcross[day]++
			}
		}
		if m.probes[day] > 1+m.wiped[day]+m.unanswered[day]+m.renewed[day]+m.backAcross[day] {
			m.fail("pace %s, slot %s: probe %d of the relay's day, with %d restarts without the ledger, %d probes unanswered, %d new proofs, %d steps back across 00:00 and %d on a day read off the relay's (probe invariant)",
				paceName(at), w.who, m.probes[day], m.wiped[day], m.unanswered[day], m.renewed[day], m.backAcross[day], m.guessed[day])
		}
		// A cut comes at most twice in a row (see cutRow): a rebuild's probe round is 3 PUTs,
		// so the draw would otherwise cut every start after, the crash on every restart that
		// the redesign doc's residuals leave out. None comes in settle's quiet hour.
		if _, failing := m.failing["mailbox.json"]; !failing && !m.quiet && m.cutRow < 2 && (m.seed+int64(len(m.puts)))%3 == 0 {
			m.crash = 1
		}
	}
	if m.probing && !m.heard && answered {
		m.atProbe = m.reading
	}
	m.heard = m.heard || m.probing && answered
	m.probeCopy = m.probeCopy && w.slot == ""
	// Only an answer that says what's left corrects the count, a 200 or a 429 on anything
	// but a revocation, an off or a removed record, which the connector takes as the day
	// spent (boxRound.send): any other refusal says nothing (push.Relay.Put), charged or
	// given back, so a run of them or of revocations' 429s keeps the count the ledger
	// overstated (the redesign doc's residual for a crash before a settle).
	if m.overstated && (answered || w.refused && w.kind != mailbox.KindOff && w.kind != mailbox.KindRemoved) {
		m.overstated = false
	}
	if w.stored() {
		delete(m.gaps, w.slot)
	}
	if w.slot != "" {
		if w.mode == "cut" && revoking(w.kind) {
			m.waits[w.slot] = w.kind
		} else {
			delete(m.waits, w.slot)
		}
	}
	m.puts = append(m.puts, w)
	m.relay.mu.Lock()
	m.relay.pacing = !revoking(w.kind)
	m.relay.mu.Unlock()
}

// scan checks what the relay was sent since the last scan, and what it holds now.
func (m *sim) scan() {
	m.relay.mu.Lock()
	calls := m.relay.requests[m.seen:]
	m.seen = len(m.relay.requests)
	m.relay.mu.Unlock()
	for i, c := range calls {
		at := m.seen - len(calls) + i
		var pushed []any
		switch c.Path {
		case "/v1/send":
			pushed, _ = c.Body["messages"].([]any)
		case "/v1/heartbeat":
			pushed, _ = c.Body["down"].([]any)
		case "/v1/wake":
			for _, dv := range c.Body["devices"].([]any) {
				token := tokenOf(dv)
				m.wakes[token] = append(m.wakes[token], m.clock.now().Add(m.back))
				if record, _ := dv.(map[string]any)["record"].(string); record == "" {
					pushed = append(pushed, dv)
				} else {
					m.woken(token, record)
				}
			}
		}
		for _, to := range pushed {
			for _, p := range m.phones {
				if by, _ := m.absentAt(p, at); (by || p.gone >= 0 && at >= p.gone) && tokenOf(to) == p.token {
					m.fail("%s got %s after it lost the app%s", p.dev.DeviceID, c.Path, map[bool]string{true: ", as two sweeps' maps lacked its device (map)"}[by || p.cut])
				}
			}
		}
	}
	for token, at := range m.wakes {
		for i := 2; i < len(at); i++ {
			if at[i].Sub(at[i-2]) < time.Hour {
				m.fail("three wakes to %s within an hour: %v", token, at[i-2:i+1])
			}
		}
	}
	m.mu.Lock()
	for key, at := range m.copies {
		for i := 2; i < len(at); i++ {
			if at[i].Sub(at[i-2]) < mailboxPace {
				m.fail("three copies to %s within the pace: %v", key, at[i-2:i+1])
			}
		}
	}
	m.mu.Unlock()
	// Once the relay held a signed invite's starter at the name its link carries, it holds
	// it until 30 days past the invite's end, whatever closed it: an index never drops it.
	// The connector took that name before the link carried its sign, and it's the only one
	// a phone opens a starter at (Guests.openStarter, Mailbox.kt's openStarter). One built
	// at another name the node had is noted for a lost ledger to forget (see restart), but
	// only the ledger holds it, and one rebuilding drops it until it lands again since
	// (mailbox.Record.Rebuilding), which a cut may keep from ever being noted. Each signed
	// invite's starter is noted at the node's name and at its link's, so one the relay first
	// holds at its link's name after a rename is held too.
	links := map[string]string{} // by invite, the name its link carries
	for _, st := range m.starters {
		links[st.link.Invite] = st.link.Host
	}
	host := m.d.node("coach").DNSName()
	m.d.sh.mu.Lock()
	for _, inv := range m.d.sh.st.Invites {
		for _, at := range []string{host, links[inv.ID]} {
			if key := starterKey(inv, at); inv.Signed && at != "" && key != "" && !m.forgot[key] && m.relay.object(key) != nil {
				m.held[key] = inv.Expires.Add(30 * 24 * time.Hour)
			}
		}
	}
	m.d.sh.mu.Unlock()
	for key, hold := range m.held {
		if m.starters[key] != nil && m.relayNow().Before(hold) && m.relay.object(key) == nil {
			m.fail("the relay dropped starter %s within its hold", key)
		}
	}
	for _, p := range m.phones {
		man, ok := m.open(p)
		if !ok {
			continue
		}
		if man.Kind == mailbox.KindCopy {
			object := m.relay.object(slotOf(m.t, p.device))
			p.had = p.had || p.gone < 0 && !m.preLost[sha256.Sum256(object)]
			p.as = m.userID(man)
			m.relay.mu.Lock()
			forgiven := m.leftInDoubt(p, object) || m.bodilessAt(slotOf(m.t, p.device))
			m.relay.mu.Unlock()
			for _, e := range man.Entries {
				if name := push.BoxBody + "/" + e.Chunk; m.relay.object(name) == nil && !forgiven && !m.isRedropped(name) {
					m.fail("%s's copy names body %s, which the relay doesn't hold", p.dev.DeviceID, e.Path)
				}
			}
		}
		// An owner's phone whose registration is lost with no word of it in the ledger takes
		// removed, which only wipes its copy, until it registers again: a guest's never does.
		if man.Kind == mailbox.KindRemoved && p.gone < 0 && (p.person != "" || m.kept[p.key]) {
			m.fail("%s was sent removed while it reaches the app", p.dev.DeviceID)
		}
	}
	m.costs()
}

// answered checks the relay after a round it answered: every phone that lost the app and
// had a copy holds its removed record, every copy is its phone's person's, and every phone
// whose person the app keeps no copy holds off. A removal or off the relay answered busy or
// stale, or never answered (see noAnswer), within mailboxRetry of the round's start is
// exempt: it goes again once that wait is over, but a round planned before then skips it
// (boxRound.revoke) and may run to its cap and finish what it started, so the first round
// to begin at or after the wait's end owes it by its end, as it goes there ahead of every
// copy (the redesign doc's invariant 2 and Pacing, seed 9910182). The round's start dates
// it as from dates a sweep against it (see absentAt). A stale one goes a day further (the
// redesign doc's step 4), so one whose seq was lost a day or more ahead waits a round for
// each day, since its seqs grow by one jump a round (see bounded). So is a revocation a
// clearing index dropped (the rebuild residual), which the record invariant bounds (see
// watch). A phone whose device is absent from the app node's map is owed its off only by a
// round, whose requests began at from, after the sweep that found it absent (see lack), and
// a busy, stale or unanswered off counts as its removal would.
func (m *sim) answered(from int) {
	began := m.began(from)
	for _, p := range m.phones {
		man, ok := m.open(p)
		if _, dropped := m.dropped[slotOf(m.t, p.device)]; dropped {
			continue
		}
		retrying := func(kind string) bool {
			return slices.ContainsFunc(m.puts, func(w simPut) bool {
				return w.kind == kind && m.waitingAt(w, began) && (w.mode == "busy" && w.slot == slotOf(m.t, p.device) || w.stale && w.slot == slotName(p.device))
			}) || m.noAnswer(slotName(p.device), began, func(k string) bool { return k == kind })
		}
		// A revocation of p's person, as the two cases below have it.
		ofPerson := func(kind string) bool {
			return kind == mailbox.KindOff || kind == mailbox.KindRemoved && p.person == ""
		}
		by, _ := m.absentAt(p, from)
		switch {
		case p.had && by && ok && man.Kind == mailbox.KindCopy && !retrying(mailbox.KindOff):
			m.fail("after a round the relay answered, two sweeps' maps lacked %s, but its slot holds %q (map)", p.dev.DeviceID, man.Kind)
		case p.gone >= 0 && p.had && !m.offLate(p, from) && (!ok || man.Kind != mailbox.KindRemoved && !((m.revived[p.person] || p.cut) && man.Kind == mailbox.KindOff)) && !slices.ContainsFunc(m.puts, func(w simPut) bool {
			revokes := w.kind == mailbox.KindRemoved || p.cut && w.kind == mailbox.KindOff
			return w.mode == "busy" && revokes && w.slot == slotOf(m.t, p.device) && m.waitingAt(w, began) ||
				w.stale && revokes && w.slot == slotName(p.device) && m.waitingAt(w, began)
		}) && !m.noAnswer(slotName(p.device), began, func(k string) bool { return k == mailbox.KindRemoved || p.cut && k == mailbox.KindOff }):
			m.fail("after a round the relay answered, %s lost the app but its slot holds %q", p.dev.DeviceID, man.Kind)
		// A phone moved to another person after the ledger was lost gets no off, and keeps the
		// old person's copy until the new person's lands (the redesign doc's residual for a
		// damaged mailbox.json), so only a phone whose slot held a copy since the ledger started
		// over answers for it, as for invariant 2.
		case p.gone < 0 && p.had && ok && man.Kind == mailbox.KindCopy && m.userID(man) != m.personOf(p) && !slices.ContainsFunc(m.puts, func(w simPut) bool {
			return w.mode == "busy" && ofPerson(w.kind) && w.slot == slotOf(m.t, p.device) && m.waitingAt(w, began) ||
				w.stale && ofPerson(w.kind) && w.slot == slotName(p.device) && m.waitingAt(w, began)
		}) && !m.noAnswer(slotName(p.device), began, ofPerson):
			m.fail("after a round the relay answered, %s holds %s's copy, not %s's", p.dev.DeviceID, m.userID(man), m.personOf(p))
		case p.gone < 0 && p.had && m.keepsNone(p) && !slices.ContainsFunc(m.puts, func(w simPut) bool {
			return w.mode == "busy" && ofPerson(w.kind) && w.slot == slotOf(m.t, p.device) && m.waitingAt(w, began) ||
				w.stale && ofPerson(w.kind) && w.slot == slotName(p.device) && m.waitingAt(w, began)
		}) && !m.noAnswer(slotName(p.device), began, ofPerson):
			if kind, off := m.holdsOff(p); !off {
				m.fail("after a round the relay answered, the app keeps %s's person no copy (Keep Warm %s), but its slot holds %q (off invariant)", p.dev.DeviceID, m.keep, kind)
			}
		}
	}
	m.restoredOwed(from)
	m.checkHeld(from)
}

// restoredOwed checks what a whole-folder restore owes (see restoreFolder): a
// phone whose device a sweep since the start found absent before the last round the relay
// answered took an off or removed record by the end of the round whose requests began at
// from, and a wake with it, unless its write waits to go again. That round may be the
// second since the sweep, as one planned before it goes without.
func (m *sim) restoredOwed(from int) {
	r := m.restored
	if r == nil {
		return
	}
	slot := func(p *simPhone, landed bool) int {
		return slices.IndexFunc(m.puts[r.puts:], func(w simPut) bool {
			return w.slot == slotName(p.device) && (w.kind == mailbox.KindOff || w.kind == mailbox.KindRemoved) &&
				(!landed || w.mode == "" && !w.stale)
		})
	}
	r.phones = slices.DeleteFunc(r.phones, func(p *simPhone) bool {
		by, _ := m.absentAt(p, r.last)
		switch i := slot(p, true); {
		case !p.had:
			return true
		case i >= 0:
			if !slices.ContainsFunc(m.wakesOf(p.phone, r.from), func(rec string) bool { return rec != "" }) {
				m.fail("after a round the relay answered, %s's %s since the restore went in no wake (restore)", p.dev.DeviceID, m.puts[r.puts+i].kind)
			}
			return true
		case by && slot(p, false) < 0:
			m.fail("after a round the relay answered, %s's device was absent since the restore, but no off or removed record went to its slot (restore)", p.dev.DeviceID)
			return true
		}
		return false
	})
	r.last = from
}

// noAnswer is whether the connector still waits out a revocation's put to slot, one of
// kinds, that the relay never answered, cut short: mailbox.go's "Busy, stale or no answer"
// (boxRound.send's t.job == nil) has the slot wait mailboxRetry from the put, on the
// connector's clock (see waiting), with no Retry-After, as no answer carries one. A relay
// down answers 503, its own failure, which waits for the loop's retry and no slot's, and a
// copy's put with no answer is its job's wait. The slot's wait is in memory, so any start
// since clears it (openMailbox's waits begin empty) and the revocation goes at its first
// round. A put whose wait still ran at at counts (see waitingAt): answered and P3 pass the
// round's start. A slot keeps one wait, its last put's outcome, which holds back that kind alone
// (mailboxState.waiting), so only the slot's last put since the start counts, and kinds
// names what the slot owes as the caller judges it. A plan that finds the slot owing
// another kind or none drops the wait (mailboxPlan), as notePlan drops it from waits, so a
// slot owed the same kind again goes at once.
func (m *sim) noAnswer(slot string, at time.Time, kinds func(kind string) bool) bool {
	for _, w := range slices.Backward(m.puts[m.startPuts:]) {
		if w.slot == slot {
			return w.mode == "cut" && revoking(w.kind) && kinds(w.kind) && m.waitingAt(w, at) && m.waits[slot] == w.kind
		}
	}
	return false
}

// owes is the revocations p's slot may owe, as answered's cases have them: one that lost
// the app owes its removal, or an off if unmap cut it, and one that holds it owes an off,
// or, an owner's phone (person ""), a removal, only while its record is owed (see
// owedRecord). An owner's phone may owe either: desire wants an off while the connector
// holds its registration, and a removal while it holds none (reachesAs finds no person) or
// the phone hasn't called since its removal's round began.
func (m *sim) owes(p *simPhone) func(kind string) bool {
	switch {
	case p.gone >= 0:
		return func(k string) bool { return k == mailbox.KindRemoved || p.cut && k == mailbox.KindOff }
	case m.owedRecord(p):
		return func(k string) bool { return k == mailbox.KindOff || k == mailbox.KindRemoved && p.person == "" }
	}
	return func(string) bool { return false }
}

// offLate is whether p lost the app as unmap's device but no sweep since the start found it
// absent before the round whose requests began at from: the connector's count of map reads
// starts over at each start, so its off may not have gone yet.
func (m *sim) offLate(p *simPhone, from int) bool {
	by, _ := m.absentAt(p, from)
	return p.cut && !by
}

// simHeld is what a phone holds of the app, by device, as its copy store does until it
// takes a new key (see rekey): the phones' side of the mailbox, which P1 to P3 judge in
// place of what the slots held. It reads its slot as Mailbox.swift and Mailbox.kt take it.
type simHeld struct {
	person, whoami string    // the copy's person, "" for none, and whom the app last answered the phone as (person(of:))
	made, fetched  time.Time // the copy's Made, and the instant it ages from, in real time
	old            bool      // the copy came before a restart without the ledger, which may leave it to its limit
	took, removed  bool      // whether it took a copy since that restart, and applied removed since its last copy
	off            bool      // whether the last record it took is an off
	seq            int64     // the last seq taken
	// stored is whether the ledger names the copy store for seq (its record's store): a copy
	// taken or kept as unchanged sets it, a revocation or a copy without the start page clears it.
	stored bool
	// limit is how long the phone keeps the copy from fetched, its manifest's maxAge as the
	// phone takes it (see copyLimit).
	limit time.Duration
	// bodies is the copy's bodies by hash, which the store holds while it holds the copy.
	bodies []string
}

func (m *sim) heldOf(p *simPhone) *simHeld {
	h := m.holding[p.at()]
	if h == nil {
		h = &simHeld{}
		m.holding[p.at()] = h
	}
	return h
}

// opens has p's phone open the app at its start page, whose answer names the person the
// computer takes it for, while the node has the name the phone holds it at. When that is
// someone else than it named before, the phone drops a copy held of anyone but them
// (Guests.swift's onPersonID, CopyStore.see and KeepWarmSession.dropCopy, and their twins).
func (m *sim) opens(p *simPhone) {
	if !m.named(p) || m.isUnmapped(p) {
		return
	}
	m.send("coach", p.dev, http.MethodGet, p.start, "")
	if p.gone < 0 {
		h, person := m.heldOf(p), m.personOf(p)
		before := *h
		if h.whoami != "" && h.whoami != person && h.person != person {
			h.person = ""
		}
		h.whoami = person
		m.traces.opened(m, p, person, before, h)
	}
}

// read has p's phone ask its slot, the relay still in reach of a phone that lost the app.
func (m *sim) read(p *simPhone) { m.take(p, m.relay.object(slotOf(m.t, p.device)), true) }

// woken applies the revocation record a wake carried to the phone it went to, unless the
// wake was lost on the way.
func (m *sim) woken(token, record string) {
	sealed, err := base64.StdEncoding.DecodeString(record)
	i := slices.IndexFunc(m.phones, func(p *simPhone) bool { return p.token == token })
	if err == nil && i >= 0 && m.orng.IntN(4) > 0 {
		m.take(m.phones[i], sealed, false)
	}
}

// take applies a manifest of p's slot as the phone does to what it holds.
func (m *sim) take(p *simPhone, sealed []byte, fetch bool) {
	h := m.heldOf(p)
	before := *h
	why := m.takeInto(h, p, sealed, fetch)
	m.traces.took(m, p, sealed, fetch, why, before, h)
}

// takeInto is Mailbox.swift's apply (Mailbox.kt's twin) on what h holds, step for step,
// once a copy as old as its own limit has aged out (CopyStore.copy(for:)). A manifest under a host
// other than the one the phone holds the app at, or with a seq below the last taken, is
// refused, and so is an off naming no one, which MailboxManifest.decode never decodes. Off and removed wipe the copy unless untaken keeps it. A copy is taken
// only by a fetch, never a wake: the same seq the ledger names the copy store under is
// unchanged; one without the start page the phone opens the app at is never shown, and
// wipes the copy as an off does, through untaken; then one as old as its limit is refused, one of
// another person than the computer last took the phone for is refused and takes the copy
// held with it, one no newer than the same person's held is kept as unchanged, and one naming
// a body the store lacks and the relay doesn't hold as the phone reads changes nothing (see
// brings). It says which of these it took, for the phones' replay (see simTraceStep.Branch).
func (m *sim) takeInto(h *simHeld, p *simPhone, sealed []byte, fetch bool) (why string) {
	now := m.clock.now().Add(m.back)
	if h.aged(now) {
		h.person = ""
	}
	if sealed == nil {
		return "empty slot"
	}
	man, ok := m.openAs(p, sealed)
	switch {
	case !ok:
		return "doesn't open"
	case man.Host != p.host:
		return "another host"
	case man.Seq < h.seq:
		return "seq below"
	}
	person := m.userID(man)
	switch man.Kind {
	case mailbox.KindOff, mailbox.KindRemoved:
		if man.Kind == mailbox.KindOff && person == "" {
			return "off naming no one"
		}
		if m.untaken(h, man) {
			return man.Kind + " kept for a seq taken"
		}
		h.person, h.seq, h.stored, h.removed = "", man.Seq, false, h.removed || man.Kind == mailbox.KindRemoved
		h.off = man.Kind == mailbox.KindOff
		return man.Kind + " wipes"
	case mailbox.KindCopy:
		switch {
		case !fetch:
			return "copy by a wake"
		case man.Seq == h.seq && h.stored && h.person != "":
			return "copy unchanged"
		case !slices.ContainsFunc(man.Entries, func(e mailbox.Entry) bool { return e.Path == p.start }):
			kept := m.untaken(h, man)
			if !kept {
				h.person = ""
			}
			h.seq, h.stored, h.off = man.Seq, false, false
			if kept {
				return "copy without the start page kept for a seq taken"
			}
			return "copy without the start page wipes"
		case now.Sub(man.Made) >= copyLimit(man):
			return "copy older than its limit"
		case h.whoami != "" && person != h.whoami:
			h.person = ""
			return "another person's copy"
		case h.person == person && h.fetched.After(man.Made):
			h.seq, h.stored = man.Seq, true
			return "copy no newer than the one held"
		case !m.brings(h, man):
			return "copy whose body the relay lacks"
		default:
			fetched := man.Made // a copy ages from when its computer made it, or from now if that is later
			if now.Before(fetched) {
				fetched = now
			}
			h.person, h.made, h.fetched, h.limit, h.seq, h.stored = person, man.Made, fetched, copyLimit(man), man.Seq, true
			h.bodies = make([]string, len(man.Entries))
			for i, e := range man.Entries {
				h.bodies[i] = e.Body
			}
			h.old, h.took, h.removed, h.off = m.preLost[sha256.Sum256(sealed)], true, false, false
			// The first copy that came names the person before any whoami does (CopyStore.commit).
			if h.whoami == "" {
				h.whoami = person
			}
			return "copy taken"
		}
	}
	return "unknown kind"
}

// copyLimit is the limit L a phone keeps man's copy for (the phones' spec, section 8): its
// maxAge in seconds, capped at the phones' 30 days, which are also what one without it gets.
func copyLimit(man mailbox.Manifest) time.Duration {
	if man.MaxAge > 0 && man.MaxAge < int64(copyMaxAge/time.Second) {
		return time.Duration(man.MaxAge) * time.Second
	}
	return copyMaxAge
}

// aged is whether the copy h holds has aged out at now, in real time: as old as its limit.
func (h *simHeld) aged(now time.Time) bool { return h.person != "" && now.Sub(h.fetched) >= h.limit }

// brings is Mailbox.swift's bring (Mailbox.kt's twin) as the relay answers it: the copy
// comes in only when the relay holds each body the store lacks as the phone reads, or a
// failed fetch fails the take, with no seq or ledger write. A body of the copy held needs
// no fetch.
func (m *sim) brings(h *simHeld, man mailbox.Manifest) bool {
	for _, e := range man.Entries {
		if (h.person == "" || !slices.Contains(h.bodies, e.Body)) && m.relay.object(push.BoxBody+"/"+e.Chunk) == nil {
			return false
		}
	}
	return true
}

// untaken is Mailbox.swift's untaken(_:record:for:): whether a removed or off, or a copy
// without the phone's start page, leaves the copy held, which it does only for a seq taken
// already: one below the last taken, or the same seq once the ledger names no copy store
// for it. Each is ordered by seq alone, whatever its made and the copy's.
func (m *sim) untaken(h *simHeld, man mailbox.Manifest) bool {
	return man.Seq < h.seq || man.Seq == h.seq && !h.stored
}

// lostLedger marks what a restart without the ledger leaves to the copies' limits: each
// copy held, and each a slot holds.
func (m *sim) lostLedger() {
	for _, h := range m.holding {
		h.old, h.took = h.old || h.person != "", false
	}
	m.relay.mu.Lock()
	defer m.relay.mu.Unlock()
	m.until = time.Time{}
	for name, object := range m.relay.box {
		if strings.HasPrefix(name, push.BoxManifest+"/") {
			m.preLost[sha256.Sum256(object)] = true
		}
	}
}

// checkHeld has each phone read its slot half the time after a round the relay answered,
// and judges what it then holds, whatever its slot's history: P1, a phone that reaches the
// app holds no other person's copy; P2, none while the app keeps its person none; P3, a
// phone that lost the app holds none, and applied removed if it took one, or for a person a
// restore brought back, an off as the last record it took. A copy from before a restart
// without the ledger is left to its limit, and a revocation the relay answered busy, or
// never answered (see noAnswer), within mailboxRetry of the round's start goes again in the
// first round to begin after that wait (see answered).
func (m *sim) checkHeld(from int) {
	began := m.began(from)
	for _, p := range m.phones {
		if m.orng.IntN(2) == 0 {
			continue
		}
		m.read(p)
		h, slot := m.heldOf(p), slotOf(m.t, p.device)
		if h.old || slices.ContainsFunc(m.puts, func(w simPut) bool {
			return w.mode == "busy" && revoking(w.kind) && w.slot == slot && m.waitingAt(w, began)
		}) || m.noAnswer(slot, began, m.owes(p)) {
			continue
		}
		switch {
		case p.gone >= 0 && h.person != "" && !m.offLate(p, from):
			m.fail("after a round the relay answered, %s lost the app but holds %s's copy (P3)", p.dev.DeviceID, h.person)
		case p.gone >= 0 && h.took && !h.removed && !p.cut && !(m.revived[p.person] && h.off):
			m.fail("after a round the relay answered, %s lost the app but took no removed (P3)", p.dev.DeviceID)
		case p.gone >= 0 || h.person == "":
		case h.person != m.personOf(p):
			m.fail("after a round the relay answered, %s holds %s's copy, not %s's (P1)", p.dev.DeviceID, h.person, m.personOf(p))
		case m.keepsNone(p):
			m.fail("after a round the relay answered, the app keeps %s's person no copy (Keep Warm %s), but it holds one (P2)", p.dev.DeviceID, m.keep)
		}
	}
}

// costs checks the cost property: a device's revocations the relay took number at most 2 in
// any hour in which neither its access nor its person's keep changed, but for the change's
// own (see took). Like invariants 6 and 7 it holds between restarts, here each start that
// forgets what landed (m.restarts).
func (m *sim) costs() {
	now, regs, prev := m.clock.now().Add(m.back), m.d.pilot.reg.All(), m.scanned
	m.scanned = len(m.puts)
	states := map[string]string{} // by device, each phone's on it, as one device holds the app at each name it was added at
	for _, p := range m.phones {
		states[p.dev.DeviceID] += fmt.Sprint(p.gone >= 0, m.personOf(p), m.keepsNone(p), m.refused == p.name && m.page == "/", slotOf(m.t, p.device), holdsKey(regs, p.key))
	}
	// A phone answered with an error is never followed, so its PUTs go by its slot (see
	// put), and its access is whether the connector holds its registration: unsaved, until a
	// restart loses it.
	for slot, dv := range m.denied {
		states[slot] += fmt.Sprint(slices.ContainsFunc(regs, func(r push.Registration) bool { return r.Key == dv.key }))
	}
	for dev, state := range states {
		if m.prints[dev] != state {
			m.prints[dev], m.changed[dev], m.since[dev] = state, now, prev
		}
	}
	for dev := range m.prints {
		if _, seen := states[dev]; !seen {
			delete(m.prints, dev)
			m.changed[dev], m.since[dev] = now, prev
		}
	}
	for dev, n := range m.took(now) {
		if n > 2 && m.changed[dev].Before(now.Add(-time.Hour)) {
			m.fail("%s took %d revocations in the hour, with neither its access nor its person's keep changed (cost property)", dev, n)
		}
	}
}

// took is each device's revocations the relay took in the hour to now. Three things decide
// which count:
//   - from: it counts only those after the last start that forgets what landed, as the
//     redesign doc's cost rules hold between restarts (its Pacing). oldSave makes a start
//     that read an old save one of them (seed 1013378).
//   - first: the first in each slot since the device's last change is the change's,
//     whenever it lands, as a busy answer or a relay down holds it past the change's
//     minute (seed 2000305). A change comes between two scans, so its first landings are
//     the first from the puts the scan before it saw. Every later one in the slot counts,
//     across a start too.
//   - resends: after that start, the first landing in each slot it noted is the start's
//     resend when it is the noted kind, as the doc's failure table has a start from the
//     last save send its landings again (seed 3530250). It goes once a slot, so
//     a second landing counts.
func (m *sim) took(now time.Time) map[string]int {
	from, resends := 0, map[string]string(nil)
	if len(m.restarts) > 0 {
		last := m.restarts[len(m.restarts)-1]
		from, resends = last.puts, maps.Clone(last.resends)
	}
	took, first := map[string]int{}, map[string]bool{} // first: the slots whose change's landing went
	for i, w := range m.puts {
		resend := false
		if kind, noted := resends[w.slot]; noted && i >= from && w.landed() {
			resend = w.kind == kind
			delete(resends, w.slot)
		}
		if w.kind != mailbox.KindOff && w.kind != mailbox.KindRemoved || !w.landed() {
			continue
		}
		if i >= m.since[w.who] && !first[w.slot] {
			first[w.slot] = true
			continue
		}
		if i >= from && !resend && !w.clock.Add(w.back).Before(now.Add(-time.Hour)) {
			took[w.who]++
		}
	}
	return took
}

// resent is each slot, with its kind, whose last landing is a revocation the save a start
// read doesn't hold as that kind revoked and confirmed, with a Sum: the start sends it again
// (the redesign doc's failure table), as revoke skips only that. Any other landing in the
// slot after it clears it.
func (m *sim) resent(saved mailbox.Record) map[string]string {
	resends := map[string]string{}
	for _, w := range m.puts {
		switch {
		case !w.landed():
		case w.kind == mailbox.KindOff || w.kind == mailbox.KindRemoved:
			resends[w.slot] = w.kind
		default:
			delete(resends, w.slot)
		}
	}
	for slot, kind := range resends {
		if s := saved.Slots[slot]; s.Kind == kind && s.Revoked && s.Sum != "" {
			delete(resends, slot)
		}
	}
	return resends
}

// landed is whether the relay stored w and the connector heard so, or booked it so.
func (w simPut) landed() bool {
	return w.stored() && w.mode != "lose" || w.booked
}

// book reads from what the connector did whether the last put, a revocation's or empty
// starter's answered stale at its own seq, is its landing (boxRound.heldOwn): when the next
// request, a put to next or none once next is "", isn't its resend. A booking holds only
// when the relay held one of this start's tries under that seq, and the read that came
// between was answered with those bytes. m.mu is held.
func (m *sim) book(next string) {
	if m.booking >= len(m.puts) {
		m.booking = len(m.puts)
		return
	}
	m.booking = len(m.puts)
	w := &m.puts[len(m.puts)-1]
	read := simRead{fault: "none"}
	m.relay.mu.Lock()
	resent := next == w.slot && len(m.relay.requests) == w.pos+1
	for i := len(m.reads) - 1; i >= 0 && m.reads[i].pos > w.pos; i-- {
		if r := m.reads[i]; r.name == w.slot && r.pos == w.pos+1 {
			read = r
			break
		}
	}
	m.relay.mu.Unlock()
	if resent || !w.counts || w.refused || w.busy || !w.stale || !w.equal || !revoking(w.kind) {
		return
	}
	// Past the round's cap it reads nothing back, and its resend can't start (heldOwn and
	// store): undecided.
	if !w.end.Before(m.tickAt.Add(roundTimeout)) {
		return
	}
	w.booked, m.retry = true, ""
	if read.fault != "answered" || m.tries[read.sum] != w.seq {
		m.fail("slot %s: the connector took the relay's stale answer to its %s at seq %d as its landing, read back %s, no try of this start's under that seq (read-back booking)", w.slot, w.kind, w.seq, read.fault)
	}
}

// stored is whether the relay took the write, its answer heard or lost.
func (w simPut) stored() bool {
	return w.counts && !w.refused && !w.stale && !w.busy
}

// manifestSum is a manifest's Sum as the ledger keeps it (boxTarget.sum).
func manifestSum(man mailbox.Manifest) string {
	man.Seq, man.Made = 0, time.Time{}
	data, _ := json.Marshal(man)
	h := sha256.Sum256(data)
	return hex.EncodeToString(h[:])
}

// markSaved is whether the save a start would read holds send's mark of slot for the
// revocation going under seq.
func (m *sim) markSaved(slot string, seq int64) bool {
	data, failing := m.failing["mailbox.json"]
	if !failing {
		data, _ = os.ReadFile(filepath.Join(m.d.stateDir, "mailbox.json"))
	}
	var saved mailbox.Record
	json.Unmarshal(data, &saved)
	s := saved.Slots[slot]
	return s.Revoked && s.RevSeq == seq
}

// noteGap notes each slot a start's save holds a confirmed revocation at while the relay
// holds another, by Sum, that landed with no mark saved, as while mailbox.json can't be
// saved: the connector takes a want with the saved Sum as confirmed and sends nothing (the
// redesign doc's failing-save residual). A crash after send's mark was saved is no gap:
// the start finds the slot in doubt and sends again.
func (m *sim) noteGap(saved mailbox.Record) {
	for _, key := range slices.Sorted(maps.Keys(saved.Slots)) {
		s := saved.Slots[key]
		if s.Sum == "" || !revoking(s.Kind) {
			continue
		}
		for i := len(m.puts) - 1; i >= 0; i-- {
			if w := m.puts[i]; w.slot == key && w.stored() {
				if revoking(w.kind) && w.unsaved && w.sum != s.Sum {
					m.gaps[key], m.gapPuts[key] = true, i
					m.note("slot %s: the save holds a %s the relay's unsaved %s went over", w.who, s.Kind, w.kind)
				}
				break
			}
		}
	}
}

// outlived names what still keeps p from the app, or its slot's revocation waiting, as
// settle registers it, an hour of real time after failures stopped, "" for none: a gap,
// or a busy answer's retry wait or an unanswered revocation's, whose deadline should have
// passed by then, or an unmap, which two sweeps' maps should have found by then, so p lost
// the app.
func (m *sim) outlived(p *simPhone) string {
	m.tmu.Lock()
	unmapped, until := m.unmapped[p.dev.DeviceID], m.hidden[p.dev.DeviceID]
	m.tmu.Unlock()
	owes := m.owes(p)
	m.mu.Lock()
	defer m.mu.Unlock()
	switch slot := slotName(p.device); {
	case unmapped:
		return "an unmap"
	case m.realNow().Before(until):
		return "a gap (" + until.Add(-m.back).Format("15:04") + " on the computer's clock)"
	case slices.ContainsFunc(m.puts, func(w simPut) bool { return w.mode == "busy" && w.slot == slot && m.waiting(w) }):
		return "a busy answer's retry wait"
	case m.noAnswer(slot, m.realNow(), owes):
		return "an unanswered revocation's retry wait"
	}
	return ""
}

// quietHour is settle's last hour, once the copies converged, and checks the loop is quiet:
// 4 rounds at most. A round's index refused stale goes again at once a day ahead, so rounds
// count by the minute, not by index. Every failure has stopped by then, so the hour draws no
// cut, whose restart would resend each copy that landed since the round's answer, a round
// and a write each (seed 8200722). A cut earlier in settle still comes, so settle's
// convergence covers one.
func (m *sim) quietHour() {
	m.quiet = true
	rounds := m.rounds
	m.live(time.Hour)
	m.quiet = false
	if rounds = m.rounds - rounds; rounds > 4 {
		m.fail("%d rounds in the hour after it converged", rounds)
	}
}

// settle has every failure stop, and every phone that reaches the app register again and
// open it, as at its next start, runs the loop two hours, and checks the relay converged: each phone
// that reaches the app holds its person's copy as the app answers now, each that lost it
// its removed record, carried by a wake too, and the loop is quiet.
func (m *sim) settle() {
	for _, name := range slices.Sorted(maps.Keys(m.failing)) {
		m.disk(name)
	}
	m.setRelay("")
	// Before any phone registers again, each that had a copy and whose person the app keeps
	// none holds off within the hour. So does each whose person's start page the app refuses,
	// with no write to bring a build, once a build found that refusal before the hour: the
	// grace and the mailbox's waits after it take less (rule 8). A slot at a name its node
	// has since left holds what it holds, as does one whose phone the connector holds no
	// registration of until it registers again. Then, while the app refuses no one, a refusal a
	// direct fetch finds takes its person's slots off the same way (see quietRefusal).
	m.fetchRefusal()
	began := m.clock.now()
	m.live(time.Hour)
	for _, p := range m.phones {
		switch kind, off := m.holdsOff(p); {
		case p.gone >= 0 || !p.had || off || m.roomHeld():
		case m.keepsNone(p):
			m.fail("an hour after failures stopped, the app keeps %s's person no copy (Keep Warm %s), but its slot holds %q (off invariant)", p.dev.DeviceID, m.keep, kind)
		case m.named(p) && !m.regGone(p.key) && m.refusalFound(p, began):
			m.fail("an hour after failures stopped, with no write, the app has refused %s's person's start page since before the hour, as a build found, but its slot holds %q (off invariant)", p.dev.DeviceID, kind)
		}
	}
	m.quietRefusal()
	// Then the app keeps everyone a copy again. A build that found none waits for the app
	// to change, so it is written once the phones open it.
	m.pages.Lock()
	lacked := len(m.lacks) > 0
	m.pages.Unlock()
	changed := m.refused != "" || lacked || m.keep != keepWarmEveryone || slices.ContainsFunc(m.phones, func(p *simPhone) bool { return m.foundNone(m.personOf(p)) })
	if m.refused != "" {
		m.refuse()
	}
	if m.keep != keepWarmEveryone {
		m.setKeepWarm(keepWarmEveryone)
	}
	live := 0
	for _, p := range m.phones {
		if p.gone < 0 && m.named(p) {
			if why := m.outlived(p); why != "" {
				m.fail("settle registers %s, but %s outlived settle's hour", p.dev.DeviceID, why)
			}
			m.send("coach", p.dev, http.MethodPost, pushPath, p.device.body(true))
			m.opens(p)
			live++
		}
	}
	// A phone answered with an error may still be registered, and the connector copies to
	// it unseen (see watch): its copy takes a pace too.
	for _, r := range m.d.pilot.reg.All() {
		for _, dv := range m.denied {
			if r.App == "coach" && r.Key == dv.key {
				live++
			}
		}
	}
	if changed {
		m.write("coach")
	}
	// The day's writes may not cover every phone's copy: they start over at the relay's
	// 00:00, a sleep away. Then every guest takes a pace, and the owner and the paces in
	// hand two more. A day too short for them all takes another.
	for range 3 {
		m.haveWrites(live)
		m.live(max(time.Hour, time.Duration(live+3)*mailboxPace))
		// A day the cap cut short holds every copy to its end without running short.
		if !slices.ContainsFunc(m.phones, func(p *simPhone) bool { return p.gone < 0 && m.named(p) && !m.current(p) }) {
			break
		}
	}
	// The loop has converged once its index has too: the ledger's rebuild is over, at its
	// day's deadline at the latest, and the relay holds no index more than a day past the
	// connector's seqs, which the index passes a day a round (the redesign doc's step 5,
	// whose rate TestMailboxAnIndexDaysAheadLandsADayARound holds, since rounds before the
	// quiet hour count against no bound).
	// A stop the loop drew itself (see cut) leaves its restart's work to come, which gives
	// every job a reason: the loop runs on until a pace and a tick pass with no round (item
	// 51, seed 9741436).
	restarts, rounds, still := len(m.restarts), m.rounds, m.clock.now()
	draining := func() bool {
		if m.rounds != rounds {
			rounds, still = m.rounds, m.clock.now()
		}
		return len(m.restarts) > restarts && m.clock.now().Sub(still) <= mailboxPace+simTick
	}
	for end := m.clock.now().Add(25 * time.Hour); m.d.pilot.box.ledger.Read().Rebuilding != nil || m.indexAhead() || draining(); m.live(mailboxRetry) {
		if !m.clock.now().Before(end) {
			var never []string
			if m.d.pilot.box.ledger.Read().Rebuilding != nil {
				never = append(never, "the lost ledger's rebuild never ended")
			}
			if m.indexAhead() {
				never = append(never, "the relay still holds an index more than a day past the connector's seqs")
			}
			if draining() {
				never = append(never, "the rounds after a stop it drew never ended")
			}
			m.fail("25 hours after failures stopped, the loop never converged: %s", strings.Join(never, ", and "))
			break
		}
	}
	m.quietHour()
	for _, p := range m.phones {
		man, ok := m.open(p)
		switch {
		case m.gaps[slotOf(m.t, p.device)]: // the failing-save residual (see noteGap)
		case p.gone >= 0 && !p.had:
		case p.gone >= 0 && (!ok || man.Kind != mailbox.KindRemoved && !((m.revived[p.person] || p.cut) && man.Kind == mailbox.KindOff)):
			m.fail("%s lost the app, but its slot holds %q", p.dev.DeviceID, man.Kind)
		case p.gone >= 0 && !slices.ContainsFunc(m.wakesOf(p.phone, p.gone), func(r string) bool { return r != "" }) &&
			// A removed record a wake carried before the phone registered again, with no copy
			// over it since, is the one it holds: nothing new to wake it for.
			!slices.ContainsFunc(m.wakesOf(p.phone, 0), func(r string) bool { return m.carries(p, r) }):
			m.fail("%s's removed record went in no wake", p.dev.DeviceID)
		case p.gone >= 0:
		// One holding the app at a name the node has no more reaches it at neither: its slot
		// holds what it held (the redesign doc's rename residual), which P1 to P3 judge.
		case !m.named(p):
		case ok && man.Kind == mailbox.KindRemoved && m.removedBack(p, m.d.pilot.reg.All()):
		case !ok || man.Kind != mailbox.KindCopy:
			m.fail("%s reaches the app, but its slot holds %q", p.dev.DeviceID, man.Kind)
		case m.userID(man) != m.personOf(p) || !slices.ContainsFunc(man.Entries, func(e mailbox.Entry) bool {
			return e.Path == p.start && bodyOf(m.t, m.relay, e) == m.greeting("coach", p.name)
		}):
			m.fail("%s's copy isn't %s's as the app answers now", p.dev.DeviceID, p.name)
		case man.MaxAge != m.maxAge():
			m.fail("%s's copy goes for %d seconds once the loop converged, not for the app's limit, %d (limit)", p.dev.DeviceID, man.MaxAge, m.maxAge())
		}
	}
	m.startersLimited()
}

// haveWrites sleeps to the relay's 00:00 unless the day's writes cover a copy for each of
// live phones.
func (m *sim) haveWrites(live int) {
	now := m.relayNow()
	if !m.short.IsZero() || m.left(now) < live*max(m.most, 3+int(m.apps["coach"].scripts.Load())) {
		m.note("sleep to the relay's 00:00")
		m.sleep(now.UTC().Truncate(24 * time.Hour).Add(24 * time.Hour).Sub(now))
	}
}

// startersLimited checks, once the loop has converged, that each open invite's starter
// with entries that the relay holds at the node's name carries the app's limit now. The
// connector holds a closed invite's name with an empty starter, which carries none.
func (m *sim) startersLimited() {
	host := m.d.node("coach").DNSName()
	var keys []string
	m.d.sh.mu.Lock()
	for _, inv := range m.d.sh.st.Invites {
		if key := starterKey(inv, host); inv.Signed && inv.openAt(m.clock.now()) && (inv.Host == "" || inv.Host == host) && key != "" {
			keys = append(keys, key)
		}
	}
	m.d.sh.mu.Unlock()
	for _, key := range keys {
		st, sealed := m.starterAt(key), m.relay.object(key)
		if st == nil || len(st.signer) == 0 || sealed == nil {
			continue
		}
		var man mailbox.Manifest
		if plain, err := seal.OpenStarter(st.key, st.signer, sealed); err == nil && json.Unmarshal(plain, &man) == nil && len(man.Entries) > 0 && man.MaxAge != m.maxAge() {
			m.fail("%s: the starter goes for %d seconds once the loop converged, not for the app's limit, %d (limit)", key, man.MaxAge, m.maxAge())
		}
	}
}

// indexes is how many indexes the relay was sent: one a round that reached it, and its
// at-once resend after a stale refusal.
func (m *sim) indexes() int { return len(m.relay.calls("/v1/box/index")) }

func (m *sim) open(p *simPhone) (mailbox.Manifest, bool) {
	return m.openAs(p, m.relay.object(slotOf(m.t, p.device)))
}

// peek is open for a check that leaves the run's path as it was: slotOf's ParseKey seals
// to the key to check it, which draws from the seed's random stream, so a new check names
// the slot from the key alone (see slotName).
func (m *sim) peek(p *simPhone) (mailbox.Manifest, bool) {
	return m.openAs(p, m.relay.object(slotName(p.device)))
}

// slotName is the slot slotOf names, without the seal that checks the key.
func slotName(dv device) string {
	raw, _ := base64.StdEncoding.DecodeString(dv.key)
	return push.BoxManifest + "/" + seal.SlotName(raw)
}

// carries is whether a wake's record is the very object the relay holds at the phone's
// slot. A wake goes only at a heard landing, with the object that landed (boxRound.put), or
// at a booked one with the bytes read back (heldOwn), and no other stale answer is a
// landing, so the same record sealed again, or with another made, is another write.
func (m *sim) carries(p *simPhone, record string) bool {
	return record == base64.StdEncoding.EncodeToString(m.relay.object(slotOf(m.t, p.device)))
}

func (m *sim) openAs(p *simPhone, sealed []byte) (mailbox.Manifest, bool) {
	var man mailbox.Manifest
	if sealed == nil {
		return man, false
	}
	plain, err := seal.OpenManifest(p.priv, sealed)
	if err != nil || json.Unmarshal(plain, &man) != nil {
		m.fail("%s's slot doesn't open: %v", p.dev.DeviceID, err)
		return man, false
	}
	return man, true
}

func (m *sim) userID(man mailbox.Manifest) string {
	var who whoamiView
	json.Unmarshal(man.Whoami, &who)
	return who.UserID
}

func (m *sim) personOf(p *simPhone) string {
	if p.person == "" {
		return ownerID.Login
	}
	return Guest{Person: p.person}.UserID()
}

// watch follows each slot's staleness after a minute's round, on the relay's clock, and
// checks invariants 1, 2, 3 and 5's 00:00. A slot is stale while it doesn't hold its
// person's copy as the app answers now, and free to take a copy while the relay answers,
// the files save, the node has the name the phone holds the app at, the connector knows the
// phone and holds back nothing for a failure, and the day's writes cover a copy for every
// stale slot. A day that runs short frees them
// again at the relay's next 00:00. A sleep starts every wait again.
func (m *sim) watch() {
	now := m.relayNow()
	for _, w := range m.puts[m.watched:] {
		if w.round >= 0 {
			m.ends[w.round] = m.realNow()
		}
	}
	if m.probing && !m.heard && !m.probeGuessed {
		m.unanswered[m.probeDay]++
	}
	if m.probing && m.crash != 2 {
		m.cutRow = 0 // the probe's round went uncut
	}
	m.probing, m.probeCopy = false, false
	if m.crash == 1 {
		m.crash = 0 // nothing came after the answer
	}
	// A copy held for the budget waits for the relay's next pace (ruling 5). One held with
	// no word of the day's writes waits only for the next round, and one held soon after
	// the relay's clock drifted may be off by the drift, until an answer's date says. A
	// spent day's build waits too, but holds no copy for the budget: the day's copies wait
	// for its end (see boxRound.finish).
	spent := m.d.pilot.box.copies(m.d.pilot.relayTime(m.clock.now()), m.proof) == copiesWaiting
	m.goneLong()
	m.capCheck()
	for key, p := range m.d.pilot.box.paced {
		if now.Sub(m.drifted) < 2*mailboxPace {
			break
		}
		if p.at == p.copied {
			m.landings[key] = p.gen
		}
		seen := m.holds[key]
		if p.until.IsZero() || seen.Equal(p.until) || !p.until.After(m.d.pilot.relayTime(m.clock.now())) {
			continue
		}
		m.holds[key], m.holdGens[key] = p.until, p.gen
		// A hold's release is in the relay's time, which a clock set back doesn't move (see
		// boxRound.hold): a landing's is no hold, and one seen before was judged as it came, a
		// spent day's while the day read spent.
		if spent || m.landings[key] == p.gen {
			continue
		}
		release := p.until
		if early := release.Add(mailboxPace / 2).Truncate(mailboxPace).Sub(release); early > 5*time.Second {
			m.fail("pace %s, slot %s: a copy held back goes again at %s, %v before the relay's next pace (ruling 5)", paceName(now), key, mailbox.Wire(release).UTC().Format("15:04:05"), early)
		}
		// A hold with room for a long copy (L3), printed: a hold goes at its copy's turn in the
		// pace its round was planned in, the one its round began in.
		for _, s := range m.slots {
			if "coach "+s.who != key || !m.isLong(s) || len(m.timed) == 0 {
				continue
			}
			r := m.timed[len(m.timed)-1]
			at := r.from.Add(r.rel).Truncate(mailboxPace)
			stats, _ := m.paceStats(byAnswer)
			if st := stats[at]; st != nil && share(at, st.left)-st.writes >= 2 {
				fmt.Printf("seed %d: pace %s, slot %s: its copy longer than one round was held to %s with %d writes of the pace's share %d of %d left (L3)\n", m.seed, paceName(at), s.who, mailbox.Wire(release).UTC().Format("15:04:05"), share(at, st.left)-st.writes, share(at, st.left), st.left)
			}
		}
	}
	// A sleep, or the relay's clock drifting ahead across a pace's start (see drift), since
	// the last watch moved the relay's clock on with no round run across the gap. A clock
	// set moves no pace (see stepBack), and a drift back is back's. A long round is no jump:
	// watch runs after each, its length and a tick apart. A jump has three readers here.
	// Invariant 1 judges no pace across it: due is exact in real time, but no round ran in
	// the stretch the relay's clock skipped. The watch isn't clean, so invariant 2's waits
	// and invariant 3's since start again. And a day that ran short sets no dawn, so
	// invariant 5 skips that day's.
	jumped := m.leapt
	m.leapt = false
	// A relay clock that drifts back across a pace's start leaves that pace minutes in, too
	// soon to judge (invariant 1), and the pace it goes back into begins again.
	back := now.Before(m.seen1)
	m.seen1 = now
	// A long slot's paces that are over are judged before anything below can end its since
	// (its copy landing among this watch's puts, its phone no longer free or no longer stale,
	// a day that ran short), each by the n of its last watch as a stale slot (see progress).
	for _, key := range slices.Sorted(maps.Keys(m.slots)) {
		if s := m.slots[key]; m.isLong(s) && s.n > 0 && key != m.failSlot {
			m.progress(s, s.n, now, jumped || back)
		}
	}
	day := now.UTC().Truncate(24 * time.Hour)
	// The connector reaches a pace by its reading of the relay's clock where it can begin
	// one, between watches too (see fakeRelay.dated), so the clock is now in the pace the
	// connector reached there.
	m.relay.mu.Lock()
	dated := m.relay.dated
	m.relay.mu.Unlock()
	if c := connectorPace(now, dated); c.After(now.Truncate(mailboxPace)) && c.After(m.top) {
		m.top = c
	}
	if pace := now.Truncate(mailboxPace); !pace.Equal(m.paceAt) {
		// No hold while there is room (invariant 1). This round's puts before the pace's end
		// landed in it, though the loop below reads them after this. A watch may cross more
		// than one pace's start, so the pace judged ends at its own end, not at now's pace. A
		// pace the link had no room for the slot in, whole, holds it none (see filled), and
		// neither does one whose budget was spent before the slot's copy could go in it (see
		// heldByBudget).
		end := m.paceAt.Add(mailboxPace)
		landed := m.landed || slices.ContainsFunc(m.puts[m.watched:], func(w simPut) bool { return w.at.Before(end) && lands(w) })
		// A slot whose device is due only past the pace's end, its round a tick after its due
		// on the relay's clock as it read then, is owed nothing in it (see due and relayAt).
		// One due inside it is owed the link's room from that round on: the device builds once its last build is a pace old
		// (mailboxState.mayCopy), so no round before could send its copy.
		// With no first slot, soon's is judged, due as the pace's first round began (see wroteDue).
		var firstDue time.Time
		if n := m.soon; m.first == nil && n != nil {
			m.first, m.firstAt, m.firstLast, firstDue = n.s, n.since, n.last, n.at
		}
		due := m.relayAt(m.due(m.firstLast).Add(simTick))
		if !firstDue.IsZero() {
			due = firstDue
		}
		owed := m.paceAt
		if due.After(owed) {
			owed = due
		}
		if s := m.first; s != nil && !m.isLong(s) && !jumped && !back && !m.reentered && !landed && s.since.Equal(m.firstAt) && !due.After(end) && !m.builtInPace(s.who, m.firstLast, end) && !m.filled(s, owed, end) {
			key := ""
			for k, o := range m.slots {
				if o == s {
					key = k
				}
			}
			if r, ok := m.movedOut[key]; ok {
				m.next = &simNext{s: s, key: key, since: s.since, round: r, at: len(m.puts), restarts: len(m.restarts), pace: m.paceAt}
			} else if !m.heldByBudget(s, key, m.paceAt, owed) {
				m.fail("pace %s, slot %s: stale since %s in the pace, with the day's writes to cover it, and no copy landed in the pace (invariant 1)%s",
					paceName(m.paceAt), s.who, s.since.UTC().Format("15:04:05"), m.rebuildIn(m.paceAt, end))
			}
		}
		// The connector stays in the pace it had reached (nowLocked), so the one the clock
		// drifts back into, and that one again as the clock comes to it, isn't judged.
		if m.reentered = !pace.After(m.top) && !pace.Before(m.top.Add(-mailboxPace)); !m.reentered {
			m.top = pace
		} else {
			m.reentries[pace] = true
		}
		m.paceAt, m.landed, m.first, m.soon = pace, false, nil, nil
	}
	// Each phone's slot is tracked before its puts are read, so a copy that lands in the
	// minute its phone registered counts too (invariant 3, and cut's unsettled).
	for _, p := range m.phones {
		key := slotOf(m.t, p.device)
		if m.slots[key] == nil {
			m.slots[key] = &simSlot{}
		}
		m.slots[key].who, m.slots[key].guest = p.dev.DeviceID, p.person != ""
	}
	for i, w := range m.puts[m.watched:] {
		n := m.watched + i + 1
		if w.slot != "" && w.counts && !w.refused && !w.busy && (!w.stale || w.booked) {
			m.ordered(w, now)
			m.unlearned[w.slot] = w.mode == "lose" && !w.booked
			delete(m.dropped, w.slot)
		}
		// One before the pace's end counted for the pace before (above).
		m.landed = m.landed || lands(w) && !w.at.Before(m.paceAt)
		if w.kind != mailbox.KindCopy && w.kind != mailbox.KindStarter || !w.counts || w.refused || w.busy || w.stale {
			continue
		}
		// A copy the ledger lost the landing of takes a turn once as a stale slot's does: each
		// slot of its kind waiting behind it waits a pace more (invariant 2). No starter or other
		// resend earns one.
		if m.unsettled[w.slot] {
			for key, o := range m.slots {
				if key != w.slot && o.guest == w.guest && !o.since.IsZero() {
					o.behind++
				}
			}
		}
		s := m.slots[w.slot]
		if s == nil {
			continue
		}
		// No overtaking among guests (invariant 3). A probe goes as the first copy due, whatever
		// the budget, while one the budget held before its round waits for the next pace all
		// the same (see boxRound.hold): the probe passing it takes it no turn. A slot nothing
		// landed at since the ledger started over, as a new key's, goes by its phone's last
		// copy tried since the start, across the device's keys, as send orders it (see ordered).
		probe := m.probeIDs[w.copy]
		for _, o := range m.slots {
			p, q := m.d.pilot.box.paced["coach "+o.who], m.paces["coach "+o.who]
			if probe && p.until.After(m.d.pilot.relayTime(m.clock.now())) && p.until.Equal(q.until) && p.gen == q.gen && p.copied == q.copied {
				continue
			}
			last, try := o.landedR, m.tried[o.who]
			if try.at.After(last) {
				last = try.at
			}
			if !try.unknown && s.guest && o.guest && o != s && s.landedN > 0 && !o.since.IsZero() && o.sinceN < s.landedN && !last.After(s.landedR.Add(-mailboxPace)) {
				m.fail("pace %s, slot %s: landed at %s and again now, while %s, stale since %s with its last copy a pace older, landed none (invariant 3)",
					paceName(now), s.who, s.landed.UTC().Format("15:04:05"), o.who, o.since.UTC().Format("15:04:05"))
			}
		}
		s.landed, s.landedR, s.landedN, s.since, s.longN = w.at, w.clock.Add(w.back), n, time.Time{}, max(s.longN, n)
		delete(m.unsettled, w.slot)
	}
	m.watched, m.paces = len(m.puts), maps.Clone(m.d.pilot.box.paced)
	// A revocation record a clearing index dropped (the record invariant) lands again within
	// mailboxRetry of minutes the relay takes writes, while its phone still reads that slot
	// and is owed it.
	for slot := range m.dropped {
		i := slices.IndexFunc(m.phones, func(p *simPhone) bool { return slotOf(m.t, p.device) == slot })
		if i < 0 || !m.owedRecord(m.phones[i]) {
			delete(m.dropped, slot)
			continue
		}
		if (m.mode == "" || m.mode == "full" || m.mode == "lose") && !m.roomHeld() {
			m.dropped[slot]++
		}
		if m.dropped[slot] > int(mailboxRetry/time.Minute)+1 {
			m.fail("slot %s: a revocation record a clearing index dropped went unlanded for %d minutes of a working relay, past the retry (record invariant)", slot, m.dropped[slot])
		}
	}
	if !m.short.IsZero() && m.short.Before(day) {
		m.short = time.Time{}
		if !jumped {
			m.dawn = day
		}
	}
	box, boot, relayNow := m.d.pilot.box, m.clock.sinceBoot(), m.d.pilot.relayTime(m.clock.now())
	box.mu.Lock()
	clean := m.mode == "" && len(m.failing) == 0 && !jumped && !box.hold.After(relayNow)
	box.mu.Unlock()
	clean = clean && !m.indexAhead()
	regs := m.d.pilot.reg.All()
	var stale []*simSlot
	for _, p := range m.phones {
		key := slotOf(m.t, p.device)
		s := m.slots[key]
		free := clean && !m.gaps[key] && p.gone < 0 && m.named(p) && !m.isUnmapped(p) && !m.lacking(p) && !m.keepsNone(p) && !m.unjudged(p) && holdsKey(regs, p.key) && !m.removedBack(p, regs)
		for _, k := range []string{"coach " + m.personOf(p), key} {
			free = free && !box.waiting(k, box.waits[k].kind, "coach", boot) // whatever failed there
		}
		if !free || m.current(p) {
			m.unstale(s)
			continue
		}
		stale = append(stale, s)
	}
	// A phone answered with an error may still be registered, and the connector copies to
	// it unseen: count each as stale, owners and guests apart.
	var owners, guests int
	count := func(guest bool) {
		if guest {
			guests++
		} else {
			owners++
		}
	}
	for _, r := range regs {
		for _, dv := range m.denied {
			if r.App == "coach" && r.Key == dv.key {
				count(!r.Owner)
			}
		}
	}
	for _, s := range stale {
		count(s.guest)
	}
	if m.left(now) < (owners+guests)*max(m.most, 3+int(m.apps["coach"].scripts.Load())) {
		m.short = day
	}
	// A first slot moved past the pace's end takes its copy in the next round, the first watch
	// after one ran, unless it stopped being stale and free to take one, the day ran short, the
	// round moved it again, a start that lost, failed or restored an old ledger forgot the plan
	// (sim.restarts), or the next pace's share went before its turn (see spentBefore)
	// (invariant 1).
	if n := m.next; n != nil && m.indexes() > n.round {
		m.next = nil
		_, again := m.movedOut[n.key]
		if m.short.IsZero() && !again && n.restarts == len(m.restarts) && n.s.since.Equal(n.since) && !slices.ContainsFunc(m.puts[n.at:], func(w simPut) bool {
			return w.kind == mailbox.KindCopy && w.who == n.s.who && w.counts && !w.refused && !w.busy && !w.stale
		}) && !m.spentBefore(n) {
			m.fail("pace %s, slot %s: stale since %s in the pace, with the day's writes to cover it, and no copy landed in the pace or in the round after the one that moved it past its end (invariant 1)%s",
				paceName(n.pace), n.s.who, n.since.UTC().Format("15:04:05"), m.rebuildIn(n.pace, now))
		}
	}
	if !m.short.IsZero() {
		for _, s := range stale {
			m.unstale(s)
		}
		return
	}
	for _, s := range stale {
		if s.since.IsZero() {
			s.since, s.sinceN, s.behind = now, len(m.puts), 0
			m.longSince(s, m.keyOf(s))
		}
		// The failing slot is stale ahead of the rest, though no judge while it fails, of this
		// or of a hold (see failingGuest).
		if s == m.slots[m.failSlot] {
			continue
		}
		// Bounded wait (invariant 2): G+2 paces for a guest, and for an owner's phone 1 more
		// than the owner's phones stale, since a spent budget's floor is one owner copy a pace,
		// each the most stale at once while it waited. G counts guests' phones alone: send
		// orders them ahead of starters, so a starter takes no turn from one.
		ahead, n := owners, 1
		if s.guest {
			ahead, n = guests, 2
		}
		s.behind = max(s.behind, ahead)
		n += s.behind
		s.n = n
		// A wait the link had no room for counts none of the paces (see saturated). A long
		// copy's paces go by the progress rule instead, judged above.
		if from, to := m.saturated(s); !m.isLong(s) && !now.Before(s.since.Add(to.Sub(from)).Truncate(mailboxPace).Add(time.Duration(n+1)*mailboxPace)) {
			m.fail("pace %s, slot %s: stale since %s, past its %d paces (invariant 2)%s", paceName(now), s.who, s.since.UTC().Format("15:04:05"), n, m.rebuildIn(s.since, now))
			s.since = now
		}
		// Invariant 1 judges a slot stale as the pace began: one seen at a watch in the pace's
		// first two ticks, whose copy has the rest of the pace to land. The pace's first watch
		// alone would miss a slot gone stale in the round that watch followed. A later watch can
		// first see a slot gone stale after the pace began (seed 140), so a pace whose first
		// watch a long round took two ticks in or more judges no slot here: judgePlan judges the
		// copies a round moved past it, and invariant 2 bounds the rest.
		if m.first != nil || m.landed || now.Sub(m.paceAt) >= 2*simTick {
			continue
		}
		// A slot nothing landed at since the ledger started over goes by its phone's last copy
		// tried since the start (see lastCopy): one in the tick before the pace may hold it to
		// the next, unless mayCopy's write arm lets it go in the pace's first round (see
		// wroteDue), judged then in a pace with no first slot: in a pace with one, the grant still
		// forgives it, and invariant 2 bounds it. A long one goes by the progress rule.
		last, lastR := m.lastCopy(s)
		if m.isLong(s) {
			continue
		}
		if !last.After(m.paceAt.Add(-simTick)) {
			m.first, m.firstAt, m.firstLast = s, s.since, lastR
		} else if m.soon == nil {
			if due := m.wroteDue(s); !due.IsZero() {
				m.soon = &simSoon{s: s, since: s.since, last: lastR, at: due}
			}
		}
	}
	// Trusting the day (invariant 5): after a day that ran short, a stale slot lands within
	// 2 paces of the relay's 00:00, unless the link had no room for it in them (see filled).
	if !m.dawn.IsZero() && !now.Before(m.dawn.Add(2*mailboxPace)) {
		// A slot that went stale past the first pace, as one registered then, waits as any does.
		due := slices.IndexFunc(stale, func(s *simSlot) bool {
			return !s.since.After(m.dawn.Add(mailboxPace)) && s != m.slots[m.failSlot] && !m.isLong(s) && !m.filled(s, m.dawn, m.dawn.Add(2*mailboxPace))
		})
		if due >= 0 && !slices.ContainsFunc(m.puts, func(w simPut) bool {
			return w.kind == mailbox.KindCopy && w.counts && !w.refused && !w.busy && !w.at.Before(m.dawn)
		}) {
			m.fail("pace %s, slot %s: the day before ran short, and no copy landed within 2 paces of the relay's 00:00 (invariant 5)", paceName(now), stale[due].who)
		}
		// A long one has a wet pace in them (L5).
		for _, s := range stale {
			key, next := m.keyOf(s), m.dawn.Add(mailboxPace)
			if !s.since.After(next) && s != m.slots[m.failSlot] && m.isLong(s) && !m.wetIn(key, m.dawn, next) && !m.wetIn(key, next, next.Add(mailboxPace)) {
				m.fail("pace %s, slot %s: the day before ran short, and none of its copy longer than one round went up within 2 paces of the relay's 00:00 (L5, invariant 5)", paceName(now), s.who)
			}
		}
		m.dawn = time.Time{}
	}
}

// lands is whether w held the pace no hold (invariant 1): a copy or starter that landed, a
// body refused over quota while full or answered busy, which takes the pace's floor as one
// that went (see boxRound.send), or a copy resent a day ahead at once and refused stale
// again, under a seq the relay held for its slot from before a ledger lost it, which went
// all the same, the next going a day nearer it (see boxRound.jump). Any other stale refusal
// lands nothing. So does a copy's write the relay cut off as it came (see failingGuest): it
// left, and leaving takes the floor (see boxRound.store).
func lands(w simPut) bool {
	switch {
	case w.cut:
		return true
	case w.kind == "body":
		return w.counts && !w.refused && (w.busy || w.mode == "full")
	case w.kind != mailbox.KindCopy && w.kind != mailbox.KindStarter || !w.counts || w.refused || w.busy:
		return false
	}
	return !w.stale || w.lost && w.again
}

// builtInPace is whether who's next copy after its device's last build ended at last, in
// real time, went from a round that began before end, on the relay's clock, by the device's
// reach (see reach): the device's pace ends inside the pace, and its body goes as it ends,
// so the copy may land in the next. The round's start bounds it, not the copy's first PUT:
// the slots ahead of it in the round can push its landing past the pace's end, never its
// turn, since a turn that comes in the next pace goes in the next round (boxRound.send's
// pace check, see judgePlan). The round's first PUT stands for its start: its builds and index take no
// time here but where a case sets building, which only makes this stricter. A correct
// product reaches it when bodies on a slow link push the copy's turn past the pace's end
// in a round that began on time in it
// (TestMailboxSimulatorADeviceIsDueAtTheFirstRoundAfterAStart reds without it). A product
// that holds the copy to a later round though its turn came in the plan's pace is
// judgePlan's red at that turn, not an excuse here (the battery's hold-with-room).
func (m *sim) builtInPace(who string, last, end time.Time) bool {
	i := slices.IndexFunc(m.puts, func(w simPut) bool {
		return w.kind == mailbox.KindCopy && w.who == who && w.real().After(last) && w.counts && !w.refused && !w.busy && !w.stale
	})
	if i < 0 || m.puts[i].round < 0 {
		return false
	}
	began := m.puts[slices.IndexFunc(m.puts, func(w simPut) bool { return w.round == m.puts[i].round })]
	return began.at.Before(end) && !began.real().After(m.reach(last))
}

// due is when a device whose last build ended at last is due to build again, both in real
// time. It builds once its last build is mailboxPace old on the boot clock (mailboxState.mayCopy,
// the redesign doc's "A device builds when its last build is a pace (15
// minutes) old"), an early last copy or not, since the early mark only closes the quiet
// minute's sooner build (mayCopy's p.early). Real time and the boot clock move alike: a sleep
// moves both by its length (sleep, testClock.add), and a clock set
// moves neither (stepBack moves back by what it sets, testClock.step),
// so it is a pace after last whatever the relay's clock did. A start empties paced, so the
// device is due at the first round after the first start after last (mayCopy's paced lookup).
func (m *sim) due(last time.Time) time.Time {
	due := last.Add(mailboxPace)
	if i := slices.IndexFunc(m.moves, func(v simMove) bool { return v.start && v.at.After(last) }); i >= 0 && m.moves[i].at.Before(due) {
		due = m.moves[i].at
	}
	return due
}

// reach is the latest a device's next round begins after its last build ended at last,
// both in real time: at its due (see due), or, with a round running then, as that round
// ends, as mailboxLoop runs rounds one after another, and the next
// comes within a tick.
func (m *sim) reach(last time.Time) time.Time {
	due := m.due(last)
	for _, w := range m.puts {
		if w.round >= 0 && !w.real().After(due) && m.ends[w.round].After(due) {
			due = m.ends[w.round]
		}
	}
	return due.Add(simTick)
}

// relayAt is the relay's clock at real time t: t plus the skew in force then, the one the
// last move by t left, or before the first move the one it moved from.
func (m *sim) relayAt(t time.Time) time.Time {
	skew := m.skew
	if len(m.moves) > 0 {
		skew = m.moves[0].skew - m.moves[0].drift
	}
	for _, v := range m.moves {
		if v.at.After(t) {
			break
		}
		skew = v.skew
	}
	return t.Add(skew)
}

// notePlan notes the round the tick runs as it begins (see simPlan).
func (m *sim) notePlan() {
	box := m.d.pilot.box
	rec := box.ledger.Read()
	seqs := map[string]int64{}
	for key, slot := range rec.Slots {
		seqs[key] = slot.Seq
	}
	box.mu.Lock()
	paceAt := box.writes.PaceAt
	waits := map[string]string{}
	for key, w := range box.waits {
		waits[key] = w.kind
	}
	box.mu.Unlock()
	// A revocation's wait ends at a plan whose slot owes another kind or none (mailboxPlan's sweep of box.waits).
	// This drops it at every tick by the simulator's owes, where the product drops it only in
	// a mailboxPlan past its early return, by what the connector has learned
	// (boxRound.owes). So within mailboxRetry, a slot read as owing nothing
	// and then the same kind again, while the plan returns early or before the connector
	// learns of it, loses its wait here and keeps it there. That gap is strict only, and not
	// built: answered and checkHeld use a wait only to withhold a red, and outlived, which
	// turns one into settle's red, needs waiting too, which ends mailboxRetry after the cut,
	// long before settle's hour.
	for slot, kind := range m.waits {
		i := slices.IndexFunc(m.phones, func(p *simPhone) bool { return slotName(p.device) == slot })
		if i < 0 || !m.owes(m.phones[i])(kind) {
			delete(m.waits, slot)
		}
	}
	m.relay.mu.Lock()
	m.plan = simPlan{seqs: seqs, paceAt: paceAt, paced: maps.Clone(box.paced), undone: box.undone, rebuilding: rec.Rebuilding != nil, waits: waits, limits: []int64{m.maxAge()}}
	m.relay.mu.Unlock()
}

// paceIn is the pace the connector reads at reading under the ledger's PaceAt at: paceOf
// of nowLocked, the rule mailboxPlan sets a round's pace by and send hands a copy on by.
func paceIn(reading time.Time, at mailbox.RelayTime) mailbox.RelayTime {
	b := mailboxState{writes: mailbox.Writes{PaceAt: at}}
	return paceOf(b.nowLocked(mailbox.StandIn(reading)))
}

// judgePlan judges the copies the round wrote ahead and sent neither out nor held, after
// a round that ran (sent an index). Each copy's turn reads the relay's clock, and one whose
// turn reads another pace than the plan's goes in the next round, left as the plan found
// it: neither held nor built for (boxRound.send's pace check), as does one whose turn no answer
// dated after an answer came since the start (send's !dated && known check). Nothing else leaves a
// copy so in a round that ran clean: every PUT taken, the relay working, the files saving,
// no start, the ledger not rebuilding, nothing undone and the day not spent. A copy written
// ahead (its slot's Seq moved, see writeAhead), a phone's or a starter's, with no PUT this
// round and its pace as it was (job.paced, see hold) was moved, then.
//
// A moved copy makes no request, and the copy after it reads the same reading, as the
// sim's clock moves only in a request, under a PaceAt budget moved at most to that
// reading's own pace, so it moves too: send's queue puts lanes first, so no box request
// follows a moved copy in its round. Each moved copy's turn is the one after the round's
// last box request, then (see simPlan), judged by the product's own rule: paceOf of
// nowLocked, on that reading, under the PaceAt held then, which is the one the round ends
// with, as no request comes between, against the plan's pace, paceOf of nowLocked on the
// plan's reading under the PaceAt the tick began with (mailboxPlan). A reading no answer
// dated is the computer's clock standing in, as the product's is (relayNowLocked), and one
// at a turn after an answer came moves its copy whatever its pace. A moved copy whose turn
// is in the plan's pace is a red, and one past it is noted in movedOut for the next round
// (see simNext).
func (m *sim) judgePlan(ran bool) {
	clear(m.movedOut)
	m.handOn = mailbox.RelayTime{}
	box, pl := m.d.pilot.box, m.plan
	rec := box.ledger.Read()
	puts := m.puts[m.watched:]
	spent := box.copies(m.d.pilot.relayTime(m.clock.now()), m.proof) == copiesWaiting
	if !ran || !pl.indexed || pl.rebuilding || rec.Rebuilding != nil || m.mode != "" || len(m.failing) > 0 || m.crash == 2 || box.undone != pl.undone || spent ||
		slices.ContainsFunc(puts, func(w simPut) bool { return !w.counts || w.refused || w.busy || w.stale || w.round < 0 }) {
		return
	}
	box.mu.Lock()
	paceAt := box.writes.PaceAt
	box.mu.Unlock()
	plan := paceIn(pl.reading.at, pl.paceAt)
	// The moved copies' turn: the first request's after the last box request, or the reading
	// now if the round's last request was one.
	after := 0
	for i, t := range pl.turns {
		if t.box {
			after = i + 1
		}
	}
	var turn simTurn
	if pl.last || after == len(pl.turns) {
		m.relay.mu.Lock()
		turn = m.turnLocked(false)
		m.relay.mu.Unlock()
	} else {
		turn = pl.turns[after]
	}
	past := !turn.dated && turn.answered || !paceIn(turn.at, paceAt).Equal(plan)
	for key, slot := range rec.Slots {
		if slot.Kind != mailbox.KindCopy && slot.Kind != mailbox.KindStarter || slot.Seq == pl.seqs[key] || slices.ContainsFunc(puts, func(w simPut) bool { return w.slot == key }) {
			continue
		}
		who, paced := key, key // a starter's pace is its slot's
		if slot.Kind == mailbox.KindCopy {
			i := slices.IndexFunc(m.phones, func(p *simPhone) bool { return slotName(p.device) == key })
			if i < 0 {
				continue
			}
			who = m.phones[i].dev.DeviceID
			paced = slot.App + " " + who
		}
		if box.paced[paced] != pl.paced[paced] {
			continue // held (see boxRound.hold)
		}
		if !past {
			m.fail("pace %s, slot %s: the round wrote its copy ahead and sent it neither out nor held, though its turn came in the plan's pace, and only a turn past it goes to the next round (boxRound.send's pace check)",
				paceName(mailbox.Wire(plan)), who)
			continue
		}
		m.movedOut[key], m.handOn = m.indexes(), paceIn(turn.at, paceAt)
	}
}

// indexAhead is whether the relay holds an index more than a day past the connector's seqs,
// which it refuses stale round after round, each a day nearer (see boxRound.jump): no copy
// goes until one reaches it.
func (m *sim) indexAhead() bool {
	box := m.d.pilot.box
	box.mu.Lock()
	reach := max(box.seq, m.clock.now().UnixMilli()) + (24 * time.Hour).Milliseconds()
	box.mu.Unlock()
	conn := m.d.pilot.connectorID()
	m.relay.mu.Lock()
	defer m.relay.mu.Unlock()
	return m.relay.indexed[conn] > reach
}

// isRedropped is whether name is a body an index dropped after a whole-folder restore,
// while a phone's copy named it, that the relay hasn't held since (see gate).
func (m *sim) isRedropped(name string) bool {
	m.relay.mu.Lock()
	defer m.relay.mu.Unlock()
	return m.redropped[name] && m.relay.box[name] == nil
}

// redroppedIn is the path of the first body in man that isRedropped, "" for none.
func (m *sim) redroppedIn(man mailbox.Manifest) string {
	for _, e := range man.Entries {
		if m.isRedropped(push.BoxBody + "/" + e.Chunk) {
			return e.Path
		}
	}
	return ""
}

// ledgerNames is whether the connector's ledger names the body object name.
func (m *sim) ledgerNames(name string) bool {
	for _, c := range m.d.pilot.box.ledger.Read().Bodies {
		if push.BoxBody+"/"+c.Name == name {
			return true
		}
	}
	return false
}

// converge checks convergence (invariant 8) after each minute of the loop: once saves work
// and the relay answers, within an hour every phone that reaches the app holds its
// person's current copy, with every body it names (a whole-folder restore's index may drop
// one, see gate), and every lost phone holds its record. It goes by the time the
// loop ran on the simulator's clock and by what the relay holds, never by what the
// connector schedules, so one that runs no round fails it too. A phone's hour starts over
// when what it is owed changes, as with a write or a move. A copy waits out what the
// relay's state or the app holds back: more copies than a pace's share of the day's writes
// covers, a day whose writes ran short (invariant 5 covers its 00:00), an index the relay
// holds days ahead, an app that refuses the person or keeps them none, the residuals
// watch's free leaves out (a gap only where it keeps an owner's phone's removal, see
// removedBack), and the time the link had no room for it (see saturated).
func (m *sim) converge(ran time.Duration) {
	if m.mode != "" || len(m.failing) > 0 || m.roomHeld() {
		clear(m.behind)
		return
	}
	regs := m.d.pilot.reg.All()
	// It names and opens slots by peek, so the run takes the path it would without it.
	owes, wrong, kinds := map[*simPhone]string{}, map[*simPhone]bool{}, map[*simPhone]string{}
	var copies []*simPhone
	for _, p := range m.phones {
		slot := slotName(p.device)
		man, ok := m.peek(p)
		kinds[p] = man.Kind
		wrong[p] = p.had && ok && man.Kind == mailbox.KindCopy && m.userID(man) != m.personOf(p)
		switch {
		case p.gone >= 0:
			if p.had && (!ok || man.Kind != mailbox.KindRemoved && !((m.revived[p.person] || p.cut) && man.Kind == mailbox.KindOff)) {
				owes[p] = map[bool]string{false: "its removed record", true: "its off or removed record"}[p.cut]
			}
		case p.had && m.keepsNone(p):
			if !m.isOff(p, man, ok, m.relay.object(slot)) {
				owes[p] = "off"
			}
		case m.named(p) && !m.isUnmapped(p) && !m.lacking(p) && !m.keepsNone(p) && !m.unjudged(p) && holdsKey(regs, p.key) && !m.removedBackAt(p, regs, func() string { return slot }):
			// A copy whose body a restore's index dropped is owed again from then, whatever the
			// app writes since: its build changed since the restored ledger's, or lost marks it.
			if path := m.redroppedIn(man); path != "" {
				copies = append(copies, p)
				owes[p] = fmt.Sprintf("its copy again, whose body for %s an index dropped after a whole-folder restore", path)
			} else if !m.currentIn(p, man, ok, m.relay.object(slot)) {
				copies = append(copies, p)
				owes[p] = fmt.Sprintf("%s's copy as the app answers now (%d writes, for %d seconds)", m.personOf(p), m.apps["coach"].writes.Load(), m.maxAge())
			}
		case wrong[p]:
			owes[p] = "off, or " + m.personOf(p) + "'s copy"
		}
	}
	// Copies a pace's share of the day's writes doesn't cover go a few a pace (invariant 2
	// bounds that wait), and once the day runs short they wait for the relay's next 00:00, as
	// in watch. All wait while the relay holds an index days ahead. A moved phone still owes
	// its off.
	now := m.relayNow()
	if !m.short.IsZero() || m.indexAhead() || share(now, m.left(now)) < len(copies)*max(m.most, 3+int(m.apps["coach"].scripts.Load())) {
		for _, p := range copies {
			if delete(owes, p); wrong[p] {
				owes[p] = "off, or " + m.personOf(p) + "'s copy"
			}
		}
	}
	behind := map[string]simBehind{}
	for _, p := range m.phones {
		owed, ok := owes[p]
		if !ok {
			continue
		}
		key := slotName(p.device)
		b := m.behind[key]
		if b.owes != owed {
			b = simBehind{owes: owed}
		}
		wait := ran
		if s := m.slots[key]; m.isLong(s) && slices.Contains(copies, p) {
			wait = m.longWait(s, now, ran)
		} else if s != nil && slices.Contains(copies, p) {
			wait -= m.covers(s, now.Add(-ran), now)
		}
		if b.since = max(b.since+wait, 0); b.since > time.Hour {
			m.fail("%s was owed %s for %v of the loop since saves worked and the relay answered, and its slot holds %q (convergence)", p.dev.DeviceID, owed, b.since, kinds[p])
		}
		behind[key] = b
	}
	m.behind = behind
}

// ordered checks that guests' copies land in a round in send's order, the longest waiting
// first (invariant 3 within a round). Both a round's turn and a copy's try are read in one
// event order, their places among the relay's requests, never by a clock: a round's turn
// is its index's, as each round's index goes before its copies, and a try is its write's
// (see put). A slot the relay held anything at as its copy came goes by the later of its
// Turn (the round its last copy or starter landed in), and its phone's last copy tried as
// the round began, and
// weighs only an earlier landing the connector learned since the ledger started over. One
// the relay held nothing at goes by that try alone, none the longest wait (the redesign
// doc's rule 6). It weighs only guests' phones the simulator follows.
func (m *sim) ordered(w simPut, now time.Time) {
	last, ok := m.lasts[w.slot]
	lost := last.lost
	if w.kind != mailbox.KindOff && w.kind != mailbox.KindRemoved {
		m.lasts[w.slot] = simLast{round: w.round, turn: w.turn, lost: w.mode == "lose" && !w.booked} // a revocation's landing leaves the slot's Turn
	}
	if w.kind != mailbox.KindCopy || !w.guest || w.who == w.slot || !ok || w.round < 0 || last.round < 0 {
		return
	}
	last.unknown = w.prior.unknown
	if last.turn = max(last.turn, w.prior.pos); !w.held {
		last.turn = w.prior.pos
	}
	if p := m.prevGuest; p != nil && p.round == w.round && p.prev.after(last) {
		m.fail("pace %s, slot %s: its copy landed after %s's in the round, though its own last landed rounds before that one's (invariant 3)", paceName(now), w.who, p.who)
	}
	// A landing the connector never learned leaves its slot's Turn older than last says, so
	// it may go ahead of the one after it: it is no one to compare the next with.
	if !lost && !m.unsettled[w.slot] {
		m.prevGuest = &simLast{round: w.round, prev: &last, who: w.who}
	}
}

// regGone is whether the simulator's faults cost the connector the registration with the
// key (see sim.regLost) and the connector holds none with it now, which rule 8's off checks
// and the index invariant excuse. A registration the connector drops on its own isn't in
// regLost, and one it holds is owed its off or its copy's bodies, so neither is excused.
func (m *sim) regGone(key string) bool {
	return m.regLost[key] && !holdsKey(m.d.pilot.reg.All(), key)
}

// holdsKey is whether regs hold a registration with the key.
func holdsKey(regs []push.Registration, key string) bool {
	return slices.ContainsFunc(regs, func(r push.Registration) bool { return r.Key == key })
}

// bodilessAt is whether slot still holds the copy manifest an index kept there without its
// bodies (see gate): any landing there since went under a higher seq, as the relay takes
// none at or under the one it holds. relay.mu is held.
func (m *sim) bodilessAt(slot string) bool {
	seq, ok := m.bodiless[slot]
	return ok && seq == m.relay.seqs[slot]
}

// removedBack is whether p is an owner's phone whose slot keeps its removal by the redesign
// doc's residuals: the slot holds a removal that went while the connector held no
// registration with its key, or held one with no call from the phone since its last start
// while its ledger read the slot removed (desire's owner rule sends it again then, as after
// a lifting off that landed unheard), and the phone has made no registration call
// (register, not remove) with its key since both that removal's round began and the
// connector's last start. A crash that lost the push.json save which forgot the
// registration leads there, and the phone's next call since the start lifts it. A lifting
// off that landed in a gap leaves the save holding the removal, which the owner rule keeps
// as sent: the walk reads past the unsaved revocation noteGap matched, until the slot's next
// landing. A removal sent while the connector held its registration and a call since the
// start earns nothing. It reads the phone's calls, never the computer's clock.
func (m *sim) removedBack(p *simPhone, regs []push.Registration) bool {
	return m.removedBackAt(p, regs, func() string { return slotOf(m.t, p.device) })
}

// removedBackAt is removedBack with p's slot named by slot, asked for each put as
// removedBack's slotOf always was, so a check can name it without a draw (see peek).
func (m *sim) removedBackAt(p *simPhone, regs []push.Registration, slot func() string) bool {
	if p.person != "" || !holdsKey(regs, p.key) {
		return false
	}
	// Each removal that lands drops the calls from before its round, a later one's too. A
	// stale answer is no landing, even at the removal's own seq, but one booked as it (see
	// book): it goes again past it.
	// An off or a copy that landed after the backup a whole-folder restore put back is one
	// the restored ledger never saw, so it reads the slot removed when the backup did: when
	// the removal the walk reaches next went before that backup.
	var begun uint64
	skipped := -1 // the start of the earliest window an off or a copy was skipped in
	for i, w := range slices.Backward(m.puts) {
		if w.slot != slot() || !w.counts || w.refused || w.busy || w.stale && !w.booked || m.gaps[w.slot] && i == m.gapPuts[w.slot] {
			continue
		}
		if from := m.restoredFrom(i); w.kind != mailbox.KindRemoved && from >= 0 {
			skipped = from
			continue
		}
		if w.kind != mailbox.KindRemoved || skipped >= 0 && i >= skipped {
			return false
		}
		if begun = max(begun, w.calls); w.unheld {
			return m.called[p.key] <= max(begun, m.startCall)
		}
	}
	return false
}

// restoredFrom is where the window opens that the i-th put landed in, between the backup a
// whole-folder restore put back and the start that read it (see simRestart.from), or -1.
func (m *sim) restoredFrom(i int) int {
	if j := slices.IndexFunc(m.restarts, func(r simRestart) bool { return r.from >= 0 && r.from <= i && i < r.puts }); j >= 0 {
		return m.restarts[j].from
	}
	return -1
}

// current is whether the phone's slot holds its person's copy as the app answers now, under
// the app's Keep Warm limit, or, once the copies store dropped the start page the phone
// opens the app at, what takes the copy back there (see lacks).
func (m *sim) current(p *simPhone) bool {
	sealed := m.relay.object(slotOf(m.t, p.device))
	man, ok := m.openAs(p, sealed)
	return m.currentIn(p, man, ok, sealed)
}

// currentIn is current for man, p's slot as it opened from sealed.
func (m *sim) currentIn(p *simPhone, man mailbox.Manifest, ok bool, sealed []byte) bool {
	if m.lacksOf(p) == "refused" {
		return m.isOff(p, man, ok, sealed)
	}
	// No copy as a person whose homePage the app refused keeps it, whatever page the phone starts at.
	m.pages.Lock()
	lost := m.lacks[m.personOf(p)] == "refused"
	m.pages.Unlock()
	if lost && slices.ContainsFunc(man.Entries, func(e mailbox.Entry) bool { return e.Path == homePage }) {
		return false
	}
	sum := sha256.Sum256([]byte(m.greeting("coach", p.name)))
	i := slices.IndexFunc(man.Entries, func(e mailbox.Entry) bool { return e.Path == p.start })
	return ok && man.Kind == mailbox.KindCopy && m.userID(man) == m.personOf(p) && i >= 0 && man.Entries[i].Body == hex.EncodeToString(sum[:]) && man.MaxAge == m.maxAge()
}

// paced checks that pacing holds (invariant 4): each relay pace's copy writes are at most
// its share and two single copies, the largest in it and the largest guest's, where the
// connector kept its ledger and the box had room. Every write counts, whatever its answer:
// the connector counts one refused busy or stale in its pace, whether the relay gave it
// back or not, and a copy's with no answer. Its code skips a write that counts false, a cut
// one too, which errs lenient for this upper bound (byAnswer charges a cut as store does).
// Invariant 4 dates a write by its request, so a body answered in the next pace counts in
// the pace before, one write of leniency in the answer pace, which its largest-copy slack
// covers. A copy in flight across a pace's end is charged, in each pace, the writes of it
// whose requests went there. A relay clock that steps back across a pace's
// start stays in the pace the connector had reached, so a write in the minutes it repeats counts there,
// and so does one the connector's reading of the clock already put in the next pace (see
// connectorPace). A new proof's probe goes alone, as the day's
// first copy does, so each probe copy in a pace after its first is charged none, and so is
// a new proof's on a day the connector had word of: it may follow a copy that went on a
// reading another computer already spent, the one overdraw the largest copy allows (the
// redesign doc's pace rules). A pace that copies while the connector overstates the day's
// writes left, after a lost answer or the simulator's own fault, takes its share of the
// connector's word as its first copy went, as budget does (the redesign doc's residual
// for a crash before a settle).
func (m *sim) paced() {
	stats, order := m.paceStats(byRequest)
	for _, at := range order {
		if s := stats[at]; !s.skip && s.writes > share(at, s.left)+s.most+s.guest {
			m.fail("pace %s: the pace spent %d writes on copies, past its share %d of %d left, its largest copy %d and its largest guest copy %d (invariant 4); its copies: %s",
				paceName(at), s.writes, share(at, s.left), s.left, s.most, s.guest, strings.Join(s.who, ", "))
		}
	}
}

// paceStat is a pace as invariant 4 counts it (see paceStats): the writes left as it began,
// the writes its copies spent, its largest copy and largest guest copy, and the slots
// whose copies' writes it counted by class, owners' (false) and guests' (true), which the
// progress rule reads as the class's floor taken (see excused).
type paceStat struct {
	left, writes, most, guest int
	who                       []string
	skip                      bool
	of                        map[int]int // each copy's writes in the pace
	probe                     int         // the pace's first probe copy, or -1
	took                      map[bool][]string
	puts                      []int // the puts it charged, by index in sim.puts
}

// paceDating is which pace paceStats charges a write to whose answer came in a pace after
// its request's, as a body's slow upload can. Invariant 4 dates each write by its request
// (byRequest), as it has gated. The progress rule's share term (L1's c, and L3's print)
// dates it by its answer (byAnswer), term for term with store, so it reads the budget the
// connector held from: an answer dated in a new pace begins that pace at the writes left
// before it and is charged there, while the class's floor stays with the request's pace,
// stamped as the write left (boxRound.store's went).
type paceDating bool

const (
	byRequest paceDating = false
	byAnswer  paceDating = true
)

// answered is the relay's time w's answer came at, after a body's upload.
func (w simPut) answered() time.Time { return w.at.Add(w.end.Sub(w.clock)) }

// paceStats is invariant 4's count over the puts so far, by the pace the connector was in
// (see paced), with the paces in the order they began, each write dated as dating says. A
// pace that is over counts as it will at the run's end, so the progress rule reads it as
// watch runs.
func (m *sim) paceStats(dating paceDating) (map[time.Time]*paceStat, []time.Time) {
	guests := map[int]bool{}
	for _, w := range m.puts {
		if w.slot != "" && w.guest {
			guests[w.copy] = true
		}
	}
	stats := map[time.Time]*paceStat{}
	var order []time.Time
	// A relay clock that steps back across a pace's start stays in the pace the connector had
	// reached, and the minutes it repeats count there (the redesign doc's "Pacing: when, never
	// what"). The connector reaches a pace only where it begins one: at a copy's or starter's
	// write that went with word of the day, at an answer to one that says the writes left,
	// and at the relay day's first answer that says them, which a start that forgot the day
	// asks again. Any other write reaches none, though its answer's Date dates the relay's
	// clock, as a down relay's refusal does. A step back further sets the clock right, and
	// its own pace begins (see nowLocked). Two of its beginnings reach none here, so across a
	// step back the writes it paces after them count in the pace before: one budget begins
	// for a copy that is then held or short and writes nothing, and one a revocation's, an
	// empty starter's or a reserved name's answer begins under a new proof when more is left
	// than the pace began with (see store). That pace can then fail, or, while it has room,
	// hide the next one's overspend.
	var reached, said time.Time // the pace the connector reached, and the relay day it last heard the writes left of
	paceAt := func(t time.Time) time.Time {
		if at := t.Truncate(mailboxPace); !at.Equal(reached.Add(-mailboxPace)) {
			return at
		}
		return reached
	}
	// A restart without the ledger falls in the pace the writes around it do, and that pace
	// begins again with it (the doc's accepted residual for a restart's first copy while the
	// ledger rebuilds).
	var restarted []time.Time
	next := 0
	restarts := func(puts int) {
		for ; next < len(m.restarts) && m.restarts[next].puts <= puts; next++ {
			restarted = append(restarted, paceAt(m.restarts[next].at))
			said = time.Time{}
		}
	}
	for i, w := range m.puts {
		restarts(i)
		// A pace budget began on a reading the relay's clock gave, for a copy it then held
		// or deferred, is one the connector reached too: a step back across its start
		// stays there (nowLocked). That's a pace begun since the put before, which that
		// put's own answer, dated before the pace, can't have begun: a beginning at an
		// answer is store's, and the rules below judge which answers may make one.
		if i > 0 && w.reached.Equal(w.at.Truncate(mailboxPace).Add(mailboxPace)) && w.reached.After(reached) &&
			!w.reached.Equal(m.puts[i-1].reached) && m.puts[i-1].at.Before(w.reached) {
			reached = w.reached
		}
		at := paceAt(w.at)
		if c := connectorPace(w.at, w.reading); c.After(at) {
			at = c
		}
		day := w.at.UTC().Truncate(24 * time.Hour)
		if !revoking(w.kind) && (w.said || !m.probeIDs[w.copy]) || w.said && !day.Equal(said) {
			reached = at
		}
		if w.said {
			said = day
		}
		stat := func(at time.Time) *paceStat {
			s := stats[at]
			if s == nil {
				s = &paceStat{left: w.left, of: map[int]int{}, probe: -1, took: map[bool][]string{}}
				stats[at], order = s, append(order, at)
			}
			return s
		}
		s := stat(at)
		s.skip = s.skip || w.mode == "full"
		// byAnswer takes a copy's write the relay cut on a dated reading as store does: its
		// no-answer branch charges it to the pace as a refusal (PaceRefused), and went stamped
		// its class's floor as it left. One whose failure came past the pace charges none, as
		// budget's new pace drops PaceRefused. No revocation's or starter's write is cut.
		cut := dating == byAnswer && w.cut && !w.reading.IsZero()
		if !w.counts && !cut || revoking(w.kind) {
			continue
		}
		// A class's floor goes to the first of its writes to leave in the pace, whatever its
		// answer (see boxRound.store): a manifest's or starter's by its slot, and a body's by
		// the slots that name it, an owner's first, as a body two copies share goes with the
		// first's class. took holds that first write's slots alone.
		guest, slots := w.guest, []string{w.slot}
		if w.kind == "body" {
			guest = !slices.ContainsFunc(w.namers, func(k string) bool { o := m.slots[k]; return o != nil && !o.guest })
			slots = slices.DeleteFunc(slices.Clone(w.namers), func(k string) bool { o := m.slots[k]; return o == nil || o.guest != guest })
		}
		if len(s.took[guest]) == 0 && (w.kind == "body" || w.slot != "") {
			s.took[guest] = slots
		}
		req := s
		if a := w.answered().Truncate(mailboxPace); dating == byAnswer && w.said && a.After(at) {
			s = stat(a)
		} else if cut && a.After(at) {
			continue
		}
		// A rebuild's probe goes whatever the pace spent: the redesign doc's residual "A restart's first copy while the ledger rebuilds".
		if m.newProof[w.copy] || m.rebuildProbe[w.copy] {
			continue
		}
		if m.probeIDs[w.copy] {
			if s.probe < 0 {
				s.probe = w.copy
			} else if s.probe != w.copy {
				continue
			}
		}
		if s.writes == 0 && w.word >= 0 && s == req { // the word read as the request went, of its pace
			s.left = w.word
		}
		s.writes++
		s.puts = append(s.puts, i)
		s.of[w.copy]++
		s.most = max(s.most, s.of[w.copy])
		if guests[w.copy] {
			s.guest = max(s.guest, s.of[w.copy])
		}
		if w.slot != "" || w.refused {
			s.who = append(s.who, fmt.Sprintf("%s (%d)", w.who, w.cost))
		}
	}
	restarts(len(m.puts))
	for _, at := range restarted {
		if s := stats[at]; s != nil {
			s.skip = true
		}
	}
	return stats, order
}

// bounded checks the stale-seq bound as each request comes, under the relay's lock with
// the request last in its log: the connector's seqs grow at most a day a round, by the one
// jump a round takes when the relay answers stale naming no seq in reach (boxRound.jump),
// or else to the seq a stale box answer named (boxRound.overtake), so none goes more than
// a day past its round's first seq, which goes before any stale answer, or past the
// highest seq named since. A minute's slack takes in the round's own seqs after those, a
// millisecond apart. It is the accepted bound on a revocation sent under seqs lost ahead
// past the cap, which lands a round later for each day they ran ahead (the redesign doc's
// step 4). A box PUT whose seq the relay holds one at or past is answered stale naming
// it, so that one is noted here as it comes.
//
// A round's seqs start from the higher of its first seq and the seqs the connector held as
// it began (the redesign doc's Tests section). A revocation or an empty starter goes under
// the seq saved for it while its slot owes the same record (the redesign doc's step 4), and
// the connector's seqs are saved at or past it, so it sits under that start: it may go first
// under a seq saved before an earlier round overtook the seqs past it (seed 7001271), or
// again under one an earlier round overtook, behind a lower one (seed 2000104).
func (m *sim) bounded() {
	c := m.relay.requests[len(m.relay.requests)-1]
	seq, err := strconv.ParseInt(c.Seq, 10, 64)
	if err != nil {
		return
	}
	if m.fresh {
		m.base, m.fresh, m.namedSeq = max(seq, m.roundSeq), false, 0
	}
	if seq > max(m.base+(24*time.Hour+time.Minute).Milliseconds(), m.namedSeq+time.Minute.Milliseconds()) {
		m.fail("%s went under a seq %v past its round's first (stale-seq bound)", c.Path, time.Duration(seq-m.base)*time.Millisecond)
	}
	if name, ok := strings.CutPrefix(c.Path, "/v1/box/"); ok && name != "index" && seq <= m.relay.seqs[name] {
		m.namedSeq = max(m.namedSeq, m.relay.seqs[name])
	}
}

// gate is the relay's refuseFor in mode: a cut breaks every request, and an index the relay
// would apply must keep every body a manifest it keeps names and, while the ledger
// rebuilds, every live slot that landed since (the index invariant), and every revocation
// record its phone is still owed (the record invariant). It runs under the relay's lock,
// with the request last in its log.
func (m *sim) gate(mode string) func(string) *push.Error {
	return func(path string) *push.Error {
		// A box PUT's reading put notes, before its upload's time (see simPlan).
		if index := path == "/v1/box/index"; index || !strings.HasPrefix(path, "/v1/box/") {
			switch turn := m.turnLocked(index); {
			case index && !m.plan.indexed:
				m.plan.indexed, m.plan.reading = true, turn
			case m.plan.indexed:
				m.plan.turns = append(m.plan.turns, turn)
			}
			m.plan.last = index
		}
		m.bounded()
		if mode == "cut" {
			return errCut
		}
		if path == m.cutPath { // the failing slot's (see put)
			m.cutPath = ""
			return errCut
		}
		if path == "/v1/wake" && m.nowake && m.relay.kept[m.relayNow().UTC().Truncate(24*time.Hour)] > 0 && !m.roomHeld() {
			m.wakeNo = m.realNow()
			return &push.Error{Status: http.StatusServiceUnavailable, Code: "unavailable"}
		}
		if path == "/v1/box/index" {
			m.clock.add(m.building) // ahead of the answer's Date
		}
		f := m.relay
		c := f.requests[len(f.requests)-1]
		names, _ := c.Body["names"].([]any)
		seq, err := strconv.ParseInt(c.Seq, 10, 64)
		if path != "/v1/box/index" || mode == "spent" || len(names) > maxBoxObjects || err == nil && seq <= f.indexed[c.Connector] {
			return nil
		}
		listed := map[string]bool{}
		for _, n := range names {
			listed[n.(string)] = true
		}
		maps.DeleteFunc(m.bodiless, func(slot string, _ int64) bool { return !listed[slot] }) // the index deletes that manifest
		privs, phoneAt, keys := map[string][]byte{}, map[string]*simPhone{}, map[string]string{}
		for _, p := range slices.Concat(m.phones, m.replaced) {
			privs[slotOf(m.t, p.device)], phoneAt[slotOf(m.t, p.device)], keys[slotOf(m.t, p.device)] = p.priv, p, p.key
		}
		for slot, dv := range m.denied {
			privs[slot], phoneAt[slot], keys[slot] = dv.priv, dv, dv.key // leftInDoubt excuses a denied guest's slot too
		}
		for slot, priv := range privs {
			var man mailbox.Manifest
			plain, err := seal.OpenManifest(priv, f.box[slot])
			if f.box[slot] == nil || !listed[slot] || err != nil || json.Unmarshal(plain, &man) != nil || man.Kind != mailbox.KindCopy || m.leftInDoubt(phoneAt[slot], f.box[slot]) {
				continue
			}
			// A copy whose phone the connector holds no registration of went unnamed: the index keeps
			// its manifest and drops its bodies, and the phone keeps the copy it took, until a
			// registration again sends the copy with its bodies (the redesign doc's rule 6). The phone
			// is excused only while the simulator's own record says a fault cost the connector its
			// registration and the registry, its witness, holds none either (see regGone), so a
			// registration the connector drops on its own fails here. Both are read at the index, which
			// goes in the same mailboxRound as the plan that unnamed the slot, with no step of the
			// simulator between them. The manifest stays excused, as in scan, until the slot's next
			// landing or an index that deletes it (see bodilessAt): an index after the phone registers
			// again drops the bodies that manifest names, which no slot of the ledger names (seed
			// 8900535). The excuse hides no copy that never goes again: the unnamed slot's ledger
			// entry holds no kind, so the first index after the registration deletes the manifest
			// unless the copy lands, and invariants 1 and 2 and convergence then see the slot stale.
			switch {
			case m.bodilessAt(slot):
				continue
			case m.regGone(keys[slot]):
				m.bodiless[slot] = f.seqs[slot]
				continue
			}
			for _, e := range man.Entries {
				name := push.BoxBody + "/" + e.Chunk
				if f.box[name] == nil || listed[name] {
					continue
				}
				// A body the whole-folder restore's ledger never knew may go while a phone's copy
				// names it: that copy goes again with it, within convergence's hour for a phone the
				// simulator follows (see converge). A replaced phone's old slot nobody reads.
				if m.unbacked[name] && !m.ledgerNames(name) {
					m.redropped[name] = true
					continue
				}
				m.fail("an index drops body %s, which the copy kept in slot %s names for %s (index invariant)", e.Chunk, slot, e.Path)
				return nil
			}
		}
		// The record invariant: an index never drops a revocation record its phone is still
		// owed, by the simulator's own model. Once a copy landed in its slot since the ledger
		// started over, a phone that lost the app is owed removed, and one the app keeps no
		// copy for, or moved to another person since its last copy, is owed off. Only a record
		// under the name the phone holds the app at counts: it takes no other (see take).
		rb := m.d.pilot.box.ledger.Read().Rebuilding
		rebuilding := rb != nil
		for _, p := range slices.Concat(m.phones, m.replaced) {
			slot := slotOf(m.t, p.device)
			var man mailbox.Manifest
			plain, err := seal.OpenManifest(p.priv, f.box[slot])
			if f.box[slot] == nil || listed[slot] || err != nil || json.Unmarshal(plain, &man) != nil || man.Kind != mailbox.KindOff && man.Kind != mailbox.KindRemoved || man.Host != p.host {
				continue
			}
			switch {
			case p.replaced:
				// Its phone took a new key and wiped its copies (rule 1), so nobody reads this slot.
			case !m.owedRecord(p):
			case rebuilding && (m.unsettled[slot] || m.unlearned[slot]):
				// Its last landing went unlearned, in the round whose settle was lost or with its
				// answer lost: a revocation in doubt while the ledger rebuilds is left out of the
				// clearing index until its retry (the spec's rebuild residual), which lands within
				// mailboxRetry of the relay working (see watch).
				if _, ok := m.dropped[slot]; !ok {
					m.dropped[slot] = 0
				}
			default:
				m.fail("an index drops %s's %s record, which its phone is still owed (record invariant)", p.dev.DeviceID, man.Kind)
				return nil
			}
		}
		if rebuilding {
			regs := m.d.pilot.reg.All()
			for _, p := range m.phones {
				slot := slotOf(m.t, p.device)
				// A copy that landed in a round whose settle was lost isn't known to have landed,
				// and goes again after the index that ends the rebuild drops it. A slot is live
				// while a registration that reaches the app has its key, and one that isn't has
				// its copy go unnamed (the redesign doc's "What the relay should hold", 6). One
				// whose answer was lost isn't known either: it holds the rebuild open while its
				// slot takes copies, but a slot at a name the node left takes none, and at the
				// day's deadline the rebuild ends whatever is in doubt, so either goes whole and
				// takes its next copy as it would after the redesign doc's lost-ledger residual.
				live := holdsKey(regs, p.key)
				doubted := m.unlearned[slot] && (!m.named(p) || !rb.Until.IsZero() && !m.clock.now().Before(rb.Until))
				if s := m.slots[slot]; p.gone < 0 && live && s != nil && !s.landed.IsZero() && !m.unsettled[slot] && !doubted && f.box[slot] != nil && !listed[slot] {
					m.fail("an index drops slot %s, whose copy landed since the ledger started over (index invariant)", slot)
					return nil
				}
			}
		}
		return nil
	}
}

// A revocation whose answer is lost while the ledger rebuilds, with no settle lost. The
// guest's copy, which the app refuses, holds the rebuild open. The owner's second phone
// takes its first copy on bodies that landed since the ledger started over, with its answer
// lost, and then leaves the tailnet, and its removed record lands unanswered too. Once the
// guest is removed, ahead of that record's retry, the index that ends the rebuild leaves
// the second phone's slot out and drops its removed record, which the retry lands within
// mailboxRetry (the redesign doc's rebuild residual). The record invariant exempts that
// drop by unlearned alone.
func TestMailboxSimulatorRevocationAnswerLostWhileRebuilding(t *testing.T) {
	m := newSim(t, 1)
	m.skew = 0
	m.relay.mu.Lock()
	m.relay.writes = 100_000
	m.relay.mu.Unlock()
	owner := func() *simPhone {
		m.made++
		return m.register(Identity{Login: ownerID.Login, Name: "Alex", DeviceID: fmt.Sprintf("nOwner%d", m.made)}, "Alex", "")
	}
	w1 := owner()
	g := m.guest()
	m.write("coach")
	m.live(30 * time.Minute)
	a := m.apps["coach"]
	refuse := func(name string) {
		m.note("the app refuses %q's start page", name)
		a.mu.Lock()
		a.refuses = name
		a.mu.Unlock()
		m.refused = name
	}
	refuse(g.name)
	m.restart(true, true)
	m.live(5 * time.Minute)
	if rb := m.d.pilot.box.ledger.Read().Rebuilding; rb == nil || !rb.Slots[slotOf(t, w1.device)] || rb.Slots[slotOf(t, g.device)] {
		t.Fatalf("setup: the rebuild %+v: %v", rb, m.did)
	}
	m.setRelay("lose")
	w2 := owner()
	slot := slotOf(t, w2.device)
	m.live(3 * time.Minute)
	if !w2.had {
		t.Fatalf("setup: no copy landed in the second phone's slot: %v", m.did)
	}
	m.note("lose %s", w2.dev.DeviceID)
	w2.gone, w2.want = m.requests(), mailbox.KindRemoved
	m.lost[w2.dev.DeviceID] = true
	m.sync()
	m.live(time.Minute)
	if man, ok := m.open(w2); !ok || man.Kind != mailbox.KindRemoved || !m.unlearned[slot] || m.unsettled[slot] {
		t.Fatalf("setup: the second phone's slot holds %q, unlearned %v, unsettled %v: %v", man.Kind, m.unlearned[slot], m.unsettled[slot], m.did)
	}
	m.setRelay("")
	dropped := false
	m.relay.mu.Lock()
	gate := m.relay.refuseFor
	m.relay.refuseFor = func(path string) *push.Error {
		e := gate(path)
		_, ok := m.dropped[slot]
		dropped = dropped || ok
		return e
	}
	m.relay.mu.Unlock()
	// The guest is removed before that record's retry, so the next round has no slot left
	// to wait for: its index ends the rebuild ahead of the retry.
	m.remove()
	m.live(mailboxPace)
	if !dropped {
		t.Fatalf("setup: no index dropped the second phone's removed record while the ledger rebuilt: %v", m.did)
	}
	if man, ok := m.open(w2); !ok || man.Kind != mailbox.KindRemoved {
		t.Errorf("the second phone's slot holds %q after the retry, want removed", man.Kind)
	}
	m.settle()
}

// An owner phone's copy lands with its answer lost while the ledger rebuilds. While the node
// keeps its name, the slot still takes copies, so it holds the rebuild open until its retry
// lands, and the index that ends the rebuild names it. Once the node is renamed it takes
// none, and that index drops it whole (seed 1010325), which the index invariant forgives
// only then.
func TestMailboxSimulatorCopyAnswerLostWhileRebuilding(t *testing.T) {
	for _, renamed := range []bool{false, true} {
		t.Run(fmt.Sprintf("renamed=%v", renamed), func(t *testing.T) {
			m := newSim(t, 2)
			m.skew = 0
			m.relay.mu.Lock()
			m.relay.writes = 100_000
			m.relay.mu.Unlock()
			landed := func(p *simPhone) {
				for range 60 {
					if s := m.slots[slotOf(t, p.device)]; s != nil && !s.landed.IsZero() {
						return
					}
					m.live(time.Minute)
				}
			}
			a := m.owner()
			m.write("coach")
			m.live(30 * time.Minute)
			m.restart(true, true)
			m.write("coach")
			landed(a)
			m.setRelay("lose")
			w := m.owner()
			slot := slotOf(t, w.device)
			landed(w)
			if m.d.pilot.box.ledger.Read().Rebuilding == nil || !m.unlearned[slot] {
				t.Fatalf("setup: no copy landed unlearned in the second phone's slot while the ledger rebuilt: %v", m.did)
			}
			m.setRelay("")
			if renamed {
				m.rename()
			}
			m.live(mailboxPace)
			m.relay.mu.Lock()
			_, held := m.relay.box[slot]
			m.relay.mu.Unlock()
			switch {
			case !renamed && !held:
				t.Errorf("the index that ended the rebuild dropped the second phone's slot, whose node kept its name: %v", m.did)
			case renamed && held:
				t.Fatalf("setup: the index that ended the rebuild kept the renamed slot: %v", m.did)
			}
			m.settle()
		})
	}
}

// A guest's copy lands, the computer's clock goes back 10 minutes, and Keep Warm goes off.
// An off made on the computer's clock now is older than the copy the phone holds, and both
// phones order a revocation by seq alone, so the phone that reads its slot wipes the copy.
func TestMailboxSimulatorOffAfterClockSetBack(t *testing.T) {
	m := newSim(t, 1)
	m.skew = 0
	m.relay.mu.Lock()
	m.relay.writes = 100_000
	m.relay.mu.Unlock()
	g := m.guest()
	m.write("coach")
	m.live(2 * time.Minute)
	m.read(g)
	if h := m.heldOf(g); h.person != m.personOf(g) {
		t.Fatalf("setup: the guest's phone holds %q's copy, want %q's: %v", h.person, m.personOf(g), m.did)
	}
	m.note("clock set back")
	m.stepBack(10 * time.Minute)
	m.setKeepWarm(keepWarmOff)
	m.live(mailboxRetry)
	if kind, off := m.holdsOff(g); !off {
		t.Fatalf("setup: the guest's slot holds %q, want off: %v", kind, m.did)
	}
	m.read(g)
	if h := m.heldOf(g); h.person != "" {
		t.Errorf("the guest's phone refused its slot's off and holds %q's copy (made %v), with Keep Warm off", h.person, h.made)
	}
}

// A guest's copy lands while the relay's clock trails real time by 28 minutes, the
// computer's clock goes back 5, and the phone moves on while it's away: to someone new
// after another phone joined its person (seed 992624), or to one guest's person and then
// another's within the pace. Each off made since is older than the copy the phone holds,
// and the phone that reads its slot wipes it all the same, since both phones order a
// revocation by seq alone (P1).
func TestMailboxSimulatorMoveAfterClockSetBack(t *testing.T) {
	for _, chain := range []bool{false, true} {
		t.Run(map[bool]string{false: "joined, then to someone new", true: "to one guest, then another"}[chain], func(t *testing.T) {
			m := newSim(t, 1)
			m.skew = -28 * time.Minute
			m.relay.mu.Lock()
			m.relay.writes = 100_000
			m.relay.mu.Unlock()
			g, other := m.guest(), m.guest()
			var third *simPhone
			if chain {
				third = m.guest()
			}
			m.write("coach")
			m.live(2 * time.Minute)
			m.read(g)
			was := m.heldOf(g).person
			if was != m.personOf(g) {
				t.Fatalf("setup: the guest's phone holds %q's copy, want %q's: %v", was, m.personOf(g), m.did)
			}
			m.note("clock set back")
			m.stepBack(5 * time.Minute)
			move := func(ref guestRef) {
				t.Helper()
				from := m.personOf(g)
				res, err := m.d.moveDevice(g.dev.DeviceID, ref)
				if err != nil {
					t.Fatal(err)
				}
				g.person, g.name = res.Person, res.To
				m.moved[from], m.moved[m.personOf(g)] = true, true
				m.live(time.Minute)
			}
			if chain {
				move(guestRef{Person: other.person})
				move(guestRef{Person: third.person})
			} else {
				if _, err := m.d.moveDevice(other.dev.DeviceID, guestRef{Person: g.person}); err != nil {
					t.Fatal(err)
				}
				m.moved[m.personOf(other)], m.moved[m.personOf(g)] = true, true
				other.person = g.person
				move(guestRef{To: "M362"})
			}
			m.read(g)
			if h := m.heldOf(g); h.person != "" && h.person != m.personOf(g) {
				t.Errorf("the phone moved to %s holds %s's copy, having refused its slot's off (P1): %v", m.personOf(g), h.person, m.did)
			}
		})
	}
}

// A ledger lost while an app's node is down: the connector's rebuild finishes without
// that node's slots, so an index may drop them or the bodies their copies name, but none
// that a slot of a node that's up names (the index invariant). Once the node is back, its
// slot's next copy puts what's missing again, and after it lands no copy the relay keeps
// names a body it doesn't hold. With the ledger kept, the down node's slot keeps its copy.
func TestMailboxSimulatorNodeDownAtALostLedger(t *testing.T) {
	for _, lost := range []bool{true, false} {
		t.Run(fmt.Sprintf("ledger lost %v", lost), func(t *testing.T) {
			s := newScene(t, keepWarmEveryone)
			s.addApp("zeta")
			s.keepWarm("zeta", keepWarmEveryone)
			coach, zeta := s.phone("coach", ownerID, "Alex", "a1", true), s.phone("zeta", ownerID, "Alex", "b2", true)
			s.converged()
			keepsBodiesOf(s, coach)
			host := nodeDown(s.d.nodes["zeta"])
			if lost {
				if err := os.Remove(filepath.Join(s.d.stateDir, "mailbox.json")); err != nil {
					t.Fatal(err)
				}
			}
			box, err := openMailbox(s.d.stateDir)
			if err != nil {
				t.Fatal(err)
			}
			s.d.pilot.box = box
			s.clock.add(time.Second) // a restart takes at least that
			s.write("coach")
			s.live(3 * mailboxPace)
			if !s.current(coach) {
				t.Fatalf("coach's copy after the restart: %q", s.start(coach))
			}
			// The residual bound: a down node's slot is kept whole or dropped whole, never left
			// naming bodies the relay dropped.
			t.Logf("while zeta's node is down, the relay holds its slot: %v", s.relay.object(slotOf(t, zeta.device)) != nil)
			if gone := missingBodies(s, zeta); len(gone) > 0 {
				t.Errorf("while zeta's node is down, its slot names bodies the relay doesn't hold: %v", gone)
			}
			nodeUp(s.d.nodes["zeta"], host)
			puts := s.putsTo(slotOf(t, zeta.device))
			s.live(3 * mailboxPace)
			if lost && s.putsTo(slotOf(t, zeta.device)) == puts {
				t.Fatal("zeta's slot took no copy once its node was back")
			}
			for _, p := range []*phone{coach, zeta} {
				if gone := missingBodies(s, p); len(gone) > 0 {
					t.Errorf("%s's copy names bodies the relay doesn't hold: %v", p.app, gone)
				}
			}
			s.converged()
		})
	}
}

// missingBodies is the bodies p's copy on the relay names that the relay doesn't hold.
func missingBodies(s *scene, p *phone) (out []string) {
	s.relay.mu.Lock()
	defer s.relay.mu.Unlock()
	var man mailbox.Manifest
	plain, err := seal.OpenManifest(p.priv, s.relay.box[slotOf(s.t, p.device)])
	if err != nil || json.Unmarshal(plain, &man) != nil || man.Kind != mailbox.KindCopy {
		return nil
	}
	for _, e := range man.Entries {
		if s.relay.box[push.BoxBody+"/"+e.Chunk] == nil {
			out = append(out, e.Chunk)
		}
	}
	return out
}

// keepsBodiesOf has the relay check each index it would apply: one that keeps a phone's
// slot keeps every body its copy names (the index invariant).
func keepsBodiesOf(s *scene, phones ...*phone) {
	s.refuseFor(func(path string) *push.Error {
		if path != "/v1/box/index" {
			return nil
		}
		c := s.relay.requests[len(s.relay.requests)-1]
		seq, err := strconv.ParseInt(c.Seq, 10, 64)
		if err == nil && seq <= s.relay.indexed[c.Connector] {
			return nil
		}
		listed := map[string]bool{}
		for _, n := range c.Body["names"].([]any) {
			listed[n.(string)] = true
		}
		for _, p := range phones {
			var man mailbox.Manifest
			slot := slotOf(s.t, p.device)
			if plain, err := seal.OpenManifest(p.priv, s.relay.box[slot]); err == nil && listed[slot] && json.Unmarshal(plain, &man) == nil && man.Kind == mailbox.KindCopy {
				for _, e := range man.Entries {
					if name := push.BoxBody + "/" + e.Chunk; s.relay.box[name] != nil && !listed[name] {
						s.t.Errorf("an index drops body %s, which %s's copy for %s names (index invariant)", e.Chunk, p.app, p.name)
					}
				}
			}
		}
		return nil
	})
}

// A slot that can't land for a day after a lost ledger, its copy refused busy throughout
// while its node is up: the connector sends no index until the rebuild's deadline, 24
// hours after the ledger started over. That index drops the slot whole, its manifest and
// the bodies only it named together, and keeps every body coach's copy, landed since,
// names. Once the slot can land, it takes a fresh copy.
func TestMailboxSimulatorRebuildDeadline(t *testing.T) {
	s := newScene(t, keepWarmEveryone)
	s.addApp("zeta")
	s.keepWarm("zeta", keepWarmEveryone)
	coach, zeta := s.phone("coach", ownerID, "Alex", "a1", true), s.phone("zeta", ownerID, "Alex", "b2", true)
	s.converged()
	slot, old := slotOf(t, zeta.device), s.manifest(zeta)
	keepsBodiesOf(s, coach)
	s.refusePut(func(name string, _ []byte) *push.Error {
		if name == slot {
			return &push.Error{Status: http.StatusServiceUnavailable, Code: push.CodeBusy}
		}
		return nil
	})
	if err := os.Remove(filepath.Join(s.d.stateDir, "mailbox.json")); err != nil {
		t.Fatal(err)
	}
	box, err := openMailbox(s.d.stateDir)
	if err != nil {
		t.Fatal(err)
	}
	s.d.pilot.box = box
	s.clock.add(time.Second) // a restart takes at least that
	indexes := func() int { return len(s.relay.calls("/v1/box/index")) }
	from := indexes()
	s.write("coach")
	s.write("zeta")
	s.live(24*time.Hour - 2*mailboxPace)
	if !s.current(coach) {
		t.Fatalf("coach's copy after the restart: %q", s.start(coach))
	}
	if n := indexes() - from; n > 0 {
		t.Fatalf("%d indexes went while zeta's slot hadn't landed, before the rebuild's deadline", n)
	}
	s.live(3 * mailboxPace)
	if indexes() == from {
		t.Fatal("no index went at the rebuild's deadline")
	}
	if s.relay.object(slot) != nil {
		t.Error("the deadline's index kept zeta's slot, which landed nothing since the ledger started over")
	}
	kept := map[string]bool{}
	for _, e := range s.manifest(coach).Entries {
		kept[e.Chunk] = true
	}
	for _, e := range old.Entries {
		if s.relay.object(push.BoxBody+"/"+e.Chunk) != nil && !kept[e.Chunk] {
			t.Errorf("the deadline's index kept body %s, which only zeta's dropped copy named", e.Chunk)
		}
	}
	s.refusePut(nil)
	puts := s.putsTo(slot)
	s.live(3 * mailboxPace)
	if s.putsTo(slot) == puts || !s.current(zeta) {
		t.Fatal("zeta's slot took no fresh copy once it could land")
	}
	for _, p := range []*phone{coach, zeta} {
		if gone := missingBodies(s, p); len(gone) > 0 {
			t.Errorf("%s's copy names bodies the relay doesn't hold: %v", p.app, gone)
		}
	}
	s.converged()
}

// Ten busy computers on one purchase, each with an owner's phone and a guest's, the owner
// writing every three minutes for a whole relay day of 5,000 writes: each computer keeps
// back the room the others' floors take, so the writes last to 00:00 and every phone keeps
// taking copies all day. Each pacing as if alone spends the day's writes nearly two hours
// early.
func TestMailboxSimulatorComputers(t *testing.T) {
	if os.Getenv("OVENLIGHT_MAILBOX_SIM") == "" {
		t.Skip("a relay day of ten computers takes minutes, so it runs with the simulator's soaks")
	}
	relay, clock := newFakeRelay(t), &testClock{t: wireT0, boot: time.Hour}
	relay.now, relay.writes = clock.now, 5_000
	var scenes []*scene
	var phones []*phone
	for i := range 10 {
		s := newScene(t, keepWarmEveryone)
		s.relay, s.clock = relay, clock
		s.d.pilot.relay.Base, s.d.pilot.now, s.d.pilot.wake.boot = relay.URL, clock.now, clock.sinceBoot
		s.d.node("coach").copies.Now = clock.now
		s.guest("coach", "Sam", samDev)
		phones = append(phones, s.phone("coach", ownerID, "Alex", fmt.Sprintf("%02x", i), false), s.phone("coach", samDev, "Sam", fmt.Sprintf("%02x", 0x80+i), false))
		scenes = append(scenes, s)
	}
	clock.add(clock.now().UTC().Truncate(24 * time.Hour).Add(24 * time.Hour).Sub(clock.now()))
	day := clock.now().UTC()
	held := make([][]byte, len(phones)) // what each phone's slot held at the last pace's end
	for i, p := range phones {
		held[i] = relay.object(slotOf(t, p.device))
	}
	paces := make([]int, len(phones)) // the paces in which each phone's slot took a copy
	var out time.Time                 // when the day's writes ran out
	for minute := range 24 * 60 {
		clock.add(time.Minute)
		for i, s := range scenes {
			if (minute+i)%3 == 0 {
				s.write("coach")
			}
			select {
			case <-s.d.pilot.box.poke:
			default:
			}
			s.d.mailboxRound()
		}
		if (minute+1)%int(mailboxPace/time.Minute) == 0 {
			for i, p := range phones {
				if got := relay.object(slotOf(t, p.device)); !bytes.Equal(got, held[i]) {
					held[i] = got
					paces[i]++
				}
			}
		}
		relay.mu.Lock()
		spent := relay.wrote[day]
		relay.mu.Unlock()
		if spent >= relay.writes && out.IsZero() {
			out = clock.now()
		}
	}
	owners, guests := paces[0], paces[1]
	for i := 0; i < len(paces); i += 2 {
		owners, guests = min(owners, paces[i]), min(guests, paces[i+1])
	}
	relay.mu.Lock()
	spent := relay.wrote[day]
	relay.mu.Unlock()
	t.Logf("of the day's %d paces, the fewest an owner's phone took a copy in %d, a guest's %d; %d writes spent", 24*time.Hour/mailboxPace, owners, guests, spent)
	if all := int(24 * time.Hour / mailboxPace); owners != all || guests != all {
		t.Errorf("a phone missed a pace: the fewest an owner's took a copy in %d of %d, a guest's %d", owners, all, guests)
	}
	if !out.IsZero() && out.Before(day.Add(24*time.Hour-mailboxPace)) {
		t.Errorf("the day's writes ran out at %s, %v before 00:00", out.UTC().Format("15:04"), day.Add(24*time.Hour).Sub(out))
	}
}

// A removal's round, between watches, is answered just after a pace begins, and then the
// relay's clock steps back 3 minutes, which the next round's index answer tells the
// connector before any copy's turn. A revocation's answer begins no pace (see
// fakeRelay.dated), so the pace the clock comes forward into is judged for holds
// (invariant 1), and a copy a write makes stale in the minutes repeated goes at once.
func TestMailboxSimulatorRelayStepBackAfterARevocationAnswer(t *testing.T) {
	m := newSim(t, 1)
	m.skew = 0
	m.relay.mu.Lock()
	m.relay.writes = 100_000
	m.relay.mu.Unlock()
	g, h := m.guest(), m.guest()
	m.write("coach")
	m.live(5 * time.Minute)
	now := m.relayNow()
	next := now.Truncate(mailboxPace).Add(2 * mailboxPace) // the guest's last copy a pace old by then
	m.live(next.Add(-time.Minute).Sub(now))
	m.drop(h)
	m.clock.add(next.Add(5 * time.Second).Sub(m.relayNow()))
	if !m.d.mailboxRound() {
		t.Fatalf("setup: no round for the removal: %v", m.did)
	}
	m.scan()
	m.note("the relay's clock steps back 3 minutes")
	m.drift(-3 * time.Minute)
	m.write("coach")
	m.live(2 * mailboxPace)
	if !m.current(g) {
		t.Errorf("%s's slot doesn't hold the written copy two paces on: %v", g.dev.DeviceID, m.did)
	}
}

// The relay's clock steps back 25 minutes from the second day's 00:10, so the round's index
// dates the day before against a word for the day after, and a new owner's phone takes a
// copy: the connector asks for the day before again, and for the day after once its clock
// is back there. The probe invariant owes each its probe (the redesign doc's allowance for
// a step back across 00:00), where the day before isn't the run's first.
func TestMailboxSimulatorStepBackAsksForTheDayBeforeAgain(t *testing.T) {
	m, _, _, mid := secondDayIn(t)
	m.stepBackAcross(mid, 15*time.Minute)
	m.newOwnerPhone()
	m.live(3 * time.Minute)
	if before := mid.Add(-24 * time.Hour); m.backAcross[before] != 1 {
		t.Errorf("the day before took %d probes for the step back, not 1", m.backAcross[before])
	}
	now := m.relayNow()
	m.live(mid.Add(20 * time.Minute).Sub(now))
	m.write("coach")
	m.live(20 * time.Minute)
}

// The day before is spent at 23:40. After 00:00 the relay's clock steps back 25 minutes,
// and a new owner's phone's body is refused for the day's cap: the 429's spend sets the
// connector's word to the day before, as an answer would, so the day after is asked for
// again once the relay's clock is back there.
func TestMailboxSimulatorStepBackReplacesTheWordBySpend(t *testing.T) {
	m := newSim(t, 1)
	m.skew = 0
	m.relay.mu.Lock()
	m.relay.writes = 100_000
	m.relay.mu.Unlock()
	m.guest()
	m.guest()
	m.write("coach")
	m.live(5 * time.Minute)
	now := m.relayNow()
	mid := now.UTC().Truncate(24 * time.Hour).Add(24 * time.Hour)
	m.live(mid.Add(-20 * time.Minute).Sub(now))
	m.relay.mu.Lock()
	m.relay.writes = m.relay.wrote[mid.Add(-24*time.Hour)] // the day before is spent
	m.relay.mu.Unlock()
	now = m.relayNow()
	m.live(mid.Add(2 * time.Minute).Sub(now))
	m.write("coach")
	m.live(8 * time.Minute)
	m.stepBackAcross(mid, 15*time.Minute)
	m.newOwnerPhone()
	m.live(3 * time.Minute)
	now = m.relayNow()
	m.live(mid.Add(20 * time.Minute).Sub(now))
	m.write("coach")
	m.live(20 * time.Minute)
	if m.backAcross[mid] != 1 {
		t.Errorf("the day after took %d probes for the step back, not 1", m.backAcross[mid])
	}
}

// One step back across 00:00 replaces the connector's word twice: a removal's answer dates
// the day before while mailbox.json can't be saved, a restart reads the day after's word
// back, and the next removal's answer replaces it again. The step owes the day after one
// probe, not one for each replacement, and the day before none, since no probe asks for it.
func TestMailboxSimulatorStepBackCountsOnce(t *testing.T) {
	m := newSim(t, 1)
	m.skew = 0
	m.relay.mu.Lock()
	m.relay.writes = 100_000
	m.relay.mu.Unlock()
	g, h := m.guest(), m.guest()
	m.guest()
	m.write("coach")
	m.live(5 * time.Minute)
	now := m.relayNow()
	mid := now.UTC().Truncate(24 * time.Hour).Add(24 * time.Hour)
	m.live(mid.Add(2 * time.Minute).Sub(now))
	m.write("coach")
	m.live(8 * time.Minute)
	m.stepBackAcross(mid, 20*time.Minute)
	m.disk("mailbox.json")
	m.drop(g)
	m.live(2 * time.Minute)
	m.restart(false, false)
	m.drop(h)
	m.live(2 * time.Minute)
	m.disk("mailbox.json")
	now = m.relayNow()
	m.live(mid.Add(20 * time.Minute).Sub(now))
	m.write("coach")
	m.live(20 * time.Minute)
	if before := mid.Add(-24 * time.Hour); m.backAcross[before] != 0 {
		t.Errorf("the day before, never asked for again, took %d probes for the step back", m.backAcross[before])
	}
	if m.backAcross[mid] != 1 {
		t.Errorf("the day after took %d probes for one step back, not 1", m.backAcross[mid])
	}
}

// The relay's clock steps back 20 minutes from the second day's 00:10 and the first write
// is a removal, which goes as no probe: the day before is owed nothing for the step until a
// probe asks for it.
func TestMailboxSimulatorStepBackOwesTheDayBeforeOnlyAProbe(t *testing.T) {
	m, g, _, mid := secondDayIn(t)
	before := mid.Add(-24 * time.Hour)
	probes := m.probes[before]
	m.stepBackAcross(mid, 20*time.Minute)
	m.drop(g)
	m.live(4 * time.Minute)
	if asked := m.probes[before] - probes; m.backAcross[before] > asked {
		t.Errorf("the day before took %d probes for the step back, asked for %d times", m.backAcross[before], asked)
	}
}

// The relay's clock steps back 25 minutes from the second day's 00:10 and a removal's answer
// is lost, then it drifts a minute on, still behind 00:00, before the next removal: one step
// back across 00:00 owes each day one probe at most, however the clock drifts after.
func TestMailboxSimulatorStepBackOwesOnceThroughADrift(t *testing.T) {
	m, g, h, mid := secondDayIn(t)
	m.stepBackAcross(mid, 25*time.Minute)
	m.setRelay("lose")
	m.drop(g)
	m.live(2 * time.Minute)
	m.drift(time.Minute)
	m.drop(h)
	m.live(7 * time.Minute)
	m.setRelay("")
	m.live(5 * time.Minute)
	for _, day := range []time.Time{mid.Add(-24 * time.Hour), mid} {
		if m.backAcross[day] > 1 {
			t.Errorf("%s took %d probes for one step back", day.Format("Jan 2"), m.backAcross[day])
		}
	}
}

// secondDayIn runs an owner with three guests to the second day's 00:10, writing each day,
// and returns two of the guests and that day's 00:00.
func secondDayIn(t *testing.T) (*sim, *simPhone, *simPhone, time.Time) {
	m := newSim(t, 1)
	m.skew = 0
	m.relay.mu.Lock()
	m.relay.writes = 100_000
	m.relay.mu.Unlock()
	g, h := m.guest(), m.guest()
	m.guest()
	m.write("coach")
	m.live(5 * time.Minute)
	for range 2 {
		now := m.relayNow()
		m.live(now.UTC().Truncate(24 * time.Hour).Add(24*time.Hour + 2*time.Minute).Sub(now))
		m.write("coach")
		m.live(8 * time.Minute)
	}
	return m, g, h, m.relayNow().UTC().Truncate(24 * time.Hour)
}

// stepBackAcross sets the relay's clock back across mid, the 00:00 it passed, to by before it.
func (m *sim) stepBackAcross(mid time.Time, by time.Duration) {
	m.note("the relay's clock steps back across 00:00")
	m.drift(-m.relayNow().Sub(mid) - by)
}

// drift moves the relay's clock by d, noting a step back across 00:00 when its day goes back.
func (m *sim) drift(d time.Duration) {
	day := m.relayNow().UTC().Truncate(24 * time.Hour)
	was := m.relayNow()
	m.skew += d
	m.drifted = m.relayNow()
	m.moves = append(m.moves, simMove{at: m.realNow(), drift: d, skew: m.skew})
	// A drift ahead skips the relay's clock over the time between, which no round runs in:
	// it leaves a pace's end unrun only when it crosses one.
	m.leapt = m.leapt || d > 0 && !m.drifted.Truncate(mailboxPace).Equal(was.Truncate(mailboxPace))
	if m.relayNow().UTC().Truncate(24 * time.Hour).Before(day) {
		m.crossed = m.drifted
	}
}

// newOwnerPhone has the owner write and then register a new phone, which is owed a copy.
func (m *sim) newOwnerPhone() {
	m.write("coach")
	m.made++
	m.register(Identity{Login: ownerID.Login, Name: "Alex", DeviceID: fmt.Sprintf("nOwner%d", m.made)}, "Alex", "")
}

// While the ledger rebuilds after a start without mailbox.json, no index dates the relay's
// clock ahead of a round's copies (seed 999360). On a short day the owner's copy and a
// guest's spend a pace's share and both floors, and the other guest's is held to the next
// pace. The relay's clock then steps back 3 minutes with no request between, so the round
// at the next pace's start by the connector's reading (the last Date moved on by the boot
// clock) sends the held copy in that pace while the relay's clock still reads the one
// before: its writes count in the pace the connector is in (invariant 4).
func TestMailboxSimulatorRelayStepBackWhileTheLedgerRebuilds(t *testing.T) {
	m := newSim(t, 2)
	m.skew = 0
	m.relay.mu.Lock()
	m.relay.writes = 100_000
	m.relay.mu.Unlock()
	m.made++
	m.register(Identity{Login: ownerID.Login, Name: "Alex", DeviceID: fmt.Sprintf("nOwner%d", m.made)}, "Alex", "")
	g, h := m.guest(), m.guest()
	m.write("coach")
	m.live(5 * time.Minute)
	m.setRelay("down")
	m.restart(true, false)
	now := m.relayNow()
	pace := now.Truncate(mailboxPace).Add(2 * mailboxPace)
	m.live(pace.Sub(now))
	day := m.relayNow().UTC().Truncate(24 * time.Hour)
	m.relay.mu.Lock()
	m.relay.writes = m.relay.wrote[day] + 16 // a pace's share of 1 to the day's end
	m.relay.mu.Unlock()
	m.setRelay("")
	m.write("coach")
	for i := 0; g.had == h.had; i++ {
		if i == 30 {
			t.Fatalf("setup: no round sent one guest's copy and held the other's: %v", m.did)
		}
		m.live(time.Minute)
	}
	// The two copies tie, so which one goes depends on the slots' names, which one seed
	// draws differently on Windows. From here h is the guest whose copy was held.
	if h.had {
		h = g
	}
	m.note("the relay's clock steps back 3 minutes")
	m.drift(-3 * time.Minute)
	m.mu.Lock()
	stepped := len(m.puts)
	m.mu.Unlock()
	for i := 0; !h.had; i++ {
		if i == 30 {
			t.Fatalf("setup: the held guest's copy never went: %v", m.did)
		}
		m.live(time.Minute)
	}
	m.mu.Lock()
	round := m.puts[stepped:]
	m.mu.Unlock()
	if len(round) == 0 || !connectorPace(round[0].at, round[0].reading).After(round[0].at.Truncate(mailboxPace)) {
		t.Fatalf("setup: the held copy's round didn't begin in the pace after the relay's clock: %v", m.did)
	}
	m.paced()
}

// With the owner on two phones and the relay's clock 13 hours ahead of the computer's, a
// start without mailbox.json while the relay is down leaves the ledger rebuilding into a
// pace with a share of 1 (seed 8900493). A write there sends one phone's copy, which takes
// the owner's floor, and holds the other's. The connector then starts again, the ledger
// still rebuilding, so no index dates the relay's clock before the held copy goes as the
// probe, its manifest alone since its body is on the relay. The probe takes the owner's
// floor in the relay's pace from its answer, so the next write's copies wait for the next
// pace: no second owner copy goes on the floor in that pace (invariant 4).
func TestMailboxSimulatorRestartProbeTakesItsFloorInTheRelaysPace(t *testing.T) {
	m := newSim(t, 4) // whose draws cut no probe's round short (see cut)
	m.skew = 13 * time.Hour
	m.relay.mu.Lock()
	m.relay.writes = 100_000
	m.relay.mu.Unlock()
	m.made++
	m.register(Identity{Login: ownerID.Login, Name: "Alex", DeviceID: fmt.Sprintf("nOwner%d", m.made)}, "Alex", "")
	m.newOwnerPhone()
	m.live(5 * time.Minute)
	now := m.relayNow()
	pace := now.Truncate(mailboxPace).Add(2 * mailboxPace)
	m.live(pace.Add(-2 * time.Minute).Sub(now))
	m.setRelay("down")
	m.restart(true, false)
	m.live(2 * time.Minute)
	day := m.relayNow().UTC().Truncate(24 * time.Hour)
	m.relay.mu.Lock()
	m.relay.writes = m.relay.wrote[day] + int(day.Add(24*time.Hour).Sub(pace)/mailboxPace) // a pace's share of 1 to the day's end
	m.relay.mu.Unlock()
	m.setRelay("")
	m.write("coach")
	g, h := m.phones[0], m.phones[1]
	for i := 0; g.had == h.had; i++ {
		if i == 10 {
			t.Fatalf("setup: no round sent one owner phone's copy and held the other's: %v", m.did)
		}
		m.live(time.Minute)
	}
	if h.had {
		g, h = h, g
	}
	m.restart(false, false)
	m.mu.Lock()
	from := len(m.puts)
	m.mu.Unlock()
	for i := 0; !h.had; i++ {
		if i == 5 {
			t.Fatalf("setup: the held phone's copy never went after the start: %v", m.did)
		}
		m.live(time.Minute)
	}
	m.mu.Lock()
	probe := m.puts[from:]
	m.mu.Unlock()
	if len(probe) != 1 || probe[0].who != h.dev.DeviceID || probe[0].cost != 1 || !probe[0].at.Truncate(mailboxPace).Equal(pace) {
		var went []string
		for _, w := range probe {
			went = append(went, fmt.Sprintf("%s %s (%d) at %s", w.who, w.kind, w.cost, w.at.UTC().Format("15:04:05")))
		}
		t.Fatalf("setup: the start's first writes were %v, want the held phone's manifest alone in the pace from %s: %v", went, pace.UTC().Format("15:04"), m.did)
	}
	m.write("coach")
	m.live(pace.Add(mailboxPace + 2*time.Minute).Sub(m.relayNow()))
	m.paced()
}

// With the owner on five phones, two guests and a pace's share of 1, an invite's starter
// goes into a down relay just past a pace's start, and the relay's clock then steps back 4
// minutes (seed 7002309). The refusal's Date dates the connector's
// clock but begins no pace, so the copies a write sends once the relay is back begin the
// pace before, and the pace after begins at its own start: each pace's copies count in
// the pace the connector was in (invariant 4).
func TestMailboxSimulatorRefusedReservationReachesNoPace(t *testing.T) {
	m := newSim(t, 2)
	m.skew = 0
	m.relay.mu.Lock()
	m.relay.writes = 100_000
	m.relay.mu.Unlock()
	m.made++
	m.register(Identity{Login: ownerID.Login, Name: "Alex", DeviceID: fmt.Sprintf("nOwner%d", m.made)}, "Alex", "")
	m.guest()
	m.guest()
	for range 4 {
		m.newOwnerPhone()
	}
	m.live(5 * time.Minute)
	now := m.relayNow()
	pace := now.Truncate(mailboxPace).Add(3 * mailboxPace)
	m.live(pace.Sub(now))
	if now := m.relayNow(); now.Before(pace) || !now.Before(pace.Add(time.Minute)) {
		t.Fatalf("setup: the relay's clock reads %v, not the pace's first minute from %v: %v", now, pace, m.did)
	}
	day := m.relayNow().UTC().Truncate(24 * time.Hour)
	m.relay.mu.Lock()
	m.relay.writes = m.relay.wrote[day] + int(day.Add(24*time.Hour).Sub(pace.Add(-mailboxPace))/mailboxPace) // a pace's share of 1 to the day's end
	m.relay.mu.Unlock()
	m.setRelay("down")
	m.mu.Lock()
	before := len(m.puts)
	m.mu.Unlock()
	m.invite()
	m.mu.Lock()
	refused := slices.ContainsFunc(m.puts[before:], func(w simPut) bool { return w.kind == simEmpty && !w.counts && !w.at.Before(pace) })
	m.mu.Unlock()
	if !refused {
		t.Fatalf("setup: no starter went into the down relay in the pace from %v: %v", pace, m.did)
	}
	m.note("the relay's clock steps back 4 minutes")
	m.drift(-4 * time.Minute)
	m.setRelay("")
	m.write("coach")
	m.live(10 * time.Minute)
	m.mu.Lock()
	var early, late bool
	for _, w := range m.puts[before:] {
		if w.counts && w.kind == mailbox.KindCopy {
			early = early || w.at.Before(pace) && connectorPace(w.at, w.reading).Before(pace)
			late = late || !w.at.Before(pace)
		}
	}
	m.mu.Unlock()
	if !early || !late {
		t.Fatalf("setup: the copies went in the pace before %v %v and in it %v: %v", pace, early, late, m.did)
	}
	m.paced()
}

// With a pace's share of 1, the owner's copy and a guest's spend a pace's share and both
// floors. An invite's starter name is then reserved just past the next pace's start, and
// the relay's clock steps back 4 minutes before the owner writes again. The reserved name
// begins no pace, as any empty starter's write, so the copies wait for the next pace by
// the relay's clock rather than spend a pace the connector began early (invariant 4).
func TestMailboxSimulatorAnsweredReservationBeginsNoPace(t *testing.T) {
	m := newSim(t, 2)
	m.skew = 0
	m.relay.mu.Lock()
	m.relay.writes = 100_000
	m.relay.mu.Unlock()
	m.made++
	m.register(Identity{Login: ownerID.Login, Name: "Alex", DeviceID: fmt.Sprintf("nOwner%d", m.made)}, "Alex", "")
	m.guest()
	m.live(5 * time.Minute)
	now := m.relayNow()
	pace := now.Truncate(mailboxPace).Add(3 * mailboxPace)
	m.live(pace.Add(-10 * time.Minute).Sub(now))
	day := m.relayNow().UTC().Truncate(24 * time.Hour)
	m.relay.mu.Lock()
	m.relay.writes = m.relay.wrote[day] + int(day.Add(24*time.Hour).Sub(pace.Add(-mailboxPace))/mailboxPace) // a pace's share of 1 to the day's end
	m.relay.mu.Unlock()
	m.mu.Lock()
	before := len(m.puts)
	m.mu.Unlock()
	m.write("coach")
	m.live(pace.Sub(m.relayNow()))
	m.mu.Lock()
	early := 0
	for _, w := range m.puts[before:] {
		if w.counts && w.kind == mailbox.KindCopy && !w.at.Before(pace.Add(-mailboxPace)) && w.at.Before(pace.Add(-5*time.Minute)) {
			early++
		}
	}
	m.mu.Unlock()
	if early != 2 {
		t.Fatalf("setup: %d copies went early in the pace before %v, not the owner's and the guest's: %v", early, pace, m.did)
	}
	if now := m.relayNow(); now.Before(pace) || !now.Before(pace.Add(time.Minute)) {
		t.Fatalf("setup: the relay's clock reads %v, not the pace's first minute from %v: %v", now, pace, m.did)
	}
	m.mu.Lock()
	before = len(m.puts)
	m.mu.Unlock()
	m.invite()
	m.mu.Lock()
	reserved := slices.ContainsFunc(m.puts[before:], func(w simPut) bool { return w.kind == simEmpty && w.said && !w.at.Before(pace) })
	m.mu.Unlock()
	if !reserved {
		t.Fatalf("setup: no starter name the relay answered was reserved in the pace from %v: %v", pace, m.did)
	}
	m.note("the relay's clock steps back 4 minutes")
	m.drift(-4 * time.Minute)
	m.write("coach")
	if now := m.relayNow(); !now.Before(pace) {
		t.Fatalf("setup: the owner wrote at %v, not in the minutes the relay's clock repeats: %v", now, m.did)
	}
	m.mu.Lock()
	before = len(m.puts)
	m.mu.Unlock()
	m.live(10 * time.Minute)
	m.mu.Lock()
	sent := slices.ContainsFunc(m.puts[before:], func(w simPut) bool { return w.counts && w.kind == mailbox.KindCopy })
	m.mu.Unlock()
	if !sent {
		t.Fatalf("setup: no copy went after the owner wrote again: %v", m.did)
	}
	m.paced()
}

// A guest's phone takes a new key at the same name just after an early copy, as another
// guest's phone registers (seed 993437). The connector paces a device across its keys
// (job.paced), so the new key's first copy waits out the device's pace while the other
// guest's phone takes two, and send orders the new slot, which the relay holds nothing at,
// by the device's last copy tried (rule 6). That is no overtaking (invariant 3).
func TestMailboxSimulatorNewKeyWaitsOutItsDevicesPace(t *testing.T) {
	m := newSim(t, 1)
	m.skew = 0
	m.relay.mu.Lock()
	m.relay.writes = 100_000
	m.relay.mu.Unlock()
	a := m.guest()
	m.write("coach")
	m.live(20 * time.Minute)
	// Into a fresh pace, then a copy that isn't early and one that is.
	now := m.relayNow()
	m.live(now.Truncate(mailboxPace).Add(mailboxPace + time.Minute).Sub(now))
	m.write("coach")
	m.live(3 * time.Minute)
	m.write("coach")
	m.live(3 * time.Minute)
	m.mu.Lock()
	before := len(m.puts)
	m.mu.Unlock()
	b := m.guest()
	m.newKey(a)
	for range 5 {
		m.write("coach")
		m.live(3 * time.Minute)
	}
	// Setup: the other guest's phone took two copies before the new key's first.
	slot := slotOf(t, m.phones[len(m.phones)-1].device)
	m.mu.Lock()
	defer m.mu.Unlock()
	others, landed := 0, false
	for _, w := range m.puts[before:] {
		if w.kind != mailbox.KindCopy || !w.counts || w.refused || w.busy || w.stale {
			continue
		}
		if landed = w.slot == slot; landed {
			break
		}
		if w.who == b.dev.DeviceID {
			others++
		}
	}
	if !landed || others < 2 {
		t.Fatalf("setup: %s took %d copies before the new key's first (landed %v): %v", b.dev.DeviceID, others, landed, m.did)
	}
}

// A guest's phone registers again with a new key, at the name it holds the app at or at
// the one the node took since, either as a pace begins, its device's last copy landed in
// the minute before, or a while after its last copy, the new key's own landing after it.
// Another guest's phone takes copies too, and the app then keeps guests none. Every check
// keys the phone's state as the connector does across the new key.
func TestMailboxSimulatorNewKeyChecks(t *testing.T) {
	for _, renamed := range []bool{false, true} {
		for _, after := range []bool{false, true} {
			t.Run(fmt.Sprintf("renamed %v, landed after %v", renamed, after), func(t *testing.T) {
				m := newSim(t, 1)
				m.skew, m.slow = 0, 10*time.Second
				m.relay.mu.Lock()
				m.relay.writes = 100_000
				m.relay.mu.Unlock()
				a, _ := m.guest(), m.guest()
				m.write("coach")
				m.live(20 * time.Minute)
				now := m.relayNow()
				pace := now.Truncate(mailboxPace).Add(2 * mailboxPace)
				if !after {
					// The device's last two copies, the second early and in the minute before the pace.
					m.live(pace.Add(-5 * time.Minute).Sub(now))
					m.write("coach")
					m.live(2 * time.Minute)
					m.clock.add(pace.Add(-110 * time.Second).Sub(m.relayNow()))
					m.write("coach")
					m.live(time.Minute)
				}
				if renamed {
					m.rename()
				}
				if !after {
					// The new key comes as the pace begins, so it waits out the device's pace to the next.
					m.clock.add(pace.Add(10 * time.Second).Sub(m.relayNow()))
				}
				m.newKey(a)
				m.live(mailboxPace + 2*time.Minute)
				for range 5 {
					m.write("coach")
					m.live(3 * time.Minute)
				}
				m.setKeepWarm(keepWarmOwner)
				m.live(mailboxPace)
				m.settle()
			})
		}
	}
}

// A guest's phone registers again with a new key, at the same name or at a renamed one,
// and its person is removed before any copy lands at the new key. The new key's slot held
// nothing, so its phone owes no removed record there, and it wiped what the old key's slot
// held: answered weighs the phone by its new slot, as the connector does.
func TestMailboxSimulatorNewKeyThenRemovedBeforeACopy(t *testing.T) {
	for _, renamed := range []bool{false, true} {
		t.Run(fmt.Sprintf("renamed %v", renamed), func(t *testing.T) {
			m := newSim(t, 1)
			m.skew = 0
			m.relay.mu.Lock()
			m.relay.writes = 100_000
			m.relay.mu.Unlock()
			a, _ := m.guest(), m.guest()
			m.write("coach")
			m.live(20 * time.Minute)
			if !a.had {
				t.Fatalf("setup: the guest's old key took no copy: %v", m.did)
			}
			if renamed {
				m.rename()
			}
			m.newKey(a)
			m.drop(m.phones[len(m.phones)-1])
			m.live(mailboxPace)
			m.settle()
		})
	}
}

// The seqs a jump took days ahead are lost to a mailbox.json that can't be saved (seed
// 994624): the relay holds a guest's off under them, and the connector starts again from
// its last save, which knows none of them. The guest's removal is then refused stale in the
// round, its at-once resend too, and goes again after mailboxRetry a day further, a round
// for each day the lost seqs ran ahead (the redesign doc's step 4). answered exempts that
// wait, and the removal lands within it.
func TestMailboxSimulatorStaleRemovalAfterARestart(t *testing.T) {
	m := newSim(t, 1)
	m.skew = 0
	m.relay.mu.Lock()
	m.relay.writes = 100_000
	m.relay.mu.Unlock()
	g := m.guest()
	m.write("coach")
	m.live(2 * time.Minute)
	m.disk("mailbox.json")
	// The relay holds an index seq 49 hours past the connector's (fault 20), so the backstop's
	// round and the next jump a day each, and the off goes under the second.
	conn := m.d.pilot.connectorID()
	m.relay.mu.Lock()
	m.relay.indexed[conn] = max(m.relay.indexed[conn], m.d.pilot.box.seq, m.clock.now().UnixMilli()) + (49 * time.Hour).Milliseconds()
	m.relay.mu.Unlock()
	m.live(mailboxBackstop)
	m.live(mailboxRetry)
	m.setKeepWarm(keepWarmOff)
	m.live(mailboxRetry)
	if kind, off := m.holdsOff(g); !off || !g.had || m.d.pilot.box.seq < m.clock.now().Add(24*time.Hour).UnixMilli() {
		t.Fatalf("setup: the guest's slot holds %q, had %v, seqs run %v ahead: %v", kind, g.had, time.Duration(m.d.pilot.box.seq-m.clock.now().UnixMilli())*time.Millisecond, m.did)
	}
	m.restart(false, false)
	m.drop(g)
	m.live(mailboxPace)
	if man, ok := m.open(g); !ok || man.Kind != mailbox.KindRemoved {
		t.Errorf("the guest's slot holds %q a pace after the removal, want removed: %v", man.Kind, m.did)
	}
}

// unsavedOwnerRemoved is seed 7004181's road to an owner's phone registering again after its
// removal. A guest's phone is registered, so there is a push.json to start from. The owner
// writes and the phone registers while that can't be saved, so the
// connector answers 500 and holds the registration in memory alone, and the phone's copy
// lands. A crash loses the registration, and the next round's removal lands at the slot
// while the phone is still denied. push.json saves again, an hour passes, the computer's
// clock is set back by back, if any, and the phone registers again with its key, followed
// from then on. It returns the simulator, the phone and how many puts went before it
// registered again.
func unsavedOwnerRemoved(t *testing.T, back time.Duration) (*sim, *simPhone, int) {
	m := newSim(t, 1)
	m.skew = 0
	m.relay.mu.Lock()
	m.relay.writes = 100_000
	m.relay.mu.Unlock()
	m.guest()
	m.disk("push.json")
	m.write("coach")
	p := m.owner()
	slot := slotName(p.device)
	until := func(kind string) {
		for i := 0; i < 20; i++ {
			if man, ok := m.peek(p); ok && man.Kind == kind {
				return
			}
			m.live(time.Minute)
		}
	}
	until(mailbox.KindCopy)
	m.mu.Lock()
	denied := m.denied[slot] != nil
	m.mu.Unlock()
	if man, ok := m.peek(p); !denied || !ok || man.Kind != mailbox.KindCopy {
		t.Fatalf("setup: the owner's phone is denied %v, its slot holds %q, want denied with a copy: %v", denied, man.Kind, m.did)
	}
	m.note("crash")
	m.restart(false, true)
	until(mailbox.KindRemoved)
	if man, ok := m.peek(p); !ok || man.Kind != mailbox.KindRemoved || holdsKey(m.d.pilot.reg.All(), p.key) {
		t.Fatalf("setup: the owner's slot holds %q, want removed with no registration held: %v", man.Kind, m.did)
	}
	m.disk("push.json")
	m.live(time.Hour)
	if back > 0 {
		m.note("clock set back %v", back)
		m.stepBack(back)
	}
	puts := len(m.puts)
	rec := m.send("coach", p.dev, http.MethodPost, pushPath, p.device.body(true))
	m.note("%s registers %s again with its key: %d", p.name, p.dev.DeviceID, rec.Code)
	if rec.Code != http.StatusOK {
		t.Fatalf("setup: the owner's phone registered again: %d: %v", rec.Code, m.did)
	}
	m.opens(p)
	m.mu.Lock()
	delete(m.denied, slot)
	p.had, p.as = m.deniedHad[slot], m.personOf(p)
	m.phones = append(m.phones, p)
	m.mu.Unlock()
	return m, p, puts
}

// An owner's phone whose removal went while it was denied registers again, on a clock set
// back past that removal (seed 7004181). The call lifts the removal at the next round,
// whatever the clocks say: its slot takes the off, then the copy.
func TestMailboxSimulatorDeniedOwnerCallingPastASetBackTakesItsCopy(t *testing.T) {
	m, p, puts := unsavedOwnerRemoved(t, 2*time.Hour)
	m.live(3 * mailboxPace)
	offThenCopy(t, m, p, puts)
	m.settle()
}

// The same road with the clock set back less than the hour since the removal.
func TestMailboxSimulatorDeniedOwnerRegisteredSinceItsRemovalTakesItsCopy(t *testing.T) {
	m, p, puts := unsavedOwnerRemoved(t, 30*time.Minute)
	m.live(3 * mailboxPace)
	offThenCopy(t, m, p, puts)
	m.settle()
}

// offThenCopy fails the test unless p's slot took an off, then a copy, in the puts since
// the first puts.
func offThenCopy(t *testing.T, m *sim, p *simPhone, puts int) {
	t.Helper()
	var kinds []string
	for _, w := range m.puts[puts:] {
		if w.who == p.dev.DeviceID && w.landed() {
			kinds = append(kinds, w.kind)
		}
	}
	if len(kinds) < 2 || kinds[0] != mailbox.KindOff || kinds[1] != mailbox.KindCopy {
		t.Errorf("the owner's slot took %v since the phone registered again, want an off, then a copy: %v", kinds, m.did)
	}
}

// keepsRemoval fails the test unless p's slot still holds its removal with nothing sent
// there since the first puts, over two hours of the loop, which convergence would fail
// without removedBack's excuse.
func keepsRemoval(t *testing.T, m *sim, p *simPhone, puts int) {
	t.Helper()
	m.live(2 * time.Hour)
	if man, ok := m.peek(p); !ok || man.Kind != mailbox.KindRemoved || slices.ContainsFunc(m.puts[puts:], func(w simPut) bool { return w.who == p.dev.DeviceID }) {
		t.Fatalf("the owner's slot holds %q, want the removal kept with nothing sent there: %v", man.Kind, m.did)
	}
}

// The same road, but the connector restarts between the phone's call and the round that
// would lift its removal. The start holds the registration push.json saved and no call
// since, so the removal stays until the phone calls again (the redesign doc's residual for
// an owner's phone whose removal went while the connector held no registration for it).
func TestMailboxSimulatorDeniedOwnerCallingBeforeARestartKeepsItsRemoval(t *testing.T) {
	m, p, _ := unsavedOwnerRemoved(t, 0)
	m.restart(false, false)
	puts := len(m.puts)
	keepsRemoval(t, m, p, puts)
	rec := m.send("coach", p.dev, http.MethodPost, pushPath, p.device.body(true))
	m.note("%s registers %s again with its key: %d", p.name, p.dev.DeviceID, rec.Code)
	m.live(3 * mailboxPace)
	offThenCopy(t, m, p, puts)
	m.settle()
}

// An owner's phone registered since the start is forgotten, its removal lands, and the
// connector then holds its registration again with no call since that removal's round
// began, as a start's push.json would bring it back, but without the start. The removal
// stays until the phone calls again.
func TestMailboxSimulatorOwnerRegistrationBackWithoutACallKeepsItsRemoval(t *testing.T) {
	m := newSim(t, 1)
	m.skew = 0
	m.relay.mu.Lock()
	m.relay.writes = 100_000
	m.relay.mu.Unlock()
	m.write("coach")
	p := m.owner()
	m.live(5 * time.Minute)
	if !m.current(p) {
		t.Fatalf("setup: the owner's slot holds no current copy: %v", m.did)
	}
	i := slices.IndexFunc(m.d.pilot.reg.All(), func(r push.Registration) bool { return r.Key == p.key })
	if i < 0 {
		t.Fatalf("setup: the connector holds no registration for the owner's phone: %v", m.did)
	}
	reg := m.d.pilot.reg.All()[i]
	m.note("the sweep forgets %s", p.dev.DeviceID)
	m.d.sweepPush(func(r push.Registration) bool { return r.Key != p.key })
	m.live(5 * time.Minute)
	if man, ok := m.peek(p); !ok || man.Kind != mailbox.KindRemoved {
		t.Fatalf("setup: the owner's slot holds %q, want removed: %v", man.Kind, m.did)
	}
	m.note("the connector holds %s's registration again, with no call", p.dev.DeviceID)
	if err := m.d.pilot.reg.Set(reg); err != nil {
		t.Fatal(err)
	}
	puts := len(m.puts)
	keepsRemoval(t, m, p, puts)
	rec := m.send("coach", p.dev, http.MethodPost, pushPath, p.device.body(true))
	m.note("%s registers %s again with its key: %d", p.name, p.dev.DeviceID, rec.Code)
	m.live(3 * mailboxPace)
	offThenCopy(t, m, p, puts)
	m.settle()
}

// An owner's phone with a copy, deleted from the tailnet while push.json can't be saved,
// keeps its removal past a crash that brings its registration back unsaved (see
// lostUnsaved): the start's first round holds the registration, and nothing goes to the
// phone's slot after its removal.
func TestMailboxSimulatorLostOwnerUnsavedKeepsItsRemovalPastACrash(t *testing.T) {
	m := newSim(t, 1)
	m.skew = 0
	m.relay.mu.Lock()
	m.relay.writes = 100_000
	m.relay.mu.Unlock()
	m.write("coach")
	p := m.lostUnsaved()
	i := slices.IndexFunc(m.puts, func(w simPut) bool { return w.who == p.dev.DeviceID && w.kind == mailbox.KindRemoved && w.landed() })
	if !p.had || p.gone < 0 || i < 0 {
		t.Fatalf("setup: the owner's phone had a copy %v, lost the app %v, and its removal landed %v: %v", p.had, p.gone >= 0, i >= 0, m.did)
	}
	m.live(time.Hour)
	if w := slices.IndexFunc(m.puts[i+1:], func(w simPut) bool { return w.who == p.dev.DeviceID }); w >= 0 {
		t.Errorf("the lost phone's slot was sent %q after its removal: %v", m.puts[i+1+w].kind, m.did)
	}
	m.settle()
}

// A revocation overtaken past the seq a stale answer named goes again under that seq the
// next round, behind a revocation whose lower seq was saved before the overtake (seed
// 2000104). The relay holds an index 49 hours ahead, so the jumps take the seqs more than a
// day past the clock, and B's copy lands there. The ledger is then lost with the relay down,
// and the removals of B and of A, a guest invited since whose slot goes first, save seqs
// drawn from the clock. With every answer lost, B's removal is answered stale naming its
// copy's seq and goes again past it. The next round sends A's under its saved seq and B's
// under the overtaken one, more than a day past A's: the stale-seq bound counts the round
// from the seqs the connector held as it began, which the overtaken seq sits under.
func TestMailboxSimulatorRevocationResentUnderAnOvertakenSeq(t *testing.T) {
	m := newSim(t, 1)
	m.skew = 0
	m.relay.mu.Lock()
	m.relay.writes = 100_000
	m.relay.mu.Unlock()
	b := m.guest()
	m.live(2 * time.Minute)
	conn := m.d.pilot.connectorID()
	m.relay.mu.Lock()
	m.relay.indexed[conn] = max(m.relay.indexed[conn], m.d.pilot.box.seq, m.clock.now().UnixMilli()) + (49 * time.Hour).Milliseconds()
	m.relay.mu.Unlock()
	m.write("coach")
	m.live(30 * time.Minute)
	slotB := slotName(b.device)
	m.relay.mu.Lock()
	held := m.relay.seqs[slotB]
	m.relay.mu.Unlock()
	if held < m.clock.now().Add(25*time.Hour).UnixMilli() {
		t.Fatalf("setup: B's copy landed %v ahead of the clock, want a day and an hour or more: %v", time.Duration(held-m.clock.now().UnixMilli())*time.Millisecond, m.did)
	}
	m.setRelay("down")
	m.restart(true, true)
	// A's slot must go first: revocations go in their slots' order.
	var a *simPhone
	for range 8 {
		if g := m.guest(); slotName(g.device) < slotB {
			a = g
			break
		}
	}
	if a == nil {
		t.Fatalf("setup: no guest's slot sorts before B's: %v", m.did)
	}
	// A guest who stays keeps the ledger rebuilding, so no index goes, and a write puts A's
	// and B's slots back in it, so their removals save a seq each.
	m.guest()
	m.write("coach")
	m.live(mailboxRetry + time.Minute)
	m.drop(a)
	m.drop(b)
	m.live(mailboxRetry + time.Minute)
	rec := m.d.pilot.box.ledger.Read()
	revA, revB := rec.Slots[slotName(a.device)].RevSeq, rec.Slots[slotB].RevSeq
	if revA == 0 || revB == 0 || revB >= held {
		t.Fatalf("setup: the removals' saved seqs are A %d and B %d, B's copy %d: %v", revA, revB, held, m.did)
	}
	m.setRelay("lose")
	m.relay.mu.Lock()
	puts := len(m.relay.requests)
	m.relay.mu.Unlock()
	m.live(2*mailboxRetry + 2*time.Minute)
	m.relay.mu.Lock()
	var sent []string
	for _, c := range m.relay.requests[puts:] {
		if c.Path == "/v1/box/"+slotB {
			sent = append(sent, c.Seq)
		}
	}
	m.relay.mu.Unlock()
	// The overtake's resend is B's second PUT. Its next round's stale answer sends it past
	// that seq too, so the relay's own seq there moves on.
	overtaken, again := int64(0), 0
	for _, seq := range sent[min(len(sent), 1):] {
		if overtaken == 0 {
			overtaken, _ = strconv.ParseInt(seq, 10, 64)
		}
		if seq == strconv.FormatInt(overtaken, 10) {
			again++
		}
	}
	if overtaken <= held || overtaken < revA+(25*time.Hour).Milliseconds() {
		t.Fatalf("setup: B's removal was overtaken to %d, want past its copy's %d and more than a day past A's %d: %v", overtaken, held, revA, m.did)
	}
	if again < 2 {
		t.Fatalf("setup: B's removal went under its overtaken seq %d %d times, want two or more (seqs sent %v): %v", overtaken, again, sent, m.did)
	}
}

// Two guests' removals save their seqs while the relay is down, then the first goes stale
// on a copy the relay holds more than a day ahead and is overtaken past it, and the relay
// goes down again before the second's PUT. Once it answers, the next round sends the second
// first, under the seq it saved, which the relay never took, and a third guest's removal
// draws a fresh seq past the overtaken one: the stale-seq bound counts that round from the
// seqs the connector held as it began, not from its first PUT's.
func TestMailboxSimulatorRemovalSavedBeforeAnOvertake(t *testing.T) {
	m := newSim(t, 1)
	m.skew = 0
	m.relay.mu.Lock()
	m.relay.writes = 100_000
	m.relay.mu.Unlock()
	b := m.guest()
	m.live(2 * time.Minute)
	conn := m.d.pilot.connectorID()
	m.relay.mu.Lock()
	m.relay.indexed[conn] = max(m.relay.indexed[conn], m.d.pilot.box.seq, m.clock.now().UnixMilli()) + (49 * time.Hour).Milliseconds()
	m.relay.mu.Unlock()
	m.write("coach")
	m.live(30 * time.Minute)
	slotB := slotName(b.device)
	m.relay.mu.Lock()
	held := m.relay.seqs[slotB]
	m.relay.mu.Unlock()
	if held < m.clock.now().Add(25*time.Hour).UnixMilli() {
		t.Fatalf("setup: B's copy landed %v ahead of the clock, want a day and an hour or more: %v", time.Duration(held-m.clock.now().UnixMilli())*time.Millisecond, m.did)
	}
	m.setRelay("down")
	m.restart(true, true)
	// A's and C's slots must go after B's, and C's after A's: revocations go in their slots'
	// order. Guests left over stay, keeping the ledger rebuilding, so no index goes.
	var after []*simPhone
	for range 16 {
		if g := m.guest(); slotName(g.device) > slotB {
			after = append(after, g)
		}
		if len(after) == 2 {
			break
		}
	}
	if len(after) < 2 {
		t.Fatalf("setup: fewer than two guests' slots sort after B's: %v", m.did)
	}
	slices.SortFunc(after, func(x, y *simPhone) int { return strings.Compare(slotName(x.device), slotName(y.device)) })
	a, c := after[0], after[1]
	slotA, slotC := slotName(a.device), slotName(c.device)
	m.guest()
	m.write("coach")
	m.live(mailboxRetry + time.Minute)
	m.drop(a)
	m.drop(b)
	m.live(mailboxRetry + time.Minute)
	rec := m.d.pilot.box.ledger.Read()
	revA, revB := rec.Slots[slotA].RevSeq, rec.Slots[slotB].RevSeq
	if revA == 0 || revB == 0 || revB >= held || rec.Rebuilding == nil {
		t.Fatalf("setup: the removals' saved seqs are A %d and B %d, B's copy %d, rebuilding %v: %v", revA, revB, held, rec.Rebuilding != nil, m.did)
	}
	// The relay answers until B's removal lands overtaken, then goes down before A's PUT.
	down := false
	m.setRelay("")
	m.relay.mu.Lock()
	m.relay.refusePut = func(name string, raw []byte) *push.Error {
		if seq, _ := strconv.ParseInt(m.relay.requests[len(m.relay.requests)-1].Seq, 10, 64); !down && name == slotB && seq > held {
			down, m.mode = true, "down" // as setRelay("down") has it, which takes the relay's lock held here
			m.relay.refuse = &push.Error{Status: http.StatusServiceUnavailable, Message: "down"}
		}
		return nil
	}
	m.relay.mu.Unlock()
	m.live(mailboxRetry + time.Minute)
	m.relay.mu.Lock()
	overtaken := m.relay.seqs[slotB]
	landedA := m.relay.seqs[slotA] >= revA
	m.relay.mu.Unlock()
	if !down || overtaken <= held || overtaken < revA+(25*time.Hour).Milliseconds() || landedA || m.d.pilot.box.ledger.Read().Slots[slotA].RevSeq != revA {
		t.Fatalf("setup: down %v, B's removal landed under %d, want past its copy's %d and more than a day past A's %d, and A's landed %v: %v", down, overtaken, held, revA, landedA, m.did)
	}
	m.setRelay("")
	m.drop(c)
	from := m.requests()
	m.live(mailboxRetry + time.Minute)
	m.relay.mu.Lock()
	sent := m.relay.requests[from:]
	m.relay.mu.Unlock()
	if len(sent) == 0 || sent[0].Path != "/v1/box/"+slotA || sent[0].Seq != strconv.FormatInt(revA, 10) {
		t.Fatalf("setup: the round after went first with %v, want A's removal under %d: %v", sent[:min(len(sent), 1)], revA, m.did)
	}
	if !slices.ContainsFunc(sent, func(r relayCall) bool { return r.Path == "/v1/box/"+slotC }) {
		t.Fatalf("setup: C's removal never went: %v", m.did)
	}
}

// Revocations that land while mailbox.json can't be saved stay in memory (Ledger.Edit), and
// once the file saves again the next round's settle saves them. A crash between the two
// starts from the last save, so the connector sends them again, as the redesign doc's
// failure table has it: that start forgets what landed, as one without the file does, and
// the cost property counts from it (seed 1013378). The guest's device has a slot at each of
// the node's names, so the one start sends it two offs again.
func TestMailboxSimulatorRestartBeforeASaveCatchesUp(t *testing.T) {
	m := newSim(t, 1)
	m.skew = 0
	m.relay.mu.Lock()
	m.relay.writes = 100_000
	m.relay.mu.Unlock()
	g := m.guest()
	m.write("coach")
	m.live(20 * time.Minute)
	m.rename()
	m.newKey(g)
	m.write("coach")
	m.live(20 * time.Minute)
	m.disk("mailbox.json")
	m.setKeepWarm(keepWarmOwner)
	m.live(65 * time.Minute)
	m.restart(false, true)
	m.live(5 * time.Minute)
	m.disk("mailbox.json")
	puts := len(m.puts)
	m.restart(false, true)
	m.live(10 * time.Minute)
	if !slices.ContainsFunc(m.puts[puts:], func(w simPut) bool { return w.who == g.dev.DeviceID && w.kind == mailbox.KindOff }) {
		t.Fatalf("setup: no off went again after the start from the old save: %v", m.did)
	}
	// The excuse lasts only until a round settles with the file saving again: here the
	// guest's removal brings one, its PUT answered busy, as a relay that answers the index
	// still settles.
	m.disk("mailbox.json")
	m.disk("mailbox.json")
	m.setRelay("busy")
	m.drop(g)
	m.live(5 * time.Minute)
	if m.oldSave {
		t.Errorf("a round settled with mailbox.json saving again, and a start would still count as one from an old save: %v", m.did)
	}
}

// A start whose ledger reads more of the day's writes left than the relay counts lets its
// first copy past a 0 only when the simulator's own failed save or crash before a settle
// left that ledger (invariant 5's pass). spend stands in for writes the ledger missed: in
// the one-computer simulator only a fault leaves a clean start's ledger overstated, so a
// clean start gets no pass (seed 2003940).
func TestMailboxSimulatorOverstatedOnlyAfterItsOwnFault(t *testing.T) {
	m := newSim(t, 1)
	m.skew = 0
	m.relay.mu.Lock()
	m.relay.writes = 100_000
	m.relay.mu.Unlock()
	m.guest()
	m.write("coach")
	m.live(20 * time.Minute)
	spend := func() { // the relay counts all but one of the day's writes, which the ledger missed
		day := m.relayNow().UTC().Truncate(24 * time.Hour)
		m.relay.mu.Lock()
		m.relay.writes = m.relay.wrote[day] + 1
		m.relay.mu.Unlock()
	}
	spend()
	m.restart(false, false)
	if m.overstated {
		t.Errorf("a clean start's first copy may go past a 0: %v", m.did)
	}
	m.relay.mu.Lock()
	m.relay.writes = 100_000
	m.relay.mu.Unlock()
	m.write("coach")
	m.live(20 * time.Minute)
	m.disk("mailbox.json")
	spend()
	m.restart(false, true)
	if !m.overstated {
		t.Errorf("a start from a failed save, with its ledger past the relay's count, gives its first copy no pass: %v", m.did)
	}
}

// A start from a ledger the simulator's own failed save left overstated keeps that word of
// the day's writes until an answer says what's left (seed 3200340). Writes answered busy say
// nothing, so the count stays overstated through a new phone's copy, whose manifest names
// bodies the relay holds, and through bodies, and each pace while it lasts spends no more
// than its share of the connector's word. A write that lands ends it.
func TestMailboxSimulatorOverstatedUntilAnAnswerSaysWhatsLeft(t *testing.T) {
	m := newSim(t, 1)
	m.skew = 0
	day := m.relayNow().UTC().Truncate(24 * time.Hour)
	left := func(n int) {
		m.relay.mu.Lock()
		m.relay.writes = m.relay.wrote[day] + n
		m.relay.mu.Unlock()
	}
	left(100_000)
	m.owner() // its copy's bodies are the ones the owner's next phone's copy names
	for range 12 {
		m.guest()
	}
	m.write("coach")
	m.live(20 * time.Minute)
	left(50)
	m.guest()
	m.live(5 * time.Minute) // its starter and copy save the relay's word of the day
	m.disk("mailbox.json")
	left(25) // the relay counts writes the ledger missed
	m.restart(false, true)
	if !m.overstated {
		t.Fatalf("setup: the start from a failed save doesn't read more writes left than the relay counts: %v", m.did)
	}
	m.disk("mailbox.json") // saving again, so changed copies go
	m.setRelay("busy")
	from := len(m.puts)
	m.owner() // only its copy's manifest goes
	m.live(10 * time.Minute)
	m.write("coach")
	m.live(30 * time.Minute)
	m.mu.Lock()
	puts := m.puts[from:]
	manifest := slices.ContainsFunc(puts, func(w simPut) bool { return w.busy && w.kind == mailbox.KindCopy })
	body := slices.ContainsFunc(puts, func(w simPut) bool { return w.busy && w.kind == "body" })
	m.mu.Unlock()
	if !manifest || !body {
		t.Fatalf("setup: no copy's manifest (%v) or body (%v) went busy while the ledger overstated: %v", manifest, body, m.did)
	}
	if !m.overstated {
		t.Errorf("writes answered busy, which say nothing of the day, ended the overstated count: %v", m.did)
	}
	m.paced()
	m.setRelay("")
	m.live(10 * time.Minute)
	if m.overstated {
		t.Errorf("writes answered with what's left kept the count overstated: %v", m.did)
	}
}

// A copy after a start from a ledger the simulator's own failed save left overstated stops
// at the answer that finds the rest of it past the writes left (the redesign doc's Pacing).
// With one write left, its body's answer reads 0 and ends the overstated count, and its
// manifest doesn't go. With two or three left, it fits.
func TestMailboxSimulatorOverstatedCopyStopsAtAnAnsweredZero(t *testing.T) {
	for n := 1; n <= 3; n++ {
		t.Run(strconv.Itoa(n), func(t *testing.T) {
			m := newSim(t, 1)
			m.skew = 0
			day := m.relayNow().UTC().Truncate(24 * time.Hour)
			left := func(n int) {
				m.relay.mu.Lock()
				m.relay.writes = m.relay.wrote[day] + n
				m.relay.mu.Unlock()
			}
			left(100_000)
			for range 6 {
				m.guest()
			}
			m.write("coach")
			m.live(20 * time.Minute)
			left(50)
			m.guest()
			m.live(5 * time.Minute) // its starter and copy save the relay's word of the day
			m.disk("mailbox.json")
			left(n) // the relay counts writes the ledger missed
			m.restart(false, true)
			if !m.overstated {
				t.Fatalf("setup: the start from a failed save doesn't read more writes left than the relay counts: %v", m.did)
			}
			m.disk("mailbox.json") // saving again, so changed copies go
			from := len(m.puts)
			m.write("coach")
			m.live(30 * time.Minute)
			m.mu.Lock()
			defer m.mu.Unlock()
			puts := m.puts[from:]
			zero := slices.IndexFunc(puts, func(b simPut) bool { return b.kind == "body" && !b.refused && b.left == 1 })
			if n == 1 && zero < 0 {
				t.Fatalf("setup: no copy's body went with one write left: %v", m.did)
			}
			if n == 1 && slices.ContainsFunc(puts[zero:], func(w simPut) bool { return w.kind == mailbox.KindCopy && w.copy == puts[zero].copy }) {
				t.Errorf("a copy's manifest went after its body's answer read 0: %v", m.did)
			}
			if n > 1 && !slices.ContainsFunc(puts, func(w simPut) bool { return w.kind == mailbox.KindCopy && !w.refused }) {
				t.Errorf("no copy went with %d writes left: %v", n, m.did)
			}
		})
	}
}

// Writes the relay counted whose answers were lost leave the connector reading more writes
// left than the relay counts: the mark they set outlasts a clean restart, whose ledger
// keeps that word, and ends at an answer that says what's left.
func TestMailboxSimulatorLostAnswersOverstateUntilAnAnswer(t *testing.T) {
	m := newSim(t, 1)
	m.skew = 0
	day := m.relayNow().UTC().Truncate(24 * time.Hour)
	m.relay.mu.Lock()
	m.relay.writes = m.relay.wrote[day] + 100_000
	m.relay.mu.Unlock()
	for range 6 {
		m.guest()
	}
	m.write("coach")
	m.live(20 * time.Minute)
	m.setRelay("lose")
	m.write("coach")
	m.live(20 * time.Minute)
	if !m.overstated {
		t.Fatalf("setup: writes whose answers were lost left no mark: %v", m.did)
	}
	m.restart(false, false)
	if !m.overstated {
		t.Errorf("a clean restart ended the mark, though its ledger keeps the word the lost answers overstated: %v", m.did)
	}
	m.setRelay("")
	m.write("coach")
	m.live(20 * time.Minute)
	if m.overstated {
		t.Errorf("writes answered with what's left kept the mark: %v", m.did)
	}
}

// A new proof comes, so the connector has no word of the day under it, and the relay loses
// its answers: each round's probe goes alone, its first write's lost answer ending it, and
// a job whose probe went unanswered tries again only after its failure wait, 5 minutes
// doubling to 30 (the redesign doc's Pacing). With two jobs, no three such rounds come
// within 5 minutes. Once the day is spent, the relay refuses the next probe past the cap,
// and that refusal holds every later copy that day to invariant 4.
func TestMailboxSimulatorLostProbeWaitsOutItsJobsWait(t *testing.T) {
	m := newSim(t, 1)
	m.skew = 0
	day := m.relayNow().UTC().Truncate(24 * time.Hour)
	m.relay.mu.Lock()
	m.relay.writes = 100_000
	m.relay.mu.Unlock()
	m.owner()
	g := m.guest()
	m.guest()
	m.live(20 * time.Minute)
	m.renew()
	m.drop(g) // its removed record's answer hands on the new proof
	m.live(5 * time.Minute)
	m.setRelay("lose")
	from := len(m.puts)
	m.owner()
	m.write("coach") // the owner's job and the guest's both rebuild
	m.live(30 * time.Minute)
	m.mu.Lock()
	writes := map[time.Time]int{} // the copies' writes the relay stored and lost the answer to, by their round's minute
	for _, w := range m.puts[from:] {
		if w.mode == "lose" && !w.refused && !revoking(w.kind) {
			writes[w.at.Truncate(time.Minute)]++
		}
	}
	m.mu.Unlock()
	rounds := slices.SortedFunc(maps.Keys(writes), time.Time.Compare)
	if len(rounds) < 3 {
		t.Fatalf("setup: no job tried again after its probe went unanswered: %d rounds: %v", len(rounds), m.did)
	}
	for i, at := range rounds {
		if writes[at] > 1 {
			t.Errorf("round %s sent %d writes with no word of the day: %v", at.Format("15:04"), writes[at], m.did)
		}
		if i >= 2 && at.Sub(rounds[i-2]) < mailboxRetry {
			t.Errorf("rounds %s to %s sent 3 probes, so a job tried again within its wait: %v", rounds[i-2].Format("15:04"), at.Format("15:04"), m.did)
		}
	}
	m.setRelay("")
	m.relay.mu.Lock()
	m.relay.writes = m.relay.wrote[day]
	m.relay.mu.Unlock()
	m.write("coach")
	m.live(10 * time.Minute)
	if !m.probed[day] {
		t.Errorf("a probe past the spent day's cap doesn't hold later copies that day to invariant 4: %v", m.did)
	}
}

// startElsewhere is a scene's sequence, with the day's writes to spare, and the phones that
// register in it start at homePage.
func startElsewhere(t *testing.T) *sim {
	m := newSim(t, 1)
	m.skew = 0
	m.relay.mu.Lock()
	m.relay.writes = 100_000
	m.relay.mu.Unlock()
	m.startAt = homePage
	return m
}

// owner registers one more of the owner's phones.
func (m *sim) owner() *simPhone {
	m.made++
	return m.register(Identity{Login: ownerID.Login, Name: "Alex", DeviceID: fmt.Sprintf("nOwner%d", m.made)}, "Alex", "")
}

// A guest's phone starts at /home and holds a copy with it, and the app then 404s /home for
// them. The copy without it in their slot works as an off for that phone (rule B): the
// phone that reads it holds no copy.
func TestMailboxSimulatorStartElsewhereRefused(t *testing.T) {
	m := startElsewhere(t)
	g := m.guest()
	m.write("coach")
	m.live(2 * time.Minute)
	m.read(g)
	if h := m.heldOf(g); h.person != m.personOf(g) {
		t.Fatalf("setup: the guest's phone holds %q's copy, want %q's: %v", h.person, m.personOf(g), m.did)
	}
	m.refuseAs(g, "refuses")
	m.write("coach")
	m.live(mailboxPace)
	if kind, off := m.holdsOff(g); !off {
		t.Errorf("the guest's slot holds %q, which leaves the phone a copy, a pace after the app refused /home: %v", kind, m.did)
	}
	m.read(g)
	if h := m.heldOf(g); h.person != "" {
		t.Errorf("the guest's phone holds %q's copy a pace after the app refused /home: %v", h.person, m.did)
	}
}

// A guest's phone holds their copy, made with a script too, and the app then refuses them
// the start page. Only a direct fetch of the copy finds it, and no write follows: the off
// goes within 40 minutes, the copies store's grace and the mailbox's waits after it (rule 8).
func TestMailboxSimulatorARefusalADirectFetchFoundGoesOff(t *testing.T) {
	m := startElsewhere(t)
	m.startAt = "/"
	g := m.guest()
	m.send("coach", g.dev, http.MethodGet, "/app.js", "")
	m.write("coach")
	m.live(2 * time.Minute)
	if !m.current(g) {
		t.Fatalf("setup: the guest's slot doesn't hold their copy: %v", m.did)
	}
	m.refuseAs(g, "refuses")
	rec := m.send("coach", g.dev, http.MethodGet, copyPath, "")
	m.note("%s fetches its copy: %d", g.dev.DeviceID, rec.Code)
	if rec.Code != http.StatusOK || !m.refusalFound(g, m.clock.now()) {
		t.Fatalf("setup: the direct fetch answered %d, found the refusal %v: %v", rec.Code, m.refusalFound(g, m.clock.now()), m.did)
	}
	m.live(40 * time.Minute)
	if kind, off := m.holdsOff(g); !off {
		t.Errorf("the guest's slot holds %q 40 minutes after a direct fetch found the app refusing their start page, with no write since: %v", kind, m.did)
	}
}

// The owner's phone that starts at /home and one that starts at / each took a copy in the
// pace, and the app then 404s /home. Before any write, a third of the owner's phones
// registers, so a copy without /home goes to it. The / phone's slot, held by the pace its
// copy went in, gets the copy without /home within a pace by the removal-due rule alone.
func TestMailboxSimulatorStartElsewhereRemovalReachesHeldSlots(t *testing.T) {
	m := startElsewhere(t)
	h := m.owner()
	m.startAt = "/"
	r := m.owner()
	m.write("coach")
	m.live(2 * time.Minute)
	if !m.current(h) || !m.current(r) {
		t.Fatalf("setup: the owner's slots don't hold their copies: %v", m.did)
	}
	m.refuseAs(h, "refuses")
	m.owner()
	m.live(mailboxPace + 2*time.Minute)
	man, ok := m.open(r)
	if !ok || man.Kind != mailbox.KindCopy || slices.ContainsFunc(man.Entries, func(e mailbox.Entry) bool { return e.Path == homePage }) {
		t.Errorf("the / phone's slot holds %q with /home a pace after the app refused it: %v", man.Kind, m.did)
	}
}

// A guest whose phone starts at /home never opened /, and the app refuses them /. Their
// phone opens / live, as a link in the app's page would, and the copies store records that
// opening alone: their copies go without / and keep /home, so the phone keeps its copy
// past the refusal's 10 minutes' grace.
func TestMailboxSimulatorStartElsewhereTapsARefusedRoot(t *testing.T) {
	m := startElsewhere(t)
	g := m.guest()
	m.write("coach")
	m.live(2 * time.Minute)
	if _, opened := m.asks(m.personOf(g), "/"); opened || !m.current(g) {
		t.Fatalf("setup: the guest opened / (%v), or their slot doesn't hold their copy: %v", opened, m.did)
	}
	root := *g
	root.start = "/"
	m.refuseAs(&root, "refuses")
	if !m.soft {
		t.Fatalf("setup: the app's refusal of / counts for the guest: %v", m.did)
	}
	rec := m.send("coach", g.dev, http.MethodGet, "/", "")
	m.note("%s opens / live: %d", g.dev.DeviceID, rec.Code)
	for range 3 {
		m.write("coach")
		m.live(6 * time.Minute)
	}
	m.read(g)
	if h := m.heldOf(g); h.person != m.personOf(g) || !m.current(g) {
		t.Errorf("the guest's phone holds %q's copy, their slot current %v, 18 minutes after they opened a refused /: %v", h.person, m.current(g), m.did)
	}
}

// The owner's phone opens / live, and a crash loses that opening before the copies store
// saved it. The app then refuses the owner /, which the store counts as never opened, so
// the refusal drops / alone (rule 8), past its grace too. An owner's phone that starts at
// /home then registers, and its slot takes the owner's copy with /home (seed 9109103).
func TestMailboxSimulatorCrashLostRootOpeningThenRefused(t *testing.T) {
	m := startElsewhere(t)
	m.startAt = "/"
	r := m.owner()
	m.restart(false, true)
	if _, opened := m.asks(ownerID.Login, "/"); opened {
		t.Fatalf("setup: the crash kept the owner's opening of /: %v", m.did)
	}
	m.refuseAs(r, "refuses")
	m.write("coach")
	m.live(20 * time.Minute)
	m.startAt = homePage
	h := m.owner()
	m.write("coach")
	m.live(mailboxPace + 2*time.Minute)
	man, ok := m.open(h)
	if !ok || man.Kind != mailbox.KindCopy || !slices.ContainsFunc(man.Entries, func(e mailbox.Entry) bool { return e.Path == homePage }) {
		t.Errorf("the /home phone's slot holds %q without /home a pace after it registered: %v", man.Kind, m.did)
	}
}

// atThreeNames is a scene's sequence with one guest whose phone holds the app, and a copy,
// at three of the node's names.
func atThreeNames(t *testing.T) (*sim, *simPhone) {
	m := newSim(t, 1)
	m.skew = 0
	m.relay.mu.Lock()
	m.relay.writes = 100_000
	m.relay.mu.Unlock()
	g := m.guest()
	for range 2 {
		m.write("coach")
		m.live(20 * time.Minute)
		for n := len(m.names); len(m.names) == n; {
			m.rename() // to a name the node never had
		}
		m.newKey(g)
	}
	m.write("coach")
	m.live(20 * time.Minute)
	return m, g
}

// landedFor is the revocations of kind that landed for p's device from the put at index from.
func (m *sim) landedFor(p *simPhone, kind string, from int) []simPut {
	var landed []simPut
	for _, w := range m.puts[from:] {
		if w.who == p.dev.DeviceID && w.kind == kind && w.landed() {
			landed = append(landed, w)
		}
	}
	return landed
}

// A guest's phone holds the app at three of the node's names when the guest is removed,
// while the relay answers busy (seed 2000305). Each slot's removal goes again after
// mailboxRetry and lands then, past the change's minute: the three are the change's, and
// the cost property counts none of them. A second landing in a slot after the same change
// still counts, so a connector that resent each would break it, a start between or not.
func TestMailboxSimulatorCostCountsFromAChangesFirstLandings(t *testing.T) {
	m, g := atThreeNames(t)
	m.setRelay("busy")
	m.drop(g)
	m.live(2 * time.Minute)
	m.setRelay("")
	puts := len(m.puts)
	m.live(mailboxRetry + time.Minute)
	landed := m.landedFor(g, mailbox.KindRemoved, puts)
	if len(landed) != 3 {
		t.Fatalf("setup: %d removals landed after the busy wait, want one in each of the three slots: %v", len(landed), m.did)
	}
	now, dev := m.clock.now().Add(m.back), g.dev.DeviceID
	if n := m.took(now)[dev]; n != 0 {
		t.Errorf("the cost property counts %d of the removal's first landings, want none", n)
	}
	puts, restarts := len(m.puts), len(m.restarts)
	for _, start := range []bool{false, true} {
		if start {
			m.restarts = append(m.restarts, simRestart{at: m.relayNow(), puts: len(m.puts), from: -1})
		}
		for _, w := range landed {
			w.clock = m.clock.now()
			m.puts = append(m.puts, w)
		}
		if n := m.took(now)[dev]; n != 3 {
			t.Errorf("the cost property counts %d of three second landings after one change, a start that forgets between %v, want 3", n, start)
		}
		m.puts, m.restarts = m.puts[:puts], m.restarts[:restarts]
	}
	m.live(time.Hour)
}

// Keep Warm keeps guests none, so the guest's three slots take off, and a minute later the
// guest is removed while the relay answers busy. Each slot's removal is that change's first
// landing, past an hour after the off's change, and the cost property counts none: the
// off's landings are the earlier change's.
func TestMailboxSimulatorCostCreditsEachChangeItsOwnLandings(t *testing.T) {
	m, g := atThreeNames(t)
	puts := len(m.puts)
	m.setKeepWarm(keepWarmOwner)
	m.scan()
	m.live(time.Minute)
	if offs := m.landedFor(g, mailbox.KindOff, puts); len(offs) != 3 {
		t.Fatalf("setup: %d offs landed, want one in each of the three slots: %v", len(offs), m.did)
	}
	m.setRelay("busy")
	m.drop(g)
	m.scan()
	m.live(65 * time.Minute)
	m.setRelay("")
	puts = len(m.puts)
	m.live(mailboxRetry + time.Minute)
	if removals := m.landedFor(g, mailbox.KindRemoved, puts); len(removals) != 3 {
		t.Fatalf("setup: %d removals landed after the busy wait, want one in each of the three slots: %v", len(removals), m.did)
	}
	m.live(time.Hour)
}

// The guest is removed while mailbox.json can't be saved, so each of the three slots'
// removals lands and stays in memory alone. A clean stop starts from the last save, which
// holds a copy in each slot, and after a sleep past the change's hour the first round sends
// each removal again, as the redesign doc's failure table has it (seed 3530250):
// the cost property counts none of the three. A second landing in a slot after the start
// still counts. A crash in place of the clean stop marks the person's openings unseen,
// which the cost property takes for a change of its own.
func TestMailboxSimulatorCostExcusesAStartsResends(t *testing.T) {
	m, g := atThreeNames(t)
	m.disk("mailbox.json")
	puts := len(m.puts)
	m.drop(g)
	m.live(2 * time.Minute)
	if n := len(m.landedFor(g, mailbox.KindRemoved, puts)); n != 3 {
		t.Fatalf("setup: %d removals landed before the start, want one in each of the three slots: %v", n, m.did)
	}
	m.restart(false, false)
	m.note("sleep")
	m.sleep(2 * time.Hour)
	puts = len(m.puts)
	m.live(5 * time.Minute)
	landed := m.landedFor(g, mailbox.KindRemoved, puts)
	if len(landed) != 3 {
		t.Fatalf("setup: %d removals went again after the start, want one in each of the three slots: %v", len(landed), m.did)
	}
	now, dev := m.clock.now().Add(m.back), g.dev.DeviceID
	if n := m.took(now)[dev]; n != 0 {
		t.Errorf("the cost property counts %d of the start's resends, want none", n)
	}
	puts = len(m.puts)
	for _, w := range landed {
		w.clock = m.clock.now()
		m.puts = append(m.puts, w)
	}
	if n := m.took(now)[dev]; n != 3 {
		t.Errorf("the cost property counts %d of three second landings after the start, want 3", n)
	}
	m.puts = m.puts[:puts]
	m.live(time.Hour)
}

// mailbox.json starts failing while no file exists, as after a start without it, so the next
// start has no save to read and starts over as Rebuilding: it notes no resends.
func TestMailboxSimulatorCostNotesNoResendsWithoutASave(t *testing.T) {
	m, g := atThreeNames(t)
	m.restart(true, true)
	m.disk("mailbox.json")
	if m.failing["mailbox.json"] != nil {
		t.Fatalf("setup: mailbox.json was there as it began failing: %v", m.did)
	}
	m.live(20 * time.Minute)
	puts := len(m.puts)
	m.drop(g)
	m.live(2 * time.Minute)
	if len(m.landedFor(g, mailbox.KindRemoved, puts)) == 0 {
		t.Fatalf("setup: no removal landed before the start: %v", m.did)
	}
	m.restart(false, false)
	if r := m.restarts[len(m.restarts)-1].resends; len(r) != 0 {
		t.Errorf("a start with no save to read noted resends %v, want none", r)
	}
}

// A whole-folder restore within a refusal's grace starts the connector's grace over only
// when the restored copies store holds no date for the refusal. The app refuses a guest's
// start page after the backup taken at another guest's removal, and a build finds the
// refusal. Restored from that backup, the store holds no refusal, so the grace starts over
// at the connector's first build after the restart (seed 8000311). A write past the first
// grace's end has a round go for a third guest while the second runs, the guest's slot keeps
// its copy, and its off lands once the second grace ends. Restored from a backup taken after
// the build found the refusal, the store holds its date, so the app's clock keeps it too, and
// the off that a write past that grace brings lands while the app keeps the guest no copy. No
// invariant trips on the way.
func TestMailboxSimulatorRestoreStartsTheRefusalOver(t *testing.T) {
	const grace = 10 * time.Minute // the copies store's refusal grace
	t.Run("the backup before the refusal", func(t *testing.T) {
		m := newSim(t, 1)
		m.skew = 0
		m.relay.mu.Lock()
		m.relay.writes = 100_000
		m.relay.mu.Unlock()
		m.startAt = "/"
		g, h, k := m.guest(), m.guest(), m.guest()
		m.write("coach")
		m.live(2 * time.Minute)
		for _, p := range []*simPhone{g, h, k} {
			if man, ok := m.peek(p); !ok || man.Kind != mailbox.KindCopy {
				t.Fatalf("setup: %s's slot holds %q, want a copy: %v", p.dev.DeviceID, man.Kind, m.did)
			}
		}
		m.drop(h)
		m.live(mailboxPace)
		if man, ok := m.peek(h); !ok || man.Kind != mailbox.KindRemoved {
			t.Fatalf("setup: the removed guest's slot holds %q, want removed: %v", man.Kind, m.did)
		}
		m.refuseAs(g, "refuses")
		m.write("coach")
		m.live(2 * time.Minute)
		a, person := m.apps["coach"], m.personOf(g)
		a.mu.Lock()
		began := a.refusedAt[person]
		a.mu.Unlock()
		if began.IsZero() {
			t.Fatalf("setup: no build found the refusal: %v", m.did)
		}
		m.live(6 * time.Minute)
		m.restoreFolder()
		if m.backup != nil || m.foundNone(person) {
			t.Fatalf("setup: the folder wasn't restored, or the app keeps the guest no copy within the grace: %v", m.did)
		}
		m.live(began.Add(grace + 3*time.Minute).Sub(m.clock.now()))
		puts := len(m.puts)
		m.write("coach")
		m.live(2 * time.Minute)
		if !slices.ContainsFunc(m.puts[puts:], func(w simPut) bool { return w.who == k.dev.DeviceID && w.kind == mailbox.KindCopy && w.landed() }) {
			t.Fatalf("setup: no copy landed for the third guest after the write: %v", m.did)
		}
		if kind, off := m.holdsOff(g); off {
			t.Errorf("the guest's slot holds %q within the grace that starts over after the restore: %v", kind, m.did)
		}
		m.live(2 * mailboxPace)
		if kind, off := m.holdsOff(g); !off {
			t.Errorf("the guest's slot holds %q, which leaves the phone a copy, two paces after the write past the first grace: %v", kind, m.did)
		}
		m.settle()
	})
	t.Run("the backup after a build found the refusal", func(t *testing.T) {
		m := newSim(t, 1)
		m.skew = 0
		m.relay.mu.Lock()
		m.relay.writes = 100_000
		m.relay.mu.Unlock()
		m.startAt = "/"
		g, h := m.guest(), m.guest()
		// With homePage answering, every build within the grace makes a copy, so only a write brings the next.
		m.send("coach", g.dev, http.MethodGet, homePage, "")
		m.write("coach")
		m.live(2 * time.Minute)
		for _, p := range []*simPhone{g, h} {
			if man, ok := m.peek(p); !ok || man.Kind != mailbox.KindCopy {
				t.Fatalf("setup: %s's slot holds %q, want a copy: %v", p.dev.DeviceID, man.Kind, m.did)
			}
		}
		m.refuseAs(g, "refuses")
		m.write("coach")
		m.live(2 * time.Minute)
		a, person := m.apps["coach"], m.personOf(g)
		a.mu.Lock()
		began := a.refusedAt[person]
		a.mu.Unlock()
		if began.IsZero() {
			t.Fatalf("setup: no build found the refusal: %v", m.did)
		}
		m.drop(h)
		m.live(2 * time.Minute)
		if man, ok := m.peek(h); !ok || man.Kind != mailbox.KindRemoved {
			t.Fatalf("setup: the removed guest's slot holds %q, want removed: %v", man.Kind, m.did)
		}
		m.restoreFolder()
		if m.backup != nil || m.foundNone(person) {
			t.Fatalf("setup: the folder wasn't restored, or the app keeps the guest no copy within the grace: %v", m.did)
		}
		a.mu.Lock()
		kept := a.refusedAt[person]
		a.mu.Unlock()
		if !kept.Equal(began) {
			t.Errorf("the app's clock for the refusal reads %v after the restore, want %v, the date the restored copies store holds: %v", kept, began, m.did)
		}
		m.live(began.Add(grace + time.Minute).Sub(m.clock.now()))
		puts := len(m.puts)
		m.write("coach")
		for range 10 {
			if len(m.landedFor(g, mailbox.KindOff, puts)) > 0 {
				break
			}
			m.live(time.Minute)
		}
		if offs := m.landedFor(g, mailbox.KindOff, puts); len(offs) == 0 || !m.foundNone(person) {
			t.Errorf("%d offs landed for the guest, and the app keeps them no copy %v, ten minutes after the write past the grace the restored copies store ages from %v: %v", len(offs), m.foundNone(person), began.Format("15:04:05"), m.did)
		}
		m.settle()
	})
}

// A whole-folder restore from a backup taken before a build found the app's no-store answer
// leaves the copies store keeping the person a copy that lands, and no-store has no date to
// age from, so no off is owed after it (the redesign doc's restore residual, seed 9731235).
// The owner's build finds no-store while the relay is down, so the off can't land. The node
// is renamed, which leaves the owner's slot under a name that takes no build, the app
// answers again and the folder is restored: the slot keeps its copy and no invariant trips.
// A second owner phone at the node's new name then brings a build as the owner, the app
// answers it no-store, and the off owed then goes to both slots, the old name's included.
func TestMailboxSimulatorRestoreFromBeforeANoStoreOwesNoOff(t *testing.T) {
	m := newSim(t, 1)
	m.skew = 0
	m.relay.mu.Lock()
	m.relay.writes = 100_000
	m.relay.mu.Unlock()
	m.startAt = "/"
	a, h := m.owner(), m.guest()
	m.write("coach")
	m.live(2 * time.Minute)
	for _, p := range []*simPhone{a, h} {
		if man, ok := m.peek(p); !ok || man.Kind != mailbox.KindCopy {
			t.Fatalf("setup: %s's slot holds %q, want a copy: %v", p.dev.DeviceID, man.Kind, m.did)
		}
	}
	m.drop(h)
	m.live(mailboxPace)
	if man, ok := m.peek(h); !ok || man.Kind != mailbox.KindRemoved {
		t.Fatalf("setup: the removed guest's slot holds %q, want removed: %v", man.Kind, m.did)
	}
	person := m.personOf(a)
	m.refuseAs(a, "answers no-store to")
	m.setRelay("down")
	m.write("coach")
	m.live(2 * time.Minute)
	if !m.foundNone(person) {
		t.Fatalf("setup: no build found the no-store: %v", m.did)
	}
	m.rename()
	m.refuseAs(nil, "answers")
	m.restoreFolder()
	if m.backup != nil {
		t.Fatalf("setup: the folder wasn't restored: %v", m.did)
	}
	m.setRelay("")
	m.live(time.Hour)
	if kind, off := m.holdsOff(a); off || m.foundNone(person) {
		t.Errorf("the owner's slot holds %q, and the app keeps them no copy %v, an hour after a restore from before the no-store: %v", kind, m.foundNone(person), m.did)
	}
	b := m.owner()
	m.write("coach")
	m.live(2 * time.Minute)
	m.refuseAs(b, "answers no-store to")
	m.write("coach")
	m.live(2 * mailboxPace)
	for _, p := range []*simPhone{a, b} {
		if kind, off := m.holdsOff(p); !off {
			t.Errorf("%s's slot holds %q two paces after a build at the node's new name found the no-store: %v", p.dev.DeviceID, kind, m.did)
		}
	}
	m.settle()
}

// The app refuses a guest's start page after the backup taken at another guest's removal,
// the copies store's grace ends and the guest's off lands. The state folder is then restored
// from that backup, so the restored ledger says the slot holds the copy and the restored
// copies store holds no refusal (the redesign doc's Accepted residuals). The restart's first
// round builds every person's copy, since the start's poke, as the daemon's load pokes,
// comes after every build the new start knows of, and the guest's off lands again within 46
// minutes of that first refusing build, rule 8's worst case on an unloaded link, with no write or restart past
// either grace: once a grace has passed with the copy standing, the copies store holds the
// guest's job due (see copies.Store.RefusalDue) until a build ends the copy. Each case takes
// its own road there:
//   - a page changed: a write between the backup and the restore changed homePage, so the
//     build makes a copy from the start page's last answer and homePage's new one. Its sum
//     differs from the slot's, and the guest's own copy goes again over the landed off.
//   - no page changed: a clean restart, not a write, brings the build that finds the
//     refusal before the restore, so homePage answers the build as it did the backup's.
//     The build makes a copy from the same answers, its sum matches the slot's, and
//     nothing goes, so the phone keeps the off.
//   - only the start page: no other page is recorded, so within the grace no path answers
//     and the build fails. The job's failure wait (5 minutes doubling to 30 at most) brings
//     the first build past rule 8's 10 minutes.
//
// Where homePage answers, a build within the grace makes a copy and no failure wait
// follows, so the build that ends the copy comes at the job's pace once the grace has passed.
func TestMailboxSimulatorRestoreSendsTheRefusedCopyAgain(t *testing.T) {
	for _, tc := range []struct {
		name          string
		home, changed bool // homePage is recorded, and a write changes it between the backup and the restore
	}{
		{"a page changed", true, true},
		{"no page changed", true, false},
		{"only the start page", false, false},
	} {
		t.Run(tc.name, func(t *testing.T) {
			m := newSim(t, 1)
			m.skew = 0
			m.relay.mu.Lock()
			m.relay.writes = 100_000
			m.relay.mu.Unlock()
			m.startAt = "/"
			g, h, k := m.guest(), m.guest(), m.guest()
			if tc.home {
				// homePage counts the app's writes, as / does, but the app never refuses it.
				m.send("coach", g.dev, http.MethodGet, homePage, "")
			}
			m.write("coach")
			m.live(2 * time.Minute)
			for _, p := range []*simPhone{g, h, k} {
				if man, ok := m.peek(p); !ok || man.Kind != mailbox.KindCopy {
					t.Fatalf("setup: %s's slot holds %q, want a copy: %v", p.dev.DeviceID, man.Kind, m.did)
				}
			}
			m.drop(h)
			m.live(mailboxPace)
			if man, ok := m.peek(h); !ok || man.Kind != mailbox.KindRemoved {
				t.Fatalf("setup: the removed guest's slot holds %q, want removed: %v", man.Kind, m.did)
			}
			b := m.backup
			m.refuseAs(g, "refuses")
			person := m.personOf(g)
			switch {
			case tc.home && !tc.changed:
				m.restart(false, false)
			default:
				m.write("coach")
			}
			for range 60 {
				if _, off := m.holdsOff(g); off {
					break
				}
				m.live(time.Minute)
			}
			if kind, off := m.holdsOff(g); !off || !m.foundNone(person) {
				t.Fatalf("setup: the guest's slot holds %q, and the app keeps them no copy %v, an hour after the refusal: %v", kind, m.foundNone(person), m.did)
			}
			var backed mailbox.Record
			if data, err := os.ReadFile(filepath.Join(b.dir, "mailbox.json")); err != nil || json.Unmarshal(data, &backed) != nil {
				t.Fatalf("setup: reading the backup's ledger: %v", err)
			}
			slot := slotOf(m.t, g.device)
			if s := backed.Slots[slot]; s.Kind != mailbox.KindCopy || s.Sum == "" {
				t.Fatalf("setup: the backup's ledger has the guest's slot hold %q with sum %q, want a copy it confirmed", s.Kind, s.Sum)
			}
			restored := m.clock.now()
			m.restoreFolder()
			if m.backup != nil || m.foundNone(person) {
				t.Fatalf("setup: the folder wasn't restored, or the app still keeps the guest no copy: %v", m.did)
			}
			puts := len(m.puts)
			m.live(10 * time.Minute)
			copies := m.landedFor(g, mailbox.KindCopy, puts)
			if tc.changed && len(copies) == 0 || !tc.changed && len(copies) > 0 {
				t.Fatalf("%d copies landed in the guest's slot in the ten minutes after the restore, want them again %v: %v", len(copies), tc.changed, m.did)
			}
			if tc.home && !tc.changed {
				// The road: a build since the restore made a copy that names the very bodies the
				// restored slot does, and the slot keeps the sum it was restored with, which a copy
				// written ahead would have cleared.
				man, rec := m.d.node("coach").copies.Saved(person), m.d.pilot.box.ledger.Read()
				if man == nil || man.Made.Before(restored.UTC().Truncate(time.Second)) {
					t.Fatalf("no build since the restore made the guest's copy: %v", m.did)
				}
				var bodies []string
				for _, e := range man.Entries {
					bodies = append(bodies, e.Body)
				}
				bodies = slices.Compact(slices.Sorted(slices.Values(bodies)))
				if s := rec.Slots[slot]; s.Sum != backed.Slots[slot].Sum || !slices.Equal(bodies, slices.Sorted(slices.Values(s.Bodies))) {
					t.Errorf("the copy built since the restore names bodies %v, and the slot holds %v with sum %q, want the restored slot's, with sum %q: %v", bodies, s.Bodies, s.Sum, backed.Slots[slot].Sum, m.did)
				}
			}
			a := m.apps["coach"]
			a.mu.Lock()
			began := a.refusedAt[person]
			a.mu.Unlock()
			if began.IsZero() {
				t.Fatalf("setup: no build since the restore found the refusal: %v", m.did)
			}
			for m.clock.now().Before(began.Add(50 * time.Minute)) {
				if _, off := m.holdsOff(g); off && len(m.landedFor(g, mailbox.KindOff, puts)) > 0 {
					break
				}
				m.live(time.Minute)
			}
			if offs := m.landedFor(g, mailbox.KindOff, puts); len(offs) == 0 || offs[0].clock.Sub(began) > 46*time.Minute {
				t.Errorf("the guest's off landed again %v, want within 46 minutes of the first refusing build after the restore at %v: %v", offs, began.Format("15:04:05"), m.did)
			}
			m.settle()
		})
	}
}

// A guest's copy lands, and Keep Warm leaves guests out while the relay fails, so the off
// the guest is owed waits: Keep Warm owner-only with the relay busy (seed 3003487), or off
// with the relay down and push.json lost, so the slot isn't live (seed 3004053). Keep Warm
// goes back to everyone and the guest opens / before the relay answers again, or the relay
// then stores the off but loses the answer, so the off goes again. The copies store keeps the
// guest nothing until a build, so the keep's off still lands, and the map check takes each
// of its PUTs for the keep's, not the map's.
func TestMailboxSimulatorKeepOffLandsAfterKeepWarmReturns(t *testing.T) {
	for _, tc := range []struct {
		name, keep, mode string
		lose             bool          // push.json
		losing           time.Duration // the relay stores but loses its answers, from the opening
	}{
		{"owner-only, relay busy", keepWarmOwner, "busy", false, 0},
		{"off, relay down, push.json lost", keepWarmOff, "down", true, 0},
		{"owner-only, relay busy, then losing answers", keepWarmOwner, "busy", false, mailboxRetry + time.Minute},
	} {
		t.Run(tc.name, func(t *testing.T) {
			m := newSim(t, 1)
			m.skew = 0
			m.relay.mu.Lock()
			m.relay.writes = 100_000
			m.relay.mu.Unlock()
			m.startAt = "/"
			g := m.guest()
			m.write("coach")
			m.live(2 * time.Minute)
			if man, ok := m.peek(g); !ok || man.Kind != mailbox.KindCopy {
				t.Fatalf("setup: the guest's slot holds %q, want a copy: %v", man.Kind, m.did)
			}
			m.setRelay(tc.mode)
			if tc.lose {
				m.losePush()
			}
			m.setKeepWarm(tc.keep)
			m.setKeepWarm(keepWarmEveryone)
			m.opens(g)
			if !m.keepsNone(g) || tc.lose == holdsKey(m.d.pilot.reg.All(), g.key) {
				t.Fatalf("setup: the app keeps the guest a copy after they opened / with Keep Warm everyone, before any build, or their registration is %v: %v", !tc.lose, m.did)
			}
			puts := len(m.puts)
			if tc.losing > 0 {
				m.setRelay("lose")
				m.live(tc.losing)
			}
			m.setRelay("")
			m.live(mailboxRetry + time.Minute)
			if len(m.landedFor(g, mailbox.KindOff, puts)) == 0 {
				t.Fatalf("setup: the keep's off never landed once the relay answered: %v", m.did)
			}
			m.tmu.Lock()
			_, noted := m.keepOffs[slotName(g.device)]
			m.tmu.Unlock()
			if noted {
				t.Errorf("the keep's off stays noted after it landed, so it would excuse a later off: %v", m.did)
			}
		})
	}
}

// Keep Warm leaves a guest out, so Keep's sweep deletes their copy and the keep's off lands
// (seed 9108365). Keep Warm goes back to everyone and the guest opens /, which is no build:
// the copies store keeps them none (Store.Keeps) until a build as them asks for / again.
// mailbox.json has failed to save since the guest's copy landed, so a restart then starts
// from that older save, whose slot may hold the copy, and desire sends the off again, as the
// store keeps the person none: the map check takes it for that, not the map's.
func TestMailboxSimulatorKeepSweepKeepsNoneUntilABuild(t *testing.T) {
	for _, crash := range []bool{false, true} {
		t.Run(fmt.Sprintf("crash %v", crash), func(t *testing.T) {
			m := newSim(t, 1)
			m.skew = 0
			m.relay.mu.Lock()
			m.relay.writes = 100_000
			m.relay.mu.Unlock()
			m.startAt = "/"
			g := m.guest()
			m.write("coach")
			m.live(2 * time.Minute)
			if man, ok := m.peek(g); !ok || man.Kind != mailbox.KindCopy {
				t.Fatalf("setup: the guest's slot holds %q, want a copy: %v", man.Kind, m.did)
			}
			m.disk("mailbox.json")
			puts := len(m.puts)
			m.setKeepWarm(keepWarmOwner)
			if len(m.landedFor(g, mailbox.KindOff, puts)) == 0 {
				t.Fatalf("setup: the keep's off never landed: %v", m.did)
			}
			m.setKeepWarm(keepWarmEveryone)
			m.opens(g)
			if !m.keepsNone(g) {
				t.Fatalf("the app keeps the guest a copy after Keep's sweep deleted theirs and they opened /, before any build: %v", m.did)
			}
			m.restart(false, crash)
			m.disk("mailbox.json")
			m.live(mailboxRetry + simTick)
		})
	}
}

// An owner's phone opens forty new scripts on a slow link, each body taking 110 s, and the
// app is written to: the owner's copy fills six rounds back to back, each cut by the cap
// between two of its bodies, and its manifest goes in the round after. The guest's copy, stale from the same write before
// the first of them began, waits behind the owner's by send's order, owners ahead of guests,
// and goes in the round after the owner's manifest. The judges hold the guest's wait to the
// rounds the link had no room for it in, wherever the pace boundaries fall (see warmUps).
func TestMailboxSimulatorGuestWaitsOutAnOwnersCappedRounds(t *testing.T) {
	for _, warm := range warmUps {
		t.Run(warm.String(), func(t *testing.T) { guestWaitsOutAnOwnersCappedRounds(t, warm) })
	}
}

func guestWaitsOutAnOwnersCappedRounds(t *testing.T, warm time.Duration) {
	m, o, g, from := ownersCappedRounds(t, false, warm)
	m.live(3 * time.Hour)
	// The rounds before the guest's manifest that the cap cut between two bodies.
	capped, at := 0, slices.IndexFunc(m.puts[from:], func(w simPut) bool { return w.who == g.dev.DeviceID })
	for _, r := range m.timed {
		if r.first >= from && (at < 0 || r.last <= from+at) && m.cutBetween(r) {
			capped++
		}
	}
	if capped < 6 {
		t.Fatalf("setup: %d rounds the cap cut between two bodies before the guest's manifest, want 6: %v", capped, m.did)
	}
	if len(m.landedFor(g, mailbox.KindCopy, from)) == 0 || len(m.landedFor(o, mailbox.KindCopy, from)) == 0 {
		t.Fatalf("setup: the owner's and the guest's copies didn't both land: %v", m.did)
	}
}

// The guest of TestMailboxSimulatorGuestWaitsOutAnOwnersCappedRounds has opened forty scripts
// of its own too: its copy's bodies fill seven more rounds after the owner's manifest, all
// but the last cut at roundTimeout. At a warm-up of 20 minutes the last starts on a pace's
// last tick and lands the copy behind the rest of them, past the pace's end (saturated's
// (iv)). At 28 and 32 a capped round holds the owner's last bodies, its manifest and one of
// the guest's own bodies, with no move, so the chain runs on through the owner's manifest.
func TestMailboxSimulatorGuestWaitsOutItsOwnCappedRounds(t *testing.T) {
	for _, warm := range warmUps {
		t.Run(warm.String(), func(t *testing.T) { guestWaitsOutItsOwnCappedRounds(t, warm) })
	}
}

func guestWaitsOutItsOwnCappedRounds(t *testing.T, warm time.Duration) {
	m, o, g, from := ownersCappedRounds(t, true, warm)
	m.live(4 * time.Hour)
	owner, guest := m.landedFor(o, mailbox.KindCopy, from), m.landedFor(g, mailbox.KindCopy, from)
	if len(owner) == 0 || len(guest) == 0 || guest[0].end.Sub(owner[0].end) < 6*roundTimeout {
		t.Fatalf("setup: the guest's copy didn't land six rounds after the owner's: %v", m.did)
	}
}

// The guest of TestMailboxSimulatorGuestWaitsOutAnOwnersCappedRounds is removed between two
// of the owner's capped rounds. Send ranks a removal ahead of every copy, so it goes first in
// the next round, ahead of the owner's bodies, which go on behind it. The judges of removals
// read no span of saturated's.
func TestMailboxSimulatorGuestRemovedInAnOwnersCappedRounds(t *testing.T) {
	for _, warm := range warmUps {
		t.Run(warm.String(), func(t *testing.T) { guestRemovedInAnOwnersCappedRounds(t, warm) })
	}
}

func guestRemovedInAnOwnersCappedRounds(t *testing.T, warm time.Duration) {
	m, o, g, from := ownersCappedRounds(t, false, warm)
	m.live(25 * time.Minute)
	at := len(m.puts)
	if at == from || slices.ContainsFunc(m.puts[from:], func(w simPut) bool { return w.kind != "body" }) {
		t.Fatalf("setup: the owner's bodies alone went before the removal: %v", m.did)
	}
	m.drop(g)
	m.live(3 * time.Hour)
	i := slices.IndexFunc(m.timed, func(r simRound) bool { return r.first >= at })
	if i < 0 || m.timed[i].first == m.timed[i].last || m.puts[m.timed[i].first].who != g.dev.DeviceID || m.puts[m.timed[i].first].kind != mailbox.KindRemoved || !m.puts[m.timed[i].first].landed() {
		t.Errorf("the round after the removal didn't open on the guest's removal: %v", m.did)
	}
	if len(m.landedFor(o, mailbox.KindCopy, at)) == 0 {
		t.Errorf("the owner's copy didn't land after the removal: %v", m.did)
	}
	m.settle()
}

// warmUps are the waits after the first write the capped-rounds scenes run at, four minutes
// apart, 5, 9, 13, 2 and 6 minutes into a pace, so the pace's start falls at different
// places in their rounds. At 28 and 32 round 8 ends on the cap with no move, holding the
// owner's manifest.
var warmUps = []time.Duration{20 * time.Minute, 24 * time.Minute, 28 * time.Minute, 32 * time.Minute, 36 * time.Minute}

// ownersCappedRounds is those scenes' setup: the owner's phone and the guest's hold copies
// warm after the app's first write, and the owner's has opened forty scripts the app has yet
// to be written with, and the guest's forty more if own, each body taking 110 s, from
// len(m.puts) on.
func ownersCappedRounds(t *testing.T, own bool, warm time.Duration) (m *sim, o, g *simPhone, from int) {
	m = newSim(t, 1)
	m.skew = 0
	m.relay.mu.Lock()
	m.relay.writes = 100_000
	m.relay.mu.Unlock()
	m.startAt = "/"
	m.made++
	o = m.register(Identity{Login: ownerID.Login, Name: "Alex", DeviceID: fmt.Sprintf("nOwner%d", m.made)}, "Alex", "")
	g = m.guest()
	m.write("coach")
	m.live(warm)
	for _, p := range []*simPhone{o, g} {
		if man, ok := m.peek(p); !ok || man.Kind != mailbox.KindCopy {
			t.Fatalf("setup: %s's slot holds %q, want a copy: %v", p.dev.DeviceID, man.Kind, m.did)
		}
	}
	m.slow = 110 * time.Second
	const scripts = 40
	m.opened(o, scripts)
	if own {
		m.opened(g, scripts)
	}
	from = len(m.puts)
	m.write("coach")
	return m, o, g, from
}

// Keep Warm leaves a guest out, so Keep's sweep deletes their copy, then goes back to
// everyone. The guest opens / and the app is written to: the copies store holds a member who
// opened it lately with no copy, so the next rounds build them one, which their slot holds,
// and the judges' excuse for a store that dropped them (see reopened) ends with the first
// round begun after the opening.
func TestMailboxSimulatorKeepSweepThenAnOpeningBuildsAgain(t *testing.T) {
	m := newSim(t, 1)
	m.skew = 0
	m.relay.mu.Lock()
	m.relay.writes = 100_000
	m.relay.mu.Unlock()
	m.startAt = "/"
	g := m.guest()
	m.write("coach")
	m.live(2 * time.Minute)
	if man, ok := m.peek(g); !ok || man.Kind != mailbox.KindCopy {
		t.Fatalf("setup: the guest's slot holds %q, want a copy: %v", man.Kind, m.did)
	}
	m.setKeepWarm(keepWarmOwner)
	m.setKeepWarm(keepWarmEveryone)
	m.opens(g)
	m.write("coach")
	m.live(3 * time.Hour)
	if man, ok := m.peek(g); !ok || man.Kind != mailbox.KindCopy {
		t.Errorf("the guest's slot holds %q 3 hours after they opened the app again with Keep Warm everyone, want a copy: %v", man.Kind, m.did)
	}
}

// A guest's copy falls due in a pace's last minutes, and the round's turn for it comes
// with the relay's clock still in the plan's pace, so it goes in that round: only a turn
// in another pace moves a copy to the next round (boxRound.send's pace check), which judgePlan holds
// the product to.
func TestMailboxSimulatorCopyDueAtAPacesEndGoesInItsRound(t *testing.T) {
	m := newSim(t, 1)
	m.skew = 0
	m.relay.mu.Lock()
	m.relay.writes = 100_000
	m.relay.mu.Unlock()
	m.startAt = "/"
	g := m.guest()
	m.write("coach")
	m.live(2 * time.Minute)
	if man, ok := m.peek(g); !ok || man.Kind != mailbox.KindCopy {
		t.Fatalf("setup: the guest's slot holds %q, want a copy: %v", man.Kind, m.did)
	}
	// The next pace, so the device's own pace has ended, to its last three ticks: the write's
	// round comes a tick later, in the pace's last two minutes.
	end := m.relayNow().Truncate(mailboxPace).Add(2 * mailboxPace)
	for m.relayNow().Before(end.Add(-3 * simTick)) {
		m.live(simTick)
	}
	puts := len(m.puts)
	m.write("coach")
	m.live(simTick)
	if !m.relayNow().Before(end) {
		t.Fatalf("setup: the write's round ran past the pace's end: %v", m.did)
	}
	m.live(3 * simTick)
	if len(m.landedFor(g, mailbox.KindCopy, puts)) == 0 {
		t.Fatalf("setup: no copy of the write landed at the guest's slot: %v", m.did)
	}
}

// The copy due at a pace's end, as above, with the connector started again cleanly just
// before the write: the write's round is the first since the start, so its plan reads the
// computer's clock standing in for the relay's (relayNowLocked), and the copy's turn, on
// the reading the index's answer dated, is in the plan's pace, so it goes in that round,
// which judgePlan holds the product to.
func TestMailboxSimulatorCopyDueAtAPacesEndGoesInTheRoundAfterAStart(t *testing.T) {
	m := newSim(t, 1)
	m.skew = 0
	m.relay.mu.Lock()
	m.relay.writes = 100_000
	m.relay.mu.Unlock()
	m.startAt = "/"
	g := m.guest()
	m.write("coach")
	m.live(2 * time.Minute)
	if man, ok := m.peek(g); !ok || man.Kind != mailbox.KindCopy {
		t.Fatalf("setup: the guest's slot holds %q, want a copy: %v", man.Kind, m.did)
	}
	end := m.relayNow().Truncate(mailboxPace).Add(2 * mailboxPace)
	for m.relayNow().Before(end.Add(-2 * simTick)) {
		m.live(simTick)
	}
	m.restart(false, false)
	puts := len(m.puts)
	m.write("coach")
	m.live(simTick)
	if !m.plan.indexed || m.plan.reading.dated {
		t.Fatalf("setup: the write's round sent no index on an undated plan (indexed %v, dated %v): %v", m.plan.indexed, m.plan.reading.dated, m.did)
	}
	if !m.relayNow().Before(end) {
		t.Fatalf("setup: the write's round ran past the pace's end: %v", m.did)
	}
	m.live(3 * simTick)
	if len(m.landedFor(g, mailbox.KindCopy, puts)) == 0 {
		t.Fatalf("setup: no copy of the write landed at the guest's slot: %v", m.did)
	}
}

// requestTTL is internal/copies' own: the copies store keeps a member's copy a second short
// of it after their last opening, and none a second past it.
func TestMailboxSimulatorRequestTTLIsTheCopiesStores(t *testing.T) {
	dir := t.TempDir()
	s := openCopies(stateRoot(t, dir), dir, "coach")
	t.Cleanup(func() { s.Delete() })
	opened := time.Date(2026, 9, 28, 19, 0, 0, 0, time.UTC)
	now := opened
	s.Now = func() time.Time { return now }
	s.Opened(t.Context(), "alex@example.com")
	fetch := func(context.Context, string, string, string) (*http.Response, error) {
		rec := httptest.NewRecorder()
		rec.Header().Set("Content-Type", "text/html")
		rec.WriteString("<p>Coach</p>")
		return rec.Result(), nil
	}
	if man, err := s.Build(t.Context(), "alex@example.com", "coach.example.ts.net", nil, fetch); man == nil || err != nil {
		t.Fatalf("setup: the build made no copy: %v", err)
	}
	for _, at := range []time.Duration{requestTTL - time.Second, requestTTL + time.Second} {
		now = opened.Add(at)
		if kept := s.Saved("alex@example.com") != nil; kept != (at < requestTTL) {
			t.Errorf("the store keeps a copy %v after the last opening: %v, want %v", at, kept, at < requestTTL)
		}
	}
}

// Keep Warm leaves a guest out, so their slot's off goes, and the relay breaks its
// connection: no answer, so the slot waits mailboxRetry. The connector then starts again
// cleanly, with nothing lost, and openMailbox's waits begin empty, so the off goes at the
// first round after the start, which answered judges (see noAnswer).
func TestMailboxSimulatorCutOffGoesAtTheFirstRoundAfterAStart(t *testing.T) {
	m := newSim(t, 1)
	m.skew = 0
	m.relay.mu.Lock()
	m.relay.writes = 100_000
	m.relay.mu.Unlock()
	m.startAt = "/"
	g := m.guest()
	m.write("coach")
	m.live(2 * time.Minute)
	if man, ok := m.peek(g); !ok || man.Kind != mailbox.KindCopy {
		t.Fatalf("setup: the guest's slot holds %q, want a copy: %v", man.Kind, m.did)
	}
	// The relay answers the index and breaks each manifest PUT's connection, as setRelay("cut")
	// breaks every request's.
	m.mode = "cut"
	m.relay.mu.Lock()
	m.relay.refusePut = func(name string, _ []byte) *push.Error {
		if strings.HasPrefix(name, push.BoxManifest+"/") {
			return errCut
		}
		return nil
	}
	m.relay.mu.Unlock()
	puts := len(m.puts)
	m.setKeepWarm(keepWarmOwner)
	m.live(time.Minute)
	if !slices.ContainsFunc(m.puts[puts:], func(w simPut) bool {
		return w.who == g.dev.DeviceID && w.kind == mailbox.KindOff && w.mode == "cut" && m.waiting(w)
	}) {
		t.Fatalf("setup: no off to the guest went cut: %v", m.did)
	}
	m.relay.mu.Lock()
	m.relay.refusePut = nil
	m.relay.mu.Unlock()
	m.setRelay("")
	m.restart(false, false)
	from := m.requests()
	m.live(2 * simTick)
	m.answered(from)
}

// Keep Warm leaves a guest out, so their slot's off goes, and the relay breaks its
// connection: no answer, so the slot waits mailboxRetry. The relay then works again with the
// connector still up: a cut off goes again within mailboxRetry of the relay working, with no
// start to clear the wait, which answered judges (see noAnswer). The scene before it can't
// show that, since its start clears the wait (openMailbox's waits begin empty).
func TestMailboxSimulatorCutOffGoesAgainAfterItsRetry(t *testing.T) {
	m := newSim(t, 1)
	m.skew = 0
	m.relay.mu.Lock()
	m.relay.writes = 100_000
	m.relay.mu.Unlock()
	m.startAt = "/"
	g := m.guest()
	m.write("coach")
	m.live(2 * time.Minute)
	if man, ok := m.peek(g); !ok || man.Kind != mailbox.KindCopy {
		t.Fatalf("setup: the guest's slot holds %q, want a copy: %v", man.Kind, m.did)
	}
	m.mode = "cut"
	m.relay.mu.Lock()
	m.relay.refusePut = func(name string, _ []byte) *push.Error {
		if strings.HasPrefix(name, push.BoxManifest+"/") {
			return errCut
		}
		return nil
	}
	m.relay.mu.Unlock()
	puts := len(m.puts)
	m.setKeepWarm(keepWarmOwner)
	m.live(time.Minute)
	if !slices.ContainsFunc(m.puts[puts:], func(w simPut) bool {
		return w.who == g.dev.DeviceID && w.kind == mailbox.KindOff && w.mode == "cut" && m.waiting(w)
	}) {
		t.Fatalf("setup: no off to the guest went cut: %v", m.did)
	}
	m.relay.mu.Lock()
	m.relay.refusePut = nil
	m.relay.mu.Unlock()
	m.setRelay("")
	m.live(mailboxRetry)
	from := m.requests()
	m.live(2 * simTick)
	m.answered(from)
}

// A guest's device leaves the app node's map, so its slot's off goes, and the relay stores
// it but its answer is lost: the slot stays marked Revoked. The map holds the device again
// and push.json is lost, so the connector holds no registration of the phone, and the off
// goes again once the relay answers, as the relay may hold it. The map check takes that
// off for desire's, by the mark the round with no answer left.
func TestMailboxSimulatorOffInDoubtGoesAgainUnregistered(t *testing.T) {
	m := newSim(t, 1)
	m.skew = 0
	m.relay.mu.Lock()
	m.relay.writes = 100_000
	m.relay.mu.Unlock()
	m.startAt = "/"
	g := m.guest()
	m.write("coach")
	m.live(2 * time.Minute)
	if man, ok := m.peek(g); !ok || man.Kind != mailbox.KindCopy {
		t.Fatalf("setup: the guest's slot holds %q, want a copy: %v", man.Kind, m.did)
	}
	m.setRelay("lose")
	puts := len(m.puts)
	m.tmu.Lock()
	m.hidden[g.dev.DeviceID] = m.realNow().Add(20 * time.Minute)
	m.tmu.Unlock()
	m.live(25 * time.Minute)
	if !slices.ContainsFunc(m.puts[puts:], func(w simPut) bool { return w.who == g.dev.DeviceID && w.kind == mailbox.KindOff }) {
		t.Fatalf("setup: no off went while the map lacked the guest's device: %v", m.did)
	}
	if slot := m.d.pilot.box.ledger.Read().Slots[slotName(g.device)]; !slot.Revoked || slot.Kind == mailbox.KindOff {
		t.Fatalf("setup: the guest's slot is %+v, want Revoked with no off landed: %v", slot, m.did)
	}
	m.losePush()
	if holdsKey(m.d.pilot.reg.All(), g.key) || m.isUnmapped(g) {
		t.Fatalf("setup: the connector holds the guest's registration, or the map lacks the device: %v", m.did)
	}
	puts = len(m.puts)
	m.setRelay("")
	m.live(mailboxRetry + time.Minute)
	if len(m.landedFor(g, mailbox.KindOff, puts)) == 0 {
		t.Fatalf("setup: the off never went again once the relay answered: %v", m.did)
	}
}

// Two guests' devices leave the app node's map, so both slots' offs go in one round, each
// slot marked Revoked first, and the relay goes down at the first PUT, so the other off
// never goes: settle takes its mark back, as the relay can hold only its copy. The maps
// hold both devices again, push.json is lost, and once the relay answers the unsent off
// doesn't go: the phone keeps the copy it may hold.
func TestMailboxSimulatorOffNeverSentTakesItsMarkBack(t *testing.T) {
	m := newSim(t, 1)
	m.skew = 0
	m.relay.mu.Lock()
	m.relay.writes = 100_000
	m.relay.mu.Unlock()
	m.startAt = "/"
	g, h := m.guest(), m.guest()
	m.write("coach")
	m.live(2 * time.Minute)
	for _, p := range []*simPhone{g, h} {
		if man, ok := m.peek(p); !ok || man.Kind != mailbox.KindCopy {
			t.Fatalf("setup: %s's slot holds %q, want a copy: %v", p.dev.DeviceID, man.Kind, m.did)
		}
	}
	down := false
	m.relay.mu.Lock()
	m.relay.refusePut = func(name string, raw []byte) *push.Error {
		if down || !strings.HasPrefix(name, push.BoxManifest+"/") {
			return nil
		}
		down, m.mode = true, "down" // as setRelay("down") has it, which takes the relay's lock held here
		m.relay.refuse = &push.Error{Status: http.StatusServiceUnavailable, Message: "down"}
		return m.relay.refuse
	}
	m.relay.mu.Unlock()
	puts := len(m.puts)
	m.tmu.Lock()
	m.hidden[g.dev.DeviceID] = m.realNow().Add(20 * time.Minute)
	m.hidden[h.dev.DeviceID] = m.hidden[g.dev.DeviceID]
	m.tmu.Unlock()
	for end := m.clock.now().Add(20 * time.Minute); !down && m.clock.now().Before(end); {
		m.live(time.Minute)
	}
	m.relay.mu.Lock()
	m.relay.refusePut = nil
	m.relay.mu.Unlock()
	m.setRelay("down")
	var unsent *simPhone
	for _, p := range []*simPhone{g, h} {
		if !slices.ContainsFunc(m.puts[puts:], func(w simPut) bool { return w.who == p.dev.DeviceID }) {
			unsent = p
		}
	}
	if unsent == nil {
		t.Fatalf("setup: both offs went before the relay went down: %v", m.did)
	}
	if slot := m.d.pilot.box.ledger.Read().Slots[slotName(unsent.device)]; slot.Revoked || slot.Kind != mailbox.KindCopy || slot.Sum == "" {
		t.Errorf("the unsent off's slot is %+v, want the copy it held, unmarked: %v", slot, m.did)
	}
	m.live(25 * time.Minute)
	m.losePush()
	if holdsKey(m.d.pilot.reg.All(), unsent.key) || m.isUnmapped(unsent) {
		t.Fatalf("setup: the connector holds %s's registration, or the map lacks the device: %v", unsent.dev.DeviceID, m.did)
	}
	puts = len(m.puts)
	m.setRelay("")
	m.live(mailboxRetry + time.Minute)
	if slices.ContainsFunc(m.puts[puts:], func(w simPut) bool { return w.who == unsent.dev.DeviceID && w.kind == mailbox.KindOff }) {
		t.Errorf("the unsent off went once the relay answered: %v", m.did)
	}
}

// noteGap excuses a slot only over a revocation that landed with no mark saved for it, as
// while mailbox.json can't be saved. One whose mark was saved before its PUT, as a crash
// before settle leaves it, is never excused, even under a save that holds a confirmed
// revocation of another Sum there, as a connector that kept the Sum send's mark clears
// would leave it (the redesign doc's failing-save residual).
func TestMailboxSimulatorGapOnlyOverAnUnsavedMark(t *testing.T) {
	for _, unsaved := range []bool{false, true} {
		t.Run(map[bool]string{false: "mark saved", true: "mailbox.json unsavable"}[unsaved], func(t *testing.T) {
			m := newSim(t, 1)
			m.skew = 0
			m.relay.mu.Lock()
			m.relay.writes = 100_000
			m.relay.mu.Unlock()
			g := m.guest()
			m.write("coach")
			m.live(2 * time.Minute)
			if unsaved {
				m.disk("mailbox.json")
			}
			m.setKeepWarm(keepWarmOff)
			m.live(mailboxRetry)
			if kind, off := m.holdsOff(g); !off {
				t.Fatalf("setup: the guest's slot holds %q, want an off: %v", kind, m.did)
			}
			key := slotName(g.device)
			saved := m.d.pilot.box.ledger.Read()
			slot := saved.Slots[key]
			slot.Kind, slot.Sum, slot.Revoked = mailbox.KindRemoved, "a removal confirmed before", true
			saved.Slots[key] = slot
			m.noteGap(saved)
			if m.gaps[key] != unsaved {
				t.Errorf("the slot is excused %v, want %v: %v", m.gaps[key], unsaved, m.did)
			}
		})
	}
}

// A gap lasts its minutes of real time, so a clock set back hours while one keeps a guest's
// device from the app doesn't stretch it past settle's hour (seed 7002858): the guest's
// phone, which took an off in the gap, registers again and takes its copy back.
func TestMailboxSimulatorGapEndsInRealTimeWhenTheClockIsSetBack(t *testing.T) {
	m := newSim(t, 1)
	m.skew = 0
	m.relay.mu.Lock()
	m.relay.writes = 100_000
	m.relay.mu.Unlock()
	m.startAt = "/"
	g := m.guest()
	m.write("coach")
	m.live(2 * time.Minute)
	if man, ok := m.peek(g); !ok || man.Kind != mailbox.KindCopy {
		t.Fatalf("setup: the guest's slot holds no copy: %v", m.did)
	}
	m.gap()
	for range 50 {
		if _, off := m.holdsOff(g); off || !m.isUnmapped(g) {
			break
		}
		m.live(time.Minute)
	}
	if _, off := m.holdsOff(g); !off || !m.isUnmapped(g) {
		t.Fatalf("setup: the gap ended before the guest's slot took an off: %v", m.did)
	}
	m.stepBack(8 * time.Hour)
	m.settle()
}

// settle's guard names a gap, a busy answer's retry wait or an unmap that still holds a
// phone it registers.
func TestMailboxSimulatorSettleNamesWhatOutlivedItsHour(t *testing.T) {
	m := newSim(t, 1)
	m.skew = 0
	g := m.guest()
	m.live(2 * time.Minute)
	if why := m.outlived(g); why != "" {
		t.Fatalf("setup: %s holds the guest's phone: %v", why, m.did)
	}
	m.tmu.Lock()
	m.hidden[g.dev.DeviceID] = m.realNow().Add(3 * time.Hour)
	m.tmu.Unlock()
	if why := m.outlived(g); !strings.HasPrefix(why, "a gap") {
		t.Errorf("a gap three hours from its end: %q", why)
	}
	m.tmu.Lock()
	delete(m.hidden, g.dev.DeviceID)
	m.tmu.Unlock()
	m.mu.Lock()
	m.puts = append(m.puts, simPut{clock: m.clock.now(), back: m.back, mode: "busy", kind: mailbox.KindOff, slot: slotOf(m.t, g.device)})
	m.mu.Unlock()
	if why := m.outlived(g); why != "a busy answer's retry wait" {
		t.Errorf("an off answered busy now: %q", why)
	}
	m.tmu.Lock()
	m.unmapped[g.dev.DeviceID] = true
	m.tmu.Unlock()
	if why := m.outlived(g); why != "an unmap" {
		t.Errorf("an unmap: %q", why)
	}
}

// cutScene converges two guests' copies and sleeps a day, so the next round sends both
// their 12-hour refreshes on a relay day the connector has no word of, the first as the
// day's probe. The cut's draw takes the seed and the PUTs before it (see put), so of the
// seeds 0, 1 and 2, exactly one draws a cut at that probe, whichever PUT it is.
func cutScene(t *testing.T, seed int64) *sim {
	m := newSim(t, 1)
	m.skew = 0
	m.relay.mu.Lock()
	m.relay.writes = 100_000
	m.relay.mu.Unlock()
	m.guest()
	m.guest()
	m.write("coach")
	m.live(20 * time.Minute)
	m.note("sleep a day")
	m.sleep(24 * time.Hour)
	m.seed = seed
	return m
}

// cuts is whether m.did notes a cut from its i-th step on.
func (m *sim) cuts(i int) bool {
	return slices.ContainsFunc(m.did[i:], func(s string) bool { return strings.Contains(s, "the connector stops") })
}

// settle's quiet hour draws no cut, even at a probe whose round sends a second PUT after
// its answer, the cut's place (seed 8200722).
func TestMailboxSimulatorQuietHourDrawsNoCut(t *testing.T) {
	for seed := range int64(3) {
		m := cutScene(t, seed)
		day, puts, did := m.relayNow().UTC().Truncate(24*time.Hour), len(m.puts), len(m.did)
		m.quietHour()
		if m.probes[day]+m.guessed[day] == 0 || len(m.puts) < puts+2 || m.puts[puts].round != m.puts[puts+1].round {
			t.Fatalf("setup: the quiet hour's first round sent no probe with a second PUT after it: %v", m.did)
		}
		if m.cuts(did) {
			t.Errorf("seed %d: a cut landed in settle's quiet hour: %v", seed, m.did)
		}
	}
}

// settle's hours before its quiet hour still draw a cut at a probe, so its convergence
// covers one.
func TestMailboxSimulatorSettleCutsBeforeItsQuietHour(t *testing.T) {
	cut := false
	for seed := range int64(3) {
		m := cutScene(t, seed)
		did := len(m.did)
		m.settle()
		cut = cut || m.cuts(did)
	}
	if !cut {
		t.Error("no seed's probe in settle's first hour drew a cut")
	}
}

// Seed 9741436's settle draws its own stop in the convergence loop's last round, a minute
// before the quiet hour, and the restart's work goes one copy a pace from there. The loop
// runs on until that work has settled, so the quiet hour opens with none of it left (item
// 51, see settle).
func TestMailboxSimulatorConvergesPastItsOwnStop(t *testing.T) {
	newSim(t, 9741436).run()
}

// Seed 9760105's off lifting an owner's phone's removal lands while mailbox.json can't be
// saved, and a crash and a start read the saved removal, which desire's owner rule keeps
// until the phone's first registration since the start: convergence waits for that call
// (item 54, see removedBack).
func TestMailboxSimulatorOwnersLiftingOffInAGapWaitsForItsCall(t *testing.T) {
	newSim(t, 9760105).run()
}

// Seed 9790683's guest is removed while the relay loses every answer and read, a restore of
// the sharing state brings them back on a device the tailnet deleted, and their phone takes
// the off sent over the unheard removed, which P3 takes as their removed (item 56).
func TestMailboxSimulatorRevivedGuestsOffStandsForTheirRemoved(t *testing.T) {
	newSim(t, 9790683).run()
}

// Seed 9610596's guest takes a new key at a renamed app, answered 500, so the simulator
// never follows that entry. Once the app takes its old name back, their first key
// registers again in the denied key's place, and the index leaves out the denied slot's
// body, which regLost excuses as it does a followed phone's (item 61, see send).
func TestMailboxSimulatorADeniedKeyIsLostToItsDevicesNextRegistration(t *testing.T) {
	newSim(t, 9610596).run()
}

// Seed 9610103's guest nG14 goes stale as the pace's first round has spent its share on
// two copies' bodies whose answers were lost, the first of them another guest's, which
// took the guests' floor, and an off: the budget holds the copy to the next pace (item 60,
// see heldByBudget).
func TestMailboxSimulatorASharedPacesBudgetHoldsAGuestsCopy(t *testing.T) {
	newSim(t, 9610103).run()
}

// Seed 9610295's owner phone goes stale in a pace whose owners' floor a body for their
// phone's slot at the old name took, and whose share revocations and their stale refusals
// spent after a start from the last save: the budget holds the copy to the next pace
// (item 60, see heldByBudget).
func TestMailboxSimulatorRevocationsSpendTheShareThatHoldsAnOwnersCopy(t *testing.T) {
	newSim(t, 9610295).run()
}

// Seed 9600422's guest nG2 goes stale at the first round after a start, which plans on the
// computer's clock in the pace before the relay's and hands every copy on as the index's
// answer dates the relay's (boxRound.send's pace check), so it sends no PUT. The owners'
// copies then cap each round to the pace's end, and the hand-on round is the chain's first
// link (item 59, see saturated).
func TestMailboxSimulatorAStartsHandOnLinksTheCappedChain(t *testing.T) {
	newSim(t, 9600422).run()
}

// After a start the relay's answers carry no Date, so the first round's copies read the
// computer's clock standing in though an answer came, and send hands them all on (its
// !dated && known check): the round sends no PUT. The relay dates its answers again, and an
// owner's long copy on a slow link caps the rounds after it, ahead of a guest's copy. The
// hand-on round links the capped chain (item 59, see saturated), so the chain covers the
// guest's wait from that round's start.
func TestMailboxSimulatorAnUndatedHandOnLinksTheCappedChain(t *testing.T) {
	m := newSim(t, 1)
	m.skew = 0
	m.relay.mu.Lock()
	m.relay.writes = 100_000
	m.relay.mu.Unlock()
	m.startAt = "/"
	g := m.guest()
	m.newOwnerPhone()
	o := m.phones[len(m.phones)-1]
	m.live(2 * time.Minute)
	for _, p := range []*simPhone{g, o} {
		if man, ok := m.peek(p); !ok || man.Kind != mailbox.KindCopy {
			t.Fatalf("setup: %s's slot holds %q, want a copy: %v", p.device, man.Kind, m.did)
		}
	}
	m.restart(false, false)
	m.relay.mu.Lock()
	m.relay.date, m.relay.undated = nil, true
	m.relay.mu.Unlock()
	m.slow = 110 * time.Second
	m.opened(o, 20)
	m.write("coach")
	m.live(simTick)
	key := slotOf(t, g.device)
	hand := m.timed[len(m.timed)-1]
	if hand.last > hand.first || m.plan.reading.dated {
		t.Fatalf("setup: the round after the start sent %d PUTs on a plan dated %t, want none on an undated one: %v", hand.last-hand.first, m.plan.reading.dated, m.did)
	}
	m.relay.mu.Lock()
	m.relay.date, m.relay.undated = m.relayNow, false
	m.relay.mu.Unlock()
	s := m.slots[key]
	for i := 0; ; i++ {
		if i == 60 {
			t.Fatalf("setup: no capped round after the hand-on with the guest still stale: %v", m.did)
		}
		m.live(simTick)
		if from, to := m.saturated(s); !to.IsZero() {
			start := hand.from.Add(hand.rel)
			if s.since.After(start) {
				start = s.since
			}
			if !from.Before(start.Add(simTick)) {
				t.Errorf("the capped chain after the hand-on runs from %s, want from the hand-on round's start, %s", from.UTC().Format("15:04:05"), start.UTC().Format("15:04:05"))
			}
			break
		}
	}
}

// heldByBudget excuses a guest's pace only once the pace has spent its share, revocations'
// writes too, with the guests' floor taken by another slot: never by the guest's own copy,
// never by an owner's alone, and never on a share part spent (item 60).
func TestMailboxSimulatorBudgetHoldsOnlyBehindAnothersFloorAndTheShare(t *testing.T) {
	m := newSim(t, 1)
	pace := time.Date(2026, 9, 28, 10, 0, 0, 0, time.UTC) // 56 paces to 00:00, so 100 left is a share of 2
	at := pace.Add(10 * time.Second)
	m.mu.Lock()
	m.slots = map[string]*simSlot{"m/a": {who: "a", guest: true}, "m/b": {who: "b", guest: true}, "m/o": {who: "o"}}
	m.restarts = nil
	m.mu.Unlock()
	copyOf := func(slot string, left int) simPut {
		return simPut{at: at, reading: at, kind: mailbox.KindCopy, slot: slot, guest: m.slots[slot].guest, counts: true, said: true, left: left, heard: left}
	}
	off := simPut{at: at, kind: mailbox.KindOff, slot: "m/o", counts: true, said: true, left: 99, heard: 99}
	for _, c := range []struct {
		name string
		puts []simPut
		held bool
	}{
		{"another guest's floor and the share spent", []simPut{copyOf("m/b", 100), off}, true},
		{"the guests' floor taken by the guest's own copy", []simPut{copyOf("m/a", 100), off}, false},
		{"only the owners' floor taken", []simPut{copyOf("m/o", 100), off}, false},
		{"the share part spent", []simPut{copyOf("m/b", 100)}, false},
	} {
		m.mu.Lock()
		m.puts = c.puts
		s := &simSlot{who: "a", guest: true, sinceN: len(c.puts)}
		m.mu.Unlock()
		if held := m.heldByBudget(s, "m/a", pace, pace.Add(time.Minute)); held != c.held {
			t.Errorf("%s: held %v, want %v", c.name, held, c.held)
		}
	}
}

// P3 takes an off as a phone's removed only for a person a restore brought back: a guest's
// phone that lost the app with an off as the last record it took, and no removed, reds
// "took no removed" unless m.revived names its person (item 56).
func TestMailboxSimulatorP3TakesAnOffOnlyForARevivedPerson(t *testing.T) {
	for _, revived := range []bool{false, true} {
		t.Run(map[bool]string{false: "not revived", true: "revived"}[revived], func(t *testing.T) {
			m := newSim(t, 1)
			m.skew = 0
			m.relay.mu.Lock()
			m.relay.writes = 100_000
			m.relay.mu.Unlock()
			g := m.guest()
			m.write("coach")
			m.live(2 * time.Minute)
			m.read(g)
			m.setKeepWarm(keepWarmOff)
			m.live(mailboxRetry)
			m.read(g)
			if h := m.heldOf(g); !h.took || h.removed || h.person != "" || !h.off {
				t.Fatalf("setup: the phone holds %+v, want an off as the last record it took: %v", *h, m.did)
			}
			m.tmu.Lock()
			g.gone = m.requests()
			m.tmu.Unlock()
			m.revived[g.person] = revived
			if !revived {
				m.expected = fmt.Sprintf("after a round the relay answered, %s lost the app but took no removed (P3)", g.dev.DeviceID)
			}
			// checkHeld reads each phone half the time.
			for i := 0; i < 40 && (revived || m.expected != ""); i++ {
				m.checkHeld(m.requests())
			}
			if m.expected != "" {
				t.Errorf("P3 never red: %s: %v", m.expected, m.did)
			}
		})
	}
}

// An owner's phone with nothing in its slot as a list is lost is sent no removal either, and
// one whose slot already held a removal is excused.
func TestMailboxSimulatorALostListSparesAnEmptySlot(t *testing.T) {
	m := newSim(t, 1)
	remove := func(p *simPhone) {
		pub, err := seal.PublicKey(p.priv)
		if err != nil {
			t.Fatal(err)
		}
		plain, err := json.Marshal(mailbox.Manifest{Kind: mailbox.KindRemoved})
		if err != nil {
			t.Fatal(err)
		}
		sealed, err := seal.SealManifest(pub, plain)
		if err != nil {
			t.Fatal(err)
		}
		m.relay.mu.Lock()
		m.relay.box[slotName(p.device)] = sealed
		m.relay.mu.Unlock()
	}
	empty, removed := m.owner(), m.owner()
	remove(removed)
	if _, ok := m.peek(empty); ok {
		t.Fatalf("setup: the slot isn't empty: %v", m.did)
	}
	m.keepAllNotRemoved()
	m.scan()
	remove(empty)
	m.expected = empty.dev.DeviceID + " was sent removed while it reaches the app"
	m.scan()
	if m.expected != "" {
		t.Errorf("a removal in the empty slot went unnoticed: %v", m.did)
	}
}

// carries takes a wake's record as the one the relay holds only when it is that very
// object: the same record sealed again, or with another made, earlier or later, is another
// write, and so is another record.
func TestMailboxSimulatorWakeCarriesOnlyTheHeldRecord(t *testing.T) {
	m := newSim(t, 1)
	m.skew = 0
	g := m.guest()
	m.write("coach")
	m.live(2 * time.Minute)
	m.setKeepWarm(keepWarmOff)
	m.live(mailboxRetry)
	held, ok := m.open(g)
	if !ok || held.Kind != mailbox.KindOff {
		t.Fatalf("setup: the guest's slot holds %+v: %v", held, m.did)
	}
	pub, err := seal.PublicKey(g.priv)
	if err != nil {
		t.Fatal(err)
	}
	record := func(man mailbox.Manifest) string {
		plain, err := json.Marshal(man)
		if err != nil {
			t.Fatal(err)
		}
		sealed, err := seal.SealManifest(pub, plain)
		if err != nil {
			t.Fatal(err)
		}
		return base64.StdEncoding.EncodeToString(sealed)
	}
	later, earlier, other := held, held, held
	later.Made, earlier.Made, other.Kind = held.Made.Add(time.Minute), held.Made.Add(-time.Minute), mailbox.KindRemoved
	for _, c := range []struct {
		name string
		man  mailbox.Manifest
		want bool
	}{{"sealed again", held, false}, {"made later", later, false}, {"made earlier", earlier, false}, {"another record", other, false}} {
		if got := m.carries(g, record(c.man)); got != c.want {
			t.Errorf("%s: carries %v, want %v", c.name, got, c.want)
		}
	}
	if !m.carries(g, base64.StdEncoding.EncodeToString(m.relay.object(slotName(g.device)))) {
		t.Error("the held object: carries false, want true")
	}
}

// Copies' answers lost for hours on a purchase whose day's writes are spent, with the room
// the relay keeps for revocations nearly full, then a guest's removal (the checker's fill
// scene, design-kept-room.md section 4). Each copy or starter goes padded, so the relay
// turns it away at the cap uncharged and none lands in the room: the removal still does.
// Unpadded, each lost probe landed there until the room was full and the removal was
// refused, which the kept-room oracle's outcome half fails.
func TestMailboxSimulatorLostAnswersLeaveTheKeptRoomToRevocations(t *testing.T) {
	m := newSim(t, 1)
	m.skew = 0
	day := m.relayNow().UTC().Truncate(24 * time.Hour)
	m.relay.mu.Lock()
	m.relay.writes = 100_000
	m.relay.mu.Unlock()
	m.owner()
	g := m.guest()
	g2 := m.guest()
	m.live(20 * time.Minute)
	m.relay.mu.Lock()
	m.relay.writes = m.relay.wrote[day] // the day's writes spent
	m.relay.mu.Unlock()
	m.renew()
	m.drop(g)
	m.live(5 * time.Minute)
	m.relay.mu.Lock()
	m.relay.kept[day] = 996 // the room nearly spent, as hours of lost answers leave it
	m.relay.mu.Unlock()
	m.setRelay("lose")
	m.owner()
	m.owner()
	m.live(45 * time.Minute)
	from := len(m.puts)
	m.drop(g2)
	m.live(10 * time.Minute)
	m.mu.Lock()
	defer m.mu.Unlock()
	if !slices.ContainsFunc(m.puts[from:], func(w simPut) bool { return w.kind == mailbox.KindRemoved && w.kept }) ||
		slices.ContainsFunc(m.puts[from:], func(w simPut) bool { return revoking(w.kind) && w.refused }) {
		t.Errorf("the removal didn't land on the room kept for it: %v", m.did)
	}
}

// The kept-room oracle's outcome half fails a removal or off refused for the room on a relay
// day a copy's or a job starter's kept write helped fill, and excuses a day whose kept writes
// were all a revoking kind's.
func TestMailboxSimulatorKeptRoomOutcome(t *testing.T) {
	at := time.Date(2026, 11, 2, 12, 0, 0, 0, time.UTC)
	removal := simPut{at: at.Add(time.Hour), kind: mailbox.KindRemoved, refused: true, sealed: 200}
	for _, c := range []struct {
		name string
		kept simPut
		want bool
	}{
		{"a copy's", simPut{at: at, kind: mailbox.KindCopy, kept: true}, true},
		{"a job starter's", simPut{at: at, kind: mailbox.KindStarter, kept: true}, true},
		{"an off's", simPut{at: at, kind: mailbox.KindOff, kept: true}, false},
		{"an empty starter's", simPut{at: at, kind: simEmpty, kept: true}, false},
		{"a copy's the day before", simPut{at: at.Add(-24 * time.Hour), kind: mailbox.KindCopy, kept: true}, false},
	} {
		if got := keptRefusal([]simPut{c.kept}, removal); got != c.want {
			t.Errorf("with %s kept write: %v, want %v", c.name, got, c.want)
		}
	}
}

// A device whose pace ends late in a pace takes the next round, and its copy's turn comes
// in the pace, behind another slot's copy, but its own slow bodies take its copy into the
// next pace: invariant 1 excuses it by the round's start (builtInPace). A round that began
// past the device's pace and a tick, or a copy that never landed, still holds it.
func TestMailboxSimulatorDevicePaceReachesTheNextPace(t *testing.T) {
	last := time.Date(2026, 9, 28, 19, 28, 52, 0, time.UTC)
	end := last.Truncate(mailboxPace).Add(2 * mailboxPace) // the next pace's start, where the check judges the pace its pace ends in
	round := func(began time.Time, refused bool) []simPut {
		at := func(bodies int) time.Time { return began.Add(time.Duration(bodies) * 119 * time.Second) }
		puts := []simPut{
			{at: last, kind: mailbox.KindCopy, who: "phone", counts: true, round: 4},
			{at: at(0), kind: mailbox.KindCopy, who: "other", counts: true, round: 5, copy: 7},
			{at: at(0), kind: "body", who: "a body", counts: true, round: 5, copy: 8},
			{at: at(1), kind: "body", who: "a body", counts: true, round: 5, copy: 8},
			{at: at(2), kind: "body", who: "a body", counts: true, round: 5, copy: 8},
			{at: at(3), kind: mailbox.KindCopy, who: "phone", counts: true, refused: refused, round: 5, copy: 8},
		}
		for i := range puts {
			puts[i].clock = puts[i].at // the relay's clock is the computer's
		}
		return puts
	}
	for _, c := range []struct {
		name string
		puts []simPut
		want bool
	}{
		{"last in a busy round that began as its pace ended", round(last.Add(mailboxPace+41*time.Second), false), true},
		{"in a round that began past its pace and a tick", round(last.Add(mailboxPace+simTick+time.Second), false), false},
		{"refused", round(last.Add(mailboxPace+41*time.Second), true), false},
	} {
		if got := (&sim{puts: c.puts}).builtInPace("phone", last, end); got != c.want {
			t.Errorf("a copy %s: %v, want %v", c.name, got, c.want)
		}
	}
}

// loseRegs marks every phone's registration lost (see sim.regLost).
func (m *sim) loseRegs() {
	for _, p := range m.phones {
		m.regLost[p.key] = true
	}
	clear(m.kept)
}

// Two guests' copies are due as a round plans 15 seconds before a pace's start, and the
// round's builds and index take 30 seconds, so send's turns read the new pace: the first
// guest's copy takes that pace's share and floor, and the other's is held to the next
// start. A write has the first guest's copy due again in the minute before each start, so
// each round plans with the held copy left out and sends in the new pace, whose share and
// floor the first guest's copy takes again. The relay's clock never steps. The held
// guest's copy should land within invariant 2's G+2 paces, 3 here with one guest stale.
func TestMailboxSimulatorHeldGuestOutrunPaceAfterPace(t *testing.T) {
	m := newSim(t, 1)
	m.skew = 0
	m.relay.mu.Lock()
	m.relay.writes = 100_000
	m.relay.mu.Unlock()
	guests := []*simPhone{m.guest(), m.guest()}
	m.write("coach")
	m.live(5 * time.Minute)
	first := m.relayNow().Truncate(mailboxPace).Add(2 * mailboxPace)
	day := first.UTC().Truncate(24 * time.Hour)
	m.relay.mu.Lock()
	m.relay.writes = m.relay.wrote[day] + m.most*int(day.Add(24*time.Hour).Sub(first)/mailboxPace) // a pace's share is a copy
	m.relay.mu.Unlock()
	landed := func(p *simPhone, from int) time.Time {
		m.mu.Lock()
		defer m.mu.Unlock()
		for _, w := range m.puts[from:] {
			if w.kind == mailbox.KindCopy && w.who == p.dev.DeviceID && w.counts && !w.refused && !w.busy && !w.stale {
				return w.at
			}
		}
		return time.Time{}
	}
	// To at, in ticks at most 30 seconds long, so no watch reads a jump.
	to := func(at time.Time) {
		for d := at.Sub(m.relayNow()); d >= time.Minute; d = at.Sub(m.relayNow()) {
			m.clock.add(min(d%time.Minute, 30*time.Second))
			m.live(time.Minute)
		}
		if !m.relayNow().Equal(at) {
			t.Fatalf("setup: at %s, want %s: %v", m.relayNow().UTC().Format("15:04:05"), at.UTC().Format("15:04:05"), m.did)
		}
	}
	m.mu.Lock()
	since := len(m.puts)
	m.mu.Unlock()
	for k := range 5 {
		start := first.Add(time.Duration(k) * mailboxPace)
		to(start.Add(-75 * time.Second))
		m.write("coach")
		m.mu.Lock()
		from := len(m.puts)
		m.mu.Unlock()
		m.building = 30 * time.Second
		m.live(time.Minute)
		m.building = 0
		for _, p := range guests {
			if at := landed(p, from); !at.IsZero() && at.Before(start) {
				t.Fatalf("setup: %s's copy landed at %s, before %s: %v", p.dev.DeviceID, at.UTC().Format("15:04:05"), start.UTC().Format("15:04"), m.did)
			}
		}
	}
	m.live(2 * mailboxPace)
	for _, p := range guests {
		if at := landed(p, since); at.IsZero() || !at.Before(first.Add(4*mailboxPace)) {
			t.Errorf("%s's copy, due since %s, landed at %s, past its 3 paces (invariant 2): %v", p.dev.DeviceID, first.Add(-75*time.Second).UTC().Format("15:04:05"), at.UTC().Format("15:04:05"), m.did)
		}
	}
}

// A guest's copy whose answer is lost leaves its slot's Turn at the copy before, and an
// answered off after it leaves it too. So the slot's next copy may rightly go ahead of
// another guest's whose last landed between the two, and invariant 3 takes it as no one to
// compare that guest with: what ordered records carries the loss past the off.
func TestMailboxSimulatorLostCopyStaysUnlearnedPastAnOff(t *testing.T) {
	m := newSim(t, 1)
	land := func(slot, kind, mode string, round int) {
		// As watch does with each landing, whose turn is its round's index's place among the
		// relay's requests: the round's own number stands in, as each round's index goes first.
		m.ordered(simPut{slot: slot, who: "n" + slot, kind: kind, mode: mode, guest: true, held: true, round: round, turn: round}, m.clock.now())
		m.unlearned[slot] = mode == "lose"
	}
	land("sam", mailbox.KindCopy, "", 1)
	land("kim", mailbox.KindCopy, "", 2)
	land("sam", mailbox.KindCopy, "lose", 3)
	land("sam", mailbox.KindOff, "", 4)
	land("sam", mailbox.KindCopy, "", 5)
	land("kim", mailbox.KindCopy, "", 5)
}

// driftScene has the owner write every minute, so their phone's slot stays stale and the
// app never goes quiet, until a copy to the phone lands far enough into its pace that the
// next is due within the next one: it returns the phone and the landing.
func driftScene(t *testing.T, early, late time.Duration) (*sim, *simPhone, simPut) {
	m := newSim(t, 1)
	m.skew = 0
	m.relay.mu.Lock()
	m.relay.writes = 100_000
	m.relay.mu.Unlock()
	m.newOwnerPhone()
	p := m.phones[len(m.phones)-1]
	for from := len(m.puts); m.relayNow().Before(m.clock.now().Add(3 * time.Hour)); {
		m.write("coach")
		m.live(simTick)
		if l := m.landedFor(p, mailbox.KindCopy, from); len(l) > 0 {
			last := l[len(l)-1]
			from = len(m.puts)
			if in := last.at.Sub(last.at.Truncate(mailboxPace)); in >= early && in <= late {
				return m, p, last
			}
		}
	}
	t.Fatalf("setup: no copy landed between %v and %v into a pace: %v", early, late, m.did)
	return nil, nil, simPut{}
}

// dueScene has the owner write every minute and register a new phone in from a pace's
// start, whose first copy goes at once, as nothing paces a device the connector never
// built for: it returns the phone and that copy's landing, and the owner writes on, so
// the phone's slot stays stale. The relay's clock runs 20 minutes behind, so a judge that
// read the due in real time against the pace's end would read the device due past that
// end and excuse a copy held to the next pace.
func dueScene(t *testing.T, in time.Duration) (*sim, *simPhone, simPut) {
	m := newSim(t, 1)
	m.skew = -20 * time.Minute
	m.relay.mu.Lock()
	m.relay.writes = 100_000
	m.relay.mu.Unlock()
	m.writeTo(m.relayNow().Truncate(mailboxPace).Add(2*mailboxPace + in - simTick))
	from := len(m.puts)
	m.newOwnerPhone()
	p := m.phones[len(m.phones)-1]
	m.live(simTick)
	l := m.landedFor(p, mailbox.KindCopy, from)
	if len(l) == 0 {
		t.Fatalf("setup: no first copy landed: %v", m.did)
	}
	return m, p, l[0]
}

// writeTo has the owner write every minute until the relay's clock reaches at.
func (m *sim) writeTo(at time.Time) {
	for m.relayNow().Before(at) {
		m.write("coach")
		m.live(simTick)
	}
}

// A device's next build is due a pace after its last on the boot clock (mailboxState.mayCopy),
// and the relay's clock drifts 2 minutes ahead before then, inside the pace the build is
// due in, which still leaves it due there: invariant 1 holds the copy to that pace.
func TestMailboxSimulatorDriftAheadLeavesADeviceDueInItsPace(t *testing.T) {
	m, p, last := driftScene(t, 2*time.Minute, 12*time.Minute)
	pace := last.at.Truncate(mailboxPace).Add(mailboxPace)
	m.writeTo(pace.Add(2 * time.Minute))
	from := len(m.puts)
	m.drift(2 * time.Minute)
	if !m.relayAt(m.due(last.real()).Add(simTick)).Before(pace.Add(mailboxPace)) {
		t.Fatalf("setup: the drift left the device due past the pace's end: %v", m.did)
	}
	m.writeTo(pace.Add(mailboxPace + 2*simTick))
	if len(m.landedFor(p, mailbox.KindCopy, from)) == 0 {
		t.Fatalf("setup: no copy landed after the drift: %v", m.did)
	}
}

// paced is in memory, so after a start a device is due at the first round (mayCopy's paced lookup),
// though its last build was less than a pace ago. Its copy goes with slow bodies, so it
// lands past the pace's end, and invariant 1 excuses it by that round's start in the pace.
func TestMailboxSimulatorADeviceIsDueAtTheFirstRoundAfterAStart(t *testing.T) {
	m, p, last := driftScene(t, 10*time.Minute, 12*time.Minute)
	end := last.at.Truncate(mailboxPace).Add(2 * mailboxPace)
	m.writeTo(last.at.Add(mailboxPace - 2*simTick))
	from := len(m.puts)
	m.restart(false, false)
	m.slow = 7 * time.Minute
	m.writeTo(end.Add(2 * simTick))
	if l := m.landedFor(p, mailbox.KindCopy, from); len(l) == 0 || !l[0].at.After(end) {
		t.Fatalf("setup: no copy landed past the pace's end: %v", m.did)
	}
}

// A device's next build is due a pace after its last in real time, whatever the relay's
// clock does between. The relay's clock drifts 3 minutes back and, a minute on, 3 ahead,
// inside the pace the build is due in: the device is due 11 minutes into it, and invariant
// 1 holds the copy to that pace.
func TestMailboxSimulatorADriftBackAndAheadLeavesADeviceDueInItsPace(t *testing.T) {
	m, p, last := dueScene(t, 11*time.Minute)
	pace := last.at.Truncate(mailboxPace).Add(mailboxPace)
	m.writeTo(pace.Add(4 * time.Minute))
	from := len(m.puts)
	m.drift(-3 * time.Minute)
	m.write("coach")
	m.live(simTick)
	m.drift(3 * time.Minute)
	m.writeTo(pace.Add(mailboxPace + 2*simTick))
	if due := m.relayAt(m.due(last.real())); !due.Equal(last.at.Add(mailboxPace)) {
		t.Fatalf("setup: the device is due at %s, not a pace after its last build: %v", due.UTC().Format("15:04:05"), m.did)
	}
	if len(m.landedFor(p, mailbox.KindCopy, from)) == 0 {
		t.Fatalf("setup: no copy landed after the drifts: %v", m.did)
	}
}

// The relay's clock drifts 3 minutes back inside the pace the next build is due in, which
// leaves the device due 3 minutes sooner on the relay's clock: invariant 1 holds the copy
// to that pace.
func TestMailboxSimulatorADriftBackLeavesADeviceDueSooner(t *testing.T) {
	m, p, last := dueScene(t, 11*time.Minute)
	pace := last.at.Truncate(mailboxPace).Add(mailboxPace)
	m.writeTo(pace.Add(4 * time.Minute))
	from := len(m.puts)
	m.drift(-3 * time.Minute)
	m.writeTo(pace.Add(mailboxPace + 2*simTick))
	if due := m.relayAt(m.due(last.real())); !due.Equal(last.at.Add(mailboxPace - 3*time.Minute)) {
		t.Fatalf("setup: the device is due at %s, not 3 minutes sooner: %v", due.UTC().Format("15:04:05"), m.did)
	}
	if len(m.landedFor(p, mailbox.KindCopy, from)) == 0 {
		t.Fatalf("setup: no copy landed after the drift: %v", m.did)
	}
}

// The relay's clock drifts 5 minutes back after a device's last build, and then 2 ahead
// from a reading before that build, so a move made after the build reads earlier than it
// on the relay's clock. The device is due a pace after the build in real time, 3 minutes
// sooner on the relay's clock: invariant 1 holds the copy to the pace after the build's.
func TestMailboxSimulatorAMoveReadingBeforeTheLastBuildCountsByRealTime(t *testing.T) {
	m, p, last := dueScene(t, 11*time.Minute)
	pace := last.at.Truncate(mailboxPace).Add(mailboxPace)
	m.writeTo(last.at.Add(2 * time.Minute))
	from := len(m.puts)
	m.drift(-5 * time.Minute)
	m.write("coach")
	m.live(simTick)
	if !m.relayNow().Before(last.at) {
		t.Fatalf("setup: the relay's clock reads %s, not before the last build: %v", m.relayNow().UTC().Format("15:04:05"), m.did)
	}
	m.drift(2 * time.Minute)
	m.writeTo(pace.Add(mailboxPace + 2*simTick))
	if due := m.relayAt(m.due(last.real())); !due.Equal(last.at.Add(mailboxPace - 3*time.Minute)) {
		t.Fatalf("setup: the device is due at %s, not 3 minutes sooner: %v", due.UTC().Format("15:04:05"), m.did)
	}
	if len(m.landedFor(p, mailbox.KindCopy, from)) == 0 {
		t.Fatalf("setup: no copy landed after the drifts: %v", m.did)
	}
}

// A device comes due 12 minutes into a pace its slot was stale from the start of, and its
// copy goes at its due with room, first in its round. The owner's phone has opened eight
// scripts on a slow link, each body taking 110 s, so six of its bodies take the round to
// roundTimeout and the cap cuts it between two of them, its manifest past the pace's end
// (seed 9810038). Invariant 1
// owes the link's room from the device's due, as no round before it could send the copy.
func TestMailboxSimulatorACopyCappedFromItsDueFillsItsPace(t *testing.T) {
	m, p, first := dueScene(t, 11*time.Minute)
	pace := first.at.Truncate(mailboxPace).Add(mailboxPace)
	m.writeTo(pace.Add(5 * time.Minute))
	l := m.landedFor(p, mailbox.KindCopy, 0)
	last := l[len(l)-1] // the early copy a quiet minute after the first lets through (mayCopy's p.early)
	m.slow = 110 * time.Second
	const scripts = 8
	to := m.apps["coach"].scripts.Add(scripts)
	m.opens(p)
	for i := to - scripts; i < to; i++ {
		m.send("coach", p.dev, http.MethodGet, fmt.Sprintf("/js/%d.js", i+1), "")
	}
	from := len(m.puts)
	m.writeTo(pace.Add(mailboxPace + 2*simTick))
	due := m.relayAt(m.due(last.real()))
	i := slices.IndexFunc(m.timed, func(r simRound) bool { return r.first >= from && r.first < r.last })
	if i < 0 || !m.cutBetween(m.timed[i]) {
		t.Fatalf("setup: the cap didn't cut the device's round between two bodies: %v", m.did)
	}
	if began := m.timed[i].from.Add(m.timed[i].rel); began.Before(due) || !began.Before(due.Add(simTick)) || !due.Before(pace.Add(mailboxPace)) {
		t.Fatalf("setup: the device's round began at %s, not at its due %s inside the pace: %v", began.UTC().Format("15:04:05"), due.UTC().Format("15:04:05"), m.did)
	}
	m.writeTo(pace.Add(2*mailboxPace + 2*simTick))
	if len(m.landedFor(p, mailbox.KindCopy, from)) == 0 {
		t.Fatalf("setup: the device's copy never landed: %v", m.did)
	}
}

// Seeds whose copies run longer than one round on a slow link, each traced to the product
// following its rules where the walk read no room: 9810038, 9800352 and 9800374 as drawn,
// and 9840271 and 9840021 with the uploads slow for the run (OVENLIGHT_MAILBOX_SLOW=1). The progress rule
// judges them (see simSlot.long).
func TestMailboxSimulatorLongCopySeeds(t *testing.T) {
	for _, c := range []struct {
		seed int64
		slow bool
	}{{9810038, false}, {9800352, false}, {9800374, false}, {9840271, true}, {9840021, true}} {
		t.Run(fmt.Sprint(c.seed), func(t *testing.T) {
			if c.slow {
				t.Setenv("OVENLIGHT_MAILBOX_SLOW", "1")
			}
			newSim(t, c.seed).run()
		})
	}
}

// longScene is a long copy's setup (see simSlot.long): dueScene's owner phone opens scripts
// new scripts on a slow link a pace after its first copy, each body taking 110 s, so its
// next copy runs longer than one round. from counts the puts before it.
func longScene(t *testing.T, scripts int) (m *sim, p *simPhone, from int) {
	m, p, first := dueScene(t, 11*time.Minute)
	m.writeTo(first.at.Truncate(mailboxPace).Add(mailboxPace + 5*time.Minute))
	m.slow = 110 * time.Second
	m.opened(p, scripts)
	return m, p, len(m.puts)
}

// opened changes the app's start page and has p's phone open it and n new scripts it doesn't
// name, as those its scripts load, so no other person's copy gains them.
func (m *sim) opened(p *simPhone, n int) {
	m.apps["coach"].writes.Add(1)
	m.opens(p)
	for range n {
		m.loaded++
		m.send("coach", p.dev, http.MethodGet, m.lastLoaded(), "")
	}
}

// lastLoaded is the path of the last script opened had a phone open.
func (m *sim) lastLoaded() string { return fmt.Sprintf("/js/loaded/%d.js", m.loaded) }

// partUp is whether p's copy has bodies on the relay from put from on and no manifest landed
// since, the product's own record of a copy part way up.
func (m *sim) partUp(p *simPhone, from int) bool {
	key := slotOf(m.t, p.device)
	return slices.ContainsFunc(m.puts[from:], func(w simPut) bool { return w.kind == "body" && w.said && slices.Contains(w.namers, key) }) && len(m.landedFor(p, mailbox.KindCopy, from)) == 0
}

// wentLong is whether p's slot went long (see simSlot.long).
func (m *sim) wentLong(p *simPhone) bool {
	s := m.slots[slotOf(m.t, p.device)]
	return s != nil && s.long
}

// An owner's phone opens twenty scripts on a slow link: its copy's bodies fill four rounds to
// roundTimeout, the cap cutting the first three between two bodies and letting the fourth's
// manifest past it, and some of them go up in each pace (L1, L2).
func TestMailboxSimulatorALongCopyGoesUpEveryPace(t *testing.T) {
	m, p, from := longScene(t, 20)
	m.writeTo(m.relayNow().Add(5 * mailboxPace))
	if !m.wentLong(p) || len(m.landedFor(p, mailbox.KindCopy, from)) == 0 {
		t.Fatalf("setup: the copy didn't run long and land: %v", m.did)
	}
}

// The connector starts again without mailbox.json while the long copy of
// TestMailboxSimulatorALongCopyGoesUpEveryPace is under way. The rebuild doesn't know what the
// relay took for a copy cut before its manifest, and settle counts each body the relay took in
// a round (boxRound.settle's r.uploaded), so each round after the first sends only the rest:
// the copy goes on going up across the rebuild's capped rounds (L1, L2).
func TestMailboxSimulatorALongCopyGoesOnAfterARestartWithoutTheLedger(t *testing.T) {
	m, p, from := longScene(t, 30)
	for i := 0; !slices.ContainsFunc(m.puts[from:], func(w simPut) bool { return w.kind == "body" && w.landed() }) || !m.wentLong(p); i++ {
		if i == 30 {
			t.Fatalf("setup: the copy didn't run long: %v", m.did)
		}
		m.write("coach")
		m.live(simTick)
	}
	m.writeTo(m.relayNow().Add(3 * time.Minute))
	at := len(m.puts)
	m.restart(true, false)
	m.writeTo(m.relayNow().Add(8 * mailboxPace))
	capped := 0
	for _, r := range m.timed {
		if r.first >= at && m.capped(r) {
			capped++
		}
	}
	if landed := len(m.landedFor(p, mailbox.KindCopy, at)) > 0; capped < 2 || !landed {
		t.Fatalf("setup: %d rounds after the start cut at roundTimeout, want 2 or more, and the copy landed %t: %v", capped, landed, m.did)
	}
}

// The connector starts again without mailbox.json after four rounds of a long copy, each cut
// by the cap between two bodies. The rebuild learns each body the relay kept by putting it again, and the
// first put of a name the relay answers since the ledger started over is fresh (see
// simPut.repeat), so the copy's paces stay wet across the rounds that relearn them (L1, L2).
func TestMailboxSimulatorALongCopyGoesOnAfterALedgerLossFourRoundsIn(t *testing.T) {
	m, p, from := longScene(t, 50)
	capped := func(after int) (n int) {
		for _, r := range m.timed {
			if r.first >= after && m.cutBetween(r) {
				n++
			}
		}
		return n
	}
	for i := 0; capped(from) < 4; i++ {
		if i == 60 {
			t.Fatalf("setup: the copy didn't fill four rounds: %v", m.did)
		}
		m.write("coach")
		m.live(simTick)
	}
	if !m.wentLong(p) || len(m.landedFor(p, mailbox.KindCopy, from)) > 0 {
		t.Fatalf("setup: the copy wasn't long and under way after four rounds: %v", m.did)
	}
	at := len(m.puts)
	m.restart(true, false)
	m.writeTo(m.relayNow().Add(10 * mailboxPace))
	if len(m.landedFor(p, mailbox.KindCopy, at)) == 0 {
		t.Fatalf("setup: the copy never landed after the start: %v", m.did)
	}
}

// The relay loses its answer to a body of a long copy under way, so the connector gives the
// copy up for the round and sends that body again in the next: a resend of one the
// connector never heard answered is fresh (see simPut.repeat), and the copy goes on going
// up (L1, L2).
func TestMailboxSimulatorALongCopyGoesOnAfterALostAnswer(t *testing.T) {
	m, p, from := longScene(t, 30)
	for i := 0; !slices.ContainsFunc(m.puts[from:], func(w simPut) bool { return w.kind == "body" && w.landed() }) || !m.wentLong(p); i++ {
		if i == 30 {
			t.Fatalf("setup: the copy didn't run long: %v", m.did)
		}
		m.write("coach")
		m.live(simTick)
	}
	m.setRelay("lose")
	for i := 0; !slices.ContainsFunc(m.puts[from:], func(w simPut) bool { return w.kind == "body" && w.mode == "lose" }); i++ {
		if i == 30 {
			t.Fatalf("setup: no body's answer was lost: %v", m.did)
		}
		m.live(simTick)
	}
	m.setRelay("")
	at := len(m.puts)
	m.writeTo(m.relayNow().Add(6 * mailboxPace))
	if len(m.landedFor(p, mailbox.KindCopy, at)) == 0 {
		t.Fatalf("setup: the copy never landed: %v", m.did)
	}
}

// The connector starts without its ledger mid long copy (a start from the ledger sends no
// probe) and stops between its probe's answer and that round's settle (sim.cut), so the
// round after sends the bodies that landed in the cut round again, each a repeat (see
// simPut.repeat): its pace may go dry, excused by the cap (L1's b) and counted by L2, and
// the copy goes on going up within its bound.
func TestMailboxSimulatorALongCopyGoesOnAfterACrashBeforeSettle(t *testing.T) {
	m, p, from := longScene(t, 30)
	for i := 0; !slices.ContainsFunc(m.puts[from:], func(w simPut) bool { return w.kind == "body" && w.landed() }) || !m.wentLong(p); i++ {
		if i == 30 {
			t.Fatalf("setup: the copy didn't run long: %v", m.did)
		}
		m.write("coach")
		m.live(simTick)
	}
	m.writeTo(m.relayNow().Add(3 * time.Minute))
	at := len(m.puts)
	m.restart(true, false)
	cut := func() bool {
		return slices.ContainsFunc(m.did, func(d string) bool { return strings.Contains(d, "stops between") })
	}
	for i := 0; !cut(); i++ {
		if i == 20 {
			t.Fatalf("setup: the probe's round was never cut: %v", m.did)
		}
		m.crash = 1 // the probe's round stops after its answer (see put); watch clears it on a round without one
		m.live(simTick)
	}
	m.writeTo(m.relayNow().Add(8 * mailboxPace))
	if !slices.ContainsFunc(m.puts[at:], func(w simPut) bool { return w.repeat }) || len(m.landedFor(p, mailbox.KindCopy, at)) == 0 {
		t.Fatalf("setup: no body went again as a repeat after the cut, or the copy never landed: %v", m.did)
	}
}

// Two owner phones open twelve scripts each on a slow link with a pace's share of 6 to the
// day's end, which one copy of thirteen writes overdraws, so each pace's owner floor lets one
// of their copies go. The one held waits its
// turn behind the other's (excuse c), and the turn rule gives it the next pace's floor, so
// neither goes past its bound (L2).
func TestMailboxSimulatorTwoLongCopiesTakeTurnsUnderASpentShare(t *testing.T) {
	m, p, first := dueScene(t, 11*time.Minute)
	m.newOwnerPhone()
	q := m.phones[len(m.phones)-1]
	m.writeTo(first.at.Truncate(mailboxPace).Add(2*mailboxPace + 5*time.Minute))
	m.slow = 110 * time.Second
	m.opened(p, 12)
	m.opened(q, 12)
	pace := m.relayNow().Truncate(mailboxPace)
	day := m.relayNow().UTC().Truncate(24 * time.Hour)
	m.relay.mu.Lock()
	m.relay.writes = m.relay.wrote[day] + 6*int(day.Add(24*time.Hour).Sub(pace)/mailboxPace) // a pace's share of 6 to the day's end
	m.relay.mu.Unlock()
	from := len(m.puts)
	m.write("coach")
	m.live(14 * mailboxPace)
	if !m.short.IsZero() || !m.wentLong(p) || !m.wentLong(q) || len(m.landedFor(p, mailbox.KindCopy, from)) == 0 || len(m.landedFor(q, mailbox.KindCopy, from)) == 0 {
		t.Fatalf("setup: short %t, long %t %t, landed %d %d: %v", !m.short.IsZero(), m.wentLong(p), m.wentLong(q), len(m.landedFor(p, mailbox.KindCopy, from)), len(m.landedFor(q, mailbox.KindCopy, from)), m.did)
	}
}

// A guest's copy whose every write the relay cuts fails on a slow link until its retries come
// half an hour and more apart, and another guest's long copy of thirty-six scripts goes
// beside it, with the day's writes sixteen past a share of 1 to its end: the share is 2 until
// the long copy has overdrawn its paces, and 1 after. The cut copy's write is its pace's first
// guest write. store charges it to the pace as a refusal and stamps the guests' floor, which
// in a pace of 2 leaves the long copy, part way up, one write, and it goes on (room1 holds it
// there), and in a pace of 1 none: that pace goes dry for it, and only the share spent, with
// the cut write charged as store charges it, lets it go (L1's excuse c).
func TestMailboxSimulatorALongCopyGoesOnBesideACutWrite(t *testing.T) {
	m := newSim(t, 1)
	m.skew = 0
	m.relay.mu.Lock()
	m.relay.writes = 100_000
	m.relay.mu.Unlock()
	m.startAt = "/"
	h := m.guest()
	g := m.guest()
	m.write("coach")
	m.live(5 * time.Hour) // past the relay's 00:00, so the day's writes cover the copies due
	m.slow = 110 * time.Second
	m.mu.Lock()
	m.failSlot = slotOf(m.t, h.device)
	m.mu.Unlock()
	m.opened(h, 2)
	m.write("coach")
	m.live(50 * time.Minute)
	// The day's writes come down before the cut copy has failed an hour, so convergence counts
	// its wait from then as one the share excuses (see converge). Cut writes spend none of them.
	pace := m.relayNow().Add(5 * time.Minute).Truncate(mailboxPace) // the pace about to begin
	day := m.relayNow().UTC().Truncate(24 * time.Hour)
	m.relay.mu.Lock()
	m.relay.writes = m.relay.wrote[day] + int(day.Add(24*time.Hour).Sub(pace)/mailboxPace) + 16
	m.relay.mu.Unlock()
	m.writeTo(pace)
	m.opened(g, 36)
	from := len(m.puts)
	m.write("coach")
	long := false
	for range 3 * 60 {
		m.live(time.Minute)
		long = long || m.wentLong(g) // landing clears it
	}
	key, dry, room := slotOf(m.t, g.device), false, false
	stats, _ := m.paceStats(byAnswer)
	gs := func(v simPut) bool { return v.slot == key || slices.Contains(v.namers, key) }
	for i, w := range m.puts[from:] {
		pace := w.at.Truncate(mailboxPace)
		if !w.cut || stats[pace] == nil {
			continue
		}
		in := func(v simPut) bool { return v.at.Truncate(mailboxPace).Equal(pace) && gs(v) }
		switch share(pace, stats[pace].left) {
		case 1:
			dry = dry || !slices.ContainsFunc(m.puts[from:], in)
		case 2: // the cut write first in the pace, the long copy part way up and going on after it
			room = room || !slices.ContainsFunc(m.puts[from:from+i], in) && slices.ContainsFunc(m.puts[from+i:], in) && slices.ContainsFunc(m.puts[from:from+i], gs)
		}
	}
	if !m.short.IsZero() || !dry || !room || !long || len(m.landedFor(g, mailbox.KindCopy, from)) == 0 {
		t.Fatalf("setup: short %t, a dry pace of 1 beside a cut %t, a pace of 2 the copy went on in past a cut %t, long %t, landed %d: %v", !m.short.IsZero(), dry, room, long, len(m.landedFor(g, mailbox.KindCopy, from)), m.did)
	}
}

// The owner's two phones, one person, open the app on a slow link, and the first opens twelve
// new scripts too. Their copies share every body but the scripts', so the first phone's copy,
// ahead by its turn, puts the bodies the second's needs, and the second's has only its
// manifest to send, no write of its own leaving in the round. Past the cap store stops that
// manifest (boxRound.store), and it goes in a round after (the direct cap check).
func TestMailboxSimulatorPastTheCapAManifestOnlyCopyWaits(t *testing.T) {
	m := newSim(t, 1)
	m.skew = 0
	m.relay.mu.Lock()
	m.relay.writes = 100_000
	m.relay.mu.Unlock()
	m.startAt = "/"
	var phones [2]*simPhone
	for i := range phones {
		m.made++
		phones[i] = m.register(Identity{Login: ownerID.Login, Name: "Alex", DeviceID: fmt.Sprintf("nOwner%d", m.made)}, "Alex", "")
		m.write("coach")
		m.live(20 * time.Minute)
	}
	m.live(6 * time.Minute) // the third round from the write then starts as a pace does, and ends in it
	m.slow = 110 * time.Second
	m.opened(phones[0], 17)
	from := len(m.puts)
	m.write("coach")
	m.live(2 * time.Hour)
	one, two := slotOf(m.t, phones[0].device), slotOf(m.t, phones[1].device)
	shared := false
	for _, r := range m.timed {
		puts := m.puts[r.first:r.last]
		shared = shared || r.first >= from && m.capped(r) && slices.ContainsFunc(puts, func(w simPut) bool {
			return w.kind == "body" && slices.Contains(w.namers, one) && slices.Contains(w.namers, two)
		}) && !slices.ContainsFunc(puts, func(w simPut) bool { return w.kind != "body" && w.slot == two })
	}
	if !shared || len(m.landedFor(phones[0], mailbox.KindCopy, from)) == 0 || len(m.landedFor(phones[1], mailbox.KindCopy, from)) == 0 {
		t.Fatalf("setup: a capped round put a body both copies name and not the second's manifest %t, and both landed: %v", shared, m.did)
	}
}

// The relay's clock drifts 10 minutes back while the long copy of
// TestMailboxSimulatorALongCopyGoesUpEveryPace is under way, into the pace before: the pace
// it comes back into is skipped (L1's excuse a), and the copy goes on going up in the paces
// after it.
func TestMailboxSimulatorALongCopyGoesUpAcrossADriftBack(t *testing.T) {
	m, p, from := longScene(t, 30)
	for i := 0; !m.wentLong(p); i++ {
		if i == 30 {
			t.Fatalf("setup: the copy didn't run long: %v", m.did)
		}
		m.write("coach")
		m.live(simTick)
	}
	was := m.relayNow()
	m.drift(-10 * time.Minute)
	if !m.relayNow().Truncate(mailboxPace).Before(was.Truncate(mailboxPace)) {
		t.Fatalf("setup: the drift left the relay's clock in the pace it read: %v", m.did)
	}
	m.writeTo(was.Add(6 * mailboxPace))
	if len(m.landedFor(p, mailbox.KindCopy, from)) == 0 {
		t.Fatalf("setup: the copy never landed: %v", m.did)
	}
}

// A guest's phone opens twenty scripts of its own on a slow link and its copy runs long. The
// owner's phone then opens forty, and send puts the owner's copy ahead of the guest's in each
// round: the owner's bodies fill the rounds back to back, each cut by the cap between two
// bodies, and the guest's paces between go dry with the link jammed (L1's excuse b).
func TestMailboxSimulatorAGuestsLongCopyWaitsBehindAnOwnersLonger(t *testing.T) {
	m := newSim(t, 1)
	m.skew = 0
	m.relay.mu.Lock()
	m.relay.writes = 100_000
	m.relay.mu.Unlock()
	m.startAt = "/"
	m.made++
	o := m.register(Identity{Login: ownerID.Login, Name: "Alex", DeviceID: fmt.Sprintf("nOwner%d", m.made)}, "Alex", "")
	g := m.guest()
	m.write("coach")
	m.live(20 * time.Minute)
	m.slow = 110 * time.Second
	m.opened(g, 20)
	from := len(m.puts)
	m.write("coach")
	for i := 0; !m.wentLong(g); i++ {
		if i == 30 {
			t.Fatalf("setup: the guest's copy didn't run long: %v", m.did)
		}
		m.write("coach")
		m.live(simTick)
	}
	m.opened(o, 40)
	m.write("coach")
	m.live(4 * time.Hour)
	if len(m.landedFor(g, mailbox.KindCopy, from)) == 0 || len(m.landedFor(o, mailbox.KindCopy, from)) == 0 {
		t.Fatalf("setup: the owner's and the guest's copies didn't both land: %v", m.did)
	}
}

// An owner's phone opens thirty scripts on a slow link and a guest's twelve, with a pace's
// share of 6 to the day's end. The owner's copy goes first and the cap cuts it each round. In
// a pace two rounds begin in, the first's writes spend the share and the owners' floor, so
// send holds the owner's copy to the next pace while the guests' floor lets the guest's copy
// fill the second, capped, alone, and the owner's goes first in the next pace's first
// round. A capped round of guests' copies alone takes no owner's pace for L1's excuse (b)
// (see guestsFilled), and this honest hold reds nothing: the owner's paces are wet.
func TestMailboxSimulatorAnOwnersCutCopyWaitsOutItsPaceBesideAGuests(t *testing.T) {
	m := newSim(t, 1)
	m.skew = 0
	m.relay.mu.Lock()
	m.relay.writes = 100_000
	m.relay.mu.Unlock()
	m.startAt = "/"
	m.made++
	o := m.register(Identity{Login: ownerID.Login, Name: "Alex", DeviceID: fmt.Sprintf("nOwner%d", m.made)}, "Alex", "")
	g := m.guest()
	m.write("coach")
	m.live(5 * time.Hour) // past the relay's 00:00, so the day's writes cover the copies due
	m.slow = 110 * time.Second
	m.opened(o, 30)
	m.opened(g, 12)
	pace := m.relayNow().Truncate(mailboxPace)
	day := m.relayNow().UTC().Truncate(24 * time.Hour)
	m.relay.mu.Lock()
	m.relay.writes = m.relay.wrote[day] + 6*int(day.Add(24*time.Hour).Sub(pace)/mailboxPace) // a pace's share of 6 to the day's end
	m.relay.mu.Unlock()
	from := len(m.puts)
	m.write("coach")
	m.live(14 * mailboxPace)
	ok, gk := slotOf(m.t, o.device), slotOf(m.t, g.device)
	names := func(w simPut, key string) bool { return w.slot == key || slices.Contains(w.namers, key) }
	guests := func(r simRound) bool {
		return m.capped(r) && !slices.ContainsFunc(m.puts[r.first:r.last], func(w simPut) bool {
			return w.kind == "body" && slices.ContainsFunc(w.namers, func(k string) bool { return k != gk }) || w.kind != "body" && w.slot != gk
		})
	}
	shape := false // the owner's copy cut in a pace, a capped round of the guest's alone after it there, and the owner's first in the next pace's first round
	for i, r := range m.timed {
		at := r.from.Add(r.rel).Truncate(mailboxPace)
		if r.first < from || !m.capped(r) || !slices.ContainsFunc(m.puts[r.first:r.last], func(w simPut) bool { return names(w, ok) }) {
			continue
		}
		j := slices.IndexFunc(m.timed[i+1:], func(q simRound) bool { return q.from.Add(q.rel).Truncate(mailboxPace).Equal(at) && guests(q) })
		k := slices.IndexFunc(m.timed[i+1:], func(q simRound) bool { return !q.from.Add(q.rel).Truncate(mailboxPace).Before(at.Add(mailboxPace)) })
		if j >= 0 && k > j && m.timed[i+1+k].last > m.timed[i+1+k].first && names(m.puts[m.timed[i+1+k].first], ok) && m.timed[i+1+k].from.Add(m.timed[i+1+k].rel).Truncate(mailboxPace).Equal(at.Add(mailboxPace)) {
			shape = true
		}
	}
	if !m.short.IsZero() || !shape || !m.wentLong(o) || len(m.landedFor(o, mailbox.KindCopy, from)) == 0 || len(m.landedFor(g, mailbox.KindCopy, from)) == 0 {
		t.Fatalf("setup: short %t, the shape %t, long %t, landed %d %d: %v", !m.short.IsZero(), shape, m.wentLong(o), len(m.landedFor(o, mailbox.KindCopy, from)), len(m.landedFor(g, mailbox.KindCopy, from)), m.did)
	}
}

// Three owner phones and a guest's on a slow link, with a share of 3 for each pace to the
// day's end. The round before a pace's end sends one owner's copy and moves the other two
// past it, and then the first owner and the guest both open a new script, so the round after
// has a body the first owner's copy and the guest's both name. Send puts the owners' copies
// first, so the body goes with the first owner's, and the next-round rule classes it by the
// copy it went with (see spentBefore). A connector that holds the moved owners' copies in the
// round after while the share has room sends the body with the guest's copy instead, and the
// rule counts it as the guest's write: the moved copy's share isn't spent, so invariant 1
// reds.
func TestMailboxSimulatorAMovedOwnersCopyGetsNoPassFromABodyAGuestsCopyCarried(t *testing.T) {
	m := newSim(t, 2)
	m.skew = 0
	m.relay.mu.Lock()
	m.relay.writes = 100_000
	m.relay.mu.Unlock()
	m.newOwnerPhone()
	m.live(simTick)
	m.newOwnerPhone()
	m.live(simTick)
	m.write("coach")
	m.live(simTick)
	m.newOwnerPhone()
	m.live(simTick)
	g := m.guest()
	m.live(simTick)
	a := m.phones[0]
	m.live(25 * time.Minute)
	pace := m.relayNow().Truncate(mailboxPace).Add(mailboxPace)
	end := pace.Add(mailboxPace)
	for m.relayNow().Before(pace.Add(-5 * simTick)) {
		m.live(simTick)
	}
	m.write("coach")
	m.live(2 * simTick)
	m.write("coach")
	m.live(simTick)
	day := end.UTC().Truncate(24 * time.Hour)
	m.relay.mu.Lock()
	m.relay.writes = m.relay.wrote[day] + 3*int(day.Add(24*time.Hour).Sub(end)/mailboxPace)
	m.relay.mu.Unlock()
	m.slow = 150 * time.Second
	for m.relayNow().Before(end) {
		m.write("coach")
		m.live(simTick)
	}
	ak, gk := slotOf(t, a.device), slotOf(t, g.device)
	if n := m.next; n == nil || n.s != m.slots[ak] {
		t.Fatalf("setup: the round before the pace's end moved no copy of the first owner's past it: %v", m.did)
	}
	m.opened(a, 1)
	m.opens(g)
	m.send("coach", g.dev, http.MethodGet, m.lastLoaded(), "")
	from := len(m.puts)
	m.live(simTick)
	m.writeTo(end.Add(mailboxPace + 2*simTick))
	if !slices.ContainsFunc(m.puts[from:], func(w simPut) bool {
		return w.kind == "body" && slices.Contains(w.namers, ak) && slices.Contains(w.namers, gk)
	}) {
		t.Fatalf("setup: no body both the first owner's copy and the guest's name went after the moving round: %v", m.did)
	}
}

// Three guests' phones take their first copies a round apart. The first then joins the
// second's person and takes a new key while push.json can't be saved, so the connector
// answers it 500 and copies to its new slot unfollowed (see newKey). The second opens a new
// script, and in the next pace, whose share is 3, the denied slot goes first, never tried,
// with the new body and its manifest. That body is the second guest's copy's too, which is
// held to the next pace and goes there ahead of the third's, by their phones' own tries. A
// body the denied slot put is no try of the followed phone's whose slot also names it: which
// copy it went with is unknown until that phone's next write (item 47's fourth place, seed
// 9700589).
func TestMailboxSimulatorADeniedSlotsBodyIsNoFollowedGuestsTry(t *testing.T) {
	m := newSim(t, 1)
	m.skew = 0
	m.relay.mu.Lock()
	m.relay.writes = 100_000
	m.relay.mu.Unlock()
	m.startAt = "/"
	z := m.guest()
	m.write("coach")
	m.live(2 * time.Minute)
	y := m.guest()
	m.live(2 * time.Minute)
	x := m.guest()
	m.live(2 * time.Minute)
	pace := m.relayNow().Truncate(mailboxPace).Add(mailboxPace)
	for m.relayNow().Before(pace.Add(-simTick)) {
		m.live(simTick)
	}
	if _, err := m.d.moveDevice(z.dev.DeviceID, guestRef{Person: y.person}); err != nil {
		t.Fatal(err)
	}
	m.moved[m.personOf(z)], m.moved[m.personOf(y)] = true, true
	z.person = y.person
	m.disk("push.json")
	m.newKey(z)
	m.disk("push.json")
	m.mu.Lock()
	denied := slices.Collect(maps.Keys(m.denied))
	m.mu.Unlock()
	if len(denied) != 1 {
		t.Fatalf("setup: %d slots denied, want the new key's: %v", len(denied), m.did)
	}
	m.opened(y, 1)
	day := pace.UTC().Truncate(24 * time.Hour)
	m.relay.mu.Lock()
	m.relay.writes = m.relay.wrote[day] + 3*int(day.Add(24*time.Hour).Sub(pace)/mailboxPace)
	m.relay.mu.Unlock()
	from := len(m.puts)
	m.live(pace.Add(mailboxPace + 2*simTick).Sub(m.relayNow()))
	yk := slotOf(t, y.device)
	together := func(from int) bool {
		ys, xs := m.landedFor(y, mailbox.KindCopy, from), m.landedFor(x, mailbox.KindCopy, from)
		return len(ys) == 1 && len(xs) == 1 && ys[0].round == xs[0].round
	}
	if !slices.ContainsFunc(m.puts[from:], func(w simPut) bool {
		return w.kind == "body" && slices.Contains(w.namers, yk) && slices.Contains(w.namers, denied[0]) && w.clock.Before(pace.Add(mailboxPace))
	}) || !together(from) {
		t.Fatalf("setup: no body the denied slot and the second guest's both name went in the first pace, or the second and third guests' copies didn't land in one round in the next: %v", m.did)
	}
	// A pace later the second guest opens another script and the app is written, so the
	// second and third guests' copies go in one round with both tries known, and the second's
	// has the more bodies. A connector that ranks them by Turn alone sends the third's first,
	// and the scene reds.
	m.relay.mu.Lock()
	m.relay.writes = 100_000
	m.relay.mu.Unlock()
	m.live(mailboxPace)
	m.opened(y, 2)
	m.write("coach")
	from = len(m.puts)
	m.live(2 * simTick)
	if !together(from) {
		t.Fatalf("setup: the second and third guests' next copies didn't land in one round: %v", m.did)
	}
}

// The connector starts again without mailbox.json while the guest's long copy of
// TestMailboxSimulatorAGuestsLongCopyWaitsBehindAnOwnersLonger waits behind the owner's, two
// rounds after the owner's copy first has bodies on the relay (see partUp). The rebuild
// puts the owner's bodies under new names, though the relay holds some under the old ones,
// so the guest's paces they fill are jammed ahead of it (L2), and both copies land. The
// rebuild's last round in the 21:15 pace hands the guest's copy on, unrecorded since the
// round puts no index, so the pace reds once in the class rebuild-round-unexcused (see
// rebuildIn). The scene expects exactly that red, once, and reds if it never comes, which
// it will once item 41 of the after-1.1.0 list (recording a hand-on in a rebuild round) is
// built: then the expectation goes.
func TestMailboxSimulatorAGuestsLongCopyWaitsBehindAnOwnersAcrossALedgerLoss(t *testing.T) {
	m := newSim(t, 1)
	m.skew = 0
	m.relay.mu.Lock()
	m.relay.writes = 100_000
	m.relay.mu.Unlock()
	m.startAt = "/"
	m.made++
	o := m.register(Identity{Login: ownerID.Login, Name: "Alex", DeviceID: fmt.Sprintf("nOwner%d", m.made)}, "Alex", "")
	g := m.guest()
	m.write("coach")
	m.live(20 * time.Minute)
	m.slow = 110 * time.Second
	m.opened(g, 20)
	from := len(m.puts)
	m.write("coach")
	for i := 0; !m.partUp(g, from); i++ {
		if i == 30 {
			t.Fatalf("setup: the guest's copy didn't go part way up: %v", m.did)
		}
		m.write("coach")
		m.live(simTick)
	}
	m.opened(o, 40)
	owner := len(m.puts)
	m.write("coach")
	for i := 0; !m.partUp(o, owner); i++ {
		if i == 60 {
			t.Fatalf("setup: the owner's copy didn't go part way up: %v", m.did)
		}
		m.live(simTick)
	}
	m.live(2 * roundTimeout)
	m.restart(true, false)
	m.expected = "pace Sep 28 21:15, slot nG2: stale since 19:36:05, its copy longer than one round, and no more of it went up new than again in the pace (L1, invariant 1) (a rebuild round in the pace)"
	m.live(5 * time.Hour)
	if m.expected != "" {
		t.Errorf("the expected red never came: %s", m.expected)
	}
	if len(m.landedFor(g, mailbox.KindCopy, from)) == 0 || len(m.landedFor(o, mailbox.KindCopy, from)) == 0 {
		t.Fatalf("setup: the owner's and the guest's copies didn't both land: %v", m.did)
	}
}

// An owner's phone's copy lands, and the sync then finds that phone gone: its removal lands,
// no slot names its bodies, so settle forgets them and the next index drops them from the
// relay (seed 9205232). On a slow link a new owner's phone then needs the same bodies, and
// a guest's first copy waits behind them across capped rounds. Those bodies go up again
// under new names, but new to the relay, so they are no resend (see simPut.resent), and the
// guest's copy lands without a red. A judge that took the connector's word for what landed
// before calls them resent and reds invariant 2.
func TestMailboxSimulatorBodiesTheRelayDroppedGoUpNewAheadOfAGuestsCopy(t *testing.T) {
	m := newSim(t, 1)
	m.skew = 0
	m.relay.mu.Lock()
	m.relay.writes = 100_000
	m.relay.mu.Unlock()
	m.made++
	o := m.register(Identity{Login: ownerID.Login, Name: "Alex", DeviceID: fmt.Sprintf("nOwner%d", m.made)}, "Alex", "")
	m.opened(o, 40)
	m.write("coach")
	m.live(10 * time.Minute)
	if len(m.landedFor(o, mailbox.KindCopy, 0)) == 0 {
		t.Fatalf("setup: the owner's copy didn't land: %v", m.did)
	}
	m.loseOf(o)
	m.live(2 * time.Hour)
	var held []string
	m.relay.mu.Lock()
	for _, names := range m.sent {
		for _, name := range names {
			if _, ok := m.relay.box[name]; ok {
				held = append(held, name)
			}
		}
	}
	m.relay.mu.Unlock()
	if len(held) > 0 {
		t.Fatalf("setup: the relay still holds %v after the owner's phone went: %v", held, m.did)
	}
	m.slow = 87 * time.Second
	from := len(m.puts)
	g := m.guest()
	m.newOwnerPhone()
	m.live(3 * time.Hour)
	if !slices.ContainsFunc(slices.Collect(maps.Values(m.sent)), func(names []string) bool { return len(names) > 1 }) {
		t.Fatalf("setup: no body of the first owner's phone's copy went up again: %v", m.did)
	}
	if len(m.landedFor(g, mailbox.KindCopy, from)) == 0 {
		t.Fatalf("setup: the guest's copy didn't land: %v", m.did)
	}
}

// The seqs lead the clock after an index the relay holds days ahead, and Keep Warm leaves
// guests out while mailbox.json can't be saved, so the guest's off lands unsaved. The guest
// is removed while the relay answers busy, and a start reads the last save, which holds the
// guest's copy: the removal draws the seq the off went under, and its first try is answered
// busy too (seed 9741813). When the relay answers again, it answers the removal stale at that
// seq. That answer is no landing: the removal goes again past it and lands, so the guest's
// slot holds removed. A connector that reads the stale answer as its resend's landing books
// removed while the relay keeps off, and answered reds. One road stays open: when the save
// holds a revocation that a different one, landed unsaved, went over, and the saved one is
// wanted again, its Sum matches the save's, so nothing goes.
func TestMailboxSimulatorAStaleAnswerAtARemovalsOwnSeqIsNoLanding(t *testing.T) {
	m := newSim(t, 1)
	m.skew = 0
	m.relay.mu.Lock()
	m.relay.writes = 100_000
	m.relay.mu.Unlock()
	g := m.guest()
	m.write("coach")
	m.live(2 * time.Minute)
	m.note("the relay's index seq is days ahead")
	seq := max(m.d.pilot.box.seq, m.clock.now().UnixMilli()) + (49 * time.Hour).Milliseconds()
	m.relay.mu.Lock()
	m.relay.indexed[m.d.pilot.connectorID()] = seq
	m.relay.mu.Unlock()
	m.write("coach")
	m.live(10 * time.Minute)
	slot := slotName(g.device)
	if man, ok := m.peek(g); !ok || man.Kind != mailbox.KindCopy || m.d.pilot.box.seq < m.clock.now().Add(24*time.Hour).UnixMilli() {
		t.Fatalf("setup: the guest's slot holds %q, the seqs at %d against the clock's %d: %v", man.Kind, m.d.pilot.box.seq, m.clock.now().UnixMilli(), m.did)
	}
	m.disk("mailbox.json")
	puts := len(m.puts)
	m.setKeepWarm(keepWarmOwner)
	m.live(2 * time.Minute)
	offs := m.landedFor(g, mailbox.KindOff, puts)
	if len(offs) != 1 || !offs[0].unsaved {
		t.Fatalf("setup: %d offs landed, want one unsaved: %v", len(offs), m.did)
	}
	m.relay.mu.Lock()
	off := m.relay.seqs[slot]
	m.relay.mu.Unlock()
	m.setRelay("busy")
	m.drop(g)
	m.live(2 * time.Minute)
	m.restart(false, true)
	m.disk("mailbox.json")
	puts = len(m.puts)
	m.live(mailboxRetry + 2*time.Minute)
	busy := slices.IndexFunc(m.puts[puts:], func(w simPut) bool { return w.slot == slot && w.kind == mailbox.KindRemoved && w.busy })
	if rec := m.d.pilot.box.ledger.Read().Slots[slot]; busy < 0 || rec.RevSeq != off {
		t.Fatalf("setup: the removal went busy %v under %d after the start, want the off's %d: %v", busy >= 0, rec.RevSeq, off, m.did)
	}
	m.setRelay("")
	puts = len(m.puts)
	m.live(mailboxRetry + 2*time.Minute)
	if !slices.ContainsFunc(m.puts[puts:], func(w simPut) bool { return w.slot == slot && w.kind == mailbox.KindRemoved && w.stale && w.equal }) {
		t.Fatalf("setup: the relay never answered the removal stale at the off's seq: %v", m.did)
	}
	// An owner's phone past the stale answer's wait, whose copy brings a round the relay
	// answers, which answered judges.
	m.live(mailboxRetry)
	m.newOwnerPhone()
	m.live(2 * time.Minute)
	if man, ok := m.peek(g); !ok || man.Kind != mailbox.KindRemoved {
		t.Errorf("the guest's slot holds %q, want removed: %v", man.Kind, m.did)
	}
}

// A guest is removed while the relay stores every write and loses its answer, but answers
// its reads. The first try is stored, and the next, a retry on, is answered stale at the seq
// the first went under: the connector reads the slot back, finds the try it sent and books
// it as the removal's landing. That is one stored write, the one the cost property counts,
// one wake at the booking, carrying the bytes the relay holds, and nothing more to the slot.
func TestMailboxSimulatorARemovalWhoseAnswerIsLostIsBookedAtItsReadBack(t *testing.T) {
	m := newSim(t, 1)
	m.skew = 0
	m.relay.mu.Lock()
	m.relay.writes = 100_000
	m.relay.mu.Unlock()
	g := m.guest()
	m.write("coach")
	m.live(2 * time.Minute)
	if man, ok := m.peek(g); !ok || man.Kind != mailbox.KindCopy {
		t.Fatalf("setup: the guest's slot holds %q, want a copy: %v", man.Kind, m.did)
	}
	slot, wakes, puts := slotName(g.device), len(m.wakes[g.token]), len(m.puts)
	removals := func() []simPut {
		return slices.DeleteFunc(slices.Clone(m.puts[puts:]), func(w simPut) bool { return w.slot != slot || w.kind != mailbox.KindRemoved })
	}
	m.setRelay("lose")
	m.relay.mu.Lock()
	m.readsLost = false
	m.relay.mu.Unlock()
	from := m.requests()
	m.drop(g)
	m.live(mailboxRetry + 2*time.Minute)
	if w := removals(); len(w) != 2 || !w[0].stored() || w[0].landed() || !w[1].booked || w[1].at.Sub(w[0].at) < mailboxRetry {
		t.Fatalf("setup: the removal went %d times, want a stored try whose answer was lost, then a stale answer a retry on booked as its landing: %v", len(w), m.did)
	}
	if n := len(m.landedFor(g, mailbox.KindRemoved, puts)); n != 1 {
		t.Errorf("the removal landed %d times, want once, at its booking: %v", n, m.did)
	}
	if n := len(m.wakes[g.token]) - wakes; n != 1 {
		t.Errorf("%d wakes went for the removal, want one at its booking", n)
	}
	if records := m.wakesOf(g.phone, from); len(records) != 1 || !m.carries(g, records[0]) {
		t.Errorf("the booking's wakes carry %d records, want one, the object the relay holds", len(records))
	}
	m.setRelay("")
	m.live(time.Hour)
	if man, ok := m.peek(g); !ok || man.Kind != mailbox.KindRemoved || len(removals()) != 2 {
		t.Errorf("the guest's slot holds %q, want removed, with %d more PUTs to it after the booking: %v", man.Kind, len(removals())-2, m.did)
	}
}

// A guest is removed while the relay stores every write and loses its answer, and loses the
// answers to its reads too, four tries running, then answers. Each try after the first is
// answered stale at the seq the last went under, reads nothing back and goes again past it: a charged write whose answer is lost, which the cost property
// never counts. That is 12 charged writes an hour at a slot, or 24 once the day's refunds are
// spent, since each round's stale then costs a write too, and the day's writes cap it. No wake
// goes for the whole fault, only one when an answer is heard: the record sits on the relay all
// the while, so the phone takes it at its next fetch. Nothing goes to the slot after.
func TestMailboxSimulatorARemovalWhoseAnswersAreLostGoesAgainEachTry(t *testing.T) {
	m := newSim(t, 1)
	m.skew = 0
	m.relay.mu.Lock()
	m.relay.writes = 100_000
	m.relay.mu.Unlock()
	g := m.guest()
	m.write("coach")
	m.live(2 * time.Minute)
	if man, ok := m.peek(g); !ok || man.Kind != mailbox.KindCopy {
		t.Fatalf("setup: the guest's slot holds %q, want a copy: %v", man.Kind, m.did)
	}
	waits := []time.Duration{mailboxRetry, mailboxRetry, mailboxRetry} // between the lost tries
	slot, wakes, puts := slotName(g.device), len(m.wakes[g.token]), len(m.puts)
	removals := func() []simPut {
		return slices.DeleteFunc(slices.Clone(m.puts[puts:]), func(w simPut) bool { return w.slot != slot || w.kind != mailbox.KindRemoved })
	}
	tries := func() []simPut {
		return slices.DeleteFunc(removals(), func(w simPut) bool { return w.again })
	}
	m.setRelay("lose")
	m.relay.mu.Lock()
	m.readsLost = true // its reads' answers are lost too, so no read finds the try
	m.relay.mu.Unlock()
	m.drop(g)
	for end := m.clock.now().Add(time.Hour); len(tries()) < len(waits)+1 && m.clock.now().Before(end); {
		m.live(time.Minute)
	}
	lost := removals()
	if len(tries()) != len(waits)+1 {
		t.Fatalf("setup: the removal went %d times in an hour with its answers lost, want %d: %v", len(tries()), len(waits)+1, m.did)
	}
	for i, w := range tries()[1:] {
		if gap := w.at.Sub(tries()[i].at); gap < waits[i] || gap > waits[i]+time.Minute {
			t.Errorf("try %d went %v after the last, want %v", i+2, gap, waits[i])
		}
	}
	for i, w := range lost {
		stale, charged := i%2 == 1, w.stored() && !w.landed() // a try's stale answer, or a write the cost property skips
		if w.stale != stale || charged == stale || w.again != (i > 0 && !stale) || w.again && w.copy != lost[i-1].copy {
			t.Errorf("the removal's PUT %d is stale %v, charged and uncounted %v, a resend %v of copy %d, want the first charged, then a stale answer and a charged resend of the same copy in turn: %v", i+1, w.stale, charged, w.again, w.copy, m.did)
		}
	}
	if n := len(m.wakes[g.token]) - wakes; n != 0 {
		t.Errorf("%d wakes went while the removal's answers were lost, want none", n)
	}
	m.setRelay("")
	m.live(mailboxRetry + time.Minute)
	if n := len(m.landedFor(g, mailbox.KindRemoved, puts)); n != 1 {
		t.Errorf("the removal landed %d times once the relay answered, want once: %v", n, m.did)
	}
	if n := len(m.wakes[g.token]) - wakes; n != 1 {
		t.Errorf("%d wakes went once the removal's answer was heard, want one", n)
	}
	sent := len(removals())
	m.live(time.Hour)
	if man, ok := m.peek(g); !ok || man.Kind != mailbox.KindRemoved || len(removals()) != sent {
		t.Errorf("the guest's slot holds %q, want removed, with %d more PUTs to it after the landing: %v", man.Kind, len(removals())-sent, m.did)
	}
}

// takeUnder waits up to two paces for p's slot to hold a copy under the limit, and has the
// phone read it.
func (m *sim) takeUnder(p *simPhone, limit time.Duration) *simHeld {
	m.t.Helper()
	for end := m.clock.now().Add(2 * mailboxPace); ; m.live(time.Minute) {
		if man, ok := m.peek(p); ok && man.Kind == mailbox.KindCopy && man.MaxAge == int64(limit/time.Second) {
			break
		}
		if !m.clock.now().Before(end) {
			man, _ := m.peek(p)
			m.t.Fatalf("setup: two paces on, %s's slot holds a %q for %d seconds, want a copy for %v: %v", p.dev.DeviceID, man.Kind, man.MaxAge, limit, m.did)
		}
	}
	m.read(p)
	h := m.heldOf(p)
	if h.person != m.personOf(p) || h.limit != limit {
		m.t.Fatalf("setup: %s holds %q's copy for %v, want %q's for %v: %v", p.dev.DeviceID, h.person, h.limit, m.personOf(p), limit, m.did)
	}
	return h
}

// A copy under a 2-day limit shows until a second before its 2 days and is gone at them,
// and the copy its slot still holds, as old as its limit by then, is refused (the phones'
// spec, section 8).
func TestMailboxSimulatorCopyAgesByItsOwnLimit(t *testing.T) {
	m := newSim(t, 1)
	m.skew = 0
	m.relay.mu.Lock()
	m.relay.writes = 100_000
	m.relay.mu.Unlock()
	m.startAt = "/"
	m.setDays(2)
	g := m.guest()
	m.write("coach")
	limit := 2 * 24 * time.Hour
	h := m.takeUnder(g, limit)
	m.sleep(h.fetched.Add(limit - time.Second).Sub(m.realNow()))
	m.read(g)
	if v := heldView(*h, m.realNow()); h.person != m.personOf(g) || v.Person != h.person || v.MaxAge != 2*24*60*60 {
		t.Errorf("a second before its limit, the phone holds %q's copy and shows %+v, want %q's for 172800 seconds: %v", h.person, v, m.personOf(g), m.did)
	}
	m.sleep(time.Second)
	if v := heldView(*h, m.realNow()); v.Person != "" {
		t.Errorf("at its limit, the phone shows %+v, want no copy", v)
	}
	if why := m.takeInto(h, g, m.relay.object(slotName(g.device)), true); why != "copy older than its limit" || h.person != "" {
		t.Errorf("at its limit, the phone takes its slot's copy as %q and holds %q's copy, want it refused as older than its limit", why, h.person)
	}
}

// A copy under a shorter limit replaces one under a longer, and the reverse, and each ages
// by its own: 30 days, then 3, then 10.
func TestMailboxSimulatorCopyUnderAnotherLimitAgesByItsOwn(t *testing.T) {
	m := newSim(t, 1)
	m.skew = 0
	m.relay.mu.Lock()
	m.relay.writes = 100_000
	m.relay.mu.Unlock()
	m.startAt = "/"
	m.setDays(0)
	g := m.guest()
	m.write("coach")
	day := 24 * time.Hour
	shows := func(h *simHeld, at time.Duration) bool { return heldView(*h, h.fetched.Add(at)).Person != "" }
	if h := m.takeUnder(g, copyMaxAge); !shows(h, 30*day-time.Second) || shows(h, 30*day) {
		t.Errorf("the copy for 30 days shows until %v, want 30 days", h.limit)
	}
	m.setDays(3)
	if h := m.takeUnder(g, 3*day); !shows(h, 3*day-time.Second) || shows(h, 3*day) {
		t.Errorf("the copy for 3 days that replaced one for 30 shows at a second before 3 days %v and at 3 days %v, want true then false", shows(h, 3*day-time.Second), shows(h, 3*day))
	}
	m.setDays(10)
	if h := m.takeUnder(g, 10*day); !shows(h, 3*day) || !shows(h, 10*day-time.Second) || shows(h, 10*day) {
		t.Errorf("the copy for 10 days that replaced one for 3 shows at 3 days %v, a second before 10 days %v and at 10 days %v, want true, true, false", shows(h, 3*day), shows(h, 10*day-time.Second), shows(h, 10*day))
	}
}

// openInvite opens an invite no one claims, as invite does, and returns its starter's name.
func (m *sim) openInvite(name string) string {
	m.t.Helper()
	res, err := m.createInvite(name)
	if err != nil || !res.Invite.Signed {
		m.t.Fatalf("setup: the invite for %s: signed %v, %v", name, res.Invite.Signed, err)
	}
	link := m.follow(res)
	object, _ := seal.Starter(sha256.Sum256([]byte(link.Key)), link.Host)
	return push.BoxStarter + "/" + object
}

// starterIn opens the starter the relay holds at key, nil for none.
func (m *sim) starterIn(key string) *mailbox.Manifest {
	m.t.Helper()
	st, sealed := m.starterAt(key), m.relay.object(key)
	if st == nil || sealed == nil {
		return nil
	}
	plain, err := seal.OpenStarter(st.key, st.signer, sealed)
	var man mailbox.Manifest
	if err != nil || json.Unmarshal(plain, &man) != nil {
		m.t.Fatalf("the starter at %s: %v", key, err)
	}
	return &man
}

// The app's limit goes from 30 days to 5 under Keep Warm for everyone: the round the change
// pokes sends the owner's phone and the guest's their copies again for 5 days, and the open
// invite its starter, and once each phone takes its copy it ages by the 5 days.
func TestMailboxSimulatorLoweredLimitGoesToEverySlot(t *testing.T) {
	m := newSim(t, 1)
	m.skew = 0
	m.relay.mu.Lock()
	m.relay.writes = 100_000
	m.relay.mu.Unlock()
	m.startAt = "/"
	m.setDays(0)
	m.made++
	o := m.register(Identity{Login: ownerID.Login, Name: "Alex", DeviceID: fmt.Sprintf("nOwner%d", m.made)}, "Alex", "")
	g := m.guest()
	lee := m.openInvite("Lee")
	m.write("coach")
	month, days5 := int64(copyMaxAge/time.Second), int64(5*24*60*60)
	for _, p := range []*simPhone{o, g} {
		m.takeUnder(p, copyMaxAge)
	}
	if st := m.starterIn(lee); st == nil || len(st.Entries) == 0 || st.MaxAge != month {
		t.Fatalf("setup: Lee's starter is %+v, want one with entries for 30 days: %v", st, m.did)
	}
	rounds := len(m.timed)
	m.setDays(5)
	for len(m.timed) == rounds {
		m.live(simTick)
	}
	for _, p := range []*simPhone{o, g} {
		if man, ok := m.peek(p); !ok || man.Kind != mailbox.KindCopy || man.MaxAge != days5 {
			t.Errorf("after the round the change poked, %s's slot holds a %q for %d seconds, want a copy for %d: %v", p.dev.DeviceID, man.Kind, man.MaxAge, days5, m.did)
		}
	}
	if st := m.starterIn(lee); st == nil || len(st.Entries) == 0 || st.MaxAge != days5 {
		t.Errorf("after the round the change poked, Lee's starter is %+v, want one with entries for %d seconds: %v", st, days5, m.did)
	}
	for _, p := range []*simPhone{o, g} {
		m.read(p)
		if h := m.heldOf(p); h.limit != 5*24*time.Hour || heldView(*h, h.fetched.Add(5*24*time.Hour-time.Second)).Person == "" || heldView(*h, h.fetched.Add(5*24*time.Hour)).Person != "" {
			t.Errorf("%s holds %q's copy for %v, want it shown for 5 days and gone at them", p.dev.DeviceID, h.person, h.limit)
		}
	}
}

// Under a 7-day limit, the empty starter an invite takes its name with, a guest's removal,
// the owner's off and the empty starter that holds the invite's name once Keep Warm is off
// carry no limit, since a phone keeps nothing of them.
func TestMailboxSimulatorEmptyStartersAndRevocationsCarryNoLimit(t *testing.T) {
	m := newSim(t, 1)
	m.skew = 0
	m.relay.mu.Lock()
	m.relay.writes = 100_000
	m.relay.mu.Unlock()
	m.startAt = "/"
	m.setDays(7)
	m.made++
	o := m.register(Identity{Login: ownerID.Login, Name: "Alex", DeviceID: fmt.Sprintf("nOwner%d", m.made)}, "Alex", "")
	g := m.guest()
	lee := m.openInvite("Lee")
	if st := m.starterIn(lee); st == nil || len(st.Entries) != 0 || st.MaxAge != 0 {
		t.Errorf("the starter Lee's invite took its name with is %+v, want an empty one with no limit", st)
	}
	m.write("coach")
	for _, p := range []*simPhone{o, g} {
		m.takeUnder(p, 7*24*time.Hour)
	}
	m.drop(g)
	m.live(mailboxRetry)
	m.setKeepWarm(keepWarmOff)
	m.live(mailboxRetry)
	for p, kind := range map[*simPhone]string{g: mailbox.KindRemoved, o: mailbox.KindOff} {
		if man, ok := m.peek(p); !ok || man.Kind != kind || man.MaxAge != 0 {
			t.Errorf("%s's slot holds a %q for %d seconds, want a %q with no limit: %v", p.dev.DeviceID, man.Kind, man.MaxAge, kind, m.did)
		}
	}
	if st := m.starterIn(lee); st == nil || len(st.Entries) != 0 || st.MaxAge != 0 {
		t.Errorf("with Keep Warm off, Lee's starter is %+v, want an empty one with no limit: %v", st, m.did)
	}
}
