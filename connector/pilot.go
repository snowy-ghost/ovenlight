package main

import (
	"cmp"
	"context"
	"crypto/ed25519"
	"crypto/rand"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"log"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"reflect"
	"runtime"
	"slices"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/snowy-ghost/ovenlight/connector/internal/copies"
	"github.com/snowy-ghost/ovenlight/connector/internal/jsonfile"
	"github.com/snowy-ghost/ovenlight/connector/internal/mailbox"
	"github.com/snowy-ghost/ovenlight/connector/internal/policy"
	"github.com/snowy-ghost/ovenlight/connector/internal/push"
)

// Pilot Light: notifications from apps, sealed for each device and carried by Pilot
// Light's relay (see internal/push), and the Offline Alert. Ovenlight registers each
// phone with each app's connector:
//
//	POST /__ovenlight/push  {"key", "to", "grant", "alerts", "wakes", "sleep"} -> {"push", "notifies"}
//
// and gives the owner's purchase, a proof from the store that sold it, to the admin API
// (/v1/pilot-light). Apps notify through `ovenlight notify`, or through
// OVENLIGHT_NOTIFY_URL when the connector runs them (see pilot_notify.go).
const (
	pushPath = "/__ovenlight/push"
	// heartbeatEvery is how often the connector checks in with the relay while the
	// Offline Alert is on. The relay sends the alert after two missed check-ins.
	heartbeatEvery = 5 * time.Minute
	// wakeQuiet is how long the computer is awake after a sleep before a check-in arms
	// the Offline Alert again, once the relay's watch from before it has sent its alert. A
	// Mac's short wakes in its sleep (Power Nap, maintenance) end sooner, so after one
	// sleep's alert they bring no other.
	wakeQuiet = 10 * time.Minute
	// stopAfterCut is how long the stop waits after a check-in it cut short, within
	// awaitHeartbeatEnd's 8 seconds with the stop's own 5.
	stopAfterCut = 2 * time.Second
	// restartGrace is how long the last check-in as the connector stops holds the sleep
	// alert, so a restart or an update brings none, and one that never comes back, as at
	// a FileVault Mac's login window, brings it then.
	restartGrace = 15 * time.Minute
	// endedWait is how long after the answer to a request that ended the relay's watch the
	// connector asks once more (see Ended), by when a send that request overtook has
	// landed: Cloudflare's Workers limits give a Durable Object alarm handler at most 15
	// minutes of wall time, and the relay's push fetches carry no timeout of their own.
	endedWait = 15 * time.Minute
	// refusedWhile is how long a run of refusals is asked on from its start: a check-in
	// every minute while the relay may hold a watch, or else askRenewal's hourly ask
	// (which bypasses hold: see askRenewal). A day after the first look at a held alert the
	// relay forgets it, and that look comes at most every and a minute after the refusal.
	refusedWhile = 24*time.Hour + 15*time.Minute
	// unheardAfter is how long the relay neither takes a check-in nor turns one down for
	// good (refusedForGood), the computer awake all the while, before the owner is told that
	// it takes none from this computer: a relay briefly down, or a network that comes up
	// slowly after a sleep, is back sooner.
	unheardAfter = 30 * time.Minute
	// relayAhead is how far ahead of the computer's clock the relay's time is taken for a
	// stamp, and stampAhead how far ahead of the relay's time a stamp goes on from the last
	// one kept: the phones count a message more than that ahead as sent then (quietSlack).
	relayAhead = 24 * time.Hour
	stampAhead = 5 * time.Minute
	// alertNews is how long after its stamp the phones sound a Offline Alert
	// (PushPresentation.alertNews on both): the latest the relay can send one that sounds.
	alertNews = 53 * time.Minute
	// copyMaxAge is the longest a phone keeps a copy, from when it was made, whatever the
	// copy's maxAge says (CopyStore.maxAge on both): copies.MaxAge, each app's default limit.
	copyMaxAge = copies.MaxAge * time.Second
)

// errNotSubscribed is a notify without an active Pilot Light purchase.
var errNotSubscribed = errors.New("no server delivers notifications for this computer: Pilot Light's do once the owner subscribes in Ovenlight on their phone (Settings, Pilot Light)")

// pilotState is <state>/pilot-light.json.
type pilotState struct {
	// Proof is the owner's purchase, "<store>:<proof>": the one the owner's Ovenlight
	// handed on while none counted here (see setProof), or the newer one the relay
	// answered with.
	Proof string `json:"proof,omitempty"`
	// ProofOwner is the login of the computer's owner while Proof is stored, so a computer
	// that changes hands forgets it (see keepOwnersProof): none until the owner is known,
	// and in a file a connector before 1.2.1 wrote.
	ProofOwner string `json:"proofOwner,omitempty"`
	// Until is when Proof's purchase stops counting, as the relay last answered: none
	// before its first answer.
	Until *mailbox.RelayTime `json:"until,omitempty"`
	// Pass is the pass the relay last answered a check-in for Proof's purchase with, which
	// each check-in and stop under it carries, so a flood from the computer's address
	// can't hold them off at the relay, even right after a restart (see push.Relay.Pass).
	Pass string `json:"pass,omitempty"`
	// Connector is this connector's ID with the relay, made once.
	Connector string `json:"connector"`
	// Sign is the seed of this connector's Ed25519 key, made once, which signs the
	// starter copies its invite links open (see mailbox.go).
	Sign string `json:"sign"`
	// Alerts is the Offline Alert's setting, nil for its default: on, unless the computer has
	// a battery and sleeps when its lid closes (see alertsOn).
	Alerts *bool `json:"alerts,omitempty"`
	// Quiet is the owner's quiet hours, in which the Offline Alert waits (see quietHours).
	Quiet *quietHours `json:"quiet,omitempty"`
	// AlertKey is this computer's key for its Offline Alert and its all-clear, made on first
	// need: the phones match the two by it, and APNs replaces the one with the other.
	AlertKey string `json:"alertKey,omitempty"`
	// AlertedAt is the relay's alertedAt the connector last sent an all-clear for, in Unix
	// seconds: one each (see allClear).
	AlertedAt int64 `json:"alertedAt,omitempty"`
	// LastAt is the last stamp a Offline Alert or all-clear took, in Unix seconds: the next
	// goes on from it (see stampLocked).
	LastAt int64 `json:"lastAt,omitempty"`
	// AllClear is the all-clear still owed to the owner's phones, if any, so a restart
	// resumes it (see allClear).
	AllClear *owedAllClear `json:"allClear,omitempty"`
	// AlertTo is the phones, by address, the relay took the Offline Alert for in the last
	// check-in it took with any: the ones an alert from it reaches, and its all-clear goes
	// to, even one an empty check-in or stop hears of after it. Empty is none, the line
	// having refused each, and absent all of them, as before any was recorded.
	AlertTo []string `json:"alertTo"`
	// Watched is the purchase the relay last took a watch for the Offline Alert under, until
	// it stops watching: a stop must name the same purchase, even after the stored one is
	// forgotten or replaced, and one a crash left watching is stopped at the next start.
	Watched string `json:"watched,omitempty"`
	// Took is when the relay last took a check-in that watches, and QuietUntil the end of
	// quiet hours that check-in sent (zero for none), which holds the relay's alert until
	// twice every and a minute after it: kept with Watched, so a restart knows whether the
	// watch has yet to send its alert (see armedLocked).
	Took       time.Time `json:"took,omitzero"`
	QuietUntil time.Time `json:"quietUntil,omitzero"`
	// Unanswered is the check-in that watches, saved as it goes and kept until the relay
	// answers one or refuses it: one with no answer may have reached the relay and armed
	// the watch (see mayWatch).
	Unanswered *sentCheckIn `json:"unanswered,omitempty"`
	// Ended is the empty check-in or stop that last ended the relay's watch, at its answer,
	// until the relay answers one more empty check-in endedWait after that: the relay's
	// alarm may have been sending the watch's alert as it landed, and delivered it after
	// the answer.
	Ended *sentCheckIn `json:"ended,omitempty"`
	// Sent is when the connector sent its last check-in, kept as it stops, so the next
	// process waits out the relay's minute since (see openPilot).
	Sent time.Time `json:"sent,omitzero"`
	// Refusal is the run of refusals the purchase is in: a 402 to any request or a refused
	// check-in began it, and only a request the relay takes under the purchase ends it,
	// never a failure or a restart. The connector asks on for refusedWhile from its start
	// (see heartbeat and askRenewal), and after that, under a purchase it holds, only once
	// a day while the run is under lapsedWhile old.
	Refusal *refusal `json:"refusal,omitempty"`
}

// sentCheckIn is a check-in under Proof, sent At: one that watches with quiet hours to
// QuietUntil (zero for none), with down messages To the phones by address, or the latest
// of these, and every phone, over a run with no answer.
type sentCheckIn struct {
	Proof      string    `json:"proof"`
	At         time.Time `json:"at"`
	QuietUntil time.Time `json:"quietUntil,omitzero"`
	To         []string  `json:"to,omitempty"`
}

// mayWatch is the purchase the relay may be watching this computer under: the one it took
// a watch under, else the one of a check-in with no answer, else none. The stop, the
// alert's estimate of the relay's alarm and the check-ins that keep it go by it.
func (st *pilotState) mayWatch() string {
	if st.Watched != "" || st.Unanswered == nil {
		return st.Watched
	}
	return st.Unanswered.Proof
}

// endWatch forgets the relay's watch, as a request it took ends it, with ended the ask
// after that (nil for none).
func (st *pilotState) endWatch(ended *sentCheckIn) {
	st.Watched, st.Took, st.QuietUntil, st.Unanswered, st.Ended = "", time.Time{}, time.Time{}, nil, ended
}

// settle forgets what the state keeps of the relay's watch under proof, a request under
// which the relay refused for good: the watch taken, the check-in with no answer and the
// ask after an end. What another purchase holds stays, since the refusal left the relay's
// watch as it was.
func (st *pilotState) settle(proof string) {
	if st.Watched == proof {
		st.Watched, st.Took, st.QuietUntil = "", time.Time{}, time.Time{}
	}
	if st.Unanswered != nil && st.Unanswered.Proof == proof {
		st.Unanswered = nil
	}
	if st.Ended != nil && st.Ended.Proof == proof {
		st.Ended = nil
	}
}

// refusal is a purchase's run of refusals: the purchase, by its proof's SHA-256 (see
// proofSum), and when it began.
type refusal struct {
	Proof string    `json:"proof"`
	At    time.Time `json:"at"`
}

func refusalOf(proof string, at time.Time) *refusal {
	return &refusal{Proof: proofSum(proof), At: at}
}

// of is whether the run is proof's.
func (r *refusal) of(proof string) bool { return r != nil && r.Proof == proofSum(proof) }

// pilot is the daemon's Pilot Light.
type pilot struct {
	path      string
	reg       *push.Registry
	relay     *push.Relay
	limit     *push.Limiter
	now       func() time.Time
	every     time.Duration // between check-ins: heartbeatEvery, but for development
	wakeQuiet time.Duration // wakeQuiet, but for development
	// poke asks the heartbeat loop to check in now, after something it depends on
	// changed, which dirty records until a check-in carries it.
	poke  chan struct{}
	dirty atomic.Bool

	mu        sync.Mutex
	st        pilotState
	tokens    map[string]string // notify token -> slug, for the apps the connector runs, new each run
	notifyURL string
	lastBeat  time.Time // the last check-in tried, on the wall clock
	malformed bool      // whether the relay answered it 400, refused before it touches any watch
	// lid is whether the computer sleeps when its lid closes, for the Offline Alert's
	// default, and loc the zone quiet hours are in: time.Local, but for tests.
	lid lidWatch
	loc *time.Location
	// upNext is when the all-clear owed (st.AllClear) is next tried, and upWait the wait
	// after that, from allClearWait.
	upNext time.Time
	upWait time.Duration
	// wake is when the heartbeat loop last ran, and since when the computer has been
	// awake: zero while it has been since the connector started.
	wake wakeWatch
	// clock is the relay's time, as its last answer put it, and undated whether one with no
	// Date came before any dated it, which is logged once (see dated).
	clock   relayClock
	undated bool
	// mapMissed is when a sweep first found each owner device gone from the app nodes'
	// maps, of the sweeps in a row that did, by the time since boot (see leftMaps), kept in
	// memory: a restart waits for one more.
	mapMissed map[string]time.Time
	// regs counts the owner registrations written in this run, which a sweep's owner pass
	// compares across its reads rather than any saved time with the clock (see leftMaps).
	regs atomic.Uint64
	// refused is a purchase whose check-in the relay turned down (403 or 402, say): asked
	// again only hourly, or once it changes or the owner's devices do. While the relay may
	// hold a watch, it's asked every minute for refusedWhile (see heartbeat).
	refused string
	// stopFailed is whether the last request was a stop that failed: past refusedWhile,
	// it's sent again hourly until the relay answers it.
	stopFailed bool
	// lineFull is the check-in (see lineKey) whose every phone the relay refused, past its
	// line of push.SleepLinePhones: sent again only hourly, or once the purchase or the
	// phones change.
	lineFull string
	// unpaid is the purchase the relay last answered 402 not_subscribed for while it was
	// the stored one, until it takes one: no request but the heartbeat's and askRenewal's
	// goes under it (see hold) until a phone hands it on.
	unpaid string
	// noPlace is the purchase the relay last answered 403 too_many_connectors or closed
	// for while it was the stored one, until it takes a request under it, and noPlaceFor
	// that code. Unlike unpaid it holds nothing back: a place that frees is taken at the
	// next request, with no phone handing anything on.
	noPlace, noPlaceFor string
	// heard is when the relay last answered about the stored purchase, or was last asked
	// by askRenewal, and ask that a phone handed a proof on since, which the relay hasn't
	// answered about yet: askRenewal asks at once, and hold lets requests under it go.
	heard time.Time
	ask   bool
	// reask is whether askRenewal's last ask has had no answer about the stored purchase
	// (see paid), until a request under it gets one or another purchase is stored.
	reask bool
	// sleepHeld is how many of the owner's phones the Offline Alert can't reach, past the
	// relay's push.SleepLinePhones, as of the last check-in.
	sleepHeld int
	// watchedElsewhere is whether the relay answered the last check-in 403 not_yours:
	// another purchase is watching this computer, so it takes none under this one.
	watchedElsewhere bool
	// cut is whether the last check-in that watches got no answer in this process, such as
	// one cut short as the connector stops: it may be on its way still (see stopWatch).
	cut bool
	// acked is the AlertedAt last saved, which check-ins and stops echo to the relay as
	// heard: only once the all-clear it owes is kept.
	acked int64
	// lastRefusal is the relay's last refusal of a request under the stored purchase, by
	// its code (see refusalCode), lastRefusalAt when, lastReason push.Error's Reason, and
	// lastUntil when its Retry-After ends, zero for none: the view's. A purchase stored in
	// its place or forgotten clears them, as does a request the relay takes under it (see
	// paid).
	lastRefusal   string
	lastRefusalAt time.Time
	lastReason    string
	lastUntil     time.Time
	// unheard is when the first check-in failed since the relay last took one or turned one
	// down for good, or since the computer last had none to send, with the time since boot
	// then: zero for none.
	unheard     time.Time
	unheardBoot time.Duration
	box         *mailboxState // the mailbox loop's (mailbox.go)
	counts      *pilotCounts  // what the owner's card shows (pilot_counts.go)
	// loopDone closes once the heartbeat loop has sent its last check-in or stop.
	loopDone chan struct{}
	// ending closes as the connector is uninstalled: the heartbeat loop stops the relay's
	// watch and ends.
	ending  chan struct{}
	endOnce sync.Once
}

// pilotPath is where Pilot Light's state is kept.
func pilotPath(stateDir string) string { return filepath.Join(stateDir, "pilot-light.json") }

func openPilot(stateDir string) (*pilot, error) {
	reg, err := push.OpenRegistry(filepath.Join(stateDir, "push.json"))
	if err != nil {
		return nil, err
	}
	p := &pilot{path: pilotPath(stateDir), reg: reg, limit: push.NewLimiter(), now: time.Now, every: checkInEvery(), wakeQuiet: wakeQuietFor(),
		poke: make(chan struct{}, 1), ending: make(chan struct{}), tokens: map[string]string{}, lid: lidWatch{check: lidCheck}, wake: wakeWatch{boot: sinceBoot}, loc: time.Local,
		relay: &push.Relay{Base: relayURL()}}
	data, err := jsonfile.ReadFile(p.path)
	damaged := false
	switch {
	case errors.Is(err, fs.ErrNotExist):
	case err != nil:
		return nil, err
	default:
		err := json.Unmarshal(data, &p.st)
		if err == nil && p.st.Sign != "" {
			_, err = p.signer()
		}
		// What reads is kept, the connector's ID and key above all, which the relay and the
		// invite links already out know it by, and the owner's phone sends the purchase
		// again: that beats keeping every app offline.
		if err != nil {
			if err := os.Rename(p.path, p.path+".damaged"); err != nil {
				return nil, err
			}
			log.Printf("Pilot Light: %s is damaged (%v), so it's moved to %s.damaged and Pilot Light keeps what it can read of it. If your purchase is lost, opening Ovenlight on your phone sends it again",
				p.path, err, filepath.Base(p.path))
			p.st = salvagePilot(data)
			if _, err := p.signer(); err != nil {
				p.st.Sign = ""
			}
			damaged = true
		}
	}
	if damaged || p.st.Connector == "" || p.st.Sign == "" {
		if p.st.Connector == "" {
			b := make([]byte, 16)
			rand.Read(b)
			p.st.Connector = base64.RawURLEncoding.EncodeToString(b)
		}
		if p.st.Sign == "" {
			seed := make([]byte, ed25519.SeedSize)
			rand.Read(seed)
			p.st.Sign = base64.StdEncoding.EncodeToString(seed)
		}
		if err := jsonfile.Save(p.path, p.st); err != nil {
			return nil, err
		}
	}
	p.relay.Answered, p.relay.Hold, p.relay.Done, p.relay.Dated, p.relay.Pass = p.answered, p.hold, p.paid, p.dated, p.pass
	if p.box, err = openMailbox(stateDir); err != nil {
		return nil, err
	}
	if reg.Lost() {
		for _, r := range ownersIn(p.box.ledger.Read()) {
			if err := reg.Set(r); err != nil {
				log.Printf("notifications: saving your phone's registration for %s again: %v", r.App, err)
			}
		}
	}
	p.counts = openCounts(stateDir, func() time.Time { return p.now() })
	p.upWait, p.acked = allClearWait, p.st.AlertedAt
	// The first check-in waits out the relay's minute since the last one sent, and no more.
	p.lastBeat = p.st.Sent
	p.dirty.Store(true)
	return p, nil
}

// ownersIn is the owner's phones as the mailbox's ledger last kept a copy for them, for a
// push.json lost or damaged. Each stands until the phone registers again, so its copies go
// on, and all that ends a registration ends it (see sweepPush); without one its slot would
// owe it a removal. The ledger has no word of its other switches, so they are off till
// then. The one sent to last comes last, for Set to keep of a phone's two keys for an app.
func ownersIn(rec mailbox.Record) (regs []push.Registration) {
	for _, slot := range rec.Slots {
		if to := slot.For; to != nil && to.Owner && slot.Kind == mailbox.KindCopy && slot.As != "" && slot.Owed.IsZero() {
			regs = append(regs, push.Registration{App: slot.App, Host: slot.Host, Device: to.Device, UserID: slot.As, Owner: true,
				To: to.To, Grant: to.Grant, Key: to.Key, Wakes: to.Wakes, Updated: slot.Sent})
		}
	}
	slices.SortFunc(regs, func(a, b push.Registration) int {
		return cmp.Or(a.Updated.Compare(b.Updated), strings.Compare(a.Key, b.Key))
	})
	return regs
}

// salvagePilot is what reads of a damaged pilot-light.json, field by field.
func salvagePilot(data []byte) pilotState {
	var st pilotState
	var fields map[string]json.RawMessage
	json.Unmarshal(data, &fields)
	for k, v := range fields {
		one, _ := json.Marshal(map[string]json.RawMessage{k: v})
		if json.Unmarshal(one, &pilotState{}) == nil {
			json.Unmarshal(one, &st)
		}
	}
	return st
}

// signer is the connector's Ed25519 key, whose public half every invite link carries.
func (p *pilot) signer() (ed25519.PrivateKey, error) {
	p.mu.Lock()
	defer p.mu.Unlock()
	seed, err := base64.StdEncoding.DecodeString(p.st.Sign)
	if err != nil || len(seed) != ed25519.SeedSize {
		return nil, errors.New("not an Ed25519 seed")
	}
	return ed25519.NewKeyFromSeed(seed), nil
}

// relayURL is Pilot Light's relay, or with OVENLIGHT_DEV=1 OVENLIGHT_RELAY_URL's: the
// purchase goes wherever this points.
func relayURL() string {
	if u := os.Getenv("OVENLIGHT_RELAY_URL"); u != "" && os.Getenv("OVENLIGHT_DEV") == "1" {
		return strings.TrimSuffix(u, "/")
	}
	return push.DefaultRelay
}

// checkInEvery is heartbeatEvery, or with OVENLIGHT_DEV=1 OVENLIGHT_HEARTBEAT_SECONDS (60
// to 600, the relay's range), so a test sees the Offline Alert in minutes.
func checkInEvery() time.Duration {
	if s, err := strconv.Atoi(os.Getenv("OVENLIGHT_HEARTBEAT_SECONDS")); err == nil && os.Getenv("OVENLIGHT_DEV") == "1" {
		return time.Duration(min(max(s, 60), 600)) * time.Second
	}
	return heartbeatEvery
}

// wakeQuietFor is wakeQuiet, or with OVENLIGHT_DEV=1 OVENLIGHT_WAKE_QUIET_SECONDS (0 to
// 600), so a test sees the all-clear soon after a restart that follows the alert.
func wakeQuietFor() time.Duration {
	if s, err := strconv.Atoi(os.Getenv("OVENLIGHT_WAKE_QUIET_SECONDS")); err == nil && os.Getenv("OVENLIGHT_DEV") == "1" {
		return time.Duration(min(max(s, 0), 600)) * time.Second
	}
	return wakeQuiet
}

// pilotView is Pilot Light as `GET /v1/pilot-light`, `status` and the MCP status tool
// show it. The times the relay keeps, Expires and MailboxHeldUntil, are on its clock, as
// the phones read them, and the times this computer heard an answer, CheckedIn and
// LastRefusalAt, on this computer's.
type pilotView struct {
	// Active is whether this computer has Pilot Light (see pilot.standing): a purchase is
	// stored and the relay didn't turn it down. Past Expires it stays on while the relay
	// asks the store whether it renewed (see pilot.askRenewal).
	Active bool `json:"active"`
	// Refused is a stored purchase the relay turned down, the last time it was asked, and
	// RefusedFor its code: push.CodeNotSubscribed, push.CodeTooManyConnectors or
	// push.CodeClosed, present exactly while Refused is.
	Refused    bool   `json:"refused,omitempty"`
	RefusedFor string `json:"refusedFor,omitempty"`
	// Expires is when the stored purchase stops counting, as the relay last said, for any
	// store: none before its first answer.
	Expires *time.Time `json:"expires,omitempty"`
	// Alerts is whether this computer's Offline Alert is on, and AlertsDefault whether that's
	// its default, which a battery and a lid that sleeps turn off.
	Alerts        bool        `json:"alerts"`
	AlertsDefault bool        `json:"alertsDefault"`
	Quiet         *quietHours `json:"quiet,omitempty"` // the Offline Alert's quiet hours
	// UTCOffset is this computer's offset from UTC now, in minutes, so a phone elsewhere
	// shows quiet hours as this computer's time.
	UTCOffset int `json:"utcOffset"`
	// Computer is this computer's name, as its Offline Alert names it.
	Computer string `json:"computer"`
	Devices  int    `json:"devices"` // devices registered for any app's notifications or copies
	// SleepPhoneLimit is how many of the owner's phones the Offline Alert can't reach, past
	// the relay's push.SleepLinePhones, as of the last check-in.
	SleepPhoneLimit int `json:"sleepPhoneLimit,omitempty"`
	// SleepWatchedElsewhere is set while another purchase is watching this computer for
	// the Offline Alert, so the relay takes no check-in under this one (asked again hourly).
	SleepWatchedElsewhere bool `json:"sleepWatchedElsewhere,omitempty"`
	// SleepNoPhone is set while Pilot Light is on and the Offline Alert is on, but none of
	// the owner's phones takes it (registered for it with an address), so the relay
	// watches nothing for it.
	SleepNoPhone bool `json:"sleepNoPhone,omitempty"`
	// SleepPhones is how many of the owner's phones take the Offline Alert, as the heartbeat
	// finds them, and SleepPhonesSeen when each last registered for it, by this computer's
	// clock, oldest first: a phone registers each time Ovenlight comes to the front with this
	// computer reachable, and one that changed nothing is written again only daily. A phone
	// with no time recorded counts in SleepPhones alone.
	SleepPhones     int         `json:"sleepPhones,omitempty"`
	SleepPhonesSeen []time.Time `json:"sleepPhonesSeen,omitempty"`
	// CheckedIn is when the relay last took a check-in that watches this computer for the
	// Offline Alert, while it watches: until that check-in's alert is due.
	CheckedIn *time.Time `json:"checkedIn,omitempty"`
	// UnheardSince is since when the relay has taken no check-in from this computer, once
	// they have failed for unheardAfter and it no longer watches this computer
	// for an Offline Alert one of the owner's phones takes.
	UnheardSince *time.Time `json:"unheardSince,omitempty"`
	// LastRefusal is the relay's last refusal of a request from this computer under the
	// stored purchase, since the connector started, by its code (see refusalCode), and
	// LastRefusalAt when.
	LastRefusal   string     `json:"lastRefusal,omitempty"`
	LastRefusalAt *time.Time `json:"lastRefusalAt,omitempty"`
	// LastRefusalReason is push.ReasonDay when LastRefusal was a send refused for the day's
	// 2,000 notifications, and LastRefusalUntil when its Retry-After ends, by this
	// computer's clock. Each is absent when it doesn't apply.
	LastRefusalReason string     `json:"lastRefusalReason,omitempty"`
	LastRefusalUntil  *time.Time `json:"lastRefusalUntil,omitempty"`
	// MailboxHeldUntil is while the mailbox sends nothing, or no copies, as the relay asked
	// for a pause or refused this computer, MailboxHeldFor the relay's code,
	// MailboxCopiesOnly whether it holds only copies and starters, as a pause does, and
	// MailboxRemovalsHeld whether it's a pause a revocation's own 429 brought, which holds
	// everything, revocations and wakes too.
	MailboxHeldUntil    *time.Time `json:"mailboxHeldUntil,omitempty"`
	MailboxHeldFor      string     `json:"mailboxHeldFor,omitempty"`
	MailboxCopiesOnly   bool       `json:"mailboxCopiesOnly,omitempty"`
	MailboxRemovalsHeld bool       `json:"mailboxRemovalsHeld,omitempty"`
	// RelayAheadSeconds is the relay's time less this computer's, in whole seconds, 0 before
	// its first answer: to show the relay's times on this computer's clock, and for doctor's
	// warning of a clock too far behind (clockChecks).
	RelayAheadSeconds int64 `json:"relayAheadSeconds,omitempty"`
	// Copies is copiesThinned while a round of this pace or the last held a copy back for
	// the budget, and copiesWaiting once the relay said none of its day's writes
	// are left, so no copy goes until 00:00 UTC (see mailboxState.copies), which shows as
	// a copies-only hold too.
	Copies string `json:"copies,omitempty"`
	// Apps are each app's counts over the last week (see pilot_counts.go).
	Apps []appCounts `json:"apps"`
	// TwoOwners is set while two people's nodes leave this computer no owner, so its
	// notifications and Offline Alert reach no phone (see oneOwnerLocked).
	TwoOwners *twoOwners `json:"twoOwners,omitempty"`
}

func (p *pilot) view() pilotView {
	on, byDefault := p.alertsOn()
	now := p.now()
	_, offset := now.In(p.loc).Zone()
	p.mu.Lock()
	v := pilotView{Alerts: on, AlertsDefault: byDefault, Quiet: p.st.Quiet, UTCOffset: offset / 60, Computer: computerName(), Apps: []appCounts{}}
	relayNow, _ := p.relayNowLocked(now) // the computer's clock before the relay's first answer, so 0 ahead
	v.RelayAheadSeconds = int64(mailbox.Wire(relayNow).Sub(now).Round(time.Second) / time.Second)
	if until := p.st.Until; until != nil {
		expires := mailbox.Wire(*until)
		v.Expires = &expires
	}
	v.Active, v.Refused = p.standing()
	switch {
	case v.Refused && p.unpaid == p.st.Proof:
		v.RefusedFor = push.CodeNotSubscribed
	case v.Refused:
		v.RefusedFor = p.noPlaceFor
	}
	if v.Alerts {
		v.SleepPhoneLimit = p.sleepHeld // an alert that's off reaches no phone, held back or not
		v.SleepWatchedElsewhere = p.watchedElsewhere
		// A refused purchase's watch isn't this computer's.
		if took := p.st.Took; !took.IsZero() && v.Active && now.Before(p.watchEnds(took)) {
			v.CheckedIn = &took
		}
		if since, ok := p.unheardLocked(now); ok && v.Active && v.CheckedIn == nil && !p.watchedElsewhere {
			v.UnheardSince = &since
		}
	}
	if at := p.lastRefusalAt; !at.IsZero() {
		v.LastRefusal, v.LastRefusalAt, v.LastRefusalReason = p.lastRefusal, &at, p.lastReason
		if until := p.lastUntil; !until.IsZero() {
			v.LastRefusalUntil = &until
		}
	}
	proof := p.st.Proof
	p.mu.Unlock()
	if hold, code, copyOnly, revocations := p.box.held(relayNow, proof); !hold.IsZero() {
		until := mailbox.Wire(hold)
		v.MailboxHeldUntil, v.MailboxHeldFor, v.MailboxCopiesOnly, v.MailboxRemovalsHeld = &until, code, copyOnly, revocations
	}
	seen := map[string]bool{}
	for _, reg := range p.reg.All() {
		seen[reg.Device] = true
	}
	v.Devices = len(seen)
	return v
}

// unheardLocked is since when the relay has taken no check-in from this computer, and whether
// that's worth telling (see unheardAfter). A sleep starts the wait over, on a copy of the
// wake watch, as the heartbeat loop may not have run since, and a change of the clock
// leaves it alone. p.mu is held.
func (p *pilot) unheardLocked(now time.Time) (time.Time, bool) {
	if p.unheard.IsZero() {
		return time.Time{}, false
	}
	failing := now.Sub(p.unheard)
	if d, ok := bootSince(p.wake.bootNow(), p.unheardBoot); ok {
		failing = d
	}
	wake := p.wake
	if awake := wake.note(now.Round(0), wakeGap); !awake.IsZero() {
		failing = min(failing, now.Sub(awake))
	}
	since := p.st.Took
	if since.IsZero() || since.After(p.unheard) {
		since = p.unheard
	}
	return since, failing >= unheardAfter
}

// pilotView is the view with each published app's counts.
func (d *daemon) pilotView() pilotView {
	v := d.pilot.view()
	var slugs []string
	for _, app := range d.config().Apps {
		slugs = append(slugs, app.Slug)
	}
	v.Apps, v.TwoOwners = d.pilot.counts.view(slugs), d.oneOwner().two
	if v.Active && v.Alerts && v.TwoOwners == nil {
		devices, known := d.ownerDevices()
		phones := sealable(devices) // as the heartbeat finds them
		v.SleepNoPhone, v.SleepPhones = known && len(phones) == 0, len(phones)
		if len(phones) == 0 {
			v.UnheardSince = nil // it had nothing to watch for
		}
		for _, k := range phones {
			if !k.Updated.IsZero() {
				v.SleepPhonesSeen = append(v.SleepPhonesSeen, k.Updated)
			}
		}
		slices.SortFunc(v.SleepPhonesSeen, time.Time.Compare)
	} else {
		v.UnheardSince = nil
	}
	tooLarge := d.pilot.box.tooLargeApps()
	for i := range v.Apps {
		v.Apps[i].TooLarge = tooLarge[v.Apps[i].Slug]
	}
	if v.Active && v.MailboxHeldUntil == nil {
		proof, _ := d.pilot.current()
		relayNow := d.pilot.relayTime(d.pilot.now())
		v.Copies = d.pilot.box.copies(relayNow, proof)
		if v.Copies == copiesWaiting {
			// A spent day holds copies and starters to the relay's next, as its 429 did:
			// the phones read the hold.
			until := mailbox.Wire(dayEnd(relayNow))
			v.MailboxHeldUntil, v.MailboxHeldFor, v.MailboxCopiesOnly = &until, push.CodeRateLimited, true
		}
	}
	return v
}

// The pilotView.Copies there are.
const (
	copiesThinned = "thinned"
	copiesWaiting = "waiting"
)

// current is the stored purchase, and whether hold keeps every request under it back.
func (p *pilot) current() (proof string, held bool) {
	p.mu.Lock()
	defer p.mu.Unlock()
	return p.st.Proof, p.heldLocked(p.st.Proof)
}

// hold is the one rule every request to the relay goes through (push.Relay.Hold, with
// paid as push.Relay.Done): under a purchase the relay refused (402) the connector asks
// nothing, and answers the relay's 402 itself, until a phone hands a proof on (see
// setProof). A computer whose owner let Pilot Light go costs the relay and the store
// one ask a day past refusedWhile, and nothing past lapsedWhile. The heartbeat holds its
// own requests (see heartbeat): its check-ins go on while the relay may hold its watch,
// and a stop always goes. askRenewal bypasses it too (see askRenewal).
func (p *pilot) hold(proof string) error {
	if p.held(proof) {
		return &push.Error{Status: http.StatusPaymentRequired, Code: push.CodeNotSubscribed, Message: "Pilot Light's relay no longer takes this purchase"}
	}
	return nil
}

// held is whether hold keeps a request under proof back.
func (p *pilot) held(proof string) bool {
	p.mu.Lock()
	defer p.mu.Unlock()
	return p.heldLocked(proof)
}

func (p *pilot) heldLocked(proof string) bool { return proof != "" && p.unpaid == proof && !p.ask }

// noPlaceCode is the code of the relay's 403 that leaves this computer no place under
// proof (see noPlace), or none.
func (p *pilot) noPlaceCode(proof string) string {
	p.mu.Lock()
	defer p.mu.Unlock()
	if proof == "" || p.noPlace != proof {
		return ""
	}
	return p.noPlaceFor
}

// paid notes how the relay answered a request under proof: a 402 not_subscribed for the
// stored purchase is kept, as is a 403 that leaves this computer no place under it
// (noPlace), each in place of the other, one for an older purchase leaving the stored one's
// standing as it is, and anything it took clears either, letting the heartbeat, the mailbox
// and at once the all-clear owed go again. Only an answer about the stored purchase, a 2xx,
// a 402 or the relay's coded 403, is the one a phone handing it on asked for (ask) and the
// one askRenewal waits for (reask): not a failure, a 5xx or a 429, a 4xx the relay sends
// before it looks at the purchase, or a 403 or a redirect from in front of it.
func (p *pilot) paid(proof string, err error) {
	var e *push.Error
	errors.As(err, &e)
	p.mu.Lock()
	defer p.mu.Unlock()
	if e != nil && proof == p.st.Proof {
		p.lastRefusal, p.lastRefusalAt, p.lastReason, p.lastUntil = refusalCode(e), p.now().Round(0), e.Reason, time.Time{}
		if e.RetryAfter > 0 {
			p.lastUntil = p.lastRefusalAt.Add(e.RetryAfter)
		}
	}
	// A request taken clears the last refusal, but for a limit whose Retry-After is still
	// ahead: the day's notifications stay spent while the heartbeat's check-ins go on.
	if err == nil && proof == p.st.Proof && !p.lastUntil.After(p.now()) {
		p.forgetRefusalLocked()
	}
	if proof == p.st.Proof && (err == nil || e != nil && (e.Status == http.StatusPaymentRequired || e.Status == http.StatusForbidden && e.Code != "")) {
		p.ask, p.reask = false, false
	}
	switch {
	case e != nil && e.Code == push.CodeNotSubscribed && proof == p.st.Proof:
		p.unpaid, p.noPlace, p.noPlaceFor = proof, "", ""
		p.refuseLocked(proof)
	case e != nil && (e.Code == push.CodeTooManyConnectors || e.Code == push.CodeClosed) && proof == p.st.Proof:
		p.unpaid, p.noPlace, p.noPlaceFor = "", proof, e.Code
		p.refuseLocked(proof)
	case err == nil && (p.unpaid == proof || p.noPlace == proof):
		p.unpaid, p.noPlace, p.noPlaceFor, p.upNext, p.upWait = "", "", "", time.Time{}, allClearWait
		if !p.mayHoldLocked(proof, p.now()) {
			p.pokeHeartbeat() // held until now (see heartbeat)
		}
		p.pokeMailbox()
	}
	if err == nil && p.st.Refusal.of(proof) {
		if err := p.saveLocked(func(st *pilotState) { st.Refusal = nil }); err != nil {
			log.Printf("Pilot Light: %v", err)
		}
	}
}

// refuseLocked begins a run of refusals for proof, unless one is under way. p.mu is held.
func (p *pilot) refuseLocked(proof string) {
	if !p.st.Refusal.of(proof) {
		at := refusalOf(proof, p.now().Round(0))
		if err := p.saveLocked(func(st *pilotState) { st.Refusal = at }); err != nil {
			log.Printf("Pilot Light: %v", err)
			p.st.Refusal = at
		}
	}
}

// recentLocked is whether proof is in no run of refusals, or one that began less than
// refusedWhile ago. A run saved while the clock ran ahead begins now. p.mu is held.
func (p *pilot) recentLocked(proof string, now time.Time) bool {
	r := p.st.Refusal
	if !r.of(proof) {
		return true
	}
	if r.At.After(now) {
		at := refusalOf(proof, now.Round(0))
		if err := p.saveLocked(func(st *pilotState) { st.Refusal = at }); err != nil {
			log.Printf("Pilot Light: %v", err)
			p.st.Refusal = at
		}
		return true
	}
	return now.Sub(r.At) < refusedWhile
}

// saveLocked saves the state with change made. p.mu is held.
func (p *pilot) saveLocked(change func(*pilotState)) error {
	st := p.st
	change(&st)
	if err := jsonfile.Save(p.path, st); err != nil {
		return err
	}
	if st.Proof != p.st.Proof {
		p.forgetRefusalLocked() // the stored purchase's, which this one replaces
		p.reask = false
	}
	p.st = st
	return nil
}

// forgetRefusalLocked clears the last refusal. p.mu is held.
func (p *pilot) forgetRefusalLocked() {
	p.lastRefusal, p.lastRefusalAt, p.lastReason, p.lastUntil = "", time.Time{}, "", time.Time{}
}

// refusalCode names the relay's refusal: its code, or its HTTP status for an answer with
// none, as from Cloudflare in front of it.
func refusalCode(e *push.Error) string {
	if e.Code != "" {
		return e.Code
	}
	return strconv.Itoa(e.Status)
}

// standing is whether the stored purchase counts, as every reader of it sees it: active,
// one is stored and the relay didn't turn it down at its last answer; refused, it did, for
// a 402 or for a 403 that leaves this computer no place under it. Only
// the relay says a purchase lapsed, never the clock: past its until the relay asks the
// store, and askRenewal makes sure it's asked. p.mu is held.
func (p *pilot) standing() (active, refused bool) {
	refused = p.st.Proof != "" && (p.unpaid == p.st.Proof || p.noPlace == p.st.Proof)
	return p.st.Proof != "" && !refused, refused
}

// askRenewalEvery is how often askRenewal asks the relay about a purchase that's past
// its until, or has none yet: the relay asks the store at most hourly too.
const askRenewalEvery = time.Hour

// recheckEvery is how often askRenewal asks about a purchase the relay hears nothing else
// about, whatever its until, so a refund or a revoked purchase is heard of. The relay asks
// the store about a purchase that counts weekly, on any request, so this bounds only a
// computer that sends the relay nothing else, whose active stays true until then.
const recheckEvery = 7 * 24 * time.Hour

// A purchase refused for longer than refusedWhile is asked about every lapsedEvery while
// its run of refusals is under lapsedWhile old: the stores go on trying a failed payment
// for up to about two months, and one that goes through turns Pilot Light on again with no
// phone's help.
const (
	lapsedEvery = 24 * time.Hour
	lapsedWhile = 100 * 24 * time.Hour
)

// askRenewal asks the relay about the stored purchase once the until it last answered has
// passed, or while it has answered none, so a computer with no watch and no mailbox round
// still hears of a renewal (a later until, or a newer proof) or a lapse (402). For a
// refund it asks once as it starts too, as a restart forgets a refusal whatever its age,
// and after recheckEvery without an answer, which a purchase that leaves this computer no
// place (noPlace) keeps however old its run of refusals, so a place that frees is taken.
// Any other answer about it moves heard on, so it asks only after askRenewalEvery without
// one: an answer that takes the purchase with its until still past, as while the relay
// counts it on grace, is asked about again hourly. A refused one is asked about once a
// phone hands it on again (see setProof), as a Play purchase back from account hold keeps
// its token, hourly while its run of refusals is under refusedWhile old and no check-in
// asks, so a relay fault that's fixed lifts the hold within the hour, and after that daily
// while the run is under lapsedWhile old. That is why it sends with no push.Relay.Hold,
// which would answer a refused purchase in the relay's place.
// An ask the relay doesn't answer about the purchase goes again each minute, once any
// Retry-After it set has passed, so a start ask that fails leaves no refusal unheard.
func (p *pilot) askRenewal(ctx context.Context) {
	p.mu.Lock()
	proof, now := p.st.Proof, p.now().Round(0) // wall time only, so a sleeping computer's days count
	relayNow, _ := p.relayNowLocked(now)
	lapsed := p.st.Until == nil || !relayNow.Before(*p.st.Until)
	if p.heard.After(now) {
		p.heard = now // a clock set back counts from now, as recentLocked does
	}
	since := now.Sub(p.heard)
	retry := p.heldLocked(proof) && !p.mayHoldLocked(proof, now) && p.recentLocked(proof, now)
	lapse := p.heldLocked(proof) && !p.recentLocked(proof, now) && now.Sub(p.st.Refusal.At) < lapsedWhile
	// A proof handed on is asked about at once, and while the relay can't be reached,
	// each minute.
	due := proof != "" && (p.ask && since >= time.Minute || p.reask && since >= time.Minute && !p.lastUntil.After(now) || (retry || p.unpaid != proof && lapsed) && since >= askRenewalEvery || lapse && since >= lapsedEvery || p.unpaid != proof && (p.heard.IsZero() || since >= recheckEvery && (p.noPlace == proof || p.recentLocked(proof, now))))
	if due {
		p.heard, p.reask = now, true // until paid hears an answer
	}
	p.mu.Unlock()
	if !due {
		return
	}
	relay := *p.relay
	relay.Hold = nil // its own rule, above
	_, err := relay.Send(ctx, proof, p.connectorID(), nil)
	if err != nil {
		log.Printf("Pilot Light: asking the relay whether the purchase renewed: %v", err)
	}
}

// setProof keeps proof in place of a stored one the relay turned down, or none, and
// otherwise leaves the stored one: the owner's phones hand one on only to a computer
// whose Pilot Light isn't active. Either way a proof handed on in place of a refused one,
// or the refused one again, has askRenewal ask the relay at once, whose answer says until
// when it counts, and lifts the hold on the all-clear owed, which goes again at once.
func (p *pilot) setProof(proof string) error {
	if err := push.CheckProof(proof); err != nil {
		return err
	}
	p.mu.Lock()
	defer p.mu.Unlock()
	active, refused := p.standing()
	if active || proof == p.st.Proof {
		if refused {
			p.ask, p.heard, p.upNext, p.upWait = true, time.Time{}, time.Time{}, allClearWait
			p.pokeHeartbeat()
		}
		return nil
	}
	if err := p.saveLocked(func(st *pilotState) { st.Proof, st.ProofOwner, st.Until, st.Pass = proof, "", nil, "" }); err != nil {
		return err
	}
	p.ask, p.heard, p.upNext, p.upWait = true, time.Time{}, time.Time{}, allClearWait
	p.pokeHeartbeat()
	p.pokeMailbox()
	return nil
}

// answered keeps what the relay's answer to a request under sent says of it: until when
// the purchase counts, and the newer proof it holds for it, which replaces the stored one
// for any store. An answer about another proof (an old watch's stop) changes nothing.
func (p *pilot) answered(sent, newer string, until time.Time) {
	p.mu.Lock()
	defer p.mu.Unlock()
	if sent != p.st.Proof {
		return
	}
	p.heard, p.ask = p.now().Round(0), false
	st := p.st
	if newer != "" && push.CheckProof(newer) == nil {
		st.Proof, st.Pass = newer, ""
	}
	if r := mailbox.RelayDate(until); !r.IsZero() && (st.Until == nil || !st.Until.Equal(r)) {
		st.Until = &r
	}
	if st.Proof == p.st.Proof && st.Until == p.st.Until {
		return
	}
	if err := jsonfile.Save(p.path, st); err != nil {
		log.Printf("Pilot Light: keeping what the relay said of the purchase: %v", err)
		return
	}
	if st.Proof != p.st.Proof {
		if !p.lastUntil.After(p.now()) {
			p.forgetRefusalLocked() // a renewal's limits run on, as paid keeps them
		}
		p.reask = false // as saveLocked clears it
		p.pokeHeartbeat()
		p.pokeMailbox()
	}
	p.st = st
}

// pass is passFor, taking p.mu.
func (p *pilot) pass(proof string) string {
	p.mu.Lock()
	defer p.mu.Unlock()
	return p.st.passFor(proof)
}

// passFor is the pass a check-in or stop under proof carries: the stored purchase's, and
// none under another.
func (st *pilotState) passFor(proof string) string {
	if proof != st.Proof {
		return ""
	}
	return st.Pass
}

func (p *pilot) forgetProof() error { return p.update((*pilotState).forgetProof) }

func (st *pilotState) forgetProof() { st.Proof, st.ProofOwner, st.Until, st.Pass = "", "", nil, "" }

// keepOwnersProof forgets the stored purchase once the computer's owner is someone other
// than the one it was stored for, whether that changed as the connector ran or while it
// was stopped: the purchase is the earlier owner's, and the new owner's phone would hand
// it on to their other computers. It notes the owner of one that has none noted, and does
// nothing while the owner isn't known, as before the config is read and while two people's
// nodes leave the computer none. An owner who only changed logins loses nothing: their
// phone hands the purchase on again when Ovenlight next opens.
func (d *daemon) keepOwnersProof() {
	p := d.pilot
	p.mu.Lock()
	defer p.mu.Unlock()
	owner := d.oneOwner() // with p.mu held, so that it's who owns the computer as the purchase is judged
	if !owner.known || owner.login == "" {
		return
	}
	noted, err := p.st.ProofOwner, error(nil)
	switch {
	case p.st.Proof == "" || noted != "" && owner.is(noted):
		return
	case noted == "":
		err = p.saveLocked(func(st *pilotState) { st.ProofOwner = owner.login })
	default:
		if err = p.saveLocked((*pilotState).forgetProof); err == nil {
			p.pokeHeartbeat()
			log.Printf("Pilot Light: forgot the earlier owner's purchase")
		}
	}
	if err != nil {
		log.Printf("Pilot Light: noting whose purchase this is: %v", err)
	}
}

func (p *pilot) update(change func(*pilotState)) error {
	p.mu.Lock()
	defer p.mu.Unlock()
	if err := p.saveLocked(change); err != nil {
		return err
	}
	p.pokeHeartbeat()
	return nil
}

func (p *pilot) pokeHeartbeat() {
	p.dirty.Store(true)
	select {
	case p.poke <- struct{}{}:
	default:
	}
}

// handlePush registers the calling phone's push key for this app, with its address, the
// grant the relay checks on every push there, and switches, or with "remove" forgets it.
// Only Ovenlight itself registers: a web page, even the app's own, sends Origin or
// Sec-Fetch-Site, and one that could register a device could send someone's
// notifications to it. A phone hands out an address and its grant only once the relay
// has confirmed it allows that grant there, so an address without one is refused.
//
// A registration's answer is {"push": bool, "notifies": bool}. notifies: this computer has
// Pilot Light, so the app can notify the phone. push: it has, and the registration would
// get an alert (its own, or the owner's Offline Alert while it's on) or a wake, so an
// address would be used now. An Android phone starts Firebase only once one says push. A
// change after it (Pilot Light starting or lapsing, the Offline Alert, the app's Keep Warm)
// reaches the phone at its next registration, which comes at each launch of Ovenlight and
// each time it comes back to the front, on either phone.
func (n *appNode) handlePush(w http.ResponseWriter, r *http.Request, c caller) {
	if r.Method != http.MethodPost {
		writeError(w, http.StatusMethodNotAllowed, codeBadRequest, "POST only")
		return
	}
	if r.Header.Get("Origin") != "" || r.Header.Get("Sec-Fetch-Site") != "" {
		writeError(w, http.StatusForbidden, codeBadRequest, "only Ovenlight registers devices")
		return
	}
	var body struct {
		Key    string        `json:"key"`
		To     *push.Address `json:"to"`
		Grant  string        `json:"grant"`
		Alerts bool          `json:"alerts"`
		Wakes  bool          `json:"wakes"`
		Sleep  bool          `json:"sleep"`
		Remove bool          `json:"remove"`
		// Misses are the openings since the last registration that found no copy, or an
		// old one, while this computer couldn't be reached.
		Misses struct {
			None int `json:"none"`
			Old  int `json:"old"`
		} `json:"misses"`
	}
	// An FCM token alone runs to 4,096 characters.
	if err := json.NewDecoder(io.LimitReader(r.Body, 8<<10)).Decode(&body); err != nil {
		writeError(w, http.StatusBadRequest, codeBadRequest, `send {"key", "to", "grant", "alerts", "wakes", "sleep"}, or {"key", "remove": true}`)
		return
	}
	key, err := push.ParseKey(body.Key)
	if err != nil {
		writeError(w, http.StatusBadRequest, codeBadRequest, err.Error())
		return
	}
	p, slug := n.host.pilot, n.App().Slug
	// The app was removed from Ovenlight on this phone, which deleted its key: nothing
	// sealed for that key, the Offline Alert included, would open. A change the registry
	// can't save is made all the same (see push.Registry), a registration's too, so what
	// follows from it goes, though the answer is 500. A removal's stays 500 until it's
	// saved, so the phone sends it again until then.
	if body.Remove {
		removed, err := p.reg.Remove(slug, c.DeviceID, body.Key, c.userID())
		if removed && c.Role == RoleOwner {
			p.pokeHeartbeat()
		}
		if err != nil {
			n.logf("notifications: forgetting a device: %v", err)
			writeError(w, http.StatusInternalServerError, codeInternal, "the connector couldn't record that; try again in a moment")
			return
		}
		writeJSON(w, http.StatusOK, struct{}{})
		return
	}
	if body.To != nil {
		if err := body.To.Check(); err != nil {
			writeError(w, http.StatusBadRequest, codeBadRequest, err.Error())
			return
		}
		if !push.ValidGrant(body.Grant) {
			writeError(w, http.StatusBadRequest, codeBadRequest, `"to" needs "grant": the phone's push grant for this app, 16 bytes in base64url with no padding`)
			return
		}
	} else {
		body.Grant = ""
	}
	// The name the phone registers through, which it holds the app at, is the one its key
	// is for.
	reg := push.Registration{App: slug, Host: c.host, Device: c.DeviceID, UserID: c.userID(), Owner: c.Role == RoleOwner, To: body.To, Grant: body.Grant, Key: body.Key,
		Alerts: body.Alerts, Wakes: body.Wakes, Sleep: body.Sleep && c.Role == RoleOwner, Updated: p.now()}
	// A phone registers again each time Ovenlight starts: an unchanged registration
	// written in the last day isn't written again, unless the last save failed.
	if same := p.reg.For(slug, func(old push.Registration) bool {
		at := old.Updated
		old.Updated = reg.Updated
		return reflect.DeepEqual(old, reg) && reg.Updated.Sub(at) < 24*time.Hour
	}); len(same) == 0 || p.reg.Unsaved() {
		if reg.Owner {
			p.regs.Add(1) // before the write, which a sweep's Keep may follow at once
		}
		err = p.reg.Set(reg)
		if reg.Owner {
			p.pokeHeartbeat()
		}
	}
	if reg.Owner {
		p.noteCall(slotKey(keyed{reg, key}))
	}
	if err != nil {
		n.logf("notifications: registering a device: %v", err)
		writeError(w, http.StatusInternalServerError, codeInternal, "the connector couldn't record that; try again in a moment")
		return
	}
	copies := n.App().keepsCopiesFor(c.Role)
	p.counts.missed(slug, c.DeviceID, body.Misses.None, body.Misses.Old, copies)
	sleepOn := false
	if reg.Sleep { // only a phone that takes the Offline Alert waits on the lid check
		sleepOn, _ = p.alertsOn()
	}
	notifies := p.notifies()
	writeJSON(w, http.StatusOK, map[string]bool{"notifies": notifies, "push": notifies && (reg.Alerts || sleepOn || reg.Wakes && copies)})
}

// notifies is a registration's notifies: this computer has Pilot Light, or its purchase is
// in a run of refusals under refusedWhile old. A phone told false lets its address go, so
// a refusal that clears within the day (a card the store retries, a relay fault) would
// otherwise leave every phone unreachable until Ovenlight next opens on it.
func (p *pilot) notifies() bool {
	p.mu.Lock()
	defer p.mu.Unlock()
	active, refused := p.standing()
	return active || refused && p.recentLocked(p.st.Proof, p.now().Round(0))
}

// active is whether this computer has Pilot Light, as the view's Active.
func (p *pilot) active() bool {
	p.mu.Lock()
	defer p.mu.Unlock()
	active, _ := p.standing()
	return active
}

// pilotAdminView is Pilot Light as the owner's admin API answers it: the view, and the
// stored proof as kept, which the owner's phones read to hand on to another of the owner's
// computers. The proof is a bearer credential, so it lives in this type alone, which only
// pilotRoutes builds: status, the CLI and the MCP server, which agents on this computer
// read, carry pilotView, which has none.
type pilotAdminView struct {
	pilotView
	Proof string `json:"proof,omitempty"`
}

// pilotRoutes are Pilot Light's routes in the owner's admin API.
func (d *daemon) pilotRoutes(mux *http.ServeMux) {
	adminView := func() pilotAdminView {
		d.keepOwnersProof()
		proof, _ := d.pilot.current()
		return pilotAdminView{d.pilotView(), proof}
	}
	answer := func(w http.ResponseWriter, err error) {
		if err != nil {
			log.Printf("Pilot Light: %v", err)
			writeError(w, http.StatusInternalServerError, codeInternal, "the connector couldn't record that; try again in a moment")
			return
		}
		writeJSON(w, http.StatusOK, adminView())
	}
	mux.HandleFunc("GET /v1/pilot-light", func(w http.ResponseWriter, r *http.Request) {
		writeJSON(w, http.StatusOK, adminView())
	})
	mux.HandleFunc("PUT /v1/pilot-light", func(w http.ResponseWriter, r *http.Request) {
		var body struct {
			Proof string `json:"proof"`
		}
		if err := json.NewDecoder(io.LimitReader(r.Body, 32<<10)).Decode(&body); err != nil {
			writeError(w, http.StatusBadRequest, codeBadRequest, `send {"proof": "<store>:<proof>"}`)
			return
		}
		d.keepOwnersProof() // an earlier owner's would stay in this one's place
		err := d.pilot.setProof(body.Proof)
		if errors.Is(err, push.ErrProof) {
			writeError(w, http.StatusBadRequest, codeBadRequest, err.Error())
			return
		}
		answer(w, err)
	})
	mux.HandleFunc("DELETE /v1/pilot-light", func(w http.ResponseWriter, r *http.Request) {
		answer(w, d.pilot.forgetProof())
	})
	mux.HandleFunc("PUT /v1/pilot-light/alerts", func(w http.ResponseWriter, r *http.Request) {
		body, err := io.ReadAll(io.LimitReader(r.Body, 1<<10))
		var change alertSettings
		if err == nil {
			change, err = parseAlertSettings(body)
		}
		if err != nil {
			writeError(w, http.StatusBadRequest, codeBadRequest, err.Error())
			return
		}
		answer(w, d.pilot.setAlertSettings(change))
	})
}

// notifyError is a notify the connector refuses, with what to answer an app.
type notifyError struct {
	status int
	code   string
	msg    string
	wait   time.Duration
}

func (e *notifyError) Error() string { return e.msg }

// notified is where a notify went, as POST /v1/notify and `notify --json` answer it.
type notified struct {
	Devices int `json:"devices"` // the phones it went to
	// PhoneLimit is the phones it's for that the relay didn't deliver it to: past its line
	// of push.LinePhones for this computer.
	PhoneLimit int `json:"phoneLimit,omitempty"`
	// Failed is the phones it's for whose push service didn't take it.
	Failed int `json:"failed,omitempty"`
}

// notify seals a message for every device of the people it's for that takes the app's
// notifications, and hands them to the relay. It returns where it went.
func (d *daemon) notify(ctx context.Context, slug string, to []string, everyone bool, title, body, path string) (notified, error) {
	p := d.pilot
	n := d.node(slug)
	starting := &notifyError{http.StatusServiceUnavailable, codeUnavailable, "this computer's apps are still starting; try again in a moment", 0}
	if n == nil {
		if slices.ContainsFunc(d.unstarted(), func(app App) bool { return app.Slug == slug }) {
			return notified{}, starting
		}
		return notified{}, &notifyError{http.StatusNotFound, codeNotFound, fmt.Sprintf("no app %q is published here", slug), 0}
	}
	title = strings.Join(strings.FieldsFunc(title, func(r rune) bool { return r == '\n' || r == '\r' || r == '\t' }), " ")
	title, body = push.Cut(push.Clean(title, false), push.MaxTitle), push.Cut(push.Clean(body, true), push.MaxBody)
	switch {
	case title == "":
		return notified{}, &notifyError{http.StatusBadRequest, codeBadRequest, "a notification needs a title", 0}
	case !push.ValidPath(path):
		return notified{}, &notifyError{http.StatusBadRequest, codeBadRequest, "path must be a path on the app's own site, starting with /, up to 512 bytes, with no backslash and no space at either end", 0}
	case !everyone && len(to) == 0:
		return notified{}, &notifyError{http.StatusBadRequest, codeBadRequest, "say who it's for, or everyone", 0}
	}
	// A call waits for the first guest sync at most once: after the wait, a guest still
	// doubted is skipped, even if the timer fired a hair before starting says syncWait is
	// up.
	waited := false
again:
	cfg := d.config()
	reaches, known := d.pilotReaches(cfg)
	meant := func(reg push.Registration) bool {
		return reg.Alerts && (everyone || slices.ContainsFunc(to, func(id string) bool { return sameUser(id, d.personOf(reg)) }))
	}
	wants := func(reg push.Registration) bool { return meant(reg) && reaches(reg) }
	// Without Pilot Light, a notification counts only where it would have reached a phone: one
	// that takes the app's notifications, of someone it's for. Not by `to`, which a phone sends
	// only to a computer with Pilot Light. One the relay left no place under the purchase
	// answers its 403 here too, uncounted, as the relay's own 403 is: the heartbeat and
	// askRenewal find a place that frees.
	proof, held := p.current()
	noPlace := p.noPlaceCode(proof)
	if proof == "" || held || noPlace != "" {
		if noPlace == "" && known && len(p.reg.For(slug, wants)) > 0 {
			p.counts.refused(slug)
		}
		switch {
		case proof == "":
			return notified{}, &notifyError{http.StatusPaymentRequired, codeNotSubscribed, errNotSubscribed.Error(), 0}
		case noPlace != "":
			return notified{}, relayRefusal(&push.Error{Status: http.StatusForbidden, Code: noPlace}, p.now())
		}
		return notified{}, relayRefusal(&push.Error{Status: http.StatusPaymentRequired, Code: push.CodeNotSubscribed}, p.now())
	}
	if !known {
		return notified{}, starting
	}
	// A guest it's for whose device the tailnet hasn't vouched for holds the notification
	// while this start's first guest sync may yet vouch for it (see daemon.starting), and
	// then it goes to everyone it reaches. Until then doubted can only mean "not vouched for
	// since this start": lacked is set only by a list, and away only by two map reads
	// relistAfter apart, longer than syncWait. A caller that gives up sends nothing.
	inApp := d.reachesApp(cfg)
	if !waited && d.starting() && len(p.reg.For(slug, func(reg push.Registration) bool {
		return reg.To != nil && !reg.Owner && meant(reg) && inApp(reg) && d.sh.doubted(reg.App, reg.Device)
	})) > 0 {
		after := d.after
		if after == nil {
			after = time.After
		}
		select {
		case <-d.synced:
		case <-after(syncWait - p.now().Sub(d.started)):
		case <-ctx.Done():
			return notified{}, starting
		}
		waited = true
		goto again
	}
	app := n.App()
	devices := p.reg.For(slug, func(reg push.Registration) bool { return reg.To != nil && wants(reg) })
	if len(devices) == 0 {
		return notified{}, nil
	}
	// The owner's go first, so a crowded line of push.LinePhones turns guests away before
	// the owner.
	slices.SortStableFunc(devices, func(a, b push.Registration) int {
		switch {
		case a.Owner == b.Owner:
			return 0
		case a.Owner:
			return -1
		}
		return 1
	})
	var people []string
	for _, reg := range devices {
		if person := d.personOf(reg); !slices.Contains(people, person) {
			people = append(people, person)
		}
	}
	msg := push.AppMessage{V: 1, Kind: "app", App: push.Cut(app.Name, push.MaxAppName), Title: title, Body: body,
		Path: path, ID: push.NewID(), At: p.now().Unix()}
	outs := make([]push.Outgoing, 0, len(devices))
	for _, reg := range sealable(devices) {
		msg.Host = reg.Host // the name the phone holds the app at, which a rename since doesn't move
		sealed, err := push.Seal(reg.key, msg)
		if err != nil {
			log.Printf("[%s] notifications: sealing for a device: %v", slug, err)
			continue
		}
		outs = append(outs, push.Outgoing{To: *reg.To, Grant: reg.Grant, Sealed: sealed})
	}
	// The day counts the phones sealed for, each of which the relay counts as one message.
	now := p.now()
	if len(outs) == 0 {
		return notified{}, nil
	}
	if ok, wait, day := p.limit.Allow(slug, people, len(outs), now); !ok {
		when, in := "for now", humanDuration(wholeMinutes(wait))
		if day {
			when = "in a day"
		}
		if wait > 90*time.Minute {
			in = "about " + humanDuration(wait.Round(time.Hour))
		}
		return notified{}, &notifyError{http.StatusTooManyRequests, codeRateLimited,
			fmt.Sprintf("%s has sent as many notifications as it may %s; try again in %s", app.Name, when, in), wait}
	}
	results, err := p.relay.Send(ctx, proof, p.connectorID(), outs)
	if e := (*push.Error)(nil); errors.As(err, &e) && e.WroteNothing() {
		// A 4xx comes before the relay counts anything: the batch it refused, and those
		// after it it never saw, go back to the app's day.
		p.limit.Return(slug, len(outs)-len(results), now)
	}
	sent, failed := p.settle(slug, outs, results)
	if len(failed) > 0 {
		// Its reasons are the push service's own text, so only the log has them.
		reasons := make([]string, len(failed))
		for i, res := range failed {
			reasons[i] = push.Cut(res.Reason, 60)
		}
		log.Printf("[%s] notifications: the phones' push service failed %d of %s: %q", slug, len(failed), plural(len(results), "send"), slices.Compact(slices.Sorted(slices.Values(reasons))))
	}
	if err != nil {
		err = relayRefusal(err, now)
		if ne := (*notifyError)(nil); errors.As(err, &ne) && ne.code == codeNotSubscribed {
			p.counts.refused(slug)
		}
		return sent, err
	}
	if sent.Devices == 0 && slices.ContainsFunc(failed, func(res push.Result) bool { return res.Passing }) {
		// It failed every phone it took, one for a reason that may pass: it can't send now,
		// which isn't nobody having a phone.
		return sent, &notifyError{http.StatusServiceUnavailable, codeUnavailable,
			"the phones' push service couldn't take the notification just now, so try again in a minute", time.Minute}
	}
	return sent, nil
}

// keyed is a registration with its key read.
type keyed struct {
	push.Registration
	key []byte
}

// sealable is the registrations whose key can be sealed for: one stored before keys were
// checked as they are now can't stop a send to everyone else.
func sealable(regs []push.Registration) []keyed {
	var out []keyed
	for _, reg := range regs {
		if key, err := push.ParseKey(reg.Key); err == nil {
			out = append(out, keyed{reg, key})
		}
	}
	return out
}

// settle drops the registrations whose address their push service no longer takes, or
// whose grant the phone no longer allows, counts the alerts the relay's line of
// push.LinePhones didn't deliver, and says where the message went, and the results of
// those the push service failed.
func (p *pilot) settle(slug string, sent []push.Outgoing, results []push.Result) (out notified, failed []push.Result) {
	for _, res := range results {
		switch res.Status {
		case push.StatusSent:
			out.Devices++
		case push.StatusPhoneLimit:
			out.PhoneLimit++
		case push.StatusFailed:
			failed = append(failed, res)
		}
	}
	out.Failed = len(failed)
	p.counts.phoneLimit(slug, out.PhoneLimit)
	if err := p.reg.Refused(sent, results); err != nil {
		log.Printf("notifications: forgetting the addresses of phones that no longer take them: %v", err)
	}
	return out, failed
}

// relayRefusal says what the relay's refusal means, at now, for whoever asked to notify.
func relayRefusal(err error, now time.Time) error {
	var e *push.Error
	switch {
	case !errors.As(err, &e):
		return &notifyError{http.StatusServiceUnavailable, codeUnavailable, "Pilot Light's relay can't be reached right now: " + err.Error(), 0}
	case e.Code == push.CodeNotSubscribed:
		return &notifyError{http.StatusPaymentRequired, codeNotSubscribed,
			"Pilot Light's relay didn't accept this computer's purchase. Once the subscription is active again, or the owner subscribes again, " +
				"opening Ovenlight on the phone with the subscription sends this computer what it needs.", 0}
	case e.Reason == push.ReasonDay:
		return &notifyError{http.StatusTooManyRequests, codeRateLimited,
			"Pilot Light's relay has delivered the 2,000 notifications a day it allows for your apps, counting each phone one reaches. " + deliversMore(now.Add(e.RetryAfter), now), e.RetryAfter}
	case e.Code == push.CodeRateLimited:
		return &notifyError{http.StatusTooManyRequests, codeRateLimited, "Pilot Light's relay asks for a pause: " + e.Error(), e.RetryAfter}
	case e.Code == push.CodeTooManyConnectors:
		return &notifyError{http.StatusServiceUnavailable, codeUnavailable, "This Pilot Light purchase is " + connectorLimit + ".", 0}
	case e.Code == push.CodeClosed:
		return &notifyError{http.StatusServiceUnavailable, codeUnavailable,
			"Support closed this Pilot Light purchase to all but the computers it named. The owner adds this computer by writing to " + supportEmail + ", and `ovenlight pilot-light` says what to send.", 0}
	}
	return &notifyError{http.StatusServiceUnavailable, codeUnavailable, strings.TrimSpace(fmt.Sprintf("Pilot Light's relay answered %d %s", e.Status, e.Code)), 0}
}

func (p *pilot) connectorID() string {
	p.mu.Lock()
	defer p.mu.Unlock()
	return p.st.Connector
}

// sameUser compares user IDs as apps see them: an owner's login without regard to ASCII
// case, a guest's ID exactly.
func sameUser(a, b string) bool {
	if strings.HasPrefix(a, "guest:") || strings.HasPrefix(b, "guest:") {
		return a == b
	}
	return policy.EqualFoldASCII(a, b)
}

// personOf is who a registration's device reaches its app as now, by user ID: the owner's
// login it registered as, or the guest's person, which a move changes, so it's read from
// the sharing state rather than kept. "" is no one.
func (d *daemon) personOf(reg push.Registration) string {
	if reg.Owner {
		return reg.UserID
	}
	if g := d.sh.guestFor(reg.Device, reg.App); g != nil {
		return g.UserID()
	}
	return ""
}

// reachesApp is whether a registration's device still reaches its app, published in cfg,
// so it may still have the app's notifications: the owner's, while they own it, or a
// guest's, while they're a guest. The owner's counts for an app only missing from cfg too,
// since the Offline Alert it may take is about the computer.
func (d *daemon) reachesApp(cfg Config) func(push.Registration) bool {
	owners := map[string]string{}
	for _, n := range d.snapshot() {
		owners[n.App().Slug] = n.ownerLogin()
	}
	return func(reg push.Registration) bool {
		app, ok := cfg.Find(reg.App)
		switch {
		case !ok && (!reg.Owner || cfg.unpublished(reg.App, reg.Updated)):
			return false
		case reg.Owner:
			owner := owners[reg.App]
			return owner == "" || sameUser(reg.UserID, owner)
		}
		return app.Shareable && d.sh.guestFor(reg.Device, app.Slug) != nil
	}
}

// sweepPush forgets the registrations of apps unpublished, of guests whose removal is on
// record, of owners' devices that no longer reach their app, and of those the app nodes'
// maps let go (see leftMaps): with inTailnet, the guest sync's from the tailnet's device
// list, also of devices it says the tailnet no longer holds. With no config file read, it
// forgets none. Forgetting is the whole of a removal: pushes stop at once, saved or not,
// and the mailbox finds the phone gone from what decides access (see reachesAs). One kept
// for a guest with no record gets nothing either (see reachesApp).
func (d *daemon) sweepPush(inTailnet func(push.Registration) bool) {
	d.mu.Lock()
	cfg, loaded := d.cfg, d.loaded
	d.mu.Unlock()
	if !loaded {
		return
	}
	reaches, left := d.reachesApp(cfg), d.leftMaps()
	keeps := func(reg push.Registration) bool {
		if reg.Owner {
			return reaches(reg)
		}
		return !cfg.unpublished(reg.App, reg.Updated) && !d.sh.removalOnRecord(reg.Device, reg.App)
	}
	var gone []push.Registration
	err := d.pilot.reg.Keep(func(reg push.Registration) bool {
		if keeps(reg) && (inTailnet == nil || inTailnet(reg)) && !left(reg) {
			return true
		}
		gone = append(gone, reg)
		return false
	})
	if err != nil {
		log.Printf("notifications: forgetting devices that no longer reach their apps: %v", err)
	}
	if len(gone) > 0 {
		d.pilot.pokeMailbox()
	}
	// The relay's armed Offline Alert, sealed for the owner's phones, leaves a phone gone at
	// the next check-in it takes.
	if slices.ContainsFunc(gone, func(reg push.Registration) bool { return reg.Owner && reg.Sleep && reg.To != nil }) {
		d.pilot.pokeHeartbeat()
	}
}

// leftMaps is whether an owner registration's device has left the network maps of every
// app node running, or stays in them only with its key expired, as a phone's Sign Out
// leaves it: a logout expires the key, and the device may stay listed, expired, until it's
// deleted. So a computer asleep through the phone's removal stops pushing to it, with no
// admin API. As with the guest sync's list, one map may be incomplete, so the device goes
// on a sweep relistAfter or more after the first in a row that found it gone, and one
// found again is kept. An offline device stays in the maps, and a phone forgotten by
// mistake registers again the next time Ovenlight comes to the front and its computer
// answers.
func (d *daemon) leftMaps() func(push.Registration) bool {
	now, held, read := d.pilot.now(), map[string]bool{}, false
	freed, sets := false, d.pilot.regs.Load()
	// The reads go by the time since boot where there is one, which a clock set back doesn't
	// move (see bootSince).
	at := now
	if boot := d.pilot.wake.bootNow(); boot > 0 {
		at = time.Time{}.Add(boot)
	}
	for _, n := range d.snapshot() {
		if n.status().Backend != "Running" {
			continue
		}
		ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		peers, err := n.peers(ctx)
		cancel()
		if err != nil {
			continue
		}
		read = true
		var vouched []string // the app's guests, as far as its node's map goes
		for _, p := range peers {
			held[p.ID] = held[p.ID] || !p.expired
			if !p.expired {
				vouched = append(vouched, p.ID)
			}
		}
		freed = d.sh.mapRead(at, n.App().Slug, vouched) || freed
	}
	if freed {
		d.pilot.pokeMailbox()
	}
	if !read {
		return func(push.Registration) bool { return false }
	}
	// Every owner registration, not only the Offline Alert's (see Owners): app notifications
	// and copies go to the rest too. One written since the reads began, which may have
	// missed its device, starts every owner device's count again, and one written after
	// this pass keeps every registration at Keep.
	regs := d.pilot.reg.All()
	gone, missed := map[string]bool{}, map[string]time.Time{}
	d.pilot.mu.Lock()
	if d.pilot.regs.Load() == sets {
		for _, reg := range regs {
			if !reg.Owner || held[reg.Device] {
				continue
			}
			if first, seen := d.pilot.mapMissed[reg.Device]; seen && at.Sub(first) >= relistAfter {
				gone[reg.Device] = true
			} else {
				missed[reg.Device] = cmp.Or(first, at)
			}
		}
	}
	d.pilot.mapMissed = missed
	d.pilot.mu.Unlock()
	return func(reg push.Registration) bool { return reg.Owner && gone[reg.Device] && d.pilot.regs.Load() == sets }
}

// startHeartbeat starts the heartbeat loop, whose last request awaitHeartbeatEnd waits
// for however soon a shutdown comes.
func (d *daemon) startHeartbeat() {
	done := make(chan struct{})
	d.pilot.mu.Lock()
	d.pilot.loopDone = done
	d.pilot.mu.Unlock()
	go func() {
		defer close(done)
		d.heartbeatLoop()
	}()
}

// heartbeatLoop keeps the relay watching for the Offline Alert while Pilot Light covers
// it, the alert is on and an owner's device takes it. It checks every 30 seconds on the
// wall clock, so after the computer wakes it checks in within half a minute, or once
// awake wakeQuiet if the watch sent its alert meanwhile. As the connector stops, it cuts
// short any check-in under way and ends with endHeartbeat's request.
func (d *daemon) heartbeatLoop() {
	p := d.pilot
	tick := time.NewTicker(30 * time.Second)
	defer tick.Stop()
	for {
		p.noteAwake()
		d.keepOwnersProof()
		d.heartbeat()
		ctx, cancel := d.opContext(30*time.Second, d.pilot.ending)
		d.allClear(ctx)   // after the check-in, whose answer may have said the alert went
		p.askRenewal(ctx) // after the check-in, whose answer may have said it renewed
		cancel()
		select {
		case <-d.stopping():
			d.endHeartbeat()
			return
		case <-p.ending:
			d.endHeartbeat()
			return
		case <-tick.C:
		case <-p.poke:
		}
	}
}

// noteAwake notes that the heartbeat loop runs now.
func (p *pilot) noteAwake() {
	now := p.now().Round(0)
	p.mu.Lock()
	defer p.mu.Unlock()
	p.wake.note(now, wakeGap)
}

// wakeGap is the gap between the heartbeat loop's runs that shows a sleep (see wakeWatch).
const wakeGap = 3 * time.Minute

func (d *daemon) heartbeat() { d.checkInFor(0) }

// checkInFor is the heartbeat's check-in. With a grace, as the connector stops, it is
// the last: one that holds the alert for that long, sent only while the watch is armed,
// or the stop of a watch no longer wanted.
func (d *daemon) checkInFor(grace time.Duration) {
	p := d.pilot
	now := p.now().Round(0) // the wall clock, which goes on while the computer sleeps
	// Taken before anything is read, so a change that lands meanwhile pokes the next
	// check-in, and put back unless this one goes.
	dirty, going := p.dirty.Swap(false), false
	defer func() {
		if dirty && !going {
			p.dirty.Store(true)
		}
	}()
	p.mu.Lock()
	proof, held := p.st.Proof, p.heldLocked(p.st.Proof)
	watched, last, refused, full := p.st.mayWatch(), p.lastBeat, p.refused, p.lineFull
	armed, awake, stopFailed := p.armedLocked(now), p.wake.awake, p.stopFailed
	justTook := p.justTookLocked(now)
	quiet, ended := p.st.Quiet, p.st.Ended
	if ended != nil && p.heldLocked(ended.Proof) {
		ended = nil // the relay answers nothing more under it
	}
	// A refusal while the relay may hold a watch can be its own fault, a bad version or
	// one rolled back, a 402 included, so it's asked again a minute on, as a failure is,
	// inside the relay's grace, and the purchase's hold waits. That goes on until the
	// relay has forgotten any alert it held.
	mayHold := p.mayHoldLocked(proof, now)
	p.mu.Unlock()
	usable := proof != "" && (!held || mayHold)
	if last.After(now) {
		last = time.Time{} // the wall clock was set back: a check-in is due
	}
	// The loop's ticks come a little early or late, so a wait of whole ticks ends on the
	// tick it's due. The relay takes a check-in 55 seconds after the last.
	since := now.Sub(last.Add(-time.Second)) // Sub saturates where adding would overflow
	devices, known := d.ownerDevices()
	on, _ := p.alertsOn()
	if usable && on && !known {
		return // who the owner's phones are isn't known yet: the relay's watch stands
	}
	owners := sealable(devices)
	want := usable && on && len(owners) > 0
	line := lineKey(proof, owners)
	if !want || d.signedOut(now) {
		p.mu.Lock()
		p.unheard = time.Time{} // no check-in goes, on purpose
		p.mu.Unlock()
	}
	if !want && watched == "" && ended != nil {
		// A clock set back by less than endedWait asks that much later, and one set back
		// further at once.
		if wait := now.Sub(ended.At); wait <= -endedWait || wait >= endedWait {
			watched = ended.Proof // asked once more, as a watch is ended
		}
	}
	again := time.Hour
	if mayHold {
		again = time.Minute
	}
	switch {
	case !want && watched == "":
		// Nothing to check in, so no answer will say the line holds any phone back.
		p.mu.Lock()
		p.sleepHeld, p.lineFull, p.watchedElsewhere = 0, "", false
		p.mu.Unlock()
		return
	case grace > 0 && !want:
		// A watch no longer wanted ends through the relay's stop, which, unlike a
		// check-in, it takes inside its minute.
		if err := p.stopWatch(); err != nil {
			log.Printf("Pilot Light: %v", err)
		}
		return
	case grace > 0 && !armed:
		return // the relay's watch stays as it is
	case usable && on && d.signedOut(now):
		return // the apps serve nobody, so the relay's watch sends the alert
	case grace == 0 && want && !armed && d.settling(now):
		return // the first check-in would say the apps are back before that's known
	case grace == 0 && since < time.Minute && (want || !justTook):
		return // the relay takes one check-in a minute, and a stop's one more: its watch's due time stands
	case !want && !mayHold && stopFailed && ended == nil && since < time.Hour:
		return // the relay holds no alert from this watch by now: its stop goes hourly (an ask after an end, each minute)
	case want && !armed && now.Sub(awake) < p.wakeQuiet:
		return // a short wake in a sleep whose alert went arms no other
	case want && proof == refused && !dirty && since < again:
		return // asked again hourly: a place can free up, as when another connector stops
	case want && line == full && !dirty && since < time.Hour:
		return // asked again hourly: a place on the line of push.SleepLinePhones frees up 30 days after its phone's last alert
	case grace == 0 && want && watched == proof && since < p.every && !dirty && refused != proof:
		return
	}
	going = true
	var ctx context.Context
	var cancel context.CancelFunc
	if grace > 0 {
		ctx, cancel = context.WithTimeout(context.Background(), 5*time.Second) // the connector is stopping
	} else {
		ctx, cancel = d.opContext(30*time.Second, d.pilot.ending)
	}
	defer cancel()
	// A watch no longer wanted (the alert off, the purchase forgotten) stops under the
	// proof that holds it.
	if watched != "" && !want {
		p.checkIn(ctx, watched, nil, "", now, 0, time.Time{}, mailbox.RelayTime{})
		return
	}
	key, err := p.alertKey()
	if err != nil {
		log.Printf("Pilot Light: %v", err)
		return
	}
	// The alert would land two check-ins and a minute on, after any grace, in the relay's
	// time, which the relay and the phones go by. In quiet hours, the relay holds it until
	// they end. One the relay sends late may land in quiet hours that begin after that, so
	// its until is theirs, and the phones take it quietly then, as just before them.
	at, relayAt := p.stamp(now)
	relayNow := mailbox.Wire(relayAt) // quiet hours and the alert's until go to the relay and the phones
	var quietUntil, quietFrom, until time.Time
	if quiet != nil {
		quietFrom, quietUntil = quiet.window(relayNow.Add(grace+2*p.every+time.Minute).In(p.loc), 0)
		if until = quietUntil; until.IsZero() {
			quietFrom, until = quiet.window(time.Unix(at, 0).In(p.loc), alertNews)
		}
	}
	if grace > 0 && quietUntil.Before(relayNow.Add(grace)) {
		quietUntil = relayNow.Add(grace)
		if until.Before(quietUntil) {
			quietFrom, until = time.Time{}, quietUntil // the restart's, not quiet hours'
		}
	}
	msg := push.DownMessage{V: 1, Kind: "down", Computer: computerName(), Key: key, ID: push.NewID()}
	if !until.IsZero() {
		msg.Until = until.Unix()
	}
	if !quietFrom.IsZero() {
		msg.QuietFrom = quietFrom.Unix()
	}
	msg.Apps, msg.More = d.publishedNames(push.MaxDownApps)
	seal := func(at int64) (down []push.Outgoing) {
		msg.At = at
		for _, reg := range owners {
			sealed, err := push.Seal(reg.key, msg)
			if err != nil {
				log.Printf("Pilot Light: sealing the offline alert for a device: %v", err)
				continue
			}
			down = append(down, push.Outgoing{To: *reg.To, Grant: reg.Grant, Sealed: sealed, Collapse: key})
		}
		return down
	}
	down := seal(at)
	if len(down) == 0 {
		return
	}
	// The relay takes a beat under a renewal or a successor of the purchase that holds the
	// watch. One under another purchase it answers not_yours while that purchase counts:
	// the watch stops under the proof that holds it, and the beat goes again, stamped after
	// any all-clear the stop owed. One that leaves this computer no place under the stored
	// purchase stops that watch too, which no check-in holds now, and nothing goes again.
	if p.checkIn(ctx, proof, down, line, now, at, quietUntil, relayAt) || watched == "" || watched == proof {
		return
	}
	p.mu.Lock()
	elsewhere, noPlace := p.watchedElsewhere, p.noPlace == proof
	p.mu.Unlock()
	if noPlace {
		p.checkIn(ctx, watched, nil, "", now, 0, time.Time{}, mailbox.RelayTime{})
		return
	}
	if elsewhere && p.checkIn(ctx, watched, nil, "", now, 0, time.Time{}, mailbox.RelayTime{}) {
		at, _ = p.stamp(now)
		p.checkIn(ctx, proof, seal(at), line, now, at, quietUntil, relayAt)
	}
}

// relayClock is the relay's time as an answer's Date header put it, and the computer's
// wall clock and time since boot (see sinceBoot) as it came.
type relayClock struct {
	date mailbox.RelayTime
	wall time.Time
	boot time.Duration
}

// dated notes the relay's time an answer carried, and that the relay answered: one with
// no Date leaves the computer's clock standing in.
func (p *pilot) dated(date time.Time) {
	now, boot := p.now().Round(0), p.wake.bootNow()
	p.mu.Lock()
	first := date.IsZero() && p.clock.date.IsZero() && !p.undated
	p.undated = p.undated || first
	if !date.IsZero() {
		p.clock = relayClock{date: mailbox.RelayDate(date), wall: now, boot: boot}
	}
	p.mu.Unlock()
	if first {
		log.Printf("Pilot Light: the relay's answer had no Date, so Keep Warm copies wait for one that has")
	}
	p.box.mu.Lock()
	p.box.heard, p.box.answered = p.box.heard || !date.IsZero(), true
	p.box.mu.Unlock()
}

// relayNowLocked is the relay's time at now, the computer's, as the last answer put it,
// and whether any has: before the first since the connector started, the computer's clock
// stands in. p.mu is held.
func (p *pilot) relayNowLocked(now time.Time) (mailbox.RelayTime, bool) {
	c := p.clock
	if c.date.IsZero() {
		return mailbox.StandIn(now), false
	}
	since := now.Sub(c.wall)
	if d, ok := bootSince(p.wake.bootNow(), c.boot); ok {
		since = d // the wall clock may have been set since
	}
	return c.date.Add(max(since, 0)), true
}

// bootNow is the time since boot, 0 where there's none: no release's platform (see
// sinceBoot), so only a test's.
func (w *wakeWatch) bootNow() time.Duration {
	if w.boot == nil {
		return 0
	}
	return w.boot()
}

// bootSince is the time from base to boot, two readings of the time since boot, and
// whether both were read and boot isn't below base, so it can stand for the time between.
func bootSince(boot, base time.Duration) (time.Duration, bool) {
	return boot - base, boot > 0 && base > 0 && boot >= base
}

// relayTime is the relay's time at now (see relayNowLocked).
func (p *pilot) relayTime(now time.Time) mailbox.RelayTime {
	t, _ := p.relayReading(now)
	return t
}

// relayReading is relayNowLocked under p.mu: the relay's time at now, and whether an
// answer dated it.
func (p *pilot) relayReading(now time.Time) (mailbox.RelayTime, bool) {
	p.mu.Lock()
	defer p.mu.Unlock()
	return p.relayNowLocked(now)
}

// stampLocked is the at of a Offline Alert or all-clear, in Unix seconds: the relay's time,
// at most relayAhead ahead of the computer's clock, as further the stamps would make old
// messages news on the phones for that long, and after the last stamp kept unless that
// one is more than stampAhead ahead of it, as a lying relay would leave it (relayAhead
// before the relay's first answer, while the computer's clock stands in). It returns the
// relay's time, so cut, too. p.mu is held.
func (p *pilot) stampLocked(st *pilotState, now time.Time) (int64, mailbox.RelayTime) {
	r, known := p.relayNowLocked(now)
	if limit := mailbox.StandIn(now.Round(0)).Add(relayAhead); r.After(limit) {
		r = limit
	}
	ahead := relayAhead
	if known {
		ahead = stampAhead
	}
	t := mailbox.Wire(r) // the alert's times go to the relay and the phones
	at := max(t.Unix(), min(st.LastAt+1, t.Add(ahead).Unix()))
	st.LastAt = at
	return at, r
}

// stamp is stampLocked on the state, which checkIn saves with the check-in the stamp is
// for, before its message goes.
func (p *pilot) stamp(now time.Time) (int64, mailbox.RelayTime) {
	p.mu.Lock()
	defer p.mu.Unlock()
	return p.stampLocked(&p.st, now)
}

// alertKey is this computer's key for its Offline Alert and its all-clear, made on first
// need.
func (p *pilot) alertKey() (string, error) {
	p.mu.Lock()
	defer p.mu.Unlock()
	if p.st.AlertKey == "" {
		if err := p.saveLocked(func(st *pilotState) { st.AlertKey = push.NewID() }); err != nil {
			return "", err
		}
	}
	return p.st.AlertKey, nil
}

// armedLocked is whether the relay's watch may have yet to send its alert, which it does
// two check-ins and a minute after the last it took, or after the end of quiet hours that
// check-in sent: a computer that sleeps through them and wakes just after checks in at
// once. p.mu is held.
func (p *pilot) armedLocked(now time.Time) bool {
	return p.st.mayWatch() != "" && now.Before(p.alarmLocked())
}

// alarmLocked is when the relay's watch sends its alert, unless a check-in comes first:
// the latest it may, a check-in with no answer counted as taken. p.mu is held.
func (p *pilot) alarmLocked() time.Time {
	from := p.st.Took
	if u := p.st.Unanswered; u != nil {
		from = maxOf(from, maxOf(u.At, u.QuietUntil))
	}
	return p.watchEnds(from)
}

// watchEnds is when a watch the relay last heard of at from sends its alert: two
// check-ins and a minute on, or as long after the end of quiet hours the last check-in it
// took sent. p.mu is held.
func (p *pilot) watchEnds(from time.Time) time.Time {
	return maxOf(from, p.st.QuietUntil).Add(2*p.every + time.Minute)
}

// mayHoldLocked is whether the relay may hold a watch for this computer that a check-in
// under proof keeps from alerting: one armed here, under no other purchase's watch, with
// proof's run of refusals, if any, under refusedWhile old. p.mu is held.
func (p *pilot) mayHoldLocked(proof string, now time.Time) bool {
	return p.st.mayWatch() != "" && !p.watchedElsewhere && p.recentLocked(proof, now)
}

// justTookLocked is whether the relay took a check-in that watches under a minute ago and
// was asked nothing since: it takes no other yet, but does take its stop, so an alert
// turned off ends before the computer can be put to sleep. p.mu is held.
func (p *pilot) justTookLocked(now time.Time) bool {
	since := now.Sub(p.lastBeat)
	return p.st.Watched != "" && p.st.Took.Equal(p.lastBeat) && since >= 0 && since < time.Minute
}

// lineKey names a check-in by its purchase and the phones its down messages go to.
func lineKey(proof string, phones []keyed) string {
	key := proof
	for _, reg := range phones {
		key += " " + reg.To.ID()
	}
	return key
}

// checkIn sends one check-in, or with no down messages asks the relay to stop watching,
// and records the outcome, line naming the check-in. Its down messages are stamped at,
// which goes to disk with the check-in before they do, and quietUntil is in the relay's
// time as it goes to it, relayNow being the relay's time at now. It reports whether the
// relay took it.
func (p *pilot) checkIn(ctx context.Context, proof string, down []push.Outgoing, line string, now time.Time, at int64, quietUntil time.Time, relayNow mailbox.RelayTime) bool {
	var quietEnds time.Time // quietUntil on this computer's clock, for the alert's own waits
	if !quietUntil.IsZero() {
		quietEnds = mailbox.WireOnComputer(now, relayNow, quietUntil)
	}
	p.mu.Lock()
	heard, prior, justTook := p.acked, p.st.Unanswered, p.justTookLocked(now)
	if len(down) > 0 {
		sent := &sentCheckIn{Proof: proof, At: now, QuietUntil: quietEnds}
		for _, out := range down {
			sent.To = append(sent.To, out.To.ID())
		}
		if prior != nil {
			sent.At, sent.QuietUntil = maxOf(sent.At, prior.At), maxOf(sent.QuietUntil, prior.QuietUntil)
			sent.To = withIDs(prior.To, sent.To)
		}
		st := p.st
		st.Unanswered = sent
		if err := jsonfile.Save(p.path, st); err != nil {
			log.Printf("Pilot Light: %v", err)
		}
		p.st = st
	}
	p.mu.Unlock()
	var beat push.Beat
	var err error
	if len(down) == 0 && justTook {
		beat, err = p.relay.Stop(ctx, proof, p.connectorID(), heard)
	} else {
		beat, err = p.relay.Heartbeat(ctx, proof, p.connectorID(), p.every, quietUntil, down, heard)
	}
	// The down messages the relay's line holds back, and those whose phone doesn't allow
	// their grant, by index: each once, and only the indexes sent.
	sent := func(indexes []int) map[int]bool {
		set := map[int]bool{}
		for _, i := range indexes {
			if err == nil && i >= 0 && i < len(down) {
				set[i] = true
			}
		}
		return set
	}
	watching, held, notAllowed := beat.Watching, sent(beat.Refused), sent(beat.NotAllowed)
	// The relay doesn't watch the phones that don't allow their grant, and their
	// registrations go without the address. The next check-in goes at the relay's floor,
	// with another grant the phone may hold for an app here.
	answers := make([]push.Result, len(down))
	for i := range notAllowed {
		answers[i].Status = push.StatusNotAllowed
		p.pokeHeartbeat()
	}
	if err := p.reg.Refused(down, answers); err != nil {
		log.Printf("Pilot Light: forgetting the addresses of phones that no longer allow the offline alert: %v", err)
	}
	p.mu.Lock()
	defer p.mu.Unlock()
	var bad *push.Error
	p.lastBeat, p.malformed = now, errors.As(err, &bad) && bad.Status == http.StatusBadRequest
	switch {
	case err == nil || refusedForGood(err):
		p.unheard = time.Time{}
	case len(down) > 0 && p.unheard.IsZero() && !errors.Is(err, context.Canceled): // not one the connector cut short
		p.unheard, p.unheardBoot = p.now().Round(0), p.wake.bootNow()
	}
	st := p.st
	p.cut, p.stopFailed = false, false
	switch {
	case err == nil:
		if len(held) != p.sleepHeld {
			p.sleepHeld = len(held)
			log.Printf("Pilot Light: the relay's %d-phone line keeps the offline alert from %s of the owner's", push.SleepLinePhones, plural(len(held), "phone"))
		}
		p.refused, p.lineFull, p.watchedElsewhere = "", "", false
		// The answer is about the newer proof it holds, which answered keeps in place of the
		// one sent, if any.
		if push.ValidGrant(beat.Pass) && cmp.Or(beat.Proof, proof) == st.Proof { // the relay makes it as a grant
			st.Pass = beat.Pass
		}
		if len(down) > 0 && len(held) == len(down) {
			p.lineFull = line
		}
		var ended *sentCheckIn
		if len(down) == 0 && st.mayWatch() != "" {
			ended = &sentCheckIn{Proof: proof, At: p.now().Round(0)} // the answer's time
		}
		st.endWatch(ended)
		if watching {
			st.Watched, st.Took = proof, now
			if !quietUntil.IsZero() {
				st.QuietUntil = quietEnds
			}
		}
		// The relay delivered the Offline Alert since, as it answers until a check-in or stop
		// echoes it: an all-clear follows, once each, to the phones the alert went to,
		// owed in the state before the echo goes. allClear drops it with the purchase gone.
		p.oweAllClearLocked(&st, beat.AlertedAt, at, now, prior)
		if len(down) > 0 {
			to := []string{}
			for i, out := range down {
				if !held[i] && !notAllowed[i] {
					to = append(to, out.To.ID())
				}
			}
			st.AlertTo = to
		}
	case refusedForGood(err):
		var e *push.Error
		elsewhere := errors.As(err, &e) && e.Code == push.CodeNotYours
		if elsewhere {
			log.Printf("Pilot Light: another purchase is watching this computer for the offline alert, so the relay takes no check-in under this one; asking again hourly")
		} else {
			log.Printf("Pilot Light: the relay refused a check-in: %v", err)
		}
		lapsed := len(down) == 0 && proof != st.Proof && e.Code == push.CodeNotSubscribed
		// A run begins under the stored purchase only. A refused stop under an older one,
		// with no run under way, begins one to time its retries by. Any other is timed by
		// the run there is, as two runs would keep beginning each other afresh, and a
		// check-in under a purchase handed on meanwhile leaves its run be.
		if r := st.Refusal; !lapsed && (proof == st.Proof && !r.of(proof) || proof != st.Proof && len(down) == 0 && r == nil) {
			st.Refusal = refusalOf(proof, now)
		}
		if lapsed {
			// An older purchase that lapsed holds no watch the relay sends, so its stop, or
			// the ask after one, is done.
			st.settle(proof)
		} else if len(down) == 0 {
			// A refused stop can be the relay's own fault too, so the watch it may hold
			// stays, and the stop goes again each minute, as does the ask after one
			// (Ended), until the run passes refusedWhile or another purchase is watching.
			if elsewhere || now.Sub(st.Refusal.At) >= refusedWhile {
				st.settle(proof)
			}
		} else {
			st.Unanswered = prior // the relay armed nothing with this one
			if proof == st.Proof {
				p.refused, p.watchedElsewhere = proof, elsewhere
			}
		}
	default:
		log.Printf("Pilot Light: checking in with the relay: %v", err)
		p.dirty.Store(true) // again in a minute
		p.stopFailed, p.cut = len(down) == 0, len(down) > 0
		if bad != nil && bad.Status == http.StatusTooManyRequests && len(down) > 0 {
			// The relay's rate limit comes before it touches any watch, so this check-in
			// armed nothing. A 5xx may come after, so its phones stay unanswered.
			if err := p.saveLocked(func(st *pilotState) { st.Unanswered = prior }); err != nil {
				log.Printf("Pilot Light: %v", err)
			}
		}
		return false
	}
	if !reflect.DeepEqual(st, p.st) || st.AlertedAt != p.acked {
		if err := jsonfile.Save(p.path, st); err != nil {
			log.Printf("Pilot Light: %v", err)
		} else {
			p.acked = st.AlertedAt
		}
		p.st = st
	}
	return err == nil
}

// withIDs is ids with each of more it lacks added, in a new slice.
func withIDs(ids, more []string) []string {
	ids = slices.Clone(ids)
	for _, id := range more {
		if !slices.Contains(ids, id) {
			ids = append(ids, id)
		}
	}
	return ids
}

// maxOf is the later of a and b.
func maxOf(a, b time.Time) time.Time {
	if b.After(a) {
		return b
	}
	return a
}

// refusedForGood reports whether the relay turned a request down for a reason another
// try won't change: a bad request, or a purchase it doesn't take. Anything else, its own
// 503, Cloudflare's 5xx or a rate limit, is worth another try.
func refusedForGood(err error) bool {
	var e *push.Error
	return errors.As(err, &e) && (e.Status == http.StatusBadRequest || e.Status == http.StatusPaymentRequired || e.Status == http.StatusForbidden)
}

// endHeartbeat is the heartbeat loop's last request. An uninstall, which a person does
// on purpose, stops the relay's watch, so no Offline Alert follows, and so does a rollback,
// to a release that may have no Pilot Light: either sends the all-clear owed once more
// too, as no connector may send it after. Any other stop, as the computer restarts or
// shuts down or an update swaps the binary, can't tell whether the connector comes back,
// so the watch stays, held restartGrace by one last check-in.
func (d *daemon) endHeartbeat() {
	select {
	case <-d.pilot.ending:
		if err := d.pilot.stopWatch(); err != nil {
			log.Printf("Pilot Light: %v", err)
		}
		ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
		d.allClear(ctx)
		cancel()
	default:
		d.checkInFor(restartGrace)
		d.pilot.keepSent()
	}
}

// keepSent saves when the last check-in went, for the next process.
func (p *pilot) keepSent() {
	p.mu.Lock()
	defer p.mu.Unlock()
	if sent := p.lastBeat; !sent.Equal(p.st.Sent) {
		if err := p.saveLocked(func(st *pilotState) { st.Sent = sent }); err != nil {
			log.Printf("Pilot Light: %v", err)
		}
	}
}

// uninstalling has the heartbeat loop stop the relay's watch and end, as the uninstall
// scripts ask before they remove the service, and waits for it a few seconds at most.
func (d *daemon) uninstalling() {
	d.pilot.end()
	d.awaitHeartbeatEnd()
}

// end has the heartbeat loop stop the relay's watch as it ends, rather than hold it.
func (p *pilot) end() { p.endOnce.Do(func() { close(p.ending) }) }

// stopWatch tells the relay to stop watching this computer, so no Offline Alert follows.
// With nothing watched it does nothing. A stop refused for good under one purchase settles
// only what's under it, so the check-in with no answer under another, which may have
// armed the watch, is stopped next: two stops at most.
func (p *pilot) stopWatch() error {
	for {
		p.mu.Lock()
		watched, cut, heard := p.st.mayWatch(), p.cut, p.acked
		p.mu.Unlock()
		if watched == "" {
			return nil
		}
		if cut {
			// A check-in with no answer may still be on its way: a moment makes it likelier,
			// not certain, to reach the relay before the stop, which refuses it then.
			time.Sleep(stopAfterCut)
		}
		alertedAt, took, err := sendStop(p.relay, watched, p.connectorID(), heard)
		if err != nil {
			return err
		}
		p.mu.Lock()
		p.cut = false
		now := p.now().Round(0)
		err = p.saveLocked(func(st *pilotState) {
			p.oweAllClearLocked(st, alertedAt, 0, now, st.Unanswered) // as a check-in's answer would
			if took {
				st.endWatch(&sentCheckIn{Proof: watched, At: now})
			} else {
				st.settle(watched)
			}
		})
		if err == nil {
			p.acked = p.st.AlertedAt
		}
		p.mu.Unlock()
		if err != nil || took {
			return err
		}
	}
}

// sendStop tells the relay to stop the watch held under proof for this connector, echoing
// heard, and returns the alertedAt it answers and whether it took the stop. One it refused
// for good is done too.
func sendStop(relay *push.Relay, proof, connector string, heard int64) (int64, bool, error) {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	beat, err := relay.Stop(ctx, proof, connector, heard)
	if err != nil && !refusedForGood(err) {
		return 0, false, fmt.Errorf("telling the relay this connector is stopping: %w", err)
	}
	return beat.AlertedAt, err == nil, nil
}

// awaitHeartbeatEnd waits, a few seconds at most, for the heartbeat loop's last request,
// or sends it here when no loop runs.
func (d *daemon) awaitHeartbeatEnd() {
	d.pilot.mu.Lock()
	done := d.pilot.loopDone
	d.pilot.mu.Unlock()
	if done == nil {
		d.endHeartbeat()
		return
	}
	select {
	case <-done:
	case <-time.After(8 * time.Second):
	}
}

// ownerDevices is the owner's phones that take the Offline Alert, from any app here, and
// whether they're known yet (see oneOwnerLocked).
func (d *daemon) ownerDevices() (devices []push.Registration, known bool) {
	reaches, known := d.pilotReaches(d.config())
	if !known {
		return nil, false
	}
	return slices.DeleteFunc(d.pilot.reg.Owners(), func(reg push.Registration) bool { return !reaches(reg) }), true
}

// oneOwner is the computer's one owner, and whether that's known yet.
type oneOwner struct {
	login string // "" for no one
	known bool
	two   *twoOwners // the two people, when theirs leave it no one
}

// is reports whether userID is the computer's one owner, known by now.
func (o oneOwner) is(userID string) bool {
	return o.known && o.login != "" && sameUser(userID, o.login)
}

// oneOwnerLocked is the computer's one owner, the one rule for whose apps, guests,
// feedback and Pilot Light the admin API answers for, and whom notify, the Offline Alert
// and the mailbox serve as the owner. It's the recorded owner, or with none the one
// person behind the untagged nodes. With two people's nodes on one connector it's no
// one, for both. It isn't known before the config is read. d.mu is held.
func (d *daemon) oneOwnerLocked() oneOwner {
	if !d.loaded {
		return oneOwner{}
	}
	owner, two := d.nodesOwnerLocked(d.cfg)
	return oneOwner{owner, true, two}
}

// oneOwner is oneOwnerLocked, taking d.mu.
func (d *daemon) oneOwner() oneOwner {
	d.mu.Lock()
	defer d.mu.Unlock()
	return d.oneOwnerLocked()
}

// pilotReaches is reachesApp for what Pilot Light sends, and whether the computer's one
// owner is known yet: an owner's registration counts only as that owner's. The others
// stay registered, and sweepPush, which forgets what reachesApp rejects, keeps them: a
// second person's node would otherwise leave the owner's phones
// without the Offline Alert and notifications until each opened Ovenlight again.
func (d *daemon) pilotReaches(cfg Config) (reaches func(push.Registration) bool, known bool) {
	owner, inApp := d.oneOwner(), d.reachesApp(cfg)
	return func(reg push.Registration) bool {
		return inApp(reg) && (!reg.Owner && !d.sh.doubted(reg.App, reg.Device) || reg.Owner && owner.is(reg.UserID))
	}, owner.known
}

// syncWait is how long after the connector starts a notify waits at most for the first
// guest sync (see starting).
const syncWait = 30 * time.Second

// starting is whether this start's first guest sync hasn't ended (see syncLoop), up to
// syncWait from the start, so a tailnet that never answers holds no notification longer.
func (d *daemon) starting() bool {
	select {
	case <-d.synced:
		return false
	default:
	}
	return !d.started.IsZero() && d.pilot.now().Sub(d.started) < syncWait
}

// publishedNames is the names of up to max published apps, for the Offline Alert, and how
// many more there are.
func (d *daemon) publishedNames(max int) (names []string, more int) {
	for _, app := range d.config().Apps {
		if len(names) == max {
			more++
			continue
		}
		names = append(names, push.Cut(app.Name, push.MaxAppName))
	}
	return names, more
}

// wholeMinutes rounds a wait up to whole minutes, at least one, to say it.
func wholeMinutes(d time.Duration) time.Duration {
	return max(time.Minute, (d + time.Minute - 1).Truncate(time.Minute))
}

// computerName is what the Offline Alert calls this computer: its name in macOS's
// Sharing settings, else its host name.
var computerName = sync.OnceValue(func() string {
	if runtime.GOOS == "darwin" {
		ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
		defer cancel()
		if out, err := exec.CommandContext(ctx, "/usr/sbin/scutil", "--get", "ComputerName").Output(); err == nil {
			if name := push.Clean(string(out), false); name != "" {
				return push.Cut(name, 80)
			}
		}
	}
	name, _ := os.Hostname()
	return push.Cut(push.Clean(strings.TrimSuffix(name, ".local"), false), 80)
})
