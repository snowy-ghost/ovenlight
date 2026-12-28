package main

import "time"

// unheardChecks warns while Pilot Light's relay takes no check-in from this computer, so no
// Offline Alert would come, as status says it.
func unheardChecks(v *pilotView, now time.Time) []Check {
	line := unheardLine(v, now)
	if line == "" {
		return nil
	}
	return []Check{{ID: "offline-alert", Status: statusWarn, Message: line}}
}
