package main

// sleepsWithLid is whether this Mac has an internal battery and sleeps when its lid
// closes.
func sleepsWithLid() (bool, error) {
	batt, err := lidCommand("/usr/bin/pmset", "-g", "batt")
	if err != nil || !internalBattery(batt) {
		return false, err
	}
	out, err := lidCommand("/usr/bin/pmset", "-g")
	return err == nil && macSleepsWithLid(out, batt), err
}
