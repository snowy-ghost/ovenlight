// Copyright (c) Tailscale Inc & contributors
// SPDX-License-Identifier: BSD-3-Clause

// TestCloseWithFullOutboundQueues and its two helpers, copied unchanged from
// tailscale/tailscale 3c0508fa28: the test and queueTestLocalIP from
// wgengine/netstack/queue_liveness_test.go, newQueueTestPacket from
// wgengine/netstack/link_endpoint_test.go.

package netstack

import (
	"context"
	"net/netip"
	"sync/atomic"
	"testing"
	"time"

	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/adapters/gonet"
	"gvisor.dev/gvisor/pkg/tcpip/header"
	"gvisor.dev/gvisor/pkg/tcpip/stack"
)

var queueTestLocalIP = netip.MustParseAddr("100.64.1.2")

func newQueueTestPacket(released *atomic.Int32) *stack.PacketBuffer {
	return stack.NewPacketBuffer(stack.PacketBufferOptions{OnRelease: func() { released.Add(1) }})
}

func TestCloseWithFullOutboundQueues(t *testing.T) {
	ns := makeNetstack(t, func(ns *Impl) { ns.ProcessLocalIPs = true })
	if err := ns.ipstack.AddProtocolAddress(nicID, tcpip.ProtocolAddress{
		Protocol:          header.IPv4ProtocolNumber,
		AddressWithPrefix: tcpip.AddrFrom4(queueTestLocalIP.As4()).WithPrefix(),
	}, stack.AddressProperties{}); err != nil {
		t.Fatal(err)
	}
	laddr := tcpip.FullAddress{NIC: nicID, Addr: tcpip.AddrFrom4(queueTestLocalIP.As4()), Port: 8080}
	ln, err := gonet.ListenTCP(ns.ipstack, laddr, header.IPv4ProtocolNumber)
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	c, err := gonet.DialContextTCP(ctx, ns.ipstack, laddr, header.IPv4ProtocolNumber)
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	sc, err := ln.Accept()
	if err != nil {
		t.Fatal(err)
	}
	defer sc.Close()
	// With an established connection, stack shutdown must generate a reset.
	// Stop all readers and fill all three queues before triggering that abort.
	ns.ctxCancel()
	ns.injectWG.Wait()
	var released atomic.Int32
	var queued int32
	for _, q := range ns.linkEP.outboundQueues {
		if q == nil {
			continue
		}
		for range cap(q.c) {
			pkt := newQueueTestPacket(&released)
			err := q.Write(pkt)
			pkt.DecRef()
			if err != nil {
				t.Fatal(err)
			}
			queued++
		}
	}
	done := make(chan struct{})
	go func() { ns.Close(); close(done) }()
	select {
	case <-done:
	case <-time.After(5 * time.Second):
		ns.linkEP.Close()
		<-done
		t.Fatal("Close blocked with full outbound queues")
	}
	if got := released.Load(); got != queued {
		t.Errorf("released %d queued packets, want %d", got, queued)
	}
}
