//go:build !darwin && !linux && !windows

package main

import "time"

// sinceBoot is 0 where the connector can't read it: the wall clock stands in.
func sinceBoot() time.Duration { return 0 }
