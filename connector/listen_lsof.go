//go:build !linux && !windows

package main

import (
	"context"
	"fmt"
	"os/exec"
	"strconv"
	"time"
)

const (
	lsofTimeout   = 5 * time.Second // lsof itself
	lsofWaitDelay = time.Second     // its output, after it exits or is killed
	// portCheckBound is the most runOnce's port check takes: accepts' dial, then listeners
	// when something answers.
	portCheckBound = lsofTimeout + lsofWaitDelay + acceptTimeout
)

// dialFirst has runOnce's port check dial the port before it asks lsof, and ask lsof only
// when something answers: lsof can be slow to die, and a refused dial here is instant.
const dialFirst = true

// lsofListen is lsof's `-F pcn` output for the TCP listeners on the port.
func lsofListen(port int) (string, error) {
	lsof, err := exec.LookPath("lsof")
	if err != nil {
		lsof = "/usr/sbin/lsof" // macOS keeps it outside a minimal PATH
	}
	// -b and -w keep lsof from stat calls that can block on a dead network mount, and the
	// timeout bounds it if one blocks anyway. Killing lsof doesn't end a child of its that
	// holds the output pipe, so the wait for the output gives up after the WaitDelay. No bound
	// holds in Start's fork and exec handshake, or while lsof sits in an uninterruptible kernel
	// wait (a hard NFS mount), which blocks the wait for the process before the WaitDelay applies.
	ctx, cancel := context.WithTimeout(context.Background(), lsofTimeout)
	defer cancel()
	cmd := exec.CommandContext(ctx, lsof, "-b", "-w", "-nP", "-iTCP:"+strconv.Itoa(port), "-sTCP:LISTEN", "-Fpcn")
	cmd.WaitDelay = lsofWaitDelay
	out, err := cmd.Output()
	if ctx.Err() != nil {
		return "", fmt.Errorf("lsof took longer than %d seconds", lsofTimeout/time.Second)
	}
	if err != nil && len(out) == 0 {
		// lsof exits 1 when nothing matches; that is "no listener", not a failure.
		if exitErr, ok := err.(*exec.ExitError); ok && exitErr.ExitCode() == 1 {
			return "", nil
		}
		return "", err
	}
	return string(out), nil
}

// listeners are what listens on the port.
func listeners(port int) ([]listener, error) {
	out, err := lsofListen(port)
	return parseListeners(out), err
}
