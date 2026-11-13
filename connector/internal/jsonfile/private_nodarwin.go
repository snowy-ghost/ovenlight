//go:build !windows && !darwin

package jsonfile

import "os"

// listEntry is macOS's: other systems' folder checks read no access list there.
func listEntry(string, *os.File, bool) int { return -1 }
