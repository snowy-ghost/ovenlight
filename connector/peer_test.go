package main

import (
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

// The connector takes commands only from a client running as its own user, at medium
// integrity or above, outside any AppContainer, with no restricting SIDs.
func TestPeerRefusal(t *testing.T) {
	for _, c := range []struct {
		name         string
		sameUser     bool
		appContainer bool
		restricted   bool
		integrity    uint32
		refusal      string // a part of the refusal, or "" when the client is admitted
	}{
		{"same user at medium", true, false, false, 0x2000, ""},
		{"same user at high", true, false, false, 0x3000, ""},
		{"restricted token at medium", true, false, true, 0x2000, "a restricted token"},
		{"restricted token at high", true, false, true, 0x3000, "a restricted token"},
		{"same user at low", true, false, false, 0x1000, "below medium integrity"},
		{"same user at untrusted", true, false, false, 0, "below medium integrity"},
		{"AppContainer at low", true, true, false, 0x1000, "an AppContainer"},
		{"AppContainer at medium", true, true, false, 0x2000, "an AppContainer"},
		{"same user just above medium", true, false, false, 0x2100, ""},
		{"same user just below medium", true, false, false, 0x1fff, "below medium integrity"},
		{"another user", false, false, false, 0x2000, "the client runs as another user"},
	} {
		err := peerRefusal(c.sameUser, c.appContainer, c.restricted, c.integrity)
		switch {
		case c.refusal == "" && err != nil:
			t.Errorf("%s: refused: %v", c.name, err)
		case c.refusal != "" && (err == nil || !strings.Contains(err.Error(), c.refusal)):
			t.Errorf("%s: got %v, want a refusal naming %q", c.name, err, c.refusal)
		}
	}
}

// A sandboxed CLI says why, in the words App Review approved.
func TestSandboxedError(t *testing.T) {
	for which, want := range map[string]string{
		"an AppContainer":        "This command runs in a Windows sandbox (an AppContainer), and the connector takes no commands from sandboxed programs, so they can't share your apps. Let your agent run it outside its sandbox, or run it in your own terminal.",
		"below medium integrity": "This command runs in a Windows sandbox (below medium integrity), and the connector takes no commands from sandboxed programs, so they can't share your apps. Let your agent run it outside its sandbox, or run it in your own terminal.",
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
		"an AppContainer":        "Ovenlight's MCP server runs in a Windows sandbox (an AppContainer), and the connector takes no commands from sandboxed programs, so they can't share your apps. In VS Code, turn off chat.agent.sandbox.mcpServers so it starts outside the sandbox, or run ovenlight in your own terminal.",
		"below medium integrity": "Ovenlight's MCP server runs in a Windows sandbox (below medium integrity), and the connector takes no commands from sandboxed programs, so they can't share your apps. In VS Code, turn off chat.agent.sandbox.mcpServers so it starts outside the sandbox, or run ovenlight in your own terminal.",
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
