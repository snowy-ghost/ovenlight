//go:build !linux

package main

// bootID is "" here: the start times tell boots apart.
var bootID = func() string { return "" }
