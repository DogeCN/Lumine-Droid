package core

import (
	"context"
	"net"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/miekg/dns"
)

type fakeWarpDialer struct {
	tcpServerAddr string
	udpServerAddr string
	tcpCalls      atomic.Int32
	udpCalls      atomic.Int32
}

func (f *fakeWarpDialer) DialTCP(ctx context.Context, target string) (net.Conn, error) {
	f.tcpCalls.Add(1)
	// Ignore the requested target: pretend the tunnel delivers us to
	// the local test server, exactly like a SOCKS5 exit would.
	var d net.Dialer
	return d.DialContext(ctx, "tcp", f.tcpServerAddr)
}

// redirectPacketConn mimics the production SOCKS UDP session: an
// unconnected PacketConn whose WriteTo destinations are all delivered
// to the test server (the "exit node"), whatever target was asked for.
type redirectPacketConn struct {
	net.PacketConn
	server *net.UDPAddr
}

func (c *redirectPacketConn) WriteTo(b []byte, addr net.Addr) (int, error) {
	return c.PacketConn.WriteTo(b, c.server)
}

func (f *fakeWarpDialer) DialPacketConn() (net.PacketConn, error) {
	f.udpCalls.Add(1)
	pc, err := net.ListenPacket("udp", "127.0.0.1:0")
	if err != nil {
		return nil, err
	}
	server, err := net.ResolveUDPAddr("udp", f.udpServerAddr)
	if err != nil {
		pc.Close()
		return nil, err
	}
	return &redirectPacketConn{PacketConn: pc, server: server}, nil
}

func startTestDNSServer(t *testing.T, network string) string {
	t.Helper()
	handler := dns.HandlerFunc(func(w dns.ResponseWriter, r *dns.Msg) {
		m := new(dns.Msg)
		m.SetReply(r)
		if len(r.Question) > 0 {
			m.Answer = append(m.Answer, &dns.A{
				Hdr: dns.RR_Header{Name: r.Question[0].Name, Rrtype: dns.TypeA, Class: dns.ClassINET, Ttl: 60},
				A:   net.ParseIP("1.2.3.4"),
			})
		}
		_ = w.WriteMsg(m)
	})
	var srv *dns.Server
	var addr string
	switch network {
	case "udp":
		pc, err := net.ListenPacket("udp", "127.0.0.1:0")
		if err != nil {
			t.Fatal(err)
		}
		addr = pc.LocalAddr().String()
		srv = &dns.Server{PacketConn: pc, Handler: handler}
	case "tcp":
		ln, err := net.Listen("tcp", "127.0.0.1:0")
		if err != nil {
			t.Fatal(err)
		}
		addr = ln.Addr().String()
		srv = &dns.Server{Listener: ln, Handler: handler}
	default:
		t.Fatalf("unsupported network %q", network)
	}
	go func() { _ = srv.ActivateAndServe() }()
	t.Cleanup(func() { _ = srv.Shutdown() })
	return addr
}

func queryExampleA(t *testing.T, exchange func(*dns.Msg) (*dns.Msg, error)) *dns.Msg {
	t.Helper()
	req := new(dns.Msg)
	req.SetQuestion("example.com.", dns.TypeA)
	resp, err := exchange(req)
	if err != nil {
		t.Fatalf("exchange: %v", err)
	}
	if resp == nil || len(resp.Answer) == 0 {
		t.Fatalf("empty answer: %+v", resp)
	}
	return resp
}

func TestDNSViaWarpUDP(t *testing.T) {
	udpAddr := startTestDNSServer(t, "udp")
	fake := &fakeWarpDialer{udpServerAddr: udpAddr}
	SetWarpDialer(fake)
	t.Cleanup(func() { SetWarpDialer(nil) })

	exchange, _, _, err := buildDNSUpstreamExchange(
		DNSUpstream{Type: "udp", Addr: "9.9.9.9:53", ViaWarp: true},
		DNSConfig{UDPSize: 1232}, 2*time.Second)
	if err != nil {
		t.Fatalf("build: %v", err)
	}
	resp := queryExampleA(t, exchange)
	if got := resp.Answer[0].(*dns.A).A.String(); got != "1.2.3.4" {
		t.Fatalf("answer IP = %s, want 1.2.3.4", got)
	}
	if fake.udpCalls.Load() == 0 {
		t.Fatal("warp DialPacketConn was never called")
	}
}

func TestDNSViaWarpTCP(t *testing.T) {
	tcpAddr := startTestDNSServer(t, "tcp")
	fake := &fakeWarpDialer{tcpServerAddr: tcpAddr}
	SetWarpDialer(fake)
	t.Cleanup(func() { SetWarpDialer(nil) })

	exchange, _, _, err := buildDNSUpstreamExchange(
		DNSUpstream{Type: "tcp", Addr: "9.9.9.9:53", ViaWarp: true},
		DNSConfig{}, 2*time.Second)
	if err != nil {
		t.Fatalf("build: %v", err)
	}
	resp := queryExampleA(t, exchange)
	if got := resp.Answer[0].(*dns.A).A.String(); got != "1.2.3.4" {
		t.Fatalf("answer IP = %s, want 1.2.3.4", got)
	}
	if fake.tcpCalls.Load() == 0 {
		t.Fatal("warp DialTCP was never called")
	}
}

func TestDNSViaWarpNotRegistered(t *testing.T) {
	SetWarpDialer(nil)

	exchange, _, _, err := buildDNSUpstreamExchange(
		DNSUpstream{Type: "udp", Addr: "9.9.9.9:53", ViaWarp: true},
		DNSConfig{}, time.Second)
	if err != nil {
		t.Fatalf("build must succeed (failure is per-query): %v", err)
	}
	req := new(dns.Msg)
	req.SetQuestion("example.com.", dns.TypeA)
	if _, err := exchange(req); err == nil || !strings.Contains(err.Error(), "warp dialer not registered") {
		t.Fatalf("exchange err = %v, want warp-dialer-not-registered", err)
	}
}

func TestDNSViaWarpQUICRejected(t *testing.T) {
	if _, _, _, err := buildDNSUpstreamExchange(
		DNSUpstream{Type: "quic", Addr: "dns.example:853", ViaWarp: true},
		DNSConfig{}, time.Second); err == nil {
		t.Fatal("quic via_warp must be rejected at build time")
	}
}
