package main

import (
	"bytes"
	"os"
	"syscall"
	"testing"
	"time"
	"unsafe"

	"golang.org/x/sys/unix"
)

// openPTY opens a pseudo-terminal: tty is what the connector reads as its terminal, and
// typing is where the person's keys arrive from.
func openPTY(t *testing.T) (typing, tty *os.File) {
	t.Helper()
	m, err := os.OpenFile("/dev/ptmx", os.O_RDWR|syscall.O_NOCTTY, 0)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { m.Close() })
	if err := unix.IoctlSetInt(int(m.Fd()), unix.TIOCPTYGRANT, 0); err != nil {
		t.Fatal(err)
	}
	if err := unix.IoctlSetInt(int(m.Fd()), unix.TIOCPTYUNLK, 0); err != nil {
		t.Fatal(err)
	}
	var name [128]byte
	if _, _, e := syscall.Syscall(syscall.SYS_IOCTL, m.Fd(), unix.TIOCPTYGNAME, uintptr(unsafe.Pointer(&name[0]))); e != 0 {
		t.Fatal(e)
	}
	s, err := os.OpenFile(string(name[:bytes.IndexByte(name[:], 0)]), os.O_RDWR|syscall.O_NOCTTY, 0)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { s.Close() })
	return m, s
}

// typed reports whether tty has a whole line to read within wait.
func typed(tty *os.File, wait time.Duration) bool {
	fds := []unix.PollFd{{Fd: int32(tty.Fd()), Events: unix.POLLIN}}
	n, _ := unix.Poll(fds, int(wait/time.Millisecond))
	return n > 0
}

// On a real terminal, a line typed before a yes prompt is gone when the prompt reads, and
// a line typed after it is read.
func TestDiscardTypedAheadOnATerminal(t *testing.T) {
	typing, tty := openPTY(t)
	typing.WriteString("yes\n")
	if !typed(tty, 5*time.Second) {
		t.Fatal("the typed line never reached the terminal")
	}
	was := os.Stdin
	t.Cleanup(func() { os.Stdin = was })
	os.Stdin = tty
	discardTypedAhead()
	if typed(tty, 200*time.Millisecond) {
		t.Fatal("the line typed ahead is still there")
	}
	typing.WriteString("no\n")
	typed(tty, 5*time.Second)
	buf := make([]byte, 16)
	if n, err := tty.Read(buf); err != nil || string(buf[:n]) != "no\n" {
		t.Errorf("read %q, %v", buf[:n], err)
	}
}
