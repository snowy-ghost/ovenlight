package main

import (
	"bytes"
	"os/exec"
	"path/filepath"
	"testing"

	"golang.org/x/sys/unix"
)

// The copies folder carries the mark tmutil addexclusion sets, so Time Machine leaves it
// out, at every start.
func TestCopiesStayOutOfBackups(t *testing.T) {
	ours, theirs := filepath.Join(t.TempDir(), "copies"), t.TempDir()
	for range 2 {
		if err := keepOutOfBackups(ours); err != nil {
			t.Fatal(err)
		}
	}
	if out, err := exec.Command("tmutil", "addexclusion", theirs).CombinedOutput(); err != nil {
		t.Fatalf("tmutil addexclusion: %v %s", err, out)
	}
	mark := func(dir string) []byte {
		b := make([]byte, 256)
		n, err := unix.Getxattr(dir, timeMachineExclusion, b)
		if err != nil {
			t.Fatalf("%s: %v", dir, err)
		}
		return b[:n]
	}
	if got, want := mark(ours), mark(theirs); !bytes.Equal(got, want) {
		t.Errorf("marked %q, tmutil marks %q", got, want)
	}
}
