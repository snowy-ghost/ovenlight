package main

import (
	"bufio"
	"bytes"
	"errors"
	"fmt"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"os/exec"
	"path/filepath"
	"reflect"
	"runtime"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/snowy-ghost/ovenlight/connector/internal/tsapi"
	"github.com/snowy-ghost/ovenlight/connector/internal/tsapi/tsapitest"
)

// shareFixture is the test daemon serving the CLI, with its config saved where share reads
// it and the app node in the fake tailnet, so a token for it passes auth set's check. In
// a terminal or not, with input as given. steps records which setup steps ran; a step a
// test doesn't replace fails it.
func shareFixture(t *testing.T, terminal bool, input string) (*daemon, *tsapitest.Fake, string, *[]string) {
	t.Helper()
	d, f := testDaemon(t)
	f.Devices = []tsapi.Device{{ID: "3", NodeID: "ncoach", Name: "coach.tail1.ts.net", Hostname: "coach", Tags: []string{"tag:ovenlight-app-coach"}, Authorized: true}}
	sharePort(t, d, freePort(t)) // share asks the app before it makes an invite
	state := serveCLI(t, d)
	wasTerminal, wasSteps, wasStdin := fromTerminal, shareSteps, os.Stdin
	t.Cleanup(func() { fromTerminal, shareSteps, os.Stdin = wasTerminal, wasSteps, wasStdin })
	fromTerminal = func() bool { return terminal }
	r, w, err := os.Pipe()
	if err != nil {
		t.Fatal(err)
	}
	w.WriteString(input)
	w.Close()
	os.Stdin = r
	t.Cleanup(func() { r.Close() })
	steps := &[]string{}
	shareSteps.token = func(*paths, func([]tsapi.Device) error) error {
		t.Error("asked for a token")
		return errors.New("no token step here")
	}
	shareSteps.shareable = func(*paths, string, string, string) error {
		t.Error("made the app shareable")
		return errors.New("no shareable step here")
	}
	return d, f, state, steps
}

// realToken is auth set's own step against the fake API.
func realToken(f *tsapitest.Fake, steps *[]string) func(*paths, func([]tsapi.Device) error) error {
	return func(p *paths, fits func([]tsapi.Device) error) error {
		*steps = append(*steps, "token")
		return storeToken(p, f.URL(), "Paste it here (it won't be shown): ", fits)
	}
}

// markShareable stands in for publish --shareable answered yes: the app is saved shareable.
func markShareable(d *daemon, steps *[]string) func(*paths, string, string, string) error {
	return func(p *paths, slug, _, _ string) error {
		*steps = append(*steps, "shareable")
		d.mu.Lock()
		d.cfg.Apps[0].Shareable = true
		d.mu.Unlock()
		return UpdateConfig(p.config, func(c *Config) error {
			app, _ := c.Find(slug)
			app.Shareable = true
			c.Upsert(app)
			return nil
		})
	}
}

// sharePort has the fixture's app on port.
func sharePort(t *testing.T, d *daemon, port int) {
	t.Helper()
	d.mu.Lock()
	d.cfg.Apps[0].Port = port
	d.mu.Unlock()
	if err := d.cfg.Save(d.configPath); err != nil {
		t.Fatal(err)
	}
}

func unshare(t *testing.T, d *daemon) {
	t.Helper()
	d.mu.Lock()
	d.cfg.Apps[0].Shareable = false
	d.mu.Unlock()
	if err := d.cfg.Save(d.configPath); err != nil {
		t.Fatal(err)
	}
}

func shareCLI(t *testing.T, d *daemon, state string, args ...string) (string, string, error) {
	t.Helper()
	return captureOutput(t, func() error {
		return cmdShare(append([]string{"coach", "--config", d.configPath, "--state", state}, args...))
	})
}

// The first share, with no token and an app that isn't shareable, asks who it's for, asks
// for the token and stores it as auth set does, makes the app shareable, then prints the
// invite and how to let guests' phones keep a copy. The token is in no output.
func TestShareSetsUpSharingFirst(t *testing.T) {
	d, f, state, steps := shareFixture(t, true, "Sam\n")
	os.Remove(credentialsPath(d.configPath))
	unshare(t, d)
	f.Devices[0].Tags = nil // not shareable yet
	// The token follows the name on standard input, as a person types one, then the other.
	r, w, _ := os.Pipe()
	w.WriteString("Sam\n" + f.Token + "\n")
	w.Close()
	os.Stdin = r
	shareSteps.token, shareSteps.shareable = realToken(f, steps), markShareable(d, steps)

	out, errOut, err := shareCLI(t, d, state)
	if err != nil {
		t.Fatalf("share: %v\n%s%s", err, out, errOut)
	}
	if strings.Join(*steps, ",") != "token,shareable" {
		t.Errorf("steps %v", *steps)
	}
	for _, want := range []string{"Who is the invite for? Type their name: ", "Sharing needs a Tailscale API access token", " You need to be an owner or admin of your Tailscale network.\n", "\nMake the token on this page:\n  " + consoleKeys + "\n",
		"\nThis link works like a key: send it only to the person it's for.\n  https://",
		"Saved the API access token", "Invite ", "can open Interview Coach",
		"\nKeep Warm: only your phone keeps a copy of Interview Coach for when this computer can't be reached. To let your guests keep one too:\n  ovenlight publish --slug coach --keep-warm everyone\n"} {
		if !strings.Contains(out, want) {
			t.Errorf("no %q in:\n%s", want, out)
		}
	}
	if strings.Index(out, "Saved the API") > strings.Index(out, "Invite ") {
		t.Errorf("the invite came before the setup:\n%s", out)
	}
	if strings.Contains(out+errOut, f.Token) {
		t.Error("the token is in the output")
	}
	if creds, err := tsapi.LoadCredentials(credentialsPath(d.configPath)); err != nil || creds.Token != f.Token {
		t.Errorf("stored: %v", err)
	}
	if len(f.Keys) != 1 {
		t.Errorf("%d keys minted", len(f.Keys))
	}
}

// Renaming the network breaks the guests' links, so only the very first setup, before there
// are any, says to do it first.
func TestFirstShareSaysToRenameTheNetworkBefore(t *testing.T) {
	for _, owner := range []string{"", "alex@example.com"} {
		d, _, state, _ := shareFixture(t, true, "")
		os.Remove(credentialsPath(d.configPath))
		unshare(t, d)
		if err := UpdateConfig(d.configPath, func(cfg *Config) error { cfg.Owner = owner; return nil }); err != nil {
			t.Fatal(err)
		}
		shareSteps.token = func(*paths, func([]tsapi.Device) error) error { return errNoSecret }
		out, _, err := shareCLI(t, d, state, "--to", "Sam")
		if !errors.Is(err, errNoSecret) || strings.Contains(out, "\nIf you plan to rename your Tailscale network, do it before you share: a new name breaks the links guests already have.\n") != (owner == "") {
			t.Errorf("owner %q: %v\n%s", owner, err, out)
		}
	}
}

// With a token stored, a share of an app that isn't shareable makes it shareable, asks for
// no token, and prints the invite.
func TestShareMakesTheAppShareable(t *testing.T) {
	d, f, state, steps := shareFixture(t, true, "")
	unshare(t, d)
	shareSteps.shareable = markShareable(d, steps)
	out, errOut, err := shareCLI(t, d, state, "--to", "Sam")
	if err != nil || strings.Join(*steps, ",") != "shareable" || !strings.Contains(out, "can open Interview Coach") || len(f.Keys) != 1 {
		t.Fatalf("share: %v, steps %v\n%s%s", err, *steps, out, errOut)
	}
	if strings.Contains(out, "Sharing needs") || strings.Contains(out, "Who is the invite for") || !strings.Contains(out, "\nKeep Warm: only your phone keeps a copy") {
		t.Errorf("asked for more than it needed, or no Keep Warm line:\n%s", out)
	}
}

// A shareable app with no token stored asks only for the token, and keeps the Keep Warm
// line every invite gets.
func TestShareStoresAMissingToken(t *testing.T) {
	d, f, state, steps := shareFixture(t, true, "")
	os.Remove(credentialsPath(d.configPath))
	r, w, _ := os.Pipe()
	w.WriteString(f.Token + "\n")
	w.Close()
	os.Stdin = r
	shareSteps.token = realToken(f, steps)
	out, errOut, err := shareCLI(t, d, state, "--to", "Sam")
	if err != nil || strings.Join(*steps, ",") != "token" || !strings.Contains(out, "can open Interview Coach") || len(f.Keys) != 1 {
		t.Fatalf("share: %v, steps %v\n%s%s", err, *steps, out, errOut)
	}
	if !strings.Contains(out, "Keep Warm: only your phone keeps a copy") || strings.Contains(out+errOut, f.Token) {
		t.Errorf("output:\n%s", out)
	}
}

// With sharing set up, share asks nothing and says nothing new: the invite first.
func TestShareSetUpAsksNothing(t *testing.T) {
	d, f, state, _ := shareFixture(t, true, "")
	sharePort(t, d, appServer(t, func(w http.ResponseWriter, r *http.Request) { http.NotFound(w, r) }).Port)
	out, errOut, err := shareCLI(t, d, state, "--to", "Sam")
	if err != nil || !strings.HasPrefix(out, "Invite ") || len(f.Keys) != 1 || !strings.Contains(out, "Keep Warm: only your phone keeps a copy") {
		t.Fatalf("share: %v\n%s%s", err, out, errOut)
	}
}

// A no at the policy change leaves the policy, the config and the tailnet's keys as they
// were, makes no invite and says so. A token stored a step earlier stays, and it says that.
func TestShareStopsAtNo(t *testing.T) {
	for _, pasted := range []bool{false, true} {
		d, f, state, steps := shareFixture(t, true, "no\n")
		f.Devices = nil // no node for coach that this state folder doesn't know
		addApp(d, App{Name: "Notes", Slug: "notes", Port: 4318})
		if err := d.cfg.Save(d.configPath); err != nil {
			t.Fatal(err)
		}
		if pasted {
			os.Remove(credentialsPath(d.configPath))
			shareSteps.token = func(p *paths, _ func([]tsapi.Device) error) error {
				*steps = append(*steps, "token")
				return tsapi.SaveCredentials(credentialsPath(p.config), f.TokenCredentials())
			}
		}
		// What publish --slug notes --shareable does, without its Keep Warm question.
		shareSteps.shareable = func(p *paths, slug, owner, label string) error {
			*steps = append(*steps, "shareable")
			return wasShareSteps.shareable(p, slug, owner, label)
		}
		policy := string(f.Policy)
		out, errOut, err := captureOutput(t, func() error {
			return cmdShare([]string{"notes", "--to", "Sam", "--config", d.configPath, "--state", state})
		})
		if err != nil || !strings.Contains(out, "Nothing changed.") || !strings.Contains(out, "No invite made.") {
			t.Fatalf("pasted %v: %v, steps %v\n%s%s", pasted, err, *steps, out, errOut)
		}
		if kept := strings.Contains(out, "The API access token you pasted stays stored"); kept != pasted {
			t.Errorf("pasted %v: says the token stays: %v\n%s", pasted, kept, out)
		}
		cfg, _ := LoadConfig(d.configPath)
		if app, _ := cfg.Find("notes"); app.Shareable || string(f.Policy) != policy || len(f.PolicyWrites) != 0 || len(f.Keys) != 0 {
			t.Errorf("pasted %v: shareable %v, policy writes %d, keys %d", pasted, app.Shareable, len(f.PolicyWrites), len(f.Keys))
		}
	}
}

// In a terminal, share and guests --move refuse someone who named themselves with the
// command to run again to confirm them, which goes ahead; guests marks them.
func TestSelfNamedInTheTerminal(t *testing.T) {
	d, _, state, _ := shareFixture(t, true, "")
	group, err := d.createGroupInvite("Family chat", "coach", "ovenlight")
	if err != nil {
		t.Fatal(err)
	}
	annie, err := d.createInvite(guestRef{To: "Annie"}, "coach", "terminal", false)
	if err != nil {
		t.Fatal(err)
	}
	groupLink, _ := parseInviteLink(group.Link)
	annieLink, _ := parseInviteLink(annie.Link)
	_, out := claimAs(t, d, Identity{Tagged: true, Tags: []string{guestTag}, DeviceID: "nMal", DeviceName: "mal-iphone"}, groupLink.Key, "Mom", d.cfg.Apps[0])
	mom := strings.TrimPrefix(out["userId"], "guest:")
	if code, out := claim(t, d, Identity{Tagged: true, Tags: []string{guestTag}, DeviceID: "nA", DeviceName: "annie-pixel"}, annieLink.Key); mom == "" || code != 200 {
		t.Fatalf("claims: %q, %d %v", mom, code, out)
	}
	flags := []string{"--config", d.configPath, "--state", state}

	_, _, err = shareCLI(t, d, state, "--person", mom)
	d.sh.mu.Lock()
	day := d.sh.st.SelfNamed[mom].At.Local().Format("2 Jan 2006")
	d.sh.mu.Unlock()
	rerun := "\nIf it's who you mean, run this:\n  " + terminalCommand("share", slices.Concat([]string{"coach"}, flags, []string{"--person", mom, "--confirm", mom}))
	if want := fmt.Sprintf("%q joined through %s on %s and typed their own name there. An invite for them makes whoever opens it that same person, with their data, in every app. To invite someone else, use --to with a name that tells them apart. Their person ID is %s", "Mom", `the group link "Family chat"`, day, mom) + rerun; err == nil || err.Error() != want {
		t.Errorf("share --person: %v", err)
	}
	if out, errOut, err := shareCLI(t, d, state, "--person", mom, "--confirm", mom); err != nil || !strings.Contains(out, "Invite ") {
		t.Errorf("share --confirm: %v\n%s%s", err, out, errOut)
	}

	args := slices.Concat([]string{"--move", "nA", "--person", mom}, flags)
	_, _, err = captureOutput(t, func() error { return cmdGuests(args) })
	rerun = "\nIf it's who you mean, run this:\n  " + terminalCommand("guests", slices.Concat(args, []string{"--confirm", mom}))
	if want := fmt.Sprintf("%q joined through %s on %s and typed their own name there. Moving this device onto them makes its user that same person, with their data, in every app. To move it to someone new instead, use --to with a name that tells them apart. Their person ID is %s", "Mom", `the group link "Family chat"`, day, mom) + rerun; err == nil || err.Error() != want {
		t.Errorf("guests --move: %v", err)
	}
	// A wrong --confirm, in either form, gives way to the one the refusal names.
	for _, wrong := range [][]string{{"--confirm", "nobody"}, {"--confirm=nobody"}} {
		_, _, err = captureOutput(t, func() error { return cmdGuests(slices.Concat(args, wrong)) })
		if err == nil || !strings.HasSuffix(err.Error(), rerun) || strings.Count(err.Error(), "--confirm") != 1 {
			t.Errorf("guests --move %v: %v", wrong, err)
		}
	}

	out2, _, err := captureOutput(t, func() error { return cmdGuests(flags) })
	marked := map[string]bool{}
	table, _, _ := strings.Cut(out2, "\n\n") // the guests, before the invites
	for _, line := range strings.Split(table, "\n") {
		for _, name := range []string{"Mom", "Annie"} {
			if strings.Contains(line, name) && strings.Contains(line, "coach") {
				marked[name] = strings.Contains(line, selfNamedMark)
			}
		}
	}
	if err != nil || !reflect.DeepEqual(marked, map[string]bool{"Mom": true, "Annie": false}) {
		t.Errorf("guests: %v %v\n%s", err, marked, out2)
	}

	if out, errOut, err := captureOutput(t, func() error { return cmdGuests(append(args, "--confirm", mom)) }); err != nil {
		t.Errorf("guests --move --confirm: %v\n%s%s", err, out, errOut)
	}
	if g := d.sh.guestFor("nA", "coach"); g == nil || g.Person != mom {
		t.Errorf("Annie's phone is %+v", g)
	}
}

// Asking for a token, share opens the Keys page for a person, once, before the prompt, and
// prints it either way. auth set only prints it.
func TestShareOpensTheKeysPage(t *testing.T) {
	for _, watching := range []bool{true, false} {
		d, f, state, steps := shareFixture(t, true, "")
		os.Remove(credentialsPath(d.configPath))
		personAtBrowser(t, func(link string) { *steps = append(*steps, link) })
		ownerWatching = func() bool { return watching }
		shareSteps.token = func(p *paths, _ func([]tsapi.Device) error) error {
			*steps = append(*steps, "token")
			return tsapi.SaveCredentials(credentialsPath(p.config), f.TokenCredentials())
		}
		out, errOut, err := shareCLI(t, d, state, "--to", "Sam")
		want := map[bool]string{true: consoleKeys + ",token", false: "token"}[watching]
		if err != nil || strings.Join(*steps, ",") != want || !strings.Contains(out, "\n  "+consoleKeys+"\n") {
			t.Errorf("watching %v: %v, steps %v\n%s%s", watching, err, *steps, out, errOut)
		}
		if !watching {
			continue
		}
		os.Remove(credentialsPath(d.configPath))
		r, w, _ := os.Pipe()
		w.WriteString(f.Token + "\n")
		w.Close()
		os.Stdin = r
		*steps = nil
		out, errOut, err = captureOutput(t, func() error {
			return cmdAuth([]string{"set", "--config", d.configPath, "--state", state, "--api-url", f.URL()})
		})
		if err != nil || len(*steps) != 0 {
			t.Errorf("auth set: %v, opened %v\n%s%s", err, *steps, out, errOut)
		}
	}
}

// Share's make-shareable step is publish's own, so it passes through waitForOwner. On a
// node that is signed in and serving, it waits for nothing, opens nothing and prints no
// login or HTTPS line, and the invite follows.
func TestShareMakeShareableWaitsForNoOne(t *testing.T) {
	d, f, state, _ := shareFixture(t, true, "yes\n")
	f.Devices = nil // no node for coach that this state folder doesn't know
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) { fmt.Fprint(w, "<!doctype html><title>Coach</title>") }))
	t.Cleanup(srv.Close)
	d.mu.Lock()
	d.cfg.Apps[0].Port = srv.Listener.Addr().(*net.TCPAddr).Port
	d.mu.Unlock()
	unshare(t, d)
	d.nodes["coach"].setServing(true, "")
	opened := personAtBrowser(t, nil)
	watched := 0
	ownerWatching = func() bool { watched++; return true }
	shortWaits(t, time.Minute) // a wait for the owner would show in took
	wasServe := httpsServeWait
	t.Cleanup(func() { httpsServeWait = wasServe })
	httpsServeWait = time.Minute
	var took time.Duration
	shareSteps.shareable = func(p *paths, slug, owner, label string) error {
		began := time.Now()
		defer func() { took = time.Since(began) }()
		return wasShareSteps.shareable(p, slug, owner, label)
	}
	out, errOut, err := shareCLI(t, d, state, "--to", "Sam")
	if err != nil || watched != 1 || len(*opened) != 0 || took > 20*time.Second || len(f.Keys) != 1 || !strings.Contains(out, "can open Interview Coach") {
		t.Fatalf("share: %v, asked whether a person watches %d times, opened %q, step took %v\n%s%s", err, watched, *opened, took, out, errOut)
	}
	for _, line := range []string{"Sign in to Tailscale for this app", "Waiting for", "Turn on HTTPS", "HTTPS isn't on", "Not signed in"} {
		if strings.Contains(out, line) {
			t.Errorf("printed %q:\n%s", line, out)
		}
	}
}

// freePort is a port nothing listens on.
func freePort(t *testing.T) int {
	t.Helper()
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	return ln.Addr().(*net.TCPAddr).Port
}

// An app that fails a check is saved and shareable, so the first share still makes its
// invite, with a warning, and says it couldn't check the files of one that doesn't answer.
func TestShareCarriesOnPastAFailedCheck(t *testing.T) {
	d, f, state, _ := shareFixture(t, true, "yes\n")
	f.Devices = nil // no node for coach that this state folder doesn't know
	unshare(t, d)
	d.nodes["coach"].setServing(true, "")
	shareSteps.shareable = wasShareSteps.shareable
	out, errOut, err := shareCLI(t, d, state, "--to", "Sam")
	if err != nil || len(f.Keys) != 1 || !strings.Contains(out, "can open Interview Coach") {
		t.Fatalf("%v, %d keys\n%s%s", err, len(f.Keys), out, errOut)
	}
	if !strings.Contains(out, "\nInterview Coach didn't answer, so its files weren't checked.\nWarning: Interview Coach fails a check above. Fix that before anyone opens the invite.\n\n") {
		t.Errorf("printed:\n%s", out)
	}
}

// Before any invite, share asks about an app that gives whoever opens it more than its
// pages, naming what it found, and anything but yes makes none.
func TestShareAsksAboutAnExposedApp(t *testing.T) {
	const ask = " Make the invite anyway? Type yes, or press Return for no: "
	secret := func(path, body string) http.HandlerFunc {
		return func(w http.ResponseWriter, r *http.Request) {
			switch r.URL.Path {
			case path:
				fmt.Fprint(w, body)
			case "/":
				fmt.Fprint(w, "<title>Coach</title>")
			default:
				http.NotFound(w, r)
			}
		}
	}
	env := secret("/.env", "SECRET=1\n")
	const envAsk = "Interview Coach shows its own files, .env included, to anyone who can open it." + ask
	for _, tc := range []struct {
		name, answer string
		serve        http.HandlerFunc
		wide         bool
		want         string // the question, none when ""
		invited      bool
	}{
		{"its .env, Return", "\n", env, false, envAsk, false},
		{"its .env, yes", "yes\n", env, false, envAsk, true},
		{"a debug page", "\n", secret("/console", "<title>Console // Werkzeug Debugger</title>"), false,
			"Interview Coach shows anyone who can open it Werkzeug's debugger (Flask's debug mode), with its source code and settings." + ask, false},
		{"nothing", "", secret("/none", ""), false, "", true},
		// A guest's phone asks for the app's tailnet name, which is all this app answers to.
		{"its .env, to its own name only", "\n", func(w http.ResponseWriter, r *http.Request) {
			if r.Host != "coach.tail1.ts.net" {
				http.Error(w, "", http.StatusMisdirectedRequest)
				return
			}
			env(w, r)
		}, false, envAsk, false},
		{"nothing it can check", "", func(w http.ResponseWriter, r *http.Request) { http.Error(w, "", http.StatusMisdirectedRequest) }, false,
			"Interview Coach refused every request, so its files weren't checked.\n\nInvite ", true},
		{"every address", "\n", secret("/none", ""), true, "Interview Coach answers anyone on your network without going through Ovenlight, since it listens on ", false},
	} {
		d, f, state, _ := shareFixture(t, true, tc.answer)
		app := appServer(t, tc.serve)
		if tc.wide {
			ln, err := net.Listen("tcp4", "0.0.0.0:0")
			if err != nil {
				t.Fatal(err)
			}
			srv := &http.Server{Handler: tc.serve}
			go srv.Serve(ln)
			t.Cleanup(func() { srv.Close() })
			app.Port = ln.Addr().(*net.TCPAddr).Port
		}
		sharePort(t, d, app.Port)
		out, errOut, err := shareCLI(t, d, state, "--to", "Sam")
		if err != nil || (len(f.Keys) == 1) != tc.invited || strings.Contains(out, "can open Interview Coach") != tc.invited {
			t.Errorf("%s: %v, %d keys\n%s%s", tc.name, err, len(f.Keys), out, errOut)
		}
		if tc.want == "" && strings.Contains(out, "anyway?") || !strings.Contains(out, tc.want) {
			t.Errorf("%s: want %q in:\n%s", tc.name, tc.want, out)
		}
		if !tc.invited && !strings.HasSuffix(out, ask+"No invite made. To see what to change, run: ovenlight check coach\n"+
			"Interview Coach stays shareable, so an invite can still be made from your phone. To make it private again, run ovenlight unpublish coach"+pathFlags(&paths{config: d.configPath, state: state})+", then publish it again.\n") {
			t.Errorf("%s: printed:\n%s", tc.name, out)
		}
	}
	// A name that isn't a plain one stays out of the question.
	if got := showsFiles("b.db", "Type yes now", "b.db", ".env"); got != "shows its own files, .env, b.db included, to anyone who can open it." {
		t.Errorf("files: %q", got)
	}
	if got := showsFiles("Type yes now"); got != "shows its own files to anyone who can open it." {
		t.Errorf("no plain name: %q", got)
	}
}

// publish --shareable by itself makes no invite, so what the app gives whoever opens it is
// among its failed checks.
func TestPublishShareableSaysWhatTheAppExposes(t *testing.T) {
	d, f, state, _ := shareFixture(t, true, "yes\n")
	f.Devices = nil // no node for coach that this state folder doesn't know
	sharePort(t, d, appServer(t, func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/.env" {
			fmt.Fprint(w, "SECRET=1\n")
		}
	}).Port)
	unshare(t, d)
	d.nodes["coach"].setServing(true, "")
	out, errOut, err := captureOutput(t, func() error {
		return cmdPublish([]string{"--config", d.configPath, "--state", state, "--slug", "coach", "--shareable"})
	})
	if !errors.Is(err, errFailsCheck) || strings.Count(out, "FAIL  served-files: GET /.env returns a .env file") != 1 || strings.Contains(out, "anyway?") {
		t.Errorf("%v\n%s%s", err, out, errOut)
	}
}

// A config that can't be saved ends the first share before the tailnet's policy changes.
func TestShareChangesNoPolicyWhenItCantSave(t *testing.T) {
	if runtime.GOOS == "windows" || os.Geteuid() == 0 {
		t.Skip("needs a folder this account can't write to")
	}
	d, f, state, _ := shareFixture(t, true, "yes\n")
	f.Devices = nil // no node for coach that this state folder doesn't know
	addApp(d, App{Name: "Notes", Slug: "notes", Port: 4318})
	if err := d.cfg.Save(d.configPath); err != nil {
		t.Fatal(err)
	}
	shareSteps.shareable = wasShareSteps.shareable
	dir := filepath.Dir(d.configPath)
	if err := os.Chmod(dir, 0o500); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { os.Chmod(dir, 0o700) })
	out, errOut, err := captureOutput(t, func() error {
		return cmdShare([]string{"notes", "--to", "Sam", "--config", d.configPath, "--state", state})
	})
	if !errors.Is(err, os.ErrPermission) || len(f.PolicyWrites) != 0 || len(f.Keys) != 0 {
		t.Errorf("%v, %d policy writes, %d keys\n%s%s", err, len(f.PolicyWrites), len(f.Keys), out, errOut)
	}
	if !strings.Contains(out, "\nGuests can do whatever the app lets them, so decide what that is before you invite anyone.\n") {
		t.Errorf("before any question, what a guest may do:\n%s", out)
	}
}

// wasShareSteps are the real steps, which shareFixture replaces.
var wasShareSteps = shareSteps

// A wrong token gets a plain error that doesn't quote it, and nothing is stored or changed.
func TestShareRefusesABadToken(t *testing.T) {
	const bad = "tskey-api-kWrong1-NOTTHETOKEN" // gitleaks:allow (a made-up test value)
	d, f, state, steps := shareFixture(t, true, bad+"\n")
	os.Remove(credentialsPath(d.configPath))
	unshare(t, d)
	shareSteps.token = realToken(f, steps)
	out, errOut, err := shareCLI(t, d, state, "--to", "Sam")
	if err == nil || err.Error() != "Not saved: Tailscale didn't accept that token. Copy the whole token, or make a new one, and run this again." || strings.Join(*steps, ",") != "token" {
		t.Fatalf("share: %v, steps %v", err, *steps)
	}
	if strings.Contains(out+errOut+err.Error(), "NOTTHETOKEN") {
		t.Error("the token is in the output")
	}
	if _, err := os.Stat(credentialsPath(d.configPath)); !errors.Is(err, os.ErrNotExist) || len(f.Keys) != 0 || len(f.PolicyWrites) != 0 {
		t.Errorf("stored or changed something: %v", err)
	}
}

// On a second computer the first share says that another one shares the app before it keeps
// the token. auth set still keeps it, since other commands use it.
func TestShareKeepsNoTokenOnASecondComputer(t *testing.T) {
	d, f, state, steps := shareFixture(t, true, "")
	f.Devices[0].Tags = nil // not shareable yet
	f.Devices = append(f.Devices, tsapi.Device{ID: "9", NodeID: "nOther", Name: "recipes.tail1.ts.net", Hostname: "recipes", Tags: []string{"tag:ovenlight-app-recipes"}, Authorized: true})
	unshare(t, d)
	shareSteps.token = realToken(f, steps)
	paste := func(what string) {
		os.Remove(credentialsPath(d.configPath))
		r, w, _ := os.Pipe()
		w.WriteString(what + "\n")
		w.Close()
		os.Stdin = r
	}
	paste(f.Token)
	_, _, err := shareCLI(t, d, state, "--to", "Sam")
	if err == nil || !strings.HasPrefix(err.Error(), "not saved: recipes.tail1.ts.net in your tailnet is a node for recipes ") || !strings.Contains(err.Error(), "one sharing connector per tailnet") {
		t.Errorf("share: %v", err)
	}
	if _, err := os.Stat(credentialsPath(d.configPath)); !errors.Is(err, os.ErrNotExist) || len(f.PolicyWrites) != 0 {
		t.Errorf("kept the token: %v", err)
	}
	set := func() error {
		_, _, err := captureOutput(t, func() error {
			return cmdAuth([]string{"set", "--config", d.configPath, "--state", state, "--api-url", f.URL()})
		})
		return err
	}
	paste(f.Token)
	if err := set(); err != nil {
		t.Errorf("auth set: %v", err)
	}
	paste("")
	if err := set(); err == nil || err.Error() != "Nothing was pasted, so nothing was saved. Copy the whole token and run this again." {
		t.Errorf("an empty paste: %v", err)
	}
	fromTerminal = func() bool { return false }
	paste("")
	if err := set(); !errors.Is(err, errNoSecret) {
		t.Errorf("an empty pipe: %v", err)
	}
}

// A refusal's command is the one that ran, as given: a shell reads it back as the same
// subcommand and arguments, and plain arguments stay unquoted.
func TestTerminalCommandRunsAsGiven(t *testing.T) {
	args := []string{"family-list", "--to", "Mom", "--config", "/Users/sam/My Apps/config.json", "--to=Sam O'Neil", "a $HOME `b` \\c", "", "--existing"}
	line := terminalCommand("share", args)
	rest, ok := strings.CutPrefix(line, ovenlightCommand()+" ")
	if !ok || !strings.HasPrefix(rest, "share family-list --to Mom --config ") || !strings.HasSuffix(rest, " --existing") {
		t.Fatalf("%q", line)
	}
	if runtime.GOOS == "windows" {
		return // quoteFor's own tests cover PowerShell's quoting
	}
	words, err := exec.Command("/bin/sh", "-c", `printf '%s\0' `+rest).Output() // as a shell splits it
	if err != nil {
		t.Fatal(err)
	}
	if got := strings.Split(string(bytes.TrimSuffix(words, []byte{0})), "\x00"); !slices.Equal(got, append([]string{"share"}, args...)) {
		t.Errorf("%s reads as %q", line, got)
	}
}

// Without a terminal, as an agent or a script runs it, share fails at once, whatever is
// set up: no question, no setup step, nothing stored. A name left out isn't asked for.
func TestShareWithoutATerminalAsksNothing(t *testing.T) {
	for name, tc := range map[string]struct{ token, shareable bool }{
		"nothing set up":   {false, false},
		"not shareable":    {true, false},
		"everything there": {true, true},
	} {
		for _, args := range [][]string{{"--to", "Sam"}, nil} {
			d, f, state, _ := shareFixture(t, false, "Sam\ntskey-api-kUnread1-UNREAD\n") // gitleaks:allow (a made-up test value)
			if !tc.token {
				os.Remove(credentialsPath(d.configPath))
			}
			if !tc.shareable {
				unshare(t, d)
			}
			out, _, err := shareCLI(t, d, state, args...)
			command := terminalCommand("share", append([]string{"coach", "--config", d.configPath, "--state", state}, args...))
			if err == nil || err.Error() != "share changes who can open your apps, so you run it yourself in a terminal window. "+openTerminal(runtime.GOOS)+" and run:\n  "+command || out != "" {
				t.Errorf("%s %v: %v\n%s", name, args, err, out)
			}
			_, credErr := os.Stat(credentialsPath(d.configPath))
			if errors.Is(credErr, os.ErrNotExist) == tc.token || len(f.Keys) != 0 {
				t.Errorf("%s %v: credential %v, keys %d", name, args, credErr, len(f.Keys))
			}
		}
	}
}

// A Tailscale key typed as the name, or given as one, is refused before any setup, without
// quoting it.
func TestShareRefusesAKeyAsAName(t *testing.T) {
	const key = "tskey-api-kWrong1-NOTTHETOKEN" // gitleaks:allow (a made-up test value)
	for _, tc := range []struct{ typed, flag string }{{key + "\n", ""}, {"", "--to"}, {"", "--person"}, {"", "--group"}} {
		d, f, state, _ := shareFixture(t, true, tc.typed)
		os.Remove(credentialsPath(d.configPath))
		unshare(t, d)
		var args []string
		if tc.flag != "" {
			args = []string{tc.flag, " " + key}
		}
		out, errOut, err := shareCLI(t, d, state, args...)
		if err == nil || err.Error() != "that looks like a Tailscale key, not a name. It was shown on your screen, so revoke it on Tailscale's Keys page and make a new one." {
			t.Errorf("%s: %v", tc.flag, err)
		}
		if strings.Contains(out+errOut, "NOTTHETOKEN") || len(f.Keys) != 0 {
			t.Errorf("%s: quoted the key, or made an invite", tc.flag)
		}
	}
}

// With no owner recorded, --owner and --owner-label reach the owner question publish
// --shareable asks; once an owner is recorded, share refuses them first, as publish does.
func TestShareTakesTheFirstOwner(t *testing.T) {
	d, f, state, _ := shareFixture(t, true, "no\n")
	f.Devices = nil // no node for coach that this state folder doesn't know
	unshare(t, d)
	if _, _, err := shareCLI(t, d, state, "--to", "Sam", "--owner", "bob@example.com"); err == nil || !strings.Contains(err.Error(), "setup-sharing --owner") {
		t.Errorf("owner recorded: %v", err)
	}
	d.cfg.Owner, d.cfg.OwnerLabel = "", ""
	if err := d.cfg.Save(d.configPath); err != nil {
		t.Fatal(err)
	}
	shareSteps.shareable = wasShareSteps.shareable
	out, errOut, err := shareCLI(t, d, state, "--to", "Sam", "--owner", "bob@example.com", "--owner-label", "Bobby")
	if err != nil || !strings.Contains(out, `Owner: bob@example.com, guests see you as "Bobby". Type yes to record: `) || !strings.Contains(out, "No invite made.") {
		t.Errorf("no owner recorded: %v\n%s%s", err, out, errOut)
	}
}

// An expired stored token, met as the app is made shareable or as the invite is made,
// reads as only what to do about it, without the token, and changes nothing.
func TestShareSaysWhenTheTokenExpired(t *testing.T) {
	const expired = "tskey-api-kWrong1-NOTTHETOKEN" // gitleaks:allow (a made-up test value)
	d, f, state, _ := shareFixture(t, true, "")
	f.Devices = nil // no node for coach that this state folder doesn't know
	unshare(t, d)
	if err := tsapi.SaveCredentials(credentialsPath(d.configPath), tsapi.Credentials{Type: tsapi.TypeToken, Token: expired, BaseURL: f.URL()}); err != nil {
		t.Fatal(err)
	}
	shareSteps.shareable = wasShareSteps.shareable
	out, errOut, err := shareCLI(t, d, state, "--to", "Sam")
	if err == nil || !tsapi.IsUnauthorized(err) || err.Error() != refusedToken(d.configPath) {
		t.Errorf("share: %v", err)
	}
	if err != nil && strings.Contains(out+errOut+err.Error(), "NOTTHETOKEN") || len(f.PolicyWrites) != 0 || len(f.Keys) != 0 {
		t.Error("quoted the token, or changed something")
	}

	d.mu.Lock()
	d.cfg.Apps[0].Shareable = true
	d.mu.Unlock()
	if err := d.cfg.Save(d.configPath); err != nil {
		t.Fatal(err)
	}
	out, errOut, err = shareCLI(t, d, state, "--to", "Sam")
	if err == nil || err.Error() != refusedToken(d.configPath) || strings.Contains(out+errOut, "NOTTHETOKEN") || len(f.Keys) != 0 {
		t.Errorf("share of a shareable app: %v\n%s%s", err, out, errOut)
	}
}

// A name typed empty or as an option is refused before any setup.
func TestShareRefusesATypedNameFirst(t *testing.T) {
	for _, typed := range []string{"\n", "--group\n"} {
		d, _, state, _ := shareFixture(t, true, typed)
		os.Remove(credentialsPath(d.configPath))
		unshare(t, d)
		if _, _, err := shareCLI(t, d, state); err == nil {
			t.Errorf("%q: no error", typed)
		}
	}
}

// Each yes prompt drops what was typed ahead once it shows, before it reads the answer.
func TestYesPromptsDropTypedAhead(t *testing.T) {
	was := discardTypedAhead
	t.Cleanup(func() { discardTypedAhead = was })
	discardTypedAhead = func() { fmt.Print("<dropped>") }
	var out bytes.Buffer
	run := &setupRun{in: bufio.NewReader(strings.NewReader("yes\n")), out: &out}
	got, _, _ := captureOutput(t, func() error {
		if !run.confirm("Type yes to apply this change: ") {
			t.Error("confirm: no")
		}
		return nil
	})
	if out.String()+got != "Type yes to apply this change: <dropped>" {
		t.Errorf("confirm: %q then %q", out.String(), got)
	}
	r, w, _ := os.Pipe()
	w.WriteString("yes\n")
	w.Close()
	wasStdin := os.Stdin
	t.Cleanup(func() { os.Stdin = wasStdin })
	os.Stdin = r
	got, _, _ = captureOutput(t, func() error {
		if !askYes("Type yes to let your guests' phones keep one: ") {
			t.Error("askYes: no")
		}
		return nil
	})
	if got != "Type yes to let your guests' phones keep one: <dropped>" {
		t.Errorf("askYes: %q", got)
	}
}

// Made shareable by share's own step, publish --shareable's code answered yes, an app gets
// no Keep Warm question; from publish itself it still does.
func TestShareLeavesOutTheKeepWarmQuestion(t *testing.T) {
	for _, ask := range []bool{false, true} {
		t.Setenv("HOME", t.TempDir())
		t.Setenv("OVENLIGHT_DEV", "1") // the fake API is plain http
		f := tsapitest.New()
		t.Cleanup(f.Close)
		dir := t.TempDir()
		p := &paths{config: filepath.Join(dir, "config", "config.json"), state: filepath.Join(dir, "state")} // no connector runs there
		if err := tsapi.SaveCredentials(credentialsPath(p.config), f.TokenCredentials()); err != nil {
			t.Fatal(err)
		}
		if err := (&Config{Owner: "alex@example.com", OwnerLabel: "Alex", Apps: []App{{Name: "Notes", Slug: "notes", Port: 1}}}).Save(p.config); err != nil {
			t.Fatal(err)
		}
		wasTerminal, wasStdin := fromTerminal, os.Stdin
		t.Cleanup(func() { fromTerminal, os.Stdin = wasTerminal, wasStdin })
		fromTerminal = func() bool { return true }
		r, w, _ := os.Pipe()
		w.WriteString("yes\nyes\n")
		w.Close()
		os.Stdin = r
		out, errOut, _ := captureOutput(t, func() error {
			if !ask {
				return wasShareSteps.shareable(p, "notes", "", "")
			}
			return cmdPublish([]string{"--config", p.config, "--state", p.state, "--slug", "notes", "--shareable"})
		})
		if len(f.PolicyWrites) != 1 || !strings.Contains(out, "Type yes to apply this change: ") {
			t.Fatalf("ask %v: policy writes %d\n%s%s", ask, len(f.PolicyWrites), out, errOut)
		}
		if asked := strings.Contains(out, "Type yes to let your guests' phones keep one: "); asked != ask {
			t.Errorf("ask %v: asked %v\n%s", ask, asked, out)
		}
	}
}
