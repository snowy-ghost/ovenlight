//go:build !windows

package jsonfile

import (
	"os"
	"os/user"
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
