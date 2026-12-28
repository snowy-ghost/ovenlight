package main

import (
	"io"
	"os"
	"strings"
)

// bootID names this boot: Linux's start times count from the boot, so with it a record
// from before a reboot can't match a process now.
var bootID = func() string { return readBootID("/proc/sys/kernel/random/boot_id") }

// readBootID reads at most 64 bytes: a boot ID is a UUID and a newline.
func readBootID(path string) string {
	f, err := os.Open(path)
	if err != nil {
		return ""
	}
	defer f.Close()
	id, _ := io.ReadAll(io.LimitReader(f, 64))
	return strings.TrimSpace(string(id))
}
