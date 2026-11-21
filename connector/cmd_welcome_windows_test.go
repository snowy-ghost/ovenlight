package main

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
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

// An update replaces the installed binary while the welcome app, started from it as the
// supervisor starts it, still runs it.
func TestUpdateReplacesTheBinaryTheWelcomeAppRuns(t *testing.T) {
	bin := filepath.Join(t.TempDir(), "Sam Lee")
	if err := os.Mkdir(bin, 0o755); err != nil {
		t.Fatal(err)
	}
	installed, next := filepath.Join(bin, "ovenlight.exe"), filepath.Join(bin, "ovenlight.next.exe")
	copyTestBinary(t, installed)
	copyTestBinary(t, next)
	line, err := runLine("windows", installed)
	if err != nil {
		t.Fatal(err)
	}
	// The test binary waits as the app, where the connector's would serve the page.
	cmd := shellCommand(strings.TrimSuffix(line, welcomeServe) + " " + holdCommand)
	newProcessGroup(cmd)
	if err := cmd.Start(); err != nil {
		t.Fatal(err)
	}
	pgid := cmd.Process.Pid
	holdGroup(pgid)
	defer func() {
		signalGroup(pgid, true)
		cmd.Wait()
		for i := 0; i < 50 && groupAlive(pgid); i++ { // until the binary is free for its folder to go
			time.Sleep(100 * time.Millisecond)
		}
	}()
	running := func() bool { return len(groupMembers(pgid)) >= 2 } // cmd, and the binary it started
	for i := 0; i < 50 && !running(); i++ {
		time.Sleep(100 * time.Millisecond)
	}
	if !running() {
		t.Fatalf("the welcome app's command didn't start the binary: %v", groupMembers(pgid))
	}
	if err := os.Rename(next, installed); err == nil {
		t.Fatal("Windows replaced a running binary")
	}
	release, _ := statFile(next)
	if err := replaceBinary(installed, next); err != nil {
		t.Fatal(err)
	}
	if now, err := statFile(installed); err != nil || !os.SameFile(now, release) || exists(next) {
		t.Errorf("the installed path doesn't hold the release: %v", err)
	}
	if !running() {
		t.Error("the welcome app stopped during the update")
	}
}
