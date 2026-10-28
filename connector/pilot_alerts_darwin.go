package main

import "os/exec"

// sleepsWithLid is whether this Mac has an internal battery and sleeps when its lid
// closes. A check that fails counts as no: the sleep alert stays on.
func sleepsWithLid() bool {
	batt, err := exec.Command("/usr/bin/pmset", "-g", "batt").Output()
	if err != nil || !internalBattery(string(batt)) {
		return false
	}
	out, err := exec.Command("/usr/bin/pmset", "-g").Output()
	return err == nil && macSleepsWithLid(string(out), string(batt))
}
