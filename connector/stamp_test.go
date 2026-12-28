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

// The numbers the model goes by, as docs/protocol.md's sleep alert section has them: a
// phone counts a sleep alert as news for phoneAlertNews after max(at, until)
// (PushPresentation.alertNews on both phones), the relay's alarm sends it up to
// relayAlarmLate past its due (that section's worst case, less the 11 minutes of missed
// check-ins and 2 for delivery), and the relay keeps a delivered alert's marker relayKeep.
const (
	phoneAlertNews = 53 * time.Minute
	relayAlarmLate = 39 * time.Minute
	relayKeep      = 30 * 24 * time.Hour
)

// The sleep alert's stamps and its all-clear over random runs of what a computer, the
// relay and the owner's phones go through: check-ins and stops that land, fail before the
// relay, or reach it and lose their answer, one or several in a row; the relay's alarm
// sending the alert it holds, on time or late within its window; all-clears that go, fail,
// reach the phones with their answer lost, or are refused 400, 402 or 403 by a faulty
// relay version for a while, its check-ins too; the alarm's send still under way as a
// check-in or stop lands, delivering after its answer; restarts, reboots, uninstalls,
// and a month off that outlasts the relay's marker; purchases that lapse, whose watch the
// relay's alarm sends nothing for, and new ones a phone hands on; the alert turned off and
// on, and quiet hours; the computer's clock drifting and set hours either way; in some runs a relay
// whose Date or alertedAt lies; and in some a relay split between this version and the
// live one, 87abdbb, which ignores the connector's echo, answers alertedAt on two
// check-ins and none on a stop. Two phones, one on the iPhone's rules and one on
// Android's, take every message in any order. On every step:
//
//  1. a held alert the relay sends shows on each phone over everything sealed before the
//     relay sent it;
//  2. an all-clear outranks every alert the relay sent before the check-in that owed it,
//     whichever comes first;
//  3. with an honest relay, an alert stamped on its time that a phone takes within two
//     minutes sounds, whatever the computer's clock, up to a day behind, unless it was
//     sealed with quiet hours ahead that the relay could send it in, and none sounds in
//     quiet hours more than the phones' 5 minutes before they end;
//  4. a stamp made on an honest relay's time is within the phones' 5 minutes of slack
//     ahead of it, even after a relay lied, and each alertedAt the connector hears that
//     differs from the last owes an all-clear;
//  5. an all-clear owed is sent before it's dropped, within its day, whatever the switch,
//     and tried at the first tick after a hold on the purchase lifts;
//  6. the relay's last alert has its all-clear on every phone once the computer has
//     reached the relay since with a check-in, an empty one or a stop, or one of those
//     overtook the alarm's send that delivered it (endedWait on, with the alert off),
//     whatever answers were lost and refusals came, unless the relay's marker passed
//     relayKeep first, the live version forgot it after two answers both lost, the
//     all-clear's day of tries ran out or the purchase lapsed with it (checked once a run,
//     after a stretch with the relay well);
//  7. with the alert off, a stretch of three minutes awake with the relay well ends any
//     watch the relay holds, a check-in with no answer's included, unless the clock was
//     set forward through a run of refusals, which ends it early (see recentLocked), or
//     the watch's purchase lapsed;
//  8. a phone gets at most one all-clear for each alert: retries and restarts send the
//     same id and at, which the phones take quietly in its own place (superseder and
//     PushPresentation.of on the iPhone, superseded and of on Android);
//  9. each all-clear answers an alert the relay delivered;
//  10. a refusal under an older purchase never changes the stored one's standing: a lapsed
//     purchase the connector holds refused stays so until a phone hands one on, which the
//     connector takes, and a 402 under an older purchase settles every request under it.
//
// (1) and (2) hold for stamps made on the relay's honest time, or, before the first answer
// after a start, on a clock under a day behind or a few minutes ahead: a phone that took a
// message stamped otherwise is left out of them for the day it remembers it. (6), (8) and
// (9) hold while no answer's alertedAt lies. A phone hands a purchase on only once the
// stored one lapsed, so every older purchase in (10) has lapsed too. (6) lands an overtaken send just after the
// answer that overtook it: the connector asks once more endedWait on by its own clock, so
// a clock set forward meanwhile, or back by endedWait or more, can ask before a slow send
// lands, and after an
// uninstall's stop nothing asks. The model leaves out two things: the owner's phones are
// the two registered at the start, so no run has one come, go or change its token between
// messages, and (10) is met only by the lapsed-purchase path, since the relay's refusals
// are 400, 402 and 403 too_many_connectors, never 403 not_yours (another purchase
// watching), and a phone hands a purchase on only after the stored one lapsed, never
// beside a live one. TestSleepAlertWatchedElsewhere covers not_yours alone. A failure names its seed: -stamp-seed and
// -stamp-runs 1 repeat it, and -stamp-runs and -stamp-steps make it a soak.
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
	trusted   bool        // stamped where (1) and (2) hold (see stampWorld.trust)
	honest    bool        // stamped on the relay's honest time
	quiet     *quietHours // a down's: the owner's quiet hours as it was sealed
	delivered bool        // an all-clear's: the relay took it for the phones
	alert     int64       // an all-clear's: the relay's alertedAt it answers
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
	// got is the all-clears the relay took for it, by the alert they answer, then by ID.
	got map[int64]map[string]bool
}

// phoneRecord is PushSeen's newest for the computer's key: when it was sent, and whose
// words it holds.
type phoneRecord struct {
	at  int64
	msg *stampMsg
}

// take is what the phone does with a message from the computer, as PushHandoff.content
// and PushSeen.present on the iPhone and PushDelivery.show on Android have it, and returns
// the newer message that supersedes it, or whether it sounds. Superseded, it shows the
// newer one's words on the iPhone and posts nothing on Android. Both phones' rules are
// otherwise the same.
func (ph *alertPhone) take(m *stampMsg, now time.Time) (by *stampMsg, loud bool) {
	since := now.Unix() - 24*3600 // appNews: PushSeen's records and IDs last a day
	// superseder on the iPhone, superseded on Android.
	if n := ph.newest; n != nil && n.at > since && (n.at > m.at || m.kind == "up" && n.at == m.at) {
		if !ph.android {
			ph.shown = n.msg
		}
		return n.msg, false
	}
	// PushSeen.note.
	for id, at := range ph.seen {
		if at <= since {
			delete(ph.seen, id)
		}
	}
	_, seenBefore := ph.seen[m.id]
	ph.seen[m.id] = now.Unix()
	// PushPresentation.of: a down is quiet seen before, more than quietSlack before its
	// until, or more than alertNews after max(at, until); an up always is.
	quiet := true
	if m.kind == "down" {
		news, early := m.at, false
		if m.until != 0 {
			news, early = max(m.at, m.until), m.until-now.Unix() > 5*60
		}
		quiet = seenBefore || early || now.Unix()-news > int64(phoneAlertNews/time.Second)
	}
	// PushSeen.shown: sent more than quietSlack ahead counts as sent then, and an older one
	// leaves the record as it is.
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
	// day behind and a few minutes ahead, where (1) and (2) hold before an answer. split
	// runs have the live version answer about half the check-ins and stops.
	rough, split bool
	// well has the relay take every request, with no lie and no fault, and on is the
	// alert's switch.
	well, on bool
	quiet    *quietHours // the owner's quiet hours
	// anchor is what the connector last heard of the relay's time since its start: "",
	// "honest" or "lying" (see honest for a stamp it cuts). lastTrusted is whether its last
	// stamp was trusted.
	anchor      string
	lastTrusted bool
	// lies is how many more answers lie, by skew on their Date or by lieAlertedAt, and
	// refusing how many more sends and check-ins a faulty version refuses, with refusal.
	lies         int
	skew         time.Duration
	lieAlertedAt int64
	refusing     int
	refusal      int
	// refusedAt is when each faulty refusal came, by the computer's clock then, which a
	// run of refusals begins at.
	refusedAt map[int64]time.Time
	// heard is the alertedAt of each check-in answer that reached the connector in the
	// call, owed the all-clear the connector last owed, and owedUntil its day's end.
	heard     []int64
	owed      string
	owedUntil time.Time
	// The relay's state: the watch's down messages and when its alarm sends them, and the
	// alert it sent, until a check-in or stop echoes it, relayKeep passes or, on the live
	// version, two check-ins have answered it.
	watch   []*stampMsg
	due     time.Time
	alerted *relayAlerted
	// flight is the watch the alarm began sending at flightAt, still under way: it lands
	// after the answer of a check-in or stop that overtook it, or on its own.
	flight   []*stampMsg
	flightAt time.Time
	// lifted is when a hold on the purchase lifted with an all-clear owed that no send has
	// tried since, and tried whether the call sent the all-clear: one the relay takes lifts
	// a no-place refusal itself, and its own answer sets the all-clear's next try.
	lifted time.Time
	tried  bool
	// stored is the purchase the owner's phone last handed on, watchProof the one whose
	// check-in armed the relay's watch, lapsed those the store no longer counts, which the
	// relay refuses 402 and whose watch its alarm sends nothing for, and settled the older
	// purchases a 402 answered a request under. refused is whether the connector has held
	// the stored purchase refused since it lapsed, its last start.
	stored, watchProof string
	lapsed, settled    map[string]bool
	refused            bool
	// What became of each alert the relay delivered, by its alertedAt: the last one, those
	// an answer that reached the connector told (and lies, those that lied), those this
	// version took a check-in or stop for while it held them, or that one overtook the
	// send of, and those lost before an answer told them, to relayKeep, to the live
	// version, to the all-clear's day or to a lapse of the purchase.
	last                                 int64
	sent, told, lied, reached, overtaken map[int64]bool
	expired, lostToLive, dayEnded        map[int64]bool
	lostToLapse                          map[int64]bool
}

type relayAlerted struct {
	at       time.Time
	answered bool // the live version's: one check-in has answered it
}

func (w *stampWorld) event(format string, args ...any) {
	w.events = append(w.events, fmt.Sprintf("%s (%+v off): ", w.now.Format("Jan 2 15:04:05"), w.clock.now().Sub(w.now))+fmt.Sprintf(format, args...))
}

func (w *stampWorld) fail(format string, args ...any) {
	w.t.Helper()
	w.t.Fatalf("seed %d, event %d: %s\nevents:\n  %s", w.seed, len(w.events), fmt.Sprintf(format, args...),
		strings.Join(w.events[max(0, len(w.events)-30):], "\n  "))
}

// honest is whether a stamp made now is on the relay's honest time: the connector's last
// Date was, and the computer's clock is now at most relayAhead behind it, as the
// connector cuts the relay's time to that as it stamps, whatever the clock was when the
// Date came.
func (w *stampWorld) honest() bool {
	return w.anchor == "honest" && w.clock.now().Sub(w.now) >= -relayAhead
}

// trust is whether a stamp made now is one (1) and (2) cover: on the relay's honest time,
// or before an answer on a clock under a day behind and a few minutes ahead, after a
// stamp that was.
func (w *stampWorld) trust() bool {
	switch w.anchor {
	case "honest":
		return w.honest()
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
		Proof      string `json:"proof"`
		Every      int64  `json:"every"`
		QuietUntil int64  `json:"quietUntil"`
		AlertedAt  int64  `json:"alertedAt"` // the one the connector last heard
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
	if w.well {
		mode = "ok"
	}
	live := w.split && w.rng.IntN(2) == 0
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
		m.made, m.call, m.trusted, m.honest, m.quiet = w.seq, w.calls, w.trust(), w.honest(), w.quiet
		w.lastTrusted = m.trusted
		w.msgs[m.id] = m
		down = append(down, m)
		if m.honest && (m.at < w.now.Unix() || m.at > w.now.Add(5*time.Minute).Unix()) {
			w.bad = fmt.Sprintf("(4) %s stamped on the relay's honest time %d", m, w.now.Unix())
		}
	}
	if r.URL.Path == "/v1/send" {
		w.lifted = time.Time{}
		w.tried = w.tried || len(body.Messages) > 0 // askRenewal's carries none
		p := w.d.pilot
		p.mu.Lock()
		owed, alertedAt := p.st.AllClear, p.st.AlertedAt
		p.mu.Unlock()
		if bad := w.noteOwed(owed, alertedAt); bad != "" {
			w.bad = bad
			return
		}
	}
	if r.URL.Path == "/v1/send" && mode == "lose" && w.rng.IntN(2) == 0 {
		mode = "fail" // the push service failed for each, in a way that may pass
	}
	// A faulty version refuses every send, and about half the check-ins. A refused stop
	// counts as done (see sendStop), so it refuses none.
	if w.refusing > 0 && !w.well && mode != "cut" && (r.URL.Path == "/v1/send" || r.URL.Path == "/v1/heartbeat" && w.rng.IntN(2) == 0) {
		w.refusing--
		mode = "refuse"
		if _, ok := w.refusedAt[w.clock.now().Unix()]; !ok {
			w.refusedAt[w.clock.now().Unix()] = w.now
		}
	}
	if w.lapsed[body.Proof] && mode != "cut" && mode != "busy" && mode != "refuse" {
		mode = "lapsed"
	}
	if w.settled[body.Proof] {
		w.bad = "(10) a request under an older purchase went after the relay refused one 402"
		return
	}
	if (mode == "lapsed" || mode == "refuse" && w.refusal == http.StatusPaymentRequired) && body.Proof != w.stored {
		w.settled[body.Proof] = true
	}
	if live {
		mode += " (live)"
	}
	w.event("relay: %s %s (%d down, echoing %d)", r.URL.Path, mode, len(down), body.AlertedAt)
	mode, _, _ = strings.Cut(mode, " ")
	if mode == "cut" {
		panic(http.ErrAbortHandler)
	}
	skew, lieAlertedAt := w.skew, w.lieAlertedAt
	if w.well {
		skew, lieAlertedAt = 0, 0
	} else if w.lies > 0 {
		if w.lies--; w.lies == 0 {
			w.skew, w.lieAlertedAt = 0, 0
		}
	}
	rw.Header().Set("Date", w.now.Add(skew).UTC().Format(http.TimeFormat))
	// A lost answer's Date never reaches the connector.
	if mode != "lose" {
		w.anchor = "honest"
		if skew != 0 {
			w.anchor = "lying"
		}
	}
	switch mode {
	case "busy":
		rw.WriteHeader(http.StatusServiceUnavailable)
		rw.Write([]byte(`{"error": "busy", "code": "busy"}`))
		return
	case "lapsed":
		rw.WriteHeader(http.StatusPaymentRequired)
		rw.Write([]byte(`{"error": "refused", "code": "not_subscribed"}`))
		return
	case "refuse":
		code := map[int]string{http.StatusBadRequest: "bad_request", http.StatusPaymentRequired: "not_subscribed", http.StatusForbidden: "too_many_connectors"}[w.refusal]
		rw.WriteHeader(w.refusal)
		fmt.Fprintf(rw, `{"error": "refused", "code": %q}`, code)
		return
	}
	var reply any = map[string]any{}
	switch r.URL.Path {
	case "/v1/heartbeat", "/v1/heartbeat/stop":
		said := w.answer(body.AlertedAt, live, r.URL.Path == "/v1/heartbeat", mode != "lose")
		if lieAlertedAt != 0 {
			said = lieAlertedAt
		}
		w.watch = nil
		if len(down) > 0 {
			quiet := time.Unix(body.QuietUntil, 0)
			w.watch, w.watchProof, w.due = down, body.Proof, maxOf(w.now, quiet).Add(time.Duration(2*body.Every+60)*time.Second)
			w.due = w.due.Add(time.Duration(w.rng.IntN(int(relayAlarmLate/time.Minute)+1)) * time.Minute)
		}
		if w.flight != nil {
			w.land(true)
		}
		beat := map[string]any{"watching": len(down) > 0}
		if said != 0 {
			beat["alertedAt"] = said
		}
		reply = beat
		if mode != "lose" {
			w.heard = append(w.heard, said)
			w.told[said] = true
			if lieAlertedAt != 0 && said == lieAlertedAt {
				w.lied[said] = true
			}
		}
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
			if ph.got[kept.alert] == nil {
				ph.got[kept.alert] = map[string]bool{}
			}
			if ph.got[kept.alert][kept.id] = true; len(ph.got[kept.alert]) > 1 && len(w.lied) == 0 {
				w.bad = fmt.Sprintf("(8) the %s got a second all-clear, %s, for the alert %d", ph.name, kept, kept.alert)
				return
			}
			results = append(results, map[string]any{"status": "sent"})
		}
		reply = map[string]any{"results": results}
	}
	if mode == "lose" {
		panic(http.ErrAbortHandler)
	}
	json.NewEncoder(rw).Encode(reply)
}

// answer is the relay's alertedAt for a check-in (or else a stop) that echoed heard, as
// the version answering keeps its marker: this one until an echo or relayKeep, the live
// one for two check-ins, answering no stop. told is whether the answer reaches the
// connector.
func (w *stampWorld) answer(heard int64, live, checkIn, told bool) int64 {
	a := w.alerted
	if a == nil {
		return 0
	}
	at := a.at.Unix()
	switch {
	case w.now.Sub(a.at) >= relayKeep:
		w.expired[at] = !w.told[at]
		w.alerted = nil
		return 0
	case !live:
		w.reached[at] = true
		if heard == at {
			w.alerted = nil
			return 0
		}
	case !checkIn:
		return 0
	case a.answered:
		w.lostToLive[at] = !told && !w.told[at]
		w.alerted = nil
	default:
		a.answered = true
	}
	return at
}

// alarm sends the watch's down messages once they're due, as the relay's alarm does, and
// notes when it did. Its send can be under way for minutes, as long as endedWait at most,
// and a request that lands meanwhile overtakes it (see land).
func (w *stampWorld) alarm() {
	if w.flight != nil {
		if w.now.Sub(w.flightAt) >= endedWait || w.rng.IntN(4) == 0 {
			w.land(false)
		}
		return
	}
	if w.watch == nil || w.now.Before(w.due) {
		return
	}
	if w.lapsed[w.watchProof] {
		w.event("relay's alarm sends nothing for a lapsed purchase")
		w.watch = nil
		return
	}
	w.seq++
	for _, m := range w.watch {
		m.sent, m.sentAt = w.seq, w.now
		w.event("relay's alarm sends %s", m)
	}
	w.flight, w.flightAt = w.watch, w.now
	if w.rng.IntN(2) == 0 {
		w.land(false)
	}
}

// land ends the alarm's send under way: the phones get its messages, and the relay keeps
// when the send began as when it delivered them, even past a request that overtook it,
// whose answer told nothing of them. With none, it forgets the watch it sent.
func (w *stampWorld) land(overtaken bool) {
	w.event("the relay's send lands, overtaken %v", overtaken)
	for _, ph := range w.phones {
		ph.queue = append(ph.queue, w.flight...)
	}
	if !overtaken {
		w.watch = nil
	}
	at := w.flightAt.Unix()
	w.flight, w.alerted = nil, &relayAlerted{at: w.flightAt}
	w.last, w.sent[at], w.overtaken[at] = at, true, overtaken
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
			if !w.lifted.IsZero() {
				w.fail("(5) a hold on the purchase lifted with the all-clear %s owed, and the next tick didn't try it", w.msgs[w.owed])
			}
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
	case m.kind == "down" && m.honest && by == nil && !loud && w.now.Sub(m.sentAt) <= 2*time.Minute && m.until-w.now.Unix() <= 5*60:
		w.fail("(3) the alert %s, stamped on the relay's honest time, comes quietly to the %s %s after the relay sent it", m, ph.name, w.now.Sub(m.sentAt))
	case m.kind == "down" && m.honest && loud && m.quiet != nil && quietEnd(*m.quiet, w.now.In(w.d.pilot.loc), 0).After(w.now.Add(5*time.Minute)):
		w.fail("(3) the alert %s, stamped on the relay's honest time, sounds on the %s in quiet hours %v", m, ph.name, m.quiet)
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

// heldOrNoPlace is whether the stored purchase is held or left with no place, under p.mu.
// The relay refuses the all-clear under either, so only a request it takes, or a re-hand,
// sends the all-clear at once.
func heldOrNoPlace(p *pilot) bool {
	return p.heldLocked(p.st.Proof) || p.st.Proof != "" && p.noPlace == p.st.Proof && !p.ask
}

// daemon calls into the daemon with mu let go, then checks what the call owed.
func (w *stampWorld) daemon(event string, call func()) {
	p := w.d.pilot
	p.mu.Lock()
	before, held := p.st.AlertedAt, heldOrNoPlace(p)
	p.mu.Unlock()
	w.calls++
	w.heard, w.tried = nil, false
	w.event("%s", event)
	w.mu.Unlock()
	call()
	w.mu.Lock()
	if w.bad != "" {
		w.fail("%s", w.bad)
	}
	p = w.d.pilot
	p.mu.Lock()
	alertedAt, owed, stillHeld := p.st.AlertedAt, p.st.AllClear, heldOrNoPlace(p)
	_, refused := p.standing()
	stored := p.st.Proof
	p.mu.Unlock()
	if w.lapsed[w.stored] && stored == w.stored {
		if w.refused && !refused {
			w.fail("(10) a refusal under an older purchase made the stored one, which lapsed, count again")
		}
		w.refused = refused
	}
	switch {
	case owed == nil || stillHeld:
		w.lifted = time.Time{}
	case held && !w.tried:
		w.lifted = w.now
	}
	if w.owed != "" && owed == nil && !w.msgs[w.owed].delivered {
		if w.clock.now().Before(w.owedUntil) {
			w.fail("(5) the all-clear %s was dropped unsent", w.msgs[w.owed])
		}
		w.dayEnded[w.msgs[w.owed].alert] = true
	}
	if bad := w.noteOwed(owed, alertedAt); bad != "" {
		w.fail("%s", bad)
	}
	if len(w.heard) > 0 && w.heard[len(w.heard)-1] != 0 {
		heard := w.heard[len(w.heard)-1]
		if alertedAt != heard {
			w.fail("(4) the connector heard alertedAt %d and kept %d", heard, alertedAt)
		}
		if heard != before && (w.owed == "" || w.msgs[w.owed].call != w.calls) {
			w.fail("(4) the connector heard a new alertedAt %d (after %d) and owes no all-clear", heard, before)
		}
	}
	if owed == nil {
		w.owed = ""
	}
}

// noteOwed notes the all-clear owed, if the connector owes one it hadn't, for the alert
// alertedAt: at the end of each call, and as a send goes, which an uninstall's stop owes
// and sends in one call. It reports the invariant that fails, if any.
func (w *stampWorld) noteOwed(owed *owedAllClear, alertedAt int64) string {
	if owed == nil || owed.ID == w.owed {
		return ""
	}
	// Its at is the down its check-in carried, or a stamp of its own.
	w.seq++
	m := &stampMsg{id: owed.ID, kind: "up", at: owed.At, made: w.seq, call: w.calls, alert: alertedAt}
	w.msgs[m.id], w.owed, w.owedUntil = m, owed.ID, owed.Until
	w.event("owes %s", m)
	if !w.sent[alertedAt] && !w.lied[alertedAt] {
		return fmt.Sprintf("(9) the connector owes an all-clear for %d, an alert the relay never delivered", alertedAt)
	}
	for _, down := range w.msgs {
		if down.kind == "down" && down.call == w.calls && down.at == m.at {
			m.trusted, m.honest = down.trusted, down.honest
			return ""
		}
	}
	m.trusted, m.honest = w.trust(), w.honest()
	w.lastTrusted = m.trusted
	if m.honest && (m.at < w.now.Unix() || m.at > w.now.Add(5*time.Minute).Unix()) {
		return fmt.Sprintf("(4) %s stamped on the relay's honest time %d", m, w.now.Unix())
	}
	return ""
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
		lastTrusted: true, rough: rng.IntN(3) == 0, split: rng.IntN(3) == 0, on: true, lapsed: map[string]bool{}, settled: map[string]bool{}, lostToLapse: map[int64]bool{},
		sent: map[int64]bool{}, told: map[int64]bool{}, lied: map[int64]bool{}, reached: map[int64]bool{}, overtaken: map[int64]bool{},
		expired: map[int64]bool{}, lostToLive: map[int64]bool{}, dayEnded: map[int64]bool{}, refusedAt: map[int64]time.Time{}}
	hostile := rng.IntN(3) == 0
	w.Server = httptest.NewServer(http.HandlerFunc(w.serve))
	t.Cleanup(w.Close)
	w.attach(d.pilot)
	w.phones = []*alertPhone{{name: "iPhone", dev: newDevice(t, "a1"), seen: map[string]int64{}, got: map[int64]map[string]bool{}},
		{name: "Android phone", android: true, dev: newDevice(t, "b2"), seen: map[string]int64{}, got: map[int64]map[string]bool{}}}
	register(d.nodes["coach"], ownerID, w.phones[0].dev.body(true))
	register(d.nodes["coach"], Identity{Login: ownerID.Login, Name: ownerID.Name, DeviceID: "nPixel"}, w.phones[1].dev.body(true))
	w.stored = signedTransaction(monthly, start.Add(300*24*time.Hour))
	d.pilot.setProof(w.stored)
	w.mu.Lock()
	defer w.mu.Unlock()
	w.event("start: rough %v, hostile %v, split %v", w.rough, hostile, w.split)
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
			switch {
			case !reboot && rng.IntN(4) == 0:
				w.daemon("a stop that ends the watch, to restart", func() {
					d.pilot.end()
					d.endHeartbeat()
				})
			case !reboot && rng.IntN(2) == 0:
				w.daemon("stop to restart", d.endHeartbeat)
			}
			d.pilot.counts.close()
			if reboot {
				n := 1 + rng.IntN(120)
				if rng.IntN(20) == 0 {
					n = int(relayKeep/time.Minute) + 1 + rng.IntN(24*60)
				}
				w.event("rebooting, off %d minutes", n)
				if n > 25*60 {
					// Past the latest alarm, the rest goes at once.
					w.minutes(25*60, false)
					w.now = w.now.Add(time.Duration(n-25*60) * time.Minute)
					w.clock.add(time.Duration(n-25*60) * time.Minute)
					n = 0
				}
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
			d.pilot, w.anchor, w.refused = again, "", false
		case k < 77:
			// Now and then the owner turns it off as the relay's alarm sends.
			race := w.on && w.watch != nil && rng.IntN(3) == 0
			if race {
				w.event("asleep until the relay's alarm sends")
				for i := 0; i < 2*60 && w.watch != nil && w.flight == nil; i++ {
					w.minutes(1, false)
				}
			}
			w.on = !w.on
			w.daemon(fmt.Sprintf("the alert turned on %v", w.on), func() { setAlerts(d.pilot, w.on) })
			if !w.on && (race || rng.IntN(2) == 0) {
				w.offStretch()
			}
		case k < 80:
			var quiet *quietHours
			if rng.IntN(3) > 0 {
				from := rng.IntN(24)
				quiet = &quietHours{From: fmt.Sprintf("%02d:00", from), To: fmt.Sprintf("%02d:30", (from+1+rng.IntN(10))%24)}
			}
			var err error
			w.daemon(fmt.Sprintf("quiet hours %v", quiet), func() { err = d.pilot.setAlertSettings(alertSettings{setQuiet: true, quiet: quiet}) })
			if err == nil {
				w.quiet = quiet
			}
		case k < 83:
			w.refusing, w.refusal = 1+rng.IntN(4), []int{http.StatusBadRequest, http.StatusPaymentRequired, http.StatusForbidden}[rng.IntN(3)]
			w.event("a faulty version refuses the next %d requests %d", w.refusing, w.refusal)
		case k < 86 && hostile:
			w.lies = 1 + rng.IntN(4)
			if rng.IntN(2) == 0 {
				w.skew = []time.Duration{90 * time.Minute, 20 * time.Hour, 72 * time.Hour, 10 * 365 * 24 * time.Hour, -3 * time.Hour, -48 * time.Hour}[rng.IntN(6)]
			} else {
				w.lieAlertedAt = []int64{w.now.AddDate(10, 0, 0).Unix(), w.now.AddDate(-1, 0, 0).Unix(), rng.Int64N(1 << 32)}[rng.IntN(3)]
			}
			w.event("the relay lies for %d answers: Date off %v, alertedAt %d", w.lies, w.skew, w.lieAlertedAt)
		case k >= 86 && k < 88:
			if w.lapsed[w.stored] {
				w.handOn()
				break
			}
			w.event("the purchase lapses")
			w.lapsed[w.stored] = true
			w.lostToLapse[w.last] = true
			if w.flight != nil {
				w.lostToLapse[w.flightAt.Unix()] = true
			}
		default:
			for _, ph := range w.phones {
				w.deliver(ph)
			}
		}
	}
	w.settle()
	for _, ph := range w.phones {
		for len(ph.queue) > 0 {
			w.deliver(ph)
		}
	}
}

// handOn has the owner's phone hand a new purchase on, as it does once the connector
// holds the stored one refused, and checks (10): the connector takes it.
func (w *stampWorld) handOn() {
	p := w.d.pilot
	p.mu.Lock()
	_, refused := p.standing()
	p.mu.Unlock()
	if !refused {
		return
	}
	proof := signedTransaction(monthly, w.now.Add(300*24*time.Hour))
	w.daemon("a phone hands a new purchase on", func() { p.setProof(proof) })
	p.mu.Lock()
	stored := p.st.Proof
	p.mu.Unlock()
	if stored != proof {
		w.fail("(10) a purchase handed on with the stored one refused was dropped")
	}
	w.stored, w.refused = proof, false
}

// offStretch is three minutes awake with the relay well, after which (7) no watch is left
// with the alert off, and if a request in them overtook the alarm's send, endedWait more,
// after which (6) the alert it delivered has its all-clear.
func (w *stampWorld) offStretch() {
	w.event("three minutes with the relay well")
	w.well = true
	before := w.last
	w.minutes(3, true)
	if l := w.last; l != before && w.overtaken[l] && len(w.lied) == 0 && !w.lostToLapse[l] && !w.lapsed[w.stored] {
		w.minutes(int(endedWait/time.Minute), true)
		for _, ph := range w.phones {
			if len(ph.got[l]) == 0 {
				w.fail("(6) the alert off, the %s never got the all-clear for the alert %d, whose send a request overtook", ph.name, l)
			}
		}
	}
	w.well = false
	if w.watch == nil || w.lapsed[w.watchProof] {
		return
	}
	p := w.d.pilot
	p.mu.Lock()
	r, now := p.st.Refusal, p.now()
	p.mu.Unlock()
	if r != nil {
		if at, ok := w.refusedAt[r.At.Unix()]; ok && now.Sub(r.At) >= refusedWhile && w.now.Sub(at) < refusedWhile {
			return // the clock set forward ended the run of refusals early
		}
	}
	w.fail("(7) the alert off, three minutes awake with the relay well leave its watch armed")
}

// settle runs the computer awake with the relay well, for up to two days, until it owes no
// all-clear and the relay holds no marker it will hear of, then checks (6) and, with the
// alert off, (7).
func (w *stampWorld) settle() {
	w.event("awake with the relay well")
	w.well = true
	for range 2 * 24 * 60 {
		if w.lapsed[w.stored] {
			w.handOn()
		}
		// With the alert off, only a send its own request overtook gets the connector's ear.
		p := w.d.pilot
		p.mu.Lock()
		a := w.alerted
		quiet := w.flight == nil && p.st.AllClear == nil && (a == nil || !w.on && p.st.mayWatch() == "" && (!w.overtaken[a.at.Unix()] || w.told[a.at.Unix()]))
		p.mu.Unlock()
		if quiet {
			break
		}
		w.minutes(1, true)
	}
	w.well = false
	if l := w.last; l != 0 && len(w.lied) == 0 && (w.reached[l] || w.told[l] || w.overtaken[l]) && !w.expired[l] && !w.lostToLive[l] && !w.dayEnded[l] && !w.lostToLapse[l] {
		for _, ph := range w.phones {
			if len(ph.got[l]) == 0 {
				w.fail("(6) the %s never got the all-clear for the relay's last alert, %d", ph.name, l)
			}
		}
	}
	if !w.on {
		w.offStretch()
	}
}
