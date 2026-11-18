//go:build !linux && !windows

package main

import (
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"syscall"
	"testing"
	"time"
)

func init() { portCheckLimit = portCheckBound }

// The port check ends before a stop gives up on the start that makes it, so a stop never
// abandons a start that is only checking its port.
func TestThePortCheckEndsBeforeAStopAbandonsItsStart(t *testing.T) {
	if portCheckBound >= 2*stopGrace {
		t.Errorf("the port check can take %v, and a stop abandons a start after %v", portCheckBound, 2*stopGrace)
	}
}

// An lsof whose child holds its output after lsof is killed doesn't hold lsofListen past
// lsof's timeout and WaitDelay.
func TestLsofListenGivesUpOnAChildHoldingItsOutput(t *testing.T) {
	fakeLsofHoldingItsOutput(t)
	begin := time.Now()
	_, err := lsofListen(4317)
	took := time.Since(begin)
	if err == nil || !strings.Contains(err.Error(), "took longer") {
		t.Errorf("lsofListen = %v, want lsof's timeout", err)
	}
	if bound := lsofTimeout + lsofWaitDelay; took > bound+time.Second {
		t.Errorf("lsofListen took %v, want its bound, %v, and a little", took, bound)
	}
}

// fakeLsofHoldingItsOutput puts first on PATH an lsof that hangs, with a child holding its
// output for 30 s, and ends the child after the test.
func fakeLsofHoldingItsOutput(t *testing.T) {
	dir := t.TempDir()
	pidFile := filepath.Join(dir, "child.pid")
	script := "#!/bin/sh\n/bin/sleep 30 &\necho $! > '" + pidFile + "'\nexec /bin/sleep 30\n"
	if err := os.WriteFile(filepath.Join(dir, "lsof"), []byte(script), 0o755); err != nil {
		t.Fatal(err)
	}
	t.Setenv("PATH", dir+string(os.PathListSeparator)+os.Getenv("PATH"))
	t.Cleanup(func() {
		data, _ := os.ReadFile(pidFile)
		if pid, err := strconv.Atoi(strings.TrimSpace(string(data))); err == nil {
			syscall.Kill(pid, syscall.SIGKILL)
		}
	})
}
