package main

import (
	"errors"
	"unsafe"

	"golang.org/x/sys/windows"
)

var getPwrCapabilities = windows.NewLazySystemDLL("powrprof.dll").NewProc("GetPwrCapabilities")

func init() {
	if dir, err := windows.GetSystemDirectory(); err == nil {
		systemDir = dir
	}
}

// sleepsWithLid is whether this computer has a lid and a battery that runs it, not a
// UPS's short-term one, and closing the lid while plugged in sleeps, hibernates or shuts it
// down.
func sleepsWithLid() (bool, error) {
	// SYSTEM_POWER_CAPABILITIES is 76 bytes: LidPresent at 2, SystemBatteriesPresent at
	// 30, and BatteriesAreShortTerm at 31.
	var caps [76]byte
	if err := getPwrCapabilities.Find(); err != nil {
		return false, err
	}
	// It returns a one-byte BOOLEAN: the rest of the register is whatever was there.
	if ok, _, err := getPwrCapabilities.Call(uintptr(unsafe.Pointer(&caps[0]))); byte(ok) == 0 {
		return false, errors.Join(errors.New("GetPwrCapabilities failed"), err)
	}
	if caps[2] == 0 || caps[30] == 0 || caps[31] != 0 {
		return false, nil
	}
	out, err := lidCommand(powercfgPath(), "/query", "SCHEME_CURRENT", "SUB_BUTTONS", "LIDACTION")
	return err == nil && windowsLidSleeps(out), err
}
