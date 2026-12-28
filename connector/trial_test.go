package main

import (
	"context"
	"errors"
	"fmt"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/snowy-ghost/ovenlight/connector/internal/jsonfile"
	"github.com/snowy-ghost/ovenlight/connector/internal/push"
)

func TestServiceStart(t *testing.T) {
	for _, c := range []struct {
		args []string
		want bool
	}{
		{[]string{"run", "--service", "--log", "x"}, true},
		{[]string{"run", "--log", "x", "--service"}, true},
		{[]string{"run"}, false}, // a foreground run
		{[]string{"mcp"}, false},
		{[]string{"status", "--service"}, false},
		{[]string{env0Command}, false},
		{[]string{"version"}, false},
		{nil, false},
	} {
		if got := serviceStart(c.args); got != c.want {
			t.Errorf("%q: %v", c.args, got)
		}
	}
}

// trialTo is a trial from 1.1.5 to 1.2.0, brought by an index naming latest, signed in
// namespace.
func trialTo(t *testing.T, latest, namespace string) updateTrial {
	index := testIndex(latest, "1.1.0", "1.1.0", 100, "")
	return updateTrial{From: "1.1.5", To: "1.2.0", At: at(0, 2, 30), Index: index, Sig: signIndex(t, index, namespace), Namespace: namespace}
}

// trialRig is a state folder just after the swap rec records: bin/ovenlight is the
// release, "new", .prev the binary before it, "old", and update.json holds the index
// that brought it.
func trialRig(t *testing.T, rec updateTrial) (dir, installed string) {
	useTestKey(t)
	dir, err := os.MkdirTemp("", "ol") // short enough for a control socket
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { os.RemoveAll(dir) })
	installed = installedBinary(dir)
	if err := os.MkdirAll(filepath.Dir(installed), 0o700); err != nil {
		t.Fatal(err)
	}
	writeFile(t, installed, "new")
	writeFile(t, prevBinary(installed), "old")
	if err := jsonfile.Save(filepath.Join(dir, updateTrialFile), &rec); err != nil {
		t.Fatal(err)
	}
	if err := jsonfile.Save(filepath.Join(dir, updateStateFile), &updateState{Index: rec.Index}); err != nil {
		t.Fatal(err)
	}
	return dir, installed
}

// rolledBack checks that .prev is back and the trial gone, and returns the failure
// recorded.
func rolledBack(t *testing.T, dir, installed string) *updateFailure {
	t.Helper()
	if readFile(t, installed) != "old" || exists(prevBinary(installed)) || exists(filepath.Join(dir, updateTrialFile)) {
		t.Error("not rolled back")
	}
	st, err := loadUpdateState(dir)
	if err != nil || st.Failed == nil {
		t.Fatalf("no failure recorded: %v", err)
	}
	return st.Failed
}

// watchedRelay saves a Pilot Light state in dir that names a watch for the sleep alert,
// as a release on trial leaves it, and returns the relay it was taken from.
func watchedRelay(t *testing.T, dir string) *fakeRelay {
	relay := newFakeRelay(t)
	t.Setenv("OVENLIGHT_DEV", "1")
	t.Setenv("OVENLIGHT_RELAY_URL", relay.URL)
	if err := os.WriteFile(pilotPath(dir), []byte(`{"watched": "proof1", "connector": "c1"}`), 0o600); err != nil {
		t.Fatal(err)
	}
	return relay
}

// stoppedOnce checks that the relay was asked once to stop the watch watchedRelay saved:
// the release put back may have no Pilot Light to check in again.
func stoppedOnce(t *testing.T, relay *fakeRelay) {
	t.Helper()
	stops := relay.calls("/v1/heartbeat/stop")
	if len(stops) != 1 || stops[0].Body["proof"] != "proof1" || stops[0].Body["connector"] != "c1" {
		t.Errorf("the rollback's stops: %+v", stops)
	}
}

// The uninstall's stop for a connector that isn't running, and a rollback's, go under each
// purchase the state may have the relay watching under: the one it took a watch under,
// and another's check-in with no answer. The stored purchase's carries its pass.
func TestStopsHereGoUnderEachPurchaseThatMayWatch(t *testing.T) {
	dir := t.TempDir()
	relay := watchedRelay(t, dir)
	if err := os.WriteFile(pilotPath(dir), []byte(`{"watched": "proof1", "proof": "proof1", "pass": "pass1", "unanswered": {"proof": "proof2", "at": "2026-11-02T10:00:00Z"}, "connector": "c1"}`), 0o600); err != nil {
		t.Fatal(err)
	}
	if err := stopWatchHere(dir); err != nil {
		t.Fatal(err)
	}
	stops := relay.calls("/v1/heartbeat/stop")
	if len(stops) != 2 || stops[0].Body["proof"] != "proof1" || stops[1].Body["proof"] != "proof2" {
		t.Errorf("the stops: %+v", stops)
	} else if stops[0].Body["pass"] != "pass1" || stops[1].Body["pass"] != nil {
		t.Errorf("the stops' passes, want the stored purchase's alone: %v, %v", stops[0].Body["pass"], stops[1].Body["pass"])
	}
}

// The release's first start counts itself, and a second start within the trial rolls
// back: the failure recorded, .prev in place, the relay's watch stopped and the trial
// gone.
func TestTrialSecondStart(t *testing.T) {
	dir, installed := trialRig(t, trialTo(t, "1.2.0", nsLatest))
	relay := watchedRelay(t, dir)
	clock := &fakeClock{at(0, 2, 31)}
	if tr, exit := beginTrial(dir, "1.2.0", clock.now); tr == nil || exit {
		t.Fatal("no trial")
	}
	if rec := readTrial(t, dir); rec.Starts != 1 || readFile(t, installed) != "new" {
		t.Fatalf("the start isn't counted: %+v", rec)
	}
	clock.t = at(0, 2, 32)
	if tr, exit := beginTrial(dir, "1.2.0", clock.now); tr != nil || !exit {
		t.Fatal("a second start went on")
	}
	f := rolledBack(t, dir, installed)
	if f.Version != "1.2.0" || !f.At.Equal(clock.t) || f.Count != 1 || !strings.Contains(f.Error, "started again within its trial") {
		t.Errorf("%+v", f)
	}
	if u := readUpdateView(dir, "1.1.5", true, time.Now()); u.Failure == nil {
		t.Error("status doesn't show the rollback")
	}
	stoppedOnce(t, relay)
}

// A rollback at a start before the network is up stops the relay's watch once a route
// comes, though that takes more than stopRetries.
func TestTrialRollbackStopWaitsForTheNetwork(t *testing.T) {
	dir, installed := trialRig(t, trialTo(t, "1.2.0", nsLatest))
	relay := watchedRelay(t, dir)
	cuts := stopRetries + 3
	relay.refuseFor = func(path string) *push.Error {
		if path != "/v1/heartbeat/stop" || cuts == 0 {
			return nil
		}
		cuts--
		return errCut
	}
	defer func(after time.Duration) { stopRetryAfter = after }(stopRetryAfter)
	stopRetryAfter = time.Millisecond
	clock := &fakeClock{at(0, 2, 31)}
	beginTrial(dir, "1.2.0", clock.now)
	clock.t = at(0, 2, 32)
	if tr, exit := beginTrial(dir, "1.2.0", clock.now); tr != nil || !exit {
		t.Fatal("a second start went on")
	}
	rolledBack(t, dir, installed)
	if stops := relay.calls("/v1/heartbeat/stop"); len(stops) != stopRetries+4 {
		t.Errorf("the rollback's stops: %d, not %d", len(stops), stopRetries+4)
	}
}

// A rollback's stop that the relay answers with a failure once the network comes still
// gets stopRetries more, however long the network took.
func TestTrialRollbackStopRetriesAFailedAnswerAfterTheNetwork(t *testing.T) {
	dir, installed := trialRig(t, trialTo(t, "1.2.0", nsLatest))
	relay := watchedRelay(t, dir)
	answers := []*push.Error{errCut, errCut, errCut, errCut, {Status: 503, Code: "unavailable"}}
	relay.refuseFor = func(path string) *push.Error {
		if path != "/v1/heartbeat/stop" || len(answers) == 0 {
			return nil
		}
		e := answers[0]
		answers = answers[1:]
		return e
	}
	defer func(after time.Duration) { stopRetryAfter = after }(stopRetryAfter)
	stopRetryAfter = time.Millisecond
	clock := &fakeClock{at(0, 2, 31)}
	beginTrial(dir, "1.2.0", clock.now)
	clock.t = at(0, 2, 32)
	if tr, exit := beginTrial(dir, "1.2.0", clock.now); tr != nil || !exit {
		t.Fatal("a second start went on")
	}
	rolledBack(t, dir, installed)
	if stops := relay.calls("/v1/heartbeat/stop"); len(stops) != 6 {
		t.Errorf("the rollback's stops: %d, not 6", len(stops))
	}
}

// A clean stop during the trial, such as the computer restarting, marks it, and the next
// start begins it afresh. A start after that with no clean stop rolls back.
func TestTrialCleanStop(t *testing.T) {
	dir, installed := trialRig(t, trialTo(t, "1.2.0", nsLatest))
	tr, _ := beginTrial(dir, "1.2.0", time.Now)
	tr.stopped()
	if rec := readTrial(t, dir); rec.Starts != 0 {
		t.Fatalf("not marked: %+v", rec)
	}
	if tr, exit := beginTrial(dir, "1.2.0", time.Now); tr == nil || exit {
		t.Fatal("a start after a clean stop rolled back")
	}
	if rec := readTrial(t, dir); rec.Starts != 1 || readFile(t, installed) != "new" {
		t.Fatalf("not afresh: %+v", rec)
	}
	if _, exit := beginTrial(dir, "1.2.0", time.Now); !exit {
		t.Fatal("a crash after it went on")
	}
	rolledBack(t, dir, installed)

	// Once the trial is over, a stop leaves nothing behind.
	dir, _ = trialRig(t, trialTo(t, "1.2.0", nsLatest))
	tr, _ = beginTrial(dir, "1.2.0", time.Now)
	tr.end()
	tr.stopped()
	if exists(filepath.Join(dir, updateTrialFile)) {
		t.Error("a stop after the trial wrote it again")
	}
}

// A rollback that a crash cut short after recording its failure doesn't count it again,
// and a failure from an earlier night is counted with it.
func TestTrialRollbackCountsOnce(t *testing.T) {
	for _, c := range []struct {
		failedAt time.Time
		want     int
	}{{at(0, 2, 33), 1}, {at(-1, 2, 30), 2}} {
		rec := trialTo(t, "1.2.0", nsLatest)
		rec.Starts, rec.Started = 1, at(0, 2, 31)
		dir, installed := trialRig(t, rec)
		st := &updateState{Failed: &updateFailure{Version: "1.2.0", At: c.failedAt, Error: "earlier", Count: 1}}
		if err := jsonfile.Save(filepath.Join(dir, updateStateFile), st); err != nil {
			t.Fatal(err)
		}
		clock := &fakeClock{at(0, 2, 34)}
		beginTrial(dir, "1.2.0", clock.now)
		if f := rolledBack(t, dir, installed); f.Count != c.want {
			t.Errorf("failed at %v: %+v", c.failedAt, f)
		}
	}
}

// A trial to another version ends: the swap didn't finish, a rollback did, or an install
// script put another release in place. So does one update.json records as passed, which
// a removal that failed after the pass leaves, one with nothing to roll back to, and one
// that can't be read. Nothing moves.
func TestTrialEnds(t *testing.T) {
	for name, setup := range map[string]func(dir, installed string){
		"another version":      func(string, string) {},
		"nothing to roll back": func(_, installed string) { os.Remove(prevBinary(installed)) },
		"unreadable":           func(dir, _ string) { writeFile(t, filepath.Join(dir, updateTrialFile), "{") },
		"passed": func(dir, _ string) {
			rec := readTrial(t, dir)
			rec.Starts, rec.Started = 1, at(0, 2, 31)
			if err := jsonfile.Save(filepath.Join(dir, updateTrialFile), &rec); err != nil {
				t.Fatal(err)
			}
			if err := recordFile(dir, func(st *updateState) { st.Updated = &updateEvent{From: rec.From, To: rec.To, At: rec.At} }); err != nil {
				t.Fatal(err)
			}
		},
	} {
		dir, installed := trialRig(t, trialTo(t, "1.2.0", nsLatest))
		setup(dir, installed)
		v := "1.2.0"
		if name == "another version" {
			v = "1.1.5"
		}
		if tr, exit := beginTrial(dir, v, time.Now); tr != nil || exit {
			t.Errorf("%s: still on trial", name)
		}
		if exists(filepath.Join(dir, updateTrialFile)) || readFile(t, installed) != "new" {
			t.Errorf("%s: the trial stays, or the binary moved", name)
		}
		if st, _ := loadUpdateState(dir); st.Failed != nil {
			t.Errorf("%s: a failure: %+v", name, st.Failed)
		}
	}

	// One that can't be read now, rather than one that isn't a trial, stays for the next
	// start.
	dir, _ := trialRig(t, trialTo(t, "1.2.0", nsLatest))
	path := filepath.Join(dir, updateTrialFile)
	os.Remove(path)
	if err := os.Mkdir(path, 0o700); err != nil {
		t.Fatal(err)
	}
	if tr, exit := beginTrial(dir, "1.2.0", time.Now); tr != nil || exit || !exists(path) {
		t.Error("a trial that can't be read now went")
	}
}

// While another connector listens on the state folder's socket, answering or not, a start
// changes nothing: it's run --service by hand, which then fails on the lock. With none
// listening, even beside the socket file a crash leaves, a start whose lock fails is
// counted, so a release that breaks the lock still rolls back.
func TestTrialLocked(t *testing.T) {
	for _, starts := range []int{0, 1} {
		rec := trialTo(t, "1.2.0", nsLatest)
		rec.Starts, rec.Started = starts, at(0, 2, 31)
		dir, installed := trialRig(t, rec)
		ln, err := listenControl(socketPath(dir))
		if err != nil {
			t.Fatal(err)
		}
		go func() {
			for conn, err := ln.Accept(); err == nil; conn, err = ln.Accept() {
				conn.Close() // unanswered, as an elevated connector leaves one run by hand
			}
		}()
		if tr, exit := beginTrial(dir, "1.2.0", time.Now); tr != nil || exit {
			t.Errorf("%d starts: went on", starts)
		}
		ln.Close()
		if got := readTrial(t, dir); got.Starts != starts || readFile(t, installed) != "new" {
			t.Errorf("%d starts: changed %+v", starts, got)
		}
		if st, _ := loadUpdateState(dir); st.Failed != nil {
			t.Errorf("%d starts: %+v", starts, st.Failed)
		}
	}
	rec := trialTo(t, "1.2.0", nsLatest)
	rec.Starts, rec.Started = 1, at(0, 2, 31)
	dir, installed := trialRig(t, rec)
	lock, err := lockStateDir(dir)
	if err != nil {
		t.Fatal(err)
	}
	defer lock.Close()
	ln, err := listenControl(socketPath(dir))
	if err != nil {
		t.Fatal(err)
	}
	ln.(*net.UnixListener).SetUnlinkOnClose(false)
	ln.Close()
	if _, exit := beginTrial(dir, "1.2.0", time.Now); !exit {
		t.Error("a second start with the lock held and no connector listening went on")
	}
	rolledBack(t, dir, installed)
}

// The release must verify, with its own keys, the index that brought it: a canary index
// for a canary, the published one otherwise. One it can't, or that names another
// release, rolls back at its first start, which is counted first, so a verifier that
// crashes rolls back at the next start without running again.
func TestTrialIndex(t *testing.T) {
	canary := trialTo(t, "1.2.0", nsCanary)
	dir, _ := trialRig(t, canary)
	if tr, _ := beginTrial(dir, "1.2.0", time.Now); tr == nil || tr.verifyIndex() {
		t.Error("a canary index was refused")
	}
	wrongNS := trialTo(t, "1.2.0", nsLatest)
	wrongNS.Namespace = nsCanary
	file := trialTo(t, "1.2.0", "file")
	other := trialTo(t, "1.2.1", nsLatest)
	unsigned := trialTo(t, "1.2.0", nsLatest)
	unsigned.Sig = nil
	for name, rec := range map[string]updateTrial{"signed for another namespace": wrongNS, "in namespace file": file, "naming 1.2.1": other, "unsigned": unsigned} {
		dir, installed := trialRig(t, rec)
		tr, _ := beginTrial(dir, "1.2.0", time.Now)
		if tr == nil || readTrial(t, dir).Starts != 1 || !tr.verifyIndex() {
			t.Errorf("%s: no rollback", name)
			continue
		}
		if f := rolledBack(t, dir, installed); !strings.Contains(f.Error, "doesn't verify the index that brought it") {
			t.Errorf("%s: %+v", name, f)
		}
	}
	rec := trialTo(t, "1.2.1", nsLatest)
	rec.Starts, rec.Started = 1, time.Now()
	dir, installed := trialRig(t, rec)
	if tr, exit := beginTrial(dir, "1.2.0", time.Now); tr != nil || !exit {
		t.Fatal("the start after a verifier that crashed went on")
	}
	if f := rolledBack(t, dir, installed); !strings.Contains(f.Error, "started again") {
		t.Errorf("%+v", f)
	}
}

// trialing is a release on trial, with apps recorded, whose exits are noted. Its
// updater's loop polls at each tick, unless noPoll.
type trialing struct {
	*trial
	clock  *fakeClock
	exits  []string
	noPoll bool
}

func startTrialing(t *testing.T, apps ...string) (*trialing, string, string) {
	rec := trialTo(t, "1.2.0", nsLatest)
	rec.Apps = apps
	dir, installed := trialRig(t, rec)
	tr := &trialing{clock: &fakeClock{at(0, 2, 31)}}
	tr.trial, _ = beginTrial(dir, "1.2.0", tr.clock.now)
	if tr.trial == nil {
		t.Fatal("no trial")
	}
	tr.exit = func(why string) { tr.exits = append(tr.exits, why) }
	return tr, dir, installed
}

// pass ticks for d of time awake, and reports whether the trial ended.
func (tr *trialing) pass(d time.Duration) bool {
	for end := tr.clock.t.Add(d); tr.clock.t.Before(end); {
		tr.clock.t = tr.clock.t.Add(awakeTick)
		if dm := tr.daemon(); dm != nil && dm.upd != nil && !tr.noPoll {
			dm.upd.polls.Add(1)
		}
		if tr.tick() {
			return true
		}
	}
	return false
}

// The trial runs 10 minutes of time awake, a sleep not counted. Once every app recorded
// has served again, logged in, at any point in it, it passes: the release stays and the
// update is recorded, and the release's uninstall script gets its own tries.
func TestTrialPasses(t *testing.T) {
	if updateHour != time.Hour {
		t.Skip("a compressed schedule")
	}
	tr, dir, installed := startTrialing(t, "coach")
	d, _ := testDaemon(t)
	d.upd = &updater{d: d, now: tr.clock.now}
	d.upd.st.Unpacked, d.upd.st.UnpackTries, d.upd.st.NextCheck = "1.1.5", unpackTries-1, at(1, 2, 30)
	tr.attach(d)
	if tr.pass(3 * time.Minute) {
		t.Fatal("over in 3 minutes")
	}
	d.nodes["coach"].serving = true
	tr.pass(time.Minute)
	d.nodes["coach"].serving = false
	tr.clock.t = tr.clock.t.Add(time.Hour) // asleep, and the first tick after it counts nothing
	if tr.pass(6*time.Minute) || !tr.running() {
		t.Fatal("over within 10 minutes awake")
	}
	if !tr.pass(10 * time.Second) {
		t.Fatal("not over after 10 minutes awake")
	}
	if len(tr.exits) != 0 || exists(filepath.Join(dir, updateTrialFile)) || readFile(t, installed) != "new" || tr.running() {
		t.Error("didn't pass")
	}
	// Compared field by field: a time read back from JSON has another location.
	st, _ := loadUpdateState(d.stateDir) // the updater's, which holds the record
	for _, u := range []*updateEvent{d.upd.st.Updated, st.Updated} {
		if u == nil || u.From != "1.1.5" || u.To != "1.2.0" || !u.At.Equal(at(0, 2, 30)) {
			t.Errorf("%+v", u)
		}
	}
	if d.upd.st.UnpackTries != 0 || st.UnpackTries != 0 {
		t.Fatalf("tries: %d, saved %d", d.upd.st.UnpackTries, st.UnpackTries)
	}
	if st.NextCheck.After(tr.clock.now()) {
		t.Errorf("the next check, which refreshes the uninstall script, is at %v", st.NextCheck)
	}
	srv := newReleaseServer(t)
	idx, _ := parseIndex(srv.publish("1.2.0", "1.1.0", "1.1.0", 1))
	d.upd.base, d.upd.v, d.upd.unpacked = srv.URL, "1.2.0", t.TempDir()
	script := filepath.Join(d.upd.unpacked, uninstallScript())
	os.WriteFile(script, []byte("uninstall 1.1.5"), 0o755)
	os.MkdirAll(filepath.Join(script+".next", "held"), 0o700)
	os.MkdirAll(filepath.Dir(installedBinary(d.stateDir)), 0o700)
	for range unpackTries + 1 {
		d.upd.refreshUninstall(context.Background(), idx)
	}
	if n := srv.count("/1.2.0/" + archiveName()); n != unpackTries || d.upd.st.Unpacked != "1.2.0" {
		t.Errorf("a script that can't be written: %d downloads, record %q", n, d.upd.st.Unpacked)
	}
}

// A node Tailnet Lock keeps locked out serves with its node logged in, as the connector
// that recorded it at the swap judged it, so the trial passes.
func TestTrialPassesWithALockedOutNode(t *testing.T) {
	if updateHour != time.Hour {
		t.Skip("a compressed schedule")
	}
	tr, dir, installed := startTrialing(t, "coach")
	d, _ := testDaemon(t)
	d.upd = &updater{d: d, now: tr.clock.now}
	tr.attach(d)
	n := d.nodes["coach"]
	n.serving, n.lockSign, n.lockOn = true, "tailscale lock sign nodekey:x tlpub:y", true
	if s := n.status(); s.State != "locked-out" || s.Backend != "Running" {
		t.Fatalf("state %q, backend %q", s.State, s.Backend)
	}
	tr.pass(11 * time.Minute)
	if len(tr.exits) != 0 || tr.running() || readFile(t, installed) != "new" || exists(filepath.Join(dir, updateTrialFile)) {
		t.Errorf("didn't pass (exits %q)", tr.exits)
	}
}

// At the deadline, an app recorded that hasn't served again, logged in, a daemon that
// never came up, or an updater that never started, rolls back and exits.
func TestTrialDeadline(t *testing.T) {
	if updateHour != time.Hour {
		t.Skip("a compressed schedule")
	}
	tr, dir, installed := startTrialing(t, "coach", "gone")
	d, _ := testDaemon(t) // coach logged in, not serving, and gone unpublished since
	d.stateDir = dir
	d.upd = &updater{d: d, now: tr.clock.now}
	if err := jsonfile.Save(d.configPath, &Config{Apps: []App{{Name: "Interview Coach", Slug: "coach", Port: 4317}}}); err != nil {
		t.Fatal(err)
	}
	tr.attach(d)
	if !tr.pass(10 * time.Minute) {
		t.Fatal("not over")
	}
	if f := rolledBack(t, dir, installed); f.Version != "1.2.0" || !strings.Contains(f.Error, "coach, gone didn't serve again") {
		t.Errorf("%+v", f)
	}
	if len(tr.exits) != 1 || !strings.Contains(tr.exits[0], "1.1.5") {
		t.Errorf("exits: %q", tr.exits)
	}
	select {
	case <-d.pilot.ending: // the shutdown stops the relay's watch: the release put back may not check in
	default:
		t.Error("the relay's watch stays held after a rollback")
	}

	tr, dir, installed = startTrialing(t)
	tr.pass(10 * time.Minute)
	if f := rolledBack(t, dir, installed); !strings.Contains(f.Error, "didn't finish starting") || len(tr.exits) != 1 {
		t.Errorf("never up: %+v", f)
	}

	tr, dir, installed = startTrialing(t, "coach")
	d, _ = testDaemon(t)
	d.nodes["coach"].serving = true
	tr.attach(d)
	tr.pass(10 * time.Minute)
	if f := rolledBack(t, dir, installed); !strings.Contains(f.Error, "1.2.0's updater didn't start") || len(tr.exits) != 1 {
		t.Errorf("no updater: %+v", f)
	}
}

// A release on trial that is refused its config folder rolls back at once, with the
// folder's sentence as the reason, rather than serving nothing for the whole trial and
// then blaming the apps.
func TestTrialEndsWhenItsConfigFolderIsRefused(t *testing.T) {
	if os.Geteuid() == 0 {
		t.Skip("root owns every folder it makes")
	}
	tr, dir, installed := startTrialing(t, "coach")
	d, _ := testDaemon(t)
	d.trial = tr.trial
	tr.attach(d)
	want := errorText(errors.New(openToOthers(t, filepath.Dir(d.configPath)) + configFolderAdvice(d.configPath)))
	d.reloadLogged("config")
	if f := rolledBack(t, dir, installed); f.Version != "1.2.0" || f.Error != want {
		t.Errorf("the failure: %+v, want %s", f, want)
	}
	if len(tr.exits) != 1 || tr.exits[0] != "rolled back to 1.1.5" || tr.running() {
		t.Errorf("exits %q, running %v", tr.exits, tr.running())
	}
}

// A release that deadlocks its daemon blocks tick, and the backstop still rolls it back
// and stops the relay's watch: it takes neither the daemon's locks nor the updater's, nor
// the state's.
func TestTrialBackstop(t *testing.T) {
	tr, dir, installed := startTrialing(t, "coach")
	relay := watchedRelay(t, dir)
	lock, err := lockStateDir(dir) // held by the daemon that hung
	if err != nil {
		t.Fatal(err)
	}
	defer lock.Close()
	d, _ := testDaemon(t)
	d.upd = &updater{d: d, now: time.Now}
	tr.attach(d)
	d.mu.Lock()
	d.upd.mu.Lock()
	defer d.upd.mu.Unlock()
	defer d.mu.Unlock()
	defer func(tick, quiet, after time.Duration) { awakeTick, quietFor, backstopAfter = tick, quiet, after }(awakeTick, quietFor, backstopAfter)
	awakeTick, quietFor, backstopAfter = time.Millisecond, 20*time.Millisecond, 10*time.Millisecond
	// Each reading is a tick on from the last, however late the scheduler delivers it, so
	// every tick the backstop takes counts. Behind a lock, since the stuck tick reads it too.
	var clockMu sync.Mutex
	clock, step := tr.clock.t, awakeTick
	tr.now = func() time.Time {
		clockMu.Lock()
		defer clockMu.Unlock()
		clock = clock.Add(step)
		return clock
	}
	ticked := make(chan bool, 1)
	go func() { ticked <- tr.pass(time.Minute) }() // stuck on d.mu, as the release's own trial is
	done, stopped := make(chan struct{}), make(chan struct{})
	go func() {
		defer close(stopped)
		tr.backstop(func() { close(done) })
	}()
	// Before the clock hooks go back: a backstop still ticking returns once the trial ends.
	defer func() {
		tr.mu.Lock()
		tr.ended = true
		tr.mu.Unlock()
		<-stopped
	}()
	select {
	case <-done:
	case <-time.After(10 * time.Second):
		t.Fatal("the backstop didn't end the trial")
	}
	if f := rolledBack(t, dir, installed); f.Version != "1.2.0" || !strings.Contains(f.Error, "didn't end its trial") {
		t.Errorf("%+v", f)
	}
	stoppedOnce(t, relay)
	select {
	case <-ticked:
		t.Error("tick wasn't stuck")
	default:
	}
}

// Only one of the backstop and a late tick ends the trial: a tick once the backstop has
// begun leaves the trial to it, and the backstop rolls nothing back once a tick passed.
func TestTrialBackstopOrTick(t *testing.T) {
	if updateHour != time.Hour {
		t.Skip("a compressed schedule")
	}
	serving := func(tr *trialing) *daemon {
		d, _ := testDaemon(t)
		d.upd = &updater{d: d, now: tr.clock.now}
		d.nodes["coach"].serving = true
		tr.attach(d)
		return d
	}
	tr, dir, _ := startTrialing(t, "coach")
	d := serving(tr)
	tr.rollingBack = true
	if !tr.pass(10*time.Minute) || d.upd.st.Updated != nil || !exists(filepath.Join(dir, updateTrialFile)) {
		t.Error("a tick passed the trial the backstop is rolling back")
	}

	tr, dir, installed := startTrialing(t, "coach")
	serving(tr)
	tr.pass(10 * time.Minute)
	if tr.giveUp() || readFile(t, installed) != "new" {
		t.Error("the backstop rolled back a trial that passed")
	}
	if st, _ := loadUpdateState(dir); st.Failed != nil {
		t.Errorf("%+v", st.Failed)
	}
}

// A release whose updater hangs holding its lock, or whose loop never polls, would never
// update again: it doesn't pass, even with the clock set back during its trial, and the
// backstop rolls it back.
func TestTrialWedgedUpdater(t *testing.T) {
	if updateHour != time.Hour {
		t.Skip("a compressed schedule")
	}
	for _, c := range []struct {
		name   string
		wedged bool
		back   time.Duration // the clock set back a minute in
	}{
		{"wedged", true, 0},
		{"never polls", false, 0},
		{"never polls, the clock set back", false, 8 * time.Minute},
	} {
		tr, dir, installed := startTrialing(t, "coach")
		d, _ := testDaemon(t)
		d.stateDir = dir
		d.upd = &updater{d: d, now: tr.clock.now}
		d.upd.start()
		d.nodes["coach"].serving = true
		tr.attach(d)
		if c.wedged {
			d.upd.mu.Lock()
		} else {
			tr.noPoll = true
		}
		tr.pass(time.Minute)
		tr.clock.t = tr.clock.t.Add(-c.back)
		if tr.pass(10*time.Minute) || !tr.running() {
			t.Fatalf("%s: passed", c.name)
		}
		if !tr.giveUp() {
			t.Fatalf("%s: the backstop didn't roll back", c.name)
		}
		if f := rolledBack(t, dir, installed); !strings.Contains(f.Error, "didn't end its trial within 15 minutes") {
			t.Errorf("%s: %+v", c.name, f)
		}
	}
}

// A release whose updater polls passes through every pause in its checks: updates off, a
// check that fails, the clock set back or ahead, and a sleep at the deadline whose first
// poll after it comes late.
func TestTrialPassesWithItsUpdater(t *testing.T) {
	if updateHour != time.Hour {
		t.Skip("a compressed schedule")
	}
	// run moves the clock on by dur, awake all along, with the updater polling each minute
	// from the start of it, as its ticker does after a sleep.
	run := func(tr *trialing, d *daemon, dur time.Duration) {
		for i := 1; i <= int(dur/awakeTick); i++ {
			tr.clock.t = tr.clock.t.Add(awakeTick)
			if i%int(updateMinute/awakeTick) == 0 {
				d.upd.poll(context.Background())
			}
			if tr.tick() {
				return
			}
		}
	}
	for name, pause := range map[string]func(tr *trialing, d *daemon, srv *releaseServer){
		"updates off": func(tr *trialing, d *daemon, srv *releaseServer) {
			writeFile(t, filepath.Join(d.stateDir, updatesOffFile), "")
		},
		"checks failing": func(tr *trialing, d *daemon, srv *releaseServer) { srv.setDown(true) },
		"the clock set back": func(tr *trialing, d *daemon, srv *releaseServer) {
			run(tr, d, 5*time.Minute)
			tr.clock.t = tr.clock.t.Add(-time.Hour)
		},
		"the clock set ahead": func(tr *trialing, d *daemon, srv *releaseServer) {
			run(tr, d, 5*time.Minute)
			tr.clock.t = tr.clock.t.Add(time.Hour)
		},
		"asleep at the deadline": func(tr *trialing, d *daemon, srv *releaseServer) {
			run(tr, d, 9*time.Minute+50*time.Second)
			tr.clock.t = tr.clock.t.Add(8 * time.Hour)
		},
	} {
		tr, dir, installed := startTrialing(t, "coach")
		srv := newReleaseServer(t)
		srv.publish("1.2.0", "1.1.0", "1.1.0", 101)
		d, _ := testDaemon(t)
		d.stateDir, d.trial = dir, tr.trial
		d.nodes["coach"].serving = true
		st, _ := loadUpdateState(dir)
		d.upd = &updater{d: d, base: srv.URL, v: "1.2.0", now: tr.clock.now, st: *st, swap: func(pendingSwap) error { return nil }}
		d.upd.start()
		tr.attach(d)
		d.upd.poll(context.Background()) // the loop's first, at once
		pause(tr, d, srv)
		run(tr, d, 12*time.Minute)
		if tr.running() || len(tr.exits) != 0 || readFile(t, installed) != "new" || exists(filepath.Join(dir, updateTrialFile)) {
			t.Errorf("%s: didn't pass (exits %q)", name, tr.exits)
		}
	}
}

// The backstop records the failure through the updater when it's free, and keeps its
// lock until the exit, so no save of the updater's comes after it.
func TestTrialGiveUpThroughUpdater(t *testing.T) {
	tr, dir, installed := startTrialing(t, "coach")
	d, _ := testDaemon(t)
	d.stateDir = dir
	d.upd = &updater{d: d, now: time.Now}
	tr.attach(d)
	if !tr.giveUp() {
		t.Fatal("the backstop didn't roll back")
	}
	if d.upd.mu.TryLock() {
		t.Error("the updater's lock was let go")
	}
	if rolledBack(t, dir, installed); d.upd.st.Failed == nil {
		t.Error("not recorded through the updater")
	}
}

// During the last update's trial the updater downloads and swaps nothing, and once a swap
// has begun the exit, it does nothing more.
func TestUpdaterWaitsForTheTrial(t *testing.T) {
	srv, tu, _ := readyAt(t, false)
	tu.d.trial = &trial{}
	tu.pollAt(at(3, 2, 30))
	canary := testIndex("1.2.0", "1.1.0", "1.1.0", 1, srv.release("1.2.0"))
	if _, err := tu.updateNow(context.Background(), canary, signIndex(t, canary, nsCanary)); err == nil || !strings.Contains(err.Error(), "on its trial, which ends 10 minutes after it started") {
		t.Errorf("update now: %v", err)
	}
	if len(tu.swaps) != 0 {
		t.Fatal("swapped during the trial")
	}
	tu.d.trial.ended = true
	tu.pollAt(at(3, 2, 31))
	if len(tu.swaps) != 1 {
		t.Error("no swap after the trial")
	}
	tu.d.exitBegun.Store(true)
	n := srv.count("/1.2.0/" + archiveName())
	tu.pollAt(at(3, 2, 32))
	tu.pollAt(at(3, 2, 33))
	if len(tu.swaps) != 1 || srv.count("/1.2.0/"+archiveName()) != n {
		t.Error("the updater went on after the swap")
	}
}

// A watch for the sleep alert armed at the swap needs the release's heartbeat loop to keep
// it: a release whose loop hangs, or whose sealing fails for every phone, never checks
// in, and rolls back before the relay's alert goes. A check-in the relay can't take, as in
// an outage, counts as tried, and so does none at all while every app's node is signed
// out, which holds check-ins on purpose.
func TestTrialNeedsACheckIn(t *testing.T) {
	if updateHour != time.Hour {
		t.Skip("a compressed schedule")
	}
	down := &push.Error{Status: http.StatusServiceUnavailable, Message: "down"}
	start := func(t *testing.T, refuse *push.Error) (*trialing, *daemon, string, string) {
		rec := trialTo(t, "1.2.0", nsLatest)
		rec.Apps, rec.Watched = []string{"coach"}, true
		dir, installed := trialRig(t, rec)
		tr := &trialing{clock: &fakeClock{at(0, 2, 31)}}
		if tr.trial, _ = beginTrial(dir, "1.2.0", tr.clock.now); tr.trial == nil {
			t.Fatal("no trial")
		}
		tr.exit = func(why string) { tr.exits = append(tr.exits, why) }
		d, relay, _ := pilotDaemon(t)
		d.pilot.now = tr.clock.now
		register(d.nodes["coach"], ownerID, newDevice(t, "a1").body(true))
		d.pilot.setProof(signedTransaction(monthly, tr.clock.t.Add(30*24*time.Hour)))
		relay.setRefuse(refuse)
		d.stateDir = dir
		d.upd = &updater{d: d, now: tr.clock.now}
		d.nodes["coach"].serving = true
		tr.attach(d)
		return tr, d, dir, installed
	}

	t.Run("none tried", func(t *testing.T) {
		tr, _, dir, installed := start(t, down)
		relay := watchedRelay(t, dir)
		if !tr.pass(11 * time.Minute) {
			t.Fatal("not over")
		}
		if f := rolledBack(t, dir, installed); !strings.Contains(f.Error, "check in") {
			t.Errorf("%+v", f)
		}
		if len(tr.exits) != 1 {
			t.Errorf("exits: %q", tr.exits)
		}
		stoppedOnce(t, relay)
	})

	t.Run("an end from before the swap", func(t *testing.T) {
		// A watch ended before the swap, then armed again, still owes its check-in.
		tr, d, dir, installed := start(t, down)
		d.pilot.st.Ended = &sentCheckIn{Proof: "proof1", At: at(0, 1, 30)}
		if !tr.pass(11 * time.Minute) {
			t.Fatal("not over")
		}
		if f := rolledBack(t, dir, installed); !strings.Contains(f.Error, "check in") {
			t.Errorf("%+v", f)
		}
	})

	// The relay down, or refusing the purchase, keeps the release.
	for name, refuse := range map[string]*push.Error{
		"the relay down": down,
		"not subscribed": {Status: http.StatusPaymentRequired, Code: push.CodeNotSubscribed},
	} {
		t.Run(name, func(t *testing.T) {
			tr, d, dir, installed := start(t, refuse)
			tr.pass(2 * time.Minute)
			d.heartbeat()
			tr.pass(9 * time.Minute)
			if tr.running() || len(tr.exits) != 0 || readFile(t, installed) != "new" || exists(filepath.Join(dir, updateTrialFile)) {
				t.Errorf("didn't pass (exits %q)", tr.exits)
			}
		})
	}

	t.Run("a malformed check-in", func(t *testing.T) {
		// The relay refuses a 400 before it touches the watch, which then goes off.
		tr, d, dir, installed := start(t, &push.Error{Status: http.StatusBadRequest, Code: "bad_request"})
		tr.pass(2 * time.Minute)
		d.heartbeat()
		tr.pass(9 * time.Minute)
		if f := rolledBack(t, dir, installed); !strings.Contains(f.Error, "check in") {
			t.Errorf("%+v", f)
		}
		if len(tr.exits) != 1 {
			t.Errorf("exits: %q", tr.exits)
		}
	})

	t.Run("signed out", func(t *testing.T) {
		tr, d, _, installed := start(t, down)
		expired := tr.clock.t.Add(-time.Hour)
		d.nodes["coach"].keyExpiry = &expired
		tr.pass(11 * time.Minute)
		if tr.running() || len(tr.exits) != 0 || readFile(t, installed) != "new" {
			t.Errorf("didn't pass (exits %q)", tr.exits)
		}
	})
}

// A release that sleeps before its first check-in knows the relay's hold from the process
// before it. Woken before the relay's alert, it checks in at once and passes. Woken after
// it, it waits out wakeQuiet, as the alert has gone, and passes too.
func TestTrialSleepsBeforeItsFirstCheckIn(t *testing.T) {
	if updateHour != time.Hour {
		t.Skip("a compressed schedule")
	}
	for _, c := range []struct {
		name  string
		wake  time.Time // the relay's alert is due at 2:56:40
		beats int       // check-ins in the minute after it
	}{
		{"before the relay's alert", at(0, 2, 50), 1},
		{"after the relay's alert", at(0, 3, 0), 0},
	} {
		t.Run(c.name, func(t *testing.T) {
			rec := trialTo(t, "1.2.0", nsLatest)
			rec.Apps, rec.Watched = []string{"coach"}, true
			dir, installed := trialRig(t, rec)
			clock := &fakeClock{at(0, 2, 30).Add(40 * time.Second)}
			d, relay, _ := pilotDaemon(t)
			d.pilot.now, d.pilot.wake.boot = clock.now, nil
			register(d.nodes["coach"], ownerID, newDevice(t, "a1").body(true))
			d.pilot.setProof(signedTransaction(monthly, clock.t.Add(30*24*time.Hour)))
			// The process before stops, its last check-in holding the alert restartGrace.
			d.heartbeat()
			d.endHeartbeat()
			p, err := openPilot(d.stateDir)
			if err != nil {
				t.Fatal(err)
			}
			p.relay.Base, p.now, p.wake.boot = relay.URL, clock.now, nil
			d.pilot = p

			clock.t = at(0, 2, 31)
			tr := &trialing{clock: clock}
			if tr.trial, _ = beginTrial(dir, "1.2.0", clock.now); tr.trial == nil {
				t.Fatal("no trial")
			}
			tr.exit = func(why string) { tr.exits = append(tr.exits, why) }
			d.stateDir = dir
			d.upd = &updater{d: d, now: clock.now}
			d.nodes["coach"].serving = true
			tr.attach(d)
			run := func(awake time.Duration) bool {
				for end := clock.t.Add(awake); clock.t.Before(end); {
					clock.t = clock.t.Add(awakeTick)
					d.upd.polls.Add(1)
					d.pilot.noteAwake()
					d.heartbeat()
					if tr.tick() {
						return true
					}
				}
				return false
			}
			run(20 * time.Second) // inside the relay's minute
			n := len(relay.calls("/v1/heartbeat"))
			clock.t = c.wake // asleep
			run(time.Minute)
			if got := len(relay.calls("/v1/heartbeat")) - n; got != c.beats {
				t.Fatalf("check-ins in the minute after waking: %d, want %d", got, c.beats)
			}
			if !run(10 * time.Minute) {
				t.Fatal("not over")
			}
			if len(tr.exits) != 0 || readFile(t, installed) != "new" || exists(filepath.Join(dir, updateTrialFile)) {
				t.Errorf("didn't pass (exits %q)", tr.exits)
			}
		})
	}
}

// A watch armed at the swap and stopped by the process before as it exits, since the
// alert was turned off between the swap and the exit, owes the release no check-in: the
// release passes, though its first ask after that stop comes later than its trial ends.
func TestTrialPassesWhenWatchEndedAtSwap(t *testing.T) {
	if updateHour != time.Hour {
		t.Skip("a compressed schedule")
	}
	rec := trialTo(t, "1.2.0", nsLatest)
	rec.Apps, rec.Watched = []string{"coach"}, true
	dir, installed := trialRig(t, rec)
	clock := &fakeClock{at(0, 2, 30).Add(40 * time.Second)}
	d, relay, _ := pilotDaemon(t)
	d.pilot.now, d.pilot.wake.boot = clock.now, nil
	register(d.nodes["coach"], ownerID, newDevice(t, "a1").body(true))
	d.pilot.setProof(signedTransaction(monthly, clock.t.Add(30*24*time.Hour)))
	d.heartbeat()
	if !d.sleepWatchArmed(clock.t) {
		t.Fatal("no watch armed at the swap")
	}
	if err := setAlerts(d.pilot, false); err != nil {
		t.Fatal(err)
	}
	d.endHeartbeat()
	if len(relay.calls("/v1/heartbeat/stop")) != 1 {
		t.Fatal("the process before didn't stop the watch")
	}
	p, err := openPilot(d.stateDir)
	if err != nil {
		t.Fatal(err)
	}
	p.relay.Base, p.now, p.wake.boot = relay.URL, clock.now, nil
	d.pilot = p

	clock.t = at(0, 2, 31)
	tr := &trialing{clock: clock}
	if tr.trial, _ = beginTrial(dir, "1.2.0", clock.now); tr.trial == nil {
		t.Fatal("no trial")
	}
	tr.exit = func(why string) { tr.exits = append(tr.exits, why) }
	d.stateDir = dir
	d.upd = &updater{d: d, now: clock.now}
	d.nodes["coach"].serving = true
	tr.attach(d)
	n := len(relay.calls("/v1/heartbeat"))
	over := false
	for end := clock.t.Add(11 * time.Minute); !over && clock.t.Before(end); {
		clock.t = clock.t.Add(awakeTick)
		d.upd.polls.Add(1)
		d.pilot.noteAwake()
		d.heartbeat()
		over = tr.tick()
	}
	if !over {
		t.Fatal("not over")
	}
	if got := len(relay.calls("/v1/heartbeat")) - n; got != 0 {
		t.Errorf("check-ins during the trial: %d, want none, as the ask after the stop waits %v", got, endedWait)
	}
	if len(tr.exits) != 0 || readFile(t, installed) != "new" || exists(filepath.Join(dir, updateTrialFile)) {
		t.Errorf("didn't pass (exits %q)", tr.exits)
	}
}

// A rollback under a live daemon leaves the relay's watch to the heartbeat loop's last
// request, a stop, and sends no other: one stop in all.
func TestTrialRollbackStopsOnceThroughTheLoop(t *testing.T) {
	if updateHour != time.Hour {
		t.Skip("a compressed schedule")
	}
	tr, dir, installed := startTrialing(t, "coach")
	relay := watchedRelay(t, dir)
	// The last check-in sent just now, so the loop's first round sends none.
	os.WriteFile(pilotPath(dir), fmt.Appendf(nil, `{"watched": "proof1", "connector": "c1", "sent": %q}`, time.Now().Format(time.RFC3339Nano)), 0o600)
	d, _ := testDaemon(t) // coach not serving
	p, err := openPilot(dir)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(p.counts.close)
	d.stateDir, d.pilot = dir, p
	d.upd = &updater{d: d, now: tr.clock.now}
	d.startHeartbeat()
	tr.attach(d)
	if !tr.pass(10 * time.Minute) {
		t.Fatal("not over")
	}
	rolledBack(t, dir, installed)
	select {
	case <-p.loopDone:
	case <-time.After(10 * time.Second):
		t.Fatal("the heartbeat loop didn't end")
	}
	stoppedOnce(t, relay)
}

// A rollback under a live daemon whose heartbeat loop's stop fails retries it as a
// rollback with no loop does, since the release put back may have no Pilot Light to stop
// the watch: two 503s, then the stop that takes.
func TestRollbackWithLoopRetriesStop(t *testing.T) {
	if updateHour != time.Hour {
		t.Skip("a compressed schedule")
	}
	tr, dir, installed := startTrialing(t, "coach")
	relay := watchedRelay(t, dir)
	failures := 2
	relay.refuseFor = func(path string) *push.Error {
		if path != "/v1/heartbeat/stop" || failures == 0 {
			return nil
		}
		failures--
		return &push.Error{Status: 503, Code: "unavailable"}
	}
	defer func(after time.Duration) { stopRetryAfter = after }(stopRetryAfter)
	stopRetryAfter = time.Millisecond
	os.WriteFile(pilotPath(dir), fmt.Appendf(nil, `{"watched": "proof1", "connector": "c1", "sent": %q}`, time.Now().Format(time.RFC3339Nano)), 0o600)
	d, _ := testDaemon(t)
	p, err := openPilot(dir)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(p.counts.close)
	d.stateDir, d.pilot = dir, p
	d.upd = &updater{d: d, now: tr.clock.now}
	d.startHeartbeat()
	tr.attach(d)
	if !tr.pass(10 * time.Minute) {
		t.Fatal("not over")
	}
	rolledBack(t, dir, installed)
	if stops := relay.calls("/v1/heartbeat/stop"); len(stops) != 3 || failures != 0 {
		t.Errorf("the rollback's stops: %d, not 3", len(stops))
	}
}

// A backstop due while a rollback's stops go unanswered leaves that rollback alone: it
// doesn't call the trial hung, put .prev back again or exit.
func TestBackstopLeavesRollbackUnderWay(t *testing.T) {
	if updateHour != time.Hour {
		t.Skip("a compressed schedule")
	}
	tr, dir, installed := startTrialing(t, "coach")
	relay := watchedRelay(t, dir)
	gaveUp := make(chan bool, 1)
	var asked bool
	relay.refuseFor = func(path string) *push.Error {
		if path != "/v1/heartbeat/stop" {
			return nil
		}
		if !asked {
			asked = true
			go func() { gaveUp <- tr.giveUp() }()
		}
		if len(gaveUp) == 0 {
			return errCut // no answer until the backstop has had its turn
		}
		return nil
	}
	defer func(after time.Duration) { stopRetryAfter = after }(stopRetryAfter)
	stopRetryAfter = time.Millisecond
	os.WriteFile(pilotPath(dir), fmt.Appendf(nil, `{"watched": "proof1", "connector": "c1", "sent": %q}`, time.Now().Format(time.RFC3339Nano)), 0o600)
	d, _ := testDaemon(t)
	p, err := openPilot(dir)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(p.counts.close)
	d.stateDir, d.pilot = dir, p
	d.upd = &updater{d: d, now: tr.clock.now}
	d.startHeartbeat()
	tr.attach(d)
	if !tr.pass(10 * time.Minute) {
		t.Fatal("not over")
	}
	rolledBack(t, dir, installed)
	if <-gaveUp {
		t.Error("the backstop rolled back a trial a rollback was ending")
	}
}

// A tick's rollback stuck recording the failure through an updater that hangs holding its
// lock has no claim on the trial yet: the backstop still rolls back.
func TestBackstopOvertakesRollbackStuckRecording(t *testing.T) {
	if updateHour != time.Hour {
		t.Skip("a compressed schedule")
	}
	tr, dir, installed := startTrialing(t, "coach")
	d, _ := testDaemon(t) // coach not serving: the tick fails the trial
	d.upd = &updater{d: d, now: tr.clock.now}
	tr.attach(d)
	d.upd.mu.Lock() // the release's updater hung holding its lock
	ticked := make(chan bool, 1)
	go func() { ticked <- tr.pass(10 * time.Minute) }()
	waitingOnLock(t, "(*trial).record")
	gave := tr.giveUp()
	d.upd.mu.Unlock()
	<-ticked
	if !gave {
		t.Fatal("the backstop left a rollback stuck recording, and nothing rolls back")
	}
	if f := rolledBack(t, dir, installed); !strings.Contains(f.Error, "didn't end its trial") {
		t.Errorf("%+v", f)
	}
}

// An index the release verifies or can't, while another rollback is putting .prev back,
// leaves that rollback to end the connector: verifyIndex doesn't return, so main neither
// exits mid-rollback nor starts the release's daemon.
func TestVerifyIndexLeavesRollbackUnderWay(t *testing.T) {
	for _, ns := range []string{"", nsLatest} { // an index it can't verify, and one it does
		t.Run("namespace "+ns, func(t *testing.T) {
			tr, dir, installed := startTrialing(t, "coach")
			tr.rec.Namespace = ns
			tr.mu.Lock()
			tr.rollingBack = true // tick's rollback is putting .prev back
			tr.mu.Unlock()
			parked := false
			defer func(f func()) { leaveToRollback = f }(leaveToRollback)
			leaveToRollback = func() { parked = true }
			if tr.verifyIndex(); !parked {
				t.Error("verifyIndex returned while another rollback was under way")
			}
			if readFile(t, installed) != "new" || !exists(filepath.Join(dir, updateTrialFile)) {
				t.Error("touched the trial")
			}
		})
	}
}
