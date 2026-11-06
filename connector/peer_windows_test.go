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
	"testing"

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

// A client at low integrity, running as the daemon's user, is refused at the socket, and
// the CLI and the MCP server say why.
func TestLowIntegrityClient(t *testing.T) {
	if sock := os.Getenv("OVENLIGHT_TEST_LOW_DIAL"); sock != "" {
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
	// Windows runs a program from a file labeled low at low integrity, as a sandbox's
	// programs run. A process that lowers its own token can't connect to the socket at all.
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
	cmd := exec.Command(low, "-test.run=^TestLowIntegrityClient$")
	cmd.Env = append(os.Environ(), "OVENLIGHT_TEST_LOW_DIAL="+ln.Addr().String())
	out, _ := cmd.CombinedOutput()
	ln.Close() // a child that never dialed fails here instead of hanging
	if err := <-refused; err == nil || !strings.Contains(err.Error(), "below medium integrity") {
		t.Errorf("checkPeer: %v, want a refusal below medium integrity; the client said:\n%s", err, out)
	}
	sandboxed := sandboxedError{"below medium integrity"}
	mcp, _ := json.Marshal(map[string]any{"content": []map[string]any{{"type": "text", "text": sandboxed.mcp()}}, "isError": true})
	if lines := strings.Split(string(out), "\n"); len(lines) < 2 || lines[0] != sandboxed.Error() || lines[1] != string(mcp) {
		t.Errorf("the client said:\n%s\nwant:\n%s\n%s", out, sandboxed.Error(), mcp)
	}
}
