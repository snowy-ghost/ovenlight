package main

import "golang.org/x/sys/unix"

// flushTerminalInput drops what was typed into the terminal and not read yet:
// tcflush(fd, TCIFLUSH).
func flushTerminalInput(fd uintptr) {
	unix.IoctlSetInt(int(fd), unix.TCFLSH, unix.TCIFLUSH)
}
