package datapath

import (
	"context"
	"io"
	"net"
	"strconv"
	"sync"
	"sync/atomic"
	"time"

	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/adapters/gonet"
	"gvisor.dev/gvisor/pkg/tcpip/stack"
	"gvisor.dev/gvisor/pkg/tcpip/transport/tcp"
	"gvisor.dev/gvisor/pkg/tcpip/transport/udp"
	"gvisor.dev/gvisor/pkg/waiter"
)

const (
	// maxInFlightTCP bounds half-open connections the forwarder will track.
	// Tethered clients are few; this exists to cap memory under a SYN flood
	// from a misbehaving client, not to shape normal traffic.
	maxInFlightTCP = 512

	// maxUDPFlows bounds concurrent proxied UDP associations so bursty peer
	// fanout cannot exhaust memory or the shell process's FD limit.
	maxUDPFlows = 256

	// rcvWnd of 0 lets netstack pick its default receive window.
	defaultRcvWnd = 0

	// dialTimeout bounds how long a client waits for an unreachable host.
	dialTimeout = 10 * time.Second

	// halfCloseTimeout bounds how long the remaining direction stays open after
	// one side sends FIN, preventing dead peers from pinning sockets forever.
	halfCloseTimeout = 30 * time.Second

	// udpFlowTimeout closes an idle UDP association. DNS exchanges finish in
	// milliseconds; QUIC keeps its own keepalives well inside this.
	udpFlowTimeout = 60 * time.Second

	// udpReadPollInterval limits how long a quiet direction sleeps before
	// rechecking whether the opposite direction refreshed the shared idle clock.
	udpReadPollInterval = 5 * time.Second
)

var udpBufferPool = sync.Pool{
	New: func() any {
		buf := make([]byte, maxDatagramSize)
		return &buf
	},
}

type udpFlowLimiter struct {
	limit  int32
	active atomic.Int32
}

func (l *udpFlowLimiter) acquire() bool {
	for {
		cur := l.active.Load()
		if cur >= l.limit {
			return false
		}
		if l.active.CompareAndSwap(cur, cur+1) {
			return true
		}
	}
}

func (l *udpFlowLimiter) release() {
	l.active.Add(-1)
}

type closeWriter interface {
	CloseWrite() error
}

// installForwarders routes inbound flows to userspace handlers.
//
// Without these the stack silently drops every packet: nothing is listening on
// the addresses tethered clients dial, because those addresses belong to hosts
// out on the internet rather than to this stack.
func installForwarders(ctx context.Context, netStack *stack.Stack, dialer *net.Dialer) {
	udpLimiter := &udpFlowLimiter{limit: maxUDPFlows}

	tcpForwarder := tcp.NewForwarder(netStack, defaultRcvWnd, maxInFlightTCP,
		func(request *tcp.ForwarderRequest) { forwardTCP(ctx, request, dialer) })
	netStack.SetTransportProtocolHandler(tcp.ProtocolNumber, tcpForwarder.HandlePacket)

	udpForwarder := udp.NewForwarder(netStack,
		func(request *udp.ForwarderRequest) bool { return forwardUDP(ctx, request, dialer, udpLimiter) })
	netStack.SetTransportProtocolHandler(udp.ProtocolNumber, udpForwarder.HandlePacket)
}

// forwardTCP proxies one client connection to its intended destination.
//
// The upstream socket is dialed before the client endpoint is created, so a
// refused or unreachable destination sends the client a RST rather than
// completing a handshake that then dies.
func forwardTCP(ctx context.Context, request *tcp.ForwarderRequest, dialer *net.Dialer) {
	id := request.ID()

	upstream, err := dialer.DialContext(ctx, "tcp", destinationOf(id))
	if err != nil {
		request.Complete(true)
		return
	}

	var queue waiter.Queue
	endpoint, tcpipErr := request.CreateEndpoint(&queue)
	if tcpipErr != nil {
		upstream.Close()
		request.Complete(true)
		return
	}
	request.Complete(false)

	client := gonet.NewTCPConn(&queue, endpoint)
	go relay(client, upstream)
}

// forwardUDP proxies one client datagram flow to its destination.
//
// Returning false leaves the request unhandled, which makes the stack send the
// client an ICMP port unreachable — the right answer when the destination
// could not be reached, and better than dropping the datagram silently.
func forwardUDP(ctx context.Context, request *udp.ForwarderRequest, dialer *net.Dialer, limiter *udpFlowLimiter) bool {
	if ctx.Err() != nil || !limiter.acquire() {
		return false
	}

	id := request.ID()

	upstream, err := dialer.DialContext(ctx, "udp", destinationOf(id))
	if err != nil {
		limiter.release()
		return false
	}

	var queue waiter.Queue
	endpoint, tcpipErr := request.CreateEndpoint(&queue)
	if tcpipErr != nil {
		upstream.Close()
		limiter.release()
		return false
	}

	client := gonet.NewUDPConn(&queue, endpoint)
	go func() {
		defer limiter.release()
		relayDatagramsWithTimeout(client, upstream, udpFlowTimeout)
	}()
	return true
}

// relay copies bytes both ways, propagating half-close (FIN) when one direction
// finishes cleanly so responses to half-closed requests are not truncated.
func relay(client, upstream net.Conn) {
	defer client.Close()
	defer upstream.Close()

	done := make(chan struct{}, 2)

	copyDir := func(dst, src net.Conn) {
		_, err := io.Copy(dst, src)
		if err == nil {
			if cw, ok := dst.(closeWriter); ok {
				_ = cw.CloseWrite()
			}
			_ = dst.SetReadDeadline(time.Now().Add(halfCloseTimeout))
		} else {
			_ = dst.Close()
		}
		done <- struct{}{}
	}

	go copyDir(upstream, client)
	go copyDir(client, upstream)

	<-done
	<-done
}

// relayDatagramsWithTimeout copies datagrams both ways until both directions
// have been idle for idleTimeout.
func relayDatagramsWithTimeout(client, upstream net.Conn, idleTimeout time.Duration) {
	var lastActivity atomic.Int64
	lastActivity.Store(time.Now().UnixNano())

	done := make(chan struct{}, 2)

	go func() {
		copyWithIdleTimeout(upstream, client, &lastActivity, idleTimeout)
		done <- struct{}{}
	}()
	go func() {
		copyWithIdleTimeout(client, upstream, &lastActivity, idleTimeout)
		done <- struct{}{}
	}()

	<-done
	_ = client.Close()
	_ = upstream.Close()
	<-done
}

// copyWithIdleTimeout copies until either side errors or the shared activity
// timestamp stays quiet for idleTimeout.
func copyWithIdleTimeout(dst, src net.Conn, lastActivity *atomic.Int64, idleTimeout time.Duration) {
	bufPtr := udpBufferPool.Get().(*[]byte)
	defer udpBufferPool.Put(bufPtr)
	buffer := *bufPtr

	for {
		remaining := idleTimeout - time.Since(time.Unix(0, lastActivity.Load()))
		if remaining <= 0 {
			return
		}
		tick := remaining
		if tick > udpReadPollInterval {
			tick = udpReadPollInterval
		}
		if err := src.SetReadDeadline(time.Now().Add(tick)); err != nil {
			return
		}

		read, err := src.Read(buffer)
		if read > 0 {
			lastActivity.Store(time.Now().UnixNano())
			if _, writeErr := dst.Write(buffer[:read]); writeErr != nil {
				return
			}
		}
		if err != nil {
			if netErr, ok := err.(net.Error); ok && netErr.Timeout() {
				if time.Since(time.Unix(0, lastActivity.Load())) < idleTimeout {
					continue
				}
			}
			return
		}
	}
}

// maxDatagramSize is large enough for any UDP payload a client can send
// through a 1500-byte-MTU link without fragmentation surprises.
const maxDatagramSize = 65535

// destinationOf renders the address a flow was actually addressed to.
//
// LocalAddress is the destination from the stack's perspective: the client
// dialed it, and this stack received it only because the NIC is promiscuous.
func destinationOf(id stack.TransportEndpointID) string {
	return net.JoinHostPort(
		addressString(id.LocalAddress),
		strconv.Itoa(int(id.LocalPort)),
	)
}

func addressString(address tcpip.Address) string {
	return net.IP(address.AsSlice()).String()
}
