package main

import (
	"bytes"
	"os"
	"os/exec"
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

// Ctrl-C at the hidden token prompt leaves the terminal showing what is typed, and the
// command ends as an interrupt ends it.
func TestSecretPromptRestoresTheTerminalOnCtrlC(t *testing.T) {
	if os.Getenv("OVENLIGHT_TEST_READ_SECRET") != "" { // the command, with the terminal as its own
		readSecret(os.NewFile(0, "terminal"), "Paste it here (it won't be shown): ")
		os.Exit(0)
	}
	typing, tty := openPTY(t)
	// A shell leads the terminal's session, since macOS takes the terminal away when its
	// leader exits, and says once the command ends whether the terminal shows typing.
	cmd := exec.Command("/bin/sh", "-c", `trap true INT; "$0" -test.run='^TestSecretPromptRestoresTheTerminalOnCtrlC$'; code=$?; `+
		`stty -a | tr ' ' '\n' | grep -qx echo && echo shows typing; echo exit $code`, os.Args[0])
	cmd.Env = append(os.Environ(), "OVENLIGHT_TEST_READ_SECRET=1")
	cmd.Stdin = tty
	var out, errOut bytes.Buffer
	cmd.Stdout, cmd.Stderr = &out, &errOut
	cmd.SysProcAttr = &syscall.SysProcAttr{Setsid: true, Setctty: true, Ctty: 0}
	if err := cmd.Start(); err != nil {
		t.Fatal(err)
	}
	for end := time.Now().Add(20 * time.Second); ; time.Sleep(20 * time.Millisecond) {
		if tio, err := unix.IoctlGetTermios(int(tty.Fd()), unix.TIOCGETA); err == nil && tio.Lflag&unix.ECHO == 0 {
			break // the prompt is up
		}
		if time.Now().After(end) {
			cmd.Process.Kill()
			cmd.Wait()
			t.Fatalf("the prompt never hid typing\n%s", errOut.String())
		}
	}
	typing.WriteString("\x03")
	cmd.Wait()
	if out.String() != "shows typing\nexit 130\n" {
		t.Errorf("%q\n%s", out.String(), errOut.String())
	}
}
