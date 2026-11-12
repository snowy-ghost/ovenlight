//go:build !windows

package main

import (
	"net"
	"os"
	"time"
)

// listenControl clears a stale socket and listens. The caller holds lockStateDir, so no
// other daemon is using it.
func listenControl(stateDir string) (net.Listener, error) {
	path := socketPath(stateDir)
	os.Remove(path)
	ln, err := net.Listen("unix", path)
	if err != nil {
		return nil, err
	}
	if err := os.Chmod(path, 0o600); err != nil {
		ln.Close()
		return nil, err
	}
	return ln, nil
}

// dialControl connects to the connector serving stateDir.
func dialControl(stateDir string, timeout time.Duration) (net.Conn, error) {
	return net.DialTimeout("unix", socketPath(stateDir), timeout)
}

// checkPeer accepts every control connection: the socket's mode and its directory's
// already keep other users out.
func checkPeer(net.Conn) error { return nil }

// ownSandbox is for Windows, where the socket can't keep a sandboxed process out.
func ownSandbox() string { return "" }
