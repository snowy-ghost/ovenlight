package main

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
)

// The welcome app's command, as the supervisor runs it with cmd.exe, runs the program at
// a path with a space, an apostrophe and an ampersand in it.
func TestWelcomeRunLineRunsInCmd(t *testing.T) {
	dir := filepath.Join(t.TempDir(), "Sam O'Neil & Co")
	if err := os.MkdirAll(dir, 0o755); err != nil {
		t.Fatal(err)
	}
	exe := filepath.Join(dir, "ovenlight.cmd")
	if err := os.WriteFile(exe, []byte("@echo %*\r\n"), 0o755); err != nil {
		t.Fatal(err)
	}
	line, err := runLine("windows", exe)
	if err != nil {
		t.Fatal(err)
	}
	out, err := shellCommand(line).Output()
	if got := strings.TrimSpace(string(out)); err != nil || got != "welcome --serve" {
		t.Errorf("%s printed %q, %v; want welcome --serve", line, out, err)
	}
}
