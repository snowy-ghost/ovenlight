package main

import (
	"context"
	"encoding/json"
	"errors"
	"net"
	"net/http"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/snowy-ghost/ovenlight/connector/internal/policy"
	"tailscale.com/client/local"
	"tailscale.com/ipn/ipnstate"
	"tailscale.com/tailcfg"
	"tailscale.com/tstest/integration/testcontrol"
	"tailscale.com/types/key"
)

// ownNode adds an app that isn't shared to d, its node signed in as who, and running.
func ownNode(d *daemon, app App, who string) *appNode {
	addApp(d, app)
	n := d.nodes[app.Slug]
	n.setOwner(d.cfg.Owner)
	n.applyStatus(online(n, who, true))
	n.setServing(true, "")
	return n
}

// online is signedInAs with whether Tailscale's servers hear from the node.
func online(n *appNode, who string, online bool) *ipnstate.Status {
	st := signedInAs(n, who)
	st.Self.Online = online
	return st
}

// tellings runs status and doctor against d as the CLI does, and gives status's text and
// doctor's checks.
func tellings(t *testing.T, d *daemon) (string, []Check) {
	t.Helper()
	cfg := d.config()
	for i := range cfg.Apps {
		cfg.Apps[i].Port = 1 + i // nothing answers there
	}
	for _, n := range d.snapshot() {
		if n.lc == nil {
			n.lc = &local.Client{Dial: func(context.Context, string, string) (net.Conn, error) { return nil, errors.New("no Tailscale here") }}
		}
	}
	if err := cfg.Save(d.configPath); err != nil {
		t.Fatal(err)
	}
	state := serveCLI(t, d)
	out, _, err := captureOutput(t, func() error { return cmdStatus([]string{"--config", d.configPath, "--state", state}) })
	if err != nil {
		t.Fatal(err)
	}
	return out, runDoctor(&cfg, state, d.configPath, newFence(othersChose))
}

// restartOf starts the fix that restarts d's connector, as tellings runs the CLI: before
// the state folder, which is its own each time.
func restartOf(d *daemon) string {
	return "The connector running for --config " + d.configPath + " and --state "
}

func checksFor(checks []Check, id string) (found []Check) {
	for _, c := range checks {
		if c.ID == id {
			found = append(found, c)
		}
	}
	return found
}

// A computer out of touch with Tailscale for over a minute awake says so once, in status
// and doctor, whatever its apps. Half a minute, a sleep and being back say nothing.
func TestAComputerOutOfTouchWithTailscaleSaysSo(t *testing.T) {
	d, _ := testDaemon(t)
	coach := d.nodes["coach"]
	coach.setServing(true, "")
	notes := ownNode(d, App{Name: "Notes", Slug: "notes", Port: 4400}, "alex@example.com")
	pass := func(up bool, gaps ...time.Duration) {
		for _, gap := range gaps {
			for _, n := range []*appNode{coach, notes} {
				n.mu.Lock()
				n.statusAt = n.statusAt.Add(-gap)
				n.mu.Unlock()
				st := online(n, "alex@example.com", up)
				n.applyStatus(st)
			}
		}
	}
	const line = "This computer has lost its connection to Tailscale, so your phone may not be able to open your apps. It reconnects by itself. If this lasts, check the network and any VPN, proxy or firewall."
	says := func(when string, want int) {
		t.Helper()
		out, checks := tellings(t, d)
		if n := strings.Count(out, line); n != want {
			t.Errorf("%s: status says it %d times, want %d:\n%s", when, n, want, out)
		}
		found := checksFor(checks, "connection")
		if len(found) != want || want == 1 && (found[0].Status != statusWarn || found[0].App != "" || found[0].Message+". "+found[0].Fix+"." != line) {
			t.Errorf("%s: doctor: %+v", when, found)
		}
		if notes.status().State != "serving" {
			t.Errorf("%s: the state is %q", when, notes.status().State)
		}
		if c := findCheck(t, checksOf(checks, "notes"), "node-login"); c.Status != statusOK || c.Message != "logged in as alex@example.com, its address is https://notes.tail1.ts.net/" {
			t.Errorf("%s: doctor on the sign-in: %+v", when, c)
		}
	}
	pass(true, 15*time.Second)
	pass(false, 15*time.Second, 15*time.Second, 8*time.Hour)
	says("30 s and a sleep", 0)
	pass(false, 15*time.Second, 15*time.Second, 15*time.Second)
	says("over a minute", 1)
	pass(true, 15*time.Second)
	says("back", 0)
}

func checksOf(checks []Check, slug string) (found []Check) {
	for _, c := range checks {
		if c.App == slug {
			found = append(found, c)
		}
	}
	return found
}

// A sign-in that ends within 30 days shows in status with its day, and doctor says how to
// keep it on. Once it has ended, only the sign-in check speaks.
func TestASignInThatEndsSoonShowsInStatus(t *testing.T) {
	d, _ := testDaemon(t)
	n := ownNode(d, App{Name: "Notes", Slug: "notes", Port: 4400}, "alex@example.com")
	ending := func(st *ipnstate.Status, at time.Time) (string, []Check) {
		st.Self.KeyExpiry, st.Self.Online = &at, true
		n.applyStatus(st)
		out, checks := tellings(t, d)
		return out, checksOf(checks, "notes")
	}
	at := time.Now().AddDate(0, 0, 20).Add(time.Minute)
	out, checks := ending(signedInAs(n, "alex@example.com"), at)
	if want := "\nNotes's sign-in to Tailscale ends in 20 days, on " + at.Format("2 Jan 2006") + ". ovenlight doctor says how to keep it on.\n"; strings.Count(out, want) != 1 {
		t.Errorf("status doesn't say %q:\n%s", want, out)
	}
	if c := findCheck(t, checks, "key-expiry"); c.Status != statusWarn || !strings.Contains(c.Fix, "Disable key expiry") {
		t.Errorf("doctor: %+v", c)
	}
	if out, checks = ending(signedInAs(n, "alex@example.com"), time.Now().AddDate(0, 0, 40)); strings.Contains(out, "sign-in to Tailscale ends") || len(checksFor(checks, "key-expiry")) != 0 {
		t.Errorf("40 days ahead:\n%s\n%+v", out, checks)
	}
	out, checks = ending(signedOut(n), time.Now().AddDate(0, 0, -1))
	if strings.Contains(out, "sign-in to Tailscale ends") || len(checksFor(checks, "key-expiry")) != 0 || findCheck(t, checks, "node-login").Status != statusFail {
		t.Errorf("ended yesterday:\n%s\n%+v", out, checks)
	}
	soon, past := time.Now().AddDate(0, 0, 12).Add(time.Minute), time.Now().AddDate(0, 0, -1)
	if got, want := keyExpiryNote("notes", "notes.tail1.ts.net", &soon, false), "notes's sign-in to Tailscale ends in 12 days, on "+soon.Format("2 Jan 2006")+". ovenlight doctor says how to keep it on."; got != want {
		t.Errorf("publish says %q, want %q", got, want)
	}
	if got := keyExpiryNote("notes", "notes.tail1.ts.net", &past, false); got != "" {
		t.Errorf("publish says of a sign-in that has ended: %q", got)
	}
}

// An app that isn't shared, signed in as someone other than the recorded owner, says who
// and what to do in status and doctor. A login in another case is the owner's, and a
// shared app's node is no one's.
func TestAnAppSignedInAsSomeoneElseSaysSo(t *testing.T) {
	d, _ := testDaemon(t)
	d.nodes["coach"].setServing(true, "")
	ownNode(d, App{Name: "Recipes", Slug: "recipes", Port: 4500}, "Alex@Example.com")
	ownNode(d, App{Name: "Notes", Slug: "notes", Port: 4400}, "alex@work.example")
	out, checks := tellings(t, d)
	if line := "\nNotes is signed in to Tailscale as <"; strings.Count(out, " is signed in to Tailscale as ") != 1 || !strings.Contains(out, line) ||
		!strings.Contains(out, "alex@work.example</") || !strings.Contains(out, ">, not as alex@example.com, so your phone can't find it.\n") {
		t.Errorf("status:\n%s", out)
	}
	found := checksFor(checks, "wrong-account")
	if len(found) != 1 || found[0].App != "notes" || found[0].Actor != actorPerson || !strings.HasSuffix(found[0].Fix, "sign in as alex@example.com") {
		t.Errorf("doctor: %+v", found)
	} else if fix := found[0].Fix; !strings.Contains(fix, "remove notes (Machines). "+restartOf(d)) || !strings.Contains(fix, ". Then ovenlight status shows the link: open it in a private browser window") {
		t.Errorf("doctor gives no restart, without which a removed device brings no link: %s", fix)
	}
	if c := findCheck(t, checksOf(checks, "notes"), "node-login"); !strings.Contains(c.Message, "alex@work.example") || strings.Contains(c.Message, "alex@example.com") {
		t.Errorf("doctor says who is signed in: %+v", c)
	}
	if c := findCheck(t, checksOf(checks, "coach"), "node-login"); c.Message != "logged in as "+policy.AppTag("coach")+", its address is https://coach.tail1.ts.net/" {
		t.Errorf("doctor on a shared app: %+v", c)
	}
}

// A node that can't reach Tailscale as it starts isn't said to need a login: status says
// once that the connector can't reach Tailscale yet, and doctor does. A clock that makes
// Tailscale's certificate look out of date gets the fix for it. Before the wait is up it's
// only starting.
func TestAStartWithNoWayOutSaysSo(t *testing.T) {
	const line = "The connector can't reach Tailscale yet. It connects by itself once it can. If this lasts, check the network and any VPN, proxy or firewall."
	const clock = `fetch control key: Get "https://controlplane.tailscale.com/key?v=142": tls: failed to verify certificate: x509: certificate has expired or is not yet valid: current time 2020-01-01T00:00:00Z is before 2026-11-01T00:00:00Z`
	d, _ := testDaemon(t)
	var nodes []*appNode
	for _, app := range []App{{Name: "Notes", Slug: "notes", Port: 4400}, {Name: "Recipes", Slug: "recipes", Port: 4500}} {
		addApp(d, app)
		n := d.nodes[app.Slug]
		n.backend, n.tags, n.dnsName = "", nil, ""
		nodes = append(nodes, n)
	}
	wait := func(gap time.Duration, state, loginErr string) {
		for _, n := range nodes {
			st := &ipnstate.Status{BackendState: state, Self: &ipnstate.PeerStatus{}}
			if loginErr != "" {
				st.Health = []string{loginErrorHealth + loginErr}
			}
			n.applyStatus(st)
			n.mu.Lock()
			n.noLinkAt = n.noLinkAt.Add(-gap)
			n.mu.Unlock()
			n.applyStatus(st)
		}
	}
	wait(time.Second, "NoState", "")
	out, checks := tellings(t, d)
	if c := findCheck(t, checksOf(checks, "notes"), "node-login"); strings.Contains(out, line) || c.Message != "the node is starting (NoState)" {
		t.Errorf("after a second: %+v\n%s", c, out)
	}
	wait(loginLinkWait, "NoState", "")
	out, checks = tellings(t, d)
	if c := findCheck(t, checksOf(checks, "notes"), "node-login"); strings.Count(out, line) != 1 || strings.Contains(out, "LOGIN") || c.Status != statusWarn || c.Message+". "+c.Fix+"." != line {
		t.Errorf("after the wait: %+v\n%s", c, out)
	}
	if st := nodes[0].status(); st.Restart {
		t.Errorf("a node that isn't known to need a login: %+v", st)
	}
	wait(loginLinkWait, "NoState", clock)
	const fix = "Set this computer's date and time to set themselves automatically"
	out, checks = tellings(t, d)
	if c := findCheck(t, checksOf(checks, "notes"), "node-login"); !strings.Contains(out, fix) ||
		c.Fix != fix || !strings.Contains(c.Message, "not yet valid") {
		t.Errorf("a wrong clock: %+v\n%s", c, out)
	}
	wait(loginLinkWait, "NeedsLogin", clock)
	out, checks = tellings(t, d)
	if c := findCheck(t, checksOf(checks, "notes"), "node-login"); !strings.Contains(out, fix) || !strings.HasPrefix(c.Fix, fix) {
		t.Errorf("a wrong clock at a first sign-in: %+v\n%s", c, out)
	}
}

// Tailscale's reason for refusing a shared app's new device is shown, with what to run once
// it's settled, by status, doctor, and publish, which stops waiting for it.
func TestARefusedSharedAppSaysWhy(t *testing.T) {
	d, _ := testDaemon(t)
	n := d.nodes["coach"]
	n.tags, n.dnsName = nil, ""
	refused := &ipnstate.Status{BackendState: "NeedsLogin", Self: &ipnstate.PeerStatus{}, Health: []string{loginErrorHealth + "node limit reached."}}
	n.applyStatus(refused)
	n.noLinkAt = n.noLinkAt.Add(-loginLinkWait)
	const want = "Tailscale didn't accept Interview Coach's new device: node limit reached. Once that's settled, run `ovenlight publish --slug coach --shareable`"
	out, checks := tellings(t, d)
	if !strings.Contains(out, "\n"+want+".\n") {
		t.Errorf("status:\n%s", out)
	}
	if c := findCheck(t, checksOf(checks, "coach"), "node-login"); c.Status != statusFail || c.Message+". "+c.Fix != want {
		t.Errorf("doctor: %+v", c)
	}
	stop := make(chan struct{})
	time.AfterFunc(10*time.Second, func() { close(stop) }) // the old wait goes on
	if _, err := waitTagged(n, n.App(), stop); err == nil || err.Error() != want {
		t.Errorf("publish: %v", err)
	}
}

// A node that loses its login gets a new link by asking for one, once every few minutes,
// so the connector needn't restart. A tagged or shareable node, one waiting for its first
// login, and one that has its link ask for nothing.
func TestALostLoginAsksForANewLink(t *testing.T) {
	asked := make(chan struct{}, 10)
	node := func(app App) *appNode {
		n := nodeIn(t, app, devOptions{})
		n.login = func(context.Context) error { asked <- struct{}{}; return errors.New("not now") }
		return n
	}
	asks := func(want int) bool {
		for i := range want {
			select {
			case <-asked:
			case <-time.After(5 * time.Second):
				t.Logf("%d asks", i)
				return false
			}
		}
		select {
		case <-asked:
			return false
		case <-time.After(20 * time.Millisecond):
			return true
		}
	}
	app, shared := App{Name: "Notes", Slug: "notes", Port: 4400}, App{Name: "Coach", Slug: "coach", Port: 4317, Shareable: true}
	n := node(app)
	n.applyStatus(signedInAs(n, ownerID.Login))
	n.applyStatus(signedOut(n))
	n.applyStatus(signedOut(n))
	if !asks(1) {
		t.Error("a node that lost its login doesn't ask once")
	}
	n.mu.Lock()
	n.linkAsked = n.linkAsked.Add(-linkRetry)
	n.mu.Unlock()
	n.applyStatus(signedOut(n))
	if !asks(1) {
		t.Error("it doesn't ask again later")
	}
	n.mu.Lock()
	n.linkAsked = n.linkAsked.Add(-linkRetry)
	n.mu.Unlock()
	linked := signedOut(n)
	linked.AuthURL = "https://login.tailscale.com/a/1"
	n.applyStatus(linked)
	first := node(app)
	first.applyStatus(&ipnstate.Status{BackendState: "NeedsLogin", Self: &ipnstate.PeerStatus{}})
	first.applyStatus(&ipnstate.Status{BackendState: "NoState", Self: &ipnstate.PeerStatus{Expired: true}})
	guests := node(shared)
	guests.applyStatus(signedInAs(guests, ownerID.Login))
	guests.applyStatus(signedOut(guests))
	if !asks(0) {
		t.Error("a node with its link, waiting for its first login, not known to need one, or shareable asks")
	}
}

// With a real Tailscale node, a key that expires while it runs brings a login link with no
// restart, and signing in there has the app serve again.
func TestAnExpiredKeyBringsALinkWithNoRestart(t *testing.T) {
	control := testTailnet(t, nil)
	control.RequireAuth = true
	ctx, cancel := context.WithTimeout(t.Context(), time.Minute)
	defer cancel()
	n := testAppNode(t, control)
	link := func(st NodeStatus) bool { return st.LoginURL != "" }
	first := awaitNode(ctx, t, n, "the first login link", link).LoginURL
	if !control.CompleteAuth(first) {
		t.Fatalf("no sign-in waits at %s", first)
	}
	awaitNode(ctx, t, n, "serving", func(st NodeStatus) bool { return st.State == "serving" })
	expire := func(at time.Time) {
		for _, node := range control.AllNodes() {
			node.KeyExpiry = at
			control.UpdateNode(node)
		}
	}
	expire(time.Now().Add(-time.Minute))
	again := awaitNode(ctx, t, n, "a link after the key expired", link).LoginURL
	if again == first {
		t.Error("the link is the first one's")
	}
	expire(time.Time{})
	if !control.CompleteAuth(again) {
		t.Fatalf("no sign-in waits at %s", again)
	}
	awaitNode(ctx, t, n, "serving again", func(st NodeStatus) bool { return st.State == "serving" })
}

// remove has control drop the node's device from the tailnet, as Tailscale does: its map
// stream ends, and each new poll is refused.
func remove(t *testing.T, control *testcontrol.Server, n *appNode) {
	t.Helper()
	st, err := n.lc.Status(t.Context())
	if err != nil {
		t.Fatal(err)
	}
	node := control.Node(st.Self.PublicKey)
	node.Machine = key.NewMachine().Public()
	control.UpdateNode(node)
	// The control server can't write this one, which ends the stream.
	if !control.AddRawMapResponse(node.Key, &tailcfg.MapResponse{Node: &tailcfg.Node{CapMap: tailcfg.NodeCapMap{"x": {"{"}}}}) {
		t.Fatal("the node has no map stream")
	}
}

// With real Tailscale nodes, an app whose device was removed from the tailnet goes on as
// serving, with no login link, so it's named as the one out of touch, with the restart that
// brings a link, while the computer's other app stays connected. As the only app it can't
// be told from a computer with no network, so both ways on are given.
func TestARemovedDeviceSaysWhatToDo(t *testing.T) {
	control := testTailnet(t, nil)
	ctx, cancel := context.WithTimeout(t.Context(), time.Minute)
	defer cancel()
	serving := func(st NodeStatus) bool { return st.State == "serving" }
	coach, notes := testAppNode(t, control), testAppNode(t, control)
	notes.setApp(App{Name: "Notes", Slug: "notes", Port: notes.App().Port})
	awaitNode(ctx, t, coach, "serving", serving)
	awaitNode(ctx, t, notes, "serving", serving)
	remove(t, control, notes)
	reads := 0
	later := func(n *appNode) { // the next read is 15 s after this one
		n.mu.Lock()
		defer n.mu.Unlock()
		n.statusAt = n.statusAt.Add(-15 * time.Second)
	}
	removed := awaitNode(ctx, t, notes, "word that it's out of touch", func(st NodeStatus) bool { later(notes); return st.Offline })
	if removed.State != "serving" || removed.LoginURL != "" {
		t.Errorf("the removed app: %+v", removed)
	}
	awaitNode(ctx, t, coach, "over a minute of the other app", func(NodeStatus) bool { later(coach); reads++; return reads > 5 })

	d, _ := testDaemon(t)
	d.nodes = map[string]*appNode{"coach": coach, "notes": notes}
	d.cfg.Apps = []App{coach.App(), notes.App()}
	told := func() (string, Check) {
		t.Helper()
		out, checks := tellings(t, d)
		found := checksFor(checks, "connection")
		if len(found) != 1 || found[0].App != "notes" || found[0].Status != statusWarn || found[0].Actor != actorPerson {
			t.Fatalf("doctor: %+v", found)
		}
		if line := found[0].Message + ". Fix (you, not an agent): " + found[0].Fix + ".\n"; strings.Count(out, line) != 1 {
			t.Errorf("status doesn't say %q:\n%s", line, out)
		}
		return out, found[0]
	}
	const signIn = ". Then ovenlight status shows how to sign it in again"
	out, c := told()
	if c.Message != "Notes has lost its connection to Tailscale, while another app on this computer still has one. It may have been removed from the tailnet" ||
		!strings.HasPrefix(c.Fix, "If this lasts for a few minutes, t"+restartOf(d)[1:]) || !strings.HasSuffix(c.Fix, signIn) || strings.Contains(out, "This computer has lost") {
		t.Errorf("one of two apps: %+v", c)
	}
	p := &paths{d.configPath, serveCLI(t, d)}
	for _, app := range d.config().Apps {
		res, err := publishApp(p, app, nil, nil, false, plain, nil)
		if err != nil {
			t.Fatal(err)
		}
		if found := checksFor(res.Problems, "connection"); app.Slug == "coach" && len(found) != 0 ||
			app.Slug == "notes" && (len(found) != 1 || found[0].Message != c.Message) {
			t.Errorf("publishing %s: %+v", app.Slug, found)
		}
	}
	d.mu.Lock()
	delete(d.nodes, "coach")
	d.cfg.Apps = d.cfg.Apps[1:]
	d.mu.Unlock()
	_, c = told()
	if c.Message != "This computer has lost its connection to Tailscale, so your phone may not be able to open your apps" ||
		!strings.HasPrefix(c.Fix, "If this lasts, check the network and any VPN, proxy or firewall. If those are fine, the app may have been removed from the tailnet. "+restartOf(d)) || !strings.HasSuffix(c.Fix, signIn) {
		t.Errorf("the only app: %+v", c)
	}
}

// While an app's node hasn't started, status calls the app starting, before the connector
// has read its list too, and a notification for it is to be tried again rather than for no
// app. One whose node failed, or that isn't in the list, is as before.
func TestAnAppYetToStartIsStarting(t *testing.T) {
	d, _, _ := pilotDaemon(t)
	cfg := d.config()
	cfg.Apps = append(slices.Clone(cfg.Apps), App{Name: "Notes", Slug: "notes", Port: 4400}, App{Name: "Broken", Slug: "broken", Port: 4500})
	if err := cfg.Save(d.configPath); err != nil {
		t.Fatal(err)
	}
	states := func() map[string]string {
		client, server := net.Pipe()
		defer client.Close()
		go d.handleControl(server)
		json.NewEncoder(client).Encode(controlRequest{Cmd: "status"})
		var reply controlReply
		if err := json.NewDecoder(client).Decode(&reply); err != nil {
			t.Fatal(err)
		}
		got := map[string]string{}
		for _, st := range reply.Apps {
			got[st.Slug] = st.State
			if st.State == "starting" {
				if c := nodeChecks(App{Slug: st.Slug}, &reply, &paths{}, plain)[0]; c.Status != statusWarn || c.Message != "the node is starting" {
					t.Errorf("doctor on %s: %+v", st.Slug, c)
				}
			}
		}
		return got
	}
	tried := func(slug string) int {
		_, err := d.notify(t.Context(), slug, nil, true, "Hi", "", "/")
		var refused *notifyError
		if errors.As(err, &refused) {
			return refused.status
		}
		return 0
	}
	d.mu.Lock()
	d.loaded, d.cfg = false, Config{}
	d.mu.Unlock()
	if got := states(); got["notes"] != "starting" || got["broken"] != "starting" || got["coach"] == "starting" {
		t.Errorf("before the list is read: %v", got)
	}
	if got := tried("notes"); got != http.StatusServiceUnavailable {
		t.Errorf("a notification before the list is read: %d", got)
	}
	d.mu.Lock()
	d.loaded, d.cfg, d.failed = true, cfg, map[string]bool{"broken": true}
	d.mu.Unlock()
	if got := states(); got["notes"] != "starting" || got["broken"] != "" || len(got) != 2 {
		t.Errorf("once it is: %v", got)
	}
	for slug, want := range map[string]int{"notes": http.StatusServiceUnavailable, "broken": http.StatusNotFound, "other": http.StatusNotFound} {
		if got := tried(slug); got != want {
			t.Errorf("a notification for %s: %d, want %d", slug, got, want)
		}
	}
}

// With no alert armed, the first check-in after a start waits until each app runs or has
// asked for its sign-in, two minutes at most, so an owner whose apps are signed out isn't
// told they're live again. An armed alert is held off at once.
func TestTheFirstCheckInWaitsForTheApps(t *testing.T) {
	start := func() (*daemon, *fakeRelay, *testClock, func(string)) {
		d, relay, clock := pilotDaemon(t)
		n := d.nodes["coach"]
		register(n, ownerID, newDevice(t, "a1").body(true))
		d.pilot.setProof(signedTransaction(monthly, wireT0.Add(300*24*time.Hour)))
		state := func(backend string) {
			n.mu.Lock()
			n.backend, n.signedIn = backend, true
			n.mu.Unlock()
		}
		state("NoState")
		d.started = clock.now()
		return d, relay, clock, state
	}
	beats := func(relay *fakeRelay) int { return len(relay.calls("/v1/heartbeat")) }

	d, relay, clock, state := start()
	d.heartbeat()
	if beats(relay) != 0 {
		t.Error("a check-in went before the app was known to run")
	}
	clock.add(30 * time.Second)
	state("NeedsLogin")
	d.heartbeat()
	if beats(relay) != 0 {
		t.Error("a check-in went for a computer whose apps are signed out")
	}
	state("Running")
	d.heartbeat()
	if beats(relay) != 1 {
		t.Errorf("%d check-ins once the app runs", beats(relay))
	}
	state("NoState") // the relay's watch is armed now
	clock.add(heartbeatEvery)
	d.started = clock.now()
	d.heartbeat()
	if beats(relay) != 2 {
		t.Errorf("%d check-ins with an alert armed", beats(relay))
	}

	d, relay, clock, _ = start()
	clock.add(settleFor)
	d.heartbeat()
	if beats(relay) != 1 {
		t.Errorf("%d check-ins after two minutes", beats(relay))
	}
}
