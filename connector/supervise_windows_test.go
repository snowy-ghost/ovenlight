package main

import (
	"errors"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"slices"
	"strconv"
	"strings"
	"testing"
	"time"
	"unsafe"

	"golang.org/x/sys/windows"
)

// A command written for sh gets the app's port and host from cmd too.
func TestShellCommandVars(t *testing.T) {
	cmd := shellCommand("echo $PORT ${PORT} $HOST:${HOST} $PORTS %PORT%")
	cmd.Env = append(os.Environ(), "PORT=4317", "HOST=127.0.0.1")
	out, err := cmd.Output()
	if err != nil {
		t.Fatal(err)
	}
	if got, want := strings.TrimSpace(string(out)), "4317 4317 127.0.0.1:127.0.0.1 $PORTS 4317"; got != want {
		t.Errorf("got %q, want %q", got, want)
	}
}

// cmd runs an app's command with delayed expansion off, whatever the registry says, so a
// ! stays as typed.
func TestShellCommandKeepsExclamationMarks(t *testing.T) {
	cmd := shellCommand(`echo "!OVENLIGHT_X!" !OVENLIGHT_X!`)
	if want := `/d /v:off /s /c "echo "!OVENLIGHT_X!" !OVENLIGHT_X!"`; cmd.SysProcAttr.CmdLine != want {
		t.Errorf("command line %s, want %s", cmd.SysProcAttr.CmdLine, want)
	}
	cmd.Env = append(os.Environ(), "OVENLIGHT_X=expanded")
	out, err := cmd.Output()
	if got, want := strings.TrimSpace(string(out)), `"!OVENLIGHT_X!" !OVENLIGHT_X!`; err != nil || got != want {
		t.Errorf("got %q, %v; want %q", got, err, want)
	}
}

// The account's variables are read again over the connector's own, as they are now.
func TestLoginEnvRereadsTheAccount(t *testing.T) {
	env, err := loginEnv([]string{`PATH=C:\stale`, "TS_AUTHKEY=x", "ts_authkey=y", "OWN=1"})
	if err != nil {
		t.Fatal(err)
	}
	path := ""
	for _, v := range env {
		if name, value, _ := strings.Cut(v, "="); strings.EqualFold(name, "PATH") {
			path = value // the last of a name wins
		}
	}
	if path == "" || path == `C:\stale` || !slices.Contains(env, "OWN=1") || slices.ContainsFunc(env, func(v string) bool { return strings.HasPrefix(strings.ToUpper(v), "TS_AUTHKEY=") }) {
		t.Errorf("PATH %q in %q", path, env)
	}
}

// cmd can't run a command in a network folder, so publish refuses one before it looks for it.
func TestResolveRunRefusesANetworkFolder(t *testing.T) {
	run := "npm start"
	for _, dir := range []string{`\\wsl.localhost\Ubuntu\home\sam\coach`, `//nas/apps/coach`} {
		if _, _, err := resolveRun(App{}, &run, &dir); err == nil || !strings.Contains(err.Error(), "is in a network or WSL folder, which the connector can't use") {
			t.Errorf("%s: %v", dir, err)
		}
	}
}

// cmd ends a command whose program it can't find with an exit status that a failing app
// gives too, and the connector tells the two apart.
func TestMissingProgramOnWindows(t *testing.T) {
	env, _ := loginEnv(os.Environ())
	for run, want := range map[string]bool{"ovenlight-no-such-program serve": true, "ovenlight/no-such-program serve": true, "findstr nothing NUL": false} {
		cmd := shellCommand(run)
		cmd.Env = env
		err := cmd.Run()
		if err == nil {
			t.Fatalf("%s: it ended well", run)
		}
		if got := noProgram(runtime.GOOS, err.Error(), App{Run: run, Dir: t.TempDir()}, env); got != want {
			t.Errorf("%s (%v): %v", run, err, got)
		}
	}
}

// Publish's look for a command's program starts nothing here: /bin/sh would be \bin\sh at
// the root of a drive. The drive is the test's own, a letter for its temporary folder.
func TestCommandFoundStartsNothing(t *testing.T) {
	root := t.TempDir()
	used, err := windows.GetLogicalDrives()
	if err != nil {
		t.Fatal(err)
	}
	letter := byte('Z')
	for ; used&(1<<(letter-'A')) != 0; letter-- {
		if letter == 'D' {
			t.Skip("no drive letter is free")
		}
	}
	drive := string(letter) + ":"
	name, target := windows.StringToUTF16Ptr(drive), windows.StringToUTF16Ptr(root)
	if err := windows.DefineDosDevice(windows.DDD_NO_BROADCAST_SYSTEM, name, target); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() {
		if err := windows.DefineDosDevice(windows.DDD_REMOVE_DEFINITION|windows.DDD_EXACT_MATCH_ON_REMOVE|windows.DDD_NO_BROADCAST_SYSTEM, name, target); err != nil {
			t.Error(err)
		}
	})
	t.Chdir(drive + `\`)
	if err := os.Mkdir(`\bin`, 0o700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(`\bin\sh.cmd`, []byte("@echo ran>\"%~dp0ran\"\r\n"), 0o700); err != nil {
		t.Fatal(err)
	}
	ran := filepath.Join(root, "bin", "ran")
	sh := exec.Command("/bin/sh")
	sh.Dir = drive + `\`
	if err := sh.Run(); err != nil {
		t.Fatal(err)
	}
	if err := os.Remove(ran); err != nil {
		t.Fatalf("/bin/sh didn't start the test's own sh.cmd, so this test shows nothing: %v", err)
	}
	s := newSupervisors(t.TempDir())
	s.readEnv()
	if c := s.commandFound(App{Slug: "coach", Run: "not-here", Dir: drive + `\`}); c != nil {
		t.Errorf("%+v", c)
	}
	if _, err := os.Stat(ran); !os.IsNotExist(err) {
		t.Errorf(`the look for the command's program started \bin\sh.cmd (%v)`, err)
	}
}

// A group is the command's process and what it started, and ending it ends them all.
func TestProcessTree(t *testing.T) {
	cmd := shellCommand("ping -n 60 127.0.0.1 >NUL")
	newProcessGroup(cmd)
	if err := cmd.Start(); err != nil {
		t.Fatal(err)
	}
	pgid := cmd.Process.Pid
	holdGroup(pgid)
	defer signalGroup(pgid, true)
	var members []int
	for range 50 { // until cmd has started ping
		if members = groupMembers(pgid); len(members) >= 2 {
			break
		}
		time.Sleep(100 * time.Millisecond)
	}
	if len(members) < 2 || members[0] != pgid || parentPID(members[1]) != pgid {
		t.Fatalf("members %v", members)
	}
	if processGroup(pgid) != pgid || processGroup(-5) != -1 {
		t.Errorf("processGroup %d", processGroup(pgid))
	}
	if !slices.Contains(groupMembers(os.Getpid()), pgid) {
		t.Errorf("the test's own group should hold the command it started")
	}
	signalGroup(pgid, false)
	cmd.Wait()
	for range 50 {
		if !groupAlive(pgid) {
			break
		}
		time.Sleep(100 * time.Millisecond)
	}
	if groupAlive(pgid) {
		t.Errorf("still running: %v", groupMembers(pgid))
	}
	if _, err := processStart(members[1]); err == nil {
		t.Errorf("ping %d outlived its group", members[1])
	}
	if _, ok := held.Load(pgid); ok {
		t.Error("the group's first process is still held once the group is gone")
	}
}

// An elevated connector, as Task Scheduler runs it, starts its apps with a standard token,
// which the connector doesn't take for a sandbox's.
func TestStandardToken(t *testing.T) {
	if os.Getenv("OVENLIGHT_TEST_TOKEN") == "1" {
		fmt.Printf("%s, sandbox %q\n", describeToken(windows.GetCurrentProcessToken()), ownSandbox())
		return
	}
	if !windows.GetCurrentProcessToken().IsElevated() {
		t.Skip("run the test elevated, as Task Scheduler runs the connector")
	}
	exe, err := os.Executable()
	if err != nil {
		t.Fatal(err)
	}
	cmd := shellCommand(`"` + exe + `" -test.run=TestStandardToken$`)
	cmd.Env = append(os.Environ(), "OVENLIGHT_TEST_TOKEN=1")
	out, err := cmd.CombinedOutput()
	if want := `elevated false, Administrators deny-only, integrity S-1-16-8192, sandbox ""`; err != nil || !strings.Contains(string(out), want) {
		t.Errorf("the app's token: %s (%v), want %s", out, err, want)
	}
}

func describeToken(token windows.Token) string {
	admins := "absent"
	if groups, err := token.GetTokenGroups(); err == nil {
		for _, g := range groups.AllGroups() {
			if g.Sid.IsWellKnown(windows.WinBuiltinAdministratorsSid) {
				admins = "enabled"
				if g.Attributes&windows.SE_GROUP_USE_FOR_DENY_ONLY != 0 {
					admins = "deny-only"
				}
			}
		}
	}
	integrity := "unknown"
	buf := make([]byte, 64)
	var n uint32
	if windows.GetTokenInformation(token, windows.TokenIntegrityLevel, &buf[0], uint32(len(buf)), &n) == nil {
		integrity = (*windows.Tokenmandatorylabel)(unsafe.Pointer(&buf[0])).Label.Sid.String()
	}
	return fmt.Sprintf("elevated %v, Administrators %s, integrity %s", token.IsElevated(), admins, integrity)
}

// Under a console host, as a work, school or domain account's task starts it, the
// connector ends once the host does, as it does when Task Scheduler stops the task.
func TestStopWithConsoleHost(t *testing.T) {
	if dir := os.Getenv("OVENLIGHT_TEST_CONSOLE_HOST"); dir != "" {
		stopWithConsoleHost()
		os.WriteFile(filepath.Join(dir, "watching"), []byte(strconv.Itoa(os.Getpid())), 0o600)
		time.Sleep(time.Minute)
		return
	}
	stopWithConsoleHost() // the test's parent is no console host, so this goes on
	exe, err := os.Executable()
	if err != nil {
		t.Fatal(err)
	}
	dir := t.TempDir()
	t.Setenv("OVENLIGHT_TEST_CONSOLE_HOST", dir)
	// Started as Task Scheduler starts it, with no standard handles: a headless console
	// host reads its standard input as its terminal's, so with NUL, which exec.Command
	// would give it, it ends at once.
	line, err := windows.UTF16PtrFromString(fmt.Sprintf(`"%s" --headless "%s" -test.run=TestStopWithConsoleHost$`,
		filepath.Join(os.Getenv("SystemRoot"), "System32", "conhost.exe"), exe))
	if err != nil {
		t.Fatal(err)
	}
	si := windows.StartupInfo{Cb: uint32(unsafe.Sizeof(windows.StartupInfo{}))}
	var host windows.ProcessInformation
	if err := windows.CreateProcess(nil, line, nil, nil, false, 0, nil, nil, &si, &host); err != nil {
		t.Fatal(err)
	}
	defer windows.CloseHandle(host.Thread)
	defer windows.CloseHandle(host.Process)
	defer windows.TerminateProcess(host.Process, 1)
	var pid int
	for range 100 {
		// The file can be there before the pid is in it.
		if b, err := os.ReadFile(filepath.Join(dir, "watching")); err == nil {
			if pid, err = strconv.Atoi(string(b)); err == nil {
				break
			}
		}
		time.Sleep(100 * time.Millisecond)
	}
	connector, err := windows.OpenProcess(windows.SYNCHRONIZE|windows.PROCESS_TERMINATE, false, uint32(pid))
	if err != nil {
		t.Fatalf("the connector never started under the console host (pid %d): %v", pid, err)
	}
	defer windows.CloseHandle(connector)
	defer windows.TerminateProcess(connector, 1)
	windows.TerminateProcess(host.Process, 1)
	if ev, _ := windows.WaitForSingleObject(connector, 5000); ev != windows.WAIT_OBJECT_0 {
		t.Error("the connector kept running once its console host ended")
	}
}

// recordFolder follows a junction in the middle of the path, at the folder's own name, or
// a symbolic link there, and opens the folder it leads to.
func TestRecordFolderFollowsJunctionsAndLinks(t *testing.T) {
	target := t.TempDir()
	state := filepath.Join(target, "state")
	if err := os.Mkdir(state, 0o700); err != nil {
		t.Fatal(err)
	}
	t.Run("a junction in the middle", func(t *testing.T) {
		above := filepath.Join(t.TempDir(), "above")
		if err := plantLink(target, above); err != nil {
			t.Fatal(err)
		}
		opensAs(t, filepath.Join(above, "state"), state)
	})
	t.Run("a junction at the folder", func(t *testing.T) {
		at := filepath.Join(t.TempDir(), "state")
		if err := plantLink(state, at); err != nil {
			t.Fatal(err)
		}
		opensAs(t, at, state)
	})
	t.Run("a symbolic link at the folder", func(t *testing.T) {
		link := filepath.Join(t.TempDir(), "state")
		if err := os.Symlink(state, link); errors.Is(err, windows.ERROR_PRIVILEGE_NOT_HELD) {
			t.Skipf("making a symbolic link: %v", err)
		} else if err != nil {
			t.Fatal(err)
		}
		opensAs(t, link, state)
	})
}

// opensAs checks that recordFolder opens dir as the folder want.
func opensAs(t *testing.T, dir, want string) {
	t.Helper()
	root, err := recordFolder(dir)
	if err != nil {
		t.Fatal(err)
	}
	defer root.Close()
	got, err := root.Stat(".")
	wanted, wantErr := os.Stat(want)
	if err != nil || wantErr != nil || !os.SameFile(got, wanted) {
		t.Errorf("opened another folder (%v, %v)", err, wantErr)
	}
}

// A file where the folder should be is refused, named as given.
func TestRecordFolderRefusesAFile(t *testing.T) {
	dir := filepath.Join(t.TempDir(), "state")
	if err := os.WriteFile(dir, nil, 0o600); err != nil {
		t.Fatal(err)
	}
	root, err := recordFolder(dir)
	if want := dir + " is there but isn't a folder"; err == nil || err.Error() != want {
		t.Errorf("err = %v, want %s", err, want)
	}
	if root != nil {
		root.Close()
	}
}

// A folder others can write into, reached through a junction, is refused as CheckFolderOf
// refuses it, named as given.
func TestRecordFolderJudgesTheFolderAJunctionLeadsTo(t *testing.T) {
	target := t.TempDir()
	state := filepath.Join(target, "state")
	if err := os.Mkdir(state, 0o700); err != nil {
		t.Fatal(err)
	}
	openToOthers(t, state)
	above := filepath.Join(t.TempDir(), "above")
	if err := plantLink(target, above); err != nil {
		t.Fatal(err)
	}
	dir := filepath.Join(above, "state")
	root, err := recordFolder(dir)
	if want := dir + " is a folder Everyone can write into"; err == nil || err.Error() != want {
		t.Errorf("err = %v, want %s", err, want)
	}
	if root != nil {
		root.Close()
	}
}
