//go:build !windows

package main

// ownSandbox is for Windows, whose sandboxes run programs as the owner.
func ownSandbox() string { return "" }
