package main

import (
	"errors"
	"io"
	"io/fs"
	"os"
	"os/exec"
	"path/filepath"
	"testing"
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
	r, w, err := os.Pipe()
	if err != nil {
		t.Fatal(err)
	}
	w.WriteString(f.Token + "\n")
	w.Close()
	was := os.Stdin
	os.Stdin = r
	t.Cleanup(func() { os.Stdin = was; r.Close() })
	_, _, err = captureOutput(t, func() error {
		return cmdAuth([]string{"set", "--config", d.configPath, "--state", d.stateDir, "--api-url", f.URL()})
	})
	if err == nil || err.Error() != want {
		t.Errorf("auth set: %v, want %s", err, want)
	}
	if left, _ := io.ReadAll(r); string(left) != f.Token+"\n" {
		t.Errorf("auth set read the secret: %q left", left)
	}
	if _, err := os.Stat(credentialsPath(d.configPath)); !errors.Is(err, fs.ErrNotExist) {
		t.Errorf("auth set saved: %v", err)
	}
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
