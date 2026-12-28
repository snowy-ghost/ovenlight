package main

import (
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"maps"
	"os"
	"path/filepath"
	"slices"
	"strconv"
	"testing"
	"time"

	"github.com/snowy-ghost/ovenlight/connector/internal/mailbox"
	"github.com/snowy-ghost/ovenlight/connector/internal/push"
	"github.com/snowy-ghost/ovenlight/connector/seal"
)

// traceSeeds are the runs testdata/mailbox/traces.json is drawn from: the simulator's 12
// defaults, then named seeds that take branches the defaults miss: another person's copy, a
// copy whose body the relay lacks, opens dropping the copy, and a wake's revocation for a
// seq taken.
var traceSeeds = []int64{1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 992624, 913223, 2000069, 914329}

// TestMailboxSimulatorTraces records what the model of the phones (simHeld) takes at each
// slot read, wake and opens in the runs of traceSeeds, and checks testdata/mailbox/traces.json
// against it, or writes the file with -update. Both phones' testReplaysTheSimulatorsTraces
// replay each trace through their real Mailbox and CopyStore, and compare what they hold
// with the model after every step.
//
// Covered: takeInto and untaken, through a slot read and through a wake, and opens, against
// each phone's real Mailbox apply and its person handling (CopyStore.see, and the drop's rule
// from KeepWarmSession.dropCopy restated in each test). Not covered: MailboxRefresh's layer,
// staging while locked, starters, the real onPersonID path beyond CopyStore.see and the
// drop's rule, rekeys (each new key's trace starts with a new store), a direct fetch from the
// computer (CopyFetcher.refresh), which the simulator doesn't model, and states the
// simulator never makes (a phone's clock off real time).
//
// Under -race it runs only the first 2 seeds and checks their traces against the file's traces
// from those seeds: a trace is kept only for a branch no earlier one took, so later seeds never
// change which of theirs are kept.
func TestMailboxSimulatorTraces(t *testing.T) {
	seeds := traceSeeds
	if raceBuild {
		if *update {
			t.Fatal("-update writes every seed's traces, so it runs without -race")
		}
		seeds = traceSeeds[:2]
	}
	var all []*simTrace
	for _, seed := range seeds {
		t.Run(fmt.Sprint(seed), func(t *testing.T) {
			m := newSim(t, seed)
			m.traces = &simTraces{by: map[*simPhone]*simTrace{}}
			m.run()
			all = append(all, m.traces.all...)
		})
	}
	var kept []*simTrace
	seen := map[string]bool{}
	for _, tr := range all {
		branches := tr.branches()
		if !slices.ContainsFunc(branches, func(b string) bool { return !seen[b] }) {
			continue
		}
		for _, b := range branches {
			seen[b] = true
		}
		kept = append(kept, tr)
	}
	for _, b := range slices.Sorted(maps.Keys(seen)) {
		t.Logf("branch %q", b)
	}
	got, err := json.MarshalIndent(kept, "", " ")
	if err != nil {
		t.Fatal(err)
	}
	got = append(got, '\n')
	path := filepath.Join("testdata", "mailbox", "traces.json")
	if *update {
		if err := os.WriteFile(path, got, 0o644); err != nil {
			t.Fatal(err)
		}
		return
	}
	want, err := os.ReadFile(path)
	if err == nil && raceBuild {
		var file []*simTrace
		if err = json.Unmarshal(want, &file); err == nil {
			file = slices.DeleteFunc(file, func(tr *simTrace) bool { return !slices.Contains(seeds, tr.Seed) })
			want, err = json.MarshalIndent(file, "", " ")
			want = append(want, '\n')
		}
	}
	if err != nil || !bytes.Equal(want, got) {
		t.Errorf("%s isn't what the simulator records now (%v); if the change is meant, run go test -run TestMailboxSimulatorTraces -update", path, err)
	}
}

// TestMailboxSimulatorTracesChangeNothing checks that recording the traces changes nothing a
// run decides: each seed's relay writes, the names and sizes of the objects the relay ends
// with (their sealed bytes differ between two runs in one process, recording or not) and
// what each phone ends holding are the same with recording on and off. It runs with the simulator's
// soaks, over OVENLIGHT_MAILBOX_SIM seeds from OVENLIGHT_MAILBOX_SEED.
func TestMailboxSimulatorTracesChangeNothing(t *testing.T) {
	runs, first := 0, int64(1)
	if n, err := strconv.Atoi(os.Getenv("OVENLIGHT_MAILBOX_SIM")); err == nil {
		runs = n
	}
	if runs == 0 {
		t.Skip("it runs each seed twice, so it runs with the simulator's soaks")
	}
	if n, err := strconv.ParseInt(os.Getenv("OVENLIGHT_MAILBOX_SEED"), 10, 64); err == nil {
		first = n
	}
	for seed := first; seed < first+int64(runs); seed++ {
		var digests [2]string
		for i, on := range []bool{false, true} {
			t.Run(fmt.Sprintf("%d/%v", seed, on), func(t *testing.T) {
				m := newSim(t, seed)
				if on {
					m.traces = &simTraces{by: map[*simPhone]*simTrace{}}
				}
				m.run()
				digests[i] = m.digest()
			})
		}
		t.Logf("seed %d: off %s, on %s", seed, digests[0], digests[1])
		if digests[0] != digests[1] {
			t.Errorf("seed %d: recording changed the run: off %s, on %s", seed, digests[0], digests[1])
		}
	}
}

// run is one of the simulator's sequences, from newSim on.
func (m *sim) run() {
	for range 40 {
		m.step()
	}
	m.settle()
	m.paced()
}

// digest sums a run's relay writes as the simulator saw them, the name and size of every
// object the relay holds at the end, and what each phone ends holding.
func (m *sim) digest() string {
	h := sha256.New()
	for _, w := range m.puts {
		fmt.Fprintf(h, "%+v\n", w)
	}
	m.relay.mu.Lock()
	for _, name := range slices.Sorted(maps.Keys(m.relay.box)) {
		fmt.Fprintf(h, "%s %d\n", name, len(m.relay.box[name]))
	}
	m.relay.mu.Unlock()
	for _, at := range slices.Sorted(maps.Keys(m.holding)) {
		fmt.Fprintf(h, "%s %+v\n", at, *m.holding[at])
	}
	return hex.EncodeToString(h.Sum(nil))[:16]
}

// simTraces is each phone's trace in a run, in the order the phones first did something.
type simTraces struct {
	by  map[*simPhone]*simTrace
	all []*simTrace
}

// simTrace is one phone's slot reads, wakes and opens, as the model took them. A phone's
// key is its slot, and a new key's phone starts with nothing held (see newKey), so a trace
// is one store and one key on the real phone.
type simTrace struct {
	Seed  int64  `json:"seed"`
	Phone string `json:"phone"` // its device and the name it holds the app at (simPhone.at)
	Host  string `json:"host"`
	Start string `json:"start"` // the start page it opens the app at
	// Manifests are the plain manifests its steps took, each once and as the connector wrote
	// it, for the phone's test to seal to its own key.
	Manifests []string `json:"manifests"`
	// Bodies are the body objects the copies name, by chunk, sealed as the relay held them
	// when the phone read the copy. One the relay didn't hold is missing.
	Bodies map[string][]byte `json:"bodies,omitempty"`
	Steps  []simTraceStep    `json:"steps"`

	owner bool // the phone is the owner's
}

// simTraceStep is a slot read ("read", with the manifest the slot held, none for an empty
// one), a wake's record ("wake"), or the phone opening the app ("opens", as Person), and
// what the model holds after it.
type simTraceStep struct {
	Now      time.Time `json:"now"` // real time, on the phone's clock
	Kind     string    `json:"kind"`
	Manifest *int      `json:"manifest,omitempty"` // into Manifests
	Person   string    `json:"person,omitempty"`
	// Branch is which of takeInto's and untaken's branches it took, or opens', and Aged that
	// the copy held aged out first.
	Branch string       `json:"branch"`
	Aged   bool         `json:"aged,omitempty"`
	Held   simTraceHeld `json:"held"`
}

// simTraceHeld is simHeld as both phones keep it: the copy's person, made, fetched and
// limit in seconds, the limit left out at 30 days (none of the four once it aged out), whom
// the computer takes the phone for, and the ledger's seq and store.
type simTraceHeld struct {
	Person  string     `json:"person,omitempty"`
	Made    *time.Time `json:"made,omitempty"`
	Fetched *time.Time `json:"fetched,omitempty"`
	MaxAge  int64      `json:"maxAge,omitempty"`
	Whoami  string     `json:"whoami,omitempty"`
	Seq     int64      `json:"seq"`
	Stored  bool       `json:"stored"`
}

func (r *simTraces) of(m *sim, p *simPhone) *simTrace {
	tr := r.by[p]
	if tr == nil {
		tr = &simTrace{Seed: m.seed, Phone: p.at(), Host: p.host, Start: p.start, Manifests: []string{}, Bodies: map[string][]byte{}, owner: p.person == ""}
		r.by[p] = tr
		r.all = append(r.all, tr)
	}
	return tr
}

// took records a slot read or a wake's record that take applied. It opens sealed again with
// the phone's key, which draws nothing (slotOf would).
func (r *simTraces) took(m *sim, p *simPhone, sealed []byte, fetch bool, why string, before simHeld, h *simHeld) {
	if r == nil {
		return
	}
	now, tr := m.realNow(), r.of(m, p)
	step := simTraceStep{Now: now.UTC(), Kind: "wake", Branch: why, Aged: before.aged(now), Held: heldView(*h, now)}
	if fetch {
		step.Kind = "read"
	}
	if sealed != nil {
		plain, err := seal.OpenManifest(p.priv, sealed)
		if err != nil {
			return // openAs failed the run already
		}
		i := slices.Index(tr.Manifests, string(plain))
		if i < 0 {
			i = len(tr.Manifests)
			tr.Manifests = append(tr.Manifests, string(plain))
		}
		step.Manifest = &i
		var man mailbox.Manifest
		if fetch && json.Unmarshal(plain, &man) == nil && man.Kind == mailbox.KindCopy {
			for _, e := range man.Entries {
				if _, ok := tr.Bodies[e.Chunk]; !ok {
					if object := m.relay.object(push.BoxBody + "/" + e.Chunk); object != nil {
						tr.Bodies[e.Chunk] = object
					}
				}
			}
		}
	}
	tr.Steps = append(tr.Steps, step)
}

// opened records opens taking the phone for person, unless it already was.
func (r *simTraces) opened(m *sim, p *simPhone, person string, before simHeld, h *simHeld) {
	if r == nil || before.whoami == person {
		return
	}
	now := m.realNow()
	why := "opens names the person"
	switch {
	case before.whoami == "":
	case before.person != "" && h.person == "":
		why = "opens drops the copy"
	case before.person != "":
		why = "opens keeps the new person's copy"
	default:
		why = "opens moves a phone holding none"
	}
	tr := r.of(m, p)
	tr.Steps = append(tr.Steps, simTraceStep{Now: now.UTC(), Kind: "opens", Person: person, Branch: why, Held: heldView(*h, now)})
}

// heldView is what h comes to on a phone at now: a copy aged out shows as none, as both
// phones' stamp(for:now:) has it, though the model clears it only at its next take.
func heldView(h simHeld, now time.Time) simTraceHeld {
	v := simTraceHeld{Whoami: h.whoami, Seq: h.seq, Stored: h.stored}
	if h.person != "" && !h.aged(now) {
		made, fetched := h.made.UTC(), h.fetched.UTC()
		v.Person, v.Made, v.Fetched = h.person, &made, &fetched
		if h.limit != copyMaxAge {
			v.MaxAge = int64(h.limit / time.Second)
		}
	}
	return v
}

// branches are the branches the trace's steps took, the copy aged out first among them. An
// owner's phone's count apart from a guest's, so the file has traces of both.
func (tr *simTrace) branches() []string {
	whose := ""
	if tr.owner {
		whose = "an owner's "
	}
	var out []string
	for _, s := range tr.Steps {
		out = append(out, whose+s.Kind+": "+s.Branch)
		if s.Aged {
			out = append(out, whose+s.Kind+": a copy held aged out")
		}
	}
	return out
}
