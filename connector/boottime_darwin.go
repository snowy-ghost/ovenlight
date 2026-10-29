package main

import "golang.org/x/sys/unix"

// bootClock is the clock that counts sleeps: macOS's CLOCK_MONOTONIC does.
const bootClock = unix.CLOCK_MONOTONIC
