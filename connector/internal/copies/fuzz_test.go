package copies

import (
	"net/url"
	"testing"
)

// Whatever the app's redirects say, LandsInCopy ends, and says a copy lands only when
// following its start page's redirects, each on the app's own host, reaches a page the
// copy holds that isn't one, without going round.
func FuzzLandsInCopy(f *testing.F) {
	f.Add(302, "/app", "/app", 200, "", "/x", 200, "")
	f.Add(302, "https://coach.example.ts.net/app", "/app", 301, "login", "/login", 200, "")
	f.Add(302, "/a", "/a", 302, "/", "/b", 200, "")
	f.Add(302, "//evil.example/", "/x", 200, "", "/y", 200, "")
	f.Add(307, "HTTPS://COACH.example.ts.net/b?x=1", "/b?x=1", 308, "../c", "/c", 200, "")
	f.Add(302, "/a\\b", "/a/b", 200, "", "/c", 200, "")
	f.Add(200, "", "/a", 302, "/", "/b", 302, "/a")
	const host = "coach.example.ts.net"
	f.Fuzz(func(t *testing.T, s0 int, l0, p1 string, s1 int, l1, p2 string, s2 int, l2 string) {
		entries := []Entry{
			{Path: "/", Status: s0, Headers: map[string]string{"Location": l0}},
			{Path: p1, Status: s1, Headers: map[string]string{"Location": l1}},
			{Path: p2, Status: s2, Headers: map[string]string{"Location": l2}},
		}
		got := LandsInCopy(entries, host)
		// The same walk, by a set of the pages seen rather than a count of hops.
		held := map[string]Entry{}
		for _, e := range entries {
			held[e.Path] = e
		}
		want, seen := true, map[string]bool{}
		for e := held["/"]; isRedirect(e.Status); {
			if seen[e.Path] {
				want = false
				break
			}
			seen[e.Path] = true
			loc := e.Headers["Location"]
			base, err := url.Parse(e.Path)
			u, locErr := url.Parse(loc)
			if err != nil || locErr != nil || !sameOrigin(e.Path, loc, host) {
				want = false
				break
			}
			next, ok := held[base.ResolveReference(u).RequestURI()]
			if !ok {
				want = false
				break
			}
			e = next
		}
		if got != want {
			t.Errorf("LandsInCopy = %v, want %v, for %+v", got, want, entries)
		}
	})
}
