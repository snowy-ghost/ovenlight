package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"tailscale.com/ipn/ipnstate"
	"tailscale.com/tailcfg"
)

// consentURL stands in for the link Tailscale's control server gives to turn HTTPS on.
const consentURL = "https://login.tailscale.com/f/serve?node=nCoach"

// tsnetHTTPSError is what tsnet's ListenTLS says on a tailnet without HTTPS certificates,
// which the node reports as its error while it can't serve.
const tsnetHTTPSError = "tsnet: you must enable HTTPS in the admin panel to proceed. See https://tailscale.com/s/https"

// httpsNode is coach's node, running and not serving, whose asks for the HTTPS link get
// what answer gives, counted in asks. p reaches the daemon as the CLI does.
func httpsNode(t *testing.T, answer func() (*tailcfg.QueryFeatureResponse, error)) (n *appNode, asks *atomic.Int32, p *paths) {
	t.Helper()
	d, _ := testDaemon(t)
	n = d.nodes["coach"]
	n.setServing(false, tsnetHTTPSError)
	asks = &atomic.Int32{}
	n.query = func(_ context.Context, feature string) (*tailcfg.QueryFeatureResponse, error) {
		asks.Add(1)
		if feature != "serve" {
			t.Errorf("asked for %q, not serve", feature)
		}
		return answer()
	}
	if err := d.cfg.Save(d.configPath); err != nil {
		t.Fatal(err)
	}
	return n, asks, &paths{config: d.configPath, state: serveCLI(t, d)}
}

// running is a running node's status: with HTTPS certificates when https is set, on a
// tailnet with MagicDNS on when magicDNS is.
func running(https, magicDNS bool) *ipnstate.Status {
	st := &ipnstate.Status{BackendState: "Running", Self: &ipnstate.PeerStatus{}, CurrentTailnet: &ipnstate.TailnetStatus{MagicDNSEnabled: magicDNS}}
	if https {
		st.Self.CapMap = tailcfg.NodeCapMap{tailcfg.CapabilityHTTPS: nil}
		if magicDNS {
			st.CertDomains = []string{"coach.tail1.ts.net"}
		}
	}
	return st
}

// publishWait is what publish has read of coach's node, for its waits.
func publishWait(n *appNode) *publishResult {
	st := n.status()
	return &publishResult{App: n.App().view(), State: st.State, URL: st.URL, node: &st}
}

// shortWaits shortens publish's waits for the owner to d.
func shortWaits(t *testing.T, d time.Duration) {
	was := [3]time.Duration{loginWait, httpsWait, httpsAskWait}
	loginWait, httpsWait, httpsAskWait = d, d, d
	t.Cleanup(func() { loginWait, httpsWait, httpsAskWait = was[0], was[1], was[2] })
}

// statusOutput is what `ovenlight status` prints.
func statusOutput(t *testing.T, p *paths) string {
	t.Helper()
	out, _, err := captureOutput(t, func() error { return cmdStatus([]string{"--config", p.config, "--state", p.state}) })
	if err != nil {
		t.Fatal(err)
	}
	return out
}

// certFailing is doctor's certificate finding for coach's node, with HTTPS off.
func certFailing(t *testing.T, n *appNode, p *paths) Check {
	t.Helper()
	reply := &controlReply{Apps: []NodeStatus{n.status()}, Certs: map[string]string{"coach": "no certificate for coach.tail1.ts.net"}}
	return findCheck(t, nodeChecks(n.App(), reply, p, plain), "certificate")
}

// A tailnet that has HTTPS on sees no new step: the node asks Tailscale nothing, and
// publish goes on to its wait for the certificate, at once for a node that serves, and
// within httpsServeWait for one that doesn't yet, for whatever reason.
func TestHTTPSOnAsksNothing(t *testing.T) {
	n, asks, p := httpsNode(t, func() (*tailcfg.QueryFeatureResponse, error) {
		return &tailcfg.QueryFeatureResponse{URL: consentURL}, nil
	})
	n.noteHTTPS(running(true, true))
	if st := n.status(); asks.Load() != 0 || st.HTTPS != "" || st.HTTPSURL != "" {
		t.Fatalf("asked %d times; status %+v", asks.Load(), st)
	}
	noLink := func(url string, _ bool) { t.Errorf("showed a link: %s", url) }
	n.setServing(true, "")
	res := publishWait(n)
	began := time.Now()
	waitHTTPS(p, res, noLink)
	if took := time.Since(began); took > 100*time.Millisecond || res.State != "serving" {
		t.Errorf("serving: after %v, state %s", took, res.State)
	}

	n.setServing(false, "")
	res = publishWait(n)
	go func() { time.Sleep(1500 * time.Millisecond); n.setServing(true, "") }() // Up returns, and the node serves
	waitHTTPS(p, res, noLink)
	if res.State != "serving" {
		t.Errorf("about to serve: state %s", res.State)
	}

	n.setServing(false, "can't serve for another reason")
	res = publishWait(n)
	began = time.Now()
	waitHTTPS(p, res, noLink)
	if took := time.Since(began); took < httpsServeWait || took > httpsServeWait+3*time.Second || res.State != "running" || httpsFallback(res, true) != nil {
		t.Errorf("not serving: after %v, state %s, fallback %+v", took, res.State, httpsFallback(res, true))
	}
}

// Without HTTPS, the node asks Tailscale for its link, as `tailscale serve` does. Status
// and doctor show the link in place of the admin console, and publish shows it once and
// waits until the owner accepts it and the node serves.
func TestHTTPSLinkThenOn(t *testing.T) {
	n, asks, p := httpsNode(t, func() (*tailcfg.QueryFeatureResponse, error) {
		return &tailcfg.QueryFeatureResponse{Text: "Serve is not enabled on your tailnet.", URL: consentURL, ShouldWait: true}, nil
	})
	n.noteHTTPS(running(false, true))
	waitFor(t, func() bool { return n.status().HTTPS == httpsLink }, "the link")
	n.noteHTTPS(running(false, true)) // the next status read asks nothing more
	if st := n.status(); asks.Load() != 1 || st.HTTPSURL != consentURL {
		t.Fatalf("asked %d times; status %+v", asks.Load(), st)
	}
	out := statusOutput(t, p)
	if !strings.Contains(out, "HTTPS NEEDED for Interview Coach: open this link to turn on HTTPS for your Tailscale network, so your phone can open your apps (Ovenlight never uses the Funnel the page also offers, so you can turn it off)\n  "+consentURL+"\n") ||
		strings.Contains(out, tsnetHTTPSError) {
		t.Errorf("status:\n%s", out)
	}
	c := certFailing(t, n, p)
	if c.URL != consentURL || c.Fix != "Open this link to turn on HTTPS for your tailnet (Ovenlight never uses the Funnel the page also offers, so you can turn it off)" || c.Actor != actorPerson {
		t.Errorf("doctor: %+v", c)
	}
	if b, _ := json.Marshal(c); !strings.Contains(string(b), `"fix":"Open this link to turn on HTTPS for your tailnet (Ovenlight never uses the Funnel the page also offers, so you can turn it off)"`) {
		t.Errorf("doctor --json: %s", b) // as doctor --json writes each check
	}

	res := publishWait(n)
	var shown []string
	go func() {
		time.Sleep(1500 * time.Millisecond) // the owner reads the page and accepts
		n.noteHTTPS(running(true, true))
		time.Sleep(1500 * time.Millisecond) // the node's next try to serve
		n.setServing(true, "")
	}()
	waitHTTPS(p, res, func(url string, _ bool) { shown = append(shown, url) })
	if res.State != "serving" || len(shown) != 1 || shown[0] != consentURL || httpsFallback(res, true) != nil {
		t.Errorf("state %s, links shown %q, fallback %+v", res.State, shown, httpsFallback(res, true))
	}
	if st := n.status(); st.HTTPS != "" || st.HTTPSURL != "" {
		t.Errorf("after HTTPS came on: %+v", st)
	}
}

// A link the owner never accepts ends publish's wait with the admin console's DNS page, as
// before, while status keeps showing the link.
func TestHTTPSLinkNotAccepted(t *testing.T) {
	shortWaits(t, 3*time.Second)
	n, _, p := httpsNode(t, func() (*tailcfg.QueryFeatureResponse, error) {
		return &tailcfg.QueryFeatureResponse{URL: consentURL, ShouldWait: true}, nil
	})
	n.noteHTTPS(running(false, true))
	waitFor(t, func() bool { return n.status().HTTPS == httpsLink }, "the link")
	res := publishWait(n)
	shown := 0
	began := time.Now()
	waitHTTPS(p, res, func(string, bool) { shown++ })
	if took := time.Since(began); shown != 1 || res.State != "running" || took > 10*time.Second {
		t.Fatalf("shown %d times, state %s, after %v", shown, res.State, took)
	}
	c := httpsFallback(res, true)
	if c == nil || c.URL != consoleDNS || c.Fix != "Turn on MagicDNS and HTTPS Certificates in the Tailscale admin console (DNS page)" || !strings.Contains(c.Message, tsnetHTTPSError) {
		t.Errorf("fallback: %+v", c)
	}
	if out := statusOutput(t, p); !strings.Contains(out, consentURL) {
		t.Errorf("status:\n%s", out)
	}
}

// When asking for the link fails, or Tailscale gives none, everything says what it said
// before: tsnet's error in status, the DNS page in doctor and at the end of publish's wait,
// which ends at once. The node asks again only once httpsNext comes.
func TestHTTPSNoLinkFallsBack(t *testing.T) {
	for _, tc := range []struct {
		what   string
		answer func() (*tailcfg.QueryFeatureResponse, error)
	}{
		{"an error", func() (*tailcfg.QueryFeatureResponse, error) {
			return nil, errors.New("error 500 Internal Server Error: no netmap")
		}},
		{"no link", func() (*tailcfg.QueryFeatureResponse, error) {
			return &tailcfg.QueryFeatureResponse{Text: "Ask your tailnet's admin to turn on HTTPS."}, nil
		}},
		{"complete", func() (*tailcfg.QueryFeatureResponse, error) {
			return &tailcfg.QueryFeatureResponse{Complete: true}, nil
		}},
	} {
		t.Run(tc.what, func(t *testing.T) {
			n, asks, p := httpsNode(t, tc.answer)
			n.noteHTTPS(running(false, true))
			waitFor(t, func() bool { return n.status().HTTPS == httpsOff }, "the ask to end")
			n.noteHTTPS(running(false, true))
			if st := n.status(); asks.Load() != 1 || st.HTTPSURL != "" {
				t.Fatalf("asked %d times; status %+v", asks.Load(), st)
			}
			out := statusOutput(t, p)
			if strings.Contains(out, "HTTPS NEEDED") || !strings.Contains(out, "Interview Coach: "+tsnetHTTPSError) {
				t.Errorf("status:\n%s", out)
			}
			if c := certFailing(t, n, p); c.URL != consoleDNS {
				t.Errorf("doctor: %+v", c)
			}
			res := publishWait(n)
			began := time.Now()
			waitHTTPS(p, res, func(url string, _ bool) { t.Errorf("showed a link: %s", url) })
			if c := httpsFallback(res, true); time.Since(began) > 5*time.Second || c == nil || c.URL != consoleDNS {
				t.Errorf("after %v, fallback %+v", time.Since(began), c)
			}
			n.mu.Lock()
			n.httpsNext = time.Now()
			n.mu.Unlock()
			n.noteHTTPS(running(false, true))
			waitFor(t, func() bool { return asks.Load() == 2 }, "the next ask")
		})
	}
}

// A node that has HTTPS certificates but can't serve HTTPS, as on an older tailnet with
// MagicDNS off, asks for no link, which wouldn't help, and falls back to the DNS page.
func TestHTTPSMagicDNSOffAsksNothing(t *testing.T) {
	n, asks, _ := httpsNode(t, func() (*tailcfg.QueryFeatureResponse, error) {
		return &tailcfg.QueryFeatureResponse{URL: consentURL}, nil
	})
	n.noteHTTPS(running(true, false))
	if st := n.status(); asks.Load() != 0 || st.HTTPS != httpsOff {
		t.Fatalf("asked %d times; status %+v", asks.Load(), st)
	}
	if c := httpsFallback(publishWait(n), true); c == nil || c.URL != consoleDNS {
		t.Errorf("fallback: %+v", c)
	}
}

// Publish, in a terminal, waits for a new node's first login, and stops waiting after
// loginWait with the node still waiting for it.
func TestPublishWaitsForLogin(t *testing.T) {
	n, _, p := httpsNode(t, func() (*tailcfg.QueryFeatureResponse, error) { return &tailcfg.QueryFeatureResponse{}, nil })
	n.mu.Lock()
	n.backend, n.authURL = "NeedsLogin", "https://login.tailscale.com/a/abc"
	n.mu.Unlock()
	res := publishWait(n)
	if res.State != "needs-login" {
		t.Fatalf("state %s", res.State)
	}
	go func() {
		time.Sleep(1500 * time.Millisecond)
		n.mu.Lock()
		n.backend, n.authURL = "Running", ""
		n.mu.Unlock()
	}()
	waitLogin(p, res)
	if res.State != "running" || res.LoginURL != "" {
		t.Errorf("after the login: %s %q", res.State, res.LoginURL)
	}

	shortWaits(t, 2*time.Second)
	n.mu.Lock()
	n.backend, n.authURL = "NeedsLogin", "https://login.tailscale.com/a/def"
	n.mu.Unlock()
	res = publishWait(n)
	began := time.Now()
	waitLogin(p, res)
	if took := time.Since(began); res.State != "needs-login" || took > 6*time.Second {
		t.Errorf("without a login: %s after %v", res.State, took)
	}
}

// The HTTPS link opens in this computer's browser and is printed too. Over SSH, or on
// Linux with no display, nothing opens and the printed link is the way, and only an https
// link ever opens.
func TestHTTPSLinkOpensBrowser(t *testing.T) {
	var started [][]string
	was := startBrowser
	t.Cleanup(func() { startBrowser = was })
	startBrowser = func(name string, args ...string) error {
		started = append(started, append([]string{name}, args...))
		return nil
	}
	t.Setenv("SSH_CONNECTION", "")
	t.Setenv("SSH_TTY", "")
	t.Setenv("DISPLAY", ":0")
	out, _, _ := captureOutput(t, func() error { showHTTPSLink(consentURL, true); return nil })
	if !strings.Contains(out, "\nTurn on HTTPS for your Tailscale network (once), so your phone can open your apps:\n  "+consentURL+"\nThe page also offers Tailscale Funnel, which starts on. Ovenlight never uses it, so you can turn it off.\nWaiting for HTTPS to turn on...\n") ||
		len(started) != 1 || started[0][len(started[0])-1] != consentURL {
		t.Fatalf("printed %q, started %q", out, started)
	}

	t.Setenv("SSH_CONNECTION", "192.0.2.1 50000 192.0.2.2 22")
	out, _, _ = captureOutput(t, func() error { showHTTPSLink(consentURL, false); return nil }) // nothing waits at it
	if !strings.Contains(out, consentURL) || strings.Contains(out, "Waiting") || len(started) != 1 {
		t.Errorf("over SSH: printed %q, started %q", out, started)
	}
	t.Setenv("SSH_CONNECTION", "")
	if !openBrowser("https://example.com/a b") || started[len(started)-1][len(started[len(started)-1])-1] != "https://example.com/a%20b" {
		t.Errorf("odd characters: %q", started)
	}
	started = started[:1]
	for _, link := range []string{"file:///etc/passwd", "/Applications/Calculator.app", `C:\Windows\notepad.exe`, "https://"} {
		if openBrowser(link) {
			t.Errorf("opened %q", link)
		}
	}
	if len(started) != 1 {
		t.Errorf("started %q", started)
	}
}

// noBrowser keeps every test from opening a real browser: one that wants to see a link
// opened stubs startBrowser itself, as personAtBrowser does. Each TestMain calls it.
func noBrowser() { startBrowser = func(string, ...string) error { return nil } }

// personAtBrowser stands in for a person at a terminal on a computer with a browser:
// ownerWatching says yes, and each link the browser is asked to open goes into the list
// it returns, after which then, when set, runs with it.
func personAtBrowser(t *testing.T, then func(link string)) *[]string {
	t.Helper()
	wasWatching, wasBrowser := ownerWatching, startBrowser
	t.Cleanup(func() { ownerWatching, startBrowser = wasWatching, wasBrowser })
	ownerWatching = func() bool { return true }
	opened := &[]string{}
	startBrowser = func(_ string, args ...string) error {
		link := args[len(args)-1]
		*opened = append(*opened, link)
		if then != nil {
			then(link)
		}
		return nil
	}
	t.Setenv("SSH_CONNECTION", "")
	t.Setenv("SSH_TTY", "")
	t.Setenv("DISPLAY", ":0")
	return opened
}

// Publish waits only for a person. Run by an agent, whose shell may hand back output only
// when publish ends, it prints nothing new and waits for nothing, so publish's answer comes
// back at once. In a terminal it waits for the sign-in and shows the HTTPS link.
func TestPublishWaitsOnlyForAPerson(t *testing.T) {
	shortWaits(t, 2*time.Second)
	opened := personAtBrowser(t, nil)
	n, _, p := httpsNode(t, func() (*tailcfg.QueryFeatureResponse, error) {
		return &tailcfg.QueryFeatureResponse{URL: consentURL, ShouldWait: true}, nil
	})
	n.noteHTTPS(running(false, true))
	waitFor(t, func() bool { return n.status().HTTPS == httpsLink }, "the link")
	const login = "https://login.tailscale.com/a/abc"
	needsLogin := func() *publishResult {
		n.mu.Lock()
		n.backend, n.authURL = "NeedsLogin", login
		n.mu.Unlock()
		res := publishWait(n)
		res.Daemon, res.LoginURL = true, login
		res.App.Shareable = false // a shareable app logs in again with reshareCommand, not by waiting
		return res
	}

	ownerWatching = func() bool { return false }
	for _, res := range []*publishResult{needsLogin(), func() *publishResult {
		n.mu.Lock()
		n.backend, n.authURL = "Running", ""
		n.mu.Unlock()
		res := publishWait(n)
		res.Daemon = true
		return res
	}()} {
		began := time.Now()
		var signIn, httpsWaited bool
		out, _, _ := captureOutput(t, func() error { signIn, httpsWaited = waitForOwner(p, res); return nil })
		if out != "" || signIn || httpsWaited || time.Since(began) > 500*time.Millisecond {
			t.Errorf("an agent's publish (%s) waited %v: %q", res.State, time.Since(began), out)
		}
	}

	ownerWatching = func() bool { return true }
	res := needsLogin()
	go func() {
		time.Sleep(1500 * time.Millisecond) // the owner signs in
		n.mu.Lock()
		n.backend, n.authURL = "Running", ""
		n.mu.Unlock()
	}()
	var signIn, httpsWaited bool
	out, _, _ := captureOutput(t, func() error { signIn, httpsWaited = waitForOwner(p, res); return nil })
	if !slices.Equal(*opened, []string{login, consentURL}) { // a person's publish opens each link, an agent's none
		t.Errorf("opened %q", *opened)
	}
	if !signIn || !httpsWaited || res.State != "running" ||
		!strings.Contains(out, "\nSign in to Tailscale for this app, once, with the account you'll use in Ovenlight on your phone:\n  "+login+"\nWaiting for you to sign in...\nSigned in.\n") ||
		!strings.Contains(out, "Turn on HTTPS for your Tailscale network (once), so your phone can open your apps:\n  "+consentURL+"\nThe page also offers Tailscale Funnel, which starts on. Ovenlight never uses it, so you can turn it off.\n") {
		t.Errorf("a person's publish: sign-in %t, HTTPS %t, state %s:\n%s", signIn, httpsWaited, res.State, out)
	}
	if strings.Contains(out, "HTTPS is on.") {
		t.Errorf("the owner never turned HTTPS on:\n%s", out)
	}
	res = publishWait(n)
	res.Daemon = true
	go func() {
		time.Sleep(1200 * time.Millisecond) // the owner accepts, and the node serves
		n.noteHTTPS(running(true, true))
		n.setServing(true, "")
	}()
	if out, _, _ := captureOutput(t, func() error { waitForOwner(p, res); return nil }); !strings.HasSuffix(out, "Waiting for HTTPS to turn on...\nHTTPS is on.\n") {
		t.Errorf("once HTTPS is on:\n%s", out)
	}
}

// A person's publish stops waiting when the node can't get a login, and says why.
func TestPublishReportsAFailedLogin(t *testing.T) {
	shortWaits(t, 20*time.Second)
	wasWatching := ownerWatching
	t.Cleanup(func() { ownerWatching = wasWatching })
	ownerWatching = func() bool { return true }
	n, _, p := httpsNode(t, func() (*tailcfg.QueryFeatureResponse, error) { return &tailcfg.QueryFeatureResponse{}, nil })
	const login = "https://login.tailscale.com/a/abc"
	n.mu.Lock()
	n.backend, n.authURL = "NeedsLogin", login
	n.mu.Unlock()
	res := publishWait(n)
	res.Daemon, res.LoginURL, res.App.Shareable = true, login, false
	go func() {
		time.Sleep(1500 * time.Millisecond) // the link goes, and the login server can't be reached
		n.mu.Lock()
		n.authURL, n.noLinkAt = "", time.Now().Add(-loginLinkWait-time.Second)
		n.loginErr = `fetch control key: Get "https://controlplane.tailscale.com/key": dial tcp: no route to host`
		n.mu.Unlock()
	}()
	began := time.Now()
	out, _, _ := captureOutput(t, func() error { waitForOwner(p, res); return nil })
	if took := time.Since(began); took > 10*time.Second || len(res.Problems) != 1 || res.Problems[0].ID != "node-login" ||
		!strings.Contains(out, "can't reach Tailscale's login server") {
		t.Errorf("after %v, problems %+v:\n%s", took, res.Problems, out)
	}
}

// While HTTPS stays off, the node asks again after 5 minutes, then twice as long each time
// up to a day, whether or not a link came, and keeps the latest answer: a link can go
// stale. A null answer is no link.
func TestHTTPSAsksLessOften(t *testing.T) {
	var answers atomic.Int32
	n, asks, _ := httpsNode(t, func() (*tailcfg.QueryFeatureResponse, error) {
		switch answers.Add(1) {
		case 1:
			return nil, nil
		case 2:
			return &tailcfg.QueryFeatureResponse{URL: consentURL}, nil
		}
		return &tailcfg.QueryFeatureResponse{URL: consentURL + "2"}, nil
	})
	var gaps []time.Duration
	for i := range 10 {
		n.noteHTTPS(running(false, true))
		waitFor(t, func() bool { return asks.Load() == int32(i+1) && !asking(n) }, "the ask")
		n.mu.Lock()
		gaps = append(gaps, n.httpsGap)
		if i == 0 && (n.https != httpsOff || n.httpsURL != "") || i == 1 && n.httpsURL != consentURL || i > 1 && n.httpsURL != consentURL+"2" {
			t.Errorf("ask %d: %s %q", i+1, n.https, n.httpsURL)
		}
		n.mu.Unlock()
		n.noteHTTPS(running(false, true)) // not yet
		if asks.Load() != int32(i+1) {
			t.Fatalf("asked again before %v", gaps[i])
		}
		n.mu.Lock()
		n.httpsNext = time.Now()
		n.mu.Unlock()
	}
	want := []time.Duration{5 * time.Minute, 10 * time.Minute, 20 * time.Minute, 40 * time.Minute, 80 * time.Minute,
		160 * time.Minute, 320 * time.Minute, 640 * time.Minute, 1280 * time.Minute, 24 * time.Hour}
	if !slices.Equal(gaps, want) {
		t.Errorf("gaps %v", gaps)
	}
}

// A tailnet with MagicDNS on and a certificate domain for the node serves HTTPS, which is
// what tsnet's ListenTLS checks, with or without the "https" capability: nothing is asked.
func TestHTTPSServedWithoutTheCapability(t *testing.T) {
	n, asks, _ := httpsNode(t, func() (*tailcfg.QueryFeatureResponse, error) {
		return &tailcfg.QueryFeatureResponse{URL: consentURL}, nil
	})
	st := running(false, true)
	st.CertDomains = []string{"coach.tail1.ts.net"}
	n.noteHTTPS(st)
	if s := n.status(); asks.Load() != 0 || s.HTTPS != "" {
		t.Errorf("asked %d times; status %+v", asks.Load(), s)
	}
}

// asking reports whether n's ask for the HTTPS link is under way.
func asking(n *appNode) bool {
	n.mu.Lock()
	defer n.mu.Unlock()
	return n.httpsAsk
}

// A link Tailscale says nothing waits at (ShouldWait false) is shown, and publish doesn't
// wait at it, as `tailscale serve` doesn't.
func TestHTTPSLinkWithoutWaiting(t *testing.T) {
	n, _, p := httpsNode(t, func() (*tailcfg.QueryFeatureResponse, error) {
		return &tailcfg.QueryFeatureResponse{URL: consentURL}, nil
	})
	n.noteHTTPS(running(false, true))
	waitFor(t, func() bool { return n.status().HTTPS == httpsLink }, "the link")
	res := publishWait(n)
	var shown []string
	began := time.Now()
	waited := true
	waitHTTPS(p, res, func(url string, wait bool) { shown, waited = append(shown, url), wait })
	if took := time.Since(began); took > 500*time.Millisecond || len(shown) != 1 || waited || !res.node.HTTPSNoWait {
		t.Errorf("after %v, shown %q, %+v", took, shown, res.node)
	}
}

// A status read that fails doesn't end publish's wait for the sign-in before its deadline.
func TestPublishWaitsThroughFailedReads(t *testing.T) {
	shortWaits(t, 3*time.Second)
	n, _, _ := httpsNode(t, func() (*tailcfg.QueryFeatureResponse, error) { return &tailcfg.QueryFeatureResponse{}, nil })
	n.mu.Lock()
	n.backend, n.authURL = "NeedsLogin", "https://login.tailscale.com/a/abc"
	n.mu.Unlock()
	res := publishWait(n)
	began := time.Now()
	waitLogin(&paths{state: t.TempDir()}, res) // no connector answers there
	if took := time.Since(began); took < 2*time.Second || res.State != "needs-login" {
		t.Errorf("stopped after %v, state %s", took, res.State)
	}
}

// A node that logs in again, perhaps to another tailnet, drops the last answer and asks
// again at once, as a new node would.
func TestHTTPSAsksAgainAfterANewLogin(t *testing.T) {
	var answers atomic.Int32
	n, asks, _ := httpsNode(t, func() (*tailcfg.QueryFeatureResponse, error) {
		if answers.Add(1) == 1 {
			return &tailcfg.QueryFeatureResponse{URL: consentURL, ShouldWait: true}, nil
		}
		return nil, errors.New("this member can't turn HTTPS on")
	})
	n.mu.Lock()
	n.selfID = "nOld"
	n.mu.Unlock()
	st := running(false, true)
	st.Self.ID = "nOld"
	n.noteHTTPS(st)
	waitFor(t, func() bool { return n.status().HTTPS == httpsLink }, "the link")
	n.mu.Lock()
	n.httpsGap, n.selfID = time.Hour, "nOld"
	n.mu.Unlock()

	st.Self.ID = "nNew"
	n.noteHTTPS(st)
	waitFor(t, func() bool { return asks.Load() == 2 && !asking(n) }, "the ask for the new node")
	n.mu.Lock()
	defer n.mu.Unlock()
	if n.https != httpsOff || n.httpsURL != "" || n.httpsGap != httpsRetry {
		t.Errorf("after the new login: %s %q, next ask in %v", n.https, n.httpsURL, n.httpsGap)
	}
}

// The node notes what HTTPS waits for before it shows itself running, so no status read
// shows a running node without it: when the node's state becomes Running, which it logs
// while it holds n.mu, the ask is already under way.
func TestHTTPSNotedBeforeRunning(t *testing.T) {
	n, _, _ := httpsNode(t, func() (*tailcfg.QueryFeatureResponse, error) {
		return &tailcfg.QueryFeatureResponse{URL: consentURL}, nil
	})
	n.mu.Lock()
	n.backend = "Starting"
	https := "unlogged"
	n.logf = func(format string, args ...any) { // called with n.mu held
		if fmt.Sprintf(format, args...) == "node state Running" {
			https = n.https
		}
	}
	n.mu.Unlock()
	n.noteStatus(running(false, true))
	n.mu.Lock()
	defer n.mu.Unlock()
	if https != httpsAsking && https != httpsLink {
		t.Errorf("HTTPS when the node showed itself running: %q", https)
	}
}

// status gives a node that needs its login the account to sign in with, and one that
// needs approval the steps on the Machines page, in the phone's words.
func TestStatusSaysHowToSignInAndApprove(t *testing.T) {
	t.Setenv("HOME", t.TempDir())
	state, err := os.MkdirTemp("", "ol") // short, for the socket
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { os.RemoveAll(state) })
	p := &paths{config: filepath.Join(t.TempDir(), "config.json"), state: state}
	notes, coach := App{Name: "Notes", Slug: "notes", Port: 4318}, App{Name: "Coach", Slug: "coach", Port: 4317}
	if err := (&Config{Apps: []App{notes, coach}}).Save(p.config); err != nil {
		t.Fatal(err)
	}
	ln, err := listenControl(socketPath(state))
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	reply := controlReply{OK: true, Apps: []NodeStatus{
		{appInfo: appInfo{Name: "Notes", Slug: "notes", Port: 4318}, State: "needs-login", LoginURL: "https://login.tailscale.com/a/x"},
		{appInfo: appInfo{Name: "Coach", Slug: "coach", Port: 4317}, State: "needs-approval"},
	}}
	serveEach(ln, func(conn net.Conn) {
		if json.NewDecoder(conn).Decode(&controlRequest{}) == nil {
			json.NewEncoder(conn).Encode(reply)
		}
	})
	out := statusOutput(t, p)
	for _, want := range []string{
		"\nLOGIN NEEDED for Notes: open this link and sign in to Tailscale with the account you'll use in Ovenlight on your phone\n  https://login.tailscale.com/a/x\n",
		"\nAPPROVAL NEEDED for Coach: your Tailscale network asks you to approve each new device once. On the Machines page, find coach, open its three-dot menu and choose Approve: https://console.tailscale.com/admin/machines\n",
	} {
		if !strings.Contains(out, want) {
			t.Errorf("status:\n%s\nwant %q", out, want)
		}
	}
}

// No MCP answer carries a node's login link: not publish's, status's or doctor's, nor any
// other text an answer quotes, such as an app's output. The publish tool opens it in the
// person's browser, or says so where none opens, and ovenlight status in a terminal
// still shows it.
func TestMCPNeverGivesTheLoginLink(t *testing.T) {
	d, _ := testDaemon(t)
	addApp(d, App{Name: "Notes", Slug: "notes", Port: 4318})
	if err := d.cfg.Save(d.configPath); err != nil {
		t.Fatal(err)
	}
	const login = "https://login.tailscale.com/a/c2fakelink"
	n := d.nodes["notes"]
	n.mu.Lock()
	n.tags, n.backend, n.authURL, n.dnsName = nil, "NeedsLogin", login, ""
	n.mu.Unlock()
	coach := d.nodes["coach"] // with no name either, doctor's certificate check reads no certificate
	coach.mu.Lock()
	coach.dnsName = ""
	coach.mu.Unlock()
	p := &paths{config: d.configPath, state: serveCLI(t, d)}
	opened := personAtBrowser(t, nil)
	if err := os.MkdirAll(filepath.Dir(appLogPath(p.state, "notes")), 0o700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(appLogPath(p.state, "notes"), []byte("GET /?next="+login+"\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	for _, tc := range []struct{ call, shows string }{
		{`{"name": "publish", "arguments": {"name": "Notes", "slug": "notes"}}`, "A sign-in page was sent to the person's browser on this computer."},
		{`{"name": "status"}`, "needs-login"},
		{`{"name": "doctor"}`, "The login link isn't shown here: run ovenlight status in a terminal on this computer, then open its link"},
		{`{"name": "logs", "arguments": {"slug": "notes"}}`, "GET /?next="},
	} {
		res, rerr := handleMCP(rpcMessage{Method: "tools/call", Params: json.RawMessage(tc.call)}, p)
		out, err := json.Marshal(res)
		if rerr != nil || err != nil || strings.Contains(string(out), login) || !strings.Contains(string(out), tc.shows) {
			t.Errorf("%s: %v, %v:\n%s", tc.call, rerr, err, out)
		}
	}
	t.Setenv("SSH_CONNECTION", "192.0.2.1 50000 192.0.2.2 22") // no browser opens over SSH
	res, rerr := handleMCP(rpcMessage{Method: "tools/call", Params: json.RawMessage(`{"name": "publish", "arguments": {"name": "Notes", "slug": "notes"}}`)}, p)
	if out, err := json.Marshal(res); rerr != nil || err != nil || strings.Contains(string(out), login) || !strings.Contains(string(out), "No browser could open here.") {
		t.Errorf("publish over SSH: %v, %v:\n%s", rerr, err, out)
	}
	if !slices.Equal(*opened, []string{login}) {
		t.Errorf("opened %q", *opened)
	}
	if out := statusOutput(t, p); !strings.Contains(out, "\n  "+login+"\n") {
		t.Errorf("status in a terminal:\n%s", out)
	}
}

// Run with no person watching, as an agent's shell runs it, publish leaves a new app's
// login link out of what it prints: it opens the link in the browser and says so, or,
// where no browser opens, as over SSH, says to run ovenlight status for it. At a
// terminal it prints the link, opens it and waits for the sign-in, as before.
func TestPublishPrintsTheLoginLinkOnlyAtATerminal(t *testing.T) {
	d, _ := testDaemon(t)
	addApp(d, App{Name: "Notes", Slug: "notes", Port: 4318})
	if err := d.cfg.Save(d.configPath); err != nil {
		t.Fatal(err)
	}
	const login = "https://login.tailscale.com/a/c2clilink"
	n := d.nodes["notes"]
	n.mu.Lock()
	n.tags, n.backend, n.authURL = nil, "NeedsLogin", login
	n.mu.Unlock()
	p := &paths{config: d.configPath, state: serveCLI(t, d)}
	shortWaits(t, 20*time.Second)
	publish := func() string {
		t.Helper()
		out, _, _ := captureOutput(t, func() error { // it fails its checks, with nothing on port 4318
			return cmdPublish([]string{"--config", p.config, "--state", p.state, "--slug", "notes"})
		})
		return out
	}

	opened := personAtBrowser(t, nil)
	ownerWatching = func() bool { return false }
	if out := publish(); strings.Contains(out, login) || !strings.Contains(out, "\n"+signInNote(true)+"\n") || !slices.Equal(*opened, []string{login}) {
		t.Errorf("with no person watching, opened %q:\n%s", *opened, out)
	}
	t.Setenv("SSH_CONNECTION", "192.0.2.1 50000 192.0.2.2 22") // no browser opens over SSH
	if out := publish(); strings.Contains(out, login) || !strings.Contains(out, "\n"+signInNote(false)+"\n") || len(*opened) != 1 {
		t.Errorf("over SSH with no person watching, opened %q:\n%s", *opened, out)
	}
	t.Setenv("SSH_CONNECTION", "")

	opened = personAtBrowser(t, func(string) { // the person signs in on the page that opened
		n.mu.Lock()
		n.backend, n.authURL, n.serving = "Running", "", true
		n.mu.Unlock()
	})
	if out := publish(); !strings.Contains(out, "\n"+signInLine+"\n  "+login+"\nWaiting for you to sign in...\n") || !slices.Equal(*opened, []string{login}) {
		t.Errorf("at a terminal, opened %q:\n%s", *opened, out)
	}
}

// The sign-in step for a node with no login link yet, held byte for byte.
func TestSignInNotReadyNoteWords(t *testing.T) {
	const want = "The sign-in link isn't ready yet, and no sign-in page has opened. Tell the person to wait a minute, then run ovenlight status in a terminal on this computer, open the sign-in link it shows and sign in with the Tailscale account they'll use in Ovenlight on their phone. If it shows no link yet, they run it again a minute later."
	if signInNotReadyNote != want {
		t.Errorf("signInNotReadyNote = %q", signInNotReadyNote)
	}
}

// With no person watching, publish gives a new app's node that needs its login a sign-in
// step before the phone step, in the CLI's output and in the publish tool's note: with no
// link yet, it says the link isn't ready and opens nothing; with a link, it opens it and
// says so. A node that can't get a login has its finding instead of both steps, and a
// shareable app, which logs in again with reshareCommand, has neither: publishing one
// here makes its node shareable first, so that case reads signInStep, which both call, and
// the tool's addressNote. A person at a terminal with no link yet gets no sign-in step
// addressed to an agent, only the line to run ovenlight status in a moment.
func TestPublishSignInStepBeforeTheLink(t *testing.T) {
	const login = "https://login.tailscale.com/a/c2nolink"
	t.Setenv("HOME", t.TempDir())
	forms := []string{signInNotReadyNote, signInNote(true), signInNote(false)}
	for _, tc := range []struct {
		name               string
		link               string
		noServer, watching bool
		want               string // the sign-in step, or "" for none
	}{
		{"no link", "", false, false, signInNotReadyNote},
		{"a link", login, false, false, signInNote(true)},
		{"no login server", "", true, false, ""},
		{"no link, a person at a terminal", "", false, true, ""},
	} {
		for _, tool := range []bool{false, true} {
			if tool && tc.watching { // the publish tool has no terminal
				continue
			}
			opened := personAtBrowser(t, nil)
			ownerWatching = func() bool { return tc.watching }
			d, _ := testDaemon(t)
			if err := d.cfg.Save(d.configPath); err != nil { // saved without Notes, so publish adds it as a new app
				t.Fatal(err)
			}
			addApp(d, App{Name: "Notes", Slug: "notes", Port: 4318})
			n := d.nodes["notes"]
			n.mu.Lock()
			n.tags, n.backend, n.authURL = nil, "NeedsLogin", tc.link
			if tc.noServer {
				n.noLinkAt = time.Now().Add(-loginLinkWait - time.Second)
			}
			n.mu.Unlock()
			p := &paths{config: d.configPath, state: serveCLI(t, d)}

			var out string
			var problems []Check
			if tool {
				got, err := callTool("publish", json.RawMessage(`{"port": 4318, "name": "Notes", "slug": "notes"}`), p)
				if err != nil {
					t.Fatalf("%s, publish tool: %v", tc.name, err)
				}
				res := got.(*publishResult)
				out, problems = res.Note, res.Problems
			} else { // it fails its checks, with nothing on port 4318
				out, _, _ = captureOutput(t, func() error {
					return cmdPublish([]string{"--config", p.config, "--state", p.state, "--slug", "notes", "--name", "Notes", "--port", "4318"})
				})
			}
			where := map[bool]string{false: "CLI", true: "publish tool"}[tool]
			sep := map[bool]string{false: "\n", true: " "}[tool]
			for _, form := range forms {
				if form != tc.want && strings.Contains(out, form) {
					t.Errorf("%s, %s: a sign-in step it shouldn't give:\n%s", tc.name, where, out)
				}
			}
			if tc.want != "" && !strings.Contains(out, tc.want+sep+phoneStepNote) {
				t.Errorf("%s, %s: no sign-in step, then the phone step:\n%s", tc.name, where, out)
			}
			if tc.want == "" && strings.Contains(out, phoneStepNote) {
				t.Errorf("%s, %s: the phone step with no sign-in step before it:\n%s", tc.name, where, out)
			}
			if wantOpened := map[bool]int{false: 0, true: 1}[tc.link != ""]; len(*opened) != wantOpened || strings.Contains(out, login) {
				t.Errorf("%s, %s: opened %q:\n%s", tc.name, where, *opened, out)
			}
			if tc.noServer && !strings.Contains(out+fmt.Sprint(problems), "can't reach Tailscale's login server") {
				t.Errorf("%s, %s: no finding:\n%s %+v", tc.name, where, out, problems)
			}
			if tc.watching && !strings.Contains(out, "\nThe node is still starting; run `ovenlight status` in a moment.\n") {
				t.Errorf("%s, %s: not the line for a person:\n%s", tc.name, where, out)
			}
		}
	}

	opened := personAtBrowser(t, nil)
	n := nodeIn(t, App{Name: "Notes", Slug: "notes", Port: 4318, Shareable: true}, devOptions{})
	for _, link := range []string{"", login} {
		n.mu.Lock()
		n.backend, n.authURL = "NeedsLogin", link
		n.mu.Unlock()
		res := publishWait(n)
		res.Daemon, res.LoginURL = true, link
		if step := res.signInStep(&paths{}); step != "" || len(*opened) != 0 {
			t.Errorf("shareable, link %q: opened %q, step %q", link, *opened, step)
		}
		if note := addressNote(res, &paths{}); note != "" {
			t.Errorf("shareable, link %q: note %q", link, note)
		}
	}
}

// loginLinkDaemon is a test daemon whose Notes node waits for its first login, with
// login as its link, which the node's last error quotes too, and the paths that reach it.
// Doctor's exit status is left to the checks.
func loginLinkDaemon(t *testing.T, login string) *paths {
	t.Helper()
	d, _ := testDaemon(t)
	addApp(d, App{Name: "Notes", Slug: "notes", Port: 4318})
	if err := d.cfg.Save(d.configPath); err != nil {
		t.Fatal(err)
	}
	n := d.nodes["notes"]
	n.mu.Lock()
	n.tags, n.backend, n.authURL, n.dnsName, n.lastErr = nil, "NeedsLogin", login, "", "waiting for "+login
	n.mu.Unlock()
	coach := d.nodes["coach"] // with no names, doctor's certificate check reads no certificate
	coach.mu.Lock()
	coach.dnsName = ""
	coach.mu.Unlock()
	was := exit
	t.Cleanup(func() { exit = was })
	exit = func(int) {}
	return &paths{config: d.configPath, state: serveCLI(t, d)}
}

// No --json output carries a node's login link, in a terminal or not: status --json keeps
// the app's needs-login state without its loginURL, doctor --json's login finding points
// to ovenlight status with no url, and no other field or sentence quotes the link. check
// --json has no login finding yet: it runs here so the rule holds for it if it gains one.
func TestJSONNeverGivesTheLoginLink(t *testing.T) {
	const login = "https://login.tailscale.com/a/c2jsonlink"
	p := loginLinkDaemon(t, login)
	for _, watching := range []bool{false, true} {
		was := ownerWatching
		ownerWatching = func() bool { return watching }
		for _, cmd := range []struct {
			name string
			run  func([]string) error
			args []string
		}{{"status", cmdStatus, nil}, {"doctor", cmdDoctor, nil}, {"check", cmdCheck, []string{"notes"}}} {
			out, _, err := captureOutput(t, func() error {
				return cmd.run(append([]string{"--config", p.config, "--state", p.state, "--json"}, cmd.args...))
			})
			var v struct {
				Apps   []map[string]any `json:"apps"`
				Checks []Check          `json:"checks"`
			}
			if err != nil || json.Unmarshal([]byte(out), &v) != nil || strings.Contains(out, login) {
				t.Errorf("%s --json, a terminal %t: %v\n%s", cmd.name, watching, err, out)
				continue
			}
			switch cmd.name {
			case "status":
				if i := slices.IndexFunc(v.Apps, func(a map[string]any) bool { return a["slug"] == "notes" }); i < 0 || v.Apps[i]["state"] != "needs-login" || v.Apps[i]["loginURL"] != nil {
					t.Errorf("status --json, a terminal %t:\n%s", watching, out)
				}
			case "doctor":
				if i := slices.IndexFunc(v.Checks, func(c Check) bool { return c.ID == "node-login" && c.App == "notes" }); i < 0 || v.Checks[i].Fix != loginLinkHiddenFix || v.Checks[i].URL != "" {
					t.Errorf("doctor --json, a terminal %t:\n%s", watching, out)
				}
			}
		}
		ownerWatching = was
	}
}

// Plain status and plain doctor still show the login link, in a terminal or not.
func TestPlainStatusAndDoctorGiveTheLoginLink(t *testing.T) {
	const login = "https://login.tailscale.com/a/c2plainlink"
	p := loginLinkDaemon(t, login)
	for _, watching := range []bool{false, true} {
		was := ownerWatching
		ownerWatching = func() bool { return watching }
		if out := statusOutput(t, p); !strings.Contains(out, "\n  "+login+"\n") {
			t.Errorf("status, a terminal %t:\n%s", watching, out)
		}
		out, _, err := captureOutput(t, func() error { return cmdDoctor([]string{"--config", p.config, "--state", p.state}) })
		if err != nil || !strings.Contains(out, "Open "+login+" and sign in with your Tailscale account") {
			t.Errorf("doctor, a terminal %t: %v\n%s", watching, err, out)
		}
		ownerWatching = was
	}
}
