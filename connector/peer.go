package main

import (
	"errors"
	"fmt"
)

// securityMandatoryMediumRID is SECURITY_MANDATORY_MEDIUM_RID, the integrity level of a
// normal Windows process.
const securityMandatoryMediumRID = 0x2000

// sandboxKind names the Windows sandbox a process runs in, from its token's AppContainer
// flag, restricting SIDs and integrity level, or returns "" for none. The connector takes
// no commands from a sandboxed process, or the process would escape its sandbox by minting
// invites and driving the owner's apps: checkPeer refuses one, and the CLI says why before
// dialing. A sandbox that runs commands as the owner at medium integrity, as Codex's
// unelevated one does, gives them a restricted token. The apps' standard token has no
// restricting SIDs.
func sandboxKind(appContainer, restricted bool, integrity uint32) string {
	switch {
	case appContainer:
		return "an AppContainer"
	case restricted:
		return "a restricted token"
	case integrity < securityMandatoryMediumRID:
		return "below medium integrity"
	}
	return ""
}

// peerRefusal is checkPeer's decision on Windows, given what the client's token says.
func peerRefusal(sameUser, appContainer, restricted bool, integrity uint32) error {
	if !sameUser {
		return errors.New("the client runs as another user")
	}
	if which := sandboxKind(appContainer, restricted, integrity); which != "" {
		return fmt.Errorf("the client is sandboxed: %s (0x%x)", which, integrity)
	}
	return nil
}

// inSandbox is ownSandbox, which tests replace.
var inSandbox = ownSandbox

// refuseSandboxed is the error of a process in a Windows sandbox, which checkPeer refuses.
// runCommand checks it before any command but mcp, guide and version, and the MCP server
// before each tool call but guide.
func refuseSandboxed() error {
	if which := inSandbox(); which != "" {
		return sandboxedError{which}
	}
	return nil
}

// sandboxedError is what the CLI says from inside a sandbox, and mcp what the MCP server's
// tools say.
type sandboxedError struct{ which string }

func (e sandboxedError) Error() string {
	return fmt.Sprintf("This command runs in a Windows sandbox (%s), and the connector takes no commands from sandboxed programs, so they can't share your apps. Let your agent run it outside its sandbox, or run it in your own terminal.", e.which)
}

// mcp is what the MCP server's tools say instead, since its agent started it sandboxed.
func (e sandboxedError) mcp() string {
	return fmt.Sprintf("Ovenlight's MCP server runs in a Windows sandbox (%s), and the connector takes no commands from sandboxed programs, so they can't share your apps. In VS Code, turn off chat.agent.sandbox.mcpServers so it starts outside the sandbox, or run ovenlight in your own terminal.", e.which)
}
