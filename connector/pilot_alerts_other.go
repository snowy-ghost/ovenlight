//go:build !darwin && !linux && !windows

package main

// sleepsWithLid is false where the connector can't tell: the sleep alert stays on.
func sleepsWithLid() (bool, error) { return false, nil }
