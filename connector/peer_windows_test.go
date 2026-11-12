package main

import (
	"bufio"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strings"
	"testing"
	"time"
	"unsafe"

	"golang.org/x/sys/windows"
)

// The trap in these tests: an elevated session, as SSH's and CI's are, holds
// SeRestorePrivilege enabled, which takes a process past a file's access list, so a child
// that inherited it would connect wherever the owner can. Every child here runs on a token
// made from this process's with no privilege but SeChangeNotifyPrivilege, and says which
// privileges it holds enabled, for the test to check.

// child is how a test's child process runs: as the owner at medium, or in one of the
// sandboxes sandboxKind names.
type child struct {
	which string // sandboxKind's name, or "" for the owner
	token func(t *testing.T) windows.Token
}

var children = []child{
	{"", ownerToken},
	{"below medium integrity", lowToken},
	{"a restricted token", writeRestricted},
	{"an AppContainer", ownerToken}, // which startChild puts in an AppContainer
}

func (c child) name() string {
	if c.which == "" {
		return "the owner"
	}
	return c.which
}

// A sandboxed program of the owner's, at low integrity, with a write-restricted token as
// Codex's sandbox has or in an AppContainer, is refused when it connects to the control
// socket in a state folder as the install leaves it, and the connector sees no request.
// The CLI and the MCP server say why. The owner connects.
func TestSandboxedClient(t *testing.T) {
	if state := os.Getenv("OVENLIGHT_TEST_SANDBOXED_DIAL"); state != "" {
		conn, dialErr := net.Dial("unix", socketPath(state))
		if dialErr == nil {
			json.NewEncoder(conn).Encode(controlRequest{Cmd: "status"})
			io.Copy(io.Discard, conn)
			conn.Close()
		}
		res, _ := handleMCP(rpcMessage{Method: "tools/call", Params: json.RawMessage(`{"name": "status"}`)}, &paths{config: filepath.Join(state, "config.json"), state: state})
		mcp, _ := json.Marshal(res)
		fmt.Printf("%v\n%s\n%s\nrefused: %v (%v)\n", refuseSandboxed(), mcp, enabledPrivileges(), errors.Is(dialErr, windows.WSAEACCES), dialErr)
		return
	}
	for _, c := range children {
		t.Run(c.name(), func(t *testing.T) {
			state := installedStateFolder(t)
			ln, err := listenControl(socketPath(state))
			if err != nil {
				t.Fatal(err)
			}
			defer ln.Close()
			requests := make(chan string, 10)
			go func() {
				for conn, err := ln.Accept(); err == nil; conn, err = ln.Accept() {
					var req controlRequest
					json.NewDecoder(conn).Decode(&req)
					requests <- req.Cmd
					json.NewEncoder(conn).Encode(controlReply{OK: true})
					conn.Close()
				}
			}()
			said, wait := startChild(t, c, "TestSandboxedClient", "OVENLIGHT_TEST_SANDBOXED_DIAL="+state)
			out, _ := io.ReadAll(said)
			wait()
			ln.Close()
			lines := strings.Split(string(out), "\n")
			if len(lines) < 4 || lines[2] != "enabled: SeChangeNotifyPrivilege" {
				t.Fatalf("the client didn't run on the token it was given:\n%s", out)
			}
			if c.which == "" {
				if lines[0] != "<nil>" || lines[3] != "refused: false (<nil>)" || len(requests) == 0 || <-requests != "status" {
					t.Errorf("the owner didn't get through; it said:\n%s", out)
				}
				return
			}
			if !strings.HasPrefix(lines[3], "refused: true ") {
				t.Errorf("connecting: %s, want WSAEACCES", lines[3])
			}
			if len(requests) > 0 {
				t.Errorf("the connector got a request from %s: %s", c.which, <-requests)
			}
			sandboxed := sandboxedError{c.which}
			mcp, _ := json.Marshal(map[string]any{"content": []map[string]any{{"type": "text", "text": sandboxed.mcp()}}, "isError": true})
			if lines[0] != sandboxed.Error() || lines[1] != string(mcp) {
				t.Errorf("the client said:\n%s\nwant:\n%s\n%s", out, sandboxed.Error(), mcp)
			}
		})
	}
}

// While no connector runs, a sandboxed program of the owner's can't listen on the control
// socket in its place, so the owner's CLI and agent never take its answers for the
// connector's. The owner, for comparison, can.
func TestSandboxCantStandInForTheConnector(t *testing.T) {
	if state := os.Getenv("OVENLIGHT_TEST_STAND_IN"); state != "" {
		ln, err := listenControl(socketPath(state))
		fmt.Printf("%s\nrefused: %v (%v)\n", enabledPrivileges(), errors.Is(err, windows.WSAEACCES), err)
		if err != nil {
			return
		}
		defer ln.Close()
		ln.(*net.UnixListener).SetDeadline(time.Now().Add(20 * time.Second))
		conn, err := ln.Accept()
		if err != nil {
			fmt.Printf("accepting: %v\n", err)
			return
		}
		var req controlRequest
		json.NewDecoder(conn).Decode(&req)
		json.NewEncoder(conn).Encode(controlReply{OK: true, PID: 4242})
		conn.Close()
		fmt.Printf("answered %s\n", req.Cmd)
		return
	}
	for _, c := range children {
		t.Run(c.name(), func(t *testing.T) {
			state := installedStateFolder(t)
			out, wait := startChild(t, c, "TestSandboxCantStandInForTheConnector", "OVENLIGHT_TEST_STAND_IN="+state)
			child := bufio.NewReader(out)
			var said strings.Builder
			for range 2 { // its privileges, and whether it listens
				line, _ := child.ReadString('\n')
				said.WriteString(line)
			}
			reply, callErr := callDaemon(state, "status", 5*time.Second)
			rest, _ := io.ReadAll(child)
			said.Write(rest)
			wait()
			lines := strings.Split(said.String(), "\n")
			if len(lines) < 2 || lines[0] != "enabled: SeChangeNotifyPrivilege" {
				t.Fatalf("the child didn't run on the token it was given:\n%s", said.String())
			}
			if c.which == "" {
				if callErr != nil || reply.PID != 4242 || !strings.Contains(said.String(), "answered status") {
					t.Errorf("the owner didn't stand in (%v), so this test can't see one that does; it said:\n%s", callErr, said.String())
				}
				return
			}
			if !strings.HasPrefix(lines[1], "refused: true ") {
				t.Errorf("listening: %s, want WSAEACCES", lines[1])
			}
			if !errors.Is(callErr, errDaemonDown) || strings.Contains(said.String(), "answered") {
				t.Errorf("the owner's call: %v, want errDaemonDown; %s said:\n%s", callErr, c.which, said.String())
			}
		})
	}
}

// Another account on the computer can't connect to the control socket: Windows refuses
// it at connect, before the connector reads a byte. It needs a second, non-administrator
// account, named with its password in OVENLIGHT_TEST_OTHER_USER and
// OVENLIGHT_TEST_OTHER_PASSWORD, and SeImpersonatePrivilege, which an elevated test holds
// and enables here, to act as that account.
func TestControlRefusesAnotherAccount(t *testing.T) {
	user, password := os.Getenv("OVENLIGHT_TEST_OTHER_USER"), os.Getenv("OVENLIGHT_TEST_OTHER_PASSWORD")
	if user == "" || password == "" {
		t.Skip("set OVENLIGHT_TEST_OTHER_USER and OVENLIGHT_TEST_OTHER_PASSWORD to a second local account")
	}
	if !windows.GetCurrentProcessToken().IsElevated() {
		t.Skip("acting as another account takes an elevated test")
	}
	enablePrivilege(t, "SeImpersonatePrivilege")
	state := installedStateFolder(t)
	ln, err := listenControl(socketPath(state))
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
	conn, dialErr := net.DialTimeout("unix", socketPath(state), time.Second)
	// The connect ran as the other account, with its privileges, not merely identified as
	// it, which Windows would refuse with another error.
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
		t.Fatal("the connect ran as this test's own account")
	}
	if restore, err := privilegeEnabled(acting, "SeRestorePrivilege"); err != nil || restore {
		t.Fatalf("the other account holds SeRestorePrivilege enabled (%v), which would let it past any access list", err)
	}
	if dialErr == nil {
		conn.Close()
		select {
		case <-accepted:
			t.Fatalf("%s connected, and the connector took the connection", user)
		case <-time.After(time.Second):
			t.Fatalf("%s connected", user)
		}
	}
	if !errors.Is(dialErr, windows.WSAEACCES) {
		t.Errorf("connecting as %s: %v, want WSAEACCES", user, dialErr)
	}
}

var (
	procLogonUser               = windows.NewLazySystemDLL("advapi32.dll").NewProc("LogonUserW")
	procImpersonateLoggedOnUser = windows.NewLazySystemDLL("advapi32.dll").NewProc("ImpersonateLoggedOnUser")
)

// installedStateFolder is a state folder as install.ps1 and the connector leave it: it
// grants the owner, SYSTEM and the Administrators, as a folder made in %LOCALAPPDATA%
// does, and has the connector's label.
func installedStateFolder(t *testing.T) string {
	t.Helper()
	me, err := windows.GetCurrentProcessToken().GetTokenUser()
	if err != nil {
		t.Fatal(err)
	}
	parent, err := os.MkdirTemp("", "ol") // a socket path has to be short
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { os.RemoveAll(parent) })
	state := filepath.Join(parent, "ovenlight")
	if err := os.Mkdir(state, 0o700); err != nil {
		t.Fatal(err)
	}
	sd, err := windows.SecurityDescriptorFromString("D:P(A;OICI;FA;;;" + me.User.Sid.String() + ")(A;OICI;FA;;;SY)(A;OICI;FA;;;BA)")
	if err != nil {
		t.Fatal(err)
	}
	dacl, _, err := sd.DACL()
	if err != nil {
		t.Fatal(err)
	}
	if err := windows.SetNamedSecurityInfo(state, windows.SE_FILE_OBJECT, windows.DACL_SECURITY_INFORMATION|windows.PROTECTED_DACL_SECURITY_INFORMATION, nil, nil, dacl, nil); err != nil {
		t.Fatal(err)
	}
	if err := labelStateDir(state); err != nil {
		t.Fatal(err)
	}
	return state
}

// startChild runs the test named run in a child process as c says, with env added, and
// returns what it writes to standard output and error, and a wait for it to exit. An
// AppContainer's child runs a copy of the test binary that AppContainers may read, and
// Windows makes its token from c's as it does a packaged app's, in a test AppContainer
// with no capabilities.
func startChild(t *testing.T, c child, run string, env ...string) (io.Reader, func()) {
	t.Helper()
	exe, err := os.Executable()
	if err != nil {
		t.Fatal(err)
	}
	attrs, err := windows.NewProcThreadAttributeList(2)
	if err != nil {
		t.Fatal(err)
	}
	defer attrs.Delete()
	var caps securityCapabilities
	if c.which == "an AppContainer" {
		var session uint32
		if err := windows.ProcessIdToSessionId(windows.GetCurrentProcessId(), &session); err != nil {
			t.Fatal(err)
		}
		if session == 0 {
			// Its DLLs fail to load there (ole32's initialization fails), as SSH's.
			t.Skip("Windows runs no AppContainer program in session 0: run this from a desktop session")
		}
		exe = appContainerCopy(t, exe)
		caps.AppContainerSid = testAppContainer(t)
		if err := attrs.Update(procThreadAttributeSecurityCapabilities, unsafe.Pointer(&caps), unsafe.Sizeof(caps)); err != nil {
			t.Fatal(err)
		}
	}
	r, w, err := os.Pipe()
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { r.Close() })
	out := windows.Handle(w.Fd())
	if err := windows.SetHandleInformation(out, windows.HANDLE_FLAG_INHERIT, windows.HANDLE_FLAG_INHERIT); err != nil {
		t.Fatal(err)
	}
	inherited := []windows.Handle{out} // and nothing else
	if err := attrs.Update(windows.PROC_THREAD_ATTRIBUTE_HANDLE_LIST, unsafe.Pointer(&inherited[0]), unsafe.Sizeof(inherited[0])); err != nil {
		t.Fatal(err)
	}
	si := windows.StartupInfoEx{ProcThreadAttributeList: attrs.List()}
	si.Cb = uint32(unsafe.Sizeof(si))
	si.Flags = windows.STARTF_USESTDHANDLES
	si.StdOutput, si.StdErr = out, out
	var block []uint16
	for _, kv := range append(os.Environ(), env...) {
		block = append(block, windows.StringToUTF16(kv)...)
	}
	block = append(block, 0)
	var pi windows.ProcessInformation
	err = windows.CreateProcessAsUser(c.token(t), windows.StringToUTF16Ptr(exe), windows.StringToUTF16Ptr(windows.ComposeCommandLine([]string{exe, "-test.run=^" + run + "$"})),
		nil, nil, true, windows.CREATE_UNICODE_ENVIRONMENT|windows.EXTENDED_STARTUPINFO_PRESENT, &block[0], nil, &si.StartupInfo, &pi)
	runtime.KeepAlive(&caps)
	runtime.KeepAlive(inherited)
	w.Close()
	if err != nil {
		t.Fatalf("starting %s: %v", c.name(), err)
	}
	windows.CloseHandle(pi.Thread)
	return r, func() {
		windows.WaitForSingleObject(pi.Process, windows.INFINITE)
		windows.CloseHandle(pi.Process)
	}
}

// procThreadAttributeSecurityCapabilities is PROC_THREAD_ATTRIBUTE_SECURITY_CAPABILITIES,
// and securityCapabilities its SECURITY_CAPABILITIES. x/sys names neither.
const procThreadAttributeSecurityCapabilities = 0x20009

type securityCapabilities struct {
	AppContainerSid *windows.SID
	Capabilities    *windows.SIDAndAttributes
	CapabilityCount uint32
	Reserved        uint32
}

var (
	procCreateAppContainerProfile = windows.NewLazySystemDLL("userenv.dll").NewProc("CreateAppContainerProfile")
	procDeleteAppContainerProfile = windows.NewLazySystemDLL("userenv.dll").NewProc("DeleteAppContainerProfile")
)

// testAppContainer registers an AppContainer for the test, which Windows starts a process
// in only once it's registered, and removes it when the test ends.
func testAppContainer(t *testing.T) *windows.SID {
	t.Helper()
	name := windows.StringToUTF16Ptr("ovenlight.test.sandboxed")
	remove := func() { procDeleteAppContainerProfile.Call(uintptr(unsafe.Pointer(name))) }
	remove() // one a test that crashed left
	var sid *windows.SID
	if hr, _, _ := procCreateAppContainerProfile.Call(uintptr(unsafe.Pointer(name)), uintptr(unsafe.Pointer(name)), uintptr(unsafe.Pointer(name)), 0, 0, uintptr(unsafe.Pointer(&sid))); hr != 0 {
		t.Fatalf("registering an AppContainer: 0x%x", hr)
	}
	t.Cleanup(remove)
	copied, err := sid.Copy()
	windows.FreeSid(sid)
	if err != nil {
		t.Fatal(err)
	}
	return copied
}

// appContainerCopy copies exe into a folder that AppContainers may read and run from,
// since they can't read the test binary where it is.
func appContainerCopy(t *testing.T, exe string) string {
	t.Helper()
	bin, err := os.ReadFile(exe)
	if err != nil {
		t.Fatal(err)
	}
	dir := t.TempDir()
	sd, err := windows.SecurityDescriptorFromString("D:(A;OICI;GRGX;;;AC)") // ALL APPLICATION PACKAGES
	if err != nil {
		t.Fatal(err)
	}
	dacl, _, err := sd.DACL()
	if err != nil {
		t.Fatal(err)
	}
	if err := windows.SetNamedSecurityInfo(dir, windows.SE_FILE_OBJECT, windows.DACL_SECURITY_INFORMATION, nil, nil, dacl, nil); err != nil {
		t.Fatal(err)
	}
	copied := filepath.Join(dir, "child.test.exe")
	if err := os.WriteFile(copied, bin, 0o700); err != nil {
		t.Fatal(err)
	}
	return copied
}

// enabledPrivileges lists the privileges this process holds enabled.
func enabledPrivileges() string {
	var names []string
	token := windows.GetCurrentProcessToken()
	for _, name := range []string{"SeChangeNotifyPrivilege", "SeRestorePrivilege", "SeBackupPrivilege", "SeTakeOwnershipPrivilege", "SeSecurityPrivilege", "SeImpersonatePrivilege", "SeDebugPrivilege"} {
		if on, err := privilegeEnabled(token, name); err != nil {
			names = append(names, fmt.Sprintf("%s (%v)", name, err))
		} else if on {
			names = append(names, name)
		}
	}
	return "enabled: " + strings.Join(names, ", ")
}

// privilegeEnabled says whether the token holds the privilege enabled.
func privilegeEnabled(token windows.Token, name string) (bool, error) {
	var luid windows.LUID
	if err := windows.LookupPrivilegeValue(nil, windows.StringToUTF16Ptr(name), &luid); err != nil {
		return false, err
	}
	var size uint32
	windows.GetTokenInformation(token, windows.TokenPrivileges, nil, 0, &size)
	if size == 0 {
		return false, errors.New("no size for the token's privileges")
	}
	buf := make([]byte, size)
	if err := windows.GetTokenInformation(token, windows.TokenPrivileges, &buf[0], size, &size); err != nil {
		return false, err
	}
	for _, p := range (*windows.Tokenprivileges)(unsafe.Pointer(&buf[0])).AllPrivileges() {
		if p.Luid == luid {
			return p.Attributes&windows.SE_PRIVILEGE_ENABLED != 0, nil
		}
	}
	return false, nil
}

// enablePrivilege enables a privilege this process holds, which TestMain disabled, until
// the test ends.
func enablePrivilege(t *testing.T, name string) {
	t.Helper()
	var token windows.Token
	if err := windows.OpenProcessToken(windows.CurrentProcess(), windows.TOKEN_ADJUST_PRIVILEGES|windows.TOKEN_QUERY, &token); err != nil {
		t.Fatal(err)
	}
	var luid windows.LUID
	if err := windows.LookupPrivilegeValue(nil, windows.StringToUTF16Ptr(name), &luid); err != nil {
		token.Close()
		t.Fatal(err)
	}
	set := func(attributes uint32) {
		p := windows.Tokenprivileges{PrivilegeCount: 1, Privileges: [1]windows.LUIDAndAttributes{{Luid: luid, Attributes: attributes}}}
		windows.AdjustTokenPrivileges(token, false, &p, 0, nil, nil)
	}
	t.Cleanup(func() {
		set(0)
		token.Close()
	})
	set(windows.SE_PRIVILEGE_ENABLED)
	if on, err := privilegeEnabled(token, name); err != nil || !on {
		t.Fatalf("enabling %s: %v", name, err)
	}
}

// filtered is a copy of this process's token with no privilege but
// SeChangeNotifyPrivilege, the administrator groups deny-only, the given restricting SIDs
// and flags, the owner as its owner and medium integrity, as the connector gives its apps
// (setStandard).
func filtered(t *testing.T, flags uintptr, restricting []windows.SIDAndAttributes) windows.Token {
	t.Helper()
	var own windows.Token
	if err := windows.OpenProcessToken(windows.CurrentProcess(), windows.TOKEN_DUPLICATE|windows.TOKEN_QUERY|windows.TOKEN_ASSIGN_PRIMARY|windows.TOKEN_ADJUST_DEFAULT, &own); err != nil {
		t.Fatal(err)
	}
	defer own.Close()
	const disableMaxPrivilege, luaToken = 0x1, 0x4
	var sids uintptr
	if len(restricting) > 0 {
		sids = uintptr(unsafe.Pointer(&restricting[0]))
	}
	var token windows.Token
	if r, _, err := procCreateRestrictedToken.Call(uintptr(own), disableMaxPrivilege|luaToken|flags, 0, 0, 0, 0, uintptr(len(restricting)), sids, uintptr(unsafe.Pointer(&token))); r == 0 {
		t.Fatal(err)
	}
	t.Cleanup(func() { token.Close() })
	if err := setStandard(token, own); err != nil {
		t.Fatal(err)
	}
	return token
}

// ownerToken is the owner's, at medium, as from their own terminal.
func ownerToken(t *testing.T) windows.Token { return filtered(t, 0, nil) }

// lowToken is the owner's at low integrity, as a sandbox lowers what it runs.
func lowToken(t *testing.T) windows.Token {
	t.Helper()
	token := filtered(t, 0, nil)
	low, err := windows.CreateWellKnownSid(windows.WinLowLabelSid)
	if err != nil {
		t.Fatal(err)
	}
	label := windows.Tokenmandatorylabel{Label: windows.SIDAndAttributes{Sid: low, Attributes: windows.SE_GROUP_INTEGRITY}}
	if err := windows.SetTokenInformation(token, windows.TokenIntegrityLevel, (*byte)(unsafe.Pointer(&label)), label.Size()); err != nil {
		t.Fatal(err)
	}
	return token
}

// writeRestricted is the owner's token made as Codex's unelevated Windows sandbox makes
// one (codex-rs/windows-sandbox-rs/src/token.rs): no privileges, the LUA flag, and writes
// checked against restricting SIDs too, here a made-up capability, the logon session and
// Everyone. It has medium integrity, as from the owner's own terminal, and its default
// access list grants the logon session, so its process can open itself.
func writeRestricted(t *testing.T) windows.Token {
	t.Helper()
	capability, err := windows.StringToSid("S-1-5-21-1-2-3-4")
	if err != nil {
		t.Fatal(err)
	}
	everyone, err := windows.CreateWellKnownSid(windows.WinWorldSid)
	if err != nil {
		t.Fatal(err)
	}
	logon := logonSID(t)
	const writeRestricted = 0x8
	token := filtered(t, writeRestricted, []windows.SIDAndAttributes{{Sid: capability}, {Sid: logon}, {Sid: everyone}})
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

// A sandboxed agent below medium integrity finds the installed binary in a state folder the
// connector labeled, as PowerShell and the plugin's mcp.cmd look for it on PATH first, and
// running it says why it can't be used. The rest of the state folder stays unreadable to it.
// The labels are set with the privileges the installed connector holds enabled, which
// TestMain left, and the child runs on a token with none.
func TestInstalledBinaryFoundFromLow(t *testing.T) {
	switch os.Getenv("OVENLIGHT_TEST_LOW_RUN") {
	case "find":
		state := os.Getenv("OVENLIGHT_TEST_STATE")
		fmt.Println(enabledPrivileges())
		os.Setenv("PATH", filepath.Dir(installedBinary(state)))
		found, err := exec.LookPath("ovenlight")
		fmt.Printf("found: %v\n", err)
		_, err = os.ReadDir(filepath.Dir(installedBinary(state)))
		fmt.Printf("listed: %v\n", err)
		_, err = os.ReadFile(filepath.Join(state, "config.json"))
		fmt.Printf("read config: %v\n", errors.Is(err, os.ErrPermission))
		cmd := exec.Command(found, "-test.run=^TestInstalledBinaryFoundFromLow$")
		cmd.Env = append(os.Environ(), "OVENLIGHT_TEST_LOW_RUN=say")
		out, err := cmd.Output()
		fmt.Printf("ran: %v\n%s", err, out)
		return
	case "say":
		fmt.Println(refuseSandboxed())
		return
	}
	if on, err := privilegeEnabled(windows.GetCurrentProcessToken(), "SeSecurityPrivilege"); err != nil || on {
		t.Fatalf("SeSecurityPrivilege enabled: %v, %v, which the installed connector doesn't have", on, err)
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
	if err := os.WriteFile(filepath.Join(state, "config.json"), []byte("{}"), 0o600); err != nil {
		t.Fatal(err)
	}
	// Twice, as at each start: the second finds both labels set and leaves them.
	for range 2 {
		if err := labelStateDir(state); err != nil {
			t.Fatal(err)
		}
	}
	said, wait := startChild(t, child{"below medium integrity", lowToken}, "TestInstalledBinaryFoundFromLow", "OVENLIGHT_TEST_LOW_RUN=find", "OVENLIGHT_TEST_STATE="+state)
	out, _ := io.ReadAll(said)
	wait()
	want := "enabled: SeChangeNotifyPrivilege\nfound: <nil>\nlisted: <nil>\nread config: true\nran: <nil>\n" + sandboxedError{"below medium integrity"}.Error() + "\n"
	if !strings.HasPrefix(string(out), want) {
		t.Errorf("the low client said:\n%s\nwant:\n%s", out, want)
	}
}

// openToOthers lets every account write into dir, and returns how CheckFolderOf says so.
func openToOthers(t *testing.T, dir string) string {
	t.Helper()
	me, err := windows.GetCurrentProcessToken().GetTokenUser()
	if err != nil {
		t.Fatal(err)
	}
	sd, err := windows.SecurityDescriptorFromString("D:P(A;OICI;FA;;;" + me.User.Sid.String() + ")(A;OICI;0x1301bf;;;WD)")
	if err != nil {
		t.Fatal(err)
	}
	dacl, _, err := sd.DACL()
	if err != nil {
		t.Fatal(err)
	}
	if err := windows.SetNamedSecurityInfo(dir, windows.SE_FILE_OBJECT, windows.DACL_SECURITY_INFORMATION|windows.PROTECTED_DACL_SECURITY_INFORMATION, nil, nil, dacl, nil); err != nil {
		t.Fatal(err)
	}
	return dir + " is a folder Everyone can write into"
}

// labelOf is dir's mandatory label, as SDDL.
func labelOf(t *testing.T, dir string) string {
	t.Helper()
	sd, err := windows.GetNamedSecurityInfo(dir, windows.SE_FILE_OBJECT, windows.LABEL_SECURITY_INFORMATION)
	if err != nil {
		t.Fatal(err)
	}
	return sd.String()
}

// Doctor warns about a state folder that lacks its label, which the connector's log would
// otherwise be the only place to show, and says nothing once the connector labeled it.
func TestDoctorReportsAnUnlabeledStateFolder(t *testing.T) {
	state, err := os.MkdirTemp("", "ol") // short, for the control socket's path
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { os.RemoveAll(state) })
	doctor := func() []Check {
		return runDoctor(&Config{}, state, filepath.Join(state, "config.json"), newFence(othersChose))
	}
	if c := findCheck(t, doctor(), "label"); c.Status != statusWarn || !strings.Contains(c.Message, state) {
		t.Errorf("unlabeled: %+v", c)
	}
	if err := labelStateDir(state); err != nil {
		t.Fatal(err)
	}
	for _, c := range doctor() {
		if c.ID == "label" {
			t.Errorf("labeled: %+v", c)
		}
	}
}
