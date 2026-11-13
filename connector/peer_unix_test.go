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
	want := "/ is another user's folder, so another program could stand in for the connector: make the folder yours alone, or choose another with --state"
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
