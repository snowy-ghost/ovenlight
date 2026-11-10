package main

import (
	"bytes"
	"cmp"
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"fmt"
	"math/big"
	"net"
	"net/http"
	"net/http/httptest"
	"slices"
	"strings"
	"testing"
	"time"

	"tailscale.com/derp/derpserver"
	"tailscale.com/ipn/ipnstate"
	"tailscale.com/ipn/store/mem"
	"tailscale.com/net/netns"
	"tailscale.com/tailcfg"
	"tailscale.com/tka"
	"tailscale.com/tsnet"
	"tailscale.com/tstest/integration/testcontrol"
	"tailscale.com/types/key"
	"tailscale.com/types/logger"
)

// On a tailnet with Tailnet Lock on, as Tailscale's own test control server keeps it, an
// app's node that joins unsigned is locked out, and status and doctor give the command
// that signs it. Once signed, it serves, and a phone that joins unsigned is named as kept
// from the app until it is signed too.
func TestTailnetLockedOut(t *testing.T) {
	netns.SetEnabled(false) // as tsnet's own tests run, on loopback
	t.Cleanup(func() { netns.SetEnabled(true) })
	control := &testcontrol.Server{
		DERPMap:                 testDERP(t),
		DNSConfig:               &tailcfg.DNSConfig{Proxied: true},
		MagicDNSDomain:          "tail1.ts.net",
		DefaultNodeCapabilities: &tailcfg.NodeCapMap{tailcfg.CapabilityTailnetLock: nil},
	}
	control.HTTPTestServer = httptest.NewServer(control)
	t.Cleanup(control.HTTPTestServer.Close)
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Minute)
	defer cancel()

	// The owner's signing computer turns Tailnet Lock on, trusting its own key.
	signer := &tsnet.Server{Dir: t.TempDir(), ControlURL: control.HTTPTestServer.URL, Hostname: "signer", Store: new(mem.Store), Ephemeral: true, Logf: logger.Discard}
	t.Cleanup(func() { signer.Close() })
	up, err := signer.Up(ctx)
	if err != nil {
		t.Fatal(err)
	}
	slc, err := signer.LocalClient()
	if err != nil {
		t.Fatal(err)
	}
	lock, err := slc.TailnetLockStatus(ctx)
	if err != nil {
		t.Fatal(err)
	}
	trusted := []tka.Key{{Kind: tka.Key25519, Public: lock.PublicKey.Verifier(), Votes: 1}}
	if _, err := slc.TailnetLockInit(ctx, trusted, [][]byte{tka.DisablementKDF(bytes.Repeat([]byte{0xa5}, 32))}, nil); err != nil {
		t.Fatal(err)
	}
	control.UpdateNode(control.Node(up.Self.PublicKey)) // control doesn't send the new map by itself
	for !lock.NodeKeySigned {
		if lock, err = slc.TailnetLockStatus(ctx); err != nil || ctx.Err() != nil {
			t.Fatalf("the signer never saw Tailnet Lock on: %v", cmp.Or(err, ctx.Err()))
		}
		time.Sleep(100 * time.Millisecond)
	}

	// A certificate of its own, so the node never asks Let's Encrypt for one, and a port
	// nothing listens on, so it reads no app of this computer's.
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	tmpl := &x509.Certificate{SerialNumber: big.NewInt(1), DNSNames: []string{"*.tail1.ts.net"}, NotAfter: time.Now().Add(time.Hour)}
	der, err := x509.CreateCertificate(rand.Reader, tmpl, tmpl, &key.PublicKey, key)
	if err != nil {
		t.Fatal(err)
	}
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	port := ln.Addr().(*net.TCPAddr).Port
	ln.Close()
	app := App{Name: "Coach", Slug: "coach", Port: port}
	n := newAppNode(app, t.TempDir(), devOptions{ControlURL: control.HTTPTestServer.URL, TLSCert: &tls.Certificate{Certificate: [][]byte{der}, PrivateKey: key}}, nil)
	if err := n.start(); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(n.close)
	await := func(what string, done func(NodeStatus) bool) NodeStatus {
		t.Helper()
		for {
			n.refreshStatus()
			if st := n.status(); done(st) {
				return st
			} else if ctx.Err() != nil {
				t.Fatalf("%s never came: %+v", what, st)
			}
			time.Sleep(100 * time.Millisecond)
		}
	}
	st := await("the locked-out state", func(st NodeStatus) bool { return st.State == "locked-out" })
	own, err := n.lc.TailnetLockStatus(ctx)
	if err != nil {
		t.Fatal(err)
	}
	sign := "tailscale lock sign " + own.NodeKey.String() + " " + own.PublicKey.CLIString()
	if !strings.HasPrefix(sign, "tailscale lock sign nodekey:") || !strings.Contains(sign, " tlpub:") || st.LockSign != sign {
		t.Errorf("sign command %q, want %q", st.LockSign, sign)
	}
	c := nodeChecks(app, &controlReply{Apps: []NodeStatus{st}}, &paths{}, plain)[0]
	if c.Status != statusFail || c.Actor != actorPerson || c.URL != consoleMachines || !strings.Contains(c.Fix, "`"+sign+"`") ||
		strings.Contains(strings.ToLower(c.Message+c.Fix), "approv") {
		t.Errorf("doctor: %+v", c)
	}
	if p := lockedOutCheck(st); p == nil || p.Status != statusWarn || p.Fix != c.Fix {
		t.Errorf("publish: %+v", p)
	}

	// Signed as the command signs it, the node serves.
	if err := slc.TailnetLockSign(ctx, *own.NodeKey, []byte(own.PublicKey.Verifier())); err != nil {
		t.Fatal(err)
	}
	st = await("the signed node serving", func(st NodeStatus) bool { return st.State == "serving" })
	if st.LockSign != "" || lockedOutCheck(st) != nil || !st.Lock || st.LockedOut != nil {
		t.Errorf("once signed: %+v", st)
	}
	if c := tailnetLockCheck(&controlReply{Apps: []NodeStatus{st}}); c == nil || c.Status != statusOK || !strings.Contains(c.Message, "each new phone has to be signed") {
		t.Errorf("doctor's Tailnet Lock row: %+v", c)
	}

	// A phone that joins unsigned is kept from the app, and status and doctor name it.
	phone := &tsnet.Server{Dir: t.TempDir(), ControlURL: control.HTTPTestServer.URL, Hostname: "phone", Store: new(mem.Store), Ephemeral: true, Logf: logger.Discard}
	t.Cleanup(func() { phone.Close() })
	if _, err := phone.Up(ctx); err != nil {
		t.Fatal(err)
	}
	st = await("the phone locked out", func(st NodeStatus) bool { return len(st.LockedOut) > 0 })
	if st.State != "serving" || !slices.Equal(st.LockedOut, []string{"phone"}) {
		t.Errorf("with an unsigned phone: %+v", st)
	}
	checks := nodeChecks(app, &controlReply{Apps: []NodeStatus{st}}, &paths{}, plain)
	if i := slices.IndexFunc(checks, func(c Check) bool { return c.ID == "tailnet-lock-devices" }); i < 0 ||
		checks[i].Status != statusWarn || checks[i].Actor != actorPerson || checks[i].URL != consoleMachines || !strings.HasSuffix(checks[i].Message, ": phone") {
		t.Errorf("doctor: %+v", checks)
	}

	// Signed, it isn't.
	plc, err := phone.LocalClient()
	if err != nil {
		t.Fatal(err)
	}
	pl, err := plc.TailnetLockStatus(ctx)
	if err != nil {
		t.Fatal(err)
	}
	if err := slc.TailnetLockSign(ctx, *pl.NodeKey, []byte(pl.PublicKey.Verifier())); err != nil {
		t.Fatal(err)
	}
	if st = await("the signed phone let in", func(st NodeStatus) bool { return len(st.LockedOut) == 0 }); lockedOutDevicesCheck(st) != nil {
		t.Errorf("once the phone is signed: %+v", st)
	}
}

// testDERP runs a DERP server on loopback, which a node needs before it counts as
// running, as Tailscale's integration tests do, without STUN.
func testDERP(t *testing.T) *tailcfg.DERPMap {
	d := derpserver.New(key.NewNode(), logger.Discard)
	t.Cleanup(func() { d.Close() })
	srv := httptest.NewUnstartedServer(derpserver.Handler(d))
	srv.Config.TLSNextProto = map[string]func(*http.Server, *tls.Conn, http.Handler){}
	srv.StartTLS()
	t.Cleanup(srv.Close)
	return &tailcfg.DERPMap{Regions: map[int]*tailcfg.DERPRegion{1: {RegionID: 1, RegionCode: "test", Nodes: []*tailcfg.DERPNode{{
		Name: "t1", RegionID: 1, HostName: "127.0.0.1", IPv4: "127.0.0.1", IPv6: "none", STUNPort: -1,
		DERPPort: srv.Listener.Addr().(*net.TCPAddr).Port, InsecureForTests: true,
	}}}}}
}

// The devices row joins the names as a sentence does, and past the first 10 says how
// many more there are.
func TestLockedOutDevicesJoin(t *testing.T) {
	n := newAppNode(App{Name: "Coach", Slug: "coach", Port: 4317}, t.TempDir(), devOptions{}, nil)
	for _, c := range []struct {
		devices int
		want    string
	}{
		{1, ": d1"},
		{2, ": d1 and d2"},
		{3, ": d1, d2 and d3"},
		{10, ": d1, d2, d3, d4, d5, d6, d7, d8, d9 and d10"},
		{12, ": d1, d2, d3, d4, d5, d6, d7, d8, d9, d10 and 2 more"},
	} {
		lock := &ipnstate.TailnetLockStatus{Enabled: true, NodeKeySigned: true}
		for i := range c.devices {
			lock.FilteredPeers = append(lock.FilteredPeers, &ipnstate.TKAPeer{Name: fmt.Sprintf("d%d.tail1.ts.net.", i+1)})
		}
		n.applyLock(lock)
		st := n.status()
		if got := lockedOutDevicesCheck(st).Message; !strings.HasSuffix(got, c.want) || len(st.LockedOut) > 10 || st.LockMore != max(0, c.devices-10) {
			t.Errorf("%d devices: %q, %d named and %d more", c.devices, got, len(st.LockedOut), st.LockMore)
		}
	}
}
