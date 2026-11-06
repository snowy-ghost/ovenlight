package main

import (
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strings"
	"testing"
)

// TestInstallScriptsKeepAnotherInstallsService runs install.sh and uninstall.sh as a login
// whose service already runs a binary from another HOME. Both must refuse and change
// nothing, since the service name is one per login. When the service runs this HOME's own
// binary, both go ahead. launchctl, systemctl and uname are stubs printing their real formats.
func TestInstallScriptsKeepAnotherInstallsService(t *testing.T) {
	if _, err := exec.LookPath("bash"); err != nil || runtime.GOOS == "windows" {
		t.Skip("needs bash, and a Mac or Linux")
	}
	for _, system := range []string{"Darwin", "Linux"} {
		for _, script := range []string{"install.sh", "uninstall.sh"} {
			for _, foreign := range []bool{true, false} {
				name := system + "/" + script + "/own"
				if foreign {
					name = system + "/" + script + "/foreign"
				}
				t.Run(name, func(t *testing.T) { testServiceOwner(t, system, script, foreign) })
			}
		}
	}
}

func testServiceOwner(t *testing.T, system, script string, foreign bool) {
	dir := t.TempDir()
	home := filepath.Join(dir, "home")
	release := filepath.Join(dir, "release")
	stubs := filepath.Join(dir, "stubs")
	calls := filepath.Join(dir, "calls")
	for _, d := range []string{home, release, stubs, filepath.Join(release, "launchd"), filepath.Join(release, "systemd")} {
		if err := os.MkdirAll(d, 0o755); err != nil {
			t.Fatal(err)
		}
	}
	copyFile(t, script, filepath.Join(release, script))
	copyFile(t, "launchd/com.snowyghost.ovenlight.connector.plist", filepath.Join(release, "launchd/com.snowyghost.ovenlight.connector.plist"))
	copyFile(t, "systemd/ovenlight.service", filepath.Join(release, "systemd/ovenlight.service"))
	writeExec(t, filepath.Join(release, "ovenlight"), "#!/bin/sh\nexit 0\n") // the release's binary

	support := filepath.Join(home, "Library/Application Support/ovenlight")
	if system == "Linux" {
		support = filepath.Join(home, ".local/state/ovenlight")
	}
	own := filepath.Join(support, "bin/ovenlight")
	running := own
	if foreign {
		running = "/Users/someone else/Library/Application Support/ovenlight/bin/ovenlight"
		if system == "Linux" {
			running = "/home/someone/.local/state/ovenlight/bin/ovenlight"
		}
	}
	// An installed binary and a sentinel, which a refused uninstall must leave.
	writeExec(t, own, "#!/bin/sh\nexit 0\n")

	log := `echo "$(basename "$0") $*" >> ` + sq(calls) + "\n"
	writeExec(t, filepath.Join(stubs, "uname"), "#!/bin/sh\necho "+system+"\n")
	writeExec(t, filepath.Join(stubs, "launchctl"), "#!/bin/sh\n"+log+`case "$1" in
print) printf '%s = {\n\tactive count = 1\n\tpath = /x.plist\n\ttype = LaunchAgent\n\tstate = running\n\n\tprogram = %s\n\targuments = {\n\t\t%s\n\t}\n' "$2" `+sq(running)+" "+sq(running)+` ;;
esac
exit 0
`)
	writeExec(t, filepath.Join(stubs, "systemctl"), "#!/bin/sh\n"+log+`case "$*" in
"--user show-environment") echo "HOME=`+home+`" ;;
"--user show -p ExecStart --value ovenlight") echo "{ path=`+running+` ; argv[]=`+running+` run --service ; ignore_errors=no ; start_time=[n/a] ; stop_time=[n/a] ; pid=0 ; code=(null) ; status=0/0 }" ;;
esac
exit 0
`)
	writeExec(t, filepath.Join(stubs, "loginctl"), "#!/bin/sh\necho yes\n")
	writeExec(t, filepath.Join(stubs, "plutil"), "#!/bin/sh\nexit 0\n")
	writeExec(t, filepath.Join(stubs, "xattr"), "#!/bin/sh\nexit 0\n")

	cmd := exec.Command("bash", filepath.Join(release, script))
	cmd.Env = []string{"HOME=" + home, "PATH=" + stubs + ":/usr/bin:/bin", "LANG=C"}
	out, err := cmd.CombinedOutput()
	got, _ := os.ReadFile(calls)
	changes := []string{"bootout", "bootstrap", "kickstart", "restart", "enable", "disable", "daemon-reload"}

	if !foreign {
		if err != nil {
			t.Fatalf("%s refused its own install's service: %v\n%s", script, err, out)
		}
		if !containsAny(string(got), changes) {
			t.Fatalf("%s didn't change the service:\ncalls:\n%s\noutput:\n%s", script, got, out)
		}
		return
	}
	if err == nil {
		t.Fatalf("%s went ahead though the service runs %s:\n%s", script, running, out)
	}
	if !strings.Contains(string(out), running) || !strings.Contains(string(out), "changed nothing") {
		t.Errorf("%s's refusal doesn't name %s and say it changed nothing:\n%s", script, running, out)
	}
	for _, line := range strings.Split(strings.TrimSpace(string(got)), "\n") {
		if containsAny(line, changes) {
			t.Errorf("%s changed the service anyway: %s", script, line)
		}
	}
	if b, err := os.ReadFile(own); err != nil || string(b) != "#!/bin/sh\nexit 0\n" {
		t.Errorf("%s touched %s: %v", script, own, err)
	}
	if script == "install.sh" {
		for _, p := range []string{filepath.Join(home, "Library/LaunchAgents"), filepath.Join(home, ".config/systemd"), filepath.Join(home, ".local/bin")} {
			if _, err := os.Stat(p); err == nil {
				t.Errorf("install.sh created %s", p)
			}
		}
	}
}

func containsAny(s string, words []string) bool {
	for _, w := range words {
		if strings.Contains(s, " "+w) {
			return true
		}
	}
	return false
}

func copyFile(t *testing.T, from, to string) {
	t.Helper()
	b, err := os.ReadFile(from)
	if err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(to, b, 0o755); err != nil {
		t.Fatal(err)
	}
}

func writeExec(t *testing.T, path, body string) {
	t.Helper()
	if err := os.MkdirAll(filepath.Dir(path), 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(path, []byte(body), 0o755); err != nil {
		t.Fatal(err)
	}
}

// sq quotes s for sh.
func sq(s string) string { return "'" + strings.ReplaceAll(s, "'", `'\''`) + "'" }
