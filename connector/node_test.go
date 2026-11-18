package main

import (
	"context"
	"io"
	"reflect"
	"testing"
	"time"
	"unsafe"

	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/adapters/gonet"
	"gvisor.dev/gvisor/pkg/tcpip/network/ipv4"
	"gvisor.dev/gvisor/pkg/tcpip/stack"
	"tailscale.com/tsnet"
	"tailscale.com/wgengine/netstack"
)

// A phone that connects to an app again from a port it used a second before gets through
// at once. Without the node's short TIME_WAIT, the page it was loading would hang for 15 s
// to a minute while the node dropped each SYN.
func TestNodeTakesAReusedPortAtOnce(t *testing.T) {
	control := testTailnet(t, nil)
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Minute)
	defer cancel()
	n := testAppNode(t, control)
	awaitNode(ctx, t, n, "the node serving", func(st NodeStatus) bool { return st.State == "serving" })
	phone := testDevice(t, control, "phone")
	if _, err := phone.Up(ctx); err != nil {
		t.Fatal(err)
	}
	phoneIP, _ := phone.TailscaleIPs()
	nodeIP, _ := n.srv.TailscaleIPs()
	from := tcpip.FullAddress{Addr: tcpip.AddrFrom4(phoneIP.As4()), Port: 40000}
	to := tcpip.FullAddress{Addr: tcpip.AddrFrom4(nodeIP.As4()), Port: 443}
	stk := phoneStack(t, phone)
	visit := func(ctx context.Context) time.Duration {
		t.Helper()
		start := time.Now()
		c, err := gonet.DialTCPWithBind(ctx, stk, from, to, ipv4.ProtocolNumber)
		took := time.Since(start)
		if err != nil {
			t.Fatalf("connecting from port %d after %v: %v", from.Port, took, err)
		}
		defer c.Close()
		// Five bytes of plain HTTP, which the node reads whole, answers as an HTTPS port
		// does and closes first, so the node holds the four-tuple in TIME_WAIT. Read to the
		// node's FIN, so the phone's close sends a FIN of its own, never a reset.
		c.SetDeadline(time.Now().Add(30 * time.Second))
		if _, err := c.Write([]byte("GET /")); err != nil {
			t.Fatal(err)
		}
		if _, err := io.ReadAll(c); err != nil {
			t.Fatal(err)
		}
		return took
	}
	visit(ctx)
	time.Sleep(timeWait + timeWait/2)
	// gVisor sends a dropped SYN again 1 s, 3 s and 7 s after the first: a connect under
	// 2.5 s means the node took the first SYN or the second. A node that still held the
	// four-tuple would take none for a minute, so the connect gives up at 5 s.
	again, stop := context.WithTimeout(ctx, 5*time.Second)
	defer stop()
	took := visit(again)
	t.Logf("connected again from port %d in %v", from.Port, took)
	if took > 2500*time.Millisecond {
		t.Errorf("connecting again from port %d took %v", from.Port, took)
	}
}

// phoneStack is the phone's gVisor stack, which tsnet keeps unexported, so the test can
// pick the port the phone connects from.
func phoneStack(t *testing.T, s *tsnet.Server) *stack.Stack {
	ns, _ := s.Sys().Netstack.GetOK()
	impl, ok := ns.(*netstack.Impl)
	var f reflect.Value
	if ok {
		f = reflect.ValueOf(impl).Elem().FieldByName("ipstack")
	}
	if !f.IsValid() || f.Type() != reflect.TypeFor[*stack.Stack]() {
		t.Fatal("Tailscale's netstack moved: reach the phone's stack again, and prove again that the node's TIME_WAIT setting lets a reused port in")
	}
	return *(**stack.Stack)(unsafe.Pointer(f.UnsafeAddr()))
}
