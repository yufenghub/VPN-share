package datapath

import (
	"context"
	"io"
	"net"
	"sync"
	"testing"
	"time"

	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/header"
	"gvisor.dev/gvisor/pkg/tcpip/link/channel"
	"gvisor.dev/gvisor/pkg/tcpip/network/ipv4"
	"gvisor.dev/gvisor/pkg/tcpip/network/ipv6"
	"gvisor.dev/gvisor/pkg/tcpip/stack"
	"gvisor.dev/gvisor/pkg/tcpip/transport/tcp"
	"gvisor.dev/gvisor/pkg/tcpip/transport/udp"
)

const (
	testQueueDepth = 16
	testMTU        = 1500
)

// newTestStack mirrors the stack Start builds, over a channel endpoint rather
// than the fd-backed one, which needs a real TUN. Kept in step with Start by
// hand: the protocol set and route table below must match it.
func newTestStack(t *testing.T) *stack.Stack {
	t.Helper()

	netStack := stack.New(stack.Options{
		NetworkProtocols: []stack.NetworkProtocolFactory{
			ipv4.NewProtocol,
			ipv6.NewProtocol,
		},
		TransportProtocols: []stack.TransportProtocolFactory{
			tcp.NewProtocol,
			udp.NewProtocol,
		},
	})
	t.Cleanup(netStack.Close)

	if err := netStack.CreateNIC(nicID, channel.New(testQueueDepth, testMTU, "")); err != nil {
		t.Fatalf("CreateNIC: %v", err)
	}
	netStack.SetRouteTable([]tcpip.Route{
		{Destination: header.IPv4EmptySubnet, NIC: nicID},
		{Destination: header.IPv6EmptySubnet, NIC: nicID},
	})

	// The TUN's own addresses, which the framework assigns on the real device;
	// a route needs a source address on the NIC to be selectable.
	for _, address := range []tcpip.ProtocolAddress{tunAddress4(), tunAddress6()} {
		if err := netStack.AddProtocolAddress(nicID, address, stack.AddressProperties{}); err != nil {
			t.Fatalf("AddProtocolAddress %v: %v", address.AddressWithPrefix, err)
		}
	}
	return netStack
}

func tunAddress4() tcpip.ProtocolAddress {
	return tcpip.ProtocolAddress{
		Protocol: ipv4.ProtocolNumber,
		AddressWithPrefix: tcpip.AddrFrom4([4]byte{192, 0, 2, 2}).
			WithPrefix(),
	}
}

func tunAddress6() tcpip.ProtocolAddress {
	return tcpip.ProtocolAddress{
		Protocol: ipv6.ProtocolNumber,
		AddressWithPrefix: tcpip.AddrFrom16([16]byte{
			0x20, 0x01, 0x0d, 0xb8, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0x02,
		}).WithPrefix(),
	}
}

// TestStackRoutesBothFamilies is the regression test for #5: an IPv6-addressed
// flow must find a route. Before IPv6 was registered, FindRoute returned
// ErrNetworkUnreachable and every v6 packet off the TUN was dropped.
func TestStackRoutesBothFamilies(t *testing.T) {
	netStack := newTestStack(t)
	netStack.SetPromiscuousMode(nicID, true)
	netStack.SetSpoofing(nicID, true)

	tests := []struct {
		name     string
		protocol tcpip.NetworkProtocolNumber
		address  tcpip.Address
	}{
		{
			name:     "IPv4",
			protocol: ipv4.ProtocolNumber,
			address:  tcpip.AddrFrom4([4]byte{192, 0, 2, 1}),
		},
		{
			name:     "IPv6",
			protocol: ipv6.ProtocolNumber,
			address: tcpip.AddrFrom16([16]byte{
				0x20, 0x01, 0x0d, 0xb8, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0x01,
			}),
		},
	}

	for _, test := range tests {
		t.Run(test.name, func(t *testing.T) {
			route, err := netStack.FindRoute(nicID, tcpip.Address{}, test.address, test.protocol, false)
			if err != nil {
				t.Fatalf("FindRoute to %v: %v", test.address, err)
			}
			route.Release()
		})
	}
}

func TestRelayPreservesHalfCloseResponse(t *testing.T) {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("listen: %v", err)
	}
	defer ln.Close()

	// Server waits for client EOF before writing response.
	serverDone := make(chan error, 1)
	go func() {
		conn, err := ln.Accept()
		if err != nil {
			serverDone <- err
			return
		}
		defer conn.Close()
		req, err := io.ReadAll(conn)
		if err != nil {
			serverDone <- err
			return
		}
		if string(req) != "ping" {
			serverDone <- io.ErrUnexpectedEOF
			return
		}
		_, err = conn.Write([]byte("pong"))
		serverDone <- err
	}()

	clientSide, relayClient := newTCPPair(t)
	relayUpstream, err := net.Dial("tcp", ln.Addr().String())
	if err != nil {
		t.Fatalf("dial upstream: %v", err)
	}

	relayDone := make(chan struct{})
	go func() {
		relay(relayClient, relayUpstream)
		close(relayDone)
	}()

	if _, err := clientSide.Write([]byte("ping")); err != nil {
		t.Fatalf("client write: %v", err)
	}
	if err := clientSide.(*net.TCPConn).CloseWrite(); err != nil {
		t.Fatalf("client CloseWrite: %v", err)
	}

	resp, err := io.ReadAll(clientSide)
	if err != nil {
		t.Fatalf("client read: %v", err)
	}
	if string(resp) != "pong" {
		t.Fatalf("got response %q, want %q", string(resp), "pong")
	}
	clientSide.Close()

	if err := <-serverDone; err != nil {
		t.Fatalf("server error: %v", err)
	}
	<-relayDone
}

func newTCPPair(t *testing.T) (net.Conn, net.Conn) {
	t.Helper()
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("listen pair: %v", err)
	}
	defer ln.Close()

	accepted := make(chan net.Conn, 1)
	go func() {
		c, err := ln.Accept()
		if err == nil {
			accepted <- c
		}
	}()

	dialed, err := net.Dial("tcp", ln.Addr().String())
	if err != nil {
		t.Fatalf("dial pair: %v", err)
	}
	t.Cleanup(func() { dialed.Close() })
	server := <-accepted
	t.Cleanup(func() { server.Close() })
	return dialed, server
}

func TestRelayDatagramsKeepsUnidirectionalFlowAlive(t *testing.T) {
	c1, c2 := net.Pipe()
	u1, u2 := net.Pipe()
	defer c1.Close()
	defer u2.Close()

	relayDone := make(chan struct{})
	go func() {
		relayDatagramsWithTimeout(c2, u1, 120*time.Millisecond)
		close(relayDone)
	}()

	// Keep sending one-way packets past 2x idleTimeout; reverse direction stays silent.
	for i := 0; i < 4; i++ {
		if _, err := c1.Write([]byte("hi")); err != nil {
			t.Fatalf("write %d failed: %v", i, err)
		}
		buf := make([]byte, 16)
		if err := u2.SetReadDeadline(time.Now().Add(time.Second)); err != nil {
			t.Fatal(err)
		}
		n, err := u2.Read(buf)
		if err != nil || string(buf[:n]) != "hi" {
			t.Fatalf("read %d: n=%d err=%v", i, n, err)
		}
		time.Sleep(60 * time.Millisecond)
	}

	// Now go idle and ensure relay exits promptly.
	select {
	case <-relayDone:
	case <-time.After(time.Second):
		t.Fatal("relayDatagramsWithTimeout did not exit after going idle")
	}
}

func TestUDPFlowLimiterCapsConcurrency(t *testing.T) {
	limiter := &udpFlowLimiter{limit: 2}
	if !limiter.acquire() || !limiter.acquire() {
		t.Fatal("expected first two acquisitions to succeed")
	}
	if limiter.acquire() {
		t.Fatal("expected third acquisition to be rejected at limit")
	}
	limiter.release()
	if !limiter.acquire() {
		t.Fatal("expected acquisition after release to succeed")
	}
}

func TestSessionStopIsConcurrentSafeAndCancelsContext(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	session := &Session{cancel: cancel}

	var wg sync.WaitGroup
	for i := 0; i < 8; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			session.Stop()
		}()
	}
	wg.Wait()

	if ctx.Err() == nil {
		t.Fatal("expected Session.Stop to cancel lifecycle context")
	}
}
