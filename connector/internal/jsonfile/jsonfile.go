// Package jsonfile saves state files so that a crash or power loss leaves either the
// old file or the new one, never a partial one.
package jsonfile

import (
	"encoding/json"
	"os"
	"path/filepath"
)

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
	tmp, err := os.CreateTemp(dir, "."+filepath.Base(path)+"-*") // created 0600
	if err != nil {
		return err
	}
	defer os.Remove(tmp.Name())
	err = restrict(tmp.Name()) // before the data is in it
	if err == nil {
		_, err = tmp.Write(data)
	}
	if err == nil {
		err = tmp.Sync() // F_FULLFSYNC on macOS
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
