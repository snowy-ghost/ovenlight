//go:build unix

// These run the welcome app as the connector's copy, with the test supervisor, whose tests
// are Unix's (supervise_test.go).

package main

import (
	"fmt"
	"strings"
	"testing"
	"time"
)

// welcomeLogin stands in for the welcome app's node's login link.
const welcomeLogin = "https://login.tailscale.com/a/welcome"

// welcomeDaemon is a test daemon that runs apps' commands, with its config saved without
// the welcome app, so welcome publishes it as new and the daemon runs it, this test binary
// as the welcome app (see TestMain). The daemon's node for it is up and waiting for its
// first login, as a new node is once reload starts it. Standard input is a terminal when
// atTerminal is set; tests say whether a person watches.
func welcomeDaemon(t *testing.T, atTerminal bool) (*appNode, *paths) {
	t.Helper()
	t.Setenv("HOME", t.TempDir()) // publish checks the command with the login shell, which reads no profile of the developer's
	d, _ := testDaemon(t)
	d.procs, _ = testSupervisors(t, quick)
	if err := d.cfg.Save(d.configPath); err != nil {
		t.Fatal(err)
	}
	addApp(d, App{Name: welcomeName, Slug: welcomeSlug})
	n := d.nodes[welcomeSlug]
	n.mu.Lock()
	n.tags, n.backend, n.authURL = nil, "NeedsLogin", welcomeLogin
	n.mu.Unlock()
	wasTerminal := fromTerminal
	t.Cleanup(func() { fromTerminal = wasTerminal })
	fromTerminal = func() bool { return atTerminal }
	return n, &paths{config: d.configPath, state: serveCLI(t, d)}
}

// welcome runs ovenlight welcome against p, giving what it printed.
func welcome(t *testing.T, p *paths) (out, stderr string, err error) {
	t.Helper()
	return captureOutput(t, func() error { return cmdWelcome([]string{"--config", p.config, "--state", p.state}) })
}

// At a terminal, welcome on a node that needs a login prints the login link and opens it
// once, waits for the sign-in, then says the app is serving, with welcome's own line on
// removing it last.
func TestWelcomeWaitsForTheLogin(t *testing.T) {
	n, p := welcomeDaemon(t, true)
	// The person signs in on the page that opened; one who never does ends the test.
	shortWaits(t, 20*time.Second)
	opened := personAtBrowser(t, func(string) {
		n.mu.Lock()
		n.backend, n.authURL, n.serving = "Running", "", true
		n.mu.Unlock()
	})
	out, stderr, err := welcome(t, p)
	if err != nil || len(*opened) != 1 || (*opened)[0] != welcomeLogin || strings.Count(out, welcomeLogin) != 1 {
		t.Fatalf("welcome: %v, opened %q\n%s%s", err, *opened, out, stderr)
	}
	remove := fmt.Sprintf(welcomeRemoveLine, ovenlightCommand()+pathFlags(p), welcomeSlug, welcomeSlug)
	at := -1
	for _, line := range []string{`Published Welcome as "ovenlight-welcome"`,
		"\nLog this app's node in to your tailnet (one time):\n  " + welcomeLogin + "\nWaiting for you to sign in...\n",
		"\nServing at https://ovenlight-welcome.tail1.ts.net/\n", remove} {
		i := strings.Index(out, line)
		if i <= at {
			t.Errorf("%q isn't after what comes before it:\n%s", line, out)
		}
		at = max(at, i)
	}
	if !strings.HasSuffix(out, remove) {
		t.Errorf("the line on removing it isn't last:\n%s", out)
	}
}

// Not at a terminal, as a coding agent runs it, welcome prints the login link and returns,
// as before publish waited for a person: nothing waits or opens, and the line on removing
// it follows the link.
func TestWelcomeWithoutATerminalWaitsForNoOne(t *testing.T) {
	_, p := welcomeDaemon(t, false)
	shortWaits(t, 30*time.Second) // a wait for the owner would show in took
	opened := personAtBrowser(t, nil)
	ownerWatching = func() bool { return false }
	began := time.Now()
	out, stderr, err := welcome(t, p)
	took := time.Since(began)
	end := "\nLog this app's node in to your tailnet (one time):\n  " + welcomeLogin + "\n" +
		fmt.Sprintf(welcomeRemoveLine, ovenlightCommand()+pathFlags(p), welcomeSlug, welcomeSlug)
	if err != nil || took > 15*time.Second || len(*opened) != 0 || !strings.HasSuffix(out, end) || strings.Count(out, welcomeLogin) != 1 || strings.Contains(out, "Waiting") {
		t.Errorf("welcome: %v after %v, opened %q\n%s%s", err, took, *opened, out, stderr)
	}
}
