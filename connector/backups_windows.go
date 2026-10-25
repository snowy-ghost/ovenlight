package main

// keepOutOfBackups does nothing: Windows has no mark its backup tools agree on.
func keepOutOfBackups(string) error { return nil }
