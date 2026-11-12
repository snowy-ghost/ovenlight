//go:build !windows

package main

import (
	"os"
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
