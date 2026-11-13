//go:build darwin || linux

package main

import (
	"time"

	"golang.org/x/sys/unix"
)

// sinceBoot is the time since the computer started, sleeps included, in bootClock, or 0
// when it can't be read, which no macOS or Linux the connector runs on gives: Go needs
// macOS 12 and Linux 3.2, and bootClock is in both. Windows has its own (swap_windows.go),
// and other systems none (boottime_other.go), which no release builds for.
func sinceBoot() time.Duration {
	var ts unix.Timespec
	if unix.ClockGettime(bootClock, &ts) != nil {
		return 0
	}
	return time.Duration(ts.Nano())
}
