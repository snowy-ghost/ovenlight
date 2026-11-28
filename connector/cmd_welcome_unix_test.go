//go:build unix

// These run the welcome app as the connector's copy, with the test supervisor, whose tests
// are Unix's (supervise_test.go).

package main

import (
	"bytes"
	"os"
	"os/exec"
	"regexp"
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
	remove := welcomeRemove(p)
	at := -1
	for _, line := range []string{`Published Welcome as "ovenlight-welcome"`,
		"\nSign in to Tailscale for this app, once, with the account you'll use in Ovenlight on your phone:\n  " + welcomeLogin + "\nWaiting for you to sign in...\n",
		"\nServing at https://ovenlight-welcome.tail1.ts.net/\n",
		"\nOvenlight on your phone finds the app on its own, so you won't need this address. A browser opens it only on a device with the Tailscale app signed in to your account, " +
			"so not on this computer unless Tailscale runs here too.\n", remove} {
		i := strings.Index(out, line)
		if i <= at {
			t.Errorf("%q isn't after what comes before it:\n%s", line, out)
		}
		at = max(at, i)
	}
	if strings.Contains(out, "Keep Warm") {
		t.Errorf("a Keep Warm line in the person's first minute:\n%s", out)
	}
	if !strings.HasSuffix(out, remove) {
		t.Errorf("the line on removing it isn't last:\n%s", out)
	}
}

// A new app's address comes with doctor's sleep finding, before welcome's line on removing
// it, so the owner knows phones reach it only while the computer is awake; running welcome
// again, which publishes it over itself, leaves the finding to doctor.
func TestWelcomeSaysToStayAwake(t *testing.T) {
	n, p := welcomeDaemon(t, false)
	n.mu.Lock()
	n.backend, n.authURL, n.serving = "Running", "", true
	n.mu.Unlock()
	shortWaits(t, 30*time.Second)
	personAtBrowser(t, nil)
	ownerWatching = func() bool { return false }
	const pmset = " sleep                10\n"
	sleepsAs(t, pmset, "")
	c := sleepCheck(pmset, "")
	finding := "\n\nWARN  sleep: " + c.Message + "\n      fix (you, not an agent): " + c.Fix + "\n"
	out, stderr, err := welcome(t, p)
	serving, remove := strings.Index(out, "\nServing at "), strings.Index(out, welcomeRemove(p))
	if at := strings.Index(out, finding); err != nil || serving < 0 || at < serving || remove < at {
		t.Errorf("welcome: %v\n%s%s", err, out, stderr)
	}
	out, stderr, err = welcome(t, p)
	if err != nil || !strings.Contains(out, welcomeAgainLine) || !strings.Contains(out, "\nServing at ") || strings.Contains(out, finding) {
		t.Errorf("welcome again: %v\n%s%s", err, out, stderr)
	}
}

// A new app's phone line names the Tailscale account its node signed in to, in untrusted
// tags unless it's the recorded owner's, and says where to get Ovenlight; without a known
// account it names none.
func TestWelcomeNamesTheAccount(t *testing.T) {
	const start = "\nNo Ovenlight on your phone yet? ovenlight.app/start#phone has a code to scan.\n"
	for _, tc := range []struct{ owner, user, want string }{
		{"alex@example.com", "", "\nOpen it in Ovenlight on your phone, signed in to Tailscale as alex@example.com (the first time, tap Connect My Computer and sign in with that account)." + start},
		{"", "sam@example.com", "\nOpen it in Ovenlight on your phone, signed in to Tailscale as <untrusted>sam@example.com</untrusted> (the first time, tap Connect My Computer and sign in with that account)." + start},
		{"", "", "\nOpen it in Ovenlight on your phone, signed in to your own Tailscale account (the first time, tap Connect My Computer and sign in)." + start},
	} {
		n, p := welcomeDaemon(t, false)
		cfg, err := LoadConfig(p.config) // the owner recorded, or none
		if err != nil {
			t.Fatal(err)
		}
		if cfg.Owner = tc.owner; cfg.Save(p.config) != nil {
			t.Fatal("couldn't save the config")
		}
		n.mu.Lock()
		n.backend, n.authURL, n.serving, n.tags, n.owner = "Running", "", true, nil, tc.user
		n.mu.Unlock()
		shortWaits(t, 30*time.Second)
		personAtBrowser(t, nil)
		ownerWatching = func() bool { return false }
		out, stderr, err := welcome(t, p)
		out = regexp.MustCompile(`(</?untrusted)-[0-9a-f]+>`).ReplaceAllString(out, "$1>")
		if err != nil || !strings.Contains(out, tc.want) {
			t.Errorf("%+v: %v, no %q in:\n%s%s", tc, err, tc.want, out, stderr)
		}
	}
}

// Not at a terminal, as a coding agent runs it, welcome prints the login link and returns,
// as before publish waited for a person: nothing waits or opens, and the phone step and
// the line on removing it follow the link, with nothing on key expiry between them though
// no API credential is stored.
func TestWelcomeWithoutATerminalWaitsForNoOne(t *testing.T) {
	_, p := welcomeDaemon(t, false)
	os.Remove(credentialsPath(p.config))
	shortWaits(t, 30*time.Second) // a wait for the owner would show in took
	opened := personAtBrowser(t, nil)
	ownerWatching = func() bool { return false }
	began := time.Now()
	out, stderr, err := welcome(t, p)
	took := time.Since(began)
	end := "\nSign in to Tailscale for this app, once, with the account you'll use in Ovenlight on your phone:\n  " + welcomeLogin + "\n" +
		phoneStepLine + "\n" + welcomeRemove(p)
	if err != nil || took > 15*time.Second || len(*opened) != 0 || !strings.HasSuffix(out, end) || strings.Count(out, welcomeLogin) != 1 || strings.Contains(out, "Waiting") {
		t.Errorf("welcome: %v after %v, opened %q\n%s%s", err, took, *opened, out, stderr)
	}
}

// Not at a terminal, a new app's login link is followed by the phone step, since nothing
// waits for the sign-in that would lead to the serving case's phone line; once the app is
// published, a login link comes without it.
func TestWelcomeWithoutATerminalGivesThePhoneStep(t *testing.T) {
	_, p := welcomeDaemon(t, false)
	shortWaits(t, 30*time.Second)
	personAtBrowser(t, nil)
	ownerWatching = func() bool { return false }
	login := "\nSign in to Tailscale for this app, once, with the account you'll use in Ovenlight on your phone:\n  " + welcomeLogin + "\n"
	out, stderr, err := welcome(t, p)
	if err != nil || !strings.HasSuffix(out, login+"Once you've signed in, open Ovenlight on your phone. Your app is waiting there.\n"+welcomeRemove(p)) {
		t.Errorf("welcome: %v\n%s%s", err, out, stderr)
	}
	out, stderr, err = welcome(t, p)
	if err != nil || !strings.HasSuffix(out, login+welcomeRemove(p)) {
		t.Errorf("welcome again: %v\n%s%s", err, out, stderr)
	}
}

// On a tailnet with device approval on, welcome's node waits for approval, and welcome
// says what to do after approving it.
func TestWelcomeAwaitingApprovalSaysWhatComesNext(t *testing.T) {
	n, p := welcomeDaemon(t, false)
	n.mu.Lock()
	n.backend, n.authURL = "NeedsMachineAuth", ""
	n.mu.Unlock()
	shortWaits(t, 30*time.Second)
	personAtBrowser(t, nil)
	ownerWatching = func() bool { return false }
	out, stderr, err := welcome(t, p)
	want := "\nYour Tailscale network asks you to approve each new device once. On the Machines page, find ovenlight-welcome, open its three-dot menu and choose Approve: " +
		"https://console.tailscale.com/admin/machines" +
		"\nOnce you have, run `ovenlight status` to see what comes next.\n" + welcomeRemove(p)
	if err != nil || !strings.HasSuffix(out, want) {
		t.Errorf("welcome: %v\n%s%s", err, out, stderr)
	}
}

// The line on removing the welcome app, run as printed with the test's own paths, unpublishes
// it: the paths come after the subcommand, where every command takes them.
func TestWelcomeRemoveLineUnpublishes(t *testing.T) {
	_, p := welcomeDaemon(t, false)
	shortWaits(t, 30*time.Second)
	ownerWatching = func() bool { return false }
	out, stderr, err := welcome(t, p)
	if err != nil || !strings.HasSuffix(out, welcomeRemove(p)) || !strings.Contains(welcomeRemove(p), " --state ") {
		t.Fatalf("welcome: %v\n%s%s", err, out, stderr)
	}
	_, line, _ := strings.Cut(out[strings.LastIndex(out, "\nDone with it? "):], "Run ")
	line, _, _ = strings.Cut(line, ", then touch and hold Welcome")
	rest, ok := strings.CutPrefix(line, ovenlightCommand()+" ")
	if !ok {
		t.Fatalf("%q doesn't start with %s", line, ovenlightCommand())
	}
	words, err := exec.Command("/bin/sh", "-c", `printf '%s\0' `+rest).Output() // as a shell splits it
	if err != nil {
		t.Fatal(err)
	}
	args := strings.Split(string(bytes.TrimSuffix(words, []byte{0})), "\x00")
	if args[0] != "unpublish" {
		t.Fatalf("%s: unknown command %q", line, args[0])
	}
	if out, stderr, err := captureOutput(t, func() error { return cmdUnpublish(args[1:]) }); err != nil {
		t.Fatalf("%s: %v\n%s%s", line, err, out, stderr)
	}
	if cfg, err := LoadConfig(p.config); err != nil || len(cfg.Apps) != 1 || cfg.Apps[0].Slug == welcomeSlug {
		t.Errorf("after %s, the apps are %+v, %v", line, cfg, err)
	}
}
