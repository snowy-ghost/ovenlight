package main

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestBootID(t *testing.T) {
	long := filepath.Join(t.TempDir(), "long")
	if err := os.WriteFile(long, []byte(strings.Repeat("a", 1000)), 0o600); err != nil {
		t.Fatal(err)
	}
	if got := readBootID(long); got != strings.Repeat("a", 64) {
		t.Errorf("read %d bytes of a long file, want 64", len(got))
	}
	if got := readBootID(long + "er"); got != "" {
		t.Errorf("no file: %q", got)
	}
	want, err := os.ReadFile("/proc/sys/kernel/random/boot_id")
	if err != nil {
		t.Skipf("no boot ID here to compare bootID with: %v", err)
	}
	if got := bootID(); got == "" || got != strings.TrimSpace(string(want)) {
		t.Errorf("bootID: %q, want %q", got, want)
	}
}
