//go:build !darwin && !linux && !windows

package main

// flushTerminalInput does nothing where the connector has no way to flush a terminal.
func flushTerminalInput(uintptr) {}
