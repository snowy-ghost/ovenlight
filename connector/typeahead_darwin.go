package main

import "golang.org/x/sys/unix"

// flushTerminalInput drops what was typed into the terminal and not read yet, as
// tcflush(fd, TCIFLUSH) does on macOS: TIOCFLUSH with FREAD (1).
func flushTerminalInput(fd uintptr) {
	unix.IoctlSetPointerInt(int(fd), unix.TIOCFLUSH, 1)
}
