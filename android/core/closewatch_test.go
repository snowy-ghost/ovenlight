package core

import (
	"path/filepath"
	"runtime"
	"strings"
	"testing"
	"time"
)

// The stacks of a close end up in a bug report, so nothing personal may reach them,
// and a real runtime.Stack has to still read as function names.
func TestStackLinesKeepOnlyFunctionsAndFiles(t *testing.T) {
	lines := stackLines(`goroutine 7 [select, 3 minutes]:
tailscale.com/tsnet.(*Server).Close(0xc000123456, {0x1, 0x2}, ...)
	/Users/someone/src/tsnet/tsnet.go:12 +0x1d
created by tailscale.com/tsnet.(*Server).start in goroutine 5
	/Users/someone/src/tsnet/tsnet.go:40 +0x2f

goroutine 8 [select] {user: "alice@example.com"}:
tailscale.com/tsnet.(*Server).Close(0xc000999999, {0x3, 0x4}, ...)
	/Users/someone/src/tsnet/tsnet.go:12 +0x1d
created by tailscale.com/tsnet.(*Server).start in goroutine 6
	/Users/someone/src/tsnet/tsnet.go:40 +0x2f`)
	joined := strings.Join(lines, "\n")
	for _, secret := range []string{"someone", "alice", "0xc000", "+0x"} {
		if strings.Contains(joined, secret) {
			t.Errorf("%q in %q", secret, joined)
		}
	}
	want := "2x [select]: tailscale.com/tsnet.(*Server).Close tsnet.go:12 < created by tailscale.com/tsnet.(*Server).start tsnet.go:40"
	if joined != want {
		t.Errorf("got %q, want %q", joined, want)
	}

	buf := make([]byte, 1<<20)
	for _, line := range stackLines(string(buf[:runtime.Stack(buf, true)])) {
		if len(line) > 900 {
			t.Errorf("logcat would cut %d bytes", len(line))
		}
		if strings.Contains(line, "TestStackLines") {
			return
		}
	}
	t.Error("this test's own frame isn't in the real stacks")
}

// A close past its time writes the stacks from as it started and from as it waits, and a stuck log holds it up not at all.
func TestAHungCloseLogsItsStacks(t *testing.T) {
	limit, sink := closeWatchAfter, closeSink
	defer func() { closeWatchAfter, closeSink = limit, sink }()
	closeWatchAfter = time.Millisecond
	logged := make(chan string, 1000)
	release := make(chan struct{})
	closeSink = func(line string) {
		logged <- line
		<-release
	}
	next := func() string {
		select {
		case line := <-logged:
			return line
		case <-time.After(10 * time.Second):
			t.Fatal("nothing logged")
			return ""
		}
	}

	done := watchClose("hung", false)
	if line := next(); line != "hung: close is starting" {
		t.Fatalf("a hung close first logged %q", line)
	}
	returned := make(chan struct{})
	go func() {
		done()
		close(returned)
	}()
	select {
	case <-returned:
	case <-time.After(10 * time.Second):
		t.Fatal("the log held the close up")
	}
	close(release)
	var waiting, after bool
	for !waiting || !after {
		line := next()
		waiting = waiting || line == "hung: close is still waiting"
		after = after || strings.HasPrefix(line, "hung: close returned after ")
	}
}

// A close that returns in its time writes nothing: the stacks reach the phone's log only
// for one that hangs.
func TestACloseInItsTimeLogsNothing(t *testing.T) {
	sink := closeSink
	defer func() { closeSink = sink }()
	logged := make(chan string, 1000)
	closeSink = func(line string) { logged <- line }
	n, err := NewNode("quick", filepath.Join(t.TempDir(), "quick"), "test", "", "")
	if err != nil {
		t.Fatal(err)
	}
	n.Close()
	select {
	case line := <-logged:
		t.Errorf("a close in its time logged %q", line)
	case <-time.After(200 * time.Millisecond):
	}
}

// Ovenlight closes nodes together and again, so only a node's first close writes the stacks
// from as it started, under the node's ID.
func TestOnlyANodesFirstCloseLogsItsStartingStacks(t *testing.T) {
	limit, sink := closeWatchAfter, closeSink
	defer func() { closeWatchAfter, closeSink = limit, sink }()
	closeWatchAfter = time.Millisecond
	logged := make(chan string, 1000)
	closeSink = func(line string) { logged <- line }
	first, again := watchClose("first", false), watchClose("again", true)
	defer first()
	defer again()
	seen := map[string]bool{}
	for !seen["first: close is still waiting"] || !seen["again: close is still waiting"] {
		select {
		case line := <-logged:
			seen[line] = true
		case <-time.After(10 * time.Second):
			t.Fatal("a hung close logged nothing under its node's ID")
		}
	}
	if !seen["first: close is starting"] {
		t.Error("the first close didn't log its starting stacks")
	}
	if seen["again: close is starting"] {
		t.Error("the close of a closed node logged its starting stacks")
	}
}

// Close hands the watch its node's ID and whether the node was already closed: a hung first
// close logs the stacks from as it started, a second close of the same node doesn't.
func TestNodeCloseWatchesItselfAndOnlyTheFirstLogsItsStartingStacks(t *testing.T) {
	limit, sink := closeWatchAfter, closeSink
	defer func() { closeWatchAfter, closeSink = limit, sink }()
	closeWatchAfter = time.Millisecond
	logged := make(chan string, 1000)
	closeSink = func(line string) { logged <- line }
	n, err := NewNode("wired", filepath.Join(t.TempDir(), "wired"), "test", "", "")
	if err != nil {
		t.Fatal(err)
	}
	// Holding the node's lock stands in for a close that hangs.
	hang := func() (starting int) {
		n.mu.Lock()
		closed := make(chan struct{})
		go func() {
			n.Close()
			close(closed)
		}()
		for done := false; !done; {
			select {
			case line := <-logged:
				if line == "wired: close is starting" {
					starting++
				}
				done = line == "wired: close is still waiting"
			case <-time.After(10 * time.Second):
				t.Fatal("a hung Close logged nothing under its node's ID")
			}
		}
		n.mu.Unlock()
		<-closed
		for done := false; !done; {
			select {
			case line := <-logged:
				done = strings.HasPrefix(line, "wired: close returned after ")
			case <-time.After(10 * time.Second):
				t.Fatal("a hung Close never logged its return")
			}
		}
		return starting
	}
	if got := hang(); got != 1 {
		t.Errorf("the first Close logged its starting stacks %d times", got)
	}
	if got := hang(); got != 0 {
		t.Errorf("the Close of a closed node logged its starting stacks %d times", got)
	}
}
