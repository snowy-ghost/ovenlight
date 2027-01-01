package main

import (
	"bufio"
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"go/ast"
	"go/build"
	"go/parser"
	"go/token"
	"go/types"
	"image"
	"image/png"
	"io"
	"io/fs"
	"log"
	"mime"
	"net"
	"net/http"
	"net/http/httptest"
	"net/http/httptrace"
	"net/http/httputil"
	"net/url"
	"os"
	"os/user"
	"path/filepath"
	"reflect"
	"regexp"
	"runtime"
	"slices"
	"strconv"
	"strings"
	"sync/atomic"
	"testing"
	"time"
	"unicode/utf8"

	"github.com/snowy-ghost/ovenlight/connector/internal/jsonfile"
	"github.com/snowy-ghost/ovenlight/connector/internal/tsapi"
	"github.com/snowy-ghost/ovenlight/connector/internal/tsapi/tsapitest"
	"tailscale.com/envknob"
	"tailscale.com/health"
	"tailscale.com/ipn/ipnstate"
)

func TestApplyIdentityStripsForgedHeaders(t *testing.T) {
	h := http.Header{}
	h.Set("Tailscale-User-Login", "mallory@example.com")
	h.Set("Tailscale-Headers-Info", "x")
	h.Set("Ovenlight-Role", "owner")
	h.Set("Ovenlight-Anything", "x")
	h.Set("X-Ovenlight-User", "mallory")
	h["tailscale_user_login"] = []string{"mallory@example.com"} // WSGI/CGI alias
	h["OVENLIGHT_ROLE"] = []string{"owner"}
	h["Ovenlight.role"] = []string{"owner"} // PHP turns "." into "_" too
	h["Tailscale.user-Login"] = []string{"mallory@example.com"}
	h["X.forwarded.For"] = []string{"10.0.0.1"}
	h.Set("Cookie", "session=1")
	h.Set("X-Tailscale-Unrelated", "kept") // not a reserved prefix

	applyIdentity(h, caller{Identity: Identity{Login: "alex@example.com", Name: "Alex"}, Role: RoleOwner})

	want := http.Header{
		"Tailscale-User-Login":  {"alex@example.com"},
		"Tailscale-User-Name":   {"Alex"},
		"Ovenlight-User":        {"Alex"},
		"Ovenlight-User-Id":     {"alex@example.com"},
		"Ovenlight-Role":        {"owner"},
		"Cookie":                {"session=1"},
		"X-Tailscale-Unrelated": {"kept"},
	}
	if !reflect.DeepEqual(h, want) {
		t.Fatalf("headers = %v\nwant %v", h, want)
	}
}

func alternateCase(s string) string {
	b := []byte(s)
	for i := 0; i < len(b); i += 2 {
		b[i] = byte(strings.ToUpper(string(b[i]))[0])
	}
	return string(b)
}

func TestIsReservedHeaderNormalizesEverySpelling(t *testing.T) {
	var names []string
	for _, p := range reservedPrefixes {
		names = append(names, p+"user-login")
	}
	names = append(names, reservedNames...)
	for _, name := range names {
		for _, sep := range []string{"-", "_", ".", " "} {
			spelled := strings.ReplaceAll(name, "-", sep)
			for _, variant := range []string{spelled, strings.ToUpper(spelled), alternateCase(spelled)} {
				if !isReservedHeader(variant) {
					t.Errorf("isReservedHeader(%q) = false, want true", variant)
				}
			}
		}
	}
	for _, name := range []string{"X-Tailscale-Unrelated", "X.Tailscale.Unrelated", "Cookie", "Ovenlight", "X-Forwarded", "Tailscale"} {
		if isReservedHeader(name) {
			t.Errorf("isReservedHeader(%q) = true, want false", name)
		}
	}
}

func TestApplyIdentityEncodesNonASCIIAndFallsBackToLogin(t *testing.T) {
	h := http.Header{}
	applyIdentity(h, caller{Identity: Identity{Login: "zoe@example.com", Name: "Zoë"}, Role: RoleOwner})
	if got := h.Get("Ovenlight-User"); got != "=?utf-8?q?Zo=C3=AB?=" {
		t.Errorf("Ovenlight-User = %q", got)
	}
	h = http.Header{}
	applyIdentity(h, caller{Identity: Identity{Login: "sam@example.com"}, Role: RoleOwner})
	if got := h.Get("Ovenlight-User"); got != "sam@example.com" {
		t.Errorf("Ovenlight-User without a display name = %q", got)
	}
}

// A name that holds "=?" goes as B-encoded words, so an app that decodes encoded words
// reads it as typed, whatever it says. A long one is split between characters.
func TestHeaderValueEncodesEncodedWords(t *testing.T) {
	for _, name := range []string{"=?utf-8?q?Eugene?=", "=?utf-8?q?=E2=80=AEenegue?=", "a=?b", strings.Repeat("Zoë =?", 20)} {
		got := headerValue(name)
		for _, word := range strings.Split(got, " ") {
			if len(word) > 75 || !strings.HasPrefix(word, "=?utf-8?b?") {
				t.Errorf("%q: word %q", name, word)
			}
		}
		if decoded, err := new(mime.WordDecoder).DecodeHeader(got); err != nil || decoded != name {
			t.Errorf("%q went as %q, which decodes to %q (%v)", name, got, decoded, err)
		}
	}
	if got := headerValue("Eugene"); got != "Eugene" {
		t.Errorf("plain ASCII: %q", got)
	}
	if _, err := validGuestName("=?utf-8?q?Eugene?="); err == nil {
		t.Error("an encoded word passed as a name")
	}
}

func TestDecideRole(t *testing.T) {
	owner := "alex@example.com"
	cases := []struct {
		name   string
		caller Identity
		owner  string
		want   Role
	}{
		{"owner", Identity{Login: "alex@example.com"}, owner, RoleOwner},
		{"owner, different case", Identity{Login: "Alex@Example.com"}, owner, RoleOwner},
		{"another user", Identity{Login: "sam@example.com"}, owner, RoleDenied},
		{"tagged device", Identity{Login: "alex@example.com", Tagged: true, Tags: []string{"tag:server"}}, owner, RoleDenied},
		{"owner not known yet", Identity{Login: "alex@example.com"}, "", RoleDenied},
		{"no caller login", Identity{}, owner, RoleDenied},
		{"Unicode look-alike of the owner", Identity{Login: "\u212Aim@example.com"}, "kim@example.com", RoleDenied},
	}
	for _, c := range cases {
		if got := decideRole(c.caller, c.owner, nil, "coach"); got != c.want {
			t.Errorf("%s: got %q, want %q", c.name, got, c.want)
		}
	}
}

func TestProxyRewriteSetsIdentityAndTheTailnetHost(t *testing.T) {
	n := nodeIn(t, App{Name: "Coach", Slug: "coach", Port: 4317}, devOptions{})
	n.dnsName = "coach.tail1.ts.net"
	in := httptest.NewRequest("GET", "https://Coach.Tail1.ts.net.:443/cards?x=1", nil) // a spelling sameHost lets in
	in.Header.Set("Ovenlight-Role", "owner")
	in.Header.Set("X-Real-Ip", "10.0.0.1")
	in.Header.Set("Forwarded", "for=10.0.0.1")
	in.Header.Set("X-Forwarded-Prefix", "/evil")
	in.Header.Set("X-Forwarded-For", "10.0.0.1")
	in.RemoteAddr = "[fd7a:115c:a1e0::1]:41641"
	in.Header["X_Forwarded_Host"] = []string{"evil.example.com"} // WSGI/CGI alias
	addressed := []string{"True-Client-Ip", "Client-Ip", "Cf-Connecting-Ip", "X-Client-Ip", "X-Cluster-Client-Ip", "Fastly-Client-Ip"}
	for _, name := range addressed {
		in.Header.Set(name, "10.0.0.1")
	}
	in = in.WithContext(context.WithValue(in.Context(), callerKey{}, caller{Identity: Identity{Login: "d@example.com", Name: "D"}, Role: RoleOwner}))
	out := in.Clone(in.Context())
	n.rewrite(&httputil.ProxyRequest{In: in, Out: out})
	if out.URL.String() != "http://127.0.0.1:4317/cards?x=1" {
		t.Errorf("upstream URL = %s", out.URL)
	}
	if out.Host != "coach.tail1.ts.net" || out.Header.Get("X-Forwarded-Host") != "coach.tail1.ts.net" {
		t.Errorf("Host = %q, X-Forwarded-Host = %q, want the tailnet name", out.Host, out.Header.Get("X-Forwarded-Host"))
	}
	if out.Header.Get("Ovenlight-Role") != "owner" || out.Header.Get("Tailscale-User-Login") != "d@example.com" {
		t.Errorf("identity headers = %v", out.Header)
	}
	if out.Header.Get("X-Real-Ip") != "" || out.Header.Get("Forwarded") != "" ||
		out.Header.Get("X-Forwarded-Prefix") != "" || out.Header["X_Forwarded_Host"] != nil {
		t.Errorf("client-address headers passed through: %v", out.Header)
	}
	for _, name := range addressed {
		if out.Header.Get(name) != "" {
			t.Errorf("%s passed through", name)
		}
	}
	if out.Header.Get("X-Forwarded-Proto") != "https" || out.Header.Get("X-Forwarded-For") != "fd7a:115c:a1e0::1" {
		t.Errorf("X-Forwarded-Proto = %q, X-Forwarded-For = %q", out.Header.Get("X-Forwarded-Proto"), out.Header.Get("X-Forwarded-For"))
	}
}

// The access log shows a response's final code, not an informational one before it.
func TestStatusRecorderSkipsInformationalCodes(t *testing.T) {
	rec := &statusRecorder{ResponseWriter: httptest.NewRecorder()}
	rec.WriteHeader(http.StatusEarlyHints)
	rec.WriteHeader(http.StatusNotFound)
	if rec.code() != http.StatusNotFound {
		t.Errorf("code = %d", rec.code())
	}
	rec = &statusRecorder{ResponseWriter: httptest.NewRecorder()}
	rec.WriteHeader(http.StatusSwitchingProtocols)
	if rec.code() != http.StatusSwitchingProtocols {
		t.Errorf("upgrade code = %d", rec.code())
	}
}

// A guest's body can't pass for a request of its own, with forged identity headers, to
// an app that answers without reading it, and bodiless requests keep their connection.
func TestProxyClosesAfterABody(t *testing.T) {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { ln.Close() })
	seen := make(chan *http.Request, 10)
	var conns atomic.Int32
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			conns.Add(1)
			// Like Python's BaseHTTPRequestHandler: it answers without reading the body,
			// and keeps the connection unless asked to close it.
			go func() {
				defer c.Close()
				br := bufio.NewReader(c)
				for {
					req, err := http.ReadRequest(br)
					if err != nil {
						return
					}
					seen <- req
					io.WriteString(c, "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok")
					if req.Close {
						return
					}
				}
			}()
		}
	}()

	d, _ := testDaemon(t)
	n := d.nodes["coach"]
	n.app.Port = ln.Addr().(*net.TCPAddr).Port
	d.sh.st.Guests = []Guest{{DeviceID: samDev.DeviceID, Person: "p-sam", Name: "Sam", App: "coach"}}
	whoIsAs(n, samDev)
	send := func(method, path string, body io.Reader) {
		t.Helper()
		rec := httptest.NewRecorder()
		n.ServeHTTP(rec, httptest.NewRequest(method, "https://coach.tail1.ts.net"+path, body))
		if rec.Code != 200 || rec.Body.String() != "ok" {
			t.Fatalf("%s %s: %d %q", method, path, rec.Code, rec.Body)
		}
	}
	send("POST", "/notes", strings.NewReader("GET /forged HTTP/1.1\r\nHost: coach.tail1.ts.net\r\nOvenlight-Role: owner\r\nTailscale-User-Login: alex@example.com\r\n\r\n"))
	send("GET", "/a", nil)
	send("GET", "/b", nil)

	for _, want := range []string{"/notes", "/a", "/b"} {
		if req := <-seen; req.URL.Path != want || req.Header.Get("Ovenlight-Role") != "guest" {
			t.Fatalf("the app saw %s %s as %q, want %s as the guest", req.Method, req.URL.Path, req.Header.Get("Ovenlight-Role"), want)
		}
	}
	select {
	case req := <-seen:
		t.Fatalf("the app saw another request: %s %s", req.Method, req.URL.Path)
	default:
	}
	if got := conns.Load(); got != 2 {
		t.Errorf("%d connections to the app, want 2: one for the POST, one the GETs share", got)
	}

	// A chunked body (ContentLength -1) closes too; a WebSocket upgrade has no body.
	for _, c := range []struct {
		method, upgrade string
		length          int64
	}{{"POST", "", -1}, {"GET", "websocket", 0}} {
		in := httptest.NewRequest(c.method, "https://coach.tail1.ts.net/ws", nil)
		in.ContentLength = c.length
		in.Header.Set("Upgrade", c.upgrade)
		out := in.Clone(in.Context())
		n.rewrite(&httputil.ProxyRequest{In: in, Out: out})
		if out.Close != (c.length != 0) {
			t.Errorf("%s with length %d: Close = %v", c.method, c.length, out.Close)
		}
	}
}

// A request Go doesn't send again goes on a connection of its own, so an app closing a kept
// connection for idleness just as one goes out can't answer it 502: writes with and without
// a body, each sent from a moment before the app's idle timeout to a moment after it. GETs
// still share kept connections.
func TestProxyWritesGetAConnectionOfTheirOwn(t *testing.T) {
	proxyTo := func(idle time.Duration) func(method, body string) (code int, reused bool) {
		srv := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			io.Copy(io.Discard, r.Body)
		}))
		srv.Config.IdleTimeout = idle
		srv.Start()
		t.Cleanup(srv.Close)
		d, _ := testDaemon(t)
		n := d.nodes["coach"]
		n.app.Port = srv.Listener.Addr().(*net.TCPAddr).Port
		n.setOwner(d.cfg.Owner)
		whoIsAs(n, ownerID)
		return func(method, body string) (code int, reused bool) {
			t.Helper()
			req := httptest.NewRequest(method, "https://coach.tail1.ts.net/api/items/1", strings.NewReader(body))
			req.Header.Set("Sec-Fetch-Site", "same-origin")
			req = req.WithContext(httptrace.WithClientTrace(req.Context(), &httptrace.ClientTrace{
				GotConn: func(c httptrace.GotConnInfo) { reused = c.Reused },
			}))
			rec := httptest.NewRecorder()
			n.ServeHTTP(rec, req)
			return rec.Code, reused
		}
	}

	send := proxyTo(0) // an app that keeps idle connections
	send(http.MethodGet, "")
	if _, reused := send(http.MethodGet, ""); !reused {
		t.Error("a GET right after another didn't reuse its kept connection")
	}

	const idle = 5 * time.Millisecond
	send = proxyTo(idle)
	for _, c := range []struct{ method, body string }{
		{http.MethodPost, `{"done": true}`},
		{http.MethodPost, ""},
		{http.MethodPut, `{"done": true}`},
		{http.MethodPatch, `{"done": true}`},
		{http.MethodDelete, ""},
	} {
		failed, kept := 0, 0
		for i := range 40 {
			send(http.MethodGet, "") // the kept connection's last use
			time.Sleep(idle + time.Duration(i-10)*100*time.Microsecond)
			code, reused := send(c.method, c.body)
			if code != http.StatusOK {
				failed++
			}
			if reused {
				kept++
			}
		}
		if failed+kept > 0 {
			t.Errorf("%s with body %q: %d of 40 answered other than 200, and %d rode a kept connection", c.method, c.body, failed, kept)
		}
	}
}

// The connector's own namespace never reaches the app, however the path is spelled: the
// guard looks at it raw and cleaned, reads a backslash as a slash, ignores ASCII case and
// takes /__ovenlight with a ; parameter or a dot after it for itself.
func TestProxyKeepsTheOwnNamespaceFromTheApp(t *testing.T) {
	var hits atomic.Int32
	app := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		hits.Add(1)
		io.WriteString(w, "app")
	}))
	t.Cleanup(app.Close)
	d, _ := testDaemon(t)
	n := d.nodes["coach"]
	n.app.Port = app.Listener.Addr().(*net.TCPAddr).Port
	n.setOwner(d.cfg.Owner)
	whoIsAs(n, ownerID)
	for _, c := range []struct {
		path    string
		reached bool
	}{
		{"/__ovenlight/x", false},
		{"/__ovenlight/", false},
		{"/__ovenlight", false},
		{"/./__ovenlight/x", false},
		{"/x/../__ovenlight/x", false},
		{"/x/%2e%2e/__ovenlight/x", false},
		{"/__OVENLIGHT/x", false},
		{"/__ovenlight\\whoami", false},
		{"/__ovenlight/../x", false},
		{"/__ovenlight/..", false},
		{"/__OVENLIGHT\\..\\x", false},
		{"/__ovenlight;x/whoami", false},
		{"/__ovenlight./x", false},
		{"/__ovenlight%2e/x", false},
		{"/%2F__ovenlight/whoami", false},
		{"/__ovenlightx", true},
		{"/app/__ovenlight/", true},
	} {
		before := hits.Load()
		rec := httptest.NewRecorder()
		n.ServeHTTP(rec, httptest.NewRequest("GET", "https://coach.tail1.ts.net"+c.path, nil))
		reached := hits.Load() != before
		if reached != c.reached || (!c.reached && rec.Code != http.StatusNotFound) {
			t.Errorf("GET %s: %d, reached the app = %v, want reached = %v", c.path, rec.Code, reached, c.reached)
		}
	}
}

// A request that names an app node other than this one, as a notification's tap does with
// the node its key was pinned to, is 409 other_node, and neither the app nor the guest list
// sees it. Until the connector has read its own ID, one that names a node is 503
// unavailable, as an app still starting is, never another node's. A header that names none,
// or more than one, is 409 still. The one that names this node goes on without the header,
// and a request without it is as before.
func TestProxyRefusesARequestForAnotherNode(t *testing.T) {
	seen := make(chan http.Header, 10)
	app := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/notes/7" && r.Header.Get(copyHeader) == "" { // not the connector's own reads
			seen <- r.Header
		}
		io.WriteString(w, "app")
	}))
	t.Cleanup(app.Close)
	d, _ := testDaemon(t)
	n := d.nodes["coach"]
	n.app.Port = app.Listener.Addr().(*net.TCPAddr).Port
	n.setOwner(d.cfg.Owner)
	d.sh.st.Guests = []Guest{{DeviceID: samDev.DeviceID, Person: "p-sam", Name: "Sam", App: "coach"}}
	for _, c := range []struct {
		name, self string
		who        Identity
		node       []string // the request's Ovenlight-Node values, none for nil
		refused    string   // the error code, or "" for a request that reaches the app
	}{
		{"another node", "ncoach", ownerID, []string{"nold"}, codeOtherNode},
		{"another node, from a guest's page", "ncoach", samDev, []string{"nold"}, codeOtherNode},
		{"this node", "ncoach", ownerID, []string{"ncoach"}, ""},
		{"this node and another", "ncoach", ownerID, []string{"ncoach", "nold"}, codeOtherNode},
		{"no node", "ncoach", ownerID, []string{""}, codeOtherNode},
		{"own ID not known yet, this node", "", ownerID, []string{"ncoach"}, codeUnavailable},
		{"own ID not known yet, another node", "", samDev, []string{"nold"}, codeUnavailable},
		{"own ID not known yet, no node", "", ownerID, []string{""}, codeOtherNode},
		{"own ID not known yet, two nodes", "", ownerID, []string{"ncoach", "nold"}, codeOtherNode},
		{"no header", "ncoach", ownerID, nil, ""},
		{"no header, own ID not known yet", "", ownerID, nil, ""},
	} {
		t.Run(c.name, func(t *testing.T) {
			n.mu.Lock()
			n.selfID = c.self
			n.mu.Unlock()
			whoIsAs(n, c.who)
			req := httptest.NewRequest("GET", "https://coach.tail1.ts.net/notes/7", nil)
			req.Header.Set("Sec-Fetch-Site", "same-origin")
			for _, v := range c.node {
				req.Header.Add(nodeHeader, v)
			}
			rec := httptest.NewRecorder()
			n.ServeHTTP(rec, req)
			var got http.Header
			select {
			case got = <-seen:
			default:
			}
			if c.refused == "" {
				if rec.Code != http.StatusOK || got == nil || got.Get(nodeHeader) != "" {
					t.Fatalf("%d %q, the app saw Ovenlight-Node %q (reached %v)", rec.Code, rec.Body, got.Get(nodeHeader), got != nil)
				}
				return
			}
			want := map[string]int{codeOtherNode: http.StatusConflict, codeUnavailable: http.StatusServiceUnavailable}[c.refused]
			if rec.Code != want || rec.Header().Get(errorHeader) != c.refused || got != nil {
				t.Fatalf("%d %q, %s %q, reached the app = %v; want %d %s, unreached", rec.Code, rec.Body, errorHeader, rec.Header().Get(errorHeader), got != nil, want, c.refused)
			}
			if g := d.sh.st.activeGuest(samDev.DeviceID, "coach"); g.LastOpened != "" {
				t.Fatalf("the guest list noted an opening on %s", g.LastOpened)
			}
		})
	}
}

// No answer of the app's carries the connector's own names to the phone, which takes an
// Ovenlight-Error on one for the connector's: a forged 409 other_node would have the phone
// wipe the app's data and start over, at every load. A WebSocket upgrade's answer neither,
// nor an informational answer before the final one, nor a trailer after its body. The
// app's other headers go through.
func TestProxyKeepsTheConnectorsNamesFromTheAppsAnswers(t *testing.T) {
	forged := "Ovenlight-Error: other_node\r\nOvenlight-Copy: 1\r\nX-Ovenlight-Request: 1\r\nOvenlight_Role: owner\r\nX-App: kept\r\n"
	app := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		c, buf, err := w.(http.Hijacker).Hijack()
		if err != nil {
			return
		}
		defer c.Close()
		switch {
		case r.Header.Get("Upgrade") != "":
			buf.WriteString("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" + forged + "\r\n")
		case r.URL.Path == "/hints":
			buf.WriteString("HTTP/1.1 103 Early Hints\r\n" + forged + "\r\n")
			// Two trailers announced, the third not.
			buf.WriteString("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nTrailer: Ovenlight-Error, X-Ovenlight-Request\r\n" +
				"Connection: close\r\nX-App: kept\r\n\r\n4\r\nbody\r\n0\r\n" + forged + "\r\n")
		default:
			buf.WriteString("HTTP/1.1 409 Conflict\r\nContent-Length: 10\r\nConnection: close\r\n" + forged + "\r\nother node")
		}
		buf.Flush()
	}))
	t.Cleanup(app.Close)
	d, _ := testDaemon(t)
	n := d.nodes["coach"]
	n.app.Port = app.Listener.Addr().(*net.TCPAddr).Port
	n.setOwner(d.cfg.Owner)
	whoIsAs(n, ownerID)
	front := httptest.NewServer(n)
	t.Cleanup(front.Close)
	reserved := func(what string, h http.Header) {
		t.Helper()
		for name := range h {
			if k := headerKey(name); strings.HasPrefix(k, "ovenlight-") || strings.HasPrefix(k, "x-ovenlight-") {
				t.Errorf("%s: the app's %s: %s reached the phone", what, name, h.Get(name))
			}
		}
	}
	for _, c := range []struct{ name, request string }{
		{"a page", "GET / HTTP/1.1\r\nHost: coach.tail1.ts.net\r\nConnection: close\r\n\r\n"},
		{"early hints", "GET /hints HTTP/1.1\r\nHost: coach.tail1.ts.net\r\nConnection: close\r\n\r\n"},
		{"a WebSocket", "GET /ws HTTP/1.1\r\nHost: coach.tail1.ts.net\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
			"Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n\r\n"},
	} {
		conn, err := net.Dial("tcp", front.Listener.Addr().String())
		if err != nil {
			t.Fatal(err)
		}
		io.WriteString(conn, c.request)
		br := bufio.NewReader(conn)
		res, err := http.ReadResponse(br, nil)
		if err == nil && res.StatusCode == http.StatusEarlyHints {
			if res.Header.Get("X-App") != "kept" {
				t.Fatalf("%s: the 103 isn't the app's: %v", c.name, res.Header)
			}
			reserved(c.name+", its 103", res.Header)
			res, err = http.ReadResponse(br, nil)
		}
		if err != nil {
			conn.Close()
			t.Fatalf("%s: %v", c.name, err)
		}
		if res.Header.Get("X-App") != "kept" {
			t.Fatalf("%s: %d, not the app's answer: %v", c.name, res.StatusCode, res.Header)
		}
		reserved(c.name, res.Header)
		if res.StatusCode != http.StatusSwitchingProtocols {
			io.ReadAll(res.Body)
			if c.name == "early hints" && res.Trailer.Get("X-App") != "kept" {
				t.Fatalf("%s: no trailers came through: %v", c.name, res.Trailer)
			}
			reserved(c.name+", its trailer", res.Trailer)
		}
		conn.Close()
	}
}

// A target that isn't a path gets 400 and never reaches the app: an opaque one, or one
// that starts with //, would go on as another host's absolute URL, which an app server
// may take for its Host.
func TestProxyRefusesOpaqueTarget(t *testing.T) {
	var hits atomic.Int32
	app := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		hits.Add(1)
		io.WriteString(w, "app")
	}))
	t.Cleanup(app.Close)
	d, _ := testDaemon(t)
	n := d.nodes["coach"]
	n.app.Port = app.Listener.Addr().(*net.TCPAddr).Port
	n.setOwner(d.cfg.Owner)
	whoIsAs(n, ownerID)
	front := httptest.NewServer(n) // a real server reads the raw request line
	t.Cleanup(front.Close)
	for _, c := range []struct {
		target string
		want   int
	}{
		{"z:http://evil.example/x", http.StatusBadRequest},
		{"*", http.StatusBadRequest},
		{"//evil.example/x", http.StatusBadRequest},
		{"///evil.example/x", http.StatusBadRequest},
		{"https://coach.tail1.ts.net//evil.example/x", http.StatusBadRequest},
		{"//x/__ovenlight/claim", http.StatusBadRequest},
		{"//__ovenlight/whoami", http.StatusBadRequest},
		{"/x", http.StatusOK},
		{"/a//b", http.StatusOK},
		{"https://coach.tail1.ts.net/x", http.StatusOK},
	} {
		conn, err := net.Dial("tcp", front.Listener.Addr().String())
		if err != nil {
			t.Fatal(err)
		}
		before := hits.Load()
		io.WriteString(conn, "GET "+c.target+" HTTP/1.1\r\nHost: coach.tail1.ts.net\r\nConnection: close\r\n\r\n")
		res, err := http.ReadResponse(bufio.NewReader(conn), nil)
		conn.Close()
		if err != nil {
			t.Fatalf("GET %s: %v", c.target, err)
		}
		if reached := hits.Load() != before; res.StatusCode != c.want || reached != (c.want == http.StatusOK) {
			t.Errorf("GET %s: %d, reached the app = %v, want %d", c.target, res.StatusCode, reached, c.want)
		}
	}
}

func TestParsePageAndManifest(t *testing.T) {
	page := parsePage(strings.NewReader(`<html><head>
	  <meta name="theme-color" content="#eef2f4" media="(prefers-color-scheme: light)">
	  <link href="manifest.webmanifest" rel="manifest">
	  <link rel="icon" href="icon.svg" type="image/svg+xml">
	  <LINK REL="apple-touch-icon" HREF="/apple-touch-icon.png">
	</head></html>`))
	want := pageInfo{Manifest: "manifest.webmanifest", TouchIcon: "/apple-touch-icon.png", ThemeColor: "#eef2f4"}
	if page != want {
		t.Fatalf("page = %+v, want %+v", page, want)
	}

	base, _ := url.Parse("http://127.0.0.1:4317/")
	manifestURL, _ := base.Parse("app/manifest.webmanifest")
	m := webManifest{ThemeColor: "#0e6b66"}
	m.Icons = append(m.Icons,
		manifestIcon{"icon-192.png", "192x192", "image/png"},
		manifestIcon{"icon-512.png", "512x512", "image/png"},
		manifestIcon{"icon.svg", "any", "image/svg+xml"},
		manifestIcon{"huge.png", "2048x2048", "image/png"},
	)
	got := buildSiteManifest(App{Name: "Interview Coach", Slug: "interview-coach"}, base, page, manifestURL, &m)
	if got.Icon == nil || *got.Icon != "/app/icon-512.png" {
		t.Errorf("icon = %v, want /app/icon-512.png", got.Icon)
	}
	if got.ThemeColor == nil || *got.ThemeColor != "#0e6b66" {
		t.Errorf("theme = %v, want the manifest's", got.ThemeColor)
	}
	if got.Name != "Interview Coach" || got.Slug != "interview-coach" || got.Version != 1 {
		t.Errorf("manifest = %+v", got)
	}
}

// The icon closest to 512 px wins, the larger of two as close, whatever the order.
func TestBestIcon(t *testing.T) {
	icon := func(src, sizes string) manifestIcon { return manifestIcon{src, sizes, "image/png"} }
	cases := []struct {
		icons []manifestIcon
		want  string
	}{
		{[]manifestIcon{icon("1024.png", "1024x1024"), icon("512.png", "512x512")}, "512.png"},
		{[]manifestIcon{icon("1024.png", "1024x1024"), icon("600.png", "600x600")}, "600.png"},
		{[]manifestIcon{icon("256.png", "256x256"), icon("768.png", "768x768")}, "768.png"},
		{[]manifestIcon{icon("192.png", "192x192"), icon("2048.png", "2048x2048")}, "192.png"},
		{[]manifestIcon{icon("any.png", "any")}, "any.png"},
	}
	for _, c := range cases {
		if got := (webManifest{Icons: c.icons}).bestIcon(); got != c.want {
			t.Errorf("%v: %s, want %s", c.icons, got, c.want)
		}
	}
}

// The manifest's theme color wins over the page's only when it's one Ovenlight reads,
// so a page's meta tag, which check suggests, takes effect.
func TestSiteManifestThemeFallsBackToPage(t *testing.T) {
	base, _ := url.Parse("http://127.0.0.1:4317/")
	for _, c := range []struct{ manifest, page, want string }{
		{"rgb(1, 2, 3)", "#abc", "#abc"},
		{"#123456", "#abc", "#123456"},
		{"rgb(1, 2, 3)", "", "rgb(1, 2, 3)"}, // check names what the app gave
		{"", "#abc", "#abc"},
	} {
		got := buildSiteManifest(App{Name: "T", Slug: "t"}, base, pageInfo{ThemeColor: c.page}, base, &webManifest{ThemeColor: c.manifest})
		if got.ThemeColor == nil || *got.ThemeColor != c.want {
			t.Errorf("manifest %q, page %q: %v, want %q", c.manifest, c.page, got.ThemeColor, c.want)
		}
	}
}

// The manifest's theme color wins only as the phones read it: at most 16 bytes, trimmed of
// tabs and spaces but not line breaks. Check names the color it gives as the phones read it.
func TestBuildSiteManifestThemeNewline(t *testing.T) {
	base, _ := url.Parse("http://127.0.0.1:4317/")
	for _, c := range []struct {
		manifest string
		reads    bool
	}{
		{"#1a2b3c\n", false},
		{"\u00a0#1a2b3c\t", true},
		{strings.Repeat(" ", 10) + "#1a2b3c", false},
	} {
		want := "#abc"
		if c.reads {
			want = c.manifest
		}
		got := buildSiteManifest(App{Name: "T", Slug: "t"}, base, pageInfo{ThemeColor: "#abc"}, base, &webManifest{ThemeColor: c.manifest})
		if got.ThemeColor == nil || *got.ThemeColor != want {
			t.Errorf("manifest %q: %v, want %q", c.manifest, got.ThemeColor, want)
		}
		if check := themeCheck(SiteManifest{ThemeColor: &c.manifest}, strconv.Quote); (check.Status == statusOK) != c.reads {
			t.Errorf("check of %q: %s %s", c.manifest, check.Status, check.Message)
		}
	}
}

// A command run as root with another account's HOME is refused, as sudo leaves HOME on
// a Mac, and so is one without HOME, whose files would be found from the current folder.
// Root with its own home, and anyone else, go ahead.
func TestRootWithAnotherHomeRefused(t *testing.T) {
	other := t.TempDir()
	t.Setenv("HOME", other)
	// The XDG folders are the test's to set, not the account's running it: GitHub's Linux
	// runner sets XDG_CONFIG_HOME to its own ~/.config, which root would rightly refuse.
	t.Setenv("XDG_CONFIG_HOME", "")
	t.Setenv("XDG_STATE_HOME", "")
	// A current folder that isn't root's alone, whoever runs the test.
	elsewhere := t.TempDir()
	if err := os.Chmod(elsewhere, 0o777); err != nil {
		t.Fatal(err)
	}
	t.Chdir(elsewhere)
	root, err := user.LookupId("0")
	if err != nil {
		// No account for root, as in a scratch container: no home to tell its own by.
		if err := rootWithAnotherHome(0); err != nil {
			t.Errorf("root without an account: %v", err)
		}
		return
	}
	if err := rootWithAnotherHome(0); err == nil || err.Error() != "this runs as root with HOME set to "+other+", which is another account's home folder. That account's app commands would then run as root, so run this as yourself, without sudo." {
		t.Errorf("root with another HOME: %v", err)
	}
	if err := rootWithAnotherHome(501); err != nil {
		t.Errorf("another account: %v", err)
	}
	t.Setenv("HOME", "")
	if err := rootWithAnotherHome(0); err == nil || err.Error() != noHomeAsRoot {
		t.Errorf("root without HOME: %v", err)
	}
	// In a folder that's root's alone, as / is where a systemd unit without User= starts,
	// the files found from it are root's; in one others may write into, they aren't.
	t.Run("current folder", func(t *testing.T) {
		t.Chdir("/")
		if err := rootWithAnotherHome(0); err != nil {
			t.Errorf("root without HOME in /: %v", err)
		}
		t.Chdir("/tmp")
		if err := rootWithAnotherHome(0); err == nil || err.Error() != noHomeAsRoot {
			t.Errorf("root without HOME in /tmp: %v", err)
		}
	})
	t.Setenv("HOME", root.HomeDir)
	if err := rootWithAnotherHome(0); err != nil {
		t.Errorf("root with its own home: %v", err)
	}
	if runtime.GOOS == "darwin" {
		return
	}
	// The folders the connector reads before HOME there, as su without - leaves them.
	for _, name := range []string{"XDG_CONFIG_HOME", "XDG_STATE_HOME"} {
		t.Setenv(name, other)
		if err := rootWithAnotherHome(0); err == nil || err.Error() != "this runs as root with "+name+" set to "+other+", which is another account's folder. That account's app commands would then run as root, so run this as yourself, not through sudo or su." {
			t.Errorf("root with another %s: %v", name, err)
		}
		t.Setenv(name, "")
	}
	t.Setenv("XDG_CONFIG_HOME", filepath.Join(root.HomeDir, ".config"))
	t.Setenv("XDG_STATE_HOME", filepath.Join(root.HomeDir, ".local", "state"))
	if err := rootWithAnotherHome(0); err != nil {
		t.Errorf("root with its own XDG folders: %v", err)
	}
	// Without HOME, the XDG folders are still checked, and with both root's own, the
	// connector's files are root's.
	t.Setenv("HOME", "")
	if err := rootWithAnotherHome(0); err != nil {
		t.Errorf("root without HOME, with its own XDG folders: %v", err)
	}
	t.Setenv("XDG_CONFIG_HOME", other)
	if err := rootWithAnotherHome(0); err == nil || err.Error() != "this runs as root with XDG_CONFIG_HOME set to "+other+", which is another account's folder. That account's app commands would then run as root, so run this as yourself, not through sudo or su." {
		t.Errorf("root without HOME, with another XDG_CONFIG_HOME: %v", err)
	}
	t.Setenv("XDG_CONFIG_HOME", filepath.Join(root.HomeDir, ".config"))
	t.Setenv("XDG_STATE_HOME", "")
	if err := rootWithAnotherHome(0); err == nil || err.Error() != noHomeAsRoot {
		t.Errorf("root without HOME or XDG_STATE_HOME: %v", err)
	}
}

func TestSiteManifestWithoutWebManifest(t *testing.T) {
	base, _ := url.Parse("http://127.0.0.1:4317/")
	got := buildSiteManifest(App{Name: "Plain", Slug: "plain"}, base, pageInfo{}, nil, nil)
	if got.Icon != nil || got.ThemeColor != nil {
		t.Errorf("expected null icon and theme, got %+v", got)
	}
	// An icon on another origin can't be fetched through the app's node.
	got = buildSiteManifest(App{Name: "X", Slug: "x"}, base, pageInfo{TouchIcon: "https://cdn.example.com/i.png"}, nil, nil)
	if got.Icon != nil {
		t.Errorf("off-origin icon kept: %v", *got.Icon)
	}
}

// A share_target becomes a path on the app's own origin with what a phone needs, or nothing
// and a reason. One of the wrong shape leaves the rest of the manifest alone.
func TestShareTarget(t *testing.T) {
	manifestURL, _ := url.Parse("http://127.0.0.1:4317/app/manifest.webmanifest")
	urlencoded := "application/x-www-form-urlencoded"
	all := ShareParams{Title: "title", Text: "text", URL: "url"}
	cases := []struct {
		name, declared string
		want           *ShareTarget
		why            string
	}{
		{"none", ``, nil, ""},
		{"null", `null`, nil, ""},
		{"defaults", `{"action": "/share", "params": {"title": "title", "text": "text", "url": "url"}}`,
			&ShareTarget{"/share", "GET", urlencoded, all}, ""},
		{"against the manifest's URL", `{"action": "share?from=phone#x", "method": "post", "enctype": "APPLICATION/X-WWW-FORM-URLENCODED", "params": {"url": "link"}}`,
			&ShareTarget{"/app/share?from=phone", "POST", urlencoded, ShareParams{URL: "link"}}, ""},
		{"multipart kept as declared", `{"action": "/share", "method": "POST", "enctype": "multipart/form-data", "params": {"text": "body", "files": [{"name": "f", "accept": ["image/*"]}]}}`,
			&ShareTarget{"/share", "POST", "multipart/form-data", ShareParams{Text: "body"}}, ""},
		{"urlencoded with a charset", `{"action": "/share", "method": "POST", "enctype": "application/x-www-form-urlencoded; charset=utf-8", "params": {"text": "t"}}`, nil, "enctype"},
		{"padded enctype", `{"action": "/share", "method": "POST", "enctype": " application/x-www-form-urlencoded ", "params": {"text": "t"}}`, nil, "enctype"},
		{"params as a string", `{"action": "/share", "params": "text"}`, nil, "params aren't an object"},
		{"text/plain", `{"action": "/share", "method": "POST", "enctype": "text/plain", "params": {"text": "t"}}`, nil, "enctype"},
		{"GET multipart", `{"action": "/share", "enctype": "multipart/form-data", "params": {"text": "t"}}`, nil, "enctype"},
		{"off origin", `{"action": "https://elsewhere.example/share", "params": {"url": "url"}}`, nil, "isn't a path on the app's own origin"},
		{"another host in a path's clothes", `{"action": "//elsewhere.example/share", "params": {"url": "url"}}`, nil, "isn't a path on the app's own origin"},
		{"no action", `{"params": {"url": "url"}}`, nil, "it names no action"},
		{"empty action", `{"action": " ", "params": {"url": "url"}}`, nil, "it names no action"},
		{"another method", `{"action": "/share", "method": "PUT", "params": {"url": "url"}}`, nil, "only GET and POST"},
		{"no params", `{"action": "/share", "params": {}}`, nil, "no text or url"},
		{"only a title", `{"action": "/share", "params": {"title": "title"}}`, nil, "no text or url"},
		{"only files", `{"action": "/share", "method": "POST", "enctype": "multipart/form-data", "params": {"files": []}}`, nil, "no text or url"},
		{"wrong shape", `"share"`, nil, "isn't an object"},
		// The phones read these the same way (testAShareTargetReadsAsTheConnectorReadsIt).
		{"empty method", `{"action": "/share", "method": "", "params": {"text": "t"}}`, nil, "method"},
		{"null method", `{"action": "/share", "method": null, "params": {"text": "t"}}`, &ShareTarget{"/share", "GET", urlencoded, ShareParams{Text: "t"}}, ""},
		{"numeric method", `{"action": "/share", "method": 5, "params": {"text": "t"}}`, nil, "its method isn't a string"},
		{"empty enctype", `{"action": "/share", "method": "POST", "enctype": "", "params": {"text": "t"}}`, nil, "enctype"},
		{"numeric param", `{"action": "/share", "params": {"url": 1, "text": "t"}}`, nil, "its params' url isn't a string"},
		{"upper-case keys", `{"ACTION": "/share", "Method": "POST", "Params": {"URL": "u"}}`, nil, "no text or url"},
		{"padded action", `{"action": " /share ", "params": {"text": "t"}}`, &ShareTarget{"/share", "GET", urlencoded, ShareParams{Text: "t"}}, ""},
		// The phones drop a target whose six fields come to more than 2048 UTF-16 units.
		{"past the bound together", `{"action": "/` + strings.Repeat("a", 1499) + `", "params": {"text": "` + strings.Repeat("t", 600) + `"}}`,
			nil, "come to 2136 UTF-16 units"},
		{"at the bound", `{"action": "/` + strings.Repeat("a", 1499) + `", "params": {"text": "` + "\U0001F600" + strings.Repeat("t", 510) + `"}}`,
			&ShareTarget{"/" + strings.Repeat("a", 1499), "GET", urlencoded, ShareParams{Text: "\U0001F600" + strings.Repeat("t", 510)}}, ""},
		// Encoded as RFC 3986 asks, so Android's java.net.URI parses it.
		{"loose query", `{"action": "/share?tag=a b&x={y}&p=100%&e=%41&é=[1]", "params": {"text": "t"}}`,
			&ShareTarget{"/share?tag=a%20b&x=%7By%7D&p=100%25&e=%41&%C3%A9=%5B1%5D", "GET", urlencoded, ShareParams{Text: "t"}}, ""},
	}
	for _, c := range cases {
		var m webManifest
		manifest := `{"theme_color": "#123456"}`
		if c.declared != "" {
			manifest = `{"theme_color": "#123456", "share_target": ` + c.declared + `}`
		}
		if err := json.Unmarshal([]byte(manifest), &m); err != nil {
			t.Fatalf("%s: %v", c.name, err)
		}
		got, why := m.shareTarget(manifestURL)
		if !reflect.DeepEqual(got, c.want) || !strings.Contains(why, c.why) || (c.why == "" && why != "") {
			t.Errorf("%s: %+v, %q; want %+v, %q", c.name, got, why, c.want, c.why)
		}
		site := buildSiteManifest(App{Name: "T", Slug: "t"}, manifestURL, pageInfo{}, manifestURL, &m)
		if !reflect.DeepEqual(site.ShareTarget, c.want) || site.ThemeColor == nil {
			t.Errorf("%s: the site's manifest: %+v", c.name, site)
		}
	}
	var m webManifest
	if err := json.Unmarshal([]byte(`{"SHARE_TARGET": {"action": "/share", "params": {"text": "t"}}}`), &m); err != nil {
		t.Fatal(err)
	}
	if got, why := m.shareTarget(manifestURL); got != nil || why != "" {
		t.Errorf("SHARE_TARGET read as share_target: %+v, %q", got, why)
	}
}

func TestFetchSiteManifestFromUpstream(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/":
			w.Write([]byte(`<link rel="manifest" href="/m.json">`))
		case "/m.json":
			w.Write([]byte(`{"theme_color":"#123456","icons":[{"src":"i.png","sizes":"180x180"}]}`))
		default:
			http.NotFound(w, r)
		}
	}))
	defer srv.Close()
	up, _ := url.Parse(srv.URL)
	got, err := fetchSiteManifest(t.Context(), srv.Client(), up, App{Name: "T", Slug: "t"})
	if err != nil {
		t.Fatal(err)
	}
	if got.Icon == nil || *got.Icon != "/i.png" || *got.ThemeColor != "#123456" {
		t.Errorf("got %+v", got)
	}
}

// After / redirects on the app, as many times as check allows, the page's relative links
// resolve against the page it lands on, as a browser's do.
func TestFetchSiteManifestFollowsTheRedirectedPage(t *testing.T) {
	for _, hops := range []int{1, maxRedirects} {
		redirects, from := map[string]string{}, "/"
		for i := 1; i < hops; i++ {
			redirects[from] = fmt.Sprintf("/hop%d", i)
			from = redirects[from]
		}
		redirects[from] = "/app/"
		srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			if to, ok := redirects[r.URL.Path]; ok {
				http.Redirect(w, r, to, http.StatusFound)
				return
			}
			appPages(w, r)
		}))
		up, _ := url.Parse(srv.URL)
		got, err := fetchSiteManifest(t.Context(), metaClient, up, App{Name: "T", Slug: "t"})
		if err != nil || got.Icon == nil || *got.Icon != "/app/i.png" {
			t.Errorf("%d redirects: %+v, %v", hops, got, err)
		}
		srv.Close()
	}
	// A redirect off the app, even to another port on its address, keeps nothing.
	other := httptest.NewServer(http.HandlerFunc(appPages))
	defer other.Close()
	srv := httptest.NewServer(http.RedirectHandler(other.URL+"/app/", http.StatusFound))
	defer srv.Close()
	up, _ := url.Parse(srv.URL)
	if got, err := fetchSiteManifest(t.Context(), metaClient, up, App{Name: "T", Slug: "t"}); !errors.Is(err, errLeavesApp) || got.Icon != nil {
		t.Errorf("to another port: %+v, %v", got, err)
	}
}

// Discovery asks as the proxy does, with X-Forwarded-Proto: https, so an app that sends
// plain http to https answers it, and a link the app builds from that scheme stays on it.
func TestDiscoverAppThatRedirectsToHTTPS(t *testing.T) {
	// The icon is relative, or built from the request with the scheme it was told, or with
	// the plain one it came over: only the host and port count.
	for _, scheme := range []string{"", "https://", "http://"} {
		srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			if r.Header.Get("X-Forwarded-Proto") != "https" {
				http.Redirect(w, r, "https://"+r.Host+r.URL.Path, http.StatusMovedPermanently)
				return
			}
			icon := "i.png"
			if scheme != "" {
				icon = scheme + r.Host + "/i.png"
			}
			switch r.URL.Path {
			case "/":
				w.Write([]byte(`<link rel="manifest" href="/m.json">`))
			case "/m.json":
				fmt.Fprintf(w, `{"theme_color":"#123456","icons":[{"src":%q,"sizes":"512x512","type":"image/png"}]}`, icon)
			default:
				http.NotFound(w, r)
			}
		}))
		up, _ := url.Parse(srv.URL)
		got, err := fetchSiteManifest(t.Context(), metaClient, up, App{Name: "T", Slug: "t"})
		if err != nil || got.Icon == nil || *got.Icon != "/i.png" {
			t.Errorf("%q: %+v, %v", scheme, got, err)
		}
		srv.Close()
	}
}

// appPages is an app whose page at /app/ links a web manifest with an icon.
func appPages(w http.ResponseWriter, r *http.Request) {
	switch r.URL.Path {
	case "/app/":
		w.Write([]byte(`<link rel="manifest" href="m.json">`))
	case "/app/m.json":
		w.Write([]byte(`{"theme_color":"#123456","icons":[{"src":"i.png","sizes":"180x180"}]}`))
	default:
		http.NotFound(w, r)
	}
}

// A manifest that failed to load (the network, a timeout, 5xx, 408 or 429) is read again by
// the next ovenlight.json, which answers what that read finds. Another 4xx is the app's
// answer, which reading again wouldn't change.
func TestAFailedManifestReadIsRetried(t *testing.T) {
	for _, tc := range []struct {
		code  int
		again bool
	}{{http.StatusServiceUnavailable, true}, {http.StatusTooManyRequests, true}, {http.StatusNotFound, false}, {http.StatusFound, false}} {
		var failing atomic.Bool
		failing.Store(true)
		app := appServer(t, func(w http.ResponseWriter, r *http.Request) {
			switch {
			case r.URL.Path == "/":
				fmt.Fprint(w, `<link rel="manifest" href="/m.json">`)
			case failing.Load() && tc.code == http.StatusFound:
				http.Redirect(w, r, "http://elsewhere.example/m.json", tc.code)
			case failing.Load():
				http.Error(w, "not now", tc.code)
			default:
				fmt.Fprint(w, `{"share_target": {"action": "/share", "params": {"text": "text"}}}`)
			}
		})
		n := nodeIn(t, app, devOptions{})
		t.Cleanup(n.cancel)
		n.refreshMeta()
		failing.Store(false)
		if again := n.siteManifest().ShareTarget != nil; again != tc.again {
			t.Errorf("after a %d, the first ovenlight.json read the manifest again: %v, want %v", tc.code, again, tc.again)
		}
	}
}

// A reread the app is slow to answer holds ovenlight.json only up to 2 s, so a phone's probe
// still gets an answer, and asks meanwhile start no second read.
func TestASlowRereadHoldsOvenlightJSONBriefly(t *testing.T) {
	var reads atomic.Int32
	release := make(chan struct{})
	app := appServer(t, func(w http.ResponseWriter, r *http.Request) {
		if reads.Add(1) == 1 {
			http.Error(w, "starting", http.StatusServiceUnavailable)
			return
		}
		<-release
		fmt.Fprint(w, `<title>Coach</title>`)
	})
	t.Cleanup(func() {
		select {
		case <-release:
		default:
			close(release)
		}
	})
	n := nodeIn(t, app, devOptions{})
	t.Cleanup(n.cancel)
	n.refreshMeta()
	for range 2 {
		start := time.Now()
		n.siteManifest()
		if waited := time.Since(start); waited > 3*time.Second {
			t.Fatalf("ovenlight.json waited %v on the reread", waited)
		}
	}
	if got := reads.Load(); got != 2 {
		t.Errorf("the app was read %d times, want 2: the first read and one reread", got)
	}
	close(release)
	n.siteManifest()
	n.mu.Lock()
	defer n.mu.Unlock()
	if n.metaErr != nil {
		t.Errorf("after the reread ended, the last read failed: %v", n.metaErr)
	}
}

// A read that began under the app's old name and lands after the reload's read is dropped,
// so ovenlight.json keeps the new name.
func TestAnOlderManifestReadDoesNotReplaceANewerOne(t *testing.T) {
	var pages atomic.Int32
	entered, release := make(chan struct{}), make(chan struct{})
	app := appServer(t, func(w http.ResponseWriter, r *http.Request) {
		if pages.Add(1) == 1 {
			close(entered)
			<-release
		}
		fmt.Fprint(w, `<title>Coach</title>`)
	})
	t.Cleanup(func() {
		select {
		case <-release:
		default:
			close(release)
		}
	})
	app.Name = "Old Name"
	n := nodeIn(t, app, devOptions{})
	t.Cleanup(n.cancel)
	oldDone := make(chan struct{})
	go func() {
		n.refreshMeta()
		close(oldDone)
	}()
	<-entered
	// The rename, as setApp makes it, with the reload's read run here so the test knows
	// when it lands.
	n.mu.Lock()
	n.app.Name = "New Name"
	n.mu.Unlock()
	n.refreshMeta()
	if got := n.lastManifest().Name; got != "New Name" {
		t.Fatalf("after the reload's read, ovenlight.json names %q", got)
	}
	close(release)
	<-oldDone
	if got := n.siteManifest().Name; got != "New Name" {
		t.Errorf("after the older read landed, ovenlight.json names %q, want %q", got, "New Name")
	}
}

// A page load asks whether it's the GET share target of what the connector last read, and
// never waits on a reread of the app's page.
func TestIsGETShareReadsTheLastManifest(t *testing.T) {
	var pages atomic.Int32
	app := appServer(t, func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/" {
			pages.Add(1)
		}
		http.Error(w, "sign in", http.StatusUnauthorized)
	})
	n := nodeIn(t, app, devOptions{})
	t.Cleanup(n.cancel)
	n.refreshMeta()
	n.isGETShare(&url.URL{Path: "/notes", RawQuery: "x=1"})
	if got := pages.Load(); got != 1 {
		t.Errorf("the app's page was read %d times, want 1", got)
	}
}

// After a read that failed before reaching the manifest's share target, ovenlight.json
// leaves shareTarget out, so a phone keeps the one it saved. A manifest with none says null.
func TestAFailedReadLeavesTheShareTargetOut(t *testing.T) {
	for _, tc := range []struct {
		name, page, manifest string
		code                 int
		has                  bool
	}{
		{"page fails", "", "", http.StatusServiceUnavailable, false},
		{"manifest fails", `<link rel="manifest" href="/m.json">`, "", http.StatusServiceUnavailable, false},
		{"manifest has none", `<link rel="manifest" href="/m.json">`, `{"theme_color": "#fff"}`, http.StatusOK, true},
	} {
		app := appServer(t, func(w http.ResponseWriter, r *http.Request) {
			if (r.URL.Path == "/" && tc.page == "") || (r.URL.Path != "/" && tc.manifest == "") {
				http.Error(w, "starting", tc.code)
			} else if r.URL.Path == "/" {
				fmt.Fprint(w, tc.page)
			} else {
				fmt.Fprint(w, tc.manifest)
			}
		})
		n := nodeIn(t, app, devOptions{})
		t.Cleanup(n.cancel)
		n.refreshMeta()
		data, err := json.Marshal(n.lastManifest())
		if err != nil {
			t.Fatal(err)
		}
		var answer map[string]json.RawMessage
		json.Unmarshal(data, &answer)
		if target, has := answer["shareTarget"]; has != tc.has || (has && string(target) != "null") {
			t.Errorf("%s: ovenlight.json is %s", tc.name, data)
		}
	}
}

func TestBindAddressParsing(t *testing.T) {
	found := parseListeners("p98494\ncnode\nf12\nn127.0.0.1:4317\nf13\nn[::1]:4317\np98495\ncnode\nf12\nn127.0.0.1:4317\n")
	if !reflect.DeepEqual(found, []listener{{98494, "node", "127.0.0.1:4317"}, {98494, "node", "[::1]:4317"}, {98495, "node", "127.0.0.1:4317"}}) {
		t.Fatalf("listeners = %v", found)
	}
	if addrs, exposed := bindAddrs(found); !reflect.DeepEqual(addrs, []string{"127.0.0.1:4317", "[::1]:4317"}) || exposed != nil {
		t.Errorf("loopback only: %v, exposed %v", addrs, exposed)
	}
	cases := map[string][]string{
		"p1\nf3\nn*:4317\n":                  {"*:4317"},
		"p1\nf3\nn0.0.0.0:4317\n":            {"0.0.0.0:4317"},
		"p1\nf3\nn[::]:4317\n":               {"[::]:4317"},
		"p1\nf3\nn192.168.1.20:4317\n":       {"192.168.1.20:4317"},
		"p1\nf3\nn127.0.0.1:4317\nn*:4317\n": {"*:4317"},
	}
	for in, want := range cases {
		if _, exposed := bindAddrs(parseListeners(in)); !reflect.DeepEqual(exposed, want) {
			t.Errorf("%q: exposed %v", in, exposed)
		}
	}
	addrs := func(ls []listener) []string { a, _ := bindAddrs(ls); return a }
	// The app is what a connection to 127.0.0.1 reaches: not AirPlay Receiver on every
	// address beside it, unless nothing listens on 127.0.0.1 (no such pids run here).
	const app, airplay = "p999999991\ncPython\nf3\nn127.0.0.1:5000\n", "p999999992\ncControlCenter\nf9\nn*:5000\nf10\nn*:5000\n"
	own, others := appListeners(parseListeners(app + airplay))
	if !reflect.DeepEqual(addrs(own), []string{"127.0.0.1:5000"}) || len(others) != 1 || others[0].name != "ControlCenter" {
		t.Errorf("beside AirPlay: own %v, others %v", own, others)
	}
	if own, others := appListeners(parseListeners(airplay)); own != nil || len(others) != 1 {
		t.Errorf("AirPlay alone: own %v, others %v", own, others)
	}
	// AirPlay Receiver in a process of its own, as on macOS 27.3.
	if own, others := appListeners(parseListeners("p999999992\ncAirPlay Receiver\nf8\nn*:5000\n")); own != nil || len(others) != 1 {
		t.Errorf("AirPlay alone, in its own process: own %v, others %v", own, others)
	}
	// Another program on every address with nothing on 127.0.0.1 is what a connection reaches.
	const other = "p999999993\ncnode\nf3\nn*:5000\n"
	if own, others := appListeners(parseListeners(other + airplay)); !reflect.DeepEqual(addrs(own), []string{"*:5000"}) || len(others) != 1 || others[0].name != "ControlCenter" {
		t.Errorf("beside AirPlay on every address: own %v, others %v", own, others)
	}
}

func TestLingerCheck(t *testing.T) {
	if c := lingerCheck("yes\n", "alex"); c.Status != statusOK {
		t.Errorf("linger on: %+v", c)
	}
	c := lingerCheck("no\n", "alex")
	if c.Status != statusWarn || c.Actor != actorPerson || !strings.Contains(c.Fix, "sudo loginctl enable-linger alex") {
		t.Errorf("linger off: %+v", c)
	}
}

func TestSleepCheck(t *testing.T) {
	pmset := func(sleep string) string {
		return "System-wide power settings:\nCurrently in use:\n standby              1\n Sleep On Power Button 1\n disksleep            10\n" +
			" sleep                " + sleep + "\n ttyskeepawake        1\n displaysleep         10\n"
	}
	for out, want := range map[string]struct{ status, message string }{
		pmset("0"): {statusOK, "doesn't sleep on its own"},
		pmset("0 (sleep prevented by caffeinate, caffeinate)"): {statusOK, "doesn't sleep on its own"},
		pmset("1 (sleep prevented by caffeinate, sharingd)"):   {statusWarn, "sleeps after 1 minute idle once nothing holds it off (sleep prevented by caffeinate, sharingd)"},
		pmset("10"): {statusWarn, "sleeps after 10 minutes idle"},
		pmset("60"): {statusWarn, "sleeps after 1 hour idle"},
		"Currently in use:\n displaysleep         10\n": {statusWarn, "couldn't find the sleep setting"},
	} {
		c := sleepCheck(out, "Now drawing from 'AC Power'\n")
		wantFix := strings.Contains(want.message, "sleeps after")
		if c.Status != want.status || !strings.Contains(c.Message, want.message) || strings.Contains(c.Message, "lid") || strings.Contains(c.Fix, "sudo pmset -c sleep 0") != wantFix {
			t.Errorf("%q: %+v", out, c)
		}
	}

	// With sleep disabled outright, a desktop never sleeps, whatever the idle timer says.
	if c := sleepCheck(pmset("10")+" SleepDisabled\t\t1\n", "Now drawing from 'AC Power'\n"); c.Status != statusOK || c.Message != "sleep is turned off, so the Mac never sleeps" {
		t.Errorf("desktop with sleep disabled: %+v", c)
	}

	// A laptop that doesn't sleep on its own still sleeps when its lid closes.
	const battery = "Now drawing from 'AC Power'\n -InternalBattery-0 (id=4653155)\t100%; charged; 0:00 remaining present: true\n"
	for out, want := range map[string]struct{ status, message string }{
		pmset("0"):                            {statusOK, "the Mac doesn't sleep on its own, but closing its lid puts it to sleep"},
		pmset("0") + " SleepDisabled\t\t1\n":  {statusOK, "sleep is turned off, so the Mac never sleeps, even with its lid closed"},
		pmset("10") + " SleepDisabled\t\t1\n": {statusOK, "sleep is turned off, so the Mac never sleeps, even with its lid closed"},
		pmset("10") + " SleepDisabled\t\t0\n": {statusWarn, "the Mac sleeps after 10 minutes idle, and your apps are offline while it does"},
		pmset("10"):                           {statusWarn, "the Mac sleeps after 10 minutes idle, and your apps are offline while it does"},
	} {
		if c := sleepCheck(out, battery); c.Status != want.status || c.Message != want.message {
			t.Errorf("laptop %q: %+v", out, c)
		}
	}
}

func TestWindowsSleepCheck(t *testing.T) {
	// powercfg's output on an English Windows 11 (dimpc's, with the values changed), and
	// the same layout with labels in another language.
	powercfg := func(ac, dc string) string {
		return "Power Scheme GUID: 8c5e7fda-e8bf-4a96-9a85-a6e23a8c635c  (High performance)\r\n" +
			"  GUID Alias: SCHEME_MIN\r\n" +
			"  Subgroup GUID: 238c9fa8-0aad-41ed-83f4-97be242c8f20  (Sleep)\r\n" +
			"    GUID Alias: SUB_SLEEP\r\n" +
			"    Power Setting GUID: 29f6c1db-86da-48c5-9fdb-f2b67b1f44da  (Sleep after)\r\n" +
			"      GUID Alias: STANDBYIDLE\r\n" +
			"      Minimum Possible Setting: 0x00000000\r\n" +
			"      Maximum Possible Setting: 0xffffffff\r\n" +
			"      Possible Settings increment: 0x00000001\r\n" +
			"      Possible Settings units: Seconds\r\n" +
			"    Current AC Power Setting Index: " + ac + "\r\n" +
			"    Current DC Power Setting Index: " + dc + "\r\n\r\n"
	}
	const translated = "GUID des Energieschemas: 381b4222-f694-41f0-9685-ff5bb260df2e  (Ausbalanciert)\r\n" +
		"    GUID der Energieeinstellung: 29f6c1db-86da-48c5-9fdb-f2b67b1f44da  (Standbymodus nach)\r\n" +
		"      Minimal: 0x00000000\r\n" +
		"      Maximal: 0xffffffff\r\n" +
		"      Schritt: 0x00000001\r\n" +
		"      Einheit: Sekunden\r\n" +
		"    Netzbetrieb: 0x00000708\r\n" +
		"    Akkubetrieb: 0x00000384\r\n"
	for out, want := range map[string]struct{ status, message string }{
		powercfg("0x00000000", "0x00000384"):             {statusOK, "the computer doesn't sleep on its own while plugged in"},
		powercfg("0x00002a30", "0x00000000"):             {statusWarn, "the computer sleeps after 3 hours idle, and your apps are offline while it does"},
		powercfg("0x0000012c", "0x00000000"):             {statusWarn, "the computer sleeps after 5 minutes idle, and your apps are offline while it does"},
		translated:                                       {statusWarn, "the computer sleeps after 30 minutes idle, and your apps are offline while it does"},
		"Invalid Parameters -- try \"/?\" for help.\r\n": {statusWarn, "couldn't find the sleep setting in powercfg's output"},
	} {
		c := windowsSleepCheck(out, "")
		wantFix := strings.Contains(want.message, "sleeps after")
		if c.Status != want.status || c.Message != want.message || strings.Contains(c.Fix, "powercfg /change standby-timeout-ac 0") != wantFix || (c.Actor == actorPerson) != wantFix {
			t.Errorf("%q: %+v", out, c)
		}
	}
	const sleepFix, hibernateFix = "powercfg /change standby-timeout-ac 0", "powercfg /change hibernate-timeout-ac 0"
	for _, tc := range []struct {
		standby, hibernate, message string
		fixes                       []string
	}{
		{"0x00000000", "0x00002a30", "the computer hibernates after 3 hours idle, and your apps are offline while it does", []string{hibernateFix}},
		{"0x00000708", "0x0000012c", "the computer hibernates after 5 minutes idle, and your apps are offline while it does", []string{sleepFix, hibernateFix}},
		{"0x00000708", "0x00002a30", "the computer sleeps after 30 minutes idle, and your apps are offline while it does", []string{sleepFix, hibernateFix}},
		{"0x00000000", "0x00000000", "the computer doesn't sleep on its own while plugged in", nil},
	} {
		c := windowsSleepCheck(powercfg(tc.standby, "0x00000000"), powercfg(tc.hibernate, "0x00000000"))
		if c.Message != tc.message || (c.Status == statusWarn) != (tc.fixes != nil) || (c.Actor == actorPerson) != (tc.fixes != nil) {
			t.Errorf("sleep %s, hibernate %s: %+v", tc.standby, tc.hibernate, c)
		}
		for _, fix := range []string{sleepFix, hibernateFix} {
			if strings.Contains(c.Fix, fix) != slices.Contains(tc.fixes, fix) {
				t.Errorf("sleep %s, hibernate %s: %q", tc.standby, tc.hibernate, c.Fix)
			}
		}
	}
}

func TestConfigRoundTrip(t *testing.T) {
	path := filepath.Join(t.TempDir(), "nested", "config.json")
	cfg, err := LoadConfig(path)
	if err != nil || len(cfg.Apps) != 0 {
		t.Fatalf("missing config: %v %v", cfg, err)
	}
	cfg.Upsert(App{Name: "Interview Coach", Slug: "interview-coach", Port: 4317})
	cfg.Upsert(App{Name: "Notes", Slug: "notes", Port: 5000})
	if replaced := cfg.Upsert(App{Name: "Interview Coach", Slug: "interview-coach", Port: 4318}); !replaced {
		t.Error("upsert of an existing slug should replace it")
	}
	if err := cfg.Save(path); err != nil {
		t.Fatal(err)
	}
	loaded, err := LoadConfig(path)
	if err != nil {
		t.Fatal(err)
	}
	want := []App{{Name: "Interview Coach", Slug: "interview-coach", Port: 4318}, {Name: "Notes", Slug: "notes", Port: 5000}}
	if !reflect.DeepEqual(loaded.Apps, want) {
		t.Fatalf("apps = %v", loaded.Apps)
	}
	if !loaded.Remove("notes") || loaded.Remove("notes") {
		t.Error("remove should succeed once")
	}
}

// A config 1.1.2 served with a slug twice still loads, keeping the last, which 1.1.2
// served, and which every write then changes or removes, so its next save drops the
// other.
func TestConfigKeepsTheLastOfASlugTwice(t *testing.T) {
	path := filepath.Join(t.TempDir(), "config.json")
	if err := os.WriteFile(path, []byte(`{"apps": [{"name": "A", "slug": "x", "port": 3000}, {"name": "B", "slug": "x", "port": 4000}, {"name": "C", "slug": "y", "port": 5000}]}`), 0o600); err != nil {
		t.Fatal(err)
	}
	cfg, err := LoadConfig(path)
	if err != nil || len(cfg.Apps) != 2 || cfg.Apps[0].Name != "B" || cfg.Apps[0].Port != 4000 || cfg.Apps[1].Name != "C" {
		t.Fatalf("loaded %+v, %v", cfg, err)
	}
}

// A name 1.1.2 saved still loads: the name rules apply where a name is written, so an
// update never takes a published app offline over its name.
func TestOlderNamesStillLoad(t *testing.T) {
	path := filepath.Join(t.TempDir(), "config.json")
	apps := []App{{Name: "Tab\there", Slug: "tab", Port: 4317}, {Name: strings.Repeat("é", 101), Slug: "long", Port: 4318}}
	if err := (&Config{Apps: apps}).Save(path); err != nil {
		t.Fatal(err)
	}
	if cfg, err := LoadConfig(path); err != nil || !reflect.DeepEqual(cfg.Apps, apps) {
		t.Errorf("loaded: %+v, %v", cfg, err)
	}
	// Changing something else keeps the name, and only a new name has to follow the rules.
	p := &paths{config: path, state: filepath.Join(filepath.Dir(path), "state")}
	moved := apps[1]
	moved.Port = 4319
	if _, err := publishApp(p, moved, nil, nil, false, plain, nil); err != nil {
		t.Errorf("a new port under the old name: %v", err)
	}
	moved.Name = strings.Repeat("ê", 101)
	if _, err := publishApp(p, moved, nil, nil, false, plain, nil); err == nil || !strings.Contains(err.Error(), "longer than 100") {
		t.Errorf("a new long name: %v", err)
	}
}

// The apps' commands and Keep Warm settings live beside the config, readable only by the
// owner, so a connector that rewrites the config without knowing them, as an older one
// rolled back to does, keeps them.
func TestCommandsLiveBesideTheConfig(t *testing.T) {
	dir := t.TempDir()
	path := filepath.Join(dir, "config.json")
	coach := App{Name: "Coach", Slug: "coach", Port: 4317, Run: "npm start", Dir: dir, KeepWarm: keepWarmEveryone}
	notes := App{Name: "Notes", Slug: "notes", Port: 4400}
	if err := (&Config{Apps: []App{coach, notes}}).Save(path); err != nil {
		t.Fatal(err)
	}
	if data, _ := os.ReadFile(path); strings.Contains(string(data), "npm start") || strings.Contains(string(data), `"dir"`) || strings.Contains(string(data), "keepWarm") {
		t.Errorf("the config holds the command or the Keep Warm setting:\n%s", data)
	}
	for _, file := range []string{"commands.json", "keep-warm.json"} {
		if err := jsonfile.CheckPrivate(filepath.Join(dir, file)); err != nil {
			t.Fatalf("%s: %v", file, err)
		}
	}
	// An older connector rewrites the config with only the fields it knows.
	var old struct {
		Apps []struct {
			Name string `json:"name"`
			Slug string `json:"slug"`
			Port int    `json:"port"`
		} `json:"apps"`
	}
	data, _ := os.ReadFile(path)
	json.Unmarshal(data, &old)
	data, _ = json.Marshal(old)
	os.WriteFile(path, data, 0o600)
	if cfg, err := LoadConfig(path); err != nil || !reflect.DeepEqual(cfg.Apps, []App{coach, notes}) {
		t.Errorf("loaded: %+v, %v", cfg, err)
	}
	// With no setting left, the file goes.
	coach.KeepWarm = ""
	if err := (&Config{Apps: []App{coach, notes}}).Save(path); err != nil || exists(filepath.Join(dir, "keep-warm.json")) {
		t.Errorf("keep-warm.json with no setting: %v", err)
	}
	// A damaged commands file stops the load, which would stop every app's command without
	// it. A folder from another system stops only its own app's (see noFolder).
	os.WriteFile(commandsPath(path), []byte(`{"coach": `), 0o600)
	if _, err := LoadConfig(path); err == nil || !strings.HasPrefix(err.Error(), commandsPath(path)+": ") || !strings.HasSuffix(err.Error(), ": fix the file or put back a copy") {
		t.Errorf("a damaged commands file: %v", err)
	}
	os.WriteFile(commandsPath(path), []byte(`{"coach": {"run": "npm start", "dir": "rel"}}`), 0o600)
	if cfg, err := LoadConfig(path); err != nil || len(cfg.Apps) != 2 || cfg.Apps[0].Dir != "rel" {
		t.Errorf("a folder from another system: %+v, %v", cfg, err)
	}
	// Another config gets its own.
	if got := commandsPath(filepath.Join("x", "test.json")); got != filepath.Join("x", "test.commands.json") {
		t.Errorf("commandsPath = %s", got)
	}
}

// A save that fails partway, as on a full disk, loads as the old config or the new one,
// never a mix: an unpublish that fails keeps the app's command and Keep Warm setting, and
// a publish that fails doesn't half-apply a changed command.
func TestFailedSaveLoadsAsBeforeOrAfter(t *testing.T) {
	dir := t.TempDir()
	path := filepath.Join(dir, "config.json")
	coach := App{Name: "Coach", Slug: "coach", Port: 4317, Run: "npm start", Dir: dir, KeepWarm: keepWarmEveryone}
	notes := App{Name: "Notes", Slug: "notes", Port: 4400, Run: "make serve", Dir: dir}
	saved := []App{coach, notes}
	newRun, keepWarmOwn := coach, coach
	newRun.Run, newRun.Dir = "npm run serve", t.TempDir()
	keepWarmOwn.KeepWarm = keepWarmOwner
	diary := App{Name: "Diary", Slug: "diary", Port: 4500, Run: "go run .", Dir: dir, KeepWarm: keepWarmOff}
	t.Cleanup(func() { saveFile = jsonfile.Save })
	for name, apps := range map[string][]App{
		"unpublish":             {notes},
		"unpublish every app":   {},
		"publish":               {coach, notes, diary},
		"change a command":      {newRun, notes},
		"change Keep Warm":      {keepWarmOwn, notes},
		"unpublish and publish": {notes, diary},
	} {
		for _, failed := range []string{path, commandsPath(path), keepWarmPath(path)} {
			saveFile = jsonfile.Save
			if err := (&Config{Apps: slices.Clone(saved)}).Save(path); err != nil {
				t.Fatal(err)
			}
			saveFile = func(p string, v any) error {
				if p == failed {
					return errors.New("no space left on device")
				}
				return jsonfile.Save(p, v)
			}
			err := (&Config{Apps: slices.Clone(apps)}).Save(path)
			cfg, lerr := LoadConfig(path)
			if lerr != nil {
				t.Fatalf("%s, failing %s: %v", name, filepath.Base(failed), lerr)
			}
			switch {
			case err == nil && !slices.Equal(cfg.Apps, apps):
				t.Errorf("%s, failing %s: saved, but loaded %+v", name, filepath.Base(failed), cfg.Apps)
			case !slices.Equal(cfg.Apps, saved) && !slices.Equal(cfg.Apps, apps):
				t.Errorf("%s, failing %s (%v): loaded %+v, neither the old config nor the new one", name, filepath.Base(failed), err, cfg.Apps)
			}
		}
	}
}

// An entry a save left behind when it failed at config.json goes with the next save, even
// one that fails at its last write, so it can't attach itself to the app listed then.
func TestFailedSaveLeavesNoOrphanForTheNext(t *testing.T) {
	dir := t.TempDir()
	path := filepath.Join(dir, "config.json")
	t.Cleanup(func() { saveFile = jsonfile.Save })
	failing := func(failed string) {
		saveFile = func(p string, v any) error {
			if p == failed {
				return errors.New("no space left on device")
			}
			return jsonfile.Save(p, v)
		}
	}
	// notes keeps both files beside the config, so each is written, not removed.
	notes := App{Name: "Notes", Slug: "notes", Port: 4400, Run: "make serve", Dir: dir, KeepWarm: keepWarmOwner}
	diary := App{Name: "Diary", Slug: "diary", Port: 4500, Run: "go run .", Dir: dir, KeepWarm: keepWarmEveryone}
	bare := App{Name: "Diary", Slug: "diary", Port: 4500}
	for _, last := range []string{commandsPath(path), keepWarmPath(path)} {
		saveFile = jsonfile.Save
		if err := (&Config{Apps: []App{notes}}).Save(path); err != nil {
			t.Fatal(err)
		}
		failing(path) // publishing diary with a command and Keep Warm fails at config.json
		if err := (&Config{Apps: []App{notes, diary}}).Save(path); err == nil {
			t.Fatal("the failing save went through")
		}
		failing(last) // publishing it with neither fails writing a file beside the config
		(&Config{Apps: []App{notes, bare}}).Save(path)
		saveFile = jsonfile.Save
		cfg, err := LoadConfig(path)
		if err != nil {
			t.Fatal(err)
		}
		if want := []App{notes, bare}; !slices.Equal(cfg.Apps, want) && !slices.Equal(cfg.Apps, []App{notes}) {
			t.Errorf("failing %s: loaded %+v, neither the old config nor the new one", filepath.Base(last), cfg.Apps)
		}
	}
}

// A Keep Warm setting belongs to the app it was set for: after a rollback to a connector
// without Keep Warm, another app can be published under the same slug, and the returning
// release must not apply the old app's setting to it.
func TestKeepWarmSettingStaysWithItsApp(t *testing.T) {
	dir := t.TempDir()
	path := filepath.Join(dir, "config.json")
	var logs strings.Builder
	log.SetOutput(&logs)
	t.Cleanup(func() { log.SetOutput(os.Stderr) })
	coach := App{Name: "Coach", Slug: "coach", Port: 4317, KeepWarm: keepWarmEveryone}
	if err := (&Config{Apps: []App{coach}}).Save(path); err != nil {
		t.Fatal(err)
	}
	if cfg, err := LoadConfig(path); err != nil || cfg.Apps[0].KeepWarm != keepWarmEveryone || logs.Len() > 0 {
		t.Fatalf("the same app: %+v, %v, %q", cfg, err, logs.String())
	}
	for name, other := range map[string]App{
		"another name": {Name: "Notes", Slug: "coach", Port: 4317},
		"another port": {Name: "Coach", Slug: "coach", Port: 4318},
	} {
		logs.Reset()
		data, _ := json.Marshal(Config{Apps: []App{other}})
		os.WriteFile(path, data, 0o600)
		cfg, err := LoadConfig(path)
		if err != nil || cfg.Apps[0].KeepWarm != "" || !strings.Contains(logs.String(), "ignoring the Keep Warm setting") {
			t.Errorf("%s: %+v, %v, %q", name, cfg, err, logs.String())
			continue
		}
		if err := cfg.Save(path); err != nil || exists(keepWarmPath(path)) {
			t.Errorf("%s: the stale setting survived a save: %v", name, err)
		}
		(&Config{Apps: []App{coach}}).Save(path)
	}
	// An off stays with whatever app takes the slug: it never keeps more.
	coachOff := coach
	coachOff.KeepWarm = keepWarmOff
	(&Config{Apps: []App{coachOff}}).Save(path)
	logs.Reset()
	data, _ := json.Marshal(Config{Apps: []App{{Name: "Notes", Slug: "coach", Port: 4318}}})
	os.WriteFile(path, data, 0o600)
	if cfg, err := LoadConfig(path); err != nil || cfg.Apps[0].KeepWarm != keepWarmOff || logs.Len() > 0 {
		t.Errorf("an off: %+v, %v, %q", cfg, err, logs.String())
	}
	(&Config{Apps: []App{coach}}).Save(path)
	// The file as the release candidates wrote it holds no settings, and doesn't stop the
	// connector.
	logs.Reset()
	os.WriteFile(keepWarmPath(path), []byte(`{"coach": "everyone"}`), 0o600)
	if cfg, err := LoadConfig(path); err != nil || cfg.Apps[0].KeepWarm != "" || !strings.Contains(logs.String(), "ignoring the Keep Warm setting") {
		t.Errorf("the old shape: %+v, %v, %q", cfg, err, logs.String())
	}
	// A hand-edited value that isn't a setting doesn't stop every app, and keeps no copy,
	// whatever app it was set for.
	for _, entry := range []string{`{"keepWarm": "Off", "name": "Coach", "port": 4317}`, `{"keepWarm": "everyone!", "name": "Notes", "port": 1}`} {
		logs.Reset()
		os.WriteFile(keepWarmPath(path), []byte(`{"coach": `+entry+`}`), 0o600)
		if cfg, err := LoadConfig(path); err != nil || cfg.Apps[0].KeepWarm != keepWarmOff || !strings.Contains(logs.String(), "so Keep Warm is off for coach until publish --keep-warm sets it") {
			t.Errorf("%s: %+v, %v, %q", entry, cfg, err, logs.String())
		}
	}
}

// The Keep Warm limit is kept beside the setting. Unlike the setting, it stays for another
// app at the slug, as an off does, since it never keeps more. A hand-edited one that isn't
// 2 to 30 days turns Keep Warm off for that app.
func TestKeepWarmDaysStaysWithItsApp(t *testing.T) {
	dir := t.TempDir()
	path := filepath.Join(dir, "config.json")
	var logs strings.Builder
	log.SetOutput(&logs)
	t.Cleanup(func() { log.SetOutput(os.Stderr) })
	coach := App{Name: "Coach", Slug: "coach", Port: 4317, KeepWarm: keepWarmEveryone, KeepWarmDays: 7}
	if err := (&Config{Apps: []App{coach}}).Save(path); err != nil {
		t.Fatal(err)
	}
	if data, _ := os.ReadFile(keepWarmPath(path)); !strings.Contains(string(data), `"days": 7`) {
		t.Errorf("the file: %s", data)
	}
	if cfg, err := LoadConfig(path); err != nil || cfg.Apps[0].KeepWarmDays != 7 || cfg.Apps[0].KeepWarm != keepWarmEveryone || logs.Len() > 0 {
		t.Fatalf("the same app: %+v, %v, %q", cfg, err, logs.String())
	}
	for name, other := range map[string]App{
		"another name": {Name: "Notes", Slug: "coach", Port: 4317},
		"another port": {Name: "Coach", Slug: "coach", Port: 4318},
	} {
		logs.Reset()
		data, _ := json.Marshal(Config{Apps: []App{other}})
		os.WriteFile(path, data, 0o600)
		if cfg, err := LoadConfig(path); err != nil || cfg.Apps[0].KeepWarmDays != 7 || cfg.Apps[0].KeepWarm != "" || !strings.Contains(logs.String(), "ignoring the Keep Warm setting, which was set for an app with another name or port") {
			t.Errorf("%s: %+v, %v, %q", name, cfg, err, logs.String())
		}
		(&Config{Apps: []App{coach}}).Save(path)
	}
	// A limit alone stays for another app with nothing ignored.
	logs.Reset()
	notes, _ := json.Marshal(Config{Apps: []App{{Name: "Notes", Slug: "coach", Port: 4317}}})
	os.WriteFile(path, notes, 0o600)
	os.WriteFile(keepWarmPath(path), []byte(`{"coach": {"days": 7, "name": "Coach", "port": 4317}}`), 0o600)
	if cfg, err := LoadConfig(path); err != nil || cfg.Apps[0].KeepWarmDays != 7 || cfg.Apps[0].KeepWarm != "" || logs.Len() > 0 {
		t.Errorf("a limit alone: %+v, %v, %q", cfg, err, logs.String())
	}
	(&Config{Apps: []App{coach}}).Save(path)
	for _, days := range []string{"1", "31", "-7"} {
		for _, setting := range []string{"", keepWarmEveryone} {
			logs.Reset()
			os.WriteFile(keepWarmPath(path), []byte(`{"coach": {"keepWarm": "`+setting+`", "days": `+days+`, "name": "Coach", "port": 4317}}`), 0o600)
			want := "coach: ignoring the Keep Warm limit of " + days + " days, which isn't 2 to 30, so Keep Warm is off for coach until publish --keep-warm sets it"
			if cfg, err := LoadConfig(path); err != nil || cfg.Apps[0].KeepWarm != keepWarmOff || !strings.Contains(logs.String(), want) {
				t.Errorf("%s days, %q: %+v, %v, %q", days, setting, cfg, err, logs.String())
			}
		}
	}
	// A bad setting is named first, as it was before limits.
	logs.Reset()
	os.WriteFile(keepWarmPath(path), []byte(`{"coach": {"keepWarm": "Off", "days": 1, "name": "Coach", "port": 4317}}`), 0o600)
	if cfg, err := LoadConfig(path); err != nil || cfg.Apps[0].KeepWarm != keepWarmOff || !strings.Contains(logs.String(), `ignoring the Keep Warm setting "Off"`) {
		t.Errorf("both bad: %+v, %v, %q", cfg, err, logs.String())
	}
	for days, ok := range map[int]bool{0: true, 1: false, 2: true, 30: true, 31: false, -1: false} {
		err := App{Name: "Coach", Slug: "coach", Port: 4317, KeepWarmDays: days}.Validate()
		if ok != (err == nil) || !ok && err.Error() != fmt.Sprintf("--keep-warm-days is 2 to 30, not %d", days) {
			t.Errorf("%d days: %v", days, err)
		}
	}
}

// Slugify keeps a Latin letter's base when it drops its accent, and spells the letters
// NFKD leaves whole.
func TestSlugifyFoldsAccents(t *testing.T) {
	for in, want := range map[string]string{"Crème brûlée": "creme-brulee", "Zoë's App": "zoe-s-app",
		"Café": "cafe", "Straße": "strasse", "Ærø Ødegård": "aero-odegard", "Đakovo": "dakovo", "İzmir Kılıç": "izmir-kilic"} {
		if got := Slugify(in); got != want {
			t.Errorf("Slugify(%q) = %q, want %q", in, got, want)
		}
	}
}

func TestSlugAndValidation(t *testing.T) {
	for in, want := range map[string]string{"Interview Coach": "interview-coach", "  Zoë's  App!! ": "zoe-s-app", "API v2": "api-v2"} {
		if got := Slugify(in); got != want {
			t.Errorf("Slugify(%q) = %q, want %q", in, got, want)
		}
	}
	bad := []App{{Name: "X", Slug: "Bad_Slug", Port: 80}, {Name: "X", Slug: "-x", Port: 80}, {Name: "X", Slug: "x", Port: 0}, {Name: "", Slug: "x", Port: 80}}
	for _, app := range bad {
		if app.Validate() == nil {
			t.Errorf("%+v should be invalid", app)
		}
	}
	if err := (App{Name: "记账本", Port: 80}).Validate(); err == nil || err.Error() != `slug "" must be lowercase letters, digits and dashes (a DNS label, at most 63 characters): pass --slug <hostname> to choose one` {
		t.Errorf("an empty slug: %v", err)
	}
	// MCP's publish has no --slug flag, so its hint names the tool's own argument.
	p := &paths{config: filepath.Join(t.TempDir(), "config.json"), state: t.TempDir()}
	if _, err := callTool("publish", json.RawMessage(`{"name": "记账本", "port": 4317}`), p); err == nil ||
		err.Error() != `slug "" must be lowercase letters, digits and dashes (a DNS label, at most 63 characters): set slug to choose one` {
		t.Errorf("an empty slug through MCP: %v", err)
	}
	for _, name := range []string{"Recipes\x1b[2K", "Two\nlines", strings.Repeat("é", 101)} {
		if validName(name, "") == nil {
			t.Errorf("%q should be refused", name)
		}
	}
	if err := validName(strings.Repeat("é", 100), ""); err != nil {
		t.Error(err)
	}
}

func TestHumanDuration(t *testing.T) {
	for d, want := range map[time.Duration]string{
		inviteTTL: "7 days", reviewInviteTTL: "90 days", tagWait: "90 seconds",
		time.Hour: "1 hour", 10 * time.Minute: "10 minutes", 48 * time.Hour: "2 days",
	} {
		if got := humanDuration(d); got != want {
			t.Errorf("humanDuration(%v) = %q, want %q", d, got, want)
		}
	}
}

// The access log keeps the path only, never the query (it can carry OAuth codes), and
// bounded, so a refused device can't grow the log as fast as it sends.
func TestAccessLogKeepsABoundedPath(t *testing.T) {
	if got := logPath("/a\nb"); got != "/ab" {
		t.Errorf("control characters kept: %q", got)
	}
	long := "/" + strings.Repeat("é", 200)
	if got := logPath(long); len(got) > maxLogPath+3 || !utf8.ValidString(got) || !strings.HasSuffix(got, "...") {
		t.Errorf("long path logged as %d bytes: %q", len(got), got)
	}

	if got := logMethod("GET"); got != "GET" {
		t.Errorf("a known method changed: %q", got)
	}
	if got := logMethod(strings.Repeat("X", 60000)); got != strings.Repeat("X", 16)+"..." {
		t.Errorf("a long method logged as %d bytes", len(got))
	}

	d, _ := testDaemon(t)
	n := d.nodes["coach"]
	whoIsAs(n, kimDev) // a guest device that never claimed an invite
	var logs strings.Builder
	log.SetOutput(&logs)
	t.Cleanup(func() { log.SetOutput(os.Stderr) })
	rec := httptest.NewRecorder()
	n.ServeHTTP(rec, httptest.NewRequest("GET", "https://coach.tail1.ts.net/callback"+strings.Repeat("x", 5000)+"?code=SECRET", nil))
	if rec.Code != http.StatusForbidden {
		t.Fatalf("unclaimed device: %d", rec.Code)
	}
	if got := logs.String(); strings.Contains(got, "SECRET") || len(got) > 400 {
		t.Errorf("logged %d bytes: %s", len(got), got)
	}
}

// A screenshot is decoded whole before it is kept: a size that would decode to a huge
// image, or a valid header followed by anything else, is refused.
func TestValidateFeedbackDecodesTheWholeScreenshot(t *testing.T) {
	encode := func(w, h int) []byte {
		var buf bytes.Buffer
		if err := png.Encode(&buf, image.NewGray(image.Rect(0, 0, w, h))); err != nil {
			t.Fatal(err)
		}
		return buf.Bytes()
	}
	valid := encode(40, 30)
	cases := map[string][]byte{
		"too wide":                      encode(maxScreenshotSide+1, maxScreenshotSide/8+1),
		"too many pixels":               encode(4200, 4200),
		"over 32 times as tall as wide": encode(100, 3201),
		"header then junk":              append(slices.Clone(valid[:33]), bytes.Repeat([]byte{0xAB}, 4096)...),
		"trailing data":                 append(slices.Clone(valid), 0),
		"cut short":                     valid[:len(valid)-20],
	}
	for name, img := range cases {
		if _, _, err := validateFeedback(feedbackRequest{Screenshot: base64.StdEncoding.EncodeToString(img)}); err == nil {
			t.Errorf("%s: accepted", name)
		}
	}
	// A wide one lays out shorter than its column, whatever its shape.
	for name, img := range map[string][]byte{"valid": valid, "32 times as wide as tall": encode(maxScreenshotSide, maxScreenshotSide/32)} {
		if _, got, err := validateFeedback(feedbackRequest{Screenshot: base64.StdEncoding.EncodeToString(img)}); err != nil || !bytes.Equal(got, img) {
			t.Errorf("%s screenshot: %v", name, err)
		}
	}
}

// whoami to the owner, the admin API and the control socket say which connector build
// answers, whoami to a guest doesn't, and screenshots are never sniffed as anything but
// PNG.
func TestVersionAndScreenshotHeaders(t *testing.T) {
	if version() == "" {
		t.Fatal("no version")
	}
	d, _ := testDaemon(t)
	n := d.nodes["coach"]
	n.setOwner(d.cfg.Owner)
	whoIsAs(n, ownerID)
	rec := httptest.NewRecorder()
	n.ServeHTTP(rec, httptest.NewRequest("GET", "https://coach.tail1.ts.net"+whoamiPath, nil))
	if rec.Code != 200 || rec.Header().Get(versionHeader) != version() {
		t.Errorf("whoami: %d, version %q", rec.Code, rec.Header().Get(versionHeader))
	}
	d.sh.st.Guests = []Guest{{DeviceID: samDev.DeviceID, Person: "p-sam", Name: "Sam", App: "coach"}}
	whoIsAs(n, samDev)
	rec = httptest.NewRecorder()
	n.ServeHTTP(rec, httptest.NewRequest("GET", "https://coach.tail1.ts.net"+whoamiPath, nil))
	if rec.Code != 200 || !strings.Contains(rec.Body.String(), `"role":"guest"`) || rec.Header().Get(versionHeader) != "" {
		t.Errorf("guest whoami: %d %s, version %q", rec.Code, rec.Body, rec.Header().Get(versionHeader))
	}
	whoIsAs(n, ownerID)

	body, _ := json.Marshal(feedbackRequest{Note: "hi", Screenshot: pngBase64(t, 4, 4)})
	rec = httptest.NewRecorder()
	d.handleFeedback(rec, httptest.NewRequest("POST", feedbackPath, bytes.NewReader(body)), caller{Identity: ownerID, Role: RoleOwner}, d.cfg.Apps[0])
	var fb map[string]string
	json.NewDecoder(rec.Body).Decode(&fb)
	rec = httptest.NewRecorder()
	n.adminHandler().ServeHTTP(rec, httptest.NewRequest("GET", "https://coach.tail1.ts.net:8443/v1/feedback/"+fb["id"]+"/screenshot", nil))
	if rec.Code != 200 || rec.Header().Get("X-Content-Type-Options") != "nosniff" || rec.Header().Get(versionHeader) != version() {
		t.Errorf("screenshot: %d %v", rec.Code, rec.Header())
	}

	client, server := net.Pipe()
	defer client.Close()
	go d.handleControl(server)
	json.NewEncoder(client).Encode(controlRequest{Cmd: "status"})
	var reply controlReply
	if err := json.NewDecoder(client).Decode(&reply); err != nil || reply.Version != version() {
		t.Errorf("control reply: %+v %v", reply, err)
	}
}

// doctor calls the API with the stored credential, so an expired one fails, and warns
// about a node key that expires within a month.
func TestDoctorCredentialAndKeyExpiry(t *testing.T) {
	d, f := testDaemon(t)
	cfg := &Config{Owner: "alex@example.com", Apps: []App{{Name: "Coach", Slug: "coach", Port: 4317, Shareable: true}}}
	credential := func() Check {
		for _, c := range sharingChecks(cfg, d.configPath, d.stateDir, nil, time.Time{}, testFence().invitee) {
			if c.ID == "sharing-credential" {
				return c
			}
		}
		t.Fatal("no credential check")
		return Check{}
	}
	if c := credential(); c.Status != statusOK {
		t.Errorf("working credential: %+v", c)
	}
	f.Mu.Lock()
	f.Token = "tskey-api-rotated" // the stored one no longer works
	f.Mu.Unlock()
	if c := credential(); c.Status != statusFail {
		t.Errorf("expired credential: %+v", c)
	}

	// Only a refusal is the credential's fault. Any other failure says nothing of it, so it
	// is a warning and asks for no new one.
	for status, refused := range map[int]bool{401: true, 403: true, 404: false, 429: false, 500: false, 0: false} {
		srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) { http.Error(w, "{}", status) }))
		if status == 0 { // nothing answers
			srv.Close()
		}
		if err := tsapi.SaveCredentials(credentialsPath(d.configPath), tsapi.Credentials{Type: tsapi.TypeToken, Token: "tskey-api-k-fine", BaseURL: srv.URL}); err != nil {
			t.Fatal(err)
		}
		c := credential()
		srv.Close()
		if (c.Status == statusFail) != refused || (c.Status == statusWarn) == refused || strings.Contains(c.Message+c.Fix, "new API access token") != refused || strings.Contains(c.Message, "doesn't work") != refused {
			t.Errorf("an answer of %d: %+v", status, c)
		}
	}

	soon, later := time.Now().Add(10*24*time.Hour), time.Now().Add(60*24*time.Hour)
	for expiry, warn := range map[*time.Time]bool{&soon: true, &later: false, nil: false} {
		reply := &controlReply{Apps: []NodeStatus{{appInfo: cfg.Apps[0].view(), State: "serving", KeyExpiry: expiry}}}
		got := slices.ContainsFunc(nodeChecks(cfg.Apps[0], reply, &paths{}, plain), func(c Check) bool { return c.ID == "key-expiry" && c.Status == statusWarn })
		if got != warn {
			t.Errorf("key expiring %v: warned %v", expiry, got)
		}
	}
}

// A node of the owner's that logged in through the browser gets its key expiry turned
// off once an API credential is stored; tagged nodes and other people's are left alone.
func TestKeyExpiryOffForBrowserLogins(t *testing.T) {
	d, _ := testDaemon(t)
	n := newNode(d, App{Name: "Notes", Slug: "notes", Port: 4400})
	expiry := time.Now().Add(90 * 24 * time.Hour)
	n.owner, n.keyExpiry = "Alex@example.com", &expiry
	if !n.wantsKeyExpiryOff() {
		t.Error("the owner's browser-logged-in node")
	}
	n.keyExpiry = nil
	if n.wantsKeyExpiryOff() {
		t.Error("a key that doesn't expire")
	}
	n.keyExpiry, n.owner = &expiry, "someone@example.com"
	if n.wantsKeyExpiryOff() {
		t.Error("someone else's node")
	}
	n.owner = "" // tagged
	if n.wantsKeyExpiryOff() {
		t.Error("a tagged node")
	}
	n.owner = "alex@example.com"
	os.Remove(credentialsPath(d.configPath))
	if n.wantsKeyExpiryOff() {
		t.Error("no API credential")
	}
}

// withoutTerminal gives the tests no terminal on standard input, as an agent's shell runs
// commands, also when the test binary runs from a console, which go test doesn't give it.
// Each TestMain calls it, and a test that wants input sets os.Stdin itself. Where the test
// can't open the null device, as an AppContainer child couldn't on CI's Windows Server
// runner, standard input is an empty pipe, no terminal either.
func withoutTerminal() {
	null, err := os.Open(os.DevNull)
	if err != nil {
		var w *os.File
		if null, w, err = os.Pipe(); err != nil {
			fmt.Fprintln(os.Stderr, "making an empty standard input:", err)
			os.Exit(1)
		}
		w.Close()
	}
	os.Stdin = null
}

// startStdin is the standard input the test binary started with, which withoutTerminal
// takes away from tests, for a helper process that runs until its parent closes it.
var startStdin = os.Stdin

// auth set refuses an OAuth client's secret, saying to use an API access token.
func TestAuthSetRefusesAnOAuthClient(t *testing.T) {
	dir := t.TempDir()
	config := filepath.Join(dir, "config.json")
	r, w, err := os.Pipe()
	if err != nil {
		t.Fatal(err)
	}
	w.WriteString("tskey-client-kClient1-SECRETPART\n") // gitleaks:allow (a made-up test value)
	w.Close()
	was := os.Stdin
	os.Stdin = r
	t.Cleanup(func() { os.Stdin = was; r.Close() })
	err = cmdAuth([]string{"set", "--config", config, "--state", filepath.Join(dir, "state")})
	if !errors.Is(err, tsapi.ErrOAuthClient) || strings.Contains(err.Error(), "SECRETPART") {
		t.Errorf("err = %v", err)
	}
	if _, err := os.Stat(credentialsPath(config)); !errors.Is(err, os.ErrNotExist) {
		t.Errorf("saved: %v", err)
	}
}

// An OAuth client an earlier connector stored is refused with the same sentence everywhere:
// doctor, with sharing set up or not, status, auth status and the key expiry an owner's
// browser-signed-in node tries to turn off. auth remove still deletes it.
func TestAnOAuthClientLeftStored(t *testing.T) {
	d, f := testDaemon(t)
	creds := credentialsPath(d.configPath)
	old := map[string]string{"type": "oauth", "clientId": "kClient1", "clientSecret": "tskey-client-kClient1-SECRETPART", "baseURL": f.URL()} // gitleaks:allow (a made-up test value)
	if err := jsonfile.Save(creds, old); err != nil {
		t.Fatal(err)
	}
	refused := func(what, got string) {
		t.Helper()
		if !strings.Contains(got, tsapi.ErrOAuthClient.Error()) || strings.Contains(got, "SECRETPART") {
			t.Errorf("%s: %s", what, got)
		}
	}

	for _, cfg := range []*Config{
		{Owner: "alex@example.com", Apps: []App{{Name: "Coach", Slug: "coach", Port: 4317, Shareable: true}}},
		{Apps: []App{{Name: "Notes", Slug: "notes", Port: 4400}}}, // stored only for key expiry
	} {
		checks := sharingChecks(cfg, d.configPath, d.stateDir, nil, time.Time{}, testFence().invitee)
		if i := slices.IndexFunc(checks, func(c Check) bool { return c.ID == "sharing-credential" && c.Status == statusFail }); i < 0 {
			t.Errorf("doctor with owner %q: no failed credential check in %+v", cfg.Owner, checks)
		} else {
			refused("doctor with owner "+cfg.Owner, checks[i].Message)
		}
	}

	state, err := os.MkdirTemp("", "ol") // no connector runs here
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { os.RemoveAll(state) })
	for _, args := range [][]string{nil, {"--json"}} {
		out, _, err := captureOutput(t, func() error { return cmdStatus(append([]string{"--config", d.configPath, "--state", state}, args...)) })
		refused(fmt.Sprintf("status %v (%v)", args, err), out)
	}

	n := newNode(d, App{Name: "Notes", Slug: "notes", Port: 4400})
	expiry := time.Now().Add(90 * 24 * time.Hour)
	n.owner, n.keyExpiry = "alex@example.com", &expiry
	var logged []string
	n.logf = func(format string, args ...any) { logged = append(logged, fmt.Sprintf(format, args...)) }
	if n.wantsKeyExpiryOff() {
		n.disableKeyExpiry()
	}
	refused("the node's log", strings.Join(logged, "\n"))

	err = cmdAuth([]string{"status", "--config", d.configPath})
	if err == nil || !strings.Contains(err.Error(), "can't be used") {
		t.Errorf("auth status: %v", err)
	} else {
		refused("auth status", err.Error())
	}
	if _, _, err := captureOutput(t, func() error { return cmdAuth([]string{"remove", "--config", d.configPath}) }); err != nil {
		t.Fatal(err)
	}
	if _, err := os.Stat(creds); !errors.Is(err, os.ErrNotExist) {
		t.Errorf("auth remove left it: %v", err)
	}
}

// Closing a node stops its call to turn off key expiry.
func TestKeyExpiryCallEndsWithTheNode(t *testing.T) {
	d, f := testDaemon(t)
	n := newNode(d, App{Name: "Notes", Slug: "notes", Port: 4400})
	n.close()
	if err := n.disableKeyExpiry(); !errors.Is(err, context.Canceled) || f.RequestCount("POST /api/v2/device/") != 0 {
		t.Errorf("err = %v, %d requests", err, f.RequestCount("POST /api/v2/device/"))
	}
}

// One daemon per state directory, whatever is left of a crashed one's socket.
func TestOneDaemonPerStateDir(t *testing.T) {
	dir := t.TempDir()
	lock, err := lockStateDir(dir)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := lockStateDir(dir); err == nil || !strings.Contains(err.Error(), "already running") {
		t.Errorf("second daemon: %v", err)
	}
	lock.Close()
	lock, err = lockStateDir(dir)
	if err != nil {
		t.Fatalf("after the first stopped: %v", err)
	}
	defer lock.Close()
	os.WriteFile(socketPath(dir), nil, 0o600) // a stale socket file
	ln, err := listenControl(socketPath(dir))
	if err != nil {
		t.Fatal(err)
	}
	ln.Close()
}

// A shareable app's login link would sign its node in untagged, so it is never shown;
// the fix is to make it shareable again.
func TestShareableNodeLoginIsRepublish(t *testing.T) {
	d, _ := testDaemon(t)
	n := d.nodes["coach"]
	n.backend, n.authURL = "NeedsLogin", "https://login.tailscale.com/a/x"
	st := n.status()
	if st.State != "needs-login" || st.LoginURL != "" {
		t.Errorf("shareable: %+v", st)
	}
	if checks := nodeChecks(n.App(), &controlReply{Apps: []NodeStatus{st}}, &paths{}, plain); checks[0].Fix != "ovenlight publish --slug coach --shareable" {
		t.Errorf("doctor fix: %q", checks[0].Fix)
	}
	n.app.Shareable = false
	if st := n.status(); st.LoginURL != n.authURL {
		t.Errorf("unshared app: %+v", st)
	}
}

// Ovenlight matches these words in the connector's answers (NodeManager.swift,
// Guests.swift and AdminAPI.swift): "not invited" ends a share or a join, "another
// device" and "another guest" say why a claim failed, "owner only" that the connector is
// someone else's. Builds after 2 read the codes instead. Change neither without the app.
func TestPhoneMatchesErrorText(t *testing.T) {
	d, f := testDaemon(t)
	n := d.nodes["coach"]
	n.setOwner(d.cfg.Owner)
	refused := func(who Identity, path, words, code string) {
		t.Helper()
		whoIsAs(n, who)
		rec := httptest.NewRecorder()
		n.ServeHTTP(rec, httptest.NewRequest("GET", "https://coach.tail1.ts.net"+path, nil))
		if rec.Code != http.StatusForbidden || !strings.Contains(rec.Body.String(), words) || rec.Header().Get(errorHeader) != code {
			t.Errorf("%s: %d %s, %s %q", path, rec.Code, rec.Body, errorHeader, rec.Header().Get(errorHeader))
		}
	}
	removed := time.Now()
	d.sh.st.Guests = []Guest{{DeviceID: kimDev.DeviceID, Person: "p-kim", Name: "Kim", App: "coach", RemovedAt: &removed}}
	for _, path := range []string{"/", whoamiPath} {
		refused(kimDev, path, "not invited", codeNotInvited)
		refused(Identity{Login: "lee@example.com", DeviceID: "nLee"}, path, "private to its owner", codeOwnerOnly)
	}

	// Another user's Ovenlight takes "owner only" as a connector set up for someone else.
	rec := httptest.NewRecorder()
	n.adminHandler().ServeHTTP(rec, httptest.NewRequest("GET", "https://coach.tail1.ts.net:8443/v1/apps", nil))
	var e errorView
	json.NewDecoder(rec.Body).Decode(&e)
	if rec.Code != http.StatusForbidden || !strings.Contains(e.Error, "owner only") || e.Code != codeOwnerOnly || rec.Header().Get(errorHeader) != codeOwnerOnly {
		t.Errorf("admin API for another user: %d %+v", rec.Code, e)
	}

	d.sh.st.Invites = []Invite{sentInvite("i1", "Sam", "coach", "key-sam"), sentInvite("i2", "Kim", "coach", "key-kim")}
	d.sh.st.Guests = []Guest{{DeviceID: "nKimOld", Person: "p-kim", Name: "Kim", App: "coach", RemovedAt: &t0}} // so Kim's invite stays Kim's
	for i := range d.sh.st.Invites {
		d.sh.st.Invites[i].Expires = time.Now().Add(time.Hour)
	}
	f.Keys = []tsapitest.FakeKey{{Key: tsapi.Key{ID: "ki1"}}} // Sam's key, which the claim deletes
	claimRefused := func(who Identity, key, words, code string) {
		t.Helper()
		if status, out := claim(t, d, who, key); status != http.StatusForbidden || !strings.Contains(out["error"], words) || out["code"] != code {
			t.Errorf("claim with %s: %d %v", key, status, out)
		}
	}
	claimRefused(Identity{Tagged: true, DeviceID: "nX"}, "key-sam", "not invited", codeNotInvited) // no guest tag
	if code, out := claim(t, d, samDev, "key-sam"); code != 200 {
		t.Fatalf("Sam's claim: %d %v", code, out)
	}
	waitFor(t, func() bool { d.sh.mu.Lock(); defer d.sh.mu.Unlock(); return d.sh.st.invite("i1").KeyID == "" }, "the spent key to be dropped")
	claimRefused(kimDev, "key-sam", "another device", codeUsedElsewhere)
	claimRefused(samDev, "key-kim", "another guest", codeOtherPerson)
}

// The admin API answers only the owner, at the node's own name, and takes a change only
// with X-Ovenlight-Request.
func TestAdminAPIGate(t *testing.T) {
	d, _ := testDaemon(t)
	n := d.nodes["coach"]
	n.setOwner(d.cfg.Owner)
	const self = "https://coach.tail1.ts.net:8443"
	cases := []struct {
		name, method, url string
		who               Identity
		header            bool // X-Ovenlight-Request: 1
		want              int
		code              string
	}{
		{"the owner", "GET", self + "/v1/guests", ownerID, false, http.StatusOK, ""},
		{"the owner's change", "DELETE", self + "/v1/invites/nope", ownerID, true, http.StatusNotFound, codeNotFound},
		{"another user", "GET", self + "/v1/guests", Identity{Login: "lee@example.com", DeviceID: "nLee"}, false, http.StatusForbidden, codeOwnerOnly},
		{"a guest device", "GET", self + "/v1/guests", samDev, false, http.StatusForbidden, codeOwnerOnly},
		{"another name for the node", "GET", "https://evil.example.com:8443/v1/guests", ownerID, false, http.StatusMisdirectedRequest, codeBadRequest},
		{"another user at another name", "GET", "https://evil.example.com:8443/v1/guests", Identity{Login: "lee@example.com", DeviceID: "nLee"}, false, http.StatusMisdirectedRequest, codeBadRequest},
		{"the node's address", "GET", "https://100.64.0.1:8443/v1/guests", ownerID, false, http.StatusMisdirectedRequest, codeBadRequest},
		{"POST without the header", "POST", self + "/v1/invites", ownerID, false, http.StatusForbidden, codeBadRequest},
		{"device approval is gone", "POST", self + "/v1/devices/nKim/approve", ownerID, true, http.StatusNotFound, codeNotFound},
		{"DELETE without the header", "DELETE", self + "/v1/invites/nope", ownerID, false, http.StatusForbidden, codeBadRequest},
		{"no such endpoint", "GET", self + "/v1/invites", ownerID, false, http.StatusNotFound, codeNotFound},
	}
	for _, c := range cases {
		whoIsAs(n, c.who)
		req := httptest.NewRequest(c.method, c.url, nil)
		if c.header {
			req.Header.Set(adminHeader, "1")
		}
		rec := httptest.NewRecorder()
		n.adminHandler().ServeHTTP(rec, req)
		var e errorView
		json.Unmarshal(rec.Body.Bytes(), &e)
		if rec.Code != c.want || e.Code != c.code || rec.Header().Get(errorHeader) != c.code || rec.Header().Get("X-Content-Type-Options") != "nosniff" {
			t.Errorf("%s: %d %s %v, want %d %q", c.name, rec.Code, rec.Body, rec.Header(), c.want, c.code)
		}
		// The admin API shares the apps' Host check, and its node is no app.
		if want := "Use this node's tailnet name."; c.want == http.StatusMisdirectedRequest && e.Error != want {
			t.Errorf("%s: %q, want %q", c.name, e.Error, want)
		}
	}
	// Another site's page is refused before the node asks who is calling, owner or not.
	for _, who := range []Identity{ownerID, {Login: "lee@example.com", DeviceID: "nLee"}} {
		whoIsAs(n, who)
		req := httptest.NewRequest("GET", self+"/v1/guests", nil)
		req.Header.Set("Sec-Fetch-Site", "cross-site")
		rec := httptest.NewRecorder()
		n.adminHandler().ServeHTTP(rec, req)
		if rec.Code != http.StatusForbidden || rec.Header().Get(errorHeader) != codeBadRequest {
			t.Errorf("%s from another site: %d %s", who.Login, rec.Code, rec.Body)
		}
	}
}

// The owner's admin answers name this computer by its code, never by the connector ID the
// code is made from; a refused caller, and an owner refused because the computer's apps
// are signed in to two accounts, learn nothing of it, nor does anyone when the ID isn't
// one a code is made from.
func TestAdminAnswersNameTheComputer(t *testing.T) {
	d, _ := testDaemon(t)
	n := d.nodes["coach"]
	n.setOwner(d.cfg.Owner)
	id := d.pilot.connectorID()
	code := computerCode(id)
	if code == "" {
		t.Fatal("the test connector's ID makes no code")
	}
	answer := func(who Identity) *httptest.ResponseRecorder {
		t.Helper()
		whoIsAs(n, who)
		rec := adminCall(n, "GET", "/v1/apps", "")
		if strings.Contains(fmt.Sprint(rec.Header())+rec.Body.String(), id) {
			t.Errorf("the connector ID is in the answer: %v", rec.Header())
		}
		return rec
	}
	if rec := answer(ownerID); rec.Code != http.StatusOK || rec.Header().Get(computerHeader) != code {
		t.Errorf("the owner: %d, %s %q", rec.Code, computerHeader, rec.Header().Get(computerHeader))
	}
	for _, who := range []Identity{{Login: "lee@example.com", DeviceID: "nLee"}, samDev} {
		if rec := answer(who); rec.Code != http.StatusForbidden || rec.Header().Values(computerHeader) != nil {
			t.Errorf("%s: %d, %v", who.Login, rec.Code, rec.Header())
		}
	}
	d.pilot.mu.Lock()
	d.pilot.st.Connector = "not-a-grant"
	d.pilot.mu.Unlock()
	if rec := answer(ownerID); rec.Code != http.StatusOK || rec.Header().Values(computerHeader) != nil {
		t.Errorf("an ID that makes no code: %d, %v", rec.Code, rec.Header())
	}

	// Two accounts' apps: the owner's phone is refused, with no code.
	d, _, _ = pilotDaemon(t)
	addApp(d, App{Name: "Notes", Slug: "notes", Port: 4400})
	d.mu.Lock()
	d.cfg.Owner = ""
	d.mu.Unlock()
	coach, notes := d.nodes["coach"], d.nodes["notes"]
	stranger := Identity{Login: "stranger@evil.example", Name: "Eve", DeviceID: "nEve"}
	for n, who := range map[*appNode]string{coach: ownerID.Login, notes: stranger.Login} {
		n.setOwner("")
		saveLogin(t, d.stateDir, n.App().Slug, who)
		n.applyStatus(signedInAs(n, who))
	}
	whoIsAs(coach, ownerID)
	rec := adminCall(coach, "GET", "/v1/apps", "")
	if rec.Code != http.StatusForbidden || rec.Header().Get(errorHeader) != codeTwoOwners || rec.Header().Values(computerHeader) != nil {
		t.Errorf("two owners: %d %s, %v", rec.Code, rec.Body, rec.Header())
	}
}

// GET /v1/apps gives each app's node by its stable ID, and none for an app with no node
// running.
func TestAppsStateEachNode(t *testing.T) {
	d, _ := testDaemon(t)
	n := d.nodes["coach"]
	n.setOwner(d.cfg.Owner)
	d.mu.Lock()
	d.cfg.Apps = append(d.cfg.Apps, App{Name: "Blog", Slug: "blog", Port: 4500}) // published, its node not started
	d.mu.Unlock()
	whoIsAs(n, ownerID)
	rec := adminCall(n, "GET", "/v1/apps", "")
	var apps []map[string]any
	if err := json.Unmarshal(rec.Body.Bytes(), &apps); err != nil || rec.Code != http.StatusOK || len(apps) != 2 {
		t.Fatalf("%d %s", rec.Code, rec.Body)
	}
	if apps[0]["slug"] != "coach" || apps[0]["node"] != "ncoach" {
		t.Errorf("a running app: %v", apps[0])
	}
	if _, ok := apps[1]["node"]; apps[1]["slug"] != "blog" || ok {
		t.Errorf("an app with no node: %v", apps[1])
	}
}

// A value with a space left unquoted, as in --name Brand New, leaves a stray word, which
// every command refuses before it does anything, naming the flag when it can.
func TestStrayArgumentsAreRefused(t *testing.T) {
	t.Setenv("HOME", t.TempDir()) // the default paths, were --config and --state dropped
	dir := t.TempDir()
	config := filepath.Join(dir, "config.json")
	paths := []string{"--config", config, "--state", filepath.Join(dir, "state")}
	for _, tc := range []struct {
		cmd  func([]string) error
		args []string
		want string
	}{
		{cmdPublish, []string{"--name", "Brand", "New", "--port", "3000"}, `unexpected argument "New" after --name "Brand": put a value with spaces in quotes, such as --name "Brand New"`},
		{cmdPublish, []string{"--name=Brand", "New", "--port", "3000"}, `unexpected argument "New" after --name "Brand"`},
		{cmdPublish, []string{"--port", "3000", "New"}, `unexpected argument "New": put a value with spaces in quotes, such as --name "Brand New" or --run 'npm start'`},
		{cmdPublish, []string{"--port", "3000", "--run", "npm", "start"}, `unexpected argument "start" after --run "npm"`},
		{cmdRun, []string{"--log", "my", "log"}, `unexpected argument "log"`},
		{cmdUnpublish, []string{"coach", "extra"}, `unexpected argument "extra"`},
		{cmdStatus, []string{"--json", "extra"}, `unexpected argument "extra"`},
		{cmdDoctor, []string{"extra"}, `unexpected argument "extra"`},
		{cmdDoctor, []string{"--json", "family-list"}, "unexpected argument \"family-list\", which \"ovenlight doctor\" doesn't take. Usage:\n  ovenlight doctor [--json]"},
		{cmdCheck, []string{"coach", "extra", "--json"}, `unexpected argument "extra"`},
		{cmdLogs, []string{"coach", "-n", "5", "extra"}, `unexpected argument "extra"`},
		{cmdRestart, []string{"coach", "extra"}, `unexpected argument "extra"`},
		{cmdAuth, []string{"remove", "extra"}, `unexpected argument "extra"`},
		{cmdAuth, []string{"status", "--check", "extra"}, `unexpected argument "extra"`},
		{cmdAuth, []string{"set", "--api-url", "http://127.0.0.1:1", "secret"}, "the secret is read from standard input"},
		{cmdSetupSharing, []string{"--owner-label", "Sam", "Smith"}, `unexpected argument "Smith" after --owner-label "Sam"`},
		{cmdShare, []string{"coach", "--to", "Sam", "Smith"}, `unexpected argument "Smith" after --to "Sam"`},
		{cmdGuests, []string{"--all", "extra"}, `unexpected argument "extra"`},
		{cmdUnpublish, []string{"Interview", "Coach"}, "unexpected argument \"Coach\", which \"ovenlight unpublish\" doesn't take. Usage:\n  ovenlight unpublish <slug>  "},
		{cmdShare, []string{"coach", "Sam"}, "unexpected argument \"Sam\", which \"ovenlight share\" doesn't take. Usage:\n  ovenlight share <slug> [--to \"<Name>\"]  "},
		{cmdRevoke, []string{"Sam", "Smith"}, `unexpected argument "Smith": put a value with spaces in quotes, such as ovenlight revoke "Sam Smith"`},
		{cmdFeedback, []string{"--app", "coach", "extra"}, `unexpected argument "extra" after --app "coach"`},
		{cmdMCP, []string{"extra"}, `unexpected argument "extra"`},
		{cmdGuide, []string{"extra"}, `unexpected argument "extra"`},
	} {
		args := tc.args
		if len(args) > 0 && (args[0] == "remove" || args[0] == "status" || args[0] == "set") {
			args = slices.Concat(args[:1], paths, args[1:]) // auth's subcommand comes first
		} else {
			args = slices.Concat(paths, args)
		}
		err := tc.cmd(args)
		if err == nil || !strings.Contains(err.Error(), tc.want) {
			t.Errorf("%q: %v, want %s", tc.args, err, tc.want)
		}
		if strings.Contains(fmt.Sprint(err), `"secret"`) {
			t.Errorf("%q repeats the secret: %v", tc.args, err)
		}
		if exitCode(err) != 2 {
			t.Errorf("%q exits %d, not 2 as a flag error does", tc.args, exitCode(err))
		}
	}
	// So does a command typed without what it needs, and only a usage error does.
	for _, cmd := range []func([]string) error{cmdRestart, cmdLogs, cmdCheck, cmdUnpublish, cmdNew, cmdRevoke} {
		if err := cmd(paths); err == nil || !strings.HasPrefix(err.Error(), "usage: ") || exitCode(err) != 2 {
			t.Errorf("%v exits %d", err, exitCode(err))
		}
	}
	// share asks who an invite is for, so its usage has --to as optional, as the help does.
	if err := cmdShare(paths); err == nil || err.Error() != `usage: ovenlight share <slug> [--to "Name" [--existing] | --person <id>] [--confirm <id>] [--review], or ovenlight share <slug> --group "Label"` {
		t.Errorf("share: %v", err)
	}
	// --confirm is for an invite to one person, so a group link's share refuses it.
	if err := cmdShare(slices.Concat([]string{"coach", "--group", "Book club", "--confirm", "p1"}, paths)); err == nil || !strings.HasPrefix(err.Error(), "usage: ovenlight share ") || exitCode(err) != 2 {
		t.Errorf("share --group --confirm: %v", err)
	}
	if code := exitCode(fmt.Errorf("publish: %w", errDaemonDown)); code != 1 {
		t.Errorf("another error exits %d", code)
	}
	// new's name may come unquoted, so a word after a string flag's value, as the paths',
	// is refused even as the name's first, unless it is clearly the whole name; new says to
	// put the name first.
	my := filepath.Join(dir, "My")
	for _, tc := range []struct {
		args []string
		want string
	}{
		{slices.Concat([]string{"Coach", "--dir", my, "Projects"}, paths), `unexpected argument "Projects" after --dir`},
		{slices.Concat([]string{"--dir", my, "Projects", "Todo"}, paths), `unexpected argument "Projects" after --dir "` + my + `": give the name first: ovenlight new "<App Name>" --dir <parent>, ` +
			`and put a value with spaces in quotes, such as --dir "` + my + ` Projects"`},
		{slices.Concat(paths, []string{"Coach"}), `unexpected argument "Coach" after --state`},
		{slices.Concat([]string{"Brand", "--port", "3000", "New"}, paths), `unexpected argument "New": put a value with spaces in quotes, such as ovenlight new "Brand New"`},
	} {
		if err := cmdNew(tc.args); err == nil || !strings.Contains(err.Error(), tc.want) {
			t.Errorf("new %q: %v, want %s", tc.args, err, tc.want)
		}
	}
	if entries, _ := os.ReadDir(dir); len(entries) != 0 {
		t.Errorf("a refused command left %v", entries)
	}
	if entries, _ := os.ReadDir(os.Getenv("HOME")); len(entries) != 0 {
		t.Errorf("a refused command left %v in HOME", entries)
	}
}

// A node has logged in once its state holds a login profile; a node that only started
// has a machine key and nothing more.
// Closing a node closes its backend.log, so making the app shareable or unpublishing it
// can delete the node's directory (Windows refuses while the file is open), and a line
// tsnet logs afterwards is dropped rather than opening it again.
func TestNodeCloseClosesItsLog(t *testing.T) {
	n := nodeIn(t, App{Name: "Coach", Slug: "coach", Port: 4317}, devOptions{ControlURL: "http://127.0.0.1:9"})
	if err := n.start(); err != nil {
		t.Fatal(err)
	}
	n.close()
	if err := os.RemoveAll(n.dir); err != nil {
		t.Fatal(err)
	}
	if _, err := n.logs.Write([]byte("late line\n")); !errors.Is(err, os.ErrClosed) {
		t.Errorf("write after close: %v", err)
	}
	if _, err := os.Stat(n.dir); !errors.Is(err, fs.ErrNotExist) {
		t.Errorf("the node's directory is back: %v", err)
	}
}

// A node never starts on a network map saved to disk, whatever the build links.
func TestNodeStartsOnNoSavedNetworkMap(t *testing.T) {
	t.Setenv("TS_USE_CACHED_NETMAP", "")
	n := nodeIn(t, App{Name: "Coach", Slug: "coach", Port: 4317}, devOptions{ControlURL: "http://127.0.0.1:9"})
	if err := n.start(); err != nil {
		t.Fatal(err)
	}
	defer n.close()
	if envknob.BoolDefaultTrue("TS_USE_CACHED_NETMAP") {
		t.Error("the node may load a saved network map")
	}
}

// Replacing an app's node (making it shareable, or unpublishing a shareable app) keeps
// tsnet's certs folder, so the next node with the name serves its certificate rather
// than asking Let's Encrypt for another; a node without one leaves nothing behind.
func TestClearNodeStateKeepsCertificates(t *testing.T) {
	state := t.TempDir()
	root, dir := stateRoot(t, state), nodeDir(state, "coach")
	for name, data := range map[string]string{
		"tailscaled.state": "{}", "backend.log": "x",
		"certs/coach.tail1.ts.net.crt": "cert", "certs/coach.tail1.ts.net.key": "key", "certs/acme-account.key.pem": "account",
	} {
		if err := os.MkdirAll(filepath.Dir(filepath.Join(dir, name)), 0o700); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(filepath.Join(dir, name), []byte(data), 0o600); err != nil {
			t.Fatal(err)
		}
	}
	if err := clearNodeState(root, "coach"); err != nil {
		t.Fatal(err)
	}
	if entries, _ := os.ReadDir(dir); len(entries) != 1 || entries[0].Name() != "certs" {
		t.Errorf("left %v, want only certs", entries)
	}
	if certs, _ := os.ReadDir(filepath.Join(dir, "certs")); len(certs) != 3 {
		t.Errorf("certs left: %v", certs)
	}
	if nodeLoggedIn(nodeDir(state, "coach")) {
		t.Error("the node still looks logged in")
	}

	if err := os.RemoveAll(filepath.Join(dir, "certs")); err != nil {
		t.Fatal(err)
	}
	if err := clearNodeState(root, "coach"); err != nil {
		t.Fatal(err)
	}
	if _, err := os.Stat(dir); !errors.Is(err, fs.ErrNotExist) {
		t.Errorf("a node without certificates left its folder: %v", err)
	}
	if err := clearNodeState(root, "coach"); err != nil {
		t.Errorf("clearing it again: %v", err)
	}
}

// A link at nodes, a junction on Windows, that leads out of the state folder is refused:
// what is where it leads stays, beside a certs folder or not.
func TestClearNodeStateDeletesNothingThroughALink(t *testing.T) {
	for _, certs := range []bool{true, false} {
		state, outside := t.TempDir(), t.TempDir()
		if err := os.MkdirAll(filepath.Join(outside, "notes"), 0o700); err != nil {
			t.Fatal(err)
		}
		if certs {
			if err := os.Mkdir(filepath.Join(outside, "notes", "certs"), 0o700); err != nil {
				t.Fatal(err)
			}
		}
		keep := filepath.Join(outside, "notes", "keep.txt")
		writeFile(t, keep, "x")
		if err := plantLink(outside, filepath.Join(state, "nodes")); err != nil {
			t.Fatal(err)
		}
		if err := clearNodeState(stateRoot(t, state), "notes"); err == nil {
			t.Errorf("certs %v: cleared through a link at nodes", certs)
		}
		if !exists(keep) {
			t.Errorf("certs %v: deleted a file through a link at nodes", certs)
		}
	}
}

func TestNodeLoggedIn(t *testing.T) {
	state := t.TempDir()
	write := func(slug string, keys map[string][]byte) {
		os.MkdirAll(nodeDir(state, slug), 0o700)
		data, _ := json.Marshal(keys)
		os.WriteFile(filepath.Join(nodeDir(state, slug), "tailscaled.state"), data, 0o600)
	}
	write("coach", map[string][]byte{"_machinekey": []byte("privkey:x"), "_profiles": []byte(`{"a1b2":{"ID":"a1b2"}}`)})
	write("notes", map[string][]byte{"_machinekey": []byte("privkey:x")})
	os.MkdirAll(nodeDir(state, "plants"), 0o700)
	for slug, want := range map[string]bool{"coach": true, "notes": false, "plants": false, "none": false} {
		if got := nodeLoggedIn(nodeDir(state, slug)); got != want {
			t.Errorf("%s: %v", slug, got)
		}
	}
	// Its login is the current profile's: a node signed in again as someone else keeps
	// the old profile too.
	write("blog", map[string][]byte{"_current-profile": []byte("profile-2"), "_profiles": []byte(`{
		"p1": {"ID": "p1", "Key": "profile-1", "UserProfile": {"LoginName": "sam@example.com"}},
		"p2": {"ID": "p2", "Key": "profile-2", "UserProfile": {"LoginName": "alex@example.com"}}}`)})
	write("shop", map[string][]byte{"_profiles": []byte(`{"p1": {"ID": "p1", "Key": "profile-1", "UserProfile": {"LoginName": "tagged-devices"}}}`)})
	for slug, want := range map[string]string{"blog": "alex@example.com", "shop": "", "coach": "", "notes": ""} {
		if got := nodeLogin(nodeDir(state, slug)); got != want {
			t.Errorf("%s's login: %q, want %q", slug, got, want)
		}
	}
	// Without a login link yet, doctor says where it will be.
	reply := &controlReply{Apps: []NodeStatus{{appInfo: appInfo{Slug: "coach"}, State: "needs-login"}}}
	if c := nodeChecks(App{Name: "Coach", Slug: "coach", Port: 4317}, reply, &paths{}, plain)[0]; strings.Contains(c.Fix, "Open  ") || strings.Contains(c.Fix, "Open -") || !strings.Contains(c.Fix, "ovenlight status") {
		t.Errorf("no link: %+v", c)
	}
}

// After loginLinkWait without a link, a node that hasn't reached Tailscale's login server
// this run says it can't, shareable too; a server's error is shown as it is, after a
// shareable app's reshare; the owner's node that has run, or whose key expired, says to
// restart the connector.
func TestNoLoginLinkSaysWhy(t *testing.T) {
	// loginErrorHealth is Tailscale's wording, which an upgrade could change.
	if got := health.LoginStateWarnable.Text(health.Args{health.ArgError: "e"}); got != loginErrorHealth+"e" {
		t.Fatalf("Tailscale's login warning reads %q", got)
	}
	const refused = "fetch control key: Get \"http://127.0.0.1:9/key?v=142\": dial tcp 127.0.0.1:9: connect: connection refused"
	app := App{Name: "Coach", Slug: "coach", Port: 4317}
	waited := func(app App, before *ipnstate.Status, self *ipnstate.PeerStatus, loginErr string) (*appNode, NodeStatus) {
		n := nodeIn(t, app, devOptions{})
		if before != nil {
			n.applyStatus(before)
			n.setServing(true, "") // tsnet keeps serving once the login is gone
		}
		st := &ipnstate.Status{BackendState: "NeedsLogin", Self: self}
		if loginErr != "" {
			st.Health = []string{loginErrorHealth + loginErr}
		}
		n.applyStatus(st)
		if s := n.status(); s.LoginErr != "" || s.NoServer || s.Restart {
			t.Errorf("before the wait: %+v", s)
		}
		n.noLinkAt = n.noLinkAt.Add(-loginLinkWait)
		n.applyStatus(st)
		return n, n.status()
	}
	installed := &paths{config: defaultConfigPath(), state: defaultStateDir()}
	check := func(app App, st NodeStatus) Check {
		return nodeChecks(app, &controlReply{Apps: []NodeStatus{st}}, installed, plain)[0]
	}
	fresh := &ipnstate.PeerStatus{}
	for _, loginErr := range []string{"", refused} {
		for _, app := range []App{app, {Name: "Coach", Slug: "coach", Port: 4317, Shareable: true}} {
			_, st := waited(app, nil, fresh, loginErr)
			c := check(app, st)
			if !st.NoServer || st.Restart || c.Status != statusFail || c.Actor != actorPerson || !strings.HasSuffix(c.Message, "it "+unreachableText(loginErr)) || !strings.Contains(c.Fix, "VPN") {
				t.Errorf("unreachable %q, shareable %v: %+v %+v", loginErr, app.Shareable, st, c)
			}
		}
	}
	// A key the server refused.
	const invalid = "invalid key: unable to validate API key"
	_, st := waited(app, nil, fresh, invalid)
	if c := check(app, st); st.NoServer || c.Message != "the node's last login failed: "+invalid || strings.Contains(c.Fix, "VPN") {
		t.Errorf("refused: %+v %+v", st, c)
	}
	shared := app
	shared.Shareable = true
	_, st = waited(shared, nil, fresh, invalid)
	if c := check(shared, st); c.Fix != "Once that's settled, run `"+reshareCommand("coach")+"`" {
		t.Errorf("refused, shareable: %+v", c)
	}
	// Once the node has run (and served), or its key has expired, nothing blames the
	// network, and the owner's node, which asking has brought no link, says to restart the
	// connector.
	running := &ipnstate.Status{BackendState: "Running", Self: &ipnstate.PeerStatus{InNetworkMap: true}}
	for name, tc := range map[string]struct {
		before *ipnstate.Status
		self   *ipnstate.PeerStatus
	}{"ran": {running, &ipnstate.PeerStatus{DNSName: "coach.tail1.ts.net."}}, "expired": {nil, &ipnstate.PeerStatus{Expired: true}}} {
		for _, loginErr := range []string{"", refused} {
			_, st := waited(app, tc.before, tc.self, loginErr)
			c := check(app, st)
			if st.NoServer || !st.Restart || st.LoginErr != loginErr || st.URL != "" || c.Status != statusFail || c.Actor != actorPerson || c.Fix != restartLoginFix(installed) {
				t.Errorf("%s %q: %+v %+v", name, loginErr, st, c)
			}
		}
		for _, loginErr := range []string{"", refused} { // no answer isn't a refusal
			_, st := waited(shared, tc.before, tc.self, loginErr)
			if c := check(shared, st); st.Restart || c.Fix != reshareCommand("coach") {
				t.Errorf("%s, shareable, %q: %+v %+v", name, loginErr, st, c)
			}
		}
	}
	if fix := restartLoginFix(installed); !strings.Contains(fix, serviceCommands[runtime.GOOS].restart) || strings.Contains(fix, "install script") {
		t.Errorf("installed: %s", fix)
	}
	if fix := restartLoginFix(&paths{config: "/tmp/c.json", state: "/tmp/s"}); strings.Contains(fix, "install script") || !strings.Contains(fix, "--state /tmp/s") {
		t.Errorf("other paths: %s", fix)
	}
}

// A node that waits for device approval says so, and doctor says where the person
// approves it.
func TestNodeWaitingForApproval(t *testing.T) {
	app := App{Name: "Coach", Slug: "coach", Port: 4317}
	n := nodeIn(t, app, devOptions{})
	n.applyStatus(&ipnstate.Status{BackendState: "NeedsMachineAuth"})
	st := n.status()
	if st.State != "needs-approval" {
		t.Errorf("state %q", st.State)
	}
	c := nodeChecks(app, &controlReply{Apps: []NodeStatus{st}}, &paths{}, plain)[0]
	if c.Status != statusFail || c.Actor != actorPerson || c.URL != consoleMachines || !strings.HasPrefix(c.Fix, "Approve coach ") {
		t.Errorf("doctor: %+v", c)
	}
}

// The proxy's upstream error line bounds the request method as the access log does.
func TestUpstreamErrorLogsABoundedMethod(t *testing.T) {
	d, _ := testDaemon(t)
	var logs strings.Builder
	log.SetOutput(&logs)
	t.Cleanup(func() { log.SetOutput(os.Stderr) })
	r := httptest.NewRequest("GET", "https://coach.tail1.ts.net/x", nil)
	r.Method = strings.Repeat("X", 5000)
	d.nodes["coach"].proxy.ErrorHandler(httptest.NewRecorder(), r, errors.New("refused"))
	if got := logs.String(); len(got) > 400 {
		t.Errorf("logged %d bytes: %s", len(got), got)
	}
}

// Publish's key-expiry note names the date once signed in, the default before, and says
// nothing needs doing now.
func TestKeyExpiryNote(t *testing.T) {
	expiry := time.Now().AddDate(0, 0, 130)
	want := "family-list's node stays signed in until " + expiry.Format("2 Jan 2006") + ", then needs a browser sign-in again. Nothing needs doing now, and `ovenlight doctor` warns 30 days before then. To keep it signed in for good, choose Disable key expiry for family-list.demo.ts.net in the Tailscale admin console's Machines page, or store an API access token with `ovenlight auth set` and the connector does it."
	if got := keyExpiryNote("family-list", "family-list.demo.ts.net", &expiry, false); got != want {
		t.Errorf("signed in:\n%s\nwant\n%s", got, want)
	}
	want = "Once family-list's node signs in, it stays signed in for as long as your tailnet's key expiry allows (180 days by default), then needs a browser sign-in again. Nothing needs doing now, and `ovenlight doctor` warns 30 days before it runs out. To keep it signed in for good, choose Disable key expiry for family-list in the Tailscale admin console's Machines page, or store an API access token with `ovenlight auth set` and the connector does it."
	if got := keyExpiryNote("family-list", "", nil, true); got != want {
		t.Errorf("awaiting login:\n%s\nwant\n%s", got, want)
	}
	if got := keyExpiryNote("family-list", "", nil, false); got != "" {
		t.Errorf("neither: %q", got)
	}
}

// Status counts guests, invites and group links in words: "1 guest", never "1 guests".
// With no apps, it points to welcome, new and the page on a web app you already run.
func TestStatusCountsSharingInWords(t *testing.T) {
	dir := t.TempDir()
	config, state := filepath.Join(dir, "config.json"), filepath.Join(dir, "state")
	if err := (&Config{Owner: "alex@example.com", OwnerLabel: "Alex"}).Save(config); err != nil {
		t.Fatal(err)
	}
	if err := os.MkdirAll(state, 0o700); err != nil {
		t.Fatal(err)
	}
	for name, data := range map[string]string{
		sharingFileName: `{"invites": [{"id": "i1", "state": "sent"}], "guests": [{"person": "p1", "app": "coach"}]}`,
		groupsFileName:  `{"groups": [{"id": "g1", "state": "sent"}, {"id": "g2", "state": "sent"}]}`,
	} {
		if err := os.WriteFile(filepath.Join(state, name), []byte(data), 0o600); err != nil {
			t.Fatal(err)
		}
	}
	out, _, err := captureOutput(t, func() error { return cmdStatus([]string{"--config", config, "--state", state}) })
	if want := `Sharing: owner alex@example.com ("Alex"), 1 guest, 1 invite out, 2 group links open.` + "\n" +
		"  No Tailscale API access token: invites and removing guests need one (ovenlight auth set).\n"; err != nil || !strings.Contains(out, want) {
		t.Errorf("status: %v\n%s\nwant %s", err, out, want)
	}
	out, _, err = captureOutput(t, func() error { return cmdStatus([]string{"--config", config, "--state", t.TempDir()}) })
	if want := "No apps published. Try `ovenlight welcome`, or start one with `ovenlight new \"My App\"`.\n" +
		"Already run a web app on this computer? Put it on your phone: https://ovenlight.app/docs/apps-you-run\n"; err != nil || !strings.Contains(out, want) {
		t.Errorf("status with no apps: %v\n%s\nwant %s", err, out, want)
	}
}

// On Windows an app's command runs in the system folder's cmd, whatever %ComSpec% or PATH
// name. The test reads the code, since only Windows can run it.
func TestWindowsAppShellIsTheSystemFoldersCmd(t *testing.T) {
	file, err := parser.ParseFile(token.NewFileSet(), "supervise_windows.go", nil, 0)
	if err != nil {
		t.Fatal(err)
	}
	var programs []string
	for _, decl := range file.Decls {
		if fn, ok := decl.(*ast.FuncDecl); ok && fn.Name.Name == "shellCommand" {
			ast.Inspect(fn, func(n ast.Node) bool {
				if call, ok := n.(*ast.CallExpr); ok && slices.Contains([]string{"exec.Command", "exec.CommandContext"}, types.ExprString(call.Fun)) {
					programs = append(programs, types.ExprString(call.Args[0]))
				}
				return true
			})
		}
	}
	if want := []string{`filepath.Join(systemDir, "cmd.exe")`}; !slices.Equal(programs, want) {
		t.Errorf("shellCommand starts %q, want %q", programs, want)
	}
}

// Code that builds for Windows starts or reads nothing by a Unix path, such as /bin/sh or
// /proc/sys/kernel/random/boot_id: on Windows a rooted path is on the current drive. The
// paths counted here are ones only macOS or Linux reaches, each with why. The test reads
// the code, since on Windows what it does answers the same either way. It reads string
// literals only.
func TestWindowsCodeStartsOrReadsNothingByAUnixPath(t *testing.T) {
	counts := map[string]int{
		"browser.go /usr/bin/open":  1, // in openBrowser's darwin case
		"doctor.go /usr/bin/pmset":  2, // only when doctorGOOS is darwin
		"pilot.go /usr/sbin/scutil": 1, // only when runtime.GOOS is darwin
		"cmd_run.go /Volumes":       1, // protectedFolder returns first unless runtime.GOOS is darwin
		"cmd_run.go /tmp":           1, // temporaryFolder returns first when doctorGOOS is windows
		"pilot_alerts.go /dev/null": 1, // compared with a link read through the fs.FS only pilot_alerts_linux.go makes
	}
	unixPath := regexp.MustCompile(`^/(usr|bin|sbin|opt|Library|System|Applications|Users|Volumes|private|proc|sys|dev|etc|tmp|var|run|home|root|mnt|lib|boot|snap|nix|srv)(/|$)|^/\.dockerenv$`)
	err := filepath.WalkDir(".", func(path string, d fs.DirEntry, err error) error {
		if err != nil {
			return err
		}
		if name := d.Name(); d.IsDir() {
			if path != "." && (name == "testdata" || name[0] == '_' || name[0] == '.') { // go build skips these too
				return fs.SkipDir
			}
			return nil
		} else if !strings.HasSuffix(name, ".go") || strings.HasSuffix(name, "_test.go") {
			return nil
		}
		builds := false
		for _, arch := range []string{"amd64", "arm64"} {
			target := build.Default
			target.GOOS, target.GOARCH, target.CgoEnabled = "windows", arch, false
			ok, err := target.MatchFile(filepath.Split(path)) // by the file's name and its go:build line
			if err != nil {
				return err
			}
			builds = builds || ok
		}
		if !builds {
			return nil
		}
		files := token.NewFileSet()
		file, err := parser.ParseFile(files, path, nil, 0)
		if err != nil {
			return err
		}
		ast.Inspect(file, func(n ast.Node) bool {
			lit, ok := n.(*ast.BasicLit)
			if !ok || lit.Kind != token.STRING {
				return true
			}
			if s, _ := strconv.Unquote(lit.Value); unixPath.MatchString(s) {
				name := filepath.ToSlash(path) + " " + s
				if counts[name]--; counts[name] < 0 {
					t.Errorf("%s: %q names a Unix path, and this file builds for Windows: move what uses it to a file that doesn't, as supervise_unix.go's commandMissing and bootid_linux.go's bootID are, and give Windows its own version, as supervise_windows.go and bootid_other.go have. Count it in this test only when macOS or Linux alone reaches it", files.Position(lit.Pos()), s)
				}
			}
			return true
		})
		return nil
	})
	if err != nil {
		t.Fatal(err)
	}
	for name, n := range counts {
		if n > 0 {
			t.Errorf("%s: found %d fewer than this test counts, so lower its count", name, n)
		}
	}
}
