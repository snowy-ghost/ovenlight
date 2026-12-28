// Package jsonfile saves state files so that a crash or power loss leaves either the
// old file or the new one, never a partial one.
package jsonfile

import (
	"encoding/json"
	"errors"
	"fmt"
	"io/fs"
	"os"
	"path/filepath"
	"testing"
)

// ErrNotFolder is OpenFolderOf's refusal of a link or a file where a folder should be.
var ErrNotFolder = errors.New("not a folder")

// ErrNotPrivate matches a folder check's refusal of a folder another account owns, can
// write into or could point a link elsewhere, as against an error looking at the folder.
var ErrNotPrivate = errors.New("not private")

// notPrivate is such a refusal, which reads as its message.
type notPrivate string

func (e notPrivate) Error() string      { return string(e) }
func (notPrivate) Is(target error) bool { return target == ErrNotPrivate }

// AccessListError is a check's refusal of Path for what its access list lets other
// accounts do, which its mode bits don't show, or for a list the connector is refused
// reading (Hidden), which could let them do anything. Entry is the number ls -le gives the
// first entry it refused for, on macOS, and otherwise -1.
type AccessListError struct {
	Path   string
	Entry  int
	Hidden bool
	verb   string
}

func (e *AccessListError) Error() string {
	if e.Hidden {
		return e.Path + " hides its access list, so the connector can't read who else has access to it"
	}
	return e.Path + " has an access list that lets other accounts " + e.verb + " it"
}

func (*AccessListError) Is(target error) bool { return target == ErrNotPrivate }

// ModeError is a check's refusal of Path, a folder whose mode lets users other than its
// owner write into it, Mode being its permission bits. Only macOS and Linux judge modes.
type ModeError struct {
	Path string
	Mode fs.FileMode
}

func (e *ModeError) Error() string {
	return fmt.Sprintf("%s is a folder other users can write into (mode %v)", e.Path, e.Mode)
}

func (*ModeError) Is(target error) bool { return target == ErrNotPrivate }

// syncFile flushes a file or folder to disk: F_FULLFSYNC on macOS.
var syncFile = (*os.File).Sync

// SkipSyncForTests has WriteFile skip flushing to disk, which on macOS takes a test
// package that saves thousands of files minutes. It panics outside a test binary.
func SkipSyncForTests() {
	if !testing.Testing() {
		panic("jsonfile.SkipSyncForTests called outside a test binary")
	}
	syncFile = func(*os.File) error { return nil }
}

// Save writes v as indented JSON to path, as WriteFile does.
func Save(path string, v any) error {
	data, err := json.MarshalIndent(v, "", "  ")
	if err != nil {
		return err
	}
	return WriteFile(path, append(data, '\n'))
}

// WriteFile writes data to path, readable only by the owner: a temporary file in the
// same directory is written, flushed to disk and renamed over path.
func WriteFile(path string, data []byte) error {
	dir := filepath.Dir(path)
	if err := MkdirPrivate(dir); err != nil {
		return err
	}
	tmp, err := createTemp(dir, "."+filepath.Base(path)+"-*") // owner-only from the start
	if err != nil {
		return err
	}
	defer os.Remove(tmp.Name())
	_, err = tmp.Write(data)
	if err == nil {
		err = syncFile(tmp)
	}
	if cerr := tmp.Close(); err == nil {
		err = cerr
	}
	if err != nil {
		return err
	}
	return rename(tmp.Name(), path)
}

// ReadFile reads a file that another process may be replacing, as Save does: the CLI and
// the connector each save files the other reads.
func ReadFile(path string) ([]byte, error) { return readFile(path) }

// Remove deletes a file that another process may be reading.
func Remove(path string) error { return remove(path) }
