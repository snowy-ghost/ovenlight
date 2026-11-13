//go:build !windows && !darwin

package jsonfile

import "os"

// listRefusal is macOS's: other systems' folder checks read no access list there.
func listRefusal(string, *os.File, bool) error { return nil }
