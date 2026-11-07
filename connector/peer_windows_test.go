package main

import (
	"encoding/json"
	"fmt"
	"io"
	"net"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"syscall"
	"testing"
	"unsafe"

	"golang.org/x/sys/windows"
)

// A client running as the daemon's own user passes the peer check.
func TestCheckPeerAcceptsSameUser(t *testing.T) {
	ln, err := listenControl(filepath.Join(t.TempDir(), "t.sock"))
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	client, err := net.Dial("unix", ln.Addr().String())
	if err != nil {
		t.Fatal(err)
	}
	defer client.Close()
	conn, err := ln.Accept()
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	if err := checkPeer(conn); err != nil {
		t.Errorf("same user refused: %v", err)
	}
}

// A client running as the daemon's user in a sandbox, at low integrity or with a
// write-restricted token, is refused at the socket, and the CLI and the MCP server say why.
func TestSandboxedClient(t *testing.T) {
	if sock := os.Getenv("OVENLIGHT_TEST_SANDBOXED_DIAL"); sock != "" {
		conn, dialErr := net.Dial("unix", sock)
		if dialErr == nil {
			io.Copy(io.Discard, conn) // until the daemon side has checked it and closed
			conn.Close()
		}
		res, _ := handleMCP(rpcMessage{Method: "tools/call", Params: json.RawMessage(`{"name": "status"}`)}, &paths{config: filepath.Join(filepath.Dir(sock), "config.json"), state: filepath.Dir(sock)})
		mcp, _ := json.Marshal(res)
		fmt.Printf("%v\n%s\ndial: %v\n", refuseSandboxed(), mcp, dialErr)
		return
	}
	exe, err := os.Executable()
	if err != nil {
		t.Fatal(err)
	}
	for which, sandbox := range map[string]func(t *testing.T, cmd *exec.Cmd, sock string){
		"below medium integrity": func(t *testing.T, cmd *exec.Cmd, _ string) { cmd.Path = lowCopy(t) },
		"a restricted token": func(t *testing.T, cmd *exec.Cmd, sock string) {
			cmd.SysProcAttr = &syscall.SysProcAttr{Token: syscall.Token(writeRestricted(t))}
			// Windows lets a write-restricted client connect only through a socket file whose
			// access list grants one of its restricting SIDs too, as a folder the sandbox may
			// write to does. checkPeer refuses it whatever the access list.
			me, err := windows.GetCurrentProcessToken().GetTokenUser()
			if err != nil {
				t.Fatal(err)
			}
			sd, err := windows.SecurityDescriptorFromString("D:P(A;;GA;;;" + me.User.Sid.String() + ")(A;;GA;;;" + logonSID(t).String() + ")")
			if err != nil {
				t.Fatal(err)
			}
			dacl, _, err := sd.DACL()
			if err != nil {
				t.Fatal(err)
			}
			if err := windows.SetNamedSecurityInfo(sock, windows.SE_FILE_OBJECT, windows.DACL_SECURITY_INFORMATION|windows.PROTECTED_DACL_SECURITY_INFORMATION, nil, nil, dacl, nil); err != nil {
				t.Fatal(err)
			}
		},
	} {
		t.Run(which, func(t *testing.T) {
			ln, err := listenControl(filepath.Join(t.TempDir(), "t.sock"))
			if err != nil {
				t.Fatal(err)
			}
			defer ln.Close()
			refused := make(chan error, 1)
			go func() {
				conn, err := ln.Accept()
				if err != nil {
					refused <- err
					return
				}
				refused <- checkPeer(conn)
				conn.Close()
			}()
			cmd := exec.Command(exe, "-test.run=^TestSandboxedClient$")
			sandbox(t, cmd, ln.Addr().String())
			cmd.Env = append(os.Environ(), "OVENLIGHT_TEST_SANDBOXED_DIAL="+ln.Addr().String())
			out, _ := cmd.CombinedOutput()
			ln.Close() // a child that never dialed fails here instead of hanging
			if err := <-refused; err == nil || !strings.Contains(err.Error(), which) {
				t.Errorf("checkPeer: %v, want a refusal naming %s; the client said:\n%s", err, which, out)
			}
			sandboxed := sandboxedError{which}
			mcp, _ := json.Marshal(map[string]any{"content": []map[string]any{{"type": "text", "text": sandboxed.mcp()}}, "isError": true})
			if lines := strings.Split(string(out), "\n"); len(lines) < 2 || lines[0] != sandboxed.Error() || lines[1] != string(mcp) {
				t.Errorf("the client said:\n%s\nwant:\n%s\n%s", out, sandboxed.Error(), mcp)
			}
		})
	}
}

// writeRestricted is a copy of this process's token made as Codex's unelevated Windows
// sandbox makes one (codex-rs/windows-sandbox-rs/src/token.rs): no privileges, the LUA
// flag, and writes checked against restricting SIDs too, here a made-up capability, the
// logon session and Everyone. It has medium integrity, as from the owner's own terminal,
// and its default access list grants the logon session, so its process can open itself.
func writeRestricted(t *testing.T) windows.Token {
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
	// Twice, as at each start: the state folder's label, set again, passes bin by.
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
