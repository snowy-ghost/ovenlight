package mailbox

import (
	"encoding/json"
	"errors"
	"io/fs"
	"log"
	"maps"
	"os"
	"path/filepath"
	"reflect"
	"sync"
	"time"

	"github.com/snowy-ghost/ovenlight/connector/internal/jsonfile"
	"github.com/snowy-ghost/ovenlight/connector/internal/push"
)

// Ledger is the mailbox's record, <state>/mailbox.json: what the relay may hold, slot by
// slot, whose phone each manifest slot is for, each body's object and key, and the relay's
// last word on the day's writes. It's written ahead of every PUT that names a new body or
// a new recipient (see Commit), so it never names less than the relay may hold.
type Ledger struct {
	mu      sync.Mutex
	path    string
	f       Record
	unsaved bool // whether the last save failed
}

// Record is what the ledger holds.
type Record struct {
	// Bodies are the objects sent for bodies, by SHA-256: one per body, whoever's copies
	// hold it, and those no slot names since a round that held its copies back, until a
	// round that keeps its jobs writes a copy ahead or settles.
	Bodies map[string]Chunk `json:"bodies"`
	// Slots are the manifests and starters the relay may hold, by object ("m/<name>" or
	// "s/<name>").
	Slots map[string]Slot `json:"slots"`
	// Writes is the relay's last word on the day's writes, kept so a restart needn't ask
	// again.
	Writes Writes `json:"writes,omitzero"`
	// Seq is the highest seq the connector sent under, an index's too, which a restart's
	// seqs go on above: an index names no slot, so its seq is kept nowhere else.
	Seq int64 `json:"seq,omitempty"`
	// Rebuilding is set while a ledger that started over, missing or damaged, may know less
	// than the relay holds: the relay's copies name bodies an index would delete, so none
	// goes until each slot that should hold a copy has landed one since, or until a day
	// after. That index names only the copies and starters that landed, so the relay drops
	// the rest whole, and they go again after it. A guest's phone the tailnet hasn't vouched
	// for since the start keeps its slot all the same, as it may hold a removal, so a copy
	// there keeps its manifest without the bodies the ledger doesn't know. Each live slot
	// keeps its recipient from the registration, so a revocation reaches a phone whose copy
	// came from before.
	Rebuilding *Rebuild `json:"rebuilding,omitempty"`
}

// Rebuild is what landed since the ledger started over, the slots and the object names of
// the bodies they named and of every other body the relay took, but those left out of an
// index sent since (a save that failed before a restart aside), and when the rebuild ends
// whatever is still to land.
type Rebuild struct {
	Until  time.Time       `json:"until,omitzero"` // set by the first round (see mailboxPlan)
	Slots  map[string]bool `json:"slots"`
	Bodies map[string]bool `json:"bodies"`
}

// Writes is what the relay last said is left of the purchase's writes for its UTC day,
// and the pace the connector spends them at.
type Writes struct {
	Left      int       `json:"left"`
	Day       int64     `json:"day"`              // the relay's UTC day, as days since 1970
	For       string    `json:"for"`              // the SHA-256, in hex, of the proof it said so under
	Computers int       `json:"computers"`        // the purchase's computers that wrote that day, this one included
	PaceAt    RelayTime `json:"paceAt,omitzero"`  // when the pace now running began, in the relay's time
	PaceLeft  int       `json:"paceLeft"`         // Left as it began
	OwnerAt   RelayTime `json:"ownerAt,omitzero"` // the pace an owner's copy last went in
	GuestAt   RelayTime `json:"guestAt,omitzero"` // the pace a guest's copy or starter last went in
	// PaceRefused is the writes since the pace began that the relay refused busy or stale,
	// which Left never counts: the relay gives them back while the day's refunds last and
	// keeps them charged past that, saying nothing either way.
	PaceRefused int `json:"paceRefused"`
}

// Chunk is a body's object name and key, in standard base64, and its size.
type Chunk struct {
	Name string `json:"name"`
	Key  string `json:"key"`
	Size int64  `json:"size"`
}

// Slot is one manifest or starter the relay may hold.
type Slot struct {
	App string `json:"app"`
	// Host is the name a manifest slot's phone registered through, which its key is for and
	// all its manifests go under, or the one a starter was built under.
	Host string `json:"host"`
	// For is the phone a manifest slot is for, nil for a starter.
	For *Recipient `json:"for,omitempty"`
	// Kind is what the relay may hold there, and As whose it is, by user ID: who a copy or
	// starter was built as, empty for a revocation or an empty starter. A slot whose copy
	// went unnamed has no Kind and keeps As: the relay keeps its manifest without its
	// bodies, and the phone may still hold that person's copy.
	Kind string `json:"kind"`
	As   string `json:"as,omitempty"`
	// Sum is the SHA-256 of what the relay was last confirmed to hold, seq and made aside,
	// so an unchanged copy isn't sent again. It's empty while a PUT is in doubt.
	Sum string `json:"sum,omitempty"`
	// Paths are the paths of every copy the slot may have handed its phone: the confirmed
	// one's, and while a PUT is in doubt the one written ahead's too, kept while the relay
	// lacks the slot. Each is the first 8 bytes of its SHA-256 in hex, sorted, set with Sum
	// once a copy lands, so a slot whose copy keeps a path its person's copy lost is due at
	// once.
	Paths []string `json:"paths,omitempty"`
	Seq   int64    `json:"seq"`
	// Sent is when the relay last confirmed it, or when its first copy was written ahead.
	Sent time.Time `json:"sent,omitzero"`
	// Turn orders slots by their last copy: the connector's count of rounds and tries as it
	// went, which no clock moves, zero for none. Sent ages a slot and Turn orders it, and
	// neither does the other's job. A copy's landing in a round and a rebuild's keep set it to
	// that round's turn, a revocation's landing leaves it, and a write-ahead gives a slot with
	// none its round's, so an invite's reserved name has none until its first copy is written
	// ahead.
	Turn int64 `json:"turn,omitempty"`
	// Bodies are every body the relay may hold for the slot: those a manifest it may hold
	// there names (the confirmed one's, and those written ahead since until a manifest
	// lands, its PUT in doubt or not yet sent), and Unsent. Unsent are the bodies it took
	// for a copy whose manifest never went or that it answered it wrote nothing for, which
	// the next copy written ahead keeps only if it names them. A slot that comes to owe a
	// revocation drops them, as it has no next copy.
	Bodies []string `json:"bodies,omitempty"`
	Unsent []string `json:"unsent,omitempty"`
	// Wake is a revocation's wake not yet delivered, carrying the record as sent: tried
	// again while the relay paces it or fails for a moment.
	Wake *push.Device `json:"wake,omitempty"`
	// Owed is when the slot came to owe its phone the revocation it owes, or when that one
	// landed, zero while it owes none. It only ages the revocation: whether one is owed is
	// worked out each round from what holds then.
	Owed time.Time `json:"owed,omitzero"`
	// Revoked is whether a revocation landed there, or may have, with no copy landed since.
	// send marks it before the revocation's PUT, with Sum cleared, and settle takes the mark
	// back once the relay answered that it wrote nothing (a 4xx, or busy), or when send
	// stopped before the PUT went. "May have" is every other way a PUT ends short of an
	// answer: none at all, a 5xx but busy, a 3xx (redirects aren't followed), the round's
	// own deadline, or a crash before the round settled.
	// The relay may still hold it under a copy written ahead, which took Kind and As.
	Revoked bool `json:"revoked,omitempty"`
	// RevSeq and RevSum are the seq and sum a revocation or empty starter goes under, saved
	// before its PUT: a resend of the same record goes under the same seq. A stale answer,
	// even one naming that seq, is never read as its landing: it goes again past the seq
	// named (see send). A landing clears them, and so does every write that takes the
	// slot's Kind or Sum to another record (writeAhead, and settle's unnaming), so a record
	// owed after another goes under a seq of its own, not one that other record passed (the
	// redesign doc's step 4).
	RevSeq int64  `json:"revSeq,omitempty"`
	RevSum string `json:"revSum,omitempty"`
	// Hold is until when a starter slot keeps its name on the relay, whatever it holds
	// there: the relay's expiry for it.
	Hold RelayTime `json:"hold,omitzero"`
}

// MayHold is whether the slot's phone may hold the copy of the person in As: one the relay
// holds or may hold there, or one that went unnamed, until its Sent is RevocationKept old,
// when the phone has dropped it.
func (s Slot) MayHold(now time.Time) bool {
	return s.As != "" && (s.Kind != "" || now.Sub(s.Sent) < RevocationKept)
}

// RecipientOnly is whether the slot holds only its recipient: nothing was written there
// under this ledger, as when one that started over keeps it from the registration.
func (s Slot) RecipientOnly() bool { return s.Kind == "" && s.Seq == 0 }

// Recipient is the phone a manifest slot is for, recorded before its first copy goes, so
// its revocation can be sealed and woken once its access ends, with or without its
// registration.
type Recipient struct {
	Device string        `json:"device"` // its tailnet device, by node ID
	Key    string        `json:"key"`    // its push key for the app, standard base64
	Owner  bool          `json:"owner,omitempty"`
	To     *push.Address `json:"to,omitempty"`
	Grant  string        `json:"grant,omitempty"` // its push grant for the app, with To
	Wakes  bool          `json:"wakes,omitempty"` // whether it takes wakes at To
}

// RevocationKept is how long a revocation stays in the mailbox: as long as a phone keeps a
// copy without a new one.
const RevocationKept = 30 * 24 * time.Hour

// OpenLedger reads the ledger at path. A missing file is an empty ledger, and so is a
// damaged one, which it logs and keeps aside: the next round sends everything again, under
// new sequence numbers, and the revocations it held are lost. Either is Rebuilding, since
// the relay may hold copies for it from before.
func OpenLedger(path string) (*Ledger, error) {
	l := &Ledger{path: path}
	data, err := jsonfile.ReadFile(path)
	over := false
	switch {
	case errors.Is(err, fs.ErrNotExist):
		over = true
	case err != nil:
		return nil, err
	default:
		if err := json.Unmarshal(data, &l.f); err != nil {
			log.Printf("Pilot Light: the mailbox's ledger %s is damaged, so it's kept as %s.damaged and the mailbox starts over: %v", path, filepath.Base(path), err)
			os.Rename(path, path+".damaged") // the next save writes a new one, kept aside or not
			l.f, over = Record{}, true
		}
	}
	if over {
		l.f.Rebuilding = &Rebuild{}
	}
	if r := l.f.Rebuilding; r != nil {
		if r.Slots == nil {
			r.Slots = map[string]bool{}
		}
		if r.Bodies == nil {
			r.Bodies = map[string]bool{}
		}
	}
	if l.f.Bodies == nil {
		l.f.Bodies = map[string]Chunk{}
	}
	if l.f.Slots == nil {
		l.f.Slots = map[string]Slot{}
	}
	return l, nil
}

// Read is a copy of the ledger.
func (l *Ledger) Read() Record {
	l.mu.Lock()
	defer l.mu.Unlock()
	return l.f.clone()
}

func (f Record) clone() Record {
	f.Bodies, f.Slots = maps.Clone(f.Bodies), maps.Clone(f.Slots)
	if r := f.Rebuilding; r != nil {
		f.Rebuilding = &Rebuild{Until: r.Until, Slots: maps.Clone(r.Slots), Bodies: maps.Clone(r.Bodies)}
	}
	return f
}

// Edit changes the ledger with what the relay was found to hold, and saves it, unless
// nothing changed, as at most rounds. A change that can't be saved is kept all the same,
// so the ledger holds what the relay was told, and the next save, Edit's or Commit's,
// saves it: what's on disk is never less than the relay may hold either way, but for
// Slot.Revoked's mark before a revocation's PUT. That mark is held in memory only while
// Edit can't save it, and a crash before the next save loses it. An off that landed stays
// on the relay all the same, as the index keeps an unnamed slot's manifest. The rebuild's
// cut before an index goes the other way: one that can't be saved leaves the disk naming
// bodies the index then deletes (see Rebuild).
func (l *Ledger) Edit(change func(*Record)) error {
	l.mu.Lock()
	defer l.mu.Unlock()
	f := l.f.clone()
	change(&f)
	if !l.unsaved && reflect.DeepEqual(f, l.f) {
		return nil
	}
	err := jsonfile.Save(l.path, f)
	l.f, l.unsaved = f, err != nil
	return err
}

// Commit writes ahead what a PUT is about to make the relay hold: the ledger takes the
// change only once it's saved, so a PUT goes only if Commit worked.
func (l *Ledger) Commit(change func(*Record)) error {
	l.mu.Lock()
	defer l.mu.Unlock()
	f := l.f.clone()
	change(&f)
	if err := jsonfile.Save(l.path, f); err != nil {
		return err
	}
	l.f, l.unsaved = f, false
	return nil
}
