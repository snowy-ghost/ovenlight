package main

import (
	"cmp"
	"context"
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
	"slices"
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
// mailbox's ledger. A round builds each copy that could go, sends the relay the full
// list of objects, uploads what the relay lacks and what changed, then wakes the phones
// whose copy changed.
const (
	// mailboxBackstop is the longest between rounds.
	mailboxBackstop = 6 * time.Hour
	// mailboxAfterWrite is how soon a round runs after a burst of writes through an app
	// begins, and how long the app must then be quiet for a copy sent within the pace to
	// go again early. The connector has no sleep hook, so an edit has to go before a lid
	// closed soon after it: a minute is soon, and long enough for a burst to end.
	mailboxAfterWrite = time.Minute
	// mailboxPace is how often a person's changed copy is sent at most.
	mailboxPace = 15 * time.Minute
	// mailboxRefresh is how old a copy sent unchanged may get before it's sent again,
	// so a phone doesn't count a current copy as old.
	mailboxRefresh = 12 * time.Hour
	// mailboxRetry is the wait before trying again what a round couldn't do: save the
	// ledger, reach the relay, doubled at each round in a row it doesn't answer in full,
	// up to mailboxRetryMax, upload a body it didn't answer, doubled likewise at each try,
	// upload an object whose name the relay held busy or that the round had no time left
	// for, or, within the hour after a write, a poke or a registration, build or upload an
	// app's copies.
	mailboxRetry = 5 * time.Minute
	// mailboxRetryMax is the longest wait after rounds, or tries of a body, the relay
	// didn't answer, so what waits it out, as a new phone's first copy, goes soon after a
	// long outage ends.
	mailboxRetryMax = 30 * time.Minute
	// maxBoxApp is the most of one app's bodies the mailbox holds: an app past it is
	// left out, and status says so.
	maxBoxApp = 64 << 20
	// wakeTimeout is how long the wake has, after the round, however much it had left.
	wakeTimeout = 30 * time.Second
)

// A round has roundTimeout. It builds copies for planTimeout, half of it, and the index
// and uploads have the rest. It waits buildWait at most for one build, though
// copies.Store gives up on a build after half that.
var (
	roundTimeout = 10 * time.Minute
	planTimeout  = roundTimeout / 2
	buildWait    = time.Minute
)

// maxBoxObjects is the most objects the relay holds for a connector, and so the most one
// index names: the apps whose copies would take a round past it are left out, as one past
// maxBoxApp is.
var maxBoxObjects = 155_000

// maxStarterDepth is how many builds a starter takes at most in a round, each asking for
// what the last one's answers named: the start page, its script, the data the script
// loads, and one to see nothing more is named. Once the paths settle, a round takes one.
const maxStarterDepth = 4

// mailboxState is the loop's.
type mailboxState struct {
	ledger *mailbox.Ledger
	poke   chan struct{}
	tried  map[string]time.Time // the loop's own: when a round last built each job, by its key
	landed map[string]time.Time // the loop's own: when a round last found the relay holding a copy or starter as built, by slot (see unchanged)
	saveAt time.Time            // the loop's own: when the ledger's save that failed goes again (see edit)

	mu       sync.Mutex
	due      time.Time     // the next round, at the latest, on the wall clock
	hold     time.Time     // no round before this: the relay asked for a pause or refused the connector
	holdCode string        // the relay's code for the hold (see refusalCode)
	holdFor  string        // the proof the relay refused, for a hold from a refusal (see holdsLocked)
	seen     time.Time     // the wall clock as last read (see setBack)
	silent   time.Duration // the wait after the last round, while rounds in a row got no full answer (see unanswered)
	quiet    time.Time     // no round before this, the end of that wait, but for a poke (see pokeMailbox)
	tooLarge map[string]bool
	refused  map[string]refusal     // by object
	wrote    map[string]time.Time   // each app's last write through it
	poked    time.Time              // the last poke
	joined   map[string]time.Time   // each app's last registration change (see registered)
	pokes    int                    // pokeMailbox's calls (see failed)
	asked    map[string][]time.Time // the wakes asked in the last hour, by address ID, and a copy's by device too ("device:" ID)
	copied   map[string]time.Time   // the copies sent within the pace, by app and device (see rekeyed)
}

func openMailbox(stateDir string) (*mailboxState, error) {
	l, err := mailbox.OpenLedger(filepath.Join(stateDir, "mailbox.json"))
	if err != nil {
		return nil, err
	}
	return &mailboxState{ledger: l, poke: make(chan struct{}, 1), tooLarge: map[string]bool{}, refused: map[string]refusal{}, wrote: map[string]time.Time{}, asked: map[string][]time.Time{}, tried: map[string]time.Time{},
		landed: map[string]time.Time{}, copied: map[string]time.Time{}, joined: map[string]time.Time{}}, nil
}

// pokeMailbox asks for a round now: something a copy depends on changed. What pokes comes
// at a person's pace (an owner's change, a claim, a node's first name, a purchase handed
// on), so a poke also ends the wait after rounds the relay didn't answer, which writes and
// registrations wait out: a removal or a new invite's starter goes as soon as the relay
// answers again. The wait's length stays, so a round it doesn't answer waits longer still.
// It ends the hold after a full box too, which they also wait out: a removal takes no
// room, and what the owner changed may have freed some.
func (p *pilot) pokeMailbox() {
	if p == nil || p.box == nil {
		return
	}
	now := p.now()
	p.box.mu.Lock()
	p.box.poked = now
	if p.box.quiet.After(now) {
		p.box.quiet = now
	}
	p.box.pokes++
	if p.box.holdCode == push.CodeOverQuota {
		p.box.hold = time.Time{}
	}
	p.box.mu.Unlock()
	select {
	case p.box.poke <- struct{}{}:
	default:
	}
}

// registered asks for a round mailboxAfterWrite from now, unless one is due sooner, after
// a phone's registration for the app changed: a burst of them, as from a phone that keeps
// changing its own, shares one round. It's no poke: a registration changes who gets the
// app's copies, not what they hold, so it builds no unchanged copy again (see unchanged),
// and a phone that keeps changing its own costs the relay an index a minute at most. It
// brings retries for the hour after (see retry), as a poke does.
func (p *pilot) registered(slug string) {
	if p == nil || p.box == nil {
		return
	}
	now := p.now()
	p.box.mu.Lock()
	p.box.joined[slug] = now
	p.box.mu.Unlock()
	p.box.dueBy(now.Round(0).Add(mailboxAfterWrite))
}

// pokeMailboxSoon asks for a round mailboxAfterWrite from now, after a write through the
// app, unless one is due sooner: a burst's writes share the round mailboxAfterWrite after
// its first, which brings another once the app has been quiet as long (see early).
func (p *pilot) pokeMailboxSoon(slug string) {
	if p == nil || p.box == nil {
		return
	}
	now := p.now()
	p.box.mu.Lock()
	p.box.wrote[slug] = now
	p.box.mu.Unlock()
	p.box.dueBy(now.Round(0).Add(mailboxAfterWrite))
}

// nextRound is when the next round is due at the latest, read at now.
func (b *mailboxState) nextRound(now time.Time) time.Time {
	b.mu.Lock()
	defer b.mu.Unlock()
	b.setBack(now)
	return b.due
}

// setBack moves due, hold and quiet back as far as the wall clock went back since it was
// last read, so none waits out the jump as well, and takes each time it noted after now
// as now, so nothing paced by them waits it out either. b.mu is held.
func (b *mailboxState) setBack(now time.Time) {
	if back := b.seen.Sub(now); back > 0 {
		b.due, b.hold, b.quiet = b.due.Add(-back), b.hold.Add(-back), b.quiet.Add(-back)
		asOf := func(at time.Time) time.Time {
			if at.After(now) {
				return now
			}
			return at
		}
		b.poked = asOf(b.poked)
		for key, at := range b.wrote {
			b.wrote[key] = asOf(at)
		}
		for key, at := range b.joined {
			b.joined[key] = asOf(at)
		}
		for key, at := range b.copied {
			b.copied[key] = asOf(at)
		}
		for key, f := range b.refused {
			f.at = asOf(f.at)
			b.refused[key] = f
		}
		for _, asked := range b.asked {
			for i, at := range asked {
				asked[i] = asOf(at)
			}
		}
	}
	b.seen = now
}

// paceEnd brings a round when the pace of the app's copy sent, or refused, at sent ends,
// if it may have changed since its round began: the app was written to, or the mailbox
// poked. A copy that changes at every build on its own, as with a nonce, waits for one of
// those or the backstop.
func (b *mailboxState) paceEnd(app string, sent time.Time) {
	b.mu.Lock()
	since := !b.wrote[app].Before(sent) || !b.poked.Before(sent)
	b.mu.Unlock()
	if since {
		b.dueBy(sent.Add(mailboxPace))
	}
}

// slotPaceEnd is paceEnd for the slot as last sent. After an off record the round comes
// whatever came since: its person keeps copies again, as after a move whose new copy
// didn't land in the move's round, and nothing else would send theirs.
func (b *mailboxState) slotPaceEnd(slot mailbox.Slot) {
	if slot.Kind == mailbox.KindOff {
		b.dueBy(slot.Sent.Add(mailboxPace))
		return
	}
	b.paceEnd(slot.App, slot.Sent)
}

// dueBy brings the next round forward to at, if it's sooner.
func (b *mailboxState) dueBy(at time.Time) {
	b.mu.Lock()
	defer b.mu.Unlock()
	if at.Before(b.due) {
		b.due = at
	}
}

// held is until when no round goes under proof, as the relay asked or refused this
// computer, and the relay's code for it, or nothing while none is held.
func (b *mailboxState) held(now time.Time, proof string) (until time.Time, code string) {
	b.mu.Lock()
	defer b.mu.Unlock()
	if b.holdsLocked(now, proof) {
		return b.hold, b.holdCode
	}
	return time.Time{}, ""
}

// holdsLocked is whether the hold keeps a round under proof back. One from a refusal
// holds back only the proof the relay refused, so under a newer one, as an answer or a
// phone hands on, a round goes at once. b.mu is held.
func (b *mailboxState) holdsLocked(now time.Time, proof string) bool {
	return now.Before(b.hold) && (b.holdFor == "" || b.holdFor == proof)
}

// tooLargeApps is the apps the last round left out.
func (b *mailboxState) tooLargeApps() map[string]bool {
	if b == nil {
		return nil
	}
	b.mu.Lock()
	defer b.mu.Unlock()
	return maps.Clone(b.tooLarge)
}

// mailboxLoop runs a round when poked, and when one is due on the wall clock, which it
// checks every 10 seconds, so a write's round comes within seconds of when it's due and
// a computer that slept catches up within seconds of waking.
func (d *daemon) mailboxLoop() {
	p := d.pilot
	tick := time.NewTicker(10 * time.Second)
	defer tick.Stop()
	for {
		select {
		case <-d.stopping():
			return
		case <-p.box.poke:
		case <-tick.C:
			now := p.now().Round(0)
			p.box.saveAgain(now)
			if now.Before(p.box.nextRound(now)) {
				continue
			}
		}
		d.mailboxRound()
	}
}

// edit changes the ledger. A change that can't be saved is kept all the same (see
// mailbox.Ledger.Edit), so the loop goes on from it as it would with a healthy disk, and
// the save goes again every mailboxRetry until it works (see saveAgain), since the next
// round may be hours away.
func (b *mailboxState) edit(now time.Time, change func(*mailbox.Record)) {
	b.saveAt = time.Time{}
	if err := b.ledger.Edit(change); err != nil {
		log.Printf("Pilot Light: saving the mailbox's ledger: %v", err)
		b.saveAt = now.Add(mailboxRetry)
	}
}

// saveAgain tries the ledger's save that failed again, once its wait is over or the wall
// clock went back past it (see edit).
func (b *mailboxState) saveAgain(now time.Time) {
	if !b.saveAt.IsZero() && (!now.Before(b.saveAt) || b.saveAt.Sub(now) > mailboxRetry) {
		b.edit(now, func(*mailbox.Record) {})
	}
}

// boxTarget is one object a round has the mailbox hold: a device's manifest, or an
// invite's starter.
type boxTarget struct {
	key     string // "m/<name>" or "s/<name>"
	app     string
	man     mailbox.Manifest // seq and made are set as it's sent
	seal    func(plain []byte) ([]byte, error)
	expires time.Time           // a starter's
	device  *mailbox.Revocation // a revocation's, kept in the ledger since the registration is gone
	wake    *push.Address       // the phone to wake once a change lands, nil for none
	phone   string              // a copy's device, by its tailnet ID
	as      string              // who a copy or starter is built as (see job)
	off     *boxTarget          // the off record that goes ahead of a copy last built as someone else (see moved)
}

// sum is what the manifest says, seq and made aside.
func (t *boxTarget) sum() string {
	m := t.man
	m.Seq, m.Made = 0, time.Time{}
	data, _ := json.Marshal(m)
	h := sha256.Sum256(data)
	return hex.EncodeToString(h[:])
}

func (t *boxTarget) revocation() bool {
	return t.man.Kind == mailbox.KindRemoved || t.man.Kind == mailbox.KindOff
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
	now     time.Time
	proof   string
	pokes   int // the mailbox's pokes as the round began
	rec     mailbox.Record
	sources map[string]bodySource // by SHA-256
	targets []*boxTarget
	// kept are the slots this round leaves as they were sent: of apps whose node isn't
	// up, of builds that failed, were paced or unchanged or didn't get their turn, of
	// apps past maxBoxApp, and of devices sweepPush is yet to revoke, but for those built
	// as someone else since (see moved).
	kept     map[string]bool
	tooLarge map[string]bool
	// rejoined are the slots of revocations whose phone holds the app's key as a member
	// again: they go, from the ledger and so from the relay.
	rejoined []string
	// taken are the bodies whose object name the relay says is another connector's: the
	// ledger forgets their names, so the next round gives them new ones.
	taken []string
	// waited are the jobs waitsOut didn't build, which keep when they last were.
	waited []string
}

func (d *daemon) mailboxRound() {
	p, box := d.pilot, d.pilot.box
	now := p.now().Round(0)
	proof, refused := p.current()
	box.mu.Lock()
	box.setBack(now)
	held := box.holdsLocked(now, proof) || now.Before(box.quiet) || refused // the round the failure set stays due
	if !held {
		box.due = now.Add(mailboxBackstop)
	}
	pokes := box.pokes
	box.mu.Unlock()
	d.mu.Lock()
	cfg, loaded := d.cfg, d.loaded
	d.mu.Unlock()
	if held || proof == "" || !loaded {
		return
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
	ctx, cancel := context.WithTimeout(live, roundTimeout)
	defer cancel()
	box.edit(now, func(r *mailbox.Record) {
		settlePending(r, now)
		for key, slot := range r.Slots {
			// A send after now is one before the wall clock was set back: it paces nothing.
			if slot.Sent.After(now) {
				slot.Sent, slot.Early = time.Time{}, false
				r.Slots[key] = slot
			}
		}
	})
	r := &boxRound{d: d, now: now, proof: proof, pokes: pokes, rec: box.ledger.Read(), sources: map[string]bodySource{}, kept: map[string]bool{}, tooLarge: map[string]bool{}}
	decided := r.plan(ctx)
	if ctx.Err() != nil {
		return
	}
	// The slots of apps no longer published go, but for their revocations, and but for
	// those of registrations sweepPush is yet to hand over as revocations. Those of apps
	// the round didn't decide stay as they were, but for any built as someone else since.
	regs := sealable(p.reg.All())
	for key, slot := range r.rec.Slots {
		_, published := cfg.Find(slot.App)
		if published && !decided[slot.App] && !r.movedAway(key, slot, regs) {
			r.kept[key] = true
		}
	}
	for _, reg := range sealable(slices.DeleteFunc(p.reg.All(), d.reachesApp(cfg))) {
		r.kept[slotKey(reg)] = true
	}
	names := r.fit()
	box.mu.Lock()
	box.tooLarge = r.tooLarge
	box.mu.Unlock()
	conn := p.connectorID()
	missing, err := p.relay.Index(ctx, proof, conn, names)
	if err != nil {
		r.failed("sending the mailbox's index", err)
		return
	}
	sent := r.send(ctx, proof, conn, set(missing))
	r.settle(sent)
	// Its own time, so a round cut off still wakes the phones whose copies landed: the
	// next round finds them unchanged.
	waking, done := context.WithTimeout(live, wakeTimeout)
	defer done()
	r.wake(waking, proof, conn, sent)
}

// settlePending turns the revocations handed over into slots, for the devices that had
// a copy or still have an off record a phone may not have fetched.
func settlePending(r *mailbox.Record, now time.Time) {
	for _, rev := range r.Pending {
		raw, err := push.ParseKey(rev.Key)
		if err != nil {
			continue
		}
		key := push.BoxManifest + "/" + seal.SlotName(raw)
		slot, ok := r.Slots[key]
		if !ok || slot.Kind != mailbox.KindCopy && slot.Kind != mailbox.KindOff || slot.Device != nil {
			continue
		}
		slot.Kind, slot.Device, slot.Until, slot.Sum, slot.Bodies = rev.Kind, &rev, now.Add(mailbox.RevocationKept), "", nil
		r.Slots[key] = slot
	}
	r.Pending = nil
}

// job is one build a round may make: a person's copy of an app, for their devices, or an
// open invite's starter. One the round didn't get to has neither man nor err.
type job struct {
	n      *appNode
	host   string
	key    string // in tried
	userID string // the person, or the invite's pseudo-person
	as     string // who it's built as, by user ID: the person, or the person invited
	regs   []keyed
	inv    *Invite
	man    *copies.Manifest
	owner  *copies.Manifest // a starter's: the owner's copy, which it holds only what matches of
	err    error
	tried  bool
}

// plan builds the copies the mailbox should hold, and reports the apps it decided for.
// Each app builds on its own. Within an app, the people and starters a round tried
// longest ago go first, each build waits buildWait at most, an app that answers a build
// nothing builds no more, and building stops at planTimeout. Whoever that leaves out
// stays as last sent and goes first next round, so a hung app holds back neither the
// others nor, for long, their uploads. A person sent a copy within the pace on every
// device isn't built, since none could be sent another, nor is one whose copies are
// unchanged since a round within the pace, nor one whose every copy waits out what the
// relay last didn't take of it.
func (r *boxRound) plan(round context.Context) (decided map[string]bool) {
	d, box := r.d, r.d.pilot.box
	decided = map[string]bool{}
	maps.DeleteFunc(box.landed, func(_ string, at time.Time) bool { return r.now.Sub(at) >= mailboxPace || at.After(r.now) })
	apps := map[string][]*job{}
	for _, n := range d.snapshot() {
		app, host := n.App(), n.DNSName()
		if host == "" {
			r.retry(app.Slug)
			continue
		}
		decided[app.Slug] = true
		owner := n.ownerLogin()
		people := map[string][]keyed{}
		for _, reg := range sealable(d.pilot.reg.For(app.Slug, func(reg push.Registration) bool { return d.stillReaches(reg, app, owner) })) {
			// A revocation sealed for this key, as for a guest removed and invited again
			// on the same phone, would end the access they have now: it goes. So does one
			// for the app sealed for the same person under another key at the phone's
			// address, which a claim that made the phone a new key for the app left it
			// unable to open. Anyone can register at an address they learned, so one of
			// someone else's stays.
			for key, slot := range r.rec.Slots {
				if slot.Device != nil && (key == slotKey(reg) || slot.App == app.Slug && reg.To != nil && slot.Device.To.ID() == reg.To.ID() && slot.Device.UserID == reg.UserID) {
					delete(r.rec.Slots, key)
					r.rejoined = append(r.rejoined, key)
				}
			}
			role := RoleGuest
			if reg.Owner {
				role = RoleOwner
			}
			if app.keepsCopiesFor(role) {
				if !r.rekeyed(reg) {
					people[reg.UserID] = append(people[reg.UserID], reg)
				}
				continue
			}
			// Keep Warm keeps no copy for them now: a phone that had one hears so.
			r.off(slotKey(reg), app.Slug, host, reg)
		}
		var jobs []*job
		for _, userID := range slices.Sorted(maps.Keys(people)) {
			var keys []string
			for _, reg := range people[userID] {
				keys = append(keys, slotKey(reg))
			}
			key := app.Slug + " " + userID
			if r.moved(userID, keys...) || !r.paced(keys...) && !r.unchanged(app.Slug, keys...) && !r.waitsOut(app.Slug, key, keys...) {
				jobs = append(jobs, &job{n: n, host: host, key: key, userID: userID, as: userID, regs: people[userID]})
			}
		}
		if app.Shareable && app.KeepWarm != keepWarmOff {
			d.sh.mu.Lock()
			for _, inv := range d.sh.st.Invites {
				as := Guest{Person: inv.Person}.UserID()
				if key := starterKey(inv, host); inv.App == app.Slug && inv.open() && r.now.Before(inv.Expires.Add(claimGrace)) && key != "" &&
					(r.moved(as, key) || !r.paced(key) && !r.unchanged(app.Slug, key) && !r.waitsOut(app.Slug, key, key)) {
					jobs = append(jobs, &job{n: n, host: host, key: key, userID: starterMember(inv.ID), as: as, inv: &inv})
				}
			}
			d.sh.mu.Unlock()
		}
		slices.SortStableFunc(jobs, func(x, y *job) int { return box.tried[x.key].Compare(box.tried[y.key]) })
		apps[app.Slug] = jobs
	}
	building, stop := context.WithTimeout(round, planTimeout)
	defer stop()
	var wg sync.WaitGroup
	for _, jobs := range apps {
		wg.Go(func() {
			var owned *copies.Manifest // the owner's copy this round, which starters match against
			for _, j := range jobs {
				if building.Err() != nil {
					return
				}
				j.owner = owned
				r.build(building, j)
				j.tried = building.Err() == nil // one the deadline cut short goes first next round
				switch {
				case j.inv != nil && j.owner != nil:
					owned = j.owner
				case j.inv == nil && j.regs[0].Owner && j.man != nil:
					owned = j.man
				}
				// An app that answered no request holds back no upload by making everyone after
				// wait too: they go first next round.
				if j.tried && (errors.Is(j.err, copies.ErrNoAnswer) || errors.Is(j.err, context.DeadlineExceeded)) {
					return
				}
			}
		})
	}
	wg.Wait()
	tried := map[string]time.Time{}
	for _, key := range r.waited {
		tried[key] = box.tried[key]
	}
	for _, app := range slices.Sorted(maps.Keys(apps)) {
		for i, j := range apps[app] {
			// In the order tried, so one slow to build sinks behind the rest.
			if tried[j.key] = box.tried[j.key]; j.tried {
				tried[j.key] = r.now.Add(time.Duration(i))
			}
		}
		r.decide(app, apps[app])
	}
	box.tried = tried
	// Revocations go until they're kept no longer, whatever became of their app.
	for key, slot := range r.rec.Slots {
		if slot.Device != nil && r.now.Before(slot.Until) {
			raw, err := push.ParseKey(slot.Device.Key)
			if err != nil {
				continue
			}
			var wake *push.Address
			if slot.Device.Wakes {
				wake = slot.Device.To
			}
			t := r.revocation(key, slot.App, slot.Host, slot.Kind, raw, wake)
			t.device = slot.Device
			r.add(t)
		}
	}
	return decided
}

// build makes the job's copy, each build within buildWait. A starter is built as the
// person invited, after the owner's copy it's matched against, which it builds only when
// the round has none: a second build of the owner's would leave the owner's job naming
// bodies the store no longer keeps.
func (r *boxRound) build(ctx context.Context, j *job) {
	n, owner := j.n, j.n.ownerLogin()
	once := func(userID string) (*copies.Manifest, error) {
		c, ok := r.d.memberCaller(n, userID)
		if !ok {
			return nil, errors.New("no such member")
		}
		ctx, cancel := context.WithTimeout(ctx, buildWait)
		defer cancel()
		return n.copies.Build(ctx, userID, j.host, n.whoami(c), n.replayAs(c))
	}
	if j.inv == nil {
		j.man, j.err = once(j.userID)
		return
	}
	if j.owner == nil {
		if j.owner, j.err = once(owner); j.err != nil {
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

// decide turns an app's builds into what the mailbox should hold. A person the app
// refuses their start page gets the off record on each device, as a direct copy's 404
// wipes it, and a starter it refuses goes. Every other failure, and every job the round
// didn't get to, keeps what was last sent, and brings a retry (see retry), and so does an
// app past maxBoxApp, but for a copy or starter last built as someone else (see moved),
// which goes as a refused one does, as it does when the relay doesn't take its new build
// (see send).
func (r *boxRound) decide(app string, jobs []*job) {
	var objs []*boxTarget
	for _, j := range jobs {
		failed := j.man == nil && !errors.Is(j.err, copies.ErrNoCopy)
		if failed {
			r.retry(app)
			r.retryFirst(j)
		}
		if j.inv != nil {
			if failed && !r.moved(j.as, j.key) {
				r.kept[j.key] = true
			} else if t := r.starter(j); t != nil {
				objs = append(objs, t)
			}
			continue
		}
		for _, reg := range j.regs {
			key := slotKey(reg)
			switch {
			case errors.Is(j.err, copies.ErrNoCopy), failed && r.moved(j.as, key):
				r.off(key, app, j.host, reg)
			case failed:
				r.kept[key] = true
			default:
				pushKey := reg.key
				t := &boxTarget{key: key, app: app,
					man:  mailbox.Manifest{Version: 1, Kind: mailbox.KindCopy, Host: j.host, Made: j.man.Made, Whoami: j.man.Whoami, Entries: r.entries(j.man, j.n.copies, j.userID)},
					seal: func(plain []byte) ([]byte, error) { return seal.SealManifest(pushKey, plain) }, wake: wakeFor(reg.Registration), phone: reg.Device, as: j.as}
				if r.moved(j.as, key) {
					t.off = r.revocation(key, app, j.host, mailbox.KindOff, reg.key, wakeFor(reg.Registration))
				}
				objs = append(objs, t)
			}
		}
	}
	if r.bodiesSize(app, objs) > maxBoxApp {
		r.leaveOut(app, objs)
		return
	}
	for _, t := range objs {
		r.add(t)
	}
}

// leaveOut keeps an app's slots as they were sent, in place of these copies and starters
// the mailbox can't hold, and status says so, but for any last built as someone else
// (see moved): a copy goes as its off record, and a starter goes.
func (r *boxRound) leaveOut(app string, objs []*boxTarget) {
	r.tooLarge[app] = true
	for _, t := range objs {
		switch {
		case t.off != nil:
			r.add(t.off)
		case !r.moved(t.as, t.key):
			r.kept[t.key] = true
		}
	}
}

// fit is the round's names, within maxBoxObjects: while they'd pass it, the app whose
// copies and starters name the most the relay doesn't hold yet is left out. Revocations
// stay, and so does what the relay holds, which is within it.
func (r *boxRound) fit() []string {
	held := map[string]bool{}
	for key, slot := range r.rec.Slots {
		held[key] = true
		for _, h := range slot.Bodies {
			held[push.BoxBody+"/"+r.rec.Bodies[h].Name] = true
		}
	}
	for {
		names := r.names()
		if len(names) <= maxBoxObjects {
			return names
		}
		more := map[string]int{}
		for _, t := range r.targets {
			if t.revocation() {
				continue
			}
			if !held[t.key] {
				more[t.app]++
			}
			for _, h := range t.bodies() {
				if !held[push.BoxBody+"/"+r.rec.Bodies[h].Name] {
					more[t.app]++
				}
			}
		}
		if len(more) == 0 {
			return names
		}
		app := slices.MaxFunc(slices.Sorted(maps.Keys(more)), func(x, y string) int { return more[x] - more[y] })
		var objs []*boxTarget
		r.targets = slices.DeleteFunc(r.targets, func(t *boxTarget) bool {
			if t.app == app && !t.revocation() {
				objs = append(objs, t)
				return true
			}
			return false
		})
		r.leaveOut(app, objs)
	}
}

func slotKey(reg keyed) string { return push.BoxManifest + "/" + seal.SlotName(reg.key) }

// retry brings a round in mailboxRetry when this one left some of the app's copies
// undone within the hour after a write through it, a poke or a registration, so what it
// asked for, as a new phone's first copy or a new invite's starter, needn't wait for the
// backstop, and an app that stays down brings no more.
func (r *boxRound) retry(slug string) {
	box := r.d.pilot.box
	box.mu.Lock()
	wrote, poked, joined := box.wrote[slug], box.poked, box.joined[slug]
	box.mu.Unlock()
	if r.now.Sub(wrote) < time.Hour || r.now.Sub(poked) < time.Hour || r.now.Sub(joined) < time.Hour {
		box.dueBy(r.now.Add(mailboxRetry))
	}
}

// retryFirst brings a round in mailboxRetryMax when the failed job has a slot holding none
// of its person's copies, one never sent, as a new phone's or a new invite's, or one
// holding the off record or what was built as someone else, as a phone moved to them or
// an invite gone to a fresh person does (see moved), however long ago a write, a poke or a
// registration was (see retry), so their copy goes soon after an app down for long
// answers again, with no write to bring it.
func (r *boxRound) retryFirst(j *job) {
	var keys []string
	if j.inv != nil {
		keys = append(keys, j.key)
	}
	for _, reg := range j.regs {
		keys = append(keys, slotKey(reg))
	}
	if r.moved(j.as, keys...) || slices.ContainsFunc(keys, func(key string) bool { slot, ok := r.rec.Slots[key]; return !ok || slot.Kind == mailbox.KindOff }) {
		r.d.pilot.box.dueBy(r.now.Add(mailboxRetryMax))
	}
}

// off sends a device that had a copy the off record, so its phone wipes the copy.
func (r *boxRound) off(key, app, host string, reg keyed) {
	if slot, ok := r.rec.Slots[key]; ok && slot.Device == nil && (slot.Kind == mailbox.KindCopy || slot.Kind == mailbox.KindOff && r.now.Before(slot.Until)) {
		r.add(r.revocation(key, app, host, mailbox.KindOff, reg.key, wakeFor(reg.Registration)))
	}
}

// moved is whether any of the slots holds a copy or starter last built as someone other
// than as, as after a phone moved to another person or an invite went to a fresh one: it
// isn't kept as it is, by the pace, a failed build or the app's size, since it may hold
// another person's data.
func (r *boxRound) moved(as string, keys ...string) bool {
	return slices.ContainsFunc(keys, func(key string) bool {
		slot, ok := r.rec.Slots[key]
		return ok && (slot.Kind == mailbox.KindCopy || slot.Kind == mailbox.KindStarter) && slot.As != as
	})
}

// movedAway is whether the slot, of an app the round didn't decide, holds a copy or
// starter last built as someone other than whom its registration or invite is for now
// (see moved): a copy's phone is sent the off record, and a starter goes.
func (r *boxRound) movedAway(key string, slot mailbox.Slot, regs []keyed) bool {
	switch slot.Kind {
	case mailbox.KindCopy:
		for _, reg := range regs {
			if slotKey(reg) == key && r.moved(reg.UserID, key) {
				r.off(key, slot.App, slot.Host, reg)
				return true
			}
		}
	case mailbox.KindStarter:
		r.d.sh.mu.Lock()
		defer r.d.sh.mu.Unlock()
		return slices.ContainsFunc(r.d.sh.st.Invites, func(inv Invite) bool {
			return inv.App == slot.App && starterKey(inv, slot.Host) == key && r.moved(Guest{Person: inv.Person}.UserID(), key)
		})
	}
	return false
}

// movedStarter is whether the target is a starter last built as someone else.
func (r *boxRound) movedStarter(t *boxTarget) bool {
	return t.man.Kind == mailbox.KindStarter && r.moved(t.as, t.key)
}

// paced is whether every one of the slots was sent a copy within the pace, and none may
// go early, so none can be sent another yet: they're kept as they are, for a round once
// the pace ends.
func (r *boxRound) paced(keys ...string) bool {
	for _, key := range keys {
		slot, ok := r.rec.Slots[key]
		if !ok || slot.Device != nil || r.now.Sub(slot.Sent) >= mailboxPace || r.early(slot) {
			return false
		}
	}
	for _, key := range keys {
		r.kept[key] = true
		r.d.pilot.box.slotPaceEnd(r.rec.Slots[key])
	}
	return true
}

// unchanged is whether a round within the pace found the relay holding each of the
// slots as it built them, and neither a write through the app nor a poke came since, so a
// build now would make them again: they're kept as they are, and another app's writes,
// which bring a round a minute, build them once a pace at most.
func (r *boxRound) unchanged(app string, keys ...string) bool {
	box := r.d.pilot.box
	box.mu.Lock()
	wrote, poked := box.wrote[app], box.poked
	box.mu.Unlock()
	for _, key := range keys {
		if at, ok := box.landed[key]; !ok || !wrote.Before(at) || !poked.Before(at) {
			return false
		}
	}
	for _, key := range keys {
		r.kept[key] = true
	}
	return true
}

// waitsOut is whether every one of the slots waits out what the relay last didn't take of
// it, so no build of the job could go now: within its wait whatever it holds, or, refused
// for what it held, until mailboxRefresh while nothing written through the app or poked
// since the job's last build could have changed it (see waiting). They're kept as they
// are, as paced ones are, for a round once the first wait ends. A write since the last
// build still brings one, once the app has been quiet mailboxAfterWrite and at most once a
// pace, so a start page the app now refuses goes as the off record.
func (r *boxRound) waitsOut(app, job string, keys ...string) bool {
	box := r.d.pilot.box
	last := box.tried[job]
	if last.After(r.now) {
		last = time.Time{} // a build before the wall clock was set back
	}
	box.mu.Lock()
	wrote, poked := box.wrote[app], box.poked
	var first time.Time // when the first wait ends
	waits := !slices.ContainsFunc(keys, func(key string) bool {
		f, ok := box.refused[key]
		end := f.at.Add(f.wait)
		if f.lasting && wrote.Before(last) && poked.Before(last) {
			end = f.at.Add(mailboxRefresh)
		}
		if first.IsZero() || end.Before(first) {
			first = end
		}
		return !ok || !r.now.Before(end)
	})
	box.mu.Unlock()
	if !waits {
		return false
	}
	if !wrote.Before(last) {
		at := wrote.Round(0).Add(mailboxAfterWrite)
		if next := last.Add(mailboxPace); next.After(at) {
			at = next
		}
		if !r.now.Before(at) {
			return false
		}
		box.dueBy(at)
	}
	box.dueBy(first)
	r.waited = append(r.waited, job)
	for _, key := range keys {
		r.kept[key] = true
	}
	return true
}

// rekeyed is whether the device was sent a copy of the app under another key within the
// pace, so the first copy for its new key waits for the pace's end: a phone that changes
// its key, as one does when the app is removed and added again, costs the relay no more
// writes and wakes than one that keeps it.
func (r *boxRound) rekeyed(reg keyed) bool {
	if _, ok := r.rec.Slots[slotKey(reg)]; ok {
		return false
	}
	box := r.d.pilot.box
	box.mu.Lock()
	at, ok := box.copied[reg.App+" "+reg.Device]
	box.mu.Unlock()
	if !ok || r.now.Sub(at) >= mailboxPace {
		return false
	}
	box.dueBy(at.Add(mailboxPace))
	return true
}

// copiedTo notes a copy sent to the target's device, for rekeyed.
func (b *mailboxState) copiedTo(t *boxTarget, now time.Time) {
	b.mu.Lock()
	defer b.mu.Unlock()
	maps.DeleteFunc(b.copied, func(_ string, at time.Time) bool { return now.Sub(at) >= mailboxPace })
	b.copied[t.app+" "+t.phone] = now
}

// early is whether a person's copy sent within the pace may go again before the pace
// ends: its app was written to since the copy's round began, and has been quiet since
// for mailboxAfterWrite, so the last edit goes before the computer can sleep. One sent
// early (slot.Early, in the ledger, so a restart keeps it) waits for its pace's end, so
// a slot goes at most twice in one pace. A write not yet quiet brings a round once it
// is, a minute from this one at the soonest, so writes that keep coming bring a round a
// minute at most. Starters and revocations keep their own rules.
func (r *boxRound) early(slot mailbox.Slot) bool {
	box := r.d.pilot.box
	box.mu.Lock()
	wrote := box.wrote[slot.App]
	box.mu.Unlock()
	if slot.Kind != mailbox.KindCopy || slot.Device != nil || slot.Early || wrote.Before(slot.Sent) {
		return false
	}
	if quiet := wrote.Round(0).Add(mailboxAfterWrite); r.now.Before(quiet) {
		at := r.now.Add(mailboxAfterWrite)
		if quiet.After(at) {
			at = quiet
		}
		box.dueBy(at)
		return false
	}
	return true
}

func wakeFor(reg push.Registration) *push.Address {
	if !reg.Wakes {
		return nil
	}
	return reg.To
}

// add keeps a target, once per object: one phone reached as two tailnet devices has one
// slot.
func (r *boxRound) add(t *boxTarget) {
	if !slices.ContainsFunc(r.targets, func(o *boxTarget) bool { return o.key == t.key }) {
		r.targets = append(r.targets, t)
	}
}

func (r *boxRound) revocation(key, app, host, kind string, pushKey []byte, wake *push.Address) *boxTarget {
	return &boxTarget{key: key, app: app, man: mailbox.Manifest{Version: 1, Kind: kind, Host: host, Whoami: json.RawMessage("null"), Entries: []mailbox.Entry{}},
		seal: func(plain []byte) ([]byte, error) { return seal.SealManifest(pushKey, plain) }, wake: wake}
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

// bodiesSize is the bytes of the distinct bodies the app's targets name, and its slots
// kept as last sent, paced ones among them.
func (r *boxRound) bodiesSize(app string, targets []*boxTarget) int64 {
	sizes := map[string]int64{}
	for _, t := range targets {
		for _, e := range t.man.Entries {
			sizes[e.Body] = e.Size
		}
	}
	for key := range r.kept {
		if slot := r.rec.Slots[key]; slot.App == app {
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
	hash, _ := hex.DecodeString(j.inv.KeyHash) // starterKey checked it
	_, key := seal.Starter([32]byte(hash), j.host)
	keep, _ := starterPaths(j)
	same := *j.man
	same.Entries = slices.DeleteFunc(slices.Clone(j.man.Entries), func(e copies.Entry) bool { return !keep[e.Path] })
	if !slices.ContainsFunc(same.Entries, func(e copies.Entry) bool { return e.Path == "/" }) {
		return nil
	}
	expires := j.inv.Expires.Add(claimGrace).UTC()
	return &boxTarget{key: j.key, app: j.n.App().Slug, expires: expires, as: j.as,
		man: mailbox.Manifest{Version: 1, Kind: mailbox.KindStarter, Host: j.host, Made: j.man.Made, Expires: &expires, Invite: j.inv.ID, Whoami: j.man.Whoami,
			Entries: r.entries(&same, j.n.copies, j.userID)},
		seal: func(plain []byte) ([]byte, error) { return seal.SealStarter(key, signer, plain) }}
}

// starterPaths are the paths of a starter's built copy it keeps: the start page, where it
// redirects, and, taken from there, each answer that isn't a page, answers the person
// invited exactly as it answers the owner, and is named in a body already kept. leads
// reports whether a path is the start page's redirect or named in a kept body, whatever
// it answers.
func starterPaths(j *job) (keep map[string]bool, leads func(path string) bool) {
	keep = map[string]bool{"/": true}
	for _, e := range j.man.Entries {
		if u, err := url.Parse(e.Headers["Location"]); e.Path == "/" && err == nil && u.Path != "" {
			keep[u.Path] = true
		}
	}
	start := maps.Clone(keep)
	var bodies []string
	read := func(e copies.Entry) {
		if file, ok := j.n.copies.Body(j.userID, e.Body); ok {
			if body, err := os.ReadFile(file); err == nil {
				bodies = append(bodies, string(body))
			}
		}
	}
	for _, e := range j.man.Entries {
		if start[e.Path] {
			read(e)
		}
	}
	leads = func(path string) bool {
		return start[path] || slices.ContainsFunc(bodies, func(body string) bool { return namesPath(body, path) })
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

// names is the round's full list of objects: every target and kept slot, the bodies
// their new manifests name, and the bodies their last ones did, until a new one lands, as
// do those of a kept slot's build the relay didn't take (see refusedBodies). A starter
// last built as someone else isn't listed, so the relay deletes it now, whatever becomes
// of its new build (see moved).
func (r *boxRound) names() []string {
	var names []string
	seen := map[string]bool{}
	add := func(name string) {
		if !seen[name] {
			seen[name] = true
			names = append(names, name)
		}
	}
	body := func(hash string) {
		if c, ok := r.rec.Bodies[hash]; ok {
			add(push.BoxBody + "/" + c.Name)
		}
	}
	for _, t := range r.targets {
		if !r.movedStarter(t) {
			add(t.key)
			for _, h := range r.rec.Slots[t.key].Bodies {
				body(h)
			}
		}
		for _, h := range t.bodies() {
			body(h)
		}
	}
	for _, key := range slices.Sorted(maps.Keys(r.kept)) {
		if slot, ok := r.rec.Slots[key]; ok {
			add(key)
			for _, h := range slot.Bodies {
				body(h)
			}
		}
	}
	for _, h := range r.refusedBodies() {
		body(h)
	}
	return names
}

// refusedBodies are the bodies of the kept slots' builds the relay didn't take, as one
// waiting out a refusal isn't built again before it can go (see waitsOut): they stay under
// their names, so its next try doesn't send them again under new ones.
func (r *boxRound) refusedBodies() (out []string) {
	box := r.d.pilot.box
	box.mu.Lock()
	defer box.mu.Unlock()
	for _, key := range slices.Sorted(maps.Keys(r.kept)) {
		out = append(out, box.refused[key].bodies...)
	}
	return out
}

// sentSlot is a target the relay took, with its slot as now sent.
type sentSlot struct {
	target  *boxTarget
	slot    mailbox.Slot
	changed bool
}

// send uploads, revocations first and then what uploads the fewest bytes, each manifest
// and starter that changed, that the relay lacks or that is due for a refresh, each after
// the bodies it names that the relay lacks. An object the relay refuses, holds
// busy or, a body, doesn't answer waits on its own (see refuse), and the manifests naming
// it with it, and so does one the round's first over_quota refuses, since the relay
// checks its quota object by object and a smaller one may still fit: a second means the
// box is full, and ends the round but for revocations. A copy last built as someone else
// has its off record go with the revocations, and follows in its turn under the next seq
// (see moved): whatever cuts the round short, even the copy's own PUT, the old person's
// copy goes, an overwrite that shrinks takes no room, and what the relay refused of the
// copy holds back no revocation. It returns what landed.
func (r *boxRound) send(ctx context.Context, proof, conn string, missing map[string]bool) (sent []sentSlot) {
	p := r.d.pilot
	uploaded := map[string]bool{}
	var revocations, due []*boxTarget
	early := map[string]bool{}
	for _, t := range r.targets {
		delete(p.box.landed, t.key)
		slot, had := r.rec.Slots[t.key]
		changed := !had || t.sum() != slot.Sum
		// One last built as someone else is as good as lost (see moved).
		lost := missing[t.key] || t.as != "" && r.moved(t.as, t.key) || !changed && slices.ContainsFunc(t.bodies(), func(h string) bool { return missing[push.BoxBody+"/"+r.rec.Bodies[h].Name] })
		switch {
		case p.box.waiting(t, t.key, t.sum(), r.now):
		case t.revocation() && (lost || changed):
			revocations = append(revocations, t)
		case lost:
			// A copy the relay lost goes again, and if it went early within the pace it
			// stays marked so.
			due = append(due, t)
			early[t.key] = slot.Early && r.now.Sub(slot.Sent) < mailboxPace
		case changed && r.now.Sub(slot.Sent) >= mailboxPace, !changed && !t.revocation() && r.now.Sub(slot.Sent) >= mailboxRefresh:
			due = append(due, t)
		case changed && r.early(slot):
			due = append(due, t)
			early[t.key] = true
		case changed:
			p.box.slotPaceEnd(slot)
		case !t.revocation():
			p.box.landed[t.key] = r.now // the relay holds it as built
		}
	}
	// What uploads the fewest bytes goes first: with the box full, a smaller body may still
	// fit where a larger one didn't, and what uploads none surely does. Among equals, what
	// overwrites an object the relay holds goes before a new one, which takes room of its
	// own where an overwrite that doesn't grow takes none.
	uploads := func(t *boxTarget) (bytes int64) {
		for _, h := range t.bodies() {
			if c := r.rec.Bodies[h]; missing[push.BoxBody+"/"+c.Name] {
				bytes += c.Size
			}
		}
		return bytes
	}
	fresh := func(t *boxTarget) int {
		if _, had := r.rec.Slots[t.key]; had && !missing[t.key] {
			return 0
		}
		return 1
	}
	slices.SortStableFunc(due, func(x, y *boxTarget) int {
		return cmp.Or(cmp.Compare(uploads(x), uploads(y)), cmp.Compare(fresh(x), fresh(y)))
	})
	for _, t := range r.targets {
		if t.off != nil && !p.box.waiting(t.off, t.key, t.off.sum(), r.now) {
			revocations = append(revocations, t.off)
		}
	}
	queue := append(revocations, due...)
	// The seq each object landed under: a copy after its off record takes the next one.
	went := map[string]int64{}
	full, ended := false, false // whether the round had an over_quota, and a second
	var late error              // the request the round's own deadline cut, the relay answering till then
targets:
	for _, t := range queue {
		if ended && !t.revocation() {
			continue
		}
		// Its bodies first, so no manifest lands naming one the relay lacks.
		for _, h := range t.bodies() {
			chunk := r.rec.Bodies[h]
			name := push.BoxBody + "/" + chunk.Name
			if !missing[name] || uploaded[h] {
				continue
			}
			if p.box.waiting(t, name, h, r.now) {
				// One whose name another connector took this round goes under a new name at
				// the next, so the copy waits for that, not for the refusal.
				if !slices.Contains(r.taken, h) {
					p.box.holdBack(name, t)
				}
				continue targets
			}
			err := r.putBody(ctx, proof, conn, h, chunk)
			switch {
			case err == nil:
				uploaded[h] = true
			case objectRefused(err):
				log.Printf("[%s] Pilot Light: the mailbox refused a body of a copy: %v", t.app, err)
				// Another connector took its name, as someone who learned it from their own
				// copy can once the relay purged a lapsed mailbox: it goes under a new one.
				if e := new(push.Error); errors.As(err, &e) && e.Code == push.CodeNotYours {
					p.box.refuse(name, h, r.now, err)
					r.taken = append(r.taken, h)
					r.retry(t.app)
				} else {
					p.box.refuse(name, h, r.now, err, t)
				}
				continue targets
			case isOverQuota(err) && !full:
				log.Printf("[%s] Pilot Light: the mailbox has no room for a body of a copy: %v", t.app, err)
				full = true
				p.box.refuse(name, h, r.now, err, t)
				continue targets
			case isOverQuota(err) && !ended:
				r.failed("uploading a copy's body", err)
				ended = true
				continue targets
			case errors.Is(err, os.ErrNotExist), isStale(err):
				r.retry(t.app) // gone from disk since the build, or a lost race
				continue targets
			case isBusy(err):
				// Its name is busy on the relay, mid-write or mid-delete: the rest may go, and
				// this one does once its own wait ends.
				log.Printf("[%s] Pilot Light: uploading a body of a copy: %v", t.app, err)
				p.box.refuse(name, h, r.now, err, t)
				continue targets
			case !errors.As(err, new(*push.Error)) && ctx.Err() == nil:
				// It got no answer, too slow for the uplink or cut off: the rest may go, and
				// this one waits, with the copies that name it (see noAnswer).
				log.Printf("[%s] Pilot Light: uploading a body of a copy: %v", t.app, err)
				p.box.noAnswer(r.now, name, h, slices.DeleteFunc(slices.Clone(due), func(o *boxTarget) bool { return !slices.Contains(o.bodies(), h) }))
				continue targets
			case outOfTime(ctx, err):
				late = err
				break targets
			default:
				r.failed("uploading a copy's body", err)
				return sent
			}
		}
		slot := r.rec.Slots[t.key]
		changed := t.sum() != slot.Sum
		seq := mailbox.NextSeq(max(slot.Seq, went[t.key]), r.now)
		man := t.man
		man.Seq = seq
		if man.Made.IsZero() {
			man.Made = r.now.UTC().Truncate(time.Second)
		}
		plain, err := json.Marshal(man)
		if err != nil {
			continue
		}
		object, err := t.seal(plain)
		if err != nil {
			log.Printf("[%s] Pilot Light: sealing a copy: %v", t.app, err)
			continue
		}
		kind, name, _ := strings.Cut(t.key, "/")
		err = p.relay.Put(ctx, proof, conn, kind, name, object, seq, t.expires)
		switch {
		case err == nil:
			went[t.key] = seq
			// Its waits start over, but a revocation's leave the wait of the copy the relay
			// refused in its slot, as a moved one sent its off record in its place.
			if !t.revocation() {
				p.box.mu.Lock()
				delete(p.box.refused, t.key)
				p.box.mu.Unlock()
			}
			if t.phone != "" {
				p.box.copiedTo(t, r.now)
			}
			if !t.revocation() {
				p.box.landed[t.key] = r.now
			}
			until := slot.Until
			if t.device == nil && t.man.Kind == mailbox.KindOff && until.IsZero() {
				until = r.now.Add(mailbox.RevocationKept)
			} else if t.man.Kind == mailbox.KindCopy || t.man.Kind == mailbox.KindStarter {
				until = time.Time{}
			}
			// A revocation's wake carries its record, and is owed until it goes.
			var owed *push.Device
			if t.revocation() && t.wake != nil && (changed || slot.Wake != nil) {
				owed = &push.Device{To: *t.wake, Record: base64.StdEncoding.EncodeToString(object)}
			}
			sent = append(sent, sentSlot{t, mailbox.Slot{App: t.app, Host: t.man.Host, Kind: t.man.Kind, Seq: seq, Sum: t.sum(), Sent: r.now,
				Bodies: t.bodies(), Device: t.device, Until: until, Early: early[t.key], Wake: owed, As: t.as}, changed})
		case isStale(err) && kind == push.BoxStarter:
			r.retry(t.app) // a lost race
		case isStale(err), objectRefused(err):
			// A manifest's 409 is the relay holding a higher seq, which only a clock set back
			// gives: the clock overtakes it in time.
			log.Printf("[%s] Pilot Light: the mailbox refused a copy: %v", t.app, err)
			p.box.refuse(t.key, t.sum(), r.now, err, t)
		case isOverQuota(err) && !full:
			log.Printf("[%s] Pilot Light: the mailbox has no room for a copy: %v", t.app, err)
			full = true
			p.box.refuse(t.key, t.sum(), r.now, err, t)
		case isOverQuota(err) && !ended:
			r.failed("uploading a copy", err)
			ended = true
		case isBusy(err):
			log.Printf("[%s] Pilot Light: uploading a copy: %v", t.app, err) // as a body's
			p.box.refuse(t.key, t.sum(), r.now, err, t)
		case outOfTime(ctx, err):
			late = err
			break targets
		default:
			r.failed("uploading a copy", err)
			return sent
		}
	}
	if late != nil {
		// What landed stays, and the rest goes within mailboxRetry.
		log.Printf("Pilot Light: the mailbox's round ran out of time: %v", late)
		p.box.dueBy(r.now.Add(mailboxRetry))
	}
	p.box.mu.Lock()
	p.box.silent = 0 // the relay answered the round
	p.box.mu.Unlock()
	return sent
}

// objectRefused is the relay's refusal of one object rather than of this computer: one
// it can't take, too large, or another connector's (a leaked invite link can take a
// starter's name).
func objectRefused(err error) bool {
	var e *push.Error
	return errors.As(err, &e) && (e.Status == http.StatusBadRequest || e.Code == push.CodeTooLarge || e.Code == push.CodeNotYours)
}

// isBusy is the relay holding the object's name busy, mid-write or mid-delete: a 503
// for that object alone, where any other 5xx is the relay's own failure.
func isBusy(err error) bool {
	var e *push.Error
	return errors.As(err, &e) && e.Code == push.CodeBusy
}

// outOfTime is a request the round's own deadline cut short.
func outOfTime(round context.Context, err error) bool {
	return !errors.As(err, new(*push.Error)) && errors.Is(round.Err(), context.DeadlineExceeded)
}

func isOverQuota(err error) bool {
	var e *push.Error
	return errors.As(err, &e) && e.Code == push.CodeOverQuota
}

func isStale(err error) bool {
	var e *push.Error
	return errors.As(err, &e) && e.Code == push.CodeStale
}

// refusal is what the relay last didn't take of an object: what it held, when, how long
// it waits whatever it holds, whether the relay refused it for what it held, and, a
// manifest's or starter's, the bodies it named, which stay under their names while it
// waits (see names).
type refusal struct {
	sum     string
	at      time.Time
	wait    time.Duration
	lasting bool
	bodies  []string
}

// refuse notes that the relay didn't take the object, holding sum, for err, so it doesn't
// go again, or cost a write, before waiting says, and nor does what it holds back, the
// manifest or starter it is or that names the body, which waits by its slot as noAnswer's
// copies do, so it isn't built for nothing (see waitsOut). Refused for what it holds, it
// waits the pace, and unchanged mailboxRefresh. With no room for it, it waits an hour, as
// a full box does, and with its name busy mailboxRetry: each of those brings a round for
// its end. A body with no answer waits as noAnswer says. What the relay didn't take is
// kept mailboxRefresh, or until it lands.
func (b *mailboxState) refuse(key, sum string, now time.Time, err error, held ...*boxTarget) {
	b.mu.Lock()
	maps.DeleteFunc(b.refused, func(_ string, f refusal) bool { return now.Sub(f.at) >= mailboxRefresh })
	f := refusal{sum: sum, at: now}
	switch {
	case isOverQuota(err):
		f.wait = time.Hour
	case isBusy(err):
		f.wait = mailboxRetry
	default:
		f.wait, f.lasting = mailboxPace, true
	}
	b.refused[key] = f
	b.holdLocked(f, held)
	b.mu.Unlock()
	if !f.lasting {
		b.dueBy(now.Add(f.wait))
	}
}

// holdBack has the manifest or starter wait out what the relay last didn't take of the body
// it names, as refuse has it.
func (b *mailboxState) holdBack(name string, t *boxTarget) {
	b.mu.Lock()
	defer b.mu.Unlock()
	b.holdLocked(b.refused[name], []*boxTarget{t})
}

// holdLocked has each manifest or starter wait out f by its slot, the bodies it names kept
// under their names meanwhile (see names). b.mu is held.
func (b *mailboxState) holdLocked(f refusal, held []*boxTarget) {
	for _, t := range held {
		f.sum, f.bodies = t.sum(), t.bodies()
		b.refused[t.key] = f
	}
}

// noAnswer notes a body the relay didn't answer, and the copies that name it, which can't
// go without it: each waits mailboxRetry, or twice the longest last wait of any of them,
// up to mailboxRetryMax, and that brings a round for its end. The copies wait by their
// slots, so a start page that changes at every build, as with a nonce, waits longer at
// each try though its body has a new name each time, on every device it goes to, whatever
// else brings a round. A removal in one of the slots meanwhile doesn't wait (see waiting).
func (b *mailboxState) noAnswer(now time.Time, name, hash string, naming []*boxTarget) {
	b.mu.Lock()
	maps.DeleteFunc(b.refused, func(_ string, f refusal) bool { return now.Sub(f.at) >= mailboxRefresh })
	wait := max(2*b.refused[name].wait, mailboxRetry)
	for _, t := range naming {
		wait = max(wait, 2*b.refused[t.key].wait)
	}
	wait = min(wait, mailboxRetryMax)
	b.refused[name] = refusal{sum: hash, at: now, wait: wait}
	b.holdLocked(b.refused[name], naming)
	b.mu.Unlock()
	b.dueBy(now.Add(wait))
}

// waiting is whether the object, holding sum, still waits after the relay last didn't
// take it, and if so brings a round for when it may go: when its wait ends, or, refused
// for what it held and changed since, when the pace ends if a write or a poke may have
// changed it (see paceEnd). A revocation waits only after a refusal of its own: what the
// relay refused of the copy in its slot holds back no removal.
func (b *mailboxState) waiting(t *boxTarget, key, sum string, now time.Time) bool {
	b.mu.Lock()
	f, ok := b.refused[key]
	b.mu.Unlock()
	same := f.sum == sum
	end := f.at.Add(f.wait)
	if f.lasting && same {
		end = f.at.Add(mailboxRefresh)
	}
	switch {
	case !ok, !same && t.revocation(), !now.Before(end):
		return false
	case f.lasting && !same:
		b.paceEnd(t.app, f.at)
	default:
		b.dueBy(end)
	}
	return true
}

func (r *boxRound) putBody(ctx context.Context, proof, conn, hash string, chunk mailbox.Chunk) error {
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
	err = r.d.pilot.relay.Put(ctx, proof, conn, push.BoxBody, chunk.Name, object, 0, time.Time{})
	return err
}

// settle records what landed and forgets the slots the mailbox no longer holds, and the
// bodies that neither they, this round's targets nor the kept slots' refused builds name: a
// body stays under its name until its manifest lands, however many rounds that takes,
// unless another connector took the name (see taken). A slot with a revocation handed over meanwhile stays, for the
// next round to seal it.
func (r *boxRound) settle(sent []sentSlot) {
	keep := map[string]bool{}
	for _, t := range r.targets {
		keep[t.key] = !r.movedStarter(t) // gone from the relay (see names) until its new build lands
	}
	for _, s := range sent {
		keep[s.target.key] = true
	}
	maps.Copy(keep, r.kept)
	refused := r.refusedBodies()
	err := r.d.pilot.box.ledger.Edit(func(f *mailbox.Record) {
		pending := map[string]bool{}
		for _, rev := range f.Pending {
			if raw, err := push.ParseKey(rev.Key); err == nil {
				pending[push.BoxManifest+"/"+seal.SlotName(raw)] = true
			}
		}
		for _, key := range r.rejoined {
			delete(f.Slots, key)
		}
		for _, s := range sent {
			f.Slots[s.target.key] = s.slot
		}
		maps.DeleteFunc(f.Slots, func(key string, _ mailbox.Slot) bool { return !keep[key] && !pending[key] })
		named := map[string]bool{}
		for _, h := range refused {
			named[h] = true
		}
		for _, t := range r.targets {
			for _, h := range t.bodies() {
				named[h] = true
			}
		}
		for _, slot := range f.Slots {
			for _, h := range slot.Bodies {
				named[h] = true
			}
		}
		bodies := map[string]mailbox.Chunk{}
		for h := range named {
			if slices.Contains(r.taken, h) {
				continue
			}
			if c, ok := r.rec.Bodies[h]; ok {
				bodies[h] = c
			} else if c, ok := f.Bodies[h]; ok {
				bodies[h] = c
			}
		}
		f.Bodies = bodies
	})
	if err != nil {
		log.Printf("Pilot Light: saving the mailbox's ledger: %v", err)
	}
}

// wake asks the relay to wake the phones whose copy changed, so they fetch it, and those
// owed a revocation's wake, which carries the record so a phone with no network can act
// on it. A phone is asked at most once a round, revocations first, since any wake has it
// look at its whole mailbox, and twice an hour, past which the relay would hold the wake
// back while counting it against the day's. A copy's wakes go twice an hour to its
// tailnet device too, whatever keys, addresses or apps it registers, so one that keeps
// changing them can't spend the purchase's wakes. A copy's wake the relay doesn't send is
// lost, and holds back no upload: the phone looks at its next opening. A revocation's is owed
// until the relay sends it, finds the address gone or fails for good: while it paces the
// wake or fails for a moment, the wake goes again at a later round, once the hour allows.
func (r *boxRound) wake(ctx context.Context, proof, conn string, sent []sentSlot) {
	p, box := r.d.pilot, r.d.pilot.box
	var devices []push.Device
	var owed []string   // the slot each device's wake is owed for, "" for a copy's
	var later time.Time // the next round an owed wake held back here can go in
	ask := func(to push.Address, record, slot, phone string) {
		id, at := to.ID(), time.Time{}
		if phone != "" {
			phone = "device:" + phone
		}
		switch {
		case slices.ContainsFunc(devices, func(d push.Device) bool { return d.To.ID() == id }):
			at = r.now.Add(mailboxRetry)
		case len(box.asked[id]) >= 2:
			at = box.asked[id][0].Add(time.Hour)
		case phone != "" && len(box.asked[phone]) >= 2:
		default:
			devices, owed = append(devices, push.Device{To: to, Record: record}), append(owed, slot)
			box.asked[id] = append(box.asked[id], r.now)
			if phone != "" {
				box.asked[phone] = append(box.asked[phone], r.now)
			}
			return
		}
		if slot != "" && (later.IsZero() || at.Before(later)) {
			later = at
		}
	}
	rec := box.ledger.Read()
	box.mu.Lock()
	for id, at := range box.asked {
		if at = slices.DeleteFunc(at, func(t time.Time) bool { return r.now.Sub(t) >= time.Hour }); len(at) > 0 {
			box.asked[id] = at
		} else {
			delete(box.asked, id)
		}
	}
	for _, key := range slices.Sorted(maps.Keys(rec.Slots)) {
		if w := rec.Slots[key].Wake; w != nil {
			ask(w.To, w.Record, key, "")
		}
	}
	for _, s := range sent {
		if w := s.target.wake; s.changed && w != nil && !s.target.revocation() {
			ask(*w, "", "", s.target.phone)
		}
	}
	box.mu.Unlock()
	if !later.IsZero() {
		box.dueBy(later)
	}
	if len(devices) == 0 {
		return
	}
	results, err := p.relay.Wake(ctx, proof, conn, devices)
	var gone []push.Address
	done := map[string]string{} // owed wakes that went or never will, by slot, with their record
	for i, res := range results {
		if res.Status == push.StatusGone {
			gone = append(gone, devices[i].To)
		}
		switch {
		case owed[i] == "":
		case res.Status == push.StatusPaced:
			// Held back for the hour: the next try waits it out.
			box.mu.Lock()
			box.asked[devices[i].To.ID()] = []time.Time{r.now, r.now}
			box.mu.Unlock()
			box.dueBy(r.now.Add(time.Hour))
		case res.Status == push.StatusFailed && res.Passing:
			box.dueBy(r.retryWake(devices[i].To))
		default:
			done[owed[i]] = devices[i].Record
		}
	}
	if len(gone) > 0 {
		if err := p.reg.DropAddresses(gone); err != nil {
			log.Printf("Pilot Light: forgetting phones their push service no longer takes: %v", err)
		}
	}
	if err != nil {
		log.Printf("Pilot Light: waking phones for their new copies: %v", err)
	}
	// The owed wakes the relay didn't answer: dropped if it refused the request for good
	// (a 402 aside, which a renewal ends), else tried again as a passing failure is.
	var e *push.Error
	lasting := refusedForGood(err) && !(errors.As(err, &e) && e.Code == push.CodeNotSubscribed)
	for i := len(results); i < len(devices); i++ {
		switch {
		case owed[i] == "":
		case lasting:
			done[owed[i]] = devices[i].Record
		default:
			box.dueBy(r.retryWake(devices[i].To))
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

// retryWake is when an owed wake to the address that failed for a moment can go again:
// in mailboxRetry, or once the hour lets a third ask go.
func (r *boxRound) retryWake(to push.Address) time.Time {
	box := r.d.pilot.box
	box.mu.Lock()
	defer box.mu.Unlock()
	if at := box.asked[to.ID()]; len(at) >= 2 {
		return at[0].Add(time.Hour)
	}
	return r.now.Add(mailboxRetry)
}

// failed backs the loop off after the relay refused this computer or couldn't be
// reached: a 402 for an hour (and none goes while the purchase stays refused, see
// pilot.hold), a rate limit for its Retry-After, another refusal for an hour, and no
// answer (or a 5xx) as a round the relay didn't answer in full (see unanswered). A full
// box poked since the round began holds nothing, as a poke after it ends the hold (see
// pokeMailbox): the poke's round goes, and the first object that didn't fit waits its own
// hour (see refuse).
func (r *boxRound) failed(what string, err error) {
	box := r.d.pilot.box
	var e *push.Error
	wait, hold, silent, under := mailboxRetry, false, false, ""
	switch {
	case !errors.As(err, &e) || e.Status >= 500:
		silent = true
	case e.Code == push.CodeNotSubscribed:
		what, wait = "the relay doesn't take this computer's purchase for the mailbox", time.Hour
	case e.Status == http.StatusTooManyRequests:
		wait, hold = max(e.RetryAfter, time.Minute), true
	default:
		wait, hold, under = time.Hour, true, r.proof
	}
	log.Printf("Pilot Light: %s: %v", what, err)
	if silent {
		box.unanswered(r.now)
		return
	}
	box.mu.Lock()
	box.silent = 0
	if hold && !(e.Code == push.CodeOverQuota && box.pokes != r.pokes) {
		box.hold, box.holdCode, box.holdFor = r.now.Add(wait), refusalCode(e), under
	}
	box.mu.Unlock()
	box.dueBy(r.now.Add(wait))
}

// unanswered backs the loop off after a round the relay didn't answer in full: no round
// for mailboxRetry, twice as long at each such round in a row, up to mailboxRetryMax,
// since each round builds every copy before it asks the relay anything. No write or
// registration brings a round before that wait ends, only a poke. A round more than
// mailboxRetryMax after the last wait ended, as the first after a sleep, which may come
// before the network is back, isn't in a row: the waits start over.
func (b *mailboxState) unanswered(now time.Time) {
	b.mu.Lock()
	defer b.mu.Unlock()
	if now.Sub(b.quiet) > mailboxRetryMax {
		b.silent = 0
	}
	b.silent = min(max(2*b.silent, mailboxRetry), mailboxRetryMax)
	if b.quiet = now.Add(b.silent); b.quiet.Before(b.due) {
		b.due = b.quiet
	}
}

func set(names []string) map[string]bool {
	out := map[string]bool{}
	for _, n := range names {
		out[n] = true
	}
	return out
}

// memberCaller is who a member's copy is built as, from the records: the owner, or an
// active guest of the app. The owner's is built as userID, the tailnet login their phone
// registered as, which the configured owner may match only regardless of case, so the
// copy's whoami says exactly what the live one does.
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
	if owner == "" || !sameUser(userID, owner) {
		return caller{}, false
	}
	n.mu.Lock()
	name := ""
	if sameUser(n.owner, owner) {
		name = n.ownerName
	}
	n.mu.Unlock()
	if name == "" && n.host != nil {
		name = n.host.config().OwnerLabel
	}
	return caller{Identity: Identity{Login: userID, Name: name}, Role: RoleOwner}, true
}

// revokeCopies hands the registrations sweepPush is about to drop to the mailbox, which
// seals each device's removed record from them. It reports whether the ledger saved them.
func (p *pilot) revokeCopies(regs []push.Registration) error {
	if p == nil || p.box == nil || len(regs) == 0 {
		return nil
	}
	var revs []mailbox.Revocation
	for _, reg := range regs {
		revs = append(revs, mailbox.Revocation{App: reg.App, Kind: mailbox.KindRemoved, Key: reg.Key, To: reg.To, Wakes: reg.Wakes, UserID: reg.UserID})
	}
	return p.box.ledger.Revoke(revs...)
}
