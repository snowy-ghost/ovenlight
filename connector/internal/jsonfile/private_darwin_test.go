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
// adds one, and removes the list when the test ends, even one that fails, since an entry
// denying the owner can keep Go's own cleanup from removing the folder. Deny entries name
// nobody where the test allows, so what they leave Go can remove.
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
		{[]string{"nobody deny add_file,delete,delete_child"}, -1},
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
	for _, entry := range []string{"everyone allow search", "nobody deny read"} {
		dir := t.TempDir()
		addEntry(t, dir, entry)
		if err := CheckUnreadable(dir); err != nil {
			t.Errorf("%s: %v", entry, err)
		}
	}
}

// A credential file whose own access list lets other accounts write it is refused, as mode
// 0620 is, though its mode is 0600: they could put a credential of their own in its place.
func TestCheckPrivateRefusesAWriteEntry(t *testing.T) {
	path := filepath.Join(t.TempDir(), "credentials.json")
	if err := Save(path, "secret"); err != nil {
		t.Fatal(err)
	}
	addEntry(t, path, "everyone allow write,delete,append")
	err := CheckPrivate(path)
	if listErr := (*AccessListError)(nil); !errors.As(err, &listErr) || listErr.Entry != 0 || err.Error() != path+" has an access list that lets other accounts write into it" {
		t.Errorf("%v, want a refusal for entry 0", err)
	}
}

// A list the owner can't read, which an entry denying them readsecurity hides, is refused
// by every check, on the open folder and by path, for a folder and a file: no one can
// tell who else has access. A folder under a parent that denies searching isn't refused
// for its list, since it's the lookup that fails.
func TestHiddenListsAreRefused(t *testing.T) {
	dir := t.TempDir()
	addEntry(t, dir, "everyone deny readsecurity")
	file := filepath.Join(t.TempDir(), "credentials.json")
	if err := Save(file, "secret"); err != nil {
		t.Fatal(err)
	}
	addEntry(t, file, "everyone deny readsecurity")
	for name, check := range map[string]func() error{
		"CheckFolderOf":   func() error { return CheckFolderOf(dir, os.Getuid()) },
		"CheckParentOf":   func() error { return CheckParentOf(dir, os.Getuid()) },
		"CheckUnreadable": func() error { return CheckUnreadable(dir) },
		"CheckPrivate":    func() error { return CheckPrivate(file) },
		"OpenFolderOf": func() error {
			f, err := OpenFolderOf(dir, os.Getuid())
			if err == nil {
				f.Close()
			}
			return err
		},
	} {
		path := dir
		if name == "CheckPrivate" {
			path = file
		}
		err := check()
		if listErr := (*AccessListError)(nil); !errors.As(err, &listErr) || !listErr.Hidden || !errors.Is(err, ErrNotPrivate) ||
			err.Error() != path+" hides its access list, so the connector can't read who else has access to it" {
			t.Errorf("%s: %v, want a refusal for a hidden list", name, err)
		}
	}
	parent := t.TempDir()
	inner := filepath.Join(parent, "inner")
	if err := os.Mkdir(inner, 0o700); err != nil {
		t.Fatal(err)
	}
	addEntry(t, parent, "everyone deny search")
	err := CheckFolderOf(inner, os.Getuid())
	exec.Command("/bin/chmod", "-N", parent).Run() // at once, since Go alone can't remove what it holds
	if !errors.Is(err, fs.ErrPermission) || errors.Is(err, ErrNotPrivate) {
		t.Errorf("under a parent that denies searching: %v, want the lookup's error", err)
	}
}

// A link in a folder whose access list lets others write into it is one another account
// could replace, as in a folder others can write into by its mode. The uid passed stands
// in for another account's, so the test's own link counts as theirs.
func TestCheckParentOfReadsTheListAboveALink(t *testing.T) {
	above := t.TempDir()
	link := filepath.Join(above, "link")
	if err := os.Symlink(t.TempDir(), link); err != nil {
		t.Fatal(err)
	}
	addEntry(t, above, "everyone allow add_file,delete_child")
	if err := CheckParentOf(link, os.Getuid()+1); err == nil || err.Error() != link+" is a link another account could point somewhere else" {
		t.Errorf("%v, want the link refused", err)
	}
}
