//go:build !darwin && !linux && !windows

package main

import "time"

// sinceBoot is 0 where the connector can't read it. No release is built for these
// platforms, and the mailbox's waits, on this clock, would never end there.
func sinceBoot() time.Duration { return 0 }
