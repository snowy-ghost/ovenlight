package main

import (
	"strings"
	"testing"
)

// The connector takes commands only from a client running as its own user, at medium
// integrity or above, outside any AppContainer.
func TestPeerRefusal(t *testing.T) {
	for _, c := range []struct {
		name         string
		sameUser     bool
		appContainer bool
		integrity    uint32
		refusal      string // a part of the refusal, or "" when the client is admitted
	}{
		{"same user at medium", true, false, 0x2000, ""},
		{"same user at high", true, false, 0x3000, ""},
		{"same user at low", true, false, 0x1000, "below medium integrity"},
		{"same user at untrusted", true, false, 0, "below medium integrity"},
		{"AppContainer at low", true, true, 0x1000, "an AppContainer"},
		{"another user", false, false, 0x2000, "the client runs as another user"},
	} {
		err := peerRefusal(c.sameUser, c.appContainer, c.integrity)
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
