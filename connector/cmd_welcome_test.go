package main

import (
	"bytes"
	"errors"
	"image/png"
	"io/fs"
	"net/http"
	"net/http/httptest"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"runtime"
	"strings"
	"testing"
)

// The tests' computer never sleeps, unless a test says otherwise (see sleepsAs), so what
// publish and share print doesn't turn on the setting of the computer running them.
func init() { doctorOutput = neverSleeps }

func neverSleeps(name string, arg ...string) ([]byte, error) {
	switch strings.Join(append([]string{name}, arg...), " ") {
	case "/usr/bin/pmset -g":
		return []byte(" sleep                0\n"), nil
	case "/usr/bin/pmset -g batt":
		return []byte("Now drawing from 'AC Power'\n"), nil
	case powercfgPath() + " /query SCHEME_CURRENT SUB_SLEEP STANDBYIDLE":
		return []byte("Current AC Power Setting Index: 0x00000000\nCurrent DC Power Setting Index: 0x00000000\n"), nil
	}
	return nil, errors.New("not on the tests' computer")
}

// sleepsAs makes doctor's sleep check read a Mac with this `pmset -g` and `pmset -g batt`
// output, for the rest of the test.
func sleepsAs(t *testing.T, pmset, batt string) {
	t.Helper()
	wasGOOS, wasOutput := doctorGOOS, doctorOutput
	t.Cleanup(func() { doctorGOOS, doctorOutput = wasGOOS, wasOutput })
	doctorGOOS = "darwin"
	doctorOutput = func(name string, arg ...string) ([]byte, error) {
		switch strings.Join(append([]string{name}, arg...), " ") {
		case "/usr/bin/pmset -g":
			return []byte(pmset), nil
		case "/usr/bin/pmset -g batt":
			return []byte(batt), nil
		}
		return nil, errors.New("not on the tests' computer")
	}
}

// Publish and share give doctor's sleep finding when the computer sleeps on its own, and
// one line for a laptop whose lid puts it to sleep, which doctor counts as ok; nothing for
// one that never sleeps, lid closed or not, or for a setting that can't be read.
func TestAwakeChecks(t *testing.T) {
	const laptop, desktop = "Now drawing from 'Battery Power'\n -InternalBattery-0 (id=1)\t90%\n", "Now drawing from 'AC Power'\n"
	for _, tc := range []struct {
		name, pmset, batt string
		finding, lid      bool
	}{
		{"sleeps", " sleep                10\n", desktop, true, false},
		{"laptop that sleeps", " sleep                10\n", laptop, true, false},
		{"laptop lid", " sleep                0\n", laptop, false, true},
		{"never sleeps", " sleep                0\n", desktop, false, false},
		{"sleep off on a laptop", " SleepDisabled\t\t1\n sleep                10\n", laptop, false, false},
	} {
		sleepsAs(t, tc.pmset, tc.batt)
		got, lid := awakeChecks()
		if want := sleepCheck(tc.pmset, tc.batt); tc.finding != (len(got) == 1) || tc.finding && got[0] != want || lid != tc.lid {
			t.Errorf("%s: %+v, lid %v", tc.name, got, lid)
		}
		out, _, _ := captureOutput(t, func() error { printAwake("\n"); return nil })
		if want := map[bool]string{true: "\nClosing the lid puts this computer to sleep and your apps offline.\nOne setting changes that: https://ovenlight.app/docs/connector#a-laptop-with-its-lid-closed\n"}[tc.lid]; !tc.finding && out != want {
			t.Errorf("%s: %q", tc.name, out)
		}
	}
	doctorOutput = func(string, ...string) ([]byte, error) { return nil, errors.New("no pmset") }
	if got, lid := awakeChecks(); got != nil || lid {
		t.Errorf("unread: %+v, lid %v", got, lid)
	}
	defer func(check func() (bool, error)) { lidCheck = check }(lidCheck)
	doctorOutput = neverSleeps
	for _, goos := range []string{"windows", "linux"} {
		for _, tc := range []struct {
			lid  bool
			err  error
			want string
		}{
			{true, nil, "\nClosing the lid puts this computer to sleep and your apps offline.\n"},
			{false, nil, ""},
			{false, errors.New("unread"), ""},
		} {
			doctorGOOS, lidCheck = goos, func() (bool, error) { return tc.lid, tc.err }
			if out, _, _ := captureOutput(t, func() error { printAwake("\n"); return nil }); out != tc.want {
				t.Errorf("%s, lid %v, %v: %q", goos, tc.lid, tc.err, out)
			}
			c, _, ok := sleepFinding()
			if says := strings.Contains(c.Message, "lid puts "); ok && (c.Status != statusOK || says != tc.lid) || ok != (goos == "windows" || tc.lid) {
				t.Errorf("%s, lid %v, %v: doctor says %+v, %v", goos, tc.lid, tc.err, c, ok)
			}
		}
	}
}

// The welcome app serves its page, stylesheet, script, manifest and icons, and 404 for
// anything else, each answer with its content security policy and no cookie.
func TestWelcomeServesItsFilesOnly(t *testing.T) {
	h, err := welcomeHandler()
	if err != nil {
		t.Fatal(err)
	}
	get := func(method, path string) *httptest.ResponseRecorder {
		rec := httptest.NewRecorder()
		h.ServeHTTP(rec, httptest.NewRequest(method, path, nil))
		if csp := rec.Header().Get("Content-Security-Policy"); csp != "default-src 'self'; form-action 'none'" {
			t.Errorf("%s %s: Content-Security-Policy %q", method, path, csp)
		}
		if c := rec.Header().Values("Set-Cookie"); len(c) > 0 {
			t.Errorf("%s %s sets a cookie: %q", method, path, c)
		}
		return rec
	}
	for path, want := range map[string]string{"/": "text/html", "/welcome.css": "text/css", "/welcome.js": "text/javascript",
		"/manifest.webmanifest": "application/manifest+json", "/icon-512.png": "image/png", "/apple-touch-icon.png": "image/png"} {
		rec := get(http.MethodGet, path)
		// A PC's registry may give a script its older name, which browsers run the same.
		got := strings.Replace(rec.Header().Get("Content-Type"), "application/javascript", "text/javascript", 1)
		if rec.Code != http.StatusOK || !strings.HasPrefix(got, want) {
			t.Errorf("GET %s: %d %q, want 200 %s", path, rec.Code, rec.Header().Get("Content-Type"), want)
		}
	}
	if body := get(http.MethodGet, "/").Body.String(); !strings.Contains(body, `<h1 id="greeting">It works.</h1>`) {
		t.Errorf("GET / isn't the page:\n%s", body)
	}
	for path, side := range map[string]int{"/icon-512.png": 512, "/apple-touch-icon.png": 180} {
		img, err := png.DecodeConfig(get(http.MethodGet, path).Body)
		if err != nil || img.Width != side || img.Height != side {
			t.Errorf("%s: %dx%d, %v; want %d px a side", path, img.Width, img.Height, err, side)
		}
	}
	for _, path := range []string{"/index.html", "/welcome", "/welcome/", "/welcome/index.html", "/.env", "/package.json",
		"/__ovenlight/whoami", "/cmd_welcome.go", "/../cmd_welcome.go", "/favicon.ico"} {
		if rec := get(http.MethodGet, path); rec.Code != http.StatusNotFound {
			t.Errorf("GET %s: %d, want 404", path, rec.Code)
		}
	}
	if rec := get(http.MethodPost, "/"); rec.Code != http.StatusMethodNotAllowed {
		t.Errorf("POST /: %d, want 405", rec.Code)
	}
	for _, path := range []string{"/", "/apple-touch-icon.png"} {
		if rec := get(http.MethodHead, path); rec.Code != http.StatusOK || rec.Body.Len() != 0 || rec.Header().Get("Content-Length") == "" {
			t.Errorf("HEAD %s: %d with %d bytes and Content-Length %q, want 200, no body and the length", path, rec.Code, rec.Body.Len(), rec.Header().Get("Content-Length"))
		}
	}
	if rec := get(http.MethodHead, "/x"); rec.Code != http.StatusNotFound {
		t.Errorf("HEAD /x: %d, want 404", rec.Code)
	}
}

// The page is all the app's own: no outside URL, no form, no storage, and no request but
// whoami.
func TestWelcomePageStaysOwn(t *testing.T) {
	outside := regexp.MustCompile(`(?i)[a-z][a-z0-9+.-]*://|["'(=]\s*//|@import|url\(`)
	err := fs.WalkDir(welcomeFiles, "welcome", func(name string, d fs.DirEntry, err error) error {
		if err != nil || d.IsDir() {
			return err
		}
		b, err := fs.ReadFile(welcomeFiles, name)
		if err != nil {
			return err
		}
		src := string(b)
		if m := outside.FindString(src); m != "" {
			t.Errorf("%s names an outside URL or import: %q", name, m)
		}
		for _, word := range []string{"<form", "<input", "localStorage", "sessionStorage", "indexedDB", "document.cookie", "XMLHttpRequest", "WebSocket", "<iframe"} {
			if strings.Contains(src, word) {
				t.Errorf("%s has %s", name, word)
			}
		}
		if n := strings.Count(src, "fetch("); n > 0 && (n > 1 || !strings.Contains(src, `fetch("/__ovenlight/whoami"`)) {
			t.Errorf("%s fetches more than whoami", name)
		}
		return nil
	})
	if err != nil {
		t.Fatal(err)
	}
}

// The welcome app's command runs this binary through the connector's shell, /bin/sh or
// cmd.exe, from a path with a space in it, as in a Mac's Application Support or a Windows
// account named with two words.
func TestWelcomeRunLineQuoting(t *testing.T) {
	for _, tc := range []struct{ goos, exe, want string }{
		{"darwin", "/Users/sam/Library/Application Support/ovenlight/bin/ovenlight", `"/Users/sam/Library/Application Support/ovenlight/bin/ovenlight" welcome --serve`},
		{"linux", "/home/sam/.local/state/ovenlight/bin/ovenlight", `"/home/sam/.local/state/ovenlight/bin/ovenlight" welcome --serve`},
		{"darwin", "/Users/sam's $HOME/bin/ovenlight", `'/Users/sam'\''s $HOME/bin/ovenlight' welcome --serve`},
		{"windows", `C:\Users\Sam Lee\AppData\Local\ovenlight\bin\ovenlight.exe`, `"C:\Users\Sam Lee\AppData\Local\ovenlight\bin\ovenlight.exe" welcome --serve`},
		{"windows", `C:\Users\O'Neil & Co\AppData\Local\ovenlight\bin\ovenlight.exe`, `"C:\Users\O'Neil & Co\AppData\Local\ovenlight\bin\ovenlight.exe" welcome --serve`},
	} {
		if got, err := runLine(tc.goos, tc.exe); err != nil || got != tc.want {
			t.Errorf("%s %s: %s, %v; want %s", tc.goos, tc.exe, got, err, tc.want)
		}
	}
	for _, exe := range []string{`C:\Users\100%\ovenlight.exe`, `C:\Users\%USERNAME%\ovenlight.exe`, `C:\$PORT\ovenlight.exe`, `C:\${HOST}\ovenlight.exe`} {
		if got, err := runLine("windows", exe); err == nil {
			t.Errorf("windows %s: %s, want a refusal", exe, got)
		}
	}
	if runtime.GOOS == "windows" {
		return // cmd_welcome_windows_test.go runs one there
	}
	// The line as the supervisor runs it, of a script that prints its arguments.
	dir := filepath.Join(t.TempDir(), `Application Support`, `it's "$HOME"`)
	if err := os.MkdirAll(dir, 0o755); err != nil {
		t.Fatal(err)
	}
	exe := filepath.Join(dir, "ovenlight")
	writeExec(t, exe, "#!/bin/sh\necho \"$0|$*\"\n")
	line, err := runLine(runtime.GOOS, exe)
	if err != nil {
		t.Fatal(err)
	}
	out, err := shellCommand(line).Output()
	if want := exe + "|welcome --serve\n"; err != nil || string(out) != want {
		t.Errorf("%s printed %q, %v; want %q", line, out, err, want)
	}
}

// Running welcome again is safe: it says the app is published already and publishes the
// same app, with the same port and command. An app of another kind under its slug is
// refused, and left alone.
func TestWelcomeTwice(t *testing.T) {
	t.Setenv("HOME", t.TempDir()) // publish checks the command with the login shell, which reads no profile of the developer's
	dir := t.TempDir()
	state := filepath.Join(dir, "state")
	if err := os.Mkdir(state, 0o700); err != nil {
		t.Fatal(err)
	}
	config := filepath.Join(dir, "config.json")
	flags := []string{"--config", config, "--state", state}
	var apps [2]App
	for i := range apps {
		out, stderr, err := captureOutput(t, func() error { return cmdWelcome(flags) })
		if err != nil {
			t.Fatalf("welcome, time %d: %v\n%s%s", i+1, err, out, stderr)
		}
		if again := strings.Contains(out, welcomeAgainLine); again != (i == 1) {
			t.Errorf("welcome, time %d, says it's published already: %v\n%s", i+1, again, out)
		}
		if !strings.HasSuffix(out, welcomeRemove(&paths{config: config, state: state})) {
			t.Errorf("welcome, time %d, doesn't say how to remove it:\n%s", i+1, out)
		}
		cfg, err := LoadConfig(config)
		if err != nil || len(cfg.Apps) != 1 {
			t.Fatalf("apps = %+v, %v", cfg, err)
		}
		apps[i] = cfg.Apps[0]
	}
	exe, _ := welcomeBinary(state)
	run, _ := runLine(runtime.GOOS, exe)
	if a := apps[0]; a.Name != welcomeName || a.Slug != welcomeSlug || a.Run != run || a.Dir != state || a.Port < 20000 || a.Port > 29999 {
		t.Errorf("published %+v, want Welcome running %s in %s", a, run, state)
	}
	if apps[1] != apps[0] {
		t.Errorf("welcome again changed the app: %+v, then %+v", apps[0], apps[1])
	}

	other := filepath.Join(dir, "other.json")
	if err := os.WriteFile(other, []byte(`{"apps":[{"name":"Mine","slug":"ovenlight-welcome","port":4100}]}`), 0o600); err != nil {
		t.Fatal(err)
	}
	before, _ := os.ReadFile(other)
	_, _, err := captureOutput(t, func() error { return cmdWelcome([]string{"--config", other, "--state", state}) })
	if after, _ := os.ReadFile(other); err == nil || !strings.Contains(err.Error(), "isn't the welcome app") || !bytes.Equal(before, after) {
		t.Errorf("welcome over another app: %v\n%s", err, after)
	}
}

// Before any connector has run with its paths, welcome says what to do in one line, and
// makes neither the state folder nor the config: at the default paths, install the
// connector; at others, what startFix says.
func TestWelcomeBeforeAConnector(t *testing.T) {
	home := t.TempDir()
	t.Setenv("HOME", home)
	t.Setenv("USERPROFILE", home)
	t.Setenv("LOCALAPPDATA", filepath.Join(home, "AppData", "Local"))
	t.Setenv("XDG_STATE_HOME", "")
	t.Setenv("XDG_CONFIG_HOME", "")
	other := &paths{config: filepath.Join(home, "other", "config.json"), state: filepath.Join(home, "other", "state")}
	install := "with `curl -fsSL https://ovenlight.app/install.sh | sh`"
	if runtime.GOOS == "windows" {
		install = "in PowerShell with `irm https://ovenlight.app/install.ps1 | iex`"
	}
	for _, tc := range []struct {
		args []string
		p    *paths
		want string
	}{
		{nil, &paths{config: defaultConfigPath(), state: defaultStateDir()},
			"the Ovenlight connector isn't installed on this computer yet: install it " + install + ", then run ovenlight welcome again"},
		{[]string{"--config", other.config, "--state", other.state}, other,
			other.state + " doesn't exist yet. " + startFix(other)},
	} {
		out, stderr, err := captureOutput(t, func() error { return cmdWelcome(tc.args) })
		if err == nil || err.Error() != tc.want || strings.Contains(err.Error(), "\n") || out != "" {
			t.Errorf("welcome %q: %v, want %s\n%s%s", tc.args, err, tc.want, out, stderr)
		}
		for _, path := range []string{tc.p.state, tc.p.config} {
			if _, err := os.Stat(path); !errors.Is(err, fs.ErrNotExist) {
				t.Errorf("welcome %q made %s: %v", tc.args, path, err)
			}
		}
	}
}

// The page greets the person by whoami's name, and says it is a saved copy when whoami
// says so, as both phones' copies answer it: what the connector answered, with a `copy`
// object holding when the copy was made. It runs welcome.js in node against a stand-in
// page and whoami. Without node the test is skipped.
func TestWelcomePageSaysWhenItsACopy(t *testing.T) {
	node, err := exec.LookPath("node")
	if err != nil {
		t.Skip("no node")
	}
	page, err := fs.ReadFile(welcomeFiles, "welcome/index.html")
	if err != nil {
		t.Fatal(err)
	}
	m := regexp.MustCompile(`<p class="lead" id="where">([^<]*)</p>`).FindSubmatch(page)
	if m == nil {
		t.Fatal(`index.html has no <p class="lead" id="where">`)
	}
	live := string(m[1])
	dir := t.TempDir()
	script, _ := fs.ReadFile(welcomeFiles, "welcome/welcome.js")
	harness := `const els = { greeting: { textContent: "It works." }, where: { textContent: process.argv[3] } };
globalThis.document = { getElementById: (id) => els[id] };
globalThis.fetch = async (url) => {
  if (url !== "/__ovenlight/whoami") throw new Error("fetched " + url);
  const answer = JSON.parse(process.argv[2]);
  return answer === null ? { ok: false } : { ok: true, json: async () => answer };
};
await import("./welcome.js");
await new Promise((done) => setTimeout(done, 100));
process.stdout.write(els.greeting.textContent + "\n" + els.where.textContent);
`
	for name, body := range map[string][]byte{"welcome.js": script, "harness.mjs": []byte(harness)} {
		if err := os.WriteFile(filepath.Join(dir, name), body, 0o600); err != nil {
			t.Fatal(err)
		}
	}
	saved := "This is a saved copy. Your computer can't be reached right now, so Ovenlight opened the copy it saved on your phone."
	for _, tc := range []struct{ whoami, greeting, where string }{
		{`{"user":"Sam","userId":"u1"}`, "Hi, Sam. It works.", live},
		{`{"user":"Sam","userId":"u1","copy":{"at":"2026-11-21T18:00:00Z"}}`, "Hi, Sam. It works.", saved},
		{`{"copy":{"at":"2026-11-21T18:00:00Z"}}`, "It works.", saved},
		{`{"user":"Sam","copy":null}`, "Hi, Sam. It works.", live},
		{`null`, "It works.", live}, // no whoami, as on 127.0.0.1
	} {
		cmd := exec.Command(node, "harness.mjs", tc.whoami, live)
		cmd.Dir = dir
		out, err := cmd.CombinedOutput()
		if want := tc.greeting + "\n" + tc.where; err != nil || string(out) != want {
			t.Errorf("whoami %s: %v\n%s\nwant\n%s", tc.whoami, err, out, want)
		}
	}
}
