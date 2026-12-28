package main

import (
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/snowy-ghost/ovenlight/connector/internal/copies"
	"github.com/snowy-ghost/ovenlight/connector/internal/push"
)

// copyApp is an app on 127.0.0.1 that greets whoever the identity headers name, and
// remembers the copy requests it was sent.
type copyApp struct {
	mu        sync.Mutex
	copied    []http.Header // the headers of each request marked as a copy's
	asked     []string      // and "<user> <path>" of each
	live      []http.Header // and of every other
	noStore   atomic.Bool   // / answers with no-store
	download  atomic.Bool   // / answers as a download, as /files/a.svg always does
	rootMoved atomic.Bool   // / redirects to /home, which greets
	ownHost   atomic.Bool   // / redirects to /home at the host it was asked under, by its absolute URL
	hopHost   atomic.Bool   // / redirects to /hop, which redirects as / does with ownHost
	relRef    atomic.Value  // when set, / redirects to this relative Location, or the page holds it when it's markup, or names its script by it
	down      atomic.Bool   // every path answers 503
	gone      atomic.Value  // when set, "<user> <path>": that path answers that user's builds 404
	refuses   string        // the user whose start page is 403
	private   string        // the user whose / redirects to /private, which is no-store
	oversized string        // the user whose / has a Content-Security-Policy too large for any copy
	// With now, the copies store's clock, noCopy is by Ovenlight-User-Id whether the user's
	// copies end, as the store rules: / refused them refusalGrace apart, or led them to a
	// no-store page. refusedAt is when / first refused them of late. opened is whether the
	// store counts an opening of / by the user, read at each request for / as the store's
	// build reads it: until it does, their copy's / goes like any path, so a refusal neither
	// ends it nor counts toward the grace (rule 8).
	now       func() time.Time
	noCopy    map[string]bool
	refusedAt map[string]time.Time
	opened    func(id string) bool
	fails     string            // the user every path answers 500
	startFail string            // the user whose start page answers 500
	notesCSP  string            // when set, the Content-Security-Policy of every /notes/ page
	hang      chan struct{}     // while set, every path waits for it to close
	hangFor   string            // with hang, only this user's paths wait
	writes    atomic.Int64      // the writes answered, which the start page counts once there are any
	afterCopy func(path string) // when set, runs as each copy request is answered
	nonce     atomic.Bool       // the start page differs at every answer, as with a CSRF token
	answers   atomic.Int64
	visits    atomic.Int64 // what /data.json answers everyone
	scripts   atomic.Int64 // the scripts after /app.js the start page names, /js/1.js on
}

func (a *copyApp) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	// Read the body as apps do: a server that closes with it unread resets the connection, and
	// on Windows the reset can lose the answer (see rewrite in proxy.go).
	io.Copy(io.Discard, r.Body)
	a.mu.Lock()
	if r.Header.Get(copyHeader) != "" {
		a.copied = append(a.copied, r.Header.Clone())
		a.asked = append(a.asked, r.Header.Get("Ovenlight-User")+" "+r.URL.Path)
	} else {
		a.live = append(a.live, r.Header.Clone())
	}
	refuses, fails, hang, after, csp, private, oversized, startFail := a.refuses, a.fails, a.hang, a.afterCopy, a.notesCSP, a.private, a.oversized, a.startFail
	if id, user := r.Header.Get("Ovenlight-User-Id"), r.Header.Get("Ovenlight-User"); a.now != nil && r.URL.Path == "/" && user != "" {
		now, at, unopened := a.now(), a.refusedAt[id], !a.opened(id)
		switch {
		case r.Header.Get(copyHeader) == "":
			if unopened && user != refuses && user != private {
				a.noCopy[id] = false
			}
		case user != refuses:
			a.noCopy[id] = user == private
			delete(a.refusedAt, id)
		case unopened:
			a.noCopy[id] = false
		case at.IsZero() || at.After(now): // a clock set back ages the refusal from now
			a.refusedAt[id] = now
		default:
			a.noCopy[id] = now.Sub(at) >= 10*time.Minute
		}
	}
	if a.hangFor != "" && r.Header.Get("Ovenlight-User") != a.hangFor {
		hang = nil
	}
	a.mu.Unlock()
	if after != nil && r.Header.Get(copyHeader) != "" {
		defer after(r.URL.Path)
	}
	if r.Method != http.MethodGet && r.Method != http.MethodHead {
		a.writes.Add(1)
	}
	if hang != nil {
		select {
		case <-hang:
		case <-r.Context().Done():
		}
	}
	if g, _ := a.gone.Load().(string); r.Header.Get(copyHeader) != "" && g == r.Header.Get("Ovenlight-User")+" "+r.URL.Path {
		http.NotFound(w, r)
		return
	}
	if fails != "" && r.Header.Get("Ovenlight-User") == fails || r.URL.Path == "/" && startFail != "" && r.Header.Get("Ovenlight-User") == startFail {
		w.WriteHeader(http.StatusInternalServerError)
		return
	}
	if a.down.Load() {
		w.WriteHeader(http.StatusServiceUnavailable)
		return
	}
	if r.URL.Path == "/" && refuses != "" && r.Header.Get("Ovenlight-User") == refuses {
		w.WriteHeader(http.StatusForbidden)
		return
	}
	if r.URL.Path == "/" && oversized != "" && r.Header.Get("Ovenlight-User") == oversized {
		w.Header().Set("Content-Security-Policy", strings.Repeat("a", push.MaxManifest))
	}
	if r.URL.Path == "/" && private != "" && r.Header.Get("Ovenlight-User") == private {
		http.Redirect(w, r, "/private", http.StatusFound)
		return
	}
	switch r.URL.Path {
	case "/private":
		w.Header().Set("Cache-Control", "no-store")
		w.Header().Set("Content-Type", "text/html; charset=utf-8")
		w.Write([]byte(`<h1>Your dashboard</h1><script src="/app.js"></script>`))
	case "/":
		if ref, _ := a.relRef.Load().(string); ref == "home" || ref == "my%20list" || ref == "chain" || strings.HasPrefix(ref, "/home?") {
			if ref == "chain" {
				ref = "/app" // then /app redirects to /app/, which names app.js
			}
			w.Header().Set("Location", ref)
			w.WriteHeader(http.StatusFound)
			return
		} else if strings.HasPrefix(ref, "<") {
			w.Header().Set("Content-Type", "text/html; charset=utf-8")
			w.Write([]byte("<h1>Hello, " + r.Header.Get("Ovenlight-User") + "</h1>" + ref))
			return
		} else if ref != "" {
			w.Header().Set("Content-Type", "text/html; charset=utf-8")
			w.Write([]byte("<h1>Hello, " + r.Header.Get("Ovenlight-User") + `</h1><script src="` + ref + `"></script>`))
			return
		}
		if a.rootMoved.Load() {
			http.Redirect(w, r, "/home", http.StatusTemporaryRedirect)
			return
		}
		if a.hopHost.Load() {
			w.Header().Set("Location", "/hop")
			w.WriteHeader(http.StatusFound)
			return
		}
		if a.ownHost.Load() {
			http.Redirect(w, r, "https://"+r.Host+"/home", http.StatusFound)
			return
		}
		fallthrough
	case "/home", "/my list":
		w.Header().Set("Content-Type", "text/html; charset=utf-8")
		if a.noStore.Load() {
			w.Header().Set("Cache-Control", "no-store")
		}
		if a.download.Load() {
			w.Header().Set("Content-Disposition", "attachment")
		}
		if r.Header.Get("Ovenlight-User") == "" { // the connector reading what the app declares
			w.Write([]byte(`<link rel="manifest" href="/site.webmanifest">`))
		}
		w.Write([]byte("<h1>Hello, " + r.Header.Get("Ovenlight-User") + `</h1><script src="/app.js"></script>`))
		for i := range a.scripts.Load() {
			fmt.Fprintf(w, `<script src="/js/%d.js"></script>`, i+1)
		}
		if n := a.writes.Load(); n > 0 {
			fmt.Fprintf(w, "<p>%d writes</p>", n)
		}
		if a.nonce.Load() {
			fmt.Fprintf(w, "<!-- %d -->", a.answers.Add(1))
		}
	case "/hop":
		http.Redirect(w, r, "https://"+r.Host+"/home", http.StatusFound)
	case "/files/a.svg":
		w.Header().Set("Content-Type", "image/svg+xml")
		w.Header().Set("Content-Disposition", `attachment; filename="a.svg"`)
		w.Write([]byte(`<svg xmlns="http://www.w3.org/2000/svg"><script>alert(1)</script></svg>`))
	case "/app":
		w.Header().Set("Location", "/app/")
		w.WriteHeader(http.StatusMovedPermanently)
	case "/app/":
		w.Header().Set("Content-Type", "text/html; charset=utf-8")
		w.Write([]byte(`<script src="app.js"></script>`))
	case "/app/app.js":
		w.Header().Set("Content-Type", "text/javascript")
		w.Write([]byte(`start()`))
	case "/site.webmanifest":
		w.Write([]byte(`{"share_target": {"action": "/notes/share?from=phone", "params": {"text": "text"}}}`))
	case "/app.js", "/app(1).js":
		w.Header().Set("Content-Type", "text/javascript")
		w.Write([]byte(`fetch("/data.json").then(start)`))
	case "/js/app.js", "/js/ecma.js", "/js/text-ecma.js":
		w.Header().Set("Content-Type", map[string]string{"/js/app.js": "text/javascript", "/js/ecma.js": "application/ecmascript", "/js/text-ecma.js": "text/ecmascript"}[r.URL.Path])
		w.Write([]byte(`fetch("data.json").then(start)`))
	case "/static/app.webmanifest":
		w.Header().Set("Content-Type", "application/manifest+json")
		w.Write([]byte(`{"icons": [{"src": "icons/192.png", "sizes": "192x192"}]}`))
	case "/assets/style.css":
		w.Header().Set("Content-Type", "text/css")
		w.Write([]byte(`body { background: url(photo.png) }`))
	case "/assets/photo.png", "/photo.png", "/img/logo@2x.png", "/small.png", "/large.png", "/static/icons/192.png", "/icons/192.png":
		w.Header().Set("Content-Type", "image/png")
		w.Write([]byte("the same for everyone"))
	case "/api/me":
		w.Header().Set("Cache-Control", "no-store")
		w.Write([]byte(r.Header.Get("Ovenlight-User-Id")))
	case "/data.json":
		w.Header().Set("Content-Type", "application/json")
		fmt.Fprintf(w, `{"visits": %d}`, a.visits.Load())
	case "/api/search/divorce-lawyer", "/uploads/7f3a-ultrasound.png":
		// The same for everyone: a search in a path segment, a capability URL.
		w.Header().Set("Content-Type", map[bool]string{true: "image/png", false: "application/json"}[strings.HasSuffix(r.URL.Path, ".png")])
		w.Write([]byte("private to whoever has the path"))
	case "/api/recipes":
		w.Header().Set("Content-Type", "application/json")
		w.Write([]byte(`[{"name":"Soup","by":"` + r.Header.Get("Ovenlight-User-Id") + `"}]`))
	default:
		var k int
		if _, err := fmt.Sscanf(r.URL.Path, "/deep/%d.js", &k); err == nil { // each imports the next, up to /deep/5.js
			w.Header().Set("Content-Type", "text/javascript")
			if k < 5 {
				fmt.Fprintf(w, `import("/deep/%d.js")`, k+1)
			}
			return
		}
		if n, ok := strings.CutPrefix(r.URL.Path, "/js/"); ok {
			w.Header().Set("Content-Type", "text/javascript")
			w.Write([]byte("// " + n))
			return
		}
		if strings.HasPrefix(r.URL.Path, "/notes/") {
			w.Header().Set("Content-Type", "text/html")
			if csp != "" {
				w.Header().Set("Content-Security-Policy", csp)
			}
			w.Write([]byte("<script src=/app.js></script>")) // the same page at every path
			return
		}
		http.NotFound(w, r)
	}
}

// serveCopyApp points the coach app of d at a copyApp, and its copies at a fixed clock.
func serveCopyApp(t *testing.T, d *daemon) (*appNode, *copyApp) {
	t.Helper()
	a := &copyApp{}
	srv := httptest.NewServer(a)
	t.Cleanup(srv.Close)
	n := d.nodes["coach"]
	app := n.App()
	app.Port = srv.Listener.Addr().(*net.TCPAddr).Port
	n.setApp(app)
	d.cfg.Apps[0] = app
	n.setOwner(d.cfg.Owner)
	n.copies.Now = func() time.Time { return wireT0 }
	t.Cleanup(n.copies.Flush)
	return n, a
}

// getAs sends a GET to the node as who, as the app's page in a phone's web view does,
// with Fetch Metadata.
func getAs(n *appNode, who Identity, path string) *httptest.ResponseRecorder {
	whoIsAs(n, who)
	rec := httptest.NewRecorder()
	req := httptest.NewRequest("GET", "https://coach.tail1.ts.net"+path, nil)
	req.Header.Set("Sec-Fetch-Site", "same-origin")
	n.ServeHTTP(rec, req)
	return rec
}

func manifestOf(t *testing.T, rec *httptest.ResponseRecorder) copies.Manifest {
	t.Helper()
	if rec.Code != http.StatusOK {
		t.Fatalf("copy: %d %s", rec.Code, rec.Body)
	}
	var man copies.Manifest
	if err := json.Unmarshal(rec.Body.Bytes(), &man); err != nil {
		t.Fatal(err)
	}
	return man
}

func entryAt(man copies.Manifest, path string) *copies.Entry {
	for i := range man.Entries {
		if man.Entries[i].Path == path {
			return &man.Entries[i]
		}
	}
	return nil
}

// The owner's visits through the proxy become their copy: replayed as them, marked as a
// copy, and readable body by body.
func TestCopyOfWhatTheOwnerOpened(t *testing.T) {
	d, _ := testDaemon(t)
	n, a := serveCopyApp(t, d)
	for _, p := range []string{"/", "/app.js", "/api/recipes", "/api/me", "/missing"} {
		getAs(n, ownerID, p)
	}
	man := manifestOf(t, getAs(n, ownerID, copyPath))
	var paths []string
	for _, e := range man.Entries {
		paths = append(paths, e.Path)
	}
	if strings.Join(paths, " ") != "/ /api/recipes /app.js" {
		t.Errorf("paths = %v", paths)
	}
	if !strings.Contains(string(man.Whoami), `"role":"owner"`) || !man.Made.Equal(wireT0.Truncate(time.Second)) {
		t.Errorf("manifest = %+v", man)
	}
	recipes := entryAt(man, "/api/recipes")
	rec := getAs(n, ownerID, copyBodyPrefix+recipes.Body)
	if rec.Code != 200 || rec.Body.String() != `[{"name":"Soup","by":"alex@example.com"}]` ||
		rec.Header().Get("Cache-Control") != "no-store" || rec.Header().Get("Content-Type") != "application/octet-stream" {
		t.Errorf("body: %d %q %v", rec.Code, rec.Body, rec.Header())
	}
	sum := sha256.Sum256(rec.Body.Bytes())
	if hex.EncodeToString(sum[:]) != recipes.Body {
		t.Error("the body doesn't match its hash")
	}

	a.mu.Lock()
	defer a.mu.Unlock()
	if len(a.copied) != 3 {
		t.Fatalf("%d copy requests", len(a.copied))
	}
	for _, h := range a.copied {
		if h.Get("Ovenlight-User-Id") != "alex@example.com" || h.Get("Ovenlight-Role") != "owner" || h.Get("Cookie") != "" ||
			h.Get("X-Forwarded-Host") != "coach.tail1.ts.net" {
			t.Errorf("copy request headers: %v", h)
		}
	}
}

// Every request the app's own pages send counts as opening the app, kept in the person's
// copy or not: someone whose page stays loaded, asking only for data marked no-store,
// keeps their copy past 30 days. What the phone asks by itself doesn't count: the copy and
// its bodies, ovenlight.json, whoami, and an icon it can't save, which it fetches without
// Fetch Metadata each time Ovenlight comes to the front. A month of only those, and the
// copy is gone.
func TestWhatCountsAsOpeningTheApp(t *testing.T) {
	d, _ := testDaemon(t)
	n, _ := serveCopyApp(t, d)
	var day atomic.Int64
	n.copies.Now = func() time.Time { return wireT0.Add(time.Duration(day.Load()) * 24 * time.Hour) }
	getAs(n, ownerID, "/")
	getAs(n, ownerID, "/app.js")
	var man copies.Manifest
	for ; day.Load() <= 31; day.Add(1) {
		getAs(n, ownerID, "/api/me")
		if man = manifestOf(t, getAs(n, ownerID, copyPath)); entryAt(man, "/app.js") == nil {
			t.Fatalf("day %d: %+v", day.Load(), man)
		}
	}
	for ; day.Load() <= 62; day.Add(1) {
		getAs(n, ownerID, copyPath)
		getAs(n, ownerID, copyBodyPrefix+entryAt(man, "/").Body)
		getAs(n, ownerID, siteManifestPath)
		getAs(n, ownerID, whoamiPath)
		whoIsAs(n, ownerID)
		n.ServeHTTP(httptest.NewRecorder(), httptest.NewRequest("GET", "https://coach.tail1.ts.net/icon-512.png", nil)) // a 404
	}
	if rec := getAs(n, ownerID, copyPath); rec.Code != http.StatusNotFound || rec.Header().Get(errorHeader) != codeNotFound {
		t.Errorf("after a month of the phone's own requests: %d %s", rec.Code, rec.Body)
	}
}

// An opening of / the copies store saved still counts after a restart, and one a crash took
// inside its save delay doesn't. The mailbox simulator reads the store's own record of
// openings (copyApp.opened), so this is what holds a store that forgets saved ones.
func TestAnOpeningOfTheStartPageOutlastsARestartOnceSaved(t *testing.T) {
	s := newScene(t, keepWarmEveryone)
	sam := "guest:" + s.guest("coach", "Sam", samDev)
	opened := func(id string) bool {
		rs, _ := s.d.nodes["coach"].copies.Requests(id)
		return slices.ContainsFunc(rs, func(r copies.Request) bool { return r.Path == "/" && r.Opened })
	}
	getAs(s.d.nodes["coach"], ownerID, "/")
	s.restartCopies("coach", false)
	getAs(s.d.nodes["coach"], samDev, "/")
	if !opened(sam) {
		t.Fatal("setup: Sam's opening of / wasn't recorded")
	}
	s.restartCopies("coach", true)
	if !opened(ownerID.Login) {
		t.Error("the owner's opening of /, saved before a restart, doesn't count after a crash")
	}
	if opened(sam) {
		t.Error("Sam's opening of /, which a crash took before the store saved it, still counts")
	}
}

// What a person shares into an app stays off the disk: a GET share's address, the one way it
// could come back, is neither kept nor asked for again. The page without a query still is.
func TestAGETShareIsNotKept(t *testing.T) {
	d, _ := testDaemon(t)
	n, _ := serveCopyApp(t, d)
	for _, p := range []string{"/", "/notes/share?text=Soup", "/notes/share", "/notes/other?text=Soup"} {
		getAs(n, ownerID, p)
	}
	man := manifestOf(t, getAs(n, ownerID, copyPath))
	var paths []string
	for _, e := range man.Entries {
		paths = append(paths, e.Path)
	}
	if got := strings.Join(paths, " "); !strings.Contains(got, "/notes/share") || !strings.Contains(got, "/notes/other?text=Soup") || strings.Contains(got, "/notes/share?") {
		t.Errorf("paths = %v", paths)
	}
}

// A share the app redirects lands at an address the manifest doesn't name, with the phone's
// header still on it, so it stays out too. The app never sees the header.
func TestARedirectedShareIsNotKept(t *testing.T) {
	d, _ := testDaemon(t)
	n, a := serveCopyApp(t, d)
	getAs(n, ownerID, "/")
	whoIsAs(n, ownerID)
	req := httptest.NewRequest("GET", "https://coach.tail1.ts.net/notes/other?text=Soup", nil)
	req.Header.Set("Sec-Fetch-Site", "none")
	req.Header.Set(shareHeader, "1")
	rec := httptest.NewRecorder()
	n.ServeHTTP(rec, req)
	if rec.Code != http.StatusOK {
		t.Fatalf("share: %d %s", rec.Code, rec.Body)
	}
	a.mu.Lock()
	marked := a.live[len(a.live)-1].Get(shareHeader)
	a.mu.Unlock()
	if marked != "" {
		t.Error("the app saw the header")
	}
	for _, e := range manifestOf(t, getAs(n, ownerID, copyPath)).Entries {
		if strings.Contains(e.Path, "text=Soup") {
			t.Errorf("the copy kept %s", e.Path)
		}
	}
}

// A start page the app marks no-store leaves no copy a phone would show. Once that has
// lasted 10 minutes, as for any start page the app refuses, the owner is told there's no
// copy, and the app is asked for nothing more.
func TestANoStoreStartPageIsNoCopy(t *testing.T) {
	d, _ := testDaemon(t)
	n, a := serveCopyApp(t, d)
	a.noStore.Store(true)
	var later atomic.Int64
	n.copies.Now = func() time.Time { return wireT0.Add(time.Duration(later.Load())) }
	for _, p := range []string{"/", "/app.js", "/api/recipes"} {
		getAs(n, ownerID, p)
	}
	getAs(n, ownerID, copyPath) // refused only now, perhaps for a moment
	later.Store(int64(10 * time.Minute))
	a.mu.Lock()
	before := len(a.copied)
	a.mu.Unlock()
	if rec := getAs(n, ownerID, copyPath); rec.Code != http.StatusNotFound || rec.Header().Get(errorHeader) != codeNotFound {
		t.Errorf("10 minutes on: %d %s", rec.Code, rec.Body)
	}
	a.mu.Lock()
	defer a.mu.Unlock()
	if asked := len(a.copied) - before; asked != 1 {
		t.Errorf("asked the app for %d paths", asked)
	}
}

// A file the app serves as a download is never noted for a copy. A start page served as
// one is, so that a build finds it refused, as with no-store.
func TestADownloadIsNotRecorded(t *testing.T) {
	d, _ := testDaemon(t)
	n, a := serveCopyApp(t, d)
	a.download.Store(true)
	for _, p := range []string{"/", "/app.js", "/files/a.svg"} {
		getAs(n, ownerID, p)
	}
	if rs, _ := n.copies.Requests(n.ownerLogin()); slices.ContainsFunc(rs, func(r copies.Request) bool { return r.Path == "/files/a.svg" }) ||
		!slices.ContainsFunc(rs, func(r copies.Request) bool { return r.Path == "/" }) {
		t.Errorf("noted %+v", rs)
	}
}

// A phone can't pass a request off as the connector's copy: the header is the
// connector's.
func TestCopyHeaderCantBeSent(t *testing.T) {
	d, _ := testDaemon(t)
	n, a := serveCopyApp(t, d)
	whoIsAs(n, ownerID)
	req := httptest.NewRequest("GET", "https://coach.tail1.ts.net/", nil)
	req.Header.Set(copyHeader, "1")
	n.ServeHTTP(httptest.NewRecorder(), req)
	a.mu.Lock()
	defer a.mu.Unlock()
	if len(a.copied) != 0 || len(a.live) == 0 { // the connector reads / for ovenlight.json too
		t.Errorf("copied %d, live %d", len(a.copied), len(a.live))
	}
}

// By default only the owner keeps copies. With everyone, each guest gets their own view,
// and no one reads another's bodies.
func TestGuestCopies(t *testing.T) {
	d, _ := testDaemon(t)
	n, _ := serveCopyApp(t, d)
	d.sh.st.Guests = []Guest{{DeviceID: samDev.DeviceID, Person: "p-sam", Name: "Sam", App: "coach"}}
	getAs(n, samDev, "/api/recipes")
	// With no setting on record one may have been lost, and a 404 would delete Sam's copy.
	if rec := getAs(n, samDev, copyPath); rec.Code != http.StatusServiceUnavailable || rec.Header().Get(errorHeader) != codeUnavailable {
		t.Fatalf("guest copy with no setting: %d %s", rec.Code, rec.Body)
	}
	app := n.App()
	app.KeepWarm = keepWarmOwner
	n.setApp(app)
	if rec := getAs(n, samDev, copyPath); rec.Code != http.StatusNotFound || rec.Header().Get(errorHeader) != codeNotFound {
		t.Fatalf("guest copy while only the owner keeps one: %d %s", rec.Code, rec.Body)
	}

	app.KeepWarm = keepWarmEveryone
	n.setApp(app)
	getAs(n, samDev, "/api/recipes") // recorded only now
	sam := manifestOf(t, getAs(n, samDev, copyPath))
	if e := entryAt(sam, "/api/recipes"); e == nil {
		t.Fatalf("sam's copy: %+v", sam)
	} else if rec := getAs(n, samDev, copyBodyPrefix+e.Body); rec.Body.String() != `[{"name":"Soup","by":"guest:p-sam"}]` {
		t.Errorf("sam's recipes: %s", rec.Body)
	}
	getAs(n, ownerID, "/api/recipes")
	alex := manifestOf(t, getAs(n, ownerID, copyPath))
	if rec := getAs(n, samDev, copyBodyPrefix+entryAt(alex, "/api/recipes").Body); rec.Code != http.StatusNotFound {
		t.Errorf("sam read alex's recipes: %d %s", rec.Code, rec.Body)
	}
	// Someone who isn't a guest of the app is refused before any of this.
	if rec := getAs(n, kimDev, copyPath); rec.Code != http.StatusForbidden {
		t.Errorf("kim: %d", rec.Code)
	}
}

// A copy request carries what docs/app-contract.md lists, the identity headers, the Accept
// the person sent and Ovenlight-Copy, besides the forwarding headers, with an address that
// belongs to nobody, and what the HTTP client adds itself. It carries none of the person's user agent, Accept-Language,
// cookies or address, and nothing else their phone sent.
func TestACopyRequestCarriesNothingOfThePhone(t *testing.T) {
	d, _ := testDaemon(t)
	n, a := serveCopyApp(t, d)
	d.sh.st.Guests = []Guest{{DeviceID: samDev.DeviceID, Person: "p-sam", Name: "Sam", App: "coach"}}
	app := n.App()
	app.KeepWarm = keepWarmEveryone
	n.setApp(app)
	phone := map[string]string{
		"User-Agent":      "Mozilla/5.0 (iPhone; CPU iPhone OS 26_5 like Mac OS X) SamsPhone",
		"Accept-Language": "fr-CA,fr;q=0.9",
		"Cookie":          "session=sams-cookie",
		"X-Forwarded-For": "198.51.100.23",
		"X-Real-IP":       "198.51.100.23",
		"Referer":         "https://coach.tail1.ts.net/sams-referer",
		"Sec-Ch-Ua":       `"SamsBrowser";v="26"`,
		"Accept":          "text/html",
		"Sec-Fetch-Site":  "same-origin",
	}
	whoIsAs(n, samDev)
	for _, p := range []string{"/", "/app.js", "/api/recipes"} {
		req := httptest.NewRequest("GET", "https://coach.tail1.ts.net"+p, nil)
		req.RemoteAddr = "100.101.102.103:41641"
		for k, v := range phone {
			req.Header.Set(k, v)
		}
		n.ServeHTTP(httptest.NewRecorder(), req)
	}
	manifestOf(t, getAs(n, samDev, copyPath))

	allowed := map[string]bool{"Ovenlight-Role": true, "Ovenlight-User": true, "Ovenlight-User-Id": true, "Accept": true, copyHeader: true,
		"X-Forwarded-Host": true, "X-Forwarded-Proto": true, "X-Forwarded-For": true, "User-Agent": true, "Accept-Encoding": true}
	theirs := []string{phone["User-Agent"], phone["Accept-Language"], "sams-cookie", "198.51.100.23", "100.101.102.103", "sams-referer", "SamsBrowser", samDev.DeviceID, samDev.DeviceName}
	a.mu.Lock()
	defer a.mu.Unlock()
	if len(a.copied) != 3 {
		t.Fatalf("%d copy requests", len(a.copied))
	}
	for _, h := range a.copied {
		for name, values := range h {
			if !allowed[name] {
				t.Errorf("a copy request carries %s: %q", name, values)
			}
			for _, v := range values {
				for _, s := range theirs {
					if strings.Contains(v, s) {
						t.Errorf("a copy request's %s carries the phone's %q", name, s)
					}
				}
			}
		}
		if h.Get("Ovenlight-User-Id") != "guest:p-sam" || h.Get("Ovenlight-Role") != "guest" || h.Get("Accept") != "text/html" || h.Get("User-Agent") != "Ovenlight" ||
			h.Get("X-Forwarded-For") != "192.0.2.1" {
			t.Errorf("copy request headers: %v", h)
		}
	}
}

// A start page that redirects to a page no copy can keep, as / to a no-store /home, leaves
// only a dead end: there's no copy until the page can be kept.
func TestCopyOfAStartPageRedirectingOutOfIt(t *testing.T) {
	d, _ := testDaemon(t)
	n, a := serveCopyApp(t, d)
	a.rootMoved.Store(true)
	a.noStore.Store(true)
	getAs(n, ownerID, "/")
	getAs(n, ownerID, "/home")
	if rec := getAs(n, ownerID, copyPath); rec.Code != http.StatusNotFound || rec.Header().Get(errorHeader) != codeNotFound {
		t.Errorf("/home no-store: %d %s", rec.Code, rec.Body)
	}
	a.noStore.Store(false)
	n.copies.Now = func() time.Time { return wireT0.Add(copies.Fresh) }
	getAs(n, ownerID, "/home")
	if rec := getAs(n, ownerID, copyPath); rec.Code != http.StatusOK {
		t.Errorf("/home kept: %d %s", rec.Code, rec.Body)
	}
}

// A start page the app refuses, with no last answer to stand in for it, gives no copy while
// the refusal may be a moment's, and the direct path says the app answered, not that it's
// down.
func TestCopyOfAStartPageRefusedWithNoLastAnswer(t *testing.T) {
	d, _ := testDaemon(t)
	n, a := serveCopyApp(t, d)
	getAs(n, ownerID, "/")
	a.mu.Lock()
	a.refuses = ownerID.Name
	a.mu.Unlock()
	rec := getAs(n, ownerID, copyPath)
	if want := "Interview Coach is answering, but not with its start page right now"; rec.Code != http.StatusServiceUnavailable ||
		rec.Header().Get(errorHeader) != codeUnavailable || !strings.Contains(rec.Body.String(), want) {
		t.Errorf("refused: %d %s, want 503 %q", rec.Code, rec.Body, want)
	}
}

func TestCopyWhileTheAppIsDown(t *testing.T) {
	d, _ := testDaemon(t)
	n, _ := serveCopyApp(t, d)
	getAs(n, ownerID, "/")
	ln, _ := net.Listen("tcp", "127.0.0.1:0")
	app := n.App()
	app.Port = ln.Addr().(*net.TCPAddr).Port
	ln.Close()
	n.setApp(app)
	rec := getAs(n, ownerID, copyPath)
	if rec.Code != http.StatusServiceUnavailable || rec.Header().Get(errorHeader) != codeUnavailable {
		t.Errorf("app down: %d %s", rec.Code, rec.Body)
	}
	whoIsAs(n, ownerID)
	rec = httptest.NewRecorder()
	n.ServeHTTP(rec, httptest.NewRequest("POST", "https://coach.tail1.ts.net"+copyPath, nil))
	if rec.Code != http.StatusMethodNotAllowed {
		t.Errorf("POST: %d", rec.Code)
	}
}

// Copies go with the guests, the setting, the apps that had them and time.
func TestSweepCopies(t *testing.T) {
	d, _ := testDaemon(t)
	n, _ := serveCopyApp(t, d)
	d.loaded = true
	app := n.App()
	app.KeepWarm = keepWarmEveryone
	n.setApp(app)
	d.cfg.Apps[0] = app
	d.sh.st.Guests = []Guest{{DeviceID: samDev.DeviceID, Person: "p-sam", Name: "Sam", App: "coach"}}
	getAs(n, samDev, "/")
	manifestOf(t, getAs(n, samDev, copyPath))
	getAs(n, ownerID, "/")
	manifestOf(t, getAs(n, ownerID, copyPath))
	members := func() int {
		n.copies.Flush() // a build saves its copy after it answers
		files, _ := filepath.Glob(filepath.Join(copiesDir(d.stateDir, "coach"), "members", "*.json"))
		return len(files)
	}
	if members() != 2 {
		t.Fatalf("%d members", members())
	}

	now := time.Now()
	d.sh.st.Guests[0].RemovedAt = &now
	d.sweepCopies()
	if members() != 1 || getAs(n, ownerID, copyPath).Code != http.StatusOK {
		t.Errorf("after removing sam: %d members", members())
	}

	// Every sync ages what is left, even one that can't reach the API, as with no credential.
	os.Remove(credentialsPath(d.configPath))
	n.copies.Now = func() time.Time { return wireT0.Add(31 * 24 * time.Hour) }
	d.syncOnce()
	if members() != 0 {
		t.Errorf("a month on: %d members", members())
	}
	getAs(n, ownerID, "/")
	manifestOf(t, getAs(n, ownerID, copyPath))

	app.KeepWarm = keepWarmOff
	n.setApp(app)
	d.cfg.Apps[0] = app
	d.sweepCopies()
	if members() != 0 {
		t.Errorf("after turning it off: %d members", members())
	}
	bodies, _ := os.ReadDir(filepath.Join(copiesDir(d.stateDir, "coach"), "bodies"))
	if len(bodies) != 0 {
		t.Errorf("%d bodies left", len(bodies))
	}

	// An unpublished app's copies go through its store, so publishing it again starts
	// afresh rather than with what the store still held.
	old := openCopies(d.root, d.stateDir, "gone")
	old.Record(t.Context(), "riley@example.com", "/notes", "")
	old.Flush()
	d.deleteUnpublishedCopies()
	if _, err := os.Stat(copiesDir(d.stateDir, "gone")); err != nil {
		t.Errorf("the copies of an app only missing from the list: %v", err)
	}
	d.cfg.Remove("gone")
	d.deleteUnpublishedCopies()
	if _, err := os.Stat(copiesDir(d.stateDir, "gone")); !os.IsNotExist(err) {
		t.Errorf("an unpublished app's copies: %v", err)
	}
	if openCopies(d.root, d.stateDir, "gone") == old {
		t.Error("an unpublished app's store was handed out again")
	}
	d.loaded = false // no config file read: nothing is deleted
	os.MkdirAll(copiesDir(d.stateDir, "gone"), 0o700)
	d.deleteUnpublishedCopies()
	if _, err := os.Stat(copiesDir(d.stateDir, "gone")); err != nil {
		t.Errorf("deleted without a config: %v", err)
	}
}

// A link at the copies folder, a junction on Windows, that leads out of the state folder is
// refused when unpublished apps' copies are deleted: the folders where it leads stay.
func TestUnpublishedCopiesDeleteNothingThroughALink(t *testing.T) {
	d, _ := testDaemon(t)
	outside := t.TempDir()
	gone := filepath.Join(outside, "gone")
	if err := os.MkdirAll(gone, 0o700); err != nil {
		t.Fatal(err)
	}
	writeFile(t, filepath.Join(gone, "x"), "x")
	if err := plantLink(outside, filepath.Join(d.stateDir, "copies")); err != nil {
		t.Fatal(err)
	}
	d.cfg.Remove("gone")
	d.deleteUnpublishedCopies()
	if !exists(filepath.Join(gone, "x")) {
		t.Error("deleted an unpublished app's copies through a link at the copies folder")
	}
}

// A guest whose copy is being made when the setting stops covering them is told they have
// none, as they would be a moment later, so their phone deletes the one it has.
func TestASettingChangedMidBuildIsNoCopy(t *testing.T) {
	d, _ := testDaemon(t)
	n, _ := serveCopyApp(t, d)
	d.loaded = true
	release := make(chan struct{})
	slowHit := make(chan struct{}, 1)
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/slow" && r.Header.Get(copyHeader) != "" {
			select {
			case slowHit <- struct{}{}:
			default:
			}
			<-release
		}
		w.Write([]byte("hi " + r.URL.Path))
	}))
	t.Cleanup(srv.Close)
	t.Cleanup(func() { close(release) })
	app := n.App()
	app.Port = srv.Listener.Addr().(*net.TCPAddr).Port
	app.KeepWarm = keepWarmEveryone
	n.setApp(app)
	d.cfg.Apps[0] = app
	d.sh.st.Guests = []Guest{{DeviceID: samDev.DeviceID, Person: "p-sam", Name: "Sam", App: "coach"}}
	getAs(n, samDev, "/slow")
	done := make(chan *httptest.ResponseRecorder)
	go func() { done <- getAs(n, samDev, copyPath) }()
	<-slowHit
	app.KeepWarm = keepWarmOwner
	n.setApp(app)
	d.cfg.Apps[0] = app
	d.sweepCopies()
	if rec := <-done; rec.Code != http.StatusNotFound || rec.Header().Get(errorHeader) != codeNotFound {
		t.Errorf("answer: %d %s %s", rec.Code, rec.Header().Get(errorHeader), rec.Body)
	}
}

// An invite says whose phones keep a copy, and how to let guests' keep one. One that gets
// a starter copy says so, or what the copy waits for.
func TestKeepWarmShareLine(t *testing.T) {
	app := App{Name: "Coach", Slug: "coach"}
	starter := "Keep Warm: until they join, their phone can open a starter copy while this computer is asleep. After that, only your phone keeps a copy of Coach"
	if line := keepWarmShareLine(app, ""); !strings.HasPrefix(line, "Keep Warm: only your phone") || !strings.Contains(line, "ovenlight publish --slug coach --keep-warm everyone") {
		t.Errorf("owner only: %q", line)
	}
	if line := keepWarmShareLine(app, starterReady); !strings.HasPrefix(line, starter) || !strings.Contains(line, "ovenlight publish --slug coach --keep-warm everyone") {
		t.Errorf("owner only, with a starter: %q", line)
	}
	if line := keepWarmShareLine(app, starterUnopened); !strings.HasPrefix(line, "Keep Warm: open Coach on your phone once first, so the invite can carry a copy.") {
		t.Errorf("owner only, before they opened it: %q", line)
	}
	app.KeepWarm = keepWarmEveryone
	for _, starter := range []string{"", starterReady} {
		if line := keepWarmShareLine(app, starter); !strings.Contains(line, "their phone keeps a copy of Coach") {
			t.Errorf("everyone: %q", line)
		}
	}
	app.KeepWarm = keepWarmOff
	if line := keepWarmShareLine(app, ""); line != "" {
		t.Errorf("off: %q", line)
	}
}

// Republishing keeps the setting, and turning on guests' copies takes a terminal.
func TestPublishKeepWarm(t *testing.T) {
	dir := t.TempDir()
	p := &paths{config: filepath.Join(dir, "config.json"), state: filepath.Join(dir, "state")}
	if err := (&Config{Apps: []App{{Name: "Coach", Slug: "coach", Port: 4317}}}).Save(p.config); err != nil {
		t.Fatal(err)
	}
	keep := func() string {
		cfg, _ := LoadConfig(p.config)
		app, _ := cfg.Find("coach")
		return app.KeepWarm
	}
	if _, err := publishApp(p, App{Name: "Coach", Slug: "coach", Port: 4317, KeepWarm: keepWarmOff}, nil, nil, false, plain, nil); err != nil || keep() != keepWarmOff {
		t.Fatalf("off: %v, %q", err, keep())
	}
	if _, err := publishApp(p, App{Name: "Coach", Slug: "coach", Port: 4317}, nil, nil, false, plain, nil); err != nil || keep() != keepWarmOff {
		t.Errorf("republished: %v, %q", err, keep())
	}
	if _, err := publishApp(p, App{Name: "Coach", Slug: "coach", Port: 4317, KeepWarm: keepWarmEveryone}, nil, nil, false, plain, nil); err == nil ||
		!strings.Contains(err.Error(), "terminal") || keep() != keepWarmOff {
		t.Errorf("everyone without a terminal: %v, %q", err, keep())
	}
	if _, err := publishApp(p, App{Name: "Coach", Slug: "coach", Port: 4317, KeepWarm: "always"}, nil, nil, false, plain, nil); err == nil {
		t.Error("an unknown setting was saved")
	}
}

// Republishing keeps the limit, 30 stores the default, and keeping copies longer takes a
// terminal unless Keep Warm is off, since under owner an invite's starter goes to a
// guest's phone, while keeping them shorter doesn't.
func TestPublishKeepWarmDays(t *testing.T) {
	dir := t.TempDir()
	p := &paths{config: filepath.Join(dir, "config.json"), state: filepath.Join(dir, "state")}
	if err := (&Config{Apps: []App{{Name: "Coach", Slug: "coach", Port: 4317}}}).Save(p.config); err != nil {
		t.Fatal(err)
	}
	terminal := false
	was := fromTerminal
	t.Cleanup(func() { fromTerminal = was })
	fromTerminal = func() bool { return terminal }
	days := func() int {
		cfg, _ := LoadConfig(p.config)
		app, _ := cfg.Find("coach")
		return app.KeepWarmDays
	}
	publish := func(keepWarm string, d int) error {
		_, err := publishApp(p, App{Name: "Coach", Slug: "coach", Port: 4317, KeepWarm: keepWarm, KeepWarmDays: d}, nil, nil, false, plain, nil)
		return err
	}
	if err := publish("", 7); err != nil || days() != 7 {
		t.Fatalf("7 days: %v, %d", err, days())
	}
	if err := publish("", 0); err != nil || days() != 7 {
		t.Errorf("republished: %v, %d", err, days())
	}
	refused := func(err error, d int) bool {
		return err != nil && err.Error() == fmt.Sprintf("copies on your guests' phones can only be kept longer in a terminal: ovenlight publish --slug coach --keep-warm-days %d", d)
	}
	// Under owner, an invite's starter carries the limit to a guest's phone.
	if err := publish(keepWarmOwner, 20); !refused(err, 20) || days() != 7 {
		t.Errorf("the owner's longer without a terminal: %v, %d", err, days())
	}
	terminal = true
	if err := publish("", 20); err != nil || days() != 20 {
		t.Errorf("the owner's longer: %v, %d", err, days())
	}
	if err := publish("", 30); err != nil || days() != 0 || exists(keepWarmPath(p.config)) {
		t.Errorf("30 days: %v, %d", err, days())
	}
	if err := publish(keepWarmEveryone, 7); err != nil || days() != 7 {
		t.Fatalf("everyone for 7 days: %v, %d", err, days())
	}
	terminal = false
	for _, d := range []int{8, 30} {
		if err := publish("", d); !refused(err, d) || days() != 7 {
			t.Errorf("guests' for %d days without a terminal: %v, %d", d, err, days())
		}
	}
	if err := publish("", 3); err != nil || days() != 3 {
		t.Errorf("guests' shorter: %v, %d", err, days())
	}
	if err := publish("", 3); err != nil || days() != 3 {
		t.Errorf("guests' the same: %v, %d", err, days())
	}
	// Keep Warm turned off along the way, a longer limit puts nothing on a guest's phone.
	if err := publish(keepWarmOff, 14); err != nil || days() != 14 {
		t.Errorf("off for longer: %v, %d", err, days())
	}
	if err := publish("", 1); err == nil || days() != 14 {
		t.Errorf("1 day was saved: %v, %d", err, days())
	}
}

// publish refuses a limit outside 2 to 30 days before anything else, and says the one it
// sets.
func TestPublishKeepWarmDaysFlag(t *testing.T) {
	t.Setenv("HOME", t.TempDir())
	dir := t.TempDir()
	flags := []string{"--config", filepath.Join(dir, "config.json"), "--state", filepath.Join(dir, "state")}
	if err := (&Config{Apps: []App{{Name: "Coach", Slug: "coach", Port: 1}}}).Save(flags[1]); err != nil {
		t.Fatal(err)
	}
	for _, d := range []string{"0", "1", "31", "-2"} {
		out, _, err := captureOutput(t, func() error { return cmdPublish(append([]string{"--slug", "coach", "--keep-warm-days", d}, flags...)) })
		if err == nil || err.Error() != "--keep-warm-days is 2 to 30, not "+d || out != "" {
			t.Errorf("%s days: %v\n%s", d, err, out)
		}
	}
	out, _, _ := captureOutput(t, func() error {
		return cmdPublish(append([]string{"--slug", "coach", "--keep-warm-days", "7"}, flags...))
	}) // fails its checks, with nothing on port 1
	if !strings.Contains(out, "\nKeep Warm: phones delete their copy of Coach after 7 days without a new one.\n") {
		t.Errorf("7 days:\n%s", out)
	}
	if cfg, _ := LoadConfig(flags[1]); cfg.Apps[0].KeepWarmDays != 7 {
		t.Errorf("saved: %+v", cfg.Apps)
	}
	out, _, _ = captureOutput(t, func() error { return cmdPublish(append([]string{"--slug", "coach"}, flags...)) })
	if strings.Contains(out, "Keep Warm") {
		t.Errorf("republished:\n%s", out)
	}
}

// A direct copy carries its app's limit, and one asked for after the limit changed is
// built under the new one.
func TestCopyCarriesItsAppsLimit(t *testing.T) {
	d, _ := testDaemon(t)
	n, _ := serveCopyApp(t, d)
	getAs(n, ownerID, "/")
	rec := getAs(n, ownerID, copyPath)
	if man := manifestOf(t, rec); man.MaxAge != 30*24*60*60 || !strings.Contains(rec.Body.String(), `"maxAge":2592000,`) {
		t.Errorf("the default: %s", rec.Body)
	}
	app := n.App()
	app.KeepWarmDays = 7
	n.setApp(app) // as a reload does
	if man := manifestOf(t, getAs(n, ownerID, copyPath)); man.MaxAge != 7*24*60*60 {
		t.Errorf("7 days: %+v", man)
	}
}

// status and doctor show an app's Keep Warm limit when it isn't 30 days, and the text
// shows none while Keep Warm is off.
func TestStatusAndDoctorShowTheLimit(t *testing.T) {
	t.Setenv("HOME", t.TempDir())
	state, err := os.MkdirTemp("", "ol") // no connector runs here
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { os.RemoveAll(state) })
	p := &paths{config: filepath.Join(t.TempDir(), "config.json"), state: state}
	cfg := &Config{Apps: []App{
		{Name: "Coach", Slug: "coach", Port: 1, KeepWarmDays: 7},
		{Name: "Notes", Slug: "notes", Port: 2},
		{Name: "Recipes", Slug: "recipes", Port: 3, KeepWarmDays: 30},
		{Name: "Diary", Slug: "diary", Port: 4, KeepWarm: keepWarmOff, KeepWarmDays: 5},
	}}
	if err := cfg.Save(p.config); err != nil {
		t.Fatal(err)
	}
	line := "Keep Warm: phones delete their copy of Coach after 7 days without a new one."
	if out := statusOutput(t, p); !strings.Contains(out, "\n"+line+"\n") || strings.Count(out, "phones delete their copy") != 1 {
		t.Errorf("status:\n%s", out)
	}
	out, _, err := captureOutput(t, func() error { return cmdStatus([]string{"--config", p.config, "--state", p.state, "--json"}) })
	var st struct {
		Apps []struct {
			Slug         string
			KeepWarmDays *int `json:"keepWarmDays"`
		}
	}
	if err != nil {
		t.Fatal(err)
	}
	if err := json.Unmarshal([]byte(out), &st); err != nil {
		t.Fatal(err)
	}
	want := map[string]int{"coach": 7, "diary": 5}
	for _, a := range st.Apps {
		if d, ok := want[a.Slug]; ok != (a.KeepWarmDays != nil) || ok && *a.KeepWarmDays != d {
			t.Errorf("status --json, %s: %v", a.Slug, a.KeepWarmDays)
		}
	}
	var shown []Check
	for _, c := range runDoctor(cfg, p.state, p.config, newFence(othersChose)) {
		if c.ID == "keep-warm-days" {
			shown = append(shown, c)
		}
	}
	if len(shown) != 1 || shown[0].App != "coach" || shown[0].Status != statusOK || shown[0].Message != line {
		t.Errorf("doctor: %+v", shown)
	}
	if cmd := publishAgain(p, cfg.Apps[0]); !strings.HasSuffix(cmd, " --keep-warm-days 7") {
		t.Errorf("publishing Coach again: %s", cmd)
	}
	if cmd := publishAgain(p, cfg.Apps[2]); strings.Contains(cmd, "--keep-warm-days") {
		t.Errorf("publishing Recipes again: %s", cmd)
	}
}

// Turning copies off, or guests' copies alone, says when phones delete the ones they have.
func TestPublishSaysWhenCopiesGo(t *testing.T) {
	t.Setenv("HOME", t.TempDir())
	dir := t.TempDir()
	flags := []string{"--config", filepath.Join(dir, "config.json"), "--state", filepath.Join(dir, "state")}
	publish := func(setting string) string {
		t.Helper()
		if err := (&Config{Apps: []App{{Name: "Coach", Slug: "coach", Port: 1, KeepWarm: keepWarmEveryone}}}).Save(flags[1]); err != nil {
			t.Fatal(err)
		}
		stdout := os.Stdout
		f, _ := os.Create(filepath.Join(dir, "out"))
		os.Stdout = f
		cmdPublish(append([]string{"--slug", "coach", "--keep-warm", setting}, flags...)) // fails its checks, with nothing on port 1
		os.Stdout = stdout
		f.Close()
		out, _ := os.ReadFile(f.Name())
		return string(out)
	}
	if out := publish(keepWarmOwner); !strings.Contains(out, guestCopiesGoLine) {
		t.Errorf("everyone to owner:\n%s", out)
	}
	if out := publish(keepWarmOff); strings.Contains(out, guestCopiesGoLine) ||
		!strings.Contains(out, "Keep Warm is off for Coach: phones keep no new copy of it, and each deletes the one it has when it next reaches this computer") {
		t.Errorf("everyone to off:\n%s", out)
	}
}

// A new app on the default says its owner's phone keeps a copy and how to keep none; an
// update, or a first publish that sets Keep Warm, says nothing more.
func TestFirstPublishSaysKeepWarmIsOn(t *testing.T) {
	t.Setenv("HOME", t.TempDir())
	dir := t.TempDir()
	flags := []string{"--config", filepath.Join(dir, "config.json"), "--state", filepath.Join(dir, "state")}
	publish := func(args ...string) string {
		t.Helper()
		out, _, _ := captureOutput(t, func() error { return cmdPublish(append(args, flags...)) }) // fails its checks, with nothing on ports 1 and 2
		return out
	}
	exe, _ := os.Executable() // not the ovenlight on PATH, so the line names it in full, with the paths that aren't the default
	line := "Keep Warm: your phone keeps a copy of Coach for when this computer can't be reached. To keep none, run: " +
		shellQuote(exe) + " publish --config " + shellQuote(flags[1]) + " --state " + shellQuote(flags[3]) + " --slug coach --keep-warm off\n"
	if out := publish("--name", "Coach", "--port", "1"); strings.Count(out, line) != 1 || strings.Count(out, "Keep Warm") != 1 {
		t.Errorf("first publish:\n%s", out)
	}
	if out := publish("--slug", "coach"); strings.Contains(out, "Keep Warm") {
		t.Errorf("published again:\n%s", out)
	}
	if out := publish("--name", "Notes", "--port", "2", "--keep-warm", keepWarmOff); strings.Contains(out, "To keep none") ||
		strings.Count(out, "Keep Warm") != 1 || !strings.Contains(out, keepWarmLine("Notes", keepWarmOff)+"\n") {
		t.Errorf("first publish with --keep-warm off:\n%s", out)
	}
}

// copyAnswer is the manifest the wire file pins: the owner's copy of a page and a script.
func copyAnswer(t *testing.T, d *daemon) *httptest.ResponseRecorder {
	n, _ := serveCopyApp(t, d)
	getAs(n, wireOwner, "/app.js")
	return getAs(n, wireOwner, copyPath)
}
