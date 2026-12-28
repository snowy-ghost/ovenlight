package main

import (
	"bufio"
	"bytes"
	"cmp"
	"encoding/json"
	"errors"
	"fmt"
	"log"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"slices"
	"strconv"
	"strings"
	"testing"
	"time"

	"github.com/snowy-ghost/ovenlight/connector/internal/jsonfile"
	"github.com/snowy-ghost/ovenlight/connector/internal/mailbox"
	"github.com/snowy-ghost/ovenlight/connector/internal/policy"
	"github.com/snowy-ghost/ovenlight/connector/internal/push"
	"github.com/snowy-ghost/ovenlight/connector/internal/tsapi"
	"github.com/snowy-ghost/ovenlight/connector/internal/tsapi/tsapitest"
)

// These tests lose a file, or put an older one back, and check that nothing is taken from
// anyone for it, while a removal on record still takes the app away.

// lostListDaemon is a connector that shares coach and notes, with Sam a guest of coach, an
// open invite to coach for Kim, copies of coach, its phones registered and its token out.
func lostListDaemon(t *testing.T) (d *daemon, token string, calls func() []string) {
	t.Helper()
	d, f := testDaemon(t)
	d.nodes["coach"].setOwner(d.cfg.Owner)
	addApp(d, App{Name: "Notes", Slug: "notes", Port: 4318, Shareable: true})
	if err := d.serveNotify(); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { close(d.stopping()) })
	sam := claimSam(t, d)
	if _, err := d.createInvite(guestRef{To: "Kim"}, "coach", "terminal", false); err != nil {
		t.Fatal(err)
	}
	register(d.nodes["coach"], ownerID, newDevice(t, "a1").body(true))
	register(d.nodes["coach"], samDev, newDevice(t, "b2").body(true))
	if n := len(d.pilot.reg.All()); n != 2 {
		t.Fatalf("%d phones registered, want 2", n)
	}
	d.nodes["coach"].copies.Record(t.Context(), sam, "/", "")
	d.nodes["coach"].copies.Flush()
	f.Mu.Lock()
	f.Devices = []tsapi.Device{{ID: "c", NodeID: "ncoach", Tags: []string{policy.AppTag("coach")}, Authorized: true},
		{ID: "n", NodeID: "nnotes", Tags: []string{policy.AppTag("notes")}, Authorized: true},
		{ID: "1", NodeID: ownerID.DeviceID, User: ownerID.Login, Authorized: true},
		{ID: "9", NodeID: "nSam", Tags: []string{guestTag}, Authorized: true}}
	from := len(f.Requests)
	f.Mu.Unlock()
	return d, strings.TrimPrefix(d.notifyEnv("coach")[1], "OVENLIGHT_NOTIFY_TOKEN="), func() (changes []string) {
		f.Mu.Lock()
		defer f.Mu.Unlock()
		for _, r := range f.Requests[from:] {
			if !strings.HasPrefix(r, "GET ") {
				changes = append(changes, r)
			}
		}
		return changes
	}
}

// has reports what of coach's people is still there: Sam, Kim's invite, the copies, the
// phones' registrations and the notify token.
func has(d *daemon, token string) (left []string) {
	if d.sh.guestFor("nSam", "coach") != nil {
		left = append(left, "guest")
	}
	if len(d.guestList().Invites) == 1 {
		left = append(left, "invite")
	}
	if _, err := os.Stat(filepath.Join(d.stateDir, "copies", "coach")); err == nil {
		left = append(left, "copies")
	}
	for _, reg := range d.pilot.reg.All() {
		left = append(left, map[bool]string{true: "owner's phone", false: "guest's phone"}[reg.Owner])
	}
	if _, ok := d.pilot.tokenApp(token); ok {
		left = append(left, "token")
	}
	// The owner's phones delete an app this no longer lists.
	if slices.ContainsFunc(d.appViews(), func(v appView) bool { return v.Slug == "coach" }) {
		left = append(left, "app on the owner's phone")
	}
	return left
}

func TestALostAppListTakesNothing(t *testing.T) {
	all := []string{"guest", "invite", "copies", "owner's phone", "guest's phone", "token", "app on the owner's phone"}
	for name, list := range map[string]func(d *daemon) *Config{
		// config.json was lost and notes published again.
		"lost": func(d *daemon) *Config { return &Config{Owner: d.cfg.Owner, Apps: d.cfg.Apps[1:]} },
		// An older one was put back, from after an earlier coach was unpublished.
		"older": func(d *daemon) *Config {
			return &Config{Owner: d.cfg.Owner, Apps: d.cfg.Apps[1:], Unpublished: map[string]time.Time{"coach": time.Now().Add(-24 * time.Hour)}}
		},
	} {
		t.Run(name, func(t *testing.T) {
			d, token, calls := lostListDaemon(t)
			whole := &Config{Owner: d.cfg.Owner, Apps: slices.Clone(d.cfg.Apps)}
			if err := list(d).Save(d.configPath); err != nil {
				t.Fatal(err)
			}
			if err := d.reload(); err != nil {
				t.Fatal(err)
			}
			d.background.Wait()
			d.syncOnce()
			d.syncOnce()
			if left := has(d, token); !slices.Equal(left, all) {
				t.Errorf("left of coach's: %q, want %q", left, all)
			}
			if c := calls(); len(c) != 0 {
				t.Errorf("changed the tailnet: %q", c)
			}
			if d.node("coach") != nil {
				t.Error("still serving an app the list doesn't have")
			}
			// Nothing of the app reaches anyone meanwhile.
			for _, reg := range d.pilot.reg.All() {
				if !reg.Owner && d.reachesApp(d.config())(reg) {
					t.Error("a guest's phone still reaches the app")
				}
			}

			// An unpublish is on record, and takes it all at once.
			saveUnpublished(t, &daemon{configPath: d.configPath, cfg: *whole}, "coach")
			if err := d.reload(); err != nil {
				t.Fatal(err)
			}
			d.background.Wait()
			d.syncOnce()
			if left := has(d, token); len(left) != 0 {
				t.Errorf("left of coach's once unpublished: %q", left)
			}
			if c := calls(); !slices.ContainsFunc(c, func(r string) bool { return strings.HasPrefix(r, http.MethodDelete) && strings.HasSuffix(r, "/nSam") }) {
				t.Errorf("Sam's device wasn't deleted: %q", c)
			}
		})
	}
}

// readConn is a connection already read into r.
type readConn struct {
	net.Conn
	r *bufio.Reader
}

func (c readConn) Read(p []byte) (int, error) { return c.r.Read(p) }

// unpublishWith runs the unpublish command's own steps for coach against d, and calls
// before between the save and d's reload.
func unpublishWith(t *testing.T, d *daemon, before func()) {
	t.Helper()
	was := fromTerminal
	t.Cleanup(func() { fromTerminal = was })
	fromTerminal = func() bool { return true }
	if err := d.cfg.Save(d.configPath); err != nil {
		t.Fatal(err)
	}
	state, err := os.MkdirTemp("", "ol") // the command's own, as d's is too long for the socket
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { os.RemoveAll(state) })
	ln, err := listenControl(socketPath(state))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { ln.Close() })
	serveEach(ln, func(c net.Conn) {
		r := bufio.NewReader(c)
		if _, err := r.Peek(1); err != nil {
			return // the command's look at who listens, which asks nothing
		}
		before()
		d.handleControl(readConn{c, r})
	})
	if _, reloadErr, err := unpublishApp(&paths{config: d.configPath, state: state}, "coach"); err != nil || reloadErr != nil {
		t.Fatal(err, reloadErr)
	}
	d.background.Wait()
}

// An app unpublished with the clock set back since the connector read its list goes with
// all it has, also what it gained until the reload.
func TestAnUnpublishNeedsNoClock(t *testing.T) {
	d, token, _ := lostListDaemon(t)
	var logs bytes.Buffer
	log.SetOutput(&logs)
	t.Cleanup(func() { log.SetOutput(os.Stderr) })
	unpublishWith(t, d, func() {
		d.mu.Lock()
		d.loadedAt = time.Now().Add(10 * time.Minute)
		d.mu.Unlock()
		lee, err := d.createInvite(guestRef{To: "Lee"}, "coach", "terminal", false)
		if err != nil {
			t.Error(err)
			return
		}
		link, _ := parseInviteLink(lee.Link)
		if code, out := claim(t, d, leeDev, link.Key); code != http.StatusOK {
			t.Errorf("joining: %d %v", code, out)
		}
		if _, err := d.createInvite(guestRef{To: "Ana"}, "coach", "terminal", false); err != nil {
			t.Error(err)
		}
	})
	log.SetOutput(os.Stderr) // so what was logged can be read
	if left := has(d, token); len(left) != 0 || d.sh.guestFor(leeDev.DeviceID, "coach") != nil || len(d.guestList().Invites) != 0 {
		t.Errorf("left of coach's: %q, guests and invites %+v", left, d.guestList())
	}
	if got := logs.String(); !strings.Contains(got, "[coach] unpublished\n") || strings.Contains(got, "isn't in the app list") {
		t.Errorf("logged:\n%s", got)
	}
}

// A reload that names no app, as an older command's, or whose request was lost, goes by the
// times: one equal to the last read's is of an unpublish since.
func TestAnUnpublishInTheSameClockStep(t *testing.T) {
	d, token, _ := lostListDaemon(t)
	saveUnpublished(t, d, "coach")
	cfg, err := LoadConfig(d.configPath)
	if err != nil {
		t.Fatal(err)
	}
	d.loadedAt = cfg.Unpublished["coach"]
	d.sh.st.Guests[0].ClaimedAt = d.loadedAt.Add(time.Millisecond)
	if err := d.reload(); err != nil {
		t.Fatal(err)
	}
	d.background.Wait()
	if left := has(d, token); len(left) != 0 {
		t.Errorf("left of coach's: %q", left)
	}
}

// Of two unpublishes with the clock set back, the second's reload can come first. It leaves
// the other app's things, and that one's own reload takes them.
func TestTwoUnpublishesReloadInEitherOrder(t *testing.T) {
	d, token, _ := lostListDaemon(t)
	d.loadedAt = time.Now().Add(10 * time.Minute)
	d.sh.st.Guests[0].ClaimedAt = d.loadedAt
	saveUnpublished(t, d, "coach", "notes")
	for _, c := range []struct {
		named string
		left  bool
	}{{"notes", true}, {"coach", false}} {
		if err := d.reload(c.named); err != nil {
			t.Fatal(err)
		}
		d.background.Wait()
		if left := has(d, token); slices.Contains(left, "guest") != c.left || !c.left && len(left) != 0 {
			t.Errorf("after the reload for %s: left of coach's: %q", c.named, left)
		}
	}
}

// A named app is taken for unpublished only by its record: one listed again, or missing
// with none, keeps everything, as does another app an older list lacks.
func TestANamedUnpublishNeedsItsRecord(t *testing.T) {
	for name, c := range map[string]struct {
		named string
		list  func(d *daemon) *Config
	}{
		"listed again": {"coach", func(d *daemon) *Config { return &d.cfg }},
		"no record":    {"coach", func(d *daemon) *Config { return &Config{Owner: d.cfg.Owner, Apps: d.cfg.Apps[1:]} }},
		"another app": {"diary", func(d *daemon) *Config {
			return &Config{Owner: d.cfg.Owner, Apps: d.cfg.Apps[1:], Unpublished: map[string]time.Time{"coach": t0, "diary": time.Now()}}
		}},
	} {
		t.Run(name, func(t *testing.T) {
			d, token, _ := lostListDaemon(t)
			before := has(d, token)
			if err := c.list(d).Save(d.configPath); err != nil {
				t.Fatal(err)
			}
			if err := d.reload(c.named); err != nil {
				t.Fatal(err)
			}
			d.background.Wait()
			if left := has(d, token); !slices.Equal(left, before) {
				t.Errorf("left of coach's: %q, want %q", left, before)
			}
		})
	}
}

// saveAsOlder saves the app list as a connector from before unpublished.json does.
func saveAsOlder(t *testing.T, path string, apps ...App) {
	t.Helper()
	if err := jsonfile.Save(path, map[string]any{"apps": apps, "owner": "alex@example.com"}); err != nil {
		t.Fatal(err)
	}
}

// An unpublish outlasts the saves of an older connector, as from a coding agent's session
// that was open during the update, or after a rollback.
func TestAnUnpublishOutlastsAnOlderSave(t *testing.T) {
	d, token, _ := lostListDaemon(t)
	coach, notes := d.cfg.Apps[0], d.cfg.Apps[1]
	saveUnpublished(t, d, "coach") // with the connector not running
	saveAsOlder(t, d.configPath, notes)
	reload := func() {
		t.Helper()
		if err := d.reload(); err != nil {
			t.Fatal(err)
		}
		d.background.Wait()
	}
	reload()
	if left := has(d, token); len(left) != 0 {
		t.Fatalf("left of coach's: %q", left)
	}

	// The older one publishes coach again, and Lee joins. The earlier unpublish, still in
	// the file, mustn't take that away once the list is lost.
	time.Sleep(50 * time.Millisecond) // past the unpublish's step of Windows' clock
	addApp(d, coach)                  // its node, as a real one takes seconds to close
	saveAsOlder(t, d.configPath, coach, notes)
	reload()
	d.sh.mu.Lock()
	d.sh.st.Guests = append(d.sh.st.Guests, Guest{DeviceID: leeDev.DeviceID, Person: "p-lee", Name: "Lee", App: "coach", ClaimedAt: time.Now()})
	d.sh.mu.Unlock()
	saveAsOlder(t, d.configPath, notes)
	reload()
	if d.sh.guestFor(leeDev.DeviceID, "coach") == nil {
		t.Error("an unpublish from before coach was published again took its guest")
	}
}

// The relay still takes an unpublished app's copy back from the owner's phone when an older
// connector saves the list first.
func TestAnOlderSaveStopsNoRemoval(t *testing.T) {
	s := newScene(t, keepWarmOwner)
	p := s.phone("coach", ownerID, "Alex", "a1", true)
	s.round(0)
	s.round(mailboxPace)
	if kind, _ := s.slotHolds(p); kind != mailbox.KindCopy {
		t.Fatalf("the slot holds %q", kind)
	}
	saveUnpublished(t, s.d, "coach")
	for range 2 {
		if err := s.d.reload(); err != nil {
			t.Fatal(err)
		}
		saveAsOlder(t, s.d.configPath)
	}
	s.round(mailboxPace)
	if kind, _ := s.slotHolds(p); kind != mailbox.KindRemoved {
		t.Errorf("the slot holds %q, want the removal", kind)
	}
}

// A save cut short at any file, by a failed write or a crash, leaves coach listed or its
// unpublish on record: never an unpublish the owner was told of forgotten, nor one that
// counts while coach is listed.
func TestASaveCutShortKeepsTheUnpublishRight(t *testing.T) {
	dir := t.TempDir()
	path := filepath.Join(dir, "config.json")
	t.Cleanup(func() { saveFile = jsonfile.Save })
	notes := App{Name: "Notes", Slug: "notes", Port: 4400, Run: "make serve", Dir: dir, KeepWarm: keepWarmOwner}
	coach := App{Name: "Coach", Slug: "coach", Port: 4317, Run: "npm start", Dir: dir, KeepWarm: keepWarmEveryone}
	for _, unpublishing := range []bool{true, false} {
		for _, crash := range []bool{true, false} {
			for cut := range 8 {
				saveFile = jsonfile.Save
				// Diary's record keeps the file there, so it's written, not removed.
				c := &Config{Apps: []App{notes, coach}, Unpublished: map[string]time.Time{"diary": t0}}
				if !unpublishing {
					c.Remove("coach")
				}
				if err := c.Save(path); err != nil {
					t.Fatal(err)
				}
				writes := 0
				saveFile = func(p string, v any) error {
					if writes++; writes == cut+1 {
						if crash {
							panic("crash")
						}
						return errors.New("no space left on device")
					}
					return jsonfile.Save(p, v)
				}
				if unpublishing {
					c.Remove("coach")
				} else {
					c.Upsert(coach)
				}
				var err error
				func() {
					defer func() {
						if recover() != nil {
							err = errors.New("crash")
						}
					}()
					err = c.Save(path)
				}()
				saveFile = jsonfile.Save
				got, lerr := LoadConfig(path)
				if lerr != nil {
					t.Fatal(lerr)
				}
				_, listed := got.Find("coach")
				_, recorded := got.Unpublished["coach"]
				if data, _ := os.ReadFile(unpublishedPath(path)); listed && !crash && unpublishing && strings.Contains(string(data), "coach") {
					t.Errorf("cut at write %d (%v): a failed unpublish stays in the file: %s", cut+1, err, data)
				}
				if listed == recorded || got.Unpublished["diary"].IsZero() || err == nil && listed == unpublishing {
					t.Errorf("unpublishing %v, crash %v, cut at write %d (%v): listed %v, on record %v", unpublishing, crash, cut+1, err, listed, recorded)
				}
			}
		}
	}
}

// With the list lost, a publish keeps the unpublishes on record. With an older list put back
// that still has the app, the app's record doesn't count, and the next save drops it.
func TestUnpublishRecordsOutliveTheList(t *testing.T) {
	path := filepath.Join(t.TempDir(), "config.json")
	coach, notes := App{Name: "Coach", Slug: "coach", Port: 4317}, App{Name: "Notes", Slug: "notes", Port: 4400}
	publishNotes := func() *Config {
		t.Helper()
		if err := UpdateConfig(path, func(c *Config) error { c.Upsert(notes); return nil }); err != nil {
			t.Fatal(err)
		}
		c, err := LoadConfig(path)
		if err != nil {
			t.Fatal(err)
		}
		return c
	}
	if err := (&Config{Unpublished: map[string]time.Time{"coach": t0}}).Save(path); err != nil {
		t.Fatal(err)
	}
	if err := os.Remove(path); err != nil {
		t.Fatal(err)
	}
	if c := publishNotes(); !c.unpublished("coach", t0) {
		t.Errorf("the record went with the list: %v", c.Unpublished)
	}
	saveAsOlder(t, path, coach)
	if c, err := LoadConfig(path); err != nil || len(c.Unpublished) != 0 {
		t.Errorf("listed again, and on record: %v, %v", c.Unpublished, err)
	}
	publishNotes()
	if exists(unpublishedPath(path)) {
		t.Error("the save kept a listed app's record")
	}
}

// A lost or damaged unpublished.json takes nothing away, and no save writes over a damaged one.
func TestALostOrDamagedUnpublishRecordTakesNothing(t *testing.T) {
	for _, damaged := range []string{"", "{", `{"coach": 5}`} {
		d, token, _ := lostListDaemon(t)
		before := has(d, token)
		saveUnpublished(t, d, "coach")
		path := unpublishedPath(d.configPath)
		if damaged == "" {
			if err := os.Remove(path); err != nil {
				t.Fatal(err)
			}
		} else if err := os.WriteFile(path, []byte(damaged), 0o600); err != nil {
			t.Fatal(err)
		}
		if err := d.reload(); err != nil {
			t.Fatal(err)
		}
		d.background.Wait()
		if left := has(d, token); !slices.Equal(left, before) {
			t.Errorf("%q: left of coach's: %q, want %q", damaged, left, before)
		}
		if damaged == "" {
			continue
		}
		err := UpdateConfig(d.configPath, func(c *Config) error { c.Remove("notes"); return nil })
		data, _ := os.ReadFile(path)
		c, _ := LoadConfig(d.configPath)
		if _, listed := c.Find("notes"); err == nil || !strings.HasPrefix(err.Error(), path+": ") || !strings.HasSuffix(err.Error(), ": "+besideAdvice) || string(data) != damaged || !listed {
			t.Errorf("%q: a save says %v, the file holds %q, notes listed %v", damaged, err, data, listed)
		}
	}
}

// An unpublish stays on record with its time until the app is published again, also when
// the app wasn't listed. A later app's guests aren't covered by an earlier app's record.
func TestAnUnpublishIsOnRecord(t *testing.T) {
	path := filepath.Join(t.TempDir(), "config.json")
	coach := App{Name: "Coach", Slug: "coach", Port: 4317}
	c := &Config{Apps: []App{coach}}
	before := time.Now()
	if !c.Remove("coach") || c.Remove("notes") {
		t.Error("Remove misreported what was listed")
	}
	if err := c.Save(path); err != nil {
		t.Fatal(err)
	}
	c, err := LoadConfig(path)
	if err != nil {
		t.Fatal(err)
	}
	for _, slug := range []string{"coach", "notes"} {
		if !c.unpublished(slug, before) || c.unpublished(slug, time.Now().Add(time.Hour)) {
			t.Errorf("%s: unpublished at %v", slug, c.Unpublished[slug])
		}
	}
	if c.unpublished("diary", before) {
		t.Error("an app never heard of counts as unpublished")
	}
	c.Upsert(coach)
	if _, ok := c.Unpublished["coach"]; ok || c.unpublished("coach", before) {
		t.Error("published again, and still unpublished")
	}
}

// A guest list that was lost, or put back from before Sam joined, refuses Sam's phone in
// words that keep the app on it, and keeps Sam's copies, phone and tag. A removal on
// record answers that Sam isn't invited, which takes the app off the phone.
func TestALostGuestListTakesNothing(t *testing.T) {
	removed := t0
	other := Guest{DeviceID: "nSam", Person: "p-sam", Name: "Sam", App: "notes", RemovedAt: &removed}
	coach := Guest{DeviceID: "nSam", Person: "p-sam", Name: "Sam", App: "coach", RemovedAt: &removed}
	is := func(rec *httptest.ResponseRecorder, code string) bool {
		return rec.Code == http.StatusForbidden && rec.Header().Get(errorHeader) == code
	}
	for _, c := range []struct {
		name string
		st   sharingState
	}{{"lost", sharingState{}}, {"older", sharingState{Guests: []Guest{other}}}} {
		t.Run(c.name, func(t *testing.T) {
			d, _, calls := lostListDaemon(t)
			d.sh.mu.Lock()
			d.sh.st = c.st.clone()
			d.sh.mu.Unlock()
			d.nodes["coach"].dropGuest("nSam")
			d.sweepCopies()
			d.syncOnce()
			d.syncOnce()
			rec := getAs(d.nodes["coach"], samDev, "/")
			if !is(rec, codeUnknownCaller) || !strings.Contains(rec.Body.String(), "This computer has no record of your invite. Ask the person who shared this app.") {
				t.Errorf("Sam gets %d %v %s", rec.Code, rec.Header(), rec.Body)
			}
			if _, err := os.Stat(filepath.Join(d.stateDir, "copies", "coach")); err != nil {
				t.Errorf("Sam's copies: %v", err)
			}
			if n := len(d.pilot.reg.All()); n != 2 {
				t.Errorf("%d phones registered, want 2", n)
			}
			if c := calls(); len(c) != 0 {
				t.Errorf("changed the tailnet: %q", c)
			}
			for _, why := range []string{removedByOwner, removedUnpublished, removedDeviceDeleted} {
				coach.RemovedWhy = why
				d.sh.mu.Lock()
				d.sh.st.Guests = []Guest{coach}
				d.sh.mu.Unlock()
				if rec := getAs(d.nodes["coach"], samDev, "/"); !is(rec, codeNotInvited) {
					t.Errorf("removed (%s), Sam gets %d %s", why, rec.Code, rec.Body)
				}
			}
		})
	}
}

// A guest device keeps the tag of an app nothing on record explains, whatever else changes
// for it, while an app the owner takes it off goes at once, and taking the person off
// everything deletes the device.
func TestATagWithNoRecordStays(t *testing.T) {
	coach, notes := policy.GuestTag("coach"), policy.GuestTag("notes")
	d, f := testDaemon(t)
	f.SetPolicy(writtenPolicy(t, "coach", "notes"))
	addApp(d, App{Name: "Notes", Slug: "notes", Port: 4318, Shareable: true})
	sam := strings.TrimPrefix(claimSam(t, d), "guest:")
	d.background.Wait()
	set := func(tags ...string) {
		f.Mu.Lock()
		defer f.Mu.Unlock()
		f.Devices = []tsapi.Device{{ID: "9", NodeID: "nSam", Tags: tags, Authorized: true}, {ID: "c", NodeID: "ncoach", Tags: []string{policy.AppTag("coach")}, Authorized: true},
			{ID: "n", NodeID: "nnotes", Tags: []string{policy.AppTag("notes")}, Authorized: true}}
	}
	tags := func() []string {
		f.Mu.Lock()
		defer f.Mu.Unlock()
		if i := slices.IndexFunc(f.Devices, func(d tsapi.Device) bool { return d.NodeID == "nSam" }); i >= 0 {
			return f.Devices[i].Tags
		}
		return nil
	}
	set(coach, notes)
	d.syncOnce()
	if got := tags(); !slices.Equal(got, []string{coach, notes}) {
		t.Errorf("after a sync: %v", got)
	}
	if _, err := d.revoke("Sam", "coach", false); err != nil {
		t.Fatal(err)
	}
	if got := tags(); !slices.Equal(got, []string{notes}) {
		t.Errorf("taken off coach: %v", got)
	}
	d.syncOnce()
	if got := d.guestList().Unclaimed; len(got) != 1 || got[0].NodeID != "nSam" {
		t.Errorf("listed as unclaimed: %+v", got)
	}

	// An invite moved to someone else leaves the device with nothing of it.
	d.sh.mu.Lock()
	d.sh.st.Guests = []Guest{{DeviceID: "nSam", Person: sam, Name: "Sam", App: "coach"}, {DeviceID: "nPad", Person: sam, Name: "Sam", App: "coach"}}
	d.sh.mu.Unlock()
	set(coach)
	if _, err := d.createInvite(guestRef{Person: sam}, "notes", "terminal", false); err != nil {
		t.Fatal(err)
	}
	if got := tags(); !slices.Equal(got, []string{coach, notes}) {
		t.Errorf("invited to notes: %v", got)
	}
	if _, err := d.moveDevice("nSam", guestRef{To: "Annie"}); err != nil {
		t.Fatal(err)
	}
	if got := tags(); !slices.Equal(got, []string{coach}) {
		t.Errorf("Annie's now: %v", got)
	}

	set(coach, notes)
	d.sh.mu.Lock()
	d.sh.st.Invites = nil
	d.sh.mu.Unlock()
	if _, err := d.revoke("Annie", "", false); err != nil {
		t.Fatal(err)
	}
	if got := tags(); got != nil {
		t.Errorf("taken off everything, the device still has %v", got)
	}
}

// An unpublish on record explains the app's tag on a guest's device, so the sync takes it
// off though the guest list has nothing of it: not from a device that joined since, whose
// tag is a later app's under the slug, and not for an app only missing from the app list.
func TestTheSyncTakesAnUnpublishedAppsTagOff(t *testing.T) {
	coach, notes := policy.GuestTag("coach"), policy.GuestTag("notes")
	at := time.Now()
	for _, c := range []struct {
		name        string
		unpublished map[string]time.Time
		joined      time.Time
		want        []string
	}{
		{"unpublished", map[string]time.Time{"notes": at}, at.Add(-time.Hour), []string{coach}},
		{"unpublished while the connector ran", map[string]time.Time{"notes": always}, at.Add(-time.Hour), []string{coach}},
		{"joined since", map[string]time.Time{"notes": at}, at.Add(time.Hour), []string{coach, notes}},
		{"only missing", nil, at.Add(-time.Hour), []string{coach, notes}},
	} {
		d, f := testDaemon(t)
		claimSam(t, d)
		d.background.Wait()
		d.cfg.Unpublished = c.unpublished
		f.Mu.Lock()
		f.Devices = []tsapi.Device{{ID: "9", NodeID: "nSam", Tags: []string{coach, notes}, Authorized: true, Created: c.joined.UTC().Format(time.RFC3339)},
			{ID: "c", NodeID: "ncoach", Tags: []string{policy.AppTag("coach")}, Authorized: true}}
		f.Mu.Unlock()
		d.syncOnce()
		f.Mu.Lock()
		if got := f.Devices[0].Tags; !slices.Equal(got, c.want) {
			t.Errorf("%s: Sam's device has %v, want %v", c.name, got, c.want)
		}
		f.Mu.Unlock()
	}
}

// The mailbox sends no phone a removal for an app only missing from the app list, or a
// guest from the guest list: its slot stays as it is, by any restart, until what the phone
// may hold has aged out, and once the list is back its copies go on. A removal on record
// goes in the next round.
func TestALostListRevokesNoPhone(t *testing.T) {
	for name, c := range map[string]struct {
		lose    func(s *scene) (putBack func())
		remove  func(s *scene, sam string)
		removed []string // whose phones get the removal then, and none before
	}{
		"app list": {
			lose: func(s *scene) func() {
				apps, n := slices.Clone(s.d.cfg.Apps), s.d.node("coach")
				s.d.mu.Lock()
				defer s.d.mu.Unlock()
				s.d.cfg.Apps = nil
				delete(s.d.nodes, "coach")
				return func() {
					s.d.mu.Lock()
					defer s.d.mu.Unlock()
					s.d.cfg.Apps, s.d.nodes["coach"] = apps, n
				}
			},
			remove: func(s *scene, _ string) {
				s.d.mu.Lock()
				defer s.d.mu.Unlock()
				s.d.cfg.Remove("coach")
			},
			removed: []string{"Alex", "Sam"},
		},
		"guest list": {
			lose: func(s *scene) func() {
				s.d.sh.mu.Lock()
				defer s.d.sh.mu.Unlock()
				was := s.d.sh.st.Guests
				s.d.sh.st.Guests = nil
				return func() {
					s.d.sh.mu.Lock()
					defer s.d.sh.mu.Unlock()
					s.d.sh.st.Guests = was
				}
			},
			remove:  func(s *scene, sam string) { s.remove(sam) },
			removed: []string{"Sam"},
		},
	} {
		for _, long := range []bool{false, true} {
			t.Run(name+map[bool]string{true: " for a month"}[long], func(t *testing.T) {
				s := newScene(t, keepWarmEveryone)
				phones := []*phone{s.phone("coach", ownerID, "Alex", "a1", true)}
				sam := s.guest("coach", "Sam", samDev)
				phones = append(phones, s.phone("coach", samDev, "Sam", "b2", true))
				kim := s.invite("coach", "Kim")
				s.converged()
				starter := s.relay.object(kim.object)
				s.refusePut(func(name string, object []byte) *push.Error {
					for _, p := range phones {
						if slices.Contains(c.removed, p.name) && name == slotOf(t, p.device) && !isCopy(p.device, object) {
							t.Errorf("%s's phone was sent a revocation with none on record", p.name)
						}
					}
					return nil
				})

				putBack := c.lose(s)
				s.d.sweepPush(nil)
				s.live(30 * time.Minute)
				s.restart()
				s.live(30 * time.Minute)
				if long {
					s.clock.add(mailbox.RevocationKept)
					s.live(30 * time.Minute)
					if s.relay.object(slotOf(t, phones[1].device)) != nil {
						t.Error("the slot no phone keeps a copy from that long stayed")
					}
					return
				}
				if !bytes.Equal(s.relay.object(kim.object), starter) {
					t.Error("the open invite's starter changed")
				}

				putBack()
				s.restart()
				s.write("coach")
				s.converged()

				s.refusePut(nil)
				c.remove(s, sam)
				s.d.sweepPush(nil)
				s.round(time.Minute)
				for _, p := range phones {
					want := map[bool]string{true: mailbox.KindRemoved, false: mailbox.KindCopy}[slices.Contains(c.removed, p.name)]
					if got := s.manifest(p); got.Kind != want {
						t.Errorf("%s's phone, once removed on record, holds %q, want %q", p.name, got.Kind, want)
					}
				}
			})
		}
	}
}

// recordsFixture is a computer whose connector isn't running and whose app list holds only
// notes, while Sam (on two phones), Kim and an open invite still have recipe-box. answers
// are typed one at each prompt, at a terminal.
func recordsFixture(t *testing.T, cfg *Config, answers ...string) (p *paths, f *tsapitest.Fake) {
	t.Helper()
	t.Setenv("HOME", t.TempDir())
	t.Setenv("OVENLIGHT_DEV", "1") // the fake API is plain http
	f = tsapitest.New()
	t.Cleanup(f.Close)
	f.Devices = []tsapi.Device{{ID: "1", NodeID: "nMBP", User: "alex@example.com", Authorized: true},
		{ID: "2", NodeID: "nRecipes", Name: "recipe-box.tail1.ts.net", Hostname: "recipe-box", Tags: []string{policy.AppTag("recipe-box")}, Authorized: true}}
	state, err := os.MkdirTemp("", "ol")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { os.RemoveAll(state) })
	p = &paths{config: filepath.Join(t.TempDir(), "config.json"), state: state}
	writeNodeID(t, state, "recipe-box", "nRecipes")
	since := time.Now().Add(-time.Hour)
	err = jsonfile.Save(sharingPath(state), sharingState{
		Guests: []Guest{{DeviceID: "nSam", Person: "p1", Name: "Sam", App: "recipe-box", ClaimedAt: since},
			{DeviceID: "nSam2", Person: "p1", Name: "Sam", App: "recipe-box", ClaimedAt: since},
			{DeviceID: "nKim", Person: "p2", Name: "Kim", App: "recipe-box", ClaimedAt: since}},
		Invites: []Invite{{ID: "i1", To: "Pat", App: "recipe-box", State: inviteSent, Created: since, Expires: time.Now().Add(time.Hour)}}})
	if err == nil {
		err = cfg.Save(p.config)
	}
	if err == nil {
		err = tsapi.SaveCredentials(credentialsPath(p.config), f.TokenCredentials())
	}
	if err != nil {
		t.Fatal(err)
	}
	wasTerminal, wasStdin, wasDiscard := fromTerminal, os.Stdin, discardTypedAhead
	r, w, err := os.Pipe()
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		fromTerminal, os.Stdin, discardTypedAhead = wasTerminal, wasStdin, wasDiscard
		r.Close()
		w.Close()
	})
	fromTerminal, os.Stdin = func() bool { return true }, r
	discardTypedAhead = func() {
		answer := "no"
		if len(answers) > 0 {
			answer, answers = answers[0], answers[1:]
		}
		w.WriteString(answer + "\n")
	}
	return p, f
}

func notesOnly() *Config {
	return &Config{Owner: "alex@example.com", OwnerLabel: "Alex", Apps: []App{{Name: "Notes", Slug: "notes", Port: 4318, Shareable: true}}}
}

// Publishing an app that is missing from the list gives it back to the guests it still
// has, so a person at a terminal says yes to it, and no agent can.
func TestPublishAgainAsksFirst(t *testing.T) {
	app := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		fmt.Fprint(w, "<!doctype html><title>Recipe Box</title>")
	}))
	defer app.Close()
	port := app.Listener.Addr().(*net.TCPAddr).Port
	const asked = "recipe-box isn't in your app list, but it still has 2 guests and 1 open invite. Type yes to publish it for them again as Recipe Box: "
	args := func(p *paths, more ...string) []string {
		return append([]string{"--config", p.config, "--state", p.state, "--name", "Recipe Box", "--slug", "recipe-box", "--port", strconv.Itoa(port)}, more...)
	}
	listed := func(p *paths) (App, bool) {
		cfg, err := LoadConfig(p.config)
		if err != nil {
			t.Fatal(err)
		}
		return cfg.Find("recipe-box")
	}

	p, _ := recordsFixture(t, notesOnly(), "no")
	out, _, err := captureOutput(t, func() error { return cmdPublish(args(p)) })
	if _, ok := listed(p); err != nil || ok || out != asked+"Nothing changed. To publish it without them, run ovenlight unpublish recipe-box"+pathFlags(p)+" first.\n" {
		t.Errorf("answered no: %v, listed %v\n%s", err, ok, out)
	}

	fromTerminal = func() bool { return false }
	_, _, err = captureOutput(t, func() error { return cmdPublish(args(p)) })
	if want := "recipe-box still has 2 guests and 1 open invite from before, so it can only be published again in a terminal: "; err == nil || !strings.HasPrefix(err.Error(), want) ||
		!strings.HasSuffix(err.Error(), terminalCommand("publish", args(p))) {
		t.Errorf("without a terminal: %v", err)
	}
	if _, err := callTool("publish", fmt.Appendf(nil, `{"name": "Recipe Box", "slug": "recipe-box", "port": %d}`, port), p); err == nil || !strings.Contains(err.Error(), "only be published again in a terminal") {
		t.Errorf("from an agent: %v", err)
	}
	if _, ok := listed(p); ok {
		t.Error("published without a person's yes")
	}

	p, f := recordsFixture(t, notesOnly(), "yes", "yes")
	out, errOut, err := captureOutput(t, func() error { return cmdPublish(args(p, "--keep-warm", "owner")) })
	if app, _ := listed(p); err != nil || !app.Shareable || !strings.HasPrefix(out, asked) || len(f.PolicyWrites) != 1 {
		t.Errorf("answered yes: %v, %+v\n%s%s", err, app, out, errOut)
	}

	// Listed as private while they still have it, it goes back to them only with a yes as well.
	private := notesOnly()
	private.Upsert(App{Name: "Recipe Box", Slug: "recipe-box", Port: port})
	again := func(p *paths) []string {
		return []string{"--config", p.config, "--state", p.state, "--slug", "recipe-box", "--shareable", "--keep-warm", "owner"}
	}
	const askedPrivate = "recipe-box is private in your app list, but it still has 2 guests and 1 open invite. Type yes to publish it for them again as Recipe Box: "
	p, f = recordsFixture(t, private, "no")
	out, _, err = captureOutput(t, func() error { return cmdPublish(again(p)) })
	if app, _ := listed(p); err != nil || app.Shareable || out != askedPrivate+"Nothing changed. To publish it without them, run ovenlight unpublish recipe-box"+pathFlags(p)+" first.\n" || len(f.PolicyWrites) != 0 {
		t.Errorf("private, answered no: %v, %+v\n%s", err, app, out)
	}
	fromTerminal = func() bool { return false }
	if _, _, err = captureOutput(t, func() error { return cmdPublish(again(p)) }); err == nil || !strings.Contains(err.Error(), "only be published again in a terminal") {
		t.Errorf("private, without a terminal: %v", err)
	}
	p, f = recordsFixture(t, private, "yes", "yes")
	out, errOut, err = captureOutput(t, func() error { return cmdPublish(again(p)) })
	if app, _ := listed(p); err != nil || !app.Shareable || !strings.HasPrefix(out, askedPrivate) || len(f.PolicyWrites) != 1 {
		t.Errorf("private, answered yes: %v, %+v\n%s%s", err, app, out, errOut)
	}

	// The whole list lost, the owner with it.
	// Another app's node, in the tailnet with a guest on record, is this connector's too.
	p, f = recordsFixture(t, &Config{}, "yes", "yes", "yes")
	if err := os.Remove(p.config); err != nil {
		t.Fatal(err)
	}
	f.Devices = append(f.Devices, tsapi.Device{ID: "3", NodeID: "nNotes", Name: "notes.tail1.ts.net", Hostname: "notes", Tags: []string{policy.AppTag("notes")}, Authorized: true})
	writeNodeID(t, p.state, "notes", "nNotes")
	st, err := loadSharingState(sharingPath(p.state))
	if err != nil {
		t.Fatal(err)
	}
	st.Guests = append(st.Guests, Guest{DeviceID: "nSam", Person: "p1", Name: "Sam", App: "notes", ClaimedAt: time.Now().Add(-time.Hour)})
	if err := jsonfile.Save(sharingPath(p.state), st); err != nil {
		t.Fatal(err)
	}
	out, errOut, err = captureOutput(t, func() error { return cmdPublish(args(p, "--keep-warm", "owner", "--owner", "alex@example.com")) })
	if app, _ := listed(p); err != nil || !app.Shareable || !strings.Contains(out, "Type yes to record: ") {
		t.Errorf("with no app list: %v, %+v\n%s%s", err, app, out, errOut)
	}
}

// Unpublishing asks before it takes an app from its guests, also one only its guests'
// records still know, and puts the removal on record.
func TestUnpublishAsksFirst(t *testing.T) {
	listed, private := notesOnly(), notesOnly()
	listed.Upsert(App{Name: "Recipe Box", Slug: "recipe-box", Port: 4317, Shareable: true})
	private.Upsert(App{Name: "Recipe Box", Slug: "recipe-box", Port: 4317})
	for name, tc := range map[string]struct {
		cfg    *Config
		damage bool
		asked  string
	}{
		"listed":           {listed, false, "Recipe Box has 2 guests and 1 open invite. Unpublishing removes them, and each needs a new invite to come back. Type yes to unpublish: "},
		"private":          {private, false, "Recipe Box has 2 guests and 1 open invite. Unpublishing removes them, and each needs a new invite to come back. Type yes to unpublish: "},
		"unlisted":         {notesOnly(), false, "recipe-box has 2 guests and 1 open invite. Unpublishing removes them, and each needs a new invite to come back. Type yes to unpublish: "},
		"private, damaged": {private, true, "Unpublishing Recipe Box removes its guests and cancels its open invites, and each guest needs a new invite to come back. Type yes to unpublish: "},
		"damaged":          {listed, true, "Unpublishing Recipe Box removes its guests and cancels its open invites, and each guest needs a new invite to come back. Type yes to unpublish: "},
	} {
		t.Run(name, func(t *testing.T) {
			p, f := recordsFixture(t, tc.cfg, "no", "yes", "no")
			if tc.damage {
				if err := os.WriteFile(sharingPath(p.state), []byte("{"), 0o600); err != nil {
					t.Fatal(err)
				}
			}
			before, _ := LoadConfig(p.config)
			name := "recipe-box"
			if app, ok := before.Find("recipe-box"); ok {
				name = app.Name
			}
			run := func() string {
				t.Helper()
				out, errOut, err := captureOutput(t, func() error { return cmdUnpublish([]string{"--config", p.config, "--state", p.state, "recipe-box"}) })
				if err != nil {
					t.Fatalf("%v\n%s%s", err, out, errOut)
				}
				return out
			}
			if out := run(); out != tc.asked+"Nothing changed.\n" {
				t.Errorf("answered no:\n%s", out)
			}
			if after, _ := LoadConfig(p.config); !slices.Equal(after.Apps, before.Apps) || len(after.Unpublished) != 0 || len(f.Devices) != 2 {
				t.Errorf("a no changed it: %+v, devices %v", after, f.Devices)
			}
			if out := run(); !strings.HasPrefix(out, tc.asked+"Unpublished recipe-box. Its guests are removed when the connector next starts. Its node is deleted from your tailnet; publishing it again logs in a new one. "+unpublishedOnPhone(name, true, false)+"\nIts tags") {
				t.Errorf("answered yes:\n%s", out)
			}
			after, _ := LoadConfig(p.config)
			if _, ok := after.Find("recipe-box"); ok || !after.unpublished("recipe-box", time.Now().Add(-time.Minute)) || len(f.Devices) != 1 {
				t.Errorf("a yes left %+v, devices %v", after, f.Devices)
			}
		})
	}

	// An app nobody has goes without a question, and an agent takes neither away.
	p, _ := recordsFixture(t, notesOnly())
	if out, _, err := captureOutput(t, func() error { return cmdUnpublish([]string{"--config", p.config, "--state", p.state, "notes"}) }); err != nil || strings.Contains(out, "Type yes to unpublish") {
		t.Errorf("with no guests: %v\n%s", err, out)
	}
	for what, cfg := range map[string]*Config{"unlisted": notesOnly(), "private": private} {
		p, _ := recordsFixture(t, cfg)
		fromTerminal = func() bool { return false }
		if _, err := callTool("unpublish", []byte(`{"slug": "recipe-box"}`), p); err == nil || !strings.Contains(err.Error(), "can only be unpublished in a terminal") {
			t.Errorf("%s, from an agent: %v", what, err)
		}
	}
}

// An unpublish that fails after the app is out of the list still has the connector take
// the app from its guests; one that fails before changes nothing.
func TestAnUnpublishHoldsOnceTheAppIsOut(t *testing.T) {
	cfg := notesOnly()
	cfg.Upsert(App{Name: "Recipe Box", Slug: "recipe-box", Port: 4317, Shareable: true, Run: "npm start", Dir: t.TempDir()})
	p, _ := recordsFixture(t, cfg)
	t.Cleanup(func() { saveFile = jsonfile.Save })
	failing := func(path string) {
		saveFile = func(p string, v any) error {
			if p == path {
				return errors.New("no space left on device")
			}
			return jsonfile.Save(p, v)
		}
	}
	failing(p.config)
	if _, _, err := unpublishApp(p, "recipe-box"); err == nil {
		t.Error("an unpublish that changed nothing passed")
	}
	if cfg, _ := LoadConfig(p.config); len(cfg.Apps) != 2 {
		t.Fatalf("apps %+v", cfg.Apps)
	}
	notes := App{Name: "Notes", Slug: "notes", Port: 4318, Shareable: true, Run: "npm start", Dir: cfg.Apps[1].Dir} // so the commands file is written
	saveFile = jsonfile.Save
	if err := UpdateConfig(p.config, func(c *Config) error { c.Upsert(notes); return nil }); err != nil {
		t.Fatal(err)
	}
	failing(commandsPath(p.config))
	saveErr, reloadErr, err := unpublishApp(p, "recipe-box")
	if err != nil || saveErr == nil || !errors.Is(reloadErr, errDaemonDown) {
		t.Errorf("out of the list, with the commands file not saved: %v, %v, %v", saveErr, reloadErr, err)
	}
	if cfg, _ := LoadConfig(p.config); !cfg.unpublished("recipe-box", time.Now().Add(-time.Minute)) {
		t.Errorf("no record of it: %+v", cfg)
	}
}

// An app lost from the list that no one else has can be unpublished too, once.
func TestAnUnlistedAppOfTheOwnersCanBeUnpublished(t *testing.T) {
	p, _ := recordsFixture(t, notesOnly())
	writeNodeID(t, p.state, "diary", "nDiary")
	unpublish := func() error {
		_, _, err := captureOutput(t, func() error { return cmdUnpublish([]string{"--config", p.config, "--state", p.state, "diary"}) })
		return err
	}
	if err := unpublish(); err != nil {
		t.Error(err)
	}
	if cfg, _ := LoadConfig(p.config); !cfg.unpublished("diary", time.Now().Add(-time.Minute)) {
		t.Errorf("no record of it: %+v", cfg)
	}
	if err := unpublish(); err == nil {
		t.Error("unpublished twice")
	}
}

// Doctor and status say which apps guests still have that aren't in the list.
func TestGuestsOfAnUnlistedAppAreSaid(t *testing.T) {
	for _, cfg := range []*Config{{}, notesOnly()} {
		p, _ := recordsFixture(t, cfg)
		const said = "2 people still have recipe-box, but it isn't in your app list, so they can't open it"
		fix := "To bring it back, run `" + republish(p, "recipe-box") + " --name '<name>' --port <port>` in a terminal, with --dir and --run as well if the connector started it. To remove them, run ovenlight unpublish recipe-box"
		loaded, err := LoadConfig(p.config)
		if err != nil {
			t.Fatal(err)
		}
		checks := runDoctor(loaded, p.state, p.config, newFence(othersChose))
		if i := slices.IndexFunc(checks, func(c Check) bool { return c.ID == "app-unlisted" }); i < 0 || checks[i].Message != said || checks[i].Fix != fix || checks[i].App != "recipe-box" {
			t.Errorf("doctor with %d apps: %+v", len(cfg.Apps), checks)
		}
		out, _, err := captureOutput(t, func() error { return cmdStatus([]string{"--config", p.config, "--state", p.state}) })
		if err != nil || !strings.Contains(out, said+".\n") || !strings.Contains(out, fix+".\n") || strings.Contains(out, "ovenlight welcome") {
			t.Errorf("status with %d apps: %v\n%s", len(cfg.Apps), err, out)
		}
	}
}

// An app the list calls private whose device still has its tag lets in no guest, and maybe not
// its owner. doctor says so, who gets it back when it's shared again, and how to stop sharing it.
func TestDoctorFindsAPrivateAppOnATaggedDevice(t *testing.T) {
	d, _ := testDaemon(t)
	addApp(d, App{Name: "Notes", Slug: "notes", Port: 4318, KeepWarm: "off"}) // tagged, like coach
	addApp(d, App{Name: "Diary", Slug: "diary", Port: 4319})
	d.nodes["diary"].tags = nil
	for _, n := range d.nodes {
		n.dnsName = "" // so doctor asks no Tailscale for a certificate
	}
	state := serveCLI(t, d)
	p := &paths{config: d.configPath, state: state}
	var found []Check
	for _, c := range runDoctor(&d.cfg, state, d.configPath, newFence(othersChose)) {
		if c.ID == "app-private-tagged" {
			found = append(found, c)
		}
	}
	share := "To share it again, run `" + republish(p, "notes") + ` --name "Notes" --port 4318 --keep-warm off --shareable` + "` in a terminal"
	const stop = ". To stop sharing it, run ovenlight unpublish notes, and then you can publish it again for yourself"
	if len(found) != 1 || found[0].App != "notes" || found[0].Status != statusFail || found[0].Fix != share+stop ||
		found[0].Message != "Notes's device is still set up for sharing, but your app list says the app is private, so guests can't open it, and you may not be able to either" {
		t.Errorf("found %+v, want one with the fix %s", found, share+stop)
	}
	if err := jsonfile.Save(sharingPath(state), sharingState{Guests: []Guest{{DeviceID: "nSam", Person: "p1", Name: "Sam", App: "notes", ClaimedAt: time.Now()}}}); err != nil {
		t.Fatal(err)
	}
	reply, err := callDaemon(state, "status", 10*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	if found = taggedPrivateChecks(p, &d.cfg, reply); len(found) != 1 || found[0].Fix != share+", which gives it back to the 1 guest still on record"+stop {
		t.Errorf("with a guest on record: %+v", found)
	}
}

// Unpublishing an app the list calls private while its device is still tagged stops sharing
// it like a shared one: its node and its rules go too, and don't keep other apps from being shared.
func TestUnpublishAPrivateAppOnATaggedDevice(t *testing.T) {
	cfg := notesOnly()
	cfg.Upsert(App{Name: "Recipe Box", Slug: "recipe-box", Port: 4317})
	p, f := recordsFixture(t, cfg, "yes", "yes")
	f.SetPolicy(writtenPolicy(t, "notes", "recipe-box"))
	if err := jsonfile.Save(sharingPath(p.state), sharingState{}); err != nil { // no guest left to tell by
		t.Fatal(err)
	}
	answerStatus(t, p, NodeStatus{appInfo: appInfo{Slug: "recipe-box"}, Backend: "Running", Tags: []string{policy.AppTag("recipe-box")}})
	out, errOut, err := captureOutput(t, func() error { return cmdUnpublish([]string{"--config", p.config, "--state", p.state, "recipe-box"}) })
	if err != nil || len(f.Devices) != 1 || strings.Contains(string(f.Policy), "recipe-box") || !strings.Contains(out, "Its node is deleted from your tailnet") {
		t.Errorf("%v, devices %v\n%s%s\n%s", err, f.Devices, out, errOut, f.Policy)
	}
}

// answerStatus is a connector that answers every request with one app's status.
func answerStatus(t *testing.T, p *paths, st NodeStatus) {
	t.Helper()
	answerControl(t, p, controlReply{OK: true, Apps: []NodeStatus{st}})
}

// answerControl is a connector that gives every request the same reply.
func answerControl(t *testing.T, p *paths, reply controlReply) {
	t.Helper()
	ln, err := listenControl(socketPath(p.state))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { ln.Close() })
	serveEach(ln, func(c net.Conn) {
		bufio.NewReader(c).ReadString('\n')
		json.NewEncoder(c).Encode(reply)
	})
}

// Without a terminal, by the command or an agent's tool, no app that may be shared is
// unpublished, whatever the list says and whether or not its tag can be read. The person's
// own app, never shared, still is, also with Tailscale or the connector out of reach, and in
// a terminal without a question.
func TestOnlyATerminalUnpublishesWhatMayBeShared(t *testing.T) {
	private := notesOnly()
	private.Upsert(App{Name: "Recipe Box", Slug: "recipe-box", Port: 4317})
	const person, tagged, key = "alex@example.com", "tagged-devices", "privkey:c0ffee"
	status := func(backend string, tags ...string) *NodeStatus {
		return &NodeStatus{appInfo: appInfo{Slug: "recipe-box"}, Backend: backend, Tags: tags}
	}
	neverLoggedIn, _ := json.Marshal(map[string][]byte{"_machinekey": []byte(key)})
	for name, tc := range map[string]struct {
		cfg     *Config
		live    *NodeStatus // nil with the connector stopped
		login   string      // the saved one
		file    string      // the state file instead of one with that login
		records string      // the guest list, when it isn't an empty one
		kept    bool
	}{
		"tagged, nobody on record":             {private, status("Running", policy.AppTag("recipe-box")), person, "", "", true},
		"guests on record":                     {private, status("Running"), person, "", `{"guests": [{"deviceId": "nSam", "person": "p1", "name": "Sam", "app": "recipe-box"}]}`, true},
		"a damaged guest list":                 {private, status("Running"), person, "", "{", true},
		"shared, Tailscale out of reach":       {private, status("Starting"), tagged, "", "", true},
		"shared, connector stopped":            {private, nil, tagged, "", "", true},
		"shared and unlisted":                  {notesOnly(), nil, tagged, "", "", true},
		"login unreadable":                     {private, nil, "", key, "", true},
		"login unreadable, node starting":      {private, status("NoState"), "", key, "", true},
		"never shared":                         {private, status("Running"), person, "", "", false},
		"never shared, Tailscale out of reach": {private, status("Starting"), person, "", "", false},
		"never shared, connector stopped":      {private, nil, person, "", "", false},
		"never started":                        {private, nil, "", "", "", false},
		"never logged in":                      {private, status("NeedsLogin"), "", string(neverLoggedIn), "", false},
		"never logged in, connector stopped":   {private, nil, "", string(neverLoggedIn), "", false},
	} {
		for _, by := range []string{"command", "tool", "terminal"} {
			if tc.kept && by == "terminal" {
				continue // which asks: see TestATerminalAsksBeforeUnpublishingWhatMayBeShared
			}
			t.Run(name+", "+by, func(t *testing.T) {
				p, f := recordsFixture(t, tc.cfg)
				fromTerminal = func() bool { return by == "terminal" }
				saveLogin(t, p.state, "recipe-box", tc.login)
				stateFile := filepath.Join(nodeDir(p.state, "recipe-box"), "tailscaled.state")
				if tc.file != "" {
					if err := os.MkdirAll(filepath.Dir(stateFile), 0o700); err != nil {
						t.Fatal(err)
					}
					if err := os.WriteFile(stateFile, []byte(tc.file), 0o600); err != nil {
						t.Fatal(err)
					}
				}
				if err := os.WriteFile(sharingPath(p.state), []byte(cmp.Or(tc.records, "{}")), 0o600); err != nil {
					t.Fatal(err)
				}
				if tc.live != nil {
					answerStatus(t, p, *tc.live)
				}
				out, errOut, err := captureOutput(t, func() error {
					if by == "tool" {
						_, err := callTool("unpublish", []byte(`{"slug": "recipe-box"}`), p)
						return err
					}
					return cmdUnpublish([]string{"--config", p.config, "--state", p.state, "recipe-box"})
				})
				said := fmt.Sprint(out, errOut, err)
				cfg, loadErr := LoadConfig(p.config)
				if loadErr != nil {
					t.Fatal(loadErr)
				}
				_, listed := cfg.Find("recipe-box")
				if tc.kept {
					if err == nil || !strings.HasSuffix(err.Error(), "may still be shared, so it can only be unpublished in a terminal: ovenlight unpublish recipe-box") {
						t.Errorf("said %s", said)
					}
					_, was := tc.cfg.Find("recipe-box")
					if listed != was || len(cfg.Unpublished) != 0 || !exists(stateFile) {
						t.Errorf("it changed: listed %v, unpublished %v, node state there %v", listed, cfg.Unpublished, exists(stateFile))
					}
				} else if err != nil || listed || by != "tool" && tc.login == "" && out+errOut != "Unpublished recipe-box.\n" {
					t.Errorf("listed %v, said %s", listed, said)
				}
				if len(f.Devices) != 2 || strings.Contains(said, key) || strings.Contains(said, tagged) || strings.Contains(said, person) {
					t.Errorf("%d devices left of 2, or the saved login was said", len(f.Devices))
				}
			})
		}
	}
}

// In a terminal, an app that only its device says was shared goes after a yes, node and all.
func TestATerminalAsksBeforeUnpublishingWhatMayBeShared(t *testing.T) {
	const asked = "Recipe Box may still be shared. Unpublishing deletes its node from your tailnet, and publishing it again logs in a new one. Type yes to unpublish: "
	cfg := notesOnly()
	cfg.Upsert(App{Name: "Recipe Box", Slug: "recipe-box", Port: 4317})
	for name, tc := range map[string]struct {
		damage bool
		node   string
		left   int
	}{
		"tagged":     {false, "Its node is deleted from your tailnet", 1},
		"unreadable": {true, "Ovenlight couldn't read which node it had: if one is left in your tailnet, delete it in the Tailscale admin console (Machines).", 2},
	} {
		t.Run(name, func(t *testing.T) {
			p, f := recordsFixture(t, cfg, "no", "yes", "no")
			saveLogin(t, p.state, "recipe-box", "tagged-devices")
			f.Devices[1].NodeID = "nrecipe-box" // as saveLogin has it
			if tc.damage {
				if err := os.WriteFile(filepath.Join(nodeDir(p.state, "recipe-box"), "tailscaled.state"), []byte("{"), 0o600); err != nil {
					t.Fatal(err)
				}
			}
			if err := jsonfile.Save(sharingPath(p.state), sharingState{}); err != nil {
				t.Fatal(err)
			}
			run := func() (string, bool) {
				t.Helper()
				out, errOut, err := captureOutput(t, func() error { return cmdUnpublish([]string{"--config", p.config, "--state", p.state, "recipe-box"}) })
				if err != nil {
					t.Fatalf("%v\n%s%s", err, out, errOut)
				}
				cfg, err := LoadConfig(p.config)
				if err != nil {
					t.Fatal(err)
				}
				_, listed := cfg.Find("recipe-box")
				return out, listed
			}
			if out, listed := run(); out != asked+"Nothing changed.\n" || !listed || len(f.Devices) != 2 {
				t.Errorf("answered no: listed %v, %d devices\n%s", listed, len(f.Devices), out)
			}
			if out, listed := run(); !strings.HasPrefix(out, asked+"Unpublished recipe-box. ") || !strings.Contains(out, tc.node) || listed || len(f.Devices) != tc.left {
				t.Errorf("answered yes: listed %v, %d devices\n%s", listed, len(f.Devices), out)
			}
		})
	}
}

// The question before an app goes back to its guests says who gets it, what it was called
// when that's known, and what it will be called.
func TestPublishAgainSaysWhoAndWhat(t *testing.T) {
	app := App{Name: "Recipe Box", Slug: "recipe-box", Port: 4317}
	for _, tc := range []struct {
		has       onRecord
		listed    bool
		was, want string
	}{
		{onRecord{2, 1}, true, "Recipe Box", "recipe-box is private in your app list, but it still has 2 guests and 1 open invite. Type yes to publish it for them again as Recipe Box: "},
		{onRecord{1, 0}, false, "Recipe Box", "recipe-box isn't in your app list, but it still has 1 guest. Type yes to publish it for them again as Recipe Box: "},
		{onRecord{2, 3}, false, "Family Recipes", "recipe-box (Family Recipes) isn't in your app list, but it still has 2 guests and 3 open invites. Type yes to publish it for them again as Recipe Box: "},
		{onRecord{0, 1}, false, "", "recipe-box isn't in your app list, but it still has 1 open invite. Type yes to publish it again as Recipe Box and keep the invite: "},
		{onRecord{0, 2}, false, "", "recipe-box isn't in your app list, but it still has 2 open invites. Type yes to publish it again as Recipe Box and keep the invites: "},
	} {
		if got := tc.has.publishAgainPrompt(app, tc.was, tc.listed); got != tc.want {
			t.Errorf("%+v, once %q:\n%s\nwant\n%s", tc.has, tc.was, got, tc.want)
		}
	}
}

// Publishing an app after config.json was lost leaves the other apps' commands and Keep Warm
// settings: they hold again once the list is back, and go only with an unpublish.
func TestAPublishAfterALostListKeepsTheOthersSettings(t *testing.T) {
	path := filepath.Join(t.TempDir(), "config.json")
	was := &Config{Apps: []App{
		{Name: "Notes", Slug: "notes", Port: 4400, Run: "make serve", Dir: t.TempDir(), KeepWarm: keepWarmOff},
		{Name: "Diary", Slug: "diary", Port: 4500, KeepWarm: keepWarmEveryone, KeepWarmDays: 7}}}
	if err := was.Save(path); err != nil {
		t.Fatal(err)
	}
	list, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	change := func(f func(*Config)) *Config {
		t.Helper()
		if err := UpdateConfig(path, func(c *Config) error { f(c); return nil }); err != nil {
			t.Fatal(err)
		}
		cfg, err := LoadConfig(path)
		if err != nil {
			t.Fatal(err)
		}
		return cfg
	}
	if err := os.Remove(path); err != nil {
		t.Fatal(err)
	}
	cfg := change(func(c *Config) { c.Upsert(App{Name: "Coach", Slug: "coach", Port: 4317}) })
	if len(cfg.left) != 2 || cfg.left["notes"].Run != "make serve" || cfg.left["notes"].KeepWarm != keepWarmOff || cfg.left["diary"].Days != 7 {
		t.Errorf("left of the others: %+v", cfg.left)
	}
	if err := os.WriteFile(path, list, 0o600); err != nil {
		t.Fatal(err)
	}
	if cfg, err := LoadConfig(path); err != nil || !slices.Equal(cfg.Apps, was.Apps) {
		t.Errorf("with the list back: %+v, %v", cfg, err)
	}

	if cfg := change(func(c *Config) { c.Remove("notes") }); len(cfg.left) != 0 || exists(commandsPath(path)) {
		t.Errorf("after an unpublish: %+v", cfg.left)
	}
	os.Remove(path)
	cfg = change(func(c *Config) { c.Unpublished = map[string]time.Time{"diary": time.Now()} })
	if len(cfg.left) != 0 || exists(keepWarmPath(path)) {
		t.Errorf("after an unpublish of an unlisted app: %+v", cfg.left)
	}
}

// Publishing an app again under its slug keeps its Keep Warm off, as republishing one in
// the list does.
func TestPublishAgainKeepsKeepWarmOff(t *testing.T) {
	cfg := notesOnly()
	cfg.Upsert(App{Name: "Diary", Slug: "diary", Port: 4500, KeepWarm: keepWarmOff})
	p, _ := recordsFixture(t, cfg)
	if err := os.Remove(p.config); err != nil {
		t.Fatal(err)
	}
	out, errOut, _ := captureOutput(t, func() error { // its error says nothing answers on the port
		return cmdPublish([]string{"--config", p.config, "--state", p.state, "--name", "Journal", "--slug", "diary", "--port", "4501"})
	})
	now, err := LoadConfig(p.config)
	if err != nil {
		t.Fatal(err)
	}
	if app, _ := now.Find("diary"); app.Name != "Journal" || app.KeepWarm != keepWarmOff || !strings.Contains(out, "Keep Warm is off for Journal") {
		t.Errorf("published %+v\n%s%s", app, out, errOut)
	}
}

// An app published again after the list was lost keeps the command the connector runs, from
// a terminal or an agent, unless --run= takes it off.
func TestPublishAgainKeepsTheCommand(t *testing.T) {
	dir, none := t.TempDir(), ""
	diary := App{Name: "Diary", Slug: "diary", Port: 4500}
	command := func(more ...string) func(p *paths) error {
		return func(p *paths) error {
			return cmdPublish(append([]string{"--config", p.config, "--state", p.state, "--name", "Diary", "--slug", "diary", "--port", "4500"}, more...))
		}
	}
	for _, tc := range []struct {
		name     string
		publish  func(p *paths) error
		run, dir string
	}{
		{"publish", command(), "make serve", dir},
		{"publish --run=", command("--run="), "", ""},
		{"an agent", func(p *paths) error {
			_, err := publishApp(p, diary, nil, nil, false, plain, nil)
			return err
		}, "make serve", dir},
		{"publishApp without a command", func(p *paths) error {
			_, err := publishApp(p, diary, &none, nil, false, plain, nil)
			return err
		}, "", ""},
	} {
		cfg := notesOnly()
		cfg.Upsert(App{Name: "Diary", Slug: "diary", Port: 4500, Run: "make serve", Dir: dir})
		p, _ := recordsFixture(t, cfg)
		if err := os.Remove(p.config); err != nil {
			t.Fatal(err)
		}
		out, errOut, _ := captureOutput(t, func() error { return tc.publish(p) })
		now, err := LoadConfig(p.config)
		if err != nil {
			t.Fatal(err)
		}
		if app, ok := now.Find("diary"); !ok || app.Run != tc.run || app.Dir != tc.dir {
			t.Errorf("%s: published %+v\n%s%s", tc.name, app, out, errOut)
		}
	}
}

// The command a refused agent hands the owner publishes what the agent asked for.
func TestPublishAgainRefusalRepeatsTheCommand(t *testing.T) {
	p, _ := recordsFixture(t, notesOnly())
	fromTerminal = func() bool { return false }
	run, dir, none := "npm start", t.TempDir(), ""
	for _, tc := range []struct {
		run, dir *string
		want     string
	}{
		{&run, &dir, ` --name "Recipe Box" --port 4317 --dir ` + shellQuote(dir) + ` --run "npm start"`},
		{&none, nil, ` --name "Recipe Box" --port 4317 --run=`},
		{nil, nil, ` --name "Recipe Box" --port 4317`},
	} {
		_, err := publishApp(p, App{Name: "Recipe Box", Slug: "recipe-box", Port: 4317}, tc.run, tc.dir, false, plain, nil)
		if err == nil || !strings.HasSuffix(err.Error(), "again in a terminal: "+republish(p, "recipe-box")+tc.want) {
			t.Errorf("refused with %v, want it to end%s", err, tc.want)
		}
	}
}

// An app of the owner's alone that is lost from the list is still named, to them and to
// their phones, which delete an app their computer no longer lists. It takes a copy, a
// phone or a setting to show it was here, and an unpublish ends it.
func TestAnAppLostFromTheListIsNamed(t *testing.T) {
	phone := func(at time.Time) any {
		return map[string]any{"devices": []push.Registration{{App: "diary", Device: "nPhone", Owner: true, Key: "k", Updated: at}}}
	}
	for name, leave := range map[string]func(p *paths) error{
		"a copies folder": func(p *paths) error { return os.MkdirAll(filepath.Join(copiesDir(p.state, "diary"), "members"), 0o700) },
		"a phone": func(p *paths) error {
			return jsonfile.Save(filepath.Join(p.state, "push.json"), phone(time.Now().Add(-time.Hour)))
		},
		"a setting": func(p *paths) error {
			return jsonfile.Save(keepWarmPath(p.config), map[string]keepWarmEntry{"diary": {KeepWarm: keepWarmOff, Name: "Diary", Port: 4500}})
		},
		"a command": func(p *paths) error {
			return jsonfile.Save(commandsPath(p.config), map[string]appCommand{"diary": {"make serve", p.state}})
		},
	} {
		t.Run(name, func(t *testing.T) {
			p, _ := recordsFixture(t, notesOnly())
			if err := leave(p); err != nil {
				t.Fatal(err)
			}
			command := republish(p, "diary") + " --name '<name>' --port <port>` in a terminal, with --dir and --run"
			switch name {
			case "a setting":
				command = republish(p, "diary") + " --name \"Diary\" --port 4500 --keep-warm off` in a terminal, with --dir and --run"
			case "a command":
				command = " --dir " + shellQuote(p.state) + " --run \"make serve\"` in a terminal. To take"
			}
			named := func() bool {
				t.Helper()
				cfg, err := LoadConfig(p.config)
				if err != nil {
					t.Fatal(err)
				}
				checks := runDoctor(cfg, p.state, p.config, newFence(othersChose))
				i := slices.IndexFunc(checks, func(c Check) bool { return c.App == "diary" })
				out, errOut, err := captureOutput(t, func() error { return cmdStatus([]string{"--config", p.config, "--state", p.state}) })
				if err != nil {
					t.Fatalf("%v\n%s", err, errOut)
				}
				const said = "diary was published here, but it isn't in your app list, so it can't be opened"
				if i >= 0 && (checks[i].Message != said || !strings.Contains(checks[i].Fix, command) || !strings.HasSuffix(checks[i].Fix, "To take it out for good, run ovenlight unpublish diary")) {
					t.Errorf("doctor: %+v, want %s", checks[i], command)
				}
				if strings.Contains(out, said) != (i >= 0) {
					t.Errorf("doctor names it: %v, status:\n%s", i >= 0, out)
				}
				return i >= 0
			}
			if !named() {
				t.Error("not named")
			}
			if out, errOut, err := captureOutput(t, func() error { return cmdUnpublish([]string{"--config", p.config, "--state", p.state, "diary"}) }); err != nil {
				t.Errorf("unpublish: %v\n%s%s", err, out, errOut)
			}
			if named() {
				t.Error("still named once unpublished")
			}
		})
	}

	d, _ := testDaemon(t)
	list := func() string {
		names := []string{}
		for _, v := range d.appViews() {
			names = append(names, v.Slug+"="+v.Name)
		}
		return strings.Join(names, " ")
	}
	before := list()
	d.cfg.left = map[string]leftSettings{"diary": {keepWarmEntry: keepWarmEntry{KeepWarm: keepWarmOff, Name: "My Diary", Port: 4500}}}
	if got := list(); got != before+" diary=My Diary" {
		t.Errorf("the phones' list: %s", got)
	}
}

// While the guest list can't be read, an app missing from the app list may have guests, so
// only a person at a terminal unpublishes it.
func TestAnUnreadableGuestListLeavesUnpublishToAPerson(t *testing.T) {
	p, _ := recordsFixture(t, notesOnly(), "no", "yes")
	if err := os.WriteFile(sharingPath(p.state), []byte("{"), 0o600); err != nil {
		t.Fatal(err)
	}
	gone := func() bool {
		cfg, err := LoadConfig(p.config)
		if err != nil {
			t.Fatal(err)
		}
		return !cfg.missing("recipe-box")
	}
	fromTerminal = func() bool { return false }
	if _, err := callTool("unpublish", []byte(`{"slug": "recipe-box"}`), p); err == nil || !strings.Contains(err.Error(), "can only be unpublished in a terminal") || gone() {
		t.Errorf("from an agent: %v", err)
	}
	fromTerminal = func() bool { return true }
	unpublish := func(slug string) (string, error) {
		out, _, err := captureOutput(t, func() error { return cmdUnpublish([]string{"--config", p.config, "--state", p.state, slug}) })
		return out, err
	}
	if out, err := unpublish("recipe-box"); err != nil || gone() || !strings.HasPrefix(out, "Unpublishing recipe-box removes its guests") || !strings.HasSuffix(out, "Nothing changed.\n") {
		t.Errorf("answered no: %v\n%s", err, out)
	}
	if _, err := unpublish("recipe-box"); err != nil || !gone() {
		t.Errorf("answered yes: %v", err)
	}
	if _, err := unpublish("nothing-here"); err == nil || !strings.Contains(err.Error(), sharingPath(p.state)) {
		t.Errorf("an app nothing here names: %v", err)
	}
}

// With the clock set back since the guests joined, an unpublish still takes all of them,
// and one the connector left on record isn't said to be gone.
func TestUnpublishWithTheClockSetBack(t *testing.T) {
	cfg := notesOnly()
	cfg.Upsert(App{Name: "Recipe Box", Slug: "recipe-box", Port: 4317, Shareable: true})
	p, _ := recordsFixture(t, cfg, "yes")
	st, err := loadSharingState(sharingPath(p.state))
	if err != nil {
		t.Fatal(err)
	}
	ahead := time.Now().Add(3 * time.Hour).Round(0)
	for i := range st.Guests {
		st.Guests[i].ClaimedAt = ahead
	}
	st.Invites[0].Created = ahead.Add(time.Hour)
	if err := jsonfile.Save(sharingPath(p.state), st); err != nil {
		t.Fatal(err)
	}
	ln, err := listenControl(socketPath(p.state))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { ln.Close() })
	// A connector that says it reloaded, and removes no one.
	serveEach(ln, func(c net.Conn) {
		bufio.NewReader(c).ReadString('\n')
		json.NewEncoder(c).Encode(controlReply{OK: true})
	})
	out, errOut, err := captureOutput(t, func() error { return cmdUnpublish([]string{"--config", p.config, "--state", p.state, "recipe-box"}) })
	if err != nil || strings.Contains(out, "Its guests are removed") || !strings.Contains(out, "Unpublished recipe-box. It still has 2 guests and 1 open invite on record.") {
		t.Errorf("%v\n%s%s", err, out, errOut)
	}
	after, err := LoadConfig(p.config)
	if err != nil {
		t.Fatal(err)
	}
	if _, removed := st.retireUnpublished(after.unpublished, time.Now()); len(removed) != 3 || after.onRecord(&st, "recipe-box") != (onRecord{}) {
		t.Errorf("the connector leaves %v", after.onRecord(&st, "recipe-box"))
	}
}

// A removal whose save fails holds in memory, and the next sync writes it down, so a
// restart after it doesn't bring the guest back.
func TestTheSyncSavesARemovalThatWasNot(t *testing.T) {
	d, _, _ := lostListDaemon(t)
	d.sh.mu.Lock()
	err := d.sh.saveLocked()
	d.sh.mu.Unlock()
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { saveSharing = jsonfile.Save })
	saveSharing = func(string, any) error { return errors.New("no space left on device") }
	if res, err := d.revoke("Sam", "", false); err != nil || len(res.Removed) != 1 {
		t.Fatalf("removed %+v, %v", res, err)
	}
	active := func() bool {
		st, err := loadSharingState(d.sh.path)
		if err != nil {
			t.Fatal(err)
		}
		return st.activeGuest("nSam", "coach") != nil
	}
	if d.sh.guestFor("nSam", "coach") != nil || !active() {
		t.Fatal("want Sam removed in memory and not on disk")
	}
	saveSharing = jsonfile.Save
	d.syncOnce()
	if active() {
		t.Error("the sync didn't save the removal")
	}
}

// A damaged file of guest records says to put a copy back, and what moving it aside costs.
func TestDamagedRecordsSayWhatToDo(t *testing.T) {
	dir := t.TempDir()
	for path, lost := range map[string]string{
		sharingPath(dir):             "your guests can't open your apps until you invite each of them again",
		groupsPath(sharingPath(dir)): "your group links are forgotten",
	} {
		if err := os.WriteFile(path, []byte("{"), 0o600); err != nil {
			t.Fatal(err)
		}
		want := path + " is damaged (unexpected end of JSON input). Put back a copy from a backup, then restart. If you move it aside instead, " + lost
		if _, err := loadSharingState(sharingPath(dir)); err == nil || err.Error() != want {
			t.Errorf("%v, want %s", err, want)
		}
		if err := os.Remove(path); err != nil {
			t.Fatal(err)
		}
	}
}

// lostCopies is a scene whose owner's and guests' phones hold copies of the app, once its
// copies folder is lost between two starts.
func lostCopies(t *testing.T) (s *scene, sam, kim *phone) {
	s = newScene(t, keepWarmEveryone)
	s.phone("coach", ownerID, "Alex", "a1", true)
	s.invite("coach", "Lee")
	s.guest("coach", "Sam", samDev)
	sam = s.phone("coach", samDev, "Sam", "b2", true)
	s.guest("coach", "Kim", kimDev)
	kim = s.phone("coach", kimDev, "Kim", "c3", true)
	s.converged()
	n := s.d.nodes["coach"]
	now := n.copies.Now
	n.copies.CloseForTests()
	if err := os.RemoveAll(copiesDir(s.d.stateDir, "coach")); err != nil {
		t.Fatal(err)
	}
	n.copies = openCopies(s.d.root, s.d.stateDir, "coach")
	n.copies.Now = now
	s.clock.add(time.Minute)
	s.restart()
	return s, sam, kim
}

// kinds is what each phone's slot holds.
func (s *scene) kinds() (out []string) {
	for _, p := range s.phones {
		out = append(out, s.manifest(p).Kind)
	}
	return out
}

// A lost copies folder takes no phone's copy. Each phone's is replaced once its person
// opens the app, and Ovenlight's own look at the app isn't that.
func TestALostCopiesFolderTakesNoCopy(t *testing.T) {
	s, sam, kim := lostCopies(t)
	kept := []string{mailbox.KindCopy, mailbox.KindCopy, mailbox.KindCopy}
	look := func() {
		n := s.d.node("coach")
		whoIsAs(n, samDev)
		n.ServeHTTP(httptest.NewRecorder(), httptest.NewRequest(http.MethodGet, "https://"+n.DNSName()+"/", nil))
	}
	for _, step := range []func(){func() {}, look, func() { s.write("coach") }} {
		step()
		s.live(time.Hour)
		if got := s.kinds(); !slices.Equal(got, kept) {
			t.Fatalf("the phones' slots hold %q", got)
		}
		if s.starterOf(s.starters[0]) == nil {
			t.Fatal("Lee's starter copy is gone")
		}
		rec := s.send("coach", samDev, http.MethodGet, copyPath, "")
		if want := "Interview Coach has no copy for you yet. Open the app and it makes one."; rec.Code != http.StatusServiceUnavailable ||
			rec.Header().Get(errorHeader) != codeUnavailable || !strings.Contains(rec.Body.String(), want) {
			t.Fatalf("Sam's phone asks for its copy: %d %s, want 503 %q", rec.Code, rec.Body, want)
		}
	}
	s.send("coach", samDev, http.MethodGet, "/", "")
	s.live(time.Hour)
	if got := s.kinds(); !slices.Equal(got, kept) || !s.current(sam) {
		t.Errorf("after Sam opened the app, the slots hold %q, Sam's %q", got, s.start(sam))
	}
	s.send("coach", ownerID, http.MethodGet, "/", "")
	s.live(time.Hour)
	if !s.starterCurrent(s.starters[0]) {
		t.Errorf("after the owner opened the app, Lee's starter: %+v", s.starterOf(s.starters[0]))
	}
	// The copy Kim never opened the app for goes as old copies do, with nothing sent.
	s.live(mailbox.RevocationKept)
	if s.relay.object(slotOf(t, kim.device)) != nil && s.manifest(kim).Kind != mailbox.KindCopy {
		t.Errorf("a month on, Kim's slot holds %q", s.manifest(kim).Kind)
	}
	if slot := s.d.pilot.box.ledger.Read().Slots[slotOf(t, kim.device)]; slot.Kind != "" {
		t.Errorf("a month on, Kim's slot is still held: %+v", slot)
	}
}

// What takes a copy off a phone still does with the copies folder lost.
func TestALostCopiesFolderStillLetsCopiesGo(t *testing.T) {
	t.Run("Keep Warm turned off", func(t *testing.T) {
		s, _, _ := lostCopies(t)
		s.keepWarm("coach", keepWarmOff)
		s.round(time.Minute)
		if got := s.kinds(); !slices.Equal(got, []string{mailbox.KindOff, mailbox.KindOff, mailbox.KindOff}) {
			t.Errorf("the slots hold %q", got)
		}
		if rec := s.send("coach", samDev, http.MethodGet, copyPath, ""); rec.Code != http.StatusNotFound {
			t.Errorf("Sam's phone asks for its copy: %d", rec.Code)
		}
	})
	t.Run("the phone given to someone else", func(t *testing.T) {
		s, sam, kim := lostCopies(t)
		if _, err := s.d.moveDevice(samDev.DeviceID, guestRef{To: "Kim", Existing: true}); err != nil {
			t.Fatal(err)
		}
		s.round(time.Minute)
		if a, b := s.manifest(sam).Kind, s.manifest(kim).Kind; a != mailbox.KindOff || b != mailbox.KindCopy {
			t.Errorf("the moved phone's slot holds %q, Kim's %q", a, b)
		}
	})
	t.Run("the guest removed", func(t *testing.T) {
		s, sam, kim := lostCopies(t)
		s.remove(s.d.sh.guestFor(samDev.DeviceID, "coach").Person)
		s.round(time.Minute)
		if a, b := s.manifest(sam).Kind, s.manifest(kim).Kind; a != mailbox.KindRemoved || b != mailbox.KindCopy {
			t.Errorf("Sam's slot holds %q, Kim's %q", a, b)
		}
	})
	t.Run("the start page refused", func(t *testing.T) {
		s, sam, kim := lostCopies(t)
		s.send("coach", samDev, http.MethodGet, "/", "")
		a := s.apps["coach"]
		a.mu.Lock()
		a.refuses = "Sam"
		a.mu.Unlock()
		s.live(time.Hour)
		if a, b := s.manifest(sam).Kind, s.manifest(kim).Kind; a != mailbox.KindOff || b != mailbox.KindCopy {
			t.Errorf("Sam's slot holds %q, Kim's %q", a, b)
		}
		if rec := s.send("coach", samDev, http.MethodGet, copyPath, ""); rec.Code != http.StatusNotFound {
			t.Errorf("Sam's phone asks for its copy: %d", rec.Code)
		}
	})
}

// With the Keep Warm file damaged every app still loads, and no save writes over the file.
func TestADamagedKeepWarmFileStopsNoApp(t *testing.T) {
	path := filepath.Join(t.TempDir(), "config.json")
	apps := []App{{Name: "Coach", Slug: "coach", Port: 4317, KeepWarm: keepWarmEveryone}, {Name: "Notes", Slug: "notes", Port: 4318}}
	if err := (&Config{Apps: apps}).Save(path); err != nil {
		t.Fatal(err)
	}
	damaged := []byte(`{"coach": {"keepWarm": "every`)
	if err := os.WriteFile(keepWarmPath(path), damaged, 0o600); err != nil {
		t.Fatal(err)
	}
	cfg, err := LoadConfig(path)
	if err != nil || len(cfg.Apps) != 2 {
		t.Fatalf("loaded %+v, %v", cfg, err)
	}
	for _, app := range cfg.Apps {
		if app.keepsCopiesFor(RoleOwner) || app.tookCopiesFrom(RoleOwner) || app.tookCopiesFrom(RoleGuest) {
			t.Errorf("%s makes copies or takes them back: %+v", app.Slug, app)
		}
	}
	err = cfg.Save(path)
	if err == nil || !strings.HasPrefix(err.Error(), keepWarmPath(path)+": ") || !strings.HasSuffix(err.Error(), ": fix the file or put back a copy") {
		t.Errorf("saved with a damaged file beside it: %v", err)
	}
	if data, _ := os.ReadFile(keepWarmPath(path)); !bytes.Equal(data, damaged) {
		t.Errorf("the file now reads %q", data)
	}
}

// A lost or damaged Keep Warm file takes no copy from anyone. A setting on record does.
func TestALostKeepWarmSettingTakesNoCopy(t *testing.T) {
	kinds := func(s *scene, want ...string) {
		t.Helper()
		if got := s.kinds(); !slices.Equal(got, want) {
			t.Errorf("the slots hold %q, want %q", got, want)
		}
	}
	for name, data := range map[string]string{"lost": "", "damaged": "{"} {
		t.Run(name, func(t *testing.T) {
			s := newScene(t, keepWarmEveryone)
			owner := s.phone("coach", ownerID, "Alex", "a1", true)
			lee := s.invite("coach", "Lee")
			s.guest("coach", "Sam", samDev)
			sam := s.phone("coach", samDev, "Sam", "b2", true)
			s.converged()
			reread := func() {
				t.Helper()
				cfg, err := LoadConfig(s.d.configPath)
				if err != nil {
					t.Fatal(err)
				}
				s.d.mu.Lock()
				s.d.cfg.Apps = cfg.Apps
				s.d.mu.Unlock()
				app, _ := cfg.Find("coach")
				s.d.node("coach").setApp(app)
				s.d.sweepCopies()
				s.d.pilot.pokeMailbox()
			}
			cfg := s.d.config()
			if err := cfg.Save(s.d.configPath); err != nil {
				t.Fatal(err)
			}
			path := keepWarmPath(s.d.configPath)
			kept, err := os.ReadFile(path)
			if err == nil {
				err = os.Remove(path)
			}
			if err == nil && data != "" {
				err = os.WriteFile(path, []byte(data), 0o600)
			}
			if err != nil {
				t.Fatal(err)
			}
			reread()
			s.live(3 * time.Hour)
			kinds(s, mailbox.KindCopy, mailbox.KindCopy)
			if s.starterOf(lee) == nil {
				t.Error("Lee's starter copy is gone")
			}
			if rec := s.send("coach", samDev, http.MethodGet, copyPath, ""); rec.Code != http.StatusServiceUnavailable {
				t.Errorf("Sam's phone asks for its copy: %d %s", rec.Code, rec.Body)
			}

			// The file put back, their copies go on as before.
			if err := os.WriteFile(path, kept, 0o600); err != nil {
				t.Fatal(err)
			}
			reread()
			s.write("coach")
			s.live(time.Hour)
			if !s.current(owner) || !s.current(sam) || !s.starterCurrent(lee) {
				t.Errorf("with the file back: %q, %q, %+v", s.start(owner), s.start(sam), s.starterOf(lee))
			}

			// A setting that leaves guests out takes theirs at once.
			s.keepWarm("coach", keepWarmOwner)
			s.round(time.Minute)
			kinds(s, mailbox.KindCopy, mailbox.KindOff)
			if rec := s.send("coach", samDev, http.MethodGet, copyPath, ""); rec.Code != http.StatusNotFound {
				t.Errorf("Sam's phone asks for its copy: %d %s", rec.Code, rec.Body)
			}
		})
	}
}

// reopenPush is a restart that reads push.json too, as the connector's start does.
func (s *scene) reopenPush() {
	s.t.Helper()
	p, err := openPilot(s.d.stateDir)
	if err != nil {
		s.t.Fatal(err)
	}
	s.t.Cleanup(p.counts.close)
	s.d.pilot.reg = p.reg
	s.restart()
	s.d.sweepPush(nil) // as the daemon's load does
}

// The owner's phone keeps its copy, and takes new ones, though push.json is lost and no
// phone registers again, over a second restart too. All that takes a copy still does: the
// phone leaving the tailnet, another owner, an unpublish and the phone's own word.
func TestALostRegistryTakesNoOwnersCopy(t *testing.T) {
	file := func(s *scene) string { return filepath.Join(s.d.stateDir, "push.json") }
	lost := func(t *testing.T, lose func(string) error) (*scene, *phone) {
		s := newScene(t, keepWarmEveryone)
		p := s.ownerPhone()
		if err := lose(file(s)); err != nil {
			t.Fatal(err)
		}
		s.reopenPush()
		return s, p
	}
	for what, lose := range map[string]func(string) error{
		"missing": os.Remove,
		"damaged": func(path string) error { return os.WriteFile(path, []byte("{"), 0o600) },
	} {
		t.Run(what, func(t *testing.T) {
			s, p := lost(t, lose)
			for range 2 {
				s.live(time.Hour)
				if got := s.manifest(p).Kind; got != mailbox.KindCopy {
					t.Fatalf("the owner's phone's slot holds %q", got)
				}
				s.write("coach")
				s.live(time.Hour)
				if !s.current(p) {
					t.Errorf("the owner's phone took no new copy: %q", s.start(p))
				}
				s.reopenPush()
			}
		})
	}
	for what, take := range map[string]func(*scene, *phone){
		"the phone left the tailnet": func(s *scene, _ *phone) {
			s.d.sweepPush(func(push.Registration) bool { return false })
		},
		"someone else owns it": func(s *scene, _ *phone) {
			s.d.nodes["coach"].setOwner("lee@example.com")
			s.d.sweepPush(nil)
		},
		"unpublished": func(s *scene, _ *phone) {
			s.d.mu.Lock()
			s.d.cfg.Apps = nil
			s.d.cfg.Unpublished = map[string]time.Time{"coach": always}
			s.d.mu.Unlock()
			s.d.sweepPush(nil)
		},
		"the phone left the app": func(s *scene, p *phone) {
			if rec := s.send("coach", ownerID, http.MethodPost, pushPath, fmt.Sprintf(`{"key": %q, "remove": true}`, p.device.key)); rec.Code != http.StatusOK {
				s.t.Fatalf("leaving: %d", rec.Code)
			}
		},
	} {
		t.Run(what, func(t *testing.T) {
			s, p := lost(t, os.Remove)
			s.live(time.Hour)
			take(s, p)
			s.live(time.Hour)
			if got := s.manifest(p).Kind; got != mailbox.KindRemoved {
				t.Errorf("the owner's phone's slot holds %q", got)
			}
			if regs := s.d.pilot.reg.All(); len(regs) > 0 {
				t.Errorf("registrations left: %+v", regs)
			}
		})
	}
}

// Someone taken off everything while the tailnet can't be changed leaves it at the next
// sync that can, with every tag they have, one nothing on record explains among them, over
// a restart too. That is then done: nothing is noted of the device any more.
func TestSomeoneTakenOffEverythingLeavesOnceTheTailnetAnswers(t *testing.T) {
	for _, restart := range []bool{false, true} {
		d, f := testDaemon(t)
		claimSam(t, d)
		d.background.Wait()
		f.Mu.Lock()
		f.Devices = []tsapi.Device{{ID: "9", NodeID: "nSam", Tags: []string{policy.GuestTag("coach"), policy.GuestTag("notes")}, Authorized: true},
			{ID: "c", NodeID: "ncoach", Tags: []string{policy.AppTag("coach")}, Authorized: true}}
		token := f.Token
		f.Token = "another" // the connector's has expired
		f.Mu.Unlock()
		inTailnet := func() bool {
			f.Mu.Lock()
			defer f.Mu.Unlock()
			return slices.ContainsFunc(f.Devices, func(d tsapi.Device) bool { return d.NodeID == "nSam" })
		}
		res, err := d.revoke("Sam", "", false)
		if err != nil || len(res.Errors) != 1 || !strings.Contains(res.Errors[0], "retried every few minutes") || !inTailnet() {
			t.Fatalf("restart %v: revoking with no access to the tailnet: %+v, %v", restart, res, err)
		}
		d.syncOnce()
		if restart {
			sh, err := openSharing(d.stateDir, d.root)
			if err != nil {
				t.Fatal(err)
			}
			d.sh = sh
		}
		f.Mu.Lock()
		f.Token = token
		f.Mu.Unlock()
		d.syncOnce()
		if inTailnet() {
			t.Errorf("restart %v: Sam's device is still in the tailnet", restart)
		}
		if st, err := loadSharingState(d.sh.path); err != nil || len(st.Strip) > 0 || len(d.sh.st.Strip) > 0 {
			t.Errorf("restart %v: still noted: %v, %v, %v", restart, st.Strip, d.sh.st.Strip, err)
		}
	}
}
