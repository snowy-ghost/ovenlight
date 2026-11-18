package main

import (
	"errors"
	"os"
	"os/exec"
	"strings"
	"testing"
	"time"
)

// A command in a sandbox that refuses it the network, as Codex's and Claude Code's do on
// macOS, can read the state folder but not connect to the control socket: it says the
// connector may be running, not that it isn't. It skips without sandbox-exec, or inside
// a sandbox that can't start another.
func TestSeatbeltDial(t *testing.T) {
	if state := os.Getenv("OVENLIGHT_TEST_SEATBELT_DIAL"); state != "" {
		_, err := callDaemon(state, "status", time.Second)
		os.Stdout.WriteString(err.Error())
		return
	}
	sandboxExec, err := exec.LookPath("sandbox-exec")
	if err != nil {
		t.Skip("no sandbox-exec")
	}
	state, err := os.MkdirTemp("", "ol") // short, for the control socket's path
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { os.RemoveAll(state) })
	ln, err := listenControl(socketPath(state))
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	if _, err := callDaemon(state, "status", time.Second); errors.Is(err, errDaemonDown) || errors.Is(err, errDaemonUnreachable) {
		t.Fatalf("outside the sandbox: %v", err)
	}
	cmd := exec.Command(sandboxExec, "-p", "(version 1)(allow default)(deny network*)", os.Args[0], "-test.run=^TestSeatbeltDial$")
	cmd.Env = append(os.Environ(), "OVENLIGHT_TEST_SEATBELT_DIAL="+state)
	out, err := cmd.CombinedOutput()
	if strings.Contains(string(out), "sandbox_apply") {
		t.Skipf("sandbox-exec can't start a sandbox here: %s", out)
	}
	if err != nil || !strings.HasPrefix(string(out), errDaemonUnreachable.Error()) {
		t.Errorf("in the sandbox (%v):\n%s\nwant: %s", err, out, errDaemonUnreachable)
	}
}
