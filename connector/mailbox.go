package main

import (
	"cmp"
	"context"
	"crypto/ed25519"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"log"
	"maps"
	"mime"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"reflect"
	"slices"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/snowy-ghost/ovenlight/connector/internal/copies"
	"github.com/snowy-ghost/ovenlight/connector/internal/mailbox"
	"github.com/snowy-ghost/ovenlight/connector/internal/push"
	"github.com/snowy-ghost/ovenlight/connector/seal"
)

// Pilot Light's mailbox: while the owner has Pilot Light, the connector leaves each
// person's Keep Warm copy of each app on the relay, sealed for each of their phones (see
// internal/mailbox), plus a starter copy for each open invite, so a phone can open one
// while this computer can't be reached. One loop sends them, and only it writes the
// mailbox's ledger.
//
// What the relay should hold is worked out afresh at each round from what decides it: the
// sharing state, the config, the registrations and the ledger (see plan). Timers and
// failures only say when a copy goes, never what a slot holds, and a revocation waits on
// none of them. The ledger is written ahead of every PUT that names a new body or
// recipient (see mailbox.Ledger.Commit), so the index, which deletes whatever it leaves
// out, never deletes what the relay may still serve.
const (
	// mailboxBackstop is the longest between rounds that reach the relay.
	mailboxBackstop = 6 * time.Hour
	// mailboxAfterWrite is how long an app must be quiet after a write for a device sent a
	// copy within the pace to take another early. The connector has no sleep hook, so an
	// edit has to go before a lid closed soon after it: a minute is soon, and long enough
	// for a burst to end.
	mailboxAfterWrite = time.Minute
	// mailboxPace is how often a device takes a copy at most, but for one early copy.
	mailboxPace = 15 * time.Minute
	// mailboxRefresh is how old a copy sent unchanged may get before it's sent again,
	// so a phone doesn't count a current copy as old.
	mailboxRefresh = 12 * time.Hour
	// mailboxRetry is how long after a round that left anything undone the next one waits,
	// and a job's first wait after it failed.
	mailboxRetry = 5 * time.Minute
	// mailboxRetryMax is the longest a job waits after failures in a row.
	mailboxRetryMax = 30 * time.Minute
	// maxBoxApp is the most of one app's bodies the mailbox holds: an app past it is
	// left out, and status says so.
	maxBoxApp = 64 << 20
	// wakeTimeout is how long the wake has, after the round, however much it had left.
	wakeTimeout = 30 * time.Second
	// guestDayWrites is the per-guest share of a relay day's writes on this computer.
	guestDayWrites = 1_000
)

// Once roundTimeout has passed on the boot clock since a round began, the round starts no
// box request but the manifest or starter of the copy whose write already left (see capped
// and store), and a request that started finishes under its own timeout. It
// builds copies for planTimeout, half of it, and the index and uploads have the rest. It
// waits buildWait at most for one build, though copies.Store gives up on a build after
// half that.
var (
	roundTimeout = 10 * time.Minute
	planTimeout  = roundTimeout / 2
	buildWait    = time.Minute
)

// maxBoxObjects is the most objects the relay holds for a connector, and so the most one
// index names: the apps whose copies would take a round past it are left out, as one past
// maxBoxApp is.
var maxBoxObjects = 155_000

// maxManifest is push.MaxManifest, which tests lower.
var maxManifest = push.MaxManifest

// maxStarterDepth is how many builds a starter takes at most in a round, each asking for
// what the last one's answers named: the start page, its script, the data the script
// loads, and one to see nothing more is named. Once the paths settle, a round takes one.
const maxStarterDepth = 4

// A starter's name is the connector's on the relay from before its link exists (see
// reserveStarter) until starterHeld past its invite's end (see holdName), but at most
// starterDays from when it was taken, the relay's longest expiry for a starter. A link
// carries its sign only if the relay took the name within reserveTimeout.
const (
	starterHeld    = 30 * 24 * time.Hour
	starterDays    = 92 * 24 * time.Hour
	reserveTimeout = 10 * time.Second
)

// mailboxState is the loop's. All of it but the ledger and the day's writes, which a round
// saves in it, is in memory and only says when: losing it at a restart costs an extra
// build, upload or wake at most, or keeps an owner's phone at its removal until it calls
// again (see noteCall). Its times are on the boot clock (see sinceBoot), which neither
// setting the computer's clock nor the relay's moves, but for the deadlines the relay sets,
// in its time (see relayNowLocked): the hold, a held copy's pace and the day's writes.
type mailboxState struct {
	ledger *mailbox.Ledger
	poke   chan struct{}
	// naming is held by a round from when it reads the names its index carries until the
	// index answers, and by a starter's reservation as it writes its slot ahead (see
	// reserveStarter): an index names the slot or was applied before its PUT.
	naming sync.Mutex
	// The loop's own.
	built   map[string]stamp  // when each slot was last built for, by its key
	waits   map[string]wait   // each job's wait after a failure, by its key, and each revocation's, by slot
	paced   map[string]pace   // each device's pace (see pace), by app and device, and each starter's, by slot
	spent   guestSpent        // what each guest's copies wrote in the relay's day (see guestSpent)
	doubted map[string]doubt  // the tries in doubt under each lane slot's seq (see heldOwn)
	undone  stamp             // the last round that left something undone: the next waits mailboxRetry
	owing   map[string]string // the revocations that round held, their sums by slot (see due)
	seq     int64             // the highest seq written ahead or sent (see nextSeq)
	turn    int64             // the last turn taken (see take)
	last    time.Duration     // when an index last answered: 0 until one has since the start (see mailboxRound)
	began   time.Time         // when the first round since the start was planned (see aged)
	indexed []string          // the names it last indexed: a round is due when they change

	// mu is taken under the ledger's lock, by a save of the writes, and never held while
	// reaching the ledger.
	mu       sync.Mutex
	hold     mailbox.RelayTime // in the relay's time, no round before this, or for a pause no copies or starters (see failed)
	holdCode string            // the relay's code for the hold (see refusalCode)
	holdFor  string            // the proof the relay paused or refused (see holdsLocked)
	copyOnly bool              // the hold is a pause, which keeps back copies and starters, not every round (see failed)
	revoked  bool              // a revocation's own 429 brought the pause, which keeps back revocations and empty starters too (see send)
	writes   mailbox.Writes    // the relay's last word on the day's writes (see budget and saveWrites)
	heard    bool              // whether an answer since the start dated the relay's clock (see knowsLocked)
	answered bool              // whether the relay has answered since the start, with a Date or none (see send)
	shortAt  mailbox.RelayTime // when a round last held a copy or starter back for the budget, in the relay's time
	tooLarge map[string]bool
	gen      uint64                     // counts writes and pokes, so a round knows which came after it began
	wrote    map[string]stamp           // each app's last write through it, or member's first opening
	poked    uint64                     // the last poke's gen
	asked    map[string][]time.Duration // the wakes asked in the last hour, by address ID, and a copy's by device too ("device:" ID)
	calls    uint64                     // counts the owner's phones' registration calls since the start (see noteCall)
	called   map[string]uint64          // each phone's last call, by slot key, until a removal from a round begun after it lands
}

// guestSpent is the writes each guest's copies sent the relay in its day, the one the
// writes left are for (see knowsLocked), by user ID, each counted as it left whatever
// answer came (see store), and the guests whose copies send has held to that day's end
// (see dayHold). A starter's writes and the owner's copies' don't count. It's kept in
// memory: a restart starts the day's count over.
type guestSpent struct {
	day    int64
	writes map[string]int
	held   map[string]bool
}

// guestDay is guestSpent for the relay's day the writes left are for, started over when
// that day moved on.
func (b *mailboxState) guestDay() *guestSpent {
	b.mu.Lock()
	day := b.writes.Day
	b.mu.Unlock()
	if b.spent.writes == nil || b.spent.day != day {
		b.spent = guestSpent{day: day, writes: map[string]int{}, held: map[string]bool{}}
	}
	return &b.spent
}

// stamp is when something happened, and the writes and pokes before it (see gen): one
// came after it when its gen is higher, whatever the clocks say.
type stamp struct {
	at  time.Duration // on the boot clock, 0 for none
	gen uint64
}

// doubt is the digests of a lane slot's tries under seq that got no answer, or one in
// doubt, so the relay may have stored any of them. A new seq starts it over and a landing
// drops it, so all a run leaves behind is doubtsKept digests for a slot that never lands
// again in it.
type doubt struct {
	seq  int64
	sums [][32]byte
}

// doubtsKept is the most tries in doubt a slot keeps: a relay out of reach for days adds
// one a round.
const doubtsKept = 16

// wait is how long something the relay didn't take waits from its stamp: wait, or,
// lasting, until its app is written or the mailbox poked after it, or mailboxRefresh.
type wait struct {
	stamp
	wait    time.Duration
	lasting bool
	cut     bool   // the round ran out of time before it, which is no word on the copy
	kind    string // a revocation's or empty starter's, what failed; a job's is ""
}

// pace is a device's last build that ended, which the pace counts from (see mayCopy),
// and its last copy: when it went, and whether it went early, within the pace of the copy
// before, or was refused (see pace). Both are on the boot clock (see sinceBoot), which
// counts sleeps and which neither setting the computer's clock nor the relay's moves.
// Paces live in memory alone, so a restart forgets them, as a reboot starts that clock
// over. A build that sent nothing moves only at, so it never makes the next copy early. One
// the budget held (see hold), or a spent day's build (see finish), waits until the relay's
// time reaches until instead, a deadline in the relay's day, and one a round's unanswered
// probe held waits for the next round alone. None marks the last copy early (see hold),
// and the build that goes once it ends counts like any other.
type pace struct {
	at     time.Duration // on the boot clock
	gen    uint64        // as a stamp's
	copied time.Duration // on the boot clock, 0 for none
	tried  int64         // the turn the last copy took as its first write left, and again as it landed or was refused (see take, store and pace)
	early  bool
	until  mailbox.RelayTime // in the relay's time, or zero
	next   bool              // held for the round that held it only, so no clock reads it
	turn   bool              // it holds only the turn a try took, with no build or copy since the start (see store)
}

// within is whether boot, on the boot clock, is within a pace of the last copy.
func (p pace) within(boot time.Duration) bool {
	return p.copied > 0 && boot-p.copied < mailboxPace
}

// openMailbox opens the mailbox's state, its ledger Rebuilding if it starts over (see
// mailbox.OpenLedger).
func openMailbox(stateDir string) (*mailboxState, error) {
	l, err := mailbox.OpenLedger(filepath.Join(stateDir, "mailbox.json"))
	if err != nil {
		return nil, err
	}
	b := &mailboxState{ledger: l, poke: make(chan struct{}, 1), built: map[string]stamp{}, waits: map[string]wait{}, paced: map[string]pace{}, doubted: map[string]doubt{},
		tooLarge: map[string]bool{}, wrote: map[string]stamp{}, asked: map[string][]time.Duration{}, called: map[string]uint64{}}
	rec := l.Read()
	b.seq = rec.Seq
	for _, slot := range rec.Slots {
		b.seq, b.turn = max(b.seq, slot.Seq), max(b.turn, slot.Turn)
	}
	b.writes = rec.Writes
	return b, nil
}

// pokeMailbox asks for a round now: something a copy or a revocation depends on changed,
// at a person's pace (an owner's change, a claim, a removal, a node's first name, a
// purchase handed on). It brings a round even within the wait after one that left
// something undone, so every job builds again. A revocation owed since that round brings
// one by itself (see due).
func (p *pilot) pokeMailbox() {
	p.box.mu.Lock()
	p.box.gen++
	p.box.poked = p.box.gen
	p.box.mu.Unlock()
	select {
	case p.box.poke <- struct{}{}:
	default:
	}
}

// noteCall marks a registration call from an owner's phone by its slot's key, once the
// registry holds the registration: after Set, whose failed save keeps it in memory, or after
// the check that found it unchanged and skipped the write. A removal never marks. desire
// lifts an owner's phone's removal only with a mark, and a removal's landing drops the marks
// its round counted (see put). The order makes that safe: the mark comes after Set, and
// mailboxPlan reads the count before the plan reads the registry, so a call the round counts
// had its Set before that read. Then the removal went because the registration was
// forgotten after the call, and the phone must call again. A call after the round's count
// keeps its mark past the landing, and the next round lifts the removal. The count is its
// own, not gen, so every stamp keeps its meaning.
func (p *pilot) noteCall(slot string) {
	p.box.mu.Lock()
	p.box.calls++
	p.box.called[slot] = p.box.calls
	p.box.mu.Unlock()
}

// pokeMailboxSoon notes that the app's copies may have changed: a write through it, or a
// member's first opening lately. The loop's next tick, within 10 seconds, finds what may
// go. A registration needs none: the next tick finds the phone's slot.
func (p *pilot) pokeMailboxSoon(slug string) {
	p.box.mu.Lock()
	p.box.gen++
	p.box.wrote[slug] = stamp{p.wake.bootNow(), p.box.gen}
	p.box.mu.Unlock()
}

// held is until when the relay holds this computer back under proof at relayNow, both in
// the relay's time, as it asked or refused, the relay's code for it, whether it holds only
// copies and starters, and whether it's a pause a revocation's own 429 brought, which holds
// revocations and empty starters too (see send). Nothing while none is held.
func (b *mailboxState) held(relayNow mailbox.RelayTime, proof string) (until mailbox.RelayTime, code string, copyOnly, revocations bool) {
	b.mu.Lock()
	defer b.mu.Unlock()
	if b.holdsLocked(relayNow, proof) {
		return b.hold, b.holdCode, b.copyOnly && !b.revoked, b.copyOnly && b.revoked
	}
	return mailbox.RelayTime{}, "", false, false
}

// holdsLocked is whether the hold keeps a round under proof back at relayNow, in the
// relay's time. It holds back only the proof the relay paused or refused, so under a newer
// one, as an answer or a phone hands on, a round goes at once. b.mu is held.
func (b *mailboxState) holdsLocked(relayNow mailbox.RelayTime, proof string) bool {
	return relayNow.Before(b.hold) && b.holdFor == proof
}

// tooLargeApps is the apps left out of the mailbox for their size.
func (b *mailboxState) tooLargeApps() map[string]bool {
	b.mu.Lock()
	defer b.mu.Unlock()
	return maps.Clone(b.tooLarge)
}

// mailboxLoop looks for what the mailbox should do every 10 seconds while a purchase is
// stored, and at once when poked, as storing one does, so a write's copy goes within
// seconds of when it may, and a computer that slept catches up within seconds of waking.
func (d *daemon) mailboxLoop() {
	// The first round waits for the first guest sync. It forgets the registrations of
	// devices that no longer reach their apps (see sweepPush), and the tailnet's device list
	// and the app nodes' maps, or the maps alone when the list fails, vouch for the guests'
	// devices they hold (see sharing.doubted). An owner's phone that left the tailnet, which
	// push.json may have kept (saved before and never since), is only noted missing by that
	// sync, as those notes live in memory: a sweep relistAfter or more on forgets it, the
	// next sync about reconcileEvery later (see leftMaps).
	select {
	case <-d.synced:
	case <-d.stopping():
		return
	}
	tick := time.NewTicker(10 * time.Second)
	defer tick.Stop()
	for {
		var ticks <-chan time.Time
		if proof, _ := d.pilot.current(); proof != "" {
			ticks = tick.C
		}
		select {
		case <-d.stopping():
			return
		case <-d.pilot.box.poke:
		case <-ticks:
		}
		d.mailboxRound()
	}
}

// nextSeq is the seq for a manifest's PUT now: past the slot's last, and past every seq
// this connector sent since it started, so a PUT whose answer was lost before the ledger
// noted its seq can't make the relay refuse the next as stale after a clock set back. It's
// never below the time in Unix milliseconds, so once the seqs sent are lost (the ledger
// gone, or a save that failed before a restart) it stays ahead of every seq that went at a
// lower clock reading, but not of one that went before a clock set back or that a jump
// sent a day ahead: the relay refuses the next stale, and it goes again a day further
// each round (see boxRound.jump).
func (b *mailboxState) nextSeq(last int64, now time.Time) int64 {
	b.seq = max(last+1, b.seq+1, now.UnixMilli())
	return b.seq
}

// take is the next turn: a round takes one as it begins, which the slots its copies land
// in keep as their Turn, and each copy tried the next, which its pace keeps. Send orders
// slots by them, so neither clock's jumps move one ahead of another. A start goes on from
// the highest Turn saved, and seqs never move for one.
func (b *mailboxState) take() int64 {
	b.turn++
	return b.turn
}

// waiting is whether the job (kind "") or the revocation or empty starter of kind by key,
// of app, waits out a failure at boot, on the boot clock. A failure holds back only what
// failed: whatever goes next to the same key, as a removal over a failed off, is a first
// try.
func (b *mailboxState) waiting(key, kind, app string, boot time.Duration) bool {
	w, ok := b.waits[key]
	if !ok || w.kind != kind {
		return false
	}
	if w.lasting {
		b.mu.Lock()
		changed := b.wrote[app].gen > w.gen || b.poked > w.gen
		b.mu.Unlock()
		if changed {
			return false
		}
	}
	return boot < w.at+w.wait
}

// mayCopy is whether the device or starter by key may take a copy at relayNow in the
// relay's time and boot on the boot clock: none since start, held for the round before
// alone or until a time the relay's clock reached, as the ledger reads it (see nowLocked),
// its last build a pace ago, or, its last copy not early, the app written to since that
// build and then quiet mailboxAfterWrite, so the last edit goes before the computer can
// sleep.
func (b *mailboxState) mayCopy(key, app string, relayNow mailbox.RelayTime, boot time.Duration) bool {
	p, ok := b.paced[key]
	if !ok || p.turn {
		return true
	}
	b.mu.Lock()
	defer b.mu.Unlock()
	if p.next {
		return true
	}
	if !p.until.IsZero() {
		return !b.nowLocked(relayNow).Before(p.until)
	}
	if boot-p.at >= mailboxPace {
		return true
	}
	wrote := b.wrote[app]
	return !p.early && wrote.gen > p.gen && boot-wrote.at >= mailboxAfterWrite
}

// boxTarget is one object a round has the relay hold: a device's manifest, or an
// invite's starter.
type boxTarget struct {
	key     string // "m/<name>" or "s/<name>"
	app     string
	man     mailbox.Manifest // seq and made are set as it's sent
	seal    func(plain []byte) ([]byte, error)
	expires mailbox.RelayTime  // a starter's
	as      string             // who a copy or starter is built as (see job)
	to      *mailbox.Recipient // a copy's or revocation's phone, to wake once it lands
	job     *job               // a copy's or starter's
	changed bool               // whether it differs from what the relay was confirmed to hold
	seq     int64              // a changed one's, written ahead, and a revocation's or empty starter's, saved before its PUT (see send)
	added   []string           // the bodies writeAhead added to its slot
	unsent  []string           // and those it kept there from an unsent copy (see unwrite)
	sent    bool               // whether the relay may hold it: its PUT went, and no refusal came back
	tried   bool               // whether one of its writes left the computer this round, which took its device's turn and lets its manifest or starter go past the round's cap (see store)
	landed  bool
}

// sum is what the manifest says, seq and made aside.
func (t *boxTarget) sum() string {
	m := t.man
	m.Seq, m.Made = 0, time.Time{}
	data, _ := json.Marshal(m)
	h := sha256.Sum256(data)
	return hex.EncodeToString(h[:])
}

// paths is Slot.Paths for a copy, nil for anything else.
func (t *boxTarget) paths() []string {
	if t.man.Kind != mailbox.KindCopy {
		return nil
	}
	var sums []string
	for _, e := range t.man.Entries {
		sums = append(sums, pathSum(e.Path))
	}
	slices.Sort(sums)
	return sums
}

// pathSum is how Slot.Paths names a path: the first 8 bytes of its SHA-256, in hex.
func pathSum(path string) string {
	h := sha256.Sum256([]byte(path))
	return hex.EncodeToString(h[:8])
}

// removalDue is whether a copy the slot may have handed its phone keeps a path its
// person's copy as last built has lost: a build took it away, for another phone or the
// direct path, so the slot takes the copy at its pace rather than at the next write, poke
// or refresh, its PUT in doubt or not. A path whose sum another shares looks kept, which
// delays its removal to the refresh at most: offs never come this way.
func removalDue(slot mailbox.Slot, saved *copies.Manifest) bool {
	if saved == nil || slot.Kind != mailbox.KindCopy {
		return false
	}
	kept := map[string]bool{}
	for _, e := range saved.Entries {
		kept[pathSum(e.Path)] = true
	}
	return slices.ContainsFunc(slot.Paths, func(p string) bool { return !kept[p] })
}

func (t *boxTarget) revocation() bool {
	return t.man.Kind == mailbox.KindRemoved || t.man.Kind == mailbox.KindOff
}

// placeholder is an empty starter, which keeps a name no starter should go to (see
// holdName). It goes as a revocation does: one small write naming no body, outside the
// budget for copies and starters.
func (t *boxTarget) placeholder() bool { return t.man.Kind == mailbox.KindStarter && t.job == nil }

// copyClass is whose pace floor a write takes as it leaves (see store): the owner's copies',
// guests' copies' and starters', or none, as a revocation's, an empty starter's or a
// reserved name's takes.
type copyClass uint8

const (
	notACopy copyClass = iota
	ownersCopy
	guestsCopy
)

func (r *boxRound) classOf(t *boxTarget) copyClass {
	switch {
	case t.revocation() || t.placeholder():
		return notACopy
	case r.owner.is(t.as):
		return ownersCopy
	}
	return guestsCopy
}

func (t *boxTarget) bodies() []string {
	var out []string
	for _, e := range t.man.Entries {
		if !slices.Contains(out, e.Body) {
			out = append(out, e.Body)
		}
	}
	return out
}

// bodySource is where a body is on disk: in which app's copies, for whom.
type bodySource struct {
	store  *copies.Store
	userID string
}

// boxRound is one round's work.
type boxRound struct {
	d       *daemon
	cfg     Config
	owner   oneOwner // whom the owner's slots are for (see plan)
	now     time.Time
	began   time.Time // the mailbox's first round since the start (see aged)
	gen     uint64    // the writes and pokes before it began (see stamp)
	paused  bool      // a rate limit holds copies and starters back (see failed)
	turn    int64     // its turn (see take)
	proof   string
	rec     mailbox.Record
	sources map[string]bodySource // by SHA-256
	jobs    map[string][]*job     // the jobs that may build, by app
	targets []*boxTarget
	ahead   []*boxTarget // those written ahead (see unwrite)
	// uploaded is each body tried this round, and how it went, and found what this round's
	// index named that the relay didn't find missing, nil while none answered (see unwrite).
	uploaded map[string]error
	found    map[string]bool
	// boot is now on the boot clock (see sinceBoot), which a device's pace is on.
	boot time.Duration
	// relayNow is the relay's time as the plan read it, once, and paceAt its pace as the
	// ledger read it then (see nowLocked): the plan judges every hold by the one reading,
	// and the round spends from that pace alone (see send).
	relayNow, paceAt mailbox.RelayTime
	// calls is the owner's phones' registration calls before it began, and called their
	// marks then, by slot key (see noteCall).
	calls  uint64
	called map[string]uint64
	// want is what each slot should hold this round, by key (see desire): a kind, or
	// wantGone or wantUnnamed. The index, the revocations, the jobs and settle all read it.
	want map[string]string
	// unindexed is a round no index the relay answered has left its gone slots and its
	// unnamed slots' bodies out of, so the relay may still hold what they name: they stay in
	// the ledger.
	unindexed bool
	// deferred is a round that dropped its jobs for a revocation's first try or a slot
	// leaving the relay. The bodies no slot names after it stay in the ledger for the next
	// round that keeps its jobs, whose copies use the same names (see settle).
	deferred bool
	// live are the slots with a registration that reaches the app, and onDevice the devices
	// registered for each app, by app, device and host (see plan).
	live     map[string]keyed
	onDevice map[string]bool
	// hosts is each app's node's name in the plan's snapshot, by app, none while its node is
	// gone or has no name yet.
	hosts map[string]string
	// fresh are the recipients of live slots whose registration changed since, to save.
	fresh    map[string]*mailbox.Recipient
	tooLarge map[string]bool
	// taken are the bodies whose object name the relay says is another connector's: the
	// ledger forgets their names, so the next build gives them new ones.
	taken []string
	// outcome is how each job built this round fared, by its key: none failed, failed, or
	// waits until its app changes (see wait).
	outcome map[string]int
	undone  bool // whether the round left something undone (see mailboxRetry)
	jumped  bool // whether a stale manifest or index moved the seqs ahead this round (see jump)
	// settles is whether this is a mailbox round, whose settle saves the writes left its
	// PUTs heard. A PUT outside one, as an invite's starter name goes, saves them itself.
	settles bool
	// wanted are the slots the plan has hold a copy or starter, of nodes that are up,
	// rebuilding whether one of them hasn't landed since the ledger started over, within a
	// day of it, so no index goes, and cleared whether the index that ends it went (see
	// mailbox.Record.Rebuilding).
	wanted     []string
	rebuilding bool
	cleared    bool
	// held are the slots of guests in doubt that owe no revocation (see wantOf): the round
	// neither writes them nor drops them, so the index names them, known or not, and the
	// ledger's rebuild waits for them as for the slots it wants.
	held map[string]bool
	// marked is each revocation's slot as it was before send's mark and as the mark left
	// it, by key: settle puts back what a revocation the relay can't hold changed.
	marked map[string][2]mailbox.Slot
}

// How a job fared, each outranking those before it (see fare), so a slot that failed goes
// again soon whatever the relay refused of another.
const (
	jobDone = iota
	jobLasting
	jobCut // the round ran out of time before it: goes again within mailboxRetry, or on a write
	jobFailed
)

// What a slot may want besides a kind it may hold.
const (
	wantGone    = "gone"    // the slot leaves the ledger once an index the relay answered leaves it out
	wantUnnamed = "unnamed" // its bodies leave the relay, its manifest stays, and the slot keeps its recipient and As
	wantHeld    = "held"    // it stays as it is, named, and takes no copy (see untaken and copies.Store.Lost): wantOf turns it into r.held
)

// owes is the revocation the slot owes its phone this round, or "".
func (r *boxRound) owes(key string) string {
	if w := r.want[key]; w == mailbox.KindRemoved || w == mailbox.KindOff {
		return w
	}
	return ""
}

// leaves is whether a slot leaves the relay: one gone, or a copy to unname until settle
// unnames it, also when the last index already left its bodies out, as when another slot
// names them. A slot that names nothing there (see onRelay) takes nothing off it.
func (r *boxRound) leaves() bool {
	for key, w := range r.want {
		if slot := r.rec.Slots[key]; onRelay(slot) && (w == wantGone || w == wantUnnamed) {
			return true
		}
	}
	return false
}

// mailboxRound does what the mailbox should do now, if anything, and reports whether it
// built or asked the relay anything.
func (d *daemon) mailboxRound() bool {
	p, box := d.pilot, d.pilot.box
	now, boot := p.now().Round(0), p.wake.bootNow()
	r := d.mailboxPlan(now, boot)
	if r == nil {
		return false
	}
	defer r.finish()
	// A revocation's first try, and a slot leaving the relay (see leaves), wait on no build:
	// the builds go next round. While the ledger rebuilds no index goes, so its slots wait
	// for the rebuild instead.
	if slices.ContainsFunc(r.targets, func(t *boxTarget) bool { return box.waits[t.key].kind != t.man.Kind }) || !r.rebuilding && r.leaves() {
		r.jobs, r.deferred = nil, true
	}
	live, stop := context.WithCancel(context.Background())
	defer stop()
	go func() {
		select {
		case <-d.stopping():
			stop()
		case <-live.Done():
		}
	}()
	r.buildAll(live)
	if live.Err() != nil {
		r.undone = true
		return true
	}
	r.fit()
	r.writeAhead()
	defer r.unwrite()
	conn := p.connectorID()
	// Until the index answers, no starter's name is reserved, and one reserved since the
	// plan read the ledger is named (see reserveStarter).
	box.naming.Lock()
	named := sync.OnceFunc(box.naming.Unlock)
	defer named()
	r.reserved()
	names := r.names()
	// Builds that came out as the relay holds them, with nothing to send or take off it,
	// leave the index to the backstop: a page that posts without changing what anyone's
	// copy holds would otherwise bring one every round.
	var missing []string
	// While a rate limit pauses copies, only a revocation brings one. While the ledger
	// rebuilds none goes, and each body the rebuild doesn't know the relay holds goes up.
	if rb := r.rec.Rebuilding; r.rebuilding {
		for _, slot := range r.rec.Slots {
			for _, h := range slot.Bodies {
				if c, ok := r.rec.Bodies[h]; ok && !rb.Bodies[c.Name] {
					missing = append(missing, push.BoxBody+"/"+c.Name)
				}
			}
		}
	} else if slices.ContainsFunc(r.targets, r.goes) || !r.paused && (!slices.Equal(names, box.indexed) || box.last == 0 || boot-box.last >= mailboxBackstop) {
		// One the cap stops fails as the relay's own failure does: the round is undone, and
		// its jobs go again with the next.
		index := func() ([]string, error) {
			if r.capped() {
				return nil, errRoundCap
			}
			if r.rec.Rebuilding != nil {
				// The relay deletes each body the index leaves out, and no answer may come back to
				// end the rebuild, so the rebuild forgets them first: a copy landing after sends
				// them again.
				kept := set(names)
				if err := box.ledger.Edit(func(f *mailbox.Record) {
					if rb := f.Rebuilding; rb != nil {
						maps.DeleteFunc(rb.Bodies, func(name string, _ bool) bool { return !kept[push.BoxBody+"/"+name] })
					}
				}); err != nil {
					log.Printf("Pilot Light: saving the mailbox's ledger: %v", err)
				}
			}
			return p.relay.Index(live, r.proof, conn, names, box.nextSeq(0, now))
		}
		var err error
		missing, err = index()
		if relayCode(err) == push.CodeStale {
			// Superseded, as a manifest refused stale is (see send): the relay applied an index
			// with a seq never noted, so this one goes again ahead of it.
			log.Printf("Pilot Light: the mailbox applied a later index than the connector noted: %v", err)
			r.jump()
			missing, err = index()
		}
		if relayCode(err) == push.CodeStale {
			r.undone = true // the next round's goes a day further ahead
		} else if err != nil {
			r.failed("sending the mailbox's index", err)
			if !rateLimited(err) {
				return true
			}
		}
		if err != nil {
			// A revocation or an empty starter needs no index first: it names no body, and the
			// next index names its slot. Copies and starters go after one.
			r.targets = slices.DeleteFunc(r.targets, func(t *boxTarget) bool { return !t.revocation() && !t.placeholder() })
		} else {
			box.last, box.indexed, r.found = boot, names, set(names)
			for _, name := range missing {
				delete(r.found, name)
			}
			if rb := r.rec.Rebuilding; rb != nil {
				// The index dropped the copies and starters not landed since the ledger started
				// over (see named): they go the next round, which finds them missing. They
				// weren't built for, as a held one isn't (see hold), so they cost no pace.
				r.cleared = true
				r.targets = slices.DeleteFunc(r.targets, func(t *boxTarget) bool {
					if t.revocation() || rb.Slots[t.key] {
						return false
					}
					if t.job != nil {
						t.job.to = slices.DeleteFunc(t.job.to, func(key string) bool { return key == t.key })
					}
					return true
				})
			}
		}
	}
	if box.last == 0 || !slices.Equal(names, box.indexed) {
		// No index the relay answered since the start leaves them out yet, so the relay may
		// still hold what they name: they leave the ledger once one does (the redesign doc's
		// rebuild residual). An index the relay refused changes nothing it holds, so this
		// rules a round whose index was refused too.
		r.unindexed = true
	}
	named()
	lost := r.lost(set(missing))
	r.send(live, conn, set(missing), lost)
	r.settle(lost)
	// Its own time, so a round cut off still wakes the phones whose copies landed.
	waking, done := context.WithTimeout(live, wakeTimeout)
	defer done()
	r.wake(waking, conn)
	return true
}

// mailboxPlan is the round due at now, boot on the boot clock, or nil while none is: the
// relay holds this computer back, there's no purchase or config yet, or nothing is to be
// done (see due). A rate limit's pause plans a round with no jobs, and the pause a
// revocation's own 429 brought one with no revocations or empty starters either, which
// the relay would turn back past the room it keeps for them: owed wakes, on a pool of
// their own, still go.
func (d *daemon) mailboxPlan(now time.Time, boot time.Duration) *boxRound {
	p, box := d.pilot, d.pilot.box
	proof, refused := p.current()
	relayNow := p.relayTime(now)
	box.mu.Lock()
	paceAt := paceOf(box.nowLocked(relayNow))
	held, paused, kept, gen := box.holdsLocked(relayNow, proof), box.copyOnly, box.copyOnly && box.revoked, box.gen
	calls, called := box.calls, maps.Clone(box.called) // before the plan reads the registry (see noteCall)
	if box.began.IsZero() || box.began.After(now) {
		box.began = now // or the clock ran ahead at it
	}
	began := box.began
	box.mu.Unlock()
	d.mu.Lock()
	cfg, loaded, owner := d.cfg, d.loaded, d.oneOwnerLocked()
	d.mu.Unlock()
	if held && !paused || refused || proof == "" || !loaded {
		return nil
	}
	r := &boxRound{d: d, cfg: cfg, owner: owner, now: now, relayNow: relayNow, paceAt: paceAt, began: began, boot: boot, gen: gen, calls: calls, called: called, turn: box.take(), proof: proof, rec: box.ledger.Read(), settles: true, sources: map[string]bodySource{}, jobs: map[string][]*job{},
		want: map[string]string{}, held: map[string]bool{}, fresh: map[string]*mailbox.Recipient{}, tooLarge: box.tooLargeApps(), outcome: map[string]int{}}
	r.plan()
	if rb := r.rec.Rebuilding; rb != nil {
		// A day from the first round, or from now if the clock ran ahead at it.
		if rb.Until.IsZero() || rb.Until.Sub(now) > 24*time.Hour {
			rb.Until = now.Add(24 * time.Hour)
			if err := box.ledger.Edit(func(f *mailbox.Record) {
				if f.Rebuilding != nil {
					f.Rebuilding.Until = rb.Until
				}
			}); err != nil {
				log.Printf("Pilot Light: saving the mailbox's ledger: %v", err)
			}
		}
		r.rebuilding = now.Before(rb.Until) && slices.ContainsFunc(slices.AppendSeq(slices.Clone(r.wanted), maps.Keys(r.held)), func(key string) bool { return !rb.Slots[key] })
	}
	if r.paused = held; held {
		r.jobs = nil // a rate limit holds back only copies and starters (see failed)
		if kept {
			r.targets = nil // the plan's revocations and empty starters, which the relay would turn back as it did one (see send)
		}
	}
	// A revocation's wait ends with what it owed, so the slot's next one is a first try.
	maps.DeleteFunc(box.waits, func(key string, w wait) bool {
		return strings.HasPrefix(key, push.BoxManifest+"/") && r.owes(key) != w.kind
	})
	if !r.due() {
		return nil
	}
	return r
}

// plan works out what the relay should hold now: what each slot wants (see desire), the
// revocations to send for it, and the jobs that may build.
func (r *boxRound) plan() {
	d := r.d
	// The last round's flags, but an app that keeps no copies now, or is gone, isn't left
	// out for its size.
	maps.DeleteFunc(r.tooLarge, func(slug string, _ bool) bool {
		app, ok := r.cfg.Find(slug)
		return !ok || app.KeepWarm == keepWarmOff
	})
	nodes := map[string]*appNode{}
	r.hosts = map[string]string{}
	for _, n := range d.snapshot() {
		nodes[n.App().Slug], r.hosts[n.App().Slug] = n, n.DNSName()
	}
	reaches := d.reachesApp(r.cfg)
	r.live, r.onDevice = map[string]keyed{}, map[string]bool{} // by slot: one phone reached as two tailnet devices has one
	for _, reg := range sealable(d.pilot.reg.All()) {
		if _, ok := r.live[slotKey(reg)]; !ok && reaches(reg.Registration) {
			r.live[slotKey(reg)] = reg
			r.onDevice[reg.App+" "+reg.Device+" "+reg.Host] = true
		}
	}
	keys := slices.Collect(maps.Keys(r.live))
	for key := range r.rec.Slots {
		if _, ok := r.live[key]; !ok && strings.HasPrefix(key, push.BoxManifest+"/") {
			keys = append(keys, key)
		}
	}
	slices.Sort(keys)
	people := map[string]map[string][]keyed{} // by app, then person
	var kept []string
	for _, key := range keys {
		slot, had := r.rec.Slots[key]
		if reg, isLive := r.live[key]; isLive {
			if to := recipient(reg.Registration); !reflect.DeepEqual(slot.For, to) {
				slot.For = to
				if had {
					r.rec.Slots[key], r.fresh[key] = slot, to
				}
			}
			// A slot's host is the name its phone registered through, which its key is for:
			// it never moves, so all its manifests go where the phone takes them.
			slot.App, slot.Host = reg.App, reg.Host
			if !had && r.rec.Rebuilding != nil {
				// A ledger that started over doesn't know the slot, but the phone may hold a copy
				// from before: its recipient is kept from the registration, as an unnamed slot's
				// is, and saved before anything goes, so a revocation is still sealed for it once
				// the registration goes.
				slot.Sent, slot.Turn = r.now, r.turn
				r.rec.Slots[key] = slot
				kept = append(kept, key)
			}
		}
		w, person := r.wantOf(key, slot)
		if r.wants(key, slot, w, person); w != mailbox.KindCopy {
			continue
		}
		if host := r.hosts[slot.App]; host != "" && host != slot.Host {
			continue // its node was renamed since: it holds what it holds, as while its node is down
		}
		if r.held[key] {
			continue
		}
		if people[slot.App] == nil {
			people[slot.App] = map[string][]keyed{}
		}
		people[slot.App][person] = append(people[slot.App][person], r.live[key])
	}
	if len(kept) > 0 {
		if err := d.pilot.box.ledger.Edit(func(f *mailbox.Record) {
			for _, key := range kept {
				if _, ok := f.Slots[key]; !ok {
					f.Slots[key] = r.rec.Slots[key]
				}
			}
		}); err != nil {
			log.Printf("Pilot Light: saving the mailbox's ledger: %v", err)
		}
	}
	for _, slug := range slices.Sorted(maps.Keys(people)) {
		n := nodes[slug]
		if n == nil || r.hosts[slug] == "" {
			continue // its node is down: its slots hold what they hold
		}
		for _, person := range slices.Sorted(maps.Keys(people[slug])) {
			// Built under the snapshot's name, the one its slots were matched to above.
			r.consider(&job{n: n, host: r.hosts[slug], key: slug + " " + person, userID: person, as: person, regs: people[slug][person]})
		}
	}
	r.planStarters(nodes)
}

// wantOf is desire's answer for the slot, but for a guest's phone whose device the tailnet
// hasn't vouched for as the app's guest since this start (see doubtedGuest): its slot takes
// no copy and isn't dropped (see held), as it may hold a removal from before a restore
// that landed with its answer lost or before the ledger started over. A revocation still
// goes, and a removal it holds stays over the off a guest invited again would take. One
// the app node's map found absent (see sharing.absent) turns off what its slot may hold:
// its device left the tailnet, which a guest sync with no working credential never finds.
func (r *boxRound) wantOf(key string, slot mailbox.Slot) (w, person string) {
	w, person = r.desire(key, slot)
	delete(r.held, key)
	if w == wantHeld {
		r.held[key], w = true, ""
	}
	if person == "" && r.held[key] || !r.doubtedGuest(key, slot) {
		return w, person
	}
	switch w {
	case mailbox.KindOff:
		if slot.Kind == mailbox.KindRemoved {
			if slot.Sum == "" {
				// The relay may hold an off over the removal: neither goes until the guest is
				// vouched for, removed again, or the slot ages out (the redesign doc's step 4).
				if r.aged(key, slot, person, slot.Sent) {
					return wantGone, person
				}
				r.held[key] = true
				return "", person
			}
			w = mailbox.KindRemoved
		}
	case mailbox.KindCopy, wantUnnamed, "":
		if slot.For != nil && slot.MayHold(r.now) && r.d.sh.absent(slot.App, slot.For.Device) {
			delete(r.held, key)
			return mailbox.KindOff, person
		}
		r.held[key] = true
		if w == wantUnnamed {
			w = "" // a want of its own would leave its slot out of the ledger (see settle)
		}
	}
	return w, person
}

// aged is whether at, when the slot was last sent to or came to owe its revocation, is
// mailbox.RevocationKept ago, past which its phone holds nothing that came by it. For a
// guest's phone in doubt, whose ledger may be restored from before what the phone holds
// came, it counts from the last anything could have reached the phone at the earliest:
// this start while the sharing state holds the guest as person, as after a restore, since
// nothing comes in doubt (see wantOf), and the guest's removal once it doesn't.
func (r *boxRound) aged(key string, slot mailbox.Slot, person string, at time.Time) bool {
	if slot.For != nil && r.doubtedGuest(key, slot) {
		last := r.began
		if person == "" {
			last = r.d.sh.removedAt(slot.For.Device, slot.App)
		}
		if last.After(at) {
			at = last
		}
	}
	return r.now.Sub(at) >= mailbox.RevocationKept
}

// doubtedGuest is whether the slot's phone is a guest's whose device the tailnet hasn't
// vouched for as the app's guest since this start (see sharing.doubted).
func (r *boxRound) doubtedGuest(key string, slot mailbox.Slot) bool {
	if reg, isLive := r.live[key]; isLive {
		return !reg.Owner && r.d.sh.doubted(reg.App, reg.Device)
	}
	return slot.For != nil && !slot.For.Owner && r.d.sh.doubted(slot.App, slot.For.Device)
}

// desire is what the manifest slot at key, as the plan read it, should hold now, and who
// its phone reaches the app as: the redesign doc's rules, the first that applies, from
// what is on disk alone (the sharing state, the config, the registry, the copies store
// and the slot), never from what the slot owed before or what a build found, so a restart
// decides the same, but for an owner's phone kept at its removal until it calls again
// (below). A slot whose phone may hold its person's copy (see
// mailbox.Slot.MayHold) holds off once the app keeps that person none, by Keep Warm or by
// the copies store (see keeps and copies.Store.Lost), live or not: that one rule is rules 5, 7 and
// 8's off. A live slot otherwise takes its person's copy, so a build finds whether the app
// keeps them one, and an off that landed naming that person stays until that copy does.
func (r *boxRound) desire(key string, slot mailbox.Slot) (want, person string) {
	reg, isLive := r.live[key]
	app, published := r.cfg.Find(slot.App)
	person = r.reachesAs(slot, reg, isLive, app, published)
	role := RoleGuest // a phone with no registration reaches the app only as a guest
	if isLive {
		role = roleOf(reg.Registration)
	}
	stranger := isLive && reg.Owner && !r.owner.is(reg.UserID)
	byConfig := !app.keepsCopiesFor(role) || stranger
	landed := slot.Kind == mailbox.KindOff || slot.Revoked // the relay may hold a revocation there
	store := openCopies(r.d.root, r.d.stateDir, slot.App)
	switch {
	case !isLive && slot.For != nil && r.onDevice[slot.App+" "+slot.For.Device+" "+slot.Host]:
		return wantGone, person // its phone took a new key at the same host, and reads only that one's slot
	case person == "" && slot.Kind != mailbox.KindRemoved && r.untaken(slot, published):
		// It ends as a copy no phone keeps that long does.
		if r.aged(key, slot, "", slot.Sent) {
			return wantGone, ""
		}
		return wantHeld, ""
	case person == "" || isLive && reg.Owner && slot.Kind == mailbox.KindRemoved && r.called[key] == 0:
		// An owner's phone reaches the app past its removal only by registering since this
		// start and since the removal's round began (see noteCall): a registration from
		// before may have come back with a push.json a crash didn't save, whatever the
		// clocks say.
		return mailbox.KindRemoved, person
	case slot.As != "" && !sameUser(slot.As, person) || slot.Kind == mailbox.KindRemoved:
		// A removal it reaches the app past (invited again) turns off: the phone may hold
		// anyone's copy, and keeps its access.
		return mailbox.KindOff, person
	case slot.Kind == mailbox.KindOff && slot.Sum != revocation(key, slot.App, slot.Host, mailbox.KindOff, person, nil, slot.For).sum():
		// An off that landed naming someone else, as when the phone moved on before the
		// first move's copy landed. The phone may hold a copy it fetched as that person
		// since, so an off naming this one goes until it lands. An empty Sum, after a write
		// that failed or an off the relay lost, counts as naming someone else.
		return mailbox.KindOff, person
	case landed && (!isLive || byConfig):
		// No copy follows the off it may hold, which stays for its month.
		return mailbox.KindOff, person
	case slot.MayHold(r.now) && (stranger || app.tookCopiesFrom(role) || !r.keeps(person, slot) && !store.Lost(person, slot.Sent)):
		return mailbox.KindOff, person
	case !isLive && r.aged(key, slot, person, slot.Sent):
		return wantGone, person
	case !isLive:
		// A guest's phone with no registration (it left the app or removed it, took a new
		// key across a rename of the app's host, or push.json was lost): its copy's bodies
		// go, but its manifest stays (see named), and the slot keeps its recipient while the
		// phone may keep the copy, so a removal or move later still reaches it. A new key at
		// the same host goes as gone (above).
		return wantUnnamed, person
	case slot.MayHold(r.now) && (byConfig || !r.keeps(person, slot) && !store.Awaits(person)):
		// The Keep Warm setting was lost since theirs went, or the copies folder, which holds
		// one again once they open the app.
		if r.aged(key, slot, person, slot.Sent) {
			return wantGone, person
		}
		return wantHeld, person
	case byConfig:
		return "", person // nothing of the person's to hold, and nothing to take back
	}
	return mailbox.KindCopy, person
}

// untaken is whether nothing on record says the slot's phone, which reaches its app as no
// one, had the app taken away: the app is only missing from the app list, or the guest from
// the guest list, as after a file was lost or an older one put back. An owner's phone has
// a listed app taken away once its registration goes.
func (r *boxRound) untaken(slot mailbox.Slot, published bool) bool {
	switch {
	case slot.For == nil:
		return false // no one to send a removal to (see revoke)
	case r.cfg.unpublished(slot.App, slot.Sent):
		return false
	case slot.For.Owner:
		return !published
	}
	return !r.d.sh.removalOnRecord(slot.For.Device, slot.App)
}

// keeps is whether the app's copies store keeps person a copy at the host the slot's copy
// went under, or at its node's name now: once the node is renamed, a build there keeps a
// copy whose start page may redirect to the new name alone.
func (r *boxRound) keeps(person string, slot mailbox.Slot) bool {
	store, host := openCopies(r.d.root, r.d.stateDir, slot.App), r.hosts[slot.App]
	return store.Keeps(person, slot.Host) || host != "" && host != slot.Host && store.Keeps(person, host)
}

// onRelay is whether the relay may hold something the slot names. A revocation in doubt
// with no Kind, and Unsent bodies, don't count: they wait for the next index, at most
// mailboxBackstop later.
func onRelay(slot mailbox.Slot) bool { return slot.Kind != "" || len(slot.Bodies) > 0 }

// wants has the slot want w, and sends the revocation it owes, if any, for person, whom
// desire found its phone reaches the app as (see revoke).
func (r *boxRound) wants(key string, slot mailbox.Slot, w, person string) {
	r.want[key] = w
	if w == mailbox.KindRemoved || w == mailbox.KindOff {
		r.revoke(key, slot, w, person)
	}
}

// reachesAs is who a manifest slot's phone reaches its app as now, by user ID, or "" for
// no one. A guest's access is what the sharing state says for its device, registered or
// not. An owner's phone reaches it while its registration does: only the guest sync's
// device list says an owner's phone left the tailnet, and it forgets the registration.
func (r *boxRound) reachesAs(slot mailbox.Slot, reg keyed, isLive bool, app App, published bool) string {
	switch {
	case !published:
	case isLive:
		return r.d.personOf(reg.Registration)
	case slot.For != nil && !slot.For.Owner && app.Shareable:
		if g := r.d.sh.guestFor(slot.For.Device, app.Slug); g != nil {
			return g.UserID()
		}
	}
	return ""
}

// planStarters has each starter slot keep its open invite's starter, built as the person
// invited, over its own or an empty one. One whose invite closed or went to someone else,
// or that was built under a name the node no longer has, holds its name (see holdName),
// so its new build goes only over the empty starter that took its place.
func (r *boxRound) planStarters(nodes map[string]*appNode) {
	d := r.d
	keeps := func(slug string) bool {
		app, ok := r.cfg.Find(slug)
		return ok && app.Shareable && app.KeepWarm != keepWarmOff
	}
	// An app only missing from the app list took nothing back, so its starters stay as they
	// are.
	stays := func(inv Invite) bool {
		app, _ := r.cfg.Find(inv.App)
		return !app.tookCopiesFrom(RoleOwner) && !r.cfg.unpublished(inv.App, inv.Created)
	}
	d.sh.mu.Lock()
	all, keyed := slices.Clone(d.sh.st.Invites), maps.Clone(d.sh.keyed)
	d.sh.mu.Unlock()
	var invites []Invite
	for _, inv := range all {
		if inv.Signed && inv.openAt(r.now) && keyed[inv.ID] {
			invites = append(invites, inv)
		}
	}
	held := map[string]bool{}
	for _, key := range slices.Sorted(maps.Keys(r.rec.Slots)) { // by name: send keeps the empty starters' order
		slot := r.rec.Slots[key]
		if !strings.HasPrefix(key, push.BoxStarter+"/") {
			continue
		}
		if (r.hosts[slot.App] == "" || r.hosts[slot.App] == slot.Host) && slices.ContainsFunc(invites, func(inv Invite) bool {
			return inv.App == slot.App && stays(inv) && starterKey(inv, slot.Host) == key && (slot.As == "" || Guest{Person: inv.Person}.UserID() == slot.As)
		}) {
			continue
		}
		held[key] = true
		r.holdName(key, slot, all)
	}
	for _, inv := range invites {
		// Under the snapshot's name, as the slots above were matched: one with a name has
		// its node in nodes.
		n, host := nodes[inv.App], r.hosts[inv.App]
		// A starter is built after the owner's copy, as the computer's one owner.
		if !keeps(inv.App) || host == "" || !r.owner.is(n.ownerLogin()) {
			continue
		}
		// Only at the name its link carries, the one a phone opens it at: after a rename,
		// one built here would ride the guest lane and hold a name no one reads.
		if inv.Host != "" && inv.Host != host {
			continue
		}
		if key := starterKey(inv, host); key != "" && !held[key] {
			r.consider(&job{n: n, host: host, key: key, userID: starterMember(inv.ID), as: Guest{Person: inv.Person}.UserID(), inv: &inv})
		}
	}
}

// holdName has a starter slot no starter should go to keep its name until its Hold, as
// an empty starter for its invite in place of whatever it held, so no one else can write
// a starter there while a link may still lead a phone to it. A slot whose invite isn't
// recorded yet, as while it's made (see reserveStarter), stays as it is. One past its Hold,
// in the relay's time (see starterHold), is dropped.
func (r *boxRound) holdName(key string, slot mailbox.Slot, invites []Invite) {
	box := r.d.pilot.box
	if !r.d.pilot.relayTime(r.now).Before(slot.Hold) {
		r.want[key] = wantGone
		return
	}
	i := slices.IndexFunc(invites, func(inv Invite) bool { return starterKey(inv, slot.Host) == key })
	signer, err := r.d.pilot.signer()
	if i < 0 || err != nil {
		return
	}
	t := emptyStarter(key, slot.App, slot.Host, invites[i], slot.Hold, signer)
	// It goes as a revocation does, so what the slot held leaves the relay at once, but for
	// its own wait after a failure (see send): whatever the starter's job waits for holds it
	// no more.
	if slot.Sum != t.sum() && !box.waiting(key, mailbox.KindStarter, slot.App, r.boot) {
		r.targets = append(r.targets, t)
	}
}

// consider has the job build this round if it has a reason to and isn't waiting out a
// failure: its last try didn't finish, or one of its slots that may take a copy now (see
// mayCopy) holds no confirmed copy as its person, or wasn't built for since the app was
// written to or the mailbox poked, or keeps a path its person's copy lost (see
// removalDue), or its person's copy waits on a build to end it once the app refused
// their start page for the grace, whoever's build found it (see copies.Store.RefusalDue,
// the redesign doc's rule 8). A slot the pace held back keeps its reason for when it may. A
// copy 12 hours old goes again too, but brings no round of its own: the backstop's comes
// within 6 hours.
func (r *boxRound) consider(j *job) {
	box := r.d.pilot.box
	app := j.n.App().Slug
	if w := box.waits[j.key]; (!w.lasting || w.cut) && !r.tooLarge[app] {
		r.wanted = append(r.wanted, j.slots()...) // what the relay won't take holds no index off
	}
	// A spent day's copies and starters wait for the relay's next, with no build each pace,
	// but for a person a slot's phone may hold the copy of: built at the pace all the same,
	// to find an off, which goes on the room kept for revocations.
	j.spent = box.copies(r.relayNow, r.proof) == copiesWaiting
	if box.waiting(j.key, "", app, r.boot) || j.spent && (j.inv != nil || !slices.ContainsFunc(j.slots(), func(key string) bool {
		return r.rec.Slots[key].MayHold(r.now)
	})) {
		return
	}
	_, reason := box.waits[j.key]
	box.mu.Lock()
	since := max(box.wrote[app].gen, box.poked)
	box.mu.Unlock()
	var saved *copies.Manifest
	if j.inv == nil {
		saved = j.n.copies.Saved(j.userID)
		reason = reason || j.n.copies.RefusalDue(j.userID)
	}
	for _, key := range j.slots() {
		if !box.mayCopy(j.paced(key), app, r.relayNow, r.boot) {
			continue
		}
		j.to = append(j.to, key)
		slot, built := r.rec.Slots[key], box.built[key]
		if len(j.to) == 1 || built.at < j.built {
			j.built = built.at
		}
		if removalDue(slot, saved) {
			j.due = append(j.due, key)
		}
		reason = reason || since > built.gen || slot.Kind != j.kind() || slot.As != j.as || slot.Sum == "" || len(j.due) > 0
		j.refresh = j.refresh || r.now.Sub(slot.Sent) >= mailboxRefresh
	}
	if len(j.to) > 0 && (reason || j.refresh) {
		j.refresh = !reason
		r.jobs[app] = append(r.jobs[app], j)
	}
}

// revoke has the slot hold the revocation of kind, an off naming person: sent unless the
// relay holds it, and dropped mailbox.RevocationKept after the slot came to owe it, landed
// or not, since the phone keeps no copy that long once it lost access. A slot whose
// recipient isn't known is dropped: there's nothing to seal for. An off that landed goes
// again once a move changes its person, since its sum covers whom it names.
func (r *boxRound) revoke(key string, slot mailbox.Slot, kind, person string) {
	var pushKey []byte
	var err error
	if slot.For != nil {
		pushKey, err = push.ParseKey(slot.For.Key)
	}
	if slot.For == nil || err != nil {
		r.want[key] = wantGone
		return
	}
	t := revocation(key, slot.App, slot.Host, kind, person, pushKey, slot.For)
	switch {
	case !slot.Owed.IsZero() && r.aged(key, slot, person, slot.Owed):
		r.want[key] = wantGone
	case slot.Kind == kind && slot.Sum == t.sum():
	case !r.d.pilot.box.waiting(key, kind, slot.App, r.boot):
		r.targets = append(r.targets, t)
	}
}

// due is whether the round has anything to do: a revocation to send, a slot leaving the
// relay (the redesign doc's step 9: "a slot should go", see leaves), a recipient to save, a
// job to build, names to take off the relay, a wake owed that the hour allows, or the
// backstop. Slots leaving, names and the backstop, which need an index, wait out a rate
// limit's pause. After a round that left something undone, only a poke or a revocation
// that round didn't hold brings one before mailboxRetry, however the revocation came to be
// owed: one it held and failed waits, so a relay that's down sees a round every
// mailboxRetry. The plan's revocations are its targets', which are what the round sends:
// revoke leaves out one the slot holds already and one waiting out its own failure (see
// waiting), mailboxPlan every one while a revocation's own 429 holds them, and no later
// step of the round drops one.
func (r *boxRound) due() bool {
	box := r.d.pilot.box
	box.mu.Lock()
	defer box.mu.Unlock()
	owed := slices.ContainsFunc(slices.Collect(maps.Values(r.rec.Slots)), func(slot mailbox.Slot) bool {
		return slot.Wake != nil && r.asked(box.asked[slot.Wake.To.ID()]) < 2
	})
	jobs := slices.ContainsFunc(slices.Concat(slices.Collect(maps.Values(r.jobs))...), func(j *job) bool { return !j.refresh })
	indexed := !r.leaves() && slices.Equal(r.names(), box.indexed) && box.last != 0 && r.boot-box.last < mailboxBackstop
	if len(r.targets) == 0 && len(r.fresh) == 0 && !jobs && !owed && (r.paused || r.rebuilding || indexed) {
		return false
	}
	return box.undone.at == 0 || r.boot-box.undone.at >= mailboxRetry || box.poked > box.undone.gen ||
		slices.ContainsFunc(r.targets, func(t *boxTarget) bool { return t.revocation() && box.owing[t.key] != t.sum() })
}

// stamp is the round's, for what it notes.
func (r *boxRound) stamp() stamp { return stamp{r.boot, r.gen} }

// asked is how many of the wakes asked at, on the boot clock, are within the hour.
func (r *boxRound) asked(at []time.Duration) int {
	return len(slices.DeleteFunc(slices.Clone(at), func(t time.Duration) bool { return r.boot-t >= time.Hour }))
}

// finish notes what the round leaves for the next: each job's outcome, and whether it
// left something undone, with the revocations it held. A job tried is stamped, a
// nanosecond apart in the order tried, so one slow to build sinks behind the rest. One
// that didn't finish goes again after its wait (see consider). One that ended counts
// against its devices' pace even if it sent nothing, so writes that change nothing, or
// end a wait for a person with no copy, don't bring a build every round, while the
// device keeps its early copy for the next edit.
func (r *boxRound) finish() {
	box := r.d.pilot.box
	for _, jobs := range r.jobs {
		for i, j := range jobs {
			if !j.tried {
				continue
			}
			o, ended := r.outcome[j.key]
			for _, key := range j.to {
				if !j.spent { // a spent day's copy didn't go (see consider)
					box.built[key] = stamp{r.boot + time.Duration(i), r.gen}
				}
				// One that sent nothing leaves a copy this round sent (stamped as it landed, so
				// not before the round) as it is. A hold the build went past marks no copy early
				// (see hold), so its build counts like any.
				paced := j.paced(key)
				last := box.paced[paced]
				if (ended && o <= jobLasting || j.spent && !ended) && last.copied < r.boot {
					next := pace{at: r.boot, gen: r.gen, copied: last.copied, tried: last.tried}
					if j.spent && !ended {
						// A spent day's build waits out a pace by the relay's clock (see mayCopy), so
						// a write doesn't bring the next within it, and its pace ends by the relay's
						// day's end, so the next day's first copy doesn't wait for it.
						relayNow := r.d.pilot.relayTime(r.now)
						next.until = relayNow.Add(mailboxPace)
						if end := dayEnd(relayNow); end.Before(next.until) {
							next.until = end
						}
					}
					box.paced[paced] = next
				}
			}
		}
	}
	for key, o := range r.outcome {
		switch o {
		case jobDone:
			delete(box.waits, key)
		case jobCut:
			box.waits[key] = wait{stamp: r.stamp(), wait: mailboxRetry, lasting: true, cut: true}
		case jobFailed: // twice as long at each failure in a row
			prev := box.waits[key]
			if prev.lasting || prev.kind != "" {
				prev.wait = 0 // a wait for the app to change, a cut, or an empty starter's is no failure of the job's
			}
			box.waits[key] = wait{stamp: r.stamp(), wait: min(max(2*prev.wait, mailboxRetry), mailboxRetryMax)}
		case jobLasting:
			box.waits[key] = wait{stamp: r.stamp(), wait: mailboxRefresh, lasting: true}
		}
	}
	if r.undone {
		box.undone, box.owing = r.stamp(), map[string]string{}
		for _, t := range r.targets {
			if t.revocation() {
				box.owing[t.key] = t.sum()
			}
		}
	}
	box.mu.Lock()
	box.tooLarge = r.tooLarge
	box.mu.Unlock()
}

// fare notes how a job fared, keeping the highest outcome.
func (r *boxRound) fare(j *job, o int) {
	if j != nil && o >= r.outcome[j.key] {
		r.outcome[j.key] = o
	}
}

// job is one build a round may make: a person's copy of an app, for their devices, or an
// open invite's starter. One the round didn't get to has neither man nor err.
type job struct {
	n      *appNode
	host   string
	key    string        // in mailboxState.waits
	built  time.Duration // the longest ago one of the slots it builds for was last built for
	userID string        // the person, or the invite's pseudo-person
	as     string        // who it's built as, by user ID: the person, or the person invited
	regs   []keyed
	inv    *Invite
	// refresh is a job whose only reason is a copy 12 hours old.
	refresh bool
	to      []string // the slots that may take a copy now
	due     []string // of those, the ones removalDue holds for
	man     *copies.Manifest
	owner   *copies.Manifest // a starter's: the owner's copy, which it holds only what matches of
	err     error
	tried   bool
	spent   bool // built on a spent day only to find an off (see consider)
}

func (j *job) kind() string {
	if j.inv != nil {
		return mailbox.KindStarter
	}
	return mailbox.KindCopy
}

func (j *job) slots() []string {
	if j.inv != nil {
		return []string{j.key}
	}
	var out []string
	for _, reg := range j.regs {
		out = append(out, slotKey(reg))
	}
	return out
}

// paced is the slot's key in mailboxState.paced: its device's, by app, or the starter's.
func (j *job) paced(key string) string {
	if j.inv != nil {
		return key
	}
	return j.n.App().Slug + " " + j.reg(key).Device
}

func (j *job) reg(key string) keyed {
	for _, reg := range j.regs {
		if slotKey(reg) == key {
			return reg
		}
	}
	return keyed{}
}

// buildAll builds the jobs. Each app builds on its own. Within an app, the jobs built
// longest ago go first, each build waits buildWait at most, an app that answers a build
// nothing builds no more, and building stops at planTimeout. A job that leaves out goes
// first next round, so a hung app holds back neither the others nor, for long, their
// uploads.
func (r *boxRound) buildAll(round context.Context) {
	building, stop := context.WithTimeout(round, planTimeout)
	defer stop()
	var wg sync.WaitGroup
	for _, jobs := range r.jobs {
		slices.SortStableFunc(jobs, func(x, y *job) int { return cmp.Compare(x.built, y.built) })
		wg.Go(func() {
			var owned *copies.Manifest // the owner's copy this round, which starters match against
			for _, j := range jobs {
				if building.Err() != nil {
					return
				}
				j.owner = owned
				r.build(building, j)
				j.tried = building.Err() == nil
				switch {
				case j.inv != nil && j.owner != nil:
					owned = j.owner
				case j.inv == nil && j.regs[0].Owner && j.man != nil:
					owned = j.man
				}
				if j.tried && (errors.Is(j.err, copies.ErrNoAnswer) || errors.Is(j.err, context.DeadlineExceeded)) {
					return
				}
			}
		})
	}
	wg.Wait()
	for _, app := range slices.Sorted(maps.Keys(r.jobs)) {
		r.decide(app, r.jobs[app])
	}
}

// decide turns an app's builds into what goes. A person the app has no copy for, or
// refuses their start page, gets the off record on each device that had a copy, as a
// direct copy's 404 wipes it, and a starter it refuses empties (see holdName): each
// waits until the app changes. A build that failed fails its job, and one the round
// didn't get to leaves the round undone. An app past maxBoxApp is left out, and so is a
// copy or starter whose manifest passes maxManifest, which copies.Store never builds:
// each waits until the app changes.
func (r *boxRound) decide(app string, jobs []*job) {
	// A person their own build found no copy for waits for the app to change. The builds
	// may have changed what the copies store keeps, so each slot of the app the plan left
	// taking a copy or unnamed, live or not, wants again what it says (see desire), unless
	// its person's copy was built. The others owe a revocation already, or their phones
	// hold none of their person's copy, so all of one person's phones get off together.
	built := map[string]bool{}
	for _, j := range jobs {
		switch {
		case j.inv != nil:
		case j.man != nil:
			built[j.userID] = true
		case errors.Is(j.err, copies.ErrNoCopy):
			r.fare(j, jobLasting)
		}
	}
	for _, key := range slices.Sorted(maps.Keys(r.want)) {
		if slot, ok := r.rec.Slots[key]; ok && slot.App == app && (r.want[key] == mailbox.KindCopy || r.want[key] == wantUnnamed || r.held[key]) {
			if w, person := r.wantOf(key, slot); w != r.want[key] && (!built[person] || r.held[key]) {
				r.wants(key, slot, w, person)
			}
		}
	}
	var objs []*boxTarget
	for _, j := range jobs {
		switch {
		case !j.tried:
			r.undone = true
		case j.man == nil && !errors.Is(j.err, copies.ErrNoCopy):
			r.fare(j, jobFailed)
			// A removal doesn't wait for the app: the slots it's due at take the copy as last
			// built, whose bodies the store keeps while it names them.
			saved := j.n.copies.Saved(j.userID)
			if !j.spent && saved != nil && copies.LandsInCopy(saved.Entries, j.host) && errors.Is(j.err, copies.ErrUnavailable) {
				objs = append(objs, r.copyTargets(app, j, saved, j.due)...)
			}
		case j.inv != nil && r.rec.Slots[j.key].As != "" && j.n.copies.Lost(j.n.ownerLogin(), r.rec.Slots[j.key].Sent):
			// The copies folder was lost since the starter went, which stays until the owner
			// opens the app.
			r.fare(j, jobLasting)
		case j.inv != nil:
			if t := r.starter(j); t != nil {
				objs = append(objs, t)
			} else {
				r.holdName(j.key, r.rec.Slots[j.key], []Invite{*j.inv})
				r.fare(j, jobLasting)
			}
		case j.man == nil: // no copy, above
		case j.spent: // its copy waits for the relay's next day, and so does its wait
		default:
			objs = append(objs, r.copyTargets(app, j, j.man, j.to)...)
		}
	}
	objs = slices.DeleteFunc(objs, func(t *boxTarget) bool {
		if data, err := push.Marshal(t.man); err == nil && len(data) <= maxManifest {
			return false
		}
		log.Printf("Pilot Light: a %s of %s is left out of the mailbox, since its manifest passes the relay's cap", t.man.Kind, app)
		r.fare(t.job, jobLasting)
		return true
	})
	if len(objs) == 0 {
		return
	}
	if r.bodiesSize(app, objs) > maxBoxApp {
		r.leaveOut(app, objs)
		return
	}
	r.tooLarge[app] = false
	r.targets = append(r.targets, objs...)
}

// leaveOut keeps an app's slots as they are, in place of these copies and starters the
// mailbox can't hold, and status says so.
func (r *boxRound) leaveOut(app string, objs []*boxTarget) {
	r.tooLarge[app] = true
	for _, t := range objs {
		r.fare(t.job, jobLasting)
	}
}

// bodiesSize is the bytes of the distinct bodies the app's targets name, and its other
// slots.
func (r *boxRound) bodiesSize(app string, targets []*boxTarget) int64 {
	sizes := map[string]int64{}
	for _, t := range targets {
		for _, e := range t.man.Entries {
			sizes[e.Body] = e.Size
		}
	}
	for key, slot := range r.rec.Slots {
		if slot.App == app && !slices.ContainsFunc(targets, func(t *boxTarget) bool { return t.key == key }) {
			for _, h := range slot.Bodies {
				sizes[h] = r.rec.Bodies[h].Size
			}
		}
	}
	var size int64
	for _, s := range sizes {
		size += s
	}
	return size
}

// fit leaves out, while the round's names would pass maxBoxObjects, the app whose copies
// and starters name the most the relay doesn't hold yet. Revocations and empty starters
// stay, and so does what the relay holds, which is within it. A revocation to a slot the
// index doesn't name is a name too, which the copies give way to.
func (r *boxRound) fit() {
	held := map[string]bool{} // the bodies the index names already, as names() keeps them
	for key, slot := range r.rec.Slots {
		if r.named(key) && r.want[key] != wantUnnamed {
			for _, h := range slot.Bodies {
				if _, ok := r.rec.Bodies[h]; ok {
					held[h] = true
				}
			}
		}
	}
	for {
		more := map[string]int{}
		total := len(r.names())
		counted := map[string]bool{} // the new bodies, which the index names once each
		for _, t := range r.targets {
			lane := t.revocation() || t.placeholder()
			if !r.named(t.key) {
				total++
				if !lane {
					more[t.app]++
				}
			}
			if lane {
				continue
			}
			for _, h := range t.bodies() {
				if !held[h] && !counted[h] {
					counted[h] = true
					more[t.app]++
					total++
				}
			}
		}
		if total <= maxBoxObjects || len(more) == 0 {
			return
		}
		app := slices.MaxFunc(slices.Sorted(maps.Keys(more)), func(x, y string) int { return more[x] - more[y] })
		var objs []*boxTarget
		r.targets = slices.DeleteFunc(r.targets, func(t *boxTarget) bool {
			if t.app == app && !t.revocation() && !t.placeholder() {
				objs = append(objs, t)
				return true
			}
			return false
		})
		r.leaveOut(app, objs)
	}
}

// writeAhead records, before any PUT, what the changed copies and starters about to go
// will have the relay hold: their recipients, kinds and persons, their bodies' names and
// keys, and their seqs, with each slot's sum cleared until its PUT is confirmed. A slot's
// bodies are then exactly those a manifest the relay may hold names and this copy's: the
// bodies an unsent copy left there that this one doesn't name go, and the index that
// follows deletes them. The ledger takes it only once it's saved: if it can't be, none of
// them goes. An empty starter names nothing new, so it isn't written ahead: the slot
// keeps whose content it may hold until it lands.
func (r *boxRound) writeAhead() {
	var ahead []*boxTarget
	for _, t := range r.targets {
		if !t.revocation() {
			t.changed = r.rec.Slots[t.key].Sum != t.sum()
			if t.changed && !t.placeholder() {
				ahead = append(ahead, t)
			}
		}
	}
	if len(ahead) == 0 {
		return
	}
	box := r.d.pilot.box
	err := box.ledger.Commit(func(f *mailbox.Record) {
		for _, t := range ahead {
			slot := f.Slots[t.key]
			kept := slot.RecipientOnly()
			slot.App, slot.Host, slot.Kind, slot.As, slot.Sum = t.app, t.man.Host, t.man.Kind, t.as, ""
			// Another record now: the next revocation draws a seq of its own.
			slot.RevSeq, slot.RevSum = 0, ""
			slot.Paths = slices.Compact(slices.Sorted(slices.Values(append(slices.Clone(slot.Paths), t.paths()...)))) // the relay may hold either copy
			slot.For, slot.Hold = t.to, t.expires
			if slot.Sent.IsZero() || kept {
				slot.Sent = r.now // so a slot never confirmed still ages out (see plan)
			}
			// A slot with no turn, as a starter's reserved name has, ranks from its first copy
			// written ahead. A turn it has stays, so a copy held back keeps its place.
			slot.Turn = cmp.Or(slot.Turn, r.turn)
			slot.Seq = box.nextSeq(slot.Seq, r.now)
			t.seq, t.added, t.unsent = slot.Seq, nil, nil
			slot.Bodies = slices.DeleteFunc(slices.Clone(slot.Bodies), func(h string) bool {
				if !slices.Contains(slot.Unsent, h) {
					return false
				}
				if slices.Contains(t.bodies(), h) {
					t.unsent = append(t.unsent, h)
					return false
				}
				return true
			})
			slot.Unsent = nil
			for _, h := range t.bodies() {
				f.Bodies[h] = r.rec.Bodies[h]
				if !slices.Contains(slot.Bodies, h) {
					slot.Bodies, t.added = append(slot.Bodies, h), append(t.added, h)
				}
			}
			f.Slots[t.key] = slot
		}
		forgetUnnamed(f)
	})
	if err != nil {
		log.Printf("Pilot Light: the mailbox's ledger can't be saved, so no changed copy goes: %v", err)
		r.targets = slices.DeleteFunc(r.targets, func(t *boxTarget) bool { return t.changed && !t.placeholder() })
		for _, t := range ahead {
			r.fare(t.job, jobFailed)
		}
		return
	}
	r.ahead = ahead
	bodies := r.rec.Bodies // the build's new names, for the copies left out
	r.rec = box.ledger.Read()
	maps.Copy(bodies, r.rec.Bodies)
	r.rec.Bodies = bodies
}

// unwrite takes the bodies written ahead for a copy or starter whose PUT never went, or
// that the relay answered it wrote nothing for (see push.Error.WroteNothing), back off its
// slot, since no manifest the relay may hold names them, but for those the relay took or
// this round's answered index found it holding, which its next try then needn't send again:
// they stay as the slot's Unsent until the next copy written ahead keeps those it names
// (see writeAhead), or the slot's next record lands, it comes to owe a revocation (see
// settle) or it leaves the ledger. One with no answer may have landed too, but forgetting
// it is safe: the next index deletes it, as no manifest names it. It forgets the bodies no
// slot names then, so an index without them is no change. While the relay doesn't answer,
// or refuses what goes, each round writes ahead anew, so the ledger holds at most one
// round's, but for a manifest in doubt, whose bodies stay until a manifest lands.
func (r *boxRound) unwrite() {
	unsent := slices.DeleteFunc(slices.Clone(r.ahead), func(t *boxTarget) bool { return t.sent || len(t.added)+len(t.unsent) == 0 })
	if len(unsent) == 0 {
		return
	}
	held := func(h string) bool {
		err, tried := r.uploaded[h]
		return tried && err == nil || r.found[push.BoxBody+"/"+r.rec.Bodies[h].Name]
	}
	box := r.d.pilot.box
	var gone map[string]bool
	err := box.ledger.Edit(func(f *mailbox.Record) {
		for _, t := range unsent {
			if slot, ok := f.Slots[t.key]; ok {
				slot.Bodies = slices.DeleteFunc(slot.Bodies, func(h string) bool { return slices.Contains(t.added, h) && !held(h) })
				slot.Unsent = append(slices.DeleteFunc(slices.Clone(t.added), func(h string) bool { return !held(h) }), t.unsent...)
				f.Slots[t.key] = slot
			}
		}
		gone = forgetUnnamed(f)
	})
	if err != nil {
		log.Printf("Pilot Light: saving the mailbox's ledger: %v", err)
	}
	box.mu.Lock()
	box.indexed = slices.DeleteFunc(slices.Clone(box.indexed), func(name string) bool { return gone[name] })
	box.mu.Unlock()
}

func slotKey(reg keyed) string { return push.BoxManifest + "/" + seal.SlotName(reg.key) }

// wakeOf is where to wake the phone, if anywhere: none without a valid grant, which the
// relay would refuse the whole request for.
func wakeOf(to *mailbox.Recipient) *push.Address {
	if to == nil || !to.Wakes || !push.ValidGrant(to.Grant) {
		return nil
	}
	return to.To
}

func recipient(reg push.Registration) *mailbox.Recipient {
	return &mailbox.Recipient{Device: reg.Device, Key: reg.Key, Owner: reg.Owner, To: reg.To, Grant: reg.Grant, Wakes: reg.Wakes}
}

func roleOf(reg push.Registration) Role {
	if reg.Owner {
		return RoleOwner
	}
	return RoleGuest
}

// revocation is a removed or an off for the phone at key. An off's whoami names person, the
// user ID desire found the phone reaches the app as, which a copy's whoami names too (see
// memberCaller). The phone wipes its copy for either kind, ordered by seq alone. desire
// owes an off only to a phone that reaches the app as someone, so every off names a person.
// A removed names no one.
func revocation(key, app, host, kind, person string, pushKey []byte, to *mailbox.Recipient) *boxTarget {
	whoami := json.RawMessage("null")
	if kind == mailbox.KindOff {
		whoami, _ = push.Marshal(struct {
			UserID string `json:"userId"`
		}{person})
	}
	return &boxTarget{key: key, app: app, man: mailbox.Manifest{Version: 1, Kind: kind, Host: host, Whoami: whoami, Entries: []mailbox.Entry{}},
		seal: func(plain []byte) ([]byte, error) { return seal.SealManifest(pushKey, plain) }, to: to}
}

// names is the index: every slot the relay should keep, and every body a manifest it may
// hold there names.
func (r *boxRound) names() []string {
	var names []string
	seen := map[string]bool{}
	keys := slices.AppendSeq(slices.Collect(maps.Keys(r.held)), maps.Keys(r.rec.Slots))
	slices.Sort(keys)
	for _, key := range slices.Compact(keys) {
		if !r.named(key) {
			continue
		}
		names = append(names, key)
		if r.want[key] == wantUnnamed {
			continue // its manifest stays, and its bodies go
		}
		for _, h := range r.rec.Slots[key].Bodies {
			if c, ok := r.rec.Bodies[h]; ok && !seen[h] {
				seen[h] = true
				names = append(names, push.BoxBody+"/"+c.Name)
			}
		}
	}
	return names
}

// reserved adds the starter slots reserved since the round read the ledger, so its index
// names them (see reserveStarter). box.naming is held.
func (r *boxRound) reserved() {
	rec := r.d.pilot.box.ledger.Read()
	for key, slot := range rec.Slots {
		if _, ok := r.rec.Slots[key]; !ok {
			r.rec.Slots[key] = slot
			if rb := r.rec.Rebuilding; rb != nil && rec.Rebuilding != nil {
				rb.Slots[key] = rec.Rebuilding.Slots[key]
			}
		}
	}
}

// named is whether the index lists the slot: it holds something the relay should keep.
// While the ledger rebuilds, a copy or starter is named only once its slot landed
// something since: the relay may hold one from before there, whose bodies the ledger
// doesn't know. A guest in doubt's slot is named, whatever the ledger knows of it: it may
// hold a removal from before a restore. An unnamed slot is named until it's gone, while the
// ledger rebuilds too: only its bodies leave the relay, so whatever its manifest is stays
// there, the copy or a revocation whose answer was lost.
func (r *boxRound) named(key string) bool {
	if r.held[key] {
		return true
	}
	slot, ok := r.rec.Slots[key]
	rb := r.rec.Rebuilding
	// Outside the rebuild, a slot this round owes a revocation is named whatever its Kind:
	// one sent with no answer may have landed, over a copy that went unnamed too.
	w := r.want[key]
	if w == wantUnnamed {
		return ok
	}
	return ok && w != wantGone && (rb == nil && r.owes(key) != "" || slot.Kind != "" &&
		(rb == nil || rb.Slots[key] || slot.Kind == mailbox.KindRemoved || slot.Kind == mailbox.KindOff))
}

// lost is the slots the relay lacks, or lacks a body of: not current, whatever they were.
func (r *boxRound) lost(missing map[string]bool) map[string]bool {
	out := map[string]bool{}
	for key, slot := range r.rec.Slots {
		if (r.unindexed || r.want[key] != wantGone) && (missing[key] || slices.ContainsFunc(slot.Bodies, func(h string) bool { return missing[push.BoxBody+"/"+r.rec.Bodies[h].Name] })) {
			out[key] = true
		}
	}
	return out
}

// stillReaches is whether a copy's phone still reaches the app as the copy's person, or a
// starter's invite is still open to the person it was built as, just before its manifest
// goes or its wake does, with Keep Warm's setting in force still keeping it: the builds
// and bodies may have taken minutes. A starter's invite is open by the computer's clock
// read then, as planStarters reads it at the round's start.
func (r *boxRound) stillReaches(t *boxTarget) bool {
	if t.job == nil {
		return true
	}
	cfg := r.d.config()
	app, ok := cfg.Find(t.app)
	if t.job.inv != nil {
		if !ok || !app.Shareable || app.KeepWarm == keepWarmOff {
			return false
		}
		now := r.d.pilot.now()
		r.d.sh.mu.Lock()
		defer r.d.sh.mu.Unlock()
		inv := r.d.sh.st.invite(t.job.inv.ID)
		return inv != nil && inv.openAt(now) && Guest{Person: inv.Person}.UserID() == t.as
	}
	reaches, _ := r.d.pilotReaches(cfg)
	return ok && len(r.d.pilot.reg.For(t.app, func(reg push.Registration) bool {
		return reg.Device == t.to.Device && reg.Key == t.to.Key && reaches(reg) && app.keepsCopiesFor(roleOf(reg)) &&
			sameUser(r.d.personOf(reg), t.as)
	})) > 0
}

// goes is whether the target goes up whatever the relay holds: a revocation, or a copy or
// starter that changed or is due for its refresh.
func (r *boxRound) goes(t *boxTarget) bool {
	return t.revocation() || t.changed || r.now.Sub(r.rec.Slots[t.key].Sent) >= mailboxRefresh
}

// send uploads revocations first, then empty starters, then the copies and starters that
// changed, that the relay lost, or that are due for a refresh, the owner's first, then
// guests' phones', then starters, each by its last copy, after the bodies it names that the
// relay lacks. Copies and starters go while the pace's budget lasts, and one of the
// owner's and one of guests' a pace whatever is left of it while the day's writes left
// outlast the room kept for the purchase's other computers' (see budget), but never past
// them, since the relay refuses each past them: one held back waits for the next pace (see
// hold). With no word for today, one goes alone,
// and its answer gives the word. What the relay doesn't take of a copy fails its job, or
// waits until the app changes if it was refused for what it holds, and holds back nothing
// else. A revocation or an empty starter it refuses for good waits an hour, and an empty
// starter's 429 holds it alone until its Retry-After. A failure of the relay itself ends
// the round.
func (r *boxRound) send(ctx context.Context, conn string, missing, lost map[string]bool) {
	p := r.d.pilot
	var revocations, placeholders, due []*boxTarget
	for _, t := range r.targets {
		switch {
		case t.revocation():
			revocations = append(revocations, t)
		case t.placeholder():
			placeholders = append(placeholders, t)
		case r.goes(t) || lost[t.key]:
			due = append(due, t)
		default:
			r.fare(t.job, jobDone) // the relay holds it as built
		}
	}
	// The owner's go first, so a short budget reaches them, then guests' phones', then
	// starters, so a guest's phone never waits behind an invite's: a starter takes the
	// guests' floor only when no guest's copy due in its round can go. Each by its last
	// copy, the longest waiting first, so a short budget goes round them. A slot the relay
	// holds a copy at goes by the later of its last confirmed one and the copy last tried
	// for its phone, which takes a turn as its first write leaves (see store), so a copy
	// that keeps failing goes behind its class's others and never holds their floor. A slot
	// none of whose copies was confirmed has its first write-ahead's in place of a confirmed
	// one. A slot the relay holds no copy of as far as the round knows goes by the copy last
	// tried alone, none since the start the longest wait, so a new phone goes first, where
	// its write-ahead's would send it last. All are turns (see take), whatever the clocks
	// did. Tries are unique and live in memory alone (see pace), so ties come mostly after
	// a restart: of two with the same last copy, one the relay holds no copy of goes first,
	// then what uploads the fewest bytes: with the box full, a smaller body may still fit
	// where a larger one didn't, and what uploads none surely does.
	uploads := func(t *boxTarget) (bytes int64) {
		for _, h := range t.bodies() {
			if c := r.rec.Bodies[h]; missing[push.BoxBody+"/"+c.Name] {
				bytes += c.Size
			}
		}
		return bytes
	}
	fresh := func(t *boxTarget) int { // the index found the slot missing, or nothing landed there since the ledger started over
		if _, had := r.rec.Slots[t.key]; had && !missing[t.key] && (r.rec.Rebuilding == nil || r.rec.Rebuilding.Slots[t.key]) {
			return 0
		}
		return 1
	}
	guest := func(t *boxTarget) int {
		if r.owner.is(t.as) {
			return 0
		}
		return 1
	}
	starter := func(t *boxTarget) int {
		if t.man.Kind == mailbox.KindStarter {
			return 1
		}
		return 0
	}
	last := func(t *boxTarget) int64 {
		tried := p.box.paced[t.job.paced(t.key)].tried
		if fresh(t) == 1 {
			return tried
		}
		return max(r.rec.Slots[t.key].Turn, tried)
	}
	slices.SortStableFunc(due, func(x, y *boxTarget) int {
		return cmp.Or(cmp.Compare(guest(x), guest(y)), cmp.Compare(starter(x), starter(y)), cmp.Compare(last(x), last(y)), cmp.Compare(fresh(y), fresh(x)), cmp.Compare(uploads(x), uploads(y)))
	})
	r.uploaded = map[string]error{}
	uploaded := r.uploaded
	// What a copy or starter would spend: its manifest, and the bodies it names still to go.
	writes := func(t *boxTarget) int {
		n := 1
		for _, h := range t.bodies() {
			if _, tried := uploaded[h]; !tried && missing[push.BoxBody+"/"+r.rec.Bodies[h].Name] {
				n++
			}
		}
		return n
	}
	// covers is whether the writes left of the relay's day as it last said them under proof
	// cover the rest of t (see writes), and known whether there's word enough at relayNow to
	// say. Once anything has answered since the start, a reading no answer dated is word that
	// nothing fits: the clock standing in may read another pace or day than the relay's. A
	// dated one is the relay's word for the day and proof the writes left are for (see
	// knowsLocked). With no word the copy goes as the probe. It's the one test of whether a
	// copy or starter fits, before its first write and after each answer to its bodies, so
	// the two never disagree. It starts no pace (see budget).
	covers := func(t *boxTarget, relayNow mailbox.RelayTime, dated bool) (fits, known bool) {
		p.box.mu.Lock()
		defer p.box.mu.Unlock()
		if !dated {
			return false, p.box.answered
		}
		known = p.box.knowsLocked(relayNow, r.proof)
		return known && writes(t) <= p.box.writes.Left, known
	}
	queue := slices.Concat(revocations, placeholders, due)
	// Every seq is saved before its PUT, so a start never hands out one that went while
	// saves worked. Each lane item's is saved with its sum, so a resend goes under the same
	// seq, and a revocation's slot is marked Revoked with no Sum: a lost answer or a crash
	// before settle leaves a ledger that knows the relay may hold it, so a start sends it
	// again rather than match the record it last confirmed there. Best effort for a lane
	// item: one goes even while the save fails, so its seq may be one another record went
	// under, and a stale answer is never read as its landing by its seq alone (see put). A
	// copy or starter whose seq is drawn here doesn't, and its job waits as one writeAhead
	// can't save does (the redesign doc's step 4).
	r.marked = map[string][2]mailbox.Slot{}
	if len(queue) > 0 {
		var drawn []*boxTarget
		if err := p.box.ledger.Edit(func(f *mailbox.Record) {
			for _, t := range queue {
				slot, ok := f.Slots[t.key]
				if lane := t.revocation() || t.placeholder(); !lane || !ok {
					if t.seq == 0 { // not written ahead
						t.seq = p.box.nextSeq(slot.Seq, r.now)
						f.Seq = max(f.Seq, t.seq)
						if !lane {
							drawn = append(drawn, t)
						}
					}
					continue
				}
				if sum := t.sum(); slot.RevSum != sum || slot.RevSeq == 0 {
					slot.RevSeq, slot.RevSum = p.box.nextSeq(slot.Seq, r.now), sum
					f.Seq = max(f.Seq, slot.RevSeq)
				}
				t.seq = slot.RevSeq
				if t.revocation() {
					before := f.Slots[t.key]
					slot.Revoked, slot.Sum = true, ""
					r.marked[t.key] = [2]mailbox.Slot{before, slot}
				}
				f.Slots[t.key] = slot
			}
		}); err != nil {
			log.Printf("Pilot Light: the mailbox's ledger can't be saved, so only revocations and empty starters go: %v", err)
			queue = slices.DeleteFunc(queue, func(t *boxTarget) bool { return slices.Contains(drawn, t) })
			for _, t := range drawn {
				r.fare(t.job, jobFailed)
			}
		}
	}
	probing, probed := false, false // a copy went with no word of the day's writes, and its PUT got an answer
	for i, t := range queue {
		var now mailbox.RelayTime // a copy's turn by the relay's clock, which may come well into the round
		class := r.classOf(t)
		lane := class == notACopy
		if !lane {
			// As the ledger reads it (see nowLocked), which a hold waits on too (see mayCopy).
			relayNow, dated := p.relayReading(p.now())
			p.box.mu.Lock()
			now = p.box.nowLocked(relayNow)
			p.box.mu.Unlock()
			fits, known := covers(t, relayNow, dated)
			if !dated && known {
				// An answer came, but none had dated the relay's clock as this reading was taken:
				// one on another goroutine landed since, or none carried a Date. The clock
				// standing in may read another pace or day than the relay's, so the copy goes in
				// a later round on a dated reading, left as the plan found it (see the pace check
				// below), whatever the writes left say.
				t.job.to = slices.DeleteFunc(t.job.to, func(key string) bool { return key == t.key })
				continue
			}
			// The rule is send's. A copy may overdraw the pace's budget, which the paces
			// after it take up. Before the relay's first answer since the start there's no
			// word (see knowsLocked): the copy goes as the probe. Only a dated reading asks
			// the budget, so an answer that lands after covers read the word moves no pace on an
			// undated reading.
			var budget int
			var floors bool
			if known {
				budget, _, floors, _ = p.box.budget(relayNow, r.proof)
			}
			if !paceOf(now).Equal(r.paceAt) {
				// Its turn came in another pace than the plan saw: it goes in the next round,
				// planned in that pace with every slot whose hold ended by then, so it takes the
				// pace's share and floors ahead of none of them. It's left as the plan found it,
				// neither held nor built for (see finish), so it keeps its reason and its job's
				// place (see hold, and the redesign doc's Pacing).
				t.job.to = slices.DeleteFunc(t.job.to, func(key string) bool { return key == t.key })
				continue
			}
			if known && class == guestsCopy && t.man.Kind == mailbox.KindCopy {
				// A guest's copies take at most guestDayWrites of the relay's day here. One that
				// would take them past it holds its device to the next day, and takes no floor: the
				// guests' floor passes to the next guest's copy.
				if g := p.box.guestDay(); g.writes[t.as]+writes(t) > guestDayWrites {
					r.dayHold(t, now, g)
					continue
				}
			}
			goes := fits && (budget > 0 || floors && p.box.floor(now, class == guestsCopy))
			if !known && !probing {
				goes, probing = true, true
			}
			if !goes && !known && !probed {
				r.hold(t, mailbox.RelayTime{}) // to the next round, as the round's probe got no answer
				continue
			}
			if !goes {
				// Still unknown after the round's probe answered, the relay gives no word: the
				// next pace probes again.
				if known {
					p.box.short(now)
				}
				r.hold(t, paceOf(now).Add(mailboxPace))
				continue
			}
		}
		var err error
		taken := false
		// stop is an answer finding the rest of the copy past the writes left, or word that
		// none fits (see covers), on the reading stopAt, which an answer dated when stopDated.
		stop, stopDated := false, false
		var stopAt mailbox.RelayTime
		for _, h := range t.bodies() {
			chunk := r.rec.Bodies[h]
			if !missing[push.BoxBody+"/"+chunk.Name] {
				continue
			}
			tried, ok := uploaded[h]
			if !ok {
				// A body two copies share goes with the first's class and turn: the owner's, as
				// theirs go first.
				tried = r.putBody(ctx, conn, h, chunk, t)
				uploaded[h] = tried
			}
			if err = tried; err != nil {
				// Another connector took its name, as someone who learned it from their own
				// copy can once the relay purged a lapsed mailbox: it goes under a new one.
				if e := new(push.Error); errors.As(err, &e) && e.Code == push.CodeNotYours {
					if !ok {
						r.taken = append(r.taken, h)
					}
					taken = true
				}
				break
			}
			if !ok && !lane {
				// Its answer said what's left of the day's writes, and the copy stops here once
				// they can't cover the rest of it, which the relay would refuse past them.
				relayNow, dated := p.relayReading(p.now())
				if fits, known := covers(t, relayNow, dated); known && !fits {
					stop, stopDated, stopAt = true, dated, relayNow
					break
				}
			}
		}
		if stop {
			// What landed stays its slot's (see unwrite), so its next try sends none of it
			// again. The answer came, so a probe's done. On a reading an answer dated, it's held
			// for the budget to the pace after that reading's. On one no answer dated there's no
			// pace to hold it to, so it's held to the next round, which goes on no clock.
			probed = true
			var until mailbox.RelayTime
			if stopDated {
				until = paceOf(p.box.short(stopAt)).Add(mailboxPace)
			}
			r.hold(t, until)
			continue
		}
		if err == nil && !t.revocation() && !r.stillReaches(t) {
			continue
		}
		went := false // whether a request of it left, which a retry the cap stops doesn't undo
		if err == nil {
			err = r.put(ctx, conn, t)
			if relayCode(err) == push.CodeStale && lane && r.heldOwn(ctx, t, err) {
				err = nil
			}
			if relayCode(err) == push.CodeStale {
				went = true
				// Not booked as its landing (see put): it moves past the one the relay names,
				// or a day ahead when it names none in reach, a day more each round refused.
				log.Printf("[%s] Pilot Light: the mailbox holds this seq or a later one: %v", t.app, err)
				r.overtake(t, err)
				seq, sum := t.seq, t.sum()
				unsaved := p.box.ledger.Edit(func(f *mailbox.Record) {
					f.Seq = max(f.Seq, seq)
					if slot, ok := f.Slots[t.key]; lane && ok && slot.RevSum == sum {
						slot.RevSeq = seq
						f.Slots[t.key] = slot
						if m, ok := r.marked[t.key]; ok {
							r.marked[t.key] = [2]mailbox.Slot{m[0], slot} // so settle's restore still matches
						}
					}
				})
				if unsaved != nil {
					log.Printf("Pilot Light: saving the mailbox's ledger: %v", unsaved)
				}
				if unsaved == nil || lane {
					// A copy or starter goes only under a seq the save holds, as before the PUTs:
					// else it fails with its stale answer.
					err = r.put(ctx, conn, t)
				}
			}
		}
		if err == nil {
			probed = probed || !lane
			r.fare(t.job, jobDone)
			delete(p.box.waits, t.key) // a revocation's next goes first (see mailboxRound)
			continue
		}
		if (t.revocation() || t.placeholder()) && (went || !errors.Is(err, errRoundCap)) {
			lost[t.key] = true // the relay may hold it, unless no request of it left
		}
		// Busy is the relay holding the object's name, mid-write or mid-delete: a 503 for that
		// object alone, where any other 5xx is the relay's own failure.
		code := relayCode(err)
		switch object := !errors.As(err, new(*push.Error)) || code == push.CodeBusy || code == push.CodeOverQuota || code == push.CodeStale || objectRefused(err); {
		case errors.Is(err, errRoundCap):
			// What landed stays.
			log.Printf("Pilot Light: the mailbox's round ran out of time: %v", err)
			r.undone = true
			for _, t := range queue[i:] {
				r.fare(t.job, jobCut)
			}
			return
		case !object:
			// The relay's own failure, or its refusal of this computer. A copy's 429 to the
			// relay's next day is the day's writes spent, by another computer on the purchase
			// perhaps: none left holds copies to then as a hold would, and a spent day still
			// builds to find an off (see consider), which a hold's rounds don't.
			relayNow, dated := p.relayReading(p.now())
			if e := (*push.Error)(nil); !t.revocation() && errors.As(err, &e) && e.Status == http.StatusTooManyRequests && p.box.spend(relayNow, dated, r.proof, e.RetryAfter) {
				log.Printf("Pilot Light: uploading to the mailbox: %v", err)
			} else {
				r.failed("uploading to the mailbox", err)
			}
			if e := (*push.Error)(nil); t.job == nil && errors.As(err, &e) && e.Status == http.StatusTooManyRequests {
				// A revocation or empty starter waits out its own 429, its kind alone (see waiting).
				p.box.waits[t.key] = wait{stamp: stamp{p.wake.bootNow(), r.gen}, wait: max(e.RetryAfter, time.Minute), kind: t.man.Kind}
			}
			if e := (*push.Error)(nil); t.revocation() && errors.As(err, &e) && e.Status == http.StatusTooManyRequests && e.RetryAfter > time.Minute {
				// The purchase's room for revocations is spent until its Retry-After: no
				// revocation or empty starter goes before then, so none spends a request on the
				// same 429, and each stays owed (see mailboxPlan). Wakes have a pool of their own,
				// so rounds go on for those owed. The relay's per-IP limit answers a minute at
				// most, and that one stays an ordinary pause.
				p.box.mu.Lock()
				p.box.revoked = true
				p.box.mu.Unlock()
			}
			for _, t := range queue[i:] {
				r.fare(t.job, jobFailed)
			}
			return
		case t.job == nil && (code == push.CodeOverQuota || objectRefused(err)):
			log.Printf("[%s] Pilot Light: the mailbox refused the %s record: %v", t.app, t.man.Kind, err)
			p.box.waits[t.key] = wait{stamp: stamp{p.wake.bootNow(), r.gen}, wait: time.Hour, kind: t.man.Kind}
		case t.job == nil:
			// Busy, stale or no answer: it goes again after mailboxRetry, or the relay's Retry-After if
			// that's longer. Its slot still owes it all the while (see mailboxPlan).
			log.Printf("[%s] Pilot Light: sending the %s record: %v", t.app, t.man.Kind, err)
			r.undone = true
			retry := mailboxRetry
			if e := (*push.Error)(nil); errors.As(err, &e) {
				retry = max(retry, e.RetryAfter)
			}
			p.box.waits[t.key] = wait{stamp: stamp{p.wake.bootNow(), r.gen}, wait: retry, kind: t.man.Kind}
		case !taken && objectRefused(err):
			log.Printf("[%s] Pilot Light: the mailbox refused a copy: %v", t.app, err)
			r.fare(t.job, jobLasting)
			r.pace(t, true)
		default:
			// Busy, over quota, no answer, gone from disk since the build, a starter's lost
			// race, or a body's name taken: the job tries again after its wait.
			log.Printf("[%s] Pilot Light: uploading a copy: %v", t.app, err)
			r.fare(t.job, jobFailed)
		}
	}
}

// jump moves the seqs a day ahead of the clock, once a round, after the relay refused an
// index stale, or a manifest or starter stale naming no seq in reach (see overtake).
func (r *boxRound) jump() {
	if !r.jumped {
		box := r.d.pilot.box
		box.seq, r.jumped = max(box.seq, r.now.UnixMilli())+(24*time.Hour).Milliseconds(), true
	}
}

// overtake moves the seqs past the one a stale answer names, when it names one no more
// than mailbox.RevocationKept past the clock, and else a day ahead (see jump), and gives t
// the next seq: the redesign doc's step 4.
func (r *boxRound) overtake(t *boxTarget, err error) {
	box := r.d.pilot.box
	if e := (*push.Error)(nil); errors.As(err, &e) && e.Seq > 0 && e.Seq <= r.now.Add(mailbox.RevocationKept).UnixMilli() {
		box.seq = max(box.seq, e.Seq)
	} else {
		r.jump()
	}
	t.seq = box.nextSeq(t.seq, r.now)
}

// put sends the manifest or starter under the seq saved for it (see writeAhead and send),
// and notes what the slot now holds: a revocation owes its phone a wake carrying
// the record, until it goes (see wake). A stale answer is never a landing by its seq alone.
// It says the relay holds some record under that seq or a later one, never which: this one,
// landed with its answer lost, or another that went under the same seq while the ledger
// couldn't save it, or after the backup it was put back from. Only the bytes tell: a
// revocation's or empty starter's stale at its own seq is its landing when the object the
// relay holds is a body this run sent under that seq (see heldOwn). Otherwise send moves
// past the seq named: a revocation or empty starter goes again at once, and a copy or
// starter goes again only once its new seq is saved, or else fails with the stale answer.
func (r *boxRound) put(ctx context.Context, conn string, t *boxTarget) error {
	seq := t.seq
	man := t.man
	man.Seq = seq
	if man.Made.IsZero() {
		man.Made = r.now.UTC().Truncate(time.Second)
	}
	plain, err := push.Marshal(man)
	if err != nil {
		return err
	}
	object, err := t.seal(plain)
	if err != nil {
		return err
	}
	// Only revocations and empty starters go at mailbox.Small or less: a copy or a job's
	// starter is padded past it, in what goes and never in t.man, so sum is unchanged
	// (the redesign doc's Pacing).
	if len(object) <= mailbox.Small && !t.revocation() && !t.placeholder() {
		if object, err = t.seal(mailbox.Pad(plain, len(object))); err != nil {
			return err
		}
	}
	kind, name, _ := strings.Cut(t.key, "/")
	t.sent = true
	if err := r.store(ctx, conn, kind, name, object, seq, t.expires, r.classOf(t), t); err != nil {
		if errors.Is(err, errRoundCap) {
			t.sent = false // it never went
			return err
		}
		if e := (*push.Error)(nil); errors.As(err, &e) && e.WroteNothing() {
			t.sent = false // the relay still holds what it held
			if t.job != nil && (e.Code == push.CodeBusy || e.Code == push.CodeOverQuota) {
				r.charge(t)
			}
		} else if t.job != nil {
			r.pace(t, false) // no answer, or one in doubt: it may have landed
		} else {
			r.doubt(t, seq, object)
		}
		return err
	}
	r.land(t, seq, object)
	return nil
}

// doubt keeps a lane item's try that may have landed under seq, for heldOwn: at most
// doubtsKept a slot, the latest, since one dropped only reads as another record's.
func (r *boxRound) doubt(t *boxTarget, seq int64, object []byte) {
	d := r.d.pilot.box.doubted[t.key]
	if d.seq != seq {
		d = doubt{seq: seq}
	}
	d.sums = append(d.sums, sha256.Sum256(object))
	d.sums = d.sums[max(len(d.sums)-doubtsKept, 0):]
	r.d.pilot.box.doubted[t.key] = d
}

// heldOwn reads back the object a stale answer naming t's own seq says the relay holds,
// and books it as t's landing when its bytes are a try of t's in doubt under that seq: the
// relay stored that try and lost its answer. A read that fails, finds nothing or finds
// other bytes, and one past the round's cap, is no landing. Neither the read nor the
// booking takes anything from the day's writes or the pace: the relay counted the try as it
// stored it, and the next answered write's count says so. A charge here would count the try
// twice whenever a write was answered since it, and at one write left that reads as the day
// spent, which holds every copy until the relay's next day unless a revocation or empty
// starter is answered first.
func (r *boxRound) heldOwn(ctx context.Context, t *boxTarget, err error) bool {
	p := r.d.pilot
	d := p.box.doubted[t.key]
	if e := (*push.Error)(nil); !errors.As(err, &e) || e.Seq != t.seq || d.seq != t.seq || len(d.sums) == 0 || r.capped() {
		return false
	}
	kind, name, _ := strings.Cut(t.key, "/")
	held, err := p.relay.Get(ctx, kind, name)
	if err != nil || held == nil || !slices.Contains(d.sums, sha256.Sum256(held)) {
		return false
	}
	log.Printf("[%s] Pilot Light: the mailbox holds the %s record that this computer sent, its answer lost", t.app, t.man.Kind)
	t.sent = true
	r.land(t, t.seq, held)
	return true
}

// land notes that object, under seq, is what t's slot now holds.
func (r *boxRound) land(t *boxTarget, seq int64, object []byte) {
	slot := r.rec.Slots[t.key]
	t.landed = true
	delete(r.d.pilot.box.doubted, t.key)
	now := mailbox.Slot{App: t.app, Host: t.man.Host, For: t.to, Kind: t.man.Kind, As: t.as, Sum: t.sum(), Paths: t.paths(), Seq: seq, Sent: r.now, Turn: r.turn, Bodies: t.bodies(), Owed: slot.Owed, Revoked: t.revocation(), Hold: t.expires}
	if t.revocation() {
		now.Owed = r.now     // its month starts again, whatever it owed before
		now.Turn = slot.Turn // a revocation is no copy: the slot keeps its Turn
	}
	if w := wakeOf(t.to); t.revocation() && w != nil && (slot.Sum != t.sum() || slot.Wake != nil) {
		now.Wake = &push.Device{To: *w, Grant: t.to.Grant, Record: base64.StdEncoding.EncodeToString(object)}
	}
	r.rec.Slots[t.key] = now
	if t.man.Kind == mailbox.KindRemoved {
		// A phone that called before the round began left since (see noteCall).
		box := r.d.pilot.box
		box.mu.Lock()
		if box.called[t.key] <= r.calls {
			delete(box.called, t.key)
		}
		box.mu.Unlock()
	}
	if t.job != nil {
		r.pace(t, false)
	} else if t.placeholder() {
		// Its next starter is another person's, or the invite's again: it needn't wait out the
		// pace of what the slot held before.
		delete(r.d.pilot.box.paced, t.key)
		delete(r.d.pilot.box.built, t.key)
	}
}

// pace counts a copy that landed, or that the relay refused, against its device's pace
// from that answer, which slow bodies can bring minutes after the round began. A refusal
// counts as early, so the next try waits the pace out.
func (r *boxRound) pace(t *boxTarget, refused bool) {
	box, paced := r.d.pilot.box, t.job.paced(t.key)
	now, last := r.d.pilot.wake.bootNow(), box.paced[paced]
	box.paced[paced] = pace{at: now, gen: r.gen, copied: now, tried: box.take(), early: refused || last.within(now)}
}

// charge counts a copy the relay answered busy or over quota, which landed nothing but
// may have spent a write (see store), as one that went for the next copy's pace: a
// second within the pace holds the next to the pace after (see pace), while a first leaves
// its job's wait to bring the next try.
func (r *boxRound) charge(t *boxTarget) {
	box, paced := r.d.pilot.box, t.job.paced(t.key)
	now, last := r.d.pilot.wake.bootNow(), box.paced[paced]
	if last.within(now) {
		r.pace(t, false)
		return
	}
	last.copied, last.tried, last.early, last.turn = now, box.take(), false, false
	box.paced[paced] = last
}

func (r *boxRound) putBody(ctx context.Context, conn, hash string, chunk mailbox.Chunk, t *boxTarget) error {
	src, ok := r.sources[hash]
	path, found := "", false
	if ok {
		path, found = src.store.Body(src.userID, hash)
	}
	if !found {
		return os.ErrNotExist
	}
	body, err := os.ReadFile(path)
	if err != nil {
		return err
	}
	key, err := base64.StdEncoding.DecodeString(chunk.Key)
	if err != nil {
		return err
	}
	object, err := seal.SealBody(key, body)
	if err != nil {
		return err
	}
	return r.store(ctx, conn, push.BoxBody, chunk.Name, object, 0, mailbox.RelayTime{}, r.classOf(t), t)
}

// hold leaves a copy or starter the pace's budget has no room for until until, in the
// relay's time, as a read of the relay's clock that a computer's clock set back doesn't
// move (see relayNowLocked), or, with until zero, to the next round, which reads no clock:
// a round plans each job once, before it sends (see mailboxRound). It's not built for,
// so it keeps its reason and its job builds ahead of its app's others then (see buildAll),
// and takes no copy on a write before then (see mayCopy). It marks nothing early: a device
// free to build has no early copy within its pace, its mark a pace old by then or none.
func (r *boxRound) hold(t *boxTarget, until mailbox.RelayTime) {
	box, paced := r.d.pilot.box, t.job.paced(t.key)
	last := box.paced[paced]
	box.paced[paced] = pace{at: r.boot, gen: r.gen, copied: last.copied, tried: last.tried, until: until, next: until.IsZero()}
	t.job.to = slices.DeleteFunc(t.job.to, func(key string) bool { return key == t.key })
}

// dayHold holds a guest's copy that would take their copies past guestDayWrites, g being the
// relay's day's count, to that day's end after now, in the relay's time, and logs it in its
// app's lines the first time it holds them that day.
func (r *boxRound) dayHold(t *boxTarget, now mailbox.RelayTime, g *guestSpent) {
	until := dayEnd(now)
	r.hold(t, until)
	if g.held[t.as] {
		return
	}
	g.held[t.as] = true
	person, _ := strings.CutPrefix(t.as, "guest:")
	sh := r.d.sh
	sh.mu.Lock()
	// As the connector's other lines name a guest: their name, their device's name and its ID.
	who := sh.st.people()[person] + " (" + t.to.Device + ")"
	if guest := sh.st.activeGuest(t.to.Device, t.app); guest != nil {
		who = guest.Name + " (" + guest.DeviceName + ", " + guest.DeviceID + ")"
	}
	via := ""
	if link, _, ok := sh.st.namedThemselves(person); ok && link != nil {
		via = ", who joined through the group link " + strconv.Quote(link.To)
	}
	sh.mu.Unlock()
	at := r.d.pilot.now()
	relayNow, _ := r.d.pilot.relayReading(at)
	resume := clockAt(mailbox.WireOnComputer(at, relayNow, mailbox.Wire(until)), at)
	log.Printf("[%s] Pilot Light: Keep Warm copies for %s%s wait until 00:00 UTC (%s here), since this guest's copies sent at least %d writes to the relay on this computer today and the next would take them past a guest's daily most",
		t.app, who, via, resume, g.writes[t.as])
}

// store puts one object, noting what the relay says is left of the day's writes. The first
// answer for a new day starts the pace with what was left before this write (see budget),
// and so does the first of a copy's or a starter copy's writes in a pace (class not
// notACopy), so one that goes as a pace ends is charged where its writes land. A new proof
// on the same day doesn't, unless more is left than the pace began with: the relay counts a
// purchase's writes across its renewals, and a smaller pool of another purchase only holds
// copies to the next pace. An empty starter's write, a reserved name's too, begins a pace
// only as a revocation's does. A write refused busy or stale counts in the pace (see
// budget), not in the writes left. The relay gives one back only when it refused it before
// any put, and only while the day's refunds last. One past them stays charged, and so does
// a busy from the put. No refusal says which, so the writes left read one high for such a
// write until the next answer. A copy's write with no answer, or the relay's own failure,
// counts in the pace too. The first answer for a day or proof is saved at once (see
// saveWrites), and so are the writes left once they fall to 0, by an answer or a refusal
// charged, which holds copies for the rest of the day. Outside a round every answer and
// refusal is saved, since no settle follows to save it, and a restart before the next
// round's would otherwise read more writes left than the relay counts.
//
// A class's floor for a pace is taken by the first of its writes to leave in that pace,
// whatever answer comes (see floor): it's stamped before the request on a reading an answer
// dated, and else after the answer, on the reading that answer dates, never on the clock
// standing in. So a body that landed takes it even when its copy stops short of its
// manifest. Before the relay's first answer since the start only the probe goes, and its
// own answer dates its pace. Past the round's cap (see capped) a write returns errRoundCap
// without a request, but for the manifest or starter of a copy whose own write already left
// this round, and its resend after a stale answer: every body that copy needed is on the
// relay, its turn is spent, and its writes were counted before its first body went. A write
// the cap stops, one a shutdown stopped before its request, and one that Pilot Light's hold
// keeps back (see pilot.hold) never left and take none. A hold that begins between that
// check and the request costs the write its class's floor and its device's turn, once. ctx
// is the round's live one, which only a shutdown cancels, or an invite's reserve, whose
// deadline is reserveTimeout: a write a round started finishes under its own timeout.
func (r *boxRound) store(ctx context.Context, conn, kind, name string, object []byte, seq int64, expires mailbox.RelayTime, class copyClass, t *boxTarget) error {
	if r.capped() && (kind == push.BoxBody || t == nil || !t.tried) {
		return errRoundCap
	}
	p := r.d.pilot
	copying, leaves := class != notACopy, ctx.Err() == nil && !p.held(r.proof)
	before, stamped := p.relayReading(p.now())
	if copying && leaves {
		p.box.went(before, stamped, class == guestsCopy)
	}
	if copying && leaves && !t.tried {
		// The copy's first write to leave takes its device's next turn, dated or not, so one
		// that keeps failing ranks behind its class's others (see send).
		t.tried = true
		paced := t.job.paced(t.key)
		last, ok := p.box.paced[paced]
		last.tried, last.turn = p.box.take(), !ok || last.turn
		p.box.paced[paced] = last
	}
	left, day, computers, err := p.relay.Put(ctx, r.proof, conn, kind, name, object, seq, mailbox.Wire(expires))
	// Only on a reading an answer dated are the pace and the day's writes the relay's: one
	// on the clock standing in moves neither (see knowsLocked).
	now, dated := p.relayReading(p.now())
	if copying && leaves && !stamped {
		p.box.went(now, dated, class == guestsCopy)
	}
	if left >= 0 && dated {
		p.box.mu.Lock()
		now := p.box.nowLocked(now) // the refusal's knowsLocked below takes the reading as it is
		newDay := day != p.box.writes.Day
		pool := newDay || proofSum(r.proof) != p.box.writes.For
		if newDay || pool && left >= p.box.writes.PaceLeft || copying && !paceOf(now).Equal(p.box.writes.PaceAt) {
			// A refusal says nothing of what's left, so it never starts a pace here: one
			// answered just past a pace's start counts in the pace before, which budget's
			// reset drops, as it drops a charged one's fall in Left. A busy ends its copy's
			// body loop, so that's one write a copy at most.
			p.box.writes.PaceAt, p.box.writes.PaceLeft, p.box.writes.PaceRefused = paceOf(now), left+1, 0
		}
		save := pool || left <= 0 && p.box.writes.Left > 0 || computers != p.box.writes.Computers
		p.box.writes.Left, p.box.writes.Day, p.box.writes.For, p.box.writes.Computers = left, day, proofSum(r.proof), computers
		p.box.mu.Unlock()
		if save {
			p.box.saveWrites()
		}
	}
	if copying && leaves && class == guestsCopy && t.man.Kind == mailbox.KindCopy {
		p.box.guestDay().writes[t.as]++ // on the day its answer told, if it told one
	}
	if boxRefused(err) && dated {
		// No word of what's left: one charged is charged as the write it was, and any other
		// counts in the pace.
		p.box.mu.Lock()
		zero := false
		if !charged(err) {
			p.box.writes.PaceRefused++
		} else if p.box.knowsLocked(now, r.proof) {
			zero = p.box.writes.Left == 1
			p.box.writes.Left = max(p.box.writes.Left-1, 0)
		}
		p.box.mu.Unlock()
		if zero {
			p.box.saveWrites()
		}
	} else if e := (*push.Error)(nil); err != nil && copying && dated && ctx.Err() == nil && (!errors.As(err, &e) || e.Status >= 500) {
		// A copy's write with no answer, or with the relay's own failure, may have landed and
		// says nothing of the day: it counts in the pace as a refusal does (a busy, a 503, is
		// one already). One a shutdown cut off doesn't, as no write of it follows, and
		// neither does Hold's 402, which answers before any request.
		p.box.mu.Lock()
		p.box.writes.PaceRefused++
		p.box.mu.Unlock()
	}
	if !r.settles && (left >= 0 || boxRefused(err)) {
		p.box.saveWrites()
	}
	return err
}

// budget is the writes the rounds of the pace now running at now, in the relay's time (see
// relayTime), may still spend on copies and starters under proof: what the relay said was
// left of the day's writes as the pace began, less the room the purchase's other
// computers' floors take until 00:00 UTC, over the paces until then, less what went
// since, revocations' writes too, by the relay's word and the writes it refused busy or
// stale since, and a copy's it never answered or failed (see store). It returns the
// writes left as well, floors whether this computer's floors still fit beside that room,
// and known false while the relay hasn't said under proof for its day now.
func (b *mailboxState) budget(now mailbox.RelayTime, proof string) (budget, left int, floors, known bool) {
	b.mu.Lock()
	defer b.mu.Unlock()
	if !b.knowsLocked(now, proof) {
		return 0, 0, false, false
	}
	now = b.nowLocked(now)
	if at := paceOf(now); !at.Equal(b.writes.PaceAt) {
		// Taken at the pace's first copy, so revocations before it aren't charged to the pace
		// while later ones are. A day's or proof's first answer starts the pace in store
		// instead, with what was left before it, so the writes that heard it count in the
		// pace. Since revocations go first, that's usually a revocation's: it and the round's
		// later revocations are charged to the pace, so copies lose at most that one pace.
		// left still bounds the day.
		b.writes.PaceAt, b.writes.PaceLeft, b.writes.PaceRefused = at, b.writes.Left, 0
	}
	paces := int(dayEnd(now).Sub(b.writes.PaceAt) / mailboxPace) // PaceAt is now's pace, so at least 1
	// The room for each other computer's owner and guest floors (see floor), two writes
	// each a pace, a manifest and a start page, so that every computer of the purchase
	// lasts to 00:00 as one would alone.
	room := 2 * 2 * max(b.writes.Computers-1, 0) * paces
	share := (max(b.writes.PaceLeft-room, 0) + paces - 1) / paces
	return share - (b.writes.PaceLeft - b.writes.Left) - b.writes.PaceRefused, b.writes.Left, room < b.writes.Left, true
}

// nowLocked is the relay's time at now as the ledger reads it, which its pace and the
// paces left in its day come from: now, but never in the pace before the one the budget
// last began, where it is that pace's start. So a relay clock that steps back across a
// pace's start begins neither that pace nor, once it comes forward, this one again, each
// with a share and floors of its own, and stays in that pace's day, the next day's first
// pace's too. A step back further is the relay's clock set right, and now's pace begins.
// Which day the writes left are for is the relay's own (see knowsLocked). b.mu is held.
func (b *mailboxState) nowLocked(now mailbox.RelayTime) mailbox.RelayTime {
	if at := b.writes.PaceAt; now.Before(at) && !now.Before(at.Add(-mailboxPace)) {
		return at
	}
	return now
}

// knowsLocked is whether the writes left are the relay's word under proof for its UTC day
// at now, as its clock reads it and its answers count it, so never held back into the
// pace the ledger reached (see nowLocked): an answer in the minutes a relay clock stepped
// back across 00:00 repeats is the word for them, and the next day's is asked once the
// relay's clock is back in it. Before an answer since the start dated the relay's clock, the
// computer's clock stands in for the relay's, so which day now falls in is a guess and
// there's no word. b.mu is held.
func (b *mailboxState) knowsLocked(now mailbox.RelayTime, proof string) bool {
	return b.heard && b.writes.For == proofSum(proof) && b.writes.Day == now.Day()
}

// forgetUnnamed drops the bodies no slot names, and returns their object names. Until it
// runs, an unnamed body's entry is inert: the index, fit and the rebuild read slots'
// bodies only, and a copy that names it again reuses its name, which that round's index
// then names, so the relay reports it missing if it no longer holds it.
func forgetUnnamed(f *mailbox.Record) map[string]bool {
	named, gone := map[string]bool{}, map[string]bool{}
	for _, slot := range f.Slots {
		for _, h := range slot.Bodies {
			named[h] = true
		}
	}
	maps.DeleteFunc(f.Bodies, func(h string, c mailbox.Chunk) bool {
		if !named[h] {
			gone[push.BoxBody+"/"+c.Name] = true
		}
		return !named[h]
	})
	return gone
}

// proofSum is what the ledger keeps of a proof, its SHA-256 in hex: the proof is a bearer
// credential, and mailbox.json outlives the purchase.
func proofSum(proof string) string {
	sum := sha256.Sum256([]byte(proof))
	return hex.EncodeToString(sum[:])
}

// floor is whether none of the owner's copies, or none of guests' copies and starters,
// went in the pace at now, so one may whatever the budget, and went notes one went: a
// starter takes the guests' only when no guest's copy due in its round can go, since send
// orders those first. went stamps now's pace only when an answer dated now (dated, see
// relayNowLocked), as the computer's clock standing in may be hours off the relay's: a
// stamp in its pace would leave the relay's pace a second floor copy, or spend a later
// one's early. send asks the budget, and so floor, only on a dated reading, and store
// stamps it. short notes a copy or starter held back for the
// budget at now, and returns now as the ledger reads it (see nowLocked).
func (b *mailboxState) floor(now mailbox.RelayTime, guest bool) bool {
	b.mu.Lock()
	defer b.mu.Unlock()
	return !b.wentAt(guest).Equal(paceOf(b.nowLocked(now)))
}

func (b *mailboxState) went(now mailbox.RelayTime, dated, guest bool) {
	if !dated {
		return
	}
	b.mu.Lock()
	at, pace := b.wentAt(guest), paceOf(b.nowLocked(now))
	floor := !at.Equal(pace)
	*at = pace
	b.mu.Unlock()
	if floor {
		b.saveWrites()
	}
}

// saveWrites saves the relay's word on the day's writes and the pace's floors ahead of the
// round's settle, so a restart before it neither asks the relay again nor spends a floor
// twice. One that can't be saved is kept, and the next save takes it (see Ledger.Edit).
// It reads them under the ledger's lock, as settle does, so whichever save goes last saves
// the newest: a starter's PUT is answered alongside a round.
func (b *mailboxState) saveWrites() {
	if err := b.ledger.Edit(func(f *mailbox.Record) {
		b.mu.Lock()
		f.Writes = b.writes
		b.mu.Unlock()
	}); err != nil {
		log.Printf("Pilot Light: saving the mailbox's ledger: %v", err)
	}
}

// spend notes that none of the day's writes are left under proof, and saves it, if a 429's
// Retry-After at now, in the relay's time, ends with the relay's day, as only its daily
// cap's does (its per-address limits answer a minute). That holds on a day not heard of
// yet, as when another computer on the purchase spent it. dated is whether an answer had
// dated the relay's clock when now was read (see relayReading). A reading on the clock
// standing in may fall on another day than the relay's, so spend notes nothing from one,
// even after a later answer dates the clock.
func (b *mailboxState) spend(now mailbox.RelayTime, dated bool, proof string, retryAfter time.Duration) bool {
	if d := now.Add(retryAfter).Sub(dayEnd(now)); !dated || retryAfter <= time.Minute || d < -time.Minute || d > time.Minute {
		return false
	}
	b.mu.Lock()
	b.writes.Day, b.writes.For, b.writes.Left = now.Day(), proofSum(proof), 0
	b.mu.Unlock()
	b.saveWrites()
	return true
}

func (b *mailboxState) wentAt(guest bool) *mailbox.RelayTime {
	if guest {
		return &b.writes.GuestAt
	}
	return &b.writes.OwnerAt
}

func (b *mailboxState) short(now mailbox.RelayTime) mailbox.RelayTime {
	b.mu.Lock()
	defer b.mu.Unlock()
	b.shortAt = b.nowLocked(now)
	return b.shortAt
}

// paceOf is when the pace that holds t began, whole paces into its UTC day: Truncate
// counts from a UTC midnight, and a pace divides a day.
func paceOf(t mailbox.RelayTime) mailbox.RelayTime { return t.UTC().Truncate(mailboxPace) }

// dayEnd is the UTC midnight that ends t's day: the relay's day's end, for t in its time.
func dayEnd(t mailbox.RelayTime) mailbox.RelayTime {
	return t.UTC().Truncate(24 * time.Hour).Add(24 * time.Hour)
}

// copies is how the budget treats copies at now, in the relay's time, under proof:
// copiesWaiting once the relay said none of its day's writes are left, so no copy goes,
// the owner's too, copiesThinned while a round of this pace or the last held a copy back
// for the budget, the owner's or a guest's, and empty otherwise.
func (b *mailboxState) copies(now mailbox.RelayTime, proof string) string {
	b.mu.Lock()
	defer b.mu.Unlock()
	known := b.knowsLocked(now, proof)
	now = b.nowLocked(now)
	switch {
	case !known:
		return ""
	case b.writes.Left <= 0:
		return copiesWaiting
	case !b.shortAt.Before(paceOf(now).Add(-mailboxPace)):
		return copiesThinned
	}
	return ""
}

// settle records, after an index the relay answered, what landed, the slots dropped, the
// slots the relay lost, which aren't current any more, the recipients registered anew, the
// body names another connector took, the relay's word on the day's writes, and what landed
// while the ledger rebuilds, or that it's done (see mailbox.Record.Rebuilding). The bodies
// no slot names go, but in a round that dropped its jobs: a removal landing there frees
// bodies the copies it held back name next round, which then keep their names, so what
// the relay holds needn't go again. The next round that keeps its jobs forgets what's
// still unnamed then.
func (r *boxRound) settle(lost map[string]bool) {
	box := r.d.pilot.box
	err := box.ledger.Edit(func(f *mailbox.Record) {
		box.mu.Lock()
		f.Writes, f.Seq = box.writes, max(f.Seq, box.seq)
		box.mu.Unlock()
		if rb := f.Rebuilding; rb != nil && r.cleared {
			f.Rebuilding = nil
		} else if rb != nil {
			// A revocation landed holds the slot from before too: the index may name whatever
			// is written ahead there after it.
			for _, t := range r.targets {
				if t.landed {
					rb.Slots[t.key] = true
					for _, h := range t.bodies() {
						rb.Bodies[r.rec.Bodies[h].Name] = true
					}
				}
			}
			// A body the relay took counts too, its copy's manifest landed or not: the relay keeps
			// it until the index that ends the rebuild, and the rebuild forgets it before one that
			// leaves it out goes (see mailboxRound), so the copy's next try sends only the rest.
			for h, err := range r.uploaded {
				if err == nil {
					rb.Bodies[r.rec.Bodies[h].Name] = true
				}
			}
		}
		// A revocation the relay can't hold leaves it holding what it held (the redesign
		// doc's step 6), so send's mark goes back, unless the slot changed since: one the
		// relay answered it wrote nothing for, one the round's cap stopped before its request,
		// and one send never reached, since it stopped at an earlier one. Revoked is put back,
		// and Sum too, which the lost loop below then clears for one the relay refused, as for
		// any lane item that went with no landing. RevSeq and RevSum stay, for the resend.
		// Every other end leaves the mark: no answer, a 5xx but busy, a 3xx, and a crash
		// before this.
		for _, t := range r.targets {
			if m, ok := r.marked[t.key]; ok && !t.sent && reflect.DeepEqual(f.Slots[t.key], m[1]) {
				slot := m[1]
				slot.Revoked, slot.Sum = m[0].Revoked, m[0].Sum
				f.Slots[t.key] = slot
			}
		}
		for key, w := range r.want {
			slot, ok := f.Slots[key]
			switch {
			case !ok:
			case w == wantGone && !r.unindexed:
				delete(f.Slots, key)
			case w == wantUnnamed && !r.unindexed:
				slot.Kind, slot.Sum, slot.Paths, slot.Bodies, slot.Unsent, slot.Wake = "", "", nil, nil, nil, nil
				slot.RevSeq, slot.RevSum = 0, "" // as writeAhead's
				f.Slots[key] = slot
			}
		}
		for key, to := range r.fresh {
			if slot, ok := f.Slots[key]; ok {
				slot.For = to
				f.Slots[key] = slot
			}
		}
		for key := range lost {
			if slot, ok := f.Slots[key]; ok {
				slot.Sum = "" // its paths stay: the phone may hold that copy
				f.Slots[key] = slot
			}
		}
		for _, h := range r.taken {
			delete(f.Bodies, h) // every slot naming it is lost: it was missing
		}
		for _, t := range r.targets {
			if t.landed {
				f.Slots[t.key] = r.rec.Slots[t.key]
			}
		}
		for key, slot := range f.Slots {
			if r.want[key] == wantGone {
				continue // its month ran out, or it stays only until an index leaves it out
			}
			if owes := r.owes(key) != ""; owes == slot.Owed.IsZero() {
				slot.Owed = time.Time{}
				if owes {
					// Unsent are kept for the slot's next copy, and one that owes a revocation
					// has none, so the next index leaves out those no other slot names.
					slot.Owed = r.now
					slot.Bodies = slices.DeleteFunc(slices.Clone(slot.Bodies), func(h string) bool { return slices.Contains(slot.Unsent, h) })
					slot.Unsent = nil
				}
				f.Slots[key] = slot
			}
			// A wake owed for the revocation the slot holds goes no more once it owes another,
			// as a removal's once the guest is back: the next lands with its own.
			if owes := r.owes(key); slot.Wake != nil && owes != "" && owes != slot.Kind {
				slot.Wake = nil
				f.Slots[key] = slot
			}
		}
		if !r.deferred {
			forgetUnnamed(f)
		}
	})
	if err != nil {
		log.Printf("Pilot Light: saving the mailbox's ledger: %v", err)
	}
	for key, w := range r.want {
		if w == wantGone && !r.unindexed {
			delete(r.d.pilot.box.paced, key) // a starter's: its next is another person's
			delete(r.d.pilot.box.built, key)
		}
	}
}

// wake asks the relay to wake the phones owed a revocation's wake, which carries the
// record so a phone with no network can act on it, and those whose copy changed and still
// reach the app, so they fetch it. A phone is asked at most once a round, revocations
// first, since any wake has it look at its whole mailbox, and twice an hour, past which
// the relay would hold the wake back while counting it against the day's. Revocations'
// wakes go in a request of their own, ahead of the copies', since the relay lets one whose
// every device carries a record in on the room it keeps for revocations. A copy's wakes
// go twice an hour to its tailnet device too, whatever keys, addresses or apps it
// registers, so one that keeps changing them can't spend the purchase's wakes. A copy's
// wake the relay doesn't send is lost: the phone looks at its next opening. A
// revocation's is owed until the relay sends it, finds the address gone, finds its grant
// not allowed or fails for good.
func (r *boxRound) wake(ctx context.Context, conn string) {
	p, box := r.d.pilot, r.d.pilot.box
	var copied []*boxTarget
	for _, t := range r.targets {
		if t.landed && t.changed && wakeOf(t.to) != nil && r.stillReaches(t) {
			copied = append(copied, t)
		}
	}
	var devices []push.Device
	var owed []string           // the slot each device's wake is owed for, "" for a copy's
	done := map[string]string{} // owed wakes that went or never will, by slot, with their record
	at := p.wake.bootNow()      // when the wakes go, which may be well into the round
	ask := func(dev push.Device, slot, phone string) {
		id := dev.To.ID()
		if phone != "" {
			phone = "device:" + phone
		}
		if slices.ContainsFunc(devices, func(d push.Device) bool { return d.To.ID() == id }) || len(box.asked[id]) >= 2 || phone != "" && len(box.asked[phone]) >= 2 {
			return
		}
		devices, owed = append(devices, dev), append(owed, slot)
		box.asked[id] = append(box.asked[id], at)
		if phone != "" {
			box.asked[phone] = append(box.asked[phone], at)
		}
	}
	rec := box.ledger.Read()
	box.mu.Lock()
	for id, asked := range box.asked {
		if asked = slices.DeleteFunc(asked, func(t time.Duration) bool { return at-t >= time.Hour }); len(asked) > 0 {
			box.asked[id] = asked
		} else {
			delete(box.asked, id)
		}
	}
	for _, key := range slices.Sorted(maps.Keys(rec.Slots)) {
		switch w := rec.Slots[key].Wake; {
		case w != nil && !push.ValidGrant(w.Grant):
			done[key] = w.Record // never goes, as on gone
		case w != nil:
			ask(*w, key, "")
		}
	}
	for _, t := range copied {
		ask(push.Device{To: *wakeOf(t.to), Grant: t.to.Grant}, "", t.to.Device)
	}
	box.mu.Unlock()
	if len(devices) == 0 && len(done) == 0 {
		return
	}
	k := slices.Index(owed, "") // the owed come first
	if k < 0 {
		k = len(devices)
	}
	results, err := p.relay.Wake(ctx, r.proof, conn, devices[:k])
	if err == nil && k < len(devices) {
		var copies []push.Result
		copies, err = p.relay.Wake(ctx, r.proof, conn, devices[k:])
		results = append(results, copies...)
	}
	sent := make([]push.Outgoing, len(devices))
	for i, res := range results {
		sent[i] = push.Outgoing{To: devices[i].To, Grant: devices[i].Grant}
		switch {
		case owed[i] == "":
		case res.Status == push.StatusPaced:
			// Held back for the hour: the next try waits it out.
			box.mu.Lock()
			box.asked[devices[i].To.ID()] = []time.Duration{at, at}
			box.mu.Unlock()
		case res.Status == push.StatusFailed && res.Passing:
			r.undone = true
		default:
			done[owed[i]] = devices[i].Record
		}
	}
	if err := p.reg.Refused(sent, results); err != nil {
		log.Printf("Pilot Light: forgetting the addresses of phones that no longer take wakes: %v", err)
	}
	if err != nil {
		log.Printf("Pilot Light: waking phones for their new copies: %v", err)
	}
	// The owed wakes the relay didn't answer: dropped if it refused the request for good
	// (a 402 aside, which a renewal ends), else tried again after mailboxRetry.
	var e *push.Error
	lasting := refusedForGood(err) && !(errors.As(err, &e) && e.Code == push.CodeNotSubscribed)
	for i := len(results); i < len(devices); i++ {
		switch {
		case owed[i] == "":
		case lasting:
			done[owed[i]] = devices[i].Record
		default:
			r.undone = true
		}
	}
	if len(done) > 0 {
		err := box.ledger.Edit(func(f *mailbox.Record) {
			for key, record := range done {
				if slot, ok := f.Slots[key]; ok && slot.Wake != nil && slot.Wake.Record == record {
					slot.Wake = nil
					f.Slots[key] = slot
				}
			}
		})
		if err != nil {
			log.Printf("Pilot Light: saving the mailbox's ledger: %v", err)
		}
	}
}

// failed notes a round the relay didn't answer, or answered for this computer rather than
// for an object. No answer, the relay's own failure, or a refused purchase (under which
// pilot.hold asks nothing) wait mailboxRetry, as anything undone does. A rate limit,
// whatever it answered, pauses copies and starters under this proof for its Retry-After,
// and revocations go on, but for a revocation's own (see send). Any other refusal holds
// every round under this proof for an hour. The hold is in the relay's time: a
// Retry-After counts to the end of one of the relay's limits by its clock, its daily
// cap's to its 00:00, as a held copy's pace does (see hold).
func (r *boxRound) failed(what string, err error) {
	log.Printf("Pilot Light: %s: %v", what, err)
	box, relayNow := r.d.pilot.box, r.d.pilot.relayTime(r.now)
	var e *push.Error
	switch {
	case !errors.As(err, &e) || e.Status >= 500 || e.Code == push.CodeNotSubscribed:
		r.undone = true
	case e.Status == http.StatusTooManyRequests:
		box.mu.Lock()
		box.hold, box.holdCode, box.holdFor, box.copyOnly, box.revoked = relayNow.Add(max(e.RetryAfter, time.Minute)), refusalCode(e), r.proof, true, false
		box.mu.Unlock()
	default:
		box.mu.Lock()
		box.hold, box.holdCode, box.holdFor, box.copyOnly = relayNow.Add(time.Hour), refusalCode(e), r.proof, false
		box.mu.Unlock()
	}
}

// rateLimited is whether the relay answered err as a 429.
func rateLimited(err error) bool {
	var e *push.Error
	return errors.As(err, &e) && e.Status == http.StatusTooManyRequests
}

// build makes the job's copy, each build within buildWait. A starter is built as the
// person invited, after the owner's copy it's matched against, which it builds only when
// the round has none: a second build of the owner's would leave the owner's job naming
// bodies the store no longer keeps. It's matched against even as a dead end, which no
// phone is sent: the starter is checked for one itself (see starter).
func (r *boxRound) build(ctx context.Context, j *job) {
	n, owner := j.n, j.n.ownerLogin()
	// once builds a person's copy, and is where every such build is judged: one whose start
	// page doesn't land on a page on the host that a copy keeps is a dead end, which found no
	// copy as copies.ErrNoCopy does, its manifest kept for a starter to match against.
	once := func(userID string) (*copies.Manifest, error) {
		c, ok := r.d.memberCaller(n, userID)
		if !ok {
			return nil, errors.New("no such member")
		}
		ctx, cancel := context.WithTimeout(ctx, buildWait)
		defer cancel()
		man, err := n.copies.Build(ctx, userID, j.host, n.whoami(c), n.replayAs(c))
		if err == nil && !copies.LandsInCopy(man.Entries, j.host) {
			err = copies.ErrNoCopy
		}
		return man, err
	}
	if j.inv == nil {
		if j.man, j.err = once(j.userID); j.err != nil {
			j.man = nil // with no copy, the phone's last copy goes
		}
		return
	}
	if j.owner == nil {
		owned, err := once(owner)
		if j.owner = owned; owned == nil {
			j.err = err
			return
		}
	}
	// The person invited is asked only for the owner's paths without a query that the
	// app's answers to them lead to (see starterPaths): asking for the rest as them would
	// tell the app the owner's searches and uploads under their name. The start page
	// first, then what it names, and so on, starting from the paths the last build
	// reached.
	used, opened := n.copies.Requests(owner)
	var offered []copies.Request
	for _, req := range used {
		if !strings.Contains(req.Path, "?") {
			offered = append(offered, copies.Request{Path: req.Path, Accept: req.Accept, Seen: req.Seen, Answered: req.Answered, Opened: req.Opened})
		}
	}
	asked := map[string]bool{"/": true}
	last, _ := n.copies.Requests(j.userID)
	for _, req := range last {
		asked[req.Path] = true
	}
	c := caller{Role: RoleGuest, Guest: &Guest{Person: j.inv.Person, Name: j.inv.To, App: n.App().Slug}}
	for range maxStarterDepth {
		n.copies.SetRequests(j.userID, slices.DeleteFunc(slices.Clone(offered), func(req copies.Request) bool { return !asked[req.Path] }), opened)
		ctx, cancel := context.WithTimeout(ctx, buildWait)
		j.man, j.err = n.copies.Build(ctx, j.userID, j.host, n.whoami(c), n.replayAs(c))
		cancel()
		if j.err != nil {
			return
		}
		_, leads := starterPaths(j)
		grew := false
		for _, req := range offered {
			if !asked[req.Path] && leads(req.Path) {
				asked[req.Path], grew = true, true
			}
		}
		// What no answer leads to any more isn't asked for next time.
		for path := range asked {
			if path != "/" && !leads(path) {
				delete(asked, path)
			}
		}
		if !grew {
			n.copies.SetRequests(j.userID, slices.DeleteFunc(slices.Clone(offered), func(req copies.Request) bool { return !asked[req.Path] }), opened)
			return
		}
	}
}

// entries are a copy's entries, each with its body's object and key: the ledger's, or new.
func (r *boxRound) entries(man *copies.Manifest, store *copies.Store, userID string) []mailbox.Entry {
	out := make([]mailbox.Entry, 0, len(man.Entries))
	for _, e := range man.Entries {
		chunk, ok := r.rec.Bodies[e.Body]
		if !ok {
			chunk = mailbox.Chunk{Name: mailbox.NewName(), Key: base64.StdEncoding.EncodeToString(mailbox.NewKey()), Size: e.Size}
			r.rec.Bodies[e.Body] = chunk
		}
		if _, ok := r.sources[e.Body]; !ok {
			r.sources[e.Body] = bodySource{store, userID}
		}
		out = append(out, mailbox.Entry{Entry: e, Chunk: chunk.Name, Key: chunk.Key})
	}
	return out
}

// maxAge is how many seconds phones may keep a copy or starter of the app, which its
// manifest carries: its Keep Warm limit as the round's config has it, the default for an
// app it doesn't list. Its sum covers it, so a change sends every slot's copy again.
func (r *boxRound) maxAge(slug string) int64 {
	app, _ := r.cfg.Find(slug)
	return app.maxAge()
}

// copyTargets are the job's person's copy man for the slots keys.
func (r *boxRound) copyTargets(app string, j *job, man *copies.Manifest, keys []string) (objs []*boxTarget) {
	for _, key := range keys {
		reg := j.reg(key)
		objs = append(objs, &boxTarget{key: key, app: app, job: j, as: j.as, to: recipient(reg.Registration),
			man: mailbox.Manifest{Version: 1, Kind: mailbox.KindCopy, Host: j.host, Made: man.Made, MaxAge: r.maxAge(app), Whoami: man.Whoami,
				Entries: r.entries(man, j.n.copies, j.userID)},
			seal: func(plain []byte) ([]byte, error) { return seal.SealManifest(reg.key, plain) }})
	}
	return objs
}

// starter is a built starter copy: the start page, where it redirects, and the owner's
// paths without a query that aren't pages, answer the person invited exactly as they
// answer the owner, and are named in a body the starter keeps (the start page, or a
// script or data it names, and so on). A path that answers everyone alike may still be
// the owner's own, such as a search in a path segment or an upload's unguessable URL, so
// only one the app's own answers to the person invited lead to goes. The owner's
// searches and personal pages never reach someone invited, nor the path of any page the
// owner opened, since an app may answer every path with its one page. One without its
// start page goes.
func (r *boxRound) starter(j *job) *boxTarget {
	signer, err := r.d.pilot.signer()
	if j.man == nil || err != nil {
		return nil
	}
	keep, _ := starterPaths(j)
	same := *j.man
	same.Entries = slices.DeleteFunc(slices.Clone(j.man.Entries), func(e copies.Entry) bool { return !keep[e.Path] })
	if !slices.ContainsFunc(same.Entries, func(e copies.Entry) bool { return e.Path == "/" }) || !copies.LandsInCopy(same.Entries, j.host) {
		return nil
	}
	hold := r.rec.Slots[j.key].Hold
	if hold.IsZero() {
		hold = starterHold(*j.inv, r.d.pilot.relayTime(r.now))
	}
	slug := j.n.App().Slug
	t := emptyStarter(j.key, slug, j.host, *j.inv, hold, signer)
	t.as, t.job = j.as, j
	t.man.Made, t.man.MaxAge, t.man.Whoami, t.man.Entries = j.man.Made, r.maxAge(slug), j.man.Whoami, r.entries(&same, j.n.copies, j.userID)
	return t
}

// emptyStarter is a starter for the invite with no entries, which a phone opens as none:
// it holds the name at key for the connector until hold (see holdName and reserveStarter).
// It carries no maxAge, since a phone keeps nothing of it, so a change of the app's limit
// leaves the held names as they are.
func emptyStarter(key, app, host string, inv Invite, hold mailbox.RelayTime, signer ed25519.PrivateKey) *boxTarget {
	hash, _ := hex.DecodeString(inv.KeyHash) // starterKey checked it
	_, sealKey := seal.Starter([32]byte(hash), host)
	expires := inv.Expires.Add(claimGrace).UTC()
	return &boxTarget{key: key, app: app, expires: hold,
		man: mailbox.Manifest{Version: 1, Kind: mailbox.KindStarter, Host: host, Expires: &expires, Invite: inv.ID,
			Whoami: json.RawMessage("null"), Entries: []mailbox.Entry{}},
		seal: func(plain []byte) ([]byte, error) { return seal.SealStarter(sealKey, signer, plain) }}
}

// starterHold is until when an invite's starter name is held, taken at relayNow in the
// relay's time: starterHeld past its end, which is its key's expiry as Tailscale's servers
// gave it (see mintInvite), or within the relay's longest expiry.
func starterHold(inv Invite, relayNow mailbox.RelayTime) mailbox.RelayTime {
	hold := mailbox.TailscaleTime(inv.Expires).Add(starterHeld)
	if most := relayNow.Add(starterDays - time.Hour); most.Before(hold) {
		hold = most
	}
	return hold.UTC()
}

// reserveStarter takes the invite's starter name at host on the relay for this connector,
// with an empty starter, before its link exists, and reports whether the relay holds it
// within reserveTimeout: only then may the link carry its sign. Its slot is written ahead
// under box.naming, so a round's index names it or was applied before its PUT, and is
// dropped if the PUT fails.
func (d *daemon) reserveStarter(inv Invite, app App, host string, signer ed25519.PrivateKey) bool {
	p, box := d.pilot, d.pilot.box
	key := starterKey(inv, host)
	proof, refused := p.current()
	if key == "" || host == "" || proof == "" || refused {
		return false
	}
	ctx, cancel := context.WithTimeout(context.Background(), reserveTimeout)
	defer cancel()
	box.mu.Lock()
	heard := box.heard
	box.mu.Unlock()
	if !heard {
		p.relay.Send(ctx, proof, p.connectorID(), nil) // its answer dates the relay's clock, which sets the hold
	}
	now := p.now().Round(0)
	relayNow := p.relayTime(now)
	if until, _, _, _ := box.held(relayNow, proof); !until.IsZero() || box.copies(relayNow, proof) == copiesWaiting {
		return false
	}
	hold := starterHold(inv, relayNow)
	t := emptyStarter(key, app.Slug, host, inv, hold, signer)
	box.naming.Lock()
	err := box.ledger.Commit(func(f *mailbox.Record) {
		f.Slots[key] = mailbox.Slot{App: app.Slug, Host: host, Kind: mailbox.KindStarter, Sent: now, Hold: hold}
		if rb := f.Rebuilding; rb != nil {
			rb.Slots[key] = true
		}
	})
	box.naming.Unlock()
	if err != nil {
		log.Printf("[%s] Pilot Light: the mailbox's ledger can't be saved, so the invite's link carries no sign: %v", app.Slug, err)
		return false
	}
	man := t.man
	man.Seq, man.Made = now.UnixMilli(), now.UTC().Truncate(time.Second)
	plain, err := push.Marshal(man)
	var object []byte
	if err == nil {
		object, err = t.seal(plain)
	}
	if err == nil {
		_, name, _ := strings.Cut(key, "/")
		err = (&boxRound{d: d, proof: proof}).store(ctx, p.connectorID(), push.BoxStarter, name, object, 0, hold, notACopy, nil)
	}
	if saved := box.ledger.Edit(func(f *mailbox.Record) {
		slot, ok := f.Slots[key]
		switch {
		case !ok:
		case err == nil:
			slot.Sum = t.sum()
			f.Slots[key] = slot
		default:
			delete(f.Slots, key)
			if rb := f.Rebuilding; rb != nil {
				delete(rb.Slots, key)
			}
		}
	}); saved != nil {
		log.Printf("Pilot Light: saving the mailbox's ledger: %v", saved)
	}
	if err != nil {
		log.Printf("[%s] Pilot Light: the relay didn't take the invite's starter name, so its link carries no sign: %v", app.Slug, err)
		return false
	}
	return true
}

// maxHops is how many redirects of the start page starterPaths follows.
const maxHops = 5

// starterPaths are the paths of a starter's built copy it keeps: the start page, where
// it redirects hop by hop, query and all, and, taken from there, each answer that isn't
// a page, answers the person invited exactly as it answers the owner, and is named in a
// body already kept. leads reports whether a path is a redirect of the start page or
// named in a kept body (see names), whatever it answers. A body's relative names resolve
// against its own path, and for a script or its data also against the page a browser
// shows, where its fetches resolve. A <base href> isn't followed.
func starterPaths(j *job) (keep map[string]bool, leads func(path string) bool) {
	keep = map[string]bool{"/": true}
	at, page := &url.URL{Scheme: "https", Host: j.host, Path: "/"}, "/"
	for range maxHops {
		i := slices.IndexFunc(j.man.Entries, func(e copies.Entry) bool { return e.Path == at.RequestURI() })
		if i < 0 {
			break
		}
		u, err := url.Parse(j.man.Entries[i].Headers["Location"])
		if err != nil || u.Path == "" {
			break
		}
		at = at.ResolveReference(u) // copies.Unkept lets only one on j.host into a copy
		page = at.EscapedPath()
		keep[at.RequestURI()] = true // as copies records a path, query included
	}
	start := maps.Clone(keep)
	type kept struct {
		body  string
		bases []string
	}
	var bodies []kept
	read := func(e copies.Entry) {
		if file, ok := j.n.copies.Body(j.userID, e.Body); ok {
			if body, err := os.ReadFile(file); err == nil {
				bases := []string{e.Path}
				if t, _, _ := mime.ParseMediaType(e.Headers["Content-Type"]); slices.Contains(jsTypes, t) || t != "application/manifest+json" && strings.HasSuffix(t, "json") {
					bases = append(bases, page)
				}
				bodies = append(bodies, kept{string(body), bases})
			}
		}
	}
	for _, e := range j.man.Entries {
		if start[e.Path] {
			read(e)
		}
	}
	leads = func(path string) bool {
		return start[path] || slices.ContainsFunc(bodies, func(b kept) bool { return names(b.body, b.bases, path) })
	}
	for grew := true; grew; {
		grew = false
		for _, e := range j.man.Entries {
			if keep[e.Path] || isPage(e) || !leads(e.Path) || j.owner == nil || !slices.ContainsFunc(j.owner.Entries, func(o copies.Entry) bool {
				return o.Path == e.Path && o.Status == e.Status && o.Body == e.Body && maps.Equal(o.Headers, e.Headers)
			}) {
				continue
			}
			keep[e.Path], grew = true, true
			read(e)
		}
	}
	return keep, leads
}

// names reports whether body names path whole (see namesPath), written absolute or
// relative to one of bases: from the base's directory, "../" for each of its segments
// path doesn't share, then the rest of path, after "./" or alone when it holds a "." or
// "/" and doesn't start with one (a bare word names nothing), each as written or as a
// browser leaves it raw (see browserForm), as in "my logo.png". A name counts wherever
// it stands, in prose or another URL's query too: what it admits answers the person
// invited exactly as it answers the owner and isn't a page.
func names(body string, bases []string, path string) bool {
	seg := path[strings.LastIndexByte(path, '/')+1:]
	// Every spelling holds "/"+seg except a bare rel that is seg itself, a path in a base's
	// own directory; without "/"+seg in body only that one can match.
	slash := "/" + seg
	spelledSlash := strings.Contains(body, slash) || strings.Contains(body, browserForm(slash))
	spelled := func(s string) bool {
		u := browserForm(s)
		return namesPath(body, s) || u != s && namesPath(body, u)
	}
	if spelledSlash && spelled(path) {
		return true
	}
	for _, base := range bases {
		dir, common := base[:strings.LastIndexByte(base, '/')+1], 0
		for i := 0; i < len(dir) && i < len(path) && dir[i] == path[i]; i++ {
			if dir[i] == '/' {
				common = i + 1
			}
		}
		rel := strings.Repeat("../", strings.Count(dir[common:], "/")) + path[common:]
		if spelledSlash && spelled("./"+rel) || (spelledSlash || rel == seg) && strings.ContainsAny(rel, "./") && !strings.HasPrefix(rel, "/") && spelled(rel) {
			return true
		}
	}
	return false
}

// browserForm is s as a browser leaves it raw in a path: a space inside it and any byte
// of 0x80 or more, undone from their escapes. Any other escape stays: decoded, a slash,
// query, fragment, percent, backslash or quote is another path or a delimiter.
func browserForm(s string) string {
	if !strings.Contains(s, "%") {
		return s
	}
	var out strings.Builder
	for i := 0; i < len(s); i++ {
		if s[i] == '%' && i+3 <= len(s) {
			if c, err := strconv.ParseUint(s[i+1:i+3], 16, 8); err == nil && (c >= 0x80 || c == ' ' && i > 0 && i+3 < len(s)) {
				out.WriteByte(byte(c))
				i += 2
				continue
			}
		}
		out.WriteByte(s[i])
	}
	return out.String()
}

// namesPath reports whether body names path whole, as in src="/app.js" or
// fetch('/data.json?x=1'), and not as part of a longer path.
func namesPath(body, path string) bool {
	pathByte := func(c byte) bool {
		return 'a' <= c && c <= 'z' || 'A' <= c && c <= 'Z' || '0' <= c && c <= '9' || strings.IndexByte("-._~%/+", c) >= 0
	}
	for i := 0; ; {
		at := strings.Index(body[i:], path)
		if at < 0 {
			return false
		}
		at += i
		end := at + len(path)
		if (at == 0 || !pathByte(body[at-1])) && (end == len(body) || !pathByte(body[end])) {
			return true
		}
		i = at + 1
	}
}

// jsTypes are the JavaScript MIME type essences a browser runs a script as (WHATWG MIME
// Sniffing).
var jsTypes = []string{"application/ecmascript", "application/javascript", "application/x-ecmascript", "application/x-javascript", "text/ecmascript", "text/javascript", "text/javascript1.0", "text/javascript1.1", "text/javascript1.2", "text/javascript1.3", "text/javascript1.4", "text/javascript1.5", "text/jscript", "text/livescript", "text/x-ecmascript", "text/x-javascript"}

// isPage is an answer a browser shows as a page, or may: HTML, or of no declared type.
func isPage(e copies.Entry) bool {
	t, _, err := mime.ParseMediaType(e.Headers["Content-Type"])
	return err != nil || t == "text/html" || t == "application/xhtml+xml"
}

// starterMember is the pseudo-person an invite's starter copy is kept for.
func starterMember(inviteID string) string { return "invite:" + inviteID }

func starterKey(inv Invite, host string) string {
	hash, err := hex.DecodeString(inv.KeyHash)
	if err != nil || len(hash) != sha256.Size {
		return ""
	}
	name, _ := seal.Starter([32]byte(hash), host)
	return push.BoxStarter + "/" + name
}

// objectRefused is the relay's refusal of one object rather than of this computer: one
// it can't take, too large, or another connector's (a leaked invite link can take a
// starter's name).
func objectRefused(err error) bool {
	var e *push.Error
	return errors.As(err, &e) && (e.Status == http.StatusBadRequest || e.Code == push.CodeTooLarge || e.Code == push.CodeNotYours)
}

// boxRefused is a write the box refused, which may have spent one of the day's writes:
// charged, or refused busy or stale, which the relay gives back only when it refused it
// before any put to R2, and while the purchase's refunds for the day last (relay
// src/index.ts, store, and src/purchase.ts, refundWrite). A busy from the put stays charged,
// and the answer doesn't tell the two apart.
func boxRefused(err error) bool {
	switch relayCode(err) {
	case push.CodeStale, push.CodeBusy, push.CodeOverQuota, push.CodeNotYours:
		return true
	}
	return false
}

// charged is a write the box refused after the relay counted it against the day's writes
// for good, so the writes left fall by it.
func charged(err error) bool {
	switch relayCode(err) {
	case push.CodeOverQuota, push.CodeNotYours:
		return true
	}
	return false
}

// errRoundCap is a request the round's cap stopped before it started (see capped).
var errRoundCap = errors.New("the round passed its cap")

// capped is whether roundTimeout has passed on the boot clock since the round began: from
// then it starts only what store lets past the cap, and a request that started finishes. A
// write outside a round (see settles) has no cap.
func (r *boxRound) capped() bool {
	return r.settles && r.d.pilot.wake.bootNow()-r.boot >= roundTimeout
}

// relayCode is the code of the relay's answer err, or "" for none.
func relayCode(err error) string {
	if e := new(push.Error); errors.As(err, &e) {
		return e.Code
	}
	return ""
}

func set(names []string) map[string]bool {
	out := map[string]bool{}
	for _, n := range names {
		out[n] = true
	}
	return out
}

// memberCaller is who a member's copy is built as, from the records: the owner, while
// they're the computer's one owner, or an active guest of the app. The owner's is built
// as userID, the tailnet login their phone registered as, which the configured owner may
// match only regardless of case, so the copy's whoami says exactly what the live one
// does.
func (d *daemon) memberCaller(n *appNode, userID string) (caller, bool) {
	app := n.App()
	if strings.HasPrefix(userID, "guest:") {
		d.sh.mu.Lock()
		defer d.sh.mu.Unlock()
		for _, g := range d.sh.st.Guests {
			if g.Active() && g.App == app.Slug && g.UserID() == userID {
				return caller{Identity: Identity{Tagged: true, DeviceID: g.DeviceID, DeviceName: g.DeviceName}, Role: RoleGuest, Guest: &g}, true
			}
		}
		return caller{}, false
	}
	owner := n.ownerLogin()
	if owner == "" || !sameUser(userID, owner) || !d.oneOwner().is(userID) {
		return caller{}, false
	}
	n.mu.Lock()
	name := ""
	if sameUser(n.owner, owner) {
		name = n.ownerName
	}
	n.mu.Unlock()
	if name == "" {
		d.sh.mu.Lock()
		name = d.sh.st.OwnerName // as live requests carry it (see noteOwnerName)
		d.sh.mu.Unlock()
		if sameUser(name, owner) {
			name = "" // Tailscale has no display name for them
		}
	}
	return caller{Identity: Identity{Login: userID, Name: name}, Role: RoleOwner}, true
}
