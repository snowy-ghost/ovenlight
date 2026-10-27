package mailbox

import (
	"encoding/json"
	"errors"
	"io/fs"
	"maps"
	"reflect"
	"slices"
	"sync"
	"time"

	"github.com/snowy-ghost/ovenlight/connector/internal/jsonfile"
	"github.com/snowy-ghost/ovenlight/connector/internal/push"
)

// Ledger is the mailbox's record, <state>/mailbox.json: each body's object and key, each
// slot's manifest as last sent, and the revocations handed over to be sealed.
type Ledger struct {
	mu      sync.Mutex
	path    string
	f       Record
	unsaved bool // whether the last save failed
}

// Record is what the ledger holds.
type Record struct {
	// Bodies are the objects sent for bodies, by SHA-256: one per body, whoever's copies
	// hold it.
	Bodies map[string]Chunk `json:"bodies"`
	// Slots are the manifests and starters sent, by object ("m/<name>" or "s/<name>").
	Slots map[string]Slot `json:"slots"`
	// Pending are revocations handed over and not yet sealed.
	Pending []Revocation `json:"pending,omitempty"`
}

// Chunk is a body's object name and key, in standard base64, and its size.
type Chunk struct {
	Name string `json:"name"`
	Key  string `json:"key"`
	Size int64  `json:"size"`
}

// Slot is one manifest or starter as last sent.
type Slot struct {
	App  string `json:"app"`
	Host string `json:"host"`
	Kind string `json:"kind"`
	Seq  int64  `json:"seq"`
	// Sum is the SHA-256 of what it said, seq and made aside, so an unchanged copy isn't
	// sent again.
	Sum  string    `json:"sum,omitempty"`
	Sent time.Time `json:"sent,omitzero"` // when it was last sent, zero before it ever was
	// Early is a copy last sent within the pace after a write, which waits for the pace's
	// end before it goes again.
	Early bool `json:"early,omitempty"`
	// Bodies are the bodies it names, kept listed until a manifest that drops them lands.
	Bodies []string `json:"bodies,omitempty"`
	// As is who a copy or starter was built as, by user ID, so one built as someone else
	// since, as after a move, is neither kept nor paced.
	As string `json:"as,omitempty"`
	// Device is who a revocation is sealed for, kept until Until, since its registration
	// is gone.
	Device *Revocation `json:"device,omitempty"`
	Until  time.Time   `json:"until,omitzero"`
	// Wake is a revocation's wake not yet delivered, carrying the record as sent: tried
	// again while the relay paces it or fails for a moment.
	Wake *push.Device `json:"wake,omitempty"`
}

// Revocation is a device whose access to an app's copy ended: what the removed or off
// record is sealed for.
type Revocation struct {
	App    string        `json:"app"`
	Kind   string        `json:"kind"`
	Key    string        `json:"key"` // the phone's push key for the app, standard base64
	To     *push.Address `json:"to,omitempty"`
	Wakes  bool          `json:"wakes,omitempty"`  // whether it takes wakes at To
	UserID string        `json:"userId,omitempty"` // whose access ended, as the app saw them
}

// RevocationKept is how long a revocation stays in the mailbox: as long as a phone keeps a
// copy without a new one.
const RevocationKept = 30 * 24 * time.Hour

// OpenLedger reads the ledger at path. A missing file is an empty ledger, and so is a
// damaged one: the next round sends everything again, under new sequence numbers.
func OpenLedger(path string) (*Ledger, error) {
	l := &Ledger{path: path}
	data, err := jsonfile.ReadFile(path)
	switch {
	case errors.Is(err, fs.ErrNotExist):
	case err != nil:
		return nil, err
	case json.Unmarshal(data, &l.f) != nil:
		l.f = Record{}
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
	f.Bodies, f.Slots, f.Pending = maps.Clone(f.Bodies), maps.Clone(f.Slots), slices.Clone(f.Pending)
	return f
}

// Edit changes the ledger and saves it, unless nothing changed, as at most rounds. A
// change that can't be saved is kept all the same, so the ledger holds what the relay was
// told, and the next edit saves it with whatever that one changes: a round that couldn't
// record what it sent fails at its first edit, before it sends anything again.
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

// Revoke hands revocations over to be sealed.
func (l *Ledger) Revoke(revs ...Revocation) error {
	if len(revs) == 0 {
		return nil
	}
	return l.Edit(func(f *Record) { f.Pending = append(f.Pending, revs...) })
}

// NextSeq is the sequence number after last: never lower than the time in Unix
// milliseconds, so it stays ahead even after the ledger is lost.
func NextSeq(last int64, now time.Time) int64 { return max(last+1, now.UnixMilli()) }
