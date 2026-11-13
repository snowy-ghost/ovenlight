package main

import (
	"errors"
	"io"
	"io/fs"
	"os"
	"os/exec"
	"path/filepath"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/snowy-ghost/ovenlight/connector/internal/jsonfile"
)

// addEntry puts entry first in path's access list, as Finder's Sharing & Permissions adds
// one, and removes the list when the test ends.
func addEntry(t *testing.T, path, entry string) {
	t.Helper()
	if out, err := exec.Command("/bin/chmod", "+a", entry, path).CombinedOutput(); err != nil {
		t.Fatalf("chmod +a %q: %v: %s", entry, err, out)
	}
	t.Cleanup(func() { exec.Command("/bin/chmod", "-N", path).Run() })
}

// A parent whose access list lets other accounts delete what it holds is refused before
// anything is made, though it is sticky, since the entry overrides the sticky bit: that
// account could rename the app's folder away and put its own in its place. The refusal
// says how to see the entry and remove it alone, since the rest of the list may be a share
// the owner wants.
func TestWriteStarterRefusesAParentWithAWriteEntry(t *testing.T) {
	parent := t.TempDir()
	if err := os.Chmod(parent, 0o777|fs.ModeSticky); err != nil {
		t.Fatal(err)
	}
	addEntry(t, parent, "everyone allow delete_child")
	addEntry(t, parent, "staff allow list,search")
	want := parent + ` has an access list that lets other accounts write into it, so they could change the app's code: choose another folder with --dir. ` +
		`ls -led "` + parent + `" shows the list, and chmod '-a#' 1 "` + parent + `" removes entry 1`
	for _, dir := range []string{filepath.Join(parent, "list"), filepath.Join(parent, "apps", "list")} {
		if err := writeStarter(dir, starterApp{Name: "List", Slug: "list", Port: 20001}); err == nil || err.Error() != want {
			t.Errorf("%s: %v, want %s", dir, err, want)
		}
	}
	if entries, err := os.ReadDir(parent); err != nil || len(entries) != 0 {
		t.Errorf("made %d entries in the parent (%v)", len(entries), err)
	}
}

// A config folder whose access list lets other accounts read it is refused at each load,
// and by auth set before it reads the secret, so no one is told a credential saved there
// is readable only by them: it would take the folder's entry whatever its mode.
func TestConfigFolderWithAReadEntry(t *testing.T) {
	d, f := testDaemon(t)
	dir := filepath.Dir(d.configPath)
	addEntry(t, dir, "everyone allow read,file_inherit,directory_inherit")
	want := dir + ` has an access list that lets other accounts read it, so another account could read your API credential: make the folder yours alone, or choose another with --config. ` +
		`ls -led "` + dir + `" shows the list, and chmod -RN "` + dir + `" removes the folder's list and every list in it`
	if err := d.reload(); err == nil || err.Error() != want {
		t.Errorf("reload: %v, want %s", err, want)
	}
	if err := os.Remove(credentialsPath(d.configPath)); err != nil {
		t.Fatal(err)
	}
	authSetRefused(t, d.configPath, d.stateDir, f.Token, f.URL(), want)
}

// authSetRefused runs auth set with secret on its standard input and checks it refuses
// with want before reading it, saving nothing and saying nothing of where it would.
func authSetRefused(t *testing.T, configPath, stateDir, secret, apiURL, want string) {
	t.Helper()
	in := stdinOf(t, secret+"\n")
	stdout, _, err := captureOutput(t, func() error {
		return cmdAuth([]string{"set", "--config", configPath, "--state", stateDir, "--api-url", apiURL})
	})
	if err == nil || err.Error() != want {
		t.Errorf("auth set: %v, want %s", err, want)
	}
	if left, _ := io.ReadAll(in); string(left) != secret+"\n" {
		t.Errorf("auth set read the secret: %q left", left)
	}
	if _, err := os.Stat(credentialsPath(configPath)); !errors.Is(err, fs.ErrNotExist) {
		t.Errorf("auth set saved: %v", err)
	}
	if strings.Contains(stdout, "readable only by you") {
		t.Errorf("auth set said:\n%s", stdout)
	}
}

// stdinOf makes text the process's standard input until the test ends, and returns the
// pipe's end it reads from.
func stdinOf(t *testing.T, text string) *os.File {
	t.Helper()
	r, w, err := os.Pipe()
	if err != nil {
		t.Fatal(err)
	}
	w.WriteString(text)
	w.Close()
	was := os.Stdin
	os.Stdin = r
	t.Cleanup(func() { os.Stdin = was; r.Close() })
	return r
}

// runAdvice runs the command a refusal ends with, as the person would.
func runAdvice(t *testing.T, args ...string) {
	t.Helper()
	if out, err := exec.Command("/bin/chmod", args...).CombinedOutput(); err != nil {
		t.Fatalf("chmod %q: %v: %s", args, err, out)
	}
}

// Each folder the connector makes for a secret, under a parent whose access list passes
// reading on, is refused once made and before the secret is read or written: the new
// folder took the parent's entry whatever its mode. The command the refusal names makes
// it the owner's alone, and the same command then passes. The empty folder stays.
func TestFoldersMadeForSecretsAreJudged(t *testing.T) {
	d, f := testDaemon(t)
	parent := t.TempDir()
	addEntry(t, parent, "everyone allow read,file_inherit,directory_inherit")
	advice := func(dir, why string) string {
		return dir + " has an access list that lets other accounts read it, so " + why + `. ls -led "` + dir + `" shows the list, and chmod -RN "` +
			dir + `" removes the folder's list and every list in it`
	}

	t.Run("auth set", func(t *testing.T) {
		configPath := filepath.Join(parent, "auth", "config.json")
		dir := filepath.Dir(configPath)
		authSetRefused(t, configPath, d.stateDir, f.Token, f.URL(), advice(dir, "another account could read your API credential: make the folder yours alone, or choose another with --config"))
		runAdvice(t, "-RN", dir)
		stdinOf(t, f.Token+"\n")
		stdout, _, err := captureOutput(t, func() error {
			return cmdAuth([]string{"set", "--config", configPath, "--state", d.stateDir, "--api-url", f.URL()})
		})
		if err != nil || !strings.Contains(stdout, "readable only by you") {
			t.Fatalf("auth set after the advice: %v\n%s", err, stdout)
		}
		if _, err := loadCredentials(configPath); err != nil {
			t.Errorf("load: %v", err)
		}
	})

	t.Run("first save", func(t *testing.T) {
		configPath := filepath.Join(parent, "publish", "config.json")
		dir, appDir := filepath.Dir(configPath), t.TempDir()
		save := func() error {
			return UpdateConfig(configPath, func(c *Config) error {
				c.Apps = []App{{Name: "Coach", Slug: "coach", Port: 4317, Run: "npm start", Dir: appDir}}
				return nil
			})
		}
		if err := save(); err == nil || err.Error() != advice(dir, "another account could read your API credential: make the folder yours alone, or choose another with --config") {
			t.Errorf("save: %v", err)
		}
		if entries, err := os.ReadDir(dir); err != nil || len(entries) != 0 {
			t.Errorf("saved %d files (%v)", len(entries), err)
		}
		runAdvice(t, "-RN", dir)
		if err := save(); err != nil {
			t.Fatalf("save after the advice: %v", err)
		}
		if _, err := configFolderPrivate(configPath); err != nil {
			t.Error(err)
		}
	})

	t.Run("policy backup", func(t *testing.T) {
		state := filepath.Join(parent, "state")
		if _, err := saveBackup(state, []byte(`{"grants": []}`), time.Now()); err == nil ||
			err.Error() != advice(state, "another account could read what the connector keeps there, such as its keys: make the folder yours alone, or choose another with --state") {
			t.Errorf("save: %v", err)
		}
		if entries, err := os.ReadDir(state); err != nil || len(entries) != 0 {
			t.Errorf("saved %d files (%v)", len(entries), err)
		}
		runAdvice(t, "-RN", state)
		if _, err := saveBackup(state, []byte(`{"grants": []}`), time.Now()); err != nil {
			t.Fatalf("save after the advice: %v", err)
		}
		if err := stateFolderPrivate(state); err != nil {
			t.Error(err)
		}
	})

	t.Run("app log", func(t *testing.T) {
		logs, appDir := filepath.Join(parent, "logs"), t.TempDir() // goes after the app stops
		s := newSupervisors(logs)
		s.timings = quick
		s.findEnv = func() ([]string, error) { return os.Environ(), nil }
		t.Cleanup(s.close)
		app := App{Name: "Coach", Slug: "coach", Port: 4317, Run: "echo token=hunter2; sleep 30", Dir: appDir}
		s.apply([]App{app})
		waitFor(t, func() bool { st, _ := procStatus(s, "coach"); return st.Running }, "the app to start")
		if entries, err := os.ReadDir(logs); err != nil || slices.ContainsFunc(entries, func(e fs.DirEntry) bool { return e.Name() == "coach.log" }) {
			t.Errorf("kept the output in a folder others can read (%v)", err)
		}
		runAdvice(t, "-RN", logs)
		s.restart(app)
		waitFor(t, func() bool { return strings.Contains(appLog(s, "coach"), "token=hunter2") }, "the app's output")
		if err := jsonfile.CheckPrivate(filepath.Join(logs, "coach.log")); err != nil {
			t.Error(err)
		}
	})
}

// A state folder whose access list lets other accounts read it is refused, though it is
// the owner's alone by its mode and no entry writes: the node keys made there would take
// the entry. The refusal says how to clear the folder and what it holds.
func TestStateFolderWithAReadEntry(t *testing.T) {
	state := t.TempDir()
	addEntry(t, state, "everyone allow read,file_inherit,directory_inherit")
	want := state + ` has an access list that lets other accounts read it, so another account could read what the connector keeps there, such as its keys: ` +
		`make the folder yours alone, or choose another with --state. ls -led "` + state + `" shows the list, and chmod -RN "` + state + `" removes the folder's list and every list in it`
	if err := stateFolderPrivate(state); err == nil || err.Error() != want {
		t.Errorf("%v, want %s", err, want)
	}
}

// A credential file whose own list lets other accounts write it is refused, though its
// mode is 0600, and auth set, which the refusal names, stores a new one without the list.
func TestCredentialWithAWriteEntry(t *testing.T) {
	d, f := testDaemon(t)
	creds, dir := credentialsPath(d.configPath), filepath.Dir(d.configPath)
	addEntry(t, creds, "everyone allow write,delete,append")
	want := creds + " has an access list that lets other accounts write into it. Replace the credential and store the new one with `ovenlight auth set`, which saves it readable only by you. " +
		`ls -led "` + creds + `" shows the list, and chmod -RN "` + dir + `" removes the folder's list and every list in it`
	if _, err := loadCredentials(d.configPath); err == nil || err.Error() != want {
		t.Errorf("load: %v, want %s", err, want)
	}
	stdinOf(t, f.Token+"\n")
	if _, _, err := captureOutput(t, func() error {
		return cmdAuth([]string{"set", "--config", d.configPath, "--state", d.stateDir, "--api-url", f.URL()})
	}); err != nil {
		t.Fatalf("auth set: %v", err)
	}
	if _, err := loadCredentials(d.configPath); err != nil {
		t.Errorf("load after auth set: %v", err)
	}
}

// A folder or credential file whose list the connector is refused reading is refused in
// two sentences: what it can't tell, and the command that clears the list, which the
// owner can run, after which each check passes.
func TestHiddenListsNameTheirFix(t *testing.T) {
	d, _ := testDaemon(t)
	creds, configDir := credentialsPath(d.configPath), filepath.Dir(d.configPath)
	state := t.TempDir()
	hidden := func(path string) string {
		return path + ` hides its access list, so the connector can't read who else has access to it. chmod -N "` + path + `" removes the list`
	}
	for _, c := range []struct {
		path  string
		check func() error
	}{
		{configDir, func() error { _, err := configFolderPrivate(d.configPath); return err }},
		{state, func() error { return stateFolderPrivate(state) }},
		{creds, func() error { _, err := loadCredentials(d.configPath); return err }},
	} {
		addEntry(t, c.path, "everyone deny readsecurity")
		if err := c.check(); err == nil || err.Error() != hidden(c.path) {
			t.Errorf("%v, want %s", err, hidden(c.path))
		}
		runAdvice(t, "-N", c.path)
		if err := c.check(); err != nil {
			t.Errorf("after the advice: %v", err)
		}
	}
}
