package jsonfile

import (
	"errors"
	"io/fs"
	"os"
	"os/exec"
	"os/user"
	"path/filepath"
	"testing"
)

// addEntry puts entry first in path's access list, as Finder's Sharing & Permissions
// adds one, and removes the list when the test ends, since a deny entry can keep the owner
// from removing the folder.
func addEntry(t *testing.T, path, entry string) {
	t.Helper()
	if out, err := exec.Command("/bin/chmod", "+a", entry, path).CombinedOutput(); err != nil {
		t.Fatalf("chmod +a %q: %v: %s", entry, err, out)
	}
	t.Cleanup(func() { exec.Command("/bin/chmod", "-N", path).Run() })
}

// An access list entry that lets anyone write into a folder makes it one others can write
// into, whatever its mode and inherit flags, and in a sticky parent too, since the entry
// overrides the sticky bit. One that only reads, and one that denies, change nothing. An
// entry naming the owner is refused as well: no call short of the directory service maps
// it back to them, so this is the known false refusal.
func TestFolderChecksReadAccessLists(t *testing.T) {
	me, err := user.Current()
	if err != nil {
		t.Fatal(err)
	}
	for _, c := range []struct {
		entries []string // in the order ls -le shows them
		refused int      // the entry refused for, or -1
	}{
		{[]string{"everyone allow add_file"}, 0},
		{[]string{"staff allow list,search", "everyone allow delete_child"}, 1},
		{[]string{"staff allow add_subdirectory,file_inherit,directory_inherit"}, 0},
		{[]string{"everyone allow writesecurity,directory_inherit,only_inherit"}, 0},
		{[]string{"everyone allow chown"}, 0},
		{[]string{me.Username + " allow add_file,delete_child"}, 0},
		{[]string{"everyone allow list,search,readattr,readextattr,readsecurity"}, -1},
		{[]string{"everyone deny add_file,delete,delete_child"}, -1},
	} {
		for _, sticky := range []bool{false, true} {
			dir := t.TempDir()
			if sticky {
				if err := os.Chmod(dir, 0o777|fs.ModeSticky); err != nil {
					t.Fatal(err)
				}
			}
			for i := len(c.entries) - 1; i >= 0; i-- {
				addEntry(t, dir, c.entries[i])
			}
			checks := map[string]func() error{"CheckParentOf": func() error { return CheckParentOf(dir, os.Getuid()) }}
			if !sticky {
				checks["CheckFolderOf"] = func() error { return CheckFolderOf(dir, os.Getuid()) }
				checks["OpenFolderOf"] = func() error {
					f, err := OpenFolderOf(dir, os.Getuid())
					if err == nil {
						f.Close()
					}
					return err
				}
			}
			for name, check := range checks {
				err := check()
				var listErr *AccessListError
				switch {
				case c.refused < 0 && err != nil:
					t.Errorf("%s %q, sticky %v: %v", name, c.entries, sticky, err)
				case c.refused >= 0 && (!errors.As(err, &listErr) || listErr.Entry != c.refused || !errors.Is(err, ErrNotPrivate) ||
					err.Error() != dir+" has an access list that lets other accounts write into it"):
					t.Errorf("%s %q, sticky %v: %v, want a refusal for entry %d", name, c.entries, sticky, err, c.refused)
				}
			}
		}
	}
}

// A file saved owner-only in a folder whose access list passes reading on to what it
// holds is readable by other accounts all the same: CheckPrivate refuses it, and
// CheckUnreadable the folder. Searching, and a deny entry, pass.
func TestCheckPrivateReadsAccessLists(t *testing.T) {
	dir := t.TempDir()
	addEntry(t, dir, "everyone allow read,file_inherit")
	path := filepath.Join(dir, "credentials.json")
	if err := Save(path, "secret"); err != nil {
		t.Fatal(err)
	}
	if info, err := os.Stat(path); err != nil || info.Mode().Perm() != 0o600 {
		t.Fatalf("saved %v, %v", info.Mode(), err)
	}
	for p, check := range map[string]func(string) error{path: CheckPrivate, dir: CheckUnreadable} {
		err := check(p)
		if listErr := (*AccessListError)(nil); !errors.As(err, &listErr) || listErr.Entry != 0 || err.Error() != p+" has an access list that lets other accounts read it" {
			t.Errorf("%s: %v, want a refusal for entry 0", p, err)
		}
	}
	for _, entry := range []string{"everyone allow search", "everyone deny read"} {
		dir := t.TempDir()
		addEntry(t, dir, entry)
		if err := CheckUnreadable(dir); err != nil {
			t.Errorf("%s: %v", entry, err)
		}
	}
}
