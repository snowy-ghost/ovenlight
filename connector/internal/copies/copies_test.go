package copies

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"slices"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/snowy-ghost/ovenlight/connector/internal/jsonfile"
)

const host = "coach.tail1.ts.net"

func TestKeepable(t *testing.T) {
	html := http.Header{"Content-Type": {"text/html"}}
	cases := []struct {
		name     string
		method   string
		target   string
		req      http.Header
		status   int
		resp     http.Header
		keepable bool
	}{
		{"a page", "GET", "/recipes?sort=new", nil, 200, html, true},
		{"a redirect", "GET", "/old", nil, 302, http.Header{"Location": {"/new"}}, true},
		{"no content", "GET", "/ping", nil, 204, nil, true},
		{"a write", "POST", "/recipes", nil, 200, html, false},
		{"HEAD", "HEAD", "/", nil, 200, html, false},
		{"a range", "GET", "/video.mp4", http.Header{"Range": {"bytes=0-"}}, 206, nil, false},
		{"a partial answer", "GET", "/video.mp4", nil, 206, nil, false},
		{"an upgrade", "GET", "/ws", http.Header{"Upgrade": {"websocket"}}, 200, nil, false},
		{"an error", "GET", "/missing", nil, 404, html, false},
		{"a server error", "GET", "/", nil, 500, html, false},
		{"confirmed with a 304", "GET", "/app.js", nil, 304, nil, true},
		{"a path a browser reads as another host", "GET", "//api/items", nil, 307, http.Header{"Location": {"/api/items"}}, false},
		{"no-store", "GET", "/me", nil, 200, http.Header{"Cache-Control": {"private, No-Store"}}, false},
		{"no-store in a second header", "GET", "/me", nil, 200, http.Header{"Cache-Control": {"private", "no-store"}}, false},
		{"no-cache is fine", "GET", "/feed", nil, 200, http.Header{"Cache-Control": {"no-cache"}}, true},
		{"a stream", "GET", "/events", nil, 200, http.Header{"Content-Type": {"text/event-stream; charset=utf-8"}}, false},
		{"the connector's own", "GET", "/__ovenlight/whoami", nil, 200, nil, false},
		{"an OAuth callback", "GET", "/callback?code=abc&state=xyz", nil, 302, http.Header{"Location": {"/"}}, false},
		{"a token", "GET", "/api?Access_Token=abc", nil, 200, nil, false},
		{"a key", "GET", "/share?key=abc", nil, 200, nil, false},
		{"a password", "GET", "/login?userPassword=abc", nil, 200, nil, false},
		{"an invite code", "GET", "/join?invite_code=abc", nil, 200, nil, false},
		{"a signed URL", "GET", "/file?X-Amz-Credential=a&X-Amz-Signature=b", nil, 200, nil, false},
		{"an access key", "GET", "/file?access_key=abc", nil, 200, nil, false},
		{"a session ID", "GET", "/app?sessionid=abc", nil, 200, nil, false},
		{"a passcode", "GET", "/door?passcode=1234", nil, 200, nil, false},
		{"a PIN", "GET", "/door?PIN=1234", nil, 200, nil, false},
		{"an authorization", "GET", "/api?authorization=abc", nil, 200, nil, false},
		{"a value that names a key", "GET", "/list?sort=key", nil, 200, html, true},
		{"an ordinary name that holds sig", "GET", "/tasks?assignee=sam", nil, 200, html, true},
		{"a query that can't be read", "GET", "/x?a=%zz", nil, 200, nil, false},
		{"an ordinary query", "GET", "/search?q=soup&page=2", nil, 200, html, true},
		{"a path too long to keep", "GET", "/search?q=" + strings.Repeat("a", maxPath), nil, 200, html, false},
		{"an Accept too long to keep", "GET", "/", http.Header{"Accept": {strings.Repeat("a", maxAccept+1)}}, 200, html, false},
	}
	for _, c := range cases {
		u, err := url.ParseRequestURI(c.target) // as a server reads a request's target
		if err != nil {
			t.Fatal(err)
		}
		if c.req == nil {
			c.req = http.Header{}
		}
		if c.resp == nil {
			c.resp = http.Header{}
		}
		if got := Keepable(c.method, u, c.req, c.status, c.resp) && !NoStore(c.resp); got != c.keepable {
			t.Errorf("%s: %v, want %v", c.name, got, c.keepable)
		}
	}
}

// clock is a settable time for a store.
type clock struct {
	mu  sync.Mutex
	now time.Time
}

func (c *clock) Now() time.Time      { c.mu.Lock(); defer c.mu.Unlock(); return c.now }
func (c *clock) add(d time.Duration) { c.mu.Lock(); c.now = c.now.Add(d); c.mu.Unlock() }
func newClock() *clock               { return &clock{now: time.Date(2026, 10, 11, 14, 2, 7, 0, time.UTC)} }
func storeIn(t *testing.T) (*Store, *clock) {
	t.Helper()
	s, c := Open(t.TempDir()), newClock()
	s.Now = c.Now
	t.Cleanup(s.Flush) // stops the save timer before the folder goes
	return s, c
}

// opens is the member asking the app for path themselves, as the connector notes it.
func opens(t *testing.T, s *Store, userID, path, accept string) {
	s.Opened(t.Context(), userID)
	s.Record(t.Context(), userID, path, accept)
}

func TestRecordKeepsRecentPathsAndSavesThem(t *testing.T) {
	s, c := storeIn(t)
	s.Record(t.Context(), "alex@example.com", "/a", "text/html")
	c.add(time.Minute)
	s.Record(t.Context(), "alex@example.com", "/a", "text/html") // seen again soon: nothing changes
	if r := s.members["alex@example.com"].Requests; len(r) != 1 || !r[0].Seen.Equal(c.Now().Add(-time.Minute)) {
		t.Fatalf("requests = %+v", r)
	}
	c.add(2 * time.Hour)
	s.Record(t.Context(), "alex@example.com", "/a", "application/json") // a new Accept is taken at once
	if r := s.members["alex@example.com"].Requests[0]; r.Accept != "application/json" || !r.Seen.Equal(c.Now()) {
		t.Fatalf("request = %+v", r)
	}
	for i := range maxRequests + 10 {
		c.add(time.Second)
		s.Record(t.Context(), "alex@example.com", "/p"+strings.Repeat("x", i), "")
	}
	r := s.members["alex@example.com"].Requests
	if len(r) != maxRequests || r[0].Path != "/p"+strings.Repeat("x", maxRequests+9) {
		t.Fatalf("%d requests, first %q", len(r), r[0].Path)
	}
	for _, req := range r {
		if req.Path == "/a" || req.Path == "/p" {
			t.Errorf("the least recently seen %q was kept", req.Path)
		}
	}
	// Paths not seen for a month go when the next one is recorded.
	c.add(requestTTL + time.Minute)
	s.Record(t.Context(), "alex@example.com", "/fresh", "")
	if r := s.members["alex@example.com"].Requests; len(r) != 1 {
		t.Errorf("%d requests after a month", len(r))
	}

	s.Flush()
	again := newStore(s.dir)
	t.Cleanup(again.Flush)
	again.Record(t.Context(), "sam", "/b", "")
	if r := again.members["alex@example.com"].Requests; len(r) != 1 || r[0].Path != "/fresh" {
		t.Errorf("reopened: %+v", again.members["alex@example.com"])
	}
}

// The store keeps wall clock times alone (see newStore), so a laptop's sleep counts toward
// its 30 days.
func TestTheStoreKeepsWallClockTimes(t *testing.T) {
	s := Open(t.TempDir())
	t.Cleanup(s.Flush)
	opens(t, s, "sam", "/a", "text/html")
	s.mu.Lock()
	last, seen := s.members["sam"].LastOpened, s.members["sam"].Requests[0].Seen
	s.mu.Unlock()
	for name, v := range map[string]time.Time{"LastOpened": last, "Seen": seen} {
		if v != v.Round(0) {
			t.Errorf("%s has a monotonic reading: %v", name, v)
		}
	}
}

// app answers as the identity headers say, and counts what it was asked.
type app struct {
	*httptest.Server
	asked atomic.Int32
}

func newApp(t *testing.T, handler http.HandlerFunc) *app {
	a := &app{}
	a.Server = httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		a.asked.Add(1)
		handler(w, r)
	}))
	t.Cleanup(a.Close)
	return a
}

// fetchAs asks the app as userID, as the connector would.
func (a *app) fetchAs(userID string) Fetch {
	client := &http.Client{CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}
	return func(ctx context.Context, _, path, accept string) (*http.Response, error) {
		req, err := http.NewRequestWithContext(ctx, http.MethodGet, a.URL+path, nil)
		if err != nil {
			return nil, err
		}
		req.Header.Set("Ovenlight-User-Id", userID)
		if accept != "" {
			req.Header.Set("Accept", accept)
		}
		return client.Do(req)
	}
}

func recipes(w http.ResponseWriter, r *http.Request) {
	switch r.URL.Path {
	case "/":
		w.Header().Set("Content-Type", "text/html")
		w.Header().Set("Set-Cookie", "session=1")
		w.Header().Set("Content-Security-Policy", "default-src 'self'")
		w.Header().Set("Cache-Control", "max-age=60")
		w.Write([]byte("<h1>Recipes for " + r.Header.Get("Ovenlight-User-Id") + "</h1>"))
	case "/app.js":
		w.Header().Set("Content-Type", "text/javascript")
		w.Write([]byte("start()"))
	case "/old":
		http.Redirect(w, r, "/", http.StatusFound)
	case "/away":
		http.Redirect(w, r, "https://example.com/", http.StatusFound)
	case "/login":
		http.Redirect(w, r, "/session?token=abc", http.StatusFound)
	case "/signin":
		http.Redirect(w, r, "/#access_token=abc", http.StatusFound)
	case "/me":
		w.Header().Set("Cache-Control", "no-store")
		w.Write([]byte("private"))
	case "/broken":
		http.Error(w, "boom", http.StatusInternalServerError)
	default:
		http.NotFound(w, r)
	}
}

// Writes during a build don't keep its caller waiting on build after build: it gets the
// build it started, and the next call makes a new one.
func TestBuildDuringWrites(t *testing.T) {
	s, _ := storeIn(t)
	opens(t, s, "sam", "/", "")
	var builds atomic.Int32
	fetch := func(context.Context, string, string, string) (*http.Response, error) {
		s.Wrote()
		builds.Add(1)
		rec := httptest.NewRecorder()
		rec.Header().Set("Content-Type", "text/html")
		rec.WriteString("<h1>Hello</h1>")
		return rec.Result(), nil
	}
	ctx, cancel := context.WithTimeout(t.Context(), 2*time.Second)
	defer cancel()
	if man, err := s.Build(ctx, "sam", host, nil, fetch); err != nil || len(man.Entries) != 1 || builds.Load() != 1 {
		t.Fatalf("Build = %v, %v after %d builds", man, err, builds.Load())
	}
	if _, err := s.Build(ctx, "sam", host, nil, fetch); err != nil || builds.Load() != 2 {
		t.Fatalf("the next Build: %v after %d builds", err, builds.Load())
	}
}

// A copy carries the store's limit, MaxAge until one is set, and one made under another
// limit is built again rather than handed out, however fresh.
func TestBuildCarriesTheLimit(t *testing.T) {
	s, _ := storeIn(t)
	opens(t, s, "sam", "/", "")
	var builds atomic.Int32
	fetch := func(context.Context, string, string, string) (*http.Response, error) {
		builds.Add(1)
		rec := httptest.NewRecorder()
		rec.Header().Set("Content-Type", "text/html")
		rec.WriteString("<h1>Hello</h1>")
		return rec.Result(), nil
	}
	man, err := s.Build(t.Context(), "sam", host, nil, fetch)
	if data, _ := json.Marshal(man); err != nil || man.MaxAge != MaxAge || MaxAge != 2592000 || !strings.Contains(string(data), `"maxAge":2592000,`) {
		t.Fatalf("the default: %s, %v", data, err)
	}
	week := int64(7 * 24 * 60 * 60)
	s.SetMaxAge(week)
	if man, err := s.Build(t.Context(), "sam", host, nil, fetch); err != nil || man.MaxAge != week || builds.Load() != 2 {
		t.Fatalf("a week: %+v, %v after %d builds", man, err, builds.Load())
	}
	if man, err := s.Build(t.Context(), "sam", host, nil, fetch); err != nil || man.MaxAge != week || builds.Load() != 2 {
		t.Errorf("a week again: %+v, %v after %d builds", man, err, builds.Load())
	}
	s.SetMaxAge(0)
	if man, err := s.Build(t.Context(), "sam", host, nil, fetch); err != nil || man.MaxAge != MaxAge || builds.Load() != 3 {
		t.Errorf("back to the default: %+v, %v after %d builds", man, err, builds.Load())
	}
}

func TestBuildReplaysAsTheMember(t *testing.T) {
	s, _ := storeIn(t)
	a := newApp(t, recipes)
	for _, p := range []string{"/app.js", "/old", "/away", "/login", "/signin", "/me", "/broken", "/deleted"} {
		opens(t, s, "sam", p, "")
	}
	man, err := s.Build(t.Context(), "sam", host, map[string]string{"role": "guest"}, a.fetchAs("guest:sam"))
	if err != nil {
		t.Fatal(err)
	}
	if man.Version != Version || string(man.Whoami) != `{"role":"guest"}` || !man.Made.Equal(newClock().Now()) {
		t.Errorf("manifest = %+v", man)
	}
	var answered []string
	for _, e := range man.Entries {
		answered = append(answered, e.Path)
	}
	if strings.Join(answered, " ") != "/ /app.js /old" {
		t.Fatalf("answered = %v", answered)
	}
	home, old := man.Entries[0], man.Entries[2]
	if home.Status != 200 || home.Headers["Content-Type"] != "text/html" || home.Headers["Content-Security-Policy"] != "default-src 'self'" ||
		len(home.Headers) != 2 {
		t.Errorf("home = %+v", home)
	}
	if old.Status != 302 || old.Headers["Location"] != "/" {
		t.Errorf("redirect = %+v", old)
	}
	path, ok := s.Body("sam", home.Body)
	if !ok {
		t.Fatal("sam can't read their own body")
	}
	if body, _ := os.ReadFile(path); string(body) != "<h1>Recipes for guest:sam</h1>" || home.Size != int64(len(body)) {
		t.Errorf("body = %q", body)
	}
	// Paths that are gone, became no-store, or redirect away or to a secret (a token in
	// a fragment, too) aren't asked
	// again, but one that failed is, and the start page, once answered, is kept like the rest.
	if got := paths(s, "sam"); got != "/app.js /old /broken /" {
		t.Errorf("kept = %v", got)
	}
}

// paths is what the member's file says they used, most recently seen first.
func paths(s *Store, userID string) string {
	s.mu.Lock()
	defer s.mu.Unlock()
	var out []string
	for _, r := range s.members[userID].Requests {
		out = append(out, r.Path)
	}
	return strings.Join(out, " ")
}

// Each member gets only the bodies their own copy names.
func TestBodiesAreOnlyTheMembersOwn(t *testing.T) {
	s, _ := storeIn(t)
	a := newApp(t, recipes)
	opens(t, s, "alex@example.com", "/", "text/html")
	opens(t, s, "sam", "/", "text/html")
	alex, _ := s.Build(t.Context(), "alex@example.com", host, nil, a.fetchAs("alex@example.com"))
	sam, _ := s.Build(t.Context(), "sam", host, nil, a.fetchAs("guest:sam"))
	if alex.Entries[0].Body == sam.Entries[0].Body {
		t.Fatal("two people's pages share a body")
	}
	if _, ok := s.Body("sam", alex.Entries[0].Body); ok {
		t.Error("sam read alex's page")
	}
	for _, bad := range []string{"", "../members", strings.ToUpper(sam.Entries[0].Body), sam.Entries[0].Body + "0"} {
		if _, ok := s.Body("sam", bad); ok {
			t.Errorf("%q served", bad)
		}
	}
}

func TestBuildIsReusedWhileFreshAndRunsOnce(t *testing.T) {
	s, c := storeIn(t)
	release := make(chan struct{})
	a := newApp(t, func(w http.ResponseWriter, r *http.Request) {
		<-release
		w.Write([]byte("hi"))
	})
	opens(t, s, "sam", "/", "text/html")
	var wg sync.WaitGroup
	for range 3 {
		wg.Add(1)
		go func() {
			defer wg.Done()
			if _, err := s.Build(t.Context(), "sam", host, nil, a.fetchAs("guest:sam")); err != nil {
				t.Error(err)
			}
		}()
	}
	time.Sleep(50 * time.Millisecond)
	close(release)
	wg.Wait()
	if n := a.asked.Load(); n != 1 {
		t.Errorf("three callers asked the app %d times", n)
	}
	c.add(Fresh - time.Second)
	s.Build(t.Context(), "sam", host, nil, a.fetchAs("guest:sam"))
	c.add(2 * time.Second)
	s.Build(t.Context(), "sam", host, nil, a.fetchAs("guest:sam"))
	if n := a.asked.Load(); n != 2 {
		t.Errorf("asked %d times, want a second build once the copy was a minute old", n)
	}
	// A copy made while the clock ran a day ahead isn't fresh once the clock is set right.
	c.add(24 * time.Hour)
	s.Build(t.Context(), "sam", host, nil, a.fetchAs("guest:sam"))
	c.add(-22 * time.Hour)
	s.Build(t.Context(), "sam", host, nil, a.fetchAs("guest:sam"))
	if n := a.asked.Load(); n != 4 {
		t.Errorf("asked %d times, want a build once the clock was set back", n)
	}
	// And an open, and a path, noted while the clock ran ahead move back with the next one.
	c.add(24 * time.Hour)
	opens(t, s, "sam", "/", "text/html")
	c.add(-24 * time.Hour)
	opens(t, s, "sam", "/", "text/html")
	s.mu.Lock()
	last, seen := s.members["sam"].LastOpened, s.members["sam"].Requests[0].Seen
	s.mu.Unlock()
	if !last.Equal(c.Now()) || !seen.Equal(c.Now()) {
		t.Errorf("last opened %v, / seen %v, now %v", last, seen, c.Now())
	}
}

// A fresh copy, or a fresh failure, is the name it was fetched through: its node renamed
// since, the next build fetches through the new one.
func TestAFreshBuildIsOnlyForItsHost(t *testing.T) {
	s, _ := storeIn(t)
	const renamed = "renamed.tail1234.ts.net"
	a := newApp(t, func(w http.ResponseWriter, r *http.Request) { w.Write([]byte("hi")) })
	down := func(context.Context, string, string, string) (*http.Response, error) {
		return nil, errors.New("connection refused")
	}
	opens(t, s, "sam", "/", "text/html")
	if _, err := s.Build(t.Context(), "sam", host, nil, down); !errors.Is(err, ErrUnavailable) {
		t.Fatalf("err = %v", err)
	}
	for _, h := range []string{renamed, renamed, host} {
		if _, err := s.Build(t.Context(), "sam", h, nil, a.fetchAs("guest:sam")); err != nil {
			t.Fatalf("%s: %v", h, err)
		}
	}
	if n := a.asked.Load(); n != 2 {
		t.Errorf("asked %d times, want a build for each name and none for the same name again", n)
	}
}

func TestBuildWithoutAnAnswerIsUnavailable(t *testing.T) {
	s, c := storeIn(t)
	opens(t, s, "sam", "/", "text/html")
	down := func(context.Context, string, string, string) (*http.Response, error) {
		return nil, errors.New("connection refused")
	}
	if _, err := s.Build(t.Context(), "sam", host, nil, down); !errors.Is(err, ErrNoAnswer) || !errors.Is(err, ErrUnavailable) {
		t.Errorf("err = %v", err)
	}
	// Server errors are no answer either, though the app is up, and a failure is answered
	// again for a minute without asking the app.
	c.add(Fresh)
	a := newApp(t, func(w http.ResponseWriter, r *http.Request) { http.Error(w, "no", http.StatusServiceUnavailable) })
	for range 2 {
		if man, err := s.Build(t.Context(), "sam", host, nil, a.fetchAs("guest:sam")); !errors.Is(err, ErrUnavailable) || errors.Is(err, ErrNoAnswer) {
			t.Errorf("man = %+v, err = %v", man, err)
		}
	}
	if n := a.asked.Load(); n != 1 {
		t.Errorf("asked %d times", n)
	}
	// A failure from while the clock ran ahead is no reason not to ask once it's set back.
	c.add(-time.Hour)
	s.Build(t.Context(), "sam", host, nil, a.fetchAs("guest:sam"))
	if n := a.asked.Load(); n != 2 {
		t.Errorf("asked %d times once the clock was set back", n)
	}
	// Nor, once the sweep has settled it, when the clock catches up to it.
	c.add(Fresh)
	s.Build(t.Context(), "sam", host, nil, a.fetchAs("guest:sam"))
	c.add(-time.Hour)
	s.Keep(func(string) bool { return true })
	c.add(time.Hour)
	s.Build(t.Context(), "sam", host, nil, a.fetchAs("guest:sam"))
	if n := a.asked.Load(); n != 4 {
		t.Errorf("asked %d times once the clock caught up to a failure the sweep settled", n)
	}
}

// An app that refuses this person its start page, and still does a while later, has no
// copy for them: the last one goes with its bodies, and their phone, told so, deletes its
// own. A refusal that doesn't last, as while a build tool empties its folder, costs
// nothing. Both hold however many pages the person opened after the start page.
func TestARefusedStartPageIsNoCopy(t *testing.T) {
	s, c := storeIn(t)
	var refused atomic.Bool
	a := newApp(t, func(w http.ResponseWriter, r *http.Request) {
		if refused.Load() {
			http.Error(w, "no", http.StatusForbidden)
			return
		}
		w.Write([]byte("page " + r.URL.Path))
	})
	build := func() (*Manifest, error) { return s.Build(t.Context(), "sam", host, nil, a.fetchAs("guest:sam")) }
	opens(t, s, "sam", "/", "text/html")
	for i := range maxRequests {
		c.add(time.Second)
		opens(t, s, "sam", "/p"+strconv.Itoa(i), "")
	}
	first, err := build()
	if err != nil {
		t.Fatal(err)
	}
	for _, step := range []struct {
		after   time.Duration
		refused bool
		noCopy  bool
	}{
		{Fresh, true, false},                // a moment's refusal: the app gives nothing new, so the last copy stays
		{Fresh, false, false},               // answering again forgets it
		{Fresh, true, false},                // so this one starts over
		{refusalGrace - Fresh, true, false}, // still within the grace
		{Fresh, true, true},                 // refused all that while: no copy
	} {
		c.add(step.after)
		refused.Store(step.refused)
		man, err := build()
		if got := errors.Is(err, ErrNoCopy); got != step.noCopy {
			t.Fatalf("%+v: man = %+v, err = %v", step, man, err)
		}
		if n := len(strings.Fields(paths(s, "sam"))); n != maxRequests+1 {
			t.Errorf("%+v: %d paths kept", step, n)
		}
	}
	if _, ok := s.Body("sam", first.Entries[0].Body); ok {
		t.Error("the last copy's page is still served")
	}
	removedSoon(t, filepath.Join(s.dir, "bodies", first.Entries[0].Body))
}

// A start page too large for any copy, here for the headers a copy keeps, is one a copy
// can't keep, as a refusal is: within refusalGrace its last answer stands in, and once it
// still is after it, the member has no copy.
func TestAnOversizedStartPageCountsAsARefusal(t *testing.T) {
	s, c := storeIn(t)
	var big atomic.Bool
	a := newApp(t, func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/" && big.Load() {
			w.Header().Set("Content-Security-Policy", strings.Repeat("a", maxManifest))
		}
		w.Write([]byte("page " + r.URL.Path))
	})
	build := func() (*Manifest, error) { return s.Build(t.Context(), "sam", host, nil, a.fetchAs("guest:sam")) }
	opens(t, s, "sam", "/", "text/html")
	opens(t, s, "sam", "/ui", "text/html")
	if man, err := build(); err != nil || entry(man, "/") == nil {
		t.Fatalf("first: man = %+v, err = %v", man, err)
	}
	big.Store(true)
	c.add(Fresh)
	if man, err := build(); err != nil || entry(man, "/") == nil || len(entry(man, "/").Headers["Content-Security-Policy"]) != 0 {
		t.Errorf("oversized within the grace: man = %+v, err = %v", man, err)
	}
	c.add(refusalGrace)
	if man, err := build(); !errors.Is(err, ErrNoCopy) {
		t.Errorf("oversized after the grace: man = %+v, err = %v", man, err)
	}
}

// A refusal first noted while the clock ran ahead still ends the copy once the grace has
// passed after the clock was set right, not once the clock catches up.
func TestARefusalNotedAheadStillEnds(t *testing.T) {
	s, c := storeIn(t)
	var refused atomic.Bool
	a := newApp(t, func(w http.ResponseWriter, r *http.Request) {
		if refused.Load() {
			http.Error(w, "no", http.StatusForbidden)
			return
		}
		w.Write([]byte("page " + r.URL.Path))
	})
	build := func() (*Manifest, error) { return s.Build(t.Context(), "sam", host, nil, a.fetchAs("guest:sam")) }
	opens(t, s, "sam", "/", "text/html")
	if _, err := build(); err != nil {
		t.Fatal(err)
	}
	c.add(6 * time.Hour)
	refused.Store(true)
	build()
	c.add(-6 * time.Hour)
	var err error
	for i := range 60 {
		c.add(time.Minute + time.Second)
		if i%3 == 0 {
			s.Keep(func(string) bool { return true })
		}
		_, err = build()
	}
	if !errors.Is(err, ErrNoCopy) {
		t.Errorf("refused for an hour since the clock was set right: err = %v", err)
	}
}

// A refusal is due from the grace's end, a Fresh after the last copy or failure, until a
// build finishes: whether it ends the copy, finds the start page answered again, keeps a
// copy with the start page failing rather than refused, or fails. A start page answered
// again within the grace ends it too. A clock set back during the grace holds it until the
// clock catches up, or until a build settles the refusal and its grace passes from there.
func TestARefusalIsDueUntilABuildAfterTheGrace(t *testing.T) {
	type step struct {
		answer string // what the app answers the build, if any: "pages", "refuses" its start page, "fails" its start page or is "down"
		after  time.Duration
		due    bool
	}
	grace := []step{{"", refusalGrace - time.Second, false}, {"", time.Second, true}}
	for _, tc := range []struct {
		name  string
		steps []step
	}{
		{"the copy ends", append(grace, step{"refuses", Fresh, false})},
		{"answered again after the grace", append(grace, step{"pages", time.Hour, false})},
		{"the start page fails after the grace", append(grace, step{"fails", time.Hour, false})},
		{"the app is down after the grace", append(grace, step{"down", Fresh, false}, step{"", time.Hour, false})},
		{"answered again within the grace", []step{{"pages", refusalGrace / 2, false}, {"", refusalGrace, false}}},
		{"a copy made just before the grace's end", []step{{"refuses", refusalGrace - time.Second, false}, {"", Fresh - time.Second, false}, {"", time.Second, true}}},
		{"a failure just before the grace's end", []step{{"down", refusalGrace - time.Second, false}, {"", Fresh - time.Second, false}, {"", time.Second, true}}},
		{"a clock set back, until it catches up", []step{{"", refusalGrace / 2, false}, {"", -time.Hour, false}, {"", time.Hour + refusalGrace/2 - time.Second, false}, {"", time.Second, true}}},
		{"a clock set back, then a build", []step{{"", refusalGrace / 2, false}, {"", -time.Hour, false}, {"refuses", time.Minute, false}, {"", refusalGrace - time.Second, false}, {"", time.Second, true}}},
	} {
		t.Run(tc.name, func(t *testing.T) {
			s, c := storeIn(t)
			var answer atomic.Value
			answer.Store("pages")
			a := newApp(t, func(w http.ResponseWriter, r *http.Request) {
				switch start := r.URL.Path == "/"; {
				case answer.Load() == "down":
					w.WriteHeader(http.StatusServiceUnavailable)
				case start && answer.Load() == "refuses":
					w.WriteHeader(http.StatusForbidden)
				case start && answer.Load() == "fails":
					w.WriteHeader(http.StatusInternalServerError)
				default:
					w.Write([]byte("page " + r.URL.Path))
				}
			})
			build := func() (*Manifest, error) { return s.Build(t.Context(), "sam", host, nil, a.fetchAs("guest:sam")) }
			opens(t, s, "sam", "/", "text/html")
			opens(t, s, "sam", "/app.js", "")
			if _, err := build(); err != nil {
				t.Fatal(err)
			}
			c.add(Fresh)
			answer.Store("refuses")
			if man, err := build(); err != nil || s.RefusalDue("sam") {
				t.Fatalf("the refusal's first build: man = %+v, err = %v, due %v", man, err, s.RefusalDue("sam"))
			}
			for i, st := range tc.steps {
				c.add(st.after)
				if st.answer != "" {
					answer.Store(st.answer)
					build()
				}
				if got := s.RefusalDue("sam"); got != st.due {
					t.Fatalf("step %d %+v: due %v, want %v", i, st, got, st.due)
				}
			}
		})
	}
}

// A member who never opened / starts somewhere else, and / refused costs them nothing,
// even after builds got answers for it.
func TestAStartPageElsewhere(t *testing.T) {
	s, c := storeIn(t)
	var refused atomic.Bool
	a := newApp(t, func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/" && refused.Load() {
			http.NotFound(w, r)
			return
		}
		w.Write([]byte("page " + r.URL.Path))
	})
	opens(t, s, "sam", "/ui", "text/html")
	build := func() (*Manifest, error) { return s.Build(t.Context(), "sam", host, nil, a.fetchAs("guest:sam")) }
	if man, err := build(); err != nil || entry(man, "/") == nil {
		t.Fatalf("man = %+v, err = %v", man, err)
	}
	refused.Store(true)
	for _, after := range []time.Duration{Fresh, refusalGrace} {
		c.add(after)
		if man, err := build(); err != nil || entry(man, "/ui") == nil || entry(man, "/") != nil {
			t.Errorf("after %v: man = %+v, err = %v", after, man, err)
		}
	}
}

// A start page elsewhere that the app refuses at one build drops out of the member's paths
// then, since the member may no longer be allowed it: the builds after it make copies
// without it, which their phone never shows, asking the app nothing for it, until the
// member opens it again.
func TestAStartPageElsewhereRefusedOnceComesBackOnlyAtItsNextOpen(t *testing.T) {
	s, c := storeIn(t)
	var refused atomic.Bool
	var askedUI atomic.Int32
	a := newApp(t, func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/ui" {
			askedUI.Add(1)
			if refused.Load() {
				http.NotFound(w, r)
				return
			}
		}
		w.Write([]byte("page " + r.URL.Path))
	})
	build := func() (*Manifest, error) { return s.Build(t.Context(), "sam", host, nil, a.fetchAs("guest:sam")) }
	opens(t, s, "sam", "/ui", "text/html")
	if man, err := build(); err != nil || entry(man, "/ui") == nil {
		t.Fatalf("first: man = %+v, err = %v", man, err)
	}
	refused.Store(true)
	c.add(Fresh)
	if man, err := build(); err != nil || entry(man, "/ui") != nil || entry(man, "/") == nil {
		t.Errorf("refused: man = %+v, err = %v", man, err)
	}
	refused.Store(false)
	asked := askedUI.Load()
	c.add(Fresh)
	if man, err := build(); err != nil || entry(man, "/ui") != nil || askedUI.Load() != asked {
		t.Errorf("answering again: man = %+v, err = %v, /ui asked %d times more", man, err, askedUI.Load()-asked)
	}
	opens(t, s, "sam", "/ui", "text/html")
	c.add(Fresh)
	if man, err := build(); err != nil || entry(man, "/ui") == nil {
		t.Errorf("opened again: man = %+v, err = %v", man, err)
	}
}

// A build that can't keep the start page the member opened, not even its last answer,
// makes no new copy, since no phone shows one without it, and one the app refuses still
// ends their copy after refusalGrace.
func TestAnOpenedStartPageWithoutAnAnswerIsNoNewCopy(t *testing.T) {
	for _, status := range []int{http.StatusForbidden, http.StatusInternalServerError} {
		s, c := storeIn(t)
		a := newApp(t, func(w http.ResponseWriter, r *http.Request) {
			if r.URL.Path == "/" {
				http.Error(w, "no", status)
				return
			}
			w.Write([]byte("page " + r.URL.Path))
		})
		build := func() (*Manifest, error) { return s.Build(t.Context(), "sam", host, nil, a.fetchAs("guest:sam")) }
		opens(t, s, "sam", "/", "text/html")
		opens(t, s, "sam", "/ui", "text/html")
		if man, err := build(); !errors.Is(err, ErrUnavailable) || errors.Is(err, ErrNoAnswer) {
			t.Errorf("%d: man = %+v, err = %v", status, man, err)
		}
		c.add(refusalGrace)
		if man, err := build(); status == http.StatusForbidden && !errors.Is(err, ErrNoCopy) ||
			status != http.StatusForbidden && (!errors.Is(err, ErrUnavailable) || errors.Is(err, ErrNoCopy)) {
			t.Errorf("%d after the grace: man = %+v, err = %v", status, man, err)
		}
	}
}

// Forget leaves a member only whether they opened the start page and since when the app
// refuses it: no copy until they open the app again, and a refusal that began before
// ends the copy on time, whatever they open first. Kept by Keep until it ages out.
func TestForgetKeepsOnlyTheStartPagesRecord(t *testing.T) {
	s, c := storeIn(t)
	var refused atomic.Bool
	a := newApp(t, func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/" && refused.Load() {
			http.Error(w, "no", http.StatusForbidden)
			return
		}
		w.Write([]byte("page " + r.URL.Path))
	})
	build := func() (*Manifest, error) { return s.Build(t.Context(), "sam", host, nil, a.fetchAs("guest:sam")) }
	opens(t, s, "sam", "/", "text/html")
	opens(t, s, "sam", "/p", "")
	opens(t, s, "kim", "/k", "")
	first, err := build()
	if err != nil {
		t.Fatal(err)
	}
	refused.Store(true)
	c.add(Fresh)
	build()
	s.Forget("sam")
	s.Forget("kim") // never opened /: nothing stays
	s.Keep(func(string) bool { return true })
	if rs, _ := s.Requests("sam"); len(rs) != 1 || rs[0].Path != "/" || !rs[0].Opened {
		t.Errorf("paths kept: %+v", rs)
	}
	if _, ok := s.members["kim"]; ok {
		t.Error("kim's record stays")
	}
	for _, e := range first.Entries {
		if _, ok := s.Body("sam", e.Body); ok || s.Keeps("sam", host) {
			t.Error("the copy stays")
		}
		removedSoon(t, filepath.Join(s.dir, "bodies", e.Body))
	}
	if _, err := build(); !errors.Is(err, ErrNoCopy) {
		t.Errorf("before an open: err = %v", err)
	}
	r := newStore(s.dir)
	r.Now = c.Now
	if rs, opened := r.Requests("sam"); len(rs) != 1 || rs[0].Path != "/" || !rs[0].Opened || !opened.IsZero() {
		t.Errorf("read back: %+v, opened %v", rs, opened)
	}
	s.Opened(t.Context(), "sam")
	s.Record(t.Context(), "sam", "/p", "")
	if _, err := build(); !errors.Is(err, ErrUnavailable) {
		t.Errorf("within the grace: err = %v", err)
	}
	c.add(refusalGrace)
	if _, err := build(); !errors.Is(err, ErrNoCopy) {
		t.Errorf("refused since before Forget: err = %v", err)
	}
	// Unopened, the record ages out as the start page's does.
	s.Forget("sam")
	c.add(requestTTL + time.Second)
	s.Keep(func(string) bool { return true })
	if _, ok := s.members["sam"]; ok {
		t.Error("the record outlives a month")
	}
}

// Forget replaces the member's file in one write: when that write fails, as when the
// connector stops before it, the file read back is the old one whole, its copy's bodies
// still there, never no record at all. The next save writes the new one.
func TestForgetReplacesTheMembersFileInOneWrite(t *testing.T) {
	s, c := storeIn(t)
	var refused atomic.Bool
	a := newApp(t, func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/" && refused.Load() {
			http.Error(w, "no", http.StatusForbidden)
			return
		}
		w.Write([]byte("page " + r.URL.Path))
	})
	opens(t, s, "sam", "/", "text/html")
	opens(t, s, "sam", "/p", "")
	first, err := s.Build(t.Context(), "sam", host, nil, a.fetchAs("guest:sam"))
	if err != nil {
		t.Fatal(err)
	}
	refused.Store(true)
	c.add(Fresh)
	s.Build(t.Context(), "sam", host, nil, a.fetchAs("guest:sam"))
	s.Flush()
	refusedSince := c.Now()
	readBack := func() *member {
		r := newStore(s.dir)
		r.mu.Lock()
		defer r.mu.Unlock()
		r.loadLocked()
		return r.members["sam"]
	}
	writeMember = func(string, []byte) error { return errors.New("disk full") }
	t.Cleanup(func() { writeMember = jsonfile.WriteFile })
	if err := s.Forget("sam"); err == nil || err.Error() != "disk full" {
		t.Errorf("Forget with the write failing: %v", err)
	}
	if m := readBack(); m == nil || !m.RefusedSince.Equal(refusedSince) || m.Manifest == nil || len(m.Requests) != 2 {
		t.Fatalf("read back after a failed write: %+v", m)
	}
	for _, e := range first.Entries {
		if _, err := os.Stat(filepath.Join(s.dir, "bodies", e.Body)); err != nil {
			t.Errorf("the saved copy's %s: %v", e.Path, err)
		}
	}
	writeMember = jsonfile.WriteFile
	s.Flush()
	if m := readBack(); m == nil || !m.RefusedSince.Equal(refusedSince) || m.Manifest != nil || len(m.Requests) != 1 || m.Requests[0].Path != "/" || !m.Requests[0].Opened {
		t.Errorf("read back once saved: %+v", m)
	}
}

// Forget of a member who never opened the start page removes their file, and says so when
// it can't.
func TestForgetSaysWhenItCantRemoveTheFile(t *testing.T) {
	s, _ := storeIn(t)
	opens(t, s, "kim", "/k", "")
	s.Flush()
	removeMember = func(string) error { return errors.New("access denied") }
	t.Cleanup(func() { removeMember = jsonfile.Remove })
	if err := s.Forget("kim"); err == nil || err.Error() != "access denied" {
		t.Errorf("Forget with the removal failing: %v", err)
	}
	removeMember = jsonfile.Remove
	if err := s.Forget("kim"); err != nil {
		t.Errorf("Forget again: %v", err)
	}
	if _, err := os.Stat(s.memberPath("kim")); !os.IsNotExist(err) {
		t.Errorf("kim's file: %v", err)
	}
}

// What the app refuses along with the start page keeps its last answer while the
// refusal may be a moment's, and is asked for again.
func TestPathsRefusedWithTheStartPage(t *testing.T) {
	s, c := storeIn(t)
	var emptied atomic.Bool
	var version atomic.Int32
	a := newApp(t, func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/api/items" && emptied.Load() {
			http.NotFound(w, r)
			return
		}
		w.Write([]byte(r.URL.Path + " " + strconv.Itoa(int(version.Load()))))
	})
	for _, path := range []string{"/", "/app.js", "/api/items"} {
		opens(t, s, "sam", path, "")
	}
	build := func() (*Manifest, error) { return s.Build(t.Context(), "sam", host, nil, a.fetchAs("guest:sam")) }
	first, err := build()
	if err != nil {
		t.Fatal(err)
	}
	emptied.Store(true)
	version.Store(1)
	c.add(Fresh)
	man, err := build()
	if err != nil || len(man.Entries) != 3 || entry(man, "/app.js").Body != entry(first, "/app.js").Body || entry(man, "/api/items").Body == entry(first, "/api/items").Body {
		t.Fatalf("while refused: man = %+v, err = %v", man, err)
	}
	emptied.Store(false)
	c.add(Fresh)
	if man, err := build(); err != nil || entry(man, "/app.js").Body == entry(first, "/app.js").Body {
		t.Errorf("answered again: man = %+v, err = %v", man, err)
	}
}

// removedSoon waits for a file the build deletes after its caller has the copy.
func removedSoon(t *testing.T, path string) {
	t.Helper()
	for deadline := time.Now().Add(5 * time.Second); ; time.Sleep(10 * time.Millisecond) {
		if _, err := os.Stat(path); os.IsNotExist(err) {
			return
		} else if time.Now().After(deadline) {
			t.Fatalf("%s: %v", path, err)
		}
	}
}

// A path the app fails to answer, or is too busy to, keeps its last answer. One it refuses
// doesn't, and isn't asked again.
func TestFailuresKeepTheLastAnswer(t *testing.T) {
	s, c := storeIn(t)
	var mu sync.Mutex
	status := map[string]int{}
	a := newApp(t, func(w http.ResponseWriter, r *http.Request) {
		mu.Lock()
		code := status[r.URL.Path]
		mu.Unlock()
		if code != 0 {
			http.Error(w, "no", code)
			return
		}
		w.Write([]byte("page " + r.URL.Path))
	})
	set := func(path string, code int) { mu.Lock(); status[path] = code; mu.Unlock() }
	opens(t, s, "sam", "/app.js", "")
	opens(t, s, "sam", "/about", "")
	first, _ := s.Build(t.Context(), "sam", host, nil, a.fetchAs("guest:sam"))

	c.add(Fresh)
	set("/", http.StatusInternalServerError)
	set("/app.js", http.StatusTooManyRequests)
	second, err := s.Build(t.Context(), "sam", host, nil, a.fetchAs("guest:sam"))
	for _, p := range []string{"/", "/app.js"} {
		if err != nil || entry(second, p) == nil || entry(second, p).Body != entry(first, p).Body {
			t.Fatalf("%s wasn't kept: %+v, %v", p, second, err)
		}
		if _, ok := s.Body("sam", entry(first, p).Body); !ok {
			t.Errorf("the kept %s can't be read", p)
		}
	}

	c.add(Fresh)
	set("/", 0)
	set("/app.js", http.StatusForbidden)
	third, _ := s.Build(t.Context(), "sam", host, nil, a.fetchAs("guest:sam"))
	if entry(third, "/app.js") != nil || paths(s, "sam") != "/about /" {
		t.Errorf("a refused path was kept: %+v, paths %q", third, paths(s, "sam"))
	}
}

// A failed path keeps its last answer only while its body is still on disk: a copy that
// names a body the connector can't hand out is a page the phone can't open.
func TestAFailedPathWhoseBodyIsGoneDropsItsLastAnswer(t *testing.T) {
	s, c := storeIn(t)
	var broken atomic.Bool
	a := newApp(t, func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/app.js" && broken.Load() {
			http.Error(w, "no", http.StatusInternalServerError)
			return
		}
		w.Write([]byte("page " + r.URL.Path))
	})
	opens(t, s, "sam", "/app.js", "")
	opens(t, s, "sam", "/about", "")
	first, err := s.Build(t.Context(), "sam", host, nil, a.fetchAs("guest:sam"))
	if err != nil || entry(first, "/app.js") == nil {
		t.Fatalf("first build: %+v, %v", first, err)
	}
	if err := os.Remove(filepath.Join(s.dir, "bodies", entry(first, "/app.js").Body)); err != nil {
		t.Fatal(err)
	}
	c.add(Fresh)
	broken.Store(true)
	second, err := s.Build(t.Context(), "sam", host, nil, a.fetchAs("guest:sam"))
	if err != nil || entry(second, "/about") == nil {
		t.Fatalf("second build: %+v, %v", second, err)
	}
	if e := entry(second, "/app.js"); e != nil {
		_, ok := s.Body("sam", e.Body)
		t.Errorf("a failed path's last answer, its body gone from disk, was kept: %+v, Body says it's there %v", *e, ok)
	}
}

func entry(man *Manifest, path string) *Entry {
	for i := range man.Entries {
		if man.Entries[i].Path == path {
			return &man.Entries[i]
		}
	}
	return nil
}

// Bodies past the copy's limit are never written: the limit holds on disk too.
func TestTheLimitHoldsOnDisk(t *testing.T) {
	s, _ := storeIn(t)
	a := newApp(t, func(w http.ResponseWriter, r *http.Request) {
		w.Write(bytes.Repeat([]byte(r.URL.Path), (7<<20)/len(r.URL.Path)))
	})
	for i := range 6 {
		opens(t, s, "sam", "/photo"+strconv.Itoa(i), "")
	}
	man, err := s.Build(t.Context(), "sam", host, nil, a.fetchAs("guest:sam"))
	if err != nil {
		t.Fatal(err)
	}
	var named, written int64
	for _, e := range man.Entries {
		named += e.Size
	}
	files, _ := os.ReadDir(filepath.Join(s.dir, "bodies"))
	for _, f := range files {
		info, _ := f.Info()
		written += info.Size()
	}
	if named > maxCopy || written != named {
		t.Errorf("named %d bytes, wrote %d, limit %d", named, written, maxCopy)
	}
}

// An answer whose body can't be written gives its share of the limit back, so the last
// answers kept in its place still fit.
func TestAnUnwrittenBodyLeavesTheLimitForTheLastAnswer(t *testing.T) {
	s, c := storeIn(t)
	var version atomic.Int32
	a := newApp(t, func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/" {
			w.Write([]byte("start"))
			return
		}
		w.Write(bytes.Repeat([]byte(r.URL.Path+strconv.Itoa(int(version.Load()))), (7<<20)/(len(r.URL.Path)+1)))
	})
	for i := range 4 {
		opens(t, s, "sam", "/photo"+strconv.Itoa(i), "")
	}
	first, err := s.Build(t.Context(), "sam", host, nil, a.fetchAs("guest:sam"))
	if err != nil || len(first.Entries) != 5 {
		t.Fatalf("first build: %+v, %v", first, err)
	}
	version.Add(1)
	writeFile = func(string, []byte) error { return errors.New("disk full") }
	t.Cleanup(func() { writeFile = jsonfile.WriteFile })
	c.add(Fresh)
	second, err := s.Build(t.Context(), "sam", host, nil, a.fetchAs("guest:sam"))
	for i := range 4 {
		p := "/photo" + strconv.Itoa(i)
		if err != nil || entry(second, p) == nil || entry(second, p).Body != entry(first, p).Body {
			t.Fatalf("%s's last answer wasn't kept: %+v, %v", p, second, err)
		}
	}
}

// Paths and kept headers count toward the copy's manifest as the mailbox writes it: many
// long paths, each answered with a long header, can't make one past the relay's cap, and
// the start page stays.
func TestTheManifestStaysUnderTheRelaysCap(t *testing.T) {
	s, _ := storeIn(t)
	csp := "default-src 'self' " + strings.Repeat("x", 2000)
	a := newApp(t, func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Security-Policy", csp)
		w.Write([]byte("<script src=/app.js></script>"))
	})
	opens(t, s, "sam", "/", "text/html")
	for i := range maxRequests {
		opens(t, s, "sam", fmt.Sprintf("/notes/%03d-%s", i, strings.Repeat("x", 2000)), "")
	}
	man, err := s.Build(t.Context(), "sam", host, nil, a.fetchAs("guest:sam"))
	if err != nil {
		t.Fatal(err)
	}
	data, _ := json.Marshal(man)
	if size := len(data) + len(man.Entries)*entryExtra; size > maxManifest || entry(man, "/") == nil || len(man.Entries) > maxRequests {
		t.Errorf("%d entries, %d bytes as the mailbox writes them, limit %d", len(man.Entries), size, maxManifest)
	}
}

// A path the start page asks for at each load stays in a full list until maxRequests newer
// paths came after its last load, even when they all come within the hour in which a
// shorter list's times move only once.
func TestAPathAskedAtEachLoadOutlivesTheNewerOnes(t *testing.T) {
	s, c := storeIn(t)
	for i := range maxRequests {
		c.add(time.Second)
		opens(t, s, "sam", "/old/"+strconv.Itoa(i), "")
	}
	for i := range maxRequests + 1 {
		if i%20 == 0 && i <= 200 { // the start page loads again
			opens(t, s, "sam", "/data.json", "application/json")
		}
		c.add(time.Second)
		opens(t, s, "sam", "/photo/"+strconv.Itoa(i), "")
	}
	if got := strings.Fields(paths(s, "sam")); !slices.Contains(got, "/data.json") {
		t.Errorf("/data.json dropped, %d paths kept", len(got))
	}
}

// A poll with a changing query keeps only its latest few, not pushing the rest out, nor
// the path without a query, which isn't one of them.
func TestQueriesOfOnePathAreCapped(t *testing.T) {
	s, c := storeIn(t)
	opens(t, s, "sam", "/app.js", "")
	opens(t, s, "sam", "/api/messages", "")
	for i := range 40 {
		c.add(5 * time.Second)
		opens(t, s, "sam", "/api/messages?since="+strconv.Itoa(i), "")
	}
	got := strings.Fields(paths(s, "sam"))
	if !slices.Contains(got, "/app.js") || !slices.Contains(got, "/api/messages") || len(got) != maxVariants+2 ||
		got[0] != "/api/messages?since=39" {
		t.Errorf("paths = %v", got)
	}
}

// A build goes on when its caller gives up, and the next caller gets it.
func TestABuildOutlivesItsCaller(t *testing.T) {
	s, _ := storeIn(t)
	release := make(chan struct{})
	a := newApp(t, func(w http.ResponseWriter, r *http.Request) {
		<-release
		w.Write([]byte("hi"))
	})
	opens(t, s, "sam", "/", "text/html")
	ctx, cancel := context.WithCancel(t.Context())
	go func() { time.Sleep(50 * time.Millisecond); cancel() }()
	if _, err := s.Build(ctx, "sam", host, nil, a.fetchAs("guest:sam")); !errors.Is(err, context.Canceled) {
		t.Fatalf("err = %v", err)
	}
	close(release)
	man, err := s.Build(t.Context(), "sam", host, nil, a.fetchAs("guest:sam"))
	if err != nil || len(man.Entries) != 1 || a.asked.Load() != 1 {
		t.Errorf("man = %+v, err = %v, asked %d", man, err, a.asked.Load())
	}
}

// buildUnderWay starts a build of sam's copy that has written the start page and waits on
// /slow, which the app answers only once the test ends. The channel gets what the
// build's caller got.
func buildUnderWay(t *testing.T, s *Store) <-chan error {
	release := make(chan struct{})
	a := newApp(t, func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/slow" {
			<-release
		}
		w.Write([]byte("page " + r.URL.Path))
	})
	t.Cleanup(func() { close(release) }) // before the app closes, which waits for /slow
	opens(t, s, "sam", "/slow", "")
	done := make(chan error, 1)
	go func() {
		_, err := s.Build(t.Context(), "sam", host, nil, a.fetchAs("guest:sam"))
		done <- err
	}()
	for {
		if bodies, _ := os.ReadDir(filepath.Join(s.dir, "bodies")); len(bodies) > 0 && a.asked.Load() == 2 {
			return done
		}
		time.Sleep(10 * time.Millisecond)
	}
}

// ended is what a build's caller got, once the build stopped without the app answering.
func ended(t *testing.T, done <-chan error) error {
	t.Helper()
	select {
	case err := <-done:
		return err
	case <-time.After(5 * time.Second):
		t.Fatal("the build went on")
		return nil
	}
}

// Deleting a member during their build stops it: it keeps nothing, leaves none of their
// bodies behind, and its caller doesn't make the copy again.
func TestDeletingAMemberStopsTheirBuild(t *testing.T) {
	s, _ := storeIn(t)
	done := buildUnderWay(t, s)
	s.Keep(func(string) bool { return false })
	if bodies, _ := os.ReadDir(filepath.Join(s.dir, "bodies")); len(bodies) != 0 {
		t.Errorf("%d bodies left", len(bodies))
	}
	if err := ended(t, done); err == nil {
		t.Error("the build's caller got a copy")
	}
	s.Flush()
	if _, err := os.Stat(s.memberPath("sam")); !os.IsNotExist(err) {
		t.Errorf("sam's file: %v", err)
	}
}

// Unpublishing during a build stops it, and nothing it was writing brings the folder back.
func TestDeletingTheCopiesStopsTheirBuilds(t *testing.T) {
	s, _ := storeIn(t)
	done := buildUnderWay(t, s)
	if err := s.Delete(); err != nil {
		t.Fatal(err)
	}
	if err := ended(t, done); err == nil {
		t.Error("the build's caller got a copy")
	}
	if _, err := os.Stat(s.dir); !os.IsNotExist(err) {
		t.Errorf("the folder came back: %v", err)
	}
}

// A path that keeps failing keeps its last answer for a month, not for good: only an
// answer counts as a visit.
func TestAFailingPathGoesAfterAMonth(t *testing.T) {
	s, c := storeIn(t)
	var broken atomic.Bool
	a := newApp(t, func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/x" && broken.Load() {
			http.Error(w, "boom", http.StatusInternalServerError)
			return
		}
		w.Write([]byte("page " + r.URL.Path))
	})
	opens(t, s, "sam", "/x", "")
	first, err := s.Build(t.Context(), "sam", host, nil, a.fetchAs("guest:sam"))
	if err != nil {
		t.Fatal(err)
	}
	broken.Store(true)
	// The person keeps opening the app, so only the failing path goes.
	for range 2 {
		c.add(10 * 24 * time.Hour)
		opens(t, s, "sam", "/", "")
		man, err := s.Build(t.Context(), "sam", host, nil, a.fetchAs("guest:sam"))
		if err != nil || entry(man, "/x") == nil || entry(man, "/x").Body != entry(first, "/x").Body {
			t.Fatalf("the last answer wasn't kept: %+v, %v", man, err)
		}
	}
	c.add(requestTTL - 20*24*time.Hour + time.Hour)
	opens(t, s, "sam", "/", "")
	man, err := s.Build(t.Context(), "sam", host, nil, a.fetchAs("guest:sam"))
	if err != nil || entry(man, "/x") != nil || paths(s, "sam") != "/" {
		t.Errorf("after a month: %+v, %v, paths %q", man, err, paths(s, "sam"))
	}
	removedSoon(t, filepath.Join(s.dir, "bodies", entry(first, "/x").Body))
}

// However often the person's phone asks, a month after they stop opening the app they
// have no copy, not even of the start page each build asks for, and nothing of theirs is
// kept.
func TestACopyGoesAMonthAfterThePersonStopsOpeningTheApp(t *testing.T) {
	s, c := storeIn(t)
	a := newApp(t, recipes)
	opens(t, s, "sam", "/app.js", "")
	for day := 0; day <= 120; day++ {
		s.Keep(func(string) bool { return true })
		man, err := s.Build(t.Context(), "sam", host, nil, a.fetchAs("guest:sam"))
		if day <= 30 && err != nil || day > 30 && (!errors.Is(err, ErrNoCopy) || paths(s, "sam") != "") {
			t.Fatalf("day %d: man = %+v, err = %v, paths %q", day, man, err, paths(s, "sam"))
		}
		c.add(24 * time.Hour)
	}
}

// An open noted while the clock ran ahead ages from when the clock was set right, whether
// the person's phone keeps asking for their copy (sam) or never asks again (kim).
func TestAnOpenNotedAheadStillAges(t *testing.T) {
	s, c := storeIn(t)
	a := newApp(t, recipes)
	c.add(10 * 24 * time.Hour)
	opens(t, s, "sam", "/", "text/html")
	opens(t, s, "kim", "/", "text/html")
	c.add(-10 * 24 * time.Hour)
	s.Keep(func(string) bool { return true })
	var err error
	for range 31 {
		c.add(24 * time.Hour)
		_, err = s.Build(t.Context(), "sam", host, nil, a.fetchAs("guest:sam"))
		s.Keep(func(string) bool { return true })
	}
	s.mu.Lock()
	kim := s.members["kim"]
	s.mu.Unlock()
	if !errors.Is(err, ErrNoCopy) || kim != nil {
		t.Errorf("31 days after the clock was set right, with no open: sam's err = %v, kim's record %+v", err, kim)
	}
}

// A copy made while the clock ran ahead goes 30 days after the clock was set right, even
// when every build since gets only errors while the person keeps opening the app.
func TestACopyMadeAheadStillAges(t *testing.T) {
	for _, ahead := range []time.Duration{0, 6 * time.Hour} {
		s, c := storeIn(t)
		var broken atomic.Bool
		a := newApp(t, func(w http.ResponseWriter, r *http.Request) {
			if broken.Load() {
				http.Error(w, "boom", http.StatusInternalServerError)
				return
			}
			w.Write([]byte("page " + r.URL.Path))
		})
		c.add(ahead)
		opens(t, s, "sam", "/", "text/html")
		first, err := s.Build(t.Context(), "sam", host, nil, a.fetchAs("guest:sam"))
		if err != nil {
			t.Fatal(err)
		}
		c.add(time.Hour - ahead) // set right, an hour after the copy was made
		broken.Store(true)
		s.Keep(func(string) bool { return true })
		for range 30 {
			c.add(24 * time.Hour)
			s.Opened(t.Context(), "sam")
			if _, err := s.Build(t.Context(), "sam", host, nil, a.fetchAs("guest:sam")); !errors.Is(err, ErrUnavailable) {
				t.Fatalf("err = %v", err)
			}
			s.Keep(func(string) bool { return true })
		}
		s.mu.Lock()
		man := s.members["sam"].Manifest
		s.mu.Unlock()
		_, bodyErr := os.Stat(filepath.Join(s.dir, "bodies", first.Entries[0].Body))
		if man != nil || bodyErr == nil {
			t.Errorf("ahead %v: still kept 30 days and an hour after the copy was made: %+v, body on disk %v", ahead, man, bodyErr == nil)
		}
	}
}

// A copy made late in that month, as the phone looks, goes with the rest a month after
// the person last opened the app, not a month after it was made.
func TestALaterCopyGoesAMonthAfterTheLastOpen(t *testing.T) {
	s, c := storeIn(t)
	a := newApp(t, recipes)
	opens(t, s, "sam", "/app.js", "")
	for _, after := range []time.Duration{0, 29 * 24 * time.Hour} {
		c.add(after)
		if _, err := s.Build(t.Context(), "sam", host, nil, a.fetchAs("guest:sam")); err != nil {
			t.Fatal(err)
		}
	}
	c.add(2 * 24 * time.Hour)
	s.Keep(func(string) bool { return true })
	bodies, _ := os.ReadDir(filepath.Join(s.dir, "bodies"))
	if _, err := os.Stat(s.memberPath("sam")); !os.IsNotExist(err) || len(bodies) != 0 {
		t.Errorf("sam's file: %v, %d bodies left", err, len(bodies))
	}
}

// A last answer stands in for a month at most, even for a path the person keeps opening.
func TestALastAnswerLastsAMonth(t *testing.T) {
	s, c := storeIn(t)
	var busy atomic.Bool
	a := newApp(t, func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/feed" && busy.Load() {
			http.Error(w, "slow down", http.StatusTooManyRequests)
			return
		}
		w.Write([]byte("page " + r.URL.Path))
	})
	opens(t, s, "sam", "/feed", "")
	if _, err := s.Build(t.Context(), "sam", host, nil, a.fetchAs("guest:sam")); err != nil {
		t.Fatal(err)
	}
	busy.Store(true)
	for day := 1; day <= 31; day++ {
		c.add(24 * time.Hour)
		opens(t, s, "sam", "/feed", "") // opened every day
		man, err := s.Build(t.Context(), "sam", host, nil, a.fetchAs("guest:sam"))
		if err != nil {
			t.Fatal(err)
		}
		if kept := entry(man, "/feed") != nil; kept != (day <= 30) {
			t.Fatalf("day %d: last answer kept %v", day, kept)
		}
	}
}

// A path neither seen nor kept for a month isn't asked again.
func TestOldPathsAreNotAskedAgain(t *testing.T) {
	s, c := storeIn(t)
	a := newApp(t, recipes)
	opens(t, s, "sam", "/app.js", "")
	c.add(requestTTL + time.Hour)
	a.Close() // the month the app was away
	b := newApp(t, recipes)
	opens(t, s, "sam", "/", "text/html")
	if _, err := s.Build(t.Context(), "sam", host, nil, b.fetchAs("guest:sam")); err != nil {
		t.Fatal(err)
	}
	if n := b.asked.Load(); n != 1 || paths(s, "sam") != "/" {
		t.Errorf("asked %d times, paths %q", n, paths(s, "sam"))
	}
}

func TestOversizedBodiesAreLeftOut(t *testing.T) {
	s, _ := storeIn(t)
	big := bytes.Repeat([]byte("x"), MaxBody+1)
	a := newApp(t, func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/big" {
			w.Write(big)
			return
		}
		w.Write([]byte("small"))
	})
	opens(t, s, "sam", "/big", "")
	man, err := s.Build(t.Context(), "sam", host, nil, a.fetchAs("guest:sam"))
	if err != nil || len(man.Entries) != 1 || man.Entries[0].Path != "/" {
		t.Errorf("man = %+v, err = %v", man, err)
	}
}

func TestSameOrigin(t *testing.T) {
	for loc, want := range map[string]bool{
		"/new": true, "new": true, "?page=2": true, "https://coach.tail1.ts.net/x": true, "HTTPS://Coach.Tail1.ts.net/x": true,
		"//evil.example.com/x": false, "https://evil.example.com/": false, "http://coach.tail1.ts.net/x": false,
		"https://coach.tail1.ts.net:8443/x": false, "": false, "javascript:alert(1)": false,
		`/\evil.example.com/`: false, `\\evil.example.com/`: false, `\/evil.example.com/`: false,
	} {
		if got := sameOrigin("/", loc, host); got != want {
			t.Errorf("%q: %v, want %v", loc, got, want)
		}
	}
}

// A member's file a crash left half written goes at the next collection, and the saved
// files stay.
func TestCollectRemovesHalfWrittenMemberFiles(t *testing.T) {
	s, _ := storeIn(t)
	opens(t, s, "alex@example.com", "/app.js", "")
	s.Flush()
	left := filepath.Join(s.dir, "members", "."+filepath.Base(s.memberPath("sam"))+"-123456")
	if err := os.WriteFile(left, []byte(`{"user`), 0o600); err != nil {
		t.Fatal(err)
	}
	s.collect()
	if _, err := os.Stat(left); !os.IsNotExist(err) {
		t.Errorf("the half-written file: %v", err)
	}
	if _, err := os.Stat(s.memberPath("alex@example.com")); err != nil {
		t.Errorf("alex's file: %v", err)
	}
}

// A member whose file can't be saved keeps the bodies of the copy their file names, so a
// restart finds it whole. Once a save works, the next build collects them.
func TestAFailedSaveKeepsTheSavedCopysBodies(t *testing.T) {
	s, c := storeIn(t)
	var version atomic.Int32
	a := newApp(t, func(w http.ResponseWriter, r *http.Request) {
		fmt.Fprintf(w, "%s, version %d", r.URL.Path, version.Load())
	})
	opens(t, s, "sam", "/app.js", "")
	first, err := s.Build(t.Context(), "sam", host, nil, a.fetchAs("guest:sam"))
	if err != nil {
		t.Fatal(err)
	}
	s.Flush() // the build saves after its caller has the copy

	version.Add(1)
	failed := make(chan struct{}, 1)
	writeMember = func(string, []byte) error {
		select {
		case failed <- struct{}{}:
		default:
		}
		return errors.New("disk full")
	}
	t.Cleanup(func() { writeMember = jsonfile.WriteFile })
	c.add(Fresh)
	if second, err := s.Build(t.Context(), "sam", host, nil, a.fetchAs("guest:sam")); err != nil || entry(second, "/").Body == entry(first, "/").Body {
		t.Fatalf("second build: %+v, %v", second, err)
	}
	<-failed
	s.collect() // as the build does next
	again := newStore(s.dir)
	again.mu.Lock()
	again.loadLocked()
	saved := again.members["sam"].Manifest
	again.mu.Unlock()
	if saved == nil || entry(saved, "/").Body != entry(first, "/").Body {
		t.Fatalf("the saved copy: %+v", saved)
	}
	for _, e := range saved.Entries {
		if _, err := os.Stat(filepath.Join(s.dir, "bodies", e.Body)); err != nil {
			t.Errorf("the saved copy's %s: %v", e.Path, err)
		}
	}

	writeMember = jsonfile.WriteFile
	c.add(Fresh)
	third, err := s.Build(t.Context(), "sam", host, nil, a.fetchAs("guest:sam"))
	if err != nil {
		t.Fatal(err)
	}
	for _, e := range first.Entries {
		removedSoon(t, filepath.Join(s.dir, "bodies", e.Body))
	}
	for _, e := range third.Entries {
		if _, ok := s.Body("sam", e.Body); !ok {
			t.Errorf("the new copy's %s can't be read", e.Path)
		}
	}
}

// A member file Keep can't remove keeps the bodies it names, so a restart that reads it
// back finds its copy whole. The next Keep removes it, and then its bodies go.
func TestAFileKeepCouldntRemoveKeepsItsBodies(t *testing.T) {
	s, _ := storeIn(t)
	a := newApp(t, recipes)
	opens(t, s, "sam", "/app.js", "")
	sam, err := s.Build(t.Context(), "sam", host, nil, a.fetchAs("guest:sam"))
	if err != nil {
		t.Fatal(err)
	}
	s.Flush()
	var once atomic.Bool
	removeMember = func(path string) error {
		if once.CompareAndSwap(false, true) {
			return errors.New("access denied")
		}
		return jsonfile.Remove(path)
	}
	t.Cleanup(func() { removeMember = jsonfile.Remove })
	s.Keep(func(string) bool { return false })
	s.collect()
	again := newStore(s.dir)
	again.mu.Lock()
	again.loadLocked()
	left := again.members["sam"]
	again.mu.Unlock()
	if left == nil || left.Manifest == nil {
		t.Fatalf("sam's file, left behind: %+v", left)
	}
	for _, e := range left.Manifest.Entries {
		if _, err := os.Stat(filepath.Join(s.dir, "bodies", e.Body)); err != nil {
			t.Errorf("the left-behind copy's %s: %v", e.Path, err)
		}
	}

	s.Keep(func(string) bool { return true })
	if _, err := os.Stat(s.memberPath("sam")); !os.IsNotExist(err) {
		t.Errorf("sam's file, at the next Keep: %v", err)
	}
	s.collect()
	for _, e := range sam.Entries {
		if _, err := os.Stat(filepath.Join(s.dir, "bodies", e.Body)); !os.IsNotExist(err) {
			t.Errorf("sam's %s, once their file is removed: %v", e.Path, err)
		}
	}
}

// A member who comes back owns the file Keep couldn't remove: a later Keep leaves it.
func TestAMemberBackKeepsTheFileKeepCouldntRemove(t *testing.T) {
	s, _ := storeIn(t)
	opens(t, s, "sam", "/app.js", "")
	s.Flush()
	removeMember = func(string) error { return errors.New("access denied") }
	t.Cleanup(func() { removeMember = jsonfile.Remove })
	s.Keep(func(string) bool { return false })
	removeMember = jsonfile.Remove
	opens(t, s, "sam", "/app.js", "")
	s.Flush()
	s.Keep(func(string) bool { return true })
	if _, err := os.Stat(s.memberPath("sam")); err != nil {
		t.Errorf("sam's file, once they're back: %v", err)
	}
}

// A body goes only to a member who opened the app lately, as a copy does, even from a
// store read back cold before any Keep. One who did still gets theirs.
func TestABodyGoesOnlyToAMemberWhoOpenedLately(t *testing.T) {
	s, c := storeIn(t)
	a := newApp(t, recipes)
	opens(t, s, "sam", "/app.js", "")
	sam, err := s.Build(t.Context(), "sam", host, nil, a.fetchAs("guest:sam"))
	if err != nil {
		t.Fatal(err)
	}
	c.add(time.Hour)
	opens(t, s, "lee", "/app.js", "")
	lee, err := s.Build(t.Context(), "lee", host, nil, a.fetchAs("lee"))
	if err != nil {
		t.Fatal(err)
	}
	s.Flush()
	c.add(requestTTL - 30*time.Minute)
	again := newStore(s.dir)
	again.Now = c.Now
	if _, ok := again.Body("sam", sam.Entries[0].Body); ok {
		t.Error("sam, who hasn't opened the app in 30 days, got a body of their copy")
	}
	if _, ok := again.Body("lee", lee.Entries[0].Body); !ok {
		t.Error("lee, who opened the app lately, got no body of their copy")
	}
}

func TestKeepDeletesOthersAndCollectsTheirBodies(t *testing.T) {
	s, c := storeIn(t)
	a := newApp(t, recipes)
	opens(t, s, "alex@example.com", "/app.js", "")
	opens(t, s, "sam", "/app.js", "")
	alex, _ := s.Build(t.Context(), "alex@example.com", host, nil, a.fetchAs("alex@example.com"))
	sam, _ := s.Build(t.Context(), "sam", host, nil, a.fetchAs("guest:sam"))
	samBody := filepath.Join(s.dir, "bodies", sam.Entries[0].Body)
	s.Keep(func(id string) bool { return id == "alex@example.com" })
	if _, err := os.Stat(s.memberPath("sam")); !os.IsNotExist(err) {
		t.Errorf("sam's file: %v", err)
	}
	if _, err := os.Stat(samBody); !os.IsNotExist(err) {
		t.Errorf("sam's page: %v", err)
	}
	if _, ok := s.Body("alex@example.com", alex.Entries[0].Body); !ok {
		t.Error("alex's page went too")
	}
	if _, err := os.Stat(filepath.Join(s.dir, "bodies", alex.Entries[1].Body)); err != nil {
		t.Errorf("a body both had: %v", err)
	}

	// A month on, what no device used goes too, though none asks again: alex, who stayed
	// away, with their copy, and lee's copy and the paths lee stopped using. kim, who has
	// a new copy, keeps it.
	opens(t, s, "lee", "/app.js?v=1", "")
	s.Build(t.Context(), "lee", host, nil, a.fetchAs("lee"))
	c.add(2 * time.Hour)
	opens(t, s, "lee", "/app.js", "")
	c.add(requestTTL - time.Hour)
	opens(t, s, "kim", "/", "text/html")
	kim, _ := s.Build(t.Context(), "kim", host, nil, a.fetchAs("kim"))
	s.Flush()
	if _, err := os.Stat(s.memberPath("alex@example.com")); err != nil {
		t.Fatalf("alex's file: %v", err)
	}
	s.Keep(func(string) bool { return true })
	if _, err := os.Stat(s.memberPath("alex@example.com")); !os.IsNotExist(err) {
		t.Errorf("a month on, alex's file: %v", err)
	}
	if saved, err := os.ReadFile(s.memberPath("lee")); err != nil || strings.Contains(string(saved), "v=1") || paths(s, "lee") != "/app.js" {
		t.Errorf("lee's file: %s, %v", saved, err)
	}
	if bodies, _ := os.ReadDir(filepath.Join(s.dir, "bodies")); len(bodies) != 1 {
		t.Errorf("%d bodies left", len(bodies))
	}
	if _, ok := s.Body("kim", kim.Entries[0].Body); !ok {
		t.Error("kim's page went")
	}

	if err := s.Delete(); err != nil {
		t.Fatal(err)
	}
	if _, err := os.Stat(s.dir); !os.IsNotExist(err) {
		t.Errorf("after Delete: %v", err)
	}
	opens(t, s, "alex@example.com", "/x", "") // a late request records nothing
	if _, err := os.Stat(s.dir); !os.IsNotExist(err) {
		t.Errorf("a late request brought the folder back: %v", err)
	}
}

// The start page is asked for first, alone, and keeps its last answer before anything
// else spends the copy's limit: a copy without its start page is never shown.
func TestTheStartPageComesFirst(t *testing.T) {
	s, c := storeIn(t)
	var broken atomic.Bool
	a := newApp(t, func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/" {
			w.Write(bytes.Repeat([]byte("p"), MaxBody)) // four of these fill the copy
			return
		}
		time.Sleep(200 * time.Millisecond)
		if broken.Load() {
			http.Error(w, "boom", http.StatusInternalServerError)
			return
		}
		w.Write([]byte("<h1>Photos</h1>"))
	})
	for i := range 4 {
		opens(t, s, "sam", "/photo"+strconv.Itoa(i), "")
	}
	first, err := s.Build(t.Context(), "sam", host, nil, a.fetchAs("guest:sam"))
	if err != nil || entry(first, "/") == nil {
		t.Fatalf("first copy: %+v, %v", first, err)
	}
	c.add(Fresh)
	broken.Store(true)
	second, err := s.Build(t.Context(), "sam", host, nil, a.fetchAs("guest:sam"))
	if err != nil || entry(second, "/") == nil || entry(second, "/").Body != entry(first, "/").Body {
		t.Errorf("second copy: %+v, %v", second, err)
	}
}

// Past the budget, the most recently used paths are kept, however fast the app answers
// the others, and the same ones while the app doesn't change. A recent path that fails
// keeps its last answer ahead of older ones answered.
func TestTheMostRecentPathsFitFirst(t *testing.T) {
	s, c := storeIn(t)
	var broken atomic.Bool
	a := newApp(t, func(w http.ResponseWriter, r *http.Request) {
		n, err := strconv.Atoi(strings.TrimPrefix(r.URL.Path, "/photo"))
		if err != nil {
			w.Write([]byte("<h1>Photos</h1>"))
			return
		}
		time.Sleep(time.Duration(n) * 15 * time.Millisecond) // the older, the sooner
		if n == 9 && broken.Load() {
			http.Error(w, "boom", http.StatusInternalServerError)
			return
		}
		w.Write(bytes.Repeat([]byte{byte('a' + n)}, 7<<20)) // four of these and the start page fit
	})
	opens(t, s, "sam", "/", "text/html")
	for i := range 10 {
		c.add(time.Second)
		opens(t, s, "sam", "/photo"+strconv.Itoa(i), "")
	}
	want := []string{"/", "/photo6", "/photo7", "/photo8", "/photo9"}
	var made []*Manifest
	for build := range 3 {
		broken.Store(build == 2)
		s.Wrote()
		man, err := s.Build(t.Context(), "sam", host, nil, a.fetchAs("guest:sam"))
		if err != nil {
			t.Fatal(err)
		}
		var got []string
		for _, e := range man.Entries {
			got = append(got, e.Path)
		}
		if !slices.Equal(got, want) || build > 0 && !slices.EqualFunc(man.Entries, made[0].Entries, func(x, y Entry) bool { return x.Body == y.Body }) {
			t.Errorf("build %d kept %v", build, got)
		}
		made = append(made, man)
	}
}

// A request that ended before its copy was asked for, or before what it got was noted,
// leaves nothing behind: removing a guest ends their requests before deleting their copies.
func TestACallerAlreadyGoneStartsNothing(t *testing.T) {
	s, _ := storeIn(t)
	a := newApp(t, recipes)
	ctx, cancel := context.WithCancel(t.Context())
	cancel()
	s.Opened(ctx, "sam")
	s.Record(ctx, "sam", "/app.js", "")
	if _, err := s.Build(ctx, "sam", host, nil, a.fetchAs("guest:sam")); !errors.Is(err, context.Canceled) {
		t.Errorf("err = %v", err)
	}
	if s.members["sam"] != nil || a.asked.Load() != 0 {
		t.Errorf("member %+v, asked %d times", s.members["sam"], a.asked.Load())
	}
}

// One folder has one store, until it's deleted: two would each delete the bodies the
// other's builds wrote.
func TestOneStorePerFolder(t *testing.T) {
	dir := t.TempDir()
	s := Open(dir)
	if Open(dir+string(filepath.Separator)) != s {
		t.Fatal("a second store for the same folder")
	}
	if err := s.Delete(); err != nil {
		t.Fatal(err)
	}
	if Open(dir) == s {
		t.Error("a deleted store was handed out again")
	}
}

// A start page's redirects land in the copy only on a page it holds, and redirects that
// loop land nowhere, however long they're followed.
func TestLandsInCopy(t *testing.T) {
	redirect := func(from, to string) Entry {
		return Entry{Path: from, Status: http.StatusFound, Headers: map[string]string{"Location": to}}
	}
	for name, c := range map[string]struct {
		entries []Entry
		want    bool
	}{
		"to a page held": {[]Entry{redirect("/", "/a"), {Path: "/a", Status: http.StatusOK}}, true},
		"in a loop":      {[]Entry{redirect("/", "/a"), redirect("/a", "/")}, false},
	} {
		done := make(chan bool, 1)
		go func() { done <- LandsInCopy(c.entries, host) }()
		select {
		case got := <-done:
			if got != c.want {
				t.Errorf("%s: %v, want %v", name, got, c.want)
			}
		case <-time.After(10 * time.Second):
			t.Fatalf("%s: still following", name)
		}
	}
}

// A relative Location resolves against the page that answered, as a browser resolves it:
// /docs/ redirecting to .//intro leads to /docs//intro, a path a copy holds.
func TestRedirectResolvesAgainstThePageThatAnswered(t *testing.T) {
	s, _ := storeIn(t)
	a := newApp(t, func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/":
			http.Redirect(w, r, "/docs/", http.StatusFound)
		case "/docs/":
			w.Header().Set("Location", ".//intro")
			w.WriteHeader(http.StatusFound)
		default:
			w.Write([]byte("intro"))
		}
	})
	opens(t, s, "sam", "/docs/", "text/html")
	s.Record(t.Context(), "sam", "/docs//intro", "text/html")
	man, err := s.Build(t.Context(), "sam", host, nil, a.fetchAs("guest:sam"))
	if err != nil || !LandsInCopy(man.Entries, host) {
		t.Errorf("man = %+v, err = %v", man, err)
	}
}

// Keeps is what the member's next Build finds with the app unchanged, from the member's
// file as well as from memory.
func TestKeepsIsWhatTheNextBuildFinds(t *testing.T) {
	var mode atomic.Value // how the app answers /: "", "refuse" or "dead end"
	mode.Store("")
	a := newApp(t, func(w http.ResponseWriter, r *http.Request) {
		switch m := mode.Load().(string); {
		case r.URL.Path == "/" && m == "refuse":
			w.WriteHeader(http.StatusForbidden)
		case r.URL.Path == "/" && m == "dead end":
			http.Redirect(w, r, "/home", http.StatusFound) // to a path the copy doesn't hold
		default:
			w.Write([]byte("page"))
		}
	})
	s, c := storeIn(t)
	build := func(m string) {
		mode.Store(m)
		c.add(Fresh + time.Minute)
		s.Build(t.Context(), "sam", host, nil, a.fetchAs("sam"))
	}
	check := func(step string, want bool) {
		t.Helper()
		s.Flush()
		again := newStore(s.dir)
		again.Now = c.Now
		if got, reopened := s.Keeps("sam", host), again.Keeps("sam", host); got != want || reopened != want {
			t.Errorf("%s: %v, reopened %v, want %v", step, got, reopened, want)
		}
	}
	check("never opened", false)
	opens(t, s, "sam", "/", "text/html")
	check("opened, never built", false)
	build("")
	check("built", true)
	build("refuse")
	check("refused for a moment", true)
	c.add(refusalGrace)
	build("refuse")
	check("refused 10 minutes apart", false)
	build("")
	check("answered again", true)
	build("dead end")
	check("a start page leading to a page the copy doesn't hold", false)
	build("")
	check("answered again after the dead end", true)
	c.add(requestTTL + time.Hour)
	check("not opened for 30 days", false)
}
