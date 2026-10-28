package main

// sleepsWithLid is whether this Mac has an internal battery and sleeps when its lid
// closes, as doctor's sleepCheck reads it: a UPS isn't an internal battery, and sleep
// turned off outright (disablesleep) keeps the lid from sleeping the Mac.
func sleepsWithLid() (bool, error) {
	batt, err := lidCommand("/usr/bin/pmset", "-g", "batt")
	if err != nil || !internalBattery(batt) {
		return false, err
	}
	out, err := lidCommand("/usr/bin/pmset", "-g")
	return err == nil && !sleepDisabled(out), err
}
