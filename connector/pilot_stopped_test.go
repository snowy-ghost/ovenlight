package main

import (
	"bytes"
	"encoding/json"
	"log"
	"net/http"
	"net/http/httptest"
	"os"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/snowy-ghost/ovenlight/connector/internal/push"
)

// ticks runs the heartbeat loop's passes over d of time awake, a minute apart.
func ticks(d *daemon, clock *testClock, over time.Duration) {
	for ; over > 0; over -= time.Minute {
		clock.add(time.Minute)
		d.pilot.noteAwake()
		d.heartbeat()
	}
}

// cutRelay cuts every request to the relay off with no answer, or no longer.
func cutRelay(relay *fakeRelay, cut bool) {
	relay.mu.Lock()
	defer relay.mu.Unlock()
	relay.refuseFor = nil
	if cut {
		relay.refuseFor = func(string) *push.Error { return errCut }
	}
}

// watchedDaemon is a computer the relay watches for one phone's Offline Alert.
func watchedDaemon(t *testing.T) (*daemon, *fakeRelay, *testClock) {
	d, relay, clock := pilotDaemon(t)
	register(d.nodes["coach"], ownerID, newDevice(t, "a1").body(true))
	d.pilot.setProof(signedTransaction(monthly, wireT0.Add(300*24*time.Hour)))
	ticks(d, clock, 10*time.Minute)
	if v := d.pilotView(); v.CheckedIn == nil || v.UnheardSince != nil {
		t.Fatalf("not watched: %+v", v)
	}
	return d, relay, clock
}

// The view says the relay watches this computer until the last check-in's alert is due,
// and once the relay hasn't answered for half an hour, since when it hasn't heard.
func TestTheViewSaysWhenTheWatchHasStopped(t *testing.T) {
	d, relay, clock := watchedDaemon(t)
	took := *d.pilotView().CheckedIn
	cutRelay(relay, true)
	d.pilot.dirty.Store(true)
	for v := d.pilotView(); clock.now().Before(took.Add(11 * time.Minute)); v = d.pilotView() {
		if v.CheckedIn == nil {
			t.Fatalf("not watching %v after a check-in", clock.now().Sub(took))
		}
		ticks(d, clock, time.Minute)
	}
	if v := d.pilotView(); v.CheckedIn != nil || v.UnheardSince != nil {
		t.Fatalf("the alert due: checked in %v, unheard since %v", v.CheckedIn, v.UnheardSince)
	}
	ticks(d, clock, 25*time.Minute)
	v := d.pilotView()
	if v.UnheardSince == nil || !v.UnheardSince.Equal(took) {
		t.Fatalf("36 minutes unheard: since %v, want %v", v.UnheardSince, took)
	}
	want := "Pilot Light hasn't had a check-in from this computer since " + clockAt(took, clock.now()) + ", so no Offline Alert would come now. This computer keeps trying by itself."
	if got := pilotRelayLines(&v, clock.now(), t.TempDir()); !slices.Contains(got, want) {
		t.Errorf("status says %q", got)
	}
	if got := unheardChecks(&v, clock.now()); len(got) != 1 || got[0].Status != statusWarn || got[0].Message != want {
		t.Errorf("doctor says %+v", got)
	}

	// The alert off, no phone that takes it, or two owners: nothing was watched for.
	setAlerts(d.pilot, false)
	if v := d.pilotView(); v.UnheardSince != nil {
		t.Error("told with the alert off")
	}
	setAlerts(d.pilot, true)
	d.pilot.reg.Keep(func(push.Registration) bool { return false })
	if v := d.pilotView(); v.UnheardSince != nil {
		t.Error("told with no phone for the alert")
	}
	register(d.nodes["coach"], ownerID, newDevice(t, "b2").body(true))
	cutRelay(relay, false)
	ticks(d, clock, 2*time.Minute)
	if v := d.pilotView(); v.UnheardSince != nil || v.CheckedIn == nil {
		t.Errorf("answered again: checked in %v, unheard since %v", v.CheckedIn, v.UnheardSince)
	}
}

// A relay briefly down, a computer that slept and a change of its clock aren't told as a
// relay that no longer hears from it.
func TestNoFalseWordThatTheRelayStoppedHearing(t *testing.T) {
	told := func(d *daemon) bool { return d.pilotView().UnheardSince != nil }
	t.Run("a relay down for 25 minutes", func(t *testing.T) {
		d, relay, clock := watchedDaemon(t)
		cutRelay(relay, true)
		ticks(d, clock, 25*time.Minute)
		if told(d) {
			t.Error("told while it was down")
		}
		cutRelay(relay, false)
		ticks(d, clock, 5*time.Minute)
		if v := d.pilotView(); v.UnheardSince != nil || v.CheckedIn == nil {
			t.Errorf("back up: %v, checked in %v", v.UnheardSince, v.CheckedIn)
		}
	})
	t.Run("a night's sleep", func(t *testing.T) {
		d, relay, clock := watchedDaemon(t)
		cutRelay(relay, true) // the network goes as the lid closes, and is slow to come back
		ticks(d, clock, 6*time.Minute)
		clock.add(8 * time.Hour)
		if told(d) {
			t.Error("told on waking, before the heartbeat loop ran")
		}
		d.pilot.noteAwake()
		d.heartbeat()
		ticks(d, clock, 20*time.Minute)
		if told(d) {
			t.Error("told 20 minutes after waking")
		}
		ticks(d, clock, 10*time.Minute)
		if !told(d) {
			t.Error("not told 30 minutes after waking")
		}
	})
	t.Run("the clock set on and back", func(t *testing.T) {
		for _, by := range []time.Duration{5 * time.Hour, -5 * time.Hour} {
			d, relay, clock := watchedDaemon(t)
			cutRelay(relay, true)
			ticks(d, clock, 6*time.Minute)
			clock.step(by)
			ticks(d, clock, 10*time.Minute)
			if told(d) {
				t.Errorf("the clock moved %v: told after 16 minutes", by)
			}
		}
	})
	t.Run("an answer that refuses", func(t *testing.T) {
		d, relay, clock := watchedDaemon(t)
		cutRelay(relay, true)
		ticks(d, clock, 20*time.Minute)
		cutRelay(relay, false)
		relay.setRefuse(&push.Error{Status: 403, Code: "not_yours"})
		ticks(d, clock, 45*time.Minute)
		if told(d) {
			t.Error("the relay answered, with 403")
		}
	})
	t.Run("one 429", func(t *testing.T) {
		d, relay, clock := watchedDaemon(t)
		limited := 0
		relay.mu.Lock()
		relay.refuseFor = func(path string) *push.Error {
			if path != "/v1/heartbeat" || limited > 0 {
				return nil
			}
			limited++
			return &push.Error{Status: 429, Code: "rate_limited"}
		}
		relay.mu.Unlock()
		for range 45 {
			ticks(d, clock, time.Minute)
			if told(d) {
				t.Fatal("told after one 429")
			}
		}
		if limited != 1 {
			t.Errorf("%d check-ins answered 429, want 1", limited)
		}
	})
}

// A relay that answers with its own failures takes no check-in, so an hour of them is told,
// with those before them that got no answer, and one good answer ends it.
func TestARelayThatFailsIsTold(t *testing.T) {
	d, relay, clock := watchedDaemon(t)
	took := *d.pilotView().CheckedIn
	cutRelay(relay, true)
	ticks(d, clock, 20*time.Minute)
	cutRelay(relay, false)
	relay.setRefuse(&push.Error{Status: 503, Code: "busy"})
	ticks(d, clock, 20*time.Minute)
	if v := d.pilotView(); v.UnheardSince == nil || !v.UnheardSince.Equal(took) {
		t.Errorf("20 minutes cut off and 20 of 503: unheard since %v, want %v", v.UnheardSince, took)
	}
	relay.setRefuse(nil)
	ticks(d, clock, 6*time.Minute)
	if v := d.pilotView(); v.UnheardSince != nil || v.CheckedIn == nil {
		t.Errorf("answered again: checked in %v, unheard since %v", v.CheckedIn, v.UnheardSince)
	}
}

// A relay that answers every check-in with 429 takes none, so half an hour of them is told.
func TestARateLimitedRelayIsTold(t *testing.T) {
	d, relay, clock := watchedDaemon(t)
	took := *d.pilotView().CheckedIn
	relay.setRefuse(&push.Error{Status: 429, Code: "rate_limited"})
	ticks(d, clock, 25*time.Minute)
	if d.pilotView().UnheardSince != nil {
		t.Error("told after 25 minutes of 429")
	}
	ticks(d, clock, 15*time.Minute)
	if v := d.pilotView(); v.UnheardSince == nil || !v.UnheardSince.Equal(took) {
		t.Errorf("40 minutes of 429: unheard since %v, want %v", v.UnheardSince, took)
	}
}

// Only the check-ins' own answers count, whatever else the relay takes.
func TestOnlyCheckInsFailingIsTold(t *testing.T) {
	d, relay, clock := watchedDaemon(t)
	took := *d.pilotView().CheckedIn
	relay.mu.Lock()
	relay.refuseFor = func(path string) *push.Error {
		if path != "/v1/heartbeat" {
			return nil
		}
		return &push.Error{Status: 503, Code: "busy"}
	}
	relay.mu.Unlock()
	for range 4 {
		ticks(d, clock, 10*time.Minute)
		if _, err := d.notify(t.Context(), "coach", nil, true, "Hi", "", ""); err != nil {
			t.Fatal(err)
		}
	}
	if v := d.pilotView(); v.UnheardSince == nil || !v.UnheardSince.Equal(took) {
		t.Errorf("40 minutes with no check-in taken: unheard since %v, want %v", v.UnheardSince, took)
	}
}

// While the computer has no check-in to send, on purpose, none is missed, so the half hour
// starts over once it has one again.
func TestTheCountStartsOverAfterCheckInsStopOnPurpose(t *testing.T) {
	signIn := func(d *daemon, backend string) {
		n := d.nodes["coach"]
		n.mu.Lock()
		defer n.mu.Unlock()
		n.backend, n.signedIn = backend, true
	}
	var phones []push.Registration
	for _, c := range []struct {
		name        string
		stop, again func(d *daemon)
	}{
		{"the alert off", func(d *daemon) { setAlerts(d.pilot, false) }, func(d *daemon) { setAlerts(d.pilot, true) }},
		{"no phone that takes it", func(d *daemon) {
			phones = d.pilot.reg.All()
			d.pilot.reg.Keep(func(push.Registration) bool { return false })
		}, func(d *daemon) {
			for _, reg := range phones {
				if err := d.pilot.reg.Set(reg); err != nil {
					t.Fatal(err)
				}
			}
		}},
		{"every app signed out", func(d *daemon) { signIn(d, "NeedsLogin") }, func(d *daemon) { signIn(d, "Running") }},
	} {
		t.Run(c.name, func(t *testing.T) {
			d, relay, clock := watchedDaemon(t)
			cutRelay(relay, true)
			ticks(d, clock, 20*time.Minute)
			c.stop(d)
			ticks(d, clock, 40*time.Minute)
			if d.pilotView().UnheardSince != nil {
				t.Error("told while no check-in was due")
			}
			c.again(d)
			ticks(d, clock, 20*time.Minute)
			if d.pilotView().UnheardSince != nil {
				t.Error("told 20 minutes after they began again")
			}
			ticks(d, clock, 15*time.Minute)
			if d.pilotView().UnheardSince == nil {
				t.Error("not told 35 minutes after they began again")
			}
		})
	}
}

// Quiet hours put the alert off, so the relay's watch lasts to 11 minutes past them.
func TestTheWatchLastsThroughQuietHours(t *testing.T) {
	d, relay, clock := pilotDaemon(t)
	register(d.nodes["coach"], ownerID, newDevice(t, "a1").body(true))
	d.pilot.setProof(signedTransaction(monthly, wireT0.Add(300*24*time.Hour)))
	from := clock.now().Local()
	quiet := &quietHours{from.Format("15:04"), from.Add(2 * time.Hour).Format("15:04")}
	if err := d.pilot.setAlertSettings(alertSettings{setQuiet: true, quiet: quiet}); err != nil {
		t.Fatal(err)
	}
	ticks(d, clock, 10*time.Minute)
	cutRelay(relay, true)
	ticks(d, clock, 100*time.Minute)
	if v := d.pilotView(); v.CheckedIn == nil || v.UnheardSince != nil {
		t.Errorf("in quiet hours: checked in %v, unheard since %v", v.CheckedIn, v.UnheardSince)
	}
	ticks(d, clock, 25*time.Minute)
	if v := d.pilotView(); v.CheckedIn != nil || v.UnheardSince == nil {
		t.Errorf("after them: checked in %v, unheard since %v", v.CheckedIn, v.UnheardSince)
	}
}

// setComputerOwner records login as the computer's owner, as a reload of the config does.
func setComputerOwner(d *daemon, login string) {
	d.mu.Lock()
	defer d.mu.Unlock()
	d.cfg.Owner = login
	for _, n := range d.nodes {
		n.setOwner(login)
	}
}

// A computer that changes hands, with the connector running or stopped, forgets the
// earlier owner's purchase, so the new owner's phone never reads it and can hand on their
// own. The relay's newer proof for it is the same owner's.
func TestANewOwnerForgetsTheEarlierOnesPurchase(t *testing.T) {
	alexs, renewed := signedTransaction(monthly, wireT0.Add(30*24*time.Hour)), signedTransaction(monthly, wireT0.Add(60*24*time.Hour))
	sam := Identity{Login: "sam@example.com", Name: "Sam", DeviceID: "nSamsPhone"}
	for _, running := range []bool{true, false} {
		d, relay, clock := pilotDaemon(t)
		n := d.nodes["coach"]
		whoIsAs(n, ownerID)
		if rec := adminCall(n, http.MethodPut, "/v1/pilot-light", `{"proof": "`+alexs+`"}`); rec.Code != 200 || d.pilot.st.ProofOwner != ownerID.Login {
			t.Fatalf("PUT: %d, for %q", rec.Code, d.pilot.st.ProofOwner)
		}
		d.pilot.answered(alexs, renewed, wireT0.Add(60*24*time.Hour))
		if d.pilot.st.Proof != renewed || d.pilot.st.ProofOwner != ownerID.Login {
			t.Fatalf("renewed: stored %v, for %q", d.pilot.st.Proof == renewed, d.pilot.st.ProofOwner)
		}
		if !running {
			again, err := openPilot(d.stateDir)
			if err != nil {
				t.Fatal(err)
			}
			again.relay.Base, again.now, again.wake.boot = relay.URL, clock.now, clock.sinceBoot
			d.pilot, n.host.pilot = again, again
		}
		setComputerOwner(d, sam.Login)
		whoIsAs(n, sam)
		if rec := adminCall(n, http.MethodGet, "/v1/pilot-light", ""); rec.Code != 200 || strings.Contains(rec.Body.String(), "proof") || strings.Contains(rec.Body.String(), `"active":true`) {
			t.Errorf("running %v: Sam's phone reads %d %s", running, rec.Code, rec.Body)
		}
		setComputerOwner(d, ownerID.Login)
		d.pilot.setProof(alexs)
		d.keepOwnersProof()
		setComputerOwner(d, sam.Login)
		sams := signedTransaction(monthly, wireT0.Add(90*24*time.Hour))
		if rec := adminCall(n, http.MethodPut, "/v1/pilot-light", `{"proof": "`+sams+`"}`); rec.Code != 200 || d.pilot.st.Proof != sams || d.pilot.st.ProofOwner != sam.Login {
			t.Errorf("running %v: Sam's own purchase: %d, stored %v, for %q", running, rec.Code, d.pilot.st.Proof == sams, d.pilot.st.ProofOwner)
		}
	}
}

// A new owner's purchase handed on while the heartbeat loop is about to check the earlier
// one's stays, and the log names neither of them.
func TestAPurchaseHandedOnAsTheOwnerChangesStays(t *testing.T) {
	d, _, _ := pilotDaemon(t)
	d.pilot.setProof("play:alexs")
	d.keepOwnersProof()
	d.pilot.mu.Lock() // as the new owner's phone's request holds it
	done := make(chan struct{})
	go func() {
		defer close(done)
		d.keepOwnersProof()
	}()
	time.Sleep(100 * time.Millisecond) // it waits for the lock
	setComputerOwner(d, "sam@example.com")
	err := d.pilot.saveLocked(func(st *pilotState) { st.Proof, st.ProofOwner = "play:sams", "sam@example.com" })
	d.pilot.mu.Unlock()
	<-done
	if err != nil || d.pilot.st.Proof != "play:sams" {
		t.Errorf("Sam's purchase was forgotten: %v", err)
	}
	var logs bytes.Buffer
	log.SetOutput(&logs)
	t.Cleanup(func() { log.SetOutput(os.Stderr) })
	setComputerOwner(d, ownerID.Login)
	d.keepOwnersProof()
	if got := logs.String(); !strings.Contains(got, "forgot the earlier owner's purchase") || strings.Contains(got, "@") {
		t.Errorf("the log: %q", got)
	}
}

// The heartbeat loop forgets it as the connector starts, with no phone asking.
func TestTheHeartbeatLoopForgetsAnEarlierOwnersPurchase(t *testing.T) {
	d, _, _ := pilotDaemon(t)
	d.pilot.setProof("play:alexs")
	d.keepOwnersProof()
	setComputerOwner(d, "sam@example.com")
	d.pilot.end()
	d.heartbeatLoop()
	if d.pilot.st.Proof != "" {
		t.Error("the earlier owner's purchase is still stored")
	}
}

// Nothing but another person known to own the computer has it forget the purchase.
func TestAnUnknownOwnerKeepsThePurchase(t *testing.T) {
	d, _, _ := pilotDaemon(t)
	d.pilot.setProof("play:alexs") // as a connector before 1.2.1 left it, with no owner noted
	owners := func(why, noted string) {
		t.Helper()
		d.keepOwnersProof()
		if d.pilot.st.Proof != "play:alexs" || d.pilot.st.ProofOwner != noted {
			t.Errorf("%s: stored %v, for %q, want %q", why, d.pilot.st.Proof != "", d.pilot.st.ProofOwner, noted)
		}
	}
	d.loaded = false
	owners("before the config is read", "")
	d.loaded = true
	owners("an older state file", ownerID.Login)
	setComputerOwner(d, "Alex@Example.com")
	owners("the same login in capitals", ownerID.Login)
	setComputerOwner(d, "")
	owners("no owner recorded and no node signed in", ownerID.Login)
	addApp(d, App{Name: "Notes", Slug: "notes", Port: 4400})
	d.nodes["coach"].applyStatus(signedInAs(d.nodes["coach"], ownerID.Login))
	d.nodes["notes"].applyStatus(signedInAs(d.nodes["notes"], "alex@work.example"))
	if d.oneOwner().two == nil {
		t.Fatal("one owner, with two people's nodes")
	}
	owners("two people's nodes", ownerID.Login)
	d.loaded = false
	setComputerOwner(d, "sam@example.com")
	owners("another owner, not known yet", ownerID.Login)
}

// A long body is cut as the contract says, a line break in a title parts its words, and
// what can't be sent is refused with the reason.
func TestNotifyTakesALongBodyAndATitleOnTwoLines(t *testing.T) {
	d, relay, _ := pilotDaemon(t)
	phone := newDevice(t, "a1")
	register(d.nodes["coach"], ownerID, phone.body(true))
	d.pilot.setProof(signedTransaction(monthly, wireT0.Add(30*24*time.Hour)))
	d.pilot.tokens["t0k"] = "coach"
	notify := func(title, body, path string) *httptest.ResponseRecorder {
		msg, _ := json.Marshal(map[string]string{"to": "everyone", "title": title, "body": body, "path": path})
		req := httptest.NewRequest(http.MethodPost, "http://127.0.0.1:1/v1/notify", bytes.NewReader(msg))
		req.Header.Set("Authorization", "Bearer t0k")
		rec := httptest.NewRecorder()
		d.notifyHandler("127.0.0.1:1").ServeHTTP(rec, req)
		return rec
	}
	if rec := notify("Buy milk\r\n\tCall the vet\n", strings.Repeat("a", 900<<10), "/"); rec.Code != 200 {
		t.Fatalf("a long body: %d %s", rec.Code, rec.Body)
	}
	var got push.AppMessage
	openMessage(t, phone, relay.calls("/v1/send")[0].Body["messages"].([]any)[0].(map[string]any)["sealed"].(string), &got)
	if got.Title != "Buy milk Call the vet" || got.Body != strings.Repeat("a", push.MaxBody-1)+"…" {
		t.Errorf("the phone shows %q and %d bytes of body", got.Title, len(got.Body))
	}
	if rec := notify("Hi", strings.Repeat("a", 1<<20), "/"); rec.Code != http.StatusRequestEntityTooLarge ||
		strings.TrimSpace(rec.Body.String()) != `{"error":"the notification is too large: 1 MB at most","code":"too_large"}` {
		t.Errorf("a body past 1 MB: %d %s", rec.Code, rec.Body)
	}
	if rec := notify("Hi", "", `/files\bins.txt`); rec.Code != http.StatusBadRequest || !strings.Contains(rec.Body.String(), "no backslash") {
		t.Errorf("a path the phones refuse: %d %s", rec.Code, rec.Body)
	}
}

// An alert turned off seconds after a check-in ends the relay's watch at once, so a
// computer put to sleep right after sends none. One the relay didn't take goes again a
// minute on, not at each pass, and the alert turned on again is watched within a minute.
func TestTheAlertTurnedOffEndsTheWatchAtOnce(t *testing.T) {
	for _, fails := range []bool{false, true} {
		d, relay, clock := watchedDaemon(t)
		d.pilot.dirty.Store(true)
		d.heartbeat()
		beats := len(relay.calls("/v1/heartbeat"))
		stops := func() int { return len(relay.calls("/v1/heartbeat/stop")) }
		clock.add(10 * time.Second)
		cutRelay(relay, fails)
		setAlerts(d.pilot, false)
		d.heartbeat()
		if n := len(relay.calls("/v1/heartbeat")); stops() != 1 || n != beats || (d.pilot.st.Watched == "") == fails {
			t.Fatalf("fails %v: turned off: %d stops, %d check-ins more, watched %q", fails, stops(), n-beats, d.pilot.st.Watched)
		}
		cutRelay(relay, false)
		clock.add(30 * time.Second)
		d.heartbeat()
		if n := len(relay.calls("/v1/heartbeat")); stops() != 1 || n != beats {
			t.Fatalf("fails %v: 30 seconds on: %d stops, %d check-ins more", fails, stops(), n-beats)
		}
		if fails {
			clock.add(30 * time.Second)
			d.heartbeat()
			if d.pilot.st.Watched != "" {
				t.Fatal("a stop the relay didn't take wasn't tried again")
			}
		}
		setAlerts(d.pilot, true)
		clock.add(time.Minute)
		d.heartbeat()
		if v := d.pilot.view(); d.pilot.st.Watched == "" || !v.Alerts {
			t.Fatalf("fails %v: turned on again: watched %q", fails, d.pilot.st.Watched)
		}
	}
}
