package main

import (
	"time"

	"golang.org/x/sys/unix"
)

// sinceBoot is the time since the computer started, sleeps included, which macOS counts
// in CLOCK_MONOTONIC, or 0 when it can't be read. Windows has its own (swap_windows.go).
func sinceBoot() time.Duration {
	var ts unix.Timespec
	if unix.ClockGettime(unix.CLOCK_MONOTONIC, &ts) != nil {
		return 0
	}
	return time.Duration(ts.Nano())
}
