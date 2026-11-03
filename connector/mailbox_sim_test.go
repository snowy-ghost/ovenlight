package main

import (
	"encoding/json"
	"fmt"
	"math/rand/v2"
	"net/http"
	"os"
	"path/filepath"
	"slices"
	"strconv"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/snowy-ghost/ovenlight/connector/internal/mailbox"
	"github.com/snowy-ghost/ovenlight/connector/internal/push"
	"github.com/snowy-ghost/ovenlight/connector/seal"
)

// TestMailboxSimulator drives the mailbox through random sequences of what happens around
// it, against the fake relay and state files that fail to save on command, and checks its
// invariants after every step and once failures stop (the redesign plan's "Invariants").
// OVENLIGHT_MAILBOX_SIM is how many sequences run, and OVENLIGHT_MAILBOX_SEED the first's
// seed.
func TestMailboxSimulator(t *testing.T) {
	runs, first := 12, int64(1)
	if n, err := strconv.Atoi(os.Getenv("OVENLIGHT_MAILBOX_SIM")); err == nil {
		runs = n
	}
	if n, err := strconv.ParseInt(os.Getenv("OVENLIGHT_MAILBOX_SEED"), 10, 64); err == nil {
		first = n
	}
	for seed := first; seed < first+int64(runs); seed++ {
		t.Run(fmt.Sprint(seed), func(t *testing.T) {
			m := &sim{scene: newScene(t, keepWarmEveryone), rng: rand.New(rand.NewPCG(uint64(seed), 0)), failing: map[string][]byte{}, lost: map[string]bool{},
				copies: map[string][]time.Time{}, wakes: map[string][]time.Time{}, held: map[string]time.Time{}}
			m.relay.putHook = m.put
			for range 40 {
				m.step()
			}
			m.settle()
		})
	}
}

// sim is one sequence: the scene, what it did, and what it expects of each phone.
type sim struct {
	*scene
	rng     *rand.Rand
	did     []string          // each step, for a failure's report
	failing map[string][]byte // state files that can't be saved, each with what it held as last saved
	mode    string            // the relay's failure: "", "down", "cut", "lose", "full" or "spent"
	back    time.Duration     // how far the clock was set back in all: real time is the clock's plus this
	spent   time.Time         // the end of the relay's last day spent, which no write's answer brings back
	lost    map[string]bool   // devices deleted from the tailnet, which each guest sync finds
	phones  []*simPhone
	made    int                    // devices made, for fresh names
	seen    int                    // relay requests checked
	copies  map[string][]time.Time // the copies each device took since the last restart
	wakes   map[string][]time.Time // the wakes each token took since the last restart
	held    map[string]time.Time   // each signed invite's starter name the relay held, until its hold
	failed  bool
	// mu is held by put, which runs on the relay's goroutine and may outlive its request,
	// and by the steps where they change phones, copies or back.
	mu sync.Mutex
}

// simPhone is a registered phone, its person, and whether it still reaches the app.
type simPhone struct {
	*phone
	dev    Identity
	person string // the guest's person, "" for an owner's phone
	gone   int    // the relay request from which it gets no push, -1 while it reaches the app
	had    bool   // whether its slot has held a copy
}

func (m *sim) step() {
	switch k := m.rng.IntN(22); {
	case k < 2:
		m.guest()
	case k == 2:
		m.made++
		m.register(Identity{Login: ownerID.Login, Name: "Alex", DeviceID: fmt.Sprintf("nOwner%d", m.made)}, "Alex", "")
	case k == 3:
		m.remove()
	case k == 4:
		m.move()
	case k == 5:
		m.lose()
	case k < 8:
		m.note("write")
		m.write("coach")
	case k == 8:
		m.disk("mailbox.json")
	case k == 9:
		m.disk("push.json")
	case k < 12:
		m.setRelay([]string{"", "", "down", "cut", "lose", "full", "spent"}[m.rng.IntN(7)])
	case k == 12:
		m.restart()
	case k == 13:
		m.note("notify")
		m.d.notify(m.t.Context(), "coach", nil, true, "Hi", "", "/")
		m.d.heartbeat()
	case k == 14:
		if m.rng.IntN(2) == 0 {
			m.note("sleep")
			m.clock.add(time.Duration(1+m.rng.IntN(8)) * time.Hour)
		} else {
			m.note("clock set back")
			back := time.Duration(1+m.rng.IntN(10)) * time.Minute
			m.mu.Lock()
			m.back += back
			m.mu.Unlock()
			m.clock.add(-back)
		}
		m.live(time.Minute)
	case k == 20:
		m.invite()
	case k == 21:
		m.cancel()
	default:
		m.live(time.Duration(1+m.rng.IntN(20)) * time.Minute)
	}
	m.scan()
}

// invite opens an invite no one claims, whose starter the mailbox keeps.
func (m *sim) invite() {
	m.made++
	name := fmt.Sprintf("I%d", m.made)
	res, err := m.d.createInvite(guestRef{To: name}, "coach", "terminal", false)
	m.note("invite %s: signed %v, %v", name, res.Invite.Signed, err)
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
	_, err := m.d.cancelInvite(id)
	m.note("cancel %s: %v", id, err)
}

func (m *sim) note(format string, args ...any) {
	m.did = append(m.did, m.clock.now().Format("15:04 ")+fmt.Sprintf(format, args...))
}

// fail reports a broken invariant with the steps that led to it, once a sequence.
func (m *sim) fail(format string, args ...any) {
	m.t.Helper()
	if !m.failed {
		m.failed = true
		m.t.Errorf("%s\nsteps:\n  %s", fmt.Sprintf(format, args...), strings.Join(m.did, "\n  "))
	}
}

func (m *sim) guest() {
	m.made++
	name := fmt.Sprintf("G%d", m.made)
	dev := Identity{Tagged: true, Tags: []string{guestTag}, DeviceID: "n" + name, DeviceName: strings.ToLower(name) + "-phone"}
	m.register(dev, name, m.scene.guest("coach", name, dev))
}

// register has a phone register with the app and open it. One the connector answers with
// an error isn't followed: the phone would try again at its next start.
func (m *sim) register(dev Identity, name, person string) {
	dv := newDevice(m.t, fmt.Sprintf("%02x", m.made))
	rec := m.send("coach", dev, http.MethodPost, pushPath, dv.body(true))
	m.note("%s registers %s: %d", name, dev.DeviceID, rec.Code)
	if rec.Code != http.StatusOK {
		return
	}
	m.send("coach", dev, http.MethodGet, "/", "")
	m.mu.Lock()
	m.phones = append(m.phones, &simPhone{phone: &phone{device: dv, app: "coach", name: name, want: mailbox.KindCopy}, dev: dev, person: person, gone: -1})
	m.mu.Unlock()
}

// pick is a phone that still reaches the app, a guest's or the owner's, or nil.
func (m *sim) pick(guest bool) *simPhone {
	var out []*simPhone
	for _, p := range m.phones {
		if p.gone < 0 && (p.person != "") == guest {
			out = append(out, p)
		}
	}
	if len(out) == 0 {
		return nil
	}
	return out[m.rng.IntN(len(out))]
}

func (m *sim) remove() {
	p := m.pick(true)
	if p == nil {
		return
	}
	m.note("remove %s", p.person)
	from := m.requests()
	m.scene.remove(p.person)
	for _, q := range m.phones {
		if q.person == p.person && q.gone < 0 {
			q.gone, q.want = from, mailbox.KindRemoved
		}
	}
	if m.mode != "spent" {
		return
	}
	// With the day's pools spent but for the room kept for revocations, the removal's record
	// lands and its wake goes within a round, as the hour allows.
	m.live(time.Minute)
	rec := m.d.pilot.box.ledger.Read()
	for _, q := range m.phones {
		if q.person != p.person || !q.had {
			continue
		}
		if man, ok := m.open(q); !ok || man.Kind != mailbox.KindRemoved {
			m.fail("with the copies' pools spent, %s's slot holds %q a round after the removal", q.dev.DeviceID, man.Kind)
		} else if w := rec.Slots[slotOf(m.t, q.device)].Wake; w != nil && m.askedBefore(w.To) < 2 {
			m.fail("with the copies' pools spent, %s's removal record went in no wake a round after the removal", q.dev.DeviceID)
		}
	}
}

// askedBefore is how many wakes the connector asked for the address in the hour before
// the last round: at two, it holds a third back (see wake).
func (m *sim) askedBefore(to push.Address) int {
	box, now := m.d.pilot.box, m.clock.now()
	box.mu.Lock()
	defer box.mu.Unlock()
	return len(slices.DeleteFunc(slices.Clone(box.asked[to.ID()]), func(at time.Time) bool { return !at.Before(now) || now.Sub(at) >= time.Hour }))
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
	res, err := m.d.moveDevice(p.dev.DeviceID, ref)
	m.note("move %s to %+v: %v", p.dev.DeviceID, ref, err)
	if err != nil {
		return
	}
	for _, q := range m.phones {
		if q.dev.DeviceID == p.dev.DeviceID {
			q.person, q.name = res.Person, res.To
		}
	}
}

// lose has the guest sync find an owner's phone deleted from the tailnet.
func (m *sim) lose() {
	p := m.pick(false)
	if p == nil {
		return
	}
	m.note("lose %s", p.dev.DeviceID)
	p.gone, p.want = m.requests(), mailbox.KindRemoved
	m.lost[p.dev.DeviceID] = true
	m.sync()
}

// sync is the guest sync's sweep, as every 3 minutes.
func (m *sim) sync() {
	m.d.sweepPush(func(reg push.Registration) bool { return !m.lost[reg.Device] })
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
	if m.mode == "spent" {
		m.spent = dayEnd(m.clock.now())
	}
	m.mode = mode
	m.relay.mu.Lock()
	defer m.relay.mu.Unlock()
	m.relay.refuse, m.relay.refuseFor, m.relay.lose, m.relay.room, m.relay.spent = nil, nil, false, 0, nil
	switch mode {
	case "down":
		m.relay.refuse = &push.Error{Status: http.StatusServiceUnavailable, Message: "down"}
	case "cut":
		m.relay.refuseFor = func(string) *push.Error { return errCut }
	case "lose":
		m.relay.lose = true
	case "full":
		m.relay.room = 1
	case "spent":
		m.relay.spent = func(string) bool { return true }
	}
}

// restart is the connector starting again from what its files hold.
func (m *sim) restart() {
	m.note("restart")
	m.scan()
	m.mu.Lock()
	m.copies, m.wakes = map[string][]time.Time{}, map[string][]time.Time{}
	m.mu.Unlock()
	for name, saved := range m.failing {
		m.restore(filepath.Join(m.d.stateDir, name), saved)
	}
	p, err := openPilot(m.d.stateDir)
	if err != nil {
		m.t.Fatal(err)
	}
	m.t.Cleanup(p.counts.flush)
	p.relay.Base, p.now = m.relay.URL, m.clock.now
	m.d.pilot = p
	for name := range m.failing {
		m.unsave(filepath.Join(m.d.stateDir, name))
	}
	m.d.sweepPush(nil) // as the daemon's load does
	p.pokeMailbox()
	m.sync() // the mailbox's first round waits for it
}

// live runs the loop for d, a minute at a time, with the guest sync every 3 minutes, and
// checks what the relay holds after each round.
func (m *sim) live(d time.Duration) {
	var last time.Time
	for end := m.clock.now().Add(d); m.clock.now().Before(end); {
		poked, indexes := len(m.d.pilot.box.poke) > 0, m.indexes()
		m.tick(time.Minute)
		ran := m.indexes() > indexes
		if m.clock.now().Minute()%3 == 0 {
			m.sync()
		}
		m.scan()
		if !ran {
			continue
		}
		// While the relay fails, rounds come 5 minutes apart at most often.
		if (m.mode == "down" || m.mode == "cut") && !poked && !last.IsZero() && m.clock.now().Sub(last) < mailboxRetry {
			m.fail("rounds %v apart while failing", m.clock.now().Sub(last))
		}
		last = m.clock.now()
		if m.mode == "" || m.mode == "full" || m.mode == "spent" {
			m.answered()
		}
	}
}

func (m *sim) put(name string, object []byte) {
	m.mu.Lock()
	defer m.mu.Unlock()
	for _, p := range m.phones {
		if name == slotOf(m.t, p.device) {
			if man, ok := m.openAs(p, object); ok && man.Kind == mailbox.KindCopy {
				m.copies[p.dev.DeviceID] = append(m.copies[p.dev.DeviceID], m.clock.now().Add(m.back))
			}
		}
	}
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
				}
			}
		}
		for _, to := range pushed {
			for _, p := range m.phones {
				if p.gone >= 0 && at >= p.gone && tokenOf(to) == p.token {
					m.fail("%s got %s after it lost the app", p.dev.DeviceID, c.Path)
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
	// Once the relay held a signed invite's starter name, it holds it until 30 days past the
	// invite's end, whatever closed it: an index never drops it.
	host := m.d.node("coach").DNSName()
	m.d.sh.mu.Lock()
	for _, inv := range m.d.sh.st.Invites {
		if key := starterKey(inv, host); inv.Signed && key != "" && m.relay.object(key) != nil {
			m.held[key] = inv.Expires.Add(30 * 24 * time.Hour)
		}
	}
	m.d.sh.mu.Unlock()
	for key, hold := range m.held {
		if m.clock.now().Before(hold) && m.relay.object(key) == nil {
			m.fail("the relay dropped starter %s within its hold", key)
		}
	}
	for _, p := range m.phones {
		man, ok := m.open(p)
		if !ok {
			continue
		}
		if man.Kind == mailbox.KindCopy {
			p.had = true
			for _, e := range man.Entries {
				if m.relay.object(push.BoxBody+"/"+e.Chunk) == nil {
					m.fail("%s's copy names body %s, which the relay doesn't hold", p.dev.DeviceID, e.Path)
				}
			}
		}
		// An owner's phone whose registration is lost takes removed, which only wipes its
		// copy, until it registers again: a guest's never does.
		if man.Kind == mailbox.KindRemoved && p.gone < 0 && p.person != "" {
			m.fail("%s was sent removed while it reaches the app", p.dev.DeviceID)
		}
	}
}

// answered checks the relay after a round it answered: every phone that lost the app and
// had a copy holds its removed record, and every copy is its phone's person's.
func (m *sim) answered() {
	for _, p := range m.phones {
		man, ok := m.open(p)
		switch {
		case p.gone >= 0 && p.had && (!ok || man.Kind != mailbox.KindRemoved):
			m.fail("after a round the relay answered, %s lost the app but its slot holds %q", p.dev.DeviceID, man.Kind)
		case p.gone < 0 && ok && man.Kind == mailbox.KindCopy && m.userID(man) != m.personOf(p):
			m.fail("after a round the relay answered, %s holds %s's copy, not %s's", p.dev.DeviceID, m.userID(man), m.personOf(p))
		}
	}
}

// settle has every failure stop, and every phone that reaches the app register again and
// open it, as at its next start, runs the loop two hours, and checks the relay converged: each phone
// that reaches the app holds its person's copy as the app answers now, each that lost it
// its removed record, carried by a wake too, and the loop is quiet.
func (m *sim) settle() {
	for name := range m.failing {
		m.disk(name)
	}
	m.setRelay("")
	if wait := m.spent.Sub(m.clock.now()); wait > 0 {
		m.note("the relay's day ends")
		m.live(wait)
	}
	for _, p := range m.phones {
		if p.gone < 0 {
			m.send("coach", p.dev, http.MethodPost, pushPath, p.device.body(true))
			m.send("coach", p.dev, http.MethodGet, "/", "")
		}
	}
	m.live(time.Hour)
	indexes := m.indexes()
	m.live(time.Hour)
	rounds := m.indexes() - indexes
	if rounds > 4 {
		m.fail("%d rounds in the hour after it converged", rounds)
	}
	for _, p := range m.phones {
		man, ok := m.open(p)
		switch {
		case p.gone >= 0 && !p.had:
		case p.gone >= 0 && (!ok || man.Kind != mailbox.KindRemoved):
			m.fail("%s lost the app, but its slot holds %q", p.dev.DeviceID, man.Kind)
		case p.gone >= 0 && !slices.ContainsFunc(m.wakesOf(p.phone, p.gone), func(r string) bool { return r != "" }):
			m.fail("%s's removed record went in no wake", p.dev.DeviceID)
		case p.gone >= 0:
		case !ok || man.Kind != mailbox.KindCopy:
			m.fail("%s reaches the app, but its slot holds %q", p.dev.DeviceID, man.Kind)
		case m.userID(man) != m.personOf(p) || len(man.Entries) == 0 || bodyOf(m.t, m.relay, man.Entries[0]) != m.greeting("coach", p.name):
			m.fail("%s's copy isn't %s's as the app answers now", p.dev.DeviceID, p.name)
		}
	}
}

// indexes is how many indexes the relay was sent: one a round that reached it.
func (m *sim) indexes() int { return len(m.relay.calls("/v1/box/index")) }

func (m *sim) open(p *simPhone) (mailbox.Manifest, bool) {
	return m.openAs(p, m.relay.object(slotOf(m.t, p.device)))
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
