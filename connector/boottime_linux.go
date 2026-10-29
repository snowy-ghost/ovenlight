package main

import "golang.org/x/sys/unix"

// bootClock is the clock that counts sleeps: Linux's CLOCK_MONOTONIC doesn't.
const bootClock = unix.CLOCK_BOOTTIME
