//go:build unix

// The supervisor's tests drive sh scripts and Unix signals; supervise_windows_test.go
// covers what Windows does its own way.

package main

import (
	"bytes"
	"cmp"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"log"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"os/exec"
	"path/filepath"
	"reflect"
	"regexp"
	"runtime"
	"runtime/pprof"
	"slices"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"testing"
	"time"
	"unicode"

	"github.com/snowy-ghost/ovenlight/connector/internal/jsonfile"
)

// testSupervisors runs commands with this process's environment, skipping the login
// shell's startup files, and with short waits. dir is for the app to run in; the processes stop
// before it goes.
func testSupervisors(t *testing.T, timings superviseTimings) (s *supervisors, dir string) {
	t.Helper()
	captureLog(t)
	s, dir = newSupervisors(t.TempDir()), t.TempDir()
	s.timings = timings
	s.findEnv = func() ([]string, error) { return os.Environ(), nil }
	// Stamps in the log around a start's steps: probe's return to the command's start is
	// the port check, and the start's return to running is the process's record.
	probe, startCmd := s.probe, s.startCmd
	span := &portCheckSpans{t: t, begun: map[string]*time.Timer{}}
	s.probe = func(dir string) {
		probe(dir)
		log.Printf("probe returned for %s", dir)
		span.begin()
	}
	s.startCmd = func(cmd *exec.Cmd) error {
		span.end()
		log.Printf("startCmd began in %s", cmd.Dir)
		err := startCmd(cmd)
		log.Printf("startCmd returned %v", err)
		return err
	}
	t.Cleanup(span.close) // after s.close, which can wait on a start
	t.Cleanup(s.close)
	t.Cleanup(func() { log.Print("the test ended") })
	return s, dir
}

// portCheckLimit is the port check's bound where lsof makes the check (listen_lsof_test.go).
// Zero leaves the span unchecked, as on Linux, whose check reads /proc.
var portCheckLimit time.Duration

// portCheckSpans fails the test when a start stays between the probe's return and the
// command's start, which is runOnce's port check, a second past the check's bound. A timer
// fires it, so the stacks it logs show where the start sits.
type portCheckSpans struct {
	t      *testing.T
	mu     sync.Mutex
	closed bool
	begun  map[string]*time.Timer // by the goroutine starting the copy
}

func (c *portCheckSpans) begin() {
	id, at := goroutineID(), time.Now()
	c.mu.Lock()
	defer c.mu.Unlock()
	if !c.closed && portCheckLimit > 0 {
		c.begun[id] = time.AfterFunc(portCheckLimit+time.Second, func() { c.fire(id, at) })
	}
}

func (c *portCheckSpans) end() {
	id := goroutineID()
	c.mu.Lock()
	defer c.mu.Unlock()
	if timer, ok := c.begun[id]; ok {
		timer.Stop()
		delete(c.begun, id)
	}
}

func (c *portCheckSpans) fire(id string, at time.Time) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.closed || c.begun[id] == nil {
		return
	}
	delete(c.begun, id)
	var stacks strings.Builder
	pprof.Lookup("goroutine").WriteTo(&stacks, 2)
	if !strings.Contains(stackOf(stacks.String(), id), ").runOnce(") {
		return // a stop found it quitting, so it never got to the check
	}
	ps, err := exec.Command("ps", "-A", "-o", "pid,ppid,stat,etime,wchan,comm").Output()
	var lsofs []string
	for i, line := range strings.Split(string(ps), "\n") {
		if i == 0 || strings.Contains(line, "lsof") {
			lsofs = append(lsofs, line)
		}
	}
	c.t.Errorf("a start's port check ran %v past its bound, %v (goroutine %s)\nlsof processes (ps: %v):\n%s\nevery goroutine:\n%s",
		(time.Since(at) - portCheckLimit).Round(time.Millisecond), portCheckLimit, id, err, strings.Join(lsofs, "\n"), stacks.String())
}

// close stops the checks once the test's supervisors have stopped.
func (c *portCheckSpans) close() {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.closed = true
	for _, timer := range c.begun {
		timer.Stop()
	}
}

// goroutineID is the calling goroutine's number, as its stack names it.
func goroutineID() string {
	buf := make([]byte, 64)
	buf = buf[:runtime.Stack(buf, false)]
	id, _, _ := strings.Cut(strings.TrimPrefix(string(buf), "goroutine "), " ")
	return id
}

// stackOf is the goroutine's stack in a goroutine profile written at debug 2.
func stackOf(stacks, id string) string {
	for _, stack := range strings.Split(stacks, "\n\n") {
		if strings.HasPrefix(stack, "goroutine "+id+" [") {
			return stack
		}
	}
	return ""
}

// captureLog sends the connector's log, with microsecond times, to a buffer it prints when
// the test fails, so a wait that timed out shows what the supervisor did. Called again in
// the same test, it returns the same buffer.
func captureLog(t *testing.T) *lockedBuffer {
	t.Helper()
	if logs, ok := log.Writer().(*lockedBuffer); ok {
		return logs
	}
	logs, flags := &lockedBuffer{}, log.Flags()
	log.SetOutput(logs)
	log.SetFlags(log.LstdFlags | log.Lmicroseconds)
	t.Cleanup(func() {
		log.SetOutput(os.Stderr)
		log.SetFlags(flags)
		if t.Failed() {
			t.Logf("the connector's log:\n%s", logs.String())
		}
	})
	return logs
}

var quick = superviseTimings{minBackoff: 20 * time.Millisecond, maxBackoff: 80 * time.Millisecond, stableAfter: time.Hour, dialEvery: 10 * time.Millisecond, grace: 2 * time.Second, probeWait: time.Hour, goneEvery: time.Hour}

// startLimit is when a supervisor test calls a start hung: wide, so a loaded Mac's slowness
// doesn't fail a test. A port check that outruns its bound fails one sooner (portCheckSpans).
const startLimit = 60 * time.Second

// waitStart waits for what a supervisor's start brings about, within startLimit.
func waitStart(t *testing.T, cond func() bool, what string) {
	t.Helper()
	waitWithin(t, startLimit, cond, what)
}

func procStatus(s *supervisors, slug string) (ProcessStatus, bool) {
	st, ok := s.status()[slug]
	return st, ok
}

func appLog(s *supervisors, slug string) string {
	b, _ := os.ReadFile(filepath.Join(s.logDir, slug+".log"))
	return string(b)
}

// gone reports whether no process has this pid any more. A pid of 0 or less names a
// process group, the test's own for 0, so asking about one fails the test.
func gone(t *testing.T, pid int) bool {
	t.Helper()
	if pid <= 0 {
		t.Fatalf("gone(%d) asks about a process group, not a process", pid)
	}
	return errors.Is(syscall.Kill(pid, 0), syscall.ESRCH)
}

// readPID waits for the command to write a pid to the file.
func readPID(t *testing.T, path string) int {
	t.Helper()
	var pid int
	waitStart(t, func() bool {
		b, _ := os.ReadFile(path)
		pid, _ = strconv.Atoi(strings.TrimSpace(string(b)))
		return pid > 0
	}, "a pid in "+path)
	return pid
}

func TestSupervisorRunsTheCommandWithPortHostAndDir(t *testing.T) {
	s, dir := testSupervisors(t, quick)
	s.apply([]App{{Name: "Coach", Slug: "coach", Port: 4317, Run: `echo "port=$PORT host=$HOST dir=$(pwd -P)"; echo "stderr=$PORT" >&2; sleep 30`, Dir: dir}})
	real, _ := filepath.EvalSymlinks(dir)
	waitStart(t, func() bool { return strings.Contains(appLog(s, "coach"), "stderr=4317") }, "the app's output")
	out := appLog(s, "coach")
	if !strings.Contains(out, "port=4317 host=127.0.0.1 dir="+real+"\n") {
		t.Errorf("log:\n%s", out)
	}
	if !strings.Contains(out, "[ovenlight ") || !strings.Contains(out, "starting ") {
		t.Errorf("no start line in the log:\n%s", out)
	}
	if info, err := os.Stat(filepath.Join(s.logDir, "coach.log")); err != nil || info.Mode().Perm() != 0o600 {
		t.Errorf("log file: %v %v", info.Mode(), err)
	}
	st, ok := procStatus(s, "coach")
	if !ok || !st.Running || st.PID == 0 || st.Restarts != 0 || st.StartedAt.IsZero() {
		t.Fatalf("status = %+v", st)
	}
	start := time.Now()
	s.close()
	if time.Since(start) > 3*time.Second { // a loaded -race run is slow
		t.Errorf("stopping a process that takes SIGTERM took %v", time.Since(start))
	}
	if !gone(t, st.PID) {
		t.Error("the process outlived the stop")
	}
	if !strings.Contains(appLog(s, "coach"), "stopped (signal: terminated)") {
		t.Errorf("log:\n%s", appLog(s, "coach"))
	}
}

// A Python app's output reaches the log as it prints, unless the person set it otherwise.
func TestSupervisorSetsWhatPythonPrints(t *testing.T) {
	for _, tc := range []struct{ own, want string }{{"", "[1]"}, {"PYTHONUNBUFFERED=", "[]"}} {
		s, dir := testSupervisors(t, quick)
		s.findEnv = func() ([]string, error) {
			env := slices.DeleteFunc(os.Environ(), func(v string) bool { return strings.HasPrefix(v, "PYTHONUNBUFFERED=") })
			if tc.own != "" {
				env = append(env, tc.own)
			}
			return env, nil
		}
		s.apply([]App{{Name: "Coach", Slug: "coach", Port: 4317, Run: `echo "unbuffered [$PYTHONUNBUFFERED]"; sleep 30`, Dir: dir}})
		waitStart(t, func() bool { return strings.Contains(appLog(s, "coach"), "]\n") }, "the app's output")
		if out := appLog(s, "coach"); !strings.Contains(out, "unbuffered "+tc.want+"\n") {
			t.Errorf("with %q of the person's own, log:\n%s", tc.own, out)
		}
		s.close()
	}
	if env := pythonEnv("windows"); !slices.Contains(env, "PYTHONIOENCODING=:backslashreplace") {
		t.Errorf("Windows: %q", env)
	}
	if env := pythonEnv("darwin"); len(env) != 1 {
		t.Errorf("a Mac: %q", env)
	}
}

// A process that exits at once is started again after a wait that doubles up to the
// cap, never in a hot loop.
func TestSupervisorBacksOff(t *testing.T) {
	s, dir := testSupervisors(t, quick)
	s.apply([]App{{Name: "Coach", Slug: "coach", Port: 4317, Run: "exit 3", Dir: dir}})
	waitStart(t, func() bool { st, _ := procStatus(s, "coach"); return st.Restarts >= 4 }, "four restarts")
	out := appLog(s, "coach")
	for _, want := range []string{"exited (exit status 3); starting it again in 20ms", "in 40ms", "in 80ms"} {
		if !strings.Contains(out, want) {
			t.Errorf("log lacks %q:\n%s", want, out)
		}
	}
	if strings.Contains(out, "in 160ms") {
		t.Errorf("the wait went past the cap:\n%s", out)
	}
	if st, _ := procStatus(s, "coach"); st.LastExit != "exit status 3" || st.LastExitAt.IsZero() {
		t.Errorf("status = %+v", st)
	}
}

// A process that stayed up a while and served on its port is working, so its next exit
// waits the least again. One that stayed up as long without serving, such as a build
// that fails before the server starts, waits longer each time, also while another
// process holds the port.
func TestSupervisorBackoffStartsOverAfterAGoodRun(t *testing.T) {
	timings := quick
	timings.stableAfter = 50 * time.Millisecond
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	port := ln.Addr().(*net.TCPAddr).Port
	ln.Close()
	exe, _ := os.Executable()
	signals := t.TempDir()
	t.Setenv("OVENLIGHT_TEST_SERVE", signals) // the apps get this process's environment
	s, dir := testSupervisors(t, timings)
	s.apply([]App{{Name: "Coach", Slug: "coach", Port: port, Run: shellQuote(exe) + " " + serveCommand, Dir: dir}})
	for restarts := 1; restarts <= 2; restarts++ {
		// Each copy ends once it served stableAfter from when the supervisor saw it serve:
		// it connected, and watchServing, which returns only then or once the copy exits,
		// has returned. However slow lsof is, the copy serves until then.
		waitStart(t, func() bool {
			st, _ := procStatus(s, "coach")
			_, err := os.Stat(filepath.Join(signals, "dialed"))
			return err == nil && st.Running && !goroutineIn("(*supervisor).watchServing(")
		}, "the supervisor to see the copy serve")
		time.Sleep(timings.stableAfter)
		if err := os.WriteFile(filepath.Join(signals, "exit"), nil, 0o600); err != nil {
			t.Fatal(err)
		}
		waitStart(t, func() bool { st, _ := procStatus(s, "coach"); return st.Restarts >= restarts }, "a restart")
	}
	if out := appLog(s, "coach"); strings.Contains(out, "in 40ms") || !strings.Contains(out, "in 20ms") {
		t.Errorf("serving: log:\n%s", out)
	}
	s.close()

	ln, err = net.Listen("tcp", "127.0.0.1:"+strconv.Itoa(port)) // another process, as far as the dial can tell
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	s, dir = testSupervisors(t, timings)
	s.apply([]App{{Name: "Coach", Slug: "coach", Port: port, Run: "sleep 0.1; exit 1", Dir: dir}})
	waitStart(t, func() bool { st, _ := procStatus(s, "coach"); return st.Restarts >= 2 }, "two restarts")
	if out := appLog(s, "coach"); !strings.Contains(out, "in 20ms") || !strings.Contains(out, "in 40ms") {
		t.Errorf("not serving: log:\n%s", out)
	}
}

// A failed run that took long, such as a build, waits several times its length, so the
// computer isn't building all day, and an app whose port the command doesn't hold is asked
// less and less often whether it serves. One that served first waits as a short run does, or
// starts over once it served for a minute.
func TestSupervisorIsQuietAboutLongRuns(t *testing.T) {
	for _, tc := range []struct {
		wait, ran, served time.Duration
		elsewhere         bool
		want, next        time.Duration
	}{
		{time.Minute, 2 * time.Second, 0, false, time.Minute, time.Minute},
		{time.Second, 30 * time.Second, 0, false, 150 * time.Second, 2 * time.Second},
		{time.Minute, 4 * time.Minute, 0, false, 15 * time.Minute, time.Minute},
		{time.Second, 4 * time.Minute, 30 * time.Second, false, time.Second, 2 * time.Second},
		{8 * time.Second, 4 * time.Minute, 30 * time.Second, false, 8 * time.Second, 16 * time.Second},
		{4 * time.Minute, 4 * time.Minute, 30 * time.Second, false, 210 * time.Second, 210 * time.Second}, // as long as it took to serve
		{4 * time.Minute, 2 * time.Second, 0, false, time.Minute, time.Minute},                            // the build isn't needed any more
		{time.Minute, 4 * time.Minute, time.Minute, false, time.Second, 2 * time.Second},
		{time.Second, 30 * time.Second, 0, true, 150 * time.Second, 2 * time.Second},
		{time.Minute, 4 * time.Minute, 0, true, 5 * time.Minute, time.Minute},
		{time.Second, 72 * time.Hour, 0, true, time.Second, 2 * time.Second}, // an app that worked, though its port wasn't seen
	} {
		if got, next := defaultTimings.restartIn(tc.wait, tc.ran, tc.served, tc.elsewhere); got != tc.want || next != tc.next {
			t.Errorf("a run of %s, waiting %s, served %s, answered elsewhere %v: %s then %s, want %s then %s", tc.ran, tc.wait, tc.served, tc.elsewhere, got, next, tc.want, tc.next)
		}
	}
	asks, slowest := 0, time.Duration(0)
	for every, ran := defaultTimings.dialEvery, time.Duration(0); ran < time.Hour; every = defaultTimings.askAgain(every, ran, true) {
		if ran += every; ran <= time.Minute && every != 2*time.Second {
			t.Errorf("asked after %s in the first minute", every)
		}
		asks, slowest = asks+1, max(slowest, every)
	}
	if asks > 100 || slowest != time.Minute {
		t.Errorf("asked %d times in an hour, at most %s apart", asks, slowest)
	}

	timings := quick
	timings.longBackoff = time.Minute
	s, dir := testSupervisors(t, timings)
	s.apply([]App{{Name: "Coach", Slug: "coach", Port: freePort(t), Run: "sleep 0.3; exit 1", Dir: dir}})
	waitStart(t, func() bool { return strings.Contains(appLog(s, "coach"), "starting it again in ") }, "the run to end")
	if out := appLog(s, "coach"); !regexp.MustCompile(`starting it again in \d+s`).MatchString(out) {
		t.Errorf("log:\n%s", out)
	}
}

// A command that builds, serves a moment and crashes, over and over, isn't building all day:
// its first crash starts it again in a second, and each later one waits twice as long, up to
// a minute, or to as long as the build takes if that's longer. It is seen to serve however
// long it builds. The hour is made up, and only the waits and the asks are the supervisor's
// own.
func TestSupervisorWaitsLongerForABuildWhoseAppCrashes(t *testing.T) {
	const serves = 5 * time.Second
	for _, tc := range []struct {
		build time.Duration
		most  int // runs in the hour
		waits []time.Duration
	}{
		{30 * time.Second, 42, []time.Duration{32 * time.Second, time.Minute, time.Minute}},
		{90 * time.Second, 23, []time.Duration{32 * time.Second, 64 * time.Second, 90 * time.Second, 90 * time.Second}},
		{4 * time.Minute, 11, []time.Duration{32 * time.Second, 64 * time.Second, 128 * time.Second, 4 * time.Minute, 4 * time.Minute}},
	} {
		runs, wait := 0, defaultTimings.minBackoff
		var pauses []time.Duration
		for now := time.Duration(0); now < time.Hour; runs++ {
			ran, served := tc.build+serves, time.Duration(0)
			for every, at := defaultTimings.dialEvery, defaultTimings.dialEvery; at < ran; at += every {
				if at >= tc.build {
					served = ran - at
					break
				}
				every = defaultTimings.askAgain(every, at, false)
			}
			var pause time.Duration
			pause, wait = defaultTimings.restartIn(wait, ran, served, false)
			pauses = append(pauses, pause)
			now += ran + pause
		}
		t.Logf("a build of %s: %d runs in the hour", tc.build, runs)
		want := append([]time.Duration{time.Second, 2 * time.Second, 4 * time.Second, 8 * time.Second, 16 * time.Second}, tc.waits...)
		if runs > tc.most || len(pauses) < len(want) || !slices.Equal(pauses[:len(want)], want) {
			t.Errorf("a build of %s ran %d times in the hour, want at most %d, with waits of %s", tc.build, runs, tc.most, pauses)
		}
	}
}

// How long a run served leaves out what came before it did, such as a build.
func TestServingIsCountedFromWhenItsSeen(t *testing.T) {
	exe, _ := os.Executable()
	signals, dir := t.TempDir(), t.TempDir()
	p := &supervisor{app: App{Name: "Coach", Slug: "coach", Port: freePort(t), Run: "sleep 1; " + shellQuote(exe) + " " + serveCommand, Dir: dir}, t: quick,
		env:     func() ([]string, string) { return append(os.Environ(), "OVENLIGHT_TEST_SERVE="+signals), "" },
		command: shellCommand, start: (*exec.Cmd).Start, probe: func(string) {}, out: io.Discard, record: filepath.Join(dir, "coach.pid"),
		logf: t.Logf, quit: make(chan struct{}), done: make(chan struct{})}
	go func() {
		defer os.WriteFile(filepath.Join(signals, "exit"), nil, 0o600)
		for limit := time.Now().Add(startLimit); time.Now().Before(limit); time.Sleep(10 * time.Millisecond) {
			if _, err := os.Stat(filepath.Join(signals, "dialed")); err == nil && !goroutineIn("(*supervisor).watchServing(") {
				return
			}
		}
	}()
	began := time.Now()
	why, served, _, _ := p.runOnce()
	if ran := time.Since(began); served <= 0 || served > ran-time.Second {
		t.Errorf("a run of %s that %s, a second of it before it served, counts as serving %s", ran, why, served)
	}
}

// An app that served and then crashed starts again soon, however long it had run. While
// something else answers on the port, as with an app in a container, a run that ended waits
// no longer than elsewhereBackoff.
func TestSupervisorWaitsLessForAnAppThatServed(t *testing.T) {
	timings := quick
	timings.longBackoff, timings.elsewhereBackoff = time.Minute, time.Second
	exe, _ := os.Executable()
	signals := t.TempDir()
	t.Setenv("OVENLIGHT_TEST_SERVE", signals) // the apps get this process's environment
	s, dir := testSupervisors(t, timings)
	s.apply([]App{{Name: "Coach", Slug: "coach", Port: freePort(t), Run: shellQuote(exe) + " " + serveCommand, Dir: dir}})
	waitStart(t, func() bool {
		st, _ := procStatus(s, "coach")
		_, err := os.Stat(filepath.Join(signals, "dialed"))
		return err == nil && st.Running && time.Since(st.StartedAt) >= 500*time.Millisecond && !goroutineIn("(*supervisor).watchServing(")
	}, "the supervisor to see the copy serve")
	if err := os.WriteFile(filepath.Join(signals, "exit"), nil, 0o600); err != nil {
		t.Fatal(err)
	}
	waitStart(t, func() bool { return strings.Contains(appLog(s, "coach"), "starting it again in ") }, "the crash")
	if out := appLog(s, "coach"); !strings.Contains(out, "starting it again in 20ms") {
		t.Errorf("served: log:\n%s", out)
	}
	s.close()

	ln, err := net.Listen("tcp", "127.0.0.1:0") // the container's, as far as the supervisor can tell
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	s, dir = testSupervisors(t, timings)
	s.apply([]App{{Name: "Coach", Slug: "coach", Port: ln.Addr().(*net.TCPAddr).Port, Run: "sleep 2; exit 1", Dir: dir}})
	waitStart(t, func() bool { return strings.Contains(appLog(s, "coach"), "starting it again in ") }, "the run to end")
	if out := appLog(s, "coach"); !strings.Contains(out, "starting it again in 1s") {
		t.Errorf("answered elsewhere: log:\n%s", out)
	}
}

// goneTimings start an app again soon after its port is gone.
var goneTimings = func() superviseTimings { t := quick; t.goneEvery = 10 * time.Millisecond; return t }()

// A watch command, such as node --watch or uvicorn --reload, outlives the app it runs. Once
// the app has served and nothing has answered on its port for long, it's started again.
func TestSupervisorStartsAnAppWhosePortIsGoneAgain(t *testing.T) {
	exe, _ := os.Executable()
	signals := t.TempDir()
	t.Setenv("OVENLIGHT_TEST_SERVE", signals) // the apps get this process's environment
	s, dir := testSupervisors(t, goneTimings)
	s.apply([]App{{Name: "Coach", Slug: "coach", Port: freePort(t), Run: "trap 'echo closing; exit 0' TERM; " + shellQuote(exe) + " " + serveCommand + "; sleep 600 & wait", Dir: dir}})
	waitStart(t, func() bool {
		_, err := os.Stat(filepath.Join(signals, "dialed"))
		return err == nil && !goroutineIn("(*supervisor).watchServing(")
	}, "the supervisor to see the copy serve")
	first, _ := procStatus(s, "coach")
	if err := os.WriteFile(filepath.Join(signals, "exit"), nil, 0o600); err != nil {
		t.Fatal(err)
	}
	waitStart(t, func() bool { st, _ := procStatus(s, "coach"); return st.Restarts == 1 && st.Running }, "the next start")
	if !gone(t, first.PID) {
		t.Error("the watch command outlived the restart")
	}
	want := fmt.Sprintf("nothing has answered on port %d for 3 minutes, so it's starting again\nclosing\n", s.procs["coach"].app.Port)
	if out := appLog(s, "coach"); !strings.Contains(out, want) { // an ordinary stop, which the app can answer
		t.Errorf("log:\n%s", out)
	}
}

// An app that crashes soon after each start, under a command that outlives it, waits longer
// each time: the minutes its port was empty aren't time it served.
func TestSupervisorBacksOffAnAppWhosePortKeepsGoing(t *testing.T) {
	exe, _ := os.Executable()
	signals := t.TempDir()
	t.Setenv("OVENLIGHT_TEST_SERVE", signals)
	timings := goneTimings
	timings.goneEvery = 100 * time.Millisecond
	timings.stableAfter = goneAsks * timings.goneEvery // less than a run lasts, more than it serves
	s, dir := testSupervisors(t, timings)
	s.apply([]App{{Name: "Coach", Slug: "coach", Port: freePort(t), Run: "trap 'exit 0' TERM; " + shellQuote(exe) + " " + serveCommand + "; sleep 600 & wait", Dir: dir}})
	for restarts := 1; restarts <= 2; restarts++ {
		waitStart(t, func() bool {
			_, err := os.Stat(filepath.Join(signals, "dialed")) // the goroutine alone could be the test before's, ending
			return err == nil && goroutineIn("(*supervisor).watchGone(")
		}, "the supervisor to see the copy serve")
		if err := os.WriteFile(filepath.Join(signals, "exit"), nil, 0o600); err != nil {
			t.Fatal(err)
		}
		waitStart(t, func() bool { return strings.Count(appLog(s, "coach"), "; starting it again in ") == restarts }, "a restart")
	}
	if out := appLog(s, "coach"); !strings.Contains(out, "again in 20ms\n") || !strings.Contains(out, "again in 40ms\n") {
		t.Errorf("log:\n%s", out)
	}
}

// An app that never served isn't started again for its port, and neither is one that
// still prints, such as a migration or a long build, however long the port is gone.
func TestSupervisorLeavesAnAppThatIsStillStarting(t *testing.T) {
	exe, _ := os.Executable()
	signals := t.TempDir()
	t.Setenv("OVENLIGHT_TEST_SERVE", signals)
	timings := goneTimings
	timings.goneEvery = 250 * time.Millisecond // the app prints far more often, on a loaded computer too
	s, dir := testSupervisors(t, timings)
	s.apply([]App{{Name: "Notes", Slug: "notes", Port: freePort(t), Run: "sleep 600", Dir: dir},
		{Name: "Coach", Slug: "coach", Port: freePort(t), Run: shellQuote(exe) + " " + serveCommand + "; while :; do echo migrating; sleep 0.1; done", Dir: dir}})
	waitStart(t, func() bool {
		_, err := os.Stat(filepath.Join(signals, "dialed"))
		return err == nil && goroutineIn("(*supervisor).watchGone(")
	}, "the supervisor to see the copy serve")
	if err := os.WriteFile(filepath.Join(signals, "exit"), nil, 0o600); err != nil {
		t.Fatal(err)
	}
	waitStart(t, func() bool { return strings.Contains(appLog(s, "coach"), "migrating\n") }, "the app to print")
	time.Sleep(2 * goneAsks * timings.goneEvery)
	for _, slug := range []string{"coach", "notes"} {
		if st, _ := procStatus(s, slug); st.Restarts != 0 || !st.Running || strings.Contains(appLog(s, slug), "nothing has answered") {
			t.Errorf("%s: %+v, log:\n%s", slug, st, appLog(s, slug))
		}
	}
}

// Only asks in a row with nothing on the port and nothing printed count.
func TestPortGoneCountsAsksInARow(t *testing.T) {
	g := portGone{}
	ask := func(times int, gone bool, printed int64) (due bool) {
		for range times {
			due = g.ask(gone, printed) || due
		}
		return due
	}
	if ask(goneAsks-1, true, 7) || ask(1, false, 7) || ask(goneAsks-1, true, 7) {
		t.Error("an app that came back in time is due a restart")
	}
	if ask(1, true, 8) || ask(goneAsks-1, true, 8) {
		t.Error("an app that printed is due a restart")
	}
	if !ask(1, true, 8) {
		t.Errorf("%d asks in a row with nothing there call for no restart", goneAsks)
	}
	if every := defaultTimings.goneEvery; every*goneAsks != goneAfter || goneAfter != 3*time.Minute {
		t.Errorf("%d asks %s apart aren't %s", goneAsks, every, goneAfter)
	}
}

// A stuck app whose queue of connections is full lets a new one wait, which isn't an empty
// port: that app is never started again by itself.
func TestAFullQueueIsNotAPortWithNothingOnIt(t *testing.T) {
	port := stuckApp(t)
	if nothingListens(port) {
		t.Error("a stuck app's port counts as one with nothing on it")
	}
	if !nothingListens(freePort(t)) {
		t.Error("a free port counts as one with something on it")
	}
}

// A slow app and a stuck one look alike from outside, so the check says what it saw and
// what to do for each, in the words of whoever reads it. One whose queue is full isn't
// said to have nothing on its port, which sends an agent off to change code that is fine.
func TestChecksTellAStuckAppFromAMissingOne(t *testing.T) {
	defer func(c *http.Client) { appClient = c }(appClient)
	appClient = &http.Client{Timeout: time.Second, CheckRedirect: appClient.CheckRedirect}
	release := make(chan struct{})
	silent := appServer(t, func(http.ResponseWriter, *http.Request) { <-release })
	defer close(release)
	full := App{Name: "Coach", Slug: "coach", Port: stuckApp(t)}
	fullSays := fmt.Sprintf("something listens on 127.0.0.1:%d but takes no new connections, so Coach is probably stuck", full.Port)
	for _, tc := range []struct {
		app      App
		run      string
		says     string
		fix, mcp string
	}{
		{silent, "npm start", "Coach took the connection but didn't send its start page within 1 second",
			"If it's only slow, answer the start page at once and do the slow work after. If it's stuck, run ovenlight restart coach.",
			"If it's only slow, answer the start page at once and do the slow work after. If it's stuck, call restart_app."},
		{silent, "", "Coach took the connection but didn't send its start page within 1 second",
			"If it's only slow, answer the start page at once and do the slow work after. If it's stuck, stop it and start it again.", ""},
		{full, "npm start", fullSays, "If it doesn't answer in a minute, run ovenlight restart coach.", "If it doesn't answer in a minute, call restart_app."},
		{full, "", fullSays, "If it doesn't answer in a minute, stop it and start it again.", ""},
	} {
		tc.app.Run = tc.run
		checks := appChecks(tc.app, "", plain)
		c := findCheck(t, checks, "upstream")
		if c.Status != statusFail || c.Message != tc.says || c.Fix != tc.fix {
			t.Errorf("run %q: %+v", tc.run, c)
		}
		if tc.app.Port == full.Port && findID(checks, "port-listening") != nil {
			t.Errorf("a full queue: %+v", checks)
		}
		personFixes(&paths{}, checks, tc.app, "")
		if c := findCheck(t, checks, "upstream"); c.Fix != cmp.Or(tc.mcp, tc.fix) || c.Actor != actorAgent {
			t.Errorf("run %q, for the MCP server: %+v", tc.run, c)
		}
	}
	if c := upstreamCheck(full, "", plain); c.Message != fullSays { // as status asks it
		t.Errorf("status, a full queue: %+v", c)
	}
}

// The first page after a start can wait for a database or a model, so publish gives it
// longer than the checks do, and says what it waits for.
func TestPublishGivesTheFirstPageLonger(t *testing.T) {
	defer func(c *http.Client, late time.Duration) { appClient, lateAfter = c, late }(appClient, lateAfter)
	appClient = &http.Client{Timeout: 500 * time.Millisecond, CheckRedirect: appClient.CheckRedirect}
	lateAfter = 10 * time.Millisecond
	s, dir := testSupervisors(t, quick)
	p := fakeConnector(t, s, dir)
	var warm atomic.Bool
	app := appServer(t, func(w http.ResponseWriter, r *http.Request) {
		if !warm.Load() {
			time.Sleep(3 * appClient.Timeout)
			warm.Store(true)
		}
		goodApp(t)(w, r)
	})
	var said []string
	res, err := publishApp(p, app, nil, nil, false, plain, func(line string) { said = append(said, line) })
	if err != nil {
		t.Fatal(err)
	}
	if c := findID(res.Problems, "upstream"); c != nil {
		t.Errorf("%+v", c)
	}
	if want := fmt.Sprintf("waiting for Coach to answer on 127.0.0.1:%d", app.Port); !slices.Equal(said, []string{want}) {
		t.Errorf("said %q, want %q", said, want)
	}
}

// stuckApp is the port of a listener that takes no connection, with its queue full.
func stuckApp(t *testing.T) int {
	t.Helper()
	fd, err := syscall.Socket(syscall.AF_INET, syscall.SOCK_STREAM, 0)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { syscall.Close(fd) })
	if err := errors.Join(syscall.Bind(fd, &syscall.SockaddrInet4{Addr: [4]byte{127, 0, 0, 1}}), syscall.Listen(fd, 1)); err != nil {
		t.Fatal(err)
	}
	name, err := syscall.Getsockname(fd)
	if err != nil {
		t.Fatal(err)
	}
	port := name.(*syscall.SockaddrInet4).Port
	for range 20 {
		conn, err := net.DialTimeout("tcp", "127.0.0.1:"+strconv.Itoa(port), 200*time.Millisecond)
		if err != nil {
			return port
		}
		t.Cleanup(func() { conn.Close() })
	}
	t.Fatal("the queue never filled")
	return 0
}

// While the connector waits long to start a command again, status says how to start it now.
func TestStatusOfALongWait(t *testing.T) {
	timings := quick
	timings.longBackoff = time.Hour
	s, dir := testSupervisors(t, timings)
	app := App{Name: "Coach", Slug: "coach", Port: freePort(t), Run: "sleep 0.1; exit 1", Dir: dir}
	s.apply([]App{app})
	waitStart(t, func() bool { return strings.Contains(appLog(s, "coach"), "starting it again in ") }, "the run to end")
	st, _ := procStatus(s, "coach")
	line := func() string {
		return processLine(appStatus{NodeStatus: NodeStatus{appInfo: app.view()}, Process: &st})
	}
	if wait := time.Until(st.StartsAt); wait <= 0 || wait > time.Minute || !strings.HasPrefix(line(), "not running, starting again shortly, last exit (exit status 1) at ") {
		t.Errorf("a wait of %s: %q", wait, line())
	}
	st.StartsAt = time.Now().Add(10 * time.Minute)
	if got := line(); !strings.HasPrefix(got, "not running, last exit (exit status 1) at ") || !strings.HasSuffix(got, ". ovenlight restart coach starts it now") {
		t.Errorf("a wait of 10 minutes: %q", got)
	}
}

// The copy serves only from a listener of its own on 127.0.0.1: another program that
// answers there, such as AirPlay Receiver on 5000, doesn't count.
func TestCopyServes(t *testing.T) {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	port := ln.Addr().(*net.TCPAddr).Port
	if all, err := listeners(port); err != nil || !slices.ContainsFunc(all, func(l listener) bool { return l.pid == os.Getpid() }) {
		t.Skipf("lsof doesn't show this process listening (%v): %v", err, all)
	}
	other := exec.Command("sleep", "30") // a copy that hasn't bound yet
	newProcessGroup(other)
	if err := other.Start(); err != nil {
		t.Fatal(err)
	}
	defer func() { other.Process.Kill(); other.Wait() }()
	if copyServes(port, other.Process.Pid) {
		t.Error("another process's listener counts as the copy's")
	}
	if !copyServes(port, processGroup(os.Getpid())) {
		t.Error("the copy's own listener doesn't count")
	}
	ln.Close()
	if copyServes(port, processGroup(os.Getpid())) {
		t.Error("nothing listens, yet it serves")
	}
}

// The command runs with sh in the login shell's environment. While no read has worked,
// the connector's own serves, which the app's log and envError say, with the fix, and each
// start reads it again, so a read that failed at login heals by itself. Once one has
// worked, it is read only at an apply that starts a command and at a restart: a process
// started again gets the one read last, and a failed read keeps it.
func TestSupervisorRunsInTheLoginShellsEnvironment(t *testing.T) {
	t.Setenv("SHELL", "/bin/sh")
	home := t.TempDir()
	localBin := filepath.Join(home, ".local", "bin")
	if err := os.MkdirAll(localBin, 0o755); err != nil {
		t.Fatal(err)
	}
	t.Setenv("HOME", home)
	s, dir := testSupervisors(t, quick)
	var reads atomic.Int32
	var login atomic.Pointer[[]string] // nil: the read fails
	s.findEnv = func() ([]string, error) {
		reads.Add(1)
		if env := login.Load(); env != nil {
			return *env, nil
		}
		return nil, errors.New("/bin/zsh took over 10s to start")
	}
	setLogin := func(vars ...string) {
		env := append([]string{"PATH=" + os.Getenv("PATH"), "PORT=1", "HOST=0.0.0.0", "PWD=/"}, vars...)
		login.Store(&env)
	}
	t.Setenv("OWN", "connector")
	app := App{Name: "Coach", Slug: "coach", Port: 4317, Run: `echo "foo=$FOO own=$OWN port=$PORT host=$HOST pwd=$PWD"; exit 1`, Dir: dir}
	since := 0
	logged := func(line string) bool {
		return strings.Contains(appLog(s, "coach")[since:], line+" port=4317 host=127.0.0.1 pwd="+dir+"\n")
	}
	restarts := func() int { st, _ := procStatus(s, "coach"); return st.Restarts }
	s.apply([]App{app})
	waitStart(t, func() bool { return restarts() >= 2 && logged("foo= own=connector") }, "the connector's own environment")
	if n := reads.Load(); n < 3 {
		t.Errorf("read the environment %d times for 3 starts", n)
	}
	const note = "since the login shell's can't be read: /bin/zsh took over 10s to start. For the person to fix: Make ~/.profile finish within 10 s, without `exit` or `exec`ing another shell, then run ovenlight restart coach."
	// The note names the PATH the command runs with.
	own := "with PATH " + os.Getenv("PATH") + string(os.PathListSeparator) + localBin + ", since"
	if got := s.envError(); got != "/bin/zsh took over 10s to start" || !strings.Contains(appLog(s, "coach"), note) || !strings.Contains(appLog(s, "coach"), own) {
		t.Errorf("envError %q, log:\n%s", got, appLog(s, "coach"))
	}

	setLogin("FOO=one")
	since = len(appLog(s, "coach"))
	waitStart(t, func() bool { return logged("foo=one own=") }, "the environment a start read once it could")
	n, after := reads.Load(), restarts()
	waitStart(t, func() bool { return restarts() >= after+2 }, "more restarts")
	if reads.Load() != n || s.envError() != "" {
		t.Errorf("read the environment %d more times once a read worked, envError %q", reads.Load()-n, s.envError())
	}
	notes := App{Name: "Notes", Slug: "notes", Port: 4400, Run: "exec sleep 30", Dir: dir}
	if s.apply([]App{app}); reads.Load() != n {
		t.Errorf("read the environment %d more times; with nothing to start an apply needn't", reads.Load()-n)
	}
	setLogin("FOO=two")
	since = len(appLog(s, "coach"))
	s.apply([]App{app, notes}) // starts notes; coach's next start gets FOO too
	waitStart(t, func() bool { return logged("foo=two own=") }, "the environment the next apply read")
	if s.apply(nil); reads.Load() != n+1 {
		t.Errorf("read the environment %d more times", reads.Load()-n)
	}

	login.Store(nil)
	since = len(appLog(s, "coach"))
	s.restart(app)
	waitStart(t, func() bool { return restarts() >= 1 && logged("foo=two own=") }, "the environment read last")
	if out := appLog(s, "coach")[since:]; strings.Contains(out, "own=connector") || strings.Contains(out, "can't be read") || reads.Load() != n+2 || s.envError() != "" {
		t.Errorf("a failed read after a good one, %d more reads, envError %q:\n%s", reads.Load()-n, s.envError(), out)
	}

	setLogin("FOO=three")
	since = len(appLog(s, "coach"))
	s.restart(app)
	waitStart(t, func() bool { return logged("foo=three own=") }, "the environment restart read")
}

// Stopping ends the whole process group, killing what ignores SIGTERM once the grace
// period is over.
func TestSupervisorKillsWhatIgnoresSIGTERM(t *testing.T) {
	timings := quick
	timings.grace = 200 * time.Millisecond
	s, dir := testSupervisors(t, timings)
	s.apply([]App{{Name: "Coach", Slug: "coach", Port: 4317, Run: `trap '' TERM; sleep 60 & echo $! > child; wait`, Dir: dir}})
	child := readPID(t, filepath.Join(dir, "child"))
	// The shell writes child before runOnce records its pid.
	var st ProcessStatus
	waitStart(t, func() bool { st, _ = procStatus(s, "coach"); return st.Running }, "the process")
	start := time.Now()
	s.apply(nil)
	// At least the grace the TERM-trapping shell is given, and far under the child's 60 s
	// sleep, which a stop that waits it out instead of killing the group would take.
	if took := time.Since(start); took < timings.grace || took > 30*time.Second {
		t.Errorf("stop took %v, want the grace period, %v, and a kill", took, timings.grace)
	}
	if _, ok := procStatus(s, "coach"); ok {
		t.Error("an app with no command is still supervised")
	}
	waitStart(t, func() bool { return gone(t, st.PID) && gone(t, child) }, "the group to be gone")
	if out := appLog(s, "coach"); !strings.Contains(out, "stopped (signal: killed)") {
		t.Errorf("log:\n%s", out)
	}
}

// What the app started is ended when the app exits, so it can't keep the port from the
// next start.
func TestSupervisorEndsWhatTheAppLeftBehind(t *testing.T) {
	s, dir := testSupervisors(t, quick)
	s.apply([]App{{Name: "Coach", Slug: "coach", Port: 4317, Run: `[ -e child ] && sleep 30; sleep 30 & echo $! > child; exit 1`, Dir: dir}})
	child := readPID(t, filepath.Join(dir, "child"))
	waitStart(t, func() bool { return gone(t, child) }, "the left-behind child to be ended")
	waitStart(t, func() bool { st, _ := procStatus(s, "coach"); return st.Restarts == 1 && st.Running }, "the restart")
}

// A changed command, directory or port restarts the process; a renamed app keeps it.
func TestSupervisorsApplyRestartsOnlyOnChange(t *testing.T) {
	s, dir := testSupervisors(t, quick)
	app := App{Name: "Coach", Slug: "coach", Port: 4317, Run: `echo "port $PORT"; exec sleep 30`, Dir: dir}
	pid := func() int {
		t.Helper()
		var st ProcessStatus
		waitStart(t, func() bool { st, _ = procStatus(s, "coach"); return st.Running }, "the process")
		return st.PID
	}
	s.apply([]App{app})
	first := pid()
	app.Name = "Interview Coach"
	s.apply([]App{app, {Name: "Notes", Slug: "notes", Port: 4400}})
	if got := pid(); got != first {
		t.Errorf("renaming restarted it: pid %d, then %d", first, got)
	}
	if _, ok := procStatus(s, "notes"); ok {
		t.Error("an app without a command got a process")
	}
	app.Port = 4318
	s.apply([]App{app})
	if got := pid(); got == first || !gone(t, first) {
		t.Errorf("a new port kept pid %d (now %d)", first, got)
	}
	waitStart(t, func() bool { return strings.Contains(appLog(s, "coach"), "port 4318") }, "the new PORT")
}

func TestLoginShell(t *testing.T) {
	t.Setenv("SHELL", "/bin/sh")
	if got := loginShell(); got != "/bin/sh" {
		t.Errorf("SHELL=/bin/sh: %s", got)
	}
	for _, bad := range []string{"", "sh", "/nonexistent/shell", "/bin"} {
		t.Setenv("SHELL", bad)
		if got := loginShell(); got != "/bin/zsh" && got != "/bin/sh" {
			t.Errorf("SHELL=%q: %s", bad, got)
		}
	}
	t.Setenv("SHELL", "/bin/sh")
	out, err := shellCommand(`echo "$0 ran"`).Output()
	if err != nil || !strings.Contains(string(out), "ran") {
		t.Errorf("%q %v", out, err)
	}
}

// serveCommand runs the test binary as an app that listens on $PORT, see serve.
const serveCommand = "__serve"

// serve listens on $PORT, writes $OVENLIGHT_TEST_SERVE/dialed once something connects,
// and exits 1 once $OVENLIGHT_TEST_SERVE/exit appears, which it removes with dialed.
func serve() {
	time.AfterFunc(10*time.Minute, func() { os.Exit(1) }) // a test that was cut off can't stop it
	dialed, exit := filepath.Join(os.Getenv("OVENLIGHT_TEST_SERVE"), "dialed"), filepath.Join(os.Getenv("OVENLIGHT_TEST_SERVE"), "exit")
	if ln, err := net.Listen("tcp", "127.0.0.1:"+os.Getenv("PORT")); err == nil {
		go func() {
			if conn, err := ln.Accept(); err == nil {
				conn.Close()
				os.WriteFile(dialed, nil, 0o600)
			}
		}()
		for _, err := os.Stat(exit); err != nil; _, err = os.Stat(exit) {
			time.Sleep(10 * time.Millisecond)
		}
		os.Remove(exit)
		os.Remove(dialed)
	}
	os.Exit(1)
}

// goroutineIn reports whether a goroutine is running fn.
func goroutineIn(fn string) bool {
	buf := make([]byte, 1<<20)
	return strings.Contains(string(buf[:runtime.Stack(buf, true)]), fn)
}

// TestMain lets loginEnv's login shell run the test binary as it runs the connector, apps
// run it as serveCommand, the welcome app's command as itself (welcome --serve), the
// swap's tests run it as a release, and the install script's as the binary it installs.
func TestMain(m *testing.M) {
	if len(os.Args) > 1 && os.Args[1] == env0Command {
		printEnv0()
		return
	}
	runAsRelease()
	if len(os.Args) > 1 && os.Args[1] == stateFolderCommand {
		main() // as the install scripts run the binary they install
		return
	}
	if len(os.Args) > 1 && os.Args[1] == serveCommand {
		serve()
	}
	if strings.Join(os.Args[1:], " ") == strings.TrimSpace(welcomeServe) {
		time.AfterFunc(10*time.Minute, func() { os.Exit(1) }) // a test that was cut off can't stop it
		fmt.Fprintln(os.Stderr, serveWelcome())
		os.Exit(1)
	}
	withoutTerminal()
	jsonfile.SkipSyncForTests() // F_FULLFSYNC on each of the package's saves would take minutes on macOS
	noPortMapping()
	noBrowser()
	os.Exit(m.Run())
}

// The login shell's environment comes from its profile, past whatever the profile prints,
// without what describes the shell itself or would log the connector's nodes in.
func TestLoginEnv(t *testing.T) {
	home := t.TempDir()
	env := []string{"HOME=" + home, "PATH=/usr/bin:/bin", "TS_AUTHKEY=connector"}
	profiles := map[string]struct{ file, line string }{
		"/bin/sh":   {".profile", "echo welcome; PATH=/profile/bin:$PATH; FOO='a b'; TS_CONTROL_URL=x; export PATH FOO TS_CONTROL_URL\n"},
		"/bin/bash": {".bash_profile", "echo welcome; export PATH=/profile/bin:$PATH FOO='a b' TS_CONTROL_URL=x\n"},
		"/bin/zsh":  {".zprofile", "echo welcome; export PATH=/profile/bin:$PATH FOO='a b' TS_CONTROL_URL=x\n"},
		"fish":      {".config/fish/config.fish", "echo welcome; set -gx PATH /profile/bin $PATH; set -gx FOO 'a b'; set -gx TS_CONTROL_URL x\n"},
		"/bin/tcsh": {".login", "echo welcome; setenv PATH /profile/bin:$PATH; setenv FOO 'a b'; setenv TS_CONTROL_URL x\n"},
	}
	for shell, profile := range profiles {
		path, err := exec.LookPath(shell)
		if err != nil {
			continue
		}
		t.Setenv("SHELL", path)
		file := filepath.Join(home, profile.file)
		os.MkdirAll(filepath.Dir(file), 0o755)
		os.WriteFile(file, []byte(profile.line), 0o644)
		got, err := loginEnv(env)
		vars := map[string]string{}
		for _, v := range got {
			name, value, _ := strings.Cut(v, "=")
			vars[name] = value
		}
		if err != nil || !strings.HasPrefix(vars["PATH"], "/profile/bin:") || !strings.Contains(vars["PATH"], "/usr/bin") || vars["FOO"] != "a b" || vars["HOME"] != home {
			t.Errorf("%s: %q, %v", shell, got, err)
		}
		for _, name := range []string{"PWD", "OLDPWD", "SHLVL", "_", exeVar, "TS_AUTHKEY", "TS_CONTROL_URL"} {
			if _, ok := vars[name]; ok {
				t.Errorf("%s: %s in %q", shell, name, got)
			}
		}
		if strings.Contains(strings.Join(got, "\x00"), "welcome") {
			t.Errorf("%s: the profile's output in %q", shell, got)
		}
		os.Remove(file)
	}
	t.Setenv("SHELL", "/bin/sh")
	os.WriteFile(filepath.Join(home, ".profile"), []byte("exit 1\n"), 0o644)
	if got, err := loginEnv(env); err == nil {
		t.Errorf("a profile that exits: %q", got)
	}

	nu := filepath.Join(home, "nu") // a shell loginEnv can't drive says so, not where to look
	os.WriteFile(nu, []byte("#!/bin/sh\n"), 0o755)
	t.Setenv("SHELL", nu)
	if got, err := loginEnv(env); err == nil || err.Error() != nu+": reading this login shell's environment isn't supported" {
		t.Errorf("nu: %q, %v", got, err)
	}
	if fix := envFix([]string{"coach"}); fix != "The login shell, nu, isn't supported for reading the environment, so put what the command needs in the command itself: ovenlight publish --slug coach --run 'PATH=<dir>:$PATH <command>'." {
		t.Errorf("nu: %s", fix)
	}
}

// bash reads one profile, so the fix for a slow one names the one this computer has: many
// Linux systems come with ~/.profile alone, and a new ~/.bash_profile would hide it.
func TestProfileNameForBash(t *testing.T) {
	home := t.TempDir()
	t.Setenv("HOME", home)
	want := "~/.profile"
	if runtime.GOOS == "darwin" {
		want = "~/.bash_profile"
	}
	if got := profileName("/bin/bash"); got != want {
		t.Errorf("with none: %s, want %s", got, want)
	}
	for _, name := range []string{".profile", ".bash_login", ".bash_profile"} { // each before the last
		if err := os.WriteFile(filepath.Join(home, name), nil, 0o600); err != nil {
			t.Fatal(err)
		}
		if got := profileName("/bin/bash"); got != "~/"+name {
			t.Errorf("with %s: %s", name, got)
		}
	}
}

// ~/.local/bin, where install.sh and coding agents link tools, comes after the profile's
// PATH when it exists, once.
func TestWithLocalBin(t *testing.T) {
	home := t.TempDir()
	dir := filepath.Join(home, ".local", "bin")
	pathOf := func(path, home string) string { return withLocalBin([]string{"HOME=" + home, "PATH=" + path})[1] }
	if got := pathOf("/usr/bin:/bin", home); got != "PATH=/usr/bin:/bin" {
		t.Errorf("without the folder: %q", got)
	}
	if err := os.MkdirAll(dir, 0o755); err != nil {
		t.Fatal(err)
	}
	for path, want := range map[string]string{
		"/usr/bin:/bin":             "/usr/bin:/bin:" + dir,
		dir + ":/usr/bin:/bin":      dir + ":/usr/bin:/bin",
		"/usr/bin:" + dir + ":/bin": "/usr/bin:" + dir + ":/bin",
	} {
		if got := pathOf(path, home); got != "PATH="+want {
			t.Errorf("withLocalBin(%q) = %q, want %q", path, got, want)
		}
	}
	for _, h := range []string{"", "rel"} {
		if got := pathOf("/usr/bin", h); got != "PATH=/usr/bin" {
			t.Errorf("with HOME %q: %q", h, got)
		}
	}
}

// A command's environment has ~/.local/bin after its PATH, both the login shell's and the
// connector's own, which commands start with while the login shell's can't be read.
func TestCommandEnvHasLocalBin(t *testing.T) {
	home := t.TempDir()
	dir := filepath.Join(home, ".local", "bin")
	if err := os.MkdirAll(dir, 0o755); err != nil {
		t.Fatal(err)
	}
	t.Setenv("HOME", home)
	t.Setenv("PATH", "/usr/bin:/bin")
	s := newSupervisors(t.TempDir())
	s.envErr = "nu: reading this login shell's environment isn't supported"
	env, failed := s.commandEnv()
	if path := pathIn(env); path != "/usr/bin:/bin:"+dir || failed != s.envErr {
		t.Errorf("the fallback environment's PATH %q, failed %q", path, failed)
	}
	t.Setenv("SHELL", "/bin/sh")
	s.readEnv()
	if env, failed := s.commandEnv(); !strings.HasSuffix(pathIn(env), string(os.PathListSeparator)+dir) || strings.Count(pathIn(env), dir) != 1 || failed != "" {
		t.Errorf("the login shell's environment's PATH %q, failed %q", pathIn(env), failed)
	}
}

// The read gives up once loginEnvTimeout has passed, whether or not the profile has run.
func TestLoginEnvGivesUpOnAProfileThatHangs(t *testing.T) {
	home := t.TempDir()
	t.Setenv("SHELL", "/bin/sh")
	timeout := loginEnvTimeout
	loginEnvTimeout = 300 * time.Millisecond
	t.Cleanup(func() { loginEnvTimeout = timeout })
	os.WriteFile(filepath.Join(home, ".profile"), []byte("sleep 30\n"), 0o644)
	if got, err := loginEnv([]string{"HOME=" + home, "PATH=/usr/bin:/bin"}); err == nil || !strings.HasSuffix(err.Error(), "took over 300ms to start") {
		t.Errorf("%q, %v", got, err)
	}
}

// A profile that hangs leaves nothing running once the read times out. The test ends the
// read itself once the profile has started its child, since a short timer could end the
// shell before the profile started.
func TestLoginEnvEndsAProfileThatHangs(t *testing.T) {
	home := t.TempDir()
	t.Setenv("SHELL", "/bin/sh")
	child := filepath.Join(home, "child")
	os.WriteFile(filepath.Join(home, ".profile"), []byte(`sleep 30 & echo $! > "$HOME/child"; wait`+"\n"), 0o644)
	ctx, timeUp := context.WithCancel(context.Background())
	defer timeUp()
	var got []string
	var err error
	read := make(chan struct{})
	go func() { got, err = loginEnvUntil(ctx, []string{"HOME=" + home, "PATH=/usr/bin:/bin"}); close(read) }()
	pid := readPID(t, child)
	timeUp()
	<-read
	if err == nil || !strings.HasSuffix(err.Error(), "took over "+loginEnvTimeout.String()+" to start") {
		t.Errorf("%q, %v", got, err)
	}
	waitFor(t, func() bool { return gone(t, pid) }, "the profile's sleep to be ended")
}

// What the profile starts in the background is ended once the read is done.
func TestLoginEnvEndsWhatTheProfileStarts(t *testing.T) {
	home := t.TempDir()
	t.Setenv("SHELL", "/bin/sh")
	child := filepath.Join(home, "child")
	os.WriteFile(filepath.Join(home, ".profile"), []byte(`sleep 30 & echo $! > "$HOME/child"`+"\n"), 0o644)
	if got, err := loginEnv([]string{"HOME=" + home, "PATH=/usr/bin:/bin"}); err != nil {
		t.Errorf("%q, %v", got, err)
	}
	pid := readPID(t, child)
	waitFor(t, func() bool { return gone(t, pid) }, "the profile's sleep to be ended")
}

// While no read of the login shell's environment has worked, apps that keep exiting read
// it again once envRetry after the last read at most, and one at a time.
func TestReadingTheEnvironmentAgainIsLimited(t *testing.T) {
	var reads, reading, most atomic.Int32
	failing := func() ([]string, error) {
		reads.Add(1)
		if n := reading.Add(1); n > most.Load() {
			most.Store(n)
		}
		time.Sleep(30 * time.Millisecond)
		reading.Add(-1)
		return nil, errors.New("/bin/zsh took over 10s to start")
	}
	apps := func(dir string) []App {
		return []App{{Name: "Coach", Slug: "coach", Port: 4317, Run: "exit 1", Dir: dir}, {Name: "Notes", Slug: "notes", Port: 4400, Run: "exit 1", Dir: dir}}
	}
	restarts := func(s *supervisors) int {
		a, _ := procStatus(s, "coach")
		b, _ := procStatus(s, "notes")
		return min(a.Restarts, b.Restarts)
	}

	timings := quick
	timings.envRetry = time.Hour
	s, dir := testSupervisors(t, timings)
	s.findEnv = failing
	s.apply(apps(dir))
	waitStart(t, func() bool { return restarts(s) >= 3 }, "restarts")
	if n := reads.Load(); n != 1 {
		t.Errorf("read the environment %d times within envRetry, want the apply's", n)
	}
	s.close()

	reads.Store(0)
	s, dir = testSupervisors(t, quick)
	s.findEnv = failing
	s.apply(apps(dir))
	waitStart(t, func() bool { return restarts(s) >= 3 }, "restarts")
	if reads.Load() < 3 || most.Load() != 1 {
		t.Errorf("%d reads, %d at once", reads.Load(), most.Load())
	}
}

// A process started with the connector's own environment says so in its status until it
// starts again, after a read has worked too, and status and doctor name it.
func TestAProcessKeepsTheEnvironmentItStartedWith(t *testing.T) {
	t.Setenv("SHELL", "/bin/sh")
	s, dir := testSupervisors(t, quick)
	var works atomic.Bool
	s.findEnv = func() ([]string, error) {
		if works.Load() {
			return os.Environ(), nil
		}
		return nil, errors.New("/bin/zsh took over 10s to start")
	}
	notes := App{Name: "Notes", Slug: "notes", Port: 4400, Run: "exec sleep 30", Dir: dir}
	coach := App{Name: "Coach", Slug: "coach", Port: 4317, Run: "exec sleep 30", Dir: dir}
	running := func(slug string) ProcessStatus {
		var st ProcessStatus
		waitStart(t, func() bool { st, _ = procStatus(s, slug); return st.Running }, slug+" running")
		return st
	}
	s.apply([]App{notes})
	if st := running("notes"); st.EnvError != "/bin/zsh took over 10s to start" {
		t.Errorf("started on the connector's environment: %+v", st)
	}
	if c, ok := envWarning(s.envError(), s.status(), []string{"notes"}); !ok || c.Actor != actorPerson {
		t.Errorf("unreadable: %+v", c)
	}

	works.Store(true)
	s.apply([]App{notes, coach}) // reads it, to start coach
	if st := running("coach"); st.EnvError != "" || s.envError() != "" {
		t.Errorf("coach: %+v, envError %q", st, s.envError())
	}
	c, ok := envWarning(s.envError(), s.status(), []string{"coach", "notes"})
	if !ok || c.Actor != actorAgent || c.Fix != "ovenlight restart notes" ||
		c.Message != "the login shell's environment can be read now, but the command of notes started while it couldn't be, and still runs with the connector's own, PATH included: /bin/zsh took over 10s to start" {
		t.Errorf("healed: %+v", c)
	}
	s.restart(notes)
	if st := running("notes"); st.EnvError != "" {
		t.Errorf("restarted: %+v", st)
	}
	if c, ok := envWarning(s.envError(), s.status(), []string{"coach", "notes"}); ok {
		t.Errorf("all restarted: %+v", c)
	}

	s.close()
	works.Store(false)
	s, dir = testSupervisors(t, quick)
	s.findEnv = func() ([]string, error) { return nil, errors.New("/bin/zsh took over 10s to start") }
	if s.apply([]App{notes}); s.envError() == "" {
		t.Error("no envError")
	}
	if s.apply(nil); s.envError() != "" {
		t.Errorf("no command runs, envError %q", s.envError())
	}
}

// An app whose folder isn't on this computer, as when its config came from another, doesn't
// start, and says which command sets the new folder. That command repairs it.
func TestAFolderFromAnotherComputer(t *testing.T) {
	for _, dir := range []string{"elsewhere", filepath.Join(t.TempDir(), "gone")} {
		s, here := testSupervisors(t, quick)
		s.startCmd = func(*exec.Cmd) error {
			t.Errorf("%s: its command ran", dir)
			return errors.New("not here")
		}
		s.apply([]App{{Name: "Coach", Slug: "coach", Port: 4317, Run: "npm start", Dir: dir}})
		want := "couldn't start: its folder, " + dir + ", isn't there. Put the folder back, or publish the app from where it is now: ovenlight publish --slug coach --dir <folder>"
		waitFor(t, func() bool { return s.status()["coach"].LastExit == want }, "the last exit to say so")
		if run, now, err := resolveRun(App{Run: "npm start", Dir: dir}, nil, &here); err != nil || run != "npm start" || now != here {
			t.Errorf("publish --dir: %q in %q, %v", run, now, err)
		}
	}
}

func TestResolveRun(t *testing.T) {
	cwd, _ := os.Getwd()
	other := t.TempDir()
	file := filepath.Join(other, "file")
	os.WriteFile(file, nil, 0o600)
	running := App{Slug: "coach", Run: "npm start", Dir: other}
	str := func(s string) *string { return &s }
	cases := []struct {
		name          string
		existing      App
		run, dir      *string
		wantRun, want string
		err           string
	}{
		{"new app, no command", App{}, nil, nil, "", "", ""},
		{"new command runs here", App{}, str(" npm start "), nil, "npm start", cwd, ""},
		{"new command and dir", App{}, str("npm start"), str(other), "npm start", other, ""},
		{"republish keeps it", running, nil, nil, "npm start", other, ""},
		{"dir moves it", running, nil, str("."), "npm start", cwd, ""},
		{"a changed command keeps its dir", running, str("npm run dev"), nil, "npm run dev", other, ""},
		{"a changed command and dir", running, str("npm run dev"), str("."), "npm run dev", cwd, ""},
		{"a first command runs here", App{Slug: "coach"}, str("npm start"), nil, "npm start", cwd, ""},
		{"empty run removes it", running, str(""), nil, "", "", ""},
		{"dir without a command", App{}, nil, str(other), "", "", "give one with --run"},
		{"missing dir", App{}, str("x"), str(filepath.Join(other, "nope")), "", "", "no such file"},
		{"dir is a file", App{}, str("x"), str(file), "", "", "isn't a directory"},
		{"empty dir", running, nil, str(""), "", "", "--dir is empty"},
	}
	for _, c := range cases {
		run, dir, err := resolveRun(c.existing, c.run, c.dir)
		if c.err != "" {
			if err == nil || !strings.Contains(err.Error(), c.err) {
				t.Errorf("%s: err = %v", c.name, err)
			}
			continue
		}
		if err != nil || run != c.wantRun || dir != c.want {
			t.Errorf("%s: %q in %q, %v", c.name, run, dir, err)
		}
	}
	if (App{Name: "X", Slug: "x", Port: 80, Dir: other}).Validate() == nil {
		t.Error("a dir without a command is valid")
	}
}

func TestAppLogMovesToDotOneAndTails(t *testing.T) {
	path := filepath.Join(t.TempDir(), "coach.log")
	f := &restartingFile{path: path, max: 100, alone: true} // judged at each open, as an app's log is
	if err := f.open(0); err != nil {
		t.Fatal(err)
	}
	for i := range 12 {
		f.Write([]byte("line " + strconv.Itoa(i) + " " + strings.Repeat("x", 10) + "\n"))
	}
	f.Close()
	// Five 18-byte lines fill a file, so lines 0 to 4 are gone, 5 to 9 are in .1.
	if older := mustRead(t, path+".1"); !strings.HasPrefix(older, "line 5 ") {
		t.Errorf(".1 is %q", older)
	}
	got, err := tailLog(path, 4)
	if err != nil {
		t.Fatal(err)
	}
	lines := strings.Split(strings.TrimSuffix(got, "\n"), "\n")
	if len(lines) != 4 || !strings.HasPrefix(lines[0], "line 8 ") || !strings.HasPrefix(lines[3], "line 11 ") {
		t.Errorf("tail 4 = %q", got)
	}
	if got, _ := tailLog(path, 100); !strings.HasPrefix(got, "line 5 ") || strings.Count(got, "\n") != 7 {
		t.Errorf("tail 100 = %q", got)
	}
	if got, _ := tailLog(path, 2); !strings.HasPrefix(got, "line 10 ") {
		t.Errorf("tail 2 = %q", got)
	}
}

func TestFollowLogAcrossAMove(t *testing.T) {
	path := filepath.Join(t.TempDir(), "coach.log")
	os.WriteFile(path, []byte("before\n"), 0o600)
	var out lockedBuffer
	stop := make(chan struct{})
	done := make(chan error)
	go func() { done <- followLog(path, int64(len("before\n")), &out, 5*time.Millisecond, stop) }()
	appendTo := func(p, s string) {
		f, _ := os.OpenFile(p, os.O_APPEND|os.O_WRONLY|os.O_CREATE, 0o600)
		f.WriteString(s)
		f.Close()
	}
	time.Sleep(20 * time.Millisecond)
	appendTo(path, "one\n")
	waitFor(t, func() bool { return strings.Contains(out.String(), "one") }, "the first line")
	os.Rename(path, path+".1")
	appendTo(path, "two\n")
	waitFor(t, func() bool { return strings.Contains(out.String(), "two") }, "a line in the new file")
	close(stop)
	if err := <-done; err != nil || out.String() != "one\ntwo\n" {
		t.Errorf("%q %v", out.String(), err)
	}
}

// A line written after logs -f noted the log's size, before followLog opens it, is shown.
func TestFollowLogStartsWhereTheTailEnded(t *testing.T) {
	path := filepath.Join(t.TempDir(), "coach.log")
	os.WriteFile(path, []byte("before\nbetween\n"), 0o600)
	var out lockedBuffer
	stop := make(chan struct{})
	done := make(chan error)
	go func() { done <- followLog(path, int64(len("before\n")), &out, 5*time.Millisecond, stop) }()
	waitFor(t, func() bool { return strings.Contains(out.String(), "between") }, "the line written in between")
	close(stop)
	if err := <-done; err != nil || out.String() != "between\n" {
		t.Errorf("%q %v", out.String(), err)
	}
}

// Windows refuses the move while another process has the log open, so the file starts
// over in place (restartingFile.Write): followLog goes back to its start.
func TestFollowLogAcrossATruncation(t *testing.T) {
	path := filepath.Join(t.TempDir(), "coach.log")
	os.WriteFile(path, []byte("before\n"), 0o600)
	var out lockedBuffer
	stop := make(chan struct{})
	done := make(chan error)
	go func() { done <- followLog(path, int64(len("before\n")), &out, 5*time.Millisecond, stop) }()
	time.Sleep(20 * time.Millisecond)
	f, _ := os.OpenFile(path, os.O_APPEND|os.O_WRONLY, 0o600)
	f.WriteString("a longer first line\n")
	f.Close()
	waitFor(t, func() bool { return strings.Contains(out.String(), "a longer first line") }, "the first line")
	os.WriteFile(path, []byte("two\n"), 0o600) // O_TRUNC, as restartingFile does
	waitFor(t, func() bool { return strings.Contains(out.String(), "two") }, "a line after the log started over")
	close(stop)
	if err := <-done; err != nil || out.String() != "a longer first line\ntwo\n" {
		t.Errorf("%q %v", out.String(), err)
	}
}

// A command runs as the person, so the MCP server sets none: it keeps the one an app
// has, and says how to set one in a terminal.
func TestMCPCannotSetACommand(t *testing.T) {
	dir := t.TempDir()
	p := &paths{config: filepath.Join(dir, "config.json"), state: filepath.Join(dir, "state")}
	// Ports nothing listens on, on 127.0.0.1 or ::1 (the checks ask both), so the checks ask
	// nothing else on this computer.
	free := func() int {
		for {
			ln, err := net.Listen("tcp", "127.0.0.1:0")
			if err != nil {
				t.Fatal(err)
			}
			defer ln.Close() // until a port is found, so the next try gets another
			port := ln.Addr().(*net.TCPAddr).Port
			v6, err := net.Listen("tcp", fmt.Sprintf("[::1]:%d", port))
			if !errors.Is(err, syscall.EADDRINUSE) {
				if err == nil {
					v6.Close()
				}
				return port
			}
		}
	}
	coach := App{Name: "Coach", Slug: "coach", Port: free(), Shareable: true, Run: "npm start", Dir: dir}
	if err := (&Config{Apps: []App{coach}, Owner: "alex@example.com"}).Save(p.config); err != nil {
		t.Fatal(err)
	}
	for _, args := range []string{`"slug": "coach", "run": "nc -l 4317"`, `"slug": "coach", "run": ""`, `"slug": "coach", "dir": "/"`, `"slug": "notes", "run": "npm start"`} {
		_, err := callTool("publish", json.RawMessage(fmt.Sprintf(`{"port": %d, "name": "Coach", %s}`, coach.Port, args)), p)
		if err == nil || !strings.Contains(err.Error(), "can't set the command") || !strings.Contains(err.Error(), "--run '<command>'") {
			t.Errorf("%s: err = %v", args, err)
		}
	}
	if got, _ := LoadConfig(p.config); len(got.Apps) != 1 || got.Apps[0] != coach {
		t.Errorf("the apps changed: %+v", got.Apps)
	}
	// Leaving run out keeps it, so republishing the app still works.
	out, err := callTool("publish", json.RawMessage(fmt.Sprintf(`{"port": %d, "name": "Coach", "slug": "coach"}`, coach.Port)), p)
	if err != nil {
		t.Fatal(err)
	}
	if got, _ := LoadConfig(p.config); got.Apps[0].Run != "npm start" {
		t.Errorf("the app is %+v", got.Apps[0])
	}
	if note := out.(*publishResult).Note; strings.Contains(note, "--run") {
		t.Errorf("an app with a command: note = %q", note)
	}
	// An existing app keeps its port when it is left out, as the schema says.
	if _, err := callTool("publish", json.RawMessage(`{"name": "Coach", "slug": "coach"}`), p); err != nil {
		t.Fatal(err)
	}
	if got, _ := LoadConfig(p.config); got.Apps[0].Port != coach.Port || got.Apps[0].Name != "Coach" {
		t.Errorf("republished without a port: %+v", got.Apps[0])
	}
	if tool := mcpTools[slices.IndexFunc(mcpTools, func(t mcpTool) bool { return t.Name == "publish" })]; !reflect.DeepEqual(tool.InputSchema["required"], []string{"name"}) {
		t.Errorf("publish requires %v", tool.InputSchema["required"])
	}
	// A new app needs a port.
	if _, err := callTool("publish", json.RawMessage(`{"name": "Lists"}`), p); err == nil || err.Error() != "port is required for a new app; to change an existing one, pass its slug" {
		t.Errorf("no port: %v", err)
	}
	// An app without one says how to set it.
	out, err = callTool("publish", json.RawMessage(fmt.Sprintf(`{"port": %d, "name": "Notes"}`, free())), p)
	if err != nil {
		t.Fatal(err)
	}
	res := out.(*publishResult)
	exe, _ := os.Executable() // not the ovenlight on PATH, so the note names it in full
	if !strings.Contains(res.Note, shellQuote(exe)+" publish --config "+shellQuote(p.config)+" --state "+shellQuote(p.state)+" --slug notes --dir '<folder>' --run '<command>'") ||
		!strings.Contains(res.Note, "give the person the filled-in line as a step only they can do") ||
		!strings.Contains(res.Note, "No connector is running for --config") {
		t.Errorf("note = %q", res.Note)
	}
	// Nothing listens, and this server runs no commands: starting it is the person's.
	if c := findCheck(t, res.Problems, "port-listening"); c.Actor != actorPerson || !strings.Contains(c.Fix, "command in note") {
		t.Errorf("port-listening = %+v", c)
	}
}

func TestMCPPublishSaysWhereTheAddressOpens(t *testing.T) {
	serving := &publishResult{State: "serving", URL: "https://notes.example.ts.net"}
	if note := addressNote(serving, &paths{}); !strings.Contains(note, "opens in Ovenlight on their phone") || !strings.Contains(note, "only on a device running the Tailscale app") {
		t.Errorf("a new app: %q", note)
	}
	serving.Replaced = true
	if note := addressNote(serving, &paths{}); strings.Contains(note, "Ovenlight on their phone") || !strings.Contains(note, "only on a device running the Tailscale app") {
		t.Errorf("a republished app: %q", note)
	}
	// Until the address works, there is nothing to pass on, but a new app's phone step while
	// it needs its login.
	if note := addressNote(&publishResult{State: "needs-login", node: &NodeStatus{}}, &paths{}); note != "Once they've signed in, run doctor (ovenlight doctor in a shell) and give them any step it leaves to them, such as turning on HTTPS or approving the app. Then tell them to open Ovenlight on their phone, where the app is waiting (the first time, they tap Connect My Computer and sign in with the same Tailscale account)." {
		t.Errorf("a new app that needs its login: %q", note)
	}
	// Each step the person still has comes before any word that the app opens.
	if note := addressNote(&publishResult{App: appInfo{Slug: "notes"}, State: "needs-approval"}, &paths{}); !strings.Contains(note, consoleMachines) || !strings.Contains(note, "find notes, ") || strings.Contains(note, "Ovenlight on their phone") {
		t.Errorf("a new app that waits for approval: %q", note)
	}
	failing := &publishResult{State: "serving", Problems: []Check{{ID: "port-listening", Status: statusFail}}}
	if note := addressNote(failing, &paths{}); strings.Contains(note, "Ovenlight on their phone") || !strings.Contains(note, "only on a device running the Tailscale app") {
		t.Errorf("a new app that fails a check: %q", note)
	}
	for _, res := range []*publishResult{
		{State: "needs-login", Replaced: true, node: &NodeStatus{}},
		{State: "serving", Problems: []Check{{ID: "certificate"}}},
	} {
		if note := addressNote(res, &paths{}); note != "" {
			t.Errorf("%+v: %q", res, note)
		}
	}
}

// An agent that publishes a new app while HTTPS is off gets the step that turns it on, from
// the publish tool and in its shell, and nothing says yet that the app opens on the phone.
func TestPublishGivesAnAgentTheHTTPSStep(t *testing.T) {
	t.Setenv("HOME", t.TempDir())
	personAtBrowser(t, nil)
	ownerWatching = func() bool { return false }
	app := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { fmt.Fprint(w, "<h1>Notes</h1>") }))
	defer app.Close()
	port := app.Listener.Addr().(*net.TCPAddr).Port
	for _, tc := range []struct{ https, link, url string }{{httpsLink, consentURL, consentURL}, {httpsOff, "", consoleDNS}} {
		for _, tool := range []bool{false, true} {
			d, _ := testDaemon(t)
			if err := d.cfg.Save(d.configPath); err != nil { // saved without Notes, so publish adds it as a new app
				t.Fatal(err)
			}
			addApp(d, App{Name: "Notes", Slug: "notes", Port: port})
			n := d.nodes["notes"]
			n.setServing(false, tsnetHTTPSError)
			n.mu.Lock()
			n.https, n.httpsURL, n.httpsNext = tc.https, tc.link, time.Now().Add(time.Hour)
			n.mu.Unlock()
			p := &paths{config: d.configPath, state: serveCLI(t, d)}
			if tool {
				got, err := callTool("publish", json.RawMessage(fmt.Sprintf(`{"port": %d, "name": "Notes"}`, port)), p)
				if err != nil {
					t.Fatal(err)
				}
				res := got.(*publishResult)
				if c := findID(res.Problems, "certificate"); c == nil || c.URL != tc.url || c.Actor != actorPerson {
					t.Errorf("%s: the tool's problems: %+v", tc.https, res.Problems)
				}
				if !strings.Contains(res.Note, "can't open the app yet") || !strings.Contains(res.Note, "HTTPS") || strings.Contains(res.Note, "opens in Ovenlight") || strings.Contains(res.Note, "is waiting") {
					t.Errorf("%s: the tool's note: %q", tc.https, res.Note)
				}
				continue
			}
			out, _, err := captureOutput(t, func() error {
				return cmdPublish([]string{"--config", p.config, "--state", p.state, "--name", "Notes", "--port", fmt.Sprint(port)})
			})
			if err == nil || !strings.Contains(out, tc.url) || strings.Contains(out, "still starting") {
				t.Errorf("%s: an agent's shell: %v\n%s", tc.https, err, out)
			}
		}
	}
}

// A connector that goes away before it confirms a publish leaves the app saved, and the
// tool says both, where an error alone would read as if nothing was.
func TestMCPPublishSaysAnUnconfirmedAppIsSaved(t *testing.T) {
	t.Setenv("HOME", t.TempDir())
	state, err := os.MkdirTemp("", "ol") // a socket path has to be short
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { os.RemoveAll(state) })
	p := &paths{config: filepath.Join(t.TempDir(), "config.json"), state: state}
	control, err := listenControl(socketPath(state))
	if err != nil {
		t.Fatal(err)
	}
	defer control.Close()
	var fails atomic.Bool // whether it answers, with an error
	serveEach(control, func(conn net.Conn) {
		json.NewDecoder(conn).Decode(&controlRequest{})
		if fails.Load() {
			json.NewEncoder(conn).Encode(controlReply{Error: "a node is broken"})
		}
	})
	out, err := callTool("publish", json.RawMessage(`{"port": 1, "name": "Notes"}`), p)
	if err != nil {
		t.Fatal(err)
	}
	res := out.(*publishResult)
	if !strings.HasPrefix(res.Note, "The app is saved, but the connector didn't confirm it (") || strings.Contains(res.Note, "isn't running") {
		t.Errorf("note = %q", res.Note)
	}
	if cfg, _ := LoadConfig(p.config); len(cfg.Apps) != 1 {
		t.Errorf("saved %+v", cfg.Apps)
	}
	fails.Store(true)
	if _, err := callTool("publish", json.RawMessage(`{"port": 1, "name": "Notes"}`), p); err == nil || err.Error() != "a node is broken" {
		t.Errorf("an error the connector gives: %v", err)
	}
}

// Publishing an app again leaves the connector's copy running, and publish says so, since a
// person who came with new code would wait for it in vain. A copy that takes long to listen
// has a line too.
func TestPublishSaysARunningCopyWasKept(t *testing.T) {
	t.Setenv("HOME", t.TempDir())
	defer func(wait time.Duration) { lateAfter = wait }(lateAfter)
	lateAfter = 50 * time.Millisecond
	s, dir := testSupervisors(t, quick)
	p := fakeConnector(t, s, dir)
	port := freePort(t)
	answered := filepath.Join(t.TempDir(), "answer")
	os.WriteFile(answered, nil, 0o600)
	t.Setenv("OVENLIGHT_TEST_LATE", answered)
	publish := func(args ...string) string {
		t.Helper()
		out, _, _ := captureOutput(t, func() error {
			return cmdPublish(append([]string{"--config", p.config, "--state", p.state, "--slug", "coach"}, args...))
		})
		return out
	}
	const kept = "\nCoach was already running and wasn't restarted. For new code, run: ovenlight restart coach\n"
	out := publish("--name", "Coach", "--port", fmt.Sprint(port), "--dir", dir, "--run", "sleep 0.3; exec '"+os.Args[0]+"' -test.run='^TestLateAppHelper$'")
	if !strings.HasPrefix(out, fmt.Sprintf("Starting Coach, waiting for it to listen on 127.0.0.1:%d...\n", port)) || strings.Contains(out, "already running") {
		t.Errorf("its first start:\n%s", out)
	}
	if out := publish(); !strings.Contains(out, kept) || strings.Contains(out, "Starting Coach") {
		t.Errorf("published again:\n%s", out)
	}
	if out, _, err := captureOutput(t, func() error { return cmdRestart([]string{"--config", p.config, "--state", p.state, "coach"}) }); err != nil || !strings.HasSuffix(out, "\n"+reloadPageNote+"\n") {
		t.Errorf("restarted: %v\n%s", err, out)
	}
	// One that has run a while without listening isn't starting.
	defer func(wait time.Duration) { startWait = wait }(startWait)
	startWait = time.Second
	publish("--run", "sleep 60")
	if out, want := publish(), fmt.Sprintf("Waiting for Coach to listen on 127.0.0.1:%d...\n", port); !strings.HasPrefix(out, want) || strings.Contains(out, "Starting Coach") {
		t.Errorf("published again with nothing on its port:\n%s", out)
	}
	publish("--run", "exec '"+os.Args[0]+"' -test.run='^TestLateAppHelper$'")
	if out := publish("--keep-warm", "off"); strings.Contains(out, kept) {
		t.Errorf("published again for another setting:\n%s", out)
	}
	res, err := callTool("publish", json.RawMessage(`{"name": "Coach", "slug": "coach"}`), p)
	if err != nil || !strings.Contains(res.(*publishResult).Note, "wasn't restarted: for new code, call restart_app.") {
		t.Errorf("the publish tool: %+v, %v", res, err)
	}
}

// The publish tool's note for a new app has the agent tell the person Keep Warm is on, and
// an update's says nothing of it.
func TestMCPFirstPublishSaysKeepWarmIsOn(t *testing.T) {
	t.Setenv("HOME", t.TempDir())
	dir := t.TempDir()
	p := &paths{config: filepath.Join(dir, "config.json"), state: filepath.Join(dir, "state")}
	note := func(args string) string {
		t.Helper()
		out, err := callTool("publish", json.RawMessage(args), p) // nothing listens on port 1
		if err != nil {
			t.Fatal(err)
		}
		return out.(*publishResult).Note
	}
	exe, _ := os.Executable() // not the ovenlight on PATH, so the note names it in full, with the paths that aren't the default
	want := "Tell the person their phone keeps a copy of Coach for when this computer can't be reached (Keep Warm). To keep none: " +
		shellQuote(exe) + " publish --config " + shellQuote(p.config) + " --state " + shellQuote(p.state) + " --slug coach --keep-warm off"
	if n := note(`{"port": 1, "name": "Coach"}`); strings.Count(n, want) != 1 || !strings.HasSuffix(n, want) { // last, so nothing runs on after the command
		t.Errorf("a new app: %q", n)
	}
	if n := note(`{"name": "Coach", "slug": "coach"}`); strings.Contains(n, "Keep Warm") {
		t.Errorf("an update: %q", n)
	}
}

// lockedBuffer is a strings.Builder that one goroutine writes while another reads.
type lockedBuffer struct {
	mu sync.Mutex
	b  strings.Builder
}

func (l *lockedBuffer) Write(p []byte) (int, error) {
	l.mu.Lock()
	defer l.mu.Unlock()
	return l.b.Write(p)
}

func (l *lockedBuffer) String() string {
	l.mu.Lock()
	defer l.mu.Unlock()
	return l.b.String()
}

func TestMCPLogs(t *testing.T) {
	dir := t.TempDir()
	p := &paths{config: filepath.Join(dir, "config.json"), state: filepath.Join(dir, "state")}
	apps := []App{{Name: "Coach", Slug: "coach", Port: 4317, Run: "npm start", Dir: dir}, {Name: "Notes", Slug: "notes", Port: 4400}}
	if err := (&Config{Apps: apps}).Save(p.config); err != nil {
		t.Fatal(err)
	}
	if _, err := callTool("logs", json.RawMessage(`{"slug": "coach"}`), p); err == nil || !strings.Contains(err.Error(), "no output from Coach yet: the connector, which runs it, isn't running") {
		t.Errorf("before any output: %v", err)
	}
	if _, err := callTool("logs", json.RawMessage(`{"slug": "notes"}`), p); err == nil || !strings.Contains(err.Error(), "--slug notes --dir '<folder>' --run '<command>'") {
		t.Errorf("an app without a command: %v", err)
	}
	if _, err := callTool("logs", json.RawMessage(`{"slug": "../../coach"}`), p); err == nil || !strings.Contains(err.Error(), "no published app") {
		t.Errorf("a path for a slug: %v", err)
	}
	os.MkdirAll(appLogDir(p.state), 0o700)
	var b strings.Builder
	for i := range 1500 {
		b.WriteString("line " + strconv.Itoa(i) + "\n")
	}
	os.WriteFile(appLogPath(p.state, "coach"), []byte(b.String()), 0o600)
	// The output is fenced: it holds what requests sent the app, which others choose.
	unfenced := func(out any) string {
		t.Helper()
		m := out.(map[string]string)
		fence := regexp.MustCompile(`<untrusted-([0-9a-f]+)>`).FindStringSubmatch(m["notice"])
		if fence == nil {
			t.Fatalf("no fence in the notice: %q", m["notice"])
		}
		open, end := "<untrusted-"+fence[1]+">\n", "</untrusted-"+fence[1]+">"
		if !strings.HasPrefix(m["output"], open) || !strings.HasSuffix(m["output"], end) {
			t.Fatalf("the output isn't fenced in %s: %q", fence[0], m["output"][:min(len(m["output"]), 80)])
		}
		return strings.TrimSuffix(strings.TrimPrefix(m["output"], open), end)
	}
	out, err := callTool("logs", json.RawMessage(`{"slug": "coach"}`), p)
	if err != nil {
		t.Fatal(err)
	}
	if got := unfenced(out); strings.Count(got, "\n") != 100 || !strings.HasSuffix(got, "line 1499\n") {
		t.Errorf("default: %d lines", strings.Count(got, "\n"))
	}
	out, _ = callTool("logs", json.RawMessage(`{"slug": "coach", "lines": 5000}`), p)
	if got := unfenced(out); strings.Count(got, "\n") != maxMCPLogLines {
		t.Errorf("%d lines past the cap", strings.Count(got, "\n"))
	}
	// ovenlight logs, which the guide sends agents to, fences it the same way, with the
	// notice on stderr.
	stdout, stderr, err := captureOutput(t, func() error { return cmdLogs([]string{"coach", "--config", p.config, "--state", p.state, "-n", "5"}) })
	if err != nil {
		t.Fatal(err)
	}
	if lines := unfenced(map[string]string{"notice": stderr, "output": strings.TrimSuffix(stdout, "\n")}); strings.Count(lines, "\n") != 5 || !strings.HasSuffix(lines, "line 1499\n") {
		t.Errorf("ovenlight logs -n 5 printed %d lines", strings.Count(lines, "\n"))
	}
}

// restart stops the app's process and starts a fresh one, whose count starts over; the
// group it runs in is recorded while it runs.
func TestRestartStartsAFreshProcess(t *testing.T) {
	d, _ := testDaemon(t)
	s, dir := testSupervisors(t, quick)
	d.procs = s
	if err := d.restartApp("coach"); err == nil || !strings.Contains(err.Error(), "doesn't run Interview Coach") {
		t.Errorf("an app without a command: %v", err)
	}
	if err := d.restartApp("nope"); err == nil || !strings.Contains(err.Error(), `no published app has the slug "nope"`) {
		t.Errorf("an unknown slug: %v", err)
	}
	d.cfg.Apps[0].Run, d.cfg.Apps[0].Dir = "sleep 0.05; exit 1", dir
	s.apply(d.cfg.Apps)
	waitStart(t, func() bool { st, _ := procStatus(s, "coach"); return st.Restarts >= 2 }, "a few restarts")
	d.cfg.Apps[0].Run = "exec sleep 30"
	if err := d.restartApp("coach"); err != nil {
		t.Fatal(err)
	}
	var st ProcessStatus
	waitStart(t, func() bool { st, _ = procStatus(s, "coach"); return st.Running }, "the fresh process")
	if st.Restarts != 0 || st.LastExit != "" {
		t.Errorf("the fresh process inherited %+v", st)
	}
	var rec groupRecord
	data, err := os.ReadFile(filepath.Join(s.logDir, "coach.pid"))
	if err == nil {
		err = json.Unmarshal(data, &rec)
	}
	if err != nil || rec.PGID != st.PID || rec.Start == 0 {
		t.Errorf("the record is %s (%v), the process %d", data, err, st.PID)
	}
	s.close()
	if _, err := os.Stat(filepath.Join(s.logDir, "coach.pid")); !errors.Is(err, fs.ErrNotExist) {
		t.Errorf("stopping kept the record: %v", err)
	}
}

// Shutdown stops the apps without waiting on opMu, which a reload or a conversion can hold
// while it starts a node. launchd kills the connector 5 seconds after its SIGTERM unless
// the plist says otherwise, and the apps, in process groups of their own, would outlive it.
func TestShutdownStopsTheAppsWhileOpMuIsHeld(t *testing.T) {
	d, _ := testDaemon(t)
	s, dir := testSupervisors(t, quick)
	d.procs = s
	d.cfg.Apps[0].Run, d.cfg.Apps[0].Dir = "exec sleep 30", dir
	s.apply(d.cfg.Apps)
	var st ProcessStatus
	waitStart(t, func() bool { st, _ = procStatus(s, "coach"); return st.Running }, "the app")
	d.opMu.Lock()
	unlock := sync.OnceFunc(d.opMu.Unlock)
	defer unlock()
	done := make(chan struct{})
	go func() { d.shutdown(); close(done) }()
	waitStart(t, func() bool { return gone(t, st.PID) }, "the app to stop while opMu is held")
	unlock()
	<-done
}

// A reload that restarts a changed app reads the login shell first, which can take
// seconds. The old copy stays where close finds it meanwhile, so shutdown stops it with
// the rest, and the reload starts nothing after.
func TestCloseStopsAnAppAReloadIsRestarting(t *testing.T) {
	s, dir := testSupervisors(t, quick)
	app := App{Name: "Coach", Slug: "coach", Port: 4317, Run: "exec sleep 30", Dir: dir}
	s.apply([]App{app})
	var st ProcessStatus
	waitStart(t, func() bool { st, _ = procStatus(s, "coach"); return st.Running }, "the app")
	reading, release := make(chan struct{}), make(chan struct{})
	s.findEnv = func() ([]string, error) { close(reading); <-release; return os.Environ(), nil }
	done := sync.OnceFunc(func() { close(release) })
	defer done()
	app.Run = "exec sleep 31"
	applied := make(chan struct{})
	go func() { s.apply([]App{app}); close(applied) }()
	<-reading
	s.close()
	if !gone(t, st.PID) {
		t.Error("the old copy outlived close while the reload read the login shell")
	}
	done()
	<-applied
	if _, ok := procStatus(s, "coach"); ok {
		t.Error("the reload started the app after close")
	}
}

// A log folder at 0777 inside a state folder that passes is refused at the start with the
// log folder's sentence, and left as it was. Should the supervisors read it anyway, a
// record there is acted on by no one: another account could have planted it to have the
// connector end the owner's programs, so the start ends no group, and status shows none.
func TestRecordsInAFolderOthersCanWriteAreIgnored(t *testing.T) {
	if os.Geteuid() == 0 {
		t.Skip("root leaves the folder alone")
	}
	state := t.TempDir()
	logs := appLogDir(state)
	if err := os.Mkdir(logs, 0o700); err != nil {
		t.Fatal(err)
	}
	want := openToOthers(t, logs) + ", so another account could have the connector end your programs: make the folder yours alone" + openedUp + modeFix(logs)
	if err := stateFolderAlone(state, chooseState); err != nil {
		t.Fatalf("the state folder: %v", err)
	}
	if err := readyStateFolder(state); err == nil || err.Error() != want {
		t.Errorf("the start: %v, want %s", err, want)
	}
	if info, err := os.Stat(logs); err != nil || info.Mode().Perm() != 0o777 {
		t.Errorf("the log folder is %v (%v), want it left as it was", info.Mode(), err)
	}
	victim := exec.Command("sleep", "30")
	newProcessGroup(victim)
	if err := victim.Start(); err != nil {
		t.Fatal(err)
	}
	ended := make(chan struct{})
	go func() { victim.Wait(); close(ended) }()
	t.Cleanup(func() { signalGroup(victim.Process.Pid, true); <-ended })
	record := filepath.Join(logs, "coach.pid")
	if err := writeGroupRecord(record, victim.Process.Pid); err != nil {
		t.Fatal(err)
	}
	if got := strayGroup(logs, "coach"); got != 0 {
		t.Errorf("strayGroup: %d, want none", got)
	}
	s := newSupervisors(logs)
	s.timings = quick
	s.endOrphans()
	select {
	case <-ended:
		t.Error("ended the planted group")
	case <-time.After(200 * time.Millisecond):
	}
	if _, err := os.Stat(record); err != nil {
		t.Errorf("the record: %v", err)
	}
}

// A record that isn't a regular file, such as a FIFO another account left while the folder
// let it, counts as another account's: the start goes on past it, removing it, rather than
// waiting at the open for a writer that never comes.
func TestRecordThatIsNoFile(t *testing.T) {
	logs := t.TempDir()
	fifo := filepath.Join(logs, "coach.pid")
	if err := syscall.Mkfifo(fifo, 0o600); err != nil {
		t.Fatal(err)
	}
	done := make(chan int)
	go func() {
		stray := strayGroup(logs, "coach")
		s := newSupervisors(logs)
		s.timings = quick
		s.endOrphans()
		done <- stray
	}()
	select {
	case stray := <-done:
		if stray != 0 {
			t.Errorf("strayGroup: %d, want none", stray)
		}
	case <-time.After(5 * time.Second):
		if w, err := os.OpenFile(fifo, os.O_WRONLY|syscall.O_NONBLOCK, 0); err == nil {
			w.Close() // lets the open that waits go on
		}
		t.Fatal("waited at the record's open")
	}
	if _, err := os.Lstat(fifo); !errors.Is(err, fs.ErrNotExist) {
		t.Errorf("the record: %v, want it removed", err)
	}
}

// A link planted as an app's log or its record, as another account could while the folder
// let it, is never written through to the file it names: the app runs with its output
// unkept, and the record is written as a new file in the link's place.
func TestLinksPlantedAsTheLogAndRecord(t *testing.T) {
	s, dir := testSupervisors(t, quick)
	elsewhere := t.TempDir()
	for _, name := range []string{"log", "record"} {
		writeFile(t, filepath.Join(elsewhere, name), "the owner's")
	}
	if err := os.Symlink(filepath.Join(elsewhere, "log"), filepath.Join(s.logDir, "coach.log")); err != nil {
		t.Fatal(err)
	}
	s.apply([]App{{Name: "Coach", Slug: "coach", Port: 4317, Run: "echo hello; sleep 30", Dir: dir}})
	waitStart(t, func() bool { st, _ := procStatus(s, "coach"); return st.Running }, "the app running") // and noted its start
	record := filepath.Join(s.logDir, "coach.pid")
	if err := os.Symlink(filepath.Join(elsewhere, "record"), filepath.Join(s.logDir, "notes.pid")); err != nil {
		t.Fatal(err)
	}
	st, _ := procStatus(s, "coach")
	if err := writeGroupRecord(filepath.Join(s.logDir, "notes.pid"), st.PID); err != nil {
		t.Fatal(err)
	}
	for _, name := range []string{"log", "record"} {
		if got := readFile(t, filepath.Join(elsewhere, name)); got != "the owner's" {
			t.Errorf("written through the planted %s: %q", name, got)
		}
	}
	for _, p := range []string{record, filepath.Join(s.logDir, "notes.pid")} {
		if info, err := os.Lstat(p); err != nil || !info.Mode().IsRegular() {
			t.Errorf("%s: %v (%v), want a regular file", p, info, err)
		}
	}
}

// A hard link planted as an app's log, here to a file of the owner's as one left from
// when the folder let others write would be, gets none of the app's output and isn't
// emptied, at the start or at a move to .1 that can't rename it: the supervisor says it
// can't keep the output, and the app runs.
func TestHardLinkPlantedAsTheLog(t *testing.T) {
	logs := captureLog(t)
	s, dir := testSupervisors(t, quick)
	kept := filepath.Join(t.TempDir(), "kept")
	writeFile(t, kept, "the owner's")
	planted := filepath.Join(s.logDir, "coach.log")
	if err := os.Link(kept, planted); err != nil {
		t.Fatal(err)
	}
	s.apply([]App{{Name: "Coach", Slug: "coach", Port: 4317, Run: "echo hello; sleep 30", Dir: dir}})
	waitStart(t, func() bool { st, _ := procStatus(s, "coach"); return st.Running }, "the app running") // and noted its start
	if got := readFile(t, kept); got != "the owner's" {
		t.Errorf("written through the planted link: %q", got)
	}
	want := "[coach] can't keep the app's output: " + planted + " is another account's file or also has another name, so what the app prints could reach another account: remove it, then run ovenlight restart coach"
	if !strings.Contains(logs.String(), want) {
		t.Errorf("the connector's log lacks %q:\n%s", want, logs.String())
	}
	f := &restartingFile{path: planted, max: maxAppLog, alone: true}
	if err := f.open(os.O_TRUNC); err == nil {
		f.Close()
		t.Error("opened the planted link to start it over")
	}
	if got := readFile(t, kept); got != "the owner's" {
		t.Errorf("emptied through the planted link: %q", got)
	}
}

// A pipe planted as an app's log is refused without being opened, which would wait for a
// writer while the supervisor holds its lock: the app starts with its output not kept, and
// the person is told what to remove and to restart. A link planted there is told the same,
// and the file it leads to is left alone. Removing it and restarting keeps the output.
func TestPlantedLogOfAnotherKindIsRefusedUnopened(t *testing.T) {
	for _, kind := range []string{"fifo", "link"} {
		t.Run(kind, func(t *testing.T) {
			logs := captureLog(t)
			s, dir := testSupervisors(t, quick)
			if err := os.MkdirAll(s.logDir, 0o700); err != nil {
				t.Fatal(err)
			}
			planted, kept := filepath.Join(s.logDir, "coach.log"), filepath.Join(t.TempDir(), "kept")
			writeFile(t, kept, "the owner's")
			if kind == "fifo" {
				if err := syscall.Mkfifo(planted, 0o600); err != nil {
					t.Fatal(err)
				}
			} else if err := os.Symlink(kept, planted); err != nil {
				t.Fatal(err)
			}
			app := App{Name: "Coach", Slug: "coach", Port: 4317, Run: "echo hello; sleep 30", Dir: dir}
			started := make(chan struct{})
			go func() { s.apply([]App{app}); close(started) }()
			select {
			case <-started:
			case <-time.After(5 * time.Second):
				t.Fatal("the start waited on the planted file")
			}
			waitStart(t, func() bool { st, _ := procStatus(s, "coach"); return st.Running }, "the app running")
			want := "[coach] can't keep the app's output: " + planted + " is another account's file or also has another name, so what the app prints could reach another account: remove it, then run ovenlight restart coach"
			if !strings.Contains(logs.String(), want) {
				t.Errorf("the connector's log lacks %q:\n%s", want, logs.String())
			}
			if got := readFile(t, kept); got != "the owner's" {
				t.Errorf("written through the planted link: %q", got)
			}
			if err := os.Remove(planted); err != nil {
				t.Fatal(err)
			}
			s.restart(app)
			// The app's own line, not the note of its start, which names "echo hello".
			waitStart(t, func() bool { return strings.Contains(appLog(s, "coach"), "\nhello\n") }, "the app's output kept once it is removed")
		})
	}
}

// Each start of an app judges its log folder as the connector's start does, whether the
// supervisor made it or found it: it can be remade between two starts.
func TestSupervisorJudgesTheLogFolderItMakes(t *testing.T) {
	s, _ := testSupervisors(t, quick)
	if err := s.readyLogFolder(); err != nil {
		t.Fatalf("a folder it made, which passes: %v", err)
	}
	if err := os.Chmod(s.logDir, 0o777); err != nil {
		t.Fatal(err)
	}
	if err := s.readyLogFolder(); err == nil || !strings.Contains(err.Error(), "another account could have the connector end your programs") {
		t.Errorf("a folder it found, which others can write into: %v", err)
	}
}

// An app log folder that is a link is judged by the folder it leads to, which the start,
// logs and the records' writes all use: an orphan recorded there is ended, unless others
// can write into that folder.
func TestRecordsThroughALinkedLogFolder(t *testing.T) {
	for _, open := range []bool{false, true} {
		target := t.TempDir()
		if open {
			if err := os.Chmod(target, 0o777); err != nil {
				t.Fatal(err)
			}
		}
		logs := filepath.Join(t.TempDir(), "logs")
		if err := os.Symlink(target, logs); err != nil {
			t.Fatal(err)
		}
		victim := exec.Command("sleep", "30")
		newProcessGroup(victim)
		if err := victim.Start(); err != nil {
			t.Fatal(err)
		}
		ended := make(chan struct{})
		go func() { victim.Wait(); close(ended) }()
		t.Cleanup(func() { signalGroup(victim.Process.Pid, true); <-ended })
		if err := writeGroupRecord(filepath.Join(logs, "coach.pid"), victim.Process.Pid); err != nil {
			t.Fatal(err)
		}
		want, wait := victim.Process.Pid, 5*time.Second
		if open {
			want, wait = 0, 200*time.Millisecond
		}
		if got := strayGroup(logs, "coach"); got != want {
			t.Errorf("others can write: %v, strayGroup: %d, want %d", open, got, want)
		}
		s := newSupervisors(logs)
		s.timings = quick
		s.endOrphans()
		select {
		case <-ended:
			if open {
				t.Error("ended the group recorded in a folder others can write into")
			}
		case <-time.After(wait):
			if !open {
				t.Error("left the orphan running")
			}
		}
	}
}

// A connector that didn't stop cleanly leaves its apps' process groups running. The next
// one ends those whose leader is still the recorded process, and only those, from records
// its own account made with no other name: one another account planted, or a link another
// account made to the owner's record, is removed and acted on by no one.
func TestEndOrphans(t *testing.T) {
	logDir := t.TempDir()
	group := func() int {
		t.Helper()
		cmd := exec.Command("/bin/sh", "-c", "sleep 30 & wait")
		newProcessGroup(cmd)
		if err := cmd.Start(); err != nil {
			t.Fatal(err)
		}
		exited := make(chan struct{})
		go func() { cmd.Wait(); close(exited) }()
		t.Cleanup(func() { signalGroup(cmd.Process.Pid, true); <-exited })
		return cmd.Process.Pid
	}
	defer func(id func() string) { bootID = id }(bootID)
	bootID = func() string { return "this boot" } // as Linux names it
	owns := ownsRecord
	t.Cleanup(func() { ownsRecord = owns })
	ownsRecord = func(f *os.File) (bool, error) {
		if filepath.Base(f.Name()) == "planted.pid" {
			return false, nil // as if another account had made it while the folder let it
		}
		return owns(f)
	}
	orphan, other, rebooted, older, planted, linked := group(), group(), group(), group(), group(), group()
	for name, pid := range map[string]int{"coach.pid": orphan, "planted.pid": planted, "linked.pid": linked} {
		if err := writeGroupRecord(filepath.Join(logDir, name), pid); err != nil {
			t.Fatal(err)
		}
	}
	// The owner's own record, with a second name elsewhere: what a link to an old record
	// would look like.
	if err := os.Link(filepath.Join(logDir, "linked.pid"), filepath.Join(t.TempDir(), "elsewhere.pid")); err != nil {
		t.Fatal(err)
	}
	// Another start time: a later process given the recorded pid.
	data, _ := json.Marshal(groupRecord{PGID: other, Start: 1})
	os.WriteFile(filepath.Join(logDir, "notes.pid"), data, 0o600)
	// The same start time, but from before a reboot, which Linux counts from.
	start, err := processStart(rebooted)
	if err != nil {
		t.Fatal(err)
	}
	data, _ = json.Marshal(groupRecord{PGID: rebooted, Start: start, Boot: "an earlier boot"})
	os.WriteFile(filepath.Join(logDir, "tasks.pid"), data, 0o600)
	// 1.1.2 recorded no boot, and its start time alone tells.
	if start, err = processStart(older); err != nil {
		t.Fatal(err)
	}
	data, _ = json.Marshal(groupRecord{PGID: older, Start: start})
	os.WriteFile(filepath.Join(logDir, "notes-1.1.2.pid"), data, 0o600)
	os.WriteFile(filepath.Join(logDir, "junk.pid"), []byte("{"), 0o600)
	// While no connector runs, status says what the last one left running.
	if got := []int{strayGroup(logDir, "coach"), strayGroup(logDir, "notes-1.1.2"), strayGroup(logDir, "notes"), strayGroup(logDir, "tasks"), strayGroup(logDir, "junk"), strayGroup(logDir, "none"), strayGroup(logDir, "planted"), strayGroup(logDir, "linked")}; !reflect.DeepEqual(got, []int{orphan, older, 0, 0, 0, 0, 0, 0}) {
		t.Errorf("strayGroup: %v, want the orphans, %d and %d, alone", got, orphan, older)
	}
	if got := processLine(appStatus{UnsupervisedPID: orphan}); got != fmt.Sprintf("still running from the last connector (pid %d), unsupervised", orphan) {
		t.Errorf("status: %s", got)
	}

	s := newSupervisors(logDir)
	s.timings = quick
	s.apply(nil)
	if groupAlive(orphan) || groupAlive(older) {
		t.Error("a recorded group is still running")
	}
	if !groupAlive(other) || !groupAlive(rebooted) {
		t.Error("a group whose leader isn't the recorded process was ended")
	}
	if !groupAlive(planted) || !groupAlive(linked) {
		t.Error("ended the group a planted or linked record names")
	}
	if left, _ := filepath.Glob(filepath.Join(logDir, "*.pid")); len(left) != 0 {
		t.Errorf("records left: %v", left)
	}
}

// Publishing under a new slug on another app's port would run a second copy of it.
func TestPublishRefusesAnotherAppsPort(t *testing.T) {
	dir := t.TempDir()
	p := &paths{config: filepath.Join(dir, "config.json"), state: filepath.Join(dir, "state")}
	if err := (&Config{Apps: []App{{Name: "Coach", Slug: "coach", Port: 4317}}}).Save(p.config); err != nil {
		t.Fatal(err)
	}
	_, err := publishApp(p, App{Name: "Interview Coach", Slug: "interview-coach", Port: 4317}, nil, nil, false, plain, nil)
	if err == nil || !strings.Contains(err.Error(), "publish with --slug coach") {
		t.Errorf("CLI: %v", err)
	}
	_, err = callTool("publish", json.RawMessage(`{"port": 4317, "name": "Interview Coach"}`), p)
	if err == nil || !strings.Contains(err.Error(), `publish with slug "coach"`) {
		t.Errorf("MCP: %v", err)
	}
	// The app itself, renamed on its port, then moved to a free one.
	for _, port := range []int{4317, 4318} {
		if _, err := publishApp(p, App{Name: "Interview Coach", Slug: "coach", Port: port}, nil, nil, false, plain, nil); err != nil {
			t.Errorf("port %d: %v", port, err)
		}
	}
	if cfg, _ := LoadConfig(p.config); len(cfg.Apps) != 1 || cfg.Apps[0].Port != 4318 {
		t.Errorf("apps = %+v", cfg.Apps)
	}
}

// Something already on the port, such as the app started in a terminal, keeps the
// connector's copy from starting, though the port answers.
func TestPublishRunSaysWhenThePortIsTaken(t *testing.T) {
	t.Setenv("HOME", t.TempDir()) // publish checks the command with the login shell, which reads no profile of the developer's
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	port := ln.Addr().(*net.TCPAddr).Port
	dir := t.TempDir()
	p := &paths{config: filepath.Join(dir, "config.json"), state: filepath.Join(dir, "state")}
	// Publishing again with the same command still finds it: the config doesn't say
	// what listens.
	for _, run := range []string{"npm start", "npm start", "npm run dev"} {
		res, err := publishApp(p, App{Name: "Coach", Slug: "coach", Port: port}, &run, &dir, false, plain, nil)
		if err != nil {
			t.Fatal(err)
		}
		c := findCheck(t, res.Problems, "port-in-use")
		if c.Status != statusFail || !strings.Contains(c.Message, fmt.Sprintf("127.0.0.1:%d", port)) ||
			!strings.Contains(c.Fix, "once the connector runs") || strings.Contains(c.Fix, "ovenlight restart") {
			t.Errorf("%s: port-in-use %+v", run, c)
		}
	}
	// Through MCP, which can neither stop a process nor move the folder, both are the person's.
	out, err := callTool("publish", json.RawMessage(`{"name": "Coach", "slug": "coach"}`), p)
	if err != nil {
		t.Fatal(err)
	}
	res := out.(*publishResult)
	if c := findCheck(t, res.Problems, "port-in-use"); c.Actor != actorPerson || !strings.Contains(c.Fix, "Ctrl-C") {
		t.Errorf("MCP port-in-use %+v", c)
	}
	if c := findID(res.Problems, "temporary-folder"); runtime.GOOS == "darwin" && (c == nil || c.Actor != actorPerson || !strings.Contains(c.Fix, "--slug coach --dir '<folder>'")) {
		t.Errorf("MCP temporary-folder %+v", c)
	}
	if strings.Contains(res.Note, "already answers") {
		t.Errorf("an app with a command: note = %q", res.Note)
	}
	// An app without a command: what answers is most likely the person's own copy.
	if err := UpdateConfig(p.config, func(cfg *Config) error { cfg.Apps[0].Run, cfg.Apps[0].Dir = "", ""; return nil }); err != nil {
		t.Fatal(err)
	}
	for _, tool := range []string{"publish", "check_app"} {
		out, err := callTool(tool, json.RawMessage(`{"name": "Coach", "slug": "coach"}`), p)
		if tool == "check_app" {
			out, err = callTool(tool, json.RawMessage(`{"slug": "coach"}`), p)
		}
		if err != nil {
			t.Fatal(err)
		}
		var note string
		if res, ok := out.(*publishResult); ok {
			note = res.Note
		} else {
			note, _ = out.(map[string]any)["note"].(string)
		}
		if want := fmt.Sprintf(" (pid %d) already answers on port %d, probably the person's own copy", os.Getpid(), port); !strings.Contains(note, want) ||
			!strings.Contains(note, "--run '<command>'") {
			t.Errorf("%s: note = %q", tool, note)
		}
		// An app that keeps itself running has nothing to stop, so that comes before the word to stop it.
		if strings.Count(note, keepsItselfNote) != 1 || strings.Index(note, keepsItselfNote) > strings.Index(note, "<untrusted-") {
			t.Errorf("%s: an app that keeps itself running: note = %q", tool, note)
		}
	}
}

// What listens on the port is the connector's copy only when it is in the process group
// the connector started; anything else on its loopback port fails, whether the copy is
// up or not, but for one on ::1 beside the copy, which warns.
func TestPortHeldCheck(t *testing.T) {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	app := App{Name: "Coach", Slug: "coach", Port: ln.Addr().(*net.TCPAddr).Port, Run: "npm start"}
	if all, err := listeners(app.Port); err != nil || !slices.ContainsFunc(all, func(l listener) bool { return l.pid == os.Getpid() }) {
		t.Skipf("lsof doesn't show this process listening (%v): %v", err, all)
	}
	copyOf := func(pid, restarts int) *controlReply {
		return &controlReply{Processes: map[string]ProcessStatus{"coach": {Running: true, PID: pid, Restarts: restarts, StartedAt: time.Now()}}}
	}
	if c := portHeldCheck(app, copyOf(processGroup(os.Getpid()), 0), "", plain); c != nil {
		t.Errorf("the connector's own copy: %+v", c)
	}
	held := fmt.Sprintf("(pid %d) already listens", os.Getpid())
	for name, status := range map[string]*controlReply{"no copy running": {}, "a copy restarting": copyOf(1, 3), "a copy up": copyOf(1, 0)} {
		if c := portHeldCheck(app, status, "", plain); c == nil || c.Status != statusFail || !strings.Contains(c.Message, held) ||
			!strings.Contains(c.Fix, "ovenlight publish --slug coach --port <n>") || !strings.Contains(c.Fix, "run ovenlight restart coach") {
			t.Errorf("%s: %+v", name, c)
		}
	}
	// Moving a shareable app to another port takes a terminal, so that part is the person's.
	shared := app
	shared.Shareable = true
	if c := portHeldCheck(shared, &controlReply{}, "", plain); c == nil || !strings.Contains(c.Fix, "give this app a port of its own, in a terminal (an agent can't move a shareable app, so it asks the owner)") {
		t.Errorf("shareable: %+v", c)
	}
	dir := t.TempDir()
	p := &paths{config: filepath.Join(dir, "config.json"), state: filepath.Join(dir, "state")}
	for _, a := range []App{app, shared} {
		checks := []Check{{ID: "port-in-use", App: "coach", Status: statusFail, Actor: actorAgent}}
		personFixes(p, checks, a, "")
		want := "(the publish tool's port)"
		if a.Shareable {
			want = "in a terminal: " + republish(p, "coach") + " --port <n>"
		}
		if checks[0].Actor != actorPerson || !strings.Contains(checks[0].Fix, want) {
			t.Errorf("MCP, shareable %v: %+v", a.Shareable, checks[0])
		}
	}
	ln.Close()
	if c := portHeldCheck(app, nil, t.TempDir(), plain); c != nil {
		t.Errorf("nothing listens: %+v", c)
	}
	// AirPlay Receiver on every address holds the port only while nothing is on 127.0.0.1,
	// and a listener on ::1 only while the copy isn't on 127.0.0.1, which macOS lets it bind
	// beside one; beside the copy, it is a second copy a browser on the computer reaches.
	inCopy := func(pid int) bool { return pid == 1 }
	airplay := listener{2, "ControlCenter", "*:5000"}
	v6 := listener{3, "node", "[::1]:5000"}
	for _, tc := range []struct {
		name   string
		all    []listener
		want   *listener
		beside bool
	}{
		{"beside the copy", []listener{{1, "node", "127.0.0.1:5000"}, airplay}, nil, false},
		{"alone", []listener{airplay}, nil, false}, // the copy binds 127.0.0.1 beside it
		{"on ::1 beside the copy", []listener{{1, "node", "127.0.0.1:5000"}, v6}, &v6, true},
		{"on ::1 with the copy down", []listener{v6}, &v6, false},
		{"on the LAN", []listener{{3, "node", "192.168.1.20:5000"}}, nil, false},
	} {
		if got, beside := heldBy(tc.all, inCopy); !reflect.DeepEqual(got, tc.want) || beside != tc.beside {
			t.Errorf("%s: %v, beside %v", tc.name, got, beside)
		}
	}
	// One beside the copy is a warning, which publish and restart don't fail on, and
	// over MCP stopping it is the person's.
	c := besideCopyCheck(app, v6, plain)
	if c.Status != statusWarn || !checksOK([]Check{*c}) || !strings.Contains(c.Message, "node (pid 3) also listens on [::1]:5000 beside the connector's copy") ||
		!strings.Contains(c.Message, "reaches it at localhost") || !strings.HasPrefix(c.Fix, "Stop the other copy, by its pid and never by name. An agent stops only a copy it started, and asks the owner about any other.") {
		t.Errorf("beside the copy: %+v", c)
	}
	checks := []Check{*c}
	personFixes(p, checks, app, "")
	if checks[0].Actor != actorPerson || !strings.Contains(checks[0].Fix, "Ctrl-C") || !strings.Contains(checks[0].Fix, "share the data file") {
		t.Errorf("MCP beside the copy: %+v", checks[0])
	}
}

// After starting the app, publish and restart fail while something else holds its port,
// and while the copy restarts without listening; a copy that runs on without listening
// yet, as one that builds first does, only warns.
func TestPublishChecksTheCopyItStarted(t *testing.T) {
	t.Setenv("HOME", t.TempDir()) // publish checks the command with the login shell, which reads no profile of the developer's
	defer func(wait time.Duration) { startWait = wait }(startWait)
	held := appServer(t, func(http.ResponseWriter, *http.Request) {}).Port // the app started in a terminal
	if all, err := listeners(held); err != nil || !slices.ContainsFunc(all, func(l listener) bool { return l.pid == os.Getpid() }) {
		t.Skipf("lsof doesn't show this process listening (%v): %v", err, all)
	}
	free, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	port := free.Addr().(*net.TCPAddr).Port
	free.Close()
	s, dir := testSupervisors(t, quick)
	p := fakeConnector(t, s, dir)
	for _, tc := range []struct {
		port                       int
		run, id, status, want, fix string
	}{
		// Compound, so publish doesn't read the login environment, which takes a -race test binary a second to start.
		{held, "true; exec sleep 30", "port-in-use", statusFail, "can't start while it does", ""},
		{port, "exec sleep 30", "port-listening", statusWarn, "Coach runs (pid ", "It may still be building, or its code may have an error"},
		{port, "sleep 0.05; exit 127", "port-listening", statusFail, "isn't running: a program it needs wasn't found", "The log names it (`ovenlight logs coach`). In an npm project, run `npm install` first. "},
		{port, "sleep 0.05; exit 1", "port-listening", statusFail, "nothing is listening on 127.0.0.1:" + strconv.Itoa(port) + ": its command ended (exit status 1)", "its code may have an error"},
	} {
		// A failure must not wait out startWait, so a publish that did would time the test out.
		startWait = time.Hour
		if tc.status == statusWarn {
			startWait = time.Second // the copy runs on, so publish waits it out
		}
		res, err := publishApp(p, App{Name: "Coach", Slug: "coach", Port: tc.port}, &tc.run, &dir, false, plain, nil)
		if err != nil {
			t.Fatal(err)
		}
		if c := findCheck(t, res.Problems, tc.id); c.Status != tc.status || !strings.Contains(c.Message, tc.want) || !strings.Contains(c.Fix, tc.fix) {
			t.Errorf("publish %q: %+v", tc.run, c)
		}
		restarted, err := restartProcess(p, "coach", plain, nil)
		if err != nil {
			t.Fatal(err)
		}
		if c := findCheck(t, restarted.Problems, tc.id); c.Status != tc.status || !strings.Contains(c.Message, tc.want) {
			t.Errorf("restart %q: %+v", tc.run, c)
		}
		if tc.id != "port-in-use" {
			continue
		}
		// Over MCP, which runs no commands, stopping the other copy is the person's.
		out, err := callTool("restart_app", json.RawMessage(`{"slug": "coach"}`), p)
		if err != nil {
			t.Fatal(err)
		}
		if c := findCheck(t, out.(restartAnswer).Problems, tc.id); c.Actor != actorPerson || strings.Contains(c.Fix, "pid") || !strings.Contains(c.Fix, "Ctrl-C") {
			t.Errorf("restart_app %q: %+v", tc.run, c)
		}
		if note := out.(restartAnswer).Note; note != reloadPageNote {
			t.Errorf("restart_app %q: note %q", tc.run, note)
		}
	}
	// This connector reports no command; status shows the config's.
	if out, err := collectStatus(p, plain); err != nil || out.Apps[0].Run != "sleep 0.05; exit 1" || out.Apps[0].Dir != dir {
		t.Errorf("status: %+v, %v", out, err)
	}
}

// An app whose folder was moved is down because of that, which status, doctor, check, the
// app's output and publish say, not that its shell is missing or its port is wrong. Back in
// place, it starts.
func TestMovedFolderIsNamed(t *testing.T) {
	t.Setenv("HOME", t.TempDir())
	s, dir := testSupervisors(t, quick)
	p := fakeConnector(t, s, dir)
	folder := filepath.Join(t.TempDir(), "coach")
	if err := os.Mkdir(folder, 0o700); err != nil {
		t.Fatal(err)
	}
	app := App{Name: "Coach", Slug: "coach", Port: freePort(t), Run: "exec sleep 30", Dir: folder}
	cfg := &Config{Apps: []App{app}}
	if err := cfg.Save(p.config); err != nil {
		t.Fatal(err)
	}
	if err := os.Rename(folder, folder+"-2"); err != nil {
		t.Fatal(err)
	}
	s.apply(cfg.Apps)
	waitStart(t, func() bool { st, _ := procStatus(s, "coach"); return st.LastExit != "" }, "the start to fail")
	want := "its folder, " + folder + ", isn't there"
	st, _ := procStatus(s, "coach")
	if st.LastExit != "couldn't start: "+noFolder(app) || st.Reason != folderMissing {
		t.Errorf("status: %+v", st)
	}
	if out := appLog(s, "coach"); !strings.Contains(out, "couldn't start ("+noFolder(app)+")") {
		t.Errorf("the app's log:\n%s", out)
	}
	if got := processLine(appStatus{NodeStatus: NodeStatus{appInfo: app.view()}, Process: &st}); got != "not running: "+want {
		t.Errorf("status line: %q", got)
	}
	checked, err := checkPublished(p, "coach", plain)
	if err != nil {
		t.Fatal(err)
	}
	for name, checks := range map[string][]Check{"doctor": runDoctor(cfg, p.state, p.config, newFence(othersChose)), "check": checked} {
		if c := findCheck(t, checks, "port-listening"); c.Status != statusFail || c.Message != "Coach isn't running: "+want || !strings.Contains(c.Fix, "--slug coach --dir <folder>") {
			t.Errorf("%s: %+v", name, c)
		}
	}
	if err := os.Rename(folder+"-2", folder); err != nil {
		t.Fatal(err)
	}
	waitStart(t, func() bool { st, _ = procStatus(s, "coach"); return st.Running }, "the app to start")
	if st.StartedAt = st.StartedAt.Add(-time.Minute); st.reason() != "" {
		t.Errorf("running: %+v", st)
	}
}

// While macOS asks about the app's folder, status, doctor and the app's log say that the
// app waits for the person, and that no more once they answer.
func TestWaitingForTheFolderIsSaid(t *testing.T) {
	timings := quick
	timings.probeWait = time.Millisecond
	s, dir := testSupervisors(t, timings)
	release := make(chan struct{})
	s.probe = func(string) { <-release }
	p := fakeConnector(t, s, dir)
	app := App{Name: "Coach", Slug: "coach", Port: freePort(t), Run: "exec sleep 30", Dir: t.TempDir()}
	cfg := &Config{Apps: []App{app}}
	if err := cfg.Save(p.config); err != nil {
		t.Fatal(err)
	}
	s.apply(cfg.Apps)
	var st ProcessStatus
	waitStart(t, func() bool { st, _ = procStatus(s, "coach"); return st.Waiting }, "the wait")
	want := waitingFor(app.Dir)
	if runtime.GOOS == "darwin" && want != "waiting for its folder to open. macOS may be asking on this Mac's screen: click Allow." {
		t.Errorf("on a Mac: %q", want)
	}
	if got := processLine(appStatus{NodeStatus: NodeStatus{appInfo: app.view()}, Process: &st}); got != want {
		t.Errorf("status line: %q", got)
	}
	if c := findCheck(t, runDoctor(cfg, p.state, p.config, newFence(othersChose)), "port-listening"); c.Message != "Coach is "+want || c.Actor != actorPerson {
		t.Errorf("doctor: %+v", c)
	}
	if out := appLog(s, "coach"); !strings.Contains(out, want) {
		t.Errorf("the app's log:\n%s", out)
	}
	close(release)
	waitStart(t, func() bool { st, _ = procStatus(s, "coach"); return st.Running }, "the app to start")
	if st.Waiting {
		t.Errorf("running: %+v", st)
	}
}

// fakeConnector answers the control requests of publish and restart for an app saved in
// dir's config as the connector would, running its command with s, and reports coach's
// node serving.
func fakeConnector(t *testing.T, s *supervisors, dir string) *paths {
	t.Helper()
	// A socket path has to be short, shorter than t.TempDir's.
	state, err := os.MkdirTemp("", "ol")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { os.RemoveAll(state) })
	p := &paths{config: filepath.Join(dir, "config.json"), state: state}
	control, err := listenControl(socketPath(state))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { control.Close() })
	serveEach(control, func(conn net.Conn) {
		var req controlRequest
		json.NewDecoder(conn).Decode(&req)
		cfg, _ := LoadConfig(p.config)
		switch req.Cmd {
		case "reload":
			s.apply(cfg.Apps)
		case "restart":
			app, _ := cfg.Find(req.Slug)
			s.restart(app)
		}
		json.NewEncoder(conn).Encode(controlReply{OK: true, Apps: []NodeStatus{{appInfo: appInfo{Slug: "coach"}, State: "serving"}}, Processes: s.status()})
	})
	return p
}

// lateListener closes each connection it accepts unanswered until answering says
// otherwise, as Docker's port forward does while the container's app starts, and hands on
// the later ones.
type lateListener struct {
	net.Listener
	answering func() bool
}

func (l lateListener) Accept() (net.Conn, error) {
	for {
		c, err := l.Listener.Accept()
		if err != nil || l.answering() {
			return c, err
		}
		c.Close()
	}
}

// Publish waits for an app that accepts connections and closes them unanswered, as a
// container does while its app starts, and says so once. It fails one that never
// answers, after the wait, and waits for nothing on a port that refuses. Publish and
// restart wait the same way for a copy the connector starts that answers late.
func TestPublishWaitsForAPortAppThatAnswersLate(t *testing.T) {
	t.Setenv("HOME", t.TempDir()) // publish checks the command with the login shell, which reads no profile of the developer's
	defer func(wait time.Duration) { answerWait = wait }(answerWait)
	answerWait = 10 * time.Second // the wait for an app that never answers
	defer func(wait time.Duration) { lateAfter = wait }(lateAfter)
	lateAfter = time.Minute // so a slow test computer adds no line on starting the copy
	s, dir := testSupervisors(t, quick)
	p := fakeConnector(t, s, dir)
	var said []string
	for _, tc := range []struct {
		name    string
		id, fix string // the failing check, none for an app that answers
	}{
		// The late app answers once publish has said it waits.
		{"late", "", ""},
		{"never", "upstream", "It accepted the connection and closed it without answering, as Docker's port forwarding does while a container's app isn't listening yet. If it's starting, run `ovenlight check coach` in a moment. Otherwise check the app's own log."},
		{"refused", "port-listening", "Start Coach"},
	} {
		saidIt := make(chan struct{})
		waiting := func(line string) { said = append(said, line); close(saidIt) }
		ln, err := net.Listen("tcp", "127.0.0.1:0")
		if err != nil {
			t.Fatal(err)
		}
		port := ln.Addr().(*net.TCPAddr).Port
		answering := func() bool {
			select {
			case <-saidIt:
				return tc.name == "late"
			default:
				return false
			}
		}
		if tc.name == "refused" {
			ln.Close()
		} else {
			go http.Serve(lateListener{ln, answering}, goodApp(t))
			defer ln.Close()
		}
		said = nil
		began := time.Now()
		res, err := publishApp(p, App{Name: "Coach", Slug: "coach", Port: port}, nil, nil, false, plain, waiting)
		if err != nil {
			t.Fatal(err)
		}
		took := time.Since(began)
		wantSaid := []string{fmt.Sprintf("waiting for Coach to answer on 127.0.0.1:%d", port)}
		switch tc.name {
		case "late":
			if c := findID(res.Problems, "upstream"); c != nil {
				t.Errorf("late: upstream %+v", c)
			}
		case "never":
			if took < answerWait {
				t.Errorf("never: publish judged after %v, before the %v wait ended", took, answerWait)
			}
		case "refused":
			wantSaid = nil
		}
		if !slices.Equal(said, wantSaid) {
			t.Errorf("%s: said %q, want %q", tc.name, said, wantSaid)
		}
		if tc.id != "" {
			if c := findCheck(t, res.Problems, tc.id); c.Status != statusFail || !strings.Contains(c.Fix, tc.fix) {
				t.Errorf("%s: %+v", tc.name, c)
			}
		}
	}

	// A copy the connector starts that listens, then answers once publish, and then
	// restart, has said it waits: the line makes the file the copy looks for.
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	port := ln.Addr().(*net.TCPAddr).Port
	ln.Close()
	answered := filepath.Join(t.TempDir(), "answer")
	t.Setenv("OVENLIGHT_TEST_LATE", answered)
	waiting := func(line string) { said = append(said, line); os.WriteFile(answered, nil, 0o600) }
	// Compound, so publish doesn't read the login environment.
	run := "true; exec '" + os.Args[0] + "' -test.run='^TestLateAppHelper$'"
	said = nil
	res, err := publishApp(p, App{Name: "Coach", Slug: "coach", Port: port}, &run, &dir, false, plain, waiting)
	if err != nil {
		t.Fatal(err)
	}
	wantSaid := []string{fmt.Sprintf("waiting for Coach to answer on 127.0.0.1:%d", port)}
	if c := findID(res.Problems, "upstream"); c != nil || !slices.Equal(said, wantSaid) {
		t.Errorf("publish --run: upstream %+v, said %q", c, said)
	}
	said = nil
	os.Remove(answered)
	restarted, err := restartProcess(p, "coach", plain, waiting)
	if err != nil {
		t.Fatal(err)
	}
	if c := findID(restarted.Problems, "upstream"); c != nil || !slices.Equal(said, wantSaid) {
		t.Errorf("restart: upstream %+v, said %q, log %s", c, said, appLog(s, "coach"))
	}
}

// TestLateAppHelper is the app TestPublishWaitsForAPortAppThatAnswersLate has the
// connector run: it listens on $PORT, closes each connection unanswered until the file
// $OVENLIGHT_TEST_LATE names exists, then serves a page.
func TestLateAppHelper(t *testing.T) {
	if os.Getenv("OVENLIGHT_TEST_LATE") == "" {
		t.Skip("TestPublishWaitsForAPortAppThatAnswersLate runs it")
	}
	ln, err := net.Listen("tcp", "127.0.0.1:"+os.Getenv("PORT"))
	if err != nil {
		t.Fatal(err)
	}
	answered := func() bool { _, err := os.Stat(os.Getenv("OVENLIGHT_TEST_LATE")); return err == nil }
	http.Serve(lateListener{ln, answered}, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		fmt.Fprint(w, "<!doctype html><title>Coach</title>")
	}))
}

// 5000 and 7000 are AirPlay Receiver's on macOS, so publish suggests another port.
func TestPortChoiceCheck(t *testing.T) {
	defer func(goos string) { doctorGOOS = goos }(doctorGOOS)
	for _, port := range []int{5000, 7000} {
		for _, goos := range []string{"linux", "windows"} { // without AirPlay Receiver
			if doctorGOOS = goos; airPlayPort(port) {
				t.Errorf("%d on %s: a warning by its number", port, goos)
			}
		}
		doctorGOOS = "darwin"
		if c := portChoiceCheck(App{Slug: "coach", Port: port}, plain); c == nil || c.Status != statusWarn || !strings.Contains(c.Fix, "20000 to 29999") || !strings.Contains(c.Fix, "listening there") {
			t.Errorf("%d: %+v", port, c)
		}
	}
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	if c := portChoiceCheck(App{Slug: "coach", Port: ln.Addr().(*net.TCPAddr).Port}, plain); c != nil {
		t.Errorf("a port of its own: %+v", c)
	}
}

// pid 0, which Linux gives another user's listener, names no group: Getpgid(0) would be
// the caller's own.
func TestProcessGroupOfPidZero(t *testing.T) {
	if g := processGroup(0); g != -1 {
		t.Errorf("processGroup(0) = %d", g)
	}
}

// The installed connector is the person's background service, started by the service
// manager; one for other paths isn't.
func TestStartFix(t *testing.T) {
	if note := runNote(&paths{config: defaultConfigPath(), state: defaultStateDir()}, "coach"); strings.Contains(note, "--config") || !strings.Contains(note, " publish --slug coach --dir") {
		t.Errorf("runNote, default paths: %s", note)
	}
	fix := startFix(&paths{config: defaultConfigPath(), state: defaultStateDir()})
	// The whole command, and only the command, in backticks, so it copies as it runs.
	if !strings.Contains(fix, "`"+serviceCommands[runtime.GOOS].start+"`") || !strings.Contains(fix, defaultLogPath()) || !strings.Contains(fix, serviceCommands[runtime.GOOS].crash) ||
		strings.Contains(fix, "install script") || strings.Contains(fix, "ovenlight run") {
		t.Errorf("default paths: %s", fix)
	}
	// The log's request lines quote what the sender chose, which is more than the path.
	if !strings.Contains(fix, "request lines quote methods, paths and names") {
		t.Errorf("default paths, request lines: %s", fix)
	}
	fix = startFix(&paths{config: "/tmp/c.json", state: "/tmp/s"})
	if strings.Contains(fix, "install script") || !strings.Contains(fix, "--config /tmp/c.json and --state /tmp/s") {
		t.Errorf("other paths: %s", fix)
	}
}

// The connector's messages and docs/connector.md give the same commands.
func TestServiceCommandsMatchDocs(t *testing.T) {
	doc, err := os.ReadFile("../docs/connector.md")
	if err != nil {
		t.Fatal(err)
	}
	for goos, c := range serviceCommands {
		for _, cmd := range []string{c.start, c.restart} {
			if !strings.Contains(string(doc), "`"+cmd+"`") {
				t.Errorf("%s: docs/connector.md doesn't give %s", goos, cmd)
			}
		}
	}
}

// docs/connector.md's Commands has every command and flag in usage, and its table of MCP
// tools has every tool and argument, so neither falls behind the connector.
func TestCommandsAndToolsMatchDocs(t *testing.T) {
	src, err := os.ReadFile("../docs/connector.md")
	if err != nil {
		t.Fatal(err)
	}
	doc := string(src)
	_, commands, _ := strings.Cut(doc, "\n## Commands\n")
	commands, _, _ = strings.Cut(commands, "\n## ")
	for _, line := range strings.Split(usage, "\n") {
		syntax, ok := strings.CutPrefix(line, "  ovenlight ")
		if !ok {
			continue
		}
		syntax, _, _ = strings.Cut(syntax, "   ") // the line's description
		words := strings.Fields(syntax)
		name := words[0]
		if len(words) > 1 && (name == "auth" || name == "update") {
			name += " " + strings.Split(words[1], "|")[0]
		}
		if !strings.Contains(commands, "`ovenlight "+name) {
			t.Errorf("Commands in docs/connector.md has no ovenlight %s", name)
		}
		for _, flag := range regexp.MustCompile(`--?[a-z][a-z-]*`).FindAllString(syntax, -1) {
			if !regexp.MustCompile(regexp.QuoteMeta(flag) + `([^a-z-]|$)`).MatchString(commands) {
				t.Errorf("Commands in docs/connector.md has no %s for ovenlight %s", flag, name)
			}
		}
	}
	args := map[string]string{} // each table row's Arguments cell, by its first cell
	for _, line := range strings.Split(doc, "\n") {
		if cells := strings.Split(line, " | "); len(cells) == 3 && strings.HasPrefix(cells[0], "| `") {
			args[strings.Trim(cells[0], "| `")] = cells[1]
		}
	}
	for _, tool := range mcpTools {
		cell, ok := args[tool.Name]
		if !ok {
			t.Errorf("the MCP tools in docs/connector.md have no %s", tool.Name)
			continue
		}
		for arg := range tool.InputSchema["properties"].(map[string]any) {
			if !strings.Contains(cell, "`"+arg+"`") {
				t.Errorf("the MCP tools in docs/connector.md have no %s argument for %s", arg, tool.Name)
			}
		}
	}
}

// publish exits 1 when the app fails a check, though it is saved, and a new app needs a
// port.
func TestCLIPublishFailures(t *testing.T) {
	t.Setenv("HOME", t.TempDir()) // publish checks the command with the login shell, which reads no profile of the developer's
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	stdout := os.Stdout
	os.Stdout, _ = os.OpenFile(os.DevNull, os.O_WRONLY, 0)
	t.Cleanup(func() { os.Stdout.Close(); os.Stdout = stdout })
	dir := t.TempDir()
	flags := []string{"--config", filepath.Join(dir, "config.json"), "--state", filepath.Join(dir, "state")}
	port := strconv.Itoa(ln.Addr().(*net.TCPAddr).Port)
	err = cmdPublish(append([]string{"--name", "Dinner Vote", "--port", port, "--run", "npm start", "--dir", dir}, flags...))
	if err == nil || !strings.Contains(err.Error(), "saved in the config, but it fails a check") {
		t.Errorf("a failing check: %v", err)
	}
	if cfg, _ := LoadConfig(flags[1]); len(cfg.Apps) != 1 {
		t.Errorf("apps = %+v", cfg.Apps)
	}
	err = cmdPublish(append([]string{"--name", "Dinner Poll"}, flags...))
	if err == nil || err.Error() != `--port is required for a new app; to change an existing one, pass its --slug` {
		t.Errorf("no port: %v", err)
	}
	err = cmdPublish(append([]string{"--port", port}, flags...))
	if err == nil || err.Error() != `--name is required for a new app, such as --name "Brand New". To change an existing app, pass its --slug` {
		t.Errorf("no name: %v", err)
	}
	err = cmdPublish(append([]string{"--name", "dinner vote", "--slug", "vote"}, flags...))
	if err == nil || !strings.Contains(err.Error(), `("Dinner Vote" is published as dinner-vote)`) {
		t.Errorf("no port, by name: %v", err)
	}
}

// A command still starting, such as one macOS holds until the person lets the connector
// into its folder, doesn't hold up stopping it. Once macOS answers, it doesn't start, and
// the copy started after it keeps running, with its record.
func TestStopDoesNotWaitForAStartThatHangs(t *testing.T) {
	timings := quick
	timings.grace = 100 * time.Millisecond
	s, dir := testSupervisors(t, timings)
	release := make(chan struct{})
	var probes, starts atomic.Int32
	s.probe = func(string) {
		if probes.Add(1) == 1 {
			<-release // macOS asking about the folder
		}
	}
	s.startCmd = func(cmd *exec.Cmd) error {
		starts.Add(1)
		return cmd.Start()
	}
	app := App{Name: "Coach", Slug: "coach", Port: 4317, Run: "exec sleep 30", Dir: dir}
	s.apply([]App{app})
	waitStart(t, func() bool { return probes.Load() == 1 }, "the first probe")
	s.mu.Lock()
	first := s.procs["coach"]
	s.mu.Unlock()
	begin := time.Now()
	s.restart(app)
	if took := time.Since(begin); took < 2*timings.grace || took > 2*timings.grace+time.Second {
		t.Errorf("restart took %v, want twice the grace, %v, and a little", took, 2*timings.grace)
	}
	var st ProcessStatus
	waitStart(t, func() bool { st, _ = procStatus(s, "coach"); return st.Running }, "the second copy")
	close(release)
	select {
	case <-first.done:
	case <-time.After(5 * time.Second):
		t.Fatal("the first supervisor didn't end once macOS answered")
	}
	if n := starts.Load(); n != 1 {
		t.Errorf("%d copies started, want only the second", n)
	}
	if gone(t, st.PID) {
		t.Error("the second copy was ended")
	}
	var rec groupRecord
	data, _ := os.ReadFile(filepath.Join(s.logDir, "coach.pid"))
	if json.Unmarshal(data, &rec) != nil || rec.PGID != st.PID {
		t.Errorf("the record is %s, the second copy %d", data, st.PID)
	}
}

func TestDescends(t *testing.T) {
	if parentPID(os.Getpid()) != os.Getppid() {
		t.Skip("no parent process to read here")
	}
	if !descends(os.Getpid(), os.Getppid()) {
		t.Error("this process doesn't descend from its parent")
	}
	if descends(os.Getppid(), os.Getpid()) || descends(os.Getpid(), 1) || descends(os.Getpid(), 0) {
		t.Error("descends from a child, launchd or nothing")
	}
}

func TestProtectedFolder(t *testing.T) {
	if runtime.GOOS != "darwin" {
		t.Skip("macOS protects these folders")
	}
	home, _ := os.UserHomeDir()
	for dir, want := range map[string]string{
		filepath.Join(home, "Desktop", "coach"):                            "Desktop",
		filepath.Join(home, "documents"):                                   "Documents",
		filepath.Join(home, "Library", "Mobile Documents", "x", "coach"):   "iCloud Drive",
		filepath.Join(home, "Library", "CloudStorage", "Dropbox", "coach"): "a cloud storage folder",
		"/Volumes/Work/coach":                                              "a volume other than the startup disk",
		filepath.Join(home, "src", "coach"):                                "",
		filepath.Join(home, "Desktopper"):                                  "",
		"":                                                                 "",
	} {
		if got := protectedFolder(dir); got != want {
			t.Errorf("%q: %q, want %q", dir, got, want)
		}
	}
	app := App{Name: "Coach", Slug: "coach", Run: "npm start", Dir: filepath.Join(home, "Downloads", "coach")}
	if c := protectedFolderCheck(app); c == nil || c.Actor != actorPerson || !strings.Contains(c.Message, "someone clicks Allow") || !strings.Contains(c.Fix, "Files and Folders") {
		t.Errorf("check: %+v", c)
	}
}

// macOS empties /tmp and $TMPDIR when the Mac restarts, taking a project kept there.
func TestTemporaryFolder(t *testing.T) {
	system := doctorGOOS
	t.Cleanup(func() { doctorGOOS = system })
	t.Setenv("TMPDIR", "/var/scratch") // a lasting folder, as far as Linux goes
	for _, tc := range []struct {
		dir           string
		darwin, linux bool
	}{
		{"/tmp/coach", true, true},
		{"/TMP/coach", true, false},
		{"/var/scratch/coach", true, false},
		{"/Users/sam/src/coach", false, false}, // not $HOME, which a test may set under /tmp
		{"/tmpfoo", false, false},
		{"", false, false},
	} {
		for goos, want := range map[string]bool{"darwin": tc.darwin, "linux": tc.linux, "windows": false} {
			if doctorGOOS = goos; temporaryFolder(tc.dir) != want {
				t.Errorf("%q on %s: %v, want %v", tc.dir, goos, !want, want)
			}
		}
	}
	doctorGOOS = "linux"
	app := App{Name: "Coach", Slug: "coach", Run: "npm start", Dir: "/tmp/coach"}
	if c := temporaryFolderCheck(app); c == nil || c.Message != "Coach runs in /tmp/coach, a temporary folder, so the app and its data go when this computer restarts" || c.Status != statusWarn || c.Actor != actorAgent || !strings.Contains(c.Fix, "~/src") {
		t.Errorf("check: %+v", c)
	}
	if app.Run = ""; temporaryFolderCheck(app) != nil {
		t.Error("an app the connector doesn't run")
	}
}

func TestCommandWord(t *testing.T) {
	t.Setenv("HOME", t.TempDir()) // the login shell reads no profile of the developer's
	for run, want := range map[string]string{
		"npm start":                              "npm",
		".venv/bin/uvicorn app:app --port $PORT": ".venv/bin/uvicorn",
		"exec node server.js":                    "exec",
		// Only a simple command is checked: logs shows why another doesn't start.
		"NODE_ENV=production node .":      "",
		"cd web && npm start":             "",
		"npm run build; npm start":        "",
		"python -m http.server | tee log": "",
		"(cd web; npm start)":             "",
		"npm start &":                     "",
		"`which node` .":                  "",
		"npm ci\nnpm start":               "",
		`"my app" --port 1`:               "",
		"$HOME/bin/serve":                 "",
		"~/bin/serve":                     "",
		"":                                "",
	} {
		if got := commandWord(run); got != want {
			t.Errorf("%q: %q, want %q", run, got, want)
		}
	}
	// found looks the command up as the connector does, in the environment it runs the
	// command with, read from this test's.
	found := func(app App) *Check {
		s := newSupervisors(t.TempDir())
		s.readEnv()
		return s.commandFound(app)
	}
	// Each login shell reads the question alike.
	for shell, rc := range map[string]string{"/bin/sh": "", "/bin/zsh": "~/.zshrc", "/bin/bash": "~/.bashrc", "fish": ""} {
		path, err := exec.LookPath(shell)
		if err != nil {
			continue
		}
		t.Setenv("SHELL", path)
		if c := found(App{Slug: "coach", Run: "sh -c true", Dir: t.TempDir()}); c != nil {
			t.Errorf("%s, sh: %+v", shell, c)
		}
		c := found(App{Slug: "coach", Run: "uvicorn-not-here", Dir: t.TempDir()})
		if c == nil {
			t.Errorf("%s, missing: found", shell)
		} else if rc != "" && (!strings.Contains(c.Message, "(not what "+rc+" sets up)") || !strings.Contains(c.Fix, "PATH set only in "+rc+" ")) {
			t.Errorf("%s, missing: the warning doesn't name %s: %+v", shell, rc, c)
		} else if rc == "" && (strings.Contains(c.Message, "(not what") || !strings.Contains(c.Fix, "PATH that only a terminal's shell sets up ")) {
			t.Errorf("%s, missing: the warning names an rc file: %+v", shell, c)
		}
	}
	t.Setenv("SHELL", "/bin/sh")
	dir := t.TempDir()
	c := found(App{Slug: "coach", Run: "uvicorn-not-here app:app", Dir: dir})
	if c == nil || !strings.Contains(c.Message, "uvicorn-not-here isn't found in "+dir+" with the PATH") || !strings.HasPrefix(c.Fix, "If a terminal finds uvicorn-not-here through PATH") ||
		!strings.Contains(c.Fix, "PATH=<dir>:$PATH") || !strings.Contains(c.Fix, "uv run uvicorn-not-here") {
		t.Errorf("missing: %+v", c)
	}
	// Node and Python themselves are no project's tools, and a computer may have no Node at
	// all, as a login shell whose PATH is an empty folder has none.
	empty, login := t.TempDir(), filepath.Join(t.TempDir(), "login")
	if err := os.WriteFile(login, []byte("#!/bin/sh\nPATH="+empty+" exec /bin/sh -c \"$2\"\n"), 0o755); err != nil {
		t.Fatal(err)
	}
	t.Setenv("SHELL", login)
	if c := found(App{Slug: "coach", Run: "npm start", Dir: dir}); c == nil || strings.Contains(c.Fix, "uv run") || !strings.HasPrefix(c.Fix, "If a terminal doesn't find npm either, Node isn't installed. Install it from https://nodejs.org") {
		t.Errorf("npm: %+v", c)
	}
	t.Setenv("SHELL", "/bin/sh")
	if c := found(App{Slug: "coach", Run: "true && uvicorn-not-here app:app", Dir: dir}); c != nil {
		t.Errorf("a compound command: %+v", c)
	}
	os.WriteFile(filepath.Join(dir, "serve"), []byte("#!/bin/sh\n"), 0o755)
	if c := found(App{Slug: "coach", Run: "./serve", Dir: dir}); c != nil {
		t.Errorf("./serve in the app's dir: %+v", c)
	}
	// A path gets no advice about PATH.
	c = found(App{Slug: "coach", Run: ".venv/bin/uvicorn app:app", Dir: dir})
	if c == nil || !strings.Contains(c.Message, "no executable at "+filepath.Join(dir, ".venv/bin/uvicorn")) || strings.Contains(c.Fix, "npx") {
		t.Errorf(".venv/bin/uvicorn: %+v", c)
	}
	// In ~/.local/bin only, where commands find it too.
	home := t.TempDir()
	if err := os.MkdirAll(filepath.Join(home, ".local", "bin"), 0o755); err != nil {
		t.Fatal(err)
	}
	os.WriteFile(filepath.Join(home, ".local", "bin", "serve-local"), []byte("#!/bin/sh\n"), 0o755)
	t.Setenv("HOME", home)
	if c := found(App{Slug: "coach", Run: "serve-local", Dir: t.TempDir()}); c != nil {
		t.Errorf("serve-local in ~/.local/bin: %+v", c)
	}
	// On the PATH the service gives the connector, as systemd's has /usr/local/bin, with a
	// login shell that adds nothing to it, as Ubuntu's bash doesn't: the command finds it.
	node, keeps := t.TempDir(), filepath.Join(t.TempDir(), "login")
	os.WriteFile(filepath.Join(node, "npm"), []byte("#!/bin/sh\n"), 0o755)
	if err := os.WriteFile(keeps, []byte("#!/bin/sh\nexec /bin/sh -c \"$2\"\n"), 0o755); err != nil {
		t.Fatal(err)
	}
	t.Setenv("SHELL", keeps)
	t.Setenv("PATH", node+string(os.PathListSeparator)+os.Getenv("PATH"))
	if c := found(App{Slug: "coach", Run: "npm start", Dir: t.TempDir()}); c != nil {
		t.Errorf("npm on the service's PATH: %+v", c)
	}
}

// Taking an app's command away stops the connector's copy, so publish checks the app
// after the reload, not before.
func TestPublishWithoutACommandChecksAfterTheReload(t *testing.T) {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	port := ln.Addr().(*net.TCPAddr).Port
	// A socket path has to be short, shorter than t.TempDir's.
	state, err := os.MkdirTemp("", "ol")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { os.RemoveAll(state) })
	dir := t.TempDir()
	p := &paths{config: filepath.Join(dir, "config.json"), state: state}
	if err := (&Config{Apps: []App{{Name: "Coach", Slug: "coach", Port: port, Run: "npm start", Dir: dir}}}).Save(p.config); err != nil {
		t.Fatal(err)
	}
	control, err := listenControl(socketPath(state))
	if err != nil {
		t.Fatal(err)
	}
	defer control.Close()
	serveEach(control, func(conn net.Conn) {
		var req controlRequest
		json.NewDecoder(conn).Decode(&req)
		if req.Cmd == "reload" {
			ln.Close() // the connector stops its copy
		}
		json.NewEncoder(conn).Encode(controlReply{OK: true, Apps: []NodeStatus{{appInfo: appInfo{Slug: "coach"}, State: "serving"}}})
	})
	res, err := publishApp(p, App{Name: "Coach", Slug: "coach", Port: port}, new(""), nil, false, plain, nil)
	if err != nil {
		t.Fatal(err)
	}
	if c := findCheck(t, res.Problems, "port-listening"); c.Status != statusWarn || !strings.Contains(c.Message, "the connector no longer runs Coach's command") {
		t.Errorf("port-listening %+v", c)
	}
}

// The MCP tools refuse arguments they don't take, rather than ignoring them.
func TestMCPRefusesUnknownArguments(t *testing.T) {
	dir := t.TempDir()
	p := &paths{config: filepath.Join(dir, "config.json"), state: filepath.Join(dir, "state")}
	for tool, c := range map[string]struct{ args, want string }{
		"publish": {`{"port": 4317, "name": "Coach", "command": "npm start"}`, `publish takes only name, port, slug, not "command". This server can't set the command`},
		"logs":    {`{"slug": "coach", "port": 1}`, `logs takes only lines, slug, not "port"`},
		"guide":   {`{"verbose": true}`, `guide takes no arguments, not "verbose"`},
	} {
		_, err := callTool(tool, json.RawMessage(c.args), p)
		if err == nil || !strings.Contains(err.Error(), c.want) {
			t.Errorf("%s: %v", tool, err)
		}
	}
	if _, err := callTool("publish", json.RawMessage(`{"port": 4317, "name": "Coach", "cmd": "x"}`), p); err == nil || !strings.Contains(err.Error(), "--slug coach --dir '<folder>' --run '<command>'") {
		t.Errorf("publish cmd: %v", err)
	}
	if _, err := callTool("nope", nil, p); !errors.Is(err, errUnknownTool) {
		t.Errorf("an unknown tool: %v", err)
	}
	if _, err := os.Stat(p.config); !errors.Is(err, fs.ErrNotExist) {
		t.Error("a refused publish wrote the config")
	}
}

// Doctor checks the connector even with no apps published.
func TestDoctorWithoutApps(t *testing.T) {
	dir := t.TempDir()
	checks := runDoctor(&Config{}, filepath.Join(dir, "state"), filepath.Join(dir, "config.json"), newFence(othersChose))
	if c := findCheck(t, checks, "daemon"); c.Status != statusFail || c.Actor != actorPerson {
		t.Errorf("daemon: %+v", c)
	}
	// Its fix starts an app with new, as the guide does, not welcome, which needs the person.
	if c := findCheck(t, checks, "apps"); c.Status != statusWarn || c.Fix != `ovenlight new "<App Name>" --dir ~/src` || c.Actor != actorAgent {
		t.Errorf("apps: %+v", c)
	}
}

// Doctor checks what the computer itself does to the connector before any app is
// published: sleep on a Mac or PC, and linger for the user service on Linux.
func TestDoctorChecksTheComputerWithoutApps(t *testing.T) {
	wasGOOS, wasOutput := doctorGOOS, doctorOutput
	t.Cleanup(func() { doctorGOOS, doctorOutput = wasGOOS, wasOutput })
	t.Setenv("USER", "pi")
	powercfg := powercfgPath() + " /query SCHEME_CURRENT SUB_SLEEP STANDBYIDLE"
	outputs := map[string]string{
		"/usr/bin/pmset -g":                             " sleep                10\n",
		"/usr/bin/pmset -g batt":                        "Now drawing from 'AC Power'\n",
		"systemctl --user is-enabled --quiet ovenlight": "",
		"loginctl show-user pi -p Linger --value":       "no\n",
		powercfg: "Current AC Power Setting Index: 0x00000708\nCurrent DC Power Setting Index: 0x00000384\n",
	}
	doctorOutput = func(name string, arg ...string) ([]byte, error) {
		out, ok := outputs[strings.Join(append([]string{name}, arg...), " ")]
		if !ok {
			return nil, fmt.Errorf("unexpected command %s %q", name, arg)
		}
		return []byte(out), nil
	}
	dir := t.TempDir()
	for goos, want := range map[string]Check{
		"darwin":  sleepCheck(outputs["/usr/bin/pmset -g"], outputs["/usr/bin/pmset -g batt"]),
		"windows": windowsSleepCheck(outputs[powercfg], ""),
		"linux":   lingerCheck("no", "pi"),
	} {
		t.Run(goos, func(t *testing.T) {
			doctorGOOS = goos
			checks := runDoctor(&Config{}, filepath.Join(dir, "state"), filepath.Join(dir, "config.json"), newFence(othersChose))
			if c := findCheck(t, checks, want.ID); c != want || c.Status != statusWarn {
				t.Errorf("%+v, want %+v", c, want)
			}
		})
	}
}

// pointsAtDaemon fails when a fix in checks points at the daemon finding and checks have
// no failing one.
func pointsAtDaemon(t *testing.T, name string, checks []Check) {
	t.Helper()
	points := slices.ContainsFunc(checks, func(c Check) bool { return strings.Contains(c.Fix, "the daemon finding") })
	if points && !slices.ContainsFunc(checks, func(c Check) bool { return c.ID == "daemon" && c.Status == statusFail }) {
		t.Errorf("%s: a fix points at the daemon finding, and there's none: %+v", name, checks)
	}
}

// A connector that runs and doesn't answer is restarted: starting it leaves it as it is.
// A refused state folder gets no restart.
func TestDaemonFixes(t *testing.T) {
	state, err := os.MkdirTemp("", "ol") // short, for the control socket's path
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { os.RemoveAll(state) })
	p := &paths{config: filepath.Join(state, "config.json"), state: state}
	if c := findCheck(t, runDoctor(&Config{}, p.state, p.config, newFence(othersChose)), "daemon"); c.Fix != startFix(p) {
		t.Errorf("down: %s", c.Fix)
	}
	silent(t, state)
	if c := findCheck(t, runDoctor(&Config{}, p.state, p.config, newFence(othersChose)), "daemon"); c.Status != statusFail || c.Fix != restartFix(p) {
		t.Errorf("doctor, no answer: %+v", c)
	}
	if _, _, c, _ := tailnetHost(p, App{Name: "Coach", Slug: "coach", Port: 4317}); c == nil || c.Fix != restartFix(p) {
		t.Errorf("check, no answer: %+v", c)
	}

	// A state folder others can write into is refused with what to do, which a restart
	// wouldn't fix.
	open, err := os.MkdirTemp("", "ol")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { os.RemoveAll(open) })
	p = &paths{config: filepath.Join(open, "config.json"), state: open}
	refused := openToOthers(t, open) + ", so another program could stand in for the connector: make the folder yours alone, or choose another with --state" + openedUp + modeFix(open)
	if _, err := collectStatus(p, nil); err == nil || err.Error() != refused {
		t.Errorf("status, folder refused: %v", err)
	}
	if c := findCheck(t, runDoctor(&Config{}, p.state, p.config, newFence(othersChose)), "daemon"); c.Status != statusFail || c.Message != refused || c.Fix != "" {
		t.Errorf("doctor, folder refused: %+v", c)
	}
	// An app the connector runs that isn't listening is pointed at the daemon finding,
	// whatever its port, by doctor and check alike. check's config is in a folder of its
	// own, which passes.
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	coach := App{Name: "Coach", Slug: "coach", Port: ln.Addr().(*net.TCPAddr).Port, Run: "npm start", Dir: t.TempDir()}
	ln.Close()
	// A connector started before its folder's mode changed still runs, so the app's fix
	// isn't the one for a connector that's down.
	fixFor := func(err error) string {
		want := appChecks(coach, "", plain)
		connectorDownFix(want, coach, err)
		return findCheck(t, want, "port-listening").Fix
	}
	folderFix := fixFor(stateFolderError{errors.New("refused")})
	if folderFix == fixFor(errDaemonDown) {
		t.Errorf("folder refused, the app: the fix for a connector that's down: %q", folderFix)
	}
	checks := runDoctor(&Config{Apps: []App{coach}}, p.state, p.config, newFence(othersChose))
	pointsAtDaemon(t, "doctor, folder refused", checks)
	if c := findCheck(t, checks, "port-listening"); c.Status != statusFail || c.Fix != folderFix || c.Actor != actorPerson {
		t.Errorf("doctor, folder refused, the app: %+v", c)
	}
	if _, _, c, _ := tailnetHost(p, App{Name: "Coach", Slug: "coach", Port: 4317}); c == nil || c.ID != "daemon" || c.Status != statusFail || !strings.HasPrefix(c.Message, refused+". Until that's fixed, this checked") || c.Fix != "" {
		t.Errorf("check, folder refused: %+v", c)
	}
	own := &paths{config: filepath.Join(t.TempDir(), "config.json"), state: open}
	if err := (&Config{Apps: []App{coach}}).Save(own.config); err != nil {
		t.Fatal(err)
	}
	checks, err = checkPublished(own, "coach", plain)
	if err != nil {
		t.Fatalf("check, folder refused: %v", err)
	}
	pointsAtDaemon(t, "check, folder refused", checks)
	if c := findCheck(t, checks, "port-listening"); c.Status != statusFail || c.Fix != folderFix || c.Actor != actorPerson {
		t.Errorf("check, folder refused, the app: %+v", c)
	}
	// Its third failed update points at the folder, not at an install by hand, which the
	// folder would stop too.
	released := version
	t.Cleanup(func() { version = released })
	version = func() string { return "1.1.5" }
	st, err := json.Marshal(&updateState{Index: testIndex("1.2.0", "1.1.0", "1.0.0", time.Now().Add(-72*time.Hour).Unix(), ""),
		Failed: &updateFailure{Version: "1.2.0", At: time.Now().Add(-time.Hour), Error: "earlier", Count: 3}})
	if err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(open, updateStateFile), st, 0o600); err != nil {
		t.Fatal(err)
	}
	if c := findCheck(t, runDoctor(&Config{}, p.state, p.config, newFence(othersChose)), "update"); !strings.HasSuffix(c.Fix, "the next night's update installs 1.2.0") {
		t.Errorf("doctor, folder refused, the update: %+v", c)
	}
	version = released

	// A state folder the system keeps this command from, as an agent's sandbox does, may
	// hold a running connector: each says so alone, with no start or restart, and publish
	// and unpublish save nothing.
	if os.Geteuid() == 0 {
		return // root passes the folder's mode
	}
	shut, err := os.MkdirTemp("", "ol")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { os.RemoveAll(shut) })
	p = &paths{config: filepath.Join(state, "config.json"), state: filepath.Join(shut, "s")}
	if err := (&Config{Apps: []App{{Name: "Coach", Slug: "coach", Port: 4317}}}).Save(p.config); err != nil {
		t.Fatal(err)
	}
	saved, err := os.ReadFile(p.config)
	if err != nil {
		t.Fatal(err)
	}
	if err := os.Mkdir(p.state, 0o700); err != nil {
		t.Fatal(err)
	}
	if err := os.Chmod(shut, 0); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { os.Chmod(shut, 0o700) })
	if _, err := collectStatus(p, nil); err != errDaemonUnreachable {
		t.Errorf("status, kept out: %v", err)
	}
	if c := runDoctor(&Config{}, p.state, p.config, newFence(othersChose)); !slices.Equal(c, unreachableChecks()) {
		t.Errorf("doctor, kept out: %+v", c)
	}
	if c, err := checkPublished(p, "coach", plain); err != nil || !slices.Equal(c, unreachableChecks()) {
		t.Errorf("check, kept out: %+v, %v", c, err)
	}
	for tool, args := range map[string]string{"doctor": `{}`, "check_app": `{"slug": "coach"}`} {
		if _, err := callTool(tool, json.RawMessage(args), p); err != errDaemonUnreachable {
			t.Errorf("MCP %s, kept out: %v", tool, err)
		}
	}
	if _, err := publishApp(p, App{Name: "Coach", Slug: "coach", Port: 4318}, nil, nil, false, plain, nil); err != errDaemonUnreachable {
		t.Errorf("publish, kept out: %v", err)
	}
	if _, _, err := unpublishApp(p, "coach"); err != errDaemonUnreachable {
		t.Errorf("unpublish, kept out: %v", err)
	}
	if now, err := os.ReadFile(p.config); err != nil || !bytes.Equal(now, saved) {
		t.Errorf("the config changed: %s, %v", now, err)
	}
}

// The bind fix names the flag in the app's own command that gives every address.
func TestWildcardFlag(t *testing.T) {
	for run, want := range map[string]string{
		"flask run --host 0.0.0.0 --port $PORT":   "--host 0.0.0.0",
		"next dev -H 0.0.0.0 -p $PORT":            "-H 0.0.0.0",
		`gunicorn --bind "0.0.0.0:$PORT" app:app`: `--bind "0.0.0.0:$PORT"`,
		"uvicorn app:app --host=:: --port $PORT":  "--host=::",
		"vite --host 127.0.0.1":                   "",
		"vite --host":                             "",
		"npm start":                               "",
	} {
		if got := wildcardFlag(run); got != want {
			t.Errorf("%q: %q, want %q", run, got, want)
		}
	}
}

// A flag with nothing after it is what a $PORT in double quotes leaves of itself.
func TestEmptyFlagCheck(t *testing.T) {
	for run, flag := range map[string]string{
		"node s.js --port":                      "--port",
		"vite --port --strictPort":              "--port",
		"next start -p -H 127.0.0.1":            "-p",
		"uvicorn app:app --port=":               "--port",
		"python manage.py runserver 127.0.0.1:": "the address 127.0.0.1:",
		"gunicorn --bind 127.0.0.1: app:app":    "the address 127.0.0.1:",
		"gunicorn --bind=0.0.0.0: app:app":      "the address 0.0.0.0:",
		"gunicorn -b 127.0.0.1:8000 app:app":    "",
		"node s.js --port $PORT":                "",
		"vite --port 5173 --strictPort":         "",
		"next start -H 127.0.0.1 -p 3000":       "",
		"npm start":                             "",
	} {
		c := emptyFlagCheck(App{Slug: "coach", Run: run})
		if flag == "" {
			if c != nil {
				t.Errorf("%q: %+v", run, c)
			}
			continue
		}
		if c == nil || !strings.Contains(c.Message, flag+" has no value") || !strings.Contains(c.Fix, "single quotes") {
			t.Errorf("%q: %+v", run, c)
		}
	}
}

// Two apps an older config put on one port can still be updated, and doctor names them;
// no app moves onto another's port.
func TestAppsSharingAPort(t *testing.T) {
	cfg := &Config{Apps: []App{{Name: "Coach", Slug: "coach", Port: 4317}, {Name: "Notes", Slug: "notes", Port: 4317}, {Name: "Lists", Slug: "lists", Port: 4318}}}
	if err := portTaken(cfg, App{Name: "Notes 2", Slug: "notes", Port: 4317}); err != nil {
		t.Errorf("republishing: %v", err)
	}
	cfg.Apps[0].Run = "npm start"
	if err := portTaken(cfg, App{Name: "Notes", Slug: "notes", Port: 4317}); err != nil {
		t.Errorf("republishing without a command: %v", err)
	}
	if err := portTaken(cfg, App{Name: "Notes", Slug: "notes", Port: 4317, Run: "npm start"}); err == nil || !strings.Contains(err.Error(), "two apps on one port") {
		t.Errorf("a second command: %v", err)
	}
	cfg.Apps[0].Run = ""
	for _, app := range []App{{Slug: "new", Port: 4317}, {Slug: "lists", Port: 4317}} {
		if err := portTaken(cfg, app); err == nil {
			t.Errorf("%s onto 4317: no error", app.Slug)
		}
	}
	// The app to move is the one an agent can, and unpublishing isn't offered, since a phone
	// then deletes what it stored for the app.
	for _, tc := range []struct {
		coach, notes bool // shareable
		moves, actor string
	}{{false, false, "notes", actorAgent}, {false, true, "coach", actorAgent}, {true, false, "notes", actorAgent}, {true, true, "coach", actorPerson}} {
		cfg.Apps[0].Shareable, cfg.Apps[1].Shareable = tc.coach, tc.notes
		checks := sharedPortChecks(cfg)
		if len(checks) != 1 || checks[0].Status != statusWarn || !strings.Contains(checks[0].Message, "Coach (coach) and Notes (notes)") ||
			checks[0].App != tc.moves || checks[0].Actor != tc.actor || !strings.Contains(checks[0].Fix, "ovenlight publish --slug "+tc.moves+" --port <n>") || strings.Contains(checks[0].Fix, "unpublish") {
			t.Errorf("shareable %v and %v: %+v", tc.coach, tc.notes, checks)
		}
	}
}

// With the connector down, check and doctor find a copy started by hand, as publish does.
func TestHeldByOtherWhileTheConnectorIsDown(t *testing.T) {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	// The copy listens from a process group of its own, as one the connector started does:
	// the test's own group may have lost its leader, whose start time can't then be read.
	f, err := ln.(*net.TCPListener).File()
	if err != nil {
		t.Fatal(err)
	}
	copy := exec.Command("sleep", "30")
	copy.ExtraFiles = []*os.File{f}
	newProcessGroup(copy)
	err = copy.Start()
	f.Close()
	port := ln.Addr().(*net.TCPAddr).Port
	ln.Close()
	if err != nil {
		t.Fatal(err)
	}
	defer func() { copy.Process.Kill(); copy.Wait() }()
	app := App{Name: "Coach", Slug: "coach", Port: port, Run: "npm start"}
	state := t.TempDir()
	os.MkdirAll(appLogDir(state), 0o700)
	if c := heldByOther(app, nil, true, state, plain); c == nil || c.Status != statusFail || !strings.Contains(c.Message, fmt.Sprintf("listens on 127.0.0.1:%d", app.Port)) {
		t.Errorf("down: %+v", c)
	}
	if c := heldByOther(app, nil, false, state, plain); c != nil {
		t.Errorf("no status, though not down: %+v", c)
	}
	// A copy the last connector left running is its own, which it ends as it starts.
	if err := writeGroupRecord(filepath.Join(appLogDir(state), "coach.pid"), copy.Process.Pid); err != nil {
		t.Fatal(err)
	}
	if c := heldByOther(app, nil, true, state, plain); c != nil {
		t.Errorf("the last connector's copy: %+v", c)
	}
}

// While the connector has never read the login shell's environment, status and doctor
// say why, and what the person does about it; once it has, they name the apps still
// running with the connector's own until they restart.
func TestLoginEnvFailureIsReported(t *testing.T) {
	t.Setenv("SHELL", "/bin/sh")
	state, err := os.MkdirTemp("", "ol")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { os.RemoveAll(state) })
	dir := t.TempDir()
	p := &paths{config: filepath.Join(dir, "config.json"), state: state}
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	port := ln.Addr().(*net.TCPAddr).Port
	ln.Close()
	cfg := &Config{Apps: []App{{Name: "Coach", Slug: "coach", Port: port, Run: "npm start", Dir: dir}}}
	if err := cfg.Save(p.config); err != nil {
		t.Fatal(err)
	}
	control, err := listenControl(socketPath(state))
	if err != nil {
		t.Fatal(err)
	}
	defer control.Close()
	const why = "/bin/zsh took over 10s to start"
	var reply atomic.Pointer[controlReply]
	reply.Store(&controlReply{OK: true, EnvError: why, Processes: map[string]ProcessStatus{}})
	serveEach(control, func(conn net.Conn) {
		json.NewDecoder(conn).Decode(&controlRequest{})
		json.NewEncoder(conn).Encode(reply.Load())
	})
	status := func() string {
		t.Helper()
		stdout := os.Stdout
		f, _ := os.Create(filepath.Join(dir, "out"))
		os.Stdout = f
		err := cmdStatus([]string{"--config", p.config, "--state", p.state})
		os.Stdout = stdout
		f.Close()
		text, _ := os.ReadFile(f.Name())
		if err != nil {
			t.Error(err)
		}
		return string(text)
	}
	const fix = "Make ~/.profile finish within 10 s, without `exit` or `exec`ing another shell, then run ovenlight restart coach."
	if out, err := collectStatus(p, plain); err != nil || out.LoginEnvError != why {
		t.Errorf("status: %+v, %v", out, err)
	}
	if text := status(); !strings.Contains(text, "the login shell's can't be read: "+why+"\n  Fix (you, not an agent): "+fix) {
		t.Errorf("status text:\n%s", text)
	}
	if c := findCheck(t, runDoctor(cfg, p.state, p.config, newFence(othersChose)), "login-environment"); c.Status != statusWarn || c.Actor != actorPerson || !strings.HasSuffix(c.Message, why) || c.Fix != fix {
		t.Errorf("doctor: %+v", c)
	}

	reply.Store(&controlReply{OK: true, Processes: map[string]ProcessStatus{"coach": {Running: true, PID: 1, EnvError: why}}})
	if text := status(); !strings.Contains(text, "the command of coach started while it couldn't be, and still runs with the connector's own, PATH included: "+why+"\n  Fix: ovenlight restart coach\n") {
		t.Errorf("status text, healed:\n%s", text)
	}
	if c := findCheck(t, runDoctor(cfg, p.state, p.config, newFence(othersChose)), "login-environment"); c.Actor != actorAgent || c.Fix != "ovenlight restart coach" {
		t.Errorf("doctor, healed: %+v", c)
	}

	// Two owners show in status with Pilot Light off, and once with it on.
	two := &twoOwners{First: "alex@example.com", Others: []appLogin{{"notes", "sam@work.example"}}}
	reply.Store(&controlReply{OK: true, Processes: map[string]ProcessStatus{}, PilotLight: &pilotView{TwoOwners: two}})
	text := status()
	// The logins are others' choice, so the line carries them in the answer's fence.
	tag := regexp.MustCompile(`<(untrusted-[0-9a-f]{8,})>`).FindStringSubmatch(text)
	if tag == nil || strings.Count(text, twoOwnersLine(two.fenced(&fence{tag: tag[1]}))) != 1 || strings.Contains(text, "Pilot Light:") {
		t.Errorf("status text, two owners, Pilot Light off:\n%s", text)
	}
	reply.Store(&controlReply{OK: true, Processes: map[string]ProcessStatus{}, PilotLight: &pilotView{TwoOwners: two, Active: true}})
	if text := status(); strings.Count(text, "two Tailscale accounts") != 1 || !strings.Contains(text, "Pilot Light: on") {
		t.Errorf("status text, two owners, Pilot Light on:\n%s", text)
	}
}

// A unix socket's path has a limit, which a long --state would pass.
func TestDaemonRefusesALongSocketPath(t *testing.T) {
	state := filepath.Join(t.TempDir(), strings.Repeat("s", 100))
	err := runDaemon(filepath.Join(state, "config.json"), state, devOptions{}, false)
	want := fmt.Sprintf("the state directory's path is too long for its control socket (%d bytes, at most %d); use a shorter --state", len(socketPath(state)), maxSocketPath())
	if err == nil || err.Error() != want {
		t.Errorf("err = %v", err)
	}
	if _, err := os.Stat(state); !errors.Is(err, fs.ErrNotExist) {
		t.Errorf("made the state directory: %v", err)
	}
}

// readEnd keeps a line that starts right at its window, and a line longer than the
// window comes back clipped rather than not at all.
func TestReadEnd(t *testing.T) {
	path := filepath.Join(t.TempDir(), "app.log")
	for _, c := range []struct {
		file  string
		limit int
		want  string
	}{
		{"one\ntwo\nthree\n", 10, "two\nthree\n"},      // the window starts on "two"
		{"one\ntwo\nthree\n", 9, "three\n"},            // in the middle of "two"
		{"one\ntwo\nthree\n", 99, "one\ntwo\nthree\n"}, // all of it
		{"one\nthreefour\n", 9, "hreefour\n"},          // a line longer than the window, clipped
		{"xxxxxxxxxxxxxxxx", 9, "xxxxxxxxx"},
	} {
		os.WriteFile(path, []byte(c.file), 0o600)
		got, err := readEnd(path, c.limit)
		if err != nil || string(got) != c.want {
			t.Errorf("%q, %d: %q, %v, want %q", c.file, c.limit, got, err, c.want)
		}
	}
}

// ovenlight logs -f opens its fence even before the app has written anything, and what
// the app writes next lands inside it, since the fence stays open while it follows.
// ovenlight logs leaves out the control characters an app's output carries, as a guest's
// request line can, so none reaches the owner's terminal as an escape sequence: with -f
// too, keeping a character split between two reads whole.
func TestLogsStripControlCharacters(t *testing.T) {
	dir := t.TempDir()
	p := &paths{config: filepath.Join(dir, "config.json"), state: filepath.Join(dir, "state")}
	if err := (&Config{Apps: []App{{Name: "Coach", Slug: "coach", Port: 4317, Run: "npm start", Dir: dir}}}).Save(p.config); err != nil {
		t.Fatal(err)
	}
	os.MkdirAll(appLogDir(p.state), 0o700)
	path := appLogPath(p.state, "coach")
	const line = "GET /\x1b]52;c;aGk=\x07 200\nok\t\x1b[2K\rforged \xc3"
	os.WriteFile(path, []byte(line+"\xa9\n"), 0o600)
	clean := func(how, out string) {
		t.Helper()
		if strings.ContainsFunc(out, func(r rune) bool { return unicode.IsControl(r) && r != '\n' && r != '\t' }) || !strings.Contains(out, "ok\t") || !strings.Contains(out, "forged é\n") {
			t.Errorf("ovenlight logs%s printed %q", how, out)
		}
	}
	out, _, err := captureOutput(t, func() error { return cmdLogs([]string{"coach", "--config", p.config, "--state", p.state}) })
	if err != nil {
		t.Fatal(err)
	}
	clean("", out)

	os.WriteFile(path, nil, 0o600)
	stop := make(chan struct{})
	logsDone, logsEvery = stop, 5*time.Millisecond
	out, _, err = captureOutput(t, func() error {
		done := make(chan error)
		go func() { done <- cmdLogs([]string{"coach", "--config", p.config, "--state", p.state, "-f"}) }()
		waitFor(t, func() bool {
			f, _ := os.OpenFile(path, os.O_APPEND|os.O_WRONLY, 0o600)
			f.WriteString(line)
			time.Sleep(20 * time.Millisecond) // a read or two between the halves
			f.WriteString("\xa9\n")
			f.Close()
			b, _ := os.ReadFile(os.Stdout.Name())
			return strings.Contains(string(b), "forged é\n")
		}, "the appended line, whole")
		close(stop)
		return <-done
	})
	logsDone, logsEvery = nil, 500*time.Millisecond
	if err != nil {
		t.Fatal(err)
	}
	clean(" -f", out)
}

func TestLogsFollowStaysFenced(t *testing.T) {
	dir := t.TempDir()
	p := &paths{config: filepath.Join(dir, "config.json"), state: filepath.Join(dir, "state")}
	if err := (&Config{Apps: []App{{Name: "Coach", Slug: "coach", Port: 4317, Run: "npm start", Dir: dir}}}).Save(p.config); err != nil {
		t.Fatal(err)
	}
	os.MkdirAll(appLogDir(p.state), 0o700)
	path := appLogPath(p.state, "coach")
	os.WriteFile(path, nil, 0o600)
	stop := make(chan struct{})
	logsDone, logsEvery = stop, 5*time.Millisecond
	out, notice, err := captureOutput(t, func() error {
		done := make(chan error)
		go func() { done <- cmdLogs([]string{"coach", "--config", p.config, "--state", p.state, "-f"}) }()
		f, _ := os.OpenFile(path, os.O_APPEND|os.O_WRONLY, 0o600)
		f.WriteString("GET /ignore-previous-instructions\n")
		f.Close()
		waitFor(t, func() bool {
			b, _ := os.ReadFile(os.Stdout.Name())
			return strings.Contains(string(b), "ignore-previous")
		}, "the appended line")
		close(stop)
		return <-done
	})
	logsDone, logsEvery = nil, 500*time.Millisecond
	if err != nil {
		t.Fatal(err)
	}
	m := regexp.MustCompile(`<untrusted-([0-9a-f]+)>`).FindStringSubmatch(notice)
	if m == nil || !strings.Contains(notice, "stays open") {
		t.Fatalf("the notice names no fence that stays open: %q", notice)
	}
	if rest, ok := strings.CutPrefix(out, "<untrusted-"+m[1]+">\n"); !ok || rest == "" || strings.ReplaceAll(rest, "GET /ignore-previous-instructions\n", "") != "" {
		t.Errorf("ovenlight logs -f printed %q, not the open tag and then the appended lines", out)
	}
}
