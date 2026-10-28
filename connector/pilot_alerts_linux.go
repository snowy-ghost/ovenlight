package main

import "os"

// sleepsWithLid is whether this computer has a battery: Linux has no one place that says
// what its lid does, so a laptop counts as sleeping with it.
func sleepsWithLid() (bool, error) { return linuxBattery(os.DirFS("/sys/class/power_supply")) }
