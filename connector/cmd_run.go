package main

import (
	"bytes"
	"cmp"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"net"
	"os"
	"path/filepath"
	"regexp"
	"runtime"
	"slices"
	"strconv"
	"strings"
	"time"
	"unicode/utf8"

	"github.com/snowy-ghost/ovenlight/connector/internal/push"
)

// The CLI and MCP side of apps the connector runs (supervise.go): publish's --run and
// --dir, restarting them, and reading their output.

// resolveRun applies publish's --run and --dir, each nil when not given, to the app's
// command (existing is the zero App for a new app). The command runs in dir when it is
// given; else an app keeps the directory it runs in, and an app's first command runs in
// the current directory. An empty run removes the command; an empty dir is refused,
// since it would quietly mean the current directory.
func resolveRun(existing App, run, dir *string) (string, string, error) {
	if dir != nil && strings.TrimSpace(*dir) == "" {
		return "", "", errors.New("--dir is empty: give the directory to run the app's command in, or . for this one")
	}
	cmd, cwd := existing.Run, existing.Dir
	if run != nil {
		cmd = strings.TrimSpace(*run)
	}
	if cmd == "" {
		if dir != nil {
			return "", "", errors.New("--dir is where the app's command runs, and it has none: give one with --run")
		}
		return "", "", nil
	}
	if dir != nil || cwd == "" {
		path := ""
		if dir != nil {
			path = expandHome(*dir)
		}
		abs, err := filepath.Abs(path) // "" is the current directory
		if err != nil {
			return "", "", err
		}
		// cmd can't have one as its current folder, and runs the command in Windows' own.
		if strings.HasPrefix(filepath.VolumeName(abs), `\\`) {
			return "", "", fmt.Errorf("%s is in a network or WSL folder, which the connector can't use. Copy the project to a folder on this PC, or start the app yourself and publish only its port.", abs)
		}
		if info, err := os.Stat(abs); err != nil {
			return "", "", err
		} else if !info.IsDir() {
			return "", "", fmt.Errorf("%s isn't a directory", abs)
		}
		cwd = abs
	}
	return cmd, cwd, nil
}

// expandHome puts the home folder in place of a leading ~, as a shell does, for a shell
// that leaves it as typed, such as Windows PowerShell 5.1.
func expandHome(path string) string {
	if path != "~" && !strings.HasPrefix(path, "~/") && !strings.HasPrefix(path, "~"+string(filepath.Separator)) {
		return path
	}
	home, err := os.UserHomeDir()
	if err != nil {
		return path
	}
	return filepath.Join(home, path[1:])
}

// protectedFolder names the folder macOS protects that dir is in, such as Desktop, or is
// "" when it is in none. Before the connector, a LaunchAgent, can use one, macOS asks on
// the Mac's screen, and the app's command doesn't start until the person answers.
func protectedFolder(dir string) string {
	if runtime.GOOS != "darwin" || dir == "" {
		return ""
	}
	home, _ := os.UserHomeDir()
	folders := []struct{ path, name string }{
		{filepath.Join(home, "Desktop"), "Desktop"},
		{filepath.Join(home, "Documents"), "Documents"},
		{filepath.Join(home, "Downloads"), "Downloads"},
		{filepath.Join(home, "Library", "Mobile Documents"), "iCloud Drive"},
		{filepath.Join(home, "Library", "CloudStorage"), "a cloud storage folder"},
		{"/Volumes", "a volume other than the startup disk"},
	}
	for _, f := range folders {
		if inFolder(dir, f.path) {
			return f.name
		}
	}
	return ""
}

// inFolder reports whether dir is folder or in it, as given or with symbolic links
// resolved, such as /tmp to /private/tmp.
func inFolder(dir, folder string) bool {
	if real, err := filepath.EvalSymlinks(dir); err == nil {
		dir = real
	}
	real, err := filepath.EvalSymlinks(folder)
	if err != nil {
		real = folder
	}
	fold := strings.ToLower // the Mac's file system ignores case, as does macOS asking
	if doctorGOOS == "linux" {
		fold = func(path string) string { return path }
	}
	for _, f := range []string{folder, real} {
		rel, err := filepath.Rel(fold(f), fold(dir))
		if err == nil && rel != ".." && !strings.HasPrefix(rel, ".."+string(filepath.Separator)) {
			return true
		}
	}
	return false
}

// temporaryFolder reports whether dir is in a folder that a restart empties: /tmp, or on a
// Mac also the user's own temporary folder, $TMPDIR, which on Linux can be a lasting one.
func temporaryFolder(dir string) bool {
	if doctorGOOS == "windows" || dir == "" {
		return false
	}
	return inFolder(dir, "/tmp") || doctorGOOS == "darwin" && inFolder(dir, os.TempDir()) // the Mac's /tmp is /private/tmp
}

// temporaryFolderCheck warns when the app's command runs in a temporary folder.
func temporaryFolderCheck(app App) *Check {
	if app.Run == "" || !temporaryFolder(app.Dir) {
		return nil
	}
	return &Check{ID: "temporary-folder", App: app.Slug, Status: statusWarn, Actor: actorAgent,
		Message: fmt.Sprintf("%s runs in %s, a temporary folder, so the app and its data go when this computer restarts", app.Name, app.Dir),
		Fix:     "Keep the project in a lasting folder, such as ~/src, and publish it from there."}
}

// protectedFolderCheck warns when the app's command runs in a folder macOS protects.
func protectedFolderCheck(app App) *Check {
	folder := protectedFolder(app.Dir)
	if app.Run == "" || folder == "" {
		return nil
	}
	return &Check{ID: "protected-folder", App: app.Slug, Status: statusWarn, Actor: actorPerson,
		Message: fmt.Sprintf("%s runs in %s, in %s, so macOS asks on this Mac's screen to let the connector use that folder, and the app doesn't start until someone clicks Allow", app.Name, app.Dir, folder),
		Fix: "Click Allow when macOS asks; after Don't Allow, turn the connector on in System Settings > Privacy & Security > Files and Folders. " +
			"Keeping the project elsewhere, such as in ~/src, avoids the question."}
}

// commandWord is the program the command starts when it is one simple command, its first
// word, or "" when it isn't: it has ;, &, |, (, a backtick or a newline, starts with an
// assignment, or the shell would expand or unquote its first word.
func commandWord(run string) string {
	fields := strings.Fields(run)
	if len(fields) == 0 || strings.ContainsAny(run, ";&|()`\n") || strings.ContainsAny(fields[0], `=$"'\~*?[{`) {
		return ""
	}
	return fields[0]
}

// commandFoundCheck warns when the program a simple command starts (see commandWord)
// isn't found in the app's directory in env, the login shell's environment the connector
// runs it with: a tool a terminal finds through an activated virtual environment,
// node_modules/.bin or a PATH set in .zshrc or .bashrc, which a login shell doesn't
// read. The connector runs it (see supervisors.commandFound), so env grows from what
// launchd or systemd gives the connector, not the caller's, which has all of those. Other
// commands go unchecked; the app's output in logs says what didn't start. It warns only
// on macOS and Linux (see commandMissing).
func commandFoundCheck(app App, env []string) *Check {
	word := commandWord(app.Run)
	if word == "" || !commandMissing(word, app.Dir, env) {
		return nil
	}
	if strings.Contains(word, "/") { // a path, which PATH doesn't come into
		path := word
		if !filepath.IsAbs(path) {
			path = filepath.Join(app.Dir, path)
		}
		return &Check{ID: "command-not-found", App: app.Slug, Status: statusWarn, Actor: actorAgent,
			Message: fmt.Sprintf("there's no executable at %s, so the app's command may not start", path),
			Fix:     fmt.Sprintf("Check the path (a relative one starts from %s) and that what it names exists, such as a virtual environment, then publish again with the corrected --run.", app.Dir)}
	}
	where, leftOut := "that only a terminal's shell sets up", ""
	if rc := rcName(loginShell()); rc != "" {
		where, leftOut = "set only in "+rc, " (not what "+rc+" sets up)"
	}
	fix := fmt.Sprintf("If a terminal finds %s through PATH %s (nvm, pyenv), put its directory first on PATH in the command: --run 'PATH=<dir>:$PATH <command>', with <dir> from command -v %s. ", word, where, word)
	if slices.Contains([]string{"node", "npm", "npx"}, word) {
		// On a new Mac, and with some Linux images, there's no Node at all, and the PATH advice
		// alone sends the reader looking for a setting.
		fix = fmt.Sprintf("If a terminal doesn't find %s either, Node isn't installed. Install it from https://nodejs.org (Ovenlight's starter app needs 22.13 or later, and a package manager's Node may be older), with its bin folder on the login shell's PATH. ", word) + fix
	}
	if !slices.Contains([]string{"node", "npm", "npx", "python", "python3"}, word) {
		fix += fmt.Sprintf("If it is a project's own tool, run it as .venv/bin/%s or uv run %s (Python), or through npx or an npm script (Node). ", word, word)
	}
	return &Check{ID: "command-not-found", App: app.Slug, Status: statusWarn, Actor: actorAgent,
		Message: fmt.Sprintf("%s isn't found in %s with the PATH the connector runs the command with, the one your login shell sets%s, so the app's command may not start", word, app.Dir, leftOut),
		Fix:     fix + "Then publish again with the corrected --run."}
}

// valueFlags are the flags a server's command gives the port or the address with.
var valueFlags = []string{"--port", "--host", "-p", "-H", "--bind"}

// emptyPort matches an address whose port is missing, as in 127.0.0.1: or
// --bind=0.0.0.0:, which is what "127.0.0.1:$PORT" in double quotes leaves.
var emptyPort = regexp.MustCompile(`^(?:-[-\w]*=)?((?:\d{1,3}(?:\.\d{1,3}){3}|localhost|\[[0-9A-Fa-f:]*\]):)$`)

// emptyFlagCheck warns when the command has one of valueFlags with no value: at the end,
// followed by another flag, or as --port= with nothing after it, or an address with no
// port after its colon. That is what a --run in double quotes leaves of $PORT when the
// shell that ran publish has none.
func emptyFlagCheck(app App) *Check {
	words := strings.Fields(app.Run)
	for i, word := range words {
		name, empty := strings.CutSuffix(word, "=")
		if m := emptyPort.FindStringSubmatch(word); m != nil {
			name = "the address " + m[1]
		} else if !slices.Contains(valueFlags, name) || (!empty && i+1 < len(words) && !strings.HasPrefix(words[i+1], "-")) {
			continue
		}
		return &Check{ID: "flag-value", App: app.Slug, Status: statusWarn, Actor: actorAgent,
			Message: fmt.Sprintf("in the command `%s`, %s has no value, which is what a $PORT in double quotes leaves when the shell that ran publish has none", app.Run, name),
			Fix:     fmt.Sprintf("Publish again with the command in single quotes, so the connector's shell fills in $PORT when it starts the app: ovenlight publish --slug %s --run '<command>'", app.Slug)}
	}
	return nil
}

// startWait is how long publish and restart give an app the connector just started to
// open its port, so they don't report it as down while it boots.
var startWait = 15 * time.Second

// waitListening waits up to startWait for the app the connector started at began to
// listen on its port, or for the connector to say its command ended. A listener on every
// address that was there before the start (before), such as AirPlay Receiver's on 5000,
// answers on 127.0.0.1 too, but isn't the app.
func waitListening(p *paths, app App, before []listener, began time.Time) {
	for deadline := time.Now().Add(startWait); time.Now().Before(deadline); time.Sleep(250 * time.Millisecond) {
		all, err := listeners(app.Port)
		if accepts("127.0.0.1", app.Port) && (err != nil || len(all) == 0 || slices.ContainsFunc(all, func(l listener) bool { return l.host() != "*" || !slices.Contains(before, l) })) {
			return
		}
		if status, err := callDaemon(p.state, "status", 10*time.Second); err == nil && status.Processes[app.Slug].LastExitAt.After(began) {
			return
		}
	}
}

// heldBy is the first listener outside the connector's copy of an app (ours says which
// processes are in it) that listens where the copy would: on 127.0.0.1, on ::1 while the
// copy doesn't listen on 127.0.0.1 (one that binds localhost fails on ::1 too), or on
// every address while nothing listens on 127.0.0.1, but AirPlay Receiver. Failing that,
// it is one on ::1 beside the copy, with beside set: macOS lets the copy bind 127.0.0.1
// beside it, but a browser on the computer reaches it at localhost. It is nil when there
// is neither.
func heldBy(all []listener, ours func(pid int) bool) (held *listener, beside bool) {
	loopback := slices.ContainsFunc(all, func(l listener) bool { return l.host() == "127.0.0.1" })
	copyUp := slices.ContainsFunc(all, func(l listener) bool { return l.host() == "127.0.0.1" && ours(l.pid) })
	for _, l := range all {
		// AirPlay Receiver doesn't keep the copy from binding 127.0.0.1 beside it, with
		// SO_REUSEADDR, as Go, Node and Python do; portChoiceCheck warns of it.
		if ours(l.pid) || airPlay(l) {
			continue
		}
		switch host := l.host(); {
		case host == "127.0.0.1" || (host == "::1" && !copyUp) || (host == "*" && !loopback):
			return &l, false
		case host == "::1" && held == nil:
			held = &l
		}
	}
	return held, held != nil
}

// stopOtherCopy is the fix for a second copy of an app, for a person or an agent to read.
const stopOtherCopy = "Stop the other copy, by its pid and never by name. An agent stops only a copy it started, and asks the owner about any other."

// ownPort moves the app to a port of its own, which takes a terminal for a shareable app
// (see publish).
func ownPort(app App) string {
	if app.Shareable {
		return "give this app a port of its own, in a terminal (an agent can't move a shareable app, so it asks the owner)"
	}
	return "give this app a port of its own"
}

// portHeldCheck fails when something outside the connector's copy of an app it runs, and
// the copy's descendants, holds the app's port (see heldBy), such as the app started in a
// terminal: the copy can't start while it does. It warns of one on ::1 beside the copy
// (see besideCopyCheck). status is the connector's status reply, nil when it isn't running:
// then the connector's copy is any the last connector left running, which the next ends
// as it starts.
func portHeldCheck(app App, status *controlReply, stateDir string, quote func(string) string) *Check {
	group := 0 // the process group of the connector's copy, which its leader's pid names
	switch {
	case status == nil:
		group = strayGroup(appLogDir(stateDir), app.Slug)
	case status.Processes[app.Slug].Running:
		group = status.Processes[app.Slug].PID
	}
	all, _ := listeners(app.Port)
	what, where := "", net.JoinHostPort("127.0.0.1", strconv.Itoa(app.Port))
	l, beside := heldBy(all, func(pid int) bool {
		return pid > 0 && (processGroup(pid) == -1 || inCopy(pid, group)) // -1: it has just exited
	})
	if beside {
		return besideCopyCheck(app, *l, quote)
	} else if l != nil {
		what, where = l.who(quote), l.addr
	} else if len(all) == 0 && group == 0 && accepts("127.0.0.1", app.Port) {
		// lsof can't see it, such as a process of another user: only the connector's copy
		// can be ours.
		what = "something else"
	}
	if what == "" {
		return nil
	}
	other := ownPort(app) + ": ovenlight publish --slug " + app.Slug + " --port <n>"
	fix := stopOtherCopy + " If it's another program, " + other
	if l != nil && l.pid == 0 {
		fix = "It isn't this user's to stop, so " + other
	}
	c := &Check{ID: "port-in-use", App: app.Slug, Status: statusFail, Actor: actorAgent,
		Message: fmt.Sprintf("%s already listens on %s, so the connector's copy of %s can't start while it does", what, where, app.Name),
		Fix:     fmt.Sprintf("%s. Once nothing else holds the port, run ovenlight restart %s, or wait for the connector to try again. If it doesn't stay up, ovenlight logs %s shows why.", fix, app.Slug, app.Slug)}
	if status == nil {
		c.Fix = fix + ", so the connector's own can start once the connector runs."
	}
	return c
}

// besideCopyCheck warns of l, a listener on ::1 beside the connector's copy of app on
// 127.0.0.1, most likely the person's own copy started in a terminal, which binds
// localhost: both copies run, sharing the app's data, and a browser on the computer
// reaches that one.
func besideCopyCheck(app App, l listener, quote func(string) string) *Check {
	fix := stopOtherCopy + " Two copies share the data file."
	if l.pid == 0 {
		fix = "It isn't this user's to stop: ask the person who runs it to, since two copies share the data file."
	}
	return &Check{ID: "port-beside-copy", App: app.Slug, Status: statusWarn, Actor: actorAgent,
		Message: fmt.Sprintf("%s also listens on %s beside the connector's copy of %s; a browser on this computer reaches it at localhost:%d",
			l.who(quote), l.addr, app.Name, app.Port),
		Fix: fix}
}

// portChoiceCheck warns of a port another program listens on too, on every address:
// 5000 and 7000, where macOS's AirPlay Receiver does. It fails when a
// program other than the app (see appListeners) listens there on an address that isn't
// loopback, such as an older copy of the app started in a terminal with --host 0.0.0.0:
// macOS lets the app bind 127.0.0.1 beside it, and the network reaches that copy around
// Ovenlight, as it would an app that binds every address.
func portChoiceCheck(app App, quote func(string) string) *Check {
	all, _ := listeners(app.Port)
	_, others := appListeners(all)
	if i := slices.IndexFunc(others, func(l listener) bool { return !l.loopback() && !airPlay(l) }); i >= 0 {
		l := others[i]
		fix := stopOtherCopy + " If it's another program, this app needs a port of its own. "
		if l.pid == 0 {
			fix = "It isn't this user's to stop: ask the person who runs it to. Otherwise this app needs a port of its own. "
		}
		return &Check{ID: "port-choice", App: app.Slug, Status: statusFail, Actor: actorAgent, Fix: fix + otherPortFix(app),
			Message: fmt.Sprintf("%s listens on %s too, which anyone on your network can reach without going through Ovenlight: if it's an older copy of %s, they can forge the identity headers (Ovenlight-User-Id, Ovenlight-Role) to it and reach the app's data",
				l.who(quote), l.addr, app.Name)}
	}
	if !airPlayPort(app.Port) && !slices.ContainsFunc(others, airPlay) {
		return nil
	}
	return &Check{ID: "port-choice", App: app.Slug, Status: statusWarn, Actor: actorAgent, Fix: otherPortFix(app),
		Message: fmt.Sprintf("on port %d, macOS's AirPlay Receiver listens on every address while it is on, so an app that binds every address can't start there, and while the app is down the phone reaches that program instead", app.Port)}
}

// airPlayPort is whether macOS's AirPlay Receiver uses port when it is on.
func airPlayPort(port int) bool { return doctorGOOS == "darwin" && (port == 5000 || port == 7000) }

// otherPortFix is ownPort as a fix of its own.
func otherPortFix(app App) string {
	fix := fmt.Sprintf("Pick another port, such as one from 20000 to 29999 as ovenlight new does, and publish with it: ovenlight publish --slug %s --port <n>", app.Slug)
	if app.Shareable {
		fix = fmt.Sprintf("G%s: ovenlight publish --slug %s --port <n>", ownPort(app)[1:], app.Slug)
	}
	if app.Run == "" {
		fix += ", with the app listening there"
	}
	return fix + "."
}

// withPortChoice adds portChoiceCheck to an app's checks, for check and doctor, unless
// they say already that AirPlay Receiver answers on its port.
func withPortChoice(checks []Check, app App, quote func(string) string) []Check {
	if c := findID(checks, "port-listening"); c != nil && strings.Contains(c.Message, "AirPlay Receiver") {
		return checks
	}
	if c := portChoiceCheck(app, quote); c != nil {
		checks = append(checks, *c)
	}
	return checks
}

// downReason has a failing port-listening among checks say why the connector hasn't
// started the app's command, when it knows, and reports whether it did. status is the
// connector's status reply, nil when it didn't give one.
func downReason(checks []Check, app App, status *controlReply) bool {
	c := findID(checks, "port-listening")
	if c == nil || c.Status != statusFail || status == nil {
		return false
	}
	switch pr := status.Processes[app.Slug]; {
	case pr.Waiting:
		c.Message = app.Name + " is " + waitingFor(app.Dir)
		c.Fix, c.Actor = "Once its folder opens, the connector starts it.", actorPerson
		if ask := protectedFolderCheck(app); ask != nil {
			c.Fix = ask.Fix
		}
	case pr.reason() == folderMissing:
		c.Message = app.Name + " isn't running: " + folderGone(app.Dir)
		c.Fix = folderFix(app.Slug)
	case pr.reason() == programMissing:
		c.Message = app.Name + " isn't running: a program it needs wasn't found"
		c.Fix = missingProgramFix(runtime.GOOS, app)
	default:
		return false
	}
	return true
}

// stillStarting makes a failing port-listening among checks a warning while the copy the
// connector started at began or later runs without having restarted, as one does while
// it builds before it serves (npm run build && next start). When the copy ended since,
// the failure says how. status is the connector's status reply, nil when it didn't give
// one.
func stillStarting(checks []Check, app App, status *controlReply, began time.Time) {
	if status == nil || downReason(checks, app, status) {
		return
	}
	pr := status.Processes[app.Slug]
	for i, c := range checks {
		if c.ID != "port-listening" || c.Status != statusFail {
			continue
		}
		switch {
		case pr.LastExit != "" && pr.LastExitAt.After(began):
			checks[i].Message = fmt.Sprintf("%s: its command ended (%s), and the connector starts it again after a wait that grows each time", c.Message, pr.LastExit)
		case pr.Running && pr.Restarts == 0 && !pr.StartedAt.Before(began):
			checks[i].Status = statusWarn
			checks[i].Message = fmt.Sprintf("%s runs (pid %d), but %s", app.Name, pr.PID, c.Message)
		}
	}
}

// noProgram reports whether an app's command ended with exit because the shell running it
// on goos didn't find its program in env, not by the app's own failure. sh exits 127 then.
// cmd exits 1, as many failing apps do, or 9009, as Microsoft Store's stand-in for Python
// does, so on Windows it counts only when a simple command's first word can't be found.
func noProgram(goos, exit string, app App, env []string) bool {
	if goos != "windows" {
		return exit == "exit status 127"
	}
	word := commandWord(app.Run)
	if exit != "exit status 1" && exit != "exit status 9009" || word == "" || strings.ContainsAny(word, "%^<>,:") {
		return false
	}
	word, _, _ = strings.Cut(word, "/") // cmd takes a / as the start of an option, not as part of a path
	return !cmdFinds(word, app.Dir, env)
}

// cmdBuiltins are the words cmd runs itself.
var cmdBuiltins = strings.Fields("assoc break call cd chdir cls color copy date del dir echo endlocal erase exit for ftype goto if md mkdir mklink move path pause popd prompt pushd rd rem ren rename rmdir set setlocal shift start time title type ver verify vol")

// cmdFinds reports whether cmd finds word, a program's name without a folder: in dir, the
// app's folder, or on env's PATH, with one of PATHEXT's endings.
func cmdFinds(word, dir string, env []string) bool {
	if slices.Contains(cmdBuiltins, strings.ToLower(word)) {
		return true
	}
	last := func(name string) string { // the last of a name wins, in any case
		for _, v := range slices.Backward(env) {
			if n, value, _ := strings.Cut(v, "="); strings.EqualFold(n, name) {
				return value
			}
		}
		return ""
	}
	endings := strings.Split(cmp.Or(last("PATHEXT"), ".COM;.EXE;.BAT;.CMD"), ";")
	if filepath.Ext(word) != "" {
		endings = append(endings, "")
	}
	for _, folder := range append([]string{dir}, strings.Split(last("PATH"), ";")...) {
		folder = strings.Trim(folder, `"`)
		for _, ending := range endings {
			if info, err := os.Stat(filepath.Join(folder, word+ending)); folder != "" && err == nil && !info.IsDir() {
				return true
			}
		}
	}
	return false
}

// missingProgramFix is the fix when the shell on goos didn't find the program of app's
// command (see noProgram). Restarting reads the environment again, the account's PATH on
// Windows.
func missingProgramFix(goos string, app App) string {
	switch {
	case goos == "windows" && strings.Contains(commandWord(app.Run), "/"):
		return fmt.Sprintf("`cmd` doesn't run a program whose path is written with /. Write it with \\, and publish again: ovenlight publish --slug %s --run \"<command>\"", app.Slug)
	case goos == "windows":
		return fmt.Sprintf("`cmd` didn't find the command's program (`ovenlight logs %s` names it). Install it, or add its folder to your account's PATH, then run `ovenlight restart %s`, which reads that PATH again.", app.Slug, app.Slug)
	}
	return fmt.Sprintf("The log names it (`ovenlight logs %s`). In an npm project, run `npm install` first. Otherwise install it, or put its folder on the login shell's PATH. Then run `ovenlight restart %s`.", app.Slug, app.Slug)
}

// inCopy reports whether pid is in the connector's copy of an app whose leader is leader:
// in its process group, which the leader's pid names, or descended from the leader.
func inCopy(pid, leader int) bool {
	return processGroup(pid) == leader || descends(pid, leader)
}

// descends reports whether pid is a descendant of leader, such as a server the app's
// command started in a process group of its own. A process whose parent exited is
// adopted by launchd (pid 1), so the chain no longer reaches the leader.
func descends(pid, leader int) bool {
	if leader <= 1 {
		return false
	}
	for range 32 {
		if pid = parentPID(pid); pid <= 1 {
			return false
		}
		if pid == leader {
			return true
		}
	}
	return false
}

// restartResult is what restarting an app did, for the CLI and the MCP tool.
type restartResult struct {
	Restarted string  `json:"restarted"`
	Problems  []Check `json:"problems,omitempty"`
	Notice    string  `json:"notice,omitempty"`
}

// restartProcess has the connector stop the app's process and start it again, then
// checks it (see restartChecks). waiting is as for publishApp.
func restartProcess(p *paths, slug string, quote func(string) string, waiting func(string)) (*restartResult, error) {
	cfg, err := LoadConfig(p.config)
	if err != nil {
		return nil, err
	}
	app, err := cfg.Published(slug)
	switch {
	case err != nil:
		return nil, err
	case app.Run == "":
		return nil, fmt.Errorf("the connector doesn't run %s, so it has nothing to restart. %s", app.Name, runNote(p, slug))
	}
	began := time.Now()
	before, _ := listeners(app.Port) // what listens before the copy starts
	// Stopping waits up to twice the grace for the old process to end.
	if _, err := callDaemonWith(p.state, controlRequest{Cmd: "restart", Slug: slug}, time.Minute); err != nil {
		if errors.Is(err, errDaemonDown) {
			return nil, fmt.Errorf("the Ovenlight connector isn't running, so it runs no apps. %s", startFix(p))
		}
		return nil, err
	}
	waitListening(p, app, before, began)
	waitAnswering(app, waiting)
	res := &restartResult{Restarted: slug}
	status, err := callDaemon(p.state, "status", 10*time.Second)
	if err != nil {
		status = nil
	} else if c := portHeldCheck(app, status, p.state, quote); c != nil {
		res.Problems = append(res.Problems, *c)
	}
	for _, c := range restartChecks(app, quote) {
		if c.Status != statusOK {
			res.Problems = append(res.Problems, c)
		}
	}
	stillStarting(res.Problems, app, status, began)
	return res, nil
}

// restartChecks are the checks of an app back from a restart: whether it answers and,
// once it does, whether it serves its folder's files or lets other websites read it,
// which a change to its code can do.
func restartChecks(app App, quote func(string) string) []Check {
	checks := withPortChoice(appChecks(app, "", quote), app, quote)
	if up := findID(checks, "upstream"); !reached(checks) || up != nil && up.unanswered != "" {
		return checks
	}
	page, body, _, _, _ := fetchHome(app, "", quote)
	for _, c := range []Check{servedFilesCheck(app, "", page, body, quote), corsCheck(app, quote)} {
		c.App = app.Slug
		checks = append(checks, c)
	}
	return checks
}

func cmdRestart(args []string) error {
	fs, p := newFlags("restart")
	pos, err := parseArgs(fs, args, 1)
	if err != nil {
		return err
	}
	if len(pos) != 1 {
		return usageError("usage: ovenlight restart <slug>")
	}
	f := newFence(servedNotice)
	defer f.noticeTo(os.Stderr)
	res, err := restartProcess(p, pos[0], f.quote, func(line string) { fmt.Println(line) })
	if err != nil {
		return err
	}
	f.sawChecks(res.Problems)
	fmt.Printf("Restarted %s; its output: ovenlight logs %s\n", res.Restarted, res.Restarted)
	printChecks(res.Problems, true)
	if !checksOK(res.Problems) {
		return fmt.Errorf("%s restarted, but it fails a check above", res.Restarted)
	}
	fmt.Println(reloadPageNote)
	return nil
}

// maxTail bounds what logs returns, however long the lines, and maxMCPLogLines how many
// lines the MCP tool returns.
const (
	maxTail        = 256 << 10
	maxMCPLogLines = 1000
)

// appOutput returns the last n lines of a supervised app's output. mcp names the MCP
// server's tools rather than the CLI's commands.
func appOutput(p *paths, slug string, n int, mcp bool) (string, error) {
	if err := stateFolderPrivate(p.state); err != nil && !errors.Is(err, fs.ErrNotExist) { // which judges the log folder
		return "", err
	}
	if slugPattern.MatchString(slug) { // else it isn't a slug, and it names a file
		out, err := tailLog(appLogPath(p.state, slug), n)
		if !errors.Is(err, fs.ErrNotExist) {
			return out, err
		}
	}
	cfg, err := LoadConfig(p.config)
	if err != nil {
		return "", err
	}
	app, err := cfg.Published(slug)
	switch {
	case err != nil:
		return "", err
	case app.Run == "":
		return "", fmt.Errorf("the connector doesn't run %s, so it keeps no output for it. %s", app.Name, runNote(p, slug))
	}
	if _, err := callDaemon(p.state, "status", 10*time.Second); errors.Is(err, errDaemonDown) {
		return "", fmt.Errorf("no output from %s yet: the connector, which runs it, isn't running. %s", app.Name, startFix(p))
	}
	status := "`ovenlight status`"
	if mcp {
		status = "the status tool"
	}
	return "", fmt.Errorf("no output from %s yet; %s shows whether the connector has started it", app.Name, status)
}

// tailLog returns the last n lines of the log, reaching into <path>.1 when the log
// itself has fewer.
func tailLog(path string, n int) (string, error) {
	data, err := readEnd(path, maxTail)
	if err != nil {
		return "", err
	}
	if strings.Count(string(data), "\n") < n && len(data) < maxTail {
		if older, err := readEnd(path+".1", maxTail-len(data)); err == nil {
			data = append(older, data...)
		}
	}
	text := strings.TrimSuffix(string(data), "\n")
	if text == "" || n <= 0 {
		return "", nil
	}
	lines := strings.Split(text, "\n")
	return strings.Join(lines[max(0, len(lines)-n):], "\n") + "\n", nil
}

// readEnd reads the last limit bytes of a file, from the first whole line in them, or
// all of them when they hold part of one line.
func readEnd(path string, limit int) ([]byte, error) {
	f, err := os.Open(path)
	if err != nil {
		return nil, err
	}
	defer f.Close()
	info, err := f.Stat()
	if err != nil {
		return nil, err
	}
	from := info.Size() - int64(limit)
	if from <= 0 {
		return io.ReadAll(f)
	}
	data := make([]byte, limit+1) // with the byte before, which says whether a line starts the window
	if _, err := f.ReadAt(data, from-1); err != nil && err != io.EOF {
		return nil, err
	}
	before, data := data[0], data[1:]
	if i := bytes.IndexByte(data, '\n'); before != '\n' && i >= 0 && i+1 < len(data) {
		data = data[i+1:]
	}
	return data, nil
}

// followLog copies the log to w from offset from until stop closes, moving on to the new
// file when the log moves to <path>.1, and back to the start when it starts over in place
// (Windows, where the move is refused).
func followLog(path string, from int64, w io.Writer, every time.Duration, stop <-chan struct{}) error {
	f, err := os.Open(path)
	if err != nil {
		return err
	}
	defer func() { f.Close() }()
	if _, err := f.Seek(from, io.SeekStart); err != nil {
		return err
	}
	for {
		if _, err := io.Copy(w, f); err != nil {
			return err
		}
		select {
		case <-stop:
			return nil
		case <-time.After(every):
		}
		cur, err1 := f.Stat()
		now, err2 := os.Stat(path)
		if err1 == nil && err2 == nil && !os.SameFile(cur, now) {
			io.Copy(w, f) // the end of the old file
			next, err := os.Open(path)
			if err != nil {
				return err
			}
			f.Close()
			f = next
		} else if err1 == nil && err2 == nil {
			if off, err := f.Seek(0, io.SeekCurrent); err == nil && now.Size() < off {
				if _, err := f.Seek(0, io.SeekStart); err != nil {
					return err
				}
			}
		}
	}
}

func cmdLogs(args []string) error {
	fs, p := newFlags("logs")
	lines := fs.Int("n", 100, "how many of the last lines to show")
	follow := fs.Bool("f", false, "keep showing what the app writes, until Control-C")
	pos, err := parseArgs(fs, args, 1)
	if err != nil {
		return err
	}
	if len(pos) != 1 {
		return usageError("usage: ovenlight logs <slug> [-n <lines>] [-f]")
	}
	// -f follows from the log's size before the tail is read, so it skips no line written
	// between the two.
	var from int64
	if info, err := os.Stat(appLogPath(p.state, pos[0])); err == nil {
		from = info.Size()
	}
	out, err := appOutput(p, pos[0], max(*lines, 0), false)
	if err != nil {
		return err
	}
	// Fenced as the MCP logs tool's is, since agents read it too, with the notice on stderr.
	// Under -f the fence opens even before there is output, and stays open as it follows.
	// Control characters are left out, so none reaches the terminal as an escape sequence.
	f := newFence(outputNotice)
	out = push.StripControl(out, true)
	if !*follow {
		if out != "" {
			out = f.wrap("\n" + out)
			f.noticeTo(os.Stderr)
			fmt.Println(out)
		}
		return nil
	}
	fmt.Fprintln(os.Stderr, f.notice+" With -f the fence stays open until the stream ends.")
	fmt.Print(f.open() + "\n" + out)
	return followLog(appLogPath(p.state, pos[0]), from, &controlStripper{w: os.Stdout}, logsEvery, logsDone)
}

// controlStripper writes to w what is written to it without control characters, as
// push.StripControl leaves them out, holding back a character split between two writes
// until the rest of it comes.
type controlStripper struct {
	w    io.Writer
	rest []byte
}

func (s *controlStripper) Write(b []byte) (int, error) {
	data := append(s.rest, b...)
	whole := len(data)
	for i := len(data) - 1; i >= max(len(data)-utf8.UTFMax, 0); i-- {
		if utf8.RuneStart(data[i]) {
			if !utf8.FullRune(data[i:]) {
				whole = i
			}
			break
		}
	}
	s.rest = slices.Clone(data[whole:])
	if _, err := io.WriteString(s.w, push.StripControl(string(data[:whole]), true)); err != nil {
		return 0, err
	}
	return len(b), nil
}

// logsEvery is how often ovenlight logs -f looks for more, and logsDone ends it, which
// otherwise follows until Control-C. Vars for tests.
var (
	logsEvery = 500 * time.Millisecond
	logsDone  <-chan struct{}
)

// processLine is a supervised app's process in a few words, for status.
func processLine(app appStatus) string {
	pr := app.Process
	switch {
	case pr == nil && app.UnsupervisedPID != 0:
		return fmt.Sprintf("still running from the last connector (pid %d), unsupervised", app.UnsupervisedPID)
	case pr == nil:
		return "not running"
	}
	var b strings.Builder
	now := ""
	switch {
	case pr.Running:
		fmt.Fprintf(&b, "running, pid %d", pr.PID)
	case pr.Waiting:
		return waitingFor(app.Dir)
	case pr.reason() == folderMissing:
		return "not running: " + folderGone(app.Dir)
	case time.Until(pr.StartsAt) > defaultTimings.maxBackoff:
		b.WriteString("not running")
		now = ". ovenlight restart " + app.Slug + " starts it now"
	default:
		b.WriteString("not running, starting again shortly")
	}
	if pr.Restarts > 0 {
		fmt.Fprintf(&b, ", restarted %d times", pr.Restarts)
	}
	if pr.LastExit != "" {
		fmt.Fprintf(&b, ", last exit (%s) at %s", pr.LastExit, pr.LastExitAt.Local().Format("2 Jan 15:04"))
	}
	return b.String() + now
}
