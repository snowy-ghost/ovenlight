//go:build !windows

package jsonfile

import (
	"errors"
	"io/fs"
	"os"
	"os/user"
	"path/filepath"
	"strconv"
	"testing"
)

// A folder its group may write into is its owner's alone when that group is their private
// one, named after them, as Linux makes for each account, and not when it's shared, as a
// Mac's staff is. One that others may write into never is.
func TestCheckFolderOfGroupWrite(t *testing.T) {
	me, err := user.Current()
	if err != nil {
		t.Fatal(err)
	}
	group, err := user.LookupGroupId(strconv.Itoa(os.Getgid()))
	if err != nil {
		t.Fatal(err)
	}
	dir := t.TempDir()
	if err := os.Lchown(dir, -1, os.Getgid()); err != nil {
		t.Fatal(err)
	}
	for mode, ok := range map[os.FileMode]bool{0o775: group.Name == me.Username, 0o757: false, 0o755: true} {
		if err := os.Chmod(dir, mode); err != nil {
			t.Fatal(err)
		}
		if err := CheckFolderOf(dir, os.Getuid()); (err == nil) != ok {
			t.Errorf("mode %v, group %s, user %s: %v", mode, group.Name, me.Username, err)
		}
	}
}

func shareWithEveryone(t *testing.T, path string) {
	if err := os.Chmod(path, 0o644); err != nil {
		t.Fatal(err)
	}
}

// A link in a sticky folder others can write into is refused as a parent, or anywhere above
// one, when another account owns it, since that account could point it somewhere else, even
// at a folder that passes. uid -1 stands in for another account owning what the test makes.
// The owner's own link passes, as do root's, such as /tmp and /var on a Mac. The refusal is
// ErrNotPrivate, which new says means another account could change the app's code.
func TestCheckParentOfALinkOthersCanRepoint(t *testing.T) {
	sticky := t.TempDir()
	if err := os.Chmod(sticky, 0o777|fs.ModeSticky); err != nil {
		t.Fatal(err)
	}
	link := filepath.Join(sticky, "link")
	if err := os.Symlink("/", link); err != nil {
		t.Fatal(err)
	}
	for _, dir := range []string{link, filepath.Join(link, "usr")} {
		if err := CheckParentOf(dir, -1); err == nil || err.Error() != link+" is a link another account could point somewhere else" || !errors.Is(err, ErrNotPrivate) {
			t.Errorf("%s: %v, want %s is a link another account could point somewhere else", dir, err, link)
		}
		if err := CheckParentOf(dir, os.Getuid()); err != nil {
			t.Errorf("%s through the owner's own link: %v", dir, err)
		}
	}
	for _, dir := range []string{"/tmp", "/var", "/etc"} {
		if err := CheckParentOf(dir, -1); err != nil {
			t.Errorf("%s: %v", dir, err)
		}
	}
}

// OwnsAlone judges the file opened by its owner's uid and its one name.
func TestOwnsAlone(t *testing.T) {
	dir := t.TempDir()
	f, err := os.Create(filepath.Join(dir, "record"))
	if err != nil {
		t.Fatal(err)
	}
	defer f.Close()
	for uid, want := range map[int]bool{os.Geteuid(): true, os.Geteuid() + 1: false} {
		if got, err := OwnsAlone(f, uid); err != nil || got != want {
			t.Errorf("OwnsAlone(%d): %v, %v, want %v", uid, got, err, want)
		}
	}
	if err := os.Link(filepath.Join(dir, "record"), filepath.Join(dir, "other")); err != nil {
		t.Fatal(err)
	}
	if got, err := OwnsAlone(f, os.Geteuid()); err != nil || got {
		t.Errorf("with a second name: %v, %v, want false", got, err)
	}
}
