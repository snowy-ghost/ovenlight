//go:build !windows

package main

import (
	"io/fs"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

// openToOthers lets every account write into dir, and returns how CheckFolderOf says so.
func openToOthers(t *testing.T, dir string) string {
	t.Helper()
	if err := os.Chmod(dir, 0o777); err != nil {
		t.Fatal(err)
	}
	return dir + " is a folder other users can write into (mode -rwxrwxrwx)"
}

// The connector makes its own state folder owner-only, as one made under umask 022 or 002
// isn't, and keeps its sticky and setgid bits. Then it starts: here as far as the state
// lock, which the test holds.
func TestDaemonMakesItsFolderPrivate(t *testing.T) {
	if os.Geteuid() == 0 {
		t.Skip("root leaves the folder alone")
	}
	for _, c := range []struct{ was, want fs.FileMode }{
		{0o755, 0o700},
		{0o775, 0o700},
		{0o777, 0o700},
		{0o770, 0o700},
		{0o750, 0o700},
		{0o700, 0o700},
		{0o777 | fs.ModeSticky, 0o700 | fs.ModeSticky},
		{0o775 | fs.ModeSetgid, 0o700 | fs.ModeSetgid},
	} {
		state, err := os.MkdirTemp("", "ol") // a socket path has to be short
		if err != nil {
			t.Fatal(err)
		}
		defer os.RemoveAll(state)
		if err := os.Chmod(state, c.was); err != nil {
			t.Fatal(err)
		}
		lock, err := lockStateDir(state)
		if err != nil {
			t.Fatal(err)
		}
		err = runDaemon(filepath.Join(state, "config.json"), state, devOptions{}, false)
		lock.Close()
		if err == nil || !strings.Contains(err.Error(), "already running") {
			t.Errorf("%v: the connector stopped with %v, want it at the state lock", c.was, err)
		}
		info, err := os.Stat(state)
		if err != nil {
			t.Fatal(err)
		}
		if got := info.Mode() & (fs.ModePerm | fs.ModeSticky | fs.ModeSetgid); got != c.want {
			t.Errorf("%v: mode %v, want %v", c.was, got, c.want)
		}
	}
}

// Another user's folder keeps its mode, and is refused.
func TestDaemonLeavesAnotherUsersFolder(t *testing.T) {
	if os.Geteuid() == 0 {
		t.Skip("root owns /tmp")
	}
	tmp, err := filepath.EvalSymlinks("/tmp") // root's, which every account can write into
	if err != nil {
		t.Fatal(err)
	}
	before, err := os.Stat(tmp)
	if err != nil {
		t.Fatal(err)
	}
	ownStateFolder(tmp)
	if after, err := os.Stat(tmp); err != nil || after.Mode() != before.Mode() {
		t.Errorf("mode %v, was %v", after.Mode(), before.Mode())
	}
	want := tmp + " is another user's folder, so another program could stand in for the connector: make the folder yours alone, or choose another with --state"
	if err := stateFolderPrivate(tmp); err == nil || err.Error() != want {
		t.Errorf("%v, want %s", err, want)
	}
}
