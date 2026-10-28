package main

// sleepsWithLid is whether this Mac has an internal battery and sleeps when its lid
// closes. A check that fails counts as no: the sleep alert stays on.
func sleepsWithLid() bool {
	batt, err := lidCommand("/usr/bin/pmset", "-g", "batt")
	if err != nil || !internalBattery(batt) {
		return false
	}
	out, err := lidCommand("/usr/bin/pmset", "-g")
	return err == nil && macSleepsWithLid(out, batt)
}
