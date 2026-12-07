package main

import (
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"
	"unsafe"

	"github.com/snowy-ghost/ovenlight/connector/internal/jsonfile"
	"golang.org/x/sys/windows"
)

// A program below medium integrity can't read a folder MkdirPrivate made, or an installed
// state folder once labelStateDir labels it, as it does again at each start, and can read
// the state folder's bin. Labeling takes no privilege: an elevated SSH session or a CI
// runner may hold them enabled, which the installed connector's task doesn't, so a child
// labels and reads with them all disabled.
func TestLabelStateDir(t *testing.T) {
	if state := os.Getenv("OVENLIGHT_TEST_LABEL"); state != "" {
		made := state + "-made"
		fmt.Println("privileges:", dropPrivileges())
		for range 2 {
			fmt.Println("label:", labelStateDir(state))
		}
		_, err := os.ReadFile(filepath.Join(state, "config.json"))
		fmt.Println("owner reads config:", err)
		fmt.Println("owner writes:", os.WriteFile(filepath.Join(state, "new.json"), nil, 0o600))
		fmt.Println("owner writes in bin:", os.WriteFile(filepath.Join(state, "bin", "ovenlight.next.exe"), nil, 0o600))
		fmt.Println("makes a folder:", jsonfile.MkdirPrivate(made))
		fmt.Println("owner writes there:", os.WriteFile(filepath.Join(made, "new.json"), nil, 0o600))
		fmt.Println("integrity:", lowerIntegrity())
		for _, path := range lowReads(state) {
			_, err := os.ReadFile(path)
			fmt.Println("low reads:", err)
		}
		return
	}
	state := filepath.Join(t.TempDir(), "state")
	if err := os.MkdirAll(filepath.Join(state, "bin"), 0o700); err != nil {
		t.Fatal(err)
	}
	writeFile(t, filepath.Join(state, "config.json"), "{}")
	writeFile(t, installedBinary(state), "binary")
	exe, err := os.Executable()
	if err != nil {
		t.Fatal(err)
	}
	cmd := exec.Command(exe, "-test.run=^TestLabelStateDir$")
	cmd.Env = append(os.Environ(), "OVENLIGHT_TEST_LABEL="+state)
	out, _ := cmd.CombinedOutput()
	want := []string{"privileges: <nil>", "label: <nil>", "label: <nil>",
		"owner reads config: <nil>", "owner writes: <nil>", "owner writes in bin: <nil>",
		"makes a folder: <nil>", "owner writes there: <nil>", "integrity: <nil>"}
	for _, path := range lowReads(state) {
		if filepath.Base(filepath.Dir(path)) == "bin" {
			want = append(want, "low reads: <nil>")
		} else {
			want = append(want, "low reads: open "+path+": Access is denied.")
		}
	}
	if got := string(out); !strings.HasPrefix(got, strings.Join(want, "\n")+"\n") {
		t.Errorf("got:\n%s\nwant:\n%s", got, strings.Join(want, "\n"))
	}
}

// lowReads are the files TestLabelStateDir's child reads from below medium integrity.
func lowReads(state string) []string {
	bin := filepath.Dir(installedBinary(state))
	return []string{filepath.Join(state, "config.json"), filepath.Join(state, "new.json"), filepath.Join(state+"-made", "new.json"),
		installedBinary(state), filepath.Join(bin, "ovenlight.next.exe")}
}

// dropPrivileges disables every privilege this process holds.
func dropPrivileges() error {
	var token windows.Token
	if err := windows.OpenProcessToken(windows.CurrentProcess(), windows.TOKEN_ADJUST_PRIVILEGES|windows.TOKEN_QUERY, &token); err != nil {
		return err
	}
	defer token.Close()
	return windows.AdjustTokenPrivileges(token, true, nil, 0, nil, nil)
}

// lowerIntegrity drops this process's token to low integrity, as a sandbox runs it.
func lowerIntegrity() error {
	var token windows.Token
	if err := windows.OpenProcessToken(windows.CurrentProcess(), windows.TOKEN_ADJUST_DEFAULT|windows.TOKEN_QUERY, &token); err != nil {
		return err
	}
	defer token.Close()
	sid, err := windows.StringToSid("S-1-16-4096")
	if err != nil {
		return err
	}
	tml := windows.Tokenmandatorylabel{Label: windows.SIDAndAttributes{Sid: sid, Attributes: windows.SE_GROUP_INTEGRITY}}
	return windows.SetTokenInformation(token, windows.TokenIntegrityLevel, (*byte)(unsafe.Pointer(&tml)), tml.Size())
}
