//go:build !windows

package main

import (
	"io/fs"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"

	"github.com/snowy-ghost/ovenlight/connector/internal/jsonfile"
)

// openToOthers lets every account write into dir, and returns how CheckFolderOf says so.
func openToOthers(t *testing.T, dir string) string {
	t.Helper()
	if err := os.Chmod(dir, 0o777); err != nil {
		t.Fatal(err)
	}
	return dir + " is a folder other users can write into (mode -rwxrwxrwx)"
}

// modeFixFor is the command a refusal of dir, set up by openToOthers, ends with.
func modeFixFor(dir string) string { return modeFix(dir) }

// A folder refused for its mode is refused with the command that makes it the owner's
// alone, and once that has run in a shell, the same check passes. The name has a space
// and a quote, which the command keeps.
func TestModeRefusalNamesItsFix(t *testing.T) {
	if os.Geteuid() == 0 {
		t.Skip("root passes the folder's mode")
	}
	state := filepath.Join(t.TempDir(), "it's mine")
	if err := os.Mkdir(state, 0o700); err != nil {
		t.Fatal(err)
	}
	openToOthers(t, state)
	err := stateFolderPrivate(state)
	if err == nil || !strings.HasSuffix(err.Error(), modeFix(state)) {
		t.Fatalf("the refusal: %v", err)
	}
	command := err.Error()[strings.LastIndex(err.Error(), "chmod go-w "):]
	if out, err := exec.Command("/bin/sh", "-c", command).CombinedOutput(); err != nil {
		t.Fatalf("%s: %v: %s", command, err, out)
	}
	if err := stateFolderPrivate(state); err != nil {
		t.Errorf("after %s: %v", command, err)
	}
}

// A config folder refused for its mode ends with the command that makes it the owner's
// alone only where it is the default one, not where it was named with --config.
func TestConfigModeRefusalNamesItsFixForTheDefaultFolder(t *testing.T) {
	if os.Geteuid() == 0 {
		t.Skip("root passes the folder's mode")
	}
	home := t.TempDir()
	t.Setenv("HOME", home)
	t.Setenv("XDG_CONFIG_HOME", "")
	for _, configPath := range []string{defaultConfigPath(), filepath.Join(home, "project", "config.json")} {
		dir := filepath.Dir(configPath)
		if err := os.MkdirAll(dir, 0o700); err != nil {
			t.Fatal(err)
		}
		openToOthers(t, dir)
		_, err := configFolderPrivate(configPath)
		if err == nil || strings.HasSuffix(err.Error(), modeFix(dir)) != (configPath == defaultConfigPath()) {
			t.Errorf("%s: the refusal: %v", configPath, err)
		}
	}
}

// ownerCantRead leaves dir's owner writing into it but not reading it, until the test ends.
func ownerCantRead(t *testing.T, dir string) {
	t.Helper()
	if os.Geteuid() == 0 {
		t.Skip("root reads every folder")
	}
	if err := os.Chmod(dir, 0o300); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { os.Chmod(dir, 0o700) })
}

// The connector makes its own state folder and app log folder owner-only where only their
// modes let others read or enter them, as one made under umask 022 or 002 isn't, and keeps
// their sticky and setgid bits. Then it starts: here as far as the state lock, which the
// test holds. One others could write into is refused as found and left as it was: what it
// holds may not be the owner's. Linux's private group may write, as CheckFolderOf allows.
func TestDaemonMakesItsFolderPrivate(t *testing.T) {
	if os.Geteuid() == 0 {
		t.Skip("root leaves the folder alone")
	}
	for _, logs := range []bool{false, true} {
		for _, c := range []struct{ was, want fs.FileMode }{
			{0o755, 0o700},
			{0o750, 0o700},
			{0o711, 0o700},
			{0o700, 0o700},
			{0o755 | fs.ModeSticky, 0o700 | fs.ModeSticky},
			{0o775 | fs.ModeSetgid, 0o700 | fs.ModeSetgid}, // where the group is private
			{0o770, 0o700},
			{0o777, 0},
			{0o777 | fs.ModeSticky, 0},
		} {
			state, err := os.MkdirTemp("", "ol") // a socket path has to be short
			if err != nil {
				t.Fatal(err)
			}
			defer os.RemoveAll(state)
			dir := state
			if logs {
				dir = appLogDir(state)
				if err := os.Mkdir(dir, 0o700); err != nil {
					t.Fatal(err)
				}
			}
			if err := os.Chmod(dir, c.was); err != nil {
				t.Fatal(err)
			}
			// What another account could write into, by CheckFolderOf, isn't mended.
			loose := jsonfile.CheckFolderOf(dir, os.Geteuid()) != nil
			if c.want == 0 && !loose {
				t.Fatalf("%v: CheckFolderOf passes it", c.was)
			}
			lock, err := lockStateDir(state)
			if err != nil {
				t.Fatal(err)
			}
			err = runDaemon(filepath.Join(state, "config.json"), state, devOptions{}, false)
			lock.Close()
			info, statErr := os.Stat(dir)
			if statErr != nil {
				t.Fatal(statErr)
			}
			got := info.Mode() & (fs.ModePerm | fs.ModeSticky | fs.ModeSetgid)
			switch {
			case loose && (err == nil || !strings.Contains(err.Error(), dir+" is a folder other users can write into")):
				t.Errorf("logs %v, %v: the connector stopped with %v, want the folder refused", logs, c.was, err)
			case loose && got != c.was:
				t.Errorf("logs %v, %v: mode %v, want it left as it was", logs, c.was, got)
			case !loose && (err == nil || !strings.Contains(err.Error(), "already running")):
				t.Errorf("logs %v, %v: the connector stopped with %v, want it at the state lock", logs, c.was, err)
			case !loose && got != c.want:
				t.Errorf("logs %v, %v: mode %v, want %v", logs, c.was, got, c.want)
			}
		}
	}
}

// The connector refuses another user's folder, and leaves its mode as it was. The folder is
// /, root's, where the test can write nothing: a connector that took it anyway stops at
// its lock rather than running.
func TestDaemonLeavesAnotherUsersFolder(t *testing.T) {
	if os.Geteuid() == 0 {
		t.Skip("root owns /")
	}
	before, err := os.Stat("/")
	if err != nil {
		t.Fatal(err)
	}
	want := "/ is another user's folder, so another program could stand in for the connector: make the folder yours alone, or choose another with --state" + openedUp
	if err := runDaemon("/config.json", "/", devOptions{}, false); err == nil || err.Error() != want {
		t.Errorf("the connector: %v, want %s", err, want)
	}
	if after, err := os.Stat("/"); err != nil || after.Mode() != before.Mode() {
		t.Errorf("mode %v, was %v", after.Mode(), before.Mode())
	}
}

// labelOf is for Windows' half of TestStateFolderOthersCanWrite: macOS and Linux have no
// mandatory labels.
func labelOf(*testing.T, string) string { return "" }
