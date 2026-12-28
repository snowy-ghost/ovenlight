package main

import (
	"bufio"
	"cmp"
	"context"
	"crypto/tls"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"slices"
	"strconv"
	"strings"
	"testing"
	"time"

	"tailscale.com/client/tailscale/apitype"
)

// liveNode is the coach app's node, reaching app, behind a real server: what a browser
// sees of a connection that ends can't be read from a recorder. Every caller is who.
func liveNode(t *testing.T, app http.Handler, who Identity) (*appNode, *httptest.Server) {
	t.Helper()
	d, _ := testDaemon(t)
	n := d.nodes["coach"]
	n.setOwner(ownerID.Login)
	whoIsAs(n, who)
	up := httptest.NewServer(app)
	t.Cleanup(up.Close)
	n.setPort(up)
	srv := httptest.NewServer(n)
	t.Cleanup(srv.Close)
	return n, srv
}

// setPort has the node reach its app at srv.
func (n *appNode) setPort(srv *httptest.Server) {
	n.mu.Lock()
	defer n.mu.Unlock()
	n.app.Port = srv.Listener.Addr().(*net.TCPAddr).Port
}

// asPhone is a request to the coach app through srv, following no redirect.
func asPhone(t *testing.T, ctx context.Context, srv *httptest.Server, path string, header ...string) (*http.Response, error) {
	t.Helper()
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, srv.URL+path, nil)
	if err != nil {
		t.Fatal(err)
	}
	req.Host = "coach.tail1.ts.net"
	for i := 0; i < len(header); i += 2 {
		req.Header.Set(header[i], header[i+1])
	}
	return (&http.Client{CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}).Do(req)
}

// liveLog reads the log so far, which the server still writes to.
func liveLog(t *testing.T) (read func() string) {
	f, err := os.Create(filepath.Join(t.TempDir(), "log"))
	if err != nil {
		t.Fatal(err)
	}
	log.SetOutput(f)
	t.Cleanup(func() { log.SetOutput(os.Stderr); f.Close() })
	return func() string {
		data, err := os.ReadFile(f.Name())
		if err != nil {
			t.Error(err)
		}
		return string(data)
	}
}

// A live page's stream to an app that has stopped ends with its connection, which a browser
// opens again by itself. It gives up for good on a 502, which any other request still gets.
func TestALivePageReconnectsAfterItsAppStops(t *testing.T) {
	logs := liveLog(t)
	n, srv := liveNode(t, http.NotFoundHandler(), ownerID)
	stopped := httptest.NewServer(http.NotFoundHandler())
	n.setPort(stopped)
	stopped.Close()
	if resp, err := asPhone(t, t.Context(), srv, "/events", "Accept", "text/event-stream"); err == nil {
		t.Errorf("the stream was answered: %s", resp.Status)
		resp.Body.Close()
	}
	waitFor(t, func() bool { return strings.Contains(logs(), "GET /events 502 ") }, "the stream's line in the access log")
	if strings.Contains(logs(), "panic") {
		t.Errorf("the server logged a panic: %s", logs())
	}
	resp, err := asPhone(t, t.Context(), srv, "/")
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	if body, _ := io.ReadAll(resp.Body); resp.StatusCode != http.StatusBadGateway || !strings.Contains(string(body), "Coach isn't responding on its computer right now.") {
		t.Errorf("a page: %s %s", resp.Status, body)
	}
}

// A request whose caller left isn't the app failing, so no line says it is, and one the
// connector ends, as for a removed guest, is never answered as an empty page.
func TestARequestThatEndedIsNoAppError(t *testing.T) {
	logs := liveLog(t)
	asked := make(chan struct{}, 1)
	n, srv := liveNode(t, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		asked <- struct{}{}
		<-r.Context().Done()
	}), samDev)
	n.host.sh.st.Guests = []Guest{{DeviceID: samDev.DeviceID, Person: samDev.DeviceID, Name: "Sam", App: "coach"}}
	ctx, leave := context.WithCancel(t.Context())
	go func() { <-asked; leave() }()
	if _, err := asPhone(t, ctx, srv, "/left"); err == nil {
		t.Fatal("the app answered")
	}
	waitFor(t, func() bool { return strings.Contains(logs(), "GET /left 499 ") }, "the request in the access log")
	go func() { <-asked; n.dropGuest(samDev.DeviceID) }()
	if resp, err := asPhone(t, t.Context(), srv, "/removed"); err == nil {
		t.Errorf("a removed guest's request was answered: %s", resp.Status)
		resp.Body.Close()
	}
	waitFor(t, func() bool { return strings.Contains(logs(), "GET /removed 499 ") }, "the removed guest's request in the access log")
	if strings.Contains(logs(), "upstream error") {
		t.Errorf("logged as the app's error: %s", logs())
	}
}

// A redirect the app writes to its own address here, or to its name over plain http, opens
// on a phone, live, in a copy's build and to check. Any other is left as the app wrote it.
func TestRedirectsToTheAppsOwnAddressOpenOnAPhone(t *testing.T) {
	var to string // with PORT for the app's own port
	n, srv := liveNode(t, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/start" || r.URL.Path == "/" {
			w.Header().Set("Location", to)
			w.WriteHeader(http.StatusFound)
		}
	}), ownerID)
	port := strconv.Itoa(n.App().Port)
	for _, c := range []struct{ to, want string }{
		{"http://localhost:PORT/x?a=1&b=50%25#top", "/x?a=1&b=50%25#top"},
		{"https://localhost:PORT/x", "/x"},
		{"http://127.0.0.1:PORT", "/"},
		{"http://0.0.0.0:PORT/a%2Fb", "/a%2Fb"},
		{"http://[::1]:PORT/x", "/x"},
		{"http://localhost:PORT?a=1", "/?a=1"},
		{"http://localhost:PORT/x#", "/x#"},
		{"http://coach.tail1.ts.net/x", "/x"},
		{"http://Coach.tail1.ts.net:80/x", "/x"},
		{"/x", ""},
		{"x", ""},
		{"http://localhost:1/x", ""},
		{"http://localhost/x", ""},
		{"http://localhost:PORT//evil.example/x", ""},
		{`http://localhost:PORT/\evil.example/x`, ""},
		{"https://coach.tail1.ts.net/x", ""},
		{"http://coach.tail1.ts.net:PORT/x", ""},
		{"https://accounts.example.com/authorize?redirect_uri=http://localhost:PORT/x", ""},
	} {
		to = strings.ReplaceAll(c.to, "PORT", port)
		want := cmp.Or(c.want, to)
		resp, err := asPhone(t, t.Context(), srv, "/start")
		if err != nil {
			t.Fatal(err)
		}
		resp.Body.Close()
		if got := resp.Header.Get("Location"); resp.StatusCode != http.StatusFound || got != want {
			t.Errorf("%s: the phone gets %s %q, want %q", c.to, resp.Status, got, want)
		}
		resp, err = n.replayAs(caller{Identity: ownerID, Role: RoleOwner})(t.Context(), "coach.tail1.ts.net", "/start", "")
		if err != nil {
			t.Fatal(err)
		}
		resp.Body.Close()
		if got := resp.Header.Get("Location"); got != want {
			t.Errorf("%s: a copy gets %q, want %q", c.to, got, want)
		}
	}
	// An app that sends other names to its own address here would send the phone round for
	// ever. After a form is sent, the same path is another request.
	to = "http://localhost:" + port + "/start?a=1#top"
	for method, want := range map[string]string{http.MethodGet: to, http.MethodPost: "/start?a=1#top"} {
		req, _ := http.NewRequest(method, srv.URL+"/start?a=1", nil)
		req.Host = "coach.tail1.ts.net"
		resp, err := http.DefaultTransport.RoundTrip(req)
		if err != nil {
			t.Fatal(err)
		}
		resp.Body.Close()
		if got := resp.Header.Get("Location"); got != want {
			t.Errorf("%s: a redirect to the page asked for is %q, want %q", method, got, want)
		}
	}
	to = "http://localhost:" + port + "/"
	if c := findCheck(t, checkApp(n.App(), "coach.tail1.ts.net", plain), "redirect"); c.Status != statusFail || !strings.Contains(c.Message, "GET / redirects to http://localhost:"+port+"/, which on the phone is the phone itself") {
		t.Errorf("check on a redirect to the page asked for: %+v", c)
	}
	to = "http://localhost:" + port + "/x"
	if c := findCheck(t, checkApp(n.App(), "coach.tail1.ts.net", plain), "redirect"); c.Status != statusOK || !strings.Contains(c.Message, "GET / redirects to /x,") {
		t.Errorf("check: %+v", c)
	}
}

// The app reads the query as the phone sent it, and a phone the type the app gave, or none:
// Go would drop a query it can't parse, and guess a type.
func TestProxyPassesOddQueriesAndTypelessAnswers(t *testing.T) {
	asked := make(chan string, 1)
	_, srv := liveNode(t, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		select {
		case asked <- r.URL.RawQuery:
		default:
		}
		switch r.URL.Path {
		case "/site.css":
			w.Header()["Content-Type"] = nil
			io.WriteString(w, "body { color: red }")
		case "/typed.css":
			w.Header().Set("Content-Type", "text/css")
			io.WriteString(w, "body { color: red }")
		}
	}), ownerID)
	for _, q := range []string{"q=50%", "a=1;b=2", "q=caf%C3%A9&n=1"} {
		resp, err := asPhone(t, t.Context(), srv, "/search?"+q)
		if err != nil {
			t.Fatal(err)
		}
		resp.Body.Close()
		if got := <-asked; got != q {
			t.Errorf("the app read %q of %q", got, q)
		}
	}
	for path, want := range map[string][]string{"/site.css": nil, "/typed.css": {"text/css"}} {
		resp, err := asPhone(t, t.Context(), srv, path)
		if err != nil {
			t.Fatal(err)
		}
		resp.Body.Close()
		if got := resp.Header.Values("Content-Type"); resp.StatusCode != http.StatusOK || !slices.Equal(got, want) {
			t.Errorf("%s: %s, type %q, want %q", path, resp.Status, got, want)
		}
	}
}

// Someone the app isn't for hears what to do if it's theirs, and a browser that asked for
// the app by another name where to open it.
func TestARefusedCallerHearsWhatToDo(t *testing.T) {
	_, srv := liveNode(t, http.NotFoundHandler(), Identity{Login: "lee@example.com", DeviceID: "nLee"})
	req, _ := http.NewRequestWithContext(t.Context(), http.MethodGet, srv.URL, nil)
	for host, want := range map[string]string{
		"coach.tail1.ts.net": "This app is private to its owner. If it's yours, sign in to Tailscale on this device with the account the app uses.",
		"coach":              "Open this app at its full address, https://coach.tail1.ts.net/.",
	} {
		req.Host = host
		resp, err := http.DefaultClient.Do(req)
		if err != nil {
			t.Fatal(err)
		}
		body, _ := io.ReadAll(resp.Body)
		resp.Body.Close()
		if !strings.Contains(string(body), want) {
			t.Errorf("%s: %s %s", host, resp.Status, body)
		}
	}
}

// A new owner ends the earlier owner's open pages, however their login was typed, and
// nobody else's.
func TestANewOwnerEndsTheEarlierOnesRequests(t *testing.T) {
	d, _ := testDaemon(t)
	n := d.nodes["coach"]
	n.setOwner("Alex@example.com")
	whoIsAs(n, ownerID)
	asked := make(chan struct{}, 1)
	up := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "text/event-stream")
		w.(http.Flusher).Flush()
		asked <- struct{}{}
		<-r.Context().Done()
	}))
	t.Cleanup(up.Close)
	n.setPort(up)
	srv := httptest.NewServer(n)
	t.Cleanup(srv.Close)
	stream, err := asPhone(t, t.Context(), srv, "/events", "Accept", "text/event-stream")
	if err != nil {
		t.Fatal(err)
	}
	defer stream.Body.Close()
	<-asked
	guest, done := n.trackGuest(httptest.NewRequest("GET", "/", nil), samDev.DeviceID)
	defer done()
	owns, done := n.trackGuest(httptest.NewRequest("GET", "/", nil), loginKey+"lee@example.com")
	defer done()
	ended := make(chan error, 1)
	go func() { _, err := io.ReadAll(stream.Body); ended <- err }()

	n.setOwner("alex@example.com") // the same person
	select {
	case err := <-ended:
		t.Fatalf("the owner's own stream ended: %v", err)
	case <-time.After(50 * time.Millisecond):
	}
	n.setOwner("lee@example.com")
	select {
	case err := <-ended:
		if err == nil {
			t.Error("the stream ended as if the app had finished it")
		}
	case <-time.After(5 * time.Second):
		t.Error("the earlier owner's stream goes on")
	}
	if guest.Context().Err() != nil || owns.Context().Err() != nil {
		t.Error("a guest's request, or the new owner's, was ended")
	}
}

// An owner no longer known, or one named after none was, leaves nobody else's page open. The
// account the app's node is signed in with owns it while no other is named.
func TestAnUnknownOwnerKeepsNoOpenPages(t *testing.T) {
	d, _ := testDaemon(t)
	n := d.nodes["coach"]
	open := func(key string) context.Context {
		r, done := n.trackGuest(httptest.NewRequest("GET", "/", nil), key)
		t.Cleanup(done)
		return r.Context()
	}
	n.setOwner("alex@example.com")
	n.mu.Lock()
	n.owner = "alex@example.com"
	n.mu.Unlock()
	page, guest := open(loginKey+"alex@example.com"), open(samDev.DeviceID)
	n.setOwner("")
	if page.Err() != nil {
		t.Error("the page of the account the app is signed in with ended")
	}
	n.setOwner("alex@example.com")
	n.mu.Lock()
	n.owner = ""
	n.mu.Unlock()
	n.setOwner("")
	if page.Err() == nil {
		t.Error("with no owner known, the earlier one's page goes on")
	}
	page, lees := open(loginKey+"alex@example.com"), open(loginKey+"Lee@example.com")
	n.setOwner("") // a reload that changes nothing
	if page.Err() != nil {
		t.Error("a reload that changed no owner ended a page")
	}
	n.setOwner("lee@example.com")
	if page.Err() == nil || lees.Err() != nil || guest.Err() != nil {
		t.Errorf("an owner named after none was: another's page %v, the new owner's %v, a guest's %v", page.Err(), lees.Err(), guest.Err())
	}
}

// A request caught while its node closes, before Tailscale has said who asks, ends with no
// answer, as the others do, not as one from a stranger.
func TestARequestCaughtByAClosingNodeGetsNoAnswer(t *testing.T) {
	logs := liveLog(t)
	n, _ := liveNode(t, http.NotFoundHandler(), ownerID)
	ctx, closeNode := context.WithCancel(t.Context())
	n.whoIs = func(ctx context.Context, _ string) (*apitype.WhoIsResponse, error) {
		closeNode()
		<-ctx.Done()
		return nil, ctx.Err()
	}
	srv := httptest.NewUnstartedServer(n)
	srv.Config.BaseContext = func(net.Listener) context.Context { return ctx }
	srv.Start()
	t.Cleanup(srv.Close)
	if resp, err := asPhone(t, t.Context(), srv, "/"); err == nil {
		t.Errorf("the request was answered: %s", resp.Status)
		resp.Body.Close()
	}
	waitFor(t, func() bool { return strings.Contains(logs(), "GET / 499 ") }, "the request in the access log")
}

// Pages open on a phone hear that a closing node ended their connection, their WebSocket
// too, so they try again. Without word they wait on it for minutes.
func TestAClosingNodeEndsItsConnections(t *testing.T) {
	control := testTailnet(t, nil)
	control.AllNodesSameUser = true
	ctx, cancel := context.WithTimeout(t.Context(), 2*time.Minute)
	defer cancel()
	up := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("Upgrade") == "" {
			w.Header().Set("Content-Type", "text/event-stream")
			w.(http.Flusher).Flush()
			<-r.Context().Done()
			return
		}
		c, _, err := w.(http.Hijacker).Hijack()
		if err != nil {
			return
		}
		defer c.Close()
		io.WriteString(c, "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n\r\n")
		io.Copy(io.Discard, c)
	}))
	t.Cleanup(up.Close)
	n := testAppNode(t, control)
	n.setPort(up)
	st := awaitNode(ctx, t, n, "serving", func(st NodeStatus) bool { return st.State == "serving" })
	phone := testDevice(t, control, "phone")
	if _, err := phone.Up(ctx); err != nil {
		t.Fatal(err)
	}
	ended := make(chan string, 2)
	for what, header := range map[string]string{
		"an event stream": "Accept: text/event-stream\r\n",
		"a WebSocket":     "Upgrade: websocket\r\nConnection: Upgrade\r\n",
	} {
		c, err := phone.Dial(ctx, "tcp", st.DNSName+":443")
		if err != nil {
			t.Fatal(err)
		}
		defer c.Close()
		conn := tls.Client(c, &tls.Config{InsecureSkipVerify: true, ServerName: st.DNSName}) // the test's own certificate
		fmt.Fprintf(conn, "GET /live HTTP/1.1\r\nHost: %s\r\n%s\r\n", st.DNSName, header)
		br := bufio.NewReader(conn)
		if line, err := br.ReadString('\n'); err != nil || !strings.Contains(line, " 200 ") && !strings.Contains(line, " 101 ") {
			t.Fatalf("%s: %q, %v", what, line, err)
		}
		go func() { io.Copy(io.Discard, br); ended <- what }()
	}
	n.close()
	for range 2 {
		select {
		case <-ended:
		case <-time.After(10 * time.Second):
			t.Fatal("a phone's connection to the closed node is still open")
		}
	}
}
