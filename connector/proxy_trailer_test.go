package main

import (
	"bufio"
	"bytes"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

// A guest's chunked request can't carry identity in its trailers: the app is told to
// expect no reserved trailer and receives no value the guest sent after the body.
func TestProxyDropsReservedTrailers(t *testing.T) {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { ln.Close() })
	type seenReq struct {
		req  *http.Request
		body string
		raw  string
	}
	seen := make(chan seenReq, 1)
	go func() {
		c, err := ln.Accept()
		if err != nil {
			return
		}
		defer c.Close()
		var raw bytes.Buffer
		br := bufio.NewReader(io.TeeReader(c, &raw))
		req, err := http.ReadRequest(br)
		if err != nil {
			return
		}
		body, _ := io.ReadAll(req.Body)
		io.WriteString(c, "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok")
		seen <- seenReq{req, string(body), raw.String()}
	}()

	d, _ := testDaemon(t)
	n := d.nodes["coach"]
	n.app.Port = ln.Addr().(*net.TCPAddr).Port
	d.sh.st.Guests = []Guest{{DeviceID: samDev.DeviceID, Person: "p-sam", Name: "Sam", App: "coach"}}
	whoIsAs(n, samDev)
	front := httptest.NewServer(n) // a real server parses the chunked body and its trailers
	t.Cleanup(front.Close)

	c, err := net.Dial("tcp", front.Listener.Addr().String())
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	io.WriteString(c, "POST /notes HTTP/1.1\r\nHost: coach.tail1.ts.net\r\nTransfer-Encoding: chunked\r\n"+
		"Trailer: Tailscale-User-Login, Ovenlight-Role, Ovenlight-User-Id, X-Forwarded-For\r\n\r\n"+
		"5\r\nhello\r\n0\r\n"+
		"Tailscale-User-Login: alex@example.com\r\nOvenlight-Role: owner\r\nOvenlight-User-Id: alex@example.com\r\nX-Forwarded-For: 10.0.0.1\r\n\r\n")
	res, err := http.ReadResponse(bufio.NewReader(c), nil)
	if err != nil {
		t.Fatal(err)
	}
	if b, _ := io.ReadAll(res.Body); res.StatusCode != 200 || string(b) != "ok" {
		t.Fatalf("proxy answered %d %q", res.StatusCode, b)
	}
	got := <-seen
	if got.body != "hello" || got.req.Header.Get("Ovenlight-Role") != "guest" {
		t.Fatalf("the app saw body %q as %q", got.body, got.req.Header.Get("Ovenlight-Role"))
	}
	if strings.Contains(got.raw, "alex@example.com") || strings.Contains(got.raw, "10.0.0.1") {
		t.Errorf("a trailer value the guest sent reached the app:\n%s", got.raw)
	}
	for name := range got.req.Trailer {
		if isReservedHeader(name) {
			t.Errorf("the app was told to expect a reserved trailer %s", name)
		}
	}
}
