package main

import (
	"crypto/sha256"
	"fmt"
	"io/fs"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"runtime"
	"slices"
	"strings"
	"testing"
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
	writeExec(t, filepath.Join(stubs, "launchctl"), "#!/bin/sh\n"+log+`case "$1" in
print) `+print+` ;;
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
			last := lines[max(0, len(lines)-4):]
			cmd := strings.TrimSuffix(strings.TrimPrefix(last[1], "  "), " welcome")
			if !strings.HasSuffix(cmd, "ovenlight") || !slices.Equal(last, installNext(cmd)) || strings.Contains(string(out), consoleDNS) {
				t.Errorf("install.sh doesn't end with its next steps:\n%s", out)
			}
			said := len(lines) > 4 && lines[len(lines)-5] == "the connector updates itself, at night, and sooner for a security fix. to turn that off: "+cmd+" update off"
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
		if script == "uninstall.sh" && !strings.HasSuffix(string(out), "\nyour tailnet is unchanged: your apps' nodes and any guests' devices stay there until you remove them in the Tailscale admin console (Machines)\n") {
			t.Errorf("uninstall.sh doesn't end by saying the tailnet is unchanged:\n%s", out)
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

// install.sh makes a state folder it doesn't find yours alone, and leaves one it finds as
// it is, open to everyone here, for the connector to judge and refuse at its start. Either
// way the service is installed.
func TestInstallLeavesTheStateFolderItFinds(t *testing.T) {
	if _, err := exec.LookPath("bash"); err != nil || runtime.GOOS == "windows" {
		t.Skip("needs bash, and a Mac or Linux")
	}
	for _, system := range []string{"Darwin", "Linux"} {
		for _, found := range []bool{false, true} {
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
			writeExec(t, filepath.Join(release, "ovenlight"), "#!/bin/sh\nexit 0\n")
			state := map[string]string{"Darwin": filepath.Join(home, "Library/Application Support/ovenlight"), "Linux": filepath.Join(home, ".local/state/ovenlight")}[system]
			if found {
				if err := os.MkdirAll(state, 0o700); err != nil {
					t.Fatal(err)
				}
				if err := os.Chmod(state, 0o777); err != nil {
					t.Fatal(err)
				}
			}
			log := `echo "$(basename "$0") $*" >> ` + sq(calls) + "\n"
			writeExec(t, filepath.Join(stubs, "uname"), "#!/bin/sh\necho "+system+"\n")
			stubID(t, stubs, "1000")
			writeExec(t, filepath.Join(stubs, "launchctl"), "#!/bin/sh\n"+log+"[ \"$1\" = print ] && exit 113\nexit 0\n")
			writeExec(t, filepath.Join(stubs, "systemctl"), "#!/bin/sh\n"+log+"[ \"$2\" = show-environment ] && echo "+sq("HOME="+home)+"\nexit 0\n")
			for _, name := range []string{"loginctl", "plutil", "xattr"} {
				writeExec(t, filepath.Join(stubs, name), "#!/bin/sh\nexit 0\n")
			}
			cmd := exec.Command("bash", filepath.Join(release, "install.sh"))
			cmd.Env = []string{"HOME=" + home, "PATH=" + stubs + ":/usr/bin:/bin", "LANG=C"}
			out, err := cmd.CombinedOutput()
			if err != nil {
				t.Fatalf("%s, folder found %v: %v\n%s", system, found, err, out)
			}
			start := map[string]string{"Darwin": "launchctl bootstrap ", "Linux": "systemctl --user enable "}[system]
			if got, _ := os.ReadFile(calls); !strings.Contains(string(got), start) {
				t.Errorf("%s, folder found %v: the service wasn't installed with %q:\n%s", system, found, start, got)
			}
			fi, err := os.Stat(state)
			if err != nil {
				t.Fatal(err)
			}
			if want := map[bool]os.FileMode{false: 0o700, true: 0o777}[found]; fi.Mode().Perm() != want {
				t.Errorf("%s, folder found %v: the state folder is %v, want %v", system, found, fi.Mode().Perm(), want)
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
// the welcome app, then a starter of your own. The first publish turns HTTPS on, so no line
// sends the person to the admin console for it.
func installNext(cmd string) []string {
	return []string{"next, try a welcome app on your phone (it adds one device to your Tailscale network):",
		"  " + cmd + " welcome", "or start your own app:", "  " + cmd + ` new "My App" --dir ~/src`}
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

// sq quotes s for sh.
func sq(s string) string { return "'" + strings.ReplaceAll(s, "'", `'\''`) + "'" }

// Every build of the connector, the release's, both installers' from a checkout and the
// e2e's, takes its tags from connector/build-tags, so none can build without the ones that
// keep guests to the app. The e2e builds all go through buildConnector, which reads them,
// except TestUntaggedBuildRefusesToRun, whose build leaves the tags out on purpose to check
// that the connector refuses to run. The repo's shell scripts that build it read them too.
// The sources are read with LF line endings, whatever core.autocrlf made of the checkout.
func TestBuildsReadTheReleaseTags(t *testing.T) {
	build := regexp.MustCompile(`go build .*-tags "?\$(\w+)"? `)
	for _, name := range []string{"install.sh", "install.ps1", "../scripts/release-connector.sh"} {
		b, err := os.ReadFile(name)
		if err != nil {
			t.Fatal(err)
		}
		script := strings.ReplaceAll(string(b), "\r\n", "\n")
		lines := 0
		for _, line := range strings.Split(script, "\n") {
			if !strings.Contains(line, "go build -") {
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
