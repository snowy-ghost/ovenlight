package main

import "golang.org/x/sys/windows"

// flushTerminalInput drops what was typed into the console and not read yet.
func flushTerminalInput(fd uintptr) {
	windows.FlushConsoleInputBuffer(windows.Handle(fd))
}
