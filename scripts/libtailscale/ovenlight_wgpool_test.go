package main

// The witness for wireguard-go's iPhone options: packets an app sends to a peer with no
// session yet must still go out once the handshake finishes. tailscale.com's mem_ios.go caps
// each of wireguard-go's buffer pools, and at a cap of 64 the packets staged for that peer
// take every buffer, so the handshake's priority message waits for one forever and nothing
// reaches the peer again. mem_ios.go builds only for iOS, so the test reads its options from
// the vendored copy the framework build compiles and runs two wireguard-go devices with them.

import (
	"bytes"
	"go/ast"
	"go/parser"
	"go/token"
	"net/netip"
	"path/filepath"
	"strconv"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	wgconn "github.com/tailscale/wireguard-go/conn"
	"github.com/tailscale/wireguard-go/conn/bindtest"
	"github.com/tailscale/wireguard-go/device"
	"github.com/tailscale/wireguard-go/tun/tuntest"
	"tailscale.com/types/key"
)

// iosDeviceOptions returns the options the vendored mem_ios.go's getMemoryOptions gives
// wireguard-go, with the pool cap and the staged queue's size.
func iosDeviceOptions(t *testing.T) (opts []device.Option, pool uint32, staged int) {
	path := filepath.Join("vendor", "tailscale.com", "wgengine", "wgcfg", "mem_ios.go")
	f, err := parser.ParseFile(token.NewFileSet(), path, nil, 0)
	if err != nil {
		t.Fatalf("reading the iPhone's wireguard-go options: %v", err)
	}
	var body *ast.BlockStmt
	for _, d := range f.Decls {
		if fn, ok := d.(*ast.FuncDecl); ok && fn.Name.Name == "getMemoryOptions" {
			body = fn.Body
		}
	}
	if body == nil {
		t.Fatalf("%s has no getMemoryOptions", path)
	}
	seen := map[string]bool{}
	ast.Inspect(body, func(n ast.Node) bool {
		call, ok := n.(*ast.CallExpr)
		if !ok {
			return true
		}
		sel, ok := call.Fun.(*ast.SelectorExpr)
		if !ok {
			return true
		}
		if pkg, ok := sel.X.(*ast.Ident); !ok || pkg.Name != "device" {
			return true
		}
		name := sel.Sel.Name
		var lit *ast.BasicLit
		if len(call.Args) == 1 {
			lit, _ = call.Args[0].(*ast.BasicLit)
		}
		if lit == nil || lit.Kind != token.INT {
			t.Fatalf("%s: device.%s doesn't take one number, which this test can't run", path, name)
		}
		v, err := strconv.ParseUint(lit.Value, 0, 32)
		if err != nil {
			t.Fatalf("%s: device.%s(%s): %v", path, name, lit.Value, err)
		}
		switch name {
		case "WithQueueStagedSize":
			staged = int(v)
			opts = append(opts, device.WithQueueStagedSize(staged))
		case "WithQueueOutboundSize":
			opts = append(opts, device.WithQueueOutboundSize(int(v)))
		case "WithQueueInboundSize":
			opts = append(opts, device.WithQueueInboundSize(int(v)))
		case "WithQueueHandshakeSize":
			opts = append(opts, device.WithQueueHandshakeSize(int(v)))
		case "WithPreallocatedBuffersPerPool":
			pool = uint32(v)
			opts = append(opts, device.WithPreallocatedBuffersPerPool(pool))
		default:
			t.Fatalf("%s: device.%s is new to this test: give it a case", path, name)
		}
		seen[name] = true
		return false
	})
	for _, name := range []string{"WithQueueStagedSize", "WithPreallocatedBuffersPerPool"} {
		if !seen[name] {
			t.Fatalf("%s no longer sets device.%s: recheck what the iPhone's wireguard-go gets", path, name)
		}
	}
	t.Logf("%s: %d options, %d buffers per pool (0 is no cap), staged queue %d", path, len(opts), pool, staged)
	return opts, pool, staged
}

// heldBind stands in for a path that's down: it keeps the last datagram the device sends and
// delivers it when the path comes back, as the next handshake retry would, without waiting
// out wireguard-go's five seconds between retries.
type heldBind struct {
	wgconn.Bind
	mu   sync.Mutex
	up   bool
	held []byte
	ep   wgconn.Endpoint
}

func (b *heldBind) Send(bufs [][]byte, ep wgconn.Endpoint, offset int) error {
	b.mu.Lock()
	defer b.mu.Unlock()
	if b.up {
		return b.Bind.Send(bufs, ep, offset)
	}
	if len(bufs) > 0 {
		b.held, b.ep = bytes.Clone(bufs[len(bufs)-1][offset:]), ep
	}
	return nil
}

func (b *heldBind) comeBack() error {
	b.mu.Lock()
	defer b.mu.Unlock()
	b.up = true
	if b.held == nil {
		return nil
	}
	return b.Bind.Send([][]byte{b.held}, b.ep, 0)
}

func TestOvenlightIOSWireguardPoolsLetHandshakesFinish(t *testing.T) {
	opts, pool, staged := iosDeviceOptions(t)

	keys := [2]key.NodePrivate{key.NewNode(), key.NewNode()}
	ips := [2]netip.Addr{netip.MustParseAddr("100.64.0.1"), netip.MustParseAddr("100.64.0.2")}
	binds := bindtest.NewChannelBinds()
	// The phone is device 1. A bindtest bind sends only to its own target ports: port 1 from
	// device 0 and port 2 from device 1 each reach the other device.
	phoneBind := &heldBind{Bind: binds[1]}
	tuns := [2]*tuntest.ChannelTUN{tuntest.NewChannelTUN(), tuntest.NewChannelTUN()}
	var devs [2]*device.Device
	for i := range devs {
		b, o := binds[i], []device.Option(nil)
		if i == 1 {
			b, o = phoneBind, opts
		}
		devs[i] = device.NewDevice(tuns[i].TUN(), b, device.NewLogger(device.LogLevelSilent, ""), o...)
		cfg := "private_key=" + keys[i].UntypedHexString() + "\n" +
			"public_key=" + keys[i^1].Public().UntypedHexString() + "\n" +
			"allowed_ip=" + netip.PrefixFrom(ips[i^1], 32).String() + "\n" +
			"endpoint=127.0.0.1:" + strconv.Itoa(i+1) + "\n"
		if err := devs[i].IpcSet(cfg); err != nil {
			t.Fatal(err)
		}
		if err := devs[i].Up(); err != nil {
			t.Fatal(err)
		}
	}
	phone := devs[1]
	stop := make(chan struct{})
	t.Cleanup(func() {
		close(stop)
		// A device stuck on its pools may never close; the test is done with it either way.
		for _, d := range devs {
			done := make(chan struct{})
			go func() { d.Close(); close(done) }()
			select {
			case <-done:
			case <-time.After(time.Second):
			}
		}
	})

	// As ipnlocal does, the phone sends a priority message as each session starts.
	prio := tuntest.Ping(netip.MustParseAddr("100.64.0.99"), ips[1])
	phone.SetPriorityMessageOnEstablishmentFunc(func(device.NoisePublicKey) []byte { return prio })
	data := tuntest.Ping(ips[0], ips[1])
	var got atomic.Int32
	go func() {
		for {
			select {
			case m, ok := <-tuns[0].Inbound:
				if !ok {
					return
				}
				if bytes.Equal(m, data) {
					got.Add(1)
				}
			case <-stop:
				return
			}
		}
	}()

	// While the path is down, the app keeps sending: enough to fill the staged queue and a
	// capped pool, past both. A capped pool parks the TUN reader once its buffers are gone.
	want := staged + int(pool) + 16
	var fed atomic.Int32
	go func() {
		for range want {
			select {
			case tuns[1].Outbound <- data:
				fed.Add(1)
			case <-stop:
				return
			}
		}
	}()
	for last, still := int32(-1), time.Now(); ; time.Sleep(10 * time.Millisecond) {
		n := fed.Load()
		if n != last {
			last, still = n, time.Now()
		}
		if int(n) == want || time.Since(still) > 250*time.Millisecond {
			break
		}
	}
	t.Logf("while the path was down the phone's TUN reader took %d of %d packets", fed.Load(), want)

	// The path comes back and the handshake goes through. The staged packets must follow.
	if err := phoneBind.comeBack(); err != nil {
		t.Fatal(err)
	}
	deadline := time.Now().Add(2 * time.Second)
	for got.Load() == 0 && time.Now().Before(deadline) {
		time.Sleep(5 * time.Millisecond)
	}
	if got.Load() == 0 {
		t.Fatalf("no packet reached the far side within 2 s of the handshake: with %d buffers per pool "+
			"the %d packets staged for a peer with no session hold every buffer, and the handshake's "+
			"priority message waits for one forever", pool, fed.Load())
	}
	t.Logf("%d staged packets reached the far side after the handshake", got.Load())
}
