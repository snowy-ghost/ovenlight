//go:build !windows

package jsonfile

import (
	"fmt"
	"os"
	"path/filepath"
)

// MkdirPrivate makes dir and any missing parents, enterable only by the owner.
func MkdirPrivate(dir string) error { return os.MkdirAll(dir, 0o700) }

// LabelPrivate is for Windows, whose sandboxed programs can otherwise read the owner's files.
func LabelPrivate(string) error { return nil }

// LabelReadable undoes LabelPrivate for a folder inside a private one, on Windows.
func LabelReadable(string) error { return nil }

// CheckPrivate refuses a file other users can read.
func CheckPrivate(path string) error {
	info, err := os.Stat(path)
	if err != nil {
		return err
	}
	if info.Mode().Perm()&0o077 != 0 {
		return fmt.Errorf("%s is readable by other users (mode %v)", path, info.Mode().Perm())
	}
	return nil
}

// createTemp is os.CreateTemp, which makes the file mode 0600.
func createTemp(dir, pattern string) (*os.File, error) { return os.CreateTemp(dir, pattern) }

// rename renames from over to, then syncs the directory so a power loss can't undo the
// rename. That sync is best effort, since some file systems refuse it: the file is saved
// either way.
func rename(from, to string) error {
	if err := os.Rename(from, to); err != nil {
		return err
	}
	if dir, err := os.Open(filepath.Dir(to)); err == nil {
		dir.Sync()
		dir.Close()
	}
	return nil
}

func remove(path string) error { return os.Remove(path) }

func readFile(path string) ([]byte, error) { return os.ReadFile(path) }
