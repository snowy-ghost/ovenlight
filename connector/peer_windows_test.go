package main

import (
	"bufio"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strings"
	"syscall"
	"testing"
	"time"
	"unsafe"

	winio "github.com/tailscale/go-winio"
	"golang.org/x/sys/windows"
)

// A client running as the daemon's own user passes the peer check.
func TestCheckPeerAcceptsSameUser(t *testing.T) {
	state := t.TempDir()
	ln, err := listenControl(state)
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	checked := make(chan error, 1)
	go func() {
		conn, err := ln.Accept()
		if err != nil {
			checked <- err
			return
		}
		defer conn.Close()
		bufio.NewReader(conn).ReadString('\n')
		checked <- checkPeer(conn)
	}()
	client, err := dialControl(state, time.Second)
	if err != nil {
		t.Fatal(err)
	}
	defer client.Close()
	client.Write([]byte("{}\n"))
	if err := <-checked; err != nil {
		t.Errorf("same user refused: %v", err)
	}
}

// A client running as the daemon's user in a sandbox is refused, and the CLI and the MCP
// server say why. Windows refuses one below medium integrity, and one whose token's
// restricting SIDs the pipe's access list doesn't grant, as Codex's, when it opens the
// pipe. checkPeer refuses a restricted token the access list does let in.
func TestSandboxedClient(t *testing.T) {
	if state := os.Getenv("OVENLIGHT_TEST_SANDBOXED_DIAL"); state != "" {
		conn, dialErr := dialControl(state, time.Second)
		if dialErr == nil {
			conn.Write([]byte(`{"cmd": "status"}` + "\n"))
			io.Copy(io.Discard, conn) // until the daemon side has checked it and closed
			conn.Close()
		}
		res, _ := handleMCP(rpcMessage{Method: "tools/call", Params: json.RawMessage(`{"name": "status"}`)}, &paths{config: filepath.Join(state, "config.json"), state: state})
		mcp, _ := json.Marshal(res)
		fmt.Printf("%v\n%s\ndial: %v\n", refuseSandboxed(), mcp, dialErr)
		return
	}
	exe, err := os.Executable()
	if err != nil {
		t.Fatal(err)
	}
	for _, c := range []struct {
		name, which string
		atOpen      bool
		sandbox     func(t *testing.T, cmd *exec.Cmd)
	}{
		{"below medium integrity", "below medium integrity", true, func(t *testing.T, cmd *exec.Cmd) { cmd.Path = lowCopy(t) }},
		{"write-restricted", "a restricted token", true, func(t *testing.T, cmd *exec.Cmd) {
			cmd.SysProcAttr = &syscall.SysProcAttr{Token: syscall.Token(writeRestricted(t))}
		}},
		{"restricted, own account among its SIDs", "a restricted token", false, func(t *testing.T, cmd *exec.Cmd) {
			me, err := windows.GetCurrentProcessToken().GetTokenUser()
			if err != nil {
				t.Fatal(err)
			}
			cmd.SysProcAttr = &syscall.SysProcAttr{Token: syscall.Token(writeRestricted(t, me.User.Sid))}
		}},
	} {
		t.Run(c.name, func(t *testing.T) {
			state := t.TempDir()
			ln, err := listenControl(state)
			if err != nil {
				t.Fatal(err)
			}
			defer ln.Close()
			refused := make(chan error, 1)
			go func() {
				conn, err := ln.Accept()
				if err != nil {
					refused <- nil // nothing got through
					return
				}
				bufio.NewReader(conn).ReadString('\n')
				refused <- checkPeer(conn)
				conn.Close()
			}()
			cmd := exec.Command(exe, "-test.run=^TestSandboxedClient$")
			c.sandbox(t, cmd)
			cmd.Env = append(os.Environ(), "OVENLIGHT_TEST_SANDBOXED_DIAL="+state)
			out, _ := cmd.CombinedOutput()
			ln.Close() // a child that never got through ends the wait here
			got := <-refused
			lines := strings.Split(string(out), "\n")
			switch {
			case c.atOpen && (got != nil || len(lines) < 3 || !strings.Contains(lines[2], "Access is denied")):
				t.Errorf("want the open refused; checkPeer: %v; the client said:\n%s", got, out)
			case !c.atOpen && (got == nil || !strings.Contains(got.Error(), c.which)):
				t.Errorf("checkPeer: %v, want a refusal naming %s; the client said:\n%s", got, c.which, out)
			}
			sandboxed := sandboxedError{c.which}
			mcp, _ := json.Marshal(map[string]any{"content": []map[string]any{{"type": "text", "text": sandboxed.mcp()}}, "isError": true})
			if len(lines) < 2 || lines[0] != sandboxed.Error() || lines[1] != string(mcp) {
				t.Errorf("the client said:\n%s\nwant:\n%s\n%s", out, sandboxed.Error(), mcp)
			}
		})
	}
}

// A pipe of the connector's name that another owner made first, while the connector was
// stopped, is never joined: the connector doesn't start on it, and clients don't talk to
// it. The test makes one owned by the Administrators group, which an elevated test may.
func TestControlRefusesAPipeAnotherOwns(t *testing.T) {
	state := t.TempDir()
	name, err := controlPipe(state)
	if err != nil {
		t.Fatal(err)
	}
	squat, err := winio.ListenPipe(name, &winio.PipeConfig{SecurityDescriptor: "O:BAD:(A;;GA;;;WD)"})
	if err != nil {
		t.Skipf("making a pipe the Administrators group owns takes an elevated test: %v", err)
	}
	defer squat.Close()
	go func() {
		for conn, err := squat.Accept(); err == nil; conn, err = squat.Accept() {
			conn.Close()
		}
	}()
	if ln, err := listenControl(state); err == nil {
		ln.Close()
		t.Error("the connector listened on a pipe another owner made")
	}
	if conn, err := dialControl(state, time.Second); err == nil || !strings.Contains(err.Error(), "not this account") {
		if conn != nil {
			conn.Close()
		}
		t.Errorf("dial: %v, want the pipe refused for its owner", err)
	}
}

// writeRestricted is a copy of this process's token made as Codex's unelevated Windows
// sandbox makes one (codex-rs/windows-sandbox-rs/src/token.rs): no privileges, the LUA
// flag, and writes checked against restricting SIDs too, here a made-up capability, the
// logon session and Everyone, and any extra SIDs. It has medium integrity, as from the owner's own terminal,
// and its default access list grants the logon session, so its process can open itself.
func writeRestricted(t *testing.T, extra ...*windows.SID) windows.Token {
	t.Helper()
	var own windows.Token
	if err := windows.OpenProcessToken(windows.CurrentProcess(), windows.TOKEN_DUPLICATE|windows.TOKEN_QUERY|windows.TOKEN_ASSIGN_PRIMARY|windows.TOKEN_ADJUST_DEFAULT, &own); err != nil {
		t.Fatal(err)
	}
	defer own.Close()
	capability, err := windows.StringToSid("S-1-5-21-1-2-3-4")
	if err != nil {
		t.Fatal(err)
	}
	everyone, err := windows.CreateWellKnownSid(windows.WinWorldSid)
	if err != nil {
		t.Fatal(err)
	}
	logon := logonSID(t)
	sids := []windows.SIDAndAttributes{{Sid: capability}, {Sid: logon}, {Sid: everyone}}
	for _, sid := range extra {
		sids = append(sids, windows.SIDAndAttributes{Sid: sid})
	}
	const disableMaxPrivilege, luaToken, writeRestricted = 0x1, 0x4, 0x8
	var token windows.Token
	if r, _, err := procCreateRestrictedToken.Call(uintptr(own), disableMaxPrivilege|luaToken|writeRestricted, 0, 0, 0, 0, uintptr(len(sids)), uintptr(unsafe.Pointer(&sids[0])), uintptr(unsafe.Pointer(&token))); r == 0 {
		t.Fatal(err)
	}
	t.Cleanup(func() { token.Close() })
	if err := setStandard(token, own); err != nil {
		t.Fatal(err)
	}
	sd, err := windows.SecurityDescriptorFromString("D:(A;;GA;;;" + logon.String() + ")(A;;RC;;;OW)")
	if err != nil {
		t.Fatal(err)
	}
	acl, _, err := sd.DACL()
	if err != nil {
		t.Fatal(err)
	}
	dacl := struct{ DefaultDacl *windows.ACL }{acl}
	if err := windows.SetTokenInformation(token, windows.TokenDefaultDacl, (*byte)(unsafe.Pointer(&dacl)), uint32(unsafe.Sizeof(dacl))); err != nil {
		t.Fatal(err)
	}
	return token
}

// logonSID is the SID of this process's logon session.
func logonSID(t *testing.T) *windows.SID {
	t.Helper()
	groups, err := windows.GetCurrentProcessToken().GetTokenGroups()
	if err != nil {
		t.Fatal(err)
	}
	for _, g := range groups.AllGroups() {
		if g.Attributes&windows.SE_GROUP_LOGON_ID == windows.SE_GROUP_LOGON_ID {
			sid, err := g.Sid.Copy()
			if err != nil {
				t.Fatal(err)
			}
			return sid
		}
	}
	t.Fatal("the token has no logon SID")
	return nil
}

// lowCopy copies the test binary to a file labeled low. Windows runs a program from it at
// low integrity, as a sandbox's programs run. A process that lowers its own token can't
// connect to the control socket at all.
func lowCopy(t *testing.T) string {
	t.Helper()
	exe, err := os.Executable()
	if err != nil {
		t.Fatal(err)
	}
	bin, err := os.ReadFile(exe)
	if err != nil {
		t.Fatal(err)
	}
	low := filepath.Join(t.TempDir(), "low.test.exe")
	if err := os.WriteFile(low, bin, 0o700); err != nil {
		t.Fatal(err)
	}
	sd, err := windows.SecurityDescriptorFromString("S:(ML;;NW;;;LW)")
	if err != nil {
		t.Fatal(err)
	}
	sacl, _, err := sd.SACL()
	if err != nil {
		t.Fatal(err)
	}
	if err := windows.SetNamedSecurityInfo(low, windows.SE_FILE_OBJECT, windows.LABEL_SECURITY_INFORMATION, nil, nil, nil, sacl); err != nil {
		t.Fatal(err)
	}
	return low
}

// A sandboxed agent finds the installed binary in a labeled state folder, as PowerShell and
// the plugin's mcp.cmd look for it first, and running it says why it can't be used.
func TestInstalledBinaryFoundFromLow(t *testing.T) {
	switch os.Getenv("OVENLIGHT_TEST_LOW_RUN") {
	case "find":
		// Lowered as a sandbox lowers what it runs: a process started from a low-labeled
		// binary instead still lists a folder labeled against it.
		if err := lowerIntegrity(); err != nil {
			fmt.Printf("lowering: %v\n", err)
			return
		}
		installed := os.Getenv("OVENLIGHT_TEST_INSTALLED")
		_, err := os.Stat(installed)
		fmt.Printf("stat: %v\n", err)
		cmd := exec.Command(installed, "-test.run=^TestInstalledBinaryFoundFromLow$")
		cmd.Env = append(os.Environ(), "OVENLIGHT_TEST_LOW_RUN=say")
		out, err := cmd.Output()
		fmt.Printf("ran: %v\n%s", err, out)
		return
	case "say":
		fmt.Println(refuseSandboxed())
		return
	}
	state := t.TempDir()
	installed := installedBinary(state)
	exe, err := os.Executable()
	if err != nil {
		t.Fatal(err)
	}
	bin, err := os.ReadFile(exe)
	if err != nil {
		t.Fatal(err)
	}
	// As install.ps1 leaves it before the connector's first start.
	if err := os.Mkdir(filepath.Dir(installed), 0o700); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(installed, bin, 0o700); err != nil {
		t.Fatal(err)
	}
	// Twice, as at each start: the second finds both labels set and leaves them.
	for range 2 {
		if err := labelStateDir(state); err != nil {
			t.Fatal(err)
		}
	}
	cmd := exec.Command(exe, "-test.run=^TestInstalledBinaryFoundFromLow$")
	cmd.Env = append(os.Environ(), "OVENLIGHT_TEST_LOW_RUN=find", "OVENLIGHT_TEST_INSTALLED="+installed)
	out, _ := cmd.CombinedOutput()
	want := "stat: <nil>\nran: <nil>\n" + sandboxedError{"below medium integrity"}.Error() + "\n"
	if !strings.HasPrefix(string(out), want) {
		t.Errorf("the low client said:\n%s\nwant:\n%s", out, want)
	}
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

// Another account on the computer can't open the control endpoint, even in a state folder
// anyone may enter, as one named with --state can be: Windows refuses it at the open,
// before the connector reads a byte or asks who is calling. It needs a second,
// non-administrator account, named with its password in OVENLIGHT_TEST_OTHER_USER and
// OVENLIGHT_TEST_OTHER_PASSWORD, and an elevated test, which may act as that account.
func TestControlRefusesAnotherAccount(t *testing.T) {
	user, password := os.Getenv("OVENLIGHT_TEST_OTHER_USER"), os.Getenv("OVENLIGHT_TEST_OTHER_PASSWORD")
	if user == "" || password == "" {
		t.Skip("set OVENLIGHT_TEST_OTHER_USER and OVENLIGHT_TEST_OTHER_PASSWORD to a second local account")
	}
	state := t.TempDir()
	sd, err := windows.SecurityDescriptorFromString("D:P(A;OICI;FA;;;WD)")
	if err != nil {
		t.Fatal(err)
	}
	open, _, err := sd.DACL()
	if err != nil {
		t.Fatal(err)
	}
	if err := windows.SetNamedSecurityInfo(state, windows.SE_FILE_OBJECT, windows.DACL_SECURITY_INFORMATION|windows.PROTECTED_DACL_SECURITY_INFORMATION, nil, nil, open, nil); err != nil {
		t.Fatal(err)
	}
	ln, err := listenControl(state)
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	accepted := make(chan struct{}, 1)
	go func() {
		for conn, err := ln.Accept(); err == nil; conn, err = ln.Accept() {
			accepted <- struct{}{}
			conn.Close()
		}
	}()
	var other windows.Token
	u, _ := windows.UTF16PtrFromString(user)
	dot, _ := windows.UTF16PtrFromString(".")
	pw, _ := windows.UTF16PtrFromString(password)
	const logonInteractive, providerDefault = 2, 0
	if r, _, err := procLogonUser.Call(uintptr(unsafe.Pointer(u)), uintptr(unsafe.Pointer(dot)), uintptr(unsafe.Pointer(pw)), logonInteractive, providerDefault, uintptr(unsafe.Pointer(&other))); r == 0 {
		t.Fatalf("signing in as %s: %v", user, err)
	}
	defer other.Close()
	runtime.LockOSThread()
	if r, _, err := procImpersonateLoggedOnUser.Call(uintptr(other)); r == 0 {
		runtime.UnlockOSThread()
		t.Fatalf("acting as %s: %v", user, err)
	}
	conn, dialErr := dialControl(state, time.Second)
	// The open ran as the other account, not merely identified as it, which Windows would
	// refuse with another error.
	var acting windows.Token
	tokenErr := windows.OpenThreadToken(windows.CurrentThread(), windows.TOKEN_QUERY, true, &acting)
	if err := windows.RevertToSelf(); err != nil {
		t.Fatal(err) // the thread stays locked, so Go ends it
	}
	runtime.UnlockOSThread()
	if tokenErr != nil {
		t.Fatal(tokenErr)
	}
	defer acting.Close()
	who, err := acting.GetTokenUser()
	if err != nil {
		t.Fatal(err)
	}
	me, err := windows.GetCurrentProcessToken().GetTokenUser()
	if err != nil {
		t.Fatal(err)
	}
	if who.User.Sid.Equals(me.User.Sid) {
		t.Fatal("the open ran as this test's own account")
	}
	if dialErr == nil {
		conn.Close()
		select {
		case <-accepted:
			t.Fatalf("%s opened the control endpoint, and the connector took the connection", user)
		case <-time.After(time.Second):
			t.Fatalf("%s opened the control endpoint", user)
		}
	}
	if !errors.Is(dialErr, windows.ERROR_ACCESS_DENIED) {
		t.Errorf("open as %s: %v, want access denied", user, dialErr)
	}
}

var (
	procLogonUser               = windows.NewLazySystemDLL("advapi32.dll").NewProc("LogonUserW")
	procImpersonateLoggedOnUser = windows.NewLazySystemDLL("advapi32.dll").NewProc("ImpersonateLoggedOnUser")
)
