//go:build !linux && !windows

package main

import "time"

func init() { portCheckLimit = 5 * time.Second } // lsofListen's timeout
