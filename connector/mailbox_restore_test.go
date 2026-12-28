package main

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/snowy-ghost/ovenlight/connector/internal/jsonfile"
	"github.com/snowy-ghost/ovenlight/connector/internal/mailbox"
	"github.com/snowy-ghost/ovenlight/connector/internal/policy"
	"github.com/snowy-ghost/ovenlight/connector/internal/push"
	"github.com/snowy-ghost/ovenlight/connector/internal/tsapi"
	"github.com/snowy-ghost/ovenlight/connector/internal/tsapi/tsapitest"
	"tailscale.com/ipn/ipnstate"
	"tailscale.com/tailcfg"
	"tailscale.com/types/key"
)

// restored is a scene started again from a state folder restored from a backup taken
// before Sam's removal, copies included (rsync, a disk image, a VM snapshot), with no list
// read and no request made since: Alex's phone, Sam's tablet, whose device the removal
// deleted from the tailnet, and Kim's phone, a guest throughout. Lee's invite, open at the
// backup, is canceled after it when cancel is set. f is the tailnet, whose list holds the
// app's node and Kim's phone.
type restored struct {
	*scene
	f               *tsapitest.Fake
	owner, sam, kim *phone
	lee             *starter
	removed         mailbox.Manifest // what Sam's slot held after the removal
}

// restoreScene's backup holds every store but those in leave, which keep what they hold
// at the restore.
func restoreScene(t *testing.T, cancel bool, leave ...string) *restored {
	t.Helper()
	s := newScene(t, keepWarmEveryone)
	r := &restored{scene: s, f: s.tailnet()}
	r.owner = s.phone("coach", ownerID, "Alex", "a1", true)
	sam := s.guest("coach", "Sam", samDev)
	r.sam = s.phone("coach", samDev, "Sam", "b2", true)
	s.guest("coach", "Kim", kimDev)
	r.kim = s.phone("coach", kimDev, "Kim", "c3", true)
	r.lee = s.invite("coach", "Lee")
	s.converged()
	dir, n := s.d.stateDir, s.d.nodes["coach"]
	n.copies.Flush()
	backup := t.TempDir()
	files := slices.DeleteFunc([]string{sharingFileName, "push.json", "mailbox.json", filepath.Join("copies", "coach")},
		func(f string) bool { return slices.Contains(leave, f) })
	for _, f := range files {
		copyTree(t, filepath.Join(dir, f), filepath.Join(backup, f))
	}

	s.remove(sam)
	if cancel {
		if _, _, err := s.d.cancelInvite(r.lee.invite.ID); err != nil {
			t.Fatal(err)
		}
		r.lee.gone = true
	}
	s.round(mailboxPace)
	s.round(mailboxPace)
	if r.removed = s.manifest(r.sam); r.removed.Kind != mailbox.KindRemoved {
		t.Fatalf("after the removal Sam's slot holds %q", r.removed.Kind)
	}
	if cancel && s.starterOf(r.lee) != nil {
		t.Fatal("Lee's canceled invite kept its starter")
	}
	s.write("coach")
	s.clock.add(12 * time.Hour)

	// The restore, then the connector's start: every store read back from the folder.
	now := n.copies.Now
	if err := n.copies.Delete(); err != nil {
		t.Fatal(err)
	}
	for _, f := range files {
		if err := os.RemoveAll(filepath.Join(dir, f)); err != nil {
			t.Fatal(err)
		}
		copyTree(t, filepath.Join(backup, f), filepath.Join(dir, f))
	}
	n.copies = openCopies(s.d.root, dir, "coach")
	n.copies.Now = now
	st, err := loadSharingState(sharingPath(dir))
	if err != nil {
		t.Fatal(err)
	}
	s.d.sh.mu.Lock()
	s.d.sh.st, s.d.sh.pushMissed = st, nil
	s.d.sh.mu.Unlock()
	reg, err := push.OpenRegistry(filepath.Join(dir, "push.json"))
	if err != nil {
		t.Fatal(err)
	}
	s.d.pilot.reg = reg
	s.startUnlisted()
	if s.d.sh.guestFor(samDev.DeviceID, "coach") == nil {
		t.Fatal("the restore didn't bring Sam back as a guest")
	}
	r.f.Mu.Lock()
	r.f.Devices = []tsapi.Device{{ID: "c", NodeID: "ncoach"}, {ID: "k", NodeID: kimDev.DeviceID, Tags: []string{guestTag}, Authorized: true}}
	r.f.Mu.Unlock()
	return r
}

// tailnet gives the scene a tailnet of its own, whose device list a test sets, from before
// any invite's key is made.
func (s *scene) tailnet() *tsapitest.Fake {
	s.t.Helper()
	f := tsapitest.New()
	s.t.Cleanup(f.Close)
	f.Policy = writtenPolicy(s.t, "coach")
	if err := tsapi.SaveCredentials(credentialsPath(s.d.configPath), f.TokenCredentials()); err != nil {
		s.t.Fatal(err)
	}
	return f
}

// sync is one guest sync, which must succeed.
func (s *scene) sync() {
	s.t.Helper()
	msg := s.d.syncOnce()
	s.d.sh.mu.Lock()
	failed := s.d.sh.syncErr
	s.d.sh.mu.Unlock()
	if failed != "" {
		s.t.Fatalf("sync: %s", msg)
	}
}

// samHolds fails if Sam's slot took anything but the removal's record, or Sam's tablet a
// notification, since the relay's request from.
func (r *restored) samHolds(from int) {
	r.t.Helper()
	if kind, as := r.slotHolds(r.sam); kind != mailbox.KindRemoved {
		man := r.manifest(r.sam)
		r.t.Errorf("after the restore Sam's slot holds %q as %q, seq %d over the removal's %d", kind, as, man.Seq, r.removed.Seq)
	}
	if n := r.pushedTo(r.sam, from); n > 0 {
		r.t.Errorf("after the restore Sam's tablet was sent %d pushes", n)
	}
}

// pushedTo is how many of the relay's sends and wakes since request from went to p.
func (r *restored) pushedTo(p *phone, from int) int {
	n := 0
	r.relay.mu.Lock()
	defer r.relay.mu.Unlock()
	for _, c := range r.relay.requests[from:] {
		if c.Path != "/v1/send" && c.Path != "/v1/wake" {
			continue
		}
		body, _ := json.Marshal(c.Body)
		if strings.Contains(string(body), p.device.token) {
			n++
		}
	}
	return n
}

// A state folder restored from before a guest's removal, copies included, sends that guest
// nothing over their removed record, neither copy nor notification: the tailnet deleted
// their device, and nothing the restore brings back changes that. Until the tailnet vouches
// for a guest's device since the start (a list holding it, an app node's map, a request it
// makes), that guest gets no copy, and the owner's phones go on as ever.
func TestMailboxRestoredStateSendsARemovedGuestNoCopy(t *testing.T) {
	t.Run("the device is still another app's guest", func(t *testing.T) {
		// The tailnet holds Sam's device, but not as coach's guest: a list vouches for it
		// only as the guest of the apps whose tag it holds.
		r := restoreScene(t, false)
		from := r.requests()
		r.f.Mu.Lock()
		r.f.Devices = append(r.f.Devices, tsapi.Device{ID: "s", NodeID: samDev.DeviceID, Tags: []string{policy.GuestTag("other")}, Authorized: true})
		r.f.Mu.Unlock()
		r.sync()
		r.live(time.Hour)
		r.d.notify(t.Context(), "coach", nil, true, "Hi", "", "/")
		r.samHolds(from)
	})
	t.Run("the ledger isn't restored", func(t *testing.T) {
		// Sam's slot holds the removal, which an off would take the place of as for a guest
		// invited again: it stays while the tailnet hasn't vouched for Sam's device.
		r := restoreScene(t, false, "mailbox.json")
		from := r.requests()
		r.live(time.Hour)
		r.samHolds(from)
		r.sync()
		r.live(time.Hour)
		r.samHolds(from)
	})
	t.Run("the ledger isn't restored, and the map lacks the device", func(t *testing.T) {
		// Sam's device is absent from coach's node map as well: the removal stays, as the
		// map's off goes only where a copy would.
		r := restoreScene(t, false, "mailbox.json")
		if err := os.Remove(credentialsPath(r.d.configPath)); err != nil {
			t.Fatal(err)
		}
		peers := map[key.NodePublic]*ipnstate.PeerStatus{}
		for _, dev := range []string{ownerID.DeviceID, kimDev.DeviceID} {
			peers[key.NewNode().Public()] = &ipnstate.PeerStatus{ID: tailcfg.StableNodeID(dev), Online: true}
		}
		r.d.node("coach").lcStat = func(context.Context) (*ipnstate.Status, error) {
			return &ipnstate.Status{BackendState: "Running", Peer: peers}, nil
		}
		from := r.requests()
		r.d.syncOnce()
		r.clock.add(relistAfter)
		r.d.syncOnce()
		if !r.d.sh.absent("coach", samDev.DeviceID) {
			t.Fatal("two reads relistAfter apart lacked Sam's device, which isn't absent")
		}
		r.live(time.Hour)
		r.samHolds(from)
	})
	t.Run("the registry isn't restored", func(t *testing.T) {
		// Sam's tablet has no registration, as after a push.json lost before the backup, and
		// the restored ledger holds Sam's copy there, not the removal. A phone with no
		// registration loses its copy from the relay, but not while it's a guest's in doubt:
		// that would take the removal with it.
		r := restoreScene(t, false, "push.json")
		from := r.requests()
		r.live(time.Hour)
		r.samHolds(from)
	})
	t.Run("the restored ledger's times are a month old", func(t *testing.T) {
		// What the phone holds may have come up to the removal, long after what the restored
		// ledger says it was last sent or came to owe, so neither drops the slot by age
		// while Sam is in doubt.
		for _, tc := range []struct {
			name  string
			leave string
			age   func(slot *mailbox.Slot, at time.Time)
		}{
			{"last sent", "push.json", func(slot *mailbox.Slot, at time.Time) { slot.Sent = at }},
			{"owed an off", "", func(slot *mailbox.Slot, at time.Time) {
				slot.Kind, slot.Sum, slot.Owed = mailbox.KindOff, "", at
			}},
		} {
			t.Run(tc.name, func(t *testing.T) {
				r := restoreScene(t, false, tc.leave)
				key := slotOf(t, r.sam.device)
				if err := r.d.pilot.box.ledger.Edit(func(f *mailbox.Record) {
					slot := f.Slots[key]
					tc.age(&slot, r.clock.now().Add(-31*24*time.Hour))
					f.Slots[key] = slot
				}); err != nil {
					t.Fatal(err)
				}
				from := r.requests()
				r.live(time.Hour)
				if kind, _ := r.slotHolds(r.sam); kind != mailbox.KindRemoved && kind != mailbox.KindOff {
					t.Errorf("Sam's slot holds %q", kind)
				}
				if n := r.pushedTo(r.sam, from); n > 0 && tc.leave != "" {
					t.Errorf("Sam's tablet was sent %d pushes", n)
				}
			})
		}
	})
	t.Run("the owner removes Sam again before a month-old owed off lands", func(t *testing.T) {
		// The restore step the docs give. What Sam's tablet holds may have come up to the
		// first removal, so the second's month starts at it, not at the restored ledger's.
		r := restoreScene(t, false)
		key := slotOf(t, r.sam.device)
		if err := r.d.pilot.box.ledger.Edit(func(f *mailbox.Record) {
			slot := f.Slots[key]
			slot.Kind, slot.Sum, slot.Owed = mailbox.KindOff, "", r.clock.now().Add(-31*24*time.Hour)
			f.Slots[key] = slot
		}); err != nil {
			t.Fatal(err)
		}
		r.refusePut(func(name string, _ []byte) *push.Error {
			if name == key {
				return &push.Error{Status: http.StatusServiceUnavailable, Code: push.CodeBusy, RetryAfter: time.Minute}
			}
			return nil
		})
		r.remove(r.d.sh.guestFor(samDev.DeviceID, "coach").Person)
		r.removalsOnTheClock()
		from := r.requests()
		r.live(time.Hour)
		r.samHolds(from)
	})
	t.Run("the ledger is lost after the restore", func(t *testing.T) {
		// The ledger starts over, so it doesn't know Sam's slot holds the removal, and no
		// list ends Sam's record, as with an expired credential. The rebuild's index, which
		// names only what landed since, names Sam's slot all the same: a guest in doubt's
		// slot is neither written nor dropped, so the removal stays for Sam's tablet. Once
		// the owner revokes Sam again, the restore step the docs give, the removal goes
		// again, sealed for the recipient the ledger kept from Sam's registration.
		r := restoreScene(t, false)
		r.loseLedger()
		from := r.requests()
		r.send("coach", kimDev, http.MethodGet, "/", "")
		r.live(25 * time.Hour) // past the rebuild's day
		if indexes(r.scene, from) == 0 {
			t.Fatal("no index went")
		}
		r.samHolds(from)
		if !r.current(r.owner) || !r.current(r.kim) {
			t.Errorf("Alex's copy %q, Kim's %q", r.start(r.owner), r.start(r.kim))
		}
		r.remove(r.d.sh.guestFor(samDev.DeviceID, "coach").Person)
		r.removalsOnTheClock()
		puts := r.putsTo(slotOf(t, r.sam.device))
		r.live(time.Hour)
		if kind, _ := r.slotHolds(r.sam); kind != mailbox.KindRemoved || r.putsTo(slotOf(t, r.sam.device)) == puts {
			t.Errorf("after the revoke Sam's slot holds %q, with %d puts to it", kind, r.putsTo(slotOf(t, r.sam.device))-puts)
		}
	})
	t.Run("no list read", func(t *testing.T) {
		r := restoreScene(t, false)
		from := r.requests()
		r.live(time.Hour)
		r.d.notify(t.Context(), "coach", nil, true, "Hi", "", "/")
		r.samHolds(from)
		if !r.current(r.owner) || r.pushedTo(r.owner, from) == 0 {
			t.Errorf("Alex's phone: copy %q, %d pushes", r.start(r.owner), r.pushedTo(r.owner, from))
		}
		if r.current(r.kim) || r.pushedTo(r.kim, from) > 0 {
			t.Errorf("before the tailnet vouched for Kim's phone: copy %q, %d pushes", r.start(r.kim), r.pushedTo(r.kim, from))
		}
		// Kim's next request is the tailnet's word: the copy comes in the next round.
		r.send("coach", kimDev, http.MethodGet, "/", "")
		r.live(time.Hour)
		if !r.current(r.kim) {
			t.Errorf("after Kim's request, Kim's copy: %q", r.start(r.kim))
		}
		r.samHolds(from)
	})
	t.Run("the first list lacks the device", func(t *testing.T) {
		r := restoreScene(t, false)
		from := r.requests()
		r.sync()
		r.live(time.Hour)
		r.d.notify(t.Context(), "coach", nil, true, "Hi", "", "/")
		r.samHolds(from)
		if !r.current(r.owner) || !r.current(r.kim) || r.pushedTo(r.kim, from) == 0 {
			t.Errorf("Alex's copy %q, Kim's %q and %d pushes, after a list holding Kim's phone", r.start(r.owner), r.start(r.kim), r.pushedTo(r.kim, from))
		}
	})
	t.Run("the credential expired", func(t *testing.T) {
		for _, up := range []bool{true, false} {
			t.Run(map[bool]string{true: "app nodes' maps read", false: "app nodes' maps unread"}[up], func(t *testing.T) {
				r := restoreScene(t, false)
				if err := os.Remove(credentialsPath(r.d.configPath)); err != nil {
					t.Fatal(err)
				}
				// Kim's phone in the map, and Sam's tablet only with its key expired, as no
				// tailnet holds a deleted device.
				peers := map[key.NodePublic]*ipnstate.PeerStatus{
					key.NewNode().Public(): {ID: tailcfg.StableNodeID(kimDev.DeviceID), Online: true},
					key.NewNode().Public(): {ID: tailcfg.StableNodeID(samDev.DeviceID), Expired: true},
				}
				r.d.node("coach").lcStat = func(context.Context) (*ipnstate.Status, error) {
					if !up {
						return nil, errors.New("not running")
					}
					return &ipnstate.Status{BackendState: "Running", Peer: peers}, nil
				}
				from := r.requests()
				r.d.syncOnce()
				r.live(time.Hour)
				r.samHolds(from)
				if !r.current(r.owner) {
					t.Errorf("Alex's copy: %q", r.start(r.owner))
				}
				if r.current(r.kim) != up {
					t.Errorf("Kim's copy: %q", r.start(r.kim))
				}
				if kind, _ := r.slotHolds(r.kim); kind != mailbox.KindCopy {
					t.Errorf("Kim's slot holds %q", kind)
				}
			})
		}
	})
}

// One list that lacks a guest's device, as an incomplete one may, neither forgets the guest
// nor sends their phone a removal: it holds their copy back until the tailnet vouches for
// the device again, at the next list holding it or the next request it makes.
func TestMailboxAnIncompleteListForgetsNoGuest(t *testing.T) {
	s := newScene(t, keepWarmEveryone)
	f := s.tailnet()
	owner := s.phone("coach", ownerID, "Alex", "a1", true)
	kim := s.guest("coach", "Kim", kimDev)
	phone := s.phone("coach", kimDev, "Kim", "c3", true)
	s.converged()
	f.Mu.Lock()
	f.Devices = []tsapi.Device{{ID: "c", NodeID: "ncoach"}}
	f.Mu.Unlock()
	s.sync()
	s.write("coach")
	s.live(time.Hour)
	if s.d.sh.guestFor(kimDev.DeviceID, "coach") == nil || len(s.d.pilot.reg.For("coach", func(reg push.Registration) bool { return reg.Device == kimDev.DeviceID })) == 0 {
		t.Fatalf("one list lacking %s's phone forgot them", kim)
	}
	if kind, _ := s.slotHolds(phone); kind != mailbox.KindCopy || s.current(phone) {
		t.Errorf("after a list lacking Kim's phone, Kim's slot holds %q, current %v", kind, s.current(phone))
	}
	if !s.current(owner) {
		t.Errorf("Alex's copy: %q", s.start(owner))
	}
	f.Mu.Lock()
	f.Devices = append(f.Devices, tsapi.Device{ID: "k", NodeID: kimDev.DeviceID, Tags: []string{guestTag}, Authorized: true})
	f.Mu.Unlock()
	s.clock.add(relistAfter)
	time.Sleep(50 * time.Millisecond) // past the first list's step of Windows' clock, by which syncs go
	s.sync()
	s.converged()
}

// A list that comes while a guest's copy is built, lacking their device, keeps that copy
// from going: the round checks again just before it does (stillReaches). The next start
// holds it back too, until the tailnet vouches for the device again.
func TestMailboxAListMidRoundHoldsTheCopyBack(t *testing.T) {
	s := newScene(t, keepWarmEveryone)
	f := s.tailnet()
	s.phone("coach", ownerID, "Alex", "a1", true)
	s.guest("coach", "Kim", kimDev)
	phone := s.phone("coach", kimDev, "Kim", "c3", true)
	s.converged()
	f.Mu.Lock()
	f.Devices = []tsapi.Device{{ID: "c", NodeID: "ncoach"}}
	f.Mu.Unlock()
	a := s.apps["coach"]
	listed := false
	a.mu.Lock()
	a.afterCopy = func(string) {
		if !listed {
			listed = true
			s.d.syncOnce()
		}
	}
	a.mu.Unlock()
	s.write("coach")
	s.live(time.Hour)
	if !listed {
		t.Fatal("no copy was built")
	}
	if s.current(phone) {
		t.Error("the copy built while a list lacking Kim's phone came went to it")
	}
	s.startUnlisted()
	s.live(time.Hour)
	if s.current(phone) {
		t.Error("the start after it sent Kim's phone the copy before the tailnet vouched for it")
	}
}

// A starter goes only to an invite whose key the tailnet showed since the start: a restored
// invite canceled after the backup, whose key is gone, never gets its starter back.
func TestMailboxRestoredStateSendsACanceledInviteNoStarter(t *testing.T) {
	for _, cancel := range []bool{false, true} {
		t.Run(map[bool]string{false: "open", true: "canceled after the backup"}[cancel], func(t *testing.T) {
			r := restoreScene(t, cancel)
			r.live(time.Hour)
			if r.starterOf(r.lee) != nil && cancel {
				t.Fatal("before any list, the canceled invite's starter came back")
			}
			r.sync()
			r.live(time.Hour)
			if got := r.starterOf(r.lee) != nil; got == cancel {
				t.Errorf("after the first list, Lee's starter on the relay: %v", got)
			}
		})
	}
}

// removalsOnTheClock puts the guest records' removal times, which a removal takes from the
// wall clock, on the scene's clock.
func (s *scene) removalsOnTheClock() {
	now := s.clock.now()
	s.d.sh.mu.Lock()
	defer s.d.sh.mu.Unlock()
	for i := range s.d.sh.st.Guests {
		if g := &s.d.sh.st.Guests[i]; g.RemovedAt != nil && g.RemovedAt.After(now) {
			g.RemovedAt = &now
		}
	}
}

// indexes is how many indexes went since request from.
func indexes(s *scene, from int) int {
	s.relay.mu.Lock()
	defer s.relay.mu.Unlock()
	n := 0
	for _, c := range s.relay.requests[from:] {
		if c.Path == "/v1/box/index" {
			n++
		}
	}
	return n
}

// A ledger that starts over at a start, before the tailnet vouches for a guest's device,
// neither writes nor drops that guest's slot, and keeps its recipient from the
// registration. The index past the rebuild's day names the slot, so a removal there stays,
// but a copy there loses the bodies the ledger never knew (the redesign doc's residual):
// the phone keeps the copy it holds, and the slot takes a new one once the tailnet vouches
// for the guest.
func TestMailboxARebuildKeepsADoubtedGuestsSlot(t *testing.T) {
	type rebuild struct {
		*scene
		owner, kim, sam *phone
		samSlot         string
		from            int // the relay's requests as Kim's vouch came
	}
	start := func(t *testing.T) *rebuild {
		s := newScene(t, keepWarmEveryone)
		r := &rebuild{scene: s, owner: s.phone("coach", ownerID, "Alex", "a1", true)}
		s.guest("coach", "Kim", kimDev)
		r.kim = s.phone("coach", kimDev, "Kim", "c3", true)
		s.guest("coach", "Sam", samDev)
		r.sam = s.phone("coach", samDev, "Sam", "b2", true)
		s.converged()
		kimSlot := slotOf(t, r.kim.device)
		r.samSlot = slotOf(t, r.sam.device)
		if err := os.Remove(filepath.Join(s.d.stateDir, "mailbox.json")); err != nil {
			t.Fatal(err)
		}
		s.startUnlisted()
		puts := s.putsTo(kimSlot)
		s.live(2 * time.Minute)
		if !s.current(r.owner) || !s.current(r.kim) || s.putsTo(kimSlot) != puts {
			t.Fatalf("before the vouch: Alex's copy %q, Kim's %q, %d puts to Kim's slot", s.start(r.owner), s.start(r.kim), s.putsTo(kimSlot)-puts)
		}
		// Kim's request is the tailnet's word for Kim's phone, not Sam's.
		s.send("coach", kimDev, http.MethodGet, "/", "")
		r.from = s.requests()
		s.live(time.Hour)
		if !s.current(r.kim) || s.putsTo(kimSlot) == puts {
			t.Fatalf("after the vouch: Kim's copy %q, %d puts to Kim's slot", s.start(r.kim), s.putsTo(kimSlot)-puts)
		}
		if kept := s.d.pilot.box.ledger.Read().Slots[r.samSlot]; !kept.RecipientOnly() || kept.For == nil {
			t.Fatalf("the ledger holds %+v for Sam's slot", kept)
		}
		return r
	}
	// whole is whether the relay holds p's copy as the app answers it now, with every body
	// its manifest names.
	whole := func(r *rebuild, p *phone) bool {
		man := r.manifest(p)
		return man.Kind == mailbox.KindCopy && !slices.ContainsFunc(man.Entries, func(e mailbox.Entry) bool {
			return r.relay.object(push.BoxBody+"/"+e.Chunk) == nil
		}) && r.current(p)
	}
	// ended fails unless the rebuild ended with an index since Kim's vouch.
	ended := func(t *testing.T, r *rebuild) {
		t.Helper()
		if rec := r.d.pilot.box.ledger.Read(); rec.Rebuilding != nil || indexes(r.scene, r.from) == 0 {
			t.Fatalf("the rebuild didn't end: rebuilding %v, %d indexes", rec.Rebuilding != nil, indexes(r.scene, r.from))
		}
	}
	// named is whether the last index named key.
	named := func(r *rebuild, key string) bool {
		r.d.pilot.box.mu.Lock()
		defer r.d.pilot.box.mu.Unlock()
		return slices.Contains(r.d.pilot.box.indexed, key)
	}

	t.Run("Sam stays in doubt", func(t *testing.T) {
		r := start(t)
		chunks := r.manifest(r.sam).Entries
		r.live(24 * time.Hour) // past the rebuild's day
		ended(t, r)
		if !whole(r, r.owner) || !whole(r, r.kim) {
			t.Errorf("Alex's copy whole %v, Kim's %v", whole(r, r.owner), whole(r, r.kim))
		}
		if !named(r, r.samSlot) || r.relay.object(r.samSlot) == nil {
			t.Errorf("Sam's slot: named by the last index %v, on the relay %v", named(r, r.samSlot), r.relay.object(r.samSlot) != nil)
		}
		if r.relay.object(push.BoxBody+"/"+chunks[0].Chunk) != nil {
			t.Error("the relay still holds the start page of Sam's copy from before")
		}
	})
	t.Run("Sam is vouched for later", func(t *testing.T) {
		r := start(t)
		r.live(3 * 24 * time.Hour)
		ended(t, r)
		puts := r.putsTo(r.samSlot)
		r.send("coach", samDev, http.MethodGet, "/", "")
		r.live(time.Hour)
		if r.putsTo(r.samSlot) == puts || !whole(r, r.sam) {
			t.Fatalf("after Sam's vouch: %d puts to Sam's slot, copy whole %v", r.putsTo(r.samSlot)-puts, whole(r, r.sam))
		}
		for _, e := range r.manifest(r.sam).Entries {
			if !named(r, push.BoxBody+"/"+e.Chunk) {
				t.Errorf("the index left out Sam's %s", e.Path)
			}
		}
		if !named(r, r.samSlot) {
			t.Error("the index left out Sam's slot")
		}
	})
	t.Run("the owner removes Sam", func(t *testing.T) {
		// The removal takes Sam's registration with it, and the ledger that started over
		// never knew Sam's slot: the recipient it kept for the slot is what seals the
		// removal, which the index names from then on.
		r := start(t)
		r.live(2 * 24 * time.Hour)
		guest := r.d.sh.guestFor(samDev.DeviceID, "coach")
		r.remove(guest.Person)
		r.live(time.Hour)
		if kind, _ := r.slotHolds(r.sam); kind != mailbox.KindRemoved || !named(r, r.samSlot) {
			t.Errorf("after Sam's removal, Sam's slot holds %q, named by the last index %v", kind, named(r, r.samSlot))
		}
	})
	t.Run("the owner removes Sam after the first round", func(t *testing.T) {
		// The first round writes Alex's copy ahead, and the recipient is on record before
		// then, so a removal right after it is still sealed for Sam's phone.
		s := newScene(t, keepWarmEveryone)
		s.phone("coach", ownerID, "Alex", "a1", true)
		s.guest("coach", "Sam", samDev)
		sam := s.phone("coach", samDev, "Sam", "b2", true)
		s.converged()
		if err := os.Remove(filepath.Join(s.d.stateDir, "mailbox.json")); err != nil {
			t.Fatal(err)
		}
		s.startUnlisted()
		s.round(time.Minute)
		s.remove(s.d.sh.guestFor(samDev.DeviceID, "coach").Person)
		s.live(2 * time.Hour)
		if kind, _ := s.slotHolds(sam); kind != mailbox.KindRemoved {
			t.Errorf("after Sam's removal, Sam's slot holds %q", kind)
		}
	})
	t.Run("Sam's phone unregisters", func(t *testing.T) {
		// Its recipient stays while the phone may hold a copy from before the ledger
		// started over, as an unnamed slot's does, and goes a month from when it was kept,
		// with the next round, and the slot with it.
		r := start(t)
		kept := r.d.pilot.box.ledger.Read().Slots[r.samSlot]
		if err := r.d.pilot.reg.Keep(func(reg push.Registration) bool { return reg.Device != samDev.DeviceID }); err != nil {
			t.Fatal(err)
		}
		r.live(kept.Sent.Add(mailbox.RevocationKept - time.Hour).Sub(r.clock.now()))
		if slot, ok := r.d.pilot.box.ledger.Read().Slots[r.samSlot]; !ok || slot.For == nil {
			t.Errorf("an hour before its month, the ledger holds %+v for Sam's slot", slot)
		}
		r.live(time.Hour + mailboxBackstop) // past its month, and a round that drops it
		if slot, ok := r.d.pilot.box.ledger.Read().Slots[r.samSlot]; ok || named(r, r.samSlot) || r.relay.object(r.samSlot) != nil {
			t.Errorf("past its month, the ledger holds %+v for Sam's slot, named by the last index %v, on the relay %v", slot, named(r, r.samSlot), r.relay.object(r.samSlot) != nil)
		}
	})
	t.Run("Sam's first copy goes unanswered, then Sam's phone unregisters", func(t *testing.T) {
		// The copy may have landed, so the slot ages from when it was written ahead, not
		// from when its recipient was kept, and keeps that recipient past the kept one's
		// month.
		r := start(t)
		kept := r.d.pilot.box.ledger.Read().Slots[r.samSlot].Sent
		r.live(20 * 24 * time.Hour)
		r.refusePut(func(name string, _ []byte) *push.Error {
			if name == r.samSlot {
				return &push.Error{Status: http.StatusInternalServerError}
			}
			return nil
		})
		r.send("coach", samDev, http.MethodGet, "/", "")
		for i := 0; r.d.pilot.box.ledger.Read().Slots[r.samSlot].Kind != mailbox.KindCopy; i++ {
			if i == 360 {
				t.Fatal("Sam's first copy wasn't written ahead within an hour of the vouch")
			}
			r.tick(10 * time.Second)
		}
		r.refusePut(nil)
		if err := r.d.pilot.reg.Keep(func(reg push.Registration) bool { return reg.Device != samDev.DeviceID }); err != nil {
			t.Fatal(err)
		}
		r.live(kept.Add(mailbox.RevocationKept + mailboxBackstop + time.Hour).Sub(r.clock.now()))
		if slot, ok := r.d.pilot.box.ledger.Read().Slots[r.samSlot]; !ok || slot.For == nil {
			t.Errorf("a month after the recipient was kept, the ledger holds %+v for Sam's slot", slot)
		}
	})
	t.Run("the relay holds nothing for Sam", func(t *testing.T) {
		// Named all the same, which neither fails the index nor puts more than the
		// recipient in the ledger.
		r := start(t)
		r.relay.mu.Lock()
		delete(r.relay.box, r.samSlot) // lost on the relay's side
		r.relay.mu.Unlock()
		r.live(25 * time.Hour)
		ended(t, r)
		if slot := r.d.pilot.box.ledger.Read().Slots[r.samSlot]; !slot.RecipientOnly() || !named(r, r.samSlot) || r.relay.object(r.samSlot) != nil {
			t.Errorf("Sam's slot: the ledger holds %+v, named by the last index %v, on the relay %v", slot, named(r, r.samSlot), r.relay.object(r.samSlot) != nil)
		}
	})
}

// A guest's phone with no registration loses its copy from the relay, but only once the
// tailnet vouches for its device since the start: until then its slot is kept as it is,
// bodies and all.
func TestMailboxAnUnregisteredGuestsCopyWaitsForTheVouch(t *testing.T) {
	s := newScene(t, keepWarmEveryone)
	owner := s.phone("coach", ownerID, "Alex", "a1", true)
	s.guest("coach", "Kim", kimDev)
	kim := s.phone("coach", kimDev, "Kim", "c3", true)
	s.converged()
	held := s.start(kim)
	if err := s.d.pilot.reg.Keep(func(reg push.Registration) bool { return reg.Device != kimDev.DeviceID }); err != nil {
		t.Fatal(err)
	}
	s.startUnlisted()
	s.write("coach") // Alex's copy builds before the vouch, which asks again what Kim's slot wants
	s.live(2 * time.Minute)
	if !s.current(owner) || s.start(kim) != held {
		t.Fatalf("before the vouch: Alex's copy %q, Kim's %q", s.start(owner), s.start(kim))
	}

	s.send("coach", kimDev, http.MethodGet, "/", "")
	s.live(time.Hour)
	key := slotOf(t, kim.device)
	if !s.unnamed(kim) {
		t.Errorf("after the vouch Kim's slot isn't unnamed: %+v", s.d.pilot.box.ledger.Read().Slots[key])
	}
}

// A removed guest's slot leaves the mailbox a month after the removal, however often the
// connector starts again since, each start leaving the guest's device in doubt.
func TestMailboxARemovedGuestsSlotAgesOutAcrossStarts(t *testing.T) {
	s := newScene(t, keepWarmEveryone)
	s.phone("coach", ownerID, "Alex", "a1", true)
	sam := s.guest("coach", "Sam", samDev)
	tablet := s.phone("coach", samDev, "Sam", "b2", true)
	s.converged()
	s.remove(sam)
	s.removalsOnTheClock()
	s.round(mailboxPace)
	if got := s.manifest(tablet).Kind; got != mailbox.KindRemoved {
		t.Fatalf("after the removal Sam's slot holds %q", got)
	}
	for range 3 {
		s.startUnlisted()
		s.live(20 * 24 * time.Hour)
	}
	key := slotOf(t, tablet.device)
	if slot, ok := s.d.pilot.box.ledger.Read().Slots[key]; ok || s.relay.object(key) != nil {
		t.Errorf("60 days after the removal: in the ledger %v (%+v), on the relay %v", ok, slot, s.relay.object(key) != nil)
	}
}

// A person's phones get off together, their phone in doubt included: the round whose build
// finds the app keeps them no copy owes it at the slot it holds too.
func TestMailboxAHeldSlotTakesItsPersonsOff(t *testing.T) {
	s := newScene(t, keepWarmEveryone)
	s.phone("coach", ownerID, "Alex", "a1", true)
	kim := s.guest("coach", "Kim", kimDev)
	tab := Identity{Tagged: true, Tags: []string{guestTag}, DeviceID: "nKimTab", DeviceName: "kim-ipad"}
	res, err := s.d.createInvite(guestRef{Person: kim}, "coach", "terminal", false)
	if err != nil {
		t.Fatal(err)
	}
	link, _ := parseInviteLink(res.Link)
	app, _ := s.d.cfg.Find("coach")
	if code, out := claimApp(t, s.d, tab, link.Key, app); code != 200 {
		t.Fatalf("claim: %d %v", code, out)
	}
	phone := s.phone("coach", kimDev, "Kim", "c3", true)
	tablet := s.phone("coach", tab, "Kim", "d4", true)
	s.converged()
	if err := s.d.pilot.reg.Keep(func(reg push.Registration) bool { return reg.Device != tab.DeviceID }); err != nil {
		t.Fatal(err)
	}
	s.startUnlisted()
	s.send("coach", kimDev, http.MethodGet, "/", "") // the tablet stays in doubt
	a := s.apps["coach"]
	a.mu.Lock()
	a.refuses = "Kim"
	a.mu.Unlock()
	for range 2 {
		s.write("coach")
		s.round(mailboxPace)
	}
	if got, held := s.manifest(phone).Kind, s.manifest(tablet).Kind; got != mailbox.KindOff || held != mailbox.KindOff {
		t.Errorf("after the start page was refused: the phone's slot holds %q, the tablet's %q", got, held)
	}
}

// copyTree copies a file or a folder from to to. A copies store may still be saving into
// the folder: a build saves its member's file, then deletes the bodies no copy names, after
// it answers. So a file gone since its folder was listed is left out, as a backup leaves it.
func copyTree(t *testing.T, from, to string) {
	t.Helper()
	gone := func(path string, err error) bool { return path != from && errors.Is(err, os.ErrNotExist) }
	err := filepath.Walk(from, func(path string, info os.FileInfo, err error) error {
		if gone(path, err) {
			return nil
		}
		if err != nil {
			return err
		}
		rel, _ := filepath.Rel(from, path)
		dst := filepath.Join(to, rel)
		if info.IsDir() {
			return os.MkdirAll(dst, 0o700)
		}
		data, err := jsonfile.ReadFile(path)
		if gone(path, err) {
			return nil
		}
		if err != nil {
			return err
		}
		return os.WriteFile(dst, data, info.Mode().Perm())
	})
	if err != nil {
		t.Fatal(err)
	}
}

// A guest's slot nothing went to since the ledger started over holds only the recipient
// kept from the registration, and a short budget orders it as a phone with no slot: Al's
// and Bartholomew's copies have waited as long, so Al's, the smaller, goes first.
func TestMailboxAKeptRecipientOrdersAsANewPhone(t *testing.T) {
	s, _, guests, _ := shortDay(t, 60, "Al")
	s.keepWarm("coach", keepWarmOwner)
	s.live(time.Hour)
	s.loseLedger()
	s.live(time.Hour)
	al := slotOf(t, guests[0].device)
	if rec := s.d.pilot.box.ledger.Read(); rec.Rebuilding != nil || !rec.Slots[al].RecipientOnly() || rec.Slots[al].For == nil {
		t.Fatalf("setup: rebuilding %v, Al's slot %+v", rec.Rebuilding != nil, rec.Slots[al])
	}
	dev := Identity{Tagged: true, Tags: []string{guestTag}, DeviceID: "nGb", DeviceName: "guest-b-iphone"}
	s.guest("coach", "Bartholomew Maximilian Fitzgerald-Longworth", dev)
	bart := s.phone("coach", dev, "Bartholomew Maximilian Fitzgerald-Longworth", "c0b0", true)
	day := s.clock.now().UTC().Truncate(24 * time.Hour)
	s.relay.mu.Lock()
	s.relay.writes = s.relay.wrote[day] + 6
	s.relay.mu.Unlock()
	s.write("coach")
	s.live(mailboxPace) // a pace to hear the writes left
	now := s.clock.now()
	s.clock.add(relayPace(now).Add(mailboxPace + time.Minute).Sub(now))
	s.keepWarm("coach", keepWarmEveryone)
	s.send("coach", Identity{Tagged: true, Tags: []string{guestTag}, DeviceID: "nG0", DeviceName: "guest-0-iphone"}, http.MethodGet, "/", "")
	s.send("coach", dev, http.MethodGet, "/", "")
	s.live(2 * time.Minute)
	if s.relay.object(al) == nil || s.relay.object(slotOf(t, bart.device)) != nil {
		t.Errorf("Al's copy went %v, Bartholomew's %v: want Al's alone", s.relay.object(al) != nil, s.relay.object(slotOf(t, bart.device)) != nil)
	}
}
