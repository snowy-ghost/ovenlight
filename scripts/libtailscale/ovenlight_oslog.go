package main

// A close that hangs, or a silent node that only a close gets going again, leaves nothing to
// go on but the unified log of the phone it happened on, so this writes out where every
// goroutine is waiting as a close starts, and again past closeWatchAfter. The lines stay on
// the phone at a level a sysdiagnose keeps. Nothing here goes over the network, and they
// carry function names and source lines, nothing about the person.

/*
#include <os/log.h>
#include <stdlib.h>

static void ovenlight_log_close(const char *line) {
	os_log_with_type(os_log_create("com.snowyghost.ovenlight", "close"), OS_LOG_TYPE_DEFAULT, "%{public}s", line);
}
*/
import "C"

import (
	"bytes"
	"fmt"
	"path"
	"runtime"
	"strings"
	"sync/atomic"
	"time"
	"unsafe"
)

var (
	closeWatchAfter = 20 * time.Second
	closeSink       = func(line string) {
		c := C.CString(line)
		defer C.free(unsafe.Pointer(c))
		C.ovenlight_log_close(c)
	}
)

// watchClose starts the watch and returns what ends it. The first stacks are read here, before
// the close moves them, which waits on nothing but the runtime. They are written on goroutines
// of their own, so a log that sticks can't hold a close up, to the sink this close started
// with, which they never read again.
func watchClose() (done func()) {
	began := time.Now()
	sink := closeSink
	go logStacks(sink, "close is starting", readStacks())
	var late atomic.Bool
	watch := time.AfterFunc(closeWatchAfter, func() {
		late.Store(true)
		logStacks(sink, "close is still waiting", readStacks())
	})
	return func() {
		watch.Stop()
		if late.Load() {
			go sink(fmt.Sprintf("close returned after %s", time.Since(began).Round(time.Second)))
		}
	}
}

// readStacks returns whole lines only: one the buffer cuts would keep its arguments.
func readStacks() string {
	buf := make([]byte, 1<<20)
	n := runtime.Stack(buf, true)
	if n == len(buf) {
		n = bytes.LastIndexByte(buf, '\n') + 1
	}
	return string(buf[:n])
}

func logStacks(sink func(string), first, stacks string) {
	sink(first)
	for _, line := range stackLines(stacks) {
		sink(line)
	}
}

// stackLines reduces runtime.Stack's text to one or more lines per kind of goroutine, as
// "2x [select]: tsnet.(*Server).Close server.go:12 < ...", without arguments or directories,
// each short enough that os_log keeps it whole.
func stackLines(stacks string) []string {
	const maxLine = 900
	var order []string
	counts := map[string]int{}
	for _, g := range strings.Split(strings.TrimSpace(stacks), "\n\n") {
		lines := strings.Split(g, "\n")
		_, state, ok := strings.Cut(lines[0], "[")
		if !ok {
			continue
		}
		// Up to the bracket, past which the runtime prints any goroutine labels.
		state, _, _ = strings.Cut(state, "]")
		state, _, _ = strings.Cut(state, ",")
		var frames []string
		for _, line := range lines[1:] {
			if file, ok := strings.CutPrefix(line, "\t"); ok && len(frames) > 0 {
				file, _, _ = strings.Cut(file, " ")
				frames[len(frames)-1] += " " + path.Base(file)
			} else {
				if at := strings.LastIndexByte(line, '('); at > 0 && strings.HasSuffix(line, ")") {
					line = line[:at]
				}
				line, _, _ = strings.Cut(line, " in goroutine ")
				frames = append(frames, line)
			}
		}
		key := "[" + state + "]: " + strings.Join(frames, " < ")
		if counts[key] == 0 {
			order = append(order, key)
		}
		counts[key]++
	}
	var out []string
	for _, key := range order {
		line := fmt.Sprintf("%dx %s", counts[key], key)
		for len(line) > maxLine {
			out = append(out, line[:maxLine])
			line = "... " + line[maxLine:]
		}
		out = append(out, line)
	}
	return out
}
