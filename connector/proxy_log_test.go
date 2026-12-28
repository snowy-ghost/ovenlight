package main

import (
	"context"
	"io"
	"log"
	"maps"
	"net"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/snowy-ghost/ovenlight/connector/internal/push"
	"github.com/snowy-ghost/ovenlight/connector/internal/tsapi"
	"tailscale.com/derp/derphttp"
	"tailscale.com/logtail"
	"tailscale.com/net/netmon"
	"tailscale.com/net/tshttpproxy"
	"tailscale.com/tailcfg"
	"tailscale.com/types/key"
	"tailscale.com/types/logger"
	"tailscale.com/types/logid"
)

const proxySignInSent = "Basic Ym9iOmh1bnRlcjI=" // bob:hunter2

// inProxiedChild runs test in a process of its own, since Go reads the proxy from the
// environment once, behind a proxy on loopback at addr that takes bob's sign-in. The proxy
// turns derp.test away and closes every other connection, or isn't there at all. It returns
// what the child printed, and the sign-in the proxy got by each request.
func inProxiedChild(t *testing.T, test string, up bool) (out, addr string, asked map[string]string) {
	t.Helper()
	l, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer l.Close()
	var mu sync.Mutex
	asked = map[string]string{}
	srv := &http.Server{Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		mu.Lock()
		asked[r.Method+" "+r.Host] = r.Header.Get("Proxy-Authorization")
		mu.Unlock()
		answer := "200 OK"
		if strings.HasPrefix(r.Host, "derp.test:") {
			answer = "407 Proxy Authentication Required"
		}
		if c, _, err := http.NewResponseController(w).Hijack(); err == nil {
			// Closing with something unread would reset the connection.
			c.Write([]byte("HTTP/1.1 " + answer + "\r\n\r\n"))
			c.(*net.TCPConn).CloseWrite()
			io.Copy(io.Discard, c)
			c.Close()
		}
	})}
	defer srv.Close()
	if up {
		go srv.Serve(l)
	} else {
		l.Close()
	}
	child := exec.Command(os.Args[0], "-test.run=^"+test+"$", "-test.v", "-test.timeout=3m")
	child.Env = append(slices.DeleteFunc(os.Environ(), func(v string) bool {
		name, _, _ := strings.Cut(strings.ToUpper(v), "=")
		return strings.HasSuffix(name, "_PROXY") || name == "REQUEST_METHOD"
	}), "OVENLIGHT_TEST_PROXY=1", "HTTPS_PROXY=http://bob:hunter2@"+l.Addr().String())
	printed, err := child.CombinedOutput()
	if err != nil {
		t.Fatalf("%v:\n%s", err, printed)
	}
	mu.Lock()
	defer mu.Unlock()
	return string(printed), l.Addr().String(), maps.Clone(asked)
}

// Requests through a proxy that takes a sign-in, the connector's and Tailscale's own, leave
// neither its address nor the sign-in in the log or on the terminal. With the proxy down,
// their errors name its address alone.
func TestTheLogNamesNoProxy(t *testing.T) {
	if os.Getenv("OVENLIGHT_TEST_PROXY") != "" {
		throughProxy(t)
		return
	}
	for _, up := range []bool{true, false} {
		out, addr, asked := inProxiedChild(t, "TestTheLogNamesNoProxy", up)
		if !strings.Contains(out, "asked them all") {
			t.Fatalf("proxy up %v:\n%s", up, out)
		}
		secrets := []string{"hunter2", "bob", "Ym9iOm", "tshttpproxy"}
		if up {
			secrets = append(secrets, addr)
		}
		for _, secret := range secrets {
			if strings.Contains(out, secret) {
				t.Errorf("proxy up %v: the log or the terminal has %q:\n%s", up, secret, out)
			}
		}
		for _, host := range []string{"relay", "updates", "api", "tailscale"} {
			if got := asked["CONNECT "+host+".test:443"]; up && got != proxySignInSent {
				t.Errorf("%s.test: the proxy got the sign-in %q", host, got)
			}
		}
	}
}

// A node behind a proxy that takes a sign-in keeps the sign-in out of its backend log, and
// out of what it would send Tailscale: its state of the network, and the error of a proxy
// that turns it away.
func TestANodeKeepsAProxysSignIn(t *testing.T) {
	if os.Getenv("OVENLIGHT_TEST_PROXY") != "" {
		nodeBehindProxy(t)
		return
	}
	out, _, asked := inProxiedChild(t, "TestANodeKeepsAProxysSignIn", true)
	if got := asked["CONNECT derp.test:443"]; got != proxySignInSent {
		t.Errorf("the proxy got the sign-in %q", got)
	}
	if !strings.Contains(out, "the node kept it") {
		t.Error(out)
	}
}

func nodeBehindProxy(t *testing.T) {
	n := testAppNode(t, testTailnet(t, nil))
	ctx, cancel := context.WithTimeout(t.Context(), time.Minute)
	defer cancel()
	awaitNode(ctx, t, n, "the node serving", func(st NodeStatus) bool { return st.State == "serving" })
	kept := true
	hides := func(what, text, has string) {
		if !strings.Contains(text, has) || strings.Contains(text, "hunter2") || strings.Contains(text, "bob") {
			kept = false
			log.Printf("%s, which should have %q and no sign-in:\n%s", what, has, text)
		}
	}
	nm := n.srv.Sys().NetMon.Get()
	hides("the state of the network", nm.InterfaceState().String(), "interfaces.State{")

	derp := derphttp.NewRegionClient(key.NewNode(), logger.Discard, nm, func() *tailcfg.DERPRegion {
		return &tailcfg.DERPRegion{RegionID: 1, Nodes: []*tailcfg.DERPNode{{Name: "1", RegionID: 1, HostName: "derp.test"}}}
	})
	defer derp.Close()
	turned := derp.Connect(ctx)
	if turned == nil || !strings.Contains(turned.Error(), "407") {
		t.Fatalf("the proxy turned nothing away: %v", turned)
	}
	n.srv.Logf("derp: %v", turned)
	n.srv.Logf("%s", (&netmon.State{}).InterfaceDiff(&netmon.State{HTTPProxy: "http://bob:hunter2@proxy.test"}))
	backend, err := os.ReadFile(filepath.Join(n.dir, "backend.log"))
	if err != nil {
		t.Fatal(err)
	}
	for _, has := range []string{"link state: ", "407", `HTTPProxy: ""->"http://proxy.test"`} {
		hides("the backend log", string(backend), has)
	}

	// In a test, tsnet has no uploader, so one to a server here stands in for the node's.
	sent := make(chan string, 100)
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		body, _ := io.ReadAll(r.Body)
		sent <- string(body)
	}))
	defer srv.Close()
	id, err := logid.NewPrivateID()
	if err != nil {
		t.Fatal(err)
	}
	upload := logtail.NewLogger(logtail.Config{
		Collection: "test", PrivateID: id, BaseURL: srv.URL, Stderr: io.Discard,
		FlushDelayFn: func() time.Duration { return 0 },
	}, logger.Discard)
	defer upload.Shutdown(ctx)
	stopUpload(upload)
	upload.Logf("derp: %v", turned)
	upload.SetEnabled(true)
	upload.Logf("on again")
	var got string
	for !strings.Contains(got, "on again") {
		select {
		case body := <-sent:
			got += body
		case <-ctx.Done():
			t.Fatal("the upload sent nothing once on again")
		}
	}
	hides("the upload", got, "on again")
	if kept {
		log.Print("the node kept it")
	}
}

func throughProxy(t *testing.T) {
	log.SetFlags(log.LstdFlags) // as main does
	logTo(os.Stderr)
	_, err := (&push.Relay{Base: "https://relay.test"}).Stop(t.Context(), "apple:jws", "conn", 0)
	log.Printf("the relay: %v", err)
	_, err = fetchSmall(t.Context(), "https://updates.test/latest.json")
	log.Printf("updates: %v", err)
	api, err := tsapi.New(tsapi.Credentials{Type: tsapi.TypeToken, Token: "tskey-api-test", BaseURL: "https://api.test"}, nil)
	if err != nil {
		t.Fatal(err)
	}
	_, err = api.Devices(t.Context())
	log.Printf("the API: %v", err)
	// As Tailscale's own requests go, and on Windows our lookup of the system's proxy.
	tr := &http.Transport{Proxy: tshttpproxy.ProxyFromEnvironment}
	tshttpproxy.SetTransportGetProxyConnectHeader(tr)
	_, err = (&http.Client{Transport: tr, Timeout: 20 * time.Second}).Get("https://tailscale.test/")
	log.Printf("Tailscale: %v", err)
	if _, err := tshttpproxy.GetAuthHeader(&url.URL{Scheme: "http", Host: "proxy.test"}); err != nil {
		log.Printf("the sign-in: %v", err)
	}
	log.Print("asked them all")
}
