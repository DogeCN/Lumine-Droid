package core

import (
	"crypto/tls"
	"crypto/x509"
	"encoding/base64"
	"net"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"

	"github.com/miekg/dns"
)

func TestProbeDNSUpstreamPerformsExampleAQuery(t *testing.T) {
	packetConn, err := net.ListenPacket("udp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	gotQuestion := make(chan dns.Question, 1)
	server := &dns.Server{
		PacketConn: packetConn,
		Handler: dns.HandlerFunc(func(w dns.ResponseWriter, req *dns.Msg) {
			if len(req.Question) == 1 {
				gotQuestion <- req.Question[0]
			}
			resp := new(dns.Msg)
			resp.SetReply(req)
			resp.Answer = []dns.RR{&dns.A{
				Hdr: dns.RR_Header{Name: "example.com.", Rrtype: dns.TypeA, Class: dns.ClassINET, Ttl: 30},
				A:   net.ParseIP("192.0.2.80").To4(),
			}}
			_ = w.WriteMsg(resp)
		}),
	}
	go func() { _ = server.ActivateAndServe() }()
	defer server.Shutdown()

	rtt, err := ProbeDNSUpstream(DNSUpstream{Type: "udp", Addr: packetConn.LocalAddr().String()})
	if err != nil {
		t.Fatalf("DNS probe failed: %v", err)
	}
	if rtt < 0 || rtt > 5*time.Second {
		t.Fatalf("unexpected probe RTT: %s", rtt)
	}
	select {
	case question := <-gotQuestion:
		if question.Name != "example.com." || question.Qtype != dns.TypeA || question.Qclass != dns.ClassINET {
			t.Fatalf("unexpected probe question: %#v", question)
		}
	case <-time.After(time.Second):
		t.Fatal("resolver did not receive the example.com A question")
	}
}

// DoH probes must work before the VPN has initialized any global policy
// matchers or dialers. The normal DoH transport relies on those globals and
// would panic in an http.Transport goroutine, taking down the whole process.
func TestDoHProbeBeforeEngineInitialization(t *testing.T) {
	oldDomains, oldHosts, oldIP, oldIPv6 := domainMatcher, hostsMatcher, ipMatcher, ipv6Matcher
	domainMatcher, hostsMatcher, ipMatcher, ipv6Matcher = nil, nil, nil, nil
	t.Cleanup(func() { domainMatcher, hostsMatcher, ipMatcher, ipv6Matcher = oldDomains, oldHosts, oldIP, oldIPv6 })

	reached := make(chan struct{}, 1)
	server := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		reached <- struct{}{}
		wire, err := base64.RawURLEncoding.DecodeString(r.URL.Query().Get("dns"))
		if err != nil {
			t.Errorf("decode request: %v", err)
			return
		}
		req := new(dns.Msg)
		if err := req.Unpack(wire); err != nil {
			t.Errorf("unpack request: %v", err)
			return
		}
		resp := new(dns.Msg)
		resp.SetReply(req)
		resp.Answer = []dns.RR{&dns.A{Hdr: dns.RR_Header{Name: "example.com.", Rrtype: dns.TypeA, Class: dns.ClassINET, Ttl: 30}, A: net.IPv4(192, 0, 2, 80)}}
		payload, err := resp.Pack()
		if err != nil {
			t.Errorf("pack response: %v", err)
			return
		}
		_, _ = w.Write(payload)
	}))
	defer server.Close()

	exchange, _, client, err := buildDNSUpstreamExchangeWithMode(
		DNSUpstream{Type: "https", Addr: server.URL}, DNSConfig{}, 5*time.Second, true,
	)
	if err != nil {
		t.Fatal(err)
	}
	defer client.CloseIdleConnections()
	// Trust only this test server; production always verifies TLS normally.
	roots := x509.NewCertPool()
	roots.AddCert(server.Certificate())
	client.Transport.(*http.Transport).TLSClientConfig = &tls.Config{RootCAs: roots}
	req := new(dns.Msg)
	req.SetQuestion("example.com.", dns.TypeA)
	resp, err := exchange(req)
	if err != nil || resp == nil || pickFirstARecord(resp.Answer) == nil {
		t.Fatalf("standalone DoH exchange: response=%v error=%v", resp, err)
	}
	select {
	case <-reached:
	case <-time.After(time.Second):
		t.Fatal("probe did not reach DoH server")
	}
}

func TestDoHProbeInvalidTLSFailsWithoutEngine(t *testing.T) {
	oldDomains, oldHosts, oldIP, oldIPv6 := domainMatcher, hostsMatcher, ipMatcher, ipv6Matcher
	domainMatcher, hostsMatcher, ipMatcher, ipv6Matcher = nil, nil, nil, nil
	t.Cleanup(func() { domainMatcher, hostsMatcher, ipMatcher, ipv6Matcher = oldDomains, oldHosts, oldIP, oldIPv6 })
	server := httptest.NewTLSServer(http.HandlerFunc(func(http.ResponseWriter, *http.Request) {}))
	defer server.Close()
	if _, err := ProbeDNSUpstream(DNSUpstream{Type: "https", Addr: server.URL}); err == nil {
		t.Fatal("untrusted server certificate must fail")
	}
}
