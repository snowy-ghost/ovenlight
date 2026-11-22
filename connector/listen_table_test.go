//go:build linux || windows

package main

import (
	"errors"
	"net"
	"os"
	"os/exec"
	"testing"
	"time"
)

// Where reading the socket table is cheap, a start's port check reads it first and doesn't
// dial a port the table names a listener on: a dial to a free port takes Windows about two
// seconds to refuse. The port is held by the test, since only a listener sees a dial.
func TestAStartDialsNoPortTheTableNames(t *testing.T) {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	s := newSupervisors(t.TempDir())
	s.findEnv = func() ([]string, error) { return os.Environ(), nil }
	dialed := make(chan bool, 1)
	// The check has ended by the command's start: a dial it made is queued for Accept.
	s.startCmd = func(*exec.Cmd) error {
		ln.(*net.TCPListener).SetDeadline(time.Now().Add(time.Second))
		conn, err := ln.Accept()
		if err == nil {
			conn.Close()
		}
		select {
		case dialed <- err == nil:
		default:
		}
		return errors.New("the test starts no command")
	}
	defer s.close()
	s.apply([]App{{Name: "Coach", Slug: "coach", Port: ln.Addr().(*net.TCPAddr).Port, Run: "exit 0", Dir: t.TempDir()}})
	select {
	case got := <-dialed:
		if got {
			t.Error("a start dialed a port the socket table names a listener on")
		}
	case <-time.After(time.Minute):
		t.Fatal("the start never got to its command")
	}
}
