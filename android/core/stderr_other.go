//go:build !android || !cgo

package core

// Only on Android does gomobile hand stderr to the system log; host builds, for tests, keep it.
// Android vet without cgo, as CI runs it, compiles these too.
func silenceOutput() {}

// Host builds, for tests, keep a close's stacks to themselves.
func logClose(string) {}
