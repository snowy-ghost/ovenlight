package main

import (
	"encoding/json"
	"flag"
	"fmt"
	"io"
	"log"
	"math/rand/v2"
	"net/http"
	"net/http/httptest"
	"os"
	"slices"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/snowy-ghost/ovenlight/connector/seal"
)

var (
	stampRuns  = flag.Int("stamp-runs", 4, "TestAlertStampInvariants: the runs, each from its own seed")
	stampSteps = flag.Int("stamp-steps", 400, "TestAlertStampInvariants: the events in each run")
	stampSeed  = flag.Uint64("stamp-seed", 0, "TestAlertStampInvariants: the first run's seed (0 for one from the clock)")
)

// The sleep alert's stamps over random runs of what a computer, the relay and the owner's
// phones go through: check-ins that land, fail before the relay, or reach it and lose
// their answer; the relay's alarm sending the alert it holds, on time or late within its
// window; all-clears that go, fail or go again; restarts and reboots; the alert turned
// off and on, and quiet hours; the computer's clock drifting and set hours either way;
// in some runs a relay whose Date or alertedAt lies; and a relay that answers alertedAt
// on a check-in that watches nothing, as it will, or doesn't, as it does now. Two phones,
// one on the iPhone's rules and one on Android's, take every message in any order. On
// every step:
//
//  1. a held alert the relay sends shows on each phone over everything sealed before the
//     relay sent it;
//  2. an all-clear outranks every alert the relay sent before the check-in that owed it,
//     whichever comes first;
//  3. with an honest relay, an alert stamped on its time that a phone takes within two
//     minutes sounds, whatever the computer's clock, up to a day behind;
//  4. a stamp made on an honest relay's time is within the phones' 5 minutes of slack
//     ahead of it, even after a relay lied, and each alertedAt the connector hears that
//     differs from the last owes an all-clear;
//  5. an all-clear owed is sent before it's dropped, within its day, whatever the switch.
//
// (1) and (2) hold for stamps made on the relay's honest time, or, before the first answer
// after a start, on a clock under a day behind or a few minutes ahead: a phone that took a
// message stamped otherwise is left out of them for the day it remembers it. A failure
// names its seed: -stamp-seed and -stamp-runs 1 repeat it, and -stamp-runs and
// -stamp-steps make it a soak.
func TestAlertStampInvariants(t *testing.T) {
	seed := *stampSeed
	if seed == 0 {
		seed = uint64(time.Now().UnixNano())
	}
	log.SetOutput(io.Discard)
	t.Cleanup(func() { log.SetOutput(os.Stderr) })
	for run := range uint64(*stampRuns) {
		stampRun(t, seed+run, *stampSteps)
		if t.Failed() {
			return
		}
	}
}

// stampMsg is a message the connector sealed for the sleep alert's thread, as the world
// saw it: made and sent order events, the alarm's send for a down.
type stampMsg struct {
	id, kind  string
	at, until int64
	made      int // the event its at was fixed at: a down's check-in, an all-clear's owing
	call      int // the daemon call that made it
	sent      int // a down's: the relay alarm that sent it, 0 for none yet
	sentAt    time.Time
	trusted   bool // stamped where (1) and (2) hold (see stampWorld.trust)
	honest    bool // stamped on the relay's honest time
	delivered bool // an all-clear's: the relay took it for the phones
}

func (m *stampMsg) String() string { return fmt.Sprintf("%s %s at %d", m.kind, m.id[:6], m.at) }

// alertPhone is one owner phone's handling of the sleep alert's thread, on the true time.
type alertPhone struct {
	name    string
	android bool
	dev     device
	queue   []*stampMsg // pushed to it, taken in any order
	newest  *phoneRecord
	seen    map[string]int64
	shown   *stampMsg // what its notification for the computer shows
	ups     []*stampMsg
	taint   time.Time // until when (1) and (2) leave it out
}

// phoneRecord is PushSeen's newest for the computer's key: when it was sent, and whose
// words it holds.
type phoneRecord struct {
	at  int64
	msg *stampMsg
}

// take is what the phone does with a message from the computer, as PushPresentation.content
// (PushMessage.swift:283-305) and PushDelivery.show (PushMessage.kt:301-325) have it, and
// returns the newer message that supersedes it, or whether it sounds. Superseded, it shows
// the newer one's words on the iPhone (swift:287-293) and posts nothing on Android
// (kt:321). Both phones' rules are otherwise the same.
func (ph *alertPhone) take(m *stampMsg, now time.Time) (by *stampMsg, loud bool) {
	since := now.Unix() - 24*3600 // appNews: records and IDs last a day (swift:153,173-175; kt:123,151-154)
	// superseder (swift:182-186) and superseded (kt:135-138).
	if n := ph.newest; n != nil && n.at > since && (n.at > m.at || m.kind == "up" && n.at == m.at) {
		if !ph.android {
			ph.shown = n.msg
		}
		return n.msg, false
	}
	// note (swift:151-160, kt:122-128).
	for id, at := range ph.seen {
		if at <= since {
			delete(ph.seen, id)
		}
	}
	_, seenBefore := ph.seen[m.id]
	ph.seen[m.id] = now.Unix()
	// of (swift:99-118, kt:85-108): a down is quiet seen before, more than quietSlack before
	// its until, or more than alertNews after max(at, until); an up always is.
	quiet := true
	if m.kind == "down" {
		news, early := m.at, false
		if m.until != 0 {
			news, early = max(m.at, m.until), m.until-now.Unix() > 5*60
		}
		quiet = seenBefore || early || now.Unix()-news > 50*60
	}
	// shown (swift:195-200, kt:145-148): sent more than quietSlack ahead counts as sent then,
	// and an older one leaves the record as it is.
	sent := min(m.at, now.Unix()+5*60)
	if n := ph.newest; n == nil || n.at <= since || n.at <= sent {
		ph.newest = &phoneRecord{sent, m}
	}
	ph.shown = m
	return nil, !quiet
}

// stampWorld is one run: the computer's daemon and clocks, the relay as src/heartbeat.ts
// has it, on the true time, and the phones. Everything but the daemon is under mu, which
// the relay's handler takes, so the run lets it go around each call into the daemon.
type stampWorld struct {
	*httptest.Server
	t      *testing.T
	seed   uint64
	mu     sync.Mutex
	rng    *rand.Rand
	d      *daemon
	clock  *testClock // the computer's
	now    time.Time  // the true time, the relay's and the phones'
	phones []*alertPhone
	msgs   map[string]*stampMsg // by ID
	seq    int                  // events that order messages
	calls  int                  // calls into the daemon
	events []string
	bad    string // what the relay's handler found broken
	// rough runs set the computer's clock anywhere within 3 days; others keep it under a
	// day behind and a few minutes ahead, where (1) and (2) hold before an answer.
	rough, emptyAnswers bool
	// anchor is what the connector last heard of the relay's time since its start: "",
	// "honest" or "lying", as a Date the connector cut to relayAhead counts. lastTrusted is
	// whether its last stamp was trusted.
	anchor      string
	lastTrusted bool
	// lies is how many more answers lie, by skew on their Date or by lieAlertedAt.
	lies         int
	skew         time.Duration
	lieAlertedAt int64
	// heard is the alertedAt of each check-in answer that reached the connector in the
	// call, owed the all-clear the connector last owed, and owedUntil its day's end.
	heard     []int64
	owed      string
	owedUntil time.Time
	// The relay's state: the watch's down messages and when its alarm sends them, and
	// the alert it sent, until two check-ins have answered it.
	watch   []*stampMsg
	due     time.Time
	alerted *relayAlerted
}

type relayAlerted struct {
	at       time.Time
	answered bool
}

func (w *stampWorld) event(format string, args ...any) {
	w.events = append(w.events, fmt.Sprintf("%s (%+v off): ", w.now.Format("Jan 2 15:04:05"), w.clock.now().Sub(w.now))+fmt.Sprintf(format, args...))
}

func (w *stampWorld) fail(format string, args ...any) {
	w.t.Helper()
	w.t.Fatalf("seed %d, event %d: %s\nevents:\n  %s", w.seed, len(w.events), fmt.Sprintf(format, args...),
		strings.Join(w.events[max(0, len(w.events)-30):], "\n  "))
}

// trust is whether a stamp made now is one (1) and (2) cover: on the relay's honest time,
// or before an answer on a clock under a day behind and a few minutes ahead, after a
// stamp that was.
func (w *stampWorld) trust() bool {
	switch w.anchor {
	case "honest":
		return true
	case "":
		off := w.clock.now().Sub(w.now)
		return w.lastTrusted && off > -23*time.Hour && off <= 4*time.Minute
	}
	return false
}

// open reads a sealed message for the phone with token.
func (w *stampWorld) open(token, sealed string) (*alertPhone, *stampMsg) {
	for _, ph := range w.phones {
		if ph.dev.token != token {
			continue
		}
		plain, err := seal.OpenPush(ph.dev.priv, sealed)
		var msg struct {
			Kind, ID  string
			At, Until int64
		}
		if err != nil || json.Unmarshal(plain, &msg) != nil {
			w.bad = "a message no phone opens"
			return nil, nil
		}
		return ph, &stampMsg{id: msg.ID, kind: msg.Kind, at: msg.At, until: msg.Until}
	}
	w.bad = "a message to no phone"
	return nil, nil
}

func (w *stampWorld) serve(rw http.ResponseWriter, r *http.Request) {
	raw, _ := io.ReadAll(r.Body)
	var body struct {
		Every      int64 `json:"every"`
		QuietUntil int64 `json:"quietUntil"`
		Down       []struct {
			To     struct{ APNs struct{ Token string } }
			Sealed string
		} `json:"down"`
		Messages []struct {
			To     struct{ APNs struct{ Token string } }
			Sealed string
		} `json:"messages"`
	}
	json.Unmarshal(raw, &body)
	w.mu.Lock()
	defer w.mu.Unlock()
	mode := []string{"ok", "ok", "ok", "ok", "ok", "ok", "ok", "cut", "lose", "busy"}[w.rng.IntN(10)]
	// Every down message is noted as the check-in carries it, even one that never reaches
	// the relay: its stamp counts for what follows.
	var down []*stampMsg
	for _, out := range body.Down {
		_, m := w.open(out.To.APNs.Token, out.Sealed)
		if m == nil {
			return
		}
		if seen := w.msgs[m.id]; seen != nil {
			continue
		}
		w.seq++
		m.made, m.call, m.trusted, m.honest = w.seq, w.calls, w.trust(), w.anchor == "honest"
		w.lastTrusted = m.trusted
		w.msgs[m.id] = m
		down = append(down, m)
		if m.honest && (m.at < w.now.Unix() || m.at > w.now.Add(5*time.Minute).Unix()) {
			w.bad = fmt.Sprintf("(4) %s stamped on the relay's honest time %d", m, w.now.Unix())
		}
	}
	if r.URL.Path == "/v1/send" && mode == "lose" && w.rng.IntN(2) == 0 {
		mode = "fail" // the push service failed for each, in a way that may pass
	}
	w.event("relay: %s %s (%d down)", r.URL.Path, mode, len(down))
	if mode == "cut" {
		panic(http.ErrAbortHandler)
	}
	rw.Header().Set("Date", w.now.Add(w.skew).UTC().Format(http.TimeFormat))
	// A lost answer's Date never reaches the connector, and one more than relayAhead ahead
	// of a clock behind is cut to that, as a lie would be.
	if mode != "lose" {
		w.anchor = "honest"
		if w.skew != 0 || w.clock.now().Sub(w.now) < -relayAhead {
			w.anchor = "lying"
		}
	}
	lieAlertedAt := w.lieAlertedAt
	if w.lies > 0 {
		if w.lies--; w.lies == 0 {
			w.skew, w.lieAlertedAt = 0, 0
		}
	}
	if mode == "busy" {
		rw.WriteHeader(http.StatusServiceUnavailable)
		rw.Write([]byte(`{"error": "busy", "code": "busy"}`))
		return
	}
	var reply any = map[string]any{}
	switch r.URL.Path {
	case "/v1/heartbeat":
		// commit: one that watches nothing forgets the watch and the alert, answering it
		// first on the relay to come; one that watches answers the alert twice.
		said, a := int64(0), w.alerted
		if a != nil && w.now.Sub(a.at) >= 30*24*time.Hour {
			a = nil // KEEP
		}
		switch {
		case len(down) == 0:
			if a != nil && w.emptyAnswers {
				said = a.at.Unix()
			}
			w.alerted = nil
		case a == nil || a.answered:
			if a != nil {
				said = a.at.Unix()
			}
			w.alerted = nil
		default:
			said, a.answered = a.at.Unix(), true
		}
		if lieAlertedAt != 0 && (len(down) > 0 || w.emptyAnswers) {
			said = lieAlertedAt
		}
		w.watch = nil
		if len(down) > 0 {
			quiet := time.Unix(body.QuietUntil, 0)
			w.watch, w.due = down, maxTime(w.now, quiet).Add(time.Duration(2*body.Every+60)*time.Second)
			// Late within the window the phones allow: 37 minutes past due, and 2 for delivery.
			w.due = w.due.Add(time.Duration(w.rng.IntN(37)) * time.Minute)
		}
		beat := map[string]any{"watching": len(down) > 0}
		if said != 0 {
			beat["alertedAt"] = said
		}
		reply = beat
		if mode != "lose" {
			w.heard = append(w.heard, said)
		}
	case "/v1/heartbeat/stop":
		w.watch = nil
	case "/v1/send":
		var results []map[string]any
		for _, out := range body.Messages {
			ph, m := w.open(out.To.APNs.Token, out.Sealed)
			if m == nil {
				return
			}
			kept := w.msgs[m.id]
			if kept == nil || kept.kind != "up" || kept.at != m.at {
				w.bad = fmt.Sprintf("%s that no check-in owed", m)
				return
			}
			if mode == "fail" {
				results = append(results, map[string]any{"status": "failed", "passing": true})
				continue
			}
			kept.delivered = true
			ph.queue = append(ph.queue, kept)
			results = append(results, map[string]any{"status": "sent"})
		}
		reply = map[string]any{"results": results}
	}
	if mode == "lose" {
		panic(http.ErrAbortHandler)
	}
	json.NewEncoder(rw).Encode(reply)
}

func maxTime(a, b time.Time) time.Time {
	if b.After(a) {
		return b
	}
	return a
}

// alarm sends the watch's down messages once they're due, as the relay's alarm does, and
// notes when it did.
func (w *stampWorld) alarm() {
	if w.watch == nil || w.now.Before(w.due) {
		return
	}
	w.seq++
	for _, m := range w.watch {
		m.sent, m.sentAt = w.seq, w.now
		w.event("relay's alarm sends %s", m)
		for _, ph := range w.phones {
			ph.queue = append(ph.queue, m)
		}
	}
	w.watch, w.alerted = nil, &relayAlerted{at: w.now}
}

// minutes moves time on a minute at a time, the relay's alarm and the phones running, and
// the heartbeat loop's tick while the computer is awake.
func (w *stampWorld) minutes(n int, awake bool) {
	for range n {
		w.now = w.now.Add(time.Minute)
		w.clock.add(time.Minute)
		w.alarm()
		for _, ph := range w.phones {
			if w.rng.IntN(3) == 0 {
				w.deliver(ph)
			}
		}
		if awake {
			w.daemon("tick", func() {
				w.d.pilot.noteAwake()
				w.d.heartbeat()
			})
			w.daemon("all-clear", func() { w.d.allClear(w.t.Context()) })
		}
	}
}

// deliver has the phone take one of the messages pushed to it, any one.
func (w *stampWorld) deliver(ph *alertPhone) {
	if len(ph.queue) == 0 {
		return
	}
	i := w.rng.IntN(len(ph.queue))
	m := ph.queue[i]
	ph.queue = slices.Delete(ph.queue, i, i+1)
	if !m.trusted {
		ph.taint = w.now.Add(24*time.Hour + 6*time.Minute)
	}
	clean := !w.now.Before(ph.taint)
	by, loud := ph.take(m, w.now)
	w.event("%s takes %s: superseded by %v, loud %v", ph.name, m, by, loud)
	switch {
	case m.kind == "down" && clean && by != nil && by.made < m.sent:
		w.fail("(1) the held alert %s on the %s shows as %s, sealed before the relay sent it", m, ph.name, by)
	case m.kind == "down" && m.honest && by == nil && !loud && w.now.Sub(m.sentAt) <= 2*time.Minute:
		w.fail("(3) the alert %s, stamped on the relay's honest time, comes quietly to the %s %s after the relay sent it", m, ph.name, w.now.Sub(m.sentAt))
	}
	if m.kind == "up" {
		ph.ups = append(ph.ups, m)
	}
	if s := ph.shown; clean && s != nil && s.kind == "down" {
		for _, up := range ph.ups {
			if up.made > s.sent {
				w.fail("(2) the %s shows the alert %s over %s, owed after the relay sent it", ph.name, s, up)
			}
		}
	}
}

// daemon calls into the daemon with mu let go, then checks what the call owed.
func (w *stampWorld) daemon(event string, call func()) {
	p := w.d.pilot
	p.mu.Lock()
	before := p.st.AlertedAt
	p.mu.Unlock()
	w.calls++
	w.heard = nil
	w.event("%s", event)
	w.mu.Unlock()
	call()
	w.mu.Lock()
	if w.bad != "" {
		w.fail("%s", w.bad)
	}
	p = w.d.pilot
	p.mu.Lock()
	alertedAt, owed := p.st.AlertedAt, p.st.AllClear
	p.mu.Unlock()
	if len(w.heard) > 0 && w.heard[len(w.heard)-1] != 0 {
		heard := w.heard[len(w.heard)-1]
		if alertedAt != heard {
			w.fail("(4) the connector heard alertedAt %d and kept %d", heard, alertedAt)
		}
		if heard != before && (owed == nil || owed.ID == w.owed) {
			w.fail("(4) the connector heard a new alertedAt %d (after %d) and owes no all-clear", heard, before)
		}
	}
	if w.owed != "" && owed == nil && !w.msgs[w.owed].delivered && w.clock.now().Before(w.owedUntil) {
		w.fail("(5) the all-clear %s was dropped unsent", w.msgs[w.owed])
	}
	if owed != nil && owed.ID != w.owed {
		// Its at is the down its check-in carried, or a stamp of its own.
		w.seq++
		m := &stampMsg{id: owed.ID, kind: "up", at: owed.At, made: w.seq, call: w.calls}
		carried := false
		for _, down := range w.msgs {
			if down.kind == "down" && down.call == w.calls && down.at == m.at {
				m.trusted, m.honest, carried = down.trusted, down.honest, true
			}
		}
		if !carried {
			m.trusted, m.honest = w.trust(), w.anchor == "honest"
			w.lastTrusted = m.trusted
			if m.honest && (m.at < w.now.Unix() || m.at > w.now.Add(5*time.Minute).Unix()) {
				w.fail("(4) %s stamped on the relay's honest time %d", m, w.now.Unix())
			}
		}
		w.msgs[m.id] = m
		w.event("owes %s", m)
		w.owedUntil = owed.Until
	}
	w.owed = ""
	if owed != nil {
		w.owed = owed.ID
	}
}

// attach points a pilot at the world.
func (w *stampWorld) attach(p *pilot) {
	p.relay.Base, p.now, p.wake.boot, p.loc = w.URL, w.clock.now, w.clock.sinceBoot, time.UTC
}

// setOff moves the computer's clock to off from the true time, within the run's range.
func (w *stampWorld) setOff(off time.Duration) {
	if w.rough {
		off = min(max(off, -72*time.Hour), 72*time.Hour)
	} else {
		off = min(max(off, -22*time.Hour), 4*time.Minute)
	}
	w.clock.step(w.now.Add(off).Sub(w.clock.now()))
}

func stampRun(t *testing.T, seed uint64, steps int) {
	rng := rand.New(rand.NewPCG(seed, 0))
	d, _, _ := pilotDaemon(t)
	start := time.Date(2026, 10, 1, 12, 0, 0, 0, time.UTC)
	w := &stampWorld{t: t, seed: seed, rng: rng, d: d, now: start, clock: &testClock{t: start, boot: time.Hour}, msgs: map[string]*stampMsg{},
		lastTrusted: true, rough: rng.IntN(3) == 0, emptyAnswers: rng.IntN(2) == 0}
	hostile := rng.IntN(3) == 0
	w.Server = httptest.NewServer(http.HandlerFunc(w.serve))
	t.Cleanup(w.Close)
	w.attach(d.pilot)
	w.phones = []*alertPhone{{name: "iPhone", dev: newDevice(t, "a1"), seen: map[string]int64{}},
		{name: "Android phone", android: true, dev: newDevice(t, "b2"), seen: map[string]int64{}}}
	register(d.nodes["coach"], ownerID, w.phones[0].dev.body(true))
	register(d.nodes["coach"], Identity{Login: ownerID.Login, Name: ownerID.Name, DeviceID: "nPixel"}, w.phones[1].dev.body(true))
	d.pilot.setProof(signedTransaction(monthly, start.Add(300*24*time.Hour)))
	w.mu.Lock()
	defer w.mu.Unlock()
	w.event("start: rough %v, hostile %v, the relay to come %v", w.rough, hostile, w.emptyAnswers)
	on := true
	for range steps {
		switch k := rng.IntN(100); {
		case k < 45:
			w.minutes(1+rng.IntN(3), true)
		case k < 55:
			n := 5 + rng.IntN(90)
			w.event("asleep %d minutes", n)
			w.minutes(n, false)
		case k < 60:
			off := time.Duration(rng.IntN(6*60)+1) * time.Minute
			if rng.IntN(2) == 0 {
				off = -off
			}
			w.event("the clock set %v", off)
			w.setOff(w.clock.now().Sub(w.now) + off)
		case k < 64:
			w.event("the clock drifts")
			w.setOff(w.clock.now().Sub(w.now) + time.Duration(rng.IntN(61)-30)*time.Second)
		case k < 72:
			reboot := k >= 69
			if !reboot && rng.IntN(2) == 0 {
				w.daemon("stop to restart", d.endHeartbeat)
			}
			d.pilot.counts.flush()
			if reboot {
				n := 1 + rng.IntN(120)
				w.event("rebooting, off %d minutes", n)
				w.minutes(n, false)
				w.clock.mu.Lock()
				w.clock.boot = time.Minute
				w.clock.mu.Unlock()
				switch rng.IntN(3) {
				case 0:
					w.setOff(0)
				case 1:
					w.setOff(-time.Duration(rng.IntN(72*60)) * time.Minute) // a power cut set it back
				}
			}
			w.event("restart")
			w.mu.Unlock()
			again, err := openPilot(d.stateDir)
			w.mu.Lock()
			if err != nil {
				w.fail("restart: %v", err)
			}
			w.attach(again)
			d.pilot, w.anchor = again, ""
		case k < 77:
			on = !on
			w.daemon(fmt.Sprintf("the alert turned on %v", on), func() { setAlerts(d.pilot, on) })
		case k < 80:
			var quiet *quietHours
			if rng.IntN(3) > 0 {
				from := rng.IntN(24)
				quiet = &quietHours{From: fmt.Sprintf("%02d:00", from), To: fmt.Sprintf("%02d:30", (from+1+rng.IntN(10))%24)}
			}
			w.daemon(fmt.Sprintf("quiet hours %v", quiet), func() { d.pilot.setAlertSettings(alertSettings{setQuiet: true, quiet: quiet}) })
		case k < 86 && hostile:
			w.lies = 1 + rng.IntN(4)
			if rng.IntN(2) == 0 {
				w.skew = []time.Duration{90 * time.Minute, 20 * time.Hour, 72 * time.Hour, 10 * 365 * 24 * time.Hour, -3 * time.Hour, -48 * time.Hour}[rng.IntN(6)]
			} else {
				w.lieAlertedAt = []int64{w.now.AddDate(10, 0, 0).Unix(), w.now.AddDate(-1, 0, 0).Unix(), rng.Int64N(1 << 32)}[rng.IntN(3)]
			}
			w.event("the relay lies for %d answers: Date off %v, alertedAt %d", w.lies, w.skew, w.lieAlertedAt)
		default:
			for _, ph := range w.phones {
				w.deliver(ph)
			}
		}
	}
	for _, ph := range w.phones {
		for len(ph.queue) > 0 {
			w.deliver(ph)
		}
	}
}
