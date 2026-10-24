package main

import (
	"crypto/ed25519"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"net"
	"net/http"
	"net/http/httptest"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/snowy-ghost/ovenlight/connector/internal/copies"
	"github.com/snowy-ghost/ovenlight/connector/internal/mailbox"
	"github.com/snowy-ghost/ovenlight/connector/internal/push"
)

// mailboxDaemon is pilotDaemon with the coach app served by a copyApp, its copies on the
// test clock, and a purchase stored.
func mailboxDaemon(t *testing.T) (*daemon, *fakeRelay, *testClock, *copyApp) {
	t.Helper()
	d, relay, clock := pilotDaemon(t)
	n, a := serveCopyApp(t, d)
	n.copies.Now = clock.now
	d.pilot.setTransaction(signedTransaction(monthly, wireT0.Add(30*24*time.Hour)))
	return d, relay, clock, a
}

func (f *fakeRelay) object(key string) []byte {
	f.mu.Lock()
	defer f.mu.Unlock()
	return f.box[key]
}

func (f *fakeRelay) objects(kind string) []string {
	f.mu.Lock()
	defer f.mu.Unlock()
	var out []string
	for name := range f.box {
		if strings.HasPrefix(name, kind+"/") {
			out = append(out, name)
		}
	}
	return out
}

func (f *fakeRelay) puts() int {
	f.mu.Lock()
	defer f.mu.Unlock()
	n := 0
	for _, c := range f.requests {
		if strings.HasPrefix(c.Path, "/v1/box/") && c.Path != "/v1/box/index" {
			n++
		}
	}
	return n
}

func slotOf(t *testing.T, dv device) string {
	t.Helper()
	raw, err := push.ParseKey(dv.key)
	if err != nil {
		t.Fatal(err)
	}
	return push.BoxManifest + "/" + mailbox.SlotName(raw)
}

// openSlot opens the device's manifest as the relay holds it.
func openSlot(t *testing.T, relay *fakeRelay, dv device) mailbox.Manifest {
	t.Helper()
	sealed := relay.object(slotOf(t, dv))
	if sealed == nil {
		t.Fatal("the relay holds no manifest for the device")
	}
	plain, err := mailbox.OpenManifest(dv.priv, sealed)
	if err != nil {
		t.Fatal(err)
	}
	var man mailbox.Manifest
	if err := json.Unmarshal(plain, &man); err != nil {
		t.Fatal(err)
	}
	return man
}

// bodyOf opens one entry's body as the relay holds it.
func bodyOf(t *testing.T, relay *fakeRelay, e mailbox.Entry) string {
	t.Helper()
	key, _ := base64.StdEncoding.DecodeString(e.Key)
	plain, err := mailbox.OpenBody(key, relay.object(push.BoxBody+"/"+e.Chunk))
	if err != nil {
		t.Fatalf("%s's body: %v", e.Path, err)
	}
	if sum := sha256.Sum256(plain); hex.EncodeToString(sum[:]) != e.Body {
		t.Fatalf("%s's body doesn't match its hash", e.Path)
	}
	return string(plain)
}

func entryPaths(man mailbox.Manifest) []string {
	var out []string
	for _, e := range man.Entries {
		out = append(out, e.Path)
	}
	return out
}

func TestMailboxRound(t *testing.T) {
	d, relay, clock, _ := mailboxDaemon(t)
	n := d.nodes["coach"]
	phone, tablet := newDevice(t, "a1"), newDevice(t, "b2")
	register(n, ownerID, phone.body(true))
	register(n, Identity{Login: ownerID.Login, Name: "Alex", DeviceID: "nIPad"}, tablet.body(false))
	for _, p := range []string{"/", "/app.js"} {
		getAs(n, ownerID, p)
	}
	d.mailboxRound()

	// Each device gets its own sealed manifest, naming one shared object per body.
	man := openSlot(t, relay, phone)
	if man.Kind != mailbox.KindCopy || man.Host != "coach.tail1.ts.net" || !slices.Equal(entryPaths(man), []string{"/", "/app.js"}) ||
		man.Seq < clock.now().UnixMilli() || !strings.Contains(string(man.Whoami), `"role":"owner"`) {
		t.Fatalf("the phone's manifest: %+v", man)
	}
	if got := bodyOf(t, relay, man.Entries[0]); got != "<h1>Hello, Alex</h1>" {
		t.Errorf("the start page: %q", got)
	}
	if other := openSlot(t, relay, tablet); other.Entries[1].Chunk != man.Entries[1].Chunk {
		t.Error("equal bodies went up twice")
	}
	if len(relay.objects(push.BoxBody)) != 2 {
		t.Errorf("bodies held: %v", relay.objects(push.BoxBody))
	}
	// Only the phone with notifications on is woken.
	wakes := relay.calls("/v1/wake")
	if len(wakes) != 1 || len(wakes[0].Body["devices"].([]any)) != 1 || wakes[0].Body["devices"].([]any)[0].(map[string]any)["token"] != phone.token {
		t.Fatalf("wakes: %+v", wakes)
	}

	// Nothing changed: nothing goes up again, and no one is woken.
	puts := relay.puts()
	clock.add(2 * time.Minute)
	d.mailboxRound()
	if relay.puts() != puts || len(relay.calls("/v1/wake")) != 1 {
		t.Fatalf("an unchanged round sent %d objects and woke %d times", relay.puts()-puts, len(relay.calls("/v1/wake")))
	}

	// A change within the pace waits for it, then goes with a higher seq.
	d.cfg.OwnerLabel = "Alexandra"
	clock.add(2 * time.Minute)
	d.mailboxRound()
	if relay.puts() != puts {
		t.Fatal("a change went up within 15 minutes of the last")
	}
	if due := d.pilot.box.nextRound(); !due.Before(clock.now().Add(mailboxPace)) {
		t.Errorf("the next round is due %v, after the pace", due)
	}
	clock.add(mailboxPace)
	d.mailboxRound()
	again := openSlot(t, relay, phone)
	if again.Seq <= man.Seq || bodyOf(t, relay, again.Entries[0]) != "<h1>Hello, Alexandra</h1>" || len(relay.calls("/v1/wake")) != 2 {
		t.Fatalf("after the change: seq %d after %d, wakes %d", again.Seq, man.Seq, len(relay.calls("/v1/wake")))
	}
	// The old start page's body goes from the relay a round later, once no manifest names it.
	clock.add(2 * time.Minute)
	d.mailboxRound()
	if len(relay.objects(push.BoxBody)) != 2 {
		t.Errorf("bodies held after the change: %v", relay.objects(push.BoxBody))
	}

	// A copy sent unchanged is sent again before it's old, without a wake.
	clock.add(mailboxRefresh)
	d.mailboxRound()
	if refreshed := openSlot(t, relay, phone); refreshed.Seq <= again.Seq || !refreshed.Made.After(again.Made) || len(relay.calls("/v1/wake")) != 2 {
		t.Errorf("refresh: %+v", refreshed)
	}

	// A lost ledger starts over above the relay's seq, which follows the clock.
	d.pilot.box.ledger.Edit(func(r *mailbox.Record) {
		*r = mailbox.Record{Bodies: map[string]mailbox.Chunk{}, Slots: map[string]mailbox.Slot{}}
	})
	clock.add(time.Minute)
	d.mailboxRound()
	if after := openSlot(t, relay, phone); bodyOf(t, relay, after.Entries[0]) != "<h1>Hello, Alexandra</h1>" {
		t.Errorf("after losing the ledger: %+v", after)
	}

	// A phone that removes the app has its manifest deleted.
	whoIsAs(n, ownerID)
	rec := register(n, ownerID, `{"remove": true, "token": "`+phone.token+`"}`)
	if rec.Code != 200 {
		t.Fatal(rec.Body)
	}
	clock.add(time.Minute)
	d.mailboxRound()
	if relay.object(slotOf(t, phone)) != nil || relay.object(slotOf(t, tablet)) == nil {
		t.Error("the removed phone's manifest stayed, or the tablet's went")
	}
}

func TestMailboxNeedsAPurchase(t *testing.T) {
	d, relay, clock, _ := mailboxDaemon(t)
	n := d.nodes["coach"]
	phone := newDevice(t, "a1")
	register(n, ownerID, phone.body(true))
	getAs(n, ownerID, "/")

	d.pilot.forgetTransaction()
	d.mailboxRound()
	if len(relay.requests) != 0 {
		t.Fatalf("without a purchase: %+v", relay.requests)
	}

	// A 402 holds the mailbox back for an hour, unless the purchase changes.
	d.pilot.setTransaction(signedTransaction(monthly, wireT0.Add(30*24*time.Hour)))
	relay.setRefuse(&push.Error{Status: http.StatusPaymentRequired, Code: push.CodeNotSubscribed})
	d.mailboxRound()
	relay.setRefuse(nil)
	clock.add(59 * time.Minute)
	d.mailboxRound()
	if got := len(relay.calls("/v1/box/index")); got != 1 {
		t.Fatalf("indexes within the hour of a 402: %d", got)
	}
	if v := d.pilotView(); !v.Refused {
		t.Errorf("the view after a 402: %+v", v)
	}
	clock.add(time.Minute)
	d.mailboxRound()
	if relay.object(slotOf(t, phone)) == nil {
		t.Fatal("nothing went up after the hour")
	}

	// The relay's renewal replaces the stored purchase.
	renewed := signedTransaction(monthly, wireT0.Add(60*24*time.Hour))
	d.pilot.relay.Renewed(renewed)
	if d.pilot.st.Transaction != renewed {
		t.Error("the renewal wasn't kept")
	}

	// A rate limit holds it for its Retry-After, pokes or not.
	relay.setRefuse(&push.Error{Status: http.StatusTooManyRequests, Code: push.CodeRateLimited, RetryAfter: 5 * time.Minute})
	clock.add(time.Minute)
	d.mailboxRound()
	relay.setRefuse(nil)
	indexes := len(relay.calls("/v1/box/index"))
	clock.add(4 * time.Minute)
	d.mailboxRound()
	if len(relay.calls("/v1/box/index")) != indexes {
		t.Error("asked again within the Retry-After")
	}
	clock.add(time.Minute)
	d.mailboxRound()
	if len(relay.calls("/v1/box/index")) != indexes+1 {
		t.Error("not asked again after the Retry-After")
	}
}

// A guest removed while a round sends their copy gets the revocation after it, with a
// higher seq, sealed for the device after its registration is gone. A guest Keep Warm
// stops keeping copies for gets the off record.
func TestMailboxRevocations(t *testing.T) {
	d, relay, clock, _ := mailboxDaemon(t)
	n := d.nodes["coach"]
	app := n.App()
	app.KeepWarm = keepWarmEveryone
	n.setApp(app)
	d.cfg.Apps[0] = app
	sam := claimSam(t, d)
	samDevice := samDev
	tablet, kim := newDevice(t, "b2"), newDevice(t, "c3")
	register(n, samDevice, tablet.body(true))
	getAs(n, samDevice, "/")

	// The round's upload of Sam's manifest stalls while the owner removes Sam.
	slot := slotOf(t, tablet)
	removed := make(chan struct{})
	relay.mu.Lock()
	relay.putHook = func(name string) {
		if name == slot {
			relay.mu.Lock()
			relay.putHook = nil
			relay.mu.Unlock()
			if _, err := d.revoke(strings.TrimPrefix(sam, "guest:"), "", true); err != nil {
				t.Error(err)
			}
			close(removed)
		}
	}
	relay.mu.Unlock()
	d.mailboxRound()
	<-removed
	if regs := d.pilot.reg.For("coach", func(reg push.Registration) bool { return reg.UserID == sam }); len(regs) != 0 {
		t.Fatalf("Sam's registration stayed: %+v", regs)
	}
	copied := openSlot(t, relay, tablet)
	if copied.Kind != mailbox.KindCopy {
		t.Fatalf("the stalled upload: %+v", copied)
	}
	clock.add(time.Minute)
	d.mailboxRound()
	revoked := openSlot(t, relay, tablet)
	if revoked.Kind != mailbox.KindRemoved || revoked.Seq <= copied.Seq || len(revoked.Entries) != 0 || revoked.Host != "coach.tail1.ts.net" {
		t.Fatalf("the revocation: %+v", revoked)
	}
	if w := relay.calls("/v1/wake"); w[len(w)-1].Body["devices"].([]any)[0].(map[string]any)["token"] != tablet.token {
		t.Error("the removed phone wasn't woken")
	}
	// It stays for 30 days, then goes.
	clock.add(mailbox.RevocationKept - 2*time.Minute)
	d.mailboxRound()
	if relay.object(slot) == nil {
		t.Error("the revocation went early")
	}
	clock.add(2 * time.Minute)
	d.mailboxRound()
	if relay.object(slot) != nil {
		t.Error("the revocation outstayed its 30 days")
	}

	// Kim, a guest whose copies Keep Warm then stops keeping, gets the off record.
	res, err := d.createInvite(guestRef{To: "Kim"}, "coach", "terminal", false)
	if err != nil {
		t.Fatal(err)
	}
	link, _ := parseInviteLink(res.Link)
	if code, out := claim(t, d, kimDev, link.Key); code != 200 {
		t.Fatalf("claim: %d %v", code, out)
	}
	register(n, kimDev, kim.body(false))
	getAs(n, kimDev, "/")
	clock.add(time.Minute)
	d.mailboxRound()
	if openSlot(t, relay, kim).Kind != mailbox.KindCopy {
		t.Fatal("Kim got no copy")
	}
	app.KeepWarm = keepWarmOwner
	n.setApp(app)
	d.cfg.Apps[0] = app
	clock.add(time.Minute)
	d.mailboxRound()
	if off := openSlot(t, relay, kim); off.Kind != mailbox.KindOff {
		t.Fatalf("after Keep Warm stopped: %+v", off)
	}
	// Removed after that, Kim's phone still hears so, though it may never have fetched off.
	if _, err := d.revoke(res.Invite.Person, "", true); err != nil {
		t.Fatal(err)
	}
	clock.add(time.Minute)
	d.mailboxRound()
	if gone := openSlot(t, relay, kim); gone.Kind != mailbox.KindRemoved {
		t.Fatalf("after Kim was removed: %+v", gone)
	}
}

// A round builds no copy it couldn't send, none of a person sent one within the pace,
// and sends none made before the last write.
func TestMailboxPaceAndLateWrites(t *testing.T) {
	d, relay, clock, a := mailboxDaemon(t)
	n := d.nodes["coach"]
	phone := newDevice(t, "a1")
	register(n, ownerID, phone.body(true))
	getAs(n, ownerID, "/")
	d.mailboxRound()
	replays := func() int {
		a.mu.Lock()
		defer a.mu.Unlock()
		return len(a.copied)
	}
	built := replays()

	d.cfg.OwnerLabel = "Alexandra"
	clock.add(2 * time.Minute)
	d.mailboxRound()
	if replays() != built || relay.object(slotOf(t, phone)) == nil {
		t.Fatalf("within the pace: %d replays, manifest held %v", replays()-built, relay.object(slotOf(t, phone)) != nil)
	}
	if due := d.pilot.box.nextRound(); !due.Equal(wireT0.Add(mailboxPace)) {
		t.Errorf("the next round is due %v", due)
	}

	clock.add(mailboxPace)
	d.mailboxRound()
	if replays() == built || bodyOf(t, relay, openSlot(t, relay, phone).Entries[0]) != "<h1>Hello, Alexandra</h1>" {
		t.Fatal("the round after the pace didn't send the change")
	}

	// A write through the app lands just after a round built the copy: the next round
	// doesn't get that copy back from Build, but one with the write.
	clock.add(mailboxPace + time.Minute)
	d.mailboxRound()
	clock.add(20 * time.Second)
	d.cfg.OwnerLabel = "Al"
	whoIsAs(n, ownerID)
	n.ServeHTTP(httptest.NewRecorder(), httptest.NewRequest(http.MethodPost, "https://coach.tail1.ts.net/api/recipes", nil))
	clock.add(20 * time.Second)
	d.mailboxRound()
	if got := bodyOf(t, relay, openSlot(t, relay, phone).Entries[0]); got != "<h1>Hello, Al</h1>" {
		t.Fatalf("after the write: %q", got)
	}
}

// A round between a guest's removal and sweepPush keeps their slot, so the revocation
// sweepPush then hands over still finds it.
func TestMailboxRevocationAfterARound(t *testing.T) {
	d, relay, clock, _ := mailboxDaemon(t)
	n := d.nodes["coach"]
	app := n.App()
	app.KeepWarm = keepWarmEveryone
	n.setApp(app)
	d.cfg.Apps[0] = app
	claimSam(t, d)
	tablet := newDevice(t, "b2")
	register(n, samDev, tablet.body(true))
	getAs(n, samDev, "/")
	d.mailboxRound()
	if openSlot(t, relay, tablet).Kind != mailbox.KindCopy {
		t.Fatal("Sam got no copy")
	}
	now := clock.now()
	d.sh.mu.Lock()
	for i := range d.sh.st.Guests {
		d.sh.st.Guests[i].RemovedAt = &now
	}
	d.sh.mu.Unlock()
	clock.add(time.Minute)
	d.mailboxRound()
	d.sweepPush()
	clock.add(time.Minute)
	d.mailboxRound()
	if got := openSlot(t, relay, tablet); got.Kind != mailbox.KindRemoved {
		t.Fatalf("after the sweep: %+v", got)
	}
}

// A phone is asked to wake at most twice an hour, as the relay would pace it anyway.
func TestMailboxWakesTwiceAnHour(t *testing.T) {
	d, relay, clock, _ := mailboxDaemon(t)
	n := d.nodes["coach"]
	phone := newDevice(t, "a1")
	register(n, ownerID, phone.body(true))
	getAs(n, ownerID, "/")
	for i, name := range []string{"A", "B", "C", "D", "E"} {
		d.cfg.OwnerLabel = name
		d.mailboxRound()
		if got := bodyOf(t, relay, openSlot(t, relay, phone).Entries[0]); got != "<h1>Hello, "+name+"</h1>" {
			t.Fatalf("copy %d: %q", i, got)
		}
		clock.add(mailboxPace)
	}
	// Sent at 0, 15, 30, 45 and 60 minutes: woken at 0, 15 and 60.
	if got := len(relay.calls("/v1/wake")); got != 3 {
		t.Errorf("wakes asked: %d", got)
	}
}

// A person the app answers only with errors keeps their last copy, and holds back no
// one else's, starters included.
func TestMailboxOnePersonFails(t *testing.T) {
	d, relay, clock, a := mailboxDaemon(t)
	n := d.nodes["coach"]
	app := n.App()
	app.KeepWarm = keepWarmEveryone
	n.setApp(app)
	d.cfg.Apps[0] = app
	claimSam(t, d)
	phone, tablet := newDevice(t, "a1"), newDevice(t, "b2")
	register(n, ownerID, phone.body(true))
	register(n, samDev, tablet.body(true))
	getAs(n, ownerID, "/")
	getAs(n, samDev, "/")
	d.mailboxRound()
	a.mu.Lock()
	a.fails = "Sam"
	a.mu.Unlock()
	if _, err := d.createInvite(guestRef{To: "Kim"}, "coach", "terminal", false); err != nil {
		t.Fatal(err)
	}
	d.cfg.OwnerLabel = "Alexandra"
	clock.add(mailboxPace)
	d.mailboxRound()
	if got := bodyOf(t, relay, openSlot(t, relay, phone).Entries[0]); got != "<h1>Hello, Alexandra</h1>" || len(relay.objects(push.BoxStarter)) != 1 {
		t.Fatalf("the owner's copy %q, starters %d", got, len(relay.objects(push.BoxStarter)))
	}
	if openSlot(t, relay, tablet).Kind != mailbox.KindCopy {
		t.Error("Sam's last copy went")
	}
}

// A hung app uses only its share of the round's building time: an app after it still
// builds and sends.
func TestMailboxHungAppHoldsNoOther(t *testing.T) {
	d, relay, clock, a := mailboxDaemon(t)
	addApp(d, App{Name: "Zeta", Slug: "zeta", Shareable: true})
	z := d.nodes["zeta"]
	other := &copyApp{}
	srv := httptest.NewServer(other)
	t.Cleanup(srv.Close)
	app := z.App()
	app.Port = srv.Listener.Addr().(*net.TCPAddr).Port
	z.setApp(app)
	d.cfg.Apps[1] = app
	z.setOwner(d.cfg.Owner)
	z.copies.Now = clock.now
	t.Cleanup(z.copies.Flush)
	coach, zeta := newDevice(t, "a1"), newDevice(t, "b2")
	register(d.nodes["coach"], ownerID, coach.body(true))
	getAs(d.nodes["coach"], ownerID, "/")
	whoIsAs(z, ownerID)
	z.ServeHTTP(httptest.NewRecorder(), httptest.NewRequest(http.MethodPost, "https://zeta.tail1.ts.net"+pushPath, strings.NewReader(zeta.body(true))))
	z.ServeHTTP(httptest.NewRecorder(), httptest.NewRequest(http.MethodGet, "https://zeta.tail1.ts.net/", nil))
	d.mailboxRound()

	hang := make(chan struct{})
	t.Cleanup(func() { close(hang) })
	a.mu.Lock()
	a.hang = hang
	a.mu.Unlock()
	was := planTimeout
	planTimeout = 400 * time.Millisecond
	t.Cleanup(func() { planTimeout = was })
	d.cfg.OwnerLabel = "Alexandra"
	clock.add(mailboxPace)
	d.mailboxRound()
	if got := bodyOf(t, relay, openSlot(t, relay, zeta).Entries[0]); got != "<h1>Hello, Alexandra</h1>" {
		t.Fatalf("the app after the hung one: %q", got)
	}
}

// A round whose builds run out of time leaves the unbuilt copies as they were sent, and
// still sends the rest, revocations first.
func TestMailboxPlanTimeout(t *testing.T) {
	d, relay, clock, a := mailboxDaemon(t)
	n := d.nodes["coach"]
	app := n.App()
	app.KeepWarm = keepWarmEveryone
	n.setApp(app)
	d.cfg.Apps[0] = app
	sam := claimSam(t, d)
	phone, tablet := newDevice(t, "a1"), newDevice(t, "b2")
	register(n, ownerID, phone.body(true))
	register(n, samDev, tablet.body(true))
	getAs(n, ownerID, "/")
	getAs(n, samDev, "/")
	d.mailboxRound()
	hang := make(chan struct{})
	t.Cleanup(func() { close(hang) })
	a.mu.Lock()
	a.hang = hang
	a.mu.Unlock()
	was := planTimeout
	planTimeout = 50 * time.Millisecond
	t.Cleanup(func() { planTimeout = was })
	if _, err := d.revoke(strings.TrimPrefix(sam, "guest:"), "", true); err != nil {
		t.Fatal(err)
	}
	clock.add(mailboxPace)
	d.mailboxRound()
	if got := openSlot(t, relay, tablet); got.Kind != mailbox.KindRemoved {
		t.Fatalf("Sam's revocation: %+v", got)
	}
	if openSlot(t, relay, phone).Kind != mailbox.KindCopy {
		t.Error("the owner's last copy went")
	}
}

// A write whose round finds the app not answering, or its node not up, brings another
// round in mailboxRetry, for an hour after the write.
func TestMailboxRetriesAWrite(t *testing.T) {
	d, relay, clock, a := mailboxDaemon(t)
	n := d.nodes["coach"]
	phone := newDevice(t, "a1")
	register(n, ownerID, phone.body(true))
	getAs(n, ownerID, "/")
	d.mailboxRound()
	clock.add(mailboxPace)
	d.pilot.pokeMailboxSoon("coach")
	d.cfg.OwnerLabel = "Alexandra"
	a.down.Store(true)
	clock.add(time.Minute)
	d.mailboxRound()
	if due := d.pilot.box.nextRound(); due.After(clock.now().Add(mailboxRetry)) {
		t.Fatalf("after a failed build: due %v", due.Sub(clock.now()))
	}
	a.down.Store(false)
	clock.add(mailboxRetry)
	d.mailboxRound()
	if got := bodyOf(t, relay, openSlot(t, relay, phone).Entries[0]); got != "<h1>Hello, Alexandra</h1>" {
		t.Fatalf("after the retry: %q", got)
	}
	if due := d.pilot.box.nextRound(); !due.Equal(clock.now().Add(mailboxBackstop)) {
		t.Errorf("once the write went: due %v", due.Sub(clock.now()))
	}
	// An hour on, a failed build is left to the backstop.
	a.down.Store(true)
	clock.add(time.Hour)
	d.mailboxRound()
	if due := d.pilot.box.nextRound(); !due.Equal(clock.now().Add(mailboxBackstop)) {
		t.Errorf("an hour after the write: due %v", due.Sub(clock.now()))
	}
}

// A person the app refuses their start page has their phones wipe their copy.
func TestMailboxStartPageRefused(t *testing.T) {
	d, relay, clock, a := mailboxDaemon(t)
	n := d.nodes["coach"]
	app := n.App()
	app.KeepWarm = keepWarmEveryone
	n.setApp(app)
	d.cfg.Apps[0] = app
	claimSam(t, d)
	tablet := newDevice(t, "b2")
	register(n, samDev, tablet.body(true))
	getAs(n, samDev, "/")
	d.mailboxRound()
	a.mu.Lock()
	a.refuses = "Sam"
	a.mu.Unlock()
	// Refused 10 minutes apart, the start page ends the copy.
	for range 2 {
		clock.add(mailboxPace)
		d.mailboxRound()
	}
	if got := openSlot(t, relay, tablet); got.Kind != mailbox.KindOff {
		t.Fatalf("after the start page was refused: %+v", got)
	}
}

// A body that doesn't go is tried once a round, however many copies name it.
func TestMailboxCutBodyOncePerRound(t *testing.T) {
	d, relay, _, _ := mailboxDaemon(t)
	n := d.nodes["coach"]
	register(n, ownerID, newDevice(t, "a1").body(true))
	register(n, Identity{Login: ownerID.Login, Name: "Alex", DeviceID: "nIPad"}, newDevice(t, "b2").body(true))
	getAs(n, ownerID, "/")
	relay.mu.Lock()
	relay.refuseFor = func(path string) *push.Error {
		if strings.HasPrefix(path, "/v1/box/c/") {
			return errCut
		}
		return nil
	}
	relay.mu.Unlock()
	d.mailboxRound()
	if got := relay.putsOf(push.BoxBody); got != 1 {
		t.Errorf("tries of the one body: %d", got)
	}
}

// A manifest whose seq the relay holds higher, from a clock set back, isn't sent every
// round: it waits like any refused object, until the clock has passed it.
func TestMailboxSeqAhead(t *testing.T) {
	d, relay, clock, _ := mailboxDaemon(t)
	n := d.nodes["coach"]
	phone := newDevice(t, "a1")
	register(n, ownerID, phone.body(true))
	getAs(n, ownerID, "/")
	d.mailboxRound()
	relay.mu.Lock()
	relay.seqs[slotOf(t, phone)] = clock.now().Add(time.Hour).UnixMilli()
	relay.mu.Unlock()
	d.cfg.OwnerLabel = "Alexandra"
	clock.add(mailboxPace)
	puts := relay.putsOf(push.BoxManifest)
	for range 15 {
		d.mailboxRound()
		clock.add(2 * time.Minute)
	}
	if got := relay.putsOf(push.BoxManifest) - puts; got != 1 {
		t.Errorf("manifest tries in 30 minutes: %d", got)
	}
	clock.add(mailboxRefresh)
	d.mailboxRound()
	if got := bodyOf(t, relay, openSlot(t, relay, phone).Entries[0]); got != "<h1>Hello, Alexandra</h1>" {
		t.Errorf("once the clock passed the relay's seq: %q", got)
	}
}

// An app's size counts its slots kept as last sent, so pacing can't take it past
// maxBoxApp.
func TestMailboxAppSize(t *testing.T) {
	r := &boxRound{
		rec: mailbox.Record{
			Bodies: map[string]mailbox.Chunk{"a": {Size: 40 << 20}, "b": {Size: 30 << 20}},
			Slots:  map[string]mailbox.Slot{"m/x": {App: "coach", Bodies: []string{"a"}}, "m/y": {App: "other", Bodies: []string{"b"}}},
		},
		kept: map[string]bool{"m/x": true, "m/y": true},
	}
	built := &boxTarget{man: mailbox.Manifest{Entries: []mailbox.Entry{{Entry: copies.Entry{Body: "a", Size: 40 << 20}}, {Entry: copies.Entry{Body: "c", Size: 30 << 20}}}}}
	if got := r.bodiesSize("coach", []*boxTarget{built}); got != 70<<20 {
		t.Errorf("coach's bodies: %d MiB", got>>20)
	}
	if got := r.bodiesSize("coach", nil); got != 40<<20 {
		t.Errorf("coach's paced bodies: %d MiB", got>>20)
	}
}

// A body that doesn't go up holds back only the copies that name it.
func TestMailboxBodyCutOff(t *testing.T) {
	d, relay, clock, _ := mailboxDaemon(t)
	n := d.nodes["coach"]
	app := n.App()
	app.KeepWarm = keepWarmEveryone
	n.setApp(app)
	d.cfg.Apps[0] = app
	claimSam(t, d)
	phone, tablet := newDevice(t, "a1"), newDevice(t, "b2")
	register(n, ownerID, phone.body(true))
	register(n, samDev, tablet.body(true))
	getAs(n, ownerID, "/")
	getAs(n, samDev, "/")
	cut := false
	relay.mu.Lock()
	relay.refuseFor = func(path string) *push.Error {
		if strings.HasPrefix(path, "/v1/box/c/") && !cut {
			cut = true
			return errCut
		}
		return nil
	}
	relay.mu.Unlock()
	d.mailboxRound()
	if got := len(relay.objects(push.BoxManifest)); got != 1 {
		t.Fatalf("manifests after one body was cut off: %d", got)
	}
	if due := d.pilot.box.nextRound(); due.After(clock.now().Add(mailboxRetry)) {
		t.Errorf("the next round is due %v", due)
	}
	clock.add(mailboxRetry)
	d.mailboxRound()
	if openSlot(t, relay, phone).Kind != mailbox.KindCopy || openSlot(t, relay, tablet).Kind != mailbox.KindCopy {
		t.Fatal("the copy cut off didn't follow")
	}
}

// putsOf is how many PUTs of a kind of object the relay was sent.
func (f *fakeRelay) putsOf(kind string) int {
	f.mu.Lock()
	defer f.mu.Unlock()
	n := 0
	for _, c := range f.requests {
		if strings.HasPrefix(c.Path, "/v1/box/"+kind+"/") {
			n++
		}
	}
	return n
}

// What the relay refuses holds back only what it has to: revocations go first, the
// bodies of a round stopped before their manifests aren't sent again, a starter whose
// name another connector holds is skipped, and a refused wake holds back no upload.
func TestMailboxRefusals(t *testing.T) {
	d, relay, clock, _ := mailboxDaemon(t)
	n := d.nodes["coach"]
	app := n.App()
	app.KeepWarm = keepWarmEveryone
	n.setApp(app)
	d.cfg.Apps[0] = app
	sam := claimSam(t, d)
	phone, tablet := newDevice(t, "a1"), newDevice(t, "b2")
	register(n, ownerID, phone.body(true))
	register(n, samDev, tablet.body(true))
	getAs(n, ownerID, "/")
	getAs(n, ownerID, "/app.js")
	getAs(n, samDev, "/")
	d.mailboxRound()
	if openSlot(t, relay, tablet).Kind != mailbox.KindCopy {
		t.Fatal("Sam got no copy")
	}

	// Sam is removed as the owner's copy changes, and the relay rate-limits the owner's
	// manifest: Sam's removal lands anyway.
	if _, err := d.revoke(strings.TrimPrefix(sam, "guest:"), "", true); err != nil {
		t.Fatal(err)
	}
	d.cfg.OwnerLabel = "Alexandra"
	phoneSlot := "/v1/box/" + slotOf(t, phone)
	relay.mu.Lock()
	relay.refuseFor = func(path string) *push.Error {
		if path == phoneSlot {
			return &push.Error{Status: http.StatusTooManyRequests, Code: push.CodeRateLimited, RetryAfter: time.Minute}
		}
		return nil
	}
	relay.mu.Unlock()
	bodies := relay.putsOf(push.BoxBody)
	clock.add(mailboxPace)
	d.mailboxRound()
	if got := openSlot(t, relay, tablet); got.Kind != mailbox.KindRemoved {
		t.Fatalf("Sam's revocation waited behind the owner's copy: %+v", got)
	}
	// The new start page went up, and isn't sent again, however many rounds its manifest
	// takes to land.
	if relay.putsOf(push.BoxBody) != bodies+1 {
		t.Fatalf("bodies sent: %d", relay.putsOf(push.BoxBody)-bodies)
	}
	clock.add(time.Minute)
	d.mailboxRound()
	relay.mu.Lock()
	relay.refuseFor = nil
	relay.mu.Unlock()
	clock.add(time.Minute)
	d.mailboxRound()
	if man := openSlot(t, relay, phone); bodyOf(t, relay, man.Entries[0]) != "<h1>Hello, Alexandra</h1>" || relay.putsOf(push.BoxBody) != bodies+1 {
		t.Fatalf("after the rate limit: %d bodies sent", relay.putsOf(push.BoxBody)-bodies)
	}

	// A leaked invite link took the starter's name: the rest goes, the loop isn't held,
	// and the starter isn't tried again while it's unchanged.
	if _, err := d.createInvite(guestRef{To: "Kim"}, "coach", "terminal", false); err != nil {
		t.Fatal(err)
	}
	relay.mu.Lock()
	relay.refuseFor = func(path string) *push.Error {
		switch {
		case strings.HasPrefix(path, "/v1/box/s/"):
			return &push.Error{Status: http.StatusForbidden, Code: push.CodeNotYours}
		case path == "/v1/wake":
			return &push.Error{Status: http.StatusTooManyRequests, Code: push.CodeRateLimited, RetryAfter: 10 * time.Hour}
		}
		return nil
	}
	relay.mu.Unlock()
	clock.add(time.Minute)
	d.mailboxRound()
	indexes := len(relay.calls("/v1/box/index"))
	clock.add(2 * time.Minute)
	d.mailboxRound()
	if starters := relay.putsOf(push.BoxStarter); starters != 1 || len(relay.calls("/v1/box/index")) != indexes+1 {
		t.Fatalf("starter tries %d, indexes after the refusal %d", relay.putsOf(push.BoxStarter), len(relay.calls("/v1/box/index"))-indexes)
	}

	// The relay refuses a wake for the rest of the day: the copies still go.
	d.cfg.OwnerLabel = "Al"
	clock.add(mailboxPace)
	d.mailboxRound()
	d.cfg.OwnerLabel = "Alex"
	clock.add(mailboxPace)
	d.mailboxRound()
	if man := openSlot(t, relay, phone); bodyOf(t, relay, man.Entries[0]) != "<h1>Hello, Alex</h1>" {
		t.Fatal("a refused wake held back the uploads")
	}
}

// A starter copy is built as the person invited, holds only what answers them as it does
// the owner and no page but the start page, is signed with the key the link carries, and
// goes once the invite is used.
func TestMailboxStarter(t *testing.T) {
	d, relay, clock, a := mailboxDaemon(t)
	n := d.nodes["coach"]
	for _, p := range []string{"/", "/app.js", "/api/recipes", "/api/recipes?q=soup", "/notes/secret-plans"} {
		getAs(n, ownerID, p)
	}
	res, err := d.createInvite(guestRef{To: "Sam"}, "coach", "terminal", false)
	if err != nil {
		t.Fatal(err)
	}
	link, _ := parseInviteLink(res.Link)
	sign := linkField(t, res.Link, "sign")
	signer, err := base64.RawURLEncoding.DecodeString(sign)
	if err != nil || len(signer) != ed25519.PublicKeySize {
		t.Fatalf("the link's signing key: %q", sign)
	}
	if !strings.Contains(res.AppLink, "sign="+sign) {
		t.Error("the app link doesn't carry the signing key")
	}
	a.mu.Lock()
	a.copied = nil
	a.mu.Unlock()
	d.mailboxRound()

	name, key := mailbox.Starter(sha256.Sum256([]byte(link.Key)), link.Host)
	plain, err := mailbox.OpenStarter(key, signer, relay.object(push.BoxStarter+"/"+name))
	if err != nil {
		t.Fatalf("the starter: %v", err)
	}
	var man mailbox.Manifest
	json.Unmarshal(plain, &man)
	if man.Kind != mailbox.KindStarter || !slices.Equal(entryPaths(man), []string{"/", "/app.js"}) || man.Expires == nil ||
		!man.Expires.Equal(res.Invite.Expires.Add(claimGrace)) {
		t.Fatalf("the starter: %s", plain)
	}
	if got := bodyOf(t, relay, man.Entries[0]); got != "<h1>Hello, Sam</h1>" {
		t.Errorf("the starter's start page: %q", got)
	}
	a.mu.Lock()
	var asSam int
	for _, h := range a.copied {
		if h.Get("Ovenlight-User") == "Sam" {
			asSam++
			if h.Get("Ovenlight-Role") != "guest" || h.Get("Ovenlight-User-Id") != "guest:"+res.Invite.Person || h.Get("Tailscale-User-Login") != "" {
				t.Errorf("replayed as the invitee with %v", h)
			}
		}
	}
	a.mu.Unlock()
	if asSam == 0 {
		t.Error("nothing was replayed as the person invited")
	}

	// Claimed, the invite's starter goes, from the relay and from this computer.
	if code, out := claim(t, d, samDev, link.Key); code != 200 {
		t.Fatalf("claim: %d %v", code, out)
	}
	clock.add(time.Minute)
	d.mailboxRound()
	if relay.object(push.BoxStarter+"/"+name) != nil || len(relay.objects(push.BoxStarter)) != 0 {
		t.Error("a claimed invite's starter stayed")
	}
	if rs := n.copies.Requests(starterMember(res.Invite.ID)); len(rs) != 0 {
		t.Errorf("its pseudo-person's copy stayed: %+v", rs)
	}

	// Canceled, too.
	other, err := d.createInvite(guestRef{To: "Kim"}, "coach", "terminal", false)
	if err != nil {
		t.Fatal(err)
	}
	clock.add(time.Minute)
	d.mailboxRound()
	if len(relay.objects(push.BoxStarter)) != 1 {
		t.Fatal("no starter for the second invite")
	}
	if _, err := d.cancelInvite(other.Invite.ID); err != nil {
		t.Fatal(err)
	}
	clock.add(time.Minute)
	d.mailboxRound()
	if len(relay.objects(push.BoxStarter)) != 0 {
		t.Error("a canceled invite's starter stayed")
	}
}

// A start page that redirects brings the page it redirects to into the starter.
func TestMailboxStarterRedirect(t *testing.T) {
	d, relay, _, a := mailboxDaemon(t)
	n := d.nodes["coach"]
	a.rootMoved.Store(true)
	for _, p := range []string{"/", "/home", "/app.js", "/notes/secret-plans"} {
		getAs(n, ownerID, p)
	}
	res, err := d.createInvite(guestRef{To: "Sam"}, "coach", "terminal", false)
	if err != nil {
		t.Fatal(err)
	}
	link, _ := parseInviteLink(res.Link)
	signer, _ := base64.RawURLEncoding.DecodeString(linkField(t, res.Link, "sign"))
	d.mailboxRound()
	name, key := mailbox.Starter(sha256.Sum256([]byte(link.Key)), link.Host)
	plain, err := mailbox.OpenStarter(key, signer, relay.object(push.BoxStarter+"/"+name))
	if err != nil {
		t.Fatalf("the starter: %v", err)
	}
	var man mailbox.Manifest
	json.Unmarshal(plain, &man)
	if !slices.Equal(entryPaths(man), []string{"/", "/app.js", "/home"}) {
		t.Fatalf("the starter: %v", entryPaths(man))
	}
}

func linkField(t *testing.T, link, field string) string {
	t.Helper()
	_, frag, _ := strings.Cut(link, "#")
	for _, kv := range strings.Split(frag, "&") {
		if k, v, _ := strings.Cut(kv, "="); k == field {
			return v
		}
	}
	return ""
}

func TestPilotCounts(t *testing.T) {
	d, _, clock, _ := mailboxDaemon(t)
	n := d.nodes["coach"]
	phone := newDevice(t, "a1")

	// Misses come with a registration: missing and old for a copy the app keeps, copiesOff
	// for one it doesn't. A device counts at most maxMisses a day, however often it registers.
	register(n, ownerID, `{"token": "`+phone.token+`", "key": "`+phone.key+`", "enabled": true, "misses": {"none": 2, "old": 1}}`)
	register(n, ownerID, `{"token": "`+phone.token+`", "key": "`+phone.key+`", "enabled": true, "misses": {"none": 1000}}`)
	register(n, ownerID, `{"token": "`+phone.token+`", "key": "`+phone.key+`", "enabled": true, "misses": {"old": 50}}`)

	// A claim counts its wait from a minute up, at most 8 days.
	res, _ := d.createInvite(guestRef{To: "Sam"}, "coach", "terminal", false)
	link, _ := parseInviteLink(res.Link)
	claimWaited(t, d, samDev, link.Key, 9*24*3600)
	res2, _ := d.createInvite(guestRef{To: "Kim"}, "coach", "terminal", false)
	link2, _ := parseInviteLink(res2.Link)
	claimWaited(t, d, kimDev, link2.Key, 30)
	tablet := newDevice(t, "b2")
	register(n, samDev, `{"token": "`+tablet.token+`", "key": "`+tablet.key+`", "enabled": true, "misses": {"none": 3}}`)

	v := d.pilotView()
	if len(v.Apps) != 1 {
		t.Fatalf("apps: %+v", v.Apps)
	}
	a := v.Apps[0]
	if a.Slug != "coach" || a.Missing != maxMisses-1 || a.Old != 1 || a.CopiesOff != 3 || len(a.Waits) != 1 ||
		a.Waits[0].Name != "Sam" || a.Waits[0].Seconds != int64(maxWait/time.Second) {
		t.Fatalf("counts: %+v", a)
	}
	lines := countLines(&v, []appStatus{{NodeStatus: NodeStatus{appInfo: d.cfg.Apps[0].view()}}})
	if len(lines) != 1 || !strings.Contains(lines[0], "1 person waited for this computer to accept an invite, the longest 8 days") ||
		!strings.Contains(lines[0], "--keep-warm everyone") {
		t.Errorf("status: %q", lines)
	}

	// The next day it counts again.
	clock.add(24 * time.Hour)
	register(n, ownerID, `{"token": "`+phone.token+`", "key": "`+phone.key+`", "enabled": true, "misses": {"none": 1}}`)
	if a = d.pilotView().Apps[0]; a.Missing != maxMisses {
		t.Fatalf("the next day: %+v", a)
	}

	// Saved, they come back, and a week on they're no longer shown.
	d.pilot.counts.flush()
	again := openCounts(d.stateDir, clock.now)
	if got := again.view([]string{"coach"}); got[0].Missing != a.Missing {
		t.Errorf("read back: %+v", got)
	}
	clock.add(countsShown * 24 * time.Hour)
	if got := again.view([]string{"coach"}); got[0].Missing != 0 || len(got[0].Waits) != 0 {
		t.Errorf("a week on: %+v", got)
	}
}

func claimWaited(t *testing.T, d *daemon, who Identity, key string, waited int64) {
	t.Helper()
	body, _ := json.Marshal(map[string]any{"key": key, "waited": waited})
	rec := httptest.NewRecorder()
	d.handleClaim(rec, httptest.NewRequest(http.MethodPost, claimPath, strings.NewReader(string(body))), who, d.cfg.Apps[0])
	if rec.Code != 200 {
		t.Fatalf("claim: %d %s", rec.Code, rec.Body)
	}
}
