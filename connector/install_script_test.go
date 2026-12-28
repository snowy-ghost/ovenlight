package main

import (
	"crypto/sha256"
	"errors"
	"fmt"
	"io/fs"
	"os"
	"os/exec"
	"os/user"
	"path/filepath"
	"regexp"
	"runtime"
	"slices"
	"strings"
	"testing"
	"time"
)

// TestInstallScriptsKeepAnotherInstallsService runs install.sh and uninstall.sh as a login
// whose service already runs a binary from another HOME (or, on Linux, another
// XDG_STATE_HOME). Both must refuse, change nothing and print the uninstall that works,
// which then goes ahead, since the service name is one per login. From another HOME it
// removes that home's link and, with --purge, the config the service names, not this
// home's. A service running a binary from where no install puts it is refused too, naming
// its definition to remove. When the service runs this HOME's own binary, or none is
// loaded, both go ahead, and --purge deletes the config folder the service runs with.
// With this login's XDG folders set, the uninstall printed for another HOME empties them
// on Linux, and both scripts print the same one.
// launchctl, systemctl and uname are stubs printing their real formats, and the installed
// binary a stub too, each logging its calls. HOME has a space in it.
func TestInstallScriptsKeepAnotherInstallsService(t *testing.T) {
	if _, err := exec.LookPath("bash"); err != nil || runtime.GOOS == "windows" {
		t.Skip("needs bash, and a Mac or Linux")
	}
	for _, system := range []string{"Darwin", "Linux"} {
		for _, script := range []string{"install.sh", "uninstall.sh"} {
			for _, service := range []string{"foreign", "foreign-xdg", "foreign-state", "elsewhere", "own", "own-link", "none"} {
				if service == "foreign-state" && system != "Linux" {
					continue
				}
				t.Run(system+"/"+script+"/"+service, func(t *testing.T) { testServiceOwner(t, system, script, service) })
			}
		}
	}
}

func testServiceOwner(t *testing.T, system, script, service string) {
	dir := t.TempDir()
	home := filepath.Join(dir, "a home")
	release := filepath.Join(dir, "release")
	stubs := filepath.Join(dir, "stubs")
	calls := filepath.Join(dir, "calls")
	for _, d := range []string{home, release, stubs, filepath.Join(release, "launchd"), filepath.Join(release, "systemd")} {
		if err := os.MkdirAll(d, 0o755); err != nil {
			t.Fatal(err)
		}
	}
	copyFile(t, "install.sh", filepath.Join(release, "install.sh"))
	copyFile(t, "uninstall.sh", filepath.Join(release, "uninstall.sh"))
	copyFile(t, "launchd/com.snowyghost.ovenlight.connector.plist", filepath.Join(release, "launchd/com.snowyghost.ovenlight.connector.plist"))
	copyFile(t, "systemd/ovenlight.service", filepath.Join(release, "systemd/ovenlight.service"))
	writeExec(t, filepath.Join(release, "ovenlight"), "#!/bin/sh\n[ \"$1\" = version ] && echo 1.2.3\nexit 0\n") // the release's binary

	installed := func(home string) string {
		if system == "Linux" {
			return filepath.Join(home, ".local/state/ovenlight/bin/ovenlight")
		}
		return filepath.Join(home, "Library/Application Support/ovenlight/bin/ovenlight")
	}
	own, running := installed(home), ""
	switch service {
	case "own":
		running = own
	case "own-link": // this install's binary, named through a link to this home
		running = installed(filepath.Join(dir, "home link"))
		if err := os.Symlink(home, filepath.Join(dir, "home link")); err != nil {
			t.Fatal(err)
		}
	case "foreign", "foreign-xdg":
		running = installed(filepath.Join(dir, "other home"))
	case "foreign-state":
		running = filepath.Join(dir, "other state", "ovenlight/bin/ovenlight")
	case "elsewhere":
		running = filepath.Join(dir, "opt/other/ovenlight")
	}
	foreign := service != "own" && service != "own-link" && service != "none"
	// Each home's config, the config folder the Linux unit names, and the other home's link
	// to its binary.
	mine, theirs := filepath.Join(home, ".config/ovenlight"), filepath.Join(dir, "other home", ".config/ovenlight")
	unitConfig := map[string]string{"own": filepath.Join(dir, "cfg/ovenlight"), "foreign": theirs, "foreign-xdg": theirs,
		"foreign-state": filepath.Join(dir, "other config/ovenlight"), "elsewhere": filepath.Join(dir, "opt/cfg/ovenlight")}[service]
	theirLink := filepath.Join(dir, "other home", ".local/bin/ovenlight")
	for _, d := range []string{mine, theirs, unitConfig, filepath.Dir(theirLink)} {
		if err := os.MkdirAll(d, 0o755); d != "" && err != nil {
			t.Fatal(err)
		}
	}
	otherHome := service == "foreign" || service == "foreign-xdg"
	if otherHome {
		if err := os.Symlink(running, theirLink); err != nil {
			t.Fatal(err)
		}
	}
	// This home's link: the earlier install's for own-link, spelled through the home link as
	// its service is, and another binary's for own, which neither script touches.
	myLink := filepath.Join(home, ".local/bin/ovenlight")
	linkTo := map[string]string{"own-link": running, "own": filepath.Join(dir, "opt/other/ovenlight")}[service]
	if linkTo != "" {
		if err := os.MkdirAll(filepath.Dir(myLink), 0o755); err != nil {
			t.Fatal(err)
		}
		if err := os.Symlink(linkTo, myLink); err != nil {
			t.Fatal(err)
		}
	}
	log := `echo "$(basename "$0") $*" >> ` + sq(calls) + "\n"
	// An installed binary that logs, which a refused uninstall must leave as it is, uncalled.
	binary := "#!/bin/sh\n" + log + "exit 0\n"
	writeExec(t, own, binary)
	// The own install had its updates turned off, which a reinstall keeps.
	updatesOff := service == "own"
	if updatesOff {
		writeExec(t, filepath.Join(filepath.Dir(filepath.Dir(own)), updatesOffFile), "")
	}

	writeExec(t, filepath.Join(stubs, "uname"), "#!/bin/sh\necho "+system+"\n")
	stubID(t, stubs, "1000") // a user's, so the scripts go ahead when the tests run as root
	// With no service loaded, launchctl print fails as it does, and systemctl show names
	// nothing, as for a unit that's missing.
	print, execStart := `echo "Bad request." >&2; exit 113`, ""
	if running != "" {
		print = `printf '%s = {\n\tactive count = 1\n\tpath = /x.plist\n\ttype = LaunchAgent\n\tstate = running\n\n\tprogram = %s\n\targuments = {\n\t\t%s\n\t}\n' "$2" ` + sq(running) + " " + sq(running)
		state := strings.TrimSuffix(running, "/bin/ovenlight")
		execStart = "echo " + sq("{ path="+running+" ; argv[]="+running+" run --service --log "+state+"/ovenlight.log --config "+unitConfig+"/config.json --state "+state+" ; ignore_errors=no ; start_time=[n/a] ; stop_time=[n/a] ; pid=0 ; code=(null) ; status=0/0 }")
	}
	writeExec(t, filepath.Join(stubs, "launchctl"), "#!/bin/sh\n"+log+"gone="+sq(filepath.Join(dir, "gone"))+`
case "$1" in
bootout) touch "$gone" ;;
print) [ -e "$gone" ] && exit 113
`+print+` ;;
esac
exit 0
`)
	writeExec(t, filepath.Join(stubs, "systemctl"), "#!/bin/sh\n"+log+`case "$*" in
"--user show-environment") echo `+sq("HOME="+home)+` ;;
"--user show -p ExecStart --value ovenlight") `+execStart+` ;;
"--user show -p FragmentPath --value ovenlight") echo /x/ovenlight.service ;;
esac
exit 0
`)
	writeExec(t, filepath.Join(stubs, "loginctl"), "#!/bin/sh\necho yes\n")
	writeExec(t, filepath.Join(stubs, "plutil"), "#!/bin/sh\nexit 0\n")
	writeExec(t, filepath.Join(stubs, "xattr"), "#!/bin/sh\nexit 0\n")

	env := []string{"HOME=" + home, "PATH=" + stubs + ":/usr/bin:/bin", "LANG=C"}
	if service == "foreign-xdg" {
		env = append(env, "XDG_STATE_HOME="+filepath.Join(dir, "xdg state"), "XDG_CONFIG_HOME="+filepath.Join(dir, "xdg config"))
	}
	args := []string{filepath.Join(release, script)}
	if script == "uninstall.sh" {
		args = append(args, "--purge")
	}
	cmd := exec.Command("bash", args...)
	cmd.Env = env
	out, err := cmd.CombinedOutput()
	got, _ := os.ReadFile(calls)
	changes := []string{"bootout", "bootstrap", "kickstart", "restart", "enable", "disable", "daemon-reload"}

	if !foreign {
		if err != nil {
			t.Fatalf("%s refused with the service %s: %v\n%s", script, service, err, out)
		}
		if !containsAny(string(got), changes) {
			t.Fatalf("%s didn't change the service:\ncalls:\n%s\noutput:\n%s", script, got, out)
		}
		if start := map[string]string{"Darwin": "launchctl bootstrap ", "Linux": "systemctl --user enable "}[system]; script == "install.sh" && service == "none" && !strings.Contains(string(got), start) {
			t.Errorf("install.sh didn't start the service with %q:\n%s", start, got)
		}
		if script == "install.sh" {
			lines := strings.Split(strings.TrimSpace(string(out)), "\n")
			ending := len(installNext(""))
			last := lines[max(0, len(lines)-ending):]
			cmd := strings.TrimSuffix(strings.TrimPrefix(last[1], "  "), " welcome")
			if !strings.HasSuffix(cmd, "ovenlight") || !slices.Equal(last, installNext(cmd)) || strings.Contains(string(out), consoleDNS) {
				t.Errorf("install.sh doesn't end with its next steps:\n%s", out)
			}
			said := len(lines) > ending && lines[len(lines)-ending-1] == "the connector updates itself, at night, and sooner for a security fix. to turn that off: "+cmd+" update off"
			if !strings.Contains(string(out), "Ovenlight's connector is installed. It starts by itself. Log: "+strings.TrimSuffix(own, "/bin/ovenlight")) && system == "Linux" ||
				!strings.Contains(string(out), "Ovenlight's connector is installed. It starts by itself when you sign in to this Mac. Log: "+filepath.Join(home, "Library/Logs/ovenlight.log")+"\n") && system == "Darwin" {
				t.Errorf("install.sh doesn't say in plain words that the connector is installed, and where its log is:\n%s", out)
			}
			if said == updatesOff || (!said && strings.Contains(string(out), "updates itself")) {
				t.Errorf("install.sh says the connector updates itself %v, with updates-off there %v:\n%s", said, updatesOff, out)
			}
		}
		if script == "uninstall.sh" && !strings.Contains(string(got), "ovenlight pilot-light uninstalling --state ") {
			t.Errorf("uninstall.sh didn't have the connector stop the sleep watch:\n%s", got)
		}
		if script == "uninstall.sh" && !strings.Contains(string(out), "\ndeleted node state, config, the stored API access token, guest records, ") {
			t.Errorf("uninstall.sh --purge doesn't name the stored API access token among what it deleted:\n%s", out)
		}
		if script == "uninstall.sh" && !strings.HasSuffix(string(out), "\n"+strings.Join(uninstallEnds, "\n")+"\n") {
			t.Errorf("uninstall.sh doesn't end by saying what it leaves in the tailnet, the store and the phone:\n%s", out)
		}
		if _, err := os.Stat(unitConfig); script == "uninstall.sh" && system == "Linux" && service == "own" && err == nil {
			t.Errorf("uninstall.sh --purge left the unit's config folder %s", unitConfig)
		}
		target, _ := os.Readlink(myLink)
		switch {
		case service == "own" && target != linkTo:
			t.Errorf("%s changed the link to another binary: now %q", script, target)
		case service == "own-link" && script == "install.sh" && target != own:
			t.Errorf("install.sh didn't relink its own link, spelled through the home link: %q\n%s", target, out)
		case service == "own-link" && script == "uninstall.sh" && target != "":
			t.Errorf("uninstall.sh left its own link, spelled through the home link: %q", target)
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
		if containsAny(line, changes) || strings.HasPrefix(line, "ovenlight ") {
			t.Errorf("%s changed the service anyway: %s", script, line)
		}
	}
	if b, err := os.ReadFile(own); err != nil || string(b) != binary {
		t.Errorf("%s touched %s: %v", script, own, err)
	}
	if _, err := os.Stat(mine); err != nil {
		t.Errorf("%s removed %s: %v", script, mine, err)
	}
	if script == "install.sh" {
		for _, p := range []string{filepath.Join(home, "Library/LaunchAgents"), filepath.Join(home, ".config/systemd"), filepath.Join(home, ".local/bin")} {
			if _, err := os.Stat(p); err == nil {
				t.Errorf("install.sh created %s", p)
			}
		}
	}
	if service == "elsewhere" {
		definition := map[string]string{"Darwin": "/x.plist", "Linux": "/x/ovenlight.service"}[system]
		if !strings.Contains(strings.Join(strings.Fields(string(out)), " "), "delete the file that starts it, "+definition+", then run this") || strings.Contains(string(out), "uninstall.sh --purge\n") {
			t.Errorf("%s's refusal doesn't name the file %s that starts the service, or advises an uninstall:\n%s", script, definition, out)
		}
		return
	}
	// The refusal's last line is the uninstall that works, which goes ahead from this login.
	lines := strings.Split(strings.TrimSpace(string(out)), "\n")
	again := strings.TrimSpace(lines[len(lines)-1])
	if !strings.HasSuffix(strings.TrimSuffix(again, " --purge"), "/release/uninstall.sh") {
		t.Fatalf("%s's refusal doesn't end with the uninstall to run:\n%s", script, out)
	}
	if service == "foreign-xdg" {
		// place is what the printed uninstall sets, before the script's path.
		place := func(again string) string { return again[:strings.Index(again, filepath.Join(release, "uninstall.sh"))] }
		want := map[string]string{"Darwin": "HOME=", "Linux": " XDG_STATE_HOME= XDG_CONFIG_HOME= "}[system]
		if p := place(again); !strings.Contains(p, want) || (system == "Darwin" && strings.Contains(p, "XDG_")) {
			t.Errorf("%s's uninstall for another HOME sets %q, want %q in it (and no XDG folder on a Mac)", script, p, want)
		}
		other := map[string][]string{"install.sh": {filepath.Join(release, "uninstall.sh"), "--purge"}, "uninstall.sh": {filepath.Join(release, "install.sh")}}[script]
		cmd := exec.Command("bash", other...)
		cmd.Env = env
		out, _ := cmd.CombinedOutput()
		lines := strings.Split(strings.TrimSpace(string(out)), "\n")
		if theirs := strings.TrimSpace(lines[len(lines)-1]); !strings.Contains(theirs, "/release/uninstall.sh") || place(theirs) != place(again) {
			t.Errorf("%s and %s print different uninstalls:\n%s\n%s", script, filepath.Base(other[0]), again, theirs)
		}
	}
	os.Remove(calls)
	cmd = exec.Command("bash", "-c", again)
	cmd.Env = env
	if out, err := cmd.CombinedOutput(); err != nil {
		t.Fatalf("%s: %v\n%s", again, err, out)
	}
	if got, _ := os.ReadFile(calls); !containsAny(string(got), changes) {
		t.Errorf("%s didn't change the service:\n%s", again, got)
	}
	if _, err := os.Lstat(theirLink); otherHome && err == nil {
		t.Errorf("%s left the other home's link %s", again, theirLink)
	}
	if script == "uninstall.sh" {
		if _, err := os.Stat(mine); err != nil {
			t.Errorf("%s purged this home's config %s: %v", again, mine, err)
		}
		if _, err := os.Stat(unitConfig); err == nil && (otherHome || system == "Linux") {
			t.Errorf("%s left the service's config %s", again, unitConfig)
		}
	}
}

// On a Mac, launchctl bootout can return while the connector still stops and saves its last
// records, so uninstall.sh --purge deletes nothing until launchd has let it go, and says so
// and leaves every file when it doesn't.
func TestUninstallWaitsForTheConnectorOnAMac(t *testing.T) {
	if _, err := exec.LookPath("bash"); err != nil || runtime.GOOS == "windows" {
		t.Skip("needs bash, and a Mac or Linux")
	}
	for _, ends := range []bool{true, false} {
		dir := t.TempDir()
		home, stubs := filepath.Join(dir, "a home"), filepath.Join(dir, "stubs")
		support := filepath.Join(home, "Library/Application Support/ovenlight")
		config, counts := filepath.Join(home, ".config/ovenlight/config.json"), filepath.Join(support, "pilot-counts.json")
		plist := filepath.Join(home, "Library/LaunchAgents/com.snowyghost.ovenlight.connector.plist")
		for _, path := range []string{filepath.Join(stubs, "x"), config, counts, plist} {
			if err := os.MkdirAll(filepath.Dir(path), 0o755); err != nil {
				t.Fatal(err)
			}
			if err := os.WriteFile(path, nil, 0o600); err != nil {
				t.Fatal(err)
			}
		}
		writeExec(t, filepath.Join(stubs, "uname"), "#!/bin/sh\necho Darwin\n")
		stubID(t, stubs, "1000")
		// The connector ends 2 seconds after bootout, having saved its counts, or never does.
		gone, stop := filepath.Join(dir, "gone"), ""
		if ends {
			stop = "(sleep 2; mkdir -p " + sq(support) + "; echo late > " + sq(counts) + "; touch " + sq(gone) + ") >/dev/null 2>&1 &"
		} else {
			writeExec(t, filepath.Join(stubs, "sleep"), "#!/bin/sh\nexit 0\n") // the wait, without waiting
		}
		writeExec(t, filepath.Join(stubs, "launchctl"), "#!/bin/sh\ncase \"$1\" in\nbootout) "+stop+" ;;\nprint) [ ! -e "+sq(gone)+" ] || exit 113 ;;\nesac\nexit 0\n")
		cmd := exec.Command("bash", "uninstall.sh", "--purge")
		cmd.Env = []string{"HOME=" + home, "PATH=" + stubs + ":/usr/bin:/bin", "LANG=C"}
		out, err := cmd.CombinedOutput()
		if _, late := os.Stat(gone); ends && late != nil {
			t.Errorf("it went on before the connector ended:\n%s", out)
			time.Sleep(3 * time.Second) // for the stub to end
		}
		for _, path := range []string{config, counts, plist} {
			if _, stat := os.Stat(path); (stat == nil) == ends {
				t.Errorf("the connector ends %v: %s is there %v\n%s", ends, path, stat == nil, out)
			}
		}
		if ends && err != nil || !ends && (err == nil || !strings.HasSuffix(string(out), "The connector is still stopping, so nothing was deleted. Run this again in a moment.\n") || strings.Contains(string(out), "deleted node state")) {
			t.Errorf("the connector ends %v: %v\n%s", ends, err, out)
		}
	}
}

// On Linux, only the service names the config folder it runs with, so an uninstall without
// --purge prints the command that deletes that folder later, when this shell's own differs.
func TestUninstallNamesTheConfigFolderForALaterPurge(t *testing.T) {
	if _, err := exec.LookPath("bash"); err != nil || runtime.GOOS == "windows" {
		t.Skip("needs bash, and a Mac or Linux")
	}
	for _, folder := range []string{"a home/.config", "my cfg"} {
		dir := t.TempDir()
		home, stubs, config := filepath.Join(dir, "a home"), filepath.Join(dir, "stubs"), filepath.Join(dir, folder, "ovenlight")
		state := filepath.Join(home, ".local/state/ovenlight")
		for _, d := range []string{stubs, config, filepath.Join(state, "bin")} {
			if err := os.MkdirAll(d, 0o755); err != nil {
				t.Fatal(err)
			}
		}
		service, bin := filepath.Join(dir, "service"), filepath.Join(state, "bin/ovenlight")
		writeExec(t, service, "")
		writeExec(t, bin, "#!/bin/sh\nexit 0\n")
		writeExec(t, filepath.Join(stubs, "uname"), "#!/bin/sh\necho Linux\n")
		stubID(t, stubs, "1000")
		execStart := "{ path=" + bin + " ; argv[]=" + bin + " run --service --log " + state + "/ovenlight.log --config " + config + "/config.json --state " + state + " ; ignore_errors=no }"
		writeExec(t, filepath.Join(stubs, "systemctl"), "#!/bin/sh\ncase \"$*\" in\n*disable*) rm "+sq(service)+" ;;\n*ExecStart*) [ ! -e "+sq(service)+" ] || echo "+sq(execStart)+" ;;\nesac\nexit 0\n")
		run := func(args ...string) string {
			cmd := exec.Command("bash", args...)
			cmd.Env = []string{"HOME=" + home, "PATH=" + stubs + ":/usr/bin:/bin", "LANG=C"}
			out, err := cmd.CombinedOutput()
			if err != nil {
				t.Fatalf("%q: %v\n%s", args, err, out)
			}
			return string(out)
		}
		first := run("uninstall.sh")
		_, again, _ := strings.Cut(strings.Split(first, "\nyour tailnet")[0], "to delete them too, run ")
		if own := again == "this again with --purge"; own != (folder == "a home/.config") {
			t.Fatalf("%s: %q", folder, again)
		} else if own {
			continue
		}
		run("-c", again)
		if _, err := os.Stat(config); err == nil {
			t.Errorf("%s left %s", again, config)
		}
	}
}

// Under sudo, install.sh and uninstall.sh refuse before they write anything, as the
// connector runs as its owner, and on a Mac in their login session.
func TestInstallScriptsRefuseSudo(t *testing.T) {
	if _, err := exec.LookPath("bash"); err != nil || runtime.GOOS == "windows" {
		t.Skip("needs bash, and a Mac or Linux")
	}
	for _, system := range []string{"Darwin", "Linux"} {
		for _, script := range []string{"install.sh", "uninstall.sh"} {
			dir := t.TempDir()
			home, release, stubs := filepath.Join(dir, "home"), filepath.Join(dir, "release"), filepath.Join(dir, "stubs")
			for _, d := range []string{home, release} {
				if err := os.MkdirAll(d, 0o755); err != nil {
					t.Fatal(err)
				}
			}
			copyFile(t, script, filepath.Join(release, script))
			writeExec(t, filepath.Join(stubs, "uname"), "#!/bin/sh\necho "+system+"\n")
			stubID(t, stubs, "0")
			for _, name := range []string{"launchctl", "systemctl", "loginctl", "plutil", "go"} {
				writeExec(t, filepath.Join(stubs, name), "#!/bin/sh\nexit 0\n")
			}
			cmd := exec.Command("bash", filepath.Join(release, script))
			cmd.Env = []string{"HOME=" + home, "PATH=" + stubs + ":/usr/bin:/bin", "LANG=C", "SUDO_USER=sam"}
			out, err := cmd.CombinedOutput()
			if err == nil || !strings.Contains(string(out), "without sudo") {
				t.Errorf("%s/%s under sudo: %v\n%s", system, script, err, out)
			}
			if entries, _ := os.ReadDir(home); len(entries) > 0 {
				t.Errorf("%s/%s under sudo wrote %s", system, script, entries[0].Name())
			}
		}
	}
}

// install.sh refuses a HOME the service's unit or plist can't name before it writes
// anything: an & would have sed write the match into the path, and a | would end sed's
// expression after the binary was already in place.
func TestInstallRefusesHomeTheServiceCantName(t *testing.T) {
	if _, err := exec.LookPath("bash"); err != nil || runtime.GOOS == "windows" {
		t.Skip("needs bash, and a Mac or Linux")
	}
	for _, system := range []string{"Darwin", "Linux"} {
		for _, c := range []string{"&", "|"} {
			dir := t.TempDir()
			home, release, stubs := filepath.Join(dir, "a"+c+"home"), filepath.Join(dir, "release"), filepath.Join(dir, "stubs")
			for _, d := range []string{home, filepath.Join(release, "launchd"), filepath.Join(release, "systemd")} {
				if err := os.MkdirAll(d, 0o755); err != nil {
					t.Fatal(err)
				}
			}
			for _, f := range []string{"install.sh", "launchd/com.snowyghost.ovenlight.connector.plist", "systemd/ovenlight.service"} {
				copyFile(t, f, filepath.Join(release, f))
			}
			writeExec(t, filepath.Join(release, "ovenlight"), "#!/bin/sh\nexit 0\n")
			writeExec(t, filepath.Join(stubs, "uname"), "#!/bin/sh\necho "+system+"\n")
			stubID(t, stubs, "1000")
			// No service is loaded, and the rest succeed, so only the refusal stops the install.
			writeExec(t, filepath.Join(stubs, "launchctl"), "#!/bin/sh\n[ \"$1\" = print ] && exit 113\nexit 0\n")
			writeExec(t, filepath.Join(stubs, "systemctl"), "#!/bin/sh\n[ \"$2\" = show-environment ] && echo "+sq("HOME="+home)+"\nexit 0\n")
			for _, name := range []string{"loginctl", "plutil"} {
				writeExec(t, filepath.Join(stubs, name), "#!/bin/sh\nexit 0\n")
			}
			cmd := exec.Command("bash", filepath.Join(release, "install.sh"))
			cmd.Env = []string{"HOME=" + home, "PATH=" + stubs + ":/usr/bin:/bin", "LANG=C"}
			out, err := cmd.CombinedOutput()
			if err == nil || !strings.Contains(string(out), "install.sh: HOME holds one of") {
				t.Errorf("%s with %s in HOME: %v\n%s", system, c, err, out)
			}
			if entries, _ := os.ReadDir(home); len(entries) > 0 {
				t.Errorf("%s with %s in HOME wrote %s", system, c, entries[0].Name())
			}
		}
	}
}

// On Linux install.sh says the connector starts by itself only where systemd starts it with
// nobody signed in: linger was on, or install.sh turned it on. Elsewhere it says it starts
// when you sign in, and how to change that.
func TestInstallSaysWhenTheConnectorStartsOnLinux(t *testing.T) {
	if _, err := exec.LookPath("bash"); err != nil || runtime.GOOS == "windows" {
		t.Skip("needs bash, and a Mac or Linux")
	}
	for name, tc := range map[string]struct {
		loginctl string
		lingers  bool
	}{
		"on already": {"[ \"$1\" = show-user ] && echo yes && exit 0\nexit 1\n", true},
		"turned on":  {"[ \"$1\" = show-user ] && echo no\nexit 0\n", true},
		"refused":    {"[ \"$1\" = show-user ] && echo no && exit 0\nexit 1\n", false},
	} {
		t.Run(name, func(t *testing.T) {
			dir := t.TempDir()
			home, release, stubs := filepath.Join(dir, "home"), filepath.Join(dir, "release"), filepath.Join(dir, "stubs")
			for _, d := range []string{home, filepath.Join(release, "systemd")} {
				if err := os.MkdirAll(d, 0o755); err != nil {
					t.Fatal(err)
				}
			}
			for _, f := range []string{"install.sh", "uninstall.sh", "systemd/ovenlight.service"} {
				copyFile(t, f, filepath.Join(release, f))
			}
			writeExec(t, filepath.Join(release, "ovenlight"), "#!/bin/sh\nexit 0\n")
			writeExec(t, filepath.Join(stubs, "uname"), "#!/bin/sh\necho Linux\n")
			stubID(t, stubs, "1000")
			writeExec(t, filepath.Join(stubs, "systemctl"), "#!/bin/sh\n[ \"$2\" = show-environment ] && echo "+sq("HOME="+home)+"\nexit 0\n")
			writeExec(t, filepath.Join(stubs, "loginctl"), "#!/bin/sh\n"+tc.loginctl)
			cmd := exec.Command("bash", filepath.Join(release, "install.sh"))
			cmd.Env = []string{"HOME=" + home, "PATH=" + stubs + ":/usr/bin:/bin", "LANG=C"}
			out, err := cmd.CombinedOutput()
			if err != nil {
				t.Fatalf("%v\n%s", err, out)
			}
			byItself := strings.Contains(string(out), "connector is installed. It starts by itself. Log: ")
			signIn := strings.Contains(string(out), "connector is installed. It starts by itself when you sign in. Log: ")
			how := strings.Contains(string(out), "\nIt runs only while you're logged in. To keep it serving with nobody logged in, and after a restart, run: sudo loginctl enable-linger ")
			if byItself != tc.lingers || signIn == tc.lingers || how == tc.lingers {
				t.Errorf("with linger %v it says:\n%s", tc.lingers, out)
			}
		})
	}
}

// install.sh makes a state folder it doesn't find yours alone, and installs the service.
// One it finds at mode 0777 here, which the connector would refuse at its start, it
// leaves exactly as it found it, every name, mode and file, whether a connector is
// installed there or not, and installs nothing: the connector already there stays, no
// service is started, and it exits non-zero with the connector's own refusal. The
// release's binary is the test binary, which judges the folder as the connector does. One
// this computer can't run isn't taken for a refusal: the install carries on as it did
// before the check. On a Mac, a folder it makes under a parent whose access list passes a
// read entry on is judged as made, and refused: the refusal's own command clears it, and
// the install then goes ahead.
func TestInstallLeavesTheStateFolderItFinds(t *testing.T) {
	if _, err := exec.LookPath("bash"); err != nil || runtime.GOOS == "windows" {
		t.Skip("needs bash, and a Mac or Linux")
	}
	self, err := os.Executable()
	if err != nil {
		t.Fatal(err)
	}
	type install struct {
		name                                 string
		found, installed, cantRun, readEntry bool
	}
	cases := []install{
		{name: "folder made"},
		{name: "folder found", found: true, installed: true},
		{name: "folder found, nothing installed", found: true},
		{name: "folder found, binary can't run", found: true, installed: true, cantRun: true},
	}
	if runtime.GOOS == "darwin" { // chmod +a
		cases = append(cases, install{name: "folder made under a parent passing a read entry on", readEntry: true})
	}
	for _, system := range []string{"Darwin", "Linux"} {
		for _, c := range cases {
			dir := t.TempDir()
			home, release, stubs, calls := filepath.Join(dir, "home"), filepath.Join(dir, "release"), filepath.Join(dir, "stubs"), filepath.Join(dir, "calls")
			for _, d := range []string{home, filepath.Join(release, "launchd"), filepath.Join(release, "systemd")} {
				if err := os.MkdirAll(d, 0o755); err != nil {
					t.Fatal(err)
				}
			}
			for _, f := range []string{"install.sh", "launchd/com.snowyghost.ovenlight.connector.plist", "systemd/ovenlight.service"} {
				copyFile(t, f, filepath.Join(release, f))
			}
			writeExec(t, filepath.Join(release, "ovenlight"), "#!/bin/sh\n[ \"$1\" = "+stateFolderCommand+" ] && exec "+sq(self)+" \"$@\"\nexit 0\n")
			if c.cantRun {
				writeExec(t, filepath.Join(release, "ovenlight"), "\x7fELF\x00\x00\x00\x00") // bash: cannot execute binary file, 126
			}
			state := map[string]string{"Darwin": filepath.Join(home, "Library/Application Support/ovenlight"), "Linux": filepath.Join(home, ".local/state/ovenlight")}[system]
			installed := filepath.Join(state, "bin", "ovenlight")
			if c.installed {
				writeExec(t, installed, "the connector already installed")
			}
			if c.found {
				if err := os.MkdirAll(state, 0o700); err != nil {
					t.Fatal(err)
				}
				if err := os.Chmod(state, 0o777); err != nil {
					t.Fatal(err)
				}
			}
			if c.readEntry {
				parent := filepath.Dir(state)
				if err := os.MkdirAll(parent, 0o755); err != nil {
					t.Fatal(err)
				}
				if out, err := exec.Command("/bin/chmod", "+a", "everyone allow list,search,file_inherit,directory_inherit", parent).CombinedOutput(); err != nil {
					t.Fatalf("chmod +a: %v: %s", err, out)
				}
				t.Cleanup(func() { exec.Command("/bin/chmod", "-RN", parent).Run() })
			}
			before := listing(t, state)
			log := `echo "$(basename "$0") $*" >> ` + sq(calls) + "\n"
			writeExec(t, filepath.Join(stubs, "uname"), "#!/bin/sh\necho "+system+"\n")
			stubID(t, stubs, "1000")
			writeExec(t, filepath.Join(stubs, "launchctl"), "#!/bin/sh\n"+log+"[ \"$1\" = print ] && exit 113\nexit 0\n")
			writeExec(t, filepath.Join(stubs, "systemctl"), "#!/bin/sh\n"+log+"[ \"$2\" = show-environment ] && echo "+sq("HOME="+home)+"\nexit 0\n")
			for _, name := range []string{"loginctl", "plutil", "xattr"} {
				writeExec(t, filepath.Join(stubs, name), "#!/bin/sh\nexit 0\n")
			}
			run := func() ([]byte, string, error) {
				cmd := exec.Command("bash", filepath.Join(release, "install.sh"))
				cmd.Env = []string{"HOME=" + home, "PATH=" + stubs + ":/usr/bin:/bin", "LANG=C"}
				out, err := cmd.CombinedOutput()
				got, _ := os.ReadFile(calls)
				return out, string(got), err
			}
			out, got, err := run()
			start := map[string]string{"Darwin": "launchctl bootstrap ", "Linux": "systemctl --user enable "}[system]
			refusal := "install.sh: nothing was installed"
			refused := c.found && !c.cantRun || c.readEntry
			switch {
			case c.cantRun && strings.Contains(string(out), refusal):
				t.Errorf("%s, %s: install.sh took it for a refused folder:\n%s", system, c.name, out)
			case c.cantRun && !strings.Contains(got, start):
				t.Errorf("%s, %s: the install didn't go on to start the service with %q:\n%s\n%s", system, c.name, start, got, out)
			case c.cantRun:
			case !refused && err != nil:
				t.Fatalf("%s, %s: %v\n%s", system, c.name, err, out)
			case !refused && !strings.Contains(got, start):
				t.Errorf("%s, %s: the service wasn't installed with %q:\n%s", system, c.name, start, got)
			case !refused:
			case err == nil:
				t.Errorf("%s, %s: install.sh succeeded over a folder the connector refuses:\n%s", system, c.name, out)
			case !strings.Contains(string(out), refusal):
				t.Errorf("%s, %s: install.sh didn't say nothing was installed:\n%s", system, c.name, out)
			case strings.Contains(got, start):
				t.Errorf("%s, %s: the service was installed:\n%s", system, c.name, got)
			case c.installed && readFile(t, installed) != "the connector already installed":
				t.Errorf("%s, %s: the installed connector was replaced", system, c.name)
			case c.found && !strings.Contains(string(out), state+" is a folder other users can write into"):
				t.Errorf("%s, %s: install.sh didn't give the connector's refusal:\n%s", system, c.name, out)
			case c.found:
				if after := listing(t, state); after != before {
					t.Errorf("%s, %s: the refused install changed the state folder from\n%s\nto\n%s", system, c.name, before, after)
				}
			case !strings.Contains(string(out), state+" has an access list that lets other accounts read it"):
				t.Errorf("%s, %s: install.sh didn't give the connector's refusal:\n%s", system, c.name, out)
			default:
				// The refusal ends with the command that clears the folder it made.
				fix := regexp.MustCompile(`chmod -RN "[^"]*"`).FindString(string(out))
				if b, err := exec.Command("/bin/sh", "-c", fix).CombinedOutput(); fix == "" || err != nil {
					t.Fatalf("%s, %s: the refusal's command %q: %v: %s\n%s", system, c.name, fix, err, b, out)
				}
				if out, got, err := run(); err != nil || !strings.Contains(got, start) {
					t.Errorf("%s, %s: the install again, once the folder was fixed: %v\n%s\n%s", system, c.name, err, got, out)
				}
			}
			if _, err := os.Stat(installed + ".new"); refused && !os.IsNotExist(err) {
				t.Errorf("%s, %s: the new binary was left at %s.new: %v", system, c.name, installed, err)
			}
			fi, err := os.Stat(state)
			if err != nil {
				t.Fatal(err)
			}
			if want := map[bool]os.FileMode{false: 0o700, true: 0o777}[c.found]; fi.Mode().Perm() != want {
				t.Errorf("%s, %s: the state folder is %v, want %v", system, c.name, fi.Mode().Perm(), want)
			}
		}
	}
}

// Where ssh-keygen can't check the release index's signature, or there is none, the site's
// install.sh installs nothing, on a Mac as on Linux: it downloads nothing past the index,
// unpacks nothing and runs nothing, and says where installing by hand is: on a Mac, Install
// by hand, since checking a download there needs macOS 14 too, and on Linux, Check a
// download first. curl serves a
// folder holding a whole release, and PATH holds only the stubs and the tools the script
// needs, so the computer's own ssh-keygen stays out of reach.
func TestSiteInstallerWithoutSignatureCheck(t *testing.T) {
	if _, err := exec.LookPath("tar"); err != nil || runtime.GOOS == "windows" {
		t.Skip("needs tar, and a Mac or Linux")
	}
	for _, system := range []string{"Darwin", "Linux"} {
		for _, keygen := range []string{"can't read the key", "none"} {
			dir := t.TempDir()
			home, stubs, tools, serve := filepath.Join(dir, "home"), filepath.Join(dir, "stubs"), filepath.Join(dir, "tools"), filepath.Join(dir, "serve")
			calls, fetched := filepath.Join(dir, "calls"), filepath.Join(dir, "fetched")
			archive := map[string]string{"Darwin": "ovenlight-connector-macos.tar.gz", "Linux": "ovenlight-connector-linux-amd64.tar.gz"}[system]
			release := filepath.Join(dir, "release", "ovenlight-connector-1.2.3")
			log := `echo "$(basename "$0") $*" >> ` + sq(calls) + "\n"
			writeExec(t, filepath.Join(release, "ovenlight"), "#!/bin/sh\n"+log)
			writeExec(t, filepath.Join(release, "install.sh"), "#!/bin/sh\n"+log)
			if err := os.MkdirAll(filepath.Join(serve, "1.2.3"), 0o755); err != nil {
				t.Fatal(err)
			}
			if out, err := exec.Command("tar", "czf", filepath.Join(serve, "1.2.3", archive), "-C", filepath.Dir(release), filepath.Base(release)).CombinedOutput(); err != nil {
				t.Fatalf("tar: %v\n%s", err, out)
			}
			body, err := os.ReadFile(filepath.Join(serve, "1.2.3", archive))
			if err != nil {
				t.Fatal(err)
			}
			index := fmt.Sprintf(`{"latest": "1.2.3", "archives": {%q: "%x"}}`+"\n", archive, sha256.Sum256(body))
			writeExec(t, filepath.Join(serve, "latest.json"), index)
			writeExec(t, filepath.Join(serve, "latest.json.sig"), "a signature\n")

			if err := os.MkdirAll(tools, 0o755); err != nil {
				t.Fatal(err)
			}
			for _, tool := range []string{"mktemp", "cut", "wc", "sed", "grep", "tar", "rm", "mkdir", "cat", "basename", "shasum", "sha256sum"} {
				if path, err := exec.LookPath(tool); err == nil {
					if err := os.Symlink(path, filepath.Join(tools, tool)); err != nil {
						t.Fatal(err)
					}
				}
			}
			writeExec(t, filepath.Join(stubs, "uname"), "#!/bin/sh\n[ \"$1\" = -m ] && echo x86_64 && exit 0\necho "+system+"\n")
			stubID(t, stubs, "1000")
			// The URL is curl's last argument, and the folder stands in for the downloads site.
			writeExec(t, filepath.Join(stubs, "curl"), "#!/bin/sh\nfor url; do :; done\necho \"${url##*/}\" >> "+sq(fetched)+
				"\nexec cat "+sq(serve)+"/\"${url#https://downloads.ovenlight.app/connector/}\"\n")
			if keygen != "none" {
				// One that can read no key, as macOS 13's and OpenSSH's before 8.2 can't read
				// the one that signs with Touch ID.
				writeExec(t, filepath.Join(stubs, "ssh-keygen"), "#!/bin/sh\nexit 255\n")
			}

			cmd := exec.Command("sh", "../site/install.sh")
			cmd.Env = []string{"HOME=" + home, "PATH=" + stubs + ":" + tools, "LANG=C"}
			out, err := cmd.CombinedOutput()
			ran, _ := os.ReadFile(calls)
			got, _ := os.ReadFile(fetched)
			name := system + " with ssh-keygen " + keygen
			pointer := map[string]string{"Darwin": "https://ovenlight.app/docs/connector#install-by-hand", "Linux": "https://ovenlight.app/docs/connector#check-a-download-first"}[system]
			if err == nil || len(ran) > 0 || !strings.Contains(string(out), pointer) {
				t.Errorf("%s: %v, ran %q\n%s", name, err, ran, out)
			}
			if string(got) != "latest.json\nlatest.json.sig\n" {
				t.Errorf("%s downloaded %q", name, got)
			}
			if _, err := os.Stat(filepath.Join(home, "ovenlight-connector")); err == nil {
				t.Errorf("%s unpacked into ~/ovenlight-connector", name)
			}
		}
	}
}

// stubID puts an id in stubs that answers uid to id -u, and is /usr/bin/id otherwise.
func stubID(t *testing.T, stubs, uid string) {
	writeExec(t, filepath.Join(stubs, "id"), "#!/bin/sh\n[ \"$1\" = -u ] && echo "+uid+" && exit 0\nexec /usr/bin/id \"$@\"\n")
}

func containsAny(s string, words []string) bool {
	for _, w := range words {
		if strings.Contains(s, " "+w) {
			return true
		}
	}
	return false
}

// listing is every name under dir, dir itself first, with its mode and, for a file, its
// contents: "" when dir isn't there.
func listing(t *testing.T, dir string) string {
	t.Helper()
	var b strings.Builder
	err := filepath.WalkDir(dir, func(path string, d fs.DirEntry, err error) error {
		if err != nil {
			return err
		}
		info, err := d.Info()
		if err != nil {
			return err
		}
		fmt.Fprintf(&b, "%s %v", strings.TrimPrefix(path, dir), info.Mode())
		if d.Type().IsRegular() {
			body, err := os.ReadFile(path)
			if err != nil {
				return err
			}
			fmt.Fprintf(&b, " %q", body)
		}
		b.WriteString("\n")
		return nil
	})
	if err != nil && !os.IsNotExist(err) {
		t.Fatal(err)
	}
	return b.String()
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

// installNext are the last lines install.sh prints, with cmd, its command for ovenlight:
// the welcome app, a starter of your own, then a web app the computer already runs. The
// first publish turns HTTPS on, so no line sends the person to the admin console for it.
func installNext(cmd string) []string {
	return []string{"next, try a welcome app on your phone (it adds one device to your Tailscale network):",
		"  " + cmd + " welcome", "or start your own app:", "  " + cmd + ` new "My App" --dir ~/src`,
		"or, if this computer already runs a web app, put it on your phone (with its port in place of 3000, and a name you don't mind people seeing):",
		"  " + cmd + ` publish --port 3000 --name "My App"`, "  more on this: https://ovenlight.app/docs/apps-you-run"}
}

// uninstallEnds is how both uninstall scripts end with --purge: what they leave alone.
var uninstallEnds = []string{
	"your tailnet is unchanged: your apps' nodes and any guests' devices stay there until you remove them in the Tailscale admin console (Machines)",
	"If you have Pilot Light, uninstalling doesn't cancel it. Cancel it in the store you bought it from.",
	"To take the apps off your phone too, touch and hold each one and choose Remove App.",
}

// Without --purge, the phone's apps come back with a reinstall, so uninstall.ps1 says to
// remove them there only with it, as uninstall.sh does.
func TestUninstallScriptsEndAlike(t *testing.T) {
	b, err := os.ReadFile("uninstall.ps1")
	if err != nil {
		t.Fatal(err)
	}
	src := strings.ReplaceAll(string(b), "\r\n", "\n")
	at := 0
	for i, line := range uninstallEnds {
		print := "\nWrite-Output '" + strings.ReplaceAll(line, "'", "''") + "'\n"
		if i == 2 {
			print = "\nif ($args -contains '--purge') { Write-Output '" + line + "' }\n"
		}
		if next := strings.LastIndex(src, print); next < at {
			t.Errorf("uninstall.ps1 lacks %q after the last", print)
		} else {
			at = next
		}
	}
	if sh, err := os.ReadFile("uninstall.sh"); err != nil || !strings.HasSuffix(strings.ReplaceAll(string(sh), "\r\n", "\n"), `if [ "${1:-}" = "--purge" ]; then echo "`+uninstallEnds[2]+"\"; fi\n") {
		t.Errorf("uninstall.sh doesn't end with the phone's line, only with --purge: %v", err)
	}
}

// install.ps1 ends as install.sh does, with its own command for ovenlight, $cmd. It is read
// with LF line endings, whatever core.autocrlf made of the checkout.
func TestInstallPs1EndsWithTheWelcome(t *testing.T) {
	b, err := os.ReadFile("install.ps1")
	if err != nil {
		t.Fatal(err)
	}
	want := []string{
		`Write-Output 'next, try a welcome app on your phone (it adds one device to your Tailscale network):'`,
		`Write-Output "  $cmd welcome"`,
		`Write-Output 'or start your own app:'`,
		"Write-Output \"  $cmd new `\"My App`\" --dir ~/src\"",
		`Write-Output 'or, if this computer already runs a web app, put it on your phone (with its port in place of 3000, and a name you don''t mind people seeing):'`,
		"Write-Output \"  $cmd publish --port 3000 --name `\"My App`\"\"",
		`Write-Output '  more on this: https://ovenlight.app/docs/apps-you-run'`,
	}
	src := strings.Split(strings.TrimRight(strings.ReplaceAll(string(b), "\r\n", "\n"), "\n"), "\n")
	if got := src[max(0, len(src)-len(want)):]; !slices.Equal(got, want) || strings.Contains(string(b), consoleDNS) {
		t.Errorf("install.ps1 ends with\n%s\nwant\n%s", strings.Join(got, "\n"), strings.Join(want, "\n"))
	}
}

// The command install.ps1 prints for ovenlight, before a new PowerShell has it on PATH,
// quotes the binary's path for PowerShell with any single quote in it doubled, so it runs
// from a profile folder such as O'Brien's. It is the only path the hints quote.
func TestInstallPS1HintEscapesQuotes(t *testing.T) {
	b, err := os.ReadFile("install.ps1")
	if err != nil {
		t.Fatal(err)
	}
	src := string(b)
	if !strings.Contains(src, `$cmd = "& '$($bin -replace "'", "''")'"`) || regexp.MustCompile(`"[^"\n]*'\$\w+'`).MatchString(src) {
		t.Error("install.ps1 puts a path in single quotes without doubling the quotes in it")
	}
}

// When Windows won't start the binary install.ps1 would install, the install says so in
// one of two forms, the release's or a build from a clone, with Windows' reason in it:
// for a start Windows refused, the system's text for the error code alone, without the
// program and folder .NET 7 puts first, and with the binary's file name for the %1 some
// of those texts keep. Its own period is trimmed, and nothing follows the words.
func TestInstallPS1SaysWindowsWouldntStartTheConnector(t *testing.T) {
	b, err := os.ReadFile("install.ps1")
	if err != nil {
		t.Fatal(err)
	}
	want := `
  $e = $_.Exception.GetBaseException()
  $reason = if ($e -is [ComponentModel.Win32Exception]) { (New-Object ComponentModel.Win32Exception ([int]$e.NativeErrorCode)).Message } else { $e.Message }
  $reason = $reason.Replace('%1', (Split-Path -Leaf $new)).TrimEnd() -replace '\.$', ''
  if ($new -ne $prebuilt) {
    Remove-Item -Force -ErrorAction SilentlyContinue $new
    Fail "install.ps1: Windows wouldn't start the connector built here ($reason), so nothing was installed and any connector already here runs as before. Windows can refuse a build that isn't signed, so to install anyway, use the install command, which installs a signed release"
  }
  Fail "install.ps1: Windows wouldn't start the connector ($reason), so nothing was installed and any connector already here runs as before. Try again, and if it keeps failing, write to team@snowyghost.com"
}
`
	if !strings.Contains(strings.ReplaceAll(string(b), "\r\n", "\n"), want) {
		t.Errorf("install.ps1 doesn't say Windows wouldn't start the connector as pinned:%s", want)
	}
}

// install.ps1 judges the state folder with the binary it installs before it writes
// anything into one it found (one it makes is made first, and judged as made), and a
// refusal (exit 1) or a binary Windows won't start ends the install with Fail. Only
// Windows runs the script, so this holds its order.
func TestInstallPS1JudgesTheStateFolderFirst(t *testing.T) {
	b, err := os.ReadFile("install.ps1")
	if err != nil {
		t.Fatal(err)
	}
	// The one write before the check makes a missing state folder, which it then judges.
	s := strings.Replace(string(b), "if (-not (Test-Path -LiteralPath $support)) { New-Item -ItemType Directory -Force $binDir | Out-Null }", "", 1)
	check := strings.Index(s, "Invoke-Program $new ('__state-folder")
	write := regexp.MustCompile(`\b(New-Item|Copy-Item|Move-Item|Set-Content|Add-Content|Out-File)\b`).FindStringIndex(s)
	if check < 0 || write == nil || write[0] < check {
		t.Fatalf("install.ps1 writes before the state folder check (check at %d, first write at %v)", check, write)
	}
	between := s[check:write[0]]
	refused := strings.Index(between, "if ($LASTEXITCODE -eq 1) {")
	if caught := strings.Index(between, "} catch {"); caught < 0 || refused < caught || !strings.Contains(between[caught:refused], "\n  Fail ") {
		t.Error("a binary Windows won't start doesn't end the install with Fail")
	}
	if refused < 0 || !strings.Contains(between[refused:], "\n  Fail ") {
		t.Error("a refused state folder doesn't end the install with Fail")
	}
}

// install.ps1 and uninstall.ps1 start the connector as .NET starts a program, never by
// PowerShell's call operator, which PowerShell 7 fails the first time a process whose
// console is gone runs a program.
func TestPS1ScriptsStartTheConnectorWithoutTheCallOperator(t *testing.T) {
	call := regexp.MustCompile(`&\s*\$\w+`)
	for _, name := range []string{"install.ps1", "uninstall.ps1"} {
		b, err := os.ReadFile(name)
		if err != nil {
			t.Fatal(err)
		}
		if m := call.FindString(string(b)); m != "" || !strings.Contains(string(b), "[Diagnostics.Process]::Start(") {
			t.Errorf("%s starts a program with %q, not as .NET starts one", name, m)
		}
	}
	// install.ps1's build from source takes go only as a program, where it checks for Go and
	// where it runs it. What it reads can fail only before it moves into the script's
	// folder, so a failure leaves the person where they were. go's output is dropped, and
	// its errors reach the person.
	b, err := os.ReadFile("install.ps1")
	if err != nil {
		t.Fatal(err)
	}
	s := strings.ReplaceAll(string(b), "\r\n", "\n")
	for what, want := range map[string]string{
		"checks for Go as a program": "(Get-Command go -CommandType Application -ErrorAction SilentlyContinue)",
		"reads go and the tags before it moves into the script's folder": "\n  $go = (Get-Command go -CommandType Application | Select-Object -First 1).Path\n" +
			"  # The release's tags, from connector/build-tags.\n" +
			"  $tags = Get-Content (Join-Path $PSScriptRoot 'build-tags')\n" +
			"  Push-Location $PSScriptRoot\n  try { ",
		"drops go's output": "try { $null = Invoke-Program $go \"build ",
	} {
		if !strings.Contains(s, want) {
			t.Errorf("install.ps1 no longer %s: want %q", what, want)
		}
	}
}

// The scheduled task's every-minute trigger starts long ago, not at the clock's time at
// install: with that clock ahead and set right later, Task Scheduler wouldn't start a
// stopped or updated connector again until the time it had shown.
func TestInstallPS1RetriesWhateverTheClockSaid(t *testing.T) {
	if runtime.GOOS != "windows" {
		t.Skip("the trigger is made by Windows' own cmdlet")
	}
	b, err := os.ReadFile("install.ps1")
	if err != nil {
		t.Fatal(err)
	}
	line := regexp.MustCompile(`\$retry = [^\r\n]+`).FindString(string(b))
	out, err := exec.Command("powershell", "-NoProfile", "-Command", line+"; $retry.StartBoundary").CombinedOutput()
	if start := strings.TrimSpace(string(out)); err != nil || len(start) < 19 || start >= "2001" {
		t.Errorf("%s\nstarts at %q (%v), want 2000 or earlier", line, start, err)
	}
}

// The connector runs the welcome app from its own binary, so uninstall.ps1 doesn't take it
// for another program's use of that binary, and waits for it to end before the delete. While
// either still runs after the wait, it deletes nothing and says so.
func TestUninstallPS1KnowsTheWelcomeApp(t *testing.T) {
	b, err := os.ReadFile("uninstall.ps1")
	if err != nil {
		t.Fatal(err)
	}
	for _, want := range []string{" -and $_.CommandLine -notlike '*" + welcomeServe + "*' }", " -or $_.CommandLine -like '*" + welcomeServe + "*') }",
		"(Running); $i++) { Start-Sleep -Milliseconds 200 }\nif (Running) { Fail 'The connector is still stopping, so nothing was deleted. Run this again in a moment. If it says this again, restart the PC, then run it again.' }\n"} {
		if strings.Count(strings.ReplaceAll(string(b), "\r\n", "\n"), want) != 1 {
			t.Errorf("uninstall.ps1 lacks %q", want)
		}
	}
}

// On Windows, install.ps1 keeps the uninstall script in a folder under Program Files that
// only administrators can use, the updater's uninstallFolderName: read from the system,
// checked by identifier, and given the script before the task is touched. Its refusal
// picks the name to rename the folder to by testing each candidate's path alone, never
// listing the folder. uninstall.ps1 removes the script and the folder only with --purge,
// after the state folder, or alone when the state folder is already gone, and its last
// line names the script only after checking that it's gone. Every "removed" or "deleted"
// line prints only when what it names is gone, and Remove-Entries, which every folder
// goes through, reads each item again before acting and clears only ReadOnly. Both refuse a 32-bit
// PowerShell, which is given Program Files (x86), and neither removes a folder with
// Remove-Item -Recurse. The scripts are read with LF line endings.
func TestWindowsScriptsKeepTheUninstallScriptUnderProgramFiles(t *testing.T) {
	read := func(name string) string {
		b, err := os.ReadFile(name)
		if err != nil {
			t.Fatal(err)
		}
		return strings.ReplaceAll(string(b), "\r\n", "\n")
	}
	install, uninstall := read("install.ps1"), read("uninstall.ps1")
	for name, src := range map[string]string{"install.ps1": install, "uninstall.ps1": uninstall} {
		for _, want := range []string{"[Environment]::GetFolderPath('ProgramFiles')", "'" + uninstallFolderName + "'", "-not [Environment]::Is64BitProcess"} {
			if !strings.Contains(src, want) {
				t.Errorf("%s doesn't hold %s", name, want)
			}
		}
		if regexp.MustCompile(`(?im)^[^#\n]*Remove-Item\b[^#\n]*-Recurse`).MatchString(src) {
			t.Errorf("%s removes a folder with Remove-Item -Recurse", name)
		}
	}
	start := strings.Index(install, "GetFolderPath('ProgramFiles')")
	copied := regexp.MustCompile(`Copy-Item [^\n]*'uninstall\.ps1'[^\n]*\$kept`).FindStringIndex(install)
	disable := strings.Index(install, "Disable-ScheduledTask")
	if start < 0 || copied == nil || copied[0] < start || disable < copied[0] {
		t.Fatal("install.ps1 doesn't copy uninstall.ps1 into its folder under Program Files before it touches the task")
	}
	block := install[start:copied[0]]
	for _, check := range []string{"GetOwner([Security.Principal.SecurityIdentifier])", "GetAccessRules($true, $true, [Security.Principal.SecurityIdentifier])"} {
		if !strings.Contains(block, check) {
			t.Errorf("install.ps1 doesn't check the uninstall script's folder with %s", check)
		}
	}
	if name := regexp.MustCompile(`(?i)BUILTIN\\|NT AUTHORITY\\|NTAccount|\.Owner\b`).FindString(block); name != "" {
		t.Errorf("install.ps1 checks the uninstall script's folder by the name %q, not an identifier", name)
	}
	fail := regexp.MustCompile(`(?s)\nfunction FailKept \{\n(.*?)\n\}\n`).FindStringSubmatch(install)
	if fail == nil || !regexp.MustCompile(`for \([^\n]*Test-Path -LiteralPath \(\[IO\.Path\]::Combine\(\$programFiles, \$asideName\)\)[^\n]*\{ \$asideName = "Ovenlight Connector\.old\$n" \}`).MatchString(fail[1]) {
		t.Error("install.ps1's refusal doesn't pick the folder's new name by testing each name in Program Files")
	} else if found := regexp.MustCompile(`(?i)Get-ChildItem|Get-Item\b|\bdir\b|\bls\b|GetFiles|GetDirectories|Enumerate|Test-Path[^\n]*\$kept`).FindString(fail[1]); found != "" {
		t.Errorf("install.ps1's refusal looks in the kept folder with %s", found)
	}
	purge := strings.Index(uninstall, "if ($args -contains '--purge') {")
	support := strings.Index(uninstall, "\n    if ($isLink) { Remove-Entries $state } elseif (-not ($left -or $others)) { Remove-Empty $support }\n")
	plain := strings.Index(uninstall[purge+1:], "\n} else {") + purge + 1
	first := strings.Index(uninstall, "$keptScript = Join-Path $kept 'uninstall.ps1'\n")
	if guard := strings.Index(uninstall, "if (Test-Path -LiteralPath $support) {"); guard < purge || support < guard || first < support || !strings.Contains(uninstall[support:first], "\n  }\n") {
		t.Error("uninstall.ps1 --purge doesn't skip the state folder when it's already gone")
	}
	for _, name := range []string{"uninstall.ps1", "uninstall.ps1.next", "ovenlight.download"} {
		removal := "(Join-Path $kept '" + name + "')"
		if name == "uninstall.ps1" {
			removal = "-LiteralPath $keptScript, "
		}
		at := strings.Index(uninstall, removal)
		if purge < 0 || support < purge || at < support || plain < at || strings.Count(uninstall, removal) != 1 {
			t.Errorf("uninstall.ps1 doesn't remove %s from its folder under Program Files only with --purge, after the state folder", name)
		}
	}
	if folder := strings.Index(uninstall, "[IO.Directory]::Delete($kept)"); folder < support || plain < folder {
		t.Error("uninstall.ps1 doesn't remove the uninstall script's folder only with --purge, after the state folder")
	}
	// Every folder goes through Remove-Entries, defined before the copies step that first
	// calls it, and nothing calls Directory.Delete recursively.
	walker := strings.Index(uninstall, "\nfunction Remove-Entries($items) {\n")
	copies := strings.Index(uninstall, "\ntry { Remove-Copies $support } catch { $copiesLeft = $true }\n")
	if walker < 0 || copies < walker || copies > purge {
		t.Error("uninstall.ps1 doesn't remove the copies once Remove-Entries is defined")
	}
	if recursive := regexp.MustCompile(`(?m)^[^#\n]*\[IO\.Directory\]::Delete\([^\n]*, *\$true\)`).FindString(uninstall); recursive != "" {
		t.Errorf("uninstall.ps1 deletes a folder recursively: %s", strings.TrimSpace(recursive))
	}
	claim := regexp.MustCompile(`(?m)^.*Write-Output '[^\n]*the uninstall script'$`).FindAllStringIndex(uninstall, -1)
	gone := strings.Index(uninstall, "\n  $scriptGone = $keptScript -and -not (Test-Path -LiteralPath $keptScript)\n")
	checked := "\n  } elseif ($left) {\n    # What couldn't be deleted stopped the rest, and is named above.\n  } elseif ($linked) {\n    Write-Output 'deleted the connector''s other data on this computer'\n  } elseif ($scriptGone) {\n"
	if at := strings.Index(uninstall, checked); len(claim) != 1 || gone < first || at < gone || claim[0][0] != at+len(checked) {
		t.Error("uninstall.ps1 --purge names the uninstall script as deleted without checking that it's gone")
	}
	// No "deleted ..." line prints when the state folder was a link to a folder the purge
	// couldn't reach: both come after the branch for that case. The branch for a folder it
	// couldn't read is checked below, with the lines it picks from.
	unreached := strings.Index(uninstall, "($unreached) {\n")
	if deleted := strings.Index(uninstall[purge+1:], "Write-Output 'deleted ") + purge + 1; unreached < 0 || unreached < gone || deleted < unreached || strings.Index(uninstall, checked) < unreached {
		t.Error("uninstall.ps1 --purge can print a deleted line when the state folder's link led to a folder it couldn't reach")
	}
	// A folder that couldn't be read is named by the target. One that couldn't be reached
	// is named by the target when Windows gave one, and by the link itself when it didn't,
	// by a flag set before the fallback that fills the slot.
	known, fallback := strings.Index(uninstall, "\n      $targetKnown = [bool]$leadsTo\n"), strings.Index(uninstall, "\n      if (-not $leadsTo) { $leadsTo = $support }\n")
	if known < 0 || fallback < known || strings.Contains(uninstall[known+1:fallback], "$leadsTo =") ||
		!regexp.MustCompile(`\n  if \(\$denied\) \{\n    Write-Output \('the state folder was a link to "\{0\}", which couldn''t be read[^\n]*' -f \$leadsTo\)\n  \} elseif \(\$unreached\) \{\n    if \(\$targetKnown\) \{\n      Write-Output \('the state folder was a link to "\{0\}", which couldn''t be reached[^\n]*' -f \$leadsTo\)\n    \} else \{\n      Write-Output \('the state folder "\{0\}" was a link to a folder [^\n]*' -f \$leadsTo\)\n    \}\n  \} elseif \(\$left\) \{\n`).MatchString(uninstall) {
		t.Error("uninstall.ps1 --purge doesn't pick the line for a link it couldn't read or reach by what it found and whether Windows gave the target")
	}
	// The link's target is read in the forms Windows gives: a share as UNC\..., a volume
	// by its name as Volume{...}\..., and one leading \ for the link's own drive root,
	// each before a relative one is joined to the link's folder.
	if read := regexp.MustCompile(`(?s)\n      \$leadsTo = try \{\n(.*?)\n      \} catch \{ \$null \}\n`).FindStringSubmatch(uninstall); read == nil {
		t.Error("uninstall.ps1 --purge doesn't read the link's target in a try { ... } catch { $null } block")
	} else {
		joined := strings.Index(read[1], "[IO.Path]::Combine([IO.Path]::GetDirectoryName($support), $to)")
		for _, form := range []string{
			`if ($to -like 'UNC\*') { '\\' + $to.Substring(4) }`,
			`elseif ($to -like 'Volume{*') { '\\?\' + $to }`,
			`elseif ($to -match '^\\(?!\\)') { [IO.Path]::GetPathRoot($support).TrimEnd('\') + $to }`,
		} {
			if at := strings.Index(read[1], form); at < 0 || joined < at {
				t.Errorf("uninstall.ps1 --purge doesn't read the link's target as %s before joining a relative one", form)
			}
		}
	}
	// The listing through the link decides: refused while the folder is there, the folder
	// couldn't be read; refused while it isn't, failing otherwise, or empty while it isn't
	// there, it couldn't be reached. Only a link with a target can count as read-refused,
	// and Test-Path on the target is read once, after the listing.
	// Any other error from that listing counts as unreached, so it doesn't stop the purge.
	if !strings.Contains(uninstall, " catch [IO.IOException] { $unreached = $true } catch { $unreached = $true }\n") {
		t.Error("uninstall.ps1 --purge stops on a listing error that's neither refused nor an IOException")
	}
	listing := strings.Index(uninstall, "\n      $inside = try { @(Get-ChildItem -Force -LiteralPath $support) } catch [UnauthorizedAccessException] { $denied = $true } catch [IO.IOException] { $unreached = $true } catch { $unreached = $true }\n"+
		"      $found = $targetKnown -and (Test-Path -LiteralPath $leadsTo)\n"+
		"      if ($denied -and -not $found) { $denied = $false; $unreached = $true }\n"+
		"      elseif (-not ($denied -or $unreached) -and $inside.Count -eq 0 -and $targetKnown -and -not $found) { $unreached = $true }\n")
	if listing < known || strings.Count(uninstall, "Test-Path -LiteralPath $leadsTo") != 1 || strings.Count(uninstall[purge:listing], "$unreached = ") != 1 || strings.Count(uninstall[purge:listing], "$denied = ") != 1 {
		t.Error("uninstall.ps1 --purge doesn't decide from the listing through the link whether it read or reached the folder")
	}
	// The copies' line names them only when they're gone.
	if line := strings.Index(uninstall, "\n} else {\n  Write-Output \"removed $task and the Keep Warm copies\"\n}\n"); copies < 0 || line < copies || line > purge || !strings.Contains(uninstall[copies:line], "\nif ($copiesLeft) {\n") || !strings.Contains(uninstall[copies:line+1], "\n} elseif ($linked) {\n  Write-Output \"removed $task\"\n") {
		t.Error("uninstall.ps1 names the Keep Warm copies as removed without checking that they're gone")
	}
	// The walker reads each item's attributes again before acting, and clears only
	// ReadOnly, on links too.
	if body := regexp.MustCompile(`(?s)\nfunction Remove-Entries\(\$items\) \{\n(.*?)\n\}\n`).FindStringSubmatch(uninstall); body == nil {
		t.Error("uninstall.ps1 has no Remove-Entries walker")
	} else {
		clear := regexp.MustCompile(`(?m)^.*\.Attributes = .*$`).FindAllString(body[1], -1)
		if len(clear) != 1 || !strings.Contains(clear[0], "$attributes -band -bnot [IO.FileAttributes]::ReadOnly") || strings.Contains(clear[0], "ReparsePoint") || strings.Contains(clear[0], "$link") {
			t.Errorf("uninstall.ps1's walker doesn't clear only ReadOnly, links included: %q", clear)
		}
		if refresh, read := strings.Index(body[1], "$item.Refresh()\n    $attributes = $item.Attributes\n"), strings.Index(body[1], ".Attributes"); refresh < 0 || read < refresh {
			t.Error("uninstall.ps1's walker acts on the attributes the listing gave, not ones read again")
		}
	}
	// The line about a kept folder that stays comes after the "deleted ..." lines.
	if stays := strings.Index(uninstall, "if ($keptStays) { Write-Output"); stays < 0 || stays < strings.LastIndex(uninstall[:plain], "Write-Output 'deleted ") {
		t.Error("uninstall.ps1 --purge doesn't print the kept folder's line after the deleted line")
	}
}

// uninstall.ps1 --purge removes the state folder, or the link at its name: a link to a
// folder is removed once that folder is emptied, by a volume's name, a local share or the
// drive's root too, and a link whose folder is gone or can't be listed is removed as it
// is, so a reinstall starts clean, with a line naming that folder in place of the deleted
// line. Read-only files, folders and links go too, the state folder's own
// name included, and nothing a link leads to is changed. Then the kept uninstall script
// goes, and its folder unless something else is in it, and the last line names the script
// only once it's gone. The plain uninstall removes the binary with the notices beside it,
// and names the copies as removed only once they're gone. The test runs the purge block,
// or the plain uninstall's removals, alone, in each PowerShell here, with a temporary
// folder in place of Program Files.
func TestUninstallPS1PurgeRemovesTheStateFolderOrItsLink(t *testing.T) {
	if runtime.GOOS != "windows" {
		t.Skip("uninstall.ps1 runs in PowerShell")
	}
	b, err := os.ReadFile("uninstall.ps1")
	if err != nil {
		t.Fatal(err)
	}
	src := strings.ReplaceAll(string(b), "\r\n", "\n")
	const programFiles = "[Environment]::GetFolderPath('ProgramFiles')"
	start := strings.Index(src, "if ($args -contains '--purge') {")
	end := strings.Index(src[start+1:], "\n} else {") + start + 1
	if start < 0 || end < start || strings.Count(src[start:end], programFiles) != 1 {
		t.Fatal("uninstall.ps1's purge block isn't an if ($args -contains '--purge') { ... } else { reading Program Files once")
	}
	// The plain uninstall's copies step with its line, or an older script's one-line step
	// and the line after it, and what both steps call: the walker, what the connector writes
	// and the functions that delete it.
	copies := ""
	if at := strings.Index(src, "\n$copies = Join-Path $support 'copies'\n"); at >= 0 && at < start {
		copies = src[at:start]
	} else if copies = regexp.MustCompile(`(?m)^try \{[^\n]*'copies'[^\n]*\} catch \{\}(?:\nWrite-Output "removed [^\n]*)?$`).FindString(src); copies == "" {
		t.Fatal("uninstall.ps1 has no copies step")
	}
	walker := regexp.MustCompile(`(?s)\nfunction Remove-Entries\(\$items\) \{\n.*?\n(\$copies = )`).FindString(src)
	walker = strings.TrimSuffix(walker, "$copies = ")
	// The plain uninstall's removal of the binary and what goes with it.
	binaries := regexp.MustCompile(`(?m)^Remove-Item -Force -ErrorAction SilentlyContinue \$bin,[^\n]*(?:\n  [^\n]*)*`).FindString(src)
	if binaries == "" {
		t.Fatal("uninstall.ps1 has no Remove-Item ... $bin, ... step")
	}
	quote := func(s string) string { return "'" + strings.ReplaceAll(s, "'", "''") + "'" }
	absent := func(t *testing.T, path string) {
		t.Helper()
		if _, err := os.Lstat(path); !errors.Is(err, fs.ErrNotExist) {
			t.Errorf("%s is still there (%v)", path, err)
		}
	}
	readOnly := func(path string) bool {
		info, err := os.Lstat(path)
		return err == nil && info.Mode().Perm()&0o200 == 0
	}
	// readOnlyLink makes a link read-only and checks that this set the link's own entry,
	// leaving what it leads to as it was, then makes that read-only too.
	readOnlyLink := func(t *testing.T, link, target string) {
		t.Helper()
		if err := os.Chmod(link, 0o400); err != nil {
			t.Fatal(err)
		}
		if !readOnly(link) || readOnly(target) {
			t.Fatalf("setting ReadOnly on %s didn't set it on the link alone (link %v, what it leads to %v)", link, readOnly(link), readOnly(target))
		}
		if err := os.Chmod(target, 0o400); err != nil {
			t.Fatal(err)
		}
	}
	// unreached checks the purge's output when the state folder's link led to moved, gone.
	unreached := func(t *testing.T, moved, out string) {
		t.Helper()
		out = "\n" + strings.ReplaceAll(out, "\r\n", "\n")
		if strings.Contains(out, "\ndeleted ") || !strings.Contains(out, "\nthe state folder was a link to \""+moved+"\", which couldn't be reached, ") {
			t.Errorf("the purge doesn't name %s as not reached in place of the deleted line:\n%s", moved, out)
		}
	}
	// emptied checks the purge's output when the state folder's link led to moved, which
	// held only the connector's files.
	emptied := func(t *testing.T, moved, kept, out string) {
		t.Helper()
		absent(t, moved)
		if !strings.Contains(out, "deleted node state") {
			t.Errorf("the purge doesn't say it deleted the state:\n%s", out)
		}
		absent(t, kept)
	}
	// junctions fills the state folder, then moves the folders with these names in it
	// elsewhere, with a junction to each in its place. junctionsStay checks that the purge
	// names each and leaves what it leads to, and copiesStay the plain uninstall.
	elsewhere := func(moved, name string) string {
		return filepath.Join(moved, strings.ReplaceAll(name, "/", "-"))
	}
	junctions := func(names ...string) func(t *testing.T, support, moved, kept string) {
		return func(t *testing.T, support, moved, kept string) {
			writeAll(t, support)
			for _, name := range names {
				from, to := filepath.Join(support, filepath.FromSlash(name)), elsewhere(moved, name)
				if err := errors.Join(os.MkdirAll(moved, 0o700), os.Rename(from, to), plantLink(to, from)); err != nil {
					t.Fatal(err)
				}
			}
		}
	}
	// staysNamed is whether the script's output names link as staying: the same junction,
	// whether by the path it was made at or by its long one, as where TEMP is an 8.3 name.
	staysNamed := func(link, out string) bool {
		want, err := os.Lstat(link)
		return err == nil && slices.ContainsFunc(regexp.MustCompile(`"([^"\r\n]+)" is a link to another folder, so nothing in it was deleted\.`).FindAllStringSubmatch(out, -1), func(m []string) bool {
			got, err := os.Lstat(m[1])
			return err == nil && os.SameFile(want, got)
		})
	}
	named := func(t *testing.T, moved, out string, names []string) {
		t.Helper()
		for _, name := range names {
			if len(filesIn(t, elsewhere(moved, name))) == 0 {
				t.Errorf("what the junction at %s leads to was emptied", name)
			}
			if link := filepath.Join(filepath.Dir(moved), "ovenlight", filepath.FromSlash(name)); !staysNamed(link, out) {
				t.Errorf("the script doesn't name the junction at %s as staying:\n%s", name, out)
			}
		}
	}
	junctionsStay := func(names ...string) func(t *testing.T, moved, kept, out string) {
		return func(t *testing.T, moved, kept, out string) {
			named(t, moved, out, names)
			if strings.Contains(out, "deleted node state") || !strings.Contains(out, "deleted the connector's other data on this computer") {
				t.Errorf("the purge doesn't say that only the rest is gone:\n%s", out)
			}
			absent(t, filepath.Join(filepath.Dir(moved), "ovenlight", "ovenlight.log"))
			absent(t, kept)
		}
	}
	copiesStay := func(name string) func(t *testing.T, moved, kept, out string) {
		return func(t *testing.T, moved, kept, out string) {
			named(t, moved, out, []string{name})
			if strings.Contains(out, "and the Keep Warm copies") {
				t.Errorf("the uninstall says it removed the copies:\n%s", out)
			}
		}
	}
	inside := []string{"nodes/coach", "nodes/recipes/certs", "logs", "policy-backups", "feedback"}
	shells := []string{"powershell"}
	if _, err := exec.LookPath("pwsh"); err == nil {
		shells = append(shells, "pwsh")
	}
	// Each case lays out the state folder's name (support), a folder elsewhere (moved) and
	// the kept folder, then checks what the purge left and printed besides support and the
	// kept script. A "plain uninstall" case runs the binaries' and the copies' steps
	// instead of the purge.
	cases := []struct {
		name  string
		setup func(t *testing.T, support, moved, kept string)
		check func(t *testing.T, moved, kept, out string)
	}{
		{"folder", func(t *testing.T, support, moved, kept string) {
			fill(t, support)
		}, func(t *testing.T, moved, kept, out string) { absent(t, kept) }},
		{"everything the connector writes", func(t *testing.T, support, moved, kept string) {
			writeAll(t, support)
		}, func(t *testing.T, moved, kept, out string) { absent(t, kept) }},
		{"other files through a junction", func(t *testing.T, support, moved, kept string) {
			writeAll(t, moved)
			writeOthers(t, moved)
			if err := plantLink(moved, support); err != nil {
				t.Fatal(err)
			}
		}, func(t *testing.T, moved, kept, out string) {
			if got := filesIn(t, moved); !slices.Equal(got, otherFiles) {
				t.Errorf("left %q, want %q", got, otherFiles)
			}
			if !strings.Contains(out, "other files stay in \""+moved+"\"") {
				t.Errorf("the purge doesn't say that other files stay:\n%s", out)
			}
			absent(t, kept)
		}},
		{"junctions inside", junctions(inside...), junctionsStay(inside...)},
		{"junctions inside: nodes", junctions("nodes"), junctionsStay("nodes")},
		{"gone", func(t *testing.T, support, moved, kept string) {},
			func(t *testing.T, moved, kept, out string) { absent(t, kept) }},
		{"read-only junction", func(t *testing.T, support, moved, kept string) {
			fill(t, moved)
			if err := plantLink(moved, support); err != nil {
				t.Fatal(err)
			}
			readOnlyLink(t, support, moved)
		}, func(t *testing.T, moved, kept, out string) {
			// Windows may keep a read-only folder, empty.
			entries, err := os.ReadDir(moved)
			if len(entries) != 0 {
				t.Errorf("the linked folder holds %d entries", len(entries))
			}
			if err == nil && !readOnly(moved) {
				t.Error("the read-only folder the junction leads to was made writable")
			}
			if !strings.Contains(out, "deleted node state") {
				t.Errorf("the purge doesn't say it deleted the state:\n%s", out)
			}
			absent(t, kept)
		}},
		// The folder is empty, so the listing alone can't show it was reached: only the
		// target read as the volume's name finds it.
		{"junction by the volume's name to an empty folder", func(t *testing.T, support, moved, kept string) {
			if err := os.Mkdir(moved, 0o700); err != nil {
				t.Fatal(err)
			}
			probe := filepath.Join(moved, "probe")
			if err := os.WriteFile(probe, nil, 0o600); err != nil {
				t.Fatal(err)
			}
			root := filepath.VolumeName(moved) + `\`
			name, err := exec.Command("mountvol", root, "/L").Output()
			volume := strings.TrimSpace(string(name))
			if err != nil || !strings.HasPrefix(volume, `\\?\Volume{`) || !strings.HasSuffix(volume, `\`) {
				t.Fatalf("mountvol %s /L: %v: %q", root, err, name)
			}
			if err := plantLink(volume+strings.TrimPrefix(moved, root), support); err != nil {
				t.Fatal(err)
			}
			if entries, err := os.ReadDir(support); err != nil || len(entries) == 0 {
				t.Fatalf("the junction to %s doesn't lead to the folder (%d entries, %v)", volume, len(entries), err)
			}
			if err := os.Remove(probe); err != nil {
				t.Fatal(err)
			}
		}, func(t *testing.T, moved, kept, out string) { emptied(t, moved, kept, out) }},
		{"symbolic link through a local share", func(t *testing.T, support, moved, kept string) {
			fill(t, moved)
			drive := filepath.VolumeName(moved)
			share := `\\localhost\` + strings.TrimSuffix(drive, ":") + "$" + strings.TrimPrefix(moved, drive)
			if _, err := os.ReadDir(share); err != nil {
				t.Skipf("this account can't read the local share %s: %v", share, err)
			}
			if err := os.Symlink(share, support); err != nil {
				t.Skipf("this account can't make a symbolic link: %v", err)
			}
			if entries, err := os.ReadDir(support); err != nil || len(entries) == 0 {
				t.Skipf("Windows doesn't follow a symbolic link to a share here (%d entries, %v)", len(entries), err)
			}
		}, func(t *testing.T, moved, kept, out string) { emptied(t, moved, kept, out) }},
		{"symbolic link from the drive's root", func(t *testing.T, support, moved, kept string) {
			fill(t, moved)
			drive := filepath.VolumeName(moved)
			if out, err := exec.Command("cmd", "/c", "mklink", "/D", support, strings.TrimPrefix(moved, drive)).CombinedOutput(); err != nil {
				t.Skipf("this account can't make a symbolic link: %v: %s", err, out)
			}
			if entries, err := os.ReadDir(support); err != nil || len(entries) == 0 {
				t.Fatalf("the link doesn't lead to the folder (%d entries, %v)", len(entries), err)
			}
			// PowerShell runs from another drive, where that path leads nowhere.
			other := ""
			for c := 'Z'; c >= 'D' && other == ""; c-- {
				if _, err := os.Stat(string(c) + `:\`); errors.Is(err, fs.ErrNotExist) {
					other = string(c) + ":"
				}
			}
			if other == "" {
				t.Skip("no drive letter is free")
			}
			if out, err := exec.Command("subst", other, t.TempDir()).CombinedOutput(); err != nil {
				t.Skipf("subst %s: %v: %s", other, err, out)
			}
			t.Cleanup(func() { exec.Command("subst", other, "/D").Run() })
			t.Chdir(other + `\`)
		}, func(t *testing.T, moved, kept, out string) { emptied(t, moved, kept, out) }},
		{"junction to a folder it can't list", func(t *testing.T, support, moved, kept string) {
			fill(t, moved)
			if err := plantLink(moved, support); err != nil {
				t.Fatal(err)
			}
			me, err := user.Current()
			if err != nil {
				t.Fatal(err)
			}
			who := "*" + me.Uid // on Windows, the account's SID
			if out, err := exec.Command("icacls", moved, "/deny", who+":(RD)").CombinedOutput(); err != nil {
				t.Fatalf("icacls /deny: %v: %s", err, out)
			}
			t.Cleanup(func() { exec.Command("icacls", moved, "/remove:d", who).Run() })
			if _, err := os.ReadDir(support); !errors.Is(err, fs.ErrPermission) {
				t.Fatalf("the folder can still be listed through the junction (%v)", err)
			}
		}, func(t *testing.T, moved, kept, out string) {
			if entries, err := os.ReadDir(moved); err == nil || len(entries) != 0 {
				t.Errorf("the folder can be listed (%d entries, %v), so this case shows nothing", len(entries), err)
			}
			if _, err := os.Stat(filepath.Join(moved, "ovenlight.log")); err != nil {
				t.Errorf("something in the folder that couldn't be listed was deleted: %v", err)
			}
			absent(t, kept)
			out = "\n" + strings.ReplaceAll(out, "\r\n", "\n")
			if strings.Contains(out, "\ndeleted ") || !strings.Contains(out, "\nthe state folder was a link to \""+moved+"\", which couldn't be read, ") {
				t.Errorf("the purge doesn't name %s as not read in place of the deleted line:\n%s", moved, out)
			}
		}},
		{"junction to a folder that's gone", func(t *testing.T, support, moved, kept string) {
			if err := os.Mkdir(moved, 0o700); err != nil {
				t.Fatal(err)
			}
			if err := plantLink(moved, support); err != nil {
				t.Fatal(err)
			}
			if err := os.Remove(moved); err != nil {
				t.Fatal(err)
			}
		}, func(t *testing.T, moved, kept, out string) {
			absent(t, moved)
			absent(t, kept)
			unreached(t, moved, out)
		}},
		{"symbolic link to a folder that's gone", func(t *testing.T, support, moved, kept string) {
			if err := os.Mkdir(moved, 0o700); err != nil {
				t.Fatal(err)
			}
			// A folder's symbolic link, made while the folder is there.
			if err := os.Symlink(moved, support); err != nil {
				t.Skipf("this account can't make a symbolic link: %v", err)
			}
			if err := os.Remove(moved); err != nil {
				t.Fatal(err)
			}
		}, func(t *testing.T, moved, kept, out string) {
			absent(t, moved)
			absent(t, kept)
			unreached(t, moved, out)
		}},
		{"kept folder holding something else", func(t *testing.T, support, moved, kept string) {
			fill(t, support)
			if err := os.WriteFile(filepath.Join(kept, "other.txt"), nil, 0o600); err != nil {
				t.Fatal(err)
			}
		}, func(t *testing.T, moved, kept, out string) {
			if _, err := os.Stat(filepath.Join(kept, "other.txt")); err != nil {
				t.Error(err)
			}
			if !strings.Contains(strings.ReplaceAll(out, "\r\n", "\n"), "and the uninstall script\nkept \""+kept+"\", since ") {
				t.Errorf("the purge doesn't name the kept folder after the deleted line:\n%s", out)
			}
		}},
		{"read-only state folder, entries and junction out", func(t *testing.T, support, moved, kept string) {
			fill(t, support)
			fill(t, moved)
			out := filepath.Join(support, "nodes", "out")
			if err := plantLink(moved, out); err != nil {
				t.Fatal(err)
			}
			readOnlyLink(t, out, moved)
			for _, name := range []string{filepath.Join(support, "ovenlight.log"), filepath.Join(support, "nodes", "coach", "tailscaled.state"), filepath.Join(support, "nodes", "coach"), support, filepath.Join(moved, "ovenlight.log")} {
				if err := os.Chmod(name, 0o400); err != nil {
					t.Fatal(err)
				}
			}
		}, func(t *testing.T, moved, kept, out string) {
			// What the junction leads to stays as it was, read-only folder and file and all.
			if !readOnly(moved) || !readOnly(filepath.Join(moved, "ovenlight.log")) {
				t.Error("the read-only folder or file the junction leads to was made writable")
			}
			if _, err := os.Stat(filepath.Join(moved, "nodes", "coach", "tailscaled.state")); err != nil {
				t.Error(err)
			}
			// The junction stays and is named, and the rest of the state folder is gone.
			support := filepath.Join(filepath.Dir(moved), "ovenlight")
			link := filepath.Join(support, "nodes", "out")
			if !staysNamed(link, out) {
				t.Errorf("the purge doesn't leave and name the junction at %s:\n%s", link, out)
			}
			absent(t, filepath.Join(support, "ovenlight.log"))
			absent(t, filepath.Join(support, "nodes", "coach"))
			absent(t, kept)
		}},
		{"kept script held open", func(t *testing.T, support, moved, kept string) {
			fill(t, support)
			// Go opens a file without letting it be deleted while it's open.
			f, err := os.Open(filepath.Join(kept, "uninstall.ps1"))
			if err != nil {
				t.Fatal(err)
			}
			t.Cleanup(func() { f.Close() })
		}, func(t *testing.T, moved, kept, out string) {
			if _, err := os.Stat(filepath.Join(kept, "uninstall.ps1")); err != nil {
				t.Fatalf("the kept script went (%v), so this case shows nothing", err)
			}
			if strings.Contains(out, "and the uninstall script") || !strings.Contains(out, "\ncouldn't delete the uninstall script in \""+kept+"\": ") {
				t.Errorf("the purge doesn't say the uninstall script stayed in its folder:\n%s", out)
			}
		}},
		{"plain uninstall: read-only copies and a junction out", func(t *testing.T, support, moved, kept string) {
			fill(t, support)
			fill(t, moved)
			page := filepath.Join(support, "copies", "coach", "bodies", "index.html")
			if err := os.MkdirAll(filepath.Dir(page), 0o700); err != nil {
				t.Fatal(err)
			}
			if err := os.WriteFile(page, []byte("x"), 0o600); err != nil {
				t.Fatal(err)
			}
			if err := plantLink(moved, filepath.Join(support, "copies", "coach", "bodies", "out")); err != nil {
				t.Fatal(err)
			}
			for _, name := range []string{page, filepath.Join(moved, "ovenlight.log")} {
				if err := os.Chmod(name, 0o400); err != nil {
					t.Fatal(err)
				}
			}
		}, func(t *testing.T, moved, kept, out string) {
			absent(t, filepath.Join(filepath.Dir(moved), "ovenlight", "copies"))
			// The rest of the state folder, what the junction leads to and the kept script stay.
			for _, name := range []string{filepath.Join(filepath.Dir(moved), "ovenlight", "ovenlight.log"), filepath.Join(moved, "nodes", "coach", "tailscaled.state"), filepath.Join(kept, "uninstall.ps1")} {
				if _, err := os.Stat(name); err != nil {
					t.Error(err)
				}
			}
			if info, err := os.Stat(filepath.Join(moved, "ovenlight.log")); err != nil || info.Mode().Perm()&0o200 != 0 {
				t.Errorf("the read-only file the junction leads to was changed (%v)", err)
			}
			if !strings.Contains(out, "removed task and the Keep Warm copies") {
				t.Errorf("the uninstall doesn't say it removed the copies:\n%s", out)
			}
		}},
		{"plain uninstall: a junction at copies", junctions("copies"), copiesStay("copies")},
		{"plain uninstall: a junction at an app's bodies", junctions("copies/coach/bodies"), copiesStay("copies/coach/bodies")},
		{"plain uninstall: the binary and the notices beside it", func(t *testing.T, support, moved, kept string) {
			if err := os.MkdirAll(filepath.Join(support, "bin"), 0o700); err != nil {
				t.Fatal(err)
			}
			for _, name := range []string{"ovenlight.exe", "LICENSE", "NOTICE", "THIRD_PARTY_NOTICES.txt"} {
				if err := os.WriteFile(filepath.Join(support, "bin", name), []byte("x"), 0o600); err != nil {
					t.Fatal(err)
				}
			}
		}, func(t *testing.T, moved, kept, out string) {
			for _, name := range []string{"ovenlight.exe", "LICENSE", "NOTICE", "THIRD_PARTY_NOTICES.txt"} {
				absent(t, filepath.Join(filepath.Dir(moved), "ovenlight", "bin", name))
			}
		}},
		{"plain uninstall: copies held open", func(t *testing.T, support, moved, kept string) {
			page := filepath.Join(support, "copies", "coach", "bodies", "index.html")
			if err := os.MkdirAll(filepath.Dir(page), 0o700); err != nil {
				t.Fatal(err)
			}
			if err := os.WriteFile(page, []byte("x"), 0o600); err != nil {
				t.Fatal(err)
			}
			f, err := os.Open(page)
			if err != nil {
				t.Fatal(err)
			}
			t.Cleanup(func() { f.Close() })
		}, func(t *testing.T, moved, kept, out string) {
			copies := filepath.Join(filepath.Dir(moved), "ovenlight", "copies")
			if _, err := os.Stat(copies); err != nil {
				t.Fatalf("the copies went (%v), so this case shows nothing", err)
			}
			if strings.Contains(out, "and the Keep Warm copies") || !strings.Contains(strings.ReplaceAll(out, "\r\n", "\n"), "removed task\ncouldn't delete all the Keep Warm copies, so \""+copies+"\" stays: ") {
				t.Errorf("the uninstall doesn't name the copies as staying in place of removing them:\n%s", out)
			}
		}},
	}
	for _, shell := range shells {
		for _, c := range cases {
			t.Run(shell+"/"+c.name, func(t *testing.T) {
				root := t.TempDir()
				support, moved, pf := filepath.Join(root, "ovenlight"), filepath.Join(root, "moved"), filepath.Join(root, "Program Files")
				kept := filepath.Join(pf, uninstallFolderName)
				if err := os.MkdirAll(kept, 0o700); err != nil {
					t.Fatal(err)
				}
				for _, name := range []string{"uninstall.ps1", "uninstall.ps1.next"} {
					if err := os.WriteFile(filepath.Join(kept, name), nil, 0o600); err != nil {
						t.Fatal(err)
					}
				}
				c.setup(t, support, moved, kept)
				script := filepath.Join(root, "purge.ps1")
				body := "$ErrorActionPreference = 'Stop'\n$task = 'task'\n$support = " + quote(support) + "\n$binDir = Join-Path $support 'bin'\n$bin = Join-Path $binDir 'ovenlight.exe'\n" + walker
				plain := strings.HasPrefix(c.name, "plain uninstall")
				if plain {
					body += binaries + "\n" + copies + "\n"
				} else {
					body += strings.Replace(src[start:end], programFiles, quote(pf), 1) + "\n}\n"
				}
				if err := os.WriteFile(script, []byte(body), 0o600); err != nil {
					t.Fatal(err)
				}
				out, err := exec.Command(shell, "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-File", script, "--purge").CombinedOutput()
				if err != nil {
					t.Fatalf("the script failed: %v\n%s", err, out)
				}
				if plain {
					c.check(t, moved, kept, string(out))
					return
				}
				if !strings.HasPrefix(c.name, "junctions inside") && !strings.HasSuffix(c.name, "entries and junction out") {
					absent(t, support)
				}
				if c.name != "kept script held open" {
					absent(t, filepath.Join(kept, "uninstall.ps1"))
				}
				absent(t, filepath.Join(kept, "uninstall.ps1.next"))
				c.check(t, moved, kept, string(out))
			})
		}
	}
}

// fill gives dir what a state folder holds: a file, and a folder with a file in it.
func fill(t *testing.T, dir string) {
	t.Helper()
	if err := os.MkdirAll(filepath.Join(dir, "nodes", "coach"), 0o700); err != nil {
		t.Fatal(err)
	}
	for _, name := range []string{"ovenlight.log", filepath.Join("nodes", "coach", "tailscaled.state")} {
		if err := os.WriteFile(filepath.Join(dir, name), []byte("x"), 0o600); err != nil {
			t.Fatal(err)
		}
	}
}

// sq quotes s for sh.
func sq(s string) string { return "'" + strings.ReplaceAll(s, "'", `'\''`) + "'" }

// Every build of the connector, the release's, both installers' from a checkout and the
// e2e's, takes its tags from connector/build-tags, so none can build without the ones that
// keep guests to the app. The e2e builds all go through buildConnector, which reads them,
// except TestUntaggedBuildRefusesToRun, whose build leaves the tags out on purpose to check
// that the connector refuses to run. The repo's shell scripts that build it read them too.
// The sources are read with LF line endings, whatever core.autocrlf made of the checkout.
func TestBuildsReadTheReleaseTags(t *testing.T) {
	// install.ps1 runs go as $go "build ...", its quotes escaped by backticks.
	build := regexp.MustCompile(`go "?build .*-tags [\x60"]*\$(\w+)[\x60"]* `)
	for _, name := range []string{"install.sh", "install.ps1", "../scripts/release-connector.sh"} {
		b, err := os.ReadFile(name)
		if err != nil {
			t.Fatal(err)
		}
		script := strings.ReplaceAll(string(b), "\r\n", "\n")
		lines := 0
		for _, line := range strings.Split(script, "\n") {
			if !regexp.MustCompile(`go "?build -`).MatchString(line) {
				continue
			}
			lines++
			m := build.FindStringSubmatch(line)
			if m == nil {
				t.Errorf("%s builds without -tags: %s", name, strings.TrimSpace(line))
				continue
			}
			if read := regexp.MustCompile(`(?m)^\s*\$?` + m[1] + ` ?= ?.*\bbuild-tags\b`); !read.MatchString(script) {
				t.Errorf("%s doesn't read $%s from build-tags", name, m[1])
			}
		}
		if lines == 0 {
			t.Errorf("%s has no go build line", name)
		}
	}
	e2e, err := filepath.Glob("e2e/*.go")
	if err != nil || len(e2e) == 0 {
		t.Fatalf("no e2e sources: %v", err)
	}
	helper := regexp.MustCompile(`(?s)\nfunc buildConnector\(.*?\n}\n`)
	untagged := regexp.MustCompile(`(?s)\nfunc TestUntaggedBuildRefusesToRun\(.*?\n}\n`)
	reads, refuses := false, false
	for _, name := range e2e {
		b, err := os.ReadFile(name)
		if err != nil {
			t.Fatal(err)
		}
		src := strings.ReplaceAll(string(b), "\r\n", "\n")
		if h := helper.FindString(src); h != "" {
			reads = strings.Contains(h, `"build-tags"`) && strings.Contains(h, `"-tags", tags`)
			src = strings.Replace(src, h, "", 1)
		}
		if u := untagged.FindString(src); u != "" {
			refuses = true
			src = strings.Replace(src, u, "", 1)
		}
		for _, line := range strings.Split(src, "\n") {
			if strings.Contains(line, `"go", "build"`) {
				t.Errorf("%s builds without -tags: %s", name, strings.TrimSpace(line))
			}
		}
	}
	if !reads {
		t.Error("e2e has no buildConnector building with the tags it reads from build-tags")
	}
	if !refuses {
		t.Error("e2e's TestUntaggedBuildRefusesToRun is missing, so its exemption from this check must go too")
	}
	// A script line that runs go build and names the connector folder passes its tags.
	goBuild := regexp.MustCompile(`\bgo(\s+-C\s+\S+)?\s+build\b`)
	tagged := regexp.MustCompile(`-tags "\$\(cat \S*build-tags"?\)"`)
	builds := 0
	err = filepath.WalkDir("..", func(path string, d fs.DirEntry, err error) error {
		if err != nil {
			return err
		}
		if d.IsDir() {
			if name := d.Name(); (strings.HasPrefix(name, ".") && path != "..") || name == "node_modules" || name == "build" || name == "out" {
				return filepath.SkipDir
			}
			return nil
		}
		if ext := filepath.Ext(path); ext != ".sh" && ext != ".zsh" && ext != ".bash" {
			return nil
		}
		b, err := os.ReadFile(path)
		if err != nil {
			return err
		}
		for _, line := range strings.Split(strings.ReplaceAll(string(b), "\r\n", "\n"), "\n") {
			line = strings.TrimSpace(line)
			if strings.HasPrefix(line, "#") || !goBuild.MatchString(line) || !strings.Contains(line, "connector") {
				continue
			}
			builds++
			if !tagged.MatchString(line) {
				t.Errorf("%s builds the connector without -tags \"$(cat build-tags)\": %s", path, line)
			}
		}
		return nil
	})
	if err != nil {
		t.Fatal(err)
	}
	if builds == 0 {
		t.Error("no shell script in the repo builds the connector, so the scan for its tags is blind")
	}
}

// build-tags holds the tags release-connector.sh says the connector needs, which checkstamp
// then holds every release binary to.
func TestBuildTagsHoldTheReleaseTags(t *testing.T) {
	b, err := os.ReadFile("build-tags")
	if err != nil {
		t.Fatal(err)
	}
	tags := "," + strings.TrimRight(string(b), "\r\n") + ","
	for _, tag := range []string{"ts_omit_webclient", "ts_omit_cachenetmap", "ts_omit_debug", "ts_omit_peerapiserver"} {
		if !strings.Contains(tags, ","+tag+",") {
			t.Errorf("build-tags (%q) has no %s", b, tag)
		}
	}
}
