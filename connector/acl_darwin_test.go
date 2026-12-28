package main

import (
	"errors"
	"io"
	"io/fs"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"syscall"
	"testing"
	"time"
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
		`ls -led "` + dir + `" shows the list, and chmod '-a#' 0 "` + dir + `" removes entry 0`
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
	// A folder named with --config gets the removal of the one entry instead.
	configAdvice := func(dir string) string {
		return dir + " has an access list that lets other accounts read it, so another account could read your API credential: make the folder yours alone, or choose another with --config" +
			`. ls -led "` + dir + `" shows the list, and chmod '-a#' 0 "` + dir + `" removes entry 0`
	}

	t.Run("auth set", func(t *testing.T) {
		configPath := filepath.Join(parent, "auth", "config.json")
		dir := filepath.Dir(configPath)
		authSetRefused(t, configPath, d.stateDir, f.Token, f.URL(), configAdvice(dir))
		runAdvice(t, "-a#", "0", dir)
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
		if err := save(); err == nil || err.Error() != configAdvice(dir) {
			t.Errorf("save: %v", err)
		}
		if entries, err := os.ReadDir(dir); err != nil || len(entries) != 0 {
			t.Errorf("saved %d files (%v)", len(entries), err)
		}
		runAdvice(t, "-a#", "0", dir)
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
	// An installer's check has no --state to give.
	want = strings.Replace(want, ", or choose another with --state", "", 1)
	if err := cmdStateFolder([]string{state}); err == nil || err.Error() != want {
		t.Errorf("the installer's: %v, want %s", err, want)
	}
}

// logFolderAdvice is the refusal of the installed connector's app log folder, logs, for
// an entry that lets other accounts verb it.
func logFolderAdvice(logs, verb, why string) string {
	if verb == "write into" {
		why += ": make the folder yours alone" + openedUp
	} else {
		why += ": make the folder yours alone"
	}
	return logs + " has an access list that lets other accounts " + verb + " it, so " + why + `. ls -led "` + logs +
		`" shows the list, and chmod -RN "` + logs + `" removes the folder's list and every list in it`
}

// The installed connector's app log folder, outside its state folder, is judged at its
// start before anything is read from it or written into it: an account that can write
// into it could plant a record of a process group for the connector to end, as if a
// connector that didn't stop cleanly had left it. The start refuses and the planted group
// runs on, and so do the CLI's calls and logs. Made under a folder whose list passes
// reading on, it took the entry, and the start refuses that too, before an app prints into
// it. The command each refusal names clears it.
func TestStartJudgesTheAppLogFolder(t *testing.T) {
	short, err := os.MkdirTemp("", "ol") // the state folder's socket path has to be short
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { os.RemoveAll(short) })
	t.Chdir(short)
	t.Setenv("HOME", "h")
	state, logs := defaultStateDir(), filepath.Join("h", "Library", "Logs", "ovenlight")
	if appLogDir(state) != logs {
		t.Fatalf("the app log folder is %s, want %s", appLogDir(state), logs)
	}
	if err := os.MkdirAll(logs, 0o700); err != nil {
		t.Fatal(err)
	}
	victim := exec.Command("sleep", "60")
	victim.SysProcAttr = &syscall.SysProcAttr{Setpgid: true}
	if err := victim.Start(); err != nil {
		t.Fatal(err)
	}
	ended := make(chan struct{})
	go func() { victim.Wait(); close(ended) }()
	t.Cleanup(func() { victim.Process.Kill(); <-ended })
	record := filepath.Join(logs, "coach.pid")
	if err := writeGroupRecord(record, victim.Process.Pid); err != nil {
		t.Fatal(err)
	}
	addEntry(t, logs, "everyone allow add_file,delete_child")
	want := logFolderAdvice(logs, "write into", "another account could have the connector end your programs")
	stopped := make(chan error, 1)
	go func() { stopped <- runDaemon(filepath.Join(state, "config.json"), state, devOptions{}, false) }()
	select {
	case err := <-stopped:
		if err == nil || err.Error() != want {
			t.Errorf("the start: %v, want %s", err, want)
		}
	case <-ended:
		t.Fatal("the connector ended the planted group")
	case <-time.After(10 * time.Second):
		t.Fatal("the connector started")
	}
	select {
	case <-ended:
		t.Error("the connector ended the planted group")
	default:
	}
	if _, err := os.Stat(record); err != nil {
		t.Errorf("the record: %v", err)
	}
	if _, err := callDaemon(state, "status", time.Second); err == nil || err.Error() != want {
		t.Errorf("the CLI's call: %v, want %s", err, want)
	}
	if _, err := appOutput(&paths{state: state, config: filepath.Join("h", "config.json")}, "coach", 10, false); err == nil || err.Error() != want {
		t.Errorf("logs: %v, want %s", err, want)
	}
	runAdvice(t, "-RN", logs)
	if err := readyStateFolder(state); err != nil {
		t.Errorf("after the advice: %v", err)
	}

	for _, p := range []string{record, logs} {
		if err := os.Remove(p); err != nil {
			t.Fatal(err)
		}
	}
	addEntry(t, filepath.Dir(logs), "everyone allow read,file_inherit,directory_inherit")
	want = logFolderAdvice(logs, "read", "another account could read what your apps print, which can include their secrets")
	if err := readyStateFolder(state); err == nil || err.Error() != want {
		t.Errorf("a new folder: %v, want %s", err, want)
	}
	if entries, err := os.ReadDir(logs); err != nil || len(entries) != 0 {
		t.Errorf("the new folder holds %d entries (%v)", len(entries), err)
	}
	runAdvice(t, "-RN", logs)
	if err := readyStateFolder(state); err != nil {
		t.Errorf("after the advice: %v", err)
	}
}

// An update's ready check judges the installed connector's app log folder beside its state
// and config folders, so a release that would refuse to start isn't swapped in.
func TestSwapInChecksTheAppLogFolder(t *testing.T) {
	d, _ := testDaemon(t)
	home := t.TempDir()
	t.Setenv("HOME", home)
	d.stateDir = defaultStateDir() // the installed connector's, whose app log folder is its own
	state, logs := d.stateDir, filepath.Join(home, "Library", "Logs", "ovenlight")
	installed := installedBinary(state)
	for _, dir := range []string{filepath.Dir(installed), logs} {
		if err := os.MkdirAll(dir, 0o700); err != nil {
			t.Fatal(err)
		}
	}
	writeFile(t, installed, "old")
	next := filepath.Join(filepath.Dir(installed), "ovenlight.next")
	copyTestBinary(t, next)
	t.Setenv(testVersionVar, "1.2.0")
	addEntry(t, logs, "everyone allow add_file,delete_child")
	want := logFolderAdvice(logs, "write into", "another account could have the connector end your programs")
	if err := d.swapIn(pendingSwap{Version: "1.2.0", Next: next, Namespace: nsLatest}); err == nil || err.Error() != want {
		t.Errorf("%v, want %s", err, want)
	}
	if readFile(t, installed) != "old" || exists(prevBinary(installed)) || exists(filepath.Join(state, updateTrialFile)) {
		t.Error("something was swapped or left behind")
	}
	select {
	case <-d.exits:
		t.Error("an exit")
	default:
	}
}

// A log folder inside the state folder, as with --state, on Linux and for the development
// connector, is judged at the start as one outside it is: a state folder that passes says
// nothing about the folders in it, and the log folder's own refusal names the command
// that clears it.
func TestLogFolderInsideTheStateFolder(t *testing.T) {
	state := t.TempDir()
	logs := appLogDir(state)
	if logs != filepath.Join(state, "logs") {
		t.Fatalf("the app log folder is %s", logs)
	}
	if err := os.Mkdir(logs, 0o700); err != nil {
		t.Fatal(err)
	}
	addEntry(t, logs, "everyone allow add_file,delete_child")
	want := logFolderAdvice(logs, "write into", "another account could have the connector end your programs")
	if err := readyStateFolder(state); err == nil || err.Error() != want {
		t.Errorf("a log folder others can write into: %v, want %s", err, want)
	}
	runAdvice(t, "-RN", logs)
	if err := readyStateFolder(state); err != nil {
		t.Errorf("after the advice: %v", err)
	}
	addEntry(t, state, "everyone allow read,file_inherit,directory_inherit")
	want = state + ` has an access list that lets other accounts read it, so another account could read what the connector keeps there, such as its keys: ` +
		`make the folder yours alone, or choose another with --state. ls -led "` + state + `" shows the list, and chmod -RN "` + state + `" removes the folder's list and every list in it`
	if err := readyStateFolder(state); err == nil || err.Error() != want {
		t.Errorf("a state folder refused: %v, want %s", err, want)
	}
}

// A config folder named with --config whose access list lets other accounts write into it
// is refused with the removal of that one entry, since the rest of the list, and the lists
// of what it holds, may be a share the owner wants. That command makes it pass. The
// default config folder, which the connector keeps, is refused with the removal of its
// whole list and every list in it, as the state folder is.
func TestConfigFolderRefusalNamesItsFix(t *testing.T) {
	t.Setenv("HOME", t.TempDir())
	named := filepath.Join(t.TempDir(), "config.json")
	for _, c := range []struct {
		configPath, fix string
		advice          []string
	}{
		{named, `chmod '-a#' 0 "` + filepath.Dir(named) + `" removes entry 0`, []string{"-a#", "0", filepath.Dir(named)}},
		{defaultConfigPath(), `chmod -RN "` + filepath.Dir(defaultConfigPath()) + `" removes the folder's list and every list in it`, []string{"-RN", filepath.Dir(defaultConfigPath())}},
	} {
		dir := filepath.Dir(c.configPath)
		if err := os.MkdirAll(dir, 0o700); err != nil {
			t.Fatal(err)
		}
		addEntry(t, dir, "everyone allow add_file,delete_child")
		want := dir + " has an access list that lets other accounts write into it" + configFolderAdvice(c.configPath) + `. ls -led "` + dir + `" shows the list, and ` + c.fix
		if _, err := configFolderPrivate(c.configPath); err == nil || err.Error() != want {
			t.Errorf("%v, want %s", err, want)
		}
		runAdvice(t, c.advice...)
		if _, err := configFolderPrivate(c.configPath); err != nil {
			t.Errorf("after the advice: %v", err)
		}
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

// A release on trial refused its state folder at its start, as 1.1.5, which judges no
// access list, swaps it in onto one, rolls back at once with the folder's sentence and
// its advice as the reason, which update shows, rather than at its next start blaming a
// crash.
func TestTrialEndsWhenItsStateFolderIsRefused(t *testing.T) {
	tr, dir, installed := startTrialing(t)
	was := serviceTrial
	serviceTrial = tr.trial
	t.Cleanup(func() { serviceTrial = was })
	addEntry(t, dir, "everyone allow add_file,delete_child")
	want := dir + ` has an access list that lets other accounts write into it, so another program could stand in for the connector: make the folder yours alone, or choose another with --state` + openedUp + `. ` +
		`ls -led "` + dir + `" shows the list, and chmod -RN "` + dir + `" removes the folder's list and every list in it`
	if err := runDaemon(filepath.Join(dir, "config.json"), dir, devOptions{}, false); err == nil || err.Error() != want {
		t.Fatalf("the start: %v, want %s", err, want)
	}
	if again, _ := beginTrial(dir, "1.2.0", tr.clock.now); again != nil { // the service's next start
		t.Error("still on trial")
	}
	if f := rolledBack(t, dir, installed); f.Version != "1.2.0" || f.Error != want {
		t.Errorf("the failure: %+v, want %s", f, want)
	}
}

// errorText keeps the longest refusal the connector can record as an update's failure
// whole: a folder's, with the ls -led and chmod -RN advice that names it twice more, or
// the chmod go-w for its mode, for each folder an update or a start judges and each rule,
// under a home folder whose account name is 32 characters, the longest macOS allows.
func TestFolderRefusalsFitAnUpdateFailure(t *testing.T) {
	home := t.TempDir()
	t.Setenv("HOME", home)
	state, configPath := defaultStateDir(), defaultConfigPath()
	logs, config := appLogDir(state), filepath.Dir(configPath)
	for _, dir := range []string{state, logs, config} {
		if err := os.MkdirAll(dir, 0o700); err != nil {
			t.Fatal(err)
		}
	}
	longest := ""
	for _, c := range []struct {
		dir   string
		check func() error
	}{
		{state, func() error { return stateFolderPrivate(state) }},
		{logs, func() error { return stateFolderPrivate(state) }},
		{config, func() error { _, err := configFolderPrivate(configPath); return err }},
	} {
		for _, entry := range []string{"everyone allow add_file,delete_child", "everyone allow read,file_inherit,directory_inherit"} {
			addEntry(t, c.dir, entry)
			err := c.check()
			runAdvice(t, "-N", c.dir)
			if err == nil || !strings.HasPrefix(err.Error(), c.dir+" has an access list") {
				t.Fatalf("%s with %q: %v", c.dir, entry, err)
			}
			if write := strings.HasPrefix(entry, "everyone allow add_file"); write != strings.Contains(err.Error(), openedUp+". ls -led ") {
				t.Errorf("%s with %q: %v, want the sentence after the advice for a write entry alone", c.dir, entry, err)
			}
			if s := strings.ReplaceAll(err.Error(), home, "/Users/"+strings.Repeat("a", 32)); len([]rune(s)) > len([]rune(longest)) {
				longest = s
			}
		}
		if err := os.Chmod(c.dir, 0o777); err != nil {
			t.Fatal(err)
		}
		err := c.check()
		if err := os.Chmod(c.dir, 0o700); err != nil {
			t.Fatal(err)
		}
		if err == nil {
			t.Fatalf("%s open to everyone: passed", c.dir)
		}
		s := strings.ReplaceAll(err.Error(), home, "/Users/"+strings.Repeat("a", 32))
		t.Logf("%s's mode refusal: %d characters", c.dir, len([]rune(s)))
		if len([]rune(s)) > len([]rune(longest)) {
			longest = s
		}
	}
	t.Logf("the longest folder refusal: %d characters", len([]rune(longest)))
	if got := errorText(errors.New(longest)); got != longest {
		t.Errorf("errorText cuts the longest folder refusal (%d characters) to %q", len([]rune(longest)), got)
	}
}

// An app log folder removed while the connector runs is made again by the next start of
// the app, and takes the entry the folder above hands down: the supervisor judges it as
// the connector's start does, so the app runs with its output not kept, and the refusal
// is in the connector's log, at that start and every one after it.
func TestSupervisorJudgesTheLogFolderItMakesAgain(t *testing.T) {
	logs := captureLog(t)
	parent := t.TempDir()
	s, dir := testSupervisors(t, quick)
	s.logDir = filepath.Join(parent, "logs")
	app := App{Name: "Coach", Slug: "coach", Port: 4317, Run: "echo hello; sleep 30", Dir: dir}
	s.apply([]App{app})
	// The app's own line: the note of its start, before the command runs, names "echo hello".
	waitStart(t, func() bool { return strings.Contains(appLog(s, "coach"), "\nhello\n") }, "the output kept in the folder it made")
	if err := os.RemoveAll(s.logDir); err != nil {
		t.Fatal(err)
	}
	addEntry(t, parent, "everyone allow add_file,delete_child,file_inherit,directory_inherit")
	// The first start makes the folder, and the second, as the refusal's advice runs it,
	// finds it there: both refuse it.
	want := "[coach] can't keep the app's output: " + logFolderAdvice(s.logDir, "write into", "another account could have the connector end your programs")
	for start := 1; start <= 2; start++ {
		s.restart(app)
		waitStart(t, func() bool { st, _ := procStatus(s, "coach"); return st.Running }, "the app running")
		if got := strings.Count(logs.String(), want); got != start {
			t.Errorf("start %d: the connector's log holds the refusal %d times:\n%s", start, got, logs.String())
		}
		if appLog(s, "coach") != "" {
			t.Errorf("start %d: the app's output was kept in a refused folder: %q", start, appLog(s, "coach"))
		}
	}
}
