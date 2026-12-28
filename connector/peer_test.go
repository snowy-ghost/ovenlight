package main

import (
	"encoding/json"
	"errors"
	"net"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"syscall"
	"testing"
	"time"
)

// A dial of the control socket the system refused, as an agent's sandbox refuses it, means
// the connector may be running. Anything else means nothing listens.
func TestDialError(t *testing.T) {
	dial := func(call string, err error) error {
		return &net.OpError{Op: "dial", Net: "unix", Err: os.NewSyscallError(call, err)}
	}
	wsaeacces := error(errDaemonDown)
	if runtime.GOOS == "windows" {
		wsaeacces = errDaemonUnreachable
	}
	for _, c := range []struct {
		err, want error
	}{
		{dial("connect", syscall.EPERM), errDaemonUnreachable}, // macOS seatbelt, Codex's Linux seccomp
		{dial("socket", syscall.EPERM), errDaemonUnreachable},  // Claude Code's Linux seccomp, which refuses AF_UNIX sockets
		{dial("connect", syscall.EACCES), errDaemonUnreachable},
		{dial("connect", syscall.Errno(10013)), wsaeacces}, // WSAEACCES
		{dial("connect", syscall.ECONNREFUSED), errDaemonDown},
		{dial("connect", syscall.ENOENT), errDaemonDown},
		{&net.OpError{Op: "dial", Net: "unix", Err: os.ErrNotExist}, errDaemonDown},
	} {
		if got := dialError(c.err); got != c.want {
			t.Errorf("%v: %v, want %v", c.err, got, c.want)
		}
	}
}

// A process is sandboxed in an AppContainer, with restricting SIDs, or below medium
// integrity.
func TestSandboxKind(t *testing.T) {
	for _, c := range []struct {
		name         string
		appContainer bool
		restricted   bool
		integrity    uint32
		want         string
	}{
		{"medium", false, false, 0x2000, ""},
		{"high", false, false, 0x3000, ""},
		{"restricted token at medium", false, true, 0x2000, "a restricted token"},
		{"restricted token at high", false, true, 0x3000, "a restricted token"},
		{"low", false, false, 0x1000, "below medium integrity"},
		{"untrusted", false, false, 0, "below medium integrity"},
		{"AppContainer at low", true, false, 0x1000, "an AppContainer"},
		{"AppContainer at medium", true, false, 0x2000, "an AppContainer"},
		{"just above medium", false, false, 0x2100, ""},
		{"just below medium", false, false, 0x1fff, "below medium integrity"},
	} {
		if got := sandboxKind(c.appContainer, c.restricted, c.integrity); got != c.want {
			t.Errorf("%s: %q, want %q", c.name, got, c.want)
		}
	}
}

// openedUp is the sentence after the advice in each refusal of a folder others can write
// into.
const openedUp = ". Before you use or remove what's in it, see Security in the docs"

// A control request whose sending fails gives its error without the period Windows ends
// one with, since callers add a sentence after it.
func TestAskDaemonErrorEndsWithoutAPeriod(t *testing.T) {
	conn, other := net.Pipe()
	defer other.Close()
	if _, err := askDaemon(writeFails{conn}, controlRequest{Cmd: "status"}, time.Second); err == nil || strings.HasSuffix(err.Error(), ".") {
		t.Errorf("the error: %v", err)
	}
}

// writeFails is a connection whose writes fail with an error worded as Windows words one.
type writeFails struct{ net.Conn }

func (writeFails) Write([]byte) (int, error) {
	return 0, errors.New("wsasend: An existing connection was forcibly closed by the remote host.")
}

// The state folder's refusal ends with --state's choice at the connector's start, and
// without it where an installer's __state-folder check gives it.
func TestStateFolderRefusalNamesStateWhereItCanBeChosen(t *testing.T) {
	state := t.TempDir()
	open := openToOthers(t, state)
	start := open + ", so another program could stand in for the connector: make the folder yours alone, or choose another with --state" + openedUp + modeFixFor(state)
	if err := stateFolderPrivate(state); err == nil || err.Error() != start {
		t.Errorf("the start's: %v, want %s", err, start)
	}
	installer := open + ", so another program could stand in for the connector: make the folder yours alone" + openedUp + modeFixFor(state)
	if err := cmdStateFolder([]string{state}); err == nil || err.Error() != installer {
		t.Errorf("the installer's: %v, want %s", err, installer)
	}
}

// A command refuses a state folder others can write into, and leaves it as it is: there
// another account or a sandboxed program could put a socket of its own in the connector's
// place. The connector refuses it too, makes nothing in it, and on Windows doesn't label
// it.
func TestStateFolderOthersCanWrite(t *testing.T) {
	state, err := os.MkdirTemp("", "ol") // a socket path has to be short
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { os.RemoveAll(state) })
	want := openToOthers(t, state) + ", so another program could stand in for the connector: make the folder yours alone, or choose another with --state" + openedUp + modeFixFor(state)
	if _, err := callDaemon(state, "status", time.Second); err == nil || err.Error() != want {
		t.Errorf("the CLI's call: %v, want %s", err, want)
	}
	if err := stateFolderPrivate(state); err == nil || err.Error() != want {
		t.Errorf("after the call: %v, want the folder as it was", err)
	}
	if _, err := callDaemon(filepath.Join(state, "not-made"), "status", time.Second); !errors.Is(err, errDaemonDown) {
		t.Errorf("a folder not made yet: %v, want %v", err, errDaemonDown)
	}
	label := labelOf(t, state)
	stopped := make(chan error, 1)
	go func() { stopped <- runDaemon(filepath.Join(state, "config.json"), state, devOptions{}, false) }()
	select {
	case err := <-stopped:
		if err == nil || err.Error() != want {
			t.Errorf("the connector: %v, want %s", err, want)
		}
	case <-time.After(10 * time.Second):
		t.Fatal("the connector started in the folder")
	}
	if made, err := os.ReadDir(state); err != nil || len(made) != 0 {
		t.Errorf("the connector made %v in the folder (%v)", made, err)
	}
	if now := labelOf(t, state); now != label {
		t.Errorf("the connector labeled the folder it refused: %q, was %q", now, label)
	}
}

// A sandboxed CLI says why, in the words App Review approved.
func TestSandboxedError(t *testing.T) {
	for which, want := range map[string]string{
		"an AppContainer":        "This command runs in a Windows sandbox (an AppContainer), and the connector takes no commands from sandboxed programs. Let your agent run it outside its sandbox, or run it in your own terminal.",
		"below medium integrity": "This command runs in a Windows sandbox (below medium integrity), and the connector takes no commands from sandboxed programs. Let your agent run it outside its sandbox, or run it in your own terminal.",
	} {
		if got := (sandboxedError{which}).Error(); got != want {
			t.Errorf("%s:\n got %q\nwant %q", which, got, want)
		}
	}
}

// A sandboxed MCP server says why in App Review's MCP words, from each tool that reads
// the connector's files or reaches it, before reading any: here the config can't be read.
func TestMCPSandboxedError(t *testing.T) {
	dir := t.TempDir()
	p := &paths{config: filepath.Join(dir, "config.json"), state: filepath.Join(dir, "state")}
	if err := os.Mkdir(p.config, 0o700); err != nil {
		t.Fatal(err)
	}
	defer func(was func() string) { inSandbox = was }(inSandbox)
	for which, want := range map[string]string{
		"an AppContainer":        "Ovenlight's MCP server runs in a Windows sandbox (an AppContainer), and the connector takes no commands from sandboxed programs. In VS Code, turn off chat.agent.sandbox.mcpServers so it starts outside the sandbox, or run ovenlight in your own terminal.",
		"below medium integrity": "Ovenlight's MCP server runs in a Windows sandbox (below medium integrity), and the connector takes no commands from sandboxed programs. In VS Code, turn off chat.agent.sandbox.mcpServers so it starts outside the sandbox, or run ovenlight in your own terminal.",
	} {
		inSandbox = func() string { return which }
		wantJSON, _ := json.Marshal(map[string]any{"content": []map[string]any{{"type": "text", "text": want}}, "isError": true})
		for tool, args := range map[string]string{"status": `{}`, "doctor": `{}`, "check_app": `{"slug": "notes"}`, "publish": `{"port": 4317, "name": "Notes"}`, "logs": `{"slug": "notes"}`} {
			res, rerr := handleMCP(rpcMessage{Method: "tools/call", Params: json.RawMessage(`{"name": "` + tool + `", "arguments": ` + args + `}`)}, p)
			got, _ := json.Marshal(res)
			if rerr != nil || string(got) != string(wantJSON) {
				t.Errorf("%s, %s:\n got %s, %v\nwant %s", which, tool, got, rerr, wantJSON)
			}
		}
		// A tool the server doesn't have is a JSON-RPC error, as outside a sandbox.
		if res, rerr := handleMCP(rpcMessage{Method: "tools/call", Params: json.RawMessage(`{"name": "nosuch"}`)}, p); rerr == nil || rerr.Code != -32602 {
			t.Errorf("%s, nosuch: %v, %v, want error -32602", which, res, rerr)
		}
	}
}

// The sandboxed CLI's twin: status and check say why before reading the config.
func TestCLISandboxedError(t *testing.T) {
	dir := t.TempDir()
	config := filepath.Join(dir, "config.json")
	if err := os.Mkdir(config, 0o700); err != nil {
		t.Fatal(err)
	}
	defer func(was func() string) { inSandbox = was }(inSandbox)
	inSandbox = func() string { return "below medium integrity" }
	paths := []string{"--config", config, "--state", filepath.Join(dir, "state")}
	for cmd, run := range map[string]func([]string) error{"status": cmdStatus, "check": cmdCheck} {
		args := paths
		if cmd == "check" {
			args = append([]string{"notes"}, paths...)
		}
		if err := runCommand(cmd, run, args); err == nil || err.Error() != (sandboxedError{"below medium integrity"}).Error() {
			t.Errorf("%s: %v, want the sandbox line", cmd, err)
		}
	}
}
