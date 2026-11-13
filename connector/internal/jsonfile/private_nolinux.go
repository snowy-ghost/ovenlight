//go:build !windows && !linux

package jsonfile

import "os"

// namedWriters is Linux's: other systems' folder checks read no POSIX access list.
func namedWriters(string, *os.File) bool { return false }
