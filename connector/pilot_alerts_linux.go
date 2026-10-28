package main

import "os"

// sleepsWithLid is whether this computer has a battery and systemd lets it suspend: Linux
// has no one place that says what its lid does, so a laptop counts as sleeping with it
// unless it's set up never to suspend, as always-on.md has a server do.
func sleepsWithLid() (bool, error) {
	battery, err := linuxBattery(os.DirFS("/sys/class/power_supply"))
	if err != nil || !battery {
		return false, err
	}
	return linuxSuspends(os.DirFS("/"))
}
