package core

import (
	"net"
	"strings"
	"testing"
)

// Whatever host an app's page asks the proxy for, the platform hears it in one spelling:
// ASCII lowercase with no trailing dot, so every spelling of the app's host counts for
// it, and a target with no port is never heard of.
func FuzzCalledHost(f *testing.F) {
	for _, s := range []string{"coach.example.ts.net:443", "COACH.Example.TS.NET.:443", "coach.example.ts.net..:443", "[fd7a:115c:a1e0::1]:443", "100.64.0.1:80", "no-port", ".:443", "É.ts.net:443"} {
		f.Add(s)
	}
	f.Fuzz(func(t *testing.T, target string) {
		var heard []string
		p := &proxy{calls: func(key, host string, reached bool) { heard = append(heard, host) }}
		p.called("app-key", target, true)
		p.called("node-key", target, true)
		host, _, err := net.SplitHostPort(target)
		if err != nil {
			if len(heard) != 0 {
				t.Errorf("%q, no host and port, was heard as %q", target, heard)
			}
			return
		}
		if len(heard) != 1 {
			t.Fatalf("%q was heard %d times, node keys included", target, len(heard))
		}
		got := heard[0]
		if strings.HasSuffix(got, ".") || strings.ContainsFunc(got, func(r rune) bool { return 'A' <= r && r <= 'Z' }) {
			t.Errorf("%q was heard as %q", target, got)
		}
		if !strings.EqualFold(strings.TrimRight(host, "."), got) {
			t.Errorf("%q was heard as %q, not its host", target, got)
		}
	})
}
