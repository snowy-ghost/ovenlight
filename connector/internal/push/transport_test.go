package push

import (
	"cmp"
	"context"
	"errors"
	"io"
	"net"
	"net/http"
	"net/url"
	"sync"
	"testing"
	"testing/synctest"
	"time"
)

// testLine is one end of a connection whose far end gets what's written as fast as rate,
// in bytes a second, lets it, with up to room bytes waiting, as a computer's own send
// buffer holds them. Cut, it takes what's written and hands nothing on either way, as a
// network change leaves one.
type testLine struct {
	net.Conn
	mu   sync.Mutex
	cond *sync.Cond
	wait []byte
	room int
	shut bool
	cut  bool
	done chan struct{} // closed once nothing more goes to the far end
}

func newTestLine(c net.Conn, rate, room int) *testLine {
	l := &testLine{Conn: c, room: room, done: make(chan struct{})}
	l.cond = sync.NewCond(&l.mu)
	go func() {
		defer close(l.done)
		for {
			l.mu.Lock()
			for len(l.wait) == 0 && !l.shut {
				l.cond.Wait()
			}
			if l.shut {
				l.mu.Unlock()
				return
			}
			b, cut := l.wait[:min(len(l.wait), 4<<10)], l.cut
			l.wait = l.wait[len(b):]
			l.cond.Broadcast()
			l.mu.Unlock()
			if cut {
				continue
			}
			time.Sleep(time.Duration(len(b)) * time.Second / time.Duration(rate))
			if _, err := c.Write(b); err != nil {
				return
			}
		}
	}()
	return l
}

func (l *testLine) Write(b []byte) (int, error) {
	l.mu.Lock()
	defer l.mu.Unlock()
	for n := 0; n < len(b); {
		for len(l.wait) >= l.room && !l.shut {
			l.cond.Wait()
		}
		if l.shut {
			return n, net.ErrClosed
		}
		take := min(len(b)-n, l.room-len(l.wait))
		l.wait, n = append(l.wait, b[n:n+take]...), n+take
		l.cond.Broadcast()
	}
	return len(b), nil
}

func (l *testLine) Read(b []byte) (int, error) {
	for {
		n, err := l.Conn.Read(b)
		l.mu.Lock()
		cut := l.cut && !l.shut
		l.mu.Unlock()
		if !cut || err != nil {
			return n, err
		}
	}
}

func (l *testLine) Close() error {
	l.mu.Lock()
	l.shut = true
	l.cond.Broadcast()
	l.mu.Unlock()
	return l.Conn.Close()
}

func (l *testLine) setCut() {
	l.mu.Lock()
	l.cut = true
	l.mu.Unlock()
}

// pipes is a listener for the connections dial makes, each a testLine.
type pipes struct {
	conns chan net.Conn
	done  chan struct{}
	rate  int
	room  int
	lines []*testLine
}

func (p *pipes) Accept() (net.Conn, error) {
	select {
	case c := <-p.conns:
		return c, nil
	case <-p.done:
		return nil, net.ErrClosed
	}
}
func (p *pipes) Close() error   { return nil }
func (p *pipes) Addr() net.Addr { return &net.TCPAddr{} }

func (p *pipes) dial(context.Context, string, string) (net.Conn, error) {
	near, far := net.Pipe()
	l := newTestLine(near, p.rate, p.room)
	p.lines = append(p.lines, l)
	p.conns <- far
	return l, nil
}

// onPipes gives the relay's client, with the transport the connector uses, an HTTP/2
// server at the far end of testLines for the test.
func onPipes(t *testing.T, rate, room int, serve http.HandlerFunc) *pipes {
	p := &pipes{conns: make(chan net.Conn), done: make(chan struct{}), rate: rate, room: room}
	var h2 http.Protocols
	h2.SetUnencryptedHTTP2(true)
	srv := &http.Server{Handler: serve, Protocols: &h2}
	go srv.Serve(p)
	was := relayClient.Transport
	line := cmp.Or(was, http.DefaultTransport).(*http.Transport).Clone()
	line.Protocols, line.DialContext, line.Proxy = &h2, p.dial, nil
	relayClient.Transport = line
	t.Cleanup(func() {
		relayClient.Transport = was
		close(p.done)
		srv.Close()
		for _, l := range p.lines {
			l.Close()
			<-l.done
		}
		line.CloseIdleConnections()
	})
	return p
}

// A connection a network change left dead costs the request on it, and the next, a minute
// on as a failed check-in's is, goes on a new one.
func TestADeadConnectionIsGivenUp(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		p := onPipes(t, 1<<30, 1<<20, func(w http.ResponseWriter, r *http.Request) { w.Write([]byte(`{}`)) })
		r := &Relay{Base: "http://relay.test"}
		stop := func() error {
			_, err := r.Stop(t.Context(), "apple:jws", "conn", 0)
			return err
		}
		if err := stop(); err != nil {
			t.Fatal(err)
		}
		p.lines[0].setCut()
		if err := stop(); !errors.Is(err, context.DeadlineExceeded) {
			t.Fatalf("a request on the dead connection: %v", err)
		}
		time.Sleep(time.Minute - 20*time.Second)
		if err := stop(); err != nil || len(p.lines) != 2 {
			t.Errorf("the next request: %v, on %d connections", err, len(p.lines))
		}
	})
}

// A copy's upload on a slow line to a relay that says nothing for half a minute goes
// through on the one connection, though the question whether it's there waits behind the
// bytes in this computer's send buffer.
func TestASlowUploadKeepsItsConnection(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		got := 0
		p := onPipes(t, 40<<10, 1<<20, func(w http.ResponseWriter, r *http.Request) {
			time.Sleep(30 * time.Second)
			b, _ := io.ReadAll(r.Body)
			got = len(b)
			w.Write([]byte(`{}`))
		})
		r := &Relay{Base: "http://relay.test"}
		if err := r.do(t.Context(), http.MethodPut, "/v1/box/body/x", "apple:jws", make([]byte, 8<<20), nil, nil, maxAnswer); err != nil || got != 8<<20 || len(p.lines) != 1 {
			t.Errorf("%v, %d bytes on %d connections", err, got, len(p.lines))
		}
	})
}

// The relay's client signs in to a proxy named with a user and password, and leaves out
// Tailscale's log line for each CONNECT, which has both.
func TestTransportProxyAuth(t *testing.T) {
	tr, ok := relayClient.Transport.(*http.Transport)
	if !ok || tr.GetProxyConnectHeader == nil {
		t.Fatal("the relay's client has no proxy of its own")
	}
	if tr.OnProxyConnectResponse != nil {
		t.Error("each CONNECT is logged")
	}
	proxy, _ := url.Parse("http://bob:hunter2@proxy.example:8080")
	h, err := tr.GetProxyConnectHeader(t.Context(), proxy, "relay.ovenlight.app:443")
	if err != nil || h.Get("Proxy-Authorization") != "Basic Ym9iOmh1bnRlcjI=" {
		t.Errorf("%v %v", h, err)
	}
}
