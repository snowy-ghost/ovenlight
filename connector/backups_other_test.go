//go:build unix && !darwin

package main

import (
	"archive/tar"
	"bytes"
	"errors"
	"io"
	"os"
	"os/exec"
	"path/filepath"
	"slices"
	"testing"
)

// The copies folder carries a cache directory tag, at every start, which the sweep of
// unpublished apps' copies leaves be: tar --exclude-caches keeps only the folder and the
// tag.
func TestCopiesStayOutOfBackups(t *testing.T) {
	if _, err := exec.LookPath("tar"); err != nil {
		t.Skip("no tar")
	}
	d, _ := testDaemon(t)
	d.loaded = true
	dir := filepath.Join(d.stateDir, "copies")
	os.MkdirAll(filepath.Join(dir, "coach", "bodies"), 0o700)
	os.WriteFile(filepath.Join(dir, "coach", "bodies", "page"), []byte("page"), 0o600)
	for range 2 {
		if err := keepOutOfBackups(dir); err != nil {
			t.Fatal(err)
		}
	}
	d.deleteUnpublishedCopies()
	cmd := exec.Command("tar", "--exclude-caches", "-cf", "-", "copies")
	cmd.Dir = d.stateDir
	out, err := cmd.Output()
	if err != nil {
		t.Fatalf("tar: %v", err)
	}
	var names []string
	for r := tar.NewReader(bytes.NewReader(out)); ; {
		h, err := r.Next()
		if errors.Is(err, io.EOF) {
			break
		}
		if err != nil {
			t.Fatal(err)
		}
		names = append(names, h.Name)
	}
	if want := []string{"copies/", "copies/CACHEDIR.TAG"}; !slices.Equal(names, want) {
		t.Errorf("tar --exclude-caches kept %q, want %q", names, want)
	}
}
